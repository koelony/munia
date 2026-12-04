package dev.munia.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * Lightweight microphone foreground service started immediately before recording from
 * [MuniaFloatingService] so audio capture from the accessibility overlay complies with
 * Android 14–17 (API 34+) microphone foreground-service rules, and stopped immediately when
 * recording ends or is cancelled.
 */
class FloatingMicForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canRecord()) {
            MuniaLog.i("FloatingMicFGS: RECORD_AUDIO missing; refusing foreground start")
            running = false
            notifyWaiters(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val started = runCatching {
            ensureNotificationChannel()
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        }.onFailure { error ->
            MuniaLog.i("FloatingMicFGS: startForeground failed (${error.javaClass.simpleName})")
        }.getOrDefault(false)

        if (!started) {
            running = false
            notifyWaiters(false)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        running = true
        MuniaLog.i("FloatingMicFGS: foreground active (microphone)")
        notifyWaiters(true)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        val release = onUnexpectedStop
        onUnexpectedStop = null
        release?.invoke()
        notifyWaiters(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        MuniaLog.i("FloatingMicFGS: stopped")
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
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
        private const val CHANNEL_ID = "munia_floating_mic"
        private const val NOTIFICATION_ID = 4107
        private const val START_TIMEOUT_MS = 2_000L

        private val main = Handler(Looper.getMainLooper())
        private val waiters = mutableListOf<(Boolean) -> Unit>()
        private var onUnexpectedStop: (() -> Unit)? = null
        private var timeoutRunnable: Runnable? = null

        @Volatile
        internal var running: Boolean = false
            private set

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
            onUnexpectedStop = onStopped
            if (running) {
                main.post { onReady(running) }
                return
            }
            val app = context.applicationContext
            main.post {
                if (running) {
                    onReady(true)
                    return@post
                }
                val wasEmpty = waiters.isEmpty()
                waiters += onReady
                if (!wasEmpty) return@post

                timeoutRunnable?.let(main::removeCallbacks)
                val timeout = Runnable {
                    timeoutRunnable = null
                    if (waiters.isNotEmpty() && !running) {
                        MuniaLog.i("FloatingMicFGS: start timed out")
                        notifyWaiters(false)
                    }
                }
                timeoutRunnable = timeout
                main.postDelayed(timeout, START_TIMEOUT_MS)

                val started = runCatching {
                    app.startForegroundService(Intent(app, FloatingMicForegroundService::class.java))
                    true
                }.onFailure { error ->
                    MuniaLog.i("FloatingMicFGS: startForegroundService failed (${error.javaClass.simpleName})")
                }.getOrDefault(false)

                if (!started) {
                    notifyWaiters(false)
                }
            }
        }

        /** Stops the foreground service immediately once recording finishes or cancels. */
        internal fun stop(context: Context) {
            val app = context.applicationContext
            onUnexpectedStop = null
            running = false
            main.post {
                notifyWaiters(false)
                runCatching {
                    app.stopService(Intent(app, FloatingMicForegroundService::class.java))
                }
            }
        }

        private fun notifyWaiters(started: Boolean) {
            main.post {
                timeoutRunnable?.let(main::removeCallbacks)
                timeoutRunnable = null
                if (waiters.isEmpty()) return@post
                val snapshot = waiters.toList()
                waiters.clear()
                snapshot.forEach { it(started) }
            }
        }
    }
}
