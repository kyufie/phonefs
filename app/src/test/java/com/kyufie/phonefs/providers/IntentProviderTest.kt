package com.kyufie.phonefs.providers

import android.content.Intent
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentProviderTest {
    private class FakeIntentSource : IntentSource {
        var lastActivitySpec: IntentSpec? = null
        var lastBroadcastSpec: IntentSpec? = null
        var lastServiceCall: Pair<IntentSpec, Boolean>? = null
        var lastResolveSpec: IntentSpec? = null
        var lastLaunchedPackage: String? = null
        var lastOpenUriCall: OpenUriCall? = null
        var resolvedComponent: String? = "com.example.app/.MainActivity"

        data class OpenUriCall(
            val uri: String,
            val type: String?,
            val packageName: String?,
            val writable: Boolean
        )

        override fun startActivity(spec: IntentSpec) {
            lastActivitySpec = spec
        }

        override fun sendBroadcast(spec: IntentSpec) {
            lastBroadcastSpec = spec
        }

        override fun startService(spec: IntentSpec, foreground: Boolean) {
            lastServiceCall = spec to foreground
        }

        override fun resolveActivity(spec: IntentSpec): String? {
            lastResolveSpec = spec
            return resolvedComponent
        }

        override fun launchApp(packageName: String) {
            lastLaunchedPackage = packageName
        }

        override fun openUri(uri: String, type: String?, packageName: String?, writable: Boolean) {
            lastOpenUriCall = OpenUriCall(uri, type, packageName, writable)
        }
    }

    private fun createVfs(
        source: FakeIntentSource = FakeIntentSource(),
        overlayGranted: Boolean = true
    ): VirtualFileSystem {
        val checker = PermissionChecker { perm ->
            when (perm) {
                VfsPermissions.SYSTEM_ALERT_WINDOW -> overlayGranted
                else -> true
            }
        }
        return VirtualFileSystem(listOf(IntentProvider(source)), permissionChecker = checker)
    }

    @Test
    fun `registers all intent nodes and renders README`() {
        val vfs = createVfs()
        val entries = vfs.list("/intent").map { it.name }.toSet()
        assertEquals(
            setOf(
                "start_activity",
                "send_broadcast",
                "start_service",
                "resolve",
                "launch_app",
                "open_uri",
                "README"
            ),
            entries
        )
        val readme = (vfs.read("/intent/README") as VfsOutput.Text).text
        assertTrue(readme.contains("start_activity"))
        assertTrue(readme.contains("open_uri"))
        assertTrue(readme.contains("system_alert_window"))
    }

    @Test
    fun `start_activity requires system_alert_window permission`() {
        val source = FakeIntentSource()
        val vfs = createVfs(source, overlayGranted = false)
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.action(
                "/intent/start_activity",
                rawArgs = listOf("action=android.intent.action.VIEW", "data=https://example.com")
            )
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.action("/intent/launch_app", rawArgs = listOf("package=com.example.app"))
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.action("/intent/open_uri", rawArgs = listOf("uri=https://example.com"))
        }
    }

    @Test
    fun `start_activity parses component categories flags and json extras`() {
        val source = FakeIntentSource()
        val vfs = createVfs(source)
        val output = vfs.action(
            "/intent/start_activity",
            rawArgs = listOf(
                "action=android.intent.action.SEND",
                "type=text/plain",
                "component=com.example.app/.ShareActivity",
                "category=android.intent.category.DEFAULT,android.intent.category.BROWSABLE",
                "flags=clear_top,0x20000000",
                """extras={"text":"hello, world","count":3,"big":9999999999,"ratio":1.5,"ok":true,"tags":["a","b"],"nums":[1,2]}"""
            )
        )
        assertEquals(ActionOutput.Ok, output)
        val spec = source.lastActivitySpec!!
        assertEquals("android.intent.action.SEND", spec.action)
        assertEquals("text/plain", spec.type)
        assertEquals(ComponentSpec("com.example.app", "com.example.app.ShareActivity"), spec.component)
        assertEquals(
            listOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
            spec.categories
        )
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP, spec.flags)
        assertEquals(IntentExtraValue.StringVal("hello, world"), spec.extras["text"])
        assertEquals(IntentExtraValue.IntVal(3), spec.extras["count"])
        assertEquals(IntentExtraValue.LongVal(9999999999L), spec.extras["big"])
        assertEquals(IntentExtraValue.DoubleVal(1.5), spec.extras["ratio"])
        assertEquals(IntentExtraValue.BoolVal(true), spec.extras["ok"])
        assertEquals(IntentExtraValue.StringListVal(listOf("a", "b")), spec.extras["tags"])
        assertEquals(IntentExtraValue.IntListVal(listOf(1, 2)), spec.extras["nums"])
    }

    @Test
    fun `send_broadcast and start_service forward specs`() {
        val source = FakeIntentSource()
        val vfs = createVfs(source)

        assertEquals(
            ActionOutput.Ok,
            vfs.action(
                "/intent/send_broadcast",
                rawArgs = listOf("action=com.example.PING", "package=com.example.app")
            )
        )
        assertEquals("com.example.PING", source.lastBroadcastSpec?.action)
        assertEquals("com.example.app", source.lastBroadcastSpec?.packageName)

        assertEquals(
            ActionOutput.Ok,
            vfs.action(
                "/intent/start_service",
                rawArgs = listOf("component=com.example.app/com.example.app.SyncService", "foreground=true")
            )
        )
        assertEquals(true, source.lastServiceCall?.second)
        assertEquals(
            ComponentSpec("com.example.app", "com.example.app.SyncService"),
            source.lastServiceCall?.first?.component
        )
    }

    @Test
    fun `resolve returns resolved component or none`() {
        val source = FakeIntentSource()
        val vfs = createVfs(source)

        assertEquals(
            ActionOutput.Text("com.example.app/.MainActivity\n"),
            vfs.action("/intent/resolve", rawArgs = listOf("action=android.intent.action.MAIN"))
        )

        source.resolvedComponent = null
        assertEquals(
            ActionOutput.Text("none\n"),
            vfs.action("/intent/resolve", rawArgs = listOf("action=com.example.UNKNOWN"))
        )
    }

    @Test
    fun `launch_app and open_uri forward arguments`() {
        val source = FakeIntentSource()
        val vfs = createVfs(source)

        assertEquals(
            ActionOutput.Ok,
            vfs.action("/intent/launch_app", rawArgs = listOf("package=com.example.app"))
        )
        assertEquals("com.example.app", source.lastLaunchedPackage)

        assertEquals(
            ActionOutput.Ok,
            vfs.action(
                "/intent/open_uri",
                rawArgs = listOf("uri=/sdcard/Download/report.pdf", "type=application/pdf", "writable=true")
            )
        )
        assertEquals(
            FakeIntentSource.OpenUriCall(
                uri = "/sdcard/Download/report.pdf",
                type = "application/pdf",
                packageName = null,
                writable = true
            ),
            source.lastOpenUriCall
        )
    }

    @Test
    fun `rejects invalid intent inputs and malformed json extras`() {
        val vfs = createVfs()

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", "component=badcomponent"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", "flags=not_a_flag"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", """extras=["not","an","object"]"""))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", """extras={"a":null}"""))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", """extras={"a":{"nested":1}}"""))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/intent/start_activity", rawArgs = listOf("action=VIEW", """extras={"a":[1,"two"]}"""))
        }
    }
}
