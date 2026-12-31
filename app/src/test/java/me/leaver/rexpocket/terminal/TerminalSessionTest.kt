package me.leaver.rexpocket.terminal

import android.view.KeyEvent
import java.util.Base64
import me.leaver.rexpocket.core.KeyModifiers
import me.leaver.rexpocket.core.Mod
import me.leaver.rexpocket.ui.DeskKey
import me.leaver.rexpocket.ui.metaState
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The real libghostty-vt, built for this computer by tools/build-ghostty.py --host, driven through
 * the same JNI the app uses.
 */
class TerminalSessionTest {
    private val sessions = mutableListOf<TerminalSession>()

    @After
    fun close() = sessions.forEach { it.close() }

    private fun terminal(columns: Int, rows: Int, vararg output: String): TerminalSession {
        val session = requireNotNull(TerminalSession.create(columns, rows)) { "no terminal" }
        sessions += session
        output.forEach { session.feedOutput(it.toByteArray()) }
        return session
    }

    private fun TerminalSession.frameOf(): TerminalFrame = requireNotNull(frame()) { "no frame" }

    private fun TerminalFrame.lines(): List<String> = (0 until rows).map { rowText(it).trimEnd() }

    @Test
    fun printedTextLandsOnTheGridAndMovesTheCursor() {
        val frame = terminal(20, 3, "hello\r\nworld").frameOf()

        assertEquals(listOf("hello", "world", ""), frame.lines())
        assertEquals(5, frame.cursorX)
        assertEquals(1, frame.cursorY)
    }

    @Test
    fun colourAndWeightComeBackResolved() {
        val frame = terminal(10, 1, "\u001b[1;38;2;12;200;90mG\u001b[0mx").frameOf()

        val green = frame.index(0, 0)
        assertEquals(0xFF0CC85A.toInt(), frame.fg[green])
        assertTrue(frame.flags[green] and TerminalFrame.FLAG_BOLD != 0)
        assertEquals(0, frame.flags[frame.index(1, 0)] and TerminalFrame.FLAG_BOLD)
    }

    @Test
    fun theAppsColoursReplaceTheDefaultsButNotTheProgramsOwn() {
        val session = terminal(10, 1, "a\u001b[31mb")
        session.theme = TerminalTheme(0xFF111111.toInt(), 0xFFFAFAF5.toInt(), 0xFF0000FF.toInt(), 0xFFCCCCCC.toInt())
        val frame = session.frameOf()

        assertEquals(0xFFFAFAF5.toInt(), frame.background)
        assertEquals(0xFF111111.toInt(), frame.fg[frame.index(0, 0)])
        assertNotEquals(0xFF111111.toInt(), frame.fg[frame.index(1, 0)])
    }

    private fun assertNotEquals(unexpected: Int, actual: Int) = assertFalse("$actual", unexpected == actual)

    @Test
    fun theThemesPaletteColoursTheAnsiSlotsItNames() {
        val session = terminal(10, 1, "a\u001b[31mb\u001b[91mc")
        session.theme = TerminalTheme(
            0xFF111111.toInt(), 0xFF000000.toInt(), 0xFF0000FF.toInt(), 0xFFCCCCCC.toInt(),
            // Slot 1 only: the bright red a program names as 91 keeps the library's own.
            listOf(0xFF1E1E2E.toInt(), 0xFFF38BA8.toInt()),
        )
        val frame = session.frameOf()

        assertEquals(0xFFF38BA8.toInt(), frame.fg[frame.index(1, 0)])
        assertNotEquals(0xFFF38BA8.toInt(), frame.fg[frame.index(2, 0)])
    }

    @Test
    fun switchingToAnEmptyPaletteThemeResetsAnsiSlotsToLibraryDefaultsAndPreservesOsc4Overrides() {
        // Slot 1 uses default palette; slot 3 is explicitly overridden by the program via OSC 4.
        val session = terminal(10, 1, "\u001b]4;3;rgb:11/22/33\u0007\u001b[31mr\u001b[32mg\u001b[33my")
        val initial = session.frameOf()
        val defaultRed = initial.fg[initial.index(0, 0)]
        val defaultGreen = initial.fg[initial.index(1, 0)]
        assertEquals(0xFF112233.toInt(), initial.fg[initial.index(2, 0)])

        session.theme = TerminalTheme(
            0xFFCDD6F4.toInt(), 0xFF1E1E2E.toInt(), 0xFFCDD6F4.toInt(), 0xFF45475A.toInt(),
            listOf(0xFF1E1E2E.toInt(), 0xFFF38BA8.toInt(), 0xFFA6E3A1.toInt(), 0xFFF9E2AF.toInt()),
        )
        val custom = session.frameOf()
        assertEquals(0xFFF38BA8.toInt(), custom.fg[custom.index(0, 0)])
        assertEquals(0xFFA6E3A1.toInt(), custom.fg[custom.index(1, 0)])
        assertEquals(0xFF112233.toInt(), custom.fg[custom.index(2, 0)])

        // Switching to a theme without a custom palette restores libghostty's built-in slots
        // without clobbering the program's OSC 4 override on slot 3.
        session.theme = TerminalTheme(0xFF1C1C1E.toInt(), 0xFFFAF9F6.toInt(), 0xFF0A62E8.toInt(), 0xFFDCE7FB.toInt())
        val reset = session.frameOf()
        assertEquals(defaultRed, reset.fg[reset.index(0, 0)])
        assertEquals(defaultGreen, reset.fg[reset.index(1, 0)])
        assertEquals(0xFF112233.toInt(), reset.fg[reset.index(2, 0)])
    }

    @Test
    fun aShorterPaletteResetsUnmentionedSlotsToLibraryDefaults() {
        val session = terminal(10, 1, "\u001b[31mr\u001b[32mg")
        val defaultGreen = session.frameOf().let { it.fg[it.index(1, 0)] }

        session.theme = TerminalTheme(
            0xFFCDD6F4.toInt(), 0xFF1E1E2E.toInt(), 0xFFCDD6F4.toInt(), 0xFF45475A.toInt(),
            listOf(0xFF1E1E2E.toInt(), 0xFFF38BA8.toInt(), 0xFFA6E3A1.toInt()),
        )
        // Only slots 0..1 are named now; slot 2 must return to libghostty's built-in default, not stay 0xFFA6E3A1.
        session.theme = TerminalTheme(
            0xFFCDD6F4.toInt(), 0xFF1E1E2E.toInt(), 0xFFCDD6F4.toInt(), 0xFF45475A.toInt(),
            listOf(0xFF1E1E2E.toInt(), 0xFF123456.toInt()),
        )
        val frame = session.frameOf()
        assertEquals(0xFF123456.toInt(), frame.fg[frame.index(0, 0)])
        assertEquals(defaultGreen, frame.fg[frame.index(1, 0)])
    }

    @Test
    fun whiteTextTurnsBlackOnlyOnALightBackground() {
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()
        val green = 0xFF60CB00.toInt()
        val blue = 0xFF007ACC.toInt()
        val theme = TerminalTheme(black, white, black, 0xFFBFDBFE.toInt(), darkenWhiteText = true)

        assertEquals(black, theme.textOn(white, white))
        assertEquals(black, theme.textOn(white, green))
        assertEquals(white, theme.textOn(white, blue))
        assertEquals(white, theme.textOn(white, black))
        assertEquals(green, theme.textOn(green, white))
        assertEquals(white, theme.copy(darkenWhiteText = false).textOn(white, white))
    }

    @Test
    fun terminalThemeComparesByValueAndRejectsOversizedPalettes() {
        val emptyA = TerminalTheme(1, 2, 3, 4)
        val emptyB = TerminalTheme(1, 2, 3, 4)
        assertEquals(emptyA, emptyB)
        assertEquals(emptyA.hashCode(), emptyB.hashCode())

        val customA = TerminalTheme(1, 2, 3, 4, listOf(0xFF111111.toInt(), 0xFF222222.toInt()))
        val customB = TerminalTheme(1, 2, 3, 4, listOf(0xFF111111.toInt(), 0xFF222222.toInt()))
        assertEquals(customA, customB)
        assertEquals(customA.hashCode(), customB.hashCode())

        try {
            TerminalTheme(1, 2, 3, 4, List(TerminalTheme.MAX_PALETTE_COLORS + 1) { 0 })
            throw AssertionError("expected IllegalArgumentException for oversized palette")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun aWideCharacterTakesTwoCellsAndSelectsAsOne() {
        val frame = terminal(10, 1, "你好a").frameOf()

        assertEquals(2, frame.width(frame.index(0, 0)))
        assertEquals(0, frame.width(frame.index(1, 0)))
        assertEquals("你好a", frame.rowText(0).trimEnd())

        // A finger on the tail of a wide character selects the character.
        val selection = TerminalSelection(frame, 1, 0)
        selection.word()
        assertEquals("你好a", selection.text())
    }

    @Test
    fun aSnapshotFromRexRestoresThePaneAndTheStreamAfterItContinuesIt() {
        val stream = javaClass.getResourceAsStream("/rex-stream.bin")!!.readBytes()
        // Real stream from a Rex server: its first 1260 bytes are the GHOSTSNP snapshot.
        val session = requireNotNull(restoredSnapshot(stream.copyOfRange(0, SNAPSHOT_BYTES))) { "did not restore" }
        sessions += session
        session.feedOutput(stream.copyOfRange(SNAPSHOT_BYTES, stream.size))
        val frame = session.frameOf()

        // The stream's Rex resize message, which the app's decoder takes out, would make this 93x31;
        // the app sizes the terminal itself, so the grid here is the snapshot's own.
        val text = frame.lines().joinToString("\n")
        assertTrue(text, text.contains("λ🦀"))
        assertTrue(text, text.contains("REPLY:during-gap"))
    }

    @Test
    fun aCutSnapshotRestoresThePaneAndTheStreamAfterItContinuesIt() {
        val stream = javaClass.getResourceAsStream("/rex-stream.bin")!!.readBytes()
        // Cut where READY ends: the pane as it is now, with none of the scrollback behind it. The cut
        // snapshot is not whole, so the decoder shows the screen rather than waiting for the rest.
        val decoder = SnapshotStream()
        assertEquals(SnapshotStream.SCREEN_IN, decoder.feed(stream.copyOfRange(0, SNAPSHOT_READY_BYTES)))
        val session = requireNotNull(decoder.ready()) { "did not restore" }
        decoder.close()
        sessions += session

        val restored = session.frameOf().lines().joinToString("\n")
        assertTrue(restored, restored.contains("λ🦀"))

        session.feedOutput(stream.copyOfRange(SNAPSHOT_BYTES, stream.size))
        val continued = session.frameOf().lines().joinToString("\n")
        assertTrue(continued, continued.contains("REPLY:during-gap"))
    }

    @Test
    fun aSnapshotCutBeforeReadyGivesNoScreenAndABrokenHistoryGivesNoScrollback() {
        val stream = javaClass.getResourceAsStream("/rex-stream.bin")!!.readBytes()
        val cut = stream.copyOfRange(0, SNAPSHOT_READY_BYTES)

        // Cut inside READY: there is no renderable pane in it.
        assertNull(screenOf(stream.copyOfRange(0, SNAPSHOT_READY_BYTES - 1)))

        // READY, then history that does not parse: the screen is still worth showing, so it restores
        // and the scrollback behind the break is what goes.
        for (broken in listOf(
            // A FINISH with no history record in front of it.
            cut + stream.copyOfRange(SNAPSHOT_BYTES - 10, SNAPSHOT_BYTES),
            // A history record whose header is cut short.
            cut + stream.copyOfRange(SNAPSHOT_READY_BYTES, SNAPSHOT_READY_BYTES + 5),
            // History that ends before its payload does.
            cut + stream.copyOfRange(SNAPSHOT_READY_BYTES, SNAPSHOT_BYTES - 3),
        )) {
            val decoder = SnapshotStream()
            try {
                decoder.feed(broken)
                assertNotNull(decoder.ready())
                assertTrue(decoder.history() <= 0)
            } finally {
                decoder.close()
            }
        }
    }

    @Test
    fun aSnapshotThatIsNotOneDoesNotRestore() {
        val decoder = SnapshotStream()
        assertEquals(SnapshotStream.NOT_A_SNAPSHOT, decoder.feed(ByteArray(64) { 7 }))
        assertNull(decoder.ready())
    }

    @Test
    fun linesTheTerminalWrappedRunTogetherWhenSelected() {
        val frame = terminal(5, 3, "abcdefgh").frameOf()

        assertTrue(frame.wrapped(0))
        assertFalse(frame.wrapped(1))
        val selection = TerminalSelection(frame, 0, 0)
        selection.all()
        assertEquals("abcdefgh", selection.text())
    }

    @Test
    fun linesTheProgramEndedKeepTheirBreaksAndLoseTheirTrailingSpaces() {
        // Four lines into three rows: the first has scrolled off, and the viewport is what is left.
        val frame = terminal(8, 3, "ab\r\ncd  \r\n\r\nef").frameOf()
        val selection = TerminalSelection(frame, 0, 0)
        selection.all()

        assertEquals("cd\n\nef", selection.text())
    }

    @Test
    fun aLinkPrintedAcrossWrappedRowsIsOneLinkWithoutItsTrailingPunctuation() {
        val frame = terminal(20, 4, "see https://example.com/a/b?q=1 (docs).").frameOf()

        assertEquals(TerminalLink.Web("https://example.com/a/b?q=1"), TerminalLinks.targetAt(frame, 5, 0))
        // The part of the address that wrapped onto the second row is still that address.
        assertEquals(TerminalLink.Web("https://example.com/a/b?q=1"), TerminalLinks.targetAt(frame, 3, 1))
        assertNull("plain text is not a link", TerminalLinks.targetAt(frame, 1, 0))
        assertNull("nor is what follows it", TerminalLinks.targetAt(frame, 12, 1))
        assertNull("nor is the full stop after the bracket", TerminalLinks.targetAt(frame, 18, 1))
    }

    @Test
    fun onlyWebAddressesAreOffered() {
        assertEquals("https://a.example/x", TerminalLinks.webUrl("https://a.example/x"))
        assertEquals("https://www.example.com", TerminalLinks.webUrl("www.example.com"))
        assertNull(TerminalLinks.webUrl("javascript:alert(1)"))
        assertNull(TerminalLinks.webUrl("file:///etc/passwd"))
        assertNull(TerminalLinks.webUrl("https://"))
    }

    @Test
    fun aLinkTheProgramSetIsFoundByItsCell() {
        val session = terminal(30, 2, "\u001b]8;;https://example.com/set\u001b\\click\u001b]8;;\u001b\\ here")
        val frame = session.frameOf()

        assertTrue(frame.hasLink(frame.index(2, 0)))
        assertFalse(frame.hasLink(frame.index(8, 0)))
        assertEquals("https://example.com/set", session.hyperlinkAt(2, 0))
        assertNull(session.hyperlinkAt(8, 0))
    }

    @Test
    fun markdownAndFileHyperlinksAreDetectedAndResolved() {
        val session = terminal(
            60,
            4,
            "read \u001b]8;;file:///tmp/my%20notes.md#L10-L20\u001b\\notes.md\u001b]8;;\u001b\\ and docs/plan.md:42 or foo.kt",
        )
        val frame = session.frameOf()

        assertEquals(
            TerminalLink.File("/tmp/my notes.md"),
            session.hyperlinkAt(6, 0)?.let(TerminalLinks::hyperlinkTarget),
        )
        assertEquals(TerminalLink.File("docs/plan.md"), TerminalLinks.targetAt(frame, 20, 0))
        assertNull("non-document source files stay word-selectable", TerminalLinks.targetAt(frame, 39, 0))
        val nested = terminal(60, 2, "open /Users/alice/docs/guide.md#L10 here").frameOf()
        assertEquals(TerminalLink.File("/Users/alice/docs/guide.md"), TerminalLinks.targetAt(nested, 18, 0))
        assertEquals("/work/repo/docs/plan.md", TerminalLinks.resolvePath("docs/plan.md:42", "/work/repo"))
        assertEquals("/docs/plan.md", TerminalLinks.resolvePath("docs/plan.md", "/"))
        assertEquals("/abs/README.md", TerminalLinks.resolvePath("/abs/README.md#L5", "/work/repo"))
        assertEquals("~/notes.md", TerminalLinks.resolvePath("~/notes.md", "/work/repo"))
    }

    @Test
    fun scrollingMovesTheViewportThroughTheHistoryAndBackToTheBottom() {
        val session = terminal(10, 3, (1..12).joinToString("\r\n") { "line$it" })
        assertTrue(session.frameOf().atBottom)
        assertEquals("line12", session.frameOf().rowText(2).trimEnd())

        session.scroll(-4)
        val back = session.frameOf()
        assertFalse(back.atBottom)
        assertEquals("line8", back.rowText(2).trimEnd())

        session.scrollToBottom()
        assertTrue(session.frameOf().atBottom)
    }

    @Test
    fun modesTheProgramSetAreReported() {
        assertFalse(terminal(10, 3).frameOf().alternateScreen)
        val frame = terminal(10, 3, "\u001b[?1049h\u001b[?1000h").frameOf()

        assertTrue(frame.alternateScreen)
        assertTrue(frame.mouseTracking)
    }

    @Test
    fun cursorShapeIsTheProgramsChoice() {
        assertEquals(TerminalFrame.CURSOR_BAR, terminal(10, 3, "\u001b[6 q").frameOf().cursorStyle)
        assertEquals(TerminalFrame.CURSOR_UNDERLINE, terminal(10, 3, "\u001b[4 q").frameOf().cursorStyle)
    }

    @Test
    fun resizingReflowsTheEmulator() {
        val session = terminal(10, 3, "abcdefghij")
        session.resize(5, 3, 8, 16)

        assertEquals(5, session.frameOf().columns)
        assertEquals("abcde", session.frameOf().rowText(0))
    }

    private class ManualScheduler : TerminalSession.ResizeScheduler {
        private var task: Runnable? = null

        override fun schedule(task: Runnable, delayMs: Long) {
            this.task = task
        }

        override fun cancel(task: Runnable) {
            if (this.task === task) this.task = null
        }

        fun runPending() {
            val current = task ?: return
            task = null
            current.run()
        }

        val hasPending: Boolean get() = task != null
    }

    @Test
    fun transientShrinkAndRestoreDoesNotMutateLocalGridOrDesyncCursor() {
        val scheduler = ManualScheduler()
        val session = requireNotNull(TerminalSession.create(50, 40, scheduler)) { "no terminal" }
        sessions += session
        val resizes = mutableListOf<Pair<Int, Int>>()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) = Unit
            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
                resizes += columns to rows
            }
        }
        // Establish initial settled 50x40 grid (as initial layout does).
        session.resize(50, 40, 28, 60, immediate = true)
        scheduler.runPending()
        assertEquals(listOf(50 to 40), resizes)
        resizes.clear()

        // Fill 40 rows of primary-screen TUI output (like pi: editor + footer on bottom rows).
        val lines = (0 until 34).map { "line-$it" } + listOf(
            "-- Working --",
            "INPUT_LINE",
            "-------------",
            "/repo (master)",
            "stats-line",
            "",
        )
        session.feedOutput((lines.joinToString("\r\n") + "\u001b[35;1H").toByteArray())
        val before = session.frameOf()
        assertEquals(34, before.cursorY)
        assertEquals("-- Working --", before.rowText(34).trimEnd())
        assertEquals("INPUT_LINE", before.rowText(35).trimEnd())
        assertEquals("/repo (master)", before.rowText(37).trimEnd())

        // Simulate a transient shrink-and-restore animation (e.g. 40 -> 37 -> 38 -> 39 -> 40)
        // completing before the debounce settles: neither local Ghostty nor Rex may be resized.
        session.resize(50, 37, 28, 60, immediate = false)
        assertTrue(scheduler.hasPending)
        assertEquals("local grid must not shrink mid-animation", 40, session.frameOf().rows)

        session.resize(50, 38, 28, 60, immediate = false)
        session.resize(50, 39, 28, 60, immediate = false)
        session.resize(50, 40, 28, 60, immediate = false)
        assertFalse("returning to current size cancels pending resize", scheduler.hasPending)
        scheduler.runPending()

        val after = session.frameOf()
        assertEquals(40, after.rows)
        assertEquals(34, after.cursorY)
        assertEquals("-- Working --", after.rowText(34).trimEnd())
        assertEquals("INPUT_LINE", after.rowText(35).trimEnd())
        assertEquals("/repo (master)", after.rowText(37).trimEnd())
        assertTrue("no redundant remote resize", resizes.isEmpty())
    }

    @Test
    fun debouncedResizeAppliesLocalAndRemoteTogetherOnceSettled() {
        val scheduler = ManualScheduler()
        val session = requireNotNull(TerminalSession.create(50, 40, scheduler)) { "no terminal" }
        sessions += session
        val resizes = mutableListOf<Pair<Int, Int>>()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) = Unit
            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
                resizes += columns to rows
            }
        }
        session.resize(50, 40, 28, 60, immediate = true)
        scheduler.runPending()
        resizes.clear()

        // Genuine resize (e.g. rotation or split window) settles at 60x30.
        session.resize(55, 35, 28, 60, immediate = false)
        session.resize(60, 30, 28, 60, immediate = false)
        assertEquals("still 50x40 before settle", 40, session.frameOf().rows)
        assertTrue(resizes.isEmpty())

        scheduler.runPending()

        assertEquals(60, session.frameOf().columns)
        assertEquals(30, session.frameOf().rows)
        assertEquals(listOf(60 to 30), resizes)
    }

    @Test
    fun sameSizeCallDoesNotCancelUnsentInitialRemoteResize() {
        val scheduler = ManualScheduler()
        val session = requireNotNull(TerminalSession.create(50, 40, scheduler)) { "no terminal" }
        sessions += session
        val resizes = mutableListOf<Pair<Int, Int>>()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) = Unit
            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) {
                resizes += columns to rows
            }
        }
        // Initial immediate resize schedules a debounced remote send.
        session.resize(50, 40, 28, 60, immediate = true)
        assertTrue(scheduler.hasPending)

        // A follow-up same-size fitGrid (immediate or debounced) before the send fires must keep it queued.
        session.resize(50, 40, 28, 60, immediate = false)
        session.resize(50, 40, 28, 60, immediate = true)
        assertTrue(scheduler.hasPending)

        scheduler.runPending()
        assertEquals(listOf(50 to 40), resizes)
    }

    @Test
    fun viewportHiddenTopPxScrollsOnlyWhenGridExceedsViewport() {
        // Viewport matches full grid (40 rows * 60px = 2400px): no shift.
        assertEquals(0f, viewportHiddenTopPx(frameRows = 40, contentBottomRow = 39, cellHeightPx = 60f, viewportHeightPx = 2400), 0.01f)

        // Viewport shrunk while grid stayed at 40 rows (e.g. keyboard or key bar animation):
        // shifts up so lowest content stays visible.
        assertEquals(
            1000f,
            viewportHiddenTopPx(frameRows = 40, contentBottomRow = 39, cellHeightPx = 60f, viewportHeightPx = 1400),
            0.01f,
        )

        // Prompt near the top stays visible with zero shift even when viewport is smaller.
        assertEquals(
            0f,
            viewportHiddenTopPx(frameRows = 40, contentBottomRow = 2, cellHeightPx = 60f, viewportHeightPx = 1400),
            0.01f,
        )
    }

    @Test
    fun keysAreEncodedInTheModesTheProgramSet() {
        val plain = terminal(10, 3)
        assertArrayEquals("\r".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_ENTER, false, 0, null))
        assertArrayEquals("\u007f".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_DEL, false, 0, null))
        assertArrayEquals("\u001b[A".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_DPAD_UP, false, 0, null))
        assertArrayEquals("a".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_A, false, 0, "a", 'a'.code))
        assertArrayEquals("\u0003".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_C, false, KeyEvent.META_CTRL_ON, "c", 'c'.code))
        assertArrayEquals("\u001bb".toByteArray(), plain.encodeKey(KeyEvent.KEYCODE_B, false, KeyEvent.META_ALT_ON, "b", 'b'.code))
        assertEquals(
            "\u001b[112;6u",
            String(plain.encodeKey(KeyEvent.KEYCODE_P, false, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON, "P", 'p'.code)!!),
        )
        assertEquals(
            "\u001b[64;5u",
            String(plain.encodeKey(KeyEvent.KEYCODE_2, false, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON, "@", '2'.code)!!),
        )

        val application = terminal(10, 3, "\u001b[?1h")
        assertArrayEquals("\u001bOA".toByteArray(), application.encodeKey(KeyEvent.KEYCODE_DPAD_UP, false, 0, null))
    }

    @Test
    fun theFnPanelsKeysAreEncodedAsADeskKeyboardsAre() {
        val plain = terminal(10, 3)
        val expected = mapOf(
            DeskKey.Home to "\u001b[H", DeskKey.End to "\u001b[F", DeskKey.PageUp to "\u001b[5~",
            DeskKey.PageDown to "\u001b[6~", DeskKey.Insert to "\u001b[2~", DeskKey.Delete to "\u001b[3~",
            DeskKey.F1 to "\u001bOP", DeskKey.F2 to "\u001bOQ", DeskKey.F3 to "\u001bOR", DeskKey.F4 to "\u001bOS",
            DeskKey.F5 to "\u001b[15~", DeskKey.F6 to "\u001b[17~", DeskKey.F7 to "\u001b[18~", DeskKey.F8 to "\u001b[19~",
            DeskKey.F9 to "\u001b[20~", DeskKey.F10 to "\u001b[21~", DeskKey.F11 to "\u001b[23~", DeskKey.F12 to "\u001b[24~",
        )
        assertEquals(DeskKey.entries.toSet(), expected.keys)
        for ((key, bytes) in expected) assertEquals(key.name, bytes, plain.encodeDesk(key, KeyModifiers()))

        // The modifiers the key row holds go with the key.
        assertEquals("\u001b[1;2F", plain.encodeDesk(DeskKey.End, KeyModifiers().tap(Mod.Shift, 1_000)))
        assertEquals("\u001b[15;5~", plain.encodeDesk(DeskKey.F5, KeyModifiers().tap(Mod.Ctrl, 1_000)))
        assertEquals("\u001b[3;5~", plain.encodeDesk(DeskKey.Delete, KeyModifiers().tap(Mod.Ctrl, 1_000)))

        val application = terminal(10, 3, "\u001b[?1h")
        assertEquals("\u001bOH", application.encodeDesk(DeskKey.Home, KeyModifiers()))
    }

    @Test
    fun sendEncodedScrollsToBottomAndBypassesSendInput() {
        val session = terminal(10, 3, (1..12).joinToString("\r\n") { "l$it" })
        session.scroll(-4)
        assertFalse(session.frameOf().atBottom)
        val inputs = mutableListOf<String>()
        val encoded = mutableListOf<String>()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                inputs += String(data, Charsets.UTF_8)
            }

            override fun sendEncoded(data: ByteArray) {
                assertTrue(session.frameOf().atBottom)
                encoded += String(data, Charsets.UTF_8)
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
        }

        session.sendEncoded("\u001b[15;5~".toByteArray())

        assertTrue(inputs.isEmpty())
        assertEquals(listOf("\u001b[15;5~"), encoded)
        assertTrue(session.frameOf().atBottom)
    }

    private fun TerminalSession.encodeDesk(key: DeskKey, mods: KeyModifiers): String =
        String(requireNotNull(encodeKey(key.keyCode, false, mods.metaState(), null)) { key.name }, Charsets.UTF_8)

    @Test
    fun kittyKeyboardProtocolEncodesModifiedPrintableKeys() {
        val kitty = terminal(10, 3, "\u001b[>1u")
        val ctrlShift = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON
        assertEquals("p", String(kitty.encodeKey(KeyEvent.KEYCODE_P, false, 0, "p", 'p'.code)!!))
        assertEquals("P", String(kitty.encodeKey(KeyEvent.KEYCODE_P, false, KeyEvent.META_SHIFT_ON, "P", 'p'.code)!!))
        assertEquals("\u001b[112;5u", String(kitty.encodeKey(KeyEvent.KEYCODE_P, false, KeyEvent.META_CTRL_ON, "p", 'p'.code)!!))
        assertEquals("\u001b[114;5u", String(kitty.encodeKey(KeyEvent.KEYCODE_R, false, KeyEvent.META_CTRL_ON, "r", 'r'.code)!!))
        assertEquals("\u001b[98;5u", String(kitty.encodeKey(KeyEvent.KEYCODE_B, false, KeyEvent.META_CTRL_ON, "b", 'b'.code)!!))
        assertEquals("\u001b[112;6u", String(kitty.encodeKey(KeyEvent.KEYCODE_P, false, ctrlShift, "P", 'p'.code)!!))
        assertEquals("\u001b[102;6u", String(kitty.encodeKey(KeyEvent.KEYCODE_F, false, ctrlShift, "F", 'f'.code)!!))
        assertEquals("\u001b[98;3u", String(kitty.encodeKey(KeyEvent.KEYCODE_B, false, KeyEvent.META_ALT_ON, "b", 'b'.code)!!))
        assertEquals("\u001b[32;5u", String(kitty.encodeKey(KeyEvent.KEYCODE_SPACE, false, KeyEvent.META_CTRL_ON, " ", ' '.code)!!))

        val alternates = terminal(10, 3, "\u001b[>5u")
        assertEquals("\u001b[112:80;6u", String(alternates.encodeKey(KeyEvent.KEYCODE_P, false, ctrlShift, "P", 'p'.code)!!))
        assertEquals("\u001b[50:64;6u", String(alternates.encodeKey(KeyEvent.KEYCODE_2, false, ctrlShift, "@", '2'.code)!!))
        assertEquals("\u001b[1095::120;5u", String(alternates.encodeKey(KeyEvent.KEYCODE_X, false, KeyEvent.META_CTRL_ON, "ч", 'ч'.code)!!))

        // Invalid or non-printable unshifted codepoints are ignored rather than emitted in CSI u.
        for (invalid in intArrayOf(-1, 0x0a, 0x7f, 0xd800, 0x110000)) {
            assertEquals("p", String(kitty.encodeKey(KeyEvent.KEYCODE_P, false, KeyEvent.META_CTRL_ON, "p", invalid)!!))
        }
    }

    @Test
    fun aKeyTheTerminalDoesNotNameIsLeftToTheCaller() {
        assertNull(terminal(10, 3).encodeKey(KeyEvent.KEYCODE_SHIFT_LEFT, false, 0, null))
    }

    @Test
    fun theMouseIsReportedOnlyToAProgramThatAskedForIt() {
        assertEquals(0, terminal(20, 5).encodeWheel(true, 3, 2, 8, 16).size)

        val mouse = terminal(20, 5, "\u001b[?1000h\u001b[?1006h")
        assertEquals("\u001b[<65;4;3M", String(mouse.encodeWheel(true, 3, 2, 8, 16)))
        assertEquals("\u001b[<64;4;3M", String(mouse.encodeWheel(false, 3, 2, 8, 16)))
        assertEquals("\u001b[<0;4;3M\u001b[<0;4;3m", String(mouse.encodeClick(3, 2, 8, 16)))
    }

    @Test
    fun typedInputGoesToTheTransportAndTheViewportFollowsIt() {
        val session = terminal(10, 3, (1..12).joinToString("\r\n") { "l$it" })
        val sent = StringBuilder()
        session.transport = object : TerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                sent.append(String(data))
            }

            override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
        }
        session.scroll(-5)
        assertFalse(session.frameOf().atBottom)

        session.sendText("é🦀")
        assertEquals("é🦀", sent.toString())
        assertTrue(session.frameOf().atBottom)

        session.scroll(-5)
        session.sendRaw("x".toByteArray())
        assertFalse("a mouse report does not move the viewport", session.frameOf().atBottom)
    }

    /** A Kitty graphics transmit-and-place of raw RGBA pixels, the shape `kitten icat` sends. */
    private fun kittyImage(id: Int, width: Int, height: Int, rgba: ByteArray, extra: String = ""): String =
        "\u001b_Ga=T,f=32,q=2,i=$id,s=$width,v=$height$extra;" + java.util.Base64.getEncoder().encodeToString(rgba) + "\u001b\\"

    @Test
    fun aKittyImageIsPlacedAtTheCursorAndItsPixelsCanBeRead() {
        val session = terminal(10, 5)
        // The terminal sizes images by its cells, so it needs their size in pixels first.
        session.resize(10, 5, 8, 16)
        val red = byteArrayOf(-1, 0, 0, -1)
        val halfGreen = byteArrayOf(0, -1, 0, -128)
        session.feedOutput(("\r\n" + kittyImage(7, 2, 1, red + halfGreen)).toByteArray())

        val image = session.frameOf().images.single()
        assertEquals(7, image.id)
        assertEquals(0, image.column)
        assertEquals(1, image.row)
        assertEquals(2, image.width)
        assertEquals(1, image.height)
        assertEquals(TerminalImage.LAYER_ABOVE_TEXT, image.layer)
        assertEquals(8, session.frameOf().cellWidthPx)
        assertEquals(16, session.frameOf().cellHeightPx)
        val pixels = requireNotNull(session.imagePixels(7)) { "no pixels" }
        assertEquals(2, pixels.width)
        assertEquals(1, pixels.height)
        assertArrayEquals(intArrayOf(0xFFFF0000.toInt(), 0x8000FF00.toInt()), pixels.argb)
    }

    @Test
    fun aNegativeZPutsTheImageUnderTheText() {
        val session = terminal(10, 5)
        session.resize(10, 5, 8, 16)
        session.feedOutput(kittyImage(3, 1, 1, byteArrayOf(1, 2, 3, -1), ",z=-1").toByteArray())

        assertEquals(TerminalImage.LAYER_BELOW_TEXT, session.frameOf().images.single().layer)
    }

    @Test
    fun aVirtualKittyImageIsPlacedAndTheCellsKeepThePlaceholderText() {
        val session = terminal(10, 5)
        session.resize(10, 5, 8, 16)
        val blue = byteArrayOf(0, 0, -1, -1)
        val clear = ByteArray(4)
        val placeholder = String(Character.toChars(0x10EEEE))
        // Kitty reads the image ID from the foreground color and the image row and column from the marks.
        val left = "$placeholder\u0305\u0305"
        val right = "$placeholder\u0305\u030D"
        session.feedOutput(
            (kittyImage(3, 2, 2, blue + clear + clear + blue, ",U=1,c=2,r=1") + "\u001b[38;5;3m$left$right\u001b[0me\u0301x").toByteArray(),
        )
        val frame = session.frameOf()

        val image = frame.images.single()
        assertEquals(3, image.id)
        assertEquals(0, image.column)
        assertEquals(0, image.row)
        assertEquals(16, image.width)
        assertEquals(16, image.height)
        assertEquals(TerminalImage.LAYER_BELOW_TEXT, image.layer)
        val pixels = requireNotNull(session.imagePixels(3)) { "no pixels" }
        assertArrayEquals(intArrayOf(0xFF0000FF.toInt(), 0, 0, 0xFF0000FF.toInt()), pixels.argb)

        assertEquals(listOf(left, right, "e\u0301", "x", ""), (0..4).map { frame.cellText(frame.index(it, 0)) })
        assertEquals(listOf(true, true, false, false, false), (0..4).map { frame.isKittyPlaceholder(frame.index(it, 0)) })
    }

    @Test
    fun aKittyPlaceholderWithoutMarksIsRecognized() {
        val frame = terminal(3, 1, String(Character.toChars(0x10EEEE))).frameOf()

        assertTrue(frame.isKittyPlaceholder(frame.index(0, 0)))
        assertFalse(frame.isKittyPlaceholder(frame.index(1, 0)))
    }

    @Test
    fun aDeletedImageLeavesTheFrame() {
        val session = terminal(10, 5)
        session.resize(10, 5, 8, 16)
        session.feedOutput(kittyImage(4, 1, 1, byteArrayOf(1, 2, 3, -1)).toByteArray())
        assertEquals(1, session.frameOf().images.size)

        session.feedOutput("\u001b_Ga=d,d=I,i=4,q=2\u001b\\".toByteArray())
        assertTrue(session.frameOf().images.isEmpty())
        assertNull(session.imagePixels(4))
    }

    @Test
    fun aClosedSessionHasNothingToShow() {
        val session = terminal(10, 3, "x")
        assertNotNull(session.frame())
        session.close()
        assertNull(session.frame())
        session.feedOutput("more".toByteArray())
    }

    @Test
    fun contentBottomRowTracksCursorAndLowestNonBlankRow() {
        // Fresh shell with prompt on row 0: lowest content is row 0.
        assertEquals(0, terminal(20, 10, "$ ").frameOf().contentBottomRow())

        // Cursor moved down to row 3 on a blank line: cursor row wins.
        assertEquals(3, terminal(20, 10, "hi\r\n\r\n\r\n").frameOf().contentBottomRow())

        // Full-screen style: cursor hidden and text drawn near the bottom.
        assertEquals(8, terminal(20, 10, "\u001b[?25l\u001b[9;1Hstatus").frameOf().contentBottomRow())

        // Cursor above text on a lower row: lower non-blank row wins.
        assertEquals(6, terminal(20, 10, "\u001b[7;1Hbottom\u001b[2;1H").frameOf().contentBottomRow())

        // Completely empty viewport with hidden cursor: -1.
        assertEquals(-1, terminal(20, 10, "\u001b[?25l").frameOf().contentBottomRow())

        // Inverse-video blank cell (e.g., a TUI software cursor with hardware cursor hidden).
        assertEquals(8, terminal(20, 10, "\u001b[?25l\u001b[9;1H\u001b[7m \u001b[0m").frameOf().contentBottomRow())

        // Styled blank cells: non-default background, underline, strikethrough.
        assertEquals(7, terminal(20, 10, "\u001b[?25l\u001b[8;1H\u001b[44m   \u001b[0m").frameOf().contentBottomRow())
        assertEquals(6, terminal(20, 10, "\u001b[?25l\u001b[7;1H\u001b[4m \u001b[0m").frameOf().contentBottomRow())
        assertEquals(5, terminal(20, 10, "\u001b[?25l\u001b[6;1H\u001b[9m \u001b[0m").frameOf().contentBottomRow())

        // Explicit background matching the terminal default does not count as visible content.
        assertEquals(-1, terminal(20, 10, "\u001b[?25l\u001b[48;2;0;0;0m\u001b[2J").frameOf().contentBottomRow())
    }

    @Test
    fun contentBottomRowIncludesVisibleKittyImages() {
        val session = terminal(10, 8)
        session.resize(10, 8, 8, 16)
        // 1x40px image placed at row 1 covers rows 1..3 (16..56px -> bottom row 3), with cursor hidden at row 0.
        val pixels = ByteArray(1 * 40 * 4) { -1 }
        session.feedOutput(("\u001b[?25l\u001b[2;1H" + kittyImage(9, 1, 40, pixels, ",C=1") + "\u001b[1;1H").toByteArray())
        assertEquals(3, session.frameOf().contentBottomRow())
    }

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private class FakeClipboard(var current: String? = null) : TerminalSession.Clipboard {
        val writes = mutableListOf<String>()

        override fun write(text: String): Boolean {
            writes += text
            current = text
            return true
        }

        override fun read(): String? = current
    }

    private class FakeTransport : TerminalSession.Transport {
        val inputs = mutableListOf<String>()
        val replies = mutableListOf<String>()

        override fun sendInput(data: ByteArray) {
            inputs += String(data, Charsets.UTF_8)
        }

        override fun sendReply(data: ByteArray) {
            replies += String(data, Charsets.UTF_8)
        }

        override fun sendResize(columns: Int, rows: Int, widthPixels: Int, heightPixels: Int) = Unit
    }

    @Test
    fun osc52WritesStandardAndSelectionToClipboard() {
        val session = terminal(40, 4)
        val clipboard = FakeClipboard("initial")
        session.clipboard = clipboard

        session.feedOutput("\u001b]52;c;${b64("osc52-test")}\u0007".toByteArray())
        session.feedOutput("\u001b]52;;${b64("你好🦀")}\u001b\\".toByteArray())
        session.feedOutput("\u001b]52;s;${b64("selection")}\u0007".toByteArray())
        // Primary selection, empty clears, and malformed base64 must not overwrite the clipboard.
        session.feedOutput("\u001b]52;p;${b64("primary")}\u0007".toByteArray())
        session.feedOutput("\u001b]52;c;\u0007".toByteArray())
        session.feedOutput("\u001b]52;c;!!!not-base64!!!\u0007".toByteArray())

        assertEquals(listOf("osc52-test", "你好🦀", "selection"), clipboard.writes)
        assertEquals("selection", clipboard.current)
    }

    @Test
    fun osc52OversizedWriteIsIgnoredWithoutCrashing() {
        val session = terminal(20, 2)
        val clipboard = FakeClipboard("keep")
        session.clipboard = clipboard

        val oversized = "a".repeat(512 * 1024 + 1)
        session.feedOutput("\u001b]52;c;${b64(oversized)}\u0007ok".toByteArray())

        assertTrue(clipboard.writes.isEmpty())
        assertEquals("keep", clipboard.current)
        assertEquals("ok", session.frameOf().rowText(0).trimEnd())
    }

    @Test
    fun osc52ReadsClipboardAndAnswersWithMatchingTerminator() {
        val session = terminal(20, 2)
        val transport = FakeTransport()
        val clipboard = FakeClipboard("hello 你好")
        session.transport = transport
        session.clipboard = clipboard

        session.feedOutput("\u001b]52;c;?\u0007".toByteArray())
        session.feedOutput("\u001b]52;c;?\u001b\\".toByteArray())
        clipboard.current = null
        session.feedOutput("\u001b]52;c;?\u0007".toByteArray())
        clipboard.current = "ignored-for-primary"
        session.feedOutput("\u001b]52;p;?\u0007".toByteArray())

        assertEquals(
            listOf(
                "\u001b]52;c;${b64("hello 你好")}\u0007",
                "\u001b]52;c;${b64("hello 你好")}\u001b\\",
                "\u001b]52;c;\u0007",
                "\u001b]52;p;\u0007",
            ),
            transport.replies,
        )

        // Detaching the clipboard makes read queries silent.
        transport.replies.clear()
        session.clipboard = null
        session.feedOutput("\u001b]52;c;?\u0007".toByteArray())
        assertTrue(transport.replies.isEmpty())
    }

    @Test
    fun iterm2AndKittyClipboardProtocolsShareTheClipboardChannel() {
        val session = terminal(40, 4)
        val transport = FakeTransport()
        val clipboard = FakeClipboard()
        session.transport = transport
        session.clipboard = clipboard

        session.feedOutput("\u001b]1337;Copy=:${b64("from-iterm2")}\u0007".toByteArray())
        session.feedOutput(
            (
                "\u001b]5522;type=write:id=1\u001b\\" +
                    "\u001b]5522;type=wdata:mime=${b64("text/plain")};${b64("from-kitty")}\u001b\\" +
                    "\u001b]5522;type=wdata\u001b\\"
                ).toByteArray(),
        )
        session.feedOutput("\u001b]5522;type=read:id=2;${b64("text/plain")}\u0007".toByteArray())

        assertEquals(listOf("from-iterm2", "from-kitty"), clipboard.writes)
        assertEquals(
            listOf(
                "\u001b]5522;type=write:status=DONE:id=1\u001b\\",
                "\u001b]5522;type=read:status=OK:id=2\u0007" +
                    "\u001b]5522;type=read:status=DATA:id=2:mime=${b64("text/plain")};${b64("from-kitty")}\u0007" +
                    "\u001b]5522;type=read:status=DONE:id=2\u0007",
            ),
            transport.replies,
        )
    }

    @Test
    fun nonClipboardTerminalQueriesRemainSilent() {
        val session = terminal(20, 2)
        val transport = FakeTransport()
        val clipboard = FakeClipboard("clip")
        session.transport = transport
        session.clipboard = clipboard

        session.feedOutput("\u001b[c\u001b[6n\u001b[?2004\$p".toByteArray())
        assertTrue(transport.replies.isEmpty())
        assertTrue(transport.inputs.isEmpty())

        session.feedOutput("\u001b[c\u001b]52;c;?\u0007hi".toByteArray())
        assertEquals(listOf("\u001b]52;c;${b64("clip")}\u0007"), transport.replies)
        assertTrue(transport.inputs.isEmpty())
        assertEquals("hi", session.frameOf().rowText(0).trimEnd())
    }

    @Test
    fun restoringASnapshotDoesNotTriggerClipboardCallbacks() {
        val stream = javaClass.getResourceAsStream("/rex-stream.bin")!!.readBytes()
        val session = requireNotNull(restoredSnapshot(stream.copyOfRange(0, SNAPSHOT_BYTES))) { "did not restore" }
        sessions += session
        val clipboard = FakeClipboard()
        session.clipboard = clipboard

        assertTrue(clipboard.writes.isEmpty())
        session.feedOutput("\u001b]52;c;${b64("after-restore")}\u0007".toByteArray())
        assertEquals(listOf("after-restore"), clipboard.writes)
    }

    /** The screen in [bytes], if it carries one; the scrollback is left alone. */
    private fun screenOf(bytes: ByteArray): TerminalSession? {
        val decoder = SnapshotStream()
        try {
            decoder.feed(bytes)
            return decoder.ready()
        } finally {
            decoder.close()
        }
    }

    /** The snapshot in [bytes] decoded as the pane does it: the screen, then the scrollback behind it. */
    private fun restoredSnapshot(bytes: ByteArray): TerminalSession? {
        val decoder = SnapshotStream()
        try {
            if (decoder.feed(bytes) != SnapshotStream.WHOLE) return null
            val session = decoder.ready() ?: return null
            var rows = decoder.history()
            while (rows >= 0) rows = decoder.history()
            return session
        } finally {
            decoder.close()
        }
    }

    private companion object {
        const val SNAPSHOT_BYTES = 1260

        /** Where READY ends in that snapshot: after the terminal, screen, page and continuation records. */
        const val SNAPSHOT_READY_BYTES = 1234
    }
}
