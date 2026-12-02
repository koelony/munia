package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AccountReconnectTest {
    @Test fun resumesTheSameJobAfterHostRestart() {
        var attempts = 0
        var notices = 0
        val delays = mutableListOf<Long>()
        val handle = openAccountHost(true, { notices++ }, {
            if (++attempts < 3) throw RelayException("timeout: host offline")
            42L
        }, { delays.add(it) }, { 0L })
        assertEquals(42L, handle)
        assertEquals(1, notices)
        assertEquals(listOf(1000L, 2000L), delays)
    }

    @Test fun denialIsFinalAndOutagesAreBounded() {
        for (kind in listOf("not-approved", "unreachable")) {
            var elapsed = 0L
            assertThrows(RelayException::class.java) {
                openAccountHost(true, {}, { throw RelayException("$kind: unavailable") },
                    { elapsed += it }, { elapsed })
            }
            if (kind == "not-approved") assertEquals(0L, elapsed)
            else org.junit.Assert.assertTrue(elapsed in 1 until 120_000)
        }
    }
}
