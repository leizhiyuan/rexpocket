package me.leaver.rexpocket.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResizePanesStoreTest {
    @Test
    fun updatesPerSessionAndRemovesEntryWhenEmpty() {
        val first = updateResizePanes(null, "s1", "p1", enabled = true)
        val second = updateResizePanes(first, "s1", "p2", enabled = true)
        val third = updateResizePanes(second, "s2", "p3", enabled = true)

        val decoded = decodeResizePanes(third)
        assertEquals(setOf("p1", "p2"), decoded["s1"])
        assertEquals(setOf("p3"), decoded["s2"])

        val afterDisableP1 = updateResizePanes(third, "s1", "p1", enabled = false)
        assertEquals(setOf("p2"), decodeResizePanes(afterDisableP1)["s1"])

        val afterDisableP2 = updateResizePanes(afterDisableP1, "s1", "p2", enabled = false)
        assertFalse("s1" in decodeResizePanes(afterDisableP2))
        assertEquals(setOf("p3"), decodeResizePanes(afterDisableP2)["s2"])

        val empty = updateResizePanes(afterDisableP2, "s2", "p3", enabled = false)
        assertNull(empty)
    }

    @Test
    fun preservesIdsContainingColons() {
        val raw = updateResizePanes(null, "sess:1", "pane:a:b", enabled = true)
        val decoded = decodeResizePanes(raw)
        assertTrue("pane:a:b" in decoded["sess:1"].orEmpty())
    }

    @Test
    fun prunesDestroyedSessionsWhileKeepingAliveAndCurrentSession() {
        var raw = updateResizePanes(null, "dead", "p1", enabled = true)
        raw = updateResizePanes(raw, "alive", "p2", enabled = true)
        raw = updateResizePanes(raw, "current", "p3", enabled = true)

        val pruned = pruneResizePanes(raw, aliveSessions = listOf("alive"), keepSessionId = "current")
        val decoded = decodeResizePanes(pruned)
        assertFalse("dead" in decoded)
        assertEquals(setOf("p2"), decoded["alive"])
        assertEquals(setOf("p3"), decoded["current"])

        assertNull(pruneResizePanes(pruned, aliveSessions = emptyList(), keepSessionId = "other"))
    }
}
