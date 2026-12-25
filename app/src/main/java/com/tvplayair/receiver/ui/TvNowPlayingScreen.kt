package com.tvplayair.receiver.ui

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import com.tvplayair.receiver.session.RaopProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val SecondaryText = Color.White.copy(alpha = 0.78f)
private val NoCoverBackdrop = Brush.verticalGradient(listOf(Color(0xFF20242F), Color(0xFF0A0B0F)))
private val NoCover = Brush.linearGradient(listOf(Color(0xFF343A4A), Color(0xFF1D212B)))
private const val COVER_FADE_MS = 450

/** The blurred cover fills the screen. The sharp one is on the left and everything else on the right. */
@Composable
internal fun TvNowPlayingScreen(
    title: String?,
    artist: String?,
    album: String?,
    artwork: ByteArray?,
    progress: RaopProgress?,
    controls: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(NoCoverBackdrop)) {
        val coverSize = minOf(maxWidth * 0.36f, maxHeight * 0.62f)
        val cover = rememberUniformArtwork(artwork, coverSize)
        Crossfade(cover?.backdrop, animationSpec = tween(COVER_FADE_MS), label = "backdrop") { backdrop ->
            if (backdrop != null) {
                Image(
                    bitmap = backdrop,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.High
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = maxWidth * 0.07f, vertical = maxHeight * 0.06f),
            horizontalArrangement = Arrangement.spacedBy(maxWidth * 0.05f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AlbumCover(cover, coverSize)
            Column(Modifier.weight(1f)) {
                Text(
                    text = title ?: stringResource(R.string.audio_airplay),
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                artist?.let {
                    Text(
                        text = it,
                        modifier = Modifier.padding(top = 8.dp),
                        color = Color.White.copy(alpha = 0.88f),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                album?.takeIf { it != title && it != artist }?.let {
                    Text(
                        text = it,
                        modifier = Modifier.padding(top = 4.dp),
                        color = SecondaryText,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (progress != null) AudioProgress(progress, Modifier.padding(top = 24.dp))
                // Keep the space so the text does not move when the settings open.
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 20.dp).heightIn(min = 80.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) { controls() }
            }
        }
    }
}

/** The sender owns the position of its music, so this line is not focusable. */
@Composable
private fun AudioProgress(progress: RaopProgress, modifier: Modifier) {
    var positionMs by remember(progress) {
        mutableLongStateOf(progress.positionAt(SystemClock.elapsedRealtime()))
    }
    LaunchedEffect(progress) {
        while (progress.running && positionMs < progress.durationMs) {
            delay(500)
            positionMs = progress.positionAt(SystemClock.elapsedRealtime())
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(Modifier.fillMaxWidth().height(5.dp)) {
            val y = size.height / 2
            val end = size.width - y
            val x = y + (end - y) * positionMs / progress.durationMs
            drawLine(Color.White.copy(alpha = 0.25f), Offset(y, y), Offset(end, y), size.height, StrokeCap.Round)
            drawLine(Color.White, Offset(y, y), Offset(x, y), size.height, StrokeCap.Round)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.labelLarge
            Text(playbackTime(positionMs / 1_000L), color = SecondaryText, style = style)
            Text("-" + playbackTime((progress.durationMs - positionMs) / 1_000L), color = SecondaryText, style = style)
        }
    }
}

@Composable
internal fun rememberUniformArtwork(artwork: ByteArray?, coverSize: Dp): UniformArtwork? {
    val coverPixels = with(LocalDensity.current) { coverSize.roundToPx() }.coerceAtLeast(1)
    var shown by remember(coverPixels) { mutableStateOf<Pair<ArtworkKey, UniformArtwork>?>(null) }
    LaunchedEffect(artwork, coverPixels) {
        val current = shown
        shown = if (artwork == null || artwork.isEmpty()) {
            // The title usually arrives just before its cover. Wait briefly instead of flashing.
            if (current != null) delay(400)
            null
        } else withContext(Dispatchers.Default) {
            val key = artwork.artworkKey()
            if (key == current?.first) current
            else decodeUniformArtwork(artwork, coverPixels)?.let { key to it }
        }
    }
    return shown?.second
}

@Composable
internal fun AlbumCover(cover: UniformArtwork?, size: Dp) {
    val shape = RoundedCornerShape(size * 0.04f)
    val coverPixels = with(LocalDensity.current) { size.toPx() }
    Crossfade(
        targetState = cover,
        modifier = Modifier.size(size).shadow(size * 0.07f, shape).clip(shape).background(NoCover),
        animationSpec = tween(COVER_FADE_MS),
        label = "cover"
    ) { shown ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (shown == null) {
                Icon(
                    painterResource(R.drawable.ic_tv_audio),
                    contentDescription = null,
                    modifier = Modifier.size(size * 0.24f),
                    tint = SecondaryText
                )
                return@Box
            }
            // Web pages often send a small icon. Filling the cover with it would look broken.
            val fraction = (shown.image.width * MAX_COVER_UPSCALE / coverPixels).coerceAtMost(1f)
            Image(
                bitmap = shown.image,
                contentDescription = null,
                modifier = if (fraction < 1f) Modifier.size(size * fraction).clip(shape) else Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High
            )
        }
    }
}

private const val MAX_COVER_UPSCALE = 2.5f

@Composable
internal fun TvMediaControlGroup(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) { content() }
}

/** What a button does while its key stays pressed. */
internal class HoldAction(val onStart: () -> Unit, val onEnd: () -> Unit)

@Composable
internal fun TvMediaControl(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    hold: HoldAction? = null
) {
    var held by remember { mutableStateOf(false) }
    val release = {
        if (held) {
            held = false
            hold?.onEnd?.invoke()
        }
    }
    val currentRelease by rememberUpdatedState(release)
    // Without its button nobody would tell the sender that the key is up.
    DisposableEffect(Unit) { onDispose { currentRelease() } }
    IconButton(
        onClick = onClick,
        onLongClick = hold?.let { action ->
            {
                held = true
                action.onStart()
            }
        },
        modifier = modifier.size(if (primary) 72.dp else 56.dp)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyUp) release()
                false
            }
            .semantics { contentDescription = label },
        colors = IconButtonDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.16f),
            contentColor = Color.White,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black
        )
    ) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(if (primary) 40.dp else 30.dp))
    }
}
