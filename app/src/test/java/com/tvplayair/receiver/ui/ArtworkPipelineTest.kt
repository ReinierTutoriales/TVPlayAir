package com.tvplayair.receiver.ui

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ArtworkPipelineTest {
    @Test
    fun artworkKeyMatchesIdenticalBytesAcrossDistinctArrays() {
        val first = byteArrayOf(1, 2, 3, 4, 5)
        val second = byteArrayOf(1, 2, 3, 4, 5)
        val different = byteArrayOf(1, 2, 3, 4, 6)

        assertEquals(first.artworkKey(), second.artworkKey())
        assertNotEquals(first.artworkKey(), different.artworkKey())
    }

    @Test
    fun artworkKeyDistinguishesKnownJavaArrayHashCollision() {
        // Arrays [0, 31] and [1, 0] have the same Java-style 31-based hash.
        val first = byteArrayOf(0, 31)
        val second = byteArrayOf(1, 0)
        assertEquals(first.contentHashCode(), second.contentHashCode())
        assertNotEquals(first.artworkKey(), second.artworkKey())
    }

    @Test
    fun centerCropRectNormalizesLandscapePortraitAndSquareUniformly() {
        assertArrayEquals(intArrayOf(420, 0, 1080), calculateCenterCropRect(1920, 1080))
        assertArrayEquals(intArrayOf(0, 420, 1080), calculateCenterCropRect(1080, 1920))
        assertArrayEquals(intArrayOf(0, 0, 600), calculateCenterCropRect(600, 600))
        assertArrayEquals(intArrayOf(0, 0, 0), calculateCenterCropRect(0, 500))
    }

    @Test
    fun inSampleSizeUsesPowerOfTwoAboveTargetPixels() {
        assertEquals(1, calculateInSampleSize(512, 512, 512))
        assertEquals(2, calculateInSampleSize(1920, 1080, 512))
        assertEquals(4, calculateInSampleSize(2400, 2400, 512))
        assertEquals(1, calculateInSampleSize(300, 300, 512))
    }

    @Test
    fun panoramicArtworkBoundsTotalDecodedPixels() {
        val target = 1_080
        val maxPixels = MAX_ARTWORK_DECODED_PIXELS_FACTOR * target.toLong() * target.toLong()
        for ((width, height) in listOf(
            2_048 to 2_048,
            8_192 to 2_048,
            16_384 to 1_080,
            1_080 to 16_384,
            16_384 to 4_096
        )) {
            val sample = calculateInSampleSize(width, height, target)
            assertTrue("sample=$sample must be power of two", sample > 0 && (sample and (sample - 1)) == 0)
            val decodedPixels = (width / sample).toLong() * (height / sample).toLong()
            assertTrue(
                "${width}x$height with sample=$sample decoded $decodedPixels px > $maxPixels px",
                decodedPixels <= maxPixels
            )
        }
        assertEquals(2, calculateInSampleSize(8_192, 2_048, target))
        assertEquals(2, calculateInSampleSize(16_384, 1_080, target))
    }

    @Test
    fun backdropKeepsTheColorsOfTheCoverAndTheTextReadable() {
        val side = 48
        // Red on the left and blue on the right.
        val cover = IntArray(side * side) { if (it % side < side / 2) 0xFFFF2020.toInt() else 0xFF2020FF.toInt() }
        val shown = backdropPixels(cover, side)
        val left = shown[side * 10 + 2]
        val right = shown[side * 10 + side - 3]
        assertTrue((left ushr 16 and 0xFF) > (left and 0xFF) * 3)
        assertTrue((right and 0xFF) > (right ushr 16 and 0xFF) * 3)
        // The border between them is soft.
        val middle = shown[side * 10 + side / 2]
        assertTrue((middle ushr 16 and 0xFF) in 40..90 && (middle and 0xFF) in 40..90)

        for (pixel in intArrayOf(0xFFFFFF, 0xFFFF00, 0x00FF00, 0x00FFFF, 0xFF0000, 0x808080, 0)) {
            val color = backdropPixels(IntArray(side * side) { pixel or (0xFF shl 24) }, side)[side]
            fun linear(shift: Int): Double {
                val value = (color ushr shift and 0xFF) / 255.0
                return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
            }
            val luminance = 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
            assertTrue(1.05 / (luminance + 0.05) >= 4.5)
        }
        assertEquals(0xFF000000.toInt(), backdropPixels(IntArray(side * side), side)[0])
    }

    @Test
    fun accentKeepsTheStrongestColorAndIsLight() {
        val gray = 0xFF404040.toInt()
        val orange = accentColor(IntArray(100) { if (it < 40) 0xFFB04010.toInt() else gray })
        assertEquals(255, orange ushr 16 and 0xFF)
        assertTrue((orange ushr 8 and 0xFF) in 159..200)
        assertTrue((orange and 0xFF) in 150..165)
        assertEquals(0xFF, orange ushr 24)
    }

    @Test
    fun accentOfACoverWithoutColorIsGray() {
        val light = 0xFFE3E3E3.toInt()
        assertEquals(light, accentColor(IntArray(100) { 0xFF101010.toInt() }))
        // One red point in a gray cover does not count.
        assertEquals(light, accentColor(IntArray(1_000) { if (it == 0) 0xFFFF0000.toInt() else 0xFF808080.toInt() }))
    }
}
