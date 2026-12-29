package dev.munia.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Lightweight microphone foreground service started immediately before recording from
 * [MuniaFloatingService]. Capture only starts after Android allows foreground microphone access.
 * The service stops as soon as the recording ends or is cancelled.
 */
class FloatingMicForegroundService : Service() {
    private var activeRequest = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = intent?.getIntExtra(EXTRA_REQUEST, 0) ?: 0
        startup.onStartCommand(request, promote = {
            runCatching {
                ensureNotificationChannel()
                // Android needs this call even for a cancelled start or a permission revoked
                // after enqueueing it. If promotion is refused, never grant microphone access.
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
                canRecord()
            }.onFailure { error ->
                MuniaLog.i("FloatingMicFGS: startForeground failed (${error.javaClass.simpleName})")
            }.getOrDefault(false)
        }, stop = {
            stopSelf(startId)
        }, onActive = {
            activeRequest = request
            MuniaLog.i("FloatingMicFGS: foreground active (microphone)")
        })
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (activeRequest == 0) return
        ensureNotificationChannel()
        getSystemService(NotificationManager::class.java)?.let { manager ->
            if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        startup.destroyed(activeRequest)
        MuniaLog.i("FloatingMicFGS: stopped")
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.floating_mic_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.floating_mic_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_microphone)
            .setContentTitle(getString(R.string.floating_mic_notification_title))
            .setContentText(getString(R.string.floating_mic_notification_text))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingOpen)
            .build()
    }

    companion object {
        private const val EXTRA_REQUEST = "request"
        private const val CHANNEL_ID = "munia_floating_mic"
        private const val NOTIFICATION_ID = 4107
        private const val START_TIMEOUT_MS = 2_000L

        private val main = Handler(Looper.getMainLooper())
        private val startup = FloatingMicStartup()
        private val launcher = Executors.newSingleThreadExecutor()
        internal val running: Boolean get() = startup.running

        /**
         * Ensures the microphone foreground service is active before opening [Capture].
         * [onReady] is always invoked on the main thread with `true` once `startForeground`
         * has completed, or `false` if permission is missing or the system refused startup.
         */
        internal fun ensureStarted(context: Context, onStopped: () -> Unit, onReady: (Boolean) -> Unit) {
            if (!context.canRecord()) {
                MuniaLog.i("FloatingMicFGS: skipped start (RECORD_AUDIO not granted)")
                main.post { onReady(false) }
                return
            }
            lateinit var timeout: Runnable
            val request = startup.begin(onStopped) { ready ->
                main.removeCallbacks(timeout)
                onReady(ready)
            }
            if (request == null) {
                main.post { onReady(false) }
                return
            }
            timeout = Runnable { startup.timeout(request) }
            main.postDelayed(timeout, START_TIMEOUT_MS)
            val app = context.applicationContext
            launcher.execute {
                runCatching {
                    checkNotNull(app.startForegroundService(
                        Intent(app, FloatingMicForegroundService::class.java).putExtra(EXTRA_REQUEST, request),
                    ))
                }.onFailure {
                    MuniaLog.i("FloatingMicFGS: startForegroundService failed (${it.javaClass.simpleName})")
                    main.post { startup.launchFailed(request) }
                }
            }
        }

        internal fun stop() = startup.cancel()
    }
}

/** Main-thread state for one Android foreground start, including a cancelled start in flight. */
internal class FloatingMicStartup {
    private class Request(
        val id: Int,
        var onStopped: (() -> Unit)?,
        var onReady: ((Boolean) -> Unit)?,
        var stop: (() -> Unit)? = null,
    )

    private var nextId = 0
    private var current: Request? = null
    val running: Boolean get() = current?.stop != null

    fun begin(onStopped: () -> Unit, onReady: (Boolean) -> Unit): Int? {
        if (current != null) return null
        return (++nextId).also { current = Request(it, onStopped, onReady) }
    }

    fun onStartCommand(id: Int, promote: () -> Boolean, stop: () -> Unit, onActive: () -> Unit) {
        val promoted = promote()
        val request = current?.takeIf { it.id == id }
        val ready = request?.onReady
        if (request == null || !promoted || ready == null) {
            if (request != null) current = null
            stop()
            ready?.invoke(false)
            return
        }
        request.onReady = null
        request.stop = stop
        onActive()
        ready(true)
    }

    fun cancel() {
        val request = current ?: return
        val ready = request.onReady
        request.onReady = null
        request.onStopped = null
        // Only a service that has handled onStartCommand may stop. Keep the cancelled request
        // until then so a second tap cannot start another Android service request over it.
        request.stop?.let { stop ->
            current = null
            stop()
        }
        ready?.invoke(false)
    }

    fun timeout(id: Int) {
        if (current?.id == id && !running) cancel()
    }

    fun launchFailed(id: Int) {
        val request = current?.takeIf { it.id == id } ?: return
        current = null
        request.onReady?.invoke(false)
    }

    fun destroyed(id: Int) {
        val request = current?.takeIf { it.id == id } ?: return
        current = null
        request.onStopped?.invoke()
    }
}
