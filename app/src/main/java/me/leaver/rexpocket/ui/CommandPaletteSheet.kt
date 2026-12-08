package me.leaver.rexpocket.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.leaver.rexpocket.R

internal data class PaletteCommand(
    val group: String,
    val label: String,
    val subtitle: String? = null,
    val detail: String? = null,
    @DrawableRes val icon: Int,
    val danger: Boolean = false,
    val keywords: String = "",
    val onRun: () -> Unit,
)

/**
 * Material 3 command palette inspired by Rex iOS: instant search across terminal actions,
 * tabs, panes, and sessions without leaving the active pane.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CommandPaletteSheet(
    commands: List<PaletteCommand>,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf("") }

    fun dismissAndRun(action: () -> Unit) {
        keyboard?.hide()
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }

    LaunchedEffect(Unit) {
        focus.requestFocus()
        keyboard?.show()
    }

    val needle = query.trim().lowercase()
    val filtered = remember(commands, needle) {
        if (needle.isEmpty()) {
            commands
        } else {
            commands.filter { cmd ->
                cmd.label.lowercase().contains(needle) ||
                    cmd.group.lowercase().contains(needle) ||
                    cmd.subtitle?.lowercase()?.contains(needle) == true ||
                    cmd.detail?.lowercase()?.contains(needle) == true ||
                    cmd.keywords.lowercase().contains(needle)
            }
        }
    }
    val grouped = remember(filtered) { filtered.groupBy { it.group } }

    ModalBottomSheet(
        onDismissRequest = {
            keyboard?.hide()
            onDismiss()
        },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        containerColor = Colors.bg,
        contentColor = Colors.ink,
        scrimColor = Colors.scrim,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 5.dp)
                    .clip(CircleShape)
                    .background(Colors.line),
            )
        },
    ) {
        SystemBarAppearance(Colors.isDark)
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
        ) {
            // Search field pill matching Material 3 Settings search style
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Colors.surface)
                    .padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(R.drawable.ic_search, Colors.muted, size = 20.dp)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            stringResource(R.string.command_palette_search),
                            color = Colors.muted,
                            fontSize = TextStyles.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Colors.ink, fontSize = TextStyles.body),
                        cursorBrush = SolidColor(Colors.accent),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                }
                if (query.isNotEmpty()) {
                    RoundButton(
                        R.drawable.ic_close,
                        stringResource(R.string.action_clear),
                        { query = "" },
                        tint = Colors.muted,
                        size = 36.dp,
                        iconSize = 18.dp,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (grouped.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(R.string.search_none),
                            color = Colors.muted,
                            fontSize = TextStyles.subhead,
                        )
                    }
                } else {
                    grouped.forEach { (groupName, items) ->
                        Text(
                            groupName,
                            color = Colors.muted,
                            fontSize = TextStyles.label,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 6.dp),
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radius.card))
                                .background(Colors.surface),
                        ) {
                            items.forEachIndexed { index, cmd ->
                                if (index > 0) {
                                    Box(
                                        Modifier
                                            .padding(start = 56.dp)
                                            .fillMaxWidth()
                                            .height(1.dp)
                                            .background(Colors.line),
                                    )
                                }
                                PaletteRow(cmd) { dismissAndRun(cmd.onRun) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaletteRow(cmd: PaletteCommand, onClick: () -> Unit) {
    val ink = if (cmd.danger) Colors.danger else Colors.ink
    val iconTint = if (cmd.danger) Colors.danger else Colors.muted
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(cmd.icon, iconTint, size = 22.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                cmd.label,
                color = ink,
                fontSize = TextStyles.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!cmd.subtitle.isNullOrBlank()) {
                Text(
                    cmd.subtitle,
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!cmd.detail.isNullOrBlank()) {
            Spacer(Modifier.width(12.dp))
            Text(
                cmd.detail,
                color = Colors.muted,
                fontSize = TextStyles.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
