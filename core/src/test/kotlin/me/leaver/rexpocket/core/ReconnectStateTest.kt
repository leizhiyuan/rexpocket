package me.leaver.rexpocket.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ReconnectStateTest {
    @Test
    fun reconnectPreservesViewTabsStatusAndPhaseUntilBootstrapCompletes(): Unit = runBlocking {
        ReconnectMockRex(holdSecondBootstrap = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            val observed = CopyOnWriteArrayList<PocketState>()
            val collector = scope.launch(Dispatchers.Unconfined) {
                session.state.collect { observed += it }
            }
            try {
                session.start(scope)
                withTimeout(5_000) {
                    session.state.first {
                        it.phase == Phase.Live &&
                            "session:1" in it.views &&
                            "session:2" in it.views &&
                            "block:1" in it.statusKnown &&
                            it.blockStatus["block:1"]?.state == "working" &&
                            it.directories["block:1"]?.path == "/tmp/work"
                    }
                }
                observed.clear()

                // Drop the first control socket; the second bootstrap stays held until released.
                rex.dropActiveControl()
                val releaseBootstrap = withTimeout(5_000) { rex.heldSecondBootstrap.await() }
                // Give the reconnect state emissions time to settle while bootstrap is in flight.
                delay(150)

                val duringReconnect = observed.toList()
                assertTrue("expected Reconnecting state during reconnect", duringReconnect.any { it.phase == Phase.Reconnecting })
                assertFalse(
                    "reconnect should stay in Reconnecting instead of reverting to Connecting",
                    duringReconnect.any { it.phase == Phase.Connecting },
                )
                assertTrue(
                    "active view must not clear to null during reconnect",
                    duringReconnect.all { it.view?.sessionId == "session:1" },
                )
                assertTrue(
                    "session views must not collapse to empty during reconnect",
                    duringReconnect.all { "session:1" in it.views && "session:2" in it.views },
                )
                assertTrue(
                    "status and directory must not clear before bootstrap completes",
                    duringReconnect.all {
                        it.blockStatus["block:1"]?.state == "working" &&
                            it.directories["block:1"]?.path == "/tmp/work"
                    },
                )

                assertFalse(session.state.value.canOpenSession("session:1"))
                assertFalse(session.state.value.canOpenSession("session:2"))

                // Simulate a server restart with a lower revision (1 < previous 5) and a renamed tab on session:2.
                rex.secondRevision = 1
                rex.session2TabLabel = "restarted-tab"
                releaseBootstrap()

                withTimeout(5_000) {
                    session.state.first {
                        it.phase == Phase.Live &&
                            it.views["session:1"]?.revision == 1L &&
                            it.views["session:2"]?.windows?.firstOrNull()?.label == "restarted-tab"
                    }
                }
                val firstLive = observed.first { it.phase == Phase.Live }
                assertTrue(firstLive.canOpenSession("session:1"))
                assertTrue("session:2" in firstLive.views)
                assertFalse(firstLive.canOpenSession("session:2"))
                assertTrue(session.state.value.canOpenSession("session:2"))
            } finally {
                collector.cancel()
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun comingBackDoesNotAbortAFreshDial(): Unit = runBlocking {
        ReconnectMockRex(welcomeDelayMs = 300).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.setActive(false)
                session.start(scope)
                withTimeout(5_000) { rex.firstHelloReceived.await() }
                delay(40)
                // Returning right after a dial started (e.g. process unfreeze) must not close it.
                session.setActive(true)
                withTimeout(5_000) { session.state.first { it.phase == Phase.Live } }
                assertEquals("fresh dial should not be aborted on return", 1, rex.controlConnections.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun comingBackAbortsAStaleDial(): Unit = runBlocking {
        ReconnectMockRex(hangFirstWelcome = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.setActive(false)
                session.start(scope)
                withTimeout(5_000) { rex.firstHelloReceived.await() }
                delay(1_700)
                session.setActive(true)
                withTimeout(5_000) { session.state.first { it.phase == Phase.Live } }
                assertEquals("stale dial should be replaced on return", 2, rex.controlConnections.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun reconnectDoesNotLeaveSpuriousDroppedNotice(): Unit = runBlocking {
        ReconnectMockRex().use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.state.first { it.phase == Phase.Live } }
                session.note(Problem(Trouble.Dropped, "The connection went away before the request was sent"))
                assertNotNull(session.state.value.notice)

                rex.dropActiveControl()
                withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && rex.controlConnections.get() >= 2 }
                }
                assertNull("transient Dropped notice should clear once Live", session.state.value.notice)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }
}

private class ReconnectMockRex(
    private val holdSecondBootstrap: Boolean = false,
    private val welcomeDelayMs: Long = 0,
    private val hangFirstWelcome: Boolean = false,
) : Closeable {
    private val server = MockWebServer()
    val controlConnections = AtomicInteger()
    val firstHelloReceived = CompletableDeferred<Unit>()
    val heldSecondBootstrap = CompletableDeferred<() -> Unit>()
    @Volatile var secondRevision: Long = 5
    @Volatile var session2TabLabel: String = "tab-2"
    @Volatile private var activeSocket: WebSocket? = null

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/control") {
                    val connIndex = controlConnections.incrementAndGet()
                    return MockResponse().withWebSocketUpgrade(controlListener(connIndex))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    val endpoint: Endpoint get() = Endpoint(server.hostName, server.port, plaintext = true)

    fun dropActiveControl() {
        activeSocket?.close(1011, "drop")
    }

    private fun controlListener(connIndex: Int) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            activeSocket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val msg = JSONObject(text)
            when (msg.optString("type")) {
                "hello" -> {
                    if (connIndex == 1) firstHelloReceived.complete(Unit)
                    if (connIndex == 1 && hangFirstWelcome) return
                    val sendWelcome = {
                        webSocket.send(
                            JSONObject()
                                .put("type", "welcome")
                                .put("api_revision", SERVER_ACTIONS_API_REVISION)
                                .put("client", JSONObject().put("id", "client:$connIndex").put("reconnect_token", "tok:$connIndex"))
                                .toString(),
                        )
                    }
                    if (welcomeDelayMs > 0) {
                        Thread {
                            Thread.sleep(welcomeDelayMs)
                            runCatching { sendWelcome() }
                        }.start()
                    } else {
                        sendWelcome()
                    }
                }
                "request" -> {
                    val id = msg.getString("id")
                    val method = msg.getString("method")
                    val payload = msg.optJSONObject("payload") ?: JSONObject()
                    when (method) {
                        "session.bootstrap" -> {
                            val reply = {
                                val rev = if (connIndex == 1) 5L else secondRevision
                                val sessions = JSONArray()
                                    .put(JSONObject().put("session_id", "session:1").put("label", "One"))
                                    .put(JSONObject().put("session_id", "session:2").put("label", "Two"))
                                val body = JSONObject()
                                    .put("attach_all", JSONObject().put("sessions", sessions))
                                    .put(
                                        "selected_session",
                                        JSONObject()
                                            .put("session", JSONObject().put("session_id", "session:1"))
                                            .put("view", viewJson("session:1", "One", "win:1", "tab-1", "block:1", rev)),
                                    )
                                respond(webSocket, id, body)
                            }
                            if (connIndex == 2 && holdSecondBootstrap) {
                                heldSecondBootstrap.complete(reply)
                            } else {
                                reply()
                            }
                        }
                        "session.view" -> {
                            val sid = payload.getString("session_id")
                            val rev = if (connIndex == 1) 5L else secondRevision
                            val body = if (sid == "session:2") {
                                viewJson("session:2", "Two", "win:2", session2TabLabel, "block:2", rev)
                            } else {
                                viewJson("session:1", "One", "win:1", "tab-1", "block:1", rev)
                            }
                            respond(webSocket, id, body)
                        }
                        "com.superlogical.terminal.program_status" -> {
                            val block = payload.optString("block_id")
                            val records = JSONArray()
                            if (block == "block:1") {
                                records.put(JSONObject().put("id", "pi").put("app", "pi").put("state", "working"))
                            }
                            respond(webSocket, id, JSONObject().put("records", records))
                        }
                        "com.superlogical.terminal.pwd" -> {
                            respond(webSocket, id, JSONObject().put("pwd", "/tmp/work"))
                        }
                        "com.superlogical.terminal.process" -> {
                            respond(webSocket, id, JSONObject())
                        }
                        "com.superlogical.terminal.title" -> {
                            respond(webSocket, id, JSONObject())
                        }
                        "client.keymap" -> {
                            respond(webSocket, id, JSONObject().put("hash", "h1").put("actions", JSONArray()))
                        }
                        else -> respond(webSocket, id, JSONObject())
                    }
                }
            }
        }
    }

    private fun respond(ws: WebSocket, id: String, payload: JSONObject) {
        ws.send(JSONObject().put("type", "response").put("id", id).put("payload", payload).toString())
    }

    private fun viewJson(
        sid: String,
        label: String,
        winId: String,
        winLabel: String,
        blockId: String,
        revision: Long,
    ): JSONObject = JSONObject()
        .put("revision", revision)
        .put("session_id", sid)
        .put("label", label)
        .put("active_window_id", winId)
        .put(
            "windows",
            JSONArray().put(
                JSONObject()
                    .put("window_id", winId)
                    .put("label", winLabel)
                    .put("focused_block_id", blockId)
                    .put(
                        "layers",
                        JSONArray().put(
                            JSONObject().put(
                                "blocks",
                                JSONArray().put(
                                    JSONObject()
                                        .put("block_id", blockId)
                                        .put("label", "shell")
                                        .put("creator_name", "com.superlogical.terminal"),
                                ),
                            ),
                        ),
                    ),
            ),
        )

    override fun close() {
        runCatching { activeSocket?.cancel() }
        runCatching { server.shutdown() }
    }
}
