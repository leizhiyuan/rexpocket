package me.leaver.rexpocket.ui

import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.leaver.rexpocket.R
import me.leaver.rexpocket.data.FontCatalog
import me.leaver.rexpocket.data.SYSTEM_FONT
import me.leaver.rexpocket.data.TerminalFontError
import me.leaver.rexpocket.data.TerminalFontState

@Composable
internal fun FontSettingsDialog(
    state: TerminalFontState,
    typeface: Typeface,
    onSelect: (String) -> Unit,
    onImport: () -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val enabled = !state.busy
    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.terminal_font_title)) {
        Spacer(Modifier.height(Space.s))
        FontPreviewCard(typeface)

        val error = when (state.error) {
            TerminalFontError.TooLarge -> R.string.terminal_font_import_size
            TerminalFontError.Proportional -> R.string.terminal_font_import_proportional
            TerminalFontError.Unreadable -> R.string.terminal_font_import_unreadable
            TerminalFontError.DownloadFailed -> R.string.terminal_font_download_failed
            TerminalFontError.RemoveFailed -> R.string.terminal_font_remove_failed
            null -> null
        }
        if (error != null) {
            Spacer(Modifier.height(Space.m))
            Text(
                stringResource(error),
                color = Colors.danger,
                fontSize = TextStyles.label,
                lineHeight = labelLeading,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.chip))
                    .background(Colors.danger.copy(alpha = 0.10f))
                    .padding(horizontal = Space.l, vertical = Space.m),
            )
        }
        if (state.initializing) {
            Spacer(Modifier.height(Space.s))
            Text(
                stringResource(R.string.terminal_font_loading),
                color = Colors.muted,
                fontSize = TextStyles.label,
                modifier = Modifier.padding(horizontal = Space.l),
            )
        }

        Group(label = stringResource(R.string.terminal_font_section_custom), icons = false) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClick = onImport)
                    .padding(horizontal = Space.l),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val color = if (enabled) Colors.accent else Colors.muted
                Glyph(R.drawable.ic_add, tint = color, size = 20.dp)
                Spacer(Modifier.width(Space.m))
                Text(
                    stringResource(if (state.importing) R.string.terminal_font_importing else R.string.terminal_font_import),
                    color = color,
                    fontSize = TextStyles.body,
                    fontWeight = FontWeight.Medium,
                )
            }
            for (font in state.imported) {
                FontRow(
                    title = font.name,
                    detail = stringResource(R.string.terminal_font_imported),
                    selected = state.selected == font.id,
                    enabled = enabled,
                    onRemove = { onRemove(font.id) },
                    onSelect = { onSelect(font.id) },
                )
            }
        }

        Group(label = stringResource(R.string.terminal_font_section_catalog), icons = false) {
            FontRow(
                title = stringResource(R.string.terminal_font_system),
                detail = stringResource(R.string.terminal_font_system_detail),
                selected = state.selected == SYSTEM_FONT,
                enabled = enabled,
                onSelect = { onSelect(SYSTEM_FONT) },
            )
            for (font in FontCatalog.fonts) {
                val downloaded = font.id in state.available
                val detail = when {
                    state.downloading == font.id -> stringResource(R.string.terminal_font_downloading, (state.progress * 100).toInt())
                    downloaded -> stringResource(R.string.terminal_font_saved)
                    else -> stringResource(R.string.terminal_font_download, font.downloadMb)
                }
                FontRow(
                    title = font.name,
                    detail = detail,
                    selected = state.selected == font.id,
                    enabled = enabled,
                    removeLabel = R.string.terminal_font_delete_download,
                    onRemove = if (downloaded) ({ onRemove(font.id) }) else null,
                    onSelect = { onSelect(font.id) },
                )
            }
        }

        Text(
            stringResource(R.string.terminal_font_credit),
            color = Colors.muted,
            fontSize = TextStyles.label,
            lineHeight = labelLeading,
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.l),
        )
    }
}

@Composable
private fun FontPreviewCard(typeface: Typeface) {
    val family = FontFamily(typeface)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.card))
            .background(Colors.terminal)
            .border(1.dp, Colors.line, RoundedCornerShape(Radius.card))
            .padding(horizontal = Space.l, vertical = 14.dp),
    ) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = Colors.ok, fontWeight = FontWeight.SemiBold)) { append("❯ ") }
                withStyle(SpanStyle(color = Colors.ink)) { append("Aa 0O 1l {} [] => != ->") }
            },
            fontFamily = family,
            fontSize = TextStyles.subhead,
            lineHeight = 22.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            stringResource(R.string.terminal_font_preview_text) + "  \uE0B0 \uF07B \uE718 \uDB80\uDE4B",
            color = Colors.muted,
            fontFamily = family,
            fontSize = TextStyles.subhead,
            lineHeight = 22.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FontRow(
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onRemove: (() -> Unit)? = null,
    removeLabel: Int = R.string.terminal_font_remove,
    onSelect: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.65f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 58.dp)
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
                .padding(start = Space.l, end = if (onRemove == null) Space.l else Space.xs, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = Colors.ink,
                    fontSize = TextStyles.body,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    detail,
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                Spacer(Modifier.width(Space.m))
                Glyph(R.drawable.ic_check, Colors.accent, size = 20.dp)
            }
        }
        if (onRemove != null) {
            RoundButton(
                icon = R.drawable.ic_delete,
                spoken = stringResource(removeLabel, title),
                onClick = onRemove,
                tint = Colors.muted,
                iconSize = 18.dp,
                enabled = enabled,
                modifier = Modifier.padding(end = Space.xs),
            )
        }
    }
}
