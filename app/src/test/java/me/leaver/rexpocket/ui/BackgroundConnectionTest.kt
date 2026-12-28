package me.leaver.rexpocket.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.leaver.rexpocket.data.KeepConnected
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            holdConnections(900_000L, true, stop) { events.add(it) }
            released = true
        }
        assertEquals(listOf(true), events)
        first.cancelAndJoin()
        assertFalse(released)
        assertEquals(listOf(true, false), events)
        withTimeout(1_000) {
            val next = launch(start = CoroutineStart.UNDISPATCHED) {
                holdConnections(900_000L, true, stop) { events.add(it) }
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
        holdConnections(0, true, stop) { events.add(it) }
        holdConnections(10, false, stop) { events.add(it) }
        assertEquals(emptyList<Boolean>(), events)
        holdConnections(10, true, stop) { events.add(it) }
        assertEquals(listOf(true, false), events)
    }
}
