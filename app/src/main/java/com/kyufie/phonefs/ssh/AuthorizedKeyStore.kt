package com.kyufie.phonefs.ssh

import android.content.Context
import com.kyufie.phonefs.vfs.AccessScope
import org.apache.sshd.common.AttributeRepository.AttributeKey
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.session.ServerSession
import java.io.File
import java.io.IOException
import java.security.PublicKey

data class KeyRestrictions(
    val allowExec: Boolean = true,
    val allowShell: Boolean = true,
    val forcedCommand: String? = null,
    val scope: AccessScope? = null
)

data class AuthorizedKeyItem(
    val line: String,
    val name: String? = null
)

/** Typed validation failures returned by [AuthorizedKeyStore.addKeyLine]. */
sealed class AddKeyException(message: String) : IllegalArgumentException(message) {
    class EmptyKeyException : AddKeyException("Key line is empty")
    class DuplicateKeyException : AddKeyException("Key already exists")
    class DuplicateKeyNameException : AddKeyException("Key name already exists")
    class InvalidScopeException : AddKeyException("Invalid phonefs-allow value")
    class KeyNotFoundException : AddKeyException("Key no longer exists")
    class AmbiguousOptionException : AddKeyException("Ambiguous option value")
    class UnsupportedOptionException(val option: String) : AddKeyException("Unsupported key option: $option")
}

class AuthorizedKeyStore internal constructor(
    private val keysFile: File
) : PublickeyAuthenticator {

    constructor(context: Context) : this(File(context.filesDir, "authorized_keys"))

    @Synchronized
    fun getKeyLines(): List<String> = getKeyItems().map { it.line }

    @Synchronized
    fun getKeyItems(): List<AuthorizedKeyItem> {
        if (!keysFile.exists()) {
            return emptyList()
        }
        val items = mutableListOf<AuthorizedKeyItem>()
        var pendingName: String? = null
        for (rawLine in keysFile.readLines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                pendingName = null
                continue
            }
            if (trimmed.startsWith("#")) {
                pendingName = if (trimmed.startsWith(NAME_COMMENT_PREFIX)) {
                    trimmed.removePrefix(NAME_COMMENT_PREFIX).trim().ifEmpty { null }
                } else {
                    null
                }
                continue
            }
            items.add(AuthorizedKeyItem(line = trimmed, name = pendingName))
            pendingName = null
        }
        return items
    }

    @Synchronized
    fun addKeyLine(rawLine: String, name: String? = null): Result<Unit> = runCatching {
        val existing = getKeyItems()
        write(existing + validate(rawLine, name, existing))
    }

    /** Replaces the entry for [oldLine] in place. */
    @Synchronized
    fun updateKeyLine(oldLine: String, newLine: String, name: String? = null): Result<Unit> = runCatching {
        val existing = getKeyItems()
        val index = existing.indexOfFirst { it.line == oldLine.trim() }
        if (index < 0) throw AddKeyException.KeyNotFoundException()
        val others = existing.filterIndexed { i, _ -> i != index }
        val item = validate(newLine, name, others)
        write(existing.toMutableList().apply { set(index, item) })
    }

    @Synchronized
    fun removeKeyLine(line: String): Boolean {
        val target = line.trim()
        val existing = getKeyItems()
        val remaining = existing.filterNot { it.line == target }
        if (remaining.size == existing.size) {
            return false
        }
        if (remaining.isEmpty()) {
            clearKeys()
        } else {
            write(remaining)
        }
        return true
    }

    private fun validate(rawLine: String, name: String?, others: List<AuthorizedKeyItem>): AuthorizedKeyItem {
        val trimmed = rawLine.replace("\r", "").replace("\n", "").trim()
        if (trimmed.isEmpty()) throw AddKeyException.EmptyKeyException()
        val sanitizedName = name?.replace("\r", "")?.replace("\n", "")?.trim()?.ifEmpty { null }
        val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(trimmed)
        val key = entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
        unsupportedOption(entry)?.let { throw AddKeyException.UnsupportedOptionException(it) }
        if (parseRestrictions(entry) == null) throw AddKeyException.InvalidScopeException()
        // What the editor shows must be what the server enforces.
        val options = entry.loginOptions.orEmpty().mapKeys { it.key.lowercase() }
        val shown = KeyLine.parse(trimmed)
        if (listOf("command", SCOPE_OPTION).any { it in options && options[it] != shown.value(it) }) {
            throw AddKeyException.AmbiguousOptionException()
        }
        if (others.any { it.line == trimmed || hasKey(it.line, key) }) {
            throw AddKeyException.DuplicateKeyException()
        }
        if (sanitizedName != null && others.any { it.name == sanitizedName }) {
            throw AddKeyException.DuplicateKeyNameException()
        }
        return AuthorizedKeyItem(trimmed, sanitizedName)
    }

    /** Replaces the file atomically, since the server process reads it while the UI writes. */
    private fun write(items: List<AuthorizedKeyItem>) {
        val content = buildString {
            for ((line, name) in items) {
                if (name != null) append(NAME_COMMENT_PREFIX).append(name).append('\n')
                append(line).append('\n')
            }
        }
        val temp = File(keysFile.path + ".tmp")
        temp.writeText(content)
        if (!temp.renameTo(keysFile)) throw IOException("Could not save authorized keys")
    }

    @Synchronized
    fun clearKeys() {
        if (keysFile.exists()) {
            keysFile.delete()
        }
    }

    override fun authenticate(
        username: String?,
        key: PublicKey?,
        session: ServerSession?
    ): Boolean {
        if (key == null || session == null) return false
        // Every entry for this key must be enforceable and agree; otherwise deny,
        // so that a looser entry can never override a stricter one.
        val restrictions = getKeyLines()
            .mapNotNull { line -> parseEntry(line)?.takeIf { matches(it, key, session) } }
            .map { entry -> if (unsupportedOption(entry) == null) parseRestrictions(entry) else null }
            .distinct()
            .singleOrNull() ?: return false
        session.setAttribute(KEY_RESTRICTIONS_ATTR, restrictions)
        return true
    }

    private fun parseEntry(line: String): AuthorizedKeyEntry? = try {
        AuthorizedKeyEntry.parseAuthorizedKeyEntry(line)
    } catch (_: Exception) {
        null // Skip malformed entries
    }

    private fun matches(entry: AuthorizedKeyEntry, key: PublicKey, session: ServerSession?): Boolean = try {
        val authorizedKey = entry.resolvePublicKey(session, PublicKeyEntryResolver.FAILING)
        authorizedKey != null && KeyUtils.compareKeys(authorizedKey, key)
    } catch (_: Exception) {
        false // Skip unsupported key types
    }

    private fun hasKey(line: String, key: PublicKey?): Boolean =
        key != null && parseEntry(line)?.let { matches(it, key, null) } == true

    private fun unsupportedOption(entry: AuthorizedKeyEntry): String? =
        entry.loginOptions?.keys?.firstOrNull { it.lowercase() !in SUPPORTED_OPTIONS }

    /** Returns null if the scope is malformed, so that the key is refused rather than unrestricted. */
    private fun parseRestrictions(entry: AuthorizedKeyEntry): KeyRestrictions? {
        val options = entry.loginOptions.orEmpty().mapKeys { it.key.lowercase() }
        val restrictAll = options.containsKey("restrict")
        val noPty = options.containsKey("no-pty") || restrictAll
        val forcedCommand = options["command"]
        val allowShell = !noPty && forcedCommand == null && !options.containsKey("no-shell")
        val scope = options[SCOPE_OPTION]?.let { AccessScope.parse(it) ?: return null }
        return KeyRestrictions(
            scope = scope,
            allowExec = true,
            allowShell = allowShell,
            forcedCommand = forcedCommand
        )
    }

    companion object {
        private const val NAME_COMMENT_PREFIX = "# name:"

        private const val SCOPE_OPTION = "phonefs-allow"

        // Options that are enforced, or that only disable features the server never offers.
        private val SUPPORTED_OPTIONS = setOf(
            "restrict", "no-pty", "no-shell", "command",
            "no-port-forwarding", "no-agent-forwarding", "no-x11-forwarding", "no-user-rc", SCOPE_OPTION
        )
        val KEY_RESTRICTIONS_ATTR = AttributeKey<KeyRestrictions>()
    }
}
