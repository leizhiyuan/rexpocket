package me.leaver.rexpocket.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Closing the pane this phone owns must not trap the next pane in a failed disown loop.
 * Rex rejects `session.disown_block` for a closed block with `bad_request`.
 */
class CloseOwnedPaneTest {
    @Test
    fun twoHostsKeepTheirControlConnectionsWhenSwitchingTerminal(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, transientDisownErrors = 1).use { first ->
            FakeRexForClose(sendBlockClosedEvent = true, reportedDirectories = mapOf("block:1" to "/tmp/second")).use { second ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val a = PocketSession(first.endpoint)
                val b = PocketSession(second.endpoint)
                try {
                    a.start(scope)
                    b.start(scope)
                    withTimeout(5_000) {
                        a.state.first { it.phase == Phase.Live }
                        b.state.first { it.phase == Phase.Live && it.pwd == "/tmp/second" }
                    }
                    val watchA = scope.launch { a.watchPane("block:1").collect { } }
                    withTimeout(5_000) {
                        // Rex can assign ownership and open data before its own reply reaches
                        // the client. This case retires an acknowledged, healthy claim.
                        while (first.ownerOf("block:1") != "client:test" || !first.hasOpenDataStream() ||
                            !a.state.value.owning) delay(20)
                    }
                    assertNull(second.ownerOf("block:1"))
                    assertTrue(second.dataConnectCalls.isEmpty())
                    second.reportProgramStatus("session:1", "block:1", "blocked")
                    withTimeout(5_000) { b.state.first { it.blockStatus["block:1"]?.state == "blocked" } }
                    assertNull(a.state.value.blockStatus["block:1"])
                    watchA.cancel()
                    watchA.join()
                    a.deactivateTerminal()
                    assertNull(first.ownerOf("block:1"))
                    assertEquals(2, first.disownCalls.count { it == "block:1" })
                    assertEquals(Phase.Live, a.state.value.phase)

                    val watchB = scope.launch { b.watchPane("block:1").collect { } }
                    withTimeout(5_000) {
                        while (second.ownerOf("block:1") != "client:test" || !second.hasOpenDataStream() ||
                            !b.state.value.owning) delay(20)
                    }
                    assertNull(first.ownerOf("block:1"))
                    assertEquals(Phase.Live, a.state.value.phase)
                    assertEquals(Phase.Live, b.state.value.phase)
                    assertEquals(1, first.controlConnectionCount.get())
                    assertEquals(1, second.controlConnectionCount.get())
                    a.stop()
                    second.reportProgramStatus("session:1", "block:1", "working")
                    withTimeout(5_000) { b.state.first { it.blockStatus["block:1"]?.state == "working" } }
                    assertEquals(Phase.Live, b.state.value.phase)
                    assertEquals(1, second.controlConnectionCount.get())
                    watchB.cancel()
                    watchB.join()
                    b.deactivateTerminal()
                    assertNull(second.ownerOf("block:1"))
                    assertEquals(Phase.Live, b.state.value.phase)
                } finally {
                    a.stop()
                    b.stop()
                    scope.cancel()
                }
            }
        }
    }

    @Test
    fun cancellingAnUnacknowledgedOwnershipClaimNeverResumesThatClient(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdOwnReply = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    rex.heldOwnReply.await()
                    while (!rex.hasOpenDataStream()) delay(20)
                }
                // The old test barrier (remote owner + open data) is already satisfied,
                // although the ownership mutation has not been acknowledged locally.
                assertEquals("client:test", rex.ownerOf("block:1"))
                assertFalse(session.state.value.owning)
                assertEquals(1, rex.controlConnectionCount.get())

                watch.cancelAndJoin()
                session.deactivateTerminal()
                withTimeout(8_000) {
                    while (rex.helloTokens.size < 2 || session.state.value.phase != Phase.Live) delay(20)
                }
                assertEquals(listOf("", ""), rex.helloTokens.take(2))
                assertFalse(session.state.value.owning)
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                // This fake deliberately retains claims on transport loss. A fresh client
                // proves fail-closed behavior without assuming real-server cleanup latency.
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun bootstrapIgnoresOldEventsButAppliesNewerEventsBeforeReply(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, sequencedBootstrapEvents = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                val state = withTimeout(5_000) {
                    session.state.first { it.phase == Phase.Live &&
                        it.sessions.any { entry -> entry.id == "session:1" && entry.label == "new label" } }
                }
                assertEquals("session:1", state.activeSessionId)
                assertEquals("new label", state.view?.label)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun desktopTakeoverRemovesPhoneClaimBeforeTerminalRetires(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || rex.ownerOf("block:1") != "client:test") delay(20)
                }
                val taken = System.nanoTime()
                rex.takeAsDesktop("block:1")
                withTimeout(2_000) {
                    session.state.first { it.released && "block:1" in rex.disownCalls }
                }
                val yieldMs = (System.nanoTime() - taken) / 1_000_000
                // The event alone decides. The session used to learn this from a three-second poll,
                // and then take the pane back after another 400 ms.
                assertTrue("yielded after $yieldMs ms", yieldMs < 1_000)
                assertEquals("client:desktop", rex.ownerOf("block:1"))
                // The event carried the new owner, so the cached view needed no round trip for it.
                assertEquals(
                    "client:desktop",
                    session.state.value.view?.allBlocks()?.first { it.id == "block:1" }?.owner,
                )
                // One claim for the pane, and no second one after the desktop took it.
                delay(1_500)
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                assertEquals(1, rex.disownCalls.count { it == "block:1" })
                assertTrue("no owner polling, but saw ${rex.sizeCalls}", rex.sizeCalls.isEmpty())
                watch.cancelAndJoin()
                session.deactivateTerminal()
                rex.releaseDesktop("block:1")
                assertNull("retired phone must not regain queued ownership", rex.ownerOf("block:1"))
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun ownerEventBeforeOwnReplyDoesNotMarkThePaneOwnedTooEarly(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdOwnReplyAfterOwnerEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                withTimeout(5_000) { session.state.first { "block:1" in it.statusKnown } }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                val reply = withTimeout(5_000) { rex.heldOwnReply.await() }
                withTimeout(5_000) {
                    session.state.first {
                        it.view?.allBlocks()?.firstOrNull { block -> block.id == "block:1" }?.owner == "client:test"
                    }
                }
                // A later event proves the owner change above reached the claim before the reply.
                rex.reportProgramStatus("session:1", "block:1", "working")
                withTimeout(5_000) {
                    session.state.first { it.blockStatus["block:1"]?.state == "working" }
                }
                assertFalse("the claim is not answered yet", session.state.value.owning)

                reply()
                withTimeout(5_000) { session.state.first { it.owning } }

                watch.cancelAndJoin()
                session.deactivateTerminal()
                assertNull(rex.ownerOf("block:1"))
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aDesktopTakeBeforeTheOwnReplyMakesThePhoneYieldItsQueuedClaim(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdOwnReplyAfterOwnerEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                withTimeout(5_000) { session.state.first { "block:1" in it.statusKnown } }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                val reply = withTimeout(5_000) { rex.heldOwnReply.await() }
                withTimeout(5_000) {
                    session.state.first {
                        it.view?.allBlocks()?.firstOrNull { block -> block.id == "block:1" }?.owner == "client:test"
                    }
                }

                rex.takeAsDesktop("block:1")
                // The later event proves the desktop take reached the claim before the reply.
                rex.reportProgramStatus("session:1", "block:1", "working")
                withTimeout(5_000) {
                    session.state.first { it.blockStatus["block:1"]?.state == "working" }
                }
                assertFalse("the claim is not answered yet", session.state.value.owning)

                reply()
                withTimeout(5_000) {
                    while (!session.state.value.released || rex.hasQueuedClaim("block:1")) delay(20)
                }
                assertFalse(session.state.value.owning)
                assertEquals("client:desktop", rex.ownerOf("block:1"))

                rex.releaseDesktop("block:1")
                assertNull("the phone's queued claim must be disowned", rex.ownerOf("block:1"))
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
                watch.cancelAndJoin()
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun scriptedKeyRetirementReleasesClaimsInOtherSessionsWithoutClosingControl(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, scriptClaimsSession = "session:2",
            initialSessions = linkedMapOf("session:1" to listOf("block:1"),
                "session:2" to listOf("block:2"))).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                session.sendKey("enter")
                assertEquals("client:test", rex.ownerOf("block:2"))
                session.deactivateTerminal()
                assertNull(rex.ownerOf("block:2"))
                assertTrue("session:2" in rex.detachedSessions)
                assertFalse("session:1" in rex.detachedSessions)
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
                // Complete the initial snapshot before emitting a delta; the fake's initial
                // status response intentionally does not retain this later report.
                withTimeout(5_000) { session.state.first { "block:2" in it.statusKnown } }
                rex.reportProgramStatus("session:2", "block:2", "blocked")
                withTimeout(5_000) {
                    session.state.first { it.blockStatus["block:2"]?.state == "blocked" }
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aReconnectedSessionTakesItsFirstSnapshotAtItsWord(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || !rex.hasOpenDataStream()) delay(20)
                }
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                val connections = rex.controlConnectionCount.get()

                rex.dropControl()
                withTimeout(10_000) {
                    while (rex.controlConnectionCount.get() == connections || !session.state.value.owning ||
                        !rex.hasOpenDataStream()) {
                        println("DEBUG conns=${rex.controlConnectionCount.get()} phase=${session.state.value.phase} owning=${session.state.value.owning} data=${rex.hasOpenDataStream()} notice=${session.state.value.notice} problem=${session.state.value.problem}")
                        delay(200)
                    }
                }
                // The snapshot of the new connection names this phone, so the pane is its own
                // without another claim: owners come from events, the snapshot only seeds them.
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                watch.cancelAndJoin()
                // Ownership read from a snapshot is tracked like a claim, so leaving can disown it.
                session.deactivateTerminal()
                assertNull("the adopted claim must be disowned when the terminal is left", rex.ownerOf("block:1"))
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aPaneTakenDuringTheOutageIsNotTakenBackOnReconnect(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || rex.ownerOf("block:1") != "client:test") delay(20)
                }
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                val connections = rex.controlConnectionCount.get()

                rex.dropControl()
                // The desktop took the pane while the phone had no connection, so no event told it.
                rex.setOwnerQuietly("block:1", "client:desktop")

                withTimeout(10_000) {
                    while (rex.controlConnectionCount.get() == connections ||
                        session.state.value.phase != Phase.Live || !session.state.value.released) delay(20)
                }
                // The first snapshot says the desktop has it: the phone shows that instead of
                // taking the pane back, which is the fight a reconnect used to restart.
                assertEquals("client:desktop", rex.ownerOf("block:1"))
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
                assertFalse(session.state.value.owning)
                assertEquals(
                    "client:desktop",
                    session.state.value.view?.allBlocks()?.first { it.id == "block:1" }?.owner,
                )
                delay(1_000)
                assertEquals("client:desktop", rex.ownerOf("block:1"))
                watch.cancelAndJoin()
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aWatchFlowRestartedAfterReconnectDoesNotTakeTheDesktopsPane(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val first = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || rex.ownerOf("block:1") != "client:test") delay(20)
                }
                val connections = rex.controlConnectionCount.get()

                rex.dropControl()
                rex.setOwnerQuietly("block:1", "client:desktop")
                // The screen drops its stream while the connection is down, as the app does, and
                // starts a fresh one - with a fresh flow - once the connection is live again.
                first.cancelAndJoin()
                withTimeout(10_000) {
                    while (rex.controlConnectionCount.get() == connections ||
                        session.state.value.phase != Phase.Live) delay(20)
                }
                val second = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.released || session.state.value.owning) delay(20)
                }
                assertEquals("client:desktop", rex.ownerOf("block:1"))
                assertEquals("a fresh flow is not a fresh showing", 1, rex.ownCalls.count { it == "block:1" })
                delay(1_000)
                assertEquals("client:desktop", rex.ownerOf("block:1"))
                second.cancelAndJoin()
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aStaleOwnerChangeDuringTakeOverDoesNotDisownThePane(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, staleOwnerChangeBeforeReply = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || !rex.hasOpenDataStream()) delay(20)
                }
                session.releasePane()
                withTimeout(5_000) { session.state.first { it.released && rex.ownerOf("block:1") == null } }
                val disownsBefore = rex.disownCalls.size

                // Take over opens its own claim, so the change of owner queued before own_block
                // was applied waits for the answer instead of handing the pane straight back.
                session.takeOver()
                assertTrue("owning after a stale change", session.state.value.owning)
                assertFalse("a stale change must not release the pane", session.state.value.released)
                assertEquals("client:test", rex.ownerOf("block:1"))
                assertEquals(2, rex.ownCalls.count { it == "block:1" })
                assertEquals("the won claim was disowned", disownsBefore, rex.disownCalls.size)
                watch.cancelAndJoin()
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun aPaneThisPhoneLostIsTakenAgain(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (!session.state.value.owning || rex.ownerOf("block:1") != "client:test") delay(20)
                }
                // Rex dropped the claim itself; that is not a release the person asked for.
                rex.loseClaim("block:1")
                withTimeout(5_000) {
                    while (rex.ownerOf("block:1") != "client:test" || !session.state.value.owning) delay(20)
                }
                assertEquals(2, rex.ownCalls.count { it == "block:1" })
                assertFalse(session.state.value.released)
                watch.cancelAndJoin()
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun legacyServerWithoutDetachFallsBackToFreshControlClient(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, scriptClaimsSession = "session:2",
            detachUnsupported = true, initialSessions = linkedMapOf("session:1" to listOf("block:1"),
                "session:2" to listOf("block:2"))).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                session.sendKey("enter")
                session.deactivateTerminal()
                withTimeout(8_000) {
                    while (rex.helloTokens.size < 2 || session.state.value.phase != Phase.Live) delay(20)
                }
                assertEquals(listOf("", ""), rex.helloTokens.take(2))
                assertFalse(session.state.value.owning)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun removedAgentRecordDoesNotResurrectFromPendingStatusRead(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true,
            initialSessions = mapOf("session:1" to listOf("block:1")),
            statusRecordsBeforeReply = JSONArray()
                .put(JSONObject().put("id", "agent").put("state", "blocked"))
                .put(JSONObject().put("id", "other-agent").put("state", "working"))).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val reply = withTimeout(5_000) { rex.heldStatusReply.await() }
                rex.reportProgramStatus("session:1", "block:1", "blocked")
                withTimeout(5_000) { session.state.first { it.blockStatus["block:1"]?.state == "blocked" } }
                rex.removeProgramStatuses("session:1", "block:1", listOf("agent"))
                withTimeout(5_000) { session.state.first { it.blockStatus["block:1"] == null } }
                reply()
                val state = withTimeout(5_000) { session.state.first { "block:1" in it.statusKnown } }
                assertEquals("other-agent", state.blockStatus["block:1"]?.id)
                assertEquals("working", state.blockStatus["block:1"]?.state)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun statusDeltaDuringReadPreservesOtherAgentRecords(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true,
            initialSessions = mapOf("session:1" to listOf("block:1")),
            statusRecordsBeforeReply = JSONArray()
                .put(JSONObject().put("id", "agent").put("state", "idle"))
                .put(JSONObject().put("id", "other-agent").put("state", "blocked"))).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val reply = withTimeout(5_000) { rex.heldStatusReply.await() }
                rex.reportProgramStatus("session:1", "block:1", "working")
                withTimeout(5_000) {
                    session.state.first { it.blockStatus["block:1"]?.state == "working" }
                }
                reply()
                val state = withTimeout(5_000) {
                    session.state.first { "block:1" in it.statusKnown }
                }
                assertEquals("other-agent", state.blockStatus["block:1"]?.id)
                assertEquals("blocked", state.blockStatus["block:1"]?.state)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun failedBootstrapNeverResumesPartiallyInitializedClient(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, failFirstBootstrap = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(8_000) { session.awaitReady() }
                assertEquals(listOf("", ""), rex.helloTokens.take(2))
                assertEquals(Phase.Live, session.state.value.phase)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun attachUsesItsSnapshotWatermarkAndRefreshesNewerLayoutEvents(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, sequencedAttachEvents = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                session.openSession("session:1")
                val state = withTimeout(5_000) {
                    session.state.first { it.view?.label == "after attach" }
                }
                assertEquals("session:1", state.activeSessionId)
                assertEquals(listOf("session:1"), state.sessions.map { it.id })
                assertEquals(Phase.Live, state.phase)
                assertEquals(1, rex.controlConnectionCount.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun destroyDuringInitialViewReadDoesNotResurrectUnopenedSession(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdViewForSession = "session:2",
            initialSessions = linkedMapOf("session:1" to listOf("block:1"),
                "session:2" to listOf("block:2"))).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val reply = withTimeout(5_000) { rex.heldViewReply.await() }
                rex.destroyUnopenedSession("session:2")
                reply()
                val state = withTimeout(5_000) {
                    session.state.first { it.sessions.none { listed -> listed.id == "session:2" } }
                }
                assertFalse(state.views.containsKey("session:2"))
                assertEquals("session:1", state.activeSessionId)
                // The delayed initial view has completed; later status sweeps must not recreate it.
                delay(100)
                assertFalse(session.state.value.views.containsKey("session:2"))
                assertEquals(1, rex.controlConnectionCount.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun retiringLayoutReleasesImplicitClaimsWithoutDisconnectingControl(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                session.newWindow()
                assertEquals("client:test", rex.ownerOf("block:implicit"))
                session.deactivateTerminal()
                assertNull(rex.ownerOf("block:implicit"))
                assertTrue("session:1" in rex.wholeSessionDisowns)
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun cancelledLayoutMutationNeverResumesAnUncertainClient(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdLayoutReply = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }
                val action = scope.launch { session.newWindow() }
                withTimeout(5_000) { rex.layoutArrived.await() }
                action.cancelAndJoin()
                withTimeout(8_000) {
                    while (rex.helloTokens.size < 2 || session.state.value.phase != Phase.Live) delay(20)
                }
                assertEquals(listOf("", ""), rex.helloTokens.take(2))
                assertFalse(session.state.value.owning)
                // The fake deliberately keeps its owner map on transport loss. Only the
                // no-resume invariant is asserted here, not real-server release latency.
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun retiringTerminalRejectsQueuedInputWithoutClosingHealthyControl(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, holdFirstWrite = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.state.first { it.phase == Phase.Live } }
                val first = session.writeBytesAwaitable("first".toByteArray())
                val reply = withTimeout(5_000) { rex.heldWriteReply.await() }
                val queued = session.writeBytesAwaitable("retired".toByteArray())
                // Enter retirement up to its suspension on inputDispatch while the first
                // request is held. The queued request is now in the old generation.
                val retired = launch(start = CoroutineStart.UNDISPATCHED) { session.deactivateTerminal() }
                reply()
                withTimeout(5_000) {
                    first.await()
                    retired.join()
                    assertTrue(runCatching { queued.await() }.exceptionOrNull() is NotReadyException)
                }
                assertEquals(listOf("first"), rex.writeCalls.toList())
                assertEquals(Phase.Live, session.state.value.phase)
                assertEquals(1, rex.controlConnectionCount.get())
                withTimeout(5_000) { session.writeBytesAwaitable("next".toByteArray()).await() }
                assertEquals(listOf("first", "next"), rex.writeCalls.toList())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun unconfirmedDisownDoesNotResumeTheOldControlClient(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, transientDisownErrors = Int.MAX_VALUE).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.state.first { it.phase == Phase.Live } }
                val watch = scope.launch { session.watchPane("block:1").collect { } }
                withTimeout(5_000) {
                    while (rex.ownerOf("block:1") != "client:test" || !session.state.value.owning) delay(20)
                }
                watch.cancel()
                watch.join()
                session.deactivateTerminal()
                withTimeout(8_000) {
                    while (rex.helloTokens.size < 2 || session.state.value.phase != Phase.Live) delay(20)
                }
                assertEquals(listOf("", ""), rex.helloTokens.take(2))
                assertFalse(session.state.value.owning)
                assertEquals(1, rex.ownCalls.count { it == "block:1" })
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun readsDirectoriesForUnopenedTabsEvenWhenTheShellReportsNoPwd(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = false,
            initialSessions = linkedMapOf(
                "session:1" to listOf("block:1"),
                "session:2" to listOf("block:2", "block:3", "block:4"),
            ),
            reportedDirectories = mapOf(
                "block:2" to "file://host/Users/me/My%20Project+1",
                "block:4" to "file://host/Users/me/Shell%20Project",
            ),
            processDirectories = mapOf(
                "block:1" to "/Users/Shared/project",
                "block:2" to "/other/directory",
                "block:3" to "/Users/me/Literal%20Project",
                "block:4" to "/Users/me/Shell Project",
            ),
            processHome = "/Users/me",
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                val state = withTimeout(5_000) { session.state.first { it.directories.size == 4 } }
                assertEquals("/Users/Shared/project", state.pwd)
                assertEquals("/Users/Shared/project", state.workingDirectory?.displayPath)
                assertEquals("/Users/me/My Project+1", state.directories["block:2"]?.displayPath)
                assertEquals("~/Literal%20Project", state.directories["block:3"]?.displayPath)
                assertEquals("~/Shell Project", state.directories["block:4"]?.displayPath)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun processEventWithoutCwdDoesNotDiscardTheInitialDirectory(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = false,
            initialSessions = mapOf("session:1" to listOf("block:1")),
            processDirectories = mapOf("block:1" to "/home/me/project"),
            processEventBeforeReply = JSONObject().put("foreground", JSONObject().put("name", "fish")),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                val state = withTimeout(5_000) {
                    // Let the client consume the event before releasing the older RPC response.
                    session.state.first { it.programs["block:1"] == "fish" }
                    rex.finishProcessReply()
                    session.state.first { it.pwd != null }
                }
                assertEquals("/home/me/project", state.pwd)
                assertEquals("fish", state.programs["block:1"])
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingOwnedPaneWithBlockClosedEventTakesNextPaneWithoutStaleDisown(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                val watchFirst = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:1").collect { }
                }
                withTimeout(5_000) {
                    while (rex.ownerOf("block:1") != "client:test" || !rex.hasOpenDataStream() ||
                        !session.state.value.owning) delay(20)
                }

                session.closeBlock("block:1")
                // Rex closes the pane's data stream with 4000; watchPane must finish quietly.
                withTimeout(5_000) { watchFirst.join() }
                assertNull("closing a pane should not note a problem", session.state.value.notice)

                // Wait for block_closed -> refreshView to update the focused pane to block:2.
                withTimeout(5_000) {
                    session.state.first { it.view?.focusedBlock()?.id == "block:2" }
                }

                val watchSecond = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:2").collect { }
                }
                try {
                    withTimeout(5_000) {
                        while (rex.ownerOf("block:2") != "client:test" || !session.state.value.owning) delay(20)
                    }
                    assertTrue("new pane should be reported as owned", session.state.value.owning)
                    assertNull("no problem should be noted", session.state.value.notice)
                    assertFalse(
                        "closed pane should not be disowned after block_closed",
                        "block:1" in rex.disownCalls,
                    )
                } finally {
                    watchSecond.cancel()
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingOwnedPaneWithoutBlockClosedEventStillTakesNextPane(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = false).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                val watchFirst = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:1").collect { }
                }
                withTimeout(5_000) {
                    while (rex.ownerOf("block:1") != "client:test" || !rex.hasOpenDataStream() ||
                        !session.state.value.owning) delay(20)
                }

                session.closeBlock("block:1")
                watchFirst.cancel()

                // Even if ensureOwned runs before block_closed is processed and Rex rejects
                // disowning the closed block with bad_request, the next pane must still be taken.
                val watchSecond = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:2").collect { }
                }
                try {
                    withTimeout(5_000) {
                        while (rex.ownerOf("block:2") != "client:test" || !session.state.value.owning) delay(20)
                    }
                    assertTrue("disown fallback path should have been exercised", "block:1" in rex.disownCalls)
                    assertTrue("new pane should be reported as owned", session.state.value.owning)
                    assertNull("no problem should be noted", session.state.value.notice)
                    assertEquals("client:test", rex.ownerOf("block:2"))
                } finally {
                    watchSecond.cancel()
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun transientDisownFailureRetriesDisownBeforeTakingNextPane(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true, transientDisownErrors = 1).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                val watchFirst = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:1").collect { }
                }
                withTimeout(5_000) {
                    while (rex.ownerOf("block:1") != "client:test" || !rex.hasOpenDataStream() ||
                        !session.state.value.owning) delay(20)
                }
                watchFirst.cancel()
                watchFirst.join()

                val watchSecond = scope.launch(Dispatchers.Default) {
                    session.watchPane("block:2").collect { }
                }
                try {
                    withTimeout(5_000) {
                        while (rex.ownerOf("block:2") != "client:test" || !session.state.value.owning) delay(20)
                    }
                    assertEquals(
                        "transient disown failure must keep ownership tracking and retry disowning block:1",
                        2,
                        rex.disownCalls.count { it == "block:1" },
                    )
                    assertNull("block:1 should be disowned once the retry succeeds", rex.ownerOf("block:1"))
                } finally {
                    watchSecond.cancel()
                }
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun watchingABlankBlockIdEndsImmediatelyWithoutCallingRex(): Unit = runBlocking {
        FakeRexForClose(sendBlockClosedEvent = true).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                withTimeout(5_000) {
                    session.watchPane("").collect { }
                }
                assertNull("blank blockId should not note a problem", session.state.value.notice)
                assertTrue("blank blockId should not request a data ticket", rex.dataConnectCalls.isEmpty())
                assertTrue("blank blockId should not own a block", rex.ownCalls.isEmpty())
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingLastPaneDestroysTheSession(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = true,
            initialSessions = mapOf("session:1" to listOf("block:1")),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                session.closeBlock("block:1")
                assertEquals(listOf("session:1"), rex.destroyedSessions)
                assertTrue("session should be removed after closing its last pane", session.state.value.sessions.isEmpty())
                assertNull("activeSessionId should be cleared", session.state.value.activeSessionId)
                // Wait for the trailing block_closed -> session.view -> session_not_found round trip.
                withTimeout(5_000) {
                    while ("session:1" !in rex.sessionNotFoundViews) delay(20)
                }
                // Let the control event collector finish handling the session_not_found reply.
                delay(50)
                assertNull("destroying the session should not note session_not_found", session.state.value.notice)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingLastTabDestroysTheSession(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = true,
            initialSessions = mapOf("session:1" to listOf("block:1", "block:2")),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                session.closeWindow("win:1")
                assertEquals(listOf("session:1"), rex.destroyedSessions)
                assertTrue("session should be removed after closing its last tab", session.state.value.sessions.isEmpty())
                assertNull("activeSessionId should be cleared", session.state.value.activeSessionId)
                withTimeout(5_000) {
                    while ("session:1" !in rex.sessionNotFoundViews) delay(20)
                }
                delay(50)
                assertNull("destroying the session should not note session_not_found", session.state.value.notice)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingUnknownBlockDoesNotDestroySession(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = true,
            initialSessions = mapOf("session:1" to listOf("block:1")),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                session.closeBlock("block:stale")
                assertTrue("unknown blockId must not destroy the session", rex.destroyedSessions.isEmpty())
                assertEquals(listOf("block:stale"), rex.closeBlockCalls)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun closingLastPaneInMultiSessionSwitchesToNextSessionQuietly(): Unit = runBlocking {
        FakeRexForClose(
            sendBlockClosedEvent = true,
            initialSessions = linkedMapOf(
                "session:1" to listOf("block:1"),
                "session:2" to listOf("block:2"),
            ),
        ).use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = PocketSession(rex.endpoint)
            try {
                session.start(scope)
                withTimeout(5_000) { session.awaitReady() }

                session.closeBlock("block:1")
                assertEquals(listOf("session:1"), rex.destroyedSessions)
                assertEquals("session:2", session.state.value.activeSessionId)
                assertEquals("session:2", session.state.value.view?.sessionId)
                assertEquals("block:2", session.state.value.view?.focusedBlock()?.id)
                withTimeout(5_000) {
                    while ("session:1" !in rex.sessionNotFoundViews) delay(20)
                }
                delay(50)
                assertNull("trailing block_closed from destroyed session must not surface a notice", session.state.value.notice)
            } finally {
                session.stop()
                scope.cancel()
            }
        }
    }
}

private class FakeRexForClose(
    private val sendBlockClosedEvent: Boolean,
    initialSessions: Map<String, List<String>> = mapOf("session:1" to listOf("block:1", "block:2")),
    transientDisownErrors: Int = 0,
    private val reportedDirectories: Map<String, String> = emptyMap(),
    private val processDirectories: Map<String, String> = emptyMap(),
    private val processHome: String? = null,
    private val processEventBeforeReply: JSONObject? = null,
    private val holdFirstWrite: Boolean = false,
    private val sequencedBootstrapEvents: Boolean = false,
    private val sequencedAttachEvents: Boolean = false,
    private val holdViewForSession: String? = null,
    private val holdLayoutReply: Boolean = false,
    private val holdOwnReply: Boolean = false,
    /** Sends the owner changes at once, but holds the reply until the test releases it. */
    private val holdOwnReplyAfterOwnerEvent: Boolean = false,
    private val failFirstBootstrap: Boolean = false,
    private val statusRecordsBeforeReply: JSONArray? = null,
    private val scriptClaimsSession: String? = null,
    private val detachUnsupported: Boolean = false,
    /** Sends a change of owner that was queued before the reply, as a busy session can. */
    private val staleOwnerChangeBeforeReply: Boolean = false,
) : AutoCloseable {
    private val server = MockWebServer()
    private val sessionOrder = CopyOnWriteArrayList(initialSessions.keys)
    private val liveBlocks = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>().apply {
        for ((sid, blocks) in initialSessions) put(sid, CopyOnWriteArrayList(blocks))
    }
    private val owners = ConcurrentHashMap<String, String>()
    private val phoneClaims: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val labels = ConcurrentHashMap<String, String>()
    private val revision = AtomicLong(1)
    private val dataSockets = CopyOnWriteArrayList<WebSocket>()
    private val controlSockets = CopyOnWriteArrayList<WebSocket>()
    val controlConnectionCount = AtomicInteger()
    private val bootstrapCalls = AtomicInteger()
    val helloTokens = CopyOnWriteArrayList<String>()
    private val heldProcessReply = CompletableDeferred<() -> Unit>()
    private val remainingTransientDisowns = AtomicInteger(transientDisownErrors)
    val disownCalls = CopyOnWriteArrayList<String>()
    val ownCalls = CopyOnWriteArrayList<String>()
    val dataConnectCalls = CopyOnWriteArrayList<String>()
    /** Owner probes: the polling this session used to do. */
    val sizeCalls = CopyOnWriteArrayList<String>()
    val closeBlockCalls = CopyOnWriteArrayList<String>()
    val destroyedSessions = CopyOnWriteArrayList<String>()
    val sessionNotFoundViews = CopyOnWriteArrayList<String>()
    val writeCalls = CopyOnWriteArrayList<String>()
    val heldWriteReply = CompletableDeferred<() -> Unit>()
    val heldViewReply = CompletableDeferred<() -> Unit>()
    val heldStatusReply = CompletableDeferred<() -> Unit>()
    val heldOwnReply = CompletableDeferred<() -> Unit>()
    val layoutArrived = CompletableDeferred<Unit>()
    val wholeSessionDisowns = CopyOnWriteArrayList<String>()
    val detachedSessions = CopyOnWriteArrayList<String>()

    private val ticket = ByteArray(16) { (it + 1).toByte() }
    private val ticketText = Base64.getUrlEncoder().withoutPadding().encodeToString(ticket)

    val endpoint: Endpoint
        get() = Endpoint(server.hostName, server.port, plaintext = true)

    fun ownerOf(blockId: String): String? = owners[blockId]

    /** True while Rex still has a claim this phone queued, even when another client owns the pane. */
    fun hasQueuedClaim(blockId: String): Boolean = blockId in phoneClaims

    /** Changes an owner the way something outside the connection would: no event reaches anyone. */
    fun setOwnerQuietly(blockId: String, owner: String?) {
        if (owner == null) owners.remove(blockId) else owners[blockId] = owner
    }

    fun takeAsDesktop(blockId: String) {
        val previous = owners[blockId]
        owners[blockId] = "client:desktop"
        broadcast(ownerChanged(sessionOf(blockId), blockId, "client:desktop", previous, "take"))
    }

    /** Rex dropped this phone's claim by itself: the pane becomes nobody's. */
    fun loseClaim(blockId: String) {
        if (!owners.remove(blockId, "client:test")) return
        phoneClaims -= blockId
        broadcast(ownerChanged(sessionOf(blockId), blockId, null, "client:test", "lost"))
    }

    fun releaseDesktop(blockId: String) {
        if (!owners.remove(blockId, "client:desktop")) return
        val next = if (blockId in phoneClaims) "client:test" else null
        if (next != null) owners[blockId] = next
        broadcast(ownerChanged(sessionOf(blockId), blockId, next, "client:desktop", "disown"))
    }

    private fun sessionOf(blockId: String): String =
        liveBlocks.entries.firstOrNull { blockId in it.value }?.key ?: "session:1"

    private fun broadcast(messages: List<String>) {
        controlSockets.forEach { socket -> messages.forEach { socket.send(it) } }
    }

    /**
     * The two events real Rex sends for one change of owner: `block_owner_changed` with the new
     * owner, the one before and why, then `session_view_changed` because the view shows owners.
     */
    private fun ownerChanged(sid: String, blockId: String, owner: String?, previous: String?, reason: String) =
        listOf(
            sessionEvent(
                sid,
                "block_owner_changed",
                JSONObject().put("block_id", blockId).put("reason", reason).apply {
                    if (owner != null) put("owner", owner)
                    if (previous != null) put("previous", previous)
                },
            ),
            sessionEvent(sid, "session_view_changed", JSONObject().put("revision", revision.incrementAndGet())),
        )

    fun hasOpenDataStream(): Boolean = dataSockets.isNotEmpty()

    /** Drops the control connection the way a sleeping phone's network does. */
    fun dropControl() {
        controlSockets.forEach { it.close(1001, "gone") }
    }

    fun destroyUnopenedSession(sid: String) {
        destroyedSessions += sid
        liveBlocks[sid].orEmpty().forEach { phoneClaims -= it; owners.remove(it) }
        controlSockets.forEach {
            it.send(JSONObject().put("type", "event").put("seq", 20)
                .put("payload", JSONObject().put("type", "session_destroyed")
                    .put("payload", JSONObject().put("session_id", sid))).toString())
        }
    }

    fun reportProgramStatus(sid: String, block: String, state: String) {
        val event = JSONObject().put("block_id", block).put("name", "program_status_changed")
            .put("payload", JSONObject().put("id", "agent").put("record",
                JSONObject().put("state", state).put("app", "codex")))
        controlSockets.forEach { it.send(sessionEvent(sid, "block_event", event)) }
    }

    fun removeProgramStatuses(sid: String, block: String, ids: List<String>) {
        val event = JSONObject().put("block_id", block).put("name", "program_status_removed")
            .put("payload", JSONObject().put("ids", JSONArray(ids)))
        controlSockets.forEach { it.send(sessionEvent(sid, "block_event", event)) }
    }

    suspend fun finishProcessReply() = heldProcessReply.await().invoke()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/control" -> MockResponse().withWebSocketUpgrade(control())
                "/api/data" -> MockResponse().withWebSocketUpgrade(data())
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    private fun control() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            controlSockets += webSocket
            controlConnectionCount.incrementAndGet()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            controlSockets -= webSocket
            webSocket.close(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
            controlSockets -= webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = JSONObject(text)
            when (message.optString("type")) {
                "hello" -> {
                    helloTokens += message.optString("reconnect_token", "")
                    webSocket.send(
                        JSONObject()
                            .put("type", "welcome")
                            .put("api_revision", 11)
                            .put("limits", JSONObject().put("max_message_bytes", 1_048_576))
                            .put("client", JSONObject().put("id", "client:test").put("reconnect_token", "tok:test"))
                            .toString(),
                    )
                }
                "request" -> handleRequest(webSocket, message)
            }
        }
    }

    private fun handleRequest(webSocket: WebSocket, message: JSONObject) {
        val id = message.getString("id")
        val method = message.getString("method")
        val payload = message.optJSONObject("payload") ?: JSONObject()
        when (method) {
            TERMINAL_WRITE -> {
                writeCalls += payload.optJSONObject("args")?.optString("data").orEmpty()
                val answer: () -> Unit = { webSocket.send(response(id, JSONObject())); Unit }
                if (holdFirstWrite && writeCalls.size == 1) heldWriteReply.complete(answer) else answer()
            }
            "client.key" -> {
                scriptClaimsSession?.let { sid ->
                    liveBlocks[sid].orEmpty().forEach {
                        phoneClaims += it
                        owners[it] = "client:test"
                    }
                }
                // A Lua script may mutate state and still allow the key to pass through.
                webSocket.send(response(id, JSONObject().put("handled", false)))
            }
            "session.detach" -> {
                val sid = payload.getString("session_id")
                if (detachUnsupported) {
                    webSocket.send(error(id, "method_not_found", 404, "detach unavailable"))
                } else {
                    detachedSessions += sid
                    liveBlocks[sid].orEmpty().forEach {
                        phoneClaims -= it
                        if (owners.remove(it, "client:test")) {
                            ownerChanged(sid, it, null, "client:test", "disown").forEach(webSocket::send)
                        }
                    }
                    webSocket.send(response(id, JSONObject()))
                }
            }
            "session.bootstrap" -> {
                if (bootstrapCalls.incrementAndGet() == 1 && failFirstBootstrap) {
                    webSocket.send(error(id, "internal", 500, "partial bootstrap"))
                    return
                }
                val sessions = JSONArray()
                for (sid in sessionOrder) {
                    if (sid !in destroyedSessions) {
                        sessions.put(JSONObject().put("session_id", sid).put("label", labels[sid] ?: sid))
                    }
                }
                val first = sessionOrder.first { it !in destroyedSessions }
                val snapshot = viewJson(first)
                if (sequencedBootstrapEvents) {
                    // Both events arrive before the snapshot: one is already represented by the
                    // snapshot, one describes a change after the snapshot was taken.
                    webSocket.send(JSONObject().put("type", "event").put("seq", 4)
                        .put("payload", JSONObject().put("type", "session_destroyed")
                            .put("payload", JSONObject().put("session_id", first))).toString())
                    labels[first] = "new label"
                    revision.incrementAndGet()
                    webSocket.send(JSONObject(sessionEvent(first, "session_label_changed",
                        JSONObject().put("label", "new label"))).put("seq", 6).toString())
                }
                webSocket.send(
                    response(
                        id,
                        JSONObject()
                            .put("attach_all", JSONObject().put("sessions", sessions))
                            .put("selected_session", JSONObject().put("view", snapshot)),
                        seq = if (sequencedBootstrapEvents) 5 else 0,
                    ),
                )
            }
            "session.attach" -> {
                val sid = payload.getString("session_id")
                if (sid in destroyedSessions || !liveBlocks.containsKey(sid)) {
                    webSocket.send(error(id, "session_not_found", 404, "session $sid not found"))
                } else {
                    val snapshot = viewJson(sid)
                    if (sequencedAttachEvents) {
                        // Stale destroy precedes the attach watermark; the current session
                        // exists. The label change follows it and must refresh the view.
                        webSocket.send(JSONObject().put("type", "event").put("seq", 10)
                            .put("payload", JSONObject().put("type", "session_destroyed")
                                .put("payload", JSONObject().put("session_id", sid))).toString())
                        labels[sid] = "after attach"
                        revision.incrementAndGet()
                        webSocket.send(JSONObject(sessionEvent(sid, "session_label_changed",
                            JSONObject().put("label", "after attach"))).put("seq", 12).toString())
                    }
                    webSocket.send(response(id, JSONObject().put("view", snapshot),
                        seq = if (sequencedAttachEvents) 11 else 0))
                }
            }
            "session.attach_all", "session.list" -> {
                val sessions = JSONArray()
                sessionOrder.filter { it !in destroyedSessions }.forEach { sid ->
                    sessions.put(JSONObject().put("session_id", sid).put("label", labels[sid] ?: sid))
                }
                webSocket.send(response(id, JSONObject().put("sessions", sessions), seq = 20))
            }
            "session.list_blocks" -> {
                val sid = payload.optString("session_id")
                if (sid in destroyedSessions || !liveBlocks.containsKey(sid)) {
                    webSocket.send(error(id, "session_not_found", 404, "session not found"))
                } else {
                    val blocks = JSONArray()
                    liveBlocks[sid].orEmpty().forEach { blocks.put(JSONObject().put("block_id", it)) }
                    webSocket.send(response(id, JSONObject().put("blocks", blocks)))
                }
            }
            "session.view" -> {
                val sid = payload.optString("session_id")
                if (sid in destroyedSessions || !liveBlocks.containsKey(sid)) {
                    sessionNotFoundViews += sid
                    webSocket.send(error(id, "session_not_found", 404, "session $sid not found"))
                } else {
                    val reply = response(id, viewJson(sid))
                    if (sid != holdViewForSession || !heldViewReply.complete { webSocket.send(reply); Unit }) {
                        webSocket.send(reply)
                    }
                }
            }
            "session.new_window", "session.new_split" -> {
                val sid = payload.getString("session_id")
                val block = "block:implicit"
                val blocks = liveBlocks.getValue(sid)
                if (block !in blocks) blocks += block
                revision.incrementAndGet()
                // Deliberate conservative fault injection: ownership may be assigned to the
                // caller before the layout reply is observed. Do not assume Rex always does this.
                phoneClaims += block
                owners[block] = "client:test"
                ownerChanged(sid, block, "client:test", null, "create").forEach(webSocket::send)
                layoutArrived.complete(Unit)
                if (!holdLayoutReply) {
                    webSocket.send(response(id, JSONObject().put("block_ids", JSONArray().put(block))))
                }
            }
            "session.destroy" -> {
                val sid = payload.getString("session_id")
                val blocks = liveBlocks[sid]
                val trailingBlock = blocks?.firstOrNull() ?: "block:1"
                destroyedSessions += sid
                blocks?.forEach { phoneClaims -= it; owners.remove(it) }
                blocks?.clear()
                dataSockets.forEach { it.close(4000, "session destroyed") }
                dataSockets.clear()
                webSocket.send(response(id, JSONObject()))
                // Match real Rex: destroying a session can emit block_closed right before/alongside it.
                webSocket.send(
                    JSONObject()
                        .put("type", "event")
                        .put(
                            "payload",
                            JSONObject()
                                .put("type", "session_event")
                                .put(
                                    "payload",
                                    JSONObject()
                                        .put("session_id", sid)
                                        .put(
                                            "event",
                                            JSONObject()
                                                .put("type", "block_closed")
                                                .put("payload", JSONObject().put("block_id", trailingBlock)),
                                        ),
                                ),
                        )
                        .toString(),
                )
            }
            "session.own_block" -> {
                val sid = payload.getString("session_id")
                val blocks = liveBlocks[sid].orEmpty()
                val ids = payload.optJSONArray("block_ids") ?: JSONArray()
                val claimed = JSONArray()
                val events = ArrayList<String>()
                for (i in 0 until ids.length()) {
                    val blockId = ids.getString(i)
                    ownCalls += blockId
                    if (blockId !in blocks) {
                        webSocket.send(error(id, "bad_request", 400, "block $blockId is not in the session"))
                        return
                    }
                    val previous = owners[blockId]
                    phoneClaims += blockId
                    owners[blockId] = "client:test"
                    claimed.put(JSONObject().put("block_id", blockId).put("owner", "client:test"))
                    // Match real Rex: the change of owner is sent before the answer is observed.
                    events += ownerChanged(sid, blockId, "client:test", previous, "take")
                    if (staleOwnerChangeBeforeReply) {
                        // A change that happened before the claim was applied, still on its way.
                        webSocket.send(
                            sessionEvent(sid, "block_owner_changed", JSONObject()
                                .put("block_id", blockId).put("owner", "client:desktop")
                                .put("previous", "client:test").put("reason", "take")),
                        )
                        Thread.sleep(60)
                    }
                }
                val reply = response(id, JSONObject().put("blocks", claimed))
                val answer: () -> Unit = {
                    events.forEach { webSocket.send(it) }
                    webSocket.send(reply)
                    Unit
                }
                if (holdOwnReplyAfterOwnerEvent) {
                    events.forEach { webSocket.send(it) }
                    val release: () -> Unit = { webSocket.send(reply); Unit }
                    if (!heldOwnReply.complete(release)) release()
                } else if (!holdOwnReply || !heldOwnReply.complete(answer)) {
                    answer()
                }
            }
            "session.disown_block" -> {
                val sid = payload.getString("session_id")
                val blocks = liveBlocks[sid].orEmpty()
                val requested = payload.optJSONArray("block_ids")
                val ids = if (requested == null || requested.length() == 0) {
                    wholeSessionDisowns += sid
                    // Whole-session disown also removes non-owning queued claims.
                    JSONArray(blocks)
                } else requested
                for (i in 0 until ids.length()) {
                    val blockId = ids.getString(i)
                    disownCalls += blockId
                    if (remainingTransientDisowns.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
                        webSocket.send(error(id, "internal", 500, "temporary error"))
                        return
                    }
                    if (blockId !in blocks) {
                        webSocket.send(error(id, "bad_request", 400, "block $blockId is not in the session"))
                        return
                    }
                    val owned = owners.remove(blockId, "client:test")
                    phoneClaims -= blockId
                    if (owned) ownerChanged(sid, blockId, null, "client:test", "disown").forEach(webSocket::send)
                }
                webSocket.send(response(id, JSONObject()))
            }
            "block.close" -> {
                val sid = payload.getString("session_id")
                val blockId = payload.getString("block_id")
                closeBlockCalls += blockId
                val blocks = liveBlocks[sid]
                val removed = blocks?.remove(blockId) == true
                if (removed) {
                    phoneClaims -= blockId
                    owners.remove(blockId)
                    revision.incrementAndGet()
                    // Match real Rex: closing a block closes its terminal data stream with 4000.
                    dataSockets.forEach { it.close(4000, "block closed") }
                    dataSockets.clear()
                }
                webSocket.send(response(id, JSONObject()))
                if (removed && sendBlockClosedEvent) {
                    webSocket.send(sessionEvent(sid, "block_closed", JSONObject().put("block_id", blockId)))
                }
            }
            "data.connect" -> {
                dataConnectCalls += payload.optString("block_id")
                webSocket.send(response(id, JSONObject().put("ticket", ticketText)))
            }
            "com.superlogical.terminal.resize" -> webSocket.send(response(id, JSONObject()))
            "com.superlogical.terminal.size" -> {
                val blockId = payload.optString("block_id")
                sizeCalls += blockId
                val out = JSONObject().put("columns", 80).put("rows", 24)
                owners[blockId]?.let { out.put("owner", it) }
                webSocket.send(response(id, out))
            }
            "com.superlogical.terminal.program_status" -> {
                val reply = response(id, JSONObject().put("records", statusRecordsBeforeReply ?: JSONArray()))
                if (statusRecordsBeforeReply == null || !heldStatusReply.complete { webSocket.send(reply); Unit }) {
                    webSocket.send(reply)
                }
            }
            "com.superlogical.terminal.pwd" -> {
                val dir = reportedDirectories[payload.getString("block_id")]
                webSocket.send(response(id, JSONObject().put("pwd", dir)))
            }
            "com.superlogical.terminal.process" -> {
                val block = payload.getString("block_id")
                val dir = processDirectories[block]
                val foreground = dir?.let { JSONObject().put("name", "zsh").put("cwd", it) }
                val reply = response(id, JSONObject().put("foreground", foreground).put("home", processHome))
                if (processEventBeforeReply != null && heldProcessReply.complete { webSocket.send(reply) }) {
                    val event = JSONObject().put("block_id", block).put("name", "process_changed")
                        .put("payload", processEventBeforeReply)
                    webSocket.send(sessionEvent(payload.getString("session_id"), "block_event", event))
                } else {
                    webSocket.send(reply)
                }
            }
            "com.superlogical.terminal.title" -> webSocket.send(response(id, JSONObject()))
            else -> webSocket.send(error(id, "method_not_found", 404, "unknown method $method"))
        }
    }

    private fun viewJson(sid: String): JSONObject {
        val sessionBlocks = liveBlocks[sid].orEmpty()
        val blocks = JSONArray()
        for (blockId in sessionBlocks) {
            val block = JSONObject()
                .put("block_id", blockId)
                .put("label", blockId)
                .put("creator_name", "com.superlogical.terminal")
            owners[blockId]?.let { block.put("owner", it) }
            blocks.put(block)
        }
        val window = JSONObject()
            .put("window_id", "win:1")
            .put("label", "tab")
            .put("focused_block_id", sessionBlocks.firstOrNull())
            .put("layers", JSONArray().put(JSONObject().put("blocks", blocks)))
        return JSONObject()
            .put("revision", revision.get())
            .put("session_id", sid)
            .put("label", labels[sid] ?: sid)
            .put("active_window_id", "win:1")
            .put("windows", JSONArray().put(window))
    }

    private fun data() = object : WebSocketListener() {
        private var greeted = false

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            dataSockets += webSocket
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            dataSockets -= webSocket
            webSocket.close(code, reason)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!greeted) {
                greeted = true
                val welcome = ByteArray(32)
                welcome[0] = 0x81.toByte()
                ByteArray(16) { (it + 0x20).toByte() }.copyInto(welcome, 1)
                webSocket.send(welcome.toByteString())
            }
        }
    }

    private fun response(id: String, payload: JSONObject, seq: Long = 0) = JSONObject()
        .put("type", "response")
        .put("id", id)
        .put("seq", seq)
        .put("payload", payload)
        .toString()

    private fun sessionEvent(sid: String, type: String, payload: JSONObject) = JSONObject()
        .put("type", "event")
        .put("payload", JSONObject().put("type", "session_event").put(
            "payload",
            JSONObject().put("session_id", sid).put("event", JSONObject().put("type", type).put("payload", payload)),
        ))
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
