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
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.WriteValidators

enum class BrightnessMode(val wireValue: String) {
    MANUAL("manual"),
    AUTO("auto")
}

data class DisplaySnapshot(
    val state: String,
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
            else -> throw VfsException.InvalidValueException(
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
                state = "unknown",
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
        if (!Settings.System.canWrite(context)) {
            throw VfsException.PermissionDeniedException(
                "WRITE_SETTINGS permission not granted; allow 'Modify system settings' for phonefs"
            )
        }
        val updated = Settings.System.putInt(context.contentResolver, name, value)
        if (!updated) {
            throw VfsException.InvalidValueException(errorMessage)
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

    private fun mapDisplayState(state: Int): String {
        return when {
            state == Display.STATE_OFF -> "off"
            state == Display.STATE_ON -> "on"
            state == Display.STATE_DOZE -> "doze"
            state == Display.STATE_DOZE_SUSPEND -> "doze_suspend"
            state == Display.STATE_VR -> "vr"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && state == Display.STATE_ON_SUSPEND -> "on_suspend"
            else -> "unknown"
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
                doc = "Screen brightness level ($MIN_BRIGHTNESS-$MAX_BRIGHTNESS)",
                reader = { "${source.getBrightness()}\n" },
                validator = WriteValidators.integer("brightness", MIN_BRIGHTNESS..MAX_BRIGHTNESS),
                writer = source::setBrightness,
                watcher = source::watchBrightness
            )
        )

        registry.registerFile(
            "/screen/brightness_mode",
            writableWatchedNode(
                doc = "Screen brightness mode (manual, auto)",
                reader = { "${source.getBrightnessMode().wireValue}\n" },
                validator = { content -> when (val trimmed = content.trim().lowercase()) {
                        "manual" -> BrightnessMode.MANUAL
                        "auto" -> BrightnessMode.AUTO
                        else -> throw VfsException.InvalidValueException(
                            "Invalid brightness mode '$trimmed': expected 'manual' or 'auto'"
                        )
                    } },
                writer = source::setBrightnessMode,
                watcher = source::watchBrightnessMode
            )
        )

        registry.registerFile(
            "/screen/timeout",
            writableWatchedNode(
                doc = "Screen off timeout in milliseconds",
                reader = { "${source.getTimeoutMs()}\n" },
                validator = WriteValidators.integer("timeout", minimum = 1),
                writer = source::setTimeoutMs,
                watcher = source::watchTimeout
            )
        )

        registry.registerFile(
            "/screen/auto_rotate",
            writableWatchedNode(
                doc = "Whether automatic screen rotation is enabled (true/false)",
                reader = { "${source.getAutoRotate()}\n" },
                validator = WriteValidators.boolean("auto_rotate"),
                writer = source::setAutoRotate,
                watcher = source::watchAutoRotate
            )
        )

        registry.registerFile(
            "/screen/rotation",
            writableWatchedNode(
                doc = "Display rotation in degrees (0, 90, 180, 270). Requires auto_rotate=false to take effect",
                reader = { "${source.displaySnapshot().rotationDegrees}\n" },
                validator = { content ->
                    val trimmed = content.trim()
                    val degrees = trimmed.toIntOrNull()
                    if (degrees !in VALID_ROTATIONS) {
                        throw VfsException.InvalidValueException(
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
                doc = "Display power state (on, off, doze, doze_suspend, vr, on_suspend, unknown)"
            ) { "${it.state}\n" }
        )

        registry.registerFile(
            "/screen/refresh_rate",
            watchedDisplayNode(
                doc = "Active display refresh rate in Hz"
            ) { "${it.refreshRateHz}\n" }
        )

        registry.registerFile(
            "/screen/resolution",
            watchedDisplayNode(
                doc = "Display physical resolution in pixels (<width>x<height>)"
            ) { "${it.widthPx}x${it.heightPx}\n" }
        )

        registry.registerFile(
            "/screen/density",
            object : FileNode {
                override val doc: String = "Display pixel density in DPI"

                override fun read(): String = "${source.displaySnapshot().densityDpi}\n"
            }
        )
    }

    private fun <T> writableWatchedNode(
        doc: String,
        reader: () -> String,
        validator: (String) -> T,
        writer: (T) -> Unit,
        watcher: (() -> Unit) -> () -> Unit,
        writePermissions: Set<VfsPermission> = setOf(VfsPermissions.WRITE_SETTINGS)
    ): FileNode = object : WritableFileNode<T> {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> =
            setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return if (op == VfsOperation.WRITE) writePermissions else emptySet()
        }

        override fun read(): String = reader()

        override fun validateInput(content: String): T = validator(content)

        override fun writeValue(value: T) = writer(value)

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var lastEmitted = read()
            return watcher {
                val toEmit = synchronized(stateLock) {
                    val current = read()
                    if (current != lastEmitted) {
                        lastEmitted = current
                        current
                    } else {
                        null
                    }
                }
                if (toEmit != null) {
                    emit(toEmit)
                }
            }
        }
    }

    private fun watchedDisplayNode(
        doc: String,
        formatter: (DisplaySnapshot) -> String
    ): FileNode {
        val readCurrent = { formatter(source.displaySnapshot()) }
        return object : FileNode {
            override val doc: String = doc

            override val capabilities: Set<VfsOperation> =
                setOf(VfsOperation.READ, VfsOperation.WATCH)

            override fun read(): String = readCurrent()

            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                val stateLock = Any()
                var lastEmitted = readCurrent()
                return source.watchDisplay {
                    val toEmit = synchronized(stateLock) {
                        val current = readCurrent()
                        if (current != lastEmitted) {
                            lastEmitted = current
                            current
                        } else {
                            null
                        }
                    }
                    if (toEmit != null) {
                        emit(toEmit)
                    }
                }
            }
        }
    }

    companion object {
        const val MIN_BRIGHTNESS = 0
        const val MAX_BRIGHTNESS = 255
        private val VALID_ROTATIONS = setOf(0, 90, 180, 270)
    }
}
