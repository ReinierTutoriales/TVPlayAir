package com.tvplayair.receiver.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTakeoverTest {
    private var now = 10_000L
    private val takeover = AudioTakeover { now }

    /** Plays [ms] of 10 ms packets and returns the moment of the takeover, if any. */
    private fun play(ms: Int, peak: Int = 5_000): Int? {
        for (elapsed in 10..ms step 10) {
            now += 10
            takeover.onPcm(peak, 10.0)?.let {
                assertTrue(takeover.claim(it))
                return elapsed
            }
        }
        return null
    }

    @Test
    fun audioWithoutAnEarlierVideoNeedsNoTakeover() {
        assertEquals(null, play(5_000))
    }

    @Test
    fun musicStartedOverAVideoReplacesItOnce() {
        takeover.onVideoStarted()
        now += 60_000
        assertEquals(1_500, play(5_000))
        assertEquals(null, play(5_000))
    }

    @Test
    fun audioBufferedBeforeTheVideoDoesNotReplaceIt() {
        takeover.onVideoStarted()
        assertEquals(null, play(2_900))
    }

    @Test
    fun silenceAndIsolatedSoundsDoNotReplaceTheVideo() {
        takeover.onVideoStarted()
        now += 60_000
        assertEquals(null, play(10_000, peak = 10))
        repeat(5) {
            assertEquals(null, play(700))
            now += 5_000
        }
    }

    @Test
    fun musicReturnsAfterTheVideoOnlyWhenItSounds() {
        takeover.onVideoStarted()
        now += 60_000
        takeover.onVideoEnded()
        assertEquals(null, takeover.onPcm(0, 10.0))
        assertEquals(800, play(5_000))
        takeover.onVideoStarted()
        now += 60_000
        assertTrue(play(5_000) != null)
    }

    @Test
    fun anotherSongReplacesTheVideoSooner() {
        takeover.onVideoStarted()
        now += 1_500
        takeover.onAudioDescribed()
        assertEquals(400, play(5_000))
    }

    @Test
    fun theSongBeforeTheVideoDoesNotReplaceItWhenItsDescriptionIsLate() {
        takeover.onVideoStarted()
        now += 100
        takeover.onAudioDescribed()
        assertEquals(null, play(2_500))
        // A description without sound is not a choice either.
        now += 5_000
        takeover.onAudioDescribed()
        assertEquals(null, play(5_000, peak = 0))
    }

    @Test
    fun theSoundOfTheMirroredScreenWaitsForTheVideoToEnd() {
        takeover.onAudioSession(ofMirroring = true)
        takeover.onVideoStarted()
        now += 60_000
        takeover.onAudioDescribed()
        assertEquals(null, play(10_000))
        takeover.onVideoEnded()
        assertEquals(800, play(5_000))
    }

    @Test
    fun musicFromAnotherSessionStillReplacesAVideoOpenedWhileMirroring() {
        takeover.onAudioSession(ofMirroring = true)
        takeover.onVideoStarted()
        now += 60_000
        takeover.onAudioSession(ofMirroring = false)
        assertEquals(1_500, play(5_000))
    }

    @Test
    fun aNewSessionDescribedJustBeforeTheBoundaryIsNotIgnored() {
        takeover.onVideoStarted()
        now += 990
        takeover.onAudioSession(false)
        takeover.onAudioDescribed()
        assertEquals(400, play(1_000))
    }

    @Test
    fun aNewSessionStillWaitsForTheVideoStartupGuard() {
        takeover.onVideoStarted()
        now += 100
        takeover.onAudioSession(false)
        takeover.onAudioDescribed()
        assertEquals(null, play(890))
        assertEquals(400, play(500))
    }

    @Test
    fun anotherTransportDoesNotInheritThePreviousDescription() {
        takeover.onVideoStarted()
        now += 1_500
        takeover.onAudioDescribed()
        takeover.onAudioSession(false)
        assertEquals(null, play(1_000))
    }

    @Test
    fun renegotiatedMirrorSoundDoesNotInterruptVideo() {
        takeover.onVideoStarted()
        now += 100
        takeover.onAudioSession(true)
        takeover.onAudioDescribed()
        assertEquals(null, play(6_000))
    }

    @Test
    fun replacementTransportCanTakeOverWhileEarlierDecisionIsQueued() {
        takeover.onVideoStarted()
        now += 3_000
        val old = requireNotNull(takeover.onPcm(5_000, 1_500.0))
        takeover.onAudioSession(false)
        assertFalse(takeover.claim(old))
        takeover.onAudioDescribed()
        assertEquals(400, play(500))
    }

    @Test
    fun queuedAudioCannotStopANewerVideoOrConsumeItsDecision() {
        takeover.onVideoStarted()
        now += 3_000
        val old = requireNotNull(takeover.onPcm(5_000, 1_500.0))
        takeover.onVideoStarted()
        now += 3_000
        val current = requireNotNull(takeover.onPcm(5_000, 1_500.0))
        assertFalse(takeover.claim(old))
        assertTrue(takeover.claim(current))
        assertFalse(takeover.claim(current))
    }

    @Test
    fun stoppedTransportCannotPresentQueuedAudio() {
        takeover.onVideoStarted()
        now += 3_000
        val old = requireNotNull(takeover.onPcm(5_000, 1_500.0))
        takeover.onAudioStopped()
        assertFalse(takeover.claim(old))
    }

    @Test
    fun aFlushCannotCarryAudibleTimeAcrossASeek() {
        takeover.onVideoStarted()
        now += 3_000
        takeover.onAudioSession(false)
        takeover.onAudioDescribed()
        assertEquals(null, play(390))
        takeover.onAudioFlush()
        assertEquals(400, play(500))
    }

    @Test
    fun aPauseInvalidatesAnAlreadyQueuedDecision() {
        takeover.onVideoStarted()
        now += 3_000
        val old = requireNotNull(takeover.onPcm(5_000, 1_500.0))
        takeover.onAudioFlush()
        assertFalse(takeover.claim(old))
        assertEquals(null, play(500, peak = 0))
    }
}
