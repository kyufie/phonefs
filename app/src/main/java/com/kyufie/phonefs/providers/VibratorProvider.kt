package com.kyufie.phonefs.providers

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.StaticFileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsRegistry

data class VibratorInfo(
    val slot: String,
    val hasAmplitudeControl: Boolean
)

interface VibratorSource {
    fun defaultVibrator(): VibratorInfo?
    fun vibrators(): List<VibratorInfo>
    fun vibrate(slot: String, durationMs: Long, amplitude: Int?)
    fun pattern(slot: String, timingsMs: LongArray, amplitudes: IntArray?, repeat: Int)
    fun cancel(slot: String)
}

class AndroidVibratorSource(context: Context) : VibratorSource {
    private val app = context.applicationContext

    override fun defaultVibrator(): VibratorInfo? {
        val vibrator = resolveVibrator("default") ?: return null
        if (!vibrator.hasVibrator()) return null
        return VibratorInfo(
            slot = "default",
            hasAmplitudeControl = supportsAmplitude(vibrator)
        )
    }

    override fun vibrators(): List<VibratorInfo> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = app.getSystemService(VibratorManager::class.java) ?: return emptyList()
            return manager.vibratorIds.toList().mapNotNull { id ->
                val vibrator = manager.getVibrator(id)
                if (!vibrator.hasVibrator()) return@mapNotNull null
                VibratorInfo(
                    slot = id.toString(),
                    hasAmplitudeControl = supportsAmplitude(vibrator)
                )
            }
        }
        val legacy = legacyVibrator() ?: return emptyList()
        if (!legacy.hasVibrator()) return emptyList()
        return listOf(
            VibratorInfo(
                slot = "0",
                hasAmplitudeControl = supportsAmplitude(legacy)
            )
        )
    }

    override fun vibrate(slot: String, durationMs: Long, amplitude: Int?) {
        val vibrator = requireVibrator(slot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val amp = amplitude ?: VibrationEffect.DEFAULT_AMPLITUDE
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amp))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    override fun pattern(slot: String, timingsMs: LongArray, amplitudes: IntArray?, repeat: Int) {
        val vibrator = requireVibrator(slot)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val effect = if (amplitudes != null) {
                VibrationEffect.createWaveform(timingsMs, amplitudes, repeat)
            } else {
                VibrationEffect.createWaveform(timingsMs, repeat)
            }
            vibrator.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(timingsMs, repeat)
        }
    }

    override fun cancel(slot: String) {
        requireVibrator(slot).cancel()
    }

    private fun requireVibrator(slot: String): Vibrator {
        return resolveVibrator(slot)?.takeIf { it.hasVibrator() }
            ?: throw ProviderException.InvalidValueException("Vibrator '$slot' is not available")
    }

    private fun resolveVibrator(slot: String): Vibrator? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = app.getSystemService(VibratorManager::class.java) ?: return null
            if (slot == "default") return manager.defaultVibrator
            val id = slot.toIntOrNull() ?: return null
            if (id !in manager.vibratorIds) return null
            return manager.getVibrator(id)
        }
        if (slot != "default" && slot != "0") return null
        return legacyVibrator()
    }

    @Suppress("DEPRECATION")
    private fun legacyVibrator(): Vibrator? =
        app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    private fun supportsAmplitude(vibrator: Vibrator): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.hasAmplitudeControl()
        } else {
            false
        }
    }
}

class VibratorProvider(private val source: VibratorSource) : VfsDriver {
    constructor(context: Context) : this(AndroidVibratorSource(context.applicationContext))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/vibrator")
        registry.registerFile(
            "/vibrator/has_vibrator",
            StaticFileNode(
                content = "${source.defaultVibrator() != null}\n",
                doc = "Whether the device has vibrator hardware (true/false)"
            )
        )

        registerSlot(registry, "default", source.defaultVibrator())
        for (info in source.vibrators()) {
            registerSlot(registry, info.slot, info)
        }
    }

    private fun registerSlot(registry: VfsRegistry, slot: String, info: VibratorInfo?) {
        val base = "/vibrator/$slot"
        val supported = { info != null }
        registry.registerDirectory(base)

        registry.registerFile(
            "$base/has_amplitude_control",
            StaticFileNode(
                content = info?.let { "${it.hasAmplitudeControl}\n" } ?: "",
                doc = "Whether this vibrator supports amplitude control (true/false)",
                supported = supported
            )
        )
        registry.registerFile("$base/vibrate", object : FileNode {
            override val doc = "Trigger a one-shot vibration, preempting any active vibration"
            override val capabilities = setOf(VfsOperation.ACTION)
            override val actionArgs = listOf(
                ActionArg(
                    name = "duration_ms",
                    type = ArgType.Integer(min = 1),
                    required = true,
                    doc = "Vibration duration in milliseconds (>= 1)"
                ),
                ActionArg(
                    name = "amplitude",
                    type = ArgType.Integer(min = 1, max = 255),
                    required = false,
                    doc = "Vibration amplitude (1-255, default is device default)"
                )
            )

            override fun isSupported() = supported()
            override fun read(): String = throw UnsupportedOperationException("Vibrate node is action-only")
            override fun action(args: ActionArgs): ActionOutput {
                val target = checkNotNull(info)
                val durationMs = args.int("duration_ms").toLong()
                val amplitude = args.optionalInt("amplitude")
                if (amplitude != null && !target.hasAmplitudeControl) {
                    throw ProviderException.InvalidValueException(
                        "Vibrator '${target.slot}' does not support amplitude control"
                    )
                }
                source.vibrate(slot, durationMs, amplitude)
                return ActionOutput.Text("ok\n")
            }
        })

        registry.registerFile("$base/pattern", object : FileNode {
            override val doc = "Trigger a waveform vibration pattern, preempting any active vibration"
            override val capabilities = setOf(VfsOperation.ACTION)
            override val actionArgs = listOf(
                ActionArg(
                    name = "timings_ms",
                    type = ArgType.Text(),
                    required = true,
                    doc = "Comma-separated non-negative durations in milliseconds (e.g. 0,200,100,200)"
                ),
                ActionArg(
                    name = "amplitudes",
                    type = ArgType.Text(),
                    required = false,
                    doc = "Comma-separated amplitudes (0-255) matching timings_ms length"
                ),
                ActionArg(
                    name = "repeat",
                    type = ArgType.Integer(min = -1),
                    required = false,
                    default = "-1",
                    doc = "Index in timings_ms to repeat from, or -1 for no repeat"
                )
            )

            override fun isSupported() = supported()
            override fun read(): String = throw UnsupportedOperationException("Pattern node is action-only")
            override fun action(args: ActionArgs): ActionOutput {
                val target = checkNotNull(info)
                val timings = parseTimings(args.string("timings_ms"))
                val repeat = args.int("repeat")
                if (repeat != -1 && repeat !in timings.indices) {
                    throw ProviderException.InvalidValueException(
                        "Argument 'repeat' must be -1 or in 0..${timings.lastIndex}: $repeat"
                    )
                }
                val amplitudes = args.optionalString("amplitudes")?.let { raw ->
                    if (!target.hasAmplitudeControl) {
                        throw ProviderException.InvalidValueException(
                            "Vibrator '${target.slot}' does not support amplitude control"
                        )
                    }
                    parseAmplitudes(raw, timings.size)
                }
                source.pattern(slot, timings, amplitudes, repeat)
                return ActionOutput.Text("ok\n")
            }
        })

        registry.registerFile("$base/cancel", object : FileNode {
            override val doc = "Stop any ongoing vibration on this vibrator"
            override val capabilities = setOf(VfsOperation.ACTION)

            override fun isSupported() = supported()
            override fun read(): String = throw UnsupportedOperationException("Cancel node is action-only")
            override fun action(args: ActionArgs): ActionOutput {
                source.cancel(slot)
                return ActionOutput.Text("ok\n")
            }
        })
    }

    private fun parseTimings(raw: String): LongArray {
        val parts = raw.split(',').map { it.trim() }
        if (parts.isEmpty() || parts.any { it.isEmpty() }) {
            throw ProviderException.InvalidValueException(
                "Argument 'timings_ms' must be a comma-separated list of non-negative integers: $raw"
            )
        }
        val parsed = LongArray(parts.size) { index ->
            val value = parts[index].toLongOrNull()
                ?: throw ProviderException.InvalidValueException(
                    "Invalid timing '${parts[index]}' in timings_ms: expected integer"
                )
            if (value < 0) {
                throw ProviderException.InvalidValueException(
                    "Timing in timings_ms must be >= 0: $value"
                )
            }
            value
        }
        if (parsed.all { it == 0L }) {
            throw ProviderException.InvalidValueException(
                "Argument 'timings_ms' must contain at least one positive duration"
            )
        }
        return parsed
    }

    private fun parseAmplitudes(raw: String, expectedSize: Int): IntArray {
        val parts = raw.split(',').map { it.trim() }
        if (parts.size != expectedSize || parts.any { it.isEmpty() }) {
            throw ProviderException.InvalidValueException(
                "Argument 'amplitudes' must contain $expectedSize comma-separated integers (0-255): $raw"
            )
        }
        return IntArray(parts.size) { index ->
            val value = parts[index].toIntOrNull()
                ?: throw ProviderException.InvalidValueException(
                    "Invalid amplitude '${parts[index]}' in amplitudes: expected integer"
                )
            if (value !in 0..255) {
                throw ProviderException.InvalidValueException(
                    "Amplitude in amplitudes must be in 0..255: $value"
                )
            }
            value
        }
    }
}
