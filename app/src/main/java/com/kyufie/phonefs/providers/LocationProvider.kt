package com.kyufie.phonefs.providers

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.UnsupportedWatchableNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

data class LocationSnapshot(
    val latitude: Double,
    val longitude: Double,
    val altitudeMeters: Double?,
    val accuracyMeters: Float?,
    val speedMetersPerSecond: Float?,
    val bearingDegrees: Float?,
    val provider: String,
    val timestampMs: Long,
    val mock: Boolean
)

interface LocationSource {
    fun isSupported(): Boolean
    fun availableProviders(): List<String>
    fun isLocationEnabled(): Boolean
    fun isProviderEnabled(provider: String): Boolean
    fun watchEnabledState(onChanged: () -> Unit): () -> Unit
    fun lastKnownFix(provider: String): LocationSnapshot?
    fun watchUpdates(provider: String, onChanged: () -> Unit): () -> Unit
    fun locate(provider: String, timeoutMs: Int): LocationSnapshot
}

class AndroidLocationSource(context: Context) : LocationSource {

    private val appContext = context.applicationContext

    private val locationManager: LocationManager? by lazy {
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    }

    private val locationHandler: Handler by lazy {
        val thread = HandlerThread("phonefs-location-thread").apply { start() }
        Handler(thread.looper)
    }

    private val locationExecutor: Executor by lazy {
        Executor { command -> locationHandler.post(command) }
    }

    private val latestFixes = ConcurrentHashMap<String, LocationSnapshot>()
    private val updateLock = Any()
    private val providerListeners = ConcurrentHashMap<String, CopyOnWriteArraySet<() -> Unit>>()
    private val activeAndroidListeners = ConcurrentHashMap<String, LocationListenerCompat>()

    override fun isSupported(): Boolean {
        return locationManager != null &&
            (appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION) ||
                availableProviders().isNotEmpty())
    }

    override fun availableProviders(): List<String> = providerMapping().keys.toList()

    override fun isLocationEnabled(): Boolean {
        val lm = locationManager ?: return false
        return try {
            LocationManagerCompat.isLocationEnabled(lm)
        } catch (_: Exception) {
            false
        }
    }

    override fun isProviderEnabled(provider: String): Boolean {
        val lm = locationManager ?: return false
        val rawProvider = resolveRawProvider(provider) ?: return false
        return try {
            lm.isProviderEnabled(rawProvider)
        } catch (_: Exception) {
            false
        }
    }

    override fun watchEnabledState(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val cleaned = AtomicBoolean(false)
        return {
            if (cleaned.compareAndSet(false, true)) {
                try {
                    appContext.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // Already unregistered.
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun lastKnownFix(provider: String): LocationSnapshot? {
        val lm = locationManager ?: return null
        val rawProvider = resolveRawProvider(provider) ?: return null
        val osFix = try {
            lm.getLastKnownLocation(rawProvider)?.let { toSnapshot(it, provider) }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        val cached = latestFixes[provider]
        return when {
            cached == null -> osFix
            osFix == null -> cached
            cached.timestampMs >= osFix.timestampMs -> cached
            else -> osFix
        }
    }

    @SuppressLint("MissingPermission")
    override fun watchUpdates(provider: String, onChanged: () -> Unit): () -> Unit {
        val lm = locationManager ?: return {}
        val rawProvider = resolveRawProvider(provider) ?: return {}

        val listeners = providerListeners.getOrPut(provider) { CopyOnWriteArraySet() }
        synchronized(updateLock) {
            listeners.add(onChanged)
            if (!activeAndroidListeners.containsKey(provider)) {
                val androidListener = LocationListenerCompat { location ->
                    recordFix(provider, toSnapshot(location, provider))
                }
                val request = LocationRequestCompat.Builder(WATCH_INTERVAL_MS)
                    .setMinUpdateDistanceMeters(0f)
                    .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
                    .build()
                try {
                    LocationManagerCompat.requestLocationUpdates(
                        lm,
                        rawProvider,
                        request,
                        androidListener,
                        locationHandler.looper
                    )
                    activeAndroidListeners[provider] = androidListener
                } catch (e: SecurityException) {
                    listeners.remove(onChanged)
                    throw ProviderException.FailureException(
                        "Location permission denied for '$provider'",
                        e
                    )
                } catch (e: IllegalArgumentException) {
                    listeners.remove(onChanged)
                    throw ProviderException.FailureException(
                        "Location provider '$provider' is unavailable",
                        e
                    )
                }
            }
        }

        val cleaned = AtomicBoolean(false)
        return {
            if (cleaned.compareAndSet(false, true)) {
                synchronized(updateLock) {
                    listeners.remove(onChanged)
                    if (listeners.isEmpty()) {
                        activeAndroidListeners.remove(provider)?.let { active ->
                            try {
                                LocationManagerCompat.removeUpdates(lm, active)
                            } catch (_: SecurityException) {
                                // Best-effort cleanup if permission was revoked.
                            }
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun locate(provider: String, timeoutMs: Int): LocationSnapshot {
        val lm = locationManager ?: throw ProviderException.FailureException(
            "Location service unavailable",
            IllegalStateException("LocationManager is null")
        )
        val rawProvider = resolveRawProvider(provider) ?: throw ProviderException.FailureException(
            "Location provider '$provider' is not available",
            IllegalStateException("Unknown provider $provider")
        )
        if (!isLocationEnabled()) {
            throw ProviderException.FailureException(
                "System location is disabled",
                IllegalStateException("Location disabled")
            )
        }
        if (!isProviderEnabled(provider)) {
            throw ProviderException.FailureException(
                "Location provider '$provider' is disabled",
                IllegalStateException("Provider $provider disabled")
            )
        }

        val cancellationSignal = CancellationSignal()
        val future = CompletableFuture<Location?>()
        try {
            LocationManagerCompat.getCurrentLocation(
                lm,
                rawProvider,
                cancellationSignal,
                locationExecutor
            ) { location ->
                future.complete(location)
            }
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Location permission denied for '$provider'", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderException.FailureException("Location provider '$provider' is unavailable", e)
        }

        val location = try {
            future.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            cancellationSignal.cancel()
            throw ProviderException.FailureException(
                "Timed out after ${timeoutMs}ms waiting for location fix from '$provider'",
                e
            )
        } catch (e: InterruptedException) {
            cancellationSignal.cancel()
            Thread.currentThread().interrupt()
            throw e
        } catch (e: ExecutionException) {
            cancellationSignal.cancel()
            val cause = e.cause ?: e
            throw ProviderException.FailureException(
                cause.message ?: "Failed to acquire location fix from '$provider'",
                cause
            )
        }

        if (location == null) {
            throw ProviderException.FailureException(
                "Location provider '$provider' returned no fix",
                IllegalStateException("No fix")
            )
        }

        val snapshot = toSnapshot(location, provider)
        recordFix(provider, snapshot)
        return snapshot
    }

    private fun recordFix(provider: String, snapshot: LocationSnapshot) {
        latestFixes.compute(provider) { _, existing ->
            if (existing == null || snapshot.timestampMs >= existing.timestampMs) snapshot else existing
        }
        providerListeners[provider]?.forEach { listener ->
            try {
                listener()
            } catch (_: Throwable) {
                // Keep delivering updates to remaining watchers.
            }
        }
    }

    private fun toSnapshot(location: Location, fallbackProvider: String): LocationSnapshot {
        return LocationSnapshot(
            latitude = location.latitude,
            longitude = location.longitude,
            altitudeMeters = if (location.hasAltitude()) location.altitude else null,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
            speedMetersPerSecond = if (location.hasSpeed()) location.speed else null,
            bearingDegrees = if (location.hasBearing()) location.bearing else null,
            provider = location.provider?.takeIf { it.isNotBlank() } ?: fallbackProvider,
            timestampMs = location.time,
            mock = LocationCompat.isMock(location)
        )
    }

    private fun resolveRawProvider(vfsProvider: String): String? =
        providerMapping()[vfsProvider]

    private fun providerMapping(): Map<String, String> {
        val lm = locationManager ?: return emptyMap()
        val rawProviders = try {
            lm.allProviders
        } catch (_: SecurityException) {
            emptyList()
        }
        val mapped = linkedMapOf<String, String>()
        for (raw in rawProviders) {
            val normalized = normalizeProviderName(raw) ?: continue
            if (normalized !in mapped) {
                mapped[normalized] = raw
            }
        }
        return mapped
    }

    private fun normalizeProviderName(raw: String): String? {
        val sanitized = raw.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return sanitized.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val WATCH_INTERVAL_MS = 1000L
    }
}

/**
 * Exposes device location state, provider fixes, and single-shot fix acquisition under `/location`.
 */
class LocationProvider(
    private val source: LocationSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidLocationSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/location")

        registry.registerFile(
            "/location/present",
            StaticFileNode.bool(
                value = source.isSupported(),
                doc = "Whether device supports location"
            )
        )

        registry.registerFile(
            "/location/enabled",
            enabledNode(
                doc = "Whether system location is enabled",
                supported = source::isSupported,
                reader = source::isLocationEnabled
            )
        )

        val available = source.availableProviders()
        val defaultProvider = selectDefaultProvider(available)
        registerProviderDirectory(
            registry = registry,
            basePath = "/location/default",
            provider = defaultProvider,
            isDefault = true
        )

        val registered = LinkedHashSet<String>().apply {
            addAll(STANDARD_PROVIDERS)
            addAll(available)
        }
        for (provider in registered) {
            registerProviderDirectory(
                registry = registry,
                basePath = "/location/$provider",
                provider = provider.takeIf { it in available },
                isDefault = false
            )
        }
    }

    private fun selectDefaultProvider(available: List<String>): String? {
        if (!source.isSupported() || available.isEmpty()) return null
        return STANDARD_PROVIDERS.firstOrNull { it in available } ?: available.firstOrNull()
    }

    private fun registerProviderDirectory(
        registry: VfsRegistry,
        basePath: String,
        provider: String?,
        isDefault: Boolean
    ) {
        registry.registerDirectory(basePath)
        val presentDoc = if (isDefault) {
            "Whether any location provider is present"
        } else {
            "Whether the ${basePath.substringAfterLast('/')} location provider is present"
        }
        registry.registerFile(
            "$basePath/present",
            StaticFileNode.bool(
                value = provider != null,
                doc = presentDoc
            )
        )

        val enabledDoc = if (isDefault) {
            "Whether the default location provider is enabled"
        } else {
            "Whether the ${basePath.substringAfterLast('/')} location provider is enabled"
        }
        registry.registerFile(
            "$basePath/enabled",
            if (provider != null) {
                enabledNode(
                    doc = enabledDoc,
                    supported = source::isSupported,
                    reader = { source.isProviderEnabled(provider) }
                )
            } else {
                UnsupportedWatchableNode(
                    outputFormat = OutputFormats.Bool,
                    doc = enabledDoc
                )
            }
        )

        registerFixNode(
            registry = registry,
            path = "$basePath/fix",
            provider = provider,
            doc = "Atomic snapshot of the latest cached fix",
            format = OPTIONAL_FIX_FORMAT,
            unit = null
        ) { it }

        registerFixNode(
            registry = registry,
            path = "$basePath/latitude",
            provider = provider,
            doc = "Cached fix latitude ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_DOUBLE,
            unit = VfsUnit.DEGREES
        ) { it?.latitude }

        registerFixNode(
            registry = registry,
            path = "$basePath/longitude",
            provider = provider,
            doc = "Cached fix longitude ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_DOUBLE,
            unit = VfsUnit.DEGREES
        ) { it?.longitude }

        registerFixNode(
            registry = registry,
            path = "$basePath/altitude",
            provider = provider,
            doc = "Cached fix altitude above WGS84 ellipsoid ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_DOUBLE,
            unit = VfsUnit.METERS
        ) { it?.altitudeMeters }

        registerFixNode(
            registry = registry,
            path = "$basePath/accuracy",
            provider = provider,
            doc = "Cached fix horizontal accuracy ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_FLOAT,
            unit = VfsUnit.METERS
        ) { it?.accuracyMeters }

        registerFixNode(
            registry = registry,
            path = "$basePath/speed",
            provider = provider,
            doc = "Cached fix ground speed ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_FLOAT,
            unit = VfsUnit.METERS_PER_SECOND
        ) { it?.speedMetersPerSecond }

        registerFixNode(
            registry = registry,
            path = "$basePath/bearing",
            provider = provider,
            doc = "Cached fix bearing east of true north ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_FLOAT,
            unit = VfsUnit.DEGREES
        ) { it?.bearingDegrees }

        registerFixNode(
            registry = registry,
            path = "$basePath/provider",
            provider = provider,
            doc = "Provider of the cached fix ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_LINE,
            unit = null
        ) { it?.provider }

        registerFixNode(
            registry = registry,
            path = "$basePath/timestamp",
            provider = provider,
            doc = "UTC epoch timestamp of the cached fix ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_LONG,
            unit = VfsUnit.MILLISECONDS
        ) { it?.timestampMs }

        registerFixNode(
            registry = registry,
            path = "$basePath/mock",
            provider = provider,
            doc = "Whether cached fix is from a mock provider ($NON_ATOMIC_NOTE)",
            format = OPTIONAL_BOOL,
            unit = null
        ) { it?.mock }

        registry.registerFile("$basePath/locate", LocateActionNode(provider))
    }

    private fun enabledNode(
        doc: String,
        supported: () -> Boolean,
        reader: () -> Boolean
    ): FileNode = object : ReadableFileNode<Boolean>, WatchableFileNode<Boolean> {
        override val doc: String = doc
        override val outputFormat: TextOutputFormat<Boolean> = OutputFormats.Bool

        override fun isSupported(): Boolean = supported()

        override fun readValue(): Boolean = reader()

        override fun subscribe(emit: (Boolean) -> Unit): () -> Unit =
            subscribeStateChanges(reader, OutputFormats.Bool, source::watchEnabledState, emit)
    }

    private fun <T> registerFixNode(
        registry: VfsRegistry,
        path: String,
        provider: String?,
        doc: String,
        format: TextOutputFormat<T>,
        unit: VfsUnit?,
        extract: (LocationSnapshot?) -> T
    ) {
        val node: FileNode = if (provider != null) {
            val readCurrent = { extract(source.lastKnownFix(provider)) }
            object : ReadableFileNode<T>, WatchableFileNode<T> {
                override val doc: String = doc
                override val unit: VfsUnit? = unit
                override val outputFormat: TextOutputFormat<T> = format

                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
                    LOCATION_PERMS

                override fun readValue(): T = readCurrent()

                override fun subscribe(emit: (T) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = readCurrent,
                        format = format,
                        register = { onChanged -> source.watchUpdates(provider, onChanged) },
                        emit = emit
                    )
            }
        } else {
            UnsupportedWatchableNode(
                outputFormat = format,
                doc = doc,
                unit = unit,
                permissions = LOCATION_PERMS
            )
        }
        registry.registerFile(path, node)
    }

    private inner class LocateActionNode(
        private val provider: String?
    ) : ActionFileNode {
        override val doc: String = "Acquire a fresh fix and update the cached snapshot"
        override val outputFormat = FIX_ROW_FORMAT
        override val actionArgs = LOCATE_ARGS

        override fun isSupported(): Boolean = provider != null

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = LOCATION_PERMS

        override fun action(args: ActionArgs): ActionOutput {
            val targetProvider = checkNotNull(provider) { "Unsupported location provider" }
            val timeoutMs = args.int("timeout_ms")
            val fix = source.locate(targetProvider, timeoutMs)
            return ActionOutput.Text(FIX_ROW_FORMAT.format(fix))
        }
    }

    private companion object {
        const val NON_ATOMIC_NOTE = "non-atomic"

        val STANDARD_PROVIDERS = listOf("fused", "gps", "network", "passive")
        val LOCATION_PERMS = setOf(VfsPermissions.ACCESS_FINE_LOCATION)

        val OPTIONAL_DOUBLE = OutputFormats.Optional(OutputFormats.DoubleDecimal, absentToken = "none")
        val OPTIONAL_FLOAT = OutputFormats.Optional(OutputFormats.FloatDecimal, absentToken = "none")
        val OPTIONAL_LONG = OutputFormats.Optional(OutputFormats.LongInteger, absentToken = "none")
        val OPTIONAL_BOOL = OutputFormats.Optional(OutputFormats.Bool, absentToken = "none")
        val OPTIONAL_LINE = OutputFormats.Optional(OutputFormats.Line(), absentToken = "none")

        val FIX_ROW_FORMAT: TextOutputFormat<LocationSnapshot> = OutputFormats.Row(
            listOf(
                OutputFormats.field("lat", OutputFormats.DoubleDecimal) { it.latitude },
                OutputFormats.field("lon", OutputFormats.DoubleDecimal) { it.longitude },
                OutputFormats.field("alt", OPTIONAL_DOUBLE) { it.altitudeMeters },
                OutputFormats.field("acc", OPTIONAL_FLOAT) { it.accuracyMeters },
                OutputFormats.field("speed", OPTIONAL_FLOAT) { it.speedMetersPerSecond },
                OutputFormats.field("bearing", OPTIONAL_FLOAT) { it.bearingDegrees },
                OutputFormats.field("provider", OutputFormats.Line()) { it.provider },
                OutputFormats.field("timestamp", OutputFormats.LongInteger) { it.timestampMs },
                OutputFormats.field("mock", OutputFormats.Bool) { it.mock }
            )
        )
        val OPTIONAL_FIX_FORMAT: TextOutputFormat<LocationSnapshot?> =
            OutputFormats.Optional(FIX_ROW_FORMAT, absentToken = "none")

        val LOCATE_ARGS = listOf(
            ActionArg(
                name = "timeout_ms",
                type = ArgType.Integer(min = 100, max = 60000),
                default = "15000",
                doc = "Maximum time to wait for a fix",
                unit = VfsUnit.MILLISECONDS
            )
        )
    }
}
