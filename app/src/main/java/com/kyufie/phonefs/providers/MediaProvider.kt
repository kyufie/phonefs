package com.kyufie.phonefs.providers

import android.content.Context
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges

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
            watchableNode(
                doc = "Playback state",
                format = STATE_FORMAT
            ) { it?.state ?: MediaState.NONE }
        )
        registry.registerFile(
            "/media/title",
            watchableNode(
                doc = "Track title",
                format = OPTIONAL_ESCAPED_LINE
            ) { it?.title }
        )
        registry.registerFile(
            "/media/artist",
            watchableNode(
                doc = "Track artist",
                format = OPTIONAL_ESCAPED_LINE
            ) { it?.artist }
        )
        registry.registerFile(
            "/media/album",
            watchableNode(
                doc = "Track album",
                format = OPTIONAL_ESCAPED_LINE
            ) { it?.album }
        )
        registry.registerFile(
            "/media/app",
            watchableNode(
                doc = "Package name of the media app",
                format = OPTIONAL_LINE
            ) { it?.packageName }
        )
        registry.registerFile(
            "/media/duration_ms",
            watchableNode(
                doc = "Track length of media time",
                format = OPTIONAL_LONG,
                unit = VfsUnit.MILLISECONDS
            ) { it?.durationMs }
        )
        registry.registerFile(
            "/media/speed",
            watchableNode(
                doc = "Playback speed multiplier reported by the app (e.g. 1.0, 1.5)",
                format = OPTIONAL_FLOAT
            ) { it?.speed }
        )
        registry.registerFile("/media/position_ms", PositionNode())
        registry.registerFile("/media/control", ControlNode())
    }

    private abstract class MediaNode(
        override val doc: String,
        override val unit: VfsUnit? = null
    ) : FileNode {
        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.NOTIFICATION_LISTENER)
    }

    private fun <T> watchableNode(
        doc: String,
        format: TextOutputFormat<T>,
        unit: VfsUnit? = null,
        selector: (MediaSnapshot?) -> T
    ): FileNode {
        val readCurrent = { selector(source.snapshot()) }
        return object : MediaNode(doc, unit), ReadableFileNode<T>, WatchableFileNode<T> {
            override val outputFormat = format

            override fun readValue(): T = readCurrent()

            override fun subscribe(emit: (T) -> Unit): () -> Unit =
                subscribeStateChanges(readCurrent, format, source::watch, emit)
        }
    }

    private inner class PositionNode :
        MediaNode("Estimated playback position in media time. Write to seek", VfsUnit.MILLISECONDS),
        ReadableFileNode<Long?>,
        WritableFileNode<Int> {

        override val outputFormat: OutputFormat<Long?> = OPTIONAL_LONG
        override val writeFormat: ArgType = ArgType.Integer(min = 0)

        override fun readValue(): Long? =
            source.snapshot()?.estimatedPositionMs(source.elapsedRealtimeMs())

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

    private inner class ControlNode :
        MediaNode("Control media playback"),
        ActionFileNode {

        override val outputFormat = OutputFormats.Ok
        override val actionArgs = listOf(
            ActionArg(
                name = "command",
                type = ArgType.Choice(MediaCommand.entries.map { it.wireName }),
                required = true,
                doc = "Playback command"
            )
        )

        override fun action(args: ActionArgs): ActionOutput {
            val name = args.string("command")
            val command = MediaCommand.entries.first { it.wireName == name }
            if (!source.send(command)) throw noSession()
            return ActionOutput.Ok
        }
    }

    private fun noSession() = ProviderException.InvalidValueException("No active media session")

    private companion object {
        val STATE_FORMAT = OutputFormats.enumChoice(MediaState.entries) { it.wireName }
        val OPTIONAL_ESCAPED_LINE = OutputFormats.Optional(OutputFormats.EscapedLine, absentToken = "")
        val OPTIONAL_LINE = OutputFormats.Optional(OutputFormats.Line(), absentToken = "")
        val OPTIONAL_LONG = OutputFormats.Optional(OutputFormats.LongInteger, absentToken = "none")
        val OPTIONAL_FLOAT = OutputFormats.Optional(OutputFormats.FloatDecimal, absentToken = "none")
    }
}
