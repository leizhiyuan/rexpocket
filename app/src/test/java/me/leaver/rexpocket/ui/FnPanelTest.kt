package me.leaver.rexpocket.ui

import android.view.KeyEvent
import androidx.compose.ui.unit.dp
import me.leaver.rexpocket.core.KeyModifiers
import me.leaver.rexpocket.core.Mod
import me.leaver.rexpocket.data.CtrlCKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FnPanelTest {
    @Test
    fun heldModifiersBecomeAndroidMetaState() {
        assertEquals(0, KeyModifiers().metaState())
        val all = KeyModifiers().tap(Mod.Shift, 1_000).tap(Mod.Ctrl, 1_000).tap(Mod.Alt, 1_000)
        assertEquals(KeyEvent.META_SHIFT_ON or KeyEvent.META_ALT_ON or KeyEvent.META_CTRL_ON, all.metaState())
        assertEquals(KeyEvent.META_CTRL_ON, KeyModifiers().tap(Mod.Ctrl, 1_000).metaState())
        assertEquals(0, KeyModifiers().tap(Mod.Ctrl, 1_000).consume().metaState())
    }

    @Test
    fun functionKeysRunInOrder() {
        val f = DeskKey.entries.filter { it.name.startsWith("F") }
        assertEquals(12, f.size)
        f.forEachIndexed { i, key ->
            assertEquals("F${i + 1}", key.name)
            assertEquals(KeyEvent.KEYCODE_F1 + i, key.keyCode)
        }
    }

    @Test
    fun fnSymbolsAreAllResolvedUpFront() {
        assertEquals("|~`\\/-_", FN_SYMBOLS.map { it.first }.joinToString(""))
    }

    @Test
    fun fnPanelWidthCapsAtMaximumAndShrinksForNarrowWindows() {
        assertEquals(FN_PANEL_WIDTH, fnPanelWidth(420.dp))
        assertEquals(FN_PANEL_WIDTH, fnPanelWidth(360.dp))
        assertEquals(296.dp, fnPanelWidth(320.dp))
        assertEquals(0.dp, fnPanelWidth(20.dp))
    }

    @Test
    fun ctrlCKeyStepsThroughItsChoicesAndReadsPreferences() {
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref(null))
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref("nonsense"))
        assertEquals(CtrlCKey.Tap, CtrlCKey.fromPref("tap"))
        assertEquals(CtrlCKey.Hold, CtrlCKey.fromPref("hold"))
        assertEquals(CtrlCKey.Hidden, CtrlCKey.fromPref("hidden"))
        for (choice in CtrlCKey.entries) assertEquals(choice, CtrlCKey.fromPref(choice.pref))
        assertEquals(CtrlCKey.Hold, CtrlCKey.Tap.next())
        assertEquals(CtrlCKey.Hidden, CtrlCKey.Hold.next())
        assertEquals(CtrlCKey.Tap, CtrlCKey.Hidden.next())
    }

    @Test
    fun ctrlCTapSendsMatchesEveryModeAndBusyState() {
        assertTrue(CtrlCKey.Tap.tapSends(busy = false))
        assertTrue(CtrlCKey.Tap.tapSends(busy = true))
        assertFalse(CtrlCKey.Hold.tapSends(busy = false))
        assertTrue(CtrlCKey.Hold.tapSends(busy = true))
        assertFalse(CtrlCKey.Hidden.tapSends(busy = false))
        assertFalse(CtrlCKey.Hidden.tapSends(busy = true))
    }
}
