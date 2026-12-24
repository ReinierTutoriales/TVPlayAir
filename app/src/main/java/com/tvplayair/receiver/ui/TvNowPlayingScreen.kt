package com.tvplayair.receiver.ui

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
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
private const val COVER_FADE_MS = 450

@Composable
internal fun TvNowPlayingScreen(
    title: String?,
    artist: String?,
    artwork: ByteArray?,
    progress: RaopProgress?,
    controls: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val coverSize = minOf(maxWidth * 0.36f, maxHeight * 0.56f, 400.dp)
        val cover = rememberUniformArtwork(artwork, coverSize)
        val backdrop by animateColorAsState(
            cover?.color ?: Color(NO_COVER_COLOR), tween(COVER_FADE_MS), label = "backdrop"
        )
        val compact = maxHeight < 360.dp || maxWidth < 640.dp

        Column(
            modifier = Modifier.fillMaxSize()
                .drawBehind { drawRect(Brush.verticalGradient(listOf(backdrop, lerp(backdrop, Color.Black, 0.85f)))) }
                .padding(horizontal = maxWidth * 0.06f, vertical = maxHeight * 0.06f),
            verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 18.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 20.dp else 36.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                AlbumCover(cover, coverSize)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = title ?: stringResource(R.string.audio_airplay),
                        style = if (compact) MaterialTheme.typography.headlineMedium
                            else MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    artist?.let {
                        Text(
                            text = it,
                            color = SecondaryText,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (progress != null) AudioProgress(progress)
            // Keep the space so the cover does not move when the settings open.
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) { controls() }
        }
    }
}

/** The sender owns the position of its music, so this line is not focusable. */
@Composable
private fun AudioProgress(progress: RaopProgress) {
    var positionMs by remember(progress) {
        mutableLongStateOf(progress.positionAt(SystemClock.elapsedRealtime()))
    }
    LaunchedEffect(progress) {
        while (progress.running && positionMs < progress.durationMs) {
            delay(500)
            positionMs = progress.positionAt(SystemClock.elapsedRealtime())
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
            val y = size.height / 2
            val end = size.width - y
            val x = y + (end - y) * positionMs / progress.durationMs
            drawLine(Color.White.copy(alpha = 0.3f), Offset(y, y), Offset(end, y), size.height, StrokeCap.Round)
            drawLine(Color.White, Offset(y, y), Offset(x, y), size.height, StrokeCap.Round)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.labelLarge
            Text(playbackTime(positionMs / 1_000L), color = Color.White, style = style)
            Text(playbackTime(progress.durationMs / 1_000L), color = SecondaryText, style = style)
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
    val shape = RoundedCornerShape(size * 0.03f)
    val coverPixels = with(LocalDensity.current) { size.toPx() }
    Crossfade(
        targetState = cover,
        modifier = Modifier.size(size).shadow(size * 0.07f, shape).clip(shape).background(Color.Black.copy(alpha = 0.3f)),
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
        modifier = modifier.background(Color.Black.copy(alpha = 0.42f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) { content() }
}

@Composable
internal fun TvMediaControl(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.size(if (primary) 64.dp else 52.dp)
            .semantics { contentDescription = label },
        colors = IconButtonDefaults.colors(
            containerColor = if (primary) Color.White.copy(alpha = 0.2f) else Color.Transparent,
            contentColor = Color.White,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black
        )
    ) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(if (primary) 36.dp else 28.dp))
    }
}
