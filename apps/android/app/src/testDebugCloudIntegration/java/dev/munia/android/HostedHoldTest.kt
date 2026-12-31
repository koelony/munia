package dev.munia.android

import android.view.View
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.SurroundingText
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Plan `hold-to-talk`: whole holds on Koelony Cloud, from the finger to the text field, against a fake service. */
@Config(sdk = [35], shadows = [FakeAccount::class, FakeStorage::class, FakeAccessibility::class, FakeBubbleConnection::class])
class HostedHoldTest : HoldFixture() {
    private val cloud = FakeCloud()

    override fun chooseHost() {
        FakeAccount.origin = cloud.origin
        AccountService(context).apply {
            beginSignOut() // Forget what an earlier test learnt about its service.
            prefs.edit().putString("token", "sample").putString("session-origin", BuildConfig.KOEL_API_URL).apply()
            selectHostedHost("sample")
        }
    }

    @After fun stopService() = cloud.close()

    @Test fun textAppearsWhileHoldingOverOneConnection() {
        openChat()
        press()
        speakUntilText()
        microphone.continueFor(2_500)
        waitUntil("more text") { field.text.contains("word3") }
        assertEquals("polish waits for the release", 0, cloud.polishes.get())
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(1, cloud.sockets.get())
        assertEquals("the audio went once", 0, cloud.recordings.size)
        assertEquals(1, cloud.polishes.get())
        assertEquals("polish is free with the receipt of the live text", "18:${FakeCloud.RECEIPT}", cloud.receipt)
    }

    /**
     * The first phrase of a hold, until its live text is [there]. A pause settles nothing before that, and this
     * microphone is faster than real time: the whole pause could be over before the connection is ready.
     */
    private fun sayPhrase(seconds: Int = 4, there: () -> Boolean = { field.text.contains("word1", ignoreCase = true) }) {
        microphone.speak(seconds)
        waitUntil("the phrase") { microphone.finished && there() }
    }

    /** Says a phrase and stops for longer than a sentence needs. Returns the text that settled. */
    private fun sayAndPause(silentMs: Int = 60_000, first: Boolean = true): String {
        if (first) sayPhrase() else {
            microphone.speakAgain(4_000)
            waitUntil("the phrase") { microphone.finished }
        }
        // Only a final ends with a full stop. The next pause settles nothing until this one is in the field.
        val settled = field.text.count { it == '.' }
        microphone.fallSilentFor(silentMs)
        waitUntil("the settled text") { microphone.finished && field.text.endsWith(".") && field.text.count { it == '.' } > settled }
        return field.text
    }

    @Test fun aPauseSettlesTheTextAndTheRestStaysLive() {
        openChat()
        press()
        val settled = sayAndPause(1_000)
        assertTrue("trailing silence isn't sent, but ${cloud.openMs} ms", cloud.openMs <= 300)
        val card = label("quickLabel")
        waitUntil("nothing on the card can still change") { card.text.isEmpty() }
        assertEquals("the card keeps its size", View.INVISIBLE, card.visibility)
        microphone.speakAgain(3_000)
        waitUntil("new live text") {
            assertTrue("${field.text} changed $settled", field.text.startsWith(settled))
            field.text.contains("Word1 word2")
        }
        waitUntil("the open words on the card") { "Word1 word2" in card.text && settled !in card.text }
        assertEquals("their line stays out of the field", 0, field.styles)
        assertEquals(1, cloud.finals.get())
        assertEquals("polish waits for the release", 0, cloud.polishes.get())
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals("the audio went once", 0, cloud.recordings.size)
        assertEquals("one receipt for each part", 2, cloud.receipt.orEmpty().split(",").size)
        assertEquals(1, cloud.polishes.get())
    }

    @Test fun slowDraftsDontEndASentenceAtAShortPause() {
        cloud.tookMs = 900
        openChat()
        press()
        microphone.speak(9)
        waitUntil("the slow drafts") { microphone.finished && field.text.contains("word8") }
        microphone.fallSilentFor(700)
        waitUntil("the short pause") { microphone.finished }
        microphone.speakAgain(2_000)
        waitUntil("the end of the speech") { microphone.finished }
        repeat(60) { settle() }
        assertEquals("the sentence goes on: ${field.text}", 0, cloud.finals.get())
        // The pause ended at 9.7 seconds, and the last draft came after 10.
        waitUntil("the rest of the sentence") { field.text.contains("word10") }
        microphone.fallSilentFor(3_000)
        waitUntil("the end of the sentence") { cloud.finals.get() == 1 }
        release()
        waitUntil("the text") { idle && field.text == "Polished words." }
    }

    @Test fun movingAwayRemovesSettledAndLiveText() {
        field.start("Mine")
        openChat()
        press()
        val settled = sayAndPause()
        microphone.speakAgain(2_000)
        waitUntil("new live text") { field.text.length > settled.length }
        move(-90f, -120f)
        waitUntil("the text to go") { field.text == "Mine" }
        release(-90f, -120f)
        repeat(100) { settle() }
        assertEquals("Mine", field.text)
        assertEquals(0, cloud.polishes.get() + cloud.recordings.size)
    }

    @Test fun aReleaseDuringTheSilenceSendsNothingMore() {
        openChat()
        press()
        sayAndPause()
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(1, cloud.finals.get())
        assertEquals(0, cloud.recordings.size)
    }

    @Test fun manyPausesKeepEveryReceipt() {
        openChat()
        press()
        repeat(25) { sayAndPause(2_200, first = it == 0) }
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(25, cloud.receipt.orEmpty().split(",").size)
        assertEquals(0, cloud.recordings.size)
    }

    @Test fun whenPolishFailsTheTextKeepsThePunctuationOfThePauses() {
        cloud.stop = ""
        cloud.polished = false
        openChat()
        press()
        sayPhrase()
        microphone.fallSilentFor(2_200)
        waitUntil("the settled text") { cloud.finals.get() == 1 && microphone.finished }
        microphone.speakAgain(3_000)
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the end of the hold") { !busy }
        assertTrue(field.text, Regex("word1( word\\d)+, word1( word\\d)+\\.").matches(field.text))
    }

    @Test fun withoutPolishTheTranscriptIsTheEnd() {
        VoicePreferences(context).polishHold = false
        cloud.stop = ""
        openChat()
        press()
        sayPhrase()
        microphone.fallSilentFor(2_200)
        waitUntil("the settled text") { cloud.finals.get() == 1 && microphone.finished }
        repeat(20) { settle() }
        val settled = field.text
        microphone.speakAgain(3_000)
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the end of the hold") {
            assertTrue("no word about polish", label("statusLabel").text.toString() != context.getString(R.string.relay_polishing))
            assertTrue("${field.text} changed $settled", field.text.startsWith(settled))
            !busy
        }
        assertTrue("nothing went wrong, so nothing is said", idle)
        assertTrue(field.text, Regex("word1( word\\d)+, word1( word\\d)+\\.").matches(field.text))
        assertEquals("nothing more is asked of the service", 0, cloud.polishes.get() + cloud.recordings.size)
        assertEquals(2, cloud.finals.get())
        assertTrue("the words count as dictated", totals.words > 0)
    }

    @Test fun missingReadbackAfterAHostedHoldNeverDuplicatesInsertedText() = unverifiedWrite(keepsText = true)

    @Test fun anEditorThatDropsTheWriteOffersTheSameCopyFallback() = unverifiedWrite(keepsText = false)

    private fun unverifiedWrite(keepsText: Boolean) {
        VoicePreferences(context).polishHold = false
        field.answers = false
        val writes = AtomicInteger()
        val readsAfterWrite = AtomicInteger()
        FakeBubbleConnection.field = object : InputConnectionWrapper(field, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                writes.incrementAndGet()
                return !keepsText || super.commitText(text, newCursorPosition)
            }

            override fun getSurroundingText(before: Int, after: Int, flags: Int): SurroundingText? {
                if (writes.get() > 0) readsAfterWrite.incrementAndGet()
                return null
            }
        }
        openChat()
        press()
        sayPhrase(2) { label("quickLabel").text.contains("word1", ignoreCase = true) }
        microphone.fallSilentFor(2_500)
        waitUntil("the phrase beside the bubble") { cloud.finals.get() == 1 && label("quickLabel").text.isNotEmpty() }
        assertEquals("", field.text)
        release()
        waitUntil("the unconfirmed text offered for copying") { result.pending && !busy }
        assertTrue(result.text.isNotBlank())
        assertEquals(if (keepsText) result.text else "", field.text)
        assertEquals(1, writes.get())
        assertEquals(2, readsAfterWrite.get())
        assertEquals(0L, totals.words)
        assertEquals(0, cloud.polishes.get() + cloud.recordings.size)
    }

    @Test fun aRefusedConnectionIsSilentAndTheHoldGoesOn() {
        cloud.refusal = "live_text_paused"
        openChat()
        press()
        microphone.speak(2)
        waitUntil("the end of the speech") { microphone.finished }
        repeat(60) { settle() }
        assertEquals("nothing is said about it", context.getString(R.string.hold_to_talk_hint), label("detailLabel").text.toString())
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(1, cloud.recordings.size)
    }

    @Test fun aLostConnectionFinishesTheHoldWithOneRequest() {
        openChat()
        press()
        speakUntilText()
        cloud.drop()
        repeat(60) { settle() }
        assertEquals("nothing is said about it", context.getString(R.string.hold_to_talk_hint), label("detailLabel").text.toString())
        microphone.continueFor(2_000)
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        val (name) = cloud.recordings.single()
        assertTrue("$name names the same hold", name == "${cloud.hold}.0.last")
    }

    @Test fun aSilentHoldThatLostItsConnectionNeverSaysThatNothingWasSent() {
        cloud.greets = false
        silentHold { cloud.drop() }
        assertEquals(context.getString(R.string.hold_to_talk_unclear), label("feedbackTitle").text.toString())
        assertEquals(1, cloud.sockets.get())
    }

    @Test fun aSilentHoldWithoutLiveTextSaysThatNothingWasSent() {
        cloud.live = false
        silentHold()
        assertEquals(context.getString(R.string.floating_bubble_not_heard), label("feedbackTitle").text.toString())
        assertEquals(0, cloud.sockets.get())
    }

    private fun silentHold(meanwhile: () -> Unit = {}) {
        openChat()
        press()
        microphone.fallSilentFor(3_000)
        waitUntil("the end of the silence") { microphone.finished }
        meanwhile()
        repeat(60) { settle() }
        release()
        waitUntil("the message") { state == FloatingBubbleState.ERROR }
        assertEquals("", field.text)
        assertEquals("silence is no request", 0, cloud.recordings.size)
    }

    @Test fun aServiceWithoutLiveTextGetsTheRecordingOnceOnRelease() {
        cloud.live = false
        openChat()
        press()
        // Long enough for a pause to end a chunk, if anybody could show its text.
        microphone.speak(10)
        waitUntil("the end of the speech") { microphone.finished }
        microphone.fallSilentFor(3_000)
        waitUntil("the end of the silence") { microphone.finished }
        repeat(100) { settle() }
        assertEquals("text comes on release", "", field.text)
        assertEquals("nothing is missing", context.getString(R.string.hold_to_talk_hint), label("detailLabel").text.toString())
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(0, cloud.sockets.get())
        assertEquals(1, cloud.recordings.size)
    }

    @Test fun movingAwayEndsTheConnectionAndSendsNothingElse() = cancelled(heldMs = 1_500)

    @Test fun movingAwayLateEndsTheConnectionToo() = cancelled(heldMs = 9_000)

    private fun cancelled(heldMs: Long) {
        openChat()
        press()
        speakUntilText()
        move(-90f, -120f, heldMs)
        waitUntil("the cancel") { cloud.said.contains("cancel") }
        release(-90f, -120f)
        repeat(100) { settle() }
        assertEquals("", field.text)
        assertEquals(0, cloud.recordings.size)
        assertEquals(0, cloud.polishes.get())
    }

    @Test fun aTapOnTheBubbleOpensNoHoldAndIsPolishedAsAlways() {
        VoicePreferences(context).polishHold = false
        openChat()
        touch(android.view.MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        startForeground()
        waitUntil("the recording") { state == FloatingBubbleState.RECORDING }
        microphone.speak(1)
        waitUntil("the end of the speech") { microphone.finished }
        touch(android.view.MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertEquals(0, cloud.sockets.get())
        assertNull("an ordinary recording belongs to no hold", cloud.recordings.single().first)
    }
}

/** Signed in, against the service at [origin]. */
@Implements(AccountService::class)
internal class FakeAccount {
    companion object {
        lateinit var origin: String
    }

    @Implementation fun getApi(): String = origin
    @Implementation @Suppress("UNUSED_PARAMETER") fun hostedAuthorization(expectedToken: String): String = "Bearer sample"
}

/** Koelony Cloud, as far as a hold can see it. It hears one more word for each second of audio. */
internal class FakeCloud {
    private val server = MockWebServer()
    val origin: String
    @Volatile var live = true
    /** Refuses live text with this code. */
    @Volatile var refusal: String? = null
    @Volatile var polished = true
    /** Says that it is ready for the hold. */
    @Volatile var greets = true
    /** How long the model needed for each draft. */
    @Volatile var tookMs = 5
    /** How recognition ends a finished chunk. */
    @Volatile var stop = "."
    @Volatile var hold: String? = null
    @Volatile var receipt: String? = null
    @Volatile private var socket: WebSocket? = null
    /** Audio of the open chunk so far. */
    @Volatile var openMs = 0L
    val finals = AtomicInteger()
    val sockets = AtomicInteger()
    val polishes = AtomicInteger()
    /** The hold's chunk by name, and the audio in milliseconds. */
    val recordings = CopyOnWriteArrayList<Pair<String?, Long>>()
    /** The kinds of messages from the client. */
    val said = CopyOnWriteArrayList<String>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when {
                request.path == "/cdn-cgi/trace" -> MockResponse()
                refusal != null && request.getHeader("Upgrade") != null ->
                    MockResponse().setResponseCode(403).setHeader("retry-after", 1200).setBody("""{"error":"$refusal"}""")
                request.getHeader("Upgrade") != null -> {
                    sockets.incrementAndGet()
                    hold = request.getHeader("x-koel-hold")
                    MockResponse().withWebSocketUpgrade(Session())
                }
                request.getHeader("Content-Type") == "audio/wav" -> {
                    val milliseconds = (request.bodySize - WAVE_HEADER_BYTES) / 32
                    recordings += request.getHeader("x-koel-hold") to milliseconds
                    MockResponse().setBody(words(milliseconds)).setHeader("x-koel-dictation", RECEIPT)
                }
                else -> json(JSONObject(request.body.readUtf8()), request)
            }
        }
        server.start(InetAddress.getLoopbackAddress(), 0)
        origin = server.url("/").toString().trimEnd('/')
    }

    private fun json(body: JSONObject, request: RecordedRequest) = when (body.getString("kind")) {
        "capabilities" -> MockResponse().setBody("""{"v":1${if (live) ""","live":["requests","socket"]""" else ""}}""")
        "polish" -> {
            polishes.incrementAndGet()
            receipt = request.getHeader("x-koel-dictation")
            if (polished) MockResponse().setBody("""{"text":"Polished words."}""") else MockResponse().setResponseCode(502)
        }
        else -> MockResponse().setResponseCode(400)
    }

    private fun words(milliseconds: Long) = (1..maxOf(1, (milliseconds / 1000).toInt())).joinToString(" ") { "word$it" }

    fun drop() { checkNotNull(socket).close(1011, "node_lost") }

    fun close() {
        socket?.close(1001, null)
        server.shutdown()
    }

    private inner class Session : WebSocketListener() {
        private var heard = 0L
        private var drafted = 0L
        private var chunk = 0

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            if (greets) webSocket.send("""{"t":"ready"}""")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            heard += bytes.size / 32
            openMs = heard
            if (heard - drafted < 1000) return
            drafted = heard
            webSocket.send("""{"t":"draft","chunk":$chunk,"ms":$heard,"model_ms":$tookMs,"text":"${words(heard)}"}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val kind = JSONObject(text).getString("t")
            said += kind
            when (kind) {
                "ping" -> webSocket.send("""{"t":"pong"}""")
                "cut" -> {
                    webSocket.send("""{"t":"final","chunk":$chunk,"text":"${words(heard)}$stop","receipt":"$RECEIPT"}""")
                    finals.incrementAndGet()
                    chunk++
                    heard = 0
                    openMs = 0
                    drafted = 0
                }
                "end" -> webSocket.send("""{"t":"done","drafts":1,"model_ms":5}""")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    companion object {
        val RECEIPT = "9000000000.${"a".repeat(64)}"
    }
}
