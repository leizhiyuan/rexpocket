package me.leaver.rexpocket.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf

import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import me.leaver.rexpocket.R
import me.leaver.rexpocket.data.DesignMode
import me.leaver.rexpocket.data.TerminalThemePreset
import me.leaver.rexpocket.terminal.TerminalTheme

/**
 * The app's one design system, in the appearances a theme has: the light grouped paper and the
 * near-black the reference terminal uses at night, plus one of each for the presets that carry a
 * palette of their own. Blue marks actions, and green marks the terminal prompt in every theme.
 *
 * Contrast, measured against [Colors.surface] and [Colors.bg], the weakest of the nine palettes:
 * ink 9.9, muted 5.3, accent 4.8, ok 4.9, amber 4.5, danger 5.2. Text on [Colors.accent] is
 * [Colors.onAccent]; the terminal glyph on [Colors.badge] is [Colors.badgeInk] at 4.5.
 */
private data class Palette(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val raised: Color,
    val terminal: Color,
    val key: Color,
    val keyOn: Color,
    val line: Color,
    val edge: Color,
    val shadow: Color,
    val ink: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val ok: Color,
    val amber: Color,
    val danger: Color,
    val badge: Color,
    val badgeInk: Color,
    val tile: Color,
    val tileInk: Color,
    val scrim: Color,
)

private val Light = Palette(
    dark = false,
    bg = Color(0xFFF2F2F7),
    surface = Color(0xFFFFFFFF),
    raised = Color(0xFFFFFFFF),
    terminal = Color(0xFFFFFFFF),
    key = Color(0xFFE9E9EF),
    keyOn = Color(0xFFDCE7FB),
    line = Color(0xFFD9D9DE),
    edge = Color(0x0F000000),
    shadow = Color(0x40000000),
    ink = Color(0xFF1C1C1E),
    muted = Color(0xFF63636A),
    accent = Color(0xFF0A62E8),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF137A3D),
    amber = Color(0xFF9A6300),
    danger = Color(0xFFC7162B),
    badge = Color(0xFFE9E9EF),
    badgeInk = Color(0xFF137A3D),
    tile = Color(0xFFF2F0EB),
    tileInk = Color(0xFF1C1C1E),
    scrim = Color(0x40000000),
)

private val Dark = Palette(
    dark = true,
    bg = Color(0xFF0A0A0B),
    surface = Color(0xFF161618),
    raised = Color(0xFF242427),
    terminal = Color(0xFF0A0A0B),
    key = Color(0xFF232326),
    keyOn = Color(0xFF12345C),
    line = Color(0xFF2C2C2E),
    edge = Color(0xFF323236),
    shadow = Color(0x00000000),
    ink = Color(0xFFF2F2F7),
    muted = Color(0xFF98989F),
    accent = Color(0xFF0A84FF),
    onAccent = Color(0xFFFFFFFF),
    ok = Color(0xFF30D158),
    amber = Color(0xFFFFD60A),
    danger = Color(0xFFFF453A),
    badge = Color(0xFF2C2C2E),
    badgeInk = Color(0xFF30D158),
    tile = Color(0xFFE9E7E2),
    tileInk = Color(0xFF1C1C1E),
    scrim = Color(0x99000000),
)

/** Merino, a warm paper: the preset's own white, used as the page the whole app draws on. */
private val MerinoLightPalette = Light.copy(
    bg = Color(0xFFFAF9F6),
    terminal = Color(0xFFFAF9F6),
    key = Color(0xFFEDEBE6),
    keyOn = Color(0xFFDCE7FB),
    line = Color(0xFFE2DFD9),
    badge = Color(0xFFEDEBE6),
)

/** Solarized Light: the preset's cream page, with its own inks darkened until they read as text. */
private val SolarizedLightPalette = Light.copy(
    bg = Color(0xFFEEE8D5),
    surface = Color(0xFFFDF6E3),
    raised = Color(0xFFFDF6E3),
    terminal = Color(0xFFFDF6E3),
    key = Color(0xFFE4DDC8),
    keyOn = Color(0xFFD7CFB8),
    line = Color(0xFFD6CFB8),
    ink = Color(0xFF073642),
    muted = Color(0xFF4C6068),
    accent = Color(0xFF175F91),
    onAccent = Color(0xFFFDF6E3),
    ok = Color(0xFF506000),
    amber = Color(0xFF7A5600),
    danger = Color(0xFFA82A26),
    badge = Color(0xFFE4DDC8),
    badgeInk = Color(0xFF506000),
)

/** GitHub's dark, which the Slate preset borrows: a blue-black page and one accent blue. */
private val SlateDarkPalette = Dark.copy(
    bg = Color(0xFF0D1117),
    surface = Color(0xFF161B22),
    raised = Color(0xFF21262D),
    terminal = Color(0xFF0D1117),
    key = Color(0xFF21262D),
    keyOn = Color(0xFF1F3A5F),
    line = Color(0xFF30363D),
    edge = Color(0xFF3D444D),
    ink = Color(0xFFE6EDF3),
    muted = Color(0xFF9198A1),
    accent = Color(0xFF58A6FF),
    onAccent = Color(0xFF0D1117),
    ok = Color(0xFF3FB950),
    amber = Color(0xFFD29922),
    danger = Color(0xFFF85149),
    badge = Color(0xFF21262D),
    badgeInk = Color(0xFF3FB950),
)

/** Pure black, so nothing the app draws floats above an AMOLED panel's off pixels. */
private val PureBlackPalette = Dark.copy(
    bg = Color(0xFF000000),
    surface = Color(0xFF0A0A0A),
    raised = Color(0xFF171717),
    terminal = Color(0xFF000000),
    key = Color(0xFF171717),
    line = Color(0xFF222222),
    edge = Color(0xFF2A2A2A),
    badge = Color(0xFF1A1A1A),
)

/** Tokyo Night: the preset's indigo page, and its own soft blue for the one action colour. */
private val TokyoNightPalette = Dark.copy(
    bg = Color(0xFF1A1B26),
    surface = Color(0xFF1F2030),
    raised = Color(0xFF292E42),
    terminal = Color(0xFF1A1B26),
    key = Color(0xFF292E42),
    keyOn = Color(0xFF33467C),
    line = Color(0xFF2F3549),
    edge = Color(0xFF3B4261),
    ink = Color(0xFFC0CAF5),
    muted = Color(0xFF9AA5CE),
    accent = Color(0xFF7AA2F7),
    onAccent = Color(0xFF1A1B26),
    ok = Color(0xFF9ECE6A),
    amber = Color(0xFFE0AF68),
    danger = Color(0xFFF7768E),
    badge = Color(0xFF292E42),
    badgeInk = Color(0xFF9ECE6A),
)

/**
 * Catppuccin Mocha, read off the desktop's terminal theme: the mantle is the page so cards can be
 * the base the terminal itself is drawn on. The tile plate stays the shared light one, since the
 * program artwork is drawn for it.
 */
private val CatppuccinMochaPalette = Dark.copy(
    bg = Color(0xFF181825),
    surface = Color(0xFF1E1E2E),
    raised = Color(0xFF313244),
    terminal = Color(0xFF1E1E2E),
    key = Color(0xFF313244),
    keyOn = Color(0xFF45475A),
    line = Color(0xFF45475A),
    edge = Color(0xFF585B70),
    ink = Color(0xFFCDD6F4),
    muted = Color(0xFFA6ADC8),
    accent = Color(0xFF89B4FA),
    onAccent = Color(0xFF1E1E2E),
    ok = Color(0xFFA6E3A1),
    amber = Color(0xFFF9E2AF),
    danger = Color(0xFFF38BA8),
    badge = Color(0xFF313244),
    badgeInk = Color(0xFFA6E3A1),
    scrim = Color(0x99000000),
)

/** Alabaster Bright, for e-ink screens: every surface is white, so [plate] draws a rim around each control. */
private val AlabasterBrightPalette = Light.copy(
    bg = Color(0xFFFFFFFF),
    key = Color(0xFFFFFFFF),
    keyOn = Color(0xFFC7DDF8),
    line = Color(0xFFB0B0B0),
    edge = Color(0xFF6E6E6E),
    shadow = Color(0x00000000),
    ink = Color(0xFF000000),
    muted = Color(0xFF3D3D3D),
    badge = Color(0xFFFFFFFF),
    tile = Color(0xFFFFFFFF),
    tileInk = Color(0xFF000000),
)

/**
 * The palette a preset brings with it, or null when the preset only bends the terminal's ink and
 * leaves the app in the system's own appearance.
 */
private val TerminalThemePreset.palette: Palette?
    get() = when (this) {
        TerminalThemePreset.Auto -> null
        TerminalThemePreset.MerinoLight -> MerinoLightPalette
        TerminalThemePreset.SolarizedLight -> SolarizedLightPalette
        TerminalThemePreset.SlateDark -> SlateDarkPalette
        TerminalThemePreset.PureBlack -> PureBlackPalette
        TerminalThemePreset.TokyoNight -> TokyoNightPalette
        TerminalThemePreset.CatppuccinMocha -> CatppuccinMochaPalette
        TerminalThemePreset.AlabasterBright -> AlabasterBrightPalette
    }

/**
 * The palette is the current appearance, read through state so every screen that reads a colour is
 * recomposed when the phone goes from light to dark. [RexTheme] sets it once per appearance.
 */
object Colors {
    private var palette by mutableStateOf(Light)

    /** The page. */
    val bg: Color get() = palette.bg

    /** A card, a sheet, a row: the surface that holds content. */
    val surface: Color get() = palette.surface

    /**
     * A control that floats over the content: the home's pills, the terminal's dock and pane bar.
     * White in the day; at night one step lighter than a card, because a shadow does not show there.
     */
    val raised: Color get() = palette.raised

    /** The pane's own paper: white in the day, the page at night. */
    val terminal: Color get() = palette.terminal

    /** A key in the dock, the plus, an inactive plate. */
    val key: Color get() = palette.key

    /** The armed plate behind a latched key such as Ctrl. */
    val keyOn: Color get() = palette.keyOn

    /** Hairlines and inactive edges. Decoration only, never a control boundary. */
    val line: Color get() = palette.line

    /** The rim of a floating control: barely there in the day, the only edge at night. */
    val edge: Color get() = palette.edge

    /** The shadow under a floating control; none at night. */
    val shadow: Color get() = palette.shadow

    /** Titles and body text. */
    val ink: Color get() = palette.ink

    /** Labels, captions, secondary detail, and the key labels. */
    val muted: Color get() = palette.muted

    /** The one action colour: links, buttons, the live tab. */
    val accent: Color get() = palette.accent

    /** Text and icons drawn on [accent]. */
    val onAccent: Color get() = palette.onAccent

    /** Running, online, joined, a direct path. */
    val ok: Color get() = palette.ok

    /** Waiting on a person, a warning. */
    val amber: Color get() = palette.amber

    /** Something failed, or an action that removes. */
    val danger: Color get() = palette.danger

    /** The tile behind a terminal glyph. */
    val badge: Color get() = palette.badge

    /** The glyph on [badge]. */
    val badgeInk: Color get() = palette.badgeInk

    /**
     * The light plate behind a program's mark - an agent, an editor - as the desktop's sidebar draws
     * it. Light in both appearances, so a mark reads the same. Shells use [badge].
     */
    val tile: Color get() = palette.tile

    /** A program's mark on [tile]. */
    val tileInk: Color get() = palette.tileInk

    /** Behind a sheet. */
    val scrim: Color get() = palette.scrim

    /** Nothing drawn; the far end of an edge fade. A token rather than a literal at the call site. */
    val clear: Color = Color(0x00000000)

    /** True while the night palette is in use. */
    val isDark: Boolean get() = palette.dark

    /** Selected terminal color preset; [TerminalThemePreset.Auto] follows [isDark]. */
    var terminalPreset by mutableStateOf(TerminalThemePreset.Auto)
        private set

    internal fun use(dark: Boolean, preset: TerminalThemePreset = TerminalThemePreset.Auto) {
        val next = preset.palette ?: if (dark) Dark else Light
        if (palette != next) palette = next
        if (terminalPreset != preset) terminalPreset = preset
    }
}

/**
 * Applies the selected appearance and keeps the system bars in step with it. The
 * Material theme under it carries the same colours, so the platform's own pieces - the ripple on a
 * press, a dialog, a menu - look like the rest of the app.
 */
@Composable
fun RexTheme(
    designMode: DesignMode,
    themePreset: TerminalThemePreset = TerminalThemePreset.Auto,
    content: @Composable () -> Unit,
) {
    val designDark = when (designMode) {
        DesignMode.System -> isSystemInDarkTheme()
        DesignMode.Light -> false
        DesignMode.Dark -> true
    }
    val p = themePreset.palette ?: if (designDark) Dark else Light
    val dark = p.dark
    val scheme = if (dark) {
        darkColorScheme(
            primary = p.accent, onPrimary = p.onAccent, background = p.bg, onBackground = p.ink,
            surface = p.surface, onSurface = p.ink, onSurfaceVariant = p.muted, outline = p.line,
            outlineVariant = p.line, surfaceContainer = p.raised, surfaceContainerHigh = p.raised,
            surfaceContainerHighest = p.key, error = p.danger, scrim = p.scrim,
        )
    } else {
        lightColorScheme(
            primary = p.accent, onPrimary = p.onAccent, background = p.bg, onBackground = p.ink,
            surface = p.surface, onSurface = p.ink, onSurfaceVariant = p.muted, outline = p.line,
            outlineVariant = p.line, surfaceContainer = p.raised, surfaceContainerHigh = p.raised,
            surfaceContainerHighest = p.key, error = p.danger, scrim = p.scrim,
        )
    }
    SideEffect { Colors.use(dark, themePreset) }
    SystemBarAppearance(dark)
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
internal fun SystemBarAppearance(dark: Boolean) {
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window
            ?: view.context.findActivity()?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
}

/** A full-screen Dialog is centred in the area between the system bars but sized for the whole screen, so it sits off the screen's edges. */
@Composable
internal fun DialogEdgeToEdge() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            window.setGravity(Gravity.TOP or Gravity.START)
            val attributes = window.attributes
            attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attributes
        }
        onDispose {}
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** The spacing scale, in the steps the screens actually use. */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 20.dp
    val xxl = 28.dp
}

object Radius {
    val chip = 12.dp
    val card = 16.dp
    val dock = 24.dp
    val sheet = 24.dp
}

/**
 * Five sizes, five jobs: an empty screen's title, a sheet or dialog title, a row's title, a group
 * header, and a label. Nothing else is allowed, which is what keeps the app from collecting a dozen
 * near-identical font sizes. They are the platform's own steps (headline, title, body, title-small,
 * body-small) rather than a second scale beside it.
 */
object TextStyles {
    val display = 28.sp
    val title = 20.sp
    val body = 16.sp
    val subhead = 14.sp
    val label = 13.sp
}

/** Line height for multi-line labels at [TextStyles.label], such as a dialog's hint. */
val labelLeading: TextUnit = 18.sp

/**
 * The terminal's own paper and ink, for the appearance in use: white paper in the day, the page at
 * night. Every palette entry stays the program's; only the defaults a program never sets bend.
 */
internal data class TerminalThemeColors(
    val background: Color,
    val foreground: Color,
    val cursor: Color,
    val selection: Color,
    /** The 16 ANSI colours a program names by number; empty keeps libghostty's own. */
    val palette: List<Color> = emptyList(),
    val darkenWhiteText: Boolean = false,
)

/**
 * The mark each preset wears in Settings. One family with the rest of the icons - Material Symbols
 * Rounded, 24 dp, one weight - so the list reads as settings, not as a row of colour chips.
 */
internal val TerminalThemePreset.mark: Int
    get() = when (this) {
        TerminalThemePreset.Auto -> R.drawable.ic_brightness_auto
        TerminalThemePreset.MerinoLight -> R.drawable.ic_light_mode
        TerminalThemePreset.SlateDark -> R.drawable.ic_dark_mode
        TerminalThemePreset.PureBlack -> R.drawable.ic_nightlight
        TerminalThemePreset.SolarizedLight -> R.drawable.ic_wb_twilight
        TerminalThemePreset.TokyoNight -> R.drawable.ic_nights_stay
        TerminalThemePreset.CatppuccinMocha -> R.drawable.ic_nights_stay
        TerminalThemePreset.AlabasterBright -> R.drawable.ic_contrast
    }

internal fun TerminalThemePreset.colors(dark: Boolean): TerminalThemeColors = when (this) {
    TerminalThemePreset.Auto -> TerminalThemeColors(
        background = if (dark) Dark.terminal else Light.terminal,
        foreground = if (dark) Dark.ink else Light.ink,
        cursor = if (dark) Dark.accent else Light.accent,
        selection = if (dark) Dark.line else Light.line,
    )
    TerminalThemePreset.MerinoLight -> TerminalThemeColors(
        background = Color(0xFFFAF9F6),
        foreground = Color(0xFF1C1C1E),
        cursor = Color(0xFF0A62E8),
        selection = Color(0xFFDCE7FB),
    )
    TerminalThemePreset.SlateDark -> TerminalThemeColors(
        background = Color(0xFF0D1117),
        foreground = Color(0xFFE6EDF3),
        cursor = Color(0xFF58A6FF),
        selection = Color(0xFF264F78),
    )
    TerminalThemePreset.PureBlack -> TerminalThemeColors(
        background = Color(0xFF000000),
        foreground = Color(0xFFF2F2F7),
        cursor = Color(0xFF0A84FF),
        selection = Color(0xFF2C2C2E),
    )
    TerminalThemePreset.SolarizedLight -> TerminalThemeColors(
        background = Color(0xFFFDF6E3),
        foreground = Color(0xFF073642),
        cursor = Color(0xFF268BD2),
        selection = Color(0xFFEEE8D5),
    )
    TerminalThemePreset.TokyoNight -> TerminalThemeColors(
        background = Color(0xFF1A1B26),
        foreground = Color(0xFFC0CAF5),
        cursor = Color(0xFF7AA2F7),
        selection = Color(0xFF33467C),
    )
    TerminalThemePreset.CatppuccinMocha -> TerminalThemeColors(
        background = Color(0xFF1E1E2E),
        foreground = Color(0xFFCDD6F4),
        cursor = Color(0xFFCDD6F4),
        selection = Color(0xFF45475A),
        // The desktop's catppuccin mocha terminal: the eight normal colours, then the same eight
        // again, the brighter black being the one difference.
        palette = listOf(
            Color(0xFF1E1E2E), Color(0xFFF38BA8), Color(0xFFA6E3A1), Color(0xFFF9E2AF),
            Color(0xFF89B4FA), Color(0xFFF5C2E7), Color(0xFF94E2D5), Color(0xFFCDD6F4),
            Color(0xFF585B70), Color(0xFFF38BA8), Color(0xFFA6E3A1), Color(0xFFF9E2AF),
            Color(0xFF89B4FA), Color(0xFFF5C2E7), Color(0xFF94E2D5), Color(0xFFCDD6F4),
        ),
    )
    TerminalThemePreset.AlabasterBright -> TerminalThemeColors(
        background = Color(0xFFFFFFFF),
        foreground = Color(0xFF000000),
        cursor = Color(0xFF000000),
        selection = Color(0xFFBFDBFE),
        // The bright colours of Alabaster by Nikita Prokopov (MIT), in the iTerm2-Color-Schemes version.
        palette = listOf(
            Color(0xFF000000), Color(0xFFF05050), Color(0xFF60CB00), Color(0xFFF2AF50),
            Color(0xFF007ACC), Color(0xFFE64CE6), Color(0xFF00AACB), Color(0xFFFFFFFF),
            Color(0xFF666666), Color(0xFFF05050), Color(0xFF60CB00), Color(0xFFF2AF50),
            Color(0xFF007ACC), Color(0xFFE64CE6), Color(0xFF00AACB), Color(0xFFFFFFFF),
        ),
        darkenWhiteText = true,
    )
}

internal fun terminalTheme(): TerminalTheme {
    val c = Colors.terminalPreset.colors(Colors.isDark)
    return TerminalTheme(
        foreground = c.foreground.toArgb(),
        background = c.background.toArgb(),
        cursor = c.cursor.toArgb(),
        selection = c.selection.toArgb(),
        palette = c.palette.map { it.toArgb() },
        darkenWhiteText = c.darkenWhiteText,
    )
}
