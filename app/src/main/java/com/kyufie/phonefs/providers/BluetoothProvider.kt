package com.kyufie.phonefs.providers

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry

data class BondedBluetoothDevice(
    val address: String,
    val type: String,
    val name: String
)

data class BluetoothSnapshot(
    val enabled: Boolean,
    val state: String,
    val name: String?,
    val connected: Boolean,
    val bondedDevices: List<BondedBluetoothDevice>,
    val ipAddresses: List<String> = emptyList()
)

interface BluetoothSource {
    fun isSupported(): Boolean
    fun basicSnapshot(): BluetoothSnapshot
    fun detailedSnapshot(): BluetoothSnapshot
    fun scanMode(): String
    fun watch(onChanged: () -> Unit): () -> Unit
}

class AndroidBluetoothSource(private val context: Context) : BluetoothSource {

    private val bluetoothManager: BluetoothManager? by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }

    private val connectivityManager: ConnectivityManager? by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    override fun isSupported(): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) &&
            adapter != null
    }

    override fun basicSnapshot(): BluetoothSnapshot {
        val ipAddresses = readTransportIpAddresses(
            connectivityManager,
            NetworkCapabilities.TRANSPORT_BLUETOOTH
        )
        val bt = adapter ?: return BluetoothSnapshot(
            enabled = false,
            state = "off",
            name = null,
            connected = false,
            bondedDevices = emptyList(),
            ipAddresses = ipAddresses
        )
        return BluetoothSnapshot(
            enabled = bt.isEnabled,
            state = mapAdapterState(bt.state),
            name = null,
            connected = false,
            bondedDevices = emptyList(),
            ipAddresses = ipAddresses
        )
    }

    @SuppressLint("MissingPermission")
    override fun detailedSnapshot(): BluetoothSnapshot {
        val bt = adapter ?: return basicSnapshot()
        val connected = isAnyProfileConnected(bt)
        val bonded = try {
            bt.bondedDevices
                ?.map { device ->
                    BondedBluetoothDevice(
                        address = device.address ?: "unknown",
                        type = mapDeviceType(device.type),
                        name = device.name?.takeIf { it.isNotBlank() } ?: "unknown"
                    )
                }
                ?.sortedBy { it.address }
                ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        val localName = try {
            bt.name?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }

        return BluetoothSnapshot(
            enabled = bt.isEnabled,
            state = mapAdapterState(bt.state),
            name = localName,
            connected = connected,
            bondedDevices = bonded
        )
    }

    @SuppressLint("MissingPermission")
    override fun scanMode(): String {
        val bt = adapter ?: return "none"
        val mode = try {
            bt.scanMode
        } catch (_: SecurityException) {
            return "none"
        }
        return when (mode) {
            BluetoothAdapter.SCAN_MODE_CONNECTABLE -> "connectable"
            BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> "connectable_discoverable"
            else -> "none"
        }
    }

    override fun watch(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
            addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val unregNet = watchTransportNetwork(
            connectivityManager,
            NetworkCapabilities.TRANSPORT_BLUETOOTH,
            onChanged
        )
        return {
            context.unregisterReceiver(receiver)
            unregNet()
        }
    }

    @SuppressLint("MissingPermission")
    private fun isAnyProfileConnected(bt: BluetoothAdapter): Boolean {
        if (!bt.isEnabled) return false
        val profileConnected = try {
            listOf(
                BluetoothProfile.HEADSET,
                BluetoothProfile.A2DP
            ).any { profile ->
                bt.getProfileConnectionState(profile) == BluetoothAdapter.STATE_CONNECTED
            }
        } catch (_: SecurityException) {
            false
        }
        if (profileConnected) return true
        val gattConnected = try {
            bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT)?.isNotEmpty() == true
        } catch (_: SecurityException) {
            false
        }
        return gattConnected
    }

    private fun mapAdapterState(state: Int): String {
        return when (state) {
            BluetoothAdapter.STATE_OFF -> "off"
            BluetoothAdapter.STATE_TURNING_ON -> "turning_on"
            BluetoothAdapter.STATE_ON -> "on"
            BluetoothAdapter.STATE_TURNING_OFF -> "turning_off"
            else -> "unknown"
        }
    }

    private fun mapDeviceType(type: Int): String {
        return when (type) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "le"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
            else -> "unknown"
        }
    }
}

/**
 * Exposes Bluetooth adapter and paired device state under `/net/bluetooth`.
 */
class BluetoothProvider(
    private val source: BluetoothSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidBluetoothSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/net/bluetooth")

        val btConnectPerm = setOf(VfsPermissions.BLUETOOTH_CONNECT)
        val btScanPerm = setOf(VfsPermissions.BLUETOOTH_SCAN)

        registry.registerFile(
            "/net/bluetooth/present",
            netNode(
                doc = "Whether Bluetooth hardware is present (true/false)",
                watchable = false
            ) { "${source.isSupported()}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/enabled",
            netNode(
                doc = "Whether the Bluetooth adapter is enabled (true/false)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.basicSnapshot().enabled}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/state",
            netNode(
                doc = "Bluetooth adapter state (off, turning_on, on, turning_off, unknown)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.basicSnapshot().state}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/name",
            netNode(
                doc = "Local Bluetooth adapter name (or none). Requires Bluetooth connect permission on Android 12+",
                supported = source::isSupported,
                permissions = btConnectPerm,
                watcher = source::watch
            ) { "${source.detailedSnapshot().name ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/scan_mode",
            netNode(
                doc = "Bluetooth discoverability mode (none, connectable, connectable_discoverable). Requires Bluetooth scan permission on Android 12+",
                supported = source::isSupported,
                permissions = btScanPerm,
                watcher = source::watch
            ) { "${source.scanMode()}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/connected",
            netNode(
                doc = "Whether at least one Bluetooth device is connected (true/false). Requires Bluetooth connect permission on Android 12+",
                supported = source::isSupported,
                permissions = btConnectPerm,
                watcher = source::watch
            ) { "${source.detailedSnapshot().connected}\n" }
        )

        registry.registerFile(
            "/net/bluetooth/bonded",
            netNode(
                doc = "Paired Bluetooth devices (address, type, name), or none. Requires Bluetooth connect permission on Android 12+",
                watchable = false,
                supported = source::isSupported,
                permissions = btConnectPerm
            ) {
                val devices = source.detailedSnapshot().bondedDevices
                if (devices.isEmpty()) {
                    "none\n"
                } else {
                    devices.joinToString("\n", postfix = "\n") { dev ->
                        "${dev.address}  ${dev.type}  ${dev.name}"
                    }
                }
            }
        )

        registry.registerFile(
            "/net/bluetooth/ip",
            netNode(
                doc = "IP addresses assigned to the Bluetooth PAN network (space-separated, or none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { formatIpAddresses(source.basicSnapshot().ipAddresses) }
        )
    }
}
