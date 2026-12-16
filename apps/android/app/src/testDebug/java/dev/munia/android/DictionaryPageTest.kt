package dev.munia.android

import android.app.AlertDialog
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryPageTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
    }

    private fun waitFor(check: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(5)
        }
        fail("Dictionary page did not settle")
    }

    @Test fun editSearchDeleteUndoAndCopyFromSettings() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().get()
            val root = activity.window.decorView
            fun text(copy: String) = descendants(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == copy }
            fun click(copy: String) {
                waitFor { text(copy) != null }
                assertTrue(text(copy)!!.performClick())
            }
            fun dialog() = ShadowAlertDialog.getLatestAlertDialog()
            fun input(copy: String) {
                val dialog = dialog()
                descendants(dialog.window!!.decorView).filterIsInstance<EditText>().first().setText(copy)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                waitFor { !dialog.isShowing }
            }
            click("Dictionary")
            click("Add word")
            input("Jasmine")
            click("Jasmine")
            input("Jasmine tea")
            val search = descendants(root).filterIsInstance<EditText>().single()
            search.setText("no-match")
            click("Clear search")
            click("Jasmine tea")
            dialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            click("Undo")
            waitFor { text("Jasmine tea") != null }
            click("Tech terms")
            click("Make a copy")
            input("Tools")
            waitFor { text("Tools") != null }
            val switches = descendants(root).filterIsInstance<Switch>().toList()
            assertTrue(switches.single { it.contentDescription == "Use Tools" }.isChecked)
            assertFalse(switches.single { it.contentDescription == "Use Tech terms" }.isChecked)
            assertTrue(switches.all { it.minHeight >= activity.dp(48) && it.minimumWidth >= activity.dp(48) })
            assertFalse(text("Personal")!!.isClickable)
            if (!BuildConfig.CLOUD_INTEGRATION) {
                assertNull(text("Use cloud dictionary"))
                assertNull(text("Cloud"))
                assertNull(text("Refresh"))
                assertNull(text("Sign in"))
            }
        }
    }
}
