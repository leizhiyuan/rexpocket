package me.leaver.rexpocket.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.TailscaleMode
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.net.TailscaleStatus
import me.leaver.rexpocket.net.normalizeControlUrl

/** Tailscale's backend state in the app's own words; empty while nothing is running. */
@Composable
internal fun tailnetState(status: TailscaleStatus): String = when (status.backendState) {
    "" -> ""
    "Running" -> stringResource(R.string.tailscale_state_running)
    "Starting" -> stringResource(R.string.tailscale_state_starting)
    "NeedsLogin" -> stringResource(R.string.tailscale_state_needs_login)
    "NeedsMachineAuth" -> stringResource(R.string.tailscale_state_needs_approval)
    "Stopped", "NoState" -> stringResource(R.string.tailscale_state_stopped)
    else -> status.text.ifBlank { status.backendState }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TailscaleDialog(
    initial: TailscaleSettings,
    status: TailscaleStatus,
    error: String?,
    onDismiss: () -> Unit,
    onJoin: (String, String) -> Unit,
    onUseExternal: () -> Unit,
    onLeave: () -> Unit,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(initial.mode) }
    var hostname by remember { mutableStateOf(initial.hostname) }
    var controlUrl by remember { mutableStateOf(initial.controlUrl) }
    var submitted by remember { mutableStateOf(false) }
    val normalizedUrl = remember(controlUrl) { normalizeControlUrl(controlUrl) }
    val builtInJoined = initial.mode == TailscaleMode.BuiltIn && initial.enabled
    val state = tailnetState(status)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Colors.surface,
        title = { Text(stringResource(R.string.tailscale_title), color = Colors.ink) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { mode = TailscaleMode.BuiltIn }) {
                        Text(
                            stringResource(R.string.tailscale_mode_built_in),
                            color = if (mode == TailscaleMode.BuiltIn) Colors.accent else Colors.muted,
                            fontWeight = if (mode == TailscaleMode.BuiltIn) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                    TextButton(onClick = { mode = TailscaleMode.External }) {
                        Text(
                            stringResource(R.string.tailscale_mode_external),
                            color = if (mode == TailscaleMode.External) Colors.accent else Colors.muted,
                            fontWeight = if (mode == TailscaleMode.External) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
                if (mode == TailscaleMode.BuiltIn) {
                    // Rex for iOS opens its Tailscale page the same way: what signing in gets you, then the button.
                    if (!builtInJoined) {
                        Text(stringResource(R.string.tailscale_sign_in_title), color = Colors.ink, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.tailscale_sign_in_body), color = Colors.muted, fontSize = TextStyles.label)
                    }
                    Field(stringResource(R.string.tailscale_hostname), hostname) { hostname = it }
                    Field(
                        stringResource(R.string.tailscale_control_url),
                        controlUrl,
                        placeholder = "https://headscale.example.com",
                    ) { controlUrl = it }
                    if (submitted && normalizedUrl == null) {
                        Text(stringResource(R.string.tailscale_control_url_invalid), color = Colors.danger, fontSize = TextStyles.label)
                    }
                    if (builtInJoined) {
                        Text(
                            listOfNotNull(
                                state.ifBlank { null },
                                status.networkName.ifBlank { null },
                            ).joinToString(" · ").ifBlank { stringResource(R.string.tailscale_state_starting) },
                            color = if (status.backendState == "Running") Colors.accent else Colors.amber,
                            fontSize = TextStyles.label,
                        )
                    }
                    error?.let { Text(it, color = Colors.danger, fontSize = TextStyles.label) }
                    if (status.loginLinkRejected) {
                        Text(stringResource(R.string.tailscale_login_link_rejected), color = Colors.danger, fontSize = TextStyles.label)
                    }
                    if (status.authUrl.isNotBlank()) {
                        Text(
                            status.authUrl,
                            color = Colors.accent,
                            fontSize = TextStyles.label,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.combinedClickable(
                                onClick = { openLink(context, status.authUrl) },
                                onLongClick = {
                                    clipboardSet(context, status.authUrl)
                                    toast(context, context.getString(R.string.tailscale_login_copied))
                                },
                            ),
                        )
                        Text(stringResource(R.string.tailscale_login_hint), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                    }
                    val hint = if (controlUrl.isBlank()) R.string.tailscale_hint else R.string.tailscale_headscale_hint
                    Text(stringResource(hint), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                } else {
                    Text(stringResource(R.string.tailscale_external_hint), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (mode == TailscaleMode.BuiltIn) {
                    submitted = true
                    normalizedUrl?.let { onJoin(hostname, it) }
                } else {
                    onUseExternal()
                }
            }) {
                Text(
                    stringResource(
                        if (mode == TailscaleMode.BuiltIn && !builtInJoined) R.string.tailscale_join else R.string.action_save,
                    ),
                    color = Colors.accent,
                )
            }
        },
        dismissButton = {
            Row {
                if (mode == TailscaleMode.BuiltIn && builtInJoined) {
                    TextButton(onClick = onLeave) { Text(stringResource(R.string.tailscale_leave), color = Colors.danger) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
            }
        },
    )
}
