package me.leaver.rexpocket.core

import org.json.JSONArray
import org.json.JSONObject

data class Endpoint(
    val host: String,
    val port: Int = 7297,
    val plaintext: Boolean = true,
    /** The SSH account when this host is reached over SSH, null when Rex listens on a port. */
    val sshUser: String? = null,
) {
    val viaSsh: Boolean get() = !sshUser.isNullOrBlank()

    fun httpBase(): String {
        if (viaSsh) return "http://$SSH_HOST:$SSH_PORT"
        val scheme = if (plaintext) "http" else "https"
        return "$scheme://${normalizedHost()}:$port"
    }

    fun ws(path: String): String {
        if (viaSsh) return "ws://$SSH_HOST:$SSH_PORT$path"
        val scheme = if (plaintext) "ws" else "wss"
        return "$scheme://${normalizedHost()}:$port$path"
    }

    /** What the screens and a report call this connection: the address as the person typed it. */
    fun label(): String =
        if (viaSsh) "$sshUser@$host:$port" else "$host:$port"

    private fun normalizedHost(): String {
        var h = host.trim()
        for (prefix in listOf("http://", "https://", "ws://", "wss://")) {
            if (h.startsWith(prefix)) h = h.removePrefix(prefix)
        }
        h = h.trimEnd('/')
        val slash = h.indexOf('/')
        if (slash >= 0) h = h.substring(0, slash)
        if (h.startsWith('[') && h.contains(']')) return h.substring(0, h.indexOf(']') + 1)
        val colon = h.lastIndexOf(':')
        if (colon > 0 && h.substring(colon + 1).all { it.isDigit() }) return h.substring(0, colon)
        return h
    }

    private companion object {
        /** No listener lives here: the SSH socket factory turns every connection into a channel. */
        const val SSH_HOST = "127.0.0.1"
        const val SSH_PORT = 7297
    }
}

data class Welcome(
    val clientId: String,
    val reconnectToken: String?,
    val resumed: Boolean,
    val apiRevision: Int,
    val maxMessageBytes: Int,
)

data class ListedSession(val id: String, val label: String)

data class BlockInfo(
    val id: String,
    val label: String,
    val creator: String?,
    val flavor: String?,
    val owner: String?,
)

/** Where a pane sits in its tab: the rectangle Rex laid it out in, in 0..1 of the window. */
data class PanePlacement(
    val blockId: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

data class WindowInfo(
    val id: String,
    val label: String,
    val focusedBlockId: String?,
    val zoomedBlockId: String?,
    val blocks: List<BlockInfo>,
    /** The tab's split layout, in [blocks] order; empty when Rex sent no layout tree. */
    val placements: List<PanePlacement> = emptyList(),
) {
    /** The pane this tab shows on the phone: its focused block, or its first one. */
    fun focusedBlock(): BlockInfo? = blocks.firstOrNull { it.id == focusedBlockId } ?: blocks.firstOrNull()

    fun focusedIndex(): Int = focusedBlock()?.let { blocks.indexOf(it) } ?: -1
}

data class SessionView(
    val revision: Long,
    val sessionId: String,
    val label: String,
    val activeWindowId: String?,
    val windows: List<WindowInfo>,
) {
    fun activeWindow(): WindowInfo? =
        windows.firstOrNull { it.id == activeWindowId } ?: windows.firstOrNull()

    fun focusedBlock(): BlockInfo? = activeWindow()?.focusedBlock()

    /**
     * The pane to show when this session is opened: the one the phone showed last time, if it
     * still exists, otherwise the one Rex has focused, which is where the desktop is. Asked for a
     * tab, [windowId], it is a pane of that tab: the remembered one if it is there, else the tab's
     * own focus. Choosing the pane up front lets one focus call switch the tab and the pane.
     */
    fun paneToShow(remembered: String?, windowId: String? = null): BlockInfo? {
        val tab = windowId?.let { id -> windows.firstOrNull { it.id == id } }
        if (tab != null) return remembered?.let { id -> tab.blocks.firstOrNull { it.id == id } } ?: tab.focusedBlock()
        return remembered?.let { id -> allBlocks().firstOrNull { it.id == id } } ?: focusedBlock()
    }

    fun allBlocks(): List<BlockInfo> = windows.flatMap { it.blocks }

    /**
     * The same view with one block's owner replaced. Rex's events decide an owner change at once,
     * while a view fetched in their wake can still name the old owner; the revision stays the
     * server's to raise, because this is not a new snapshot of the session.
     */
    fun withOwner(blockId: String, owner: String?): SessionView = copy(
        windows = windows.map { window ->
            if (window.blocks.none { it.id == blockId }) {
                window
            } else {
                window.copy(blocks = window.blocks.map { block ->
                    if (block.id == blockId) block.copy(owner = owner) else block
                })
            }
        },
    )

    /**
     * This view as the phone shows it, on its own [place] - the pane it chose - rather than on the
     * tab and pane Rex has active, which is the desktop's: Rex keeps one active tab per session for
     * every client. Kept while the pane exists; once it closes, Rex's choice is used again.
     */
    fun placedAt(place: String?): SessionView {
        if (place == null) return this
        val window = windows.firstOrNull { w -> w.blocks.any { it.id == place } } ?: return this
        return copy(
            activeWindowId = window.id,
            windows = windows.map { if (it.id == window.id) it.copy(focusedBlockId = place) else it },
        )
    }
}

data class ProgramRecord(
    val id: String,
    val state: String,
    val kind: String?,
    val app: String?,
    val title: String?,
    val msg: String?,
    val progress: Int?,
)

fun summarizeStatus(records: List<ProgramRecord>): ProgramRecord? {
    if (records.isEmpty()) return null
    val rank = mapOf("blocked" to 0, "error" to 1, "working" to 2, "done" to 3, "idle" to 4)
    return records.minBy { rank[it.state] ?: 9 }
}

fun parseView(obj: JSONObject): SessionView {
    val windowsJson = obj.optJSONArray("windows") ?: JSONArray()
    val windows = buildList {
        for (i in 0 until windowsJson.length()) {
            val w = windowsJson.optJSONObject(i) ?: continue
            val blocks = ArrayList<BlockInfo>()
            val placements = ArrayList<PanePlacement>()
            val layers = w.optJSONArray("layers") ?: JSONArray()
            for (li in 0 until layers.length()) {
                val layer = layers.optJSONObject(li) ?: continue
                val bounds = layer.optJSONArray("bounds").asRect() ?: RECT_ALL
                layer.optJSONObject("layout")?.let { collectPlacements(it, bounds, placements) }
                val arr = layer.optJSONArray("blocks") ?: JSONArray()
                for (bi in 0 until arr.length()) {
                    val b = arr.optJSONObject(bi) ?: continue
                    val id = b.optNullableString("block_id") ?: continue
                    blocks.add(
                        BlockInfo(
                            id = id,
                            label = b.optNullableString("label") ?: shortId(id),
                            creator = b.optNullableString("creator_name"),
                            flavor = b.optNullableString("flavor"),
                            owner = b.optNullableString("owner"),
                        ),
                    )
                }
            }
            val id = w.optNullableString("window_id") ?: continue
            add(
                WindowInfo(
                    id = id,
                    label = w.optNullableString("label") ?: shortId(id),
                    focusedBlockId = w.optNullableString("focused_block_id"),
                    zoomedBlockId = w.optNullableString("zoomed_block_id"),
                    blocks = blocks,
                    placements = placements,
                ),
            )
        }
    }
    val sessionId = obj.optNullableString("session_id") ?: ""
    return SessionView(
        revision = obj.optLong("revision"),
        sessionId = sessionId,
        label = obj.optNullableString("label") ?: shortId(sessionId),
        activeWindowId = obj.optNullableString("active_window_id"),
        windows = windows,
    )
}

fun parseSessions(array: JSONArray?): List<ListedSession> {
    if (array == null) return emptyList()
    val seen = LinkedHashMap<String, ListedSession>()
    for (i in 0 until array.length()) {
        val o = array.optJSONObject(i) ?: continue
        val id = o.optNullableString("session_id") ?: continue
        // Rex can list a session twice while one is being moved; the list is drawn with the id as
        // its key, so a repeat is a crash rather than a repeated row.
        seen[id] = ListedSession(id, o.optNullableString("label") ?: shortId(id))
    }
    return seen.values.toList()
}

fun parseProgramRecords(obj: JSONObject): List<ProgramRecord> {
    val arr = obj.optJSONArray("records") ?: return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            add(parseProgramRecord(o, o.optNullableString("id") ?: ""))
        }
    }
}

private fun parseProgramRecord(o: JSONObject, id: String) = ProgramRecord(
    id = id,
    state = o.optNullableString("state") ?: "idle",
    kind = o.optNullableString("kind"),
    app = o.optNullableString("effective_app") ?: o.optNullableString("app"),
    title = o.optNullableString("title"),
    msg = o.optNullableString("msg"),
    progress = if (o.has("progress") && !o.isNull("progress")) o.optInt("progress") else null,
)

/**
 * A pane's status records, keyed by record id, after Rex's `program_status_changed` [event]: each
 * report replaces its record, and an event without one clears it.
 */
fun applyStatusEvent(records: Map<String, ProgramRecord>, event: JSONObject): Map<String, ProgramRecord> {
    val id = event.optNullableString("id") ?: ""
    val record = event.optJSONObject("record") ?: return records - id
    return records + (id to parseProgramRecord(record, id))
}

/**
 * The program in a terminal's foreground, from Rex's `process` answer or `process_changed` event.
 * The name it was started by comes first: an agent written for node runs as `node` but is started
 * as `pi`, and that is the name a person knows it by. A login shell's leading dash is dropped.
 */
fun foregroundProgram(process: JSONObject): String? {
    val fg = process.optJSONObject("foreground") ?: return null
    val started = fg.optNullableString("argv0")?.removePrefix("-")?.substringAfterLast('/')
    return started?.takeIf { it.isNotBlank() } ?: fg.optNullableString("name")?.takeIf { it.isNotBlank() }
}

/**
 * The title a program set, from Rex's `title` answer or `title_changed` event, or null when it is
 * not one to show. A shell writes the command it is about to run, or `user@host:dir`, into the
 * title; that is noise, and Rex says who set it, so only a title from a program other than a shell
 * is kept - `π - rexpocket` from pi, not `( exec -a claude … )` from zsh.
 */
fun programTitle(answer: JSONObject): String? {
    val title = answer.optNullableString("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val owner = answer.optJSONObject("owner")?.optNullableString("name")
    return if (programMark(owner) == ProgramMark.Shell) null else title
}

/** What a pane runs: the app a program said it is, else the foreground process. */
fun paneProgram(status: ProgramRecord?, foreground: String?): String? =
    status?.app?.takeIf { it.isNotBlank() } ?: foreground

/**
 * The marks the app draws for a pane. A program the app knows gets its own; a shell, or nothing at
 * all, gets the terminal prompt; anything else gets its initial on the tile.
 */
enum class ProgramMark {
    Shell, Pi, Claude, Codex, Gemini, Cursor, OpenCode, Copilot,
    Antigravity, Devin, Droid, OhMyPi, Crush, Grok,
    Amp, Cline, Qoder, Qwen, Kimi, Muse, CodeBuddy, Trae, MiniMax, Fx,
    Vim, Emacs, Docker, Node, Python, Git, Ssh, Top, Other,
}

private val SHELLS = setOf("sh", "bash", "zsh", "fish", "nu", "nushell", "dash", "ksh", "tcsh", "csh", "login", "shell")
private val WHITESPACE = Regex("\\s+")

/** The mark for a program name, matching full display names and leading executable words alike. */
fun programMark(program: String?, reportedApp: String? = null): ProgramMark {
    val trimmed = program?.trim()?.removePrefix("-")?.takeIf { it.isNotEmpty() }
        ?: return ProgramMark.Shell
    // A program name without a path separator is the whole command line: "Claude Code" is a
    // display name, and "claude --resume" names its program in the first word only.
    if ('/' !in trimmed && '\\' !in trimmed) {
        val full = trimmed.lowercase().removeSuffix(".exe").replace(WHITESPACE, "-")
        val head = trimmed.split(WHITESPACE, limit = 2).first().lowercase().removeSuffix(".exe")
        if (full.isEmpty() && head.isEmpty()) return ProgramMark.Shell
        return markForName(full, reportedApp)
            ?: head.takeIf { it != full }?.let { markForName(it, reportedApp) }
            ?: ProgramMark.Other
    }
    // A path is the executable and everything after its last separator; a command line's first
    // word is the program, and the rest only matters when the path itself has spaces in it.
    val firstRaw = trimmed.split(WHITESPACE, limit = 2).first()
    val firstToken = firstRaw.substringAfterLast('/').substringAfterLast('\\')
        .lowercase().removeSuffix(".exe")
    val tailBase = if ('/' in firstRaw || '\\' in firstRaw) {
        trimmed.substringAfterLast('/').substringAfterLast('\\')
            .lowercase().removeSuffix(".exe").replace(WHITESPACE, "-")
    } else {
        ""
    }
    if (firstToken.isEmpty() && tailBase.isEmpty()) return ProgramMark.Shell
    return firstToken.takeIf { it.isNotEmpty() }?.let { markForName(it, reportedApp) }
        ?: tailBase.takeIf { it.isNotEmpty() && it != firstToken }?.let { markForName(it, reportedApp) }
        ?: ProgramMark.Other
}

/** The one fallback letter for a program, ignoring its directory and its arguments. */
fun programInitial(program: String?): String {
    val trimmed = program?.trim()?.removePrefix("-")?.takeIf { it.isNotEmpty() } ?: return ""
    val firstRaw = trimmed.split(WHITESPACE, limit = 2).first()
    return firstRaw.substringAfterLast('/').substringAfterLast('\\').take(1).uppercase()
}

private fun markForName(name: String, reportedApp: String?): ProgramMark? = when (name) {
    in SHELLS -> ProgramMark.Shell
    "pi" -> ProgramMark.Pi
    "claude", "claude-code" -> ProgramMark.Claude
    "codex" -> ProgramMark.Codex
    "gemini" -> ProgramMark.Gemini
    "cursor", "cursor-agent" -> ProgramMark.Cursor
    "opencode" -> ProgramMark.OpenCode
    "copilot", "gh-copilot", "github-copilot" -> ProgramMark.Copilot
    "agy", "antigravity", "antigravity-cli" -> ProgramMark.Antigravity
    "devin", "devin-cli" -> ProgramMark.Devin
    "droid", "factory-droid" -> ProgramMark.Droid
    "omp", "oh-my-pi" -> ProgramMark.OhMyPi
    "crush" -> ProgramMark.Crush
    "grok", "grok-build" -> ProgramMark.Grok
    "amp" -> ProgramMark.Amp
    "cline" -> ProgramMark.Cline
    "qoder", "qodercli", "qoder-cli", "qodercn", "qoderclicn" -> ProgramMark.Qoder
    "qwen", "qwen-code" -> ProgramMark.Qwen
    "kimi", "kimi-code" -> ProgramMark.Kimi
    "muse", "muse-code" -> ProgramMark.Muse
    "codebuddy" -> ProgramMark.CodeBuddy
    "traecli", "trae-cli", "trae-agent", "trae" -> ProgramMark.Trae
    "mcode", "minimax-code" -> ProgramMark.MiniMax
    // The JSON viewer has the same executable name. The agent reports its own identity.
    "fx" -> if (reportedApp?.trim().equals("fx", ignoreCase = true)) ProgramMark.Fx else null
    "vim", "nvim", "vi", "hx", "helix" -> ProgramMark.Vim
    "emacs" -> ProgramMark.Emacs
    "docker", "podman" -> ProgramMark.Docker
    "node", "bun", "deno", "npm", "pnpm", "yarn" -> ProgramMark.Node
    "python", "python3", "ipython", "uv" -> ProgramMark.Python
    "git", "lazygit", "tig", "jj" -> ProgramMark.Git
    "ssh", "mosh", "et" -> ProgramMark.Ssh
    "top", "htop", "btop" -> ProgramMark.Top
    else -> null
}

fun shortId(id: String): String {
    val tail = id.substringAfterLast(':').substringAfterLast('-')
    return if (tail.length >= 4) tail.takeLast(6) else id.takeLast(6)
}

fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key)
}

/** `[x, y, width, height]` as Rex writes it, all four in 0..1 of the window. */
private typealias Rect = FloatArray

private val RECT_ALL = floatArrayOf(0f, 0f, 1f, 1f)

private fun JSONArray?.asRect(): Rect? {
    if (this == null || length() < 4) return null
    return floatArrayOf(optDouble(0).toFloat(), optDouble(1).toFloat(), optDouble(2).toFloat(), optDouble(3).toFloat())
}

/**
 * Walks a layer's layout tree: every leaf carries a `block_id` and the rectangle it was given, and
 * every split carries its direction and ratio. Rects are absolute in window space, so a leaf only
 * has to be moved by the layer's own bounds.
 */
private fun collectPlacements(node: JSONObject, bounds: Rect, into: MutableList<PanePlacement>) {
    val blockId = node.optNullableString("block_id")
    if (blockId != null) {
        val rect = node.optJSONArray("rect").asRect() ?: return
        into.add(
            PanePlacement(
                blockId = blockId,
                x = bounds[0] + rect[0] * bounds[2],
                y = bounds[1] + rect[1] * bounds[3],
                width = rect[2] * bounds[2],
                height = rect[3] * bounds[3],
            ),
        )
        return
    }
    val split = node.optJSONObject("split") ?: return
    split.optJSONObject("before")?.let { collectPlacements(it, bounds, into) }
    split.optJSONObject("after")?.let { collectPlacements(it, bounds, into) }
}

class RexCallException(val code: String, val status: Int, message: String) : Exception(message)
