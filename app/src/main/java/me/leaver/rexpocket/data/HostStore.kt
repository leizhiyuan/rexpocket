package me.leaver.rexpocket.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.leaver.rexpocket.core.TailscaleMode
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class SavedHost(
    val id: String,
    val label: String,
    val host: String,
    val port: Int,
    val plaintext: Boolean,
    /** Reach this host through the built-in Tailscale node instead of the phone's network. */
    val viaTailscale: Boolean = false,
    /** The SSH account when Rex is reached over SSH, empty when Rex listens on a port. */
    val sshUser: String = "",
    val sshPassword: String = "",
    val sshPrivateKey: String = "",
    val sshPassphrase: String = "",
    /** The `SHA256:...` the person confirmed, empty until the first connection asks. */
    val sshHostKey: String = "",
) {
    val viaSsh: Boolean get() = sshUser.isNotBlank()
}

/** Settings for reaching tailnet hosts: built-in tsnet node (and its name) or the phone's Tailscale app. */
data class TailscaleSettings(
    val mode: TailscaleMode = TailscaleMode.BuiltIn,
    val enabled: Boolean = false,
    val hostname: String = "",
    val controlUrl: String = "",
)

enum class KeepConnected(val minutes: Int) {
    Off(0), One(1), Five(5), Fifteen(15), Thirty(30);

    companion object {
        fun fromMinutes(minutes: Int) = entries.firstOrNull { it.minutes == minutes } ?: Fifteen
    }
}

enum class DesignMode { System, Light, Dark }

enum class TerminalThemePreset {
    Auto,
    MerinoLight,
    SlateDark,
    PureBlack,
    SolarizedLight,
    TokyoNight,
    CatppuccinMocha,
    AlabasterBright,
}

/** Whether remote programs may read the device clipboard via OSC 52 / OSC 5522. */
enum class ClipboardReadPolicy { Off, Ask, Always }

/**
 * How the software keyboard is asked to handle terminal input:
 * - [Autocorrect]: normal text input with autocorrect enabled (default).
 * - [NoSuggestions]: asks the keyboard to turn off suggestions and autocorrect while keeping its normal layout.
 * - [Raw]: uses visible-password input so keyboards also disable smart punctuation, double-space periods and auto-spacing.
 */
enum class KeyboardInputMode(val pref: String) {
    Autocorrect("autocorrect"),
    NoSuggestions("no_suggestions"),
    Raw("raw");

    /** The next choice, in the order the settings row steps through them. */
    fun next(): KeyboardInputMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromPref(value: String?): KeyboardInputMode = entries.firstOrNull { it.pref == value } ?: Autocorrect
    }
}

/**
 * How the C-c key behaves: a tap sends it, as it always has; it needs a hold unless the program
 * is working or waiting, so a stray tap cannot wipe a half-written prompt; or it is not on the bar
 * at all, and Ctrl then `c` sends it.
 */
enum class CtrlCKey(val pref: String) {
    Tap("tap"), Hold("hold"), Hidden("hidden");

    /** The next choice, in the order the settings row steps through them. */
    fun next(): CtrlCKey = entries[(ordinal + 1) % entries.size]

    /** True when a plain tap sends C-c; otherwise the tap only says to hold it (or the key is hidden). */
    fun tapSends(busy: Boolean): Boolean = when (this) {
        Tap -> true
        Hold -> busy
        Hidden -> false
    }

    companion object {
        fun fromPref(value: String?): CtrlCKey = entries.firstOrNull { it.pref == value } ?: Tap
    }
}

class HostStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rexpocket", Context.MODE_PRIVATE)
    private val secrets = SecretBox()

    fun list(): List<SavedHost> {
        val raw = prefs.getString(KEY_HOSTS, "[]") ?: "[]"
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SavedHost(
                        id = o.optString("id"),
                        label = o.optString("label"),
                        host = o.optString("host"),
                        port = o.optInt("port", 7297),
                        plaintext = o.optBoolean("plaintext", true),
                        viaTailscale = o.optBoolean("viaTailscale", false),
                        sshUser = o.optString("sshUser", ""),
                        sshPassword = secrets.open(o.optString("sshPassword", "")),
                        sshPrivateKey = secrets.open(o.optString("sshPrivateKey", "")),
                        sshPassphrase = secrets.open(o.optString("sshPassphrase", "")),
                        sshHostKey = o.optString("sshHostKey", ""),
                    ),
                )
            }
        }.filter { it.id.isNotBlank() && it.host.isNotBlank() }
    }

    fun upsert(host: SavedHost) {
        val next = list().filter { it.id != host.id } + host
        write(next)
    }

    fun delete(id: String) {
        write(list().filter { it.id != id })
        homes.remove(id)
        prefs.edit()
            .remove(lastKey(id))
            .remove(panesKey(id))
            .remove(sessionsKey(id))
            .remove(resizePanesKey(id))
            .apply()
        setMonitoringEnabled(id, true)
    }

    private val homes = mutableMapOf<String, CachedHome>()

    internal fun cachedHome(hostId: String): CachedHome = homes.getOrPut(hostId) {
        CachedHome.decode(prefs.getString(sessionsKey(hostId), null).orEmpty())
    }

    internal suspend fun setCachedHome(hostId: String, home: CachedHome) {
        val raw = withContext(Dispatchers.Default) { home.encode() }
        homes[hostId] = home
        prefs.edit().putString(sessionsKey(hostId), raw).apply()
    }

    fun lastSession(hostId: String): String? = prefs.getString(lastKey(hostId), null)

    fun setLastSession(hostId: String, sessionId: String?) {
        prefs.edit().apply {
            if (sessionId.isNullOrBlank()) remove(lastKey(hostId)) else putString(lastKey(hostId), sessionId)
        }.apply()
    }

    /** Host the app should reconnect to when it starts again after being killed. */
    fun lastHost(): String? = prefs.getString(KEY_LAST_HOST, null)

    // Older installs only stored the host and always tried to reopen its terminal.
    fun terminalWasOpen(): Boolean = prefs.getBoolean(KEY_TERMINAL_OPEN, true)

    fun setLastHost(id: String?, terminalOpen: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_TERMINAL_OPEN, terminalOpen)
            if (id.isNullOrBlank()) remove(KEY_LAST_HOST) else putString(KEY_LAST_HOST, id)
        }.apply()
    }

    fun find(id: String): SavedHost? = list().firstOrNull { it.id == id }

    /** All saved hosts are monitored by default. A manual disconnect survives restarts. */
    fun monitoringEnabled(id: String): Boolean = id !in prefs.getStringSet("monitoring_disabled", emptySet()).orEmpty()

    fun setMonitoringEnabled(id: String, enabled: Boolean) {
        val disabled = prefs.getStringSet("monitoring_disabled", emptySet()).orEmpty().toMutableSet()
        if (enabled) disabled.remove(id) else disabled.add(id)
        prefs.edit().putStringSet("monitoring_disabled", disabled).apply()
    }

    /** The pane the phone last showed in [sessionId], so reopening the session goes back to it. */
    fun lastPane(hostId: String, sessionId: String): String? =
        panes(hostId).optString(sessionId).takeIf { it.isNotEmpty() }

    /**
     * Remembers the pane shown in [sessionId]. Entries for sessions missing from [alive] are
     * dropped, so destroyed sessions do not pile up.
     */
    fun setLastPane(hostId: String, sessionId: String, blockId: String, alive: Collection<String>) {
        val current = panes(hostId)
        val next = JSONObject()
        current.keys().forEach { key -> if (key in alive) next.put(key, current.getString(key)) }
        next.put(sessionId, blockId)
        val prunedResize = pruneResizePanes(
            prefs.getString(resizePanesKey(hostId), null),
            aliveSessions = alive,
            keepSessionId = sessionId,
        )
        prefs.edit().apply {
            putString(panesKey(hostId), next.toString())
            if (prunedResize == null) remove(resizePanesKey(hostId)) else putString(resizePanesKey(hostId), prunedResize)
        }.apply()
    }

    private fun panes(hostId: String): JSONObject =
        JSONObject(prefs.getString(panesKey(hostId), null) ?: "{}")

    fun tailscale(): TailscaleSettings {
        val savedMode = prefs.getString(KEY_TAILSCALE_MODE, null)
        val mode = TailscaleMode.entries.firstOrNull { it.name == savedMode } ?: TailscaleMode.BuiltIn
        return TailscaleSettings(
            mode = mode,
            enabled = prefs.getBoolean(KEY_TAILSCALE_ENABLED, false),
            hostname = prefs.getString(KEY_TAILSCALE_HOSTNAME, "").orEmpty(),
            controlUrl = prefs.getString(KEY_TAILSCALE_CONTROL_URL, "").orEmpty(),
        )
    }

    fun setTailscale(settings: TailscaleSettings) {
        prefs.edit()
            .putString(KEY_TAILSCALE_MODE, settings.mode.name)
            .putBoolean(KEY_TAILSCALE_ENABLED, settings.enabled)
            .putString(KEY_TAILSCALE_HOSTNAME, settings.hostname.trim())
            .putString(KEY_TAILSCALE_CONTROL_URL, settings.controlUrl)
            .apply()
    }

    /** Whether the app watches the open host in the background and alerts when a program needs you. */
    fun alerts(): Boolean = prefs.getBoolean(KEY_ALERTS, false)

    fun setAlerts(on: Boolean) {
        prefs.edit().putBoolean(KEY_ALERTS, on).apply()
    }

    fun keepConnected() = KeepConnected.fromMinutes(prefs.getInt(KEY_KEEP_CONNECTED, KeepConnected.Fifteen.minutes))

    fun setKeepConnected(value: KeepConnected) {
        prefs.edit().putInt(KEY_KEEP_CONNECTED, value.minutes).apply()
    }

    /** Whether background alerts also fire when a working pane finishes and enters done or idle. */
    fun alertOnFinished(): Boolean = prefs.getBoolean(KEY_ALERT_ON_FINISHED, false)

    fun setAlertOnFinished(on: Boolean) {
        prefs.edit().putBoolean(KEY_ALERT_ON_FINISHED, on).apply()
    }

    fun designMode(): DesignMode {
        val saved = prefs.getString(KEY_DESIGN_MODE, null)
        return DesignMode.entries.firstOrNull { it.name == saved } ?: DesignMode.System
    }

    fun setDesignMode(mode: DesignMode) {
        prefs.edit().putString(KEY_DESIGN_MODE, mode.name).apply()
    }

    fun terminalThemePreset(): TerminalThemePreset {
        val saved = prefs.getString(KEY_THEME_PRESET, null)
        return TerminalThemePreset.entries.firstOrNull { it.name == saved } ?: TerminalThemePreset.Auto
    }

    fun setTerminalThemePreset(preset: TerminalThemePreset) {
        prefs.edit().putString(KEY_THEME_PRESET, preset.name).apply()
    }

    /**
     * Whether the key bar stays on screen with a keyboard attached. Off by default: the bar is the
     * screen keyboard's, and a desk keyboard already has every key on it.
     */
    fun keyBarAlways(): Boolean = prefs.getBoolean(KEY_KEY_BAR, false)

    fun setKeyBarAlways(on: Boolean) {
        prefs.edit().putBoolean(KEY_KEY_BAR, on).apply()
    }

    fun voiceTyping(): Boolean = prefs.getBoolean(KEY_VOICE_TYPING, false)

    fun setVoiceTyping(on: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_TYPING, on).apply()
    }

    fun keyboardInputMode(): KeyboardInputMode = resolveKeyboardInputMode(
        prefs.getString(KEY_KEYBOARD_INPUT_MODE, null),
        prefs.getBoolean(KEY_AUTOCORRECT, true),
    )

    fun setKeyboardInputMode(mode: KeyboardInputMode) {
        prefs.edit()
            .putString(KEY_KEYBOARD_INPUT_MODE, mode.pref)
            .putBoolean(KEY_AUTOCORRECT, mode == KeyboardInputMode.Autocorrect)
            .apply()
    }

    fun keyBarShift(): Boolean = prefs.getBoolean(KEY_KEY_BAR_SHIFT, false)

    fun setKeyBarShift(on: Boolean) {
        prefs.edit().putBoolean(KEY_KEY_BAR_SHIFT, on).apply()
    }

    fun keyBarAlt(): Boolean = prefs.getBoolean(KEY_KEY_BAR_ALT, false)

    fun setKeyBarAlt(on: Boolean) {
        prefs.edit().putBoolean(KEY_KEY_BAR_ALT, on).apply()
    }

    /** How the C-c key behaves; a tap sends it unless the person chose otherwise. */
    fun keyBarCtrlC(): CtrlCKey = CtrlCKey.fromPref(prefs.getString(KEY_KEY_BAR_CTRL_C, null))

    fun setKeyBarCtrlC(choice: CtrlCKey) {
        prefs.edit().putString(KEY_KEY_BAR_CTRL_C, choice.pref).apply()
    }

    fun keyboardDoubleTap(): Boolean = prefs.getBoolean(KEY_KEYBOARD_DOUBLE_TAP, false)

    fun setKeyboardDoubleTap(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEYBOARD_DOUBLE_TAP, enabled).apply()
    }

    fun sidebarHidden(): Boolean = prefs.getBoolean(KEY_SIDEBAR_HIDDEN, false)

    fun setSidebarHidden(hidden: Boolean) {
        prefs.edit().putBoolean(KEY_SIDEBAR_HIDDEN, hidden).apply()
    }

    fun resizeTerminalOnKeyboard(hostId: String, sessionId: String, paneId: String): Boolean =
        paneId in decodeResizePanes(prefs.getString(resizePanesKey(hostId), null))[sessionId].orEmpty()

    fun setResizeTerminalOnKeyboard(hostId: String, sessionId: String, paneId: String, enabled: Boolean) {
        val updated = updateResizePanes(prefs.getString(resizePanesKey(hostId), null), sessionId, paneId, enabled)
        prefs.edit().apply {
            if (updated == null) remove(resizePanesKey(hostId)) else putString(resizePanesKey(hostId), updated)
        }.apply()
    }

    fun fontScale(): Float = prefs.getFloat(KEY_FONT, 1f)

    fun terminalFont(): String = prefs.getString("terminal_font", null)
        ?: if (prefs.getBoolean("downloaded_font", false)) "jetbrains-mono" else SYSTEM_FONT

    fun setTerminalFont(id: String) {
        prefs.edit().putString("terminal_font", id).apply()
    }

    fun setFontScale(scale: Float) {
        prefs.edit().putFloat(KEY_FONT, scale.coerceIn(0.7f, 1.8f)).apply()
    }

    fun clipboardReadPolicy(): ClipboardReadPolicy {
        val saved = prefs.getString(KEY_CLIPBOARD_READ, null)
        return ClipboardReadPolicy.entries.firstOrNull { it.name == saved } ?: ClipboardReadPolicy.Ask
    }

    fun setClipboardReadPolicy(policy: ClipboardReadPolicy) {
        prefs.edit().putString(KEY_CLIPBOARD_READ, policy.name).apply()
    }

    private fun write(hosts: List<SavedHost>) {
        val arr = JSONArray()
        hosts.forEach { h ->
            arr.put(
                JSONObject()
                    .put("id", h.id)
                    .put("label", h.label)
                    .put("host", h.host)
                    .put("port", h.port)
                    .put("plaintext", h.plaintext)
                    .put("viaTailscale", h.viaTailscale)
                    .put("sshUser", h.sshUser)
                    .put("sshPassword", secrets.seal(h.sshPassword))
                    .put("sshPrivateKey", secrets.seal(h.sshPrivateKey))
                    .put("sshPassphrase", secrets.seal(h.sshPassphrase))
                    .put("sshHostKey", h.sshHostKey),
            )
        }
        prefs.edit().putString(KEY_HOSTS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_HOSTS = "hosts"
        private const val KEY_LAST_HOST = "last_host"
        private const val KEY_TERMINAL_OPEN = "terminal_open"
        private const val KEY_FONT = "font_scale"
        private const val KEY_KEEP_CONNECTED = "keep_connected_minutes"
        private const val KEY_ALERTS = "background_alerts"
        private const val KEY_ALERT_ON_FINISHED = "background_alerts_on_finished"
        private const val KEY_DESIGN_MODE = "design_mode"
        private const val KEY_THEME_PRESET = "terminal_theme_preset"
        private const val KEY_KEY_BAR = "key_bar_always"
        private const val KEY_VOICE_TYPING = "voice_typing"
        private const val KEY_AUTOCORRECT = "autocorrect"
        private const val KEY_KEYBOARD_INPUT_MODE = "keyboard_input_mode"
        private const val KEY_KEY_BAR_SHIFT = "keybar_shift"
        private const val KEY_KEY_BAR_ALT = "keybar_alt"
        private const val KEY_KEY_BAR_CTRL_C = "keybar_ctrl_c"
        private const val KEY_KEYBOARD_DOUBLE_TAP = "keyboard_double_tap"
        private const val KEY_SIDEBAR_HIDDEN = "sidebar_hidden"
        private const val KEY_TAILSCALE_MODE = "tailscale_mode"
        private const val KEY_TAILSCALE_ENABLED = "tailscale_enabled"
        private const val KEY_TAILSCALE_HOSTNAME = "tailscale_hostname"
        private const val KEY_TAILSCALE_CONTROL_URL = "tailscale_control_url"
        private const val KEY_CLIPBOARD_READ = "clipboard_read_policy"
        fun newId(): String = UUID.randomUUID().toString()
        private fun lastKey(id: String) = "last:$id"
        private fun panesKey(id: String) = "panes:$id"
        private fun sessionsKey(id: String) = "sessions:$id"
        private fun resizePanesKey(id: String) = "resize_panes:$id"
    }
}

/**
 * Uses the saved three-way preference when present; otherwise migrates the earlier boolean
 * autocorrect preference on existing installs.
 */
internal fun resolveKeyboardInputMode(saved: String?, legacyAutocorrect: Boolean): KeyboardInputMode =
    if (saved != null) {
        KeyboardInputMode.fromPref(saved)
    } else if (legacyAutocorrect) {
        KeyboardInputMode.Autocorrect
    } else {
        KeyboardInputMode.NoSuggestions
    }

internal fun decodeResizePanes(raw: String?): Map<String, Set<String>> {
    if (raw.isNullOrBlank()) return emptyMap()
    val root = JSONObject(raw)
    return buildMap {
        root.keys().forEach { sessionId ->
            val arr = root.optJSONArray(sessionId) ?: return@forEach
            val panes = buildSet {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            if (panes.isNotEmpty()) put(sessionId, panes)
        }
    }
}

private fun encodeResizePanes(panesBySession: Map<String, Set<String>>): String? {
    if (panesBySession.isEmpty()) return null
    val root = JSONObject()
    panesBySession.forEach { (sessionId, panes) ->
        if (panes.isNotEmpty()) root.put(sessionId, JSONArray(panes.toList()))
    }
    return if (root.length() == 0) null else root.toString()
}

internal fun updateResizePanes(raw: String?, sessionId: String, paneId: String, enabled: Boolean): String? {
    val current = decodeResizePanes(raw).mapValues { it.value.toMutableSet() }.toMutableMap()
    if (enabled) {
        current.getOrPut(sessionId) { mutableSetOf() }.add(paneId)
    } else {
        val panes = current[sessionId]
        if (panes != null) {
            panes.remove(paneId)
            if (panes.isEmpty()) current.remove(sessionId)
        }
    }
    return encodeResizePanes(current)
}

internal fun pruneResizePanes(
    raw: String?,
    aliveSessions: Collection<String>,
    keepSessionId: String? = null,
): String? {
    val current = decodeResizePanes(raw)
    if (current.isEmpty()) return null
    val alive = aliveSessions.toSet()
    val kept = current.filterKeys { it in alive || it == keepSessionId }
    return encodeResizePanes(kept)
}
