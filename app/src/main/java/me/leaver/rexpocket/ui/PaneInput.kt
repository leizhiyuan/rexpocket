package me.leaver.rexpocket.ui

import me.leaver.rexpocket.core.KeyEvent
import me.leaver.rexpocket.core.KeyModifiers
import me.leaver.rexpocket.core.KeyPress
import me.leaver.rexpocket.core.keyPressFor
import me.leaver.rexpocket.terminal.TerminalSession

/**
 * Routes key-bar presses, paste, composed prompts, desk keys, and modifier-intercepted IME text
 * to the active pane so every input path scrolls back to the newest output and consumes modifiers
 * consistently.
 */
internal class PaneInput(
    private val session: () -> TerminalSession?,
    private val mods: () -> KeyModifiers,
    private val setMods: (KeyModifiers) -> Unit,
    private val finishIme: () -> Unit,
    private val onSendKey: (KeyEvent) -> Unit,
    private val onPaste: (String) -> Unit,
    private val onSendComposed: (String) -> Unit,
) {
    /** Sends [text] as a paste when non-empty; returns false when there is nothing to paste. */
    fun paste(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        finishIme()
        session()?.scrollToBottom()
        onPaste(text)
        return true
    }

    /** Sends [key] with the modifiers the key row holds; one-shot modifiers are then consumed. */
    fun sendKeyPress(key: KeyPress, own: String = "") {
        val e = mods().event(key, own)
        session()?.scrollToBottom()
        onSendKey(e)
        setMods(mods().consume())
    }

    fun press(key: KeyPress, own: String = "") {
        finishIme()
        sendKeyPress(key, own)
    }

    /**
     * Home, Page Up, F5 and the rest, as a desk keyboard sends them: encoded by libghostty-vt in
     * the terminal's active modes with held key-row modifiers, bypassing the IME modifier hook.
     */
    fun pressDesk(key: DeskKey) {
        val terminal = session() ?: return
        finishIme()
        val encoded = terminal.encodeKey(key.keyCode, false, mods().metaState(), null)
        setMods(mods().consume())
        if (encoded != null) terminal.sendEncoded(encoded)
    }

    /**
     * A character from the phone keyboard while a modifier is on becomes that key with the modifier,
     * so C-r or Alt-b can be typed with the keyboard's letters. True when it was taken here.
     */
    fun typed(bytes: ByteArray, flushFirst: () -> Unit): Boolean {
        val current = mods()
        if (!current.any) return false
        val text = String(bytes, Charsets.UTF_8)
        val key = keyPressFor(text) ?: run {
            // An IME commit is still the next input, even when it is not a single key.
            setMods(current.afterTextCommit(text))
            return false
        }
        flushFirst()
        sendKeyPress(key)
        return true
    }

    /** Sends a composed prompt (trailing newlines stripped) followed by Enter; returns true if sent. */
    fun sendComposed(text: String): Boolean {
        val payload = text.trimEnd('\r', '\n')
        if (payload.isBlank()) return false
        session()?.scrollToBottom()
        onSendComposed(payload)
        return true
    }
}
