package me.leaver.rexpocket.terminal

import me.leaver.rexpocket.data.ClipboardReadPolicy

/** Identifies the host session a temporary clipboard-read grant applies to. */
data class ClipboardReadScope(val hostId: String, val sessionId: String)

enum class ClipboardReadDecision { Allow, Deny, Prompt }

/**
 * Mediates program-initiated clipboard reads (OSC 52 / OSC 5522) across the emulator worker thread
 * and the UI thread.
 *
 * When the policy is [ClipboardReadPolicy.Ask], the first read request for a session is denied and
 * returns [ClipboardReadDecision.Prompt] once so the UI can ask the user without blocking the
 * synchronous libghostty-vt callback. Repeated requests while the prompt is open return
 * [ClipboardReadDecision.Deny] until the user decides.
 */
internal class ClipboardReadGate {
    private val lock = Any()
    private val allowed = HashSet<ClipboardReadScope>()
    private val denied = HashSet<ClipboardReadScope>()
    private val pending = HashSet<ClipboardReadScope>()

    fun evaluate(scope: ClipboardReadScope, policy: ClipboardReadPolicy): ClipboardReadDecision =
        synchronized(lock) {
            when (policy) {
                ClipboardReadPolicy.Always -> ClipboardReadDecision.Allow
                ClipboardReadPolicy.Off -> ClipboardReadDecision.Deny
                ClipboardReadPolicy.Ask -> when {
                    scope in allowed -> ClipboardReadDecision.Allow
                    scope in denied || scope in pending -> ClipboardReadDecision.Deny
                    else -> {
                        pending += scope
                        ClipboardReadDecision.Prompt
                    }
                }
            }
        }

    fun allowForSession(scope: ClipboardReadScope) = synchronized(lock) {
        pending -= scope
        denied -= scope
        allowed += scope
    }

    fun denyForSession(scope: ClipboardReadScope) = synchronized(lock) {
        pending -= scope
        allowed -= scope
        denied += scope
    }

    fun clearHost(hostId: String) = synchronized(lock) {
        allowed.removeAll { it.hostId == hostId }
        denied.removeAll { it.hostId == hostId }
        pending.removeAll { it.hostId == hostId }
    }

    fun clearAll() = synchronized(lock) {
        allowed.clear()
        denied.clear()
        pending.clear()
    }
}
