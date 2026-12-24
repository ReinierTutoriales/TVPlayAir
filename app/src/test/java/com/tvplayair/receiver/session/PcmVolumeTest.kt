package com.tvplayair.receiver.session

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class PcmVolumeTest {
    @Test
    fun senderGainScalesOnlyTheProducedSamples() {
        val samples = shortArrayOf(1000, -1000, Short.MAX_VALUE, 77)
        applyPcmVolume(samples, 3, 0.5f)
        assertArrayEquals(shortArrayOf(500, -500, 16_383, 77), samples)
    }

    @Test
    fun fullScaleIsUntouchedAndMuteIsSilent() {
        val samples = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE)
        applyPcmVolume(samples, 2, 1f)
        assertArrayEquals(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE), samples)
        applyPcmVolume(samples, 2, 0f)
        assertArrayEquals(shortArrayOf(0, 0), samples)
    }
}
