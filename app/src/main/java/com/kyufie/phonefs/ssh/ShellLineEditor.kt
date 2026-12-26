package com.kyufie.phonefs.ssh

import com.kyufie.phonefs.commands.CompletionResult
import java.io.OutputStream

/**
 * Interactive line editor supporting UTF-8 codepoints, ANSI arrow/navigation keys,
 * per-session command history, and tab-completion.
 */
internal class ShellLineEditor(
    private val readByte: () -> Int,
    private val rawOut: OutputStream,
    private val hasPty: Boolean,
    private val history: MutableList<String> = mutableListOf(),
    private val maxHistory: Int = 100
) {
    private var skipNextLf = false

    fun readLine(
        prompt: String,
        isRunning: () -> Boolean = { true },
        completer: (String) -> CompletionResult = { CompletionResult(0, emptyList()) }
    ): String? {
        if (prompt.isNotEmpty()) {
            writeOut(prompt)
        }

        val buffer = StringBuilder()
        var cursor = 0
        var historyIndex = history.size
        var savedDraft = ""
        var lastKeyWasTab = false

        fun redrawLine() {
            if (!hasPty) return
            val sb = StringBuilder()
            sb.append('\r').append(prompt).append(buffer).append("\u001B[K")
            val tailCodePoints = Character.codePointCount(buffer, cursor, buffer.length)
            if (tailCodePoints > 0) {
                sb.append("\u001B[").append(tailCodePoints).append('D')
            }
            writeOut(sb.toString())
        }

        fun moveCursorTo(newCursor: Int) {
            if (newCursor == cursor) return
            val oldCursor = cursor
            cursor = newCursor.coerceIn(0, buffer.length)
            if (!hasPty) return
            if (cursor < oldCursor) {
                val steps = Character.codePointCount(buffer, cursor, oldCursor)
                if (steps > 0) writeOut("\u001B[${steps}D")
            } else {
                val steps = Character.codePointCount(buffer, oldCursor, cursor)
                if (steps > 0) writeOut("\u001B[${steps}C")
            }
        }

        fun replaceLine(newText: String) {
            buffer.setLength(0)
            buffer.append(newText)
            cursor = buffer.length
            redrawLine()
        }

        fun navigateHistory(delta: Int) {
            if (history.isEmpty()) return
            val nextIndex = (historyIndex + delta).coerceIn(0, history.size)
            if (nextIndex == historyIndex) return
            if (historyIndex == history.size) {
                savedDraft = buffer.toString()
            }
            historyIndex = nextIndex
            val target = if (historyIndex == history.size) savedDraft else history[historyIndex]
            replaceLine(target)
        }

        fun deleteBackward() {
            if (cursor <= 0) return
            val prevIdx = Character.offsetByCodePoints(buffer, cursor, -1)
            val wasAtEnd = cursor == buffer.length
            val deletedSingleAscii = (cursor - prevIdx == 1) && buffer[prevIdx].code < 0x80
            buffer.delete(prevIdx, cursor)
            cursor = prevIdx
            if (hasPty) {
                if (wasAtEnd && deletedSingleAscii) {
                    writeOut("\b \b")
                } else {
                    redrawLine()
                }
            }
        }

        fun deleteForward() {
            if (cursor >= buffer.length) return
            val nextIdx = Character.offsetByCodePoints(buffer, cursor, 1)
            buffer.delete(cursor, nextIdx)
            redrawLine()
        }

        fun handleTab() {
            val result = completer(buffer.substring(0, cursor))
            val candidates = result.candidates
            if (candidates.isEmpty()) return

            val prefixStart = result.prefixStart.coerceIn(0, cursor)
            val currentPrefix = buffer.substring(prefixStart, cursor)

            if (candidates.size == 1) {
                val match = candidates[0]
                val appendSpace = !match.endsWith("/") && !match.endsWith("=") &&
                    (cursor == buffer.length || !buffer[cursor].isWhitespace())
                val replacement = if (appendSpace) "$match " else match
                buffer.replace(prefixStart, cursor, replacement)
                cursor = prefixStart + replacement.length
                redrawLine()
                lastKeyWasTab = false
                return
            }

            val lcp = longestCommonPrefix(candidates)
            if (lcp.length > currentPrefix.length) {
                buffer.replace(prefixStart, cursor, lcp)
                cursor = prefixStart + lcp.length
                redrawLine()
                lastKeyWasTab = false
                return
            }

            if (lastKeyWasTab && hasPty) {
                writeOut("\r\n")
                writeOut(candidates.joinToString("  "))
                writeOut("\r\n")
                redrawLine()
            }
            lastKeyWasTab = true
        }

        while (isRunning()) {
            val b = readByte()
            if (b == -1) {
                return if (buffer.isEmpty()) null else buffer.toString()
            }

            if (skipNextLf && b == '\n'.code) {
                skipNextLf = false
                continue
            }
            skipNextLf = false

            if (b != 9) {
                lastKeyWasTab = false
            }

            when (b) {
                '\r'.code -> {
                    skipNextLf = true
                    if (hasPty) writeOut("\r\n")
                    val line = buffer.toString()
                    recordHistory(line)
                    return line
                }
                '\n'.code -> {
                    if (hasPty) writeOut("\r\n")
                    val line = buffer.toString()
                    recordHistory(line)
                    return line
                }
                1 -> moveCursorTo(0) // Ctrl+A
                3 -> { // Ctrl+C
                    if (hasPty) writeOut("^C\r\n")
                    return ""
                }
                4 -> { // Ctrl+D
                    if (buffer.isEmpty()) {
                        if (hasPty) writeOut("\r\n")
                        return null
                    }
                    deleteForward()
                }
                5 -> moveCursorTo(buffer.length) // Ctrl+E
                9 -> handleTab()
                21 -> { // Ctrl+U
                    if (cursor > 0) {
                        buffer.delete(0, cursor)
                        cursor = 0
                        redrawLine()
                    }
                }
                127, 8 -> deleteBackward()
                27 -> { // ESC
                    when (val action = readEscapeAction()) {
                        EscapeAction.UP -> navigateHistory(-1)
                        EscapeAction.DOWN -> navigateHistory(1)
                        EscapeAction.LEFT -> {
                            if (cursor > 0) {
                                moveCursorTo(Character.offsetByCodePoints(buffer, cursor, -1))
                            }
                        }
                        EscapeAction.RIGHT -> {
                            if (cursor < buffer.length) {
                                moveCursorTo(Character.offsetByCodePoints(buffer, cursor, 1))
                            }
                        }
                        EscapeAction.HOME -> moveCursorTo(0)
                        EscapeAction.END -> moveCursorTo(buffer.length)
                        EscapeAction.DELETE -> deleteForward()
                        EscapeAction.EOF -> return if (buffer.isEmpty()) null else buffer.toString()
                        EscapeAction.IGNORE -> { /* swallow unrecognized sequence */ }
                    }
                }
                else -> {
                    if (b in 32..126) {
                        val ch = b.toChar()
                        val atEnd = cursor == buffer.length
                        buffer.insert(cursor, ch)
                        cursor++
                        if (hasPty) {
                            if (atEnd) {
                                rawOut.write(b)
                                rawOut.flush()
                            } else {
                                redrawLine()
                            }
                        }
                    } else if (b >= 0x80) {
                        val decoded = readUtf8Char(b) ?: continue
                        val atEnd = cursor == buffer.length
                        buffer.insert(cursor, decoded)
                        cursor += decoded.length
                        if (hasPty) {
                            if (atEnd) {
                                writeOut(decoded)
                            } else {
                                redrawLine()
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun readUtf8Char(firstByte: Int): String? {
        val expectedLen = when (firstByte) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> return null
        }
        val bytes = ByteArray(expectedLen)
        bytes[0] = firstByte.toByte()
        for (i in 1 until expectedLen) {
            val next = readByte()
            if (next == -1 || (next and 0xC0) != 0x80) {
                return null
            }
            bytes[i] = next.toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun readEscapeAction(): EscapeAction {
        val b1 = readByte()
        if (b1 == -1) return EscapeAction.EOF
        return when (b1) {
            '['.code -> readCsiSequence()
            'O'.code -> readSs3Sequence()
            else -> EscapeAction.IGNORE
        }
    }

    private fun readCsiSequence(): EscapeAction {
        val params = StringBuilder()
        while (true) {
            val b = readByte()
            if (b == -1) return EscapeAction.EOF
            if (b in 0x40..0x7E) {
                return when (b) {
                    'A'.code -> EscapeAction.UP
                    'B'.code -> EscapeAction.DOWN
                    'C'.code -> EscapeAction.RIGHT
                    'D'.code -> EscapeAction.LEFT
                    'H'.code -> EscapeAction.HOME
                    'F'.code -> EscapeAction.END
                    '~'.code -> when (params.toString()) {
                        "1", "7" -> EscapeAction.HOME
                        "4", "8" -> EscapeAction.END
                        "3" -> EscapeAction.DELETE
                        else -> EscapeAction.IGNORE
                    }
                    else -> EscapeAction.IGNORE
                }
            }
            if (b in 0x20..0x3F) {
                if (params.length < 16) params.append(b.toChar())
            } else {
                return EscapeAction.IGNORE
            }
        }
    }

    private fun readSs3Sequence(): EscapeAction {
        val b = readByte()
        if (b == -1) return EscapeAction.EOF
        return when (b) {
            'A'.code -> EscapeAction.UP
            'B'.code -> EscapeAction.DOWN
            'C'.code -> EscapeAction.RIGHT
            'D'.code -> EscapeAction.LEFT
            'H'.code -> EscapeAction.HOME
            'F'.code -> EscapeAction.END
            else -> EscapeAction.IGNORE
        }
    }

    private fun recordHistory(line: String) {
        if (line.isBlank()) return
        if (history.lastOrNull() == line) return
        history.add(line)
        if (history.size > maxHistory) {
            history.removeAt(0)
        }
    }

    private fun writeOut(text: String) {
        rawOut.write(text.toByteArray(Charsets.UTF_8))
        rawOut.flush()
    }

    private enum class EscapeAction {
        UP, DOWN, LEFT, RIGHT, HOME, END, DELETE, IGNORE, EOF
    }

    companion object {
        internal fun longestCommonPrefix(items: List<String>): String {
            if (items.isEmpty()) return ""
            var prefix = items[0]
            for (i in 1 until items.size) {
                val item = items[i]
                var j = 0
                val limit = minOf(prefix.length, item.length)
                while (j < limit && prefix[j] == item[j]) {
                    j++
                }
                prefix = prefix.substring(0, j)
                if (prefix.isEmpty()) break
            }
            return prefix
        }
    }
}
