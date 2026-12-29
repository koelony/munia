package dev.munia.android

import android.app.LocaleManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.RadioButton
import android.widget.TextView
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class AppLanguageTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
    }

    @Test fun settingsControlsAndroidLocalesWithoutChangingTranslation() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = VoicePreferences(app)
        prefs.appearance = Appearance.DARK
        prefs.target = TranslationLanguage.JAPANESE
        prefs.toggleFavorite(TranslationLanguage.KOREAN)
        fun choose(heading: String, selected: String, option: String, expected: String) {
            Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                val activity = controller.create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().visible().get()
                val views = descendants(activity.window.decorView)
                assertTrue(heading, views.filterIsInstance<TextView>().any { it.isShown && it.text.toString() == heading })
                val manager = activity.getSystemService(LocaleManager::class.java)
                assertTrue(views.filterIsInstance<RadioButton>().single { it.text.toString() == selected }.isChecked)
                val choice = views.filterIsInstance<RadioButton>().single { it.text.toString() == option }
                assertTrue(choice.performClick())
                assertEquals(expected, manager.applicationLocales.toLanguageTags())
                // Robolectric records the request but does not restart the activity like Android.
                RuntimeEnvironment.setQualifiers(if (manager.applicationLocales.isEmpty) "en-rUS"
                    else manager.applicationLocales.toLanguageTags().replace("-", "-r"))
            }
        }
        choose("Settings", "Follow phone", "廣東話", "zh-HK")
        choose("設定", "廣東話", "English", "en")
        choose("Settings", "English", "Follow phone", "")
        assertEquals(TranslationLanguage.JAPANESE, prefs.target)
        assertTrue(TranslationLanguage.KOREAN.tag in prefs.favorites)
    }

    @Test fun followsAndroidScriptMatchingAndDefaultsToEnglish() {
        val app = RuntimeEnvironment.getApplication()
        for ((tag, expected) in listOf("zh-HK" to "設定", "zh-TW" to "設定", "zh-CN" to "Settings", "ja" to "Settings")) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            assertEquals(tag, expected, context.getString(R.string.tab_settings))
        }
    }
}
