package me.leaver.rexpocket.terminal

import java.net.URI
import java.net.URLDecoder

/** A link long-pressed in the terminal: either a web URL or a local file/document path on the host. */
internal sealed interface TerminalLink {
    val text: String
    data class Web(val url: String) : TerminalLink {
        override val text: String get() = url
    }
    data class File(val path: String) : TerminalLink {
        override val text: String get() = path
    }
}

/** Finding the web link or document path under a cell: OSC 8 hyperlinks come from the terminal, others from the text. */
internal object TerminalLinks {
    private val webCandidate = Regex("""(?i)(?<![\p{L}\p{N}_@/])(?:https?://|www\.)[^\s\p{Cc}<>"`“”]+""")
    private val fileUriCandidate = Regex("""(?i)(?<![\p{L}\p{N}_@/])file://[^\s\p{Cc}<>"`“”]+""")
    private val docPathCandidate = Regex(
        """(?i)(?<![\p{L}\p{N}_@/~])(?:~?/)?(?:[\p{L}\p{N}._+-]+/)*[\p{L}\p{N}._+-]+\.(?:md|markdown|mdx|pdf|epub|rst|html?|csv|tsv|docx|pptx|xlsx|ods|excalidraw)(?::\d+(?::\d+)?)?(?:#L\d+(?:-L?\d+)?)?(?![\p{L}\p{N}_/])""",
    )
    private val trailingLineRef = Regex("""(?::\d+(?::\d+)?|#L\d+(?:-L?\d+)?)$""", RegexOption.IGNORE_CASE)

    /** The address if it is a plain web page, else null: nothing else is offered to open in the phone browser. */
    fun webUrl(value: String): String? {
        val normalized = if (value.startsWith("www.", ignoreCase = true)) "https://$value" else value
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        val web = uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)
        return normalized.takeIf { web && !uri.host.isNullOrBlank() }
    }

    /** Extracts a local path from a `file://` URI, decoding percent-escapes and stripping `#...` / `?query`. */
    fun fileUriPath(value: String): String? {
        if (!value.startsWith("file://", ignoreCase = true)) return null
        val uri = runCatching { URI(value) }.getOrNull()
        val rawPath = uri?.rawPath?.takeIf { it.isNotEmpty() }
            ?: value.substring(7).substringBefore('#').substringBefore('?')
                .let { rest ->
                    val slash = rest.indexOf('/')
                    if (slash >= 0) rest.substring(slash) else return null
                }
        val decoded = runCatching { URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: rawPath
        return decoded.takeIf { it.isNotBlank() }
    }

    /** Accepts an OSC 8 hyperlink when it is a web URL or a `file://` URI. */
    fun hyperlinkTarget(value: String): TerminalLink? =
        webUrl(value)?.let(TerminalLink::Web) ?: fileUriPath(value)?.let(TerminalLink::File)

    /** Resolves a printed file path against the pane's working directory [cwd] when it is relative. */
    fun resolvePath(path: String, cwd: String?): String {
        val clean = trailingLineRef.replace(path.trim(), "")
        if (clean.startsWith("/") || clean.startsWith("~") || cwd.isNullOrEmpty()) return clean
        return "${cwd.trimEnd('/')}/${clean.removePrefix("./")}"
    }

    /**
     * The web address, `file://` URI, or printed document path (such as Markdown or PDF) over the
     * cell at [column],[row]. An address the terminal wrapped onto the next row is one address; a
     * stray full stop, comma or closing bracket after it is not part of it.
     */
    fun targetAt(frame: TerminalFrame, column: Int, row: Int): TerminalLink? {
        val line = logicalLine(frame, column, row) ?: return null
        return firstMatch(line, webCandidate) { webUrl(it)?.let(TerminalLink::Web) }
            ?: firstMatch(line, fileUriCandidate) { fileUriPath(it)?.let(TerminalLink::File) }
            ?: firstMatch(line, docPathCandidate) { TerminalLink.File(trailingLineRef.replace(it, "")) }
    }

    private fun firstMatch(line: LogicalLine, pattern: Regex, normalize: (String) -> TerminalLink?): TerminalLink? {
        for (match in pattern.findAll(line.text)) {
            val value = trimTail(match.value)
            if (line.pressed in match.range.first until match.range.first + value.length) {
                return normalize(value)
            }
        }
        return null
    }

    private class LogicalLine(val text: String, val pressed: Int)

    private fun logicalLine(frame: TerminalFrame, column: Int, row: Int): LogicalLine? {
        if (column !in 0 until frame.columns || row !in 0 until frame.rows) return null
        var top = row
        while (top > 0 && frame.wrapped(top - 1)) top--
        var bottom = row
        while (bottom < frame.rows - 1 && frame.wrapped(bottom)) bottom++

        val text = StringBuilder()
        val rowOf = ArrayList<Int>()
        val from = ArrayList<Int>()
        val to = ArrayList<Int>()
        for (r in top..bottom) {
            for (c in 0 until frame.columns) {
                val i = frame.index(c, r)
                val width = frame.width(i)
                if (width == 0) continue
                val glyph = if (frame.isBlank(i)) " " else frame.cellText(i)
                text.append(glyph)
                repeat(glyph.length) {
                    rowOf.add(r)
                    from.add(c)
                    to.add(c + width)
                }
            }
        }
        val pressed = text.indices.firstOrNull { rowOf[it] == row && column >= from[it] && column < to[it] } ?: return null
        return LogicalLine(text.toString(), pressed)
    }

    private fun trimTail(match: String): String {
        var value = match
        while (value.isNotEmpty()) {
            val last = value.last()
            val opener = when (last) {
                ')' -> '('
                ']' -> '['
                '}' -> '{'
                else -> null
            }
            val unbalanced = opener != null && value.count { it == last } > value.count { it == opener }
            if (last in ".,;!:'’" || unbalanced) value = value.dropLast(1) else break
        }
        return value
    }
}
