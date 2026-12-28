package com.tvplayair.receiver.session

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

internal fun openAirPlayListener(port: Int): ServerSocket {
    val socket = ServerSocket()
    try {
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        return socket
    } catch (error: Exception) {
        runCatching { socket.close() }
        throw error
    }
}

private const val ACCEPT_RETRY_MS = 250L

/**
 * Waits for the next connection. Returns null when the listener closed.
 * Android can refuse one connection, for example while too many files are open. The TV would stay
 * visible on the iPhone but never answer again if that ended the listener.
 */
internal fun ServerSocket.acceptNext(retryMs: Long = ACCEPT_RETRY_MS, onFailure: (IOException) -> Unit): Socket? {
    while (!isClosed) {
        try {
            return accept()
        } catch (timeout: SocketTimeoutException) {
            throw timeout
        } catch (error: IOException) {
            if (isClosed) return null
            onFailure(error)
            try {
                Thread.sleep(retryMs)
            } catch (_: InterruptedException) {
                return null
            }
        }
    }
    return null
}

// Linux values that OsConstants does not publish.
private const val TCP_KEEPIDLE = 4
private const val TCP_KEEPINTVL = 5
private const val TCP_KEEPCNT = 6

/**
 * Finds senders that left the network without closing. A paused or locked iPhone is silent for
 * minutes but its TCP stack still answers, so silence alone must not end its session.
 */
internal fun enableSenderKeepAlive(socket: Socket) {
    runCatching {
        socket.keepAlive = true
        // Before Android 10 fromSocket returns the socket itself, so closing the result would end the connection.
        if (Build.VERSION.SDK_INT < 29) return
        // The duplicate shares the underlying socket and its options.
        ParcelFileDescriptor.fromSocket(socket).use { descriptor ->
            val fd = descriptor.fileDescriptor
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, 60)
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, 15)
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, 8)
        }
    }.onFailure { Log.w("AirPlayListenerSocket", "Unable to configure TCP keepalive", it) }
}
