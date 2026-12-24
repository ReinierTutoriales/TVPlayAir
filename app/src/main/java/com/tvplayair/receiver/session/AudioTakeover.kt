package com.tvplayair.receiver.session

/**
 * Decides when RAOP audio is the user's current choice again after a video took the TV.
 *
 * iOS keeps the audio session open while a video plays, and senders do not always stop the video
 * when another app starts music. Only sound that keeps arriving proves the change.
 */
internal class AudioTakeover(private val nowMs: () -> Long) {
    private var superseded = false
    private var videoPlaying = false
    private var ignoreUntilMs = 0L
    private var audibleMs = 0.0
    private var lastAudibleAtMs = 0L

    @Synchronized
    fun onVideoStarted() {
        superseded = true
        videoPlaying = true
        audibleMs = 0.0
        // Audio that the sender had already buffered can still arrive.
        ignoreUntilMs = nowMs() + SETTLE_MS
    }

    @Synchronized
    fun onVideoEnded() {
        videoPlaying = false
        audibleMs = 0.0
    }

    /** Returns true once, when the audio must be presented and any video must end. */
    @Synchronized
    fun onPcm(peak: Int, durationMs: Double): Boolean {
        if (!superseded || peak < AUDIBLE_PEAK) return false
        val now = nowMs()
        if (videoPlaying && now < ignoreUntilMs) return false
        if (now - lastAudibleAtMs > MAX_GAP_MS) audibleMs = 0.0
        lastAudibleAtMs = now
        audibleMs += durationMs
        if (audibleMs < if (videoPlaying) OVER_VIDEO_MS else AFTER_VIDEO_MS) return false
        superseded = false
        videoPlaying = false
        return true
    }

    private companion object {
        const val AUDIBLE_PEAK = 64 // About -54 dBFS.
        const val SETTLE_MS = 3_000L
        const val MAX_GAP_MS = 1_000L
        const val OVER_VIDEO_MS = 1_500.0
        // Between two videos the sender app can emit a moment of local sound.
        const val AFTER_VIDEO_MS = 800.0
    }
}
