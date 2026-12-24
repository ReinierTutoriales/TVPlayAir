package com.tvplayair.receiver.session

import java.nio.ByteBuffer
import kotlin.math.abs

data class RaopTrack(val title: String?, val artist: String?, val album: String?)

data class RaopRemote(val dacpId: String, val activeRemote: String)

data class RaopNowPlaying(
    val track: RaopTrack? = null,
    val artwork: ByteArray? = null,
    val remote: RaopRemote? = null
)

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
        while (bytes.remaining() >= 8) {
            val key = bytes.int
            val size = bytes.int
            if (size !in 0..bytes.remaining()) return null
            val start = bytes.position()
            if (size <= 2048 && (key == TITLE || key == ARTIST || key == ALBUM)) {
                val value = String(body, start, size, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                when (key) {
                    TITLE -> title = value
                    ARTIST -> artist = value
                    ALBUM -> album = value
                }
            }
            bytes.position(start + size)
        }
        if (bytes.hasRemaining() || (title == null && artist == null && album == null)) return null
        return RaopTrack(title, artist, album)
    }

    /** Item duration from "progress: start/current/end", in RTP units that wrap at 32 bits. */
    fun progressLength(body: String): Long? {
        val values = body.lineSequence()
            .firstOrNull { it.substringBefore(':').trim().equals("progress", ignoreCase = true) }
            ?.substringAfter(':')?.split('/')?.map { it.trim().toLongOrNull() ?: return null }
            ?.takeIf { it.size == 3 } ?: return null
        return (values[2] - values[0]) and 0xFFFF_FFFFL
    }

    fun timestamp(rtpInfo: String?): Long? = rtpInfo?.split(';', ',')
        ?.firstOrNull { it.substringBefore('=').trim().equals("rtptime", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.toLongOrNull()?.takeIf { it in 0..0xFFFF_FFFFL }

    fun sequenceNumber(rtpInfo: String?): Int? = rtpInfo?.split(';', ',')
        ?.firstOrNull { it.substringBefore('=').trim().equals("seq", ignoreCase = true) }
        ?.substringAfter('=')?.trim()?.toIntOrNull()?.takeIf { it in 0..0xFFFF }
}

private const val RTP_UNITS_PER_SECOND = 44_100L

internal class RaopNowPlayingSession(private val publish: (RaopNowPlaying?) -> Unit) {
    private var owner: Any? = null
    private var timestamp: Long? = null
    private var trackTimestampUnconfirmed = false
    private var itemGeneration = 0L
    private var current = RaopNowPlaying()
    // What was shown before the last FLUSH, until the sender describes what plays now.
    private var beforeFlush: RaopNowPlaying? = null
    private var itemLength: Long? = null

    @Synchronized
    fun itemGenerationFor(source: Any): Long? = itemGeneration.takeIf { owner === source }

    @Synchronized
    fun onFlush(source: Any) {
        if (owner !== source) return
        itemGeneration++
        // The next app can restart its clock below the previous one on the same session.
        timestamp = null
        trackTimestampUnconfirmed = false
        beforeFlush = current
    }

    /** [length] is the item duration in RTP units. */
    @Synchronized
    fun progress(source: Any, length: Long) {
        if (owner !== source) return
        val previous = itemLength
        itemLength = length
        // After a seek the length is the same. Another item without a title must not keep the old one.
        if (beforeFlush == null || previous == null || abs(length - previous) <= RTP_UNITS_PER_SECOND) return
        beforeFlush = null
        current = RaopNowPlaying(remote = current.remote)
        publish(current)
    }

    @Synchronized
    fun activate(source: Any, remote: RaopRemote? = null, onActivated: () -> Unit = {}) {
        owner = source
        timestamp = null
        trackTimestampUnconfirmed = false
        itemGeneration++
        beforeFlush = null
        itemLength = null
        current = RaopNowPlaying(remote = remote)
        onActivated()
        publish(current)
    }

    @Synchronized
    fun track(source: Any, at: Long?, track: RaopTrack, remote: RaopRemote? = null) {
        if (owner !== source || !advance(at)) return
        if (at == null && timestamp != null && current.track != track) trackTimestampUnconfirmed = true
        if (at != null) trackTimestampUnconfirmed = false
        // advance() drops the cover, and a seek may repeat only the title.
        val sameItemArtwork = beforeFlush?.takeIf { it.track == track }?.artwork
        beforeFlush = null
        val next = current.copy(
            track = track,
            artwork = current.artwork.takeIf { current.track == null || current.track == track } ?: sameItemArtwork,
            remote = remote ?: current.remote
        )
        if (current == next) return
        current = next
        publish(current)
    }

    @Synchronized
    fun artwork(
        source: Any,
        at: Long?,
        artwork: ByteArray?,
        expectedItemGeneration: Long? = null
    ) {
        val before = current
        if (owner !== source ||
            (expectedItemGeneration != null && expectedItemGeneration != itemGeneration) ||
            (at != null && trackTimestampUnconfirmed && at == timestamp) ||
            !advance(at)
        ) return
        if (current === before && current.artwork.contentEquals(artwork)) return
        current = current.copy(artwork = artwork)
        publish(current)
    }

    @Synchronized
    fun updateRemote(source: Any, remote: RaopRemote) {
        if (owner !== source || current.remote == remote) return
        current = current.copy(remote = remote)
        publish(current)
    }

    @Synchronized
    fun isOwner(source: Any): Boolean = owner === source

    @Synchronized
    fun withOwner(source: Any, action: () -> Unit) {
        if (owner === source) action()
    }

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
        itemLength = null
        current = RaopNowPlaying()
        publish(null)
    }

    private fun advance(at: Long?): Boolean {
        val last = timestamp
        if (at == null) return true
        if (last != null && (at - last).toInt() < 0) return false
        if (at != last) {
            timestamp = at
            trackTimestampUnconfirmed = false
            itemGeneration++
            current = RaopNowPlaying(remote = current.remote)
        }
        return true
    }
}
