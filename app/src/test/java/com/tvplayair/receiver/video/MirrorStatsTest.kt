package com.tvplayair.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorStatsTest {
    @Test
    fun aReportSaysHowThePicturesMoved() {
        val stats = MirrorStats { 40_000_000L }
        var report: MirrorReport? = null
        for (index in 0..150) {
            stats.onReceived(25_000)
            // The phone takes 30 pictures per second. One of them stays 100 ms longer.
            val shownNs = 1_000_000_000L + index * 33_333_334L + if (index >= 40) 100_000_000L else 0L
            report = stats.onShown(1_000_000L + index * 33_333L, shownNs)
            if (report != null) break
        }
        val found = checkNotNull(report)
        assertEquals(30, found.fps)
        assertEquals(6.0, found.megabits, 0.3)
        assertEquals(100, found.pauseMs)
        assertEquals(0, found.jitterMs)
        assertEquals(60, found.behindSoundMs)
        assertNull(stats.onShown(9_000_000L, 9_000_000_000L))
    }

    @Test
    fun delayedReportShowsActualDurationAndRate() {
        val stats = MirrorStats { Long.MIN_VALUE }
        stats.onShown(1_000_000, 1_000_000_000)
        val report = requireNotNull(stats.onShown(9_000_000, 9_000_000_000))
        val summary = report.summary(MirrorVideoConfig(), "codec")
        assertTrue(summary, summary.contains("8.0 s"))
        assertTrue(summary, summary.contains("${report.fps} fps"))
    }

    @Test
    fun picturesThatAndroidDoesNotReportStillCountAsSent() {
        val stats = MirrorStats { 40_000_000L }
        for (index in 0..300) stats.onSent(1_000_000L + index * 16_667L, 1_090_000_000L + index * 16_667_000L)
        stats.onShown(1_000_000, 1_300_000_000)
        val report = requireNotNull(stats.onShown(6_000_000, 6_300_000_000))
        assertEquals(2, report.shown)
        assertEquals(260, report.behindSoundMs)
        assertEquals(301, report.sent)
        assertEquals(0, report.sentJitterMs)
        assertEquals(50, report.sentBehindSoundMs)
    }

    @Test
    fun picturesSentInGroupsShowAsJitter() {
        val stats = MirrorStats { Long.MIN_VALUE }
        // Three pictures at once every 100 ms, although the phone took them 33 ms apart.
        for (index in 0..149) stats.onSent(1_000_000L + index * 33_333L, 2_000_000_000L + index / 3 * 100_000_000L)
        stats.onShown(1_000_000, 2_000_000_000)
        assertEquals(66, requireNotNull(stats.onShown(6_000_000, 7_000_000_000)).sentJitterMs)
    }

    @Test
    fun oneWrongReadingOfTheSoundClockDoesNotChangeTheReport() {
        var reads = 0
        val stats = MirrorStats { if (++reads >= 35) -80_000_000L else 40_000_000L }
        var report: MirrorReport? = null
        for (index in 0..200) {
            report = stats.onShown(1_000_000L + index * 33_333L, 1_050_000_000L + index * 33_333_000L) ?: continue
            break
        }
        assertTrue(reads >= 35)
        assertEquals(10, checkNotNull(report).behindSoundMs)
    }

    @Test
    fun hiddenTimeAndEarlierPicturesStayOutOfTheNextReport() {
        val stats = MirrorStats { Long.MIN_VALUE }
        stats.onReceived(100)
        stats.onShown(1_000_000, 1_000_000_000)
        stats.reset()
        stats.onReceived(100)
        assertNull(stats.onShown(2_000_000, 10_000_000_000))
        stats.onReceived(100)
        val report = requireNotNull(stats.onShown(7_000_000, 15_000_000_000))
        assertEquals(2, report.received)
        assertEquals(2, report.shown)
        assertEquals(0, report.pauseMs)
    }

    @Test
    fun missingDisplayCallbacksDoNotAccumulateOldTimingSamples() {
        val stats = MirrorStats { 0L }
        var total = 0
        repeat(10_000) {
            stats.onReceived(100)
            stats.onSent(it * 20_000L, it * 20_000_000L + 500_000_000L)?.let { window ->
                assertEquals(0, window.shown)
                assertEquals(window.received, window.sent)
                assertTrue(window.sent in 1..301)
                total += window.sent
            }
        }
        stats.onShown(201_000_000L, 201_000_000_000L)
        val report = requireNotNull(stats.onShown(206_000_000L, 206_000_000_000L))
        assertEquals(10_000, total + report.sent)
        assertEquals(2, report.shown)
    }
}
