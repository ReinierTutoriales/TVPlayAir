package com.tvplayair.receiver.session

import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Holds the six events of an ended item next to the requests that already wait. */
internal const val EVENT_QUEUE_CAPACITY = 16

internal class AirPlayPlaybackEvents(
    private val onEventEvicted: (Event) -> Unit = {}
) {
    data class SessionKey(val peer: String, val appleSessionId: String?)

    enum class State(val value: String) {
        LOADING("loading"), PLAYING("playing"), PAUSED("paused"), STOPPED("stopped");

        companion object {
            fun from(telemetry: DirectPlaybackTelemetry): State = when {
                telemetry.isBuffering -> LOADING
                telemetry.isPlaying -> PLAYING
                telemetry.isReady -> PAUSED
                else -> STOPPED
            }
        }
    }

    data class Event(
        val state: State,
        val playbackId: Long,
        val customXmlBody: String? = null,
        val closeAfterDelivery: Boolean = false,
        val fcupRequestId: Int? = null,
        val endedNaturally: Boolean = false,
        val itemParams: String = ""
    ) {
        fun request(appleSessionId: String?): ByteArray {
            val body = (customXmlBody ?: """
                <?xml version="1.0" encoding="UTF-8"?>
                <plist version="1.0"><dict>
                <key>category</key><string>video</string>
                <key>sessionID</key><integer>$playbackId</integer>
                <key>state</key><string>${state.value}</string>
                ${if (endedNaturally) "<key>reason</key><string>ended</string>" else ""}
                $itemParams
                </dict></plist>
            """.trimIndent().lines().filter(String::isNotBlank).joinToString("\n")).toByteArray(StandardCharsets.UTF_8)
            val contentType = if (customXmlBody != null) {
                "text/x-apple-plist+xml"
            } else {
                "application/x-apple-plist"
            }
            val header = buildString {
                append("POST /event HTTP/1.1\r\n")
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                if (appleSessionId != null) {
                    append("X-Apple-Session-ID: ").append(appleSessionId).append("\r\n")
                }
                append("\r\n")
            }
            return header.toByteArray(StandardCharsets.US_ASCII) + body
        }
    }

    class Channel(val key: SessionKey, val socket: Socket) {
        val events = ArrayBlockingQueue<Event>(EVENT_QUEUE_CAPACITY)

        fun offer(event: Event, onEvicted: (Event) -> Unit = {}) {
            if (!events.offer(event)) {
                val evicted = events.poll()
                if (evicted != null) onEvicted(evicted)
                events.offer(event)
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private var channel: Channel? = null
    private var standbyChannel: Channel? = null
    private var activeSession: SessionKey? = null
    private var currentEvent: Event? = null
    private var playbackId = 0L
    private var itemUuid: String? = null
    private var stopRequested = false
    private var mirrorActive = false
    /** The sender app that lost the TV. Only an explicit /play may bring it back. */
    private var retiredDirectSession: SessionKey? = null
    private var reverseReady = CompletableFuture<Unit>()

    /** [onActive] runs if the current playback uses this [connection]. */
    @Synchronized
    fun attach(connection: Channel, onActive: () -> Unit = {}) {
        if (activeSession == connection.key) {
            channel?.close()
            channel = connection
            currentEvent?.let { connection.offer(it, onEventEvicted) }
        } else {
            standbyChannel?.close()
            standbyChannel = connection
        }
        // Before new requests can use this channel.
        if (activeReverse() === connection) onActive()
        if (activeReverse() != null) reverseReady.complete(Unit)
        else if (reverseReady.isDone) reverseReady = CompletableFuture()
    }

    @Synchronized
    fun detach(connection: Channel, onFallback: () -> Unit = {}) {
        val wasActive = activeReverse() === connection
        if (channel === connection) channel = null
        if (standbyChannel === connection) standbyChannel = null
        val remaining = activeReverse()
        if (remaining == null) {
            if (reverseReady.isDone) reverseReady = CompletableFuture()
        } else if (wasActive && !stopRequested) {
            // This channel connected before the failure, so attach cannot retry the lost requests.
            currentEvent?.let { remaining.offer(it, onEventEvicted) }
            onFallback()
        }
    }

    @Synchronized
    fun start(
        key: SessionKey,
        explicit: Boolean = true,
        uuid: String? = null,
        onMirrorRetired: () -> Unit = {},
        onStart: (Long) -> Unit = {}
    ): Boolean {
        val retired = retiredDirectSession
        val fromRetiredSession = retired != null && key.peer == retired.peer &&
            (key.appleSessionId == null || retired.appleSessionId == null || key == retired)
        if (!explicit && key != activeSession) {
            val anotherAppPlays = activeSession != null && !stopRequested
            if (mirrorActive || fromRetiredSession || anotherAppPlays) return false
        }
        if (fromRetiredSession) retiredDirectSession = null
        if (mirrorActive) {
            mirrorActive = false
            onMirrorRetired()
        }
        if (activeSession != key) {
            if (currentEvent?.state != State.STOPPED) publish(State.STOPPED)
            val previous = channel
            channel = standbyChannel?.takeIf { it.key == key }
            if (channel != null || standbyChannel == null) {
                // Keep the old channel long enough to deliver STOPPED and allow it to resume.
                standbyChannel = previous
            } else {
                previous?.close()
            }
            activeSession?.let { retiredDirectSession = it }
            activeSession = key
        }
        reverseReady.cancel(false)
        reverseReady = CompletableFuture()
        if (activeReverse() != null) reverseReady.complete(Unit)
        playbackId++
        itemUuid = uuid
        stopRequested = false
        currentEvent = null
        publish(State.LOADING)
        onStart(playbackId)
        return true
    }

    @Synchronized
    fun openMirror(onDirectRetired: (Long) -> Unit) {
        mirrorActive = true
        retireActive(onDirectRetired)
    }

    /** Audio from the sender replaced the video. */
    @Synchronized
    fun yieldToAudio(id: Long, onDirectRetired: (Long) -> Unit) {
        if (id == playbackId && !stopRequested) retireActive(onDirectRetired)
    }

    @Synchronized
    fun playingId(): Long? = playbackId.takeIf { activeSession != null && !stopRequested }

    private fun retireActive(onDirectRetired: (Long) -> Unit) {
        val active = activeSession ?: return
        retiredDirectSession = active
        val previousChannel = activeReverse()
        if (channel === previousChannel) channel = null
        if (standbyChannel === previousChannel) standbyChannel = null
        activeSession = null
        stopRequested = true
        currentEvent = null
        reverseReady.cancel(false)
        onDirectRetired(playbackId)
        previousChannel?.let {
            it.events.clear()
            it.offer(Event(State.STOPPED, playbackId, closeAfterDelivery = true))
        }
    }

    @Synchronized
    fun finishMirror(onEnded: () -> Unit) {
        if (!mirrorActive) return
        mirrorActive = false
        onEnded()
    }

    /** Another app of the same phone can keep asking after it lost the TV. */
    @Synchronized
    fun mayControl(key: SessionKey): Boolean {
        val active = activeSession?.takeUnless { stopRequested } ?: return true
        // Some senders omit the session header on controls. Preserve same-peer legacy control.
        return active.peer == key.peer && (key.appleSessionId == null || key == active)
    }

    @Synchronized
    fun control(key: SessionKey, stop: Boolean = false, dispatch: (Long) -> Unit) {
        if (activeSession == null || !mayControl(key)) return
        if (stopRequested) return
        if (stop) {
            stopRequested = true
            reverseReady.cancel(false)
            publish(State.STOPPED)
        }
        dispatch(playbackId)
    }

    @Synchronized
    fun update(id: Long, telemetry: DirectPlaybackTelemetry, onAccepted: () -> Unit = {}) {
        if (activeSession == null || id != playbackId || stopRequested) return
        onAccepted()
        publish(State.from(telemetry), telemetry)
    }

    @Synchronized
    fun finish(id: Long, endedNaturally: Boolean = false, onAccepted: () -> Unit = {}) {
        if (activeSession == null || id != playbackId || stopRequested) return
        stopRequested = true
        reverseReady.cancel(false)
        onAccepted()
        if (!endedNaturally) {
            publish(State.STOPPED)
            return
        }
        // Senders with a playlist only send the next item after this exact sequence.
        val stopped = Event(State.STOPPED, id, itemParams = itemParams(null))
        currentEvent = stopped
        val channel = activeReverse() ?: return
        listOf(
            Event(State.LOADING, id, itemParams = itemParams(null)),
            itemEvent(id, "itemPlayedToEnd"),
            stopped.copy(endedNaturally = true),
            itemEvent(id, "itemRemoved", appleSessionId = activeSession?.appleSessionId),
            itemEvent(id, "currentItemChanged", uuid = null),
            stopped
        ).forEach { channel.offer(it, onEventEvicted) }
    }

    /** [appleSessionId] replaces the number of the session, which itemRemoved needs. */
    private fun itemEvent(
        id: Long, type: String, uuid: String? = itemUuid, appleSessionId: String? = null
    ) = Event(
        State.STOPPED, id, customXmlBody = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0"><dict>
            <key>category</key><string>video</string>
            <key>sessionID</key>${appleSessionId?.let { "<string>${escapeXml(it)}</string>" } ?: "<integer>$id</integer>"}
            <key>type</key><string>$type</string>
            ${uuid?.let { "<key>uuid</key><string>$it</string>" }.orEmpty()}
            </dict></plist>
        """.trimIndent().lines().filter(String::isNotBlank).joinToString("\n")
    )

    private fun escapeXml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun itemParams(telemetry: DirectPlaybackTelemetry?): String {
        val uuid = itemUuid ?: return ""
        return buildString {
            append("<key>params</key><dict><key>uuid</key><string>").append(uuid).append("</string>")
            if (telemetry != null) append(AirPlayPlaybackInfoFormatter.itemEntries(telemetry))
            append("</dict>")
        }
    }

    private fun publish(state: State, telemetry: DirectPlaybackTelemetry? = null) {
        if (activeSession == null || currentEvent?.state == state) return
        val event = Event(state, playbackId, itemParams = itemParams(telemetry))
        currentEvent = event
        activeReverse()?.offer(event, onEventEvicted)
    }

    @Synchronized
    fun <T> withPlayback(id: Long, action: () -> T): T? =
        if (activeSession != null && playbackId == id && !stopRequested) action() else null

    @Synchronized
    fun isSessionOpenFor(peer: String): Boolean =
        (activeSession?.peer == peer && !stopRequested) ||
            channel?.key?.peer == peer || standbyChannel?.key?.peer == peer

    @Synchronized
    fun reverseSignal(id: Long): CompletableFuture<Unit>? = withPlayback(id) { reverseReady }

    /** Wait outside the monitor, then check the channel and enqueue under the same lock. */
    fun <T> withReverse(id: Long, deadlineNs: Long, enqueue: () -> T): T? {
        while (true) {
            val signal = synchronized(this) {
                val ready = reverseSignal(id) ?: return null
                if (activeReverse() != null) return enqueue()
                ready
            }
            signal.get(deadlineNs - System.nanoTime(), TimeUnit.NANOSECONDS)
        }
    }

    private fun activeReverse(): Channel? {
        val active = activeSession ?: return null
        return channel ?: standbyChannel?.takeIf {
            it.key.peer == active.peer &&
                (it.key.appleSessionId == null || active.appleSessionId == null)
        }
    }

    @Synchronized
    fun sendFcupRequest(url: String, requestId: Int): Boolean {
        val activeChannel = activeReverse() ?: return false
        val escapedUrl = url
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
        val sid = playbackId.coerceAtLeast(1L)
        val sessionUuid = activeChannel.key.appleSessionId ?: activeSession?.appleSessionId ?: "11111111-2222-3333-4444-555555555555"
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <plist version="1.0">
            <dict>
                <key>sessionID</key>
                <integer>1</integer>
                <key>type</key>
                <string>unhandledURLRequest</string>
                <key>request</key>
                <dict>
                    <key>FCUP_Response_ClientInfo</key>
                    <integer>1</integer>
                    <key>FCUP_Response_ClientRef</key>
                    <integer>40030004</integer>
                    <key>FCUP_Response_RequestID</key>
                    <integer>$requestId</integer>
                    <key>FCUP_Response_URL</key>
                    <string>$escapedUrl</string>
                    <key>sessionID</key>
                    <integer>1</integer>
                    <key>FCUP_Response_Headers</key>
                    <dict>
                        <key>X-Playback-Session-Id</key>
                        <string>$sessionUuid</string>
                        <key>User-Agent</key>
                        <string>AppleCoreMedia/1.0.0.11B554a (Apple TV; U; CPU OS 7_0_4 like Mac OS X; en_us)</string>
                    </dict>
                </dict>
            </dict>
            </plist>
        """.trimIndent()
        activeChannel.offer(
            Event(State.LOADING, sid, customXmlBody = xml, fcupRequestId = requestId),
            onEventEvicted
        )
        return true
    }

    @Synchronized
    fun clear() {
        channel?.close()
        channel = null
        standbyChannel?.close()
        standbyChannel = null
        activeSession = null
        currentEvent = null
        mirrorActive = false
        retiredDirectSession = null
        reverseReady.cancel(false)
        reverseReady = CompletableFuture()
    }
}
