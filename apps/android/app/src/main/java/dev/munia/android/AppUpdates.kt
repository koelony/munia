package dev.munia.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Finds out whether a newer Munia is available. Main thread only. Production builds read the
 * supported versions from [BuildConfig.UPDATE_URL], and Google Play builds also ask Play. With no
 * answer there is no update, so being offline never stops anyone.
 */
internal object AppUpdates {
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val LATER_MS = 24 * 60 * 60 * 1000L
    private const val MAX_BYTES = 4096
    private const val PREFS = "app_updates"

    private val main = Handler(Looper.getMainLooper())
    private val observers = LinkedHashSet<(AppUpdate?) -> Unit>()
    private var store: StoreUpdates? = null
    private var offered: StoreUpdate? = null
    private var releases: ReleaseVersions? = null
    private var checkedAt: Long? = null
    private var reading = false
    private var readyPutOff = false

    private val enabled get() = BuildConfig.UPDATE_URL.isNotEmpty()

    var current: AppUpdate? = null
        private set

    fun observe(observer: (AppUpdate?) -> Unit) {
        if (!enabled) return
        observers.add(observer)
        observer(current)
    }

    fun stopObserving(observer: (AppUpdate?) -> Unit) {
        observers.remove(observer)
    }

    /** Checks again, at most every six hours unless Munia was just [opened]. */
    fun refresh(context: Context, opened: Boolean = false) {
        if (!enabled) return
        val app = context.applicationContext
        val stale = checkedAt?.let { SystemClock.elapsedRealtime() - it > CHECK_INTERVAL_MS } != false
        if (opened || stale) (store ?: StoreUpdates(app) { offer ->
            if (offer != offered) {
                offered = offer
                publish(app)
            }
        }.also { store = it }).check()
        if (!stale || reading) return
        reading = true
        thread(name = "Munia update check") {
            val read = runCatching(::readReleases)
            main.post {
                reading = false
                read.onSuccess {
                    checkedAt = SystemClock.elapsedRealtime()
                    releases = it
                    MuniaLog.i("Update check latest=${it?.latest} required=${it?.required}")
                    publish(app)
                }.onFailure { MuniaLog.i("Update check failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    /** The button on the card and the full page. */
    fun act(activity: Activity) {
        val update = current ?: return
        when {
            update.source == Distribution.GHOS -> runCatching {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DOWNLOAD_PAGE + update.version)))
            }.onFailure { MuniaLog.i("Download page did not open: ${it.javaClass.simpleName}") }
            update.stage == UpdateStage.READY -> store?.install()
            else -> store?.start(activity)
        }
    }

    /** Hides the card for a day, or a downloaded update until Munia starts again. */
    fun later(context: Context) {
        val update = current ?: return
        if (update.stage == UpdateStage.READY) readyPutOff = true
        else context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("later", key(update)).putLong("later_at", System.currentTimeMillis()).apply()
        publish(context)
    }

    private fun key(update: AppUpdate) = update.version ?: offered?.key

    private fun putOff(context: Context, update: AppUpdate): Boolean = when {
        update.required != null -> false
        update.stage == UpdateStage.READY -> readyPutOff
        update.stage == UpdateStage.DOWNLOADING -> false
        else -> context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).run {
            getString("later", null) == key(update) && System.currentTimeMillis() - getLong("later_at", 0) in 0..LATER_MS
        }
    }

    private fun publish(context: Context) {
        val next = updateFor(BuildConfig.VERSION_NAME, releases, offered)?.takeUnless { putOff(context, it) }
        if (next == current) return
        if (next?.stage != current?.stage || next?.required != current?.required)
            MuniaLog.i("Update stage=${next?.stage} required=${next?.required != null}")
        current = next
        observers.toList().forEach { it(next) }
    }

    private fun readReleases(): ReleaseVersions? {
        val connection = URL(BuildConfig.UPDATE_URL).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            // The default names the phone's model.
            connection.setRequestProperty("User-Agent", "Munia")
            check(connection.responseCode == 200) { "status" }
            val body = connection.inputStream.use { it.readNBytes(MAX_BYTES) }
            return readReleaseVersions(body.toString(Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    private const val DOWNLOAD_PAGE = "https://github.com/koelony/munia/releases/tag/android-v"
}
