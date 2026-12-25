package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.tvplayair.receiver.R

private val Backdrop = Brush.verticalGradient(listOf(Color(0xFF12151D), Color.Black))
private val Muted = Color.White.copy(alpha = 0.66f)
private val Ready = Color(0xFF5BD690)
private val Problem = Color(0xFFFFB074)

/** Says which name to pick on the phone and how. The whole screen is one target that opens the settings. */
@Composable
internal fun TvStandbyScreen(state: TvOverlayState, interactive: Boolean, onOpenMenu: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(interactive) { if (interactive) focus.requestFocus() }
    Box(
        modifier = Modifier.fillMaxSize().background(Backdrop)
            .focusRequester(focus)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = interactive,
                onClickLabel = stringResource(R.string.settings_title),
                onClick = onOpenMenu
            )
            .padding(horizontal = 58.dp, vertical = 30.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = state.receiverName,
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            StatusLine(state)
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 40.dp).height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                val step = Modifier.weight(1f).fillMaxHeight()
                Step(
                    R.drawable.ic_tv_wifi, stringResource(R.string.standby_step_network),
                    state.network ?: stringResource(R.string.standby_no_network), step
                )
                Step(
                    R.drawable.ic_tv_airplay, stringResource(R.string.standby_step_airplay),
                    stringResource(R.string.standby_step_airplay_detail), step
                )
                Step(R.drawable.ic_tv_tv, stringResource(R.string.standby_step_choose), state.receiverName, step)
            }
        }
        Text(
            text = stringResource(
                if (state.overlayAccessGranted) R.string.standby_settings_hint else R.string.standby_access_hint
            ),
            modifier = Modifier.align(Alignment.BottomCenter),
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.overlayAccessGranted) Muted else Problem
        )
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
        modifier = Modifier.padding(top = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(9.dp).background(color, CircleShape))
        Text(stringResource(status), color = Color.White, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Step(@DrawableRes icon: Int, title: String, detail: String, modifier: Modifier) {
    Column(
        modifier = modifier.background(Color.White.copy(alpha = 0.07f), RoundedCornerShape(14.dp))
            .padding(horizontal = 20.dp, vertical = 18.dp)
    ) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(28.dp), tint = Color.White)
        Text(
            title,
            modifier = Modifier.padding(top = 14.dp),
            color = Color.White,
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            detail,
            modifier = Modifier.padding(top = 4.dp),
            color = Muted,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
