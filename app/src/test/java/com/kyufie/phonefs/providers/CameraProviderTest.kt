package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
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
        var captureArgs: List<Any?>? = null
        override fun cameras() = items
        override fun flashSource() = flash
        override fun capture(
            id: String,
            format: CameraFormat,
            resolution: String,
            flash: String,
            quality: Int?
        ): ByteArray {
            captureArgs = listOf(id, format, resolution, flash, quality)
            return byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
        }
    }

    private fun camera(
        id: String,
        facing: String,
        resolutions: List<String>,
        flash: Boolean = false,
        maxStrength: Int = 1,
        extraFormats: Map<CameraFormat, List<String>> = emptyMap()
    ) = CameraInfo(
        id = id,
        facing = facing,
        available = true,
        resolutionsByFormat = mapOf(
            CameraFormat.JPEG to resolutions,
            CameraFormat.PNG to resolutions
        ) + extraFormats,
        flash = flash,
        maxStrength = maxStrength
    )

    @Test fun `registers present, default, and per-facing camera subtrees`() {
        val src = Source(
            listOf(
                camera("b0", "back", listOf("640x480", "1920x1080"), flash = true, extraFormats = mapOf(CameraFormat.DNG to listOf("4000x3000"))),
                camera("b1", "back", listOf("640x480")),
                camera("f0", "front", listOf("320x240")),
                camera("e0", "external", listOf("800x600"))
            )
        )
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)))
        assertEquals(setOf("present", "default", "back", "front", "external", "README"), vfs.list("/camera").map { it.name }.toSet())
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/back/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/front/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/external/present"))
        assertEquals(setOf("present", "default", "0", "1", "README"), vfs.list("/camera/back").map { it.name }.toSet())
        assertEquals(setOf("present", "default", "0", "README"), vfs.list("/camera/front").map { it.name }.toSet())
        assertEquals(setOf("present", "default", "0", "README"), vfs.list("/camera/external").map { it.name }.toSet())
        assertEquals(VfsOutput.Text("b0\n"), vfs.read("/camera/default/id"))
        assertEquals(VfsOutput.Text("b0\n"), vfs.read("/camera/back/default/id"))
        assertEquals(VfsOutput.Text("b0\n"), vfs.read("/camera/back/0/id"))
        assertEquals(VfsOutput.Text("b1\n"), vfs.read("/camera/back/1/id"))
        assertEquals(VfsOutput.Text("f0\n"), vfs.read("/camera/front/default/id"))
        assertEquals(VfsOutput.Text("f0\n"), vfs.read("/camera/front/0/id"))
        assertEquals(VfsOutput.Text("e0\n"), vfs.read("/camera/external/default/id"))
        assertEquals(VfsOutput.Text("e0\n"), vfs.read("/camera/external/0/id"))
        assertEquals(
            VfsOutput.Text("jpeg\t640x480 1920x1080\npng\t640x480 1920x1080\ndng\t4000x3000\n"),
            vfs.read("/camera/back/default/formats")
        )
        assertEquals(
            VfsOutput.Text("jpeg\t320x240\npng\t320x240\n"),
            vfs.read("/camera/front/default/formats")
        )
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/back/default/flash/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/front/default/flash/present"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/front/default/flash/enabled") }
        val frontEntries = vfs.list("/camera/front/default").associateBy { it.name }
        assertFalse("resolutions_jpeg" in frontEntries)
        assertFalse("resolutions_heic" in frontEntries)
        assertFalse(frontEntries.getValue("capture_heic").supported)
        val frontFlash = vfs.list("/camera/front/default/flash").associateBy { it.name }
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WRITE, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("enabled").capabilities)
        assertFalse(frontFlash.getValue("enabled").supported)
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("available").capabilities)
        assertFalse(frontFlash.getValue("available").supported)
        assertEquals(setOf(com.kyufie.phonefs.vfs.VfsOperation.READ, com.kyufie.phonefs.vfs.VfsOperation.WRITE, com.kyufie.phonefs.vfs.VfsOperation.WATCH), frontFlash.getValue("strength").capabilities)
        assertFalse(frontFlash.getValue("strength").supported)
    }

    @Test fun `captures binary output with defaults and validates arguments`() {
        val src = Source(
            listOf(
                camera(
                    "0",
                    "back",
                    listOf("640x480", "1920x1080"),
                    flash = true,
                    extraFormats = mapOf(CameraFormat.DNG to listOf("4000x3000"))
                )
            )
        )
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)))
        val out = vfs.action("/camera/back/default/capture_jpeg")
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), (out as ActionOutput.Binary).bytes)
        assertEquals(listOf("0", CameraFormat.JPEG, "1920x1080", "off", 90), src.captureArgs)
        assertThrows(ProviderException.InvalidValueException::class.java) { vfs.action("/camera/back/default/capture_jpeg", rawArgs = listOf("resolution=1x1")) }
        vfs.action("/camera/back/default/capture_jpeg", rawArgs = listOf("flash=auto", "quality=72"))
        assertEquals(listOf("0", CameraFormat.JPEG, "1920x1080", "auto", 72), src.captureArgs)

        vfs.action("/camera/back/default/capture_png")
        assertEquals(listOf("0", CameraFormat.PNG, "1920x1080", "off", null), src.captureArgs)
        assertThrows(ProviderException.InvalidValueException::class.java) { vfs.action("/camera/back/default/capture_png", rawArgs = listOf("quality=80")) }

        vfs.action("/camera/back/default/capture_dng")
        assertEquals(listOf("0", CameraFormat.DNG, "4000x3000", "off", null), src.captureArgs)
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.action("/camera/back/default/capture_heic") }
    }

    @Test fun `camera permission gates metadata and capture but not present`() {
        val src = Source(listOf(camera("0", "back", listOf("640x480"))))
        val vfs = VirtualFileSystem(listOf(CameraProvider(src)), permissionChecker = { false })
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/present"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/camera/back/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/front/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/external/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/back/default/flash/present"))
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/camera/back/default/id") }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/camera/back/default/formats") }
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.action("/camera/back/default/capture_jpeg") }
    }

    @Test fun `absent slots remain discoverable and unsupported`() {
        val vfs = VirtualFileSystem(listOf(CameraProvider(Source(emptyList()))))
        assertEquals(setOf("present", "default", "back", "front", "external", "README"), vfs.list("/camera").map { it.name }.toSet())
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/back/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/front/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/external/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/default/flash/present"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/camera/back/default/flash/present"))
        assertEquals(setOf("present", "default", "README"), vfs.list("/camera/back").map { it.name }.toSet())
        assertEquals(setOf("present", "default", "README"), vfs.list("/camera/front").map { it.name }.toSet())
        assertEquals(setOf("present", "default", "README"), vfs.list("/camera/external").map { it.name }.toSet())
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/default/id") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/default/formats") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.action("/camera/default/capture_jpeg") }
        assertThrows(VfsException.UnsupportedNodeException::class.java) { vfs.read("/camera/external/default/id") }
    }

}
