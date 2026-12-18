package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.WeakHashMap

/** Performs Rex's client.url.open action, replying on the connection that received it. */
class ClientOpen(
    private val endpoint: () -> Endpoint,
    private val httpFactory: () -> OkHttpClient,
    private val directory: File,
    private val openUrl: suspend (String) -> Unit,
    private val openFile: suspend (File) -> Unit,
    private val downloadTimeoutMs: Long = DOWNLOAD_MS,
    private val beforeOpen: suspend () -> Unit = {},
) {
    // RexClient replays its last 64 events to a new collector. A replay must not launch twice.
    // Call IDs belong to a receiving connection, not to the host or a later reconnect.
    private val handled = WeakHashMap<RexClient, LinkedHashSet<String>>()

    suspend fun register(client: RexClient) {
        client.call(
            "client.keymap",
            JSONObject().put(
                "actions",
                JSONArray().put(
                    JSONObject().put("name", ACTION).put("title", "Open URL").put("kind", "client")
                        .put(
                            "args",
                            JSONObject().put("type", "object")
                                .put("properties", JSONObject().put("url", JSONObject().put("type", "string")))
                                .put("required", JSONArray().put("url")),
                        ),
                ),
            ),
        )
    }

    /** Takes a whole RexClient.events entry; unrelated events belong to the session. */
    suspend fun handle(client: RexClient, event: JSONObject): Boolean {
        if (event.opt("type") != "client_perform_requested") return false
        val payload = event.optJSONObject("payload")
            ?: throw IllegalArgumentException("The client action has no payload")
        val callId = payload.string("call_id")
            ?: throw IllegalArgumentException("The client action has no call_id")
        synchronized(handled) {
            val seen = handled.getOrPut(client) { LinkedHashSet() }
            if (!seen.add(callId)) return true
            if (seen.size > REPLAY_COUNT) seen.iterator().also { it.next(); it.remove() }
        }
        val reply = JSONObject().put("call_id", callId)
        try {
            if (payload.opt("action") != ACTION) throw Declined("not_supported", "This client action is not supported")
            val url = payload.optJSONObject("args")?.string("url")
                ?: throw Declined("refused", "Open URL needs a non-empty URL string")
            if (url.any { it.isISOControl() }) throw Declined("refused", "The URL contains control characters")
            when (url.substringBefore(':', "").lowercase()) {
                "http", "https" -> {
                    // HttpUrl follows browser escaping/host rules, unlike java.net.URI.
                    val normalized = url.toHttpUrlOrNull()
                        ?: throw Declined("refused", "The web URL has no valid host")
                    beforeOpen()
                    openUrl(normalized.toString())
                }
                "mailto" -> {
                    val uri = parse(url.replace(" ", "%20"))
                    if (!uri.isOpaque || uri.schemeSpecificPart.substringBefore('?').isBlank()) {
                        throw Declined("refused", "The mail URL has no recipient")
                    }
                    beforeOpen()
                    openUrl(url)
                }
                "file" -> {
                    val uri = parse(url)
                    val path = decodePath(uri)
                    if (uri.isOpaque || !uri.rawAuthority.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null ||
                        path.isEmpty() || !path.startsWith('/') || path.any { it.isISOControl() }
                    ) throw Declined("refused", "Only an absolute local file URL can be downloaded")
                    val sessionId = payload.string("session_id")
                        ?: throw Declined("refused", "Opening a file needs its source session")
                    val blockId = payload.string("block_id")
                        ?: throw Declined("refused", "Opening a file needs its source pane")
                    beforeOpen()
                    openDownloaded(client, sessionId, blockId, path)
                }
                "" -> throw Declined("refused", "The URL has no scheme")
                else -> throw Declined("not_supported", "This URL scheme is not supported")
            }
            reply.put("result", JSONObject.NULL)
        } catch (e: CancellationException) {
            // Cancellation is not success, and must still cancel the caller's worker. send does not
            // wait for a response on a connection that may itself already be shutting down.
            client.send("client.reply", reply.put("error", error("refused", "Opening was canceled")))
            throw e
        } catch (e: Exception) {
            val code = when (e) {
                is Declined -> e.code
                is SecurityException -> "refused"
                is RexCallException -> when (e.code) {
                    "method_not_found", "revision_too_low", "unsupported", "not_supported" -> "not_supported"
                    "internal" -> "internal"
                    else -> "refused"
                }
                else -> "internal"
            }
            reply.put("error", error(code, e.message ?: "Opening failed"))
        }
        client.call("client.reply", reply)
        return true
    }

    private fun parse(url: String): URI {
        return try {
            URI(url)
        } catch (_: URISyntaxException) {
            throw Declined("refused", "The URL is malformed")
        }
    }

    /** Decode percent escapes as strict UTF-8; '+' is a path character, not form whitespace. */
    private fun decodePath(uri: URI): String {
        val bytes = (uri.rawPath ?: return "").toByteArray(Charsets.UTF_8)
        var source = 0
        var target = 0
        while (source < bytes.size) {
            if (bytes[source] == '%'.code.toByte()) {
                // URI has already checked that every escape has exactly two hex digits.
                bytes[target++] = ((Character.digit(bytes[source + 1].toInt().toChar(), 16) shl 4) or
                    Character.digit(bytes[source + 2].toInt().toChar(), 16)).toByte()
                source += 3
            } else {
                bytes[target++] = bytes[source++]
            }
        }
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, 0, target)).toString()
        } catch (_: CharacterCodingException) {
            throw Declined("refused", "The file URL path is not valid UTF-8")
        }
    }

    private suspend fun openDownloaded(client: RexClient, sessionId: String, blockId: String, path: String) {
        var folder: File? = null
        var opened = false
        try {
            val file = withTimeoutOrNull(downloadTimeoutMs) {
                // Bootstrap's attach_all grants event access, not source-pane data permission.
                // Attach on the receiving control connection; a separate client cannot grant it.
                client.call("session.attach", JSONObject().put("session_id", sessionId).put("event_scope", "all"))
                val begun = client.call(
                    DOWNLOAD_BEGIN,
                    JSONObject().put("session_id", sessionId).put("block_id", blockId)
                        .put("args", JSONObject().put("ref", "download:${UUID.randomUUID()}").put("path", path)),
                )
                val ticketText = begun.string("ticket") ?: throw IOException("Rex did not issue a download ticket")
                if (!ticketText.matches(TICKET_PATTERN)) throw IOException("Rex issued an invalid download ticket")
                val ticket = Base64.getUrlDecoder().decode(ticketText)
                if (ticket.size != 16) throw IOException("Rex issued an invalid download ticket")
                if (begun.optBoolean("not_modified")) throw IOException("Rex returned no new download")
                val size = begun.opt("size")
                if (size !is Int && size !is Long) throw IOException("Rex returned an invalid file size")
                if ((size as Number).toLong() !in 0..FileUpload.MAX_BYTES) throw IOException("The download exceeds the 100 MiB limit or has an invalid size")
                val name = begun.string("name") ?: throw IOException("Rex returned no file name")
                val target = withContext(Dispatchers.IO) {
                    val root = directory.canonicalFile
                    if (!root.isDirectory && !root.mkdirs()) throw IOException("The download directory is unavailable")
                    val unique = Files.createTempDirectory(root.toPath(), "open-").toFile()
                    // Assign before returning from IO, so cancellation of withContext also cleans up.
                    folder = unique
                    File(unique, safeName(name))
                }
                // Resolve once, after download_begin, using the current SSH/tailnet/direct route.
                download(endpoint(), ticket, target)
                target
            } ?: throw IOException("The download did not finish within $downloadTimeoutMs ms")
            currentCoroutineContext().ensureActive()
            openFile(file)
            opened = true
        } finally {
            if (!opened) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { folder?.deleteRecursively() }
        }
    }

    /** Server EOF is an empty binary frame. Success also requires a normal WebSocket close. */
    private suspend fun download(route: Endpoint, ticket: ByteArray, file: File) = withContext(Dispatchers.IO) {
        val welcome = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val lock = Any()
        var welcomed = false
        var ended = false
        var stopped = false
        var received = 0L
        file.outputStream().use { output ->
            fun fail(webSocket: WebSocket, cause: Throwable) {
                stopped = true
                welcome.completeExceptionally(cause)
                finished.completeExceptionally(cause)
                webSocket.cancel()
            }
            val request = Request.Builder().url(route.ws("/api/data"))
                .header("Sec-WebSocket-Protocol", FileUpload.PROTOCOL).build()
            val socket = httpFactory().newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!webSocket.send((byteArrayOf(1) + ticket).toByteString())) {
                        synchronized(lock) { fail(webSocket, IOException("The download connection closed")) }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString): Unit = synchronized(lock) {
                    if (stopped) return@synchronized
                    try {
                        if (!welcomed) {
                            if (bytes.size != 32 || bytes[0] != 0x81.toByte() ||
                                (17..19).any { bytes[it] != 0.toByte() } || (24..31).all { bytes[it] == 0.toByte() }
                            ) throw IOException("Rex refused or malformed the download handshake")
                            welcomed = true
                            welcome.complete(Unit)
                        } else {
                            if (ended) throw IOException("Rex sent data after the download ended")
                            if (bytes.size == 0) {
                                ended = true
                            } else {
                                if (bytes.size > 65_536 || received + bytes.size > FileUpload.MAX_BYTES) {
                                    throw IOException("The download exceeds its stream bounds (100 MiB maximum)")
                                }
                                bytes.write(output)
                                received += bytes.size
                            }
                        }
                    } catch (e: Exception) {
                        fail(webSocket, e)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String): Unit = synchronized(lock) {
                    if (!stopped) fail(webSocket, IOException("Rex sent text on the binary download stream"))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String): Unit = synchronized(lock) {
                    if (stopped) return@synchronized
                    if (!welcomed || !ended || code != 1000) {
                        fail(webSocket, IOException("The download ended without EOF and a normal close ($code)"))
                    } else {
                        stopped = true
                        finished.complete(Unit)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?): Unit = synchronized(lock) {
                    if (!stopped) fail(webSocket, t)
                }
            })
            try {
                withTimeoutOrNull(HANDSHAKE_MS) { welcome.await() }
                    ?: throw IOException("Rex did not answer the download stream")
                finished.await()
            } finally {
                synchronized(lock) { stopped = true; socket.cancel() }
            }
        }
    }

    private fun safeName(name: String): String {
        val leaf = name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() }.ifBlank { "download" }
        if (leaf == "." || leaf == "..") return "download"
        // At most 240 UTF-8 bytes; keep the end, including the sender's MIME extension.
        val points = leaf.codePointCount(0, leaf.length)
        return if (points > 60) leaf.substring(leaf.offsetByCodePoints(0, points - 60)) else leaf
    }

    private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotBlank() }
    private fun error(code: String, message: String) = JSONObject().put("code", code).put("message", message)
    private class Declined(val code: String, message: String) : Exception(message)

    companion object {
        const val API_REVISION = 19
        private const val ACTION = "client.url.open"
        private const val DOWNLOAD_BEGIN = "com.superlogical.terminal.download_begin"
        private const val HANDSHAKE_MS = 15_000L
        // One overall deadline for attach, download_begin, HELLO, bytes, EOF and normal close.
        // Expiry cancels the socket and removes partial files; native viewer launch is outside it.
        private const val DOWNLOAD_MS = 60_000L
        private const val REPLAY_COUNT = 64
        private val TICKET_PATTERN = Regex("[A-Za-z0-9_-]{22}")
    }
}
