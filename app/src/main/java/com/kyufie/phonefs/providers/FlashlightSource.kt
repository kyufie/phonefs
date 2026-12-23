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
import com.kyufie.phonefs.vfs.ProviderException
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
            throw ProviderException.InvalidValueException("Invalid flashlight '$id': ${e.message}")
        }
    }

    override fun setStrength(id: String, strength: Int) {
        if (strength == 0) {
            setEnabled(id, false)
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw IllegalStateException("Flashlight strength control is unavailable on this Android version")
        }
        try {
            cameraManager.turnOnTorchWithStrengthLevel(id, strength)
        } catch (e: CameraAccessException) {
            throw IllegalStateException("Flashlight '$id' is unavailable: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderException.InvalidValueException("Invalid flashlight strength '$strength': ${e.message}")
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

