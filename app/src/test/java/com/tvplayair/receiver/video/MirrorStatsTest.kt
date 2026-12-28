package com.tvplayair.receiver.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
