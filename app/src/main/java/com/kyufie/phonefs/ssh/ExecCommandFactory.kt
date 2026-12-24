package com.kyufie.phonefs.ssh

import com.kyufie.phonefs.commands.CommandRunner
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicReference

class ExecCommandFactory(
    private val commandRunner: CommandRunner,
    private val executor: ExecutorService
) : CommandFactory {

    override fun createCommand(channel: ChannelSession?, command: String?): Command {
        return ExecCommand(command ?: "", commandRunner, executor)
    }

    private class ExecCommand(
        private val rawCommand: String,
        private val commandRunner: CommandRunner,
        private val executor: ExecutorService
    ) : Command {

        private var outStream: OutputStream? = null
        private var errStream: OutputStream? = null
        private var exitCallback: ExitCallback? = null
        private val cancelHook = AtomicReference<(() -> Unit)?>(null)
        private var runningTask: Future<*>? = null

        override fun setInputStream(inStream: InputStream?) = Unit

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
            val effectiveCommand = restrictions?.forcedCommand ?: rawCommand

            val stdout = PrintWriter(OutputStreamWriter(outStream ?: NullOutputStream, Charsets.UTF_8), true)
            val stderr = PrintWriter(OutputStreamWriter(errStream ?: NullOutputStream, Charsets.UTF_8), true)

            if (restrictions != null && !restrictions.allowExec) {
                stderr.println("Exec is restricted for this key")
                stderr.flush()
                exitCallback?.onExit(1)
                return
            }

            val supportsColor = env.supportsColor()

            val runner = commandRunner.restrictedTo(restrictions?.scope)
            runningTask = executor.submit {
                val result = runner.execute(
                    rawLine = effectiveCommand,
                    cwd = "/",
                    isShell = false,
                    stdout = stdout,
                    stderr = stderr,
                    rawStdout = outStream ?: NullOutputStream,
                    supportsColor = supportsColor,
                    registerCancel = { hook -> cancelHook.set(hook) }
                )
                stdout.flush()
                stderr.flush()
                exitCallback?.onExit(result.exitCode)
            }
        }

        override fun destroy(channel: ChannelSession?) {
            cancelHook.getAndSet(null)?.invoke()
            runningTask?.cancel(true)
        }
    }
}

internal fun Environment?.supportsColor(): Boolean {
    val term = this?.env?.get(Environment.ENV_TERM) ?: return false
    return term.isNotBlank() && term != "dumb"
}

/** API 24-compatible no-op [OutputStream] replacement for `OutputStream.nullOutputStream()` (API 33+). */
internal object NullOutputStream : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}
