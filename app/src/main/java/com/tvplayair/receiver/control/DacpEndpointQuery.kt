package com.tvplayair.receiver.control

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

/**
 * Asks the sender itself for the port of its remote control service.
 * Android's NSD can miss the service, resolves one name at a time and depends on multicast.
 */
internal object DacpEndpointQuery {
    private const val MDNS_PORT = 5353
    private const val TYPE_PTR = 12
    private const val TYPE_SRV = 33
    // The top bit asks for a unicast reply (RFC 6762, section 5.4).
    private const val CLASS_IN_UNICAST = 0x8001
    private const val MAX_NAME_JUMPS = 16
    private val serviceLabels = listOf("_dacp", "_tcp", "local")

    /** Blocks for up to [timeoutMs]. Only a reply from [sender] counts. */
    fun findPort(
        sender: InetAddress, serviceName: String, timeoutMs: Int = 1_000, port: Int = MDNS_PORT
    ): Int? {
        val query = buildQuery(serviceName)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        return try {
            DatagramSocket().use { socket ->
                socket.send(DatagramPacket(query, query.size, sender, port))
                val packet = DatagramPacket(ByteArray(9_000), 9_000)
                while (true) {
                    val leftMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                    if (leftMs <= 0) break
                    socket.soTimeout = leftMs
                    packet.length = packet.data.size
                    socket.receive(packet)
                    if (packet.address != sender) continue
                    parsePort(packet.data.copyOf(packet.length), serviceName)?.let { return it }
                }
                null
            }
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    fun buildQuery(serviceName: String): ByteArray {
        val questions = listOf(
            (listOf(serviceName) + serviceLabels) to TYPE_SRV,
            // A sender can format its identifier differently in the name. It lists its services here.
            serviceLabels to TYPE_PTR
        )
        val output = ByteArrayOutputStream()
        fun short(value: Int) {
            output.write(value shr 8)
            output.write(value)
        }
        intArrayOf(0, 0, questions.size, 0, 0, 0).forEach(::short)
        for ((labels, type) in questions) {
            for (label in labels) {
                val bytes = label.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 63)) }
                output.write(bytes.size)
                output.write(bytes)
            }
            output.write(0)
            short(type)
            short(CLASS_IN_UNICAST)
        }
        return output.toByteArray()
    }

    fun parsePort(packet: ByteArray, serviceName: String): Int? = runCatching {
        val buffer = ByteBuffer.wrap(packet)
        val flags = buffer.getShort(2).toInt() and 0xFFFF
        if (flags and 0x8000 == 0) return null
        val questions = buffer.getShort(4).toInt() and 0xFFFF
        val records = (6..10 step 2).sumOf { buffer.getShort(it).toInt() and 0xFFFF }
        buffer.position(12)
        repeat(questions) {
            readName(buffer)
            buffer.position(buffer.position() + 4)
        }
        repeat(records) {
            val name = readName(buffer)
            val type = buffer.short.toInt() and 0xFFFF
            buffer.short
            val ttl = buffer.int
            val length = buffer.short.toInt() and 0xFFFF
            val next = buffer.position() + length
            if (type == TYPE_SRV && ttl != 0 && name.size == serviceLabels.size + 1 &&
                isSameDacpService(name.first(), serviceName) &&
                name.drop(1).map(String::lowercase) == serviceLabels
            ) {
                val port = buffer.getShort(buffer.position() + 4).toInt() and 0xFFFF
                if (port != 0) return port
            }
            buffer.position(next)
        }
        null
    }.getOrNull()

    private fun readName(buffer: ByteBuffer): List<String> {
        val labels = mutableListOf<String>()
        var end = -1
        var jumps = 0
        while (true) {
            val length = buffer.get().toInt() and 0xFF
            when {
                length == 0 -> break
                length and 0xC0 == 0xC0 -> {
                    val target = (length and 0x3F shl 8) or (buffer.get().toInt() and 0xFF)
                    if (end < 0) end = buffer.position()
                    require(++jumps <= MAX_NAME_JUMPS)
                    buffer.position(target)
                }
                else -> {
                    require(length < 64)
                    val bytes = ByteArray(length)
                    buffer.get(bytes)
                    labels += String(bytes, Charsets.UTF_8)
                }
            }
        }
        if (end >= 0) buffer.position(end)
        return labels
    }
}

/** Senders write the same hexadecimal identifier with or without its leading zeros. */
internal fun isSameDacpService(found: String, expected: String): Boolean {
    fun normalized(name: String) = name.uppercase(java.util.Locale.ROOT).let {
        val prefix = "ITUNES_CTRL_"
        if (it.startsWith(prefix)) prefix + it.removePrefix(prefix).trimStart('0') else it
    }
    return normalized(found) == normalized(expected)
}
