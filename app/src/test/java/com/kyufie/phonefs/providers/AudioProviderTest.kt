package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioProviderTest {

    private class FakeAudioSource : AudioSource {
        var currentRingerMode: RingerMode = RingerMode.NORMAL
        var currentAudioMode: AudioMode = AudioMode.NORMAL
        var currentMicrophoneMute: Boolean = false
        var currentMusicActive: Boolean = false
        var currentOutputs: List<AudioOutputDevice> = listOf(
            AudioOutputDevice(id = 1, type = "built_in_speaker", name = "Phone"),
            AudioOutputDevice(id = 2, type = "bluetooth_a2dp", name = "Pixel Buds\tPro")
        )
        var unsupportedStreams: Set<AudioStream> = emptySet()

        val volumes = AudioStream.entries.associateWith { 5 }.toMutableMap()
        val minVolumes = AudioStream.entries.associateWith {
            if (it == AudioStream.VOICE_CALL) 1 else 0
        }.toMutableMap()
        val maxVolumes = AudioStream.entries.associateWith { 15 }.toMutableMap()
        val muted = AudioStream.entries.associateWith { false }.toMutableMap()

        private val streamListeners = CopyOnWriteArrayList<() -> Unit>()
        private val ringerListeners = CopyOnWriteArrayList<() -> Unit>()
        private val modeListeners = CopyOnWriteArrayList<() -> Unit>()
        private val micMuteListeners = CopyOnWriteArrayList<() -> Unit>()
        private val outputListeners = CopyOnWriteArrayList<() -> Unit>()
        var unsubscribedCount = 0

        override fun isStreamSupported(stream: AudioStream): Boolean = stream !in unsupportedStreams

        override fun getStreamVolume(stream: AudioStream): Int = volumes.getValue(stream)

        override fun setStreamVolume(stream: AudioStream, volume: Int) {
            volumes[stream] = volume
            streamListeners.forEach { it() }
        }

        override fun getStreamMinVolume(stream: AudioStream): Int = minVolumes.getValue(stream)

        override fun getStreamMaxVolume(stream: AudioStream): Int = maxVolumes.getValue(stream)

        override fun isStreamMuted(stream: AudioStream): Boolean = muted.getValue(stream)

        override fun setStreamMuted(stream: AudioStream, muted: Boolean) {
            this.muted[stream] = muted
            streamListeners.forEach { it() }
        }

        override fun adjustStream(stream: AudioStream, direction: AudioAdjustDirection) {
            val min = getStreamMinVolume(stream)
            val max = getStreamMaxVolume(stream)
            when (direction) {
                AudioAdjustDirection.UP -> volumes[stream] = (getStreamVolume(stream) + 1).coerceAtMost(max)
                AudioAdjustDirection.DOWN -> volumes[stream] = (getStreamVolume(stream) - 1).coerceAtLeast(min)
                AudioAdjustDirection.MUTE -> muted[stream] = true
                AudioAdjustDirection.UNMUTE -> muted[stream] = false
                AudioAdjustDirection.TOGGLE -> muted[stream] = !isStreamMuted(stream)
            }
            streamListeners.forEach { it() }
        }

        override fun watchStreams(onChanged: () -> Unit): () -> Unit =
            registerListener(streamListeners, onChanged)

        override fun getRingerMode(): RingerMode = currentRingerMode

        override fun setRingerMode(mode: RingerMode) {
            currentRingerMode = mode
            ringerListeners.forEach { it() }
        }

        override fun watchRingerMode(onChanged: () -> Unit): () -> Unit =
            registerListener(ringerListeners, onChanged)

        override fun getAudioMode(): AudioMode = currentAudioMode

        fun updateAudioMode(mode: AudioMode) {
            currentAudioMode = mode
            modeListeners.forEach { it() }
        }

        override fun watchAudioMode(onChanged: () -> Unit): () -> Unit =
            registerListener(modeListeners, onChanged)

        override fun isMicrophoneMute(): Boolean = currentMicrophoneMute

        override fun setMicrophoneMute(muted: Boolean) {
            currentMicrophoneMute = muted
            micMuteListeners.forEach { it() }
        }

        override fun watchMicrophoneMute(onChanged: () -> Unit): () -> Unit =
            registerListener(micMuteListeners, onChanged)

        override fun isMusicActive(): Boolean = currentMusicActive

        override fun getOutputDevices(): List<AudioOutputDevice> = currentOutputs

        fun updateOutputDevices(newOutputs: List<AudioOutputDevice>) {
            currentOutputs = newOutputs
            outputListeners.forEach { it() }
        }

        override fun watchOutputDevices(onChanged: () -> Unit): () -> Unit =
            registerListener(outputListeners, onChanged)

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

    private fun createVfs(
        source: FakeAudioSource,
        granted: Set<String> = setOf(VfsPermissions.ACCESS_NOTIFICATION_POLICY.id)
    ): VirtualFileSystem {
        return VirtualFileSystem(
            drivers = listOf(AudioProvider(source)),
            permissionChecker = PermissionChecker { it.id in granted }
        )
    }

    @Test
    fun `reads and writes ringer mode with notification policy permission`() {
        val source = FakeAudioSource()
        val vfs = createVfs(source)

        assertEquals(VfsOutput.Text("normal\n"), vfs.read("/audio/ringer_mode"))

        vfs.write("/audio/ringer_mode", "/", "vibrate\n")
        assertEquals(VfsOutput.Text("vibrate\n"), vfs.read("/audio/ringer_mode"))

        vfs.write("/audio/ringer_mode", "/", "silent")
        assertEquals(VfsOutput.Text("silent\n"), vfs.read("/audio/ringer_mode"))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/audio/ringer_mode", "/", "loud")
        }
    }

    @Test
    fun `writing ringer mode requires notification policy permission while read does not`() {
        val source = FakeAudioSource()
        val vfs = createVfs(source, granted = emptySet())

        assertEquals(VfsOutput.Text("normal\n"), vfs.read("/audio/ringer_mode"))
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfs.write("/audio/ringer_mode", "/", "vibrate")
        }
    }

    @Test
    fun `reads and watches audio mode, microphone mute, music active, and outputs`() {
        val source = FakeAudioSource()
        val vfs = createVfs(source)

        assertEquals(VfsOutput.Text("normal\n"), vfs.read("/audio/mode"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/audio/microphone_mute"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/audio/music_active"))
        assertEquals(
            VfsOutput.Text("1\tbuilt_in_speaker\tPhone\n2\tbluetooth_a2dp\tPixel Buds\\tPro\n"),
            vfs.read("/audio/outputs")
        )

        vfs.write("/audio/microphone_mute", "/", "true")
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/audio/microphone_mute"))

        source.currentMusicActive = true
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/audio/music_active"))

        val outputs = mutableListOf<String>()
        val outputsRegistered = CountDownLatch(1)
        val outputsFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/audio/outputs",
                cwd = "/",
                once = true,
                onValue = { outputs.add(it) },
                registerCancel = { outputsRegistered.countDown() }
            )
        }
        assertTrue(outputsRegistered.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        source.updateOutputDevices(emptyList())
        assertEquals(WatchStopReason.COMPLETED, outputsFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf(""), outputs)

        val modes = mutableListOf<String>()
        val modeRegistered = CountDownLatch(1)
        val modeFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/audio/mode",
                cwd = "/",
                once = true,
                onValue = { modes.add(it) },
                registerCancel = { modeRegistered.countDown() }
            )
        }
        assertTrue(modeRegistered.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        source.updateAudioMode(AudioMode.IN_CALL)
        assertEquals(WatchStopReason.COMPLETED, modeFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("in_call\n"), modes)

        assertEquals(2, source.unsubscribedCount)
    }

    @Test
    fun `reads, writes, adjusts, and watches stream volume and mute`() {
        val source = FakeAudioSource()
        val vfs = createVfs(source)

        assertEquals(VfsOutput.Text("5\n"), vfs.read("/audio/stream/music/volume"))
        assertEquals(VfsOutput.Text("0\n"), vfs.read("/audio/stream/music/min_volume"))
        assertEquals(VfsOutput.Text("15\n"), vfs.read("/audio/stream/music/max_volume"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/audio/stream/music/muted"))

        vfs.write("/audio/stream/music/volume", "/", "10")
        assertEquals(VfsOutput.Text("10\n"), vfs.read("/audio/stream/music/volume"))

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/audio/stream/music/volume", "/", "16")
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.write("/audio/stream/voice_call/volume", "/", "0")
        }

        vfs.write("/audio/stream/music/muted", "/", "true")
        assertEquals(VfsOutput.Text("true\n"), vfs.read("/audio/stream/music/muted"))

        vfs.action("/audio/stream/music/adjust", rawArgs = listOf("direction=toggle"))
        assertEquals(VfsOutput.Text("false\n"), vfs.read("/audio/stream/music/muted"))

        val volEvents = mutableListOf<String>()
        val volRegistered = CountDownLatch(1)
        val volFuture = CompletableFuture.supplyAsync {
            vfs.watch(
                rawPath = "/audio/stream/music/volume",
                cwd = "/",
                once = true,
                onValue = { volEvents.add(it) },
                registerCancel = { volRegistered.countDown() }
            )
        }
        assertTrue(volRegistered.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        vfs.action("/audio/stream/music/adjust", rawArgs = listOf("direction=up"))
        assertEquals(WatchStopReason.COMPLETED, volFuture.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("11\n"), volEvents)
    }

    @Test
    fun `unsupported stream throws UnsupportedNodeException`() {
        val source = FakeAudioSource().apply {
            unsupportedStreams = setOf(AudioStream.ACCESSIBILITY)
        }
        val vfs = createVfs(source)

        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.read("/audio/stream/accessibility/volume")
        }
        assertThrows(VfsException.UnsupportedNodeException::class.java) {
            vfs.action("/audio/stream/accessibility/adjust", rawArgs = listOf("direction=up"))
        }
    }

    @Test
    fun `generates audio and stream READMEs`() {
        val source = FakeAudioSource()
        val vfs = createVfs(source)

        val rootReadme = (vfs.read("/audio/README") as VfsOutput.Text).text
        assertTrue(rootReadme.contains("ringer_mode"))
        assertTrue(rootReadme.contains("access_notification_policy"))
        assertTrue(rootReadme.contains("outputs"))

        val streamReadme = (vfs.read("/audio/stream/music/README") as VfsOutput.Text).text
        assertTrue(streamReadme.contains("volume"))
        assertTrue(streamReadme.contains("int(0..15)"))
        assertTrue(streamReadme.contains("adjust"))
    }
}
