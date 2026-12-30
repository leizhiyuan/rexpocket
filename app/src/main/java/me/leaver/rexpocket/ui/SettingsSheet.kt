package me.leaver.rexpocket.ui

import androidx.annotation.DrawableRes
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.BuildConfig
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.TailscaleMode
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.data.ClipboardReadPolicy
import me.leaver.rexpocket.data.CtrlCKey
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.KeepConnected
import me.leaver.rexpocket.data.KeyboardInputMode
import me.leaver.rexpocket.data.SavedHost
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.data.TerminalThemePreset
import me.leaver.rexpocket.net.TailscaleStatus
import me.leaver.rexpocket.update.UpdateState
import kotlin.math.roundToInt

/** Where the credit for the interface goes; the README carries the long version. */
private const val SOURCE_URL = "https://github.com/leizhiyuan/rexpocket"

@Composable
private fun durationLabel(duration: KeepConnected) =
    if (duration == KeepConnected.Off) stringResource(R.string.alerts_off)
    else stringResource(R.string.keep_connected_duration, duration.minutes)

private enum class SettingsPage {
    Root,
    General,
    RemoteHosts,
    Themes,
    Terminal,
    Keyboard,
    About,
}

@Composable
internal fun SettingsSheet(
    hosts: List<SavedHost>,
    hostStates: Map<String, PocketState>,
    onAddHost: () -> Unit,
    onEditHost: (SavedHost) -> Unit,
    tailscale: TailscaleSettings,
    tailscaleStatus: TailscaleStatus,
    tailnetError: String?,
    onDismiss: () -> Unit,
    onTailscale: () -> Unit,
    keepConnected: KeepConnected,
    onKeepConnected: (KeepConnected) -> Unit,
    alerts: Boolean,
    onAlerts: () -> Unit,
    alertOnFinished: Boolean,
    onAlertOnFinished: (Boolean) -> Unit,
    batteryUnrestricted: Boolean,
    onBatteryOptimization: () -> Unit,
    designMode: DesignMode,
    onDesignMode: (DesignMode) -> Unit,
    terminalThemePreset: TerminalThemePreset,
    onTerminalThemePreset: (TerminalThemePreset) -> Unit,
    fontScale: Float,
    onFontScale: (Float) -> Unit,
    voiceTyping: Boolean,
    onVoiceTyping: (Boolean) -> Unit,
    keyboardInputMode: KeyboardInputMode,
    onKeyboardInputMode: (KeyboardInputMode) -> Unit,
    keyboardDoubleTap: Boolean,
    onKeyboardDoubleTap: (Boolean) -> Unit,
    keyBarShift: Boolean,
    keyBarAlt: Boolean,
    onKeyBarShift: (Boolean) -> Unit,
    onKeyBarAlt: (Boolean) -> Unit,
    keyBarCtrlC: CtrlCKey,
    onKeyBarCtrlC: (CtrlCKey) -> Unit,
    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    keyBar: Boolean,
    onKeyBar: (Boolean) -> Unit,
    onFontSettings: () -> Unit,
    clipboardReadPolicy: ClipboardReadPolicy,
    onClipboardReadPolicy: (ClipboardReadPolicy) -> Unit,
    recording: Boolean,
    onDiagnostics: () -> Unit,
    update: UpdateState,
    onUpdate: () -> Unit,
    channel: UpdateChannel,
    onChannel: (UpdateChannel) -> Unit,
) {
    val context = LocalContext.current
    var page by remember { mutableStateOf(SettingsPage.Root) }
    var search by remember { mutableStateOf("") }
    var chooseDuration by remember { mutableStateOf(false) }
    val keepLabel = stringResource(R.string.keep_connected)
    val keepRow: @Composable SheetScope.() -> Unit = {
        SheetItem(
            keepLabel, icon = R.drawable.ic_bolt, detail = durationLabel(keepConnected),
            keepOpen = true, onClick = { chooseDuration = true },
        )
    }

    if (chooseDuration) {
        ActionSheet(onDismiss = { chooseDuration = false }, title = keepLabel) {
            Text(
                stringResource(R.string.keep_connected_hint), color = Colors.muted,
                fontSize = TextStyles.subhead, modifier = Modifier.padding(horizontal = 16.dp),
            )
            Group(icons = false) {
                for (duration in KeepConnected.entries) {
                    SheetItem(durationLabel(duration), marked = duration == keepConnected) { onKeepConnected(duration) }
                }
            }
        }
    }

    BackHandler(enabled = page != SettingsPage.Root) { page = SettingsPage.Root }

    val builtIn = tailscale.mode == TailscaleMode.BuiltIn
    val joined = builtIn && tailscale.enabled && tailscaleStatus.backendState == "Running"
    val tailscaleDetail = when {
        !builtIn -> stringResource(R.string.tailscale_mode_external)
        tailnetError != null -> stringResource(R.string.tailscale_state_failed)
        joined -> stringResource(R.string.tailscale_state_running)
        tailscale.enabled -> tailnetState(tailscaleStatus)
        else -> stringResource(R.string.tailscale_not_joined)
    }
    val switchedToStable = stringResource(R.string.update_channel_switched_stable)
    val switchedToPreview = stringResource(R.string.update_channel_switched_preview)
    val themeDetail =
        if (terminalThemePreset == TerminalThemePreset.Auto) stringResource(designMode.label)
        else stringResource(terminalThemePreset.label)

    val pageTitle = when (page) {
        SettingsPage.Root -> stringResource(R.string.settings)
        SettingsPage.General -> stringResource(R.string.settings_group_general)
        SettingsPage.RemoteHosts -> stringResource(R.string.settings_remote_hosts)
        SettingsPage.Themes -> stringResource(R.string.settings_themes)
        SettingsPage.Terminal -> stringResource(R.string.settings_group_terminal)
        SettingsPage.Keyboard -> stringResource(R.string.settings_keyboard)
        SettingsPage.About -> stringResource(R.string.settings_group_about)
    }

    ActionSheet(onDismiss = onDismiss) {
        // Header row with back arrow (subpages), centered title, and circular close button
        Box(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 4.dp),
        ) {
            if (page != SettingsPage.Root) {
                RoundButton(
                    R.drawable.ic_back,
                    stringResource(R.string.action_back),
                    { page = SettingsPage.Root },
                    plate = Colors.key,
                    size = 38.dp,
                    iconSize = 20.dp,
                    modifier = Modifier.align(Alignment.CenterStart),
                )
            }
            Text(
                pageTitle,
                color = Colors.ink,
                fontSize = TextStyles.title,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.Center),
            )
            RoundButton(
                R.drawable.ic_close,
                stringResource(R.string.action_close),
                { close {} },
                plate = Colors.key,
                size = 38.dp,
                iconSize = 20.dp,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }

        val query = search.trim().lowercase()
        if (page == SettingsPage.Root && query.isNotEmpty()) {
            // Instant filtered search results across all settings
            val matches = buildList<@Composable SheetScope.() -> Unit> {
                val tailscaleLabel = stringResource(R.string.tailscale_title)
                if (tailscaleLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(tailscaleLabel, icon = R.drawable.ic_tailnet, detail = tailscaleDetail, onClick = onTailscale)
                    }
                }
                if (matchesKeywordSearch(query, keepLabel, listOf("background", "connection", "keepalive", "timeout"))) {
                    add(keepRow)
                }
                val alertsLabel = stringResource(R.string.alerts_title)
                if (alertsLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(
                            alertsLabel,
                            icon = R.drawable.ic_notifications,
                            detail = stringResource(if (alerts) R.string.alerts_on else R.string.alerts_off),
                            keepOpen = true,
                            onClick = onAlerts,
                        )
                    }
                }
                val alertOnFinishedLabel = stringResource(R.string.alerts_on_finished_title)
                if (alerts && alertOnFinishedLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(
                            alertOnFinishedLabel,
                            icon = R.drawable.ic_check,
                            detail = stringResource(if (alertOnFinished) R.string.alerts_on else R.string.alerts_off),
                            keepOpen = true,
                            onClick = { onAlertOnFinished(!alertOnFinished) },
                        )
                    }
                }
                val batteryLabel = stringResource(R.string.alerts_battery_title)
                if (alerts && batteryLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(
                            batteryLabel,
                            icon = R.drawable.ic_bolt,
                            detail = stringResource(
                                if (batteryUnrestricted) R.string.alerts_battery_unrestricted else R.string.alerts_battery_restricted,
                            ),
                            keepOpen = true,
                            onClick = onBatteryOptimization,
                        )
                    }
                }
                val themesLabel = stringResource(R.string.settings_themes)
                if (themesLabel.lowercase().contains(query)) {
                    add {
                        CategoryNavRow(
                            label = themesLabel,
                            icon = R.drawable.ic_palette,
                            detail = themeDetail,
                            onClick = { page = SettingsPage.Themes; search = "" },
                        )
                    }
                }
                val fontLabel = stringResource(R.string.terminal_font_title)
                if (fontLabel.lowercase().contains(query)) {
                    add { SheetItem(fontLabel, icon = R.drawable.ic_settings, onClick = onFontSettings) }
                }
                val clipboardReadLabel = stringResource(R.string.clipboard_read_title)
                if (clipboardReadLabel.lowercase().contains(query)) {
                    add {
                        CategoryNavRow(
                            label = clipboardReadLabel,
                            icon = R.drawable.ic_paste,
                            detail = stringResource(clipboardReadPolicy.label),
                            onClick = { page = SettingsPage.Terminal; search = "" },
                        )
                    }
                }
                val voiceLabel = stringResource(R.string.voice_typing)
                if (matchesVoiceTypingSearch(query, voiceLabel)) {
                    add {
                        CategoryNavRow(
                            label = voiceLabel,
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(if (voiceTyping) R.string.filter_on else R.string.filter_off),
                            onClick = { page = SettingsPage.Keyboard; search = "" },
                        )
                    }
                }
                val keyboardInputLabel = stringResource(R.string.keyboard_input_mode)
                val keyboardInputSearchText = listOf(
                    keyboardInputLabel,
                    stringResource(R.string.keyboard_input_autocorrect),
                    stringResource(R.string.keyboard_input_no_suggestions),
                    stringResource(R.string.keyboard_input_raw),
                ).joinToString("\n")
                if (matchesKeyboardInputSearch(query, keyboardInputSearchText)) {
                    add {
                        CategoryNavRow(
                            label = keyboardInputLabel,
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(keyboardInputModeLabel(keyboardInputMode)),
                            onClick = { page = SettingsPage.Keyboard; search = "" },
                        )
                    }
                }
                val keyboardActivationLabel = stringResource(R.string.keyboard_activation_title)
                if (keyboardActivationLabel.lowercase().contains(query)) {
                    add {
                        CategoryNavRow(
                            label = keyboardActivationLabel,
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(
                                if (keyboardDoubleTap) R.string.keyboard_activation_double_tap else R.string.keyboard_activation_single_tap,
                            ),
                            onClick = { page = SettingsPage.Keyboard; search = "" },
                        )
                    }
                }
                val keyBarLabel = stringResource(R.string.keybar_title)
                if (keyBarLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(
                            keyBarLabel,
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(if (keyBar) R.string.keybar_always else R.string.keybar_auto),
                            keepOpen = true,
                            onClick = { onKeyBar(!keyBar) },
                        )
                    }
                }
                val diagLabel = stringResource(R.string.diagnostics)
                if (diagLabel.lowercase().contains(query)) {
                    add {
                        SheetItem(
                            diagLabel,
                            icon = R.drawable.ic_build,
                            detail = stringResource(if (recording) R.string.diagnostics_state_on else R.string.diagnostics_state_off),
                            onClick = onDiagnostics,
                        )
                    }
                }
                val hostsLabel = stringResource(R.string.settings_remote_hosts)
                if (hostsLabel.lowercase().contains(query)) {
                    add {
                        CategoryNavRow(
                            label = hostsLabel,
                            icon = R.drawable.ic_host,
                            count = hosts.size,
                            onClick = { page = SettingsPage.RemoteHosts; search = "" },
                        )
                    }
                }
            }
            if (matches.isEmpty()) {
                Text(
                    stringResource(R.string.search_none),
                    color = Colors.muted,
                    fontSize = TextStyles.subhead,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp),
                )
            } else {
                Group { matches.forEach { it() } }
            }
        } else {
            when (page) {
                SettingsPage.Root -> {
                    Group {
                        CategoryNavRow(
                            label = stringResource(R.string.settings_group_general),
                            icon = R.drawable.ic_settings,
                            onClick = { page = SettingsPage.General },
                        )
                        CategoryNavRow(
                            label = stringResource(R.string.settings_remote_hosts),
                            icon = R.drawable.ic_host,
                            count = hosts.size,
                            onClick = { page = SettingsPage.RemoteHosts },
                        )
                    }
                    Group {
                        CategoryNavRow(
                            label = stringResource(R.string.settings_themes),
                            icon = R.drawable.ic_palette,
                            detail = themeDetail,
                            onClick = { page = SettingsPage.Themes },
                        )
                    }
                    Group {
                        CategoryNavRow(
                            label = stringResource(R.string.settings_group_terminal),
                            icon = R.drawable.ic_sessions,
                            onClick = { page = SettingsPage.Terminal },
                        )
                        CategoryNavRow(
                            label = stringResource(R.string.settings_keyboard),
                            icon = R.drawable.ic_keyboard,
                            onClick = { page = SettingsPage.Keyboard },
                        )
                    }
                    Group {
                        CategoryNavRow(
                            label = stringResource(R.string.settings_developer),
                            icon = R.drawable.ic_build,
                            detail = stringResource(if (recording) R.string.diagnostics_state_on else R.string.diagnostics_state_off),
                            onClick = onDiagnostics,
                        )
                    }
                    Group {
                        CategoryNavRow(
                            label = stringResource(R.string.settings_group_about),
                            icon = R.drawable.ic_info,
                            detail = BuildConfig.VERSION_NAME,
                            onClick = { page = SettingsPage.About },
                        )
                    }
                }

                SettingsPage.General -> {
                    Group(stringResource(R.string.settings_group_connection)) {
                        SheetItem(
                            label = stringResource(R.string.tailscale_title),
                            icon = R.drawable.ic_tailnet,
                            detail = tailscaleDetail,
                            onClick = onTailscale,
                        )
                        keepRow()
                        SheetItem(
                            label = stringResource(R.string.alerts_title),
                            icon = R.drawable.ic_notifications,
                            detail = stringResource(if (alerts) R.string.alerts_on else R.string.alerts_off),
                            keepOpen = true,
                            onClick = onAlerts,
                        )
                        if (alerts) {
                            SheetItem(
                                label = stringResource(R.string.alerts_on_finished_title),
                                icon = R.drawable.ic_check,
                                detail = stringResource(if (alertOnFinished) R.string.alerts_on else R.string.alerts_off),
                                keepOpen = true,
                                onClick = { onAlertOnFinished(!alertOnFinished) },
                            )
                            SheetItem(
                                label = stringResource(R.string.alerts_battery_title),
                                icon = R.drawable.ic_bolt,
                                detail = stringResource(
                                    if (batteryUnrestricted) R.string.alerts_battery_unrestricted else R.string.alerts_battery_restricted,
                                ),
                                color = if (batteryUnrestricted) Colors.ink else Colors.accent,
                                keepOpen = true,
                                onClick = onBatteryOptimization,
                            )
                        }
                    }
                }

                SettingsPage.RemoteHosts -> {
                    if (hosts.isNotEmpty()) {
                        Group(stringResource(R.string.settings_remote_hosts)) {
                            hosts.forEach { host ->
                                val st = hostStates[host.id]
                                SheetItem(
                                    label = host.label,
                                    icon = R.drawable.ic_host,
                                    detail = if (st == null) stringResource(R.string.host_not_connected) else phaseText(st),
                                    onClick = { onEditHost(host) },
                                )
                            }
                        }
                    }
                    Group {
                        SheetItem(
                            label = stringResource(R.string.action_add_host),
                            color = Colors.accent,
                            icon = R.drawable.ic_add,
                            onClick = onAddHost,
                        )
                    }
                }


                SettingsPage.Themes -> {
                    Group {
                        for (option in DesignMode.entries) {
                            SheetItem(
                                label = stringResource(option.label),
                                marked = terminalThemePreset == TerminalThemePreset.Auto &&
                                    option == designMode,
                                keepOpen = true,
                                icon = option.mark,
                                onClick = {
                                    onDesignMode(option)
                                    onTerminalThemePreset(TerminalThemePreset.Auto)
                                },
                            )
                        }
                        for (preset in TerminalThemePreset.entries) {
                            if (preset == TerminalThemePreset.Auto) continue
                            SheetItem(
                                label = stringResource(preset.label),
                                marked = preset == terminalThemePreset,
                                keepOpen = true,
                                icon = preset.mark,
                                onClick = { onTerminalThemePreset(preset) },
                            )
                        }
                    }
                }

                SettingsPage.Terminal -> {
                    Group {
                        SheetItem(
                            label = stringResource(R.string.terminal_font_title),
                            icon = R.drawable.ic_settings,
                            onClick = onFontSettings,
                        )
                    }
                    Group(stringResource(R.string.settings_font_size), icons = false) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "${(fontScale * 100).roundToInt()}%",
                                color = Colors.ink,
                                fontSize = TextStyles.body,
                                fontWeight = FontWeight.Medium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FontStepChip("A−") { onFontScale(fontScale - 0.1f) }
                                FontStepChip("100%") { onFontScale(1.0f) }
                                FontStepChip("A+") { onFontScale(fontScale + 0.1f) }
                            }
                        }
                    }
                    Group(stringResource(R.string.clipboard_read_title), icons = false) {
                        for (option in ClipboardReadPolicy.entries) {
                            SheetItem(
                                label = stringResource(option.label),
                                marked = option == clipboardReadPolicy,
                                keepOpen = true,
                                onClick = { onClipboardReadPolicy(option) },
                            )
                        }
                    }
                }

                SettingsPage.Keyboard -> {
                    Group {
                        SheetItem(
                            label = stringResource(R.string.voice_typing),
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(if (voiceTyping) R.string.filter_on else R.string.filter_off),
                            keepOpen = true,
                            onClick = { onVoiceTyping(!voiceTyping) },
                        )
                    }
                    Text(
                        stringResource(R.string.voice_typing_note),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Group {
                        SheetItem(
                            label = stringResource(R.string.keyboard_input_mode),
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(keyboardInputModeLabel(keyboardInputMode)),
                            keepOpen = true,
                            onClick = { onKeyboardInputMode(keyboardInputMode.next()) },
                        )
                    }
                    Text(
                        stringResource(R.string.keyboard_input_mode_note),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    Group {
                        SheetItem(
                            label = stringResource(R.string.keybar_title),
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(if (keyBar) R.string.keybar_always else R.string.keybar_auto),
                            keepOpen = true,
                            onClick = { onKeyBar(!keyBar) },
                        )
                        SheetItem(
                            label = stringResource(R.string.keybar_shift),
                            icon = R.drawable.ic_shift,
                            detail = stringResource(if (keyBarShift) R.string.keybar_visible else R.string.keybar_hidden),
                            keepOpen = true,
                            onClick = { onKeyBarShift(!keyBarShift) },
                        )
                        SheetItem(
                            label = stringResource(R.string.keybar_alt),
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(if (keyBarAlt) R.string.keybar_visible else R.string.keybar_hidden),
                            keepOpen = true,
                            onClick = { onKeyBarAlt(!keyBarAlt) },
                        )
                        SheetItem(
                            label = stringResource(R.string.keybar_ctrl_c),
                            icon = R.drawable.ic_keyboard,
                            detail = stringResource(
                                when (keyBarCtrlC) {
                                    CtrlCKey.Tap -> R.string.keybar_ctrl_c_tap
                                    CtrlCKey.Hold -> R.string.keybar_ctrl_c_hold
                                    CtrlCKey.Hidden -> R.string.keybar_hidden
                                },
                            ),
                            keepOpen = true,
                            onClick = { onKeyBarCtrlC(keyBarCtrlC.next()) },
                        )
                        SheetItem(
                            label = stringResource(R.string.keyboard_activation_title),
                            icon = R.drawable.ic_touch,
                            detail = stringResource(
                                if (keyboardDoubleTap) R.string.keyboard_activation_double_tap else R.string.keyboard_activation_single_tap,
                            ),
                            keepOpen = true,
                            onClick = { onKeyboardDoubleTap(!keyboardDoubleTap) },
                        )
                    }
                }

                SettingsPage.About -> {
                    if (BuildConfig.SELF_UPDATE) {
                        Group(stringResource(R.string.settings_group_version)) {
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
                    }
                    Group {
                        SheetItem(stringResource(R.string.settings_source), icon = R.drawable.ic_open_in_new) {
                            openLink(context, SOURCE_URL)
                        }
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
        }

        // Bottom Settings Search bar on Root page (matching Screenshot 3)
        if (page == SettingsPage.Root) {
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Colors.surface)
                    .border(1.dp, Colors.edge, RoundedCornerShape(50))
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(R.drawable.ic_search, Colors.muted, size = 20.dp)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (search.isEmpty()) {
                        Text(
                            stringResource(R.string.settings_search_hint),
                            color = Colors.muted,
                            fontSize = TextStyles.subhead,
                            maxLines = 1,
                        )
                    }
                    BasicTextField(
                        value = search,
                        onValueChange = { search = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Colors.ink, fontSize = TextStyles.subhead),
                        cursorBrush = SolidColor(Colors.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (search.isNotEmpty()) {
                    RoundButton(
                        R.drawable.ic_close,
                        stringResource(R.string.action_clear),
                        { search = "" },
                        tint = Colors.muted,
                        size = 32.dp,
                        iconSize = 18.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun CategoryNavRow(
    label: String,
    @DrawableRes icon: Int,
    detail: String? = null,
    count: Int? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, Colors.muted, size = 24.dp)
        Spacer(Modifier.width(16.dp))
        Text(
            label,
            color = Colors.ink,
            fontSize = TextStyles.body,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (count != null) {
            Box(
                Modifier
                    .plate(Colors.key, CircleShape)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(count.toString(), color = Colors.muted, fontSize = TextStyles.label, fontWeight = FontWeight.Medium)
            }
            Spacer(Modifier.width(6.dp))
        } else if (detail != null) {
            Text(detail, color = Colors.muted, fontSize = TextStyles.label, maxLines = 1)
            Spacer(Modifier.width(6.dp))
        }
        Glyph(R.drawable.ic_chevron_right, Colors.muted, size = 20.dp)
    }
}

@Composable
private fun FontStepChip(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .plate(Colors.key, RoundedCornerShape(Radius.chip))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Colors.ink, fontSize = TextStyles.label, fontWeight = FontWeight.Medium)
    }
}

private val DesignMode.label: Int
    get() = when (this) {
        DesignMode.System -> R.string.design_system
        DesignMode.Light -> R.string.design_light
        DesignMode.Dark -> R.string.design_dark
    }

private val DesignMode.mark: Int
    get() = when (this) {
        DesignMode.System -> R.drawable.ic_brightness_auto
        DesignMode.Light -> R.drawable.ic_light_mode
        DesignMode.Dark -> R.drawable.ic_dark_mode
    }

private val TerminalThemePreset.label: Int
    get() = when (this) {
        TerminalThemePreset.Auto -> R.string.theme_auto
        TerminalThemePreset.MerinoLight -> R.string.theme_merino_light
        TerminalThemePreset.SlateDark -> R.string.theme_slate_dark
        TerminalThemePreset.PureBlack -> R.string.theme_pure_black
        TerminalThemePreset.SolarizedLight -> R.string.theme_solarized_light
        TerminalThemePreset.TokyoNight -> R.string.theme_tokyo_night
        TerminalThemePreset.CatppuccinMocha -> R.string.theme_catppuccin_mocha
        TerminalThemePreset.AlabasterBright -> R.string.theme_alabaster_bright
    }

private val ClipboardReadPolicy.label: Int
    get() = when (this) {
        ClipboardReadPolicy.Off -> R.string.clipboard_read_off
        ClipboardReadPolicy.Ask -> R.string.clipboard_read_ask
        ClipboardReadPolicy.Always -> R.string.clipboard_read_always
    }

private fun keyboardInputModeLabel(mode: KeyboardInputMode): Int = when (mode) {
    KeyboardInputMode.Autocorrect -> R.string.keyboard_input_autocorrect
    KeyboardInputMode.NoSuggestions -> R.string.keyboard_input_no_suggestions
    KeyboardInputMode.Raw -> R.string.keyboard_input_raw
}

private val VOICE_TYPING_KEYWORDS = listOf("gboard", "voice", "mic", "microphone", "dictation")
private val KEYBOARD_INPUT_KEYWORDS = listOf("autocorrect", "auto", "correct", "correction", "suggest", "suggestions", "raw", "punctuation", "keyboard")
private val SEARCH_WHITESPACE = Regex("\\s+")

internal fun matchesVoiceTypingSearch(query: String, label: String): Boolean =
    matchesKeywordSearch(query, label, VOICE_TYPING_KEYWORDS)

internal fun matchesKeyboardInputSearch(query: String, label: String): Boolean =
    matchesKeywordSearch(query, label, KEYBOARD_INPUT_KEYWORDS)

private fun matchesKeywordSearch(query: String, label: String, keywords: List<String>): Boolean {
    val loweredLabel = label.lowercase()
    if (loweredLabel.contains(query)) return true
    if (query.length < 2) return false
    return query.split(SEARCH_WHITESPACE).all { token ->
        token.isEmpty() || loweredLabel.contains(token) || keywords.any { it.startsWith(token) }
    }
}
