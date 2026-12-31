package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardProviderTest {
    private class FakeClipboardSource : ClipboardSource {
        var currentText: String? = null
        var clearedCount = 0

        override fun setText(text: String) {
            currentText = text
        }

        override fun clear() {
            currentText = null
            clearedCount++
        }
    }

    @Test
    fun `exposes write-only text and clear action under clipboard`() {
        val vfs = VirtualFileSystem(listOf(ClipboardProvider(FakeClipboardSource())))
        assertEquals(setOf("text", "clear", "README"), vfs.list("/clipboard").map { it.name }.toSet())

        val readme = (vfs.read("/clipboard/README") as VfsOutput.Text).text
        assertTrue(readme.contains("-w--"))
        assertTrue(readme.contains("---x"))
        assertTrue(readme.contains("write: text"))
        assertTrue(readme.contains("Android 10+"))
    }

    @Test
    fun `write sets clipboard text and trims trailing newlines`() {
        val src = FakeClipboardSource()
        val vfs = VirtualFileSystem(listOf(ClipboardProvider(src)))

        vfs.write("/clipboard/text", content = "hello world\n")
        assertEquals("hello world", src.currentText)

        vfs.write("/clipboard/text", content = "line1\nline2\r\n")
        assertEquals("line1\nline2", src.currentText)
    }

    @Test
    fun `write rejects blank input`() {
        val src = FakeClipboardSource()
        val vfs = VirtualFileSystem(listOf(ClipboardProvider(src)))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/clipboard/text", content = "")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/clipboard/text", content = "   \n")
        }
    }

    @Test
    fun `read and watch are unsupported on text node`() {
        val vfs = VirtualFileSystem(listOf(ClipboardProvider(FakeClipboardSource())))

        assertThrows(VfsException.UnsupportedReadException::class.java) {
            vfs.read("/clipboard/text")
        }
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            vfs.watch("/clipboard/text", onValue = {}, registerCancel = {})
        }
    }

    @Test
    fun `clear action clears clipboard and returns ok`() {
        val src = FakeClipboardSource().apply { currentText = "old" }
        val vfs = VirtualFileSystem(listOf(ClipboardProvider(src)))

        val out = vfs.action("/clipboard/clear")
        assertEquals(ActionOutput.Ok, out)
        assertEquals(null, src.currentText)
        assertEquals(1, src.clearedCount)
    }
}
