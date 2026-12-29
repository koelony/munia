package dev.munia.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/** User-started connected-device service for the selected speech host. */
internal class CloudStayConnectedService : Service() {
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var foreground = false
    private var connectedHost: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == DISCONNECT) {
            disable(this)
            return START_NOT_STICKY
        }
        val selected = selectedAccountRelay(this)
        if (!enabled(this) || selected == null || !RelayNative.available || !canNotify(this)) {
            disable(this)
            return START_NOT_STICKY
        }
        val notification = notification(selected, connected = false)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            disable(this)
            return START_NOT_STICKY
        }
        foreground = true
        running = true
        CloudInput.setPersistent(this) { current ->
            connectedHost = current?.hostEndpointId
            val host = selectedAccountRelay(this)
            if (!enabled(this) || host == null || !canNotify(this)) {
                disable(this)
            } else if (foreground) {
                notifications.notify(NOTIFICATION_ID, notification(host, connected = current?.hostEndpointId == host.hostEndpointId))
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!foreground || !canNotify(this)) return
        val host = selectedAccountRelay(this) ?: return
        notifications.notify(NOTIFICATION_ID, notification(host, connected = connectedHost == host.hostEndpointId))
    }

    override fun onDestroy() {
        if (foreground) {
            foreground = false
            running = false
            CloudInput.setPersistent(this, null)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        super.onDestroy()
    }

    private fun notification(device: RelayDevice, connected: Boolean): Notification {
        val home = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE)
        val title = if (connected) R.string.cloud_notification_connected else R.string.cloud_notification_connecting
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cloud)
            .setContentTitle(getString(title, device.title))
            .setContentIntent(home)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.cloud_disconnect), stop).build())
            .build()
    }

    companion object {
        internal const val KEY = "stay-connected"
        private const val CHANNEL = "koel-cloud-connection"
        private const val NOTIFICATION_ID = 840
        private const val DISCONNECT = "dev.munia.android.CLOUD_DISCONNECT"
        private var running = false

        fun enabled(context: Context): Boolean =
            accountPreferences(context).getBoolean(KEY, false)

        fun canNotify(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.cloud_notification_channel), NotificationManager.IMPORTANCE_LOW))
            return manager.areNotificationsEnabled() &&
                manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        fun resumeIfEnabled(activity: Activity) {
            if (enabled(activity) && !running && !enable(activity)) disable(activity)
        }

        fun enable(activity: Activity): Boolean {
            if (!RelayNative.available || selectedAccountRelay(activity) == null || !canNotify(activity))
                return false
            accountPreferences(activity).edit().putBoolean(KEY, true).apply()
            try {
                activity.startForegroundService(Intent(activity, CloudStayConnectedService::class.java))
            } catch (_: IllegalStateException) {
                accountPreferences(activity).edit().remove(KEY).apply()
                return false
            } catch (_: SecurityException) {
                accountPreferences(activity).edit().remove(KEY).apply()
                return false
            }
            return true
        }

        fun disable(context: Context) {
            accountPreferences(context).edit().remove(KEY).apply()
            // Only the notification stops; the Koel Cloud session itself stays open while a host is selected.
            CloudInput.setPersistent(context, null)
            context.stopService(Intent(context, CloudStayConnectedService::class.java))
        }
    }
}
