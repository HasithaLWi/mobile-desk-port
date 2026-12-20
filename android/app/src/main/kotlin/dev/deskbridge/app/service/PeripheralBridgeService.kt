package dev.deskbridge.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.util.CrashLogStore

/**
 * Android 14-16 compliant Foreground Service hosting active peripheral streams.
 * Guards `startForeground` so OEM-specific restrictions report a readable error instead of crashing.
 */
class PeripheralBridgeService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            BridgeSessionManager.disconnect()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        val started = runCatching {
            ensureNotificationChannel()
            val stopIntent = Intent(this, PeripheralBridgeService::class.java).apply {
                action = ACTION_STOP
            }
            val stopPending = PendingIntent.getService(
                this,
                0,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("MobiDock Active")
                .setContentText("Connected to Windows PC")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .addAction(Notification.Action.Builder(null, "Disconnect", stopPending).build())
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        started.onFailure { err ->
            CrashLogStore.recordError("SessionService", "Background keepalive failed: ${err.message}", err)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MobiDock Session",
                NotificationManager.IMPORTANCE_LOW,
            )
            mgr.createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_STOP = "dev.deskbridge.app.ACTION_STOP"
        private const val CHANNEL_ID = "deskbridge_session"
        private const val NOTIFICATION_ID = 1001
    }
}
