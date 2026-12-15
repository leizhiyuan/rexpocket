package me.leaver.rexpocket.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingCodeTest {
    private val rexCode = "https://jordans-macbook-air-2-rex.tail29b49f.ts.net"

    @Test
    fun readsTheAddressRexShows() {
        assertEquals(rexCode, PairingCode.address(rexCode))
        val host = HostAddressParser.parse(rexCode)!!
        assertEquals("jordans-macbook-air-2-rex.tail29b49f.ts.net", host.host)
        assertEquals(443, host.port)
        assertEquals(false, host.plaintext)
        assertEquals(true, host.viaTailscale)
    }

    @Test
    fun trimsTheCodeAndStripsATrailingSlashAndKeepsAPort() {
        assertEquals(rexCode, PairingCode.address("  $rexCode\n"))
        assertEquals(rexCode, PairingCode.address("$rexCode/"))
        assertEquals("http://10.0.0.5:7297", PairingCode.address("http://10.0.0.5:7297"))
        assertEquals("HTTPS://mac.tail1.ts.net", PairingCode.address("HTTPS://mac.tail1.ts.net"))
        assertEquals("https://[fd7a:115c:a1e0::1]:7297", PairingCode.address("https://[fd7a:115c:a1e0::1]:7297/"))
    }

    @Test
    fun refusesCodesThatAreNotAServerAddress() {
        assertNull(PairingCode.address(""))
        assertNull(PairingCode.address("hello"))
        assertNull(PairingCode.address("mac.tail1.ts.net"))
        assertNull(PairingCode.address("ssh://me@mac.local"))
        assertNull(PairingCode.address("WIFI:T:WPA;S:home;P:secret;;"))
        assertNull(PairingCode.address("https://example.com/pair?token=abc"))
        assertNull(PairingCode.address("https://example.com/#frag"))
        assertNull(PairingCode.address("https://user@mac.tail1.ts.net"))
        assertNull(PairingCode.address("https://mac.tail1.ts.net two"))
        assertNull(PairingCode.address("https://mac.tail1.ts.net:99999"))
        assertNull(PairingCode.address("https://" + "a".repeat(300)))
        assertNull(PairingCode.address("https://foo!bar\$baz"))
        assertNull(PairingCode.address("https://."))
        assertNull(PairingCode.address("https://-bad.ts.net"))
        assertNull(PairingCode.address("https://a..b.ts.net"))
        assertNull(PairingCode.address("https://[not-ipv6]"))
    }
}
