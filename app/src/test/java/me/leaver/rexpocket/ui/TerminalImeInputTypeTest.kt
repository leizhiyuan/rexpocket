package me.leaver.rexpocket.ui

import android.text.InputType
import me.leaver.rexpocket.data.KeyboardInputMode
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalImeInputTypeTest {
    private val textInput = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
    private val keyInput = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    private val rawInput = InputType.TYPE_CLASS_TEXT or
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

    @Test
    fun `autocorrect uses autocorrect text input unless key modifiers are active`() {
        assertEquals(textInput, desiredInputType(KeyboardInputMode.Autocorrect, keyModifiersActive = false))
        assertEquals(keyInput, desiredInputType(KeyboardInputMode.Autocorrect, keyModifiersActive = true))
    }

    @Test
    fun `no suggestions always disables suggestions`() {
        assertEquals(keyInput, desiredInputType(KeyboardInputMode.NoSuggestions, keyModifiersActive = false))
        assertEquals(keyInput, desiredInputType(KeyboardInputMode.NoSuggestions, keyModifiersActive = true))
    }

    @Test
    fun `raw always uses visible password input`() {
        assertEquals(rawInput, desiredInputType(KeyboardInputMode.Raw, keyModifiersActive = false))
        assertEquals(rawInput, desiredInputType(KeyboardInputMode.Raw, keyModifiersActive = true))
    }
}
