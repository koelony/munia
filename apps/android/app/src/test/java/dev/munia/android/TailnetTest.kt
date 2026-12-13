package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class TailnetTest {
    @Test fun requiresVpnAndCgnatOnTheSameNetwork() {
        val tail = listOf("100.64.0.10")
        assertEquals(TailnetState.ACTIVE, TailnetState.resolve(true, true, tail))
        assertEquals(TailnetState.INSTALLED, TailnetState.resolve(true, false, tail))
        assertEquals(TailnetState.ABSENT, TailnetState.resolve(false, true, listOf("192.168.1.20")))
        assertFalse(isTailnetIp("100.128.0.1"))
        assertFalse(isTailnetIp("100.63.255.255"))
        val wifi = RelayDevice("192.168.1.20:42179", "a".repeat(64))
        assertFalse(wifi.hasTailnet)
        assertTrue(wifi.copy(extraLocators = listOf("100.64.0.10:42179")).hasTailnet)
    }
}
