package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudInputTest {
    private val first = HealthTarget(RelayDevice("https://relay.example", "first"), "session")
    private val second = first.copy(device = first.device!!.copy(hostEndpointId = "second"))

    @Test fun successfulGateExpiresWithoutExtendingOnHits() {
        var now = 100L
        var reads = 0
        val gate = CloudGate { now }
        fun check() = gate.check(first) { reads++ }
        assertFalse(check())
        now += CLOUD_GATE_TTL_MS - 1
        assertTrue(check())
        now++
        assertFalse(check())
        assertEquals(2, reads)
    }

    @Test fun hostAndSessionChangesRequireFreshValidation() {
        val gate = CloudGate { 0 }
        assertFalse(gate.check(first) {})
        assertFalse(gate.check(second) {})
        assertFalse(gate.check(first) {})
        val signedOut = first.copy(accountSession = null)
        assertThrows(RelayException::class.java) {
            gate.check(signedOut) { throw RelayException("account-session: signed out") }
        }
        assertFalse(gate.check(first.copy(accountSession = "new-session")) {})
    }

    @Test fun revocationInvalidatesSuccessAndDenialIsNotCached() {
        val gate = CloudGate { 0 }
        assertFalse(gate.check(first) {})
        gate.invalidate()
        repeat(2) {
            assertThrows(RelayException::class.java) {
                gate.check(first) { throw RelayException("account-access: revoked") }
            }
        }
        assertFalse(gate.check(first) {})
    }

    @Test fun reusesAnAdmittedSessionAndReplacesItOnceAfterFailure() {
        var alive = true
        val closed = mutableListOf<Long>()
        val session = CloudSession({ alive }, closed::add)
        assertEquals(0L, session.reuse(first))
        session.install(first, 11)
        repeat(3) { assertEquals(11L, session.reuse(first)) }
        assertEquals(0L, session.reuse(second))
        alive = false
        assertEquals(0L, session.reuse(first))
        alive = true
        session.install(first, 22)
        assertEquals(22L, session.reuse(first))
        assertTrue(session.clear())
        assertFalse(session.clear())
        assertEquals(listOf(11L, 22L), closed)
    }
}
