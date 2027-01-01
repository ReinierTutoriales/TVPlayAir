package com.tvplayair.receiver.video

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.session.NativeSharedMemory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// Switching from a placeholder to a display leaks video memory on this Fire TV Stick.
internal fun canKeepMirrorDecoder(model: String): Boolean = model != "AFTKM"

data class MirrorVideoConfig(
    val mimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC,
    val width: Int = 1920,
    val height: Int = 1080
)

/**
 * Low-latency MediaCodec mirror decoder consuming NAL packets from the video
 * SharedRingBuffer into a single reusable DirectByteBuffer (zero per-frame allocation).
 */
class MirrorDecoder(
    private val surfaceProvider: () -> Surface?,
    private val audioClockOffsetNs: () -> Long,
    private val onVideoSizeChanged: ((Int, Int) -> Unit)? = null,
    private val onFirstFrameRendered: () -> Unit,
    private val onReport: (String) -> Unit,
    private val onRecovering: () -> Unit,
    private val onWaitingForKeyFrame: () -> Unit
) : MirrorVideoEngine {

    companion object {
        private const val TAG = "MirrorDecoder"
        private const val DEQUEUE_TIMEOUT_US = 4_000L
        private const val IDLE_POLL_SLEEP_MS = 2L
        private const val INPUT_STALL_MS = 2_000L
        private const val RESTART_INTERVAL_MS = 5_000L
        private const val MIN_INPUT_BYTES = 1024 * 1024
        private const val SURFACE_CHANGE_MS = 300L

        // A recreated Activity shares the same decoder slot and ring consumer.
        private val decoderExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "TVPlayAir-MirrorDecoder")
        }
        private var queuedDecoders = 0 // Main-thread confined.
    }

    private data class StreamConfig(val video: MirrorVideoConfig, val generation: Int, val csd: ByteArray)
    private class SurfaceChange(val surface: Surface?) {
        val done = CountDownLatch(1)
    }
    private inner class DecodeRun(val stream: StreamConfig, @Volatile var surface: Surface, val epoch: Long) {
        val running = AtomicBoolean(true)
        val surfaceChange = AtomicReference<SurfaceChange?>()
        val stats = MirrorStats(audioClockOffsetNs)
        var hidden = false // Main-thread confined.
        @Volatile var firstFrame = true
        // Android 8 and 9 can stop reporting the shown pictures after the decoder changed its surface.
        @Volatile var reportsLost = false

        // Decoder-thread confined. Without a screen, the newest picture waits in [heldOutput].
        var placeholder: Pair<SurfaceTexture, Surface>? = null
        var withoutScreen = false
        var heldOutput = -1
        var lastPictureNs = 0L
        @Volatile var decodingNs = 0L
    }

    private fun logPace(run: DecodeRun, report: MirrorReport) {
        Log.i(PLAYBACK_DIAGNOSTICS_TAG,
            "route=mirror_decoder generation=${run.stream.generation} event=pace received=${report.received} " +
                "shown=${report.shown} fps=${report.fps} mbps=${"%.1f".format(Locale.ROOT, report.megabits)} " +
                "jitterMs=${report.jitterMs} pauseMs=${report.pauseMs} behindSoundMs=${report.behindSoundMs} " +
                "sent=${report.sent} sentJitterMs=${report.sentJitterMs} sentBehindSoundMs=${report.sentBehindSoundMs} " +
                "decodingMs=${run.decodingNs / 1_000_000L}")
    }

    private var requestedConfig = StreamConfig(MirrorVideoConfig(), 0, byteArrayOf())
    private var workerConfig: StreamConfig? = null
    private val frameGate = MirrorFrameGate()
    private val packetBuffer = ByteBuffer.allocateDirect(NativeSharedMemory.MAX_VIDEO_PACKET_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val renderListenerHandler = Handler(Looper.getMainLooper())
    private var activeRun: DecodeRun? = null
    @Volatile
    private var codec: MediaCodec? = null

    fun updateConfig(newConfig: MirrorVideoConfig, generation: Int, codecConfig: ByteArray): Boolean {
        val old = requestedConfig
        if (old.generation == generation && old.video == newConfig && old.csd.contentEquals(codecConfig)) {
            return false
        }
        requestedConfig = StreamConfig(newConfig, generation, codecConfig)
        stopAndRelease()
        return true
    }

    override fun start(): Boolean {
        val current = activeRun?.takeIf { it.running.get() }
        if (current != null && !current.hidden) return true
        val surface = surfaceProvider()
        if (surface == null || !surface.isValid) {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=mirror_decoder generation=${requestedConfig.generation} event=surface_unavailable")
            return false
        }
        if (current != null) {
            current.hidden = false
            current.surfaceChange.set(SurfaceChange(surface))
            return true
        }

        val run = DecodeRun(requestedConfig, surface, NativeSharedMemory.nativeVideoConsumerEpoch())
        activeRun = run
        queuedDecoders++
        decoderExecutor.execute {
            try {
                if (run.running.get()) {
                    // This executor only drains video. Keep it ahead of background work during bursts.
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE) }
                    if (workerConfig !== run.stream) {
                        frameGate.clearAll()
                        if (run.stream.csd.isNotEmpty()) frameGate.onCodecConfig(run.stream.csd)
                        workerConfig = run.stream
                    }
                    frameGate.resetGate()
                    // The previous decoder may have taken the key frame of this stream.
                    NativeSharedMemory.nativeRequestVideoRestart(run.epoch)
                    val watchdog = MirrorOutputWatchdog(SystemClock::elapsedRealtime)
                    codec = frameGate.getCachedCodecConfig()?.let { createAndConfigureCodec(run, it, watchdog) }
                    decodeLoop(run, watchdog)
                }
            } finally {
                run.running.set(false)
                codec?.let { releaseCodec(it) }
                run.surfaceChange.getAndSet(null)?.done?.countDown()
                run.placeholder?.let { (texture, surface) ->
                    surface.release()
                    texture.release()
                }
                renderListenerHandler.post {
                    queuedDecoders--
                    if (activeRun === run) activeRun = null
                }
            }
        }
        return true
    }

    override fun stopAndRelease() {
        activeRun?.running?.set(false)
        activeRun = null
    }

    /**
     * The phone does not repeat its key frame. The decoder keeps following it without a screen,
     * so the picture is there as soon as the screen returns.
     */
    override fun continueWithoutSurface(): Boolean {
        val run = activeRun ?: return false
        if (Build.VERSION.SDK_INT >= 26 && canKeepMirrorDecoder(Build.MODEL) && codec != null && run.running.get()) {
            val change = SurfaceChange(null)
            run.hidden = true
            run.surfaceChange.set(change)
            // The old surface disappears when this call returns.
            if (runCatching { change.done.await(SURFACE_CHANGE_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false) &&
                run.running.get()
            ) return true
        }
        stopAndRelease()
        return false
    }

    override fun stopBeforeDirect(onReleased: () -> Unit): Boolean {
        stopAndRelease()
        if (queuedDecoders == 0) return true
        // Completion is posted only after stop/release returned on the codec worker.
        decoderExecutor.execute { renderListenerHandler.post(onReleased) }
        return false
    }

    private fun createAndConfigureCodec(
        run: DecodeRun,
        csdBytes: ByteArray,
        watchdog: MirrorOutputWatchdog,
        lastFailedCodec: String? = null
    ): MediaCodec? {
        val surface = run.surface
        val cfg = run.stream.video
        val generation = run.stream.generation
        if (!run.running.get() || !surface.isValid) return null
        val startedMs = SystemClock.elapsedRealtime()
        if (cfg.width <= 0 || cfg.height <= 0) {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=mirror_decoder generation=$generation event=invalid_dimensions " +
                    "size=${cfg.width}x${cfg.height}")
            return null
        }
        // The device-preferred codec is not necessarily capable of decoding the sender's
        // actual portrait dimensions. Check published capabilities before allocation.
        val codecInfos = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.onFailure { logCodecFailure(generation, "enumerate", it) }.getOrNull() ?: return null
        val candidates = codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(cfg.mimeType, ignoreCase = true) }
        }
        val declared = candidates.filter { info ->
            runCatching {
                info.getCapabilitiesForType(cfg.mimeType).videoCapabilities
                    ?.isSizeSupported(cfg.width, cfg.height) == true
            }.getOrDefault(false)
        }.mapTo(HashSet()) { it.name }
        if (declared.isEmpty()) {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=mirror_decoder generation=$generation event=undeclared_dimensions " +
                    "mime=${cfg.mimeType} size=${cfg.width}x${cfg.height}")
        }
        // A codec may advertise dimensions but still fail configure/start for this Surface.
        // Some TVs also declare less than they decode, so the others are the last resort.
        for (candidate in candidates.sortedWith(
            compareBy({ it.name == lastFailedCodec }, { it.name !in declared }, { !it.hardwareVideoDecoder })
        )) {
            if (!surface.isValid || !run.running.get()) return null
            val codecName = candidate.name
            val lowLatencySupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                runCatching {
                    candidate.getCapabilitiesForType(cfg.mimeType)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                }.getOrDefault(false)

            fun tryStart(lowLatency: Boolean): MediaCodec? {
                val instance = runCatching { MediaCodec.createByCodecName(codecName) }
                    .onFailure { logCodecFailure(generation, "create_candidate", it) }.getOrNull()
                    ?: return null
                val attemptFormat = MediaFormat.createVideoFormat(cfg.mimeType, cfg.width, cfg.height)
                if (csdBytes.isNotEmpty()) {
                    attemptFormat.setByteBuffer("csd-0", ByteBuffer.wrap(csdBytes))
                }
                attemptFormat.setInteger(MediaFormat.KEY_PRIORITY, 0) // Real time.
                // The default of some decoders is too small for the first picture of a sharp screen.
                attemptFormat.setInteger(
                    MediaFormat.KEY_MAX_INPUT_SIZE,
                    (cfg.width * cfg.height * 3 / 4).coerceIn(MIN_INPUT_BYTES, NativeSharedMemory.MAX_VIDEO_PACKET_BYTES)
                )
                if (lowLatency) attemptFormat.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                return runCatching {
                    instance.configure(attemptFormat, surface, null, 0)
                    run.firstFrame = true
                    run.reportsLost = false
                    instance.setOnFrameRenderedListener({ activeCodec, ptsUs, shownNs ->
                        if (isVisibleRun(run) && !run.hidden && codec === activeCodec &&
                            watchdog.onFrameRendered(shownNs)
                        ) {
                            run.reportsLost = false
                            run.stats.onShown(ptsUs, shownNs)?.let { report ->
                                logPace(run, report)
                                onReport(report.summary(cfg, codecName))
                            }
                            onFirstPicture(run, codecName, startedMs)
                        }
                    }, renderListenerHandler)
                    instance.start()
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=mirror_decoder generation=$generation event=codec_started codec=$codecName " +
                            "size=${cfg.width}x${cfg.height} lowLatency=$lowLatency")
                    instance
                }.onFailure {
                    logCodecFailure(generation, if (lowLatency) "start_low_latency" else "start_basic", it)
                    runCatching { instance.release() }
                }.getOrNull()
            }

            if (lowLatencySupported) {
                tryStart(true)?.let { return it }
                if (!surface.isValid || !run.running.get()) return null
                Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                    "route=mirror_decoder generation=$generation event=retry_basic codec=$codecName")
            }
            tryStart(false)?.let { return it }
        }
        Log.w(PLAYBACK_DIAGNOSTICS_TAG,
            "route=mirror_decoder generation=$generation event=all_candidates_failed " +
                "mime=${cfg.mimeType} size=${cfg.width}x${cfg.height}")
        return null
    }

    private fun logCodecFailure(generation: Int, operation: String, error: Throwable) {
        val failure = error as? MediaCodec.CodecException
        Log.w(PLAYBACK_DIAGNOSTICS_TAG,
            "route=mirror_decoder generation=$generation event=codec_error operation=$operation " +
                "type=${error.javaClass.simpleName} code=${failure?.errorCode ?: "-"} " +
                "diagnostic=${failure?.diagnosticInfo ?: "-"} recoverable=${failure?.isRecoverable ?: "-"} " +
                "transient=${failure?.isTransient ?: "-"}")
    }

    private fun releaseCodec(activeCodec: MediaCodec, reclaimed: Boolean = false) {
        if (codec === activeCodec) codec = null
        if (!reclaimed) runCatching { activeCodec.stop() }
        runCatching { activeCodec.release() }
    }

    private fun decodeLoop(run: DecodeRun, outputWatchdog: MirrorOutputWatchdog) {
        val bufferInfo = MediaCodec.BufferInfo()
        val frameClock = MirrorFrameClock(audioClockOffsetNs)
        val inDecoder = PicturesInDecoder()
        // A recreated decoder has no previous timestamp. Rebuild references from past packets
        // without pacing them as live video. A last, stationary picture remains visible.
        val replay = MirrorReplay(System.nanoTime())
        val generation = run.stream.generation
        var activeCodec = codec
        var lastFailedCodec: String? = null
        var lastStalledCodec: String? = null
        var lastRestartMs = SystemClock.elapsedRealtime()
        outputWatchdog.awaitFirstFrame()

        fun requestRestart() {
            lastRestartMs = SystemClock.elapsedRealtime()
            NativeSharedMemory.nativeRequestVideoRestart(run.epoch)
        }

        fun recover(codecToRelease: MediaCodec, operation: String, error: IllegalStateException? = null) {
            if (error != null && run.running.get()) logCodecFailure(generation, operation, error)
            val reclaimed = (error as? MediaCodec.CodecException)?.errorCode ==
                MediaCodec.CodecException.ERROR_RECLAIMED
            if (run.running.get()) Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=mirror_decoder generation=$generation event=await_keyframe reason=$operation")
            // Some decoders start and then reject the first picture. Choosing the same one again would never show it.
            val failedAtStart = run.firstFrame && !reclaimed && operation != "surface"
            val name = runCatching { codecToRelease.name }.getOrNull()
            // One stop can come from a busy TV. Another decoder is often slower, so it takes over after a second one.
            if (failedAtStart || (operation == "render_stall" && name == lastStalledCodec)) lastFailedCodec = name
            if (operation == "render_stall") lastStalledCodec = name
            releaseCodec(codecToRelease, reclaimed)
            activeCodec = null
            run.heldOutput = -1
            if (run.withoutScreen) {
                // Another app may need the decoder. This one starts again with the screen.
                run.running.set(false)
                return
            }
            inDecoder.clear()
            outputWatchdog.beginRecovery()
            frameGate.resetGate()
            requestRestart()
            renderListenerHandler.post {
                if (isVisibleRun(run)) onRecovering()
            }
        }

        fun changeSurface(change: SurfaceChange) {
            if (Build.VERSION.SDK_INT < 26) return
            val surface = change.surface ?: (run.placeholder ?: SurfaceTexture(false).let { it to Surface(it) }
                .also { run.placeholder = it }).second
            run.surface = surface
            run.withoutScreen = change.surface == null
            if (run.withoutScreen) {
                outputWatchdog.hideScreen()
                run.stats.reset()
            }
            val current = activeCodec
            if (current == null) {
                if (!run.withoutScreen) outputWatchdog.awaitFirstFrame(System.nanoTime())
                return
            }
            try {
                current.setOutputSurface(surface)
                if (run.withoutScreen) return
                run.firstFrame = true
                outputWatchdog.awaitFirstFrame(System.nanoTime())
                val held = run.heldOutput
                run.heldOutput = -1
                run.reportsLost = Build.VERSION.SDK_INT < 29
                if (held >= 0) {
                    current.releaseOutputBuffer(held, true)
                    outputWatchdog.onOutputReleased()
                    confirmWithoutReport(run, current, outputWatchdog)
                } else requestRestart()
                Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                    "route=mirror_decoder generation=$generation event=screen_returned held=${held >= 0}")
            } catch (error: IllegalStateException) {
                recover(current, "surface", error)
            } catch (error: IllegalArgumentException) {
                recover(current, "surface", IllegalStateException(error))
            }
        }

        fun handleSurfaceChange() {
            run.surfaceChange.getAndSet(null)?.let { change ->
                try {
                    changeSurface(change)
                } finally {
                    change.done.countDown()
                }
            }
        }

        while (run.running.get()) {
            handleSurfaceChange()
            if (!run.withoutScreen && outputWatchdog.recoveryExpired()) {
                Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                    "route=mirror_decoder generation=$generation event=recovery_timeout")
                activeCodec?.let { releaseCodec(it) }
                activeCodec = null
                run.heldOutput = -1
                frameGate.resetGate()
                outputWatchdog.parkUntilKeyFrame()
                renderListenerHandler.post {
                    if (isVisibleRun(run)) {
                        onWaitingForKeyFrame()
                    }
                }
            }
            if (outputWatchdog.waitingForKeyFrame &&
                SystemClock.elapsedRealtime() - lastRestartMs >= RESTART_INTERVAL_MS
            ) requestRestart()
            activeCodec?.let { current ->
                try {
                    drainOutputBuffers(run, current, bufferInfo, frameClock, outputWatchdog, inDecoder)
                    if (run.running.get() && !run.withoutScreen && outputWatchdog.renderStalled()) {
                        recover(current, "render_stall")
                    }
                } catch (error: IllegalStateException) {
                    recover(current, "output", error)
                }
            }

            val readBytes = NativeSharedMemory.nativeReadVideoPacket(
                packetBuffer,
                generation,
                run.epoch
            )
            if (readBytes == -1) {
                // Stale generation skipped by ring; retry immediately.
                continue
            }
            if (readBytes <= MirrorFrameGate.PACKET_HEADER_BYTES) {
                if (readBytes <= 0) {
                    runCatching { Thread.sleep(IDLE_POLL_SLEEP_MS) }
                }
                continue
            }

            packetBuffer.position(0)
            val ptsUs = packetBuffer.long
            val flags = packetBuffer.int
            val payloadSize = packetBuffer.int
            val arrivalNs = packetBuffer.long * 1_000L
            val availablePayload = readBytes - MirrorFrameGate.PACKET_HEADER_BYTES
            if (payloadSize <= 0 || payloadSize > availablePayload) {
                continue
            }

            if ((flags and MirrorFrameGate.FLAG_CODEC_CONFIG) != 0) {
                val configBytes = ByteArray(payloadSize)
                packetBuffer.position(MirrorFrameGate.PACKET_HEADER_BYTES)
                packetBuffer.get(configBytes)
                val newCodecConfig = frameGate.onCodecConfig(configBytes)
                if (activeCodec == null) {
                    if (outputWatchdog.waitingForKeyFrame) continue
                    if (run.surface.isValid && run.running.get()) {
                        val created = createAndConfigureCodec(run, configBytes, outputWatchdog, lastFailedCodec)
                        if (created != null) {
                            if (run.running.get()) {
                                activeCodec = created
                                codec = created
                            } else {
                                releaseCodec(created)
                            }
                        }
                    }
                    // csd-0 was already passed into MediaCodec.configure(); skip duplicate queueInputBuffer.
                    continue
                } else if (!newCodecConfig) {
                    // Identical SPS/PPS already configured on activeCodec; skip duplicate re-config buffer.
                    continue
                }
            }

            val decodeOnly = replay.decodeOnly(arrivalNs, flags)
            val picture = flags and MirrorFrameGate.FLAG_CODEC_CONFIG == 0
            if (picture && !decodeOnly && !run.withoutScreen) run.stats.onReceived(payloadSize)

            if (!frameGate.shouldSubmitFrame(flags)) {
                continue
            }

            if (activeCodec == null && (flags and MirrorFrameGate.FLAG_KEY_FRAME) != 0) {
                val csd = frameGate.getCachedCodecConfig()
                if (run.surface.isValid && csd != null && run.running.get()) {
                    val wasWaiting = outputWatchdog.waitingForKeyFrame
                    if (!outputWatchdog.resumeAtKeyFrame()) continue
                    if (wasWaiting) Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=mirror_decoder generation=$generation event=retry_on_keyframe")
                    val created = createAndConfigureCodec(run, csd, outputWatchdog, lastFailedCodec)
                    if (created != null) {
                        if (run.running.get()) {
                            activeCodec = created
                            codec = created
                        } else {
                            releaseCodec(created)
                        }
                    }
                }
            }
            val currentCodec = activeCodec ?: continue

            val showAtNs = if (decodeOnly) null else frameClock.showAtNs(ptsUs, arrivalNs)
            var inputIndex = -1
            val inputBuffer = try {
                if (showAtNs != null && showAtNs - System.nanoTime() <= MirrorFrameClock.MAX_WAIT_NS) {
                    // The picture waits here because a decoder has room for only a few finished ones.
                    while (run.running.get() && run.surfaceChange.get() == null &&
                        showAtNs - System.nanoTime() > frameClock.leadNs
                    ) {
                        drainOutputBuffers(run, currentCodec, bufferInfo, frameClock, outputWatchdog, inDecoder)
                        runCatching { Thread.sleep(IDLE_POLL_SLEEP_MS) }
                    }
                }
                val waitingSinceMs = SystemClock.elapsedRealtime()
                while (run.running.get() && activeCodec === currentCodec &&
                    SystemClock.elapsedRealtime() - waitingSinceMs < INPUT_STALL_MS
                ) {
                    if (run.surfaceChange.get() != null) {
                        handleSurfaceChange()
                        if (activeCodec !== currentCodec) break
                    }
                    inputIndex = currentCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) break
                    drainOutputBuffers(run, currentCodec, bufferInfo, frameClock, outputWatchdog, inDecoder)
                }
                if (activeCodec !== currentCodec) continue
                if (inputIndex < 0) {
                    if (run.running.get()) recover(currentCodec, "input_stall")
                    continue
                }
                currentCodec.getInputBuffer(inputIndex)
            } catch (error: IllegalStateException) {
                recover(currentCodec, "input_or_output", error)
                continue
            }
            if (inputBuffer == null || payloadSize > inputBuffer.capacity()) {
                recover(currentCodec, "input_buffer_unavailable")
                continue
            }
            inputBuffer.clear()

            packetBuffer.limit(MirrorFrameGate.PACKET_HEADER_BYTES + payloadSize)
            packetBuffer.position(MirrorFrameGate.PACKET_HEADER_BYTES)
            inputBuffer.put(packetBuffer)
            packetBuffer.limit(packetBuffer.capacity())

            // Android 14 can rebuild decoder references without allocating output for the old pictures.
            var codecFlags = 0
            if (decodeOnly && Build.VERSION.SDK_INT >= 34) {
                codecFlags = MediaCodec.BUFFER_FLAG_DECODE_ONLY
            } else if (picture) inDecoder.add(
                ptsUs, PicturesInDecoder.Picture(
                    queuedNs = System.nanoTime(),
                    showAtNs = showAtNs,
                    arrivalNs = arrivalNs,
                    decodeOnly = decodeOnly,
                    followed = (flags and MirrorFrameGate.FLAG_FOLLOWED) != 0
                )
            )
            if (!picture) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
            }
            if ((flags and MirrorFrameGate.FLAG_KEY_FRAME) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }

            try {
                currentCodec.queueInputBuffer(inputIndex, 0, payloadSize, ptsUs, codecFlags)
                frameGate.onFrameSubmitted(flags)
                if (decodeOnly) outputWatchdog.onReplayed() else if (picture) outputWatchdog.onFrameQueued()
            } catch (error: IllegalStateException) {
                recover(currentCodec, "queue_input", error)
            }
        }
    }

    private fun onFirstPicture(run: DecodeRun, codecName: String, startedMs: Long) {
        if (!run.firstFrame) return
        run.firstFrame = false
        Log.i(PLAYBACK_DIAGNOSTICS_TAG,
            "route=mirror_decoder generation=${run.stream.generation} event=first_frame codec=$codecName " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedMs}")
        onFirstFrameRendered()
    }

    /** Without reports from Android, a picture sent to the screen is the best proof that it appeared. */
    private fun confirmWithoutReport(run: DecodeRun, activeCodec: MediaCodec, watchdog: MirrorOutputWatchdog) {
        if (!run.reportsLost) return
        val sentNs = System.nanoTime()
        renderListenerHandler.post {
            if (run.reportsLost && isVisibleRun(run) && !run.hidden && codec === activeCodec &&
                watchdog.onFrameRendered(sentNs)
            ) onFirstPicture(run, "unreported", SystemClock.elapsedRealtime())
        }
    }

    private fun isVisibleRun(run: DecodeRun): Boolean = activeRun === run && run.running.get()

    private fun drainOutputBuffers(
        run: DecodeRun,
        activeCodec: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        frameClock: MirrorFrameClock,
        outputWatchdog: MirrorOutputWatchdog,
        inDecoder: PicturesInDecoder
    ) {
        val source = run.stream.video
        // When several pictures are ready, showing each one would only add delay.
        var newest = -1
        var newestPtsUs = 0L
        fun finish(index: Int, show: Boolean) {
            if (index < 0) return
            activeCodec.releaseOutputBuffer(index, show)
            outputWatchdog.onOutputReleased(show)
            if (show) confirmWithoutReport(run, activeCodec, outputWatchdog)
        }
        while (run.running.get()) {
            val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIndex >= 0) {
                val videoFrame = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                if (!videoFrame) {
                    activeCodec.releaseOutputBuffer(outIndex, false)
                    continue
                }
                val picture = inDecoder.remove(bufferInfo.presentationTimeUs)
                if (picture?.decodeOnly == true) {
                    finish(outIndex, show = false)
                    continue
                }
                val nowNs = System.nanoTime()
                if (picture != null) {
                    frameClock.onDecoded(nowNs - picture.queuedNs, nowNs)
                    if (!run.withoutScreen) picture.showAtNs?.let { frameClock.onOutputTiming(it, nowNs) }
                    run.decodingNs = frameClock.decodingNs
                }
                val renderTime = picture?.showAtNs?.takeIf { it > nowNs && it - nowNs <= MirrorFrameClock.MAX_WAIT_NS }
                // The decoder needs a late picture, but the person does not. The newest one is always shown.
                if (picture != null && skipsLatePicture(
                        nowNs, picture.showAtNs, picture.arrivalNs, run.lastPictureNs,
                        followed = picture.followed || inDecoder.newestPtsUs > bufferInfo.presentationTimeUs
                    )
                ) {
                    finish(outIndex, show = false)
                } else if (renderTime == null || run.withoutScreen) {
                    finish(newest, show = false)
                    run.lastPictureNs = nowNs
                    newest = outIndex
                    newestPtsUs = bufferInfo.presentationTimeUs
                } else {
                    if (newest >= 0) {
                        run.stats.onSent(newestPtsUs, nowNs)?.let { logPace(run, it) }
                        finish(newest, show = true)
                        newest = -1
                    }
                    run.lastPictureNs = nowNs
                    activeCodec.releaseOutputBuffer(outIndex, renderTime)
                    run.stats.onSent(bufferInfo.presentationTimeUs, renderTime)?.let { logPace(run, it) }
                    outputWatchdog.onOutputReleased()
                    confirmWithoutReport(run, activeCodec, outputWatchdog)
                }
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val outFmt = activeCodec.outputFormat
                val codedWidth = outFmt.integerOr(MediaFormat.KEY_WIDTH, 0)
                val codedHeight = outFmt.integerOr(MediaFormat.KEY_HEIGHT, 0)
                val cropWidth = cropSize(outFmt, "crop-left", "crop-right", codedWidth)
                val cropHeight = cropSize(outFmt, "crop-top", "crop-bottom", codedHeight)
                val size = mirrorPresentationSize(
                    source.width, source.height, codedWidth, codedHeight, cropWidth, cropHeight
                )
                if (size != null) {
                    val (width, height) = size
                    Log.i(TAG, "Mirror output size: ${width}x$height (coded ${codedWidth}x$codedHeight)")
                    onVideoSizeChanged?.let { callback ->
                        renderListenerHandler.post {
                            if (isVisibleRun(run) && codec === activeCodec) callback(width, height)
                        }
                    }
                }
                continue
            } else if (outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                continue
            } else {
                break
            }
        }
        if (!run.withoutScreen) {
            if (newest >= 0) run.stats.onSent(newestPtsUs, System.nanoTime())?.let { logPace(run, it) }
            finish(newest, show = true)
        } else if (newest >= 0) {
            finish(run.heldOutput, show = false)
            run.heldOutput = newest
        }
    }

    private fun cropSize(format: MediaFormat, startKey: String, endKey: String, codedSize: Int): Int {
        val start = format.integerOr(startKey, -1)
        val end = format.integerOr(endKey, -1)
        return if (start >= 0 && end in start until codedSize) end - start + 1 else 0
    }
}

/** What the decoder does not return with its finished pictures. */
private class PicturesInDecoder {
    class Picture(
        val queuedNs: Long, val showAtNs: Long?, val arrivalNs: Long, val decodeOnly: Boolean, val followed: Boolean
    )

    var newestPtsUs = Long.MIN_VALUE
        private set

    // A decoder that drops pictures must not fill the memory.
    private val pictures = object : LinkedHashMap<Long, Picture>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Picture>?): Boolean = size > 256
    }

    fun add(ptsUs: Long, picture: Picture) {
        pictures[ptsUs] = picture
        newestPtsUs = ptsUs
    }

    fun remove(ptsUs: Long): Picture? = pictures.remove(ptsUs)

    fun clear() {
        pictures.clear()
        newestPtsUs = Long.MIN_VALUE
    }
}

/** Shared by the decoder worker and the active codec's render callback. */
internal class MirrorOutputWatchdog(private val elapsedMs: () -> Long) {
    private companion object {
        // A decoder may keep a few pictures while the screen of the phone does not change.
        const val PENDING_FRAME_THRESHOLD = 16
        const val STARTUP_FRAME_THRESHOLD = 8
        const val STALL_TIMEOUT_MS = 2_000L
        const val RECOVERY_TIMEOUT_MS = 5_000L
    }

    private var visibleSinceNs: Long? = Long.MIN_VALUE
    private var queuedFrames = 0
    private var waitingSinceMs = 0L
    private var firstFrameDeadlineMs: Long? = null
    private var recoveryStartedMs: Long? = null
    private var hasRendered = false
    private var lastOutputMs: Long? = null
    private var retryAtMs: Long? = null

    val waitingForKeyFrame: Boolean
        @Synchronized get() = retryAtMs != null

    @Synchronized
    fun parkUntilKeyFrame() {
        firstFrameDeadlineMs = null
        recoveryStartedMs = null
        lastOutputMs = null
        queuedFrames = 0
        hasRendered = false
        retryAtMs = elapsedMs() + RECOVERY_TIMEOUT_MS
    }

    @Synchronized
    fun resumeAtKeyFrame(): Boolean {
        val retryAt = retryAtMs ?: return true
        val now = elapsedMs()
        if (now < retryAt) return false
        retryAtMs = null
        recoveryStartedMs = now
        return true
    }

    @Synchronized
    fun hideScreen() {
        visibleSinceNs = null
    }

    @Synchronized
    fun awaitFirstFrame(sinceNs: Long = Long.MIN_VALUE) {
        visibleSinceNs = sinceNs
        recoveryStartedMs = null
        // Frames queued for a placeholder surface cannot confirm the visible surface.
        queuedFrames = 0
        hasRendered = false
        lastOutputMs = null
        firstFrameDeadlineMs = if (retryAtMs == null) elapsedMs() + RECOVERY_TIMEOUT_MS else null
    }

    @Synchronized
    fun onFrameQueued() {
        if (queuedFrames == 0) waitingSinceMs = elapsedMs()
        if (queuedFrames < PENDING_FRAME_THRESHOLD) queuedFrames++
    }

    @Synchronized
    fun onOutputReleased(show: Boolean = true) {
        // Discarding a stale buffer cannot confirm that a picture reached the screen.
        if (show) lastOutputMs = elapsedMs()
    }

    @Synchronized
    fun onFrameRendered(shownNs: Long = Long.MAX_VALUE): Boolean {
        // MediaCodec may deliver reports for the previous surface in a later batch.
        if (shownNs < (visibleSinceNs ?: return false)) return false
        // Android may batch or omit individual callbacks. One callback proves progress.
        queuedFrames = 0
        hasRendered = true
        firstFrameDeadlineMs = null
        recoveryStartedMs = null
        return true
    }

    @Synchronized
    fun beginRecovery() {
        if (recoveryStartedMs == null) recoveryStartedMs = elapsedMs()
        firstFrameDeadlineMs = null
        lastOutputMs = null
        queuedFrames = 0
    }

    /** A long mirroring takes seconds to decode again from its last key frame. That is progress, not a failure. */
    @Synchronized
    fun onReplayed() {
        if (firstFrameDeadlineMs != null) firstFrameDeadlineMs = elapsedMs() + RECOVERY_TIMEOUT_MS
        if (recoveryStartedMs != null) recoveryStartedMs = elapsedMs()
    }

    @Synchronized
    fun recoveryExpired(): Boolean {
        val now = elapsedMs()
        return recoveryStartedMs?.let { now - it >= RECOVERY_TIMEOUT_MS } == true ||
            firstFrameDeadlineMs?.let { now >= it } == true
    }

    @Synchronized
    fun renderStalled(): Boolean {
        val threshold = if (hasRendered) PENDING_FRAME_THRESHOLD else STARTUP_FRAME_THRESHOLD
        if (recoveryStartedMs != null || queuedFrames < threshold) return false
        // A busy TV can lose the reports of Android for many seconds while the pictures appear. Starting again a
        // decoder that still delivers them would stop the image.
        val started = if (hasRendered) maxOf(waitingSinceMs, lastOutputMs ?: waitingSinceMs) else waitingSinceMs
        return elapsedMs() - started >= STALL_TIMEOUT_MS
    }
}

/** Maps the sender's NTP video PTS to Android's monotonic presentation clock. */
