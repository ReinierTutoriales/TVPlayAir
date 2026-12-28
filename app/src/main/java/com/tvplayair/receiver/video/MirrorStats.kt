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
    val behindSoundMs: Int?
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
    private var startedNs = 0L
    private var received = 0
    private var bytes = 0L
    private var lastPtsNs = 0L
    private var lastShownNs = 0L
    private val errorsMs = ArrayList<Long>()
    private val offsetsNs = ArrayList<Long>()

    @Synchronized
    fun onReceived(size: Int) {
        received++
        bytes += size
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
        val periodNs = shownNs - startedNs
        if (periodNs < PERIOD_NS) return null
        val sound = audioClockOffsetNs()
        val report = MirrorReport(
            received = received,
            periodNs = periodNs,
            shown = offsetsNs.size,
            fps = (offsetsNs.size * 1_000_000_000.0 / periodNs + 0.5).toInt(),
            megabits = bytes * 8_000.0 / periodNs,
            jitterMs = errorsMs.map { abs(it) }.sorted().let { it.getOrNull(it.size * 95 / 100) ?: 0L }.toInt(),
            pauseMs = (errorsMs.maxOrNull() ?: 0L).coerceAtLeast(0L).toInt(),
            behindSoundMs = if (sound == Long.MIN_VALUE) null
            else ((offsetsNs.sorted()[offsetsNs.size / 2] - sound) / 1_000_000L).toInt()
        )
        startWindow(shownNs)
        return report
    }

    @Synchronized
    fun reset() {
        lastPtsNs = 0L
        lastShownNs = 0L
        startWindow(0L)
    }

    private fun startWindow(startNs: Long) {
        startedNs = startNs
        received = 0
        bytes = 0L
        errorsMs.clear()
        offsetsNs.clear()
    }

    private companion object {
        const val PERIOD_NS = 5_000_000_000L
    }
}
