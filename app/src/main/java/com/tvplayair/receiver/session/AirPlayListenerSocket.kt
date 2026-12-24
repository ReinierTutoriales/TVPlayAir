package com.tvplayair.receiver.session

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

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
        // The duplicate shares the underlying socket and its options.
        ParcelFileDescriptor.fromSocket(socket).use { descriptor ->
            val fd = descriptor.fileDescriptor
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, 60)
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, 15)
            Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, 8)
        }
    }.onFailure { Log.w("AirPlayListenerSocket", "Unable to configure TCP keepalive", it) }
}
