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
    val addresses: List<String>
)

data class InterfaceAddressEntry(
    val interfaceName: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val addresses: List<InetAddress>
)

sealed class ListenTarget {
    abstract val interfaceName: String?
    abstract fun canonicalString(): String

    data class Ip(
        val address: String,
        override val interfaceName: String? = null
    ) : ListenTarget() {
        override fun canonicalString(): String =
            if (interfaceName != null) "$address@$interfaceName" else address
    }

    data class Cidr(
        val networkAddress: String,
        val prefixLength: Int,
        override val interfaceName: String? = null
    ) : ListenTarget() {
        override fun canonicalString(): String =
            if (interfaceName != null) "$networkAddress/$prefixLength@$interfaceName"
            else "$networkAddress/$prefixLength"
    }

    data class Interface(
        override val interfaceName: String
    ) : ListenTarget() {
        override fun canonicalString(): String = "@$interfaceName"
    }
}

object ListenAddressValidator {
    const val DEFAULT_HOST = "127.0.0.1"
    const val ALL_INTERFACES_HOST = "0.0.0.0"
    const val DEFAULT_PORT = 2222
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    private const val MAX_INTERFACE_NAME_LENGTH = 15

    private val IPV4_PATTERN = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
    private val IPV6_CHARS_PATTERN = Regex("^[0-9a-fA-F:.]+$")
    private val IFACE_NAME_PATTERN = Regex("^[a-zA-Z0-9._-]{1,$MAX_INTERFACE_NAME_LENGTH}$")

    /**
     * Validates and normalizes a numeric IPv4 or IPv6 literal without performing DNS lookups.
     * Returns null if [raw] is blank or not a valid numeric IP address.
     */
    fun normalizeIpLiteral(raw: String): String? = parseIpAddress(raw)?.hostAddress

    private fun parseIpAddress(raw: String): InetAddress? {
        val trimmed = raw.trim().removeSurrounding("[", "]")
        if (trimmed.isEmpty()) return null

        if (IPV4_PATTERN.matches(trimmed)) {
            val parts = trimmed.split('.')
            if (parts.any { it.toIntOrNull() !in 0..255 }) return null
            return try {
                val addr = InetAddress.getByName(trimmed)
                if (addr is Inet4Address) addr else null
            } catch (_: Exception) {
                null
            }
        }

        if (trimmed.contains(':') && IPV6_CHARS_PATTERN.matches(trimmed)) {
            return try {
                val addr = InetAddress.getByName(trimmed)
                if (addr is Inet6Address) addr else null
            } catch (_: Exception) {
                null
            }
        }

        return null
    }

    /**
     * Parses a listen target in one of:
     * `<ip>`, `<cidr>`, `@<iface>`, `<ip>@<iface>`, or `<cidr>@<iface>`.
     */
    fun parseListenTarget(raw: String): Result<ListenTarget> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Listen address cannot be empty"))
        }

        val atCount = trimmed.count { it == '@' }
        if (atCount > 1) {
            return Result.failure(IllegalArgumentException("Listen address can contain at most one '@'"))
        }

        val leftPart: String
        val ifaceName: String?
        if (atCount == 1) {
            val idx = trimmed.indexOf('@')
            leftPart = trimmed.substring(0, idx).trim()
            val rawIface = trimmed.substring(idx + 1).trim()
            if (!IFACE_NAME_PATTERN.matches(rawIface)) {
                return Result.failure(
                    IllegalArgumentException(
                        "Interface name must be 1-$MAX_INTERFACE_NAME_LENGTH characters (letters, digits, '.', '_', '-')"
                    )
                )
            }
            ifaceName = rawIface
            if (leftPart.isEmpty()) {
                return Result.success(ListenTarget.Interface(ifaceName))
            }
        } else {
            leftPart = trimmed
            ifaceName = null
        }

        if ('/' in leftPart) {
            val slashParts = leftPart.split('/')
            if (slashParts.size != 2 || slashParts[0].isBlank() || slashParts[1].isBlank()) {
                return Result.failure(IllegalArgumentException("Invalid CIDR notation"))
            }
            val baseAddr = parseIpAddress(slashParts[0])
                ?: return Result.failure(IllegalArgumentException("Invalid CIDR network address"))
            val maxPrefix = if (baseAddr is Inet4Address) 32 else 128
            val prefixLength = slashParts[1].trim().toIntOrNull()
            if (prefixLength == null || prefixLength !in 0..maxPrefix) {
                return Result.failure(
                    IllegalArgumentException("CIDR prefix must be between 0 and $maxPrefix")
                )
            }
            val maskedBytes = maskBytes(baseAddr.address, prefixLength)
            val networkAddress = InetAddress.getByAddress(maskedBytes).hostAddress
                ?: return Result.failure(IllegalArgumentException("Invalid CIDR network address"))
            return Result.success(
                ListenTarget.Cidr(
                    networkAddress = networkAddress,
                    prefixLength = prefixLength,
                    interfaceName = ifaceName
                )
            )
        }

        val ipAddr = parseIpAddress(leftPart)?.hostAddress
            ?: return Result.failure(IllegalArgumentException("Invalid IP address or interface target"))
        return Result.success(ListenTarget.Ip(address = ipAddr, interfaceName = ifaceName))
    }

    fun validateListenTarget(raw: String): Result<String> =
        parseListenTarget(raw).map { it.canonicalString() }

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
     * Returns true if binding to [host] can expose the server beyond the local device.
     */
    fun isPublicListenHost(host: String): Boolean {
        val target = parseListenTarget(host).getOrNull() ?: return true
        return when (target) {
            is ListenTarget.Ip -> {
                if (isAllInterfacesHost(target.address)) return true
                try {
                    !InetAddress.getByName(target.address).isLoopbackAddress
                } catch (_: Exception) {
                    true
                }
            }
            is ListenTarget.Cidr -> !isLoopbackOnlyCidr(target)
            is ListenTarget.Interface -> target.interfaceName != "lo"
        }
    }

    fun isAllInterfacesHost(host: String): Boolean {
        val normalized = normalizeIpLiteral(host) ?: return false
        return normalized == ALL_INTERFACES_HOST ||
            normalized == "::" ||
            normalized == "0:0:0:0:0:0:0:0"
    }

    /**
     * Returns true when [host] depends on runtime interface/IP matching rather than
     * always-available wildcard or loopback literals.
     */
    fun requiresDynamicResolution(host: String): Boolean {
        val target = parseListenTarget(host).getOrNull() ?: return false
        if (target is ListenTarget.Ip && target.interfaceName == null) {
            if (isAllInterfacesHost(target.address)) return false
            return try {
                !InetAddress.getByName(target.address).isLoopbackAddress
            } catch (_: Exception) {
                true
            }
        }
        return true
    }

    /**
     * Resolves all currently active [InetAddress] objects matching [rawTarget].
     * Always-available wildcard and loopback literals resolve immediately without scanning interfaces.
     */
    fun resolveAddresses(
        rawTarget: String,
        interfaces: List<InterfaceAddressEntry> = readInterfaceEntries()
    ): List<InetAddress> {
        val target = parseListenTarget(rawTarget).getOrNull() ?: return emptyList()

        if (target is ListenTarget.Ip && target.interfaceName == null) {
            val addr = parseIpAddress(target.address) ?: return emptyList()
            if (isAllInterfacesHost(target.address) || addr.isLoopbackAddress) {
                return listOf(addr)
            }
        }

        val allowLoopbackInterfaces = target.interfaceName != null || targetCanMatchLoopback(target)
        val matchingIfaces = interfaces.filter { iface ->
            iface.isUp &&
                (target.interfaceName == null || iface.interfaceName == target.interfaceName) &&
                (allowLoopbackInterfaces || !iface.isLoopback)
        }

        val targetBytes = when (target) {
            is ListenTarget.Ip -> parseIpAddress(target.address)?.address
            is ListenTarget.Cidr -> parseIpAddress(target.networkAddress)?.address
            is ListenTarget.Interface -> null
        }

        val includeLinkLocal = when (target) {
            is ListenTarget.Ip -> true
            is ListenTarget.Cidr ->
                targetBytes != null && InetAddress.getByAddress(targetBytes).isLinkLocalAddress
            is ListenTarget.Interface -> false
        }
        val includeLoopbackAddr = target.interfaceName == "lo" || targetCanMatchLoopback(target)

        val matched = mutableListOf<InetAddress>()
        for (iface in matchingIfaces) {
            for (addr in iface.addresses) {
                if (addr.isLoopbackAddress && !includeLoopbackAddr && !iface.isLoopback) continue
                if (addr.isLoopbackAddress && target is ListenTarget.Interface && !iface.isLoopback) {
                    continue
                }
                if (addr.isLinkLocalAddress && !includeLinkLocal) continue

                val matches = when (target) {
                    is ListenTarget.Interface -> true
                    is ListenTarget.Ip -> targetBytes != null && addr.address.contentEquals(targetBytes)
                    is ListenTarget.Cidr ->
                        targetBytes != null && cidrMatches(targetBytes, target.prefixLength, addr.address)
                }
                if (matches) {
                    matched.add(addr)
                }
            }
        }

        return matched
            .distinctBy { addressIdentityKey(it) }
            .sortedWith(
                compareBy<InetAddress>(
                    { it is Inet6Address },
                    { it.hostAddress.orEmpty() }
                )
            )
    }

    /**
     * Enumerates active non-loopback interfaces that currently have at least one
     * non-loopback, non-link-local IP address.
     */
    fun listActiveInterfaceOptions(
        interfaces: List<InterfaceAddressEntry> = readInterfaceEntries()
    ): List<NetworkInterfaceOption> {
        val options = mutableListOf<NetworkInterfaceOption>()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue

            val addresses = iface.addresses
                .asSequence()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct()
                .sortedWith(
                    compareBy<String>(
                        { ':' in it }, // IPv4 first
                        { it }
                    )
                )
                .toList()

            if (addresses.isNotEmpty()) {
                options.add(
                    NetworkInterfaceOption(
                        interfaceName = iface.interfaceName,
                        addresses = addresses
                    )
                )
            }
        }

        return options.sortedBy { it.interfaceName }
    }

    fun readInterfaceEntries(): List<InterfaceAddressEntry> {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: SocketException) {
            emptyList()
        }

        return interfaces.mapNotNull { iface ->
            val isUp = try {
                iface.isUp
            } catch (_: SocketException) {
                false
            }
            val isLoopback = try {
                iface.isLoopback
            } catch (_: SocketException) {
                false
            }
            InterfaceAddressEntry(
                interfaceName = iface.name,
                isUp = isUp,
                isLoopback = isLoopback,
                addresses = iface.inetAddresses.toList()
            )
        }
    }

    private fun isLoopbackOnlyCidr(target: ListenTarget.Cidr): Boolean {
        val bytes = parseIpAddress(target.networkAddress)?.address ?: return false
        return if (bytes.size == 4) {
            target.prefixLength >= 8 && (bytes[0].toInt() and 0xFF) == 127
        } else {
            target.prefixLength == 128 && InetAddress.getByAddress(bytes).isLoopbackAddress
        }
    }

    private fun targetCanMatchLoopback(target: ListenTarget): Boolean {
        return when (target) {
            is ListenTarget.Interface -> target.interfaceName == "lo"
            is ListenTarget.Ip -> parseIpAddress(target.address)?.isLoopbackAddress == true
            is ListenTarget.Cidr -> {
                val bytes = parseIpAddress(target.networkAddress)?.address ?: return false
                if (bytes.size == 4) {
                    val loopback = byteArrayOf(127, 0, 0, 0)
                    // True if CIDR intersects 127.0.0.0/8.
                    val overlapPrefix = minOf(target.prefixLength, 8)
                    cidrMatches(bytes, overlapPrefix, loopback)
                } else {
                    val loopback = ByteArray(16).apply { this[15] = 1 }
                    cidrMatches(bytes, target.prefixLength, loopback)
                }
            }
        }
    }

    private fun maskBytes(bytes: ByteArray, prefixLength: Int): ByteArray {
        val masked = bytes.copyOf()
        var remaining = prefixLength
        for (i in masked.indices) {
            when {
                remaining >= 8 -> remaining -= 8
                remaining > 0 -> {
                    val mask = (0xFF shl (8 - remaining)) and 0xFF
                    masked[i] = (masked[i].toInt() and mask).toByte()
                    remaining = 0
                }
                else -> masked[i] = 0
            }
        }
        return masked
    }

    private fun cidrMatches(networkBytes: ByteArray, prefixLength: Int, candidateBytes: ByteArray): Boolean {
        if (networkBytes.size != candidateBytes.size) return false
        var remaining = prefixLength
        for (i in networkBytes.indices) {
            if (remaining >= 8) {
                if (networkBytes[i] != candidateBytes[i]) return false
                remaining -= 8
            } else if (remaining > 0) {
                val mask = (0xFF shl (8 - remaining)) and 0xFF
                if ((networkBytes[i].toInt() and mask) != (candidateBytes[i].toInt() and mask)) {
                    return false
                }
                return true
            } else {
                return true
            }
        }
        return true
    }

    private fun addressIdentityKey(addr: InetAddress): String {
        val bytesHex = addr.address.joinToString("") { "%02x".format(it) }
        val scope = (addr as? Inet6Address)?.scopeId ?: 0
        return "$bytesHex:$scope"
    }
}

class ServerConfigStore(private val prefs: SharedPreferences) {

    constructor(context: Context) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun getConfig(): ServerListenConfig {
        val storedHost = prefs.getString(KEY_HOST, null)
        val host = storedHost?.let { ListenAddressValidator.validateListenTarget(it).getOrNull() }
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
        val normalized = ListenAddressValidator.validateListenTarget(host).getOrElse { err ->
            return Result.failure(err)
        }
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
