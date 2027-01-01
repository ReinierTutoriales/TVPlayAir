package com.tvplayair.receiver.session

import android.os.SystemClock
import android.util.Log
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.video.MirrorFrameGate
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class AirPlayMirrorHeader(
    val payloadSize: Int,
    val payloadType: Int,
    val ptsUs: Long,
    val width: Int = 0,
    val height: Int = 0
)

object AirPlayMirrorHeaderParser {
    const val HEADER_BYTES = 128
    const val PAYLOAD_TYPE_VIDEO = 0
    const val PAYLOAD_TYPE_CODEC_CONFIG = 1
    const val PAYLOAD_TYPE_HEARTBEAT = 2
    const val MAX_MIRROR_PAYLOAD_BYTES = NativeSharedMemory.MAX_VIDEO_PACKET_BYTES - MirrorFrameGate.PACKET_HEADER_BYTES
    private const val HVC1 = 0x68766331
    private const val HVCC = 0x68766343
    private const val VISUAL_SAMPLE_ENTRY_BYTES = 86

    internal fun unwrapCodecConfig(data: ByteBuffer): ByteBuffer? {
        if (data.limit() < 8) return data
        val box = data.duplicate().order(ByteOrder.BIG_ENDIAN)
        if (box.getInt(4) != HVC1) return data
        val end = box.getInt(0)
        if (end !in VISUAL_SAMPLE_ENTRY_BYTES..box.limit()) return null
        var offset = VISUAL_SAMPLE_ENTRY_BYTES
        while (end - offset >= 8) {
            val size = box.getInt(offset)
            if (size !in 8..(end - offset)) return null
            if (box.getInt(offset + 4) == HVCC) {
                box.limit(offset + size)
                box.position(offset + 8)
                return box.slice()
            }
            offset += size
        }
        return null
    }

    internal fun isHevcCodecConfig(data: ByteBuffer): Boolean? {
        if (data.limit() < 7 || data.get(0) != 1.toByte()) return null
        if ((data.get(4).toInt() and 0xFC) == 0xFC &&
            (data.get(5).toInt() and 0xE0) == 0xE0
        ) return false
        return true.takeIf { data.limit() >= 23 }
    }

    /**
     * Parses the standard 128-byte little-endian AirPlay Mirroring TCP packet header:
     * - bytes 0..3: uint32 payloadSize
     * - byte 4: payload type (0 = video NALs, 1 = codec config, 2 = heartbeat)
     * - byte 5: subtype, including 0x10 for encrypted IDR frames
     * - bytes 8..15: uint64 NTP timestamp (32.32 fixed-point seconds -> microseconds)
     */
    fun parse(headerBytes: ByteArray): AirPlayMirrorHeader? {
        if (headerBytes.size < HEADER_BYTES) return null
        val buf = ByteBuffer.wrap(headerBytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val payloadSize = buf.getInt(0)
        val payloadType = buf.get(4).toInt() and 0xFF
        val ntpRaw = buf.getLong(8)

        if (payloadSize < 0 || payloadSize > MAX_MIRROR_PAYLOAD_BYTES) return null
        val ntpSeconds = (ntpRaw ushr 32) and 0xFFFFFFFFL
        val ntpFraction = ntpRaw and 0xFFFFFFFFL
        val microsFraction = (ntpFraction * 1_000_000L) ushr 32
        val ptsUs = ntpSeconds * 1_000_000L + microsFraction

        val sourceSize = if (payloadType == PAYLOAD_TYPE_CODEC_CONFIG) {
            readSourceSize(buf, 40) ?: readSourceSize(buf, 16)
        } else null
        return AirPlayMirrorHeader(
            payloadSize = payloadSize,
            payloadType = payloadType,
            ptsUs = ptsUs,
            width = sourceSize?.first ?: 0,
            height = sourceSize?.second ?: 0
        )
    }

    private fun readSourceSize(header: ByteBuffer, offset: Int): Pair<Int, Int>? {
        val width = header.getFloat(offset)
        val height = header.getFloat(offset + 4)
        if (width !in 16f..8192f || height !in 16f..8192f) return null
        return width.toInt() to height.toInt()
    }
}

/**
 * Receives AirPlay Mirroring TCP video stream packets (default port 7100) inside :session.
 * One thread reads the network into [MirrorStream] and another one moves the pictures to the native SPSC video
 * SharedRingBuffer. A decoder that is late slows the sender down and never costs a picture.
 */
class AirPlayMirrorStreamReceiver(
    private val onCodecConfigReady: (
        socket: Socket, isHevc: Boolean, width: Int, height: Int, generationId: Int, codecConfig: ByteArray, opensProjection: Boolean
    ) -> Unit,
    private val onStreamEnded: (Int) -> Unit
) {
    companion object {
        private const val TAG = "AirPlayMirrorReceiver"
        const val DEFAULT_MIRROR_PORT = 7100
        private const val CLIENT_TIMEOUT_MS = 10_000
        private const val MIRROR_SOCKET_TIMEOUT_MS = 60_000
        private const val NO_DECODER = "no_decoder"
        private const val MAX_CONFIG_BYTES = 64 * 1024
        // The sender can open the picture connection again when the size of its screen changes.
        private const val REOPEN_TIMEOUT_MS = 1_500
        // Without mirroring nothing can be repeated, so the thread rests until a picture arrives.
        private const val FEED_IDLE_MS = 400L

        internal fun createCtrCipher(key16: ByteArray, iv16: ByteArray): Cipher =
            Cipher.getInstance("AES/CTR/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
            }

        internal fun selectCtrCandidate(
            encryptedPacket: ByteArray,
            length: Int,
            candidates: List<CipherCandidate>
        ): Triple<String, Cipher, ByteArray>? {
            for (candidate in candidates) {
                val probeCipher = createCtrCipher(candidate.key16, candidate.iv16)
                val plain = probeCipher.update(encryptedPacket, 0, length) ?: continue
                if (isValidLengthPrefixedNals(plain, plain.size)) {
                    return Triple(candidate.name, probeCipher, plain)
                }
            }
            return null
        }

        internal fun isValidLengthPrefixedNals(data: ByteArray, size: Int): Boolean {
            if (size < 5) return false
            var pos = 0
            while (pos + 4 <= size) {
                val nalLen = ((data[pos].toInt() and 0xFF) shl 24) or
                    ((data[pos + 1].toInt() and 0xFF) shl 16) or
                    ((data[pos + 2].toInt() and 0xFF) shl 8) or
                    (data[pos + 3].toInt() and 0xFF)
                pos += 4
                if (nalLen <= 0 || nalLen > size - pos) return false
                if ((data[pos].toInt() and 0x80) != 0) return false // forbidden_zero_bit must be 0
                pos += nalLen
            }
            return pos == size
        }
    }

    private val running = AtomicBoolean(false)
    private val videoGeneration = AtomicInteger()
    private val streamLock = Any()
    private var activeClient: Socket? = null
    private var activeCloseReason: String? = null
    private var activeCloseIsHandoff = false
    private var activeTrace: ConnectionTrace? = null

    internal fun shouldNotifyStreamEnded(
        generation: Int, isCurrentClient: Boolean, handoff: Boolean, receiverRunning: Boolean
    ): Boolean = generation != 0 && isCurrentClient && !handoff && receiverRunning

    private class ConnectionTrace {
        val startedMs = SystemClock.elapsedRealtime()
        var packets = 0L
        @Volatile var lastVideoAtMs = -1L
        var reason = "loop_ended"
    }
    private var activeSetup: CipherSetup? = null
    private var pendingSetup: CipherSetup? = null

    /** The connection of [activeSetup] ended without a goodbye. The sender may open it again. */
    private var reopenable: CipherSetup? = null
    /** A mirror generation closed for [pendingSetup] that has not yet been replaced by a new config. */
    private var displacedGeneration = 0

    private data class CipherSetup(
        val owner: AirPlayConnectionCrypto,
        val connectionId: Long,
        val state: CipherState,
        val picture: PictureState = PictureState()
    )

    private class PictureState {
        var generation = 0
        var hevc: Boolean? = null
        var width = 0
        var height = 0
        var config: ByteArray? = null
    }

    internal data class CipherCandidate(val name: String, val key16: ByteArray, val iv16: ByteArray)

    private class CipherState(var selected: Cipher?, var candidates: List<CipherCandidate>)
    private val stream = MirrorStream(nowMs = SystemClock::elapsedRealtime)
    private var feedThread: Thread? = null

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    internal fun configureStreamCipherCandidates(
        owner: AirPlayConnectionCrypto,
        fpKey16: ByteArray,
        ecdhSecret32: ByteArray?,
        connId: Long
    ) {
        if (fpKey16.size != 16) return
        val rawKey = AirPlayPairingSession.deriveMirrorStreamKey(fpKey16, connId)
        val rawIv = AirPlayPairingSession.deriveMirrorStreamIv(fpKey16, connId)
        if (ecdhSecret32 == null || ecdhSecret32.size < 16) {
            installSetup(CipherSetup(owner, connId, CipherState(createCtrCipher(rawKey, rawIv), emptyList())))
            return
        }
        val eaFpThenEcdh = AirPlayPairingSession.sha512Trunc16(fpKey16, ecdhSecret32)
        val eaEcdhThenFp = AirPlayPairingSession.sha512Trunc16(ecdhSecret32, fpKey16)
        val streamThenEcdhKey = AirPlayPairingSession.sha512Trunc16(rawKey, ecdhSecret32)
        val streamThenEcdhIv = AirPlayPairingSession.sha512Trunc16(rawIv, ecdhSecret32)

        val candidates = listOf(
            CipherCandidate(
                "fp_then_ecdh",
                AirPlayPairingSession.deriveMirrorStreamKey(eaFpThenEcdh, connId),
                AirPlayPairingSession.deriveMirrorStreamIv(eaFpThenEcdh, connId)
            ),
            CipherCandidate("stream_then_ecdh", streamThenEcdhKey, rawIv),
            CipherCandidate("stream_and_iv_then_ecdh", streamThenEcdhKey, streamThenEcdhIv),
            CipherCandidate("raw_fp", rawKey, rawIv),
            CipherCandidate(
                "ecdh_then_fp",
                AirPlayPairingSession.deriveMirrorStreamKey(eaEcdhThenFp, connId),
                AirPlayPairingSession.deriveMirrorStreamIv(eaEcdhThenFp, connId)
            )
        )
        installSetup(CipherSetup(owner, connId, CipherState(null, candidates)))
    }

    private fun installSetup(setup: CipherSetup) = synchronized(streamLock) {
        val existing = pendingSetup ?: activeSetup
        if (existing != null && existing.owner === setup.owner && existing.connectionId == setup.connectionId) {
            return@synchronized
        }
        if (displacedGeneration == 0) {
            displacedGeneration = activeSetup?.picture?.generation?.takeIf { it != 0 }
                ?: reopenable?.picture?.generation?.takeIf { it != 0 }
                ?: 0
        }
        pendingSetup = setup
        closeActiveStream("new_setup")
    }

    internal fun allowsAudio(source: AirPlayConnectionCrypto): Boolean = synchronized(streamLock) {
        val owner = pendingSetup?.owner ?: activeSetup?.owner?.takeIf { activeClient?.isClosed == false }
        canUseRaopDuringMirroring(owner, source)
    }

    internal fun isMirrorAudio(source: AirPlayConnectionCrypto): Boolean = synchronized(streamLock) {
        val owner = (pendingSetup ?: activeSetup ?: reopenable)?.owner ?: return@synchronized false
        canUseRaopDuringMirroring(owner, source)
    }

    internal fun hasRecentVideo(owner: AirPlayConnectionCrypto): Boolean = synchronized(streamLock) {
        val lastVideoAtMs = activeTrace?.lastVideoAtMs ?: -1L
        activeSetup?.owner === owner && activeClient?.isClosed == false && lastVideoAtMs >= 0L &&
            SystemClock.elapsedRealtime() - lastVideoAtMs < CLIENT_TIMEOUT_MS
    }

    internal fun closeStreamForOwner(owner: AirPlayConnectionCrypto, reason: String) {
        var abandonedDisplaced = 0
        val reopenGen = synchronized(streamLock) {
            if (pendingSetup?.owner === owner) {
                pendingSetup = null
                if (activeSetup == null && reopenable == null && displacedGeneration != 0) {
                    abandonedDisplaced = displacedGeneration
                    displacedGeneration = 0
                }
            }
            if (activeSetup?.owner === owner) {
                Log.i(TAG, "Closing mirror TCP stream after its RTSP control ended")
                closeActiveStream(reason, handoff = false)
            }
            reopenable?.takeIf { it.owner === owner }?.picture?.generation
        }
        reopenGen?.let(::endReopenable)
        if (abandonedDisplaced != 0 && running.get()) {
            stream.release(abandonedDisplaced)
            onStreamEnded(abandonedDisplaced)
        }
    }

    @Synchronized
    fun start(port: Int = DEFAULT_MIRROR_PORT): Boolean {
        if (running.get()) return true
        // A retired accept thread still owns the reusable buffers and the SPSC producer.
        if (acceptThread?.isAlive == true || feedThread?.isAlive == true) return false
        val socket = runCatching {
            openAirPlayListener(port)
        }.onFailure {
            Log.e(TAG, "Failed to bind AirPlay mirror stream port $port", it)
        }.getOrNull() ?: return false

        serverSocket = socket
        running.set(true)
        acceptThread = Thread({ acceptLoop(socket) }, "TVPlayAir-MirrorTcp").apply {
            isDaemon = true
            start()
        }
        feedThread = Thread(::feedDecoder, "TVPlayAir-MirrorFeed").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "AirPlay mirror TCP receiver listening on port $port")
        return true
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        closeActiveStream("receiver_stopped")
        serverSocket = null
        acceptThread?.let {
            it.interrupt()
            runCatching { it.join(500L) }
        }
        if (acceptThread?.isAlive != true) acceptThread = null
        stream.clear()
        feedThread?.let { runCatching { it.join(FEED_IDLE_MS * 2) } }
        if (feedThread?.isAlive != true) feedThread = null
        stream.clear()
        synchronized(streamLock) {
            pendingSetup = null
            reopenable = null
            displacedGeneration = 0
        }
    }

    /** The control connection that owns the picture on the TV. */
    internal fun activeOwner(): AirPlayConnectionCrypto? =
        synchronized(streamLock) { (pendingSetup ?: activeSetup ?: reopenable)?.owner }

    /** With [handoff], whoever closes the stream already knows what the TV shows next. */
    internal fun closeActiveStream(reason: String, handoff: Boolean = true) {
        synchronized(streamLock) {
            if (handoff) reopenable = null
            activeClient?.let { socket ->
                if (!socket.isClosed) {
                    activeCloseReason = reason
                    activeCloseIsHandoff = handoff
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun endReopenable(generation: Int) {
        val ended = synchronized(streamLock) {
            val waiting = reopenable?.takeIf { it.picture.generation == generation }
            if (waiting != null) {
                reopenable = null
                stream.release(generation)
            }
            waiting != null
        }
        if (ended && running.get()) onStreamEnded(generation)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val waiting = synchronized(streamLock) { reopenable?.picture?.generation }
            val client = try {
                socket.soTimeout = if (waiting != null) REOPEN_TIMEOUT_MS else 0
                socket.acceptNext { Log.w(TAG, "Unable to accept a mirror client", it) } ?: break
            } catch (_: SocketTimeoutException) {
                waiting?.let(::endReopenable)
                continue
            } catch (_: IOException) {
                break // The listener closed before the wait.
            }
            val trace = ConnectionTrace()
            val setup = synchronized(streamLock) {
                if (socket.isClosed) {
                    runCatching { client.close() }
                    return
                }
                val candidate = pendingSetup ?: reopenable
                if (candidate == null) {
                    Log.w(TAG, "Rejected unsolicited mirror TCP connection without active setup")
                    runCatching { client.close() }
                    null
                } else {
                    activeClient = client
                    activeCloseReason = null
                    activeCloseIsHandoff = false
                    activeTrace = trace
                    activeSetup = candidate
                    pendingSetup = null
                    reopenable = null
                    candidate
                }
            } ?: continue
            val picture = setup.picture
            try {
                handleMirrorClient(client, setup.state, picture, trace)
            } catch (_: SocketTimeoutException) {
                trace.reason = "read_timeout"
            } catch (error: IOException) {
                trace.reason = error.javaClass.simpleName
            } catch (error: RuntimeException) {
                // One malformed picture must not take down the whole :session process.
                Log.e(TAG, "Mirror connection failed", error)
                trace.reason = error.javaClass.simpleName
            } finally {
                val (reason, endedGen) = synchronized(streamLock) {
                    val isCurrent = activeClient === client
                    val closedHere = activeCloseReason != null || trace.reason == NO_DECODER
                    val reason = if (isCurrent) activeCloseReason ?: trace.reason else trace.reason
                    val notify = shouldNotifyStreamEnded(
                        picture.generation, isCurrent, activeCloseIsHandoff, running.get()
                    )
                    val mayReopen = notify && !closedHere && pendingSetup == null
                    var ended = 0
                    if (isCurrent) {
                        if (mayReopen) reopenable = setup
                        activeClient = null
                        activeSetup = null
                        activeCloseReason = null
                        activeTrace = null
                        if (notify && !mayReopen) {
                            ended = picture.generation
                        } else if (picture.generation == 0 && pendingSetup == null &&
                            reopenable == null && displacedGeneration != 0 && running.get()
                        ) {
                            ended = displacedGeneration
                            displacedGeneration = 0
                        }
                    }
                    if (!mayReopen) stream.release(picture.generation)
                    if (ended != 0 && ended != picture.generation) stream.release(ended)
                    reason to ended
                }
                Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                    "route=mirror_transport generation=${picture.generation} event=closed reason=$reason " +
                        "packets=${trace.packets} elapsedMs=${SystemClock.elapsedRealtime() - trace.startedMs}")
                if (endedGen != 0) onStreamEnded(endedGen)
            }
        }
    }

    private fun handleMirrorClient(
        client: Socket, cipherState: CipherState, picture: PictureState, trace: ConnectionTrace
    ) {
        val headerScratch = ByteArray(AirPlayMirrorHeaderParser.HEADER_BYTES)
        // Parameters that changed without a new size travel in front of the next picture.
        var newParameters: ByteArray? = null
        client.use { sock ->
            sock.soTimeout = MIRROR_SOCKET_TIMEOUT_MS
            sock.tcpNoDelay = true
            Log.i(TAG, "Mirror TCP client connected")
            val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
            while (running.get() && !sock.isClosed) {
                if (!readExact(input, headerScratch, AirPlayMirrorHeaderParser.HEADER_BYTES)) {
                    trace.reason = "header_eof"
                    break
                }
                val header = AirPlayMirrorHeaderParser.parse(headerScratch)
                if (header == null) {
                    trace.reason = "invalid_header"
                    val hdrBuf = ByteBuffer.wrap(headerScratch, 0, AirPlayMirrorHeaderParser.HEADER_BYTES)
                        .order(ByteOrder.LITTLE_ENDIAN)
                    Log.w(
                        TAG,
                        "Invalid mirror header: size=${hdrBuf.getInt(0)} type=${hdrBuf.getShort(4).toInt() and 0xFFFF}"
                    )
                    break
                }
                if (header.payloadType == AirPlayMirrorHeaderParser.PAYLOAD_TYPE_HEARTBEAT) {
                    trace.lastVideoAtMs = SystemClock.elapsedRealtime()
                }
                if (header.payloadSize == 0) continue
                val payload = ByteArray(header.payloadSize)
                if (!readExact(input, payload, payload.size)) throw EOFException("Missing mirror payload")
                if (sock.isClosed) break
                when (header.payloadType) {
                    AirPlayMirrorHeaderParser.PAYLOAD_TYPE_CODEC_CONFIG ->
                        readConfig(sock, payload, header, picture)?.let { newParameters = it }
                    AirPlayMirrorHeaderParser.PAYLOAD_TYPE_VIDEO -> {
                        val units = decrypt(payload, cipherState)
                        if (units == null) {
                            trace.reason = "unknown_key"
                            break
                        }
                        val hevc = picture.hevc ?: continue
                        val nowMs = SystemClock.elapsedRealtime()
                        trace.lastVideoAtMs = nowMs
                        val packetCount = ++trace.packets
                        if (packetCount == 1L || packetCount % 600L == 0L) {
                            Log.i(TAG, "Mirror TCP rx: packets=$packetCount size=${units.size} gen=${picture.generation}")
                        }
                        val frame = MirrorFrame(
                            newParameters?.let { it + units } ?: units,
                            header.ptsUs, picture.generation, hevc, MirrorStream.isKeyFrame(units, hevc), System.nanoTime()
                        )
                        newParameters = null
                        if (!stream.offer(frame) { running.get() && !sock.isClosed }) {
                            trace.reason = NO_DECODER
                            break
                        }
                    }
                }
            }
        }
    }

    /** Announces a new size or codec. Returns the parameters when only they changed. */
    private fun readConfig(
        sock: Socket, data: ByteArray, header: AirPlayMirrorHeader, picture: PictureState
    ): ByteArray? {
        if (data.size > MAX_CONFIG_BYTES) return null
        val direct = ByteBuffer.allocateDirect(data.size).put(data).apply { flip() }
        val payload = AirPlayMirrorHeaderParser.unwrapCodecConfig(direct) ?: return null
        val isHevc = AirPlayMirrorHeaderParser.isHevcCodecConfig(payload) ?: return null
        val codecConfig = NativeSharedMemory.nativeConvertMirrorCodecConfig(
            payload, payload.remaining(), isHevc
        ) ?: return null
        val spsDimensions = mirrorSpsDimensions(codecConfig, isHevc)
        val width = spsDimensions?.first ?: header.width
        val height = spsDimensions?.second ?: header.height
        val sameConfig = picture.config.contentEquals(codecConfig)
        if (picture.hevc == isHevc && picture.width == width && picture.height == height) {
            // iOS repeats the configuration. A new decoder for it would lose the picture for a moment.
            picture.config = codecConfig
            return if (sameConfig) null else MirrorStream.lengthPrefixed(codecConfig)
        }

        val opensProjection = picture.config == null
        picture.hevc = isHevc
        picture.width = width
        picture.height = height
        picture.config = codecConfig
        picture.generation = videoGeneration.incrementAndGet()
        synchronized(streamLock) { displacedGeneration = 0 }
        stream.clear()
        // Publish codec setup even if the frame ring is full or the mirror is suspended.
        Log.i(PLAYBACK_DIAGNOSTICS_TAG,
            "route=mirror_transport generation=${picture.generation} event=config " +
                "width=$width height=$height hevc=$isHevc " +
                "header=${header.width}x${header.height} source=${if (spsDimensions != null) "sps" else "header"}")
        onCodecConfigReady(sock, isHevc, width, height, picture.generation, codecConfig, opensProjection)
        return null
    }

    /** Moves the pictures to the decoder, and starts again from the last key frame when it asks. */
    private fun feedDecoder() {
        val buffer = ByteBuffer.allocateDirect(AirPlayMirrorHeaderParser.MAX_MIRROR_PAYLOAD_BYTES)
        var loaded: MirrorFrame? = null
        var restarts = NativeSharedMemory.nativeVideoRestartRequests()
        while (running.get()) {
            val requested = NativeSharedMemory.nativeVideoRestartRequests()
            if (requested != restarts) {
                restarts = requested
                val available = stream.restart()
                Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=mirror_transport event=restart available=$available")
            }
            val next = stream.peek(waitMs = 20L, emptyWaitMs = FEED_IDLE_MS)
            if (next == null) {
                loaded = null
                continue
            }
            // The decoder can ask for a restart while this waits. Answer it before sending more.
            if (NativeSharedMemory.nativeVideoRestartRequests() != restarts) continue
            val frame = next.frame
            if (loaded !== frame) {
                buffer.clear()
                if (frame.data.size <= buffer.capacity()) buffer.put(frame.data)
                buffer.flip()
                loaded = frame
            }
            when (val result = NativeSharedMemory.nativeWriteVideoFrame(
                directBuffer = buffer,
                size = buffer.remaining(),
                ptsUs = frame.ptsUs,
                isHevc = frame.hevc,
                isLengthPrefixed = true,
                generationId = frame.generation,
                extraFlags = if (next.followed) MirrorFrameGate.FLAG_FOLLOWED else 0,
                arrivalUs = frame.receivedNs / 1_000L
            )) {
                NativeSharedMemory.VIDEO_WRITE_OK -> stream.advance(frame)
                NativeSharedMemory.VIDEO_WRITE_FULL -> Thread.sleep(2L)
                else -> {
                    Log.w(TAG, "Unreadable picture: result=$result size=${frame.data.size}")
                    stream.advance(frame)
                }
            }
        }
    }

    private fun readExact(input: BufferedInputStream, dst: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val n = input.read(dst, offset, length - offset)
            if (n < 0) {
                if (offset != 0) throw EOFException("Incomplete mirror packet")
                return false
            }
            offset += n
        }
        return true
    }

    /** Returns null when no key of the session opens the stream. */
    private fun decrypt(data: ByteArray, state: CipherState): ByteArray? {
        state.selected?.let { return it.update(data) }
        if (state.candidates.isEmpty()) return data
        val match = selectCtrCandidate(data, data.size, state.candidates)
        if (match == null) {
            Log.w(TAG, "No mirror AES-CTR candidate matched NAL framing (len=${data.size})")
            return null
        }
        val (name, cipher, plain) = match
        state.selected = cipher
        state.candidates = emptyList()
        Log.i(TAG, "Selected mirror AES-CTR candidate: $name (len=${data.size})")
        return plain
    }
}
