package dev.munia.android

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run against a signed-in, selected host on the disposable emulator Worker. */
class LocalAccountRelayE2eTest {
    @Test fun selectedHostEnforcesAccountAccess() {
        assumeTrue(BuildConfig.AGENT_TEST_LOGIN && java.net.URI(BuildConfig.KOEL_API_URL).let { it.scheme == "http" && it.host == "10.0.2.2" })
        val arguments = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = checkNotNull(selectedAccountRelay(context)) { "Select a local account host first" }
        assertTrue(device.locator.startsWith("https://"))
        arguments.getString("expectedHost")?.let { assertEquals(it, device.hostName) }

        val startCheck = SystemClock.elapsedRealtime()
        val check = awaitResult { RelayClient.check(context, device, retry = false, onEvent = it) }
        val connectMs = SystemClock.elapsedRealtime() - startCheck
        if (arguments.getString("expectOffline") == "true") {
            assertEquals(RelayEvent.Failed(RelayFailure.HOST_OFFLINE), check)
            android.util.Log.i("MuniaCloudMatrix", "host offline in ${connectMs}ms")
            return
        }
        if (arguments.getString("expectDenied") == "true") {
            assertEquals(RelayEvent.Failed(RelayFailure.ACCOUNT_SESSION), check)
            android.util.Log.i("MuniaCloudMatrix", "denied=${connectMs}ms")
            return
        }
        assertTrue("Connection reply: $check", check is RelayEvent.Connected)

        val wave = File(context.cacheDir, "cloud-matrix.wav")
        assertTrue("Place a canonical speech WAV in the app cache as cloud-matrix.wav", wave.isFile)
        val forceRelay = arguments.getString("relayOnly") == "true"
        if (forceRelay) accountPreferences(context).edit().remove("account-direct-locators").commit()
        val startDictation = SystemClock.elapsedRealtime()
        var sendingMs = -1L
        val reply = awaitResult { finish ->
            RelayClient.transcribe(context, device, wave, keepFile = true) { event ->
                if (event == RelayEvent.Sending) sendingMs = SystemClock.elapsedRealtime() - startDictation
                finish(event)
            }
        }
        val dictateMs = SystemClock.elapsedRealtime() - startDictation
        val transcript = reply as? RelayEvent.Transcript ?: error("Dictation reply: $reply")
        if (forceRelay) assertEquals("relay", transcript.path)
        val expected = arguments.getString("expectedTranscript")
        val fragment = arguments.getString("expectedFragment")
        if (fragment == null) assertEquals(expected ?: "Preview transcript", transcript.text.trim())
        else assertTrue("Expected synthetic phrase in transcript: ${transcript.text}", transcript.text.contains(fragment))
        if (arguments.getString("translate") == "true") {
            val startTranslate = SystemClock.elapsedRealtime()
            var translateSendingMs = -1L
            val reply = awaitResult { finish ->
                RelayClient.translate(context, device, transcript.text, TranslationLanguage.ENGLISH) { event ->
                    if (event == RelayEvent.Sending) translateSendingMs = SystemClock.elapsedRealtime() - startTranslate
                    finish(event)
                }
            }
            android.util.Log.i("MuniaCloudMatrix", "translateSendMs=$translateSendingMs translateMs=${SystemClock.elapsedRealtime() - startTranslate} " +
                "path=${(reply as? RelayEvent.Transcript)?.path} error=${(reply as? RelayEvent.Failed)?.failure}")
            if (arguments.getString("expectAiDown") == "true") {
                assertEquals(RelayEvent.Failed(RelayFailure.TRANSLATION_FAILED), reply)
                assertEquals("Translation unavailable", RelayFailure.TRANSLATION_FAILED.title())
                return
            }
            val translated = reply as? RelayEvent.Transcript ?: error("Translation reply: $reply")
            assertTrue("Expected English translation: ${translated.text}", translated.text.contains("weather", ignoreCase = true))
        }
        android.util.Log.i("MuniaCloudMatrix", "connect=${connectMs}ms audioSendMs=$sendingMs dictate=${dictateMs}ms path=${transcript.path}")
    }

    /** Try the first real audio request immediately after selection, without a warm-up probe. */
    @Test fun dictateImmediatelyAfterSelectingHost() {
        assumeTrue(BuildConfig.AGENT_TEST_LOGIN && URI(BuildConfig.KOEL_API_URL).host == "10.0.2.2")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val hostName = args.getString("expectedHost")
        assumeTrue(hostName != null)
        val context = instrumentation.targetContext
        val service = AccountService(context)
        val rows = service.rpc("DeviceService/List").getJSONArray("devices")
        val host = (0 until rows.length()).map(rows::getJSONObject).single {
            it.optString("name") == hostName && it.optString("role") == "host" && it.optBoolean("speechReady")
        }.getString("endpoint")
        val wave = File(context.cacheDir, "cloud-matrix.wav")
        assertTrue(wave.isFile)
        val start = SystemClock.elapsedRealtime()
        service.rpc("PairingService/SelectHost", org.json.JSONObject().put("host", host))
        service.prefs.edit().putString("selected-host", host).putString("selected-host-name", hostName)
            .remove("account-direct-locators").remove("admitted-host").putBoolean("use-account-host", true).commit()
        val device = checkNotNull(selectedAccountRelay(context))
        val reply = awaitResult { RelayClient.transcribe(context, device, wave, keepFile = true, onEvent = it) }
        android.util.Log.i("MuniaCloudMatrix", "first audio after selection: ${SystemClock.elapsedRealtime() - start}ms " +
            when (reply) {
                is RelayEvent.Transcript -> reply.path
                is RelayEvent.Failed -> reply.failure.kind
                else -> "unexpected event"
            })
        val text = reply as? RelayEvent.Transcript ?: error("First dictation failed: $reply")
        assertEquals(args.getString("expectedTranscript"), text.text.trim())
    }

    @Test fun accountAvailabilityUsesOneRoundTripAndFailsClosedDuringAnOutage() {
        assumeTrue(BuildConfig.AGENT_TEST_LOGIN && URI(BuildConfig.KOEL_API_URL).host == "10.0.2.2")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val delayedPort = args.getString("delayedProxyPort")?.toInt()
        val outagePort = args.getString("outageProxyPort")?.toInt()
        assumeTrue(delayedPort != null && outagePort != null)
        val context = instrumentation.targetContext
        val device = checkNotNull(selectedAccountRelay(context))
        val service = AccountService(context)
        val previous = ProxySelector.getDefault()
        fun milliseconds(action: () -> Unit): Long {
            val start = SystemClock.elapsedRealtime()
            action()
            return SystemClock.elapsedRealtime() - start
        }
        try {
            for (delayed in listOf(false, true)) {
                if (delayed) installAccountProxy(previous, requireNotNull(delayedPort))
                val old = mutableListOf<Long>()
                val current = mutableListOf<Long>()
                val dictation = mutableListOf<Long>()
                val samples = (args.getString("samples")?.toInt() ?: 7).coerceIn(1, 100)
                repeat(samples) { iteration ->
                    old += milliseconds { service.rpc("AuthService/GetSession") }
                    current += milliseconds { requireAvailableAccountHost(context, device.hostEndpointId) }
                    val wave = File(context.cacheDir, "cloud-matrix.wav")
                    dictation += milliseconds {
                        val reply = awaitResult { RelayClient.transcribe(context, device, wave, keepFile = true, onEvent = it) }
                        assertTrue("Dictation reply: $reply", reply is RelayEvent.Transcript)
                    }
                    android.util.Log.i(
                        "MuniaCloudMatrix",
                        "delayed=$delayed iteration=${iteration + 1} order=old,current,dictation " +
                            "oldGateMs=${old.last()} currentGateMs=${current.last()} dictateMs=${dictation.last()}",
                    )
                }
                android.util.Log.i("MuniaCloudMatrix", "delayed=$delayed oldGateMs=${old.sorted()[samples / 2]} currentGateMs=${current.sorted()[samples / 2]} dictateMs=${dictation.sorted()[samples / 2]}")
            }
            installAccountProxy(previous, requireNotNull(outagePort))
            val elapsed = milliseconds {
                val reply = awaitResult { RelayClient.check(context, device, retry = false, onEvent = it) }
                assertEquals(RelayEvent.Failed(RelayFailure.ACCOUNT_OFFLINE), reply)
                assertEquals("Koel Cloud is offline", RelayFailure.ACCOUNT_OFFLINE.title())
            }
            assertTrue("Account outage took ${elapsed}ms", elapsed < 5600)
            android.util.Log.i("MuniaCloudMatrix", "account outage in ${elapsed}ms")
        } finally {
            ProxySelector.setDefault(previous)
        }
        val recovered = awaitResult { RelayClient.check(context, device, retry = false, onEvent = it) }
        assertTrue("Recovered connection: $recovered", recovered is RelayEvent.Connected)
    }

    @Test fun localPairingWorksWhileAccountApiIsUnreachable() {
        assumeTrue(BuildConfig.AGENT_TEST_LOGIN && URI(BuildConfig.KOEL_API_URL).host == "10.0.2.2")
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("outageProxyPort")?.toInt()
        assumeTrue(port != null && args.getString("manualMarker") != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = checkNotNull(SpeechSetup(context).localRelay) { "Pair locally in the app first" }
        val previous = ProxySelector.getDefault()
        try {
            installAccountProxy(previous, requireNotNull(port))
            val service = AccountService(context)
            val failed = runCatching {
                service.rpc("AuthService/GetSession", auth = false, timeoutMs = 1000)
            }.exceptionOrNull()
            assertTrue("Expected an unreachable account API", failed is IOException)
            val wave = File(context.cacheDir, "cloud-matrix.wav")
            val reply = awaitResult { RelayClient.transcribe(context, device, wave, keepFile = true, onEvent = it) }
            assertEquals(args.getString("manualMarker"), (reply as? RelayEvent.Transcript)?.text?.trim())
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    private fun installAccountProxy(previous: ProxySelector?, port: Int) {
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                if (uri.host == "10.0.2.2" && uri.port == URI(BuildConfig.KOEL_API_URL).port)
                    listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("10.0.2.2", port)))
                else previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
        })
    }

    private fun awaitResult(begin: ((RelayEvent) -> Unit) -> Unit): RelayEvent {
        val finished = CountDownLatch(1)
        var reply: RelayEvent? = null
        begin { event ->
            if (event is RelayEvent.Connected || event is RelayEvent.Transcript || event is RelayEvent.Failed ||
                event == RelayEvent.NoSpeech) {
                reply = event
                finished.countDown()
            }
        }
        assertTrue("Timed out waiting for Relay", finished.await(40, TimeUnit.SECONDS))
        return checkNotNull(reply)
    }
}
