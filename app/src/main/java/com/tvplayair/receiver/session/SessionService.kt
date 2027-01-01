package com.tvplayair.receiver.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.tvplayair.receiver.MainActivity
import com.tvplayair.receiver.R
import com.tvplayair.receiver.audio.AudioContinuityService
import com.tvplayair.receiver.control.DacpController
import com.tvplayair.receiver.control.DacpRequestBuilder
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.ipc.ITvPlayCallback
import com.tvplayair.receiver.ipc.ITvPlaySession
import com.tvplayair.receiver.network.AirPlayAdvertiseConfig
import com.tvplayair.receiver.network.MdnsAdvertiser
import com.tvplayair.receiver.network.ReceiverIdentityHelper
import com.tvplayair.receiver.network.ReceiverIdentityStore
import com.tvplayair.receiver.network.ReceiverVideoSettings
import com.tvplayair.receiver.video.DirectPlaybackStart
import com.tvplayair.receiver.video.NO_DIRECT_CHECKPOINT_MS
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import java.net.InetAddress

class SessionService : Service() {
    companion object {
        private const val TAG = "SessionService"
        internal const val RECEIVER_CHANNEL_ID = "tvplayair_session"
        private const val NOTIFICATION_ID = 1001
        private val endpointRetryDelaysMs = longArrayOf(500, 1_500, 4_000)
        private const val SLOW_RETRY_MS = 30_000L

        fun startInBackground(context: Context) {
            val appContext = context.applicationContext
            ContextCompat.startForegroundService(appContext, Intent(appContext, SessionService::class.java))
        }
    }

    private var videoFd: ParcelFileDescriptor? = null
    private var audioFd: ParcelFileDescriptor? = null

    private data class MirrorConfig(
        val mimeType: String,
        val width: Int,
        val height: Int,
        val generationId: Int,
        val codecConfig: ByteArray
    ) {
        fun sendTo(callback: ITvPlayCallback, opensProjection: Boolean = false) =
            callback.onVideoConfigChanged(mimeType, width, height, generationId, codecConfig, opensProjection)
    }

    private val callbackLock = Any()
    private var latestMirrorConfig: MirrorConfig? = null
    private var latestNowPlaying: RaopNowPlaying? = null
    private var activeAudioGeneration: Int? = null
    // The audio session is still open, but a later video replaced it on the TV.
    private var audioSuperseded = false
    private val presentedAudioGeneration: Int?
        get() = activeAudioGeneration.takeUnless { audioSuperseded }
    @Volatile
    private var projectionVisible = false

    @Volatile
    private var callback: ITvPlayCallback? = null
    private var receiverAvailability = ReceiverAvailability.STARTING
    private var directPlayback: DirectPlaybackStart? = null
    // Only an actual new visual session may request foreground presentation.
    // Android can still reject background activity starts; the notification remains available.
    private var mirrorProjectionActive = false
    private var pendingProjection: Runnable? = null
    @Volatile private var autoOpenVisual = false

    private fun ITvPlayCallback.showDirectVideo(video: DirectPlaybackStart) {
        onDirectVideoUrl(
            video.url, video.airPlayPosition, video.playbackId,
            video.resumePositionMs ?: NO_DIRECT_CHECKPOINT_MS, video.playWhenReady
        )
    }

    private lateinit var mdnsAdvertiser: MdnsAdvertiser
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var dacpController: DacpController
    private lateinit var protocolEngine: AirPlayProtocolEngine

    // The remote control that the sender of the latest video offers.
    private var videoRemote: RaopRemote? = null

    private var advertiseConfig = AirPlayAdvertiseConfig()
    private var ed25519PrivateKey: ByteArray? = null
    private var serverRunning = false
    private var receiverDestroyed = false
    private var endpointRetryPending = false
    private val retryAirPlayEndpoints = Runnable {
        synchronized(this) {
            endpointRetryPending = false
            startAirPlaySession()
        }
    }
    private var endpointFailures = 0

    // Android can deny foreground promotion when it restarts this service in the background.
    private val retryForeground = Runnable { ensureForeground() }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Some TVs drop their mDNS records in standby without reporting a network change.
            mdnsAdvertiser.refresh()
        }
    }

    // Android freezes a process without visible UI. While this foreground service is bound to it,
    // the process that plays the media keeps receiving events with the app minimized.
    private var playerProcess: ServiceConnection? = null
    private var callbackDeath: IBinder.DeathRecipient? = null

    private val protocolListener = object : AirPlayProtocolListener {
        override fun onVideoConfigChanged(
            mimeType: String,
            width: Int,
            height: Int,
            generationId: Int,
            codecConfig: ByteArray,
            opensProjection: Boolean
        ) {
            synchronized(callbackLock) {
                val config = MirrorConfig(mimeType, width, height, generationId, codecConfig)
                latestMirrorConfig = config
                if (opensProjection) {
                    clearDirectPlayback()
                    if (!mirrorProjectionActive) requestProjection()
                    mirrorProjectionActive = true
                    // Mirror companion audio can arrive before the first TCP video config while direct video was active.
                    if (audioSuperseded && activeAudioGeneration != null) {
                        audioSuperseded = false
                        val gen = activeAudioGeneration!!
                        runCatching { callback?.onAudioStreamStarted(gen) }
                    }
                    connectRemote()
                }
                runCatching { callback?.let { config.sendTo(it, opensProjection) } }
                if (opensProjection) callback?.let(::sendAudioControlsAvailability)
            }
        }

        override fun onDirectVideoUrl(url: String, startPosition: Double, playbackId: Long) {
            synchronized(callbackLock) {
                // Retain the active source for Activity recreation, even if a UI is bound.
                val video = DirectPlaybackStart(url, startPosition, playbackId)
                val isNewPlayback = directPlayback?.playbackId != playbackId
                directPlayback = video
                mirrorProjectionActive = false
                if (isNewPlayback) {
                    videoRemote = null
                    presentedAudioGeneration?.let { generation ->
                        runCatching { callback?.onAudioStreamStopped(generation) }
                    }
                    audioSuperseded = true
                    requestProjection()
                }
                connectRemote()
                runCatching { callback?.showDirectVideo(video) }
                callback?.let(::sendAudioControlsAvailability)
            }
        }

        override fun onDirectVideoCommand(command: String, value: Double, playbackId: Long) {
            synchronized(callbackLock) {
                if (directPlayback?.playbackId != playbackId) return
                when (command) {
                    "stop" -> {
                        clearDirectPlayback()
                        connectRemote()
                        cancelProjectionRequest()
                    }
                    "pause", "play" -> directPlayback = directPlayback?.withPlaybackIntent(command)
                }
                runCatching { callback?.onDirectVideoCommand(command, value, playbackId) }
            }
        }

        override fun onClientConnected(
            clientName: String, dacpId: String, activeRemote: String, address: InetAddress?
        ) {
            synchronized(callbackLock) {
                if (directPlayback == null) return
                val remote = RaopRemote(dacpId, activeRemote, address)
                if (remote == videoRemote) return
                videoRemote = remote
                connectRemote()
                if (latestNowPlaying?.remote == null) {
                    runCatching { callback?.onClientConnected(clientName, dacpId, activeRemote) }
                }
            }
        }

        override fun onMirrorStreamEnded(generationId: Int) {
            synchronized(callbackLock) {
                if (latestMirrorConfig?.generationId != generationId) return
                latestMirrorConfig = null
                if (mirrorProjectionActive) cancelProjectionRequest()
                mirrorProjectionActive = false
                runCatching { callback?.onMirrorStreamEnded(generationId) }
            }
        }

        override fun onNowPlaying(metadata: RaopNowPlaying?, generationId: Int) {
            synchronized(callbackLock) {
                val remoteChanged = metadata?.remote != latestNowPlaying?.remote ||
                    (metadata != null) != (latestNowPlaying != null)
                latestNowPlaying = metadata
                if (remoteChanged) connectRemote()
                // Metadata can be absent while RAOP audio is still streaming.
                // Only transport lifecycle events may reset activeAudioGeneration.
                val gen = generationId.takeIf { it != 0 }
                    ?: activeAudioGeneration
                    ?: protocolEngine.currentGenerationId()
                if (!audioSuperseded) callback?.let { sendNowPlaying(it, metadata, gen) }
            }
        }

        override fun onAudioStreamStopped(generationId: Int) {
            synchronized(callbackLock) {
                val stoppedGen = generationId.takeIf { it != 0 } ?: activeAudioGeneration ?: 0
                if (activeAudioGeneration != null && stoppedGen != 0 && activeAudioGeneration != stoppedGen) {
                    return
                }
                activeAudioGeneration?.let {
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=raop generation=$it event=stopped")
                }
                val presented = !audioSuperseded
                activeAudioGeneration = null
                if (directPlayback == null) audioSuperseded = false
                if (presented) runCatching { callback?.onAudioStreamStopped(stoppedGen) }
            }
        }

        override fun onAudioStreamStarted(generationId: Int) {
            synchronized(callbackLock) {
                if (activeAudioGeneration == generationId) return
                val isNewSession = activeAudioGeneration == null
                activeAudioGeneration = generationId
                Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=raop generation=$generationId event=active")
                if (!audioSuperseded) {
                    val target = callback
                    if (target == null) playAudioWithoutScreen()
                    else runCatching { target.onAudioStreamStarted(generationId) }
                    // A renegotiation of open music must not bring back a screen that the person left.
                    if (isNewSession) requestProjection()
                }
            }
        }

        override fun onAudioTakeover() {
            synchronized(callbackLock) {
                if (!audioSuperseded) return
                audioSuperseded = false
                val generation = activeAudioGeneration ?: return
                Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=raop generation=$generation event=takeover")
                connectRemote()
                if (callback == null) playAudioWithoutScreen()
                requestProjection()
                callback?.let { target ->
                    runCatching { target.onAudioStreamStarted(generation) }
                    sendNowPlaying(target, latestNowPlaying, generation)
                    sendAudioControlsAvailability(target)
                }
            }
        }
    }

    private val binder = object : ITvPlaySession.Stub() {
        override fun registerCallback(cb: ITvPlayCallback) {
            val video = ensureBuffer(0)
            val audio = ensureBuffer(1)
            if (video == null || audio == null) {
                cb.onSessionUnavailable()
                return
            }
            synchronized(callbackLock) {
                val generation = protocolEngine.currentGenerationId()
                val playbackId = directPlayback?.playbackId ?: 0L
                if (callback?.asBinder() == cb.asBinder()) {
                    cb.onSessionSnapshot(generation, playbackId)
                } else {
                    try {
                        ParcelFileDescriptor.dup(video.fileDescriptor).use { videoCopy ->
                            ParcelFileDescriptor.dup(audio.fileDescriptor).use { audioCopy ->
                                cb.onSharedMemoryReady(
                                    videoCopy, NativeSharedMemory.VIDEO_BUFFER_BYTES,
                                    audioCopy, NativeSharedMemory.AUDIO_BUFFER_BYTES, generation, playbackId
                                )
                            }
                        }
                    } catch (error: java.io.IOException) {
                        Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to share receiver media buffers", error)
                        runCatching { cb.onSessionUnavailable() }
                        return
                    }
                    releasePlayer()
                    callback = cb
                    if (!holdPlayer(cb)) return
                }
                runCatching { cb.onReceiverAvailability(receiverAvailability.ordinal) }
                presentedAudioGeneration?.let { runCatching { cb.onAudioStreamStarted(it) } }
                sendNowPlaying(
                    cb,
                    latestNowPlaying.takeUnless { audioSuperseded },
                    activeAudioGeneration ?: protocolEngine.currentGenerationId()
                )
                sendAudioControlsAvailability(cb)
                latestMirrorConfig?.let { config -> runCatching { config.sendTo(cb) } }
                directPlayback?.let { video -> runCatching { cb.showDirectVideo(video) } }
            }
        }

        override fun unregisterCallback(cb: ITvPlayCallback) {
            synchronized(callbackLock) {
                if (callback?.asBinder() == cb.asBinder()) releasePlayer()
            }
        }

        override fun setProjectionVisible(visible: Boolean) {
            projectionVisible = visible
        }

        override fun setAutoOpenVisual(enabled: Boolean) {
            autoOpenVisual = enabled
        }

        override fun startServer() {
            mainHandler.post { startAirPlaySession() }
        }

        override fun updatePlaybackTelemetry(
            source: ITvPlayCallback,
            playbackId: Long,
            resumePositionMs: Long,
            durationSec: Double,
            positionSec: Double,
            livePositionSec: Double,
            rate: Float,
            isPlaying: Boolean,
            isBuffering: Boolean,
            isReady: Boolean
        ) {
            synchronized(callbackLock) {
                val active = directPlayback ?: return
                if (callback?.asBinder() != source.asBinder() || active.playbackId != playbackId) return
                directPlayback = active.withCheckpoint(resumePositionMs)
            }
            protocolEngine.updatePlaybackTelemetry(
                playbackId,
                DirectPlaybackTelemetry(
                    durationSec, positionSec, rate, isPlaying, isBuffering, isReady,
                    livePositionSec = livePositionSec.takeIf { it.isFinite() && it >= 0.0 }
                )
            )
        }

        override fun setDirectPlaybackIntent(
            source: ITvPlayCallback, playbackId: Long, command: String
        ) {
            synchronized(callbackLock) {
                val active = directPlayback ?: return
                if (callback?.asBinder() != source.asBinder() || active.playbackId != playbackId) return
                val updated = active.withPlaybackIntent(command)
                if (updated === active) return
                directPlayback = updated
                // Deliver in the same order as /rate commands from the iPhone.
                val action = if (updated.playWhenReady) "play" else "pause"
                runCatching { callback?.onDirectVideoCommand(action, 0.0, playbackId) }
            }
        }

        override fun finishDirectPlayback(source: ITvPlayCallback, playbackId: Long, endedNaturally: Boolean) {
            synchronized(callbackLock) {
                if (callback?.asBinder() != source.asBinder()) return
                if (directPlayback?.playbackId == playbackId) {
                    clearDirectPlayback()
                    connectRemote()
                    cancelProjectionRequest()
                }
            }
            protocolEngine.finishDirectPlayback(playbackId, endedNaturally)
        }

        override fun stopMirroring(source: ITvPlayCallback) {
            synchronized(callbackLock) {
                if (callback?.asBinder() != source.asBinder()) return
            }
            protocolEngine.stopMirroring()
        }

        override fun sendDacpCommand(source: ITvPlayCallback, audioGeneration: Int, command: String) {
            val owner = source.asBinder()
            synchronized(callbackLock) {
                val videoId = directPlayback?.playbackId
                val controlStillCurrent = {
                    synchronized(callbackLock) {
                        callback?.asBinder() == owner && if (audioGeneration == 0) {
                            videoId != null && directPlayback?.playbackId == videoId
                        } else {
                            presentedAudioGeneration == audioGeneration && directPlayback == null
                        }
                    }
                }
                if (controlStillCurrent()) dacpController.sendCommand(command, controlStillCurrent)
            }
        }

        override fun configureAdvertising(
            maxWidth: Int,
            maxHeight: Int,
            hevcEnabled: Boolean,
            serviceName: String
        ) {
            synchronized(this@SessionService) {
                val serviceNameToAdvertise = serviceName.takeIf { it.isNotBlank() }
                    ?.let { ReceiverIdentityHelper.sanitizeServiceName(it) } ?: advertiseConfig.serviceName
                val updated = advertiseConfig.copy(
                    serviceName = serviceNameToAdvertise,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                    hevcEnabled = hevcEnabled
                )
                if (updated == advertiseConfig) return
                advertiseConfig = updated
                if (serverRunning) startAirPlayEndpoints()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        autoOpenVisual = getSharedPreferences("receiver_presentation", MODE_PRIVATE)
            .getBoolean("auto_open_visual", true)
        val identity = ReceiverIdentityStore(this).loadOrCreate()
        ed25519PrivateKey = identity.ed25519PrivateKey
        val videoSettings = ReceiverVideoSettings.read(this)
        advertiseConfig = advertiseConfig.copy(
            serviceName = identity.serviceName,
            deviceId = identity.deviceId,
            maxWidth = videoSettings.resolution.width,
            maxHeight = videoSettings.resolution.height,
            hevcEnabled = videoSettings.hevcEnabled,
            piUuid = identity.piUuid,
            publicKeyHex = identity.ed25519PublicKeyHex
        )
        mdnsAdvertiser = MdnsAdvertiser(this, ::publishReceiverAvailability)
        dacpController = DacpController(this) {
            mainHandler.post {
                synchronized(callbackLock) {
                    callback?.let(::sendAudioControlsAvailability)
                }
            }
        }
        protocolEngine = AirPlayDirectHttpServer(protocolListener)
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        if (BootReceiver.isAutoStartEnabled(this)) ReceiverWatchdog.schedule(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Without foreground priority the receiver still works for as long as Android keeps it.
        ensureForeground()
        startAirPlaySession()
        return START_STICKY
    }

    private fun ensureForeground() {
        mainHandler.removeCallbacks(retryForeground)
        if (!promoteToForeground()) mainHandler.postDelayed(retryForeground, SLOW_RETRY_MS)
    }

    /** Call with [callbackLock] held. */
    private fun holdPlayer(target: ITvPlayCallback): Boolean {
        val death = IBinder.DeathRecipient {
            synchronized(callbackLock) {
                if (callback?.asBinder() != target.asBinder()) return@DeathRecipient
                releasePlayer()
                if (presentedAudioGeneration != null) playAudioWithoutScreen()
            }
        }
        val linked = runCatching { target.asBinder().linkToDeath(death, 0) }
            .onSuccess { callbackDeath = death }
            .isSuccess
        if (!linked) {
            releasePlayer()
            if (presentedAudioGeneration != null) playAudioWithoutScreen()
            return false
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        playerProcess = connection
        val bound = runCatching {
            bindService(
                Intent(this, AudioContinuityService::class.java), connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        }.getOrDefault(false)
        if (!bound) Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to keep the player process active")
        return true
    }

    /** Call with [callbackLock] held. */
    private fun releasePlayer() {
        val previous = callback
        callback = null
        projectionVisible = false
        callbackDeath?.let { death -> runCatching { previous?.asBinder()?.unlinkToDeath(death, 0) } }
        callbackDeath = null
        playerProcess?.let { runCatching { unbindService(it) } }
        playerProcess = null
    }

    private fun playAudioWithoutScreen() {
        Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=raop event=play_without_screen")
        AudioContinuityService.playWithoutScreen(this)
    }

    private fun publishReceiverAvailability(availability: ReceiverAvailability) {
        synchronized(callbackLock) {
            if (receiverAvailability == availability) return
            receiverAvailability = availability
            Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=startup event=receiver_state state=$availability")
            runCatching { callback?.onReceiverAvailability(availability.ordinal) }
        }
    }

    /** Call with [callbackLock] held. */
    private fun clearDirectPlayback() {
        directPlayback = null
        videoRemote = null
        // Only audio that was already open must prove that it is wanted. New audio shows at once.
        if (activeAudioGeneration == null) audioSuperseded = false
    }

    /** Points the remote control at the app that owns the TV. Call with [callbackLock] held. */
    private fun connectRemote() {
        val audioRemote = latestNowPlaying?.remote
        val remote = when {
            directPlayback != null -> videoRemote
            !audioSuperseded && (activeAudioGeneration != null || latestNowPlaying != null) -> audioRemote
            else -> null
        }
        if (remote == null || DacpRequestBuilder.expectedServiceName(remote.dacpId) == null) {
            dacpController.onClientDisconnected()
        } else {
            dacpController.onClientConnected(remote.dacpId, remote.activeRemote, remote.address)
        }
    }

    private fun sendAudioControlsAvailability(target: ITvPlayCallback) {
        runCatching { target.onAudioControlsAvailable(dacpController.canSendCommands()) }
    }

    private fun sendNowPlaying(target: ITvPlayCallback, metadata: RaopNowPlaying?, generationId: Int) {
        val progress = metadata?.progress
        fun send(artwork: android.os.Bundle?) = runCatching {
            target.onNowPlaying(
                generationId,
                metadata != null,
                metadata?.track?.title.orEmpty(),
                metadata?.track?.artist.orEmpty(),
                metadata?.track?.album.orEmpty(),
                progress?.positionMs ?: 0L,
                progress?.durationMs ?: 0L,
                progress?.updatedAtMs ?: 0L,
                progress?.running == true,
                artwork
            )
        }
        val bytes = metadata?.artwork
        if (bytes == null || bytes.isEmpty()) {
            send(null)
        } else {
            runCatching { bytes.withArtwork(cacheDir) { send(it) } }.onFailure {
                Log.w(PLAYBACK_DIAGNOSTICS_TAG, "Unable to share the cover", it)
                send(null)
            }
        }
    }

    private fun promoteToForeground(): Boolean {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                RECEIVER_CHANNEL_ID,
                getString(R.string.receiver_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            manager?.createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, RECEIVER_CHANNEL_ID)
            .setContentTitle(advertiseConfig.serviceName)
            .setContentText(getString(R.string.receiver_airplay_ready))
            .setSmallIcon(R.drawable.ic_receiver_notification)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0, projectionIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOngoing(true)
            .build()

        return runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        }.onFailure {
            Log.w(PLAYBACK_DIAGNOSTICS_TAG,
                "route=startup event=foreground_failed reason=${it.javaClass.simpleName}", it)
        }.isSuccess
    }

    // Called under callbackLock so a replaced or ended session cannot open the UI later.
    private fun requestProjection() {
        cancelProjectionRequest()
        if (projectionVisible || !autoOpenVisual) return
        val request = object : Runnable {
            override fun run() {
                synchronized(callbackLock) {
                    if (pendingProjection !== this) return
                    pendingProjection = null
                    if (projectionVisible || !autoOpenVisual) return
                    if (!Settings.canDrawOverlays(this@SessionService)) {
                        Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=projection event=overlay_access_missing")
                        return
                    }
                    runCatching { startActivity(projectionIntent()) }.onFailure {
                        Log.w(TAG, "Unable to auto-launch MainActivity from background", it)
                    }
                }
            }
        }
        pendingProjection = request
        mainHandler.post(request)
    }

    private fun cancelProjectionRequest() {
        pendingProjection?.let(mainHandler::removeCallbacks)
        pendingProjection = null
    }

    private fun projectionIntent() = Intent(this, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }

    private fun serverConfig(): AirPlayServerConfig {
        val requested = advertiseConfig
        val profile = MirrorDisplayProfile.detect(this, requested.maxWidth, requested.maxHeight, requested.hevcEnabled)
        Log.i(TAG, "Mirror profile: ${profile.width}x${profile.height}@${profile.fps} hevc=${profile.hevc}")
        return AirPlayServerConfig(
            airPlayPort = requested.airPlayPort,
            maxWidth = profile.width,
            maxHeight = profile.height,
            hevcEnabled = profile.hevc,
            deviceId = requested.deviceId,
            ed25519PrivateKey = ed25519PrivateKey,
            maxFps = profile.fps
        )
    }

    @Synchronized
    private fun startAirPlaySession() {
        if (receiverDestroyed || serverRunning || endpointRetryPending) return

        if (ensureBuffer(0) != null && ensureBuffer(1) != null) {
            serverRunning = startAirPlayEndpoints()
            if (serverRunning) {
                endpointFailures = 0
                return
            }
        } else {
            Log.e(TAG, "AirPlay cannot start without video and audio shared memory")
        }

        val delayMs = endpointRetryDelaysMs.getOrNull(endpointFailures++)
        if (delayMs == null) {
            Log.e(TAG, "AirPlay endpoints are not available yet; retrying slowly")
            publishReceiverAvailability(ReceiverAvailability.UNAVAILABLE)
        }
        endpointRetryPending = mainHandler.postDelayed(retryAirPlayEndpoints, delayMs ?: SLOW_RETRY_MS)
    }

    private fun startAirPlayEndpoints(): Boolean {
        val config = serverConfig()
        if (!protocolEngine.start(config)) return false
        mdnsAdvertiser.start(advertiseConfig.copy(hevcEnabled = config.hevcEnabled))
        return true
    }

    @Synchronized
    private fun stopAirPlaySession() {
        receiverDestroyed = true
        endpointRetryPending = false
        mainHandler.removeCallbacks(retryAirPlayEndpoints)
        serverRunning = false
        mdnsAdvertiser.stop()
        protocolEngine.stop()
        synchronized(callbackLock) {
            latestMirrorConfig = null
            latestNowPlaying = null
            videoRemote = null
            activeAudioGeneration = null
            audioSuperseded = false
            directPlayback = null
            mirrorProjectionActive = false
            cancelProjectionRequest()
        }
        dacpController.onClientDisconnected()
    }

    @Synchronized
    private fun ensureBuffer(kind: Int): ParcelFileDescriptor? {
        val current = if (kind == 0) videoFd else audioFd
        if (current != null) return current
        val rawFd = NativeSharedMemory.nativeCreateProducerBuffer(kind)
        if (rawFd < 0) return null
        val descriptor = ParcelFileDescriptor.adoptFd(rawFd)
        if (kind == 0) videoFd = descriptor else audioFd = descriptor
        return descriptor
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.removeCallbacks(retryForeground)
        runCatching { unregisterReceiver(screenReceiver) }
        stopAirPlaySession()
        dacpController.release()
        synchronized(callbackLock) { releasePlayer() }
        videoFd?.close()
        audioFd?.close()
        NativeSharedMemory.nativeDestroyProducerBuffers()
        super.onDestroy()
    }
}
