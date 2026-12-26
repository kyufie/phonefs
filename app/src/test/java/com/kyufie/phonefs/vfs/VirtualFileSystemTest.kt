package com.kyufie.phonefs.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.CancellationException

class VirtualFileSystemTest {

    @Test
    fun `wraps unexpected provider exceptions with path and preserves cancellation`() {
        val providerFailure = IllegalStateException("device state changed")
        val cancellation = CancellationException("watch cancelled")
        val interruption = InterruptedException("provider interrupted")
        val vfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/failure", object : FileNode {
                            override val doc = "Fails while reading"
                            override fun read(): String = throw providerFailure
                        })
                        registry.registerFile("/cancel", object : FileNode {
                            override val doc = "Cancels while reading"
                            override fun read(): String = throw cancellation
                        })
                        registry.registerFile("/interrupt", object : FileNode {
                            override val doc = "Interrupts while reading"
                            override fun read(): String = throw interruption
                        })
                    }
                }
            )
        )

        val wrapped = assertThrows(ProviderException.FailureException::class.java) {
            vfs.read("/failure")
        }
        assertEquals("/failure: device state changed", wrapped.message)
        assertSame(providerFailure, wrapped.cause)
        assertSame(cancellation, assertThrows(CancellationException::class.java) { vfs.read("/cancel") })
        assertSame(interruption, assertThrows(InterruptedException::class.java) { vfs.read("/interrupt") })
    }

    private class FakeFileNode(
        private var value: String,
        private val watchValue: String? = null,
        private val writable: Boolean = false,
        override val doc: String = "Test file node",
        private val supported: () -> Boolean = { true }
    ) : WritableFileNode<String> {
        override val capabilities: Set<VfsOperation> = buildSet {
            add(VfsOperation.READ)
            if (writable) add(VfsOperation.WRITE)
            if (watchValue != null) add(VfsOperation.WATCH)
        }

        override fun isSupported(): Boolean = supported()

        override fun read(): String = value

        override fun validateInput(content: String): String = content

        override fun writeValue(value: String) {
            if (!writable) {
                throw UnsupportedOperationException("Write is not supported")
            }
            this.value = value
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val v = watchValue ?: return super.subscribe(emit)
            emit(v)
            return {}
        }
    }

    private val vfs = VirtualFileSystem(
        listOf(
            object : VfsDriver {
                override fun register(registry: VfsRegistry) {
                    registry.registerFile("/battery/capacity", FakeFileNode("85\n", "84\n"))
                }
            },
            object : VfsDriver {
                override fun register(registry: VfsRegistry) {
                    val light0 = DirectoryNode().apply {
                        put("value", FakeFileNode("120.0\n", "125.0\n"))
                        put("name", StaticFileNode("Light Sensor\n", doc = "Light sensor name"))
                    }
                    registry.registerDirectory("/sensors/light/0", light0)
                    registry.registerDirectory("/sensors/light/default", light0)
                }
            },
            object : VfsDriver {
                override fun register(registry: VfsRegistry) {
                    val accel0 = DirectoryNode().apply {
                        put("value", FakeFileNode("0.0 9.8 0.0\n"))
                    }
                    registry.registerDirectory("/sensors/accelerometer/0", accel0)
                    registry.registerDirectory("/sensors/accelerometer/default", accel0)
                }
            }
        )
    )

    @Test
    fun `normalize and resolve paths`() {
        assertEquals("/", vfs.resolvePath("/", "/"))
        assertEquals("/battery", vfs.resolvePath("battery", "/"))
        assertEquals("/battery/capacity", vfs.resolvePath("./capacity", "/battery"))
        assertEquals("/", vfs.resolvePath("..", "/battery"))
        assertEquals("/sensors/light/default/value", vfs.resolvePath("../sensors/light/default/value", "/battery"))
        assertEquals("/", vfs.resolvePath("../../..", "/battery"))
    }

    @Test
    fun `list root and shared subdirectories`() {
        val rootEntries = vfs.list("/")
        assertEquals(listOf("battery", "sensors"), rootEntries.map { it.name })
        assertEquals(listOf("README", "capacity"), vfs.list("/battery").map { it.name })
        assertEquals(listOf("accelerometer", "light"), vfs.list("/sensors").map { it.name })
        assertEquals(listOf("0", "default"), vfs.list("/sensors/light").map { it.name })
        assertEquals(listOf("README", "name", "value"), vfs.list("light/default", "/sensors").map { it.name })
    }

    @Test
    fun `read nodeType and watch nodes including default alias`() {
        assertEquals("85\n", vfs.read("/battery/capacity"))
        assertEquals("120.0\n", vfs.read("light/0/value", "/sensors"))
        assertEquals("120.0\n", vfs.read("/sensors/light/default/value"))
        assertEquals("Light Sensor\n", vfs.read("/sensors/light/default/name"))
        val watchedValues = mutableListOf<String>()
        assertEquals(
            WatchStopReason.COMPLETED,
            vfs.watch("/sensors/light/default/value", once = true, onValue = { watchedValues.add(it) }) {}
        )
        assertEquals(listOf("125.0\n"), watchedValues)

        assertEquals(NodeType.FILE, vfs.nodeType("/battery/capacity"))
        assertEquals(NodeType.DIRECTORY, vfs.nodeType("/sensors/light/default"))
    }

    @Test
    fun `missing and invalid paths throw VfsException`() {
        assertThrows(VfsException.NotFoundException::class.java) {
            vfs.read("/unknown/node")
        }
        assertThrows(VfsException.IsADirectoryException::class.java) {
            vfs.read("/battery")
        }
        assertThrows(VfsException.NotADirectoryException::class.java) {
            vfs.list("/battery/capacity")
        }
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            vfs.watch("/sensors/light/default/name", onValue = {}) {}
        }
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            vfs.watch("/sensors", onValue = {}) {}
        }
    }

    @Test
    fun `generates README only in directories containing file nodes`() {
        val documentedVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/battery/capacity",
                            FakeFileNode("85\n", doc = "Remaining capacity (%)")
                        )
                        registry.registerFile("/sub/nested/node", FakeFileNode("ok\n", doc = "Nested node"))
                    }
                }
            )
        )

        val batteryReadme = documentedVfs.read("/battery/README")
        assertEquals(true, batteryReadme.startsWith("Capabilities: r = read, w = write, o = watch, x = action\n\n"))
        assertEquals(true, batteryReadme.contains("capacity  r---  Remaining capacity (%)"))

        assertThrows(VfsException.NotFoundException::class.java) {
            documentedVfs.read("/README")
        }
        assertThrows(VfsException.NotFoundException::class.java) {
            documentedVfs.read("/sub/README")
        }
    }

    @Test
    fun `aligns descriptions in generated README`() {
        val vfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/hardware", FakeFileNode("ok\n", doc = "Hardware info"))
                        registry.registerFile(
                            "/status",
                            FakeFileNode("ok\n", watchValue = "changed\n", doc = "System status")
                        )
                        registry.registerFile(
                            "/a",
                            FakeFileNode("1\n", writable = true, watchValue = "2\n", doc = "Short key")
                        )
                    }
                }
            )
        )

        val rootReadme = vfs.read("/README")
        val lines = rootReadme.lines()
        assertEquals(true, "Capabilities: r = read, w = write, o = watch, x = action" in lines)
        val aLine = lines.first { it.startsWith("a ") }
        val statusLine = lines.first { it.startsWith("status ") }
        val hardwareLine = lines.first { it.startsWith("hardware ") }

        // Longest label is "hardware" (8 chars) + 2 spaces + 4-char mode + 2 spaces = description starts at index 16
        assertEquals("a         rwo-  Short key", aLine)
        assertEquals("status    r-o-  System status", statusLine)
        assertEquals("hardware  r---  Hardware info", hardwareLine)
    }

    @Test
    fun `write updates writable node and rejects read-only, directory, or missing`() {
        val writableVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/screen/brightness", FakeFileNode("100\n", writable = true))
                        registry.registerFile("/battery/capacity", FakeFileNode("85\n", writable = false))
                        registry.registerFile("/camera/default/capture", object : FileNode {
                            override val doc = "Capture photo"
                            override val capabilities = setOf(VfsOperation.ACTION)
                            override fun read() = throw UnsupportedOperationException()
                            override fun action(args: ActionArgs) = ActionOutput.Text("ok")
                        })
                    }
                }
            )
        )

        writableVfs.write("/screen/brightness", "/", "200\n")
        assertEquals("200\n", writableVfs.read("/screen/brightness"))

        val readOnlyError = assertThrows(VfsException.UnsupportedWriteException::class.java) {
            writableVfs.write("/battery/capacity", "/", "50\n")
        }
        assertEquals("/battery/capacity: Node does not support write", readOnlyError.message)

        val actionOnlyError = assertThrows(VfsException.UnsupportedWriteException::class.java) {
            writableVfs.write("/camera/default/capture", "/", "50\n")
        }
        assertEquals("/camera/default/capture: Node does not support write", actionOnlyError.message)
        assertThrows(VfsException.IsADirectoryException::class.java) {
            writableVfs.write("/screen", "/", "50\n")
        }
        assertThrows(VfsException.NotFoundException::class.java) {
            writableVfs.write("/screen/missing", "/", "50\n")
        }
    }

    @Test
    fun `unsupported node rejects read, write, and watch while remaining in list, nodeType, and README`() {
        var currentlySupported = false
        val unsupportedVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/battery/current_now",
                            FakeFileNode(
                                value = "120000\n",
                                watchValue = "125000\n",
                                writable = true,
                                doc = "Instantaneous battery current",
                                supported = { currentlySupported }
                            )
                        )
                    }
                }
            )
        )

        // Visible in list, nodeType, and README
        val entries = unsupportedVfs.list("/battery")
        assertEquals(listOf("README", "current_now"), entries.map { it.name })
        assertEquals(NodeType.FILE, unsupportedVfs.nodeType("/battery/current_now"))
        val readme = unsupportedVfs.read("/battery/README")
        assertEquals(
            "Capabilities: r = read, w = write, o = watch, x = action\n\n" +
                "current_now  rwo-  Instantaneous battery current\n",
            readme
        )

        // Rejected by read, write, and watch
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            unsupportedVfs.read("/battery/current_now")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            unsupportedVfs.write("/battery/current_now", "/", "0\n")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            unsupportedVfs.watch("/battery/current_now", onValue = {}) {}
        }

        // Dynamic support callback works if support becomes true
        currentlySupported = true
        assertEquals("120000\n", unsupportedVfs.read("/battery/current_now"))
        val supportedValues = mutableListOf<String>()
        assertEquals(
            WatchStopReason.COMPLETED,
            unsupportedVfs.watch("/battery/current_now", once = true, onValue = { supportedValues.add(it) }) {}
        )
        assertEquals(listOf("125000\n"), supportedValues)
    }

    @Test
    fun `permission checks apply per operation and report missing permissions`() {
        val readPerm = VfsPermission("read_test", "Read test data")
        val writePerm = VfsPermission("write_test", "Write test data")
        val watchPerm = VfsPermission("watch_test", "Watch test data")
        val granted = mutableSetOf<String>()

        val gatedVfs = VirtualFileSystem(
            drivers = listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/gated/node",
                            object : WritableFileNode<String> {
                                override val doc: String = "Gated node"
                                override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
                                private var current = "initial\n"

                                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
                                    return when (op) {
                                        VfsOperation.READ -> setOf(readPerm)
                                        VfsOperation.WRITE -> setOf(writePerm)
                                        VfsOperation.WATCH -> setOf(readPerm, watchPerm)
                                        VfsOperation.ACTION -> emptySet()
                                    }
                                }

                                override fun read(): String = current

                                override fun validateInput(content: String): String = content

                                override fun writeValue(value: String) { current = value }

                                override fun subscribe(emit: (String) -> Unit): () -> Unit {
                                    emit("changed\n")
                                    return {}
                                }
                            }
                        )
                    }
                }
            ),
            permissionChecker = { it.id in granted }
        )

        // list and nodeType are not blocked by missing permissions
        assertEquals(listOf("README", "node"), gatedVfs.list("/gated").map { it.name })
        assertEquals(NodeType.FILE, gatedVfs.nodeType("/gated/node"))

        // read blocked
        val readErr = assertThrows(VfsException.PermissionDeniedException::class.java) {
            gatedVfs.read("/gated/node")
        }
        assertEquals(
            "/gated/node: Permission denied: read: missing read_test (Read test data). Grant in the phonefs app if you need it.",
            readErr.message
        )

        // watch blocked with multiple missing permissions
        val watchErr = assertThrows(VfsException.PermissionDeniedException::class.java) {
            gatedVfs.watch("/gated/node", onValue = {}) {}
        }
        assertEquals(
            "/gated/node: Permission denied: watch: missing read_test (Read test data), watch_test (Watch test data). Grant in the phonefs app if you need it.",
            watchErr.message
        )

        // granting read allows read, but write and watch remain blocked
        granted.add("read_test")
        assertEquals("initial\n", gatedVfs.read("/gated/node"))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            gatedVfs.write("/gated/node", "/", "updated\n")
        }
        val watchPartialErr = assertThrows(VfsException.PermissionDeniedException::class.java) {
            gatedVfs.watch("/gated/node", onValue = {}) {}
        }
        assertEquals(
            "/gated/node: Permission denied: watch: missing watch_test (Watch test data). Grant in the phonefs app if you need it.",
            watchPartialErr.message
        )

        // granting write and watch unblocks them
        granted.add("write_test")
        granted.add("watch_test")
        gatedVfs.write("/gated/node", "/", "updated\n")
        assertEquals("updated\n", gatedVfs.read("/gated/node"))
        val gatedWatchValues = mutableListOf<String>()
        assertEquals(
            WatchStopReason.COMPLETED,
            gatedVfs.watch("/gated/node", once = true, onValue = { gatedWatchValues.add(it) }) {}
        )
        assertEquals(listOf("changed\n"), gatedWatchValues)
    }

    @Test
    fun `watch supports continuous streaming, idle timeout, and duration`() {
        var emitFn: ((String) -> Unit)? = null
        var unsubscribed = 0
        val ready = java.util.concurrent.CountDownLatch(1)
        val emitted = mutableListOf<String>()

        val streamVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/stream", object : FileNode {
                            override val doc = "Test event stream"
                            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
                            override fun read(): String = "0\n"
                            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                                emitFn = emit
                                ready.countDown()
                                return { unsubscribed++ }
                            }
                        })
                    }
                }
            )
        )

        val future = java.util.concurrent.CompletableFuture.supplyAsync {
            streamVfs.watch(
                rawPath = "/stream",
                once = false,
                idleTimeoutMillis = 150L,
                durationMillis = 500L,
                onValue = { emitted.add(it) },
                registerCancel = {}
            )
        }

        assertEquals(true, ready.await(2, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(60)
        emitFn?.invoke("event1\n")
        Thread.sleep(60)
        emitFn?.invoke("event2\n")

        // After event2, idle timeout (150ms) should fire before duration (500ms)
        assertEquals(WatchStopReason.IDLE_TIMEOUT, future.get(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("event1\n", "event2\n"), emitted)
        assertEquals(1, unsubscribed)
    }

    @Test
    fun `watch duration stops continuous stream cleanly`() {
        var emitFn: ((String) -> Unit)? = null
        var unsubscribed = 0
        val ready = java.util.concurrent.CountDownLatch(1)
        val emitted = mutableListOf<String>()

        val streamVfs = VirtualFileSystem(
            listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/stream", object : FileNode {
                            override val doc = "Test event stream"
                            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
                            override fun read(): String = "0\n"
                            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                                emitFn = emit
                                ready.countDown()
                                return { unsubscribed++ }
                            }
                        })
                    }
                }
            )
        )

        val future = java.util.concurrent.CompletableFuture.supplyAsync {
            streamVfs.watch(
                rawPath = "/stream",
                once = false,
                idleTimeoutMillis = 200L,
                durationMillis = 120L,
                onValue = { emitted.add(it) },
                registerCancel = {}
            )
        }

        assertEquals(true, ready.await(2, java.util.concurrent.TimeUnit.SECONDS))
        emitFn?.invoke("tick\n")

        assertEquals(WatchStopReason.DURATION_ELAPSED, future.get(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(listOf("tick\n"), emitted)
        assertEquals(1, unsubscribed)
    }

    @Test
    fun `generated README includes permission citations and legend when nodes require permissions`() {
        val writePerm = VfsPermission("write_settings", "Modify system settings")
        val locPerm = VfsPermission("access_fine_location", "Access precise location")

        val vfs = VirtualFileSystem(
            drivers = listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile(
                            "/screen/brightness",
                            object : FileNode {
                                override val doc = "Screen brightness (0-255)"
                                override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
                                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
                                    return if (op == VfsOperation.WRITE) setOf(writePerm) else emptySet()
                                }
                                override fun read(): String = "128\n"
                            }
                        )
                        registry.registerFile(
                            "/screen/width",
                            FakeFileNode("1080\n", watchValue = "1080\n", doc = "Display width in pixels")
                        )
                        registry.registerFile(
                            "/net/ssid",
                            object : FileNode {
                                override val doc = "Connected Wi-Fi network name"
                                // WRITE is not in capabilities, so writePerm should not appear in README
                                override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
                                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
                                    return when (op) {
                                        VfsOperation.READ, VfsOperation.WATCH -> setOf(locPerm)
                                        VfsOperation.WRITE -> setOf(writePerm)
                                        VfsOperation.ACTION -> emptySet()
                                    }
                                }
                                override fun read(): String = "HomeNet\n"
                            }
                        )
                        registry.registerFile(
                            "/net/config",
                            object : FileNode {
                                override val doc = "Network configuration"
                                override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE)
                                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
                                    return when (op) {
                                        VfsOperation.READ -> setOf(locPerm)
                                        VfsOperation.WRITE -> setOf(writePerm)
                                        VfsOperation.WATCH, VfsOperation.ACTION -> emptySet()
                                    }
                                }
                                override fun read(): String = "auto\n"
                            }
                        )
                    }
                }
            )
        )

        val expectedScreenReadme = """
            |Capabilities: r = read, w = write, o = watch, x = action
            |Permissions: [n:ops] = required permission for ops (see below)
            |
            |brightness  rwo-  Screen brightness (0-255) [1:w]
            |width       r-o-  Display width in pixels
            |
            |Permissions:
            |[1] write_settings: Modify system settings
            |
        """.trimMargin()
        assertEquals(expectedScreenReadme, vfs.read("/screen/README"))

        val expectedNetReadme = """
            |Capabilities: r = read, w = write, o = watch, x = action
            |Permissions: [n:ops] = required permission for ops (see below)
            |
            |config  rw--  Network configuration [1:r, 2:w]
            |ssid    r-o-  Connected Wi-Fi network name [1:ro]
            |
            |Permissions:
            |[1] access_fine_location: Access precise location
            |[2] write_settings: Modify system settings
            |
        """.trimMargin()
        assertEquals(expectedNetReadme, vfs.read("/net/README"))
    }

    @Test
    fun `action executes parameterized node, checks capability, permissions, and supported state`() {
        val actionPerm = VfsPermission("camera", "Capture photos")
        var permGranted = false
        var supported = true

        val vfs = VirtualFileSystem(
            drivers = listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/plain", FakeFileNode("ok\n"))
                        registry.registerFile(
                            "/camera/capture",
                            object : FileNode {
                                override val doc = "Capture a still JPEG photo"
                                override val capabilities = setOf(VfsOperation.ACTION)
                                override val actionArgs = listOf(
                                    ActionArg("quality", ArgType.Integer(1, 100), default = "90", doc = "JPEG quality"),
                                    ActionArg("flash", ArgType.Choice(listOf("off", "on")), required = true, doc = "Flash mode")
                                )

                                override fun isSupported(): Boolean = supported
                                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
                                    if (op == VfsOperation.ACTION) setOf(actionPerm) else emptySet()

                                override fun read(): String = throw UnsupportedOperationException("Action-only node")

                                override fun action(args: ActionArgs): ActionOutput {
                                    return ActionOutput.Text("q=${args.int("quality")},f=${args.string("flash")}")
                                }
                            }
                        )
                    }
                }
            ),
            permissionChecker = PermissionChecker { permGranted }
        )

        // Unsupported action capability
        assertThrows(VfsException.UnsupportedActionException::class.java) {
            vfs.action("/plain")
        }

        // Permission denied
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.action("/camera/capture", rawArgs = listOf("flash=off"))
        }

        // Supported check
        supported = false
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.action("/camera/capture", rawArgs = listOf("flash=off"))
        }
        supported = true

        // Success with permission granted
        permGranted = true
        val output = vfs.action("/camera/capture", rawArgs = listOf("flash=on"))
        assertEquals(ActionOutput.Text("q=90,f=on"), output)

        // Invalid argument rejected before node.action
        val invalidArgument = assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/camera/capture", rawArgs = listOf("flash=auto"))
        }
        assertEquals("/camera/capture: Argument 'flash' must be one of off, on: auto", invalidArgument.message)

        // README includes ---x and Actions section
        val expectedReadme = """
            |Capabilities: r = read, w = write, o = watch, x = action
            |Permissions: [n:ops] = required permission for ops (see below)
            |
            |capture  ---x  Capture a still JPEG photo [1:x]
            |
            |Permissions:
            |[1] camera: Capture photos
            |
            |Actions:
            |capture
            |  quality  int(1..100)      default=90  JPEG quality
            |  flash    choice(off, on)  required    Flash mode
            |
        """.trimMargin()
        assertEquals(expectedReadme, vfs.read("/camera/README"))
    }

    @Test
    fun `readBytes and isBinary support binary and text nodes and throw on directories or unsupported nodes`() {
        val rawBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        var supported = true
        val vfs = VirtualFileSystem(
            drivers = listOf(
                object : VfsDriver {
                    override fun register(registry: VfsRegistry) {
                        registry.registerFile("/dir/text", FakeFileNode("hello\n"))
                        registry.registerFile(
                            "/dir/blob",
                            object : FileNode {
                                override val doc = "Binary blob"
                                override val isBinary = true
                                override fun isSupported(): Boolean = supported
                                override fun read(): String = "binary"
                                override fun readBytes(): ByteArray = rawBytes
                            }
                        )
                    }
                }
            )
        )

        assertEquals(false, vfs.isBinary("/dir/text"))
        assertEquals(true, vfs.isBinary("/dir/blob"))
        assertEquals("hello\n".toByteArray(Charsets.UTF_8).toList(), vfs.readBytes("/dir/text").toList())
        assertEquals(rawBytes.toList(), vfs.readBytes("/dir/blob").toList())

        assertThrows(VfsException.IsADirectoryException::class.java) {
            vfs.isBinary("/dir")
        }
        assertThrows(VfsException.IsADirectoryException::class.java) {
            vfs.readBytes("/dir")
        }
        assertThrows(VfsException.NotFoundException::class.java) {
            vfs.isBinary("/dir/missing")
        }

        supported = false
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.isBinary("/dir/blob")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.readBytes("/dir/blob")
        }
    }
}
