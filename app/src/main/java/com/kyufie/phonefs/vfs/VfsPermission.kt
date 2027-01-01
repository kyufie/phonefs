package com.kyufie.phonefs.vfs

enum class VfsOperation {
    READ,
    WRITE,
    WATCH,
    ACTION
}

data class VfsPermission(
    val id: String,
    val description: String
)

fun interface PermissionChecker {
    fun isGranted(permission: VfsPermission): Boolean
}

object VfsPermissions {
    val CAMERA = VfsPermission(
        id = "camera",
        description = "Access cameras, capture photos, and control camera flash"
    )
    val WRITE_SETTINGS = VfsPermission(
        id = "write_settings",
        description = "Modify system settings"
    )
    val ACCESS_FINE_LOCATION = VfsPermission(
        id = "access_fine_location",
        description = "Access precise location in the background"
    )
    val BLUETOOTH_CONNECT = VfsPermission(
        id = "bluetooth_connect",
        description = "Connect and read paired Bluetooth devices"
    )
    val BLUETOOTH_SCAN = VfsPermission(
        id = "bluetooth_scan",
        description = "Read Bluetooth adapter scan mode"
    )
    val READ_PHONE_STATE = VfsPermission(
        id = "read_phone_state",
        description = "Read cellular network and call state"
    )
    val NOTIFICATION_LISTENER = VfsPermission(
        id = "notification_listener",
        description = "Read and dismiss device notifications"
    )
    val ACCESSIBILITY = VfsPermission(
        id = "accessibility",
        description = "Detect and intercept hardware button presses"
    )
    val POST_NOTIFICATIONS = VfsPermission(
        id = "post_notifications",
        description = "Post notifications"
    )
    val ACTIVITY_RECOGNITION = VfsPermission(
        id = "activity_recognition",
        description = "Detect physical movements"
    )
    val ACCESS_NOTIFICATION_POLICY = VfsPermission(
        id = "access_notification_policy",
        description = "Change ringer mode and Do Not Disturb policy"
    )
    val SYSTEM_ALERT_WINDOW = VfsPermission(
        id = "system_alert_window",
        description = "Appear on top of other apps and launch activities from the background"
    )
    val USAGE_ACCESS = VfsPermission(
        id = "usage_access",
        description = "See which app is in the foreground"
    )
    val MANAGE_EXTERNAL_STORAGE = VfsPermission(
        id = "manage_external_storage",
        description = "Read and share local files with other apps"
    )
}
