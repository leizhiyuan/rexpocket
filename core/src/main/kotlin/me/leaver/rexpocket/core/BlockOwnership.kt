package me.leaver.rexpocket.core

/**
 * Why Rex says a block's owner changed; the values its `block_owner_changed` events carry today,
 * and [Unknown] for one a newer server sends.
 */
internal enum class OwnerReason { Take, Request, Disown, Disconnect, Create, Restore, Lost, Unknown }

/** One `block_owner_changed` payload: who owns [blockId] now, if anyone, and who did before. */
internal data class OwnerChange(
    val blockId: String,
    val owner: String?,
    val previous: String?,
    val reason: OwnerReason,
)

/** What the session should do about the shown pane after an ownership change. */
internal enum class OwnershipDecision {
    /** Leave the pane as it is: it is another client's, or nothing is to be done yet. */
    Idle,

    /** The shown pane is this phone's now. */
    Owned,

    /** Another client has the shown pane: hand it back and stop claiming it. */
    Yield,

    /** Claim the shown pane, as the phone does when it shows one. */
    Claim,
}

/**
 * Who owns each pane, as Rex reports it, and whether this phone is claiming one.
 *
 * Rex sends `block_owner_changed` for every change of owner, naming the new owner, the one before
 * and why it changed. That event is the authority here, the way it is in the desktop client: a
 * `session.view` fetched in answer to the event can still name the old owner, so a view only seeds
 * what the events have not described - the snapshot of a new connection and blocks never seen
 * before.
 *
 * The rules are the desktop client's. A pane is taken when it is shown. A pane another client takes
 * from this phone is handed back, never taken again in a loop: the desktop takes a pane when its
 * own window is focused, and taking it back made the two trade it every few seconds. And a claim
 * that has not been answered is not sent again - one outstanding claim at a time.
 */
internal class BlockOwnership {
    /** The last owner each block was reported to have; a null value means nobody owns it. */
    private val owners = HashMap<String, String?>()

    /** The block whose claim is on the wire, if one is: the single-flight guard. */
    private var pending: String? = null

    /**
     * Counts the changes that name another client, which are the ones a claim's answer can lose a
     * race with. A change that names nobody, or this phone, says nothing against the answer.
     */
    private var epoch = 0L

    /** The [epoch] the pending claim was sent in. */
    private var claimEpoch = 0L

    /**
     * True once a change naming this phone arrives while its claim is on the wire, so a later
     * change naming another client is a takeover after the claim took effect, not a stale one.
     */
    private var claimSeen = false

    /** A new control connection is a new client: the old owners and any claim describe the old one. */
    @Synchronized
    fun reset() {
        owners.clear()
        pending = null
        claimSeen = false
    }

    /** Takes the owners of a connection's first snapshot; events take over from there. */
    @Synchronized
    fun seed(snapshot: Map<String, String?>) {
        owners.putAll(snapshot)
    }

    /** Fills in blocks the events have not named yet; a later view never overrides one that they have. */
    @Synchronized
    fun noteOwners(view: Map<String, String?>) {
        for ((block, owner) in view) {
            if (!owners.containsKey(block)) owners[block] = owner
        }
    }

    @Synchronized
    fun forget(blockId: String) {
        owners.remove(blockId)
        if (pending == blockId) {
            pending = null
            claimSeen = false
        }
    }

    @Synchronized
    fun ownerOf(blockId: String): String? = owners[blockId]

    /**
     * The pane was just shown: this phone takes it, unless Rex already names this client as its
     * owner or a claim for it is still unanswered.
     *
     * [takeFromOthers] is false when the pane was already on screen and only the connection came
     * back. Then a pane another client owns is handed back as [OwnershipDecision.Yield] rather than
     * taken: the desktop may have taken it while the phone was away, and taking it now would be
     * the fight that a yield ends. A pane nobody owns is still taken, as when it was shown.
     */
    @Synchronized
    fun onShown(
        me: String,
        blockId: String,
        released: Boolean,
        takeFromOthers: Boolean = true,
    ): OwnershipDecision {
        if (pending == blockId) return OwnershipDecision.Idle
        if (owners[blockId] == me) return OwnershipDecision.Owned
        if (released) return OwnershipDecision.Idle
        if (!takeFromOthers && owners[blockId] != null) return OwnershipDecision.Yield
        return claim(blockId)
    }

    /**
     * Rex reported a change of owner. [shown] is true for the pane on screen, which is the only one
     * this phone claims or hands back; every other block is remembered and left alone. [released]
     * is true while the user handed this pane back, which keeps it the desktop's.
     */
    @Synchronized
    fun onOwnerChanged(
        me: String,
        blockId: String,
        shown: Boolean,
        released: Boolean,
        change: OwnerChange,
    ): OwnershipDecision {
        if (change.owner != null && change.owner != me) epoch++
        owners[blockId] = change.owner
        // A claim for this pane is on the wire: its answer decides, not an older change.
        if (pending == blockId) {
            if (change.owner == me) claimSeen = true
            return OwnershipDecision.Idle
        }
        if (change.owner == me) return OwnershipDecision.Owned
        if (!shown || released) return OwnershipDecision.Idle
        if (change.owner == null) {
            // Nobody owns it now. This is also how this phone's own disown comes back, and taking
            // the pane again there is the fight with the desktop that a release ends. Anything
            // else - another client let go, or this client lost the claim - leaves it free to take.
            val ownDisown = change.previous == me && change.reason != OwnerReason.Lost &&
                change.reason != OwnerReason.Disconnect
            return if (ownDisown) OwnershipDecision.Idle else claim(blockId)
        }
        // Another client took the pane: hand it back rather than fight for it, as the desktop does
        // when the phone takes one of its panes.
        return OwnershipDecision.Yield
    }

    /**
     * The claim finished: [owner] is what Rex answered with, or null when it could not be sent.
     *
     * Returns the owner the caller should act on: the event that superseded the answer when the
     * claim had already taken effect before a takeover, or [owner] otherwise.
     */
    @Synchronized
    fun claimSettled(blockId: String, owner: String?): String? {
        // An answer that arrives after a change of owner is older than that change, so it only
        // settles the claim: it must not name an owner the events already replaced.
        val isPending = pending == blockId
        val current = isPending && claimEpoch == epoch
        val superseded = isPending && claimSeen && owners[blockId] != null && owners[blockId] != owner
        if (isPending) {
            pending = null
            claimSeen = false
        }
        if (owner != null && current) owners[blockId] = owner
        return if (superseded) owners[blockId] else owner
    }

    /** The claim ended without an answer; it may be sent again on the next change. */
    @Synchronized
    fun abandonClaim(blockId: String) {
        if (pending == blockId) {
            pending = null
            claimSeen = false
        }
    }

    /**
     * Opens the claim for a pane this phone decided to take - Take over, or a pane that became
     * free - so that a change of owner arriving while it is on the wire waits for its answer
     * instead of naming an owner behind it. Claiming the same pane again changes nothing.
     */
    @Synchronized
    fun openClaim(blockId: String) {
        if (pending == blockId) return
        pending = blockId
        claimEpoch = epoch
        claimSeen = false
    }

    private fun claim(blockId: String): OwnershipDecision {
        // One claim per pane on the wire: an answer still being waited for is not sent again.
        if (pending == blockId) return OwnershipDecision.Idle
        pending = blockId
        claimEpoch = epoch
        claimSeen = false
        return OwnershipDecision.Claim
    }
}

/** Reads a `block_owner_changed` payload, or null when it names no block. */
internal fun parseOwnerChange(payload: org.json.JSONObject): OwnerChange? {
    val block = payload.optNullableString("block_id") ?: return null
    return OwnerChange(
        blockId = block,
        owner = payload.optNullableString("owner"),
        previous = payload.optNullableString("previous"),
        reason = when (payload.optNullableString("reason")) {
            "take" -> OwnerReason.Take
            "request" -> OwnerReason.Request
            "disown" -> OwnerReason.Disown
            "disconnect" -> OwnerReason.Disconnect
            "create" -> OwnerReason.Create
            "restore" -> OwnerReason.Restore
            "lost" -> OwnerReason.Lost
            else -> OwnerReason.Unknown
        },
    )
}
