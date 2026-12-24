package com.tvplayair.receiver.video

import androidx.media3.common.PlaybackException

/** Decides which Media3 errors a new prepare() can fix. Attempts are bounded per interruption. */
internal class DirectPlaybackRecovery {
    enum class Action { GIVE_UP, PREPARE, PREPARE_AT_LIVE_EDGE, PREPARE_AS_HLS }

    private var attempts = 0
    private var triedHls = false

    fun reset() {
        attempts = 0
        triedHls = false
    }

    fun onPlaying() {
        attempts = 0
    }

    fun next(errorCode: Int): Action {
        val action = when (errorCode) {
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> Action.PREPARE_AT_LIVE_EDGE
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> Action.PREPARE
            // Media3 infers HLS from the URL extension, which a playlist URL may lack.
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                if (triedHls) Action.GIVE_UP else Action.PREPARE_AS_HLS
            else -> Action.GIVE_UP
        }
        if (action == Action.GIVE_UP || attempts >= MAX_ATTEMPTS) return Action.GIVE_UP
        attempts++
        if (action == Action.PREPARE_AS_HLS) triedHls = true
        return action
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
    }
}
