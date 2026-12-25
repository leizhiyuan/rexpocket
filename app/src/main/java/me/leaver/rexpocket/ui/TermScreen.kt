package me.leaver.rexpocket.ui

import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.leaver.rexpocket.terminal.TerminalLink
import me.leaver.rexpocket.terminal.TerminalLinks
import me.leaver.rexpocket.terminal.TerminalSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlin.math.roundToInt
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.KeyModifiers
import me.leaver.rexpocket.core.KeyPress
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketSession
import me.leaver.rexpocket.data.CtrlCKey
import me.leaver.rexpocket.core.PanePlacement
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.ProgramMark
import me.leaver.rexpocket.core.programMark
import me.leaver.rexpocket.core.ProgramRecord
import me.leaver.rexpocket.core.ServerAction
import me.leaver.rexpocket.core.ServerActionKind
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.TerminalFeed
import me.leaver.rexpocket.core.UploadPhase
import me.leaver.rexpocket.core.WindowInfo
import me.leaver.rexpocket.core.toProblem

// The terminal, built like the reference: a floating top bar that says what this is and who holds
// it, the pane edge to edge on its own paper, and a floating dock under the thumb.

/**
 * The line under the header. A connection that is down stays there with a way to retry; an action
 * that failed shows for a few seconds and goes, or goes when tapped, so it never outlives its cause.
 */
@Composable
internal fun TermBanner(
    state: PocketState,
    onRetry: () -> Unit,
    onDismiss: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val problem = rememberSettledProblem(state.phase, state.problem.takeIf { state.phase != Phase.Live })
    val notice = state.notice
    LaunchedEffect(notice?.id) {
        if (notice != null) {
            delay(NOTICE_MS)
            onDismiss(notice.id)
        }
    }
    val (text, action) = when {
        problem != null -> problemText(problem, state.endpointLabel) to onRetry
        notice != null -> problemText(notice.problem, state.endpointLabel) to { onDismiss(notice.id) }
        else -> return
    }
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp)
            .floating(RoundedCornerShape(Radius.card))
            .clickable(onClick = action)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, color = Colors.danger, fontSize = TextStyles.label, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(if (problem != null) R.string.action_retry_now else R.string.action_dismiss),
            color = if (problem != null) Colors.accent else Colors.muted,
            fontSize = TextStyles.label,
        )
    }
}

/** Something long-pressed or picked from the menu that needs a rename or a confirmation. */
internal data class Rename(
    val kind: Level,
    val id: String,
    val current: String,
    val sessionId: String? = null,
)

internal data class Confirm(
    val kind: Level,
    val id: String,
    val name: String,
    val sessionId: String? = null,
)

internal enum class Level { Session, Tab, Pane }

private data class TabActionTarget(val sessionId: String, val windowId: String)

/** The bottom sheet open over the terminal. */
internal sealed interface Sheet {
    data object Sessions : Sheet
    data object Actions : Sheet
    data object Navigator : Sheet
    data object CommandPalette : Sheet
    data class PaneActions(val blockId: String) : Sheet
}

@Composable
internal fun TermScreen(
    state: PocketState,
    fontScale: Float,
    terminalTypeface: android.graphics.Typeface,
    onFont: (Float) -> Unit,
    onBack: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenTab: (sessionId: String, windowId: String) -> Unit = { sessionId, _ -> onOpenSession(sessionId) },
    onNewTab: (sessionId: String) -> Unit = { sessionId -> onOpenSession(sessionId) },
    watchPane: (String) -> Flow<TerminalFeed>,
    onRetry: () -> Unit,
    onDismissNotice: (Long) -> Unit,
    onAct: (suspend PocketSession.() -> Unit) -> Unit,
    upload: UploadStatus?,
    onAttach: (android.net.Uri) -> Unit,
    onCancelUpload: () -> Unit,
    onDismissUpload: () -> Unit,
    onRetryUpload: () -> Unit,
    resizeTerminalOnKeyboard: Boolean,
    onResizeTerminalOnKeyboard: (Boolean) -> Unit,
    /** True when the key bar is kept even with a keyboard on the desk. */
    keyBarWithKeyboard: Boolean = false,
    voiceTyping: Boolean = false,
    autocorrect: Boolean = true,
    keyboardDoubleTap: Boolean = false,
    keyBarShift: Boolean = false,
    keyBarAlt: Boolean = false,
    keyBarCtrlC: CtrlCKey = CtrlCKey.Tap,
    /** True when this pane shares the window with the list, which is then the way back. */
    embedded: Boolean = false,
    /** True when the two-pane host list is collapsed to give the terminal the full window width. */
    sidebarHidden: Boolean = false,
    /** True while the two-pane host list is sliding in or out, holding the PTY grid steady. */
    sidebarAnimating: Boolean = false,
    /** Toggles the two-pane host list; null in single-column layouts. */
    onToggleSidebar: (() -> Unit)? = null,
    /** Reports whether the session header is hidden while a docked keyboard resizes the pane. */
    onChromeHiddenChanged: (Boolean) -> Unit = {},
    /** Display label of the host this terminal belongs to, shown in the session grid switcher. */
    hostLabel: String? = null,
    /** Fallback session/pane IDs so a brief reconnect with a null view never disposes TerminalPane. */
    targetSessionId: String? = null,
    targetBlockId: String? = null,
    /** True just after the shown pane changed: draw where the pane sits in its tab for a moment. */
    paneHint: Boolean = false,
    /** Opens the app settings sheet directly from the terminal overflow menu or command palette. */
    onOpenSettings: (() -> Unit)? = null,
    /** Evaluates whether a program-initiated clipboard read is currently allowed for this pane. */
    canReadClipboard: () -> Boolean = { false },
) {
    val context = LocalContext.current
    val ime = LocalSoftwareKeyboardController.current
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onAttach(uri)
    }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var gridTabActions by remember { mutableStateOf<TabActionTarget?>(null) }
    var gridSessionActionsId by remember { mutableStateOf<String?>(null) }
    var mods by remember(keyBarShift, keyBarAlt) { mutableStateOf(KeyModifiers()) }
    var link by remember { mutableStateOf<TerminalLink?>(null) }
    var rename by remember { mutableStateOf<Rename?>(null) }
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var pendingServerAction by remember { mutableStateOf<ServerAction?>(null) }
    var termSession by remember { mutableStateOf<TerminalSession?>(null) }
    var composeOpen by remember { mutableStateOf(false) }
    var composeDraft by remember { mutableStateOf("") }
    // The pane's editor: what the keyboard key raises, and what Back and the session list drop.
    var keyboard by remember { mutableStateOf<TerminalImeView?>(null) }
    SideEffect { keyboard?.setKeyModifiers(mods.any) }
    val view = state.view
    val tab = view?.activeWindow()
    val focused = view?.focusedBlock()
    val status = focused?.let { state.blockStatus[it.id] }
    val panes = tab?.blocks.orEmpty()

    val paneInput = PaneInput(
        session = { termSession },
        mods = { mods },
        setMods = { mods = it },
        finishIme = { keyboard?.finishInput() },
        onSendKey = { e ->
            onAct { sendKey(e.code, mods = e.mods, text = e.text, codepoint = e.codepoint, consumedMods = e.consumedMods) }
        },
        onPaste = { text -> onAct { paste(text) } },
        onSendComposed = { payload ->
            onAct {
                paste(payload)
                sendKey("enter", mods = "", text = "", codepoint = 0, consumedMods = "")
            }
        },
    )

    /** Puts what the clipboard holds into the program, where a key on the bar or the menu asks for it. */
    fun pasteClipboard() {
        if (!paneInput.paste(clipboard(context))) {
            toast(context, context.getString(R.string.toast_clipboard_empty))
        }
    }

    fun sendComposed(text: String) {
        if (paneInput.sendComposed(text)) composeDraft = ""
    }

    fun toggleCompose() {
        if (composeOpen) {
            composeOpen = false
        } else {
            keyboard?.finishInput()
            keyboard?.clearFocus()
            composeOpen = true
            ime?.show()
        }
    }

    val imeUp = imeShown()

    // Typing goes straight to the terminal, or through the optional Compose Input box when toggled.
    fun toggleKeyboard() {
        if (composeOpen) {
            if (imeUp) {
                ime?.hide()
            } else {
                ime?.show()
            }
            return
        }
        val target = keyboard ?: return
        val imm = context.getSystemService(InputMethodManager::class.java)
        // Whether the keyboard is up, not whether the pane has focus: the IME can be showing while
        // focus sits in its own window, and then the same key must put it away.
        val showing = ViewCompat.getRootWindowInsets(target)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (showing) {
            imm?.hideSoftInputFromWindow(target.windowToken, 0)
            target.clearFocus()
        } else {
            target.showIme()
        }
    }

    // Close compose input first on Back, then restore a hidden sidebar before leaving the terminal.
    BackHandler(onBack = {
        when {
            composeOpen -> composeOpen = false
            onToggleSidebar != null && sidebarHidden -> onToggleSidebar()
            else -> onBack()
        }
    })

    // The keyboard belongs to the pane that is on screen: leaving the terminal drops it, so the
    // session list does not come back with a keyboard over it.
    DisposableEffect(Unit) {
        onDispose {
            keyboard?.clearFocus()
            ime?.hide()
        }
    }

    // One paper for the whole screen, the terminal's: the top bar and the dock float on it, as they
    // do in the reference, instead of sitting on bands of a second grey.
    //
    // The pane holds its PTY grid while the keyboard is open unless its saved resize mode is enabled.
    // In that mode, the settled keyboard inset gives full-screen programs a smaller grid to reflow.
    // The keyboard is measured from the window's bottom edge, and the pane's bottom edge is the
    // navigation bar above it - the dock lives under the pane but rises with the keyboard, so it
    // covers the pane no matter where the pane sits. Only the part of the keyboard above the
    // navigation bar covers the pane, and moving by more would hide rows off the top for nothing.
    val hardwareKeys = rememberHardwareKeyboard()
    val dock = keyBarShown(hardwareKeys, keyBarWithKeyboard)
    var bottomPx by remember { mutableIntStateOf(0) }
    val activeSessionId = view?.sessionId ?: targetSessionId
    val shown = focused?.id ?: targetBlockId
    val density = LocalDensity.current
    val showKeyBar = dock && (imeUp || composeOpen || keyBarWithKeyboard)
    val keyBarTransition = remember { MutableTransitionState(showKeyBar) }
    keyBarTransition.targetState = showKeyBar
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val freezeGrid = shouldFreezeTerminalGrid(
        imeVisible = imeUp,
        imeBottomPx = imeBottomPx,
        composeOpen = composeOpen,
        keyBarAnimating = !keyBarTransition.isIdle,
        keyBarTemporary = showKeyBar && !keyBarWithKeyboard,
        resizeOnKeyboard = resizeTerminalOnKeyboard,
        sidebarAnimating = sidebarAnimating,
    )
    // The header and the pane row only step aside while the docked software keyboard is up and the
    // pane resizes with it: a pane left at its own height (or without a key bar) keeps its chrome.
    val chromeHidden = shouldHideTerminalChrome(
        resizeOnKeyboard = resizeTerminalOnKeyboard,
        imeVisible = imeUp,
        imeBottomPx = imeBottomPx,
        dock = dock,
    )
    LaunchedEffect(chromeHidden) { onChromeHiddenChanged(chromeHidden) }
    DisposableEffect(Unit) { onDispose { onChromeHiddenChanged(false) } }

    Box(Modifier.fillMaxSize().background(Colors.terminal).statusBarsPadding().navigationBarsPadding()) {
        Column(
            Modifier.fillMaxSize()
                .imePadding()
                .padding(bottom = with(density) { bottomPx.toDp() }),
        ) {
            // With the keyboard resizing the pane, the header steps aside while the keyboard is up:
            // the terminal keeps the height a phone has none to spare of. It comes back when the
            // keyboard does.
            if (!chromeHidden) {
                SessionTopBar(
                    state = state,
                    view = view,
                    tab = tab,
                    status = status,
                    onBack = onBack,
                    showBack = !embedded,
                    reserveSidebarToggleSpace = embedded && sidebarHidden,
                    onNavigate = { if (view != null) sheet = Sheet.Navigator },
                    onMore = { sheet = Sheet.Actions },
                )
            }
            // The pane sits on its own paper: white in the day, the page at night, edge to edge, the
            // way a terminal fills the screen. Banners float over it so they never resize the PTY.
            Box(Modifier.weight(1f).fillMaxWidth().background(Colors.terminal).clipToBounds()) {
                key(activeSessionId, shown) {
                    TerminalPane(
                        blockId = shown.orEmpty(),
                        feeds = watchPane,
                        fontScale = fontScale,
                        terminalTypeface = terminalTypeface,
                        onFont = onFont,
                        onInput = { bytes ->
                            if (activeSessionId != null && shown != null) onAct { writeBytesTo(activeSessionId, shown, bytes) }
                        },
                        onTyped = paneInput::typed,
                        onLink = { link = it },
                        onResize = { cols, rows, cw, ch -> onAct { setSize(cols, rows, cw, ch) } },
                        onSession = { termSession = it },
                        onKeyboard = { keyboard = it },
                        hardwareKeyboard = hardwareKeys,
                        voiceTyping = voiceTyping,
                        autocorrect = autocorrect,
                        keyboardDoubleTap = keyboardDoubleTap,
                        freezeGrid = freezeGrid,
                        // A horizontal swipe on the pane moves to the pane beside it, as the dots
                        // under it say there is one.
                        onSwipe = { forward ->
                            if (panes.size > 1) {
                                val index = panes.indexOfFirst { it.id == focused?.id }
                                val next = (index + if (forward) 1 else -1).coerceIn(0, panes.lastIndex)
                                if (next != index) onAct { focusBlock(panes[next].id) }
                            }
                        },
                        canReadClipboard = canReadClipboard,
                        onError = { onAct { note(it.toProblem()) } },
                        modifier = Modifier.fillMaxSize()
                            .padding(horizontal = 3.dp, vertical = 2.dp),
                    )
                }
                Column(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    TermBanner(state, onRetry = onRetry, onDismiss = onDismissNotice)
                    OtherHolderNotice(
                        visible = state.phase == Phase.Live && !state.owning,
                        onClick = { onAct { takeOver() } },
                    )
                }
                PaneLayoutHint(
                    placements = tab?.placements.orEmpty(),
                    shown = shown,
                    visible = paneHint,
                    onSelect = { blockId -> if (blockId != shown) onAct { focusBlock(blockId) } },
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
        // The bottom of the screen, on its own: the pane's size is measured above without it, so the
        // keyboard can lift this stack without the terminal ever changing shape.
        // Aligned with Rex iOS: the key bar hides when the soft keyboard is closed to maximize
        // reading space, unless Compose Input is open or "Always shown" is enabled in Settings.
        val composeTarget = if (view != null && tab != null) tabTitle(view, tab, state).text else stringResource(R.string.app_name)
        Box(Modifier.align(Alignment.BottomCenter).imePadding()) {
            Column(Modifier.onSizeChanged { bottomPx = it.height }) {
                if (composeOpen) {
                    ReachableWidth {
                        ComposeInputBar(
                            targetName = composeTarget,
                            text = composeDraft,
                            onTextChange = { composeDraft = it },
                            attachReady = upload?.running != true,
                            onAttach = { filePicker.launch("*/*") },
                            onSend = { sendComposed(composeDraft) },
                        )
                    }
                } else if (panes.size > 1) {
                    // The pane row goes the same way as the header while the keyboard resizes the pane:
                    // the keys stay, the row of switches above them does not.
                    if (!chromeHidden) {
                        Box(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = if (showKeyBar) 0.dp else 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            PaneBar(
                                tab = tab,
                                focused = focused,
                                status = state.blockStatus,
                                programs = state.programs,
                                canSplit = state.phase == Phase.Live,
                                showKeyboardButton = dock && !showKeyBar,
                                onSelect = { block -> onAct { focusBlock(block.id) } },
                                onActions = { block -> sheet = Sheet.PaneActions(block.id) },
                                onSplit = { onAct { split(vertical = false) } },
                                onKeyboard = { toggleKeyboard() },
                            )
                        }
                    }
                } else if (!showKeyBar) {
                    // Clean minimal floating controls when the keyboard is down (aligned with Rex iOS).
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state.phase == Phase.Live) {
                            RoundButton(
                                R.drawable.ic_add,
                                stringResource(R.string.menu_split_right),
                                { onAct { split(vertical = false) } },
                                modifier = Modifier.floating(),
                                size = 44.dp,
                                iconSize = 20.dp,
                            )
                        }
                        if (dock) {
                            RoundButton(
                                R.drawable.ic_keyboard,
                                stringResource(R.string.key_keyboard),
                                { toggleKeyboard() },
                                modifier = Modifier.floating(),
                                size = 44.dp,
                                iconSize = 20.dp,
                            )
                        }
                    }
                }
                upload?.let {
                    ReachableWidth {
                        UploadPill(
                            status = it,
                            onCancel = onCancelUpload,
                            onDismiss = onDismissUpload,
                            onRetry = onRetryUpload,
                        )
                    }
                }
                AnimatedVisibility(
                    visibleState = keyBarTransition,
                    enter = fadeIn(tween(140)) + expandVertically(tween(160)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(140)),
                ) {
                    // The dock is one hand's reach wide, whatever the window is: a tablet or a desk
                    // window keeps the keys together in the middle instead of spreading them across
                    // the bottom edge.
                    ReachableWidth {
                        KeyBar(
                            mods = mods,
                            busy = status?.state == "working" || status?.state == "blocked",
                            imeUp = imeUp,
                            composeOpen = composeOpen,
                            resizeOnKeyboard = resizeTerminalOnKeyboard,
                            onResizeOnKeyboardToggle = {
                                onResizeTerminalOnKeyboard(!resizeTerminalOnKeyboard)
                            },
                            onCommandPalette = { sheet = Sheet.CommandPalette },
                            onComposeToggle = { toggleCompose() },
                            onMod = {
                                keyboard?.finishInput()
                                mods = mods.tap(it, SystemClock.uptimeMillis())
                            },
                            onKey = { key, own -> paneInput.press(key, own) },
                            onDeskKey = { paneInput.pressDesk(it) },
                            showShift = keyBarShift,
                            showAlt = keyBarAlt,
                            ctrlC = keyBarCtrlC,
                            onNewLine = { paneInput.press(KeyPress("enter", 0), "shift") },
                            onPaste = { pasteClipboard() },
                            onAttach = { filePicker.launch("*/*") },
                            attachReady = upload?.running != true,
                            onKeyboard = { toggleKeyboard() },
                        )
                    }
                }
            }
        }
    }

    when (val open = sheet) {
        null -> Unit
        Sheet.Sessions -> SessionSheet(
            state = state,
            onDismiss = { sheet = null },
            onOpen = { id -> if (id != state.activeSessionId) onOpenSession(id) },
            onCreate = { onAct { createShell(null) } },
        )
        Sheet.Actions -> ActionSheet(onDismiss = { sheet = null }) {
            // Pane and tab actions only; session-level rename/end live in SessionGridSheet's menu
            // and the command palette. One row per action a phone cannot reach elsewhere; what the
            // key bar already carries is not repeated while it is on screen.
            Group {
                SheetItem(stringResource(R.string.menu_split_right), icon = R.drawable.ic_split_right) { onAct { split(vertical = false) } }
                SheetItem(stringResource(R.string.menu_split_below), icon = R.drawable.ic_split_below) { onAct { split(vertical = true) } }
                if (focused != null) {
                    SheetItem(stringResource(R.string.menu_rename_pane), icon = R.drawable.ic_edit) {
                        rename = Rename(Level.Pane, focused.id, focused.label)
                    }
                }
                if (focused != null && panes.size > 1) {
                    SheetItem(stringResource(R.string.menu_close_pane), Colors.danger, icon = R.drawable.ic_close) {
                        confirm = Confirm(Level.Pane, focused.id, paneTitle(focused, status, state.programs[focused.id]))
                    }
                }
            }
            if (view != null && tab != null) {
                val activeTabTitle = tabTitle(view, tab, state).text
                Group {
                    SheetItem(stringResource(R.string.menu_new_tab), icon = R.drawable.ic_add) { onAct { newWindow() } }
                    SheetItem(stringResource(R.string.menu_rename_tab), icon = R.drawable.ic_edit) {
                        rename = Rename(Level.Tab, tab.id, tab.label)
                    }
                    SheetItem(stringResource(R.string.menu_close_tab), Colors.danger, icon = R.drawable.ic_close) {
                        confirm = Confirm(Level.Tab, tab.id, activeTabTitle)
                    }
                }
            }
            // The bar's keys are the only way to these while it is there; a hardware keyboard takes
            // the bar away for good, and then this card is that way.
            if (!dock) {
                Group {
                    SheetItem(stringResource(R.string.command_palette), icon = R.drawable.ic_bolt) { sheet = Sheet.CommandPalette }
                    SheetItem(stringResource(R.string.key_paste), icon = R.drawable.ic_paste) { pasteClipboard() }
                    if (upload?.running != true) {
                        SheetItem(stringResource(R.string.upload_attach), icon = R.drawable.ic_attach_file) { filePicker.launch("*/*") }
                    }
                }
            }
            if (onOpenSettings != null) {
                Group {
                    SheetItem(stringResource(R.string.settings), icon = R.drawable.ic_settings) { onOpenSettings() }
                }
            }
        }
        Sheet.CommandPalette -> {
            val navGroup = stringResource(R.string.command_group_navigation)
            val tabsGroup = stringResource(R.string.command_group_tabs)
            val panesGroup = stringResource(R.string.command_group_panes)
            val termGroup = stringResource(R.string.command_group_terminal)
            val sessionGroup = stringResource(R.string.level_session)
            val tabTitles = view?.windows?.associate { it.id to tabTitle(view, it, state).text }.orEmpty()
            val commands = buildList {
                if (onToggleSidebar != null) {
                    add(
                        PaletteCommand(
                            navGroup,
                            stringResource(if (sidebarHidden) R.string.action_show_sidebar else R.string.action_hide_sidebar),
                            icon = R.drawable.ic_sidebar,
                            keywords = "sidebar panel list hide show collapse expand",
                        ) { onToggleSidebar() },
                    )
                }
                if (view != null) {
                    add(PaletteCommand(navGroup, stringResource(R.string.command_tabs_overview), icon = R.drawable.ic_sessions, keywords = "tabs grid switcher") { sheet = Sheet.Navigator })
                }
                add(PaletteCommand(navGroup, stringResource(R.string.command_switch_session), icon = R.drawable.ic_swap, keywords = "sessions go to") { sheet = Sheet.Sessions })
                add(PaletteCommand(navGroup, stringResource(R.string.session_new), icon = R.drawable.ic_add, keywords = "new session shell") { onAct { createShell(null) } })
                state.sessions.filter { it.id != state.activeSessionId && state.phase == Phase.Live }.forEach { s ->
                    add(PaletteCommand(navGroup, s.label, detail = stringResource(R.string.level_session), icon = R.drawable.ic_sessions, keywords = "session ${s.label}") { onOpenSession(s.id) })
                }
                if (view != null) {
                    add(PaletteCommand(tabsGroup, stringResource(R.string.menu_new_tab), icon = R.drawable.ic_add, keywords = "new tab window") { onAct { newWindow() } })
                    if (view.windows.size > 1 && tab != null) {
                        val idx = view.windows.indexOfFirst { it.id == tab.id }
                        if (idx > 0) {
                            add(PaletteCommand(tabsGroup, stringResource(R.string.command_prev_tab), icon = R.drawable.ic_arrow_left, keywords = "previous tab left") { onAct { focusWindow(view.windows[idx - 1].id) } })
                        }
                        if (idx in 0 until view.windows.lastIndex) {
                            add(PaletteCommand(tabsGroup, stringResource(R.string.command_next_tab), icon = R.drawable.ic_arrow_right, keywords = "next tab right") { onAct { focusWindow(view.windows[idx + 1].id) } })
                        }
                        view.windows.filter { it.id != tab.id }.forEach { w ->
                            val title = tabTitles[w.id].orEmpty()
                            add(PaletteCommand(tabsGroup, title, detail = stringResource(R.string.level_tab), icon = R.drawable.ic_chevron_right, keywords = "tab $title") { onAct { focusWindow(w.id) } })
                        }
                    }
                    if (tab != null) {
                        val activeTabTitle = tabTitles[tab.id].orEmpty()
                        add(PaletteCommand(tabsGroup, stringResource(R.string.menu_rename_tab), icon = R.drawable.ic_edit, keywords = "rename tab") { rename = Rename(Level.Tab, tab.id, tab.label) })
                        add(PaletteCommand(tabsGroup, stringResource(R.string.menu_close_tab), icon = R.drawable.ic_close, danger = true, keywords = "close tab") { confirm = Confirm(Level.Tab, tab.id, activeTabTitle) })
                    }
                }
                add(PaletteCommand(panesGroup, stringResource(R.string.menu_split_right), icon = R.drawable.ic_split_right, keywords = "split pane right horizontal") { onAct { split(vertical = false) } })
                add(PaletteCommand(panesGroup, stringResource(R.string.menu_split_below), icon = R.drawable.ic_split_below, keywords = "split pane below vertical") { onAct { split(vertical = true) } })
                if (focused != null) {
                    add(PaletteCommand(panesGroup, stringResource(R.string.menu_rename_pane), icon = R.drawable.ic_edit, keywords = "rename pane") { rename = Rename(Level.Pane, focused.id, focused.label) })
                }
                if (focused != null && panes.size > 1) {
                    add(PaletteCommand(panesGroup, stringResource(R.string.menu_close_pane), icon = R.drawable.ic_close, danger = true, keywords = "close pane") {
                        confirm = Confirm(Level.Pane, focused.id, paneTitle(focused, status, state.programs[focused.id]))
                    })
                }
                add(PaletteCommand(termGroup, stringResource(R.string.compose_toggle), icon = R.drawable.ic_compose, keywords = "compose message input") { toggleCompose() })
                add(
                    PaletteCommand(
                        termGroup,
                        stringResource(
                            if (resizeTerminalOnKeyboard) R.string.terminal_resize_keyboard_on
                            else R.string.terminal_resize_keyboard_off,
                        ),
                        icon = R.drawable.ic_keyboard_resize,
                        keywords = "resize keyboard tui vim lazygit viewport",
                    ) { onResizeTerminalOnKeyboard(!resizeTerminalOnKeyboard) },
                )
                add(PaletteCommand(termGroup, stringResource(R.string.key_paste), icon = R.drawable.ic_paste, keywords = "paste clipboard") { pasteClipboard() })
                if (upload?.running != true) {
                    add(PaletteCommand(termGroup, stringResource(R.string.upload_attach), icon = R.drawable.ic_attach_file, keywords = "attach upload file image") { filePicker.launch("*/*") })
                }
                add(PaletteCommand(termGroup, stringResource(R.string.command_scroll_top), icon = R.drawable.ic_arrow_up, keywords = "scroll top") { termSession?.scroll(-100_000) })
                add(PaletteCommand(termGroup, stringResource(R.string.command_scroll_bottom), icon = R.drawable.ic_arrow_down, keywords = "scroll bottom") { termSession?.scrollToBottom() })
                if (state.phase == Phase.Live) {
                    add(PaletteCommand(termGroup, stringResource(if (state.owning) R.string.action_release else R.string.action_take_over), icon = R.drawable.ic_host, keywords = "take over release holder") {
                        if (state.owning) onAct { releasePane() } else onAct { takeOver() }
                    })
                }
                if (view != null) {
                    add(PaletteCommand(sessionGroup, stringResource(R.string.menu_rename_session), icon = R.drawable.ic_edit, keywords = "rename session") { rename = Rename(Level.Session, view.sessionId, view.label) })
                    add(PaletteCommand(sessionGroup, stringResource(R.string.menu_kill_session), icon = R.drawable.ic_delete, danger = true, keywords = "close end kill session") { confirm = Confirm(Level.Session, view.sessionId, view.label) })
                }
                if (onOpenSettings != null) {
                    add(PaletteCommand(termGroup, stringResource(R.string.settings), icon = R.drawable.ic_settings, keywords = "settings preferences theme font keyboard") { onOpenSettings() })
                }
                state.serverActions.forEach { action ->
                    add(
                        PaletteCommand(
                            group = action.category,
                            label = action.title,
                            subtitle = action.description,
                            icon = if (action.kind == ServerActionKind.Block) R.drawable.ic_command else R.drawable.ic_bolt,
                            keywords = "${action.name} ${action.keywords}",
                        ) {
                            if (action.requiredArgs.isEmpty()) {
                                onAct { runServerAction(action) }
                            } else {
                                pendingServerAction = action
                            }
                        },
                    )
                }
            }
            CommandPaletteSheet(
                commands = commands,
                onDismiss = { sheet = null },
            )
        }
        Sheet.Navigator -> if (view != null) {
            SessionGridSheet(
                state = state,
                view = view,
                hostLabel = hostLabel ?: state.endpointLabel,
                onDismiss = {
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = null
                },
                onSelectTab = { sessionId, windowId ->
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = null
                    if (sessionId == state.activeSessionId) {
                        if (windowId != view.activeWindowId) onAct { focusWindow(windowId) }
                    } else {
                        onOpenTab(sessionId, windowId)
                    }
                },
                onTabActions = { sessionId, windowId ->
                    gridTabActions = TabActionTarget(sessionId, windowId)
                },
                onNewTab = { sessionId ->
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = null
                    if (sessionId == state.activeSessionId) {
                        onAct { newWindow() }
                    } else {
                        onNewTab(sessionId)
                    }
                },
                onNewSession = {
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = null
                    onAct { createShell(null) }
                },
                onOpenSession = { sessionId ->
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = null
                    if (sessionId != state.activeSessionId) onOpenSession(sessionId)
                },
                onOpenSessionsList = {
                    gridTabActions = null
                    gridSessionActionsId = null
                    sheet = Sheet.Sessions
                },
                onOpenActions = { sessionId -> gridSessionActionsId = sessionId },
            )
        }
        is Sheet.PaneActions -> {
            val block = tab?.blocks?.firstOrNull { it.id == open.blockId }
            if (tab != null && block != null) {
                val number = tab.blocks.indexOf(block) + 1
                ActionSheet(onDismiss = { sheet = null }, title = "$number  ${paneTitle(block, state.blockStatus[block.id], state.programs[block.id])}") {
                    Group {
                        SheetItem(stringResource(R.string.menu_rename_pane), icon = R.drawable.ic_edit) { rename = Rename(Level.Pane, block.id, block.label) }
                        SheetItem(stringResource(R.string.menu_close_pane), Colors.danger, icon = R.drawable.ic_close) { confirm = Confirm(Level.Pane, block.id, block.label) }
                    }
                }
            }
        }
    }

    gridTabActions?.let { target ->
        // The tab may close on the desktop while its sheet is open; then the sheet goes too.
        val targetView = view?.let { sessionGridViewFor(state, it, target.sessionId) }
            ?: state.views[target.sessionId]
        val window = targetView?.windows?.firstOrNull { it.id == target.windowId }
        if (targetView != null && window != null) {
            val title = tabTitle(targetView, window, state).text
            ActionSheet(onDismiss = { gridTabActions = null }, title = title) {
                Group {
                    SheetItem(stringResource(R.string.menu_rename_tab), icon = R.drawable.ic_edit) {
                        rename = Rename(Level.Tab, window.id, window.label, sessionId = target.sessionId)
                    }
                    SheetItem(stringResource(R.string.menu_close_tab), Colors.danger, icon = R.drawable.ic_close) {
                        confirm = Confirm(Level.Tab, window.id, title, sessionId = target.sessionId)
                    }
                }
            }
        } else {
            SideEffect { gridTabActions = null }
        }
    }

    gridSessionActionsId?.let { targetSessionId ->
        val targetLabel = state.views[targetSessionId]?.label
            ?: state.sessions.firstOrNull { it.id == targetSessionId }?.label
        if (targetLabel != null) {
            ActionSheet(onDismiss = { gridSessionActionsId = null }, title = targetLabel) {
                Group {
                    SheetItem(stringResource(R.string.menu_new_tab), icon = R.drawable.ic_add) {
                        sheet = null
                        if (targetSessionId == state.activeSessionId) {
                            onAct { newWindow() }
                        } else {
                            onNewTab(targetSessionId)
                        }
                    }
                    SheetItem(stringResource(R.string.menu_rename_session), icon = R.drawable.ic_edit) {
                        rename = Rename(Level.Session, targetSessionId, targetLabel, sessionId = targetSessionId)
                    }
                    SheetItem(stringResource(R.string.menu_kill_session), Colors.danger, icon = R.drawable.ic_delete) {
                        confirm = Confirm(Level.Session, targetSessionId, targetLabel, sessionId = targetSessionId)
                    }
                }
                if (onOpenSettings != null) {
                    Group {
                        SheetItem(stringResource(R.string.settings), icon = R.drawable.ic_settings) {
                            sheet = null
                            onOpenSettings()
                        }
                    }
                }
            }
        } else {
            SideEffect { gridSessionActionsId = null }
        }
    }

    link?.let { pressed ->
        val leafOpen = state.serverActions.firstOrNull { it.name == "leaf_open" }
        val leafTarget = when (pressed) {
            is TerminalLink.Web -> pressed.url
            is TerminalLink.File -> TerminalLinks.resolvePath(pressed.path, state.pwd)
        }
        LinkSheet(
            link = pressed,
            onDismiss = { link = null },
            onOpen = { openLink(context, pressed.text, copied = R.string.toast_link_copied) },
            onCopy = {
                clipboardSet(context, pressed.text)
                toast(context, context.getString(R.string.toast_copied))
            },
            onShare = { shareText(context, pressed.text) },
            onOpenInLeaf = leafOpen?.let { action ->
                { onAct { runServerAction(action, mapOf("target" to leafTarget)) } }
            },
        )
    }

    rename?.let { target ->
        var text by remember(target) { mutableStateOf(target.current) }
        AlertDialog(
            onDismissRequest = { rename = null },
            containerColor = Colors.surface,
            title = {
                Text(
                    when (target.kind) {
                        Level.Tab -> stringResource(R.string.menu_rename_tab)
                        Level.Pane -> stringResource(R.string.menu_rename_pane)
                        Level.Session -> stringResource(R.string.menu_rename_session)
                    },
                    color = Colors.ink,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field(stringResource(R.string.field_name), text, autoFocus = true) { text = it }
                    if (target.kind != Level.Session) {
                        Text(
                            stringResource(R.string.rename_restore_default_hint),
                            color = Colors.muted,
                            fontSize = TextStyles.label,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    rename = null
                    val label = text.trim()
                    if (label == target.current) return@TextButton
                    if (target.kind == Level.Session && label.isEmpty()) return@TextButton
                    onAct {
                        when (target.kind) {
                            Level.Tab -> renameWindow(label, target.id, sessionId = target.sessionId)
                            Level.Pane -> renameBlock(label, target.id)
                            Level.Session -> renameSession(label, sessionId = target.sessionId)
                        }
                    }
                }) { Text(stringResource(R.string.action_save), color = Colors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { rename = null }) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
            },
        )
    }

    confirm?.let { target ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = Colors.surface,
            title = {
                Text(
                    when (target.kind) {
                        Level.Tab -> stringResource(R.string.confirm_close_tab, target.name)
                        Level.Pane -> stringResource(R.string.confirm_close_pane, target.name)
                        Level.Session -> stringResource(R.string.confirm_kill_session, target.name)
                    },
                    color = Colors.ink,
                )
            },
            text = {
                Text(
                    when (target.kind) {
                        Level.Tab -> stringResource(R.string.confirm_close_tab_body)
                        Level.Pane -> stringResource(R.string.confirm_close_pane_body)
                        Level.Session -> stringResource(R.string.confirm_kill_session_body)
                    },
                    color = Colors.muted,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    onAct {
                        when (target.kind) {
                            Level.Tab -> closeWindow(target.id, sessionId = target.sessionId)
                            Level.Pane -> closeBlock(target.id)
                            Level.Session -> destroySession(sessionId = target.sessionId)
                        }
                    }
                }) { Text(stringResource(R.string.action_close), color = Colors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel), color = Colors.muted) }
            },
        )
    }

    pendingServerAction?.let { action ->
        var values by remember(action.name) {
            mutableStateOf(action.requiredArgs.associate { it.name to "" })
        }
        val ready = action.requiredArgs.all { !values[it.name].isNullOrBlank() }
        AlertDialog(
            onDismissRequest = { pendingServerAction = null },
            containerColor = Colors.surface,
            title = { Text(action.title, color = Colors.ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    action.requiredArgs.forEachIndexed { index, arg ->
                        Field(
                            hint = arg.name,
                            value = values[arg.name].orEmpty(),
                            autoFocus = index == 0,
                        ) { next ->
                            values = values + (arg.name to next)
                        }
                        if (!arg.description.isNullOrBlank()) {
                            Text(
                                arg.description.orEmpty(),
                                color = Colors.muted,
                                fontSize = TextStyles.label,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = ready,
                    onClick = {
                        pendingServerAction = null
                        val trimmed = values.mapValues { (_, v) -> v.trim() }
                        onAct { runServerAction(action, trimmed) }
                    },
                ) {
                    Text(
                        stringResource(R.string.action_run),
                        color = if (ready) Colors.accent else Colors.muted,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingServerAction = null }) {
                    Text(stringResource(R.string.action_cancel), color = Colors.muted)
                }
            },
        )
    }
}

/**
 * The floating top bar of the reference: a round back button, the pane's tile, the tab with the
 * directory it is in, the session under it, and the menu. No bar behind it; the paper is the
 * background. The title block opens the tabs and panes of the session.
 */
@Composable
private fun SessionTopBar(
    state: PocketState,
    view: SessionView?,
    tab: WindowInfo?,
    status: ProgramRecord?,
    onBack: () -> Unit,
    /** False while the pane belongs to a two-pane window, where the pinned sidebar toggle owns top-left. */
    showBack: Boolean,
    /** Reserves the leading slot for the window's pinned sidebar toggle once the sidebar collapses. */
    reserveSidebarToggleSpace: Boolean,
    onNavigate: () -> Unit,
    onMore: () -> Unit,
) {
    val program = tab?.let { tabProgram(it, state) }
    val path = state.workingDirectory?.displayPath
    val name = tab?.let { namedTabTitle(it, state) }
    val title = if (view == null) {
        state.endpointLabel.ifBlank { stringResource(R.string.app_name) }
    } else {
        name ?: path ?: program
    }
    val leadingSpace by animateDpAsState(
        targetValue = if (reserveSidebarToggleSpace) 52.dp else 4.dp,
        animationSpec = tween(180),
        label = "sidebarToggleSpace",
    )
    Row(
        Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            RoundButton(
                R.drawable.ic_back,
                stringResource(R.string.action_back),
                onBack,
                modifier = Modifier.floating(),
                size = 42.dp,
            )
        } else {
            Spacer(Modifier.width(leadingSpace))
        }
        Row(
            Modifier.weight(1f).height(56.dp).clip(RoundedCornerShape(Radius.card))
                .clickable(enabled = view != null, role = Role.Button, onClickLabel = stringResource(R.string.menu_navigate), onClick = onNavigate)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabPaneIcons(tab, state, outline = Colors.terminal)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                // Keep the session row in place while the pane's title is loading.
                Row(verticalAlignment = Alignment.Bottom) {
                    SingleLineLabel(
                        title.orEmpty(),
                        color = Colors.ink,
                        fontWeight = FontWeight.SemiBold,
                        keepPathEnd = name == null && path != null,
                    )
                    if (path != null && path != title) {
                        Spacer(Modifier.width(6.dp))
                        SingleLineLabel(
                            path,
                            color = Colors.muted,
                            fontSize = TextStyles.subhead,
                            keepPathEnd = true,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val displayPhase = rememberSettledPhase(state.phase)
                    Dot(status?.let { statusTint(it) } ?: phaseTint(displayPhase), 6.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        view?.label ?: phaseText(state.copy(phase = displayPhase)),
                        color = Colors.muted,
                        fontSize = TextStyles.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Glyph(R.drawable.ic_expand, Colors.muted, size = 18.dp)
                }
            }
        }
        RoundButton(
            R.drawable.ic_more,
            stringResource(R.string.action_more),
            onMore,
            modifier = Modifier.floating(),
            size = 42.dp,
        )
    }
}

/**
 * The pane another client holds, said over the terminal the way desktop Rex says it: the grid is
 * that client's, so this phone draws it scaled, and one tap takes it back at this phone's size.
 * There is no chip while this phone holds the pane - owning it is the ordinary case, and the
 * command palette still has Release for handing it back on purpose.
 *
 * A take in flight leaves [visible] false for a moment; the wait keeps a claim from flashing it.
 */
@Composable
private fun OtherHolderNotice(
    visible: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible) {
            // Only an ownership that stays elsewhere is worth saying: the first claim is not.
            delay(700)
            shown = true
        } else {
            shown = false
        }
    }
    val action = stringResource(R.string.action_take_over)
    AnimatedVisibility(
        visible = visible && shown,
        enter = fadeIn(tween(140)),
        exit = fadeOut(tween(180)),
        modifier = modifier.padding(top = 10.dp),
    ) {
        Row(
            Modifier.floating(RoundedCornerShape(Radius.card))
                .clickable(role = Role.Button, onClickLabel = action, onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(R.drawable.ic_host, Colors.accent, size = 18.dp)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    stringResource(R.string.holder_other_title),
                    color = Colors.ink,
                    fontSize = TextStyles.label,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                Text(
                    stringResource(R.string.holder_other_action),
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * The panes of the shown tab, in one floating pill under the pane, as the reference draws them: a
 * segment per pane with the tile of what runs in it and its name, the one on screen on a soft plate
 * in the action colour. Tapping a segment goes there; a horizontal swipe on the pane does the same.
 * Each segment is a full 48 dp target.
 */
/**
 * Where the shown pane sits in its tab, for the moment after a switch: the tab's split layout drawn
 * small and to scale in the corner, the pane on screen filled.
 */
@Composable
private fun PaneLayoutHint(
    placements: List<PanePlacement>,
    shown: String?,
    visible: Boolean,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && placements.size > 1,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(220)),
        modifier = modifier,
    ) {
        BoxWithConstraints(
            Modifier.padding(12.dp)
                .floating(RoundedCornerShape(Radius.card))
                .padding(8.dp)
                .size(width = 72.dp, height = 48.dp),
        ) {
            val w = maxWidth
            val h = maxHeight
            placements.forEach { pane ->
                val active = pane.blockId == shown
                Box(
                    Modifier
                        .offset(x = w * pane.x + 1.dp, y = h * pane.y + 1.dp)
                        .size(
                            width = (w * pane.width - 2.dp).coerceAtLeast(4.dp),
                            height = (h * pane.height - 2.dp).coerceAtLeast(4.dp),
                        )
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (active) Colors.accent else Colors.line)
                        .clickable(role = Role.Button) { onSelect(pane.blockId) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaneBar(
    tab: WindowInfo?,
    focused: BlockInfo?,
    status: Map<String, ProgramRecord>,
    programs: Map<String, String>,
    canSplit: Boolean,
    showKeyboardButton: Boolean = false,
    onSelect: (BlockInfo) -> Unit,
    /** A long press asks what to do with the pane: rename it, or close it. */
    onActions: (BlockInfo) -> Unit,
    onSplit: () -> Unit,
    onKeyboard: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val blocks = tab?.blocks.orEmpty()
    val scroll = rememberScrollState()
    val selected = stringResource(R.string.state_selected)
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.weight(1f, fill = false).floating(RoundedCornerShape(50)).horizontalScroll(scroll).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            blocks.forEach { block ->
                val interactions = remember(block.id) { MutableInteractionSource() }
                val on = block.id == focused?.id
                val record = status[block.id]
                val busy = record?.state == "working" || record?.state == "blocked"
                Box(
                    Modifier.height(44.dp)
                        .combinedClickable(
                            interactionSource = interactions,
                            indication = null,
                            role = Role.Tab,
                            onLongClickLabel = stringResource(R.string.action_more),
                            onLongClick = { onActions(block) },
                        ) { if (!on) onSelect(block) }
                        .semantics { if (on) stateDescription = selected }
                        .padding(vertical = 4.dp, horizontal = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.fillMaxHeight().clip(RoundedCornerShape(50))
                            .then(if (on) Modifier.background(Colors.keyOn) else Modifier)
                            .indication(interactions, LocalIndication.current)
                            .padding(horizontal = if (on) 10.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ProgramTile(programs[block.id], size = 24.dp, reportedApp = record?.app)
                        if (on) {
                            Spacer(Modifier.width(6.dp))
                            Text(
                                paneTitle(block, record, programs[block.id]),
                                color = Colors.accent,
                                fontSize = TextStyles.label,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 96.dp),
                            )
                        }
                        if (busy) {
                            Spacer(Modifier.width(4.dp))
                            Dot(statusTint(record), 6.dp)
                        }
                    }
                }
            }
        }
        if (canSplit) {
            RoundButton(
                R.drawable.ic_add,
                stringResource(R.string.menu_split_right),
                onSplit,
                modifier = Modifier.floating(),
                size = 44.dp,
                iconSize = 20.dp,
            )
        }
        if (showKeyboardButton) {
            RoundButton(
                R.drawable.ic_keyboard,
                stringResource(R.string.key_keyboard),
                onKeyboard,
                modifier = Modifier.floating(),
                size = 44.dp,
                iconSize = 20.dp,
            )
        }
    }
}

/**
 * One file's way to the desktop: what it is doing, how far it has got, and the one control that
 * makes sense there - stop it while it runs, retry a failure that inserted nothing, dismiss the
 * rest. An unconfirmed finish says so and offers no retry, because Rex may already have the file.
 */
@Composable
private fun UploadPill(
    status: UploadStatus,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
) {
    val done = status.phase == UploadPhase.Done
    val failed = status.phase == UploadPhase.Failed || status.phase == UploadPhase.Uncertain || status.phase == UploadPhase.Unsupported
    val tint = when {
        done -> Colors.ok
        failed -> Colors.danger
        else -> Colors.ink
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp)
            .floating(RoundedCornerShape(Radius.card)).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                uploadText(status),
                color = tint,
                fontSize = TextStyles.subhead,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (status.phase == UploadPhase.Failed) {
                Text(
                    status.error.orEmpty(),
                    color = Colors.muted,
                    fontSize = TextStyles.label,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            status.phase == UploadPhase.Failed -> {
                if (status.retryable) {
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry), color = Colors.accent, fontSize = TextStyles.label) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_dismiss), color = Colors.muted, fontSize = TextStyles.label) }
            }
            failed -> TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_dismiss), color = Colors.muted, fontSize = TextStyles.label)
            }
            done -> Unit
            else -> TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel), color = Colors.muted, fontSize = TextStyles.label)
            }
        }
    }
}

@Composable
private fun uploadText(status: UploadStatus): String = when (status.phase) {
    UploadPhase.Preparing -> stringResource(R.string.upload_preparing, status.name)
    UploadPhase.Sending -> stringResource(R.string.upload_sending, status.name, (status.progress * 100).roundToInt())
    UploadPhase.Finishing -> stringResource(R.string.upload_finishing, status.name)
    UploadPhase.Done -> stringResource(R.string.upload_done, status.name)
    UploadPhase.Unsupported -> stringResource(R.string.upload_need_update)
    UploadPhase.Uncertain -> stringResource(R.string.upload_uncertain)
    UploadPhase.Failed -> stringResource(R.string.upload_failed, status.name)
    UploadPhase.Canceled -> stringResource(R.string.upload_canceled)
}

/**
 * The foot of the terminal, as the reference lays it out: the pane bar when the tab is split, then
 * one floating pill - keyboard, Enter, the special keys, the attach key - and the circle that makes
 * a tab. All of it is 56 dp, the same height as the home's floating controls, on the page margin.
 */
/** Whether the phone keyboard is up, which decides which way the keyboard key points. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun imeShown(): Boolean = WindowInsets.isImeVisible

/**
 * A tab's name, as the desktop's sidebar writes it. A tab someone named keeps its name; one left at
 * Rex's generated "Window" label takes the title its focused pane's program set, such as
 * `π - rexpocket`. Shell titles include the full working directory for display and search.
 */
@Composable
internal fun tabTitle(view: SessionView, window: WindowInfo, state: PocketState): TabTitle {
    namedTabTitle(window, state)?.let { return TabTitle(it) }
    val path = window.focusedBlock()?.id?.let { state.directories[it]?.displayPath }
    if (path != null) {
        val program = tabProgram(window, state)?.let { "$it " }.orEmpty()
        return TabTitle(program + path, fromDirectory = true)
    }
    return TabTitle(stringResource(R.string.tab_number, view.windows.indexOf(window) + 1))
}

internal data class TabTitle(val text: String, val fromDirectory: Boolean = false)

/** A custom title or program name that identifies the tab on its own. */
private fun namedTabTitle(window: WindowInfo, state: PocketState): String? {
    if (!GENERATED_WINDOW_LABEL.matches(window.label)) return window.label
    val pane = window.focusedBlock()?.id ?: return null
    return state.titles[pane] ?: state.programs[pane]?.takeUnless { programMark(it) == ProgramMark.Shell }
}

/** What a tab's tile shows: the program in its focused pane. */
internal fun tabProgram(window: WindowInfo, state: PocketState): String? =
    window.focusedBlock()?.id?.let { state.programs[it] }

/** A pane left at the default "shell" label is named after the program running in it. */
internal fun paneTitle(block: BlockInfo, status: ProgramRecord?, program: String? = null): String {
    val app = status?.app?.takeIf { it.isNotBlank() } ?: program
    return if (block.label == "shell" && app != null) app else block.label
}

/** What the program in the pane is doing, in the app's words; null when Rex has not said. */
@Composable
internal fun statusWord(status: ProgramRecord): String? = statusWordRes(status)?.let { stringResource(it) }

/** [statusWord] as a resource, for the alerts, which are written outside a screen. */
internal fun statusWordRes(status: ProgramRecord): Int? = when (status.state) {
    "working" -> R.string.state_running
    "blocked" -> when (status.kind) {
        "permission" -> R.string.state_waiting_approval
        "question" -> R.string.state_waiting_answer
        "auth" -> R.string.state_waiting_login
        else -> R.string.state_waiting_you
    }
    "done" -> R.string.state_done
    "error" -> R.string.state_failed
    "idle" -> R.string.state_idle
    else -> null
}

/** Running is green, waiting on a person is amber, failure is red, the rest is quiet grey. */
internal fun statusTint(status: ProgramRecord): Color = when {
    status.state == "working" -> Colors.ok
    status.state == "blocked" -> Colors.amber
    status.state == "error" -> Colors.danger
    else -> Colors.muted
}

/** The connection's own state, for when no program has reported one. */
internal fun phaseTint(phase: Phase): Color = when (phase) {
    Phase.Live -> Colors.ok
    Phase.Failed -> Colors.danger
    Phase.Connecting, Phase.Reconnecting -> Colors.amber
    else -> Colors.muted
}

/** Reserves room for the last directory in a path before fitting its prefix to the available width. */
@Composable
internal fun SingleLineLabel(
    label: String,
    color: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextStyles.body,
    fontWeight: FontWeight? = null,
    keepPathEnd: Boolean = false,
) {
    val slash = if (keepPathEnd) label.trimEnd('/').lastIndexOf('/') else -1
    if (slash <= 0) {
        Text(label, modifier, color = color, fontSize = fontSize, fontWeight = fontWeight,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    val endStart = if (label[slash - 1] == ' ') slash - 1 else slash
    Row(modifier.clearAndSetSemantics { text = AnnotatedString(label) }, verticalAlignment = Alignment.CenterVertically) {
        Text(label.take(endStart), Modifier.weight(1f, fill = false), color = color, fontSize = fontSize,
            fontWeight = fontWeight, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label.substring(endStart), color = color, fontSize = fontSize, fontWeight = fontWeight,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** How long a failed action stays on the terminal screen. */
internal const val NOTICE_MS = 4_000L

internal val GENERATED_WINDOW_LABEL = Regex("Window [0-9a-f]{6,}")
