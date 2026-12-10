package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class ManualPairingAddressTest {
    @Test fun parsesPastedFieldsIndependently() {
        val full = ManualPairingAddress.parse(" 192.168.1.2:1234?code=0123-4567 89ab ")!!
        assertEquals("192.168.1.2",full.ip)
        assertEquals("1234",full.port)
        assertEquals("0123-4567-89AB",full.code)
        assertNull(ManualPairingAddress.parse("100.64.1.2:4321")!!.code)
        assertNull(ManualPairingAddress.parse("10.0.0.2")!!.port)
        for (bad in listOf("junk","10.0.0.1:", "10.0.0.1:0","10.0.0.1:99999","10.0.0.1:123?code=", "10.0.0.1:123?code=123"))
            assertNull(ManualPairingAddress.parse(bad))
    }
}
