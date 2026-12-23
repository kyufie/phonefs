package com.kyufie.phonefs.vfs

import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class VirtualFileSystem(
    drivers: List<VfsDriver> = emptyList(),
    private val permissionChecker: PermissionChecker = PermissionChecker { true }
) : VfsRegistry {

    private val root = DirectoryNode()

    init {
        drivers.forEach { it.register(this) }
        generateReadmes(root)
    }

    override fun registerFile(path: String, node: FileNode) {
        val segments = normalizeSegments(path)
        require(segments.isNotEmpty()) { "Cannot register a file at root '/'" }
        val parent = ensureParentDirectory(segments)
        val leaf = segments.last()
        check(parent.get(leaf) !is DirectoryNode) {
            "Path conflict at ${formatPath(segments)}: directory already exists"
        }
        parent.put(leaf, node)
    }

    override fun registerDirectory(path: String, dir: DirectoryNode): DirectoryNode {
        val segments = normalizeSegments(path)
        require(segments.isNotEmpty()) { "Cannot register a directory at root '/'" }
        val parent = ensureParentDirectory(segments)
        val leaf = segments.last()
        check(parent.get(leaf) !is FileNode) {
            "Path conflict at ${formatPath(segments)}: file already exists"
        }
        parent.put(leaf, dir)
        return dir
    }

    private fun generateReadmes(dir: DirectoryNode) {
        val entries = dir.entries()
        for ((_, child) in entries) {
            if (child is DirectoryNode) {
                generateReadmes(child)
            }
        }

        val hasFileNodes = entries.any { (name, child) ->
            name != README_NAME && child is FileNode
        }
        if (!hasFileNodes) return

        dir.put(
            README_NAME,
            object : FileNode {
                override val doc: String = "Directory documentation and node capabilities"

                override fun read(): String = renderReadme(dir)
            }
        )
    }

    private fun renderReadme(dir: DirectoryNode): String {
        val permissionsById = linkedMapOf<String, Pair<Int, VfsPermission>>()
        val actionNodes = mutableListOf<Pair<String, List<ActionArg>>>()
        val documented = dir.entries().mapNotNull { (name, child) ->
            if (name != README_NAME && child is FileNode) {
                val citation = buildPermissionCitation(child, permissionsById)
                if (VfsOperation.ACTION in child.capabilities && child.actionArgs.isNotEmpty()) {
                    actionNodes.add(name to child.actionArgs)
                }
                ReadmeEntry(name, formatCapabilities(child.capabilities), child.doc, citation)
            } else {
                null
            }
        }

        if (documented.isEmpty()) return ""

        return buildString {
            appendLine("Capabilities: r = read, w = write, o = watch, x = action")
            if (permissionsById.isNotEmpty()) {
                appendLine("Permissions: [n:ops] = required permission for ops (see below)")
            }
            appendLine()
            val maxLabelLength = documented.maxOf { it.name.length }
            for ((name, mode, doc, citation) in documented) {
                val padding = " ".repeat(maxLabelLength - name.length + 2)
                appendLine("$name$padding$mode  $doc$citation")
            }
            if (permissionsById.isNotEmpty()) {
                appendLine()
                appendLine("Permissions:")
                for ((index, permission) in permissionsById.values) {
                    appendLine("[$index] ${permission.id}: ${permission.description}")
                }
            }
            if (actionNodes.isNotEmpty()) {
                appendLine()
                appendLine("Actions:")
                for ((name, args) in actionNodes) {
                    appendLine(name)
                    val rows = args.map { arg ->
                        val typeDesc = arg.type.describe()
                        val status = when {
                            arg.required -> "required"
                            arg.default != null -> "default=${arg.default}"
                            else -> "optional"
                        }
                        ActionDocRow(arg.name, typeDesc, status, arg.doc)
                    }
                    val maxNameLen = rows.maxOf { it.name.length }
                    val maxTypeLen = rows.maxOf { it.typeDesc.length }
                    val maxStatusLen = rows.maxOf { it.status.length }
                    for (row in rows) {
                        val namePad = " ".repeat(maxNameLen - row.name.length + 2)
                        val typePad = " ".repeat(maxTypeLen - row.typeDesc.length + 2)
                        val statusPad = " ".repeat(maxStatusLen - row.status.length + 2)
                        appendLine("  ${row.name}$namePad${row.typeDesc}$typePad${row.status}$statusPad${row.doc}")
                    }
                }
            }
        }
    }

    private fun buildPermissionCitation(
        node: FileNode,
        permissionsById: MutableMap<String, Pair<Int, VfsPermission>>
    ): String {
        val opsByPermissionIndex = linkedMapOf<Int, MutableList<Char>>()
        for (op in OPERATION_ORDER) {
            if (op !in node.capabilities) continue
            val opCode = operationCode(op)
            for (permission in node.requiredPermissions(op)) {
                val (index, _) = permissionsById.getOrPut(permission.id) {
                    (permissionsById.size + 1) to permission
                }
                opsByPermissionIndex.getOrPut(index) { mutableListOf() }.add(opCode)
            }
        }
        if (opsByPermissionIndex.isEmpty()) return ""
        val refs = opsByPermissionIndex.entries.joinToString(", ") { (index, ops) ->
            "$index:${ops.joinToString("")}"
        }
        return " [$refs]"
    }

    private fun operationCode(op: VfsOperation): Char = when (op) {
        VfsOperation.READ -> 'r'
        VfsOperation.WRITE -> 'w'
        VfsOperation.WATCH -> 'o'
        VfsOperation.ACTION -> 'x'
    }

    private data class ReadmeEntry(
        val name: String,
        val mode: String,
        val doc: String,
        val citation: String
    )

    private data class ActionDocRow(
        val name: String,
        val typeDesc: String,
        val status: String,
        val doc: String
    )

    private fun formatCapabilities(capabilities: Set<VfsOperation>): String =
        OPERATION_ORDER.map { op -> if (op in capabilities) operationCode(op) else '-' }.joinToString("")

    private fun ensureParentDirectory(segments: List<String>): DirectoryNode {
        var current = root
        for (i in 0 until segments.size - 1) {
            val segment = segments[i]
            val partialPath = formatPath(segments.subList(0, i + 1))
            current = current.getOrCreateDirectory(segment, partialPath)
        }
        return current
    }

    fun normalizeSegments(rawPath: String, cwd: String = "/"): List<String> {
        val effective = if (rawPath.startsWith("/")) {
            rawPath
        } else {
            val base = cwd.trimEnd('/')
            if (base.isEmpty()) "/$rawPath" else "$base/$rawPath"
        }

        val stack = ArrayDeque<String>()
        for (part in effective.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.toList()
    }

    fun formatPath(segments: List<String>): String {
        return if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
    }

    fun resolvePath(rawPath: String, cwd: String = "/"): String {
        return formatPath(normalizeSegments(rawPath, cwd))
    }

    fun nodeType(rawPath: String, cwd: String = "/"): NodeType {
        val segments = normalizeSegments(rawPath, cwd)
        if (segments.isEmpty()) {
            return NodeType.DIRECTORY
        }
        return when (resolveNode(segments)) {
            is DirectoryNode -> NodeType.DIRECTORY
            is FileNode -> NodeType.FILE
        }
    }

    fun list(rawPath: String, cwd: String = "/"): List<VfsEntry> {
        val segments = normalizeSegments(rawPath, cwd)
        val node = resolveNode(segments)
        if (node !is DirectoryNode) {
            throw VfsException.NotADirectoryException().atPath(formatPath(segments))
        }
        return node.entries().map { (name, child) ->
            when (child) {
                is DirectoryNode -> VfsEntry(name, NodeType.DIRECTORY)
                is FileNode -> withPath(formatPath(segments + name)) {
                    VfsEntry(name, NodeType.FILE, child.capabilities, child.isSupported())
                }
            }
        }
    }

    private fun resolveSupportedFile(rawPath: String, cwd: String): Pair<String, FileNode> {
        val segments = normalizeSegments(rawPath, cwd)
        if (segments.isEmpty()) {
            throw VfsException.IsADirectoryException().atPath("/")
        }
        val node = resolveNode(segments)
        if (node !is FileNode) {
            throw VfsException.IsADirectoryException().atPath(formatPath(segments))
        }
        val resolvedPath = formatPath(segments)
        if (!withPath(resolvedPath) { node.isSupported() }) {
            throw VfsException.UnsupportedNodeException().atPath(resolvedPath)
        }
        return resolvedPath to node
    }

    fun isBinary(rawPath: String, cwd: String = "/"): Boolean {
        val (path, node) = resolveSupportedFile(rawPath, cwd)
        return withPath(path) { node.isBinary }
    }

    fun actionArgs(rawPath: String, cwd: String = "/"): List<ActionArg> {
        val (path, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.ACTION !in withPath(path) { node.capabilities }) {
            throw VfsException.UnsupportedActionException().atPath(path)
        }
        checkPermissions(node, path, VfsOperation.ACTION)
        return withPath(path) { node.actionArgs }
    }

    fun read(rawPath: String, cwd: String = "/"): String {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.READ !in withPath(resolvedPath) { node.capabilities }) {
            throw VfsException.UnsupportedReadException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.READ)
        return withPath(resolvedPath) { node.read() }
    }

    fun readBytes(rawPath: String, cwd: String = "/"): ByteArray {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.READ !in withPath(resolvedPath) { node.capabilities }) {
            throw VfsException.UnsupportedReadException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.READ)
        return withPath(resolvedPath) { node.readBytes() }
    }

    fun write(rawPath: String, cwd: String = "/", content: String) {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.WRITE !in withPath(resolvedPath) { node.capabilities }) {
            throw VfsException.UnsupportedWriteException().atPath(resolvedPath)
        }
        check(node is WritableFileNode<*>) {
            "Writable node at $resolvedPath must implement WritableFileNode and validate its input"
        }
        checkPermissions(node, resolvedPath, VfsOperation.WRITE)
        withPath(resolvedPath) {
            writeValidated(node, content)
        }
    }

    private fun <T> writeValidated(node: WritableFileNode<T>, content: String) {
        val value = node.validateInput(content)
        node.writeValue(value)
    }

    fun action(rawPath: String, cwd: String = "/", rawArgs: List<String> = emptyList()): ActionOutput {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.ACTION !in withPath(resolvedPath) { node.capabilities }) {
            throw VfsException.UnsupportedActionException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.ACTION)
        val parsedArgs = withPath(resolvedPath) { ActionArgParser.parse(node.actionArgs, rawArgs) }
        return withPath(resolvedPath) { node.action(parsedArgs) }
    }

    fun watch(
        rawPath: String,
        cwd: String = "/",
        once: Boolean = false,
        idleTimeoutMillis: Long? = null,
        durationMillis: Long? = null,
        onValue: (String) -> Unit,
        registerCancel: (() -> Unit) -> Unit
    ): WatchStopReason {
        val segments = normalizeSegments(rawPath, cwd)
        if (segments.isEmpty()) {
            throw VfsException.UnsupportedWatchException().atPath("/")
        }
        val node = resolveNode(segments)
        if (node !is FileNode) {
            throw VfsException.UnsupportedWatchException().atPath(formatPath(segments))
        }
        val resolvedPath = formatPath(segments)
        if (!withPath(resolvedPath) { node.isSupported() }) {
            throw VfsException.UnsupportedNodeException().atPath(resolvedPath)
        }
        if (VfsOperation.WATCH !in withPath(resolvedPath) { node.capabilities }) {
            throw VfsException.UnsupportedWatchException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.WATCH)
        return streamWatch(
            once = once,
            idleTimeoutMillis = idleTimeoutMillis,
            durationMillis = durationMillis,
            onValue = onValue,
            registerCancel = registerCancel
        ) { emit ->
            withPath(resolvedPath) { node.subscribe(emit) }
        }
    }

    private fun streamWatch(
        once: Boolean,
        idleTimeoutMillis: Long?,
        durationMillis: Long?,
        onValue: (String) -> Unit,
        registerCancel: (() -> Unit) -> Unit,
        subscribe: (emit: (String) -> Unit) -> () -> Unit
    ): WatchStopReason {
        val lock = ReentrantLock()
        val signal = lock.newCondition()
        val queue = ArrayDeque<String>()
        val cleanedUp = AtomicBoolean(false)
        var unsubscribe: (() -> Unit)? = null
        var cancelled = false
        var stopped = false

        val startNanos = System.nanoTime()
        val idleNanos = idleTimeoutMillis?.let { TimeUnit.MILLISECONDS.toNanos(it) }
        val durationDeadlineNanos = durationMillis?.let { startNanos + TimeUnit.MILLISECONDS.toNanos(it) }
        var idleDeadlineNanos = idleNanos?.let { startNanos + it }

        val cleanup = {
            val unsub = lock.withLock {
                stopped = true
                unsubscribe
            }
            if (cleanedUp.compareAndSet(false, true)) {
                unsub?.invoke()
            }
        }

        registerCancel {
            lock.withLock {
                cancelled = true
                stopped = true
                signal.signalAll()
            }
            cleanup()
        }

        val emit: (String) -> Unit = { value ->
            lock.withLock {
                if (!stopped) {
                    queue.addLast(value)
                    if (idleNanos != null) {
                        idleDeadlineNanos = System.nanoTime() + idleNanos
                    }
                    if (once) {
                        stopped = true
                    }
                    signal.signalAll()
                }
            }
        }

        val subCleanup = subscribe(emit)
        val alreadyCleaned = lock.withLock {
            unsubscribe = subCleanup
            cleanedUp.get()
        }
        if (alreadyCleaned) {
            subCleanup.invoke()
        }

        var deliveredCount = 0
        try {
            while (true) {
                val batch = mutableListOf<String>()
                var isCancelled: Boolean
                lock.withLock {
                    isCancelled = cancelled
                    while (!isCancelled && queue.isNotEmpty()) {
                        batch.add(queue.removeFirst())
                    }
                }
                if (isCancelled) {
                    return WatchStopReason.CANCELLED
                }
                for (value in batch) {
                    onValue(value)
                    deliveredCount++
                }
                if (once && deliveredCount > 0) {
                    return WatchStopReason.COMPLETED
                }

                val waitResult = lock.withLock {
                    if (cancelled) {
                        return@withLock WatchStopReason.CANCELLED
                    }
                    if (queue.isNotEmpty()) {
                        return@withLock null
                    }
                    val now = System.nanoTime()
                    val idleDeadline = idleDeadlineNanos

                    val earliest = when {
                        durationDeadlineNanos != null && idleDeadline != null -> minOf(
                            durationDeadlineNanos, idleDeadline)
                        durationDeadlineNanos != null -> durationDeadlineNanos
                        else -> idleDeadline
                    }

                    if (earliest != null && now >= earliest) {
                        return@withLock if (idleDeadline != null && (durationDeadlineNanos == null || idleDeadline <= durationDeadlineNanos)) {
                            WatchStopReason.IDLE_TIMEOUT
                        } else {
                            WatchStopReason.DURATION_ELAPSED
                        }
                    }

                    if (earliest == null) {
                        signal.await()
                    } else {
                        signal.awaitNanos(earliest - now)
                    }
                    null
                }
                if (waitResult != null) {
                    return waitResult
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return WatchStopReason.CANCELLED
        } finally {
            cleanup()
        }
    }

    private fun checkPermissions(node: FileNode, path: String, op: VfsOperation) {
        val missing = withPath(path) { node.requiredPermissions(op) }
            .filterNot { permissionChecker.isGranted(it) }
        if (missing.isNotEmpty()) {
            val details = missing.joinToString(", ") { "${it.id} (${it.description})" }
            val opName = op.name.lowercase()
            throw VfsException.PermissionDeniedException(
                "Permission denied ($opName): missing $details. Grant in the phonefs app."
            ).atPath(path)
        }
    }

    private fun resolveNode(segments: List<String>): VfsNode {
        var current: VfsNode = root
        for (segment in segments) {
            if (current !is DirectoryNode) {
                throw VfsException.NotFoundException().atPath(formatPath(segments))
            }
            current = current.get(segment)
                ?: throw VfsException.NotFoundException().atPath(formatPath(segments))
        }
        return current
    }

    private inline fun <T> withPath(path: String, block: () -> T): T = try {
        block()
    } catch (e: VfsException) {
        throw e.atPath(path)
    } catch (e: ProviderException) {
        throw e.atPath(path)
    } catch (e: CancellationException) {
        throw e
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        throw ProviderException.FailureException(
            e.message ?: "Provider operation failed",
            e
        ).atPath(path)
    }

    companion object {
        const val README_NAME = "README"
        private val OPERATION_ORDER = listOf(
            VfsOperation.READ,
            VfsOperation.WRITE,
            VfsOperation.WATCH,
            VfsOperation.ACTION
        )
    }
}
