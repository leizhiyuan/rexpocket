package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.utf8Size
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val TERMINAL_WRITE = "com.superlogical.terminal.write"
private const val CALL_TIMEOUT_MS = 20_000L

private fun terminalChunkEnd(text: String, start: Int, budget: Int): Int {
    require(budget > 0) { "Rex's message limit is too small for a terminal write" }
    var high = start + minOf(budget, text.length - start)
    // Even a JSON Unicode escape takes at most six bytes per UTF-16 unit. Small writes need no scan.
    fun fits(end: Int) = end - start <= budget / 6 ||
        JSONObject.quote(text.substring(start, end)).utf8Size() - 2 <= budget
    if (!fits(high)) {
        var low = start
        while (low < high) {
            val mid = high - (high - low) / 2
            if (fits(mid)) low = mid else high = mid - 1
        }
    }
    if (high < text.length && high > start && Character.isSurrogatePair(text[high - 1], text[high])) high--
    require(high > start) { "Rex's message limit is too small for the next terminal character" }
    return high
}

/**
 * What Rex records for this app, as `rex client ls` shows it: the app's name, and the build it
 * came from. The version is the app's own `BuildConfig.VERSION_NAME`, passed in because this
 * module is a plain JVM library that cannot see the Android build.
 */
data class ClientInfo(val name: String = "RexPocket", val version: String = "")

/**
 * One Rex control connection: WebSocket `GET /api/control`, subprotocol `rex.control.v1`.
 * Every message is one JSON object. See the server's `/llms.txt`.
 */
data class ControlEvent(val payload: JSONObject, val sequence: Long?)
internal data class ControlReply(val payload: JSONObject, val sequence: Long?)

private fun JSONObject.controlSequence(): Long? =
    optLong("seq", Long.MIN_VALUE).takeUnless { it == Long.MIN_VALUE }

class RexClient(
    private val http: OkHttpClient = defaultHttp(),
    private val connectTimeoutMs: Long = 12_000,
    /** The API revision asked for in the hello; Rex answers the highest it knows up to this one. */
    private val apiRevision: Int = SERVER_ACTIONS_API_REVISION,
    /** Why the transport itself failed, when OkHttp reduced it to "exhausted all routes". */
    private val transportFailure: () -> Throwable? = { null },
    /** Who Rex shows this connection as; the app passes its own build version. */
    private val client: ClientInfo = ClientInfo(),
) {
    private val ids = AtomicLong(0)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val opened = CompletableDeferred<Welcome>()
    private val closed = AtomicBoolean(false)
    @Volatile private var wsOpened = false
    @Volatile private var socket: WebSocket? = null

    private val finished = CompletableDeferred<Throwable?>()
    private val _events = MutableSharedFlow<ControlEvent>(
        replay = 64,
        extraBufferCapacity = 256,
        // A dropped status event leaves a monitor silently stale. Reconnect and bootstrap instead.
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    val events: SharedFlow<ControlEvent> = _events

    suspend fun awaitClosed(): Throwable? = finished.await()

    var welcome: Welcome? = null
        private set

    suspend fun connect(endpoint: Endpoint, reconnectToken: String? = null): Welcome {
        val request = Request.Builder()
            .url(endpoint.ws("/api/control"))
            .header("Sec-WebSocket-Protocol", "rex.control.v1")
            .build()
        if (closed.get()) throw ConnectionDroppedException("Connection already closed", null)
        socket = http.newWebSocket(request, listener(reconnectToken))
        if (closed.get()) socket?.cancel()
        // withTimeout throws a CancellationException, which callers rightly pass through; a host
        // that never says hello is a failure to retry, not a cancellation.
        return try {
            withTimeoutOrNull(connectTimeoutMs) { opened.await() }
                ?: run {
                    socket?.cancel()
                    throw RexTimeoutException("No answer from Rex within ${connectTimeoutMs / 1000}s")
                }
        } catch (e: CancellationException) {
            socket?.cancel()
            throw e
        } catch (e: Exception) {
            socket?.cancel()
            throw e.explainedBy(transportFailure())
        }
    }

    suspend fun call(method: String, payload: JSONObject? = null, timeoutMs: Long = CALL_TIMEOUT_MS): JSONObject =
        callWithSequence(method, payload, timeoutMs).payload

    internal suspend fun callWithSequence(method: String, payload: JSONObject? = null, timeoutMs: Long = CALL_TIMEOUT_MS): ControlReply {
        val id = ids.incrementAndGet().toString()
        return awaitReply(id, method, request(id, method, payload), timeoutMs)
    }

    private fun request(id: String, method: String, payload: JSONObject?): JSONObject =
        JSONObject().put("type", "request").put("id", id).put("method", method).apply {
            if (payload != null) put("payload", payload)
        }

    /** The receiver limits the complete UTF-8 JSON message, including escaping and the request ID. */
    internal suspend fun writeTerminal(payload: JSONObject, text: String, stillCurrent: () -> Boolean = { true }) {
        val limit = checkNotNull(welcome).maxMessageBytes
        val args = payload.getJSONObject("args")
        var start = 0
        while (start < text.length) {
            if (!stillCurrent()) throw NotReadyException("Terminal input was cancelled by navigation")
            val id = ids.incrementAndGet().toString()
            args.put("data", "")
            val message = request(id, TERMINAL_WRITE, payload)
            val budget = limit - message.toString().utf8Size().toInt()
            val end = terminalChunkEnd(text, start, budget)
            args.put("data", text.substring(start, end))
            if (!stillCurrent()) throw NotReadyException("Terminal input was cancelled by navigation")
            awaitReply(id, TERMINAL_WRITE, message, CALL_TIMEOUT_MS)
            start = end
        }
    }

    private suspend fun awaitReply(id: String, method: String, msg: JSONObject, timeoutMs: Long): ControlReply {
        if (closed.get()) throw ConnectionDroppedException("Connection closed", null)
        val ws = socket ?: throw IllegalStateException("Not connected to Rex")
        // Rex closes a connection whose first message is not the hello, so nothing else goes out
        // before its welcome. A connection that never opens fails this call the way it failed.
        if (!opened.isCompleted) {
            withTimeoutOrNull(timeoutMs) { opened.await() }
                ?: throw RexTimeoutException("$method got no answer within ${timeoutMs / 1000}s")
        }
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        if (closed.get() || !ws.send(msg.toString())) {
            pending.remove(id)
            // A connection that went away under a call is a drop, which the app says in its own
            // words; a socket that never opened is the failure that kept it from opening.
            throw closedError("The connection went away before the request was sent", null)
        }
        try {
            val response = withTimeoutOrNull(timeoutMs) { waiter.await() }
                ?: throw RexTimeoutException("$method got no answer within ${timeoutMs / 1000}s")
            if (response.has("error") && !response.isNull("error")) {
                val err = response.getJSONObject("error")
                throw RexCallException(
                    code = err.optString("code", "internal"),
                    status = err.optInt("status", 500),
                    message = err.optString("message", "request failed"),
                )
            }
            return ControlReply(response.optJSONObject("payload") ?: JSONObject(), response.controlSequence())
        } finally {
            pending.remove(id)
        }
    }

    /**
     * Sends a request without waiting for the reply. Input uses this: the order of keystrokes
     * matters but their result does not, and awaiting each one would serialize a whole gesture
     * behind the network round trip.
     */
    fun send(method: String, payload: JSONObject? = null): Boolean {
        val ws = socket ?: return false
        // Ahead of the welcome this would be sent before the hello, which ends the connection.
        if (!opened.isCompleted || opened.isCancelled) return false
        val id = ids.incrementAndGet().toString()
        return ws.send(request(id, method, payload).toString())
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Before onOpen, WebSocket.close() only queues a close frame without cancelling the HTTP
        // upgrade call; cancel() aborts an in-flight dial immediately.
        if (wsOpened) socket?.close(1000, "bye") else socket?.cancel()
        failPending(ConnectionDroppedException("Connection closed", null))
        if (!opened.isCompleted) opened.completeExceptionally(IllegalStateException("Connection closed"))
        finish(null)
    }

    /** Stop an uncertain client without leaving its outgoing WebSocket queue active. */
    internal fun abort() {
        close()
        socket?.cancel()
    }

    private fun listener(reconnectToken: String?): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            wsOpened = true
            if (closed.get()) {
                webSocket.cancel()
                return
            }
            val hello = JSONObject()
                .put("type", "hello")
                .put("api_revision", apiRevision)
                .put("api_min_revision", 0)
                .put(
                    "client",
                    JSONObject()
                        .put("kind", "app")
                        .put("platform", "other")
                        .put("name", client.name)
                        .put("version", client.version),
                )
            if (!reconnectToken.isNullOrBlank()) hello.put("reconnect_token", reconnectToken)
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val obj = try {
                JSONObject(text)
            } catch (_: Exception) {
                return
            }
            when (obj.optString("type")) {
                "welcome" -> {
                    val client = obj.optJSONObject("client")
                    val w = Welcome(
                        clientId = client?.optNullableString("id") ?: "",
                        reconnectToken = client?.optNullableString("reconnect_token"),
                        resumed = client?.optBoolean("resumed") ?: false,
                        apiRevision = obj.optInt("api_revision"),
                        maxMessageBytes = obj.optJSONObject("limits")?.optInt("max_message_bytes", 65_536) ?: 65_536,
                    )
                    welcome = w
                    if (!opened.isCompleted) opened.complete(w)
                }
                "response" -> {
                    val id = obj.optString("id")
                    pending.remove(id)?.complete(obj)
                }
                "event" -> {
                    val payload = obj.optJSONObject("payload") ?: return
                    if (!_events.tryEmit(ControlEvent(payload, obj.controlSequence()))) abort()
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val err = closedError(reason.ifBlank { "Connection closed ($code)" }, null)
            failPending(err)
            if (!opened.isCompleted) opened.completeExceptionally(err)
            finish(err)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val err = closedError(response?.message?.takeIf { it.isNotBlank() } ?: t.message ?: "Connection failed", t)
            failPending(err)
            if (!opened.isCompleted) opened.completeExceptionally(err)
            finish(err)
        }
    }

    /** A connection that was up dropped; one that never opened failed for [cause]'s reason. */
    private fun closedError(message: String, cause: Throwable?): Exception =
        if (opened.isCompleted) ConnectionDroppedException(message, cause) else IllegalStateException(message, cause)

    private fun finish(err: Throwable?) {
        if (!finished.isCompleted) finished.complete(err)
    }

    private fun failPending(err: Throwable) {
        val left = pending.values.toList()
        pending.clear()
        left.forEach { if (!it.isCompleted) it.completeExceptionally(err) }
    }

    companion object {
        /**
         * [socksPort] is the loopback port of the app's own Tailscale inbound. OkHttp hands a SOCKS5
         * proxy the hostname unresolved, so a tailnet name is resolved by Tailscale itself.
         */
        fun defaultHttp(socksPort: Int = 0): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(30, TimeUnit.SECONDS)
            .apply {
                if (socksPort > 0) {
                    proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
                }
            }
            .build()

        /** A client whose sockets go through the app's own Tailscale inbound on [socksPort]. */
        fun forSocksPort(
            socksPort: Int,
            apiRevision: Int = SERVER_ACTIONS_API_REVISION,
            client: ClientInfo = ClientInfo(),
        ): RexClient =
            RexClient(defaultHttp(socksPort), apiRevision = apiRevision, client = client)

        /** A client whose sockets are exec channels on [tunnel], so Rex is reached over SSH. */
        fun forSsh(
            tunnel: SshTunnel,
            apiRevision: Int = SERVER_ACTIONS_API_REVISION,
            client: ClientInfo = ClientInfo(),
        ): RexClient =
            RexClient(
                tunnel.http(),
                apiRevision = apiRevision,
                transportFailure = { tunnel.lastFailure() },
                client = client,
            )
    }
}
