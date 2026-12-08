package me.leaver.rexpocket.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ServerActionsTest {
    @Test
    fun parseKeymapSnapshotKeepsTitledLuaAndBlockActionsAndRequiredArgs() {
        val raw = JSONObject(
            """
            {
              "config": {
                "hash": "abc123",
                "instance_id": "inst-1"
              },
              "actions": [
                {
                  "name": "leaf_open",
                  "kind": "lua",
                  "title": "Leaf: Open Document…",
                  "description": "Browse recent and nearby documents.",
                  "category": "Leaf",
                  "keywords": "leaf pdf markdown",
                  "args": {
                    "type": "object",
                    "properties": { "target": { "type": "string" } }
                  }
                },
                {
                  "name": "leaf_review_plan",
                  "kind": "lua",
                  "title": "Leaf: Review Plan…",
                  "category": "Leaf",
                  "args": {
                    "type": "object",
                    "properties": { "target": { "type": "string", "description": "Path to plan.md" } },
                    "required": ["target"]
                  }
                },
                {
                  "name": "com.superlogical.terminal.reset",
                  "kind": "block",
                  "title": "Reset Terminal",
                  "category": "Pane"
                },
                {
                  "name": "com.superlogical.terminal.write",
                  "kind": "block",
                  "args": { "type": "object" }
                },
                {
                  "name": "pane.split",
                  "kind": "client",
                  "title": "Split Pane"
                },
                {
                  "name": "my_action",
                  "kind": "lua",
                  "title": "My Action"
                }
              ]
            }
            """.trimIndent(),
        )

        val snapshot = parseKeymapSnapshot(raw)
        assertEquals("abc123", snapshot.hash)
        assertEquals("inst-1", snapshot.instanceId)
        assertEquals(4, snapshot.actions.size)

        val open = snapshot.actions[0]
        assertEquals("leaf_open", open.name)
        assertEquals("Leaf", open.category)
        assertTrue(open.requiredArgs.isEmpty())

        val plan = snapshot.actions[1]
        assertEquals(1, plan.requiredArgs.size)
        assertEquals("target", plan.requiredArgs[0].name)
        assertEquals("Path to plan.md", plan.requiredArgs[0].description)

        val reset = snapshot.actions[2]
        assertEquals("com.superlogical.terminal.reset", reset.name)
        assertEquals(ServerActionKind.Block, reset.kind)
        assertEquals("Pane", reset.category)

        val defaultCat = snapshot.actions[3]
        assertEquals("Actions", defaultCat.category)
    }

    @Test
    fun parseServerPromptHandlesInputPickAndUnsupportedKinds() {
        val pick = parseServerPrompt(
            JSONObject(
                """
                {
                  "call_id": "call-1",
                  "action": "leaf_open",
                  "timeout_ms": 60000,
                  "prompt": {
                    "kind": "pick",
                    "title": "~/notes",
                    "placeholder": "Filter, or type a path or a link",
                    "allow_other": true,
                    "items": [
                      { "id": "dir:/tmp", "title": "tmp", "subtitle": "Folder", "icon": "folder" },
                      { "id": "open:/tmp/a.md", "title": "a.md", "detail": "2 KB", "icon": "document" }
                    ]
                  }
                }
                """.trimIndent(),
            ),
        )
        assertTrue(pick is ParsedPrompt.Supported)
        val p = (pick as ParsedPrompt.Supported).prompt
        assertEquals("call-1", p.callId)
        assertEquals("leaf_open", p.action)
        assertEquals(PromptKind.Pick, p.kind)
        assertTrue(p.allowOther)
        assertFalse(p.multiple)
        assertEquals(2, p.items.size)
        assertEquals("folder", p.items[0].icon)
        assertEquals("2 KB", p.items[1].detail)

        val input = parseServerPrompt(
            JSONObject(
                """
                {
                  "call_id": "call-2",
                  "prompt": {
                    "kind": "input",
                    "title": "New branch",
                    "value": "feature/",
                    "confirm": "Create"
                  }
                }
                """.trimIndent(),
            ),
        )
        assertTrue(input is ParsedPrompt.Supported)
        val i = (input as ParsedPrompt.Supported).prompt
        assertEquals(PromptKind.Input, i.kind)
        assertEquals("feature/", i.value)
        assertEquals("Create", i.confirm)

        val unsupported = parseServerPrompt(
            JSONObject("""{"call_id":"call-3","prompt":{"kind":"confirm","title":"Sure?"}}"""),
        )
        assertEquals(ParsedPrompt.Unsupported("call-3", "confirm"), unsupported)
    }

    @Test
    fun loadsKeymapRefreshesOnHashChangeRunsActionAndHandlesPrompts() = runBlocking {
        val helloSeen = CompletableDeferred<JSONObject>()
        val actionRequests = CopyOnWriteArrayList<JSONObject>()
        val replies = CopyOnWriteArrayList<JSONObject>()
        val keymapCalls = AtomicInteger(0)
        val currentHash = AtomicReference("hash-1")
        val currentActions = AtomicReference(
            JSONArray().put(
                JSONObject()
                    .put("name", "leaf_open")
                    .put("kind", "lua")
                    .put("title", "Leaf: Open Document…")
                    .put("category", "Leaf"),
            ),
        )
        val controlSocket = CompletableDeferred<WebSocket>()
        val seq = AtomicInteger(10)

        MockWebServer().use { server ->
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                    controlSocket.complete(webSocket)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = JSONObject(text)
                    if (msg.getString("type") == "hello") {
                        helloSeen.complete(msg)
                        webSocket.send(
                            JSONObject()
                                .put("type", "welcome")
                                .put("protocol", "rex.control.v1")
                                .put("api_revision", SERVER_ACTIONS_API_REVISION)
                                .put("limits", JSONObject().put("max_message_bytes", 1_048_576))
                                .put("client", JSONObject().put("id", "client:test"))
                                .toString(),
                        )
                        return
                    }
                    val id = msg.getString("id")
                    val method = msg.getString("method")
                    val payload = msg.optJSONObject("payload") ?: JSONObject()
                    val response = JSONObject().put("type", "response").put("id", id).put("seq", seq.get())
                    when (method) {
                        "session.bootstrap" -> {
                            response.put(
                                "payload",
                                JSONObject(
                                    """
                                    {
                                      "attach_all": { "sessions": [{ "session_id": "s1", "label": "work" }] },
                                      "selected_session": {
                                        "session": { "session_id": "s1", "label": "work" },
                                        "view": {
                                          "revision": 1,
                                          "session_id": "s1",
                                          "label": "work",
                                          "active_window_id": "w1",
                                          "windows": [{
                                            "window_id": "w1",
                                            "label": "shell",
                                            "focused_block_id": "b1",
                                            "layers": [{ "blocks": [{ "block_id": "b1", "label": "zsh" }] }]
                                          }]
                                        }
                                      }
                                    }
                                    """.trimIndent(),
                                ),
                            )
                        }
                        "client.keymap" -> {
                            keymapCalls.incrementAndGet()
                            response.put(
                                "payload",
                                JSONObject()
                                    .put("bindings", JSONArray())
                                    .put("diagnostics", JSONArray())
                                    .put("actions", currentActions.get())
                                    .put("config", JSONObject().put("hash", currentHash.get()).put("instance_id", "inst-1")),
                            )
                        }
                        "client.action" -> {
                            actionRequests += payload
                            response.put("payload", JSONObject().put("client_actions", JSONArray()))
                        }
                        "client.reply" -> {
                            replies += payload
                            response.put("payload", JSONObject())
                        }
                        else -> response.put("payload", JSONObject())
                    }
                    webSocket.send(response.toString())
                }
            }
            server.enqueue(MockResponse().withWebSocketUpgrade(listener).setHeader("Sec-WebSocket-Protocol", "rex.control.v1"))

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(Endpoint(server.hostName, server.port, plaintext = true))
            try {
                withTimeout(15_000) {
                    session.start(scope)
                    session.awaitReady()

                    val hello = helloSeen.await()
                    assertEquals(SERVER_ACTIONS_API_REVISION, hello.getInt("api_revision"))
                    assertEquals(0, hello.getInt("api_min_revision"))

                    // Initial keymap loads Leaf actions.
                    val initial = session.state.first { it.serverActions.isNotEmpty() }
                    assertEquals(listOf("leaf_open"), initial.serverActions.map { it.name })
                    assertEquals(1, keymapCalls.get())

                    // Same hash in keymap_changed skips redundant fetch; new hash reloads.
                    val ws = controlSocket.await()
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "keymap_changed")
                                    .put("payload", JSONObject().put("generation", 2).put("hash", "hash-1")),
                            )
                            .toString(),
                    )
                    currentHash.set("hash-2")
                    currentActions.set(
                        JSONArray()
                            .put(JSONObject().put("name", "leaf_open").put("kind", "lua").put("title", "Leaf: Open Document…").put("category", "Leaf"))
                            .put(JSONObject().put("name", "leaf_play").put("kind", "lua").put("title", "Leaf: Read Aloud / Pause").put("category", "Leaf")),
                    )
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "keymap_changed")
                                    .put("payload", JSONObject().put("generation", 3).put("hash", "hash-2")),
                            )
                            .toString(),
                    )
                    val reloaded = session.state.first { it.serverActions.size == 2 }
                    assertEquals(listOf("leaf_open", "leaf_play"), reloaded.serverActions.map { it.name })
                    assertEquals(2, keymapCalls.get())

                    // Running a Lua action sends session_id, block_id, origin=palette, and args.
                    session.runServerAction(reloaded.serverActions[0], mapOf("target" to "README.md"))
                    assertEquals(1, actionRequests.size)
                    val req = actionRequests[0]
                    assertEquals("leaf_open", req.getString("action"))
                    assertEquals("palette", req.getString("origin"))
                    assertEquals("s1", req.getString("session_id"))
                    assertEquals("b1", req.getString("block_id"))
                    assertEquals("README.md", req.getJSONObject("args").getString("target"))

                    // Server prompt requested -> user picks an item -> client.reply sent and prompt cleared.
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "client_prompt_requested")
                                    .put(
                                        "payload",
                                        JSONObject()
                                            .put("call_id", "prompt-1")
                                            .put("action", "leaf_agent")
                                            .put("timeout_ms", 60_000)
                                            .put(
                                                "prompt",
                                                JSONObject()
                                                    .put("kind", "pick")
                                                    .put("title", "Send questions to")
                                                    .put(
                                                        "items",
                                                        JSONArray().put(JSONObject().put("id", "claude").put("title", "Claude Code")),
                                                    ),
                                            ),
                                    ),
                            )
                            .toString(),
                    )
                    val prompted = session.state.first { it.pendingPrompt?.callId == "prompt-1" }
                    assertEquals("Send questions to", prompted.pendingPrompt?.title)

                    session.replyPrompt("prompt-1", PromptReply.Items(listOf("claude")))
                    assertNull(session.state.value.pendingPrompt)
                    assertEquals(1, replies.size)
                    assertEquals("prompt-1", replies[0].getString("call_id"))
                    assertEquals("claude", replies[0].getJSONObject("result").getJSONArray("ids").getString(0))

                    // Prompt ended by another device closes locally without replying.
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "client_prompt_requested")
                                    .put(
                                        "payload",
                                        JSONObject()
                                            .put("call_id", "prompt-2")
                                            .put("timeout_ms", 60_000)
                                            .put("prompt", JSONObject().put("kind", "input").put("title", "Name")),
                                    ),
                            )
                            .toString(),
                    )
                    session.state.first { it.pendingPrompt?.callId == "prompt-2" }
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "client_prompt_ended")
                                    .put("payload", JSONObject().put("call_id", "prompt-2").put("reason", "answered")),
                            )
                            .toString(),
                    )
                    session.state.first { it.pendingPrompt == null }
                    assertEquals(1, replies.size)

                    // Unsupported prompt kind replies not_supported automatically.
                    ws.send(
                        JSONObject()
                            .put("type", "event")
                            .put("seq", seq.incrementAndGet())
                            .put(
                                "payload",
                                JSONObject()
                                    .put("type", "client_prompt_requested")
                                    .put(
                                        "payload",
                                        JSONObject()
                                            .put("call_id", "prompt-3")
                                            .put("timeout_ms", 60_000)
                                            .put("prompt", JSONObject().put("kind", "future_widget").put("title", "Future")),
                                    ),
                            )
                            .toString(),
                    )
                    while (replies.size < 2) kotlinx.coroutines.delay(20)
                    assertEquals("prompt-3", replies[1].getString("call_id"))
                    assertEquals("not_supported", replies[1].getJSONObject("error").getString("code"))
                    assertNull(session.state.value.pendingPrompt)
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun olderServerBelowApiRevision17SkipsKeymapFetch() = runBlocking {
        val keymapCalls = AtomicInteger(0)
        MockWebServer().use { server ->
            val listener = object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = JSONObject(text)
                    if (msg.getString("type") == "hello") {
                        webSocket.send(
                            JSONObject()
                                .put("type", "welcome")
                                .put("protocol", "rex.control.v1")
                                .put("api_revision", 11)
                                .put("limits", JSONObject().put("max_message_bytes", 1_048_576))
                                .put("client", JSONObject().put("id", "client:old"))
                                .toString(),
                        )
                        return
                    }
                    val id = msg.getString("id")
                    val method = msg.getString("method")
                    if (method == "client.keymap") keymapCalls.incrementAndGet()
                    val response = JSONObject().put("type", "response").put("id", id).put("seq", 1)
                    if (method == "session.bootstrap") {
                        response.put("payload", JSONObject("""{"attach_all":{"sessions":[]}}"""))
                    } else {
                        response.put("payload", JSONObject())
                    }
                    webSocket.send(response.toString())
                }
            }
            server.enqueue(MockResponse().withWebSocketUpgrade(listener).setHeader("Sec-WebSocket-Protocol", "rex.control.v1"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(Endpoint(server.hostName, server.port, plaintext = true))
            try {
                withTimeout(10_000) {
                    session.start(scope)
                    session.awaitReady()
                    kotlinx.coroutines.delay(150)
                    assertEquals(Phase.Live, session.state.value.phase)
                    assertEquals(0, keymapCalls.get())
                    assertTrue(session.state.value.serverActions.isEmpty())
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun serverActionSpawningSplitSwitchesPhonePlaceToNewPane() = runBlocking {
        val viewRevision = AtomicInteger(1)
        val hasLeafSplit = AtomicInteger(0)
        val seq = AtomicInteger(10)

        fun buildView(): JSONObject {
            val blocks = JSONArray().put(JSONObject().put("block_id", "b1").put("label", "agent"))
            var focused = "b1"
            if (hasLeafSplit.get() > 0) {
                blocks.put(JSONObject().put("block_id", "b2").put("label", "README.md"))
                focused = "b2"
            }
            return JSONObject()
                .put("revision", viewRevision.get())
                .put("session_id", "s1")
                .put("label", "work")
                .put("active_window_id", "w1")
                .put(
                    "windows",
                    JSONArray().put(
                        JSONObject()
                            .put("window_id", "w1")
                            .put("label", "shell")
                            .put("focused_block_id", focused)
                            .put("layers", JSONArray().put(JSONObject().put("blocks", blocks))),
                    ),
                )
        }

        MockWebServer().use { server ->
            val listener = object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = JSONObject(text)
                    if (msg.getString("type") == "hello") {
                        webSocket.send(
                            JSONObject()
                                .put("type", "welcome")
                                .put("protocol", "rex.control.v1")
                                .put("api_revision", SERVER_ACTIONS_API_REVISION)
                                .put("limits", JSONObject().put("max_message_bytes", 1_048_576))
                                .put("client", JSONObject().put("id", "client:test"))
                                .toString(),
                        )
                        return
                    }
                    val id = msg.getString("id")
                    val method = msg.getString("method")
                    val response = JSONObject().put("type", "response").put("id", id).put("seq", seq.get())
                    when (method) {
                        "session.bootstrap" -> {
                            response.put(
                                "payload",
                                JSONObject()
                                    .put("attach_all", JSONObject().put("sessions", JSONArray().put(JSONObject().put("session_id", "s1").put("label", "work"))))
                                    .put(
                                        "selected_session",
                                        JSONObject()
                                            .put("session", JSONObject().put("session_id", "s1").put("label", "work"))
                                            .put("view", buildView()),
                                    ),
                            )
                        }
                        "session.view" -> response.put("payload", buildView())
                        "client.keymap" -> {
                            response.put(
                                "payload",
                                JSONObject()
                                    .put("bindings", JSONArray())
                                    .put("diagnostics", JSONArray())
                                    .put(
                                        "actions",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("name", "leaf_open")
                                                .put("kind", "lua")
                                                .put("title", "Leaf: Open Document…")
                                                .put("category", "Leaf"),
                                        ),
                                    )
                                    .put("config", JSONObject().put("hash", "h1").put("instance_id", "i1")),
                            )
                        }
                        "client.action" -> {
                            response.put("payload", JSONObject().put("client_actions", JSONArray()))
                            webSocket.send(response.toString())
                            // Simulate detached `leaf rex place` opening a split shortly after client.action returns.
                            hasLeafSplit.set(1)
                            val rev = viewRevision.incrementAndGet()
                            webSocket.send(
                                JSONObject()
                                    .put("type", "event")
                                    .put("seq", seq.incrementAndGet())
                                    .put(
                                        "payload",
                                        JSONObject()
                                            .put("type", "session_event")
                                            .put(
                                                "payload",
                                                JSONObject()
                                                    .put("session_id", "s1")
                                                    .put(
                                                        "event",
                                                        JSONObject()
                                                            .put("type", "session_view_changed")
                                                            .put("payload", JSONObject().put("revision", rev)),
                                                    ),
                                            ),
                                    )
                                    .toString(),
                            )
                            return
                        }
                        else -> response.put("payload", JSONObject())
                    }
                    webSocket.send(response.toString())
                }
            }
            server.enqueue(MockResponse().withWebSocketUpgrade(listener).setHeader("Sec-WebSocket-Protocol", "rex.control.v1"))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(Endpoint(server.hostName, server.port, plaintext = true))
            try {
                withTimeout(10_000) {
                    session.start(scope)
                    session.awaitReady()
                    // Pin phone's place to b1 before invoking Leaf, as happens during normal use.
                    session.focusBlock("b1")
                    val actions = session.state.first { it.serverActions.isNotEmpty() }.serverActions
                    session.runServerAction(actions.first(), mapOf("target" to "README.md"))
                    val switched = session.state.first { it.view?.focusedBlock()?.id == "b2" }
                    assertEquals("b2", switched.view?.focusedBlock()?.id)
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }
}
