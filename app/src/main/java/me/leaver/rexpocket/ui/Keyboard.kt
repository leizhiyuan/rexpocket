package me.leaver.rexpocket.ui

import android.content.res.Configuration
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

// The two keyboards a terminal has to live with: the screen's, which comes and goes over the pane,
// and a real one on the desk, which needs the screen's bar out of the way.

/**
 * True while a keyboard that is not the screen's is attached: a tablet's cover, a keyboard over
 * Bluetooth or USB, a window on a desk. The activity handles `keyboard` and `keyboardHidden`
 * itself, so the configuration changes when one is connected or taken away rather than the app
 * being restarted around it.
 */
@Composable
internal fun rememberHardwareKeyboard(): Boolean {
    val configuration = LocalConfiguration.current
    return configuration.keyboard == Configuration.KEYBOARD_QWERTY &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
}

/**
 * Whether the key bar is drawn. It is the screen keyboard's bar - the keys a phone's keyboard has
 * no room for - so with a keyboard on the desk it is in the way and the pane gets the space, unless
 * someone asked to keep it.
 */
internal fun keyBarShown(hardwareKeyboard: Boolean, always: Boolean): Boolean = always || !hardwareKeyboard

/**
 * What of the pane the keyboard covers; its bottom is 0 while it is closed. The screen already
 * keeps the navigation bar clear of the pane, and the keyboard's inset counts that bar too, so it
 * is taken off: the dock rises by the rest, and so must the pane, or a gap opens between them and a
 * row more is pushed out at the top. Read its bottom in layout ([imeSlide]), not in composition:
 * it changes on every frame of the keyboard's animation.
 */
@Composable
internal fun imeCover(): WindowInsets = WindowInsets.ime.exclude(WindowInsets.navigationBars)

/**
 * What the pane reports of itself for [imeShift]: its height, the top of its cursor's row and the
 * bottom of what it drew. They change as the program draws (the cursor's row on every line of a
 * `cat`), so they are state read only by [imeSlide]'s layout, never by the screen's composition.
 *
 * [alternate] is whether the program is on the alternate screen: a full-screen program, which has
 * every row of the grid to itself and no history above it. See [imeRoomPx].
 */
@Stable
internal class PaneSlide {
    var paneHeightPx by mutableIntStateOf(0)
    var cursorTopPx by mutableStateOf<Int?>(null)
    var drawnBottomPx by mutableStateOf<Int?>(null)
    var alternate by mutableStateOf(false)
}

/**
 * Slides the pane up by [imeShift] of [ime] and [slide], reading both in the layout phase only, so
 * a keyboard opening or a cursor moving re-places the pane without recomposing the screen around it.
 * A full-screen program's pane is not slid but made smaller, by [imeRoom].
 * [bottomRoomPx] is the hidden header's space kept below a held grid in a compact window. The
 * keyboard must cover that empty space before it covers any of the grid.
 */
internal fun Modifier.imeSlide(ime: WindowInsets, slide: PaneSlide, bottomRoomPx: Int): Modifier = offset {
    val covered = (ime.getBottom(this) - bottomRoomPx).coerceAtLeast(0)
    val shift = if (slide.alternate) 0f else imeShift(covered, slide.paneHeightPx, slide.cursorTopPx, slide.drawnBottomPx)
    IntOffset(0, -shift.roundToInt())
}

/**
 * What the keyboard takes from the pane's height, in pixels: nothing for a shell or an agent on the
 * normal screen, which [imeSlide] moves instead, and what the keyboard covers for a program on the
 * alternate screen.
 *
 * An editor, a pager or htop draws every row of its grid and keeps nothing above it: its first lines
 * are not history that scrolling brings back, and sliding the pane up until its last line clears the
 * keyboard put the top lines - and the cursor in them - off the screen, where nothing reaches them.
 * So the pane is cut to the room the keyboard leaves, and with it the grid: the program is told the
 * rows that are on screen (the pane's size reaches Rex once it holds still, not on every frame of
 * the keyboard's animation) and draws its cursor and its last line inside them. A program that
 * leaves the alternate screen goes back to the slide, and the pane to its whole height.
 */
internal fun imeRoomPx(imePx: Int, alternate: Boolean): Int = if (alternate) imePx.coerceAtLeast(0) else 0

/**
 * Takes [imeRoomPx] of [ime] off the height this is given, in layout, so the grid the pane fits
 * follows the keyboard's inset without the screen around it recomposing.
 *
 * The node keeps the height it was given and the content sits at its top, cut short: a node that
 * reported the shorter height itself would be centred in the room it was given by the size
 * modifiers around it, and the dock, which covers the bottom of that room, would hide the middle.
 * The held shell grid is deliberately taller too; clip its painting at the same visible edge.
 */
internal fun Modifier.imeRoom(ime: WindowInsets, slide: PaneSlide): Modifier = drawWithContent {
    clipRect(bottom = (size.height - ime.getBottom(this)).coerceAtLeast(0f)) {
        this@drawWithContent.drawContent()
    }
}.layout { measurable, constraints ->
    val room = if (constraints.hasBoundedHeight) imeRoomPx(ime.getBottom(this), slide.alternate) else 0
    val height = (constraints.maxHeight - room).coerceAtLeast(0)
    val placeable = measurable.measure(constraints.copy(minHeight = minOf(constraints.minHeight, height), maxHeight = height))
    layout(placeable.width, if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height) { placeable.place(0, 0) }
}

/**
 * How far the pane slides up while the keyboard covers it. The terminal is not resized for the
 * keyboard - the program would take that as a window change and redraw everything - so the pane is
 * moved instead: up by what the keyboard covers, which puts the bottom of the terminal - the
 * prompt, the composer, the status line - back where it was, above the dock. That is for the normal
 * screen: a program on the alternate screen has no history to lose rows to, and its pane is made
 * smaller instead ([imeRoom]).
 *
 * What has to stay visible is the bottom of the grid, as long as that keeps the cursor on screen: a
 * full-screen program draws its own cursor and hides the terminal's (`pi`, `htop`, Claude Code all
 * do), and the rows it draws below the cursor are part of what is being typed into. But a new
 * shell, or any program whose cursor is near the top, would have the row being typed into slid
 * out under the top bar, where no scrolling reaches it - it is the live screen, not history. So
 * the pane never slides past the top of the cursor's row: it moves less, the cursor stays in view,
 * and what the keyboard then covers is the rows under the cursor, which such a screen has yet to fill.
 *
 * And the bottom of the grid only matters when something is drawn there. A short screen - a new
 * shell, a few prompts, the screen after a clear - ends at the cursor's row with nothing under it,
 * so the pane moves only as far as that last drawn row needs to clear the keyboard: not at all
 * while it is already above it. Sliding it by the cursor's row alone put the cursor on the top
 * line and the prompts above it out of view, for empty rows the keyboard could have covered.
 *
 * [cursorTopPx] is the top of the cursor's row in the pane, or null when no cursor shows.
 * [drawnBottomPx] is the bottom of the last drawn row, at or under the cursor's, or null when the
 * drawing reaches the last row of the grid (or a full-screen program owns it).
 */
internal fun imeShift(imePx: Int, paneHeightPx: Int, cursorTopPx: Int? = null, drawnBottomPx: Int? = null): Float {
    if (imePx <= 0 || paneHeightPx <= 0) return 0f
    val full = minOf(imePx, paneHeightPx)
    if (cursorTopPx == null) return full.toFloat()
    val toCursor = minOf(full, maxOf(0, cursorTopPx))
    if (drawnBottomPx == null) return toCursor.toFloat()
    val needed = drawnBottomPx - (paneHeightPx - imePx)
    return minOf(toCursor, maxOf(0, needed)).toFloat()
}
