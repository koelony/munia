package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RelayTest {
    @Test fun bridgeIsUnavailableOnTheJvm() {
        assertFalse(RelayNative.available)
    }

    @Test fun mapsBridgeFailureKinds() {
        assertEquals(RelayFailure.NOT_APPROVED, RelayFailure.of(RelayException("not-approved: the host has not paired")))
        assertEquals(RelayFailure.UNREACHABLE, RelayFailure.of(RelayException("unreachable: transport failed")))
        assertEquals(RelayFailure.TIMEOUT, RelayFailure.of(RelayException("timeout: operation timed out")))
        assertEquals(RelayFailure.BUSY, RelayFailure.of(RelayException("busy: at its session limit")))
        assertEquals(RelayFailure.BAD_RESPONSE, RelayFailure.of(RelayException("bad-response: reply is not UTF-8")))
        assertEquals(RelayFailure.OTHER, RelayFailure.of(RelayException("internal: native panic")))
        assertEquals(RelayFailure.OTHER, RelayFailure.of(IllegalStateException("boom")))
    }

    @Test fun relayLimitMatchesTheHostAndFrameCap() {
        val wave = WAVE_HEADER_BYTES + stopAfterMillis(RELAY_HOST_MAX_SECONDS) * BYTES_PER_SECOND / 1000
        // A take that auto-stops at the Relay limit always fits one request.
        assertNull(relayRejection(stopAfterMillis(RELAY_HOST_MAX_SECONDS).toInt(), wave))
        assertEquals(RelayFailure.TOO_LARGE, relayRejection(RELAY_HOST_MAX_SECONDS * 1000 + 1, wave))
        assertEquals(RelayFailure.TOO_LARGE, relayRejection(1000, RELAY_MAX_REQUEST_BYTES + 1L))
        // The Host's 15 s PCM budget (relay_wav.rs) is 480,000 bytes; ours stays under it.
        assertEquals(true, wave - WAVE_HEADER_BYTES <= SAMPLE_RATE * 2L * 15)
    }

    @Test fun failuresExplainWhatToDo() {
        RelayFailure.entries.forEach {
            assertEquals(false, it.title().isBlank())
            assertEquals(false, it.advice("192.168.1.20:42179").isBlank())
        }
        assertEquals(true, RelayFailure.UNREACHABLE.advice("192.168.1.20:42179").contains("192.168.1.20:42179"))
        // A silent locator surfaces as a connect timeout, so it names the address too.
        assertEquals(true, RelayFailure.TIMEOUT.advice("192.168.1.20:42179").contains("192.168.1.20:42179"))
    }
}
