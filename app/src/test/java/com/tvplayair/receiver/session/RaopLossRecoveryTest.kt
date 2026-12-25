package com.tvplayair.receiver.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RaopLossRecoveryTest {
    private val jitter = RaopRtpJitterBuffer()

    private fun push(seq: Int, nowMs: Long) = jitter.push(seq, byteArrayOf(1), seq.toLong(), 1L, nowMs)

    private fun RaopRtpJitterBuffer.PushResult.sequences() = readyPayloads.map { it.rtpTimestamp.toInt() }

    @Test
    fun `a lost packet holds the audio for 100 ms at most`() {
        push(10, 0)
        assertTrue(push(12, 20).sequences().isEmpty())
        assertTrue(push(13, 119).sequences().isEmpty())
        assertEquals(listOf(12, 13, 14), push(14, 120).sequences())
        assertEquals(listOf(15), push(15, 130).sequences())
    }

    @Test
    fun `the last packets are released when no more audio arrives`() {
        push(10, 0)
        push(12, 20)
        assertTrue(jitter.hasGap())
        assertTrue(jitter.poll(119).sequences().isEmpty())
        assertEquals(listOf(12), jitter.poll(120).sequences())
        assertFalse(jitter.hasGap())
    }

    @Test
    fun `a request without an answer is repeated`() {
        push(10, 0)
        assertEquals(listOf(11 to 1), push(12, 20).missingRanges)
        assertTrue(push(13, 59).missingRanges.isEmpty())
        assertEquals(listOf(11 to 1), push(14, 60).missingRanges)
        assertTrue(jitter.isPendingRetransmit(11))
        assertEquals(listOf(11, 12, 13, 14), push(11, 70).sequences())
    }

    @Test
    fun `a second gap is requested at once and has its own deadline`() {
        push(10, 0)
        assertEquals(listOf(11 to 1), push(12, 10).missingRanges)
        assertEquals(listOf(13 to 2), push(15, 30).missingRanges)
        assertEquals(listOf(12), jitter.poll(110).sequences())
        assertEquals(listOf(15), jitter.poll(130).sequences())
    }

    @Test
    fun `gaps are requested and skipped across the sequence wrap`() {
        push(65534, 0)
        assertEquals(listOf(65535 to 2), push(1, 10).missingRanges)
        assertEquals(listOf(1), jitter.poll(110).sequences())
        assertEquals(listOf(2), push(2, 111).sequences())
    }

    @Test
    fun `an empty packet keeps the sequence without a gap`() {
        val packet = ByteArray(12)
        packet[0] = 0x80.toByte()
        packet[1] = 96
        packet[3] = 11
        val parsed = checkNotNull(RtpAudioPacketParser.parse(packet, packet.size))
        assertEquals(0, parsed.payloadLength)

        push(10, 0)
        jitter.push(parsed.sequenceNumber, ByteArray(0), 11L, 1L, 8)
        assertEquals(listOf(12), push(12, 16).sequences())
    }
}
