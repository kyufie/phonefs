package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.NodeType
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VirtualFileSystem

internal class CommandCompleter(private val vfs: VirtualFileSystem) {
    private val EXEC_COMMANDS = listOf("ls", "cat", "write", "watch", "action", "echo", "help")
    private val SHELL_COMMANDS = EXEC_COMMANDS + listOf("cd", "clear", "exit")
    private val PATH_COMMANDS = setOf("ls", "cat", "write", "watch", "action", "echo", "cd")


    fun complete(
        lineBeforeCursor: String,
        cwd: String,
        isShell: Boolean
    ): CompletionResult {
        val context = parseCompletionContext(lineBeforeCursor)

        if (context.tokenIndex == 0) {
            val commands = if (isShell) SHELL_COMMANDS else EXEC_COMMANDS
            val matches = commands.filter { it.startsWith(context.token) }.sorted()
            return CompletionResult(prefixStart = context.tokenStart, candidates = matches)
        }

        if (context.firstToken == "action" && context.tokenIndex >= 2) {
            val prior = CommandParser.tokenize(
                lineBeforeCursor.substring(context.statementStart, context.tokenStart)
            )
            val path = prior.getOrNull(1) ?: return CompletionResult(context.tokenStart, emptyList())
            val specs = try { vfs.actionArgs(path, cwd) } catch (_: VfsException) {
                return CompletionResult(context.tokenStart, emptyList())
            } catch (_: ProviderException) {
                return CompletionResult(context.tokenStart, emptyList())
            }
            val eq = context.token.indexOf('=')
            if (eq >= 0) {
                val spec = specs.firstOrNull { it.name == context.token.substring(0, eq) }
                val values = when (val type = spec?.type) {
                    is com.kyufie.phonefs.vfs.ArgType.Choice -> type.values
                    com.kyufie.phonefs.vfs.ArgType.Bool -> listOf("true", "false")
                    else -> emptyList()
                }
                val prefix = context.token.substring(eq + 1)
                return CompletionResult(context.tokenStart + eq + 1, values.filter { it.startsWith(prefix) })
            }
            val suppliedTokens = prior.drop(2)
            val suppliedNames = suppliedTokens.mapIndexedNotNull { index, value ->
                if ('=' in value) value.substringBefore('=') else specs.getOrNull(index)?.name
            }.toSet()
            val positionals = suppliedTokens.count { '=' !in it }
            val candidates = specs.drop(positionals).filterNot { it.name in suppliedNames }
                .map { "${it.name}=" }.filter { it.startsWith(context.token) }
            return CompletionResult(context.tokenStart, candidates)
        }
        if (context.firstToken !in PATH_COMMANDS) {
            return CompletionResult(prefixStart = context.tokenStart, candidates = emptyList())
        }
        if (context.tokenIndex > 1 && context.firstToken !in setOf("cat", "ls", "echo")) {
            return CompletionResult(prefixStart = context.tokenStart, candidates = emptyList())
        }

        val token = context.token
        val lastSlash = token.lastIndexOf('/')
        val dirPart = if (lastSlash >= 0) token.substring(0, lastSlash + 1) else ""
        val namePrefix = if (lastSlash >= 0) token.substring(lastSlash + 1) else token
        val listTarget = dirPart.ifEmpty { cwd }

        val entries = try {
            vfs.list(listTarget, cwd)
        } catch (_: VfsException) {
            return CompletionResult(prefixStart = context.tokenStart, candidates = emptyList())
        } catch (_: ProviderException) {
            return CompletionResult(prefixStart = context.tokenStart, candidates = emptyList())
        }

        val candidates = entries
            .filter { it.name.startsWith(namePrefix) }
            .filter { entry ->
                val required = when (context.firstToken) {
                    "cat" -> VfsOperation.READ
                    "write" -> VfsOperation.WRITE
                    "watch" -> VfsOperation.WATCH
                    "action" -> VfsOperation.ACTION
                    else -> null
                }
                entry.type == NodeType.DIRECTORY || required == null || required in entry.capabilities
            }
            .sortedBy { it.name }
            .map { entry ->
                val suffix = if (entry.type == NodeType.DIRECTORY) "/" else ""
                formatCompletedPath(dirPart + entry.name + suffix)
            }

        return CompletionResult(prefixStart = context.tokenStart, candidates = candidates)
    }

    private data class CompletionContext(
        val tokenStart: Int,
        val token: String,
        val tokenIndex: Int,
        val firstToken: String,
        val statementStart: Int,
    )

    private fun parseCompletionContext(lineBeforeCursor: String): CompletionContext {
        var i = 0
        val len = lineBeforeCursor.length
        var tokenIndex = 0
        var firstToken = ""
        var statementStart = 0

        while (i < len) {
            while (i < len && lineBeforeCursor[i].isWhitespace()) {
                i++
            }
            if (i >= len) {
                return CompletionContext(len, "", tokenIndex, firstToken, statementStart)
            }
            if (lineBeforeCursor[i] == ';') {
                i++
                tokenIndex = 0
                firstToken = ""
                statementStart = i
                continue
            }

            val start = i
            val current = StringBuilder()
            var inSingleQuote = false
            var inDoubleQuote = false
            var hitSeparator = false

            while (i < len) {
                val ch = lineBeforeCursor[i]
                when {
                    inSingleQuote -> {
                        if (ch == '\'') {
                            inSingleQuote = false
                        } else {
                            current.append(ch)
                        }
                    }
                    inDoubleQuote -> {
                        if (ch == '"') {
                            inDoubleQuote = false
                        } else if (ch == '\\' && i + 1 < len) {
                            val next = lineBeforeCursor[i + 1]
                            if (next == '"' || next == '\\' || next == '$' || next == '`') {
                                current.append(next)
                                i++
                            } else {
                                current.append(ch)
                            }
                        } else {
                            current.append(ch)
                        }
                    }
                    ch == '\\' && i + 1 < len -> {
                        current.append(lineBeforeCursor[++i])
                    }
                    ch == '\'' -> inSingleQuote = true
                    ch == '"' -> inDoubleQuote = true
                    ch == ';' -> {
                        hitSeparator = true
                        i++
                        break
                    }
                    ch == '>' -> {
                        current.append(ch)
                    }
                    ch.isWhitespace() -> break
                    else -> current.append(ch)
                }
                i++
            }

            if (hitSeparator) {
                tokenIndex = 0
                firstToken = ""
                statementStart = i
                continue
            }

            if (i == len) {
                return CompletionContext(start, current.toString(), tokenIndex, firstToken, statementStart)
            }

            if (tokenIndex == 0) {
                firstToken = current.toString()
            }
            tokenIndex++
        }

        return CompletionContext(len, "", tokenIndex, firstToken, statementStart)
    }

    private fun formatCompletedPath(path: String): String {
        return if (path.any { it.isWhitespace() }) "\"$path\"" else path
    }

}
