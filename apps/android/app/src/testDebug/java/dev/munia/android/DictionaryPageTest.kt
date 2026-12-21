package dev.munia.android

import android.app.AlertDialog
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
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

    private fun field(root: View, hint: String) =
        descendants(root).filterIsInstance<EditText>().single { it.hint.toString() == hint }

    @Test fun editSearchDeleteUndoAndCustomPresetsFromDictionaryTab() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().get()
            val root = activity.window.decorView
            fun text(copy: String) = descendants(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == copy }
            fun bottomNav() = descendants(root).filterIsInstance<BottomNavigation>().firstOrNull()
            fun navTab(title: String) = descendants(bottomNav()!!).firstOrNull { it.contentDescription?.toString() == title }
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
            // Dictionary is a top-level tab and no longer appears as a button inside Settings.
            assertNull(text("Dictionary"))
            assertTrue(navTab("Dictionary")!!.performClick())
            waitFor { text("Personal") != null && text("Words") != null && text("Corrections") != null }
            assertEquals(View.VISIBLE, bottomNav()!!.visibility)
            assertTrue(navTab("Dictionary")!!.isSelected)
            assertNotNull(text("Munia"))
            assertNull(text("Settings"))
            assertNull(text("Ready-made presets"))
            assertNull(text("Tech terms"))
            assertNull(text("Hong Kong places"))
            assertNull(text("MTR stations"))
            assertFalse(text("Personal")!!.isClickable)
            assertNull(text("Add word"))
            assertNull(text("Add correction"))

            // Drill into dedicated Words subpage: toolbar switches to "Dictionary" back button.
            click("Words")
            waitFor { text("Add word") != null && text("Dictionary") != null }
            assertNull(text("Munia"))
            assertEquals(View.GONE, bottomNav()!!.visibility)
            assertNull(text("Add correction"))
            val word = field(root, "Word")
            assertTrue(word.minimumHeight >= activity.dp(48))
            assertFalse(text("Add word")!!.isEnabled)
            word.setText("Jasmine")
            assertTrue(text("Add word")!!.isEnabled)
            click("Add word")
            waitFor { text("Jasmine") != null && word.text.isEmpty() }
            assertFalse(dialog()?.isShowing == true)
            click("Jasmine")
            input("Jasmine tea")
            val wordSearch = field(root, "Search words")
            wordSearch.setText("no-match")
            click("Clear search")
            click("Jasmine tea")
            dialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            click("Undo")
            waitFor { text("Jasmine tea") != null }
            click("Dictionary")
            waitFor { text("Personal") != null && text("Munia") != null }
            assertNull(text("Settings"))
            assertEquals(View.VISIBLE, bottomNav()!!.visibility)
            assertTrue(navTab("Dictionary")!!.isSelected)

            // Drill into dedicated Corrections subpage
            click("Corrections")
            waitFor { text("Add correction") != null && text("Dictionary") != null }
            assertNull(text("Munia"))
            assertEquals(View.GONE, bottomNav()!!.visibility)
            assertNull(text("Add word"))
            val replace = field(root, "Replace")
            val with = field(root, "With")
            replace.setText("koel type")
            with.setText("  ")
            assertFalse(text("Add correction")!!.isEnabled)
            with.setText("Munia")
            assertTrue(text("Add correction")!!.isEnabled)
            click("Add correction")
            fun rule(to: String) = descendants(root).filterIsInstance<TextView>().firstOrNull {
                it.contentDescription == "Edit correction. Replace “koel type” with “$to”"
            }
            waitFor { rule("Munia") != null && replace.text.isEmpty() && with.text.isEmpty() }
            assertFalse(dialog()?.isShowing == true)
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
            // System Back from subpage returns cleanly to the Dictionary root hub.
            val onBack = org.robolectric.util.ReflectionHelpers.getField<android.window.OnBackInvokedCallback>(activity, "onBack")
            onBack.onBackInvoked()
            waitFor { text("Personal") != null && text("Munia") != null }
            assertEquals(View.VISIBLE, bottomNav()!!.visibility)

            // Global search on hub finds both Personal words & corrections inline, never ready-made sets.
            val hubSearch = descendants(root).filterIsInstance<EditText>().single()
            hubSearch.setText("Tech terms")
            waitFor { text("No matching words, corrections or presets.") != null }
            click("Clear search")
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

            // Custom presets remain directly on the hub
            click("New preset")
            input("Tools")
            waitFor { text("Tools") != null }
            val switches = descendants(root).filterIsInstance<Switch>().toList()
            assertTrue(switches.single { it.contentDescription == "Use Tools" }.isChecked)
            assertTrue(switches.all { it.minHeight >= activity.dp(48) && it.minimumWidth >= activity.dp(48) })
            assertFalse(text("Personal")!!.isClickable)
            click("Add correction")
            waitFor { text("Preset · Tools") != null && text("Dictionary") != null }
            assertEquals(View.GONE, bottomNav()!!.visibility)
            field(root, "Replace").setText("git hub")
            field(root, "With").setText("GitHub")
            click("Add correction")
            waitFor { field(root, "With").text.isEmpty() }
            val book = store.state!!.book
            assertEquals("GitHub", book.contents(book.presets.single().id).single { it.text == "git hub" }.extra)
            assertFalse(book.contents("").any { it.text == "git hub" })
            click("Dictionary")
            waitFor { text("Personal") != null && text("Munia") != null }
            if (!BuildConfig.CLOUD_INTEGRATION) {
                assertNull(text("Use cloud dictionary"))
                assertNull(text("Cloud"))
                assertNull(text("Refresh"))
                assertNull(text("Sign in"))
            }

            // System Back on the Dictionary root hub returns to Home like other top-level tabs.
            onBack.onBackInvoked()
            waitFor { navTab("Home")!!.isSelected }
            assertTrue(navTab("Home")!!.isSelected)
        }
    }

    @Test fun inlineEntrySurvivesFilteringAndFailedSaves() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.create(Bundle().apply { putString("screen", "DICTIONARY") }).start().resume().get()
            val root = activity.window.decorView
            fun control(name: String) = descendants(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == name }
            waitFor { control("Words") != null }
            control("Words")!!.performClick()
            val word = field(root, "Word")
            val pronunciation = field(root, "Pronunciation (optional)")
            val search = field(root, "Search words")
            val store = (activity.application as MuniaApp).dictionary
            word.setText("Jasmine")
            pronunciation.setText("jaz min")
            store.reconcile { it.copy(book = it.book.put(DictionaryEntry(EntryType.WORD, "Orchid"))) }
            waitFor { control("Orchid") != null }
            search.setText("no match")
            assertSame(word, field(root, "Word"))
            assertEquals("Jasmine", word.text.toString())
            pronunciation.onEditorAction(EditorInfo.IME_ACTION_DONE)
            waitFor { control("Jasmine\njaz min") != null && pronunciation.text.isEmpty() }
            assertTrue(search.text.isEmpty())
            word.setText("jasmine")
            control("Add word")!!.performClick()
            waitFor { control("This word is already in the preset.") != null }
            assertEquals("jasmine", word.text.toString())
            word.setText("Lily")
            control("Add word")!!.performClick()
            waitFor { word.text.isEmpty() && control("Lily") != null }
            assertEquals(3, store.state!!.book.contents("").size)
        }
    }

    @Test fun cloudEntryAndUnsubmittedDraftStayOutOfLocalDictionary() {
        if (!BuildConfig.CLOUD_INTEGRATION) return
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.create(Bundle().apply { putString("screen", "DICTIONARY") }).start().resume().get()
            val root = activity.window.decorView
            val store = (activity.application as MuniaApp).dictionary
            fun control(name: String) = descendants(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == name }
            waitFor { control("Words") != null }
            val signedOut = store.activeOwner
            try {
                store.activeOwner = { "fixture" }
                store.accountChanged()
                control("Cloud")!!.performClick()
                control("Words")!!.performClick()
                val draft = field(root, "Word")
                draft.setText("Cloud only")
                control("Add word")!!.performClick()
                waitFor { draft.text.isEmpty() && control("Cloud only") != null }
                assertTrue(store.state!!.cloud("fixture").book.contents("").any { it.text == "Cloud only" })
                draft.setText("Unsubmitted")
                val staleButton = control("Add word")!!
                store.activeOwner = signedOut
                store.accountChanged()
                staleButton.performClick()
                control("Words")!!.performClick()
                assertTrue(field(root, "Word").text.isEmpty())
                assertNull(control("Cloud only"))
                assertTrue(store.state!!.book.contents("").isEmpty())
            } finally {
                store.activeOwner = signedOut
            }
        }
    }
}
