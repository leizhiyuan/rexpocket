package me.leaver.rexpocket.core

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A Rex server for tests, speaking the protocol the app speaks: the control connection on
 * `/api/control` (hello and welcome, requests and responses, events) and terminal streams on
 * `/api/data` (HELLO with a ticket or RESUME, WELCOME, a `GHOSTSNP` snapshot, then output).
 *
 * What it sends and what it does follow a real Rex, 0.1.0-preview.22 (API revision 19, spoken to at
 * the app's revision 7), as recorded in docs/design/rex-parity.md, "Real Rex". [RexShapeTest] runs
 * one script against this and against the shapes recorded from that Rex, so the two cannot drift
 * apart unnoticed. In short:
 *
 * - A client is its connection's, with an id. A connection that drops without a close frame leaves
 *   the client waiting: its panes pass at once to the next client in line (`block_owner_changed`,
 *   reason `lost`), and a hello with its reconnect token resumes it - the same id, `resumed: true`,
 *   still attached, and its panes back (reason `restore`) unless their owner changed again since. A close frame ends the client:
 *   its panes go (reason `disconnect`) and its streams close with 1001 `data provider canceled`.
 * - `session.attach` and `session.bootstrap` attach; after `session.bootstrap` the connection may
 *   call methods on any session, but a ticket and owning need the session attached. Unattached, a
 *   call is `conflict` "stream is not attached to session …"; owning is `bad_request` "the caller
 *   must be a client attached to the session".
 * - Events go to the clients that may see them: a session's to the clients attached to it and to
 *   those that bootstrapped with `event_scope` `all` (block events too) or `session` (no block
 *   events of sessions not attached). Each carries a `seq`, one up per connection; a response's
 *   `seq` is the last event queued for it before the request. A change's events come before the
 *   answer to the call that made it.
 * - `session.create`'s first panes have no owner; a pane made by `session.new_window` or
 *   `session.new_split` belongs to the client that made it (reason `create`) when that client is
 *   attached; one made by a client that only bootstrapped has no owner (`block_created`, no
 *   `block_owner_changed`), so the home can add a tab without resizing anything. An owner change is
 *   `block_owner_changed` with `owner` (left out when none), `previous` and `reason`, then
 *   `session_view_changed`. Disowning a pane someone else holds changes nothing.
 * - A gone pane: `block not found: <id>` (`not_found`) for its methods, `block.close` and
 *   `data.connect`; `block <id> is not in the session` (`bad_request`) for own and disown, which is
 *   [paneRefusal]; a gone tab is `window <id> not found`.
 * - Closing a tab: `window_closed`, `active_window_changed` (when it was the active one),
 *   `session_view_changed`, then `block_closed` for each of its panes. Closing a pane: `block_closed`,
 *   then, when it was its tab's last, `window_closed` and `active_window_changed`, then
 *   `session_view_changed`. A session with no tabs stays, with no `windows` in its view; only
 *   `session.destroy` ends it: each pane's `block_closed` and `session_view_changed`, then
 *   `session_destroyed`.
 * - A closed pane's streams close with 4000 `block closed`; a HELLO for it is refused with 0x03. A
 *   second stream of the same pane for the same client is refused with 0x02 and closed with 1008.
 * - Program status ([report]): `program_status_changed` with `id` ("" for the root record, whose
 *   record has no `id`), `record` (with `updated_at`, and `effective_app` when there is an app) and
 *   `reason` `report`; `program_status_removed` with `ids` and `reason`. A program exiting ([exit])
 *   drops its working and blocked records (reason `child_exited`), sends `child_exited`, and closes
 *   its pane. A program's failure is only `child_exited`: Rex makes no status record of it.
 *
 * Any client - the phone under test or a [Desk] - changes it through the protocol, so a scenario
 * written against this runs unchanged against a real Rex. [refuse] makes one method fail, for the
 * errors that must still be shown.
 */
class ScriptedRex(
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Block events only to the clients attached to their session, whatever the `event_scope`: what
     * the phone met on a person's Mac, where a tab never opened on the phone never reported its
     * status. A Linux Rex (preview.22) sends them to an `all` scope as its guide says, the default here.
     */
    private val blockEventsOnlyWhenAttached: Boolean = false,
) : AutoCloseable {
    private class Tab(val id: String, var label: String, val blocks: MutableList<String>, var focused: String?)

    private class Session(val id: String, var label: String, val tabs: MutableList<Tab>, var revision: Long = 1) {
        var activeTab: String? = null
        fun tabOf(block: String) = tabs.firstOrNull { block in it.blocks }
        fun blocks() = tabs.flatMap { it.blocks }
    }

    private class Client(val id: String) {
        @Volatile var socket: WebSocket? = null

        /** The sessions this client joined with `session.attach` or `session.bootstrap`; it stays in each. */
        val attached: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** `all` or `session` after `session.bootstrap` or `session.attach_all`: it may call methods on any session. */
        @Volatile var scope: String? = null

        /**
         * The panes it held when its connection dropped, with who had each after (null: nobody),
         * given back on a resume. A plain map, which takes a null; it is used under the Rex's lock.
         */
        val lost: MutableMap<String, String?> = HashMap()

        val seq = AtomicLong()

        /** What it said about itself in its hello (`client`: kind, platform, name, version). */
        @Volatile var info: JSONObject? = null

        /** The API revision its hello asked for, as far as this Rex goes. */
        @Volatile var apiRevision: Int = 0

        /** Actions declared by this connection's latest non-empty client.keymap request. */
        @Volatile var actions: JSONArray? = null
    }

    private class Stream(val client: String, val block: String, val token: ByteString, val nonce: Long) {
        @Volatile var socket: WebSocket? = null

        /** Stream bytes sent so far: a RESUME must count exactly these, as Rex holds it to. */
        @Volatile var sent = 0L

        fun send(bytes: ByteArray) {
            sent += bytes.size
            socket?.send(bytes.toByteString())
        }
    }

    private val ids = AtomicLong()

    /** Blocks that are not shells, by their flavor (`com.superlogical.tunnel.listen`). */
    private val flavors = ConcurrentHashMap<String, String>()
    private val sessions = LinkedHashMap<String, Session>()
    private val owners = HashMap<String, String>()

    /** Who claimed each pane, oldest first, with how: `take`, `request`, or `create` for its maker. */
    private val claims = HashMap<String, MutableList<Pair<String, String>>>()
    private val clients = ConcurrentHashMap<WebSocket, Client>()
    private val tokens = ConcurrentHashMap<String, Client>()
    private val tickets = ConcurrentHashMap<String, Triple<String, String, String>>()
    private val streams = CopyOnWriteArrayList<Stream>()
    private val refusals = ConcurrentHashMap<String, String>()
    private val holds = ConcurrentHashMap<String, CountDownLatch>()
    private val slows = ConcurrentHashMap<String, Long>()
    private val statuses = HashMap<String, LinkedHashMap<String, JSONObject>>()
    private val screens = HashMap<String, StringBuilder>()
    private val copies = HashMap<String, Pair<Long, String>>()
    private val blobs = HashMap<Long, String>()
    private val blobIds = java.util.concurrent.atomic.AtomicLong()

    /** Rex's host list (`hosts.list`, `hosts.put`, `hosts.remove`), by id, sorted by label. */
    private val hostList = LinkedHashMap<String, JSONObject>()

    /**
     * Puts a host on the list as `hosts.put` does, for a test that wants Rex to have hosts: [label],
     * reached at each of [endpoints] in turn. Every client hears `hosts_changed`.
     */
    fun putHost(label: String, vararg endpoints: String, id: String = "host:" + java.util.UUID.randomUUID()) {
        synchronized(this) { storeHost(JSONObject().put("id", id).put("label", label).put("endpoints", JSONArray(endpoints.toList()))) }
    }

    private fun hostsHash(): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(hostList.values.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) }

    private fun hostsChanged() = announce(
        Outgoing(null, block = false, JSONObject().put("type", "hosts_changed").put("payload", JSONObject().put("hash", hostsHash())), everyone = true),
    )

    private fun storeHost(given: JSONObject): JSONObject {
        val label = given.optString("label")
        if (label.isBlank() || label != label.trim() || label.length > 64) throw Refused("bad_request", 400, "host.label is not valid")
        val endpoints = given.optJSONArray("endpoints")
        if (endpoints == null || endpoints.length() == 0) throw Refused("bad_request", 400, "host.endpoints needs at least one endpoint")
        val id = given.optString("id").ifEmpty { "host:" + java.util.UUID.randomUUID() }
        hostList.values.firstOrNull { it.optString("id") != id && it.optString("label").equals(label, ignoreCase = true) }?.let {
            throw Refused("conflict", 409, "the label \"$label\" is already used by another host")
        }
        val host = JSONObject(given.toString()).put("id", id).put("updated_at", Instant.ofEpochMilli(clock()).toString())
        host.remove("source")
        hostList[id] = host
        val sorted = hostList.values.sortedWith(compareBy<JSONObject>({ it.optString("label").lowercase() }, { it.optString("id") }))
        hostList.clear()
        sorted.forEach { hostList[it.getString("id")] = it }
        hostsChanged()
        return host
    }

    /** A file Rex received with the native upload, for the pane named when it began. */
    class Upload(val block: String, val name: String, val bytes: ByteArray)

    /** Every finished upload, in order. */
    val uploads = CopyOnWriteArrayList<Upload>()

    /** Every `paste` block event, as pane to text, in order. */
    val pastes = CopyOnWriteArrayList<Pair<String, String>>()
    private val uploadTickets = ConcurrentHashMap<String, Pair<String, String>>()
    private val uploading = ConcurrentHashMap<WebSocket, Triple<String, String, java.io.ByteArrayOutputStream>>()
    private val downloadTickets = ConcurrentHashMap<String, java.io.File>()

    /**
     * False for a Rex whose panes send no picture: a stream opens and is welcomed, then stays
     * quiet. For the app's screen tests on the JVM, where libghostty is not there to draw one.
     */
    @Volatile var pictures: Boolean = true

    /** What a stream opens with when [pictures] is on: a stand-in by default, or a real Rex's snapshot. */
    @Volatile var snapshot: ByteArray = SNAPSHOT

    /** Every request that reached this Rex, as `method block-or-session`, in order. */
    val calls = CopyOnWriteArrayList<String>()

    /** Client replies observed on their receiving connection, including declined unsolicited calls. */
    val clientReplies = CopyOnWriteArrayList<JSONObject>()

    /** A server-originated client event, for the live connection's capability-boundary tests. */
    fun clientEvent(clientId: String, type: String, payload: JSONObject) {
        val client = clients.values.first { it.id == clientId }
        synchronized(client) {
            check(client.socket!!.send(
                JSONObject().put("type", "event").put("seq", client.seq.incrementAndGet())
                    .put("payload", JSONObject().put("type", type).put("payload", payload)).toString(),
            ))
        }
    }

    /**
     * What reached each pane as input, in order: `paste <block> <text>`, `key <block> <mods>+<key>`
     * (`+enter` with no modifiers).
     */
    val inputs = CopyOnWriteArrayList<String>()

    /** A pane's pty size as the phone set it with `com.superlogical.terminal.resize`. */
    data class PaneSize(val block: String, val columns: Int, val rows: Int)

    /** Every size the phone set, in order: what the program in the pane is told its window is. */
    val sizes = CopyOnWriteArrayList<PaneSize>()

    /** The block of each tab's layout, as `session.create` and `session.new_window` asked for it, in order. */
    val layouts = CopyOnWriteArrayList<JSONObject>()

    /**
     * A configuration file's action (`rex.action`), as `client.keymap` lists it: [prompt], when
     * given, is the question it asks (`rex.ui`), and [result] makes what it returns from the
     * answer (`{text}`, `{ids}`, `{cancelled}`; `{why: "unsupported"}` for a connection below
     * revision 17, which Rex sends no question) and the action's context.
     */
    class ScriptedAction(
        val name: String,
        val title: String,
        val category: String? = null,
        val description: String? = null,
        val args: JSONObject? = null,
        val prompt: JSONObject? = null,
        val result: (answer: JSONObject?, ctx: JSONObject) -> JSONObject? = { _, ctx -> ctx },
    )

    val luaActions = CopyOnWriteArrayList<ScriptedAction>()

    /** Each `client.action` run: `name session block origin`. */
    val actionRuns = CopyOnWriteArrayList<String>()

    private val questions = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<JSONObject>>()
    private val performances = ConcurrentHashMap<String, Pair<Client, java.util.concurrent.CompletableFuture<JSONObject>>>()

    /** A perform waits off the socket thread, so the receiving client can answer on that socket. */
    private fun runPerform(requester: Client, id: String, payload: JSONObject): JSONObject {
        val reply = JSONObject().put("type", "response").put("id", id).put("seq", requester.seq.get())
        try {
            val target = clients.values.firstOrNull { it.id == payload.optString("client_id") }
                ?: throw Refused("not_found", 404, "client not found")
            synchronized(target) {
                val action = payload.optString("action")
                val actions = target.actions
                if (actions != null && (0 until actions.length()).none { actions.getJSONObject(it).optString("name") == action }) {
                    throw Refused("not_supported", 400, "client does not offer $action")
                }
                val call = next("call")
                val waiter = java.util.concurrent.CompletableFuture<JSONObject>()
                performances[call] = target to waiter
                val args = JSONObject(payload.toString()).put("call_id", call)
                    .put("origin", payload.optString("origin").ifEmpty { "api" })
                    .put("requester", JSONObject().put("client_id", requester.id))
                args.remove("client_id")
                args.remove("timeout_ms")
                val event = JSONObject().put("type", "client_perform_requested").put("payload", args)
                try {
                    target.socket?.send(JSONObject().put("type", "event").put("seq", target.seq.incrementAndGet()).put("payload", event).toString())
                    val result = waiter.get(payload.optLong("timeout_ms", 10_000).coerceIn(0, 30_000), TimeUnit.MILLISECONDS)
                    if (result.has("error")) reply.put("error", result.getJSONObject("error"))
                    else reply.put("payload", JSONObject().put("performed_by", target.id).apply {
                        if (!result.isNull("result")) put("result", result.get("result"))
                    })
                } catch (_: java.util.concurrent.TimeoutException) {
                    throw Refused("timeout", 408, "client did not answer")
                } finally {
                    performances.remove(call)
                }
            }
        } catch (e: Refused) {
            reply.put("error", JSONObject().put("code", e.code).put("status", e.status).put("message", e.message))
        }
        return reply
    }

    /** Runs [payload]'s action for [client] off the socket's thread, and gives its response. */
    private fun runAction(client: Client, id: String, payload: JSONObject): JSONObject {
        val reply = JSONObject().put("type", "response").put("id", id).put("seq", client.seq.get())
        val name = payload.optString("action")
        val action = luaActions.firstOrNull { it.name == name }
        if (action == null) {
            return reply.put("error", JSONObject().put("code", "not_found").put("status", 404).put("message", "the configuration file defines no action \"$name\""))
        }
        val ctx = JSONObject().put("origin", payload.optString("origin").ifEmpty { "api" })
        payload.optString("session_id").takeIf { it.isNotEmpty() }?.let { sid ->
            if (synchronized(this) { client.scope == null && sid !in client.attached }) {
                return reply.put("error", JSONObject().put("code", "conflict").put("status", 409).put("message", "stream is not attached to session $sid"))
            }
            ctx.put("session", sid)
            ctx.put("block", payload.optString("block_id").ifEmpty { synchronized(this) { sessions[sid]?.tabs?.firstOrNull()?.blocks?.firstOrNull() } })
        }
        actionRuns += listOf(name, ctx.optString("session"), ctx.optString("block"), ctx.optString("origin")).joinToString(" ")
        var answer: JSONObject? = null
        if (action.prompt != null) {
            answer = if (client.apiRevision < 17) {
                JSONObject().put("why", "unsupported")
            } else {
                val call = next("call")
                val waiter = java.util.concurrent.CompletableFuture<JSONObject>()
                questions[call] = waiter
                val event = JSONObject().put("type", "client_prompt_requested").put(
                    "payload",
                    JSONObject().put("call_id", call).put("action", name).put("prompt", action.prompt).put("timeout_ms", 20_000),
                )
                client.socket?.send(JSONObject().put("type", "event").put("seq", client.seq.incrementAndGet()).put("payload", event).toString())
                try {
                    waiter.get(20, TimeUnit.SECONDS)
                } catch (e: java.util.concurrent.TimeoutException) {
                    questions.remove(call)
                    client.socket?.send(
                        JSONObject().put("type", "event").put("seq", client.seq.incrementAndGet()).put(
                            "payload",
                            JSONObject().put("type", "client_prompt_ended").put("payload", JSONObject().put("call_id", call).put("reason", "timeout")),
                        ).toString(),
                    )
                    JSONObject().put("why", "timeout")
                }
            }
        }
        val out = JSONObject().put("client_actions", JSONArray())
        action.result(answer, ctx)?.let { out.put("result", it) }
        return reply.put("payload", out)
    }

    /** What Rex says when own or disown names a pane that is not in the session (`bad_request`). */
    fun paneRefusal(block: String) = "block $block is not in the session"

    /** What Rex says when a pane's own method, `block.close` or `data.connect` names a pane that is gone (`not_found`). */
    fun goneRefusal(block: String) = "block not found: $block"

    private val server = MockWebServer()
    val endpoint: Endpoint

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/control" -> MockResponse().withWebSocketUpgrade(control())
                "/api/data" -> MockResponse()
                    .setHeader("Sec-WebSocket-Protocol", request.getHeader("Sec-WebSocket-Protocol") ?: TerminalStream.PROTOCOL)
                    .withWebSocketUpgrade(data())
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        endpoint = Endpoint("127.0.0.1", server.port, plaintext = true)
    }

    /** Makes [method] fail with [message] until [allow]; Rex refusing a pane that is still there. */
    fun refuse(method: String, message: String = "the terminal is busy") {
        refusals[method] = message
    }

    fun allow(method: String) {
        refusals.remove(method)
    }

    /**
     * Keeps every [method] call waiting for its answer until [release]: a slow network, so a test
     * can act while the connection is still on its way.
     */
    fun hold(method: String) {
        holds.putIfAbsent(method, CountDownLatch(1))
    }

    fun release(method: String) {
        holds.remove(method)?.countDown()
    }

    /**
     * Answers every [method] call [ms] late, while the rest of the connection carries on: a slow
     * but working network (a relayed tailnet path with a pane's snapshot in front of the answer),
     * not one that went quiet. [fast] ends it.
     */
    fun slow(method: String, ms: Long) {
        slows[method] = ms
    }

    fun fast(method: String) {
        slows.remove(method)
    }

    /**
     * [clientId]'s network goes away: its control connection and streams drop without a close frame.
     * Rex keeps the client for a resume with its reconnect token.
     */
    fun drop(clientId: String) {
        clients.filterValues { it.id == clientId }.keys.forEach { runCatching { it.cancel() } }
        streams.filter { it.client == clientId }.forEach { s -> s.socket?.let { runCatching { it.cancel() } } }
    }

    /**
     * The program in [block] reports [state] (`working`, `blocked`, `error`, `done`, `idle`) for
     * record [id] ("" is the root record), as a Rex-aware program does with OSC 7501: its record is
     * what `program_status` answers from now on, and every client that may see it is told with a
     * `program_status_changed` block event. Null [state] is the program clearing the record (and the
     * records under it), told with `program_status_removed`, reason `clear`. [quiet] changes what
     * `program_status` answers without telling anyone: an event a client missed, as one does while
     * it reconnects.
     */
    fun report(
        block: String,
        state: String?,
        kind: String? = null,
        msg: String? = null,
        app: String? = null,
        title: String? = null,
        id: String = ROOT,
        quiet: Boolean = false,
    ) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            val records = statuses.getOrPut(block) { LinkedHashMap() }
            if (state == null) {
                val gone = records.keys.filter { id == ROOT || it == id || it.startsWith("$id/") }
                if (gone.isEmpty()) return
                gone.forEach(records::remove)
                if (quiet) return
                blockEvent(session.id, block, "program_status_removed", JSONObject().put("ids", JSONArray(gone)).put("reason", "clear"))
                return
            }
            val record = JSONObject()
            if (id != ROOT) record.put("id", id)
            record.put("state", state)
            kind?.let { record.put("kind", it) }
            app?.let { record.put("app", it) }
            (app ?: inheritedApp(records, id))?.let { record.put("effective_app", it) }
            title?.let { record.put("title", it) }
            msg?.let { record.put("msg", it) }
            record.put("updated_at", Instant.ofEpochMilli(clock()).toString())
            record.put("owner", JSONObject().put("pid", 4242).put("name", "bash"))
            records[id] = record
            if (quiet) return
            blockEvent(session.id, block, "program_status_changed", JSONObject().put("id", id).put("record", record).put("reason", "report"))
        }
    }

    /** Titles programs set (OSC 0/2), by pane, with the process that set each; `title` answers them. */
    private val titles = ConcurrentHashMap<String, Pair<String, String>>()

    /** The program [owner] in [block] sets the title [title]: `title_changed` with the title and its owner. */
    fun setTitle(block: String, title: String, owner: String = "omp") {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            titles[block] = title to owner
            blockEvent(session.id, block, "title_changed", JSONObject().put("title", title).put("owner", JSONObject().put("pid", 4343).put("name", owner)))
        }
    }

    /**
     * The program in [block] exits with [code]: its working and blocked records go (reason
     * `child_exited`), `child_exited` is told, and the pane closes, as a shell pane does by default
     * when its program ends. A failure leaves no status record behind: only `child_exited` says it.
     */
    /**
     * Rex drops exactly the records [ids] of [block] on its own ("" is the root record), as it does
     * with a program's working and blocked records when the program exits or the shell prompts
     * again (docs:program-status, Lifetime): `program_status_removed` with those ids and [reason].
     */
    fun dropRecords(block: String, ids: List<String>, reason: String = "prompt") {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            val records = statuses[block] ?: return
            val gone = ids.filter { it in records }
            if (gone.isEmpty()) return
            gone.forEach(records::remove)
            blockEvent(session.id, block, "program_status_removed", JSONObject().put("ids", JSONArray(gone)).put("reason", reason))
        }
    }

    fun exit(block: String, code: Int) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            val records = statuses[block]
            val gone = records?.filterValues { it.optString("state") in setOf("working", "blocked") }?.keys?.toList().orEmpty()
            if (gone.isNotEmpty()) {
                gone.forEach { records!!.remove(it) }
                blockEvent(session.id, block, "program_status_removed", JSONObject().put("ids", JSONArray(gone)).put("reason", "child_exited"))
            }
            val exited = JSONObject().put("exit_code", code)
            if (code != 0) exited.put("error", "exit status $code")
            blockEvent(session.id, block, "child_exited", exited)
            closeBlock(session, block)
        }
    }

    /**
     * The program in [block] copies [text] with OSC 52: Rex keeps the copy for `clipboard_read` and
     * tells every client that may see the pane with `clipboard_written`, the text in it unless
     * [inline] is false (Rex leaves out a copy too large for an event).
     */
    fun copy(block: String, text: String, inline: Boolean = true) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            val id = blobIds.incrementAndGet()
            copies[block] = id to text
            val event = JSONObject().put("id", id)
            if (text.isNotEmpty()) {
                event.put("bytes", text.toByteArray().size)
                if (inline) event.put("text", text)
            }
            blockEvent(session.id, block, "clipboard_written", event)
        }
    }

    /** The program in [block] rings the bell (BEL): `bell`, with an empty payload, as Rex sends it. */
    fun bell(block: String) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            blockEvent(session.id, block, "bell", JSONObject())
        }
    }

    /**
     * The program in [block] asks for a desktop notification: OSC 777 `notify` with a [title], or
     * OSC 9 with a body only, whose title Rex sends as "".
     */
    fun notify(block: String, title: String, body: String) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            blockEvent(session.id, block, "desktop_notification", JSONObject().put("title", title).put("body", body))
        }
    }

    /**
     * The program in [block] reports progress with OSC 9;4 [state] (0 removes, 1 sets [value], 2
     * error, 3 indeterminate, 4 paused), which Rex forwards as `progress_report` with its own word for
     * the state and the value, left out when the program gave none.
     */
    fun progress(block: String, state: Int, value: Int? = null) {
        synchronized(this) {
            val session = sessions.values.firstOrNull { it.tabOf(block) != null } ?: return
            val payload = JSONObject().put("state", rexProgressState(state))
            if (value != null && state != 0) payload.put("progress", value)
            blockEvent(session.id, block, "progress_report", payload)
        }
    }

    /** The program in [block] prints [text]: it is on the pane's screen, for `format`. */
    fun print(block: String, text: String) {
        synchronized(this) { screens.getOrPut(block) { StringBuilder() }.append(text) }
    }

    /** The program in [block] writes [bytes]: sent on each open stream of the pane, as its output. */
    fun output(block: String, bytes: ByteArray) {
        streams.filter { it.block == block && it.socket != null }.forEach { it.send(bytes) }
    }

    /** What [block] shows, as Rex's `format` gives it as text: what was written to it, which a shell echoes. */
    fun screenOf(block: String): String = synchronized(this) { screens[block]?.toString().orEmpty() }

    /** The client that holds [block], as Rex has it. */
    fun ownerOf(block: String): String? = synchronized(this) { owners[block] }

    /** RESUMEs refused because they counted other than the bytes sent. */
    val resumesRefused = AtomicInteger()

    /** Data connections opened, whether or not a HELLO or RESUME followed. */
    val dataSocketsOpened = AtomicInteger()

    /**
     * Rex ends [block]'s streams with 1013 `data reconnect required`: more output piled up while
     * their client was away than it could keep, so each must start over with a new ticket.
     */
    fun requireReconnect(block: String) {
        streams.filter { it.block == block }.forEach { stream ->
            streams -= stream
            stream.socket?.close(1013, "data reconnect required")
        }
    }

    /** Streams open for [block] now. */
    fun openStreams(block: String): Int = streams.count { it.block == block && it.socket != null }

    /** An id the way Rex writes them: `kind:` and a UUID that is new every time. */
    private fun next(kind: String): String {
        val n = ids.incrementAndGet()
        return "$kind:%08x-0000-7000-8000-%012x".format(n shr 32, n)
    }

    private fun inheritedApp(records: Map<String, JSONObject>, id: String): String? {
        var parent = id
        while (parent.isNotEmpty()) {
            parent = parent.substringBeforeLast('/', "")
            records[parent]?.optString("app")?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    // ---- what the server does -------------------------------------------------------------

    private fun view(s: Session): JSONObject {
        val v = JSONObject().put("revision", s.revision).put("session_id", s.id).put("label", s.label)
        if (s.tabs.isEmpty()) return v
        return v.put("active_window_id", s.activeTab ?: s.tabs.first().id).put(
            "windows",
            JSONArray().apply {
                for (tab in s.tabs) {
                    put(
                        JSONObject()
                            .put("window_id", tab.id)
                            .put("label", tab.label)
                            .put("focused_block_id", tab.focused ?: tab.blocks.firstOrNull())
                            .put(
                                "layers",
                                JSONArray().put(
                                    JSONObject().put("layer_id", "layer:" + tab.id.substringAfter(':')).put("kind", "tiled").put(
                                        "blocks",
                                        JSONArray().apply {
                                            tab.blocks.forEach { b ->
                                                val flavor = flavors[b] ?: TERMINAL_FLAVOR
                                                val block = JSONObject()
                                                    .put("block_id", b)
                                                    .put("label", flavor.substringAfterLast('.'))
                                                    .put("creator_name", flavor.substringBeforeLast('.'))
                                                    .put("flavor", flavor)
                                                owners[b]?.let { block.put("owner", it) }
                                                put(block)
                                            }
                                        },
                                    ),
                                ),
                            ),
                    )
                }
            },
        )
    }

    private fun list(): JSONArray = JSONArray().apply {
        sessions.values.forEach { put(JSONObject().put("session_id", it.id).put("label", it.label)) }
    }

    private class Refused(val code: String, val status: Int, message: String) : Exception(message)

    /** Who may see an event: a session's, or one about the whole server. */
    private class Outgoing(val session: String?, val block: Boolean, val event: JSONObject, val everyone: Boolean = false)

    /** The events an answer causes, sent after it. */
    private val pending = ThreadLocal<MutableList<Outgoing>>()

    private fun announce(out: Outgoing) {
        pending.get()?.add(out) ?: broadcast(out)
    }

    private fun sessionEvent(sid: String, type: String, payload: JSONObject = JSONObject()) = announce(
        Outgoing(
            sid,
            block = type == "block_event",
            event = JSONObject().put("type", "session_event").put(
                "payload",
                JSONObject().put("session_id", sid).put("event", JSONObject().put("type", type).put("payload", payload)),
            ),
        ),
    )

    private fun blockEvent(sid: String, block: String, name: String, payload: JSONObject) = sessionEvent(
        sid,
        "block_event",
        JSONObject().put("block_id", block).put("creator_name", "com.superlogical.terminal").put("name", name).put("payload", payload),
    )

    private fun changed(s: Session) {
        s.revision++
        sessionEvent(s.id, "session_view_changed", JSONObject().put("revision", s.revision))
    }

    private fun mayHear(client: Client, out: Outgoing): Boolean {
        if (out.everyone) return true
        val sid = out.session ?: return client.scope != null
        if (sid in client.attached) return true
        return when (client.scope) {
            "all" -> !(out.block && blockEventsOnlyWhenAttached)
            "session" -> !out.block
            else -> false
        }
    }

    private fun broadcast(out: Outgoing) {
        clients.forEach { (socket, client) ->
            if (!mayHear(client, out)) return@forEach
            val text = JSONObject().put("type", "event").put("seq", client.seq.incrementAndGet()).put("payload", out.event).toString()
            socket.send(text)
        }
    }

    private fun session(payload: JSONObject): Session =
        sessions[payload.optString("session_id")] ?: throw Refused("session_not_found", 404, "session not found")

    /** A session this connection may use: attached, or any after `session.bootstrap`. */
    private fun reached(client: Client, payload: JSONObject): Session {
        val s = session(payload)
        if (client.scope == null && s.id !in client.attached) throw notAttached(s)
        return s
    }

    private fun notAttached(s: Session) = Refused("conflict", 409, "stream is not attached to session ${s.id}")

    /** The pane a pane call names, which must be in the session the call names. */
    private fun pane(client: Client, payload: JSONObject, block: String = payload.optString("block_id")): Pair<Session, String> {
        val s = reached(client, payload)
        if (s.tabOf(block) == null) throw Refused("not_found", 404, goneRefusal(block))
        return s to block
    }

    private fun newTab(s: Session, owner: String?, window: JSONObject? = null): Tab {
        val tab = Tab(next("window"), "", mutableListOf(next("block")), null)
        tab.label = window?.optString("window_label")?.trim()?.takeIf { it.isNotEmpty() } ?: ("Window " + tab.id.takeLast(8))
        window?.optJSONObject("layout")?.optJSONObject("block")?.let { layouts += JSONObject(it.toString()) }
        s.tabs += tab
        val block = tab.blocks.first()
        // A block of another kind than a shell, such as a tunnel: its view names its creator and flavor.
        window?.optJSONObject("layout")?.optJSONObject("block")?.optString("flavor")
            ?.takeIf { it.isNotEmpty() && it != TERMINAL_FLAVOR }?.let { flavors[block] = it }
        if (owner != null) {
            sessionEvent(s.id, "block_created", JSONObject().put("block_id", block))
            claim(block, owner, "create")
            setOwner(s, block, owner, "create", view = false)
        }
        return tab
    }

    private fun claim(block: String, client: String, mode: String) {
        val line = claims.getOrPut(block) { ArrayList() }
        line.removeAll { it.first == client }
        line += client to mode
    }

    /**
     * Who gets [block] when its owner lets it go: the connected client in line that claimed it most
     * recently, any `take` (or its maker) ahead of every `request` - as Rex's `session.own_block` says,
     * and as seen on 0.1.0-preview.22 when the phone's network dropped from a pane the desk made.
     */
    private fun nextInLine(block: String, leaving: String): String? {
        val connected = clients.values.map { it.id }.toSet()
        val line = claims[block].orEmpty().filter { it.first != leaving && it.first in connected }
        return (line.lastOrNull { it.second != "request" } ?: line.lastOrNull())?.first
    }

    /** [block] passes to [owner] (null: nobody) for [reason]; told only when it changes. */
    private fun setOwner(s: Session, block: String, owner: String?, reason: String, view: Boolean = true): Boolean {
        val previous = owners[block]
        if (previous == owner) return false
        if (owner == null) owners -= block else owners[block] = owner
        val event = JSONObject().put("block_id", block)
        owner?.let { event.put("owner", it) }
        previous?.let { event.put("previous", it) }
        sessionEvent(s.id, "block_owner_changed", event.put("reason", reason))
        if (view) changed(s)
        return true
    }

    private fun closeBlock(s: Session, block: String) {
        val tab = s.tabOf(block) ?: return
        tab.blocks -= block
        if (tab.focused == block) tab.focused = tab.blocks.firstOrNull()
        endPane(block)
        sessionEvent(s.id, "block_closed", JSONObject().put("block_id", block))
        if (tab.blocks.isEmpty()) {
            removeTab(s, tab)
        }
        changed(s)
    }

    /** The pane is gone: nobody holds it, and its streams end the way Rex ends them. */
    private fun endPane(block: String) {
        owners -= block
        claims -= block
        statuses -= block
        screens -= block
        copies -= block
        streams.filter { it.block == block }.forEach { stream ->
            stream.socket?.close(4000, "block closed")
            streams -= stream
        }
    }

    private fun removeTab(s: Session, tab: Tab) {
        s.tabs.remove(tab)
        sessionEvent(s.id, "window_closed", JSONObject().put("window_id", tab.id))
        if (s.activeTab == tab.id || s.activeTab == null) {
            s.activeTab = s.tabs.firstOrNull()?.id
            sessionEvent(s.id, "active_window_changed", JSONObject().apply { s.activeTab?.let { put("window_id", it) } })
        }
    }

    private fun closeTab(s: Session, tab: Tab) {
        // Rex tells the tab is gone first, then each of its panes.
        val blocks = tab.blocks.toList()
        removeTab(s, tab)
        changed(s)
        blocks.forEach { block ->
            endPane(block)
            sessionEvent(s.id, "block_closed", JSONObject().put("block_id", block))
        }
    }

    private fun destroy(s: Session) {
        if (sessions.remove(s.id) == null) return
        for (tab in s.tabs.toList()) {
            for (block in tab.blocks.toList()) {
                endPane(block)
                sessionEvent(s.id, "block_closed", JSONObject().put("block_id", block))
                changed(s)
            }
        }
        announce(Outgoing(s.id, block = false, JSONObject().put("type", "session_destroyed").put("payload", JSONObject().put("session_id", s.id))))
    }

    private fun answer(client: Client, method: String, payload: JSONObject): JSONObject = synchronized(this) {
        refusals[method]?.let { throw Refused("internal", 500, it) }
        when (method) {
            "session.bootstrap" -> {
                val s = sessions[payload.optString("preferred_session_id")] ?: sessions.values.firstOrNull()
                client.scope = payload.optString("event_scope").ifEmpty { "session" }
                s?.let { client.attached += it.id }
                JSONObject()
                    .put("client_id", client.id)
                    .put("server_status", JSONObject().put("session_count", sessions.size).put("api_revision", 19))
                    .put("attach_all", JSONObject().put("sessions", list()))
                    .put(
                        "selected_session",
                        if (s == null) JSONObject.NULL else JSONObject().put("session", JSONObject().put("session_id", s.id).put("label", s.label)).put("view", view(s)),
                    )
            }
            "session.attach" -> {
                val s = session(payload)
                client.attached += s.id
                JSONObject().put("client_id", client.id).put("view", view(s))
            }
            "session.view" -> view(reached(client, payload))
            "session.list" -> JSONObject().put("sessions", list())
            "session.create" -> {
                val s = Session(next("session"), payload.optString("label").ifEmpty { "quiet-meadow" }, mutableListOf())
                // Its first panes start with no owner: the caller cannot be attached to it yet.
                val count = payload.optJSONArray("initial_windows")?.length() ?: 0
                val made = JSONArray()
                repeat(count) { i ->
                    val tab = newTab(s, owner = null, window = payload.optJSONArray("initial_windows")?.optJSONObject(i))
                    made.put(JSONObject().put("window_id", tab.id).put("block_ids", JSONArray(tab.blocks)).put("revision", 1))
                }
                s.activeTab = s.tabs.lastOrNull()?.id
                sessions[s.id] = s
                announce(
                    Outgoing(
                        null,
                        block = false,
                        JSONObject().put("type", "session_created").put("payload", JSONObject().put("session", JSONObject().put("session_id", s.id).put("label", s.label))),
                    ),
                )
                JSONObject().put("session_id", s.id).put("initial_windows", made)
            }
            "session.new_window" -> {
                val s = reached(client, payload)
                // Only an attached caller becomes the new pane's owner.
                val attached = s.id in client.attached
                val tab = newTab(s, owner = if (attached) client.id else null, window = payload)
                if (!attached) sessionEvent(s.id, "block_created", JSONObject().put("block_id", tab.blocks.first()))
                sessionEvent(s.id, "window_created", JSONObject().put("window_id", tab.id).put("label", tab.label))
                if (payload.optBoolean("focus", true) || s.activeTab == null) {
                    s.activeTab = tab.id
                    sessionEvent(s.id, "active_window_changed", JSONObject().put("window_id", tab.id))
                }
                changed(s)
                JSONObject().put("window_id", tab.id).put("block_ids", JSONArray(tab.blocks)).put("revision", s.revision)
            }
            "session.new_split" -> {
                val s = reached(client, payload)
                if (payload.optString("direction").isEmpty() || payload.optString("side").isEmpty()) {
                    throw Refused("bad_request", 400, "validating input: validating root: required: missing properties: [\"direction\" \"side\"]")
                }
                val anchor = payload.optString("anchor_id")
                val tab = if (anchor.isNotEmpty()) {
                    s.tabOf(anchor) ?: throw Refused("not_found", 404, goneRefusal(anchor))
                } else {
                    s.tabs.firstOrNull { it.id == s.activeTab } ?: throw Refused("conflict", 409, "session has no windows")
                }
                val block = next("block")
                tab.blocks += block
                sessionEvent(s.id, "block_created", JSONObject().put("block_id", block))
                claim(block, client.id, "create")
                setOwner(s, block, client.id, "create", view = false)
                changed(s)
                JSONObject().put("anchor_id", anchor.ifEmpty { tab.focused ?: tab.blocks.first() }).put("block_ids", JSONArray().put(block)).put("revision", s.revision)
            }
            // As Rex: what a client said about itself, never what it shows.
            "client.inspect" -> {
                val id = payload.optString("client_id")
                val known = (clients.values + tokens.values).firstOrNull { it.id == id } ?: throw Refused("not_found", 404, "client $id not found")
                val record = JSONObject().put("client_id", known.id).put("connected_at", "2026-01-01T00:00:00Z")
                known.info?.let { record.put("info", JSONObject(it.toString())) }
                JSONObject().put("client", record).apply {
                    known.actions?.let { put("actions", it) }
                }
            }
            // A desk showing another tab: Rex's one active tab moves there, for every client.
            "session.focus_window" -> {
                val s = reached(client, payload)
                val window = payload.optString("window_id")
                if (s.tabs.none { it.id == window }) throw Refused("not_found", 404, "window $window not found")
                if (s.activeTab != window) {
                    s.activeTab = window
                    sessionEvent(s.id, "active_window_changed", JSONObject().put("window_id", window))
                    changed(s)
                }
                JSONObject().put("revision", s.revision)
            }
            "session.close_window" -> {
                val s = reached(client, payload)
                val window = payload.optString("window_id")
                val tab = s.tabs.firstOrNull { it.id == window } ?: throw Refused("not_found", 404, "window $window not found")
                closeTab(s, tab)
                JSONObject().put("revision", s.revision)
            }
            "block.close" -> {
                val (s, block) = pane(client, payload)
                closeBlock(s, block)
                JSONObject().put("block_id", block).put("revision", s.revision)
            }
            "session.destroy" -> {
                destroy(reached(client, payload))
                JSONObject()
            }
            "session.own_block", "session.disown_block" -> {
                val blocks = payload.optJSONArray("block_ids") ?: JSONArray()
                val s = session(payload)
                if (s.id !in client.attached) {
                    if (client.scope != null) throw Refused("bad_request", 400, "the caller must be a client attached to the session")
                    throw notAttached(s)
                }
                for (i in 0 until blocks.length()) {
                    val block = blocks.getString(i)
                    if (s.tabOf(block) == null) throw Refused("bad_request", 400, paneRefusal(block))
                }
                val owned = JSONArray()
                for (i in 0 until blocks.length()) {
                    val block = blocks.getString(i)
                    if (method == "session.own_block") {
                        val mode = payload.optString("mode").ifEmpty { "take" }
                        claim(block, client.id, mode)
                        // A request waits in line while someone holds the pane.
                        if (mode == "take" || owners[block] == null) setOwner(s, block, client.id, mode)
                    } else {
                        claims[block]?.removeAll { it.first == client.id }
                        if (owners[block] == client.id) setOwner(s, block, nextInLine(block, client.id), "disown")
                    }
                    owned.put(JSONObject().put("block_id", block).apply { owners[block]?.let { put("owner", it) } })
                }
                JSONObject().put("blocks", owned)
            }
            "com.superlogical.terminal.size" -> {
                val (_, block) = pane(client, payload)
                JSONObject().put("columns", 80).put("rows", 24).put("cell_width_px", 8).put("cell_height_px", 16)
                    .put("owner", owners[block] ?: JSONObject.NULL).put("desired", JSONArray())
            }
            "com.superlogical.terminal.write" -> {
                val (_, block) = pane(client, payload)
                val data = payload.optJSONObject("args")?.optString("data").orEmpty()
                screens.getOrPut(block) { StringBuilder() }.append(data)
                JSONObject().put("bytes_written", data.toByteArray().size)
            }
            "block.method" -> answer(client, "com.superlogical.terminal." + payload.optString("method"), payload)
            "com.superlogical.terminal.clear", "com.superlogical.terminal.reset" -> {
                val (_, block) = pane(client, payload)
                screens -= block
                JSONObject()
            }
            // The folders of the machine the test runs on, as Rex lists its own (preview.22's shape):
            // the program's working directory is the home here.
            "com.superlogical.terminal.list_dir" -> {
                pane(client, payload)
                val args = payload.optJSONObject("args") ?: JSONObject()
                val home = java.io.File(System.getProperty("user.home")).absoluteFile
                val asked = args.optString("path")
                val dir = when {
                    asked.isEmpty() || asked == "~" -> home
                    asked.startsWith("~/") -> java.io.File(home, asked.removePrefix("~/"))
                    asked.startsWith("/") -> java.io.File(asked)
                    else -> java.io.File(home, asked)
                }.normalize()
                val files = args.optBoolean("files")
                val prefix = args.optString("prefix")
                val limit = args.optInt("limit").takeIf { it > 0 } ?: 2000
                val status = when {
                    !dir.exists() -> "missing"
                    !dir.isDirectory -> "not_dir"
                    !dir.canRead() -> "denied"
                    else -> "ok"
                }
                val all = if (status == "ok") dir.listFiles().orEmpty().filter { it.exists() } else emptyList()
                val matching = all.filter { files || it.isDirectory }.filter { it.name.startsWith(prefix, ignoreCase = true) }
                val entries = JSONArray()
                matching.take(limit).forEach { f ->
                    val link = java.nio.file.Files.isSymbolicLink(f.toPath())
                    entries.put(
                        JSONObject().put("name", f.name).apply {
                            if (link) put("symlink", true)
                            if (files && !f.isDirectory) put("file", true)
                        },
                    )
                }
                JSONObject().put("path", dir.path).put("home", home.path).put("status", status)
                    .put("entries", entries).put("truncated", matching.size > limit)
            }
            "com.superlogical.terminal.format" -> {
                val (_, block) = pane(client, payload)
                val args = payload.optJSONObject("args") ?: JSONObject()
                var text = screens[block]?.toString().orEmpty()
                if (args.optBoolean("trim")) text = text.lines().joinToString("\n") { it.trimEnd() }
                val max = args.optInt("max_bytes")
                val bytes = text.toByteArray()
                if (max <= 0 || bytes.size <= max) {
                    JSONObject().put("content", text).apply { if (max > 0) put("total", bytes.size).put("eof", true) }
                } else {
                    val id = blobIds.incrementAndGet()
                    blobs[id] = text
                    JSONObject().put("content", String(bytes, 0, max)).put("id", id).put("total", bytes.size)
                }
            }
            "com.superlogical.terminal.blob_read", "com.superlogical.terminal.clipboard_read" -> {
                val (_, block) = pane(client, payload)
                val args = payload.optJSONObject("args") ?: JSONObject()
                val copy = method.endsWith("clipboard_read")
                val asked = args.optLong("id")
                val (id, text) = when {
                    copy && asked == 0L -> copies[block]
                    copy -> copies[block]?.takeIf { it.first == asked }
                    else -> blobs[asked]?.let { asked to it }
                } ?: throw Refused("not_found", 404, "not found")
                val bytes = text.toByteArray()
                val offset = args.optInt("offset").coerceIn(0, bytes.size)
                val max = args.optInt("max_bytes").takeIf { it > 0 } ?: 49_152
                val end = minOf(bytes.size, offset + max)
                JSONObject().put("id", id).put("data", String(bytes, offset, end - offset)).put("total", bytes.size).put("eof", end == bytes.size)
            }
            "com.superlogical.terminal.resize", "block.event" -> {
                val (_, block) = pane(client, payload)
                if (method == "com.superlogical.terminal.resize") {
                    payload.optJSONObject("args")?.let { sizes += PaneSize(block, it.optInt("columns"), it.optInt("rows")) }
                }
                val event = payload.optJSONObject("event")
                if (method == "block.event" && event?.optString("type") == "paste") {
                    val text = event.optJSONObject("payload")?.optString("text").orEmpty()
                    pastes += block to text
                    inputs += "paste $block $text"
                }
                JSONObject()
            }
            // No Lua binding here takes a key, so each goes to the block, as Rex says with handled false.
            "client.key" -> {
                val (_, block) = pane(client, payload)
                val key = payload.optJSONObject("key")
                inputs += "key $block ${key?.optString("mods").orEmpty()}+${key?.optString("key")}"
                JSONObject().put("handled", false)
            }
            FileUpload.UPLOAD_BEGIN -> {
                val (_, block) = pane(client, payload)
                val bytes = ByteArray(16).also { java.util.Random().nextBytes(it) }
                uploadTickets[bytes.toByteString().hex()] = block to payload.optJSONObject("args")?.optString("name").orEmpty()
                JSONObject().put("ticket", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
            }
            "session.set_block_label" -> {
                val s = reached(client, payload)
                if (s.tabOf(payload.optString("block_id")) == null) throw Refused("not_found", 404, "block not found")
                JSONObject()
            }
            "com.superlogical.terminal.program_status" -> {
                val (_, block) = pane(client, payload)
                JSONObject().put(
                    "records",
                    JSONArray().apply { statuses[block]?.values?.forEach { put(JSONObject(it.toString())) } },
                )
            }
            "com.superlogical.terminal.pwd" -> {
                pane(client, payload)
                JSONObject()
            }
            "com.superlogical.terminal.process" -> {
                pane(client, payload)
                val bash = JSONObject().put("pid", 4242).put("name", "bash").put("path", "/usr/bin/bash")
                JSONObject().put("last_exit", JSONObject.NULL).put("child", bash).put("foreground", bash).put("home", "/root")
            }
            "com.superlogical.terminal.title" -> {
                val set = titles[pane(client, payload).second]
                JSONObject().put("title", set?.first ?: "root@rex: ~").put("owner", JSONObject().put("pid", 4242).put("name", set?.second ?: "bash"))
            }
            "data.connect" -> {
                val s = session(payload)
                if (s.id !in client.attached) throw notAttached(s)
                val (_, block) = pane(client, payload)
                val bytes = ByteArray(16).also { java.util.Random().nextBytes(it) }
                val ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                tickets[bytes.toByteString().hex()] = Triple(client.id, s.id, block)
                JSONObject().put("ticket", ticket).put("expires_in_ms", 60_000)
            }
            "session.set_label" -> {
                val s = reached(client, payload)
                // An empty label is the one Rex chose at creation, even for a session made with a label.
                s.label = payload.optString("label").trim().ifEmpty { "quiet-meadow" }
                sessionEvent(s.id, "session_label_changed", JSONObject().put("label", s.label))
                changed(s)
                JSONObject().put("revision", s.revision)
            }
            "session.set_window_label" -> {
                val s = reached(client, payload)
                val window = payload.optString("window_id")
                val tab = s.tabs.firstOrNull { it.id == window } ?: throw Refused("not_found", 404, "window $window not found")
                // An empty label is Rex's own again, made from the window's id.
                tab.label = payload.optString("label").trim().ifEmpty { "Window " + tab.id.takeLast(8) }
                sessionEvent(s.id, "window_label_changed", JSONObject().put("window_id", window).put("label", tab.label))
                changed(s)
                JSONObject().put("revision", s.revision)
            }
            "session.move" -> {
                val id = payload.optString("session_id")
                val s = sessions[id] ?: throw Refused("session_not_found", 404, "session $id not found")
                if (client.scope == null && s.id !in client.attached) throw notAttached(s)
                val before = payload.optNullableString("before_session_id")
                if (before == s.id) throw Refused("bad_request", 400, "before_session_id must identify a different session")
                if (before != null && before !in sessions) throw Refused("session_not_found", 404, "before session $before not found")
                val order = sessions.values.toList().movedBefore(s.id, before) { it.id }
                if (order != sessions.values.toList()) {
                    sessions.clear()
                    order.forEach { sessions[it.id] = it }
                    val moved = JSONObject().put("session_id", s.id)
                    if (before != null) moved.put("before_session_id", before)
                    announce(Outgoing(null, block = false, JSONObject().put("type", "session_moved").put("payload", moved)))
                }
                JSONObject()
            }
            "session.move_window" -> {
                val s = reached(client, payload)
                val window = payload.optString("window_id")
                val before = payload.optNullableString("before_window_id")
                for (id in listOfNotNull(window, before)) {
                    if (s.tabs.none { it.id == id }) throw Refused("not_found", 404, "window $id not found")
                }
                if (before == window) throw Refused("bad_request", 400, "input: validating: before_window_id must identify a different window")
                val order = s.tabs.movedBefore(window, before) { it.id }
                if (order != s.tabs) {
                    s.tabs.clear()
                    s.tabs += order
                    changed(s)
                }
                JSONObject().put("revision", s.revision)
            }
            "hosts.list" -> JSONObject().put("hosts", JSONArray(hostList.values.map { JSONObject(it.toString()) })).put("hash", hostsHash())
            "hosts.put" -> {
                val host = storeHost(payload.optJSONObject("host") ?: throw Refused("bad_request", 400, "host is required"))
                JSONObject().put("host", JSONObject(host.toString())).put("hash", hostsHash())
            }
            "hosts.remove" -> {
                val removed = hostList.remove(payload.optString("id")) != null
                if (removed) hostsChanged()
                JSONObject().put("removed", removed).put("hash", hostsHash())
            }
            "com.superlogical.terminal.download_begin" -> {
                pane(client, payload)
                val path = payload.getJSONObject("args").getString("path")
                val file = java.io.File(path)
                if (!file.isFile) throw Refused("not_found", 404, "not a regular file")
                val ref = payload.getJSONObject("args").getString("ref")
                if (!ref.matches(Regex("download:[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))) {
                    throw Refused("bad_request", 400, "invalid download reference")
                }
                val ticket = ByteArray(16).also { java.util.Random().nextBytes(it) }
                downloadTickets[ticket.toByteString().hex()] = file
                JSONObject().put("ticket", Base64.getUrlEncoder().withoutPadding().encodeToString(ticket))
                    .put("expires_in_ms", 60_000).put("path", file.absolutePath).put("name", file.name)
                    .put("size", file.length()).put("modified_at", Instant.ofEpochMilli(file.lastModified()).toString())
            }
            "client.keymap" -> JSONObject().put("bindings", JSONArray()).put("diagnostics", JSONArray()).put(
                "actions",
                JSONArray().apply {
                    luaActions.forEach { a ->
                        val o = JSONObject().put("name", a.name).put("kind", "lua").put("title", a.title).put("category", a.category ?: "Actions")
                            .put("source", "init.lua:1")
                        a.description?.let { o.put("description", it) }
                        a.args?.let { o.put("args", it) }
                        put(o)
                    }
                },
            )
                .also { if ((payload.optJSONArray("actions")?.length() ?: 0) > 0) client.actions = JSONArray(payload.getJSONArray("actions").toString()) }
            "client.reply" -> {
                clientReplies += JSONObject(payload.toString())
                val call = payload.optString("call_id")
                val performed = performances[call]
                if (performed != null) {
                    if (performed.first !== client) throw Refused("not_found", 404, "call belongs to another client")
                    if (payload.has("result") == payload.has("error")) throw Refused("bad_request", 400, "set result or error")
                    performances.remove(call)
                    performed.second.complete(JSONObject(payload.toString()))
                    return@synchronized JSONObject()
                }
                val waiter = questions.remove(payload.optString("call_id")) ?: throw Refused("not_found", 404, "no prompt ${payload.optString("call_id")}")
                waiter.complete(payload.optJSONObject("result") ?: JSONObject().put("error", payload.optJSONObject("error")))
                JSONObject()
            }
            else -> JSONObject()
        }
    }

    /** The client's connection ended. A close frame ends the client; a drop leaves it for a resume. */
    private fun gone(webSocket: WebSocket, clean: Boolean) {
        val client = clients.remove(webSocket) ?: return
        synchronized(this) {
            if (client.socket === webSocket) client.socket = null
            performances.entries.filter { it.value.first === client }.forEach { (call, pending) ->
                if (performances.remove(call, pending)) {
                    pending.second.complete(JSONObject().put("error", JSONObject().put("code", "client_unavailable").put("message", "client disconnected")))
                }
            }
            val held = owners.filterValues { it == client.id }.keys.toList()
            if (clean) claims.values.forEach { line -> line.removeAll { it.first == client.id } }
            for (block in held) {
                val s = sessions.values.firstOrNull { it.tabOf(block) != null } ?: continue
                val next = nextInLine(block, client.id)
                setOwner(s, block, next, if (clean) "disconnect" else "lost")
                if (!clean) client.lost[block] = next
            }
            if (clean) {
                client.lost.clear()
                tokens.values.removeAll { it === client }
                streams.filter { it.client == client.id }.forEach { stream ->
                    stream.socket?.close(1001, "data provider canceled")
                    streams -= stream
                }
            }
        }
    }

    private fun control() = object : WebSocketListener() {
        @Volatile private var clean = false

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            clean = true
            webSocket.close(code, reason)
            gone(webSocket, clean = true)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = gone(webSocket, clean)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) = gone(webSocket, clean = false)

        override fun onMessage(webSocket: WebSocket, text: String) {
            // A request over the welcome's max_message_bytes ends the connection, as Rex's "read
            // limited at 1048577 bytes" does (status 1009).
            if (text.toByteArray().size > MAX_MESSAGE_BYTES) {
                webSocket.close(1009, "read limited at ${MAX_MESSAGE_BYTES + 1} bytes")
                return
            }
            val message = JSONObject(text)
            when (message.optString("type")) {
                "hello" -> {
                    val previous = message.optString("reconnect_token").takeIf { it.isNotEmpty() }?.let { tokens.remove(it) }
                    val resumed = previous != null
                    val client = previous ?: Client(next("client"))
                    client.socket = webSocket
                    client.info = message.optJSONObject("client")
                    client.apiRevision = message.optInt("api_revision").coerceAtMost(19)
                    client.seq.set(0)
                    val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { java.util.Random().nextBytes(it) })
                    tokens[token] = client
                    if (resumed) {
                        // Its panes come back, unless their owner changed again since. The resuming
                        // connection is not told: it is not listening yet.
                        synchronized(this@ScriptedRex) {
                            for ((block, after) in client.lost.toMap()) {
                                val s = sessions.values.firstOrNull { it.tabOf(block) != null } ?: continue
                                if (owners[block] == after) setOwner(s, block, client.id, "restore")
                            }
                            client.lost.clear()
                        }
                    }
                    val welcomeClient = JSONObject().put("id", client.id).put("reconnect_token", token)
                    if (resumed) welcomeClient.put("resumed", true)
                    webSocket.send(
                        JSONObject()
                            .put("type", "welcome")
                            .put("protocol", "rex.control.v1")
                            .put("limits", JSONObject().put("max_message_bytes", MAX_MESSAGE_BYTES))
                            .put("client", welcomeClient)
                            .put("api_revision", message.optInt("api_revision").coerceAtMost(19))
                            .put("api_server_revision", 19)
                            .toString(),
                    )
                    // Listening from here on: the welcome is always its first message.
                    clients[webSocket] = client
                }
                "request" -> {
                    val client = clients[webSocket] ?: return
                    val id = message.getString("id")
                    val method = message.getString("method")
                    val payload = message.optJSONObject("payload") ?: JSONObject()
                    holds[method]?.await(30, TimeUnit.SECONDS)
                    val late = slows[method]
                    if (late != null) {
                        Thread {
                            Thread.sleep(late)
                            request(webSocket, client, id, method, payload)
                        }.start()
                        return
                    }
                    request(webSocket, client, id, method, payload)
                }
            }
        }

        private fun request(webSocket: WebSocket, client: Client, id: String, method: String, payload: JSONObject) {
            calls += "$method ${payload.optString("block_id").ifEmpty { payload.optJSONArray("block_ids")?.optString(0) ?: payload.optString("session_id") }}"
            // An action may wait on a question, whose answer comes on this same socket.
            if (method == "client.action") {
                Thread { webSocket.send(runAction(client, id, payload).toString()) }.start()
                return
            }
            if (method == "client.perform") {
                Thread({ webSocket.send(runPerform(client, id, payload).toString()) }, "ScriptedRex client.perform")
                    .apply { isDaemon = true }.start()
                return
            }
            val events = mutableListOf<Outgoing>()
            pending.set(events)
            val reply = JSONObject().put("type", "response").put("id", id).put("seq", client.seq.get())
            try {
                reply.put("payload", answer(client, method, payload))
            } catch (e: Refused) {
                reply.put("error", JSONObject().put("code", e.code).put("message", e.message).put("status", e.status))
            } finally {
                pending.remove()
            }
            // Rex tells a change before it answers the call that made it: the events come
            // first, with a seq above the response's.
            events.forEach(::broadcast)
            webSocket.send(reply.toString())
        }
    }

    private fun data() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            dataSocketsOpened.incrementAndGet()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
            // A stream its client closes with 1000 ends; any other close waits for a resume.
            if (code == 1000) streams.removeAll { it.socket === webSocket } else gone(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = gone(webSocket)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) = gone(webSocket)

        private fun gone(webSocket: WebSocket) {
            streams.filter { it.socket === webSocket }.forEach { it.socket = null }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // An upload's bytes, then an empty message: the file is complete, and Rex closes normally.
            uploading[webSocket]?.let { (block, name, sink) ->
                if (bytes.size == 0) {
                    uploading.remove(webSocket)
                    uploads += Upload(block, name, sink.toByteArray())
                    webSocket.close(1000, "")
                } else {
                    sink.write(bytes.toByteArray())
                }
                return
            }
            val hello = bytes.toByteArray()
            val download = if (hello.firstOrNull()?.toInt() == 0x01 && hello.size == 17) {
                downloadTickets.remove(hello.copyOfRange(1, 17).toByteString().hex())
            } else null
            if (download != null) {
                val welcome = ByteArray(32).apply { this[0] = 0x81.toByte(); this[24] = 1 }
                webSocket.send(welcome.toByteString())
                download.inputStream().use { input ->
                    val buffer = ByteArray(16_384)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (!webSocket.send(buffer.toByteString(0, count))) return
                    }
                }
                webSocket.send(ByteString.EMPTY)
                webSocket.close(1000, "")
                return
            }
            val upload = if (hello.firstOrNull()?.toInt() == 0x01 && hello.size >= 17) {
                uploadTickets.remove(hello.copyOfRange(1, 17).toByteString().hex())
            } else {
                null
            }
            if (upload != null) {
                uploading[webSocket] = Triple(upload.first, upload.second, java.io.ByteArrayOutputStream())
                val out = ByteArray(32)
                out[0] = 0x81.toByte()
                webSocket.send(out.toByteString())
                return
            }
            when (hello.firstOrNull()?.toInt()) {
                0x01 -> {
                    val (client, sid, block) = tickets.remove(hello.copyOfRange(1, 17).toByteString().hex())
                        ?: return reject(webSocket, 0x01)
                    if (!alive(sid, block)) return reject(webSocket, 0x03)
                    // One stream of a pane per client: another HELLO while it is open is refused.
                    if (streams.any { it.client == client && it.block == block && it.socket != null }) return reject(webSocket, 0x02)
                    // A HELLO starts over: a stream left waiting for a resume ends.
                    streams.removeAll { it.client == client && it.block == block }
                    val stream = Stream(client, block, ByteArray(16).also { java.util.Random().nextBytes(it) }.toByteString(), ids.incrementAndGet())
                    stream.socket = webSocket
                    streams += stream
                    welcome(webSocket, stream)
                    if (pictures) {
                        stream.send(snapshot)
                        // Rex follows the snapshot with the pane's size, in its own APC.
                        val owner = ownerOf(block)?.let { "\"$it\"" } ?: "null"
                        stream.send(
                            "\u001b_rex1;${java.lang.Long.toUnsignedString(stream.nonce)};{\"type\":\"resize\",\"cols\":80,\"rows\":24,\"cell_width_px\":8,\"cell_height_px\":16,\"owner\":$owner}\u001b\\"
                                .toByteArray(),
                        )
                        stream.send("$ ".toByteArray())
                    }
                }
                0x02 -> {
                    val token = hello.copyOfRange(1, 17).toByteString()
                    val stream = streams.firstOrNull { it.token == token } ?: return reject(webSocket, 0x03)
                    // The count must be exact: fewer bytes than were sent is 0x03, more is 0x05, and
                    // either way Rex ends the stream, so only a HELLO starts it again.
                    var count = 0L
                    for (i in 0 until 8) count = count or ((hello.getOrElse(17 + i) { 0 }.toLong() and 0xff) shl (8 * i))
                    if (count != stream.sent) {
                        streams -= stream
                        resumesRefused.incrementAndGet()
                        return reject(webSocket, if (count < stream.sent) 0x03 else 0x05)
                    }
                    runCatching { stream.socket?.cancel() }
                    stream.socket = webSocket
                    welcome(webSocket, stream)
                }
                else -> reject(webSocket, 0x05)
            }
        }

        private fun alive(sid: String, block: String) = synchronized(this@ScriptedRex) { sessions[sid]?.tabOf(block) != null }

        private fun welcome(webSocket: WebSocket, stream: Stream) {
            val out = ByteArray(32)
            out[0] = 0x81.toByte()
            stream.token.toByteArray().copyInto(out, 1)
            // How long Rex keeps the stream for a resume: 60 s, as Rex 0.1.0-preview.22 says.
            val keep = 60_000
            for (i in 0 until 4) out[20 + i] = ((keep ushr (8 * i)) and 0xff).toByte()
            for (i in 0 until 8) out[24 + i] = ((stream.nonce ushr (8 * i)) and 0xff).toByte()
            webSocket.send(out.toByteString())
        }

        private fun reject(webSocket: WebSocket, reason: Int) {
            webSocket.send(byteArrayOf(0x82.toByte(), reason.toByte()).toByteString())
            webSocket.close(if (reason == 0x06) 1011 else 1008, "data handshake rejected")
        }
    }

    override fun close() {
        holds.keys.toList().forEach(::release)
        clients.keys.forEach { runCatching { it.close(1001, "bye") } }
        server.shutdown()
    }

    companion object {
        /** The largest message it takes, as Rex 0.1.0-preview.22's welcome says. */
        const val MAX_MESSAGE_BYTES = 1_048_576

        private const val TERMINAL_FLAVOR = "com.superlogical.terminal.shell"

        /** The root record's id, as Rex writes it in events and `program_status_removed`. */
        private const val ROOT = ""

        /** The smallest snapshot there is: the magic, a version, and the record that ends it. */
        private val SNAPSHOT = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) + byteArrayOf(6, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    }
}
