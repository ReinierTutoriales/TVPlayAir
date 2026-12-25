package com.tvplayair.receiver.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class PcmResamplerQualityTest {
    @Test
    fun `resampler preserves full-scale bounds without overflow`() {
        val resampler = PcmResampler()
        val src = shortArrayOf(
            Short.MIN_VALUE, Short.MAX_VALUE,
            Short.MAX_VALUE, Short.MIN_VALUE,
            Short.MIN_VALUE, Short.MAX_VALUE,
            Short.MAX_VALUE, Short.MIN_VALUE
        )
        val dst = ShortArray(16)
        val outFrames = resampler.resampleStereoI16(src, 4, 44_100, dst)
        assertEquals(4, outFrames)
        for (i in 0 until outFrames * 2) {
            assertTrue(dst[i].toInt() in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt())
        }
    }

    @Test
    fun `resampler tracks smooth ramp accurately`() {
        val resampler = PcmResampler()
        val srcFrames = 441
        val src = ShortArray(srcFrames * 2) { idx ->
            val frame = idx / 2
            (frame * 50).toShort()
        }
        val dst = ShortArray(480 * 2)
        val outFrames = resampler.resampleStereoI16(src, srcFrames, 44_100, dst)
        assertEquals(479, outFrames)
        // Output frame 240 is input frame 220.5, which leaves the filter after its delay.
        val expected = ((240 * 44_100.0 / 48_000) - PcmResampler.DELAY_FRAMES) * 50
        assertTrue(abs(dst[240 * 2] - expected) < 5)
    }

    @Test
    fun `computeDriftPpm applies vernier adjustment outside deadband`() {
        assertEquals(0, PcmResampler.computeDriftPpm(-1))
        assertEquals(150, PcmResampler.computeDriftPpm(0))
        assertEquals(150, PcmResampler.computeDriftPpm(3))
        assertEquals(0, PcmResampler.computeDriftPpm(4))
        assertEquals(0, PcmResampler.computeDriftPpm(23))
        assertEquals(-150, PcmResampler.computeDriftPpm(24))
        assertEquals(-150, PcmResampler.computeDriftPpm(100))
    }

    @Test
    fun `driftPpm adjusts 48kHz output frame count smoothly`() {
        val srcFrames = 4_800
        val src = ShortArray(srcFrames * 2) { ((it / 2) * 3).toShort() }
        val dstFast = ShortArray(5_000 * 2)
        val dstSlow = ShortArray(5_000 * 2)
        val fastOut = PcmResampler().resampleStereoI16(src, srcFrames, 48_000, dstFast, driftPpm = 500)
        val slowOut = PcmResampler().resampleStereoI16(src, srcFrames, 48_000, dstSlow, driftPpm = -500)
        assertTrue(fastOut > srcFrames - 2)
        assertTrue(slowOut < srcFrames)
        assertTrue(fastOut > slowOut)
    }
    @Test
    fun `changing drift at 48 kHz never interpolates against a retired chunk`() {
        val resampler = PcmResampler()
        val dst = ShortArray(1_000)
        var previous = 0
        for ((chunk, drift) in listOf(500, 0, 500, -150, 0).withIndex()) {
            val src = ShortArray(960) { ((chunk * 480 + it / 2) * 12).toShort() }
            val frames = resampler.resampleStereoI16(src, 480, 48_000, dst, drift)
            assertTrue(frames in 479..481)
            for (i in 0 until frames * 2 step 2) {
                val sample = dst[i].toInt()
                assertTrue("chunk=$chunk frame=${i / 2} previous=$previous sample=$sample",
                    sample - previous in 0..15)
                previous = sample
            }
        }
    }

    /** Everything that is not the tone itself is distortion of the conversion. */
    @Test
    fun `resampler keeps high tones clean`() {
        for (tone in listOf(1_000.0, 10_000.0, 16_000.0)) {
            val frames = 22_050
            val src = ShortArray(frames * 2) {
                (20_000 * sin(2 * PI * tone * (it / 2) / 44_100)).roundToInt().toShort()
            }
            val dst = ShortArray(24_100 * 2)
            val out = PcmResampler().resampleStereoI16(src, frames, 44_100, dst)
            val from = 200
            val count = out - from
            var a = 0.0
            var b = 0.0
            for (i in from until out) {
                a += dst[i * 2] * sin(2 * PI * tone * i / 48_000)
                b += dst[i * 2] * cos(2 * PI * tone * i / 48_000)
            }
            a *= 2.0 / count
            b *= 2.0 / count
            var residue = 0.0
            for (i in from until out) {
                val angle = 2 * PI * tone * i / 48_000
                val error = dst[i * 2] - a * sin(angle) - b * cos(angle)
                residue += error * error
            }
            val amplitude = sqrt(a * a + b * b)
            val ratioDb = 20 * log10(amplitude / sqrt(2 * residue / count))
            assertEquals(20_000.0, amplitude, 100.0)
            assertTrue("tone=$tone distortion=-$ratioDb dB", ratioDb > 65)
        }
    }
}
