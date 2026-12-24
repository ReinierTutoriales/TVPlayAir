package com.tvplayair.receiver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.min

internal data class ArtworkKey(val size: Int, val sha256: String)

internal fun ByteArray.artworkKey(): ArtworkKey {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(this)
    val hex = "0123456789abcdef"
    return ArtworkKey(size, buildString(digest.size * 2) {
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            append(hex[value ushr 4])
            append(hex[value and 0x0f])
        }
    })
}

internal data class UniformArtwork(val image: ImageBitmap, val color: Color)

internal fun calculateInSampleSize(width: Int, height: Int, targetPixels: Int): Int {
    if (width <= 0 || height <= 0 || targetPixels <= 0) return 1
    var sampleSize = 1
    val minSide = min(width, height)
    while (minSide / (sampleSize * 2) >= targetPixels) {
        sampleSize *= 2
    }
    return sampleSize
}

internal fun calculateCenterCropRect(width: Int, height: Int): IntArray {
    if (width <= 0 || height <= 0) return intArrayOf(0, 0, 0)
    val square = min(width, height)
    val left = (width - square) / 2
    val top = (height - square) / 2
    return intArrayOf(left, top, square)
}

internal fun decodeUniformArtwork(bytes: ByteArray, targetPixels: Int): UniformArtwork? {
    if (bytes.isEmpty() || targetPixels <= 0) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val options = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetPixels)
        inJustDecodeBounds = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    val squareBitmap = normalizeSquareBitmap(decoded, targetPixels)
    return UniformArtwork(squareBitmap.asImageBitmap(), coverColor(squareBitmap))
}

private fun normalizeSquareBitmap(source: Bitmap, targetPixels: Int): Bitmap {
    val width = source.width
    val height = source.height
    val rect = calculateCenterCropRect(width, height)
    val side = rect[2]
    if (side <= 0) return source

    val cropped = if (width == height) {
        source
    } else {
        Bitmap.createBitmap(source, rect[0], rect[1], side, side).also {
            if (it !== source) source.recycle()
        }
    }
    if (side <= targetPixels) return cropped
    return Bitmap.createScaledBitmap(cropped, targetPixels, targetPixels, true).also {
        if (it !== cropped) cropped.recycle()
    }
}

private const val COLOR_SAMPLE_SIDE = 24
private const val HUE_GROUPS = 12

private fun coverColor(source: Bitmap): Color {
    val small = Bitmap.createScaledBitmap(source, COLOR_SAMPLE_SIDE, COLOR_SAMPLE_SIDE, true)
    val pixels = IntArray(COLOR_SAMPLE_SIDE * COLOR_SAMPLE_SIDE)
    small.getPixels(pixels, 0, COLOR_SAMPLE_SIDE, 0, 0, COLOR_SAMPLE_SIDE, COLOR_SAMPLE_SIDE)
    if (small !== source) small.recycle()
    return Color(dominantColor(pixels))
}

/**
 * The strongest color of a cover, dark enough for white text. An average of the whole cover would
 * turn most of them gray, so only pixels of the winning hue count.
 */
internal fun dominantColor(pixels: IntArray): Int {
    val weights = DoubleArray(HUE_GROUPS)
    val sums = Array(HUE_GROUPS) { DoubleArray(3) }
    val gray = DoubleArray(3)
    var opaque = 0
    for (pixel in pixels) {
        if (pixel ushr 24 < 128) continue
        opaque++
        val red = (pixel ushr 16) and 0xFF
        val green = (pixel ushr 8) and 0xFF
        val blue = pixel and 0xFF
        gray[0] += red.toDouble()
        gray[1] += green.toDouble()
        gray[2] += blue.toDouble()
        val high = maxOf(red, green, blue)
        val chroma = high - minOf(red, green, blue)
        if (chroma < 24) continue
        val hue = when (high) {
            red -> (green - blue).toDouble() / chroma + 6
            green -> (blue - red).toDouble() / chroma + 2
            else -> (red - green).toDouble() / chroma + 4
        } % 6
        val group = (hue * HUE_GROUPS / 6).toInt().coerceIn(0, HUE_GROUPS - 1)
        val weight = chroma / 255.0
        weights[group] += weight
        sums[group][0] += red * weight
        sums[group][1] += green * weight
        sums[group][2] += blue * weight
    }
    if (opaque == 0) return NO_COVER_COLOR
    val best = weights.indices.maxBy { weights[it] }
    // A few colored pixels do not define a black and white cover.
    val (sum, total) = if (weights[best] >= opaque * 0.02) sums[best] to weights[best] else gray to opaque.toDouble()
    val brightest = sum.max() / total
    val scale = if (brightest > MAX_BACKDROP_CHANNEL) MAX_BACKDROP_CHANNEL / brightest else 1.0
    fun channel(index: Int) = (sum[index] / total * scale).toInt()
    return (0xFF shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
}

// Any color with this highest channel keeps at least 4.5:1 against white text.
private const val MAX_BACKDROP_CHANNEL = 118.0
internal const val NO_COVER_COLOR = 0xFF2A3040.toInt()
