package com.kyufie.phonefs.providers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.ValueParsers
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchableFileNode
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.subscribeStateChanges
import java.util.concurrent.Executors

enum class RingerMode(val wireName: String) {
    NORMAL("normal"),
    VIBRATE("vibrate"),
    SILENT("silent")
}

enum class AudioMode(val wireName: String) {
    NORMAL("normal"),
    RINGTONE("ringtone"),
    IN_CALL("in_call"),
    IN_COMMUNICATION("in_communication"),
    CALL_SCREENING("call_screening")
}

enum class AudioStream(
    val dirName: String,
    val androidStream: Int,
    val minSdk: Int = 24
) {
    MUSIC("music", AudioManager.STREAM_MUSIC),
    RING("ring", AudioManager.STREAM_RING),
    NOTIFICATION("notification", AudioManager.STREAM_NOTIFICATION),
    ALARM("alarm", AudioManager.STREAM_ALARM),
    VOICE_CALL("voice_call", AudioManager.STREAM_VOICE_CALL),
    SYSTEM("system", AudioManager.STREAM_SYSTEM),
    DTMF("dtmf", AudioManager.STREAM_DTMF),
    ACCESSIBILITY("accessibility", AudioManager.STREAM_ACCESSIBILITY, minSdk = Build.VERSION_CODES.O)
}

enum class AudioAdjustDirection(val wireName: String) {
    UP("up"),
    DOWN("down"),
    MUTE("mute"),
    UNMUTE("unmute"),
    TOGGLE("toggle")
}

data class AudioOutputDevice(
    val id: Int,
    val type: String,
    val name: String
)

interface AudioSource {
    fun isStreamSupported(stream: AudioStream): Boolean
    fun getStreamVolume(stream: AudioStream): Int
    fun setStreamVolume(stream: AudioStream, volume: Int)
    fun getStreamMinVolume(stream: AudioStream): Int
    fun getStreamMaxVolume(stream: AudioStream): Int
    fun isStreamMuted(stream: AudioStream): Boolean
    fun setStreamMuted(stream: AudioStream, muted: Boolean)
    fun adjustStream(stream: AudioStream, direction: AudioAdjustDirection)
    fun watchStreams(onChanged: () -> Unit): () -> Unit

    fun getRingerMode(): RingerMode
    fun setRingerMode(mode: RingerMode)
    fun watchRingerMode(onChanged: () -> Unit): () -> Unit

    fun getAudioMode(): AudioMode
    fun watchAudioMode(onChanged: () -> Unit): () -> Unit

    fun isMicrophoneMute(): Boolean
    fun setMicrophoneMute(muted: Boolean)
    fun watchMicrophoneMute(onChanged: () -> Unit): () -> Unit

    fun isMusicActive(): Boolean

    fun getOutputDevices(): List<AudioOutputDevice>
    fun watchOutputDevices(onChanged: () -> Unit): () -> Unit
}

class AndroidAudioSource(context: Context) : AudioSource {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager by lazy {
        appContext.getSystemService(AudioManager::class.java)
            ?: throw ProviderException.FailureException(
                "AudioManager is unavailable",
                IllegalStateException("AudioManager is null")
            )
    }

    override fun isStreamSupported(stream: AudioStream): Boolean {
        return Build.VERSION.SDK_INT >= stream.minSdk
    }

    override fun getStreamVolume(stream: AudioStream): Int {
        return audioManager.getStreamVolume(stream.androidStream)
    }

    override fun setStreamVolume(stream: AudioStream, volume: Int) {
        try {
            audioManager.setStreamVolume(stream.androidStream, volume, 0)
        } catch (e: SecurityException) {
            throw VfsException.PermissionDeniedException(
                "Permission denied changing volume for ${stream.dirName}: ${e.message}"
            )
        }
    }

    override fun getStreamMinVolume(stream: AudioStream): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audioManager.getStreamMinVolume(stream.androidStream)
        } else {
            0
        }
    }

    override fun getStreamMaxVolume(stream: AudioStream): Int {
        return audioManager.getStreamMaxVolume(stream.androidStream)
    }

    override fun isStreamMuted(stream: AudioStream): Boolean {
        return audioManager.isStreamMute(stream.androidStream)
    }

    override fun setStreamMuted(stream: AudioStream, muted: Boolean) {
        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        try {
            audioManager.adjustStreamVolume(stream.androidStream, direction, 0)
        } catch (e: SecurityException) {
            throw VfsException.PermissionDeniedException(
                "Permission denied changing mute state for ${stream.dirName}: ${e.message}"
            )
        }
    }

    override fun adjustStream(stream: AudioStream, direction: AudioAdjustDirection) {
        val androidDir = when (direction) {
            AudioAdjustDirection.UP -> AudioManager.ADJUST_RAISE
            AudioAdjustDirection.DOWN -> AudioManager.ADJUST_LOWER
            AudioAdjustDirection.MUTE -> AudioManager.ADJUST_MUTE
            AudioAdjustDirection.UNMUTE -> AudioManager.ADJUST_UNMUTE
            AudioAdjustDirection.TOGGLE -> AudioManager.ADJUST_TOGGLE_MUTE
        }
        try {
            audioManager.adjustStreamVolume(stream.androidStream, androidDir, 0)
        } catch (e: SecurityException) {
            throw VfsException.PermissionDeniedException(
                "Permission denied adjusting ${stream.dirName}: ${e.message}"
            )
        }
    }

    override fun watchStreams(onChanged: () -> Unit): () -> Unit {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChanged()
            }
        }
        appContext.contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            observer
        )

        val filter = IntentFilter().apply {
            addAction(ACTION_VOLUME_CHANGED)
            addAction(ACTION_STREAM_MUTE_CHANGED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        val unregisterReceiver = registerBroadcastReceiver(filter, onChanged)

        return {
            appContext.contentResolver.unregisterContentObserver(observer)
            unregisterReceiver()
        }
    }

    override fun getRingerMode(): RingerMode {
        return when (audioManager.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> RingerMode.VIBRATE
            AudioManager.RINGER_MODE_SILENT -> RingerMode.SILENT
            else -> RingerMode.NORMAL
        }
    }

    override fun setRingerMode(mode: RingerMode) {
        val raw = when (mode) {
            RingerMode.NORMAL -> AudioManager.RINGER_MODE_NORMAL
            RingerMode.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
            RingerMode.SILENT -> AudioManager.RINGER_MODE_SILENT
        }
        try {
            audioManager.ringerMode = raw
        } catch (e: SecurityException) {
            throw VfsException.PermissionDeniedException(
                "Permission denied setting ringer mode to ${mode.wireName}: ${e.message}"
            )
        }
    }

    override fun watchRingerMode(onChanged: () -> Unit): () -> Unit {
        return registerBroadcastReceiver(
            IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION),
            onChanged
        )
    }

    override fun getAudioMode(): AudioMode {
        return when (audioManager.mode) {
            AudioManager.MODE_RINGTONE -> AudioMode.RINGTONE
            AudioManager.MODE_IN_CALL -> AudioMode.IN_CALL
            AudioManager.MODE_IN_COMMUNICATION -> AudioMode.IN_COMMUNICATION
            AudioManager.MODE_CALL_SCREENING -> AudioMode.CALL_SCREENING
            else -> AudioMode.NORMAL
        }
    }

    override fun watchAudioMode(onChanged: () -> Unit): () -> Unit {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return {}
        }
        val executor = Executors.newSingleThreadExecutor()
        val listener = AudioManager.OnModeChangedListener { _ -> onChanged() }
        audioManager.addOnModeChangedListener(executor, listener)
        return {
            audioManager.removeOnModeChangedListener(listener)
            executor.shutdown()
        }
    }

    override fun isMicrophoneMute(): Boolean = audioManager.isMicrophoneMute

    override fun setMicrophoneMute(muted: Boolean) {
        audioManager.isMicrophoneMute = muted
    }

    override fun watchMicrophoneMute(onChanged: () -> Unit): () -> Unit {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return {}
        }
        return registerBroadcastReceiver(
            IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED),
            onChanged
        )
    }

    override fun isMusicActive(): Boolean = audioManager.isMusicActive

    override fun getOutputDevices(): List<AudioOutputDevice> {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { device ->
            AudioOutputDevice(
                id = device.id,
                type = mapDeviceType(device.type),
                name = device.productName?.toString().orEmpty()
            )
        }
    }

    override fun watchOutputDevices(onChanged: () -> Unit): () -> Unit {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                onChanged()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                onChanged()
            }
        }
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        return {
            audioManager.unregisterAudioDeviceCallback(callback)
        }
    }

    private fun registerBroadcastReceiver(filter: IntentFilter, onChanged: () -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                onChanged()
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        return {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    private fun mapDeviceType(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "built_in_earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "built_in_speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "line_analog"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "line_digital"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp"
        AudioDeviceInfo.TYPE_HDMI -> "hdmi"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "hdmi_arc"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb_accessory"
        AudioDeviceInfo.TYPE_DOCK -> "dock"
        AudioDeviceInfo.TYPE_FM -> "fm"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built_in_mic"
        AudioDeviceInfo.TYPE_FM_TUNER -> "fm_tuner"
        AudioDeviceInfo.TYPE_TV_TUNER -> "tv_tuner"
        AudioDeviceInfo.TYPE_TELEPHONY -> "telephony"
        AudioDeviceInfo.TYPE_AUX_LINE -> "aux_line"
        AudioDeviceInfo.TYPE_IP -> "ip"
        AudioDeviceInfo.TYPE_BUS -> "bus"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
        AudioDeviceInfo.TYPE_HEARING_AID -> "hearing_aid"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "built_in_speaker_safe"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote_submix"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi_earc"
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> "ble_broadcast"
        else -> "unknown"
    }

    private companion object {
        const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
    }
}

/**
 * Exposes audio stream volumes, ringer mode, routing mode, microphone mute, and outputs under `/audio`.
 */
class AudioProvider(
    private val source: AudioSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidAudioSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerFile(
            "/audio/ringer_mode",
            object : ReadableFileNode<RingerMode>, WatchableFileNode<RingerMode>, WritableFileNode<RingerMode> {
                override val doc = "Device ringer mode"
                override val outputFormat = RINGER_MODE_FORMAT

                override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
                    if (op == VfsOperation.WRITE) setOf(VfsPermissions.ACCESS_NOTIFICATION_POLICY) else emptySet()

                override fun readValue(): RingerMode = source.getRingerMode()

                override fun validateInput(content: String): RingerMode =
                    ValueParsers.choice("ringer mode", RingerMode.entries) { it.wireName }(content)

                override fun writeValue(value: RingerMode) = source.setRingerMode(value)

                override fun subscribe(emit: (RingerMode) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchRingerMode,
                        emit = emit
                    )
            }
        )

        registry.registerFile(
            "/audio/mode",
            object : ReadableFileNode<AudioMode>, WatchableFileNode<AudioMode> {
                override val doc = "Current audio routing mode"
                override val outputFormat = AUDIO_MODE_FORMAT

                override fun readValue(): AudioMode = source.getAudioMode()

                override fun subscribe(emit: (AudioMode) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchAudioMode,
                        emit = emit
                    )
            }
        )

        registry.registerFile(
            "/audio/microphone_mute",
            object : ReadableFileNode<Boolean>, WatchableFileNode<Boolean>, WritableFileNode<Boolean> {
                override val doc = "Whether the device microphone is muted"
                override val outputFormat = OutputFormats.Bool

                override fun readValue(): Boolean = source.isMicrophoneMute()

                override fun validateInput(content: String): Boolean =
                    ValueParsers.boolean("microphone mute")(content)

                override fun writeValue(value: Boolean) = source.setMicrophoneMute(value)

                override fun subscribe(emit: (Boolean) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchMicrophoneMute,
                        emit = emit
                    )
            }
        )

        registry.registerFile("/audio/music_active", object : ReadableFileNode<Boolean> {
            override val doc = "Whether any music or media audio is currently playing"
            override val outputFormat = OutputFormats.Bool

            override fun readValue(): Boolean = source.isMusicActive()
        })

        registry.registerFile(
            "/audio/outputs",
            object : ReadableFileNode<List<AudioOutputDevice>>, WatchableFileNode<List<AudioOutputDevice>> {
                override val doc = "Connected audio output devices"
                override val outputFormat = OUTPUT_DEVICES_FORMAT

                override fun readValue(): List<AudioOutputDevice> = source.getOutputDevices()

                override fun subscribe(emit: (List<AudioOutputDevice>) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchOutputDevices,
                        emit = emit
                    )
            }
        )

        for (stream in AudioStream.entries) {
            registerStream(registry, stream)
        }
    }

    private fun registerStream(registry: VfsRegistry, stream: AudioStream) {
        val base = "/audio/stream/${stream.dirName}"
        val supported = { source.isStreamSupported(stream) }
        val minVol = if (supported()) source.getStreamMinVolume(stream) else 0
        val maxVol = if (supported()) source.getStreamMaxVolume(stream) else 0

        registry.registerFile(
            "$base/volume",
            object : ReadableFileNode<Int>, WatchableFileNode<Int>, WritableFileNode<Int> {
                override val doc = "Current stream volume index"
                override val outputFormat = OutputFormats.Integer
                override val writeFormat = ArgType.Integer(min = minVol, max = maxVol)

                override fun isSupported(): Boolean = supported()

                override fun readValue(): Int = source.getStreamVolume(stream)

                override fun validateInput(content: String): Int =
                    ValueParsers.integer(
                        label = "${stream.dirName} volume",
                        range = source.getStreamMinVolume(stream)..source.getStreamMaxVolume(stream)
                    )(content)

                override fun writeValue(value: Int) = source.setStreamVolume(stream, value)

                override fun subscribe(emit: (Int) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchStreams,
                        emit = emit
                    )
            }
        )

        registry.registerFile("$base/min_volume", object : ReadableFileNode<Int> {
            override val doc = "Minimum stream volume index"
            override val outputFormat = OutputFormats.Integer

            override fun isSupported(): Boolean = supported()

            override fun readValue(): Int = source.getStreamMinVolume(stream)
        })

        registry.registerFile("$base/max_volume", object : ReadableFileNode<Int> {
            override val doc = "Maximum stream volume index"
            override val outputFormat = OutputFormats.Integer

            override fun isSupported(): Boolean = supported()

            override fun readValue(): Int = source.getStreamMaxVolume(stream)
        })

        registry.registerFile(
            "$base/muted",
            object : ReadableFileNode<Boolean>, WatchableFileNode<Boolean>, WritableFileNode<Boolean> {
                override val doc = "Whether the stream is muted"
                override val outputFormat = OutputFormats.Bool

                override fun isSupported(): Boolean = supported()

                override fun readValue(): Boolean = source.isStreamMuted(stream)

                override fun validateInput(content: String): Boolean =
                    ValueParsers.boolean("${stream.dirName} muted")(content)

                override fun writeValue(value: Boolean) = source.setStreamMuted(stream, value)

                override fun subscribe(emit: (Boolean) -> Unit): () -> Unit =
                    subscribeStateChanges(
                        read = ::readValue,
                        format = outputFormat,
                        register = source::watchStreams,
                        emit = emit
                    )
            }
        )

        registry.registerFile("$base/adjust", object : ActionFileNode {
            override val doc = "Step or toggle the stream volume"
            override val outputFormat = OutputFormats.Ok
            override val actionArgs = listOf(
                ActionArg(
                    name = "direction",
                    type = ArgType.Choice(AudioAdjustDirection.entries.map { it.wireName }),
                    required = true,
                    doc = "Volume adjustment direction"
                )
            )

            override fun isSupported(): Boolean = supported()

            override fun action(args: ActionArgs): ActionOutput {
                val raw = args.string("direction")
                val direction = AudioAdjustDirection.entries.first { it.wireName == raw }
                source.adjustStream(stream, direction)
                return ActionOutput.Ok
            }
        })
    }

    private companion object {
        val RINGER_MODE_FORMAT: TextOutputFormat<RingerMode> =
            OutputFormats.Choice(RingerMode.entries) { it.wireName }

        val AUDIO_MODE_FORMAT: TextOutputFormat<AudioMode> =
            OutputFormats.Choice(AudioMode.entries) { it.wireName }

        val OUTPUT_DEVICES_FORMAT: TextOutputFormat<List<AudioOutputDevice>> = OutputFormats.Lines(
            OutputFormats.Row(
                listOf(
                    OutputFormats.Field("id", OutputFormats.Integer) { it.id },
                    OutputFormats.Field("type", OutputFormats.Line()) { it.type },
                    OutputFormats.Field("name", OutputFormats.EscapedLine) { it.name }
                )
            )
        )
    }
}
