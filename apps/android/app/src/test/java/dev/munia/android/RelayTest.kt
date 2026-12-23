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

    /** The native bridge constructs the exception by this name and with only a message. */
    @Test fun theBridgeCanCreateItsException() {
        val error = Class.forName("dev.munia.android.RelayException").getConstructor(String::class.java)
            .newInstance("unreachable: transport failed") as Throwable
        assertEquals(RelayFailure.UNREACHABLE, RelayFailure.of(error))
    }

    @Test fun relayLimitMatchesTheHostAndFrameCap() {
        val chunk = WAVE_HEADER_BYTES + ChunkPolicy.HARD_SECONDS.toLong() * BYTES_PER_SECOND
        assertNull(relayRejection(ChunkPolicy.HARD_SECONDS * 1000, chunk))
        assertEquals(RelayFailure.TOO_LARGE, relayRejection(RELAY_HOST_MAX_SECONDS * 1000 + 1, chunk))
        assertEquals(RelayFailure.TOO_LARGE, relayRejection(1000, RELAY_HOST_MAX_WAV_BYTES + 1L))
        // The Host's cap is exactly 30 s of PCM16 plus the 44-byte header, inside the 1 MiB frame.
        assertEquals(RELAY_HOST_MAX_WAV_BYTES.toLong(), WAVE_HEADER_BYTES + 30L * BYTES_PER_SECOND)
        assertEquals(true, RELAY_HOST_MAX_WAV_BYTES < RELAY_MAX_REQUEST_BYTES)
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
