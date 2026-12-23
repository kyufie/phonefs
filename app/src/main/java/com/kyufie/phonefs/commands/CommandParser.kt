package com.kyufie.phonefs.commands

internal object CommandParser {
    private fun lex(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inSingleQuote = false
        var inDoubleQuote = false
        var tokenStarted = false
        var i = 0
        val len = input.length

        while (i < len) {
            val ch = input[i]
            when {
                inSingleQuote -> {
                    if (ch == '\'') {
                        inSingleQuote = false
                    } else {
                        current.append(ch)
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
                                current.append(next)
                                i++
                            } else {
                                current.append(ch)
                            }
                        }
                        else -> current.append(ch)
                    }
                }
                ch == '\\' -> {
                    if (i + 1 >= len) {
                        throw CommandParseException("Trailing backslash")
                    }
                    current.append(input[++i])
                    tokenStarted = true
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
                        tokens.add(current.toString())
                        current.setLength(0)
                        tokenStarted = false
                    }
                }
                else -> {
                    current.append(ch)
                    tokenStarted = true
                }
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
            tokens.add(current.toString())
        }
        return tokens
    }

    fun parseCommand(input: String): ParsedCommand {
        return ParsedCommand(lex(input))
    }

    fun tokenize(input: String): List<String> = lex(input)
}
