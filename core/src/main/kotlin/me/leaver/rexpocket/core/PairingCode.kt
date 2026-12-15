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
        val parsed = HostAddressParser.parse(text) ?: return null
        return text.takeIf { !parsed.viaSsh }
    }
}
