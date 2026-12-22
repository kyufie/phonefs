package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry

data class ConnectivitySnapshot(
    val connected: Boolean,
    val validated: Boolean,
    val type: String,
    val metered: Boolean,
    val vpn: Boolean,
    val interfaceName: String?,
    val ipAddresses: List<String>,
    val dnsServers: List<String>
)

interface ConnectivitySource {
    fun snapshot(): ConnectivitySnapshot
    fun watchConnectivity(onChanged: () -> Unit): () -> Unit
    fun isAirplaneMode(): Boolean
    fun watchAirplaneMode(onChanged: () -> Unit): () -> Unit
}

class AndroidConnectivitySource(private val context: Context) : ConnectivitySource {

    private val connectivityManager: ConnectivityManager by lazy {
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    override fun snapshot(): ConnectivitySnapshot {
        val network = connectivityManager.activeNetwork
            ?: return ConnectivitySnapshot(
                connected = false,
                validated = false,
                type = "none",
                metered = false,
                vpn = false,
                interfaceName = null,
                ipAddresses = emptyList(),
                dnsServers = emptyList()
            )
        val caps = connectivityManager.getNetworkCapabilities(network)
        val linkProps = connectivityManager.getLinkProperties(network)
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val type = resolveTransportType(caps)
        val metered = connectivityManager.isActiveNetworkMetered
        val ips = linkProps?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList()
        val dns = linkProps?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()

        return ConnectivitySnapshot(
            connected = caps != null,
            validated = validated,
            type = type,
            metered = metered,
            vpn = vpn,
            interfaceName = linkProps?.interfaceName?.takeIf { it.isNotBlank() },
            ipAddresses = ips,
            dnsServers = dns
        )
    }

    override fun watchConnectivity(onChanged: () -> Unit): () -> Unit {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChanged()
            override fun onLost(network: Network) = onChanged()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                onChanged()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                onChanged()
        }
        connectivityManager.registerDefaultNetworkCallback(callback)
        return {
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            }
        }
    }

    override fun isAirplaneMode(): Boolean {
        return Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.AIRPLANE_MODE_ON,
            0
        ) != 0
    }

    override fun watchAirplaneMode(onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                onChanged()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        return { context.unregisterReceiver(receiver) }
    }

    private fun resolveTransportType(caps: NetworkCapabilities?): String {
        if (caps == null) return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "unknown"
        }
    }
}

/**
 * Exposes general network connectivity state under `/net`.
 */
class ConnectivityProvider(
    private val source: ConnectivitySource
) : VfsDriver {

    constructor(context: Context) : this(AndroidConnectivitySource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/net")

        registry.registerFile(
            "/net/connected",
            netNode(
                doc = "Whether a default data network is connected (true/false)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().connected}\n" }
        )

        registry.registerFile(
            "/net/validated",
            netNode(
                doc = "Whether the active network has verified internet access (true/false)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().validated}\n" }
        )

        registry.registerFile(
            "/net/type",
            netNode(
                doc = "Active default network transport type (wifi, cellular, ethernet, bluetooth, vpn, none, unknown)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().type}\n" }
        )

        registry.registerFile(
            "/net/metered",
            netNode(
                doc = "Whether the active network is metered (true/false)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().metered}\n" }
        )

        registry.registerFile(
            "/net/vpn",
            netNode(
                doc = "Whether a VPN transport is currently active (true/false)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().vpn}\n" }
        )

        registry.registerFile(
            "/net/airplane_mode",
            netNode(
                doc = "Whether airplane mode is enabled (true/false)",
                watcher = source::watchAirplaneMode
            ) { "${source.isAirplaneMode()}\n" }
        )

        registry.registerFile(
            "/net/interface",
            netNode(
                doc = "Active default network interface name (or none)",
                watcher = source::watchConnectivity
            ) { "${source.snapshot().interfaceName ?: "none"}\n" }
        )

        registry.registerFile(
            "/net/ip",
            netNode(
                doc = "IP addresses assigned to the active default network (one per line, or none)",
                watcher = source::watchConnectivity
            ) { formatIpAddresses(source.snapshot().ipAddresses) }
        )

        registry.registerFile(
            "/net/dns",
            netNode(
                doc = "DNS server addresses for the active default network (one per line, or none)",
                watcher = source::watchConnectivity
            ) {
                val dns = source.snapshot().dnsServers
                if (dns.isEmpty()) "none\n" else dns.joinToString("\n", postfix = "\n")
            }
        )
    }
}
