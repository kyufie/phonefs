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
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

data class SensorSpec(
    val type: Int,
    val dirName: String,
    val description: String,
    val valueCount: Int = 1,
    val requiredPermissions: Set<VfsPermission> = emptySet()
) {
    fun format(values: FloatArray): String {
        val count = minOf(valueCount, values.size)
        return if (count <= 0) {
            "\n"
        } else {
            (0 until count).joinToString(" ") { values[it].toString() } + "\n"
        }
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
        registry.registerDirectory("/sensors")
        for (spec in specs) {
            val rawList = manager?.getSensorList(spec.type).orEmpty()
            val typeBase = "/sensors/${spec.dirName}"
            registry.registerDirectory(typeBase)
            registry.registerFile(
                "$typeBase/present",
                StaticFileNode(
                    content = "${rawList.isNotEmpty()}\n",
                    doc = "Whether a ${spec.dirName} sensor is present (true/false)"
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
        val supported = { sensor != null }
        fun metaNode(doc: String, value: (Sensor) -> Any): FileNode {
            return if (sensor != null) {
                StaticFileNode("${value(sensor)}\n", doc = doc)
            } else {
                StaticFileNode("", doc = doc, supported = supported)
            }
        }

        val valueNode: FileNode = if (sensor != null) {
            SensorValueNode(sensor, spec)
        } else {
            object : FileNode {
                override val doc = spec.description
                override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)
                override fun isSupported() = false
                override fun read() = ""
            }
        }

        return DirectoryNode().apply {
            put("value", valueNode)
            put("name", metaNode("Hardware sensor name") { it.name })
            put("vendor", metaNode("Hardware sensor vendor") { it.vendor })
            put("version", metaNode("Sensor driver version") { it.version })
            put("max_range", metaNode("Maximum measurement range") { it.maximumRange })
            put("resolution", metaNode("Smallest detectable change") { it.resolution })
            put("wakeup", metaNode("Whether sensor is a wake-up sensor (true/false)") { it.isWakeUpSensor })
        }
    }

    private inner class SensorValueNode(
        private val sensor: Sensor,
        private val spec: SensorSpec
    ) : FileNode {

        override val doc: String = spec.description

        override val capabilities: Set<VfsOperation> = setOf(VfsOperation.READ, VfsOperation.WATCH)

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            spec.requiredPermissions

        @Volatile
        private var lastKnown: FloatArray? = null

        override fun read(): String {
            val values = readSample()
            return spec.format(values)
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var baseline: FloatArray? = lastKnown?.copyOf()
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val raw = event?.values ?: return
                    val snapshot = raw.copyOf()
                    lastKnown = snapshot

                    val formatted = synchronized(stateLock) {
                        val currentBaseline = baseline
                        if (currentBaseline == null) {
                            baseline = snapshot
                            null
                        } else if (!snapshot.contentEquals(currentBaseline)) {
                            baseline = snapshot
                            spec.format(snapshot)
                        } else {
                            null
                        }
                    }
                    if (formatted != null) {
                        emit(formatted)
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

        val DEFAULT_SPECS: List<SensorSpec> = listOf(
            SensorSpec(Sensor.TYPE_LIGHT, "light", "Ambient light illuminance (lux)", valueCount = 1),
            SensorSpec(Sensor.TYPE_PROXIMITY, "proximity", "Proximity distance (cm)", valueCount = 1),
            SensorSpec(Sensor.TYPE_ACCELEROMETER, "accelerometer", "3-axis acceleration including gravity (m/s^2)", valueCount = 3),
            SensorSpec(Sensor.TYPE_GYROSCOPE, "gyroscope", "3-axis angular velocity (rad/s)", valueCount = 3),
            SensorSpec(Sensor.TYPE_MAGNETIC_FIELD, "magnetic_field", "3-axis geomagnetic field (uT)", valueCount = 3),
            SensorSpec(Sensor.TYPE_GRAVITY, "gravity", "3-axis gravity vector (m/s^2)", valueCount = 3),
            SensorSpec(Sensor.TYPE_LINEAR_ACCELERATION, "linear_acceleration", "3-axis linear acceleration excluding gravity (m/s^2)", valueCount = 3),
            SensorSpec(Sensor.TYPE_ROTATION_VECTOR, "rotation_vector", "Device orientation rotation vector (x y z w)", valueCount = 4),
            SensorSpec(Sensor.TYPE_PRESSURE, "pressure", "Ambient air pressure (hPa)", valueCount = 1),
            SensorSpec(Sensor.TYPE_AMBIENT_TEMPERATURE, "ambient_temperature", "Ambient air temperature (C)", valueCount = 1),
            SensorSpec(Sensor.TYPE_RELATIVE_HUMIDITY, "humidity", "Relative ambient humidity (%)", valueCount = 1),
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
