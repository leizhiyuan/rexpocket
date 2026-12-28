package me.leaver.rexpocket.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.R

/** Something long-pressed or picked from a menu that needs a rename or a confirmation. */
internal data class Rename(
    val kind: Level,
    val id: String,
    val current: String,
    val sessionId: String? = null,
)

internal data class Confirm(
    val kind: Level,
    val id: String,
    val name: String,
    val sessionId: String? = null,
)

internal enum class Level { Session, Tab, Pane }

@Composable
internal fun RenameDialog(target: Rename, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(target) { mutableStateOf(target.current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Colors.surface,
        title = {
            Text(
                when (target.kind) {
                    Level.Tab -> stringResource(R.string.menu_rename_tab)
                    Level.Pane -> stringResource(R.string.menu_rename_pane)
                    Level.Session -> stringResource(R.string.menu_rename_session)
                },
                color = Colors.ink,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(stringResource(R.string.field_name), text, autoFocus = true) { text = it }
                if (target.kind != Level.Session) {
                    Text(
                        stringResource(R.string.rename_restore_default_hint),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                val label = text.trim()
                if (label != target.current && (target.kind != Level.Session || label.isNotEmpty())) onSave(label)
            }) { Text(stringResource(R.string.action_save), color = Colors.accent) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
        },
    )
}

@Composable
internal fun ConfirmCloseDialog(target: Confirm, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Colors.surface,
        title = {
            Text(
                when (target.kind) {
                    Level.Tab -> stringResource(R.string.confirm_close_tab, target.name)
                    Level.Pane -> stringResource(R.string.confirm_close_pane, target.name)
                    Level.Session -> stringResource(R.string.confirm_kill_session, target.name)
                },
                color = Colors.ink,
            )
        },
        text = {
            Text(
                when (target.kind) {
                    Level.Tab -> stringResource(R.string.confirm_close_tab_body)
                    Level.Pane -> stringResource(R.string.confirm_close_pane_body)
                    Level.Session -> stringResource(R.string.confirm_kill_session_body)
                },
                color = Colors.muted,
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.action_close), color = Colors.danger) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
        },
    )
}
