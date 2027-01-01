package com.tvplayair.receiver.ui

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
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
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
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
private val AlbumShade = Brush.horizontalGradient(
    listOf(Color.Transparent, Color(0x66050912), Color(0xAC050912))
)
private val NoCover = Brush.linearGradient(listOf(Color(0xFF343A4A), Color(0xFF1D212B)))
private const val COVER_FADE_MS = 180
// Longer titles need more than two lines in the largest size.
private const val LONG_TITLE = 40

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
        val accent by animateColorAsState(
            cover?.accent ?: MaterialTheme.colorScheme.primary, tween(COVER_FADE_MS), label = "accent"
        )
        Crossfade(cover?.backdrop, animationSpec = tween(if (cover == null) 0 else COVER_FADE_MS), label = "backdrop") { backdrop ->
            if (backdrop != null) {
                Image(
                    bitmap = backdrop,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.Low
                )
            }
        }
        Box(Modifier.fillMaxSize().background(AlbumShade))
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = maxWidth * 0.07f, vertical = maxHeight * 0.06f),
            horizontalArrangement = Arrangement.spacedBy(maxWidth * 0.05f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AlbumCover(cover?.image, coverSize)
            CompositionLocalProvider(LocalAccent provides accent) {
                Column(Modifier.weight(1f)) {
                    if (title != null || artist != null || album != null) Row(
                        Modifier.padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(painterResource(R.drawable.ic_tv_airplay), null, Modifier.size(18.dp), tint = accent)
                        Text(stringResource(R.string.audio_airplay), color = accent, style = MaterialTheme.typography.labelLarge)
                    }
                    Text(
                        text = title ?: artist ?: album ?: stringResource(R.string.audio_airplay),
                        style = if ((title?.length ?: 0) > LONG_TITLE) MaterialTheme.typography.headlineMedium
                        else MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    artist?.takeIf { title != null }?.let {
                        Text(
                            text = it,
                            modifier = Modifier.padding(top = 8.dp),
                            color = accent,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    album?.takeIf { (title != null || artist != null) && it != title && it != artist }?.let {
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
        // The line has waves while the music plays and becomes straight when it stops. The waves stay still:
        // moving them redraws the screen all the time, which took ten times more processor.
        LinearWavyProgressIndicator(
            progress = { (positionMs.toFloat() / progress.durationMs).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = LocalAccent.current,
            trackColor = Color.White.copy(alpha = 0.25f),
            amplitude = { if (progress.running) 1f else 0f },
            waveSpeed = 0.dp
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = TABULAR_FIGURES)
            Text(playbackTime(positionMs / 1_000L), color = SecondaryText, style = style)
            Text("-" + playbackTime((progress.durationMs - positionMs) / 1_000L), color = SecondaryText, style = style)
        }
    }
}

@Composable
internal fun rememberUniformArtwork(artwork: ByteArray?, coverSize: Dp): UniformArtwork? {
    val coverPixels = with(LocalDensity.current) { coverSize.roundToPx() }.coerceAtLeast(1)
    // Leave composition immediately when the sender clears the previous item's artwork.
    if (artwork == null || artwork.isEmpty()) return null
    var shown by remember(coverPixels) { mutableStateOf<Pair<ArtworkKey, UniformArtwork>?>(null) }
    LaunchedEffect(artwork, coverPixels) {
        val current = shown
        shown = withContext(Dispatchers.Default) {
            val key = artwork.artworkKey()
            if (key == current?.first) current
            else decodeUniformArtwork(artwork, coverPixels)?.let { key to it }
        }
    }
    return shown?.second
}

@Composable
internal fun AlbumCover(cover: ImageBitmap?, size: Dp) {
    val shape = RoundedCornerShape(size * 0.08f)
    val coverPixels = with(LocalDensity.current) { size.toPx() }
    Crossfade(
        targetState = cover,
        modifier = Modifier.size(size).shadow(size * 0.035f, shape).border(1.dp, Color.White.copy(alpha = 0.15f), shape).clip(shape).background(NoCover),
        animationSpec = tween(if (cover == null) 0 else COVER_FADE_MS),
        label = "cover"
    ) { shown ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (shown == null) {
                Icon(
                    painterResource(R.drawable.ic_tv_audio),
                    contentDescription = null,
                    modifier = Modifier.size(size * 0.26f).drawBehind {
                        val radius = this.size.minDimension
                        drawCircle(Color(0xFF181B22), radius * 1.65f)
                        val groove = Stroke(1.dp.toPx())
                        repeat(8) {
                            drawCircle(Color.White.copy(alpha = 0.085f), radius * (0.91f + it * 0.09f), style = groove)
                        }
                        drawCircle(Color(0xFF39485F), radius * 0.72f)
                    },
                    tint = SecondaryText
                )
                return@Box
            }
            // Web pages often send a small icon. Filling the cover with it would look broken.
            val fraction = (shown.width * MAX_COVER_UPSCALE / coverPixels).coerceAtMost(1f)
            Image(
                bitmap = shown,
                contentDescription = null,
                modifier = if (fraction < 1f) Modifier.size(size * fraction).clip(shape) else Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.Low
            )
        }
    }
}

private const val MAX_COVER_UPSCALE = 2.5f

/** All figures have the same width, so that a running time does not move. */
internal const val TABULAR_FIGURES = "tnum"

@Composable
internal fun TvMediaControlGroup(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(
        modifier = modifier.background(Color(0x70090C14), RoundedCornerShape(48.dp))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(48.dp))
            .padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) { content() }
}

@Composable
internal fun TvMediaControl(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 56.dp,
    height: Dp = 56.dp,
    primary: Boolean = false,
    corner: Dp = height / 2
) {
    // The form changes with the state, with the quick spring of Material 3 Expressive.
    val rounding by animateDpAsState(corner, MotionScheme.expressive().fastSpatialSpec(), label = "corner")
    val shape = RoundedCornerShape(rounding.coerceAtLeast(0.dp))
    IconButton(
        onClick = onClick,
        modifier = modifier.size(width, height).semantics { contentDescription = label },
        shape = IconButtonDefaults.shape(shape),
        colors = IconButtonDefaults.colors(
            containerColor = if (primary) Color.White.copy(alpha = 0.20f) else Color.Transparent,
            contentColor = Color.White,
            focusedContainerColor = LocalAccent.current,
            focusedContentColor = OnAccent,
            pressedContainerColor = LocalAccent.current,
            pressedContentColor = OnAccent
        )
    ) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(height * (if (primary) 0.58f else 0.49f)))
    }
}
