package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScreenProviderTest {

    private class FakeScreenSource : ScreenSource {
        var currentBrightness: Int = 128
        var currentBrightnessMode: BrightnessMode = BrightnessMode.MANUAL
        var currentTimeoutMs: Int = 30_000
        var currentAutoRotate: Boolean = true
        var currentDisplay = DisplaySnapshot(
            state = DisplayState.ON,
            rotationDegrees = 0,
            refreshRateHz = 120.0f,
            widthPx = 1080,
            heightPx = 2400,
            densityDpi = 420
        )
        var canWrite: Boolean = true

        private val brightnessListeners = CopyOnWriteArrayList<() -> Unit>()
        private val brightnessModeListeners = CopyOnWriteArrayList<() -> Unit>()
        private val timeoutListeners = CopyOnWriteArrayList<() -> Unit>()
        private val autoRotateListeners = CopyOnWriteArrayList<() -> Unit>()
        private val displayListeners = CopyOnWriteArrayList<() -> Unit>()
        var unsubscribedCount = 0

        override fun getBrightness(): Int = currentBrightness

        override fun setBrightness(value: Int) {
            requireWrite()
            currentBrightness = value
            brightnessListeners.forEach { it() }
        }

        override fun watchBrightness(onChanged: () -> Unit): () -> Unit =
            registerListener(brightnessListeners, onChanged)

        override fun getBrightnessMode(): BrightnessMode = currentBrightnessMode

        override fun setBrightnessMode(mode: BrightnessMode) {
            requireWrite()
            currentBrightnessMode = mode
            brightnessModeListeners.forEach { it() }
        }

        override fun watchBrightnessMode(onChanged: () -> Unit): () -> Unit =
            registerListener(brightnessModeListeners, onChanged)

        override fun getTimeoutMs(): Int = currentTimeoutMs

        override fun setTimeoutMs(timeoutMs: Int) {
            requireWrite()
            currentTimeoutMs = timeoutMs
            timeoutListeners.forEach { it() }
        }

        override fun watchTimeout(onChanged: () -> Unit): () -> Unit =
            registerListener(timeoutListeners, onChanged)

        override fun getAutoRotate(): Boolean = currentAutoRotate

        override fun setAutoRotate(enabled: Boolean) {
            requireWrite()
            currentAutoRotate = enabled
            autoRotateListeners.forEach { it() }
        }

        override fun watchAutoRotate(onChanged: () -> Unit): () -> Unit =
            registerListener(autoRotateListeners, onChanged)

        override fun setRotationDegrees(degrees: Int) {
            requireWrite()
            currentDisplay = currentDisplay.copy(rotationDegrees = degrees)
            displayListeners.forEach { it() }
        }

        override fun displaySnapshot(): DisplaySnapshot = currentDisplay

        override fun watchDisplay(onChanged: () -> Unit): () -> Unit =
            registerListener(displayListeners, onChanged)

        fun updateExternalBrightness(value: Int) {
            currentBrightness = value
            brightnessListeners.forEach { it() }
        }

        fun updateDisplay(transform: (DisplaySnapshot) -> DisplaySnapshot) {
            currentDisplay = transform(currentDisplay)
            displayListeners.forEach { it() }
        }

        fun activeBrightnessWatchers(): Int = brightnessListeners.size
        fun activeDisplayWatchers(): Int = displayListeners.size

        private fun requireWrite() {
            if (!canWrite) {
                throw SecurityException("WRITE_SETTINGS permission not granted")
            }
        }

        private fun registerListener(
            list: CopyOnWriteArrayList<() -> Unit>,
            onChanged: () -> Unit
        ): () -> Unit {
            list.add(onChanged)
            return {
                if (list.remove(onChanged)) {
                    unsubscribedCount++
                }
            }
        }
    }

    @Test
    fun `exposes all screen nodes and README`() {
        val source = FakeScreenSource()
        val vfs = VirtualFileSystem(listOf(ScreenProvider(source)))

        val entries = vfs.list("/screen").map { it.name }
        assertEquals(
            listOf(
                "README",
                "auto_rotate",
                "brightness",
                "brightness_mode",
                "density",
                "refresh_rate",
                "resolution",
                "rotation",
                "state",
                "timeout"
            ),
            entries
        )

        assertEquals(VfsOutput.Text("128\n"), vfs.read("/screen/brightness"))
        assertEquals(VfsOutput.Text("manual\n"), vfs.read("/screen/brightness_mode"))
        assertEquals(VfsOutput.Text("30000\n"), vfs.read("/screen/timeout"))
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/screen/auto_rotate"))
        assertEquals(VfsOutput.Text("0\n"), vfs.read("/screen/rotation"))
        assertEquals(VfsOutput.Text("on\n"), vfs.read("/screen/state"))
        assertEquals(VfsOutput.Text("120.0\n"), vfs.read("/screen/refresh_rate"))
        assertEquals(VfsOutput.Text("1080x2400\n"), vfs.read("/screen/resolution"))
        assertEquals(VfsOutput.Text("420\n"), vfs.read("/screen/density"))

        val readme = (vfs.read("/screen/README") as VfsOutput.Text).text
        assertTrue(readme.contains("brightness_mode"))
        assertTrue(readme.contains("refresh_rate"))
        assertTrue(readme.lines().any { it.startsWith("brightness ") && it.contains(" rwo- ") })
        assertTrue(readme.lines().any { it.startsWith("refresh_rate ") && it.contains(" r-o- ") })
        assertTrue(readme.lines().any { it.startsWith("density ") && it.contains(" r--- ") })
        assertTrue(readme.contains("Output Formats:"))
        assertTrue(readme.lines().any { it.startsWith("brightness ") && it.contains("int (write: int(0..255))") })
        assertTrue(readme.lines().any { it.startsWith("refresh_rate ") && it.contains("float [Hz]") })
        assertTrue(readme.lines().any { it.startsWith("density ") && it.contains("int [dpi]") })
    }

    @Test
    fun `writes valid values and rejects invalid values or missing permission`() {
        val source = FakeScreenSource()
        val vfs = VirtualFileSystem(listOf(ScreenProvider(source)), PermissionChecker { source.canWrite })

        vfs.write("/screen/brightness", "/", "0\n")
        assertEquals(0, source.currentBrightness)
        vfs.write("/screen/brightness", "/", " 255 ")
        assertEquals(255, source.currentBrightness)

        vfs.write("/screen/brightness_mode", "/", "AUTO\n")
        assertEquals(BrightnessMode.AUTO, source.currentBrightnessMode)
        assertEquals(VfsOutput.Text("auto\n"), vfs.read("/screen/brightness_mode"))

        vfs.write("/screen/timeout", "/", "60000\n")
        assertEquals(60_000, source.currentTimeoutMs)

        vfs.write("/screen/auto_rotate", "/", "false\n")
        assertFalse(source.currentAutoRotate)
        vfs.write("/screen/auto_rotate", "/", "1")
        assertTrue(source.currentAutoRotate)

        vfs.write("/screen/rotation", "/", "90\n")
        assertEquals(VfsOutput.Text("90\n"), vfs.read("/screen/rotation"))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/brightness", "/", "-1")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/brightness", "/", "256")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/brightness_mode", "/", "adaptive")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/timeout", "/", "0")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/auto_rotate", "/", "maybe")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/screen/rotation", "/", "45")
        }
        assertThrows(VfsException.UnsupportedWriteException::class.java) {
            vfs.write("/screen/state", "/", "off")
        }
        assertThrows(VfsException.UnsupportedWriteException::class.java) {
            vfs.write("/screen/density", "/", "320")
        }

        source.canWrite = false
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/brightness", "/", "100")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/brightness_mode", "/", "manual")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/timeout", "/", "15000")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/auto_rotate", "/", "false")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/rotation", "/", "180")
        }
    }

    @Test
    fun `watch blocks until brightness or display state changes and cleans up`() {
        val source = FakeScreenSource()
        val vfs = VirtualFileSystem(listOf(ScreenProvider(source)))

        val brightnessRegistered = CountDownLatch(1)
        val brightnessEvents = mutableListOf<String>()
        val brightnessFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/screen/brightness",
                cwd = "/",
                once = true,
                onValue = { brightnessEvents.add(it) },
                registerCancel = { brightnessRegistered.countDown() }
            )
        }
        assertTrue(brightnessRegistered.await(2, TimeUnit.SECONDS))
        awaitCondition { source.activeBrightnessWatchers() == 1 }
        source.updateExternalBrightness(200)
        assertEquals(com.kyufie.phonefs.vfs.WatchStopReason.COMPLETED, brightnessFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("200\n"), brightnessEvents)
        assertEquals(0, source.activeBrightnessWatchers())

        val stateRegistered = CountDownLatch(1)
        val stateEvents = mutableListOf<String>()
        val stateFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/screen/state",
                cwd = "/",
                once = true,
                onValue = { stateEvents.add(it) },
                registerCancel = { stateRegistered.countDown() }
            )
        }
        assertTrue(stateRegistered.await(2, TimeUnit.SECONDS))
        awaitCondition { source.activeDisplayWatchers() == 1 }
        source.updateDisplay { it.copy(state = DisplayState.OFF) }
        assertEquals(com.kyufie.phonefs.vfs.WatchStopReason.COMPLETED, stateFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("off\n"), stateEvents)
        assertEquals(0, source.activeDisplayWatchers())
        assertEquals(2, source.unsubscribedCount)
    }

    @Test
    fun `writable screen nodes require WRITE_SETTINGS only for write`() {
        val source = FakeScreenSource()
        var writeSettingsGranted = false
        val vfs = VirtualFileSystem(
            drivers = listOf(ScreenProvider(source)),
            permissionChecker = { perm ->
                perm == VfsPermissions.WRITE_SETTINGS && writeSettingsGranted
            }
        )

        // Reading remains allowed without WRITE_SETTINGS
        assertEquals(VfsOutput.Text("128\n"), vfs.read("/screen/brightness"))

        // Writing fails via VFS permission check before touching ScreenSource
        val err = assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/screen/brightness", "/", "200")
        }
        assertTrue(err.message!!.contains("write_settings (Modify system settings)"))
        assertEquals(128, source.currentBrightness)

        // Granting WRITE_SETTINGS allows writing
        writeSettingsGranted = true
        vfs.write("/screen/brightness", "/", "200")
        assertEquals(200, source.currentBrightness)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2000
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(condition())
    }
}
