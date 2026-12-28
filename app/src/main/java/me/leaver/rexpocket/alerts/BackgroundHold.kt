package me.leaver.rexpocket.alerts

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates the timed background hold after leaving the app: starts and stops the temporary
 * foreground service when background alerts are not already holding it, and releases the active
 * terminal pane once the hold ends.
 */
internal class BackgroundHoldController(
    private val scope: CoroutineScope,
    private val alertsEnabled: StateFlow<Boolean>,
    private val stopSignal: Flow<Unit>,
    private val startTemporaryService: (minutes: Int) -> Boolean,
    private val stopTemporaryService: () -> Unit,
) {
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
    }

    fun start(
        minutes: Int,
        hasConnection: Boolean,
        hasOpenTerminal: Boolean,
        finishing: Boolean,
        onRelease: () -> Unit,
    ) {
        cancel()
        if (finishing) {
            if (hasOpenTerminal) onRelease()
            return
        }
        val alertsHolding = alertsEnabled.value
        val temporaryService = hasConnection && !alertsHolding
        val stop = if (alertsHolding) {
            merge(stopSignal, alertsEnabled.filter { !it }.map { })
        } else {
            stopSignal
        }
        job = scope.launch {
            if (hasConnection || hasOpenTerminal) {
                holdConnections(
                    durationMs = minutes * 60_000L,
                    temporaryService = temporaryService,
                    stop = stop,
                    startService = { startTemporaryService(minutes) },
                    stopService = { if (!alertsEnabled.value) stopTemporaryService() },
                )
            }
            onRelease()
        }
    }

    companion object {
        fun forContext(
            context: Context,
            scope: CoroutineScope,
            onError: (String) -> Unit,
        ): BackgroundHoldController = BackgroundHoldController(
            scope = scope,
            alertsEnabled = Alerts.enabled,
            stopSignal = Alerts.stopKeepAlive,
            startTemporaryService = { minutes ->
                try {
                    Alerts.keepConnected(context, minutes)
                    true
                } catch (e: Exception) {
                    onError("temporary watch failed: ${e.message}")
                    false
                }
            },
            stopTemporaryService = {
                try {
                    Alerts.unwatch(context)
                } catch (e: Exception) {
                    onError("temporary watch stop failed: ${e.message}")
                }
            },
        )
    }
}

/**
 * Waits up to [durationMs] for [stop] (or cancellation on returning to foreground).
 * If [temporaryService] is requested and [startService] fails (for example, Android 12+ background
 * foreground-service start denial), returns immediately without holding the pane claim or calling
 * [stopService].
 */
internal suspend fun holdConnections(
    durationMs: Long,
    temporaryService: Boolean,
    stop: Flow<Unit>,
    startService: () -> Boolean,
    stopService: () -> Unit,
) {
    if (durationMs <= 0) return
    val started = if (temporaryService) startService() else false
    if (temporaryService && !started) return
    try {
        withTimeoutOrNull(durationMs) { stop.first() }
    } finally {
        if (started) stopService()
    }
}
