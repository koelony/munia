package dev.munia.android

import dev.munia.android.MainActivity.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccountNavigationTest {
    @Test fun bottomTabsPutAccountBetweenHomeAndSettingsInDebugBuilds() {
        val debugTabs = listOf(Screen.HOME, Screen.ACCOUNT, Screen.SETTINGS, Screen.ABOUT)
        assertEquals(debugTabs, MainActivity.topLevelTabs(accountAvailable = true))
        assertEquals(debugTabs - Screen.ACCOUNT, MainActivity.topLevelTabs(accountAvailable = false))
        for (tab in debugTabs) {
            assertTrue(tab.tabTitle.orEmpty().isNotEmpty())
            assertNotEquals(0, tab.tabIcon)
            assertNotEquals(0, tab.filledTabIcon)
            assertNotEquals(tab.tabIcon, tab.filledTabIcon)
        }
    }

    @Test fun restoresTheAccountTabAndOldSettingsRoutes() {
        assertEquals(Screen.ACCOUNT, MainActivity.restoreScreen("ACCOUNT", accountAvailable = true))
        assertEquals(Screen.HOME, MainActivity.restoreScreen("ACCOUNT", accountAvailable = false))
        assertEquals(Screen.HOME, MainActivity.restoreScreen("ACCOUNT_PAIRING", accountAvailable = false))
        for (old in listOf("SPEECH", "KEYBOARD_SETTINGS", "APPEARANCE")) {
            assertEquals(Screen.SETTINGS, MainActivity.restoreScreen(old))
        }
    }

    @Test fun tryVoiceInputRequiresAllThreeSetupSteps() {
        // Exercise the actual private UI state without adding an entry point to the approved app.
        val state = Class.forName("dev.munia.android.MainActivity\$HomeState")
        val constructor = state.getDeclaredConstructor(Boolean::class.java, Boolean::class.java, Boolean::class.java)
            .apply { isAccessible = true }
        val ready = state.getDeclaredMethod("getReady").apply { isAccessible = true }
        for (microphone in listOf(false, true)) {
            for (connection in listOf(false, true)) {
                for (keyboard in listOf(false, true)) {
                    val actual = ready.invoke(constructor.newInstance(microphone, connection, keyboard))
                    assertEquals("mic=$microphone connection=$connection keyboard=$keyboard",
                        microphone && connection && keyboard, actual)
                }
            }
        }
    }

    @Test fun localModelDownloadIsAbsentFromTheApp() {
        for (type in listOf("ModelDownload", "SpeechBackend")) {
            assertNull(runCatching { Class.forName("dev.munia.android.$type") }.getOrNull())
        }
    }

    @Test fun androidUiCopyUsesDeviceNeutralWording() {
        val source = listOf(File("src"), File("app/src"), File("apps/android/app/src"))
            .first { it.resolve("main/java/dev/munia/android").isDirectory }
        val platformName = Regex("""(?i)(?<![\p{L}\p{N}_])(?:phone|mac|windows|pc)(?![\p{L}\p{N}_])""")
        val literal = Regex(""""(?:[^"\\]|\\.)*"""")
        val problems = mutableListOf<String>()
        for (variant in listOf("main", "debug", "release")) {
            for (file in source.resolve("$variant/java").walkTopDown().filter { it.extension == "kt" }) {
                file.useLines { lines ->
                    lines.forEachIndexed { index, line ->
                        val trimmed = line.trimStart()
                        // Comments and diagnostic logging do not reach the interface.
                        if (!trimmed.startsWith("//") && !trimmed.startsWith("/*") &&
                            !trimmed.startsWith("*") && !trimmed.startsWith("MuniaLog.")
                        ) {
                            // Platform identifiers on the left of a when branch are protocol values.
                            val copy = if (file.name == "AccountPage.kt" &&
                                trimmed.startsWith("\"macos\", \"windows\", \"linux\" ->")) line.substringAfter("->") else line
                            if (literal.findAll(copy).any { platformName.containsMatchIn(it.value) }) {
                                problems += "${file.name}:${index + 1}"
                            }
                        }
                    }
                }
            }
            for (file in source.resolve("$variant/res").walkTopDown().filter {
                it.extension == "xml" && it.parentFile?.name?.startsWith("values") == true
            }) {
                val text = file.readText().replace(Regex("<[^>]+>"), " ")
                if (platformName.containsMatchIn(text)) problems += file.path
            }
        }
        assertTrue("Device-specific copy at $problems", problems.isEmpty())
    }
}
