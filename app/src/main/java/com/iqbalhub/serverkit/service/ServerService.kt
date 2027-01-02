package com.iqbalhub.serverkit.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.net.wifi.WifiManager
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.iqbalhub.serverkit.MainActivity
import com.iqbalhub.serverkit.R

/**
 * Foreground service that keeps the process (and so the running servers) alive while the screen is
 * closed. It only shows a notification with a "Stop all" button; the servers live in ServerManager.
 */
class ServerService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** While other devices use this phone, keep it and Wi-Fi from sleeping with the screen off. */
    @Suppress("DEPRECATION")
    private fun keepAwake(on: Boolean) {
        if (on && wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "serverkit:servers")
                .apply { setReferenceCounted(false); acquire() }
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "serverkit:servers")
                .apply { setReferenceCounted(false); acquire() }
        } else if (!on) {
            wakeLock?.release()
            wifiLock?.release()
            wakeLock = null
            wifiLock = null
        }
    }

    override fun onDestroy() {
        keepAwake(false)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            onStopAll?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: getString(R.string.app_name)
        keepAwake(intent?.getBooleanExtra(EXTRA_AWAKE, false) == true)
        ensureChannel(this)
        try {
            val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(this, text), type)
        } catch (t: Throwable) {
            // Not allowed to run in the foreground right now.
            stopSelf()
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "servers"
        private const val NOTIFICATION_ID = 4201
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_AWAKE = "awake"
        private const val ACTION_STOP = "com.iqbalhub.serverkit.STOP_ALL"

        /** Wired up by ServerManager so the notification's Stop button can stop every server. */
        @Volatile var onStopAll: (() -> Unit)? = null

        fun update(context: Context, text: String, awake: Boolean) {
            val i = Intent(context, ServerService::class.java).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_AWAKE, awake)
            runCatching { ContextCompat.startForegroundService(context, i) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ServerService::class.java)) }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Running servers and scripts", NotificationManager.IMPORTANCE_LOW))
            }
        }

        private fun build(context: Context, text: String): Notification {
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags
            )
            val stop = PendingIntent.getService(
                context, 1, Intent(context, ServerService::class.java).setAction(ACTION_STOP), flags
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_server)
                .setContentTitle("Serverkit")
                .setContentText(text)
                .setContentIntent(open)
                .addAction(0, "Stop all", stop)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        }
    }
}
