package com.kyufie.phonefs.providers

import android.Manifest
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import androidx.annotation.RequiresPermission
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WritableFileNode
import com.kyufie.phonefs.vfs.ValueParsers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class CameraInfo(
    val id: String,
    val facing: String,
    val available: Boolean,
    val resolutions: List<String>,
    val flash: Boolean,
    val maxStrength: Int
)

interface CameraSource {
    fun cameras(): List<CameraInfo>
    fun isAvailable(id: String): Boolean = cameras().firstOrNull { it.id == id }?.available ?: false
    fun watchAvailability(id: String, emit: () -> Unit): () -> Unit = {}
    fun capture(id: String, resolution: String, flash: String, quality: Int): ByteArray
    fun flashSource(): FlashlightSource
}

class AndroidCameraSource(context: Context) : CameraSource {
    private val app = context.applicationContext
    private val manager: CameraManager
        get() = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val torch = AndroidFlashlightSource(app)
    private val availability = ConcurrentHashMap<String, Boolean>()
    private val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<() -> Unit>>()
    @Volatile
    private var callbackRegistered = false

    override fun cameras(): List<CameraInfo> {
        return try {
            val found = manager.cameraIdList.mapNotNull { id ->
                val characteristics = manager.getCameraCharacteristics(id)
                val facing = when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "back"
                }
                val sizes = characteristics
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)
                    .orEmpty()
                    .map { "${it.width}x${it.height}" }
                    .distinct()

                CameraInfo(
                    id = id,
                    facing = facing,
                    available = availability[id] ?: true,
                    resolutions = sizes,
                    flash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
                    maxStrength = if (Build.VERSION.SDK_INT >= 33) {
                        characteristics.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                    } else {
                        1
                    }
                )
            }
            ensureAvailabilityCallback()
            found
        } catch (_: CameraAccessException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    override fun isAvailable(id: String): Boolean = availability[id] ?: true
    override fun watchAvailability(id: String, emit: () -> Unit): () -> Unit {
        val unit = listeners.getOrPut(id) { CopyOnWriteArrayList() }
        unit.add(emit)
        return { unit.remove(emit) }
    }

    private fun ensureAvailabilityCallback() {
        if (callbackRegistered) return
        synchronized(this) {
            if (callbackRegistered) return
            try {
                manager.registerAvailabilityCallback(object : CameraManager.AvailabilityCallback() {
                    override fun onCameraAvailable(cameraId: String) = updateAvailability(cameraId, true)
                    override fun onCameraUnavailable(cameraId: String) = updateAvailability(cameraId, false)
                }, Handler(app.mainLooper))
                callbackRegistered = true
            } catch (_: SecurityException) {
                // Camera availability is still readable through cameras().
            }
        }
    }

    private fun updateAvailability(id: String, value: Boolean) {
        availability[id] = value
        listeners[id]?.forEach { it() }
    }

    override fun flashSource(): FlashlightSource = torch

    @RequiresPermission(Manifest.permission.CAMERA)
    @Suppress("DEPRECATION")
    override fun capture(id: String, resolution: String, flash: String, quality: Int): ByteArray {
        val parts = resolution.split('x')
        val size = Size(parts[0].toInt(), parts[1].toInt())
        val thread = HandlerThread("phonefs-camera-capture").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
        try {
            val opened = CountDownLatch(1)
            val openError = AtomicReference<Throwable?>()
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    opened.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    openError.set(IllegalStateException("Camera disconnected"))
                    opened.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    openError.set(IllegalStateException("Camera error $error"))
                    opened.countDown()
                }
            }, handler)
            check(opened.await(10, TimeUnit.SECONDS)) { "Timed out opening camera" }
            openError.get()?.let { throw it }
            val openedCamera = checkNotNull(device)
            val sessionReady = CountDownLatch(1)
            val sessionError = AtomicReference<Throwable?>()
            openedCamera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(value: CameraCaptureSession) {
                    session = value
                    sessionReady.countDown()
                }

                override fun onConfigureFailed(value: CameraCaptureSession) {
                    sessionError.set(IllegalStateException("Could not configure capture"))
                    sessionReady.countDown()
                }
            }, handler)
            check(sessionReady.await(10, TimeUnit.SECONDS)) { "Timed out configuring camera" }
            sessionError.get()?.let { throw it }
            val imageLatch = CountDownLatch(1)
            val jpeg = AtomicReference<ByteArray?>()
            reader.setOnImageAvailableListener({ source ->
                source.acquireNextImage()?.use { image ->
                    val buffer = image.planes[0].buffer
                    jpeg.set(ByteArray(buffer.remaining()).also(buffer::get))
                    imageLatch.countDown()
                }
            }, handler)
            val request = openedCamera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.JPEG_QUALITY, quality.toByte())
                if (flash == "torch") {
                    set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, when (flash) {
                        "auto" -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                        "on" -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                        else -> CaptureRequest.CONTROL_AE_MODE_ON
                    })
                }
            }.build()
            session!!.capture(request, object : CameraCaptureSession.CaptureCallback() {}, handler)
            check(imageLatch.await(15, TimeUnit.SECONDS)) { "Timed out capturing JPEG" }
            sessionError.get()?.let { throw it }
            return checkNotNull(jpeg.get()) { "Camera returned no JPEG image" }
        } catch (e: CameraAccessException) {
            val detail = if (e.reason == CameraAccessException.CAMERA_DISABLED) {
                "Camera '$id' is disabled by Android policy. Wake and unlock the phone, then retry. ${e.message}"
            } else {
                "Camera '$id' is unavailable: ${e.message}"
            }
            throw IllegalStateException(detail, e)
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
            }
            try {
                device?.close()
            } catch (_: Exception) {
            }
            reader.close()
            thread.quitSafely()
            thread.join(1000)
        }
    }
}

class CameraProvider(private val source: CameraSource) : VfsDriver {
    constructor(context: Context) : this(AndroidCameraSource(context.applicationContext))

    private val permission = setOf(VfsPermissions.CAMERA)

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/camera")
        val cameras = source.cameras()
        val slots = mutableListOf<Pair<String, CameraInfo?>>()
        val back = cameras.firstOrNull { it.facing == "back" }
        val front = cameras.firstOrNull { it.facing == "front" }
        val defaultCamera = back ?: cameras.firstOrNull()
        slots += "default" to defaultCamera
        slots += "back" to back
        slots += "front" to front
        val external = cameras.firstOrNull { it.facing == "external" }
        if (external != null) {
            slots += "external" to external
        }
        for (facing in listOf("back", "front", "external")) {
            cameras
                .filter { it.facing == facing }
                .drop(1)
                .forEachIndexed { index, camera ->
                    slots += "${facing}_${index + 1}" to camera
                }
        }
        slots.forEach { (slot, info) -> registerSlot(registry, slot, info) }
    }

    private fun registerSlot(registry: VfsRegistry, slot: String, info: CameraInfo?) {
        val base = "/camera/$slot"
        registry.registerDirectory(base)
        fun protectedStatic(
            content: String,
            doc: String,
            supported: Boolean = true
        ) = object : FileNode {
            override val doc = doc
            override fun isSupported() = supported
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = content
        }
        registry.registerFile(
            "$base/id",
            info?.let { protectedStatic("${it.id}\n", "Platform camera identifier") }
                ?: protectedStatic("", "Platform camera identifier", false)
        )
        registry.registerFile(
            "$base/facing",
            info?.let { protectedStatic("${it.facing}\n", "Camera facing (back, front, external)") }
                ?: protectedStatic("", "Camera facing (back, front, external)", false)
        )
        registry.registerFile("$base/available", object : FileNode {
            override val doc = "Whether this camera is currently available (true/false)"
            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
            override fun isSupported() = info != null
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${info?.let { source.isAvailable(it.id) } ?: false}\n"
            override fun subscribe(emit: (String) -> Unit): () -> Unit {
                val camera = checkNotNull(info)
                return source.watchAvailability(camera.id) { emit(read()) }
            }
        })
        val sizes = info?.resolutions.orEmpty()
        val resolutionContent = sizes.joinToString(
            separator = "\n",
            postfix = if (sizes.isEmpty()) "" else "\n"
        )
        registry.registerFile(
            "$base/resolutions",
            info?.let {
                protectedStatic(resolutionContent, "Supported JPEG sizes (<width>x<height>)")
            } ?: protectedStatic("", "Supported JPEG sizes (<width>x<height>)", false)
        )
        registry.registerFile("$base/capture", object : FileNode {
            override val doc = "Capture a still JPEG photo"
            override val capabilities = setOf(VfsOperation.ACTION)
            override val isBinary = true
            override val actionArgs = listOf(
                ActionArg(
                    name = "resolution",
                    type = ArgType.Choice(sizes.ifEmpty { listOf("unsupported") }),
                    default = sizes.maxByOrNull { size ->
                        val width = size.substringBefore('x').toLongOrNull() ?: 0
                        val height = size.substringAfter('x').toLongOrNull() ?: 0
                        width * height
                    } ?: "unsupported",
                    doc = "JPEG output size"
                ),
                ActionArg(
                    name = "flash",
                    type = ArgType.Choice(
                        if (info?.flash == true) listOf("off", "auto", "on", "torch") else listOf("off")
                    ),
                    default = "off",
                    doc = "Capture flash mode (off, auto, on, torch)"
                ),
                ActionArg(
                    name = "quality",
                    type = ArgType.Integer(1, 100),
                    default = "90",
                    doc = "JPEG quality (1-100)"
                )
            )
            override fun isSupported() = info != null && sizes.isNotEmpty()
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = throw UnsupportedOperationException()
            override fun action(args: ActionArgs): ActionOutput = ActionOutput.Binary(
                source.capture(
                    info!!.id,
                    args.string("resolution"),
                    args.string("flash"),
                    args.int("quality")
                )
            )
        })
        registry.registerDirectory("$base/flash")
        val flashUnit = info?.takeIf { it.flash }?.let { camera ->
            val facing = when (camera.facing) {
                "front" -> FlashFacing.FRONT
                "external" -> FlashFacing.EXTERNAL
                else -> FlashFacing.BACK
            }
            FlashUnit(camera.id, facing, camera.maxStrength)
        }
        registerFlash(registry, "$base/flash", flashUnit)
    }

    private fun registerFlash(registry: VfsRegistry, base: String, unit: FlashUnit?) {
        val torch = unit?.let { source.flashSource() }
        registry.registerFile("$base/enabled", object : WritableFileNode<Boolean> {
            override val doc = "Whether the torch is turned on (true/false)"
            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
            override fun isSupported() = unit != null
            override fun read() = "${torch!!.getState(unit!!.id).enabled}\n"
            override fun validateInput(content: String) = ValueParsers.boolean("enabled")(content)
            override fun writeValue(value: Boolean) = torch!!.setEnabled(unit!!.id, value)
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit!!.id) { emit(read()) }
        })
        registry.registerFile("$base/available", object : FileNode {
            override val doc = "Whether the torch is currently usable (true/false)"; override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
            override fun isSupported() = unit != null
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${torch!!.getState(unit!!.id).available}\n"
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit!!.id) { emit(read()) }
        })
        val adjustable = unit?.maxStrength?.let { it > 1 } == true
        registry.registerFile("$base/strength", object : WritableFileNode<Int> {
            override val doc = "Torch brightness level"; override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
            override fun isSupported() = adjustable
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${torch!!.getState(unit!!.id).strength}\n"
            override fun validateInput(content: String) = ValueParsers.integer("strength", 0..(unit?.maxStrength ?: 0))(content)
            override fun writeValue(value: Int) = torch!!.setStrength(unit!!.id, value)
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit!!.id) { emit(read()) }
        })
        registry.registerFile("$base/max_strength", object : FileNode {
            override val doc = "Maximum supported torch brightness level"
            override fun isSupported() = adjustable
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${unit!!.maxStrength}\n"
        })
    }
}
