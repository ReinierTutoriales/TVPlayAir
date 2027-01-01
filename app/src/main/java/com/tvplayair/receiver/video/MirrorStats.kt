package com.tvplayair.receiver.video

import java.util.Locale
import kotlin.math.abs

/** What the TV received and showed during the last seconds of mirroring. */
internal data class MirrorReport(
    val received: Int,
    val shown: Int,
    val fps: Int,
    val periodNs: Long,
    val megabits: Double,
    /** 95 of 100 pictures appear at most this far from the rhythm of the phone. */
    val jitterMs: Int,
    /** The longest time that a picture stayed longer than it did on the phone. */
    val pauseMs: Int,
    /** Positive when the picture is behind the sound. Null without sound. */
    val behindSoundMs: Int?,
    /** Pictures that the TV sent to the screen. A busy Android does not report all of them as shown. */
    val sent: Int,
    val sentJitterMs: Int,
    val sentBehindSoundMs: Int?
) {
    fun summary(video: MirrorVideoConfig, codec: String): String {
        val format = if (video.mimeType.endsWith("hevc")) "HEVC" else "H.264"
        val sound = behindSoundMs?.let { " · sonido $it ms" }.orEmpty()
        val seconds = "%.1f".format(Locale.ROOT, periodNs / 1_000_000_000.0)
        return "${video.width}×${video.height} · $format · $fps fps · $shown/$received en $seconds s · " +
            "${"%.1f".format(Locale.ROOT, megabits)} Mbit/s · " +
            "ritmo $jitterMs ms · pausa $pauseMs ms$sound · $codec"
    }
}

/** Compares when the pictures appear on the TV with when the phone took them. */
internal class MirrorStats(private val audioClockOffsetNs: () -> Long) {
    private var firstSentNs = 0L
    private var startedNs = 0L
    private var received = 0
    private var bytes = 0L
    private var lastPtsNs = 0L
    private var lastShownNs = 0L
    private val errorsMs = ArrayList<Long>()
    private val offsetsNs = ArrayList<Long>()
    private val sentOffsetsNs = ArrayList<Long>()
    private val sentErrorsMs = ArrayList<Long>()
    private val soundOffsetsNs = ArrayList<Long>()
    private var soundReadNs = 0L

    @Synchronized
    fun onReceived(size: Int) {
        received++
        bytes += size
    }

    @Synchronized
    fun onSent(ptsUs: Long, showAtNs: Long): MirrorReport? {
        if (firstSentNs == 0L) firstSentNs = showAtNs
        val offsetNs = showAtNs - ptsUs * 1_000L
        sentOffsetsNs.lastOrNull()?.let { sentErrorsMs += (offsetNs - it) / 1_000_000L }
        sentOffsetsNs += offsetNs
        readSound(showAtNs)
        // A delayed Android callback must not swallow a whole window of sent frames.
        val start = if (startedNs == 0L) firstSentNs else startedNs
        val elapsed = showAtNs - start
        if (elapsed < PERIOD_NS + 1_000_000_000L && sentOffsetsNs.size < MAX_SENT_SAMPLES) return null
        return report(showAtNs, elapsed.coerceAtLeast(1L))
    }

    /** The clock of the sound jumps for a moment when Android is busy, so one reading says little. */
    private fun readSound(nowNs: Long) {
        if (soundReadNs != 0L && nowNs - soundReadNs < SOUND_INTERVAL_NS) return
        soundReadNs = nowNs
        audioClockOffsetNs().takeIf { it != Long.MIN_VALUE }?.let { soundOffsetsNs += it }
    }

    /** Returns a report every [PERIOD_NS]. */
    @Synchronized
    fun onShown(ptsUs: Long, shownNs: Long): MirrorReport? {
        val ptsNs = ptsUs * 1_000L
        if (startedNs == 0L) startedNs = shownNs
        if (lastPtsNs in 1 until ptsNs) errorsMs += (shownNs - lastShownNs - (ptsNs - lastPtsNs)) / 1_000_000L
        lastPtsNs = ptsNs
        lastShownNs = shownNs
        offsetsNs += shownNs - ptsNs
        readSound(shownNs)
        val periodNs = shownNs - startedNs
        if (periodNs < PERIOD_NS) return null
        return report(shownNs, periodNs)
    }

    private fun report(endNs: Long, periodNs: Long): MirrorReport {
        fun middle(offsets: List<Long>): Long? = offsets.sorted().getOrNull(offsets.size / 2)
        val sound = middle(soundOffsetsNs)
        fun behindSoundMs(offsets: List<Long>): Int? =
            sound?.let { middle(offsets)?.minus(it)?.div(1_000_000L)?.toInt() }
        val report = MirrorReport(
            received = received,
            periodNs = periodNs,
            shown = offsetsNs.size,
            fps = (offsetsNs.size * 1_000_000_000.0 / periodNs + 0.5).toInt(),
            megabits = bytes * 8_000.0 / periodNs,
            jitterMs = jitterMs(errorsMs),
            pauseMs = (errorsMs.maxOrNull() ?: 0L).coerceAtLeast(0L).toInt(),
            behindSoundMs = behindSoundMs(offsetsNs),
            sent = sentOffsetsNs.size,
            sentJitterMs = jitterMs(sentErrorsMs),
            sentBehindSoundMs = behindSoundMs(sentOffsetsNs)
        )
        startWindow(endNs)
        return report
    }

    private fun jitterMs(errors: List<Long>): Int =
        errors.map { abs(it) }.sorted().let { it.getOrNull(it.size * 95 / 100) ?: 0L }.toInt()

    @Synchronized
    fun reset() {
        lastPtsNs = 0L
        lastShownNs = 0L
        startWindow(0L)
    }

    private fun startWindow(startNs: Long) {
        firstSentNs = 0L
        startedNs = startNs
        received = 0
        bytes = 0L
        errorsMs.clear()
        offsetsNs.clear()
        sentOffsetsNs.clear()
        sentErrorsMs.clear()
        soundOffsetsNs.clear()
        soundReadNs = 0L
    }

    private companion object {
        const val MAX_SENT_SAMPLES = 1024
        const val PERIOD_NS = 5_000_000_000L
        const val SOUND_INTERVAL_NS = 100_000_000L
    }
}
