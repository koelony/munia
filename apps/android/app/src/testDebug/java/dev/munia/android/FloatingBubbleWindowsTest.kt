package dev.munia.android

import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FloatingBubbleWindowsTest {
    @Test fun updatesTouchabilityInPlaceEvenAtTheSameBounds() {
        val view = View(RuntimeEnvironment.getApplication())
        val calls = mutableListOf<String>()
        val layouts = mutableListOf<LayoutParams>()
        val manager = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) {
                _, method, args ->
            assertSame(view, args[0])
            calls += method.name
            layouts += args[1] as LayoutParams
            null
        } as WindowManager
        val windows = FloatingBubbleWindows(manager)
        windows.place(view, 15, 20, 180, 120, "card", "ui_update", touchable = false)
        windows.place(view, 15, 20, 180, 120, "card", "ui_update", touchable = true)
        windows.place(view, 15, 20, 180, 120, "card", "ui_update", touchable = true)
        windows.place(view, 15, 20, 180, 120, "card", "ui_update", touchable = false)

        assertEquals(listOf("addView", "updateViewLayout", "updateViewLayout"), calls)
        assertTrue(layouts[0].hasFlag(LayoutParams.FLAG_NOT_TOUCHABLE))
        assertFalse(layouts[1].hasFlag(LayoutParams.FLAG_NOT_TOUCHABLE))
        assertTrue(layouts[2].hasFlag(LayoutParams.FLAG_NOT_TOUCHABLE))
        layouts.forEach {
            assertEquals(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, it.type)
            assertEquals("Munia bubble card", it.title)
            assertTrue(it.hasFlag(LayoutParams.FLAG_NOT_FOCUSABLE))
            assertTrue(it.hasFlag(LayoutParams.FLAG_NOT_TOUCH_MODAL))
        }
    }

    private fun LayoutParams.hasFlag(flag: Int) = flags and flag != 0
}
