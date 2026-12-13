package me.leaver.rexpocket.terminal

/**
 * A pane's snapshot, decoded as its bytes arrive: libghostty reads the screen out of the first part of
 * it and the scrollback out of the rest, so the pane opens without waiting for its history and holds
 * none of the snapshot's bytes itself.
 *
 * A pane's stream and the thread that draws it are not the same one: bytes arrive on a worker, the
 * screen is read on the main thread, and the history is restored from whichever thread has the time.
 * The decoder lends the terminal from [ready] to itself until the history is in, writing the pages
 * into it, so every use of either takes [lock] - the same lock the restored [TerminalSession] guards
 * its emulator with. A terminal restored from this snapshot is never resized behind its scrollback
 * (see [TerminalSession.PendingResize]), and is never freed under a decoder still writing into it
 * (see [TerminalSession.close]).
 */
internal class SnapshotStream(private val maxBytes: Long = MAX_BYTES) : AutoCloseable {
    private val lock = Any()
    private var decoder = GhosttyVt.nativeDecoderNew()
    private var received = 0L

    /** The terminal restored through [ready]: its scrollback is still to be written into it. */
    private var target: TerminalSession? = null

    /**
     * Adds the snapshot bytes that arrived: [MORE_TO_COME] while the screen is still to come,
     * [SCREEN_IN] once it is in, [WHOLE] once the whole snapshot is, [NOT_A_SNAPSHOT] when these
     * bytes are not one this build can read.
     */
    fun feed(bytes: ByteArray): Int {
        var session: TerminalSession? = null
        var applied: TerminalSession.PendingResize? = null
        val state = synchronized(lock) {
            val handle = decoder
            if (handle == 0L) return NOT_A_SNAPSHOT
            received += bytes.size
            // A pane's history is not worth unbounded memory: past the budget the rest of the snapshot
            // is skipped, and the pane keeps the screen with whatever scrollback had been restored by then.
            val result = if (received > maxBytes) {
                OVER_BUDGET
            } else {
                GhosttyVt.nativeDecoderFeed(handle, bytes, bytes.size)
            }
            // A snapshot that cannot be read, or one past the budget, leaves nothing to decode: the
            // pane takes plain output instead, and a size that waited for the history is applied now.
            if (result == OVER_BUDGET || result == NOT_A_SNAPSHOT) {
                session = target
                closeDecoderLocked()
                applied = session?.finishHistoryLocked()
            }
            result
        }
        applied?.let { session?.afterResize(it) }
        return state
    }

    /** The terminal restored through the screen, its scrollback still to come; null before it is in. */
    fun ready(): TerminalSession? {
        val restored = synchronized(lock) {
            val handle = decoder
            if (handle == 0L || target != null) return null
            val terminal = GhosttyVt.nativeDecoderReady(handle)
            if (terminal == 0L) {
                closeDecoderLocked()
                return null
            }
            TerminalSession.restored(terminal, decoder = this, lock = lock)?.also { target = it }
        }
        return restored
    }

    /**
     * Restores up to [maxPages] pages of the scrollback: the rows they added, [HISTORY_DONE] once it is
     * all there, or [HISTORY_FAILED]. The terminal from [ready] keeps whatever was restored.
     */
    fun history(maxPages: Int = PAGES_PER_CALL): Int {
        var session: TerminalSession? = null
        var progress = false
        var applied: TerminalSession.PendingResize? = null
        val rows = synchronized(lock) {
            val handle = decoder
            if (handle == 0L) return HISTORY_DONE
            val restored = target
            when {
                restored == null -> {
                    // Nothing was restored through the screen, so there is no scrollback to put anywhere.
                    closeDecoderLocked()
                    HISTORY_FAILED
                }
                restored.isClosedLocked() -> {
                    // The pane was closed under the history: the pages have nowhere to go.
                    closeDecoderLocked()
                    HISTORY_DONE
                }
                else -> {
                    session = restored
                    val result = GhosttyVt.nativeDecoderNext(handle, maxPages)
                    // The rows and the images the pages added are new to the frame, which caches the
                    // whole picture: the version is what makes it parse them instead of the old one.
                    restored.markChangedLocked()
                    if (result >= 0) {
                        progress = true
                    } else {
                        closeDecoderLocked()
                        applied = restored.finishHistoryLocked()
                        progress = applied == null
                    }
                    result
                }
            }
        }
        if (progress) session?.notifyChanged()
        applied?.let { session?.afterResize(it) }
        return rows
    }

    override fun close() {
        var session: TerminalSession? = null
        var applied: TerminalSession.PendingResize? = null
        synchronized(lock) {
            session = target
            closeDecoderLocked()
            applied = session?.finishHistoryLocked()
        }
        applied?.let { session?.afterResize(it) }
    }

    /**
     * Frees the decoder and forgets the terminal it lent itself, all under [lock]. The terminal itself
     * outlives it: it is the pane's once [ready] has handed it over.
     */
    internal fun closeDecoderLocked() {
        val handle = decoder
        decoder = 0L
        target = null
        if (handle != 0L) GhosttyVt.nativeDecoderFree(handle)
    }

    companion object {
        /** Not enough has arrived to decode the screen yet. */
        const val MORE_TO_COME = 0

        /** The screen has arrived, and the terminal can be shown. */
        const val SCREEN_IN = 1

        /** All of the snapshot has arrived: the scrollback can be restored behind the screen. */
        const val WHOLE = 2

        /** These bytes are not a snapshot this build can read. */
        const val NOT_A_SNAPSHOT = -1

        /** The snapshot is past [MAX_BYTES]: its decoder is freed and the rest of it is skipped. */
        const val OVER_BUDGET = -3

        /** How much of a snapshot is worth carrying: past this much, the scrollback is dropped. */
        const val MAX_BYTES = 48L * 1024 * 1024

        /** The scrollback has all been restored. */
        const val HISTORY_DONE = -1

        /** The scrollback cannot be read. */
        const val HISTORY_FAILED = -2

        /** Pages to restore per call: enough to be cheap, few enough to draw between them. */
        const val PAGES_PER_CALL = 16
    }
}
