package com.kyufie.phonefs.providers

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import com.kyufie.phonefs.vfs.ProviderException

class AndroidAppSource(private val context: Context) : AppSource {

    override fun launch(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw ProviderException.InvalidValueException(
                "No launchable activity found for package: $packageName"
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ProviderException.FailureException("Unable to launch package $packageName", e)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied launching $packageName: ${e.message}", e)
        }
    }

    override fun launchableApps(): List<LaunchableApp> {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities: List<ResolveInfo> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
        return activities.map {
            val application = it.activityInfo.applicationInfo
            LaunchableApp(
                packageName = it.activityInfo.packageName,
                label = application.loadLabel(packageManager).toString()
            )
        }
    }

    override fun usageEvents(beginMillis: Long, endMillis: Long): List<AppUsageEvent> {
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        // Null while the user is still locked after a reboot.
        val events = manager.queryEvents(beginMillis, endMillis) ?: return emptyList()
        val event = UsageEvents.Event()
        val result = mutableListOf<AppUsageEvent>()
        while (events.getNextEvent(event)) {
            val type = eventType(event.eventType) ?: continue
            result.add(AppUsageEvent(type, event.packageName.orEmpty(), event.className.orEmpty()))
        }
        return result
    }

    // These constants are inlined at compile time; older releases never report the newer ones.
    @Suppress("DEPRECATION", "InlinedApi")
    private fun eventType(raw: Int): UsageEventType? = when (raw) {
        // Same value as ACTIVITY_RESUMED and ACTIVITY_PAUSED on Android 10+.
        UsageEvents.Event.MOVE_TO_FOREGROUND -> UsageEventType.RESUMED
        UsageEvents.Event.MOVE_TO_BACKGROUND -> UsageEventType.PAUSED
        UsageEvents.Event.ACTIVITY_STOPPED -> UsageEventType.STOPPED
        UsageEvents.Event.DEVICE_SHUTDOWN,
        UsageEvents.Event.DEVICE_STARTUP -> UsageEventType.DEVICE_RESET
        else -> null
    }
}
