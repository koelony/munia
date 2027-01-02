package dev.munia.android

import android.app.Activity
import android.content.Context
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.InstallState
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability

/** Updates Munia through Google Play while it stays open. Play calls back on the main thread. */
internal class StoreUpdates(
    context: Context,
    private val manager: AppUpdateManager = AppUpdateManagerFactory.create(context),
    private val changed: (StoreUpdate?) -> Unit,
) {
    private var key = ""
    private val listener = InstallStateUpdatedListener { state -> installing(state) }

    init {
        manager.registerListener(listener)
    }

    fun check() {
        manager.appUpdateInfo.addOnSuccessListener { changed(read(it)) }.addOnFailureListener {
            MuniaLog.i("Play update check failed: ${it.javaClass.simpleName}")
        }
    }

    /** Play accepts an AppUpdateInfo once, so each try asks for a new one. */
    fun start(activity: Activity) {
        manager.appUpdateInfo.addOnSuccessListener { info ->
            val offer = read(info)
            if (offer?.stage != UpdateStage.AVAILABLE || activity.isFinishing) return@addOnSuccessListener changed(offer)
            val type = if (info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE)) AppUpdateType.FLEXIBLE else AppUpdateType.IMMEDIATE
            manager.startUpdateFlow(info, activity, AppUpdateOptions.defaultOptions(type))
                .addOnSuccessListener { result ->
                    MuniaLog.i("Play update prompt result=$result")
                    when (result) {
                        Activity.RESULT_OK, Activity.RESULT_CANCELED -> check()
                        else -> changed(StoreUpdate(UpdateStage.FAILED, key))
                    }
                }
                .addOnFailureListener { failed(it) }
        }.addOnFailureListener { failed(it) }
    }

    /** Restarts Munia in the new version. */
    fun install() {
        manager.completeUpdate().addOnFailureListener { failed(it) }
    }

    private fun failed(error: Exception) {
        MuniaLog.i("Play update failed: ${error.javaClass.simpleName}")
        changed(StoreUpdate(UpdateStage.FAILED, key))
    }

    private fun read(info: AppUpdateInfo): StoreUpdate? {
        key = info.availableVersionCode().toString()
        return when (info.installStatus()) {
            InstallStatus.DOWNLOADED -> StoreUpdate(UpdateStage.READY, key)
            InstallStatus.PENDING, InstallStatus.DOWNLOADING ->
                StoreUpdate(UpdateStage.DOWNLOADING, key, percent(info.bytesDownloaded(), info.totalBytesToDownload()))
            else -> when (info.updateAvailability()) {
                UpdateAvailability.UPDATE_AVAILABLE, UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
                    StoreUpdate(UpdateStage.AVAILABLE, key)
                else -> null
            }
        }
    }

    private fun installing(state: InstallState) {
        when (state.installStatus()) {
            InstallStatus.PENDING, InstallStatus.DOWNLOADING -> changed(
                StoreUpdate(UpdateStage.DOWNLOADING, key, percent(state.bytesDownloaded(), state.totalBytesToDownload())),
            )
            InstallStatus.DOWNLOADED -> changed(StoreUpdate(UpdateStage.READY, key))
            InstallStatus.FAILED -> {
                MuniaLog.i("Play update install failed code=${state.installErrorCode()}")
                changed(StoreUpdate(UpdateStage.FAILED, key))
            }
            InstallStatus.CANCELED -> check()
            else -> Unit
        }
    }

    private fun percent(done: Long, total: Long) = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
}
