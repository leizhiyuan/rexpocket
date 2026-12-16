package me.leaver.rexpocket.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailscaleLinkResetTest {
    @Test
    fun initialLinkPropertiesCallbackDoesNotTriggerReset() {
        assertFalse(shouldResetForLinkAddresses(previous = null, current = listOf("192.168.1.5/24")))
    }

    @Test
    fun unchangedLinkAddressesDoNotTriggerReset() {
        val addrs = listOf("192.168.1.5/24", "fe80::1/64")
        assertFalse(shouldResetForLinkAddresses(previous = addrs, current = listOf("192.168.1.5/24", "fe80::1/64")))
    }

    @Test
    fun changedLinkAddressesTriggerReset() {
        assertTrue(
            shouldResetForLinkAddresses(
                previous = listOf("192.168.1.5/24"),
                current = listOf("192.168.1.9/24"),
            ),
        )
        assertTrue(
            shouldResetForLinkAddresses(
                previous = listOf("192.168.1.5/24"),
                current = listOf("192.168.1.5/24", "2001:db8::1/64"),
            ),
        )
    }
}
