package me.leaver.rexpocket.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONObject

internal sealed interface PaneOwner {
    data object Nobody : PaneOwner
    data class Client(val id: String) : PaneOwner
}

internal data class OwnerProbe(
    val client: RexClient,
    val epoch: Long,
    val hadIt: Boolean,
    val ownedBy: String?,
)

/**
 * Watches a shown pane's authoritative owner on Rex and applies exponential backoff when taking it
 * back, while yielding to the desktop if the desktop actively took ownership away from this phone.
 */
internal object PaneOwnershipWatcher {
    /** How long to wait before taking a pane the first time, and the longest wait after retries. */
    private const val FIRST_TAKE_BACK_MS = 1_000L
    private const val TAKE_BACK_MAX_MS = 30_000L

    /** How often a watched pane asks Rex who owns it, so it can take itself back when the desk does. */
    private const val OWNERSHIP_CHECK_MS = 3_000L

    /** The terminal's authoritative owner, or null if its control link could not be queried. */
    suspend fun queryOwner(
        rpc: suspend (String, JSONObject?) -> JSONObject,
        sid: String,
        blockId: String,
    ): PaneOwner? {
        return try {
            val owner = rpc(
                "com.superlogical.terminal.size",
                JSONObject().put("session_id", sid).put("block_id", blockId),
            ).optNullableString("owner")
            if (owner == null) PaneOwner.Nobody else PaneOwner.Client(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun run(
        sid: String,
        blockId: String,
        active: StateFlow<Boolean>,
        isReleased: () -> Boolean,
        syncReleasedState: () -> Unit,
        captureProbe: suspend () -> OwnerProbe?,
        queryOwner: suspend () -> PaneOwner?,
        /** True takes the pane back, false leaves it settled, null when the probe has gone stale. */
        evaluateProbe: suspend (OwnerProbe, PaneOwner?) -> Boolean?,
        takeBack: suspend (OwnerProbe) -> Unit,
        trace: (String) -> Unit,
    ) {
        var wait = 0L
        while (true) {
            active.first { it }
            if (isReleased()) {
                syncReleasedState()
                delay(OWNERSHIP_CHECK_MS)
                continue
            }
            val probe = captureProbe()
            if (probe == null) {
                delay(OWNERSHIP_CHECK_MS)
                continue
            }
            val owner = queryOwner()
            when (evaluateProbe(probe, owner)) {
                // A stale probe says nothing about the pane: it neither takes it back nor forgets the
                // wait that a run of failed takes has built up.
                null -> Unit
                false -> wait = 0L
                true -> {
                    delay(wait)
                    wait = if (wait == 0L) FIRST_TAKE_BACK_MS else (wait * 2).coerceAtMost(TAKE_BACK_MAX_MS)
                    try {
                        takeBack(probe)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        trace("pane $blockId: take retry failed: ${e.message}")
                    }
                }
            }
            delay(OWNERSHIP_CHECK_MS)
        }
    }
}
