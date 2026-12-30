package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.NodeType
import com.kyufie.phonefs.vfs.VfsEntry
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsPath
import com.kyufie.phonefs.vfs.VirtualFileSystem

internal sealed class GlobException(message: String) : Exception(message)

internal class GlobNoMatchException(pattern: String) :
    GlobException("No matches found: $pattern")

internal class GlobAmbiguousMatchException(pattern: String) :
    GlobException("Ambiguous match for $pattern: matches multiple targets")

/**
 * Expands unquoted single-segment glob patterns (`*`, `?`, `[...]`) against the VFS tree
 * using [VirtualFileSystem.list] so access-scope visibility is always respected.
 */
internal class GlobExpander(private val vfs: VirtualFileSystem) {

    private data class TokenChar(val ch: Char, val quoted: Boolean)

    private data class Candidate(
        val absSegments: List<String>,
        val displaySegments: List<String>
    )

    private sealed interface Atom {
        data class Literal(val ch: Char) : Atom
        data object AnyChar : Atom
        data object Star : Atom
        data class CharClass(
            val negated: Boolean,
            val chars: Set<Char>,
            val ranges: List<CharRange>
        ) : Atom {
            fun matches(ch: Char): Boolean {
                val hit = ch in chars || ranges.any { ch in it }
                return if (negated) !hit else hit
            }
        }
    }

    fun expandAll(tokens: List<LexToken>, cwd: String): List<String> =
        tokens.flatMap { expand(it, cwd) }

    fun expandSingle(token: LexToken, cwd: String): String {
        val matches = expand(token, cwd)
        if (matches.size > 1) {
            throw GlobAmbiguousMatchException(token.text)
        }
        return matches[0]
    }

    fun expand(token: LexToken, cwd: String): List<String> {
        val rawText = token.text
        val segments = splitSegments(token)
        val compiledSegments = segments.map { compileSegmentAtoms(it) }
        if (compiledSegments.all { it == null }) {
            return listOf(rawText)
        }

        val isAbsolute = rawText.startsWith("/")
        val trailingSlash = rawText.length > 1 && rawText.endsWith("/")
        val initialAbs = if (isAbsolute) emptyList() else vfs.normalizeSegments(".", cwd)
        var candidates = listOf(Candidate(initialAbs, emptyList()))

        for (index in segments.indices) {
            val requireDirectory = index < segments.lastIndex || trailingSlash
            val segmentText = segments[index].joinToString("") { it.ch.toString() }
            val atoms = compiledSegments[index]

            candidates = when {
                atoms == null && segmentText == "." -> {
                    candidates.map { it.copy(displaySegments = it.displaySegments + ".") }
                }
                atoms == null && segmentText == ".." -> {
                    candidates.map {
                        Candidate(
                            absSegments = it.absSegments.dropLast(1),
                            displaySegments = it.displaySegments + ".."
                        )
                    }
                }
                atoms == null -> {
                    candidates.flatMap { candidate ->
                        listDir(candidate.absSegments)
                            .filter { entry ->
                                entry.name == segmentText &&
                                    (!requireDirectory || entry.type == NodeType.DIRECTORY)
                            }
                            .map { entry ->
                                Candidate(
                                    absSegments = candidate.absSegments + entry.name,
                                    displaySegments = candidate.displaySegments + entry.name
                                )
                            }
                    }
                }
                else -> {
                    candidates.flatMap { candidate ->
                        listDir(candidate.absSegments)
                            .filter { entry ->
                                (!requireDirectory || entry.type == NodeType.DIRECTORY) &&
                                    matchesAtoms(atoms, entry.name)
                            }
                            .map { entry ->
                                Candidate(
                                    absSegments = candidate.absSegments + entry.name,
                                    displaySegments = candidate.displaySegments + entry.name
                                )
                            }
                    }
                }
            }.distinctBy { it.displaySegments }

            if (candidates.isEmpty()) {
                throw GlobNoMatchException(rawText)
            }
        }

        return candidates.map { candidate ->
            val joined = candidate.displaySegments.joinToString("/")
            val base = if (isAbsolute) "/$joined" else joined.ifEmpty { "." }
            if (trailingSlash && base != "/") "$base/" else base
        }.distinct()
    }

    private fun listDir(absSegments: List<String>): List<VfsEntry> {
        return try {
            vfs.list(VfsPath.formatPath(absSegments), "/")
        } catch (_: VfsException) {
            emptyList()
        }
    }

    private fun splitSegments(token: LexToken): List<List<TokenChar>> {
        val segments = mutableListOf<List<TokenChar>>()
        val current = mutableListOf<TokenChar>()
        for (part in token.parts) {
            for (ch in part.text) {
                if (ch == '/') {
                    if (current.isNotEmpty()) {
                        segments.add(current.toList())
                        current.clear()
                    }
                } else {
                    current.add(TokenChar(ch, part.quoted))
                }
            }
        }
        if (current.isNotEmpty()) {
            segments.add(current.toList())
        }
        return segments
    }

    /**
     * Compiles a single path segment into matcher atoms, or returns `null` if the segment
     * contains no active unquoted glob metacharacters (`*`, `?`, or `[...]`).
     */
    private fun compileSegmentAtoms(segment: List<TokenChar>): List<Atom>? {
        val atoms = mutableListOf<Atom>()
        var hasGlob = false
        var i = 0
        while (i < segment.size) {
            val tc = segment[i]
            if (tc.quoted) {
                atoms.add(Atom.Literal(tc.ch))
                i++
                continue
            }
            when (tc.ch) {
                '*' -> {
                    hasGlob = true
                    if (atoms.lastOrNull() != Atom.Star) {
                        atoms.add(Atom.Star)
                    }
                    i++
                }
                '?' -> {
                    hasGlob = true
                    atoms.add(Atom.AnyChar)
                    i++
                }
                '[' -> {
                    val parsed = tryParseCharClass(segment, i)
                    if (parsed != null) {
                        hasGlob = true
                        atoms.add(parsed.first)
                        i = parsed.second
                    } else {
                        atoms.add(Atom.Literal('['))
                        i++
                    }
                }
                else -> {
                    atoms.add(Atom.Literal(tc.ch))
                    i++
                }
            }
        }
        return if (hasGlob) atoms else null
    }

    private fun tryParseCharClass(
        segment: List<TokenChar>,
        openIndex: Int
    ): Pair<Atom.CharClass, Int>? {
        var j = openIndex + 1
        if (j >= segment.size) return null

        var negated = false
        if (!segment[j].quoted && (segment[j].ch == '!' || segment[j].ch == '^')) {
            negated = true
            j++
        }
        if (j >= segment.size) return null

        val classStart = j
        // A leading ']' right after '[' or '[!' / '[^' is treated as a literal member.
        if (!segment[j].quoted && segment[j].ch == ']') {
            j++
        }
        while (j < segment.size && !(segment[j].ch == ']' && !segment[j].quoted)) {
            j++
        }
        if (j >= segment.size) return null

        val chars = mutableSetOf<Char>()
        val ranges = mutableListOf<CharRange>()
        var k = classStart
        while (k < j) {
            if (k + 2 < j && !segment[k + 1].quoted && segment[k + 1].ch == '-') {
                val start = segment[k].ch
                val end = segment[k + 2].ch
                if (start <= end) {
                    ranges.add(start..end)
                }
                k += 3
            } else {
                chars.add(segment[k].ch)
                k++
            }
        }
        return Atom.CharClass(negated, chars, ranges) to (j + 1)
    }

    private fun matchesAtoms(atoms: List<Atom>, name: String): Boolean {
        var pi = 0
        var si = 0
        var starPi = -1
        var starSi = 0

        while (si < name.length) {
            val atom = atoms.getOrNull(pi)
            when {
                atom != null && atom !is Atom.Star && atomMatches(atom, name[si]) -> {
                    pi++
                    si++
                }
                atom is Atom.Star -> {
                    starPi = pi
                    starSi = si
                    pi++
                }
                starPi != -1 -> {
                    pi = starPi + 1
                    starSi++
                    si = starSi
                }
                else -> return false
            }
        }

        while (pi < atoms.size && atoms[pi] is Atom.Star) {
            pi++
        }
        return pi == atoms.size
    }

    private fun atomMatches(atom: Atom, ch: Char): Boolean = when (atom) {
        is Atom.Literal -> atom.ch == ch
        Atom.AnyChar -> true
        is Atom.CharClass -> atom.matches(ch)
        Atom.Star -> true
    }
}
