package com.kyufie.phonefs.commands

internal data class LexPart(val text: String, val quoted: Boolean)

internal class LexToken(val parts: List<LexPart>) {
    val text: String = parts.joinToString("") { it.text }
}

internal object CommandParser {
    private fun lexRich(input: String, splitStatements: Boolean): List<List<LexToken>> {
        val statements = mutableListOf<List<LexToken>>()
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
                splitStatements && ch == ';' -> {
                    if (tokenStarted) {
                        flushToken()
                    }
                    if (tokens.isEmpty()) {
                        throw CommandParseException("Syntax error near unexpected token ';'")
                    }
                    statements.add(tokens.toList())
                    tokens.clear()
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
        if (tokens.isNotEmpty()) {
            statements.add(tokens.toList())
        }
        return statements
    }

    fun parseStatements(input: String): List<List<LexToken>> =
        lexRich(input, splitStatements = true)

    fun parseTokens(input: String): List<LexToken> =
        lexRich(input, splitStatements = false).firstOrNull() ?: emptyList()

    fun parseCommand(input: String): ParsedCommand = ParsedCommand(tokenize(input))

    fun tokenize(input: String): List<String> = parseTokens(input).map { it.text }
}
