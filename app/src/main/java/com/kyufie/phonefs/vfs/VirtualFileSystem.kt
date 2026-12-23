package com.kyufie.phonefs.vfs

import java.util.concurrent.CancellationException

class VirtualFileSystem(
    drivers: List<VfsDriver> = emptyList(),
    private val permissionChecker: PermissionChecker = PermissionChecker { true }
) : VfsRegistry {

    private val root = DirectoryNode()

    init {
        drivers.forEach { it.register(this) }
        VfsReadmeRenderer.generateReadmes(root)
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

    private fun ensureParentDirectory(segments: List<String>): DirectoryNode {
        var current = root
        for (i in 0 until segments.size - 1) {
            val segment = segments[i]
            val partialPath = formatPath(segments.subList(0, i + 1))
            current = current.getOrCreateDirectory(segment, partialPath)
        }
        return current
    }

    fun normalizeSegments(rawPath: String, cwd: String = "/"): List<String> =
        VfsPath.normalizeSegments(rawPath, cwd)

    fun formatPath(segments: List<String>): String = VfsPath.formatPath(segments)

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
        return VfsWatchStreamer.stream(
            once = once,
            idleTimeoutMillis = idleTimeoutMillis,
            durationMillis = durationMillis,
            onValue = onValue,
            registerCancel = registerCancel
        ) { emit ->
            withPath(resolvedPath) { node.subscribe(emit) }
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
    }
}
