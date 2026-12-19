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
            fun checkCorrectionFields(from: String, to: String) {
                val views = descendants(dialog().window!!.decorView).filterIsInstance<TextView>().toList()
                fun checkField(label: String, value: String) {
                    val fieldId = views.single { it.text == label && it.labelFor != View.NO_ID }.labelFor
                    val field = views.filterIsInstance<EditText>().single { it.id == fieldId }
                    assertEquals(value, field.text.toString())
                }
                checkField("Replace", from)
                checkField("With", to)
            }
            fun input(first: String, second: String? = null) {
                val dialog = dialog()
                val fields = descendants(dialog.window!!.decorView).filterIsInstance<EditText>().toList()
                fields[0].setText(first)
                if (second != null) fields[1].setText(second)
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                waitFor { !dialog.isShowing }
            }
            click("Dictionary")
            waitFor { text("Personal") != null && text("Words") != null && text("Corrections") != null }
            assertFalse(text("Personal")!!.isClickable)
            assertNull(text("Add word"))
            assertNull(text("Add correction"))

            // Drill into dedicated Words subpage
            click("Words")
            waitFor { text("Add word") != null && text("Dictionary") != null }
            assertNull(text("Add correction"))
            click("Add word")
            input("Jasmine")
            click("Jasmine")
            input("Jasmine tea")
            val wordSearch = descendants(root).filterIsInstance<EditText>().single()
            wordSearch.setText("no-match")
            click("Clear search")
            click("Jasmine tea")
            dialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            click("Undo")
            waitFor { text("Jasmine tea") != null }
            click("Dictionary")
            waitFor { text("Personal") != null && text("Settings") != null }

            // Drill into dedicated Corrections subpage
            click("Corrections")
            waitFor { text("Add correction") != null && text("Dictionary") != null }
            assertNull(text("Add word"))
            click("Add correction")
            checkCorrectionFields("", "")
            input("koel type", "Munia")
            fun rule(to: String) = descendants(root).filterIsInstance<TextView>().firstOrNull {
                it.contentDescription == "Edit correction. Replace “koel type” with “$to”"
            }
            waitFor { rule("Munia") != null }
            val pair = rule("Munia")!!
            assertEquals(listOf("koel type", "→ Munia"), pair.text.toString().replace('\u00a0', ' ').lines())
            assertTrue(pair.minimumHeight >= activity.dp(48))
            assertTrue(pair.performClick())
            checkCorrectionFields("koel type", "Munia")
            input("koel type", "Munia Keyboard")
            waitFor { rule("Munia Keyboard") != null }
            val correctionSwitch = descendants(root).filterIsInstance<Switch>()
                .single { it.contentDescription == "Use correction for koel type" }
            assertTrue(correctionSwitch.isChecked)
            assertTrue(correctionSwitch.minHeight >= activity.dp(48) && correctionSwitch.minimumWidth >= activity.dp(48))
            correctionSwitch.isChecked = false
            val store = (activity.application as MuniaApp).dictionary
            waitFor { store.state?.book?.items?.any { it.text == "koel type" && !it.enabled } == true }
            click("Dictionary")
            waitFor { text("Personal") != null && text("Settings") != null }

            // Global search on hub finds both Personal words & corrections inline
            val hubSearch = descendants(root).filterIsInstance<EditText>().single()
            hubSearch.setText("Keyboard")
            waitFor { rule("Munia Keyboard") != null }
            assertFalse(descendants(root).filterIsInstance<Switch>()
                .single { it.contentDescription == "Use correction for koel type" }.isChecked)
            assertTrue(rule("Munia Keyboard")!!.performClick())
            checkCorrectionFields("koel type", "Munia Keyboard")
            dialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            hubSearch.setText("Jasmine")
            waitFor { text("Jasmine tea") != null }
            hubSearch.setText("no-match")
            click("Clear search")

            // Presets remain directly on the hub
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
