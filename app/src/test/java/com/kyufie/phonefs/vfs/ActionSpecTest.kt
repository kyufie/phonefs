package com.kyufie.phonefs.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionSpecTest {

    @Test
    fun `parses key=value arguments in any order and applies defaults`() {
        val specs = listOf(
            ActionArg("text", ArgType.Text(), required = true, doc = "Body"),
            ActionArg("title", ArgType.Text(allowBlank = true), default = "", doc = "Title"),
            ActionArg("quality", ArgType.Integer(min = 1, max = 100), default = "90", doc = "Quality"),
            ActionArg("ongoing", ArgType.Bool, default = "false", doc = "Ongoing"),
            ActionArg("priority", ArgType.Choice(listOf("low", "default", "high")), default = "default", doc = "Priority")
        )

        val args = ActionArgParser.parse(specs, listOf("ongoing=1", "text=2+2=4", "quality=75"))
        assertEquals("2+2=4", args.string("text"))
        assertEquals("", args.string("title"))
        assertEquals(75, args.int("quality"))
        assertEquals(true, args.bool("ongoing"))
        assertEquals("default", args.string("priority"))
    }

    @Test
    fun `optional arguments without default return null when omitted`() {
        val specs = listOf(
            ActionArg("tag", ArgType.Text(), required = false, doc = "Optional tag"),
            ActionArg("count", ArgType.Integer(), required = false, doc = "Optional count"),
            ActionArg("flag", ArgType.Bool, required = false, doc = "Optional flag")
        )

        val args = ActionArgParser.parse(specs, emptyList())
        assertNull(args.optionalString("tag"))
        assertNull(args.optionalInt("count"))
        assertNull(args.optionalBool("flag"))
    }

    @Test
    fun `supports positional binding before named arguments`() {
        val specs = listOf(
            ActionArg("text", ArgType.Text(), required = true, doc = "Body"),
            ActionArg("priority", ArgType.Choice(listOf("low", "high")), default = "low", doc = "Priority")
        )

        val positional = ActionArgParser.parse(specs, listOf("hello", "priority=high"))
        assertEquals("hello", positional.string("text"))
        assertEquals("high", positional.string("priority"))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("priority=high", "hello"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("first", "second", "third"))
        }
    }

    @Test
    fun `rejects unknown keys, duplicate keys, and missing required arguments`() {
        val specs = listOf(
            ActionArg("id", ArgType.Text(), required = true, doc = "ID"),
            ActionArg("force", ArgType.Bool, default = "false", doc = "Force")
        )

        val unknown = assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("id=1", "bogus=2"))
        }
        assertTrue(unknown.message!!.contains("bogus"))

        val duplicate = assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("id=1", "id=2"))
        }
        assertTrue(duplicate.message!!.contains("id"))

        val missing = assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("force=true"))
        }
        assertTrue(missing.message!!.contains("id"))
    }

    @Test
    fun `validates Text, Integer, Bool, and Choice types`() {
        val specs = listOf(
            ActionArg("msg", ArgType.Text(allowBlank = false), doc = "Message"),
            ActionArg("num", ArgType.Integer(min = 10, max = 20), doc = "Number"),
            ActionArg("flag", ArgType.Bool, doc = "Flag"),
            ActionArg("mode", ArgType.Choice(listOf("auto", "off")), doc = "Mode")
        )

        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("msg=   "))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("num=abc"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("num=9"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("num=21"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("flag=yes"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            ActionArgParser.parse(specs, listOf("mode=torch"))
        }

        val parsed = ActionArgParser.parse(
            specs,
            listOf("msg=ok", "num=10", "flag=TRUE", "mode=auto")
        )
        assertEquals("ok", parsed.string("msg"))
        assertEquals(10, parsed.int("num"))
        assertEquals(true, parsed.bool("flag"))
        assertEquals("auto", parsed.string("mode"))
    }

    @Test
    fun `validates ActionArg invariants and ActionOutput Binary equality`() {
        assertThrows(IllegalArgumentException::class.java) {
            ActionArg("id", ArgType.Text(), required = true, default = "1", doc = "Invalid")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionArg("num", ArgType.Integer(min = 1, max = 10), default = "99", doc = "Invalid default")
        }

        val a = ActionOutput.Binary(byteArrayOf(1, 2, 3))
        val b = ActionOutput.Binary(byteArrayOf(1, 2, 3))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())

        assertThrows(IllegalArgumentException::class.java) {
            ActionOutput.Text("")
        }
        val argWithUnit = ActionArg("duration", ArgType.Integer(min = 1), doc = "Duration", unit = VfsUnit.MILLISECONDS)
        assertEquals(VfsUnit.MILLISECONDS, argWithUnit.unit)
    }
}
