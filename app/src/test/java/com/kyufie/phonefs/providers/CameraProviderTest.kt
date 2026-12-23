package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.*
import org.junit.Test

class CameraProviderTest {
    private class Source(private val items: List<CameraInfo>) : CameraSource {
        val flash = object : FlashlightSource {
            override fun listUnits() = emptyList<FlashUnit>()
            override fun getState(id: String) = FlashState(true, false, 0)
            override fun setEnabled(id: String, enabled: Boolean) {}
            override fun setStrength(id: String, strength: Int) {}
            override fun watchState(id: String, onChanged: () -> Unit) = {}
        }
        var captureArgs: List<Any>? = null
        override fun cameras() = items
        override fun flashSource() = flash
        override fun capture(id: String, resolution: String, flash: String, quality: Int): ByteArray {
            captureArgs = listOf(id, resolution, flash, quality)
            return byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
        }
    }

    @Test fun `registers stable aliases and extra camera slots`() {
        val src = Source(listOf(CameraInfo("b0", "back", true, listOf("640x480", "1920x1080"), true, 1), CameraInfo("b1", "back", true, listOf("640x480"), false, 1), CameraInfo("f0", "front", true, listOf("320x240"), false, 1), CameraInfo("e0", "external", true, listOf("800x600"), false, 1)))
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)))
        assertEquals(setOf("default", "back", "front", "back_1", "external"), vfs.list("/camera").map { it.name }.toSet())
        assertEquals("b0\n", vfs.read("/camera/default/id"))
        assertEquals("f0\n", vfs.read("/camera/front/id"))
        assertEquals("b1\n", vfs.read("/camera/back_1/id"))
        assertEquals("e0\n", vfs.read("/camera/external/id"))
        assertEquals("640x480\n1920x1080\n", vfs.read("/camera/back/resolutions"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/front/flash/enabled") }
        val frontFlash = vfs.list("/camera/front/flash").associateBy { it.name }
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WRITE, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("enabled").capabilities)
        assertFalse(frontFlash.getValue("enabled").supported)
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("available").capabilities)
        assertFalse(frontFlash.getValue("available").supported)
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WRITE, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("strength").capabilities)
        assertFalse(frontFlash.getValue("strength").supported)
    }

    @Test fun `captures binary output with defaults and validates arguments`() {
        val src = Source(listOf(CameraInfo("0", "back", true, listOf("640x480", "1920x1080"), true, 1)))
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)))
        val out = vfs.action("/camera/back/capture")
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), (out as ActionOutput.Binary).bytes)
        assertEquals(listOf("0", "1920x1080", "off", 90), src.captureArgs)
        assertThrows(ProviderException.InvalidValueException::class.java) { vfs.action("/camera/back/capture", rawArgs = listOf("resolution=1x1")) }
        vfs.action("/camera/back/capture", rawArgs = listOf("flash=auto", "quality=72"))
        assertEquals(listOf("0", "1920x1080", "auto", 72), src.captureArgs)
    }

    @Test fun `camera permission gates all metadata and capture`() {
        val src = Source(listOf(CameraInfo("0", "back", true, listOf("640x480"), false, 1)))
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)), permissionChecker = { false })
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/camera/back/id") }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.action("/camera/back/capture") }
    }

    @Test fun `absent slots remain discoverable and unsupported`() {
        val vfs = VirtualFileSystem(listOf(CameraProvider(Source(emptyList()))))
        assertTrue(vfs.list("/camera").map { it.name }.containsAll(listOf("default", "back", "front")))
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/default/id") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.action("/camera/default/capture") }
    }

}
