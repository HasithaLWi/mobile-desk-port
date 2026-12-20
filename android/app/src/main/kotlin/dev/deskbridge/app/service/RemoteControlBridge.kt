package dev.deskbridge.app.service

import dev.deskbridge.protocol.proto.NotificationAction
import dev.deskbridge.protocol.proto.RemoteInputCommand

/**
 * Flavor-safe dispatch hooks connecting `BridgeSessionManager` (in `main`) to optional
 * `full`-edition services (`MobiDockControlService`, `BridgeNotificationListener`).
 */
object RemoteControlBridge {
    @Volatile
    var remoteInputHandler: ((RemoteInputCommand) -> Unit)? = null

    @Volatile
    var notificationActionHandler: ((NotificationAction) -> Unit)? = null

    val isScreenControlEnabled: Boolean
        get() = remoteInputHandler != null
}
