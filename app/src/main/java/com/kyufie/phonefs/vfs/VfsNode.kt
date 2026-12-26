package com.kyufie.phonefs.vfs

import java.util.concurrent.ConcurrentHashMap

enum class NodeType {
    DIRECTORY,
    FILE
}

data class VfsEntry(
    val name: String,
    val type: NodeType,
    val capabilities: Set<VfsOperation> = emptySet(),
    val supported: Boolean = true
)

sealed class VfsException(private val detail: String) : Exception(detail) {
    private var pathContext: String? = null
    override val message: String
        get() = pathContext?.let { "$it: $detail" } ?: detail

    class NotFoundException : VfsException("No such file or directory")
    class NotADirectoryException : VfsException("Not a directory")
    class IsADirectoryException : VfsException("Is a directory")
    class UnsupportedReadException : VfsException("Node does not support read")
    class UnsupportedWatchException : VfsException("Node does not support watch")
    class UnsupportedWriteException : VfsException("Node does not support write")
    class UnsupportedActionException : VfsException("Node does not support action")
    class UnsupportedNodeException : VfsException("Node is not supported by this device")
    class PermissionDeniedException(reason: String) : VfsException("Permission denied: $reason")
    fun atPath(path: String): VfsException {
        if (pathContext == null) pathContext = path
        return this
    }
}

sealed class ProviderException(
    private val detail: String,
    cause: Throwable? = null
) : Exception(detail, cause) {
    private var pathContext: String? = null
    override val message: String
        get() = pathContext?.let { "$it: $detail" } ?: detail

    class InvalidValueException(message: String) : ProviderException(message)
    class FailureException(message: String, cause: Throwable) : ProviderException(message, cause)

    fun atPath(path: String): ProviderException {
        if (pathContext == null) pathContext = path
        return this
    }
}

enum class WatchMode {
    STATE,
    EVENT
}

enum class WatchStopReason {
    COMPLETED,
    IDLE_TIMEOUT,
    DURATION_ELAPSED,
    CANCELLED
}

sealed interface VfsNode

interface FileNode : VfsNode {
    val doc: String

    val capabilities: Set<VfsOperation>
        get() = setOf(VfsOperation.READ)

    val watchMode: WatchMode
        get() = WatchMode.STATE

    val isBinary: Boolean
        get() = false

    val actionArgs: List<ActionArg>
        get() = emptyList()

    fun read(): String

    fun readBytes(): ByteArray = read().toByteArray(Charsets.UTF_8)

    fun subscribe(emit: (String) -> Unit): () -> Unit {
        throw UnsupportedOperationException("Watch is not supported")
    }

    fun action(args: ActionArgs): ActionOutput {
        throw UnsupportedOperationException("Action is not supported")
    }

    fun isSupported(): Boolean = true

    fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = emptySet()
}

/** A writable node whose input is parsed before its side effect is applied. */
interface WritableFileNode<T> : FileNode {
    fun validateInput(content: String): T
    fun writeValue(value: T)
}

/** Parsers for written values, throwing [ProviderException.InvalidValueException] on bad input. */
object ValueParsers {
    fun integer(
        label: String,
        range: IntRange? = null,
        minimum: Int? = null
    ): (String) -> Int = { content ->
        val valueText = content.trim()
        val value = valueText.toIntOrNull()
            ?: throw ProviderException.InvalidValueException("Invalid $label '$valueText': expected integer")
        if (range != null && value !in range) {
            throw ProviderException.InvalidValueException("$label out of range ($value): expected ${range.first}..${range.last}")
        }
        if (minimum != null && value < minimum) {
            throw ProviderException.InvalidValueException("$label must be at least $minimum ($value)")
        }
        value
    }

    fun boolean(label: String): (String) -> Boolean = { content ->
        when (val value = content.trim().lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> throw ProviderException.InvalidValueException("Invalid $label value '$value': expected 'true' or 'false'")
        }
    }

    /** Matches one of [choices] by its lowercase [wireName], ignoring the input's case. */
    fun <T> choice(
        label: String,
        choices: List<T>,
        wireName: (T) -> String
    ): (String) -> T = { content ->
        val value = content.trim().lowercase()
        choices.firstOrNull { wireName(it) == value }
            ?: throw ProviderException.InvalidValueException(
                "Invalid $label value '$value': expected one of ${choices.joinToString(", ", transform = wireName)}"
            )
    }

    /** A single line of plain text, without its trailing line break. */
    fun line(label: String, allowBlank: Boolean = false): (String) -> String = { content ->
        val value = content.trimEnd('\r', '\n')
        if (value.any { it.isISOControl() }) {
            throw ProviderException.InvalidValueException("$label must be a single line of plain text")
        }
        if (!allowBlank && value.isBlank()) {
            throw ProviderException.InvalidValueException("$label must not be blank")
        }
        value
    }
}

class StaticFileNode(
    private val content: String,
    override val doc: String,
    private val supported: () -> Boolean = { true }
) : FileNode {
    override fun read(): String = content

    override fun isSupported(): Boolean = supported()
}

class DirectoryNode : VfsNode {
    private val children = ConcurrentHashMap<String, VfsNode>()

    fun get(name: String): VfsNode? = children[name]

    fun put(name: String, node: VfsNode) {
        children[name] = node
    }

    fun getOrCreateDirectory(name: String, fullPathForError: String): DirectoryNode {
        val existing = children[name]
        if (existing is DirectoryNode) {
            return existing
        }
        if (existing != null) {
            throw IllegalStateException("Path conflict at $fullPathForError: file already exists")
        }
        val created = DirectoryNode()
        return when (val raced = children.putIfAbsent(name, created)) {
            null -> created
            is DirectoryNode -> raced
            else -> throw IllegalStateException("Path conflict at $fullPathForError: file already exists")
        }
    }

    fun entries(): List<Pair<String, VfsNode>> {
        return children.entries.sortedBy { it.key }.map { it.key to it.value }
    }
}

interface VfsRegistry {
    fun registerFile(path: String, node: FileNode)
    fun registerDirectory(path: String, dir: DirectoryNode = DirectoryNode()): DirectoryNode
}

interface VfsDriver {
    fun register(registry: VfsRegistry)
}
