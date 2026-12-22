package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal interface BatterySource {
    fun stickyBatteryIntent(): Intent?
    fun registerBatteryChanged(onChanged: (Intent?) -> Unit): () -> Unit
    fun getIntProperty(property: Int): Int
    fun schedulePolling(intervalMillis: Long, task: () -> Unit): () -> Unit
}

private class AndroidBatterySource(private val context: Context) : BatterySource {

    private val batteryManager: BatteryManager by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }

    override fun stickyBatteryIntent(): Intent? {
        return context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    override fun registerBatteryChanged(onChanged: (Intent?) -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged(intent)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        return {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    override fun getIntProperty(property: Int): Int {
        return batteryManager.getIntProperty(property)
    }

    override fun schedulePolling(intervalMillis: Long, task: () -> Unit): () -> Unit {
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "phonefs-battery-poll").apply { isDaemon = true }
        }
        val future = executor.scheduleWithFixedDelay(
            {
                try {
                    task()
                } catch (_: Throwable) {
                    // Keep polling if a single read throws transiently.
                }
            },
            intervalMillis,
            intervalMillis,
            TimeUnit.MILLISECONDS
        )
        return {
            future.cancel(false)
            executor.shutdownNow()
        }
    }
}

class BatteryProvider internal constructor(
    private val source: BatterySource
) : VfsDriver {

    constructor(context: Context) : this(AndroidBatterySource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerFile(
            "/battery/capacity",
            batteryNode(doc = "Remaining battery capacity (0-100%)") { intent -> "${readCapacity(intent)}\n" }
        )
        registry.registerFile(
            "/battery/status",
            batteryNode(doc = "Charging status (charging, discharging, full, not_charging, unknown)") { intent ->
                "${readStatus(intent)}\n"
            }
        )
        registry.registerFile(
            "/battery/plugged",
            batteryNode(doc = "Power source (none, ac, usb, wireless, dock)") { intent -> "${readPlugged(intent)}\n" }
        )
        registry.registerFile(
            "/battery/health",
            batteryNode(doc = "Battery health (good, overheat, dead, over_voltage, cold, unknown)") { intent ->
                "${readHealth(intent)}\n"
            }
        )
        registry.registerFile(
            "/battery/present",
            batteryNode(doc = "Whether a battery is present (true/false)") { intent -> "${readPresent(intent)}\n" }
        )
        registry.registerFile(
            "/battery/temperature",
            batteryNode(doc = "Battery temperature in degrees Celsius") { intent -> "${readTemperatureC(intent)}\n" }
        )
        registry.registerFile(
            "/battery/voltage",
            batteryNode(doc = "Battery voltage in millivolts (mV)") { intent -> "${readVoltageMv(intent)}\n" }
        )
        registry.registerFile(
            "/battery/technology",
            batteryNode(watchable = false, doc = "Battery chemistry (e.g. Li-ion)") { intent ->
                "${readTechnology(intent)}\n"
            }
        )

        registerIntProperty(
            registry,
            "/battery/current_now",
            BatteryManager.BATTERY_PROPERTY_CURRENT_NOW,
            "Instantaneous battery current in microamperes (uA)"
        )
        registerIntProperty(
            registry,
            "/battery/current_average",
            BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE,
            "Average battery current in microamperes (uA)"
        )
        registerIntProperty(
            registry,
            "/battery/charge_counter",
            BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER,
            "Remaining battery charge in microampere-hours (uAh)"
        )
    }

    private fun registerIntProperty(
        registry: VfsRegistry,
        path: String,
        property: Int,
        doc: String
    ) {
        registry.registerFile(
            path,
            polledBatteryNode(
                supported = { source.getIntProperty(property) != Int.MIN_VALUE },
                doc = doc
            ) {
                "${source.getIntProperty(property)}\n"
            }
        )
    }

    private fun polledBatteryNode(
        supported: () -> Boolean = { true },
        doc: String,
        reader: () -> String
    ): FileNode = object : FileNode {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> = setOf(VfsOperation.READ, VfsOperation.WATCH)

        override fun isSupported(): Boolean = supported()

        override fun read(): String = reader()

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var lastEmitted = reader()
            return source.schedulePolling(POLL_INTERVAL_MS) {
                val toEmit = synchronized(stateLock) {
                    val current = reader()
                    if (current != lastEmitted) {
                        lastEmitted = current
                        current
                    } else {
                        null
                    }
                }
                if (toEmit != null) {
                    emit(toEmit)
                }
            }
        }
    }

    private fun batteryNode(
        watchable: Boolean = true,
        supported: () -> Boolean = { true },
        doc: String,
        reader: (Intent?) -> String
    ): FileNode = object : FileNode {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> = if (watchable) {
            setOf(VfsOperation.READ, VfsOperation.WATCH)
        } else {
            setOf(VfsOperation.READ)
        }

        override fun isSupported(): Boolean = supported()

        override fun read(): String = reader(source.stickyBatteryIntent())

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var lastEmitted: String? = null
            return synchronized(stateLock) {
                val unregister = source.registerBatteryChanged { intent ->
                    val toEmit = synchronized(stateLock) {
                        val current = reader(intent)
                        if (lastEmitted != null && current != lastEmitted) {
                            lastEmitted = current
                            current
                        } else {
                            null
                        }
                    }
                    if (toEmit != null) {
                        emit(toEmit)
                    }
                }
                lastEmitted = reader(source.stickyBatteryIntent())
                unregister
            }
        }
    }

    private fun readCapacity(intent: Intent?): Int {
        val prop = source.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (prop in 0..100) {
            return prop
        }
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else 0
    }

    private fun readStatus(intent: Intent?): String {
        return when (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> "unknown"
        }
    }

    private fun readPlugged(intent: Intent?): String {
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        if (plugged == 0) return "none"
        val sources = buildList {
            if (plugged and BatteryManager.BATTERY_PLUGGED_AC != 0) add("ac")
            if (plugged and BatteryManager.BATTERY_PLUGGED_USB != 0) add("usb")
            if (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0) add("wireless")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                plugged and BatteryManager.BATTERY_PLUGGED_DOCK != 0
            ) {
                add("dock")
            }
        }
        return if (sources.isEmpty()) "unknown" else sources.joinToString(",")
    }

    private fun readHealth(intent: Intent?): String {
        return when (intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "unspecified_failure"
            BatteryManager.BATTERY_HEALTH_COLD -> "cold"
            else -> "unknown"
        }
    }

    private fun readPresent(intent: Intent?): Boolean {
        return intent?.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false) ?: false
    }

    private fun readTemperatureC(intent: Intent?): Double {
        val tenthsC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        return tenthsC / 10.0
    }

    private fun readVoltageMv(intent: Intent?): Int {
        return intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
    }

    private fun readTechnology(intent: Intent?): String {
        return intent?.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY)?.takeIf { it.isNotBlank() } ?: "unknown"
    }

    companion object {
        internal const val POLL_INTERVAL_MS = 1000L
    }
}
