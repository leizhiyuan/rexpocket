package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.BlockInfo
import me.leaver.rexpocket.core.Phase
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SessionView
import me.leaver.rexpocket.core.WindowInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the terminal screen has nothing left to show and should return to the session list.
 * Destroying one session while another exists clears `view` briefly while the next session opens;
 * that transition must keep the terminal open rather than bouncing the user back to Home.
 */
class TerminalRouteTest {
    @Test
    fun `a pending open yields to a different tab session or host`() {
        val pending = Opening.Existing("host-a", "session-a", "tab-a")
        assertTrue(pending.blocks(pending.copy()))
        assertFalse(pending.blocks(pending.copy(windowId = "tab-b")))
        assertFalse(pending.blocks(Opening.Existing("host-a", "session-b")))
        assertFalse(pending.blocks(pending.copy(hostId = "host-b")))
    }

    @Test
    fun `notification panes in the same session are distinct navigation targets`() {
        val pending = Opening.Existing("host-a", "session-a", blockId = "pane-a")
        assertTrue(pending.blocks(pending.copy()))
        assertFalse(pending.blocks(pending.copy(blockId = "pane-b")))
        assertFalse(pending.blocks(pending.copy(hostId = "host-b")))
        assertFalse(pending.blocks(Opening.Existing("host-a", "session-a")))
    }

    @Test
    fun `opening an existing session can yield to a create`() {
        val pending = Opening.Existing("host-a", "session-a")
        assertFalse(pending.blocks(Opening.New("host-a")))
        assertFalse(pending.blocks(Opening.NewTab("host-a", "session-a")))
        assertFalse(pending.blocks(Opening.New("host-b")))
    }

    @Test
    fun `creating a session or tab cannot be superseded by another tap`() {
        for (pending in listOf(Opening.New("host-a"), Opening.NewTab("host-a", "session-a"))) {
            assertTrue(pending.blocks(pending))
            assertTrue(pending.blocks(Opening.Existing("host-a", "session-b")))
            assertTrue(pending.blocks(Opening.NewTab("host-b", "session-b")))
        }
    }

    @Test
    fun `browsing home cancels an auto-restore or an open session`() {
        assertTrue(shouldCancelOnBrowse(Route.Home, opening = null, navigationActive = true, terminalWasOpen = false))
        assertTrue(shouldCancelOnBrowse(Route.Home, opening = null, navigationActive = false, terminalWasOpen = true))
        assertTrue(
            shouldCancelOnBrowse(
                Route.Home,
                opening = Opening.Existing("host-a", "session-a"),
                navigationActive = true,
                terminalWasOpen = false,
            ),
        )
    }

    @Test
    fun `browsing home never cancels a create that already reached rex`() {
        for (opening in listOf(Opening.New("host-a"), Opening.NewTab("host-a", "session-a"))) {
            assertFalse(shouldCancelOnBrowse(Route.Home, opening, navigationActive = true, terminalWasOpen = false))
            assertFalse(shouldCancelOnBrowse(Route.Home, opening, navigationActive = false, terminalWasOpen = true))
        }
    }

    @Test
    fun `browsing home does not cancel on the wide-screen terminal route`() {
        assertFalse(shouldCancelOnBrowse(Route.Term, opening = null, navigationActive = true, terminalWasOpen = true))
        assertFalse(
            shouldCancelOnBrowse(
                Route.Term,
                opening = Opening.Existing("host-a", "session-a"),
                navigationActive = true,
                terminalWasOpen = false,
            ),
        )
    }

    @Test
    fun `browsing a settled home does not retire another terminal generation`() {
        assertFalse(shouldCancelOnBrowse(Route.Home, opening = null, navigationActive = false, terminalWasOpen = false))
    }

    private fun view(sessionId: String, blocks: List<String>): SessionView = SessionView(
        revision = 1,
        sessionId = sessionId,
        label = sessionId,
        activeWindowId = "win:1",
        windows = listOf(
            WindowInfo(
                id = "win:1",
                label = "tab",
                focusedBlockId = blocks.firstOrNull(),
                zoomedBlockId = null,
                blocks = blocks.map { BlockInfo(it, it, null, null, null) },
            ),
        ),
    )

    @Test
    fun `leaves terminal when live and no active session remains`() {
        val state = PocketState(phase = Phase.Live, activeSessionId = null, view = null)
        assertTrue(shouldLeaveTerminal(state))
    }

    @Test
    fun `leaves terminal when live and the active session view has no panes`() {
        val state = PocketState(
            phase = Phase.Live,
            activeSessionId = "session:1",
            view = view("session:1", emptyList()),
        )
        assertTrue(shouldLeaveTerminal(state))
    }

    @Test
    fun `stays on terminal while switching to the next session after destroy`() {
        val state = PocketState(
            phase = Phase.Live,
            activeSessionId = "session:2",
            view = null,
        )
        assertFalse(shouldLeaveTerminal(state))
    }

    @Test
    fun `stays on terminal while view still belongs to a previous session`() {
        val state = PocketState(
            phase = Phase.Live,
            activeSessionId = "session:2",
            view = view("session:1", emptyList()),
        )
        assertFalse(shouldLeaveTerminal(state))
    }

    @Test
    fun `stays on terminal when the active session has a focused pane`() {
        val state = PocketState(
            phase = Phase.Live,
            activeSessionId = "session:1",
            view = view("session:1", listOf("block:1")),
        )
        assertFalse(shouldLeaveTerminal(state))
    }

    @Test
    fun `stays on terminal while reconnecting`() {
        val state = PocketState(phase = Phase.Reconnecting, activeSessionId = null, view = null)
        assertFalse(shouldLeaveTerminal(state))
    }

    @Test
    fun `a cached view is only fresh after this connection refreshes it`() {
        val v = view("session:1", listOf("block:1"))
        val state = PocketState(phase = Phase.Live, views = mapOf(v.sessionId to v))
        assertFalse(state.hasFreshView(v.sessionId))
        val fresh = state.copy(viewsRefreshed = setOf(v.sessionId))
        assertTrue(fresh.hasFreshView(v.sessionId))
        for (phase in Phase.entries.filter { it != Phase.Live }) {
            assertFalse(fresh.copy(phase = phase).hasFreshView(v.sessionId))
        }
    }

    @Test
    fun `brief reconnect keeps existing views visually settled until phase display settles`() {
        val v = view("session:1", listOf("block:1"))
        val reconnecting = PocketState(phase = Phase.Reconnecting, views = mapOf(v.sessionId to v))
        assertTrue(isSessionSettled(reconnecting, displayPhase = Phase.Live, sessionId = v.sessionId))
        assertFalse(isSessionSettled(reconnecting, displayPhase = Phase.Reconnecting, sessionId = v.sessionId))
        assertFalse(isSessionSettled(reconnecting, displayPhase = Phase.Live, sessionId = "session:2"))
        val connecting = PocketState(phase = Phase.Connecting, views = mapOf(v.sessionId to v))
        assertFalse(isSessionSettled(connecting, displayPhase = Phase.Live, sessionId = v.sessionId))
    }

    @Test
    fun `voice typing search matches explicit keywords without single-letter false positives`() {
        assertTrue(matchesVoiceTypingSearch("voice", "Voice typing"))
        assertTrue(matchesVoiceTypingSearch("gboard", "语音输入"))
        assertTrue(matchesVoiceTypingSearch("gb", "语音输入"))
        assertTrue(matchesVoiceTypingSearch("gboard voice", "语音输入"))
        assertTrue(matchesVoiceTypingSearch("mic", "Voice typing"))
        assertTrue(matchesVoiceTypingSearch("语音", "语音输入"))
        assertFalse(matchesVoiceTypingSearch("a", "语音输入"))
        assertFalse(matchesVoiceTypingSearch("d", "语音输入"))
        assertFalse(matchesVoiceTypingSearch("board", "语音输入"))
        assertFalse(matchesVoiceTypingSearch("ar", "语音输入"))
        assertFalse(matchesVoiceTypingSearch("gboard foo", "语音输入"))
    }

    @Test
    fun `keyboard input search matches explicit keywords without single-letter false positives`() {
        assertTrue(matchesKeyboardInputSearch("auto", "Keyboard input"))
        assertTrue(matchesKeyboardInputSearch("autocorrect", "键盘输入模式"))
        assertTrue(matchesKeyboardInputSearch("suggest", "键盘输入模式"))
        assertTrue(matchesKeyboardInputSearch("raw", "键盘输入模式"))
        assertTrue(matchesKeyboardInputSearch("punct", "键盘输入模式"))
        assertTrue(matchesKeyboardInputSearch("输入", "键盘输入模式"))
        assertFalse(matchesKeyboardInputSearch("a", "键盘输入模式"))
        assertFalse(matchesKeyboardInputSearch("c", "键盘输入模式"))
        assertFalse(matchesKeyboardInputSearch("autocorrect foo", "键盘输入模式"))
    }

    @Test
    fun `keyboard input search matches localized mode names`() {
        val simplified = listOf("键盘输入模式", "自动纠错", "无联想", "原始").joinToString("\n")
        val traditional = listOf("鍵盤輸入模式", "自動修正", "無建議", "原始").joinToString("\n")
        val english = listOf("Keyboard input", "Autocorrect", "No suggestions", "Raw").joinToString("\n")
        for (query in listOf("纠错", "自动纠错", "无联想", "原始")) {
            assertTrue(query, matchesKeyboardInputSearch(query, simplified))
        }
        for (query in listOf("自動修正", "無建議", "原始")) {
            assertTrue(query, matchesKeyboardInputSearch(query, traditional))
        }
        assertTrue(matchesKeyboardInputSearch("no suggestions", english))
        assertFalse(matchesKeyboardInputSearch("a", simplified))
        assertFalse(matchesKeyboardInputSearch("c", simplified))
    }

    @Test
    fun `only live to reconnecting transitions delay chrome display`() {
        assertTrue(shouldDelayPhaseDisplay(Phase.Live, Phase.Reconnecting))
        assertFalse(shouldDelayPhaseDisplay(Phase.Connecting, Phase.Reconnecting))
        assertFalse(shouldDelayPhaseDisplay(Phase.Live, Phase.Failed))
        assertFalse(shouldDelayPhaseDisplay(Phase.Reconnecting, Phase.Live))
        assertFalse(shouldDelayPhaseDisplay(Phase.Idle, Phase.Connecting))
    }
}
