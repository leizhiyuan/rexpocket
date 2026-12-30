package me.leaver.rexpocket.data

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardInputModeTest {
    @Test
    fun `missing three-way key migrates the legacy boolean autocorrect preference`() {
        assertEquals(KeyboardInputMode.Autocorrect, resolveKeyboardInputMode(null, legacyAutocorrect = true))
        assertEquals(KeyboardInputMode.NoSuggestions, resolveKeyboardInputMode(null, legacyAutocorrect = false))
    }

    @Test
    fun `saved preference wins over the legacy boolean`() {
        assertEquals(KeyboardInputMode.Autocorrect, resolveKeyboardInputMode("autocorrect", legacyAutocorrect = false))
        assertEquals(KeyboardInputMode.NoSuggestions, resolveKeyboardInputMode("no_suggestions", legacyAutocorrect = true))
        assertEquals(KeyboardInputMode.Raw, resolveKeyboardInputMode("raw", legacyAutocorrect = true))
        assertEquals(KeyboardInputMode.Raw, resolveKeyboardInputMode("raw", legacyAutocorrect = false))
    }

    @Test
    fun `unknown and empty saved values fall back to autocorrect`() {
        assertEquals(KeyboardInputMode.Autocorrect, resolveKeyboardInputMode("", legacyAutocorrect = false))
        assertEquals(KeyboardInputMode.Autocorrect, resolveKeyboardInputMode("unknown", legacyAutocorrect = false))
        assertEquals(KeyboardInputMode.Autocorrect, KeyboardInputMode.fromPref(null))
        assertEquals(KeyboardInputMode.Autocorrect, KeyboardInputMode.fromPref("unknown"))
    }

    @Test
    fun `next cycles through all input modes and wraps around`() {
        assertEquals(KeyboardInputMode.NoSuggestions, KeyboardInputMode.Autocorrect.next())
        assertEquals(KeyboardInputMode.Raw, KeyboardInputMode.NoSuggestions.next())
        assertEquals(KeyboardInputMode.Autocorrect, KeyboardInputMode.Raw.next())
    }
}
