package com.tvplayair.receiver.video

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import com.tvplayair.receiver.video.DirectPlaybackRecovery.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectPlaybackRecoveryTest {
    private var now = 0L
    private val recovery = DirectPlaybackRecovery { now }

    @Test
    fun liveWindowErrorReturnsToTheLiveEdge() {
        assertEquals(Action.PREPARE_AT_LIVE_EDGE, recovery.next(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test
    fun networkRecoveryIsBoundedBeforeTheVideoStarts() {
        val code = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        repeat(3) { assertEquals(Action.PREPARE, recovery.next(code)) }
        assertEquals(Action.GIVE_UP, recovery.next(code))
    }

    @Test
    fun playingVideoWaitsForItsNetworkOrServerForOneMinute() {
        for ((code, status) in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED to null,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS to 503
        )) {
            recovery.onPlaying()
            val start = now
            repeat(19) {
                now = start + it * 3_000L
                assertEquals(Action.PREPARE, recovery.next(code, httpStatus = status))
            }
            now = start + 60_000L
            assertEquals(Action.GIVE_UP, recovery.next(code, httpStatus = status))
        }
    }

    @Test
    fun missingOrForbiddenMediaIsNotAnOutage() {
        recovery.onPlaying()
        for (status in listOf(403, 404, 410)) {
            assertEquals(Action.GIVE_UP,
                recovery.next(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, httpStatus = status))
        }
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

    @Test
    fun decoderThatFailsWhileItStopsIsOpenedAgain() {
        fun thrownIn(className: String) = IllegalStateException().apply {
            stackTrace = arrayOf(StackTraceElement(className, "native_stop", null, -2))
        }
        val code = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK
        assertTrue(isCodecStateError(RuntimeException(thrownIn("android.media.MediaCodec"))))
        assertFalse(isCodecStateError(thrownIn("com.example.Player")))
        repeat(3) { assertEquals(Action.PREPARE, recovery.next(code, codecStateError = true)) }
        assertEquals(Action.GIVE_UP, recovery.next(code, codecStateError = true))
        recovery.reset()
        assertEquals(Action.GIVE_UP, recovery.next(code))
    }
}
