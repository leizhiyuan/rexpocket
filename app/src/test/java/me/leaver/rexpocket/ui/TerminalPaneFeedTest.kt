package me.leaver.rexpocket.ui

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.leaver.rexpocket.core.TerminalFeed
import me.leaver.rexpocket.terminal.SnapshotStream
import me.leaver.rexpocket.terminal.TerminalSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a pane does with the pieces of its stream, with the screen taken out of it: a reconnect, a
 * snapshot dropped for its size, one the stream abandoned, and one that cannot be restored at all.
 */
class TerminalPaneFeedTest {
    private val stream = requireNotNull(javaClass.getResourceAsStream("/rex-stream.bin")) { "no stream" }
        .readBytes()

    /** The snapshot the stream opens with, byte for byte. */
    private val snapshot = stream.copyOfRange(0, SNAPSHOT_BYTES)

    @Test
    fun aReconnectAfterAWholeSnapshotAttachesANewTerminalAndRestoresItsHistory() = runBlocking {
        val pane = Pane()
        try {
            pane.collect(
                flowOf(
                    // The screen arrives first, and the pane shows it before the rest of it is in.
                    TerminalFeed.Snapshot(snapshot.copyOfRange(0, SNAPSHOT_READY_BYTES), start = true, end = false),
                    TerminalFeed.Snapshot(snapshot.copyOfRange(SNAPSHOT_READY_BYTES, snapshot.size), end = true),
                    // The stream started over: Rex sent the pane's snapshot again.
                    TerminalFeed.Snapshot(snapshot, start = true, end = true),
                ),
            )

            assertEquals("one terminal per snapshot", 2, pane.attached.size)
            val first = pane.attached[0]
            val second = pane.attached[1]
            assertNotSame("the reconnect must not share the old terminal", first, second)
            assertNull("the terminal it replaced is closed", first.frame())
            assertTrue("the new terminal is on screen", second.frame() != null)
            assertSame("the new terminal is the pane's", second, pane.session)
            assertEquals(
                "the history of both snapshots was restored",
                2,
                pane.events.count { it.contains("scrollback restored") },
            )
        } finally {
            pane.attached.forEach { it.close() }
        }
    }

    @Test
    fun aSnapshotOverTheBudgetDoesNotDropTheNextOneAfterOutput() = runBlocking {
        // The first decoder is given a budget of one byte, so the first snapshot goes over it.
        val pane = Pane(budgets = longArrayOf(1L, SnapshotStream.MAX_BYTES))
        try {
            pane.collect(
                flowOf(
                    TerminalFeed.Snapshot(snapshot, start = true, end = false),
                    TerminalFeed.Output("hello".toByteArray()),
                    // A new snapshot starts over: what was dropped belongs to the stream before it.
                    TerminalFeed.Snapshot(snapshot, start = true, end = true),
                ),
            )

            assertEquals("the dropped snapshot, then the restored one", 2, pane.attached.size)
            val restored = pane.attached[1]
            assertSame("the restored terminal is the pane's", restored, pane.session)
            assertTrue("the new snapshot restored a screen", restored.frame() != null)
            assertEquals(
                "the snapshot over the budget was skipped",
                1,
                pane.events.count { it.contains("scrollback dropped") },
            )
            assertEquals(
                "the new snapshot restored its history",
                1,
                pane.events.count { it.contains("scrollback restored") },
            )
        } finally {
            pane.attached.forEach { it.close() }
        }
    }

    @Test
    fun aSnapshotOverTheBudgetDoesNotDropTheNextOneWithoutOutputBetween() = runBlocking {
        val pane = Pane(budgets = longArrayOf(1L, SnapshotStream.MAX_BYTES))
        try {
            pane.collect(
                flowOf(
                    // Dropped for its size, and the stream never said it had ended.
                    TerminalFeed.Snapshot(snapshot, start = true, end = false),
                    // The next snapshot starts over: it must be restored, not skipped with the rest of
                    // the dropped one.
                    TerminalFeed.Snapshot(snapshot, start = true, end = true),
                ),
            )

            assertEquals("only the new snapshot attaches", 1, pane.attached.size)
            val restored = pane.attached.single()
            assertSame("the restored terminal is the pane's", restored, pane.session)
            assertTrue("the new snapshot restored a screen", restored.frame() != null)
            assertEquals(
                "the new snapshot restored its history",
                1,
                pane.events.count { it.contains("scrollback restored") },
            )
        } finally {
            pane.attached.forEach { it.close() }
        }
    }

    @Test
    fun aSnapshotTheStreamAbandonsIsClosedAndTheSizeItDeferredIsReleased() = runBlocking {
        // The view sizes the pane while the snapshot's history is still to come, so the size waits.
        val pane = Pane(onAttach = { it.resize(40, 12, 8, 16) })
        try {
            pane.collect(
                flowOf(
                    // The screen is in, and the scrollback behind it is never sent: the next thing the
                    // stream carries is program output.
                    TerminalFeed.Snapshot(snapshot.copyOfRange(0, SNAPSHOT_READY_BYTES), start = true, end = false),
                    TerminalFeed.Output("hi".toByteArray()),
                ),
            )

            // The decoder the abandoned snapshot left behind is freed with it, not left holding the
            // snapshot's bytes for a history that will never come.
            assertEquals(SnapshotStream.NOT_A_SNAPSHOT, pane.decoders.single().feed(snapshot))

            val session = requireNotNull(pane.session) { "no session" }
            val frame = requireNotNull(session.frame()) { "no frame" }
            assertEquals("the size that waited for the history is applied", 40, frame.columns)
            assertEquals(12, frame.rows)
            assertEquals("the output reached the kept pane", 2, pane.outputBytes)
            val text = (0 until frame.rows).joinToString("\n") { frame.rowText(it).orEmpty() }
            assertTrue("the output is on screen: $text", text.contains("hi"))
        } finally {
            pane.attached.forEach { it.close() }
        }
    }

    @Test
    fun aSnapshotThatCannotBeRestoredIsNotWaitedOnForItsHistory() = runBlocking {
        val pane = Pane()
        try {
            // A snapshot whose screen is not in it: the decoder knows where it ends, but has nothing
            // to restore, so there is no terminal to put a scrollback behind.
            pane.collect(flowOf(TerminalFeed.Snapshot(snapshotWithoutAScreen(), start = true, end = true)))

            assertTrue("no terminal was attached", pane.attached.isEmpty())
            assertTrue(
                "nothing was restored for a pane that never showed: ${pane.events}",
                pane.events.none { it.contains("scrollback restored") },
            )
            assertTrue("the failure is logged: ${pane.events}", pane.events.any { it.contains("did not restore") })
            assertEquals(SnapshotStream.NOT_A_SNAPSHOT, pane.decoders.single().feed(snapshot))
        } finally {
            pane.attached.forEach { it.close() }
        }
    }

    /**
     * A snapshot with no READY record in it: the framing says where it ends, so the decoder takes all
     * of it, but there is no screen the pane could be restored from.
     */
    private fun snapshotWithoutAScreen(): ByteArray =
        "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + record(1, "terminal") + record(6, "")

    private fun record(tag: Int, payload: String): ByteArray {
        val body = payload.toByteArray()
        val size = body.size
        return byteArrayOf(tag.toByte(), 0) +
            byteArrayOf(size.toByte(), (size shr 8).toByte(), (size shr 16).toByte(), (size shr 24).toByte()) +
            byteArrayOf(0, 0, 0, 0) + body
    }

    /**
     * A pane's worth of [collectTerminalFeeds], with the screen taken out: what it attached, what it
     * logged, and the decoders it was given.
     */
    private class Pane(
        /** The budget each decoder is made with, in the order the snapshots ask for one. */
        private val budgets: LongArray = longArrayOf(SnapshotStream.MAX_BYTES),
        /** What the view does to a terminal as it is attached, such as sizing it. */
        private val onAttach: (TerminalSession) -> Unit = {},
    ) {
        val attached = mutableListOf<TerminalSession>()
        val events = mutableListOf<String>()
        val decoders = mutableListOf<SnapshotStream>()
        var outputBytes = 0
            private set
        var session: TerminalSession? = null
            private set

        private var made = 0

        suspend fun collect(feeds: Flow<TerminalFeed>) = collectTerminalFeeds(
            blockId = "block",
            feeds = feeds,
            currentSession = { session },
            attach = { terminal ->
                val previous = session
                session = terminal
                attached += terminal
                onAttach(terminal)
                // The screen swaps the old emulator for the new one and drops the old one.
                previous?.close()
            },
            onEvent = { events += it },
            onOutputBytes = { outputBytes += it },
            decoderFactory = {
                SnapshotStream(budgets[minOf(made++, budgets.size - 1)]).also { decoders += it }
            },
        )
    }

    private companion object {
        /** The snapshot at the start of the stream, as the decoder sees it. */
        const val SNAPSHOT_BYTES = 1260

        /** Where READY ends in it: after the terminal, screen, page and continuation records. */
        const val SNAPSHOT_READY_BYTES = 1234
    }
}
