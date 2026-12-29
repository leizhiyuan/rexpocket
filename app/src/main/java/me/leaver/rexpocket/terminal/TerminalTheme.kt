package me.leaver.rexpocket.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/** The colours the app gives a terminal; ARGB. */
internal data class TerminalTheme(
    val foreground: Int,
    val background: Int,
    val cursor: Int,
    val selection: Int,
    /** Up to 16 ANSI colours; empty resets to the library's built-in palette. */
    val palette: List<Int> = emptyList(),
    /** Draws white text in [foreground] when the background is too light for white text. */
    val darkenWhiteText: Boolean = false,
) {
    init {
        require(palette.size <= MAX_PALETTE_COLORS) {
            "palette may override at most $MAX_PALETTE_COLORS ANSI colours, got ${palette.size}"
        }
    }

    fun textOn(text: Int, background: Int): Int =
        if (darkenWhiteText && text == WHITE && Color(background).luminance() > MAX_LUMINANCE_UNDER_WHITE) foreground else text

    companion object {
        const val MAX_PALETTE_COLORS = 16
        private const val WHITE = -1

        /** White text on a lighter background has a WCAG contrast below 4.5. */
        private const val MAX_LUMINANCE_UNDER_WHITE = 1.05f / 4.5f - 0.05f
    }
}
