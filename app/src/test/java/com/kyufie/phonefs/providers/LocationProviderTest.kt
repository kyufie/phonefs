package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocationProviderTest {

    private class FakeLocationSource(
        var supported: Boolean = true,
        var providers: List<String> = listOf("fused", "gps", "network", "passive"),
        var locationEnabled: Boolean = true,
        val providerEnabled: MutableMap<String, Boolean> = mutableMapOf(
            "fused" to true,
            "gps" to true,
            "network" to true,
            "passive" to true
        ),
        val fixes: MutableMap<String, LocationSnapshot?> = mutableMapOf()
    ) : LocationSource {

        private val enabledListeners = CopyOnWriteArrayList<() -> Unit>()
        private val updateListeners = mutableMapOf<String, CopyOnWriteArrayList<() -> Unit>>()
        val activeWatchCounts = mutableMapOf<String, AtomicInteger>()
        var lastLocateCall: Pair<String, Int>? = null
        var locateResult: ((String, Int) -> LocationSnapshot)? = null

        override fun isSupported(): Boolean = supported

        override fun availableProviders(): List<String> = if (supported) providers else emptyList()

        override fun isLocationEnabled(): Boolean = locationEnabled

        override fun isProviderEnabled(provider: String): Boolean =
            providerEnabled[provider] ?: false

        override fun watchEnabledState(onChanged: () -> Unit): () -> Unit {
            enabledListeners.add(onChanged)
            return { enabledListeners.remove(onChanged) }
        }

        override fun lastKnownFix(provider: String): LocationSnapshot? = fixes[provider]

        override fun watchUpdates(provider: String, onChanged: () -> Unit): () -> Unit {
            val list = updateListeners.getOrPut(provider) { CopyOnWriteArrayList() }
            list.add(onChanged)
            activeWatchCounts.getOrPut(provider) { AtomicInteger(0) }.incrementAndGet()
            return {
                if (list.remove(onChanged)) {
                    activeWatchCounts[provider]?.decrementAndGet()
                }
            }
        }

        override fun locate(provider: String, timeoutMs: Int): LocationSnapshot {
            lastLocateCall = provider to timeoutMs
            val fix = locateResult?.invoke(provider, timeoutMs)
                ?: LocationSnapshot(
                    latitude = 37.4219983,
                    longitude = -122.084,
                    altitudeMeters = 10.5,
                    accuracyMeters = 4.2f,
                    speedMetersPerSecond = 1.5f,
                    bearingDegrees = 90.0f,
                    provider = provider,
                    timestampMs = 1700000000000L,
                    mock = false
                )
            fixes[provider] = fix
            notifyUpdate(provider)
            return fix
        }

        fun notifyEnabledChanged() {
            enabledListeners.forEach { it() }
        }

        fun notifyUpdate(provider: String) {
            updateListeners[provider]?.forEach { it() }
        }
    }

    @Test
    fun `registers root, default, standard providers, and extra providers`() {
        val source = FakeLocationSource(
            providers = listOf("gps", "network", "custom_gnss")
        )
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        assertEquals(
            setOf("present", "enabled", "default", "fused", "gps", "network", "passive", "custom_gnss", "README"),
            vfs.list("/location").map { it.name }.toSet()
        )
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/enabled"))

        // default selects gps because fused is absent
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/default/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/fused/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/gps/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/network/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/passive/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/custom_gnss/present"))

        source.fixes["gps"] = LocationSnapshot(
            latitude = 12.34,
            longitude = 56.78,
            altitudeMeters = null,
            accuracyMeters = 5.0f,
            speedMetersPerSecond = null,
            bearingDegrees = null,
            provider = "gps",
            timestampMs = 1700000000123L,
            mock = true
        )
        assertEquals(
            VfsOutput.Text("12.34\t56.78\tnone\t5.0\tnone\tnone\tgps\t1700000000123\ttrue\n"),
            vfs.read("/location/default/fix")
        )
    }

    @Test
    fun `cold cache returns none across fix and split nodes without starting updates`() {
        val source = FakeLocationSource()
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        val nodes = listOf(
            "fix", "latitude", "longitude", "altitude", "accuracy",
            "speed", "bearing", "provider", "timestamp", "mock"
        )
        for (node in nodes) {
            assertEquals(VfsOutput.Text("none\n"), vfs.read("/location/default/$node"))
        }
        assertEquals(0, source.activeWatchCounts["fused"]?.get() ?: 0)

        source.fixes["fused"] = LocationSnapshot(
            latitude = 1.25,
            longitude = -2.5,
            altitudeMeters = 100.0,
            accuracyMeters = 3.5f,
            speedMetersPerSecond = 0.0f,
            bearingDegrees = 180.0f,
            provider = "fused",
            timestampMs = 999L,
            mock = false
        )
        assertEquals(VfsOutput.Text("1.25\n"), vfs.read("/location/default/latitude"))
        assertEquals(VfsOutput.Text("-2.5\n"), vfs.read("/location/default/longitude"))
        assertEquals(VfsOutput.Text("100.0\n"), vfs.read("/location/default/altitude"))
        assertEquals(VfsOutput.Text("3.5\n"), vfs.read("/location/default/accuracy"))
        assertEquals(VfsOutput.Text("0.0\n"), vfs.read("/location/default/speed"))
        assertEquals(VfsOutput.Text("180.0\n"), vfs.read("/location/default/bearing"))
        assertEquals(VfsOutput.Text("fused\n"), vfs.read("/location/default/provider"))
        assertEquals(VfsOutput.Text("999\n"), vfs.read("/location/default/timestamp"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/default/mock"))
    }

    @Test
    fun `unsupported device and absent provider preserve capabilities and reject operations`() {
        val source = FakeLocationSource(supported = false, providers = emptyList())
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/default/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/location/gps/present"))

        val defaultEntries = vfs.list("/location/default").associateBy { it.name }
        assertFalse(defaultEntries.getValue("enabled").supported)
        assertEquals(setOf(VfsOperation.READ, VfsOperation.WATCH), defaultEntries.getValue("enabled").capabilities)
        assertFalse(defaultEntries.getValue("fix").supported)
        assertEquals(setOf(VfsOperation.READ, VfsOperation.WATCH), defaultEntries.getValue("fix").capabilities)
        assertFalse(defaultEntries.getValue("locate").supported)
        assertEquals(setOf(VfsOperation.ACTION), defaultEntries.getValue("locate").capabilities)

        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/location/enabled") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/location/default/enabled") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/location/default/fix") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.watch("/location/gps/latitude", onValue = {}) {} }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.action("/location/default/locate") }
    }

    @Test
    fun `location permission gates fixes and locate but not present or enabled`() {
        val source = FakeLocationSource()
        val vfs = VirtualFileSystem(
            drivers = listOf(LocationProvider(source)),
            permissionChecker = { perm -> perm != VfsPermissions.ACCESS_FINE_LOCATION }
        )

        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/enabled"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/default/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/location/default/enabled"))

        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/location/default/fix") }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/location/gps/latitude") }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.watch("/location/default/fix", onValue = {}) {} }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.action("/location/default/locate") }
    }

    @Test
    fun `watch streams enabled changes and location updates and cleans up`() {
        val source = FakeLocationSource(providers = listOf("gps"))
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        val enabledEvents = mutableListOf<String>()
        val enabledReady = CountDownLatch(1)
        val enabledFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                "/location/enabled",
                durationMillis = 300L,
                onValue = { enabledEvents.add(it) },
                registerCancel = { enabledReady.countDown() }
            )
        }
        assertTrue(enabledReady.await(2, TimeUnit.SECONDS))
        Thread.sleep(40)
        source.locationEnabled = false
        source.notifyEnabledChanged()
        source.notifyEnabledChanged()
        assertEquals(WatchStopReason.DURATION_ELAPSED, enabledFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("false\n"), enabledEvents)

        val fixEvents = mutableListOf<String>()
        val fixFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                "/location/default/fix",
                once = true,
                onValue = { fixEvents.add(it) },
                registerCancel = {}
            )
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while ((source.activeWatchCounts["gps"]?.get() ?: 0) == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(1, source.activeWatchCounts["gps"]?.get())

        source.fixes["gps"] = LocationSnapshot(
            latitude = 48.8566,
            longitude = 2.3522,
            altitudeMeters = 35.0,
            accuracyMeters = 8.0f,
            speedMetersPerSecond = null,
            bearingDegrees = null,
            provider = "gps",
            timestampMs = 1700000000500L,
            mock = false
        )
        source.notifyUpdate("gps")

        assertEquals(WatchStopReason.COMPLETED, fixFuture.get(2, TimeUnit.SECONDS))
        assertEquals(
            listOf("48.8566\t2.3522\t35.0\t8.0\tnone\tnone\tgps\t1700000000500\tfalse\n"),
            fixEvents
        )
        assertEquals(0, source.activeWatchCounts["gps"]?.get())
    }

    @Test
    fun `locate action validates arguments, caches fix, and propagates failures`() {
        val source = FakeLocationSource(providers = listOf("fused", "gps"))
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        val defaultOut = vfs.action("/location/default/locate") as ActionOutput.Text
        assertEquals("fused" to 15000, source.lastLocateCall)
        assertEquals(
            "37.4219983\t-122.084\t10.5\t4.2\t1.5\t90.0\tfused\t1700000000000\tfalse\n",
            defaultOut.text
        )
        assertEquals(VfsOutput.Text(defaultOut.text), vfs.read("/location/default/fix"))
        assertEquals(VfsOutput.Text("37.4219983\n"), vfs.read("/location/fused/latitude"))

        vfs.action("/location/gps/locate", rawArgs = listOf("timeout_ms=2500"))
        assertEquals("gps" to 2500, source.lastLocateCall)

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/location/gps/locate", rawArgs = listOf("timeout_ms=50"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/location/gps/locate", rawArgs = listOf("timeout_ms=60001"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/location/gps/locate", rawArgs = listOf("provider=network"))
        }

        source.locateResult = { _, _ ->
            throw ProviderException.FailureException("System location is disabled", IllegalStateException("off"))
        }
        val failure = assertThrows(ProviderException.FailureException::class.java) {
            vfs.action("/location/gps/locate")
        }
        assertTrue(failure.message.contains("/location/gps/locate"))
        assertTrue(failure.message.contains("System location is disabled"))
    }

    @Test
    fun `readme documents permissions, units, actions, and atomicity notes`() {
        val source = FakeLocationSource()
        val vfs = VirtualFileSystem(listOf(LocationProvider(source)))

        val rootReadme = (vfs.read("/location/README") as VfsOutput.Text).text
        assertTrue(rootReadme.contains("present  r---"))
        assertTrue(rootReadme.contains("enabled  r-o-"))

        val defaultReadme = (vfs.read("/location/default/README") as VfsOutput.Text).text
        assertTrue(defaultReadme.contains("Atomic snapshot of the latest cached fix"))
        assertTrue(defaultReadme.contains("Cached fix latitude (non-atomic)"))
        assertTrue(defaultReadme.contains("[1] access_fine_location"))
        assertTrue(defaultReadme.contains("[deg]"))
        assertTrue(defaultReadme.contains("[m]"))
        assertTrue(defaultReadme.contains("[m/s]"))
        assertTrue(defaultReadme.contains("[ms]"))
        assertTrue(defaultReadme.contains("timeout_ms  int(100..60000) [ms]  default=15000"))
    }
}
