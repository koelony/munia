package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class RelayPolishTest {
    @Test fun timeoutMatchesDesktopByteVectors() {
        val cases = mapOf(1 to 26, 1024 to 26, 1025 to 34, 12288 to 114,
            13312 to 122, 13313 to 123, 16384 to 123)
        for ((bytes, seconds) in cases) assertEquals(seconds * 1000L, polishRequestTimeoutMillis(bytes))
        assertNull(polishRequestTimeoutMillis(0))
        assertNull(polishRequestTimeoutMillis(16385))
        assertEquals(26_000L, polishRequestTimeoutMillis("字".repeat(341).toByteArray().size))
        assertEquals(34_000L, polishRequestTimeoutMillis("字".repeat(342).toByteArray().size))
    }

    @Test fun successfulRequestCompletesOnce() {
        val attempt = PolishAttempt("Raw words", 26_000, { 1_000 }, { true })
        assertEquals(26_000L, attempt.beginRequest())
        assertEquals(DictationResult("Polished words"), attempt.complete("Polished words"))
        assertNull(attempt.complete("Late result"))
    }

    @Test fun errorsAndEmptyAnswerReturnRaw() {
        for (reason in listOf(RawDictationReason.POLISH_FAILED, RawDictationReason.NOT_CONFIGURED,
            RawDictationReason.UPDATE_HOST, RawDictationReason.HOST_BUSY, RawDictationReason.TIMED_OUT)) {
            val attempt = PolishAttempt("All the original words", 26_000, { 1_000 }, { true })
            assertEquals(DictationResult("All the original words", reason), attempt.complete(null, reason))
        }
        val blank = PolishAttempt("Raw", 26_000, { 1_000 }, { true })
        assertEquals(DictationResult("Raw", RawDictationReason.POLISH_FAILED), blank.complete(" \n "))
    }

    @Test fun timeoutStartsAtSendAndReturnsRaw() {
        var now = 0L
        val attempt = PolishAttempt("Raw", 123_000, { now }, { true })
        now = RELAY_POLISH_ADMISSION_TIMEOUT_MS - 1
        assertEquals(123_000L, attempt.beginRequest())
        now += 123_000L
        assertEquals(DictationResult("Raw", RawDictationReason.TIMED_OUT), attempt.complete("Late reply"))
    }

    @Test fun cancellationKeepsRawAndIgnoresLateReply() {
        val attempt = PolishAttempt("Raw", 26_000, { 0 }, { true })
        assertEquals(DictationResult("Raw", RawDictationReason.CANCELLED),
            attempt.complete(null, RawDictationReason.CANCELLED))
        assertNull(attempt.complete("Late reply"))
        assertThrows(RelayException::class.java) { attempt.beginRequest() }
    }

    @Test fun routeChangeRejectsSendAndReply() {
        var sameRoute = true
        val attempt = PolishAttempt("Raw", 26_000, { 0 }, { sameRoute })
        sameRoute = false
        assertThrows(RelayException::class.java) { attempt.beginRequest() }
        assertEquals(DictationResult("Raw", RawDictationReason.HOST_CHANGED), attempt.complete("Another route"))
    }
}
