package me.leaver.rexpocket.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.TerminalFeed
import me.leaver.rexpocket.data.KeyboardInputMode
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.terminal.SnapshotStream
import me.leaver.rexpocket.terminal.TerminalSession
import me.leaver.rexpocket.terminal.TerminalView
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream

/**
 * Terminal surface backed by the official libghostty-vt: [TerminalSession] holds the emulator and
 * [TerminalView] draws it.
 *
 * Rex streams a pane: a `GHOSTSNP` snapshot of it first, then its output as it comes. The snapshot
 * becomes the emulator itself, so the pane arrives complete - scrollback, colours, cursor and the
 * escape sequence the program was in the middle of - and everything after it is fed in order.
 */
/** How long the way back to the newest output waits after the last scroll before it fades. */
private const val JUMP_BUTTON_IDLE_MS = 1_800L

@Composable
internal fun TerminalPane(
    blockId: String,
    feeds: (String) -> Flow<TerminalFeed>,
    fontScale: Float,
    terminalTypeface: android.graphics.Typeface,
    onFont: (Float) -> Unit,
    onInput: (ByteArray) -> Unit,
    onResize: (columns: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Offered what the keyboard typed before it is sent; true when the screen sent it itself, as a
     * key with the key row's modifiers. It calls the second argument first, which sends what is
     * still batched, so the key keeps its place among what was typed before it.
     */
    onTyped: (ByteArray, () -> Unit) -> Boolean = { _, _ -> false },
    /** A link the user long-pressed in the pane: a hyperlink the program set, or a URL in its text. */
    onLink: (me.leaver.rexpocket.terminal.TerminalLink) -> Unit = {},
    onSession: (TerminalSession?) -> Unit = {},
    /** The pane's editor, which is what raises and drops the keyboard for it. */
    onKeyboard: (TerminalImeView?) -> Unit = {},
    /** True while transient chrome or the software keyboard holds the PTY grid steady. */
    freezeGrid: Boolean = false,
    /** True while a keyboard other than the screen's is attached: the pane keeps the focus then. */
    hardwareKeyboard: Boolean = false,
    /** Opt-in: clears IME_FLAG_NO_PERSONALIZED_LEARNING so Gboard offers dictation. */
    voiceTyping: Boolean = false,
    /** How the software keyboard should handle terminal input. */
    keyboardInputMode: KeyboardInputMode = KeyboardInputMode.Autocorrect,
    /** Double-tap the terminal pane to show the software keyboard. */
    keyboardDoubleTap: Boolean = false,
    /** A horizontal swipe across the pane: forward means towards the next pane. */
    onSwipe: ((forward: Boolean) -> Unit)? = null,
    /** Reported when the lowest visible row with content or the cell height changes. */
    onContentBounds: (contentBottomRow: Int, cellHeightPx: Float) -> Unit = { _, _ -> },
    /** Called on the emulator worker thread before fulfilling an OSC 52 / 5522 clipboard read. */
    canReadClipboard: () -> Boolean = { false },
    onError: (Exception) -> Unit = {},
) {
    val context = LocalContext.current
    // Pre-fetch ClipboardManager on the main thread so its internal Handler binds to the main
    // looper and primaryClip can be read synchronously from Dispatchers.Default.
    val clipboardManager = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    // Replaced when Rex sends a new snapshot: a reconnect, or a pane whose stream started over.
    var session by remember(blockId) { mutableStateOf<TerminalSession?>(null) }
    // Collected again from the top when the user asks for the picture again.
    var attempt by remember(blockId) { mutableStateOf(0) }
    val currentInput = rememberUpdatedState(onInput)
    val currentTyped = rememberUpdatedState(onTyped)
    val currentLink = rememberUpdatedState(onLink)
    val currentResize = rememberUpdatedState(onResize)
    val currentSwipe = rememberUpdatedState(onSwipe)
    val currentContentBounds = rememberUpdatedState(onContentBounds)
    val currentKeyboard = rememberUpdatedState(onKeyboard)
    val currentFont = rememberUpdatedState(onFont)
    val currentCanReadClipboard = rememberUpdatedState(canReadClipboard)
    val input = remember { InputBatcher { bytes -> currentInput.value(bytes) } }

    LaunchedEffect(blockId, attempt) {
        if (blockId.isBlank()) return@LaunchedEffect
        val stream = StreamMeter(blockId)
        suspend fun attach(terminal: TerminalSession) {
            bind(
                terminal,
                input,
                currentTyped,
                currentResize,
                currentInput,
                currentCanReadClipboard,
                clipboardManager,
                mainHandler,
                context,
            )
            // The old emulator goes only after the new one is ready, so nothing flashes.
            val previous = session
            session = terminal
            onSession(terminal)
            withContext(Dispatchers.Default) { previous?.close() }
        }
        try {
            collectTerminalFeeds(
                blockId = blockId,
                feeds = feeds(blockId),
                currentSession = { session },
                attach = { attach(it) },
                onEvent = { Diagnostics.event(CONN_TAG, it) },
                onOutputBytes = { stream.add(it) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(e)
        }
    }

    val theme = remember(Colors.isDark, Colors.terminalPreset) { terminalTheme() }
    // The keyboard types into this, not into the pane: see TerminalImeView for why the pane cannot
    // hold it itself. It sits under the terminal, so every gesture still lands on the pane.
    val keyboard = remember(context) {
        TerminalImeView(context) { pending ->
            if (pending.isNotEmpty()) input.post(pending.toByteArray(Charsets.UTF_8))
            input.flush()
        }.apply {
            setVoiceTyping(voiceTyping)
            setInputMode(keyboardInputMode)
        }
    }
    // Whether the pane sits back in its history, which is when the way to the newest output is
    // offered: a scrolled-back pane is the only one where output arrives unseen.
    val scrolledBack = remember { mutableStateOf(false) }
    // Bumped for every move of the viewport, so the idle timer restarts on a drag or a fling.
    val scrollTick = remember { mutableStateOf(0) }
    // The button leaves once the phone has stopped scrolling: parked over a program's last lines it
    // is a button in that program's way, and scrolling again brings it back.
    var showJump by remember { mutableStateOf(false) }
    LaunchedEffect(scrolledBack.value, scrollTick.value) {
        if (!scrolledBack.value) {
            showJump = false
            return@LaunchedEffect
        }
        showJump = true
        delay(JUMP_BUTTON_IDLE_MS)
        showJump = false
    }
    val pane = remember(context) {
        TerminalView(context).also { view ->
            view.onFontSizeChanged = { currentFont.value(it / 12f) }
            // A long press on a link offers it instead of selecting its text: agents print the pull
            // requests and sign-in pages they want you to open.
            view.onLink = { currentLink.value(it) }
            // A horizontal swipe moves between the panes of a split, which is what the dots under
            // the card promise. Vertical drags stay the pane's own: history, or the program's wheel.
            view.onSwipe = { forward -> currentSwipe.value?.invoke(forward) }
            view.onContentBoundsChanged = { bottomRow, cellHeightPx ->
                currentContentBounds.value(bottomRow, cellHeightPx)
            }
            view.onScrolledBack = { scrolledBack.value = it }
            view.onScrollActivity = { scrollTick.value++ }
        }
    }
    // With a keyboard on the desk the pane holds the focus itself, so its keys reach the program
    // without the screen keyboard having to be raised first. The screen keyboard's turn comes from
    // a tap on the pane, which still moves the focus to its own view.
    LaunchedEffect(hardwareKeyboard) {
        if (hardwareKeyboard && !keyboard.hasFocus()) pane.requestFocus()
    }
    // Terminal taps follow the keyboard activation setting. In double-tap mode, a single tap stays
    // available to mouse-aware programs; a double tap opens the software keyboard.
    SideEffect {
        keyboard.pane = pane
        keyboard.onModifiedCommit = { text -> currentTyped.value(text.toByteArray(Charsets.UTF_8), input::flush) }
        pane.onTap = if (keyboardDoubleTap) null else ({ keyboard.showIme() })
        pane.onDoubleTap = if (keyboardDoubleTap) ({ keyboard.showIme() }) else null
    }
    // Published before the terminal view exists, so the key row can raise the keyboard at once.
    LaunchedEffect(keyboard) { currentKeyboard.value(keyboard) }
    Box(modifier) {
        AndroidView(
            factory = { keyboard },
            modifier = Modifier.fillMaxSize(),
            update = {
                it.setVoiceTyping(voiceTyping)
                it.setInputMode(keyboardInputMode)
            },
        )
        AndroidView(
            factory = { pane },
            // The view fills its whole canvas; Compose hosts Android views without clipping.
            modifier = Modifier.fillMaxSize().clipToBounds(),
            update = { view ->
                // A restored snapshot carries the desktop's default colours; the app's own are applied
                // here, so a pane never flips from the app's paper to a white one after a reconnect.
                view.theme = theme
                view.typeface = terminalTypeface
                view.fontSizeSp = 12f * fontScale
                view.hardwareKeys = hardwareKeyboard
                view.setGridFrozen(freezeGrid)
                view.session = session
            },
        )
        // Until the first snapshot there is nothing to draw; a black rectangle with no words looks
        // like a broken app, so it says what it is waiting for and offers to ask again.
        if (session == null) WaitingForPane(blockId, onRetry = { attempt++ }, Modifier.fillMaxSize())
        // Scrolled back into the history: one tap returns to the newest output. The arrow is the
        // whole label - the pane belongs to the program, and words in it would be words in its way.
        AnimatedVisibility(
            visible = showJump,
            enter = fadeIn(tween(120)),
            exit = fadeOut(tween(400)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                // Above the keyboard row and the navigation bar.
                .padding(bottom = 42.dp),
        ) {
            RoundButton(
                R.drawable.ic_arrow_downward,
                stringResource(R.string.action_jump_to_bottom),
                onClick = { pane.jumpToBottom() },
                modifier = Modifier.floating(),
                size = 44.dp,
                iconSize = 22.dp,
            )
        }
    }

    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            keyboard.pane = null
            input.flush()
            onSession(null)
            onKeyboard(null)
            session?.let { s ->
                s.transport = null
                s.clipboard = null
                s.close()
            }
            session = null
        }
    }
}

/**
 * Collects one pane's stream into its terminal: the snapshot is decoded as it arrives, its screen is
 * attached as soon as it is in, the scrollback follows behind it, and what comes after it is program
 * output. Split from [TerminalPane] so a reconnect, an abandoned snapshot and one dropped for its
 * size are tested without the screen.
 *
 * A snapshot the pane cannot show is closed here rather than left to a stream that may never end, and
 * a terminal restored from one is replaced by the next snapshot's, never shared with it.
 */
internal suspend fun collectTerminalFeeds(
    blockId: String,
    feeds: Flow<TerminalFeed>,
    currentSession: () -> TerminalSession?,
    attach: suspend (TerminalSession) -> Unit,
    onEvent: (String) -> Unit = {},
    onOutputBytes: (Int) -> Unit = {},
    decoderFactory: () -> SnapshotStream = { SnapshotStream() },
    createEmpty: () -> TerminalSession? = { TerminalSession.create(80, 24) },
    ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    // How long a picture takes to arrive is the number that says whether the tunnel under it is good
    // enough, so it is logged with the snapshot's size.
    val startedAt = SystemClock.elapsedRealtime()
    // Decoded as it arrives, so the pane shows a screen before the whole of it is in. The bytes are
    // the decoder's, which is why it is closed when the stream is done with it.
    var snapshots: SnapshotStream? = null
    var shown = false
    // Set once the snapshot is over the budget: the rest of it is skipped rather than decoded.
    var dropped = false

    // The decoder is freed off the collecting thread: a snapshot's history is megabytes, and the
    // decoder holds them. A cancelled collector must not leave one open, hence the NonCancellable.
    suspend fun closeSnapshots() {
        val abandoned = snapshots ?: return
        snapshots = null
        withContext(NonCancellable + ioDispatcher) { abandoned.close() }
    }

    // The scrollback follows the screen; restoring it a few pages at a time lets the pane be drawn
    // and typed into in between. Each batch marks the terminal changed as it lands, which is what
    // makes the next frame parse the rows and the images it added, so nothing has to be told here.
    suspend fun restoreHistory(decoder: SnapshotStream) {
        while (true) {
            val rows = withContext(ioDispatcher) { decoder.history() }
            if (rows < 0) {
                val what = if (rows == SnapshotStream.HISTORY_DONE) "scrollback restored" else "scrollback failed"
                onEvent("pane $blockId: $what after ${SystemClock.elapsedRealtime() - startedAt}ms")
                return
            }
            yield()
        }
    }

    try {
        feeds.collect { feed ->
            when (feed) {
                is TerminalFeed.Snapshot -> {
                    if (feed.start) {
                        // A snapshot opens here: what is left of the last one is not continued, so its
                        // decoder goes and nothing of it is remembered.
                        closeSnapshots()
                        shown = false
                        dropped = false
                    }
                    if (dropped) {
                        // Past the budget the rest of the snapshot is skipped: the pane keeps the
                        // screen and the scrollback restored before it.
                        if (feed.end) dropped = false
                        return@collect
                    }
                    val decoder = snapshots ?: decoderFactory().also { snapshots = it }
                    when (val state = withContext(ioDispatcher) { decoder.feed(feed.bytes) }) {
                        SnapshotStream.NOT_A_SNAPSHOT -> {
                            // These bytes are not one this build can read: nothing was restored, and
                            // the stream after them is plain output.
                            onEvent("pane $blockId: the snapshot could not be read")
                            snapshots = null
                            shown = false
                            dropped = !feed.end
                        }
                        SnapshotStream.MORE_TO_COME -> {
                            // A snapshot that ended before its screen did leaves nothing to attach.
                            if (feed.end) {
                                closeSnapshots()
                                shown = false
                                dropped = false
                            }
                        }
                        SnapshotStream.OVER_BUDGET -> {
                            onEvent("pane $blockId: snapshot over " +
                                "${SnapshotStream.MAX_BYTES / 1024 / 1024}MB, scrollback dropped")
                            snapshots = null
                            shown = false
                            dropped = !feed.end
                        }
                        else -> {
                            if (!shown) {
                                val restored = withContext(ioDispatcher) { decoder.ready() }
                                if (restored == null) {
                                    // There is no terminal to attach and none to restore history into:
                                    // the decoder has given up on this snapshot, which is done with.
                                    onEvent("pane $blockId: the snapshot did not restore")
                                    snapshots = null
                                    dropped = !feed.end
                                    return@collect
                                }
                                shown = true
                                onEvent("pane $blockId: screen after " +
                                    "${SystemClock.elapsedRealtime() - startedAt}ms")
                                attach(restored)
                            }
                            if (state == SnapshotStream.WHOLE) {
                                restoreHistory(decoder)
                                // The pane has the scrollback now, so the decoder is done with.
                                closeSnapshots()
                                shown = false
                                dropped = false
                            } else if (feed.end) {
                                // A cut snapshot ends here: the scrollback behind it was never sent.
                                closeSnapshots()
                                shown = false
                                dropped = false
                            }
                        }
                    }
                }
                is TerminalFeed.Output -> {
                    // Output is not part of a snapshot: one the stream left unfinished is over, and a
                    // size it deferred is released with it.
                    closeSnapshots()
                    shown = false
                    dropped = false
                    // No snapshot to restore: the first output makes an empty terminal so the pane
                    // works instead of waiting for a picture that was dropped for its size.
                    var active = currentSession()
                    if (active == null) {
                        active = withContext(ioDispatcher) { createEmpty() }
                        if (active != null) {
                            onEvent("pane $blockId: no snapshot, starting empty")
                            attach(active)
                        }
                    }
                    withContext(ioDispatcher) { active?.feedOutput(feed.bytes) }
                    onOutputBytes(feed.bytes.size)
                }
            }
        }
    } finally {
        withContext(NonCancellable + ioDispatcher) { snapshots?.close() }
    }
}

/** Sends what the emulator produces, and reports its grid, through the screen's callbacks. */
private fun bind(
    session: TerminalSession,
    input: InputBatcher,
    typed: androidx.compose.runtime.State<(ByteArray, () -> Unit) -> Boolean>,
    resize: androidx.compose.runtime.State<(Int, Int, Int, Int) -> Unit>,
    rawInput: androidx.compose.runtime.State<(ByteArray) -> Unit>,
    canReadClipboard: androidx.compose.runtime.State<() -> Boolean>,
    clipboardManager: ClipboardManager?,
    mainHandler: Handler,
    context: Context,
) {
    session.transport = object : TerminalSession.Transport {
        override fun sendInput(data: ByteArray) {
            if (typed.value(data, input::flush)) return
            // A swipe over a full-screen TUI turns into one mouse-wheel report per row, and each
            // report used to be its own round trip. Batching keeps the gesture attached to the finger.
            input.post(data)
        }

        override fun sendEncoded(data: ByteArray) {
            input.post(data)
        }

        override fun sendReply(data: ByteArray) {
            mainHandler.post { rawInput.value(data) }
        }

        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
            Diagnostics.event(CONN_TAG, "resize to ${columns}x$rows")
            resize.value(columns, rows, widthPixels, heightPixels)
        }
    }
    session.clipboard = object : TerminalSession.Clipboard {
        override fun write(text: String): Boolean {
            if (clipboardManager == null || text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES) {
                return false
            }
            mainHandler.post {
                val ok = runCatching {
                    clipboardManager.setPrimaryClip(ClipData.newPlainText("rex", text))
                }.isSuccess
                // Android 13+ already shows a system clipboard confirmation overlay.
                if (ok && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    toast(context, context.getString(R.string.toast_copied))
                }
            }
            return true
        }

        override fun read(): String? {
            if (!canReadClipboard.value()) return null
            return runCatching {
                val clip = clipboardManager?.primaryClip ?: return@runCatching null
                if (clip.itemCount <= 0) null else clip.getItemAt(0).coerceToText(context)?.toString()
            }.getOrNull()
        }
    }
}

private const val MAX_CLIPBOARD_BYTES = 512 * 1024

/** What a pane shows before Rex has sent its first snapshot: a line of state, and a way to ask again. */
@Composable
private fun WaitingForPane(blockId: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    var waited by remember(blockId) { mutableStateOf(false) }
    LaunchedEffect(blockId) {
        delay(PANE_WAIT_MS)
        waited = true
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                stringResource(if (waited) R.string.pane_no_picture else R.string.pane_reading),
                color = Colors.muted,
                fontSize = TextStyles.label,
            )
            if (waited) {
                Spacer(Modifier.height(Space.s))
                Text(
                    stringResource(R.string.action_retry_now),
                    color = Colors.accent,
                    fontSize = TextStyles.label,
                    modifier = Modifier.clip(RoundedCornerShape(Radius.chip))
                        .clickable(onClick = onRetry)
                        .padding(horizontal = Space.m, vertical = Space.s),
                )
            }
        }
    }
}

/**
 * How long a pane may wait for its snapshot before it offers to try again. A pane with a long
 * scrollback arrives as several megabytes, which takes a while over a tunnel, so this waits long
 * enough not to call a slow picture a missing one.
 */
private const val PANE_WAIT_MS = 12_000L

/**
 * One line a second about what a pane's stream carried, not one per chunk: a busy program sends
 * dozens a second, and the shape - bursts, and the gaps between them - is what a report about a
 * stalled or slow pane needs.
 */
private class StreamMeter(private val blockId: String) {
    private var windowStart = 0L
    private var chunks = 0
    private var bytes = 0L

    fun add(size: Int) {
        val now = SystemClock.elapsedRealtime()
        if (windowStart == 0L) windowStart = now
        chunks++
        bytes += size
        if (now - windowStart < WINDOW_MS) return
        Diagnostics.event(CONN_TAG, "pane $blockId: $chunks chunks, ${bytes / 1024} KB in ${now - windowStart}ms")
        windowStart = now
        chunks = 0
        bytes = 0
    }

    private companion object {
        const val WINDOW_MS = 1_000L
    }
}

/**
 * Coalesces terminal input produced in quick succession (wheel reports from a swipe, fast
 * typing) into one write, so a gesture does not turn into dozens of serialized round trips.
 */
private class InputBatcher(private val send: (ByteArray) -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private val buffer = ByteArrayOutputStream()
    private val flushTask = Runnable { flush() }

    fun post(data: ByteArray) {
        buffer.write(data, 0, data.size)
        if (!pending) {
            pending = true
            handler.postDelayed(flushTask, WINDOW_MS)
        }
    }

    fun flush() {
        handler.removeCallbacks(flushTask)
        pending = false
        if (buffer.size() == 0) return
        val bytes = buffer.toByteArray()
        buffer.reset()
        send(bytes)
    }

    private var pending = false

    private companion object {
        /**
         * One display frame: enough to gather the reports a frame of finger movement produces.
         * Writes are fire-and-forget, so a longer wait only delays the scrolled frame.
         */
        const val WINDOW_MS = 16L
    }
}
