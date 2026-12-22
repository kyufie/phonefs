package com.kyufie.phonefs.providers

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission

/**
 * Formats a list of IP addresses as one per line, or `"none\n"` when empty.
 */
internal fun formatIpAddresses(ips: List<String>): String {
    return if (ips.isEmpty()) "none\n" else ips.joinToString("\n", postfix = "\n")
}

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
 * Builds a read-only or read+watch [FileNode] for network providers, deduplicating
 * consecutive identical values on watch.
 */
internal fun netNode(
    doc: String,
    watchable: Boolean = true,
    supported: () -> Boolean = { true },
    permissions: Set<VfsPermission> = emptySet(),
    watcher: ((() -> Unit) -> () -> Unit)? = null,
    reader: () -> String
): FileNode {
    val canWatch = watchable && watcher != null
    return object : FileNode {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> = if (canWatch) {
            setOf(VfsOperation.READ, VfsOperation.WATCH)
        } else {
            setOf(VfsOperation.READ)
        }

        override fun isSupported(): Boolean = supported()

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions

        override fun read(): String = reader()

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val sub = checkNotNull(watcher)
            val stateLock = Any()
            var lastEmitted: String? = null
            return synchronized(stateLock) {
                val unsub = sub {
                    val toEmit = synchronized(stateLock) {
                        val current = reader()
                        if (lastEmitted != null && current != lastEmitted) {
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
                lastEmitted = reader()
                unsub
            }
        }
    }
}
