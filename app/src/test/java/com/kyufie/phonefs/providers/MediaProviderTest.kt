package com.kyufie.phonefs.providers

import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VirtualFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MediaProviderTest {

    private class FakeMediaSource(var current: MediaSnapshot? = null) : MediaSource {
        var now = 0L
        val seeks = mutableListOf<Long>()
        val commands = mutableListOf<MediaCommand>()
        val watchers = mutableListOf<() -> Unit>()

        override fun snapshot() = current
        override fun watch(onChanged: () -> Unit): () -> Unit {
            watchers.add(onChanged)
            return { watchers.remove(onChanged) }
        }

        override fun seekTo(positionMs: Long): Boolean = (current != null).also { if (it) seeks.add(positionMs) }
        override fun send(command: MediaCommand): Boolean = (current != null).also { if (it) commands.add(command) }
        override fun elapsedRealtimeMs() = now
    }

    private val playing = MediaSnapshot(
        state = MediaState.PLAYING,
        packageName = "com.example.player",
        title = "Line\none",
        durationMs = 200_000,
        positionMs = 60_000,
        positionUpdateTimeMs = 1_000,
        speed = 1.5f,
        isMoving = true,
        canSeek = true
    )

    private fun vfs(source: MediaSource) = VirtualFileSystem(listOf(MediaProvider(source)))

    @Test
    fun readsSessionValues() {
        val vfs = vfs(FakeMediaSource(playing))
        assertEquals(VfsOutput.Text("playing\n"), vfs.read("/media/state"))
        assertEquals(VfsOutput.Text("Line\\none\n"), vfs.read("/media/title"))
        assertEquals(VfsOutput.Text("200000\n"), vfs.read("/media/duration_ms"))
        assertEquals(VfsOutput.Text("1.5\n"), vfs.read("/media/speed"))
    }

    @Test
    fun escapesBackslashesAndControlCharacters() {
        val vfs = vfs(FakeMediaSource(playing.copy(title = "a\\b\t\u001b\u009b é")))
        assertEquals(VfsOutput.Text("a\\\\b\\t\\x1b\\x9b é\n"), vfs.read("/media/title"))
    }

    @Test
    fun readsEmptyAndNoneValuesWithoutSession() {
        val vfs = vfs(FakeMediaSource())
        assertEquals(VfsOutput.Text("none\n"), vfs.read("/media/state"))
        for (name in listOf("title", "artist", "album", "app")) {
            assertEquals(name, VfsOutput.Text("\n"), vfs.read("/media/$name"))
        }
        for (name in listOf("duration_ms", "position_ms", "speed")) {
            assertEquals(name, VfsOutput.Text("none\n"), vfs.read("/media/$name"))
        }
    }

    @Test
    fun extrapolatesPositionOnlyWhileMoving() {
        assertEquals(105_000L, playing.estimatedPositionMs(31_000))
        assertEquals(60_000L, playing.copy(isMoving = false).estimatedPositionMs(31_000))
        assertEquals(60_000L, playing.copy(positionUpdateTimeMs = 0).estimatedPositionMs(31_000))
        assertEquals(200_000L, playing.estimatedPositionMs(1_000_000))
        assertEquals(0L, playing.copy(speed = -10f).estimatedPositionMs(31_000))
        assertEquals(null, playing.copy(positionMs = null).estimatedPositionMs(31_000))
    }

    @Test
    fun writingPositionSeeks() {
        val source = FakeMediaSource(playing)
        vfs(source).write("/media/position_ms", content = "90000\n")
        assertEquals(listOf(90_000L), source.seeks)
    }

    @Test
    fun rejectsInvalidSeeks() {
        val cases = listOf(
            playing to "-1",
            playing to "abc",
            playing to "200001",
            playing.copy(canSeek = false) to "0",
            null to "0"
        )
        for ((snapshot, value) in cases) {
            val source = FakeMediaSource(snapshot)
            assertThrows(ProviderException.InvalidValueException::class.java) {
                vfs(source).write("/media/position_ms", content = value)
            }
            assertEquals(emptyList<Long>(), source.seeks)
        }
    }

    @Test
    fun controlSendsCommands() {
        val source = FakeMediaSource(playing)
        val vfs = vfs(source)
        MediaCommand.entries.forEach {
            assertEquals(
                com.kyufie.phonefs.vfs.ActionOutput.Ok,
                vfs.action("/media/control", rawArgs = listOf(it.wireName))
            )
        }
        assertEquals(MediaCommand.entries.toList(), source.commands)
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/media/control", rawArgs = listOf("stop"))
        }
        source.current = null
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/media/control", rawArgs = listOf("play"))
        }
    }

    @Test
    fun watchEmitsChangesOnly() {
        val source = FakeMediaSource(playing)
        val node = vfs(source)
        val values = mutableListOf<String>()
        var cancel: () -> Unit = {}
        node.watch(
            "/media/state",
            once = true,
            durationMillis = 2_000,
            onValue = { values.add(it) },
            registerCancel = { registered ->
                cancel = registered
                Thread {
                    while (source.watchers.isEmpty()) Thread.sleep(5)
                    Thread.sleep(50)
                    source.watchers.toList().forEach { it() }
                    source.current = playing.copy(state = MediaState.PAUSED)
                    source.watchers.toList().forEach { it() }
                }.start()
            }
        )
        assertEquals(listOf("paused\n"), values)
    }

    @Test
    fun requiresNotificationListener() {
        val vfs = VirtualFileSystem(
            listOf(MediaProvider(FakeMediaSource(playing))),
            PermissionChecker { false }
        )
        assertThrows(VfsException.PermissionDeniedException::class.java) { vfs.read("/media/title") }
    }

    @Test
    fun selectsFirstPlayingElseFirst() {
        assertEquals(2, selectMediaSession(listOf(1, 2, 4)) { it % 2 == 0 })
        assertEquals(1, selectMediaSession(listOf(1, 3)) { false })
        assertEquals(null, selectMediaSession(emptyList<Int>()) { true })
    }
}
