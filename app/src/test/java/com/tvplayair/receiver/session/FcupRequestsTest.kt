package com.tvplayair.receiver.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FcupRequestsTest {
    @Test
    fun preservesSenderHttpFailureEvenIfItsBodyIsNotEmpty() {
        val requests = FcupRequests()
        requests.reset(1)
        val request = checkNotNull(requests.acquire(1, videoUrl) { true })
        assertTrue(requests.complete(request.id, videoUrl, "error body".toByteArray(), senderStatus = 404))
        val failure = runCatching { request.result.join() }.exceptionOrNull()
        assertEquals(404, (failure?.cause as? FcupRequests.SenderHttpError)?.status)
    }

    private val videoUrl = "mlhls://localhost/itag/602/mediadata.m3u8"
    private val audioUrl = "mlhls://localhost/itag/233/mediadata.m3u8"

    @Test
    fun outOfOrderAndDuplicateResponsesNeverCompleteAnotherRendition() {
        val requests = FcupRequests()
        requests.reset(1)
        val video = requests.acquire(1, videoUrl) { true }!!
        val audio = requests.acquire(1, audioUrl) { true }!!
        val audioPlaylist = byteArrayOf(1)
        val videoPlaylist = byteArrayOf(2)

        assertFalse(requests.complete(audio.id, videoUrl, audioPlaylist))
        assertTrue(requests.complete(audio.id, audioUrl, audioPlaylist))
        assertFalse(requests.complete(audio.id, audioUrl, audioPlaylist))
        assertFalse(video.result.isDone)
        assertArrayEquals(audioPlaylist, audio.result.join())
        assertTrue(requests.complete(video.id, videoUrl, videoPlaylist))
        assertArrayEquals(videoPlaylist, video.result.join())
    }

    @Test
    fun identifiedResponseWithoutDataFailsOnlyItsOwnRequest() {
        val requests = FcupRequests()
        requests.reset(1)
        val audio = requests.acquire(1, audioUrl) { true }!!
        val video = requests.acquire(1, videoUrl) { true }!!

        assertFalse(requests.complete(audio.id, videoUrl, null))
        assertSame(audio, requests.pending(audio.id))
        assertTrue(requests.complete(audio.id, audioUrl, null))
        assertNull(requests.pending(audio.id))
        val failure = runCatching { audio.result.join() }.exceptionOrNull()
        assertTrue(failure?.cause is FcupRequests.MissingResponseData)
        assertSame(video, requests.pending(video.id))

        val retry = requests.acquire(1, audioUrl) { true }!!
        assertNotEquals(audio.id, retry.id)
        assertFalse(requests.complete(audio.id, audioUrl, byteArrayOf(1)))
        assertFalse(retry.result.isDone)
        assertTrue(requests.complete(video.id, videoUrl, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), video.result.join())
    }

    @Test
    fun concurrentReadersShareARequestButLaterReloadGetsFreshPlaylist() {
        val requests = FcupRequests()
        requests.reset(1)
        val initial = requests.acquire(1, videoUrl) { true }!!
        assertSame(initial, requests.acquire(1, videoUrl) { error("Duplicate request") })
        requests.complete(initial.id, videoUrl, byteArrayOf(1))

        val reload = requests.acquire(1, videoUrl) { true }!!
        assertNotEquals(initial.id, reload.id)
        assertFalse(reload.result.isDone)
        requests.complete(reload.id, videoUrl, byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), reload.result.join())
    }

    @Test
    fun rejectedEnqueueDoesNotLeaveALoadWaitingForAnUnsentRequest() {
        val requests = FcupRequests()
        requests.reset(1)
        assertNull(requests.acquire(1, videoUrl) { false })
        val retry = requests.acquire(1, videoUrl) { true }!!
        assertTrue(requests.complete(retry.id, videoUrl, byteArrayOf(1)))
    }

    @Test
    fun reverseDeliveryStateIsSpecificToEachRequest() {
        val requests = FcupRequests()
        requests.reset(1)
        val audio = requests.acquire(1, audioUrl) { true }!!
        val video = requests.acquire(1, videoUrl) { true }!!
        assertEquals(FcupRequests.Delivery.QUEUED, audio.delivery)
        audio.markWritten()
        assertEquals(FcupRequests.Delivery.WRITTEN, audio.delivery)
        audio.markAcknowledged()
        assertEquals(FcupRequests.Delivery.ACKNOWLEDGED, audio.delivery)
        assertEquals(FcupRequests.Delivery.QUEUED, video.delivery)
    }

    @Test
    fun replacementAndTimeoutInvalidateOldRequests() {
        val requests = FcupRequests()
        requests.reset(1)
        val old = requests.acquire(1, videoUrl) { true }!!
        requests.reset(2)
        assertTrue(old.result.isCancelled)
        assertNull(requests.acquire(1, videoUrl) { error("Old playback requested data") })
        val timedOut = requests.acquire(2, videoUrl) { true }!!
        requests.cancel(timedOut)
        val retry = requests.acquire(2, videoUrl) { true }!!

        assertFalse(requests.complete(old.id, videoUrl, byteArrayOf(1)))
        assertFalse(requests.complete(timedOut.id, videoUrl, byteArrayOf(2)))
        assertFalse(retry.result.isDone)
        assertTrue(requests.complete(retry.id, videoUrl, byteArrayOf(3)))
    }

    @Test
    fun aLateResponseWithoutIdNeverCompletesTheSameUrlOfAnotherVideo() {
        val requests = FcupRequests()
        requests.reset(1)
        requests.acquire(1, videoUrl) { true }!!
        requests.reset(2)
        val next = requests.acquire(2, videoUrl) { true }!!

        val askedAgain = mutableListOf<Int>()
        assertFalse(requests.complete(null, videoUrl, byteArrayOf(1)) { askedAgain += it.id })
        assertFalse(next.result.isDone)
        // The answer could also have been the right one, so the sender gets the question again.
        assertEquals(listOf(next.id), askedAgain)
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), next.result.join())
    }

    @Test
    fun aLateErrorWithoutIdDoesNotFailAnotherVideo() {
        val requests = FcupRequests()
        requests.reset(1)
        val timedOut = requests.acquire(1, videoUrl) { true }!!
        requests.cancel(timedOut)
        requests.reset(2)
        val next = requests.acquire(2, videoUrl) { true }!!

        assertFalse(requests.complete(null, videoUrl, null, senderStatus = 404))
        assertFalse(next.result.isDone)
    }

    @Test
    fun anAnsweredOrUnsentRequestDoesNotDelayTheNextVideo() {
        val requests = FcupRequests()
        requests.reset(1)
        val answered = requests.acquire(1, videoUrl) { true }!!
        requests.complete(answered.id, videoUrl, byteArrayOf(1))
        val evicted = requests.acquire(1, videoUrl) { true }!!
        requests.fail(evicted.id, "evicted")
        requests.acquire(1, videoUrl) { false }
        val lateButIdentified = requests.acquire(1, videoUrl) { true }!!
        requests.reset(2)
        val next = requests.acquire(2, videoUrl) { true }!!

        assertFalse(requests.complete(lateButIdentified.id, videoUrl, byteArrayOf(2)))
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(3)))
        assertArrayEquals(byteArrayOf(3), next.result.join())
    }

    @Test
    fun aReaderThatGivesUpDoesNotInterruptTheOthers() {
        val requests = FcupRequests()
        requests.reset(1)
        val first = requests.acquire(1, videoUrl) { true }!!
        val second = requests.acquire(1, videoUrl) { error("Duplicate request") }!!
        requests.cancel(first)
        assertFalse(second.result.isDone)

        // The sender may have lost the first request, so a new reader asks again.
        val retry = requests.acquire(1, videoUrl) { true }!!
        assertNotEquals(second.id, retry.id)
        assertTrue(requests.complete(second.id, videoUrl, byteArrayOf(1)))
        assertArrayEquals(byteArrayOf(1), second.result.join())
        assertFalse(retry.result.isDone)
        assertTrue(requests.complete(retry.id, videoUrl, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), retry.result.join())
    }

    @Test
    fun theLastReaderThatGivesUpRetiresTheRequest() {
        val requests = FcupRequests()
        requests.reset(1)
        val request = requests.acquire(1, videoUrl) { true }!!
        requests.acquire(1, videoUrl) { error("Duplicate request") }
        requests.cancel(request)
        assertSame(request, requests.pending(request.id))
        requests.cancel(request)
        assertTrue(request.result.isCancelled)
        assertNull(requests.pending(request.id))
    }

    @Test
    fun aNewReverseChannelRepeatsTheRequestThatTheOldOneLost() {
        val events = AirPlayPlaybackEvents()
        val requests = FcupRequests()
        val phone = AirPlayPlaybackEvents.SessionKey("phone", "app")
        fun connect() = AirPlayPlaybackEvents.Channel(phone, java.net.Socket()).also { channel ->
            events.attach(channel) {
                requests.askAllAgain().forEach { events.sendFcupRequest(it.url, it.id) }
            }
        }
        fun AirPlayPlaybackEvents.Channel.asked() = this.events.mapNotNull { it.fcupRequestId }

        val first = connect()
        events.start(phone) { requests.reset(it) }
        val request = requests.acquire(1, videoUrl) { events.sendFcupRequest(videoUrl, it) }!!
        assertEquals(listOf(request.id), first.asked())
        events.detach(first)

        val second = connect()
        assertEquals(listOf(request.id), second.asked())
        assertTrue(requests.complete(request.id, videoUrl, byteArrayOf(1)))
        // The answer to the lost question can still arrive.
        assertFalse(requests.complete(request.id, videoUrl, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(1), request.result.join())

        val otherApp = AirPlayPlaybackEvents.Channel(phone.copy(appleSessionId = "other"), java.net.Socket())
        events.attach(otherApp) { error("Another app does not receive the requests of this one") }
    }

    /** A request that the sender got before the channel closed, and that is repeated on the next one. */
    private fun FcupRequests.askedTwice(): FcupRequests.Request {
        reset(1)
        val request = acquire(1, videoUrl) { true }!!
        request.markWritten()
        assertEquals(listOf(request), askAllAgain())
        return request
    }

    @Test
    fun aSecondAnswerWithoutIdNeverCompletesTheNextReload() {
        val requests = FcupRequests()
        val first = requests.askedTwice()
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(1)))
        assertArrayEquals(byteArrayOf(1), first.result.join())

        val reload = requests.acquire(1, videoUrl) { true }!!
        val repeated = mutableListOf<Int>()
        assertFalse(requests.complete(null, videoUrl, byteArrayOf(1)) { repeated += it.id })
        assertFalse(reload.result.isDone)
        assertEquals(listOf(reload.id), repeated)
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), reload.result.join())
        // The answer to the repeated question has nobody waiting.
        assertFalse(requests.complete(null, videoUrl, byteArrayOf(2)))
    }

    @Test
    fun aLostFirstAnswerWithoutIdDelaysOnlyOneReload() {
        val requests = FcupRequests()
        requests.askedTwice()
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(1)))

        // The sender answers each question once from here on, and never the one that was lost.
        val delays = (2..5).map { version ->
            val reload = requests.acquire(1, videoUrl) { true }!!
            var questions = 1
            while (!requests.complete(null, videoUrl, byteArrayOf(version.toByte())) { questions++ }) {
                assertTrue("reload $version", questions < 4)
            }
            assertArrayEquals(byteArrayOf(version.toByte()), reload.result.join())
            questions
        }
        assertEquals(listOf(2, 1, 1, 1), delays)
    }

    @Test
    fun aRequestThatNeverLeftTheQueueIsAskedOnlyOnce() {
        val requests = FcupRequests()
        requests.reset(1)
        requests.acquire(1, videoUrl) { true }!!
        requests.askAllAgain()
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(1)))

        val reload = requests.acquire(1, videoUrl) { true }!!
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(2)) { error("Nothing was asked twice") })
        assertArrayEquals(byteArrayOf(2), reload.result.join())
    }

    @Test
    fun aSlowAnswerWithoutIdServesTheRetryOfTheSameVideo() {
        val requests = FcupRequests()
        requests.reset(1)
        requests.cancel(requests.acquire(1, videoUrl) { true }!!)

        val retry = requests.acquire(1, videoUrl) { true }!!
        assertTrue(requests.complete(null, videoUrl, byteArrayOf(1)) { error("Nobody has this data yet") })
        assertArrayEquals(byteArrayOf(1), retry.result.join())
    }

    /**
     * The list versions that three loads get when the first one was asked twice, and the second answer
     * to each repeated question arrives after the next load began.
     */
    private fun versionsWithLateSecondAnswers(withId: Boolean): List<Int> {
        val requests = FcupRequests()
        fun answer(request: FcupRequests.Request, version: Int, askAgain: (FcupRequests.Request) -> Unit = {}) =
            requests.complete(request.id.takeIf { withId }, videoUrl, byteArrayOf(version.toByte()), askAgain = askAgain)

        val first = requests.askedTwice()
        answer(first, 1)
        val second = requests.acquire(1, videoUrl) { true }!!
        var askedAgain = false
        answer(first, 1) { askedAgain = true }
        answer(second, 2)
        val third = requests.acquire(1, videoUrl) { true }!!
        if (askedAgain) answer(second, 2)
        answer(third, 3)
        return listOf(first, second, third).map { it.result.join().single().toInt() }
    }

    @Test
    fun lateSecondAnswersWithIdNeverReachAnotherLoad() {
        assertEquals(listOf(1, 2, 3), versionsWithLateSecondAnswers(withId = true))
    }

    /**
     * A known limit, not the goal, which is 1, 2, 3. Without an id, the second answer to the second load
     * looks the same as the answer to the third. The list is one version old, never older.
     */
    @Test
    fun knownLimitALateSecondAnswerWithoutIdCanRepeatThePreviousList() {
        assertEquals(listOf(1, 2, 2), versionsWithLateSecondAnswers(withId = false))
    }

    @Test
    fun losingTheActiveChannelRetriesOnAnAlreadyOpenFallback() {
        val events = AirPlayPlaybackEvents()
        val requests = FcupRequests()
        val app = AirPlayPlaybackEvents.SessionKey("phone", "app")
        val primary = AirPlayPlaybackEvents.Channel(app, java.net.Socket())
        val fallback = AirPlayPlaybackEvents.Channel(app.copy(appleSessionId = null), java.net.Socket())
        events.start(app) { requests.reset(it) }
        events.attach(primary)
        events.attach(fallback)
        val pending = requests.acquire(1, videoUrl) { events.sendFcupRequest(videoUrl, it) }!!
        assertTrue(fallback.events.isEmpty())
        events.detach(primary) {
            requests.askAllAgain().forEach { events.sendFcupRequest(it.url, it.id) }
        }
        events.detach(primary) { error("A second detach cannot retry again") }
        assertTrue(events.reverseSignal(1)!!.isDone)
        assertEquals(listOf(pending.id), fallback.events.mapNotNull { it.fcupRequestId })
        events.clear()
    }

    @Test
    fun anotherAppCannotReceivePendingRequestsOnDisconnect() {
        val events = AirPlayPlaybackEvents()
        val app = AirPlayPlaybackEvents.SessionKey("phone", "app")
        val primary = AirPlayPlaybackEvents.Channel(app, java.net.Socket())
        val other = AirPlayPlaybackEvents.Channel(app.copy(appleSessionId = "other"), java.net.Socket())
        events.start(app)
        events.attach(primary)
        events.attach(other)
        events.detach(primary) { error("Unrelated session") }
        assertFalse(events.reverseSignal(1)!!.isDone)
        assertTrue(other.events.isEmpty())
        events.clear()
    }
}
