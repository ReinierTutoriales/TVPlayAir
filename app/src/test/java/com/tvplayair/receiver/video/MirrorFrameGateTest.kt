package com.tvplayair.receiver.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorFrameGateTest {

    @Test
    fun outputProgressDoesNotConfirmStartupOrRecovery() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.awaitFirstFrame()
        repeat(8) { watchdog.onFrameQueued() }
        now += 2_000
        watchdog.onOutputReleased()
        assertTrue(watchdog.renderStalled())

        watchdog.onFrameRendered()
        repeat(16) { watchdog.onFrameQueued() }
        now += 2_000
        watchdog.onOutputReleased()
        assertFalse(watchdog.renderStalled())
        now += 2_000
        assertTrue(watchdog.renderStalled())

        watchdog.beginRecovery()
        now += 5_000
        watchdog.onOutputReleased()
        assertTrue(watchdog.recoveryExpired())
    }

    @Test
    fun lostReportsDoNotRestartADecoderThatStillDelivers() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.awaitFirstFrame()
        watchdog.onFrameRendered()
        repeat(300) {
            watchdog.onFrameQueued()
            watchdog.onOutputReleased()
            now += 100
            assertFalse(watchdog.renderStalled())
        }
        repeat(20) { watchdog.onFrameQueued() }
        now += 2_000
        assertTrue(watchdog.renderStalled())
    }

    @Test
    fun aLongReplayDoesNotUseUpTheTimeOfTheRecovery() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.onReplayed()
        now = 9_000
        assertFalse(watchdog.recoveryExpired())
        watchdog.beginRecovery()
        repeat(10) {
            now += 1_000
            watchdog.onReplayed()
            assertFalse(watchdog.recoveryExpired())
        }
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
    }

    @Test
    fun timedOutDecoderCanResumeOnALaterKeyFrameWithABoundedRetry() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.beginRecovery()
        now = 5_000
        assertTrue(watchdog.recoveryExpired())
        watchdog.parkUntilKeyFrame()
        assertTrue(watchdog.waitingForKeyFrame)
        assertFalse(watchdog.recoveryExpired())
        assertFalse(watchdog.resumeAtKeyFrame())

        now = 41_000
        assertFalse(watchdog.recoveryExpired())
        assertTrue(watchdog.resumeAtKeyFrame())
        assertFalse(watchdog.waitingForKeyFrame)
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
        watchdog.onFrameRendered()
        assertFalse(watchdog.recoveryExpired())
    }

    @Test
    fun duplicateCodecConfigDoesNotReplaceTheCachedBytes() {
        val gate = MirrorFrameGate()
        val config = byteArrayOf(1, 2, 3)
        assertTrue(gate.onCodecConfig(config))
        assertFalse(gate.onCodecConfig(config.copyOf()))
        assertFalse(gate.onCodecConfig(byteArrayOf()))
        config[0] = 9
        assertArrayEquals(byteArrayOf(1, 2, 3), gate.getCachedCodecConfig())
        assertTrue(gate.onCodecConfig(config))
    }

    @Test
    fun recoveryDeadlineDoesNotSlideAndClearsWhenRenderingReturns() {
        var nowMs = 100L
        val watchdog = MirrorOutputWatchdog { nowMs }
        nowMs += 30_000
        assertFalse(watchdog.recoveryExpired())

        watchdog.beginRecovery()
        nowMs += 4_999
        watchdog.beginRecovery()
        assertFalse(watchdog.recoveryExpired())
        nowMs++
        assertTrue(watchdog.recoveryExpired())

        watchdog.onFrameRendered()
        assertFalse(watchdog.recoveryExpired())
    }

    @Test
    fun queuedFramesWithoutRenderConfirmationTriggerStartupRecovery() {
        var nowMs = 0L
        val watchdog = MirrorOutputWatchdog { nowMs }
        watchdog.awaitFirstFrame()
        repeat(8) { watchdog.onFrameQueued() }
        nowMs = 1_999
        assertFalse(watchdog.renderStalled())
        nowMs++
        assertTrue(watchdog.renderStalled())
        watchdog.beginRecovery()
        repeat(16) { watchdog.onFrameQueued() }
        nowMs += 4_999
        assertFalse(watchdog.recoveryExpired())
        nowMs++
        assertTrue(watchdog.recoveryExpired())
    }

    @Test
    fun startupWithoutAnyPacketsExpiresAndRenderedStreamCanStayIdle() {
        var nowMs = 0L
        val watchdog = MirrorOutputWatchdog { nowMs }
        watchdog.awaitFirstFrame()
        nowMs += 5_000
        assertTrue(watchdog.recoveryExpired())

        watchdog.onFrameRendered()
        repeat(15) { watchdog.onFrameQueued() }
        nowMs += 30_000
        assertFalse(watchdog.renderStalled())
        assertFalse(watchdog.recoveryExpired())

        repeat(16) { watchdog.onFrameQueued() }
        watchdog.onFrameRendered()
        repeat(16) { watchdog.onFrameQueued() }
        nowMs += 2_000
        assertTrue(watchdog.renderStalled())
    }

    @Test
    fun dropsNonIdrFramesUntilKeyframeArrives() {
        val gate = MirrorFrameGate()

        assertFalse(gate.shouldSubmitFrame(0))
        assertFalse(gate.shouldSubmitFrame(0))

        assertTrue(gate.shouldSubmitFrame(MirrorFrameGate.FLAG_KEY_FRAME))
        gate.onFrameSubmitted(MirrorFrameGate.FLAG_KEY_FRAME)
        assertTrue(gate.shouldSubmitFrame(0))
        gate.onFrameSubmitted(0)
    }

    @Test
    fun aKeyframeRejectedByMediaCodecDoesNotOpenTheGate() {
        val gate = MirrorFrameGate()
        assertTrue(gate.shouldSubmitFrame(MirrorFrameGate.FLAG_KEY_FRAME))
        assertFalse(gate.shouldSubmitFrame(0))
        gate.onFrameSubmitted(MirrorFrameGate.FLAG_KEY_FRAME)
        assertTrue(gate.shouldSubmitFrame(0))
    }

    @Test
    fun resetGateRetainsCachedCodecConfigAndRearmsIdrGate() {
        val gate = MirrorFrameGate()
        val spsPpsVps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x42, 0x01)
        gate.onCodecConfig(spsPpsVps)
        assertTrue(gate.shouldSubmitFrame(MirrorFrameGate.FLAG_CODEC_CONFIG))
        assertTrue(gate.shouldSubmitFrame(MirrorFrameGate.FLAG_KEY_FRAME))
        gate.onFrameSubmitted(MirrorFrameGate.FLAG_KEY_FRAME)

        // Returning from ExoPlayer: reset gate but preserve SPS/PPS/VPS cache.
        gate.resetGate()
        assertArrayEquals(spsPpsVps, gate.getCachedCodecConfig())
        assertFalse(gate.shouldSubmitFrame(0))
        assertTrue(gate.shouldSubmitFrame(MirrorFrameGate.FLAG_KEY_FRAME))
    }

    @Test
    fun clearAllRemovesCachedCodecConfigAndRearmsGate() {
        val gate = MirrorFrameGate()
        gate.onCodecConfig(byteArrayOf(1, 2, 3, 4))
        gate.onFrameSubmitted(MirrorFrameGate.FLAG_KEY_FRAME)

        gate.clearAll()
        assertNull(gate.getCachedCodecConfig())
    }

    @Test
    fun discardedOutputDoesNotConfirmTheFirstPictureOrRecovery() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.awaitFirstFrame()
        repeat(20) {
            watchdog.onFrameQueued()
            watchdog.onOutputReleased(show = false)
            now += 100
        }
        assertTrue(watchdog.renderStalled())
        watchdog.beginRecovery()
        watchdog.onOutputReleased(show = false)
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
        watchdog.onFrameRendered()
        assertFalse(watchdog.recoveryExpired())
    }

    @Test
    fun returningToTheScreenRequiresFreshRenderConfirmation() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.onFrameRendered()
        repeat(16) { watchdog.onFrameQueued() }
        now += 10_000
        watchdog.awaitFirstFrame()
        assertFalse(watchdog.renderStalled())
        repeat(8) { watchdog.onFrameQueued() }
        now += 2_000
        watchdog.onOutputReleased()
        assertTrue(watchdog.renderStalled())
    }

    @Test
    fun returningScreenGetsItsOwnDeadlineAfterRecoveryWhileHidden() {
        var now = 100L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.beginRecovery()
        now += 6_000
        watchdog.awaitFirstFrame()
        assertFalse(watchdog.recoveryExpired())
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
    }

    @Test
    fun delayedReportFromOldScreenCannotConfirmTheNewScreen() {
        var now = 100L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.hideScreen()
        assertFalse(watchdog.onFrameRendered(100))
        watchdog.awaitFirstFrame(200)
        assertFalse(watchdog.onFrameRendered(199))
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
        assertTrue(watchdog.onFrameRendered(200))
        assertFalse(watchdog.recoveryExpired())
    }

    @Test
    fun affectedFireStickReleasesTheDecoderInsteadOfSwitchingSurfaces() {
        assertFalse(canKeepMirrorDecoder("AFTKM"))
        assertTrue(canKeepMirrorDecoder("onn 4K"))
    }

    @Test
    fun replayRebuildsReferencesWithoutShowingThePastAgain() {
        val replay = MirrorReplay()
        val followed = MirrorFrameGate.FLAG_FOLLOWED
        for (arrival in 1L..600L) assertFalse(replay.decodeOnly(arrival, followed))
        repeat(2) {
            assertTrue(replay.decodeOnly(1, followed or MirrorFrameGate.FLAG_KEY_FRAME))
            for (arrival in 2L..599L) assertTrue(replay.decodeOnly(arrival, followed))
        }
        assertFalse(replay.decodeOnly(600, 0))
        assertFalse(replay.decodeOnly(601, followed))
    }

    @Test
    fun neverSuppressAStillScreenOrGuessWhenArrivalIsMissing() {
        val replay = MirrorReplay()
        assertFalse(replay.decodeOnly(500, 0))
        assertFalse(replay.decodeOnly(0, MirrorFrameGate.FLAG_FOLLOWED))
        assertFalse(replay.decodeOnly(100, 0))
        assertFalse(replay.decodeOnly(500, MirrorFrameGate.FLAG_FOLLOWED))
    }

    @Test
    fun newDecoderRebuildsHistoryFromBeforeResumeWithoutDisplayingIt() {
        val replay = MirrorReplay(2_000L)
        val followed = MirrorFrameGate.FLAG_FOLLOWED
        assertTrue(replay.decodeOnly(1, followed or MirrorFrameGate.FLAG_KEY_FRAME))
        for (arrival in 2L..1_999L) assertTrue(replay.decodeOnly(arrival, followed))
        assertFalse(replay.decodeOnly(1_999L, 0))
        assertFalse(replay.decodeOnly(2_001L, followed))
    }

    @Test
    fun rebuildingReferencesExtendsStartupOnlyWhileProgressContinues() {
        var now = 0L
        val watchdog = MirrorOutputWatchdog { now }
        watchdog.awaitFirstFrame()
        repeat(8) {
            now += 1_000
            watchdog.onReplayed()
            assertFalse(watchdog.recoveryExpired())
        }
        now += 5_000
        assertTrue(watchdog.recoveryExpired())
    }
}
