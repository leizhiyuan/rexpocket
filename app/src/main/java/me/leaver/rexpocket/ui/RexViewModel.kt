package me.leaver.rexpocket.ui

import android.app.Application
import android.net.Uri
import android.util.Log
import me.leaver.rexpocket.BuildConfig
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import me.leaver.rexpocket.core.ClientInfo
import me.leaver.rexpocket.data.CtrlCKey
import me.leaver.rexpocket.core.Endpoint
import me.leaver.rexpocket.core.FileUpload
import me.leaver.rexpocket.R
import me.leaver.rexpocket.alerts.Alert
import me.leaver.rexpocket.alerts.AlertTarget
import me.leaver.rexpocket.alerts.Alerts
import me.leaver.rexpocket.alerts.BackgroundHoldController
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketSession
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.Problem
import me.leaver.rexpocket.core.PromptReply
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
import me.leaver.rexpocket.data.CachedHome
import me.leaver.rexpocket.data.ClipboardReadPolicy
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.KeepConnected
import me.leaver.rexpocket.data.KeyboardInputMode
import me.leaver.rexpocket.data.TerminalThemePreset
import me.leaver.rexpocket.data.HostStore
import me.leaver.rexpocket.data.SavedHost
import me.leaver.rexpocket.data.TailscaleSettings
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.net.NetworkWatcher
import me.leaver.rexpocket.net.TailscaleBox
import me.leaver.rexpocket.net.TailscaleConfig
import me.leaver.rexpocket.net.TailscaleStatus
import me.leaver.rexpocket.terminal.ClipboardReadDecision
import me.leaver.rexpocket.terminal.ClipboardReadGate
import me.leaver.rexpocket.terminal.ClipboardReadScope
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
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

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

/** Pending confirmation shown when a remote program asks to read the device clipboard. */
data class ClipboardReadPrompt(val scope: ClipboardReadScope, val label: String)

data class TerminalUi(
    val route: Route = Route.Home,
    val hostId: String? = null,
    val epoch: Long = 0,
    val pocket: PocketState = PocketState(),
    val pane: Pair<String, String>? = null,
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
    /** The settings the running node was started for; null while it is stopped or being replaced. */
    private val tailnetStarted = MutableStateFlow<TailscaleSettings?>(null)

    /** The node's status while it runs for the current settings, so a replaced node's login link never shows. */
    val tailscaleStatus: StateFlow<TailscaleStatus> =
        combine(tailscaleBox.status, tailscale, tailnetStarted) { status, settings, started ->
            if (settings.mode == TailscaleMode.BuiltIn && settings.enabled && started == settings) status
            else TailscaleStatus()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, TailscaleStatus())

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
    private val terminalStreamActive = MutableStateFlow(true)
    private val backgroundHold = BackgroundHoldController.forContext(app, viewModelScope) {
        Diagnostics.event(CONN_TAG, it)
    }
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
        _terminalUi.value = TerminalUi(route.value, _selectedHostId.value, _terminalEpoch.value, _pocket.value, displayedPane)
    }
    val fontScale = MutableStateFlow(store.fontScale())
    private val fontController = TerminalFontController(app, store, viewModelScope)
    val terminalTypeface = fontController.terminalTypeface
    internal val terminalFont = fontController.terminalFont

    internal fun clearTerminalFontError() = fontController.clearError()
    internal fun selectTerminalFont(id: String) = fontController.select(id)
    internal fun importTerminalFont(uri: Uri) = fontController.import(uri)
    internal fun removeTerminalFont(id: String) = fontController.remove(id)

    /** The file going to the shown pane right now, if any: the terminal shows it in a pill. */
    private val uploadController = UploadController(
        app = app,
        scope = viewModelScope,
        teardown = teardown,
        isCurrentTerminal = ::isCurrentTerminal,
        isCurrentTarget = ::isCurrentTarget,
        currentHostId = { _selectedHostId.value },
        currentSession = { session },
        currentDisplayedPane = { displayedPane },
    )
    val upload: StateFlow<UploadStatus?> = uploadController.upload

    /** Background alerts: on, the app stays connected while it is away and says when a program needs you. */
    val alerts: StateFlow<Boolean> = Alerts.enabled.also { it.value = store.alerts() }

    /** Opt-in: also raise a background alert when an actively working pane enters done or idle. */
    val alertOnFinished = MutableStateFlow(store.alertOnFinished())
    val keepConnected = MutableStateFlow(store.keepConnected())

    fun setKeepConnected(value: KeepConnected) {
        store.setKeepConnected(value)
        keepConnected.value = value
    }

    val designMode = MutableStateFlow(store.designMode())

    fun setDesignMode(mode: DesignMode) {
        store.setDesignMode(mode)
        designMode.value = mode
    }

    val terminalThemePreset = MutableStateFlow(store.terminalThemePreset())

    fun setTerminalThemePreset(preset: TerminalThemePreset) {
        store.setTerminalThemePreset(preset)
        terminalThemePreset.value = preset
    }

    val clipboardReadPolicy = MutableStateFlow(store.clipboardReadPolicy())
    private val clipboardReadGate = ClipboardReadGate()
    private val _clipboardReadPrompt = MutableStateFlow<ClipboardReadPrompt?>(null)
    val clipboardReadPrompt: StateFlow<ClipboardReadPrompt?> = _clipboardReadPrompt

    fun setClipboardReadPolicy(policy: ClipboardReadPolicy) {
        store.setClipboardReadPolicy(policy)
        clipboardReadPolicy.value = policy
        clipboardReadGate.clearAll()
        _clipboardReadPrompt.value = null
    }

    /** Evaluates an OSC 52 / 5522 clipboard read request; safe to call from the emulator worker thread. */
    fun requestClipboardRead(hostId: String, sessionId: String, label: String): Boolean {
        val scope = ClipboardReadScope(hostId, sessionId)
        return when (clipboardReadGate.evaluate(scope, clipboardReadPolicy.value)) {
            ClipboardReadDecision.Allow -> true
            ClipboardReadDecision.Deny -> false
            ClipboardReadDecision.Prompt -> {
                _clipboardReadPrompt.value = ClipboardReadPrompt(scope, label)
                false
            }
        }
    }

    fun allowClipboardReadForSession(scope: ClipboardReadScope) {
        clipboardReadGate.allowForSession(scope)
        if (_clipboardReadPrompt.value?.scope == scope) _clipboardReadPrompt.value = null
    }

    fun denyClipboardReadForSession(scope: ClipboardReadScope) {
        clipboardReadGate.denyForSession(scope)
        if (_clipboardReadPrompt.value?.scope == scope) _clipboardReadPrompt.value = null
    }

    /** True when the key bar is kept on screen with a keyboard attached, which is not the default. */
    val keyBar = MutableStateFlow(store.keyBarAlways())
    val voiceTyping = MutableStateFlow(store.voiceTyping())
    val keyboardInputMode = MutableStateFlow(store.keyboardInputMode())
    val keyBarShift = MutableStateFlow(store.keyBarShift())
    val keyBarAlt = MutableStateFlow(store.keyBarAlt())
    val keyBarCtrlC = MutableStateFlow(store.keyBarCtrlC())
    val keyboardDoubleTap = MutableStateFlow(store.keyboardDoubleTap())
    val sidebarHidden = MutableStateFlow(store.sidebarHidden())
    private var foreground = true
    private var tailnetJob: Job? = null
    private val tailnetMutex = Mutex()
    private var networkJob: Job? = null
    private val _tailnetError = MutableStateFlow<String?>(null)
    val tailnetError: StateFlow<String?> = _tailnetError

    /** The session being opened or created from the list, shown as busy until it is on screen. */
    private val _opening = MutableStateFlow<Opening?>(null)
    val opening: StateFlow<Opening?> = _opening

    /** Sessions currently running a destructive Home action (hostId to sessionId). */
    private val _busySessions = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    val busySessions: StateFlow<Set<Pair<String, String>>> = _busySessions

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
        fontController.restore()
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

    fun setVoiceTyping(on: Boolean) {
        store.setVoiceTyping(on)
        voiceTyping.value = on
    }

    fun setKeyboardInputMode(mode: KeyboardInputMode) {
        store.setKeyboardInputMode(mode)
        keyboardInputMode.value = mode
    }

    fun setKeyBarShift(on: Boolean) {
        store.setKeyBarShift(on)
        keyBarShift.value = on
    }

    fun setKeyBarAlt(on: Boolean) {
        store.setKeyBarAlt(on)
        keyBarAlt.value = on
    }

    fun setKeyBarCtrlC(choice: CtrlCKey) {
        store.setKeyBarCtrlC(choice)
        keyBarCtrlC.value = choice
    }

    fun setKeyboardDoubleTap(enabled: Boolean) {
        store.setKeyboardDoubleTap(enabled)
        keyboardDoubleTap.value = enabled
    }

    fun setSidebarHidden(hidden: Boolean) {
        store.setSidebarHidden(hidden)
        sidebarHidden.value = hidden
    }

    fun resizeTerminalOnKeyboard(hostId: String, sessionId: String, paneId: String): Boolean =
        store.resizeTerminalOnKeyboard(hostId, sessionId, paneId)

    fun setResizeTerminalOnKeyboard(hostId: String, sessionId: String, paneId: String, enabled: Boolean) {
        store.setResizeTerminalOnKeyboard(hostId, sessionId, paneId, enabled)
    }

    fun setAlerts(on: Boolean) {
        Alerts.enabled.value = on
        if (on) updateWatchNotification()
    }

    fun setAlertOnFinished(on: Boolean) {
        store.setAlertOnFinished(on)
        alertOnFinished.value = on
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
    fun joinTailnet(hostname: String, controlUrl: String) {
        Diagnostics.event(CONN_TAG, "joining the tailnet as ${hostname.trim().ifBlank { "default" }}")
        val previous = tailscale.value
        store.setTailscale(TailscaleSettings(
            mode = TailscaleMode.BuiltIn, enabled = true, hostname = hostname.trim(), controlUrl = controlUrl,
        ))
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
        store.setTailscale(previous.copy(mode = TailscaleMode.External, enabled = false))
        tailscale.value = store.tailscale()
        tailnetJob?.cancel()
        _tailnetError.value = null
        if (previous.mode != TailscaleMode.External) reconnectTailnetHosts()
        stopTailnet(tailscale.value)
    }

    /** Brings the node up for [settings]; the login it already has makes this a plain restart. */
    private fun startTailnet(settings: TailscaleSettings) {
        tailnetJob?.cancel()
        if (tailnetStarted.value != settings) tailnetStarted.value = null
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
        if (tailnetStarted.value != settings) tailnetStarted.value = null
        val port = withContext(Dispatchers.IO) {
            tailscaleBox.start(TailscaleConfig(authKey = "", hostname = settings.hostname, controlUrl = settings.controlUrl))
        }
        if (tailscale.value != settings) throw CancellationException("Tailnet settings changed")
        tailnetStarted.value = settings
        port
    }

    private fun stopTailnet(settings: TailscaleSettings) {
        tailnetJob?.cancel()
        tailnetStarted.value = null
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
        store.setTailscale(tailscale.value.copy(mode = TailscaleMode.BuiltIn, enabled = false))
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
        val cached = store.cachedHome(target.id).sessions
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
            // What `rex client ls` shows for this phone: the build's own version, never a constant.
            val clientInfo = ClientInfo(version = BuildConfig.VERSION_NAME)
            val s = PocketSession(
                endpoint,
                httpFactory = httpFactory,
                // The SSH client also carries the transport's own reason for a failure OkHttp hides.
                clientFactory = {
                    if (ssh != null) RexClient.forSsh(ssh, client = clientInfo)
                    else RexClient(httpFactory(), client = clientInfo)
                },
                // Uploads reserve a file on their own revision-11 connection, over the same route.
                uploadClientFactory = {
                    if (ssh != null) RexClient.forSsh(ssh, apiRevision = FileUpload.API_REVISION, client = clientInfo)
                    else RexClient(httpFactory(), apiRevision = FileUpload.API_REVISION, client = clientInfo)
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
            s.state.filter { it.phase == Phase.Live }
                .distinctUntilChanged { a, b ->
                    a.sessions == b.sessions && a.views == b.views && a.viewsRefreshed == b.viewsRefreshed
                }
                .map { store.cachedHome(hostId).refreshed(it) }
                .distinctUntilChanged()
                .collect { store.setCachedHome(hostId, it) }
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
        combine(s.state, _terminalUi, foregroundState, alertOnFinished) { st, terminal, visible, onFinished ->
            AlertEvaluation(st, terminal, visible, onFinished)
        }.collect { (st, terminal, visible, onFinished) ->
            if (!connections.isCurrent(c)) return@collect
            if (st.phase != Phase.Live) {
                // The last notification is not a current status while this host is offline.
                Alerts.clearHost(app, hostId)
                return@collect
            }
            val known = st.views.values.flatMap { it.allBlocks() }.map { it.id }.toSet()
            val completeViews = st.sessions.all { it.id in st.views }
            val absent = st.statusKnown + if (completeViews) c.attention.pendingBlocks() - known else emptySet()
            val changes = c.attention.observe(
                st.blockStatus.filterKeys { it in known },
                absent,
                alertOnFinished = onFinished,
            )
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

    fun openTab(epoch: Long, sessionId: String, windowId: String) {
        if (isCurrentTerminal(epoch)) host?.let { openTabOn(it, sessionId, windowId) }
    }

    fun newTab(epoch: Long, sessionId: String) {
        if (isCurrentTerminal(epoch)) host?.let { newTabOn(it, sessionId) }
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

    internal fun cachedHome(hostId: String): CachedHome = store.cachedHome(hostId)

    private fun enterSession(
        target: SavedHost,
        what: Opening,
        resume: Boolean = false,
        open: suspend PocketSession.() -> Unit,
    ) {
        if (_opening.value?.blocks(what) == true) return
        if (what.sessionId != null && (target.id to what.sessionId) in _busySessions.value) return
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
            combine(terminalStreamActive, s.state) { keepStream, st ->
                keepStream && st.phase == Phase.Live && shownPane(st) == pane
            }.distinctUntilChanged().collectLatest { ready ->
                if (!ready || !isCurrentTarget(epoch, target) || selectedConnection !== c) return@collectLatest
                val job = terminalCoordinator.startStream(release = { s.deactivateTerminal() }) stream@{
                    if (!isCurrentTarget(epoch, target) || selectedConnection !== c || !terminalStreamActive.value ||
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
    fun setForeground(visible: Boolean, finishing: Boolean = false) {
        val returning = visible && !foreground
        val leaving = !visible && foreground
        foreground = visible
        val builtInTailnet = connections.values.any { usesBuiltInTailscale(it.target) }
        if (leaving && builtInTailnet) tailscaleBox.leave()
        if (returning) {
            backgroundHold.cancel()
            terminalStreamActive.value = true
            if (pocket.value.phase == Phase.Live) {
                returnedAt = 0L
                lastReturn = "already live on return"
            } else {
                returnedAt = SystemClock.elapsedRealtime()
            }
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
            val hasOpenTerminal = route.value == Route.Term
            if (hasOpenTerminal) opening?.cancel() else queueTerminalCleanup(opening)
            val hasConnection = connections.values.any {
                it.state.phase == Phase.Live || it.state.phase == Phase.Reconnecting
            }
            // The service protects all host links, even from Home or if the selected pane closes.
            backgroundHold.start(
                minutes = keepConnected.value.minutes,
                hasConnection = hasConnection,
                hasOpenTerminal = hasOpenTerminal,
                finishing = finishing,
            ) {
                if (!foreground && route.value == Route.Term) {
                    terminalStreamActive.value = false
                    queueTerminalCleanup()
                }
            }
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

    private fun diagnosticInputs(): DiagnosticInputs = buildDiagnosticInputs(
        state = pocket.value,
        open = host,
        route = route.value,
        hosts = hosts.value,
        hostStates = hostStates.value,
        tailscale = tailscale.value,
        tailnetError = tailnetError.value,
        tailscaleStatus = tailscaleStatus.value,
        tailnetPaths = tailnetPaths.value,
        alerts = alerts.value,
        foreground = foreground,
        lastReturn = lastReturn,
        fontScale = fontScale.value,
        upload = upload.value,
    )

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
    fun attachUpload(epoch: Long, target: TerminalTarget?, uri: Uri) = uploadController.attach(epoch, target, uri)

    /** Sends again only to the original pane, and never after an uncertain half-close. */
    fun retryUpload(epoch: Long, target: TerminalTarget?) = uploadController.retry(epoch, target)

    /** Cancel the captured attempt; late progress or failure must not write into a replacement. */
    fun cancelUpload(epoch: Long, target: TerminalTarget?) = uploadController.cancel(epoch, target)

    fun dismissUpload(epoch: Long, target: TerminalTarget?) = uploadController.dismiss(epoch, target)

    private fun clearUpload() = uploadController.clear()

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

    fun renameSessionOn(hostId: String, sessionId: String, label: String) =
        actOnSession(hostId, sessionId, exclusive = false) { renameSession(label, sessionId) }

    fun endEmptySession(hostId: String, sessionId: String) =
        actOnSession(hostId, sessionId, exclusive = true) { destroyEmptySession(sessionId) }

    // A Home action can target any connected host, including one with no open terminal.
    private fun actOnSession(
        hostId: String,
        sessionId: String,
        exclusive: Boolean,
        action: suspend PocketSession.() -> Unit,
    ) {
        val s = connections[hostId]?.session ?: return
        val key = hostId to sessionId
        if (!foreground || !s.state.value.hasFreshView(sessionId)) return
        if (key in _busySessions.value) return
        if (exclusive) {
            if (_opening.value?.let { it.hostId == hostId && it.sessionId == sessionId } == true) return
            _busySessions.update { it + key }
        }
        viewModelScope.launch {
            try {
                s.action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                s.note(e.toProblem())
            } finally {
                if (exclusive) _busySessions.update { it - key }
            }
        }
    }

    /** Answers an open `rex.ui` prompt on [hostId] without being tied to a single terminal pane. */
    fun replyPrompt(hostId: String, callId: String, reply: PromptReply) {
        val s = connections[hostId]?.session ?: return
        viewModelScope.launch {
            try {
                s.replyPrompt(callId, reply)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                s.note(e.toProblem())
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
        clipboardReadGate.clearHost(hostId)
        if (_clipboardReadPrompt.value?.scope?.hostId == hostId) _clipboardReadPrompt.value = null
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

/** How long a connection waits for the tailnet node to come up before dialing anyway. */
internal const val NODE_READY_MS = 30_000L

/** How long a running node may take to list the host as a peer before it is dialed anyway. */
private const val PEER_READY_MS = 10_000L

/** What a failure says in the report: its kind, then whatever the exception carried. */
internal fun Problem.describe(): String = trouble.toString() + (detail?.let { ": $it" } ?: "")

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

private data class AlertEvaluation(
    val state: PocketState,
    val terminal: TerminalUi,
    val visible: Boolean,
    val alertOnFinished: Boolean,
)

/** Connection diagnostics: `adb logcat -s RexPocketConn`. */
internal const val CONN_TAG = "RexPocketConn"
