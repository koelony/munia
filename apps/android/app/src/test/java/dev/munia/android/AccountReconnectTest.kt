package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.Assert.assertTrue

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

    @Test fun freshSelectionWaitsForAdmissionBeforeReturningItsHandle() {
        var elapsed = 0L
        var checks = 0
        val handle = openAccountHost(false, {}, {
            if (elapsed < 1_000) throw RelayException("not-approved: pending host refresh")
            42L
        }, { elapsed += it }, { elapsed }, { checks++ })
        assertEquals(42L, handle)
        assertEquals(3, checks)
        assertEquals(1_050L, elapsed)
    }

    @Test fun revokedSelectionFailsOnTheFirstDenialAndPersistentDenialsAreBounded() {
        var elapsed = 0L
        fun denied(validate: (Long) -> Unit) = assertThrows(RelayException::class.java) {
            openAccountHost(true, {}, { throw RelayException("not-approved: denied") },
                { elapsed += it }, { elapsed }, validate)
        }
        assertEquals("account-session", denied { throw RelayException("account-session: revoked") }.kind)
        assertEquals(0L, elapsed)
        assertEquals("account-access", denied {}.kind)
        assertTrue(elapsed in 7_500L..8_000L)
    }

    @Test fun a_gate_stall_during_pending_admission_can_recover() {
        var attempts = 0
        var elapsed = 0L
        val handle = openAccountHost(false, {}, { deadline ->
            when (++attempts) {
                1 -> throw RelayException("not-approved: waiting for host refresh")
                2 -> throw RelayException("account-offline: transient")
                else -> {
                    assertEquals(8000L, deadline)
                    42L
                }
            }
        }, { elapsed += it }, { elapsed }, {})
        assertEquals(42L, handle)
        assertEquals(3, attempts)
    }

    @Test fun grantRereadWaitsOutTransientOfflineAndNeverIgnoresDenial() {
        var elapsed = 0L
        var reads = 0
        fun confirm(denied: Boolean) = confirmSelectionWithin(8000, {
            if (++reads == 1) throw RelayException("account-offline: delayed")
            if (denied) throw RelayException("account-access: revoked")
        }, { elapsed += it }, { elapsed })
        confirm(false)
        assertEquals(2, reads)
        reads = 0
        assertEquals("account-access", assertThrows(RelayException::class.java) { confirm(true) }.kind)
        assertEquals(2, reads)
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
