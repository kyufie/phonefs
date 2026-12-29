package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.NodeType
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SystemProviderTest {

    private class FakeSystemInfoSource : SystemInfoSource {
        var uptime = 1234L
        var memTotal = 8_000_000_000L
        var memAvail = 3_500_000_000L
        var storageTotal = 128_000_000_000L
        var storageFree = 64_000_000_000L
        var timezone = TimezoneSnapshot(
            id = "Asia/Bangkok",
            displayName = "Indochina Time"
        )
        private val timezoneListeners = CopyOnWriteArrayList<() -> Unit>()
        var unsubscribedCount = 0

        override fun buildInfo(): SystemBuildInfo = SystemBuildInfo(
            model = "Pixel 9",
            manufacturer = "Google",
            brand = "google",
            device = "tokay",
            androidVersion = "15",
            sdkInt = 35
        )

        override fun uptimeSeconds(): Long = uptime

        override fun memorySnapshot(): MemorySnapshot = MemorySnapshot(
            totalBytes = memTotal,
            availableBytes = memAvail
        )

        override fun storageSnapshot(): StorageSnapshot = StorageSnapshot(
            totalBytes = storageTotal,
            availableBytes = storageFree
        )

        override fun timezoneSnapshot(): TimezoneSnapshot = timezone

        override fun watchTimezone(onChanged: () -> Unit): () -> Unit {
            timezoneListeners.add(onChanged)
            return {
                if (timezoneListeners.remove(onChanged)) {
                    unsubscribedCount++
                }
            }
        }

        fun notifyTimezoneChanged() {
            timezoneListeners.forEach { it() }
        }

        fun activeTimezoneWatchers(): Int = timezoneListeners.size
    }

    @Test
    fun `exposes static build nodes and README under system build`() {
        val source = FakeSystemInfoSource()
        val vfs = VirtualFileSystem(listOf(SystemProvider(source)))

        val systemEntries = vfs.list("/system").map { it.name }
        assertTrue("build" in systemEntries)

        val buildEntries = vfs.list("/system/build").map { it.name }
        assertEquals(
            listOf("README", "android_version", "brand", "device", "manufacturer", "model", "sdk_int"),
            buildEntries
        )
        assertEquals(VfsOutput.Text("Pixel 9\n"), vfs.read("/system/build/model"))
        assertEquals(VfsOutput.Text("Google\n"), vfs.read("/system/build/manufacturer"))
        assertEquals(VfsOutput.Text("google\n"), vfs.read("/system/build/brand"))
        assertEquals(VfsOutput.Text("tokay\n"), vfs.read("/system/build/device"))
        assertEquals(VfsOutput.Text("15\n"), vfs.read("/system/build/android_version"))
        assertEquals(VfsOutput.Text("35\n"), vfs.read("/system/build/sdk_int"))
    }

    @Test
    fun `polled metrics reflect live updates and report zero size in listing`() {
        val source = FakeSystemInfoSource()
        val vfs = VirtualFileSystem(listOf(SystemProvider(source)))

        assertEquals(VfsOutput.Text("1234\n"), vfs.read("/system/uptime"))
        assertEquals(VfsOutput.Text("8000000000\n"), vfs.read("/system/memory/total"))
        assertEquals(VfsOutput.Text("3500000000\n"), vfs.read("/system/memory/available"))
        assertEquals(VfsOutput.Text("128000000000\n"), vfs.read("/system/storage/total"))
        assertEquals(VfsOutput.Text("64000000000\n"), vfs.read("/system/storage/free"))

        val memoryEntries = vfs.list("/system/memory").map { it.name }
        assertEquals(listOf("README", "available", "total"), memoryEntries)
        val storageEntries = vfs.list("/system/storage").map { it.name }
        assertEquals(listOf("README", "free", "total"), storageEntries)

        val listedUptime = vfs.list("/system").first { it.name == "uptime" }
        assertEquals(NodeType.FILE, listedUptime.type)

        source.uptime = 5678L
        source.memAvail = 1_000_000_000L
        source.storageFree = 32_000_000_000L

        assertEquals(VfsOutput.Text("5678\n"), vfs.read("/system/uptime"))
        assertEquals(VfsOutput.Text("1000000000\n"), vfs.read("/system/memory/available"))
        assertEquals(VfsOutput.Text("32000000000\n"), vfs.read("/system/storage/free"))
    }

    @Test
    fun `exposes timezone nodes and README under system timezone`() {
        val source = FakeSystemInfoSource()
        val vfs = VirtualFileSystem(listOf(SystemProvider(source)))

        val systemEntries = vfs.list("/system").map { it.name }
        assertTrue("timezone" in systemEntries)

        val tzEntries = vfs.list("/system/timezone").map { it.name }
        assertEquals(listOf("README", "display_name", "id"), tzEntries)

        assertEquals(VfsOutput.Text("Asia/Bangkok\n"), vfs.read("/system/timezone/id"))
        assertEquals(VfsOutput.Text("Indochina Time\n"), vfs.read("/system/timezone/display_name"))

        val readme = (vfs.read("/system/timezone/README") as VfsOutput.Text).text
        assertTrue(readme.contains("display_name"))
    }

    @Test
    fun `watch on timezone node resolves only when value changes and cleans up`() {
        val source = FakeSystemInfoSource()
        val vfs = VirtualFileSystem(listOf(SystemProvider(source)))

        val started = CountDownLatch(1)
        val events = mutableListOf<String>()
        val future = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/system/timezone/id",
                once = true,
                onValue = { events.add(it) },
                registerCancel = { started.countDown() }
            )
        }

        assertTrue(started.await(2, TimeUnit.SECONDS))
        // Wait briefly for watchTimezone subscription to register
        val deadline = System.currentTimeMillis() + 2000
        while (source.activeTimezoneWatchers() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(1, source.activeTimezoneWatchers())

        // Broadcast with unchanged value should not complete watch
        source.notifyTimezoneChanged()
        assertFalse(future.isDone)

        // Update timezone and broadcast
        source.timezone = TimezoneSnapshot(
            id = "America/New_York",
            displayName = "Eastern Daylight Time"
        )
        source.notifyTimezoneChanged()

        assertEquals(com.kyufie.phonefs.vfs.WatchStopReason.COMPLETED, future.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("America/New_York\n"), events)
        assertEquals(0, source.activeTimezoneWatchers())
        assertEquals(1, source.unsubscribedCount)
    }

    @Test
    fun `cancelling timezone watch unsubscribes listener`() {
        val source = FakeSystemInfoSource()
        val vfs = VirtualFileSystem(listOf(SystemProvider(source)))

        var cancelFn: (() -> Unit)? = null
        val cancelReady = CountDownLatch(1)
        val future = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/system/timezone/display_name",
                onValue = {},
                registerCancel = { cancel ->
                    cancelFn = cancel
                    cancelReady.countDown()
                }
            )
        }

        assertTrue(cancelReady.await(2, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 2000
        while (source.activeTimezoneWatchers() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(1, source.activeTimezoneWatchers())

        cancelFn?.invoke()

        assertEquals(com.kyufie.phonefs.vfs.WatchStopReason.CANCELLED, future.get(2, TimeUnit.SECONDS))
        assertEquals(0, source.activeTimezoneWatchers())
        assertEquals(1, source.unsubscribedCount)
    }

    @Test(expected = VfsException.UnsupportedWatchException::class)
    fun `watch on static or polled system node throws UnsupportedWatchException`() {
        val vfs = VirtualFileSystem(listOf(SystemProvider(FakeSystemInfoSource())))
        vfs.watch("/system/uptime", onValue = {}, registerCancel = {})
    }
}
