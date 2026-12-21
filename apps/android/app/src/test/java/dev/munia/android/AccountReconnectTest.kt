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

    @Test fun freshSelectionWaitsForAdmissionBeforeReturningItsHandle() {
        var elapsed = 0L
        var checks = 0
        val handle = openAccountHost(false, {}, {
            if (elapsed < 1_000) throw RelayException("not-approved: pending host refresh")
            42L
        }, { elapsed += it }, { elapsed }, { checks++ })
        assertEquals(42L, handle)
        assertEquals(1, checks)
        assertEquals(1_500L, elapsed)
    }

    @Test fun aSuccessfulSelectionCheckCountsTowardsTheHostRefreshDelay() {
        for (checkMs in listOf(400L, 1_500L, 2_300L)) {
            var elapsed = 0L
            var opens = 0
            val waits = mutableListOf<Long>()
            val handle = openAccountHost(false, {}, { deadline ->
                if (++opens == 1) throw RelayException("not-approved: pending")
                assertEquals(checkMs + 12_000L, deadline)
                42L
            }, { waits.add(it); elapsed += it }, { elapsed }, { elapsed += checkMs })
            assertEquals(42L, handle)
            assertEquals(2, opens)
            assertEquals(maxOf(checkMs, 1_500L), elapsed)
            assertEquals(if (checkMs < 1_500L) listOf(1_500L - checkMs) else emptyList(), waits)
        }
    }

    @Test fun revokedSelectionFailsOnTheFirstDenialAndPersistentDenialsAreBounded() {
        var elapsed = 0L
        fun denied(validate: (Long) -> Unit) = assertThrows(RelayException::class.java) {
            openAccountHost(true, {}, { throw RelayException("not-approved: denied") },
                { elapsed += it }, { elapsed }, validate)
        }
        assertEquals("account-session", denied { throw RelayException("account-session: revoked") }.kind)
        assertEquals(0L, elapsed)
        assertEquals("not-approved", denied {}.kind)
        assertEquals(1_500L, elapsed)
    }

    @Test fun anOfflineOrRateLimitedGrantReadIsNotRepeated() {
        var attempts = 0
        var reads = 0
        val error = assertThrows(AccountRateLimited::class.java) {
            openAccountHost(false, {}, {
                attempts++
                throw RelayException("not-approved: pending")
            }, {}, { 0L }, {
                reads++
                throw AccountRateLimited()
            })
        }
        assertEquals("Koelony Cloud is busy. Try again shortly.", error.message)
        assertEquals(1, reads)
        assertEquals(1, attempts)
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
