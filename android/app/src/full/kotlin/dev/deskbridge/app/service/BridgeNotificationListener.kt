package dev.deskbridge.app.service

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.deskbridge.app.net.BridgeSessionManager
import dev.deskbridge.app.util.CrashLogStore
import dev.deskbridge.protocol.proto.NotificationAction
import java.util.concurrent.ConcurrentHashMap

/**
 * Mirrors Android notifications to the paired Windows desktop and executes remote Dismiss
 * and inline Reply (`RemoteInput`) actions when Notification Access is enabled.
 */
class BridgeNotificationListener : NotificationListenerService() {
    private val replyActions = ConcurrentHashMap<String, Notification.Action>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        RemoteControlBridge.notificationActionHandler = { action -> handleAction(action) }
    }

    override fun onListenerDisconnected() {
        RemoteControlBridge.notificationActionHandler = null
        replyActions.clear()
        super.onListenerDisconnected()
    }

    private fun handleAction(action: NotificationAction) {
        val key = action.notification_id
        if (key.isBlank()) return
        if (action.action_label.equals("dismiss", ignoreCase = true)) {
            replyActions.remove(key)
            runCatching { cancelNotification(key) }
            return
        }
        if (action.action_label.equals("reply", ignoreCase = true) && action.reply_text.isNotBlank()) {
            val target = replyActions[key]
            val inputs = target?.remoteInputs
            if (target == null || inputs.isNullOrEmpty()) {
                CrashLogStore.recordError("Notifications", "No reply action available for notification.")
                return
            }
            runCatching {
                val results = Bundle()
                inputs.forEach { ri ->
                    results.putCharSequence(ri.resultKey, action.reply_text)
                }
                val intent = Intent()
                RemoteInput.addResultsToIntent(inputs, intent, results)
                target.actionIntent.send(this, 0, intent)
            }.onFailure { err ->
                CrashLogStore.recordError("Notifications", "Reply failed: ${err.message}", err)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBar = sbn ?: return
        if (statusBar.packageName == packageName) return
        val extras = statusBar.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val allActions = statusBar.notification.actions.orEmpty()
        val replyAction = allActions.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        if (replyAction != null) {
            replyActions[statusBar.key] = replyAction
        } else {
            replyActions.remove(statusBar.key)
        }
        val actions = allActions.mapNotNull { it.title?.toString() }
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
        replyActions.remove(statusBar.key)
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
