package com.tvplayair.receiver.ui

import com.tvplayair.receiver.network.ResolutionPreset

import com.tvplayair.receiver.R
import com.tvplayair.receiver.audio.OboeAudioConsumer
import com.tvplayair.receiver.session.RaopNowPlaying
import com.tvplayair.receiver.session.ReceiverAvailability
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.PresentationState

/** What stays on screen for a moment after a playback ends, because the next one often follows. */
enum class PlaybackHold { VIDEO, AUDIO, MIRROR }

internal const val PLAYBACK_HOLD_MS = 8_000L

/** iOS closes mirroring just before it opens a direct video. */
internal const val MIRROR_HOLD_MS = 1_500L

data class TvOverlayState(
    val visible: Boolean = false,
    val resolutionPreset: ResolutionPreset = ResolutionPreset.UHD_4K,
    val hevcEnabled: Boolean = true,
    val autoOpenVisual: Boolean = false,
    val overlayAccessGranted: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val backgroundAccessGranted: Boolean = false,
    val lastReceiverExit: String? = null,
    val lastMirror: String? = null,
    val network: String? = null,
    val autoStartReceiver: Boolean = true,
    val audioOffsetMs: Int = 0,
    val presentationState: PresentationState = PresentationState.IDLE,
    val connectedClient: String? = null,
    val receiverName: String = "TVPlayAir",
    val receiverAvailability: ReceiverAvailability = ReceiverAvailability.STARTING,
    val projectionHome: Boolean = false,
    val audioGeneration: Int? = null,
    val audioControlsAvailable: Boolean = false,
    val nowPlaying: RaopNowPlaying? = null,
    val directAudio: DirectPlaybackTelemetry? = null,
    val mirrorControlsVisible: Boolean = false,
    val videoControls: DirectPlaybackTelemetry? = null,
    val hold: PlaybackHold? = null,
    private val directBuffering: Boolean = false,
    private val awaitingAudioPresentation: Boolean = false,
    private val pendingNowPlaying: RaopNowPlaying? = null
) {
    internal val autoOpenSettingText: Int
        get() = when {
            !overlayAccessGranted -> R.string.receiver_access_required
            autoOpenVisual -> R.string.receiver_setting_on
            else -> R.string.receiver_setting_off
        }

    internal val standbyStatusText: Int
        get() = if (connectedClient != null) R.string.receiver_connected else when (receiverAvailability) {
            ReceiverAvailability.STARTING -> R.string.receiver_starting
            ReceiverAvailability.AVAILABLE -> R.string.receiver_airplay_ready
            ReceiverAvailability.UNAVAILABLE -> R.string.receiver_unavailable
            ReceiverAvailability.NETWORK_UNAVAILABLE -> R.string.receiver_network_unavailable
        }

    companion object {
        const val OFFSET_STEP_MS = 10
    }

    val showStandby: Boolean
        get() = presentationState == PresentationState.IDLE ||
            presentationState == PresentationState.RECOVERING ||
            presentationState == PresentationState.MIRROR_WAITING_KEYFRAME

    val audioProjectionActive: Boolean
        get() = audioGeneration != null

    val showingAudio: Boolean
        get() = showStandby && hold != PlaybackHold.MIRROR && (audioProjectionActive || nowPlaying != null || hold == PlaybackHold.AUDIO)

    /** The last picture of a video or of a phone stays on screen. */
    val holdsPicture: Boolean
        get() = hold == PlaybackHold.VIDEO || hold == PlaybackHold.MIRROR

    internal val canPromptForAccess: Boolean get() = showHome && !visible && !projectionHome

    val showHome: Boolean
        get() = showStandby && !showingAudio && hold == null

    /** A stream without video that plays through the video player, also while it is held. */
    val visibleDirectAudio: DirectPlaybackTelemetry?
        get() = directAudio.takeIf {
            presentationState == PresentationState.DIRECT_ACTIVE || (hold == PlaybackHold.VIDEO && !showingAudio)
        }

    /** The name of the current screen for the diagnostics and the tests. */
    internal val screen: String
        get() = when {
            showingAudio || visibleDirectAudio != null -> "audio"
            hold != null -> "held"
            showHome -> "home"
            showingVideoLoading -> "loading"
            else -> "video"
        }

    val showingDirectAudio: Boolean
        get() = !visible && presentationState == PresentationState.DIRECT_ACTIVE && directAudio != null

    /** The screen is black or frozen while the video starts or refills its buffer. */
    val showingVideoLoading: Boolean
        get() = presentationState == PresentationState.SWITCHING_TO_DIRECT ||
            (presentationState == PresentationState.DIRECT_ACTIVE && directBuffering && directAudio == null)

    val showingMirrorControls: Boolean
        get() = !visible && presentationState == PresentationState.MIRROR_ACTIVE && mirrorControlsVisible

    val showingDirectControls: Boolean
        get() = showingDirectAudio || showingVideoControls

    val showingVideoControls: Boolean
        get() = !visible && presentationState == PresentationState.DIRECT_ACTIVE &&
            directAudio == null && videoControls != null

    fun withDirectTelemetry(telemetry: DirectPlaybackTelemetry): TvOverlayState =
        if (presentationState != PresentationState.DIRECT_ACTIVE) this else copy(
            directAudio = telemetry.takeIf { it.audioOnly },
            directBuffering = telemetry.isBuffering,
            videoControls = telemetry.takeIf { !it.audioOnly && videoControls != null }
        )

    fun withPresentation(state: PresentationState): TvOverlayState {
        val showAudio = state == PresentationState.IDLE || state == PresentationState.RECOVERING ||
            state == PresentationState.MIRROR_WAITING_KEYFRAME
        val enteringVideo = state != presentationState &&
            (state == PresentationState.SWITCHING_TO_DIRECT ||
                state == PresentationState.SWITCHING_TO_MIRROR ||
                state == PresentationState.MIRROR_PREPARING ||
                state == PresentationState.MIRROR_RECOVERING ||
                state == PresentationState.MIRROR_ACTIVE ||
                state == PresentationState.DIRECT_ACTIVE && showStandby)
        val enteringMirror = enteringVideo && state != PresentationState.SWITCHING_TO_DIRECT &&
            state != PresentationState.DIRECT_ACTIVE
        return copy(
            visible = visible && !enteringVideo,
            presentationState = state,
            // The new picture of the phone replaces what the last playback left on screen.
            hold = hold.takeUnless { enteringMirror || state == PresentationState.RECOVERING },
            nowPlaying = if (showAudio) pendingNowPlaying ?: nowPlaying else null,
            directAudio = directAudio.takeIf { state == PresentationState.DIRECT_ACTIVE || hold == PlaybackHold.VIDEO },
            directBuffering = directBuffering && state == PresentationState.DIRECT_ACTIVE,
            mirrorControlsVisible = mirrorControlsVisible && state == PresentationState.MIRROR_ACTIVE,
            videoControls = videoControls.takeIf { state == PresentationState.DIRECT_ACTIVE },
            awaitingAudioPresentation = awaitingAudioPresentation && !showAudio,
            pendingNowPlaying = pendingNowPlaying.takeUnless { showAudio }
        )
    }

    /** The buttons stay visible while the TV looks for the remote control of the sender. */
    fun ownsAudioControl(generation: Int): Boolean =
        audioGeneration == generation &&
            (showStandby || presentationState == PresentationState.MIRROR_ACTIVE)

    fun canSendAudioControl(generation: Int): Boolean = audioControlsAvailable && ownsAudioControl(generation)

    fun withAudioStreamStarted(generation: Int): TvOverlayState = copy(
        audioGeneration = generation,
        awaitingAudioPresentation = !showStandby,
        // The held song belongs to the previous stream.
        nowPlaying = nowPlaying.takeIf { hold == null },
        directAudio = directAudio.takeIf { hold == null },
        hold = null
    )

    fun withVideoHeld(): TvOverlayState = copy(
        hold = PlaybackHold.VIDEO,
        videoControls = null,
        directAudio = directAudio?.copy(
            isPlaying = false,
            isBuffering = false,
            playWhenReady = false,
            rate = 0f,
            canSeek = false
        )
    )

    /** The sound of the phone can outlive its picture for a moment. It is not a song to show. */
    fun withMirrorHeld(): TvOverlayState = copy(hold = PlaybackHold.MIRROR)

    /** Keeps the last song on screen without its stream. */
    fun withAudioHeld(nowMs: Long): TvOverlayState = copy(
        hold = PlaybackHold.AUDIO,
        audioGeneration = null,
        audioControlsAvailable = false,
        nowPlaying = nowPlaying?.let { it.copy(progress = it.progress?.pausedAt(nowMs)) },
        awaitingAudioPresentation = false,
        pendingNowPlaying = null
    )

    /** The person left the mirroring. The sound of the phone ends with it and is not a song to show. */
    fun withMirrorLeft(): TvOverlayState = withAudioStreamStopped().copy(hold = null)

    fun withoutHold(): TvOverlayState = if (hold == null) this else copy(
        hold = null,
        nowPlaying = nowPlaying.takeIf { audioProjectionActive },
        directAudio = null
    )

    fun withAudioStreamStopped(generationId: Int? = null): TvOverlayState =
        if (generationId != null && generationId != 0 && audioGeneration != null && audioGeneration != generationId) {
            this
        } else {
            clearAudioMetadata().copy(
                audioGeneration = null,
                audioControlsAvailable = false
            )
        }

    fun withNowPlaying(metadata: RaopNowPlaying?, generationId: Int? = null): TvOverlayState =
        if (audioGeneration == null || (generationId != null && generationId != 0 && audioGeneration != generationId)) {
            this
        } else when {
            // The sender clears its metadata when its stream ends.
            hold == PlaybackHold.AUDIO && metadata == null -> this
            showStandby -> copy(nowPlaying = metadata)
            awaitingAudioPresentation -> copy(pendingNowPlaying = metadata)
            else -> this
        }

    fun clearAudioMetadata(): TvOverlayState = copy(
        nowPlaying = null,
        awaitingAudioPresentation = false,
        pendingNowPlaying = null
    )

    fun stepAudioOffset(deltaMs: Int): TvOverlayState = copy(
        audioOffsetMs = (audioOffsetMs + deltaMs).coerceIn(
            OboeAudioConsumer.MIN_OFFSET_MS,
            OboeAudioConsumer.MAX_OFFSET_MS
        )
    )

    fun toggleResolution(): TvOverlayState = copy(resolutionPreset = resolutionPreset.next())

    fun toggleHevc(): TvOverlayState = copy(hevcEnabled = !hevcEnabled)
}
