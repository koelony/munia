package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenRestoreTest {
    @Test fun oldGuideScreensReopenTheKeyboardGuide() {
        for (old in listOf("GUIDES", "DICTATE_GUIDE", "TRANSLATE_GUIDE")) {
            assertEquals(MainActivity.Screen.KEYBOARD_GUIDE, MainActivity.restoreScreen(old))
        }
    }

    @Test fun currentScreensRestoreByName() {
        for (screen in MainActivity.Screen.entries) {
            assertEquals(screen, MainActivity.restoreScreen(screen.name))
        }
        assertEquals(MainActivity.Screen.HOME, MainActivity.restoreScreen(null))
        assertEquals(MainActivity.Screen.HOME, MainActivity.restoreScreen("NOT_A_SCREEN"))
    }
}
