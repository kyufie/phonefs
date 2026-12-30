package com.kyufie.phonefs.providers

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges

internal val IP_LIST_FORMAT: TextOutputFormat<List<String>> = OutputFormats.Delimited(
    itemFormat = OutputFormats.Line(),
    separator = " ",
    emptyToken = "none"
)

/**
 * Reads IP addresses assigned to any active Android [Network] matching [transport].
 */
@Suppress("DEPRECATION")
internal fun readTransportIpAddresses(
    connectivityManager: ConnectivityManager?,
    transport: Int
): List<String> {
    val cm = connectivityManager ?: return emptyList()
    val ips = LinkedHashSet<String>()
    for (network in cm.allNetworks) {
        val caps = cm.getNetworkCapabilities(network) ?: continue
        if (!caps.hasTransport(transport)) continue
        val linkProps = cm.getLinkProperties(network) ?: continue
        for (linkAddress in linkProps.linkAddresses) {
            linkAddress.address?.hostAddress?.let { ips.add(it) }
        }
    }
    return ips.toList()
}

/**
 * Watches connectivity and link-property changes for networks matching [transport].
 */
internal fun watchTransportNetwork(
    connectivityManager: ConnectivityManager?,
    transport: Int,
    onChanged: () -> Unit
): () -> Unit {
    val cm = connectivityManager ?: return {}
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onChanged()
        override fun onLost(network: Network) = onChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            onChanged()

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            onChanged()
    }
    val request = NetworkRequest.Builder()
        .addTransportType(transport)
        .build()
    val registered = try {
        cm.registerNetworkCallback(request, callback)
        true
    } catch (_: SecurityException) {
        false
    }
    return {
        if (registered) {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            }
        }
    }
}

/**
 * Builds a typed read-only or read+watch [FileNode] for network providers, capturing the baseline
 * value before registering [watcher] so state changes emit cleanly.
 */
internal fun <T> netNode(
    doc: String,
    format: TextOutputFormat<T>,
    unit: VfsUnit? = null,
    watchable: Boolean = true,
    supported: () -> Boolean = { true },
    permissions: Set<VfsPermission> = emptySet(),
    watcher: ((() -> Unit) -> () -> Unit)? = null,
    reader: () -> T
): FileNode {
    val canWatch = watchable && watcher != null
    if (!canWatch) {
        return object : ReadableFileNode<T> {
            override val doc: String = doc
            override val unit: VfsUnit? = unit
            override val outputFormat: TextOutputFormat<T> = format

            override fun isSupported(): Boolean = supported()

            override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions

            override fun readValue(): T = reader()
        }
    }
    return object : ReadableFileNode<T>, WatchableFileNode<T> {
        override val doc: String = doc
        override val unit: VfsUnit? = unit
        override val outputFormat: TextOutputFormat<T> = format

        override fun isSupported(): Boolean = supported()

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions

        override fun readValue(): T = reader()

        override fun subscribe(emit: (T) -> Unit): () -> Unit =
            subscribeStateChanges(reader, format, checkNotNull(watcher), emit)
    }
}
