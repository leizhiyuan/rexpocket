package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks the phone's terminal grid dimensions and pushes resize RPCs while this phone owns the pane.
 */
internal class PaneSizeSync(initial: TermSize = TermSize(80, 24, 8, 16)) {
    private val sizeRef = AtomicReference(initial)
    @Volatile private var lastResize: TermSize? = null

    fun update(cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) {
        val next = TermSize(
            cols.coerceIn(20, 400),
            rows.coerceIn(4, 200),
            cellWidthPx.coerceIn(1, 128),
            cellHeightPx.coerceIn(1, 128),
        )
        if (sizeRef.get() != next) {
            sizeRef.set(next)
            lastResize = null
        }
    }

    /** Forces the next [run] iteration to re-send the current size. */
    fun invalidate() {
        lastResize = null
    }

    /** Applies the phone's size to the pane whenever it changes, while this phone owns it. */
    suspend fun run(
        attached: StateFlow<Boolean>,
        canResize: () -> Boolean,
        sendResize: suspend (TermSize) -> Unit,
    ) {
        while (true) {
            val size = sizeRef.get()
            // A released pane is the desktop's, at the desktop's size. Sending ours would resize it
            // behind the user's back, which is the one thing release promises not to do.
            if (!canResize()) {
                delay(RELEASE_WAIT_MS)
                continue
            }
            if (lastResize != size) {
                try {
                    sendResize(size)
                    lastResize = size
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Nothing else starts this loop again, so it must not end here. A call cut short by
                    // a dropped connection waits for the next one, which forgets lastResize and so
                    // sends the size again; one Rex turned down is tried again in a moment.
                    if (attached.value) delay(RESIZE_RETRY_MS) else attached.first { it }
                    continue
                }
            }
            // update() forgets lastResize; nothing else changes it, so this is the wait for a new size.
            while (lastResize == size) delay(100)
        }
    }

    private companion object {
        /** Wait before a resize Rex turned down is sent again. */
        const val RESIZE_RETRY_MS = 1_000L

        /** How often a released pane looks again at whether it may resume sizing itself. */
        const val RELEASE_WAIT_MS = 250L
    }
}
