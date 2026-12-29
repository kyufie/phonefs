package com.kyufie.phonefs.vfs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AccessScopeTest {

    private fun file(value: String) = object :
        ReadableFileNode<String>,
        WritableFileNode<String>,
        WatchableFileNode<String>,
        ActionFileNode {
        override val doc = "doc"
        override val outputFormat = OutputFormats.Line()
        override fun readValue() = value
        override fun validateInput(content: String) = content
        override fun writeValue(value: String) = Unit
        override fun subscribe(emit: (String) -> Unit): () -> Unit = {}
        override fun action(args: ActionArgs): ActionOutput = ActionOutput.Text(value)
    }

    private val vfs = VirtualFileSystem(listOf(object : VfsDriver {
        override fun register(registry: VfsRegistry) {
            registry.registerFile("/camera/capture", file("photo"))
            registry.registerFile("/camera2/capture", file("other"))
            registry.registerFile("/battery/capacity", file("80"))
            registry.registerFile("/battery/status", file("full"))
        }
    }))

    private fun scoped(value: String) = vfs.restrictedTo(AccessScope.parse(value)!!)

    private fun assertDenied(block: () -> Unit) {
        assertThrows(VfsException.PermissionDeniedException::class.java) { block() }
    }

    @Test
    fun `parse rejects malformed values`() {
        for (value in listOf("", "true", "r", "r:", "r:battery", "o:/battery", "R:/a", "r:/a,", "r:/a/..", "r:/a,b")) {
            assertNull(value, AccessScope.parse(value))
        }
        assertNotNull(AccessScope.parse("r:/, rwx:/camera/"))
    }

    @Test
    fun `grants cover whole segments and only their operations`() {
        val view = scoped("r:/camera")
        assertEquals(VfsOutput.Text("photo\n"), view.read("/camera/capture"))
        assertDenied { view.read("/camera2/capture") }
        assertDenied { view.read("/camera/../battery/status") }
        assertDenied { view.write("/camera/capture", content = "1") }
        assertDenied { view.action("/camera/capture") }
    }

    @Test
    fun `grants add up`() {
        val view = scoped("r:/battery,w:/battery/capacity")
        assertEquals(VfsOutput.Text("80\n"), view.read("/battery/capacity"))
        view.write("/battery/capacity", content = "1")
        assertDenied { view.write("/battery/status", content = "1") }
    }

    @Test
    fun `only granted branches and their READMEs are visible`() {
        val view = scoped("r:/battery/capacity")
        assertEquals(listOf("battery"), view.list("/").map { it.name })
        assertEquals(listOf("README", "capacity"), view.list("/battery").map { it.name })
        assertNotNull(view.read("/battery/README"))
        assertDenied { view.read("/battery/status") }
        assertDenied { view.read("/camera/README") }
        assertDenied { view.list("/camera") }
        assertDenied { view.read("/nothing") }
    }

    @Test
    fun `unscoped view is unchanged`() {
        assertEquals(listOf("battery", "camera", "camera2"), vfs.list("/").map { it.name })
        assertEquals(VfsOutput.Text("other\n"), vfs.read("/camera2/capture"))
    }
}
