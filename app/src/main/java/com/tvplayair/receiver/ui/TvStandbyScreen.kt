package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R

private val Backdrop = Color(0xFF0B0C0E)

/** The three standard cards of the Android TV layout grid, with the name to pick on the phone above. */
@Composable
internal fun TvStandbyScreen(
    state: TvOverlayState,
    interactive: Boolean,
    onCycleReceiverName: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onOpenMenu: () -> Unit
) {
    val nameCard = remember { FocusRequester() }
    val accessCard = remember { FocusRequester() }
    val settingsCard = remember { FocusRequester() }
    val lastCard = remember { mutableStateOf<FocusRequester?>(null) }
    // Capture the target before Android auto-focuses the first available card during layout.
    val target = remember(interactive) {
        lastCard.value ?: if (state.overlayAccessGranted) settingsCard else accessCard
    }
    fun Modifier.cardFocus(card: FocusRequester) = focusRequester(card).onFocusChanged {
        if (interactive && it.isFocused) lastCard.value = card
    }
    LaunchedEffect(interactive) {
        if (interactive) target.requestPanelFocus()
    }
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().drawWithCache {
            // Light behind the symbol only. The text stays on the plain background.
            val glow = Brush.radialGradient(
                colors = listOf(scheme.primaryContainer.copy(alpha = 0.55f), Color.Transparent),
                center = Offset(size.width * 0.86f, size.height * 0.3f),
                radius = size.width * 0.42f
            )
            onDrawBehind {
                drawRect(Backdrop)
                drawRect(glow)
            }
        }.padding(horizontal = 58.dp, vertical = 36.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                StatusChip(state)
                Text(
                    text = state.receiverName,
                    modifier = Modifier.padding(top = 24.dp),
                    style = if (state.receiverName.length > 25) MaterialTheme.typography.displaySmall
                    else MaterialTheme.typography.displayMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(R.string.standby_help),
                    modifier = Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Normal,
                    color = scheme.onSurfaceVariant
                )
                Text(
                    text = state.network ?: stringResource(R.string.standby_no_network),
                    modifier = Modifier.padding(top = 10.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.72f)
                )
            }
            Box(
                modifier = Modifier.size(208.dp).drawWithCache {
                    val radius = size.minDimension / 2
                    val line = Stroke(1.dp.toPx())
                    onDrawBehind {
                        drawCircle(scheme.primary.copy(alpha = 0.08f), radius * 1.36f, style = line)
                        drawCircle(scheme.primary.copy(alpha = 0.16f), radius * 1.12f, style = line)
                        drawCircle(scheme.primary.copy(alpha = 0.25f), radius * 0.89f, style = line)
                    }
                }.padding(30.dp).background(
                    Brush.linearGradient(listOf(Color(0xFF407BE4), scheme.primaryContainer)), CookieShape
                ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painterResource(R.drawable.ic_tv_airplay),
                    contentDescription = null,
                    modifier = Modifier.size(80.dp),
                    tint = Color.White
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            StandbyCard(
                icon = R.drawable.ic_tv_tv,
                iconContainer = scheme.secondaryContainer,
                iconColor = scheme.onSecondaryContainer,
                title = stringResource(R.string.settings_name),
                detail = state.receiverName,
                interactive = interactive,
                onClick = onCycleReceiverName,
                modifier = Modifier.weight(1f).cardFocus(nameCard)
            )
            StandbyCard(
                icon = R.drawable.ic_tv_open,
                iconContainer = when {
                    !state.overlayAccessGranted -> scheme.errorContainer
                    state.autoOpenVisual -> scheme.tertiaryContainer
                    else -> scheme.surfaceVariant
                },
                iconColor = when {
                    !state.overlayAccessGranted -> scheme.onErrorContainer
                    state.autoOpenVisual -> scheme.onTertiaryContainer
                    else -> scheme.onSurfaceVariant
                },
                title = stringResource(R.string.standby_auto_open),
                detail = stringResource(state.autoOpenSettingText),
                interactive = interactive,
                onClick = onToggleAutoOpenVisual,
                modifier = Modifier.weight(1f).cardFocus(accessCard)
            )
            StandbyCard(
                icon = R.drawable.ic_tv_settings,
                iconContainer = scheme.primaryContainer,
                iconColor = scheme.onPrimaryContainer,
                title = stringResource(R.string.settings_title),
                detail = stringResource(R.string.standby_settings_detail),
                interactive = interactive,
                onClick = onOpenMenu,
                modifier = Modifier.weight(1f).cardFocus(settingsCard)
            )
        }
    }
}

@Composable
private fun StatusChip(state: TvOverlayState) {
    val status = state.standbyStatusText
    val scheme = MaterialTheme.colorScheme
    val (container, content) = when (status) {
        R.string.receiver_connected, R.string.receiver_airplay_ready ->
            scheme.tertiaryContainer to scheme.onTertiaryContainer
        R.string.receiver_unavailable, R.string.receiver_network_unavailable ->
            scheme.errorContainer to scheme.onErrorContainer
        else -> scheme.surfaceVariant to scheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier.background(container, CircleShape).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).background(content, CircleShape))
        Text(
            stringResource(status),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = content,
            style = MaterialTheme.typography.titleSmall
        )
    }
}

@Composable
private fun StandbyCard(
    @DrawableRes icon: Int,
    iconContainer: Color,
    iconColor: Color,
    title: String,
    detail: String,
    interactive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier
) {
    val scheme = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        // Behind the settings panel the cards must not take the focus.
        modifier = modifier.focusProperties { canFocus = interactive },
        shape = CardDefaults.shape(RoundedCornerShape(22.dp)),
        colors = CardDefaults.colors(
            containerColor = scheme.surfaceVariant,
            contentColor = scheme.onSurface,
            focusedContainerColor = scheme.primary,
            focusedContentColor = scheme.onPrimary,
            pressedContainerColor = scheme.primary,
            pressedContentColor = scheme.onPrimary
        ),
        scale = CardDefaults.scale(focusedScale = 1.035f),
        border = CardDefaults.border(focusedBorder = Border.None)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)) {
            IconBadge(icon, iconContainer, iconColor, 40.dp)
            Column(Modifier.padding(top = 12.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    detail,
                    modifier = Modifier.padding(top = 2.dp),
                    color = LocalContentColor.current.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** An icon inside a circle, as in the settings of Android TV. */
@Composable
internal fun IconBadge(@DrawableRes icon: Int, container: Color, content: Color, size: Dp) {
    Box(Modifier.size(size).background(container, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(size * 0.5f), tint = content)
    }
}
