package dev.munia.android

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import androidx.test.platform.app.InstrumentationRegistry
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

    private fun View.findSwitch(title: String): Switch? {
        if (this is Switch && text.toString() == title) return this
        if (this is ViewGroup) {
            for (index in 0 until childCount) getChildAt(index).findSwitch(title)?.let { return it }
        }
        return null
    }
}
