package com.kyufie.phonefs.permissions

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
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
    fun isGranted(context: Context): Boolean
    fun request(activity: ComponentActivity)
}

/**
 * Permission backed by a system Settings intent (e.g. WRITE_SETTINGS, battery exemption).
 */
class SettingsIntentPermission(
    override val permission: VfsPermission,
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
            description = "Disable battery optimizations"
        ),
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
        permission = VfsPermissions.SYSTEM_ALERT_WINDOW,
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
        manifestPermission = Manifest.permission.POST_NOTIFICATIONS,
        requestCode = 100,
        minSdk = Build.VERSION_CODES.TIRAMISU
    )

    val NOTIFICATION_LISTENER: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.NOTIFICATION_LISTENER,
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
        checker = { context ->
            val service = ComponentName(context, PhoneFsButtonService::class.java)
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty().split(':').any { ComponentName.unflattenFromString(it) == service }
        },
        intentFactory = { Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS) }
    )

    private val foregroundLocation = RuntimePermission(
        permission = VfsPermissions.ACCESS_FINE_LOCATION,
        manifestPermission = Manifest.permission.ACCESS_FINE_LOCATION,
        requestCode = 101,
        // Android 12+ expects approximate location in the same request as precise.
        alsoRequest = listOf(Manifest.permission.ACCESS_COARSE_LOCATION)
    )

    @SuppressLint("InlinedApi")
    private val backgroundLocation = RuntimePermission(
        permission = VfsPermissions.ACCESS_FINE_LOCATION,
        manifestPermission = Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        requestCode = 106,
        minSdk = Build.VERSION_CODES.Q
    )

    fun isForegroundLocationGranted(context: Context): Boolean =
        foregroundLocation.isGranted(context)

    /**
     * Unified location permission requiring both foreground (fine) and background ("Allow all the time")
     * location access on Android 10+.
     */
    @SuppressLint("InlinedApi")
    val ACCESS_FINE_LOCATION: AppPermission = object : AppPermission {
        override val permission = VfsPermissions.ACCESS_FINE_LOCATION

        override fun isGranted(context: Context): Boolean =
            foregroundLocation.isGranted(context) && backgroundLocation.isGranted(context)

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
                foregroundLocation.isGranted(activity) -> backgroundLocation.request(activity)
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
        manifestPermission = Manifest.permission.BLUETOOTH_CONNECT,
        requestCode = 102,
        minSdk = Build.VERSION_CODES.S
    )

    @SuppressLint("InlinedApi")
    val BLUETOOTH_SCAN: AppPermission = RuntimePermission(
        permission = VfsPermissions.BLUETOOTH_SCAN,
        manifestPermission = Manifest.permission.BLUETOOTH_SCAN,
        requestCode = 104,
        minSdk = Build.VERSION_CODES.S
    )

    val READ_PHONE_STATE: AppPermission = RuntimePermission(
        permission = VfsPermissions.READ_PHONE_STATE,
        manifestPermission = Manifest.permission.READ_PHONE_STATE,
        requestCode = 103
    )

    val CAMERA: AppPermission = RuntimePermission(
        permission = VfsPermissions.CAMERA,
        manifestPermission = Manifest.permission.CAMERA,
        requestCode = 105
    )

    @SuppressLint("InlinedApi")
    val ACTIVITY_RECOGNITION: AppPermission = RuntimePermission(
        permission = VfsPermissions.ACTIVITY_RECOGNITION,
        manifestPermission = Manifest.permission.ACTIVITY_RECOGNITION,
        requestCode = 108,
        minSdk = Build.VERSION_CODES.Q
    )

    val ACCESS_NOTIFICATION_POLICY: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.ACCESS_NOTIFICATION_POLICY,
        checker = { context ->
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.isNotificationPolicyAccessGranted == true
        },
        intentFactory = {
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
        }
    )

    private val legacyReadExternalStorage = RuntimePermission(
        permission = VfsPermissions.MANAGE_EXTERNAL_STORAGE,
        manifestPermission = Manifest.permission.READ_EXTERNAL_STORAGE,
        requestCode = 109
    )

    val MANAGE_EXTERNAL_STORAGE: AppPermission = object : AppPermission {
        override val permission = VfsPermissions.MANAGE_EXTERNAL_STORAGE

        override fun isGranted(context: Context): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                legacyReadExternalStorage.isGranted(context)
            }

        override fun request(activity: ComponentActivity) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = "package:${activity.packageName}".toUri()
                }
                activity.startActivity(intent)
            } else {
                legacyReadExternalStorage.request(activity)
            }
        }
    }

    val USAGE_ACCESS: AppPermission = SettingsIntentPermission(
        permission = VfsPermissions.USAGE_ACCESS,
        checker = { context -> hasUsageAccess(context) },
        intentFactory = { Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS) }
    )

    private fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
        }
        // MODE_DEFAULT defers to the manifest permission, which can be granted over adb.
        return if (mode == AppOpsManager.MODE_DEFAULT) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.PACKAGE_USAGE_STATS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            mode == AppOpsManager.MODE_ALLOWED
        }
    }

    val all: List<AppPermission> = listOf(
        WRITE_SETTINGS,
        IGNORE_BATTERY_OPTIMIZATIONS,
        DRAW_OVERLAYS,
        POST_NOTIFICATIONS,
        NOTIFICATION_LISTENER,
        ACCESSIBILITY,
        ACCESS_FINE_LOCATION,
        BLUETOOTH_CONNECT,
        BLUETOOTH_SCAN,
        READ_PHONE_STATE,
        CAMERA,
        ACTIVITY_RECOGNITION,
        ACCESS_NOTIFICATION_POLICY,
        MANAGE_EXTERNAL_STORAGE,
        USAGE_ACCESS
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
