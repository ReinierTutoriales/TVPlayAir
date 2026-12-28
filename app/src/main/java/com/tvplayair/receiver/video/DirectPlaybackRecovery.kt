package com.tvplayair.receiver.video

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException

/** Decides which Media3 errors a new prepare() can fix. Attempts are bounded per interruption. */
internal class DirectPlaybackRecovery(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    enum class Action { GIVE_UP, PREPARE, PREPARE_AT_LIVE_EDGE, PREPARE_AS_HLS, PREPARE_WITH_H264 }

    private var attempts = 0
    private var hasPlayed = false
    private var failingSinceMs: Long? = null
    private var triedHls = false
    private var triedH264 = false

    fun reset() {
        attempts = 0
        hasPlayed = false
        failingSinceMs = null
        triedHls = false
        triedH264 = false
    }

    fun onPlaying() {
        attempts = 0
        hasPlayed = true
        failingSinceMs = null
    }

    /**
     * [failedVideoMimeType] is the format of the video decoder that failed, if one did.
     * [httpStatus] is the answer of the media server, if it gave one.
     * [codecStateError] is the result of [isCodecStateError].
     */
    fun next(
        errorCode: Int,
        failedVideoMimeType: String? = null,
        httpStatus: Int? = null,
        codecStateError: Boolean = false
    ): Action {
        // A video that was playing waits for its network or server. Media3 paces the loads of each attempt.
        if (hasPlayed && isOutage(errorCode, httpStatus)) {
            val now = nowMs()
            val since = failingSinceMs ?: now.also { failingSinceMs = it }
            return if (now - since < MAX_OUTAGE_MS) Action.PREPARE else Action.GIVE_UP
        }
        val action = when (errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> Action.PREPARE_AT_LIVE_EDGE
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> Action.PREPARE
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
                if (isOutage(errorCode, httpStatus)) Action.PREPARE else Action.GIVE_UP
            // Media3 infers HLS from the URL extension, which a playlist URL may lack.
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                if (triedHls) Action.GIVE_UP else Action.PREPARE_AS_HLS
            // A TV can announce a codec and then reject the stream. Most streams also offer H.264.
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
                if (triedH264 || failedVideoMimeType == null || failedVideoMimeType == MimeTypes.VIDEO_H264) {
                    Action.GIVE_UP
                } else Action.PREPARE_WITH_H264
            // The player has already let go of that decoder, and prepare() opens a new one.
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK ->
                if (codecStateError) Action.PREPARE else Action.GIVE_UP
            else -> Action.GIVE_UP
        }
        if (action == Action.GIVE_UP || attempts >= MAX_ATTEMPTS) return Action.GIVE_UP
        attempts++
        if (action == Action.PREPARE_AS_HLS) triedHls = true
        if (action == Action.PREPARE_WITH_H264) triedH264 = true
        return action
    }

    private fun isOutage(errorCode: Int, httpStatus: Int?): Boolean = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> true
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            httpStatus != null && (httpStatus in 500..599 || httpStatus == 408 || httpStatus == 429)
        else -> false
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val MAX_OUTAGE_MS = 60_000L
    }
}

/**
 * Android 11 and 12 can throw while Media3 1.12.0-rc02 stops a decoder that failed or that the TV took back.
 * Media3 reports it as an unexpected error (corrected in androidx/media ac389713 and 9c491992).
 */
internal fun isCodecStateError(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(6).any {
        it is IllegalStateException && it.stackTrace.firstOrNull()?.className == "android.media.MediaCodec"
    }
