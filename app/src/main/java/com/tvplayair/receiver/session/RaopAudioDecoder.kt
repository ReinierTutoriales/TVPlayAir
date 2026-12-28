package com.tvplayair.receiver.session

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import com.tvplayair.receiver.video.integerOr
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class RaopAudioCodec {
    PCM_L16_48K,
    PCM_L16_44K1,
    ALAC,
    AAC_LC,
    AAC_ELD
}

/**
 * Stereo 16-bit PCM resampler (e.g. 44.1 kHz -> 48 kHz) normalizing incoming RAOP audio to the
 * fixed 48 kHz Oboe ring format. A windowed-sinc filter keeps the treble free of the distortion that
 * interpolating between neighbouring samples adds. The output is [DELAY_FRAMES] input frames late.
 * It allocates only when the source rate changes.
 */
internal class PcmResampler {
    companion object {
        const val TARGET_SAMPLE_RATE = 48_000
        const val MIN_SOURCE_SAMPLE_RATE = 8_000
        const val CHANNELS = 2
        const val MAX_DRIFT_PPM = 500
        private const val DRIFT_STEP_PPM = 150
        private const val PPM_SCALE = 1_000_000L
        private const val INPUT_FRAME_INTERVAL = TARGET_SAMPLE_RATE * PPM_SCALE

        private const val TAPS = 64
        private const val HALF = TAPS / 2
        internal const val DELAY_FRAMES = HALF - 1
        private const val PHASES = 256
        private const val KAISER_BETA = 7.0
        // Passes up to 19.5 kHz of a 44.1 kHz source.
        private const val CUTOFF = 0.952

        /** The ring holds about two seconds. Its normal level is the prebuffer, near 12 %. */
        internal fun computeDriftPpm(fillPercent: Int): Int = when (fillPercent) {
            in 0..3 -> DRIFT_STEP_PPM
            in 24..100 -> -DRIFT_STEP_PPM
            else -> 0
        }

        /** One row of weights for each position between two input frames. */
        private fun filter(srcRate: Int): FloatArray {
            val cutoff = CUTOFF * minOf(1.0, TARGET_SAMPLE_RATE.toDouble() / srcRate)
            val table = FloatArray((PHASES + 1) * TAPS)
            val row = DoubleArray(TAPS)
            for (phase in 0..PHASES) {
                for (tap in 0 until TAPS) {
                    val distance = tap - DELAY_FRAMES - phase.toDouble() / PHASES
                    val x = PI * cutoff * distance
                    val sinc = if (abs(x) < 1e-9) 1.0 else sin(x) / x
                    val edge = (distance / HALF).coerceIn(-1.0, 1.0)
                    row[tap] = sinc * besselI0(KAISER_BETA * sqrt(1.0 - edge * edge))
                }
                val sum = row.sum()
                for (tap in 0 until TAPS) table[phase * TAPS + tap] = (row[tap] / sum).toFloat()
            }
            return table
        }

        private fun besselI0(x: Double): Double {
            var term = 1.0
            var sum = 1.0
            var k = 1
            while (term > sum * 1e-12) {
                term *= (x / (2 * k)) * (x / (2 * k))
                sum += term
                k++
            }
            return sum
        }
    }

    private var weights = FloatArray(0)
    private var weightsRate = 0
    // The last TAPS frames, written twice so that they can always be read in one piece.
    private val history = FloatArray(TAPS * 2 * CHANNELS)
    private var oldest = 0
    // Position of the next output sample between two input frames.
    // Fixed-point phase keeps fractional source rates and history across drift changes.
    private var phase = 0L
    private var hasPreviousFrame = false

    fun reset() {
        oldest = 0
        phase = 0L
        hasPreviousFrame = false
    }

    fun resampleStereoI16(
        src: ShortArray,
        srcFrames: Int,
        srcRate: Int,
        dst: ShortArray,
        driftPpm: Int = 0
    ): Int {
        if (srcFrames <= 0 || srcRate < MIN_SOURCE_SAMPLE_RATE) return 0
        if (weightsRate != srcRate) {
            weights = filter(srcRate)
            weightsRate = srcRate
        }
        val clampedDrift = driftPpm.coerceIn(-MAX_DRIFT_PPM, MAX_DRIFT_PPM)
        val effectiveRate = (srcRate.toLong() * (PPM_SCALE - clampedDrift))
            .coerceAtLeast(MIN_SOURCE_SAMPLE_RATE * PPM_SCALE)

        var outSamples = 0
        var inputFrame = 0
        if (!hasPreviousFrame) {
            repeat(TAPS) { push(src[0], src[1]) }
            dst[outSamples++] = src[0]
            dst[outSamples++] = src[1]
            phase = effectiveRate
            hasPreviousFrame = true
            inputFrame = 1
        }
        while (inputFrame < srcFrames) {
            push(src[inputFrame * CHANNELS], src[inputFrame * CHANNELS + 1])
            while (phase <= INPUT_FRAME_INTERVAL) {
                interpolate(dst, outSamples)
                outSamples += CHANNELS
                phase += effectiveRate
            }
            phase -= INPUT_FRAME_INTERVAL
            inputFrame++
        }
        return outSamples / CHANNELS
    }

    private fun push(left: Short, right: Short) {
        val at = oldest * CHANNELS
        history[at] = left.toFloat()
        history[at + 1] = right.toFloat()
        history[at + TAPS * CHANNELS] = left.toFloat()
        history[at + TAPS * CHANNELS + 1] = right.toFloat()
        oldest = (oldest + 1) % TAPS
    }

    private fun interpolate(dst: ShortArray, at: Int) {
        val position = phase.toFloat() / INPUT_FRAME_INTERVAL * PHASES
        val row = position.toInt().coerceAtMost(PHASES - 1)
        val blend = position - row
        val first = row * TAPS
        val table = weights
        var sample = oldest * CHANNELS
        var left = 0f
        var right = 0f
        for (tap in first until first + TAPS) {
            val weight = table[tap] + (table[tap + TAPS] - table[tap]) * blend
            left += history[sample] * weight
            right += history[sample + 1] * weight
            sample += CHANNELS
        }
        dst[at] = toPcm(left)
        dst[at + 1] = toPcm(right)
    }

    private fun toPcm(value: Float): Short =
        value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
}

/**
 * Fills the time of lost audio, so that the reserve of the player does not shrink with each lost packet.
 * It plays the last audio backwards while it fades out, and blends the next audio in. Both ends join
 * without a click. Samples are interleaved stereo.
 */
internal class LostAudioFiller {
    private companion object {
        const val CHANNELS = PcmResampler.CHANNELS
        const val HISTORY_FRAMES = 2_048
        const val FADE_FRAMES = 2_205
        const val BLEND_FRAMES = 128
    }

    private val history = ShortArray(HISTORY_FRAMES * CHANNELS)
    private var historyFrames = 0
    private var filledFrames = 0

    fun reset() {
        historyFrames = 0
        filledFrames = 0
    }

    /** Call with all the audio that arrives, before it is played. */
    fun onAudio(samples: ShortArray, frames: Int) {
        if (filledFrames > 0) {
            val blend = minOf(BLEND_FRAMES, frames)
            for (frame in 0 until blend) {
                for (channel in 0 until CHANNELS) {
                    val at = frame * CHANNELS + channel
                    samples[at] = (filler(filledFrames + frame, channel) * (blend - frame) / blend +
                        samples[at] * frame / blend).toShort()
                }
            }
            filledFrames = 0
        }
        val kept = minOf(HISTORY_FRAMES, frames)
        samples.copyInto(history, 0, (frames - kept) * CHANNELS, frames * CHANNELS)
        historyFrames = kept
    }

    fun fill(destination: ShortArray, frames: Int) {
        for (frame in 0 until frames) {
            for (channel in 0 until CHANNELS) {
                destination[frame * CHANNELS + channel] = filler(filledFrames + frame, channel).toShort()
            }
        }
        filledFrames += frames
    }

    /** The last audio backwards, then forwards, and so on. */
    private fun filler(position: Int, channel: Int): Int {
        if (historyFrames == 0 || position >= FADE_FRAMES) return 0
        val within = position % (2 * historyFrames)
        val frame = if (within < historyFrames) historyFrames - 1 - within else within - historyFrames
        return history[frame * CHANNELS + channel] * (FADE_FRAMES - position) / FADE_FRAMES
    }
}

/**
 * Decodes incoming RAOP audio payloads (ALAC via native Apple decoder, AAC-LC / AAC-ELD via
 * MediaCodec, or L16 PCM) inside :session and writes normalized 16-bit / 48 kHz stereo PCM
 * into gProducerAudio.
 */
class RaopAudioDecoder(
    private val onPcm: (peak: Int, durationMs: Double) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "RaopAudioDecoder"
        private const val MAX_PCM_FRAMES = 4096
        private const val MAX_RESAMPLED_FRAMES =
            MAX_PCM_FRAMES * PcmResampler.TARGET_SAMPLE_RATE / PcmResampler.MIN_SOURCE_SAMPLE_RATE
        private const val DEQUEUE_TIMEOUT_US = 2_000L
        private const val MAX_CONCEALED_MS = 200
        private const val AAC_RESTART_INTERVAL_PACKETS = 100

        fun defaultAudioSpecificConfig(
            codec: RaopAudioCodec,
            sampleRate: Int,
            samplesPerFrame: Int = 480
        ): ByteArray? {
            val freqIdx = when (sampleRate) {
                96000 -> 0
                88200 -> 1
                64000 -> 2
                48000 -> 3
                44100 -> 4
                32000 -> 5
                24000 -> 6
                22050 -> 7
                16000 -> 8
                else -> 4
            }
            return when (codec) {
                RaopAudioCodec.AAC_LC -> byteArrayOf(
                    ((2 shl 3) or (freqIdx ushr 1)).toByte(),
                    (((freqIdx and 1) shl 7) or (PcmResampler.CHANNELS shl 3)).toByte()
                )
                RaopAudioCodec.AAC_ELD -> {
                    // objectType=39 (11111 + 000111), freqIdx (4 bits), ch=2 (4 bits),
                    // frameLengthFlag (1 bit: 1 for 480 spf, 0 for 512 spf), 4 zero flags + eldExtType=0
                    val b0 = 0xF8.toByte()
                    val b1 = (0xE0 or ((freqIdx and 0x0F) shl 1) or ((PcmResampler.CHANNELS ushr 3) and 0x01)).toByte()
                    val frameFlag = if (samplesPerFrame == 480) 0x10 else 0x00
                    val b2 = (((PcmResampler.CHANNELS and 0x07) shl 5) or frameFlag).toByte()
                    byteArrayOf(b0, b1, b2, 0x00)
                }
                else -> null
            }
        }
    }

    private var codecType: RaopAudioCodec = RaopAudioCodec.PCM_L16_48K
    private var inputSampleRate: Int = PcmResampler.TARGET_SAMPLE_RATE
    private var aacOutputRate = PcmResampler.TARGET_SAMPLE_RATE
    private var aacOutputChannels = PcmResampler.CHANNELS
    private var aacOutputEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var mediaCodec: MediaCodec? = null
    private var aacFormat: MediaFormat? = null
    private var aacPacketsUntilRestart = 0
    @Volatile
    private var volume = 1f
    private var configured = false
    private var producedFrames = 0L
    private var queuedFrames = 0L
    private var decodeFailures = 0L
    private var aacInputDrops = 0L

    /** Linear gain requested by the sender. The PCM itself arrives at full scale. */
    fun setVolume(gain: Float) {
        volume = gain.coerceIn(0f, 1f)
    }

    @Synchronized
    fun pcmStats(): String =
        "pcmProduced=$producedFrames pcmQueued=$queuedFrames " +
            "pcmRejected=${producedFrames - queuedFrames} decodeFailures=$decodeFailures aacInputDrops=$aacInputDrops " +
            "concealed=$concealedFrames"

    private val srcSamples = ShortArray(MAX_PCM_FRAMES * PcmResampler.CHANNELS)
    private val resampler = PcmResampler()
    private val lostAudio = LostAudioFiller()
    private var concealedFrames = 0L
    private var resamplerGeneration: Int? = null
    private val resampledSamples = ShortArray(MAX_RESAMPLED_FRAMES * PcmResampler.CHANNELS)
    private val directOut: ByteBuffer = ByteBuffer
        .allocateDirect(MAX_RESAMPLED_FRAMES * PcmResampler.CHANNELS * 2)
        .order(ByteOrder.LITTLE_ENDIAN)

    @Synchronized
    fun configure(
        codec: RaopAudioCodec,
        sampleRate: Int,
        csd0: ByteArray? = null,
        samplesPerFrame: Int = 480
    ): Boolean {
        release()
        codecType = codec
        inputSampleRate = sampleRate.coerceAtLeast(PcmResampler.MIN_SOURCE_SAMPLE_RATE)
        aacOutputRate = inputSampleRate
        aacOutputChannels = PcmResampler.CHANNELS
        aacOutputEncoding = AudioFormat.ENCODING_PCM_16BIT
        aacFrameDurationUs = (samplesPerFrame.toLong() * 1_000_000L / inputSampleRate).coerceAtLeast(1L)
        producedFrames = 0L
        queuedFrames = 0L
        decodeFailures = 0L
        aacInputDrops = 0L
        concealedFrames = 0L

        if (codec == RaopAudioCodec.PCM_L16_48K || codec == RaopAudioCodec.PCM_L16_44K1) {
            Log.i(TAG, "Configured PCM decoder ($codec @ $inputSampleRate Hz)")
            configured = true
            return true
        }

        if (codec == RaopAudioCodec.ALAC) {
            val ok = NativeSharedMemory.nativeConfigureAlac(samplesPerFrame, inputSampleRate)
            Log.i(TAG, "Configured ALAC decoder ($inputSampleRate Hz, spf=$samplesPerFrame, ok=$ok)")
            configured = ok
            return ok
        }

        val effectiveCsd0 = csd0?.takeIf { it.isNotEmpty() }
            ?: defaultAudioSpecificConfig(codec, inputSampleRate, samplesPerFrame)

        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            inputSampleRate,
            PcmResampler.CHANNELS
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                if (codec == RaopAudioCodec.AAC_ELD) {
                    MediaCodecInfo.CodecProfileLevel.AACObjectELD
                } else {
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                }
            )
            if (effectiveCsd0 != null && effectiveCsd0.isNotEmpty()) {
                setByteBuffer("csd-0", ByteBuffer.wrap(effectiveCsd0))
            }
        }

        aacFormat = format
        mediaCodec = openAacDecoder(format)

        Log.i(
            TAG,
            "Configured AAC decoder ($codec @ $inputSampleRate Hz, spf=$samplesPerFrame, " +
                "csd0Len=${effectiveCsd0?.size ?: 0}, ok=${mediaCodec != null})"
        )
        configured = mediaCodec != null
        return configured
    }

    private fun openAacDecoder(format: MediaFormat): MediaCodec? {
        var candidate: MediaCodec? = null
        return try {
            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            candidate = created
            created.configure(format, null, null, 0)
            created.start()
            created
        } catch (error: Exception) {
            Log.e(TAG, "Failed to configure AAC decoder ($codecType @ $inputSampleRate Hz)", error)
            candidate?.let { runCatching { it.release() } }
            null
        }
    }

    /** Replaces a decoder that entered its error state, with a bounded retry rate. */
    private fun restartAacDecoder(): MediaCodec? {
        val format = aacFormat ?: return null
        if (aacPacketsUntilRestart > 0) {
            aacPacketsUntilRestart--
            return null
        }
        aacPacketsUntilRestart = AAC_RESTART_INTERVAL_PACKETS
        return openAacDecoder(format)?.also {
            mediaCodec = it
            Log.i(TAG, "AAC decoder restarted")
        }
    }

    private fun discardAacDecoder() {
        aacNextPtsUs = 0L
        aacTimestamps.clear()
        aacGeneration = null
        mediaCodec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        mediaCodec = null
    }

    private val aacTimestamps = LinkedHashMap<Long, Long>()
    private var aacGeneration: Int? = null
    private var aacNextPtsUs = 0L
    private var aacFrameDurationUs = 1L

    @Synchronized
    fun decodeAndPublish(
        payload: ByteArray, offset: Int, length: Int, generationId: Int, senderTimeUs: Long
    ) {
        if (!configured || length <= 0 || offset < 0 || offset > payload.size || length > payload.size - offset) return

        when (codecType) {
            RaopAudioCodec.PCM_L16_48K, RaopAudioCodec.PCM_L16_44K1 -> {
                val frameCount = (length / 4).coerceAtMost(MAX_PCM_FRAMES)
                if (frameCount <= 0) return
                // RAOP L16 is big-endian; convert to host little-endian I16 stereo.
                for (i in 0 until frameCount * 2) {
                    val b0 = payload[offset + i * 2].toInt() and 0xFF
                    val b1 = payload[offset + i * 2 + 1].toInt() and 0xFF
                    srcSamples[i] = ((b0 shl 8) or b1).toShort()
                }
                publishResampled(frameCount, generationId, senderTimeUs)
            }
            RaopAudioCodec.ALAC -> {
                val frameCount = NativeSharedMemory.nativeDecodeAlacToPcm(
                    payload,
                    offset,
                    length,
                    srcSamples
                )
                if (frameCount in 1..MAX_PCM_FRAMES) {
                    publishResampled(frameCount, generationId, senderTimeUs)
                } else {
                    // JNI must not be allowed to advance beyond the preallocated PCM buffers.
                    decodeFailures++
                }
            }
            RaopAudioCodec.AAC_LC, RaopAudioCodec.AAC_ELD -> {
                val decoder = mediaCodec ?: restartAacDecoder() ?: return
                try {
                    decodeAac(decoder, payload, offset, length, generationId, senderTimeUs)
                } catch (error: IllegalStateException) {
                    // Every MediaCodec call can throw once the codec fails. Uncaught, it ends the process.
                    decodeFailures++
                    Log.w(TAG, "AAC decoder failed; replacing it", error)
                    discardAacDecoder()
                }
            }
        }
    }

    /** Plays [frames] of the source rate in place of audio that never arrived. */
    @Synchronized
    fun conceal(frames: Int, generationId: Int) {
        if (!configured || resamplerGeneration != generationId) return
        val rate = if (mediaCodec != null) aacOutputRate else inputSampleRate
        if (frames <= 0 || frames > rate * MAX_CONCEALED_MS / 1_000) return
        // With an empty ring the player was already silent for that time. More audio would only add delay.
        if (NativeSharedMemory.nativeGetAudioRingFillPercent() <= 0) return
        concealedFrames += frames
        var remaining = frames
        while (remaining > 0) {
            val part = minOf(remaining, MAX_PCM_FRAMES)
            lostAudio.fill(srcSamples, part)
            publishPcm(part, generationId, 0L, rate)
            remaining -= part
        }
    }

    private fun decodeAac(
        decoder: MediaCodec, payload: ByteArray, offset: Int, length: Int, generationId: Int, senderTimeUs: Long
    ) {
        if (aacGeneration != generationId) {
            // Clear pending output from the previous generation before accepting new audio.
            if (aacGeneration != null) decoder.flush()
            aacGeneration = generationId
            aacTimestamps.clear()
            aacNextPtsUs = 0L
        }
        var inIdx = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (inIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
            // Output can hold codec capacity. Drain before the bounded retry.
            drainAacOutput(decoder, generationId)
            inIdx = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        }
        if (inIdx >= 0) {
            val inBuf = decoder.getInputBuffer(inIdx)
            if (inBuf != null && length <= inBuf.capacity()) {
                inBuf.clear()
                inBuf.put(payload, offset, length)
                aacNextPtsUs += aacFrameDurationUs
                val inputPtsUs = aacNextPtsUs
                decoder.queueInputBuffer(inIdx, 0, length, inputPtsUs, 0)
                aacTimestamps[inputPtsUs] = senderTimeUs
                if (aacTimestamps.size > 64) aacTimestamps.remove(aacTimestamps.keys.first())
            } else {
                decodeFailures++
                decoder.queueInputBuffer(inIdx, 0, 0, 0L, 0)
            }
        } else if (inIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
            aacInputDrops++
        }
        drainAacOutput(decoder, generationId)
    }

    private fun drainAacOutput(decoder: MediaCodec, generationId: Int) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = decoder.dequeueOutputBuffer(info, 0L)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                updateAacOutputFormat(decoder.outputFormat)
                continue
            }
            if (outIdx < 0) break
            try {
                val outputTimeUs = aacTimestamps.remove(info.presentationTimeUs) ?: 0L
                val outBuf = decoder.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    val frames = if (aacOutputEncoding == AudioFormat.ENCODING_PCM_16BIT &&
                        aacOutputRate >= PcmResampler.MIN_SOURCE_SAMPLE_RATE
                    ) copyPcm16ToStereo(outBuf, info.offset, info.size, aacOutputChannels, srcSamples)
                    else 0
                    if (frames > 0) {
                        publishResampled(frames, generationId, outputTimeUs, aacOutputRate)
                    } else {
                        decodeFailures++
                    }
                }
            } finally {
                decoder.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun updateAacOutputFormat(format: MediaFormat) {
        val rate = format.integerOr(MediaFormat.KEY_SAMPLE_RATE, inputSampleRate)
        val channels = format.integerOr(MediaFormat.KEY_CHANNEL_COUNT, PcmResampler.CHANNELS)
        val encoding = format.integerOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        if (rate != aacOutputRate || channels != aacOutputChannels || encoding != aacOutputEncoding) {
            resampler.reset()
        }
        aacOutputRate = rate
        aacOutputChannels = channels
        aacOutputEncoding = encoding
        val supported = rate >= PcmResampler.MIN_SOURCE_SAMPLE_RATE && channels in 1..2 &&
            encoding == AudioFormat.ENCODING_PCM_16BIT
        Log.println(if (supported) Log.INFO else Log.WARN, TAG,
            "AAC PCM output rate=$rate channels=$channels encoding=$encoding supported=$supported")
    }

    private fun publishResampled(
        srcFrames: Int, generationId: Int, senderTimeUs: Long, srcRate: Int = inputSampleRate
    ) {
        if (resamplerGeneration != generationId) {
            resampler.reset()
            lostAudio.reset()
            resamplerGeneration = generationId
        }
        lostAudio.onAudio(srcSamples, srcFrames)
        publishPcm(srcFrames, generationId, senderTimeUs, srcRate)
    }

    private fun publishPcm(srcFrames: Int, generationId: Int, senderTimeUs: Long, srcRate: Int) {
        val driftPpm = PcmResampler.computeDriftPpm(NativeSharedMemory.nativeGetAudioRingFillPercent())
        val outFrames = resampler.resampleStereoI16(
            src = srcSamples,
            srcFrames = srcFrames,
            srcRate = srcRate,
            dst = resampledSamples,
            driftPpm = driftPpm
        )
        if (outFrames <= 0) return
        onPcm(
            pcmPeak(resampledSamples, outFrames * PcmResampler.CHANNELS),
            outFrames * 1_000.0 / PcmResampler.TARGET_SAMPLE_RATE
        )
        applyPcmVolume(resampledSamples, outFrames * PcmResampler.CHANNELS, volume)
        val byteCount = outFrames * 4
        directOut.clear()
        directOut.asShortBuffer().put(resampledSamples, 0, outFrames * 2)
        directOut.limit(byteCount)
        producedFrames += outFrames
        val written = NativeSharedMemory.nativeWriteAudioPcm(directOut, byteCount, generationId, senderTimeUs)
        queuedFrames += written.coerceIn(0, byteCount) / 4
    }

    @Synchronized
    fun release() {
        configured = false
        aacFormat = null
        aacPacketsUntilRestart = 0
        resampler.reset()
        resamplerGeneration = null
        discardAacDecoder()
    }
}

internal fun pcmPeak(samples: ShortArray, count: Int): Int {
    var peak = 0
    for (index in 0 until count) {
        val value = samples[index].toInt()
        peak = maxOf(peak, if (value < 0) -value else value)
    }
    return peak
}

internal fun applyPcmVolume(samples: ShortArray, count: Int, gain: Float) {
    if (gain >= 1f) return
    val scale = (gain.coerceAtLeast(0f) * 65_536f).toInt()
    for (index in 0 until count) {
        samples[index] = ((samples[index] * scale.toLong()) shr 16).toShort()
    }
}


// MediaCodec PCM is interleaved and uses native byte order.
internal fun copyPcm16ToStereo(
    source: ByteBuffer, offset: Int, size: Int, channels: Int, destination: ShortArray
): Int {
    if (channels !in 1..2 || offset < 0 || size <= 0 ||
        offset > source.capacity() || size > source.capacity() - offset
    ) return 0
    val bytesPerFrame = channels * Short.SIZE_BYTES
    if (size % bytesPerFrame != 0) return 0
    val frames = minOf(size / bytesPerFrame, destination.size / 2)
    val pcm = source.duplicate().order(ByteOrder.nativeOrder())
    pcm.clear()
    pcm.position(offset)
    val samples = pcm.asShortBuffer()
    if (channels == 2) {
        samples.get(destination, 0, frames * 2)
    } else {
        for (frame in 0 until frames) {
            val sample = samples.get()
            destination[2 * frame] = sample
            destination[2 * frame + 1] = sample
        }
    }
    return frames
}
