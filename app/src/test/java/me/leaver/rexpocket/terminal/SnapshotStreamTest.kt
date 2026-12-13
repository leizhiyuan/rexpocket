package me.leaver.rexpocket.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The budget that keeps a pane's scrollback from costing unbounded memory. */
class SnapshotStreamTest {
    private val snapshot = requireNotNull(javaClass.getResourceAsStream("/rex-stream.bin")) { "no stream" }
        .readBytes()
        .copyOfRange(0, SNAPSHOT_BYTES)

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

    private companion object {
        /** The snapshot at the start of the stream, as the decoder sees it. */
        const val SNAPSHOT_BYTES = 1260
    }
}