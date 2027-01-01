package com.tvplayair.receiver.video

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorFrameClockTest {
    private val ms = 1_000_000L
    private val phoneStartUs = 4_000_000_000_000_000L // The phone counts from 1900.

    /** Shows [seconds] of 60 fps pictures and returns how much each step differs from the one of the phone. */
    private fun shownSteps(clock: MirrorFrameClock, seconds: Int, lateNs: (Int) -> Long): List<Long> {
        var previousArrival = 0L
        var previousShown = 0L
        return (0 until seconds * 60).map { index ->
            val takenUs = index * 16_667L
            // TCP keeps the order, so a late picture also holds back the next ones.
            val arrival = maxOf(previousArrival, 10_000 * ms + takenUs * 1_000 + lateNs(index))
            previousArrival = arrival
            val shown = maxOf(arrival, clock.showAtNs(phoneStartUs + takenUs, arrival) ?: 0L)
            (shown - previousShown - 16_667_000L).also { previousShown = shown }
        }
    }

    @Test
    fun picturesThatArriveInGroupsAppearAtTheRhythmOfThePhone() {
        val random = Random(1)
        val late = List(20 * 60) { if (it % 25 == 24) random.nextLong(40, 90) * ms else random.nextLong(0, 12) * ms }
        val steps = shownSteps(MirrorFrameClock { Long.MIN_VALUE }, 20) { late[it] }
        // The first seconds measure the network.
        val worst = steps.drop(5 * 60).maxOf { abs(it) }
        assertTrue("$worst", worst <= 2 * ms)
    }

    @Test
    fun aLongInterruptionDoesNotDelayTheRest() {
        val clock = MirrorFrameClock { Long.MIN_VALUE }
        shownSteps(clock, 4) { if (it in 60..180) 2_000 * ms - (it - 60) * 16_667_000L else 0L }
        val takenUs = 5_000_000L
        val arrival = 10_000 * ms + takenUs * 1_000
        assertTrue(checkNotNull(clock.showAtNs(phoneStartUs + takenUs, arrival)) - arrival < 100 * ms)
    }

    @Test
    fun thePictureMovesSlowlyToItsSound() {
        val offset = 10_000 * ms - phoneStartUs * 1_000 + 200 * ms
        var sound = Long.MIN_VALUE
        val clock = MirrorFrameClock { sound }
        shownSteps(clock, 1) { 0L }
        sound = offset
        var previous = 0L
        for (index in 60 until 300) {
            val arrival = 10_000 * ms + index * 16_667_000L
            val shown = checkNotNull(clock.showAtNs(phoneStartUs + index * 16_667L, arrival))
            if (previous != 0L) assertTrue(shown - previous in 15 * ms..19 * ms)
            previous = shown
            if (index == 299) assertEquals(200.0, (shown - arrival) / 1e6, 9.0)
        }
    }

    @Test
    fun aSoundFromAnotherClockIsIgnored() {
        for (wrong in listOf(0L, Long.MIN_VALUE + 1, Long.MAX_VALUE)) {
            val clock = MirrorFrameClock { wrong }
            clock.showAtNs(phoneStartUs, 10_000 * ms)
            val arrival = 10_016 * ms
            val wait = checkNotNull(clock.showAtNs(phoneStartUs + 16_000, arrival)) - arrival
            assertTrue("$wait", wait in 0..60 * ms)
        }
    }

    @Test
    fun aWrongTimeShowsThePictureAtOnce() {
        val clock = MirrorFrameClock { 0L }
        for (pts in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) assertNull(clock.showAtNs(pts, 10_000 * ms))
        assertNull(clock.showAtNs(phoneStartUs, 0L))
    }

    @Test
    fun theDecoderGetsPicturesEarlierWhenItIsSlow() {
        val clock = MirrorFrameClock { Long.MIN_VALUE }
        val before = clock.leadNs
        clock.onDecoded(50 * ms, 1L)
        clock.onDecoded(90 * ms, 1L)
        clock.onDecoded(900 * ms, 2L)
        assertEquals(before + 50 * ms, clock.leadNs)
    }

    @Test
    fun losingSoundDoesNotLeaveThePictureWaitingForSeconds() {
        val offset = 10_000 * ms - phoneStartUs * 1_000 + 780 * ms
        var sound = offset
        val clock = MirrorFrameClock { sound }
        clock.showAtNs(phoneStartUs, 10_000 * ms)
        sound = Long.MIN_VALUE
        var previous = 0L
        for (index in 1..120) {
            val arrival = 10_000 * ms + index * 16_667_000L
            val shown = checkNotNull(clock.showAtNs(phoneStartUs + index * 16_667L, arrival))
            assertTrue(shown > previous)
            if (index <= 12) assertTrue(shown - arrival >= 750 * ms)
            if (index == 120) assertTrue(shown - arrival <= MirrorFrameClock.MAX_DELAY_NS)
            previous = shown
        }
    }

    @Test
    fun aSlowTvLeavesOutLatePicturesInsteadOfFallingBehind() {
        fun skips(lateMs: Long, sinceLastMs: Long, followed: Boolean = true) =
            skipsLatePicture(10_000 * ms, (10_000 - lateMs) * ms, 9_000 * ms, (10_000 - sinceLastMs) * ms, followed)
        assertFalse(skips(lateMs = -20, sinceLastMs = 16))
        assertFalse(skips(lateMs = 20, sinceLastMs = 16))
        assertTrue(skips(lateMs = 40, sinceLastMs = 16))
        // The newest picture may be all that a still phone sends, and a TV that never catches up has to move.
        assertFalse(skips(lateMs = 400, sinceLastMs = 16, followed = false))
        assertFalse(skips(lateMs = 400, sinceLastMs = 70))
    }

    @Test
    fun withoutAClockOnlyAnOldPictureIsLeftOut() {
        assertFalse(skipsLatePicture(10_000 * ms, null, 9_800 * ms, 9_990 * ms, followed = true))
        assertTrue(skipsLatePicture(10_000 * ms, null, 9_700 * ms, 9_990 * ms, followed = true))
    }

    @Test
    fun lateOutputAddsBoundedLeadAndEarlyOutputReleasesIt() {
        val clock = MirrorFrameClock { Long.MIN_VALUE }
        val baseline = clock.leadNs
        repeat(100) { clock.onOutputTiming(50 * ms, 70 * ms) }
        assertEquals(baseline + 32 * ms, clock.leadNs)
        repeat(60) { clock.onOutputTiming(100 * ms, 70 * ms) }
        assertEquals(baseline + 28 * ms, clock.leadNs)
        repeat(600) { clock.onOutputTiming(100 * ms, 70 * ms) }
        assertEquals(baseline, clock.leadNs)
    }
}
