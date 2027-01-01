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

class ToastProviderTest {
    private class FakeToastSource : ToastSource {
        data class ShownToast(val text: String, val duration: ToastDuration)

        val shown = mutableListOf<ShownToast>()

        override fun show(text: String, duration: ToastDuration) {
            shown.add(ShownToast(text, duration))
        }
    }

    @Test
    fun `exposes show action under toast`() {
        val vfs = VirtualFileSystem(listOf(ToastProvider(FakeToastSource())))
        assertEquals(setOf("show", "README"), vfs.list("/toast").map { it.name }.toSet())

        val readme = (vfs.read("/toast/README") as VfsOutput.Text).text
        assertTrue(readme.contains("---x"))
        assertTrue(readme.contains("show"))
        assertTrue(readme.contains("text"))
        assertTrue(readme.contains("duration"))
    }

    @Test
    fun `show displays toast with default short duration`() {
        val src = FakeToastSource()
        val vfs = VirtualFileSystem(listOf(ToastProvider(src)))

        val out = vfs.action("/toast/show", rawArgs = listOf("hello toast"))
        assertEquals(ActionOutput.Ok, out)
        assertEquals(listOf(FakeToastSource.ShownToast("hello toast", ToastDuration.SHORT)), src.shown)
    }

    @Test
    fun `show displays toast with long duration`() {
        val src = FakeToastSource()
        val vfs = VirtualFileSystem(listOf(ToastProvider(src)))

        val out = vfs.action("/toast/show", rawArgs = listOf("text=long toast", "duration=long"))
        assertEquals(ActionOutput.Ok, out)
        assertEquals(listOf(FakeToastSource.ShownToast("long toast", ToastDuration.LONG)), src.shown)
    }

    @Test
    fun `show rejects missing or blank text and invalid duration`() {
        val src = FakeToastSource()
        val vfs = VirtualFileSystem(listOf(ToastProvider(src)))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/toast/show", rawArgs = emptyList())
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/toast/show", rawArgs = listOf("   "))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/toast/show", rawArgs = listOf("hello", "duration=forever"))
        }
        assertTrue(src.shown.isEmpty())
    }

    @Test
    fun `read write and watch are unsupported on show node`() {
        val vfs = VirtualFileSystem(listOf(ToastProvider(FakeToastSource())))

        assertThrows(VfsException.UnsupportedReadException::class.java) {
            vfs.read("/toast/show")
        }
        assertThrows(VfsException.UnsupportedWriteException::class.java) {
            vfs.write("/toast/show", content = "hello\n")
        }
        assertThrows(VfsException.UnsupportedWatchException::class.java) {
            vfs.watch("/toast/show", onValue = {}, registerCancel = {})
        }
    }
}
