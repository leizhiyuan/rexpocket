package me.leaver.rexpocket.ui

import android.app.Application
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import me.leaver.rexpocket.BuildConfig
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import me.leaver.rexpocket.core.Endpoint
import me.leaver.rexpocket.core.FileUpload
import me.leaver.rexpocket.core.UploadPhase
import me.leaver.rexpocket.R
import me.leaver.rexpocket.alerts.Alert
import me.leaver.rexpocket.alerts.AlertTarget
import me.leaver.rexpocket.alerts.Alerts
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketSession
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.Problem
import me.leaver.rexpocket.core.SshCredentials
import me.leaver.rexpocket.core.SshSettings
import me.leaver.rexpocket.core.SshTunnel
import me.leaver.rexpocket.core.TailnetPath
import me.leaver.rexpocket.core.TailnetRoute
import me.leaver.rexpocket.core.TailscaleMode
import me.leaver.rexpocket.core.Trouble
import me.leaver.rexpocket.core.tailnetRoute
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import me.leaver.rexpocket.core.TerminalFeed
import me.leaver.rexpocket.core.UpdateChannel
import me.leaver.rexpocket.core.toProblem
import me.leaver.rexpocket.core.RexClient
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.HostStore
import me.leaver.rexpocket.data.FontFiles
import me.leaver.rexpocket.data.FontCatalog
import me.leaver.rexpocket.data.FontImportException
import me.leaver.rexpocket.data.IMPORTED_FONT_PREFIX
import me.leaver.rexpocket.data.ImportedFonts
import me.leaver.rexpocket.data.TerminalFontAction
import me.leaver.rexpocket.data.TerminalFontError
import me.leaver.rexpocket.data.SYSTEM_FONT
import me.leaver.rexpocket.data.TerminalFontState
import me.leaver.rexpocket.data.downloadedTypeface
import me.leaver.rexpocket.data.SavedHost
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.core.ReportedFact
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.net.NetworkWatcher
import me.leaver.rexpocket.net.TailscaleBox
import me.leaver.rexpocket.net.TailscaleConfig
import me.leaver.rexpocket.net.TailscaleStatus
import me.leaver.rexpocket.update.InstallResult
import me.leaver.rexpocket.update.UpdateState
import me.leaver.rexpocket.update.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

// One control connection per monitored host; terminal selection is independent of monitoring.

/** What the session list is waiting on: one of its rows, or a session still being created. */
sealed interface Opening {
    val hostId: String
    val sessionId: String? get() = null

    /** A create may already be at Rex; cancelling its caller cannot undo it. */
    val isCreate: Boolean get() = this !is Existing

    data class Existing(
        override val hostId: String,
        override val sessionId: String,
        val windowId: String? = null,
        val blockId: String? = null,
    ) : Opening
    data class NewTab(override val hostId: String, override val sessionId: String) : Opening
    data class New(override val hostId: String) : Opening

    // Host IDs are part of the target: identical session/tab IDs on two hosts are distinct opens.
    fun blocks(next: Opening): Boolean = isCreate || this == next
}

/** One pane of the session the user opened, offered before the terminal appears. */
sealed interface Route {
    data object Home : Route
    data object Term : Route
}

/** Captured from the rendered terminal, not reconstructed from a late callback. */
data class TerminalTarget(val hostId: String, val sessionId: String, val blockId: String)

data class TerminalUi(
    val route: Route = Route.Home,
    val hostId: String? = null,
    val epoch: Long = 0,
    val pocket: PocketState = PocketState(),
)

class RexViewModel(app: Application) : AndroidViewModel(app) {
    private val store = HostStore(app)
    private val tailscaleBox = TailscaleBox(app)
    private val updater = Updater(app)

    /** The newer build the app found, from the check through to the downloaded APK. */
    val update: StateFlow<UpdateState> = updater.state

    /** Which builds the updater offers: finished ones only, or the newest published as well. */
    val updateChannel: StateFlow<UpdateChannel> = updater.channel
    private var updateJob: Job? = null
    val hosts = MutableStateFlow(store.list())
    val tailscale = MutableStateFlow(store.tailscale())
    val tailscaleStatus: StateFlow<TailscaleStatus> = tailscaleBox.status

    private val connections = HostConnectionManager(viewModelScope, teardown)
    val hostStates: StateFlow<Map<String, PocketState>> = connections.states
    val tailnetPaths: StateFlow<Map<String, TailnetPath>> = connections.paths
    private val _selectedHostId = MutableStateFlow<String?>(null)
    private val selectedConnection: HostConnection? get() = connections[_selectedHostId.value]
    val host: SavedHost? get() = selectedConnection?.target
    private val session: PocketSession? get() = selectedConnection?.session

    // Invalidated before changing the visible terminal, including callbacks from disposed views.
    private val _terminalEpoch = MutableStateFlow(0L)
    private val terminalCoordinator = TerminalCoordinator(
        viewModelScope, CoroutineScope(teardown.coroutineContext + Dispatchers.Main.immediate),
    )
    private val foregroundState = MutableStateFlow(true)
    private var openingJob: Job? = null
    private var displayedPane: Pair<String, String>? = null
    private var restored = false
    private var watchLabel: String? = null

    private fun usesBuiltInTailscale(target: SavedHost?): Boolean =
        target != null && tailnetRoute(target.viaTailscale, tailscale.value.mode, tailscale.value.enabled) == TailnetRoute.BuiltIn

    fun probeTailnetPath(hostId: String) {
        val c = connections[hostId] ?: return
        if (!usesBuiltInTailscale(c.target)) return
        c.pathJob?.cancel()
        c.pathJob = viewModelScope.launch {
            val path = try {
                withContext(Dispatchers.IO) { tailscaleBox.probePath(c.target.host) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                TailnetPath.Unreachable(e.message ?: "Path probe failed")
            }
            if (!connections.publishPath(c, path)) return@launch
            Diagnostics.event(CONN_TAG, "tailnet path to ${c.target.host}: $path")
        }
    }

    private fun publish(c: HostConnection, state: PocketState) {
        val id = c.target.id
        if (!connections.publish(c, state)) return
        if (_selectedHostId.value == id) {
            val pane = shownPane(state)
            // Treat a new concrete pane on the same host as a new interaction generation.
            // A temporarily missing view during reconnect is not a navigation event.
            if (route.value == Route.Term && pane != null && displayedPane != pane) {
                _terminalEpoch.value += 1
                displayedPane = pane
                queueTerminalCleanup()
                clearUpload()
            }
            _pocket.value = state
            syncTerminalUi()
        }
    }

    private fun updateWatchNotification() {
        if (!foreground || !Alerts.enabled.value) return
        val label = connections.values.joinToString(", ") { it.target.label }
        if (label == watchLabel) return
        try {
            if (label.isEmpty()) Alerts.unwatch(getApplication())
            else Alerts.watch(getApplication(), label)
            watchLabel = label
        } catch (e: Exception) {
            watchLabel = null
            Diagnostics.event(CONN_TAG, "watch service start failed: ${e.message}")
        }
    }

    private val route = MutableStateFlow<Route>(Route.Home)
    private val _pocket = MutableStateFlow(PocketState())
    private val pocket: StateFlow<PocketState> = _pocket
    private val _terminalUi = MutableStateFlow(TerminalUi())
    val terminalUi: StateFlow<TerminalUi> = _terminalUi

    private fun syncTerminalUi() {
        _terminalUi.value = TerminalUi(route.value, _selectedHostId.value, _terminalEpoch.value, _pocket.value)
    }
    val fontScale = MutableStateFlow(store.fontScale())
    private val fontRoot = File(app.filesDir, "terminal-fonts")
    private val fontFiles = FontCatalog.fonts.associate { it.id to FontFiles(fontRoot, it) }
    private val importedFonts = ImportedFonts(File(fontRoot, "imported"))
    private val fontFaces = mutableMapOf<String, Typeface>()
    val terminalTypeface = MutableStateFlow(Typeface.MONOSPACE)
    internal val terminalFont = MutableStateFlow(TerminalFontState())

    internal fun clearTerminalFontError() {
        terminalFont.update { it.copy(error = null) }
    }

    internal fun selectTerminalFont(id: String) {
        val state = terminalFont.value
        if (state.busy) return
        if (id == SYSTEM_FONT) {
            applyTerminalFont(SYSTEM_FONT, Typeface.MONOSPACE)
            terminalFont.update { it.copy(selected = SYSTEM_FONT, error = null) }
            return
        }
        val font = FontCatalog.find(id)
        val imported = state.imported.firstOrNull { it.id == id }
        if (font == null && imported == null) return
        val failure = if (font != null) TerminalFontError.DownloadFailed else TerminalFontError.Unreadable
        val downloading = font?.id?.takeIf { it !in state.available }
        changeTerminalFont(failure, downloading = downloading) {
            val face = fontFaces[id] ?: withContext(Dispatchers.IO) {
                if (font == null) {
                    importedFonts.load(checkNotNull(imported))
                } else {
                    val files = fontFiles.getValue(id).install(progress = { progress ->
                        // A previously available family may be downloaded again if its files are damaged.
                        terminalFont.update { it.copy(downloading = font.id, progress = progress) }
                    })
                    downloadedTypeface(files, font)
                }
            }
            applyTerminalFont(id, face)
            terminalFont.update { it.copy(selected = id, available = it.available + listOfNotNull(font?.id)) }
        }
    }

    internal fun importTerminalFont(uri: Uri) {
        changeTerminalFont(TerminalFontError.Unreadable, action = TerminalFontAction.Import) {
            val (font, face) = withContext(Dispatchers.IO) {
                importedFonts.install(getApplication<Application>().contentResolver, uri)
            }
            applyTerminalFont(font.id, face)
            terminalFont.update { state ->
                val entries = state.imported.filterNot { it.id == font.id } + font
                state.copy(selected = font.id, imported = entries.sortedBy { it.name.lowercase() })
            }
        }
    }

    internal fun removeTerminalFont(id: String) {
        val state = terminalFont.value
        if (state.busy) return
        val imported = state.imported.firstOrNull { it.id == id }
        val cached = fontFiles[id]?.takeIf { id in state.available }
        if (imported == null && cached == null) return
        changeTerminalFont(TerminalFontError.RemoveFailed) {
            try {
                withContext(Dispatchers.IO) {
                    if (imported != null) importedFonts.remove(imported) else checkNotNull(cached).remove()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed recursive delete may still leave a preset incomplete.
                if (cached != null && !withContext(Dispatchers.IO) { cached.available() }) {
                    forgetTerminalFont(id)
                }
                throw e
            }
            forgetTerminalFont(id)
        }
    }

    private fun changeTerminalFont(
        failure: TerminalFontError,
        action: TerminalFontAction = TerminalFontAction.Change,
        downloading: String? = null,
        change: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            // Results may arrive while a recreated activity is still restoring its fonts.
            if (action == TerminalFontAction.Import) terminalFont.first { !it.busy }
            if (terminalFont.value.busy) return@launch
            terminalFont.update { it.copy(action = action, downloading = downloading, progress = 0f, error = null) }
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                terminalFont.update { it.copy(error = (e as? FontImportException)?.reason ?: failure) }
            } finally {
                terminalFont.update { it.copy(action = null, downloading = null) }
            }
        }
    }

    private fun forgetTerminalFont(id: String) {
        fontFaces.remove(id)
        val resetToSystem = terminalFont.value.selected == id
        if (resetToSystem) applyTerminalFont(SYSTEM_FONT, Typeface.MONOSPACE)
        terminalFont.update {
            it.copy(
                selected = if (resetToSystem) SYSTEM_FONT else it.selected,
                available = it.available - id,
                imported = it.imported.filterNot { font -> font.id == id },
            )
        }
    }

    private fun applyTerminalFont(id: String, face: Typeface) {
        fontFaces[id] = face
        terminalTypeface.value = face
        store.setTerminalFont(id)
    }

    /** The file going to the shown pane right now, if any: the terminal shows it in a pill. */
    private val _upload = MutableStateFlow<UploadStatus?>(null)
    val upload: StateFlow<UploadStatus?> = _upload
    private class UploadAttempt(
        val epoch: Long,
        val session: PocketSession,
        val target: TerminalTarget,
        var name: String,
    ) {
        var file: File? = null
        var job: Job? = null
    }
    private var uploadAttempt: UploadAttempt? = null

    /** Background alerts: on, the app stays connected while it is away and says when a program needs you. */
    val alerts: StateFlow<Boolean> = Alerts.enabled.also { it.value = store.alerts() }

    val designMode = MutableStateFlow(store.designMode())

    fun setDesignMode(mode: DesignMode) {
        store.setDesignMode(mode)
        designMode.value = mode
    }

    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    val keyBar = MutableStateFlow(store.keyBarAlways())
    val keyBarShift = MutableStateFlow(store.keyBarShift())
    val keyBarAlt = MutableStateFlow(store.keyBarAlt())
    private var foreground = true
    private var tailnetJob: Job? = null
    private val tailnetMutex = Mutex()
    private var networkJob: Job? = null
    private val _tailnetError = MutableStateFlow<String?>(null)
    val tailnetError: StateFlow<String?> = _tailnetError

    /** The session being opened or created from the list, shown as busy until it is on screen. */
    private val _opening = MutableStateFlow<Opening?>(null)
    val opening: StateFlow<Opening?> = _opening

    /** Wi-Fi to mobile data and back: redial at once instead of waiting for the old socket to die. */
    private val network = NetworkWatcher(app) {
        viewModelScope.launch {
            networkJob?.cancel()
            networkJob = viewModelScope.launch {
                for ((index, c) in connections.values.withIndex()) {
                    if (index > 0) delay(150)
                    if (connections.isCurrent(c)) c.session?.reconnectNow()
                }
            }
        }
    }.also { it.start() }

    init {
        viewModelScope.launch {
            val saved = store.terminalFont()
            val (restored, face) = withContext(Dispatchers.IO) {
                val available = fontFiles.filterValues { it.available() }.keys.toSet()
                val imported = importedFonts.list()
                val savedImport = imported.firstOrNull { it.id == saved }
                val font = FontCatalog.find(saved)
                val face = runCatching {
                    when {
                        savedImport != null -> importedFonts.load(savedImport)
                        font != null && saved in available -> downloadedTypeface(fontFiles.getValue(saved).directory, font)
                        else -> null
                    }
                }.getOrNull()
                val error = when {
                    saved == SYSTEM_FONT || face != null -> null
                    saved.startsWith(IMPORTED_FONT_PREFIX) -> TerminalFontError.Unreadable
                    else -> TerminalFontError.DownloadFailed
                }
                TerminalFontState(
                    selected = if (face != null) saved else SYSTEM_FONT,
                    available = available, initializing = false,
                    imported = imported, error = error,
                ) to face
            }
            applyTerminalFont(restored.selected, face ?: Typeface.MONOSPACE)
            terminalFont.value = restored
        }
        // The watch notification's Stop turns alerts off from outside the app; the setting follows.
        viewModelScope.launch {
            Alerts.enabled.collect { on ->
                Diagnostics.event(CONN_TAG, "alerts ${if (on) "on" else "off"}")
                store.setAlerts(on)
                connections.values.forEach { it.session?.setWatching(on) }
                if (!on) {
                    watchLabel = null
                    Alerts.clearAll(app)
                    Alerts.unwatch(app)
                }
            }
        }
        // The report a bug report needs follows the connection: which phase it reached, and why it
        // stopped. Recorded here rather than at each call, so no path can forget to say so. Each
        // flow gets its own coroutine: collecting one never ends, so a second collect after it in
        // the same coroutine would never run.
        viewModelScope.launch {
            pocket.map { it.phase to it.problem }.distinctUntilChanged().collect { (phase, problem) ->
                Diagnostics.event(CONN_TAG, "phase $phase" + (problem?.let { " · ${it.describe()}" } ?: ""))
                // How long an app switch costs the person: from the screen coming back to a live link.
                if (phase == Phase.Live && returnedAt != 0L) {
                    val took = SystemClock.elapsedRealtime() - returnedAt
                    lastReturn = "live ${took}ms after coming back"
                    Diagnostics.event(CONN_TAG, "live ${took}ms after returning")
                    returnedAt = 0L
                }
            }
        }
        // An action that failed while the connection was fine: the pane could not be renamed, a
        // file did not go - the sort of thing that is invisible in a report otherwise.
        viewModelScope.launch {
            pocket.mapNotNull { it.notice }.distinctUntilChanged().collect { notice ->
                Diagnostics.event(CONN_TAG, "action failed: ${notice.problem.describe()}")
            }
        }
        viewModelScope.launch {
            upload.map { it?.let { file -> "${file.phase} ${file.sent}/${file.total}" } }
                .distinctUntilChanged()
                .collect { state -> Diagnostics.event(CONN_TAG, "upload ${state ?: "done"}") }
        }
    }

    /**
     * Turns background alerts on or off. Called from the settings screen, which is on screen: Android
     * only lets an app start its foreground service while the person can see it.
     */
    fun setKeyBar(always: Boolean) {
        keyBar.value = always
        store.setKeyBarAlways(always)
    }

    fun setKeyBarShift(on: Boolean) {
        store.setKeyBarShift(on)
        keyBarShift.value = on
    }

    fun setKeyBarAlt(on: Boolean) {
        store.setKeyBarAlt(on)
        keyBarAlt.value = on
    }

    fun setAlerts(on: Boolean) {
        Alerts.enabled.value = on
        if (on) updateWatchNotification()
    }

    override fun onCleared() {
        network.stop()
        Alerts.unwatch(getApplication())
        // The pane goes back to the desktop's size; viewModelScope is already cancelled here.
        connections.keys.forEach(::stopConnection)
        val closing = connections.pendingTeardowns()
        val predecessor = activityTeardown
        activityTeardown = teardown.launch {
            predecessor?.join()
            closing.forEach { it.join() }
            tailnetMutex.withLock { tailscaleBox.stop() }
        }
        super.onCleared()
    }

    /**
     * Joins the tailnet under [hostname] (blank means the device's own name). The node starts here,
     * not on the first connect, so the app can hand out the login link while the user is looking
     * at the Tailscale row; a node that is already logged in just comes back up.
     */
    fun joinTailnet(hostname: String) {
        Diagnostics.event(CONN_TAG, "joining the tailnet as ${hostname.trim().ifBlank { "default" }}")
        val previous = tailscale.value
        store.setTailscale(TailscaleSettings(mode = TailscaleMode.BuiltIn, enabled = true, hostname = hostname.trim()))
        val next = store.tailscale()
        val changed = next != previous
        tailscale.value = next
        startTailnet(next)
        if (changed || connections.values.any { it.state.problem?.trouble == Trouble.TailnetNotJoined }) {
            reconnectTailnetHosts()
        }
    }

    /**
     * Switches to the phone's own Tailscale app: stops the built-in node and dials tailnet hosts
     * over the system network instead. Reconnects the open host when it is on a tailnet.
     */
    fun useExternalTailscale() {
        Diagnostics.event(CONN_TAG, "switching to external Tailscale")
        val previous = tailscale.value
        store.setTailscale(TailscaleSettings(mode = TailscaleMode.External, enabled = false, hostname = previous.hostname))
        tailscale.value = store.tailscale()
        tailnetJob?.cancel()
        _tailnetError.value = null
        if (previous.mode != TailscaleMode.External) reconnectTailnetHosts()
        stopTailnet(tailscale.value)
    }

    /** Brings the node up for [settings]; the login it already has makes this a plain restart. */
    private fun startTailnet(settings: TailscaleSettings) {
        tailnetJob?.cancel()
        _tailnetError.value = null
        tailnetJob = viewModelScope.launch {
            try {
                ensureTailnet(settings)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (tailscale.value == settings) _tailnetError.value = e.message ?: "Tailscale could not start"
            }
        }
    }

    private suspend fun ensureTailnet(settings: TailscaleSettings): Int = tailnetMutex.withLock {
        activityTeardown?.join()
        if (tailscale.value != settings || settings.mode != TailscaleMode.BuiltIn || !settings.enabled) {
            throw CancellationException("Tailnet settings changed")
        }
        val port = withContext(Dispatchers.IO) {
            tailscaleBox.start(TailscaleConfig(authKey = "", hostname = settings.hostname))
        }
        if (tailscale.value != settings) throw CancellationException("Tailnet settings changed")
        port
    }

    private fun stopTailnet(settings: TailscaleSettings) {
        tailnetJob?.cancel()
        val closing = connections.pendingTeardowns()
        tailnetJob = viewModelScope.launch {
            closing.forEach { it.join() }
            tailnetMutex.withLock {
                if (tailscale.value == settings) withContext(Dispatchers.IO) { tailscaleBox.stop() }
            }
        }
    }

    /** Leaves the tailnet: the node stops and its login stays in the app for the next join. */
    fun leaveTailnet() {
        Diagnostics.event(CONN_TAG, "leaving the tailnet")
        // The name is kept: rejoining later should not ask for it again.
        store.setTailscale(TailscaleSettings(mode = TailscaleMode.BuiltIn, enabled = false, hostname = tailscale.value.hostname))
        tailscale.value = store.tailscale()
        tailnetJob?.cancel()
        _tailnetError.value = null
        reconnectTailnetHosts()
        stopTailnet(tailscale.value)
    }

    private fun reconnectTailnetHosts() {
        val targets = connections.values.map { it.target }.filter { it.viaTailscale }
        targets.forEach(::restartConnection)
        updateWatchNotification()
    }

    fun saveHost(host: SavedHost) {
        val previous = store.find(host.id)
        store.upsert(host)
        hosts.value = store.list()
        if (previous != host) {
            if (store.monitoringEnabled(host.id)) restartConnection(host)
            else stopConnection(host.id)
        }
        updateWatchNotification()
    }

    fun deleteHost(id: String) {
        if (store.lastHost() == id) store.setLastHost(null, terminalOpen = false)
        stopConnection(id)
        store.delete(id)
        hosts.value = store.list()
        updateWatchNotification()
    }

    /** Confirm only the key of the host whose dialog was displayed. */
    fun trustSshHostKey(hostId: String, fingerprint: String) {
        val current = store.find(hostId) ?: return
        val pending = connections[hostId] ?: return
        val problem = pending.state.problem ?: return
        if (!current.viaSsh || pending.target != current || fingerprint.isBlank() ||
            problem.detail != fingerprint ||
            problem.trouble !in setOf(Trouble.SshHostKeyUnknown, Trouble.SshHostKeyChanged)) return
        saveHost(current.copy(sshHostKey = fingerprint))
        connect(store.find(hostId) ?: return)
    }

    /** A manual connect reenables monitoring; it does not select a terminal. */
    fun connect(target: SavedHost) {
        // A menu callback may hold an old host object after an edit or deletion.
        val saved = store.find(target.id) ?: return
        store.setMonitoringEnabled(saved.id, true)
        ensureConnected(saved)
        updateWatchNotification()
    }

    private fun ensureConnected(target: SavedHost): HostConnection {
        connections[target.id]?.let { return it }
        val cached = store.cachedSessions(target.id)
        val c = connections.add(target, cached)
        val previousSession = store.lastSession(target.id)
        val settings = store.tailscale()
        val endpoint = target.endpoint()
        val tailnet = tailnetRoute(target.viaTailscale, settings.mode, settings.enabled)
        if (tailnet == TailnetRoute.NeedsBuiltInJoin) {
            publish(c, PocketState(
                phase = Phase.Failed, endpointLabel = endpoint.label(), sessions = cached,
                problem = Problem(Trouble.TailnetNotJoined, null),
            ))
            return c
        }
        val useBuiltInTailscale = tailnet == TailnetRoute.BuiltIn
        Diagnostics.event(CONN_TAG, "connect ${endpoint.label()} tailnet=${settings.mode} ssh=${target.viaSsh}")
        publish(c, PocketState(phase = Phase.Connecting, endpointLabel = endpoint.label(), sessions = cached))
        c.connectJob = viewModelScope.launch {
            activityTeardown?.join()
            if (!connections.awaitPriorTeardown(c)) return@launch
            // A host on the phone's own network (or routed through an external Tailscale app) is
            // dialed directly, and the built-in node stays as it is.
            // The built-in node has to be up before Rex is dialed, because the Rex connection
            // itself is what goes through it. Joining the tailnet takes a moment on the first connect.
            val socksPort = if (useBuiltInTailscale) {
                val port = try {
                    ensureTailnet(settings)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    publish(c, PocketState(
                        phase = Phase.Failed, endpointLabel = endpoint.label(), sessions = cached,
                        problem = Problem(Trouble.Tailnet, e.message),
                    ))
                    c.ready.completeExceptionally(e)
                    return@launch
                }
                // The node reports Running only once its WireGuard session is up; dialing before
                // that just gets a SOCKS failure, which looks like a broken tunnel.
                val settled = withTimeoutOrNull(NODE_READY_MS) {
                    tailscaleBox.status.first {
                        it.backendState in setOf("Running", "NeedsLogin", "NeedsMachineAuth", "Stopped")
                    }
                }
                // Running comes before the first netmap, and a MagicDNS name dialed before the
                // netmap lists that peer fails in the node's DNS: that was the SOCKS error the first
                // open showed for a moment. Waiting for the peer costs nothing once it is known.
                if (settled?.backendState == "Running" && !tailscaleBox.awaitPeer(target.host, PEER_READY_MS)) {
                    Diagnostics.event(CONN_TAG, "${target.host} is not in the netmap yet; dialing anyway")
                }
                port
            } else {
                0
            }
            val trace = { line: String -> if (BuildConfig.DEBUG) Log.i(CONN_TAG, line) }
            // The SSH tunnel is per host and outlives a reconnect attempt: only the channels under it
            // come and go. Every Rex connection of this host goes through the same route.
            val ssh = if (target.viaSsh) {
                SshTunnel(
                    SshSettings(
                        host = target.host,
                        port = target.port,
                        user = target.sshUser,
                        credentials = SshCredentials(
                            password = target.sshPassword.takeIf { it.isNotEmpty() },
                            privateKey = target.sshPrivateKey.takeIf { it.isNotEmpty() },
                            passphrase = target.sshPassphrase.takeIf { it.isNotEmpty() },
                        ),
                        hostKey = target.sshHostKey.takeIf { it.isNotEmpty() },
                        socksPort = socksPort,
                    ),
                    trace,
                ).also { c.sshTunnel = it }
            } else {
                null
            }
            val httpFactory: () -> OkHttpClient = { ssh?.http() ?: RexClient.defaultHttp(socksPort) }
            val s = PocketSession(
                endpoint,
                httpFactory = httpFactory,
                // The SSH client also carries the transport's own reason for a failure OkHttp hides.
                clientFactory = { if (ssh != null) RexClient.forSsh(ssh) else RexClient(httpFactory()) },
                // Uploads reserve a file on their own revision-11 connection, over the same route.
                uploadClientFactory = {
                    if (ssh != null) RexClient.forSsh(ssh, FileUpload.API_REVISION)
                    else RexClient(httpFactory(), apiRevision = FileUpload.API_REVISION)
                },
                cachedSessions = cached,
                trace = trace,
                dialLimiter = connections.dialLimiter,
            )
            c.session = s
            c.ready.complete(s)
            s.setActive(foreground)
            s.setWatching(Alerts.enabled.value)
            c.sessionJob = s.start(viewModelScope, previousSession)
            c.watch = viewModelScope.launch { follow(c, s) }
        }
        return c
    }

    private suspend fun follow(c: HostConnection, s: PocketSession) = coroutineScope {
        val hostId = c.target.id
        launch {
            s.state.collect {
                publish(c, it)
                if (selectedConnection === c && route.value == Route.Term && shouldLeaveTerminal(it)) {
                    showHome()
                }
            }
        }
        launch {
            s.state.filter { it.phase == Phase.Live }.map { it.sessions }.distinctUntilChanged()
                .collect { store.setCachedSessions(hostId, it) }
        }
        launch {
            combine(s.state, route, _selectedHostId) { st, r, selected ->
                if (r == Route.Term && selected == hostId) shownPane(st) else null
            }.distinctUntilChanged().filterNotNull().collect { (sid, block) ->
                store.setLastSession(hostId, sid)
                store.setLastPane(hostId, sid, block, s.state.value.sessions.map { it.id })
            }
        }
        launch {
            s.state.first { it.phase == Phase.Live }
            delay(PATH_SETTLE_MS)
            probeTailnetPath(hostId)
        }
        if (BuildConfig.DEBUG) launch { logConnection(s) }
        launch { raiseAlerts(c, s) }
    }

    /**
     * Turns the panes' status into alerts. Every change is noted, so a request already on screen is
     * not news later; only one that arrives while the app is away is raised. An alert goes once its
     * pane stops waiting, or once the person opens that pane.
     */
    private suspend fun raiseAlerts(c: HostConnection, s: PocketSession) {
        val app = getApplication<Application>()
        val hostId = c.target.id
        combine(s.state, _terminalUi, foregroundState) { st, terminal, visible ->
            Triple(st, terminal, visible)
        }.collect { (st, terminal, visible) ->
            if (!connections.isCurrent(c)) return@collect
            if (st.phase != Phase.Live) {
                // The last notification is not a current status while this host is offline.
                Alerts.clearHost(app, hostId)
                return@collect
            }
            val known = st.views.values.flatMap { it.allBlocks() }.map { it.id }.toSet()
            val completeViews = st.sessions.all { it.id in st.views }
            val absent = st.statusKnown + if (completeViews) c.attention.pendingBlocks() - known else emptySet()
            val changes = c.attention.observe(st.blockStatus.filterKeys { it in known }, absent)
            changes.settled.forEach { Alerts.settle(app, hostId, it) }
            if (terminal.hostId == hostId && terminal.route == Route.Term && visible) {
                shownPane(st)?.let { (_, block) -> Alerts.settle(app, hostId, block) }
            }
            // Preserve upstream policy: system notifications are background-only.
            if (visible || !Alerts.enabled.value) return@collect
            for (block in changes.raised) alertFor(app, st, c.target, block)?.let { Alerts.raise(app, it) }
        }
    }

    private fun alertFor(app: Application, st: PocketState, target: SavedHost, block: String): Alert? {
        val record = st.blockStatus[block] ?: return null
        val view = st.views.values.firstOrNull { v -> v.allBlocks().any { it.id == block } } ?: return null
        val info = view.allBlocks().first { it.id == block }
        val name = paneTitle(info, record, st.programs[block])
        val state = statusWordRes(record)?.let { app.getString(it) } ?: app.getString(R.string.alerts_failed)
        val text = record.msg?.takeIf { it.isNotBlank() }?.let { "$state: $it" } ?: state
        return Alert(AlertTarget(target.id, view.sessionId, block), "$name · ${view.label}", text, target.label)
    }

    fun openAlert(target: AlertTarget) {
        val saved = store.find(target.hostId) ?: return
        if (!store.monitoringEnabled(saved.id)) return
        enterSession(saved, Opening.Existing(saved.id, target.sessionId, blockId = target.blockId)) {
            openSession(target.sessionId, target.blockId)
            if (shownPane(state.value) != (target.sessionId to target.blockId)) {
                throw me.leaver.rexpocket.core.NotReadyException("The alert's pane no longer exists")
            }
        }
    }

    private fun shownPane(st: PocketState): Pair<String, String>? {
        val sid = st.activeSessionId ?: return null
        val block = st.view?.takeIf { it.sessionId == sid }?.focusedBlock()?.id ?: return null
        return sid to block
    }

    /** Connection diagnostics for `adb logcat -s RexPocketConn`: each phase change, and how long the first live state took. */
    private suspend fun logConnection(s: PocketSession) {
        val startedAt = SystemClock.elapsedRealtime()
        var timedLive = false
        s.state.map { it.phase to it.problem }.distinctUntilChanged().collect { (phase, problem) ->
            Log.i(CONN_TAG, "phase=$phase problem=${problem ?: "-"}")
            if (!timedLive && phase == Phase.Live) {
                timedLive = true
                Log.i(CONN_TAG, "first live after ${SystemClock.elapsedRealtime() - startedAt}ms")
            }
        }
    }

    /** Cancel actions before releasing a pane; a late Take over must not reclaim it. */
    private fun queueTerminalCleanup(opening: Job? = null): Deferred<Unit> {
        val old = session
        return terminalCoordinator.retire(opening) {
            if (old != null) withContext(NonCancellable) { old.deactivateTerminal() }
        }
    }

    private fun invalidateTerminal(): Deferred<Unit> {
        val opening = openingJob
        openingJob = null
        _opening.value = null
        _terminalEpoch.value += 1
        displayedPane = null
        route.value = Route.Home
        val cleanup = queueTerminalCleanup(opening)
        clearUpload()
        syncTerminalUi()
        return cleanup
    }

    private fun isCurrentTerminal(epoch: Long): Boolean =
        epoch == _terminalEpoch.value && route.value == Route.Term

    private fun isCurrentTarget(epoch: Long, target: TerminalTarget?): Boolean {
        if (!isCurrentTerminal(epoch) || target == null || _selectedHostId.value != target.hostId) return false
        val pane = session?.state?.value?.let(::shownPane) ?: return false
        return pane.first == target.sessionId && pane.second == target.blockId
    }

    fun openSession(epoch: Long, id: String) {
        if (isCurrentTerminal(epoch)) host?.let { openSessionOn(it, id) }
    }

    fun openSessionOn(target: SavedHost, id: String) =
        enterSession(target, Opening.Existing(target.id, id)) { openSession(id, store.lastPane(target.id, id)) }

    fun createSessionOn(target: SavedHost) =
        enterSession(target, Opening.New(target.id)) { createShell(null) }

    fun openTabOn(target: SavedHost, sessionId: String, windowId: String) =
        enterSession(target, Opening.Existing(target.id, sessionId, windowId)) {
            openSession(sessionId, store.lastPane(target.id, sessionId), windowId)
        }

    fun newTabOn(target: SavedHost, sessionId: String) =
        enterSession(target, Opening.NewTab(target.id, sessionId)) {
            openSession(sessionId, store.lastPane(target.id, sessionId))
            newWindow()
        }

    fun cachedSessions(hostId: String): List<ListedSession> = store.cachedSessions(hostId)

    private fun enterSession(
        target: SavedHost,
        what: Opening,
        resume: Boolean = false,
        open: suspend PocketSession.() -> Unit,
    ) {
        if (_opening.value?.blocks(what) == true) return
        connect(target)
        val c = connections[target.id] ?: return
        if (c.state.phase == Phase.Failed) {
            // A tap on an unreachable host still supersedes a pending restore or open.
            // Browsing keeps an already-visible wide-screen terminal intact.
            if (!resume) browseHome()
            return
        }
        val cleanup = invalidateTerminal()
        _selectedHostId.value = target.id
        _pocket.value = c.state
        syncTerminalUi()
        // A new tap is remembered only after it opens. An automatic restore keeps the prior
        // intent if the process dies while connecting; browsing or a failed open clears it.
        store.setLastHost(target.id, terminalOpen = resume)
        val epoch = _terminalEpoch.value
        // Restore is tracked by openingJob, while Home remains browsable. Keeping its row
        // marker empty lets a user's drag cancel restore, as it does in the single-host UI.
        _opening.value = if (resume) null else what
        openingJob = viewModelScope.launch {
            try {
                val s = withTimeout(30_000) {
                    val ready = c.ready.await()
                    val state = ready.state.first { it.phase == Phase.Live || it.phase == Phase.Failed }
                    if (state.phase != Phase.Live) return@withTimeout null
                    ready
                } ?: return@launch
                // The preceding terminal collector and actions have to finish before another can take a pane.
                cleanup.await()
                if (selectedConnection !== c || epoch != _terminalEpoch.value) return@launch
                // A cleanup may have had to reconnect this same host to abandon an uncertain claim.
                withTimeout(30_000) { s.state.first { it.phase == Phase.Live } }
                if (selectedConnection !== c || epoch != _terminalEpoch.value) return@launch
                s.open()
                if (selectedConnection === c && epoch == _terminalEpoch.value) {
                    publish(c, s.state.value)
                    displayedPane = shownPane(s.state.value)
                    if (shouldLeaveTerminal(s.state.value)) showHome() else showTerminal()
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                c.session?.note(Problem(Trouble.TimedOut, null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                c.session?.note(e.toProblem())
            } finally {
                if (epoch == _terminalEpoch.value) {
                    // A failed restore must not retry an unattainable session next launch. An
                    // Activity teardown cancels this job and preserves the prior intent instead.
                    if (isActive && route.value == Route.Home) store.setLastHost(target.id, terminalOpen = false)
                    _opening.value = null
                    openingJob = null
                }
            }
        }
    }

    /** Automatically monitor every saved host except those explicitly disconnected by the user. */
    fun restore() {
        if (restored) return
        restored = true
        if (tailscale.value.mode == TailscaleMode.BuiltIn && tailscale.value.enabled) startTailnet(tailscale.value)
        val last = store.lastHost()?.let(store::find)
        hosts.value.filter { store.monitoringEnabled(it.id) }.forEach { ensureConnected(it) }
        updateWatchNotification()
        // An alert or a user tap may already have selected a terminal before this startup effect.
        if (_selectedHostId.value != null || !store.terminalWasOpen() ||
            last == null || !store.monitoringEnabled(last.id)) return
        resumeTerminal(last)
    }

    /** The restore is an ordinary cancellable open, registered before its host is ready. */
    private fun resumeTerminal(target: SavedHost) {
        val sid = store.lastSession(target.id) ?: return
        enterSession(target, Opening.Existing(target.id, sid), resume = true) {
            if (state.value.sessions.none { it.id == sid }) throw CancellationException("Remembered session is gone")
            openSession(sid, store.lastPane(target.id, sid))
        }
    }

    /** A transport replacement keeps the user's navigation intent, without replaying creates. */
    private fun restartConnection(target: SavedHost) {
        val resume = _selectedHostId.value == target.id && route.value == Route.Term && store.terminalWasOpen()
        stopConnection(target.id)
        ensureConnected(target)
        if (resume) resumeTerminal(target)
    }

    /**
     * Looks for a newer build and downloads it. Starting the app only asks when the last check is
     * old; the settings row asks every time it is tapped.
     */
    fun checkForUpdates(force: Boolean = false) {
        viewModelScope.launch { updater.check(force) }
    }

    /** Downloads the release the check offered; nothing is fetched before this is called. */
    fun downloadUpdate() {
        updateJob = viewModelScope.launch { updater.download() }
    }

    /**
     * Takes the other update channel from now on. Whatever the last check offered belongs to the
     * channel being left, so a download of it is stopped and the next check runs at once.
     */
    fun setUpdateChannel(channel: UpdateChannel) {
        updateJob?.cancel()
        updater.setChannel(channel)
        viewModelScope.launch { updater.check(force = true) }
    }

    /** Opens the system installer on the downloaded APK; see [Updater.install]. */
    fun installUpdate(): InstallResult = updater.install()

    /** The shown pane's bytes for as long as the screen collects them; see [PocketSession.watchPane]. */
    /** Only the visible terminal collects a data stream; all other hosts keep their control links. */
    fun watchPane(epoch: Long, target: TerminalTarget?, blockId: String): Flow<TerminalFeed> {
        val c = selectedConnection ?: return emptyFlow()
        val s = c.session ?: return emptyFlow()
        if (!isCurrentTerminal(epoch) || target == null || target.hostId != c.target.id ||
            target.blockId != blockId) return emptyFlow()
        val pane = target.sessionId to target.blockId
        return channelFlow {
            combine(foregroundState, s.state) { visible, st ->
                visible && st.phase == Phase.Live && shownPane(st) == pane
            }.distinctUntilChanged().collectLatest { ready ->
                if (!ready || !isCurrentTarget(epoch, target) || selectedConnection !== c) return@collectLatest
                val job = terminalCoordinator.startStream(release = { s.deactivateTerminal() }) stream@{
                    if (!isCurrentTarget(epoch, target) || selectedConnection !== c || !foreground ||
                        s.state.value.phase != Phase.Live) return@stream
                    s.watchPane(blockId).collect { send(it) }
                }
                try {
                    job.await()
                } catch (e: CancellationException) {
                    // A navigation retirement can cancel the producer without cancelling this
                    // collector. A real collector cancellation must still propagate.
                    currentCoroutineContext().ensureActive()
                } catch (e: Exception) {
                    channel.close(e)
                } finally {
                    val cleanup = terminalCoordinator.finishStream(job)
                    withContext(NonCancellable) {
                        job.cancelAndJoin()
                        cleanup?.await()
                    }
                }
            }
        }.flowOn(Dispatchers.Main.immediate)
    }

    fun retryNow(hostId: String) {
        val c = connections[hostId] ?: return
        if (c.sessionJob?.isActive == true) c.session?.retryNow()
        else {
            val target = store.find(hostId) ?: return
            restartConnection(target)
        }
    }

    fun dismissNotice(epoch: Long, id: Long) {
        if (isCurrentTerminal(epoch)) session?.dismissNotice(id)
    }

    fun dismissHostNotice(hostId: String, id: Long) {
        connections[hostId]?.session?.dismissNotice(id)
    }

    /**
     * Polling a screen nobody sees only drains the battery. Coming back, the session checks its
     * connection, because Android may have cut it while the app was away. The node's own paths are
     * redone only if the network changed in the meantime: they are not what Android cuts, and
     * redoing them on every return made each app switch wait for them to be found again.
     */
    fun setForeground(visible: Boolean) {
        val returning = visible && !foreground
        val leaving = !visible && foreground
        foreground = visible
        val builtInTailnet = connections.values.any { usesBuiltInTailscale(it.target) }
        if (leaving && builtInTailnet) tailscaleBox.leave()
        if (returning) {
            returnedAt = SystemClock.elapsedRealtime()
            val pathKind = when {
                builtInTailnet -> "tailnet"
                host?.viaTailscale == true -> "tailnet(external)"
                else -> "direct"
            }
            Diagnostics.event(CONN_TAG, "returned: phase ${pocket.value.phase}, $pathKind")
            if (builtInTailnet) viewModelScope.launch(Dispatchers.IO) { tailscaleBox.returned() }
        }
        if (leaving) {
            val opening = openingJob
            openingJob = null
            _opening.value = null
            queueTerminalCleanup(opening)
        }
        foregroundState.value = visible
        connections.values.forEach { it.session?.setActive(visible) }
        if (visible) updateWatchNotification()
    }

    /** When the app last came back to the screen, until the connection is live again. */
    private var returnedAt = 0L

    /** How the last return to the screen went, for the report's header. */
    private var lastReturn = ""

    /**
     * Builds the report the diagnostics sheet hands out and passes it to [use] on the main thread,
     * or null when it could not be made. What the app knows now is read here, on the caller's
     * thread; the log file and the masking, which can be megabytes, are not.
     */
    fun buildDiagnosticReport(limit: Int, use: (String?) -> Unit) {
        val inputs = diagnosticInputs()
        viewModelScope.launch {
            val text = withContext(Dispatchers.Default) {
                try {
                    Diagnostics.report(getApplication(), inputs.facts, inputs.secrets, limit)
                } catch (e: Exception) {
                    Diagnostics.event(CONN_TAG, "report failed: ${e.message}")
                    null
                }
            }
            use(text)
        }
    }

    private class DiagnosticInputs(val facts: List<ReportedFact>, val secrets: List<String>)

    /**
     * What goes into a report besides the log: the phone, the hosts it knows, what the connection
     * was doing. The addresses and the names the person gave their hosts are replaced on the way
     * out, and tab titles and terminal contents never enter it at all.
     */
    private fun diagnosticInputs(): DiagnosticInputs {
        val state = pocket.value
        val open = host
        val facts = buildList {
            add(
                ReportedFact(
                    "connection",
                    buildString {
                        append(
                            when {
                                open == null -> "idle"
                                open.viaSsh -> "ssh"
                                !open.viaTailscale -> "local"
                                tailscale.value.mode == TailscaleMode.External -> "tailnet (external)"
                                else -> "tailnet"
                            },
                        )
                        append(" · ").append(state.phase)
                        if (state.resumed) append(" · resumed")
                        if (state.owning) append(" · owns the pane")
                    },
                ),
            )
            add(ReportedFact("route", route.value.toString().lowercase()))
            state.problem?.let { add(ReportedFact("problem", it.describe())) }
            state.notice?.let { add(ReportedFact("notice", it.problem.describe())) }
            add(ReportedFact("sessions", "${state.sessions.size} listed · ${state.views.size} open"))
            state.view?.let { session ->
                val tab = session.activeWindow()
                add(ReportedFact("tabs", "${session.windows.size} in the session · ${tab?.blocks?.size ?: 0} panes in the shown one"))
            }
            state.programs.values.toSortedSet().takeIf { it.isNotEmpty() }?.let {
                add(ReportedFact("programs", it.joinToString(", ")))
            }
            for (known in hosts.value) {
                add(
                    ReportedFact(
                        "host",
                        buildString {
                            append(known.label).append(" · ")
                            if (known.viaSsh) append("ssh ").append(known.sshUser).append('@')
                            append(known.host).append(':').append(known.port)
                            if (!known.viaSsh) append(if (known.plaintext) " · plaintext" else " · tls")
                            append(if (known.viaTailscale) " · tailnet" else " · local")
                            append(" · ").append(hostStates.value[known.id]?.phase ?: Phase.Idle)
                        },
                    ),
                )
            }
            val node = tailscale.value
            add(
                ReportedFact(
                    "tailnet",
                    when {
                        node.mode == TailscaleMode.External -> "external"
                        !node.enabled -> "off"
                        tailnetError.value != null -> "failed · ${tailnetError.value}"
                        else -> "${tailscaleStatus.value.backendState.ifBlank { "starting" }} · node ${node.hostname.ifBlank { "default" }}"
                    },
                ),
            )
            tailnetPaths.value.forEach { (id, path) ->
                add(ReportedFact("tailnet path", "$id · $path"))
            }
            add(ReportedFact("alerts", if (alerts.value) "on" else "off"))
            add(ReportedFact("foreground", if (foreground) "yes" else "no"))
            if (lastReturn.isNotEmpty()) add(ReportedFact("last return", lastReturn))
            add(ReportedFact("font", "${(fontScale.value * 100).toInt()}%"))
            upload.value?.let { file ->
                add(ReportedFact("upload", "${file.phase} ${file.sent}/${file.total}${file.error?.let { " · $it" }.orEmpty()}"))
            }
        }
        // What identifies the phone's networks, and nothing about the bug.
        val secrets = buildList {
            for (known in hosts.value) {
                add(known.label)
                add(known.host)
                if (known.sshUser.isNotBlank()) add(known.sshUser)
            }
            open?.let {
                add(it.label)
                add(it.host)
                if (it.sshUser.isNotBlank()) add(it.sshUser)
            }
            add(tailscale.value.hostname)
        }
        return DiagnosticInputs(facts, secrets)
    }

    fun disconnect(hostId: String) {
        Diagnostics.event(CONN_TAG, "disconnect $hostId")
        store.setMonitoringEnabled(hostId, false)
        if (store.lastHost() == hostId) store.setLastHost(null, terminalOpen = false)
        stopConnection(hostId)
        updateWatchNotification()
    }

    /** Back to the list keeps every control connection, not the terminal stream or ownership. */
    fun showHome() {
        store.setLastHost(_selectedHostId.value, terminalOpen = false)
        invalidateTerminal()
    }

    fun showHome(epoch: Long) {
        if (isCurrentTerminal(epoch)) showHome()
    }

    /** Browsing the home pane on a wide screen leaves the adjacent terminal open. */
    fun browseHome() {
        if (shouldCancelOnBrowse(route.value, _opening.value, openingJob?.isActive == true, store.terminalWasOpen())) {
            showHome()
        }
    }

    private fun showTerminal() {
        store.setLastHost(_selectedHostId.value, terminalOpen = true)
        route.value = Route.Term
        syncTerminalUi()
    }

    fun setFont(scale: Float) {
        val next = scale.coerceIn(0.7f, 1.8f)
        fontScale.value = next
        store.setFontScale(next)
    }

    /**
     * Sends a file or image the picker returned to the pane shown when it was picked. The copy in
     * the cache is what is sent, so the picker's stream closing later cannot shorten the upload;
     * it is deleted once the pill is dismissed.
     */
    fun attachUpload(epoch: Long, target: TerminalTarget?, uri: Uri) {
        if (!isCurrentTarget(epoch, target) || target == null) return
        val s = session ?: return
        if (s.state.value.phase != Phase.Live) return
        if (_upload.value?.running == true) return
        clearUpload()
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
        val attempt = UploadAttempt(epoch, s, target, name)
        uploadAttempt = attempt
        _upload.value = UploadStatus(name, UploadPhase.Preparing)
        attempt.job = viewModelScope.launch {
            try {
                val staged = stageUpload(getApplication(), uri)
                if (!isCurrentUpload(attempt)) {
                    withContext(NonCancellable + Dispatchers.IO) { staged.file.delete() }
                    return@launch
                }
                attempt.file = staged.file
                attempt.name = staged.name
                runUpload(attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentUpload(attempt)) {
                    _upload.value = UploadStatus(attempt.name, UploadPhase.Failed,
                        error = e.message ?: "Could not read this file", retryable = attempt.file != null)
                }
            }
        }
    }

    // A reconnect temporarily clears the live view, but does not change the selected terminal.
    // Uploads have a separate connection; keep their outcome even if the control link is down.
    // A real selection change increments the epoch and retires the attempt.
    private fun isCurrentUpload(attempt: UploadAttempt): Boolean =
        uploadAttempt === attempt && session === attempt.session &&
            isCurrentTerminal(attempt.epoch) && _selectedHostId.value == attempt.target.hostId &&
            displayedPane == (attempt.target.sessionId to attempt.target.blockId)

    /** Sends again only to the original pane, and never after an uncertain half-close. */
    fun retryUpload(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        val old = uploadAttempt ?: return
        if (old.session.state.value.phase != Phase.Live) return
        if (!isCurrentUpload(old) || old.job?.isCompleted == false || old.file == null ||
            _upload.value?.phase != UploadPhase.Failed || _upload.value?.retryable != true) return
        val attempt = UploadAttempt(epoch, old.session, old.target, old.name)
        attempt.file = old.file
        old.file = null
        uploadAttempt = attempt
        _upload.value = UploadStatus(attempt.name, UploadPhase.Preparing)
        attempt.job = viewModelScope.launch { runUpload(attempt) }
    }

    /** Cancel the captured attempt; late progress or failure must not write into a replacement. */
    fun cancelUpload(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        val current = _upload.value ?: return
        if (current.running && current.phase == UploadPhase.Finishing) {
            clearUpload()
            _upload.value = current.copy(phase = UploadPhase.Uncertain, retryable = false)
        } else {
            clearUpload()
        }
    }

    fun dismissUpload(epoch: Long, target: TerminalTarget?) {
        if (!isCurrentTarget(epoch, target)) return
        if (_upload.value?.running == true) cancelUpload(epoch, target) else clearUpload()
    }

    private suspend fun runUpload(attempt: UploadAttempt) {
        val file = attempt.file ?: return
        if (!isCurrentUpload(attempt)) return
        _upload.value = UploadStatus(attempt.name, UploadPhase.Preparing)
        try {
            val target = attempt.target
            attempt.session.upload(file, attempt.name, target.sessionId, target.blockId).collect { progress ->
                if (!isCurrentUpload(attempt)) return@collect
                _upload.value = UploadStatus(attempt.name, progress.phase, progress.sent, progress.total,
                    progress.error, retryable = progress.phase == UploadPhase.Failed)
                if (progress.phase == UploadPhase.Done) {
                    delay(UPLOAD_DONE_MS)
                    if (isCurrentUpload(attempt) && _upload.value?.phase == UploadPhase.Done) clearUpload()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentUpload(attempt)) {
                // An unexpected transport exception does not prove the server rejected the upload.
                _upload.value = UploadStatus(attempt.name, UploadPhase.Uncertain,
                    error = e.message ?: "Upload outcome unknown", retryable = false)
            }
        }
    }

    private fun clearUpload() {
        val old = uploadAttempt
        uploadAttempt = null
        _upload.value = null
        if (old != null) {
            old.job?.cancel()
            teardown.launch {
                old.job?.join()
                old.file?.delete()
            }
        }
    }

    fun act(epoch: Long, target: TerminalTarget?, block: suspend PocketSession.() -> Unit) {
        if (!isCurrentTarget(epoch, target) || !foreground) return
        val s = session ?: return
        if (s.state.value.phase != Phase.Live) return
        terminalCoordinator.launchAction action@{
            if (!isCurrentTarget(epoch, target) || session !== s || !foreground ||
                s.state.value.phase != Phase.Live) return@action
            try {
                s.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrentTarget(epoch, target)) s.note(e.toProblem())
            }
        }
    }

    private fun stopConnection(hostId: String) {
        val c = connections[hostId] ?: return
        val terminalRetired = if (_selectedHostId.value == hostId) {
            val job = invalidateTerminal()
            _selectedHostId.value = null
            _pocket.value = PocketState()
            syncTerminalUi()
            job
        } else null
        connections.remove(c, terminalRetired)
        Alerts.clearHost(getApplication(), hostId)
    }
}

private fun SavedHost.endpoint(): Endpoint = Endpoint(host, port, plaintext, sshUser = sshUser.takeIf { it.isNotBlank() })

/**
 * Runs a session's teardown after whatever started it is gone. The disown it waits for is one
 * round trip with a time limit, so nothing here outlives the process by more than that.
 */
private val teardown = CoroutineScope(SupervisorJob() + Dispatchers.IO)

// Written and read by Activity ViewModels on Main. A new Activity may be opened while
// the old Activity's non-cancellable socket and embedded tailnet cleanup is still running.
private var activityTeardown: Job? = null

/** How long after a connection goes live the path is measured: Tailscale needs a moment to go direct. */
private const val PATH_SETTLE_MS = 3_000L

/** How long a sent file stays on screen as green before the pill clears itself. */
private const val UPLOAD_DONE_MS = 1_500L

/** How long a connection waits for the tailnet node to come up before dialing anyway. */
internal const val NODE_READY_MS = 30_000L

/** How long a running node may take to list the host as a peer before it is dialed anyway. */
private const val PEER_READY_MS = 10_000L

/** What a failure says in the report: its kind, then whatever the exception carried. */
private fun Problem.describe(): String = trouble.toString() + (detail?.let { ": $it" } ?: "")

/**
 * Browsing may cancel a restore or an existing-session open. A pending create cannot be undone
 * at Rex, so cancelling it would let a repeated tap create a duplicate session or tab.
 */
internal fun shouldCancelOnBrowse(
    route: Route,
    opening: Opening?,
    navigationActive: Boolean,
    terminalWasOpen: Boolean,
): Boolean = route == Route.Home && opening?.isCreate != true && (navigationActive || terminalWasOpen)

/**
 * True when the terminal screen has nothing left to show and should return to the session list.
 * A live session whose view is momentarily null (such as while switching to the next session after
 * destroying one) keeps the terminal open until that session's view arrives.
 */
internal fun shouldLeaveTerminal(state: PocketState): Boolean {
    if (state.phase != Phase.Live) return false
    val active = state.activeSessionId ?: return true
    val view = state.view ?: return false
    return view.sessionId == active && view.focusedBlock() == null
}

/** Connection diagnostics: `adb logcat -s RexPocketConn`. */
internal const val CONN_TAG = "RexPocketConn"
