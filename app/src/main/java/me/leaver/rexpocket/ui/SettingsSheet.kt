package me.leaver.rexpocket.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.BuildConfig
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.TailscaleMode
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.net.TailscaleStatus
import me.leaver.rexpocket.update.UpdateState

/** Where the credit for the interface goes; the README carries the long version. */
private const val SOURCE_URL = "https://github.com/leizhiyuan/rexpocket"

@Composable
internal fun SettingsSheet(
    tailscale: TailscaleSettings,
    tailscaleStatus: TailscaleStatus,
    tailnetError: String?,
    onDismiss: () -> Unit,
    onTailscale: () -> Unit,
    alerts: Boolean,
    onAlerts: () -> Unit,
    designMode: DesignMode,
    onDesignMode: (DesignMode) -> Unit,
    keyBarShift: Boolean,
    keyBarAlt: Boolean,
    onKeyBarShift: (Boolean) -> Unit,
    onKeyBarAlt: (Boolean) -> Unit,
    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    keyBar: Boolean,
    onKeyBar: (Boolean) -> Unit,
    onFontSettings: () -> Unit,
    recording: Boolean,
    onDiagnostics: () -> Unit,
    update: UpdateState,
    onUpdate: () -> Unit,
    channel: UpdateChannel,
    onChannel: (UpdateChannel) -> Unit,
) {
    val context = LocalContext.current
    val builtIn = tailscale.mode == TailscaleMode.BuiltIn
    val joined = builtIn && tailscale.enabled && tailscaleStatus.backendState == "Running"
    // Said on the tap, because the row's own detail is the only other sign the channel moved.
    val switchedToStable = stringResource(R.string.update_channel_switched_stable)
    val switchedToPreview = stringResource(R.string.update_channel_switched_preview)
    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.settings)) {
        Group(stringResource(R.string.settings_group_connection)) {
            SheetItem(
                label = stringResource(R.string.tailscale_title),
                icon = R.drawable.ic_tailnet,
                detail = when {
                    !builtIn -> stringResource(R.string.tailscale_mode_external)
                    tailnetError != null -> stringResource(R.string.tailscale_state_failed)
                    joined -> stringResource(R.string.tailscale_state_running)
                    tailscale.enabled -> tailnetState(tailscaleStatus)
                    else -> stringResource(R.string.tailscale_not_joined)
                },
                onClick = onTailscale,
            )
            // Alerts are the connection kept up in the background, so they sit with the way in.
            SheetItem(
                label = stringResource(R.string.alerts_title),
                icon = R.drawable.ic_notifications,
                detail = stringResource(if (alerts) R.string.alerts_on else R.string.alerts_off),
                keepOpen = true,
                onClick = onAlerts,
            )
        }
        Group(stringResource(R.string.settings_group_general)) {
            DesignSetting(designMode, onDesignMode)
        }
        Group(stringResource(R.string.settings_group_terminal)) {
            SheetItem(
                label = stringResource(R.string.keybar_title),
                icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBar) R.string.keybar_always else R.string.keybar_auto),
                keepOpen = true,
                onClick = { onKeyBar(!keyBar) },
            )
            SheetItem(
                label = stringResource(R.string.keybar_shift), icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBarShift) R.string.keybar_visible else R.string.keybar_hidden),
                keepOpen = true, onClick = { onKeyBarShift(!keyBarShift) },
            )
            SheetItem(
                label = stringResource(R.string.keybar_alt), icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBarAlt) R.string.keybar_visible else R.string.keybar_hidden),
                keepOpen = true, onClick = { onKeyBarAlt(!keyBarAlt) },
            )
            SheetItem(stringResource(R.string.terminal_font_title), icon = R.drawable.ic_settings, onClick = onFontSettings)
        }
        if (BuildConfig.SELF_UPDATE) Group(stringResource(R.string.settings_group_version)) {
            // The channel first: it is what the row under it looks on.
            SheetItem(
                label = stringResource(R.string.update_channel),
                icon = R.drawable.ic_swap,
                detail = stringResource(
                    if (channel == UpdateChannel.Preview) R.string.update_channel_preview else R.string.update_channel_stable,
                ),
                keepOpen = true,
                onClick = {
                    val next = if (channel == UpdateChannel.Preview) UpdateChannel.Stable else UpdateChannel.Preview
                    onChannel(next)
                    toast(context, if (next == UpdateChannel.Preview) switchedToPreview else switchedToStable)
                },
            )
            SheetItem(
                label = stringResource(R.string.update_title),
                icon = R.drawable.ic_arrow_down,
                detail = updateDetail(update),
                keepOpen = true,
                onClick = onUpdate,
            )
        }
        // About the app itself: what it recorded, where its code is, and what it is built from.
        Group(stringResource(R.string.settings_group_about)) {
            SheetItem(
                label = stringResource(R.string.diagnostics),
                detail = stringResource(if (recording) R.string.diagnostics_state_on else R.string.diagnostics_state_off),
                icon = R.drawable.ic_build,
                onClick = onDiagnostics,
            )
            SheetItem(stringResource(R.string.settings_source), icon = R.drawable.ic_open_in_new) { openLink(context, SOURCE_URL) }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 16.dp)) {
            Text(
                "RexPocket ${BuildConfig.VERSION_NAME}",
                color = Colors.muted,
                fontSize = TextStyles.label,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.settings_credits),
                color = Colors.muted,
                fontSize = TextStyles.label,
                lineHeight = labelLeading,
            )
        }
    }
}

@Composable
private fun SheetScope.DesignSetting(mode: DesignMode, onSelect: (DesignMode) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SheetItem(
            label = stringResource(R.string.settings_design),
            icon = R.drawable.ic_settings,
            detail = stringResource(mode.label),
            keepOpen = true,
            onClick = { expanded = true },
        )
        Box(Modifier.align(Alignment.BottomEnd)) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in DesignMode.entries) {
                    DropdownMenuItem(
                        text = { Text(stringResource(option.label), fontSize = TextStyles.body) },
                        trailingIcon = { if (option == mode) Glyph(R.drawable.ic_check, Colors.accent, size = 20.dp) },
                        modifier = Modifier.semantics { selected = option == mode },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

private val DesignMode.label: Int
    get() = when (this) {
        DesignMode.System -> R.string.design_system
        DesignMode.Light -> R.string.design_light
        DesignMode.Dark -> R.string.design_dark
    }

