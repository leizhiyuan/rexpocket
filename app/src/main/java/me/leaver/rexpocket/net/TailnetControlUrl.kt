package me.leaver.rexpocket.net

import java.io.File
import java.net.URI
import java.security.MessageDigest

/** Empty selects Tailscale's default. Custom servers are HTTPS origins. */
internal fun normalizeControlUrl(input: String): String? {
    val text = input.trim()
    if (text.isEmpty()) return ""
    val uri = runCatching { URI(text) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/") ||
        uri.rawAuthority.endsWith(':') || (uri.port != -1 && uri.port !in 1..65535)
    ) return null

    val port = if (uri.port == 443) -1 else uri.port
    return URI("https", null, host.lowercase(), port, null, null, null).toASCIIString()
}

/** Keep the old login path and put each custom server's keys under the same backup exclusion. */
internal fun tailnetStateDirectory(filesDir: File, controlUrl: String): File {
    val root = File(filesDir, "tailscale")
    if (controlUrl.isEmpty()) return root
    val hash = MessageDigest.getInstance("SHA-256").digest(controlUrl.toByteArray(Charsets.UTF_8))
    val directory = hash.joinToString("") { "%02x".format(it) }
    return File(root, "control/$directory")
}

/** Only an HTTPS link may be opened as a login page. */
internal fun isHttpsLink(link: String): Boolean {
    val uri = runCatching { URI(link) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) && uri.host != null
}

/**
 * The app keeps the login of the control server it uses. Deletes the state of every other one
 * and returns the directories it could not delete.
 */
internal fun pruneTailnetStates(filesDir: File, keep: File): List<File> =
    File(filesDir, "tailscale/control").listFiles().orEmpty()
        .filter { it != keep && !it.deleteRecursively() }
