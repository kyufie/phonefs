package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class BatteryStatus(val wireName: String) {
    CHARGING("charging"),
    DISCHARGING("discharging"),
    FULL("full"),
    NOT_CHARGING("not_charging"),
    UNKNOWN("unknown")
}

enum class BatteryPlugged(val wireName: String) {
    AC("ac"),
    USB("usb"),
    WIRELESS("wireless"),
    DOCK("dock"),
    UNKNOWN("unknown")
}

enum class BatteryHealth(val wireName: String) {
    GOOD("good"),
    OVERHEAT("overheat"),
    DEAD("dead"),
    OVER_VOLTAGE("over_voltage"),
    UNSPECIFIED_FAILURE("unspecified_failure"),
    COLD("cold"),
    UNKNOWN("unknown")
}

internal interface BatterySource {
    fun stickyBatteryIntent(): Intent?
    fun registerBatteryChanged(onChanged: (Intent?) -> Unit): () -> Unit
    fun getIntProperty(property: Int): Int
    fun schedulePolling(intervalMillis: Long, task: () -> Unit): () -> Unit
}

private class AndroidBatterySource(private val context: Context) : BatterySource {

    private val batteryManager: BatteryManager? by lazy {
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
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
        return batteryManager?.getIntProperty(property) ?: Int.MIN_VALUE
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
            batteryNode(
                format = OutputFormats.Integer,
                unit = VfsUnit.PERCENT,
                doc = "Remaining battery charge",
                reader = ::readCapacity
            )
        )
        registry.registerFile(
            "/battery/status",
            batteryNode(
                format = STATUS_FORMAT,
                doc = "Charging status",
                reader = ::readStatus
            )
        )
        registry.registerFile(
            "/battery/plugged",
            batteryNode(
                format = PLUGGED_FORMAT,
                doc = "Connected power sources",
                reader = ::readPlugged
            )
        )
        registry.registerFile(
            "/battery/health",
            batteryNode(
                format = HEALTH_FORMAT,
                doc = "Battery health",
                reader = ::readHealth
            )
        )
        registry.registerFile(
            "/battery/present",
            batteryNode(
                format = OutputFormats.Bool,
                doc = "Whether a battery is present",
                reader = ::readPresent
            )
        )
        registry.registerFile(
            "/battery/temperature",
            batteryNode(
                format = OutputFormats.DoubleDecimal,
                unit = VfsUnit.CELSIUS,
                doc = "Battery temperature",
                reader = ::readTemperatureC
            )
        )
        registry.registerFile(
            "/battery/voltage",
            batteryNode(
                format = OutputFormats.Integer,
                unit = VfsUnit.MILLIVOLTS,
                doc = "Battery voltage",
                reader = ::readVoltageMv
            )
        )
        registry.registerFile(
            "/battery/technology",
            batteryNode(
                format = OutputFormats.Line(),
                watchable = false,
                doc = "Battery chemistry (e.g. Li-ion)",
                reader = ::readTechnology
            )
        )

        registerIntProperty(
            registry,
            "/battery/current_now",
            BatteryManager.BATTERY_PROPERTY_CURRENT_NOW,
            VfsUnit.MICROAMPERES,
            "Instantaneous battery current"
        )
        registerIntProperty(
            registry,
            "/battery/current_average",
            BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE,
            VfsUnit.MICROAMPERES,
            "Average battery current"
        )
        registerIntProperty(
            registry,
            "/battery/charge_counter",
            BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER,
            VfsUnit.MICROAMPERE_HOURS,
            "Remaining battery charge capacity"
        )
    }

    private fun registerIntProperty(
        registry: VfsRegistry,
        path: String,
        property: Int,
        unit: VfsUnit,
        doc: String
    ) {
        registry.registerFile(
            path,
            polledBatteryNode(
                format = OutputFormats.Integer,
                unit = unit,
                supported = { source.getIntProperty(property) != Int.MIN_VALUE },
                doc = doc
            ) {
                source.getIntProperty(property)
            }
        )
    }

    private fun <T> polledBatteryNode(
        format: TextOutputFormat<T>,
        unit: VfsUnit? = null,
        supported: () -> Boolean = { true },
        doc: String,
        reader: () -> T
    ): FileNode = object : ReadableFileNode<T>, WatchableFileNode<T> {
        override val doc: String = doc
        override val unit: VfsUnit? = unit
        override val outputFormat: TextOutputFormat<T> = format

        override fun isSupported(): Boolean = supported()

        override fun readValue(): T = reader()

        override fun subscribe(emit: (T) -> Unit): () -> Unit =
            subscribeStateChanges(
                read = reader,
                format = format,
                register = { onTick -> source.schedulePolling(POLL_INTERVAL_MS, onTick) },
                emit = emit
            )
    }

    private fun <T> batteryNode(
        format: TextOutputFormat<T>,
        unit: VfsUnit? = null,
        watchable: Boolean = true,
        supported: () -> Boolean = { true },
        doc: String,
        reader: (Intent?) -> T
    ): FileNode {
        if (!watchable) {
            return object : ReadableFileNode<T> {
                override val doc: String = doc
                override val unit: VfsUnit? = unit
                override val outputFormat: TextOutputFormat<T> = format
                override fun isSupported(): Boolean = supported()
                override fun readValue(): T = reader(source.stickyBatteryIntent())
            }
        }
        return object : ReadableFileNode<T>, WatchableFileNode<T> {
            override val doc: String = doc
            override val unit: VfsUnit? = unit
            override val outputFormat: TextOutputFormat<T> = format

            override fun isSupported(): Boolean = supported()

            override fun readValue(): T = reader(source.stickyBatteryIntent())

            override fun subscribe(emit: (T) -> Unit): () -> Unit {
                val stateLock = Any()
                var lastFormatted = format.format(readValue())
                return source.registerBatteryChanged { intent ->
                    val current = reader(intent)
                    val formatted = format.format(current)
                    val changed = synchronized(stateLock) {
                        if (formatted != lastFormatted) {
                            lastFormatted = formatted
                            true
                        } else {
                            false
                        }
                    }
                    if (changed) {
                        emit(current)
                    }
                }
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

    private fun readStatus(intent: Intent?): BatteryStatus {
        return when (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> BatteryStatus.CHARGING
            BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryStatus.DISCHARGING
            BatteryManager.BATTERY_STATUS_FULL -> BatteryStatus.FULL
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryStatus.NOT_CHARGING
            else -> BatteryStatus.UNKNOWN
        }
    }

    private fun readPlugged(intent: Intent?): List<BatteryPlugged> {
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        if (plugged == 0) return emptyList()
        val sources = buildList {
            if (plugged and BatteryManager.BATTERY_PLUGGED_AC != 0) add(BatteryPlugged.AC)
            if (plugged and BatteryManager.BATTERY_PLUGGED_USB != 0) add(BatteryPlugged.USB)
            if (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0) add(BatteryPlugged.WIRELESS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                plugged and BatteryManager.BATTERY_PLUGGED_DOCK != 0
            ) {
                add(BatteryPlugged.DOCK)
            }
        }
        return if (sources.isEmpty()) listOf(BatteryPlugged.UNKNOWN) else sources
    }

    private fun readHealth(intent: Intent?): BatteryHealth {
        return when (intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> BatteryHealth.GOOD
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryHealth.OVERHEAT
            BatteryManager.BATTERY_HEALTH_DEAD -> BatteryHealth.DEAD
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryHealth.OVER_VOLTAGE
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> BatteryHealth.UNSPECIFIED_FAILURE
            BatteryManager.BATTERY_HEALTH_COLD -> BatteryHealth.COLD
            else -> BatteryHealth.UNKNOWN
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

        private val STATUS_FORMAT = OutputFormats.enumChoice(BatteryStatus.entries) { it.wireName }
        private val PLUGGED_FORMAT = OutputFormats.Delimited(
            itemFormat = OutputFormats.enumChoice(BatteryPlugged.entries) { it.wireName },
            separator = ",",
            emptyToken = "none"
        )
        private val HEALTH_FORMAT = OutputFormats.enumChoice(BatteryHealth.entries) { it.wireName }
    }
}
