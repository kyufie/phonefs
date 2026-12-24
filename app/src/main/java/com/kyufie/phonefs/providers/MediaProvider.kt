package com.kyufie.phonefs.providers

import android.content.Context
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WritableFileNode

enum class MediaState(val wireName: String) {
    PLAYING("playing"),
    PAUSED("paused"),
    STOPPED("stopped"),
    NONE("none")
}

enum class MediaCommand(val wireName: String) {
    PLAY("play"),
    PAUSE("pause"),
    NEXT("next"),
    PREVIOUS("previous")
}

/** The selected media session as last published by its app. Times are in media milliseconds. */
data class MediaSnapshot(
    val state: MediaState,
    val packageName: String,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long? = null,
    val positionMs: Long? = null,
    /** When [positionMs] was true, on the [MediaSource.elapsedRealtimeMs] clock; 0 if unknown. */
    val positionUpdateTimeMs: Long = 0L,
    val speed: Float? = null,
    /** Whether the position is advancing (playing, fast-forwarding or rewinding). */
    val isMoving: Boolean = false,
    val canSeek: Boolean = false
) {
    fun estimatedPositionMs(nowMs: Long): Long? {
        val position = positionMs ?: return null
        val elapsed = if (isMoving && positionUpdateTimeMs > 0) nowMs - positionUpdateTimeMs else 0L
        val estimate = position + (elapsed * (speed ?: 0f).toDouble()).toLong()
        return estimate.coerceIn(0L, durationMs ?: Long.MAX_VALUE)
    }
}

interface MediaSource {
    /** The selected session, or null when there is none. */
    fun snapshot(): MediaSnapshot?
    fun watch(onChanged: () -> Unit): () -> Unit

    /** Returns false when there is no session. */
    fun seekTo(positionMs: Long): Boolean

    /** Returns false when there is no session. */
    fun send(command: MediaCommand): Boolean
    fun elapsedRealtimeMs(): Long
}

/** The first playing session in priority order, or the first session if none is playing. */
internal fun <T> selectMediaSession(sessions: List<T>, isPlaying: (T) -> Boolean): T? =
    sessions.firstOrNull(isPlaying) ?: sessions.firstOrNull()

/**
 * Exposes the current media session under `/media`.
 */
class MediaProvider(
    private val source: MediaSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidMediaSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerFile(
            "/media/state",
            watchableNode("Playback state (playing, paused, stopped, none)") {
                (it?.state ?: MediaState.NONE).wireName
            }
        )
        registry.registerFile("/media/title", watchableNode("Track title, with backslashes and control characters escaped") { it?.title.escaped() })
        registry.registerFile("/media/artist", watchableNode("Track artist, with backslashes and control characters escaped") { it?.artist.escaped() })
        registry.registerFile("/media/album", watchableNode("Track album, with backslashes and control characters escaped") { it?.album.escaped() })
        registry.registerFile(
            "/media/app",
            watchableNode("Package name of the media app") { it?.packageName.orEmpty() }
        )
        registry.registerFile(
            "/media/duration_ms",
            watchableNode("Track length in milliseconds of media time, empty if unknown") {
                it?.durationMs?.toString().orEmpty()
            }
        )
        registry.registerFile(
            "/media/speed",
            watchableNode("Playback speed reported by the app (e.g. 1.0, 1.5)") {
                it?.speed?.toString().orEmpty()
            }
        )
        registry.registerFile("/media/position_ms", PositionNode())
        registry.registerFile("/media/control", ControlNode())
    }

    // escapeTsv leaves the C1 controls (U+0080..U+009F), which terminals may also interpret.
    private fun String?.escaped(): String =
        NotificationFormat.escapeTsv(orEmpty()).replace(C1_CONTROLS) {
            "\\x" + it.value.single().code.toString(16)
        }

    private companion object {
        val C1_CONTROLS = Regex("[\\u0080-\\u009F]")
    }

    private abstract class MediaNode(override val doc: String) : FileNode {
        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.NOTIFICATION_LISTENER)
    }

    private fun watchableNode(doc: String, value: (MediaSnapshot?) -> String): FileNode =
        object : MediaNode(doc) {
            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)

            override fun read(): String = "${value(source.snapshot())}\n"

            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                val lock = Any()
                return synchronized(lock) {
                    var lastEmitted: String? = null
                    val unsubscribe = source.watch {
                        synchronized(lock) {
                            val current = read()
                            if (current != lastEmitted) {
                                lastEmitted = current
                                emit(current)
                            }
                        }
                    }
                    lastEmitted = read()
                    unsubscribe
                }
            }
        }

    private inner class PositionNode :
        MediaNode("Estimated position in milliseconds of media time. Write to seek"),
        WritableFileNode<Int> {

        override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE)

        override fun read(): String {
            val position = source.snapshot()?.estimatedPositionMs(source.elapsedRealtimeMs())
            return "${position?.toString().orEmpty()}\n"
        }

        override fun validateInput(content: String): Int =
            ValueParsers.integer("position", minimum = 0)(content)

        override fun writeValue(value: Int) {
            val snapshot = source.snapshot() ?: throw noSession()
            if (!snapshot.canSeek) {
                throw ProviderException.InvalidValueException("The media app does not support seeking")
            }
            val duration = snapshot.durationMs
            if (duration != null && value > duration) {
                throw ProviderException.InvalidValueException(
                    "position out of range ($value): expected 0..$duration"
                )
            }
            if (!source.seekTo(value.toLong())) throw noSession()
        }
    }

    private inner class ControlNode : MediaNode("Control media playback") {
        override val capabilities = setOf(VfsOperation.ACTION)

        override val actionArgs = listOf(
            ActionArg(
                name = "command",
                type = ArgType.Choice(MediaCommand.entries.map { it.wireName }),
                required = true,
                doc = "Playback command"
            )
        )

        override fun read(): String = throw UnsupportedOperationException("Media control is action-only")

        override fun action(args: ActionArgs): ActionOutput {
            val name = args.string("command")
            val command = MediaCommand.entries.first { it.wireName == name }
            if (!source.send(command)) throw noSession()
            return ActionOutput.Text("")
        }
    }

    private fun noSession() = ProviderException.InvalidValueException("No active media session")
}
