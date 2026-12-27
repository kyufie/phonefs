package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry

data class ConnectivityCapabilitiesInfo(
    val validated: Boolean,
    val type: String,
    val metered: Boolean,
    val vpn: Boolean
)

data class ConnectivityLinkInfo(
    val interfaceName: String?,
    val ipAddresses: List<String>,
    val dnsServers: List<String>
)

data class ConnectivityUpdate(
    val connected: Boolean,
    val capabilities: ConnectivityCapabilitiesInfo?,
    val link: ConnectivityLinkInfo?
) {
    companion object {
        val DISCONNECTED = ConnectivityUpdate(
            connected = false,
            capabilities = ConnectivityCapabilitiesInfo(
                validated = false,
                type = "none",
                metered = false,
                vpn = false
            ),
            link = ConnectivityLinkInfo(
                interfaceName = null,
                ipAddresses = emptyList(),
                dnsServers = emptyList()
            )
        )
    }
}

data class ConnectivitySnapshot(
    val connected: Boolean,
    val validated: Boolean,
    val type: String,
    val metered: Boolean,
    val vpn: Boolean,
    val interfaceName: String?,
    val ipAddresses: List<String>,
    val dnsServers: List<String>
) {
    fun toUpdate(): ConnectivityUpdate = ConnectivityUpdate(
        connected = connected,
        capabilities = ConnectivityCapabilitiesInfo(
            validated = validated,
            type = type,
            metered = metered,
            vpn = vpn
        ),
        link = ConnectivityLinkInfo(
            interfaceName = interfaceName,
            ipAddresses = ipAddresses,
            dnsServers = dnsServers
        )
    )
}

/**
 * Tracks default network state directly from [ConnectivityManager.NetworkCallback] payloads
 * without calling synchronous `ConnectivityManager` getters inside callbacks.
 */
internal class ConnectivityCallbackTracker<N> {
    private var activeNetwork: N? = null
    private var capsInfo: ConnectivityCapabilitiesInfo? = null
    private var linkInfo: ConnectivityLinkInfo? = null

    @Synchronized
    fun onAvailable(network: N): ConnectivityUpdate {
        if (network != activeNetwork) {
            activeNetwork = network
            capsInfo = null
            linkInfo = null
        }
        return ConnectivityUpdate(
            connected = true,
            capabilities = capsInfo,
            link = linkInfo
        )
    }

    @Synchronized
    fun onCapabilitiesChanged(network: N, caps: ConnectivityCapabilitiesInfo): ConnectivityUpdate {
        if (network != activeNetwork) {
            activeNetwork = network
            linkInfo = null
        }
        capsInfo = caps
        return ConnectivityUpdate(
            connected = true,
            capabilities = capsInfo,
            link = linkInfo
        )
    }

    @Synchronized
    fun onLinkPropertiesChanged(network: N, link: ConnectivityLinkInfo): ConnectivityUpdate {
        if (network != activeNetwork) {
            activeNetwork = network
            capsInfo = null
        }
        linkInfo = link
        return ConnectivityUpdate(
            connected = true,
            capabilities = capsInfo,
            link = linkInfo
        )
    }

    @Synchronized
    fun onLost(network: N): ConnectivityUpdate? {
        if (activeNetwork != null && network != activeNetwork) {
            return null
        }
        activeNetwork = null
        capsInfo = null
        linkInfo = null
        return ConnectivityUpdate.DISCONNECTED
    }
}

interface ConnectivitySource {
    fun snapshot(): ConnectivitySnapshot
    fun watchConnectivity(onUpdate: (ConnectivityUpdate) -> Unit): () -> Unit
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
        val capsInfo = capabilitiesInfo(caps)
        val link = linkInfo(connectivityManager.getLinkProperties(network))

        return ConnectivitySnapshot(
            connected = caps != null,
            validated = capsInfo.validated,
            type = capsInfo.type,
            metered = capsInfo.metered,
            vpn = capsInfo.vpn,
            interfaceName = link.interfaceName,
            ipAddresses = link.ipAddresses,
            dnsServers = link.dnsServers
        )
    }

    override fun watchConnectivity(onUpdate: (ConnectivityUpdate) -> Unit): () -> Unit {
        val tracker = ConnectivityCallbackTracker<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onUpdate(tracker.onAvailable(network))
            }

            override fun onLost(network: Network) {
                tracker.onLost(network)?.let(onUpdate)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                onUpdate(tracker.onCapabilitiesChanged(network, capabilitiesInfo(networkCapabilities)))
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties
            ) {
                onUpdate(tracker.onLinkPropertiesChanged(network, linkInfo(linkProperties)))
            }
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

    private fun capabilitiesInfo(caps: NetworkCapabilities?): ConnectivityCapabilitiesInfo {
        if (caps == null) {
            return ConnectivityCapabilitiesInfo(
                validated = false,
                type = "none",
                metered = false,
                vpn = false
            )
        }
        val notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))
        return ConnectivityCapabilitiesInfo(
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            type = resolveTransportType(caps),
            metered = !notMetered,
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        )
    }

    private fun linkInfo(linkProps: LinkProperties?): ConnectivityLinkInfo {
        return ConnectivityLinkInfo(
            interfaceName = linkProps?.interfaceName?.takeIf { it.isNotBlank() },
            ipAddresses = linkProps?.linkAddresses?.mapNotNull { it.address?.hostAddress } ?: emptyList(),
            dnsServers = linkProps?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
        )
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
            connectivityNode(
                doc = "Whether a default data network is connected (true/false)"
            ) { "${it.connected}\n" }
        )

        registry.registerFile(
            "/net/validated",
            connectivityNode(
                doc = "Whether the active network has verified internet access (true/false)"
            ) { update -> update.capabilities?.let { "${it.validated}\n" } }
        )

        registry.registerFile(
            "/net/type",
            connectivityNode(
                doc = "Active default network transport type (wifi, cellular, ethernet, bluetooth, vpn, none, unknown)"
            ) { update -> update.capabilities?.let { "${it.type}\n" } }
        )

        registry.registerFile(
            "/net/metered",
            connectivityNode(
                doc = "Whether the active network is metered (true/false)"
            ) { update -> update.capabilities?.let { "${it.metered}\n" } }
        )

        registry.registerFile(
            "/net/vpn",
            connectivityNode(
                doc = "Whether a VPN transport is currently active (true/false)"
            ) { update -> update.capabilities?.let { "${it.vpn}\n" } }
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
            connectivityNode(
                doc = "Active default network interface name (or none)"
            ) { update -> update.link?.let { "${it.interfaceName ?: "none"}\n" } }
        )

        registry.registerFile(
            "/net/ip",
            connectivityNode(
                doc = "IP addresses assigned to the active default network (one per line, or none)"
            ) { update -> update.link?.let { formatIpAddresses(it.ipAddresses) } }
        )

        registry.registerFile(
            "/net/dns",
            connectivityNode(
                doc = "DNS server addresses for the active default network (one per line, or none)"
            ) { update ->
                update.link?.let {
                    if (it.dnsServers.isEmpty()) "none\n" else it.dnsServers.joinToString("\n", postfix = "\n")
                }
            }
        )
    }

    private fun connectivityNode(
        doc: String,
        fromUpdate: (ConnectivityUpdate) -> String?
    ): FileNode = object : FileNode {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> = setOf(VfsOperation.READ, VfsOperation.WATCH)

        override fun read(): String =
            checkNotNull(fromUpdate(source.snapshot().toUpdate()))

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            return synchronized(stateLock) {
                var lastEmitted = read()
                source.watchConnectivity { update ->
                    val toEmit = synchronized(stateLock) {
                        val current = fromUpdate(update) ?: return@synchronized null
                        if (current != lastEmitted) {
                            lastEmitted = current
                            current
                        } else {
                            null
                        }
                    }
                    if (toEmit != null) {
                        emit(toEmit)
                    }
                }
            }
        }
    }
}
