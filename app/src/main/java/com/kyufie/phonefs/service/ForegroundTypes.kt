package com.kyufie.phonefs.service

import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.os.Build

/**
 * Chooses the foreground service types to request. Returns null to call
 * startForeground without a type argument.
 *
 * A start from boot can't include the camera, and can include location only with
 * "Allow all the time".
 */
// Each FOREGROUND_SERVICE_TYPE_* constant is guarded by `sdk` (Build.VERSION.SDK_INT in production,
// parameterized for JVM unit tests).
@SuppressLint("InlinedApi")
internal fun foregroundServiceTypes(
    sdk: Int,
    hasLocation: Boolean,
    hasCamera: Boolean,
    fromBoot: Boolean,
    hasBackgroundLocation: Boolean = false
): Int? {
    var whileInUse = 0
    if (hasLocation && (!fromBoot || hasBackgroundLocation) && sdk >= Build.VERSION_CODES.Q) {
        whileInUse = whileInUse or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    }
    if (!fromBoot) {
        if (hasCamera && sdk >= Build.VERSION_CODES.R) {
            whileInUse = whileInUse or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
    }
    return when {
        sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or whileInUse
        whileInUse != 0 -> whileInUse
        // 0 is "no type"; omitting it would apply every type in the manifest.
        fromBoot && sdk >= Build.VERSION_CODES.Q -> 0
        else -> null
    }
}
