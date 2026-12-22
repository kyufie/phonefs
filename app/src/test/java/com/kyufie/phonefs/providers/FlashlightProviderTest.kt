package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class FlashlightProviderTest {

    private class FakeFlashlightSource(
        private val units: List<FlashUnit>
    ) : FlashlightSource {

        val states = ConcurrentHashMap<String, FlashState>()
        private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<() -> Unit>>()

        init {
            for ((id) in units) {
                states[id] = FlashState(available = true, enabled = false, strength = 0)
            }
        }

        override fun listUnits(): List<FlashUnit> = units

        override fun getState(id: String): FlashState {
            return states[id] ?: FlashState(available = false, enabled = false, strength = 0)
        }

        override fun setEnabled(id: String, enabled: Boolean) {
            val unit = units.first { it.id == id }
            val current = getState(id)
            if (!current.available) {
                throw IllegalStateException("Flashlight '$id' is unavailable")
            }
            val nextStrength = if (enabled) {
                if (unit.maxStrength > 1) 1 else 1
            } else {
                0
            }
            states[id] = current.copy(enabled = enabled, strength = nextStrength)
            listeners[id]?.forEach { it() }
        }

        override fun setStrength(id: String, strength: Int) {
            val current = getState(id)
            if (!current.available) {
                throw IllegalStateException("Flashlight '$id' is unavailable")
            }
            states[id] = if (strength == 0) {
                current.copy(enabled = false, strength = 0)
            } else {
                current.copy(enabled = true, strength = strength)
            }
            listeners[id]?.forEach { it() }
        }

        override fun watchState(id: String, onChanged: () -> Unit): () -> Unit {
            val list = listeners.getOrPut(id) { CopyOnWriteArrayList() }
            list.add(onChanged)
            return { list.remove(onChanged) }
        }

        fun updateExternal(id: String, state: FlashState) {
            states[id] = state
            listeners[id]?.forEach { it() }
        }
    }

    private fun createVfs(source: FakeFlashlightSource): VirtualFileSystem {
        return VirtualFileSystem(listOf(FlashlightProvider(source)))
    }

    @Test
    fun `registers default back and front units deduplicating multiple back cameras`() {
        val source = FakeFlashlightSource(
            listOf(
                FlashUnit(id = "0", facing = FlashFacing.BACK, maxStrength = 5),
                FlashUnit(id = "2", facing = FlashFacing.BACK, maxStrength = 5),
                FlashUnit(id = "1", facing = FlashFacing.FRONT, maxStrength = 1)
            )
        )
        val vfs = createVfs(source)

        val rootEntries = vfs.list("/flashlight").map { it.name }.toSet()
        assertEquals(setOf("default", "back", "front"), rootEntries)

        assertEquals("false\n", vfs.read("/flashlight/default/enabled"))
        assertEquals("true\n", vfs.read("/flashlight/default/available"))
        assertEquals("0\n", vfs.read("/flashlight/default/strength"))
        assertEquals("5\n", vfs.read("/flashlight/default/max_strength"))

        vfs.write("/flashlight/back/enabled", "/", "true\n")
        assertEquals("true\n", vfs.read("/flashlight/default/enabled"))
        assertEquals("true\n", vfs.read("/flashlight/back/enabled"))
        assertEquals("false\n", vfs.read("/flashlight/front/enabled"))
    }

    @Test
    fun `enabled accepts true false 1 0 and rejects invalid values`() {
        val source = FakeFlashlightSource(
            listOf(FlashUnit(id = "0", facing = FlashFacing.BACK, maxStrength = 1))
        )
        val vfs = createVfs(source)

        vfs.write("/flashlight/default/enabled", "/", "1")
        assertEquals("true\n", vfs.read("/flashlight/default/enabled"))

        vfs.write("/flashlight/default/enabled", "/", "0")
        assertEquals("false\n", vfs.read("/flashlight/default/enabled"))

        assertThrows(VfsException.InvalidValueException::class.java) {
            vfs.write("/flashlight/default/enabled", "/", "maybe")
        }
    }

    @Test
    fun `strength turns on at level and 0 turns off`() {
        val source = FakeFlashlightSource(
            listOf(FlashUnit(id = "0", facing = FlashFacing.BACK, maxStrength = 4))
        )
        val vfs = createVfs(source)

        vfs.write("/flashlight/default/strength", "/", "3\n")
        assertEquals("true\n", vfs.read("/flashlight/default/enabled"))
        assertEquals("3\n", vfs.read("/flashlight/default/strength"))

        vfs.write("/flashlight/default/strength", "/", "0")
        assertEquals("false\n", vfs.read("/flashlight/default/enabled"))
        assertEquals("0\n", vfs.read("/flashlight/default/strength"))

        assertThrows(VfsException.InvalidValueException::class.java) {
            vfs.write("/flashlight/default/strength", "/", "5")
        }
        assertThrows(VfsException.InvalidValueException::class.java) {
            vfs.write("/flashlight/default/strength", "/", "-1")
        }
    }

    @Test
    fun `fixed brightness unit marks strength and max_strength unsupported`() {
        val source = FakeFlashlightSource(
            listOf(FlashUnit(id = "0", facing = FlashFacing.BACK, maxStrength = 1))
        )
        val vfs = createVfs(source)

        assertEquals("false\n", vfs.read("/flashlight/default/enabled"))
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/flashlight/default/strength")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.write("/flashlight/default/strength", "/", "1")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/flashlight/default/max_strength")
        }

        val readme = vfs.read("/flashlight/default/README")
        assertTrue(readme.contains("enabled"))
        assertTrue(readme.contains("available"))
        assertTrue(readme.contains("strength"))
        assertTrue(readme.contains("max_strength"))
    }

    @Test
    fun `device without flash registers unsupported default unit`() {
        val source = FakeFlashlightSource(emptyList())
        val vfs = createVfs(source)

        assertEquals(listOf("default"), vfs.list("/flashlight").map { it.name })
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/flashlight/default/enabled")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/flashlight/default/available")
        }
        val readme = vfs.read("/flashlight/default/README")
        assertTrue(readme.contains("enabled"))
    }

    @Test
    fun `watch emits changes on enabled and available`() {
        val source = FakeFlashlightSource(
            listOf(FlashUnit(id = "0", facing = FlashFacing.BACK, maxStrength = 4))
        )
        val vfs = createVfs(source)

        val latch = CountDownLatch(1)
        val received = mutableListOf<String>()
        val future = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/flashlight/default/enabled",
                once = true,
                onValue = {
                    received.add(it)
                    latch.countDown()
                },
                registerCancel = {}
            )
        }

        Thread.sleep(50)
        source.updateExternal("0", FlashState(available = true, enabled = true, strength = 2))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        future.get(2, TimeUnit.SECONDS)
        assertEquals(listOf("true\n"), received)
    }
}
