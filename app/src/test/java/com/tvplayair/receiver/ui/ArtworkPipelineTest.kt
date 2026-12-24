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
    fun coverColorFollowsTheMainHueAndKeepsWhiteTextReadable() {
        // A red cover with a wide white border and a little blue must stay red.
        val cover = IntArray(60) { 0xFFFFFFFF.toInt() } + IntArray(36) { 0xFFE01020.toInt() } +
            IntArray(4) { 0xFF1020E0.toInt() }
        val color = dominantColor(cover)
        val red = color ushr 16 and 0xFF
        assertTrue(red > 100 && (color and 0xFF) < 40 && (color ushr 8 and 0xFF) < 40)

        assertEquals(NO_COVER_COLOR, dominantColor(IntArray(10)))
        for (pixel in intArrayOf(0xFFFFFF, 0xFFFF00, 0x00FF00, 0x00FFFF, 0xFF0000, 0x808080, 0)) {
            val shown = dominantColor(IntArray(10) { pixel or (0xFF shl 24) })
            fun linear(shift: Int): Double {
                val value = (shown ushr shift and 0xFF) / 255.0
                return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
            }
            val luminance = 0.2126 * linear(16) + 0.7152 * linear(8) + 0.0722 * linear(0)
            assertTrue(1.05 / (luminance + 0.05) >= 4.5)
        }
    }
}
