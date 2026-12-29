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
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry

enum class BluetoothAdapterState(val wireName: String) {
    OFF("off"),
    TURNING_ON("turning_on"),
    ON("on"),
    TURNING_OFF("turning_off"),
    UNKNOWN("unknown")
}

enum class BluetoothScanMode(val wireName: String) {
    NONE("none"),
    CONNECTABLE("connectable"),
    CONNECTABLE_DISCOVERABLE("connectable_discoverable")
}

enum class BluetoothDeviceType(val wireName: String) {
    CLASSIC("classic"),
    LE("le"),
    DUAL("dual"),
    UNKNOWN("unknown")
}

data class BondedBluetoothDevice(
    val address: String,
    val type: BluetoothDeviceType,
    val name: String
)

data class BluetoothSnapshot(
    val enabled: Boolean,
    val state: BluetoothAdapterState,
    val name: String?,
    val connected: Boolean,
    val bondedDevices: List<BondedBluetoothDevice>,
    val ipAddresses: List<String> = emptyList()
)

interface BluetoothSource {
    fun isSupported(): Boolean
    fun basicSnapshot(): BluetoothSnapshot
    fun detailedSnapshot(): BluetoothSnapshot
    fun scanMode(): BluetoothScanMode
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
            state = BluetoothAdapterState.OFF,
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
    override fun scanMode(): BluetoothScanMode {
        val bt = adapter ?: return BluetoothScanMode.NONE
        val mode = try {
            bt.scanMode
        } catch (_: SecurityException) {
            return BluetoothScanMode.NONE
        }
        return when (mode) {
            BluetoothAdapter.SCAN_MODE_CONNECTABLE -> BluetoothScanMode.CONNECTABLE
            BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> BluetoothScanMode.CONNECTABLE_DISCOVERABLE
            else -> BluetoothScanMode.NONE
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

    private fun mapAdapterState(state: Int): BluetoothAdapterState {
        return when (state) {
            BluetoothAdapter.STATE_OFF -> BluetoothAdapterState.OFF
            BluetoothAdapter.STATE_TURNING_ON -> BluetoothAdapterState.TURNING_ON
            BluetoothAdapter.STATE_ON -> BluetoothAdapterState.ON
            BluetoothAdapter.STATE_TURNING_OFF -> BluetoothAdapterState.TURNING_OFF
            else -> BluetoothAdapterState.UNKNOWN
        }
    }

    private fun mapDeviceType(type: Int): BluetoothDeviceType {
        return when (type) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> BluetoothDeviceType.CLASSIC
            BluetoothDevice.DEVICE_TYPE_LE -> BluetoothDeviceType.LE
            BluetoothDevice.DEVICE_TYPE_DUAL -> BluetoothDeviceType.DUAL
            else -> BluetoothDeviceType.UNKNOWN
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
                format = OutputFormats.Bool,
                watchable = false
            ) { source.isSupported() }
        )

        registry.registerFile(
            "/net/bluetooth/enabled",
            netNode(
                doc = "Whether the Bluetooth adapter is enabled (true/false)",
                format = OutputFormats.Bool,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.basicSnapshot().enabled }
        )

        registry.registerFile(
            "/net/bluetooth/state",
            netNode(
                doc = "Bluetooth adapter state (off, turning_on, on, turning_off, unknown)",
                format = ADAPTER_STATE_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.basicSnapshot().state }
        )

        registry.registerFile(
            "/net/bluetooth/name",
            netNode(
                doc = "Local Bluetooth adapter name (or none). Requires Bluetooth connect permission on Android 12+",
                format = OPTIONAL_NAME_FORMAT,
                supported = source::isSupported,
                permissions = btConnectPerm,
                watcher = source::watch
            ) { source.detailedSnapshot().name }
        )

        registry.registerFile(
            "/net/bluetooth/scan_mode",
            netNode(
                doc = "Bluetooth discoverability mode (none, connectable, connectable_discoverable). Requires Bluetooth scan permission on Android 12+",
                format = SCAN_MODE_FORMAT,
                supported = source::isSupported,
                permissions = btScanPerm,
                watcher = source::watch
            ) { source.scanMode() }
        )

        registry.registerFile(
            "/net/bluetooth/connected",
            netNode(
                doc = "Whether at least one Bluetooth device is connected (true/false). Requires Bluetooth connect permission on Android 12+",
                format = OutputFormats.Bool,
                supported = source::isSupported,
                permissions = btConnectPerm,
                watcher = source::watch
            ) { source.detailedSnapshot().connected }
        )

        registry.registerFile(
            "/net/bluetooth/bonded",
            netNode(
                doc = "Paired Bluetooth devices (address, type, name), or none. Requires Bluetooth connect permission on Android 12+",
                format = BONDED_LIST_FORMAT,
                watchable = false,
                supported = source::isSupported,
                permissions = btConnectPerm
            ) { source.detailedSnapshot().bondedDevices }
        )

        registry.registerFile(
            "/net/bluetooth/ip",
            netNode(
                doc = "IP addresses assigned to the Bluetooth PAN network (space-separated, or none)",
                format = IP_LIST_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.basicSnapshot().ipAddresses }
        )
    }

    private companion object {
        val ADAPTER_STATE_FORMAT = OutputFormats.enumChoice(BluetoothAdapterState.entries) { it.wireName }
        val SCAN_MODE_FORMAT = OutputFormats.enumChoice(BluetoothScanMode.entries) { it.wireName }
        val DEVICE_TYPE_FORMAT = OutputFormats.enumChoice(BluetoothDeviceType.entries) { it.wireName }
        val OPTIONAL_NAME_FORMAT = OutputFormats.Optional(OutputFormats.Line(), absentToken = "none")
        val BONDED_LIST_FORMAT = OutputFormats.Lines(
            rowFormat = OutputFormats.Row(
                fields = listOf(
                    OutputFormats.field<BondedBluetoothDevice, String>("address", OutputFormats.Line()) { it.address },
                    OutputFormats.field<BondedBluetoothDevice, BluetoothDeviceType>("type", DEVICE_TYPE_FORMAT) { it.type },
                    OutputFormats.field<BondedBluetoothDevice, String>("name", OutputFormats.Line()) { it.name }
                ),
                separator = "  "
            ),
            emptyToken = "none"
        )
    }
}
