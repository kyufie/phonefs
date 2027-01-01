package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppProviderTest {
    private class FakeAppSource : AppSource {
        var launched: String? = null
        var apps = emptyList<LaunchableApp>()
        var events = emptyList<AppUsageEvent>()
        val queries = mutableListOf<Pair<Long, Long>>()

        override fun launch(packageName: String) {
            launched = packageName
        }

        override fun launchableApps() = apps

        override fun usageEvents(beginMillis: Long, endMillis: Long): List<AppUsageEvent> {
            queries.add(beginMillis to endMillis)
            return events
        }
    }

    private val source = FakeAppSource()
    private var now = 100_000_000L

    private fun vfs(
        denied: Set<VfsPermission> = emptySet(),
        ticker: (() -> Unit) -> () -> Unit = { {} }
    ) = VirtualFileSystem(
        listOf(AppProvider(source, { now }, ticker)),
        permissionChecker = PermissionChecker { it !in denied }
    )

    private fun VirtualFileSystem.text(path: String) = (read(path) as VfsOutput.Text).text

    private fun resumed(pkg: String, cls: String = "Main") =
        AppUsageEvent(UsageEventType.RESUMED, pkg, cls)

    private fun paused(pkg: String, cls: String = "Main") =
        AppUsageEvent(UsageEventType.PAUSED, pkg, cls)

    @Test
    fun `registers all app nodes`() {
        assertEquals(
            setOf("launch", "foreground", "launchable_packages", "README"),
            vfs().list("/app").map { it.name }.toSet()
        )
    }

    @Test
    fun `launch forwards the package`() {
        assertEquals(ActionOutput.Ok, vfs().action("/app/launch", rawArgs = listOf("package=com.example")))
        assertEquals("com.example", source.launched)
    }

    @Test
    fun `launch and foreground require their permissions`() {
        val vfs = vfs(denied = setOf(VfsPermissions.SYSTEM_ALERT_WINDOW, VfsPermissions.USAGE_ACCESS))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.action("/app/launch", rawArgs = listOf("package=com.example"))
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.read("/app/foreground")
        }
    }

    @Test
    fun `launchable_packages is sorted unique and escaped`() {
        source.apps = listOf(
            LaunchableApp("b.app", "Bee\tTab"),
            LaunchableApp("a.app", "Ay"),
            LaunchableApp("a.app", "Ay alias")
        )
        assertEquals("a.app\tAy\nb.app\tBee\\tTab\n", vfs().text("/app/launchable_packages"))
    }

    @Test
    fun `foreground follows resume and pause events`() {
        val vfs = vfs()
        assertEquals("none\n", vfs.text("/app/foreground"))

        source.events = listOf(resumed("a"), paused("a"), resumed("b"))
        assertEquals("b\n", vfs.text("/app/foreground"))

        // Closing the newer split-screen window leaves the older one.
        source.events = listOf(resumed("a"), resumed("b"), paused("b"))
        assertEquals("a\n", vfs.text("/app/foreground"))

        // Switching activities within one app.
        source.events = listOf(resumed("a", "One"), paused("a", "One"), resumed("a", "Two"))
        assertEquals("a\n", vfs.text("/app/foreground"))

        source.events = listOf(resumed("a"), AppUsageEvent(UsageEventType.DEVICE_RESET, "android", ""))
        assertEquals("none\n", vfs.text("/app/foreground"))
    }

    @Test
    fun `tracker keeps state and re-queries with an overlap`() {
        val tracker = ForegroundTracker(source) { now }
        source.events = listOf(resumed("a"))
        assertEquals("a", tracker.current())

        now += 1_000
        source.events = emptyList()
        assertEquals("a", tracker.current())
        assertEquals(100_000_000L - 10_000 to now, source.queries.last())

        source.events = listOf(resumed("a"), paused("a"))
        assertNull(tracker.current())
    }

    @Test
    fun `foreground watch emits only changes and unsubscribes`() {
        var tick: () -> Unit = {}
        var stopped = false
        val values = mutableListOf<String>()
        source.events = listOf(resumed("a"))
        val vfs = vfs(ticker = { onTick ->
            tick = onTick
            // Drive the ticks from inside subscribe, so the watch completes synchronously.
            tick()
            source.events = listOf(paused("a"), resumed("b"))
            tick()
            tick()
            ({ stopped = true })
        })

        vfs.watch("/app/foreground", once = true, onValue = { values.add(it) }, registerCancel = {})

        assertEquals(listOf("b\n"), values)
        assertEquals(true, stopped)
    }
}
