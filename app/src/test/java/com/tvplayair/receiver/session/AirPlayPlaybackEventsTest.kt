package com.tvplayair.receiver.session

import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Socket

class AirPlayPlaybackEventsTest {
    private val peerA = AirPlayPlaybackEvents.SessionKey("192.0.2.1", "session-a")
    private val peerB = AirPlayPlaybackEvents.SessionKey("192.0.2.2", "session-b")

    @Test
    fun switchingRoutesRetiresThePreviousTransportAndRejectsLateCommands() {
        val events = AirPlayPlaybackEvents()
        Socket().use { socket ->
            val previous = AirPlayPlaybackEvents.Channel(peerA, socket)
            events.attach(previous)
            var original = 0L
            events.start(peerA) { original = it }
            val reverseReady = events.reverseSignal(original)
            assertTrue(reverseReady?.isDone == true)

            var directRetired = false
            events.openMirror { directRetired = true }
            assertTrue(directRetired)
            assertNull(events.reverseSignal(original))
            assertFalse(events.sendFcupRequest("https://example.test/old.m3u8", 1))
            events.control(peerA, stop = true) { error("Retired direct route received a command") }
            val terminal = previous.events.poll()
            assertEquals(AirPlayPlaybackEvents.State.STOPPED, terminal?.state)
            assertTrue(terminal?.closeAfterDelivery == true)
            assertNull(previous.events.poll())
            assertFalse(events.start(peerA.copy(appleSessionId = null), explicit = false))
            assertFalse(events.start(peerB, explicit = false))

            var replacement = 0L
            val transition = mutableListOf<String>()
            assertTrue(events.start(peerA, onMirrorRetired = { transition += "close mirror" }) {
                transition += "start direct"
                replacement = it
            })
            assertEquals(listOf("close mirror", "start direct"), transition)
            events.finishMirror { error("Late mirror end cleared the new route") }
            assertTrue(replacement > original)
            assertEquals(replacement, events.withPlayback(replacement) { replacement })
        }
    }

    @Test
    fun closingMirrorDoesNotAllowAStaleAuxiliaryRequestToRestartVideo() {
        val events = AirPlayPlaybackEvents()
        events.start(peerA)
        events.openMirror {}
        var ends = 0
        events.finishMirror { ends++ }
        events.finishMirror { ends++ }
        assertEquals(1, ends)
        assertFalse(events.start(peerA, explicit = false))
        assertTrue(events.start(peerA))
    }

    @Test
    fun rejectsCommandsFromAnotherSession() {
        val events = AirPlayPlaybackEvents()
        events.start(peerA)
        var dispatched = 0
        events.control(peerB, stop = true) { dispatched++ }
        events.control(peerA) { dispatched++ }
        assertEquals(1, dispatched)
    }

    @Test
    fun stopPreventsLaterCommandsUntilNewPlayback() {
        val events = AirPlayPlaybackEvents()
        events.start(peerA)
        var dispatched = 0
        events.control(peerA, stop = true) { dispatched++ }
        events.control(peerA) { dispatched++ }
        assertEquals(1, dispatched)
        events.start(peerA)
        events.control(peerA) { dispatched++ }
        assertEquals(2, dispatched)
    }


    @Test
    fun controlsCarryCurrentPlaybackIdentityAcrossTransitions() {
        val events = AirPlayPlaybackEvents()
        var first = 0L
        var second = 0L
        events.start(peerA) { first = it }
        val dispatched = mutableListOf<Long>()
        events.control(peerA) { id -> dispatched.add(id) }
        events.start(peerA) { second = it }
        events.control(peerA) { id -> dispatched.add(id) }
        events.control(peerB, stop = true) { id -> dispatched.add(id) }
        assertEquals(listOf(first, second), dispatched)
    }


    @Test
    fun stopForPreviousSessionCannotStopReplacement() {
        val events = AirPlayPlaybackEvents()
        var first = 0L
        var second = 0L
        events.start(peerA) { first = it }
        events.start(peerB) { second = it }
        val stopped = mutableListOf<Long>()
        events.control(peerA, stop = true) { id -> stopped.add(id) }
        events.control(peerB) { id -> stopped.add(id) }
        assertEquals(listOf(second), stopped)
        events.control(peerB, stop = true) { id -> stopped.add(id) }
        assertEquals(listOf(second, second), stopped)
        events.control(peerB) { id -> stopped.add(id) }
        assertEquals(listOf(second, second), stopped)
    }

    @Test
    fun samePeerNewPlaybackReceivesNewCommandIdentity() {
        val events = AirPlayPlaybackEvents()
        var oldId = 0L
        var currentId = 0L
        events.start(peerA) { oldId = it }
        events.start(peerA) { currentId = it }
        val ids = mutableListOf<Long>()
        events.control(peerA) { id -> ids.add(id) }
        assertEquals(listOf(currentId), ids)
        org.junit.Assert.assertNotEquals(oldId, currentId)
    }

    @Test
    fun staleTelemetryNeverUpdatesActivePlayback() {
        val events = AirPlayPlaybackEvents()
        var oldId = 0L
        var newId = 0L
        events.start(peerA) { oldId = it }
        events.start(peerA) { newId = it }
        val telemetry = DirectPlaybackTelemetry(
            durationSec = 30.0, positionSec = 2.0, rate = 1f,
            isPlaying = true, isBuffering = false
        )
        var accepted = 0
        events.update(oldId, telemetry) { accepted++ }
        events.update(newId, telemetry) { accepted++ }
        assertEquals(1, accepted)
    }

    @Test
    fun repeatedTransitionsDoNotAcceptPreviousPlaybackTelemetry() {
        val events = AirPlayPlaybackEvents()
        var previous = 0L
        repeat(100) {
            var current = 0L
            events.start(if (it % 2 == 0) peerA else peerB) { current = it }
            val telemetry = DirectPlaybackTelemetry(
                durationSec = 30.0, positionSec = 0.0, rate = 1f,
                isPlaying = true, isBuffering = false
            )
            var accepted = 0
            if (previous != 0L) events.update(previous, telemetry) { accepted++ }
            events.update(current, telemetry) { accepted++ }
            assertEquals(1, accepted)
            previous = current
        }
    }

    @Test
    fun reverseSignalOnlyWakesForTheActiveSessionAndIsRearmedAfterDisconnect() {
        val events = AirPlayPlaybackEvents()
        val channels = listOf(peerA, peerB).map { AirPlayPlaybackEvents.Channel(it, Socket()) }
        try {
            var id = 0L
            events.start(peerA) { id = it }
            val initialSignal = events.reverseSignal(id)!!
            assertFalse(initialSignal.isDone)

            events.attach(channels[1])
            assertFalse(initialSignal.isDone)
            events.attach(channels[0])
            assertTrue(initialSignal.isDone)

            events.detach(channels[0])
            val nextSignal = events.reverseSignal(id)!!
            assertFalse(nextSignal.isDone)
            events.start(peerB)
            assertTrue(nextSignal.isCancelled)
            assertNull(events.reverseSignal(id))
        } finally {
            events.clear()
            channels.forEach { it.close() }
        }
    }

    @Test
    fun receiverFinishOnlyStopsTheMatchingVideoAndRejectsLaterTelemetry() {
        val events = AirPlayPlaybackEvents()
        val key = AirPlayPlaybackEvents.SessionKey("peer", "session")
        Socket().use { socket ->
            val channel = AirPlayPlaybackEvents.Channel(key, socket)
            events.attach(channel)
            var priorId = 0L
            var currentId = 0L
            events.start(key) { priorId = it }
            events.start(key) { currentId = it }
            channel.events.clear()

            events.finish(priorId)
            assertTrue(channel.events.isEmpty())
            events.finish(currentId)
            events.update(currentId, DirectPlaybackTelemetry(10.0, 2.0, 1f, true, false))
            assertEquals(listOf(AirPlayPlaybackEvents.State.STOPPED), channel.events.map { it.state })
        }
    }

    @Test
    fun musicRetiresTheVideoAndItsAppCannotReturnByItself() {
        val events = AirPlayPlaybackEvents()
        val youtube = AirPlayPlaybackEvents.SessionKey("phone", "youtube")
        var id = 0L
        var retired = 0L
        events.start(youtube) { id = it }
        events.yieldToAudio(id - 1) { retired = it }
        assertEquals(0L, retired)

        events.yieldToAudio(id) { retired = it }
        assertEquals(id, retired)
        assertNull(events.playingId())
        assertFalse(events.start(youtube, explicit = false))
        assertTrue(events.start(youtube))
    }

    @Test
    fun aBackgroundAppCannotReplaceTheCurrentVideoWithoutPlay() {
        val events = AirPlayPlaybackEvents()
        val youtube = AirPlayPlaybackEvents.SessionKey("phone", "youtube")
        val other = AirPlayPlaybackEvents.SessionKey("phone", "other")
        var current = 0L
        events.start(youtube)
        events.start(other) { current = it }

        assertFalse(events.start(youtube, explicit = false))
        assertFalse(events.start(AirPlayPlaybackEvents.SessionKey("phone", "third"), explicit = false))
        assertEquals(current, events.playingId())
        // The app on screen can still advance its own playlist.
        assertTrue(events.start(other, explicit = false))

        events.finish(events.playingId()!!)
        assertFalse(events.start(youtube, explicit = false))
    }

    @Test
    fun controlStaysOpenWhileTheSenderKeepsItsReverseChannel() {
        val events = AirPlayPlaybackEvents()
        Socket().use { socket ->
            val channel = AirPlayPlaybackEvents.Channel(AirPlayPlaybackEvents.SessionKey("phone", "app"), socket)
            assertFalse(events.isSessionOpenFor("phone"))
            events.attach(channel)
            assertTrue(events.isSessionOpenFor("phone"))
            assertFalse(events.isSessionOpenFor("tablet"))
            events.detach(channel)
            assertFalse(events.isSessionOpenFor("phone"))
        }
    }

    @Test
    fun onlyTheAppThatOwnsTheTvMayControlIt() {
        val events = AirPlayPlaybackEvents()
        val youtube = AirPlayPlaybackEvents.SessionKey("phone", "youtube")
        val safari = AirPlayPlaybackEvents.SessionKey("phone", "safari")
        assertTrue(events.mayControl(youtube))
        events.start(youtube)
        events.start(safari)

        assertTrue(events.mayControl(safari))
        assertTrue(events.mayControl(AirPlayPlaybackEvents.SessionKey("phone", null)))
        assertFalse(events.mayControl(youtube))
        events.finish(events.playingId()!!)
        assertTrue(events.mayControl(youtube))
    }

    @Test
    fun theSenderLearnsThatAnItemPlayedToItsEnd() {
        val events = AirPlayPlaybackEvents()
        val key = AirPlayPlaybackEvents.SessionKey("peer", "session")
        Socket().use { socket ->
            val channel = AirPlayPlaybackEvents.Channel(key, socket)
            events.attach(channel)
            var id = 0L
            events.start(key, uuid = "ITEM-1") { id = it }
            channel.events.clear()
            events.finish(id, endedNaturally = true)
            val sent = channel.events.map { String(it.request("session")) }
            val names = sent.map { Regex("<key>(?:state|type)</key><string>(\\w+)<").find(it)!!.groupValues[1] }
            assertEquals(
                listOf("loading", "itemPlayedToEnd", "stopped", "itemRemoved", "currentItemChanged", "stopped"), names
            )
            assertTrue(sent[1].contains("<key>uuid</key><string>ITEM-1</string>"))
            assertTrue(sent[2].contains("<key>reason</key><string>ended</string>"))
            assertTrue(sent[3].contains("<key>sessionID</key><string>session</string>"))
            assertFalse(sent[5].contains("<key>reason</key>"))
        }
    }

    @Test
    fun eventsDescribeTheirItem() {
        val events = AirPlayPlaybackEvents()
        val key = AirPlayPlaybackEvents.SessionKey("peer", "session")
        val telemetry = DirectPlaybackTelemetry(10.0, 2.0, 1f, true, false)
        Socket().use { socket ->
            val channel = AirPlayPlaybackEvents.Channel(key, socket)
            events.attach(channel)
            events.start(key, uuid = "ITEM-1") { events.update(it, telemetry) }
            assertTrue(channel.events.all { String(it.request(null)).contains("ITEM-1") })
            channel.events.clear()
            var id = 0L
            assertTrue(events.start(key, explicit = false, uuid = "ITEM-2") { id = it })
            events.update(id, telemetry)
            val sent = channel.events.map { String(it.request(null)) }
            assertTrue(sent.all { it.contains("<key>uuid</key><string>ITEM-2</string>") })
            assertTrue(sent.last().contains("<key>duration</key><real>10.000</real>"))
        }
    }

    @Test
    fun anEndedItemStaysAtItsEnd() {
        val info = AirPlayPlaybackInfoFormatter.formatPlist(
            AirPlayPlaybackInfoFormatter.ended(DirectPlaybackTelemetry(10.0, 9.6, 0f, false, false))
        )
        assertTrue(info.contains("<key>position</key><real>10.000</real>"))
        assertTrue(info.contains("<key>rate</key><real>1.000</real>"))
        assertTrue(info.contains("<key>readyToPlay</key><true/>"))
    }

    @Test
    fun replacingTheOnlyCompatibleReverseChannelRequiresANewSignal() {
        val events = AirPlayPlaybackEvents()
        var id = 0L
        events.start(peerA) { id = it }
        Socket().use { first ->
            Socket().use { other ->
                events.attach(AirPlayPlaybackEvents.Channel(peerA.copy(appleSessionId = null), first))
                assertTrue(requireNotNull(events.reverseSignal(id)).isDone)
                events.attach(AirPlayPlaybackEvents.Channel(peerB, other))
                val waiting = requireNotNull(events.reverseSignal(id))
                assertFalse(waiting.isDone)
                val timeout = runCatching {
                    events.withReverse(id, System.nanoTime()) { error("Wrong channel") }
                }
                assertTrue(timeout.exceptionOrNull() is java.util.concurrent.TimeoutException)
                Socket().use { replacement ->
                    events.attach(AirPlayPlaybackEvents.Channel(peerA, replacement))
                    assertTrue(waiting.isDone)
                    val sent = events.withReverse(id, System.nanoTime() + 1_000_000_000L) {
                        events.sendFcupRequest("https://example.test/new.m3u8", 7)
                    }
                    assertTrue(sent == true)
                    events.start(peerB)
                    assertNull(events.withReverse<Unit>(id, System.nanoTime()) { error("Retired video") })
                }
            }
        }
    }
}
