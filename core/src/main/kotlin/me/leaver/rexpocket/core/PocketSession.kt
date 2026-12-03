package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.atomic.AtomicReference

enum class Phase { Idle, Connecting, Live, Reconnecting, Failed }

data class TermSize(val cols: Int, val rows: Int, val cellWidthPx: Int, val cellHeightPx: Int)

data class WorkingDirectory(val path: String, val home: String? = null) {
    val displayPath: String
        get() {
            val root = home?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return path
            return if (path == root || path.startsWith("$root/")) "~${path.removePrefix(root)}" else path
        }
}

data class PocketState(
    val phase: Phase = Phase.Idle,
    /** host:port of the server this state belongs to, shown while connecting. */
    val endpointLabel: String = "",
    /** True when the server accepted our reconnect token and kept the session. */
    val resumed: Boolean = false,
    /** Why the connection is not live right now; kept while the next attempt runs, cleared once live. */
    val problem: Problem? = null,
    /** The last action that failed while the connection was fine; the UI shows it for a moment. */
    val notice: Notice? = null,
    val clientId: String? = null,
    val sessions: List<ListedSession> = emptyList(),
    val activeSessionId: String? = null,
    val view: SessionView? = null,
    val views: Map<String, SessionView> = emptyMap(),
    /** What each pane's program says it is doing, summarized; kept current by Rex's events. */
    val blockStatus: Map<String, ProgramRecord> = emptyMap(),
    /** The working directory of each pane, including tabs that are not open on the phone. */
    val directories: Map<String, WorkingDirectory> = emptyMap(),
    /** What each pane runs, by name - an agent such as `pi`, an editor, or a shell. */
    val programs: Map<String, String> = emptyMap(),
    /** The title each pane's program set, such as `π - rexpocket`; absent until one is set. */
    val titles: Map<String, String> = emptyMap(),
    /** True while Rex has the shown pane at this phone's size: this phone is the one controlling it. */
    val owning: Boolean = false,
    /** True after the pane was handed back to the desktop, so taking it again has to be asked for. */
    val released: Boolean = false,
    /** Pane status RPCs that completed for this control connection, including empty status. */
    val statusKnown: Set<String> = emptySet(),
) {
    val workingDirectory: WorkingDirectory? get() = view?.focusedBlock()?.id?.let { directories[it] }
    val pwd: String? get() = workingDirectory?.path
}

/**
 * Phone-side session: bootstrap, sidebar model, and a polled VT screen.
 * Owning the focused block makes Rex use this client's size, the same way a
 * phone client takes the pane while it is on screen. Leaving disowns it.
 */
class PocketSession(
    private val endpoint: Endpoint,
    /** The list this host had last time, shown until the live one arrives with the bootstrap. */
    cachedSessions: List<ListedSession> = emptyList(),
    /** The app's own Tailscale inbound, when a terminal stream has to go through it like the control one. */
    private val socksPort: Int = 0,
    /** Diagnostics for the terminal stream and the calls a pane waits on; silent by default. */
    private val trace: (String) -> Unit = {},
    /** Every Rex connection of this host: direct, through the tailnet, or through SSH. */
    private val httpFactory: () -> OkHttpClient = { RexClient.defaultHttp(socksPort) },
    /** Uploads speak API revision 11 on their own connection, so the live one keeps its contract. */
    private val uploadClientFactory: () -> RexClient = { RexClient(httpFactory(), apiRevision = FileUpload.API_REVISION) },
    /** Optional shared cap on simultaneous control handshakes across monitored hosts. */
    private val dialLimiter: Semaphore? = null,
    private val clientFactory: () -> RexClient = { RexClient(httpFactory()) },
) {
    private val _state = MutableStateFlow(PocketState(sessions = cachedSessions))
    val state: StateFlow<PocketState> = _state

    private val clientRef = AtomicReference<RexClient?>(null)
    private val sizeRef = AtomicReference(TermSize(80, 24, 8, 16))
    private var ownedBlock: String? = null
    // A recorded claim is not necessarily acknowledged by Rex.
    private var claimConfirmed = false
    // Ownership probes run outside the ownership lock. A late probe cannot undo a newer take.
    private val claimEpoch = java.util.concurrent.atomic.AtomicLong()
    /** The client this phone was when it took [ownedBlock]: each control connection is a new one. */
    @Volatile private var ownerClient: String? = null
    /** Session [ownedBlock] lives in; it can differ from the active one right after a switch. */
    private var ownedSession: String? = null
    /**
     * The panes the user handed back to the desktop. A release belongs to the pane, not to the
     * screen: showing that pane again, in this session or another one, must not take it back. Only
     * Take over, closing the pane or the connection ends it.
     */
    private val releasedBlocks: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Serializes owning and disowning, so a release cannot be undone by a take that is in flight. */
    private val ownership = Mutex()
    // Layout creation and user key bindings may create claims other than the explicit pane.
    // Guard this set with ownership; it belongs to the current control connection.
    private val possibleImplicitClaims = mutableSetOf<String>()
    // client.key can execute configured Lua, which is not limited to the key's session.
    // This flag is protected by ownership and remains set until the client is swept or abandoned.
    private var possibleScriptClaims = false

    // Serialize structural snapshots and event application on this host only. Other hosts have
    // independent locks. A delayed attach/view cannot resurrect a session removed by an event.
    private val structure = Mutex()
    private val attachSequences = mutableMapOf<String, Long>()
    private var listSequence: Long? = null

    private fun covered(sid: String, seq: Long?, membership: Boolean = false): Boolean {
        if (seq == null) return false
        return (attachSequences[sid]?.let { seq <= it } == true) ||
            (membership && listSequence?.let { seq <= it } == true)
    }

    private fun rememberAttachSequence(sid: String, seq: Long?) {
        if (seq != null) attachSequences[sid] = maxOf(attachSequences[sid] ?: Long.MIN_VALUE, seq)
    }

    /**
     * Each pane's status records and directory as Rex last reported them. Rex sends a change as an
     * event, so a pane is read once and then followed; [statusRead] remembers which ones were.
     */
    private val statusLock = Any()
    private val statusRecords = mutableMapOf<String, Map<String, ProgramRecord>>()
    private val pwds = mutableMapOf<String, String>()
    private val processCwds = mutableMapOf<String, String>()
    private val processHomes = mutableMapOf<String, String>()
    private val foregrounds = mutableMapOf<String, String>()
    private val titleOf = mutableMapOf<String, String>()
    private val statusRead: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The pane the phone shows in each session. Rex has one active tab and pane per session for all
     * its clients, so following Rex's choice made the phone jump wherever the desktop went, and the
     * desktop jump wherever the phone went - each then took the pane the other was on. The phone's
     * place is its own; Rex's focus is left to the desktop.
     */
    private val places = java.util.concurrent.ConcurrentHashMap<String, String>()

    private class StatusReadUpdates {
        val events = mutableSetOf<String>()
        val programRecordIds = mutableSetOf<String>()
        var processCwdChanged = false
    }

    /** During a read, each event replaces only the fields it updated. */
    private val reportedDuringRead = mutableMapOf<String, StatusReadUpdates>()

    /** Wakes the status reader when a pane it has not read yet comes into view. */
    private val statusWake = Channel<Unit>(Channel.CONFLATED)

    private var lastResize: TermSize? = null
    private var preferred: String? = null
    // The runner and terminal retirement can race with a reconnect handshake. Clearing a token
    // must also prevent an abandoned handshake from storing it again.
    private val resumeLock = Any()
    private var reconnectToken: String? = null
    private var abandonedClient: RexClient? = null
    private val ready = CompletableDeferred<Unit>()
    private var runner: Job? = null
    @Volatile private var runnerScope: CoroutineScope? = null

    /** The pane streams being watched now, so coming back can hurry the ones that are redialing. */
    private val streams: MutableSet<TerminalStream> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * True while the control connection in use has told Rex which session this client is on, which
     * is what a data ticket and every pane call need. A pane that starts before that is refused,
     * and then waits out its backoff while the person looks at an empty pane.
     */
    private val attached = MutableStateFlow(false)

    /**
     * Every keystroke, paste and typed text, in the order it was typed. Rex runs `client.key` and
     * `block.event` in order but `terminal.write` whenever it arrives, so two writes sent without
     * waiting can swap places. One sender drains this queue and waits for each reply, which keeps
     * the order, and nothing else waits on it, so input never queues behind another call.
     */
    private val input = Channel<InputCall>(Channel.UNLIMITED)
    private val inputGeneration = java.util.concurrent.atomic.AtomicLong()
    private val inputDispatch = Mutex()

    private class InputCall(val method: String, val payload: JSONObject) {
        var generation: Long = 0
        var connection: RexClient? = null
        val done = CompletableDeferred<Unit>()
    }

    /** Wakes the wait between connection attempts. */
    private val retry = Channel<Unit>(Channel.CONFLATED)
    private val noticeIds = java.util.concurrent.atomic.AtomicLong()

    /** False while nobody can see the screen; the polls wait instead of reading it. */
    private val active = MutableStateFlow(true)

    /**
     * True while background alerts want each pane's status kept current. The status reader then
     * also runs with the screen off - it reads a pane once, after which Rex's events keep it - and
     * the loops that take and size panes still wait for someone to look.
     */
    private val watching = MutableStateFlow(false)

    fun start(scope: CoroutineScope, preferredSessionId: String? = null): Job {
        preferred = preferredSessionId
        runnerScope = scope
        val job = scope.launch {
            var backoff = MIN_BACKOFF_MS
            while (isActive) {
                try {
                    runConnection()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive) break
                    trace("connection ended: " + generateSequence(e as Throwable) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" })
                    // A connection that was up starts over from the shortest wait.
                    if (_state.value.phase == Phase.Live || _state.value.phase == Phase.Reconnecting) backoff = MIN_BACKOFF_MS
                    _state.update {
                        it.copy(
                            phase = if (it.phase == Phase.Live || it.phase == Phase.Reconnecting) Phase.Reconnecting else Phase.Connecting,
                            problem = e.toProblem(),
                        )
                    }
                    // A wrong key or an unconfirmed host key stays wrong until the person changes it.
                    if (e.isFatalConnectionProblem()) {
                        _state.update { it.copy(phase = Phase.Failed) }
                        break
                    }
                    val jitter = if (dialLimiter == null) 0L
                        else kotlin.random.Random.nextLong(0, maxOf(1L, backoff / 4))
                    val woken = withTimeoutOrNull(backoff + jitter) { retry.receive() } != null
                    backoff = if (woken) MIN_BACKOFF_MS else (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }
        runner = job
        return job
    }

    suspend fun awaitReady() {
        ready.await()
    }

    /**
     * Pauses the screen and status polls while the app is in the background, and reads the screen
     * at once when it comes back.
     *
     * Android cuts an app's network soon after it leaves the screen unless a foreground service
     * holds it, so the sockets are often dead on return - and a connection that died quietly looks
     * open until OkHttp's ping notices, half a minute later. Coming back therefore skips any
     * backoff, and checks a connection that still claims to be live with one quick call, replacing
     * it at once when that goes unanswered. That is the wait a pane used to sit through.
     */
    fun setActive(visible: Boolean) {
        val wasVisible = active.value
        active.value = visible
        if (!visible || wasVisible) return
        // A pane stream that is redialing may be stuck on a dial made while the network was cut.
        streams.forEach { it.retryNow() }
        if (_state.value.phase != Phase.Live) {
            // A dial in flight was made while the network may have been cut; start a fresh one.
            if (_state.value.phase == Phase.Connecting || _state.value.phase == Phase.Reconnecting) {
                clientRef.get()?.close()
            }
            retry.trySend(Unit)
            return
        }
        val client = clientRef.get() ?: return
        val scope = runnerScope ?: return
        scope.launch {
            val alive = runCatching { client.call("session.list", null, timeoutMs = LIVENESS_MS) }.isSuccess
            if (!alive && clientRef.get() === client) {
                trace("control connection did not answer after the app came back; reconnecting")
                reconnectNow()
            }
        }
    }

    fun setWatching(on: Boolean) {
        watching.value = on
    }

    /** Skips the rest of the wait before the next connection attempt. Nothing to skip while live. */
    fun retryNow() {
        if (_state.value.phase != Phase.Live) retry.trySend(Unit)
    }

    /**
     * Drops the connection and makes a new one at once: the network it ran on went away, and a
     * socket on a vanished network can take a minute of pings to notice. Rex resumes it.
     */
    fun reconnectNow() {
        clientRef.get()?.close()
        // The pane streams ran on the same network, so they are as dead as the control connection.
        streams.forEach { it.reconnectNow() }
        retry.trySend(Unit)
    }

    fun note(problem: Problem) {
        val notice = Notice(noticeIds.incrementAndGet(), problem)
        _state.update { it.copy(notice = notice) }
    }

    fun dismissNotice(id: Long) {
        _state.update { if (it.notice?.id == id) it.copy(notice = null) else it }
    }

    /**
     * Tears the session down: cancel, then wait for the connection's NonCancellable finally to
     * disown its pane before the socket closes. Suspending, because that wait is a network round
     * trip and callers used to pay for it on the main thread.
     */
    suspend fun stop() {
        val job = runner
        releasedBlocks.clear()
        job?.cancel()
        // A caller may be about to close the transport or replace this host. An elapsed
        // cleanup budget is not proof the old runner has stopped. Abort its control socket
        // to wake pending RPCs, then join the runner before allowing transport disposal.
        if (job != null && withTimeoutOrNull(4_000) { job.join(); true } != true) {
            abandonControl(clientRef.get())
            job.join()
        }
        if (runner === job) runner = null
        clientRef.getAndSet(null)?.close()
        _state.update { it.copy(phase = Phase.Idle, resumed = false) }
    }

    /**
     * Called after the terminal collector stops, without closing the control socket.
     * Unlike Release, navigating away does not mark a pane as explicitly released.
     */
    suspend fun deactivateTerminal() {
        // New UI actions have already been fenced by the coordinator. Do not dispatch queued
        // input from the retired terminal. An RPC already sent cannot be recalled.
        inputGeneration.incrementAndGet()
        val inputClient = clientRef.get()
        val drained = withTimeoutOrNull(2_000) { inputDispatch.withLock { true } } == true
        if (!drained && inputClient != null && clientRef.get() === inputClient) {
            // Abort before waiting for ownership: a key binding may be holding ownership while
            // awaiting the same missing reply.
            abandonControl(inputClient)
            trace("retired terminal: input acknowledgement uncertain; abandoned control client")
        }
        ownership.withLock {
            releaseAllClaims(clientRef.get())
            _state.update { st ->
                st.copy(owning = false, released = st.view?.focusedBlock()?.id?.let { it in releasedBlocks } ?: false)
            }
        }
    }

    /** Caller holds ownership. Release explicit and potentially implicit claims, not other clients' claims. */
    private suspend fun releaseAllClaims(client: RexClient?, keepSession: String? = state.value.activeSessionId) {
        if (possibleScriptClaims) {
            // A Lua key binding can have attached or claimed a different session, including
            // one not yet published by the event collector. Enumerate the SERVER's sessions,
            // not the cached view. Detaching is a no-op for sessions we never joined.
            val confirmed = client != null && sweepScriptClaims(client, keepSession)
            if (!confirmed) {
                abandonControl(client)
                trace("retired scripted client: cross-session release unconfirmed; discarded resume token")
            }
            possibleScriptClaims = false
            possibleImplicitClaims.clear()
            clearTrackedClaim()
            return
        }
        releaseTrackedClaim(client)
        val sessions = possibleImplicitClaims.toList()
        for (sid in sessions) {
            val released = if (client == null) false else withTimeoutOrNull(2_500) {
                repeat(2) {
                    try {
                        // No block_ids: Rex releases every claim this client has in this session,
                        // including claims not yet present in the local view.
                        client.call("session.disown_block", JSONObject().put("session_id", sid), timeoutMs = 1_000)
                        return@withTimeoutOrNull true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RexCallException) {
                        if (e.code == "session_not_found") return@withTimeoutOrNull true
                    } catch (_: Exception) {
                    }
                    delay(100)
                }
                false
            } == true
            if (!released) {
                abandonControl(client)
                trace("retired session $sid: implicit claims unconfirmed; discarded resume token")
                break
            }
        }
        possibleImplicitClaims.clear()
    }

    /**
     * Caller holds ownership, after input/actions are fenced and outstanding calls have settled.
     * Preserve attach_all monitoring and (if it still exists) the selected attachment.
     * The total budget is bounded even for a slow server or a very large session list.
     * A server without detach support, or a malformed/failed response, forces a fresh client.
     */
    private suspend fun sweepScriptClaims(client: RexClient, keepSession: String?): Boolean =
        withTimeoutOrNull(5_000) {
            try {
                val response = client.call("session.list", timeoutMs = 1_500)
                val sessions = response.getJSONArray("sessions")
                if (sessions.length() > 128) return@withTimeoutOrNull false
                val ids = (0 until sessions.length()).map {
                    val id = sessions.getJSONObject(it).get("session_id") as? String
                    require(!id.isNullOrBlank()) { "Invalid session ID in release sweep" }
                    id
                }.distinct()
                // Drop all other individual attachments, without stopping global subscription.
                for (sid in ids) {
                    if (sid == keepSession) continue
                    client.call("session.detach", JSONObject().put("session_id", sid), timeoutMs = 1_200)
                }
                if (keepSession != null && keepSession in ids) {
                    try {
                        client.call("session.disown_block", JSONObject().put("session_id", keepSession),
                            timeoutMs = 1_200)
                    } catch (e: RexCallException) {
                        if (e.code != "session_not_found") throw e
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trace("script release sweep failed: ${e.message}")
                false
            }
        } == true

    private fun clearTrackedClaim() {
        claimEpoch.incrementAndGet()
        ownedBlock = null
        ownedSession = null
        ownerClient = null
        claimConfirmed = false
        lastResize = null
    }

    /** Called under ownership. A successful disown is preferable to any control reconnect. */
    private suspend fun releaseTrackedClaim(client: RexClient?) {
        val block = ownedBlock ?: return
        val sid = ownedSession ?: return
        val released = if (client == null) false else withTimeoutOrNull(2_500) {
            repeat(2) {
                try {
                    client.call(
                        "session.disown_block",
                        JSONObject().put("session_id", sid).put("block_ids", JSONArray().put(block)),
                        timeoutMs = 1_000,
                    )
                    return@withTimeoutOrNull true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RexCallException) {
                    // bad_request can also mean the client is not attached. It is NOT confirmation.
                    if (e.code in setOf("not_found", "session_not_found")) return@withTimeoutOrNull true
                    if (e.code == "bad_request") {
                        // Only treat a bad_request as settled if the authoritative view no longer
                        // contains that pane (a close event may not have arrived yet).
                        try {
                            // A detached block is absent from session.view but still exists.
                            val list = client.call("session.list_blocks",
                                JSONObject().put("session_id", sid), timeoutMs = 500).optJSONArray("blocks")
                            if (list != null && (0 until list.length()).all {
                                    list.optJSONObject(it)?.optNullableString("block_id") != null &&
                                        list.optJSONObject(it)?.optNullableString("block_id") != block
                                }) return@withTimeoutOrNull true
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (missing: RexCallException) {
                            if (missing.code in setOf("not_found", "session_not_found")) return@withTimeoutOrNull true
                        } catch (_: Exception) {
                        }
                    }
                } catch (_: Exception) {
                }
                delay(100)
            }
            false
        } == true
        if (!released) {
            // Rex restores ownership on a resumed client. Never resume a client whose release was
            // not confirmed. The server transfers ownership when it detects the lost connection.
            abandonControl(client)
            trace("retired pane $block: disown unconfirmed; discarded resume token")
        }
        clearTrackedClaim()
    }

    private fun abandonControl(expected: RexClient?) {
        val abandoned = synchronized(resumeLock) {
            val current = clientRef.get()
            if (expected != null && current !== expected) return
            reconnectToken = null
            abandonedClient = current
            attached.value = false
            // Publish the loss before an opener waiting for Live can proceed.
            _state.update { if (it.phase == Phase.Live) it.copy(phase = Phase.Reconnecting, owning = false) else it }
            current
        }
        // An abort also handles a handshake still in progress.
        abandoned?.abort()
        retry.trySend(Unit)
    }

    fun setSize(cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) {
        val next = TermSize(
            cols.coerceIn(20, 400),
            rows.coerceIn(4, 200),
            cellWidthPx.coerceIn(1, 128),
            cellHeightPx.coerceIn(1, 128),
        )
        if (sizeRef.get() != next) {
            sizeRef.set(next)
            lastResize = null
        }
    }

    /**
     * Opens a session on [rememberedBlock], the pane the phone showed there last time, when it
     * still exists; otherwise on the pane Rex has focused. With [windowId] it opens on that tab
     * instead, on its remembered or focused pane. The pane is focused before the view is published,
     * so the terminal never shows another pane first, and one focus call moves the tab and the pane.
     */
    suspend fun openSession(sessionId: String, rememberedBlock: String? = null, windowId: String? = null) {
        val client = liveClient()
        ownership.withLock {
            requireCurrent(client)
            if (ownedSession != sessionId) releaseAllClaims(client)
        }
        structure.withLock {
            requireCurrent(client)
            val reply = mutationCall(client, "session.attach", JSONObject().put("session_id", sessionId))
            requireCurrent(client)
            val fromRex = parseView(reply.payload.getJSONObject("view"))
            if (fromRex.sessionId != sessionId) throw NotReadyException("Rex returned a different session")
            val previous = state.value.views[sessionId]
            // Do not force an older attach view back over a newer accepted view.
            val older = reply.sequence?.let { seq -> attachSequences[sessionId]?.let { seq < it } } == true
            val view = if (previous != null && (older || fromRex.revision < previous.revision)) previous else fromRex
            if (older && previous == null) throw NotReadyException("Session changed while attaching")
            val pane = view.paneToShow(rememberedBlock ?: places[sessionId], windowId)
            if (pane != null) places[sessionId] = pane.id
            val placed = view.placedAt(places[sessionId])
            val removed = previous?.allBlocks()?.map { it.id }.orEmpty()
            rememberAttachSequence(sessionId, reply.sequence)
            preferred = sessionId
            _state.update {
                it.copy(
                    owning = false, released = false, activeSessionId = sessionId, view = placed,
                    views = it.views + (sessionId to placed),
                    sessions = mergeSession(it.sessions, ListedSession(sessionId, placed.label)),
                )
            }
            forgetRemovedBlocks(removed)
            statusWake.trySend(Unit)
        }
    }

    suspend fun createShell(label: String?) {
        val body = JSONObject().put(
            "initial_windows",
            JSONArray().put(
                JSONObject().put(
                    "layout",
                    JSONObject().put(
                        "block",
                        JSONObject().put("flavor", "com.superlogical.terminal.shell"),
                    ),
                ),
            ),
        )
        if (!label.isNullOrBlank()) body.put("label", label.trim())
        val client = liveClient()
        val id = structure.withLock {
            requireCurrent(client)
            val payload = mutationCall(client, "session.create", body).payload
            requireCurrent(client)
            val created = payload.getString("session_id")
            val createdLabel = label?.trim().takeUnless { it.isNullOrEmpty() } ?: created
            _state.update { it.copy(sessions = mergeSession(it.sessions, ListedSession(created, createdLabel))) }
            created
        }
        openSession(id)
    }

    /** Makes a tab and shows it on the phone; the desktop stays on the tab it has. */
    suspend fun newWindow() {
        val sid = requireSession()
        val made = rpc(
            "session.new_window",
            JSONObject()
                .put("session_id", sid)
                .put("focus", false)
                .put(
                    "layout",
                    JSONObject().put(
                        "block",
                        JSONObject().put("flavor", "com.superlogical.terminal.shell"),
                    ),
                ),
        )
        val block = made.optJSONArray("block_ids")?.optString(0)?.takeIf { it.isNotEmpty() } ?: return
        places[sid] = block
        // The view event that announces the tab may already have come; this one surely has it.
        refreshView(sid)
    }

    suspend fun split(vertical: Boolean) {
        val sid = requireSession()
        val anchor = _state.value.view?.focusedBlock()?.id
        val body = JSONObject()
            .put("session_id", sid)
            .put("direction", if (vertical) "vertical" else "horizontal")
            .put("side", "after")
            .put("ratio", 0.5)
            .put("focus", false)
            .put(
                "layout",
                JSONObject().put(
                    "block",
                    JSONObject().put("flavor", "com.superlogical.terminal.shell"),
                ),
            )
        if (anchor != null) body.put("anchor_id", anchor)
        val made = rpc("session.new_split", body)
        // The new pane is shown here; the desktop keeps the focus it has.
        val block = made.optJSONArray("block_ids")?.optString(0)?.takeIf { it.isNotEmpty() } ?: return
        places[sid] = block
        refreshView(sid)
    }

    /**
     * Shows a pane, and so its tab, on the phone. Rex's focus is the desktop's and is not touched:
     * moving it made the desktop follow the phone onto the same pane, and the two then took that
     * pane from each other, resizing it every time.
     */
    suspend fun focusBlock(blockId: String) {
        structure.withLock {
            val sid = requireSession()
            if (_state.value.view?.takeIf { it.sessionId == sid }?.allBlocks()?.none { it.id == blockId } != false) {
                return@withLock
            }
            places[sid] = blockId
            showLocally { it.placedAt(blockId) }
        }
    }

    /** Shows a tab on the phone, on the pane the phone last showed there or the tab's own focus. */
    suspend fun focusWindow(windowId: String) {
        val sid = requireSession()
        val view = _state.value.view ?: return
        val pane = view.paneToShow(places[sid], windowId) ?: return
        focusBlock(pane.id)
    }

    /** Closes a pane, the shown one by default. Closing a session's last pane destroys the session. */
    suspend fun closeBlock(blockId: String? = null) {
        val sid = requireSession()
        val view = _state.value.view?.takeIf { it.sessionId == sid }
        val block = blockId ?: view?.focusedBlock()?.id ?: return
        val blocks = view?.allBlocks()
        if (blocks != null && blocks.size == 1 && blocks[0].id == block) {
            destroySession()
            return
        }
        rpc("block.close", JSONObject().put("session_id", sid).put("block_id", block))
    }

    /** Closes a tab and every pane in it, the shown tab by default. Closing a session's last tab destroys the session. */
    suspend fun closeWindow(windowId: String? = null) {
        val sid = requireSession()
        val view = _state.value.view?.takeIf { it.sessionId == sid }
        val window = windowId ?: view?.activeWindow()?.id
        val windows = view?.windows
        if (window != null && windows != null && windows.size == 1 && windows[0].id == window) {
            destroySession()
            return
        }
        val body = JSONObject().put("session_id", sid)
        if (window != null) body.put("window_id", window)
        rpc("session.close_window", body)
    }

    suspend fun destroySession() {
        val sid = requireSession()
        val client = liveClient()
        structure.withLock {
            requireCurrent(client)
            mutationCall(client, "session.destroy", JSONObject().put("session_id", sid))
            requireCurrent(client)
            dropSession(sid)
        }
        // Its blocks are gone with it; never clear a claim belonging to another session.
        ownership.withLock {
            possibleImplicitClaims -= sid
            if (ownedSession == sid) clearTrackedClaim()
        }
        val next = _state.value.activeSessionId
        if (next != null) openSession(next)
    }

    suspend fun renameSession(label: String) {
        val sid = requireSession()
        rpc("session.set_label", JSONObject().put("session_id", sid).put("label", label))
    }

    suspend fun renameWindow(label: String, windowId: String? = null) {
        val sid = requireSession()
        val window = windowId ?: _state.value.view?.activeWindow()?.id ?: return
        rpc(
            "session.set_window_label",
            JSONObject().put("session_id", sid).put("window_id", window).put("label", label),
        )
    }

    suspend fun renameBlock(label: String, blockId: String? = null) {
        val sid = requireSession()
        val block = blockId ?: _state.value.view?.focusedBlock()?.id ?: return
        rpc(
            "session.set_block_label",
            JSONObject().put("session_id", sid).put("block_id", block).put("label", label),
        )
    }

    /** Types [text] into the shown pane, after everything typed before it. */
    suspend fun sendText(text: String) {
        if (text.isEmpty()) return
        input(write(text)).await()
    }

    /**
     * Keystrokes and mouse reports from the terminal view arrive as UTF-8 bytes. They join the
     * input queue without waiting, so a swipe is never throttled by the caller.
     */
    fun writeBytes(data: ByteArray) {
        if (data.isEmpty()) return
        input(write(String(data, Charsets.UTF_8)))
    }

    /** A view may flush its last bytes after the phone has already selected another pane. */
    fun writeBytesTo(sessionId: String, blockId: String, data: ByteArray) {
        if (data.isNotEmpty()) input(write(String(data, Charsets.UTF_8), sessionId to blockId))
    }

    /** [writeBytes], with a way to wait until Rex has the bytes; for tests. */
    internal fun writeBytesAwaitable(data: ByteArray): CompletableDeferred<Unit> = input(write(String(data, Charsets.UTF_8)))

    /**
     * Sends [file] to a pane with Rex's native upload. [sessionId] and [blockId] fix the target when
     * the file is picked, so moving around the app while it is staged or sent cannot deliver it
     * somewhere else. The flow reports every phase and ends with the final one; cancelling it
     * stops the upload, and a stop after the half-close is reported as [UploadPhase.Uncertain]
     * rather than retried.
     */
    fun upload(
        file: File,
        name: String,
        sessionId: String? = null,
        blockId: String? = null,
    ): Flow<UploadProgress> = channelFlow {
        val sid = sessionId ?: requireSession()
        val block = blockId
            ?: _state.value.view?.focusedBlock()?.id
            ?: throw NotReadyException("No terminal in this window")
        val uploader = FileUpload(
            endpoint,
            httpFactory,
            uploadClientFactory,
            trace,
        )
        uploader.upload(sid, block, file, name) { trySend(it) }
    }.flowOn(Dispatchers.IO)

    suspend fun paste(text: String) {
        if (text.isEmpty()) return
        val (sid, block) = requireBlock()
        input(
            InputCall(
                "block.event",
                JSONObject()
                    .put("session_id", sid)
                    .put("block_id", block)
                    .put("event", JSONObject().put("type", "paste").put("payload", JSONObject().put("text", text))),
            ),
        ).await()
    }

    suspend fun sendKey(
        code: String,
        mods: String = "",
        text: String = "",
        codepoint: Int = text.firstCodePoint(),
        consumedMods: String = "",
    ) {
        val (sid, block) = requireBlock()
        input(
            InputCall(
                "client.key",
                JSONObject()
                    .put("session_id", sid)
                    .put("block_id", block)
                    .put(
                        "key",
                        JSONObject()
                            .put("key", code)
                            .put("mods", mods)
                            .put("consumed_mods", consumedMods)
                            .put("text", text)
                            .put("unshifted_codepoint", codepoint)
                            .put("composing", false)
                            .put("action", "press"),
                    ),
            ),
        ).await()
    }

    private fun write(text: String, target: Pair<String, String> = requireBlock()): InputCall {
        val (sid, block) = target
        return InputCall(
            TERMINAL_WRITE,
            JSONObject().put("session_id", sid).put("block_id", block).put("args", JSONObject().put("data", text)),
        )
    }

    /** Queues [call] behind everything typed before it; the result completes once Rex has it. */
    private fun input(call: InputCall): CompletableDeferred<Unit> {
        val client = clientRef.get() ?: throw NotReadyException("Not connected yet")
        if (!attached.value || state.value.phase != Phase.Live) throw NotReadyException("Not connected yet")
        // Bind queued input to the exact control client as well as the terminal generation.
        // An enqueue racing the old connection's final drain must never reach a new client.
        call.connection = client
        call.generation = inputGeneration.get()
        input.trySend(call)
        return call.done
    }

    /**
     * Sends queued input one call at a time, each after the reply to the one before. Writes to the
     * same pane that queued up while the last call was out go together as one write: a swipe over a
     * full-screen program makes a report per row, and one round trip each held a fling for seconds
     * over a tailnet. The bytes keep their order, so this changes nothing the program sees.
     */
    private suspend fun inputLoop(client: RexClient) {
        val limit = checkNotNull(client.welcome).maxMessageBytes
        var held: InputCall? = null
        while (true) {
            val first = held ?: input.receive()
            held = null
            val batch = arrayListOf(first)
            if (first.isWrite()) {
                var length = first.data().length.toLong()
                while (length < limit) {
                    val next = input.tryReceive().getOrNull() ?: break
                    if (next.connection === first.connection && next.generation == first.generation &&
                        next.isWrite() && next.target() == first.target()) {
                        batch += next
                        length += next.data().length
                    } else {
                        // A key or a paste, or another pane: it goes after this batch, in its turn.
                        held = next
                        break
                    }
                }
            }
            try {
                inputDispatch.withLock {
                    fun current() = first.connection === client &&
                        clientRef.get() === client && attached.value &&
                        first.generation == inputGeneration.get()
                    if (!current()) throw NotReadyException("Terminal input was cancelled by navigation")
                    if (first.isWrite()) {
                        val text = if (batch.size == 1) first.data() else batch.joinToString("") { it.data() }
                        client.writeTerminal(first.payload, text, ::current)
                    } else if (first.method == "client.key") {
                        // Configured Lua may mutate attachments/claims in ANY session; the
                        // reply's handled flag is not proof that no such mutation happened.
                        ownership.withLock {
                            if (!current()) throw NotReadyException("Terminal input was cancelled by navigation")
                            possibleScriptClaims = true
                            mutationCall(client, first.method, first.payload)
                        }
                    } else {
                        client.call(first.method, first.payload)
                    }
                }
                batch.forEach { it.done.complete(Unit) }
            } catch (e: CancellationException) {
                batch.forEach { it.done.completeExceptionally(e) }
                held?.done?.completeExceptionally(e)
                throw e
            } catch (e: Exception) {
                batch.forEach { it.done.completeExceptionally(e) }
            }
        }
    }

    private fun InputCall.isWrite() = method == TERMINAL_WRITE

    private fun InputCall.target() = payload.optString("session_id") to payload.optString("block_id")

    private fun InputCall.data(): String = payload.optJSONObject("args")?.optString("data").orEmpty()

    private suspend fun runConnection() {
        val client = clientFactory()
        val token = synchronized(resumeLock) {
            abandonedClient = null
            clientRef.set(client)
            reconnectToken
        }
        // The last failure stays on screen while the next attempt runs: a picker that only says
        // "connecting" while a tunnel is down gives no way to tell retrying from hanging.
        _state.update {
            it.copy(phase = Phase.Connecting, endpointLabel = endpoint.label())
        }
        try {
            val welcome = if (dialLimiter == null) client.connect(endpoint, token)
                else dialLimiter.withPermit { client.connect(endpoint, token) }
            synchronized(resumeLock) {
                if (abandonedClient === client) throw ConnectionDroppedException("Client retired during handshake", null)
                reconnectToken = welcome.reconnectToken
            }
            // The previous runner has stopped, but an old UI request may still be unwinding.
            // Reset structural ordering under the same lock used to commit snapshots.
            structure.withLock {
                attachSequences.clear()
                listSequence = null
            }
            // Events sent while the connection was down are lost, so every pane is read again.
            synchronized(statusLock) {
                statusRead.clear()
                statusRecords.clear()
                pwds.clear()
                processCwds.clear()
                processHomes.clear()
                foregrounds.clear()
                titleOf.clear()
                reportedDuringRead.clear()
                _state.update {
                    it.copy(clientId = welcome.clientId, resumed = welcome.resumed,
                        view = null, views = emptyMap(), blockStatus = emptyMap(),
                        directories = emptyMap(), programs = emptyMap(), titles = emptyMap(),
                        statusKnown = emptySet(), owning = false)
                }
            }
            coroutineScope {
                val bootstrapped = CompletableDeferred<Long?>()
                launch(start = CoroutineStart.UNDISPATCHED) {
                    client.events.collect { event ->
                        val snapshotSequence = bootstrapped.await()
                        val eventSequence = event.sequence
                        // The server may deliver events before the bootstrap response. Its snapshot
                        // already includes events at or below the response sequence.
                        if (snapshotSequence != null && eventSequence != null &&
                            eventSequence <= snapshotSequence) return@collect
                        try {
                            structure.withLock {
                                requireCurrent(client)
                                onEvent(client, event.payload, event.sequence)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // A failed structural update cannot leave the monitor live with an
                            // indefinitely stale view. Reconnect and obtain a fresh snapshot.
                            throw ConnectionDroppedException("Event reconciliation failed: ${e.message}", e)
                        }
                    }
                }
                val snapshotSequence = try {
                    structure.withLock { bootstrap(client) }
                } catch (e: Exception) {
                    // The server may have partially established attachments before failing.
                    // The bootstrap contract requires a fresh client, not a resumed one.
                    abandonControl(client)
                    throw e
                }
                synchronized(resumeLock) {
                    if (abandonedClient === client) throw ConnectionDroppedException("Client retired during bootstrap", null)
                    attached.value = true
                    _state.update { it.copy(phase = Phase.Live, problem = null) }
                }
                bootstrapped.complete(snapshotSequence)
                if (!ready.isCompleted) ready.complete(Unit)
                streams.forEach { it.retryNow() }
                // Framing a long transcript includes JSON escaping and UTF-8 sizing.
                launch(Dispatchers.Default) { inputLoop(client) }
                launch { loadSessionViews(_state.value.sessions.map { it.id }, skip = _state.value.activeSessionId) }
                launch { statusLoop() }
                val cause = client.awaitClosed()
                throw ConnectionDroppedException(cause?.message ?: "Control connection dropped", cause)
            }
        } finally {
            attached.value = false
            _state.update { if (it.phase == Phase.Live) it.copy(phase = Phase.Reconnecting, owning = false) else it }
            withContext(NonCancellable) {
                try {
                    ownership.withLock { releaseAllClaims(client, keepSession = null) }
                } catch (_: Exception) {
                    abandonControl(client)
                }
            }
            client.close()
            synchronized(resumeLock) {
                if (clientRef.get() === client) clientRef.set(null)
            }
            // Input typed for this connection is not replayed on the next one: the pane may be gone.
            while (true) {
                val left = input.tryReceive().getOrNull() ?: break
                left.done.completeExceptionally(ConnectionDroppedException("Connection dropped before the input was sent", null))
            }
            lastResize = null
        }
    }

    private suspend fun bootstrap(client: RexClient): Long? {
        // 'all' adds block events - a program's status, the shell's directory - which the screen
        // would otherwise have to poll for, one round trip each.
        val body = JSONObject().put("event_scope", "all")
        val preferredId = preferred
        if (!preferredId.isNullOrBlank()) body.put("preferred_session_id", preferredId)
        val reply = client.callWithSequence("session.bootstrap", body)
        val payload = reply.payload
        val sessions = parseSessions(payload.optJSONObject("attach_all")?.optJSONArray("sessions"))
        val selected = payload.optJSONObject("selected_session")
        val view = selected?.optJSONObject("view")?.let { parseView(it) }?.let { it.placedAt(places[it.sessionId]) }
        val active = view?.sessionId ?: selected?.optJSONObject("session")?.optNullableString("session_id")
        _state.update {
            it.copy(
                sessions = sessions,
                activeSessionId = active,
                view = view,
                views = if (view != null && view.sessionId.isNotEmpty()) it.views + (view.sessionId to view) else it.views,
            )
        }
        preferred = active
        listSequence = reply.sequence
        if (view != null) rememberAttachSequence(view.sessionId, reply.sequence)
        return reply.sequence
    }

    /**
     * Fetches the views of [ids], so the home can name their tabs before they are opened.
     * Runs after the connection becomes live; different hosts load independently.
     * session.view neither attaches nor moves the desktop's focus.
     */
    private suspend fun loadSessionViews(ids: List<String>, skip: String? = null) {
        // The structure lock serializes snapshots within a host. Do not queue every view in
        // front of a user opening a pane. Different hosts still load concurrently.
        for (id in ids) {
            if (id == skip) continue
            try {
                refreshView(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                trace("view $id unavailable: ${e.message}")
            }
        }
    }

    /** Caller holds structure; all structural events are consumed in wire order. */
    private suspend fun onEvent(client: RexClient, event: JSONObject, seq: Long?) {
        when (event.optString("type")) {
            "session_created" -> {
                val session = event.optJSONObject("payload")?.optJSONObject("session") ?: return
                val id = session.optNullableString("session_id") ?: return
                if (covered(id, seq, membership = true)) return
                val label = session.optNullableString("label") ?: shortId(id)
                _state.update { it.copy(sessions = mergeSession(it.sessions, ListedSession(id, label))) }
                refreshViewLocked(client, id)
            }
            "session_destroyed" -> {
                val id = event.optJSONObject("payload")?.optNullableString("session_id")
                    ?: event.optNullableString("session_id")
                    ?: return
                if (!covered(id, seq, membership = true)) {
                    dropSession(id)
                }
            }
            "session_moved" -> {
                if (seq == null || listSequence?.let { seq > it } != false) refreshSessionListLocked(client)
            }
            "session_event" -> {
                val payload = event.optJSONObject("payload") ?: return
                val sid = payload.optNullableString("session_id") ?: return
                val inner = payload.optJSONObject("event") ?: return
                onSessionEvent(client, sid, inner, seq)
            }
        }
    }

    private suspend fun onSessionEvent(client: RexClient, sid: String, event: JSONObject, seq: Long?) {
        val payload = event.optJSONObject("payload") ?: JSONObject()
        val type = event.optString("type")
        // A layout snapshot does not contain program status, directory or title. Those events
        // must not be suppressed by the layout watermark.
        if (type == "block_event") {
            if (state.value.sessions.any { it.id == sid }) onBlockEvent(payload)
            return
        }
        if (covered(sid, seq, membership = type == "session_destroyed" || type == "session_label_changed")) return
        when (type) {
            "session_view_changed" -> {
                val revision = payload.optLong("revision")
                val known = _state.value.views[sid]?.revision ?: -1
                if (revision > known) refreshViewLocked(client, sid)
            }
            // A queued label event can precede a view we already hold. Ask for the current
            // view instead of overwriting its label with that event's older payload.
            "session_label_changed" -> refreshViewLocked(client, sid)
            "session_destroyed" -> dropSession(sid)
            "block_closed" -> {
                val closed = payload.optNullableString("block_id") ?: event.optNullableString("block_id")
                if (closed != null) {
                    ownership.withLock {
                        if (ownedBlock == closed && ownedSession == sid) clearTrackedClaim()
                    }
                    releasedBlocks -= closed
                }
                refreshViewLocked(client, sid)
            }
            // Which client owns a pane decides its size, so a change here redraws it as owned or not.
            "block_owner_changed", "window_closed", "window_created", "active_window_changed" ->
                refreshViewLocked(client, sid)
        }
    }

    /** A pane's own news: a program's status, or the directory its shell moved to. */
    private fun onBlockEvent(event: JSONObject) {
        val block = event.optNullableString("block_id") ?: return
        val body = event.optJSONObject("payload") ?: return
        val name = event.optString("name")
        synchronized(statusLock) {
            val reported = reportedDuringRead[block]
            when (name) {
                "program_status_changed" -> {
                    statusRecords[block] = applyStatusEvent(statusRecords[block].orEmpty(), body)
                    reported?.programRecordIds?.add(body.optNullableString("id") ?: "")
                }
                "program_status_removed" -> {
                    val ids = body.optJSONArray("ids") ?: return
                    val removed = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) }
                    statusRecords[block] = statusRecords[block].orEmpty() - removed.toSet()
                    reported?.programRecordIds?.addAll(removed)
                }
                "pwd_changed" -> {
                    val pwd = reportedPwd(body)
                    if (pwd == null) pwds -= block else pwds[block] = pwd
                }
                "process_changed" -> {
                    val program = foregroundProgram(body)
                    if (program == null) foregrounds -= block else foregrounds[block] = program
                    processCwd(body)?.let {
                        processCwds[block] = it
                        reported?.processCwdChanged = true
                    }
                }
                "title_changed" -> {
                    val title = programTitle(body)
                    if (title == null) titleOf -= block else titleOf[block] = title
                }
                else -> return
            }
            reported?.events?.add(name)
            publishStatus()
        }
    }

    private fun reportedPwd(body: JSONObject): String? {
        val pwd = body.optNullableString("pwd")?.takeIf { it.isNotBlank() } ?: return null
        if (!pwd.startsWith("file:", ignoreCase = true)) return pwd
        return try {
            URI(pwd).path?.takeIf { it.isNotEmpty() }
        } catch (_: URISyntaxException) {
            null
        }
    }

    private fun processCwd(body: JSONObject): String? =
        body.optJSONObject("foreground")?.optNullableString("cwd")?.takeIf { it.isNotBlank() }

    private fun publishStatus() = synchronized(statusLock) {
        _state.update { st ->
            val visible = st.views.values.flatMap { it.allBlocks() }.map { it.id }.toSet()
            val summary = LinkedHashMap<String, ProgramRecord>()
            for ((block, records) in statusRecords) if (block in visible) {
                summarizeStatus(records.values.toList())?.let { summary[block] = it }
            }
            // A program that reported itself names the pane; otherwise the foreground process does.
            val programs = LinkedHashMap<String, String>()
            for (block in statusRecords.keys + foregrounds.keys) {
                paneProgram(summary[block], foregrounds[block])?.let { programs[block] = it }
            }
            val directories = processCwds.mapValuesTo(LinkedHashMap()) { (block, path) ->
                WorkingDirectory(path, processHomes[block])
            }
            // The shell can report a remote path. Reuse the local home only for a matching cwd.
            for ((block, path) in pwds) {
                val native = directories[block]
                val home = native?.home?.takeIf { native.path.trimEnd('/') == path.trimEnd('/') }
                directories[block] = WorkingDirectory(path, home)
            }
            st.copy(
                blockStatus = summary,
                directories = directories.filterKeys { it in visible },
                programs = programs.filterKeys { it in visible },
                titles = titleOf.filterKeys { it in visible },
                statusKnown = statusRead.intersect(visible),
            )
        }
    }

    private fun forgetRemovedBlocks(blocks: Collection<String>) = synchronized(statusLock) {
        val visible = _state.value.views.values.flatMap { it.allBlocks() }.map { it.id }.toSet()
        for (block in blocks) {
            if (block in visible) continue
            statusRead -= block
            statusRecords -= block
            pwds -= block
            processCwds -= block
            processHomes -= block
            foregrounds -= block
            titleOf -= block
            reportedDuringRead -= block
            releasedBlocks -= block
        }
        publishStatus()
    }

    private fun dropSession(id: String) {
        val removed = _state.value.views[id]?.allBlocks()?.map { it.id }.orEmpty()
        attachSequences.remove(id)
        _state.update {
            val rest = it.sessions.filter { s -> s.id != id }
            val view = if (it.view?.sessionId == id) null else it.view
            it.copy(
                sessions = rest,
                views = it.views - id,
                view = view,
                activeSessionId = if (it.activeSessionId == id) rest.firstOrNull()?.id else it.activeSessionId,
            )
        }
        places.remove(id)
        forgetRemovedBlocks(removed)
    }

    private suspend fun refreshSessionListLocked(client: RexClient) {
        // attach_all explicitly documents the response sequence as the membership snapshot
        // watermark. It preserves existing individual attachments.
        val reply = client.callWithSequence("session.attach_all", JSONObject().put("event_scope", "all"))
        requireCurrent(client)
        val sessions = parseSessions(reply.payload.optJSONArray("sessions"))
        val ids = sessions.map { it.id }.toSet()
        val oldIds = _state.value.sessions.map { it.id }
        oldIds.filter { it !in ids }.forEach(::dropSession)
        listSequence = reply.sequence?.let { maxOf(listSequence ?: Long.MIN_VALUE, it) } ?: listSequence
        _state.update { st ->
            val labels = sessions.associate { it.id to it.label }
            val views = st.views.mapValues { (id, view) -> view.copy(label = labels[id] ?: view.label) }
            st.copy(sessions = sessions, views = views, view = st.view?.let { views[it.sessionId] })
        }
        // Already holding structure: do not launch child requests that need this same mutex.
        for (session in sessions) if (session.id !in state.value.views) refreshViewLocked(client, session.id)
    }

    private suspend fun refreshView(sid: String) {
        val client = liveClient()
        structure.withLock {
            requireCurrent(client)
            if (state.value.sessions.any { it.id == sid }) refreshViewLocked(client, sid)
        }
    }

    private suspend fun refreshViewLocked(client: RexClient, sid: String) {
        val viewPayload = try {
            client.call("session.view", JSONObject().put("session_id", sid))
        } catch (e: RexCallException) {
            if (e.code == "session_not_found" || e.code == "not_found") {
                requireCurrent(client)
                trace("session $sid: ${e.code} during refreshView; dropping")
                dropSession(sid)
                return
            }
            throw e
        }
        requireCurrent(client)
        val view = parseView(viewPayload)
        if (view.sessionId != sid || state.value.sessions.none { it.id == sid }) return
        applyView(view)
    }

    /**
     * Mirrors a focus change the server just accepted. The change carries the revision the call
     * returned, so a view fetched before it cannot overwrite it, while any later change still does.
     */
    private fun showLocally(change: (SessionView) -> SessionView?) {
        _state.update { st ->
            val next = st.view?.let(change) ?: return@update st
            st.copy(view = next, views = st.views + (next.sessionId to next))
        }
    }

    private fun applyView(fromRex: SessionView) {
        if (fromRex.sessionId.isEmpty()) return
        val previous = state.value.views[fromRex.sessionId]
        if (previous != null && fromRex.revision < previous.revision) return
        if (state.value.sessions.none { it.id == fromRex.sessionId }) return
        if (fromRex.allBlocks().any { it.id !in statusRead }) statusWake.trySend(Unit)
        // A pane the phone was on that has closed gives the place back to Rex's choice.
        val place = places[fromRex.sessionId]
        if (place != null && fromRex.allBlocks().none { it.id == place }) places.remove(fromRex.sessionId)
        val view = fromRex.placedAt(places[fromRex.sessionId])
        val oldBlocks = _state.value.views[view.sessionId]?.allBlocks()?.map { it.id }.orEmpty()
        _state.update {
            val known = it.views[view.sessionId]?.revision ?: -1
            if (view.revision < known || it.sessions.none { session -> session.id == view.sessionId }) return@update it
            val views = it.views + (view.sessionId to view)
            val active = it.activeSessionId == view.sessionId || it.activeSessionId == null
            it.copy(
                views = views,
                view = if (active) view else it.view,
                activeSessionId = it.activeSessionId ?: view.sessionId,
                sessions = mergeSession(it.sessions, ListedSession(view.sessionId, view.label)),
            )
        }
        forgetRemovedBlocks(oldBlocks)
    }

    /**
     * The shown pane's bytes, for as long as this flow is collected: Rex's snapshot of it first,
     * then its output as it comes. Taking the pane, so Rex sizes it for this phone, and sizing it
     * happen here too, because all three belong to watching it. Ending the collection stops it.
     */
    fun watchPane(blockId: String): Flow<TerminalFeed> = flow {
        if (blockId.isBlank()) return@flow
        var backoff = MIN_BACKOFF_MS
        var targetSession = _state.value.activeSessionId
        while (true) {
            // A data connection needs a ticket from the control connection: while that one is down,
            // asking for a pane only spins. This waits for it to come back.
            val live = _state.first {
                it.phase == Phase.Live && (it.activeSessionId == null ||
                    targetSession?.let { sid -> it.activeSessionId != sid } == true ||
                    it.view?.sessionId == it.activeSessionId)
            }
            val sid = live.activeSessionId
            if (targetSession != null && sid != targetSession) return@flow
            if (sid == null) {
                // Nothing to watch until a session is open; the connection may still be coming up.
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(PANE_RETRY_MAX_MS)
                continue
            }
            targetSession = sid
            val view = live.view ?: return@flow
            if (view.sessionId != sid || view.allBlocks().none { it.id == blockId }) return@flow
            try {
                coroutineScope {
                    // The picture is what the person is waiting for, so its stream is asked for at
                    // once; taking the pane and sizing it run beside it rather than in front of it.
                    // All three wait for the connection to be attached, though: that is what a
                    // ticket and a pane call need, and a refusal here costs the stream its whole
                    // retry cycle - the wait a pane used to sit through after the app came back.
                    attached.first { it }
                    val ownerJob = launch {
                        // A pane is taken on sight, unless the user handed this one back: then it
                        // stays the desktop's until they ask for it again - every time it is shown.
                        if (blockId in releasedBlocks) {
                            if (_state.value.owning || !_state.value.released) markReleased()
                        } else {
                            if (_state.value.released) _state.update { it.copy(released = false) }
                            ensureOwned(sid, blockId)
                        }
                        launch { sizeLoop(sid, blockId) }
                        ownershipLoop(sid, blockId)
                    }
                    val stream = TerminalStream(endpoint, httpFactory, trace) { ticket(sid, blockId) }
                    streams += stream
                    try {
                        stream.feeds().collect { emit(it) }
                    } finally {
                        ownerJob.cancel()
                        streams -= stream
                        stream.close()
                    }
                }
            } catch (e: CancellationException) {
                trace("pane $blockId: no longer watched")
                throw e
            } catch (e: DroppedStream) {
                trace("pane $blockId: ${e.message}")
                // A closed pane ends its stream with a fatal close (4000 / REJECT_CLOSED);
                // that is normal when closing a pane, not a problem to warn about or retry.
                if (e.fatal) return@flow
                note(e.toProblem())
            } catch (e: RexCallException) {
                trace("pane $blockId: ${e.code} ${e.message}")
                // The pane or its session is gone; watching it again cannot help.
                if (e.code == "not_found" || e.code == "session_not_found") return@flow
                note(e.toProblem())
            } catch (e: Exception) {
                trace("pane $blockId: ${e.javaClass.simpleName}: ${e.message}")
                note(e.toProblem())
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(PANE_RETRY_MAX_MS)
        }
    }

    /** Applies the phone's size to the pane whenever it changes, while this phone owns it. */
    private suspend fun sizeLoop(sid: String, blockId: String) {
        while (true) {
            val size = sizeRef.get()
            // A released pane is the desktop's, at the desktop's size. Sending ours would resize it
            // behind the user's back, which is the one thing release promises not to do.
            if (blockId in releasedBlocks || !_state.value.owning ||
                _state.value.activeSessionId != sid || _state.value.view?.focusedBlock()?.id != blockId) {
                delay(RELEASE_WAIT_MS)
                continue
            }
            if (lastResize != size) {
                try {
                    rpc(
                        "com.superlogical.terminal.resize",
                        JSONObject().put("session_id", sid).put("block_id", blockId).put(
                            "args",
                            JSONObject()
                                .put("columns", size.cols)
                                .put("rows", size.rows)
                                .put("cell_width_px", size.cellWidthPx)
                                .put("cell_height_px", size.cellHeightPx),
                        ),
                    )
                    lastResize = size
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Nothing else starts this loop again, so it must not end here. A call cut short by
                    // a dropped connection waits for the next one, which forgets lastResize and so
                    // sends the size again; one Rex turned down is tried again in a moment.
                    if (attached.value) delay(RESIZE_RETRY_MS) else attached.first { it }
                    continue
                }
            }
            // setSize forgets lastResize; nothing else changes it, so this is the wait for a new size.
            while (lastResize == size) delay(100)
        }
    }

    /**
     * A one-time ticket for a new stream on this pane, once the connection has attached: asked for
     * before that, Rex refuses it, and the stream then waits out its backoff while the pane stays
     * empty - the wait a pane used to sit through after the app came back.
     */
    private suspend fun ticket(sid: String, blockId: String): String {
        attached.first { it }
        val payload = rpc(
            "data.connect",
            JSONObject()
                .put("session_id", sid)
                .put("block_id", blockId)
                .put("data_ref_id", "terminal")
                .put("subprotocol", TerminalStream.PROTOCOL),
        )
        return payload.getString("ticket")
    }

    private suspend fun ensureOwned(sid: String, block: String) {
        ownership.withLock {
            liveClient()
            if (state.value.activeSessionId != sid) throw NotReadyException("Terminal session changed")
            if (block in releasedBlocks) {
                markReleased()
                return@withLock
            }
            if (ownedBlock == block && ownedSession == sid && claimConfirmed) {
                markOwned()
                return@withLock
            }
            takePaneLocked(sid, block)
        }
    }

    /** Takes the pane, after which Rex applies this phone's size to it instead of the old owner's. */
    private suspend fun takePane(sid: String, block: String) {
        ownership.withLock { takePaneLocked(sid, block) }
    }

    /** Caller holds [ownership]. */
    private suspend fun takePaneLocked(sid: String, block: String) {
        if (block in releasedBlocks) {
            markReleased()
            return
        }
        val client = liveClient()
        if (state.value.activeSessionId != sid) throw NotReadyException("Terminal session changed")
        if (ownedBlock != block || ownedSession != sid) {
            releaseAllClaims(client, keepSession = sid)
        }
        requireCurrent(client)
        if (state.value.phase != Phase.Live || state.value.activeSessionId != sid) {
            throw NotReadyException("Retired terminal target")
        }
        // Record the claim before dispatch. A timeout or cancellation cannot prove that Rex did
        // not process own_block; retirement must still attempt to disown this exact pane.
        claimEpoch.incrementAndGet()
        ownedBlock = block
        ownedSession = sid
        ownerClient = client.welcome?.clientId
        claimConfirmed = false
        mutationCall(
            client, "session.own_block",
            JSONObject()
                .put("session_id", sid)
                .put("block_ids", JSONArray().put(block))
                .put("mode", "take"),
        )
        if (block in releasedBlocks) {
            releaseTrackedClaim(client)
            markReleased()
            return
        }
        claimConfirmed = true
        claimEpoch.incrementAndGet()
        lastResize = null
        markOwned()
    }

    /**
     * Hands the shown pane back to the desktop, and stops taking it back: the desktop then gives it
     * its own size and keyboard. The stream stays open, so the phone keeps showing the pane. The
     * release outlives this screen; it belongs to the pane until Take over.
     */
    suspend fun releasePane() {
        val (sid, block) = requireBlock()
        trace("pane $block: release asked")
        // Marked before the lock, so an own_block already in flight sees it and gives the pane back.
        releasedBlocks.add(block)
        markReleased()
        ownership.withLock {
            if (possibleScriptClaims || possibleImplicitClaims.isNotEmpty()) {
                releaseAllClaims(clientRef.get(), keepSession = sid)
            } else if (ownedBlock == block && ownedSession == sid) {
                releaseTrackedClaim(clientRef.get())
            } else {
                // No tracked claim on this pane; explicitly leaving its line is still safe.
                rpc("session.disown_block", JSONObject().put("session_id", sid)
                    .put("block_ids", JSONArray().put(block)))
            }
            lastResize = null
            markReleased()
        }
    }

    /** Takes a released pane back, and starts keeping it at this phone's size again. */
    suspend fun takeOver() {
        val (sid, block) = requireBlock()
        trace("pane $block: take over asked")
        releasedBlocks.remove(block)
        takePane(sid, block)
    }

    private fun markOwned() {
        trace("pane: owned")
        _state.update { it.copy(owning = true, released = false) }
    }

    private fun markReleased() {
        if (!_state.value.released) trace("pane: released")
        _state.update { it.copy(owning = false, released = true) }
    }

    /**
     * Keeps the pane's ownership honest. A pane the phone has not got yet is taken. A pane the phone
     * had and the desktop then took is left to the desktop: the desktop takes a pane when its own
     * window is focused, and taking it back made the two trade it every few seconds, each trade a
     * resize that left the program's prompt half drawn. The phone then shows the desktop's screen,
     * like a released pane, and Take over asks for it again.
     */
    private data class OwnerProbe(
        val client: RexClient,
        val epoch: Long,
        val hadIt: Boolean,
        val ownedBy: String?,
    )

    private fun probeStillCurrent(probe: OwnerProbe, sid: String, block: String): Boolean {
        val st = state.value
        return clientRef.get() === probe.client && claimEpoch.get() == probe.epoch &&
            attached.value && st.phase == Phase.Live && st.activeSessionId == sid &&
            st.view?.takeIf { it.sessionId == sid }?.allBlocks()?.any { it.id == block } == true &&
            block !in releasedBlocks
    }

    private suspend fun ownershipLoop(sid: String, blockId: String) {
        var wait = 0L
        while (true) {
            active.first { it }
            if (blockId in releasedBlocks) {
                if (state.value.activeSessionId == sid && state.value.view?.focusedBlock()?.id == blockId) {
                    if (state.value.owning || !state.value.released) markReleased()
                }
                delay(OWNERSHIP_CHECK_MS)
                continue
            }
            val probe = ownership.withLock {
                val client = clientRef.get()
                if (client == null || !attached.value || state.value.phase != Phase.Live ||
                    state.value.activeSessionId != sid) null
                else OwnerProbe(client, claimEpoch.get(), state.value.owning, ownerClient)
            }
            if (probe == null) {
                delay(OWNERSHIP_CHECK_MS)
                continue
            }
            val mine = probe.client.welcome?.clientId
            val owner = ownerOnServer(sid, blockId)
            val take = ownership.withLock {
                if (!probeStillCurrent(probe, sid, blockId)) return@withLock false
                if (owner != null && mine != null) {
                    val owning = owner == Owner.Client(mine)
                    if (state.value.owning != owning) _state.update { it.copy(owning = owning) }
                }
                when {
                    owner == null || mine == null || owner == Owner.Client(mine) -> {
                        wait = 0L
                        false
                    }
                    owner is Owner.Client && probe.hadIt && probe.ownedBy == mine -> {
                        // Losing current ownership does NOT remove our queued claim on Rex.
                        // Actually disown it; otherwise the phone can regain it after navigation.
                        trace("pane $blockId: taken by ${owner.id}; relinquishing claim")
                        releasedBlocks.add(blockId)
                        if (ownedBlock == blockId && ownedSession == sid) releaseTrackedClaim(probe.client)
                        markReleased()
                        wait = 0L
                        false
                    }
                    else -> true
                }
            }
            if (take) {
                delay(wait)
                wait = if (wait == 0L) FIRST_TAKE_BACK_MS else (wait * 2).coerceAtMost(TAKE_BACK_MAX_MS)
                try {
                    ownership.withLock {
                        if (probeStillCurrent(probe, sid, blockId)) takePaneLocked(sid, blockId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trace("pane $blockId: take retry failed: ${e.message}")
                }
            }
            delay(OWNERSHIP_CHECK_MS)
        }
    }

    /** The terminal's authoritative owner, or null if its control link could not be queried. */
    private suspend fun ownerOnServer(sid: String, blockId: String): Owner? {
        return try {
            val owner = rpc("com.superlogical.terminal.size",
                JSONObject().put("session_id", sid).put("block_id", blockId)).optNullableString("owner")
            if (owner == null) Owner.Nobody else Owner.Client(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private sealed interface Owner {
        data object Nobody : Owner
        data class Client(val id: String) : Owner
    }

    private suspend fun disownQuietly() {
        ownership.withLock { releaseAllClaims(clientRef.get()) }
    }

    /**
     * Reads each pane's status and directory once, the first time it is in a known view; after that
     * Rex's events keep them current. Over a slow tailnet every call is a round trip, so polling
     * them used to fill the one control connection and push the user's own calls back by seconds.
     */
    private suspend fun statusLoop() {
        while (true) {
            combine(active, watching) { visible, watched -> visible || watched }.first { it }
            // Retry missing views as well as missing status reads. An initial view failure
            // must not leave a host's session absent until the next reconnect.
            val missing = _state.value.let { st -> st.sessions.map { it.id }.filter { it !in st.views } }
            if (missing.isNotEmpty()) loadSessionViews(missing)
            val state = _state.value
            val shown = state.view?.sessionId
            // The shown session first: those are the panes a person is about to look at.
            val order = state.views.entries.sortedBy { if (it.key == shown) 0 else 1 }
            var read = false
            for ((sid, view) in order) {
                for (block in view.allBlocks()) {
                    if (block.id in statusRead) continue
                    if (block.creator != null && block.creator != "com.superlogical.terminal") {
                        statusRead += block.id
                        read = true
                        continue
                    }
                    readStatus(sid, block.id)
                    read = true
                }
            }
            if (read) publishStatus()
            // New panes appear with a view; the wait ends early when one does.
            withTimeoutOrNull(STATUS_IDLE_MS) { statusWake.receive() }
        }
    }

    /**
     * One pane's first read: what its program reports, where its shell is, what runs in front and
     * what title it set. The four are asked together; after this, events keep each of them current.
     */
    private suspend fun readStatus(sid: String, block: String) {
        val reported = StatusReadUpdates()
        synchronized(statusLock) { reportedDuringRead[block] = reported }
        fun args() = JSONObject().put("session_id", sid).put("block_id", block).put("args", JSONObject())
        try {
            coroutineScope {
                val status = async { rpc("com.superlogical.terminal.program_status", args()) }
                val pwd = async { rpc("com.superlogical.terminal.pwd", args()) }
                val process = async { runCatching { rpc("com.superlogical.terminal.process", args()) }.getOrNull() }
                val title = async { runCatching { rpc("com.superlogical.terminal.title", args()) }.getOrNull() }
                val records = parseProgramRecords(status.await()).associateBy { it.id }
                val dir = reportedPwd(pwd.await())
                val foreground = process.await()
                val titleReply = title.await()
                // An event that landed while this was in flight is newer than the answer; it wins.
                synchronized(statusLock) {
                    // A read started before a pane was removed must not repopulate its cache.
                    if (reportedDuringRead[block] !== reported ||
                        _state.value.views[sid]?.allBlocks()?.none { it.id == block } != false) {
                        return@coroutineScope
                    }
                    // The event describes one record, not the entire pane snapshot. Preserve
                    // untouched records from the read, and the event's replacement or deletion
                    // for each ID changed while that read was pending.
                    val eventRecords = statusRecords[block].orEmpty()
                    statusRecords[block] = records.toMutableMap().apply {
                        for (id in reported.programRecordIds) {
                            val eventRecord = eventRecords[id]
                            if (eventRecord == null) remove(id) else put(id, eventRecord)
                        }
                    }
                    if ("pwd_changed" !in reported.events) {
                        if (dir == null) pwds -= block else pwds[block] = dir
                    }
                    if (foreground != null) {
                        val home = foreground.optNullableString("home")?.takeIf { it.isNotBlank() }
                        if (home == null) processHomes -= block else processHomes[block] = home
                        if ("process_changed" !in reported.events) {
                            val program = foregroundProgram(foreground)
                            if (program == null) foregrounds -= block else foregrounds[block] = program
                        }
                        // A process event can name a program without knowing its directory yet.
                        if (!reported.processCwdChanged) {
                            val cwd = processCwd(foreground)
                            if (cwd == null) processCwds -= block else processCwds[block] = cwd
                        }
                    }
                    if (titleReply != null && "title_changed" !in reported.events) {
                        val named = programTitle(titleReply)
                        if (named == null) titleOf -= block else titleOf[block] = named
                    }
                    statusRead += block
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Left unread, so the next sweep asks again; sweeps are a wake or half a minute apart.
        } finally {
            synchronized(statusLock) {
                if (reportedDuringRead[block] === reported) reportedDuringRead -= block
            }
        }
    }

    /**
     * One call on the control connection. Calls are not queued behind each other: Rex runs them
     * side by side and matches each answer to its request, so over a tailnet with a second of round
     * trip, a pane opening no longer waits for whatever else the app was asking. A caller that
     * depends on an earlier answer awaits it, as every sequence here does; only typed input has an
     * order Rex must keep, and it has its own queue.
     */
    private fun liveClient(): RexClient =
        clientRef.get()?.takeIf { attached.value && state.value.phase == Phase.Live }
            ?: throw NotReadyException("Not connected yet")

    private fun requireCurrent(client: RexClient) {
        if (clientRef.get() !== client || !attached.value ||
            synchronized(resumeLock) { abandonedClient === client }) {
            throw ConnectionDroppedException("Obsolete control connection", null)
        }
    }

    // A transport timeout or cancellation does not prove the server did not execute a mutation.
    // Retire the old client rather than resume its potentially unacknowledged effects.
    private suspend fun mutationCall(client: RexClient, method: String, payload: JSONObject?): ControlReply {
        requireCurrent(client)
        try {
            val reply = client.callWithSequence(method, payload)
            requireCurrent(client)
            return reply
        } catch (e: RexCallException) {
            // A server-side script can fail after partially executing its actions.
            // Treat its timeout/error as uncertain, just like a lost reply.
            if (method == "client.key" || e.code == "timeout" || e.code == "internal") {
                abandonControl(client)
            }
            throw e
        } catch (e: Exception) {
            abandonControl(client)
            throw e
        }
    }

    private suspend fun rpc(method: String, payload: JSONObject?): JSONObject {
        val client = liveClient()
        val sent = System.nanoTime()
        try {
            val result = when (method) {
                "session.new_window", "session.new_split" -> ownership.withLock {
                    requireCurrent(client)
                    val sid = payload?.optNullableString("session_id")
                        ?: throw NotReadyException("Missing session for layout mutation")
                    possibleImplicitClaims += sid
                    mutationCall(client, method, payload).payload
                }
                "block.close", "session.close_window", "session.set_label",
                "session.set_window_label", "session.set_block_label" ->
                    mutationCall(client, method, payload).payload
                else -> client.call(method, payload)
            }
            requireCurrent(client)
            return result
        } finally {
            trace("rpc $method took ${(System.nanoTime() - sent) / 1_000_000}ms")
        }
    }

    private fun requireSession(): String =
        _state.value.activeSessionId ?: throw NotReadyException("No open session")

    private fun requireBlock(): Pair<String, String> {
        val st = state.value
        val sid = st.activeSessionId ?: throw NotReadyException("No open session")
        val block = st.view?.takeIf { it.sessionId == sid }?.focusedBlock()?.id
            ?: throw NotReadyException("No terminal in this window")
        return sid to block
    }

    private fun mergeSession(list: List<ListedSession>, item: ListedSession): List<ListedSession> {
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx < 0) return list + item
        return list.map { if (it.id == item.id) item else it }
    }
}

/** First wait before a connection attempt is retried, and the wait after a connection that was up. */
private const val MIN_BACKOFF_MS = 400L

private const val MAX_BACKOFF_MS = 8_000L

/** How long to wait before taking a pane the first time, and the longest wait after retries. */
private const val FIRST_TAKE_BACK_MS = 1_000L

private const val TAKE_BACK_MAX_MS = 30_000L

/** Longest wait between the status reader's sweeps; a new pane in a view ends it sooner. */
private const val STATUS_IDLE_MS = 30_000L

/** How often a watched pane asks Rex who owns it, so it can take itself back when the desk does. */
private const val OWNERSHIP_CHECK_MS = 3_000L

/** Wait before a resize Rex turned down is sent again. */
private const val RESIZE_RETRY_MS = 1_000L

/** How often a released pane looks again at whether it may resume sizing itself. */
private const val RELEASE_WAIT_MS = 250L

/** Wait before the screen tries its pane again, after the connection or the stream let go. */
private const val PANE_RETRY_MAX_MS = 5_000L

/**
 * How long a call may take when the app comes back before its connection counts as dead. A tailnet
 * relay abroad answers in well under a second, so this leaves room for a slow path but not for the
 * half-minute a dead socket takes to be noticed otherwise.
 */
private const val LIVENESS_MS = 4_000L

private fun String.firstCodePoint(): Int =
    if (isEmpty()) 0 else codePointAt(0)
