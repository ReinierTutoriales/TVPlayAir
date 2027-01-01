package com.tvplayair.receiver.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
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

/** [backdrop] is a small blurred copy, dark enough for white text. [accent] is light enough for dark icons. */
internal data class UniformArtwork(val image: ImageBitmap, val backdrop: ImageBitmap, val accent: Color)

internal const val MAX_ARTWORK_DECODED_PIXELS_FACTOR = 4L

internal fun calculateInSampleSize(width: Int, height: Int, targetPixels: Int): Int {
    if (width <= 0 || height <= 0 || targetPixels <= 0) return 1
    var sampleSize = 1
    val minSide = min(width, height)
    while (minSide / (sampleSize * 2) >= targetPixels) {
        sampleSize *= 2
    }
    val maxDecodedPixels = MAX_ARTWORK_DECODED_PIXELS_FACTOR * targetPixels.toLong() * targetPixels.toLong()
    while ((width / sampleSize).toLong() * (height / sampleSize).toLong() > maxDecodedPixels &&
        sampleSize < (1 shl 30)
    ) {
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

private fun decodeSquareRegion(bytes: ByteArray, width: Int, height: Int, targetPixels: Int): Bitmap? {
    if (width == height) return null
    val crop = calculateCenterCropRect(width, height)
    val side = crop[2]
    if (side <= 0) return null
    val region = Rect(crop[0], crop[1], crop[0] + side, crop[1] + side)
    val options = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(side, side, targetPixels)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoder = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        }
    }.getOrNull() ?: return null
    return try {
        runCatching { decoder.decodeRegion(region, options) }.getOrNull()
    } finally {
        decoder.recycle()
    }
}

internal fun decodeArtworkSquare(bytes: ByteArray, targetPixels: Int): Bitmap? {
    if (bytes.isEmpty() || targetPixels <= 0) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    val decoded = decodeSquareRegion(bytes, bounds.outWidth, bounds.outHeight, targetPixels) ?: run {
        val options = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, targetPixels)
            inJustDecodeBounds = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    } ?: return null
    return normalizeSquareBitmap(decoded, targetPixels)
}

internal fun decodeUniformArtwork(bytes: ByteArray, targetPixels: Int): UniformArtwork? {
    val squareBitmap = decodeArtworkSquare(bytes, targetPixels) ?: return null
    val pixels = smallPixels(squareBitmap)
    val backdrop = Bitmap.createBitmap(
        backdropPixels(pixels, BACKDROP_SIDE), BACKDROP_SIDE, BACKDROP_SIDE, Bitmap.Config.ARGB_8888
    )
    return UniformArtwork(squareBitmap.asImageBitmap(), backdrop.asImageBitmap(), Color(accentColor(pixels)))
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

private fun smallPixels(source: Bitmap): IntArray {
    val small = Bitmap.createScaledBitmap(source, BACKDROP_SIDE, BACKDROP_SIDE, true)
    val pixels = IntArray(BACKDROP_SIDE * BACKDROP_SIDE)
    small.getPixels(pixels, 0, BACKDROP_SIDE, 0, 0, BACKDROP_SIDE, BACKDROP_SIDE)
    if (small !== source) small.recycle()
    return pixels
}

private const val HUES = 24

/** The strongest color of a cover as a light tone. A cover without color gives a light gray. */
internal fun accentColor(pixels: IntArray): Int {
    val weights = DoubleArray(HUES)
    val channels = Array(HUES) { DoubleArray(3) }
    for (pixel in pixels) {
        val red = pixel ushr 16 and 255
        val green = pixel ushr 8 and 255
        val blue = pixel and 255
        val high = maxOf(red, green, blue)
        val spread = high - minOf(red, green, blue)
        if (spread < 24 || pixel ushr 24 < 128) continue
        val sector = when (high) {
            red -> ((green - blue).toDouble() / spread + 6) % 6
            green -> (blue - red).toDouble() / spread + 2
            else -> (red - green).toDouble() / spread + 4
        }
        val hue = (sector / 6 * HUES).toInt() % HUES
        val weight = spread.toDouble() * spread
        weights[hue] += weight
        channels[hue][0] += red * weight
        channels[hue][1] += green * weight
        channels[hue][2] += blue * weight
    }
    val total = weights.sum()
    if (total < pixels.size * MIN_ACCENT_WEIGHT) return 0xFFE3E3E3.toInt()
    val best = weights.indices.maxBy { weights[it] }
    val color = channels[best].map { it / weights[best] }
    // Mix with white until dark icons are readable on it.
    val low = color.min()
    val high = color.max()
    return color.fold(0xFF) { packed, value ->
        val pure = (value - low) / (high - low)
        packed shl 8 or (255 * (ACCENT_FLOOR + (1 - ACCENT_FLOOR) * pure)).toInt()
    }
}

// A few strong points must not color a gray cover.
private const val MIN_ACCENT_WEIGHT = 80.0
private const val ACCENT_FLOOR = 0.62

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
    val scratch = DoubleArray(pixels.size)
    repeat(2) {
        for (channel in channels) {
            averageRows(channel, scratch, side)
            averageRows(scratch, channel, side)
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
private fun averageRows(values: DoubleArray, result: DoubleArray, side: Int) {
    val radius = BACKDROP_BLUR_RADIUS
    val count = 2 * radius + 1
    for (y in 0 until side) {
        val row = y * side
        var sum = 0.0
        for (offset in -radius..radius) sum += values[row + offset.coerceIn(0, side - 1)]
        result[y] = sum / count
        for (x in 1 until side) {
            sum -= values[row + (x - radius - 1).coerceAtLeast(0)]
            sum += values[row + (x + radius).coerceAtMost(side - 1)]
            result[x * side + y] = sum / count
        }
    }
}

// Any color with this highest channel keeps at least 4.5:1 against white text.
private const val MAX_BACKDROP_CHANNEL = 118.0
