package me.leaver.rexpocket.core

import org.junit.Assert.assertEquals
import org.junit.Test

class AwayCheckTest {
    @Test
    fun comingBackOnTheSameNetworkLeavesTheNodeAlone() {
        val away = AwayCheck()
        away.leave("wifi-42 192.168.1.5/24")
        assertEquals(AwayCheck.Verdict.Unchanged, away.returned("wifi-42 192.168.1.5/24"))
    }

    @Test
    fun aDifferentNetworkOrAddressNeedsNewPaths() {
        val away = AwayCheck()
        away.leave("wifi-42 192.168.1.5/24")
        assertEquals(AwayCheck.Verdict.Changed, away.returned("cell-7 10.1.2.3/30"))
        away.leave("wifi-42 192.168.1.5/24")
        assertEquals(AwayCheck.Verdict.Changed, away.returned("wifi-42 192.168.1.9/24"))
    }

    @Test
    fun noNetworkOnReturnIsLeftToTheCallbackThatSeesItComeBack() {
        val away = AwayCheck()
        away.leave("wifi-42 192.168.1.5/24")
        assertEquals(AwayCheck.Verdict.Offline, away.returned(null))
    }

    @Test
    fun comingBackWithoutHavingLeftIsUnknownAndTreatedAsChanged() {
        assertEquals(AwayCheck.Verdict.Changed, AwayCheck().returned("wifi-42 192.168.1.5/24"))
    }

    @Test
    fun aResetDoneWhileAwayIsNotRepeatedOnReturn() {
        val away = AwayCheck()
        away.leave("wifi-42 192.168.1.5/24")
        away.reset("cell-7 10.1.2.3/30")
        assertEquals(AwayCheck.Verdict.Unchanged, away.returned("cell-7 10.1.2.3/30"))
    }

    @Test
    fun aReturnIsJudgedOnce() {
        val away = AwayCheck()
        away.leave("wifi-42 192.168.1.5/24")
        away.returned("cell-7 10.1.2.3/30")
        assertEquals(AwayCheck.Verdict.Changed, away.returned("cell-7 10.1.2.3/30"))
    }
}
