package com.kyufie.phonefs.providers

import android.content.Intent
import android.os.BatteryManager
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BatteryProviderTest {

    private class FakeBatterySource : BatterySource {
        val intProperties = mutableMapOf(
            BatteryManager.BATTERY_PROPERTY_CAPACITY to 80,
            BatteryManager.BATTERY_PROPERTY_CURRENT_NOW to 250_000,
            BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE to 220_000,
            BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER to 3_200_000
        )

        var broadcastRegistrations = 0
        val pollIntervals = CopyOnWriteArrayList<Long>()
        val activePollTasks = CopyOnWriteArrayList<() -> Unit>()
        var pollUnsubscribeCount = 0

        override fun stickyBatteryIntent(): Intent? = null

        override fun registerBatteryChanged(onChanged: (Intent?) -> Unit): () -> Unit {
            broadcastRegistrations++
            return {}
        }

        override fun getIntProperty(property: Int): Int {
            return intProperties[property] ?: Int.MIN_VALUE
        }

        override fun schedulePolling(intervalMillis: Long, task: () -> Unit): () -> Unit {
            pollIntervals.add(intervalMillis)
            activePollTasks.add(task)
            return {
                if (activePollTasks.remove(task)) {
                    pollUnsubscribeCount++
                }
            }
        }

        fun tickPollers() {
            activePollTasks.forEach { it() }
        }
    }

    @Test
    fun `reads current_now, current_average, and charge_counter`() {
        val source = FakeBatterySource()
        val vfs = VirtualFileSystem(listOf(BatteryProvider(source)))

        assertEquals(VfsOutput.Text("250000\n"), vfs.read("/battery/current_now"))
        assertEquals(VfsOutput.Text("220000\n"), vfs.read("/battery/current_average"))
        assertEquals(VfsOutput.Text("3200000\n"), vfs.read("/battery/charge_counter"))
    }

    @Test
    fun `throws UnsupportedNodeException when property returns Int MIN_VALUE`() {
        val source = FakeBatterySource().apply {
            intProperties[BatteryManager.BATTERY_PROPERTY_CURRENT_NOW] = Int.MIN_VALUE
        }
        val vfs = VirtualFileSystem(listOf(BatteryProvider(source)))

        var readFailed = false
        try {
            vfs.read("/battery/current_now")
        } catch (_: VfsException.UnsupportedNodeException) {
            readFailed = true
        }
        assertTrue(readFailed)

        var watchFailed = false
        try {
            vfs.watch("/battery/current_now", once = true, onValue = {}) {}
        } catch (_: VfsException.UnsupportedNodeException) {
            watchFailed = true
        }
        assertTrue(watchFailed)
    }

    @Test
    fun `polls current_now, current_average, and charge_counter on watch and deduplicates`() {
        val paths = listOf(
            "/battery/current_now" to BatteryManager.BATTERY_PROPERTY_CURRENT_NOW,
            "/battery/current_average" to BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE,
            "/battery/charge_counter" to BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER
        )

        for ((path, property) in paths) {
            val source = FakeBatterySource()
            val vfs = VirtualFileSystem(listOf(BatteryProvider(source)))
            val emitted = CopyOnWriteArrayList<String>()
            val secondValueLatch = CountDownLatch(1)
            val cancelRef = arrayOfNulls<() -> Unit>(1)

            val future = CompletableFuture.supplyAsync {
                vfs.watch(
                    rawPath = path,
                    onValue = { value ->
                        emitted.add(value)
                        if (emitted.size == 2) {
                            secondValueLatch.countDown()
                        }
                    },
                    registerCancel = { cancel -> cancelRef[0] = cancel }
                )
            }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (source.activePollTasks.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(1, source.activePollTasks.size)
            assertEquals(0, source.broadcastRegistrations)
            assertEquals(listOf(BatteryProvider.POLL_INTERVAL_MS), source.pollIntervals)

            // Same value as initial reading should not emit.
            source.tickPollers()
            assertTrue(emitted.isEmpty())

            // Changed value emits.
            source.intProperties[property] = 180_000
            source.tickPollers()

            // Duplicate of new value should not emit.
            source.tickPollers()

            // Second change emits.
            source.intProperties[property] = 150_000
            source.tickPollers()

            assertTrue(secondValueLatch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("180000\n", "150000\n"), emitted)

            cancelRef[0]?.invoke()
            assertEquals(WatchStopReason.CANCELLED, future.get(2, TimeUnit.SECONDS))
            assertEquals(0, source.activePollTasks.size)
            assertEquals(1, source.pollUnsubscribeCount)
        }
    }
}
