package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.NodeType
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import java.io.OutputStream
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

internal class CommandHandlers(private val vfs: VirtualFileSystem) {

    private val glob = GlobExpander(vfs)

    fun handleLs(
        args: List<LexToken>,
        cwd: String,
        stdout: PrintWriter,
        stderr: PrintWriter,
        useColor: Boolean = false
    ): CommandResult {
        val targets = if (args.isEmpty()) listOf(cwd) else glob.expandAll(args, cwd)
        if (targets.size == 1) {
            val target = targets[0]
            when (vfs.nodeType(target, cwd)) {
                NodeType.DIRECTORY -> printDirectoryEntries(target, cwd, stdout, useColor)
                NodeType.FILE -> stdout.println(target)
            }
            return CommandResult(exitCode = 0)
        }

        val files = mutableListOf<String>()
        val dirs = mutableListOf<String>()
        var exitCode = 0
        for (target in targets) {
            try {
                when (vfs.nodeType(target, cwd)) {
                    NodeType.FILE -> files.add(target)
                    NodeType.DIRECTORY -> dirs.add(target)
                }
            } catch (e: VfsException) {
                stderr.println(e.message)
                exitCode = 1
            } catch (e: ProviderException) {
                stderr.println(e.message)
                exitCode = 1
            }
        }

        for (file in files) {
            stdout.println(file)
        }
        var printedSection = files.isNotEmpty()
        for (dir in dirs) {
            if (printedSection) {
                stdout.println()
            }
            stdout.println("$dir:")
            try {
                printDirectoryEntries(dir, cwd, stdout, useColor)
            } catch (e: VfsException) {
                stderr.println(e.message)
                exitCode = 1
            } catch (e: ProviderException) {
                stderr.println(e.message)
                exitCode = 1
            }
            printedSection = true
        }
        return CommandResult(exitCode = exitCode)
    }

    private fun printDirectoryEntries(
        target: String,
        cwd: String,
        stdout: PrintWriter,
        useColor: Boolean
    ) {
        val entries = vfs.list(target, cwd)
        for ((name1, type) in entries) {
            if (type == NodeType.DIRECTORY) {
                val name = if (useColor) "\u001b[1;34m$name1\u001b[0m" else name1
                stdout.println("$name/")
            } else {
                stdout.println(name1)
            }
        }
    }

    fun handleCat(
        args: List<LexToken>,
        cwd: String,
        stdout: PrintWriter,
        rawStdout: OutputStream?,
        stderr: PrintWriter
    ): CommandResult {
        if (args.isEmpty()) {
            stderr.println("Usage: cat <path(s)>")
            return CommandResult(exitCode = 2)
        }
        val targets = glob.expandAll(args, cwd)
        if (targets.size > 1) {
            try {
                if (targets.any { vfs.isBinary(it, cwd) }) {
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
        for (path in targets) {
            try {
                when (val output = vfs.read(path, cwd)) {
                    is VfsOutput.Binary -> {
                        if (!writeBinaryOutput(output.bytes, stdout, rawStdout, stderr)) {
                            exitCode = 1
                        }
                    }
                    is VfsOutput.Text -> {
                        stdout.print(output.text)
                        if (!output.text.endsWith("\n")) stdout.println()
                    }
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

    fun handleWrite(args: List<LexToken>, cwd: String, stderr: PrintWriter): CommandResult {
        if (args.size < 2) {
            stderr.println("Usage: write <path> <value...>")
            return CommandResult(2)
        }
        val target = glob.expandSingle(args[0], cwd)
        vfs.write(target, cwd, args.drop(1).joinToString(" ") { it.text })
        return CommandResult(0)
    }

    fun handleAction(
        args: List<LexToken>,
        cwd: String,
        stdout: PrintWriter,
        rawStdout: OutputStream?,
        stderr: PrintWriter,
        registerCancel: (() -> Unit) -> Unit = {}
    ): CommandResult {
        if (args.isEmpty()) {
            stderr.println("Usage: action <path> [args...]")
            return CommandResult(2)
        }
        val target = glob.expandSingle(args[0], cwd)
        val cancelled = AtomicBoolean(false)
        val output = vfs.action(
            target,
            cwd,
            args.drop(1).map { it.text },
            registerCancel = { hook ->
                registerCancel {
                    cancelled.set(true)
                    hook()
                }
            }
        )
        if (cancelled.get()) {
            return CommandResult(130)
        }
        when (output) {
            ActionOutput.Ok -> stdout.print(OutputFormats.Ok.format(Unit))
            is ActionOutput.Text -> stdout.print(output.text)
            is ActionOutput.Binary -> {
                if (!writeBinaryOutput(output.bytes, stdout, rawStdout, stderr)) {
                    return CommandResult(1)
                }
            }
        }
        return CommandResult(0)
    }

    private fun writeBinaryOutput(
        bytes: ByteArray,
        stdout: PrintWriter,
        rawStdout: OutputStream?,
        stderr: PrintWriter
    ): Boolean {
        if (rawStdout == null) {
            stderr.println("Binary output requires a raw output stream")
            return false
        }
        stdout.flush()
        rawStdout.write(bytes)
        rawStdout.flush()
        return true
    }

    fun handleWatch(
        args: List<LexToken>,
        cwd: String,
        stdout: PrintWriter,
        stderr: PrintWriter,
        registerCancel: (() -> Unit) -> Unit
    ): CommandResult {
        var once = false
        var idleTimeoutMillis: Long? = null
        var durationMillis: Long? = null
        var targetToken: LexToken? = null

        var i = 0
        while (i < args.size) {
            val token = args[i]
            val arg = token.text
            when {
                arg == "-1" || arg == "--once" -> {
                    once = true
                }
                arg == "-t" || arg == "--timeout" -> {
                    if (i + 1 >= args.size) {
                        stderr.println("Missing value for $arg")
                        return CommandResult(exitCode = 2)
                    }
                    idleTimeoutMillis = parsePositiveDurationMillis(args[++i].text, arg, stderr)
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
                    durationMillis = parsePositiveDurationMillis(args[++i].text, arg, stderr)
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
                targetToken == null -> {
                    targetToken = token
                }
                else -> {
                    stderr.println("Usage: watch [-1|--once] [-t <sec>|--timeout <sec>] [-d <sec>|--duration <sec>] <path>")
                    return CommandResult(exitCode = 2)
                }
            }
            i++
        }

        val path = targetToken?.let { glob.expandSingle(it, cwd) } ?: run {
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

    fun handleCd(
        args: List<LexToken>,
        cwd: String,
        stderr: PrintWriter
    ): CommandResult {
        if (args.size > 1) {
            stderr.println("Usage: cd [path]")
            return CommandResult(exitCode = 2)
        }
        val target = args.firstOrNull()?.let { glob.expandSingle(it, cwd) } ?: "/"
        val resolved = vfs.resolvePath(target, cwd)
        if (vfs.nodeType(resolved, "/") != NodeType.DIRECTORY) {
            stderr.println("Not a directory: $resolved")
            return CommandResult(exitCode = 1)
        }
        return CommandResult(exitCode = 0, newCwd = resolved)
    }

    fun handleEcho(args: List<LexToken>, cwd: String, stdout: PrintWriter): CommandResult {
        val expanded = glob.expandAll(args, cwd)
        stdout.println(expanded.joinToString(" "))
        return CommandResult(exitCode = 0)
    }

    fun handleHelp(isShell: Boolean, stdout: PrintWriter): CommandResult {
        stdout.println("Available commands:")
        stdout.println("  ls [path(s)]    List directories or files")
        stdout.println("  cat <path(s)>   Print file contents")
        stdout.println("  write <path> <value...>  Write a value to a node")
        stdout.println("  action <path> [args...]  Run a node action")
        stdout.println("  echo [args...]  Print arguments")
        stdout.println("  watch [opts] <path>  Watch node changes (-1/--once, -t/--timeout <sec>, -d/--duration <sec>)")
        stdout.println("  help            List available commands")
        if (isShell) {
            stdout.println("  cd [path]       Change working directory (empty means /)")
            stdout.println("  clear           Clear the screen")
            stdout.println("  exit            Close the session")
        }
        return CommandResult(exitCode = 0)
    }

}
