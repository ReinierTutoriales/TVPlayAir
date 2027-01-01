package com.tvplayair.receiver.session

import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.math.abs

data class RaopTrack(val title: String?, val artist: String?, val album: String?) {
    /** The sender can complete the names of a song that already plays. */
    fun isSameItemAs(other: RaopTrack): Boolean = this == other ||
        (title != null && title == other.title && matches(artist, other.artist) && matches(album, other.album))

    private fun matches(name: String?, other: String?) = name == null || other == null || name == other
}

data class RaopRemote(val dacpId: String, val activeRemote: String, val address: InetAddress? = null)

data class RaopNowPlaying(
    val track: RaopTrack? = null,
    val artwork: ByteArray? = null,
    val remote: RaopRemote? = null,
    val progress: RaopProgress? = null
)

/** [updatedAtMs] uses the time since boot, which both processes share. */
data class RaopProgress(val positionMs: Long, val durationMs: Long, val updatedAtMs: Long, val running: Boolean) {
    fun positionAt(nowMs: Long): Long =
        (if (running) positionMs + nowMs - updatedAtMs else positionMs).coerceIn(0L, durationMs)

    fun pausedAt(nowMs: Long) = copy(positionMs = positionAt(nowMs), updatedAtMs = nowMs, running = false)
}

/** An item in RTP units of 44.1 kHz that wrap at 32 bits. */
internal data class RaopProgressRange(val start: Long, val current: Long, val end: Long) {
    val durationMs: Long get() = ((end - start) and 0xFFFF_FFFFL) * 1_000L / 44_100L

    // The sender counts its buffer, so an item can begin slightly before its start.
    val positionMs: Long get() = (current - start).toInt().coerceAtLeast(0) * 1_000L / 44_100L

    /** The end of one item is the start of the next, so the last second does not count. */
    fun contains(at: Long): Boolean = (at - start).toInt() >= 0 && (end - at).toInt() > 44_100
}

internal object RaopMetadataParser {
    private const val ITEM = 0x6D6C6974 // mlit
    private const val TITLE = 0x6D696E6D // minm
    private const val ARTIST = 0x61736172 // asar
    private const val ALBUM = 0x6173616C // asal

    fun track(body: ByteArray): RaopTrack? {
        val bytes = ByteBuffer.wrap(body)
        if (bytes.remaining() < 8) return null
        if (bytes.getInt(0) == ITEM) {
            val size = bytes.getInt(4)
            if (size !in 0..(body.size - 8)) return null
            bytes.position(8).limit(8 + size)
        }
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var describesItem = false
        while (bytes.remaining() >= 8) {
            val key = bytes.int
            val size = bytes.int
            if (size !in 0..bytes.remaining()) return null
            val start = bytes.position()
            if (size <= 2048 && (key == TITLE || key == ARTIST || key == ALBUM)) {
                describesItem = true
                val value = String(body, start, size, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                when (key) {
                    TITLE -> title = value
                    ARTIST -> artist = value
                    ALBUM -> album = value
                }
            }
            bytes.position(start + size)
        }
        // An item with empty names still replaces the previous one.
        if (bytes.hasRemaining() || !describesItem) return null
        return RaopTrack(title, artist, album)
    }

    /** Reads "progress: start/current/end". */
    fun progress(body: String): RaopProgressRange? {
        val values = body.lineSequence()
            .firstOrNull { it.substringBefore(':').trim().equals("progress", ignoreCase = true) }
            ?.substringAfter(':')?.split('/')?.map { it.trim().toLongOrNull() ?: return null }
            ?.takeIf { it.size == 3 } ?: return null
        return RaopProgressRange(values[0], values[1], values[2])
    }

    fun timestamp(rtpInfo: String?): Long? = rtpInfo?.split(';', ',')
        ?.firstOrNull { it.substringBefore('=').trim().equals("rtptime", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.toLongOrNull()?.takeIf { it in 0..0xFFFF_FFFFL }

    fun sequenceNumber(rtpInfo: String?): Int? = rtpInfo?.split(';', ',')
        ?.firstOrNull { it.substringBefore('=').trim().equals("seq", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.toIntOrNull()?.takeIf { it in 0..0xFFFF }
}

internal class RaopNowPlayingSession(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val publish: (RaopNowPlaying?) -> Unit
) {
    private var owner: Any? = null
    private var timestamp: Long? = null
    private var trackTimestampUnconfirmed = false
    private var itemGeneration = 0L
    private var current = RaopNowPlaying()
    private var shown: RaopNowPlaying? = null
    // What was shown before the last FLUSH, until the sender describes what plays now.
    private var beforeFlush: RaopNowPlaying? = null
    private var itemLengthMs: Long? = null
    private var progressRange: RaopProgressRange? = null
    // The song that the current progress describes, or null while its title has not arrived.
    private var progressTrack: RaopTrack? = null
    private var soundArrives = true
    // The position that continues when the sound returns, or null if it does not wait for sound.
    private var waitingForSound: RaopProgress? = null
    private var soundJustStopped = false

    /**
     * Reserves the item that a cover belongs to before the cover is decoded. The cover can arrive
     * before its title, and the title must not make it look late. A cover that is still being decoded
     * gives way to this one.
     */
    @Synchronized
    fun beginArtwork(source: Any, at: Long?): Long? {
        if (owner !== source || (at != null && trackTimestampUnconfirmed && at == timestamp) || !advance(at)) return null
        return ++itemGeneration
    }

    /** False for a cover that is already late, so that it does not delay the next one. */
    @Synchronized
    fun isArtworkCurrent(itemGeneration: Long): Boolean = itemGeneration == this.itemGeneration

    @Synchronized
    fun onFlush(source: Any) {
        if (owner !== source) return
        itemGeneration++
        // The next app can restart its clock below the previous one on the same session.
        timestamp = null
        trackTimestampUnconfirmed = false
        waitingForSound = null
        val progress = current.progress
        if (progress?.running == true) {
            // Pause and seek both start with FLUSH. New progress restarts the clock.
            current = current.copy(progress = progress.pausedAt(nowMs()))
            show(current)
        }
        beforeFlush = current
    }

    @Synchronized
    fun progress(source: Any, range: RaopProgressRange) {
        if (owner !== source) return
        val length = range.durationMs
        val previous = itemLengthMs
        itemLengthMs = length
        progressRange = range
        // After a seek the length is the same. Another item without a title must not keep the old one.
        if (beforeFlush != null && timestamp == null && previous != null && abs(length - previous) > 1_000L) {
            beforeFlush = null
            current = RaopNowPlaying(remote = current.remote)
        }
        // Progress can arrive before its title. Only another length tells it from the current song's.
        val describesNextItem = if (previous == null) beforeFlush != null
            else previous >= 1_000L && abs(length - previous) > 1_000L
        progressTrack = current.track.takeUnless { describesNextItem }
        // Live streams have no usable length.
        val progress = if (length < 1_000L) null
            else RaopProgress(range.positionMs, length, updatedAtMs = nowMs(), running = soundArrives)
        // Some senders keep reporting progress for a while after a pause.
        waitingForSound = progress.takeUnless { soundArrives }
        soundJustStopped = false
        current = current.copy(progress = progress)
        show(current)
    }

    /** Some senders pause without a FLUSH. Only the missing sound shows it. */
    @Synchronized
    fun onSoundStopped(source: Any, quietMs: Long) {
        if (owner !== source) return
        soundArrives = false
        val progress = current.progress?.takeIf { it.running } ?: return
        val paused = progress.pausedAt(maxOf(progress.updatedAtMs, nowMs() - quietMs))
        waitingForSound = paused
        soundJustStopped = true
        current = current.copy(progress = paused)
        show(current)
    }

    /** [lostMs] is the part of the song that the network lost. After a pause nothing is lost. */
    @Synchronized
    fun onSoundReturned(source: Any, lostMs: Long) {
        if (owner !== source) return
        soundArrives = true
        val waiting = waitingForSound ?: return
        waitingForSound = null
        if (current.progress !== waiting) return
        val positionMs = waiting.positionMs + if (soundJustStopped) lostMs else 0L
        current = current.copy(
            progress = waiting.copy(
                positionMs = positionMs.coerceAtMost(waiting.durationMs), updatedAtMs = nowMs(), running = true
            )
        )
        show(current)
    }

    @Synchronized
    fun activate(source: Any, remote: RaopRemote? = null, onActivated: () -> Unit = {}) {
        owner = source
        timestamp = null
        trackTimestampUnconfirmed = false
        itemGeneration++
        beforeFlush = null
        itemLengthMs = null
        progressRange = null
        progressTrack = null
        soundArrives = true
        waitingForSound = null
        current = RaopNowPlaying(remote = remote)
        onActivated()
        show(current)
    }

    @Synchronized
    fun track(source: Any, at: Long?, track: RaopTrack, remote: RaopRemote? = null) {
        if (owner !== source || !advance(at)) return
        val anotherItem = current.track?.isSameItemAs(track) == false
        if (at == null && anotherItem) {
            // Without a timestamp, only the title shows that a cover in progress is now late.
            itemGeneration++
            if (timestamp != null) trackTimestampUnconfirmed = true
        }
        if (at != null) trackTimestampUnconfirmed = false
        // advance() drops the cover, and a seek may repeat only the title.
        val previous = beforeFlush
        val sameItemArtwork = previous?.takeIf { it.track?.isSameItemAs(track) == true }?.artwork
        val staleAfterFlush = previous?.track?.isSameItemAs(track) == false && current.progress === previous.progress
        if (staleAfterFlush || progressTrack?.isSameItemAs(track) == false) current = current.copy(progress = null)
        progressTrack = track.takeIf { current.progress != null }
        beforeFlush = null
        val next = current.copy(
            track = track,
            artwork = current.artwork.takeUnless { anotherItem } ?: sameItemArtwork,
            remote = remote ?: current.remote
        )
        if (current == next) return
        current = next
        show(current)
    }

    @Synchronized
    fun artwork(
        source: Any,
        at: Long?,
        artwork: ByteArray?,
        expectedItemGeneration: Long? = null
    ) {
        if (owner !== source ||
            (expectedItemGeneration != null && expectedItemGeneration != itemGeneration) ||
            (at != null && trackTimestampUnconfirmed && at == timestamp) ||
            !advance(at)
        ) return
        // A seek brings back the cover from before it, so it must know that this one replaced it.
        beforeFlush = beforeFlush?.copy(artwork = artwork)
        if (current === shown && current.artwork.contentEquals(artwork)) return
        current = current.copy(artwork = artwork)
        show(current)
    }

    @Synchronized
    fun updateRemote(source: Any, remote: RaopRemote) {
        if (owner !== source || current.remote == remote) return
        current = current.copy(remote = remote)
        show(current)
    }

    @Synchronized
    fun isOwner(source: Any): Boolean = owner === source

    @Synchronized
    fun withOwner(source: Any, action: () -> Unit) {
        if (owner === source) action()
    }

    @Synchronized
    fun hasCompanionAudioFor(mirrorSource: AirPlayConnectionCrypto): Boolean =
        owner?.let { canUseRaopDuringMirroring(mirrorSource, it) } == true

    @Synchronized
    fun retireAudioForMirror(mirrorSource: AirPlayConnectionCrypto): Boolean {
        val active = owner ?: return false
        if (canUseRaopDuringMirroring(mirrorSource, active)) return false
        clear()
        return true
    }

    @Synchronized
    fun clear(source: Any? = null) {
        if (owner == null || (source != null && owner !== source)) return
        owner = null
        timestamp = null
        trackTimestampUnconfirmed = false
        beforeFlush = null
        itemLengthMs = null
        progressRange = null
        progressTrack = null
        waitingForSound = null
        current = RaopNowPlaying()
        show(null)
    }

    private fun show(metadata: RaopNowPlaying?) {
        shown = metadata
        publish(metadata)
    }

    private fun advance(at: Long?): Boolean {
        val last = timestamp
        if (at == null) return true
        if (last != null && (at - last).toInt() < 0) return false
        if (at != last) {
            timestamp = at
            trackTimestampUnconfirmed = false
            itemGeneration++
            current = RaopNowPlaying(
                remote = current.remote,
                progress = current.progress.takeIf { progressRange?.contains(at) == true }
            )
        }
        return true
    }
}
