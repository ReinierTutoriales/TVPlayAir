package com.tvplayair.receiver.session

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * AirPlay/RAOP RTSP control server (default port 5000) isolated inside :session.
 * Handles OPTIONS, GET /info, ANNOUNCE, SETUP, RECORD, GET_PARAMETER, SET_PARAMETER,
 * FLUSH and TEARDOWN, and drives RaopAudioRtpReceiver for 48 kHz PCM audio ingest.
 */
internal class RaopRtspServer(
    private val listener: AirPlayProtocolListener,
    private val configProvider: () -> AirPlayServerConfig,
    private val mirrorReceiver: AirPlayMirrorStreamReceiver? = null,
    private val connectionCrypto: () -> AirPlayConnectionCrypto,
    private val sharedGenerationId: AtomicInteger = AtomicInteger(1),
    private val httpConnectionHandler: ((Socket, BufferedInputStream, AirPlayConnectionCrypto, String) -> String?)? = null,
    onPcm: (peak: Int, durationMs: Double) -> Unit = { _, _ -> },
    private val onAudioDescribed: () -> Unit = {},
    private val onAudioSession: (ofMirroring: Boolean) -> Unit = {},
    private val onAudioStopped: () -> Unit = {},
    private val onAudioFlush: () -> Unit = {}
) {
    internal data class ConnectionStep(val httpHandoffHeader: String?, val endReason: String)

    companion object {
        private const val ARTWORK_SIDE = 1_080
        private const val MAX_ARTWORK_BYTES = 2 * 1024 * 1024
        private const val TAG = "RaopRtspServer"
        const val DEFAULT_RAOP_PORT = 5000
        private const val MAX_HEADER_BYTES = 16 * 1024
        // Covers in full quality often exceed 512 KB. A larger body is drained and lost.
        private const val MAX_BUFFERED_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_DRAIN_BODY_BYTES = 16 * 1024 * 1024
        private const val CLIENT_SO_TIMEOUT_MS = 30_000
        private const val PUBLIC_METHODS =
            "ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"
        private val VIDEO_CONTROL_PATHS = setOf(
            "/server-info",
            "/reverse",
            "/play",
            "/action",
            "/scrub",
            "/rate",
            "/stop",
            "/playback-info",
            "/setProperty",
            "/getProperty",
            "/fp-setup2",
            "/feedback",
            "/audioMode"
        )

        fun isDirectVideoControlRequest(firstLine: String): Boolean {
            val parts = firstLine.trim().split(' ')
            val path = parts.getOrNull(1)?.substringBefore('?') ?: return false
            return path in VIDEO_CONTROL_PATHS
        }
    }

    private val running = AtomicBoolean(false)
    private val generationId = sharedGenerationId
    private val nowPlaying = RaopNowPlayingSession(nowMs = SystemClock::elapsedRealtime) { metadata ->
        listener.onNowPlaying(metadata, generationId.get())
    }
    private val artworkExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TVPlayAir-ArtworkPrep").apply { isDaemon = true }
    }
    private val clientExecutor = ThreadPoolExecutor(
        4,
        24,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue()
    ) { runnable ->
        Thread(runnable, "TVPlayAir-RtspClient").apply { isDaemon = true }
    }
    private val audioReceiver = RaopAudioRtpReceiver(
        onPcm = onPcm,
        onSoundStopped = { source, quietMs -> updateNowPlaying { onSoundStopped(source, quietMs) } },
        onSoundReturned = { source, lostMs -> updateNowPlaying { onSoundReturned(source, lostMs) } }
    )

    /** The audio thread must not wait for [nowPlaying], whose owner can be waiting for that thread to end. */
    private fun updateNowPlaying(update: RaopNowPlayingSession.() -> Unit) {
        try {
            artworkExecutor.execute { nowPlaying.update() }
        } catch (_: RejectedExecutionException) {
            Log.i(TAG, "Playback state ignored while the receiver stops")
        }
    }

    private val activeSockets = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())
    private val controlSockets = java.util.concurrent.ConcurrentHashMap<AirPlayConnectionCrypto, Socket>()
    private val timingAndEventServers = AirPlayTimingAndEventServers { peer ->
        hasActiveControlSocket(peer)
    }

    internal fun hasActiveControlSocket(peer: InetAddress): Boolean =
        controlSockets.values.any { !it.isClosed && it.inetAddress == peer } ||
            activeSockets.any { !it.isClosed && it.inetAddress == peer }

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var currentVolumeDb: Float = 0.0f
    private var volumeOwner: AirPlayConnectionCrypto? = null // Guarded by nowPlaying.
    private var acceptThread: Thread? = null

    fun start(port: Int = DEFAULT_RAOP_PORT): Boolean {
        if (running.get()) return true
        val socket = runCatching {
            openAirPlayListener(port)
        }.onFailure {
            Log.e(TAG, "Failed to bind RAOP RTSP port $port", it)
        }.getOrNull() ?: return false

        if (!timingAndEventServers.start()) {
            runCatching { socket.close() }
            return false
        }
        serverSocket = socket
        running.set(true)
        acceptThread = Thread({ acceptLoop(socket) }, "TVPlayAir-RaopRtsp").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "RAOP RTSP server listening on port $port")
        return true
    }

    fun stop() {
        running.set(false)
        synchronized(nowPlaying) {
            nowPlaying.clear()
            audioReceiver.stop()
            onAudioStopped()
        }
        timingAndEventServers.stop()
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
        artworkExecutor.shutdownNow()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client = socket.acceptNext { Log.w(TAG, "Unable to accept an RTSP client", it) } ?: break
            try {
                clientExecutor.execute {
                    try {
                        handleSession(client)
                    } catch (error: IOException) {
                        Log.i(TAG, "RTSP connection ended (${error.javaClass.simpleName})")
                    } catch (error: RuntimeException) {
                        // One malformed request must not take down the whole :session process.
                        Log.e(TAG, "RTSP connection failed", error)
                    }
                }
            } catch (_: RejectedExecutionException) {
                Log.w(TAG, "Rejected RTSP client: connection pool saturated")
                runCatching { client.close() }
            }
        }
    }

    private fun handleSession(client: Socket) {
        activeSockets.add(client)
        enableSenderKeepAlive(client)
        try {
            client.use { socket ->
                connectionCrypto().use { crypto ->
                    val input = BufferedInputStream(socket.getInputStream())
                    var nextHeader: String? = null
                    var modeIsHttp = false
                    var endReason = "rtsp_server_stopped"
                    try {
                        while (running.get()) {
                            if (modeIsHttp) {
                                val delegate = httpConnectionHandler ?: break
                                nextHeader = delegate(socket, input, crypto, nextHeader ?: break)
                                if (nextHeader == null) break
                                modeIsHttp = false
                            } else {
                                val step = handleConnectionStep(socket, input, crypto, nextHeader)
                                endReason = step.endReason
                                nextHeader = step.httpHandoffHeader
                                if (nextHeader == null) break
                                modeIsHttp = true
                            }
                        }
                    } finally {
                        finishControlSession(crypto, endReason)
                    }
                }
            }
        } finally {
            activeSockets.remove(client)
        }
    }

    internal fun handleConnectionStep(
        socket: Socket,
        input: BufferedInputStream,
        crypto: AirPlayConnectionCrypto,
        firstHeader: String? = null
    ): ConnectionStep {
        val peer = socket.inetAddress?.hostAddress ?: "unknown"
        val source = crypto
        var endReason = "rtsp_server_stopped"
        controlSockets[source] = socket
        try {
            socket.soTimeout = CLIENT_SO_TIMEOUT_MS
            val output = socket.getOutputStream()
            var pendingHeader = firstHeader
            while (running.get()) {
                val headerText = pendingHeader ?: readRtspControlHeader(input, MAX_HEADER_BYTES) {
                    val keepControl = running.get() && (mirrorReceiver?.hasRecentVideo(source) == true ||
                        // Paused music sends nothing. Closing here loses the route on the iPhone.
                        nowPlaying.isOwner(source))
                    if (keepControl) Log.i(TAG, "RTSP control idle while its media session is open")
                    keepControl
                }?.toString(StandardCharsets.UTF_8)
                if (headerText == null) {
                    endReason = "rtsp_peer_eof"
                    nowPlaying.withOwner(source) { Log.i(TAG, "Active RTSP audio control reached EOF") }
                    break
                }
                pendingHeader = null

                val firstLine = headerText.substringBefore("\r\n")
                if (httpConnectionHandler != null &&
                    (!RtspMessageParser.isRtspRequestLine(firstLine) ||
                        isDirectVideoControlRequest(firstLine))
                ) {
                    return ConnectionStep(headerText, "rtsp_http_handoff")
                }

                val preliminary = RtspMessageParser.parseRequest(headerText) ?: run {
                    endReason = "rtsp_invalid_request"
                    return ConnectionStep(null, endReason)
                }
                val lengthHeader = preliminary.header("content-length")
                val contentLength = if (lengthHeader == null) 0 else {
                    lengthHeader.toIntOrNull()?.takeIf { it in 0..MAX_DRAIN_BODY_BYTES } ?: run {
                        endReason = "rtsp_invalid_length"
                        return ConnectionStep(null, endReason)
                    }
                }
                val body = if (contentLength <= MAX_BUFFERED_BODY_BYTES) {
                    readExact(input, contentLength).also {
                        if (it.size != contentLength) {
                            endReason = "rtsp_incomplete_body"
                            return ConnectionStep(null, endReason)
                        }
                    }
                } else {
                    if (!drainExact(input, contentLength)) {
                        endReason = "rtsp_incomplete_body"
                        break
                    }
                    ByteArray(0)
                }
                val request = preliminary.copy(body = body)
                Log.i(
                    TAG,
                    "<- $peer ${request.method} ${request.uri} " +
                        "(cseq=${request.cseq()} ct=${request.header("content-type").orEmpty()} len=${body.size})"
                )

                if (!dispatchRtsp(request, output, source, socket.inetAddress)) {
                    endReason = "rtsp_teardown"
                    break
                }
            }
        } catch (error: IOException) {
            endReason = when (error) {
                is SocketTimeoutException -> "rtsp_io_timeout"
                is EOFException -> "rtsp_incomplete_header"
                else -> "rtsp_io_error"
            }
            Log.i(TAG, "RTSP connection ended for $peer (${error.javaClass.simpleName})")
        } catch (error: RuntimeException) {
            // One malformed request must not take down the whole :session process.
            endReason = "rtsp_internal_error"
            Log.e(TAG, "RTSP connection failed for $peer", error)
        }
        return ConnectionStep(null, endReason)
    }

    internal fun finishControlSession(source: AirPlayConnectionCrypto, reason: String) {
        controlSockets.remove(source)
        endControlSession(source, reason)
    }

    /** Its reader then ends the media of this sender. */
    internal fun disconnect(source: AirPlayConnectionCrypto) {
        controlSockets[source]?.let { runCatching { it.close() } }
    }

    internal fun endControlSession(source: AirPlayConnectionCrypto, reason: String) {
        mirrorReceiver?.closeStreamForOwner(source, reason)
        stopAudioForOwner(source)
    }

    private fun dispatchRtsp(
        request: RtspRequest, output: OutputStream, source: AirPlayConnectionCrypto, peer: InetAddress?
    ): Boolean {
        val cseq = request.cseq()
        when (request.method) {
            "OPTIONS" -> {
                output.write(
                    RtspMessageParser.formatResponse(
                        200, "OK", cseq, mapOf("Public" to PUBLIC_METHODS)
                    )
                )
            }
            "GET" -> {
                if (request.uri.endsWith("/info")) {
                    val cfg = configProvider()
                    val bin = AirPlayInfoPlist.formatInfoBinary(
                        deviceId = cfg.deviceId,
                        maxWidth = cfg.maxWidth,
                        maxHeight = cfg.maxHeight,
                        hevcEnabled = cfg.hevcEnabled,
                        maxFps = cfg.maxFps,
                        mirroringEnabled = cfg.mirroringEnabled
                    )
                    Log.i(TAG, "-> GET /info 200 OK bplist00 (${bin.size}B)")
                    output.write(
                        RtspMessageParser.formatResponse(
                            200, "OK", cseq, mapOf("Content-Type" to "application/x-apple-binary-plist"), bin
                        )
                    )
                } else {
                    output.write(RtspMessageParser.formatResponse(404, "Not Found", cseq))
                }
            }
            "ANNOUNCE" -> {
                val sdp = String(request.body, StandardCharsets.UTF_8)
                if (parseAnnouncedAudio(sdp).needsRsaKey) {
                    Log.w(TAG, "-> ANNOUNCE 406: RSA audio keys are not supported")
                    output.write(RtspMessageParser.formatResponse(406, "Not Acceptable", cseq))
                } else {
                    source.announcedAudioSdp = sdp
                    output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
                }
            }
            "POST" -> {
                when {
                    request.uri.endsWith("/pair-setup") -> {
                        val reply = source.pairing.handlePairSetup(request.body)
                        if (reply != null) {
                            Log.i(TAG, "-> /pair-setup 200 OK (${reply.size}B)")
                            output.write(
                                RtspMessageParser.formatResponse(
                                    200, "OK", cseq,
                                    mapOf("Content-Type" to "application/octet-stream"),
                                    reply
                                )
                            )
                        } else {
                            Log.w(TAG, "-> /pair-setup 400 (len=${request.body.size})")
                            output.write(RtspMessageParser.formatResponse(400, "Bad Request", cseq))
                        }
                    }
                    request.uri.endsWith("/pair-verify") -> {
                        val reply = source.pairing.handlePairVerify(request.body)
                        if (reply != null) {
                            Log.i(TAG, "-> /pair-verify 200 OK (${reply.size}B verified=${source.pairing.isVerified})")
                            output.write(
                                RtspMessageParser.formatResponse(
                                    200, "OK", cseq,
                                    if (reply.isNotEmpty()) mapOf("Content-Type" to "application/octet-stream") else emptyMap(),
                                    reply
                                )
                            )
                        } else {
                            Log.w(TAG, "-> /pair-verify 403 Forbidden (len=${request.body.size})")
                            output.write(RtspMessageParser.formatResponse(403, "Forbidden", cseq))
                        }
                    }
                    request.uri.endsWith("/fp-setup") -> {
                        val reply = source.fairPlay.handleFpSetup(request.body)
                        if (reply != null) {
                            Log.i(TAG, "-> /fp-setup 200 OK (${reply.size}B)")
                            output.write(
                                RtspMessageParser.formatResponse(
                                    200, "OK", cseq,
                                    mapOf("Content-Type" to "application/octet-stream"),
                                    reply
                                )
                            )
                        } else {
                            Log.w(TAG, "-> /fp-setup 400 Bad Request (len=${request.body.size})")
                            output.write(RtspMessageParser.formatResponse(400, "Bad Request", cseq))
                        }
                    }
                    else -> {
                        Log.i(TAG, "-> POST ${request.uri} 200 OK")
                        output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
                    }
                }
            }
            "SETUP" -> {
                if (BinaryPlistParser.isBinaryPlist(request.body)) {
                    handleBinaryPlistSetup(request, output, source, peer)
                } else {
                    val transport = RtspMessageParser.parseTransport(request.header("transport"))
                    val responseTransport = synchronized(nowPlaying) {
                        if (mirrorReceiver?.allowsAudio(source) == false) {
                            rejectConcurrentAudio(output, cseq)
                            null
                        } else {
                            val started = startAudioTransport(source, request, peer, transport.controlPort) {
                                source.announcedAudioSdp?.let { configureFromSdp(source, it) }
                            }
                            if (started) {
                                RtspMessageParser.formatAudioSetupTransport(
                                    audioReceiver.localAudioPort,
                                    audioReceiver.localControlPort,
                                    RaopAudioRtpReceiver.DEFAULT_TIMING_PORT
                                )
                            } else {
                                output.write(RtspMessageParser.formatResponse(503, "Service Unavailable", cseq))
                                null
                            }
                        }
                    }
                    if (responseTransport == null) {
                        output.flush()
                        return true
                    }
                    output.write(
                        RtspMessageParser.formatResponse(
                            200, "OK", cseq,
                            mapOf("Transport" to responseTransport, "Session" to "1")
                        )
                    )
                }
            }
            "RECORD" -> {
                remoteFor(request, peer)?.let { nowPlaying.updateRemote(source, it) }
                val initialSeq = RaopMetadataParser.sequenceNumber(request.header("rtp-info"))
                nowPlaying.withOwner(source) {
                    audioReceiver.onRecord(source, initialSeq)
                    listener.onAudioStreamStarted(generationId.get())
                }
                Log.i(TAG, "-> RECORD 200 OK (cseq=$cseq gen=${generationId.get()})")
                output.write(
                    RtspMessageParser.formatResponse(
                        200, "OK", cseq, mapOf("Audio-Latency" to AUDIO_LATENCY_FRAMES)
                    )
                )
            }
            "GET_PARAMETER" -> {
                val bodyText = String(request.body, StandardCharsets.UTF_8)
                if (bodyText.contains("volume", ignoreCase = true)) {
                    val volBody = RtspMessageParser.formatVolumeBody(currentVolumeDb)
                    Log.i(TAG, "-> GET_PARAMETER 200 OK volume=$currentVolumeDb")
                    output.write(
                        RtspMessageParser.formatResponse(
                            200, "OK", cseq,
                            mapOf("Content-Type" to "text/parameters"),
                            volBody
                        )
                    )
                } else {
                    Log.i(TAG, "-> GET_PARAMETER 200 OK")
                    output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
                }
            }
            "SET_PARAMETER" -> {
                val timestamp = RaopMetadataParser.timestamp(request.header("rtp-info"))
                when (request.header("content-type")?.substringBefore(';')?.trim()?.lowercase(Locale.US)) {
                    "application/x-dmap-tagged" -> RaopMetadataParser.track(request.body)?.let {
                        nowPlaying.track(source, timestamp, it, remoteFor(request, peer))
                        nowPlaying.withOwner(source, onAudioDescribed)
                    }
                    "image/jpeg", "image/png" -> {
                        val rawArtwork = request.body.copyOf()
                        val itemGen = nowPlaying.beginArtwork(source, timestamp)
                        if (itemGen != null) {
                            artworkExecutor.execute {
                                if (!nowPlaying.isArtworkCurrent(itemGen)) return@execute
                                // An unreadable cover must not leave the previous one.
                                nowPlaying.artwork(source, timestamp, displayArtwork(rawArtwork), itemGen)
                            }
                        }
                    }
                    "image/none" -> {
                        val itemGen = nowPlaying.beginArtwork(source, timestamp)
                        // Nothing to decode, and a FLUSH right behind must not cancel the removal.
                        if (itemGen != null) nowPlaying.artwork(source, timestamp, null, itemGen)
                    }
                    "text/parameters", null -> {
                        nowPlaying.withOwner(source) { updateVolume(request.body) }
                        RaopMetadataParser.progress(String(request.body, StandardCharsets.UTF_8))
                            ?.let {
                                nowPlaying.progress(source, it)
                                nowPlaying.withOwner(source, onAudioDescribed)
                            }
                    }
                }
                output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
            }
            "FLUSH" -> {
                val flushSeq = RaopMetadataParser.sequenceNumber(request.header("rtp-info"))
                nowPlaying.onFlush(source)
                nowPlaying.withOwner(source) {
                    val nextGen = generationId.incrementAndGet()
                    audioReceiver.onFlush(source, nextGen, flushSeq, onAudioFlush)
                    listener.onAudioStreamStarted(nextGen)
                }
                Log.i(TAG, "-> FLUSH 200 OK (cseq=$cseq gen=${generationId.get()})")
                output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
            }
            "TEARDOWN" -> {
                val scope = airPlayTeardownScope(request.body)
                output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
                output.flush()
                when (scope) {
                    AirPlayTeardownScope.AUDIO -> stopAudioForOwner(source)
                    AirPlayTeardownScope.MIRROR -> mirrorReceiver?.closeStreamForOwner(source, "rtsp_mirror_teardown")
                    AirPlayTeardownScope.SESSION -> Unit
                }
                return scope != AirPlayTeardownScope.SESSION
            }
            else -> {
                output.write(RtspMessageParser.formatResponse(200, "OK", cseq))
            }
        }
        output.flush()
        return true
    }

    private fun stopAudioForOwner(source: AirPlayConnectionCrypto) {
        nowPlaying.withOwner(source) {
            // The screen keeps the last song for a moment, so it must know first that the stream ended.
            stopAudioStream()
            nowPlaying.clear(source)
        }
    }

    private fun stopAudioStream() {
        val stoppedGen = generationId.get()
        audioReceiver.stop()
        onAudioStopped()
        listener.onAudioStreamStopped(stoppedGen)
    }

    private fun startAudioTransport(
        source: AirPlayConnectionCrypto,
        request: RtspRequest,
        peer: InetAddress?,
        controlPort: Int?,
        configureDecoder: () -> Unit
    ): Boolean {
        val generation = generationId.get() + 1
        if (!audioReceiver.start(peer, controlPort, source, generation, configureDecoder)) return false
        generationId.set(generation)
        if (volumeOwner !== source) {
            // The previous sender's level must not carry over to a new one.
            volumeOwner = source
            currentVolumeDb = 0f
            audioReceiver.setVolume(1f)
        }
        Log.i(TAG, "RAOP UDP ready generation=$generation audio=${audioReceiver.localAudioPort} " +
            "control=${audioReceiver.localControlPort}")
        onAudioSession(mirrorReceiver?.isMirrorAudio(source) == true)
        nowPlaying.activate(source, remoteFor(request, peer)) {
            listener.onAudioStreamStarted(generation)
        }
        return true
    }

    private fun updateVolume(body: ByteArray) {
        val bodyText = String(body, StandardCharsets.UTF_8)
        for (line in bodyText.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("volume", ignoreCase = true)) {
                line.substring(idx + 1).trim().toFloatOrNull()?.takeUnless { it.isNaN() }?.let { currentVolumeDb = it }
            }
        }
        RtspMessageParser.parseVolumeLinear(bodyText)?.let { gain ->
            audioReceiver.setVolume(gain)
            Log.i(TAG, "RAOP volume update: linear=$gain (db=$currentVolumeDb)")
        }
    }

    /** Keeps the sender's cover, except when it is far larger than a TV can show. */
    private fun displayArtwork(bytes: ByteArray): ByteArray? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return null
        val shortestSide = minOf(bounds.outWidth, bounds.outHeight)
        if (shortestSide < 2 * ARTWORK_SIDE && bytes.size <= MAX_ARTWORK_BYTES) return bytes

        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (shortestSide / (inSampleSize * 2) >= ARTWORK_SIDE) inSampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return try {
            val output = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)) output.toByteArray() else null
        } finally {
            bitmap.recycle()
        }
    }

    private fun remoteFor(request: RtspRequest, peer: InetAddress?): RaopRemote? {
        val id = request.header("dacp-id")?.takeIf(String::isNotBlank) ?: return null
        val token = request.header("active-remote")?.takeIf(String::isNotBlank) ?: return null
        return RaopRemote(id, token, peer)
    }

    private fun handleBinaryPlistSetup(
        request: RtspRequest, output: OutputStream, source: AirPlayConnectionCrypto, peer: InetAddress?
    ) {
        val cseq = request.cseq()
        val parsed = BinaryPlistParser.parse(request.body) as? Map<*, *>
        Log.i(TAG, "SETUP bplist keys=${parsed?.keys}")
        val ekey = parsed?.get("ekey") as? ByteArray
        val eiv = parsed?.get("eiv") as? ByteArray
        if (ekey != null && ekey.size == 72) {
            val decrypted = source.fairPlay.decryptKey(ekey)
            if (decrypted == null || decrypted.size != 16) {
                Log.w(TAG, "SETUP failed to decrypt FairPlay ekey")
                output.write(RtspMessageParser.formatResponse(400, "Bad Request", cseq))
                return
            }
            source.fairplayAesKey = decrypted
            Log.i(TAG, "SETUP decrypted FairPlay ekey (16B)")
        }
        if (eiv != null && eiv.size == 16) {
            source.sessionIv = eiv.copyOf()
        }

        (parsed?.get("sessionUUID") as? String)?.takeIf(String::isNotBlank)?.let {
            source.mediaSessionId = it
        }
        val streams = airPlaySetupStreams(parsed)
        if (!configProvider().mirroringEnabled && streams.any { it["type"] == 110L }) {
            Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=mirror event=setup_rejected reason=disabled")
            output.write(RtspMessageParser.formatResponse(455, "Method Not Valid in This State", cseq))
            return
        }
        val responseMap = if (streams.isEmpty()) {
            mapOf(
                "eventPort" to AirPlayTimingAndEventServers.DEFAULT_EVENT_PORT.toLong(),
                "timingPort" to RaopAudioRtpReceiver.DEFAULT_TIMING_PORT.toLong()
            )
        } else synchronized(nowPlaying) {
            // Apply mirror ownership before offering a companion audio port, even if audio is listed first.
            val videoResponses = streams.filter { it["type"] == 110L }
                .mapNotNull { configureStream(it, request, source, peer) }
            val audioStreams = streams.filter { it["type"] == 96L }
            if (audioStreams.isNotEmpty() && mirrorReceiver?.allowsAudio(source) == false) {
                rejectConcurrentAudio(output, cseq)
                return
            }
            val audioResponses = audioStreams.map { stream ->
                configureStream(stream, request, source, peer) ?: run {
                    output.write(RtspMessageParser.formatResponse(503, "Service Unavailable", cseq))
                    return
                }
            }
            mapOf("streams" to (videoResponses + audioResponses))
        }

        val encoded = BinaryPlistWriter.encode(responseMap)
        output.write(
            RtspMessageParser.formatResponse(
                200, "OK", cseq,
                mapOf("Content-Type" to "application/x-apple-binary-plist"),
                encoded
            )
        )
    }

    private fun rejectConcurrentAudio(output: OutputStream, cseq: String) {
        Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=raop event=setup_rejected reason=mirror_owns_audio")
        output.write(RtspMessageParser.formatResponse(455, "Method Not Valid in This State", cseq))
    }

    private fun configureStream(
        stream: Map<*, *>,
        request: RtspRequest,
        source: AirPlayConnectionCrypto,
        peer: InetAddress?
    ): Map<String, Long>? = when (stream["type"]) {
        110L -> { // AirPlay Screen Mirroring video stream
            val connId = (stream["streamConnectionID"] as? Long) ?: 0L
            val ecdhSecret = source.pairing.sharedSecret
            val key16 = source.fairplayAesKey ?: ecdhSecret?.takeIf { it.size >= 16 }?.copyOfRange(0, 16)
            if (key16 != null && connId != 0L) {
                if (nowPlaying.hasCompanionAudioFor(source)) onAudioSession(true)
                mirrorReceiver?.configureStreamCipherCandidates(source, key16, ecdhSecret, connId)
                if (nowPlaying.retireAudioForMirror(source)) stopAudioStream()
                Log.i(TAG, "Configured mirror AES-CTR stream cipher candidates (connId=$connId hasEcdh=${ecdhSecret != null})")
            }
            mapOf("dataPort" to AirPlayMirrorStreamReceiver.DEFAULT_MIRROR_PORT.toLong(), "type" to 110L)
        }
        96L -> { // AirPlay Audio stream
            val sampleRate = airPlayStreamNumber(stream, "sr", SAMPLE_RATES, PcmResampler.TARGET_SAMPLE_RATE)
            val ct = (stream["ct"] as? Long)?.toInt() ?: 8
            val spf = airPlayStreamNumber(stream, "spf", 1L..4_096L, 480)
            val shk = (stream["shk"] as? ByteArray)?.takeIf { it.size >= 16 }?.copyOfRange(0, 16)
            val rawKey = source.fairplayAesKey ?: shk
            val ecdhSecret = source.pairing.sharedSecret
            val pairedKey = if (rawKey != null && ecdhSecret != null && ecdhSecret.size >= 16) {
                AirPlayPairingSession.sha512Trunc16(rawKey, ecdhSecret)
            } else {
                rawKey
            }
            val extraKeys = buildList {
                if (shk != null) {
                    add(shk)
                    if (ecdhSecret != null && ecdhSecret.size >= 16) {
                        add(AirPlayPairingSession.sha512Trunc16(shk, ecdhSecret))
                    }
                }
            }
            val codec = when (ct) {
                8 -> RaopAudioCodec.AAC_ELD
                4 -> RaopAudioCodec.AAC_LC
                2 -> RaopAudioCodec.ALAC
                else -> if (sampleRate == 44100) RaopAudioCodec.PCM_L16_44K1 else RaopAudioCodec.PCM_L16_48K
            }
            Log.i(
                TAG,
                "SETUP audio stream: ct=$ct sr=$sampleRate spf=$spf codec=$codec " +
                    "hasKey=${pairedKey != null} hasShk=${shk != null} hasEcdh=${ecdhSecret != null} hasIv=${source.sessionIv != null} keys=${stream.keys}"
            )
            val remoteControlPort = (stream["controlPort"] as? Long)
                ?.takeIf { it in 1L..65535L }?.toInt()
            val started = startAudioTransport(source, request, peer, remoteControlPort) {
                audioReceiver.configureSession(
                    codec = codec,
                    sampleRate = sampleRate,
                    sessionAesKey = pairedKey,
                    sessionAesIv = source.sessionIv,
                    samplesPerFrame = spf,
                    alternateAesKey = rawKey,
                    extraAesKeys = extraKeys
                )
            }
            if (started) {
                mapOf(
                    "dataPort" to audioReceiver.localAudioPort.toLong(),
                    "controlPort" to audioReceiver.localControlPort.toLong(),
                    "type" to 96L
                )
            } else null
        }
        else -> null
    }

    private fun configureFromSdp(source: AirPlayConnectionCrypto, sdp: String) {
        val audio = parseAnnouncedAudio(sdp)
        val key = audio.fairPlayKey?.let(source.fairPlay::decryptKey)
        val pairedKey = source.pairing.sharedSecret?.takeIf { it.size >= 16 }?.let { secret ->
            key?.let { AirPlayPairingSession.sha512Trunc16(it, secret) }
        }
        audioReceiver.configureSession(
            codec = audio.codec,
            sampleRate = audio.sampleRate,
            sessionAesKey = key,
            sessionAesIv = audio.aesIv,
            samplesPerFrame = audio.samplesPerFrame,
            alternateAesKey = pairedKey
        )
    }

    private fun readExact(input: BufferedInputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n <= 0) break
            offset += n
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun drainExact(input: BufferedInputStream, length: Int): Boolean {
        val scratch = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val n = input.read(scratch, 0, remaining.coerceAtMost(scratch.size))
            if (n <= 0) return false
            remaining -= n
        }
        return true
    }
}

internal fun airPlaySetupStreams(plist: Map<*, *>?): List<Map<*, *>> =
    (plist?.get("streams") as? List<*>).orEmpty()
        .filterIsInstance<Map<*, *>>()
        .filter { it["type"] == 96L || it["type"] == 110L }
        .distinctBy { it["type"] }


/** The output waits for 250 ms of sound. See OboeConsumer. */
private const val AUDIO_LATENCY_FRAMES = "11025"
private val SAMPLE_RATES = PcmResampler.MIN_SOURCE_SAMPLE_RATE.toLong()..192_000L

/** These values size the audio buffers, so one that no sender uses must not reach the decoder. */
internal fun airPlayStreamNumber(stream: Map<*, *>, key: String, range: LongRange, default: Int): Int =
    (stream[key] as? Long)?.takeIf { it in range }?.toInt() ?: default

internal enum class AirPlayTeardownScope { AUDIO, MIRROR, SESSION }

internal fun airPlayTeardownScope(body: ByteArray): AirPlayTeardownScope {
    val plist = BinaryPlistParser.parse(body) as? Map<*, *> ?: return AirPlayTeardownScope.SESSION
    val streams = plist["streams"] as? List<*> ?: return AirPlayTeardownScope.SESSION
    val types = streams.map { (it as? Map<*, *>)?.get("type") }.toSet()
    return when (types) {
        setOf(96L) -> AirPlayTeardownScope.AUDIO
        setOf(110L) -> AirPlayTeardownScope.MIRROR
        else -> AirPlayTeardownScope.SESSION
    }
}

internal fun readRtspControlHeader(
    input: BufferedInputStream,
    maxBytes: Int,
    keepIdleControl: () -> Boolean
): ByteArray? {
    val out = ByteArrayOutputStream()
    var matched = 0
    while (out.size() < maxBytes) {
        val b = try {
            input.read()
        } catch (error: SocketTimeoutException) {
            if (out.size() == 0 && keepIdleControl()) continue
            throw error
        }
        if (b == -1) {
            if (out.size() != 0) throw EOFException("Incomplete RTSP header")
            return null
        }
        out.write(b)
        matched = when {
            (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
            (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
            b == '\r'.code -> 1
            else -> 0
        }
        if (matched == 4) return out.toByteArray()
    }
    throw IOException("RTSP header exceeds size limit")
}
