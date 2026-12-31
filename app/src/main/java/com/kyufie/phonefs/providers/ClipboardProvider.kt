package com.kyufie.phonefs.providers

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormat
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WritableFileNode

interface ClipboardSource {
    fun setText(text: String)
    fun clear()
}

class AndroidClipboardSource(context: Context) : ClipboardSource {
    private val clipboard = context.applicationContext.getSystemService(ClipboardManager::class.java)

    override fun setText(text: String) {
        val manager = requireManager()
        manager.setPrimaryClip(ClipData.newPlainText("phonefs", text))
    }

    override fun clear() {
        val manager = requireManager()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.clearPrimaryClip()
        } else {
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    private fun requireManager(): ClipboardManager =
        clipboard ?: throw ProviderException.FailureException(
            "Clipboard service is unavailable",
            IllegalStateException("ClipboardManager unavailable")
        )
}

class ClipboardProvider(
    private val source: ClipboardSource
) : VfsDriver {
    constructor(context: Context) : this(AndroidClipboardSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/clipboard")
        registry.registerFile("/clipboard/text", textNode())
        registry.registerFile("/clipboard/clear", clearNode())
    }

    private fun textNode(): WritableFileNode<String> = object : WritableFileNode<String> {
        override val doc: String =
            "Plain text to copy to the clipboard. Read/watch omitted due to Android 10+ background clipboard restrictions"

        override val writeFormat: ArgType = ArgType.Text()

        override fun validateInput(content: String): String {
            val value = content.trimEnd('\r', '\n')
            if (value.isBlank()) {
                throw ProviderException.InvalidValueException("Clipboard text must not be blank")
            }
            return value
        }

        override fun writeValue(value: String) {
            source.setText(value)
        }
    }

    private fun clearNode(): ActionFileNode = object : ActionFileNode {
        override val doc: String = "Clear the primary clipboard"
        override val outputFormat: OutputFormat<*> = OutputFormats.Ok

        override fun action(args: ActionArgs): ActionOutput {
            source.clear()
            return ActionOutput.Ok
        }
    }
}
