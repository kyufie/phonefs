package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.AccessScope
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VirtualFileSystem
import java.io.OutputStream
import java.io.PrintWriter
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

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

    private val handlers = CommandHandlers(vfs)
    private val completer = CommandCompleter(vfs)

    /** A runner limited to [scope], or this runner if [scope] is null. */
    fun restrictedTo(scope: AccessScope?): CommandRunner =
        if (scope == null) this else CommandRunner(vfs.restrictedTo(scope))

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
        val statements = try {
            CommandParser.parseStatements(rawLine)
        } catch (e: CommandParseException) {
            stderr.println(e.message ?: "Syntax error")
            stderr.flush()
            return CommandResult(exitCode = 2)
        }

        if (statements.isEmpty()) {
            return CommandResult(exitCode = 0)
        }

        var currentCwd = cwd
        var latestNewCwd: String? = null
        var lastExitCode = 0
        var shouldExit = false

        for (tokens in statements) {
            val cancelled = AtomicBoolean(false)
            val result = executeStatement(
                tokens = tokens,
                cwd = currentCwd,
                isShell = isShell,
                stdout = stdout,
                stderr = stderr,
                rawStdout = rawStdout,
                supportsColor = supportsColor,
                registerCancel = { hook ->
                    registerCancel {
                        cancelled.set(true)
                        hook()
                    }
                }
            )
            lastExitCode = result.exitCode
            result.newCwd?.let {
                currentCwd = it
                latestNewCwd = it
            }
            if (result.shouldExit) {
                shouldExit = true
                break
            }
            if (cancelled.get() || result.exitCode == 130 || Thread.currentThread().isInterrupted) {
                break
            }
        }

        return CommandResult(
            exitCode = lastExitCode,
            newCwd = latestNewCwd,
            shouldExit = shouldExit
        )
    }

    private fun executeStatement(
        tokens: List<LexToken>,
        cwd: String,
        isShell: Boolean,
        stdout: PrintWriter,
        stderr: PrintWriter,
        rawStdout: OutputStream?,
        supportsColor: Boolean,
        registerCancel: (() -> Unit) -> Unit
    ): CommandResult {
        val cmd = tokens[0].text
        val args = tokens.drop(1)
        return try {
            when (cmd) {
                "ls" -> handlers.handleLs(args, cwd, stdout, stderr, useColor = supportsColor)
                "cat" -> handlers.handleCat(args, cwd, stdout, rawStdout, stderr)
                "write" -> handlers.handleWrite(args, cwd, stderr)
                "action" -> handlers.handleAction(args, cwd, stdout, rawStdout, stderr, registerCancel)
                "echo" -> handlers.handleEcho(args, cwd, stdout)
                "help" -> handlers.handleHelp(isShell, stdout)
                "watch" -> handlers.handleWatch(args, cwd, stdout, stderr, registerCancel)
                "cd" -> {
                    if (!isShell) {
                        stderr.println("Unknown command: $cmd")
                        CommandResult(exitCode = 127)
                    } else {
                        handlers.handleCd(args, cwd, stderr)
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
        } catch (e: GlobException) {
            stderr.println(e.message)
            CommandResult(exitCode = 1)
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

    fun complete(
        lineBeforeCursor: String,
        cwd: String,
        isShell: Boolean
    ): CompletionResult = completer.complete(lineBeforeCursor, cwd, isShell)

    companion object {
        fun parseCommand(input: String): ParsedCommand = CommandParser.parseCommand(input)

        fun tokenize(input: String): List<String> = CommandParser.tokenize(input)
    }
}
