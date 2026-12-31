package dev.munia.android

import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class FloatingBubbleLanguageTest {
    private val service = Robolectric.buildService(MuniaFloatingService::class.java).get()

    private fun button(name: String): TextView {
        ReflectionHelpers.callInstanceMethod<Any?>(service, "ensureOverlayViews")
        return ReflectionHelpers.getField(service, name)
    }

    private fun change(qualifiers: String) {
        RuntimeEnvironment.setQualifiers(qualifiers)
        service.onConfigurationChanged(service.resources.configuration)
    }

    @Test fun aLanguageChangedWhileTheBubbleIsHiddenReachesItsButtons() {
        assertEquals("Copy", button("copyButton").text.toString())
        change("zh-rHK")
        assertEquals("複製", button("copyButton").text.toString())
        assertEquals("關閉", button("dismissButton").text.toString())
        change("en")
        assertEquals("Copy", button("copyButton").text.toString())
    }

    @Test fun aThemeChangedWhileTheBubbleIsHiddenReachesItsColors() {
        val light = button("copyButton")
        change("+night")
        val dark = button("copyButton")
        assertNotSame(light, dark)
        assertEquals(true, dark.context.resources.configuration.isNightModeActive)
        change("+land")
        assertSame(dark, button("copyButton"))
    }
}
