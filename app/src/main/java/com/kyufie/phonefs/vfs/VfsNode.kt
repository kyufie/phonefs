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

    val unit: VfsUnit?
        get() = null

    val capabilities: Set<VfsOperation>
        get() = buildSet {
            if (this@FileNode is ReadableFileNode<*>) add(VfsOperation.READ)
            if (this@FileNode is WritableFileNode<*>) add(VfsOperation.WRITE)
            if (this@FileNode is WatchableFileNode<*>) add(VfsOperation.WATCH)
            if (this@FileNode is ActionFileNode) add(VfsOperation.ACTION)
        }

    fun isSupported(): Boolean = true

    fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = emptySet()
}

/** Common base for file nodes that declare a typed [OutputFormat]. */
interface TypedOutputNode<T> : FileNode {
    val outputFormat: OutputFormat<T>
}

/** A readable file node constrained to produce values of type [T] matching [outputFormat]. */
interface ReadableFileNode<T> : TypedOutputNode<T> {
    fun readValue(): T
}

/** A watchable file node emitting values of type [T] formatted via [outputFormat]. */
interface WatchableFileNode<T> : TypedOutputNode<T> {
    override val outputFormat: TextOutputFormat<T>

    val watchMode: WatchMode
        get() = WatchMode.STATE

    fun subscribe(emit: (T) -> Unit): () -> Unit
}

/** A writable node whose input is parsed before its side effect is applied. */
interface WritableFileNode<T> : FileNode {
    /** Optional input constraint descriptor shown in README when writes accept a restricted format. */
    val writeFormat: ArgType?
        get() = null

    fun validateInput(content: String): T
    fun writeValue(value: T)
}

/** An actionable file node declaring its output format, arguments, and returning an [ActionOutput]. */
interface ActionFileNode : FileNode {
    val outputFormat: OutputFormat<*>

    val actionArgs: List<ActionArg>
        get() = emptyList()

    fun action(args: ActionArgs): ActionOutput

    fun action(args: ActionArgs, registerCancel: (() -> Unit) -> Unit): ActionOutput = action(args)
}

/**
 * Helper for [WatchMode.STATE] nodes backed by an invalidation callback: captures the baseline
 * formatted value before registering, then emits only when the formatted value changes.
 */
fun <T> subscribeStateChanges(
    read: () -> T,
    format: TextOutputFormat<T>,
    register: (() -> Unit) -> () -> Unit,
    emit: (T) -> Unit
): () -> Unit {
    val stateLock = Any()
    var lastFormatted = format.format(read())
    return register {
        val current = read()
        val formatted = format.format(current)
        val changed = synchronized(stateLock) {
            if (formatted != lastFormatted) {
                lastFormatted = formatted
                true
            } else {
                false
            }
        }
        if (changed) {
            emit(current)
        }
    }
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

class StaticFileNode<T>(
    private val value: T,
    override val outputFormat: OutputFormat<T>,
    override val doc: String,
    override val unit: VfsUnit? = null,
    private val supported: () -> Boolean = { true },
    private val permissions: Set<VfsPermission> = emptySet()
) : ReadableFileNode<T> {
    override fun readValue(): T = value

    override fun isSupported(): Boolean = supported()

    override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions

    companion object {
        fun bool(
            value: Boolean,
            doc: String,
            supported: () -> Boolean = { true },
            permissions: Set<VfsPermission> = emptySet()
        ) = StaticFileNode(value, OutputFormats.Bool, doc, unit = null, supported, permissions)

        fun line(
            value: String,
            doc: String,
            supported: () -> Boolean = { true },
            permissions: Set<VfsPermission> = emptySet()
        ) = StaticFileNode(value, OutputFormats.Line(), doc, unit = null, supported, permissions)

        fun int(
            value: Int,
            doc: String,
            unit: VfsUnit? = null,
            supported: () -> Boolean = { true },
            permissions: Set<VfsPermission> = emptySet()
        ) = StaticFileNode(value, OutputFormats.Integer, doc, unit, supported, permissions)

        fun float(
            value: Float,
            doc: String,
            unit: VfsUnit? = null,
            supported: () -> Boolean = { true },
            permissions: Set<VfsPermission> = emptySet()
        ) = StaticFileNode(value, OutputFormats.FloatDecimal, doc, unit, supported, permissions)
    }
}

/**
 * Placeholder for an unsupported readable node (`isSupported() == false`) that preserves its
 * declared [outputFormat] and capabilities without inventing a dummy [T] value.
 */
class UnsupportedReadableNode<T>(
    override val outputFormat: OutputFormat<T>,
    override val doc: String,
    override val unit: VfsUnit? = null,
    private val permissions: Set<VfsPermission> = emptySet()
) : ReadableFileNode<T> {
    override fun isSupported(): Boolean = false
    override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions
    override fun readValue(): T = throw VfsException.UnsupportedNodeException()
}

/**
 * Placeholder for an unsupported read+watch node (`isSupported() == false`) that preserves its
 * declared [outputFormat] and capabilities without inventing a dummy [T] value.
 */
class UnsupportedWatchableNode<T>(
    override val outputFormat: TextOutputFormat<T>,
    override val doc: String,
    override val unit: VfsUnit? = null,
    override val watchMode: WatchMode = WatchMode.STATE,
    private val permissions: Set<VfsPermission> = emptySet()
) : ReadableFileNode<T>, WatchableFileNode<T> {
    override fun isSupported(): Boolean = false
    override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions
    override fun readValue(): T = throw VfsException.UnsupportedNodeException()
    override fun subscribe(emit: (T) -> Unit): () -> Unit = throw VfsException.UnsupportedNodeException()
}

/**
 * Placeholder for an unsupported watch-only node (`isSupported() == false`).
 */
class UnsupportedWatchOnlyNode<T>(
    override val outputFormat: TextOutputFormat<T>,
    override val doc: String,
    override val unit: VfsUnit? = null,
    override val watchMode: WatchMode = WatchMode.EVENT,
    private val permissions: Set<VfsPermission> = emptySet()
) : WatchableFileNode<T> {
    override fun isSupported(): Boolean = false
    override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> = permissions
    override fun subscribe(emit: (T) -> Unit): () -> Unit = throw VfsException.UnsupportedNodeException()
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
