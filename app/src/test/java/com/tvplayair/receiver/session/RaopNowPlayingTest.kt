package com.tvplayair.receiver.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val genBeforeFlush = checkNotNull(session.beginArtwork(source, null))

        // App switch on the same RTSP socket sends FLUSH and new metadata.
        session.onFlush(source)
        session.track(source, 200L, RaopTrack("Song B", "App B", null))
        val genAfterFlush = checkNotNull(session.beginArtwork(source, null))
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
        val gen = checkNotNull(session.beginArtwork(source, null))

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
        session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))

        session.onFlush(phone)
        session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))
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
        session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))

        session.onFlush(phone)
        session.progress(phone, RaopProgressRange(0L, 0L, 2_000_000L))
        assertNull(shown?.track)
    }

    @Test
    fun progressSurvivesTimestampWrapAndTheSenderBuffer() {
        val range = checkNotNull(RaopMetadataParser.progress("progress: 4294923196/44100/8775900\r\n"))
        assertEquals(200_000L, range.durationMs)
        assertEquals(2_000L, range.positionMs)
        assertEquals(0L, RaopProgressRange(50_000L, 40_000L, 500_000L).positionMs)
        assertNull(RaopMetadataParser.progress("volume: -10.0"))
        assertNull(RaopMetadataParser.progress("progress: a/b"))
    }

    @Test
    fun aCoverThatArrivesBeforeItsTitleIsShownWithIt() {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { shown = it }
        val phone = Any()
        session.activate(phone)
        session.track(phone, 100L, RaopTrack("First", null, null))
        session.artwork(phone, 100L, byteArrayOf(1), session.beginArtwork(phone, 100L))

        val item = checkNotNull(session.beginArtwork(phone, 200L))
        session.track(phone, 200L, RaopTrack("Second", null, null))
        assertNull(shown?.artwork)
        session.artwork(phone, 200L, byteArrayOf(2), item)
        assertEquals("Second", shown?.track?.title)
        assertArrayEquals(byteArrayOf(2), shown?.artwork)
        assertNull(session.beginArtwork(phone, 100L))
    }

    @Test
    fun anItemWithEmptyNamesReplacesThePreviousOne() {
        val empty = byteArrayOf('m'.code.toByte(), 'i'.code.toByte(), 'n'.code.toByte(), 'm'.code.toByte(), 0, 0, 0, 0)
        assertEquals(RaopTrack(null, null, null), RaopMetadataParser.track(empty))
        val other = byteArrayOf('c'.code.toByte(), 'a'.code.toByte(), 'p'.code.toByte(), 's'.code.toByte(), 0, 0, 0, 0)
        assertNull(RaopMetadataParser.track(other))
    }

    @Test
    fun progressRunsStopsOnFlushAndDoesNotPassToAnotherItem() {
        var now = 1_000L
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession({ now }) { shown = it }
        val phone = Any()
        session.activate(phone)
        session.progress(phone, RaopProgressRange(0L, 441_000L, 4_410_000L))
        // The title of the same item can arrive after its progress.
        session.track(phone, 1_000L, RaopTrack("First", null, null))
        assertEquals(15_000L, shown?.progress?.positionAt(6_000L))
        assertEquals(100_000L, shown?.progress?.positionAt(900_000L))

        now = 6_000L
        session.onFlush(phone)
        assertEquals(15_000L, shown?.progress?.positionAt(60_000L))
        session.track(phone, 2_000L, RaopTrack("Second", null, null))
        assertNull(shown?.progress)

        session.progress(phone, RaopProgressRange(0L, 0L, 4_410_000L))
        // The next item starts where this one ends.
        session.track(phone, 4_410_000L, RaopTrack("Third", null, null))
        assertNull(shown?.progress)
    }

    @Test
    fun anUnreadableCoverOfANewItemRemovesThePreviousOne() {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession { shown = it }
        val phone = Any()
        session.activate(phone)
        session.track(phone, 100L, RaopTrack("First", null, null))
        session.artwork(phone, 100L, byteArrayOf(1), session.beginArtwork(phone, 100L))

        session.artwork(phone, 200L, null, session.beginArtwork(phone, 200L))
        assertNull(shown?.artwork)
        assertNull(shown?.track)
    }

    private class Screen(var now: Long = 0L) {
        var shown: RaopNowPlaying? = null
        val session = RaopNowPlayingSession({ now }) { shown = it }
        val phone = Any().also { session.activate(it) }
    }

    private val first = RaopTrack("First", "A", null)
    private val second = RaopTrack("Second", "B", null)

    @Test
    fun aLateCoverWithoutTimestampDoesNotReachTheNextSong() {
        for (at in listOf(null, 100L)) with(Screen()) {
            session.track(phone, at, first)
            val item = checkNotNull(session.beginArtwork(phone, null))
            session.track(phone, null, second)
            session.artwork(phone, null, byteArrayOf(1), item)
            assertEquals(second, shown?.track)
            assertNull(shown?.artwork)
        }
    }

    @Test
    fun aLateCoverDoesNotReplaceANewerOneOfTheSameSong() = with(Screen()) {
        session.track(phone, 100L, first)
        val old = checkNotNull(session.beginArtwork(phone, 100L))
        val new = checkNotNull(session.beginArtwork(phone, 100L))
        assertFalse(session.isArtworkCurrent(old))
        session.artwork(phone, 100L, null, new)
        session.artwork(phone, 100L, byteArrayOf(1), old)
        assertNull(shown?.artwork)
    }

    @Test
    fun aNewSongDoesNotInheritProgressWithoutFlush() {
        // The second case skips to a song whose clock is still inside the previous one.
        for (at in listOf(null, 3_000_000L)) with(Screen()) {
            session.track(phone, at?.let { 100L }, first)
            session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))
            session.track(phone, at, second)
            assertEquals(second, shown?.track)
            assertNull(shown?.progress)
        }
    }

    @Test
    fun aSongAfterASeekDoesNotInheritItsProgress() = with(Screen()) {
        session.track(phone, null, first)
        session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))
        session.onFlush(phone)
        session.progress(phone, RaopProgressRange(0L, 4_000_000L, 8_000_000L))
        session.track(phone, null, second)
        assertNull(shown?.progress)
    }

    @Test
    fun progressThatArrivesBeforeItsTitleIsKept() {
        for (flush in listOf(false, true)) with(Screen()) {
            session.track(phone, null, first)
            session.progress(phone, RaopProgressRange(0L, 0L, 8_000_000L))
            if (flush) session.onFlush(phone)
            session.progress(phone, RaopProgressRange(0L, 0L, 4_410_000L))
            session.track(phone, null, second)
            assertEquals(100_000L, shown?.progress?.durationMs)
            session.track(phone, null, first)
            assertNull(shown?.progress)
        }
    }

    @Test
    fun completingTheNamesOfASongKeepsItsCoverAndProgress() = with(Screen()) {
        session.track(phone, null, RaopTrack("First", null, null))
        session.progress(phone, RaopProgressRange(0L, 0L, 4_410_000L))
        val late = checkNotNull(session.beginArtwork(phone, null))
        session.track(phone, null, first)
        session.artwork(phone, null, byteArrayOf(1), late)
        session.track(phone, null, first.copy(album = "Album"))
        assertEquals("Album", shown?.track?.album)
        assertArrayEquals(byteArrayOf(1), shown?.artwork)
        assertEquals(100_000L, shown?.progress?.durationMs)
    }

    @Test
    fun aRemovedCoverDoesNotReturnAfterASeek() {
        for (at in listOf(null, 90_000L)) with(Screen()) {
            session.track(phone, 5_000L, first)
            session.artwork(phone, 5_000L, byteArrayOf(1))
            session.onFlush(phone)
            session.artwork(phone, at, null, session.beginArtwork(phone, at))
            session.track(phone, 90_000L, first)
            assertEquals(first, shown?.track)
            assertNull(shown?.artwork)
        }
    }

    private class PlayingSong {
        var now = 10_000L
        var shown: RaopNowPlaying? = null
        val phone = Any()
        val session = RaopNowPlayingSession(nowMs = { now }) { shown = it }
        val progress get() = checkNotNull(shown?.progress)

        init {
            session.activate(phone)
            session.track(phone, 0L, RaopTrack("Song", "Artist", null))
            report(positionSec = 60)
        }

        fun report(positionSec: Long) =
            session.progress(phone, RaopProgressRange(0L, positionSec * 44_100L, 200L * 44_100L))
    }

    @Test
    fun aPauseThatOnlyStopsTheSoundStopsTheClockAtTheLastSound() = with(PlayingSong()) {
        now += 6_500
        session.onSoundStopped(phone, quietMs = 1_500)

        assertFalse(progress.running)
        assertEquals(65_000L, progress.positionAt(now + 30_000))
        now += 30_000
        session.onSoundReturned(phone, lostMs = 0)
        assertEquals(66_000L, progress.positionAt(now + 1_000))
    }

    @Test
    fun theSongMovesOnByWhatTheNetworkLost() = with(PlayingSong()) {
        now += 5_000
        session.onSoundStopped(phone, quietMs = 1_500)
        now += 500
        session.onSoundReturned(phone, lostMs = 2_000)

        assertEquals(65_500L, progress.positionAt(now))
    }

    @Test
    fun aLateReportAfterThePauseDoesNotStartTheClock() = with(PlayingSong()) {
        now += 5_000
        session.onSoundStopped(phone, quietMs = 1_500)
        report(positionSec = 70)

        assertFalse(progress.running)
        now += 9_000
        session.onSoundReturned(phone, lostMs = 2_000)
        assertEquals(70_000L, progress.positionAt(now))
        assertEquals(71_000L, progress.positionAt(now + 1_000))
    }

    @Test
    fun soundAfterAFlushWaitsForTheNewPosition() = with(PlayingSong()) {
        now += 5_000
        session.onSoundStopped(phone, quietMs = 1_500)
        session.onFlush(phone)
        session.onSoundReturned(phone, lostMs = 0)
        assertFalse(progress.running)

        report(positionSec = 90)
        assertEquals(91_000L, progress.positionAt(now + 1_000))
    }
}
