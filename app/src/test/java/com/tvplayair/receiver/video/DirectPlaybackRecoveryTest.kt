package com.tvplayair.receiver.video

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import com.tvplayair.receiver.video.DirectPlaybackRecovery.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPlaybackRecoveryTest {
    private val recovery = DirectPlaybackRecovery()

    @Test
    fun liveWindowErrorReturnsToTheLiveEdge() {
        assertEquals(Action.PREPARE_AT_LIVE_EDGE, recovery.next(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test
    fun networkRecoveryIsBoundedUntilPlaybackResumes() {
        val code = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        repeat(3) { assertEquals(Action.PREPARE, recovery.next(code)) }
        assertEquals(Action.GIVE_UP, recovery.next(code))

        recovery.onPlaying()
        assertEquals(Action.PREPARE, recovery.next(code))
    }

    @Test
    fun unknownContainerIsRetriedAsHlsOnlyOncePerPlayback() {
        val code = PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
        assertEquals(Action.PREPARE_AS_HLS, recovery.next(code))
        recovery.onPlaying()
        assertEquals(Action.GIVE_UP, recovery.next(code))

        recovery.reset()
        assertEquals(Action.PREPARE_AS_HLS, recovery.next(code))
    }

    @Test
    fun permanentErrorsAreReportedImmediately() {
        assertEquals(Action.GIVE_UP, recovery.next(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals(Action.GIVE_UP, recovery.next(PlaybackException.ERROR_CODE_DECODING_FAILED))
    }

    @Test
    fun rejectedVideoFormatIsRetriedWithH264OnlyOncePerPlayback() {
        val code = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        assertEquals(Action.PREPARE_WITH_H264, recovery.next(code, MimeTypes.VIDEO_H265))
        recovery.onPlaying()
        assertEquals(Action.GIVE_UP, recovery.next(code, MimeTypes.VIDEO_H265))

        recovery.reset()
        assertEquals(Action.PREPARE_WITH_H264, recovery.next(code, MimeTypes.VIDEO_H265))
    }

    @Test
    fun failedH264IsNotRetriedWithH264() {
        assertEquals(Action.GIVE_UP,
            recovery.next(PlaybackException.ERROR_CODE_DECODING_FAILED, MimeTypes.VIDEO_H264))
    }
}
