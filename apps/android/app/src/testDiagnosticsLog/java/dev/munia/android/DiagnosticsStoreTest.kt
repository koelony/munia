package dev.munia.android

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

class DiagnosticsStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private var time = Instant.parse("2026-01-01T00:15:00Z").toEpochMilli()

    @Test fun retainsTimestampsVersionAndReviewedKotlinAndNativeEvents() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        val events = listOf(
            "Relay transport: $RELAY_TRANSPORT_NOTE",
            "Cloud session path=relay elapsed_ms=23",
            "Cloud path changed from=relay to=tailscale elapsed_ms=101",
            "Cloud warm path=tailscale outcome=ok reused=true account_cached=true account_ms=0 connect_ms=12 total_ms=19",
            "Relay speech path=relay outcome=timeout reused=false connect_ms=10 account_cached=n/a account_ms=0 " +
                "queue_ms=10 upload_enqueue_ms=-1 request_ms=10000 total_ms=10020",
            "Account DeviceService/List: transport SocketTimeoutException after 110ms",
            "Cloud warm path=tailscale outcome=ok total_ms=19",
            "Koel Cloud API endpoint=DeviceService/List status=200 duration_ms=17",
            "Koel Cloud API endpoint=DeviceService/Revoke status=200 duration_ms=19",
            "Koel Cloud API endpoint=DeviceService/Remove status=200 duration_ms=18",
            "Koel Cloud API endpoint=DictionaryService/GetStatus status=200 duration_ms=14",
            "Koel Cloud API endpoint=DictionaryService/Sync status=200 duration_ms=22",
            "Koel Cloud API endpoint=DictionaryService/DeleteAll status=200 duration_ms=16",
            "Koel Cloud API endpoint=UsageService/GetCurrent status=200 duration_ms=15",
            "Koel Cloud API endpoint=PairingService/Get status=0 duration_ms=54",
            "Koel Cloud API hour_summary window_ms=3600000 total=0 counts=-",
            "Koel Cloud API hour_summary window_ms=3600000 total=10 counts=DeviceService/List:200=4,DictionaryService/Sync:200=2,PairingService/Get:0=2,UsageService/GetCurrent:200=2",
            "Koel Cloud account transition=session-expired",
            "Koel Cloud account transition=polling-stopped",
            "Koel Cloud account transition=polling-resumed",
            "Bubble window event changes=3 overlay=true editor_eligible=true",
            "Bubble window flags changed role=card touchable=true focusable=false",
            "Bubble window added role=artwork reason=editor_focused touchable=false focusable=false",
            "Bubble window remove requested role=control reason=non_editor_window touchable=true",
            "Bubble position animation axis=x cause=idle_tuck from_px=960 to_px=980",
            "Bubble position animation axis=y cause=gesture_release from_px=-3 to_px=0",
            "Editor readback surface=bubble attempt=2 outcome=mismatch elapsed_ms=217",
            "Bubble IME selection changed overlay=true",
            "Relay voice check: duration_ms=350 peak_dbfs=-27 loud_dbfs=-30 noise_dbfs=-56 voiced_ms=290 speech_run_ms=260 checked_ms=350 check_ms=41 by=detector decision=speech",
            "Voice transport: hosted HTTPS",
            "Hosted voice check: duration_ms=350 peak_dbfs=-27 loud_dbfs=-30 noise_dbfs=-56 voiced_ms=290 speech_run_ms=-1 checked_ms=-1 check_ms=3 by=loudness decision=speech",
            "No words: reason=no_signal duration_ms=1900 peak_dbfs=-100 loud_dbfs=-100 noise_dbfs=-100 voiced_ms=0",
            "Speech detector unavailable: IllegalArgumentException",
            "Hosted inference status=429 outcome=rate_limited total_ms=47",
            "Hosted inference status=0 outcome=hosted-network total_ms=32",
            "DICTATE start: surface=keyboard backend=HOSTED chunked",
            "Chunk 0 done: 47 ms",
            "Dictation commit: gaps=0, last=true, inserted=true",
            "Bubble hold microphone finger_ms=371",
            "Bubble hold part=0 settled audio_ms=4180",
            "Bubble hold ended how=released recorded_ms=9120 first_text_ms=640 updates=9 requests=0 failures=0 sent_audio_ms=0 settled=1",
            "Live text outcome=ok ready_ms=212 over_ms=9630 drafts=11 model_ms=96 finals=2 fallbacks=0",
            "Live text outcome=unsupported ready_ms=-1 over_ms=48 drafts=0 model_ms=-1 finals=0 fallbacks=1",
            "Bubble connection card retry",
            "Bubble connection card dismissed",
            "Bubble connection card reopened",
            "Bubble visibility show=false reason=non_editor_window",
            "Floating bubble delivery: copy route_changed",
            "Floating bubble delivery: copy focused_editor_changed",
            "Floating bubble delivery: input_connection silent_using_field",
            "Floating bubble delivery: input_connection committed_confirmed_field",
            "Bubble input connection probe surrounding=none",
            "Bubble take finished inserted_any=true copy_offered=false gaps=0 raw_reason=none note=false",
            "Bubble field fallback unavailable reason=no_focused_field",
            "Bubble field fallback using the take's editor",
            "Bubble copy tapped copied=true",
            "Cloud session dropped; redialling",
            "Cloud retry wanted=true",
            "Speech ready 640 ms after recording ended, chunks=3",
            "Dictation commit: 30 chars, gaps=0, last=true, inserted=true",
            "Pairing request ended after 8 ms: failed kind=invalid-pairing (cancelled)",
        )
        events.forEach { store.append(time, it) }
        assertEquals(events.map { "2026-01-01T00:15:00Z Munia 0.1.0 (1) $it" }, store.snapshot()?.readLines())
    }

    @Test fun sensitivePayloadsCannotReachSegmentsOrTheShareFile() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        val endpoint = "abcdef0123456789".repeat(4)
        val messages = listOf(
            "Dictation commit: my private transcript",
            "Hosted inference status=429 outcome=bearer-token-A9_k total_ms=47",
            "Hosted inference status=200 outcome=ok total_ms=47 private transcript",
            "Translate: a translated sentence",
            "Clipboard contents: private clipboard",
            "Account DeviceService/List: HTTP 401 Casey Example casey@example.test",
            "Account DeviceService/List: bearer-token-A9_k",
            "Koel Cloud API endpoint=DeviceService/$endpoint status=200 duration_ms=17",
            "Koel Cloud API endpoint=https://198.51.100.6/DeviceService/List status=200 duration_ms=17",
            "Koel Cloud API endpoint=DeviceService/List status=200 duration_ms=17 bearer-token-A9_k",
            "Koel Cloud API endpoint=DeviceService/List status=999 duration_ms=17",
            "Koel Cloud API hour_summary window_ms=3600000 total=1 counts=DeviceService/List:200=bearer-token-A9_k",
            "Koel Cloud API hour_summary window_ms=3600000 total=1 counts=DeviceService/List:200=1\nprivate transcript",
            "Koel Cloud API hour_summary window_ms=3600000 total=1 counts=AuthService/$endpoint:200=1",
            "Koel Cloud API hour_summary window_ms=3600000 total=1 counts=DeviceService/List:999=1",
            "Koel Cloud account transition=polling-resumed Casey Example",
            "Pairing approved: saved Mac $endpoint",
            "Pairing request start: host=abcdef01 at 198.51.100.6:443",
            "Cloud path changed from=relay to=[2001:db8::1] elapsed_ms=1",
            "Cloud session path=https://fixture.example.test elapsed_ms=2",
            "MuniaFloatingService interrupted\nprivate transcript",
            "Floating bubble delivery: copy casey@example.test",
            "Relay error: RelayException kind=bearer-token-A9_k",
        )
        messages.forEach { store.append(time, it) }
        val snapshot = checkNotNull(store.snapshot())
        assertEquals(messages.size, snapshot.readLines().size)
        assertTrue(snapshot.readLines().all { it.endsWith("Unrecognized event omitted") })
        val stored = folder.root.walk().filter { it.isFile }.joinToString { it.readText() }
        for (secret in listOf("private transcript", "translated sentence", "private clipboard", "Casey Example",
            "casey@example.test", "bearer-token-A9_k", "abcdef01", endpoint, "198.51.100.6",
            "2001:db8::1", "fixture.example.test")) {
            assertFalse(secret, stored.contains(secret))
        }
    }

    @Test fun onlyCompleteHourlySummariesUseTheLargerLineBudget() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        val pairs = (listOf("AuthService/GetSession:0=1") +
            (100..599).map { "DeviceService/List:$it=1" }).joinToString(",")
        val large = "Koel Cloud API hour_summary window_ms=3600000 total=501 counts=$pairs"
        val oversized = "Koel Cloud API hour_summary window_ms=3600000 total=1002 counts=$pairs,$pairs"
        assertTrue(large.length in 513..(16 * 1024))
        assertTrue(oversized.length > 16 * 1024)
        store.append(time, large)
        store.append(time, "$large,unknown:200=1")
        store.append(time, oversized)
        store.append(time, "Koel Cloud API endpoint=DeviceService/List status=200 duration_ms=" + "1".repeat(513))

        val lines = checkNotNull(store.snapshot()).readLines()
        assertEquals(4, lines.size)
        assertEquals("2026-01-01T00:15:00Z Munia 0.1.0 (1) $large", lines.first())
        assertTrue(lines.drop(1).all { it.endsWith("Unrecognized event omitted") })
    }

    @Test fun aNewExportDoesNotReuseThePreviousSharePath() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        store.append(time, "MuniaFloatingService interrupted")
        val first = checkNotNull(store.snapshot())
        store.append(time, "Munia activity IME visibility changed shown=true")
        val second = checkNotNull(store.snapshot())
        assertNotEquals(first, second)
        assertFalse(first.exists())
        assertTrue(second.readText().contains("Munia activity IME visibility"))
    }

    @Test fun startupPrunesIndividualEntriesInsideTheCutoffHour() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        store.append(time, "MuniaFloatingService interrupted")
        time += 20 * MINUTE
        store.append(time, "Munia activity IME visibility changed shown=true")
        val segment = folder.root.listFiles().orEmpty().single()
        assertEquals(2, segment.readLines().size)

        time += DAY - 10 * MINUTE
        DiagnosticsStore(folder.root, "0.1.0 (1)", { time }).pruneExpired()
        assertTrue(segment.readLines().single().endsWith("Munia activity IME visibility changed shown=true"))
    }

    @Test fun aWriteRemovesAnExpiredEntryAndTheSnapshotThatContainsIt() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time })
        store.append(time, "MuniaFloatingService interrupted")
        time += DAY - MINUTE
        val export = checkNotNull(store.snapshot())
        assertTrue(export.setLastModified(time))
        time += 2 * MINUTE
        store.append(time, "Munia activity IME visibility changed shown=true")
        assertFalse(export.exists())
        val files = folder.root.walk().filter { it.isFile }.toList()
        assertEquals(1, files.size)
        assertTrue(files.single().readLines().single().endsWith("Munia activity IME visibility changed shown=true"))
    }

    @Test fun startupAndContinuedWritesKeepAllFilesWithinTheBudget() {
        val limit = 440L
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time }, logLimit = limit, segmentLimit = 130)
        repeat(30) { store.append(time, "MuniaFloatingService interrupted") }
        val first = checkNotNull(store.snapshot())
        val interruptedShare = java.io.File(folder.root, "snapshot.tmp").apply { writeBytes(ByteArray(440)) }
        val hour = time / (60 * MINUTE)
        java.io.File(folder.root, "$hour-999.log").writeText(first.readText().repeat(5))
        val restarted = DiagnosticsStore(folder.root, "0.1.0 (1)", { time }, logLimit = limit, segmentLimit = 130)
        restarted.pruneExpired()
        assertFalse(interruptedShare.exists())
        assertTrue(folder.root.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } <= limit)
        repeat(30) {
            restarted.append(time, "Munia activity IME visibility changed shown=true")
            assertTrue(folder.root.walk().filter { it.isFile }.sumOf { it.length() } <= 3 * limit)
        }
        val second = checkNotNull(restarted.snapshot())
        assertFalse(first.exists())
        assertTrue(second.readLines().all { it.endsWith("Munia activity IME visibility changed shown=true") })
    }

    @Test fun rotatesByAgeAndSizeAndClearsTheShareFile() {
        val store = DiagnosticsStore(folder.root, "0.1.0 (1)", { time }, logLimit = 440, segmentLimit = 130)
        store.append(time, "MuniaFloatingService interrupted")
        time += 24 * 3_600_000L + 1
        store.append(time, "Munia activity IME visibility changed shown=true")
        assertEquals(1, store.snapshot()?.readLines()?.size)
        repeat(30) { store.append(time, "Bubble input session started restarting=false active=true") }
        val export = checkNotNull(store.snapshot())
        assertTrue(export.length() in 1..440)
        assertTrue(folder.root.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() } <= 440)
        assertFalse(export.readText().contains("window hidden"))
        store.clear()
        assertFalse(export.exists())
        assertNull(store.snapshot())
    }

    private companion object {
        const val MINUTE = 60_000L
        const val DAY = 24 * 60 * MINUTE
    }
}
