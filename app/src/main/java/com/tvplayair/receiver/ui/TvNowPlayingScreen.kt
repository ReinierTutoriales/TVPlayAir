package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.IconButton
import androidx.tv.material3.IconButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun TvNowPlayingScreen(
    title: String?,
    artist: String?,
    album: String?,
    artwork: ByteArray?,
    controls: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val coverSize = minOf(maxWidth * 0.37f, maxHeight * 0.74f, 368.dp)
        val horizontalInset = (maxWidth * 0.055f).coerceIn(18.dp, 88.dp)
        val currentCover = rememberUniformArtwork(artwork, coverSize)
        val tint = currentCover?.tint ?: DefaultArtworkTint
        val compact = maxHeight < 360.dp || maxWidth < 640.dp
        val titleStyle = if (compact) MaterialTheme.typography.headlineMedium
            else MaterialTheme.typography.displaySmall

        Row(
            modifier = Modifier.fillMaxSize()
                .drawWithCache {
                    val backdrop = Brush.radialGradient(
                        0f to lerp(Color.Black, tint, 0.82f),
                        0.53f to lerp(Color.Black, tint, 0.28f),
                        1f to Color.Black,
                        center = Offset(size.width * 0.23f, size.height * 0.44f),
                        radius = size.width * 0.72f
                    )
                    onDrawBehind { drawRect(backdrop) }
                }
                .padding(horizontal = horizontalInset),
            horizontalArrangement = Arrangement.spacedBy(horizontalInset),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AlbumCover(currentCover?.image, Modifier.size(coverSize))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(if (compact) 14.dp else 26.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = title ?: stringResource(R.string.audio_airplay),
                        style = titleStyle,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    artist?.let {
                        Text(
                            text = it,
                            color = Color(0xFFD1D3D9),
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    album?.takeUnless { it == title || it == artist }?.let {
                        Text(
                            text = it,
                            color = Color(0xFFA9ADB7),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                controls()
            }
        }
    }
}

@Composable
internal fun rememberUniformArtwork(artwork: ByteArray?, coverSize: androidx.compose.ui.unit.Dp): UniformArtwork? {
    val coverPixels = with(LocalDensity.current) { coverSize.roundToPx() }.coerceAtLeast(1)
    val artworkKey = remember(artwork) { artwork?.takeIf { it.isNotEmpty() }?.artworkKey() }
    var cover by remember(artworkKey, coverPixels) { mutableStateOf<UniformArtwork?>(null) }
    LaunchedEffect(artworkKey, coverPixels) {
        val source = artwork?.takeIf { it.isNotEmpty() }
        if (source == null) {
            cover = null
        } else {
            val decoded = withContext(Dispatchers.Default) {
                decodeUniformArtwork(source, coverPixels)
            }
            cover = decoded
        }
    }
    // Do not retain or tint the next track with the previous track's artwork.
    return cover.takeIf { artworkKey != null }
}

@Composable
internal fun AlbumCover(image: ImageBitmap?, modifier: Modifier) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = modifier.clip(shape)
            .background(Color(0xFF16181E))
            .border(1.dp, Color.White.copy(alpha = 0.08f), shape),
        contentAlignment = Alignment.Center
    ) {
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Icon(
                painterResource(R.drawable.ic_tv_audio),
                contentDescription = null,
                modifier = Modifier.size(72.dp),
                tint = Color(0xFFA6A9B3)
            )
        }
    }
}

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
