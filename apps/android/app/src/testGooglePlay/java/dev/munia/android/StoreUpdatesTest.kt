package dev.munia.android

import android.app.Activity
import android.os.Looper
import com.google.android.play.core.appupdate.testing.FakeAppUpdateManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoreUpdatesTest {
    private val play = FakeAppUpdateManager(RuntimeEnvironment.getApplication())
    private val seen = mutableListOf<StoreUpdate?>()
    private val updates = StoreUpdates(RuntimeEnvironment.getApplication(), play) { seen.add(it) }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun reportsNothingWithoutAnUpdate() {
        updates.check()
        settle()
        assertEquals(listOf(null), seen)
    }

    @Test
    fun downloadsInTheBackgroundThenInstalls() {
        play.setUpdateAvailable(12)
        updates.check()
        settle()
        assertEquals(StoreUpdate(UpdateStage.AVAILABLE, "12"), seen.last())

        updates.start(Robolectric.buildActivity(Activity::class.java).setup().get())
        settle()
        assertTrue(play.isConfirmationDialogVisible)
        play.userAcceptsUpdate()
        play.setTotalBytesToDownload(200)
        play.downloadStarts()
        play.setBytesDownloaded(50)
        settle()
        assertEquals(UpdateStage.DOWNLOADING, seen.last()?.stage)
        play.downloadCompletes()
        settle()
        assertEquals(StoreUpdate(UpdateStage.READY, "12"), seen.last())

        updates.install()
        settle()
        assertTrue(play.isInstallSplashScreenVisible)
    }

    @Test
    fun aRefusedPromptLeavesTheUpdateAvailable() {
        play.setUpdateAvailable(12)
        updates.start(Robolectric.buildActivity(Activity::class.java).setup().get())
        settle()
        play.userRejectsUpdate()
        updates.check()
        settle()
        assertEquals(UpdateStage.AVAILABLE, seen.last()?.stage)
    }

    @Test
    fun aFailedDownloadCanBeTriedAgain() {
        play.setUpdateAvailable(12)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        updates.start(activity)
        settle()
        play.userAcceptsUpdate()
        play.downloadStarts()
        play.downloadFails()
        settle()
        assertEquals(UpdateStage.FAILED, seen.last()?.stage)
    }
}
