package com.tvplayair.receiver.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RaopNowPlayingTest {
    @Test
    fun lateArtworkFromBeforeFlushCannotOverwriteNextAppOnSameConnection() {
        var latest: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { latest = it }
        val source = Any()

        session.activate(source)
        session.track(source, 100L, RaopTrack("Song A", "App A", null))
        val genBeforeFlush = checkNotNull(session.itemGenerationFor(source))

        // App switch on the same RTSP socket sends FLUSH and new metadata.
        session.onFlush(source)
        session.track(source, 200L, RaopTrack("Song B", "App B", null))
        val genAfterFlush = checkNotNull(session.itemGenerationFor(source))
        session.artwork(source, 200L, byteArrayOf(2, 2), genAfterFlush)

        // Late async artwork from App A must not overwrite App B.
        session.artwork(source, 100L, byteArrayOf(1, 1), genBeforeFlush)

        assertEquals("Song B", latest?.track?.title)
        assertArrayEquals(byteArrayOf(2, 2), latest?.artwork)
    }

    @Test
    fun artworkWithoutRtpInfoIsAcceptedForCurrentTimestampedTrack() {
        var latest: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { latest = it }
        val source = Any()

        session.activate(source)
        session.track(source, 500L, RaopTrack("Track 1", "Artist", null))
        val gen = checkNotNull(session.itemGenerationFor(source))

        session.artwork(source, null, byteArrayOf(9, 8, 7), gen)

        assertEquals("Track 1", latest?.track?.title)
        assertArrayEquals(byteArrayOf(9, 8, 7), latest?.artwork)
    }

    @Test
    fun anotherAppOnTheSameSessionReplacesTheTitleEvenIfItsClockStartsLower() {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { shown = it }
        val phone = Any()
        val first = RaopTrack("First", "A", null)
        val second = RaopTrack("Second", "B", null)
        session.activate(phone)
        session.track(phone, 3_000_000L, first)
        session.artwork(phone, 3_000_000L, byteArrayOf(1))

        session.onFlush(phone)
        session.track(phone, 1_000L, second)
        assertEquals(second, shown?.track)
        assertNull(shown?.artwork)
    }

    @Test
    fun aSeekKeepsTheCoverOfTheSameItem() {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { shown = it }
        val phone = Any()
        val track = RaopTrack("Song", "A", null)
        session.activate(phone)
        session.track(phone, 5_000L, track)
        session.artwork(phone, 5_000L, byteArrayOf(1))
        session.progress(phone, 8_000_000L)

        session.onFlush(phone)
        session.progress(phone, 8_000_000L)
        session.track(phone, 90_000L, track)
        assertEquals(track, shown?.track)
        assertEquals(1, shown?.artwork?.size)
    }

    @Test
    fun anUntitledItemDoesNotKeepThePreviousTitle() {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { shown = it }
        val phone = Any()
        session.activate(phone)
        session.track(phone, 5_000L, RaopTrack("Song", "A", null))
        session.progress(phone, 8_000_000L)

        session.onFlush(phone)
        session.progress(phone, 2_000_000L)
        assertNull(shown?.track)
    }

    @Test
    fun progressLengthSurvivesTimestampWrap() {
        assertEquals(300L, RaopMetadataParser.progressLength("progress: 4294967196/10/200\r\n"))
        assertNull(RaopMetadataParser.progressLength("volume: -10.0"))
        assertNull(RaopMetadataParser.progressLength("progress: a/b"))
    }
}
