package me.leaver.rexpocket.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo

/**
 * Full-screen Material 3 multitasking tab switcher inspired by Rex iOS:
 * a 2-column grid of terminal-themed tab preview cards, with a bottom host/session pill and
 * session page dots for jumping directly between sessions.
 */
@Composable
internal fun SessionGridSheet(
    state: PocketState,
    view: SessionView,
    hostLabel: String,
    onDismiss: () -> Unit,
    onSelectTab: (String) -> Unit,
    onTabActions: (String) -> Unit,
    onNewTab: () -> Unit,
    onNewSession: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenSessionsList: () -> Unit,
    onOpenActions: () -> Unit,
) {
    val activeTab = view.activeWindow()
    val activeTitle = activeTab?.let { tabTitle(view, it, state) }
    val activePath = state.workingDirectory?.displayPath
    val themeColors = Colors.terminalPreset.colors(Colors.isDark)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        DialogEdgeToEdge()
        SystemBarAppearance(Colors.isDark)
        Column(
            Modifier
                .fillMaxSize()
                .background(Colors.bg)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar: Close (X), current tab icon + title + session, More (...)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundButton(
                    R.drawable.ic_close,
                    stringResource(R.string.action_close),
                    onDismiss,
                    modifier = Modifier.floating(),
                    size = 42.dp,
                )
                Spacer(Modifier.width(12.dp))
                TabPaneIcons(activeTab, state, size = 34.dp, outline = Colors.bg)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SingleLineLabel(
                            activeTitle?.text.orEmpty(),
                            color = Colors.ink,
                            fontWeight = FontWeight.SemiBold,
                            keepPathEnd = activeTitle?.fromDirectory == true,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (activePath != null && activeTitle?.fromDirectory != true && activeTitle?.text?.contains(activePath) != true) {
                            Spacer(Modifier.width(6.dp))
                            SingleLineLabel(
                                activePath,
                                color = Colors.muted,
                                fontSize = TextStyles.subhead,
                                keepPathEnd = true,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                    Text(
                        view.label,
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                RoundButton(
                    R.drawable.ic_more,
                    stringResource(R.string.action_more),
                    onOpenActions,
                    modifier = Modifier.floating(),
                    size = 42.dp,
                )
            }

            // 2-column grid of tab preview cards + trailing "+ New tab" card.
            // Horizontal swipe switches between sessions (aligned with Rex iOS's session pager).
            val entries: List<WindowInfo?> = view.windows + listOf(null)
            val rows = entries.chunked(2)
            val haptics = LocalHapticFeedback.current
            val swipeThresholdPx = with(LocalDensity.current) { 72.dp.toPx() }
            val currentState by rememberUpdatedState(state)
            val currentSessionId by rememberUpdatedState(state.activeSessionId)
            val currentOpenSession by rememberUpdatedState(onOpenSession)
            var dragTotal by remember { mutableFloatStateOf(0f) }
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(swipeThresholdPx) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragTotal = 0f },
                            onDragCancel = { dragTotal = 0f },
                            onDragEnd = {
                                val list = currentState.sessions
                                if (list.size > 1 && kotlin.math.abs(dragTotal) >= swipeThresholdPx) {
                                    val idx = list.indexOfFirst { it.id == currentSessionId }
                                    if (idx >= 0) {
                                        val next = if (dragTotal < 0f) idx + 1 else idx - 1
                                        if (next in list.indices && currentState.canOpenSession(list[next].id)) {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            currentOpenSession(list[next].id)
                                        }
                                    }
                                }
                                dragTotal = 0f
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                dragTotal += dragAmount
                            },
                        )
                    },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(rows) { pair ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (item in pair) {
                            Box(Modifier.weight(1f)) {
                                if (item != null) {
                                    TabPreviewCard(
                                        view = view,
                                        window = item,
                                        state = state,
                                        active = item.id == activeTab?.id,
                                        themeColors = themeColors,
                                        onClick = { onSelectTab(item.id) },
                                        onLongClick = { onTabActions(item.id) },
                                    )
                                } else {
                                    NewTabGridCard(onClick = onNewTab)
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            // Bottom host pill, session label, and session page dots
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BoxWithConstraints(contentAlignment = Alignment.Center) {
                    if (maxWidth < 120.dp + 160.dp * LocalDensity.current.fontScale) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            HostSelector(hostLabel, onOpenSessionsList)
                            NewSessionButton(state.phase == Phase.Live, onNewSession)
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HostSelector(hostLabel, onOpenSessionsList, Modifier.weight(1f, fill = false))
                            NewSessionButton(state.phase == Phase.Live, onNewSession)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    view.label,
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (state.sessions.size > 1) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        state.sessions.forEach { session ->
                            val current = session.id == state.activeSessionId
                            Box(
                                Modifier
                                    .size(if (current) 8.dp else 6.dp)
                                    .clip(CircleShape)
                                    .background(if (current) Colors.ink else Colors.muted.copy(alpha = 0.45f))
                                    .clickable(enabled = !current && state.canOpenSession(session.id)) { onOpenSession(session.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HostSelector(hostLabel: String, onOpenSessionsList: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .floating(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onOpenSessionsList)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.ic_host, Colors.ink, size = 18.dp)
        Spacer(Modifier.width(8.dp))
        Text(
            hostLabel.ifBlank { stringResource(R.string.sessions) },
            modifier = Modifier.weight(1f, fill = false),
            color = Colors.ink,
            fontSize = TextStyles.subhead,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        Glyph(R.drawable.ic_swap, Colors.muted, size = 16.dp)
    }
}

private val TabCardHeight = 200.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabPreviewCard(
    view: SessionView,
    window: WindowInfo,
    state: PocketState,
    active: Boolean,
    themeColors: TerminalThemeColors,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val title = tabTitle(view, window, state)
    val focusedBlock = window.focusedBlock()
    val directory = focusedBlock?.id?.let { state.directories[it]?.displayPath }
    val program = tabProgram(window, state)
    val activity = window.blocks.firstNotNullOfOrNull { state.blockStatus[it.id] }
    val busy = activity != null && (activity.state == "working" || activity.state == "blocked")
    val selected = stringResource(R.string.state_selected)
    val cardShape = RoundedCornerShape(Radius.card)
    val headerBg = if (active) Colors.keyOn else Colors.surface
    val borderColor = if (active) Colors.accent else Colors.line
    val borderWidth = if (active) 2.dp else 1.dp

    Column(
        Modifier
            .fillMaxWidth()
            .height(TabCardHeight)
            .clip(cardShape)
            .background(themeColors.background)
            .border(borderWidth, borderColor, cardShape)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .semantics { if (active) stateDescription = selected },
    ) {
        // Integrated tab title bar inside the card so title and preview never visually detach
        Row(
            Modifier
                .fillMaxWidth()
                .background(headerBg)
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabPaneIcons(window, state, size = 22.dp, outline = headerBg)
            Spacer(Modifier.width(8.dp))
            SingleLineLabel(
                title.text,
                color = Colors.ink,
                fontSize = TextStyles.label,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                keepPathEnd = title.fromDirectory,
                modifier = Modifier.weight(1f),
            )
            if (busy) {
                Spacer(Modifier.width(6.dp))
                Dot(statusTint(activity), 6.dp)
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Colors.line),
        )

        // Terminal-themed preview surface
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Miniature terminal header row
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    if (program != null) "$ $program" else "$",
                    color = themeColors.foreground.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (window.blocks.size > 1) {
                    Text(
                        pluralStringResource(R.plurals.pane_count, window.blocks.size, window.blocks.size),
                        color = themeColors.foreground.copy(alpha = 0.65f),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
            }

            // Middle structured preview of panes & status inside this tab
            Column(
                Modifier.weight(1f).padding(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (directory != null) {
                    Text(
                        directory,
                        color = themeColors.foreground.copy(alpha = 0.55f),
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                window.blocks.take(3).forEach { block ->
                    val rec = state.blockStatus[block.id]
                    val prog = paneTitle(block, rec, state.programs[block.id])
                    val word = rec?.let { statusWord(it) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(rec?.let { statusTint(it) } ?: themeColors.cursor.copy(alpha = 0.6f), 5.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (word != null) "$prog · $word" else prog,
                            color = themeColors.foreground.copy(alpha = 0.88f),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Bottom subtle prompt line
            Row(verticalAlignment = Alignment.CenterVertically) {
                val statusColor = activity?.let { statusTint(it) } ?: themeColors.cursor
                val statusLabel = activity?.let { statusWord(it) }
                if (statusLabel != null) {
                    Dot(statusColor, 6.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        statusLabel,
                        color = statusColor,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        "> _",
                        color = themeColors.foreground.copy(alpha = 0.4f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun NewTabGridCard(onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .height(TabCardHeight)
            .clip(RoundedCornerShape(Radius.card))
            .background(Colors.surface)
            .border(1.dp, Colors.line, RoundedCornerShape(Radius.card))
            .clickable(role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(R.drawable.ic_add, Colors.accent, size = 28.dp)
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.menu_new_tab),
            color = Colors.accent,
            fontSize = TextStyles.label,
            fontWeight = FontWeight.Medium,
        )
    }
}
