package com.tvplayair.receiver.session

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncedAudioTest {
    @Test
    fun appleLosslessKeepsItsFormatAndFairPlayParameters() {
        val key = ByteArray(72) { it.toByte() }
        val iv = ByteArray(16) { (it + 1).toByte() }
        val audio = parseAnnouncedAudio(
            "v=0\r\nm=audio 0 RTP/AVP 96\r\na=rtpmap:96 AppleLossless\r\n" +
                "a=fmtp:96 352 0 16 40 10 14 2 255 0 0 44100\r\n" +
                "a=fpaeskey:${Base64.getEncoder().encodeToString(key)}\r\n" +
                "a=aesiv:${Base64.getEncoder().withoutPadding().encodeToString(iv)}\r\n"
        )
        assertEquals(RaopAudioCodec.ALAC, audio.codec)
        assertEquals(44_100, audio.sampleRate)
        assertEquals(352, audio.samplesPerFrame)
        assertArrayEquals(key, audio.fairPlayKey)
        assertArrayEquals(iv, audio.aesIv)
        assertFalse(audio.needsRsaKey)
    }

    @Test
    fun mpeg4ModeSelectsTheAacProfile() {
        val eld = parseAnnouncedAudio(
            "a=rtpmap:96 mpeg4-generic/44100/2\r\na=fmtp:96 mode=AAC-eld; constantDuration=480"
        )
        assertEquals(RaopAudioCodec.AAC_ELD, eld.codec)
        assertEquals(480, eld.samplesPerFrame)
        assertEquals(44_100, eld.sampleRate)

        val lc = parseAnnouncedAudio(
            "a=rtpmap:96 mpeg4-generic/48000/2\r\na=fmtp:96 mode=AAC-hbr; constantDuration=1024"
        )
        assertEquals(RaopAudioCodec.AAC_LC, lc.codec)
        assertEquals(1024, lc.samplesPerFrame)
        assertEquals(48_000, lc.sampleRate)
    }

    @Test
    fun linearPcmKeepsItsAnnouncedRate() {
        assertEquals(RaopAudioCodec.PCM_L16_44K1, parseAnnouncedAudio("a=rtpmap:96 L16/44100/2").codec)
        assertEquals(RaopAudioCodec.PCM_L16_48K, parseAnnouncedAudio("a=rtpmap:96 L16/48000/2").codec)
    }

    @Test
    fun malformedValuesFallBackWithoutThrowing() {
        val audio = parseAnnouncedAudio("a=rtpmap:96 AppleLossless\r\na=fmtp:96 -1 x\r\na=fpaeskey:AAAA\r\na=aesiv:%%")
        assertEquals(352, audio.samplesPerFrame)
        assertEquals(44_100, audio.sampleRate)
        assertNull(audio.fairPlayKey)
        assertNull(audio.aesIv)
        assertTrue(parseAnnouncedAudio("a=rsaaeskey:AAAA").needsRsaKey)
    }
}
