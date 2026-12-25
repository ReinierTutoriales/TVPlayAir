package com.tvplayair.receiver.control

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

enum class DacpCommand(val wirePath: String) {
    PLAY("play"),
    PAUSE("pause"),
    PLAY_PAUSE("playpause"),
    NEXT("nextitem"),
    PREVIOUS("previtem"),
    VOLUME_UP("volumeup"),
    VOLUME_DOWN("volumedown"),
    STOP("stop"),
    BEGIN_FF("beginff"),
    BEGIN_REW("beginrew"),
    PLAY_RESUME("playresume");

    companion object {
        fun fromWireName(name: String): DacpCommand? =
            entries.firstOrNull {
                it.wirePath.equals(name, ignoreCase = true) ||
                    it.name.equals(name, ignoreCase = true)
            }
    }
}

object DacpRequestBuilder {
    const val DACP_SERVICE_TYPE = "_dacp._tcp."

    fun expectedServiceName(dacpId: String): String? {
        val normalized = dacpId.trim()
        if (normalized.isEmpty()) return null
        return "iTunes_Ctrl_$normalized"
    }

    fun hasValidClientCredentials(dacpId: String, activeRemote: String): Boolean =
        expectedServiceName(dacpId) != null && activeRemote.isNotBlank()

    fun isCurrentCommand(
        queuedGeneration: Long, activeGeneration: Long, sessionActive: Boolean
    ): Boolean = queuedGeneration == activeGeneration && sessionActive

    fun buildRequest(host: String, port: Int, activeRemote: String, command: DacpCommand): String? {
        val cleanHost = host.trim().substringBefore('%')
        val cleanToken = activeRemote.trim()
        if (cleanHost.isEmpty() || port !in 1..65535 || cleanToken.isEmpty()) return null
        val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith("[")) "[$cleanHost]" else cleanHost
        return "GET /ctrl-int/1/${command.wirePath} HTTP/1.1\r\n" +
            "Host: $formattedHost:$port\r\n" +
            "Active-Remote: $cleanToken\r\n" +
            "Viewer-Only-Client: 1\r\n" +
            "Connection: close\r\n\r\n"
    }
}

/** An IPv6 link-local address from NSD can lack the scope that a connection needs. */
internal fun preferredDacpAddress(addresses: List<InetAddress>): InetAddress? =
    addresses.firstOrNull { it is Inet4Address }
        ?: addresses.firstOrNull { !it.isLinkLocalAddress }
        ?: addresses.firstOrNull()

/**
 * Mandatory bidirectional DACP remote controller.
 * Finds the Apple device's _dacp._tcp service (iTunes_Ctrl_<DACP-ID>) with NSD and by asking
 * the device itself, and sends HTTP GET /ctrl-int/1/<command> with the Active-Remote header.
 */
class DacpController(
    context: Context,
    private val onAvailabilityChanged: () -> Unit = {}
) {
    companion object {
        private const val TAG = "DacpController"
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val READ_TIMEOUT_MS = 2_000
        private const val MAX_RESOLVE_ATTEMPTS = 4
        private const val RESOLVE_RETRY_DELAY_MS = 750L
        private const val WAITING_COMMAND_MS = 4_000L
        // A sender can publish its remote service some time after the music starts.
        private val lookupDelaysMs = longArrayOf(0, 1_000, 2_000, 4_000, 8_000, 15_000, 30_000)
    }

    private val retryHandler = Handler(Looper.getMainLooper())

    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(NsdManager::class.java)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TVPlayAir-DACP").apply { isDaemon = true }
    }

    @Volatile
    private var targetServiceName: String? = null
    @Volatile
    private var activeRemoteToken: String? = null
    @Volatile
    private var resolvedAddress: InetAddress? = null
    @Volatile
    private var resolvedPort: Int = -1

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var targetGeneration = 0L
    private var senderAddress: InetAddress? = null
    private var pendingLookup: Runnable? = null

    /** The last press, until the remote control of the sender is found. */
    private class WaitingCommand(val name: String, val expiresAtMs: Long, val stillCurrent: () -> Boolean)

    private var waitingCommand: WaitingCommand? = null

    private class NotDeliveredException(cause: IOException) : IOException(cause)

    @Synchronized
    fun onClientConnected(dacpId: String, activeRemote: String, address: InetAddress? = null) {
        val expectedName = DacpRequestBuilder.expectedServiceName(dacpId)
        if (!DacpRequestBuilder.hasValidClientCredentials(dacpId, activeRemote)) {
            // A replacement client without DACP credentials must invalidate the previous
            // client's endpoint and token rather than leaving its controls active.
            onClientDisconnected()
            return
        }
        if (expectedName == targetServiceName && activeRemote == activeRemoteToken &&
            (address == null || address == senderAddress || canSendCommands())
        ) return

        targetGeneration++
        waitingCommand = null
        stopDiscovery()
        targetServiceName = expectedName
        activeRemoteToken = activeRemote
        senderAddress = address
        setResolvedEndpoint(null, -1)
        startDiscovery()
        startLookup()
    }

    @Synchronized
    fun onClientDisconnected() {
        targetGeneration++
        waitingCommand = null
        stopDiscovery()
        stopLookup()
        targetServiceName = null
        activeRemoteToken = null
        senderAddress = null
        setResolvedEndpoint(null, -1)
    }

    @Synchronized
    fun sendCommand(commandName: String, stillCurrent: () -> Boolean): Boolean =
        sendCommand(commandName, stillCurrent, mayWait = true)

    private fun sendCommand(commandName: String, stillCurrent: () -> Boolean, mayWait: Boolean): Boolean {
        val command = DacpCommand.fromWireName(commandName) ?: return false
        val address = resolvedAddress ?: run {
            // The person wants the remote control now, so look for it again.
            if (mayWait) waitForEndpoint(commandName, stillCurrent)
            startLookup()
            return false
        }
        val port = resolvedPort
        val token = activeRemoteToken ?: return false
        val request = DacpRequestBuilder.buildRequest(address.hostAddress.orEmpty(), port, token, command)
            ?: return false
        val generation = targetGeneration

        try {
            executor.execute {
                if (!DacpRequestBuilder.isCurrentCommand(generation, targetGeneration, stillCurrent())) return@execute
                try {
                    Log.i(TAG, "DACP ${command.wirePath} -> ${send(address, port, request)}")
                } catch (error: IOException) {
                    Log.w(TAG, "DACP command ${command.wirePath} failed", error)
                    synchronized(this) {
                        // Only a command that surely did not arrive may be sent again.
                        if (mayWait && error is NotDeliveredException && generation == targetGeneration) {
                            waitForEndpoint(commandName, stillCurrent)
                        }
                        onEndpointFailed(generation)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            return false
        }
        return true
    }

    private fun waitForEndpoint(commandName: String, stillCurrent: () -> Boolean) {
        waitingCommand = WaitingCommand(
            commandName, SystemClock.elapsedRealtime() + WAITING_COMMAND_MS, stillCurrent
        )
    }

    /** A socket keeps the scope of an IPv6 link-local address. An HTTP URL cannot carry it. */
    private fun send(address: InetAddress, port: Int, request: String): String =
        Socket().use { socket ->
            try {
                socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            } catch (error: IOException) {
                throw NotDeliveredException(error)
            }
            socket.soTimeout = READ_TIMEOUT_MS
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine() ?: throw EOFException()
        }

    /** The sender can reopen its remote service on another port. */
    @Synchronized
    private fun onEndpointFailed(generation: Long) {
        if (generation != targetGeneration) return
        setResolvedEndpoint(null, -1)
        startLookup()
    }

    private fun startLookup() {
        stopLookup()
        scheduleLookup(targetGeneration, 0)
    }

    private fun stopLookup() {
        pendingLookup?.let(retryHandler::removeCallbacks)
        pendingLookup = null
    }

    private fun scheduleLookup(generation: Long, attempt: Int) {
        val address = senderAddress ?: return
        val name = targetServiceName ?: return
        val delayMs = lookupDelaysMs.getOrNull(attempt) ?: run {
            Log.w(TAG, "The sender does not offer remote control")
            return
        }
        val lookup = Runnable {
            runCatching {
                executor.execute {
                    if (generation != targetGeneration || canSendCommands()) return@execute
                    val port = DacpEndpointQuery.findPort(address, name)
                    synchronized(this) {
                        if (generation != targetGeneration || canSendCommands()) return@execute
                        if (port != null) {
                            setResolvedEndpoint(address, port)
                            Log.i(TAG, "The sender answered with its DACP endpoint $address:$port")
                        } else {
                            scheduleLookup(generation, attempt + 1)
                        }
                    }
                }
            }
        }
        pendingLookup = lookup
        retryHandler.postDelayed(lookup, delayMs)
    }

    fun release() {
        onClientDisconnected()
        executor.shutdownNow()
    }

    private fun startDiscovery() {
        val manager = nsdManager ?: return
        val generation = targetGeneration
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "DACP discovery start failed: $errorCode")
                synchronized(this@DacpController) {
                    if (generation == targetGeneration) stopDiscovery()
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val expected = targetServiceName ?: return
                if (generation != targetGeneration || !isSameDacpService(serviceInfo.serviceName, expected)) return
                resolveService(manager, serviceInfo, generation)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(this@DacpController) {
                    val expected = targetServiceName ?: return
                    if (isSameDacpService(serviceInfo.serviceName, expected)) onEndpointFailed(generation)
                }
            }
        }
        runCatching {
            manager.discoverServices(
                DacpRequestBuilder.DACP_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
            discoveryListener = listener
        }.onFailure {
            Log.w(TAG, "Failed to start DACP discovery", it)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveService(
        manager: NsdManager, serviceInfo: NsdServiceInfo, generation: Long, attempt: Int = 1
    ) {
        runCatching {
            manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "DACP resolve failed for ${info.serviceName}: $errorCode attempt=$attempt")
                    // NSD resolves one service at a time and reports the service only once.
                    if (attempt >= MAX_RESOLVE_ATTEMPTS || generation != targetGeneration) return
                    retryHandler.postDelayed({
                        if (generation == targetGeneration && !canSendCommands()) {
                            resolveService(manager, serviceInfo, generation, attempt + 1)
                        }
                    }, RESOLVE_RETRY_DELAY_MS * attempt)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        info.hostAddresses
                    } else listOfNotNull(info.host)
                    val addr = preferredDacpAddress(addresses) ?: return
                    synchronized(this@DacpController) {
                        if (generation != targetGeneration) return
                        setResolvedEndpoint(addr, info.port)
                    }
                    Log.i(
                        TAG,
                        String.format(
                            Locale.US,
                            "Resolved DACP endpoint %s -> %s:%d",
                            info.serviceName,
                            resolvedAddress,
                            resolvedPort
                        )
                    )
                }
            })
        }
    }

    @Synchronized
    fun canSendCommands(): Boolean = resolvedAddress != null && resolvedPort in 1..65535

    private fun setResolvedEndpoint(address: InetAddress?, port: Int) {
        val available = canSendCommands()
        resolvedAddress = address
        resolvedPort = port
        if (available != canSendCommands()) onAvailabilityChanged()
        if (!canSendCommands()) return
        val waiting = waitingCommand ?: return
        waitingCommand = null
        if (SystemClock.elapsedRealtime() <= waiting.expiresAtMs) {
            sendCommand(waiting.name, waiting.stillCurrent, mayWait = false)
        }
    }

    private fun stopDiscovery() {
        val manager = nsdManager ?: return
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { manager.stopServiceDiscovery(listener) }
    }
}
