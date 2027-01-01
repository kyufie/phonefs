package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LaunchableApp(val packageName: String, val label: String)

enum class UsageEventType { RESUMED, PAUSED, STOPPED, DEVICE_RESET }

data class AppUsageEvent(
    val type: UsageEventType,
    val packageName: String,
    val className: String
)

interface AppSource {
    fun launch(packageName: String)
    fun launchableApps(): List<LaunchableApp>
    /** Activity usage events in chronological order within the wall-clock range. */
    fun usageEvents(beginMillis: Long, endMillis: Long): List<AppUsageEvent>
}

/**
 * Derives the foreground app by replaying usage events. Replaying an overlapping window again
 * yields the same result, so late events can be picked up by re-querying.
 */
class ForegroundTracker(
    private val source: AppSource,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Resumed activities, most recently resumed last. */
    private val resumed = LinkedHashSet<Pair<String, String>>()
    private var lastQueryEnd: Long? = null

    @Synchronized
    fun current(): String? {
        val end = clock()
        val begin = lastQueryEnd?.let { it - OVERLAP_MILLIS } ?: (end - LOOKBACK_MILLIS)
        for (event in source.usageEvents(begin, end)) {
            val activity = event.packageName to event.className
            when (event.type) {
                UsageEventType.RESUMED -> {
                    resumed.remove(activity)
                    resumed.add(activity)
                }
                UsageEventType.PAUSED, UsageEventType.STOPPED -> resumed.remove(activity)
                UsageEventType.DEVICE_RESET -> resumed.clear()
            }
        }
        lastQueryEnd = end
        return resumed.lastOrNull()?.first
    }

    private companion object {
        const val LOOKBACK_MILLIS = 24 * 60 * 60 * 1000L
        const val OVERLAP_MILLIS = 10_000L
    }
}

/** Calls [onTick] periodically until the returned callback is invoked. */
private fun pollEverySecond(onTick: () -> Unit): () -> Unit {
    val executor = Executors.newSingleThreadScheduledExecutor()
    // A thrown exception would silently cancel the schedule, so keep polling instead.
    executor.scheduleWithFixedDelay({ runCatching(onTick) }, 1, 1, TimeUnit.SECONDS)
    return { executor.shutdownNow() }
}

/**
 * Exposes app launching and inspection under `/app`.
 */
class AppProvider(
    private val source: AppSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ticker: (() -> Unit) -> () -> Unit = ::pollEverySecond
) : VfsDriver {

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/app")
        registry.registerFile("/app/launch", LaunchNode())
        registry.registerFile("/app/foreground", ForegroundNode())
        registry.registerFile("/app/launchable_packages", LaunchablePackagesNode())
    }

    private inner class LaunchNode : ActionFileNode {
        override val doc = "Launch an installed app's main activity by package name"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = listOf(PACKAGE_ARG)

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.SYSTEM_ALERT_WINDOW)

        override fun action(args: ActionArgs): ActionOutput {
            source.launch(args.string("package").trim())
            return ActionOutput.Ok
        }
    }

    private inner class ForegroundNode : ReadableFileNode<String?>, WatchableFileNode<String?> {
        override val doc = "Package of the most recently resumed app still in the foreground"
        override val outputFormat = OutputFormats.Optional(OutputFormats.Line(allowBlank = false))

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.USAGE_ACCESS)

        override fun readValue(): String? = ForegroundTracker(source, clock).current()

        override fun subscribe(emit: (String?) -> Unit): () -> Unit {
            val tracker = ForegroundTracker(source, clock)
            return subscribeStateChanges(tracker::current, outputFormat, ticker, emit)
        }
    }

    private inner class LaunchablePackagesNode : ReadableFileNode<List<LaunchableApp>> {
        override val doc = "Packages that can be launched, with their labels"
        override val outputFormat = OutputFormats.Lines(
            OutputFormats.Row(
                listOf(
                    OutputFormats.field<LaunchableApp, String>("package", OutputFormats.Line()) { it.packageName },
                    OutputFormats.field<LaunchableApp, String>("label", OutputFormats.EscapedLine) { it.label }
                )
            )
        )

        override fun readValue(): List<LaunchableApp> =
            source.launchableApps().distinctBy { it.packageName }.sortedBy { it.packageName }
    }

    private companion object {
        val PACKAGE_ARG =
            ActionArg("package", ArgType.Text(), required = true, doc = "Target application package name")
    }
}
