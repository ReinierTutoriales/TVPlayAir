package com.tvplayair.receiver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

/** [backdrop] is a small blurred copy, dark enough for white text. */
internal data class UniformArtwork(val image: ImageBitmap, val backdrop: ImageBitmap)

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
    return UniformArtwork(squareBitmap.asImageBitmap(), backdrop(squareBitmap).asImageBitmap())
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

private const val BACKDROP_SIDE = 48
private const val BACKDROP_BLUR_RADIUS = 7

private fun backdrop(source: Bitmap): Bitmap {
    val small = Bitmap.createScaledBitmap(source, BACKDROP_SIDE, BACKDROP_SIDE, true)
    val pixels = IntArray(BACKDROP_SIDE * BACKDROP_SIDE)
    small.getPixels(pixels, 0, BACKDROP_SIDE, 0, 0, BACKDROP_SIDE, BACKDROP_SIDE)
    if (small !== source) small.recycle()
    return Bitmap.createBitmap(
        backdropPixels(pixels, BACKDROP_SIDE), BACKDROP_SIDE, BACKDROP_SIDE, Bitmap.Config.ARGB_8888
    )
}

/** Blurs a square picture and darkens it as a whole, so its colors keep their relation. */
internal fun backdropPixels(pixels: IntArray, side: Int): IntArray {
    val channels = Array(3) { channel ->
        DoubleArray(pixels.size) {
            // A transparent cover shows black behind it.
            val pixel = pixels[it]
            (pixel ushr (16 - channel * 8) and 0xFF) * (pixel ushr 24) / 255.0
        }
    }
    // Two passes of an average look like a real blur.
    repeat(2) {
        for (index in channels.indices) {
            channels[index] = averageRows(averageRows(channels[index], side), side)
        }
    }
    val brightest = channels.maxOf { it.max() }
    val scale = if (brightest > MAX_BACKDROP_CHANNEL) MAX_BACKDROP_CHANNEL / brightest else 1.0
    return IntArray(pixels.size) {
        fun channel(index: Int) = (channels[index][it] * scale).toInt()
        (0xFF shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
    }
}

/** Averages each row and turns the picture, so that a second call averages the columns. */
private fun averageRows(values: DoubleArray, side: Int): DoubleArray {
    val result = DoubleArray(values.size)
    for (y in 0 until side) for (x in 0 until side) {
        var sum = 0.0
        for (offset in -BACKDROP_BLUR_RADIUS..BACKDROP_BLUR_RADIUS) {
            sum += values[y * side + (x + offset).coerceIn(0, side - 1)]
        }
        result[x * side + y] = sum / (2 * BACKDROP_BLUR_RADIUS + 1)
    }
    return result
}

// Any color with this highest channel keeps at least 4.5:1 against white text.
private const val MAX_BACKDROP_CHANNEL = 118.0
