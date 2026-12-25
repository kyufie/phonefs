package com.kyufie.phonefs.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** "Start at boot" is stored as the enabled state of [BootReceiver]. */
object BootStartSetting {

    fun isEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(receiver(context)) ==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun setEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            receiver(context),
            if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP
        )
    }

    private fun receiver(context: Context) = ComponentName(context, BootReceiver::class.java)
}
