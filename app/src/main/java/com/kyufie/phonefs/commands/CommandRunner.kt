package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.NodeType
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import java.io.PrintWriter
import java.io.OutputStream
import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

class CommandParseException(message: String) : Exception(message)

data class ParsedCommand(val tokens: List<String>)

data class CommandResult(
    val exitCode: Int,
    val newCwd: String? = null,
    val shouldExit: Boolean = false
)

data class CompletionResult(
    val prefixStart: Int,
    val candidates: List<String>
)

class CommandRunner(private val vfs: VirtualFileSystem) {

    fun execute(
        rawLine: String,
        cwd: String,
        isShell: Boolean,
        stdout: PrintWriter,
        stderr: PrintWriter,
        rawStdout: OutputStream? = null,
        supportsColor: Boolean = false,
        registerCancel: (() -> Unit) -> Unit = {}
    ): CommandResult {
        val parsed = try {
            parseCommand(rawLine)
        } catch (e: CommandParseException) {
            stderr.println(e.message ?: "Syntax error")
            stderr.flush()
            return CommandResult(exitCode = 2)
        }

        if (parsed.tokens.isEmpty()) {
            return CommandResult(exitCode = 0)
        }

        val cmd = parsed.tokens[0]
        val args = parsed.tokens.drop(1)
        return try {
            val result = when (cmd) {
                "ls" -> handleLs(args, cwd, stdout, stderr, useColor = supportsColor)
                "cat" -> handleCat(args, cwd, stdout, rawStdout, stderr)
                "write" -> handleWrite(args, cwd, stderr)
                "action" -> handleAction(args, cwd, stdout, rawStdout, stderr)
                "help" -> handleHelp(isShell, stdout)
                "watch" -> handleWatch(args, cwd, stdout, stderr, registerCancel)
                "cd" -> {
                    if (!isShell) {
                        stderr.println("Unknown command: $cmd")
                        CommandResult(exitCode = 127)
                    } else {
                        handleCd(args, cwd, stderr)
                    }
                }
                "exit" -> {
                    if (!isShell) {
                        stderr.println("Unknown command: $cmd")
                        CommandResult(exitCode = 127)
                    } else {
                        CommandResult(exitCode = 0, shouldExit = true)
                    }
                }
                "clear" -> {
                    if (!isShell) {
                        stderr.println("Unknown command: $cmd")
                        CommandResult(exitCode = 127)
                    } else {
                        stdout.print("\u001b[H\u001b[2J")
                        CommandResult(exitCode = 0)
                    }
                }
                else -> {
                    stderr.println("Unknown command: $cmd")
                    CommandResult(exitCode = 127)
                }
            }
            result
        } catch (e: VfsException) {
            stderr.println(e.message)
            CommandResult(exitCode = 1)
        } catch (e: ProviderException) {
            stderr.println(e.message)
            CommandResult(exitCode = 1)
        } catch (_: CancellationException) {
            CommandResult(exitCode = 130)
        } catch (e: Exception) {
            stderr.println("Error: ${e.message ?: "unexpected failure"}")
            CommandResult(exitCode = 1)
        } finally {
            stdout.flush()
            stderr.flush()
        }
    }

    private fun handleLs(
        args: List<String>,
        cwd: String,
        stdout: PrintWriter,
        stderr: PrintWriter,
        useColor: Boolean = false
    ): CommandResult {
        if (args.size > 1) {
            stderr.println("Usage: ls [path]")
            return CommandResult(exitCode = 2)
        }
        val target = args.firstOrNull() ?: cwd
        val entries = vfs.list(target, cwd)
        for ((name1, type) in entries) {
            if (type == NodeType.DIRECTORY) {
                val name = if (useColor) "\u001b[1;34m$name1\u001b[0m" else name1
                stdout.println("$name/")
            } else {
                stdout.println(name1)
            }
        }
        return CommandResult(exitCode = 0)
    }

    private fun handleCat(
        args: List<String>,
        cwd: String,
        stdout: PrintWriter,
        rawStdout: OutputStream?,
        stderr: PrintWriter
    ): CommandResult {
        if (args.isEmpty()) {
            stderr.println("Usage: cat <path(s)>")
            return CommandResult(exitCode = 2)
        }
        if (args.size > 1) {
            try {
                if (args.any { vfs.isBinary(it, cwd) }) {
                    stderr.println("Binary files cannot be combined with other cat targets")
                    return CommandResult(exitCode = 1)
                }
            } catch (e: VfsException) {
                stderr.println(e.message)
                return CommandResult(exitCode = 1)
            } catch (e: ProviderException) {
                stderr.println(e.message)
                return CommandResult(exitCode = 1)
            }
        }
        var exitCode = 0
        for (path in args) {
            try {
                if (vfs.isBinary(path, cwd)) {
                    if (rawStdout == null) {
                        stderr.println("Binary output requires a raw output stream")
                        exitCode = 1
                        continue
                    }
                    stdout.flush()
                    rawStdout.write(vfs.readBytes(path, cwd))
                    rawStdout.flush()
                } else {
                    val content = vfs.read(path, cwd)
                    stdout.print(content)
                    if (!content.endsWith("\n")) stdout.println()
                }
            } catch (e: VfsException) {
                stderr.println(e.message)
                exitCode = 1
            } catch (e: ProviderException) {
                stderr.println(e.message)
                exitCode = 1
            }
        }
        return CommandResult(exitCode = exitCode)
    }

    private fun handleWrite(args: List<String>, cwd: String, stderr: PrintWriter): CommandResult {
        if (args.size < 2) {
            stderr.println("Usage: write <path> <value...>")
            return CommandResult(2)
        }
        vfs.write(args[0], cwd, args.drop(1).joinToString(" "))
        return CommandResult(0)
    }

    private fun handleAction(args: List<String>, cwd: String, stdout: PrintWriter,
                             rawStdout: OutputStream?, stderr: PrintWriter): CommandResult {
        if (args.isEmpty()) {
            stderr.println("Usage: action <path> [args...]")
            return CommandResult(2)
        }
        val output = vfs.action(args[0], cwd, args.drop(1))
        when (output) {
            is ActionOutput.Text -> if (output.text.isNotEmpty()) stdout.print(output.text)
            is ActionOutput.Binary -> {
                if (rawStdout == null) {
                    stderr.println("Binary output requires a raw output stream")
                    return CommandResult(1)
                }
                stdout.flush()
                rawStdout.write(output.bytes)
                rawStdout.flush()
            }
        }
        return CommandResult(0)
    }

    private fun handleWatch(
        args: List<String>,
        cwd: String,
        stdout: PrintWriter,
        stderr: PrintWriter,
        registerCancel: (() -> Unit) -> Unit
    ): CommandResult {
        var once = false
        var idleTimeoutMillis: Long? = null
        var durationMillis: Long? = null
        var targetPath: String? = null

        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "-1" || arg == "--once" -> {
                    once = true
                }
                arg == "-t" || arg == "--timeout" -> {
                    if (i + 1 >= args.size) {
                        stderr.println("Missing value for $arg")
                        return CommandResult(exitCode = 2)
                    }
                    idleTimeoutMillis = parsePositiveDurationMillis(args[++i], arg, stderr)
                        ?: return CommandResult(exitCode = 2)
                }
                arg.startsWith("--timeout=") -> {
                    idleTimeoutMillis = parsePositiveDurationMillis(
                        arg.substringAfter('='),
                        "--timeout",
                        stderr
                    ) ?: return CommandResult(exitCode = 2)
                }
                arg == "-d" || arg == "--duration" -> {
                    if (i + 1 >= args.size) {
                        stderr.println("Missing value for $arg")
                        return CommandResult(exitCode = 2)
                    }
                    durationMillis = parsePositiveDurationMillis(args[++i], arg, stderr)
                        ?: return CommandResult(exitCode = 2)
                }
                arg.startsWith("--duration=") -> {
                    durationMillis = parsePositiveDurationMillis(
                        arg.substringAfter('='),
                        "--duration",
                        stderr
                    ) ?: return CommandResult(exitCode = 2)
                }
                arg.startsWith("-") -> {
                    stderr.println("Unknown option: $arg")
                    stderr.println("Usage: watch [-1|--once] [-t <sec>|--timeout <sec>] [-d <sec>|--duration <sec>] <path>")
                    return CommandResult(exitCode = 2)
                }
                targetPath == null -> {
                    targetPath = arg
                }
                else -> {
                    stderr.println("Usage: watch [-1|--once] [-t <sec>|--timeout <sec>] [-d <sec>|--duration <sec>] <path>")
                    return CommandResult(exitCode = 2)
                }
            }
            i++
        }

        val path = targetPath ?: run {
            stderr.println("Usage: watch [-1|--once] [-t <sec>|--timeout <sec>] [-d <sec>|--duration <sec>] <path>")
            return CommandResult(exitCode = 2)
        }

        val stopReason = vfs.watch(
            rawPath = path,
            cwd = cwd,
            once = once,
            idleTimeoutMillis = idleTimeoutMillis,
            durationMillis = durationMillis,
            onValue = { value ->
                stdout.print(value)
                if (!value.endsWith("\n")) {
                    stdout.println()
                }
                stdout.flush()
            },
            registerCancel = registerCancel
        )
        return when (stopReason) {
            WatchStopReason.COMPLETED, WatchStopReason.DURATION_ELAPSED -> CommandResult(exitCode = 0)
            WatchStopReason.IDLE_TIMEOUT -> CommandResult(exitCode = 124)
            WatchStopReason.CANCELLED -> CommandResult(exitCode = 130)
        }
    }

    private fun parsePositiveDurationMillis(
        raw: String,
        flag: String,
        stderr: PrintWriter
    ): Long? {
        val seconds = raw.toDoubleOrNull()
        if (seconds == null || !seconds.isFinite() || seconds <= 0.0) {
            stderr.println("Invalid $flag value: $raw (expected positive seconds)")
            return null
        }
        return (seconds * 1000.0).roundToLong().coerceAtLeast(1L)
    }

    private fun handleCd(
        args: List<String>,
        cwd: String,
        stderr: PrintWriter
    ): CommandResult {
        if (args.size > 1) {
            stderr.println("Usage: cd [path]")
            return CommandResult(exitCode = 2)
        }
        val target = args.firstOrNull() ?: "/"
        val resolved = vfs.resolvePath(target, cwd)
        if (vfs.nodeType(resolved, "/") != NodeType.DIRECTORY) {
            stderr.println("Not a directory: $resolved")
            return CommandResult(exitCode = 1)
        }
        return CommandResult(exitCode = 0, newCwd = resolved)
    }

    private fun handleHelp(isShell: Boolean, stdout: PrintWriter): CommandResult {
        stdout.println("Available commands:")
        stdout.println("  ls [path]       List a directory")
        stdout.println("  cat <path(s)>   Print file contents")
        stdout.println("  write <path> <value...>  Write a value to a node")
        stdout.println("  action <path> [args...]  Run a node action")
        stdout.println("  watch [opts] <path>  Watch node changes (-1/--once, -t/--timeout <sec>, -d/--duration <sec>)")
        stdout.println("  help            List available commands")
        if (isShell) {
            stdout.println("  cd [path]       Change working directory (empty means /)")
            stdout.println("  clear           Clear the screen")
            stdout.println("  exit            Close the session")
        }
        return CommandResult(exitCode = 0)
    }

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
            val prior = tokenize(lineBeforeCursor.substring(0, context.tokenStart))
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
        if (context.tokenIndex > 1 && context.firstToken != "cat") {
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
    )

    private fun parseCompletionContext(lineBeforeCursor: String): CompletionContext {
        var i = 0
        val len = lineBeforeCursor.length
        var tokenIndex = 0
        var firstToken = ""

        while (i < len) {
            while (i < len && lineBeforeCursor[i].isWhitespace()) {
                i++
            }
            if (i >= len) {
                return CompletionContext(len, "", tokenIndex, firstToken)
            }

            val start = i
            val current = StringBuilder()
            var inSingleQuote = false
            var inDoubleQuote = false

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
                    ch == '>' -> {
                        current.append(ch)
                    }
                    ch.isWhitespace() -> break
                    else -> current.append(ch)
                }
                i++
            }

            if (i == len) {
                return CompletionContext(start, current.toString(), tokenIndex, firstToken)
            }

            if (tokenIndex == 0) {
                firstToken = current.toString()
            }
            tokenIndex++
        }

        return CompletionContext(len, "", tokenIndex, firstToken)
    }

    private fun formatCompletedPath(path: String): String {
        return if (path.any { it.isWhitespace() }) "\"$path\"" else path
    }

    companion object {
        private val EXEC_COMMANDS = listOf("ls", "cat", "write", "watch", "action", "help")
        private val SHELL_COMMANDS = EXEC_COMMANDS + listOf("cd", "clear", "exit")
        private val PATH_COMMANDS = setOf("ls", "cat", "write", "watch", "action", "cd")

        private sealed interface LexToken {
            data class Word(val text: String) : LexToken
            data object RedirectOut : LexToken
        }

        private fun lex(input: String): List<LexToken> {
            val tokens = mutableListOf<LexToken>()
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
                    ch == '>' -> {
                        if (tokenStarted) {
                            tokens.add(LexToken.Word(current.toString()))
                            current.setLength(0)
                            tokenStarted = false
                        }
                        if (i + 1 < len && input[i + 1] == '>') {
                            throw CommandParseException("Append redirection '>>' is not supported")
                        }
                        tokens.add(LexToken.RedirectOut)
                    }
                    ch.isWhitespace() -> {
                        if (tokenStarted) {
                            tokens.add(LexToken.Word(current.toString()))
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
                tokens.add(LexToken.Word(current.toString()))
            }
            return tokens
        }

        fun parseCommand(input: String): ParsedCommand {
            val lexTokens = lex(input)
            val words = mutableListOf<String>()
            var i = 0
            while (i < lexTokens.size) {
                when (val tok = lexTokens[i]) {
                    is LexToken.Word -> words.add(tok.text)
                    LexToken.RedirectOut -> {
                        throw CommandParseException("Output redirection is not supported; use write")
                    }
                }
                i++
            }
            return ParsedCommand(words)
        }

        fun tokenize(input: String): List<String> {
            return lex(input).map { tok ->
                when (tok) {
                    is LexToken.Word -> tok.text
                    LexToken.RedirectOut -> ">"
                }
            }
        }
    }
}
