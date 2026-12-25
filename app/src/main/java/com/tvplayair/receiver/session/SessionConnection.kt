package com.tvplayair.receiver.session

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.SharedMemory
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.ipc.ITvPlayCallback
import com.tvplayair.receiver.ipc.ITvPlaySession
import com.tvplayair.receiver.video.DirectPlaybackStart
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.NO_DIRECT_CHECKPOINT_MS

interface SessionEventListener {
    fun onSharedMemoryReady(generationId: Int, activeDirectPlaybackId: Long) = Unit
    fun onSharedMemoryDetached() = Unit
    fun onReceiverAvailability(availability: ReceiverAvailability) = Unit
    fun onVideoConfigChanged(
        mimeType: String, width: Int, height: Int, generationId: Int, codecConfig: ByteArray, opensProjection: Boolean
    ) = Unit
    fun onDirectVideoUrl(video: DirectPlaybackStart) = Unit
    fun onDirectVideoCommand(command: String, value: Double, playbackId: Long) = Unit
    fun onClientConnected(clientName: String, dacpId: String, activeRemote: String) = Unit
    fun onMirrorStreamEnded(generationId: Int) = Unit
    fun onAudioStreamStarted(generationId: Int) = Unit
    fun onAudioStreamStopped(generationId: Int = 0) = Unit
    fun onAudioControlsAvailable(available: Boolean) = Unit
    fun onNowPlaying(metadata: RaopNowPlaying?, generationId: Int = 0) = Unit
}

class SessionConnection(
    context: Context,
    private var listener: SessionEventListener = object : SessionEventListener {}
) {
    companion object {
        /** Connections of this process. The native media buffers admit only one at a time. */
        internal var openConnections = 0
            private set
    }

    init {
        openConnections++
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var service: ITvPlaySession? = null
    var remoteBinder: IBinder? = null
        private set
    private var activeCallback: ITvPlayCallback? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null
    private var activeConnection: ServiceConnection? = null
    private var startupTimeout: Runnable? = null
    private var buffersMapped = false
    private var closed = false
    private var bindingEpoch = 0L
    private var retryDelayMs = 250L
    private var projectionVisible = false
    private var advertisingSettings: AdvertisingSettings? = null

    private data class AdvertisingSettings(
        val maxWidth: Int,
        val maxHeight: Int,
        val hevcEnabled: Boolean,
        val serviceName: String
    ) {
        fun sendTo(service: ITvPlaySession) =
            service.configureAdvertising(maxWidth, maxHeight, hevcEnabled, serviceName)
    }

    private fun isCurrent(epoch: Long): Boolean =
        !closed && activeConnection != null && bindingEpoch == epoch

    private fun deliver(epoch: Long, action: () -> Unit) {
        handler.post { if (isCurrent(epoch)) action() }
    }

    private fun callbackFor(epoch: Long): ITvPlayCallback = object : ITvPlayCallback.Stub() {
        override fun onSharedMemoryReady(
            videoFd: ParcelFileDescriptor,
            videoSize: Long,
            audioFd: ParcelFileDescriptor,
            audioSize: Long,
            generationId: Int,
            activeDirectPlaybackId: Long
        ) {
            handler.post {
                videoFd.use { video ->
                    audioFd.use { audio ->
                        if (!isCurrent(epoch)) return@post
                        val videoMapped = NativeSharedMemory.nativeMapConsumerBuffer(
                            0, video.detachFd(), videoSize
                        )
                        val audioMapped = NativeSharedMemory.nativeMapConsumerBuffer(
                            1, audio.detachFd(), audioSize
                        )
                        if (!videoMapped || !audioMapped) {
                            NativeSharedMemory.nativeDetachConsumerBuffers()
                            handleBinderDeath(epoch)
                        } else {
                            buffersMapped = true
                            cancelStartupTimeout()
                            retryDelayMs = 250L
                            listener.onSharedMemoryReady(generationId, activeDirectPlaybackId)
                        }
                    }
                }
            }
        }

        override fun onSessionSnapshot(generationId: Int, activeDirectPlaybackId: Long) = deliver(epoch) {
            if (buffersMapped) listener.onSharedMemoryReady(generationId, activeDirectPlaybackId)
        }

        override fun onSessionUnavailable() = deliver(epoch) { handleBinderDeath(epoch) }

        override fun onReceiverAvailability(state: Int) {
            val availability = ReceiverAvailability.entries.getOrNull(state) ?: return
            deliver(epoch) { listener.onReceiverAvailability(availability) }
        }

        override fun onVideoConfigChanged(
            mimeType: String, width: Int, height: Int, generationId: Int, codecConfig: ByteArray, opensProjection: Boolean
        ) = deliver(epoch) {
            listener.onVideoConfigChanged(mimeType, width, height, generationId, codecConfig, opensProjection)
        }

        override fun onDirectVideoUrl(
            url: String, startPosition: Double, playbackId: Long, resumePositionMs: Long, playWhenReady: Boolean
        ) = deliver(epoch) {
            listener.onDirectVideoUrl(
                DirectPlaybackStart(url, startPosition, playbackId, resumePositionMs.takeIf { it >= 0L }, playWhenReady)
            )
        }

        override fun onDirectVideoCommand(command: String, value: Double, playbackId: Long) =
            deliver(epoch) { listener.onDirectVideoCommand(command, value, playbackId) }

        override fun onClientConnected(clientName: String, dacpId: String, activeRemote: String) =
            deliver(epoch) { listener.onClientConnected(clientName, dacpId, activeRemote) }

        override fun onMirrorStreamEnded(generationId: Int) =
            deliver(epoch) { listener.onMirrorStreamEnded(generationId) }

        override fun onAudioStreamStarted(generationId: Int) =
            deliver(epoch) { listener.onAudioStreamStarted(generationId) }

        override fun onAudioStreamStopped(generationId: Int) =
            deliver(epoch) { listener.onAudioStreamStopped(generationId) }

        override fun onAudioControlsAvailable(available: Boolean) =
            deliver(epoch) { listener.onAudioControlsAvailable(available) }

        override fun onNowPlaying(
            generationId: Int, available: Boolean, title: String, artist: String, album: String,
            positionMs: Long, durationMs: Long, progressAtMs: Long, progressRunning: Boolean,
            artwork: SharedMemory?
        ) {
            val cover = artwork?.let { memory ->
                runCatching { memory.readArtwork() }
                    .onFailure { Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to read the cover", it) }.getOrNull()
            }
            val metadata = if (available) RaopNowPlaying(
                RaopTrack(title.ifBlank { null }, artist.ifBlank { null }, album.ifBlank { null }),
                cover,
                progress = if (durationMs > 0L) {
                    RaopProgress(positionMs, durationMs, progressAtMs, progressRunning)
                } else null
            ) else null
            deliver(epoch) { listener.onNowPlaying(metadata, generationId) }
        }
    }

    private fun connectionFor(epoch: Long): ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (!isCurrent(epoch)) return
            if (binder == null) {
                handleBinderDeath(epoch)
                return
            }
            val recipient = IBinder.DeathRecipient {
                handler.post { handleBinderDeath(epoch) }
            }
            try {
                binder.linkToDeath(recipient, 0)
                if (!isCurrent(epoch)) {
                    runCatching { binder.unlinkToDeath(recipient, 0) }
                    return
                }
                activeDeathRecipient = recipient
                remoteBinder = binder
                service = ITvPlaySession.Stub.asInterface(binder)
                val callback = callbackFor(epoch)
                activeCallback = callback
                service?.registerCallback(callback)
                service?.setAutoOpenVisual(
                    appContext.getSharedPreferences("receiver_presentation", Context.MODE_PRIVATE)
                        .getBoolean("auto_open_visual", true)
                )
                service?.setProjectionVisible(projectionVisible)
                service?.let { advertisingSettings?.sendTo(it) }
                service?.startServer()
                Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=ipc epoch=$epoch event=bound")
            } catch (_: Exception) {
                handleBinderDeath(epoch)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) = handleBinderDeath(epoch)
        override fun onBindingDied(name: ComponentName) = handleBinderDeath(epoch)
        override fun onNullBinding(name: ComponentName) = handleBinderDeath(epoch)
    }

    internal fun replaceListener(listener: SessionEventListener, replay: Boolean = false) {
        this.listener = listener
        if (!replay) return
        val callback = activeCallback ?: return
        runCatching { service?.registerCallback(callback) }
            .onFailure { handleBinderDeath(bindingEpoch) }
    }

    fun connect() {
        if (closed || activeConnection != null) return
        handler.removeCallbacks(reconnect)
        runCatching { SessionService.startInBackground(appContext) }
            .onFailure { Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to start foreground receiver; attempting bind", it) }
        val epoch = ++bindingEpoch
        val connection = connectionFor(epoch)
        activeConnection = connection
        val accepted = runCatching {
            appContext.bindService(
                Intent(appContext, SessionService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        }.onFailure {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to bind to receiver", it)
        }.getOrDefault(false)
        if (!accepted) {
            handleBinderDeath(epoch)
            return
        }
        val timeout = Runnable {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=ipc epoch=$epoch event=startup_timeout")
            handleBinderDeath(epoch)
        }
        startupTimeout = timeout
        handler.postDelayed(timeout, 5_000L)
    }

    fun setAutoOpenVisual(enabled: Boolean) {
        runCatching { service?.setAutoOpenVisual(enabled) }
    }

    fun finishDirectPlayback(playbackId: Long, endedNaturally: Boolean = false) {
        val source = activeCallback ?: return
        if (playbackId != 0L) runCatching { service?.finishDirectPlayback(source, playbackId, endedNaturally) }
    }

    fun stopMirroring() {
        val source = activeCallback ?: return
        runCatching { service?.stopMirroring(source) }
    }

    /** [audioGeneration] is null for the video that plays now. */
    fun sendDacpCommand(audioGeneration: Int?, command: String) {
        val source = activeCallback ?: return
        runCatching { service?.sendDacpCommand(source, audioGeneration ?: 0, command) }
    }

    fun setProjectionVisible(visible: Boolean) {
        projectionVisible = visible
        runCatching { service?.setProjectionVisible(visible) }
    }

    fun setDirectPlaybackIntent(playbackId: Long, command: String) {
        val source = activeCallback ?: return
        runCatching { service?.setDirectPlaybackIntent(source, playbackId, command) }
    }

    fun updatePlaybackTelemetry(playbackId: Long, telemetry: DirectPlaybackTelemetry, positionMs: Long?) {
        val source = activeCallback ?: return
        runCatching {
            service?.updatePlaybackTelemetry(
                source, playbackId, positionMs ?: NO_DIRECT_CHECKPOINT_MS,
                telemetry.durationSec, telemetry.positionSec,
                telemetry.livePositionSec ?: -1.0, telemetry.rate, telemetry.isPlaying, telemetry.isBuffering, telemetry.isReady
            )
        }
    }

    fun configureAdvertising(
        maxWidth: Int, maxHeight: Int, hevcEnabled: Boolean, serviceName: String
    ) {
        val settings = AdvertisingSettings(maxWidth, maxHeight, hevcEnabled, serviceName)
        if (settings == advertisingSettings) return
        advertisingSettings = settings
        runCatching { service?.let(settings::sendTo) }
            .onFailure { handleBinderDeath(bindingEpoch) }
    }

    private fun handleBinderDeath(epoch: Long) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { handleBinderDeath(epoch) }
            return
        }
        if (!isCurrent(epoch)) return
        Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=ipc epoch=$epoch event=unavailable retryMs=$retryDelayMs")
        bindingEpoch++
        detach()
        scheduleReconnect()
    }

    private fun cancelStartupTimeout() {
        startupTimeout?.let(handler::removeCallbacks)
        startupTimeout = null
    }

    private fun detach() {
        cancelStartupTimeout()
        val hadBuffers = buffersMapped
        buffersMapped = false
        val oldService = service
        val oldCallback = activeCallback
        service = null
        activeCallback = null
        if (oldCallback != null) runCatching { oldService?.unregisterCallback(oldCallback) }
        val binder = remoteBinder
        val recipient = activeDeathRecipient
        remoteBinder = null
        activeDeathRecipient = null
        if (binder != null && recipient != null) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
        val connection = activeConnection
        activeConnection = null
        if (connection != null) {
            runCatching { appContext.unbindService(connection) }
        }
        try {
            listener.onSharedMemoryDetached()
        } finally {
            if (hadBuffers) NativeSharedMemory.nativeDetachConsumerBuffers()
        }
    }

    private fun scheduleReconnect() {
        if (closed) return
        handler.removeCallbacks(reconnect)
        handler.postDelayed(reconnect, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(2000L)
    }

    private val reconnect = Runnable { connect() }

    fun close() {
        if (closed) return
        closed = true
        openConnections--
        bindingEpoch++
        handler.removeCallbacks(reconnect)
        detach()
    }
}
