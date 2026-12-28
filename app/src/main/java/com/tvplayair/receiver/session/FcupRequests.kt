package com.tvplayair.receiver.session

import java.io.IOException
import java.util.concurrent.CompletableFuture

/** Shares concurrent loads of one resource. Each later HLS reload gets a new request. */
internal class FcupRequests {
    enum class Delivery { QUEUED, WRITTEN, ACKNOWLEDGED }

    class Request(val id: Int, val url: String, val playbackId: Long) {
        internal var readers = 1 // Guarded by FcupRequests.

        @Volatile
        var delivery = Delivery.QUEUED
            private set

        fun markWritten() { delivery = Delivery.WRITTEN }
        fun markAcknowledged() { delivery = Delivery.ACKNOWLEDGED }
        val result = CompletableFuture<ByteArray>()
    }

    private class Question(val id: Int, val url: String, val playbackId: Long) {
        // Another response already answered it, so its own response can only bring old data.
        var settled = false
    }

    private var playbackId: Long? = null
    private var nextId = 1
    private val byId = mutableMapOf<Int, Request>()
    private val byUrl = mutableMapOf<String, Request>()
    // What the sender was asked and has not answered, oldest first. Outlives a playback change.
    private val unanswered = ArrayDeque<Question>()

    @Synchronized
    fun reset(playbackId: Long? = null) {
        val previous = byId.values.toList()
        this.playbackId = playbackId
        byId.clear()
        byUrl.clear()
        previous.forEach { it.result.cancel(false) }
    }

    @Synchronized
    fun acquire(playbackId: Long, url: String, enqueue: (Int) -> Boolean): Request? {
        if (this.playbackId != playbackId) return null
        byUrl[url]?.let {
            it.readers++
            return it
        }
        val request = Request(nextId++, url, playbackId)
        byId[request.id] = request
        byUrl[url] = request
        if (enqueue(request.id)) {
            awaitAnswer(request)
            return request
        }
        remove(request)
        return null
    }

    class SenderHttpError(val status: Int) : IOException("FCUP sender HTTP $status")

    class MissingResponseData : IOException("FCUP response has no data")

    @Synchronized
    fun pending(id: Int): Request? = byId[id]

    /** The requests that a closed channel may have lost. The caller sends them again. */
    @Synchronized
    fun askAllAgain(): List<Request> = byId.values.toList().onEach { request ->
        // The sender never got a question that did not leave the queue, so it cannot answer it twice.
        if (request.delivery == Delivery.QUEUED) unanswered.removeAll { it.id == request.id }
        awaitAnswer(request)
    }

    @Synchronized
    fun fail(id: Int, reason: String): Boolean {
        unanswered.removeAll { it.id == id }
        val request = byId[id] ?: return false
        remove(request)
        return request.result.completeExceptionally(IOException(reason))
    }

    /**
     * Videos can repeat a URL, such as mlhls://localhost/master.m3u8. A response without an id
     * answers the oldest question about its URL. If a previous video asked that question, or another
     * response already answered it, the response is dropped and [askAgain] gets the current request:
     * the sender may never answer the old question, and then this was the response to the current one.
     * [askAgain] runs without the lock of this object.
     */
    fun complete(
        id: Int?,
        url: String?,
        data: ByteArray?,
        senderStatus: Int? = null,
        askAgain: (Request) -> Unit = {}
    ): Boolean {
        val repeated = synchronized(this) {
            val request = if (id != null) {
                unanswered.removeAll { it.id == id && (url == null || it.url == url) }
                byId[id]
            } else {
                val asked = unanswered.firstOrNull { it.url == url }?.also(unanswered::remove)
                val current = byUrl[url]
                if (asked != null && (asked.playbackId != playbackId || asked.settled)) {
                    // The current question stays in the list and stands for both of its responses. One entry
                    // for each would leave one behind and delay every later reload if the old one was lost.
                    return@synchronized current ?: return false
                }
                asked?.let { byId[it.id] } ?: current
            } ?: return false
            if (url != null && request.url != url) return false
            remove(request)
            unanswered.forEach { if (it.id == request.id) it.settled = true }
            return when {
                senderStatus != null && senderStatus in 400..599 ->
                    request.result.completeExceptionally(SenderHttpError(senderStatus))
                data == null || data.isEmpty() -> request.result.completeExceptionally(MissingResponseData())
                else -> request.result.complete(data)
            }
        }
        askAgain(repeated)
        return false
    }

    /** Ends the wait of one reader. The others keep the request, but new readers ask again. */
    @Synchronized
    fun cancel(request: Request) {
        if (byId[request.id] !== request) return
        byUrl.remove(request.url, request)
        if (--request.readers > 0) return
        remove(request)
        request.result.cancel(false)
    }

    private fun awaitAnswer(request: Request) {
        unanswered += Question(request.id, request.url, request.playbackId)
        if (unanswered.size > MAX_UNANSWERED) unanswered.removeFirst()
    }

    private fun remove(request: Request) {
        byId.remove(request.id)
        byUrl.remove(request.url, request)
    }

    private companion object {
        const val MAX_UNANSWERED = 64
    }
}
