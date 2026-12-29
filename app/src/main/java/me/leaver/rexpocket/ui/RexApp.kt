package me.leaver.rexpocket.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.core.content.ContextCompat
import me.leaver.rexpocket.alerts.Alerts
import me.leaver.rexpocket.diagnostics.Diagnostics
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.Trouble
import me.leaver.rexpocket.data.ClipboardReadPolicy
import me.leaver.rexpocket.data.SavedHost
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import me.leaver.rexpocket.update.InstallResult
import me.leaver.rexpocket.update.UpdateState

// The app root: lays the list and the pane out for the window in hand, and hosts the dialogs that
// float over both.

/** How long the shown pane's place in its tab stays up after a switch: long enough to read at a glance. */
private const val PANE_HINT_MS = 1600L

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun RexPocketApp(model: RexViewModel) {
    val terminal by model.terminalUi.collectAsState()
    val route = terminal.route
    val pocket = terminal.pocket
    val selectedHostId = terminal.hostId
    val terminalEpoch = terminal.epoch
    val hosts by model.hosts.collectAsState()
    val hostStates by model.hostStates.collectAsState()
    val font by model.fontScale.collectAsState()
    val terminalTypeface by model.terminalTypeface.collectAsState()
    val terminalFont by model.terminalFont.collectAsState()
    var fontSettingsOpen by rememberSaveable { mutableStateOf(false) }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importTerminalFont(uri)
    }
    val tailscale by model.tailscale.collectAsState()
    val tailscaleStatus by model.tailscaleStatus.collectAsState()
    val tailnetError by model.tailnetError.collectAsState()
    val opening by model.opening.collectAsState()
    val busySessions by model.busySessions.collectAsState()
    val tailnetPaths by model.tailnetPaths.collectAsState()
    val alerts by model.alerts.collectAsState()
    val keepConnected by model.keepConnected.collectAsState()
    val alertOnFinished by model.alertOnFinished.collectAsState()
    val designMode by model.designMode.collectAsState()
    val terminalThemePreset by model.terminalThemePreset.collectAsState()
    val clipboardReadPolicy by model.clipboardReadPolicy.collectAsState()
    val clipboardReadPrompt by model.clipboardReadPrompt.collectAsState()
    val voiceTyping by model.voiceTyping.collectAsState()
    val keyboardInputMode by model.keyboardInputMode.collectAsState()
    val keyBarShift by model.keyBarShift.collectAsState()
    val keyBarAlt by model.keyBarAlt.collectAsState()
    val keyBarCtrlC by model.keyBarCtrlC.collectAsState()
    val keyboardDoubleTap by model.keyboardDoubleTap.collectAsState()
    val sidebarHidden by model.sidebarHidden.collectAsState()
    val keyBar by model.keyBar.collectAsState()
    val upload by model.upload.collectAsState()
    val update by model.update.collectAsState()
    val updateChannel by model.updateChannel.collectAsState()
    val context = LocalContext.current
    var tailscaleOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var creatingHost by remember { mutableStateOf(false) }
    var editingHost by remember { mutableStateOf<SavedHost?>(null) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(Diagnostics.capture(context) != null) }
    var reportPreview by remember { mutableStateOf<String?>(null) }
    var batteryUnrestricted by remember { mutableStateOf(Alerts.batteryUnrestricted(context)) }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.setAlerts(true) else toast(context, context.getString(R.string.alerts_blocked))
    }
    val toggleAlerts = {
        when {
            alerts -> model.setAlerts(false)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            !Alerts.allowed(context) -> toast(context, context.getString(R.string.alerts_blocked))
            else -> model.setAlerts(true)
        }
    }
    // Each offer is shown once per app run; the settings row still has it afterwards.
    var offeredOnce by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(Unit) { model.restore() }
    // Once a day: look for a newer build and say so. Nothing is downloaded until it is asked for.
    LaunchedEffect(Unit) { model.checkForUpdates() }

    // The settings row and the offer do the same next thing: download what was found, install what
    // was downloaded, or ask again. Nothing here runs on its own.
    val install = {
        if (model.installUpdate() == InstallResult.NeedsPermission) {
            toast(context, context.getString(R.string.update_allow_install))
        }
    }
    val updateTapped: (UpdateState) -> Unit = { state ->
        when (state) {
            is UpdateState.Available -> model.downloadUpdate()
            is UpdateState.Ready -> install()
            is UpdateState.Downloading -> Unit
            else -> model.checkForUpdates(force = true)
        }
    }
    LifecycleStartEffect(model) {
        model.setForeground(true)
        onStopOrDispose { model.setForeground(false, finishing = context.findActivity()?.isFinishing == true) }
    }
    LifecycleResumeEffect(context) {
        batteryUnrestricted = Alerts.batteryUnrestricted(context)
        onPauseOrDispose { }
    }
    // A node that still needs a login can only say so through the link it prints, so take the
    // user straight to it instead of leaving a URL to copy.
    val authUrl = tailscaleStatus.authUrl
    LaunchedEffect(authUrl) {
        if (authUrl.isBlank()) return@LaunchedEffect
        openLink(context, authUrl)
    }
    RexTheme(designMode, terminalThemePreset) {
        Box(Modifier.fillMaxSize().background(Colors.bg)) {
            val window = windowSize()
            // A tablet or a desk window keeps the list beside the pane: a session or a tab is
            // switched without leaving the terminal it was showing. With nothing open, the pane
            // side says so and waits for a pick.
            // Keep the list's saveable state while a compact window shows only the terminal.
            val homeState = rememberSaveableStateHolder()
            var sidebarSearchOpen by remember { mutableStateOf(false) }
            var termChromeHidden by remember { mutableStateOf(false) }
            val home: @Composable (Boolean, Boolean) -> Unit = { detail, reserveSidebarToggle ->
                homeState.SaveableStateProvider("home") {
                    HomeScreen(
                        detail = detail,
                        reserveSidebarToggle = reserveSidebarToggle,
                        onSearchOpenChanged = { sidebarSearchOpen = it },
                        hosts = hosts,
                        selectedHostId = selectedHostId,
                        hostStates = hostStates,
                        tailnetPaths = tailnetPaths,
                        opening = opening,
                        busySessions = busySessions,
                        cachedHome = model::cachedHome,
                        onBrowse = model::browseHome,
                        onConnect = { model.connect(it) },
                        onOpenSession = model::openSessionOn,
                        onOpenTab = model::openTabOn,
                        onNewSession = model::createSessionOn,
                        onNewTab = model::newTabOn,
                        onRenameSession = model::renameSessionOn,
                        onEndEmptySession = model::endEmptySession,
                        onDisconnect = model::disconnect,
                        onRetry = model::retryNow,
                        onProbePath = model::probeTailnetPath,
                        onDismissHostNotice = model::dismissHostNotice,
                        onAddHost = { creatingHost = true },
                        onEditHost = { editingHost = it },
                        onOpenSettings = { settingsOpen = true },
                    )
                }
            }
            val term: @Composable (Boolean, Boolean, Boolean, (() -> Unit)?) -> Unit = { embedded, collapsed, animating, onToggleSidebar ->
                // Bind callbacks and Compose state to this terminal, not a mutable selected host.
                val epoch = terminalEpoch
                val terminalHostId = selectedHostId
                val livePane = pocket.view?.let { view ->
                    view.focusedBlock()?.let { view.sessionId to it.id }
                }
                val target = terminalHostId?.let { id ->
                    (livePane ?: terminal.pane)?.let { (sid, bid) -> TerminalTarget(id, sid, bid) }
                }
                var resizeTerminalOnKeyboard by remember(target) {
                    mutableStateOf(
                        target != null &&
                            model.resizeTerminalOnKeyboard(target.hostId, target.sessionId, target.blockId),
                    )
                }
                val hostLabel = hosts.firstOrNull { it.id == terminalHostId }?.label
                // A pane switch inside a split shows where the pane sits for a moment. The terminal
                // below is recreated for every pane, so the switch has to be noticed above that key.
                var paneHint by remember { mutableStateOf(false) }
                var lastTarget by remember { mutableStateOf<TerminalTarget?>(null) }
                LaunchedEffect(target) {
                    val previous = lastTarget
                    lastTarget = target
                    val switched = previous?.hostId == target?.hostId &&
                        previous?.sessionId == target?.sessionId &&
                        previous?.blockId != target?.blockId
                    if (!switched) return@LaunchedEffect
                    paneHint = true
                    delay(PANE_HINT_MS)
                    paneHint = false
                }
                key(epoch, target?.hostId, target?.sessionId, target?.blockId) { TermScreen(
                    embedded = embedded,
                    sidebarHidden = collapsed,
                    sidebarAnimating = animating,
                    onToggleSidebar = onToggleSidebar,
                    onChromeHiddenChanged = { termChromeHidden = it },
                    hostLabel = hostLabel,
                    targetSessionId = target?.sessionId,
                    targetBlockId = target?.blockId,
                    paneHint = paneHint,
                    voiceTyping = voiceTyping,
                    keyboardInputMode = keyboardInputMode,
                    keyBarWithKeyboard = keyBar,
                    resizeTerminalOnKeyboard = resizeTerminalOnKeyboard,
                    onResizeTerminalOnKeyboard = { enabled ->
                        target?.let { active ->
                            resizeTerminalOnKeyboard = enabled
                            model.setResizeTerminalOnKeyboard(active.hostId, active.sessionId, active.blockId, enabled)
                        }
                    },
                    keyboardDoubleTap = keyboardDoubleTap,
                    keyBarShift = keyBarShift,
                    keyBarAlt = keyBarAlt,
                    keyBarCtrlC = keyBarCtrlC,
                    state = pocket,
                    fontScale = font,
                    terminalTypeface = terminalTypeface,
                    onFont = model::setFont,
                    onBack = { model.showHome(epoch) },
                    onOpenSession = { model.openSession(epoch, it) },
                    onOpenTab = { sessionId, windowId -> model.openTab(epoch, sessionId, windowId) },
                    onNewTab = { sessionId -> model.newTab(epoch, sessionId) },
                    watchPane = { model.watchPane(epoch, target, it) },
                    onRetry = { terminalHostId?.let(model::retryNow) },
                    onDismissNotice = { model.dismissNotice(epoch, it) },
                    onAct = { model.act(epoch, target, it) },
                    upload = upload,
                    onAttach = { model.attachUpload(epoch, target, it) },
                    onCancelUpload = { model.cancelUpload(epoch, target) },
                    onDismissUpload = { model.dismissUpload(epoch, target) },
                    onRetryUpload = { model.retryUpload(epoch, target) },
                    onOpenSettings = { settingsOpen = true },
                    canReadClipboard = {
                        if (target == null) {
                            false
                        } else {
                            val promptLabel = listOfNotNull(
                                hostLabel?.takeIf { it.isNotBlank() },
                                pocket.view?.label?.takeIf { it.isNotBlank() },
                            ).joinToString(" · ").ifBlank { target.sessionId }
                            model.requestClipboardRead(target.hostId, target.sessionId, promptLabel)
                        }
                    },
                ) }
            }
            when (layoutFor(window, hasHosts = hosts.isNotEmpty(), terminalOpen = route == Route.Term)) {
                WindowLayout.ListDetail -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val list = listPaneWidth(maxWidth)
                    val open = route == Route.Term
                    val showSidebar = isSidebarShown(terminalOpen = open, sidebarHidden = sidebarHidden)
                    val sidebarTransition = remember { MutableTransitionState(showSidebar) }
                    sidebarTransition.targetState = showSidebar
                    val showSidebarToggle = open &&
                        !(showSidebar && sidebarSearchOpen) &&
                        !(sidebarHidden && termChromeHidden)
                    Row(Modifier.fillMaxSize()) {
                        AnimatedVisibility(
                            visibleState = sidebarTransition,
                            enter = fadeIn(tween(160)) + expandHorizontally(tween(180), expandFrom = Alignment.End),
                            exit = fadeOut(tween(140)) + shrinkHorizontally(tween(180), shrinkTowards = Alignment.End),
                        ) {
                            Row(Modifier.fillMaxHeight()) {
                                Box(Modifier.width(list).fillMaxHeight()) { home(open, open) }
                                Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            if (open) {
                                term(true, sidebarHidden, !sidebarTransition.isIdle) {
                                    model.setSidebarHidden(!sidebarHidden)
                                }
                            } else {
                                NoPaneOpen()
                            }
                        }
                    }
                    // Anchor the sidebar toggle to the top-left of the window, matching desktop
                    // Rex: it sits inside the sidebar while open and stays in place as the sidebar
                    // slides away beneath it. 13.dp + 3.dp touch-target inset aligns the 42.dp
                    // circle flush with the 16.dp sidebar page margin.
                    if (showSidebarToggle) {
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .statusBarsPadding()
                                .height(64.dp)
                                .padding(start = 13.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            RoundButton(
                                R.drawable.ic_sidebar,
                                stringResource(if (sidebarHidden) R.string.action_show_sidebar else R.string.action_hide_sidebar),
                                { model.setSidebarHidden(!sidebarHidden) },
                                modifier = Modifier.floating(),
                                size = 42.dp,
                            )
                        }
                    }
                }
                WindowLayout.CappedColumn -> BoxWithConstraints(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(Modifier.width(minOf(maxWidth, COLUMN_MAX)).fillMaxHeight()) { home(false, false) }
                }
                WindowLayout.OneColumn -> if (route == Route.Term) term(false, false, false, null) else home(false, false)
            }
        }
        val offered = update
        val offeredTag = when (offered) {
            is UpdateState.Available -> offered.tag
            is UpdateState.Ready -> offered.tag
            else -> null
        }
        val offerKey = offeredTag?.let { if (offered is UpdateState.Ready) "$it-ready" else "$it-available" }
        if (offeredTag != null && offerKey != null && offerKey !in offeredOnce) {
            UpdateOfferDialog(
                tag = offeredTag,
                downloaded = offered is UpdateState.Ready,
                onConfirm = {
                    offeredOnce = offeredOnce + offerKey
                    updateTapped(offered)
                },
                onLater = { offeredOnce = offeredOnce + offerKey },
            )
        }
        if (fontSettingsOpen) {
            FontSettingsDialog(
                terminalFont, terminalTypeface, model::selectTerminalFont,
                onImport = { fontPicker.launch(arrayOf("*/*")) },
                onRemove = model::removeTerminalFont,
            ) {
                fontSettingsOpen = false
                model.clearTerminalFontError()
            }
        }
        if (creatingHost || editingHost != null) {
            HostDialog(
                initial = editingHost,
                tailscale = tailscale,
                existingHosts = hosts,
                onDismiss = { creatingHost = false; editingHost = null },
                onDelete = editingHost?.let { host -> { model.deleteHost(host.id); creatingHost = false; editingHost = null } },
                onSave = {
                    model.saveHost(it)
                    creatingHost = false
                    editingHost = null
                },
                onJoinTailnet = {
                    creatingHost = false
                    editingHost = null
                    tailscaleOpen = true
                },
            )
        }
        if (settingsOpen) {
            SettingsSheet(
                hosts = hosts,
                hostStates = hostStates,
                onAddHost = {
                    settingsOpen = false
                    creatingHost = true
                },
                onEditHost = { host ->
                    settingsOpen = false
                    editingHost = host
                },
                tailscale = tailscale,
                tailscaleStatus = tailscaleStatus,
                tailnetError = tailnetError,
                onDismiss = { settingsOpen = false },
                onTailscale = {
                    settingsOpen = false
                    tailscaleOpen = true
                },
                alerts = alerts,
                keepConnected = keepConnected,
                onKeepConnected = model::setKeepConnected,
                onAlerts = toggleAlerts,
                alertOnFinished = alertOnFinished,
                onAlertOnFinished = model::setAlertOnFinished,
                batteryUnrestricted = batteryUnrestricted,
                onBatteryOptimization = {
                    Alerts.requestBatteryUnrestricted(context)
                    batteryUnrestricted = Alerts.batteryUnrestricted(context)
                },
                designMode = designMode,
                onDesignMode = model::setDesignMode,
                terminalThemePreset = terminalThemePreset,
                onTerminalThemePreset = model::setTerminalThemePreset,
                fontScale = font,
                onFontScale = model::setFont,
                keyBarShift = keyBarShift,
                keyBarAlt = keyBarAlt,
                keyBarCtrlC = keyBarCtrlC,
                voiceTyping = voiceTyping,
                keyboardDoubleTap = keyboardDoubleTap,
                onKeyboardDoubleTap = model::setKeyboardDoubleTap,
                onVoiceTyping = model::setVoiceTyping,
                keyboardInputMode = keyboardInputMode,
                onKeyboardInputMode = model::setKeyboardInputMode,
                onKeyBarShift = model::setKeyBarShift,
                onKeyBarAlt = model::setKeyBarAlt,
                onKeyBarCtrlC = model::setKeyBarCtrlC,
                keyBar = keyBar,
                onKeyBar = model::setKeyBar,
                onFontSettings = { fontSettingsOpen = true },
                clipboardReadPolicy = clipboardReadPolicy,
                onClipboardReadPolicy = model::setClipboardReadPolicy,
                recording = recording,
                onDiagnostics = {
                    settingsOpen = false
                    diagnosticsOpen = true
                },
                update = update,
                onUpdate = { updateTapped(update) },
                channel = updateChannel,
                onChannel = model::setUpdateChannel,
            )
        }
        if (diagnosticsOpen) {
            DiagnosticsSheet(
                onDismiss = { diagnosticsOpen = false },
                buildReport = model::buildDiagnosticReport,
                onReview = { reportPreview = it },
                onRecordingChanged = { recording = it },
            )
        }
        reportPreview?.let { text ->
            ReportPreviewSheet(text = text, onDismiss = { reportPreview = null }, buildReport = model::buildDiagnosticReport)
        }
        if (tailscaleOpen) {
            TailscaleDialog(
                initial = tailscale,
                status = tailscaleStatus,
                error = tailnetError,
                onDismiss = { tailscaleOpen = false },
                onJoin = { name, controlUrl ->
                    model.joinTailnet(name, controlUrl)
                    tailscaleOpen = false
                },
                onUseExternal = {
                    model.useExternalTailscale()
                    tailscaleOpen = false
                },
                onLeave = {
                    model.leaveTailnet()
                    tailscaleOpen = false
                },
            )
        }
        val sshHost = hosts.firstOrNull { h ->
            val trouble = hostStates[h.id]?.problem?.trouble
            h.viaSsh && (trouble == Trouble.SshHostKeyUnknown || trouble == Trouble.SshHostKeyChanged)
        }
        val sshProblem = sshHost?.let { hostStates[it.id]?.problem }
        if (sshHost != null && sshProblem != null) {
            SshHostKeyDialog(
                host = sshHost,
                changed = sshProblem.trouble == Trouble.SshHostKeyChanged,
                fingerprint = sshProblem.detail.orEmpty(),
                onTrust = { fingerprint -> model.trustSshHostKey(sshHost.id, fingerprint) },
                onCancel = { model.disconnect(sshHost.id) },
            )
        }
        val promptEntry = selectedHostId?.let { id ->
            pocket.pendingPrompt?.let { prompt -> Triple(id, pocket, prompt) }
        } ?: hosts.firstNotNullOfOrNull { h ->
            val st = hostStates[h.id] ?: return@firstNotNullOfOrNull null
            st.pendingPrompt?.let { prompt -> Triple(h.id, st, prompt) }
        }
        if (promptEntry != null) {
            val (promptHostId, promptState, prompt) = promptEntry
            val actionTitle = prompt.action?.let { name ->
                promptState.serverActions.firstOrNull { it.name == name }?.title ?: name
            }
            val promptHostLabel = hosts.takeIf { it.size > 1 }
                ?.firstOrNull { it.id == promptHostId }?.label
            key(promptHostId, prompt.callId) {
                ServerPromptSheet(
                    prompt = prompt,
                    actionTitle = actionTitle,
                    hostLabel = promptHostLabel,
                    onReply = { reply -> model.replyPrompt(promptHostId, prompt.callId, reply) },
                )
            }
        }
        clipboardReadPrompt?.let { prompt ->
            key(prompt.scope) {
                ClipboardReadPromptSheet(
                    label = prompt.label,
                    onAllowSession = { model.allowClipboardReadForSession(prompt.scope) },
                    onAllowAlways = { model.setClipboardReadPolicy(ClipboardReadPolicy.Always) },
                    onDeny = { model.denyClipboardReadForSession(prompt.scope) },
                )
            }
        }
    }
}

/**
 * The pane side of a window that has room for two, with nothing open in it yet: the list on the
 * left is where a pane is picked, and it stays there.
 */
@Composable
private fun NoPaneOpen() {
    Column(
        Modifier.fillMaxSize().background(Colors.terminal).statusBarsPadding().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(R.drawable.ic_sessions, Colors.muted, size = 44.dp)
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.pane_none_title),
            color = Colors.ink,
            fontSize = TextStyles.title,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.pane_none_body),
            color = Colors.muted,
            fontSize = TextStyles.label,
            lineHeight = labelLeading,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

/**
 * The SSH key of the machine, before anything about the account is sent. First use and a changed
 * key take the same dialog; only the wording, and how loudly it warns, differ.
 */
@Composable
private fun SshHostKeyDialog(
    host: SavedHost,
    changed: Boolean,
    fingerprint: String,
    onTrust: (String) -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = Colors.surface,
        title = { Text(stringResource(R.string.ssh_host_key_title, host.label), color = Colors.ink) },
        text = {
            Text(
                stringResource(
                    if (changed) R.string.ssh_host_key_changed_body else R.string.ssh_host_key_unknown_body,
                    fingerprint,
                ),
                color = Colors.muted,
            )
        },
        confirmButton = {
            TextButton(onClick = { onTrust(fingerprint) }) {
                Text(stringResource(R.string.action_trust), color = if (changed) Colors.danger else Colors.accent, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
        },
    )
}

@Composable
private fun ClipboardReadPromptSheet(
    label: String,
    onAllowSession: () -> Unit,
    onAllowAlways: () -> Unit,
    onDeny: () -> Unit,
) {
    var decided by remember { mutableStateOf(false) }
    ActionSheet(
        onDismiss = { if (!decided) onDeny() },
        title = stringResource(R.string.clipboard_read_prompt_title),
    ) {
        Text(
            stringResource(R.string.clipboard_read_prompt_body, label),
            color = Colors.muted,
            fontSize = TextStyles.label,
            lineHeight = labelLeading,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Group(icons = false) {
            SheetItem(
                stringResource(R.string.clipboard_read_allow_session),
                color = Colors.accent,
                keepOpen = true,
                onClick = {
                    if (decided) return@SheetItem
                    decided = true
                    close(onAllowSession)
                },
            )
            SheetItem(
                stringResource(R.string.clipboard_read_allow_always),
                keepOpen = true,
                onClick = {
                    if (decided) return@SheetItem
                    decided = true
                    close(onAllowAlways)
                },
            )
            SheetItem(
                stringResource(R.string.clipboard_read_deny),
                color = Colors.danger,
                keepOpen = true,
                onClick = {
                    if (decided) return@SheetItem
                    decided = true
                    close(onDeny)
                },
            )
        }
    }
}
