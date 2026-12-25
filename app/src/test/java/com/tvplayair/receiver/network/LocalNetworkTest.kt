package com.tvplayair.receiver.network

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalNetworkTest {
    @Test
    fun namesTheNetworkAndItsIpv4Address() {
        val addresses = listOf("fe80::1", "192.168.1.20").map(InetAddress::getByName)
        assertEquals("Wi-Fi · 192.168.1.20", localNetworkText(wifi = true, ethernet = false, addresses))
        assertEquals("Ethernet", localNetworkText(wifi = false, ethernet = true, emptyList()))
        assertNull(localNetworkText(wifi = false, ethernet = false, emptyList()))
    }
}
