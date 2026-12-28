package me.leaver.rexpocket.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filterIsInstance
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.ProgramRecord
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.TailnetPath
import me.leaver.rexpocket.core.WindowInfo
import me.leaver.rexpocket.data.CachedHome
import me.leaver.rexpocket.data.SavedHost

// The hosts, each with its sessions under it and their tabs under those: one list to search, one
// place to connect from.
//
// Everything sits on two keylines, the way the reference lines up: [KEY_MARK] for the host's mark,
// a session's name and a tab's tile, [KEY_TEXT] for every title. Trailing controls sit in 48 dp
// slots flush with the right edge, so a menu, a fold and a row's chevron share one centre line.

/** The page margin: the cards and the floating controls stand this far from the screen's edge. */
private val PAGE = 16.dp

/** The first keyline, inside the page margin: marks, session names, tiles. */
private val KEY_MARK = 16.dp

/** The second keyline, inside the page margin: every title. */
private val KEY_TEXT = 64.dp

private val TILE = 36.dp

private enum class SessionAction { Menu, Rename, End }

private data class SessionTarget(val hostId: String, val sessionId: String, val action: SessionAction)

/** One session of a host, with the tabs the phone knows of; [view] is null until it is loaded. */
private data class HomeSession(
    val session: ListedSession,
    val view: SessionView?,
    val tabs: List<WindowInfo>,
    val activity: Boolean,
    val fresh: Boolean,
    val settled: Boolean,
)

/**
 * Keeps live session rows visually settled during a brief reconnect while [displayPhase] stays
 * [Phase.Live], matching [rememberSettledPhase].
 */
internal fun isSessionSettled(state: PocketState, displayPhase: Phase, sessionId: String): Boolean =
    state.hasFreshView(sessionId) ||
        (displayPhase == Phase.Live && state.phase == Phase.Reconnecting && sessionId in state.views)

/** A pane that is working or waiting is what the eye filters on. */
private fun PocketState.activityOf(block: BlockInfo): ProgramRecord? =
    blockStatus[block.id]?.takeIf { it.state == "working" || it.state == "blocked" }

/** The folds of the list, as one saveable value: which hosts and sessions are open. */
private val StringSetSaver = Saver<Set<String>, List<String>>(
    save = { it.toList() },
    restore = { it.toSet() },
)

private val HostFilterSaver = Saver<HostFilter, List<String>>(
    save = { listOf(it.mode.name, if (it.selectedHostIds == null) "all" else "selected") + it.selectedHostIds.orEmpty() },
    restore = {
        HostFilter(
            mode = HostFilterMode.entries.firstOrNull { mode -> mode.name == it.firstOrNull() } ?: HostFilterMode.All,
            selectedHostIds = if (it.getOrNull(1) == "selected") it.drop(2).toSet() else null,
        )
    },
)

@Composable
internal fun HomeScreen(
    hosts: List<SavedHost>,
    selectedHostId: String?,
    hostStates: Map<String, PocketState>,
    /** True while the open pane stands beside this list, so the tab on the right carries a mark. */
    detail: Boolean = false,
    /** Reserves the top header band for the window's pinned sidebar toggle in two-pane mode. */
    reserveSidebarToggle: Boolean = false,
    /** Reports whether the top search bar is open, so an anchored sidebar toggle can step aside. */
    onSearchOpenChanged: (Boolean) -> Unit = {},
    tailnetPaths: Map<String, TailnetPath>,
    opening: Opening?,
    busySessions: Set<Pair<String, String>> = emptySet(),
    cachedHome: (String) -> CachedHome,
    onBrowse: () -> Unit,
    onConnect: (SavedHost) -> Unit,
    onOpenSession: (SavedHost, String) -> Unit,
    onOpenTab: (SavedHost, String, String) -> Unit,
    onNewSession: (SavedHost) -> Unit,
    onNewTab: (SavedHost, String) -> Unit,
    onRenameSession: (hostId: String, sessionId: String, label: String) -> Unit,
    onEndEmptySession: (hostId: String, sessionId: String) -> Unit,
    onDisconnect: (String) -> Unit,
    onRetry: (String) -> Unit,
    onProbePath: (String) -> Unit,
    onDismissHostNotice: (String, Long) -> Unit,
    onAddHost: () -> Unit,
    onEditHost: (SavedHost) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var sessionTarget by remember { mutableStateOf<SessionTarget?>(null) }
    var menuHost by remember { mutableStateOf<SavedHost?>(null) }
    var hostFilterOpen by remember { mutableStateOf(false) }
    // What the person was looking at survives the window being rebuilt under it, which a resize in
    // a free-form window does: the search stays open on its query, and the folds stay folded.
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var activeOnly by rememberSaveable { mutableStateOf(false) }
    var hostFilter by rememberSaveable(stateSaver = HostFilterSaver) { mutableStateOf(HostFilter()) }
    var collapsedHosts by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    var collapsedSessions by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet<String>()) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val closeSearch: () -> Unit = {
        searchOpen = false
        query = ""
        keyboard?.hide()
    }

    LaunchedEffect(searchOpen) {
        onSearchOpenChanged(searchOpen)
        if (searchOpen) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    // Back closes the search first, as the platform's search does.
    BackHandler(enabled = searchOpen, onBack = closeSearch)

    if (hosts.isEmpty()) {
        EmptyHome(onAdd = onAddHost)
    } else {
        val listState = rememberLazyListState()
        // A user's drag supersedes automatic restore. Restoring the list position or
        // scrolling after an explicit open must not cancel that open.
        if (opening == null) {
            LaunchedEffect(listState, onBrowse) {
                listState.interactionSource.interactions.filterIsInstance<DragInteraction.Start>().collect { onBrowse() }
            }
        }
        val q = query.trim().lowercase()
        val settledPhases = hosts.associate { host ->
            host.id to key(host.id) { rememberSettledPhase((hostStates[host.id] ?: PocketState()).phase) }
        }
        // Visibility is independent from the connections and alerts owned by the model.
        val visibleHosts = hosts.filter { hostFilter.includes(it.id, hostStates[it.id]?.phase) }
        val rows = visibleHosts.mapNotNull { host ->
            val state = hostStates[host.id] ?: PocketState()
            val displayPhase = settledPhases[host.id] ?: state.phase
            val cached = cachedHome(host.id)
            val allSessions = if (state.phase == Phase.Live || state.sessions.isNotEmpty()) state.sessions else cached.sessions
            val hostMatch = q.isEmpty() || host.label.lowercase().contains(q) || host.host.contains(q)
            val sessions = allSessions.mapNotNull { session ->
                val view = state.views[session.id] ?: cached.views[session.id]
                val tabs = view?.windows.orEmpty()
                val sessionActivity = tabs.any { window -> window.blocks.any { state.activityOf(it) != null } }
                if (activeOnly && !sessionActivity) return@mapNotNull null
                val labelMatch = hostMatch || session.label.lowercase().contains(q)
                // The eye keeps the tabs that are doing something; search then narrows by name.
                val activeTabs = if (activeOnly) tabs.filter { window -> window.blocks.any { state.activityOf(it) != null } } else tabs
                val shownTabs = if (labelMatch || view == null) activeTabs else activeTabs.filter { tabTitle(view, it, state).text.lowercase().contains(q) }
                if (!labelMatch && shownTabs.isEmpty()) return@mapNotNull null
                val fresh = state.hasFreshView(session.id)
                val settled = isSessionSettled(state, displayPhase, session.id)
                HomeSession(session, view, shownTabs, sessionActivity, fresh = fresh, settled = settled)
            }
            if (sessions.isEmpty() && (activeOnly || !hostMatch)) return@mapNotNull null
            host to sessions
        }
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Column(Modifier.fillMaxSize().background(Colors.bg).statusBarsPadding().imePadding()) {
            if (searchOpen) {
                SearchBar(query = query, focus = focus, onQuery = { query = it }, onClose = closeSearch)
            } else if (reserveSidebarToggle) {
                Spacer(Modifier.height(64.dp))
            }
            Box(Modifier.weight(1f)) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        start = PAGE,
                        end = PAGE,
                        top = if (searchOpen || reserveSidebarToggle) 0.dp else 8.dp,
                        // Clear of the floating controls, so the last tab can be scrolled above them.
                        bottom = if (searchOpen) 16.dp else navBottom + 104.dp,
                    ),
                ) {
                    rows.forEachIndexed { index, (host, sessions) ->
                        val state = hostStates[host.id] ?: PocketState()
                        val displayPhase = settledPhases[host.id] ?: state.phase
                        val connected = host.id in hostStates
                        val hostExpanded = host.id !in collapsedHosts || searchOpen
                        item(key = "host-${host.id}") {
                            if (index > 0) Spacer(Modifier.height(12.dp))
                            HostHeader(
                                host = host,
                                live = connected,
                                status = if (connected) phaseText(state.copy(phase = displayPhase)) else null,
                                phase = if (connected) displayPhase else null,
                                sessionCount = sessions.size,
                                expanded = hostExpanded,
                                onToggle = {
                                    if (connected) {
                                        onBrowse()
                                        collapsedHosts = if (hostExpanded) collapsedHosts + host.id else collapsedHosts - host.id
                                    } else {
                                        onConnect(host)
                                    }
                                },
                                canCreate = opening?.isCreate != true && state.phase != Phase.Failed,
                                onNewSession = { onNewSession(host) },
                                onMenu = { onBrowse(); menuHost = host },
                            )
                            if (connected) HostStatus(state, tailnetPaths[host.id],
                                { onRetry(host.id) }, { onProbePath(host.id) }, { onDismissHostNotice(host.id, it) })
                        }
                        if (hostExpanded) {
                            sessions.forEach { row ->
                                val sessionKey = sessionRowKey(host.id, row.session.id)
                                val sessionExpanded = sessionKey !in collapsedSessions || searchOpen
                                val sessionOpening = opening?.takeIf { it.hostId == host.id && it.sessionId == row.session.id }
                                val openingThis = sessionOpening != null
                                val busyThis = (host.id to row.session.id) in busySessions
                                item(key = sessionRowKey(host.id, row.session.id)) {
                                    SessionHeader(
                                        row = row,
                                        opening = openingThis,
                                        busy = busyThis,
                                        expanded = sessionExpanded,
                                        onToggle = {
                                            onBrowse()
                                            collapsedSessions = if (sessionExpanded) collapsedSessions + sessionKey else collapsedSessions - sessionKey
                                        },
                                        onNewTab = { onNewTab(host, row.session.id) },
                                        onMenu = {
                                            onBrowse()
                                            sessionTarget = SessionTarget(host.id, row.session.id, SessionAction.Menu)
                                        },
                                    )
                                }
                                if (sessionExpanded) {
                                    item(key = tabsRowKey(host.id, row.session.id)) {
                                        if (row.tabs.isEmpty()) {
                                            EmptyTabs(
                                                text = when {
                                                    openingThis -> stringResource(R.string.session_opening)
                                                    !row.settled -> stringResource(R.string.session_cached)
                                                    else -> stringResource(R.string.no_tabs)
                                                },
                                                canOpen = !row.fresh && !openingThis && !busyThis && state.phase != Phase.Failed,
                                                onOpen = { onOpenSession(host, row.session.id) },
                                            )
                                        } else {
                                            TabCard(
                                                hostId = host.id,
                                                row = row,
                                                state = state,
                                                opening = sessionOpening,
                                                open = detail && row.settled && selectedHostId == host.id && state.activeSessionId == row.session.id,
                                                onOpen = { windowId -> onOpenTab(host, row.session.id, windowId) },
                                            )
                                        }
                                        Spacer(Modifier.height(4.dp))
                                    }
                                }
                            }
                        }
                    }
                    if (rows.isEmpty()) {
                        item(key = "no-matching-hosts") {
                            NotFound(
                                text = stringResource(when {
                                    visibleHosts.isEmpty() && hostFilter.mode == HostFilterMode.Online -> R.string.host_filter_no_online
                                    visibleHosts.isEmpty() && hostFilter.mode == HostFilterMode.Selected -> R.string.host_filter_no_selected
                                    activeOnly -> R.string.no_activity
                                    else -> R.string.search_none
                                }),
                                onReset = {
                                    onBrowse()
                                    hostFilter = hostFilter.copy(mode = HostFilterMode.All)
                                    activeOnly = false
                                    closeSearch()
                                },
                            )
                        }
                    }
                    // The list is the only place a host is added from, so the way to add one is at
                    // the end of it - above it, there is nothing until a host exists.
                    if (!searchOpen && hosts.isNotEmpty()) {
                        item(key = "add-host") {
                            Spacer(Modifier.height(12.dp))
                            AddHostRow(onClick = { onBrowse(); onAddHost() })
                        }
                    }
                }
                if (!searchOpen) {
                    val hasAnyActivity = hostStates.values.any { st ->
                        st.phase == Phase.Live && st.views.values.any { v ->
                            v.windows.any { w -> w.blocks.any { st.activityOf(it) != null } }
                        }
                    }
                    FloatingControls(
                        activeOnly = activeOnly,
                        hasAnyActivity = hasAnyActivity,
                        hostFilterMode = hostFilter.mode,
                        onHostFilter = { onBrowse(); hostFilterOpen = true },
                        onSettings = { onBrowse(); onOpenSettings() },
                        onEye = { onBrowse(); activeOnly = !activeOnly },
                        onSearch = { onBrowse(); searchOpen = true },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }

    if (hostFilterOpen) {
        HostFilterSheet(
            hosts = hosts,
            hostStates = hostStates,
            filter = hostFilter,
            onMode = { hostFilter = hostFilter.selectMode(it, hosts.map { host -> host.id }) },
            onToggle = { hostFilter = hostFilter.toggle(it, hosts.map { host -> host.id }) },
            onDismiss = { hostFilterOpen = false },
        )
    }

    sessionTarget?.let { target ->
        val (hostId, id, action) = target
        val state = hostStates[hostId]
        val session = state?.sessions?.firstOrNull { it.id == id }
        val dismiss = { sessionTarget = null }
        if (session == null || !state.hasFreshView(id) || (hostId to id) in busySessions || (action == SessionAction.End && !state.isEmptySession(id))) {
            LaunchedEffect(target) { dismiss() }
        } else when (action) {
            SessionAction.Menu -> ActionSheet(onDismiss = dismiss, title = session.label) {
                Group {
                    SheetItem(stringResource(R.string.menu_rename_session), icon = R.drawable.ic_edit) {
                        sessionTarget = target.copy(action = SessionAction.Rename)
                    }
                    if (state.isEmptySession(id)) {
                        SheetItem(stringResource(R.string.menu_kill_session), Colors.danger, icon = R.drawable.ic_delete) {
                            sessionTarget = target.copy(action = SessionAction.End)
                        }
                    }
                }
            }
            SessionAction.Rename -> RenameDialog(Rename(Level.Session, id, session.label), onDismiss = dismiss) {
                onRenameSession(hostId, id, it)
            }
            SessionAction.End -> ConfirmCloseDialog(Confirm(Level.Session, id, session.label), onDismiss = dismiss) {
                dismiss()
                onEndEmptySession(hostId, id)
            }
        }
    }
    menuHost?.let { host ->
        ActionSheet(onDismiss = { menuHost = null }, title = host.label) {
            Group {
                SheetItem(stringResource(R.string.session_new), icon = R.drawable.ic_add) {
                    menuHost = null
                    onNewSession(host)
                }
                SheetItem(stringResource(R.string.action_edit_host), icon = R.drawable.ic_edit) {
                    menuHost = null
                    onEditHost(host)
                }
                if (host.id in hostStates) {
                    SheetItem(stringResource(R.string.action_disconnect), Colors.danger, icon = R.drawable.ic_disconnect) {
                        menuHost = null
                        onDisconnect(host.id)
                    }
                }
            }
        }
    }
}

/** The fold's chevron: down while open, turned to point right while folded. */
@Composable
private fun FoldChevron(expanded: Boolean, size: Dp = 48.dp) {
    val turn by animateFloatAsState(if (expanded) 0f else -90f, label = "fold")
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Glyph(R.drawable.ic_expand, Colors.muted, Modifier.rotate(turn))
    }
}

/**
 * One host: its mark, its name with the connection's dot, and what it is doing. Tapping it folds
 * its sessions, or connects it when it is not the one open; the menu edits it.
 */
@Composable
private fun HostHeader(
    host: SavedHost,
    live: Boolean,
    status: String?,
    phase: Phase?,
    sessionCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    canCreate: Boolean,
    onNewSession: () -> Unit,
    onMenu: () -> Unit,
) {
    val folded = stringResource(R.string.state_folded)
    Layout(
        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(Radius.card))
            .clickable(onClick = onToggle)
            .semantics { if (live && !expanded) stateDescription = folded }
            .padding(start = KEY_MARK),
        content = {
            // Use the leading slot for the fold affordance so the host name stays readable.
            if (live) {
                FoldChevron(expanded, size = 24.dp)
            } else {
                Glyph(R.drawable.ic_host, Colors.muted, size = 24.dp)
            }
            Column(Modifier.padding(vertical = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        host.label,
                        color = Colors.ink,
                        fontSize = TextStyles.title,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (live) {
                        Spacer(Modifier.width(8.dp))
                        Dot(phaseTint(phase ?: Phase.Idle), 8.dp)
                    }
                }
                Text(
                    (if (live) status.orEmpty() else stringResource(R.string.host_not_connected)) +
                        if (sessionCount > 0) " · " + pluralStringResource(R.plurals.session_count, sessionCount, sessionCount) else "",
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            NewSessionButton(canCreate, onNewSession)
            RoundButton(R.drawable.ic_more, stringResource(R.string.action_more), onMenu, tint = Colors.muted, size = 48.dp)
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leading = measurables[0].measure(loose)
        val action = measurables[2].measure(loose)
        val more = measurables[3].measure(loose)
        val textStart = (KEY_TEXT - KEY_MARK).roundToPx()
        val maxWidth = constraints.maxWidth
        val inlineTitleWidth = (maxWidth - textStart - action.width - more.width).coerceAtLeast(0)
        val stack = inlineTitleWidth < 120.dp.roundToPx()
        val titleMaxWidth = if (stack) (maxWidth - textStart - more.width).coerceAtLeast(0) else inlineTitleWidth
        val title = measurables[1].measure(loose.copy(maxWidth = titleMaxWidth))
        if (!stack) {
            val height = maxOf(constraints.minHeight, leading.height, title.height, action.height, more.height)
            layout(maxWidth, height) {
                leading.placeRelative(0, (height - leading.height) / 2)
                title.placeRelative(textStart, (height - title.height) / 2)
                val actionX = (maxWidth - more.width - action.width).coerceAtLeast(textStart + title.width)
                action.placeRelative(actionX, (height - action.height) / 2)
                more.placeRelative(maxWidth - more.width, (height - more.height) / 2)
            }
        } else {
            val topHeight = maxOf(leading.height, title.height, more.height)
            val height = maxOf(constraints.minHeight, topHeight + action.height)
            val actionX = (textStart - 10.dp.roundToPx()).coerceAtLeast(0)
            layout(maxWidth, height) {
                leading.placeRelative(0, (topHeight - leading.height) / 2)
                title.placeRelative(textStart, (topHeight - title.height) / 2)
                more.placeRelative(maxWidth - more.width, (topHeight - more.height) / 2)
                action.placeRelative(actionX, topHeight)
            }
        }
    }
}

/** The line under a connected host: why it is not live, and how the tailnet carries it. */
@Composable
private fun HostStatus(state: PocketState, path: TailnetPath?, onRetry: () -> Unit, onProbe: () -> Unit, onDismiss: (Long) -> Unit) {
    val problem = rememberSettledProblem(state.phase, state.problem.takeIf { state.phase != Phase.Live })
    if (problem != null) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(Radius.chip)).clickable(onClick = onRetry)
                .padding(start = KEY_TEXT, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(problemText(problem, state.endpointLabel), color = Colors.danger, fontSize = TextStyles.label, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.action_retry_now), color = Colors.accent, fontSize = TextStyles.label, fontWeight = FontWeight.Medium)
        }
    }
    if (problem == null) state.notice?.let { notice ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(Radius.chip))
                .clickable { onDismiss(notice.id) }.padding(start = KEY_TEXT, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(problemText(notice.problem, state.endpointLabel), color = Colors.danger,
                fontSize = TextStyles.label, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.action_dismiss), color = Colors.accent, fontSize = TextStyles.label)
        }
    }
    if (path != null) {
        val ms = path.latencyMs?.let { " · ${it.toInt()} ms" }.orEmpty()
        val (text, color) = when (path) {
            is TailnetPath.Direct -> stringResource(R.string.tailnet_path_direct) + ms to Colors.ok
            is TailnetPath.PeerRelay -> stringResource(R.string.tailnet_path_peer_relay) + ms to Colors.amber
            is TailnetPath.Derp ->
                stringResource(R.string.tailnet_path_derp, path.regionCode.ifBlank { path.regionId.toString() }) + ms to Colors.amber
            is TailnetPath.Unreachable -> stringResource(R.string.tailnet_path_unreachable, path.reason) to Colors.danger
        }
        Text(
            text,
            color = color,
            fontSize = TextStyles.label,
            modifier = Modifier.padding(start = KEY_TEXT - 8.dp, bottom = 4.dp).clip(RoundedCornerShape(Radius.chip))
                .clickable(onClick = onProbe).padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/**
 * A session under its host: a quiet group label with its tab count, the plus that makes a tab in
 * it, and the fold. A long press opens session actions; a blue dot says something in it is working.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionHeader(
    row: HomeSession,
    opening: Boolean,
    busy: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onNewTab: () -> Unit,
    onMenu: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val canAct = row.fresh && !opening && !busy
    val tabs = row.view?.windows?.size ?: 0
    val detail = when {
        opening -> stringResource(R.string.session_opening)
        !row.settled -> stringResource(R.string.session_cached)
        row.view != null -> pluralStringResource(R.plurals.session_window_count, tabs, tabs)
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(Radius.chip))
            .alpha(if (row.settled) 1f else 0.6f)
            .combinedClickable(
                onClick = onToggle,
                onLongClickLabel = if (canAct) stringResource(R.string.action_more) else null,
                onLongClick = if (canAct) {
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onMenu()
                    }
                } else null,
            )
            .padding(start = KEY_MARK),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                row.session.label,
                color = Colors.muted,
                fontSize = TextStyles.subhead,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (row.activity) {
                Spacer(Modifier.width(8.dp))
                Dot(Colors.accent, 6.dp)
            }
            if (detail != null) {
                Spacer(Modifier.width(8.dp))
                Text(detail, color = if (opening) Colors.accent else Colors.muted, fontSize = TextStyles.label, maxLines = 1)
            }
        }
        RoundButton(
            R.drawable.ic_add_circle,
            stringResource(R.string.menu_new_tab),
            onNewTab,
            tint = Colors.muted,
            size = 48.dp,
            enabled = canAct,
        )
        FoldChevron(expanded || row.view == null)
    }
}

/** The tabs of one session, on one card, hairlines between rows from the title's keyline. */
@Composable
private fun TabCard(
    hostId: String,
    row: HomeSession,
    state: PocketState,
    opening: Opening?,
    /** True for the session whose tab the pane beside the list is showing. */
    open: Boolean,
    onOpen: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.card)).background(Colors.surface)) {
        row.tabs.forEachIndexed { index, window ->
            if (index > 0) {
                Box(Modifier.padding(start = KEY_TEXT).fillMaxWidth().height(1.dp).background(Colors.line))
            }
            val activity = window.blocks.firstNotNullOfOrNull { state.activityOf(it) }
            val focusedBlockId = window.focusedBlock()?.id
            val directory = focusedBlockId?.let { state.directories[it]?.displayPath }
            TabRow(
                title = row.view?.let { tabTitle(it, window, state) } ?: TabTitle(window.label),
                directory = directory,
                window = window,
                state = state,
                activity = activity,
                enabled = row.fresh,
                settled = row.settled,
                opening = opening?.blocks(Opening.Existing(hostId, row.session.id, window.id)) == true,
                open = open && window.id == state.view?.activeWindowId,
                onOpen = { onOpen(window.id) },
            )
        }
    }
}

/**
 * One tab row styled in Material 3 with Rex iOS's information density: stacked pane tile + live
 * badge on the left, primary title + inline muted working directory on one line, and an optional
 * compact attention/multi-pane subtitle only when relevant.
 */
@Composable
private fun TabRow(
    title: TabTitle,
    directory: String?,
    window: WindowInfo,
    state: PocketState,
    activity: ProgramRecord?,
    enabled: Boolean,
    settled: Boolean,
    opening: Boolean,
    /** True for the tab the pane beside the list is showing. */
    open: Boolean,
    onOpen: () -> Unit,
) {
    val selected = stringResource(R.string.state_selected)
    val busy = activity != null
    val waitingWord = activity?.takeIf { it.state == "blocked" }?.let { statusWord(it) }
    // The working directory rides beside the title when it says something the title does not.
    val inlinePath = directory?.takeIf { !title.fromDirectory && !title.text.contains(it) }
    val secondaryText = buildList {
        if (window.blocks.size > 1) add(pluralStringResource(R.plurals.pane_count, window.blocks.size, window.blocks.size))
        activity?.let { statusWord(it) }?.let { add(it) }
    }.joinToString(" · ")

    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp)
            .background(if (open) Colors.keyOn else Color.Transparent)
            .alpha(if (settled) 1f else 0.6f)
            .clickable(enabled = enabled && !opening, role = Role.Button, onClick = onOpen)
            .semantics { if (open) stateDescription = selected }
            .padding(start = KEY_MARK, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            val surface = if (open) Colors.keyOn else Colors.surface
            TabPaneIcons(window, state, size = TILE, outline = surface)
            if (busy) {
                Dot(if (activity.state == "blocked") Colors.amber else Colors.accent, 8.dp,
                    Modifier.align(Alignment.TopEnd).offset(4.dp, (-4).dp), ring = surface)
            }
        }
        Spacer(Modifier.width(KEY_TEXT - KEY_MARK - TILE))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SingleLineLabel(
                    title.text,
                    color = Colors.ink,
                    fontWeight = FontWeight.Medium,
                    keepPathEnd = title.fromDirectory,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (inlinePath != null) {
                    Spacer(Modifier.width(6.dp))
                    SingleLineLabel(
                        inlinePath,
                        color = Colors.muted,
                        fontSize = TextStyles.subhead,
                        keepPathEnd = true,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            if (secondaryText.isNotEmpty()) {
                Text(
                    secondaryText,
                    color = when {
                        waitingWord != null -> Colors.amber
                        busy -> Colors.accent
                        else -> Colors.muted
                    },
                    fontSize = TextStyles.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Glyph(R.drawable.ic_chevron_right, Colors.muted, size = 22.dp)
    }
}

/**
 * The end of the list: the way to add another computer, where the list runs out. It sits under the
 * hosts rather than in the settings, because adding one is a thing to do to this list.
 */
@Composable
private fun AddHostRow(onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(Radius.card)).background(Colors.surface)
            .clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.ic_add, Colors.accent, size = 24.dp)
        Spacer(Modifier.width(16.dp))
        Text(
            stringResource(R.string.action_add_host),
            color = Colors.accent,
            fontSize = TextStyles.subhead,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun EmptyTabs(text: String, canOpen: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(Radius.card)).background(Colors.surface)
            .clickable(enabled = canOpen, role = Role.Button, onClick = onOpen)
            .padding(start = KEY_MARK, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Colors.muted, fontSize = TextStyles.subhead, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun NotFound(text: String, onReset: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = Colors.muted, fontSize = TextStyles.subhead, textAlign = TextAlign.Center)
        TextButton(onClick = onReset) {
            Text(stringResource(R.string.host_filter_reset), color = Colors.accent)
        }
    }
}

/**
 * Bottom floating controls inspired by Rex iOS in Material 3 style: a standalone circular Settings
 * button on the bottom-left, paired with a Search + Filter pill and a standalone circular Active-only
 * Eye button (with a live activity dot) on the bottom-right.
 */
@Composable
private fun FloatingControls(
    activeOnly: Boolean,
    hasAnyActivity: Boolean,
    hostFilterMode: HostFilterMode,
    onHostFilter: () -> Unit,
    onSettings: () -> Unit,
    onEye: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val on = stringResource(R.string.filter_on)
    val off = stringResource(R.string.filter_off)
    val filtered = hostFilterMode != HostFilterMode.All
    val filterLabel = hostFilterLabel(hostFilterMode)
    Box(modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = PAGE, vertical = 16.dp)) {
        RoundButton(
            R.drawable.ic_settings,
            stringResource(R.string.settings),
            onSettings,
            modifier = Modifier.align(Alignment.BottomStart).floating(),
            size = 56.dp,
            iconSize = 24.dp,
        )
        Row(
            Modifier.align(Alignment.BottomEnd),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.floating(RoundedCornerShape(50)).padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundButton(
                    R.drawable.ic_search,
                    stringResource(R.string.action_search),
                    onSearch,
                    size = 48.dp,
                    iconSize = 24.dp,
                )
                RoundButton(
                    R.drawable.ic_filter,
                    stringResource(R.string.host_filter_title),
                    onHostFilter,
                    modifier = Modifier.semantics { stateDescription = filterLabel },
                    tint = if (filtered) Colors.accent else Colors.ink,
                    plate = if (filtered) Colors.keyOn else null,
                    size = 48.dp,
                    iconSize = 24.dp,
                )
            }
            Box {
                RoundButton(
                    if (activeOnly) R.drawable.ic_eye_filled else R.drawable.ic_eye,
                    stringResource(R.string.action_show_active),
                    onEye,
                    modifier = Modifier.floating().semantics { stateDescription = if (activeOnly) on else off },
                    tint = if (activeOnly) Colors.accent else Colors.ink,
                    plate = if (activeOnly) Colors.keyOn else null,
                    size = 56.dp,
                    iconSize = 24.dp,
                )
                if (hasAnyActivity && !activeOnly) {
                    Dot(
                        Colors.accent,
                        8.dp,
                        Modifier.align(Alignment.TopEnd).offset((-8).dp, 8.dp),
                        ring = Colors.raised,
                    )
                }
            }
        }
    }
}

/** The platform's search bar: a 56 dp pill, back on the left, clear on the right. */
@Composable
private fun SearchBar(
    query: String,
    focus: FocusRequester,
    onQuery: (String) -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PAGE, vertical = 8.dp).height(56.dp)
            .clip(RoundedCornerShape(50)).background(Colors.surface).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(R.drawable.ic_back, stringResource(R.string.action_back), onClose, size = 48.dp)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(stringResource(R.string.search_hint), color = Colors.muted, fontSize = TextStyles.body, maxLines = 1)
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = TextStyle(color = Colors.ink, fontSize = TextStyles.body),
                cursorBrush = SolidColor(Colors.accent),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        }
        if (query.isNotEmpty()) {
            RoundButton(R.drawable.ic_close, stringResource(R.string.action_clear), { onQuery("") }, tint = Colors.muted, size = 48.dp)
        }
    }
}

@Composable
private fun EmptyHome(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(Colors.bg).statusBarsPadding().navigationBarsPadding().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(R.drawable.ic_host, Colors.muted, size = 48.dp)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.home_no_hosts), color = Colors.ink, fontSize = TextStyles.display, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.home_no_hosts_body),
            color = Colors.muted,
            fontSize = TextStyles.label,
            fontFamily = FontFamily.Monospace,
            lineHeight = labelLeading,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(32.dp))
        PrimaryButton(stringResource(R.string.action_add_host), onClick = onAdd)
    }
}

/**
 * The LazyColumn key of a session row. A key names an item, so it carries the host too: one
 * server can be saved as two hosts, and both rows list the same session IDs.
 */
internal fun sessionRowKey(hostId: String, sessionId: String): String = "session-$hostId-$sessionId"

/** The LazyColumn key of the tabs under a session row, unique for the same reason. */
internal fun tabsRowKey(hostId: String, sessionId: String): String = "tabs-$hostId-$sessionId"
