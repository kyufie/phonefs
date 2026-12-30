package com.kyufie.phonefs.commands

import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchMode
import com.kyufie.phonefs.vfs.WatchStopReason
import com.kyufie.phonefs.vfs.WatchableFileNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter
import java.io.ByteArrayOutputStream

class CommandRunnerTest {

    private var brightness = "120"

    private val vfs = VirtualFileSystem(
        listOf(
            object : VfsDriver {
                override fun register(registry: VfsRegistry) {
                    registry.registerFile("/battery/capacity", object : ReadableFileNode<Int>, WatchableFileNode<Int> {
                        override val doc = "Battery capacity"
                        override val outputFormat = OutputFormats.Integer
                        override val watchMode = WatchMode.EVENT
                        override fun readValue(): Int = 90
                        override fun subscribe(emit: (Int) -> Unit): () -> Unit {
                            emit(89)
                            emit(88)
                            return {}
                        }
                    })
                    registry.registerFile("/screen/brightness", object : ReadableFileNode<String>, com.kyufie.phonefs.vfs.WritableFileNode<String> {
                        override val doc = "Screen brightness"
                        override val outputFormat = OutputFormats.Line()
                        override fun readValue(): String = brightness
                        override fun validateInput(content: String): String = content
                        override fun writeValue(value: String) { brightness = value }
                    })
                }
            }
        )
    )

    private val runner = CommandRunner(vfs)

    private fun runCmd(
        line: String,
        cwd: String = "/",
        isShell: Boolean = false,
        supportsColor: Boolean = false
    ): Triple<CommandResult, String, String> {
        val out = StringWriter()
        val err = StringWriter()
        val res = runner.execute(
            line,
            cwd,
            isShell,
            PrintWriter(out, true),
            PrintWriter(err, true),
            supportsColor = supportsColor
        )
        return Triple(res, out.toString(), err.toString())
    }

    @Test
    fun `exec ls cat watch help`() {
        val (lsRes, lsOut, _) = runCmd("ls /")
        assertEquals(0, lsRes.exitCode)
        assertEquals("battery/\nscreen/\n", lsOut)

        val (catRes, catOut, _) = runCmd("cat /battery/capacity")
        assertEquals(0, catRes.exitCode)
        assertEquals("90\n", catOut)

        val cancelOut = StringWriter()
        val cancelErr = StringWriter()
        val cancelReady = java.util.concurrent.CountDownLatch(1)
        var cancelWatch: (() -> Unit)? = null
        val watchFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            runner.execute(
                "watch /battery/capacity",
                "/",
                false,
                PrintWriter(cancelOut, true),
                PrintWriter(cancelErr, true),
                registerCancel = {
                    cancelWatch = it
                    cancelReady.countDown()
                }
            )
        }
        assertTrue(cancelReady.await(2, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(30)
        cancelWatch?.invoke()
        val watchRes = watchFuture.get(2, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(130, watchRes.exitCode)
        assertEquals("89\n88\n", cancelOut.toString())

        val (onceRes, onceOut, _) = runCmd("watch -1 /battery/capacity")
        assertEquals(0, onceRes.exitCode)
        assertEquals("89\n", onceOut)

        val (timeoutRes, timeoutOut, timeoutErr) = runCmd("watch -t 0.05 /battery/capacity")
        assertEquals(124, timeoutRes.exitCode)
        assertEquals("89\n88\n", timeoutOut)
        assertEquals("", timeoutErr)

        val (durationRes, durationOut, _) = runCmd("watch -d 0.05 /battery/capacity")
        assertEquals(0, durationRes.exitCode)
        assertEquals("89\n88\n", durationOut)

        val (badFlagRes, _, badFlagErr) = runCmd("watch --bogus /battery/capacity")
        assertEquals(2, badFlagRes.exitCode)
        assertTrue(badFlagErr.contains("Unknown option"))

        val (badTimeoutRes, _, badTimeoutErr) = runCmd("watch -t 0 /battery/capacity")
        assertEquals(2, badTimeoutRes.exitCode)
        assertTrue(badTimeoutErr.contains("Invalid -t value"))

        val (waitRes, _, waitErr) = runCmd("wait /battery/capacity")
        assertEquals(127, waitRes.exitCode)
        assertTrue(waitErr.contains("Unknown command: wait"))

        val (helpRes, helpOut, _) = runCmd("help")
        assertEquals(0, helpRes.exitCode)
        assertTrue(helpOut.contains("ls [path(s)]"))
        assertTrue(helpOut.contains("echo [args...]"))
        assertTrue(helpOut.contains("watch [opts] <path>"))
    }

    @Test
    fun `exec rejects shell-only commands and unknown commands`() {
        val (cdRes, _, cdErr) = runCmd("cd /battery", isShell = false)
        assertEquals(127, cdRes.exitCode)
        assertTrue(cdErr.contains("Unknown command"))

        val (clearRes, _, clearErr) = runCmd("clear", isShell = false)
        assertEquals(127, clearRes.exitCode)
        assertTrue(clearErr.contains("Unknown command"))

        val (missingRes, _, missingErr) = runCmd("cat /battery/missing", isShell = false)
        assertEquals(1, missingRes.exitCode)
        assertTrue(missingErr.contains("No such file or directory"))
    }

    @Test
    fun `shell cd exit and relative paths`() {
        val (cdRes, _, _) = runCmd("cd /battery", cwd = "/", isShell = true)
        assertEquals(0, cdRes.exitCode)
        assertEquals("/battery", cdRes.newCwd)

        val (catRes, catOut, _) = runCmd("cat capacity", cwd = "/battery", isShell = true)
        assertEquals(0, catRes.exitCode)
        assertEquals("90\n", catOut)

        val (cdRootRes, _, _) = runCmd("cd", cwd = "/battery", isShell = true)
        assertEquals("/", cdRootRes.newCwd)

        val (clearRes, clearOut, _) = runCmd("clear", cwd = "/battery", isShell = true)
        assertEquals(0, clearRes.exitCode)
        assertEquals("\u001b[H\u001b[2J", clearOut)

        val (exitRes, _, _) = runCmd("exit", cwd = "/", isShell = true)
        assertEquals(0, exitRes.exitCode)
        assertTrue(exitRes.shouldExit)
    }

    @Test
    fun `complete suggests commands and vfs paths`() {
        val cmdComp = runner.complete("c", cwd = "/", isShell = true)
        assertEquals(0, cmdComp.prefixStart)
        assertEquals(listOf("cat", "cd", "clear"), cmdComp.candidates)

        val rootDirComp = runner.complete("ls ", cwd = "/", isShell = true)
        assertEquals(3, rootDirComp.prefixStart)
        assertEquals(listOf("battery/", "screen/"), rootDirComp.candidates)

        val fileComp = runner.complete("cat /battery/cap", cwd = "/", isShell = true)
        assertEquals(4, fileComp.prefixStart)
        assertEquals(listOf("/battery/capacity"), fileComp.candidates)

        val relComp = runner.complete("cat cap", cwd = "/battery", isShell = true)
        assertEquals(4, relComp.prefixStart)
        assertEquals(listOf("capacity"), relComp.candidates)

        val writeComp = runner.complete("write /screen/br", cwd = "/", isShell = true)
        assertEquals(6, writeComp.prefixStart)
        assertEquals(listOf("/screen/brightness"), writeComp.candidates)
    }

    @Test
    fun `tokenize and parseCommand handle quotes and escaping`() {
        assertEquals(
            listOf("echo", "hello world", "foo bar", "a\\b", "say \"hi\""),
            CommandRunner.tokenize("""echo "hello world" foo\ bar 'a\b' "say \"hi\""""")
        )
        assertEquals(
            listOf("echo", "it's", "a>b", "c>d", "a>b", ">", ">>"),
            CommandRunner.tokenize("""echo 'it'\''s' a\>b "c>d" a>b > >>""")
        )
        assertEquals(
            listOf("echo", "line\\n", ""),
            CommandRunner.tokenize("""echo "line\n" """"")
        )

        val parsed = CommandRunner.parseCommand("""write "/screen/brightness" "128"""")
        assertEquals(listOf("write", "/screen/brightness", "128"), parsed.tokens)

        assertThrows(CommandParseException::class.java) {
            CommandRunner.parseCommand("""echo "unclosed""")
        }
        assertThrows(CommandParseException::class.java) {
            CommandRunner.parseCommand("echo 'unclosed")
        }
        assertThrows(CommandParseException::class.java) {
            CommandRunner.parseCommand("""echo trailing\""")
        }
        assertEquals(
            listOf("echo", "hi", ">"),
            CommandRunner.parseCommand("echo hi >").tokens
        )
        assertEquals(
            listOf("echo", "hi", ">>", "/screen/brightness"),
            CommandRunner.parseCommand("echo hi >> /screen/brightness").tokens
        )
    }

    @Test
    fun `write stores values and greater-than text is ordinary input`() {
        val (writeRes, writeOut, writeErr) = runCmd("write /screen/brightness 200")
        assertEquals(0, writeRes.exitCode)
        assertEquals("", writeOut)
        assertEquals("", writeErr)
        assertEquals(VfsOutput.Text("200\n"), vfs.read("/screen/brightness"))

        val (relWriteRes, _, relWriteErr) = runCmd("write brightness 75", cwd = "/screen", isShell = true)
        assertEquals(0, relWriteRes.exitCode)
        assertEquals("", relWriteErr)
        assertEquals(VfsOutput.Text("75\n"), vfs.read("/screen/brightness"))

        val (roRes, _, roErr) = runCmd("write /battery/capacity 50")
        assertEquals(1, roRes.exitCode)
        assertTrue(roErr.contains("does not support write"))

        assertEquals(127, runCmd("bogus hello").first.exitCode)
        val (plainTextRes, _, plainTextErr) = runCmd("write /screen/brightness 80 > /screen/brightness")
        assertEquals(0, plainTextRes.exitCode)
        assertEquals("", plainTextErr)
        assertEquals(VfsOutput.Text("80 > /screen/brightness\n"), vfs.read("/screen/brightness"))
    }

    @Test
    fun `binary cat and action stream raw bytes in shell and exec mode`() {
        val expected = byteArrayOf(0, 0xFF.toByte(), 0x42)
        var actionCalls = 0
        val binaryVfs = VirtualFileSystem(listOf(object : VfsDriver {
            override fun register(registry: VfsRegistry) {
                registry.registerFile("/blob", object : ReadableFileNode<ByteArray> {
                    override val doc = "Binary data"
                    override val outputFormat = OutputFormats.Binary
                    override fun readValue() = expected
                })
                registry.registerFile("/capture", object : ActionFileNode {
                    override val doc = "Binary action"
                    override val outputFormat = OutputFormats.Binary
                    override fun action(args: com.kyufie.phonefs.vfs.ActionArgs): ActionOutput {
                        actionCalls++
                        return ActionOutput.Binary(expected)
                    }
                })
            }
        }))
        val binaryRunner = CommandRunner(binaryVfs)
        val raw = ByteArrayOutputStream()
        val shellActionRaw = ByteArrayOutputStream()
        val shellAction = binaryRunner.execute("action /capture", "/", true,
            PrintWriter(StringWriter()), PrintWriter(StringWriter()), rawStdout = shellActionRaw)
        assertEquals(0, shellAction.exitCode)
        assertEquals(1, actionCalls)
        assertTrue(expected.contentEquals(shellActionRaw.toByteArray()))

        val actionRaw = ByteArrayOutputStream()
        val actionRes = binaryRunner.execute("action /capture", "/", false,
            PrintWriter(StringWriter()), PrintWriter(StringWriter()), rawStdout = actionRaw)
        assertEquals(0, actionRes.exitCode)
        assertEquals(2, actionCalls)
        assertTrue(expected.contentEquals(actionRaw.toByteArray()))

        val shellBlob = ByteArrayOutputStream()
        val shellCat = binaryRunner.execute("cat /blob", "/", true,
            PrintWriter(StringWriter()), PrintWriter(StringWriter()), rawStdout = shellBlob)
        assertEquals(0, shellCat.exitCode)
        assertTrue(expected.contentEquals(shellBlob.toByteArray()))

        val catRes = binaryRunner.execute("cat /blob", "/", false,
            PrintWriter(StringWriter()), PrintWriter(StringWriter()), rawStdout = raw)
        assertEquals(0, catRes.exitCode)
        assertTrue(expected.contentEquals(raw.toByteArray()))
    }

    @Test
    fun `action completion suggests unused named args and choice values`() {
        val actionVfs = VirtualFileSystem(listOf(object : VfsDriver {
            override fun register(registry: VfsRegistry) {
                registry.registerFile("/device/run", object : ActionFileNode {
                    override val doc = "Run a device action"
                    override val outputFormat = OutputFormats.Ok
                    override val actionArgs = listOf(
                        ActionArg("message", ArgType.Text(), required = true, doc = "Text"),
                        ActionArg("mode", ArgType.Choice(listOf("high", "low")), default = "low", doc = "Mode"),
                        ActionArg("enabled", ArgType.Bool, default = "false", doc = "Enabled")
                    )
                    override fun action(args: com.kyufie.phonefs.vfs.ActionArgs) = ActionOutput.Ok
                })
            }
        }))
        val actionRunner = CommandRunner(actionVfs)
        val stdout = StringWriter()
        val actionRes = actionRunner.execute("action /device/run hello", "/", false, PrintWriter(stdout), PrintWriter(StringWriter()))
        assertEquals(0, actionRes.exitCode)
        assertEquals("ok\n", stdout.toString())
        assertEquals(listOf("mode=", "enabled="), actionRunner.complete("action /device/run hello ", "/", false).candidates)
        assertEquals(listOf("high"), actionRunner.complete("action /device/run hello mode=h", "/", false).candidates)
        assertEquals(listOf("true", "false"), actionRunner.complete("action /device/run hello enabled=", "/", false).candidates)
    }

    @Test
    fun `commands handle unsupported nodes generically`() {
        val customVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/sensor/pressure/default/value",
                            object : ReadableFileNode<Double> {
                                override val doc: String = "Ambient air pressure (hPa)"
                                override val outputFormat = OutputFormats.DoubleDecimal
                                override fun isSupported(): Boolean = false
                                override fun readValue(): Double = 1013.25
                            }
                        )
                    }
                }
            )
        )
        val customRunner = CommandRunner(customVfs)
        assertEquals(
            listOf("/sensor/pressure/default/value"),
            customRunner.complete("cat /sensor/pressure/default/val", "/", false).candidates
        )

        fun exec(cmd: String): Triple<CommandResult, String, String> {
            val outWriter = java.io.StringWriter()
            val errWriter = java.io.StringWriter()
            val res = customRunner.execute(
                cmd,
                "/",
                isShell = false,
                stdout = java.io.PrintWriter(outWriter),
                stderr = java.io.PrintWriter(errWriter)
            )
            return Triple(res, outWriter.toString(), errWriter.toString())
        }

        val (lsRes, lsOut, _) = exec("ls /sensor/pressure/default")
        assertEquals(0, lsRes.exitCode)
        assertEquals("README\nvalue\n", lsOut)

        val (catRes, catOut, catErr) = exec("cat /sensor/pressure/default/value")
        assertEquals(1, catRes.exitCode)
        assertEquals("", catOut)
        assertTrue(catErr.contains("not supported"))

        val (watchRes, _, watchErr) = exec("watch /sensor/pressure/default/value")
        assertEquals(1, watchRes.exitCode)
        assertTrue(watchErr.contains("not supported"))
    }

    @Test
    fun `commands return exit code 1 and structured stderr on permission denied`() {
        val perm = com.kyufie.phonefs.vfs.VfsPermission("write_settings", "Modify system settings")
        var granted = false
        val gatedVfs = VirtualFileSystem(
            drivers = listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/screen/brightness",
                            object : ReadableFileNode<Int>, com.kyufie.phonefs.vfs.WritableFileNode<Int> {
                                override val doc = "Screen brightness"
                                override val outputFormat = OutputFormats.Integer
                                private var value = 128

                                override fun requiredPermissions(
                                    op: com.kyufie.phonefs.vfs.VfsOperation
                                ): Set<com.kyufie.phonefs.vfs.VfsPermission> {
                                    return if (op == com.kyufie.phonefs.vfs.VfsOperation.WRITE) {
                                        setOf(perm)
                                    } else {
                                        emptySet()
                                    }
                                }

                                override fun readValue(): Int = value

                                override fun validateInput(content: String): Int = content.trim().toInt()
                                override fun writeValue(value: Int) { this.value = value }
                            }
                        )
                    }
                }
            ),
            permissionChecker = { granted }
        )
        val runner = CommandRunner(gatedVfs)

        fun exec(cmd: String): Triple<CommandResult, String, String> {
            val outWriter = java.io.StringWriter()
            val errWriter = java.io.StringWriter()
            val res = runner.execute(
                cmd,
                "/",
                isShell = false,
                stdout = java.io.PrintWriter(outWriter),
                stderr = java.io.PrintWriter(errWriter)
            )
            return Triple(res, outWriter.toString(), errWriter.toString())
        }

        // Read succeeds without write permission
        val (catRes, catOut, catErr) = exec("cat /screen/brightness")
        assertEquals(0, catRes.exitCode)
        assertEquals("128\n", catOut)
        assertEquals("", catErr)

        // Write fails with exit code 1 and structured stderr
        val (writeRes, _, writeErr) = exec("write /screen/brightness 200")
        assertEquals(1, writeRes.exitCode)
        assertTrue(writeErr.contains("/screen/brightness: Permission denied: write:"))
        assertTrue(writeErr.contains("write_settings (Modify system settings)"))

        // Once granted, write succeeds
        granted = true
        val (okRes, _, okErr) = exec("write /screen/brightness 200")
        assertEquals(0, okRes.exitCode)
        assertEquals("", okErr)
    }

    @Test
    fun `ls colors directories when supportsColor is true`() {
        val (dirRes, dirOut, _) = runCmd("ls /", supportsColor = true)
        assertEquals(0, dirRes.exitCode)
        assertEquals("\u001b[1;34mbattery\u001b[0m/\n\u001b[1;34mscreen\u001b[0m/\n", dirOut)

        val (fileRes, fileOut, _) = runCmd("ls /battery", supportsColor = true)
        assertEquals(0, fileRes.exitCode)
        assertEquals("README\ncapacity\n", fileOut)
    }

    @Test
    fun `globbing expands cat and ls patterns and enforces zsh no-match`() {
        val treeVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/battery/capacity", object : ReadableFileNode<Int> {
                            override val doc = "Battery capacity"
                            override val outputFormat = OutputFormats.Integer
                            override fun readValue(): Int = 90
                        })
                        registry.registerFile("/battery/status", object : ReadableFileNode<String> {
                            override val doc = "Battery status"
                            override val outputFormat = OutputFormats.Line()
                            override fun readValue(): String = "charging"
                        })
                        registry.registerFile("/sensor/accel/present", object : ReadableFileNode<Boolean> {
                            override val doc = "Accelerometer present"
                            override val outputFormat = OutputFormats.Bool
                            override fun readValue(): Boolean = true
                        })
                        registry.registerFile("/sensor/light/present", object : ReadableFileNode<Boolean> {
                            override val doc = "Light sensor present"
                            override val outputFormat = OutputFormats.Bool
                            override fun readValue(): Boolean = false
                        })
                        registry.registerFile("/tile/1/label", object : ReadableFileNode<String>, com.kyufie.phonefs.vfs.WritableFileNode<String> {
                            override val doc = "Tile 1 label"
                            override val outputFormat = OutputFormats.Line()
                            private var label = "one"
                            override fun readValue(): String = label
                            override fun validateInput(content: String): String = content
                            override fun writeValue(value: String) { label = value }
                        })
                        registry.registerFile("/tile/2/label", object : ReadableFileNode<String>, com.kyufie.phonefs.vfs.WritableFileNode<String> {
                            override val doc = "Tile 2 label"
                            override val outputFormat = OutputFormats.Line()
                            private var label = "two"
                            override fun readValue(): String = label
                            override fun validateInput(content: String): String = content
                            override fun writeValue(value: String) { label = value }
                        })
                        registry.registerFile("/tile/3/label", object : ReadableFileNode<String> {
                            override val doc = "Tile 3 label"
                            override val outputFormat = OutputFormats.Line()
                            override fun readValue(): String = "three"
                        })
                    }
                }
            )
        )
        val r = CommandRunner(treeVfs)

        fun exec(cmd: String, cwd: String = "/", isShell: Boolean = false): Triple<CommandResult, String, String> {
            val out = StringWriter()
            val err = StringWriter()
            val res = r.execute(cmd, cwd, isShell, PrintWriter(out, true), PrintWriter(err, true))
            return Triple(res, out.toString(), err.toString())
        }

        // * matches README too (POSIX-consistent); [a-z]* skips uppercase README
        val (catAllRes, catAllOut, _) = exec("cat /battery/*")
        assertEquals(0, catAllRes.exitCode)
        assertTrue(catAllOut.contains("Capabilities:"))
        assertTrue(catAllOut.contains("90\ncharging\n"))

        val (catLowerRes, catLowerOut, _) = exec("cat /battery/[a-z]*")
        assertEquals(0, catLowerRes.exitCode)
        assertEquals("90\ncharging\n", catLowerOut)

        // Multi-segment, ?, and character classes
        val (sensorRes, sensorOut, _) = exec("cat /sensor/*/present")
        assertEquals(0, sensorRes.exitCode)
        assertEquals("true\nfalse\n", sensorOut)

        val (tileClassRes, tileClassOut, _) = exec("cat /tile/[1-2]/label")
        assertEquals(0, tileClassRes.exitCode)
        assertEquals("one\ntwo\n", tileClassOut)

        val (tileNegRes, tileNegOut, _) = exec("cat /tile/[!12]/label")
        assertEquals(0, tileNegRes.exitCode)
        assertEquals("three\n", tileNegOut)

        val (qRes, qOut, _) = exec("cat /tile/?/label")
        assertEquals(0, qRes.exitCode)
        assertEquals("one\ntwo\nthree\n", qOut)

        // Relative glob from cwd and parent traversal
        val (relRes, relOut, _) = exec("cat [a-z]*", cwd = "/battery", isShell = true)
        assertEquals(0, relRes.exitCode)
        assertEquals("90\ncharging\n", relOut)

        val (dotDotRes, dotDotOut, _) = exec("cat ../tile/1/l*", cwd = "/battery", isShell = true)
        assertEquals(0, dotDotRes.exitCode)
        assertEquals("one\n", dotDotOut)

        // Single-segment only: * does not cross '/'
        val (singleSegRes, _, singleSegErr) = exec("cat /sensor/*present")
        assertEquals(1, singleSegRes.exitCode)
        assertTrue(singleSegErr.contains("No matches found: /sensor/*present"))

        // Zsh failglob aborts before running command
        val (noMatchRes, noMatchOut, noMatchErr) = exec("cat /battery/capacity /battery/nope*")
        assertEquals(1, noMatchRes.exitCode)
        assertEquals("", noMatchOut)
        assertTrue(noMatchErr.contains("No matches found: /battery/nope*"))

        // ls supports single file, globbed files, trailing '/' dirs, and multi-target headers
        val (lsFileRes, lsFileOut, _) = exec("ls /battery/capacity")
        assertEquals(0, lsFileRes.exitCode)
        assertEquals("/battery/capacity\n", lsFileOut)

        val (lsGlobFilesRes, lsGlobFilesOut, _) = exec("ls /battery/[a-z]*")
        assertEquals(0, lsGlobFilesRes.exitCode)
        assertEquals("/battery/capacity\n/battery/status\n", lsGlobFilesOut)

        val (lsDirsRes, lsDirsOut, _) = exec("ls /sensor/*/")
        assertEquals(0, lsDirsRes.exitCode)
        assertEquals("/sensor/accel/:\nREADME\npresent\n\n/sensor/light/:\nREADME\npresent\n", lsDirsOut)

        // Tab-completion for ls supports multiple args
        assertEquals(
            listOf("/tile/1/", "/tile/2/", "/tile/3/"),
            r.complete("ls /battery /tile/", "/", isShell = true).candidates
        )
    }

    @Test
    fun `quoting suppresses globbing and write or action values are never globbed`() {
        var lastActionArg = ""
        val customVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/screen/brightness", object : ReadableFileNode<String>, com.kyufie.phonefs.vfs.WritableFileNode<String> {
                            override val doc = "Brightness"
                            override val outputFormat = OutputFormats.Line()
                            private var v = "50"
                            override fun readValue(): String = v
                            override fun validateInput(content: String): String = content
                            override fun writeValue(value: String) { v = value }
                        })
                        registry.registerFile("/screen/auto", object : ReadableFileNode<String> {
                            override val doc = "Auto brightness"
                            override val outputFormat = OutputFormats.Line()
                            override fun readValue(): String = "false"
                        })
                        registry.registerFile("/device/notify", object : ActionFileNode {
                            override val doc = "Send notification"
                            override val outputFormat = OutputFormats.Ok
                            override val actionArgs = listOf(ActionArg("text", ArgType.Text(), required = true, doc = "Text"))
                            override fun action(args: com.kyufie.phonefs.vfs.ActionArgs): ActionOutput {
                                lastActionArg = args.string("text")
                                return ActionOutput.Ok
                            }
                        })
                    }
                }
            )
        )
        val r = CommandRunner(customVfs)

        fun exec(cmd: String, cwd: String = "/", isShell: Boolean = false): Triple<CommandResult, String, String> {
            val out = StringWriter()
            val err = StringWriter()
            val res = r.execute(cmd, cwd, isShell, PrintWriter(out, true), PrintWriter(err, true))
            return Triple(res, out.toString(), err.toString())
        }

        // Quoted/escaped globs stay literal (fail with NotFoundException rather than expanding)
        for (literalCmd in listOf("""cat "/screen/*"""", """cat '/screen/*'""", """cat /screen/\*""")) {
            val (res, _, err) = exec(literalCmd)
            assertEquals(1, res.exitCode)
            assertTrue(err.contains("/screen/*: No such file or directory"))
        }

        // Mixed quoted prefix + unquoted glob expands
        val (mixedRes, mixedOut, _) = exec("""cat "/screen/"[a-z]*""")
        assertEquals(0, mixedRes.exitCode)
        assertEquals("false\n50\n", mixedOut)

        // Single-target commands expand unique glob
        val (cdOk, _, _) = exec("cd /scr*", isShell = true)
        assertEquals(0, cdOk.exitCode)
        assertEquals("/screen", cdOk.newCwd)

        val (writeOk, _, _) = exec("write /screen/bright* *")
        assertEquals(0, writeOk.exitCode)
        assertEquals(VfsOutput.Text("*\n"), customVfs.read("/screen/brightness"))

        val (actionOk, actionOut, _) = exec("action /device/not* hello*")
        assertEquals(0, actionOk.exitCode)
        assertEquals("ok\n", actionOut)
        assertEquals("hello*", lastActionArg)

        // Ambiguous globs fail on single-target commands
        val (ambigWrite, _, ambigWriteErr) = exec("write /screen/[a-z]* 10")
        assertEquals(1, ambigWrite.exitCode)
        assertTrue(ambigWriteErr.contains("Ambiguous match"))

        val (ambigWatch, _, ambigWatchErr) = exec("watch -1 /screen/[a-z]*")
        assertEquals(1, ambigWatch.exitCode)
        assertTrue(ambigWatchErr.contains("Ambiguous match"))
    }

    @Test
    fun `globbing respects access scope visibility`() {
        val scopedVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/battery/capacity", object : ReadableFileNode<Int> {
                            override val doc = "Capacity"
                            override val outputFormat = OutputFormats.Integer
                            override fun readValue(): Int = 80
                        })
                        registry.registerFile("/battery/voltage", object : ReadableFileNode<Int> {
                            override val doc = "Voltage"
                            override val outputFormat = OutputFormats.Integer
                            override fun readValue(): Int = 4100
                        })
                        registry.registerFile("/screen/brightness", object : ReadableFileNode<Int> {
                            override val doc = "Brightness"
                            override val outputFormat = OutputFormats.Integer
                            override fun readValue(): Int = 100
                        })
                    }
                }
            )
        )
        val scope = com.kyufie.phonefs.vfs.AccessScope.parse("r:/battery/capacity")
        val scopedRunner = CommandRunner(scopedVfs).restrictedTo(scope)

        val out = StringWriter()
        val err = StringWriter()
        val res = scopedRunner.execute("cat /battery/[a-z]*", "/", false, PrintWriter(out, true), PrintWriter(err, true))
        assertEquals(0, res.exitCode)
        assertEquals("80\n", out.toString())
        assertEquals("", err.toString())

        val hiddenOut = StringWriter()
        val hiddenErr = StringWriter()
        val hiddenRes = scopedRunner.execute("cat /screen/*", "/", false, PrintWriter(hiddenOut, true), PrintWriter(hiddenErr, true))
        assertEquals(1, hiddenRes.exitCode)
        assertTrue(hiddenErr.toString().contains("No matches found: /screen/*"))
    }

    @Test
    fun `echo prints literal and glob-expanded args in shell and exec modes`() {
        val (emptyRes, emptyOut, emptyErr) = runCmd("echo")
        assertEquals(0, emptyRes.exitCode)
        assertEquals("\n", emptyOut)
        assertEquals("", emptyErr)

        // Flag-free: -n and -1 print literally
        val (flagRes, flagOut, _) = runCmd("echo -n -1 hello", isShell = true)
        assertEquals(0, flagRes.exitCode)
        assertEquals("-n -1 hello\n", flagOut)

        // Glob expansion in exec and shell modes
        val (globRes, globOut, _) = runCmd("echo /battery/[a-z]*")
        assertEquals(0, globRes.exitCode)
        assertEquals("/battery/capacity\n", globOut)

        val (relRes, relOut, _) = runCmd("echo *", cwd = "/battery", isShell = true)
        assertEquals(0, relRes.exitCode)
        assertEquals("README capacity\n", relOut)

        // Quoted/escaped globs stay literal
        val (quotedRes, quotedOut, _) = runCmd("""echo '/battery/*' "/battery/*" /battery/\*""")
        assertEquals(0, quotedRes.exitCode)
        assertEquals("/battery/* /battery/* /battery/*\n", quotedOut)

        // Unmatched glob fails zsh-style before printing anything
        val (noMatchRes, noMatchOut, noMatchErr) = runCmd("echo /battery/capacity /battery/nope*")
        assertEquals(1, noMatchRes.exitCode)
        assertEquals("", noMatchOut)
        assertTrue(noMatchErr.contains("No matches found: /battery/nope*"))

        // Command & multi-arg path completion for echo
        assertEquals(listOf("echo"), runner.complete("ec", cwd = "/", isShell = false).candidates)
        assertEquals(
            listOf("/battery/capacity"),
            runner.complete("echo /screen /battery/cap", cwd = "/", isShell = true).candidates
        )
    }

    @Test
    fun `semicolon executes multiple statements sequentially in shell and exec modes`() {
        // Basic chaining with and without surrounding whitespace in both modes
        for (isShell in listOf(false, true)) {
            val (res, out, err) = runCmd("echo first; echo second;echo third", isShell = isShell)
            assertEquals(0, res.exitCode)
            assertEquals("first\nsecond\nthird\n", out)
            assertEquals("", err)
        }

        // Write followed by read in exec mode
        val (writeReadRes, writeReadOut, writeReadErr) = runCmd(
            "write /screen/brightness 180; cat /screen/brightness",
            isShell = false
        )
        assertEquals(0, writeReadRes.exitCode)
        assertEquals("180\n", writeReadOut)
        assertEquals("", writeReadErr)

        // Trailing semicolon is valid in POSIX
        val (trailingRes, trailingOut, trailingErr) = runCmd("echo hello; ", isShell = true)
        assertEquals(0, trailingRes.exitCode)
        assertEquals("hello\n", trailingOut)
        assertEquals("", trailingErr)

        // Quoted and escaped semicolons remain literal arguments
        val (quotedRes, quotedOut, quotedErr) = runCmd(
            """echo 'a;b' "c;d" e\;f; write /screen/brightness "1;2"""",
            isShell = false
        )
        assertEquals(0, quotedRes.exitCode)
        assertEquals("a;b c;d e;f\n", quotedOut)
        assertEquals("", quotedErr)
        assertEquals(VfsOutput.Text("1;2\n"), vfs.read("/screen/brightness"))
    }

    @Test
    fun `semicolon enforces POSIX syntax errors on empty statements`() {
        for (bad in listOf(";", " ; ", "; echo hi", "echo hi;; echo bye", "echo hi; ; echo bye")) {
            val (res, out, err) = runCmd(bad, isShell = true)
            assertEquals("Expected exit code 2 for: $bad", 2, res.exitCode)
            assertEquals("Expected empty stdout for: $bad", "", out)
            assertTrue("Expected syntax error in stderr for: $bad", err.contains("Syntax error"))
        }
    }

    @Test
    fun `semicolon propagates cd, continues after errors, and short-circuits on exit or cancel`() {
        // cd affects subsequent statements in the same line
        val (cdCatRes, cdCatOut, cdCatErr) = runCmd("cd /battery; cat capacity", isShell = true)
        assertEquals(0, cdCatRes.exitCode)
        assertEquals("/battery", cdCatRes.newCwd)
        assertEquals("90\n", cdCatOut)
        assertEquals("", cdCatErr)

        // cd update is preserved even if a later statement fails
        val (cdFailRes, _, cdFailErr) = runCmd("cd /battery; cat missing", isShell = true)
        assertEquals(1, cdFailRes.exitCode)
        assertEquals("/battery", cdFailRes.newCwd)
        assertTrue(cdFailErr.contains("No such file or directory"))

        // Non-zero exit code continues and returns the last statement's exit code
        val (contOkRes, contOkOut, contOkErr) = runCmd("cat /battery/missing; echo after")
        assertEquals(0, contOkRes.exitCode)
        assertEquals("after\n", contOkOut)
        assertTrue(contOkErr.contains("No such file or directory"))

        val (contFailRes, contFailOut, _) = runCmd("echo ok; cat /battery/missing")
        assertEquals(1, contFailRes.exitCode)
        assertEquals("ok\n", contFailOut)

        // exit stops remaining statements immediately
        val (exitRes, exitOut, _) = runCmd("echo before; exit; echo after", isShell = true)
        assertEquals(0, exitRes.exitCode)
        assertTrue(exitRes.shouldExit)
        assertEquals("before\n", exitOut)

        // Cancellation stops remaining statements immediately
        val cancelOut = StringWriter()
        val cancelErr = StringWriter()
        val cancelReady = java.util.concurrent.CountDownLatch(1)
        var cancelWatch: (() -> Unit)? = null
        val watchFuture = java.util.concurrent.CompletableFuture.supplyAsync {
            runner.execute(
                "watch /battery/capacity; echo after",
                "/",
                true,
                PrintWriter(cancelOut, true),
                PrintWriter(cancelErr, true),
                registerCancel = {
                    cancelWatch = it
                    cancelReady.countDown()
                }
            )
        }
        assertTrue(cancelReady.await(2, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(30)
        cancelWatch?.invoke()
        val watchRes = watchFuture.get(2, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(130, watchRes.exitCode)
        assertEquals("89\n88\n", cancelOut.toString())
    }

    @Test
    fun `complete resets context at unquoted semicolons`() {
        val actionVfs = VirtualFileSystem(listOf(object : VfsDriver {
            override fun register(registry: VfsRegistry) {
                registry.registerFile("/battery/capacity", object : ReadableFileNode<Int> {
                    override val doc = "Capacity"
                    override val outputFormat = OutputFormats.Integer
                    override fun readValue() = 90
                })
                registry.registerFile("/device/run", object : ActionFileNode {
                    override val doc = "Run action"
                    override val outputFormat = OutputFormats.Ok
                    override val actionArgs = listOf(
                        ActionArg("message", ArgType.Text(), required = true, doc = "Text"),
                        ActionArg("mode", ArgType.Choice(listOf("high", "low")), default = "low", doc = "Mode")
                    )
                    override fun action(args: com.kyufie.phonefs.vfs.ActionArgs) = ActionOutput.Ok
                })
            }
        }))
        val r = CommandRunner(actionVfs)

        val afterSpace = r.complete("ls; c", cwd = "/", isShell = true)
        assertEquals(4, afterSpace.prefixStart)
        assertEquals(listOf("cat", "cd", "clear"), afterSpace.candidates)

        val rightAfterSemi = r.complete("ls;", cwd = "/", isShell = true)
        assertEquals(3, rightAfterSemi.prefixStart)
        assertTrue(rightAfterSemi.candidates.containsAll(listOf("cat", "cd", "ls", "write")))

        val argAfterSemi = r.complete("cd /battery; cat /battery/cap", cwd = "/", isShell = true)
        assertEquals(17, argAfterSemi.prefixStart)
        assertEquals(listOf("/battery/capacity"), argAfterSemi.candidates)

        val actionAfterSemi = r.complete("ls; action /device/run hello mode=h", cwd = "/", isShell = true)
        assertEquals(listOf("high"), actionAfterSemi.candidates)

        val quotedSemi = r.complete("echo 'a;b' /bat", cwd = "/", isShell = true)
        assertEquals(11, quotedSemi.prefixStart)
        assertEquals(listOf("/battery/"), quotedSemi.candidates)
    }
}
