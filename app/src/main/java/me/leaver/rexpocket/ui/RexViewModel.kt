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
import me.leaver.rexpocket.core.AttentionLedger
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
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

// The app state: hosts, the tailnet node, and the one Rex connection the screens share.

/** What the session list is waiting on: one of its rows, or a session still being created. */
sealed interface Opening {
    val sessionId: String? get() = null

    /** A create is already at Rex, so nothing a caller does can take it back. */
    val isCreate: Boolean get() = this !is Existing

    data class Existing(override val sessionId: String, val windowId: String? = null) : Opening
    data class NewTab(override val sessionId: String) : Opening
    data object New : Opening

    // Once a create request has reached Rex, cancelling its caller cannot undo it.
    fun blocks(next: Opening, sameHost: Boolean = true): Boolean =
        isCreate || (sameHost && this == next)
}

/** One pane of the session the user opened, offered before the terminal appears. */
sealed interface Route {
    data object Home : Route
    data object Term : Route
}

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

    /**
     * How the open tailnet host is reached right now: direct, through a peer relay, or through a
     * DERP server. Null for a host on the phone's own network, and while it has not been measured.
     */
    private val _tailnetPath = MutableStateFlow<TailnetPath?>(null)
    val tailnetPath: StateFlow<TailnetPath?> = _tailnetPath
    private var pathJob: Job? = null

    private fun usesBuiltInTailscale(target: SavedHost?): Boolean =
        target != null && tailnetRoute(target.viaTailscale, tailscale.value.mode, tailscale.value.enabled) == TailnetRoute.BuiltIn

    /** Measures the path to the open host; a no-op unless that host goes through the built-in tailnet node. */
    fun probeTailnetPath() {
        val target = host?.takeIf(::usesBuiltInTailscale) ?: return
        pathJob?.cancel()
        pathJob = viewModelScope.launch {
            val path = withContext(Dispatchers.IO) { tailscaleBox.probePath(target.host) }
            _tailnetPath.value = path
            Diagnostics.event(CONN_TAG, "tailnet path to ${target.host}: $path")
        }
    }
    val route = MutableStateFlow<Route>(Route.Home)
    private val _pocket = MutableStateFlow(PocketState())
    val pocket: StateFlow<PocketState> = _pocket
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
    private var uploadJob: Job? = null
    private var uploadFile: File? = null
    private var uploadSession: String? = null
    private var uploadBlock: String? = null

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
    private val attention = AttentionLedger()
    var host: SavedHost? = null
        private set

    private var session: PocketSession? = null
    private var sshTunnel: SshTunnel? = null
    private var foreground = true
    private var sessionJob: Job? = null
    private var watch: Job? = null
    private var connectJob: Job? = null
    private var navigationJob: Job? = null
    private var tailnetJob: Job? = null
    private val _tailnetError = MutableStateFlow<String?>(null)
    val tailnetError: StateFlow<String?> = _tailnetError

    /** The session being opened or created from the list, shown as busy until it is on screen. */
    private val _opening = MutableStateFlow<Opening?>(null)
    val opening: StateFlow<Opening?> = _opening

    /** Becomes the connection's session once it exists, so a tap before that can wait for it. */
    private var sessionReady = CompletableDeferred<PocketSession>()

    /** Wi-Fi to mobile data and back: redial at once instead of waiting for the old socket to die. */
    private val network = NetworkWatcher(app) {
        viewModelScope.launch { session?.reconnectNow() }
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
                session?.setWatching(on)
                if (!on) Alerts.unwatch(app)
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
        val open = host
        if (on && open != null) Alerts.watch(getApplication(), open.label)
    }

    override fun onCleared() {
        network.stop()
        Alerts.unwatch(getApplication())
        // The pane goes back to the desktop's size; viewModelScope is already cancelled here.
        disconnectQuiet()
        tailscaleBox.stopAsync()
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
        val open = host
        if (open != null && open.viaTailscale && (changed || _pocket.value.problem?.trouble == Trouble.TailnetNotJoined)) {
            connect(open, resume = route.value == Route.Term)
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
        pathJob?.cancel()
        _tailnetPath.value = null
        tailscaleBox.stopAsync()
        val open = host
        if (open != null && open.viaTailscale && previous.mode != TailscaleMode.External) {
            connect(open, resume = route.value == Route.Term)
        }
    }

    /** Brings the node up for [settings]; the login it already has makes this a plain restart. */
    private fun startTailnet(settings: TailscaleSettings) {
        tailnetJob?.cancel()
        _tailnetError.value = null
        tailnetJob = viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { tailscaleBox.start(TailscaleConfig(authKey = "", hostname = settings.hostname)) }
                    .onFailure { _tailnetError.value = it.message ?: "Tailscale could not start" }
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
        pathJob?.cancel()
        _tailnetPath.value = null
        tailscaleBox.stopAsync()
    }

    fun saveHost(host: SavedHost) {
        store.upsert(host)
        hosts.value = store.list()
    }

    fun deleteHost(id: String) {
        store.delete(id)
        hosts.value = store.list()
    }

    /**
     * Remembers the SSH host key the person confirmed and connects again. An unknown key and a
     * changed one take the same path: the dialog says which it was before this is called.
     */
    fun trustSshHostKey(fingerprint: String) {
        val current = host ?: return
        if (!current.viaSsh || fingerprint.isBlank()) return
        val updated = current.copy(sshHostKey = fingerprint)
        saveHost(updated)
        host = updated
        Diagnostics.event(CONN_TAG, "ssh host key confirmed for ${current.host}")
        connect(updated, resume = store.terminalWasOpen())
    }

    /**
     * Connects and, when [resume] is set, goes back to the session and pane the app was showing
     * before the process died. A plain connect stops at the session list.
     */
    fun connect(target: SavedHost, resume: Boolean = false) {
        disconnectQuiet()
        host = target
        val previousSession = store.lastSession(target.id)
        store.setLastHost(target.id, terminalOpen = resume && previousSession != null)
        route.value = Route.Home
        val settings = store.tailscale()
        val endpoint = target.endpoint()
        val tailnet = tailnetRoute(target.viaTailscale, settings.mode, settings.enabled)
        if (tailnet == TailnetRoute.NeedsBuiltInJoin) {
            // The host is saved either way; in built-in mode there is no route until the node joins.
            Diagnostics.event(CONN_TAG, "${target.label}: the tailnet is not joined")
            _pocket.value = PocketState(
                phase = Phase.Failed,
                endpointLabel = endpoint.label(),
                problem = Problem(Trouble.TailnetNotJoined, null),
            )
            return
        }
        val useBuiltInTailscale = tailnet == TailnetRoute.BuiltIn
        Diagnostics.event(
            CONN_TAG,
            "connect ${endpoint.label()} tailnet=${if (target.viaTailscale) settings.mode.name.lowercase() else "off"} ssh=${target.viaSsh} plaintext=${target.plaintext} resume=$resume",
        )
        // Draw the list the host had last time straight away; the live one replaces it below.
        val cached = if (resume) emptyList() else store.cachedSessions(target.id)
        _pocket.value = PocketState(
            phase = Phase.Connecting,
            endpointLabel = endpoint.label(),
            sessions = cached,
        )
        if (Alerts.enabled.value) Alerts.watch(getApplication(), target.label)
        connectJob = viewModelScope.launch {
            // A host on the phone's own network (or routed through an external Tailscale app) is
            // dialed directly, and the built-in node stays as it is.
            // The built-in node has to be up before Rex is dialed, because the Rex connection
            // itself is what goes through it. Joining the tailnet takes a moment on the first connect.
            val socksPort = if (useBuiltInTailscale) {
                val port = try {
                    withContext(Dispatchers.IO) {
                        tailscaleBox.start(TailscaleConfig(authKey = "", hostname = settings.hostname))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // No session will arrive to wake a tap or a restore waiting on this connection.
                    cancelNavigation()
                    _pocket.value = PocketState(
                        phase = Phase.Failed,
                        endpointLabel = endpoint.label(),
                        problem = Problem(Trouble.Tailnet, e.message),
                    )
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
                ).also { sshTunnel = it }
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
            )
            session = s
            sessionReady.complete(s)
            s.setActive(foreground)
            s.setWatching(Alerts.enabled.value)
            sessionJob = s.start(viewModelScope, previousSession)
            watch = viewModelScope.launch { follow(s, target.id) }
        }
        // Register the navigation job while the host is still connecting, so a tap on the
        // home screen can cancel it even before the tailnet has supplied a session.
        if (resume && previousSession != null) {
            navigationJob = viewModelScope.launch {
                val s = sessionReady.await()
                s.state.first { it.phase == Phase.Live }
                resumeInto(s, previousSession)
            }
        }
    }

    /**
     * Everything that follows the connection's state, one flow per job: the screen shows every
     * state, and the store only hears about what changed. Ends with the connection.
     */
    private suspend fun follow(s: PocketSession, hostId: String) = coroutineScope {
        launch { s.state.collect { _pocket.value = it } }
        launch {
            s.state.mapNotNull { it.activeSessionId }.distinctUntilChanged()
                .collect { store.setLastSession(hostId, it) }
        }
        launch {
            s.state.map { it.sessions }.filter { it.isNotEmpty() }.distinctUntilChanged()
                .collect { store.setCachedSessions(hostId, it) }
        }
        // Only a pane that was on the terminal screen counts. Connecting already selects a session,
        // and its Rex focus must not replace the pane remembered for it.
        launch {
            combine(s.state, route) { st, r -> if (r == Route.Term) shownPane(st) else null }
                .filterNotNull().distinctUntilChanged()
                .collect { (sid, block) -> store.setLastPane(hostId, sid, block, s.state.value.sessions.map { it.id }) }
        }
        // A session that is no longer on Rex, or has no panes left after closing its last one,
        // leaves nothing to show: back to the list rather than an empty terminal.
        launch {
            s.state
                .map(::shouldLeaveTerminal)
                .distinctUntilChanged()
                .collect { leave ->
                    if (leave && route.value == Route.Term) showHome()
                }
        }
        // Measured once the connection is up, which is when Tailscale has had a chance to find a
        // direct path; earlier it would almost always report the DERP fallback it starts on.
        launch {
            s.state.first { it.phase == Phase.Live }
            delay(PATH_SETTLE_MS)
            probeTailnetPath()
        }
        if (BuildConfig.DEBUG) launch { logConnection(s) }
        launch { raiseAlerts(s, hostId) }
    }

    /**
     * Turns the panes' status into alerts. Every change is noted, so a request already on screen is
     * not news later; only one that arrives while the app is away is raised. An alert goes once its
     * pane stops waiting, or once the person opens that pane.
     */
    private suspend fun raiseAlerts(s: PocketSession, hostId: String) {
        val app = getApplication<Application>()
        combine(s.state, route) { st, r -> st to r }.collect { (st, r) ->
            val changes = attention.observe(st.blockStatus)
            changes.settled.forEach { Alerts.settle(app, it) }
            if (r == Route.Term && foreground) shownPane(st)?.let { (_, block) -> Alerts.settle(app, block) }
            if (foreground || !Alerts.enabled.value) return@collect
            for (block in changes.raised) alertFor(app, st, hostId, block)?.let { Alerts.raise(app, it) }
        }
    }

    private fun alertFor(app: Application, st: PocketState, hostId: String, block: String): Alert? {
        val record = st.blockStatus[block] ?: return null
        val view = st.views.values.firstOrNull { v -> v.allBlocks().any { it.id == block } } ?: return null
        val info = view.allBlocks().first { it.id == block }
        val name = paneTitle(info, record, st.programs[block])
        val state = statusWordRes(record)?.let { app.getString(it) } ?: app.getString(R.string.alerts_failed)
        val text = record.msg?.takeIf { it.isNotBlank() }?.let { "$state: $it" } ?: state
        return Alert(AlertTarget(hostId, view.sessionId, block), "$name · ${view.label}", text, host?.label.orEmpty())
    }

    /** Opens the pane an alert names, connecting to its host first when another one is open. */
    fun openAlert(target: AlertTarget) {
        val saved = store.find(target.hostId) ?: return
        cancelNavigation()
        // A connect already under way for this host is kept: restarting it would redial the tailnet.
        if (host?.id != saved.id || (session == null && connectJob?.isActive != true)) connect(saved)
        enterSession(Opening.Existing(target.sessionId)) { openSession(target.sessionId, target.blockId) }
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

    /** Reopens the remembered session on its remembered pane; stays on the list if it is gone. */
    private suspend fun resumeInto(s: PocketSession, sessionId: String) {
        if (s.state.value.sessions.none { it.id == sessionId }) {
            showHome()
            return
        }
        try {
            s.openSession(sessionId, rememberedPane(sessionId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A live connection's Retry does not replay a failed session.attach.
            s.note(e.toProblem())
            showHome()
            return
        }
        if (shouldLeaveTerminal(s.state.value)) showHome() else showTerminal()
    }

    private fun rememberedPane(sessionId: String): String? = host?.let { store.lastPane(it.id, sessionId) }

    /**
     * Opens a session on the pane the phone showed there last time, or, the first time and when
     * that pane is gone, on the one Rex has focused, which is where the desktop is. Only that one
     * pane is drawn; the tab bar and the pane strip move between the others.
     */
    fun openSession(id: String) = enterSession(Opening.Existing(id)) { openSession(id, rememberedPane(id)) }

    /**
     * Opens a session on [target] from the home list, connecting to that host first when it is not
     * the one on screen. The row and the terminal both say *Opening* while it waits.
     */
    fun openSessionOn(target: SavedHost, id: String) {
        enterSession(Opening.Existing(id), target) { openSession(id, rememberedPane(id)) }
    }

    /** Makes a session on [target], connecting to it first when it is not the host on screen. */
    fun createSessionOn(target: SavedHost) {
        createSession(target = target)
    }

    /** Opens one tab of [target]'s session, connecting to the host first when it is not on screen. */
    fun openTabOn(target: SavedHost, sessionId: String, windowId: String) {
        // One open on the chosen tab, rather than opening the session and then switching tabs: each
        // step is a round trip, and the second one used to flash the session's other tab first.
        enterSession(Opening.Existing(sessionId, windowId), target) { openSession(sessionId, rememberedPane(sessionId), windowId) }
    }

    /** Adds a tab to [target]'s session and shows it; connects to the host first when needed. */
    fun newTabOn(target: SavedHost, sessionId: String) {
        enterSession(Opening.NewTab(sessionId), target) {
            openSession(sessionId, rememberedPane(sessionId))
            newWindow()
        }
    }

    /** The sessions this host had last time, for a host that is not the one on screen. */
    fun cachedSessions(hostId: String): List<ListedSession> = store.cachedSessions(hostId)

    /** Creates a shell session and shows it once Rex has made it. */
    fun createSession(label: String? = null, target: SavedHost? = host) =
        enterSession(Opening.New, target) { createShell(label) }

    /**
     * Runs [open] once the connection is up, then shows the terminal. A tap on the list from the
     * cache, or while the tailnet is still coming up, waits for the connection instead of being
     * dropped; the terminal only appears for the session that was asked for.
     */
    private fun enterSession(what: Opening, target: SavedHost? = host, open: suspend PocketSession.() -> Unit) {
        if (BuildConfig.DEBUG) Log.i(CONN_TAG, "open $what (busy=${_opening.value}, phase=${_pocket.value.phase})")
        val sameHost = target?.id == host?.id
        if (_opening.value?.blocks(what, sameHost) == true) return
        if (target != null && !sameHost) connect(target)
        // Without a host there is no connection to wait for; a host that cannot be dialed at all
        // (a tailnet host with no joined node) fails before one exists. Waiting would leave the row
        // saying *Opening* forever.
        if (host == null || _pocket.value.phase == Phase.Failed) return
        navigationJob?.cancel()
        val waiting = sessionReady
        _opening.value = what
        val tappedAt = SystemClock.elapsedRealtime()
        navigationJob = viewModelScope.launch {
            try {
                val s = waiting.await()
                s.awaitReady()
                s.open()
                if (BuildConfig.DEBUG) Log.i(CONN_TAG, "opened $what after ${SystemClock.elapsedRealtime() - tappedAt}ms")
                if (session === s) showTerminal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.i(CONN_TAG, "open $what failed: ${e.javaClass.simpleName}: ${e.message}")
                // A failed open from the list leaves the terminal closed; a later start must not
                // try to resume the session this tap never reached. A cancelled open belongs to an
                // older host, whose flag the connect that replaced it already set.
                if (isActive && route.value == Route.Home) store.setLastHost(host?.id, terminalOpen = false)
                session?.note(e.toProblem())
            } finally {
                // A cancelled open can finish after another tap on the same row.
                if (isActive) _opening.value = null
            }
        }
    }

    /**
     * After the process is killed in the background, reopen the host and session that were on
     * screen. The Rex server keeps the session, so this is a reconnect rather than a new one.
     */
    fun restore() {
        // A phone that has joined a tailnet keeps the built-in node up: the Tailscale row is the
        // honest answer to "am I in the tailnet", and a tailnet host can then be dialed at once.
        if (tailscale.value.mode == TailscaleMode.BuiltIn && tailscale.value.enabled) startTailnet(tailscale.value)
        if (host != null) return
        val target = store.lastHost()?.let { store.find(it) } ?: return
        connect(target, resume = store.terminalWasOpen())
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
    fun watchPane(blockId: String): Flow<TerminalFeed> = session?.watchPane(blockId) ?: emptyFlow()

    fun retryNow() {
        Diagnostics.event(CONN_TAG, "retry asked for")
        val open = host
        val finished = sessionJob?.isCompleted ?: true
        // A connection stopped by a wrong key or an unconfirmed host key has no loop left to wake.
        // The retry starts a new one from the host as it is saved now, after an edit.
        if (open != null && finished) {
            connect(hosts.value.firstOrNull { it.id == open.id } ?: open, resume = store.terminalWasOpen())
            return
        }
        session?.retryNow()
    }

    fun dismissNotice(id: Long) {
        session?.dismissNotice(id)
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
        val builtInTailnet = usesBuiltInTailscale(host)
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
        session?.setActive(visible)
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
                            append(if (known.id == open?.id) " · connected" else "")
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
            tailnetPath.value?.let { add(ReportedFact("tailnet path", it.toString())) }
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

    fun disconnect() {
        Diagnostics.event(CONN_TAG, "disconnect")
        disconnectQuiet()
        Alerts.unwatch(getApplication())
        // The next tap on the host connects again; a host that is only on screen is not "on".
        host = null
        showHome()
    }

    /** Back from the terminal: the host list stays connected so its live sessions are still there. */
    fun showHome() {
        cancelNavigation()
        store.setLastHost(host?.id, terminalOpen = false)
        route.value = Route.Home
    }

    /** Browsing the home pane on a wide screen leaves the adjacent terminal open. */
    fun browseHome() {
        if (shouldCancelOnBrowse(route.value, _opening.value, navigationJob?.isActive == true, store.terminalWasOpen())) {
            showHome()
        }
    }

    private fun showTerminal() {
        store.setLastHost(host?.id, terminalOpen = true)
        route.value = Route.Term
    }

    private fun cancelNavigation() {
        navigationJob?.cancel()
        navigationJob = null
        _opening.value = null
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
    fun attachUpload(uri: Uri) {
        val s = session ?: return
        if (_upload.value?.running == true) return
        // The pane on screen now is the one the file is for, even if staging or the picker outlives it.
        val sessionId = _pocket.value.activeSessionId ?: return
        val blockId = _pocket.value.view?.focusedBlock()?.id ?: return
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "file"
        uploadJob?.cancel()
        // A failure or an earlier sent file is done with; its staged copy goes too.
        clearUpload()
        _upload.value = UploadStatus(name, UploadPhase.Preparing)
        uploadJob = viewModelScope.launch {
            val staged = try {
                stageUpload(getApplication(), uri)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _upload.value = UploadStatus(name, UploadPhase.Failed, error = e.message ?: "Could not read this file")
                return@launch
            }
            uploadFile = staged.file
            runUpload(s, staged.file, staged.name, sessionId, blockId)
        }
    }

    /** Sends again after a failure that did not reach the half-close; never after an uncertain one. */
    fun retryUpload() {
        val s = session ?: return
        val file = uploadFile ?: return
        val name = _upload.value?.name ?: return
        if (_upload.value?.phase != UploadPhase.Failed) return
        if (_upload.value?.retryable != true) return
        val sessionId = uploadSession ?: return
        val blockId = uploadBlock ?: return
        uploadJob = viewModelScope.launch { runUpload(s, file, name, sessionId, blockId) }
    }

    /** Stops the upload. Past the half-close Rex may already have the file, so that is unsure. */
    fun cancelUpload() {
        val current = _upload.value ?: return
        if (!current.running) {
            clearUpload()
            return
        }
        uploadJob?.cancel()
        uploadJob = null
        if (current.phase == UploadPhase.Finishing) {
            _upload.value = current.copy(phase = UploadPhase.Uncertain)
        } else {
            clearUpload()
        }
    }

    fun dismissUpload() {
        if (_upload.value?.running == true) cancelUpload() else clearUpload()
    }

    private suspend fun runUpload(
        s: PocketSession,
        file: File,
        name: String,
        sessionId: String,
        blockId: String,
    ) {
        uploadSession = sessionId
        uploadBlock = blockId
        _upload.value = UploadStatus(name, UploadPhase.Preparing)
        try {
            s.upload(file, name, sessionId, blockId).collect { progress ->
                _upload.value = UploadStatus(name, progress.phase, progress.sent, progress.total, progress.error, retryable = true)
                if (progress.phase == UploadPhase.Done) {
                    delay(UPLOAD_DONE_MS)
                    if (_upload.value?.phase == UploadPhase.Done) clearUpload()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _upload.value = UploadStatus(name, UploadPhase.Failed, error = e.message ?: "Upload failed", retryable = uploadFile != null)
        }
    }

    private fun clearUpload() {
        val file = uploadFile
        uploadFile = null
        uploadJob = null
        uploadSession = null
        uploadBlock = null
        _upload.value = null
        if (file != null) teardown.launch(Dispatchers.IO) { file.delete() }
    }

    fun act(block: suspend PocketSession.() -> Unit) {
        val s = session ?: return
        viewModelScope.launch {
            try {
                s.block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                s.note(e.toProblem())
            }
        }
    }

    private fun disconnectQuiet() {
        connectJob?.cancel()
        connectJob = null
        pathJob?.cancel()
        _tailnetPath.value = null
        // A tap waiting for the old connection must not open anything on the next one.
        sessionReady.cancel()
        sessionReady = CompletableDeferred()
        cancelNavigation()
        watch?.cancel()
        watch = null
        uploadJob?.cancel()
        clearUpload()
        val closing = session
        val tunnel = sshTunnel
        session = null
        sshTunnel = null
        sessionJob?.cancel()
        _pocket.value = PocketState()
        // The teardown waits for a disown round trip; leaving the screen must not wait with it, and it
        // must still run when the view model itself is going away, so it is not on viewModelScope.
        // The SSH session closes after that round trip, which may still need it.
        if (closing != null) {
            teardown.launch {
                runCatching { closing.stop() }
                tunnel?.close()
            }
        } else {
            tunnel?.close()
        }
    }
}

private fun SavedHost.endpoint(): Endpoint = Endpoint(host, port, plaintext, sshUser = sshUser.takeIf { it.isNotBlank() })

/**
 * Runs a session's teardown after whatever started it is gone. The disown it waits for is one
 * round trip with a time limit, so nothing here outlives the process by more than that.
 */
private val teardown = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
 * Whether a browse gesture on the home pane may cancel the work it finds there. An open of an
 * existing session can be dropped; a create has reached Rex and cannot be undone, so cancelling it
 * would only let the same tap start a duplicate.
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
