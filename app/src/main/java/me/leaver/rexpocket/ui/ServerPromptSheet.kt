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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.PromptItem
import me.leaver.rexpocket.core.PromptKind
import me.leaver.rexpocket.core.PromptReply
import me.leaver.rexpocket.core.ServerPrompt

/**
 * Material 3 bottom sheet for Rex `rex.ui.input` and `rex.ui.pick` prompts
 * (`client_prompt_requested`), such as Leaf's document browser, agent selector,
 * reader font picker, and voice picker.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerPromptSheet(
    prompt: ServerPrompt,
    actionTitle: String?,
    hostLabel: String?,
    onReply: (PromptReply) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var answered by remember(prompt.callId) { mutableStateOf(false) }
    var text by remember(prompt.callId) { mutableStateOf(prompt.value) }
    var selected by remember(prompt.callId) {
        mutableStateOf(prompt.items.filter { it.selected }.mapTo(LinkedHashSet()) { it.id })
    }

    fun finish(reply: PromptReply) {
        if (answered) return
        answered = true
        keyboard?.hide()
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onReply(reply)
        }
    }

    LaunchedEffect(prompt.callId) {
        focus.requestFocus()
        if (prompt.kind == PromptKind.Input) keyboard?.show()
    }

    val needle = text.trim().lowercase()
    val filtered = remember(prompt.callId, prompt.items, needle) {
        if (prompt.kind != PromptKind.Pick) {
            emptyList()
        } else if (needle.isEmpty()) {
            prompt.items
        } else {
            prompt.items.filter { item ->
                item.title.lowercase().contains(needle) ||
                    item.subtitle?.lowercase()?.contains(needle) == true ||
                    item.detail?.lowercase()?.contains(needle) == true ||
                    item.id.lowercase().contains(needle)
            }
        }
    }

    val headerSubtitle = remember(actionTitle, hostLabel) {
        listOfNotNull(
            actionTitle?.takeIf { it.isNotBlank() },
            hostLabel?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    ModalBottomSheet(
        onDismissRequest = {
            if (!answered) {
                answered = true
                keyboard?.hide()
                onReply(PromptReply.Cancelled)
            }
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
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    if (prompt.title.isNotEmpty()) {
                        Text(
                            prompt.title,
                            color = Colors.ink,
                            fontSize = TextStyles.title,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (headerSubtitle != null) {
                        Text(
                            headerSubtitle,
                            color = Colors.muted,
                            fontSize = TextStyles.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                RoundButton(
                    R.drawable.ic_close,
                    stringResource(R.string.action_cancel),
                    { finish(PromptReply.Cancelled) },
                    tint = Colors.muted,
                    size = 36.dp,
                    iconSize = 18.dp,
                )
            }

            // Input or filter field.
            val placeholder = prompt.placeholder ?: stringResource(
                if (prompt.kind == PromptKind.Input) R.string.prompt_input_placeholder
                else R.string.prompt_filter_placeholder,
            )
            val submitFromKeyboard: () -> Unit = {
                when {
                    prompt.kind == PromptKind.Input -> finish(PromptReply.Text(text))
                    prompt.allowOther && text.trim().isNotEmpty() -> finish(PromptReply.Text(text.trim()))
                    !prompt.multiple && filtered.size == 1 -> finish(PromptReply.Items(listOf(filtered[0].id)))
                    prompt.multiple -> {
                        val ordered = prompt.items.mapNotNull { item -> item.id.takeIf { it in selected } }
                        finish(PromptReply.Items(ordered))
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(Radius.card))
                    .background(Colors.surface)
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(
                    if (prompt.kind == PromptKind.Pick) R.drawable.ic_search else R.drawable.ic_edit,
                    Colors.muted,
                    size = 20.dp,
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) {
                        Text(
                            placeholder,
                            color = Colors.muted,
                            fontSize = TextStyles.body,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Colors.ink, fontSize = TextStyles.body),
                        cursorBrush = SolidColor(Colors.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitFromKeyboard() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    )
                }
                if (text.isNotEmpty()) {
                    RoundButton(
                        R.drawable.ic_close,
                        stringResource(R.string.action_clear),
                        { text = "" },
                        tint = Colors.muted,
                        size = 36.dp,
                        iconSize = 18.dp,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            when (prompt.kind) {
                PromptKind.Input -> {
                    val confirmLabel = prompt.confirm
                        ?: if (text.isNotEmpty()) stringResource(R.string.prompt_use_text, text)
                        else stringResource(R.string.prompt_submit)
                    PromptSubmitCard(label = confirmLabel) {
                        finish(PromptReply.Text(text))
                    }
                }
                PromptKind.Pick -> {
                    if (prompt.allowOther && text.trim().isNotEmpty()) {
                        val trimmed = text.trim()
                        val otherLabel = prompt.confirm ?: stringResource(R.string.prompt_use_text, trimmed)
                        PromptSubmitCard(label = otherLabel) {
                            finish(PromptReply.Text(trimmed))
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 380.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        if (filtered.isEmpty()) {
                            Box(
                                Modifier.fillMaxWidth().padding(vertical = 28.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    stringResource(
                                        if (prompt.items.isEmpty()) R.string.prompt_empty
                                        else R.string.search_none,
                                    ),
                                    color = Colors.muted,
                                    fontSize = TextStyles.subhead,
                                )
                            }
                        } else {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Radius.card))
                                    .background(Colors.surface),
                            ) {
                                filtered.forEachIndexed { index, item ->
                                    if (index > 0) {
                                        Box(
                                            Modifier
                                                .padding(start = 52.dp)
                                                .fillMaxWidth()
                                                .height(1.dp)
                                                .background(Colors.line),
                                        )
                                    }
                                    val isChecked = item.id in selected
                                    PromptItemRow(
                                        item = item,
                                        multiple = prompt.multiple,
                                        checked = isChecked,
                                    ) {
                                        if (prompt.multiple) {
                                            selected = LinkedHashSet(selected).apply {
                                                if (!add(item.id)) remove(item.id)
                                            }
                                        } else {
                                            finish(PromptReply.Items(listOf(item.id)))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (prompt.multiple) {
                        Spacer(Modifier.height(10.dp))
                        val confirmLabel = prompt.confirm
                            ?: stringResource(R.string.prompt_confirm_count, selected.size)
                        PromptSubmitCard(label = confirmLabel) {
                            val ordered = prompt.items.mapNotNull { item -> item.id.takeIf { it in selected } }
                            finish(PromptReply.Items(ordered))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PromptSubmitCard(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(Radius.card))
            .background(Colors.surface)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.ic_return, Colors.accent, size = 20.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            color = Colors.accent,
            fontSize = TextStyles.body,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PromptItemRow(
    item: PromptItem,
    multiple: Boolean,
    checked: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (multiple) {
            Glyph(
                R.drawable.ic_check,
                if (checked) Colors.accent else Colors.line,
                size = 20.dp,
            )
        } else {
            Glyph(promptIconRes(item.icon), Colors.muted, size = 20.dp)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.title,
                color = Colors.ink,
                fontSize = TextStyles.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!item.subtitle.isNullOrBlank()) {
                Text(
                    item.subtitle.orEmpty(),
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!item.detail.isNullOrBlank()) {
            Spacer(Modifier.width(12.dp))
            Text(
                item.detail.orEmpty(),
                color = Colors.muted,
                fontSize = TextStyles.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@DrawableRes
private fun promptIconRes(name: String?): Int = when (name?.lowercase()) {
    "document" -> R.drawable.ic_compose
    "folder" -> R.drawable.ic_sessions
    "branch" -> R.drawable.ic_swap
    "terminal" -> R.drawable.ic_command
    "code" -> R.drawable.ic_build
    "server" -> R.drawable.ic_host
    "database" -> R.drawable.ic_sessions
    "package" -> R.drawable.ic_build
    "globe" -> R.drawable.ic_open_in_new
    "link" -> R.drawable.ic_open_in_new
    "person" -> R.drawable.ic_info
    "tag" -> R.drawable.ic_filter
    "clock" -> R.drawable.ic_info
    "star" -> R.drawable.ic_bolt
    "gear" -> R.drawable.ic_settings
    "plus" -> R.drawable.ic_add
    else -> R.drawable.ic_chevron_right
}
