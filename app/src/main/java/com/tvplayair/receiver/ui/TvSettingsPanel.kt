package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Switch
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import com.tvplayair.receiver.network.SCREEN_MIRRORING_ENABLED

private val PanelScrim = Brush.horizontalGradient(listOf(Color.Transparent, Color(0xB3000000)))

/** Side panel in the style of the Android TV settings. The Back key closes it. */
@Composable
internal fun TvSettingsPanel(
    state: TvOverlayState,
    onCycleReceiverName: () -> Unit,
    onToggleResolution: () -> Unit,
    onToggleHevc: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onManageNotifications: () -> Unit,
    onRequestBackgroundAccess: () -> Unit,
    onToggleAutoStartReceiver: () -> Unit,
    onAdjustAudioOffset: (Int) -> Unit
) {
    val firstItem = remember { FocusRequester() }
    val hidden = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        firstItem.requestFocus()
        hidden.animateTo(0f, tween(durationMillis = 220))
    }
    Box(Modifier.fillMaxSize().background(PanelScrim), contentAlignment = Alignment.CenterEnd) {
        Column(
            modifier = Modifier.width(420.dp).fillMaxHeight()
                .graphicsLayer { translationX = hidden.value * size.width }
                .background(MaterialTheme.colorScheme.surface)
                .verticalScroll(rememberScrollState())
                // Android TV keeps 5 % of the screen free at the edges.
                .padding(start = 20.dp, end = 28.dp, top = 28.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_title),
                modifier = Modifier.padding(start = 16.dp, bottom = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            SettingsHeader(R.string.settings_receiver)
            SettingsItem(
                icon = R.drawable.ic_tv_tv,
                title = stringResource(R.string.settings_name),
                detail = stringResource(R.string.settings_name_detail, state.receiverName),
                onClick = onCycleReceiverName,
                modifier = Modifier.focusRequester(firstItem)
            )
            SettingsItem(
                icon = R.drawable.ic_tv_power,
                title = stringResource(R.string.settings_auto_start),
                checked = state.autoStartReceiver,
                onClick = onToggleAutoStartReceiver
            )
            SettingsItem(
                icon = R.drawable.ic_tv_airplay,
                title = stringResource(R.string.settings_background),
                detail = stringResource(
                    if (state.backgroundAccessGranted) R.string.settings_background_granted
                    else R.string.receiver_access_required
                ),
                onClick = onRequestBackgroundAccess
            )
            if (state.overlayAccessGranted) {
                SettingsItem(
                    icon = R.drawable.ic_tv_open,
                    title = stringResource(R.string.receiver_auto_open),
                    detail = stringResource(R.string.receiver_auto_open_detail),
                    checked = state.autoOpenVisual,
                    onClick = onToggleAutoOpenVisual
                )
            } else {
                SettingsItem(
                    icon = R.drawable.ic_tv_open,
                    title = stringResource(R.string.receiver_auto_open),
                    detail = stringResource(state.autoOpenSettingText),
                    onClick = onToggleAutoOpenVisual
                )
            }
            SettingsItem(
                icon = R.drawable.ic_tv_notifications,
                title = stringResource(R.string.receiver_notifications),
                detail = stringResource(
                    if (state.notificationsEnabled) R.string.receiver_setting_on else R.string.receiver_setting_off
                ),
                onClick = onManageNotifications
            )
            if (SCREEN_MIRRORING_ENABLED) {
                // Both limits apply only to the stream that iOS encodes for mirroring.
                SettingsItem(
                    icon = R.drawable.ic_tv_airplay,
                    title = stringResource(R.string.settings_resolution),
                    detail = state.resolutionPreset.label,
                    onClick = onToggleResolution
                )
                SettingsItem(
                    icon = R.drawable.ic_tv_airplay,
                    title = stringResource(R.string.settings_codec),
                    detail = if (state.hevcEnabled) "HEVC" else "H.264",
                    onClick = onToggleHevc
                )
            }
            SettingsHeader(R.string.settings_audio)
            SettingsItem(
                icon = R.drawable.ic_tv_audio,
                title = stringResource(R.string.settings_offset),
                detail = stringResource(R.string.settings_offset_help),
                value = stringResource(R.string.settings_offset_value, state.audioOffsetMs),
                onClick = { onAdjustAudioOffset(-state.audioOffsetMs) },
                modifier = Modifier.onPreviewKeyEvent { event ->
                    val direction = when (event.key) {
                        Key.DirectionLeft -> -1
                        Key.DirectionRight -> 1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (event.type == KeyEventType.KeyDown) {
                        onAdjustAudioOffset(direction * TvOverlayState.OFFSET_STEP_MS)
                    }
                    true
                }
            )
            SettingsHeader(R.string.settings_diagnostics)
            SettingsItem(
                icon = R.drawable.ic_tv_airplay,
                title = stringResource(R.string.settings_status),
                detail = stringResource(state.standbyStatusText),
                onClick = {}
            )
            SettingsItem(
                icon = R.drawable.ic_tv_wifi,
                title = stringResource(R.string.settings_network),
                detail = state.network ?: stringResource(R.string.standby_no_network),
                onClick = {}
            )
            state.lastReceiverExit?.let { exit ->
                SettingsItem(
                    icon = R.drawable.ic_tv_power,
                    title = stringResource(R.string.settings_last_exit),
                    detail = exit,
                    onClick = {}
                )
            }
        }
    }
}

@Composable
private fun SettingsHeader(title: Int) {
    Text(
        text = stringResource(title),
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun SettingsItem(
    @DrawableRes icon: Int,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    value: String? = null,
    checked: Boolean? = null
) {
    ListItem(
        selected = false,
        onClick = onClick,
        headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = modifier.fillMaxWidth(),
        supportingContent = detail?.let {
            { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = { Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(24.dp)) },
        trailingContent = when {
            // The row takes the focus and the click. The switch only shows the state.
            checked != null -> {
                { Switch(checked = checked, onCheckedChange = null) }
            }
            value != null -> {
                { Text(value, style = MaterialTheme.typography.labelLarge) }
            }
            else -> null
        }
    )
}
