package com.tvplayair.receiver.session

import android.media.MediaFormat
import android.util.Log
import com.tvplayair.receiver.diagnostics.FCUP_REQUEST_HEADER
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.resolveHlsReference
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * Lightweight AirPlay HTTP control endpoint isolated inside :session.
 * Handles POST /play, POST /scrub, POST /rate, POST /stop, GET /playback-info
 * and extracts DACP-ID / Active-Remote headers for reverse remote control.
 */
class AirPlayDirectHttpServer(
    private val listener: AirPlayProtocolListener
) : AirPlayProtocolEngine {

    companion object {
        private const val TAG = "AirPlayDirectHttpServer"
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val CLIENT_SO_TIMEOUT_MS = 30_000
        private const val EVENT_ACK_TIMEOUT_MS = 30_000
        private const val FCUP_TIMEOUT_MS = 8_000L
    }

    private val running = AtomicBoolean(false)
    private val generationId = AtomicInteger(1)
    private val fcupRequests = FcupRequests()
    private val playbackEvents = AirPlayPlaybackEvents { evicted ->
        evicted.fcupRequestId?.let { fcupRequests.fail(it, "FCUP reverse queue overflow") }
    }
    private val idleTelemetry = DirectPlaybackTelemetry(0.0, 0.0, 0f, isPlaying = false, isBuffering = false)
    private val latestTelemetry = AtomicReference(idleTelemetry)
    private var currentItem: ParsedDirectPlayRequest? = null
    private var currentItemOwner: AirPlayPlaybackEvents.SessionKey? = null
    /** The item that played to its end. A sender that loops it only sends a new position. */
    private var endedItem: ParsedDirectPlayRequest? = null
    private var endedItemOwner: AirPlayPlaybackEvents.SessionKey? = null
    private val clientExecutor = ThreadPoolExecutor(
        4,
        24,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue()
    ) { runnable ->
        Thread(runnable, "TVPlayAir-AirPlayClient").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var activeConfig = AirPlayServerConfig()
    private var acceptThread: Thread? = null
    private val activeSockets = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())
    private val fallbackPairingKey by lazy { ByteArray(32).also(SecureRandom()::nextBytes) }

    private fun newConnectionCrypto() = AirPlayConnectionCrypto {
        activeConfig.ed25519PrivateKey?.takeIf { it.size == 32 } ?: fallbackPairingKey
    }
    private var activeMirrorGeneration: Int? = null
    private val mirrorReceiver = AirPlayMirrorStreamReceiver(
        onCodecConfigReady = { socket, isHevc, width, height, generation, codecConfig, opensProjection ->
            val config = activeConfig
            val mimeType = if (isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val defaultWidth = if (isHevc) config.maxWidth else config.maxWidth.coerceAtMost(1920)
            val defaultHeight = if (isHevc) config.maxHeight else config.maxHeight.coerceAtMost(1080)
            val w = width.takeIf { it > 0 } ?: defaultWidth
            val h = height.takeIf { it > 0 } ?: defaultHeight
            synchronized(playbackEvents) {
                if (!socket.isClosed) {
                    if (opensProjection) {
                        endedItem = null
                        endedItemOwner = null
                        playbackEvents.openMirror { id ->
                            Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                                "route=direct id=$id event=handoff next=mirror generation=$generation")
                            audioTakeover.onVideoEnded()
                            fcupRequests.reset()
                            latestTelemetry.set(idleTelemetry)
                        }
                    }
                    activeMirrorGeneration = generation
                    listener.onVideoConfigChanged(mimeType, w, h, generation, codecConfig, opensProjection)
                }
            }
        },
        onStreamEnded = { generation ->
            synchronized(playbackEvents) {
                if (activeMirrorGeneration == generation) {
                    activeMirrorGeneration = null
                    playbackEvents.finishMirror { listener.onMirrorStreamEnded(generation) }
                }
            }
        }
    )
    private val audioTakeover = AudioTakeover { System.nanoTime() / 1_000_000L }
    private val takeoverExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TVPlayAir-Takeover").apply { isDaemon = true }
    }

    private fun presentAudio(decision: AudioTakeover.Decision) = synchronized(playbackEvents) {
        if (!audioTakeover.claim(decision)) return@synchronized
        val playing = playbackEvents.playingId()
        endedItem = null
        endedItemOwner = null
        if (playing != null) {
            playbackEvents.yieldToAudio(playing) { id ->
                Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=direct id=$id event=handoff next=raop")
                fcupRequests.reset()
                latestTelemetry.set(idleTelemetry)
                listener.onDirectVideoCommand("stop", 0.0, id)
            }
        }
        listener.onAudioTakeover()
    }

    private val raopRtspServer = RaopRtspServer(
        listener = listener,
        configProvider = { activeConfig },
        mirrorReceiver = mirrorReceiver,
        connectionCrypto = ::newConnectionCrypto,
        sharedGenerationId = generationId,
        httpConnectionHandler = ::handleHttpStep,
        onPcm = { peak, durationMs ->
            audioTakeover.onPcm(peak, durationMs)?.let { decision ->
                // Leave the UDP thread, which holds the decoder lock.
                try {
                    takeoverExecutor.execute { presentAudio(decision) }
                } catch (_: RejectedExecutionException) {
                    Log.i(TAG, "Audio takeover ignored while the receiver stops")
                }
            }
        },
        onAudioDescribed = audioTakeover::onAudioDescribed,
        onAudioSession = audioTakeover::onAudioSession,
        onAudioStopped = audioTakeover::onAudioStopped,
        onAudioFlush = audioTakeover::onAudioFlush
    )

    override fun start(config: AirPlayServerConfig): Boolean {
        activeConfig = config
        if (running.get()) return true
        val socket = runCatching {
            openAirPlayListener(config.airPlayPort)
        }.onFailure {
            Log.e(TAG, "Failed to bind AirPlay control port ${config.airPlayPort}", it)
        }.getOrNull() ?: return false

        if (config.mirroringEnabled && !mirrorReceiver.start()) {
            runCatching { socket.close() }
            return false
        }
        if (!raopRtspServer.start()) {
            mirrorReceiver.stop()
            runCatching { socket.close() }
            return false
        }

        serverSocket = socket
        running.set(true)
        acceptThread = Thread({ acceptLoop(socket) }, "TVPlayAir-AirPlayHttp").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "AirPlay control HTTP server listening on port ${config.airPlayPort}")
        return true
    }

    override fun stop() {
        running.set(false)
        playbackEvents.clear()
        fcupRequests.reset()
        raopRtspServer.stop()
        mirrorReceiver.stop()
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        acceptThread?.let {
            it.interrupt()
            runCatching { it.join(500L) }
        }
        acceptThread = null
        clientExecutor.shutdownNow()
        takeoverExecutor.shutdownNow()
    }

    override fun updatePlaybackTelemetry(playbackId: Long, telemetry: DirectPlaybackTelemetry) {
        playbackEvents.update(playbackId, telemetry) { latestTelemetry.set(telemetry) }
    }

    override fun finishDirectPlayback(playbackId: Long, endedNaturally: Boolean) {
        playbackEvents.finish(playbackId, endedNaturally) {
            fcupRequests.reset()
            val last = latestTelemetry.get()
            val keepsItem = endedNaturally && last.durationSec > 0.0 && last.livePositionSec == null
            endedItem = currentItem.takeIf { keepsItem }
            endedItemOwner = currentItemOwner.takeIf { keepsItem }
            latestTelemetry.set(if (keepsItem) AirPlayPlaybackInfoFormatter.ended(last) else idleTelemetry)
            audioTakeover.onVideoEnded()
        }
    }

    private fun forgetEndedItem(sessionKey: AirPlayPlaybackEvents.SessionKey? = null) = synchronized(playbackEvents) {
        if (sessionKey != null && !ownsEndedItem(sessionKey)) return@synchronized
        if (endedItem != null) latestTelemetry.set(idleTelemetry)
        endedItem = null
        endedItemOwner = null
    }

    private fun ownsEndedItem(sessionKey: AirPlayPlaybackEvents.SessionKey): Boolean {
        val owner = endedItemOwner ?: return false
        return owner.peer == sessionKey.peer && (sessionKey.appleSessionId == null || owner == sessionKey)
    }

    private fun restartEndedItem(sessionKey: AirPlayPlaybackEvents.SessionKey, position: Double): Boolean =
        synchronized(playbackEvents) {
            val item = endedItem ?: return false
            if (!ownsEndedItem(sessionKey)) return false
            if (position >= latestTelemetry.get().durationSec - 1.0) return false
            startDirectPlayback(sessionKey, item.copy(startPosition = position), explicit = false)
        }

    /** Closing the control connection is what tells the phone that mirroring ended. */
    override fun stopMirroring() {
        mirrorReceiver.activeOwner()?.let(raopRtspServer::disconnect)
    }

    override fun currentGenerationId(): Int = generationId.get()

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client = socket.acceptNext { Log.w(TAG, "Unable to accept an AirPlay client", it) } ?: break
            try {
                clientExecutor.execute {
                    try {
                        handleClient(client)
                    } catch (error: IOException) {
                        Log.i(TAG, "AirPlay connection ended (${error.javaClass.simpleName})")
                    } catch (error: RuntimeException) {
                        // One malformed request must not take down the whole :session process.
                        Log.e(TAG, "AirPlay connection failed", error)
                    }
                }
            } catch (_: RejectedExecutionException) {
                Log.w(TAG, "Rejected AirPlay HTTP client: connection pool saturated")
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        enableSenderKeepAlive(client)
        client.use { sock ->
            newConnectionCrypto().use { crypto ->
                val input = BufferedInputStream(sock.getInputStream())
                var nextHeader: String? = null
                var modeIsRtsp = false
                var usedRtsp = false
                var rtspEndReason = "rtsp_server_stopped"
                activeSockets.add(sock)
                try {
                    while (running.get()) {
                        if (modeIsRtsp) {
                            usedRtsp = true
                            val step = raopRtspServer.handleConnectionStep(sock, input, crypto, nextHeader)
                            rtspEndReason = step.endReason
                            nextHeader = step.httpHandoffHeader
                            if (nextHeader == null) break
                            modeIsRtsp = false
                        } else {
                            nextHeader = handleHttpStep(sock, input, crypto, nextHeader)
                            if (nextHeader == null) break
                            modeIsRtsp = true
                        }
                    }
                } finally {
                    if (usedRtsp) raopRtspServer.finishControlSession(crypto, rtspEndReason)
                    activeSockets.remove(sock)
                    if (latestControlSocket === sock) latestControlSocket = null
                }
            }
        }
    }

    // The latest control connection of the app that owns the TV. Other idle ones still time out.
    @Volatile
    private var latestControlSocket: Socket? = null

    private val currentRequestProtocol = ThreadLocal<String>()
    private val currentRequestCSeq = ThreadLocal<String?>()

    internal fun handleHttpStep(
        sock: Socket,
        input: BufferedInputStream,
        crypto: AirPlayConnectionCrypto,
        firstHeader: String? = null
    ): String? {
        sock.soTimeout = CLIENT_SO_TIMEOUT_MS
        sock.tcpNoDelay = true
        val output = sock.getOutputStream()
        val peer = sock.inetAddress?.hostAddress ?: "unknown"
        var pendingHeader = firstHeader
        var awaitingNextFcupRequest = false
        val addedSocket = activeSockets.add(sock)
        try {
            while (running.get()) {
                val headerText = pendingHeader
                    ?: readAirPlayHttpHeader(
                        input = input,
                        allowIdleTimeout = awaitingNextFcupRequest,
                        keepIdleConnection = {
                            // A locked or paused iPhone can stay silent while the TV keeps playing.
                            running.get() && (mirrorReceiver.hasRecentVideo(crypto) ||
                                (latestControlSocket === sock && playbackEvents.isSessionOpenFor(peer)))
                        }
                    )?.toString(StandardCharsets.UTF_8)
                    ?: break
                pendingHeader = null

                val firstLine = headerText.substringBefore("\r\n")
                if (RtspMessageParser.isRtspRequestLine(firstLine) &&
                    !RaopRtspServer.isDirectVideoControlRequest(firstLine)
                ) {
                    return headerText
                }
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) break

                val requestParts = lines[0].split(' ')
                if (requestParts.size < 2) break
                val method = requestParts[0].uppercase(Locale.US)
                val fullPath = requestParts[1]
                val path = fullPath.substringBefore('?')

                val headers = mutableMapOf<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                            line.substring(colon + 1).trim()
                    }
                }

                val dacpId = headers["dacp-id"].orEmpty()
                val activeRemote = headers["active-remote"].orEmpty()
                val userAgent = headers["user-agent"].orEmpty().ifBlank { "Apple Device" }
                val contentType = headers["content-type"].orEmpty()
                val isRtsp = RtspMessageParser.isRtspRequestLine(firstLine)
                val cseq = headers["cseq"]
                currentRequestProtocol.set(if (isRtsp) "RTSP/1.0" else "HTTP/1.1")
                currentRequestCSeq.set(cseq)
                val contentLength = airPlayContentLength(lines, MAX_BODY_BYTES)
                if (contentLength == null) {
                    writeResponse(output, 400, "Bad Request")
                    break
                }
                val body = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
                if (body.size != contentLength) break
                Log.i(TAG, "<- $peer $method $path (proto=${if (isRtsp) "RTSP/1.0" else "HTTP/1.1"} cseq=${cseq ?: "-"} ct=$contentType len=${body.size})")

                val sessionId = headers["x-apple-session-id"]?.takeIf { value ->
                    value.length in 1..128 && value.all { it in '!'..'~' }
                }
                val isLoopback = sock.inetAddress?.isLoopbackAddress == true
                val sessionKey = AirPlayPlaybackEvents.SessionKey(peer, sessionId)
                val isControl = !path.startsWith("/__fcup/") && path != "/reverse"
                if (isControl && playbackEvents.mayControl(sessionKey)) latestControlSocket = sock
                if (method == "POST" && path == "/reverse") {
                    if (!crypto.pairing.isVerified && !isLoopback) {
                        Log.w(TAG, "Rejected unverified POST /reverse from $peer")
                        writeResponse(output, 403, "Forbidden")
                        return null
                    }
                    handleReverseChannel(sock, input, output, sessionKey)
                    return null
                }
                val keepAlive = !headers["connection"].equals("close", ignoreCase = true)
                try {
                    dispatchRequest(method, path, fullPath, body, output, sessionKey, crypto, isLoopback, peer)
                    // This request can have started the playback.
                    if (isControl && playbackEvents.mayControl(sessionKey)) {
                        latestControlSocket = sock
                        if (dacpId.isNotEmpty() && activeRemote.isNotEmpty()) {
                            listener.onClientConnected(userAgent, dacpId, activeRemote, sock.inetAddress)
                        }
                    }
                } finally {
                    currentRequestProtocol.remove()
                    currentRequestCSeq.remove()
                }
                if (!keepAlive) break
                awaitingNextFcupRequest = isLoopback &&
                    method == "GET" && path.startsWith("/__fcup/")
            }
        } finally {
            currentRequestProtocol.remove()
            currentRequestCSeq.remove()
            if (addedSocket) {
                activeSockets.remove(sock)
                if (latestControlSocket === sock) latestControlSocket = null
            }
        }
        return null
    }

    private fun handleReverseChannel(
        socket: Socket,
        input: BufferedInputStream,
        output: OutputStream,
        key: AirPlayPlaybackEvents.SessionKey
    ) {
        val channel = AirPlayPlaybackEvents.Channel(key, socket)
        playbackEvents.attach(channel, ::repeatPendingFcupRequests)
        try {
            socket.soTimeout = EVENT_ACK_TIMEOUT_MS
            val cseq = currentRequestCSeq.get()
            val responseHeaders = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                if (!cseq.isNullOrBlank()) {
                    append("CSeq: ").append(cseq).append("\r\n")
                }
                append("Upgrade: PTTH/1.0\r\nConnection: Upgrade\r\n\r\n")
            }
            output.write(responseHeaders.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            while (running.get() && !socket.isClosed) {
                val event = channel.events.poll(1, TimeUnit.SECONDS) ?: continue
                val fcupId = event.fcupRequestId
                val fcup = if (fcupId != null) fcupRequests.pending(fcupId) ?: continue else null
                val reqBytes = event.request(key.appleSessionId)
                Log.i(TAG, "-> /reverse POST /event (${reqBytes.size}B fcup=${event.customXmlBody != null})")
                output.write(reqBytes)
                output.flush()
                fcup?.markWritten()
                val acknowledgement = try {
                    readAirPlayHttpHeader(input)?.toString(StandardCharsets.US_ASCII)
                } catch (error: IOException) {
                    Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=reverse id=${event.playbackId} event=ack_read_failed request=${fcupId ?: "-"} " +
                            "error=${error.javaClass.simpleName}")
                    throw error
                }
                if (acknowledgement == null) {
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=reverse id=${event.playbackId} event=closed reason=eof request=${fcupId ?: "-"}")
                    break
                }
                val firstAckLine = acknowledgement.substringBefore("\r\n")
                Log.i(TAG, "<- /reverse ack: $firstAckLine")
                if (!isAirPlayReverseAck(firstAckLine)) {
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=reverse id=${event.playbackId} event=closed reason=invalid_ack request=${fcupId ?: "-"}")
                    break
                }
                fcup?.markAcknowledged()
                val ackLen = airPlayContentLength(acknowledgement.split("\r\n"), MAX_BODY_BYTES) ?: break
                if (!drainAirPlayBody(input, ackLen)) break
                if (event.closeAfterDelivery) break
            }
        } finally {
            playbackEvents.detach(channel, ::repeatPendingFcupRequests)
        }
    }

    private fun buildLocalFcupProxyUrl(customUrl: String, playbackId: Long): String {
        val encoded = URLEncoder.encode(customUrl, StandardCharsets.UTF_8.name())
        return "http://127.0.0.1:${activeConfig.airPlayPort}/__fcup/$playbackId/playlist.m3u8?url=$encoded"
    }

    private fun startDirectPlayback(
        sessionKey: AirPlayPlaybackEvents.SessionKey,
        parsed: ParsedDirectPlayRequest,
        explicit: Boolean = true
    ): Boolean {
        return playbackEvents.start(sessionKey, explicit, parsed.uuid, onMirrorRetired = {
            Log.i(TAG, "Closing active mirroring stream for direct video")
            mirrorReceiver.closeActiveStream("direct_handoff")
            activeMirrorGeneration?.let(listener::onMirrorStreamEnded)
            activeMirrorGeneration = null
        }) { playbackId ->
            currentItem = parsed
            currentItemOwner = sessionKey
            endedItem = null
            endedItemOwner = null
            audioTakeover.onVideoStarted()
            fcupRequests.reset(playbackId)
            latestTelemetry.set(idleTelemetry.copy(isBuffering = true))
            val playableUrl = if (parsed.url.startsWith("http://", ignoreCase = true) ||
                parsed.url.startsWith("https://", ignoreCase = true)
            ) parsed.url else buildLocalFcupProxyUrl(parsed.url, playbackId)
            Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=airplay id=$playbackId event=accepted")
            listener.onDirectVideoUrl(playableUrl, parsed.startPosition, playbackId)
        }
    }

    private fun handleFcupResponsePlist(
        bodyBytes: ByteArray,
        sessionKey: AirPlayPlaybackEvents.SessionKey
    ): Boolean {
        val root = BinaryPlistParser.parse(bodyBytes) as? Map<*, *> ?: return false
        val params = (root["params"] as? Map<*, *>) ?: (root["request"] as? Map<*, *>) ?: root
        val reqId = ((params["FCUP_Response_RequestID"]
            ?: params["FCUP_Response_ID"]
            ?: params["requestID"]
            ?: root["FCUP_Response_RequestID"]
            ?: root["FCUP_Response_ID"]) as? Number)?.toInt()
        val respUrl = ((params["FCUP_Response_URL"]
            ?: params["URL"]
            ?: params["url"]
            ?: root["FCUP_Response_URL"]) as? String)?.trim()?.takeIf(String::isNotEmpty)
        if (reqId == null && respUrl == null) return false
        val identifiedFcupResponse = params.containsKey("FCUP_Response_RequestID") ||
            params.containsKey("FCUP_Response_ID") || root.containsKey("FCUP_Response_RequestID") ||
            root.containsKey("FCUP_Response_ID") ||
            params.containsKey("FCUP_Response_URL") || root.containsKey("FCUP_Response_URL")
        val senderStatus = ((params["FCUP_Response_StatusCode"]
            ?: params["statusCode"]
            ?: root["FCUP_Response_StatusCode"]) as? Number)?.toInt()?.takeIf { it in 400..599 }
        if (senderStatus != null && identifiedFcupResponse) {
            if (!playbackEvents.mayControl(sessionKey)) {
                Log.i(TAG, "Ignoring FCUP error from non-controlling session id=$reqId")
                return true
            }
            if (!fcupRequests.complete(reqId, respUrl, null, senderStatus, ::repeatFcupRequest)) {
                Log.i(TAG, "Ignoring unmatched FCUP error id=$reqId")
            }
            return true
        }
        val rawData = params["FCUP_Response_Data"]
            ?: params["data"]
            ?: root["FCUP_Response_Data"]
            ?: findFirstByteArrayInMap(params)
        val rawBytes = when (rawData) {
            is ByteArray -> rawData
            is String -> rawData.toByteArray(StandardCharsets.UTF_8)
            else -> null
        }
        if (rawBytes == null && !identifiedFcupResponse) return false
        if (!playbackEvents.mayControl(sessionKey)) {
            Log.i(TAG, "Ignoring FCUP response from non-controlling session id=$reqId")
            return true
        }

        val dataBytes = rawBytes?.let { decodeFcupPayload(it, MAX_BODY_BYTES) }

        if (dataBytes == null || dataBytes.isEmpty()) {
            val dataState = when (rawData) {
                null -> "missing"
                is String, is ByteArray -> if (rawBytes?.isNotEmpty() == true) "invalid_or_oversize" else "empty"
                else -> "unsupported_type"
            }
            Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=fcup event=sender_payload_unusable request=${reqId ?: "-"} data=$dataState")
        } else {
            Log.i(TAG, "<- FCUP response id=$reqId len=${dataBytes.size}")
        }

        if (!fcupRequests.complete(reqId, respUrl, dataBytes, askAgain = ::repeatFcupRequest)) {
            Log.i(TAG, "Ignoring unmatched FCUP response id=$reqId")
        }
        return true
    }

    private fun repeatPendingFcupRequests() {
        fcupRequests.askAllAgain().forEach(::repeatFcupRequest)
    }

    private fun repeatFcupRequest(request: FcupRequests.Request) {
        val sent = playbackEvents.withPlayback(request.playbackId) {
            playbackEvents.sendFcupRequest(request.url, request.id)
        } == true
        Log.i(PLAYBACK_DIAGNOSTICS_TAG,
            "route=fcup id=${request.playbackId} event=asked_again request=${request.id} sent=$sent")
        if (!sent) fcupRequests.fail(request.id, "FCUP request could not be repeated")
    }

    private fun findFirstByteArrayInMap(map: Map<*, *>): ByteArray? {
        for ((k, v) in map) {
            val keyStr = k as? String ?: continue
            if (keyStr.contains("data", ignoreCase = true) && v is ByteArray && v.isNotEmpty()) {
                return v
            }
        }
        return null
    }

    private fun expandYtCondensedM3u8(m3u8Text: String): String {
        if (!m3u8Text.contains("#YT-EXT-CONDENSED-")) return m3u8Text
        var baseUri: String? = null
        var params: List<String> = emptyList()
        var prefix: String? = null
        val baseUriRegex = Regex("""BASE-URI="([^"]+)"""")
        val paramsRegex = Regex("""PARAMS="([^"]+)"""")
        val prefixRegex = Regex("""PREFIX="([^"]+)"""")
        return buildString {
            for (rawLine in m3u8Text.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("#YT-EXT-CONDENSED-URL:") || trimmed.startsWith("#YT-EXT-CONDENSED-URI:")) {
                    baseUri = baseUriRegex.find(trimmed)?.groupValues?.getOrNull(1)
                    params = paramsRegex.find(trimmed)?.groupValues?.getOrNull(1)
                        ?.split(',')
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                    prefix = prefixRegex.find(trimmed)?.groupValues?.getOrNull(1)
                    continue
                }
                val activeBase = baseUri
                val activePrefix = prefix
                if (activeBase != null && activePrefix != null && params.isNotEmpty() &&
                    !trimmed.startsWith("#") && trimmed.startsWith(activePrefix)
                ) {
                    val rest = trimmed.removePrefix(activePrefix)
                    val parts = rest.split('/')
                    val sb = StringBuilder(activeBase)
                    val count = minOf(params.size, parts.size)
                    for (i in 0 until count) {
                        sb.append('/').append(params[i]).append('/').append(parts[i])
                    }
                    for (i in count until parts.size) {
                        sb.append('/').append(parts[i])
                    }
                    append(sb.toString()).append('\n')
                } else {
                    append(rawLine).append('\n')
                }
            }
        }
    }

    private fun rewriteM3u8EntryUrl(baseUrl: String, rawUri: String, playbackId: Long): String {
        val resolved = resolveHlsReference(baseUrl, rawUri)
        return if (resolved.startsWith("http://", ignoreCase = true) ||
            resolved.startsWith("https://", ignoreCase = true)
        ) {
            resolved
        } else {
            buildLocalFcupProxyUrl(resolved, playbackId)
        }
    }

    private fun rewriteM3u8ForFcupProxy(m3u8Text: String, baseUrl: String, playbackId: Long): String {
        val expandedText = expandYtCondensedM3u8(m3u8Text)
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        return buildString {
            for (rawLine in expandedText.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) {
                    append("\n")
                    continue
                }
                if (line.startsWith("#")) {
                    val rewrittenTag = uriAttrRegex.replace(rawLine) { match ->
                        """URI="${rewriteM3u8EntryUrl(baseUrl, match.groupValues[1], playbackId)}""""
                    }
                    append(rewrittenTag).append("\n")
                } else {
                    append(rewriteM3u8EntryUrl(baseUrl, line, playbackId)).append("\n")
                }
            }
        }
    }

    private fun dispatchRequest(
        method: String,
        path: String,
        fullPath: String,
        bodyBytes: ByteArray,
        output: OutputStream,
        sessionKey: AirPlayPlaybackEvents.SessionKey,
        crypto: AirPlayConnectionCrypto,
        isLoopback: Boolean,
        peer: String
    ) {
        when {
            method == "GET" && path.startsWith("/__fcup/") -> {
                if (!isLoopback) {
                    Log.w(TAG, "Rejected non-loopback /__fcup/ request from $peer")
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                val playbackId = path.removePrefix("/__fcup/").substringBefore('/').toLongOrNull()
                val query = fullPath.substringAfter('?', "")
                val encodedUrl = query.split('&')
                    .firstOrNull { it.startsWith("url=") }
                    ?.substringAfter("url=", "")
                    .orEmpty()
                val targetUrl = runCatching {
                    URLDecoder.decode(encodedUrl, StandardCharsets.UTF_8.name())
                }.getOrDefault("")
                if (targetUrl.isBlank() || playbackId == null || !isAllowedFcupTargetUrl(targetUrl)) {
                    writeResponse(output, 400, "Bad Request")
                    return
                }
                val reverseReady = playbackEvents.reverseSignal(playbackId)
                if (reverseReady == null) {
                    writeResponse(output, 410, "Gone")
                    return
                }
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FCUP_TIMEOUT_MS)
                val ready = runCatching { reverseReady.get(FCUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                if (ready.isFailure) {
                    val active = playbackEvents.reverseSignal(playbackId) != null
                    if (active) {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=fcup id=$playbackId event=reverse_unavailable")
                        writeResponse(output, 504, "Gateway Timeout")
                    } else writeResponse(output, 410, "Gone")
                    return
                }
                // Match the lock order used by startDirectPlayback.
                val pending = playbackEvents.withPlayback(playbackId) {
                    fcupRequests.acquire(playbackId, targetUrl) { id ->
                        playbackEvents.sendFcupRequest(targetUrl, id).also { sent ->
                            Log.i(TAG, "-> FCUP request id=$id sent=$sent")
                        }
                    }
                }
                if (pending == null) {
                    val active = playbackEvents.reverseSignal(playbackId) != null
                    if (active) {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=fcup id=$playbackId event=enqueue_failed")
                        writeResponse(output, 503, "Service Unavailable")
                    } else writeResponse(output, 410, "Gone")
                    return
                }
                val response = runCatching {
                    pending.result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                }
                val dataBytes = response.getOrElse { error ->
                    fcupRequests.cancel(pending)
                    val senderFailure = error.cause as? FcupRequests.SenderHttpError
                    if (playbackEvents.reverseSignal(playbackId) == null) {
                        writeResponse(output, 410, "Gone", fcupRequestId = pending.id)
                    } else if (senderFailure != null) {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                            "route=fcup id=$playbackId event=sender_http_error request=${pending.id} " +
                                "status=${senderFailure.status}")
                        val (status, reason) = when (senderFailure.status) {
                            403 -> 403 to "Forbidden"
                            404 -> 404 to "Not Found"
                            429 -> 429 to "Too Many Requests"
                            503 -> 503 to "Service Unavailable"
                            504 -> 504 to "Gateway Timeout"
                            else -> 502 to "Bad Gateway"
                        }
                        writeResponse(output, status, reason, fcupRequestId = pending.id)
                    } else if (error.cause is FcupRequests.MissingResponseData) {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                            "route=fcup id=$playbackId event=response_empty request=${pending.id}")
                        writeResponse(output, 502, "Bad Gateway", fcupRequestId = pending.id)
                    } else {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                            "route=fcup id=$playbackId event=wait_failed request=${pending.id} " +
                                "delivery=${pending.delivery} error=${error.javaClass.simpleName}")
                        writeResponse(output, 504, "Gateway Timeout", fcupRequestId = pending.id)
                    }
                    return
                }
                if (hasFcupPlaylistHeader(dataBytes)) {
                    val playlist = dataBytes.toString(StandardCharsets.UTF_8)
                    val rewritten = rewriteM3u8ForFcupProxy(playlist, targetUrl, playbackId)
                    Log.i(TAG, "-> /__fcup 200 OK m3u8 (${rewritten.length}B) id=${pending.id}")
                    writeResponse(output, 200, "OK", "application/vnd.apple.mpegurl", rewritten)
                } else {
                    Log.i(TAG, "-> /__fcup 200 OK binary (${dataBytes.size}B) id=${pending.id}")
                    writeBinaryResponse(output, 200, "OK", "application/octet-stream", dataBytes)
                }
            }
            method == "POST" && path == "/pair-setup" -> {
                val reply = crypto.pairing.handlePairSetup(bodyBytes)
                if (reply != null) {
                    Log.i(TAG, "-> /pair-setup 200 OK (${reply.size}B)")
                    writeBinaryResponse(output, 200, "OK", "application/octet-stream", reply)
                } else {
                    Log.w(TAG, "-> /pair-setup 400 (len=${bodyBytes.size})")
                    writeResponse(output, 400, "Bad Request")
                }
            }
            method == "POST" && path == "/pair-verify" -> {
                val reply = crypto.pairing.handlePairVerify(bodyBytes)
                if (reply != null) {
                    Log.i(TAG, "-> /pair-verify 200 OK (${reply.size}B verified=${crypto.pairing.isVerified})")
                    writeBinaryResponse(output, 200, "OK", "application/octet-stream", reply)
                } else {
                    Log.w(TAG, "-> /pair-verify 403 Forbidden (len=${bodyBytes.size})")
                    writeResponse(output, 403, "Forbidden")
                }
            }
            method == "POST" && path == "/fp-setup" -> {
                val reply = crypto.fairPlay.handleFpSetup(bodyBytes)
                if (reply != null) {
                    Log.i(TAG, "-> /fp-setup 200 OK (${reply.size}B)")
                    writeBinaryResponse(output, 200, "OK", "application/octet-stream", reply)
                } else {
                    Log.w(TAG, "-> /fp-setup 400 Bad Request (len=${bodyBytes.size})")
                    writeResponse(output, 400, "Bad Request")
                }
            }
            method == "POST" && path == "/play" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    Log.w(TAG, "Rejected unverified POST /play from $peer")
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                val parsed = AirPlayHttpRequestParser.parsePlayBody(bodyBytes)
                if (parsed != null) {
                    startDirectPlayback(sessionKey, parsed)
                    Log.i(
                        TAG,
                        "-> /play 200 OK startPosition=${parsed.startPosition}"
                    )
                    writeResponse(output, 200, "OK")
                } else {
                    Log.w(TAG, "-> /play had no direct URL (${bodyBytes.size}B)")
                    writeResponse(output, 200, "OK")
                }
            }
            method == "POST" && path == "/action" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    Log.w(TAG, "Rejected unverified POST /action from $peer")
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                if (AirPlayHttpRequestParser.isPlaylistRemoval(bodyBytes)) {
                    // The sender follows with /stop or a new /play when playback itself changes.
                    synchronized(playbackEvents) {
                        if (ownsEndedItem(sessionKey)) {
                            endedItem = null
                            endedItemOwner = null
                        }
                    }
                    Log.i(TAG, "-> /action playlistRemove 200 OK")
                    writeResponse(output, 200, "OK")
                } else if (handleFcupResponsePlist(bodyBytes, sessionKey)) {
                    writeResponse(output, 200, "OK")
                } else {
                    val parsed = AirPlayHttpRequestParser.parsePlayBody(bodyBytes)
                    if (parsed != null && startDirectPlayback(sessionKey, parsed, explicit = false)) {
                        Log.i(TAG, "-> /action started direct video pos=${parsed.startPosition}")
                    } else {
                        Log.i(TAG, "-> /action 200 OK (${bodyBytes.size}B)")
                    }
                    writeResponse(output, 200, "OK")
                }
            }
            method == "GET" && path == "/scrub" -> {
                val t = latestTelemetry.get()
                val scrubBody = String.format(
                    Locale.US,
                    "duration: %.6f\r\nposition: %.6f\r\n",
                    AirPlayPlaybackInfoFormatter.reportedDuration(t),
                    AirPlayPlaybackInfoFormatter.reportedPosition(t)
                )
                writeResponse(output, 200, "OK", "text/parameters", scrubBody)
            }
            method == "POST" && path == "/scrub" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                val position = AirPlayHttpRequestParser.parseQueryDouble(fullPath, "position")
                if (position != null) {
                    if (!restartEndedItem(sessionKey, position)) playbackEvents.control(sessionKey) { id ->
                        val target = AirPlayPlaybackInfoFormatter.positionInWindow(latestTelemetry.get(), position)
                        listener.onDirectVideoCommand("seek", target, id)
                    }
                    writeResponse(output, 200, "OK")
                } else {
                    writeResponse(output, 400, "Bad Request")
                }
            }
            method == "POST" && path == "/rate" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                val rate = AirPlayHttpRequestParser.parseQueryDouble(fullPath, "value")
                if (rate != null) {
                    Log.i(TAG, "AirPlay playback rate=$rate")
                    playbackEvents.control(sessionKey) { id ->
                        listener.onDirectVideoCommand(if (rate > 0.0) "play" else "pause", rate, id)
                    }
                    writeResponse(output, 200, "OK")
                } else {
                    writeResponse(output, 400, "Bad Request")
                }
            }
            method == "POST" && path == "/stop" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                forgetEndedItem(sessionKey)
                playbackEvents.control(sessionKey, stop = true) { id ->
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=direct id=$id event=sender_stop")
                    audioTakeover.onVideoEnded()
                    fcupRequests.reset()
                    latestTelemetry.set(idleTelemetry)
                    listener.onDirectVideoCommand("stop", 0.0, id)
                }
                writeResponse(output, 200, "OK")
            }
            method == "GET" && path == "/info" -> {
                val cfg = activeConfig
                val info = AirPlayInfoPlist.formatInfoBinary(
                    deviceId = cfg.deviceId,
                    maxWidth = cfg.maxWidth,
                    maxHeight = cfg.maxHeight,
                    hevcEnabled = cfg.hevcEnabled,
                    maxFps = cfg.maxFps,
                    mirroringEnabled = cfg.mirroringEnabled
                )
                Log.i(TAG, "-> /info 200 OK bplist00 (${info.size}B)")
                writeBinaryResponse(output, 200, "OK", "application/x-apple-binary-plist", info)
            }
            method == "GET" && path == "/server-info" -> {
                val info = AirPlayInfoPlist.formatServerInfoXml(activeConfig.deviceId, activeConfig.mirroringEnabled)
                Log.i(TAG, "-> GET /server-info 200 OK (${info.length}B)")
                writeResponse(output, 200, "OK", "text/x-apple-plist+xml", info)
            }
            method == "GET" && path == "/playback-info" -> {
                val plist = AirPlayPlaybackInfoFormatter.formatPlist(latestTelemetry.get())
                writeResponse(output, 200, "OK", "text/x-apple-plist+xml", plist)
            }
            method == "PUT" && path == "/setProperty" -> {
                if (!crypto.pairing.isVerified && !isLoopback) {
                    writeResponse(output, 403, "Forbidden")
                    return
                }
                if (!handleFcupResponsePlist(bodyBytes, sessionKey)) {
                    val parsed = AirPlayHttpRequestParser.parsePlayBody(bodyBytes)
                    if (parsed != null && startDirectPlayback(sessionKey, parsed, explicit = false)) {
                        Log.i(TAG, "-> PUT /setProperty started direct video")
                    } else if (fullPath.contains("selectedMediaArray", ignoreCase = true)) {
                        Log.i(TAG, "-> PUT /setProperty selectedMediaArray (${bodyBytes.size}B)")
                    }
                }
                val reply = BinaryPlistWriter.encode(mapOf("errorCode" to 0L))
                Log.i(TAG, "-> PUT /setProperty 200 OK")
                writeBinaryResponse(output, 200, "OK", "application/x-apple-binary-plist", reply)
            }
            (method == "GET" || method == "POST") && path == "/getProperty" -> {
                val reply = BinaryPlistWriter.encode(mapOf("errorCode" to 0L))
                Log.i(TAG, "-> $method /getProperty 200 OK")
                writeBinaryResponse(output, 200, "OK", "application/x-apple-binary-plist", reply)
            }
            method == "POST" && path in setOf("/audioMode", "/fp-setup2", "/feedback") -> {
                Log.i(TAG, "-> POST $path 200 OK")
                writeResponse(output, 200, "OK")
            }
            else -> {
                Log.w(TAG, "-> $method $path 404 Not Found")
                writeResponse(output, 404, "Not Found")
            }
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) buffer else buffer.copyOf(offset)
    }

    private fun writeResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String = "text/plain",
        body: String = "",
        fcupRequestId: Int? = null
    ) {
        writeBinaryResponse(
            output,
            statusCode,
            reason,
            contentType,
            body.toByteArray(StandardCharsets.UTF_8),
            fcupRequestId
        )
    }

    private fun writeBinaryResponse(
        output: OutputStream,
        statusCode: Int,
        reason: String,
        contentType: String,
        bodyBytes: ByteArray,
        fcupRequestId: Int? = null
    ) {
        val protocol = currentRequestProtocol.get() ?: "HTTP/1.1"
        val cseq = currentRequestCSeq.get()
        val headers = buildString {
            append(protocol).append(' ').append(statusCode).append(' ').append(reason).append("\r\n")
            if (protocol == "RTSP/1.0") {
                append("Server: AirTunes/366.0\r\n")
            }
            if (!cseq.isNullOrBlank()) {
                append("CSeq: ").append(cseq).append("\r\n")
            }
            if (fcupRequestId != null) append(FCUP_REQUEST_HEADER).append(": ").append(fcupRequestId).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }
}

internal fun readAirPlayHttpHeader(
    input: BufferedInputStream,
    allowIdleTimeout: Boolean = false,
    keepIdleConnection: () -> Boolean = { false }
): ByteArray? {
    val out = ByteArrayOutputStream()
    var matched = 0
    while (out.size() < 16 * 1024) {
        val b = try {
            input.read()
        } catch (error: SocketTimeoutException) {
            if (out.size() == 0) {
                if (allowIdleTimeout) return null
                if (keepIdleConnection()) continue
            }
            throw error
        }
        if (b == -1) return null
        out.write(b)
        matched = when {
            (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
            (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
            b == '\r'.code -> 1
            else -> 0
        }
        if (matched == 4) return out.toByteArray()
    }
    return null
}


internal fun isAirPlayReverseAck(statusLine: String): Boolean {
    val fields = statusLine.split(' ', limit = 3)
    return fields.getOrNull(1) == "200" && when (fields.first()) {
        "HTTP/1.1", "RTSP/1.0", "EVENT/1.0" -> true
        else -> false
    }
}


internal fun isAllowedFcupTargetUrl(url: String): Boolean {
    val scheme = url.substringBefore("://", "").lowercase(Locale.US)
    if (scheme.isEmpty()) return false
    return scheme !in setOf("file", "content", "javascript", "data", "about")
}

internal fun hasFcupPlaylistHeader(data: ByteArray): Boolean {
    val start = data.indexOfFirst { it != 0x20.toByte() && it != 0x09.toByte() &&
        it != 0x0D.toByte() && it != 0x0A.toByte() }
    val header = "#EXTM3U"
    return start >= 0 && data.size - start >= header.length &&
        header.indices.all { data[start + it] == header[it].code.toByte() }
}


/** AirPlay's HTTP-like endpoints receive fixed-length bodies. */
internal fun airPlayContentLength(lines: List<String>, limit: Int): Int? {
    var length: Int? = null
    for (index in 1 until lines.size) {
        val line = lines[index]
        val name = line.substringBefore(':').trim()
        if (name.equals("Transfer-Encoding", ignoreCase = true)) return null
        if (!name.equals("Content-Length", ignoreCase = true)) continue
        val value = line.substringAfter(':', "").trim()
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        val parsed = value.toIntOrNull()?.takeIf { it <= limit } ?: return null
        if (length != null && length != parsed) return null
        length = parsed
    }
    return length ?: 0
}

internal fun drainAirPlayBody(input: BufferedInputStream, length: Int): Boolean {
    if (length == 0) return true
    val scratch = ByteArray(minOf(length, 8192))
    var remaining = length
    while (remaining > 0) {
        val count = input.read(scratch, 0, minOf(remaining, scratch.size))
        if (count <= 0) return false
        remaining -= count
    }
    return true
}

internal fun decodeFcupPayload(bytes: ByteArray, limit: Int): ByteArray? {
    if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) {
        return bytes.takeIf { it.size <= limit }
    }
    return try {
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val decoded = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                if (count > limit - decoded.size()) return null
                decoded.write(buffer, 0, count)
            }
            decoded.toByteArray()
        }
    } catch (_: IOException) {
        null
    }
}
