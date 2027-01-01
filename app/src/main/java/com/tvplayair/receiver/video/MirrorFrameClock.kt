package com.tvplayair.receiver.video

import kotlin.math.abs

private const val LATE_NS = 30_000_000L
private const val LATE_WITHOUT_CLOCK_NS = 250_000_000L
// A TV that never catches up still has to show something.
private const val LATE_STEP_NS = 66_000_000L

/**
 * Whether to leave out a picture because its moment passed and a newer one exists. Showing each of them on a slow TV
 * would keep the picture behind the sound for good.
 */
internal fun skipsLatePicture(
    nowNs: Long, showAtNs: Long?, arrivalNs: Long, lastPictureNs: Long, followed: Boolean
): Boolean {
    val late = if (showAtNs != null) nowNs - showAtNs > LATE_NS else nowNs - arrivalNs > LATE_WITHOUT_CLOCK_NS
    return followed && late && nowNs - lastPictureNs < LATE_STEP_NS
}

/**
 * Decides when each mirrored picture appears.
 *
 * A Wi-Fi delivers some pictures late and then several at once. Shown on arrival, a film jumps. Each picture therefore
 * waits a little and appears at the rhythm of the phone, together with its sound when there is any.
 */
internal class MirrorFrameClock(private val audioClockOffsetNs: () -> Long) {
    private val fastest = RecentExtreme(::minOf)
    private val latest = RecentExtreme(::maxOf)
    // The shortest time, because a picture that waits for a free place in the decoder takes longer. Sending the next
    // ones even earlier would fill it more.
    private val decoding = RecentExtreme(::minOf)
    private var soundNs = Long.MIN_VALUE
    private var soundReadNs = 0L
    private var lastValidSoundNs = 0L
    private var offsetNs: Long? = null
    private var lastPtsNs = 0L
    private var interrupted = false

    private var extraLeadNs = 0L
    private var earlyFrames = 0

    // A fast decode can hide intermittent scheduling stalls. Allow up to two more
    // frames at 60 Hz, then return to the normal buffer once output is early again.
    fun onOutputTiming(showAtNs: Long, nowNs: Long) {
        val remaining = showAtNs - nowNs
        if (remaining < 0) {
            earlyFrames = 0
            extraLeadNs = (extraLeadNs + 4 * MS).coerceAtMost(32 * MS)
        } else if (remaining >= 16 * MS && extraLeadNs > 0) {
            if (++earlyFrames >= 60) {
                extraLeadNs -= 4 * MS
                earlyFrames = 0
            }
        } else earlyFrames = 0
    }

    /** How long before its moment a picture has to reach the decoder. */
    val leadNs: Long
        get() = decodingNs + DECODER_MARGIN_NS + extraLeadNs

    val decodingNs: Long
        get() = decoding.value ?: 0L

    fun onDecoded(tookNs: Long, nowNs: Long) {
        // A decoder can keep a picture until the next one arrives. That says nothing about its speed.
        if (tookNs in 0..MAX_DECODING_NS) decoding.add(tookNs, nowNs)
    }

    /** The moment for a picture that arrived at [arrivalNs], or null to show it as soon as possible. */
    fun showAtNs(ptsUs: Long, arrivalNs: Long): Long? {
        // The sender is not trusted. These limits keep the arithmetic below far from an overflow.
        if (ptsUs !in 1..MAX_PTS_US || arrivalNs !in 1..MAX_PTS_US * 1_000L) return null
        val ptsNs = ptsUs * 1_000L
        val tripNs = arrivalNs - ptsNs
        val bestNs = fastest.add(tripNs, arrivalNs)
        val behindNs = tripNs - bestNs
        // No delay can hide a longer interruption, and the pictures that catch up after it say nothing new.
        if (behindNs > MAX_DELAY_NS) interrupted = true else if (behindNs < MIN_DELAY_NS) interrupted = false
        val lateNs = if (interrupted) latest.value ?: 0L else latest.add(behindNs, arrivalNs)

        if (soundReadNs == 0L || arrivalNs - soundReadNs >= SOUND_INTERVAL_NS) {
            soundNs = audioClockOffsetNs()
            soundReadNs = arrivalNs
        }
        val smoothNs = bestNs + (lateNs + leadNs).coerceIn(MIN_DELAY_NS, MAX_DELAY_NS)
        // A picture that arrives after its sound cannot wait for it.
        val sound = soundNs.takeIf { it != Long.MIN_VALUE && it >= bestNs && it <= bestNs + MAX_SOUND_NS }
        if (sound != null) lastValidSoundNs = arrivalNs
        // Nobody notices a picture slightly behind its sound, but everybody notices a jump.
        val wantedNs = if (sound == null) smoothNs else maxOf(sound, minOf(smoothNs, sound + MAX_BEHIND_SOUND_NS))

        val current = offsetNs
        val sinceLastNs = ptsNs - lastPtsNs
        lastPtsNs = ptsNs
        if (current == null || sinceLastNs !in 0..STILL_NS || abs(wantedNs - current) > MAX_SLEW_NS) {
            offsetNs = wantedNs
            // Nothing moves on the first picture, so it has nothing to wait for.
            return if (current == null) null else ptsNs + wantedNs
        }
        // A single failed audio timestamp read is common during a callback. After sustained
        // loss, drain excess delay gradually so presentation timestamps keep increasing.
        val catchUp = sound == null && arrivalNs - lastValidSoundNs >= SOUND_GRACE_NS &&
            current - bestNs > MAX_DELAY_NS
        val stepNs = if (catchUp) sinceLastNs / 3 else sinceLastNs / 10
        val missingNs = wantedNs - current
        val nextNs = if (abs(missingNs) < TOLERANCE_NS) current else current + missingNs.coerceIn(-stepNs, stepNs)
        offsetNs = nextNs
        return ptsNs + nextNs
    }

    /** The extreme of the last 5 to 10 seconds. */
    private class RecentExtreme(private val choose: (Long, Long) -> Long) {
        private var previous: Long? = null
        private var current: Long? = null
        private var sinceNs = 0L
        val value: Long?
            get() = previous?.let { old -> current?.let { choose(old, it) } ?: old } ?: current

        fun add(sample: Long, nowNs: Long): Long {
            if (current == null || nowNs - sinceNs >= PERIOD_NS) {
                previous = current
                current = sample
                sinceNs = nowNs
            } else current = choose(checkNotNull(current), sample)
            return checkNotNull(value)
        }
    }

    companion object {
        private const val MS = 1_000_000L
        private const val MAX_PTS_US = Long.MAX_VALUE / 2_000L
        private const val PERIOD_NS = 5_000L * MS
        private const val SOUND_INTERVAL_NS = 100L * MS
        private const val SOUND_GRACE_NS = 3 * SOUND_INTERVAL_NS
        private const val DECODER_MARGIN_NS = 40L * MS
        private const val MAX_DECODING_NS = 120L * MS
        private const val MIN_DELAY_NS = 60L * MS
        private const val MAX_SOUND_NS = 800L * MS
        private const val MAX_BEHIND_SOUND_NS = 60L * MS
        private const val MAX_SLEW_NS = 1_000L * MS
        private const val STILL_NS = 1_000L * MS
        private const val TOLERANCE_NS = 8L * MS

        /** The longest wait without sound. */
        const val MAX_DELAY_NS = 250L * MS

        /** A picture for a later moment than this has a wrong time. */
        const val MAX_WAIT_NS = MAX_SOUND_NS + MAX_DELAY_NS
    }
}
