package com.tvplayair.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.doOnPreDraw
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.tvplayair.receiver.diagnostics.PLAYBACK_DIAGNOSTICS_TAG
import com.tvplayair.receiver.diagnostics.lastReceiverExit
import com.tvplayair.receiver.audio.AudioContinuityService
import com.tvplayair.receiver.audio.OboeAudioConsumer
import com.tvplayair.receiver.control.DacpCommand
import com.tvplayair.receiver.network.ReceiverIdentityHelper
import com.tvplayair.receiver.network.ReceiverVideoSettings
import com.tvplayair.receiver.network.ReceiverIdentityStore
import com.tvplayair.receiver.network.localNetworkText
import com.tvplayair.receiver.session.BootReceiver
import com.tvplayair.receiver.session.ReceiverAvailability
import com.tvplayair.receiver.session.SessionConnection
import com.tvplayair.receiver.session.RaopNowPlaying
import com.tvplayair.receiver.session.SessionEventListener
import com.tvplayair.receiver.session.SessionService
import com.tvplayair.receiver.ui.TvTheme
import com.tvplayair.receiver.ui.TvOverlayMenu
import com.tvplayair.receiver.ui.MIRROR_HOLD_MS
import com.tvplayair.receiver.ui.PLAYBACK_HOLD_MS
import com.tvplayair.receiver.ui.TvOverlayState
import com.tvplayair.receiver.video.DIRECT_STARTUP_TIMEOUT_MS
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.DirectPlaybackStart
import com.tvplayair.receiver.video.DirectPlaybackService
import com.tvplayair.receiver.video.DirectVideoViewModel
import com.tvplayair.receiver.video.MirrorDecoder
import com.tvplayair.receiver.video.MirrorVideoConfig
import com.tvplayair.receiver.video.PresentationState
import com.tvplayair.receiver.video.SurfaceLayerController
import com.tvplayair.receiver.video.VideoPresentationCoordinator
import com.tvplayair.receiver.video.WebVideoPlayer

class MainActivity : ComponentActivity(), SurfaceLayerController {
    private lateinit var mirrorSurfaceView: SurfaceView
    private lateinit var directSurfaceView: SurfaceView
    private lateinit var videoStartupCover: View
    private lateinit var audioConsumer: OboeAudioConsumer
    private lateinit var mirrorDecoder: MirrorDecoder
    private val directVideoModel: DirectVideoViewModel by viewModels()
    private val webVideoPlayer: WebVideoPlayer get() = directVideoModel.player
    private lateinit var presentationCoordinator: VideoPresentationCoordinator
    private lateinit var sessionConnection: SessionConnection
    private lateinit var sessionListener: SessionEventListener
    private var audioHandedOff = false
    private lateinit var identityStore: ReceiverIdentityStore

    private var sharedMemoryReady = false
    private var awaitingDirectSnapshot = false
    private var destroyingView = false
    private var screenStarted = false
    private var mirrorRequested = false
    private var mirrorGeneration: Int? = null
    private var directAspectRatio: Double? = null
    private var mirrorAspectRatio: Double? = null
    private var nextMirrorSize: Pair<Int, Int>? = null
    private var directPlaybackId by androidx.compose.runtime.mutableLongStateOf(0L)
    private var directStartupTimeout: Runnable? = null
    private var mirrorSurfaceTimeout: Runnable? = null
    private var directRequestedAtMs = 0L
    private val shownState = mutableStateOf(TvOverlayState())
    private var overlayState: TvOverlayState
        get() = shownState.value
        set(value) {
            val previous = shownState.value.screen
            shownState.value = value
            if (value.screen != previous) Log.i(PLAYBACK_DIAGNOSTICS_TAG, "route=screen show=${value.screen}")
        }
    // The surface shows a frame of the last video, which stays until the next one is ready.
    private var directFrameVisible = false

    private val overlaySettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        refreshAccessStatus()
        if (overlayState.overlayAccessGranted) setAutoOpenVisual(true)
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshAccessStatus()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingVideoSelect: Pair<Long, Long>? = null
    private var scanGeneration: Int? = null
    private val hidePlaybackControls = Runnable { dismissPlaybackControls() }
    private val endPlaybackHold = Runnable { releasePlaybackHold() }
    private var remoteUnavailable: Runnable? = null
    private val askForAccess = Runnable { requestNextAccess() }
    private val closeOverlayOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when {
                overlayState.visible -> setOverlayVisible(false)
                overlayState.showingVideoControls || overlayState.showingMirrorControls -> dismissPlaybackControls()
                overlayState.hold != null -> releasePlaybackHold()
                presentationCoordinator.state == PresentationState.MIRROR_ACTIVE ||
                    presentationCoordinator.state == PresentationState.MIRROR_WAITING_KEYFRAME -> {
                    // The phone must also know that its screen is no longer on the TV.
                    sessionConnection.stopMirroring()
                    audioConsumer.stop()
                    overlayState = overlayState.withMirrorLeft()
                    finishMirrorPresentation()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val createdAtMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT < 27) {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onBackPressedDispatcher.addCallback(this, closeOverlayOnBack)
        val retainedAudio = AudioContinuityService.claim()
        audioConsumer = retainedAudio?.second ?: OboeAudioConsumer(applicationContext)
        identityStore = ReceiverIdentityStore(this)
        val videoSettings = ReceiverVideoSettings.read(this)
        overlayState = overlayState.copy(
            receiverName = identityStore.readServiceName(),
            resolutionPreset = videoSettings.resolution,
            hevcEnabled = videoSettings.hevcEnabled,
            lastMirror = ReceiverVideoSettings.LastMirror.read(this),
            audioOffsetMs = audioConsumer.getAudioOffsetMs(),
            projectionHome = isProjectionHomeIntent(intent),
            autoStartReceiver = BootReceiver.isAutoStartEnabled(this),
            autoOpenVisual = getSharedPreferences("receiver_presentation", MODE_PRIVATE)
                .getBoolean("auto_open_visual", true)
        )
        refreshAccessStatus()
        updateScreenWake()

        // Two native SurfaceViews managed by SurfaceFlinger (zero OpenGL ES in v1.0)
        // to preserve direct Hardware Composer HDR10 / HLG / Dolby Vision passthrough.
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        mirrorSurfaceView = SurfaceView(this).apply {
            visibility = View.INVISIBLE
            holder.addCallback(surfaceCallback(isDirectSurface = false))
        }
        directSurfaceView = SurfaceView(this).apply {
            visibility = View.INVISIBLE
            holder.addCallback(surfaceCallback(isDirectSurface = true))
        }
        videoStartupCover = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val overlayComposeView = ComposeView(this).apply {
            setContent {
                TvTheme {
                    val audioGeneration = overlayState.audioGeneration
                    val item = directPlaybackId
                    TvOverlayMenu(
                        playbackId = item,
                        state = overlayState,
                        onOpenMenu = { setOverlayVisible(true) },
                        onCycleReceiverName = ::cycleReceiverName,
                        onToggleResolution = ::toggleResolutionPreset,
                        onToggleHevc = ::toggleHevcSetting,
                        onToggleAutoOpenVisual = ::toggleAutoOpenVisual,
                        onManageNotifications = ::manageNotifications,
                        onRequestBackgroundAccess = ::requestBackgroundAccess,
                        onToggleAutoStartReceiver = ::toggleAutoStartReceiver,
                        onAdjustAudioOffset = ::adjustAudioOffset,
                        onAudioCommand = { command -> sendAudioCommand(command, audioGeneration) },
                        onVideoCommand = { command ->
                            if (item == directPlaybackId && overlayState.showingDirectControls) sendVideoCommand(command)
                        },
                        onVideoToggle = { toggleVideoFromControls(item) },
                        onSeekTo = { position ->
                            if (item == directPlaybackId && overlayState.showingDirectControls) seekVideoTo(position)
                        },
                        onPlaybackInteraction = ::refreshPlaybackControlsTimeout
                    )
                }
            }
        }
        val matchParent = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        root.addView(mirrorSurfaceView, matchParent)
        root.addView(directSurfaceView, FrameLayout.LayoutParams(matchParent))
        root.addView(videoStartupCover, FrameLayout.LayoutParams(matchParent))
        root.addView(overlayComposeView, FrameLayout.LayoutParams(matchParent))
        root.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updateDirectSurfaceAspectRatio()
                fitSurface(mirrorSurfaceView, mirrorAspectRatio)
            }
        }
        setContentView(root)

        val retainedPlayback = DirectPlaybackService.claim()
        retainedPlayback?.let(directVideoModel::adopt)
        mirrorDecoder = MirrorDecoder(
            surfaceProvider = { mirrorSurfaceView.holder.surface },
            audioClockOffsetNs = audioConsumer::senderClockOffsetNs,
            onVideoSizeChanged = ::updateMirrorSurfaceAspectRatio,
            onFirstFrameRendered = {
                applyNextMirrorSize()
                if (!destroyingView && presentationCoordinator.onMirrorFrameRendered()) syncPresentationState()
            },
            onReport = { summary ->
                overlayState = overlayState.copy(lastMirror = summary)
                ReceiverVideoSettings.LastMirror.save(this, summary)
            },
            onRecovering = {
                if (!destroyingView && presentationCoordinator.onMirrorRecovering()) syncPresentationState()
            },
            onWaitingForKeyFrame = {
                if (!destroyingView && presentationCoordinator.onMirrorWaitingForKeyFrame()) {
                    syncPresentationState()
                }
            }
        )
        webVideoPlayer.attachView(directSurfaceView, object : WebVideoPlayer.ViewCallbacks {
            override fun onTelemetryChanged(telemetry: DirectPlaybackTelemetry) {
                if (::presentationCoordinator.isInitialized &&
                    presentationCoordinator.state == PresentationState.DIRECT_ACTIVE) {
                    val previousIntent = overlayState.videoControls?.playWhenReady
                    val previousControls = overlayState.showingVideoControls
                    overlayState = overlayState.withDirectTelemetry(telemetry)
                    if (previousControls != overlayState.showingVideoControls) updateBackHandling()
                    if (previousIntent != overlayState.videoControls?.playWhenReady) refreshPlaybackControlsTimeout()
                }
                if (::presentationCoordinator.isInitialized &&
                    canReportDirectPlayback() &&
                    ::sessionConnection.isInitialized && directPlaybackId > 0L) {
                    sessionConnection.updatePlaybackTelemetry(
                        directPlaybackId, telemetry, webVideoPlayer.checkpointPositionMs()
                    )
                }
            }

            override fun onVideoAspectChanged(playbackId: Long, aspectRatio: Double) {
                if (directPlaybackId != playbackId) return
                directAspectRatio = aspectRatio
                updateDirectSurfaceAspectRatio()
            }

            override fun onMediaReady(playbackId: Long) {
                if (presentationCoordinator.onDirectMediaReady(playbackId)) {
                    val elapsedMs = SystemClock.elapsedRealtime() - directRequestedAtMs
                    Log.i("TVPlayAir", "direct_startup outcome=ready playbackId=$playbackId elapsedMs=$elapsedMs")
                    syncPresentationState()
                    if (!overlayState.visible && !overlayState.showingDirectAudio) showVideoControls()
                    webVideoPlayer.exposeSystemControls(playbackId)
                    if (screenStarted) publishDirectPlayback()
                    saveDirectCheckpoint()
                }
            }

            override fun onPlaybackFinished(playbackId: Long) {
                val failed = webVideoPlayer.endedWithError
                val endedNaturally = webVideoPlayer.endedNaturally
                if (directPlaybackId == playbackId && failed) showPlaybackFailure()
                finishDirectVideo(playbackId, hold = !failed, endedNaturally = endedNaturally)
            }

            override fun onSystemPlaybackIntent(playbackId: Long, playWhenReady: Boolean) {
                if (directPlaybackId == playbackId) {
                    setDirectPlaybackIntent(if (playWhenReady) "play" else "pause")
                }
            }
        })
        presentationCoordinator = VideoPresentationCoordinator(
            mirrorEngine = mirrorDecoder,
            directEngine = webVideoPlayer,
            audioController = audioConsumer,
            surfaceController = this,
            onDeferredDirectFailure = ::finishDirectSession
        )

        sessionListener = object : SessionEventListener {
            override fun onReceiverAvailability(availability: ReceiverAvailability) {
                overlayState = overlayState.copy(
                    receiverAvailability = availability, network = localNetworkText(this@MainActivity)
                )
            }

            override fun onSharedMemoryReady(generationId: Int, activeDirectPlaybackId: Long) {
                sharedMemoryReady = true
                awaitingDirectSnapshot = activeDirectPlaybackId != 0L
                val retainedId = webVideoPlayer.playbackId
                val binder = sessionConnection.remoteBinder
                if (retainedId != null &&
                    (retainedId != activeDirectPlaybackId || binder != directVideoModel.sessionBinder)
                ) webVideoPlayer.stopAndClear()
                directVideoModel.sessionBinder = binder
                if (awaitingDirectSnapshot) {
                    audioConsumer.setPausedForExternalPlayer(true)
                } else if (!presentationCoordinator.hasDirectPlayback) {
                    audioConsumer.setPausedForExternalPlayer(false)
                }
                audioConsumer.setGeneration(generationId)
                if (mirrorRequested && !awaitingDirectSnapshot) {
                    presentationCoordinator.startMirror()
                    syncPresentationState()
                }
                if (overlayState.audioProjectionActive) {
                    audioConsumer.start(generationId)
                }
            }

            override fun onSharedMemoryDetached() {
                if (destroyingView) return
                sharedMemoryReady = false
                directVideoModel.sessionBinder = null
                awaitingDirectSnapshot = false
                mirrorRequested = false
                directPlaybackId = 0L
                cancelDirectStartupTimeout()
                cancelRemoteUnavailable()
                dismissPlaybackControls()
                releasePlaybackHold()
                presentationCoordinator.onSessionDied()
                overlayState = overlayState.withAudioStreamStopped().withPresentation(presentationCoordinator.state)
                    .copy(connectedClient = null, receiverAvailability = ReceiverAvailability.STARTING)
                updateScreenWake()
            }

            override fun onVideoConfigChanged(
                mimeType: String,
                width: Int,
                height: Int,
                generationId: Int,
                codecConfig: ByteArray,
                opensProjection: Boolean
            ) {
                nextMirrorSize = width to height
                if (presentationCoordinator.state != PresentationState.MIRROR_ACTIVE) applyNextMirrorSize()
                val reconfigured = mirrorDecoder.updateConfig(
                    MirrorVideoConfig(mimeType, width, height), generationId, codecConfig
                )
                mirrorGeneration = generationId
                mirrorRequested = true
                if (opensProjection && awaitingDirectSnapshot) {
                    awaitingDirectSnapshot = false
                    if (!presentationCoordinator.hasDirectPlayback) audioConsumer.setPausedForExternalPlayer(false)
                }
                if (sharedMemoryReady && !awaitingDirectSnapshot) {
                    if (opensProjection && !presentationCoordinator.hasDirectPlayback && overlayState.hold != null) {
                        mainHandler.removeCallbacks(endPlaybackHold)
                        overlayState = overlayState.withoutHold()
                    }
                    presentationCoordinator.startMirror(reconfigured, opensProjection)
                    if (!presentationCoordinator.hasDirectPlayback && directPlaybackId != 0L) {
                        finishDirectSession(directPlaybackId)
                    }
                }
                syncPresentationState()
            }

            override fun onDirectVideoUrl(video: DirectPlaybackStart) {
                val restoringMirror = awaitingDirectSnapshot && mirrorRequested
                awaitingDirectSnapshot = false
                startDirectVideo(video, restoringMirror)
            }

            override fun onDirectVideoCommand(command: String, value: Double, playbackId: Long) {
                if (directPlaybackId == 0L || directPlaybackId != playbackId) return
                if (!presentationCoordinator.hasDirectPlayback) return
                when (command) {
                    "play" -> presentationCoordinator.playDirect()
                    "pause" -> presentationCoordinator.pauseDirect()
                    "seek" -> presentationCoordinator.seekDirect(value)
                    "stop" -> finishDirectVideo(playbackId, hold = true, senderStop = true)
                }
                syncPresentationState()
            }

            override fun onClientConnected(
                clientName: String,
                dacpId: String,
                activeRemote: String
            ) {
                overlayState = overlayState.copy(connectedClient = clientName)
            }

            override fun onMirrorStreamEnded(generationId: Int) {
                if (mirrorGeneration == generationId) finishMirrorPresentation(hold = true)
            }

            override fun onAudioStreamStarted(generationId: Int) {
                val replacesHeldVideo = overlayState.holdsPicture
                mainHandler.removeCallbacks(endPlaybackHold)
                cancelRemoteUnavailable()
                if (awaitingDirectSnapshot && !presentationCoordinator.hasDirectPlayback) {
                    awaitingDirectSnapshot = false
                    audioConsumer.setPausedForExternalPlayer(false)
                }
                overlayState = overlayState.withAudioStreamStarted(generationId)
                if (replacesHeldVideo) hideAllSurfaces()
                updateBackHandling()
                updateScreenWake()
                audioConsumer.setGeneration(generationId)
                if (sharedMemoryReady) {
                    audioConsumer.start(generationId)
                }
                if (!screenStarted && directPlaybackId == 0L) handOffAudio()
            }

            override fun onAudioStreamStopped(generationId: Int) {
                if (generationId != 0 && overlayState.audioGeneration != null &&
                    overlayState.audioGeneration != generationId
                ) return
                audioConsumer.stop()
                val stopped = if (screenStarted && overlayState.showingAudio && overlayState.audioProjectionActive) {
                    startPlaybackHold()
                    overlayState.withAudioHeld(SystemClock.elapsedRealtime())
                } else overlayState.withAudioStreamStopped(generationId)
                overlayState = stopped.let { state ->
                    if (!mirrorRequested && !presentationCoordinator.hasDirectPlayback) {
                        state.copy(connectedClient = null)
                    } else {
                        state
                    }
                }
                updateBackHandling()
                updateScreenWake()
            }

            override fun onAudioControlsAvailable(available: Boolean) {
                overlayState = overlayState.copy(audioControlsAvailable = available)
            }

            override fun onNowPlaying(metadata: RaopNowPlaying?, generationId: Int) {
                // Metadata is not a transport stop signal: artwork/title may disappear
                // while the sender keeps its audio stream alive (including on lock).
                overlayState = overlayState.withNowPlaying(metadata, generationId)
                updateScreenWake()
            }
        }
        sessionConnection = retainedPlayback?.connection ?: retainedAudio?.first ?: SessionConnection(this)
        sessionConnection.replaceListener(sessionListener, replay = retainedPlayback != null || retainedAudio != null)
        pushAdvertisingConfig(overlayState)
        root.doOnPreDraw {
            root.post {
                if (!destroyingView && !isFinishing) {
                    Log.i(PLAYBACK_DIAGNOSTICS_TAG,
                        "route=startup event=ui_layout elapsedMs=${SystemClock.elapsedRealtime() - createdAtMs}")
                    sessionConnection.connect()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (audioHandedOff) {
            audioHandedOff = false
            val claimed = AudioContinuityService.claim()
            if (claimed?.first === sessionConnection) {
                sessionConnection.replaceListener(sessionListener, replay = true)
            } else {
                // Later music can play without this screen on a connection of its own.
                claimed?.second?.stop()
                claimed?.first?.close()
                // The service closes the connection when the music ends in the background.
                reopenSessionConnection()
            }
        }
        screenStarted = true
        sessionConnection.setProjectionVisible(true)
        if (directPlaybackId != 0L) publishDirectPlayback()
        // Leaving the screen hid the mirror surface. The phone kept sending its picture.
        if (mirrorRequested && sharedMemoryReady && !awaitingDirectSnapshot &&
            presentationCoordinator.state == PresentationState.IDLE
        ) {
            presentationCoordinator.startMirror()
        }
        syncPresentationState()
    }

    private fun reopenSessionConnection() {
        sessionListener.onSharedMemoryDetached()
        sessionConnection = SessionConnection(this, sessionListener)
        pushAdvertisingConfig(overlayState)
        sessionConnection.connect()
    }

    override fun onResume() {
        super.onResume()
        refreshAccessStatus()
        // The receiver starts after the first frame. A question on top of it must not delay that.
        mainHandler.removeCallbacks(askForAccess)
        mainHandler.postDelayed(askForAccess, 1_500L)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(askForAccess)
        pendingVideoSelect = null
        finishAudioScan()
        super.onPause()
    }

    override fun onStop() {
        saveDirectCheckpoint()
        screenStarted = false
        cancelRemoteUnavailable()
        dismissPlaybackControls()
        releasePlaybackHold()
        sessionConnection.setProjectionVisible(false)
        if (overlayState.audioProjectionActive && directPlaybackId == 0L) handOffAudio()
        super.onStop()
    }

    /** Without a foreground service, Android can freeze this process while music plays. */
    private fun handOffAudio() {
        if (audioHandedOff) return
        audioHandedOff = AudioContinuityService.retain(
            this, sessionConnection, audioConsumer, overlayState.audioGeneration
        )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val openDuringMirror = isSelectKey(keyCode) && !overlayState.visible &&
            presentationCoordinator.state == PresentationState.MIRROR_ACTIVE &&
            !overlayState.showingMirrorControls
        val openFromProjectionHome = isSelectKey(keyCode) && overlayState.projectionHome &&
            !overlayState.visible && overlayState.showHome
        if (isSettingsKey(keyCode) || openDuringMirror || openFromProjectionHome) {
            if (event?.repeatCount == 0) event.startTracking()
            return true
        }

        if (overlayState.visible) return super.onKeyDown(keyCode, event)

        if (presentationCoordinator.state == PresentationState.MIRROR_ACTIVE &&
            (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            overlayState = overlayState.copy(mirrorControlsVisible = true)
            refreshPlaybackControlsTimeout()
            return true
        }

        val inDirectMode = presentationCoordinator.hasDirectPlayback
        if (presentationCoordinator.state == PresentationState.DIRECT_ACTIVE &&
            !overlayState.showingDirectControls &&
            handleHiddenVideoControlsKey(keyCode, event)
        ) return true
        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (inDirectMode) {
                    if (event == null || event.repeatCount == 0) {
                        setDirectPlaybackIntent("toggle")
                    }
                } else {
                    sendAudioKey(DacpCommand.PLAY_PAUSE, event)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (inDirectMode) {
                    if (event == null || event.repeatCount == 0) setDirectPlaybackIntent("play")
                } else {
                    sendAudioKey(DacpCommand.PLAY, event)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (inDirectMode) {
                    if (event == null || event.repeatCount == 0) setDirectPlaybackIntent("pause")
                } else {
                    sendAudioKey(DacpCommand.PAUSE, event)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (inDirectMode) {
                    if ((event == null || event.repeatCount == 0) &&
                        presentationCoordinator.finishDirectPlayback(directPlaybackId)
                    ) {
                        finishDirectSession(directPlaybackId)
                    }
                } else {
                    sendAudioKey(DacpCommand.STOP, event)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (inDirectMode) sendVideoKey(DacpCommand.NEXT, event) else sendAudioKey(DacpCommand.NEXT, event)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (inDirectMode) sendVideoKey(DacpCommand.PREVIOUS, event)
                else sendAudioKey(DacpCommand.PREVIOUS, event)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (inDirectMode) {
                    if (presentationCoordinator.state == PresentationState.DIRECT_ACTIVE && !overlayState.showingDirectAudio) {
                        showVideoControls()
                    }
                } else {
                    startAudioScan(DacpCommand.BEGIN_FF, event)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (inDirectMode) {
                    if (presentationCoordinator.state == PresentationState.DIRECT_ACTIVE && !overlayState.showingDirectAudio) {
                        showVideoControls()
                    }
                } else {
                    startAudioScan(DacpCommand.BEGIN_REW, event)
                }
                return true
            }
        }

        return super.onKeyDown(keyCode, event)
    }

    private fun handleHiddenVideoControlsKey(keyCode: Int, event: KeyEvent?): Boolean {
        when {
            isSelectKey(keyCode) -> {
                if (event?.repeatCount == 0) {
                    event.startTracking()
                    pendingVideoSelect = event.downTime to directPlaybackId
                }
                return true
            }
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> Unit
            else -> return false
        }
        showVideoControls()
        return true
    }

    private fun showVideoControls() {
        if (presentationCoordinator.state != PresentationState.DIRECT_ACTIVE ||
            overlayState.visible || overlayState.directAudio != null
        ) return
        val telemetry = presentationCoordinator.directTelemetry()
        if (telemetry.audioOnly) return
        overlayState = overlayState.copy(videoControls = telemetry)
        updateBackHandling()
        refreshPlaybackControlsTimeout()
    }

    private fun refreshPlaybackControlsTimeout() {
        if (!overlayState.showingVideoControls && !overlayState.showingMirrorControls) return
        mainHandler.removeCallbacks(hidePlaybackControls)
        if (overlayState.showingMirrorControls || overlayState.videoControls?.playWhenReady == true) {
            mainHandler.postDelayed(hidePlaybackControls, 5_000L)
        }
    }

    private fun cancelRemoteUnavailable() {
        remoteUnavailable?.let(mainHandler::removeCallbacks)
        remoteUnavailable = null
    }

    /** The receiver looks for the remote control after a press, and sends the command when it answers. */
    private fun warnIfRemoteStaysUnavailable(playbackId: Long, generation: Int?) {
        cancelRemoteUnavailable()
        val warning = Runnable {
            remoteUnavailable = null
            val sameTarget = if (playbackId != 0L) {
                directPlaybackId == playbackId && presentationCoordinator.hasDirectPlayback
            } else {
                generation != null && overlayState.ownsAudioControl(generation)
            }
            if (screenStarted && !overlayState.visible && !overlayState.audioControlsAvailable && sameTarget) {
                Toast.makeText(this, R.string.audio_control_unavailable, Toast.LENGTH_LONG).show()
            }
        }
        remoteUnavailable = warning
        mainHandler.postDelayed(warning, 4_000L)
    }

    /** Only the app of the phone knows its playlist, so it changes the item of a video. */
    private fun sendVideoCommand(command: DacpCommand) {
        if (!presentationCoordinator.hasDirectPlayback) return
        if (!overlayState.audioControlsAvailable) {
            warnIfRemoteStaysUnavailable(directPlaybackId, null)
        }
        // Without an endpoint the receiver looks for the remote control again.
        sessionConnection.sendDacpCommand(null, command.wirePath)
        refreshPlaybackControlsTimeout()
    }

    private fun sendVideoKey(command: DacpCommand, event: KeyEvent?) {
        if (event == null || event.repeatCount == 0) sendVideoCommand(command)
    }

    private fun sendAudioCommand(command: DacpCommand, generation: Int?) {
        if (overlayState.hold != null || generation == null || !overlayState.ownsAudioControl(generation)) return
        if (!overlayState.canSendAudioControl(generation)) {
            warnIfRemoteStaysUnavailable(0L, generation)
        }
        // Without an endpoint the receiver looks for the remote control again.
        sessionConnection.sendDacpCommand(generation, command.wirePath)
        if (overlayState.showingMirrorControls) refreshPlaybackControlsTimeout()
    }

    private fun toggleVideoFromControls(playbackId: Long) {
        if (directPlaybackId != playbackId || !overlayState.showingDirectControls) return
        setDirectPlaybackIntent("toggle")
        refreshPlaybackControlsTimeout()
    }

    private fun seekVideoTo(positionSec: Double) {
        val telemetry = presentationCoordinator.directTelemetry()
        if (!telemetry.canSeek || !positionSec.isFinite() ||
            !telemetry.durationSec.isFinite() || telemetry.durationSec <= 0.0
        ) return
        presentationCoordinator.seekDirect(positionSec.coerceIn(0.0, telemetry.durationSec))
    }

    private fun dismissPlaybackControls() {
        mainHandler.removeCallbacks(hidePlaybackControls)
        if (overlayState.videoControls != null || overlayState.mirrorControlsVisible) {
            overlayState = overlayState.copy(videoControls = null, mirrorControlsVisible = false)
        }
        updateBackHandling()
    }

    /** A held key repeats. The iPhone must receive each remote command only once. */
    private fun sendAudioKey(command: DacpCommand, event: KeyEvent?) {
        if (event == null || event.repeatCount == 0) sendAudioCommand(command, overlayState.audioGeneration)
    }

    private fun startAudioScan(command: DacpCommand, event: KeyEvent?) {
        if (event != null && event.repeatCount != 0) return
        val generation = overlayState.audioGeneration ?: return
        if (overlayState.hold != null || !overlayState.ownsAudioControl(generation)) return
        scanGeneration = generation
        sendAudioCommand(command, generation)
    }

    private fun finishAudioScan() {
        val generation = scanGeneration ?: return
        scanGeneration = null
        if (overlayState.ownsAudioControl(generation)) sendAudioCommand(DacpCommand.PLAY_RESUME, generation)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
            finishAudioScan()
            return true
        }
        val pendingSelect = pendingVideoSelect
        if (event != null && isSelectKey(keyCode) && pendingSelect?.first == event.downTime) {
            pendingVideoSelect = null
            if (!event.isCanceled && !overlayState.visible && pendingSelect.second == directPlaybackId &&
                presentationCoordinator.state == PresentationState.DIRECT_ACTIVE
            ) {
                setDirectPlaybackIntent("toggle")
                showVideoControls()
            }
            return true
        }
        if (event?.isTracking == true && (isSettingsKey(keyCode) || isSelectKey(keyCode))) {
            if (!event.isCanceled) {
                val canOpenWithSelect = presentationCoordinator.state == PresentationState.MIRROR_ACTIVE ||
                    (overlayState.projectionHome && overlayState.showHome)
                if (isSettingsKey(keyCode) || canOpenWithSelect) {
                    setOverlayVisible(!isSettingsKey(keyCode) || !overlayState.visible)
                }
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        overlayState = overlayState.copy(projectionHome = isProjectionHomeIntent(intent))
    }

    private fun isProjectionHomeIntent(intent: Intent): Boolean =
        intent.hasCategory(Intent.CATEGORY_HOME) ||
            intent.component?.className == "${packageName}.ProjectionHome"

    private fun isSettingsKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS ||
            keyCode == KeyEvent.KEYCODE_INFO

    private fun isSelectKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER

    private fun setOverlayVisible(visible: Boolean) {
        if (overlayState.visible == visible) return
        overlayState = overlayState.copy(visible = visible)
        dismissPlaybackControls()
        updateScreenWake()
    }

    private fun cycleReceiverName() {
        val nextName = ReceiverIdentityHelper.nextReceiverName(
            current = overlayState.receiverName,
            systemDeviceName = identityStore.readSystemDeviceName()
        )
        val saved = identityStore.saveServiceName(nextName)
        overlayState = overlayState.copy(receiverName = saved)
        pushAdvertisingConfig(overlayState)
    }

    private fun toggleAutoStartReceiver() {
        val enabled = !overlayState.autoStartReceiver
        BootReceiver.setAutoStartEnabled(this, enabled)
        overlayState = overlayState.copy(autoStartReceiver = enabled)
    }

    private fun toggleAutoOpenVisual() {
        refreshAccessStatus()
        if (overlayState.overlayAccessGranted) {
            setAutoOpenVisual(!overlayState.autoOpenVisual)
            return
        }
        if (!openOverlayAccess()) {
            Toast.makeText(this, R.string.receiver_overlay_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Android can then restart the receiver in the background and does not close it to save energy. */
    private fun requestBackgroundAccess() {
        refreshAccessStatus()
        if (overlayState.backgroundAccessGranted) return
        if (!openBackgroundAccess()) {
            Toast.makeText(this, R.string.receiver_background_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    // The receiver is a server on the local network that must answer at any time.
    @SuppressLint("BatteryLife")
    private fun openBackgroundAccess(): Boolean =
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }.recoverCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }.isSuccess

    /** Asks once for each access that the receiver needs to work and open without this screen. */
    private fun requestNextAccess() {
        if (!overlayState.canPromptForAccess) return
        val prefs = getPreferences(MODE_PRIVATE)
        fun firstRequest(key: String): Boolean {
            if (prefs.getBoolean(key, false)) return false
            prefs.edit().putBoolean(key, true).apply()
            return true
        }
        // Returning from one question resumes this screen, which asks the next one.
        if (!overlayState.backgroundAccessGranted && firstRequest("background_access_requested") &&
            openBackgroundAccess()
        ) return
        if (!overlayState.overlayAccessGranted && firstRequest("overlay_access_requested") && openOverlayAccess()) {
            Toast.makeText(this, R.string.receiver_overlay_request, Toast.LENGTH_LONG).show()
        }
    }

    private fun openOverlayAccess(): Boolean = runCatching {
        overlaySettings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }.isSuccess

    private fun refreshAccessStatus() {
        val manager = getSystemService(NotificationManager::class.java)
        val channelEnabled = Build.VERSION.SDK_INT < 26 ||
            manager?.getNotificationChannel(SessionService.RECEIVER_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        overlayState = overlayState.copy(
            overlayAccessGranted = Settings.canDrawOverlays(this),
            lastReceiverExit = lastReceiverExit(this),
            network = localNetworkText(this),
            backgroundAccessGranted = getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(packageName) == true,
            notificationsEnabled = manager?.areNotificationsEnabled() == true &&
                channelEnabled
        )
    }

    private fun manageNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getPreferences(MODE_PRIVATE)
            val requested = prefs.getBoolean("notification_permission_requested", false)
            if (!requested || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                prefs.edit().putBoolean("notification_permission_requested", true).apply()
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager?.areNotificationsEnabled() == true &&
            manager.getNotificationChannel(SessionService.RECEIVER_CHANNEL_ID) != null
        ) {
            val channelSettings = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, SessionService.RECEIVER_CHANNEL_ID)
            if (runCatching { startActivity(channelSettings) }.isSuccess) return
        }

        runCatching {
            val settings = if (Build.VERSION.SDK_INT >= 26) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            } else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            startActivity(settings)
        }.recoverCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }.onFailure {
            Toast.makeText(this, R.string.receiver_notification_settings_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun setAutoOpenVisual(enabled: Boolean) {
        if (overlayState.autoOpenVisual == enabled) return
        overlayState = overlayState.copy(autoOpenVisual = enabled)
        getSharedPreferences("receiver_presentation", MODE_PRIVATE)
            .edit().putBoolean("auto_open_visual", enabled).apply()
        sessionConnection.setAutoOpenVisual(enabled)
    }

    private fun toggleResolutionPreset() {
        val next = overlayState.toggleResolution()
        applyVideoSettings(next)
    }

    private fun toggleHevcSetting() {
        val next = overlayState.toggleHevc()
        applyVideoSettings(next)
    }

    private fun applyVideoSettings(state: TvOverlayState) {
        overlayState = state
        ReceiverVideoSettings(state.resolutionPreset, state.hevcEnabled).save(this)
        pushAdvertisingConfig(state)
    }

    private fun pushAdvertisingConfig(state: TvOverlayState) {
        sessionConnection.configureAdvertising(
            state.resolutionPreset.width,
            state.resolutionPreset.height,
            state.hevcEnabled,
            state.receiverName
        )
    }

    private fun adjustAudioOffset(deltaMs: Int) {
        val next = overlayState.stepAudioOffset(deltaMs)
        if (next == overlayState) return
        overlayState = next
        audioConsumer.setAudioOffsetMs(next.audioOffsetMs)
    }

    private fun startDirectVideo(video: DirectPlaybackStart, mirrorAvailable: Boolean): Boolean {
        val id = video.playbackId
        if (video.url.isBlank() || !video.airPlayPosition.isFinite() || id <= 0L) {
            if (!presentationCoordinator.hasDirectPlayback) audioConsumer.setPausedForExternalPlayer(false)
            return false
        }
        if (directPlaybackId == id && presentationCoordinator.hasDirectPlayback) return true
        cancelRemoteUnavailable()
        dismissPlaybackControls()
        mainHandler.removeCallbacks(endPlaybackHold)
        // One change, so that the home screen never shows between two items.
        overlayState = overlayState.withoutHold().clearAudioMetadata()
            .copy(visible = false, directAudio = null)
            .withPresentation(PresentationState.SWITCHING_TO_DIRECT)
        if (!directFrameVisible) {
            directAspectRatio = null
            updateDirectSurfaceAspectRatio()
        }
        cancelDirectStartupTimeout()
        directPlaybackId = id
        directRequestedAtMs = SystemClock.elapsedRealtime()
        if (!presentationCoordinator.switchToDirectVideo(video, mirrorAvailable)) {
            finishDirectSession(id)
            return false
        }
        if (presentationCoordinator.state == PresentationState.SWITCHING_TO_DIRECT) {
            scheduleDirectStartupTimeout(id)
        }
        syncPresentationState()
        return true
    }

    private fun scheduleDirectStartupTimeout(id: Long) {
        cancelDirectStartupTimeout()
        val timeout = Runnable {
            if (screenStarted && presentationCoordinator.onDirectStartupTimeout(id)) {
                Log.w(PLAYBACK_DIAGNOSTICS_TAG, "route=direct id=$id event=startup_timeout")
                val elapsedMs = SystemClock.elapsedRealtime() - directRequestedAtMs
                Log.w("TVPlayAir", "direct_startup outcome=timeout playbackId=$id elapsedMs=$elapsedMs")
                showPlaybackFailure()
                finishDirectSession(id)
            }
        }
        directStartupTimeout = timeout
        mainHandler.postDelayed(timeout, DIRECT_STARTUP_TIMEOUT_MS)
    }

    private fun showPlaybackFailure() {
        if (screenStarted) Toast.makeText(this, R.string.video_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun canReportDirectPlayback(): Boolean =
        presentationCoordinator.state == PresentationState.DIRECT_ACTIVE ||
            presentationCoordinator.state == PresentationState.DIRECT_WITHOUT_SURFACE

    private fun setDirectPlaybackIntent(command: String) {
        if (directPlaybackId > 0L) {
            sessionConnection.setDirectPlaybackIntent(directPlaybackId, command)
        }
    }

    private fun publishDirectPlayback() {
        webVideoPlayer.systemSession?.let { DirectPlaybackService.publish(applicationContext, it) }
    }

    private fun saveDirectCheckpoint() {
        if (directPlaybackId <= 0L || !canReportDirectPlayback()) return
        sessionConnection.updatePlaybackTelemetry(
            directPlaybackId, presentationCoordinator.directTelemetry(), webVideoPlayer.checkpointPositionMs()
        )
    }

    /** With [hold], the last picture stays for a moment, in case a direct video follows. */
    private fun finishMirrorPresentation(hold: Boolean = false) {
        val holds = hold && screenStarted && presentationCoordinator.state == PresentationState.MIRROR_ACTIVE
        if (holds) overlayState = overlayState.withMirrorHeld()
        mirrorGeneration = null
        mirrorRequested = false
        if (!overlayState.audioProjectionActive) {
            overlayState = overlayState.copy(connectedClient = null)
        }
        presentationCoordinator.onMirrorDisconnected()
        if (holds) startPlaybackHold(MIRROR_HOLD_MS)
        syncPresentationState()
    }

    private fun finishDirectSession(playbackId: Long) = finishDirectSession(playbackId, endedNaturally = false)

    private fun finishDirectSession(playbackId: Long, endedNaturally: Boolean) {
        if (directPlaybackId != playbackId) return
        directPlaybackId = 0L
        sessionConnection.finishDirectPlayback(playbackId, endedNaturally)
        syncPresentationState()
    }

    /** With [hold], the last picture waits for the next item instead of the home screen. */
    private fun finishDirectVideo(
        playbackId: Long, hold: Boolean, senderStop: Boolean = false, endedNaturally: Boolean = false
    ) {
        if (directPlaybackId != playbackId || !presentationCoordinator.hasDirectPlayback) return
        if (hold && screenStarted) overlayState = overlayState.withVideoHeld()
        presentationCoordinator.finishDirectPlayback(playbackId, senderStop)
        finishDirectSession(playbackId, endedNaturally)
        if (overlayState.hold == null) return
        if (presentationCoordinator.state == PresentationState.IDLE) startPlaybackHold()
        else releasePlaybackHold()
    }

    private fun startPlaybackHold(durationMs: Long = PLAYBACK_HOLD_MS) {
        mainHandler.removeCallbacks(endPlaybackHold)
        mainHandler.postDelayed(endPlaybackHold, durationMs)
    }

    /** Nothing followed the last playback, or the person wants to leave it. */
    private fun releasePlaybackHold() {
        mainHandler.removeCallbacks(endPlaybackHold)
        if (overlayState.hold == null) return
        overlayState = overlayState.withoutHold()
        if (presentationCoordinator.state == PresentationState.IDLE ||
            presentationCoordinator.state == PresentationState.RECOVERING
        ) hideAllSurfaces()
        updateBackHandling()
        updateScreenWake()
    }

    private fun cancelDirectStartupTimeout() {
        directStartupTimeout?.let(mainHandler::removeCallbacks)
        directStartupTimeout = null
    }

    private fun syncPresentationState() {
        val state = presentationCoordinator.state
        if (state != PresentationState.SWITCHING_TO_DIRECT) cancelDirectStartupTimeout()
        if (state == PresentationState.SWITCHING_TO_MIRROR) {
            if (mirrorSurfaceTimeout == null) {
                val timeout = Runnable {
                    mirrorSurfaceTimeout = null
                    // Behind another app there is no surface. The mirroring waits for the screen.
                    if (screenStarted && presentationCoordinator.state == PresentationState.SWITCHING_TO_MIRROR) {
                        finishMirrorPresentation()
                    }
                }
                mirrorSurfaceTimeout = timeout
                mainHandler.postDelayed(timeout, 5_000L)
            }
        } else {
            mirrorSurfaceTimeout?.let(mainHandler::removeCallbacks)
            mirrorSurfaceTimeout = null
        }
        if ((state != PresentationState.DIRECT_ACTIVE && overlayState.videoControls != null) ||
            (state != PresentationState.MIRROR_ACTIVE && overlayState.mirrorControlsVisible)
        ) {
            dismissPlaybackControls()
        }
        audioConsumer.setLive(mirrorRequested && !presentationCoordinator.hasDirectPlayback)
        if (overlayState.presentationState != state) {
            overlayState = overlayState.withPresentation(state)
            if (state == PresentationState.RECOVERING) hideAllSurfaces()
        }
        if (state == PresentationState.DIRECT_ACTIVE) {
            overlayState = overlayState.withDirectTelemetry(presentationCoordinator.directTelemetry())
        }
        updateBackHandling()
        updateScreenWake()
    }

    private fun updateBackHandling() {
        val state = overlayState.presentationState
        closeOverlayOnBack.isEnabled = overlayState.visible ||
            overlayState.showingVideoControls ||
            overlayState.hold != null ||
            state == PresentationState.MIRROR_ACTIVE ||
            state == PresentationState.MIRROR_WAITING_KEYFRAME
    }

    private fun updateScreenWake() {
        val state = overlayState
        val keepScreenOn = !state.showStandby && !state.showingDirectAudio
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (keepScreenOn) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun updateDirectSurfaceAspectRatio() = fitSurface(directSurfaceView, directAspectRatio)

    /** While the phone turns, the last picture keeps its shape until the first one with the new size. */
    private fun applyNextMirrorSize() {
        nextMirrorSize?.let { (width, height) -> updateMirrorSurfaceAspectRatio(width, height) }
    }

    private fun updateMirrorSurfaceAspectRatio(videoWidth: Int, videoHeight: Int) {
        nextMirrorSize = null
        if (videoWidth > 0 && videoHeight > 0) {
            mirrorAspectRatio = videoWidth.toDouble() / videoHeight
            fitSurface(mirrorSurfaceView, mirrorAspectRatio)
        }
    }

    private fun fitSurface(surface: SurfaceView, aspectRatio: Double?) {
        val parent = surface.parent as? View
        val containerW = parent?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val containerH = parent?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val (width, height) = if (aspectRatio == null || containerW <= 0 || containerH <= 0) {
            ViewGroup.LayoutParams.MATCH_PARENT to ViewGroup.LayoutParams.MATCH_PARENT
        } else if (aspectRatio >= containerW.toDouble() / containerH) {
            containerW to (containerW / aspectRatio).toInt().coerceAtLeast(1)
        } else {
            (containerH * aspectRatio).toInt().coerceAtLeast(1) to containerH
        }
        val params = surface.layoutParams as? FrameLayout.LayoutParams
        if (params?.width != width || params.height != height) {
            surface.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
        }
    }

    override fun hasMirrorSurface(): Boolean = mirrorSurfaceView.holder.surface.isValid

    override fun hasDirectSurface(): Boolean = directSurfaceView.holder.surface.isValid

    override fun coverMirrorSurface() {
        videoStartupCover.visibility = View.VISIBLE
    }

    override fun revealMirrorSurface() {
        videoStartupCover.visibility = View.GONE
    }

    override fun showMirrorSurface() {
        directFrameVisible = false
        directSurfaceView.visibility = View.INVISIBLE
        videoStartupCover.visibility = View.VISIBLE
        mirrorSurfaceView.visibility = View.VISIBLE
    }

    override fun showDirectSurface() {
        videoStartupCover.visibility = if (directFrameVisible) View.GONE else View.VISIBLE
        mirrorSurfaceView.visibility = View.INVISIBLE
        directSurfaceView.visibility = View.VISIBLE
    }

    override fun revealDirectSurface() {
        directFrameVisible = !presentationCoordinator.directTelemetry().audioOnly
        videoStartupCover.visibility = View.GONE
    }

    override fun hideAllSurfaces() {
        if (overlayState.holdsPicture) return
        directFrameVisible = false
        mirrorSurfaceView.visibility = View.INVISIBLE
        directSurfaceView.visibility = View.INVISIBLE
        videoStartupCover.visibility = View.GONE
    }

    private fun surfaceCallback(isDirectSurface: Boolean) = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (destroyingView || !::presentationCoordinator.isInitialized) return
            if (isDirectSurface && presentationCoordinator.onDirectSurfaceCreated()) {
                directRequestedAtMs = SystemClock.elapsedRealtime()
                scheduleDirectStartupTimeout(directPlaybackId)
                syncPresentationState()
                webVideoPlayer.onOutputSurfaceRecreated()
            }
            if (!isDirectSurface && sharedMemoryReady && mirrorRequested && !awaitingDirectSnapshot) {
                presentationCoordinator.onMirrorSurfaceCreated()
                syncPresentationState()
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (isDirectSurface) directFrameVisible = false
            if (destroyingView || !::presentationCoordinator.isInitialized ||
                (isDirectSurface && isChangingConfigurations)
            ) return
            if (isDirectSurface && presentationCoordinator.hasDirectPlayback) {
                saveDirectCheckpoint()
                videoStartupCover.visibility = View.VISIBLE
            }
            presentationCoordinator.onSurfaceDestroyed(isDirectSurface)
            syncPresentationState()
        }
    }

    override fun onDestroy() {
        saveDirectCheckpoint()
        destroyingView = true
        presentationCoordinator.cancelPendingDirectHandoff()
        mirrorSurfaceTimeout?.let(mainHandler::removeCallbacks)
        mirrorSurfaceTimeout = null
        cancelDirectStartupTimeout()
        cancelRemoteUnavailable()
        mainHandler.removeCallbacks(hidePlaybackControls)
        mainHandler.removeCallbacks(endPlaybackHold)
        mainHandler.removeCallbacks(askForAccess)
        webVideoPlayer.detachView(directSurfaceView)
        val retainedByService = !isChangingConfigurations &&
            DirectPlaybackService.retain(DirectPlaybackService.RetainedPlayback(webVideoPlayer, sessionConnection))
        if (retainedByService) directVideoModel.relinquishPlayer()
        val audioRetained = !retainedByService && (audioHandedOff ||
            (overlayState.audioProjectionActive && AudioContinuityService.retain(
                this, sessionConnection, audioConsumer, overlayState.audioGeneration
            )))
        if (retainedByService || isChangingConfigurations) {
            mirrorDecoder.stopAndRelease()
            audioConsumer.stop()
        } else if (!audioRetained) {
            presentationCoordinator.onSessionDied()
        } else {
            mirrorDecoder.stopAndRelease()
        }
        if (!retainedByService && !audioRetained) sessionConnection.close()
        super.onDestroy()
    }
}
