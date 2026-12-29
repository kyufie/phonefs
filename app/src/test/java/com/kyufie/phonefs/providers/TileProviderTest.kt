package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TileProviderTest {

    private val hub = TileHub(clock = { 42L }).apply { setOnline(true) }
    /** Runs [onSubscribed] as soon as a node subscribes, so watches need no extra threads. */
    private class TriggeringSource(private val hub: TileHub) : TileSource by hub {
        var onSubscribed: () -> Unit = {}

        override fun watchConfig(onChanged: () -> Unit): () -> Unit =
            hub.watchConfig(onChanged).also { onSubscribed() }

        override fun watchClicks(onClick: (TileClick) -> Unit): () -> Unit =
            hub.watchClicks(onClick).also { onSubscribed() }
    }

    private val source = TriggeringSource(hub)
    private val vfs = VirtualFileSystem(listOf(TileProvider(source)))

    /** Watches [path], runs [trigger] once subscribed, and returns everything emitted. */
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
    fun defaultsAreExposed() {
        assertEquals(VfsOutput.Text("PhoneFS 2\n"), vfs.read("/tile/2/label"))
        assertEquals(VfsOutput.Text("\n"), vfs.read("/tile/2/subtitle"))
        assertEquals(VfsOutput.Text("inactive\n"), vfs.read("/tile/2/state"))
        assertEquals(VfsOutput.Text("default\n"), vfs.read("/tile/2/icon"))
    }

    @Test
    fun writesUpdateOnlyTheTargetTile() {
        vfs.write("/tile/1/label", content = "Desk lamp")
        vfs.write("/tile/1/subtitle", content = "Office")
        vfs.write("/tile/1/state", content = "active")
        vfs.write("/tile/1/icon", content = "lightbulb")

        assertEquals(
            TileConfig("Desk lamp", "Office", TileState.ACTIVE, TileIcon.LIGHTBULB),
            hub.config(1)
        )
        assertEquals(VfsOutput.Text("PhoneFS 2\n"), vfs.read("/tile/2/label"))

        vfs.write("/tile/1/subtitle", content = "")
        assertEquals(VfsOutput.Text("\n"), vfs.read("/tile/1/subtitle"))
    }

    @Test
    fun choicesIgnoreCase() {
        vfs.write("/tile/1/state", content = "ACTIVE")
        assertEquals(VfsOutput.Text("active\n"), vfs.read("/tile/1/state"))
    }

    @Test
    fun invalidWritesAreRejected() {
        for ((node, value) in listOf(
            "label" to "  ",
            "label" to "two\nlines",
            "subtitle" to "a\tb",
            "state" to "on",
            "icon" to "rocket"
        )) {
            assertThrows(ProviderException.InvalidValueException::class.java) {
                vfs.write("/tile/1/$node", content = value)
            }
        }
        assertEquals(TileConfig("PhoneFS 1"), hub.config(1))
    }

    @Test
    fun subtitleCanBeUnsupported() {
        val old = VirtualFileSystem(listOf(TileProvider(hub, subtitleSupported = false)))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            old.read("/tile/1/subtitle")
        }
    }

    @Test
    fun goingOfflineRestoresDefaults() {
        vfs.write("/tile/3/label", content = "Temporary")
        vfs.write("/tile/3/state", content = "active")

        hub.setOnline(false)

        assertEquals(TileConfig("PhoneFS 3"), hub.config(3))
    }

    @Test
    fun tapsAreDroppedWhenOfflineOrUnavailable() {
        val clicks = mutableListOf<TileClick>()
        hub.watchClicks { clicks.add(it) }

        hub.setOnline(false)
        hub.click(1)
        hub.setOnline(true)
        vfs.write("/tile/1/state", content = "unavailable")
        hub.click(1)

        assertTrue(clicks.isEmpty())
    }

    @Test
    fun tapDoesNotChangeState() {
        hub.click(1)
        assertEquals(TileState.INACTIVE, hub.config(1).state)
    }

    @Test
    fun eventsNodesReportTaps() {
        val own = watch("/tile/2/events") {
            hub.click(1)
            hub.click(2)
            hub.click(2)
        }
        assertEquals(List(2) { "click\t42\n" }, own)

        val all = watch("/tile/events") {
            hub.click(1)
            hub.click(4)
        }
        assertEquals(listOf("click\t1\t42\n", "click\t4\t42\n"), all)
    }

    @Test
    fun configWatchEmitsOnlyChanges() {
        val values = watch("/tile/1/state") {
            vfs.write("/tile/1/state", content = "inactive")
            vfs.write("/tile/1/label", content = "Other node")
            vfs.write("/tile/1/state", content = "active")
        }
        assertEquals(listOf("active\n"), values)
    }
}
