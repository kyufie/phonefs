package com.kyufie.phonefs.ssh

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

data class ServerListenConfig(
    val host: String = ListenAddressValidator.DEFAULT_HOST,
    val port: Int = ListenAddressValidator.DEFAULT_PORT
)

data class NetworkInterfaceOption(
    val interfaceName: String,
    val address: String
)

object ListenAddressValidator {
    const val DEFAULT_HOST = "127.0.0.1"
    const val ALL_INTERFACES_HOST = "0.0.0.0"
    const val DEFAULT_PORT = 2222
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    private val IPV4_PATTERN = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
    private val IPV6_CHARS_PATTERN = Regex("^[0-9a-fA-F:.]+$")

    /**
     * Validates and normalizes a numeric IPv4 or IPv6 literal without performing DNS lookups.
     * Returns null if [raw] is blank or not a valid numeric IP address.
     */
    fun normalizeIpLiteral(raw: String): String? {
        val trimmed = raw.trim().removeSurrounding("[", "]")
        if (trimmed.isEmpty()) return null

        if (IPV4_PATTERN.matches(trimmed)) {
            val parts = trimmed.split('.')
            if (parts.any { it.toIntOrNull() !in 0..255 }) return null
            return try {
                val addr = InetAddress.getByName(trimmed)
                if (addr is Inet4Address) addr.hostAddress else null
            } catch (_: Exception) {
                null
            }
        }

        if (trimmed.contains(':') && IPV6_CHARS_PATTERN.matches(trimmed)) {
            return try {
                val addr = InetAddress.getByName(trimmed)
                if (addr is Inet6Address) addr.hostAddress else null
            } catch (_: Exception) {
                null
            }
        }

        return null
    }

    fun isValidPort(port: Int): Boolean = port in MIN_PORT..MAX_PORT

    fun validatePort(raw: String): Result<Int> {
        val port = raw.trim().toIntOrNull()
            ?: return Result.failure(IllegalArgumentException("Port must be a number ($MIN_PORT-$MAX_PORT)"))
        if (!isValidPort(port)) {
            return Result.failure(IllegalArgumentException("Port must be between $MIN_PORT and $MAX_PORT"))
        }
        return Result.success(port)
    }

    /**
     * Returns true if binding to [host] exposes the server beyond the local device.
     */
    fun isPublicListenHost(host: String): Boolean {
        val normalized = normalizeIpLiteral(host) ?: return true
        if (isAllInterfacesHost(normalized)) return true
        return try {
            !InetAddress.getByName(normalized).isLoopbackAddress
        } catch (_: Exception) {
            true
        }
    }

    fun isAllInterfacesHost(host: String): Boolean {
        val normalized = normalizeIpLiteral(host) ?: return false
        return normalized == ALL_INTERFACES_HOST ||
            normalized == "::" ||
            normalized == "0:0:0:0:0:0:0:0"
    }

    /**
     * Enumerates active non-loopback, non-link-local interface IP addresses.
     */
    fun listActiveInterfaceOptions(): List<NetworkInterfaceOption> {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: SocketException) {
            emptyList()
        }

        val options = mutableListOf<NetworkInterfaceOption>()
        for (iface in interfaces) {
            val isUp = try {
                iface.isUp && !iface.isLoopback
            } catch (_: SocketException) {
                false
            }
            if (!isUp) continue

            val addresses = iface.inetAddresses.toList()
            for (addr in addresses) {
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                val hostAddr = addr.hostAddress?.substringBefore('%') ?: continue
                options.add(
                    NetworkInterfaceOption(
                        interfaceName = iface.name,
                        address = hostAddr
                    )
                )
            }
        }

        return options.sortedWith(
            compareBy<NetworkInterfaceOption>(
                { ':' in it.address }, // IPv4 first
                { it.interfaceName },
                { it.address }
            )
        )
    }
}

class ServerConfigStore(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun getConfig(): ServerListenConfig {
        val storedHost = prefs.getString(KEY_HOST, null)
        val host = storedHost?.let { ListenAddressValidator.normalizeIpLiteral(it) }
            ?: ListenAddressValidator.DEFAULT_HOST
        val storedPort = prefs.getInt(KEY_PORT, ListenAddressValidator.DEFAULT_PORT)
        val port = if (ListenAddressValidator.isValidPort(storedPort)) {
            storedPort
        } else {
            ListenAddressValidator.DEFAULT_PORT
        }
        return ServerListenConfig(host = host, port = port)
    }

    fun saveHost(host: String): Result<String> {
        val normalized = ListenAddressValidator.normalizeIpLiteral(host)
            ?: return Result.failure(IllegalArgumentException("Invalid IP address"))
        prefs.edit { putString(KEY_HOST, normalized) }
        return Result.success(normalized)
    }

    fun savePort(port: Int): Result<Int> {
        if (!ListenAddressValidator.isValidPort(port)) {
            return Result.failure(
                IllegalArgumentException(
                    "Port must be between ${ListenAddressValidator.MIN_PORT} and ${ListenAddressValidator.MAX_PORT}"
                )
            )
        }
        prefs.edit { putInt(KEY_PORT, port) }
        return Result.success(port)
    }

    companion object {
        private const val PREFS_NAME = "phonefs_server_prefs"
        private const val KEY_HOST = "listen_host"
        private const val KEY_PORT = "listen_port"
    }
}
