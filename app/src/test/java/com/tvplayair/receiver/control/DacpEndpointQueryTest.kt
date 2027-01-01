package com.tvplayair.receiver.control

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DacpEndpointQueryTest {
    private fun ByteArrayOutputStream.short(value: Int) {
        write(value shr 8)
        write(value)
    }

    private fun ByteArrayOutputStream.name(vararg labels: String) {
        for (label in labels) {
            write(label.length)
            write(label.toByteArray())
        }
    }

    /** A PTR answer and an SRV record that points back to its name, as Apple devices reply. */
    private fun reply(instance: String, port: Int, flags: Int = 0x8400, ttl: Int = 120): ByteArray =
        ByteArrayOutputStream().apply {
            for (value in intArrayOf(0, flags, 0, 1, 0, 1)) short(value)
            name("_dacp", "_tcp", "local")
            write(0)
            short(12); short(1); short(0); short(ttl)
            short(instance.length + 3)
            val instanceOffset = size()
            name(instance)
            short(0xC00C)
            short(0xC000 or instanceOffset)
            short(33); short(0x8001); short(0); short(ttl)
            short(6 + 7)
            short(0); short(0); short(port)
            name("phone")
            write(0)
        }.toByteArray()

    @Test
    fun readsThePortOfTheExpectedSender() {
        val packet = reply("iTunes_Ctrl_00AB12", 50123)
        assertEquals(50123, DacpEndpointQuery.parsePort(packet, "iTunes_Ctrl_00AB12"))
        assertEquals(50123, DacpEndpointQuery.parsePort(packet, "iTunes_Ctrl_AB12"))
        assertNull(DacpEndpointQuery.parsePort(packet, "iTunes_Ctrl_AB13"))
    }

    @Test
    fun ignoresQueriesRemovedRecordsAndDamagedPackets() {
        val name = "iTunes_Ctrl_AB12"
        assertNull(DacpEndpointQuery.parsePort(DacpEndpointQuery.buildQuery(name), name))
        assertNull(DacpEndpointQuery.parsePort(reply(name, 50123, flags = 0), name))
        assertNull(DacpEndpointQuery.parsePort(reply(name, 50123, ttl = 0), name))
        val packet = reply(name, 50123)
        for (length in packet.indices) DacpEndpointQuery.parsePort(packet.copyOf(length), name)
        // A name that points to itself must not loop.
        val loop = ByteArray(16).also {
            it[2] = 0x84.toByte()
            it[7] = 1
            it[12] = 0xC0.toByte()
            it[13] = 12
        }
        assertNull(DacpEndpointQuery.parsePort(loop, name))
    }

    @Test
    fun comparesIdentifiersWithoutLeadingZeros() {
        assertTrue(isSameDacpService("iTunes_Ctrl_00ab12", "iTunes_Ctrl_AB12"))
        assertFalse(isSameDacpService("iTunes_Ctrl_AB120", "iTunes_Ctrl_AB12"))
    }

    @Test
    fun comparesIdentifiersIndependentlyOfDefaultLocale() {
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertTrue(isSameDacpService("iTunes_Ctrl_00ab12", "ITUNES_CTRL_AB12"))
            assertTrue(isSameDacpService("iTunes_Ctrl_1234ABCD", "iTunes_Ctrl_001234abcd"))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun asksTheSenderDirectly() {
        val loopback = InetAddress.getLoopbackAddress()
        DatagramSocket(0, loopback).use { sender ->
            sender.soTimeout = 5_000
            val answer = thread {
                val request = DatagramPacket(ByteArray(1_500), 1_500)
                sender.receive(request)
                val body = reply("iTunes_Ctrl_AB12", 40404)
                sender.send(DatagramPacket(body, body.size, request.address, request.port))
            }
            assertEquals(40404, DacpEndpointQuery.findPort(loopback, "iTunes_Ctrl_AB12", 5_000, sender.localPort))
            answer.join()
        }
    }
}
