package me.leaver.rexpocket.ui

import java.util.regex.Pattern

// Java 17's character BreakIterator may split emoji ZWJ sequences and regional indicators.
// Pattern's extended grapheme matcher is available on both Java 17 and Android.
private val GRAPHEME = Pattern.compile("\\X")

/** The contiguous text this keyboard can still address in the running program. Offsets are UTF-16. */
internal data class TerminalInputLine(val text: String = "", val cursor: Int = 0, val clipped: Boolean = false) {
    /** Apply the finished text on either side of a preedit and leave its original bytes in place. */
    fun compose(buffer: String, start: Int, end: Int, lastCommit: String?): TerminalEdit {
        val original = originalComposingText(lastCommit ?: text, buffer, start, end)
        val preview = buffer.substring(start, end)
        if (original == preview) return edit(buffer, null)
        val committed = buffer.replaceRange(start, end, original)
        val edit = edit(committed, start)
        val originalEnd = start + original.length
        if (edit.from > start || edit.until < originalEnd) {
            // A newline or compound glyph after the preedit would prevent returning to it.
            // Keep the edit pending until the IME finishes or narrows the region.
            return TerminalEdit(0, 0, "", 0, 0, buffer.length, this, preview)
        }
        return edit.copy(until = edit.until + end - originalEnd, preview = preview)
    }

    fun edit(updated: String, selection: Int?): TerminalEdit {
        val change = Replacement.between(text, updated)
        val changed = change.start != change.oldEnd || change.start != change.newEnd
        val insertion = updated.substring(change.start, change.newEnd)
        val at = if (changed) change.newEnd else cursor
        // A Return submits the entire shell line, including anything to the right of the cursor.
        // Only characters actually typed after the final control still have a known position.
        val control = insertion.indexOfLast { it < ' ' || it == '\u007f' }
        var from = if (control >= 0) change.start + control + 1 else 0
        var until = if (control >= 0) at else updated.length

        // Readline can remove an entire grapheme with one Backspace while another program removes
        // one scalar. Preserve the literal input and expose only the unambiguous run around the caret.
        if (changed && from < until && updated.any { it.code >= 128 }) {
            val boundaries = GRAPHEME.matcher(updated)
            while (boundaries.find() && boundaries.start() < until) {
                val left = boundaries.start()
                val right = boundaries.end()
                val point = updated.codePointAt(left)
                if (right - left > Character.charCount(point) || ambiguousScalar(point)) {
                    if (right <= at) from = maxOf(from, right)
                    else {
                        until = minOf(until, maxOf(at, left))
                        if (left < at) from = at
                        break
                    }
                }
            }
        }
        val caret = selection?.coerceIn(from, until)?.takeUnless { updated.splitsSurrogate(it) } ?: at
        return TerminalEdit(
            moveBefore = if (changed) text.steps(cursor, change.oldEnd) else 0,
            backspaces = text.codePointCount(change.start, change.oldEnd),
            insert = insertion,
            moveAfter = updated.steps(at, caret),
            from = from,
            until = until,
            line = TerminalInputLine(updated.substring(from, until), caret - from, clipped || from > 0 || until < updated.length),
        )
    }
}

internal data class TerminalEdit(
    val moveBefore: Int,
    val backspaces: Int,
    val insert: String,
    val moveAfter: Int,
    val from: Int,
    val until: Int,
    val line: TerminalInputLine,
    val preview: String = "",
)

/** The text underneath a preedit stays in the terminal until the keyboard commits its replacement. */
private fun originalComposingText(previous: String, current: String, start: Int, end: Int): String {
    val change = Replacement.between(previous, current)
    val shift = change.oldEnd - change.newEnd
    val from = if (start >= change.newEnd) start + shift else minOf(start, change.start)
    val until = if (end <= change.start) end else maxOf(end + shift, change.oldEnd)
    return previous.substring(from, until)
}

private data class Replacement(val start: Int, val oldEnd: Int, val newEnd: Int) {
    companion object {
        fun between(old: String, new: String): Replacement {
            var start = 0
            val shortest = minOf(old.length, new.length)
            while (start < shortest && old[start] == new[start]) start++
            if (old.splitsSurrogate(start) || new.splitsSurrogate(start)) start--
            var oldEnd = old.length
            var newEnd = new.length
            while (oldEnd > start && newEnd > start && old[oldEnd - 1] == new[newEnd - 1]) {
                oldEnd--
                newEnd--
            }
            if (old.splitsSurrogate(oldEnd) || new.splitsSurrogate(newEnd)) {
                oldEnd++
                newEnd++
            }
            return Replacement(start, oldEnd, newEnd)
        }
    }
}

internal fun CharSequence.splitsSurrogate(at: Int): Boolean =
    at in 1 until length && Character.isSurrogatePair(this[at - 1], this[at])

private fun String.steps(from: Int, to: Int): Int =
    if (to >= from) codePointCount(from, to) else -codePointCount(to, from)

// Even a lone combining mark can belong to a character just outside the keyboard's known text.
private fun ambiguousScalar(point: Int): Boolean = when (Character.getType(point)) {
    Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt(),
    Character.FORMAT.toInt(), Character.SURROGATE.toInt() -> true
    else -> point in 0x1f3fb..0x1f3ff
}
