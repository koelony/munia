package dev.munia.android

import android.app.LocaleManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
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

    @Test fun selectingTheCurrentPhoneLanguageCanBeUndoneWithoutRecreation() {
        val app = RuntimeEnvironment.getApplication()
        val picker = app.appLanguagePicker()
        val follow = picker.getChildAt(0) as RadioButton
        val english = picker.getChildAt(1) as RadioButton
        val manager = app.getSystemService(LocaleManager::class.java)
        english.performClick()
        assertEquals("en", manager.applicationLocales.toLanguageTags())
        assertTrue(english.isChecked && english.background != null && follow.background == null)
        follow.performClick()
        assertTrue(manager.applicationLocales.isEmpty)
        assertTrue(follow.isChecked && follow.background != null && english.background == null)
    }

    @Test fun appLanguageTakesPriorityOverThePhonesFallbackLanguages() {
        val app = RuntimeEnvironment.getApplication()
        fun withLanguages(tags: String) = app.createConfigurationContext(Configuration().apply {
            setLocales(LocaleList.forLanguageTags(tags))
        })
        val english = withLanguages("en,zh-HK")
        val cantonese = withLanguages("zh-HK,en")
        assertEquals("Settings", english.getString(R.string.tab_settings))
        assertEquals("設定", cantonese.getString(R.string.tab_settings))
        assertEquals("Munia 浮動掣", cantonese.getString(R.string.floating_service_label))
        assertEquals("Munia 聽緊", cantonese.getString(R.string.floating_mic_notification_title))
        assertEquals(listOf(TranslationLanguage.JAPANESE), cantonese.filterLanguages(TranslationLanguage.entries, "日文"))
        assertEquals("連唔到另一部裝置", RelayFailure.UNREACHABLE.title(cantonese))
    }

    @Test fun followsAndroidScriptMatchingAndDefaultsToEnglish() {
        val app = RuntimeEnvironment.getApplication()
        for ((tag, expected) in listOf("zh-HK" to "設定", "zh-TW" to "設定", "zh-CN" to "Settings", "ja" to "Settings")) {
            val context = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })
            assertEquals(tag, expected, context.getString(R.string.tab_settings))
            assertEquals(tag, if (expected == "設定") "zh" else "en", context.interfaceLocale.language)
        }
    }
}
