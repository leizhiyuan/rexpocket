package me.leaver.rexpocket.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo

internal fun sessionGridPages(state: PocketState, fallbackView: SessionView): List<ListedSession> =
    state.sessions.ifEmpty { listOf(ListedSession(fallbackView.sessionId, fallbackView.label)) }

internal fun resolveSessionGridPageIndex(
    pages: List<ListedSession>,
    trackedSessionId: String?,
    fallbackIndex: Int,
): Int {
    if (pages.isEmpty()) return 0
    val trackedIndex = trackedSessionId?.let { id -> pages.indexOfFirst { it.id == id } } ?: -1
    return if (trackedIndex >= 0) trackedIndex else fallbackIndex.coerceIn(0, pages.lastIndex)
}

internal fun sessionGridViewFor(
    state: PocketState,
    fallbackView: SessionView,
    sessionId: String,
): SessionView? = state.views[sessionId] ?: fallbackView.takeIf { it.sessionId == sessionId }

/**
 * Full-screen Material 3 multitasking tab switcher inspired by Rex iOS:
 * a horizontal pager over the current host's sessions, where each page shows a 2-column grid of
 * terminal-themed tab preview cards, with a bottom host pill and interactive session page dots.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionGridSheet(
    state: PocketState,
    view: SessionView,
    hostLabel: String,
    onDismiss: () -> Unit,
    onSelectTab: (sessionId: String, windowId: String) -> Unit,
    onTabActions: (sessionId: String, windowId: String) -> Unit,
    onNewTab: (sessionId: String) -> Unit,
    onNewSession: () -> Unit,
    onOpenSession: (sessionId: String) -> Unit,
    onOpenSessionsList: () -> Unit,
    onOpenActions: (sessionId: String) -> Unit,
) {
    val pages = sessionGridPages(state, view)
    val pageIds = pages.map { it.id }
    val initialIndex = remember {
        resolveSessionGridPageIndex(pages, state.activeSessionId ?: view.sessionId, 0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex, pageCount = { pages.size })
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val themeColors = Colors.terminalPreset.colors(Colors.isDark)

    var trackedSessionId by remember { mutableStateOf(pages.getOrNull(initialIndex)?.id ?: view.sessionId) }
    var lastPageIds by remember { mutableStateOf(pageIds) }
    LaunchedEffect(pagerState.currentPage, pageIds) {
        if (pageIds != lastPageIds) {
            lastPageIds = pageIds
            val target = resolveSessionGridPageIndex(pages, trackedSessionId, pagerState.currentPage)
            if (target != pagerState.currentPage) {
                pagerState.scrollToPage(target)
            }
            trackedSessionId = pages.getOrNull(target)?.id ?: trackedSessionId
        } else {
            trackedSessionId = pages.getOrNull(pagerState.currentPage)?.id ?: trackedSessionId
        }
    }

    var hapticPage by remember { mutableIntStateOf(initialIndex) }
    LaunchedEffect(pagerState.settledPage) {
        if (pagerState.settledPage != hapticPage) {
            hapticPage = pagerState.settledPage
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    val currentPageIndex = pagerState.currentPage.coerceIn(0, pages.lastIndex)
    val currentPageSession = pages[currentPageIndex]
    val currentPageView = sessionGridViewFor(state, view, currentPageSession.id)
    val headerTab = currentPageView?.activeWindow()
    val headerTitle = headerTab?.let { tabTitle(currentPageView, it, state) }
    val headerPath = headerTab?.focusedBlock()?.id?.let { state.directories[it]?.displayPath }
    val headerSessionLabel = currentPageView?.label ?: currentPageSession.label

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
            // Top bar: Close (X), browsed session's tab icon + title + session label, More (...)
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
                TabPaneIcons(headerTab, state, size = 34.dp, outline = Colors.bg)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SingleLineLabel(
                            headerTitle?.text ?: headerSessionLabel,
                            color = Colors.ink,
                            fontWeight = FontWeight.SemiBold,
                            keepPathEnd = headerTitle?.fromDirectory == true,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (headerPath != null && headerTitle?.fromDirectory != true && headerTitle?.text?.contains(headerPath) != true) {
                            Spacer(Modifier.width(6.dp))
                            SingleLineLabel(
                                headerPath,
                                color = Colors.muted,
                                fontSize = TextStyles.subhead,
                                keepPathEnd = true,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                    }
                    if (headerTitle != null) {
                        Text(
                            headerSessionLabel,
                            color = Colors.muted,
                            fontSize = TextStyles.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                RoundButton(
                    R.drawable.ic_more,
                    stringResource(R.string.action_more),
                    { onOpenActions(currentPageSession.id) },
                    modifier = Modifier.floating(),
                    size = 42.dp,
                )
            }

            // Horizontal pager across sessions; each page displays a 2-column grid of tab cards.
            HorizontalPager(
                state = pagerState,
                key = { pages[it].id },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { page ->
                val pageSession = pages[page]
                val pageView = sessionGridViewFor(state, view, pageSession.id)
                val isCurrentSession = pageSession.id == state.activeSessionId
                if (pageView != null) {
                    val pageActiveTab = pageView.activeWindow()
                    val entries: List<WindowInfo?> = pageView.windows + listOf(null)
                    val rows = entries.chunked(2)
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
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
                                                view = pageView,
                                                window = item,
                                                state = state,
                                                active = isCurrentSession && item.id == pageActiveTab?.id,
                                                themeColors = themeColors,
                                                onClick = { onSelectTab(pageSession.id, item.id) },
                                                onLongClick = { onTabActions(pageSession.id, item.id) },
                                            )
                                        } else {
                                            NewTabGridCard(onClick = { onNewTab(pageSession.id) })
                                        }
                                    }
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else {
                    SessionUnloadedGridPage(
                        sessionLabel = pageSession.label,
                        onOpen = { onOpenSession(pageSession.id) },
                    )
                }
            }

            // Bottom host pill, browsed session label, and interactive session page dots
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HostSelector(hostLabel, onOpenSessionsList, Modifier.align(Alignment.CenterVertically))
                    NewSessionButton(state.phase == Phase.Live, onNewSession, Modifier.align(Alignment.CenterVertically))
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    headerSessionLabel,
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (pages.size > 1) {
                    val selectedText = stringResource(R.string.state_selected)
                    val dotSwipeThresholdPx = with(LocalDensity.current) { 36.dp.toPx() }
                    val latestPageCount by rememberUpdatedState(pages.size)
                    val latestCurrentPage by rememberUpdatedState(currentPageIndex)
                    var dotDragTotal by remember { mutableFloatStateOf(0f) }
                    Row(
                        modifier = Modifier
                            .pointerInput(dotSwipeThresholdPx) {
                                detectHorizontalDragGestures(
                                    onDragStart = { dotDragTotal = 0f },
                                    onDragCancel = { dotDragTotal = 0f },
                                    onDragEnd = {
                                        if (kotlin.math.abs(dotDragTotal) >= dotSwipeThresholdPx) {
                                            val delta = if (dotDragTotal < 0f) 1 else -1
                                            val target = (latestCurrentPage + delta)
                                                .coerceIn(0, (latestPageCount - 1).coerceAtLeast(0))
                                            if (target != latestCurrentPage) {
                                                scope.launch { pagerState.animateScrollToPage(target) }
                                            }
                                        }
                                        dotDragTotal = 0f
                                    },
                                    onHorizontalDrag = { _, dragAmount ->
                                        dotDragTotal += dragAmount
                                    },
                                )
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        pages.forEachIndexed { index, session ->
                            val current = index == currentPageIndex
                            Box(
                                modifier = Modifier
                                    .size(width = 20.dp, height = 36.dp)
                                    .clickable(role = Role.Tab) {
                                        if (!current) {
                                            scope.launch { pagerState.animateScrollToPage(index) }
                                        }
                                    }
                                    .semantics {
                                        contentDescription = session.label
                                        if (current) stateDescription = selectedText
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier
                                        .size(if (current) 8.dp else 6.dp)
                                        .clip(CircleShape)
                                        .background(if (current) Colors.ink else Colors.muted.copy(alpha = 0.45f)),
                                )
                            }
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

@Composable
private fun SessionUnloadedGridPage(
    sessionLabel: String,
    onOpen: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.TopStart,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .height(TabCardHeight)
                .clip(RoundedCornerShape(Radius.card))
                .background(Colors.surface)
                .border(1.dp, Colors.line, RoundedCornerShape(Radius.card))
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                sessionLabel,
                color = Colors.ink,
                fontSize = TextStyles.body,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.session_open_to_load),
                color = Colors.accent,
                fontSize = TextStyles.label,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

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
