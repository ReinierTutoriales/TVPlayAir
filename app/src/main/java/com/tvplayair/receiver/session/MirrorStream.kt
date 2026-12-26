package com.tvplayair.receiver.session

/** One picture as the sender encoded it: H.264 or HEVC units, each after its length. */
internal class MirrorFrame(
    val data: ByteArray,
    val ptsUs: Long,
    val generation: Int,
    val hevc: Boolean,
    val keyFrame: Boolean,
    val receivedMs: Long
)

/**
 * Holds the pictures between the network and the decoder.
 *
 * iOS sends one key frame when mirroring starts or its size changes, and only differences after it. A single lost
 * picture would damage the image until the next key frame, which can take minutes. For that reason nothing is dropped,
 * and the pictures since the last key frame are kept so that a new decoder can start again from it.
 */
internal class MirrorStream(
    private val maxBytes: Int = 24 * 1024 * 1024,
    private val nowMs: () -> Long
) {
    class Next(val frame: MirrorFrame, val outdated: Boolean)

    private val lock = Object()
    private val frames = ArrayList<MirrorFrame>()
    private var firstPosition = 0L // Position of frames[0].
    private var position = 0L // The next picture for the decoder.
    private var bytes = 0

    /**
     * Adds a picture. While the decoder is too far behind this waits, which slows the sender down.
     * Returns false when [isOpen] became false or the decoder took nothing for [timeoutMs].
     */
    fun offer(frame: MirrorFrame, timeoutMs: Long = CONSUMER_TIMEOUT_MS, isOpen: () -> Boolean): Boolean =
        synchronized(lock) {
            if (frame.keyFrame) clear()
            var stuckAt = position
            var stuckSinceMs = nowMs()
            while (bytes > 0 && bytes + frame.data.size > maxBytes) {
                if (firstPosition < position) {
                    // These can no longer be repeated, but the decoder already has them.
                    bytes -= frames.subList(0, (position - firstPosition).toInt()).sumOf { it.data.size }
                    frames.subList(0, (position - firstPosition).toInt()).clear()
                    firstPosition = position
                    continue
                }
                if (position != stuckAt) {
                    stuckAt = position
                    stuckSinceMs = nowMs()
                } else if (nowMs() - stuckSinceMs >= timeoutMs) return false
                lock.wait(20L)
                if (!isOpen()) return false
            }
            frames += frame
            bytes += frame.data.size
            lock.notifyAll()
            true
        }

    /** The next picture without removing it, or null after [waitMs]. An empty stream waits [emptyWaitMs]. */
    fun peek(waitMs: Long, emptyWaitMs: Long = waitMs): Next? = synchronized(lock) {
        if (!hasNext()) lock.wait(if (frames.isEmpty()) emptyWaitMs else waitMs)
        if (!hasNext()) return null
        val index = (position - firstPosition).toInt()
        val frame = frames[index]
        // The decoder needs an old picture, but the person does not. The newest one is always shown.
        Next(frame, index < frames.lastIndex && nowMs() - frame.receivedMs > OUTDATED_MS)
    }

    /** [frame] reached the decoder. */
    fun advance(frame: MirrorFrame) = synchronized(lock) {
        // The stream may have started again while the picture was on its way.
        if (hasNext() && frames[(position - firstPosition).toInt()] === frame) {
            position++
            lock.notifyAll()
        }
    }

    /** Returns false when the last key frame is no longer available. */
    fun restart(): Boolean = synchronized(lock) {
        if (frames.firstOrNull()?.keyFrame != true) return false
        position = firstPosition
        lock.notifyAll()
        true
    }

    fun clear() = synchronized(lock) {
        frames.clear()
        bytes = 0
        firstPosition = position
        lock.notifyAll()
    }

    /** Frees the pictures of a connection that ended, unless a newer one already sent its own. */
    fun release(generation: Int) = synchronized(lock) {
        if (frames.lastOrNull()?.generation == generation) clear()
    }

    private fun hasNext() = position - firstPosition < frames.size

    companion object {
        const val CONSUMER_TIMEOUT_MS = 8_000L
        private const val OUTDATED_MS = 250L

        fun isKeyFrame(data: ByteArray, hevc: Boolean): Boolean {
            var offset = 0
            while (offset + 4 < data.size) {
                val header = data[offset + 4].toInt()
                val key = if (hevc) (header shr 1 and 0x3F) in 16..21 else header and 0x1F == 5
                if (key) return true
                val size = readLength(data, offset)
                if (size <= 0 || size > data.size - offset - 4) return false
                offset += 4 + size
            }
            return false
        }

        /** Turns start codes into lengths, to carry new parameters in front of the picture that uses them. */
        fun lengthPrefixed(annexB: ByteArray): ByteArray {
            val output = annexB.copyOf()
            var unit = -1
            for (index in 0..annexB.size) {
                val startCode = index + 4 <= annexB.size && annexB[index].toInt() == 0 &&
                    annexB[index + 1].toInt() == 0 && annexB[index + 2].toInt() == 0 && annexB[index + 3].toInt() == 1
                if (!startCode && index < annexB.size) continue
                if (unit >= 0) writeLength(output, unit, index - unit - 4)
                unit = index
            }
            return output
        }

        private fun readLength(data: ByteArray, offset: Int): Int =
            (0..3).fold(0) { value, index -> (value shl 8) or (data[offset + index].toInt() and 0xFF) }

        private fun writeLength(data: ByteArray, offset: Int, value: Int) {
            for (index in 0..3) data[offset + index] = (value ushr (24 - 8 * index)).toByte()
        }
    }
}
