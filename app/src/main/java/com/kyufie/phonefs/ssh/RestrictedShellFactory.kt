package com.kyufie.phonefs.ssh

import com.kyufie.phonefs.commands.CommandRunner
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.shell.ShellFactory
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class RestrictedShellFactory(
    private val commandRunner: CommandRunner,
    private val executor: ExecutorService
) : ShellFactory {

    override fun createShell(channel: ChannelSession?): Command {
        return RestrictedShellCommand(commandRunner, executor)
    }

    private class RestrictedShellCommand(
        private var commandRunner: CommandRunner,
        private val executor: ExecutorService
    ) : Command {

        private var inStream: InputStream? = null
        private var outStream: OutputStream? = null
        private var errStream: OutputStream? = null
        private var exitCallback: ExitCallback? = null
        private val running = AtomicBoolean(false)
        private val commandRunning = AtomicBoolean(false)
        private val cancelHook = AtomicReference<(() -> Unit)?>(null)
        private val inputQueue = LinkedBlockingQueue<Int>()
        private var sessionTask: Future<*>? = null
        private var inputReaderTask: Future<*>? = null

        override fun setInputStream(inStream: InputStream?) {
            this.inStream = inStream
        }

        override fun setOutputStream(out: OutputStream?) {
            this.outStream = out
        }

        override fun setErrorStream(err: OutputStream?) {
            this.errStream = err
        }

        override fun setExitCallback(callback: ExitCallback?) {
            this.exitCallback = callback
        }

        override fun start(channel: ChannelSession?, env: Environment?) {
            val restrictions = channel?.serverSession?.getAttribute(AuthorizedKeyStore.KEY_RESTRICTIONS_ATTR)
            val rawOut = outStream ?: NullOutputStream
            val rawErr = errStream ?: NullOutputStream
            val hasPty = env?.env?.containsKey(Environment.ENV_TERM) == true
            val supportsColor = env.supportsColor()

            val out = if (hasPty) CrlfOutputStream(rawOut) else rawOut
            val err = if (hasPty) CrlfOutputStream(rawErr) else rawErr

            val stdout = PrintWriter(OutputStreamWriter(out, Charsets.UTF_8), true)
            val stderr = PrintWriter(OutputStreamWriter(err, Charsets.UTF_8), true)

            if (restrictions != null && !restrictions.allowShell) {
                stderr.println("Shell access is restricted for this key")
                stderr.flush()
                exitCallback?.onExit(1)
                return
            }

            commandRunner = commandRunner.restrictedTo(restrictions?.scope)
            running.set(true)
            sessionTask = executor.submit {
                var exitCode = 0
                try {
                    runShellLoop(inStream, rawOut, stdout, stderr, hasPty, supportsColor)
                } catch (_: Exception) {
                    exitCode = 1
                } finally {
                    running.set(false)
                    stdout.flush()
                    stderr.flush()
                    exitCallback?.onExit(exitCode)
                }
            }
        }

        private fun runShellLoop(
            input: InputStream?,
            rawOut: OutputStream,
            stdout: PrintWriter,
            stderr: PrintWriter,
            hasPty: Boolean,
            supportsColor: Boolean
        ) {
            if (input == null) return
            var cwd = "/"
            val history = mutableListOf<String>()

            inputReaderTask = executor.submit {
                try {
                    while (running.get()) {
                        val b = input.read()
                        if (b == -1) {
                            inputQueue.offer(-1)
                            break
                        }
                        if (b == 3 && commandRunning.get()) {
                            val hook = cancelHook.getAndSet(null)
                            if (hook != null) {
                                if (hasPty) {
                                    rawOut.write("^C\r\n".toByteArray(Charsets.UTF_8))
                                    rawOut.flush()
                                }
                                hook.invoke()
                                continue
                            }
                        }
                        inputQueue.offer(b)
                    }
                } catch (_: Exception) {
                    inputQueue.offer(-1)
                }
            }

            val editor = ShellLineEditor(
                readByte = {
                    try {
                        inputQueue.take()
                    } catch (_: InterruptedException) {
                        -1
                    }
                },
                rawOut = rawOut,
                hasPty = hasPty,
                history = history
            )

            stdout.println("phonefs restricted shell (type 'help' for commands)")
            while (running.get()) {
                val line = editor.readLine(
                    prompt = "phonefs:$cwd$ ",
                    isRunning = { running.get() },
                    completer = { lineBeforeCursor ->
                        commandRunner.complete(lineBeforeCursor, cwd, isShell = true)
                    }
                ) ?: break

                commandRunning.set(true)
                val result = try {
                    commandRunner.execute(
                        rawLine = line,
                        cwd = cwd,
                        isShell = true,
                        stdout = stdout,
                        stderr = stderr,
                        rawStdout = rawOut,
                        supportsColor = supportsColor,
                        registerCancel = { hook -> cancelHook.set(hook) }
                    )
                } finally {
                    commandRunning.set(false)
                    cancelHook.set(null)
                }

                result.newCwd?.let { cwd = it }
                if (result.shouldExit) {
                    break
                }
            }
        }

        override fun destroy(channel: ChannelSession?) {
            running.set(false)
            cancelHook.getAndSet(null)?.invoke()
            inputQueue.offer(-1)
            inputReaderTask?.cancel(true)
            sessionTask?.cancel(true)
        }
    }

    internal class CrlfOutputStream(private val delegate: OutputStream) : OutputStream() {
        private var lastWasCr = false

        override fun write(b: Int) {
            val byteVal = b and 0xFF
            if (byteVal == '\n'.code && !lastWasCr) {
                delegate.write('\r'.code)
            }
            delegate.write(byteVal)
            lastWasCr = (byteVal == '\r'.code)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > b.size) {
                throw IndexOutOfBoundsException()
            }
            if (len == 0) return

            var chunkStart = off
            val end = off + len
            for (i in off until end) {
                val byteVal = b[i].toInt() and 0xFF
                if (byteVal == '\n'.code && !lastWasCr) {
                    if (i > chunkStart) {
                        delegate.write(b, chunkStart, i - chunkStart)
                    }
                    delegate.write('\r'.code)
                    chunkStart = i
                }
                lastWasCr = (byteVal == '\r'.code)
            }
            if (chunkStart < end) {
                delegate.write(b, chunkStart, end - chunkStart)
            }
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
