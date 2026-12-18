package me.leaver.rexpocket.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Same two-client action and file-byte scenario against ScriptedRex and the CI's real Rex. */
abstract class ClientOpenScenarioTest {
    @get:Rule val temporary = TemporaryFolder()
    abstract fun rex(): RexUnderTest

    @Test
    fun theSessionAdvertisesAndPerformsOpensWithoutBlockingOtherEventsAndRegistersAgainOnReconnect() = runBlocking {
        rex().use { rex ->
            Desk(rex.endpoint).use { desk ->
                desk.connect()
                val (sid, _) = desk.newSession(1)
                val source = temporary.newFile("binary report + résumé.pdf")
                val expected = ByteArray(150_003) { (it % 256).toByte() }
                source.writeBytes(expected)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val entered = Channel<String>(Channel.UNLIMITED)
                val downloaded = Channel<File>(Channel.UNLIMITED)
                val release = CompletableDeferred<Unit>()
                val canceled = CompletableDeferred<Unit>()
                val opener = ClientOpen({ rex.endpoint }, { RexClient.defaultHttp() }, temporary.newFolder(), { url ->
                    entered.send(url)
                    if (url.endsWith("/blocked")) release.await()
                    if (url.endsWith("/cancel")) {
                        try { CompletableDeferred<Unit>().await() } finally { canceled.complete(Unit) }
                    }
                }, { downloaded.send(it) })
                val phone = PocketSession(rex.endpoint, clientOpen = opener)
                val peer = RexClient(apiRevision = ClientOpen.API_REVISION)
                try {
                    peer.connect(rex.endpoint)
                    phone.start(scope, preferredSessionId = sid)
                    withTimeout(15_000) { phone.awaitReady() }
                    val originalClient = phone.state.value.clientId!!
                    assertAdvertised(peer, originalClient)
                    val blocked = async { perform(peer, originalClient, "https://example.com/blocked") }
                    assertEquals("https://example.com/blocked", withTimeout(5_000) { entered.receive() })
                    val label = "open-event-${System.nanoTime()}"
                    desk.rename(sid, label)
                    withTimeout(5_000) { phone.state.first { it.sessions.any { session -> session.id == sid && session.label == label } } }
                    assertFalse("An unfinished callback was acknowledged", blocked.isCompleted)
                    release.complete(Unit)
                    assertEquals(originalClient, blocked.await().getString("performed_by"))

                    // This session did not exist during bootstrap and is never selected on the phone.
                    // attach_all/event scope alone does not grant its native data tickets.
                    val (sourceSession, sourceTabs) = desk.newSession(1)
                    val sourceBlock = sourceTabs.single().second
                    assertEquals(sid, phone.state.value.activeSessionId)
                    val fileResult = perform(peer, originalClient, source.toURI().toASCIIString(), sourceSession, sourceBlock)
                    assertEquals(originalClient, fileResult.getString("performed_by"))
                    val file = withTimeout(5_000) { downloaded.receive() }
                    assertEquals(source.name, file.name)
                    assertArrayEquals(expected, file.readBytes())
                    assertEquals(sid, phone.state.value.activeSessionId)

                    // Dropping a live callback cancels its worker; reconnect creates another worker
                    // and re-advertises even when Rex restores the same logical client ID.
                    val interrupted = async { runCatching { perform(peer, originalClient, "https://example.com/cancel") } }
                    assertEquals("https://example.com/cancel", withTimeout(5_000) { entered.receive() })
                    phone.reconnectNow()
                    withTimeout(5_000) { canceled.await() }
                    withTimeout(15_000) { phone.state.first { it.phase == Phase.Live && it.resumed } }
                    val restoredClient = phone.state.value.clientId!!
                    assertAdvertised(peer, restoredClient)
                    interrupted.await()
                    val reopened = perform(peer, restoredClient, "https://example.com/after-reconnect")
                    assertEquals(restoredClient, reopened.getString("performed_by"))
                    assertEquals("https://example.com/after-reconnect", withTimeout(5_000) { entered.receive() })
                    if (rex is FakeRexUnderTest) {
                        // One registration on each live connection, not on palette/view reads.
                        assertEquals(2, rex.rex.calls.count { it.startsWith("client.keymap ") })
                    }
                } finally {
                    phone.stop()
                    scope.cancel()
                    peer.close()
                }
            }
        }
    }

    private suspend fun assertAdvertised(peer: RexClient, clientId: String) = withTimeout(5_000) {
        while (true) {
            val inspected = peer.call("client.inspect", JSONObject().put("client_id", clientId))
            val actions = inspected.optJSONArray("actions")
            if (actions != null && (0 until actions.length()).any { actions.getJSONObject(it).optString("name") == "client.url.open" }) break
            delay(10)
        }
    }

    private suspend fun perform(peer: RexClient, clientId: String, url: String, sid: String? = null, block: String? = null) = peer.call(
        "client.perform",
        JSONObject().put("client_id", clientId).put("action", "client.url.open")
            .put("args", JSONObject().put("url", url)).put("origin", "cli")
            .apply { if (sid != null) put("session_id", sid); if (block != null) put("block_id", block) },
    )
}

class ScriptedClientOpenScenarioTest : ClientOpenScenarioTest() {
    override fun rex(): RexUnderTest = FakeRexUnderTest()
}

class RealRexClientOpenScenarioTest : ClientOpenScenarioTest() {
    override fun rex(): RexUnderTest = RealRex().also {
        assumeTrue("rex plaintext listener on ${it.endpoint.label()} (REX_TEST_HOST/REX_TEST_PORT)", it.reachable)
    }
}
