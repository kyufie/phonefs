package com.kyufie.phonefs.ssh

import android.content.Context
import org.apache.sshd.common.AttributeRepository.AttributeKey
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.session.ServerSession
import java.io.File
import java.security.PublicKey

data class KeyRestrictions(
    val allowExec: Boolean = true,
    val allowShell: Boolean = true,
    val forcedCommand: String? = null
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
    fun addKeyLine(rawLine: String, name: String? = null): Result<Unit> {
        val trimmed = rawLine.replace("\r", "").replace("\n", "").trim()
        if (trimmed.isEmpty()) {
            return Result.failure(AddKeyException.EmptyKeyException())
        }
        val sanitizedName = name?.replace("\r", "")?.replace("\n", "")?.trim()?.ifEmpty { null }
        return try {
            val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(trimmed)
            entry.resolvePublicKey(null, PublicKeyEntryResolver.FAILING)
            val existing = getKeyItems()
            if (existing.any { it.line == trimmed }) {
                return Result.failure(AddKeyException.DuplicateKeyException())
            }
            if (sanitizedName != null && existing.any { it.name == sanitizedName }) {
                return Result.failure(AddKeyException.DuplicateKeyNameException())
            }
            val block = buildString {
                if (sanitizedName != null) {
                    append(NAME_COMMENT_PREFIX)
                    append(sanitizedName)
                    append('\n')
                }
                append(trimmed)
                append('\n')
            }
            keysFile.appendText(block)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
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
            val content = buildString {
                for ((line1, name) in remaining) {
                    if (name != null) {
                        append(NAME_COMMENT_PREFIX)
                        append(name)
                        append('\n')
                    }
                    append(line1)
                    append('\n')
                }
            }
            keysFile.writeText(content)
        }
        return true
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
        for (line in getKeyLines()) {
            try {
                val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(line)
                val authorizedKey = entry.resolvePublicKey(session, PublicKeyEntryResolver.FAILING)
                if (authorizedKey != null && KeyUtils.compareKeys(authorizedKey, key)) {
                    session.setAttribute(KEY_RESTRICTIONS_ATTR, parseRestrictions(entry))
                    return true
                }
            } catch (_: Exception) {
                // Skip malformed or unsupported key entries
            }
        }
        return false
    }

    private fun parseRestrictions(entry: AuthorizedKeyEntry): KeyRestrictions {
        val options = entry.loginOptions ?: emptyMap()
        val restrictAll = options.containsKey("restrict")
        val noPty = options.containsKey("no-pty") || restrictAll
        val forcedCommand = options["command"]
        val allowShell = !noPty && forcedCommand == null && !options.containsKey("no-shell")
        return KeyRestrictions(
            allowExec = true,
            allowShell = allowShell,
            forcedCommand = forcedCommand
        )
    }

    companion object {
        private const val NAME_COMMENT_PREFIX = "# name:"
        val KEY_RESTRICTIONS_ATTR = AttributeKey<KeyRestrictions>()
    }
}
