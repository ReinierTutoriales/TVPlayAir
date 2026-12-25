package com.tvplayair.receiver.video

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException

/** Decides which Media3 errors a new prepare() can fix. Attempts are bounded per interruption. */
internal class DirectPlaybackRecovery {
    enum class Action { GIVE_UP, PREPARE, PREPARE_AT_LIVE_EDGE, PREPARE_AS_HLS, PREPARE_WITH_H264 }

    private var attempts = 0
    private var triedHls = false
    private var triedH264 = false

    fun reset() {
        attempts = 0
        triedHls = false
        triedH264 = false
    }

    fun onPlaying() {
        attempts = 0
    }

    /** [failedVideoMimeType] is the format of the video decoder that failed, if one did. */
    fun next(errorCode: Int, failedVideoMimeType: String? = null): Action {
        val action = when (errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> Action.PREPARE_AT_LIVE_EDGE
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> Action.PREPARE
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
            else -> Action.GIVE_UP
        }
        if (action == Action.GIVE_UP || attempts >= MAX_ATTEMPTS) return Action.GIVE_UP
        attempts++
        if (action == Action.PREPARE_AS_HLS) triedHls = true
        if (action == Action.PREPARE_WITH_H264) triedH264 = true
        return action
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
