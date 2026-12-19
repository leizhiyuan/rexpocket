package me.leaver.rexpocket.ui

import android.app.Application
import me.leaver.rexpocket.alerts.TileStore
import me.leaver.rexpocket.core.Connectable
import me.leaver.rexpocket.core.ConnectableKind
import me.leaver.rexpocket.core.TailnetBackend
import me.leaver.rexpocket.core.TailnetChoices
import me.leaver.rexpocket.core.TailnetSetup
import me.leaver.rexpocket.data.TailnetSettings
import me.leaver.rexpocket.core.TileBinding
import me.leaver.rexpocket.data.SavedHost
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.leaver.rexpocket.R
import me.leaver.rexpocket.core.BackgroundKeep
import me.leaver.rexpocket.core.SettingChange
import me.leaver.rexpocket.core.SettingKey
import me.leaver.rexpocket.core.TailnetPolicy
import me.leaver.rexpocket.core.IdentityFacts
import me.leaver.rexpocket.core.IdentityGap
import me.leaver.rexpocket.core.IdentityStatus
import me.leaver.rexpocket.core.IdentitySupport
import me.leaver.rexpocket.core.PlannedIdentity
import me.leaver.rexpocket.core.SettingsBackup
import me.leaver.rexpocket.core.TailnetIdentity
import me.leaver.rexpocket.core.joinPrefill
import me.leaver.rexpocket.core.TailnetIdentityRules
import me.leaver.rexpocket.core.TailnetJoin
import me.leaver.rexpocket.core.planIdentities
import me.leaver.rexpocket.diagnostics.Diagnostics
import me.leaver.rexpocket.net.TailnetException
import me.leaver.rexpocket.core.TailnetUse

// The settings backup's tailnet parts on the phone: each account's choices and the tiles, read for
// an export and written by an import. Names and choices only: an account an import adds has no
// sign-in until it is used. See docs/design/settings-backup.md.

/**
 * Every tailnet account the phone has and its choices: each account kept by name, and a backend's
 * first account where it was changed from the defaults or its tailnet is joined ([all]: every one, as an import compares them).
 * The accounts of the backend the join flow is set up for carry that setup (the node's name, the
 * Netbird management server), none of it secret; the one in use, whose tailnet is joined, says so.
 */
internal fun tailnetChoicesOf(connections: Connections, all: Boolean = false): List<TailnetChoices> {
    val profiles = connections.profiles.value
    val policies = connections.control.policies.value
    val settings = connections.tailnet.value
    val joined = settings.takeIf { it.enabled }?.backend
    return TailnetBackend.entries.flatMap { backend ->
        profiles.of(backend).mapNotNull { p ->
            val policy = policies.of(p.id)
            val setup = if (backend == settings.backend) setupOf(settings, inUse = settings.enabled && connections.accountOf(backend) == p.id) else null
            val kept = all || !p.isFirst || !policy.isDefault || backend == joined || setup != null || profiles.profiles.any { it.id == p.id }
            if (kept) TailnetChoices(backend.storageKey, p.name, p.isFirst, policy, setup) else null
        }
    }
}

/** What the join flow was set up with, for an account of [settings]' backend: null when nothing is set and it is not in use. */
private fun setupOf(settings: TailnetSettings, inUse: Boolean): TailnetSetup? {
    val netbird = settings.backend != TailnetBackend.Tailscale
    val setup = TailnetSetup(settings.hostname.trim(), if (netbird) settings.managementUrl.trim() else "", joined = inUse)
    return setup.takeIf { it.joined || it.hostname.isNotEmpty() || it.managementUrl.isNotEmpty() }
}

/** The tiles' bindings, a host's by its name; a tile whose item is gone is left out. */
internal fun tileBindingsOf(app: Application, hosts: List<SavedHost>): List<TileBinding> =
    TileStore(app).all().mapIndexedNotNull { i, item ->
        when (item?.kind) {
            ConnectableKind.Host -> hosts.firstOrNull { it.id == item.id }?.let { TileBinding(i + 1, host = it.label) }
            ConnectableKind.Tailnet -> TileBinding(i + 1, tailnet = item.id)
            null -> null
        }
    }

/** Writes each account's choices, adding an account by its name where the phone has none. */
internal fun applyTailnetChoices(connections: Connections, tailnets: List<TailnetChoices>) {
    for (t in tailnets) {
        val backend = TailnetBackend.entries.firstOrNull { it.storageKey == t.backend } ?: continue
        val id = connections.accountFor(backend, t.account, t.first)
        connections.control.setAccountPolicy(id, t.policy)
    }
}

/** A backend this build runs and whether its node can hand its identity over here: the Include tailnet identity lines. */
class BackendIdentity(val backend: TailnetBackend, val support: IdentitySupport)

/** The backends this build runs, each with what it supports of identity. */
internal suspend fun identitySupports(connections: Connections): List<BackendIdentity> =
    connections.nodes.available.map { b ->
        BackendIdentity(b, connections.control.identityState(b.storageKey, "")?.first ?: IdentitySupport.No(IdentityGap.NotInBuild))
    }

/**
 * The node identity of every account of every backend that can hand it over: each is read from
 * its node, checked to be one, and left out when it is not. Secrets: sealed at once, zeroed after.
 */
internal suspend fun gatherIdentities(connections: Connections): List<TailnetIdentity> {
    val out = ArrayList<TailnetIdentity>()
    for (backend in connections.nodes.available) {
        for (p in connections.profiles.value.of(backend)) {
            val state = connections.control.identityState(backend.storageKey, p.id) ?: break
            if (state.first !is IdentitySupport.Yes) break
            val bytes = connections.control.readIdentity(backend.storageKey, p.id) ?: continue
            if (!TailnetIdentityRules.valid(backend.storageKey, bytes)) {
                bytes.fill(0)
                continue
            }
            out += TailnetIdentity(backend.storageKey, p.name, p.isFirst, bytes)
        }
    }
    return out.take(TailnetIdentityRules.MAX_ACCOUNTS)
}

/** What this phone says about restoring [identity]: whether its node can, whether its account is in use, whether it holds a login already. */
internal suspend fun identityFacts(connections: Connections, identity: TailnetIdentity): IdentityFacts {
    val unavailable = IdentityFacts(IdentitySupport.No(IdentityGap.NotInBuild), active = false, present = null)
    val backend = TailnetBackend.entries.firstOrNull { it.storageKey == identity.backend } ?: return unavailable
    if (backend !in connections.nodes.available) return unavailable
    val account = connections.findAccount(backend, identity.account, identity.first)
    val tid = backend.storageKey
    val (support, held) = connections.control.identityState(tid, account ?: "") ?: return unavailable
    val settings = connections.tailnet.value
    // In use: its tailnet is joined here, or its node runs now. A second node of one identity fights the first.
    val active = account != null && connections.accountOf(backend) == account &&
        ((settings.enabled && settings.backend == backend) || connections.control.run(tid).running)
    return IdentityFacts(support, active, if (account == null) false else held)
}

/** Each of [identities] with whether it can be put back now; see [planIdentities]. */
internal suspend fun planIdentityRestore(connections: Connections, identities: List<TailnetIdentity>): List<PlannedIdentity> {
    val facts = identities.map { identityFacts(connections, it) }
    return planIdentities(identities) { facts[identities.indexOf(it)] }
}

/** What putting identities back did: those restored, those refused (in use, already held, not supported) and those that failed to write. */
internal class IdentityRestore(
    val restored: List<TailnetIdentity>,
    val refused: List<PlannedIdentity>,
    val failed: List<TailnetIdentity>,
)

/**
 * Puts [identities] back, each checked again now (the preview's look may be stale): one whose
 * account is in use, that already holds a login, or whose backend cannot restore is refused and
 * nothing of it is written. Each restored account is added by name when the phone has none.
 */
internal suspend fun restoreIdentities(connections: Connections, identities: List<TailnetIdentity>): IdentityRestore {
    val restored = ArrayList<TailnetIdentity>()
    val failed = ArrayList<TailnetIdentity>()
    val plan = planIdentityRestore(connections, identities)
    for (p in plan) {
        if (p.status != IdentityStatus.Ready) continue
        val backend = TailnetBackend.entries.first { it.storageKey == p.identity.backend }
        val account = connections.accountFor(backend, p.identity.account, p.identity.first)
        try {
            connections.control.restoreIdentity(backend.storageKey, account, p.identity.data)
            restored += p.identity
        } catch (e: TailnetException) {
            Diagnostics.event(SettingsBackupper.TAG, "identity not restored: ${e.javaClass.simpleName}")
            failed += p.identity
        }
    }
    return IdentityRestore(restored, plan.filter { it.status != IdentityStatus.Ready }, failed)
}

/** What a restore did, in the person's words: each identity restored, refused (and why) or failed. */
internal fun identityMessage(app: Application, r: IdentityRestore): String {
    val lines = ArrayList<String>()
    if (r.restored.isNotEmpty()) lines += app.getString(R.string.backup_identity_restored, r.restored.joinToString(", ") { it.label() })
    r.refused.forEach { p ->
        lines += app.getString(
            when (p.status) {
                IdentityStatus.Active -> R.string.backup_identity_refused_active
                IdentityStatus.Present -> R.string.backup_identity_refused_present
                else -> R.string.backup_identity_refused_unsupported
            },
            p.identity.label(),
        )
    }
    if (r.failed.isNotEmpty()) lines += app.getString(R.string.backup_identity_failed, r.failed.joinToString(", ") { it.label() })
    return lines.joinToString("\n")
}

/**
 * What an import does for the join flow: the account the file had joined (else its first with a setup)
 * becomes the one its backend runs, and its node's name and management server are set, so the join
 * asks only for a setup key or a sign-in. With that account's identity put back it is joined at once.
 * Nothing on a phone whose tailnet is joined, and nothing for a backend this build does not run.
 */
internal fun joinWrite(connections: Connections, backup: SettingsBackup, restore: IdentityRestore?): TailnetJoinWrite? {
    val p = joinPrefill(backup.tailnets) ?: return null
    val setup = p.setup ?: return null
    val backend = TailnetBackend.entries.firstOrNull { it.storageKey == p.backend } ?: return null
    if (backend !in connections.nodes.available || connections.tailnet.value.enabled) return null
    connections.findAccount(backend, p.account, p.first)?.let(connections::activateAccount)
    val restored = restore?.restored?.any { it.backend == p.backend && it.sameAccount(p) } == true
    return TailnetJoinWrite(backend, setup.hostname, setup.managementUrl, join = restored && setup.joined)
}

/** Binds each tile of [tiles]: a host by [idOf] its name (none: the tile is left as it is). */
internal fun applyTiles(app: Application, tiles: List<TileBinding>, idOf: (String) -> String?) {
    for (t in tiles) {
        val host = t.host
        val tailnet = t.tailnet
        val item = when {
            host != null -> idOf(host)?.let { Connectable.host(it) }
            tailnet != null -> Connectable.tailnet(tailnet)
            else -> null
        } ?: continue
        TileStore.assign(app, t.slot, item)
    }
}

/** A tailnet account's choices in one line, as the import's preview shows them. */
@Composable
private fun policyText(p: TailnetPolicy): String {
    val use = stringResource(if (p.use == TailnetUse.WhileOpen) R.string.tailnet_use_open else R.string.tailnet_use_needed)
    val linger = stringResource(R.string.tailnet_linger) + " " + stringResource(
        when (p.lingerMs) {
            60_000L -> R.string.linger_1
            15 * 60_000L -> R.string.linger_15
            null -> R.string.linger_never
            else -> R.string.linger_5
        },
    )
    val keep = stringResource(
        when (p.keep) {
            BackgroundKeep.Follow -> R.string.bg_keep_tailnet_follow
            BackgroundKeep.Always -> R.string.bg_keep_tailnet_always
            BackgroundKeep.Off -> R.string.bg_keep_tailnet_off
        },
    )
    val notify = stringResource(R.string.tailnet_notify) + " " + stringResource(if (p.notify) R.string.alerts_on else R.string.alerts_off)
    return listOf(use, linger, keep, notify).joinToString(" · ")
}

/** What a tile shows, as the import's preview names it. */
@Composable
private fun tileText(t: TileBinding?): String = when {
    t == null -> stringResource(R.string.tile_free)
    t.host != null -> t.host.orEmpty()
    else -> TailnetBackend.entries.firstOrNull { it.storageKey == t.tailnet }?.displayName ?: t.tailnet.orEmpty()
}

/** The preview's old and new for a tailnet account's choices or a tile. */
@Composable
internal fun tailnetChangeText(c: SettingChange): String = when (c.key) {
    SettingKey.TailnetChoices -> {
        val new = policyText(c.new as TailnetPolicy)
        val old = c.old as? TailnetPolicy
        if (old == null) stringResource(R.string.backup_tailnet_new_account, new)
        else stringResource(R.string.import_change_short, policyText(old), new)
    }
    SettingKey.TailnetSetup -> stringResource(R.string.import_change_short, joinText(c.old as TailnetJoin), joinText(c.new as TailnetJoin))
    else -> stringResource(R.string.import_change_short, tileText(c.old as? TileBinding), tileText(c.new as? TileBinding))
}

/** What the join flow is filled with, in one line: the backend, the node's name, the management server. */
@Composable
private fun joinText(j: TailnetJoin): String {
    val backend = TailnetBackend.entries.firstOrNull { it.storageKey == j.backend }
    val name = j.hostname.ifEmpty { stringResource(R.string.backup_setup_device_name) }
    val server = if (backend == TailnetBackend.Tailscale) "" else j.managementUrl.ifEmpty { stringResource(R.string.backup_setup_cloud) }
    return listOfNotNull(backend?.displayName ?: j.backend, name, server.ifEmpty { null }).joinToString(" · ")
}
