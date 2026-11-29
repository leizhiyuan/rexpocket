package me.leaver.rexpocket.ui

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import me.leaver.rexpocket.terminal.TerminalView

/**
 * The editor behind the pane. Android keeps the IME's surrounding text, selection and composing
 * spans here. Only this keyboard's current input is editable. The remote program owns the screen.
 */
internal class TerminalImeView(context: Context, private val flushInput: () -> Unit = {}) : EditText(context) {
    var pane: TerminalView? = null
    private var requestedUntil = 0L

    // The part of the editor already sent, and where its cursor is in UTF-16 units.
    private var sent = ""
    private var cursor = 0
    private var inBatch = false
    private var committedInBatch: String? = null

    init {
        inputType = TEXT_INPUT
        // Keep a terminal Return key while allowing dictation beyond EditText's single-line limit.
        filters = emptyArray()
        imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        alpha = 0f
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusableInTouchMode = true
    }

    fun showIme() {
        requestedUntil = SystemClock.uptimeMillis() + IME_REQUEST_TIMEOUT_MS
        requestFocus()
        raise()
    }

    /** A latched Ctrl/Alt/Shift needs the next letter immediately, even on a composing keyboard. */
    fun setKeyModifiers(active: Boolean) {
        val type = if (active) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS else TEXT_INPUT
        if (inputType == type) return
        setRawInputType(type)
        finishInput()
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
        val editor = requireNotNull(super.onCreateInputConnection(outAttrs))
        return object : InputConnectionWrapper(editor, false) {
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
                finishInput()
                key(KeyEvent.KEYCODE_ENTER)
                return true
            }
        }
    }

    override fun onBeginBatchEdit() {
        super.onBeginBatchEdit()
        inBatch = true
    }

    // Gboard can finish a typo, delete it and commit the correction in one batch. Keep the last
    // commit in case it also starts composing the next word before the outer batch ends.
    override fun endBatchEdit() {
        if (BaseInputConnection.getComposingSpanStart(editableText) < 0) {
            committedInBatch = editableText.toString()
        }
        super.endBatchEdit()
    }

    override fun onEndBatchEdit() {
        super.onEndBatchEdit()
        inBatch = false
        syncTerminal()
    }

    private fun syncTerminal() {
        val target = pane ?: return
        val buffer = editableText
        val start = BaseInputConnection.getComposingSpanStart(buffer)
        val end = BaseInputConnection.getComposingSpanEnd(buffer)
        val committed = committedInBatch
        committedInBatch = null
        if (start >= 0 && end > start) {
            if (committed != null) sendChanges(committed)
            // Gboard can mark a word that the terminal already has. Marking it alone sends no keys.
            val changed = !sent.contentEquals(buffer)
            if (changed && start <= sent.length) moveCursor(start)
            target.setComposingText(if (changed) buffer.subSequence(start, end).toString() else "")
            return
        }
        target.setComposingText("")
        sendChanges(buffer.toString())
        if (selectionStart == selectionEnd && selectionEnd >= 0) moveCursor(selectionEnd)
    }

    private fun sendChanges(updated: String) {
        if (updated == sent) return
        // Preserve the common text on both sides. A correction can target an earlier word, and
        // a terminal Backspace or arrow moves one character even when UTF-16 needs two units.
        val prefix = sent.commonPrefixWith(updated).length
        val suffix = sent.substring(prefix).commonSuffixWith(updated.substring(prefix)).length
        val oldEnd = sent.length - suffix
        val newEnd = updated.length - suffix
        moveCursor(oldEnd)
        repeat(sent.codePointCount(prefix, oldEnd)) { key(KeyEvent.KEYCODE_DEL) }
        pane?.sendText(updated.subSequence(prefix, newEnd))
        sent = updated
        cursor = newEnd
    }

    private fun moveCursor(to: Int) {
        val direction = if (to < cursor) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(sent.codePointCount(minOf(cursor, to), maxOf(cursor, to))) { key(direction) }
        cursor = to
    }

    /** Backspacing edits a pending composition first. At the edge of our input the shell can
     * still have text of its own, for example after recalling history or switching keyboards. */
    private fun deleteAroundCursor(before: Int, after: Int, byCodePoint: Boolean): Boolean {
        if (before < 0 || after < 0) return false
        val buffer = editableText
        val left = minOf(selectionStart, selectionEnd)
        val right = maxOf(selectionStart, selectionEnd)
        if (left < 0) return false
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
        beginBatchEdit()
        try {
            buffer.delete(right, to)
            buffer.delete(from, left)
        } finally {
            endBatchEdit()
        }
        if (before == 1 && left == 0) key(KeyEvent.KEYCODE_DEL)
        if (after == 1 && right == to) key(KeyEvent.KEYCODE_FORWARD_DEL)
        return true
    }

    /** Submit any preedit before a terminal key or paste, then start the keyboard with fresh context. */
    fun finishInput() {
        val buffer = editableText
        if (buffer.isNotEmpty() || sent.isNotEmpty()) {
            BaseInputConnection.removeComposingSpans(buffer)
            syncTerminal()
            sent = ""
            cursor = 0
            // A new editor buffer also drops undo history and refreshes the IME's surrounding text.
            setText("")
            setSelection(0)
        }
        flushInput()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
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
        const val TEXT_INPUT = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
    }
}
