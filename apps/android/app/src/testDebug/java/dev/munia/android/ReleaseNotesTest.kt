package dev.munia.android

import android.content.res.Configuration
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class ReleaseNotesTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun everyNumberedReleaseIncludingTheBuildHasOnePageNewestFirst() {
        val releases = app.androidNews()
        val versions = releases.mapNotNull { it.version }
        val android = listOf(File(".."), File("."), File("apps/android")).first { it.resolve("app/src/main").isDirectory }
        val changelog = android.resolve("CHANGELOG.md")
        val headings = Regex("""^## (\d+\.\d+\.\d+)""", RegexOption.MULTILINE)
            .findAll(changelog.readText()).map { it.groupValues[1] }.toList()
            // The 0.2.3 page also covers these two small releases.
            .minus(setOf("0.2.2", "0.2.1"))
        assertEquals(headings, versions)
        assertTrue("Missing notes for ${BuildConfig.VERSION_NAME}", BuildConfig.VERSION_NAME in versions)
        assertTrue(releases.drop(1).all { it.version != null })
        val numbers = versions.map { version -> version.split('.').map { it.toInt() } }
        val order = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] })
        assertTrue(numbers.zipWithNext().all { (newer, older) -> order.compare(newer, older) > 0 })
    }

    @Test fun everyBuildHasTranslatedChangesAndOnlyAvailableFeatures() {
        val hk = app.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag("zh-HK")) })
        for (cloud in listOf(false, true)) {
            val english = app.androidNews(cloud)
            val cantonese = hk.androidNews(cloud)
            assertEquals(english.map { it.version }, cantonese.map { it.version })
            for ((en, zh) in english.zip(cantonese)) {
                assertTrue(en.changes.isNotEmpty())
                assertEquals(en.changes.size, zh.changes.size)
                for ((a, b) in en.changes.zip(zh.changes)) {
                    assertTrue(a.isNotBlank() && b.isNotBlank())
                    assertNotEquals(a, b)
                }
            }
            val changes = english.flatMap { it.changes }
            val cloudChanges = listOf(
                R.string.news_hold, R.string.news_polish, R.string.news_keyboard,
                R.string.news_speed, R.string.news_quota, R.string.news_sync,
            )
            for (id in cloudChanges) {
                assertEquals(cloud, app.getString(id) in changes)
            }
            assertEquals(!cloud, app.getString(R.string.news_no_changes) in changes)
        }
    }
}
