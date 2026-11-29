package me.leaver.rexpocket.core

/**
 * Whether the phone's network is still the one the tailnet node last found its paths on when the
 * app comes back to the screen. Rebinding the node's sockets throws its direct paths away, and the
 * connection then crawls back through DERP; on an unchanged network that cost is pure loss, so it
 * is paid only when the network really moved. A network is described by a string that changes
 * whenever its identity or addresses do.
 */
class AwayCheck {
    enum class Verdict { Unchanged, Changed, Offline }

    private var leftOn: String? = null
    private var away = false

    /** The app left the screen while on [network]. */
    @Synchronized
    fun leave(network: String?) {
        leftOn = network
        away = true
    }

    /** The node already found its paths again on [network] while the app was away. */
    @Synchronized
    fun reset(network: String?) {
        if (away) leftOn = network
    }

    /**
     * The app is back on [network]. Without a matching [leave] nothing is known about the node's
     * paths, so they count as changed. No network at all is left to the callback that will see one
     * come back.
     */
    @Synchronized
    fun returned(network: String?): Verdict {
        val before = leftOn
        val wasAway = away
        away = false
        leftOn = null
        return when {
            network == null -> Verdict.Offline
            wasAway && network == before -> Verdict.Unchanged
            else -> Verdict.Changed
        }
    }
}
