package me.leaver.rexpocket

/**
 * Process-local Activity admission, confined to the Android main thread.
 * A non-owner must never obtain the connection-owning ViewModel or render its UI.
 * Release is identity-based so disposal of a refused instance cannot clear the real owner.
 */
internal class ActivityOwnerGate<T : Any> {
    var current: T? = null
        private set

    fun claim(candidate: T): Boolean {
        if (current != null && current !== candidate) return false
        current = candidate
        return true
    }

    fun release(candidate: T) {
        if (current === candidate) current = null
    }
}
