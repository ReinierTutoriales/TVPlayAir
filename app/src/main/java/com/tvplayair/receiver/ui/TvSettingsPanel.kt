package com.tvplayair.receiver.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.ListItem
import androidx.tv.material3.ListItemDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Switch
import androidx.tv.material3.SwitchDefaults
import androidx.tv.material3.Text
import com.tvplayair.receiver.R
import com.tvplayair.receiver.network.SCREEN_MIRRORING_ENABLED

private val PanelShape = RoundedCornerShape(32.dp)
private val PanelScrim = Brush.horizontalGradient(listOf(Color(0x66000000), Color(0xCC000000)))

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
        firstItem.requestPanelFocus()
        hidden.animateTo(0f, tween(durationMillis = 220))
    }
    val groupedItems = settingsGroups(
        state, onCycleReceiverName, onToggleResolution, onToggleHevc, onToggleAutoOpenVisual, onManageNotifications,
        onRequestBackgroundAccess, onToggleAutoStartReceiver, onAdjustAudioOffset
    )
    Box(
        // Android TV keeps 5 % of the screen free at the edges.
        Modifier.fillMaxSize().background(PanelScrim).padding(vertical = 27.dp, horizontal = 48.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        Column(
            modifier = Modifier.width(440.dp).fillMaxHeight()
                .graphicsLayer { translationX = hidden.value * (size.width + 48.dp.toPx()) }
                .background(MaterialTheme.colorScheme.surface, PanelShape)
                .clip(PanelShape)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = stringResource(R.string.settings_title),
                modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp).semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            groupedItems.forEachIndexed { groupIndex, group ->
                SettingsHeader(group.title)
                group.items.forEachIndexed { index, item ->
                    SettingsRow(
                        item = item,
                        first = index == 0,
                        last = index == group.items.lastIndex,
                        modifier = if (groupIndex == 0 && index == 0) Modifier.focusRequester(firstItem) else Modifier
                    )
                }
            }
        }
    }
}

private class SettingsGroup(@StringRes val title: Int, val items: List<SettingsItem>)

private class SettingsItem(
    @DrawableRes val icon: Int,
    @StringRes val title: Int,
    val detail: String? = null,
    val value: String? = null,
    val checked: Boolean? = null,
    /** Left is -1 and right is 1. */
    val onAdjust: ((Int) -> Unit)? = null,
    val onClick: () -> Unit = {}
)

@Composable
private fun settingsGroups(
    state: TvOverlayState,
    onCycleReceiverName: () -> Unit,
    onToggleResolution: () -> Unit,
    onToggleHevc: () -> Unit,
    onToggleAutoOpenVisual: () -> Unit,
    onManageNotifications: () -> Unit,
    onRequestBackgroundAccess: () -> Unit,
    onToggleAutoStartReceiver: () -> Unit,
    onAdjustAudioOffset: (Int) -> Unit
): List<SettingsGroup> = listOfNotNull(
    SettingsGroup(
        R.string.settings_receiver,
        listOf(
            SettingsItem(
                icon = R.drawable.ic_tv_tv,
                title = R.string.settings_name,
                detail = stringResource(R.string.settings_name_detail, state.receiverName),
                onClick = onCycleReceiverName
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_power,
                title = R.string.settings_auto_start,
                checked = state.autoStartReceiver,
                onClick = onToggleAutoStartReceiver
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_background,
                title = R.string.settings_background,
                detail = stringResource(
                    if (state.backgroundAccessGranted) R.string.settings_background_granted
                    else R.string.receiver_access_required
                ),
                onClick = onRequestBackgroundAccess
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_open,
                title = R.string.receiver_auto_open,
                detail = stringResource(
                    if (state.overlayAccessGranted) R.string.receiver_auto_open_detail else state.autoOpenSettingText
                ),
                checked = state.autoOpenVisual.takeIf { state.overlayAccessGranted },
                onClick = onToggleAutoOpenVisual
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_notifications,
                title = R.string.receiver_notifications,
                detail = stringResource(
                    if (state.notificationsEnabled) R.string.receiver_setting_on else R.string.receiver_setting_off
                ),
                onClick = onManageNotifications
            ),
        )
    ),
    // Both limits apply only to the stream that iOS encodes for mirroring.
    if (SCREEN_MIRRORING_ENABLED) SettingsGroup(
        R.string.settings_mirroring,
        listOf(
            SettingsItem(
                icon = R.drawable.ic_tv_resolution,
                title = R.string.settings_resolution,
                detail = state.resolutionPreset.label,
                onClick = onToggleResolution
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_codec,
                title = R.string.settings_codec,
                detail = if (state.hevcEnabled) "HEVC" else "H.264",
                onClick = onToggleHevc
            )
        )
    ) else null,
    SettingsGroup(
        R.string.settings_audio,
        listOf(
            SettingsItem(
                icon = R.drawable.ic_tv_audio,
                title = R.string.settings_offset,
                detail = stringResource(R.string.settings_offset_help),
                value = stringResource(R.string.settings_offset_value, state.audioOffsetMs),
                onAdjust = { direction -> onAdjustAudioOffset(direction * TvOverlayState.OFFSET_STEP_MS) },
                onClick = { onAdjustAudioOffset(-state.audioOffsetMs) }
            )
        )
    ),
    SettingsGroup(
        R.string.settings_diagnostics,
        listOfNotNull(
            SettingsItem(
                icon = R.drawable.ic_tv_airplay,
                title = R.string.settings_status,
                detail = stringResource(state.standbyStatusText)
            ),
            SettingsItem(
                icon = R.drawable.ic_tv_wifi,
                title = R.string.settings_network,
                detail = state.network ?: stringResource(R.string.standby_no_network)
            ),
            state.lastMirror?.takeIf { SCREEN_MIRRORING_ENABLED }?.let { mirror ->
                SettingsItem(icon = R.drawable.ic_tv_resolution, title = R.string.settings_last_mirror, detail = mirror)
            },
            state.lastReceiverExit?.let { exit ->
                SettingsItem(icon = R.drawable.ic_tv_power, title = R.string.settings_last_exit, detail = exit)
            }
        )
    )
)

@Composable
private fun SettingsHeader(@StringRes title: Int) {
    Text(
        text = stringResource(title),
        modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 6.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary
    )
}

/** The items of a group join into one block. Only its outer corners are fully round. */
@Composable
private fun SettingsRow(item: SettingsItem, first: Boolean, last: Boolean, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val top = if (first) 20.dp else 6.dp
    val bottom = if (last) 20.dp else 6.dp
    ListItem(
        selected = false,
        onClick = item.onClick,
        headlineContent = { Text(stringResource(item.title), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        modifier = modifier.fillMaxWidth().semantics {
            item.checked?.let {
                role = Role.Switch
                toggleableState = ToggleableState(it)
            }
        }.onFocusChanged { focused = it.isFocused }.onPreviewKeyEvent { event ->
            val direction = when (event.key) {
                Key.DirectionLeft -> -1
                Key.DirectionRight -> 1
                else -> return@onPreviewKeyEvent false
            }
            val adjust = item.onAdjust ?: return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyDown) adjust(direction)
            true
        },
        supportingContent = item.detail?.let {
            { Text(it, maxLines = if (focused) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = {
            if (focused) IconBadge(item.icon, scheme.onPrimary, scheme.primary, 40.dp)
            else IconBadge(item.icon, scheme.secondaryContainer, scheme.onSecondaryContainer, 40.dp)
        },
        trailingContent = when {
            // The row takes the focus and the click. The switch only shows the state.
            item.checked != null -> {
                {
                    Switch(
                        checked = item.checked,
                        onCheckedChange = null,
                        thumbContent = if (item.checked) {
                            {
                                Icon(
                                    painterResource(R.drawable.ic_tv_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(SwitchDefaults.IconSize)
                                )
                            }
                        } else null
                    )
                }
            }
            item.value != null -> {
                { Text(item.value, style = MaterialTheme.typography.labelLarge) }
            }
            else -> null
        },
        shape = ListItemDefaults.shape(
            shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
            focusedShape = RoundedCornerShape(20.dp),
            pressedShape = RoundedCornerShape(20.dp)
        ),
        colors = ListItemDefaults.colors(
            containerColor = scheme.surfaceVariant,
            contentColor = scheme.onSurface,
            focusedContainerColor = scheme.primary,
            focusedContentColor = scheme.onPrimary,
            pressedContainerColor = scheme.primary,
            pressedContentColor = scheme.onPrimary
        ),
        scale = ListItemDefaults.scale(focusedScale = 1.02f)
    )
}
