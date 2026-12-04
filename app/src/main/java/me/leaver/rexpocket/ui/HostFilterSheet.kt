package me.leaver.rexpocket.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.data.SavedHost

@Composable
internal fun hostFilterLabel(mode: HostFilterMode): String = stringResource(when (mode) {
    HostFilterMode.All -> R.string.host_filter_all
    HostFilterMode.Online -> R.string.host_filter_online
    HostFilterMode.Selected -> R.string.host_filter_selected
})

@Composable
internal fun HostFilterSheet(
    hosts: List<SavedHost>,
    hostStates: Map<String, PocketState>,
    filter: HostFilter,
    onMode: (HostFilterMode) -> Unit,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.host_filter_title)) {
        Group(icons = false) {
            HostFilterMode.entries.forEach { mode ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(selected = filter.mode == mode, role = Role.RadioButton, onClick = { onMode(mode) })
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = filter.mode == mode,
                        onClick = null,
                        colors = RadioButtonDefaults.colors(selectedColor = Colors.accent, unselectedColor = Colors.muted),
                    )
                    Spacer(Modifier.width(16.dp))
                    Text(hostFilterLabel(mode), color = Colors.ink, fontSize = TextStyles.subhead)
                }
            }
        }
        Group(label = stringResource(R.string.host_filter_choose), icons = false) {
            hosts.forEach { host ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 64.dp)
                        .toggleable(value = filter.isSelected(host.id), role = Role.Checkbox, onValueChange = { onToggle(host.id) })
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = filter.isSelected(host.id),
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = Colors.accent,
                            uncheckedColor = Colors.muted,
                            checkmarkColor = Colors.onAccent,
                        ),
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            host.label,
                            color = Colors.ink,
                            fontSize = TextStyles.subhead,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val state = hostStates[host.id]
                        Text(
                            if (state == null) stringResource(R.string.host_not_connected) else phaseText(state),
                            color = Colors.muted,
                            fontSize = TextStyles.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Text(
            stringResource(R.string.host_filter_hint),
            color = Colors.muted,
            fontSize = TextStyles.label,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.action_close), color = Colors.accent)
        }
    }
}
