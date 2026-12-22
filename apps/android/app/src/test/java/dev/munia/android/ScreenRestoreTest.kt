package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenRestoreTest {
    @Test fun oldGuideScreensReopenTheKeyboardGuide() {
        for (old in listOf("GUIDES", "DICTATE_GUIDE", "TRANSLATE_GUIDE")) {
            assertEquals(MainActivity.Screen.KEYBOARD_GUIDE, MainActivity.restoreScreen(old, cloudIntegration = true))
        }
    }

    @Test fun voiceScreensFallBackToHomeWhenIntegrationIsOff() {
        for (name in listOf("ACCOUNT", "ACCOUNT_PAIRING", "PAIR", "LANGUAGES", "GUIDES", "TYPING_TEST", "ONBOARDING")) {
            assertEquals(MainActivity.Screen.HOME, MainActivity.restoreScreen(name, cloudIntegration = false))
        }
    }

    @Test fun dictionaryIsAvailableWithoutCloud() {
        assertEquals("DICTIONARY", MainActivity.restoreScreen("DICTIONARY", cloudIntegration = false).name)
    }

    @Test fun currentScreensRestoreByName() {
        for (screen in MainActivity.Screen.entries) {
            assertEquals(screen, MainActivity.restoreScreen(screen.name, cloudIntegration = true))
        }
        assertEquals(MainActivity.Screen.HOME, MainActivity.restoreScreen(null))
        assertEquals(MainActivity.Screen.HOME, MainActivity.restoreScreen("NOT_A_SCREEN"))
    }
}
