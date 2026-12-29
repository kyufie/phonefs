package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.*
import org.junit.Test

class VibratorProviderTest {
    private class FakeVibratorSource(
        private val defaultInfo: VibratorInfo?,
        private val all: List<VibratorInfo> = emptyList()
    ) : VibratorSource {
        var lastVibrate: Triple<String, Long, Int?>? = null
        var lastPattern: Pair<String, Triple<List<Long>, List<Int>?, Int>>? = null
        var lastCancel: String? = null

        override fun defaultVibrator() = defaultInfo
        override fun vibrators() = all
        override fun vibrate(slot: String, durationMs: Long, amplitude: Int?) {
            lastVibrate = Triple(slot, durationMs, amplitude)
        }

        override fun pattern(slot: String, timingsMs: LongArray, amplitudes: IntArray?, repeat: Int) {
            lastPattern = slot to Triple(timingsMs.toList(), amplitudes?.toList(), repeat)
        }

        override fun cancel(slot: String) {
            lastCancel = slot
        }
    }

    @Test
    fun `exposes present and default plus numbered slots`() {
        val default = VibratorInfo("default", hasAmplitudeControl = true)
        val v0 = VibratorInfo("0", hasAmplitudeControl = true)
        val v1 = VibratorInfo("1", hasAmplitudeControl = false)
        val vfs = VirtualFileSystem(listOf(VibratorProvider(FakeVibratorSource(default, listOf(v0, v1)))))

        assertEquals(VfsOutput.Text("true\n"), vfs.read("/vibrator/present"))
        assertEquals(setOf("present", "default", "0", "1", "README"), vfs.list("/vibrator").map { it.name }.toSet())
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/vibrator/default/has_amplitude_control"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/vibrator/1/has_amplitude_control"))
        assertEquals(
            setOf("has_amplitude_control", "vibrate", "pattern", "cancel", "README"),
            vfs.list("/vibrator/default").map { it.name }.toSet()
        )
    }

    @Test
    fun `vibrate, pattern, and cancel validate args and invoke source`() {
        val default = VibratorInfo("default", hasAmplitudeControl = true)
        val v1 = VibratorInfo("1", hasAmplitudeControl = false)
        val src = FakeVibratorSource(default, listOf(default.copy(slot = "0"), v1))
        val vfs = VirtualFileSystem(listOf(VibratorProvider(src)))

        val out1 = vfs.action("/vibrator/default/vibrate", rawArgs = listOf("duration_ms=250"))
        assertEquals(ActionOutput.Text("ok\n"), out1)
        assertEquals(Triple("default", 250L, null), src.lastVibrate)

        vfs.action("/vibrator/0/vibrate", rawArgs = listOf("duration_ms=100", "amplitude=128"))
        assertEquals(Triple("0", 100L, 128), src.lastVibrate)

        // Amplitude rejected on vibrator without amplitude control
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/vibrator/1/vibrate", rawArgs = listOf("duration_ms=100", "amplitude=128"))
        }

        // Pattern with and without amplitudes
        vfs.action("/vibrator/default/pattern", rawArgs = listOf("timings_ms=0,200,100,200"))
        assertEquals(
            "default" to Triple(listOf(0L, 200L, 100L, 200L), null, -1),
            src.lastPattern
        )

        vfs.action(
            "/vibrator/default/pattern",
            rawArgs = listOf("timings_ms=100,200", "amplitudes=0,255", "repeat=0")
        )
        assertEquals(
            "default" to Triple(listOf(100L, 200L), listOf(0, 255), 0),
            src.lastPattern
        )

        // Invalid pattern cases
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/vibrator/default/pattern", rawArgs = listOf("timings_ms=0,0"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/vibrator/default/pattern", rawArgs = listOf("timings_ms=100,200", "repeat=2"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/vibrator/default/pattern", rawArgs = listOf("timings_ms=100,200", "amplitudes=255"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/vibrator/1/pattern", rawArgs = listOf("timings_ms=100,200", "amplitudes=0,255"))
        }

        val cancelOut = vfs.action("/vibrator/default/cancel")
        assertEquals(ActionOutput.Text("ok\n"), cancelOut)
        assertEquals("default", src.lastCancel)
    }

    @Test
    fun `absent vibrator keeps default slot discoverable and unsupported`() {
        val vfs = VirtualFileSystem(listOf(VibratorProvider(FakeVibratorSource(null, emptyList()))))

        assertEquals(VfsOutput.Text("false\n"), vfs.read("/vibrator/present"))
        assertEquals(setOf("present", "default", "README"), vfs.list("/vibrator").map { it.name }.toSet())

        val entries = vfs.list("/vibrator/default").associateBy { it.name }
        assertEquals(setOf(VfsOperation.ACTION), entries.getValue("vibrate").capabilities)
        assertFalse(entries.getValue("vibrate").supported)
        assertFalse(entries.getValue("pattern").supported)
        assertFalse(entries.getValue("cancel").supported)

        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/vibrator/default/has_amplitude_control")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.action("/vibrator/default/vibrate", rawArgs = listOf("duration_ms=100"))
        }
    }
}
