package me.leaver.rexpocket.ui

import me.leaver.rexpocket.terminal.TerminalSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A key on the bar or a paste goes through Rex, so the pane is told to follow it to the newest output. */
class SendFollowedTest {
    private var session: TerminalSession? = null

    @After
    fun close() {
        session?.close()
    }

    private fun scrolledBackPane(): TerminalSession {
        val pane = requireNotNull(TerminalSession.create(10, 3)) { "no terminal" }
        session = pane
        pane.feedOutput((1..12).joinToString("\r\n") { "line$it" }.toByteArray())
        pane.scroll(-4)
        assertFalse(requireNotNull(pane.frame()).atBottom)
        return pane
    }

    @Test
    fun aScrolledBackPaneIsAtTheBottomWhenTheKeyOrPasteIsSent() {
        val pane = scrolledBackPane()
        var atBottomWhenSent: Boolean? = null

        sendFollowed(pane) { atBottomWhenSent = requireNotNull(pane.frame()).atBottom }

        assertEquals(true, atBottomWhenSent)
        assertTrue(requireNotNull(pane.frame()).atBottom)
    }

    @Test
    fun theKeyIsSentWithNoPaneToFollowIt() {
        var sent = false

        sendFollowed(null) { sent = true }

        assertTrue(sent)
    }
}
