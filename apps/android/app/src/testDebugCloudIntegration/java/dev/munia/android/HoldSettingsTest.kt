package dev.munia.android

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class HoldSettingsTest {
    private fun View.switchNamed(name: String): Switch? {
        if (this is Switch && contentDescription == name) return this
        if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).switchNamed(name)?.let { return it }
        return null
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

    @Test fun aTapNeverCutsAtShortPausesWhateverAnOldSettingSays() {
        val app = RuntimeEnvironment.getApplication()
        val origin = HealthTarget(RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test"))
        val token = ClassParameter.from(Int::class.java, 0)
        val relay = ClassParameter.from(RelayDevice::class.java, origin.device)
        for (old in listOf(true, false)) {
            app.getSharedPreferences(FloatingBubbleContract.PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean("live_dictation", old).commit()
            val capture = Capture(app)
            assertFalse("panel", recordsLive(VoicePanel(app, capture) {}, "startCapture", capture,
                ClassParameter.from(VoiceMode::class.java, VoiceMode.DICTATE), token, relay,
                ClassParameter.from(HealthTarget::class.java, origin)))
            val bubbleCapture = Capture(app)
            assertFalse("bubble", recordsLive(
                Robolectric.buildService(MuniaFloatingService::class.java).get(), "beginCapture", bubbleCapture,
                token, relay, ClassParameter.from(DictationRoute::class.java, DictationRoute(app, origin)),
                ClassParameter.from(TranslationTake::class.java, null),
                ClassParameter.from(Capture::class.java, bubbleCapture),
                ClassParameter.from(Future::class.java, CompletableFuture.completedFuture(true))))
        }
    }

    private fun settings() = Robolectric.buildActivity(MainActivity::class.java)
        .create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().visible()

    @Test fun autoStopStartsOffAndPersistsIndependentlyOfHoldPolishing() {
        val first = settings()
        val toggle = checkNotNull(first.get().window.decorView.switchNamed("Auto Stop"))
        assertFalse(toggle.isChecked)
        toggle.performClick()
        assertTrue(VoicePreferences(first.get()).bubbleAutoStop)
        assertFalse(VoicePreferences(first.get()).polishHold)
        first.pause().stop().destroy()
        val second = settings()
        val saved = checkNotNull(second.get().window.decorView.switchNamed("Auto Stop"))
        assertTrue(saved.isChecked)
        saved.performClick()
        assertFalse(VoicePreferences(second.get()).bubbleAutoStop)
        second.pause().stop().destroy()
    }

    @Test fun polishingIsTheOnlyHoldSettingAndStartsOff() {
        val first = settings()
        val page = first.get().window.decorView
        assertNull(page.switchNamed("Hold to talk"))
        assertNull(page.switchNamed("Live dictation"))
        val polish = checkNotNull(page.switchNamed("Hold-to-Talk with polishing"))
        assertFalse(polish.isChecked)
        polish.performClick()
        assertTrue(VoicePreferences(first.get()).polishHold)
        first.pause().stop().destroy()
        val second = settings()
        assertTrue(checkNotNull(second.get().window.decorView.switchNamed("Hold-to-Talk with polishing")).isChecked)
        second.pause().stop().destroy()
    }
}
