package me.leaver.rexpocket.core

/** How this app reaches tailnet addresses: its own tsnet node, or the phone's Tailscale app. */
enum class TailscaleMode { BuiltIn, External }

/** How a host connection should be dialed, given whether the host lives on a tailnet. */
enum class TailnetRoute {
    /** Dial directly over the phone's own network (LAN/public host, or tailnet via an external Tailscale app). */
    Direct,

    /** Dial through the app's own built-in tsnet node. */
    BuiltIn,

    /** Host is on a tailnet, built-in mode is selected, and the built-in node has not joined yet. */
    NeedsBuiltInJoin,
}

fun tailnetRoute(hostOnTailnet: Boolean, mode: TailscaleMode, builtInJoined: Boolean): TailnetRoute = when {
    !hostOnTailnet -> TailnetRoute.Direct
    mode == TailscaleMode.External -> TailnetRoute.Direct
    builtInJoined -> TailnetRoute.BuiltIn
    else -> TailnetRoute.NeedsBuiltInJoin
}

/**
 * The tailnet address of [host] among [peers] - each peer's MagicDNS name and host name to its
 * address - or null while the node does not know it. A literal address is its own.
 * Saved Rex addresses may include URL user info before the host name.
 */
fun peerFor(host: String, peers: Map<String, String>): String? =
    host.substringAfterLast('@').trim().trimEnd('.').lowercase().takeIf { it.isNotEmpty() }?.let { name ->
        peers[name] ?: peers[name.substringBefore('.')] ?: name.takeIf { it.first().isDigit() || ':' in it }
    }

/**
 * How this phone's tailnet traffic reaches a peer, as a disco ping saw it. Tailscale tries for a
 * direct UDP path first; when NAT or a firewall stands in the way it falls back to a relay - a peer
 * relay inside the tailnet, or a DERP server run by Tailscale - and every packet takes that detour.
 */
sealed interface TailnetPath {
    /** A round trip in milliseconds, for every path that answered. */
    val latencyMs: Double?

    /** Straight to the peer over UDP: the fast case, as on the same Wi-Fi. */
    data class Direct(val endpoint: String, override val latencyMs: Double) : TailnetPath

    /** Through another node of this tailnet that offered to relay. */
    data class PeerRelay(val relay: String, override val latencyMs: Double) : TailnetPath

    /** Through a DERP server: a relay over TCP and TLS, often far away, and slow from behind a proxy. */
    data class Derp(val regionId: Int, val regionCode: String, override val latencyMs: Double) : TailnetPath

    /** The ping did not come back. */
    data class Unreachable(val reason: String) : TailnetPath {
        override val latencyMs: Double? get() = null
    }

    companion object {
        /**
         * Reads one ping result. Tailscale fills [endpoint] for a direct path, [peerRelay] for a
         * peer relay, and [derpRegionId] otherwise; an [error] means nothing answered.
         */
        fun from(
            latencyMs: Double,
            endpoint: String?,
            peerRelay: String?,
            derpRegionId: Int,
            derpRegionCode: String?,
            error: String?,
        ): TailnetPath = when {
            !error.isNullOrBlank() -> Unreachable(error)
            !endpoint.isNullOrBlank() -> Direct(endpoint, latencyMs)
            !peerRelay.isNullOrBlank() -> PeerRelay(peerRelay, latencyMs)
            derpRegionId > 0 -> Derp(derpRegionId, derpRegionCode.orEmpty(), latencyMs)
            else -> Unreachable("no path reported")
        }
    }
}
