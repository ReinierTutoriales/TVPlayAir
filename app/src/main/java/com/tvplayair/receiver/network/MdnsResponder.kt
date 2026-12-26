package com.tvplayair.receiver.network

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer

internal data class MdnsService(
    val name: String,
    val type: String, // Such as "_airplay._tcp."
    val port: Int,
    val txt: Map<String, String>
)

/** Builds the mDNS packets (RFC 6762 and RFC 6763) of [services] with one IPv4 address. */
internal class MdnsRecords(
    private val services: List<MdnsService>,
    hostName: String,
    private val address: ByteArray
) {
    companion object {
        const val TYPE_A = 1
        const val TYPE_PTR = 12
        const val TYPE_TXT = 16
        const val TYPE_SRV = 33
        private const val TYPE_ANY = 255
        private const val CLASS_IN = 1
        private const val TOP_BIT = 0x8000 // Cache flush in an answer, unicast reply in a question.
        private const val HOST_TTL = 120
        private const val SERVICE_TTL = 4_500
        private const val MAX_NAME_JUMPS = 16
        private val serviceList = listOf("_services", "_dns-sd", "_udp", "local")
    }

    private class Record(val name: List<String>, val type: Int, val ttl: Int, val data: ByteArray)
    private class Question(val name: List<String>, val type: Int)

    private val host = listOf(hostName, "local")
    private val hostRecord = Record(host, TYPE_A, HOST_TTL, address)

    private fun typeName(service: MdnsService) = service.type.trim('.').split('.') + "local"
    private fun pointer(service: MdnsService) = Record(
        typeName(service), TYPE_PTR, SERVICE_TTL, encodeName(listOf(service.name) + typeName(service))
    )
    private fun location(service: MdnsService) = Record(
        listOf(service.name) + typeName(service), TYPE_SRV, HOST_TTL,
        ByteBuffer.allocate(6).putShort(0).putShort(0).putShort(service.port.toShort()).array() + encodeName(host)
    )
    private fun text(service: MdnsService) = Record(
        listOf(service.name) + typeName(service), TYPE_TXT, SERVICE_TTL,
        ByteArrayOutputStream().apply {
            for ((key, value) in service.txt) {
                val entry = "$key=$value".toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 255)) }
                write(entry.size)
                write(entry)
            }
            if (size() == 0) write(0)
        }.toByteArray()
    )

    /** One packet for each service. With [leaving], the phones remove it at once. */
    fun announcements(leaving: Boolean = false): List<ByteArray> = services.map { service ->
        encode(listOf(pointer(service), location(service), text(service), hostRecord), leaving = leaving)
    }

    class Reply(val packets: List<ByteArray>, val unicast: Boolean)

    /** Returns null when [query] does not ask for this receiver. */
    fun reply(query: ByteArray): Reply? = runCatching {
        val buffer = ByteBuffer.wrap(query)
        val id = buffer.short.toInt()
        if (buffer.short.toInt() and 0x8000 != 0) return null
        val questionCount = buffer.short.toInt() and 0xFFFF
        val knownCount = buffer.short.toInt() and 0xFFFF
        buffer.position(12)
        var unicast = false
        val questions = List(questionCount) {
            val name = readName(buffer)
            val type = buffer.short.toInt() and 0xFFFF
            if (buffer.short.toInt() and TOP_BIT != 0) unicast = true
            Question(name, type)
        }
        // A phone lists the services that it already knows, so that nobody repeats them.
        val known = List(knownCount) {
            val name = readName(buffer)
            val type = buffer.short.toInt() and 0xFFFF
            buffer.short
            val ttl = buffer.int
            val end = (buffer.short.toInt() and 0xFFFF) + buffer.position()
            val target = if (type == TYPE_PTR && ttl >= SERVICE_TTL / 2) readName(buffer) else null
            buffer.position(end)
            name to target
        }
        val packets = services.mapNotNull { service ->
            val answers = questions.flatMap { answersTo(it, service) }.distinctBy { it.type to it.name }.filterNot { record ->
                record.type == TYPE_PTR && known.any { (name, target) ->
                    isSame(name, record.name) && target != null && isSame(target, listOf(service.name) + typeName(service))
                }
            }
            if (answers.isEmpty()) return@mapNotNull null
            val extra = listOf(location(service), text(service), hostRecord)
                .filterNot { record -> answers.any { it.type == record.type } }
            encode(answers, extra, id)
        }
        if (packets.isEmpty()) null else Reply(packets, unicast)
    }.getOrNull()

    private fun answersTo(question: Question, service: MdnsService): List<Record> {
        fun asks(type: Int) = question.type == type || question.type == TYPE_ANY
        return when {
            isSame(question.name, typeName(service)) && asks(TYPE_PTR) -> listOf(pointer(service))
            isSame(question.name, listOf(service.name) + typeName(service)) ->
                listOf(location(service), text(service)).filter { asks(it.type) }
            isSame(question.name, host) && asks(TYPE_A) -> listOf(hostRecord)
            isSame(question.name, serviceList) && asks(TYPE_PTR) ->
                listOf(Record(serviceList, TYPE_PTR, SERVICE_TTL, encodeName(typeName(service))))
            else -> emptyList()
        }
    }

    private fun isSame(a: List<String>, b: List<String>) =
        a.size == b.size && a.indices.all { a[it].equals(b[it], ignoreCase = true) }

    private fun encode(
        answers: List<Record>, extra: List<Record> = emptyList(), id: Int = 0, leaving: Boolean = false
    ): ByteArray {
        val output = ByteArrayOutputStream()
        fun short(value: Int) {
            output.write(value shr 8)
            output.write(value)
        }
        intArrayOf(id, 0x8400, 0, answers.size, 0, extra.size).forEach(::short)
        for (record in answers + extra) {
            output.write(encodeName(record.name))
            short(record.type)
            // Other devices offer the same service type, so a pointer never replaces theirs.
            short(if (record.type == TYPE_PTR) CLASS_IN else CLASS_IN or TOP_BIT)
            val ttl = if (leaving) 0 else record.ttl
            short(ttl shr 16)
            short(ttl)
            short(record.data.size)
            output.write(record.data)
        }
        return output.toByteArray()
    }

    private fun encodeName(labels: List<String>): ByteArray = ByteArrayOutputStream().apply {
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 63)) }
            write(bytes.size)
            write(bytes)
        }
        write(0)
    }.toByteArray()

    private fun readName(buffer: ByteBuffer): List<String> {
        val labels = mutableListOf<String>()
        var end = -1
        var jumps = 0
        while (true) {
            val length = buffer.get().toInt() and 0xFF
            if (length == 0) break
            if (length and 0xC0 == 0xC0) {
                val target = (length and 0x3F shl 8) or (buffer.get().toInt() and 0xFF)
                if (end < 0) end = buffer.position()
                require(++jumps <= MAX_NAME_JUMPS)
                buffer.position(target)
            } else {
                require(length < 64)
                val bytes = ByteArray(length)
                buffer.get(bytes)
                labels += String(bytes, Charsets.UTF_8)
            }
        }
        if (end >= 0) buffer.position(end)
        return labels
    }
}

/**
 * Answers mDNS with the IPv4 address only.
 *
 * Since Android 14, the system puts every IPv6 address of the network in each answer and sends
 * nothing above 1500 bytes, so a TV with many addresses disappears from the phones.
 */
internal class MdnsResponder(
    services: List<MdnsService>,
    hostName: String,
    private val address: Inet4Address,
    private val interfaceName: String
) {
    private companion object {
        const val TAG = "MdnsResponder"
        const val PORT = 5353
        const val WAKE_MS = 250
        const val RETRY_MS = 2_000L
        // The last packet of the previous announcement must not remove this one.
        val announceAtMs = longArrayOf(500, 1_500, 3_500)
    }

    private val records = MdnsRecords(services, hostName, address.address)
    private val group = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte())), PORT)
    @Volatile
    private var running = true

    fun start() {
        Thread({
            while (running) {
                try {
                    serve()
                } catch (error: IOException) {
                    Log.w(TAG, "mDNS stopped on $interfaceName", error)
                    if (running) runCatching { Thread.sleep(RETRY_MS) }
                }
            }
        }, "TVPlayAir-Mdns").apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
    }

    private fun serve() {
        val link = NetworkInterface.getByName(interfaceName) ?: throw IOException("No interface $interfaceName")
        MulticastSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(PORT))
            socket.networkInterface = link
            socket.timeToLive = 255
            socket.soTimeout = WAKE_MS
            socket.joinGroup(InetSocketAddress(group.address, 0), link)
            fun send(packets: List<ByteArray>, target: InetSocketAddress) =
                packets.forEach { socket.send(DatagramPacket(it, it.size, target)) }

            val startedNs = System.nanoTime()
            var announced = 0
            val packet = DatagramPacket(ByteArray(9_000), 9_000)
            while (running) {
                if (announced < announceAtMs.size &&
                    (System.nanoTime() - startedNs) / 1_000_000L >= announceAtMs[announced]
                ) {
                    send(records.announcements(), group)
                    announced++
                }
                packet.length = packet.data.size
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val reply = records.reply(packet.data.copyOf(packet.length)) ?: continue
                val sender = InetSocketAddress(packet.address, packet.port)
                if (reply.unicast || packet.port != PORT) send(reply.packets, sender)
                if (packet.port == PORT) send(reply.packets, group)
            }
            send(records.announcements(leaving = true), group)
        }
    }
}
