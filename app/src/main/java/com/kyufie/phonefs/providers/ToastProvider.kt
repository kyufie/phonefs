package com.kyufie.phonefs.providers

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry

enum class ToastDuration(val wireName: String) {
    SHORT("short"),
    LONG("long");

    companion object {
        fun parse(value: String): ToastDuration? = entries.firstOrNull { it.wireName == value }
    }
}

interface ToastSource {
    fun show(text: String, duration: ToastDuration)
}

class AndroidToastSource(context: Context) : ToastSource {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun show(text: String, duration: ToastDuration) {
        val length = when (duration) {
            ToastDuration.SHORT -> Toast.LENGTH_SHORT
            ToastDuration.LONG -> Toast.LENGTH_LONG
        }
        mainHandler.post {
            Toast.makeText(appContext, text, length).show()
        }
    }
}

class ToastProvider(
    private val source: ToastSource
) : VfsDriver {
    constructor(context: Context) : this(AndroidToastSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/toast")
        registry.registerFile("/toast/show", showNode())
    }

    private fun showNode(): ActionFileNode = object : ActionFileNode {
        override val doc: String = "Show a toast message on the device screen"
        override val outputFormat: OutputFormat<*> = OutputFormats.Ok
        override val actionArgs: List<ActionArg> = listOf(
            ActionArg(
                name = "text",
                type = ArgType.Text(),
                required = true,
                doc = "Message text to display"
            ),
            ActionArg(
                name = "duration",
                type = ArgType.Choice(ToastDuration.entries.map { it.wireName }),
                default = ToastDuration.SHORT.wireName,
                doc = "Display duration"
            )
        )

        override fun action(args: ActionArgs): ActionOutput {
            val text = args.string("text")
            if (text.isBlank()) {
                throw ProviderException.InvalidValueException("Toast text must not be blank")
            }
            val durationRaw = args.string("duration")
            val duration = ToastDuration.parse(durationRaw)
                ?: throw ProviderException.InvalidValueException("Invalid duration: $durationRaw")
            source.show(text, duration)
            return ActionOutput.Ok
        }
    }
}
