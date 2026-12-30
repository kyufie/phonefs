package com.kyufie.phonefs.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OutputFormatTest {

    private enum class SampleState(val wireName: String) {
        ON("on"),
        OFF("off"),
        NONE("none")
    }

    @Test
    fun `scalar formats produce normalized newline-terminated text and describe schemas`() {
        assertEquals("true\n", OutputFormats.Bool.format(true))
        assertEquals("false\n", OutputFormats.Bool.format(false))
        assertEquals("bool", OutputFormats.Bool.describe())

        assertEquals("42\n", OutputFormats.Integer.format(42))
        assertEquals("int", OutputFormats.Integer.describe())

        assertEquals("1234567890123\n", OutputFormats.LongInteger.format(1234567890123L))
        assertEquals("long", OutputFormats.LongInteger.describe())

        assertEquals("1.5\n", OutputFormats.FloatDecimal.format(1.5f))
        assertEquals("float", OutputFormats.FloatDecimal.describe())

        assertEquals("36.5\n", OutputFormats.DoubleDecimal.format(36.5))
        assertEquals("double", OutputFormats.DoubleDecimal.describe())

        assertEquals("1080x2400\n", OutputFormats.DimensionsValue.format(Dimensions(1080, 2400)))
        assertEquals("dimensions(<width>x<height>)", OutputFormats.DimensionsValue.describe())

        assertEquals("ok\n", OutputFormats.Ok.format(Unit))
        assertEquals("ok", OutputFormats.Ok.describe())
    }

    @Test
    fun `line and escaped line enforce single-line constraints`() {
        val line = OutputFormats.Line()
        assertEquals("Pixel 9\n", line.format("Pixel 9"))
        assertEquals("\n", line.format(""))
        assertThrows(IllegalArgumentException::class.java) { line.format("two\nlines") }
        assertThrows(IllegalArgumentException::class.java) { line.format("cr\rbreak") }
        assertThrows(IllegalArgumentException::class.java) { OutputFormats.Line(allowBlank = false).format("  ") }

        assertEquals("a\\\\b\\t\\n\\r\\x1b\\x9b\n", OutputFormats.EscapedLine.format("a\\b\t\n\r\u001b\u009b"))
    }

    @Test
    fun `choice exposes queryable tokens and validates invariants`() {
        val choice = OutputFormats.enumChoice(SampleState.entries) { it.wireName }
        assertEquals(listOf("on", "off", "none"), choice.tokens)
        assertEquals("on\n", choice.format(SampleState.ON))
        assertEquals("choice(on, off, none)", choice.describe())

        assertThrows(IllegalArgumentException::class.java) {
            OutputFormats.Choice(emptyList<String>()) { it }
        }
        assertThrows(IllegalArgumentException::class.java) {
            OutputFormats.Choice(listOf("a", "a")) { it }
        }
        assertThrows(IllegalArgumentException::class.java) {
            OutputFormats.Choice(listOf("UPPER")) { it }
        }
    }

    @Test
    fun `optional formats absent values with configured token and exposes schema`() {
        val optNone = OutputFormats.Optional(OutputFormats.Integer, absentToken = "none")
        assertEquals("none\n", optNone.format(null))
        assertEquals("7\n", optNone.format(7))
        assertEquals("int (or none)", optNone.describe())

        val optEmpty = OutputFormats.Optional(OutputFormats.EscapedLine, absentToken = "")
        assertEquals("\n", optEmpty.format(null))
        assertEquals("hi\n", optEmpty.format("hi"))
        assertEquals("escaped_line?", optEmpty.describe())
    }

    @Test
    fun `delimited, row, and lines formats handle structured multi-value outputs`() {
        val ips = OutputFormats.Delimited(OutputFormats.Line(), separator = " ", emptyToken = "none")
        assertEquals("none\n", ips.format(emptyList()))
        assertEquals("10.0.0.1 fe80::1\n", ips.format(listOf("10.0.0.1", "fe80::1")))
        assertEquals("delimited(line, sep=' ', empty=none)", ips.describe())

        val row = OutputFormats.Row(
            listOf(
                OutputFormats.field<Pair<SampleState, String>, SampleState>("state", OutputFormats.enumChoice(SampleState.entries) { it.wireName }) { it.first },
                OutputFormats.field<Pair<SampleState, String>, String>("label", OutputFormats.EscapedLine) { it.second }
            )
        )
        assertEquals("on\ta\\tb\n", row.format(SampleState.ON to "a\tb"))
        assertEquals("row(state:choice(on, off, none), label:escaped_line)", row.describe())

        val spacedRow = OutputFormats.Row(
            listOf(
                OutputFormats.field<Pair<String, String>, String>("a", OutputFormats.Line()) { it.first },
                OutputFormats.field<Pair<String, String>, String>("b", OutputFormats.Line()) { it.second }
            ),
            separator = "  "
        )
        assertEquals("row(a:line, b:line, sep='  ')", spacedRow.describe())

        val table = OutputFormats.Lines(row, emptyToken = null)
        assertEquals("", table.format(emptyList()))
        assertEquals("on\tx\noff\ty\n", table.format(listOf(SampleState.ON to "x", SampleState.OFF to "y")))

        val noneTable = OutputFormats.Lines(row, emptyToken = "none")
        assertEquals("none\n", noneTable.format(emptyList()))
    }

    @Test
    fun `unsupported placeholders preserve capabilities and reject operations`() {
        val readable = UnsupportedReadableNode(OutputFormats.Integer, doc = "Unsupported int")
        val watchable = UnsupportedWatchableNode(OutputFormats.Bool, doc = "Unsupported watched bool")
        val watchOnly = UnsupportedWatchOnlyNode(OutputFormats.Line(), doc = "Unsupported event")

        val vfs = VirtualFileSystem(listOf(object : VfsDriver {
            override fun register(registry: VfsRegistry) {
                registry.registerFile("/r", readable)
                registry.registerFile("/rw", watchable)
                registry.registerFile("/w", watchOnly)
            }
        }))

        val entries = vfs.list("/").associateBy { it.name }
        assertEquals(setOf(VfsOperation.READ), entries.getValue("r").capabilities)
        assertFalse(entries.getValue("r").supported)
        assertEquals(setOf(VfsOperation.READ, VfsOperation.WATCH), entries.getValue("rw").capabilities)
        assertFalse(entries.getValue("rw").supported)
        assertEquals(setOf(VfsOperation.WATCH), entries.getValue("w").capabilities)
        assertFalse(entries.getValue("w").supported)

        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/r") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.watch("/rw", onValue = {}) {} }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.watch("/w", onValue = {}) {} }
    }

    @Test
    fun `core watch deduplicates WatchMode STATE emissions across consecutive identical values`() {
        var emitFn: ((Int) -> Unit)? = null
        val ready = CountDownLatch(1)
        val emitted = mutableListOf<String>()

        val vfs = VirtualFileSystem(listOf(object : VfsDriver {
            override fun register(registry: VfsRegistry) {
                registry.registerFile("/state", object : ReadableFileNode<Int>, WatchableFileNode<Int> {
                    override val doc = "State int"
                    override val outputFormat = OutputFormats.Integer
                    override fun readValue() = 0
                    override fun subscribe(emit: (Int) -> Unit): () -> Unit {
                        emitFn = emit
                        ready.countDown()
                        return {}
                    }
                })
            }
        }))

        val future = CompletableFuture.supplyAsync {
            vfs.watch(
                "/state",
                durationMillis = 200L,
                onValue = { emitted.add(it) },
                registerCancel = {}
            )
        }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        emitFn?.invoke(1)
        emitFn?.invoke(1)
        emitFn?.invoke(2)
        emitFn?.invoke(2)
        emitFn?.invoke(1)

        assertEquals(WatchStopReason.DURATION_ELAPSED, future.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("1\n", "2\n", "1\n"), emitted)
    }
}
