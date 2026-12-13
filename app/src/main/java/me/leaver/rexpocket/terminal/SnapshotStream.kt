package me.leaver.rexpocket.terminal

/**
 * A pane's snapshot, decoded as its bytes arrive: libghostty reads the screen out of the first part of
 * it and the scrollback out of the rest, so the pane opens without waiting for its history and holds
 * none of the snapshot's bytes itself.
 *
 * Not thread-safe: one reader feeds it, in order, and takes the pieces out on the same thread.
 */
internal class SnapshotStream(private val maxBytes: Long = MAX_BYTES) : AutoCloseable {
    private var decoder = GhosttyVt.nativeDecoderNew()
    private var received = 0L

    /**
     * Adds the snapshot bytes that arrived: [MORE_TO_COME] while the screen is still to come,
     * [SCREEN_IN] once it is in, [WHOLE] once the whole snapshot is, [NOT_A_SNAPSHOT] when these
     * bytes are not one this build can read.
     */
    fun feed(bytes: ByteArray): Int {
        val handle = decoder
        if (handle == 0L) return NOT_A_SNAPSHOT
        received += bytes.size
        // A pane's history is not worth unbounded memory: past the budget the rest of the snapshot is
        // skipped, and the pane keeps the screen with whatever scrollback had been restored by then.
        if (received > maxBytes) {
            close()
            return OVER_BUDGET
        }
        val state = GhosttyVt.nativeDecoderFeed(handle, bytes, bytes.size)
        // A snapshot that cannot be read leaves nothing to decode; the pane takes plain output instead.
        if (state == NOT_A_SNAPSHOT) close()
        return state
    }

    /** The terminal restored through the screen, its scrollback still to come; null before it is in. */
    fun ready(): TerminalSession? {
        val handle = decoder
        if (handle == 0L) return null
        val restored = GhosttyVt.nativeDecoderReady(handle)
        if (restored == 0L) {
            close()
            return null
        }
        return TerminalSession.restored(restored)
    }

    /**
     * Restores up to [maxPages] pages of the scrollback: the rows they added, [HISTORY_DONE] once it is
     * all there, or [HISTORY_FAILED]. The terminal from [ready] keeps whatever was restored.
     */
    fun history(maxPages: Int = PAGES_PER_CALL): Int {
        val handle = decoder
        if (handle == 0L) return HISTORY_DONE
        val rows = GhosttyVt.nativeDecoderNext(handle, maxPages)
        if (rows == HISTORY_FAILED) close()
        return rows
    }

    override fun close() {
        val handle = decoder
        decoder = 0L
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