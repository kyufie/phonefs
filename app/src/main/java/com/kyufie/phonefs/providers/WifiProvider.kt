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
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry

enum class WifiState(val wireName: String) {
    CONNECTED("connected"),
    DISCONNECTED("disconnected"),
    DISABLED("disabled"),
    ENABLING("enabling"),
    DISABLING("disabling"),
    UNKNOWN("unknown")
}

enum class WifiSecurity(val wireName: String) {
    OPEN("open"),
    WEP("wep"),
    WPA2("wpa2"),
    WPA3("wpa3"),
    OWE("owe"),
    EAP("eap"),
    UNKNOWN("unknown"),
    NONE("none")
}

data class WifiSnapshot(
    val enabled: Boolean,
    val state: WifiState,
    val ssid: String?,
    val bssid: String?,
    val rssiDbm: Int?,
    val linkSpeedMbps: Int?,
    val frequencyMhz: Int?,
    val security: WifiSecurity,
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
        val wm = wifiManager ?: return disconnectedSnapshot(enabled = false, state = WifiState.DISABLED)
        val rawState = wm.wifiState
        val enabled = rawState == WifiManager.WIFI_STATE_ENABLED
        val info = wm.connectionInfo
        val isConnected = enabled && isWifiConnected(info)

        val state = when (rawState) {
            WifiManager.WIFI_STATE_DISABLED -> WifiState.DISABLED
            WifiManager.WIFI_STATE_DISABLING -> WifiState.DISABLING
            WifiManager.WIFI_STATE_ENABLING -> WifiState.ENABLING
            WifiManager.WIFI_STATE_ENABLED -> if (isConnected) WifiState.CONNECTED else WifiState.DISCONNECTED
            else -> WifiState.UNKNOWN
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

    private fun resolveSecurityType(info: WifiInfo): WifiSecurity {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return WifiSecurity.UNKNOWN
        }
        return when (info.currentSecurityType) {
            WifiInfo.SECURITY_TYPE_OPEN -> WifiSecurity.OPEN
            WifiInfo.SECURITY_TYPE_WEP -> WifiSecurity.WEP
            WifiInfo.SECURITY_TYPE_PSK -> WifiSecurity.WPA2
            WifiInfo.SECURITY_TYPE_SAE -> WifiSecurity.WPA3
            WifiInfo.SECURITY_TYPE_OWE -> WifiSecurity.OWE
            WifiInfo.SECURITY_TYPE_EAP,
            WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE,
            WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT,
            WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2,
            WifiInfo.SECURITY_TYPE_PASSPOINT_R3 -> WifiSecurity.EAP
            else -> WifiSecurity.UNKNOWN
        }
    }

    private fun disconnectedSnapshot(enabled: Boolean, state: WifiState): WifiSnapshot {
        return WifiSnapshot(
            enabled = enabled,
            state = state,
            ssid = null,
            bssid = null,
            rssiDbm = null,
            linkSpeedMbps = null,
            frequencyMhz = null,
            security = WifiSecurity.NONE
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
                format = OutputFormats.Bool,
                watchable = false
            ) { source.isSupported() }
        )

        registry.registerFile(
            "/net/wifi/enabled",
            netNode(
                doc = "Whether the Wi-Fi radio is enabled (true/false)",
                format = OutputFormats.Bool,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().enabled }
        )

        registry.registerFile(
            "/net/wifi/state",
            netNode(
                doc = "Wi-Fi adapter and connection state (connected, disconnected, disabled, enabling, disabling, unknown)",
                format = STATE_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().state }
        )

        registry.registerFile(
            "/net/wifi/ssid",
            netNode(
                doc = "Connected Wi-Fi network SSID (or none). Requires location permission",
                format = OPTIONAL_LINE_FORMAT,
                supported = source::isSupported,
                permissions = locationPerm,
                watcher = source::watch
            ) { source.snapshot().ssid }
        )

        registry.registerFile(
            "/net/wifi/bssid",
            netNode(
                doc = "Connected Wi-Fi access point BSSID (or none). Requires location permission",
                format = OPTIONAL_LINE_FORMAT,
                supported = source::isSupported,
                permissions = locationPerm,
                watcher = source::watch
            ) { source.snapshot().bssid }
        )

        registry.registerFile(
            "/net/wifi/rssi",
            netNode(
                doc = "Connected Wi-Fi signal strength in dBm (or none)",
                format = OPTIONAL_INT_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().rssiDbm }
        )

        registry.registerFile(
            "/net/wifi/link_speed",
            netNode(
                doc = "Connected Wi-Fi link speed in Mbps (or none)",
                format = OPTIONAL_INT_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().linkSpeedMbps }
        )

        registry.registerFile(
            "/net/wifi/frequency",
            netNode(
                doc = "Connected Wi-Fi channel frequency in MHz (or none)",
                format = OPTIONAL_INT_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().frequencyMhz }
        )

        registry.registerFile(
            "/net/wifi/security",
            netNode(
                doc = "Connected Wi-Fi security type (open, wep, wpa2, wpa3, owe, eap, unknown, none)",
                format = SECURITY_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().security }
        )

        registry.registerFile(
            "/net/wifi/ip",
            netNode(
                doc = "IP addresses assigned to the Wi-Fi network (space-separated, or none)",
                format = IP_LIST_FORMAT,
                supported = source::isSupported,
                watcher = source::watch
            ) { source.snapshot().ipAddresses }
        )
    }

    private companion object {
        val STATE_FORMAT = OutputFormats.enumChoice(WifiState.entries) { it.wireName }
        val SECURITY_FORMAT = OutputFormats.enumChoice(WifiSecurity.entries) { it.wireName }
        val OPTIONAL_LINE_FORMAT = OutputFormats.Optional(OutputFormats.Line(), absentToken = "none")
        val OPTIONAL_INT_FORMAT = OutputFormats.Optional(OutputFormats.Integer, absentToken = "none")
    }
}
