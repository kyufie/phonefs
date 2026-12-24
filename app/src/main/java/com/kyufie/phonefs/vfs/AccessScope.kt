package com.kyufie.phonefs.vfs

/**
 * The paths and operations a restricted key may use, parsed from `phonefs-allow="r:/battery,rw:/screen"`.
 * Anything not granted is denied. Grants only add up.
 */
data class AccessScope(val grants: Set<Grant>) {

    data class Grant(val segments: List<String>, val flags: Set<Char>)

    /** Whether a grant covering [segments] includes [operation]. */
    fun allows(segments: List<String>, operation: VfsOperation): Boolean =
        grants.any { it.covers(segments) && flagFor(operation) in it.flags }

    /** Whether the node at [segments] is granted, or is a directory leading to a granted path. */
    fun isVisible(segments: List<String>, isDirectory: Boolean): Boolean = grants.any { grant ->
        grant.covers(segments) ||
            (isDirectory && grant.segments.size > segments.size && grant.segments.subList(0, segments.size) == segments)
    }

    /** The option value that [parse] reads back, for a non-empty set of grants. */
    override fun toString(): String = grants
        .map { grant ->
            "rwx".filter { it in grant.flags } + ":/" + grant.segments.joinToString("/")
        }
        .sortedBy { it.substringAfter(':') }
        .joinToString(",")

    private fun Grant.covers(path: List<String>): Boolean =
        path.size >= segments.size && path.subList(0, segments.size) == segments

    private fun flagFor(operation: VfsOperation): Char = when (operation) {
        VfsOperation.READ, VfsOperation.WATCH -> 'r'
        VfsOperation.WRITE -> 'w'
        VfsOperation.ACTION -> 'x'
    }

    companion object {
        private val GRANT = Regex("([rwx]+):(/.*)")

        /** Returns null if any part of [value] is malformed. */
        fun parse(value: String): AccessScope? {
            val grants = value.split(',').map { entry ->
                val (flags, path) = GRANT.matchEntire(entry.trim())?.destructured ?: return null
                val segments = path.split('/').filter { it.isNotEmpty() }
                if (segments.any { it == "." || it == ".." }) return null
                Grant(segments, flags.toSet())
            }
            return AccessScope(grants.toSet())
        }
    }
}
