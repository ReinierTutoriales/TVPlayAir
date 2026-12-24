package com.tvplayair.receiver.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class DacpControllerTest {

    @Test
    fun queuedDacpCommandsCannotCrossSenderGenerations() {
        assertTrue(DacpRequestBuilder.isCurrentCommand(5L, 5L, true))
        assertFalse(DacpRequestBuilder.isCurrentCommand(5L, 6L, true))
        assertFalse(DacpRequestBuilder.isCurrentCommand(5L, 5L, false))
    }

    @Test
    fun replacementClientWithoutDacpCredentialsInvalidatesPreviousRemote() {
        assertTrue(DacpRequestBuilder.hasValidClientCredentials("ABCD1234", "12345"))
        assertFalse(DacpRequestBuilder.hasValidClientCredentials("", "12345"))
        assertFalse(DacpRequestBuilder.hasValidClientCredentials("ABCD1234", " "))
    }

    @Test
    fun buildsExpectedDacpServiceName() {
        assertEquals("iTunes_Ctrl_ABCD1234", DacpRequestBuilder.expectedServiceName("ABCD1234"))
        assertNull(DacpRequestBuilder.expectedServiceName("   "))
    }

    @Test
    fun buildsValidDacpHttpRequestWithActiveRemoteHeader() {
        val req = DacpRequestBuilder.buildRequest(
            host = "192.168.1.42",
            port = 51234,
            activeRemote = "987654321",
            command = DacpCommand.PLAY_PAUSE
        )
        assertNotNull(req)
        assertEquals("http://192.168.1.42:51234/ctrl-int/1/playpause", req!!.url)
        assertEquals("987654321", req.activeRemoteHeader)
    }

    @Test
    fun wrapsIpv6HostAndRejectsInvalidInputs() {
        val ipv6 = DacpRequestBuilder.buildRequest(
            host = "fe80::1",
            port = 3689,
            activeRemote = "12345",
            command = DacpCommand.NEXT
        )
        assertNotNull(ipv6)
        assertEquals("http://[fe80::1]:3689/ctrl-int/1/nextitem", ipv6!!.url)

        assertNull(DacpRequestBuilder.buildRequest("", 3689, "123", DacpCommand.PLAY))
        assertNull(DacpRequestBuilder.buildRequest("192.168.1.2", 0, "123", DacpCommand.PLAY))
        assertNull(DacpRequestBuilder.buildRequest("192.168.1.2", 3689, "", DacpCommand.PLAY))
    }

    @Test
    fun prefersAnAddressThatWorksInAnHttpUrl() {
        val linkLocal = InetAddress.getByName("fe80::1")
        val global = InetAddress.getByName("2001:db8::5")
        val ipv4 = InetAddress.getByName("192.168.1.42")
        assertEquals(ipv4, preferredDacpAddress(listOf(linkLocal, global, ipv4)))
        assertEquals(global, preferredDacpAddress(listOf(linkLocal, global)))
        assertEquals(linkLocal, preferredDacpAddress(listOf(linkLocal)))
        assertNull(preferredDacpAddress(emptyList()))
    }

    @Test
    fun resolvesCommandsByWireName() {
        assertEquals(DacpCommand.PLAY_PAUSE, DacpCommand.fromWireName("playpause"))
        assertEquals(DacpCommand.NEXT, DacpCommand.fromWireName("nextitem"))
        assertNull(DacpCommand.fromWireName("unknown_cmd"))
    }
}
