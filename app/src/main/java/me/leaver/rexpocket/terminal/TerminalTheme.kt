package me.leaver.rexpocket.terminal

/** The colours the app gives a terminal; ARGB. */
internal data class TerminalTheme(
    val foreground: Int,
    val background: Int,
    val cursor: Int,
    val selection: Int,
    /** Up to 16 ANSI colours; empty resets to the library's built-in palette. */
    val palette: List<Int> = emptyList(),
) {
    init {
        require(palette.size <= MAX_PALETTE_COLORS) {
            "palette may override at most $MAX_PALETTE_COLORS ANSI colours, got ${palette.size}"
        }
    }

    companion object {
        const val MAX_PALETTE_COLORS = 16
    }
}
