package com.kyufie.phonefs.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.kyufie.phonefs.R
import com.kyufie.phonefs.providers.PhoneFsButtonService
import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions

/**
 * Android-side binding for a permission: knows how to check whether it is
 * currently granted and how to prompt the user to grant it.
 */
interface AppPermission {
    val permission: VfsPermission
    @get:StringRes
    val descriptionRes: Int
    fun isGranted(context: Context): Boolean
    fun request(activity: ComponentActivity)
}

/**
 * Permission backed by a system Settings intent (e.g. WRITE_SETTINGS, battery exemption).
 */
class SettingsIntentPermission(
    override val permission: VfsPermission,
    @param:StringRes override val descriptionRes: Int,
    private val checker: (Context) -> Boolean,
    private val intentFactory: (Context) -> Intent
) : AppPermission {
    override fun isGranted(context: Context): Boolean = checker(context)

    override fun request(activity: ComponentActivity) {
        activity.startActivity(intentFactory(activity))
    }
}

/**
 * Standard Android runtime permission requested via ActivityCompat.requestPermissions.
 */
class RuntimePermission(
    override val permission: VfsPermission,
    @param:StringRes override val descriptionRes: Int,
    private val manifestPermission: String,
    private val requestCode: Int,
    private val minSdk: Int? = null,
    private val alsoRequest: List<String> = emptyList()
) : AppPermission {
    override fun isGranted(context: Context): Boolean {
        if (minSdk != null && Build.VERSION.SDK_INT < minSdk) return true
        return ContextCompat.checkSelfPermission(context, manifestPermission) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun request(activity: ComponentActivity) {
        if (minSdk == null || Build.VERSION.SDK_INT >= minSdk) {
            val requested = (listOf(manifestPermission) + alsoRequest).toTypedArray()
            ActivityCompat.requestPermissions(activity, requested, requestCode)
        }
    }
}

/**
 * Central registry of opt-in Android permissions managed by phonefs.
 */
object AppPermissionRegistry {

    /** Request code for a location request that continues to "Allow all the time". */
    const val REQUEST_LOCATION_THEN_BACKGROUND = 107

    val WRITE_SETTINGS: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.WRITE_SETTINGS,
        descriptionRes = R.string.permission_write_settings,
        checker = { context -> Settings.System.canWrite(context) },
        intentFactory = { context ->
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = "package:${context.packageName}".toUri()
            }
        }
    )

    @SuppressLint("BatteryLife")
    val IGNORE_BATTERY_OPTIMIZATIONS: AppPermission = SettingsIntentPermission(
        permission = VfsPermission(
            id = "ignore_battery_optimizations",
            description = "Allow the SSH server to keep running in the background."
        ),
        descriptionRes = R.string.permission_ignore_battery_optimizations,
        checker = { context ->
            val pm = context.getSystemService(PowerManager::class.java)
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        },
        intentFactory = { context ->
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = "package:${context.packageName}".toUri()
            }
        }
    )

    val DRAW_OVERLAYS: AppPermission = SettingsIntentPermission(
        permission = VfsPermission(
            id = "system_alert_window",
            description = "Appear on top, to restore certain features after a boot start."
        ),
        descriptionRes = R.string.permission_draw_overlays,
        checker = { context -> Settings.canDrawOverlays(context) },
        intentFactory = { context ->
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = "package:${context.packageName}".toUri()
            }
        }
    )

    @SuppressLint("InlinedApi")
    val POST_NOTIFICATIONS: AppPermission = RuntimePermission(
        permission = VfsPermissions.POST_NOTIFICATIONS,
        descriptionRes = R.string.permission_post_notifications,
        manifestPermission = Manifest.permission.POST_NOTIFICATIONS,
        requestCode = 100,
        minSdk = Build.VERSION_CODES.TIRAMISU
    )

    val NOTIFICATION_LISTENER: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.NOTIFICATION_LISTENER,
        descriptionRes = R.string.permission_notification_listener,
        checker = { context ->
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        },
        intentFactory = {
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        }
    )

    val ACCESSIBILITY: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.ACCESSIBILITY,
        descriptionRes = R.string.permission_accessibility,
        checker = { context ->
            val service = ComponentName(context, PhoneFsButtonService::class.java)
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }
        },
        intentFactory = { Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
    )

    val ACCESS_FINE_LOCATION: AppPermission = RuntimePermission(
        permission = VfsPermissions.ACCESS_FINE_LOCATION,
        descriptionRes = R.string.permission_location,
        manifestPermission = Manifest.permission.ACCESS_FINE_LOCATION,
        requestCode = 101,
        // Android 12+ expects approximate location in the same request as precise.
        alsoRequest = listOf(Manifest.permission.ACCESS_COARSE_LOCATION)
    )

    /** Android only grants this after the foreground location permission. */
    @SuppressLint("InlinedApi")
    val ACCESS_BACKGROUND_LOCATION: AppPermission = object : AppPermission {
        private val runtime = RuntimePermission(
            permission = VfsPermission(
                id = "access_background_location",
                description = "Read location-dependent state after a boot start."
            ),
            descriptionRes = R.string.permission_background_location,
            manifestPermission = Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            requestCode = 106,
            minSdk = Build.VERSION_CODES.Q
        )
        override val permission = runtime.permission
        override val descriptionRes = runtime.descriptionRes

        override fun isGranted(context: Context): Boolean =
            ACCESS_FINE_LOCATION.isGranted(context) && runtime.isGranted(context)

        override fun request(activity: ComponentActivity) {
            val location = arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            when {
                // Android 10 can ask for everything in one dialog.
                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> ActivityCompat.requestPermissions(
                    activity,
                    location + Manifest.permission.ACCESS_BACKGROUND_LOCATION,
                    106
                )
                ACCESS_FINE_LOCATION.isGranted(activity) -> runtime.request(activity)
                else -> ActivityCompat.requestPermissions(
                    activity,
                    location,
                    REQUEST_LOCATION_THEN_BACKGROUND
                )
            }
        }
    }

    @SuppressLint("InlinedApi")
    val BLUETOOTH_CONNECT: AppPermission = RuntimePermission(
        permission = VfsPermissions.BLUETOOTH_CONNECT,
        descriptionRes = R.string.permission_bluetooth_connect,
        manifestPermission = Manifest.permission.BLUETOOTH_CONNECT,
        requestCode = 102,
        minSdk = Build.VERSION_CODES.S
    )

    @SuppressLint("InlinedApi")
    val BLUETOOTH_SCAN: AppPermission = RuntimePermission(
        permission = VfsPermissions.BLUETOOTH_SCAN,
        descriptionRes = R.string.permission_bluetooth_scan,
        manifestPermission = Manifest.permission.BLUETOOTH_SCAN,
        requestCode = 104,
        minSdk = Build.VERSION_CODES.S
    )

    val READ_PHONE_STATE: AppPermission = RuntimePermission(
        permission = VfsPermissions.READ_PHONE_STATE,
        descriptionRes = R.string.permission_read_phone_state,
        manifestPermission = Manifest.permission.READ_PHONE_STATE,
        requestCode = 103
    )

    val CAMERA: AppPermission = RuntimePermission(
        permission = VfsPermissions.CAMERA,
        descriptionRes = R.string.permission_camera,
        manifestPermission = Manifest.permission.CAMERA,
        requestCode = 105
    )

    val all: List<AppPermission> = listOf(
        WRITE_SETTINGS,
        IGNORE_BATTERY_OPTIMIZATIONS,
        DRAW_OVERLAYS,
        POST_NOTIFICATIONS,
        NOTIFICATION_LISTENER,
        ACCESSIBILITY,
        ACCESS_FINE_LOCATION,
        ACCESS_BACKGROUND_LOCATION,
        BLUETOOTH_CONNECT,
        BLUETOOTH_SCAN,
        READ_PHONE_STATE,
        CAMERA
    )

    private val byId: Map<String, AppPermission> = all.associateBy { it.permission.id }

    /**
     * Returns a [PermissionChecker] backed by Android runtime/settings state.
     * Unregistered permissions fail closed (return false).
     */
    fun checker(context: Context): PermissionChecker {
        val appContext = context.applicationContext
        return PermissionChecker { vfsPermission ->
            byId[vfsPermission.id]?.isGranted(appContext) ?: false
        }
    }
}
