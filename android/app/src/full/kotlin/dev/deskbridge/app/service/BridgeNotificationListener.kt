package dev.deskbridge.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.protocol.proto.NotificationAction

/**
 * Mirrors Android notifications to the paired Windows desktop and executes remote Dismiss actions
 * when the user grants Notification Access in system settings.
 */
class BridgeNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        RemoteControlBridge.notificationActionHandler = { action -> handleAction(action) }
    }

    override fun onListenerDisconnected() {
        RemoteControlBridge.notificationActionHandler = null
        super.onListenerDisconnected()
    }

    private fun handleAction(action: NotificationAction) {
        if (action.notification_id.isBlank()) return
        if (action.action_label.equals("dismiss", ignoreCase = true)) {
            runCatching { cancelNotification(action.notification_id) }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBar = sbn ?: return
        if (statusBar.packageName == packageName) return
        val extras = statusBar.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val actions = statusBar.notification.actions
            ?.mapNotNull { it.title?.toString() }
            ?: emptyList()
        val appName = runCatching {
            val info = packageManager.getApplicationInfo(statusBar.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(statusBar.packageName)

        BridgeSessionManager.sendNotification(
            notificationId = statusBar.key,
            packageName = statusBar.packageName,
            appName = appName,
            title = title,
            body = body,
            postedAtMs = statusBar.postTime,
            dismissed = false,
            actions = actions,
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val statusBar = sbn ?: return
        if (statusBar.packageName == packageName) return
        BridgeSessionManager.sendNotification(
            notificationId = statusBar.key,
            packageName = statusBar.packageName,
            appName = statusBar.packageName,
            title = "",
            body = "",
            postedAtMs = System.currentTimeMillis(),
            dismissed = true,
            actions = emptyList(),
        )
    }
}
