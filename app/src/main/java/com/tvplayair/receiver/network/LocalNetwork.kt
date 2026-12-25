package com.tvplayair.receiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress

/** For example "Wi-Fi · 192.168.1.20", or null without a network. */
internal fun localNetworkText(context: Context): String? = runCatching {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val network = manager.activeNetwork ?: return null
    val capabilities = manager.getNetworkCapabilities(network) ?: return null
    localNetworkText(
        wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
        addresses = manager.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
    )
}.getOrNull()

internal fun localNetworkText(wifi: Boolean, ethernet: Boolean, addresses: List<InetAddress>): String? {
    val kind = if (wifi) "Wi-Fi" else if (ethernet) "Ethernet" else null
    val address = addresses.firstOrNull { it is Inet4Address }?.hostAddress
    return listOfNotNull(kind, address).joinToString(" · ").ifEmpty { null }
}
