package com.tvplayair.receiver.session

/**
 * Decides when RAOP audio is the user's current choice again after a video took the TV.
 *
 * iOS keeps the audio session open while a video plays, and senders do not always stop the video
 * when another app starts music. Only sound that keeps arriving proves the change.
 */
internal class AudioTakeover(private val nowMs: () -> Long) {
    class Decision

    private var pending: Decision? = null
    private var superseded = false
    private var videoPlaying = false
    private var videoStartedAtMs = 0L
    private var audioStartedDuringVideo = false
    private var describedAfterVideo = false
    private var audibleMs = 0.0
    private var lastAudibleAtMs = 0L
    private var mirrorSound = false

    @Synchronized
    fun onVideoStarted() {
        pending = null
        superseded = true
        videoPlaying = true
        audioStartedDuringVideo = false
        audibleMs = 0.0
        describedAfterVideo = false
        videoStartedAtMs = nowMs()
    }

    @Synchronized
    fun onVideoEnded() {
        videoPlaying = false
        audibleMs = 0.0
    }

    /**
     * The sound of a mirrored screen stays open while that phone plays a video on the TV.
     * It is not a new choice, so it returns only when the video ends.
     */
    @Synchronized
    fun onAudioSession(ofMirroring: Boolean) {
        pending = null
        mirrorSound = ofMirroring
        audioStartedDuringVideo = videoPlaying && !ofMirroring
        describedAfterVideo = false
        audibleMs = 0.0
    }

    /** The sender described what its audio session plays. With sound, that is a choice after the video. */
    @Synchronized
    fun onAudioDescribed() {
        if (!videoPlaying || describedAfterVideo || mirrorSound) return
        // An existing stream can describe its old song late. A new transport may describe it only once.
        if (!audioStartedDuringVideo && nowMs() - videoStartedAtMs < DESCRIPTION_SETTLE_MS) return
        describedAfterVideo = true
        audibleMs = 0.0
    }

    /** A seek keeps the track description, but only new audio may displace the video. */
    @Synchronized
    fun onAudioFlush() {
        pending = null
        audibleMs = 0.0
    }

    @Synchronized
    fun onAudioStopped() {
        onAudioFlush()
        describedAfterVideo = false
        audioStartedDuringVideo = false
    }

    /** Reserve one handoff without taking the playback lock on the decoder thread. */
    @Synchronized
    fun onPcm(peak: Int, durationMs: Double): Decision? {
        if (pending != null || !superseded || peak < AUDIBLE_PEAK || (videoPlaying && mirrorSound)) return null
        val now = nowMs()
        // Audio that the sender had already buffered can still arrive.
        val guardMs = if (describedAfterVideo) DESCRIPTION_SETTLE_MS else SETTLE_MS
        if (videoPlaying && now - videoStartedAtMs < guardMs) return null
        if (now - lastAudibleAtMs > MAX_GAP_MS) audibleMs = 0.0
        lastAudibleAtMs = now
        audibleMs += durationMs
        val neededMs = when {
            !videoPlaying -> AFTER_VIDEO_MS
            describedAfterVideo -> DESCRIBED_MS
            else -> OVER_VIDEO_MS
        }
        if (audibleMs < neededMs) return null
        return Decision().also { pending = it }
    }

    /** Called under the playback lock, so a later video cannot start between validation and handoff. */
    @Synchronized
    fun claim(decision: Decision): Boolean {
        if (pending !== decision) return false
        pending = null
        superseded = false
        videoPlaying = false
        return true
    }

    private companion object {
        const val AUDIBLE_PEAK = 64 // About -54 dBFS.
        const val SETTLE_MS = 3_000L
        const val DESCRIPTION_SETTLE_MS = 1_000L
        const val MAX_GAP_MS = 1_000L
        const val OVER_VIDEO_MS = 1_500.0
        const val DESCRIBED_MS = 400.0
        // Between two videos the sender app can emit a moment of local sound.
        const val AFTER_VIDEO_MS = 800.0
    }
}
