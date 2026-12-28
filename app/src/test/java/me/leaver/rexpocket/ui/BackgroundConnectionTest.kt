package me.leaver.rexpocket.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.leaver.rexpocket.alerts.BackgroundHoldController
import me.leaver.rexpocket.alerts.holdConnections
import me.leaver.rexpocket.data.KeepConnected
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundConnectionTest {
    @Test
    fun savedDurationRoundTripsAndUnknownValuesUseFifteenMinutes() {
        for (duration in KeepConnected.entries) assertEquals(duration, KeepConnected.fromMinutes(duration.minutes))
        assertEquals(15, KeepConnected.fromMinutes(-1).minutes)
    }

    @Test
    fun returningCancelsReleaseAndStopEndsOnlyTheNextInterval() = runBlocking {
        val events = mutableListOf<Boolean>()
        val stop = MutableSharedFlow<Unit>()
        var released = false
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            holdConnections(900_000L, true, stop, { events.add(true); true }, { events.add(false) })
            released = true
        }
        assertEquals(listOf(true), events)
        first.cancelAndJoin()
        assertFalse(released)
        assertEquals(listOf(true, false), events)
        withTimeout(1_000) {
            val next = launch(start = CoroutineStart.UNDISPATCHED) {
                holdConnections(900_000L, true, stop, { events.add(true); true }, { events.add(false) })
            }
            stop.emit(Unit)
            next.join()
        }
        assertEquals(listOf(true, false, true, false), events)
    }

    @Test
    fun expiryStopsOnlyATemporaryServiceAndOffSkipsIt() = runBlocking {
        val events = mutableListOf<Boolean>()
        val stop = MutableSharedFlow<Unit>()
        holdConnections(0, true, stop, { events.add(true); true }, { events.add(false) })
        holdConnections(10, false, stop, { events.add(true); true }, { events.add(false) })
        assertEquals(emptyList<Boolean>(), events)
        holdConnections(10, true, stop, { events.add(true); true }, { events.add(false) })
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun deniedTemporaryServiceStartAbortsHoldWithoutCallingStop() = runBlocking {
        val events = mutableListOf<String>()
        val stop = MutableSharedFlow<Unit>()
        withTimeout(500) {
            holdConnections(
                durationMs = 900_000L,
                temporaryService = true,
                stop = stop,
                startService = {
                    events.add("start-failed")
                    false
                },
                stopService = { events.add("stop") },
            )
        }
        assertEquals(listOf("start-failed"), events)
    }

    @Test
    fun finishingActivitySkipsTemporaryServiceAndReleasesImmediately() = runBlocking {
        val events = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = BackgroundHoldController(
                scope = scope,
                alertsEnabled = MutableStateFlow(false),
                stopSignal = MutableSharedFlow(),
                startTemporaryService = {
                    events.add("start")
                    true
                },
                stopTemporaryService = { events.add("stop") },
            )
            controller.start(
                minutes = 15,
                hasConnection = true,
                hasOpenTerminal = true,
                finishing = true,
                onRelease = { events.add("release") },
            )
            assertEquals(listOf("release"), events)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stoppingBackgroundAlertsWhileHeldReleasesImmediately() = runBlocking {
        val events = mutableListOf<String>()
        val alerts = MutableStateFlow(true)
        val released = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val controller = BackgroundHoldController(
                scope = scope,
                alertsEnabled = alerts,
                stopSignal = MutableSharedFlow(),
                startTemporaryService = {
                    events.add("start")
                    true
                },
                stopTemporaryService = { events.add("stop") },
            )
            controller.start(
                minutes = 15,
                hasConnection = true,
                hasOpenTerminal = true,
                finishing = false,
                onRelease = {
                    events.add("release")
                    released.complete(Unit)
                },
            )
            alerts.value = false
            withTimeout(1_000) { released.await() }
            assertEquals(listOf("release"), events)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun alertsAlreadyOffWithoutConnectionDoesNotAbortOpenTerminalHold() = runBlocking {
        val events = mutableListOf<String>()
        val alerts = MutableStateFlow(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = BackgroundHoldController(
                scope = scope,
                alertsEnabled = alerts,
                stopSignal = MutableSharedFlow(),
                startTemporaryService = {
                    events.add("start")
                    true
                },
                stopTemporaryService = { events.add("stop") },
            )
            controller.start(
                minutes = 15,
                hasConnection = false,
                hasOpenTerminal = true,
                finishing = false,
                onRelease = { events.add("release") },
            )
            assertTrue(events.isEmpty())
            controller.cancel()
            assertTrue(events.isEmpty())
        } finally {
            scope.cancel()
        }
    }
}
