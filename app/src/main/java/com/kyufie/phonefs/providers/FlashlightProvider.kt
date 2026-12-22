package com.kyufie.phonefs.providers

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.WriteValidators
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class FlashFacing(val dirName: String) {
    BACK("back"),
    FRONT("front"),
    EXTERNAL("external")
}

data class FlashUnit(
    val id: String,
    val facing: FlashFacing,
    val maxStrength: Int
)

data class FlashState(
    val available: Boolean,
    val enabled: Boolean,
    val strength: Int
)

interface FlashlightSource {
    fun listUnits(): List<FlashUnit>
    fun getState(id: String): FlashState
    fun setEnabled(id: String, enabled: Boolean)
    fun setStrength(id: String, strength: Int)
    fun watchState(id: String, onChanged: () -> Unit): () -> Unit
}

class AndroidFlashlightSource(private val context: Context) : FlashlightSource {

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    private val states = ConcurrentHashMap<String, FlashState>()
    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<() -> Unit>>()
    private val callbackLock = Any()

    @Volatile
    private var callbackRegistered = false
    private val initialLatch = CountDownLatch(1)

    override fun listUnits(): List<FlashUnit> {
        return try {
            cameraManager.cameraIdList.mapNotNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                if (!hasFlash) {
                    return@mapNotNull null
                }
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> FlashFacing.FRONT
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> FlashFacing.EXTERNAL
                    else -> FlashFacing.BACK
                }
                val maxStrength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                } else {
                    1
                }
                FlashUnit(id = id, facing = facing, maxStrength = maxStrength)
            }
        } catch (_: CameraAccessException) {
            emptyList()
        }
    }

    override fun getState(id: String): FlashState {
        ensureCallbackRegistered()
        return states[id] ?: FlashState(available = false, enabled = false, strength = 0)
    }

    override fun setEnabled(id: String, enabled: Boolean) {
        try {
            cameraManager.setTorchMode(id, enabled)
        } catch (e: CameraAccessException) {
            throw IllegalStateException("Flashlight '$id' is unavailable: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw VfsException.InvalidValueException("Invalid flashlight '$id': ${e.message}")
        }
    }

    override fun setStrength(id: String, strength: Int) {
        if (strength == 0) {
            setEnabled(id, false)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw VfsException.UnsupportedNodeException()
        }
        try {
            cameraManager.turnOnTorchWithStrengthLevel(id, strength)
        } catch (e: CameraAccessException) {
            throw IllegalStateException("Flashlight '$id' is unavailable: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw VfsException.InvalidValueException("Invalid flashlight strength '$strength': ${e.message}")
        }
    }

    override fun watchState(id: String, onChanged: () -> Unit): () -> Unit {
        ensureCallbackRegistered()
        val unitListeners = listeners.getOrPut(id) { CopyOnWriteArrayList() }
        unitListeners.add(onChanged)
        return { unitListeners.remove(onChanged) }
    }

    private fun ensureCallbackRegistered() {
        if (!callbackRegistered) {
            synchronized(callbackLock) {
                if (!callbackRegistered) {
                    val callback = object : CameraManager.TorchCallback() {
                        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                            val strength = if (!enabled) {
                                0
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                getTorchStrengthLevelSafe(cameraId)
                            } else {
                                1
                            }
                            states[cameraId] = FlashState(
                                available = true,
                                enabled = enabled,
                                strength = strength
                            )
                            initialLatch.countDown()
                            notifyListeners(cameraId)
                        }

                        override fun onTorchModeUnavailable(cameraId: String) {
                            states[cameraId] = FlashState(
                                available = false,
                                enabled = false,
                                strength = 0
                            )
                            initialLatch.countDown()
                            notifyListeners(cameraId)
                        }

                        override fun onTorchStrengthLevelChanged(cameraId: String, newStrengthLevel: Int) {
                            val current = states[cameraId]
                            val enabled = current?.enabled ?: true
                            states[cameraId] = FlashState(
                                available = true,
                                enabled = enabled,
                                strength = if (enabled) newStrengthLevel else 0
                            )
                            notifyListeners(cameraId)
                        }
                    }
                    cameraManager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
                    callbackRegistered = true
                }
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            initialLatch.await(INITIAL_STATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun getTorchStrengthLevelSafe(cameraId: String): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return 1
        }
        return try {
            cameraManager.getTorchStrengthLevel(cameraId)
        } catch (_: Exception) {
            1
        }
    }

    private fun notifyListeners(cameraId: String) {
        listeners[cameraId]?.forEach { it() }
    }

    companion object {
        private const val INITIAL_STATE_TIMEOUT_MS = 250L
    }
}

class FlashlightProvider(
    private val source: FlashlightSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidFlashlightSource(context.applicationContext))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/flashlight")
        val units = source.listUnits()
        if (units.isEmpty()) {
            registerUnsupportedUnit(registry, "/flashlight/default")
            return
        }

        val byFacing = linkedMapOf<FlashFacing, FlashUnit>()
        for (unit in units) {
            byFacing.putIfAbsent(unit.facing, unit)
        }

        val defaultUnit = byFacing[FlashFacing.BACK] ?: units.first()
        registerUnit(registry, "/flashlight/default", defaultUnit)

        for ((facing, unit) in byFacing) {
            registerUnit(registry, "/flashlight/${facing.dirName}", unit)
        }
    }

    private fun registerUnit(registry: VfsRegistry, basePath: String, unit: FlashUnit) {
        registry.registerDirectory(basePath)

        registry.registerFile(
            "$basePath/enabled",
            watchedNode(
                doc = "Whether the flashlight is turned on (true/false)",
                capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH),
                reader = { "${source.getState(unit.id).enabled}\n" },
                validator = WriteValidators.boolean("enabled"),
                writer = { enabled -> source.setEnabled(unit.id, enabled) },
                watcher = { onChanged -> source.watchState(unit.id, onChanged) }
            )
        )

        registry.registerFile(
            "$basePath/available",
            watchedNode<Unit>(
                doc = "Whether the flashlight is currently available for use (true/false)",
                capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH),
                reader = { "${source.getState(unit.id).available}\n" },
                watcher = { onChanged -> source.watchState(unit.id, onChanged) }
            )
        )

        val supportsStrength = unit.maxStrength > 1
        val strengthDoc = if (supportsStrength) {
            "Flashlight brightness level (0-${unit.maxStrength}; 0 turns off)"
        } else {
            "Flashlight brightness level (0-max; 0 turns off)"
        }

        registry.registerFile(
            "$basePath/strength",
            watchedNode(
                doc = strengthDoc,
                capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH),
                supported = { supportsStrength },
                reader = {
                    val state = source.getState(unit.id)
                    "${if (state.enabled) state.strength else 0}\n"
                },
                validator = WriteValidators.integer("strength", 0..unit.maxStrength),
                writer = { value -> source.setStrength(unit.id, value) },
                watcher = { onChanged -> source.watchState(unit.id, onChanged) }
            )
        )

        registry.registerFile(
            "$basePath/max_strength",
            StaticFileNode(
                content = "${unit.maxStrength}\n",
                doc = "Maximum supported flashlight brightness level",
                supported = { supportsStrength }
            )
        )
    }

    private fun registerUnsupportedUnit(registry: VfsRegistry, basePath: String) {
        registry.registerDirectory(basePath)
        val unsupported = { false }

        registry.registerFile(
            "$basePath/enabled",
            watchedNode<Unit>(
                doc = "Whether the flashlight is turned on (true/false)",
                capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH),
                supported = unsupported,
                reader = { "" },
                watcher = { { } }
            )
        )
        registry.registerFile(
            "$basePath/available",
            watchedNode<Unit>(
                doc = "Whether the flashlight is currently available for use (true/false)",
                capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH),
                supported = unsupported,
                reader = { "" },
                watcher = { { } }
            )
        )
        registry.registerFile(
            "$basePath/strength",
            watchedNode<Unit>(
                doc = "Flashlight brightness level (0-max; 0 turns off)",
                capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH),
                supported = unsupported,
                reader = { "" },
                watcher = { { } }
            )
        )
        registry.registerFile(
            "$basePath/max_strength",
            StaticFileNode(
                content = "",
                doc = "Maximum supported flashlight brightness level",
                supported = unsupported
            )
        )
    }

    private fun <T> watchedNode(
        doc: String,
        capabilities: Set<VfsOperation>,
        supported: () -> Boolean = { true },
        reader: () -> String,
        validator: ((String) -> T)? = null,
        writer: ((T) -> Unit)? = null,
        watcher: (() -> Unit) -> () -> Unit
    ): FileNode = if (validator != null && writer != null) object : WritableFileNode<T> {
        override val doc: String = doc
        override val capabilities: Set<VfsOperation> = capabilities
        override fun isSupported(): Boolean = supported()
        override fun read(): String = reader()
        override fun validateInput(content: String): T = validator(content)
        override fun writeValue(value: T) = writer(value)
        override fun subscribe(emit: (String) -> Unit): () -> Unit = subscribeWatched(reader, watcher, emit)
    } else object : FileNode {
        override val doc: String = doc

        override val capabilities: Set<VfsOperation> = capabilities

        override fun isSupported(): Boolean = supported()

        override fun read(): String = reader()

        override fun subscribe(emit: (String) -> Unit): () -> Unit = subscribeWatched(reader, watcher, emit)
    }

    private fun subscribeWatched(reader: () -> String, watcher: (() -> Unit) -> () -> Unit, emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var lastEmitted: String? = null
            return synchronized(stateLock) {
                val unsub = watcher {
                    val toEmit = synchronized(stateLock) {
                        val current = reader()
                        if (lastEmitted != null && current != lastEmitted) {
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
                lastEmitted = reader()
                unsub
            }
        }
}
