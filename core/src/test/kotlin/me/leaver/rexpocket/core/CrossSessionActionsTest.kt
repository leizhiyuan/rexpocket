package me.leaver.rexpocket.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.util.concurrent.atomic.AtomicLong

class CrossSessionActionsTest {
    @Test
    fun endsEmptySessionsFromHomeWithoutAttachingOrClosingOtherPanes(): Unit = runBlocking {
        FakeMultiSessionRex(
            linkedMapOf(
                "empty" to mutableListOf(),
                "live" to mutableListOf(FakeWindow("win:1", "active", mutableListOf("block:1"))),
                "blank" to mutableListOf(FakeWindow("win:2", "blank", mutableListOf())),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                val state = withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && it.viewsRefreshed.size == 3 }
                }
                assertTrue(state.isEmptySession("empty"))
                assertTrue(state.isEmptySession("blank"))
                assertFalse(state.isEmptySession("live"))
                assertFalse(state.copy(phase = Phase.Reconnecting).isEmptySession("empty"))
                assertFalse(state.copy(viewsRefreshed = emptySet()).isEmptySession("empty"))
                val before = rex.attachCalls.toList()
                session.renameSession("renamed", sessionId = "blank")
                withTimeout(5_000) {
                    session.state.first { it.sessions.any { row -> row.id == "blank" && row.label == "renamed" } }
                }
                assertEquals("empty", session.state.value.activeSessionId)
                assertEquals(listOf("blank" to "renamed"), rex.renamedSessions)
                val liveFailure = runCatching { session.destroyEmptySession("live") }.exceptionOrNull()
                assertTrue(liveFailure is SessionNotEmptyException)
                assertEquals(Trouble.SessionNotEmpty, liveFailure!!.toProblem().trouble)
                session.destroyEmptySession("blank")
                session.destroyEmptySession("empty")
                assertEquals(listOf("blank", "empty"), rex.destroyedSessions)
                assertEquals(listOf("live"), session.state.value.sessions.map { it.id })
                assertNull(session.state.value.activeSessionId)
                assertNull(session.state.value.view)
                assertEquals(before, rex.attachCalls)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun refusesToDestroySessionWithAPaneMissingFromTheDisplayedView(): Unit = runBlocking {
        FakeMultiSessionRex(linkedMapOf("empty" to mutableListOf())).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.state.first { it.isEmptySession("empty") } }
                rex.detached += "empty"
                val failure = runCatching { session.destroyEmptySession("empty") }.exceptionOrNull()
                assertTrue(failure is SessionNotEmptyException)
                assertEquals(Trouble.SessionNotEmpty, failure!!.toProblem().trouble)
                assertTrue(rex.destroyedSessions.isEmpty())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun destroyEmptySessionDoesNotInterleaveWithConcurrentNewWindow(): Unit = runBlocking {
        val listBlocksArrived = java.util.concurrent.CountDownLatch(1)
        val allowListBlocksReply = java.util.concurrent.CountDownLatch(1)
        FakeMultiSessionRex(linkedMapOf("empty" to mutableListOf())).use { rex ->
            rex.onListBlocks = {
                listBlocksArrived.countDown()
                allowListBlocksReply.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.state.first { it.isEmptySession("empty") } }
                val destroyJob = async(Dispatchers.Default) {
                    runCatching { session.destroyEmptySession("empty") }
                }
                assertTrue(listBlocksArrived.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val newWindowJob = async(Dispatchers.Default) {
                    runCatching { session.newWindow() }
                }
                // Give newWindow time to reach the server if it is not serialized against structure.
                delay(100)
                allowListBlocksReply.countDown()
                destroyJob.await()
                newWindowJob.await()
                val listIdx = rex.rpcOrder.indexOf("session.list_blocks")
                val destroyIdx = rex.rpcOrder.indexOf("session.destroy")
                val newWinIdx = rex.rpcOrder.indexOf("session.new_window")
                assertTrue("expected session.destroy to run: ${rex.rpcOrder}", destroyIdx != -1)
                assertTrue(
                    "session.new_window must not interleave between session.list_blocks and session.destroy: ${rex.rpcOrder}",
                    newWinIdx == -1 || newWinIdx < listIdx || newWinIdx > destroyIdx,
                )
            } finally {
                allowListBlocksReply.countDown()
                session.stop()
                scope.cancel()
            }
        }
    }


    @Test
    fun renamingWindowInAnotherSessionUpdatesItsViewWithoutSwitchingActiveSession(): Unit = runBlocking {
        FakeMultiSessionRex(
            initialSessions = linkedMapOf(
                "session:1" to mutableListOf(FakeWindow("win:1", "alpha", mutableListOf("block:1"))),
                "session:2" to mutableListOf(
                    FakeWindow("win:2a", "beta-1", mutableListOf("block:2a")),
                    FakeWindow("win:2b", "beta-2", mutableListOf("block:2b")),
                ),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && "session:2" in it.views }
                }
                assertEquals("session:1", session.state.value.activeSessionId)

                session.renameWindow("renamed-beta", windowId = "win:2b", sessionId = "session:2")

                val updated = withTimeout(5_000) {
                    session.state.first { st ->
                        st.views["session:2"]?.windows?.firstOrNull { it.id == "win:2b" }?.label == "renamed-beta"
                    }
                }
                assertEquals("session:1", updated.activeSessionId)
                assertEquals("session:1", updated.view?.sessionId)
                assertEquals(listOf(Triple("session:2", "win:2b", "renamed-beta")), rex.renamedWindows)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingWindowInMultiTabOtherSessionRemovesOnlyThatTabWithoutSwitchingActiveSession(): Unit = runBlocking {
        FakeMultiSessionRex(
            initialSessions = linkedMapOf(
                "session:1" to mutableListOf(FakeWindow("win:1", "alpha", mutableListOf("block:1"))),
                "session:2" to mutableListOf(
                    FakeWindow("win:2a", "beta-1", mutableListOf("block:2a")),
                    FakeWindow("win:2b", "beta-2", mutableListOf("block:2b")),
                ),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && "session:2" in it.views }
                }

                session.closeWindow(windowId = "win:2b", sessionId = "session:2")

                val updated = withTimeout(5_000) {
                    session.state.first { st ->
                        st.views["session:2"]?.windows?.map { it.id } == listOf("win:2a")
                    }
                }
                assertEquals("session:1", updated.activeSessionId)
                assertEquals("session:1", updated.view?.sessionId)
                assertEquals(listOf("session:2" to "win:2b"), rex.closedWindows)
                assertTrue(rex.destroyedSessions.isEmpty())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingLastWindowInOtherSessionDestroysOnlyThatSessionAndKeepsActiveSession(): Unit = runBlocking {
        FakeMultiSessionRex(
            initialSessions = linkedMapOf(
                "session:1" to mutableListOf(FakeWindow("win:1", "alpha", mutableListOf("block:1"))),
                "session:2" to mutableListOf(FakeWindow("win:2", "beta", mutableListOf("block:2"))),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && "session:2" in it.views }
                }
                val attachesBefore = rex.attachCalls.size

                session.closeWindow(windowId = "win:2", sessionId = "session:2")

                val updated = session.state.value
                assertEquals(listOf("session:2"), rex.destroyedSessions)
                assertEquals("session:1", updated.activeSessionId)
                assertEquals("session:1", updated.view?.sessionId)
                assertEquals(listOf("session:1"), updated.sessions.map { it.id })
                assertNull(updated.views["session:2"])
                assertEquals("must not re-attach active session", attachesBefore, rex.attachCalls.size)
                delay(50)
                assertNull(session.state.value.notice)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun renamingAndDestroyingOtherSessionLeavesActiveSessionIntact(): Unit = runBlocking {
        FakeMultiSessionRex(
            initialSessions = linkedMapOf(
                "session:1" to mutableListOf(FakeWindow("win:1", "alpha", mutableListOf("block:1"))),
                "session:2" to mutableListOf(FakeWindow("win:2", "beta", mutableListOf("block:2"))),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live && "session:2" in it.views }
                }

                session.renameSession("work", sessionId = "session:2")
                withTimeout(5_000) {
                    session.state.first { st ->
                        st.sessions.firstOrNull { it.id == "session:2" }?.label == "work" &&
                            st.views["session:2"]?.label == "work"
                    }
                }
                assertEquals("session:1", session.state.value.activeSessionId)
                assertEquals(listOf("session:2" to "work"), rex.renamedSessions)

                session.destroySession(sessionId = "session:2")
                val afterDestroy = session.state.value
                assertEquals("session:1", afterDestroy.activeSessionId)
                assertNotNull(afterDestroy.view)
                assertEquals("session:1", afterDestroy.view?.sessionId)
                assertFalse(afterDestroy.sessions.any { it.id == "session:2" })
                assertEquals(listOf("session:2"), rex.destroyedSessions)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }
}

private data class FakeWindow(
    val id: String,
    var label: String,
    val blocks: MutableList<String>,
)

private class FakeMultiSessionRex(
    initialSessions: LinkedHashMap<String, MutableList<FakeWindow>>,
) : Closeable {
    private val server = MockWebServer()
    private val revision = AtomicLong(1)
    private val sessionOrder = CopyOnWriteArrayList(initialSessions.keys.toList())
    private val labels = initialSessions.keys.associateWith { it }.toMutableMap()
    private val windowsBySession = initialSessions
    val attachCalls = CopyOnWriteArrayList<String>()
    val renamedWindows = CopyOnWriteArrayList<Triple<String, String, String>>()
    val closedWindows = CopyOnWriteArrayList<Pair<String, String>>()
    val renamedSessions = CopyOnWriteArrayList<Pair<String, String>>()
    val destroyedSessions = CopyOnWriteArrayList<String>()
    val detached = CopyOnWriteArrayList<String>()
    val rpcOrder = CopyOnWriteArrayList<String>()
    @Volatile var onListBlocks: (() -> Unit)? = null

    val endpoint: Endpoint

    init {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                when (request.path) {
                    "/api/control" -> MockResponse().withWebSocketUpgrade(control())
                    else -> MockResponse().setResponseCode(404)
                }
        }
        server.start()
        endpoint = Endpoint(server.hostName, server.port, plaintext = true)
    }

    private fun control() = object : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            when (message.optString("type")) {
                "hello" -> webSocket.send(
                    JSONObject()
                        .put("type", "welcome")
                        .put("api_revision", 11)
                        .put("limits", JSONObject().put("max_message_bytes", 1_048_576))
                        .put("client", JSONObject().put("id", "client:test").put("reconnect_token", "tok:test"))
                        .toString(),
                )
                "request" -> {
                    val id = message.getString("id")
                    val method = message.getString("method")
                    val payload = message.optJSONObject("payload") ?: JSONObject()
                    handle(webSocket, id, method, payload)
                }
            }
        }
    }

    @Synchronized
    private fun handle(webSocket: WebSocket, id: String, method: String, payload: JSONObject) {
        when (method) {
            "action.list" -> webSocket.send(response(id, JSONObject().put("actions", JSONArray())))
            "session.bootstrap" -> {
                val arr = JSONArray()
                sessionOrder.filter { it !in destroyedSessions }.forEach { sid ->
                    arr.put(JSONObject().put("session_id", sid).put("label", labels[sid] ?: sid))
                }
                val first = sessionOrder.first { it !in destroyedSessions }
                webSocket.send(
                    response(
                        id,
                        JSONObject()
                            .put("attach_all", JSONObject().put("sessions", arr))
                            .put("selected_session", JSONObject().put("view", viewJson(first))),
                    ),
                )
            }
            "session.attach_all", "session.list" -> {
                val arr = JSONArray()
                sessionOrder.filter { it !in destroyedSessions }.forEach { sid ->
                    arr.put(JSONObject().put("session_id", sid).put("label", labels[sid] ?: sid))
                }
                webSocket.send(response(id, JSONObject().put("sessions", arr), seq = 10))
            }
            "session.attach" -> {
                val sid = payload.getString("session_id")
                attachCalls += sid
                if (sid in destroyedSessions || !windowsBySession.containsKey(sid)) {
                    webSocket.send(error(id, "session_not_found", 404, "not found"))
                } else {
                    webSocket.send(response(id, JSONObject().put("view", viewJson(sid)), seq = 10))
                }
            }
            "session.view" -> {
                val sid = payload.getString("session_id")
                if (sid in destroyedSessions || !windowsBySession.containsKey(sid)) {
                    webSocket.send(error(id, "session_not_found", 404, "not found"))
                } else {
                    webSocket.send(response(id, viewJson(sid)))
                }
            }
            "session.set_window_label" -> {
                val sid = payload.getString("session_id")
                val wid = payload.getString("window_id")
                val label = payload.getString("label")
                renamedWindows += Triple(sid, wid, label)
                windowsBySession[sid]?.firstOrNull { it.id == wid }?.label = label
                val rev = revision.incrementAndGet()
                webSocket.send(response(id, JSONObject()))
                webSocket.send(sessionEvent(sid, "session_view_changed", JSONObject().put("revision", rev)))
            }
            "session.close_window" -> {
                val sid = payload.getString("session_id")
                val wid = payload.getString("window_id")
                closedWindows += sid to wid
                windowsBySession[sid]?.removeAll { it.id == wid }
                val rev = revision.incrementAndGet()
                webSocket.send(response(id, JSONObject()))
                webSocket.send(sessionEvent(sid, "window_closed", JSONObject().put("window_id", wid).put("revision", rev)))
            }
            "session.set_label" -> {
                val sid = payload.getString("session_id")
                val label = payload.getString("label")
                renamedSessions += sid to label
                labels[sid] = label
                revision.incrementAndGet()
                webSocket.send(response(id, JSONObject()))
                webSocket.send(sessionEvent(sid, "session_label_changed", JSONObject().put("label", label)))
            }
            "session.list_blocks" -> {
                rpcOrder += method
                val sid = payload.getString("session_id")
                val blocks = JSONArray()
                windowsBySession[sid].orEmpty().flatMap { it.blocks }.forEach {
                    blocks.put(JSONObject().put("block_id", it))
                }
                if (sid in detached) blocks.put(JSONObject().put("block_id", "detached"))
                val reply = {
                    webSocket.send(response(id, JSONObject().put("blocks", blocks)))
                }
                val hook = onListBlocks
                if (hook != null) {
                    Thread {
                        hook()
                        reply()
                    }.start()
                } else {
                    reply()
                }
            }
            "session.new_window" -> {
                rpcOrder += method
                val sid = payload.getString("session_id")
                val wins = windowsBySession[sid]
                if (wins == null) {
                    webSocket.send(error(id, "session_not_found", 404, "session gone"))
                } else {
                    val bid = "block:new:${revision.incrementAndGet()}"
                    wins += FakeWindow("win:new:$bid", "new", mutableListOf(bid))
                    webSocket.send(response(id, JSONObject().put("block_ids", JSONArray().put(bid))))
                }
            }
            "session.destroy" -> {
                rpcOrder += method
                val sid = payload.getString("session_id")
                destroyedSessions += sid
                windowsBySession.remove(sid)
                webSocket.send(response(id, JSONObject()))
                webSocket.send(
                    JSONObject().put("type", "event").put(
                        "payload",
                        JSONObject().put("type", "session_destroyed")
                            .put("payload", JSONObject().put("session_id", sid)),
                    ).toString(),
                )
            }
            "com.superlogical.terminal.program_status" ->
                webSocket.send(response(id, JSONObject().put("records", JSONArray())))
            "com.superlogical.terminal.pwd" ->
                webSocket.send(response(id, JSONObject()))
            "com.superlogical.terminal.process" ->
                webSocket.send(response(id, JSONObject()))
            "com.superlogical.terminal.title" ->
                webSocket.send(response(id, JSONObject()))
            else -> webSocket.send(error(id, "method_not_found", 404, "unknown method $method"))
        }
    }

    private fun viewJson(sid: String): JSONObject {
        val windows = windowsBySession[sid].orEmpty()
        val windowsJson = JSONArray()
        for (win in windows) {
            val blocksJson = JSONArray()
            for (bid in win.blocks) {
                blocksJson.put(
                    JSONObject()
                        .put("block_id", bid)
                        .put("label", bid)
                        .put("creator_name", "com.superlogical.terminal"),
                )
            }
            windowsJson.put(
                JSONObject()
                    .put("window_id", win.id)
                    .put("label", win.label)
                    .put("focused_block_id", win.blocks.firstOrNull())
                    .put("layers", JSONArray().put(JSONObject().put("blocks", blocksJson))),
            )
        }
        return JSONObject()
            .put("revision", revision.get())
            .put("session_id", sid)
            .put("label", labels[sid] ?: sid)
            .put("active_window_id", windows.firstOrNull()?.id)
            .put("windows", windowsJson)
    }

    private fun response(id: String, payload: JSONObject, seq: Long = 0) = JSONObject()
        .put("type", "response")
        .put("id", id)
        .put("seq", seq)
        .put("payload", payload)
        .toString()

    private fun sessionEvent(sid: String, type: String, payload: JSONObject) = JSONObject()
        .put("type", "event")
        .put(
            "payload",
            JSONObject().put("type", "session_event").put(
                "payload",
                JSONObject().put("session_id", sid).put(
                    "event",
                    JSONObject().put("type", type).put("payload", payload),
                ),
            ),
        )
        .toString()

    private fun error(id: String, code: String, status: Int, message: String) = JSONObject()
        .put("type", "response")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("status", status).put("message", message))
        .toString()

    override fun close() {
        server.shutdown()
    }
}
