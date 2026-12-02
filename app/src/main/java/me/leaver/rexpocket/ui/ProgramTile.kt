package me.leaver.rexpocket.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.ProgramMark
import me.leaver.rexpocket.core.WindowInfo
import me.leaver.rexpocket.core.programInitial
import me.leaver.rexpocket.core.programMark
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// The tile that says what runs in a pane, as the desktop's sidebar does: a light plate with the
// program's own mark for an agent or a tool the app knows, the terminal tile for a shell, and
// the program's initial for anything else. The shared plate keeps artwork legible on both
// themes without recoloring a product icon.

/** The tile for [program], a name such as `pi` or `zsh`; null is a pane with nothing reported yet. */
@Composable
internal fun ProgramTile(
    program: String?,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    reportedApp: String? = null,
) {
    when (val art = markArt(programMark(program, reportedApp))) {
        MarkArt.Shell -> TerminalTile(modifier, size)
        is PlateArt -> {
            val shape = RoundedCornerShape(size * 0.27f)
            val fullBleed = art is PlateArt.Icon && art.fullBleed
            Box(
                modifier.size(size).clip(shape)
                    .then(if (fullBleed) Modifier else Modifier.background(Colors.tile))
                    .border(1.dp, Colors.edge, shape),
                contentAlignment = Alignment.Center,
            ) {
                when (art) {
                    is PlateArt.Icon -> Glyph(art.id, Color.Unspecified, size = if (art.fullBleed) size else size * 0.62f)
                    PlateArt.Initial -> Text(
                        programInitial(program),
                        color = Colors.tileInk,
                        fontSize = (size.value * 0.42f).sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                    )
                    is PlateArt.Tool -> {
                        val ink = Colors.tileInk
                        val accent = markAccent(art.kind)
                        Canvas(Modifier.size(size * 0.62f)) { drawToolMark(art.kind, ink, accent) }
                    }
                }
            }
        }
    }
}

/** The pane icons on a tab, staying within [size] so single- and multi-pane tabs share one keyline. */
@Composable
internal fun TabPaneIcons(
    window: WindowInfo?,
    state: PocketState,
    size: Dp = 36.dp,
    outline: Color = Colors.surface,
) {
    @Composable
    fun paneTile(blockId: String?, tileSize: Dp) {
        ProgramTile(
            blockId?.let(state.programs::get),
            size = tileSize,
            reportedApp = blockId?.let { state.blockStatus[it]?.app },
        )
    }

    val focus = window?.focusedBlock()
    val others = window?.blocks.orEmpty().filter { it.id != focus?.id }.take(2)
    val panes = listOfNotNull(focus) + others
    if (panes.size < 2) {
        paneTile(focus?.id, size)
        return
    }

    // Fan back panes up-right inside the same square so the focused pane stays unobstructed at front-left,
    // and wrap each tile in a surface halo instead of painting over its own border rim.
    val halo = 1.dp
    val tileSize = size * if (panes.size == 2) 0.75f else 0.67f
    val step = (size - tileSize) / (panes.size - 1)
    val innerSize = tileSize - halo * 2
    val haloShape = RoundedCornerShape(innerSize * 0.27f + halo)
    Box(Modifier.size(size)) {
        for (index in panes.indices.reversed()) {
            Box(
                Modifier
                    .offset(x = step * index, y = (size - tileSize) - step * index)
                    .background(outline, haloShape)
                    .padding(halo),
            ) {
                paneTile(panes[index].id, innerSize)
            }
        }
    }
}

private enum class ToolMark { Vim, Emacs, Docker, Node, Python, Git, Ssh, Top }

private sealed interface MarkArt {
    data object Shell : MarkArt
}

private sealed interface PlateArt : MarkArt {
    data object Initial : PlateArt
    data class Icon(@DrawableRes val id: Int, val fullBleed: Boolean = false) : PlateArt
    data class Tool(val kind: ToolMark) : PlateArt
}

// One exhaustive dispatch guarantees every ProgramMark resolves to a valid visual at compile time.
private fun markArt(mark: ProgramMark): MarkArt = when (mark) {
    ProgramMark.Shell -> MarkArt.Shell
    ProgramMark.Other -> PlateArt.Initial
    ProgramMark.Pi -> PlateArt.Icon(R.drawable.ic_agent_pi)
    ProgramMark.Claude -> PlateArt.Icon(R.drawable.ic_agent_claude)
    ProgramMark.Codex -> PlateArt.Icon(R.drawable.ic_agent_codex)
    ProgramMark.Gemini -> PlateArt.Icon(R.drawable.ic_agent_gemini)
    ProgramMark.Cursor -> PlateArt.Icon(R.drawable.ic_agent_cursor)
    ProgramMark.OpenCode -> PlateArt.Icon(R.drawable.ic_agent_opencode)
    ProgramMark.Copilot -> PlateArt.Icon(R.drawable.ic_agent_copilot)
    ProgramMark.Antigravity -> PlateArt.Icon(R.drawable.ic_agent_antigravity)
    ProgramMark.Devin -> PlateArt.Icon(R.drawable.ic_agent_devin)
    ProgramMark.Droid -> PlateArt.Icon(R.drawable.ic_agent_droid, fullBleed = true)
    ProgramMark.OhMyPi -> PlateArt.Icon(R.drawable.ic_agent_oh_my_pi)
    ProgramMark.Crush -> PlateArt.Icon(R.drawable.ic_agent_crush)
    ProgramMark.Grok -> PlateArt.Icon(R.drawable.ic_agent_grok)
    ProgramMark.Amp -> PlateArt.Icon(R.drawable.ic_agent_amp)
    ProgramMark.Cline -> PlateArt.Icon(R.drawable.ic_agent_cline)
    ProgramMark.Qoder -> PlateArt.Icon(R.drawable.ic_agent_qoder)
    ProgramMark.Qwen -> PlateArt.Icon(R.drawable.ic_agent_qwen)
    ProgramMark.Kimi -> PlateArt.Icon(R.drawable.ic_agent_kimi)
    ProgramMark.Muse -> PlateArt.Icon(R.drawable.ic_agent_muse)
    ProgramMark.CodeBuddy -> PlateArt.Icon(R.drawable.ic_agent_codebuddy)
    ProgramMark.Trae -> PlateArt.Icon(R.drawable.ic_agent_trae, fullBleed = true)
    ProgramMark.MiniMax -> PlateArt.Icon(R.drawable.ic_agent_minimax)
    ProgramMark.Fx -> PlateArt.Icon(R.drawable.ic_agent_fx)
    ProgramMark.Vim -> PlateArt.Tool(ToolMark.Vim)
    ProgramMark.Emacs -> PlateArt.Tool(ToolMark.Emacs)
    ProgramMark.Docker -> PlateArt.Tool(ToolMark.Docker)
    ProgramMark.Node -> PlateArt.Tool(ToolMark.Node)
    ProgramMark.Python -> PlateArt.Tool(ToolMark.Python)
    ProgramMark.Git -> PlateArt.Tool(ToolMark.Git)
    ProgramMark.Ssh -> PlateArt.Tool(ToolMark.Ssh)
    ProgramMark.Top -> PlateArt.Tool(ToolMark.Top)
}

/** The one colour a mark may carry beside its ink; most carry none. */
private fun markAccent(mark: ToolMark): Color = when (mark) {
    ToolMark.Node -> Color(0xFF3C873A)
    ToolMark.Python -> Color(0xFF3776AB)
    ToolMark.Docker -> Color(0xFF1D63ED)
    ToolMark.Git -> Color(0xFFF05032)
    ToolMark.Vim -> Color(0xFF019733)
    ToolMark.Emacs, ToolMark.Ssh, ToolMark.Top -> Color.Unspecified
}

/** Draws [mark] in a square canvas, on a 24-unit grid. */
private fun DrawScope.drawToolMark(mark: ToolMark, ink: Color, accent: Color) {
    val u = size.width / 24f
    val stroke = Stroke(width = 2f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun p(x: Float, y: Float) = Offset(x * u, y * u)
    fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color = ink) =
        drawLine(color, p(x1, y1), p(x2, y2), 2f * u, StrokeCap.Round)
    fun path(color: Color = ink, build: Path.() -> Unit) = drawPath(Path().apply(build), color, style = stroke)
    val tint = if (accent == Color.Unspecified) ink else accent
    when (mark) {
        // The editor's V, on a green diamond's corner.
        ToolMark.Vim -> {
            path(tint) {
                moveTo(12f * u, 2.5f * u)
                lineTo(21.5f * u, 12f * u)
                lineTo(12f * u, 21.5f * u)
                lineTo(2.5f * u, 12f * u)
                close()
            }
            path {
                moveTo(8f * u, 8f * u)
                lineTo(12f * u, 16f * u)
                lineTo(16f * u, 8f * u)
            }
        }
        // An E in a ring.
        ToolMark.Emacs -> {
            drawCircle(ink, 9f * u, p(12f, 12f), style = stroke)
            path {
                moveTo(15f * u, 8f * u)
                lineTo(9f * u, 8f * u)
                lineTo(9f * u, 16f * u)
                lineTo(15f * u, 16f * u)
            }
            line(9f, 12f, 13.5f, 12f)
        }
        // Containers stacked on a hull.
        ToolMark.Docker -> {
            for ((x, y) in listOf(5f to 10f, 9f to 10f, 13f to 10f, 9f to 6f)) {
                drawRoundRect(tint, p(x, y), Size(3.2f * u, 3.2f * u), CornerRadius(0.6f * u))
            }
            path(tint) {
                moveTo(2.5f * u, 14.5f * u)
                lineTo(19f * u, 14.5f * u)
                quadraticTo(21f * u, 14.5f * u, 21.5f * u, 12.5f * u)
                moveTo(2.5f * u, 14.5f * u)
                quadraticTo(4f * u, 20f * u, 11f * u, 20f * u)
                quadraticTo(17f * u, 20f * u, 19f * u, 14.5f * u)
            }
        }
        // A hexagon.
        ToolMark.Node -> path(tint) {
            for (i in 0..5) {
                val a = (PI / 6 + i * PI / 3).toFloat()
                val x = 12f + cos(a) * 9f
                val y = 12f + sin(a) * 9f
                if (i == 0) moveTo(x * u, y * u) else lineTo(x * u, y * u)
            }
            close()
        }
        // Two interlocking hooks.
        ToolMark.Python -> {
            path(tint) {
                moveTo(12f * u, 11f * u)
                lineTo(7f * u, 11f * u)
                quadraticTo(4f * u, 11f * u, 4f * u, 14f * u)
                lineTo(4f * u, 16f * u)
                quadraticTo(4f * u, 19f * u, 7f * u, 19f * u)
                lineTo(9f * u, 19f * u)
                moveTo(9f * u, 11f * u)
                lineTo(9f * u, 7f * u)
                quadraticTo(9f * u, 4f * u, 12f * u, 4f * u)
                lineTo(15f * u, 4f * u)
                quadraticTo(18f * u, 4f * u, 18f * u, 7f * u)
                lineTo(18f * u, 10f * u)
            }
            path {
                moveTo(12f * u, 13f * u)
                lineTo(17f * u, 13f * u)
                quadraticTo(20f * u, 13f * u, 20f * u, 10f * u)
                moveTo(15f * u, 13f * u)
                lineTo(15f * u, 17f * u)
                quadraticTo(15f * u, 20f * u, 12f * u, 20f * u)
                lineTo(9f * u, 20f * u)
            }
        }
        // A branch leaving its trunk.
        ToolMark.Git -> {
            line(7f, 4f, 7f, 20f, tint)
            path(tint) {
                moveTo(17f * u, 9f * u)
                quadraticTo(17f * u, 14f * u, 7f * u, 15f * u)
            }
            drawCircle(tint, 2.4f * u, p(17f, 7f), style = stroke)
            drawCircle(tint, 2.4f * u, p(7f, 4f))
            drawCircle(tint, 2.4f * u, p(7f, 20f))
        }
        // A remote machine: a screen with a prompt and a link.
        ToolMark.Ssh -> {
            drawRoundRect(ink, p(3f, 4f), Size(18f * u, 13f * u), CornerRadius(2f * u), style = stroke)
            path {
                moveTo(7f * u, 8.5f * u)
                lineTo(9.5f * u, 10.5f * u)
                lineTo(7f * u, 12.5f * u)
            }
            line(12f, 20f, 12f, 17f)
            line(8f, 20f, 16f, 20f)
        }
        // Bars of a meter.
        ToolMark.Top -> {
            line(6f, 19f, 6f, 13f)
            line(10f, 19f, 10f, 7f)
            line(14f, 19f, 14f, 10f)
            line(18f, 19f, 18f, 5f)
        }
    }
}
