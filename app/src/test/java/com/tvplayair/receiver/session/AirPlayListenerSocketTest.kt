package com.tvplayair.receiver.session

import java.io.IOException
import java.net.BindException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class AirPlayListenerSocketTest {
    private class Listener(private vararg val results: Any) : ServerSocket() {
        var calls = 0

        override fun accept(): Socket = when (val result = results[calls++]) {
            is IOException -> throw result
            else -> result as Socket
        }
    }

    @Test
    fun aRefusedConnectionDoesNotEndTheListener() {
        val client = Socket()
        val failures = ArrayList<IOException>()
        val listener = Listener(IOException("Too many open files"), IOException("Connection aborted"), client)
        assertSame(client, listener.acceptNext(retryMs = 1) { failures += it })
        assertEquals(2, failures.size)
    }

    @Test
    fun aClosedListenerEndsWithoutAFailure() {
        val failures = ArrayList<IOException>()
        val listener = ServerSocket(0)
        val closer = Thread {
            Thread.sleep(50)
            listener.close()
        }.apply { start() }
        assertNull(listener.acceptNext { failures += it })
        closer.join()
        assertTrue(failures.isEmpty())
    }

    @Test
    fun aTimeoutReachesTheCaller() {
        assertThrows(SocketTimeoutException::class.java) { Listener(SocketTimeoutException()).acceptNext {} }
    }

    @Test
    fun listenerCanAcquireItsPortAfterAnEarlierBindFailure() {
        val port = ServerSocket(0).use { occupied ->
            val busyPort = occupied.localPort
            assertThrows(BindException::class.java) { openAirPlayListener(busyPort).close() }
            busyPort
        }
        openAirPlayListener(port).use { listener ->
            assertTrue(listener.isBound)
            assertEquals(port, listener.localPort)
        }
    }
}
