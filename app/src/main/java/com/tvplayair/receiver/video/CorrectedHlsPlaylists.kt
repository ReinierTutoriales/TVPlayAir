package com.tvplayair.receiver.video

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.ParsingLoadable

/**
 * Corrects two faults of Media3 1.12.0-rc02 that its main branch no longer has:
 * androidx/media 3b094b94 (start of a live playlist) and f98888cf (names with a colon).
 * Remove this file with the first published version that includes both.
 */
@OptIn(UnstableApi::class)
internal class CorrectedHlsPlaylistParserFactory : HlsPlaylistParserFactory {
    private val media3 = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser() = corrected(media3.createPlaylistParser(), null)

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?
    ) = corrected(media3.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist), previousMediaPlaylist)

    private fun corrected(parser: ParsingLoadable.Parser<HlsPlaylist>, previous: HlsMediaPlaylist?) =
        ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
            val text = withRelativeNames(input.readBytes().decodeToString())
            val playlist = parser.parse(uri, text.byteInputStream())
            if (playlist is HlsMediaPlaylist && previous != null) playlist.withStartAfter(previous) else playlist
        }
}

/** Uses [hls] for HLS and [others] for the rest. [others] has no setting for the parser of playlists. */
@OptIn(UnstableApi::class)
internal class DirectMediaSourceFactory(
    private val hls: HlsMediaSource.Factory,
    private val others: MediaSource.Factory
) : MediaSource.Factory by others {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val source = mediaItem.localConfiguration
        val isHls = source != null &&
            Util.inferContentTypeForUriAndMimeType(source.uri, source.mimeType) == C.CONTENT_TYPE_HLS
        return (if (isHls) hls else others).createMediaSource(mediaItem)
    }
}

/**
 * A live playlist can lose its only date when old segments leave it. Media3 then repeats the start of
 * [previous], so the position stops and jumps back at the next discontinuity.
 */
@OptIn(UnstableApi::class)
internal fun HlsMediaPlaylist.withStartAfter(previous: HlsMediaPlaylist): HlsMediaPlaylist {
    // A date of its own would have moved with the segments.
    val repeatsStart = hasProgramDateTime && previous.hasProgramDateTime &&
        startTimeUs == previous.startTimeUs && mediaSequence > previous.mediaSequence
    if (!repeatsStart) return this
    val removed = mediaSequence - previous.mediaSequence
    val old = previous.segments
    val movedUs = when {
        removed < old.size -> old[removed.toInt()].relativeStartTimeUs
        removed == old.size.toLong() -> old.last().relativeStartTimeUs + old.last().durationUs
        else -> null // Segments are missing between both playlists, so the date is unknown.
    }
    return HlsMediaPlaylist(
        playlistType, baseUri, tags, startOffsetUs, preciseStart,
        if (movedUs == null) 0L else startTimeUs + movedUs,
        hasDiscontinuitySequence, discontinuitySequence, mediaSequence, version, targetDurationUs,
        partTargetDurationUs, hasIndependentSegments, hasEndTag,
        movedUs != null,
        protectionSchemes, segments, trailingParts, serverControl, renditionReports, interstitials,
        lastSeenInitSegment
    )
}
