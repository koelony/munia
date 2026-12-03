package dev.munia.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private val host = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    private val phone = "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f"
    private val tokenText = "QEFCQ0RFRkdISUpLTE1OTw" // bytes 0x40..0x4f
    private val token = ByteArray(16) { (0x40 + it).toByte() }

    private fun v2(overrides: Map<String, String?> = emptyMap()): Map<String, String> = (mapOf(
        "version" to "2", "transport" to "lan", "locator" to "192.168.1.20:42179",
        "hostEndpointId" to host, "pairingToken" to tokenText, "hostName" to "Studio MacBook Pro",
    ) + overrides).filterValues { it != null }.mapValues { it.value!! }

    private fun rejects(fields: Map<String, String>) =
        runCatching { RelayPairingPayload.fromFields(fields) }.exceptionOrNull() is IllegalArgumentException

    @Test fun confirmationCodeMatchesFixedVector() {
        // SHA-256(host ‖ phone ‖ token) = c56705fe…; 0xc56705fe mod 1,000,000 = 863294.
        assertEquals("863294", confirmationCode(host, phone, token))
        assertEquals("863 294", groupedCode("863294"))
    }

    @Test fun confirmationCodeKeepsLeadingZerosAndKeyOrder() {
        val code = confirmationCode(
            "b45c486ff7899610f98a7270a6e35ded774b605c4bf1fcbbcd65e15ef05b4520",
            "a6798b7aa0a61e9ad02f5b756ec5202fd940614ea3bf4f20310a7950ddffd0d3", ByteArray(16))
        assertEquals("640583", code)
        assertEquals(6, confirmationCode(phone, host, token).length)
        assertTrue(confirmationCode(phone, host, token) != confirmationCode(host, phone, token))
    }

    @Test fun parsesVersion2PairingPayloadWithoutExposingTheToken() {
        val payload = RelayPairingPayload.fromFields(v2())
        assertTrue(payload.requestsConnection)
        assertEquals("Studio MacBook Pro", payload.device.title)
        assertEquals("192.168.1.20:42179", payload.device.locator)
        assertArrayEquals(token, payload.token)
        assertEquals(tokenText, RelayPairingPayload.encodeToken(payload.token))
        assertFalse(payload.toString().contains(tokenText))
        payload.forget()
        assertFalse(payload.requestsConnection)
    }

    @Test fun version1StillParsesForManualPairing() {
        val payload = RelayPairingPayload.fromFields(v2(mapOf("version" to "1", "pairingToken" to null, "hostName" to null)))
        assertFalse(payload.requestsConnection)
        assertNull(payload.device.hostName)
        assertEquals("192.168.1.20:42179", payload.device.title)
    }

    @Test fun buildsBothDirectLocatorsForEitherPayloadVersion() {
        val primary = "192.168.1.20:42179"
        val tail = "100.64.0.10:42179"
        for (version in listOf("1", "2")) {
            val fields = v2(mapOf("version" to version))
            assertEquals(primary, RelayPairingPayload.fromFields(fields).device.nativeLocators)
            assertEquals("$primary,$tail", RelayPairingPayload.fromFields(fields, listOf(tail, primary, tail)).device.nativeLocators)
            for (bad in listOf("100.63.0.10:9", "100.128.0.10:9", "127.0.0.1:9", "100.64.0.10:0")) {
                assertTrue(runCatching { RelayPairingPayload.fromFields(fields, listOf(bad)) }.isFailure)
            }
        }
    }

    @Test fun rejectsBadVersion2Tokens() {
        assertTrue(rejects(v2(mapOf("pairingToken" to null))))
        assertTrue(rejects(v2(mapOf("pairingToken" to "$tokenText=="))))          // padded
        assertTrue(rejects(v2(mapOf("pairingToken" to tokenText.dropLast(1)))))   // 21 chars
        assertTrue(rejects(v2(mapOf("pairingToken" to tokenText.replace('E', '+')))))
        assertTrue(rejects(v2(mapOf("pairingToken" to tokenText.dropLast(1) + "x")))) // non-canonical tail
        assertTrue(rejects(v2(mapOf("hostName" to null))))
        assertTrue(rejects(v2(mapOf("hostName" to "  "))))
        assertTrue(rejects(v2(mapOf("hostName" to "Mac\u0007"))))
        assertTrue(rejects(v2(mapOf("version" to "3"))))
        assertTrue(rejects(v2(mapOf("locator" to "8.8.8.8:42179"))))
    }

    @Test fun deviceNameIsTrimmedBoundedAndFallsBack() {
        assertEquals("Xperia 1 VII", pairingDeviceName("  Xperia 1 VII \n", "XQ-FS72"))
        assertEquals("XQ-FS72", pairingDeviceName("\t ", "XQ-FS72"))
        assertEquals("Android phone", pairingDeviceName(null, null))
        val long = "😀".repeat(70)
        assertEquals(64, pairingDeviceName(long, null).let { it.codePointCount(0, it.length) })
    }

    @Test fun mapsHostReplies() {
        assertEquals(PairingStatus.APPROVED, PairingStatus.of("approved"))
        assertEquals(PairingStatus.INVALID_TOKEN, PairingStatus.of("invalid_token"))
        assertEquals(PairingStatus.ERROR, PairingStatus.of("maybe"))
        assertEquals(PairingStatus.ERROR, PairingStatus.of(null))
    }

    private fun flowAfter(outcome: PairingOutcome): Pair<PairingFlow, RelayPairingPayload> {
        val payload = RelayPairingPayload.fromFields(v2())
        val flow = PairingFlow(payload)
        assertTrue(flow.request())
        flow.sent()
        assertEquals(PairingState.Waiting, flow.state)
        flow.finish(outcome)
        return flow to payload
    }

    @Test fun approvalBurnsTheToken() {
        val (flow, payload) = flowAfter(PairingOutcome.Replied(PairingStatus.APPROVED))
        assertEquals(PairingState.Approved, flow.state)
        assertFalse(payload.requestsConnection)
        assertFalse(flow.request())
    }

    @Test fun denialBusyAndTimeoutsRetryWithTheSameToken() {
        listOf(
            PairingOutcome.Replied(PairingStatus.DENIED) to PairingState.Reason.DENIED,
            PairingOutcome.Replied(PairingStatus.BUSY) to PairingState.Reason.BUSY,
            PairingOutcome.Replied(PairingStatus.ERROR) to PairingState.Reason.ERROR,
            PairingOutcome.NoAnswer to PairingState.Reason.NO_ANSWER,
            PairingOutcome.Failed(RelayFailure.UNREACHABLE) to PairingState.Reason.ERROR,
        ).forEach { (outcome, reason) ->
            val (flow, payload) = flowAfter(outcome)
            assertEquals(PairingState.Retryable(reason), flow.state)
            assertTrue(payload.requestsConnection)
            assertTrue(flow.request())
            assertEquals(PairingState.Sending, flow.state)
        }
    }

    @Test fun expiredAndInvalidTokensNeedARescan() {
        listOf(PairingStatus.EXPIRED, PairingStatus.INVALID_TOKEN).forEach {
            val (flow, payload) = flowAfter(PairingOutcome.Replied(it))
            assertEquals(PairingState.Rescan, flow.state)
            assertFalse(payload.requestsConnection)
            assertFalse(flow.request())
        }
    }

    @Test fun cancelReturnsToConfirmAndIgnoresLateResults() {
        val payload = RelayPairingPayload.fromFields(v2())
        val flow = PairingFlow(payload)
        flow.request()
        flow.cancel()
        assertEquals(PairingState.Confirm, flow.state)
        flow.finish(PairingOutcome.Replied(PairingStatus.APPROVED))
        assertEquals(PairingState.Confirm, flow.state)
        assertTrue(payload.requestsConnection)
    }
}
