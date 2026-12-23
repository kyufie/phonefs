package com.kyufie.phonefs.vfs

internal object VfsPath {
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

    fun formatPath(segments: List<String>): String =
        if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
}
