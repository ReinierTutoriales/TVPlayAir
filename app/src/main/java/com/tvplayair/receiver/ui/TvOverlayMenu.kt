package com.tvplayair.receiver.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import com.tvplayair.receiver.control.DacpCommand
import com.tvplayair.receiver.video.DirectPlaybackTelemetry
import com.tvplayair.receiver.video.timelineSeekStep
import java.util.Locale
import kotlinx.coroutines.delay

private val PanelText = Color(0xFFF2F2F2)
private val SecondaryText = Color(0xFFC4C7CF)
private val VideoControlsScrim =
    Brush.verticalGradient(0f to Color.Transparent, 0.4f to Color(0x99000000), 1f to Color(0xF2000000))

@Composable
fun TvOverlayMenu(
    playbackId: Long,
    state: TvOverlayState,
    onOpenMenu: () -> Unit,
    onCycleReceiverName: () -> Unit,
    onToggleResolution: () -> Unit,
    onToggleHevc: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onManageNotifications: () -> Unit,
    onRequestBackgroundAccess: () -> Unit,
    onToggleAutoStartReceiver: () -> Unit,
    onAdjustAudioOffset: (Int) -> Unit,
    onAudioCommand: (DacpCommand) -> Unit,
    onVideoCommand: (DacpCommand) -> Unit,
    onVideoToggle: () -> Unit,
    onSeekTo: (Double) -> Unit,
    onPlaybackInteraction: () -> Unit
) {
    // Behind the settings the current screen stays visible without any focusable control.
    val interactive = !state.visible
    val direct = state.visibleDirectAudio
    val thumbnail = remember(playbackId) { VideoThumbnail() }
    Box(Modifier.fillMaxSize()) {
        when {
            direct != null || state.showingAudio -> {
                val remote = state.nowPlaying.takeIf { direct == null }
                TvNowPlayingScreen(
                    title = direct?.title ?: remote?.track?.title,
                    artist = direct?.artist ?: remote?.track?.artist,
                    album = direct?.album ?: remote?.track?.album,
                    artwork = if (direct != null) direct.artwork else remote?.artwork,
                    progress = remote?.progress
                ) {
                    if (interactive) {
                        val seek = direct?.let { rememberSeekPreview(playbackId, it, onSeekTo) }
                        if (direct != null && seek != null && direct.hasDuration) PlaybackTimeline(direct, seek)
                        TvPlaybackControls(
                            telemetry = direct,
                            onToggle = onVideoToggle,
                            onRemoteCommand = if (direct == null) onAudioCommand else onVideoCommand,
                            audioRunning = remote?.progress?.running,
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
                    }.padding(horizontal = 56.dp, vertical = 32.dp),
                    contentAlignment = Alignment.BottomCenter
                ) {
                    TvPlaybackControls(
                        telemetry = null,
                        onToggle = onVideoToggle,
                        onRemoteCommand = onAudioCommand.takeIf { state.audioProjectionActive },
                        onOpenMenu = onOpenMenu
                    )
                }
            }
            state.showingVideoControls -> {
                state.videoControls?.let {
                    TvVideoControls(thumbnail, playbackId, it, onVideoToggle, onVideoCommand, onSeekTo, onPlaybackInteraction, onOpenMenu)
                }
            }
            state.showHome && !state.projectionHome -> TvStandbyScreen(
                state, interactive, onCycleReceiverName, onToggleAutoOpenVisual, onOpenMenu
            )
        }
        // A held picture that nothing follows must not look stuck, but the next item usually takes a moment.
        val waiting = state.holdsPicture && !state.showingAudio && direct == null
        if (state.showingVideoLoading || waiting) {
            VideoLoading(Modifier.align(Alignment.Center), delayMs = if (waiting) 1_200 else 400)
        }
        if (state.visible) {
            TvSettingsPanel(
                state = state,
                onCycleReceiverName = onCycleReceiverName,
                onToggleResolution = onToggleResolution,
                onToggleHevc = onToggleHevc,
                onToggleAutoOpenVisual = onToggleAutoOpenVisual,
                onManageNotifications = onManageNotifications,
                onRequestBackgroundAccess = onRequestBackgroundAccess,
                onToggleAutoStartReceiver = onToggleAutoStartReceiver,
                onAdjustAudioOffset = onAdjustAudioOffset
            )
        }
    }
}

/** Collects quick or held presses and sends one seek when they stop. */
internal class SeekPreview(
    private val telemetry: DirectPlaybackTelemetry,
    // Not only its value: the next press can come before the screen is drawn again.
    private val pendingSec: MutableState<Double?>,
    private val dispatched: MutableState<Boolean> = mutableStateOf(false),
    private val send: (Double) -> Unit = {}
) {
    private fun bounded(position: Double): Double? {
        val duration = telemetry.durationSec
        if (!telemetry.canSeek || !duration.isFinite() || duration <= 0 || !position.isFinite()) return null
        return position.coerceIn(0.0, duration)
    }

    val positionSec: Double get() = pendingSec.value?.let(::bounded) ?: telemetry.positionSec

    fun step(direction: Int, repeatCount: Int) {
        timelineSeekStep(telemetry, direction, positionSec, repeatCount)?.let(::seekTo)
    }

    fun seekTo(positionSec: Double) {
        val target = bounded(positionSec) ?: return
        if (pendingSec.value == target) return
        dispatched.value = false
        pendingSec.value = target
    }

    fun commit() {
        val target = pendingSec.value?.let(::bounded) ?: return
        if (dispatched.value) return
        dispatched.value = true
        send(target)
    }
}

@Composable
private fun rememberSeekPreview(playbackId: Long, telemetry: DirectPlaybackTelemetry, onSeekTo: (Double) -> Unit): SeekPreview {
    // Two items can have the same duration. A live window can change length within one item.
    val pending = remember(playbackId, telemetry.canSeek) { mutableStateOf<Double?>(null) }
    val dispatched = remember(playbackId, telemetry.canSeek) { mutableStateOf(false) }
    val preview = SeekPreview(telemetry, pending, dispatched, onSeekTo)
    val latestPreview by rememberUpdatedState(preview)
    LaunchedEffect(playbackId, pending.value, dispatched.value) {
        val target = pending.value ?: return@LaunchedEffect
        if (!dispatched.value) {
            // Some remotes lose KeyUp when focus changes.
            delay(300)
            if (pending.value == target) latestPreview.commit()
        } else {
            delay(1_200)
            if (pending.value == target && dispatched.value) pending.value = null
        }
    }
    return preview
}

private val DirectPlaybackTelemetry.hasDuration: Boolean
    get() = durationSec.isFinite() && durationSec > 0.0

@Composable
private fun VideoLoading(modifier: Modifier, delayMs: Long) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(delayMs) {
        // Short interruptions should not flash an indicator.
        delay(delayMs)
        show = true
    }
    if (!show) return
    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), RoundedCornerShape(28.dp))
            .padding(horizontal = 32.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        CircularWavyProgressIndicator(
            color = MaterialTheme.colorScheme.primary,
            trackColor = Color.White.copy(alpha = 0.2f)
        )
        Text(
            stringResource(R.string.video_loading),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = PanelText,
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

/** Keep one small image for this playback while the controls are hidden. */
private class VideoThumbnail {
    private var cached: Pair<ArtworkKey, ImageBitmap>? = null
    private var pixels = 0
    private var source = java.lang.ref.WeakReference<ByteArray>(null)

    @Composable
    fun image(bytes: ByteArray?): ImageBitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        val side = with(LocalDensity.current) { 60.dp.roundToPx() }
        if (source.get() === bytes && side == pixels) return cached?.second
        var shown by remember(bytes, side) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(bytes, side) {
            val key = withContext(Dispatchers.Default) { bytes.artworkKey() }
            val hit = cached?.takeIf { it.first == key && pixels == side }
            if (hit != null) {
                shown = hit.second
            } else {
                val image = withContext(Dispatchers.Default) { decodeArtworkSquare(bytes, side)?.asImageBitmap() }
                pixels = side
                cached = image?.let { key to it }
                shown = image
            }
            source = java.lang.ref.WeakReference<ByteArray>(if (shown != null) bytes else null)
        }
        return shown
    }
}

@Composable
private fun TvVideoControls(
    thumbnail: VideoThumbnail,
    playbackId: Long,
    telemetry: DirectPlaybackTelemetry,
    onToggle: () -> Unit,
    onRemoteCommand: (DacpCommand) -> Unit,
    onSeekTo: (Double) -> Unit,
    onInteraction: () -> Unit,
    onOpenMenu: () -> Unit
) {
    val seek = rememberSeekPreview(playbackId, telemetry, onSeekTo)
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
                .padding(start = 56.dp, end = 56.dp, top = 112.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val cover = thumbnail.image(telemetry.artwork)
                if (cover != null) {
                    AlbumCover(cover, 60.dp)
                } else {
                    Box(
                        Modifier.size(48.dp).background(Color.White.copy(alpha = 0.14f), RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(painterResource(R.drawable.ic_tv_airplay), null, Modifier.size(28.dp), tint = PanelText)
                    }
                }
                Column(Modifier.weight(1f)) {
                    (telemetry.title ?: stringResource(R.string.video_airplay)).let {
                        Text(
                            text = it,
                            color = PanelText,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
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
                        modifier = Modifier.background(Color(0xFF9F2233), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
            if (telemetry.hasDuration) PlaybackTimeline(telemetry, seek)
            TvPlaybackControls(telemetry, onToggle, onRemoteCommand = onRemoteCommand, onOpenMenu = onOpenMenu)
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
        val style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR_FIGURES)
        Text(videoTime(seek.positionSec), color = PanelText, style = style)
        PlaybackProgress(telemetry, seek, Modifier.weight(1f))
        Text("-" + videoTime(telemetry.durationSec - seek.positionSec), color = SecondaryText, style = style)
    }
}

@Composable
private fun PlaybackProgress(telemetry: DirectPlaybackTelemetry, seek: SeekPreview, modifier: Modifier) {
    val progress = (seek.positionSec / telemetry.durationSec).toFloat()
        .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    val label = stringResource(R.string.video_timeline)
    val accent = LocalAccent.current
    var focused by remember(telemetry.canSeek) { mutableStateOf(false) }
    val isFocused = focused && telemetry.canSeek
    val interaction = if (telemetry.canSeek) {
        Modifier.onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            if (event.type == KeyEventType.KeyDown) seek.step(direction, event.nativeKeyEvent.repeatCount)
            if (event.type == KeyEventType.KeyUp) seek.commit()
            true
        }.onFocusChanged { focused = it.isFocused }.focusable()
    } else Modifier
    Canvas(
        modifier.height(32.dp).then(interaction).semantics {
            contentDescription = label
            progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
            if (telemetry.canSeek) {
                setProgress { fraction ->
                    if (!fraction.isFinite()) false else {
                        seek.seekTo(fraction.coerceIn(0f, 1f) * telemetry.durationSec)
                        seek.commit()
                        true
                    }
                }
            }
        }
    ) {
        // The slider of Material 3 Expressive: a space around the position, and a bar as handle with the focus.
        val track = (if (isFocused) 12.dp else 6.dp).toPx()
        val y = size.height / 2
        val start = track / 2
        val end = size.width - track / 2
        val x = start + (end - start) * progress
        val space = (if (isFocused) 8.dp else 2.dp).toPx() + track / 2
        val color = if (isFocused) Color.White else accent
        if (x + space < end) {
            drawLine(Color.White.copy(alpha = 0.3f), Offset(x + space, y), Offset(end, y), track, StrokeCap.Round)
        }
        if (x - space > start) drawLine(color, Offset(start, y), Offset(x - space, y), track, StrokeCap.Round)
        if (!isFocused && telemetry.canSeek) drawCircle(accent, 5.dp.toPx(), Offset(x, y))
        if (isFocused) {
            val half = size.height / 2 - 2.dp.toPx()
            drawLine(color, Offset(x, y - half), Offset(x, y + half), 5.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun TvPlaybackControls(
    telemetry: DirectPlaybackTelemetry?,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    onRemoteCommand: ((DacpCommand) -> Unit)? = null,
    audioRunning: Boolean? = null,
    onOpenMenu: (() -> Unit)? = null
) {
    val initialFocus = remember { FocusRequester() }
    val canToggle = telemetry != null || onRemoteCommand != null
    if (!canToggle && onOpenMenu == null) return
    LaunchedEffect(canToggle) { initialFocus.requestPanelFocus() }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        if (canToggle) TvMediaControlGroup {
            if (onRemoteCommand != null) {
                TvMediaControl(R.drawable.ic_tv_previous, stringResource(R.string.audio_previous), {
                    onRemoteCommand(DacpCommand.PREVIOUS)
                }, width = 52.dp, height = 52.dp)
            }
            val running = if (telemetry != null) telemetry.playWhenReady else audioRunning
            val (label, icon) = when (running) {
                true -> R.string.video_pause to R.drawable.ic_tv_pause
                false -> R.string.video_play to R.drawable.ic_tv_play
                null -> R.string.audio_play_pause to R.drawable.ic_tv_play_pause
            }
            TvMediaControl(
                icon = icon,
                label = stringResource(label),
                onClick = {
                    if (telemetry != null) onToggle() else onRemoteCommand?.invoke(DacpCommand.PLAY_PAUSE)
                },
                modifier = Modifier.focusRequester(initialFocus),
                width = 92.dp,
                height = 56.dp,
                primary = true,
                // Round while paused, and closer to a rectangle while it plays.
                corner = if (running == false) 28.dp else 18.dp
            )
            if (onRemoteCommand != null) {
                TvMediaControl(R.drawable.ic_tv_next, stringResource(R.string.audio_next), {
                    onRemoteCommand(DacpCommand.NEXT)
                }, width = 52.dp, height = 52.dp)
            }
        }
        if (onOpenMenu != null) {
            TvMediaControl(
                icon = R.drawable.ic_tv_settings,
                label = stringResource(R.string.settings_title),
                onClick = onOpenMenu,
                modifier = (if (canToggle) Modifier else Modifier.focusRequester(initialFocus))
                    .background(Color(0x70090C14), RoundedCornerShape(28.dp))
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

/** Retry a rejected focus transfer once after layout. The caller's effect owns the retry. */
internal suspend fun FocusRequester.requestPanelFocus() {
    if (!requestFocus(FocusDirection.Enter)) {
        withFrameNanos { }
        requestFocus(FocusDirection.Enter)
    }
}
