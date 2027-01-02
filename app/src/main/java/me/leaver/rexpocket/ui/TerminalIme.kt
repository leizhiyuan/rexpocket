package me.leaver.rexpocket.ui

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.TextAttribute
import android.widget.EditText
import androidx.annotation.RequiresApi
import me.leaver.rexpocket.data.KeyboardInputMode
import me.leaver.rexpocket.terminal.TerminalView

private const val TEXT_INPUT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
private const val KEY_INPUT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
private const val RAW_INPUT = InputType.TYPE_CLASS_TEXT or
    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

internal fun desiredInputType(mode: KeyboardInputMode, keyModifiersActive: Boolean): Int = when (mode) {
    KeyboardInputMode.Raw -> RAW_INPUT
    KeyboardInputMode.NoSuggestions -> KEY_INPUT
    KeyboardInputMode.Autocorrect -> if (keyModifiersActive) KEY_INPUT else TEXT_INPUT
}

/**
 * The editor behind the pane. Android keeps the IME's surrounding text, selection and composing
 * spans here. Only this keyboard's current input is editable. The remote program owns the screen.
 */
internal class TerminalImeView(context: Context, private val flushInput: ((String) -> Unit)? = null) : EditText(context) {
    var pane: TerminalView? = null
        set(value) {
            if (value === field) return
            field?.let {
                it.onSessionChanged = null
                it.beforeTerminalGesture = null
                resetEditor()
            }
            field = value
            value?.onSessionChanged = { previous ->
                if (previous != null) resetEditor() else if (!inBatch) syncTerminal()
            }
            value?.beforeTerminalGesture = ::finishInput
            if (value?.session != null) syncTerminal()
        }
    var onModifiedCommit: (String) -> Boolean = { false }
    private var requestedUntil = 0L
    private var line = TerminalInputLine()
    private var inBatch = false
    private var rebasing = false
    private var committedInBatch: String? = null
    private var editor: InputConnection? = null
    private var inputMode = KeyboardInputMode.Autocorrect
    private var keyModifiersActive = false

    init {
        inputType = desiredInputType(inputMode, keyModifiersActive)
        // Keep a terminal Return key while allowing dictation beyond EditText's single-line limit.
        filters = emptyArray()
        imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        alpha = 0f
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusableInTouchMode = true
    }

    // Gboard can suppress dictation in incognito mode. Only leave it by explicit opt-in.
    fun setVoiceTyping(enabled: Boolean) {
        val privateFlag = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        val options = if (enabled) imeOptions and privateFlag.inv() else imeOptions or privateFlag
        if (imeOptions == options) return
        imeOptions = options
        if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
    }

    fun showIme() {
        requestedUntil = SystemClock.uptimeMillis() + IME_REQUEST_TIMEOUT_MS
        requestFocus()
        raise()
    }

    /** How the software keyboard should handle terminal input. */
    fun setInputMode(mode: KeyboardInputMode) {
        if (inputMode == mode) return
        inputMode = mode
        updateInputType()
    }

    /** A latched Ctrl/Alt/Shift needs the next letter immediately, even on a composing keyboard. */
    fun setKeyModifiers(active: Boolean) {
        if (keyModifiersActive == active) return
        keyModifiersActive = active
        if (active && editableText.isNotEmpty()) finishInput()
        updateInputType()
    }

    private fun updateInputType() {
        val type = desiredInputType(inputMode, keyModifiersActive)
        if (inputType == type) return
        setRawInputType(type)
        if (isFocused) context.getSystemService(InputMethodManager::class.java)?.restartInput(this)
    }

    private fun raise() {
        if (SystemClock.uptimeMillis() > requestedUntil) return
        if (!isAttachedToWindow || !isFocused || !hasWindowFocus()) return
        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(this, 0)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) {
            raise()
        } else if (pane != null) {
            finishInput()
            if (pane?.hardwareKeys == true) pane?.requestFocus()
        }
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        val connection = requireNotNull(super.onCreateInputConnection(outAttrs))
        editor = connection
        return object : InputConnectionWrapper(connection, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                modifiedKey(text) || super.commitText(text, newCursorPosition)

            @RequiresApi(33)
            override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                modifiedKey(text) || super.commitText(text, newCursorPosition, textAttribute)

            override fun finishComposingText(): Boolean {
                val buffer = editableText
                val start = BaseInputConnection.getComposingSpanStart(buffer)
                val end = BaseInputConnection.getComposingSpanEnd(buffer)
                if (start >= 0 && end > start && modifiedKey(buffer.subSequence(start, end))) return true
                return super.finishComposingText()
            }

            override fun setSelection(start: Int, end: Int): Boolean =
                super.setSelection(start, end).also { if (!inBatch) syncTerminal() }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                deleteAroundCursor(beforeLength, afterLength, byCodePoint = false)

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteAroundCursor(beforeLength, afterLength, byCodePoint = true)

            @Suppress("DEPRECATION") // Older keyboards deliver dictated strings as ACTION_MULTIPLE.
            override fun sendKeyEvent(event: KeyEvent): Boolean = when (event.action) {
                KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
                KeyEvent.ACTION_MULTIPLE -> event.characters?.let { commitText(it, 1) } ?: false
                else -> false
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                submit()
                return true
            }
        }
    }

    private fun modifiedKey(text: CharSequence?): Boolean {
        if (!keyModifiersActive || text.isNullOrEmpty() || pane?.session == null) return false
        if (!onModifiedCommit(text.toString())) return false
        resetEditor()
        return true
    }

    override fun onBeginBatchEdit() {
        super.onBeginBatchEdit()
        inBatch = true
    }

    // Gboard can finish a typo, delete it and commit the correction in one batch. Keep the last
    // commit in case it also starts composing the next word before the outer batch ends.
    override fun endBatchEdit() {
        if (!rebasing && BaseInputConnection.getComposingSpanStart(editableText) < 0) {
            committedInBatch = editableText.toString()
        }
        super.endBatchEdit()
    }

    override fun onEndBatchEdit() {
        super.onEndBatchEdit()
        inBatch = false
        if (!rebasing) syncTerminal()
    }

    private fun syncTerminal() {
        val target = pane?.takeIf { it.session != null } ?: return
        if (rebasing) return
        val buffer = editableText
        val start = BaseInputConnection.getComposingSpanStart(buffer)
        val end = BaseInputConnection.getComposingSpanEnd(buffer)
        val committed = committedInBatch
        committedInBatch = null
        val edit = if (start >= 0 && end > start) {
            line.compose(buffer.toString(), start, end, committed)
        } else {
            val caret = selectionEnd.takeIf { it >= 0 && selectionStart == it }
            line.edit(committed ?: buffer.toString(), caret)
        }
        move(edit.moveBefore)
        repeat(edit.backspaces) { key(KeyEvent.KEYCODE_DEL) }
        if (edit.insert.isNotEmpty()) target.sendText(edit.insert)
        move(edit.moveAfter)
        line = edit.line
        target.setComposingText(edit.preview)
        if (edit.from != 0 || edit.until != buffer.length) retain(edit.from, edit.until)
    }

    private fun move(steps: Int) {
        val direction = if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(steps)) { key(direction) }
    }

    /** Backspacing edits a pending composition first. At the edge of our input the shell can
     * still have text of its own, for example after recalling history or switching keyboards. */
    private fun deleteAroundCursor(before: Int, after: Int, byCodePoint: Boolean): Boolean {
        if (before < 0 || after < 0) return false
        val buffer = editableText
        val left = minOf(selectionStart, selectionEnd)
        val right = maxOf(selectionStart, selectionEnd)
        if (left < 0) return false
        if (buffer.splitsSurrogate(left) || buffer.splitsSurrogate(right)) return true
        var from = if (byCodePoint) {
            Character.offsetByCodePoints(buffer, left, -minOf(before, Character.codePointCount(buffer, 0, left)))
        } else {
            (left - before).coerceAtLeast(0)
        }
        var to = if (byCodePoint) {
            Character.offsetByCodePoints(buffer, right, minOf(after, Character.codePointCount(buffer, right, buffer.length)))
        } else {
            right + minOf(after, buffer.length - right)
        }
        if (from in 1 until left && Character.isSurrogatePair(buffer[from - 1], buffer[from])) from--
        if (to > right && to < buffer.length && Character.isSurrogatePair(buffer[to - 1], buffer[to])) to++
        val removedBefore = if (byCodePoint) Character.codePointCount(buffer, from, left) else left - from
        val removedAfter = if (byCodePoint) Character.codePointCount(buffer, right, to) else to - right
        beginBatchEdit()
        try {
            buffer.delete(right, to)
            buffer.delete(from, left)
        } finally {
            endBatchEdit()
        }
        if (left == right && (before > removedBefore || after > removedAfter)) {
            if (inBatch) syncTerminal()
            // IMEs use huge lengths to clear the field. Bound synthetic keys outside the editor to
            // Android's initial surrounding-text size and stop bulk corrections at a clipped edge.
            val singleKey = (before == 1 && after == 0) || (before == 0 && after == 1)
            if (!line.clipped || singleKey) {
                if (before in 1..MAX_SURROUNDING_TEXT) repeat(maxOf(0, before - removedBefore)) { key(KeyEvent.KEYCODE_DEL) }
                if (after in 1..MAX_SURROUNDING_TEXT) repeat(maxOf(0, after - removedAfter)) { key(KeyEvent.KEYCODE_FORWARD_DEL) }
            }
        }
        return true
    }

    /** Submit any preedit before a terminal key or paste, then start the keyboard with fresh context. */
    fun finishInput() {
        BaseInputConnection.removeComposingSpans(editableText)
        committedInBatch = null
        val pending = if (pane?.session == null) editableText.toString() else {
            syncTerminal()
            ""
        }
        // A dock action can arrive before the first snapshot. Hand its preceding literal text to
        // the same input queue. Without a transport the editor keeps it until the pane attaches.
        if (pending.isEmpty() || flushInput != null) resetEditor()
        flushInput?.invoke(pending)
    }

    private fun submit() {
        if (pane?.session == null) {
            BaseInputConnection.removeComposingSpans(editableText)
            editor?.commitText("\r", 1)
            finishInput()
        } else {
            finishInput()
            key(KeyEvent.KEYCODE_ENTER)
        }
    }

    private fun resetEditor() {
        line = TerminalInputLine()
        committedInBatch = null
        pane?.setComposingText("")
        if (editableText.isNotEmpty()) retain(0, 0)
    }

    /**
     * Trims the buffer in place rather than calling [setText], which would trigger
     * [InputMethodManager.restartInput] / [InputMethodManager.invalidateInput] and drop an active
     * software-keyboard Shift state when the user taps Shift right after Enter or a key-bar action.
     */
    private fun retain(from: Int, until: Int) {
        val buffer = editableText
        fun relative(offset: Int) = (offset - from).coerceIn(0, until - from)
        val anchor = relative(selectionStart)
        val caret = relative(selectionEnd)
        val start = relative(BaseInputConnection.getComposingSpanStart(buffer))
        val end = relative(BaseInputConnection.getComposingSpanEnd(buffer))
        rebasing = true
        beginBatchEdit()
        try {
            BaseInputConnection.removeComposingSpans(buffer)
            if (until < buffer.length) buffer.delete(until, buffer.length)
            if (from > 0) buffer.delete(0, from)
            setSelection(anchor, caret)
            if (start < end) editor?.setComposingRegion(start, end)
        } finally {
            endBatchEdit()
            rebasing = false
        }
    }

    // Editing in place leaves deletion records in Android's Editor undo stack; reject undo/redo so
    // submitted commands cannot be resurrected into the buffer.
    override fun onTextContextMenuItem(id: Int): Boolean =
        if (id == android.R.id.undo || id == android.R.id.redo) false else super.onTextContextMenuItem(id)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (KeyEvent.isModifierKey(keyCode)) return pane?.onKeyDown(keyCode, event) == true
        if (keyCode == KeyEvent.KEYCODE_ENTER && event.hasNoModifiers() && pane?.session == null) {
            submit()
            return true
        }
        if (event.hasNoModifiers() && (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL)) {
            if (selectionStart != selectionEnd) {
                beginBatchEdit()
                editableText.delete(minOf(selectionStart, selectionEnd), maxOf(selectionStart, selectionEnd))
                endBatchEdit()
                return true
            }
            val before = if (keyCode == KeyEvent.KEYCODE_DEL) 1 else 0
            return deleteAroundCursor(before, 1 - before, byCodePoint = true)
        }
        finishInput()
        return pane?.onKeyDown(keyCode, event) == true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        pane?.onKeyUp(keyCode, event) == true || event.hasNoModifiers() &&
            (keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL)

    private fun key(keyCode: Int) {
        val target = pane ?: return
        val now = SystemClock.uptimeMillis()
        target.onKeyDown(keyCode, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        target.onKeyUp(keyCode, KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
    }

    private companion object {
        const val IME_REQUEST_TIMEOUT_MS = 1_000L
        const val MAX_SURROUNDING_TEXT = 2048
    }
}
