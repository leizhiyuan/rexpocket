package me.leaver.rexpocket.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyModifiersTest {
    @Test
    fun unmappedImeCommitsConsumeOnceButPreserveLocks() {
        for (text in listOf("中文", "ab", "?")) {
            val mods = KeyModifiers().tap(Mod.Shift, 1_000)
                .tap(Mod.Alt, 1_000).tap(Mod.Alt, 1_100)
            assertNull(keyPressFor(text))
            val after = mods.afterTextCommit(text)
            assertEquals(Latch.Off, after[Mod.Shift])
            assertEquals(Latch.Locked, after[Mod.Alt])
        }
        val once = KeyModifiers().tap(Mod.Shift, 1_000)
        assertEquals(once, once.afterTextCommit(""))
    }

    @Test
    fun optionalShiftWorksForTabAndArrowWithoutConsumingText() {
        for (code in listOf("tab", "arrow_up", "enter")) {
            val once = KeyModifiers().tap(Mod.Shift, 1_000)
            val event = once.event(KeyPress(code, 0))
            assertEquals("shift", event.mods)
            assertEquals("", event.consumedMods)
            assertEquals(Latch.Off, once.consume()[Mod.Shift])
        }
    }

    @Test
    fun lockedShiftSurvivesRepeatedArrows() {
        var mods = KeyModifiers().tap(Mod.Shift, 1_000).tap(Mod.Shift, 1_100)
        repeat(5) {
            assertEquals("shift", mods.event(KeyPress("arrow_up", 0)).mods)
            mods = mods.consume()
        }
        assertEquals(Latch.Locked, mods[Mod.Shift])
    }

    @Test
    fun aTapArmsAModifierForOneKey() {
        val armed = KeyModifiers().tap(Mod.Ctrl, now = 1_000)
        assertEquals(Latch.Once, armed[Mod.Ctrl])
        assertEquals("ctrl", armed.mods())
        val used = armed.consume()
        assertEquals(Latch.Off, used[Mod.Ctrl])
        assertEquals("", used.mods())
    }

    @Test
    fun aSecondTapSoonAfterLocksAndALaterTapUnlocks() {
        val locked = KeyModifiers().tap(Mod.Shift, now = 1_000).tap(Mod.Shift, now = 1_200)
        assertEquals(Latch.Locked, locked[Mod.Shift])
        assertEquals(Latch.Locked, locked.consume()[Mod.Shift])
        assertEquals(Latch.Off, locked.tap(Mod.Shift, now = 5_000)[Mod.Shift])
    }

    @Test
    fun aSlowSecondTapDisarms() {
        val off = KeyModifiers().tap(Mod.Alt, now = 1_000).tap(Mod.Alt, now = 2_000)
        assertEquals(Latch.Off, off[Mod.Alt])
    }

    @Test
    fun modifiersAreJoinedInRexOrder() {
        val all = KeyModifiers().tap(Mod.Alt, now = 1).tap(Mod.Ctrl, now = 1).tap(Mod.Shift, now = 1)
        assertEquals("shift+ctrl+alt", all.mods())
        // A key that carries its own modifier, such as a C-r shortcut, adds to the armed ones once.
        assertEquals("ctrl+alt", KeyModifiers().tap(Mod.Alt, now = 1).mods("ctrl"))
        assertEquals("ctrl", KeyModifiers().tap(Mod.Ctrl, now = 1).mods("ctrl"))
    }

    @Test
    fun consumingKeepsLockedModifiers() {
        val mixed = KeyModifiers().tap(Mod.Ctrl, now = 1).tap(Mod.Ctrl, now = 2).tap(Mod.Shift, now = 3)
        assertEquals("ctrl", mixed.consume().mods())
    }

    @Test
    fun typedCharactersBecomePhysicalKeys() {
        assertEquals(KeyPress("key_r", 'r'.code, text = "r"), keyPressFor("r"))
        assertEquals(KeyPress("key_r", 'r'.code, shifted = true, text = "R"), keyPressFor("R"))
        assertEquals(KeyPress("digit_4", '4'.code, text = "4"), keyPressFor("4"))
        assertEquals(KeyPress("enter", '\r'.code), keyPressFor("\r"))
        assertEquals(KeyPress("space", ' '.code, text = " "), keyPressFor(" "))
        assertEquals(KeyPress("slash", '/'.code, text = "/"), keyPressFor("/"))
        assertEquals(KeyPress("backspace", 0x7f), keyPressFor("\u007f"))
    }

    // Rex makes a printable character only from the key's text: a letter sent without it, even with
    // shift held, reaches the program as nothing at all.
    @Test
    fun aPrintableKeyCarriesTheCharacterItMakes() {
        val none = KeyModifiers()
        assertEquals(KeyEvent("slash", "", "", "/", '/'.code), none.event(keyPressFor("/")!!))
        val shift = KeyModifiers().tap(Mod.Shift, now = 1)
        assertEquals(KeyEvent("key_x", "shift", "shift", "X", 'x'.code), shift.event(keyPressFor("x")!!))
        assertEquals(KeyEvent("digit_4", "shift", "shift", "$", '4'.code), shift.event(keyPressFor("4")!!))
        // A capital from the keyboard is shift on its own.
        assertEquals(KeyEvent("key_x", "shift", "shift", "X", 'x'.code), none.event(keyPressFor("X")!!))
    }

    @Test
    fun controlAndAltKeepTheUnshiftedCharacter() {
        val ctrl = KeyModifiers().tap(Mod.Ctrl, now = 1)
        assertEquals(KeyEvent("key_r", "ctrl", "", "r", 'r'.code), ctrl.event(keyPressFor("r")!!))
        val alt = KeyModifiers().tap(Mod.Alt, now = 1)
        assertEquals(KeyEvent("key_b", "alt", "", "b", 'b'.code), alt.event(keyPressFor("b")!!))
        // A chord from the ctrl grid brings its own ctrl.
        assertEquals(KeyEvent("key_c", "ctrl", "", "c", 'c'.code), KeyModifiers().event(keyPressFor("c")!!, own = "ctrl"))
    }

    @Test
    fun keysWithoutACharacterSendNoText() {
        val shift = KeyModifiers().tap(Mod.Shift, now = 1)
        assertEquals(KeyEvent("tab", "shift", "", "", 0), shift.event(KeyPress("tab", 0)))
        assertEquals(KeyEvent("enter", "shift", "", "", '\r'.code), shift.event(keyPressFor("\r")!!))
    }

    @Test
    fun textThatIsNotOneKeyStaysText() {
        assertNull(keyPressFor("ab"))
        assertNull(keyPressFor("?"))
        assertNull(keyPressFor("中"))
        assertNull(keyPressFor("\u001b[A"))
        assertNull(keyPressFor(""))
    }

    @Test
    fun plainSymbolsAreTheirOwnKey() {
        for ((symbol, code) in listOf('/' to "slash", '\\' to "backslash", '`' to "backquote", '-' to "minus")) {
            val event = KeyModifiers().event(symbolPress(symbol)!!)
            assertEquals(code, event.code)
            assertEquals("", event.mods)
            assertEquals(symbol.toString(), event.text)
            assertEquals(symbol.code, event.codepoint)
        }
    }

    @Test
    fun shiftedSymbolsAreTheirKeyWithShiftUsedForTheText() {
        for ((symbol, code) in listOf('|' to "backslash", '~' to "backquote", '_' to "minus")) {
            val event = KeyModifiers().event(symbolPress(symbol)!!)
            assertEquals(code, event.code)
            assertEquals("shift", event.mods)
            assertEquals("shift", event.consumedMods)
            assertEquals(symbol.toString(), event.text)
        }
    }

    @Test
    fun aHeldModifierReachesASymbol() {
        val alt = KeyModifiers().tap(Mod.Alt, 1_000)
        val event = alt.event(symbolPress('|')!!)
        assertEquals("shift+alt", event.mods)
        assertEquals("|", event.text)
    }

    @Test
    fun spacesAndUnknownSymbolsAreNotSymbolKeys() {
        assertNull(symbolPress(' '))
        assertNull(symbolPress('€'))
    }

    @Test
    fun heldModifiersBecomeAndroidMetaState() {
        assertEquals(0, KeyModifiers().metaState())
        val all = KeyModifiers().tap(Mod.Shift, 1_000).tap(Mod.Ctrl, 1_000).tap(Mod.Alt, 1_000)
        assertEquals(META_SHIFT_ON or META_ALT_ON or META_CTRL_ON, all.metaState())
        assertEquals(META_CTRL_ON, KeyModifiers().tap(Mod.Ctrl, 1_000).metaState())
        assertEquals(0, KeyModifiers().tap(Mod.Ctrl, 1_000).consume().metaState())
    }

    @Test
    fun functionKeysRunInOrder() {
        val f = DeskKey.entries.filter { it.name.startsWith("F") }
        assertEquals(12, f.size)
        f.forEachIndexed { i, key ->
            assertEquals("F${i + 1}", key.name)
            assertEquals(131 + i, key.keyCode)
        }
    }

    @Test
    fun ctrlCKeyStepsThroughItsChoicesAndDefaultsToATap() {
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref(null))
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref("nonsense"))
        for (choice in CtrlCKey.entries) assertEquals(choice, CtrlCKey.fromPref(choice.pref))
        assertEquals(CtrlCKey.Hold, CtrlCKey.Tap.next())
        assertEquals(CtrlCKey.Hidden, CtrlCKey.Hold.next())
        assertEquals(CtrlCKey.Tap, CtrlCKey.Hidden.next())
    }

    @Test
    fun ctrlCKeyReadsTheValuesStoredUnderItsPreference() {
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref("tap"))
        assertEquals(CtrlCKey.Hold, CtrlCKey.fromPref("hold"))
        assertEquals(CtrlCKey.Hidden, CtrlCKey.fromPref("hidden"))
    }

    @Test
    fun aHeldCtrlCKeyStillStopsABusyProgramWithATap() {
        assertTrue(CtrlCKey.Tap.tapSends(busy = false))
        assertFalse(CtrlCKey.Hold.tapSends(busy = false))
        assertTrue(CtrlCKey.Hold.tapSends(busy = true))
    }

    @Test
    fun onlyWebLinksAreOpened() {
        assertEquals(true, isWebLink("https://github.com/leizhiyuan/rexpocket/pull/1"))
        assertEquals(true, isWebLink("HTTP://example.com"))
        assertEquals(false, isWebLink("file:///etc/passwd"))
        assertEquals(false, isWebLink("javascript:alert(1)"))
        assertEquals(false, isWebLink("https://"))
        assertEquals(false, isWebLink("not a link"))
    }
}
