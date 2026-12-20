package dev.munia.android

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal fun initializeDevHooks(context: Context) {
    val version = BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")"
    Diagnostics.initialize(context.applicationContext, version)
}

internal fun initializeNativeLog() {
    runCatching { DiagnosticsBridge.registerNativeLog() }
}

internal fun captureDevLog(message: String) {
    Diagnostics.append(message)
}

internal fun addDevSettings(activity: Activity, page: LinearLayout, replayOnboarding: () -> Unit) = with(activity) {
    page.gap(25)
    page.addView(displayLabel(getString(R.string.diagnostics_title), 21f).apply { isAccessibilityHeading = true })
    page.gap(10)
    page.addView(label(getString(R.string.diagnostics_description), 14f, brand.soft))
    page.gap(8)
    page.addView(row().apply {
        addView(button(getString(R.string.diagnostics_share), Emphasis.SECONDARY) { Diagnostics.share(activity) },
            LinearLayout.LayoutParams(0, -2, 1f))
        addView(button(getString(R.string.diagnostics_clear), Emphasis.SECONDARY) { Diagnostics.clear(activity) },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
    })
    if (BuildConfig.CLOUD_INTEGRATION) {
        page.gap(8)
        page.addView(button(getString(R.string.diagnostics_onboarding_replay), Emphasis.SECONDARY, onClick = replayOnboarding),
            LinearLayout.LayoutParams(-1, -2))
    }
}

// Dedicated provider keeps the manifest and only the share snapshot in this build's grant scope.
class DiagnosticsFileProvider : FileProvider()

internal object DiagnosticsBridge {
    @JvmStatic external fun registerNativeLog()

    @JvmStatic fun nativeLog(message: String) = MuniaLog.i(message)
}

private object Diagnostics {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicInteger()
    private var store: DiagnosticsStore? = null // Worker only.

    fun initialize(app: Context, version: String) {
        worker.execute {
            store = DiagnosticsStore(File(app.filesDir, DIAGNOSTICS_DIRECTORY), version).also {
                runCatching { it.pruneExpired() }
            }
        }
    }

    fun append(message: String) {
        val timestamp = System.currentTimeMillis()
        if (pending.incrementAndGet() > 256) {
            pending.decrementAndGet()
            return
        }
        worker.execute {
            try {
                runCatching { store?.append(timestamp, message) }
            } finally {
                pending.decrementAndGet()
            }
        }
    }

    fun share(activity: Activity) {
        worker.execute {
            val result = runCatching { store?.snapshot() }
            main.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                result.fold({ file ->
                    if (file == null) toast(activity, R.string.diagnostics_empty) else {
                        runCatching {
                            val uri = FileProvider.getUriForFile(
                                activity, activity.packageName + ".diagnostics", file, "munia-diagnostics.log",
                            )
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                clipData = ClipData.newRawUri("Munia diagnostics", uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            activity.startActivity(Intent.createChooser(send, activity.getString(R.string.diagnostics_share)))
                        }.onFailure { toast(activity, R.string.diagnostics_failed) }
                    }
                }, { toast(activity, R.string.diagnostics_failed) })
            }
        }
    }

    fun clear(activity: Activity) {
        worker.execute {
            val result = runCatching { checkNotNull(store).clear() }
            main.post {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    toast(activity, if (result.isSuccess) R.string.diagnostics_cleared else R.string.diagnostics_failed)
                }
            }
        }
    }

    private fun toast(activity: Activity, message: Int) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
