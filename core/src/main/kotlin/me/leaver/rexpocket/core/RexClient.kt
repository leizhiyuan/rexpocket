package me.leaver.rexpocket.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One Rex control connection: WebSocket `GET /api/control`, subprotocol `rex.control.v1`.
 * Every message is one JSON object. See the server's `/llms.txt`.
 */
class RexClient(
    private val http: OkHttpClient = defaultHttp(),
    private val connectTimeoutMs: Long = 12_000,
    /** The API revision asked for in the hello; Rex answers the highest it knows up to this one. */
    private val apiRevision: Int = 7,
    /** Why the transport itself failed, when OkHttp reduced it to "exhausted all routes". */
    private val transportFailure: () -> Throwable? = { null },
    /** What the hello says the client runs on: the phone says `other`; a test's desk may say `macos`. */
    private val platform: String = "other",
) {
    private val ids = AtomicLong(0)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val opened = CompletableDeferred<Welcome>()
    private val closed = AtomicBoolean(false)
    private var socket: WebSocket? = null

    private val finished = CompletableDeferred<Throwable?>()
    /**
     * Rex's events, none dropped. The session takes them in order and some wait on a call (a tab
     * opened at the desk reads the view again), so on a slow network a busy pane's progress and
     * titles pile up behind one; a buffer that dropped the oldest lost an agent's approval request
     * among them, and the phone showed it working until it reconnected. What piles up is bounded
     * by the calls' time limits. The replay is for the collector that starts after the welcome.
     */
    private val _events = MutableSharedFlow<JSONObject>(
        replay = 64,
        extraBufferCapacity = Int.MAX_VALUE - 64,
    )
    val events: SharedFlow<JSONObject> = _events

    suspend fun awaitClosed(): Throwable? = finished.await()

    var welcome: Welcome? = null
        private set

    /**
     * When something last came in on this connection - an answer, an event, anything - as
     * [System.nanoTime]: a connection that talks is alive, however late a given answer is.
     */
    @Volatile var lastHeardNanos: Long = System.nanoTime()
        private set

    suspend fun connect(endpoint: Endpoint, reconnectToken: String? = null): Welcome {
        val request = Request.Builder()
            .url(endpoint.ws("/api/control"))
            .header("Sec-WebSocket-Protocol", "rex.control.v1")
            .build()
        socket = http.newWebSocket(request, listener(reconnectToken))
        // withTimeout throws a CancellationException, which callers rightly pass through; a host
        // that never says hello is a failure to retry, not a cancellation.
        return try {
            withTimeoutOrNull(connectTimeoutMs) { opened.await() }
                ?: throw RexTimeoutException("No answer from Rex within ${connectTimeoutMs / 1000}s")
        } catch (e: Exception) {
            throw e.explainedBy(transportFailure())
        }
    }

    suspend fun call(method: String, payload: JSONObject? = null, timeoutMs: Long = 20_000): JSONObject {
        val ws = socket ?: throw IllegalStateException("Not connected to Rex")
        // Rex closes a connection whose first message is not the hello, so nothing else goes out
        // before its welcome. A connection that never opens fails this call the way it failed.
        if (!opened.isCompleted) {
            withTimeoutOrNull(timeoutMs) { opened.await() }
                ?: throw RexTimeoutException("$method got no answer within ${timeoutMs / 1000}s")
        }
        val id = ids.incrementAndGet().toString()
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        val msg = JSONObject().put("type", "request").put("id", id).put("method", method)
        if (payload != null) msg.put("payload", payload)
        val text = msg.toString()
        if (tooLarge(text)) {
            pending.remove(id)
            throw RexCallException("too_large", 413, "$method is larger than Rex takes in one message")
        }
        if (!ws.send(text)) {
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
            return response.optJSONObject("payload") ?: JSONObject()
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
        val msg = JSONObject().put("type", "request").put("id", id).put("method", method)
        if (payload != null) msg.put("payload", payload)
        val text = msg.toString()
        return !tooLarge(text) && ws.send(text)
    }

    /**
     * Whether [text] is over the welcome's `max_message_bytes`. Rex ends the whole connection on
     * such a request (1009, "read limited"), so only that request fails, as its guide asks.
     */
    private fun tooLarge(text: String): Boolean {
        val limit = welcome?.maxMessageBytes?.takeIf { it > 0 } ?: MIN_MESSAGE_BYTES
        // A UTF-8 character is at most 3 bytes per UTF-16 unit: most messages need no count.
        return text.length.toLong() * 3 > limit && text.toByteArray(Charsets.UTF_8).size > limit
    }

    fun close() = end(frame = true)

    /**
     * Ends the connection without a close frame, as a network that went away does. Rex then keeps
     * the client for a minute - its id, its sessions, its panes (handed back when it resumes) and its
     * streams - for a hello with the reconnect token; a close frame ends the client at once and
     * closes its streams with 1001 (seen on Rex 0.1.0-preview.22, and its reference says so).
     */
    fun drop() = end(frame = false)

    private fun end(frame: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        if (frame) socket?.close(1000, "bye") else socket?.cancel()
        failPending(ConnectionDroppedException("Connection closed", null))
        if (!opened.isCompleted) opened.completeExceptionally(IllegalStateException("Connection closed"))
        finish(null)
    }

    private fun listener(reconnectToken: String?): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val hello = JSONObject()
                .put("type", "hello")
                .put("api_revision", apiRevision)
                .put("api_min_revision", 0)
                .put(
                    "client",
                    JSONObject()
                        .put("kind", "app")
                        .put("platform", platform)
                        .put("name", "RexPocket")
                        .put("version", "0.1.0"),
                )
            if (!reconnectToken.isNullOrBlank()) hello.put("reconnect_token", reconnectToken)
            webSocket.send(hello.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            lastHeardNanos = System.nanoTime()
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
                        maxMessageBytes = obj.optJSONObject("limits")?.optInt("max_message_bytes")?.takeIf { it > 0 } ?: MIN_MESSAGE_BYTES,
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
                    _events.tryEmit(payload)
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
        // A copy by toArray: toList sizes the list first and then iterates, and a call ending on
        // another thread in between threw NoSuchElementException on the socket's thread.
        val left = ArrayList(pending.values)
        pending.clear()
        left.forEach { if (!it.isCompleted) it.completeExceptionally(err) }
    }

    companion object {
        /** The WebSocket ping, on Rex's own schedule. */
        const val PING_INTERVAL_S = 120L

        /**
         * What every connection attempt's client shares: one dispatcher, so a host retried all
         * night reuses its threads instead of leaving each attempt's idle for a minute. Its limits
         * are lifted: each pane's stream is a WebSocket that holds a dispatcher thread while it is
         * open, and one host's streams must never wait behind each other.
         */
        private val base: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dispatcher(Dispatcher().apply { maxRequests = Int.MAX_VALUE; maxRequestsPerHost = Int.MAX_VALUE })
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                // Rex pings every 120 s and asks clients to do the same (rex-protocol, "Staying Connected").
                // A 30 s ping kept a tailnet path's 3 s heartbeat running all night; on screen the
                // session's own check finds a dead connection sooner.
                .pingInterval(PING_INTERVAL_S, TimeUnit.SECONDS)
                .build()
        }

        /**
         * [socksPort] is the loopback port of the app's own Tailscale inbound. OkHttp hands a SOCKS5
         * proxy the hostname unresolved, so a tailnet name is resolved by Tailscale itself.
         *
         * Each call is an attempt's own client on the shared [base], with a pool of its own: an
         * idle connection left by an earlier attempt, perhaps dead with the network it was on, is
         * never what a new attempt dials on.
         */
        fun defaultHttp(socksPort: Int = 0, dialer: StreamDialer? = null): OkHttpClient = base.newBuilder()
            .connectionPool(ConnectionPool())
            .apply {
                if (dialer != null) {
                    // A node in another app (the Netbird add-on) dials for the app: the name goes to it unresolved.
                    proxy(Proxy.NO_PROXY).socketFactory(DialedSocketFactory(dialer)).dns(UnresolvedDns)
                } else if (socksPort > 0) {
                    proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort)))
                }
            }
            .build()

        /** A client whose sockets go through the app's own Tailscale inbound on [socksPort]. */
        fun forSocksPort(socksPort: Int, apiRevision: Int = 7): RexClient =
            RexClient(defaultHttp(socksPort), apiRevision = apiRevision)

        /** A client whose sockets are exec channels on [tunnel], so Rex is reached over SSH. */
        fun forSsh(tunnel: SshTunnel, apiRevision: Int = 7): RexClient =
            RexClient(tunnel.http(), apiRevision = apiRevision, transportFailure = { tunnel.lastFailure() })
    }
}
