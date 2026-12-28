package com.tvplayair.receiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.session.ReceiverAvailability
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.UUID

/** Set this to false to receive direct video and audio only. */
internal const val SCREEN_MIRRORING_ENABLED = true

data class AirPlayAdvertiseConfig(
    val serviceName: String = "TVPlayAir",
    val deviceId: String = "58:55:CA:1A:E2:88",
    val airPlayPort: Int = 7000,
    val raopPort: Int = 5000,
    val maxWidth: Int = 3840,
    val maxHeight: Int = 2160,
    val hevcEnabled: Boolean = true,
    val piUuid: String = UUID.randomUUID().toString(),
    val publicKeyHex: String = "0".repeat(64),
    val mirroringEnabled: Boolean = SCREEN_MIRRORING_ENABLED
)

object MdnsTxtRecords {
    const val AIRPLAY_SERVICE_TYPE = "_airplay._tcp."
    const val RAOP_SERVICE_TYPE = "_raop._tcp."
    private const val AIRPLAY_FEATURES = (0x1CL shl 32) or 0x5A7FFFF3L
    // Bit 7 is Screen and bit 8 is ScreenRotate. Bit 42 only applies to mirroring codecs.
    private const val SCREEN_MIRRORING = (1L shl 7) or (1L shl 8)
    private const val SCREEN_MULTI_CODEC = 1L shl 42

    fun withoutMirroring(features: Long): Long =
        features and (SCREEN_MIRRORING or SCREEN_MULTI_CODEC).inv()

    fun airPlayFeatures(hevcEnabled: Boolean, mirroringEnabled: Boolean = SCREEN_MIRRORING_ENABLED): Long = when {
        !mirroringEnabled -> withoutMirroring(AIRPLAY_FEATURES)
        hevcEnabled -> AIRPLAY_FEATURES or SCREEN_MULTI_CODEC
        else -> AIRPLAY_FEATURES
    }

    private fun featureTxt(config: AirPlayAdvertiseConfig): String {
        val features = airPlayFeatures(config.hevcEnabled, config.mirroringEnabled)
        val low = (features and 0xFFFFFFFFL).toString(16).uppercase()
        val high = (features ushr 32).toString(16).uppercase()
        return "0x$low,0x$high"
    }
    const val AIRPLAY_FLAGS = "0x44"
    const val AIRPLAY_MODEL = "AppleTV3,2"

    fun buildAirPlayTxt(config: AirPlayAdvertiseConfig): Map<String, String> = linkedMapOf(
        "acl" to "0",
        "deviceid" to config.deviceId,
        "features" to featureTxt(config),
        "flags" to AIRPLAY_FLAGS,
        "model" to AIRPLAY_MODEL,
        "overscanned" to "0",
        "pi" to config.piUuid,
        "pk" to config.publicKeyHex,
        "rsf" to "0x0",
        "srcvers" to "220.68",
        "vv" to "2"
    )

    fun buildAirPlayServiceName(config: AirPlayAdvertiseConfig, attempt: Int = 0): String =
        buildInstanceName(config, "", attempt)

    fun buildRaopServiceName(config: AirPlayAdvertiseConfig, attempt: Int = 0): String =
        buildInstanceName(config, "${config.deviceId.replace(":", "").uppercase()}@", attempt)

    private fun buildInstanceName(config: AirPlayAdvertiseConfig, prefix: String, attempt: Int): String {
        val deviceSuffix = config.deviceId.replace(":", "").takeLast(6).uppercase()
        val suffix = if (attempt == 0) "" else " (TVPlayAir $deviceSuffix-$attempt)"
        // The service instance is a single DNS label with a 63-octet limit (RFC 6763).
        val byteLimit = 63 - prefix.toByteArray(Charsets.UTF_8).size - suffix.toByteArray(Charsets.UTF_8).size
        val name = ReceiverIdentityHelper.sanitizeServiceName(config.serviceName, byteLimit)
        return "$prefix$name$suffix"
    }

    fun buildRaopTxt(config: AirPlayAdvertiseConfig): Map<String, String> = linkedMapOf(
        "am" to AIRPLAY_MODEL,
        "ch" to "2",
        "cn" to "0,1,2,3", // PCM, ALAC, AAC-LC, AAC-ELD
        "da" to "true",
        "et" to "0,3,5",
        "ft" to featureTxt(config),
        "md" to "0,1,2",
        "pk" to config.publicKeyHex,
        "pw" to "false",
        "sf" to AIRPLAY_FLAGS,
        "sr" to "44100",
        "ss" to "16",
        "sv" to "false",
        "tp" to "UDP",
        "vn" to "65537",
        "vs" to "220.68",
        "vv" to "2"
    )
}

/**
 * Publishes _airplay._tcp (7000) and _raop._tcp (5000) via Android NsdManager
 * and holds Wi-Fi and multicast locks inside the :session process.
 */
class MdnsAdvertiser(
    context: Context,
    private val onAirPlayAvailability: (ReceiverAvailability) -> Unit
) {
    companion object {
        private const val TAG = "MdnsAdvertiser"
        private val retryDelaysMs = longArrayOf(500, 1_500, 4_000)
        private const val SLOW_RETRY_MS = 30_000L
        private const val VERIFY_TIMEOUT_MS = 10_000L
        private const val CHECK_INTERVAL_MS = 15 * 60_000L
        // Android needs about 1 s to check that nobody else on the network has the name.
        private const val REGISTER_TIMEOUT_MS = 5_000L
        private const val MAX_UNANSWERED = 3
        // Each address adds about 110 bytes to an answer that Android limits to 1500.
        private const val MANY_IPV6_ADDRESSES = 6

        internal fun overflowsSystemMdns(sdk: Int, ipv6Addresses: Int): Boolean =
            sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && ipv6Addresses >= MANY_IPV6_ADDRESSES

        private val escapedByte = Regex("""\\(\d{3})""")

        /** Some Android versions report a name with DNS escapes, such as "\032" for a space. */
        internal fun isSameInstance(a: String?, b: String?): Boolean =
            a != null && b != null && unescape(a).equals(unescape(b), ignoreCase = true)

        private fun unescape(name: String): String =
            escapedByte.replace(name) { it.groupValues[1].toInt().toChar().toString() }
    }

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? = appContext.getSystemService(NsdManager::class.java)
    private val wifiManager: WifiManager? = appContext.getSystemService(WifiManager::class.java)
    private val connectivityManager: ConnectivityManager? =
        appContext.getSystemService(ConnectivityManager::class.java)

    private val wifiLocks = mutableListOf<WifiManager.WifiLock>()
    private var multicastLock: WifiManager.MulticastLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private val advertisements = mutableMapOf<String, Advertisement>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null
    private var activeConfig: AirPlayAdvertiseConfig? = null
    private var link: LinkProperties? = null
    private var responder: MdnsResponder? = null
    private var responderAddress: Inet4Address? = null
    // Android does not announce on this network, or stopped doing it.
    private var systemMdnsFailed = false

    @Synchronized
    fun start(config: AirPlayAdvertiseConfig) {
        if (isSameMdnsAdvertisement(activeConfig, config)) return
        if (activeConfig != null) stop()
        activeConfig = config
        acquireLocks()
        registerAdvertisements(config)
        registerNetworkCallback()
    }

    @Synchronized
    fun stop() {
        activeConfig = null
        unregisterNetworkCallback()
        unregisterAdvertisements()
        releaseLocks()
    }

    /** Announces the receiver again. Open sessions are not affected. */
    @Synchronized
    fun refresh() {
        if (activeNetwork != null) reregister("screen on")
    }

    private fun reregister(reason: String) {
        val config = activeConfig ?: return
        Log.i(TAG, "Announcing AirPlay and RAOP again: $reason")
        unregisterAdvertisements()
        registerAdvertisements(config)
    }

    private fun registerAdvertisements(config: AirPlayAdvertiseConfig) {
        if (nsdManager == null) {
            onAirPlayAvailability(ReceiverAvailability.UNAVAILABLE)
            return
        }
        onAirPlayAvailability(ReceiverAvailability.STARTING)
        startResponder(config)
        registerService(
            serviceName = { attempt -> MdnsTxtRecords.buildAirPlayServiceName(config, attempt) },
            serviceType = MdnsTxtRecords.AIRPLAY_SERVICE_TYPE,
            port = config.airPlayPort,
            txt = MdnsTxtRecords.buildAirPlayTxt(config)
        )

        registerService(
            serviceName = { attempt -> MdnsTxtRecords.buildRaopServiceName(config, attempt) },
            serviceType = MdnsTxtRecords.RAOP_SERVICE_TYPE,
            port = config.raopPort,
            txt = MdnsTxtRecords.buildRaopTxt(config)
        )
    }

    private fun unregisterAdvertisements() {
        advertisements.values.forEach { it.stop() }
        advertisements.clear()
        responder?.stop()
        responder = null
        responderAddress = null
    }

    private fun ipv4Address(properties: LinkProperties?): Inet4Address? =
        properties?.linkAddresses?.firstNotNullOfOrNull { it.address as? Inet4Address }

    private fun needsResponder(properties: LinkProperties?): Boolean =
        properties?.interfaceName != null && ipv4Address(properties) != null &&
            (systemMdnsFailed || overflowsSystemMdns(
                Build.VERSION.SDK_INT, properties.linkAddresses.count { it.address is Inet6Address }
            ))

    /** Returns whether the app takes over the announcement. */
    private fun announceWithoutSystem(reason: String): Boolean {
        if (responder != null || systemMdnsFailed) return false
        // Phones cannot reach the TV through a mobile network.
        val capabilities = activeNetwork?.let { connectivityManager?.getNetworkCapabilities(it) }
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) != false) return false
        systemMdnsFailed = true
        if (!needsResponder(link)) return false
        reregister(reason)
        return true
    }

    private fun startResponder(config: AirPlayAdvertiseConfig) {
        val properties = link?.takeIf(::needsResponder) ?: return
        val address = ipv4Address(properties) ?: return
        Log.i(TAG, "Announcing without the system: ${properties.linkAddresses.size} addresses")
        responderAddress = address
        responder = MdnsResponder(
            services = listOf(
                MdnsService(
                    MdnsTxtRecords.buildAirPlayServiceName(config), MdnsTxtRecords.AIRPLAY_SERVICE_TYPE,
                    config.airPlayPort, MdnsTxtRecords.buildAirPlayTxt(config)
                ),
                MdnsService(
                    MdnsTxtRecords.buildRaopServiceName(config), MdnsTxtRecords.RAOP_SERVICE_TYPE,
                    config.raopPort, MdnsTxtRecords.buildRaopTxt(config)
                )
            ),
            hostName = "tvplayair-" + config.deviceId.filter(Char::isLetterOrDigit).lowercase(),
            address = address,
            interfaceName = checkNotNull(properties.interfaceName)
        ).apply { start() }
    }

    private fun registerNetworkCallback() {
        val cm = connectivityManager ?: return
        if (networkCallback != null) return
        activeNetwork = cm.activeNetwork
        link = null
        systemMdnsFailed = false
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(this@MdnsAdvertiser) {
                    if (networkCallback !== this) return
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=network event=default_available handle=${network.networkHandle}")
                    if (activeNetwork == network) return
                    activeNetwork = network
                    link = null
                    systemMdnsFailed = false
                    // Android announces a pending service on each network that appears. Removing it while
                    // it does can make Android forget the service that replaces it.
                    if (responder == null && advertisements.isNotEmpty() &&
                        advertisements.values.all { it.isPending }
                    ) {
                        Log.i(TAG, "Android is already announcing on the new network")
                        advertisements.values.forEach { it.onNewNetwork() }
                    } else {
                        reregister("network change")
                    }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                synchronized(this@MdnsAdvertiser) {
                    if (networkCallback !== this) return
                    link = linkProperties
                    val changed = if (responder == null) needsResponder(linkProperties)
                    else ipv4Address(linkProperties) != responderAddress
                    if (changed) reregister("address change")
                }
            }

            override fun onLost(network: Network) {
                synchronized(this@MdnsAdvertiser) {
                    if (networkCallback !== this) return
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=network event=default_lost handle=${network.networkHandle}")
                    if (activeNetwork == network) {
                        activeNetwork = null
                        link = null
                        unregisterAdvertisements()
                        onAirPlayAvailability(ReceiverAvailability.NETWORK_UNAVAILABLE)
                    }
                }
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure {
            Log.w(TAG, "Could not register network callback for mDNS recovery", it)
        }
    }

    private fun unregisterNetworkCallback() {
        val cm = connectivityManager ?: return
        val callback = networkCallback ?: return
        networkCallback = null
        activeNetwork = null
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun isSameMdnsAdvertisement(
        a: AirPlayAdvertiseConfig?,
        b: AirPlayAdvertiseConfig
    ): Boolean = a != null &&
        a.serviceName == b.serviceName &&
        a.deviceId == b.deviceId &&
        a.airPlayPort == b.airPlayPort &&
        a.raopPort == b.raopPort &&
        a.hevcEnabled == b.hevcEnabled &&
        a.mirroringEnabled == b.mirroringEnabled &&
        a.piUuid == b.piUuid &&
        a.publicKeyHex == b.publicKeyHex

    private fun registerService(
        serviceName: (Int) -> String,
        serviceType: String,
        port: Int,
        txt: Map<String, String>
    ) {
        val manager = nsdManager ?: return
        val advertisement = Advertisement(manager, serviceType, serviceName, port, txt)
        advertisements[serviceType] = advertisement
        advertisement.register()
    }

    private inner class Advertisement(
        private val manager: NsdManager,
        private val serviceType: String,
        private val serviceName: (Int) -> String,
        private val port: Int,
        private val txt: Map<String, String>
    ) {
        private var listener: NsdManager.RegistrationListener? = null
        private var failures = 0
        private var verification: NsdManager.DiscoveryListener? = null
        private var registeredName: String? = null
        private var announcedAgain = false
        private var wasSeen = false
        private var registerTimeoutMs = REGISTER_TIMEOUT_MS
        private var unanswered = 0

        /** Android has the service and has not said yet whether it is on the network. */
        var isPending = false
            private set
        private val isAirPlay = serviceType == MdnsTxtRecords.AIRPLAY_SERVICE_TYPE
        private val retry = Runnable {
            synchronized(this@MdnsAdvertiser) {
                if (advertisements[serviceType] === this) register()
            }
        }
        private val verifyTimeout = Runnable {
            synchronized(this@MdnsAdvertiser) {
                if (advertisements[serviceType] === this && verification != null) onNotSeen()
            }
        }

        /** Android can forget a service hours later without saying so. */
        private val periodicCheck = Runnable {
            synchronized(this@MdnsAdvertiser) {
                if (advertisements[serviceType] === this && responder == null && !isPending) verify(registeredName)
            }
        }

        private val registerTimeout = Runnable {
            synchronized(this@MdnsAdvertiser) {
                if (advertisements[serviceType] !== this || !isPending) return@synchronized
                unanswered++
                // An answer about the other service proves that this network takes them.
                val otherAnswered = advertisements.values.any { it !== this && !it.isPending }
                if (unanswered >= (if (otherAnswered) 2 else MAX_UNANSWERED) &&
                    announceWithoutSystem("the system does not answer")
                ) return@synchronized
                Log.w(TAG, "Android does not answer about $serviceType; registering it again")
                stop()
                // Without a network that takes services there is no answer either.
                registerTimeoutMs = minOf(registerTimeoutMs * 2, SLOW_RETRY_MS)
                register()
            }
        }

        fun onNewNetwork() {
            unanswered = 0
            registerTimeoutMs = REGISTER_TIMEOUT_MS
            awaitRegistration()
        }

        private fun awaitRegistration() {
            handler.removeCallbacks(registerTimeout)
            handler.postDelayed(registerTimeout, registerTimeoutMs)
        }

        private fun registrationAnswered() {
            isPending = false
            handler.removeCallbacks(registerTimeout)
        }

        fun register() {
            if (responder != null) {
                if (isAirPlay) onAirPlayAvailability(ReceiverAvailability.AVAILABLE)
                verify(serviceName(0))
                return
            }
            val info = NsdServiceInfo().apply {
                this.serviceName = this@Advertisement.serviceName(minOf(failures, retryDelaysMs.size))
                this.serviceType = this@Advertisement.serviceType
                this.port = this@Advertisement.port
                txt.forEach { (key, value) -> setAttribute(key, value) }
            }
            val attempt = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    synchronized(this@MdnsAdvertiser) {
                        if (listener === this) {
                            registrationAnswered()
                            unanswered = 0
                            Log.i(TAG, "Registered $serviceType as ${serviceInfo.serviceName}:${info.port}")
                            if (isAirPlay) onAirPlayAvailability(ReceiverAvailability.AVAILABLE)
                            verify(serviceInfo.serviceName)
                        }
                    }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(this@MdnsAdvertiser) {
                        if (listener !== this) return
                        Log.w(TAG, "Failed to register $serviceType (code=$errorCode)")
                        scheduleRetry()
                    }
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    synchronized(this@MdnsAdvertiser) {
                        // stop() clears the listener first, so this removal was not requested.
                        if (listener !== this) return
                        Log.w(TAG, "The system removed $serviceType")
                        scheduleRetry()
                    }
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Failed to unregister $serviceType (code=$errorCode)")
                }
            }
            listener = attempt
            isPending = true
            awaitRegistration()
            try {
                manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, attempt)
            } catch (error: RuntimeException) {
                Log.w(TAG, "Exception registering $serviceType", error)
                scheduleRetry()
            }
        }

        /** Android can report a registration that never reaches the network, so look for it there. */
        private fun verify(name: String?) {
            stopVerification()
            registeredName = name
            val search = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(type: String) = Unit
                override fun onDiscoveryStopped(type: String) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                override fun onStopDiscoveryFailed(type: String, errorCode: Int) = Unit

                override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                    synchronized(this@MdnsAdvertiser) {
                        if (verification !== this) return
                        Log.w(TAG, "Could not check $serviceType on the network (code=$errorCode)")
                        handler.removeCallbacks(verifyTimeout)
                        verification = null
                        if (wasSeen) handler.postDelayed(periodicCheck, CHECK_INTERVAL_MS)
                    }
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    synchronized(this@MdnsAdvertiser) {
                        if (verification !== this || !isSameInstance(serviceInfo.serviceName, name)) return
                        Log.i(TAG, "Confirmed $serviceType on the network")
                        stopVerification()
                        wasSeen = true
                        announcedAgain = false
                        handler.postDelayed(periodicCheck, CHECK_INTERVAL_MS)
                    }
                }
            }
            verification = search
            runCatching { manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, search) }
                .onSuccess { handler.postDelayed(verifyTimeout, VERIFY_TIMEOUT_MS) }
                .onFailure {
                    Log.w(TAG, "Could not check $serviceType on the network", it)
                    verification = null
                    if (wasSeen) handler.postDelayed(periodicCheck, CHECK_INTERVAL_MS)
                }
        }

        /**
         * Announces once more. Some devices never see their own services, so a second miss keeps
         * the registration: removing it again could hide a receiver that phones do see. A device that
         * did see them has a system that no longer announces, so the app does it instead.
         */
        private fun onNotSeen() {
            stopVerification()
            if (announcedAgain && wasSeen && announceWithoutSystem("the system stopped announcing")) return
            if (announcedAgain) {
                Log.w(TAG, "$serviceType is registered, but this device does not see it")
                return
            }
            announcedAgain = true
            if (responder != null) return // It keeps answering by itself.
            Log.w(TAG, "$serviceType is registered but not visible; announcing it again")
            stop()
            register()
        }

        private fun stopVerification() {
            handler.removeCallbacks(verifyTimeout)
            handler.removeCallbacks(periodicCheck)
            val search = verification ?: return
            verification = null
            runCatching { manager.stopServiceDiscovery(search) }
        }

        private fun scheduleRetry() {
            registrationAnswered()
            stopVerification()
            listener = null
            val delayMs = retryDelaysMs.getOrNull(failures++)
            if (delayMs == null) {
                Log.e(TAG, "$serviceType is not registered yet; retrying slowly")
                if (isAirPlay) onAirPlayAvailability(ReceiverAvailability.UNAVAILABLE)
            }
            handler.postDelayed(retry, delayMs ?: SLOW_RETRY_MS)
        }

        fun stop() {
            handler.removeCallbacks(retry)
            registrationAnswered()
            stopVerification()
            val attempt = listener ?: return
            listener = null
            runCatching { manager.unregisterService(attempt) }
        }
    }

    private fun acquireLocks() {
        val wifi = wifiManager ?: return
        // The low-latency mode only works while the app is on screen. The high-performance mode keeps
        // Wi-Fi awake with the app minimized. Android 14 can replace it with the low-latency mode.
        @Suppress("DEPRECATION")
        val modes = if (Build.VERSION.SDK_INT >= 29) {
            intArrayOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        } else intArrayOf(WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        for (mode in modes) {
            runCatching {
                wifiLocks += wifi.createWifiLock(mode, "TVPlayAir:Session$mode").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onFailure { Log.w(TAG, "Could not acquire WifiLock mode=$mode", it) }
        }

        runCatching {
            multicastLock = wifi.createMulticastLock("TVPlayAir:Mdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Log.w(TAG, "Could not acquire MulticastLock", it) }
    }

    private fun releaseLocks() {
        wifiLocks.forEach { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLocks.clear()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }
}
