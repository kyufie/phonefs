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
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry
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
        registerStatic(registry, "/system/build/model", build.model, "Device model name")
        registerStatic(registry, "/system/build/manufacturer", build.manufacturer, "Device manufacturer")
        registerStatic(registry, "/system/build/brand", build.brand, "Consumer-visible device brand")
        registerStatic(registry, "/system/build/device", build.device, "Industrial design / hardware device name")
        registerStatic(registry, "/system/build/android_version", build.androidVersion, "Android OS release version")
        registerStatic(registry, "/system/build/sdk_int", build.sdkInt.toString(), "Android API level")

        registerPolled(
            registry,
            "/system/uptime",
            "System uptime since boot including deep sleep in seconds"
        ) { "${source.uptimeSeconds()}\n" }

        registry.registerDirectory("/system/memory")
        registerPolled(
            registry,
            "/system/memory/total",
            "Total device RAM in bytes"
        ) { "${source.memorySnapshot().totalBytes}\n" }

        registerPolled(
            registry,
            "/system/memory/available",
            "Available device RAM in bytes"
        ) { "${source.memorySnapshot().availableBytes}\n" }

        registry.registerDirectory("/system/storage")
        registerPolled(
            registry,
            "/system/storage/total",
            "Total internal data storage in bytes"
        ) { "${source.storageSnapshot().totalBytes}\n" }

        registerPolled(
            registry,
            "/system/storage/free",
            "Available internal data storage in bytes"
        ) { "${source.storageSnapshot().availableBytes}\n" }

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

    private fun registerStatic(registry: VfsRegistry, path: String, value: String, doc: String) {
        registry.registerFile(path, StaticFileNode("$value\n", doc = doc))
    }

    private fun registerPolled(
        registry: VfsRegistry,
        path: String,
        doc: String,
        reader: () -> String
    ) {
        val node = object : FileNode {
            override val doc: String = doc

            override fun read(): String = reader()
        }
        registry.registerFile(path, node)
    }

    private fun registerWatchableTimezone(
        registry: VfsRegistry,
        path: String,
        doc: String,
        reader: (TimezoneSnapshot) -> String
    ) {
        val readCurrent = { "${reader(source.timezoneSnapshot())}\n" }
        val node = object : FileNode {
            override val doc: String = doc

            override val capabilities: Set<VfsOperation> = setOf(VfsOperation.READ, VfsOperation.WATCH)

            override fun read(): String = readCurrent()

            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                val stateLock = Any()
                var lastEmitted: String? = null
                return synchronized(stateLock) {
                    val unsub = source.watchTimezone {
                        val toEmit = synchronized(stateLock) {
                            val current = readCurrent()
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
                    lastEmitted = readCurrent()
                    unsub
                }
            }
        }
        registry.registerFile(path, node)
    }
}
