package me.leaver.rexpocket.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import me.leaver.rexpocket.alerts.Alerts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filterIsInstance
import me.leaver.rexpocket.BuildConfig
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.HostAddress
import me.leaver.rexpocket.core.HostAddressParser
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.ProgramRecord
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.TailnetPath
import me.leaver.rexpocket.core.TailnetRoute
import me.leaver.rexpocket.core.TailscaleMode
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.core.tailnetRoute
import me.leaver.rexpocket.core.WindowInfo
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.HostStore
import me.leaver.rexpocket.data.SavedHost
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.update.UpdateState
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.net.TailscaleStatus

// The hosts, each with its sessions under it and their tabs under those: one list to search, one
// place to connect from.
//
// Everything sits on two keylines, the way the reference lines up: [KEY_MARK] for the host's mark,
// a session's name and a tab's tile, [KEY_TEXT] for every title. Trailing controls sit in 48 dp
// slots flush with the right edge, so a menu, a fold and a row's chevron share one centre line.

/** Where the credit for the interface goes; the README carries the long version. */
private const val SOURCE_URL = "https://github.com/leizhiyuan/rexpocket"

/** The page margin: the cards and the floating controls stand this far from the screen's edge. */
private val PAGE = 16.dp

/** The first keyline, inside the page margin: marks, session names, tiles. */
private val KEY_MARK = 16.dp

/** The second keyline, inside the page margin: every title. */
private val KEY_TEXT = 64.dp

private val TILE = 36.dp

/** One session of a host, with the tabs the phone knows of; [view] is null until it is loaded. */
private data class HomeSession(
    val session: ListedSession,
    val view: SessionView?,
    val tabs: List<WindowInfo>,
    val activity: Boolean,
)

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
    tailscale: TailscaleSettings,
    tailscaleStatus: TailscaleStatus,
    tailnetError: String?,
    tailnetPaths: Map<String, TailnetPath>,
    opening: Opening?,
    cachedSessions: (String) -> List<ListedSession>,
    onBrowse: () -> Unit,
    onConnect: (SavedHost) -> Unit,
    onOpenSession: (SavedHost, String) -> Unit,
    onOpenTab: (SavedHost, String, String) -> Unit,
    onNewSession: (SavedHost) -> Unit,
    onNewTab: (SavedHost, String) -> Unit,
    onDisconnect: (String) -> Unit,
    onRetry: (String) -> Unit,
    onProbePath: (String) -> Unit,
    onDismissHostNotice: (String, Long) -> Unit,
    onSave: (SavedHost) -> Unit,
    onDelete: (String) -> Unit,
    onTailscale: () -> Unit,
    alerts: Boolean,
    onAlerts: (Boolean) -> Unit,
    designMode: DesignMode,
    onDesignMode: (DesignMode) -> Unit,
    keyBarShift: Boolean,
    keyBarAlt: Boolean,
    onKeyBarShift: (Boolean) -> Unit,
    onKeyBarAlt: (Boolean) -> Unit,
    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    keyBar: Boolean,
    onKeyBar: (Boolean) -> Unit,
    onFontSettings: () -> Unit,
    /** Builds the diagnostics report when the person asks for one, kept to [limit] characters. */
    onDiagnosticsReport: BuildReport,
    /** The newer build the app found, if it found one, and the tap that acts on it. */
    update: UpdateState,
    onUpdate: () -> Unit,
    /** Which builds the updater offers, and the tap on the other one. */
    updateChannel: UpdateChannel,
    onUpdateChannel: (UpdateChannel) -> Unit,
) {
    val context = LocalContext.current
    // Android 13 asks for notifications at run time; alerts come on once the person allows them.
    // The request lives here, not in the settings sheet: the sheet is gone before the answer comes.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onAlerts(true) else toast(context, context.getString(R.string.alerts_blocked))
    }
    val toggleAlerts = {
        when {
            alerts -> onAlerts(false)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            !Alerts.allowed(context) -> toast(context, context.getString(R.string.alerts_blocked))
            else -> onAlerts(true)
        }
    }
    var editing by remember { mutableStateOf<SavedHost?>(null) }
    var creating by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(Diagnostics.capture(context) != null) }
    var reportPreview by remember { mutableStateOf<String?>(null) }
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
        if (searchOpen) {
            focus.requestFocus()
            keyboard?.show()
        }
    }
    // Back closes the search first, as the platform's search does.
    BackHandler(enabled = searchOpen, onBack = closeSearch)

    if (hosts.isEmpty()) {
        EmptyHome(onAdd = { creating = true })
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
        // Visibility is independent from the connections and alerts owned by the model.
        val visibleHosts = hosts.filter { hostFilter.includes(it.id, hostStates[it.id]?.phase) }
        val rows = visibleHosts.mapNotNull { host ->
            val state = hostStates[host.id] ?: PocketState()
            val live = state.phase == Phase.Live
            val allSessions = if (live) state.sessions else cachedSessions(host.id)
            val hostMatch = q.isEmpty() || host.label.lowercase().contains(q) || host.host.contains(q)
            val sessions = allSessions.mapNotNull { session ->
                val view = if (live) state.views[session.id] else null
                val tabs = view?.windows.orEmpty()
                val sessionActivity = tabs.any { window -> window.blocks.any { state.activityOf(it) != null } }
                if (activeOnly && !sessionActivity) return@mapNotNull null
                val labelMatch = hostMatch || session.label.lowercase().contains(q)
                // The eye keeps the tabs that are doing something; search then narrows by name.
                val activeTabs = if (activeOnly) tabs.filter { window -> window.blocks.any { state.activityOf(it) != null } } else tabs
                val shownTabs = if (labelMatch || view == null) activeTabs else activeTabs.filter { tabTitle(view, it, state).text.lowercase().contains(q) }
                if (!labelMatch && shownTabs.isEmpty()) return@mapNotNull null
                HomeSession(session, view, shownTabs, sessionActivity)
            }
            if (sessions.isEmpty() && (activeOnly || !hostMatch)) return@mapNotNull null
            host to sessions
        }
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Column(Modifier.fillMaxSize().background(Colors.bg).statusBarsPadding().imePadding()) {
            HostFilterBar(
                mode = hostFilter.mode,
                visibleCount = rows.size,
                totalCount = hosts.size,
                onClick = { onBrowse(); hostFilterOpen = true },
            )
            if (searchOpen) {
                SearchBar(query = query, focus = focus, onQuery = { query = it }, onClose = closeSearch)
            }
            Box(Modifier.weight(1f)) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        start = PAGE,
                        end = PAGE,
                        top = if (searchOpen) 0.dp else 8.dp,
                        // Clear of the floating controls, so the last tab can be scrolled above them.
                        bottom = if (searchOpen) 16.dp else navBottom + 104.dp,
                    ),
                ) {
                    rows.forEachIndexed { index, (host, sessions) ->
                        val state = hostStates[host.id] ?: PocketState()
                        val connected = host.id in hostStates
                        val live = state.phase == Phase.Live
                        val hostExpanded = host.id !in collapsedHosts || searchOpen
                        item(key = "host-${host.id}") {
                            if (index > 0) Spacer(Modifier.height(12.dp))
                            HostHeader(
                                host = host,
                                live = connected,
                                status = if (connected) phaseText(state) else null,
                                phase = if (connected) state.phase else null,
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
                                item(key = sessionRowKey(host.id, row.session.id)) {
                                    SessionHeader(
                                        row = row,
                                        live = live,
                                        opening = openingThis,
                                        expanded = sessionExpanded,
                                        onToggle = {
                                            if (row.view == null) {
                                                onOpenSession(host, row.session.id)
                                            } else {
                                                onBrowse()
                                                collapsedSessions = if (sessionExpanded) collapsedSessions + sessionKey else collapsedSessions - sessionKey
                                            }
                                        },
                                        onNewTab = { onNewTab(host, row.session.id) },
                                    )
                                }
                                if (sessionExpanded) {
                                    item(key = tabsRowKey(host.id, row.session.id)) {
                                        if (row.tabs.isEmpty()) {
                                            EmptyTabs(
                                                text = when {
                                                    openingThis -> stringResource(R.string.session_opening)
                                                    !live -> stringResource(R.string.session_cached)
                                                    row.view == null -> stringResource(R.string.session_open_to_load)
                                                    else -> stringResource(R.string.no_tabs)
                                                },
                                                canOpen = row.view == null && !openingThis,
                                                onOpen = { onOpenSession(host, row.session.id) },
                                            )
                                        } else {
                                            TabCard(
                                                hostId = host.id,
                                                row = row,
                                                state = state,
                                                opening = sessionOpening,
                                                open = detail && live && selectedHostId == host.id && state.activeSessionId == row.session.id,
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
                            AddHostRow(onClick = { onBrowse(); creating = true })
                        }
                    }
                }
                if (!searchOpen) {
                    FloatingControls(
                        activeOnly = activeOnly,
                        onSettings = { onBrowse(); settings = true },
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

    if (creating || editing != null) {
        HostDialog(
            initial = editing,
            tailscale = tailscale,
            onDismiss = { creating = false; editing = null },
            onDelete = editing?.let { host -> { onDelete(host.id); creating = false; editing = null } },
            onSave = {
                onSave(it)
                creating = false
                editing = null
            },
            onJoinTailnet = {
                creating = false
                editing = null
                onTailscale()
            },
        )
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
                    editing = host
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

    if (settings) {
        SettingsSheet(
            tailscale = tailscale,
            tailscaleStatus = tailscaleStatus,
            tailnetError = tailnetError,
            onDismiss = { settings = false },
            onTailscale = {
                settings = false
                onTailscale()
            },
            alerts = alerts,
            onAlerts = toggleAlerts,
            designMode = designMode,
            onDesignMode = onDesignMode,
            keyBarShift = keyBarShift,
            keyBarAlt = keyBarAlt,
            onKeyBarShift = onKeyBarShift,
            onKeyBarAlt = onKeyBarAlt,
            keyBar = keyBar,
            onKeyBar = onKeyBar,
            onFontSettings = onFontSettings,
            recording = recording,
            onDiagnostics = {
                settings = false
                diagnostics = true
            },
            update = update,
            onUpdate = { onUpdate() },
            channel = updateChannel,
            onChannel = onUpdateChannel,
        )
    }

    if (diagnostics) {
        DiagnosticsSheet(
            onDismiss = { diagnostics = false },
            buildReport = onDiagnosticsReport,
            onReview = { reportPreview = it },
            onRecordingChanged = { recording = it },
        )
    }
    reportPreview?.let { text ->
        ReportPreviewSheet(text = text, onDismiss = { reportPreview = null }, buildReport = onDiagnosticsReport)
    }
}

@Composable
private fun hostFilterLabel(mode: HostFilterMode): String = stringResource(when (mode) {
    HostFilterMode.All -> R.string.host_filter_all
    HostFilterMode.Online -> R.string.host_filter_online
    HostFilterMode.Selected -> R.string.host_filter_selected
})

/** Kept outside the scrolling results, so an empty filter can always be changed. */
@Composable
private fun HostFilterBar(mode: HostFilterMode, visibleCount: Int, totalCount: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PAGE, vertical = 4.dp)
            .heightIn(min = 48.dp).clip(RoundedCornerShape(Radius.chip))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = KEY_MARK),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.ic_host, Colors.muted, size = 20.dp)
        Spacer(Modifier.width(12.dp))
        Text(
            hostFilterLabel(mode),
            color = Colors.ink,
            fontSize = TextStyles.subhead,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.host_filter_count, visibleCount, totalCount),
            color = Colors.muted,
            fontSize = TextStyles.label,
        )
        Spacer(Modifier.width(8.dp))
        Glyph(R.drawable.ic_expand, Colors.muted, size = 20.dp)
    }
}

@Composable
private fun HostFilterSheet(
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

/** The fold's chevron: down while open, turned to point right while folded. */
@Composable
private fun FoldChevron(expanded: Boolean) {
    val turn by animateFloatAsState(if (expanded) 0f else -90f, label = "fold")
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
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
    onMenu: () -> Unit,
) {
    val folded = stringResource(R.string.state_folded)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(Radius.card))
            .clickable(onClick = onToggle)
            .semantics { if (live && !expanded) stateDescription = folded }
            .padding(start = KEY_MARK),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.ic_host, if (live) Colors.ink else Colors.muted, size = 24.dp)
        Spacer(Modifier.width(KEY_TEXT - KEY_MARK - 24.dp))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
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
        RoundButton(R.drawable.ic_more, stringResource(R.string.action_more), onMenu, tint = Colors.muted, size = 48.dp)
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
 * A session under its host, as the reference writes it: a quiet group label with its tab count, the
 * plus that makes a tab in it, and the fold. A blue dot says something in it is working.
 */
@Composable
private fun SessionHeader(
    row: HomeSession,
    live: Boolean,
    opening: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onNewTab: () -> Unit,
) {
    val tabs = row.view?.windows?.size ?: 0
    val detail = when {
        opening -> stringResource(R.string.session_opening)
        row.view != null -> pluralStringResource(R.plurals.session_window_count, tabs, tabs)
        !live -> stringResource(R.string.session_cached)
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(Radius.chip)).clickable(onClick = onToggle)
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
            enabled = !opening,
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
            TabRow(
                title = row.view?.let { tabTitle(it, window, state) } ?: TabTitle(window.label),
                window = window,
                state = state,
                detail = detailFor(window, activity),
                busy = activity != null,
                opening = opening?.blocks(Opening.Existing(hostId, row.session.id, window.id)) == true,
                open = open && window.id == state.view?.activeWindowId,
                onOpen = { onOpen(window.id) },
            )
        }
    }
}

@Composable
private fun detailFor(window: WindowInfo, activity: ProgramRecord?): String {
    val panes = pluralStringResource(R.plurals.pane_count, window.blocks.size, window.blocks.size)
    val word = activity?.let { statusWord(it) }
    return if (word != null) "$panes · $word" else panes
}

/**
 * One tab with its panes' icons, a title, and a chevron. The stack gets a blue badge while a pane works.
 */
@Composable
private fun TabRow(
    title: TabTitle,
    window: WindowInfo,
    state: PocketState,
    detail: String,
    busy: Boolean,
    opening: Boolean,
    /** True for the tab the pane beside the list is showing. */
    open: Boolean,
    onOpen: () -> Unit,
) {
    val selected = stringResource(R.string.state_selected)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .background(if (open) Colors.keyOn else Color.Transparent)
            .clickable(enabled = !opening, role = Role.Button, onClick = onOpen)
            .semantics { if (open) stateDescription = selected }
            .padding(start = KEY_MARK, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            val surface = if (open) Colors.keyOn else Colors.surface
            TabPaneIcons(window, state, size = TILE, outline = surface)
            if (busy) Dot(Colors.accent, 8.dp, Modifier.align(Alignment.TopEnd).offset(4.dp, (-4).dp), ring = surface)
        }
        Spacer(Modifier.width(KEY_TEXT - KEY_MARK - TILE))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            SingleLineLabel(
                title.text,
                color = Colors.ink,
                fontWeight = FontWeight.Medium,
                keepPathEnd = title.fromDirectory,
            )
            Text(detail, color = if (busy) Colors.accent else Colors.muted, fontSize = TextStyles.label, maxLines = 1)
        }
        Glyph(R.drawable.ic_chevron_right, Colors.muted, size = 24.dp)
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
            .clickable(enabled = canOpen, onClick = onOpen).padding(start = KEY_MARK, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Colors.muted, fontSize = TextStyles.subhead, modifier = Modifier.weight(1f))
        if (canOpen) {
            Text(stringResource(R.string.session_tap_open), color = Colors.accent, fontSize = TextStyles.subhead, fontWeight = FontWeight.Medium)
        }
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
 * The controls of the reference, floating over the list: a pill with settings and the activity
 * filter at the bottom left, search on its own at the bottom right. Both are 56 dp, the height of
 * the platform's floating action button, and stand on the page margin.
 */
@Composable
private fun FloatingControls(
    activeOnly: Boolean,
    onSettings: () -> Unit,
    onEye: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val on = stringResource(R.string.filter_on)
    val off = stringResource(R.string.filter_off)
    Box(modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = PAGE, vertical = 16.dp)) {
        Row(
            Modifier.align(Alignment.BottomStart).floating(RoundedCornerShape(50)).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundButton(R.drawable.ic_settings, stringResource(R.string.settings), onSettings, size = 48.dp, iconSize = 24.dp)
            Box {
                RoundButton(
                    if (activeOnly) R.drawable.ic_eye_filled else R.drawable.ic_eye,
                    stringResource(R.string.action_show_active),
                    onEye,
                    modifier = Modifier.semantics { stateDescription = if (activeOnly) on else off },
                    tint = if (activeOnly) Colors.accent else Colors.ink,
                    plate = if (activeOnly) Colors.keyOn else null,
                    size = 48.dp,
                    iconSize = 24.dp,
                )
            }
        }
        RoundButton(
            R.drawable.ic_search,
            stringResource(R.string.action_search),
            onSearch,
            modifier = Modifier.align(Alignment.BottomEnd).floating(),
            size = 56.dp,
            iconSize = 24.dp,
        )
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
private fun SettingsSheet(
    tailscale: TailscaleSettings,
    tailscaleStatus: TailscaleStatus,
    tailnetError: String?,
    onDismiss: () -> Unit,
    onTailscale: () -> Unit,
    alerts: Boolean,
    onAlerts: () -> Unit,
    designMode: DesignMode,
    onDesignMode: (DesignMode) -> Unit,
    keyBarShift: Boolean,
    keyBarAlt: Boolean,
    onKeyBarShift: (Boolean) -> Unit,
    onKeyBarAlt: (Boolean) -> Unit,
    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    keyBar: Boolean,
    onKeyBar: (Boolean) -> Unit,
    onFontSettings: () -> Unit,
    recording: Boolean,
    onDiagnostics: () -> Unit,
    update: UpdateState,
    onUpdate: () -> Unit,
    channel: UpdateChannel,
    onChannel: (UpdateChannel) -> Unit,
) {
    val context = LocalContext.current
    val builtIn = tailscale.mode == TailscaleMode.BuiltIn
    val joined = builtIn && tailscale.enabled && tailscaleStatus.backendState == "Running"
    // Said on the tap, because the row's own detail is the only other sign the channel moved.
    val switchedToStable = stringResource(R.string.update_channel_switched_stable)
    val switchedToPreview = stringResource(R.string.update_channel_switched_preview)
    ActionSheet(onDismiss = onDismiss, title = stringResource(R.string.settings)) {
        Group(stringResource(R.string.settings_group_connection)) {
            SheetItem(
                label = stringResource(R.string.tailscale_title),
                icon = R.drawable.ic_tailnet,
                detail = when {
                    !builtIn -> stringResource(R.string.tailscale_mode_external)
                    tailnetError != null -> stringResource(R.string.tailscale_state_failed)
                    joined -> stringResource(R.string.tailscale_state_running)
                    tailscale.enabled -> tailnetState(tailscaleStatus)
                    else -> stringResource(R.string.tailscale_not_joined)
                },
                onClick = onTailscale,
            )
            // Alerts are the connection kept up in the background, so they sit with the way in.
            SheetItem(
                label = stringResource(R.string.alerts_title),
                icon = R.drawable.ic_notifications,
                detail = stringResource(if (alerts) R.string.alerts_on else R.string.alerts_off),
                keepOpen = true,
                onClick = onAlerts,
            )
        }
        Group(stringResource(R.string.settings_group_general)) {
            DesignSetting(designMode, onDesignMode)
        }
        Group(stringResource(R.string.settings_group_terminal)) {
            SheetItem(
                label = stringResource(R.string.keybar_title),
                icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBar) R.string.keybar_always else R.string.keybar_auto),
                keepOpen = true,
                onClick = { onKeyBar(!keyBar) },
            )
            SheetItem(
                label = stringResource(R.string.keybar_shift), icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBarShift) R.string.keybar_visible else R.string.keybar_hidden),
                keepOpen = true, onClick = { onKeyBarShift(!keyBarShift) },
            )
            SheetItem(
                label = stringResource(R.string.keybar_alt), icon = R.drawable.ic_keyboard,
                detail = stringResource(if (keyBarAlt) R.string.keybar_visible else R.string.keybar_hidden),
                keepOpen = true, onClick = { onKeyBarAlt(!keyBarAlt) },
            )
            SheetItem(stringResource(R.string.terminal_font_title), icon = R.drawable.ic_settings, onClick = onFontSettings)
        }
        if (BuildConfig.SELF_UPDATE) Group(stringResource(R.string.settings_group_version)) {
            // The channel first: it is what the row under it looks on.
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
        // About the app itself: what it recorded, where its code is, and what it is built from.
        Group(stringResource(R.string.settings_group_about)) {
            SheetItem(
                label = stringResource(R.string.diagnostics),
                detail = stringResource(if (recording) R.string.diagnostics_state_on else R.string.diagnostics_state_off),
                icon = R.drawable.ic_build,
                onClick = onDiagnostics,
            )
            SheetItem(stringResource(R.string.settings_source), icon = R.drawable.ic_open_in_new) { openLink(context, SOURCE_URL) }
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

@Composable
private fun SheetScope.DesignSetting(mode: DesignMode, onSelect: (DesignMode) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SheetItem(
            label = stringResource(R.string.settings_design),
            icon = R.drawable.ic_settings,
            detail = stringResource(mode.label),
            keepOpen = true,
            onClick = { expanded = true },
        )
        Box(Modifier.align(Alignment.BottomEnd)) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (option in DesignMode.entries) {
                    DropdownMenuItem(
                        text = { Text(stringResource(option.label), fontSize = TextStyles.body) },
                        trailingIcon = { if (option == mode) Glyph(R.drawable.ic_check, Colors.accent, size = 20.dp) },
                        modifier = Modifier.semantics { selected = option == mode },
                        onClick = {
                            onSelect(option)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

private val DesignMode.label: Int
    get() = when (this) {
        DesignMode.System -> R.string.design_system
        DesignMode.Light -> R.string.design_light
        DesignMode.Dark -> R.string.design_dark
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
    onJoin: (String) -> Unit,
    onUseExternal: () -> Unit,
    onLeave: () -> Unit,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(initial.mode) }
    var hostname by remember { mutableStateOf(initial.hostname) }
    val state = tailnetState(status)
    val builtInJoined = initial.mode == TailscaleMode.BuiltIn && initial.enabled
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
                    Field(stringResource(R.string.tailscale_hostname), hostname) { hostname = it }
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
                    Text(stringResource(R.string.tailscale_hint), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                } else {
                    Text(stringResource(R.string.tailscale_external_hint), color = Colors.muted, fontSize = TextStyles.label, lineHeight = labelLeading)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (mode == TailscaleMode.BuiltIn) onJoin(hostname) else onUseExternal() }) {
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

/**
 * Adding a host is a name and an address. The port, the scheme and whether the address has to go
 * through the built-in Tailscale node all follow from the address, and the line under the field
 * says what the app made of it - or, while there is nothing to make of it yet, what can be typed
 * there. `ssh://user@host` adds the account: Rex is then reached through that machine's SSH daemon,
 * with a password or a private key.
 */
@Composable
internal fun HostDialog(
    initial: SavedHost?,
    tailscale: TailscaleSettings,
    onDismiss: () -> Unit,
    onDelete: (() -> Unit)?,
    onSave: (SavedHost) -> Unit,
    onJoinTailnet: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var label by remember { mutableStateOf(initial?.label ?: "") }
    var confirmDelete by remember { mutableStateOf(false) }
    var address by remember {
        mutableStateOf(
            initial?.let { host ->
                if (host.viaSsh) {
                    "ssh://${host.host}:${host.port}"
                } else {
                    val scheme = if (host.plaintext) "ws" else "wss"
                    "$scheme://${host.host}:${host.port}"
                }
            } ?: "",
        )
    }
    var sshUser by remember { mutableStateOf(initial?.sshUser.orEmpty()) }
    var password by remember { mutableStateOf(initial?.sshPassword.orEmpty()) }
    var privateKey by remember { mutableStateOf(initial?.sshPrivateKey.orEmpty()) }
    var passphrase by remember { mutableStateOf(initial?.sshPassphrase.orEmpty()) }
    var useKey by remember { mutableStateOf(!initial?.sshPrivateKey.isNullOrEmpty()) }
    val parsed = remember(address) { HostAddressParser.parse(address) }
    val ssh = parsed?.viaSsh == true
    // The account can be in the address or in its own field; the address wins when it names one.
    LaunchedEffect(parsed?.sshUser) {
        val fromAddress = parsed?.sshUser
        if (!fromAddress.isNullOrBlank() && fromAddress != sshUser) sshUser = fromAddress
    }
    val user = parsed?.sshUser?.takeIf { it.isNotBlank() } ?: sshUser.trim()
    val sameSshHost = initial != null && initial.viaSsh && parsed != null &&
        initial.host == parsed.host && initial.port == parsed.port && initial.sshUser == user
    val pinned = if (sameSshHost) initial.sshHostKey else ""
    val credentialReady = if (useKey) privateKey.isNotBlank() else password.isNotBlank()
    val identityReady = !ssh || (user.isNotBlank() && credentialReady)
    val canSave = parsed != null && identityReady

    fun savedHost(viaTailscale: Boolean): SavedHost? {
        val address = parsed ?: return null
        return asSavedHost(
            initial = initial,
            label = label,
            parsed = address,
            viaTailscale = viaTailscale,
            sshUser = user,
            sshPassword = if (!useKey) password else "",
            sshPrivateKey = if (useKey) privateKey else "",
            sshPassphrase = if (useKey) passphrase else "",
            sshHostKey = pinned,
        )
    }

    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val key = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                }.getOrNull()
            }
            if (key.isNullOrBlank()) {
                toast(context, context.getString(R.string.ssh_key_unreadable))
            } else {
                privateKey = key
                useKey = true
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Colors.surface,
        title = {
            Text(
                if (initial == null) stringResource(R.string.action_add_host) else stringResource(R.string.action_edit_host),
                color = Colors.ink,
            )
        },
        text = {
            Column(
                Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Field(
                    stringResource(R.string.field_name),
                    label,
                    placeholder = stringResource(R.string.field_name_optional),
                ) { label = it }
                Field(
                    stringResource(R.string.field_address),
                    address,
                    placeholder = stringResource(R.string.field_address_placeholder),
                ) { address = it }
                if (parsed != null) {
                    Text(
                        listOfNotNull(
                            if (ssh && user.isNotBlank()) "$user@${parsed.host}:${parsed.port}" else "${parsed.host}:${parsed.port}",
                            stringResource(if (ssh) R.string.host_transport_ssh else if (parsed.plaintext) R.string.host_transport_plain else R.string.host_transport_tls),
                            when {
                                !parsed.viaTailscale -> null
                                tailscale.mode == TailscaleMode.External -> stringResource(R.string.tailscale_host_external)
                                else -> stringResource(R.string.tailscale_title)
                            },
                        ).joinToString(" · "),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                    )
                } else {
                    // Nothing was typed yet, or what was typed is not an address: say what can be.
                    if (address.isNotBlank()) {
                        Text(stringResource(R.string.host_address_invalid), color = Colors.danger, fontSize = TextStyles.label)
                    }
                    Text(
                        stringResource(R.string.host_address_hint),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                        lineHeight = labelLeading,
                    )
                }
                if (ssh) {
                    Text(stringResource(R.string.ssh_address_hint), color = Colors.muted, fontSize = TextStyles.label)
                    Field(stringResource(R.string.ssh_user), sshUser) { sshUser = it }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { useKey = false }) {
                            Text(
                                stringResource(R.string.ssh_auth_password),
                                color = if (!useKey) Colors.accent else Colors.muted,
                                fontWeight = if (!useKey) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                        TextButton(onClick = { useKey = true }) {
                            Text(
                                stringResource(R.string.ssh_auth_key),
                                color = if (useKey) Colors.accent else Colors.muted,
                                fontWeight = if (useKey) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                    if (useKey) {
                        Field(stringResource(R.string.ssh_private_key), privateKey, password = true, singleLine = false, minLines = 3) { privateKey = it }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { pickKey.launch(arrayOf("*/*")) }) {
                                Text(stringResource(R.string.ssh_key_file), color = Colors.accent)
                            }
                            if (privateKey.isNotBlank()) {
                                Text(stringResource(R.string.ssh_key_loaded), color = Colors.ok, fontSize = TextStyles.label)
                            }
                        }
                        Field(stringResource(R.string.ssh_passphrase), passphrase, password = true) { passphrase = it }
                    } else {
                        Field(stringResource(R.string.ssh_password), password, password = true) { password = it }
                    }
                    if (!identityReady) {
                        Text(
                            stringResource(if (user.isBlank()) R.string.ssh_user_required else R.string.ssh_identity_required),
                            color = Colors.amber,
                            fontSize = TextStyles.label,
                        )
                    }
                    if (pinned.isNotBlank()) {
                        Text(stringResource(R.string.ssh_host_key_trusted, pinned), color = Colors.muted, fontSize = TextStyles.label)
                    }
                }
                if (parsed != null && tailnetRoute(parsed.viaTailscale, tailscale.mode, tailscale.enabled) == TailnetRoute.NeedsBuiltInJoin) {
                    Text(
                        stringResource(R.string.tailscale_need_join_host),
                        color = Colors.amber,
                        fontSize = TextStyles.label,
                        modifier = Modifier.clickable {
                            savedHost(viaTailscale = true)?.let(onSave)
                            onJoinTailnet()
                        },
                    )
                }
                if (parsed?.plaintext == true && !ssh) {
                    Text(stringResource(R.string.field_plaintext_warning), color = Colors.amber, fontSize = TextStyles.label)
                }
            }
        },
        confirmButton = {
            // Nothing to save until the address says where to connect and how to get in.
            TextButton(
                enabled = canSave,
                onClick = {
                    val address = parsed ?: return@TextButton
                    savedHost(viaTailscale = address.viaTailscale)?.let(onSave)
                },
            ) { Text(stringResource(R.string.action_save), color = if (canSave) Colors.accent else Colors.muted) }
        },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.action_delete), color = Colors.danger) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
            }
        },
    )
    if (confirmDelete && onDelete != null && initial != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = Colors.surface,
            title = { Text(stringResource(R.string.confirm_delete_host, initial.label), color = Colors.ink) },
            text = { Text(stringResource(R.string.confirm_delete_host_body), color = Colors.muted) },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; onDelete() }) {
                    Text(stringResource(R.string.action_delete), color = Colors.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
            },
        )
    }
}

/**
 * The LazyColumn key of a session row. A key names an item, so it carries the host too: one
 * server can be saved as two hosts, and both rows list the same session IDs.
 */
internal fun sessionRowKey(hostId: String, sessionId: String): String = "session-$hostId-$sessionId"

/** The LazyColumn key of the tabs under a session row, unique for the same reason. */
internal fun tabsRowKey(hostId: String, sessionId: String): String = "tabs-$hostId-$sessionId"

internal fun asSavedHost(
    initial: SavedHost?,
    label: String,
    parsed: HostAddress,
    viaTailscale: Boolean,
    sshUser: String = "",
    sshPassword: String = "",
    sshPrivateKey: String = "",
    sshPassphrase: String = "",
    sshHostKey: String = "",
) = SavedHost(
    id = initial?.id ?: HostStore.newId(),
    label = label.trim().ifBlank { parsed.host },
    host = parsed.host,
    port = parsed.port,
    plaintext = parsed.plaintext,
    viaTailscale = viaTailscale,
    sshUser = if (parsed.viaSsh) sshUser.trim() else "",
    sshPassword = if (parsed.viaSsh) sshPassword else "",
    sshPrivateKey = if (parsed.viaSsh) sshPrivateKey else "",
    sshPassphrase = if (parsed.viaSsh) sshPassphrase else "",
    sshHostKey = if (parsed.viaSsh) sshHostKey else "",
)
