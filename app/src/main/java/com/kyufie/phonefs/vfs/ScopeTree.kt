package com.kyufie.phonefs.vfs

/** A node of the tree offered for scoping, with the flags usable on it or anywhere below it. */
data class ScopeNode(
    val segments: List<String>,
    val flags: Set<Char>,
    val isDirectory: Boolean
)

enum class GrantState { NONE, PARTIAL, CHECKED }

class ScopeTree private constructor(private val nodes: Map<List<String>, ScopeNode>) {

    private val children: Map<List<String>, List<ScopeNode>> = nodes.values
        .filter { it.segments.isNotEmpty() }
        .sortedBy { it.segments.last() }
        .groupBy { it.segments.dropLast(1) }

    val root: ScopeNode? get() = nodes[emptyList()]

    fun children(segments: List<String>): List<ScopeNode> = children[segments].orEmpty()

    operator fun contains(segments: List<String>): Boolean = segments in nodes

    fun state(grants: Set<AccessScope.Grant>, segments: List<String>, flag: Char): GrantState {
        val paths = grants.filter { flag in it.flags }.map { it.segments }
        return when {
            paths.any { segments.startsWith(it) } -> GrantState.CHECKED
            paths.any { it.startsWith(segments) } -> GrantState.PARTIAL
            else -> GrantState.NONE
        }
    }

    /**
     * Grants or revokes [flag] on [segments] and everything below it. Revoking inside a granted
     * directory replaces that grant with grants for its other current entries.
     */
    fun set(
        grants: Set<AccessScope.Grant>,
        segments: List<String>,
        flag: Char,
        granted: Boolean
    ): Set<AccessScope.Grant> {
        val paths = grants.filter { flag in it.flags }.map { it.segments }.toMutableSet()
        val covering = paths.filter { segments.startsWith(it) }
        paths.removeAll { it.startsWith(segments) }
        if (granted) {
            paths.add(segments)
        } else if (covering.isNotEmpty()) {
            paths.removeAll(covering.toSet())
            for (depth in covering.minOf { it.size } until segments.size) {
                children(segments.take(depth))
                    .filter { flag in it.flags && it.segments != segments.take(depth + 1) }
                    .forEach { paths.add(it.segments) }
            }
        }
        val flagsByPath = mutableMapOf<List<String>, MutableSet<Char>>()
        grants.forEach { grant ->
            flagsByPath.getOrPut(grant.segments) { mutableSetOf() }.addAll(grant.flags - flag)
        }
        paths.forEach { flagsByPath.getOrPut(it) { mutableSetOf() }.add(flag) }
        return flagsByPath.filterValues { it.isNotEmpty() }
            .map { (path, flags) -> AccessScope.Grant(path, flags) }
            .toSet()
    }

    private fun List<String>.startsWith(prefix: List<String>) =
        size >= prefix.size && subList(0, prefix.size) == prefix

    companion object {
        /** Builds the tree from [VirtualFileSystem.scopeEntries]. */
        fun fromEntries(entries: List<String>): ScopeTree {
            val nodes = mutableMapOf<List<String>, ScopeNode>()
            for (entry in entries) {
                val path = entry.substringBefore('\t')
                val flags = entry.substringAfter('\t').toSet()
                val segments = path.split('/').filter { it.isNotEmpty() }
                for (depth in 0..segments.size) {
                    val prefix = segments.take(depth)
                    val isDirectory = depth < segments.size || path.endsWith("/")
                    val previous = nodes[prefix]
                    nodes[prefix] = ScopeNode(prefix, previous?.flags.orEmpty() + flags, isDirectory)
                }
            }
            return ScopeTree(nodes)
        }
    }
}
