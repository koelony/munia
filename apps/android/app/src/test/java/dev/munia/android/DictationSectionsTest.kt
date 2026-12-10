package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class DictationSectionsTest {
    private var current = true
    private val requests = mutableListOf<(RelayEvent) -> Unit>()
    private val results = mutableListOf<Pair<DictationSection, DictationResult>>()
    private var starts = 0
    private var stops = 0
    private val sections = DictationSections(
        { current }, { 0L }, { _, _ -> {} }, { _, _, callback -> requests.add(callback) },
        { error("Only failure and cancellation are sent by this fixture") }, { starts++ }, { stops++ },
        { section, result -> results.add(section to result) },
        prepare = { PolishRequest(byteArrayOf(1), 26_000L) },
    )

    @Test fun useRawTextKeepsSectionsInOrderAndDiscardsTheLateReply() {
        sections.add("first", emptyList(), false)
        sections.add("second", emptyList(), true)
        assertTrue(sections.polishing)
        assertEquals(1, requests.size)
        sections.useRawText()
        assertEquals(DictationResult("first", RawDictationReason.CANCELLED), results.single().second)
        assertEquals(2, requests.size)
        requests.first()(RelayEvent.Failed(RelayFailure.OTHER))
        assertEquals(1, results.size)
        requests.last()(RelayEvent.Failed(RelayFailure.TIMEOUT))
        assertFalse(sections.polishing)
        assertEquals(DictationResult("second", RawDictationReason.TIMED_OUT), results.last().second)
        assertTrue(results.last().first.last)
        assertEquals(2, starts)
        assertEquals(2, stops)
    }

    @Test fun switchedRouteKeepsRawAndNeverSendsTheNextSection() {
        sections.add("first", emptyList(), false)
        sections.add("second", emptyList(), true)
        current = false
        requests.single()(RelayEvent.Failed(RelayFailure.ACCOUNT_ACCESS))
        assertEquals(listOf("first", "second"), results.map { it.second.text })
        assertTrue(results.all { it.second.rawReason == RawDictationReason.HOST_CHANGED })
        assertEquals(1, requests.size)
    }

    @Test fun interruptionRecoversActiveAndQueuedWordsWithoutReleasingLateText() {
        sections.add("first", emptyList(), false)
        sections.add("second", emptyList(), true)
        assertEquals(listOf("first", "second"), sections.recoverUndelivered().map { it.text })
        requests.single()(RelayEvent.Failed(RelayFailure.OTHER))
        assertFalse(sections.polishing)
        assertTrue(results.isEmpty())
    }
}
