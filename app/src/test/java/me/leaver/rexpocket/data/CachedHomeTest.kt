package me.leaver.rexpocket.data

import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedHomeTest {
    private val session = ListedSession("s", "work")
    private val panes = listOf("a", "b").map { BlockInfo(it, "private", null, null, "owner") }
    private val tab = WindowInfo("w", "build", "b", null, panes)
    private val view = SessionView(5, session.id, session.label, "w", listOf(tab))
    private val cache = CachedHome(listOf(session), mapOf(session.id to view))

    @Test
    fun diskCacheRestoresRowsWithoutPaneContentsOrOwnership() {
        val raw = cache.encode()
        assertFalse(raw.contains("private"))
        assertFalse(raw.contains("owner"))
        val restored = CachedHome.decode(raw)
        assertEquals(cache.sessions, restored.sessions)
        val window = restored.views.getValue("s").windows.single()
        assertEquals("build", window.label)
        assertEquals(listOf("a", "b"), window.blocks.map { it.id })
    }

    @Test
    fun partialBootstrapKeepsRowsUntilFreshEvenWhenTheNewViewIsEmpty() {
        val state = PocketState(phase = Phase.Live, sessions = listOf(session))
        assertEquals(cache, cache.refreshed(state))
        val fresh = state.copy(views = mapOf("s" to view.copy(windows = emptyList())), viewsRefreshed = setOf("s"))
        assertTrue(cache.refreshed(fresh).views.getValue("s").windows.isEmpty())
        assertEquals(CachedHome(), cache.refreshed(state.copy(sessions = emptyList())))
    }

    @Test
    fun refreshedStripsVolatileViewFieldsSoUnrelatedChangesStayEqual() {
        val state = PocketState(
            phase = Phase.Live,
            sessions = listOf(session),
            views = mapOf("s" to view),
            viewsRefreshed = setOf("s"),
        )
        val first = CachedHome().refreshed(state)
        val firstView = first.views.getValue("s")
        assertEquals(0L, firstView.revision)
        assertEquals(null, firstView.activeWindowId)
        assertEquals(null, firstView.windows.single().focusedBlockId)
        assertEquals(listOf("", ""), firstView.windows.single().blocks.map { it.label })
        assertEquals(listOf(null, null), firstView.windows.single().blocks.map { it.owner })

        val movedFocus = view.copy(
            revision = 9,
            activeWindowId = "w",
            windows = listOf(
                tab.copy(
                    focusedBlockId = "a",
                    blocks = listOf("a", "b").map { BlockInfo(it, "changed", "creator", null, "other") },
                ),
            ),
        )
        val second = first.refreshed(state.copy(views = mapOf("s" to movedFocus)))
        assertEquals(first, second)
    }

    @Test
    fun oldSessionOnlyCacheAndMalformedDataAreSafe() {
        val old = CachedHome.decode("""[{"id":"s","label":"work"}]""")
        assertEquals(listOf(session), old.sessions)
        assertTrue(old.views.isEmpty())
        assertEquals(CachedHome(), CachedHome.decode("["))

        val malformed = CachedHome.decode(
            """[{"id":"s","label":"work","tabs":[{"id":"","label":"bad","panes":["a"]},{"id":"w","label":"ok","panes":["", "  ", "p1"]}]}]""",
        )
        val tabOnly = malformed.views.getValue("s").windows.single()
        assertEquals("w", tabOnly.id)
        assertEquals(listOf("p1"), tabOnly.blocks.map { it.id })
    }
}
