package me.leaver.rexpocket.terminal

import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The budget that keeps a pane's scrollback from costing unbounded memory, and the terms on which the
 * decoder lends its terminal out: no resize behind the pages it is still restoring, no terminal freed
 * from under it.
 */
class SnapshotStreamTest {
    private val sessions = mutableListOf<TerminalSession>()

    @After
    fun close() = sessions.forEach { it.close() }

    private val stream = requireNotNull(javaClass.getResourceAsStream("/rex-stream.bin")) { "no stream" }
        .readBytes()
    private val snapshot = stream.copyOfRange(0, SNAPSHOT_BYTES)

    private fun TerminalSession.frameOf(): TerminalFrame = requireNotNull(frame()) { "no frame" }

    @Test
    fun aSnapshotOverTheBudgetKeepsItsScreenAndDropsTheRest() {
        // One byte short of the snapshot, so the last byte of it is what goes over the budget.
        val decoder = SnapshotStream(maxBytes = snapshot.size - 1L)
        try {
            assertEquals(
                SnapshotStream.SCREEN_IN,
                decoder.feed(snapshot.copyOfRange(0, snapshot.size - 1)),
            )
            assertNotNull("the screen should be kept", decoder.ready())

            assertEquals(
                SnapshotStream.OVER_BUDGET,
                decoder.feed(snapshot.copyOfRange(snapshot.size - 1, snapshot.size)),
            )
            // Its decoder is freed with the rest of the snapshot: there is nothing more to restore.
            assertNull(decoder.ready())
            assertEquals(SnapshotStream.HISTORY_DONE, decoder.history())
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aSizeGivenWhileTheHistoryIsRestoringIsAppliedWhenItIsDone() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.WHOLE, decoder.feed(snapshot))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session
            var changes = 0
            session.onChanged = { changes++ }
            assertEquals(80, session.frameOf().columns)

            // The decoder still writes pages into the emulator, so the size waits rather than reflowing
            // the grid the pages are restored into.
            session.resize(40, 12, 8, 16)
            assertEquals("the grid must not move under the decoder", 80, session.frameOf().columns)
            assertEquals("nothing is drawn for a size that has not been taken", 0, changes)

            // Once the history is in, the size the pane was given lands.
            var rows = decoder.history()
            while (rows >= 0) rows = decoder.history()

            assertEquals(40, session.frameOf().columns)
            assertEquals(12, session.frameOf().rows)
            assertTrue("the pane is told it changed", changes > 0)
            // What the screen had is still on it: the pages behind it were dropped, not it.
            val text = session.frameOf().rowText(0)
            assertTrue("the screen kept its line: $text", text.contains("λ🦀"))
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aSizeGivenWhileTheHistoryIsRestoringIsAppliedWhenTheSnapshotIsDropped() {
        val decoder = SnapshotStream(maxBytes = snapshot.size - 1L)
        try {
            assertEquals(SnapshotStream.SCREEN_IN, decoder.feed(snapshot.copyOfRange(0, snapshot.size - 1)))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session
            session.resize(40, 12, 8, 16)
            assertEquals("the grid must not move under the decoder", 80, session.frameOf().columns)

            // Past the budget the decoder is freed with the rest of the snapshot; the size it kept
            // waiting for is applied to the pane it left behind.
            assertEquals(
                SnapshotStream.OVER_BUDGET,
                decoder.feed(snapshot.copyOfRange(snapshot.size - 1, snapshot.size)),
            )
            assertEquals(40, session.frameOf().columns)
            assertEquals(12, session.frameOf().rows)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aSizeGivenWhileTheHistoryIsRestoringIsAppliedWhenTheDecoderIsClosed() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.WHOLE, decoder.feed(snapshot))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session
            var changes = 0
            session.onChanged = { changes++ }
            session.resize(40, 12, 8, 16)
            assertEquals("the grid must not move under the decoder", 80, session.frameOf().columns)

            // The stream abandoned the snapshot: its history will never be restored, so the size waits
            // no longer.
            decoder.close()

            assertEquals(40, session.frameOf().columns)
            assertEquals(12, session.frameOf().rows)
            assertEquals("the pane is told it changed once", 1, changes)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun theRowsTheHistoryAddsAreParsedAgainRatherThanReadOffTheFrameTheyReplaced() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.WHOLE, decoder.feed(snapshot))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session
            var changes = 0
            session.onChanged = { changes++ }
            val before = session.frame()
            assertNotNull(before)
            assertSame("nothing has changed yet", before, session.frame())

            // Each batch of pages changes the emulator behind the frame, the images it carries too, so
            // the version is bumped as it lands and the next read parses the terminal again.
            var rows = decoder.history()
            while (rows >= 0) rows = decoder.history()

            assertNotSame("the frame is parsed again once the history landed", before, session.frame())
            assertTrue("the pane is told it changed", changes > 0)
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aSnapshotWhoseScreenWasNeverShownHasNoHistoryToRestoreInto() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.SCREEN_IN, decoder.feed(snapshot.copyOfRange(0, SNAPSHOT_READY_BYTES)))
            // The terminal is only lent to the decoder once the screen is in: without one there is
            // nothing the pages could be restored into.
            assertEquals(SnapshotStream.HISTORY_FAILED, decoder.history())
            assertNull(decoder.ready())
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aPaneClosedUnderTheHistoryLeavesTheDecoderNothingToWriteInto() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.WHOLE, decoder.feed(snapshot))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session

            // Closing the pane frees the decoder first: it borrows the terminal while it restores the
            // history, so a page written after the terminal was freed would be written into nothing.
            session.close()
            assertEquals(SnapshotStream.HISTORY_DONE, decoder.history())
            assertNull(decoder.ready())
        } finally {
            decoder.close()
        }
    }

    @Test
    fun aPaneDrawnAndResizedWhileItsHistoryLandsComesThroughCleanly() {
        val decoder = SnapshotStream()
        try {
            assertEquals(SnapshotStream.WHOLE, decoder.feed(snapshot))
            val session = requireNotNull(decoder.ready()) { "did not restore" }
            sessions += session
            val failure = AtomicReference<Throwable?>(null)
            fun spawn(name: String, block: () -> Unit) = Thread({
                try {
                    block()
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }, name).apply { start() }

            // The history lands on a worker, the pane is drawn and resized as the view does it, and the
            // pane is closed under both: they share one lock, so no page is written into a freed
            // terminal and no grid is read while it is being written.
            val history = spawn("history") {
                var rows = decoder.history()
                while (rows >= 0) rows = decoder.history()
            }
            val drawing = spawn("drawing") {
                repeat(2_000) {
                    session.frame()
                    session.resize(80, 24, 8, 16)
                    session.resize(93, 31, 8, 16)
                }
            }
            val closing = spawn("closing") {
                session.close()
                decoder.close()
            }
            listOf(history, drawing, closing).forEach { it.join(10_000) }

            assertFalse("a thread is still running", history.isAlive || drawing.isAlive || closing.isAlive)
            assertNull("a thread failed: ${failure.get()}", failure.get())
            assertEquals("the decoder has nothing left to restore", SnapshotStream.HISTORY_DONE, decoder.history())
        } finally {
            decoder.close()
        }
    }

    private companion object {
        /** The snapshot at the start of the stream, as the decoder sees it. */
        const val SNAPSHOT_BYTES = 1260

        /** Where READY ends in it: after the terminal, screen, page and continuation records. */
        const val SNAPSHOT_READY_BYTES = 1234
    }
}
