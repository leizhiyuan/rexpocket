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
    fun oldSessionOnlyCacheAndMalformedDataAreSafe() {
        val old = CachedHome.decode("""[{"id":"s","label":"work"}]""")
        assertEquals(listOf(session), old.sessions)
        assertTrue(old.views.isEmpty())
        assertEquals(CachedHome(), CachedHome.decode("["))
    }
}
