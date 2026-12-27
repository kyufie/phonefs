package com.kyufie.phonefs.providers

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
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
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

enum class CameraFormat(
    val id: String,
    val label: String,
    val supportsQuality: Boolean
) {
    JPEG("jpeg", "JPEG", true),
    PNG("png", "PNG", false),
    HEIC("heic", "HEIC", true),
    JPEG_R("jpeg_r", "JPEG_R", true),
    HEIC_ULTRAHDR("heic_ultrahdr", "HEIC Ultra HDR", true),
    DNG("dng", "DNG", false),
}

data class CameraInfo(
    val id: String,
    val facing: String,
    val available: Boolean,
    val resolutionsByFormat: Map<CameraFormat, List<String>>,
    val flash: Boolean,
    val maxStrength: Int
)

interface CameraSource {
    fun cameras(): List<CameraInfo>
    fun isAvailable(id: String): Boolean = cameras().firstOrNull { it.id == id }?.available ?: false
    fun watchAvailability(id: String, emit: () -> Unit): () -> Unit = {}
    fun capture(id: String, format: CameraFormat, resolution: String, flash: String, quality: Int?): ByteArray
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

    private fun imageFormatFor(format: CameraFormat, characteristics: CameraCharacteristics): Int? {
        return when (format) {
            CameraFormat.JPEG -> ImageFormat.JPEG
            CameraFormat.PNG -> ImageFormat.YUV_420_888
            CameraFormat.HEIC -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ImageFormat.HEIC else null
            CameraFormat.JPEG_R -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ImageFormat.JPEG_R else null
            CameraFormat.HEIC_ULTRAHDR -> if (Build.VERSION.SDK_INT >= 36) ImageFormat.HEIC_ULTRAHDR else null
            CameraFormat.DNG -> {
                val caps = characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                if (caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true) {
                    ImageFormat.RAW_SENSOR
                } else {
                    null
                }
            }
        }
    }

    override fun cameras(): List<CameraInfo> {
        return try {
            val found = manager.cameraIdList.mapNotNull { id ->
                val characteristics = manager.getCameraCharacteristics(id)
                val facing = when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "back"
                }
                val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val resolutionsByFormat = CameraFormat.entries.associateWith { format ->
                    val androidFormat = imageFormatFor(format, characteristics)
                    if (androidFormat == null) {
                        emptyList()
                    } else {
                        map?.getOutputSizes(androidFormat)
                            .orEmpty()
                            .map { "${it.width}x${it.height}" }
                            .distinct()
                    }
                }

                CameraInfo(
                    id = id,
                    facing = facing,
                    available = availability[id] ?: true,
                    resolutionsByFormat = resolutionsByFormat,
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
    override fun capture(
        id: String,
        format: CameraFormat,
        resolution: String,
        flash: String,
        quality: Int?
    ): ByteArray {
        val parts = resolution.split('x')
        val size = Size(parts[0].toInt(), parts[1].toInt())
        val thread = HandlerThread("phonefs-camera-capture").apply { start() }
        val handler = Handler(thread.looper)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val characteristics = manager.getCameraCharacteristics(id)
        val androidFormat = imageFormatFor(format, characteristics)
            ?: throw IllegalStateException("${format.label} is not supported on camera '$id'")
        val reader = ImageReader.newInstance(size.width, size.height, androidFormat, 1)
        val previewReader = selectPreviewSize(characteristics)?.let { previewSize ->
            ImageReader.newInstance(previewSize.width, previewSize.height, ImageFormat.YUV_420_888, 2)
        }
        val capturedImage = AtomicReference<Image?>()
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
            val sessionCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(value: CameraCaptureSession) {
                    session = value
                    sessionReady.countDown()
                }

                override fun onConfigureFailed(value: CameraCaptureSession) {
                    sessionError.set(IllegalStateException("Could not configure capture"))
                    sessionReady.countDown()
                }
            }
            val surfaces = buildList {
                add(reader.surface)
                previewReader?.let { add(it.surface) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    surfaces.map { OutputConfiguration(it) },
                    Executor { handler.post(it) },
                    sessionCallback
                )
                openedCamera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                openedCamera.createCaptureSession(surfaces, sessionCallback, handler)
            }
            check(sessionReady.await(10, TimeUnit.SECONDS)) { "Timed out configuring camera" }
            sessionError.get()?.let { throw it }
            val openedSession = checkNotNull(session)
            if (previewReader != null) {
                runPreviewAndPrecapture(
                    camera = openedCamera,
                    session = openedSession,
                    previewReader = previewReader,
                    flash = flash,
                    characteristics = characteristics,
                    handler = handler
                )
            }
            val imageLatch = CountDownLatch(1)
            val resultLatch = CountDownLatch(1)
            val captureResult = AtomicReference<TotalCaptureResult?>()
            reader.setOnImageAvailableListener({ source ->
                capturedImage.set(source.acquireNextImage())
                imageLatch.countDown()
            }, handler)
            val request = openedCamera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                if (format.supportsQuality && quality != null) {
                    set(CaptureRequest.JPEG_QUALITY, quality.toByte())
                }
                configureFlashAndAe(this, flash, characteristics)
            }.build()
            openedSession.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    captureResult.set(result)
                    resultLatch.countDown()
                }
            }, handler)
            check(imageLatch.await(15, TimeUnit.SECONDS)) { "Timed out capturing ${format.label}" }
            if (format == CameraFormat.DNG) {
                check(resultLatch.await(15, TimeUnit.SECONDS)) { "Timed out waiting for DNG capture metadata" }
            }
            sessionError.get()?.let { throw it }
            val image = checkNotNull(capturedImage.getAndSet(null)) { "Camera returned no ${format.label} image" }
            return image.use { encodeImage(format, it, characteristics, captureResult.get()) }
        } catch (e: CameraAccessException) {
            val detail = if (e.reason == CameraAccessException.CAMERA_DISABLED) {
                "Camera '$id' is disabled by Android policy. Wake and unlock the phone, then retry. ${e.message}"
            } else {
                "Camera '$id' is unavailable: ${e.message}"
            }
            throw IllegalStateException(detail, e)
        } finally {
            try {
                capturedImage.getAndSet(null)?.close()
            } catch (_: Exception) {
            }
            try {
                session?.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                session?.close()
            } catch (_: Exception) {
            }
            try {
                device?.close()
            } catch (_: Exception) {
            }
            previewReader?.close()
            reader.close()
            thread.quitSafely()
            thread.join(1000)
        }
    }

    private fun selectPreviewSize(characteristics: CameraCharacteristics): Size? {
        val sizes = characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            .orEmpty()
        return sizes.filter { it.width <= 640 && it.height <= 480 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }
    }

    private fun configureFlashAndAe(
        builder: CaptureRequest.Builder,
        flash: String,
        characteristics: CameraCharacteristics
    ) {
        val aeModes = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES) ?: intArrayOf()
        when (flash) {
            "torch" -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            "on" -> {
                if (CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH in aeModes) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                }
            }
            "auto" -> {
                if (CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH in aeModes) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                }
            }
            else -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
        }
    }

    private fun runPreviewAndPrecapture(
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewReader: ImageReader,
        flash: String,
        characteristics: CameraCharacteristics,
        handler: Handler
    ) {
        previewReader.setOnImageAvailableListener({ source ->
            try {
                source.acquireLatestImage()?.close()
            } catch (_: Exception) {
            }
        }, handler)

        val previewRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewReader.surface)
            configureFlashAndAe(this, flash, characteristics)
        }.build()

        val needsPrecapture = flash == "on" || flash == "auto"
        val warmupLatch = CountDownLatch(1)
        val precaptureLatch = CountDownLatch(1)
        var precaptureRequest: CaptureRequest? = null
        var precaptureFrameNumber = Long.MAX_VALUE
        var warmupFrames = 0
        var sawPrecapture = false
        var framesSincePrecapture = 0

        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                timestamp: Long,
                frameNumber: Long
            ) {
                if (request === precaptureRequest) {
                    precaptureFrameNumber = frameNumber
                }
            }

            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                val settled = aeState == null ||
                    aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    aeState == CaptureResult.CONTROL_AE_STATE_LOCKED

                warmupFrames++
                if (warmupLatch.count > 0) {
                    val warmupDone = when {
                        needsPrecapture ->
                            (warmupFrames >= 2 && aeState != CaptureResult.CONTROL_AE_STATE_INACTIVE) ||
                                warmupFrames >= 5
                        flash == "torch" ->
                            (warmupFrames >= 3 && settled) || warmupFrames >= 12
                        else ->
                            (warmupFrames >= 2 && settled) || warmupFrames >= 10
                    }
                    if (warmupDone) warmupLatch.countDown()
                }

                if (needsPrecapture && precaptureLatch.count > 0 && result.frameNumber >= precaptureFrameNumber) {
                    framesSincePrecapture++
                    if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                        sawPrecapture = true
                    } else if (sawPrecapture || (framesSincePrecapture >= 8 && settled)) {
                        precaptureLatch.countDown()
                    }
                }
            }
        }

        session.setRepeatingRequest(previewRequest, callback, handler)
        warmupLatch.await(if (flash == "torch") 1500 else 1000, TimeUnit.MILLISECONDS)

        if (needsPrecapture) {
            val trigger = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewReader.surface)
                configureFlashAndAe(this, flash, characteristics)
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            }.build()
            precaptureRequest = trigger
            session.capture(trigger, callback, handler)
            precaptureLatch.await(3000, TimeUnit.MILLISECONDS)
        }
    }

    private fun encodeImage(
        format: CameraFormat,
        image: Image,
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult?
    ): ByteArray {
        return when (format) {
            CameraFormat.JPEG,
            CameraFormat.HEIC,
            CameraFormat.JPEG_R,
            CameraFormat.HEIC_ULTRAHDR -> {
                val buffer = image.planes[0].buffer
                ByteArray(buffer.remaining()).also(buffer::get)
            }
            CameraFormat.PNG -> encodeYuvToPng(image)
            CameraFormat.DNG -> {
                val result = checkNotNull(captureResult) { "Missing capture result for DNG encoding" }
                ByteArrayOutputStream().use { out ->
                    DngCreator(characteristics, result).use { creator ->
                        creator.writeImage(out, image)
                    }
                    out.toByteArray()
                }
            }
        }
    }

    private fun encodeYuvToPng(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val yRowOffset = y * yRowStride
            val uvRow = y / 2
            val uRowOffset = uvRow * uRowStride
            val vRowOffset = uvRow * vRowStride
            val pixelRowOffset = y * width
            for (x in 0 until width) {
                val yVal = yBuffer.get(yRowOffset + x * yPixelStride).toInt() and 0xFF
                val uvCol = x / 2
                val uVal = (uBuffer.get(uRowOffset + uvCol * uPixelStride).toInt() and 0xFF) - 128
                val vVal = (vBuffer.get(vRowOffset + uvCol * vPixelStride).toInt() and 0xFF) - 128
                val r = (yVal + ((1436 * vVal) shr 10)).coerceIn(0, 255)
                val g = (yVal - ((352 * uVal + 731 * vVal) shr 10)).coerceIn(0, 255)
                val b = (yVal + ((1815 * uVal) shr 10)).coerceIn(0, 255)
                pixels[pixelRowOffset + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Failed to compress PNG" }
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

class CameraProvider(private val source: CameraSource) : VfsDriver {
    constructor(context: Context) : this(AndroidCameraSource(context.applicationContext))

    private val permission = setOf(VfsPermissions.CAMERA)

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/camera")
        val cameras = source.cameras()
        registry.registerFile(
            "/camera/present",
            StaticFileNode(
                content = "${cameras.isNotEmpty()}\n",
                doc = "Whether any camera hardware is present (true/false)"
            )
        )

        val facings = listOf("back", "front", "external")
        val byFacing = facings.associateWith { facing -> cameras.filter { it.facing == facing } }
        val defaultCamera = byFacing["back"]?.firstOrNull()
            ?: byFacing["front"]?.firstOrNull()
            ?: byFacing["external"]?.firstOrNull()
            ?: cameras.firstOrNull()
        registerSlot(registry, "/camera/default", defaultCamera)

        for (facing in facings) {
            val facingCameras = byFacing[facing].orEmpty()
            val facingBase = "/camera/$facing"
            registry.registerDirectory(facingBase)
            registry.registerFile(
                "$facingBase/present",
                StaticFileNode(
                    content = "${facingCameras.isNotEmpty()}\n",
                    doc = "Whether a $facing camera is present (true/false)"
                )
            )
            registerSlot(registry, "$facingBase/default", facingCameras.firstOrNull())
            facingCameras.forEachIndexed { index, camera ->
                registerSlot(registry, "$facingBase/$index", camera)
            }
        }
    }

    private fun registerSlot(registry: VfsRegistry, base: String, info: CameraInfo?) {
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
        val supportedFormats = CameraFormat.entries.filter {
            info?.resolutionsByFormat?.get(it).orEmpty().isNotEmpty()
        }
        val formatsContent = supportedFormats.joinToString(
            separator = "\n",
            postfix = if (supportedFormats.isEmpty()) "" else "\n"
        ) { it.id }
        val formatsDoc = "Supported capture formats (${CameraFormat.entries.joinToString(", ") { it.id }})"
        registry.registerFile(
            "$base/formats",
            if (info != null && supportedFormats.isNotEmpty()) {
                protectedStatic(formatsContent, formatsDoc)
            } else {
                protectedStatic("", formatsDoc, false)
            }
        )
        for (format in CameraFormat.entries) {
            val sizes = info?.resolutionsByFormat?.get(format).orEmpty()
            val resolutionContent = sizes.joinToString(
                separator = "\n",
                postfix = if (sizes.isEmpty()) "" else "\n"
            )
            val resolutionDoc = "Supported ${format.label} sizes (<width>x<height>)"
            registry.registerFile(
                "$base/resolutions_${format.id}",
                if (info != null && sizes.isNotEmpty()) {
                    protectedStatic(resolutionContent, resolutionDoc)
                } else {
                    protectedStatic("", resolutionDoc, false)
                }
            )
            val args = buildList {
                add(
                    ActionArg(
                        name = "resolution",
                        type = ArgType.Choice(sizes.ifEmpty { listOf("unsupported") }),
                        default = sizes.maxByOrNull { size ->
                            val width = size.substringBefore('x').toLongOrNull() ?: 0
                            val height = size.substringAfter('x').toLongOrNull() ?: 0
                            width * height
                        } ?: "unsupported",
                        doc = "${format.label} output size"
                    )
                )
                add(
                    ActionArg(
                        name = "flash",
                        type = ArgType.Choice(
                            if (info?.flash == true) listOf("off", "auto", "on", "torch") else listOf("off")
                        ),
                        default = "off",
                        doc = "Capture flash mode (off, auto, on, torch)"
                    )
                )
                if (format.supportsQuality) {
                    add(
                        ActionArg(
                            name = "quality",
                            type = ArgType.Integer(1, 100),
                            default = "90",
                            doc = "${format.label} quality (1-100)"
                        )
                    )
                }
            }
            registry.registerFile("$base/capture_${format.id}", object : FileNode {
                override val doc = "Capture a still ${format.label} photo"
                override val capabilities = setOf(VfsOperation.ACTION)
                override val isBinary = true
                override val actionArgs = args
                override fun isSupported() = info != null && sizes.isNotEmpty()
                override fun requiredPermissions(op: VfsOperation) = permission
                override fun read() = throw UnsupportedOperationException()
                override fun action(args: ActionArgs): ActionOutput = ActionOutput.Binary(
                    source.capture(
                        info!!.id,
                        format,
                        args.string("resolution"),
                        args.string("flash"),
                        if (format.supportsQuality) args.int("quality") else null
                    )
                )
            })
        }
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
        registry.registerFile(
            "$base/present",
            StaticFileNode(
                content = "${unit != null}\n",
                doc = "Whether this camera has a flash unit (true/false)"
            )
        )
        registry.registerFile("$base/enabled", object : WritableFileNode<Boolean> {
            override val doc = "Whether the torch is turned on (true/false)"
            override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
            override fun isSupported() = unit != null
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${torch!!.getState(unit.id).enabled}\n"
            override fun validateInput(content: String) = ValueParsers.boolean("enabled")(content)
            override fun writeValue(value: Boolean) = torch!!.setEnabled(unit.id, value)
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit.id) { emit(read()) }
        })
        registry.registerFile("$base/available", object : FileNode {
            override val doc = "Whether the torch is currently usable (true/false)"; override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
            override fun isSupported() = unit != null
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${torch!!.getState(unit.id).available}\n"
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit.id) { emit(read()) }
        })
        val adjustable = unit?.maxStrength?.let { it > 1 } == true
        registry.registerFile("$base/strength", object : WritableFileNode<Int> {
            override val doc = "Torch brightness level"; override val capabilities = setOf(VfsOperation.READ, VfsOperation.WRITE, VfsOperation.WATCH)
            override fun isSupported() = adjustable
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${torch!!.getState(unit.id).strength}\n"
            override fun validateInput(content: String) = ValueParsers.integer("strength", 0..(unit?.maxStrength ?: 0))(content)
            override fun writeValue(value: Int) = torch!!.setStrength(unit.id, value)
            override fun subscribe(emit: (String) -> Unit) = torch!!.watchState(unit.id) { emit(read()) }
        })
        registry.registerFile("$base/max_strength", object : FileNode {
            override val doc = "Maximum supported torch brightness level"
            override fun isSupported() = adjustable
            override fun requiredPermissions(op: VfsOperation) = permission
            override fun read() = "${unit!!.maxStrength}\n"
        })
    }
}
