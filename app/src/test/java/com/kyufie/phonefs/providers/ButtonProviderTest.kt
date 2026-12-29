package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonProviderTest {

    private val hub = ButtonHub(clock = { 42L }).apply { setOnline(true) }

    /** Runs [onSubscribed] as soon as a node subscribes, so watches need no extra threads. */
    private class TriggeringSource(private val hub: ButtonHub) : ButtonSource by hub {
        var onSubscribed: () -> Unit = {}

        override fun watchEvents(buttons: Set<Button>, onEvent: (ButtonEvent) -> Unit): () -> Unit =
            hub.watchEvents(buttons, onEvent).also { onSubscribed() }
    }

    private val source = TriggeringSource(hub)
    private val vfs = VirtualFileSystem(listOf(ButtonProvider(source)))

    private fun watch(path: String, trigger: () -> Unit): List<String> {
        val values = mutableListOf<String>()
        source.onSubscribed = trigger
        vfs.watch(
            rawPath = path,
            durationMillis = 100,
            onValue = { values.add(it) },
            registerCancel = {}
        )
        return values
    }

    @Test
    fun eventsNodesReportPresses() {
        val own = watch("/button/volume_up/events") {
            hub.press(Button.VOLUME_UP)
            hub.press(Button.VOLUME_UP) // auto-repeat
            hub.press(Button.VOLUME_DOWN)
            hub.release(Button.VOLUME_UP, 700)
            hub.release(Button.VOLUME_DOWN, 5)
        }
        assertEquals(listOf("down\t42\t0\n", "up\t42\t700\n"), own)

        val all = watch("/button/events") {
            hub.press(Button.CAMERA)
            hub.release(Button.CAMERA, 3)
        }
        assertEquals(listOf("down\tcamera\t42\t0\n", "up\tcamera\t42\t3\n"), all)
    }

    @Test
    fun grabNeedsAWatcher() {
        vfs.write("/button/volume_up/grab", content = "true")
        assertFalse(hub.press(Button.VOLUME_UP))
        assertFalse(hub.release(Button.VOLUME_UP, 1))

        for (path in listOf("/button/volume_up/events", "/button/events")) {
            watch(path) {
                assertTrue(hub.press(Button.VOLUME_UP))
                assertTrue(hub.release(Button.VOLUME_UP, 1))
                assertFalse(hub.press(Button.VOLUME_DOWN))
                assertFalse(hub.release(Button.VOLUME_DOWN, 1))
            }
        }
        // The watches have ended, so the button works normally again.
        assertFalse(hub.press(Button.VOLUME_UP))
    }

    @Test
    fun releaseFollowsTheChoiceMadeOnPress() {
        watch("/button/volume_up/events") {
            hub.press(Button.VOLUME_UP)
            hub.setGrabbed(Button.VOLUME_UP, true)
            assertFalse(hub.press(Button.VOLUME_UP))
            assertFalse(hub.release(Button.VOLUME_UP, 1))

            assertTrue(hub.press(Button.VOLUME_UP))
            hub.setOnline(false)
            assertTrue(hub.release(Button.VOLUME_UP, 1))
        }
    }

    @Test
    fun goingOfflineReleasesGrabs() {
        vfs.write("/button/volume_down/grab", content = "true")
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/button/volume_down/grab"))

        hub.setOnline(false)

        assertEquals(VfsOutput.Text("false\n"), vfs.read("/button/volume_down/grab"))
        assertFalse(hub.press(Button.VOLUME_DOWN))
    }

    @Test
    fun invalidGrabIsRejected() {
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/button/volume_up/grab", content = "yes")
        }
    }

    @Test
    fun cameraCanBeUnsupported() {
        val noCamera = VirtualFileSystem(listOf(ButtonProvider(hub, cameraSupported = false)))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            noCamera.read("/button/camera/grab")
        }
    }

    @Test
    fun writingAndWatchingNeedAccessibility() {
        val denied = VirtualFileSystem(listOf(ButtonProvider(hub)), PermissionChecker { false })
        assertEquals(VfsOutput.Text("false\n"), denied.read("/button/volume_up/grab"))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            denied.write("/button/volume_up/grab", content = "true")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            denied.watch("/button/events", onValue = {}, registerCancel = {})
        }
    }
}
