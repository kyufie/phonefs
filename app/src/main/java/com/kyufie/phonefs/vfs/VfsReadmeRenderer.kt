package com.kyufie.phonefs.vfs

internal object VfsReadmeRenderer {
    private const val README_NAME = "README"
    private val OPERATION_ORDER = listOf(
        VfsOperation.READ,
        VfsOperation.WRITE,
        VfsOperation.WATCH,
        VfsOperation.ACTION
    )
    private val README_FORMAT = OutputFormats.Lines(OutputFormats.Line())

    fun generateReadmes(dir: DirectoryNode) {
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
            object : ReadableFileNode<List<String>> {
                override val doc: String = "Directory documentation and node capabilities"
                override val outputFormat: OutputFormat<List<String>> = README_FORMAT

                override fun readValue(): List<String> = renderLines(dir)
            }
        )
    }

    private fun renderLines(dir: DirectoryNode): List<String> {
        val permissionsById = linkedMapOf<String, Pair<Int, VfsPermission>>()
        val formatRows = mutableListOf<FormatDocRow>()
        val actionNodes = mutableListOf<Pair<String, List<ActionArg>>>()
        val documented = dir.entries().mapNotNull { (name, child) ->
            if (name != README_NAME && child is FileNode) {
                val citation = buildPermissionCitation(child, permissionsById)
                describeNodeFormat(child)?.let { formatDesc ->
                    formatRows.add(FormatDocRow(name, formatDesc))
                }
                if (child is ActionFileNode && VfsOperation.ACTION in child.capabilities && child.actionArgs.isNotEmpty()) {
                    actionNodes.add(name to child.actionArgs)
                }
                ReadmeEntry(name, formatCapabilities(child.capabilities), child.doc, citation)
            } else {
                null
            }
        }

        if (documented.isEmpty()) return emptyList()

        return buildList {
            add("Capabilities: r = read, w = write, o = watch, x = action")
            if (permissionsById.isNotEmpty()) {
                add("Permissions: [n:ops] = required permission for ops (see below)")
            }
            add("")
            val maxLabelLength = documented.maxOf { it.name.length }
            for ((name, mode, doc, citation) in documented) {
                val padding = " ".repeat(maxLabelLength - name.length + 2)
                add("$name$padding$mode  $doc$citation")
            }
            if (permissionsById.isNotEmpty()) {
                add("")
                add("Permissions:")
                for ((index, permission) in permissionsById.values) {
                    add("[$index] ${permission.id}: ${permission.description}")
                }
            }
            if (formatRows.isNotEmpty()) {
                add("")
                add("Output Formats:")
                val maxNameLen = formatRows.maxOf { it.name.length }
                for (row in formatRows) {
                    val namePad = " ".repeat(maxNameLen - row.name.length + 2)
                    add("${row.name}$namePad${row.formatDesc}")
                }
            }
            if (actionNodes.isNotEmpty()) {
                add("")
                add("Actions:")
                for ((name, args) in actionNodes) {
                    add(name)
                    val rows = args.map { arg ->
                        val typeDesc = buildString {
                            append(arg.type.describe())
                            if (arg.unit != null) {
                                append(" [").append(arg.unit.symbol).append(']')
                            }
                        }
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
                        add("  ${row.name}$namePad${row.typeDesc}$typePad${row.status}$statusPad${row.doc}")
                    }
                }
            }
        }
    }

    private fun describeNodeFormat(node: FileNode): String? {
        val baseFormat = when (node) {
            is TypedOutputNode<*> -> node.outputFormat.describe()
            is ActionFileNode -> node.outputFormat.describe()
            else -> null
        }
        val writeSpec = (node as? WritableFileNode<*>)?.writeFormat?.describe()
        if (baseFormat == null && writeSpec == null) return null

        return buildString {
            if (baseFormat != null) {
                append(baseFormat)
                if (node.unit != null) {
                    append(" [").append(node.unit!!.symbol).append(']')
                }
                if (writeSpec != null) {
                    append(" (write: ").append(writeSpec).append(')')
                }
            } else {
                append("write: ").append(writeSpec)
                if (node.unit != null) {
                    append(" [").append(node.unit!!.symbol).append(']')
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

    private data class FormatDocRow(
        val name: String,
        val formatDesc: String
    )

    private data class ActionDocRow(
        val name: String,
        val typeDesc: String,
        val status: String,
        val doc: String
    )

    private fun formatCapabilities(capabilities: Set<VfsOperation>): String =
        OPERATION_ORDER.map { op -> if (op in capabilities) operationCode(op) else '-' }.joinToString("")
}
