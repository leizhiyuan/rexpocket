package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.KeyEvent
import me.leaver.rexpocket.core.KeyModifiers
import me.leaver.rexpocket.core.KeyPress
import me.leaver.rexpocket.core.Latch
import me.leaver.rexpocket.core.Mod
import me.leaver.rexpocket.terminal.TerminalSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies every pane input path scrolls back to the newest output and handles modifiers cleanly. */
class PaneInputTest {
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

    private fun harness(
        pane: TerminalSession?,
        initialMods: KeyModifiers = KeyModifiers(),
    ): Harness {
        val h = Harness(pane, initialMods)
        return h
    }

    private class Harness(
        var pane: TerminalSession?,
        var mods: KeyModifiers,
    ) {
        var finishImeCount = 0
        val sentKeys = mutableListOf<KeyEvent>()
        val pasted = mutableListOf<String>()
        val composed = mutableListOf<String>()
        val atBottomOnSend = mutableListOf<Boolean>()

        val input = PaneInput(
            session = { pane },
            mods = { mods },
            setMods = { mods = it },
            finishIme = { finishImeCount++ },
            onSendKey = { e ->
                pane?.let { atBottomOnSend += requireNotNull(it.frame()).atBottom }
                sentKeys += e
            },
            onPaste = { text ->
                pane?.let { atBottomOnSend += requireNotNull(it.frame()).atBottom }
                pasted += text
            },
            onSendComposed = { payload ->
                pane?.let { atBottomOnSend += requireNotNull(it.frame()).atBottom }
                composed += payload
            },
        )
    }

    @Test
    fun pasteScrollsScrolledBackPaneBeforeSendingAndIgnoresEmpty() {
        val pane = scrolledBackPane()
        val h = harness(pane)

        assertFalse(h.input.paste(null))
        assertFalse(h.input.paste(""))
        assertFalse(requireNotNull(pane.frame()).atBottom)
        assertEquals(0, h.finishImeCount)

        assertTrue(h.input.paste("hello"))
        assertEquals(1, h.finishImeCount)
        assertEquals(listOf("hello"), h.pasted)
        assertEquals(listOf(true), h.atBottomOnSend)
        assertTrue(requireNotNull(pane.frame()).atBottom)
    }

    @Test
    fun keyPressScrollsToBottomAppliesAndConsumesOneShotModifiers() {
        val pane = scrolledBackPane()
        val h = harness(pane, KeyModifiers().tap(Mod.Alt, 1_000))

        h.input.press(KeyPress("arrow_up", 0))

        assertEquals(1, h.finishImeCount)
        assertEquals(listOf(true), h.atBottomOnSend)
        assertEquals(1, h.sentKeys.size)
        assertEquals("arrow_up", h.sentKeys.single().code)
        assertEquals("alt", h.sentKeys.single().mods)
        assertEquals(Latch.Off, h.mods[Mod.Alt])
    }

    @Test
    fun sendComposedTrimsTrailingNewlinesSkipsBlankAndScrollsToBottom() {
        val pane = scrolledBackPane()
        val h = harness(pane)

        assertFalse(h.input.sendComposed("  \r\n"))
        assertFalse(requireNotNull(pane.frame()).atBottom)

        assertTrue(h.input.sendComposed("ls -la\r\n\n"))
        assertEquals(listOf("ls -la"), h.composed)
        assertEquals(listOf(true), h.atBottomOnSend)
        assertTrue(requireNotNull(pane.frame()).atBottom)
    }

    @Test
    fun pressDeskConsumesOneShotModifierBeforeSendAndDoesNotReenterTypedWhenLocked() {
        val pane = scrolledBackPane()
        val lockedCtrlAndOnceShift = KeyModifiers()
            .tap(Mod.Ctrl, 1_000).tap(Mod.Ctrl, 1_100)
            .tap(Mod.Shift, 1_200)
        val h = harness(pane, lockedCtrlAndOnceShift)

        val encoded = mutableListOf<String>()
        var sendInputCalled = false
        var shiftLatchDuringSend: Latch? = null
        pane.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                sendInputCalled = true
                h.input.typed(data) {}
            }

            override fun sendEncoded(data: ByteArray) {
                shiftLatchDuringSend = h.mods[Mod.Shift]
                assertTrue(requireNotNull(pane.frame()).atBottom)
                encoded += String(data, Charsets.UTF_8)
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
        }

        h.input.pressDesk(DeskKey.F5)

        assertEquals(1, h.finishImeCount)
        assertFalse(sendInputCalled)
        assertEquals(Latch.Off, shiftLatchDuringSend)
        assertEquals(Latch.Locked, h.mods[Mod.Ctrl])
        assertEquals(Latch.Off, h.mods[Mod.Shift])
        assertEquals(listOf("\u001b[15;6~"), encoded)
        assertTrue(h.sentKeys.isEmpty())
    }

    @Test
    fun rexInputsStillDispatchWhenNoPaneIsAttached() {
        val h = harness(pane = null)

        assertTrue(h.input.paste("clip"))
        h.input.press(KeyPress("escape", 0))
        assertTrue(h.input.sendComposed("pwd\n"))

        assertEquals(listOf("clip"), h.pasted)
        assertEquals(listOf("escape"), h.sentKeys.map { it.code })
        assertEquals(listOf("pwd"), h.composed)
    }
}
