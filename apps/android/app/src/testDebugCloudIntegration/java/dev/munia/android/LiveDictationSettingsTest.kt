package dev.munia.android

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveDictationSettingsTest {
    private val quiet = ShortArray(320)
    private val loud = ShortArray(320) { 4000 }

    private fun View.switchNamed(name: String): Switch? {
        if (this is Switch && contentDescription == name) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).switchNamed(name)?.let { return it }
        return null
    }

    private fun cutsEarly(device: RelayDevice, live: Boolean): Boolean {
        val listener = object : RelayDictation.Listener {
            override fun connectionPending(waiting: Boolean) {}
            override fun progress(done: Int, pending: Int) {}
            override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {}
        }
        val session = RelayDictation(RuntimeEnvironment.getApplication(), device, listener, upload = { _, _ -> {} })
        val chunker = dictationChunker(live, device, session)
        repeat(450) { assertFalse(chunker.feed(loud, 320)) }
        return (0 until 100).any { chunker.feed(quiet, 320) }
    }

    @Test fun onlyAPairedDeviceGetsLiveChunks() {
        val paired = RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test")
        assertTrue(cutsEarly(paired, live = true))
        assertFalse(cutsEarly(paired, live = false))
        assertTrue(hostedHost.isHosted)
        assertFalse(cutsEarly(hostedHost, live = true))
    }

    /**
     * Calls [start], the private method that begins recording. The checks before it refuse a paired device
     * in unit tests, which have no Relay bridge.
     */
    private fun recordsLive(
        surface: Any, start: String, capture: Capture, vararg arguments: ClassParameter<*>,
    ): Boolean {
        ReflectionHelpers.callInstanceMethod<Unit>(surface, start, *arguments)
        val take = ReflectionHelpers.getField<Any>(capture, "current")
        capture.close()
        return ReflectionHelpers.getField<Chunker>(take, "chunker").live != null
    }

    @Test fun thePanelAndTheBubbleFollowTheSetting() {
        val app = RuntimeEnvironment.getApplication()
        val origin = HealthTarget(RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test"))
        val token = ClassParameter.from(Int::class.java, 0)
        val relay = ClassParameter.from(RelayDevice::class.java, origin.device)
        for (live in listOf(true, false)) {
            VoicePreferences(app).liveDictation = live
            val capture = Capture(app)
            assertEquals("panel", live, recordsLive(VoicePanel(app, capture) {}, "startCapture", capture,
                ClassParameter.from(VoiceMode::class.java, VoiceMode.DICTATE), token, relay,
                ClassParameter.from(HealthTarget::class.java, origin)))
            val bubbleCapture = Capture(app)
            assertEquals("bubble", live, recordsLive(
                Robolectric.buildService(MuniaFloatingService::class.java).get(), "beginCapture", bubbleCapture,
                token, relay, ClassParameter.from(DictationRoute::class.java, DictationRoute(app, origin)),
                ClassParameter.from(TranslationTake::class.java, null),
                ClassParameter.from(Capture::class.java, bubbleCapture),
                ClassParameter.from(Future::class.java, CompletableFuture.completedFuture(true))))
        }
    }

    @Test fun theSwitchStartsOffAndIsRemembered() {
        fun settings() = Robolectric.buildActivity(MainActivity::class.java)
            .create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().visible()
        val first = settings()
        val toggle = checkNotNull(first.get().window.decorView.switchNamed("Live dictation"))
        assertFalse(toggle.isChecked)
        toggle.performClick()
        assertEquals(true, VoicePreferences(first.get()).liveDictation)
        first.pause().stop().destroy()
        val second = settings()
        assertTrue(checkNotNull(second.get().window.decorView.switchNamed("Live dictation")).isChecked)
        second.pause().stop().destroy()
    }
}
