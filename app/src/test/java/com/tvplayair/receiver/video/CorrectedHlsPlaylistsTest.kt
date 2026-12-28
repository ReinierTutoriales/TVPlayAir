package com.tvplayair.receiver.video

import androidx.media3.common.C
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectedHlsPlaylistsTest {
    private val date = 1_700_000_000_000_000L

    /** Media3 repeats the date of the previous playlist when the new one has none. */
    private fun playlist(sequence: Long, startUs: Long = date, segments: Int = 5, hasDate: Boolean = true) =
        HlsMediaPlaylist(
            HlsMediaPlaylist.PLAYLIST_TYPE_UNKNOWN, "https://example.org/live.m3u8", emptyList(), C.TIME_UNSET, false,
            startUs, true, 3, sequence, 3, 2_000_000L, C.TIME_UNSET, false, false, hasDate, null,
            List(segments) {
                HlsMediaPlaylist.Segment(
                    "seg${sequence + it}.ts", null, "", 2_000_000L, 0, it * 2_000_000L, null, null, null, 0L,
                    C.LENGTH_UNSET.toLong(), false, emptyList()
                )
            },
            emptyList(), HlsMediaPlaylist.ServerControl(C.TIME_UNSET, false, C.TIME_UNSET, C.TIME_UNSET, false),
            emptyMap(), emptyList(), null
        )

    @Test
    fun startMovesWithTheSegmentsThatLeaveThePlaylist() {
        val next = playlist(sequence = 12).withStartAfter(playlist(sequence = 10))
        assertEquals(date + 4_000_000L, next.startTimeUs)
        assertTrue(next.hasProgramDateTime)
        assertEquals(3, next.discontinuitySequence)
        assertEquals(12L, next.mediaSequence)
    }

    @Test
    fun startMovesWhenEverySegmentIsNew() {
        assertEquals(date + 10_000_000L, playlist(sequence = 15).withStartAfter(playlist(sequence = 10)).startTimeUs)
    }

    @Test
    fun dateIsUnknownAfterMissingSegments() {
        val next = playlist(sequence = 16).withStartAfter(playlist(sequence = 10))
        assertFalse(next.hasProgramDateTime)
        assertEquals(0L, next.startTimeUs)
    }

    @Test
    fun ownDateAndUndatedPlaylistsStayTheSame() {
        val dated = playlist(sequence = 12, startUs = date + 4_000_000L)
        assertSame(dated, dated.withStartAfter(playlist(sequence = 10)))
        val longer = playlist(sequence = 10, segments = 6)
        assertSame(longer, longer.withStartAfter(playlist(sequence = 10)))
        val undated = playlist(sequence = 12, startUs = 0L, hasDate = false)
        assertSame(undated, undated.withStartAfter(playlist(sequence = 10, startUs = 0L, hasDate = false)))
    }
}
