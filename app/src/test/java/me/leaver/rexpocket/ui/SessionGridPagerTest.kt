package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionGridPagerTest {

    private fun sampleView(sessionId: String, label: String = sessionId): SessionView = SessionView(
        revision = 1,
        sessionId = sessionId,
        label = label,
        activeWindowId = "win:$sessionId",
        windows = listOf(
            WindowInfo(
                id = "win:$sessionId",
                label = "tab-$sessionId",
                focusedBlockId = "block:$sessionId",
                zoomedBlockId = null,
                blocks = listOf(BlockInfo("block:$sessionId", "shell", null, null, null)),
            ),
        ),
    )

    @Test
    fun `pages use host session list when available and fall back to active view`() {
        val fallback = sampleView("s1", "Alpha")
        val stateWithList = PocketState(
            sessions = listOf(ListedSession("s1", "Alpha"), ListedSession("s2", "Beta")),
            activeSessionId = "s1",
            view = fallback,
        )
        assertEquals(listOf("s1", "s2"), sessionGridPages(stateWithList, fallback).map { it.id })

        val emptyListState = PocketState(sessions = emptyList(), activeSessionId = "s1", view = fallback)
        assertEquals(listOf(ListedSession("s1", "Alpha")), sessionGridPages(emptyListState, fallback))
    }

    @Test
    fun `page resolution preserves tracked session across insertions and removals`() {
        val pages = listOf(ListedSession("s1", "A"), ListedSession("s2", "B"), ListedSession("s3", "C"))
        assertEquals(1, resolveSessionGridPageIndex(pages, trackedSessionId = "s2", fallbackIndex = 0))

        // Earlier session removed: tracked session shifts from index 1 to index 0.
        val afterEarlierRemoved = listOf(ListedSession("s2", "B"), ListedSession("s3", "C"))
        assertEquals(0, resolveSessionGridPageIndex(afterEarlierRemoved, trackedSessionId = "s2", fallbackIndex = 1))

        // Tracked session itself removed (last item): clamp cleanly to new last index.
        val afterTrackedRemoved = listOf(ListedSession("s1", "A"), ListedSession("s2", "B"))
        assertEquals(1, resolveSessionGridPageIndex(afterTrackedRemoved, trackedSessionId = "s3", fallbackIndex = 2))
    }

    @Test
    fun `session view lookup never leaks active session view onto another session page`() {
        val view1 = sampleView("s1", "Alpha")
        val view2 = sampleView("s2", "Beta")
        val state = PocketState(
            activeSessionId = "s1",
            view = view1,
            views = mapOf("s1" to view1, "s2" to view2),
        )
        assertEquals(view1, sessionGridViewFor(state, view1, "s1"))
        assertEquals(view2, sessionGridViewFor(state, view1, "s2"))
        assertNull(sessionGridViewFor(state, view1, "s3"))
    }
}
