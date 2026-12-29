package dev.munia.android

import android.content.Context
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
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
class NewsCardTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
    }

    @Test fun pendingNotesNeverReuseAnEarlierVersionNumber() {
        val pending = ReleaseNotes(null, listOf("Next change"))
        val previous = ReleaseNotes(BuildConfig.VERSION_NAME, listOf("Previous change"))
        assertEquals(app.getString(R.string.news_unreleased), app.newsVersion(pending, listOf(pending, previous)))
        assertEquals(BuildConfig.VERSION_NAME, app.newsVersion(pending, listOf(pending)))
    }

    @Test fun arrowsReplaceNotesAndAnnounceTheVersionAndPageAtBothEnds() {
        val ui = ContextThemeWrapper(app, R.style.Theme_Munia)
        val releases = listOf(
            ReleaseNotes("2.0.0", listOf("Two", "Second change")),
            ReleaseNotes("1.1.0", listOf("Middle")),
            ReleaseNotes("1.0.0", listOf("One")),
        )
        val allChanges = releases.flatMap { it.changes }
        val views = descendants(ui.newsCard(releases))
        fun arrow(label: Int) = views.filterIsInstance<ImageButton>().single { it.contentDescription == ui.getString(label) }
        val newer = arrow(R.string.news_newer)
        val older = arrow(R.string.news_older)
        val labels = views.filterIsInstance<TextView>()
        fun checkPage(index: Int) {
            val entry = releases[index]
            val texts = labels.map { it.text.toString() }.toList()
            assertEquals(entry.changes, texts.filter { it in allChanges })
            assertTrue(labels.single { it.text == entry.version }.isAccessibilityHeading)
            val page = labels.single { it.text == ui.getString(R.string.news_page, index + 1, releases.size) }
            assertEquals(ui.getString(R.string.news_page_description, entry.version, index + 1, releases.size),
                page.contentDescription)
            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, page.accessibilityLiveRegion)
            assertEquals(index > 0, newer.isEnabled)
            assertEquals(index < releases.lastIndex, older.isEnabled)
        }
        checkPage(0)
        older.performClick()
        checkPage(1)
        older.performClick()
        checkPage(2)
        newer.performClick()
        checkPage(1)
        newer.performClick()
        checkPage(0)
    }

    @Test fun homeRebuildsTheLatestPageInTheSelectedLanguage() {
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("complete", true).commit()
        fun home(locale: String): List<String> {
            RuntimeEnvironment.setQualifiers(locale)
            return Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                val state = Bundle().apply { putString("screen", "HOME") }
                val activity = controller.create(state).start().resume().visible().get()
                val news = activity.androidNews()
                val views = descendants(activity.window.decorView)
                val labels = views.filterIsInstance<TextView>().toList()
                val title = labels.single { it.text == activity.getString(R.string.news_title) }
                assertTrue(title.isAccessibilityHeading)
                if (BuildConfig.CLOUD_INTEGRATION) {
                    val speed = labels.single { it.text == activity.getString(R.string.speed_title) }
                    assertTrue(labels.indexOf(title) > labels.indexOf(speed))
                }
                val texts = labels.map { it.text.toString() }
                assertTrue(texts.containsAll(news.first().changes))
                assertTrue(views.any { it.contentDescription == activity.getString(R.string.news_older) })
                listOf(title.text.toString()) + news.first().changes
            }
        }
        val english = home("en-rUS")
        val cantonese = home("zh-rHK")
        assertTrue(english.intersect(cantonese.toSet()).isEmpty())
        assertEquals(english, home("en-rUS"))
    }
}
