package dev.munia.android

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HostedInferenceTest {
    private data class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap())
    private data class Sent(val method: String, val path: String, val auth: String?, val type: String?, val body: ByteArray, val receipt: String?)
    private val replies = LinkedBlockingQueue<Reply>()
    private val requests = LinkedBlockingQueue<Sent>()
    private val records = mutableListOf<Triple<Int, String, Long>>()
    private val rejections = mutableListOf<HostedError>()
    private val epoch = Instant.parse("2026-12-12T00:00:00Z").toEpochMilli()
    private var elapsed = 100L
    private lateinit var server: MockWebServer
    private lateinit var transport: HostTransport
    private val origin get() = server.url("/").toString().trimEnd('/')

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(Sent(checkNotNull(request.method), checkNotNull(request.path),
                    request.getHeader("Authorization"), request.getHeader("Content-Type"), request.body.readByteArray(), request.getHeader("x-koel-dictation")))
                val reply = replies.poll() ?: Reply(500, "")
                if (reply.status == 0) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                return MockResponse().setResponseCode(reply.status).setBody(reply.body).apply {
                    reply.headers.forEach { (key, value) -> setHeader(key, value) }
                }
            }
        }
        server.start(InetAddress.getLoopbackAddress(), 0)
        transport = HostedHostTransport(origin,
            { "Bearer test-session" }, HostedSession { elapsed }, rejections::add,
            now = { elapsed }, wallTime = { epoch },
            record = { status, code, duration -> records.add(Triple(status, code, duration)) })
    }

    @After fun stop() { server.close() }

    private fun send(bytes: ByteArray = """{"v":1,"kind":"capabilities"}""".toByteArray(),
        contentType: String = "application/json"): String = transport.request(bytes, contentType, 3000) {}

    private fun assertFailure(failure: RelayFailure) {
        val error = assertThrows(RelayException::class.java) { send() }
        assertEquals(failure, RelayFailure.of(error))
        assertTrue(failure.title(RuntimeEnvironment.getApplication()).isNotEmpty())
        assertTrue(failure.advice(RuntimeEnvironment.getApplication(), "hosted:").isNotEmpty())
    }

    @Test fun forwardsSpeechPolishTranslateAndCapabilitiesWithoutRewritingPayloads() {
        val spoken = byteArrayOf(82, 73, 70, 70, 0, -1)
        val polish = checkNotNull(polishPayload("你好")).payload
        val translate = translationPayload("Hello", TranslationLanguage.CANTONESE)
        val capabilities = """{"v":1,"kind":"capabilities"}""".toByteArray()
        for ((payload, type) in listOf(spoken to "audio/wav", polish to "application/json",
            translate to "application/json", capabilities to "application/json")) {
            replies.add(Reply(200, "你好"))
            assertEquals("你好", send(payload, type))
            val sent = requests.remove()
            assertEquals("POST", sent.method)
            assertEquals("/inference/v1/host", sent.path)
            assertEquals("Bearer test-session", sent.auth)
            assertEquals(type, sent.type)
            assertArrayEquals(payload, sent.body)
        }
    }

    @Test fun mapsEveryContractErrorWithoutReplayingThePost() {
        for (error in HostedError.entries) {
            replies.add(Reply(error.status, """{"error":"${error.code}","detail":"private body"}"""))
            assertFailure(error.failure)
            assertEquals(1, requests.size)
            requests.clear()
            assertEquals(error, rejections.last())
            assertEquals(Triple(error.status, error.code, 0L), records.last())
        }
    }

    @Test fun quotaRejectionIncludesTheHongKongResetDayAndDoesNotRetry() {
        replies.add(Reply(402, """{"error":"quota_exhausted","resets_at":"2026-12-20T16:00:00.000Z"}"""))
        val error = assertThrows(RelayException::class.java) { send() }
        assertEquals(RelayFailure.HOSTED_QUOTA, RelayFailure.of(error))
        assertEquals(Instant.parse("2026-12-20T16:00:00Z"), error.quotaResetAt)
        assertEquals(1, requests.size)
    }

    @Test fun rejectsOversizedJsonAndAudioBeforeSending() {
        for ((size, type) in listOf(397313 to "application/json", 960044 + 8201 to "audio/wav")) {
            val error = assertThrows(RelayException::class.java) { send(ByteArray(size), type) }
            assertEquals(RelayFailure.HOSTED_TOO_LARGE, RelayFailure.of(error))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun buildsAReceiptOnlyForTextCoveredByThisTake() {
        var time = 100L
        val receipts = HostedDictationReceipts { time }
        val first = "200." + "a".repeat(64)
        val second = "300." + "b".repeat(64)
        receipts.remember("𠺢語", first)
        receipts.remember("book a table", second)
        assertEquals("3:$first,12:$second", receipts.forText("𠺢語 book a table"))
        assertEquals("12:$second", receipts.forText("book a table"))
        assertNull(receipts.forText("𠺢語 book a chair"))
        assertNull(HostedDictationReceipts().forText("book a table"))
        receipts.remember("book a tabletop", first)
        assertEquals("15:$first", receipts.forText("book a tabletop"))
        time = 200
        assertNull(receipts.forText("𠺢語 book a table"))
        receipts.remember("unverified", "malformed")
        assertNull(receipts.forText("unverified"))
    }

    @Test fun remembersWhetherTheServiceTakesLiveText() {
        val session = HostedSession { elapsed }
        assertNull(session.liveSupport())
        session.rememberCapabilities("""{"v":1,"live":["requests","socket"]}""")
        assertEquals(true, session.liveSupport())
        elapsed += 5 * 60_000
        assertNull("asks again after five minutes", session.liveSupport())
        for (other in listOf("""{"v":1}""", """{"v":1,"live":["requests"]}""", """{"v":1,"live":true}""")) {
            session.rememberCapabilities(other)
            assertEquals(other, false, session.liveSupport())
        }
    }

    @Test fun namesTheChunkOfAHoldOnItsAudioOnly() {
        val transport = HostedHostTransport(origin, { "Bearer fixture" }, HostedSession { elapsed }, chunk = "hold.0.last")
        for ((type, name) in listOf("audio/wav" to "hold.0.last", "application/json" to null)) {
            replies.add(Reply(200, "ok"))
            transport.request("{}".toByteArray(), type, 3000) {}
            assertEquals(name, server.takeRequest().getHeader("x-koel-hold"))
        }
    }

    @Test fun echoesAReceiptForAnIdentifiedContinuationOnly() {
        val receipts = HostedDictationReceipts { 100L }
        val receipt = "200." + "f".repeat(64)
        val authorization = { "Bearer test-session" }
        val session = HostedSession { elapsed }
        val speech = HostedHostTransport(origin, authorization, session, receipts = receipts)
        replies.add(Reply(200, "𠺢語", mapOf("X-Koel-Dictation" to receipt)))
        speech.request(byteArrayOf(82, 73, 70, 70), "audio/wav", 3000) {}
        assertNull(requests.remove().receipt)
        val translation = translationPayload("𠺢語", TranslationLanguage.CANTONESE)
        replies.add(Reply(200, "Fixture translation"))
        val followup = HostedHostTransport(origin, authorization, session, continuation = receipts.forText("𠺢語"))
        followup.request(translation, "application/json", 3000) {}
        assertEquals("3:$receipt", requests.remove().receipt)
        // A missing or expired receipt must never turn the same take into a second counted request.
        val unsigned = HostedHostTransport(origin, authorization, session, receipts = receipts)
        assertThrows(RelayException::class.java) { unsigned.request(translation, "application/json", 3000) {} }
        assertTrue(requests.isEmpty())
        replies.add(Reply(200, "Fixture translation"))
        send(translation)
        assertNull(requests.remove().receipt)
    }

    @Test fun honorsRetryAfterForSubsequentRequestsAndDoesNotRetryBusyWithZeroDelay() {
        replies.add(Reply(429, """{"error":"rate_limited"}""", mapOf("Retry-After" to "5")))
        assertFailure(RelayFailure.HOSTED_LIMIT)
        elapsed += 4_999
        assertFailure(RelayFailure.HOSTED_LIMIT)
        assertEquals(1, requests.size)
        elapsed++
        replies.add(Reply(503, """{"error":"busy"}""", mapOf("Retry-After" to "0")))
        assertFailure(RelayFailure.HOSTED_BUSY)
        assertEquals(2, requests.size)
        replies.add(Reply(200, "{}"))
        assertEquals("{}", send())
        assertEquals(3, requests.size)
    }

    @Test fun parsesRetryAfterHttpDateAndRejectsMalformedValues() {
        assertEquals(7_000L, hostedRetryDelay("Sat, 12 Dec 2026 00:00:07 GMT", epoch))
        assertEquals(0L, hostedRetryDelay("Fri, 11 Dec 2026 23:59:59 GMT", epoch))
        assertNull(hostedRetryDelay("-10", epoch))
        assertNull(hostedRetryDelay("wrong", epoch))
    }

    @Test fun boundsPayloadAndDoesNotFollowRedirectsWithCredentials() {
        val error = assertThrows(RelayException::class.java) { send(ByteArray(RELAY_MAX_REQUEST_BYTES + 1)) }
        assertEquals(RelayFailure.HOSTED_TOO_LARGE, RelayFailure.of(error))
        assertTrue(requests.isEmpty())
        replies.add(Reply(307, "redirect", mapOf("Location" to "/elsewhere")))
        assertFailure(RelayFailure.HOSTED_UNAVAILABLE)
        assertEquals("/inference/v1/host", requests.single().path)
    }

    @Test fun sendsOnlyTheBoundedDictionaryAfterAnExplicitBooleanCapability() {
        val prompt = DictionaryBook((1..240).map {
            DictionaryEntry(EntryType.WORD, "$it" + "詞".repeat(8), if (it == 1) "chi" else "")
        } + DictionaryEntry(EntryType.CORRECTION, "a", "b")).prompt()!!
        val polish = polishPayload("sample")!!.payload
        val translate = translationPayload("sample", TranslationLanguage.CANTONESE)
        for (capabilities in listOf("{}", """{"dictionary":"true"}""", """{"dictionary":false}""", """{"dictionary":true}""",
            """{"dictionary":true,"pronunciations":true}""")) {
            val transport = HostedHostTransport(origin, { "Bearer fixture" }, HostedSession { elapsed },
                continuation = "6:part", dictionary = DictionaryPrompt(text = prompt))
            replies.add(Reply(200, capabilities))
            for (body in listOf(polish, translate)) {
                replies.add(Reply(200, "ok"))
                transport.request(body, "application/json", 3000) {}
                if (body === polish) {
                    val probe = requests.remove()
                    assertNull(probe.receipt)
                    assertEquals("""{"v":1,"kind":"capabilities"}""", String(probe.body))
                }
                val task = requests.remove()
                assertEquals("6:part", task.receipt)
                val json = JSONObject(String(task.body))
                if ("\"dictionary\":true" in capabilities) {
                    val sent = json.getJSONObject("dictionary")
                    assertEquals("pronunciations" in capabilities, sent.has("pronunciations"))
                    assertEquals(if ("pronunciations" in capabilities) prompt else withoutPronunciations(prompt), sent.toString())
                    assertTrue(sent.toString().toByteArray().size <= 8192)
                    assertTrue(sent.getJSONArray("words").length() <= 200)
                    assertTrue(sent.getJSONArray("corrections").length() <= 100)
                } else assertArrayEquals(body, task.body)
            }
            elapsed += 300_001
            replies.add(Reply(200, "{}"))
            replies.add(Reply(200, "ok"))
            transport.request(translate, "application/json", 3000) {}
            assertNull(requests.remove().receipt)
            assertArrayEquals(translate, requests.remove().body)
        }
    }

    @Test fun sendsWordsWithTheAudioOnlyAfterAnExplicitBooleanCapability() {
        val words = """{"words":[{"word":"Claude","pronunciation":"claw-ed"}]}"""
        val wave = ByteArray(48) { it.toByte() }
        for (capabilities in listOf("{}", """{"dictionary":true}""", """{"speech_dictionary":"true"}""",
            """{"speech_dictionary":true}""")) {
            val transport = HostedHostTransport(origin, { "Bearer fixture" }, HostedSession { elapsed },
                dictionary = DictionaryPrompt(speech = words))
            replies.add(Reply(200, capabilities))
            repeat(2) {
                replies.add(Reply(200, "ok"))
                transport.request(wave, "audio/wav", 3000) {}
            }
            assertEquals("""{"v":1,"kind":"capabilities"}""", String(requests.remove().body))
            repeat(2) {
                val sent = requests.remove()
                assertEquals("audio/wav", sent.type)
                if (capabilities == """{"speech_dictionary":true}""") {
                    val body = ByteBuffer.wrap(sent.body).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(0, sent.body.size % 2)
                    assertEquals(sent.body.size - 8, body.getInt(4))
                    assertArrayEquals(wave.copyOfRange(8, 48), sent.body.copyOfRange(8, 48))
                    assertEquals("kdic", String(sent.body, 48, 4))
                    assertEquals(words, String(sent.body, 56, body.getInt(52)))
                } else assertArrayEquals(wave, sent.body)
            }
            assertTrue(requests.isEmpty())
        }
        val transport = HostedHostTransport(origin, { "Bearer fixture" }, HostedSession { elapsed },
            dictionary = DictionaryPrompt(speech = words))
        replies.add(Reply(422, """{"error":"handler_failed"}"""))
        replies.add(Reply(200, "ok"))
        assertEquals("ok", transport.request(wave, "audio/wav", 3000) {})
        requests.remove()
        assertArrayEquals(wave, requests.remove().body)
    }

    @Test fun signOutDuringSpeechCancelsTheCallAndDoesNotActivateASavedPairing() {
        val context = RuntimeEnvironment.getApplication()
        val service = AccountService(context)
        val setup = SpeechSetup(context)
        val pairing = fixturePairing
        setup.relay = pairing
        service.prefs.edit().putString("token", "sample").putString("session-origin", BuildConfig.KOEL_API_URL).apply()
        assertEquals(pairing, setup.relay)
        service.selectHostedHost("sample")
        assertEquals(hostedHost, setup.relay)
        assertNull(selectedAccountRelay(context))
        val session = service.hostedState("sample")
        val result = inFlightSpeech(session) {}
        service.beginSignOut()
        assertNull(setup.relay)
        assertEquals(RelayFailure.HOSTED_SIGN_IN, result.get(3, TimeUnit.SECONDS))
        assertFalse(service.prefs.contains("token"))
        assertEquals(pairing, setup.localRelay)
        assertThrows(RelayException::class.java) { service.hostedState("sample") }
        setup.relay = pairing
        assertEquals(pairing, setup.relay)
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellingAnUploadDoesNotRetryOrEndTheSession() {
        val cancel = AtomicReference<() -> Unit>()
        val session = HostedSession { elapsed }
        val result = inFlightSpeech(session, cancel::set)
        cancel.get().invoke()
        assertEquals(RelayFailure.HOSTED_NETWORK, result.get(3, TimeUnit.SECONDS))
        session.checkActive()
        assertEquals(1, server.requestCount)
    }

    private fun inFlightSpeech(session: HostedSession, register: (() -> Unit) -> Unit): CompletableFuture<RelayFailure> {
        val client = HostedHostTransport(origin, { "Bearer fixture" }, session)
        replies.add(Reply(0, ""))
        val result = CompletableFuture.supplyAsync {
            val failure = assertThrows(RelayException::class.java) {
                client.request(byteArrayOf(82, 73, 70, 70), "audio/wav", 30_000L, register)
            }
            RelayFailure.of(failure)
        }
        assertEquals("audio/wav", requests.poll(3, TimeUnit.SECONDS)?.type)
        return result
    }

    @Test fun unauthorizedResponseExpiresOnlyTheSessionThatSentIt() {
        val app = RuntimeEnvironment.getApplication()
        val service = AccountService(app)
        service.prefs.edit().putString("token", "current").putString("session-origin", BuildConfig.KOEL_API_URL).apply()
        service.selectHostedHost("current")
        service.hostedRejected("previous", HostedError.UNAUTHENTICATED)
        assertEquals(hostedHost, selectedAccountHost(app))
        transport = HostedHostTransport(origin, { "Bearer fixture" }, service.hostedState("current"),
            { service.hostedRejected("current", it) })
        replies.add(Reply(401, """{"error":"unauthenticated"}"""))
        assertFailure(RelayFailure.HOSTED_SIGN_IN)
        assertNull(selectedAccountHost(app))
        assertTrue(service.prefs.getBoolean("expired", false))
        assertFalse(service.prefs.contains("token"))
    }
}
