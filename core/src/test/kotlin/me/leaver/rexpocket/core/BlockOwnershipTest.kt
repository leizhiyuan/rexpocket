package me.leaver.rexpocket.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Who owns the shown pane, decided from Rex's `block_owner_changed` events the way the desktop
 * client decides it: one claim at a time, and a pane another client takes is handed back.
 */
class BlockOwnershipTest {
    private val me = "client:phone"
    private val desk = "client:desk"
    private val block = "block:1"
    private val other = "block:2"

    private fun change(owner: String?, previous: String? = null, reason: OwnerReason = OwnerReason.Take) =
        OwnerChange(block, owner, previous, reason)

    @Test
    fun aShownPaneIsTakenWhenRexNamesNoOwner() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aShownPaneThisPhoneOwnsIsNotTakenAgain() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        assertEquals(OwnershipDecision.Owned, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aShownPaneAnotherClientOwnsIsTakenOnSight() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aReleasedPaneIsLeftToTheDesktop() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        assertEquals(OwnershipDecision.Idle, ownership.onShown(me, block, released = true))
    }

    @Test
    fun aClaimOnTheWireIsNotSentTwice() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // The pane is shown again or another event arrives while the answer is outstanding.
        assertEquals(OwnershipDecision.Idle, ownership.onShown(me, block, released = false))
        assertEquals(OwnershipDecision.Idle, ownership.onOwnerChanged(me, block, shown = true, released = false, change(null)))
        // The answer names this phone: the pane is settled as ours and claims need no guard now.
        ownership.claimSettled(block, me)
        assertEquals(me, ownership.ownerOf(block))
        assertEquals(OwnershipDecision.Owned, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aClaimThatCouldNotBeSentIsSentAgain() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        ownership.abandonClaim(block)
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aPaneTakenFromThisPhoneIsHandedBack() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        val decision = ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, me))
        assertEquals(OwnershipDecision.Yield, decision)
        assertEquals(desk, ownership.ownerOf(block))
    }

    @Test
    fun aPaneAnotherClientTakesBeforeThisPhoneHasItIsHandedBackToo() {
        // Nothing to fight over: the desktop is at the desk, so its pane stays its own.
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to null))
        assertEquals(
            OwnershipDecision.Yield,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, null)),
        )
    }

    @Test
    fun aReleasedPaneIsNeverClaimedAgain() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = true, change(desk, me)),
        )
        assertEquals(OwnershipDecision.Idle, ownership.onShown(me, block, released = true))
    }

    @Test
    fun aPaneAnotherClientLetsGoIsTakenByTheShownPane() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        // The desktop disowned the pane, or its client left: it is free, and the phone is on it.
        assertEquals(
            OwnershipDecision.Claim,
            ownership.onOwnerChanged(
                me, block, shown = true, released = false,
                change(owner = null, previous = desk, reason = OwnerReason.Disown),
            ),
        )
        assertNull(ownership.ownerOf(block))
    }

    @Test
    fun aPaneThisPhoneLostTheClaimOnIsTakenAgain() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        // Rex dropped this phone's claim itself; that is not a release the person asked for.
        assertEquals(
            OwnershipDecision.Claim,
            ownership.onOwnerChanged(
                me, block, shown = true, released = false,
                change(owner = null, previous = me, reason = OwnerReason.Lost),
            ),
        )
    }

    @Test
    fun aPaneNobodyOwnsIsLeftAloneWhenThePhoneIsNotOnIt() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(
                me, block, shown = false, released = false,
                change(owner = null, previous = desk, reason = OwnerReason.Disown),
            ),
        )
    }

    @Test
    fun aReconnectDoesNotTakeAPaneAnotherClientHas() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        // The pane was already on screen and only the connection came back: the desktop keeps it.
        assertEquals(
            OwnershipDecision.Yield,
            ownership.onShown(me, block, released = false, takeFromOthers = false),
        )
        // Showing a pane for the first time is a different act, and takes it as before.
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, other, released = false))
        ownership.claimSettled(other, me)
        ownership.seed(mapOf(other to desk))
        assertEquals(
            OwnershipDecision.Claim,
            ownership.onShown(me, other, released = false, takeFromOthers = true),
        )
    }

    @Test
    fun aReconnectTakesAPaneNobodyOwnsAgain() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to null))
        // Rex released the claim when the client left and nothing else took it: it is ours again.
        assertEquals(
            OwnershipDecision.Claim,
            ownership.onShown(me, block, released = false, takeFromOthers = false),
        )
    }

    @Test
    fun anAnswerOlderThanAChangeOfOwnerDoesNotNameTheOwner() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // The desktop took the pane while this phone's own_block was on the wire.
        ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, me))
        // Its answer arrives late and still says the claim won: the newer event stands.
        assertEquals(me, ownership.claimSettled(block, me))
        assertEquals(desk, ownership.ownerOf(block))
    }

    @Test
    fun aStaleChangeOfOwnerBeforeThisPhoneTookThePaneDoesNotOutrankTheAnswer() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // A change queued before own_block was applied still names the desktop when it arrives.
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, me)),
        )
        // The answer says this phone won, and the stale change must not make it yield.
        assertEquals(me, ownership.claimSettled(block, me))
        assertEquals(desk, ownership.ownerOf(block))
    }

    @Test
    fun aChangeNamingThisPhoneAfterAStaleOneKeepsTheClaimsAnswer() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, me)),
        )
        // The claim took effect before the answer: Rex names this phone next.
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(me, desk)),
        )
        assertEquals(me, ownership.claimSettled(block, me))
        assertEquals(me, ownership.ownerOf(block))
    }

    @Test
    fun aPaneThisPhoneDisownedIsNotClaimedAgainByItsOwnEvent() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        // session.disown_block answers with the owner this phone gave up; taking it here again
        // would undo the release the answer ends.
        val decision =
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(null, me, OwnerReason.Disown))
        assertEquals(OwnershipDecision.Idle, decision)
    }

    @Test
    fun aChangeThatArrivesWhileTheClaimIsOnTheWireWaitsForTheAnswer() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // A change that names another client while the claim is on the wire says nothing new.
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, null)),
        )
    }

    @Test
    fun aChangeNamingThisPhoneWhileTheClaimIsOnTheWireWaitsForTheAnswer() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // Rex names this phone before its answer arrives, but the claim is still on the wire.
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(me, null)),
        )
        assertEquals(me, ownership.ownerOf(block))
        // Showing the pane again still waits for the answer instead of settling the claim.
        assertEquals(OwnershipDecision.Idle, ownership.onShown(me, block, released = false))
        ownership.claimSettled(block, me)
        assertEquals(OwnershipDecision.Owned, ownership.onShown(me, block, released = false))
    }

    @Test
    fun aChangeNamingAnotherClientAfterThisPhoneStillOutranksTheClaimsAnswer() {
        val ownership = BlockOwnership()
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(me, null)),
        )
        // The desktop took the pane while the answer was still on the wire.
        assertEquals(
            OwnershipDecision.Idle,
            ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, me)),
        )
        // The late answer names this phone, but the newer event stands.
        assertEquals(desk, ownership.claimSettled(block, me))
        assertEquals(desk, ownership.ownerOf(block))
    }

    @Test
    fun anotherPanesChangeIsRememberedAndDecidesNothing() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        val decision = ownership.onOwnerChanged(me, other, shown = false, released = false, change(desk, null))
        assertEquals(OwnershipDecision.Idle, decision)
        assertEquals(desk, ownership.ownerOf(other))
    }

    @Test
    fun aViewOnlyFillsInWhatTheEventsHaveNotNamed() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to desk))
        // A view fetched in answer to an event can still name the old owner: it must not win.
        ownership.noteOwners(mapOf(block to me, other to desk))
        assertEquals(desk, ownership.ownerOf(block))
        assertEquals(desk, ownership.ownerOf(other))
        // An event that says nobody owns a pane is not undone by a view that still says it does.
        ownership.seed(mapOf(block to null))
        ownership.noteOwners(mapOf(block to desk))
        assertNull(ownership.ownerOf(block))
    }

    @Test
    fun aNewConnectionForgetsTheOldOwnersAndClaim() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        assertEquals(OwnershipDecision.Owned, ownership.onShown(me, block, released = false))
        ownership.reset()
        assertNull(ownership.ownerOf(block))
        // The old client's ownership says nothing about the new one: the pane is claimed again.
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
    }

    @Test
    fun forgettingABlockDropsItsOwnerAndClaim() {
        val ownership = BlockOwnership()
        ownership.seed(mapOf(block to me))
        assertEquals(OwnershipDecision.Owned, ownership.onShown(me, block, released = false))
        ownership.forget(block)
        assertNull(ownership.ownerOf(block))
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, block, released = false))
        // A block closed while its claim was on the wire can be claimed again when it comes back.
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, other, released = false))
        ownership.forget(other)
        assertEquals(OwnershipDecision.Claim, ownership.onShown(me, other, released = false))
    }

    @Test
    fun theAnswerToAClaimBecomesTheKnownOwner() {
        val ownership = BlockOwnership()
        ownership.onShown(me, block, released = false)
        // Rex named another client in its answer: the claim did not win.
        ownership.claimSettled(block, desk)
        assertEquals(desk, ownership.ownerOf(block))
        assertEquals(OwnershipDecision.Yield, ownership.onOwnerChanged(me, block, shown = true, released = false, change(desk, desk)))
    }

    @Test
    fun anOwnerChangePayloadIsReadWithItsReason() {
        val parsed = parseOwnerChange(
            JSONObject()
                .put("block_id", block)
                .put("owner", desk)
                .put("previous", me)
                .put("reason", "take"),
        )
        assertEquals(OwnerChange(block, desk, me, OwnerReason.Take), parsed)
        val unknown = parseOwnerChange(JSONObject().put("block_id", block).put("reason", "from-the-future"))
        assertEquals(OwnerReason.Unknown, unknown?.reason)
        assertNull(parseOwnerChange(JSONObject().put("owner", desk)))
    }
}
