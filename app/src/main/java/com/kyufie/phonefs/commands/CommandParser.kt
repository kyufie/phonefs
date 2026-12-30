package com.kyufie.phonefs.commands

internal data class LexPart(val text: String, val quoted: Boolean)

internal class LexToken(val parts: List<LexPart>) {
    val text: String = parts.joinToString("") { it.text }
}

internal object CommandParser {
    private fun lexRich(input: String): List<LexToken> {
        val tokens = mutableListOf<LexToken>()
        val parts = mutableListOf<LexPart>()
        val current = StringBuilder()
        var currentQuoted = false
        var inSingleQuote = false
        var inDoubleQuote = false
        var tokenStarted = false
        var i = 0
        val len = input.length

        fun appendChar(ch: Char, quoted: Boolean) {
            if (current.isNotEmpty() && currentQuoted != quoted) {
                parts.add(LexPart(current.toString(), currentQuoted))
                current.setLength(0)
            }
            currentQuoted = quoted
            current.append(ch)
            tokenStarted = true
        }

        fun flushToken() {
            if (current.isNotEmpty()) {
                parts.add(LexPart(current.toString(), currentQuoted))
                current.setLength(0)
            }
            tokens.add(LexToken(parts.toList()))
            parts.clear()
            tokenStarted = false
        }

        while (i < len) {
            val ch = input[i]
            when {
                inSingleQuote -> {
                    if (ch == '\'') {
                        inSingleQuote = false
                    } else {
                        appendChar(ch, quoted = true)
                    }
                }
                inDoubleQuote -> {
                    when (ch) {
                        '"' -> inDoubleQuote = false
                        '\\' -> {
                            if (i + 1 >= len) {
                                throw CommandParseException("Unterminated double quote")
                            }
                            val next = input[i + 1]
                            if (next == '"' || next == '\\' || next == '$' || next == '`') {
                                appendChar(next, quoted = true)
                                i++
                            } else {
                                appendChar(ch, quoted = true)
                            }
                        }
                        else -> appendChar(ch, quoted = true)
                    }
                }
                ch == '\\' -> {
                    if (i + 1 >= len) {
                        throw CommandParseException("Trailing backslash")
                    }
                    appendChar(input[++i], quoted = true)
                }
                ch == '\'' -> {
                    inSingleQuote = true
                    tokenStarted = true
                }
                ch == '"' -> {
                    inDoubleQuote = true
                    tokenStarted = true
                }
                ch.isWhitespace() -> {
                    if (tokenStarted) {
                        flushToken()
                    }
                }
                else -> appendChar(ch, quoted = false)
            }
            i++
        }

        if (inSingleQuote) {
            throw CommandParseException("Unterminated single quote")
        }
        if (inDoubleQuote) {
            throw CommandParseException("Unterminated double quote")
        }
        if (tokenStarted) {
            flushToken()
        }
        return tokens
    }

    fun parseTokens(input: String): List<LexToken> = lexRich(input)

    fun parseCommand(input: String): ParsedCommand = ParsedCommand(tokenize(input))

    fun tokenize(input: String): List<String> = lexRich(input).map { it.text }
}
