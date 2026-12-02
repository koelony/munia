package dev.munia.android

import android.content.SharedPreferences
import android.text.InputType
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class TypingSettingsTest {
    @Test fun firstRunDefaultsEnableEveryLayoutAndKeepLearningOff() {
        val settings = fromPrefs(emptyMap()).read()
        assertEquals(TypingLayout.entries, settings.ordered)
        assertEquals(TypingLayout.ENGLISH, settings.preferred(null, null))
        assertEquals(5, settings.generation)
        assertFalse(settings.lazySounds)
        assertFalse(settings.learning)
        assertFalse(settings.sound)
        assertTrue(settings.toneHints)
        assertTrue(settings.keyHints)
        assertFalse(settings.numberRow)
        assertTrue(settings.vibration)
    }

    @Test fun legacyPreferencesRetainChineseLayoutLazySoundsAndLearning() {
        val stored = mapOf(
            "last_manual_mode" to "CHINESE",
            "last_chinese_layout" to "QUICK",
            "jyutping_lazy_sounds" to true,
            "learn_candidate_order" to true,
        )
        val prefs = fromPrefs(stored)
        val settings = prefs.read()
        val restored = KeyboardState.restore(prefs.store.getString("last_manual_mode", null),
            prefs.store.getString("last_chinese_layout", null), settings)
        assertEquals(ChineseLayout.QUICK, restored.chineseLayout)
        assertEquals(KeyboardMode.CHINESE, restored.lastManualMode)
        assertTrue(settings.lazySounds)
        assertTrue(settings.learning)
    }

    @Test fun disabledLastLayoutUsesConfiguredDefaultAndForcedEditorsKeepManualEnglish() {
        val config = TypingSettings(enabled = setOf(TypingLayout.QUICK, TypingLayout.CANGJIE),
            default = TypingLayout.CANGJIE)
        assertEquals(TypingLayout.CANGJIE, config.preferred("CHINESE", "JYUTPING"))
        val base = KeyboardState.restore("ENGLISH", "JYUTPING", config)
        assertEquals(ChineseLayout.CANGJIE, base.chineseLayout)
        val password = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0)
        assertEquals(KeyboardMode.ENGLISH, base.start(password).mode)
        assertEquals(KeyboardMode.CHINESE, base.start(KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)).mode)
    }

    @Test fun disablingDefaultRepairsItAndCannotDisableTheFinalLayout() {
        val config = TypingSettings(enabled = setOf(TypingLayout.ENGLISH, TypingLayout.QUICK))
            .toggle(TypingLayout.ENGLISH)
        assertEquals(TypingLayout.QUICK, config.default)
        assertEquals(setOf(TypingLayout.QUICK), config.enabled)
        assertSame(config, config.toggle(TypingLayout.QUICK))
    }

    @Test fun cycleSkipsDisabledLayoutsAndWraps() {
        val config = TypingSettings(enabled = setOf(TypingLayout.ENGLISH, TypingLayout.CANGJIE))
        assertEquals(TypingLayout.CANGJIE, config.next(TypingLayout.ENGLISH))
        assertEquals(TypingLayout.ENGLISH, config.next(TypingLayout.CANGJIE))
    }

    @Test fun invalidSettingsHaveSafeFallbackAndGenerationThreeIsStoredIndependently() {
        val invalid = TypingSettings.restore(setOf("removed"), "unknown", 9)
        assertEquals(setOf(TypingLayout.ENGLISH), invalid.enabled)
        assertEquals(5, invalid.generation)
        assertEquals(3, TypingSettings.restore(null, "QUICK", 3).generation)
    }

    @Test fun storedGestureDisplayPreferencesOverrideTheDefaults() {
        val settings = fromPrefs(mapOf("typing_key_hints" to false, "typing_number_row" to true)).read()
        assertFalse(settings.keyHints)
        assertTrue(settings.numberRow)
    }

    private fun fromPrefs(values: Map<String, Any>): TypingPreferences {
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString", "getStringSet", "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                else -> error("Unexpected preference access: ${method.name}")
            }
        } as SharedPreferences
        return TypingPreferences(prefs)
    }
}
