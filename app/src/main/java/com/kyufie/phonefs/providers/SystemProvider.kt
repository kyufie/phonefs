package com.kyufie.phonefs.providers

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.TimeZone

data class SystemBuildInfo(
    val model: String,
    val manufacturer: String,
    val brand: String,
    val device: String,
    val androidVersion: String,
    val sdkInt: Int
)

data class MemorySnapshot(
    val totalBytes: Long,
    val availableBytes: Long,
)

data class StorageSnapshot(
    val totalBytes: Long,
    val availableBytes: Long
)

data class TimezoneSnapshot(
    val id: String,
    val displayName: String
)

interface SystemInfoSource {
    fun buildInfo(): SystemBuildInfo
    fun uptimeSeconds(): Long
    fun memorySnapshot(): MemorySnapshot
    fun storageSnapshot(): StorageSnapshot
    fun timezoneSnapshot(): TimezoneSnapshot
    fun watchTimezone(onChanged: () -> Unit): () -> Unit
}

class AndroidSystemInfoSource(private val context: Context) : SystemInfoSource {

    private val activityManager: ActivityManager? by lazy {
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    }

    override fun buildInfo(): SystemBuildInfo = SystemBuildInfo(
        model = Build.MODEL,
        manufacturer = Build.MANUFACTURER,
        brand = Build.BRAND,
        device = Build.DEVICE,
        androidVersion = Build.VERSION.RELEASE,
        sdkInt = Build.VERSION.SDK_INT
    )

    override fun uptimeSeconds(): Long = SystemClock.elapsedRealtime() / 1000L

    override fun memorySnapshot(): MemorySnapshot {
        val manager = activityManager ?: return MemorySnapshot(totalBytes = 0L, availableBytes = 0L)
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return MemorySnapshot(
            totalBytes = info.totalMem,
            availableBytes = info.availMem
        )
    }

    override fun storageSnapshot(): StorageSnapshot {
        val stat = StatFs(Environment.getDataDirectory().path)
        return StorageSnapshot(
            totalBytes = stat.totalBytes,
            availableBytes = stat.availableBytes
        )
    }

    override fun timezoneSnapshot(): TimezoneSnapshot {
        val tz = TimeZone.getDefault()
        return TimezoneSnapshot(
            id = tz.id,
            displayName = tz.displayName
        )
    }

    override fun watchTimezone(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        return {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}

/**
 * Exposes static device metadata and polled system metrics under `/system`.
 */
class SystemProvider(
    private val source: SystemInfoSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidSystemInfoSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/system")

        registry.registerDirectory("/system/build")
        val build = source.buildInfo()
        registry.registerFile("/system/build/model", StaticFileNode.line(build.model, doc = "Device model name"))
        registry.registerFile("/system/build/manufacturer", StaticFileNode.line(build.manufacturer, doc = "Device manufacturer"))
        registry.registerFile("/system/build/brand", StaticFileNode.line(build.brand, doc = "Consumer-visible device brand"))
        registry.registerFile("/system/build/device", StaticFileNode.line(build.device, doc = "Industrial design / hardware device name"))
        registry.registerFile("/system/build/android_version", StaticFileNode.line(build.androidVersion, doc = "Android OS release version"))
        registry.registerFile("/system/build/sdk_int", StaticFileNode.int(build.sdkInt, doc = "Android API level"))

        registerPolled(
            registry,
            "/system/uptime",
            OutputFormats.LongInteger,
            "System uptime since boot including deep sleep",
            VfsUnit.SECONDS
        ) { source.uptimeSeconds() }

        registry.registerDirectory("/system/memory")
        registerPolled(
            registry,
            "/system/memory/total",
            OutputFormats.LongInteger,
            "Total device RAM",
            VfsUnit.BYTES
        ) { source.memorySnapshot().totalBytes }

        registerPolled(
            registry,
            "/system/memory/available",
            OutputFormats.LongInteger,
            "Available device RAM",
            VfsUnit.BYTES
        ) { source.memorySnapshot().availableBytes }

        registry.registerDirectory("/system/storage")
        registerPolled(
            registry,
            "/system/storage/total",
            OutputFormats.LongInteger,
            "Total internal data storage",
            VfsUnit.BYTES
        ) { source.storageSnapshot().totalBytes }

        registerPolled(
            registry,
            "/system/storage/free",
            OutputFormats.LongInteger,
            "Available internal data storage",
            VfsUnit.BYTES
        ) { source.storageSnapshot().availableBytes }

        registry.registerDirectory("/system/timezone")
        registerWatchableTimezone(
            registry,
            "/system/timezone/id",
            "IANA time zone ID (e.g. UTC, America/New_York)"
        ) { it.id }
        registerWatchableTimezone(
            registry,
            "/system/timezone/display_name",
            "Human-readable time zone display name"
        ) { it.displayName }
    }

    private fun <T> registerPolled(
        registry: VfsRegistry,
        path: String,
        format: OutputFormat<T>,
        doc: String,
        unit: VfsUnit? = null,
        reader: () -> T
    ) {
        val node = object : ReadableFileNode<T> {
            override val doc: String = doc
            override val unit: VfsUnit? = unit
            override val outputFormat: OutputFormat<T> = format

            override fun readValue(): T = reader()
        }
        registry.registerFile(path, node)
    }

    private fun registerWatchableTimezone(
        registry: VfsRegistry,
        path: String,
        doc: String,
        reader: (TimezoneSnapshot) -> String
    ) {
        val format = OutputFormats.Line()
        val readCurrent = { reader(source.timezoneSnapshot()) }
        val node = object : ReadableFileNode<String>, WatchableFileNode<String> {
            override val doc: String = doc
            override val outputFormat: TextOutputFormat<String> = format

            override fun readValue(): String = readCurrent()

            override fun subscribe(emit: (String) -> Unit): () -> Unit =
                subscribeStateChanges(readCurrent, format, source::watchTimezone, emit)
        }
        registry.registerFile(path, node)
    }
}
