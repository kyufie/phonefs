package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NetProvidersTest {

    private class FakeConnectivitySource : ConnectivitySource {
        var current = ConnectivitySnapshot(
            connected = true,
            validated = true,
            type = "wifi",
            metered = false,
            vpn = true,
            interfaceName = "wlan0",
            ipAddresses = listOf("192.168.1.42", "fe80::1"),
            dnsServers = listOf("1.1.1.1", "8.8.8.8")
        )
        var airplaneMode = false
        private val connListeners = CopyOnWriteArrayList<(ConnectivityUpdate) -> Unit>()
        private val airplaneListeners = CopyOnWriteArrayList<() -> Unit>()

        override fun snapshot(): ConnectivitySnapshot = current

        override fun watchConnectivity(onUpdate: (ConnectivityUpdate) -> Unit): () -> Unit {
            connListeners.add(onUpdate)
            return { connListeners.remove(onUpdate) }
        }

        override fun isAirplaneMode(): Boolean = airplaneMode

        override fun watchAirplaneMode(onChanged: () -> Unit): () -> Unit {
            airplaneListeners.add(onChanged)
            return { airplaneListeners.remove(onChanged) }
        }

        fun notifyConnectivity() {
            val update = current.toUpdate()
            connListeners.forEach { it(update) }
        }

        fun notifyConnectivityUpdate(update: ConnectivityUpdate) {
            connListeners.forEach { it(update) }
        }

        fun notifyAirplane() = airplaneListeners.forEach { it() }
    }

    private class FakeWifiSource : WifiSource {
        var supported = true
        var current = WifiSnapshot(
            enabled = true,
            state = "connected",
            ssid = "HomeWifi",
            bssid = "aa:bb:cc:dd:ee:ff",
            rssiDbm = -52,
            linkSpeedMbps = 866,
            frequencyMhz = 5180,
            security = "wpa3",
            ipAddresses = listOf("192.168.1.42", "fe80::1")
        )
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun isSupported(): Boolean = supported
        override fun snapshot(): WifiSnapshot = current
        override fun watch(onChanged: () -> Unit): () -> Unit {
            listeners.add(onChanged)
            return { listeners.remove(onChanged) }
        }

        fun notifyChanged() = listeners.forEach { it() }
    }

    private class FakeBluetoothSource : BluetoothSource {
        var supported = true
        var basic = BluetoothSnapshot(
            enabled = true,
            state = "on",
            name = null,
            connected = false,
            bondedDevices = emptyList(),
            ipAddresses = listOf("192.168.44.10")
        )
        var detailed = BluetoothSnapshot(
            enabled = true,
            state = "on",
            name = "Pixel 9",
            connected = true,
            bondedDevices = listOf(
                BondedBluetoothDevice("11:22:33:44:55:66", "dual", "WH-1000XM5"),
                BondedBluetoothDevice("AA:BB:CC:DD:EE:FF", "le", "Keychron K2")
            )
        )
        var currentScanMode = "connectable"
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun isSupported(): Boolean = supported
        override fun basicSnapshot(): BluetoothSnapshot = basic
        override fun detailedSnapshot(): BluetoothSnapshot = detailed
        override fun scanMode(): String = currentScanMode
        override fun watch(onChanged: () -> Unit): () -> Unit {
            listeners.add(onChanged)
            return { listeners.remove(onChanged) }
        }
    }

    private class FakeCellularSource : CellularSource {
        var supported = true
        var slots = 2
        val snapshots = mutableMapOf<Int?, CellularSnapshot>(
            null to CellularSnapshot(
                carrier = "T-Mobile",
                networkType = "nr",
                dataEnabled = true,
                dataState = "connected",
                signalLevel = 4,
                roaming = false,
                simState = "ready",
                callState = "idle",
                ipAddresses = listOf("10.0.0.5")
            ),
            0 to CellularSnapshot(
                carrier = "T-Mobile",
                networkType = "nr",
                dataEnabled = true,
                dataState = "connected",
                signalLevel = 4,
                roaming = false,
                simState = "ready",
                callState = "idle",
                ipAddresses = listOf("10.0.0.5")
            ),
            1 to CellularSnapshot(
                carrier = "AT&T",
                networkType = "lte",
                dataEnabled = false,
                dataState = "disconnected",
                signalLevel = 2,
                roaming = true,
                simState = "ready",
                callState = "ringing"
            )
        )
        private val listeners = CopyOnWriteArrayList<Pair<Int?, () -> Unit>>()

        override fun isSupported(): Boolean = supported
        override fun slotCount(): Int = slots
        override fun snapshot(slotIndex: Int?): CellularSnapshot = snapshots[slotIndex]!!
        override fun watch(slotIndex: Int?, onChanged: () -> Unit): () -> Unit {
            val entry = slotIndex to onChanged
            listeners.add(entry)
            return { listeners.remove(entry) }
        }

        fun notifySlot(slotIndex: Int?) {
            listeners.filter { it.first == slotIndex }.forEach { it.second() }
        }
    }

    private fun checkerFor(vararg granted: VfsPermission): PermissionChecker {
        val set = granted.toSet()
        return PermissionChecker { perm -> perm in set }
    }

    @Test
    fun `connectivity provider exposes net nodes and watches changes`() {
        val source = FakeConnectivitySource()
        val vfs = VirtualFileSystem(listOf(ConnectivityProvider(source)))

        val entries = vfs.list("/net").map { it.name }
        assertTrue("README" in entries)
        assertEquals("true\n", vfs.read("/net/connected"))
        assertEquals("true\n", vfs.read("/net/validated"))
        assertEquals("wifi\n", vfs.read("/net/type"))
        assertEquals("false\n", vfs.read("/net/metered"))
        assertEquals("true\n", vfs.read("/net/vpn"))
        assertEquals("false\n", vfs.read("/net/airplane_mode"))
        assertEquals("wlan0\n", vfs.read("/net/interface"))
        assertEquals("192.168.1.42 fe80::1\n", vfs.read("/net/ip"))
        assertEquals("1.1.1.1 8.8.8.8\n", vfs.read("/net/dns"))

        val values = mutableListOf<String>()
        val started = CountDownLatch(1)
        val future = CompletableFuture.supplyAsync {
            vfs.watch("/net/type", once = true, onValue = { values.add(it) }, registerCancel = {
                started.countDown()
            })
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)

        // Duplicate emission should be ignored.
        source.notifyConnectivity()
        source.current = source.current.copy(type = "cellular")
        source.notifyConnectivity()

        assertEquals(WatchStopReason.COMPLETED, future.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("cellular\n"), values)
    }

    @Test
    fun `connectivity watch tracks callback state directly without stale snapshot reads`() {
        val source = FakeConnectivitySource()
        val vfs = VirtualFileSystem(listOf(ConnectivityProvider(source)))

        val connectedValues = CopyOnWriteArrayList<String>()
        val typeValues = CopyOnWriteArrayList<String>()
        val connectedStarted = CountDownLatch(1)
        val typeStarted = CountDownLatch(1)
        var cancelConnected: (() -> Unit)? = null
        var cancelType: (() -> Unit)? = null

        val connectedFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                "/net/connected",
                onValue = { connectedValues.add(it) },
                registerCancel = {
                    cancelConnected = it
                    connectedStarted.countDown()
                }
            )
        }
        val typeFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                "/net/type",
                onValue = { typeValues.add(it) },
                registerCancel = {
                    cancelType = it
                    typeStarted.countDown()
                }
            )
        }
        assertTrue(connectedStarted.await(2, TimeUnit.SECONDS))
        assertTrue(typeStarted.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)

        val tracker = ConnectivityCallbackTracker<String>()

        // Initial callbacks for active network match baseline and produce no spurious emissions.
        source.notifyConnectivityUpdate(tracker.onAvailable("net-wifi"))
        source.notifyConnectivityUpdate(
            tracker.onCapabilitiesChanged(
                "net-wifi",
                ConnectivityCapabilitiesInfo(validated = true, type = "wifi", metered = false, vpn = false)
            )
        )

        // Switching to a new network clears old capabilities until onCapabilitiesChanged arrives:
        // /net/connected stays true (no false flicker), /net/type waits instead of emitting "none".
        source.notifyConnectivityUpdate(tracker.onAvailable("net-cell"))
        // Stale onLost for previous network must be ignored.
        tracker.onLost("net-wifi")?.let(source::notifyConnectivityUpdate)
        source.notifyConnectivityUpdate(
            tracker.onCapabilitiesChanged(
                "net-cell",
                ConnectivityCapabilitiesInfo(validated = true, type = "cellular", metered = true, vpn = false)
            )
        )

        // Even if source.snapshot() still reported connected = true, onLost emits false immediately.
        tracker.onLost("net-cell")?.let(source::notifyConnectivityUpdate)
        // Reconnecting emits true on onAvailable before capabilities arrive.
        source.notifyConnectivityUpdate(tracker.onAvailable("net-wifi-2"))

        Thread.sleep(50)
        cancelConnected?.invoke()
        cancelType?.invoke()

        assertEquals(WatchStopReason.CANCELLED, connectedFuture.get(2, TimeUnit.SECONDS))
        assertEquals(WatchStopReason.CANCELLED, typeFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("false\n", "true\n"), connectedValues)
        assertEquals(listOf("cellular\n", "none\n"), typeValues)
    }

    @Test
    fun `ip watch emits single-line space-separated address snapshots`() {
        val source = FakeConnectivitySource()
        source.current = source.current.copy(
            connected = false,
            type = "none",
            interfaceName = null,
            ipAddresses = emptyList(),
            dnsServers = emptyList()
        )
        val vfs = VirtualFileSystem(listOf(ConnectivityProvider(source)))

        val ipValues = CopyOnWriteArrayList<String>()
        val started = CountDownLatch(1)
        var cancel: (() -> Unit)? = null
        val future = CompletableFuture.supplyAsync {
            vfs.watch(
                "/net/ip",
                onValue = { ipValues.add(it) },
                registerCancel = {
                    cancel = it
                    started.countDown()
                }
            )
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)

        val tracker = ConnectivityCallbackTracker<String>()
        source.notifyConnectivityUpdate(tracker.onAvailable("net-cell"))
        source.notifyConnectivityUpdate(
            tracker.onLinkPropertiesChanged(
                "net-cell",
                ConnectivityLinkInfo(
                    interfaceName = "rmnet0",
                    ipAddresses = listOf("2404:c0:701f:c4f4:ec3a:afff:feb6:e6f9"),
                    dnsServers = emptyList()
                )
            )
        )
        source.notifyConnectivityUpdate(
            tracker.onLinkPropertiesChanged(
                "net-cell",
                ConnectivityLinkInfo(
                    interfaceName = "rmnet0",
                    ipAddresses = listOf("10.45.176.218", "2404:c0:701f:c4f4:ec3a:afff:feb6:e6f9"),
                    dnsServers = emptyList()
                )
            )
        )
        tracker.onLost("net-cell")?.let(source::notifyConnectivityUpdate)

        Thread.sleep(50)
        cancel?.invoke()

        assertEquals(WatchStopReason.CANCELLED, future.get(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                "2404:c0:701f:c4f4:ec3a:afff:feb6:e6f9\n",
                "10.45.176.218 2404:c0:701f:c4f4:ec3a:afff:feb6:e6f9\n",
                "none\n"
            ),
            ipValues
        )
    }

    @Test
    fun `netNode captures initial value before registering watcher`() {
        var value = "first\n"
        var listener: (() -> Unit)? = null
        val node = netNode(
            doc = "test node",
            watcher = { onChanged ->
                // Simulate state changing during watcher registration before callback fires.
                value = "second\n"
                listener = onChanged
                onChanged()
                val unsub: () -> Unit = { listener = null }
                unsub
            },
            reader = { value }
        )

        val emitted = mutableListOf<String>()
        val unsub = node.subscribe { emitted.add(it) }
        unsub()

        assertEquals(listOf("second\n"), emitted)
    }

    @Test
    fun `wifi provider gates ssid and bssid on location permission`() {
        val source = FakeWifiSource()
        val deniedVfs = VirtualFileSystem(
            drivers = listOf(WifiProvider(source)),
            permissionChecker = checkerFor()
        )
        assertEquals("true\n", deniedVfs.read("/net/wifi/present"))
        assertEquals("true\n", deniedVfs.read("/net/wifi/enabled"))
        assertEquals("connected\n", deniedVfs.read("/net/wifi/state"))
        assertEquals("-52\n", deniedVfs.read("/net/wifi/rssi"))
        assertEquals("866\n", deniedVfs.read("/net/wifi/link_speed"))
        assertEquals("5180\n", deniedVfs.read("/net/wifi/frequency"))
        assertEquals("wpa3\n", deniedVfs.read("/net/wifi/security"))
        assertEquals("192.168.1.42 fe80::1\n", deniedVfs.read("/net/wifi/ip"))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/wifi/ssid")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/wifi/bssid")
        }

        val grantedVfs = VirtualFileSystem(
            drivers = listOf(WifiProvider(source)),
            permissionChecker = checkerFor(VfsPermissions.ACCESS_FINE_LOCATION)
        )
        assertEquals("HomeWifi\n", grantedVfs.read("/net/wifi/ssid"))
        assertEquals("aa:bb:cc:dd:ee:ff\n", grantedVfs.read("/net/wifi/bssid"))

        source.supported = false
        assertEquals("false\n", grantedVfs.read("/net/wifi/present"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            grantedVfs.read("/net/wifi/enabled")
        }
    }

    @Test
    fun `bluetooth provider gates details on bluetooth connect and formats bonded`() {
        val source = FakeBluetoothSource()
        val deniedVfs = VirtualFileSystem(
            drivers = listOf(BluetoothProvider(source)),
            permissionChecker = checkerFor()
        )
        assertEquals("true\n", deniedVfs.read("/net/bluetooth/present"))
        assertEquals("true\n", deniedVfs.read("/net/bluetooth/enabled"))
        assertEquals("on\n", deniedVfs.read("/net/bluetooth/state"))
        assertEquals("192.168.44.10\n", deniedVfs.read("/net/bluetooth/ip"))
        source.basic = source.basic.copy(ipAddresses = emptyList())
        assertEquals("none\n", deniedVfs.read("/net/bluetooth/ip"))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/bluetooth/name")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/bluetooth/scan_mode")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/bluetooth/bonded")
        }

        val connectOnlyVfs = VirtualFileSystem(
            drivers = listOf(BluetoothProvider(source)),
            permissionChecker = checkerFor(VfsPermissions.BLUETOOTH_CONNECT)
        )
        assertEquals("Pixel 9\n", connectOnlyVfs.read("/net/bluetooth/name"))
        assertEquals("true\n", connectOnlyVfs.read("/net/bluetooth/connected"))
        assertEquals(
            "11:22:33:44:55:66  dual  WH-1000XM5\nAA:BB:CC:DD:EE:FF  le  Keychron K2\n",
            connectOnlyVfs.read("/net/bluetooth/bonded")
        )
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            connectOnlyVfs.read("/net/bluetooth/scan_mode")
        }

        val grantedVfs = VirtualFileSystem(
            drivers = listOf(BluetoothProvider(source)),
            permissionChecker = checkerFor(
                VfsPermissions.BLUETOOTH_CONNECT,
                VfsPermissions.BLUETOOTH_SCAN
            )
        )
        assertEquals("Pixel 9\n", grantedVfs.read("/net/bluetooth/name"))
        assertEquals("connectable\n", grantedVfs.read("/net/bluetooth/scan_mode"))
        assertEquals("true\n", grantedVfs.read("/net/bluetooth/connected"))
        assertEquals(
            "11:22:33:44:55:66  dual  WH-1000XM5\nAA:BB:CC:DD:EE:FF  le  Keychron K2\n",
            grantedVfs.read("/net/bluetooth/bonded")
        )
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            grantedVfs.watch(
                "/net/bluetooth/bonded",
                once = true,
                onValue = {},
                registerCancel = {}
            )
        }

        source.supported = false
        assertEquals("false\n", deniedVfs.read("/net/bluetooth/present"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            deniedVfs.read("/net/bluetooth/enabled")
        }
    }

    @Test
    fun `cellular provider exposes present, ip, and sim subdirectories`() {
        val source = FakeCellularSource()
        val deniedVfs = VirtualFileSystem(
            drivers = listOf(CellularProvider(source)),
            permissionChecker = checkerFor()
        )
        assertEquals(setOf("present", "ip", "sim", "README"), deniedVfs.list("/net/cellular").map { it.name }.toSet())
        assertEquals("true\n", deniedVfs.read("/net/cellular/present"))
        assertEquals("10.0.0.5\n", deniedVfs.read("/net/cellular/ip"))
        assertEquals(setOf("present", "default", "0", "1", "README"), deniedVfs.list("/net/cellular/sim").map { it.name }.toSet())
        assertEquals("true\n", deniedVfs.read("/net/cellular/sim/present"))
        assertEquals("T-Mobile\n", deniedVfs.read("/net/cellular/sim/default/carrier"))
        assertEquals("connected\n", deniedVfs.read("/net/cellular/sim/default/data_state"))
        assertEquals("4\n", deniedVfs.read("/net/cellular/sim/default/signal_level"))
        assertEquals("false\n", deniedVfs.read("/net/cellular/sim/default/roaming"))
        assertEquals("ready\n", deniedVfs.read("/net/cellular/sim/default/sim_state"))
        assertThrows(VfsException.NotFoundException::class.java) {
            deniedVfs.read("/net/cellular/sim/0/ip")
        }
        assertEquals("ready\n", deniedVfs.read("/net/cellular/sim/1/sim_state"))
        for (node in listOf("carrier", "data_state", "signal_level", "roaming", "network_type", "data_enabled", "call_state")) {
            assertThrows(VfsException.PermissionDeniedException::class.java) {
                deniedVfs.read("/net/cellular/sim/1/$node")
            }
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/cellular/sim/0/carrier")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            deniedVfs.read("/net/cellular/sim/default/network_type")
        }

        val grantedVfs = VirtualFileSystem(
            drivers = listOf(CellularProvider(source)),
            permissionChecker = checkerFor(VfsPermissions.READ_PHONE_STATE)
        )
        assertEquals("nr\n", grantedVfs.read("/net/cellular/sim/default/network_type"))
        assertEquals("true\n", grantedVfs.read("/net/cellular/sim/default/data_enabled"))
        assertEquals("AT&T\n", grantedVfs.read("/net/cellular/sim/1/carrier"))
        assertEquals("disconnected\n", grantedVfs.read("/net/cellular/sim/1/data_state"))
        assertEquals("2\n", grantedVfs.read("/net/cellular/sim/1/signal_level"))
        assertEquals("true\n", grantedVfs.read("/net/cellular/sim/1/roaming"))
        assertEquals("lte\n", grantedVfs.read("/net/cellular/sim/1/network_type"))
        assertEquals("ringing\n", grantedVfs.read("/net/cellular/sim/1/call_state"))

        val values = mutableListOf<String>()
        val started = CountDownLatch(1)
        val future = CompletableFuture.supplyAsync {
            grantedVfs.watch("/net/cellular/sim/1/signal_level", once = true, onValue = {
                values.add(it)
            }, registerCancel = {
                started.countDown()
            })
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        source.snapshots[1] = source.snapshots[1]!!.copy(signalLevel = 3)
        source.notifySlot(1)

        assertEquals(WatchStopReason.COMPLETED, future.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("3\n"), values)

        source.snapshots[0] = source.snapshots[0]!!.copy(simState = "absent")
        source.snapshots[1] = source.snapshots[1]!!.copy(simState = "absent")
        assertEquals("false\n", grantedVfs.read("/net/cellular/sim/present"))

        source.supported = false
        assertEquals("false\n", grantedVfs.read("/net/cellular/present"))
        assertEquals("false\n", grantedVfs.read("/net/cellular/sim/present"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            grantedVfs.read("/net/cellular/ip")
        }
    }
}
