package me.leaver.rexpocket.core

/** What a scanned QR code means to the app: the address Rex shows under Pair from Another Device. */
object PairingCode {
    private const val MAX_LENGTH = 253
    private val SCHEMES = listOf("https://", "http://")

    /**
     * The server address in [payload], or null for any other code. Rex's code holds only the
     * address, never a credential; a code with a path, query or account is something else and is
     * not taken for a host.
     */
    fun address(payload: String): String? {
        val text = payload.trim()
        if (text.isEmpty() || text.length > MAX_LENGTH || text.any { it.isWhitespace() }) return null
        val scheme = SCHEMES.firstOrNull { text.startsWith(it, ignoreCase = true) } ?: return null
        val authority = text.substring(scheme.length).removeSuffix("/")
        if (authority.any { it == '/' || it == '?' || it == '#' || it == '@' }) return null
        val normalized = text.removeSuffix("/")
        val parsed = HostAddressParser.parse(normalized) ?: return null
        return normalized.takeIf { isValidHost(parsed.host) }
    }

    private fun isValidHost(host: String): Boolean {
        if (host.startsWith('[') && host.endsWith(']')) {
            val inner = host.substring(1, host.length - 1)
            return inner.contains(':') && inner.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        if (host.isEmpty() || host.startsWith('.') || host.endsWith('.')) return false
        return host.split('.').all { label ->
            label.length in 1..63 &&
                label.first().isAsciiAlnum() &&
                label.last().isAsciiAlnum() &&
                label.all { it.isAsciiAlnum() || it == '-' }
        }
    }

    private fun Char.isAsciiAlnum(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
}
