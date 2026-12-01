package me.leaver.rexpocket.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import me.leaver.rexpocket.core.AttentionLedger
import me.leaver.rexpocket.core.ListedSession
import me.leaver.rexpocket.core.PocketSession
import me.leaver.rexpocket.core.PocketState
import me.leaver.rexpocket.core.SshTunnel
import me.leaver.rexpocket.core.TailnetPath
import me.leaver.rexpocket.data.SavedHost

/** The identity of a connection is the object, not only its saved host ID. */
internal class HostConnection(val target: SavedHost, cached: List<ListedSession>) {
    var state = PocketState(sessions = cached)
        internal set
    var session: PocketSession? = null
    var sshTunnel: SshTunnel? = null
    var connectJob: Job? = null
    var sessionJob: Job? = null
    var watch: Job? = null
    var pathJob: Job? = null
    val ready = CompletableDeferred<PocketSession>()
    val attention = AttentionLedger()
}

/**
 * Main-dispatcher-confined registry. A replaced connection cannot publish state or path data.
 * Teardown runs outside the Activity scope, but each replacement must join its predecessor.
 */
internal class HostConnectionManager(
    private val ownerScope: CoroutineScope,
    private val teardownScope: CoroutineScope,
) {
    private val connections = linkedMapOf<String, HostConnection>()
    private val pending = mutableMapOf<String, Job>()
    private val _states = MutableStateFlow<Map<String, PocketState>>(emptyMap())
    val states: StateFlow<Map<String, PocketState>> = _states
    private val _paths = MutableStateFlow<Map<String, TailnetPath>>(emptyMap())
    val paths: StateFlow<Map<String, TailnetPath>> = _paths

    val dialLimiter = Semaphore(4)
    val values: List<HostConnection> get() = connections.values.toList()
    val keys: List<String> get() = connections.keys.toList()

    operator fun get(id: String?): HostConnection? = connections[id]
    fun isCurrent(c: HostConnection): Boolean = connections[c.target.id] === c

    fun add(target: SavedHost, cached: List<ListedSession>): HostConnection {
        check(target.id !in connections)
        return HostConnection(target, cached).also { connections[target.id] = it }
    }

    fun publish(c: HostConnection, state: PocketState): Boolean {
        if (!isCurrent(c)) return false
        c.state = state
        _states.value = _states.value + (c.target.id to state)
        return true
    }

    fun publishPath(c: HostConnection, path: TailnetPath): Boolean {
        if (!isCurrent(c)) return false
        _paths.value = _paths.value + (c.target.id to path)
        return true
    }

    suspend fun awaitPriorTeardown(c: HostConnection): Boolean {
        pending[c.target.id]?.join()
        return isCurrent(c)
    }

    fun remove(c: HostConnection, terminalRetired: Job?): Job? {
        if (!isCurrent(c)) return null
        val id = c.target.id
        connections.remove(id)
        _states.value = _states.value - id
        _paths.value = _paths.value - id
        c.connectJob?.cancel()
        c.pathJob?.cancel()
        c.ready.cancel()
        c.watch?.cancel()
        val previous = pending[id]
        val job = teardownScope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            terminalRetired?.join()
            c.connectJob?.join()
            c.watch?.join()
            try {
                c.session?.stop()
            } finally {
                c.sshTunnel?.close()
            }
        }
        pending[id] = job
        job.start()
        ownerScope.launch {
            job.join()
            if (pending[id] === job) pending.remove(id)
        }
        return job
    }

    fun pendingTeardowns(): List<Job> = pending.values.toList()
}
