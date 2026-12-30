package com.kyufie.phonefs.providers

import android.content.Context
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Surface
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.Dimensions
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

enum class BrightnessMode(val wireValue: String) {
    MANUAL("manual"),
    AUTO("auto")
}

enum class DisplayState(val wireName: String) {
    OFF("off"),
    ON("on"),
    DOZE("doze"),
    DOZE_SUSPEND("doze_suspend"),
    VR("vr"),
    ON_SUSPEND("on_suspend"),
    UNKNOWN("unknown")
}

data class DisplaySnapshot(
    val state: DisplayState,
    val rotationDegrees: Int,
    val refreshRateHz: Float,
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int
)

interface ScreenSource {
    fun getBrightness(): Int
    fun setBrightness(value: Int)
    fun watchBrightness(onChanged: () -> Unit): () -> Unit

    fun getBrightnessMode(): BrightnessMode
    fun setBrightnessMode(mode: BrightnessMode)
    fun watchBrightnessMode(onChanged: () -> Unit): () -> Unit

    fun getTimeoutMs(): Int
    fun setTimeoutMs(timeoutMs: Int)
    fun watchTimeout(onChanged: () -> Unit): () -> Unit

    fun getAutoRotate(): Boolean
    fun setAutoRotate(enabled: Boolean)
    fun watchAutoRotate(onChanged: () -> Unit): () -> Unit

    fun setRotationDegrees(degrees: Int)
    fun displaySnapshot(): DisplaySnapshot
    fun watchDisplay(onChanged: () -> Unit): () -> Unit
}

class AndroidScreenSource(private val context: Context) : ScreenSource {

    private val displayManager: DisplayManager by lazy {
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    override fun getBrightness(): Int {
        return getSystemInt(Settings.System.SCREEN_BRIGHTNESS, defaultValue = 0)
    }

    override fun setBrightness(value: Int) {
        putSystemInt(
            Settings.System.SCREEN_BRIGHTNESS,
            value,
            "Failed to update screen brightness"
        )
    }

    override fun watchBrightness(onChanged: () -> Unit): () -> Unit {
        return watchSetting(Settings.System.SCREEN_BRIGHTNESS, onChanged)
    }

    override fun getBrightnessMode(): BrightnessMode {
        val raw = getSystemInt(
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            defaultValue = Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        )
        return if (raw == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
            BrightnessMode.AUTO
        } else {
            BrightnessMode.MANUAL
        }
    }

    override fun setBrightnessMode(mode: BrightnessMode) {
        val raw = when (mode) {
            BrightnessMode.MANUAL -> Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            BrightnessMode.AUTO -> Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        }
        putSystemInt(
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            raw,
            "Failed to update brightness mode"
        )
    }

    override fun watchBrightnessMode(onChanged: () -> Unit): () -> Unit {
        return watchSetting(Settings.System.SCREEN_BRIGHTNESS_MODE, onChanged)
    }

    override fun getTimeoutMs(): Int {
        return getSystemInt(Settings.System.SCREEN_OFF_TIMEOUT, defaultValue = 0)
    }

    override fun setTimeoutMs(timeoutMs: Int) {
        putSystemInt(
            Settings.System.SCREEN_OFF_TIMEOUT,
            timeoutMs,
            "Failed to update screen timeout"
        )
    }

    override fun watchTimeout(onChanged: () -> Unit): () -> Unit {
        return watchSetting(Settings.System.SCREEN_OFF_TIMEOUT, onChanged)
    }

    override fun getAutoRotate(): Boolean {
        return getSystemInt(Settings.System.ACCELEROMETER_ROTATION, defaultValue = 0) != 0
    }

    override fun setAutoRotate(enabled: Boolean) {
        putSystemInt(
            Settings.System.ACCELEROMETER_ROTATION,
            if (enabled) 1 else 0,
            "Failed to update auto-rotate setting"
        )
    }

    override fun watchAutoRotate(onChanged: () -> Unit): () -> Unit {
        return watchSetting(Settings.System.ACCELEROMETER_ROTATION, onChanged)
    }

    override fun setRotationDegrees(degrees: Int) {
        val surfaceRotation = when (degrees) {
            0 -> Surface.ROTATION_0
            90 -> Surface.ROTATION_90
            180 -> Surface.ROTATION_180
            270 -> Surface.ROTATION_270
            else -> throw ProviderException.InvalidValueException(
                "Invalid rotation '$degrees': expected 0, 90, 180, or 270"
            )
        }
        putSystemInt(
            Settings.System.USER_ROTATION,
            surfaceRotation,
            "Failed to update screen rotation"
        )
    }

    override fun displaySnapshot(): DisplaySnapshot {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val densityDpi = context.resources.displayMetrics.densityDpi
        if (display == null) {
            return DisplaySnapshot(
                state = DisplayState.UNKNOWN,
                rotationDegrees = 0,
                refreshRateHz = 0f,
                widthPx = 0,
                heightPx = 0,
                densityDpi = densityDpi
            )
        }
        val mode = display.mode
        return DisplaySnapshot(
            state = mapDisplayState(display.state),
            rotationDegrees = mapRotationDegrees(display.rotation),
            refreshRateHz = mode.refreshRate,
            widthPx = mode.physicalWidth,
            heightPx = mode.physicalHeight,
            densityDpi = densityDpi
        )
    }

    override fun watchDisplay(onChanged: () -> Unit): () -> Unit {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    onChanged()
                }
            }
        }
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        return {
            displayManager.unregisterDisplayListener(listener)
        }
    }

    private fun getSystemInt(name: String, defaultValue: Int): Int {
        return try {
            Settings.System.getInt(context.contentResolver, name)
        } catch (_: Settings.SettingNotFoundException) {
            defaultValue
        }
    }

    private fun putSystemInt(name: String, value: Int, errorMessage: String) {
        val updated = Settings.System.putInt(context.contentResolver, name, value)
        if (!updated) {
            throw IllegalStateException(errorMessage)
        }
    }

    private fun watchSetting(name: String, onChanged: () -> Unit): () -> Unit {
        val uri = Settings.System.getUriFor(name)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChanged()
            }
        }
        context.contentResolver.registerContentObserver(uri, false, observer)
        return {
            context.contentResolver.unregisterContentObserver(observer)
        }
    }

    private fun mapDisplayState(state: Int): DisplayState {
        return when {
            state == Display.STATE_OFF -> DisplayState.OFF
            state == Display.STATE_ON -> DisplayState.ON
            state == Display.STATE_DOZE -> DisplayState.DOZE
            state == Display.STATE_DOZE_SUSPEND -> DisplayState.DOZE_SUSPEND
            state == Display.STATE_VR -> DisplayState.VR
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && state == Display.STATE_ON_SUSPEND -> DisplayState.ON_SUSPEND
            else -> DisplayState.UNKNOWN
        }
    }

    private fun mapRotationDegrees(rotation: Int): Int {
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}

/**
 * Exposes screen state and controls under `/screen`.
 */
class ScreenProvider(
    private val source: ScreenSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidScreenSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/screen")

        registry.registerFile(
            "/screen/brightness",
            writableWatchedNode(
                doc = "Screen brightness level. 1 for lowest active brightness; 0 means off and may be ignored",
                format = OutputFormats.Integer,
                writeFormat = ArgType.Integer(MIN_BRIGHTNESS, MAX_BRIGHTNESS),
                reader = source::getBrightness,
                validator = ValueParsers.integer("brightness", MIN_BRIGHTNESS..MAX_BRIGHTNESS),
                writer = source::setBrightness,
                watcher = source::watchBrightness
            )
        )

        registry.registerFile(
            "/screen/brightness_mode",
            writableWatchedNode(
                doc = "Screen brightness adjustment mode",
                format = BRIGHTNESS_MODE_FORMAT,
                reader = source::getBrightnessMode,
                validator = ValueParsers.choice("brightness mode", BrightnessMode.entries) { it.wireValue },
                writer = source::setBrightnessMode,
                watcher = source::watchBrightnessMode
            )
        )

        registry.registerFile(
            "/screen/timeout",
            writableWatchedNode(
                doc = "Screen off inactivity timeout",
                format = OutputFormats.Integer,
                unit = VfsUnit.MILLISECONDS,
                writeFormat = ArgType.Integer(min = 1),
                reader = source::getTimeoutMs,
                validator = ValueParsers.integer("timeout", minimum = 1),
                writer = source::setTimeoutMs,
                watcher = source::watchTimeout
            )
        )

        registry.registerFile(
            "/screen/auto_rotate",
            writableWatchedNode(
                doc = "Whether automatic screen rotation is enabled",
                format = OutputFormats.Bool,
                reader = source::getAutoRotate,
                validator = ValueParsers.boolean("auto_rotate"),
                writer = source::setAutoRotate,
                watcher = source::watchAutoRotate
            )
        )

        registry.registerFile(
            "/screen/rotation",
            writableWatchedNode(
                doc = "Display rotation. Requires auto_rotate=false to take effect",
                format = ROTATION_FORMAT,
                unit = VfsUnit.DEGREES,
                reader = { source.displaySnapshot().rotationDegrees },
                validator = { content ->
                    val trimmed = content.trim()
                    val degrees = trimmed.toIntOrNull()
                    if (degrees !in VALID_ROTATIONS) {
                        throw ProviderException.InvalidValueException(
                            "Invalid rotation '$trimmed': expected 0, 90, 180, or 270"
                        )
                    }
                    degrees!!
                },
                writer = source::setRotationDegrees,
                watcher = source::watchDisplay
            )
        )

        registry.registerFile(
            "/screen/state",
            watchedDisplayNode(
                doc = "Display power state",
                format = DISPLAY_STATE_FORMAT
            ) { it.state }
        )

        registry.registerFile(
            "/screen/refresh_rate",
            watchedDisplayNode(
                doc = "Active display refresh rate",
                format = OutputFormats.FloatDecimal,
                unit = VfsUnit.HZ
            ) { it.refreshRateHz }
        )

        registry.registerFile(
            "/screen/resolution",
            watchedDisplayNode(
                doc = "Display physical resolution",
                format = OutputFormats.DimensionsValue,
                unit = VfsUnit.PIXELS
            ) { Dimensions(it.widthPx, it.heightPx) }
        )

        registry.registerFile(
            "/screen/density",
            object : ReadableFileNode<Int> {
                override val doc: String = "Display pixel density"
                override val unit: VfsUnit = VfsUnit.DPI
                override val outputFormat: OutputFormat<Int> = OutputFormats.Integer

                override fun readValue(): Int = source.displaySnapshot().densityDpi
            }
        )
    }

    private fun <T> writableWatchedNode(
        doc: String,
        format: TextOutputFormat<T>,
        unit: VfsUnit? = null,
        writeFormat: ArgType? = null,
        reader: () -> T,
        validator: (String) -> T,
        writer: (T) -> Unit,
        watcher: (() -> Unit) -> () -> Unit,
        writePermissions: Set<VfsPermission> = setOf(VfsPermissions.WRITE_SETTINGS)
    ): FileNode = object : ReadableFileNode<T>, WritableFileNode<T>, WatchableFileNode<T> {
        override val doc: String = doc
        override val unit: VfsUnit? = unit
        override val outputFormat: TextOutputFormat<T> = format
        override val writeFormat: ArgType? = writeFormat

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return if (op == VfsOperation.WRITE) writePermissions else emptySet()
        }

        override fun readValue(): T = reader()

        override fun validateInput(content: String): T = validator(content)

        override fun writeValue(value: T) = writer(value)

        override fun subscribe(emit: (T) -> Unit): () -> Unit =
            subscribeStateChanges(reader, format, watcher, emit)
    }

    private fun <T> watchedDisplayNode(
        doc: String,
        format: TextOutputFormat<T>,
        unit: VfsUnit? = null,
        selector: (DisplaySnapshot) -> T
    ): FileNode {
        val readCurrent = { selector(source.displaySnapshot()) }
        return object : ReadableFileNode<T>, WatchableFileNode<T> {
            override val doc: String = doc
            override val unit: VfsUnit? = unit
            override val outputFormat: TextOutputFormat<T> = format

            override fun readValue(): T = readCurrent()

            override fun subscribe(emit: (T) -> Unit): () -> Unit =
                subscribeStateChanges(readCurrent, format, source::watchDisplay, emit)
        }
    }

    companion object {
        const val MIN_BRIGHTNESS = 0
        const val MAX_BRIGHTNESS = 255
        private val VALID_ROTATIONS = listOf(0, 90, 180, 270)
        private val BRIGHTNESS_MODE_FORMAT =
            OutputFormats.enumChoice(BrightnessMode.entries) { it.wireValue }
        private val DISPLAY_STATE_FORMAT =
            OutputFormats.enumChoice(DisplayState.entries) { it.wireName }
        private val ROTATION_FORMAT =
            OutputFormats.Choice(VALID_ROTATIONS) { it.toString() }
    }
}
