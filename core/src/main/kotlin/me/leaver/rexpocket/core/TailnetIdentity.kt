package me.leaver.rexpocket.core

import org.json.JSONObject

// The settings backup's tailnet identity: what a node needs to come back as the SAME node after a
// reinstall of this app on this phone. Opt-in, and sealed with the SSH keys' passphrase scheme
// (BackupCrypto); never written without a passphrase. See docs/design/settings-backup.md,
// "Tailnet identity".

/**
 * One tailnet account's node identity: [data] is the file its backend keeps it in, as the backend
 * wrote it (Tailscale: `tailscaled.state`, with the node and machine keys; Netbird: `config.json`,
 * with the WireGuard private key and the peer's config). [account] and [first] name the account as
 * [TailnetChoices] does. A secret: its [toString] says nothing of it.
 */
class TailnetIdentity(val backend: String, val account: String, val first: Boolean, val data: ByteArray) {
    /** Whether this is the same account as [other], as [TailnetChoices.sameAccount] reads it. */
    fun sameAccount(other: TailnetChoices): Boolean =
        TailnetChoices(backend, account, first, TailnetPolicy()).sameAccount(other)

    /** How the preview names it: "Tailscale" or "Tailscale · Work". */
    fun label(): String = TailnetChoices(backend, account, first, TailnetPolicy()).label(backendName(backend))

    override fun toString(): String = "TailnetIdentity($backend, ${data.size} bytes)"

    override fun equals(other: Any?): Boolean =
        other is TailnetIdentity && other.backend == backend && other.account == account && other.first == first && other.data.contentEquals(data)

    override fun hashCode(): Int = backend.hashCode() * 31 + account.hashCode()
}

/** What an identity file must be, per backend. A file that is not is left out of an export and refuses an import. */
object TailnetIdentityRules {
    /** A node's identity file is a few KiB; more than this is not one. */
    const val MAX_BYTES = 32 * 1024

    /** At most this many accounts' identities in one file. */
    const val MAX_ACCOUNTS = 8

    /**
     * Whether [bytes] can be [backend]'s identity file: a JSON object, which for Netbird holds the
     * WireGuard private key. Checked on the way out (a file the node half-wrote is not exported)
     * and on the way in (a box that opens but holds something else is a bad file).
     */
    fun valid(backend: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return false
        val root = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return false
        if (root.length() == 0) return false
        return when (TailnetBackend.entries.firstOrNull { it.storageKey == backend }) {
            TailnetBackend.Tailscale -> true
            TailnetBackend.Netbird, TailnetBackend.NetbirdAddon -> (root.opt("PrivateKey") as? String)?.isNotBlank() == true
            null -> false
        }
    }
}

/** Why a backend cannot hand over or take back its node's identity here. */
enum class IdentityGap {
    /** This build does not run that backend's node. */
    NotInBuild,

    /** The Netbird add-on is not installed. */
    AddonMissing,

    /** The add-on is installed but not signed with this app's key: never bound. */
    AddonUntrusted,

    /** The add-on is of a revision that cannot hand its identity over: it needs updating. */
    AddonOld,
}

/** What a node lets the app read and put back of its identity. */
sealed interface IdentitySupport {
    data object Yes : IdentitySupport
    data class No(val reason: IdentityGap) : IdentitySupport
}

/** What the phone says about an identity's account before it is put back. */
data class IdentityFacts(
    val support: IdentitySupport,
    /** The account's node runs, or its tailnet is joined and in use: a second one would fight it. */
    val active: Boolean,
    /** The phone already holds an identity for this account (a login left behind); null when the node cannot say. */
    val present: Boolean?,
)

enum class IdentityStatus {
    /** Can be put back. */
    Ready,

    /** The tailnet of that account is in use in this app: refused. */
    Active,

    /** The phone still holds a login for that account: refused, so it is never overwritten. */
    Present,

    /** The backend cannot restore an identity here. */
    Unsupported,
}

data class PlannedIdentity(val identity: TailnetIdentity, val status: IdentityStatus, val gap: IdentityGap? = null)

/**
 * Which of [identities] can be put back on a phone that says [facts] about each: a backend that
 * cannot restore is [IdentityStatus.Unsupported]; an account in use here is [IdentityStatus.Active]
 * (the same node twice would fight over one identity); one with a login left behind is
 * [IdentityStatus.Present] (never overwritten). The rest are [IdentityStatus.Ready].
 */
fun planIdentities(identities: List<TailnetIdentity>, facts: (TailnetIdentity) -> IdentityFacts): List<PlannedIdentity> =
    identities.map { id ->
        val f = facts(id)
        when {
            f.support is IdentitySupport.No -> PlannedIdentity(id, IdentityStatus.Unsupported, f.support.reason)
            f.active -> PlannedIdentity(id, IdentityStatus.Active)
            f.present == true -> PlannedIdentity(id, IdentityStatus.Present)
            else -> PlannedIdentity(id, IdentityStatus.Ready)
        }
    }
