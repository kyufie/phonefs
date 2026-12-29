package com.kyufie.phonefs.ssh

import com.kyufie.phonefs.commands.CommandRunner
import com.kyufie.phonefs.commands.CompletionResult
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchableFileNode
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.Signal
import org.apache.sshd.server.SignalListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ShellLineEditorTest {

    private fun editorFor(
        inputBytes: ByteArray,
        hasPty: Boolean = true,
        history: MutableList<String> = mutableListOf()
    ): Triple<ShellLineEditor, ByteArrayOutputStream, MutableList<String>> {
        val input = ByteArrayInputStream(inputBytes)
        val out = ByteArrayOutputStream()
        val editor = ShellLineEditor(
            readByte = { input.read() },
            rawOut = out,
            hasPty = hasPty,
            history = history
        )
        return Triple(editor, out, history)
    }

    @Test
    fun `utf8 multi-byte input and backspace removes whole codepoint`() {
        // "café😀" followed by two backspaces -> "caf"
        val bytes = "café😀".toByteArray(Charsets.UTF_8) + byteArrayOf(127, 127, '\r'.code.toByte())
        val (editor, _, _) = editorFor(bytes)
        val line = editor.readLine("$ ")
        assertEquals("caf", line)
    }

    @Test
    fun `arrow keys left right home end delete edit mid-line`() {
        // Type "ac", Left, insert "b" -> "abc", Home, Delete -> "bc", End, insert "d" -> "bcd"
        val input = ByteArrayOutputStream().apply {
            write("ac".toByteArray())
            write("\u001B[D".toByteArray()) // Left
            write("b".toByteArray())
            write("\u001B[H".toByteArray()) // Home
            write("\u001B[3~".toByteArray()) // Delete
            write("\u001B[F".toByteArray()) // End
            write("d\r".toByteArray())
        }.toByteArray()

        val (editor, _, _) = editorFor(input)
        val line = editor.readLine("$ ")
        assertEquals("bcd", line)
    }

    @Test
    fun `unknown escape sequences do not leak into command buffer`() {
        val input = ("ls" + "\u001B[1;5C" + "\u001B[99~" + " /\r").toByteArray()
        val (editor, _, _) = editorFor(input)
        val line = editor.readLine("$ ")
        assertEquals("ls /", line)
    }

    @Test
    fun `up and down arrow keys navigate command history`() {
        val history = mutableListOf("ls /", "cat /battery/capacity")
        val input = ("\u001B[A\u001B[A\u001B[B\r").toByteArray() // Up, Up, Down -> "cat /battery/capacity"
        val (editor, _, _) = editorFor(input, history = history)
        val line = editor.readLine("$ ")
        assertEquals("cat /battery/capacity", line)
    }

    @Test
    fun `tab completion completes unique match and lists multiple matches on double tab`() {
        val completer: (String) -> CompletionResult = { before ->
            when (before) {
                "ca" -> CompletionResult(0, listOf("cat"))
                "ls /b" -> CompletionResult(3, listOf("/battery/", "/brightness/"))
                else -> CompletionResult(0, emptyList())
            }
        }

        // Single match adds trailing space
        val (editor1, _, _) = editorFor("ca\t\r".toByteArray())
        assertEquals("cat ", editor1.readLine("$ ", completer = completer))

        // Multiple matches: first Tab extends LCP ("/b"), second Tab prints candidates
        val (editor2, out2, _) = editorFor("ls /b\t\t\r".toByteArray())
        val line2 = editor2.readLine("$ ", completer = completer)
        assertEquals("ls /b", line2)
        assertTrue(out2.toString(Charsets.UTF_8.name()).contains("/battery/  /brightness/"))
    }

    @Test
    fun `tab completion does not append trailing space after equals sign`() {
        val completer: (String) -> CompletionResult = { before ->
            when (before) {
                "action /cam res" -> CompletionResult(12, listOf("resolution="))
                "action /cam resolution=" -> CompletionResult(23, listOf("1080p"))
                else -> CompletionResult(0, emptyList())
            }
        }

        val (editor, _, _) = editorFor("action /cam res\t\t\r".toByteArray())
        assertEquals("action /cam resolution=1080p ", editor.readLine("$ ", completer = completer))
    }

    @Test
    fun `ctrl-d on empty line returns null`() {
        val (editor, _, _) = editorFor(byteArrayOf(4))
        assertNull(editor.readLine("$ "))
    }

    @Test
    fun `crlf output stream normalizes bare lf without doubling existing crlf`() {
        val raw = ByteArrayOutputStream()
        val crlf = RestrictedShellFactory.CrlfOutputStream(raw)

        crlf.write("one\ntwo\r\nthree\n".toByteArray(Charsets.UTF_8))
        crlf.write('\r'.code)
        crlf.write('\n'.code)
        crlf.flush()

        assertEquals("one\r\ntwo\r\nthree\r\n\r\n", raw.toString(Charsets.UTF_8.name()))
    }

    @Test
    fun `ctrl-c interrupts blocking watch in shell mode without closing session`() {
        val watchStarted = CountDownLatch(1)
        val watchCancelled = CountDownLatch(1)
        val vfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/sensor", object : ReadableFileNode<Int>, WatchableFileNode<Int> {
                            override val doc = "Test sensor"
                            override val outputFormat = OutputFormats.Integer
                            override fun readValue(): Int = 1
                            override fun subscribe(emit: (Int) -> Unit): () -> Unit {
                                watchStarted.countDown()
                                return {
                                    watchCancelled.countDown()
                                }
                            }
                        })
                    }
                }
            )
        )

        val exec = Executors.newCachedThreadPool()
        val factory = RestrictedShellFactory(CommandRunner(vfs), exec)
        val cmd = factory.createShell(null)

        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut)
        val serverOut = ByteArrayOutputStream()
        val serverErr = ByteArrayOutputStream()
        val exited = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        cmd.setInputStream(serverIn)
        cmd.setOutputStream(serverOut)
        cmd.setErrorStream(serverErr)
        cmd.setExitCallback(ExitCallback { code, _, _ ->
            exitCode.set(code)
            exited.countDown()
        })

        val env = object : Environment {
            override fun getEnv(): Map<String, String> = mapOf(Environment.ENV_TERM to "xterm-256color")
            override fun getPtyModes() = emptyMap<org.apache.sshd.common.channel.PtyMode, Int>()
            override fun addSignalListener(listener: SignalListener?, vararg signal: Signal?) {}
            override fun addSignalListener(listener: SignalListener?, signals: MutableCollection<Signal>?) {}
            override fun removeSignalListener(listener: SignalListener?) {}
        }

        try {
            cmd.start(null, env)

            clientOut.write("watch /sensor\r".toByteArray())
            clientOut.flush()
            assertTrue("watch should start", watchStarted.await(3, TimeUnit.SECONDS))

            // Send Ctrl+C while watch is blocking
            clientOut.write(3)
            clientOut.flush()
            assertTrue("watch should be cancelled by Ctrl+C", watchCancelled.await(3, TimeUnit.SECONDS))

            // Shell should still be alive and accept exit
            clientOut.write("exit\r".toByteArray())
            clientOut.flush()
            assertTrue("shell should exit cleanly", exited.await(3, TimeUnit.SECONDS))
            assertEquals(0, exitCode.get())
        } finally {
            cmd.destroy(null)
            exec.shutdownNow()
        }
    }

    @Test
    fun `pty shell prints error message before next prompt`() {
        val vfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/events", object : WatchableFileNode<String> {
                            override val doc = "Watch-only events"
                            override val outputFormat = OutputFormats.Line()
                            override fun subscribe(emit: (String) -> Unit): () -> Unit = {}
                        })
                    }
                }
            )
        )

        val exec = Executors.newCachedThreadPool()
        val factory = RestrictedShellFactory(CommandRunner(vfs), exec)
        val cmd = factory.createShell(null)

        val clientOut = PipedOutputStream()
        val serverIn = PipedInputStream(clientOut)
        val serverOut = ByteArrayOutputStream()
        val serverErr = ByteArrayOutputStream()
        val exited = CountDownLatch(1)
        val exitCode = AtomicInteger(-1)

        cmd.setInputStream(serverIn)
        cmd.setOutputStream(serverOut)
        cmd.setErrorStream(serverErr)
        cmd.setExitCallback(ExitCallback { code, _, _ ->
            exitCode.set(code)
            exited.countDown()
        })

        val env = object : Environment {
            override fun getEnv(): Map<String, String> = mapOf(Environment.ENV_TERM to "xterm-256color")
            override fun getPtyModes() = emptyMap<org.apache.sshd.common.channel.PtyMode, Int>()
            override fun addSignalListener(listener: SignalListener?, vararg signal: Signal?) {}
            override fun addSignalListener(listener: SignalListener?, signals: MutableCollection<Signal>?) {}
            override fun removeSignalListener(listener: SignalListener?) {}
        }

        try {
            cmd.start(null, env)

            clientOut.write("cat /events\rexit\r".toByteArray())
            clientOut.flush()
            assertTrue("shell should exit cleanly", exited.await(3, TimeUnit.SECONDS))
            assertEquals(0, exitCode.get())

            val output = serverOut.toString(Charsets.UTF_8.name())
            assertTrue(
                "Expected error before next prompt in stdout, got: $output",
                output.contains("/events: Node does not support read\r\nphonefs:/$ ")
            )
            assertEquals("", serverErr.toString(Charsets.UTF_8.name()))
        } finally {
            cmd.destroy(null)
            exec.shutdownNow()
        }
    }
}
