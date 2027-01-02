package dev.munia.android

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class AppUpdateTest {
    private val github = Distribution.GHOS
    private val play = Distribution.GOOGLE_PLAY

    @Test
    fun comparesVersionsByNumber() {
        assertTrue(isOlderVersion("0.2.9", "0.2.10"))
        assertTrue(isOlderVersion("0.2.10", "1.0.0"))
        assertFalse(isOlderVersion("0.2.4", "0.2.4"))
        assertFalse(isOlderVersion("0.3.0", "0.2.9"))
        for (name in listOf("", "0.2", "0.2.4.1", "0.2.x", "99999.0.0", "0.2.3-dev")) {
            assertFalse(name, isOlderVersion(name, "0.2.4"))
            assertFalse(name, isOlderVersion("0.2.3", name))
        }
    }

    @Test
    fun readsOnlyWellFormedVersions() {
        assertEquals(ReleaseVersions("0.2.4", "0.2.3"), readReleaseVersions("""{"latest":"0.2.4","required":"0.2.3","more":1}"""))
        assertEquals(ReleaseVersions("0.2.4", null), readReleaseVersions("""{"latest":"0.2.4"}"""))
        for (body in listOf("", "<html>", "[]", "{}", """{"latest":"new"}""", """{"latest":"0.2.4","required":"all"}"""))
            assertNull(body, readReleaseVersions(body))
    }

    @Test
    fun requiresTheMilestoneAndOffersTheNewestVersion() {
        val releases = ReleaseVersions("0.2.5", "0.2.4")
        assertEquals(AppUpdate(version = "0.2.5", required = "0.2.4", source = github), updateFor("0.2.1", releases, null, github))
        assertEquals(AppUpdate(version = "0.2.5", source = github), updateFor("0.2.4", releases, null, github))
        assertNull(updateFor("0.2.5", releases, null, github))
        assertNull(updateFor("0.2.1", null, null, github))
    }

    @Test
    fun playNeverBlocksAPhoneItHasNoUpdateFor() {
        val releases = ReleaseVersions("0.2.4", "0.2.4")
        assertNull(updateFor("0.2.3", releases, null, play))
        assertEquals(
            AppUpdate(UpdateStage.DOWNLOADING, required = "0.2.4", percent = 40, source = play),
            updateFor("0.2.3", releases, StoreUpdate(UpdateStage.DOWNLOADING, "12", 40), play),
        )
        assertNull(updateFor("0.2.3", null, StoreUpdate(UpdateStage.AVAILABLE, "12"), play)?.required)
    }

    @Test
    fun downloadProgressMovesInPlace() {
        val context = RuntimeEnvironment.getApplication() as Context
        val download = AppUpdate(UpdateStage.DOWNLOADING, percent = 10, source = play)
        val root = LinearLayout(context).apply { addView(context.updateCard(download, {}, {})) }
        assertTrue(context.showDownload(root, download.copy(percent = 60)))
        val texts = ArrayList<View>().also { root.findViewsWithText(it, "60", View.FIND_VIEWS_WITH_TEXT) }
        assertEquals(1, texts.size)
        assertFalse(context.showDownload(root, AppUpdate(UpdateStage.READY, source = play)))
        assertFalse(context.showDownload(LinearLayout(context), download))
    }
}
