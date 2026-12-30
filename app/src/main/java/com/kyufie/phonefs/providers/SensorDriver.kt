package com.kyufie.phonefs.providers

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.kyufie.phonefs.vfs.DirectoryNode
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ReadableFileNode
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.TextOutputFormat
import com.kyufie.phonefs.vfs.UnsupportedReadableNode
import com.kyufie.phonefs.vfs.UnsupportedWatchableNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.VfsUnit
import com.kyufie.phonefs.vfs.WatchableFileNode
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class SensorSpec(
    val type: Int,
    val dirName: String,
    val description: String,
    val unit: VfsUnit? = null,
    val valueCount: Int = 1,
    val requiredPermissions: Set<VfsPermission> = emptySet()
) {
    fun extractValues(values: FloatArray): List<Float> {
        val count = minOf(valueCount, values.size)
        return List(count) { values[it] }
    }
}

class SensorDriver(
    context: Context,
    private val specs: List<SensorSpec> = DEFAULT_SPECS
) : VfsDriver {

    private val sensorManager: SensorManager? by lazy {
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    }

    private val sensorHandler: Handler by lazy {
        val thread = HandlerThread("phonefs-sensor-thread").apply { start() }
        Handler(thread.looper)
    }

    override fun register(registry: VfsRegistry) {
        val manager = sensorManager
        registry.registerDirectory("/sensor")
        for (spec in specs) {
            val rawList = manager?.getSensorList(spec.type).orEmpty()
            val typeBase = "/sensor/${spec.dirName}"
            registry.registerDirectory(typeBase)
            registry.registerFile(
                "$typeBase/present",
                StaticFileNode.bool(
                    value = rawList.isNotEmpty(),
                    doc = "Whether a ${spec.dirName} sensor is present"
                )
            )
            if (rawList.isEmpty()) {
                registry.registerDirectory(
                    "$typeBase/default",
                    buildSensorDirectory(null, spec)
                )
                continue
            }

            val defaultSensor = manager?.getDefaultSensor(spec.type)
            val ordered = if (defaultSensor != null && rawList.contains(defaultSensor)) {
                listOf(defaultSensor) + rawList.filter { it !== defaultSensor }
            } else {
                rawList
            }

            ordered.forEachIndexed { index, sensor ->
                registry.registerDirectory(
                    "$typeBase/$index",
                    buildSensorDirectory(sensor, spec)
                )
            }

            val resolvedDefault = defaultSensor ?: ordered.first()
            registry.registerDirectory(
                "$typeBase/default",
                buildSensorDirectory(resolvedDefault, spec)
            )
        }
    }

    private fun buildSensorDirectory(sensor: Sensor?, spec: SensorSpec): DirectoryNode {
        fun <T> metaNode(
            format: OutputFormat<T>,
            doc: String,
            unit: VfsUnit? = null,
            value: (Sensor) -> T
        ): FileNode {
            return if (sensor != null) {
                StaticFileNode(value(sensor), format, doc = doc, unit = unit)
            } else {
                UnsupportedReadableNode(format, doc = doc, unit = unit)
            }
        }

        val valueNode: FileNode = if (sensor != null) {
            SensorValueNode(sensor, spec)
        } else {
            UnsupportedWatchableNode(
                outputFormat = VALUE_FORMAT,
                doc = spec.description,
                unit = spec.unit,
                permissions = spec.requiredPermissions
            )
        }

        return DirectoryNode().apply {
            put("value", valueNode)
            put("name", metaNode(OutputFormats.Line(), "Hardware sensor name") { it.name })
            put("vendor", metaNode(OutputFormats.Line(), "Hardware sensor vendor") { it.vendor })
            put("version", metaNode(OutputFormats.Integer, "Sensor driver version") { it.version })
            put("max_range", metaNode(OutputFormats.FloatDecimal, "Maximum measurement range", spec.unit) { it.maximumRange })
            put("resolution", metaNode(OutputFormats.FloatDecimal, "Smallest detectable change", spec.unit) { it.resolution })
            put("wakeup", metaNode(OutputFormats.Bool, "Whether sensor is a wake-up sensor") { it.isWakeUpSensor })
        }
    }

    private inner class SensorValueNode(
        private val sensor: Sensor,
        private val spec: SensorSpec
    ) : ReadableFileNode<List<Float>>, WatchableFileNode<List<Float>> {

        override val doc: String = spec.description
        override val unit: VfsUnit? = spec.unit
        override val outputFormat: TextOutputFormat<List<Float>> = VALUE_FORMAT

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            spec.requiredPermissions

        @Volatile
        private var lastKnown: FloatArray? = null

        override fun readValue(): List<Float> {
            return spec.extractValues(readSample())
        }

        override fun subscribe(emit: (List<Float>) -> Unit): () -> Unit {
            val stateLock = Any()
            var baseline: FloatArray? = lastKnown?.copyOf()
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val raw = event?.values ?: return
                    val snapshot = raw.copyOf()
                    lastKnown = snapshot

                    val next = synchronized(stateLock) {
                        val currentBaseline = baseline
                        if (currentBaseline == null) {
                            baseline = snapshot
                            null
                        } else if (!snapshot.contentEquals(currentBaseline)) {
                            baseline = snapshot
                            spec.extractValues(snapshot)
                        } else {
                            null
                        }
                    }
                    if (next != null) {
                        emit(next)
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            sensorManager?.registerListener(
                listener,
                sensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                sensorHandler
            )
            return {
                sensorManager?.unregisterListener(listener)
            }
        }

        private fun readSample(): FloatArray {
            val manager = sensorManager ?: return lastKnown ?: FloatArray(spec.valueCount)
            val future = CompletableFuture<FloatArray>()
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val raw = event?.values ?: return
                    val snapshot = raw.copyOf()
                    lastKnown = snapshot
                    future.complete(snapshot)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            val registered = manager.registerListener(
                listener,
                sensor,
                SensorManager.SENSOR_DELAY_GAME,
                sensorHandler
            )
            if (!registered) {
                return lastKnown ?: FloatArray(spec.valueCount)
            }

            return try {
                future.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                lastKnown ?: return FloatArray(spec.valueCount)
            } finally {
                manager.unregisterListener(listener)
            }
        }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 2000L

        private val VALUE_FORMAT = OutputFormats.Delimited(
            itemFormat = OutputFormats.FloatDecimal,
            separator = " ",
            emptyToken = ""
        )

        val DEFAULT_SPECS: List<SensorSpec> = listOf(
            SensorSpec(Sensor.TYPE_LIGHT, "light", "Ambient light illuminance", unit = VfsUnit.LUX, valueCount = 1),
            SensorSpec(Sensor.TYPE_PROXIMITY, "proximity", "Proximity distance", unit = VfsUnit.CENTIMETERS, valueCount = 1),
            SensorSpec(Sensor.TYPE_ACCELEROMETER, "accelerometer", "3-axis acceleration including gravity", unit = VfsUnit.METERS_PER_SECOND_SQ, valueCount = 3),
            SensorSpec(Sensor.TYPE_GYROSCOPE, "gyroscope", "3-axis angular velocity", unit = VfsUnit.RADIANS_PER_SECOND, valueCount = 3),
            SensorSpec(Sensor.TYPE_MAGNETIC_FIELD, "magnetic_field", "3-axis geomagnetic field", unit = VfsUnit.MICROTESLA, valueCount = 3),
            SensorSpec(Sensor.TYPE_GRAVITY, "gravity", "3-axis gravity vector", unit = VfsUnit.METERS_PER_SECOND_SQ, valueCount = 3),
            SensorSpec(Sensor.TYPE_LINEAR_ACCELERATION, "linear_acceleration", "3-axis linear acceleration excluding gravity", unit = VfsUnit.METERS_PER_SECOND_SQ, valueCount = 3),
            SensorSpec(Sensor.TYPE_ROTATION_VECTOR, "rotation_vector", "Device orientation rotation vector (x y z w)", valueCount = 4),
            SensorSpec(Sensor.TYPE_PRESSURE, "pressure", "Ambient air pressure", unit = VfsUnit.HECTOPASCALS, valueCount = 1),
            SensorSpec(Sensor.TYPE_AMBIENT_TEMPERATURE, "ambient_temperature", "Ambient air temperature", unit = VfsUnit.CELSIUS, valueCount = 1),
            SensorSpec(Sensor.TYPE_RELATIVE_HUMIDITY, "humidity", "Relative ambient humidity", unit = VfsUnit.PERCENT, valueCount = 1),
            SensorSpec(
                Sensor.TYPE_STEP_COUNTER,
                "step_counter",
                "Total steps since last reboot",
                valueCount = 1,
                requiredPermissions = setOf(VfsPermissions.ACTIVITY_RECOGNITION)
            )
        )
    }
}
