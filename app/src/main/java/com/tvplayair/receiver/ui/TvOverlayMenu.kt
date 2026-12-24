package com.tvplayair.receiver.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import com.tvplayair.receiver.control.DacpCommand
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.PresentationState
import com.tvplayair.receiver.video.seekTarget
import com.tvplayair.receiver.video.timelineSeekStep
import java.util.Locale
import kotlinx.coroutines.delay

private val PanelText = Color(0xFFF2F2F2)
private val SecondaryText = Color(0xFFC4C7CF)
private val StandbyBackdrop = Brush.radialGradient(listOf(Color(0xFF1B2740), Color.Black), radius = 1600f)
private val VideoControlsScrim = Brush.verticalGradient(listOf(Color.Transparent, Color(0xE8000000)))
private const val SEEK_BUTTON_SEC = 10.0

@Composable
fun TvOverlayMenu(
    state: TvOverlayState,
    onOpenMenu: () -> Unit,
    onCycleReceiverName: () -> Unit,
    onToggleResolution: () -> Unit,
    onToggleHevc: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onManageNotifications: () -> Unit,
    onToggleAutoStartReceiver: () -> Unit,
    onAdjustAudioOffset: (Int) -> Unit,
    onAudioCommand: (DacpCommand) -> Unit,
    onVideoToggle: () -> Unit,
    onSeekTo: (Double) -> Unit,
    onPlaybackInteraction: () -> Unit
) {
    // Behind the settings the current screen stays visible without any focusable control.
    val interactive = !state.visible
    val direct = state.directAudio.takeIf { state.presentationState == PresentationState.DIRECT_ACTIVE }
    val remoteCommand = onAudioCommand.takeIf {
        state.audioGeneration?.let(state::canSendAudioControl) == true
    }
    Box(Modifier.fillMaxSize()) {
        when {
            direct != null || state.showingAudio -> {
                val remote = state.nowPlaying.takeIf { direct == null }
                TvNowPlayingScreen(
                    title = direct?.title ?: remote?.track?.title,
                    artist = direct?.artist ?: remote?.track?.artist,
                    artwork = if (direct != null) direct.artwork else remote?.artwork,
                    progress = remote?.progress
                ) {
                    if (interactive) {
                        val seek = direct?.let { rememberSeekPreview(it, onSeekTo) }
                        if (direct != null && seek != null && direct.hasDuration) PlaybackTimeline(direct, seek)
                        TvPlaybackControls(
                            telemetry = direct,
                            onToggle = onVideoToggle,
                            // Direct playback must never expose DACP controls from a previous audio session.
                            onAudioCommand = if (direct == null) remoteCommand else null,
                            seek = seek,
                            onOpenMenu = onOpenMenu
                        )
                    }
                }
            }
            state.showingMirrorControls -> {
                Box(
                    modifier = Modifier.fillMaxSize().onPreviewKeyEvent {
                        if (it.type == KeyEventType.KeyDown) onPlaybackInteraction()
                        false
                    }.padding(bottom = 32.dp),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    TvPlaybackControls(
                        telemetry = null,
                        onToggle = onVideoToggle,
                        onAudioCommand = remoteCommand,
                        onOpenMenu = onOpenMenu
                    )
                }
            }
            state.showingVideoControls -> {
                state.videoControls?.let { TvVideoControls(it, onVideoToggle, onSeekTo, onPlaybackInteraction) }
            }
            state.showStandby && !state.projectionHome -> TvStandbyScreen(state, interactive, onOpenMenu)
        }
        if (state.showingVideoLoading) VideoLoading(Modifier.align(Alignment.Center))
        if (state.visible) {
            TvSettingsPanel(
                state = state,
                onCycleReceiverName = onCycleReceiverName,
                onToggleResolution = onToggleResolution,
                onToggleHevc = onToggleHevc,
                onToggleAutoOpenVisual = onToggleAutoOpenVisual,
                onManageNotifications = onManageNotifications,
                onToggleAutoStartReceiver = onToggleAutoStartReceiver,
                onAdjustAudioOffset = onAdjustAudioOffset
            )
        }
    }
}

/** Collects quick or held presses and sends one seek when they stop. */
private class SeekPreview(
    private val telemetry: DirectPlaybackTelemetry,
    private val pendingSec: Double?,
    private val onPending: (Double) -> Unit
) {
    val positionSec: Double get() = pendingSec ?: telemetry.positionSec

    fun step(direction: Int) {
        timelineSeekStep(telemetry, direction, pendingSec)?.let(onPending)
    }

    fun skip(deltaSec: Double) {
        seekTarget(telemetry, pendingSec, deltaSec)?.let(onPending)
    }

    fun seekTo(positionSec: Double) = onPending(positionSec)
}

@Composable
private fun rememberSeekPreview(telemetry: DirectPlaybackTelemetry, onSeekTo: (Double) -> Unit): SeekPreview {
    // A new duration means another item. Its position must not inherit a pending seek.
    var pending by remember(telemetry.durationSec) { mutableStateOf<Double?>(null) }
    LaunchedEffect(pending) {
        val target = pending ?: return@LaunchedEffect
        delay(300)
        onSeekTo(target)
        // Keep the target on screen until the player reports its new position.
        delay(1_200)
        pending = null
    }
    return SeekPreview(telemetry, pending) { pending = it }
}

private val DirectPlaybackTelemetry.hasDuration: Boolean
    get() = durationSec.isFinite() && durationSec > 0.0

@Composable
private fun VideoLoading(modifier: Modifier) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // Short interruptions should not flash an indicator.
        delay(400)
        show = true
    }
    if (!show) return
    val turn by rememberInfiniteTransition(label = "loading").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1_000, easing = LinearEasing)),
        label = "loading"
    )
    Column(
        modifier = modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .padding(horizontal = 28.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Canvas(Modifier.size(40.dp)) {
            val width = 4.dp.toPx()
            rotate(turn) {
                drawArc(
                    color = Color.White,
                    startAngle = 0f,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = Offset(width / 2, width / 2),
                    size = Size(size.width - width, size.height - width),
                    style = Stroke(width, cap = StrokeCap.Round)
                )
            }
        }
        Text(
            stringResource(R.string.video_loading),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = PanelText,
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

@Composable
private fun TvVideoControls(
    telemetry: DirectPlaybackTelemetry,
    onToggle: () -> Unit,
    onSeekTo: (Double) -> Unit,
    onInteraction: () -> Unit
) {
    val seek = rememberSeekPreview(telemetry, onSeekTo)
    Box(
        Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown) onInteraction()
            false
        },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier.fillMaxWidth()
                .background(VideoControlsScrim)
                .padding(start = 48.dp, end = 48.dp, top = 64.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val cover = rememberUniformArtwork(telemetry.artwork, 60.dp)
                if (cover != null) AlbumCover(cover, 60.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        text = telemetry.title ?: stringResource(R.string.video_playback),
                        color = PanelText,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val details = listOfNotNull(telemetry.artist, telemetry.album)
                        .distinct().filter { it != telemetry.title }
                    if (details.isNotEmpty()) {
                        Text(
                            details.joinToString(" · "),
                            color = SecondaryText,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (telemetry.livePositionSec != null) {
                    Text(
                        stringResource(R.string.video_live),
                        color = PanelText,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
            if (telemetry.hasDuration) PlaybackTimeline(telemetry, seek)
            TvPlaybackControls(telemetry, onToggle, Modifier.align(Alignment.CenterHorizontally), seek = seek)
        }
    }
}

@Composable
private fun PlaybackTimeline(telemetry: DirectPlaybackTelemetry, seek: SeekPreview) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(videoTime(seek.positionSec), color = PanelText, style = MaterialTheme.typography.labelLarge)
        PlaybackProgress(telemetry, seek, Modifier.weight(1f))
        Text(videoTime(telemetry.durationSec), color = SecondaryText, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun PlaybackProgress(telemetry: DirectPlaybackTelemetry, seek: SeekPreview, modifier: Modifier) {
    val progress = (seek.positionSec / telemetry.durationSec).toFloat()
        .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val label = stringResource(R.string.video_timeline)
    val accent = MaterialTheme.colorScheme.primary
    var focused by remember { mutableStateOf(false) }
    val interaction = if (telemetry.canSeek) {
        Modifier.onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown) seek.step(direction)
            true
        }.onFocusChanged { focused = it.isFocused }.focusable()
    } else Modifier
    Canvas(
        modifier.height(24.dp).then(interaction).semantics {
            contentDescription = label
            progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
            if (telemetry.canSeek) {
                setProgress { fraction ->
                    if (!fraction.isFinite()) false else {
                        seek.seekTo(fraction.coerceIn(0f, 1f) * telemetry.durationSec)
                        true
                    }
                }
            }
        }
    ) {
        val track = (if (focused) 8.dp else 4.dp).toPx()
        val y = size.height / 2
        val start = track / 2
        val end = size.width - track / 2
        val x = start + (end - start) * progress
        drawLine(Color.White.copy(alpha = 0.3f), Offset(start, y), Offset(end, y), track, StrokeCap.Round)
        drawLine(if (focused) accent else Color.White, Offset(start, y), Offset(x, y), track, StrokeCap.Round)
        if (focused) drawCircle(Color.White, 10.dp.toPx(), Offset(x, y))
    }
}

@Composable
private fun TvPlaybackControls(
    telemetry: DirectPlaybackTelemetry?,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onAudioCommand: ((DacpCommand) -> Unit)? = null,
    seek: SeekPreview? = null,
    onOpenMenu: (() -> Unit)? = null
) {
    val initialFocus = remember { FocusRequester() }
    val canToggle = telemetry != null || onAudioCommand != null
    if (!canToggle && onOpenMenu == null) return
    LaunchedEffect(canToggle) { initialFocus.requestFocus() }
    val canSkip = telemetry?.canSeek == true && telemetry.hasDuration && seek != null
    TvMediaControlGroup(modifier) {
        // Only expose remote transport commands when the active session supports DACP.
        if (onAudioCommand != null) {
            TvMediaControl(R.drawable.ic_tv_previous, stringResource(R.string.audio_previous), {
                onAudioCommand(DacpCommand.PREVIOUS)
            })
        }
        if (canSkip) {
            TvMediaControl(R.drawable.ic_tv_replay_10, stringResource(R.string.video_back_10), {
                seek?.skip(-SEEK_BUTTON_SEC)
            })
        }
        if (canToggle) {
            val (label, icon) = when (telemetry?.playWhenReady) {
                true -> R.string.video_pause to R.drawable.ic_tv_pause
                false -> R.string.video_play to R.drawable.ic_tv_play
                null -> R.string.audio_play_pause to R.drawable.ic_tv_play_pause
            }
            TvMediaControl(
                icon = icon,
                label = stringResource(label),
                onClick = {
                    if (telemetry != null) onToggle() else onAudioCommand?.invoke(DacpCommand.PLAY_PAUSE)
                },
                modifier = Modifier.focusRequester(initialFocus),
                primary = true
            )
        }
        if (canSkip) {
            TvMediaControl(R.drawable.ic_tv_forward_10, stringResource(R.string.video_forward_10), {
                seek?.skip(SEEK_BUTTON_SEC)
            })
        }
        if (onAudioCommand != null) {
            TvMediaControl(R.drawable.ic_tv_next, stringResource(R.string.audio_next), {
                onAudioCommand(DacpCommand.NEXT)
            })
        }
        if (onOpenMenu != null) {
            TvMediaControl(
                icon = R.drawable.ic_tv_settings,
                label = stringResource(R.string.settings_title),
                onClick = onOpenMenu,
                modifier = if (canToggle) Modifier else Modifier.focusRequester(initialFocus)
            )
        }
    }
}

private fun videoTime(seconds: Double): String = playbackTime(seconds.toLong().coerceAtLeast(0L))

internal fun playbackTime(total: Long): String {
    return if (total >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    } else {
        String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
    }
}

@Composable
private fun TvStandbyScreen(state: TvOverlayState, interactive: Boolean, onOpenMenu: () -> Unit) {
    val status = state.standbyStatusText
    val statusColor = when (status) {
        R.string.receiver_connected, R.string.receiver_airplay_ready -> Color(0xFF9FE5BE)
        R.string.receiver_unavailable, R.string.receiver_network_unavailable -> Color(0xFFFFBE98)
        else -> Color(0xFFACCBFF)
    }
    Box(
        modifier = Modifier.fillMaxSize().background(StandbyBackdrop)
            .padding(horizontal = 58.dp, vertical = 28.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Column(
            modifier = Modifier.widthIn(max = 560.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Icon(
                painterResource(R.drawable.ic_tv_airplay),
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = Color.White
            )
            Text(
                text = state.receiverName,
                style = MaterialTheme.typography.displayMedium,
                color = PanelText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(10.dp).background(statusColor, CircleShape))
                Text(stringResource(status), color = PanelText, style = MaterialTheme.typography.titleMedium)
            }
            Text(
                stringResource(R.string.standby_help),
                color = SecondaryText,
                style = MaterialTheme.typography.bodyLarge
            )
            // Keep the space so the text does not move when the settings open.
            Box(Modifier.padding(top = 8.dp).height(48.dp)) {
                if (interactive) SettingsButton(onOpenMenu)
            }
        }
    }
}

@Composable
private fun SettingsButton(onClick: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Button(onClick = onClick, modifier = Modifier.focusRequester(focus)) {
        Icon(painterResource(R.drawable.ic_tv_settings), contentDescription = null, modifier = Modifier.size(20.dp))
        Text(stringResource(R.string.settings_title), Modifier.padding(start = 8.dp))
    }
}
