package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R

private val Backdrop = Brush.verticalGradient(listOf(Color(0xFF14161B), Color(0xFF08090B)))
private val Muted = Color.White.copy(alpha = 0.7f)
private val Ready = Color(0xFF5BD690)
private val Problem = Color(0xFFFFB074)

/** Shows the name to pick on the phone, with the most used settings as Google TV cards below. */
@Composable
internal fun TvStandbyScreen(
    state: TvOverlayState,
    interactive: Boolean,
    onCycleReceiverName: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onOpenMenu: () -> Unit
) {
    val accessCard = remember { FocusRequester() }
    val settingsCard = remember { FocusRequester() }
    LaunchedEffect(interactive) {
        // A missing permission is the first thing to solve.
        if (interactive) (if (state.overlayAccessGranted) settingsCard else accessCard).requestFocus()
    }
    // Margins and the three card grid of the Android TV layout guide.
    Column(Modifier.fillMaxSize().background(Backdrop).padding(horizontal = 58.dp, vertical = 40.dp)) {
        StatusLine(state)
        Spacer(Modifier.weight(1f))
        Text(
            text = state.receiverName,
            style = MaterialTheme.typography.displayLarge,
            fontWeight = FontWeight.Medium,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = stringResource(R.string.standby_help),
            modifier = Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.titleLarge,
            color = Muted
        )
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            StandbyCard(
                icon = R.drawable.ic_tv_tv,
                title = stringResource(R.string.settings_name),
                detail = state.receiverName,
                interactive = interactive,
                onClick = onCycleReceiverName,
                modifier = Modifier.weight(1f)
            )
            StandbyCard(
                icon = R.drawable.ic_tv_open,
                title = stringResource(R.string.standby_auto_open),
                detail = stringResource(state.autoOpenSettingText),
                interactive = interactive,
                onClick = onToggleAutoOpenVisual,
                modifier = Modifier.weight(1f).focusRequester(accessCard)
            )
            StandbyCard(
                icon = R.drawable.ic_tv_settings,
                title = stringResource(R.string.settings_title),
                detail = stringResource(R.string.standby_settings_detail),
                interactive = interactive,
                onClick = onOpenMenu,
                modifier = Modifier.weight(1f).focusRequester(settingsCard)
            )
        }
    }
}

@Composable
private fun StatusLine(state: TvOverlayState) {
    val status = state.standbyStatusText
    val color = when (status) {
        R.string.receiver_connected, R.string.receiver_airplay_ready -> Ready
        R.string.receiver_unavailable, R.string.receiver_network_unavailable -> Problem
        else -> Muted
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(9.dp).background(color, CircleShape))
        Text(
            stringResource(status),
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = Color.White,
            style = MaterialTheme.typography.titleMedium
        )
        Icon(
            painterResource(R.drawable.ic_tv_wifi), contentDescription = null,
            modifier = Modifier.size(20.dp), tint = Muted
        )
        Text(
            state.network ?: stringResource(R.string.standby_no_network),
            color = Muted,
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

@Composable
private fun StandbyCard(
    @DrawableRes icon: Int,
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
        shape = CardDefaults.shape(RoundedCornerShape(12.dp)),
        colors = CardDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.08f),
            contentColor = Color.White,
            focusedContainerColor = scheme.inverseSurface,
            focusedContentColor = scheme.inverseOnSurface,
            pressedContainerColor = scheme.inverseSurface,
            pressedContentColor = scheme.inverseOnSurface
        ),
        scale = CardDefaults.scale(focusedScale = 1.05f),
        glow = CardDefaults.glow(focusedGlow = Glow(Color.White.copy(alpha = 0.25f), 12.dp))
    ) {
        Column(Modifier.fillMaxWidth().padding(20.dp)) {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(28.dp))
            Text(
                title,
                modifier = Modifier.padding(top = 20.dp),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                detail,
                modifier = Modifier.padding(top = 2.dp),
                color = LocalContentColor.current.copy(alpha = 0.72f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
