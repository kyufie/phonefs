package com.kyufie.phonefs.vfs

import java.util.concurrent.CancellationException

class VirtualFileSystem private constructor(
    private val root: DirectoryNode,
    private val permissionChecker: PermissionChecker,
    private val scope: AccessScope?
) : VfsRegistry {

    constructor(
        drivers: List<VfsDriver> = emptyList(),
        permissionChecker: PermissionChecker = PermissionChecker { true }
    ) : this(DirectoryNode(), permissionChecker, null) {
        drivers.forEach { it.register(this) }
        VfsReadmeRenderer.generateReadmes(root)
    }

    /** A view of the same tree limited to [scope]. */
    fun restrictedTo(scope: AccessScope): VirtualFileSystem =
        VirtualFileSystem(root, permissionChecker, scope)

    /**
     * Every node except READMEs as `path<TAB>flags`, directories ending in `/`. Flags come from
     * declared capabilities, so hardware support and Android permissions do not change them.
     */
    fun scopeEntries(): List<String> {
        val entries = mutableListOf<String>()
        fun visit(directory: DirectoryNode, path: String) {
            for ((name, child) in directory.entries()) {
                when (child) {
                    is DirectoryNode -> {
                        entries.add("$path$name/\t")
                        visit(child, "$path$name/")
                    }
                    is FileNode -> if (name != README_NAME) {
                        val flags = child.capabilities.map {
                            when (it) {
                                VfsOperation.READ, VfsOperation.WATCH -> 'r'
                                VfsOperation.WRITE -> 'w'
                                VfsOperation.ACTION -> 'x'
                            }
                        }.toSet()
                        entries.add("$path$name\t${flags.joinToString("")}")
                    }
                }
            }
        }
        visit(root, "/")
        return entries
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
        val visible = node.entries().filter { (name, child) ->
            isVisible(segments + name, child is DirectoryNode)
        }
        return visible.map { (name, child) ->
            when (child) {
                is DirectoryNode -> VfsEntry(name, NodeType.DIRECTORY)
                is FileNode -> withPath(formatPath(segments + name)) {
                    val capabilities = child.capabilities.filter { isAllowed(segments + name, it) }.toSet()
                    VfsEntry(name, NodeType.FILE, capabilities, child.isSupported())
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
        return withPath(path) {
            node is TypedOutputNode<*> && node.outputFormat is OutputFormats.Binary
        }
    }

    fun actionArgs(rawPath: String, cwd: String = "/"): List<ActionArg> {
        val (path, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.ACTION !in withPath(path) { node.capabilities } || node !is ActionFileNode) {
            throw VfsException.UnsupportedActionException().atPath(path)
        }
        checkPermissions(node, path, VfsOperation.ACTION)
        return withPath(path) { node.actionArgs }
    }

    fun read(rawPath: String, cwd: String = "/"): VfsOutput {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.READ !in withPath(resolvedPath) { node.capabilities } || node !is ReadableFileNode<*>) {
            throw VfsException.UnsupportedReadException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.READ)
        return withPath(resolvedPath) { readFormatted(node) }
    }

    private fun <T> readFormatted(node: ReadableFileNode<T>): VfsOutput {
        val value = node.readValue()
        return when (val format = node.outputFormat) {
            is OutputFormats.Binary -> VfsOutput.Binary(value as ByteArray)
            is TextOutputFormat<T> -> VfsOutput.Text(format.format(value))
        }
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

    fun action(
        rawPath: String,
        cwd: String = "/",
        rawArgs: List<String> = emptyList(),
        registerCancel: (() -> Unit) -> Unit = {}
    ): ActionOutput {
        val (resolvedPath, node) = resolveSupportedFile(rawPath, cwd)
        if (VfsOperation.ACTION !in withPath(resolvedPath) { node.capabilities } || node !is ActionFileNode) {
            throw VfsException.UnsupportedActionException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.ACTION)
        val parsedArgs = withPath(resolvedPath) { ActionArgParser.parse(node.actionArgs, rawArgs) }
        return withPath(resolvedPath) { node.action(parsedArgs, registerCancel) }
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
        if (VfsOperation.WATCH !in withPath(resolvedPath) { node.capabilities } || node !is WatchableFileNode<*>) {
            throw VfsException.UnsupportedWatchException().atPath(resolvedPath)
        }
        checkPermissions(node, resolvedPath, VfsOperation.WATCH)
        return watchFormatted(
            node = node,
            resolvedPath = resolvedPath,
            once = once,
            idleTimeoutMillis = idleTimeoutMillis,
            durationMillis = durationMillis,
            onValue = onValue,
            registerCancel = registerCancel
        )
    }

    private fun <T> watchFormatted(
        node: WatchableFileNode<T>,
        resolvedPath: String,
        once: Boolean,
        idleTimeoutMillis: Long?,
        durationMillis: Long?,
        onValue: (String) -> Unit,
        registerCancel: (() -> Unit) -> Unit
    ): WatchStopReason {
        val format = node.outputFormat
        return VfsWatchStreamer.stream(
            once = once,
            idleTimeoutMillis = idleTimeoutMillis,
            durationMillis = durationMillis,
            deduplicate = node.watchMode == WatchMode.STATE,
            onValue = onValue,
            registerCancel = registerCancel
        ) { emit ->
            withPath(resolvedPath) {
                node.subscribe { value -> emit(format.format(value)) }
            }
        }
    }

    private fun checkPermissions(node: FileNode, path: String, op: VfsOperation) {
        if (!isAllowed(normalizeSegments(path), op)) throw scopeDenied(path)
        val missing = withPath(path) { node.requiredPermissions(op) }
            .filterNot { permissionChecker.isGranted(it) }
        if (missing.isNotEmpty()) {
            val details = missing.joinToString(", ") { "${it.id} (${it.description})" }
            val opName = op.name.lowercase()
            throw VfsException.PermissionDeniedException(
                "$opName: missing $details. Grant in the phonefs app if you need it."
            ).atPath(path)
        }
    }

    /** READMEs hold documentation only, so they follow their directory's visibility. */
    private fun isReadme(segments: List<String>) = segments.lastOrNull() == README_NAME

    private fun isVisible(segments: List<String>, isDirectory: Boolean): Boolean {
        val scope = scope ?: return true
        if (segments.isEmpty()) return true
        return if (!isDirectory && isReadme(segments)) {
            isVisible(segments.dropLast(1), isDirectory = true)
        } else {
            scope.isVisible(segments, isDirectory)
        }
    }

    private fun isAllowed(segments: List<String>, op: VfsOperation): Boolean {
        val scope = scope ?: return true
        return if (isReadme(segments) && op == VfsOperation.READ) {
            isVisible(segments, isDirectory = false)
        } else {
            scope.allows(segments, op)
        }
    }

    private fun scopeDenied(path: String) =
        VfsException.PermissionDeniedException("not allowed for this key").atPath(path)

    private fun resolveNode(segments: List<String>): VfsNode {
        val node = findNode(segments)
        // Hidden and missing paths get the same error, so a key cannot probe for either.
        if (!isVisible(segments, node is DirectoryNode)) throw scopeDenied(formatPath(segments))
        return node ?: throw VfsException.NotFoundException().atPath(formatPath(segments))
    }

    private fun findNode(segments: List<String>): VfsNode? {
        var current: VfsNode = root
        for (segment in segments) {
            current = (current as? DirectoryNode)?.get(segment) ?: return null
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
