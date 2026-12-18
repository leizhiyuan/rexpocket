package me.leaver.rexpocket.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveClientActionsTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun opener(rex: ScriptedRex) = ClientOpen(
        { rex.endpoint }, { RexClient.defaultHttp() }, temporary.newFolder(), {}, {},
    )

    @Test
    fun liveRevision19DeclinesQuestionsAndCrossServerCallsOnTheirReceivingConnection() = runBlocking {
        ScriptedRex().use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val phone = PocketSession(rex.endpoint, clientOpen = opener(rex))
            try {
                phone.start(scope)
                withTimeout(5_000) { phone.state.first { it.phase == Phase.Live } }
                val id = phone.state.value.clientId!!
                rex.clientEvent(id, "client_prompt_requested", JSONObject().put("call_id", "question:1"))
                rex.clientEvent(id, "client_call_requested", JSONObject().put("call_id", "other-server:2"))
                withTimeout(5_000) { while (rex.clientReplies.size < 2) delay(10) }
                assertEquals(listOf("question:1", "other-server:2"), rex.clientReplies.map { it.getString("call_id") })
                rex.clientReplies.forEach {
                    assertEquals("not_supported", it.getJSONObject("error").getString("code"))
                    assertFalse(it.has("result"))
                }
                assertEquals(Phase.Live, phone.state.value.phase)
                assertNull(phone.state.value.problem)
            } finally { phone.stop(); scope.cancel() }
        }
    }

    @Test
    fun refusedOptionalRegistrationDoesNotBreakTheHost() = runBlocking {
        ScriptedRex().use { rex ->
            rex.refuse("client.keymap", "actions are unavailable")
            val traces = Channel<String>(Channel.UNLIMITED)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val phone = PocketSession(rex.endpoint, trace = { traces.trySend(it) }, clientOpen = opener(rex))
            try {
                phone.start(scope)
                withTimeout(5_000) { phone.state.first { it.phase == Phase.Live } }
                withTimeout(5_000) {
                    while (!traces.receive().startsWith("client open registration:")) {}
                }
                assertEquals(Phase.Live, phone.state.value.phase)
                assertNull(phone.state.value.problem)
            } finally { phone.stop(); scope.cancel() }
        }
    }

    @Test
    fun slowOptionalRegistrationDoesNotDelayReadyOrLive() = runBlocking {
        ScriptedRex().use { rex ->
            rex.hold("client.keymap")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val phone = PocketSession(rex.endpoint, clientOpen = opener(rex))
            try {
                phone.start(scope)
                withTimeout(5_000) { phone.awaitReady() }
                withTimeout(5_000) { phone.state.first { it.phase == Phase.Live } }
                // calls records completed holds, not requests currently blocked inside one.
                // Ready and Live must arrive while registration is still held by the server.
                assertTrue(rex.calls.any { it.startsWith("session.bootstrap ") })
                assertEquals(Phase.Live, phone.state.value.phase)
                assertNull(phone.state.value.problem)
            } finally { rex.release("client.keymap"); phone.stop(); scope.cancel() }
        }
    }

    @Test
    fun olderNegotiatedRevisionKeepsTerminalSupportWithoutRegisteringActions() = runBlocking {
        ScriptedRex().use { rex ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val phone = PocketSession(rex.endpoint, clientOpen = opener(rex)) { RexClient(apiRevision = 7) }
            try {
                phone.start(scope)
                withTimeout(5_000) { phone.state.first { it.phase == Phase.Live } }
                assertTrue(rex.calls.any { it.startsWith("session.bootstrap ") })
                assertFalse(rex.calls.any { it.startsWith("client.keymap ") })
                assertNull(phone.state.value.problem)
            } finally { phone.stop(); scope.cancel() }
        }
    }
}
