package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Serializes keystrokes, pastes, and terminal writes in press order while coalescing adjacent
 * writes to the same pane into a single RPC frame.
 */
internal class TerminalInputQueue {
    private class InputCall(val method: String, val payload: JSONObject) {
        var generation: Long = 0
        var connection: RexClient? = null
        val done = CompletableDeferred<Unit>()
    }

    private val channel = Channel<InputCall>(Channel.UNLIMITED)
    private val generation = AtomicLong()
    private val dispatch = Mutex()

    fun enqueue(client: RexClient, method: String, payload: JSONObject): CompletableDeferred<Unit> {
        val call = InputCall(method, payload)
        // Bind queued input to the exact control client as well as the terminal generation.
        // An enqueue racing the old connection's final drain must never reach a new client.
        call.connection = client
        call.generation = generation.get()
        channel.trySend(call)
        return call.done
    }

    /**
     * Advances the generation so queued input from a retired terminal will not be dispatched,
     * and waits up to [timeoutMs] for any in-flight dispatch to settle.
     */
    suspend fun fence(timeoutMs: Long = 2_000L): Boolean {
        generation.incrementAndGet()
        return withTimeoutOrNull(timeoutMs) { dispatch.withLock { true } } == true
    }

    /** Fails every input still sitting in the queue when a control connection drops. */
    fun failPending(cause: Throwable) {
        while (true) {
            val left = channel.tryReceive().getOrNull() ?: break
            left.done.completeExceptionally(cause)
        }
    }

    /**
     * Sends queued input one call at a time, each after the reply to the one before. Writes to the
     * same pane that queued up while the last call was out go together as one write: a swipe over a
     * full-screen program makes a report per row, and one round trip each held a fling for seconds
     * over a tailnet. The bytes keep their order, so this changes nothing the program sees.
     */
    suspend fun run(
        client: RexClient,
        isLive: (RexClient) -> Boolean,
        onScriptKey: suspend (RexClient, String, JSONObject, () -> Boolean) -> Unit,
    ) {
        val limit = checkNotNull(client.welcome).maxMessageBytes
        var held: InputCall? = null
        while (true) {
            val first = held ?: channel.receive()
            held = null
            val batch = arrayListOf(first)
            if (first.isWrite()) {
                var length = first.data().length.toLong()
                while (length < limit) {
                    val next = channel.tryReceive().getOrNull() ?: break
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
                dispatch.withLock {
                    fun current() = first.connection === client &&
                        isLive(client) &&
                        first.generation == generation.get()
                    if (!current()) throw NotReadyException("Terminal input was cancelled by navigation")
                    if (first.isWrite()) {
                        val text = if (batch.size == 1) first.data() else batch.joinToString("") { it.data() }
                        client.writeTerminal(first.payload, text, ::current)
                    } else if (first.method == "client.key") {
                        onScriptKey(client, first.method, first.payload, ::current)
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
}
