package com.tvplayair.receiver.network

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MdnsResponderTest {
    private val config = AirPlayAdvertiseConfig(serviceName = "TV Salón")
    private val records = MdnsRecords(
        listOf(
            MdnsService("TV Salón", "_airplay._tcp.", 7000, MdnsTxtRecords.buildAirPlayTxt(config)),
            MdnsService("5855CA1AE288@TV Salón", "_raop._tcp.", 5000, MdnsTxtRecords.buildRaopTxt(config))
        ),
        "tvplayair-test", byteArrayOf(192.toByte(), 168.toByte(), 1, 20)
    )

    private fun name(vararg labels: String) = ByteArrayOutputStream().apply {
        labels.forEach { label ->
            val bytes = label.toByteArray()
            write(bytes.size)
            write(bytes)
        }
        write(0)
    }.toByteArray()

    private fun query(name: ByteArray, type: Int, unicast: Boolean = false, known: ByteArray? = null): ByteArray =
        byteArrayOf(0, 7, 0, 0, 0, 1, 0, if (known == null) 0 else 1, 0, 0, 0, 0) + name +
            byteArrayOf(0, type.toByte(), if (unicast) 0x80.toByte() else 0, 1) + (known ?: byteArrayOf())

    private fun ByteArray.holds(part: ByteArray) =
        (0..size - part.size).any { start -> part.indices.all { this[start + it] == part[it] } }

    @Test
    fun answersThePhoneWithEverythingInOneSmallPacket() {
        val reply = records.reply(query(name("_airplay", "_tcp", "local"), MdnsRecords.TYPE_PTR))
        val packet = checkNotNull(reply).packets.single()
        assertFalse(reply.unicast)
        assertTrue(packet.size < 1_500)
        assertTrue(packet.holds(name("TV Salón", "_airplay", "_tcp", "local")))
        assertTrue(packet.holds(byteArrayOf(0x1B, 0x58) + name("tvplayair-test", "local")))
        assertTrue(packet.holds(byteArrayOf(0, 4, 192.toByte(), 168.toByte(), 1, 20)))
        assertEquals(7, packet[1].toInt())
    }

    @Test
    fun answersEachServiceByNameAndWithoutCase() {
        val reply = records.reply(
            query(name("5855ca1ae288@TV Salón", "_RAOP", "_tcp", "local"), MdnsRecords.TYPE_SRV, unicast = true)
        )
        assertTrue(checkNotNull(reply).unicast)
        assertTrue(reply.packets.single().holds(byteArrayOf(0x13, 0x88.toByte())))
        assertNotNull(records.reply(query(name("tvplayair-test", "local"), MdnsRecords.TYPE_A)))
    }

    @Test
    fun staysSilentWhenNobodyAsksForIt() {
        assertNull(records.reply(query(name("_googlecast", "_tcp", "local"), MdnsRecords.TYPE_PTR)))
        val target = name("TV Salón", "_airplay", "_tcp", "local")
        val known = name("_airplay", "_tcp", "local") +
            byteArrayOf(0, 12, 0, 1, 0, 0, 0x11, 0x94.toByte(), 0, target.size.toByte()) + target
        assertNull(records.reply(query(name("_airplay", "_tcp", "local"), MdnsRecords.TYPE_PTR, known = known)))
        assertNull(records.reply(records.announcements().first()))
        assertNull(records.reply(byteArrayOf(1, 2, 3)))
        // A name that points at itself.
        assertNull(records.reply(query(byteArrayOf(0xC0.toByte(), 12), MdnsRecords.TYPE_PTR)))
    }

    @Test
    fun replacesTheSystemOnlyWhereItsAnswersDoNotFit() {
        assertFalse(MdnsAdvertiser.overflowsSystemMdns(sdk = 33, ipv6Addresses = 14))
        assertFalse(MdnsAdvertiser.overflowsSystemMdns(sdk = 34, ipv6Addresses = 3))
        assertTrue(MdnsAdvertiser.overflowsSystemMdns(sdk = 34, ipv6Addresses = 14))
    }
}
