package me.leaver.rexpocket.terminal

import me.leaver.rexpocket.data.ClipboardReadPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardReadGateTest {

    private val sessionA = ClipboardReadScope(hostId = "host-1", sessionId = "sess-a")
    private val sessionB = ClipboardReadScope(hostId = "host-1", sessionId = "sess-b")
    private val otherHost = ClipboardReadScope(hostId = "host-2", sessionId = "sess-a")

    @Test
    fun offPolicyAlwaysDeniesWithoutPrompting() {
        val gate = ClipboardReadGate()
        assertEquals(ClipboardReadDecision.Deny, gate.evaluate(sessionA, ClipboardReadPolicy.Off))
        assertEquals(ClipboardReadDecision.Deny, gate.evaluate(sessionA, ClipboardReadPolicy.Off))
    }

    @Test
    fun alwaysPolicyAlwaysAllows() {
        val gate = ClipboardReadGate()
        assertEquals(ClipboardReadDecision.Allow, gate.evaluate(sessionA, ClipboardReadPolicy.Always))
        assertEquals(ClipboardReadDecision.Allow, gate.evaluate(sessionB, ClipboardReadPolicy.Always))
    }

    @Test
    fun askPolicyPromptsOnceWhilePendingAndSuppressesBurst() {
        val gate = ClipboardReadGate()
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Deny, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionB, ClipboardReadPolicy.Ask))
    }

    @Test
    fun sessionGrantAppliesOnlyToThatSession() {
        val gate = ClipboardReadGate()
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        gate.allowForSession(sessionA)

        assertEquals(ClipboardReadDecision.Allow, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionB, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(otherHost, ClipboardReadPolicy.Ask))
    }

    @Test
    fun sessionDenialSilencesFurtherPromptsInSameSession() {
        val gate = ClipboardReadGate()
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        gate.denyForSession(sessionA)

        assertEquals(ClipboardReadDecision.Deny, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionB, ClipboardReadPolicy.Ask))
    }

    @Test
    fun clearHostDropsOnlyThatHostsGrantsAndDenials() {
        val gate = ClipboardReadGate()
        gate.allowForSession(sessionA)
        gate.allowForSession(otherHost)

        gate.clearHost("host-1")

        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Allow, gate.evaluate(otherHost, ClipboardReadPolicy.Ask))
    }

    @Test
    fun clearAllResetsAllSessionDecisions() {
        val gate = ClipboardReadGate()
        gate.allowForSession(sessionA)
        gate.denyForSession(sessionB)

        gate.clearAll()

        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionA, ClipboardReadPolicy.Ask))
        assertEquals(ClipboardReadDecision.Prompt, gate.evaluate(sessionB, ClipboardReadPolicy.Ask))
    }
}
