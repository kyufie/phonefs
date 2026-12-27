package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry

data class WifiSnapshot(
    val enabled: Boolean,
    val state: String,
    val ssid: String?,
    val bssid: String?,
    val rssiDbm: Int?,
    val linkSpeedMbps: Int?,
    val frequencyMhz: Int?,
    val security: String,
    val ipAddresses: List<String> = emptyList()
)

interface WifiSource {
    fun isSupported(): Boolean
    fun snapshot(): WifiSnapshot
    fun watch(onChanged: () -> Unit): () -> Unit
}

class AndroidWifiSource(private val context: Context) : WifiSource {

    private val wifiManager: WifiManager? by lazy {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    }

    private val connectivityManager: ConnectivityManager? by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    }

    override fun isSupported(): Boolean {
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI) &&
            wifiManager != null
    }

    @Suppress("DEPRECATION")
    override fun snapshot(): WifiSnapshot {
        val wm = wifiManager ?: return disconnectedSnapshot(enabled = false, state = "disabled")
        val rawState = wm.wifiState
        val enabled = rawState == WifiManager.WIFI_STATE_ENABLED
        val info = wm.connectionInfo
        val isConnected = enabled && isWifiConnected(info)

        val state = when (rawState) {
            WifiManager.WIFI_STATE_DISABLED -> "disabled"
            WifiManager.WIFI_STATE_DISABLING -> "disabling"
            WifiManager.WIFI_STATE_ENABLING -> "enabling"
            WifiManager.WIFI_STATE_ENABLED -> if (isConnected) "connected" else "disconnected"
            else -> "unknown"
        }

        if (!isConnected || info == null) {
            return disconnectedSnapshot(enabled = enabled, state = state)
        }

        val ssid = info.ssid
            ?.removeSurrounding("\"")
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        val bssid = info.bssid
            ?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
        val rssi = info.rssi.takeIf { it > -127 }
        val linkSpeed = info.linkSpeed.takeIf { it >= 0 }
        val frequency = info.frequency.takeIf { it > 0 }
        val security = resolveSecurityType(info)
        val ipAddresses = readTransportIpAddresses(
            connectivityManager,
            NetworkCapabilities.TRANSPORT_WIFI
        )

        return WifiSnapshot(
            enabled = true,
            state = state,
            ssid = ssid,
            bssid = bssid,
            rssiDbm = rssi,
            linkSpeedMbps = linkSpeed,
            frequencyMhz = frequency,
            security = security,
            ipAddresses = ipAddresses
        )
    }

    override fun watch(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.RSSI_CHANGED_ACTION)
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val unregNet = watchTransportNetwork(
            connectivityManager,
            NetworkCapabilities.TRANSPORT_WIFI,
            onChanged
        )

        return {
            context.unregisterReceiver(receiver)
            unregNet()
        }
    }

    @Suppress("DEPRECATION")
    private fun isWifiConnected(info: WifiInfo?): Boolean {
        val cm = connectivityManager
        if (cm != null) {
            val active = cm.activeNetwork
            val caps = if (active != null) cm.getNetworkCapabilities(active) else null
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return true
            }
        }
        return info != null &&
            info.networkId != -1 &&
            info.supplicantState == SupplicantState.COMPLETED
    }

    private fun resolveSecurityType(info: WifiInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "unknown"
        }
        return when (info.currentSecurityType) {
            WifiInfo.SECURITY_TYPE_OPEN -> "open"
            WifiInfo.SECURITY_TYPE_WEP -> "wep"
            WifiInfo.SECURITY_TYPE_PSK -> "wpa2"
            WifiInfo.SECURITY_TYPE_SAE -> "wpa3"
            WifiInfo.SECURITY_TYPE_OWE -> "owe"
            WifiInfo.SECURITY_TYPE_EAP,
            WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE,
            WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT,
            WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2,
            WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> "eap"
            else -> "unknown"
        }
    }

    private fun disconnectedSnapshot(enabled: Boolean, state: String): WifiSnapshot {
        return WifiSnapshot(
            enabled = enabled,
            state = state,
            ssid = null,
            bssid = null,
            rssiDbm = null,
            linkSpeedMbps = null,
            frequencyMhz = null,
            security = "none"
        )
    }
}

/**
 * Exposes Wi-Fi adapter and connection state under `/net/wifi`.
 */
class WifiProvider(
    private val source: WifiSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidWifiSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/net/wifi")

        val locationPerm = setOf(VfsPermissions.ACCESS_FINE_LOCATION)

        registry.registerFile(
            "/net/wifi/present",
            netNode(
                doc = "Whether Wi-Fi hardware is present (true/false)",
                watchable = false
            ) { "${source.isSupported()}\n" }
        )

        registry.registerFile(
            "/net/wifi/enabled",
            netNode(
                doc = "Whether the Wi-Fi radio is enabled (true/false)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().enabled}\n" }
        )

        registry.registerFile(
            "/net/wifi/state",
            netNode(
                doc = "Wi-Fi adapter and connection state (connected, disconnected, disabled, enabling, disabling, unknown)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().state}\n" }
        )

        registry.registerFile(
            "/net/wifi/ssid",
            netNode(
                doc = "Connected Wi-Fi network SSID (or none). Requires location permission",
                supported = source::isSupported,
                permissions = locationPerm,
                watcher = source::watch
            ) { "${source.snapshot().ssid ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/wifi/bssid",
            netNode(
                doc = "Connected Wi-Fi access point BSSID (or none). Requires location permission",
                supported = source::isSupported,
                permissions = locationPerm,
                watcher = source::watch
            ) { "${source.snapshot().bssid ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/wifi/rssi",
            netNode(
                doc = "Connected Wi-Fi signal strength in dBm (or none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().rssiDbm?.toString() ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/wifi/link_speed",
            netNode(
                doc = "Connected Wi-Fi link speed in Mbps (or none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().linkSpeedMbps?.toString() ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/wifi/frequency",
            netNode(
                doc = "Connected Wi-Fi channel frequency in MHz (or none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().frequencyMhz?.toString() ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/wifi/security",
            netNode(
                doc = "Connected Wi-Fi security type (open, wep, wpa2, wpa3, owe, eap, unknown, none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { "${source.snapshot().security}\n" }
        )

        registry.registerFile(
            "/net/wifi/ip",
            netNode(
                doc = "IP addresses assigned to the Wi-Fi network (space-separated, or none)",
                supported = source::isSupported,
                watcher = source::watch
            ) { formatIpAddresses(source.snapshot().ipAddresses) }
        )
    }
}
