package dev.munia.android

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Switch
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingSettingsPageTest {
    @Test fun changingSoundDoesNotRestoreStaleLearningAndRefreshRereadsPreferences() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext.applicationContext as MuniaApp
        val store = app.getSharedPreferences("typing_review_settings", Context.MODE_PRIVATE)
        val preferences = TypingPreferences(store)
        var initiallyOn = false
        var afterSoundLearning = true
        var afterRefreshOn = false
        try {
            preferences.update { TypingSettings(learning = true) }
            runner.runOnMainSync {
                val page = app.typingSettingsView(preferences, app.typingDictionaries)
                initiallyOn = page.view.findSwitch("Learn candidate order")?.isChecked == true
                // The IME menu changes the same preference after the settings page was built.
                preferences.update { it.copy(learning = false) }
                page.view.findSwitch("Key press sound")?.performClick()
                afterSoundLearning = preferences.read().learning
                preferences.update { it.copy(learning = true) }
                page.refresh()
                afterRefreshOn = page.view.findSwitch("Learn candidate order")?.isChecked == true
            }
            assertTrue(initiallyOn)
            assertFalse(afterSoundLearning)
            assertTrue(afterRefreshOn)
            assertTrue(preferences.read().sound)
        } finally {
            store.edit().clear().apply()
        }
    }

    @Test fun appearanceChangesPersistWhenTheSettingsPageIsReopened() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val app = runner.targetContext.applicationContext as MuniaApp
        val name = "typing_appearance_reopen"
        val store = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            runner.runOnMainSync {
                val page = app.typingSettingsView(TypingPreferences(store), app.typingDictionaries)
                checkNotNull(page.view.findButton("Short")).performClick()
                checkNotNull(page.view.findSwitch("Show key hints")).performClick()
                checkNotNull(page.view.findSwitch("Number row")).performClick()
            }
            assertTrue(store.edit().commit())
            val reopened = TypingPreferences(app.getSharedPreferences(name, Context.MODE_PRIVATE))
            assertEquals(KeyboardHeight.SHORT, reopened.read().height)
            runner.runOnMainSync {
                val page = app.typingSettingsView(reopened, app.typingDictionaries)
                assertFalse(checkNotNull(page.view.findSwitch("Show key hints")).isChecked)
                assertTrue(checkNotNull(page.view.findSwitch("Number row")).isChecked)
            }
        } finally {
            store.edit().clear().apply()
        }
    }

    private fun View.findButton(title: String): Button? {
        if (this is Button && text.toString() == title) return this
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findButton(title)?.let { return it }
        }
        return null
    }

    private fun View.findSwitch(title: String): Switch? {
        if (this is Switch && text.toString() == title) return this
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findSwitch(title)?.let { return it }
        }
        return null
    }
}
