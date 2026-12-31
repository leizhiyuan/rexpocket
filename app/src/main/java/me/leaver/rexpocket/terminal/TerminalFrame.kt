package me.leaver.rexpocket.terminal

/**
 * One picture of the viewport, as libghostty-vt's render state reported it: every cell with its
 * resolved colours, flags and text. The words come from `nativeFrame` in native/ghostty/jni.c,
 * which documents their layout.
 */
internal class TerminalFrame(
    val columns: Int,
    val rows: Int,
    /** The cursor's cell, or -1 when it is hidden or scrolled out of view. */
    val cursorX: Int,
    val cursorY: Int,
    val cursorStyle: Int,
    val foreground: Int,
    val background: Int,
    /** The viewport's place in the scrollback, in rows. */
    val scrollTotal: Int,
    val scrollOffset: Int,
    val scrollVisible: Int,
    val inputFlags: Int,
    /** The size of a cell in the terminal's pixels, which image positions and sizes are measured in; 0 before one is set. */
    val cellWidthPx: Int,
    val cellHeightPx: Int,
    /** The Kitty images on screen, in no particular order: draw them by [TerminalImage.layer], then z. */
    val images: List<TerminalImage>,
    val flags: IntArray,
    val fg: IntArray,
    val bg: IntArray,
    private val widths: ByteArray,
    private val links: BooleanArray,
    private val textStart: IntArray,
    private val textLength: IntArray,
    private val text: IntArray,
) {
    val mouseTracking: Boolean get() = inputFlags and INPUT_MOUSE != 0
    val alternateScreen: Boolean get() = inputFlags and INPUT_ALT_SCREEN != 0
    val alternateScroll: Boolean get() = inputFlags and INPUT_ALT_SCROLL != 0

    /** Whether the viewport shows the newest output, rather than something scrolled back to. */
    val atBottom: Boolean get() = scrollOffset + scrollVisible >= scrollTotal

    fun index(column: Int, row: Int): Int = row * columns + column

    /** 1 for a cell, 2 for the head of a wide one, 0 for the tail that belongs to the cell before it. */
    fun width(index: Int): Int = widths[index].toInt()

    fun hasLink(index: Int): Boolean = links[index]

    fun isBlank(index: Int): Boolean = textLength[index] == 0 || (textLength[index] == 1 && text[textStart[index]] == ' '.code)

    fun isKittyPlaceholder(index: Int): Boolean = textLength[index] > 0 && text[textStart[index]] == KITTY_PLACEHOLDER

    /** Whether a cell draws anything visible on top of the terminal's default background. */
    private fun hasVisibleCell(index: Int): Boolean {
        if (!isBlank(index)) return true
        val f = flags[index]
        if (f and (FLAG_UNDERLINE or FLAG_STRIKETHROUGH) != 0) return true
        if (f and FLAG_INVERSE != 0 && fg[index] != background) return true
        if (f and FLAG_BG_DEFAULT == 0 && bg[index] != background) return true
        return false
    }

    /**
     * The lowest visible row that has content: the maximum of [cursorY] (when the cursor is in
     * view), the lowest row covered by a visible Kitty image, and the last row with a visible
     * cell, or -1 if the viewport is completely empty with no cursor.
     */
    fun contentBottomRow(): Int {
        var lowest = if (cursorX in 0 until columns && cursorY in 0 until rows) cursorY else -1
        if (images.isNotEmpty() && cellWidthPx > 0 && cellHeightPx > 0) {
            val viewWidth = columns.toLong() * cellWidthPx
            val viewHeight = rows.toLong() * cellHeightPx
            for (image in images) {
                if (image.width <= 0 || image.height <= 0) continue
                val left = image.column.toLong() * cellWidthPx + image.offsetX
                if (left >= viewWidth || left + image.width <= 0L) continue
                val top = image.row.toLong() * cellHeightPx + image.offsetY
                val bottom = top + image.height
                if (top >= viewHeight || bottom <= 0L) continue
                val imageBottomRow = ((bottom - 1L) / cellHeightPx).coerceAtMost((rows - 1).toLong()).toInt()
                if (imageBottomRow > lowest) lowest = imageBottomRow
            }
        }
        for (row in (rows - 1) downTo (lowest + 1)) {
            for (column in 0 until columns) {
                if (hasVisibleCell(index(column, row))) return row
            }
        }
        return lowest
    }

    /** The text of a cell as UTF-16, empty for a cell nothing was written to. */
    fun cellText(index: Int): String = String(text, textStart[index], textLength[index])

    /** The single code point of a plain cell, or -1 when it holds nothing or a grapheme cluster. */
    fun singleCodePoint(index: Int): Int = if (textLength[index] == 1) text[textStart[index]] else -1

    /** Whether the row carries on into the next one: a line the terminal wrapped, not one the program ended. */
    fun wrapped(row: Int): Boolean = columns > 0 && flags[index(0, row)] and FLAG_WRAPPED != 0

    /**
     * The text of columns [from]..[to] of a row, one space for each empty cell. The tail of a wide
     * character adds nothing; its head already did.
     */
    fun rowText(row: Int, from: Int = 0, to: Int = columns - 1): String {
        val out = StringBuilder()
        for (column in from.coerceAtLeast(0)..to.coerceAtMost(columns - 1)) {
            val i = index(column, row)
            if (width(i) == 0) continue
            if (textLength[i] == 0) out.append(' ') else out.append(cellText(i))
        }
        return out.toString()
    }

    companion object {
        const val FLAG_BOLD = 1 shl 0
        const val FLAG_ITALIC = 1 shl 1
        const val FLAG_FAINT = 1 shl 2
        const val FLAG_INVERSE = 1 shl 3
        const val FLAG_INVISIBLE = 1 shl 4
        const val FLAG_STRIKETHROUGH = 1 shl 5
        const val FLAG_UNDERLINE = 1 shl 6
        const val FLAG_FG_DEFAULT = 1 shl 7
        const val FLAG_BG_DEFAULT = 1 shl 8
        const val FLAG_WRAPPED = 1 shl 27

        const val INPUT_MOUSE = 1
        const val INPUT_ALT_SCREEN = 2
        const val INPUT_ALT_SCROLL = 4

        const val CURSOR_BAR = 0
        const val CURSOR_BLOCK = 1
        const val CURSOR_UNDERLINE = 2
        const val CURSOR_HOLLOW = 3

        private const val KITTY_PLACEHOLDER = 0x10EEEE
        private const val HEADER = 15
        private const val CELL_WORDS = 5
        private const val IMAGE_WORDS = 15

        /** Reads what `nativeFrame` returned; throws if the words do not describe a whole viewport. */
        fun parse(words: IntArray): TerminalFrame {
            require(words.size >= HEADER) { "frame header is ${words.size} words" }
            val columns = words[0]
            val rows = words[1]
            require(columns > 0 && rows > 0) { "frame is ${columns}x$rows" }
            val count = columns * rows
            val background = words[5]
            val foreground = words[4]
            val flags = IntArray(count) { FLAG_FG_DEFAULT or FLAG_BG_DEFAULT }
            val fg = IntArray(count) { foreground }
            val bg = IntArray(count) { background }
            val widths = ByteArray(count) { 1 }
            val links = BooleanArray(count)
            val start = IntArray(count)
            val length = IntArray(count)
            var text = IntArray(count)
            var used = 0
            var at = HEADER
            repeat(words[10]) {
                require(at + CELL_WORDS <= words.size) { "frame ends inside a cell" }
                val x = words[at] and 0xffff
                val y = words[at] ushr 16
                require(x < columns && y < rows) { "cell $x,$y is outside ${columns}x$rows" }
                val packed = words[at + 4]
                val glyphs = packed ushr 8
                require(at + CELL_WORDS + glyphs <= words.size) { "frame ends inside a cell's text" }
                val i = y * columns + x
                flags[i] = words[at + 1]
                fg[i] = words[at + 2]
                bg[i] = words[at + 3]
                widths[i] = (packed and 0xf).toByte()
                links[i] = packed and 0x10 != 0
                if (used + glyphs > text.size) text = text.copyOf(maxOf(text.size * 2, used + glyphs))
                System.arraycopy(words, at + CELL_WORDS, text, used, glyphs)
                start[i] = used
                length[i] = glyphs
                used += glyphs
                at += CELL_WORDS + glyphs
            }
            val imageCount = words[12]
            require(imageCount >= 0 && at + imageCount * IMAGE_WORDS <= words.size) { "frame ends inside its images" }
            val images = List(imageCount) { n ->
                val w = at + n * IMAGE_WORDS
                TerminalImage(
                    id = words[w],
                    generation = (words[w + 1].toLong() and 0xffffffffL) or (words[w + 2].toLong() shl 32),
                    layer = words[w + 3],
                    z = words[w + 4],
                    column = words[w + 5],
                    row = words[w + 6],
                    offsetX = words[w + 7],
                    offsetY = words[w + 8],
                    width = words[w + 9],
                    height = words[w + 10],
                    sourceX = words[w + 11],
                    sourceY = words[w + 12],
                    sourceWidth = words[w + 13],
                    sourceHeight = words[w + 14],
                )
            }
            return TerminalFrame(
                columns = columns,
                rows = rows,
                cursorX = words[2],
                cursorY = words[3],
                cursorStyle = words[11],
                foreground = foreground,
                background = background,
                scrollTotal = words[6],
                scrollOffset = words[7],
                scrollVisible = words[8],
                inputFlags = words[9],
                cellWidthPx = words[13],
                cellHeightPx = words[14],
                images = images,
                flags = flags,
                fg = fg,
                bg = bg,
                widths = widths,
                links = links,
                textStart = start,
                textLength = length,
                text = text,
            )
        }
    }
}
