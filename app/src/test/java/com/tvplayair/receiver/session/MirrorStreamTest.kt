package com.tvplayair.receiver.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MirrorStreamTest {
    private var now = 0L
    private val stream = MirrorStream(maxBytes = 100) { now }

    private fun frame(size: Int, key: Boolean = false) =
        MirrorFrame(ByteArray(size), 0L, 1, false, key, now)

    private fun add(frame: MirrorFrame) = frame.also { assertTrue(stream.offer(it) { true }) }

    private fun take(): MirrorFrame? = stream.peek(1)?.frame?.also(stream::advance)

    @Test
    fun aNewDecoderStartsAgainFromTheLastKeyFrame() {
        add(frame(10, key = true))
        val key = add(frame(10, key = true))
        val change = add(frame(10))
        assertEquals(listOf(key, change, null), List(3) { take() })
        assertTrue(stream.restart())
        assertEquals(listOf(key, change, null), List(3) { take() })
    }

    @Test
    fun aConnectionThatEndsFreesOnlyItsOwnPictures() {
        val shown = add(frame(10, key = true))
        stream.release(generation = 2)
        assertEquals(shown, take())
        stream.release(generation = 1)
        assertFalse(stream.restart())
        assertTrue(add(frame(100, key = true)) === take())
    }

    @Test
    fun aPictureEndsTheLongWaitOfAnEmptyStream() {
        val reader = Executors.newSingleThreadExecutor()
        val next = reader.submit<MirrorFrame?> { stream.peek(waitMs = 1, emptyWaitMs = 60_000)?.frame }
        Thread.sleep(60)
        assertFalse(next.isDone)
        val added = add(frame(10, key = true))
        assertEquals(added, next.get(5, TimeUnit.SECONDS))
        stream.advance(added)
        // A shown picture can still be repeated, so the reader comes back soon.
        assertEquals(null, stream.peek(waitMs = 1, emptyWaitMs = 60_000))
        reader.shutdownNow()
    }

    @Test
    fun onlyTheNewestOfTheOldPicturesIsShown() {
        repeat(3) { add(frame(10, key = it == 0)) }
        now = 1_000
        val shown = List(3) { stream.peek(1)!!.also { next -> stream.advance(next.frame) }.outdated }
        assertEquals(listOf(true, true, false), shown)
    }

    @Test
    fun picturesThatTheDecoderHasLeaveRoomForNewOnes() {
        add(frame(60, key = true))
        take()
        val next = add(frame(60))
        assertFalse(stream.restart())
        assertEquals(next, take())
        // The next key frame makes a new start possible.
        add(frame(10, key = true))
        assertTrue(stream.restart())
    }

    @Test
    fun theSenderWaitsInsteadOfLosingAPicture() {
        val first = add(frame(60, key = true))
        val second = frame(60)
        val sender = Executors.newSingleThreadExecutor()
        val accepted = sender.submit<Boolean> { stream.offer(second) { true } }
        Thread.sleep(60)
        assertFalse(accepted.isDone)
        assertEquals(first, take())
        assertTrue(accepted.get(2, TimeUnit.SECONDS))
        assertEquals(second, take())
        sender.shutdown()
    }

    @Test
    fun theSenderStopsWaitingWhenTheConnectionClosesOrNobodyDecodes() {
        add(frame(60, key = true))
        assertFalse(stream.offer(frame(60)) { false })
        assertFalse(stream.offer(frame(60), timeoutMs = 0) { true })
    }

    @Test
    fun aPictureOnItsWayDoesNotSkipTheRestart() {
        val key = add(frame(10, key = true))
        val change = add(frame(10))
        take()
        val sending = stream.peek(1)!!.frame
        assertEquals(change, sending)
        stream.restart()
        stream.advance(sending)
        assertEquals(key, take())
    }

    @Test
    fun recognizesKeyFramesAndCarriesNewParameters() {
        val h264 = byteArrayOf(0, 0, 0, 2, 6, 1, 0, 0, 0, 2, 0x65, 1)
        assertTrue(MirrorStream.isKeyFrame(h264, hevc = false))
        assertFalse(MirrorStream.isKeyFrame(byteArrayOf(0, 0, 0, 2, 0x41, 1), hevc = false))
        assertTrue(MirrorStream.isKeyFrame(byteArrayOf(0, 0, 0, 2, 0x26, 1), hevc = true))
        assertFalse(MirrorStream.isKeyFrame(byteArrayOf(0, 0, 0, 9, 6, 1, 0), hevc = false))

        assertArrayEquals(
            byteArrayOf(0, 0, 0, 3, 0x67, 1, 2, 0, 0, 0, 2, 0x68, 3),
            MirrorStream.lengthPrefixed(byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 0, 1, 0x68, 3))
        )
    }
}
