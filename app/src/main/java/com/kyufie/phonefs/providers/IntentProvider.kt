package com.kyufie.phonefs.providers

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.kyufie.phonefs.permissions.AppPermissionRegistry
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ActionFileNode
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.OutputFormats
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import java.io.File

data class ComponentSpec(
    val packageName: String,
    val className: String
) {
    companion object {
        fun parse(raw: String): ComponentSpec {
            val slash = raw.indexOf('/')
            if (slash <= 0 || slash >= raw.length - 1 || raw.indexOf('/', slash + 1) != -1) {
                throw ProviderException.InvalidValueException(
                    "Invalid component '$raw' (expected package/class)"
                )
            }
            val pkg = raw.substring(0, slash).trim()
            val clsRaw = raw.substring(slash + 1).trim()
            if (pkg.isEmpty() || clsRaw.isEmpty()) {
                throw ProviderException.InvalidValueException(
                    "Invalid component '$raw' (expected package/class)"
                )
            }
            val cls = if (clsRaw.startsWith(".")) pkg + clsRaw else clsRaw
            return ComponentSpec(pkg, cls)
        }
    }
}

sealed interface IntentExtraValue {
    data class StringVal(val value: String) : IntentExtraValue
    data class BoolVal(val value: Boolean) : IntentExtraValue
    data class IntVal(val value: Int) : IntentExtraValue
    data class LongVal(val value: Long) : IntentExtraValue
    data class DoubleVal(val value: Double) : IntentExtraValue
    data class StringListVal(val value: List<String>) : IntentExtraValue
    data class BoolListVal(val value: List<Boolean>) : IntentExtraValue
    data class IntListVal(val value: List<Int>) : IntentExtraValue
    data class LongListVal(val value: List<Long>) : IntentExtraValue
    data class DoubleListVal(val value: List<Double>) : IntentExtraValue
}

data class IntentSpec(
    val action: String? = null,
    val data: String? = null,
    val type: String? = null,
    val packageName: String? = null,
    val component: ComponentSpec? = null,
    val categories: List<String> = emptyList(),
    val flags: Int = 0,
    val extras: Map<String, IntentExtraValue> = emptyMap()
)

interface IntentSource {
    fun startActivity(spec: IntentSpec)
    fun sendBroadcast(spec: IntentSpec)
    fun startService(spec: IntentSpec, foreground: Boolean)
    fun resolveActivity(spec: IntentSpec): String?
    fun launchApp(packageName: String)
    fun openUri(uri: String, type: String?, packageName: String?, writable: Boolean)
}

class AndroidIntentSource(
    private val context: Context,
    private val hasStoragePermission: () -> Boolean = {
        AppPermissionRegistry.MANAGE_EXTERNAL_STORAGE.isGranted(context)
    }
) : IntentSource {

    override fun startActivity(spec: IntentSpec) {
        val intent = buildIntent(spec).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ProviderException.FailureException("No activity found to handle intent", e)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied launching activity: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderException.InvalidValueException(e.message ?: "Invalid intent")
        }
    }

    override fun sendBroadcast(spec: IntentSpec) {
        val intent = buildIntent(spec)
        try {
            context.sendBroadcast(intent)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied sending broadcast: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderException.InvalidValueException(e.message ?: "Invalid broadcast intent")
        }
    }

    override fun startService(spec: IntentSpec, foreground: Boolean) {
        val intent = buildIntent(spec)
        try {
            if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied starting service: ${e.message}", e)
        } catch (e: IllegalStateException) {
            throw ProviderException.FailureException("Unable to start service: ${e.message}", e)
        } catch (e: IllegalArgumentException) {
            throw ProviderException.InvalidValueException(e.message ?: "Invalid service intent")
        }
    }

    override fun resolveActivity(spec: IntentSpec): String? {
        val intent = buildIntent(spec)
        val resolved = context.packageManager.resolveActivity(intent, 0) ?: return null
        val info = resolved.activityInfo ?: return null
        return "${info.packageName}/${info.name}"
    }

    override fun launchApp(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw ProviderException.InvalidValueException(
                "No launchable activity found for package: $packageName"
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ProviderException.FailureException("Unable to launch package $packageName", e)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied launching $packageName: ${e.message}", e)
        }
    }

    override fun openUri(uri: String, type: String?, packageName: String?, writable: Boolean) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (packageName != null) {
                setPackage(packageName)
            }
        }

        when {
            uri.startsWith("/") || uri.startsWith("file://", ignoreCase = true) -> {
                if (!hasStoragePermission()) {
                    throw VfsException.PermissionDeniedException(
                        "Missing permission: ${VfsPermissions.MANAGE_EXTERNAL_STORAGE.id}"
                    )
                }
                val path = if (uri.startsWith("/")) {
                    uri
                } else {
                    Uri.parse(uri).path
                        ?: throw ProviderException.InvalidValueException("Invalid file URI: $uri")
                }
                val file = File(path)
                if (!file.exists() || !file.isFile) {
                    throw ProviderException.InvalidValueException("File does not exist: $path")
                }
                val contentUri = try {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                } catch (e: IllegalArgumentException) {
                    throw ProviderException.InvalidValueException("File path is not shareable: $path")
                }
                val resolvedType = type ?: guessMimeType(file.name) ?: "*/*"
                intent.setDataAndType(contentUri, resolvedType)
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (writable) {
                    intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }
            uri.startsWith("content://", ignoreCase = true) -> {
                val parsed = Uri.parse(uri)
                val resolvedType = type ?: context.contentResolver.getType(parsed)
                if (resolvedType != null) {
                    intent.setDataAndType(parsed, resolvedType)
                } else {
                    intent.data = parsed
                }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (writable) {
                    intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }
            else -> {
                val parsed = Uri.parse(uri)
                if (parsed.scheme.isNullOrBlank()) {
                    throw ProviderException.InvalidValueException("URI must include a scheme or start with '/': $uri")
                }
                if (type != null) {
                    intent.setDataAndType(parsed, type)
                } else {
                    intent.data = parsed
                }
            }
        }

        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            throw ProviderException.FailureException("No activity found to open URI: $uri", e)
        } catch (e: SecurityException) {
            throw ProviderException.FailureException("Permission denied opening URI: ${e.message}", e)
        }
    }

    private fun guessMimeType(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty()) return null
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }

    private fun buildIntent(spec: IntentSpec): Intent {
        val intent = Intent()
        if (spec.action != null) {
            intent.action = spec.action
        }
        val dataUri = spec.data?.let { Uri.parse(it) }
        when {
            dataUri != null && spec.type != null -> intent.setDataAndType(dataUri, spec.type)
            dataUri != null -> intent.data = dataUri
            spec.type != null -> intent.type = spec.type
        }
        if (spec.packageName != null) {
            intent.`package` = spec.packageName
        }
        if (spec.component != null) {
            intent.component = ComponentName(spec.component.packageName, spec.component.className)
        }
        for (cat in spec.categories) {
            intent.addCategory(cat)
        }
        if (spec.flags != 0) {
            intent.addFlags(spec.flags)
        }
        for ((key, value) in spec.extras) {
            when (value) {
                is IntentExtraValue.StringVal -> intent.putExtra(key, value.value)
                is IntentExtraValue.BoolVal -> intent.putExtra(key, value.value)
                is IntentExtraValue.IntVal -> intent.putExtra(key, value.value)
                is IntentExtraValue.LongVal -> intent.putExtra(key, value.value)
                is IntentExtraValue.DoubleVal -> intent.putExtra(key, value.value)
                is IntentExtraValue.StringListVal -> intent.putExtra(key, value.value.toTypedArray())
                is IntentExtraValue.BoolListVal -> intent.putExtra(key, value.value.toBooleanArray())
                is IntentExtraValue.IntListVal -> intent.putExtra(key, value.value.toIntArray())
                is IntentExtraValue.LongListVal -> intent.putExtra(key, value.value.toLongArray())
                is IntentExtraValue.DoubleListVal -> intent.putExtra(key, value.value.toDoubleArray())
            }
        }
        return intent
    }
}

/**
 * Exposes Android Intent launching and resolution actions under `/intent`.
 */
class IntentProvider(
    private val source: IntentSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidIntentSource(context))

    override fun register(registry: VfsRegistry) {
        registry.registerDirectory("/intent")
        registry.registerFile("/intent/start_activity", StartActivityNode())
        registry.registerFile("/intent/send_broadcast", SendBroadcastNode())
        registry.registerFile("/intent/start_service", StartServiceNode())
        registry.registerFile("/intent/resolve", ResolveNode())
        registry.registerFile("/intent/launch_app", LaunchAppNode())
        registry.registerFile("/intent/open_uri", OpenUriNode())
    }

    private inner class StartActivityNode : ActionFileNode {
        override val doc = "Launch an Android activity matching an intent"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = INTENT_FULL_ARGS

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.SYSTEM_ALERT_WINDOW)

        override fun action(args: ActionArgs): ActionOutput {
            source.startActivity(parseIntentSpec(args, includeFlagsAndExtras = true))
            return ActionOutput.Ok
        }
    }

    private inner class SendBroadcastNode : ActionFileNode {
        override val doc = "Send an Android broadcast intent"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = INTENT_FULL_ARGS

        override fun action(args: ActionArgs): ActionOutput {
            source.sendBroadcast(parseIntentSpec(args, includeFlagsAndExtras = true))
            return ActionOutput.Ok
        }
    }

    private inner class StartServiceNode : ActionFileNode {
        override val doc = "Start an Android service matching an intent"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = INTENT_FULL_ARGS + ActionArg(
            name = "foreground",
            type = ArgType.Bool,
            default = "false",
            doc = "Whether to use startForegroundService"
        )

        override fun action(args: ActionArgs): ActionOutput {
            val spec = parseIntentSpec(args, includeFlagsAndExtras = true)
            source.startService(spec, foreground = args.bool("foreground"))
            return ActionOutput.Ok
        }
    }

    private inner class ResolveNode : ActionFileNode {
        override val doc = "Resolve the activity component for an intent without launching"
        override val outputFormat = OutputFormats.Line(allowBlank = false)
        override val actionArgs = INTENT_BASE_ARGS

        override fun action(args: ActionArgs): ActionOutput {
            val resolved = source.resolveActivity(parseIntentSpec(args, includeFlagsAndExtras = false))
            return ActionOutput.Text(if (resolved != null) "$resolved\n" else "none\n")
        }
    }

    private inner class LaunchAppNode : ActionFileNode {
        override val doc = "Launch an installed app's main activity by package name"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = listOf(
            ActionArg("package", ArgType.Text(), required = true, doc = "Target application package name")
        )

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.SYSTEM_ALERT_WINDOW)

        override fun action(args: ActionArgs): ActionOutput {
            source.launchApp(args.string("package").trim())
            return ActionOutput.Ok
        }
    }

    private inner class OpenUriNode : ActionFileNode {
        override val doc = "Open a URL, content URI, or local file path with a matching viewer"
        override val outputFormat = OutputFormats.Ok
        override val actionArgs = listOf(
            ActionArg("uri", ArgType.Text(), required = true, doc = "URI (https://, content://, file://) or absolute file path"),
            ActionArg("type", ArgType.Text(allowBlank = true), default = "", doc = "Optional MIME type override"),
            ActionArg("package", ArgType.Text(allowBlank = true), default = "", doc = "Optional target package name"),
            ActionArg("writable", ArgType.Bool, default = "false", doc = "Grant write permission for content/file URIs")
        )

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> =
            setOf(VfsPermissions.SYSTEM_ALERT_WINDOW)

        override fun action(args: ActionArgs): ActionOutput {
            val uri = args.string("uri").trim()
            val type = args.string("type").trim().ifEmpty { null }
            val pkg = args.string("package").trim().ifEmpty { null }
            val writable = args.bool("writable")
            source.openUri(uri, type, pkg, writable)
            return ActionOutput.Ok
        }
    }

    private fun parseIntentSpec(args: ActionArgs, includeFlagsAndExtras: Boolean): IntentSpec {
        val action = args.string("action").trim().ifEmpty { null }
        val data = args.string("data").trim().ifEmpty { null }
        val type = args.string("type").trim().ifEmpty { null }
        val pkg = args.string("package").trim().ifEmpty { null }
        val componentRaw = args.string("component").trim().ifEmpty { null }
        val component = componentRaw?.let { ComponentSpec.parse(it) }
        val categories = args.string("category")
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (action == null && data == null && component == null) {
            throw ProviderException.InvalidValueException(
                "At least one of 'action', 'data', or 'component' must be provided"
            )
        }

        val flags = if (includeFlagsAndExtras) {
            parseFlags(args.string("flags"))
        } else {
            0
        }
        val extras = if (includeFlagsAndExtras) {
            val rawExtras = args.string("extras").trim()
            if (rawExtras.isEmpty()) emptyMap() else IntentExtrasJsonParser.parse(rawExtras)
        } else {
            emptyMap()
        }

        return IntentSpec(
            action = action,
            data = data,
            type = type,
            packageName = pkg,
            component = component,
            categories = categories,
            flags = flags,
            extras = extras
        )
    }

    companion object {
        private val INTENT_BASE_ARGS = listOf(
            ActionArg("action", ArgType.Text(allowBlank = true), default = "", doc = "Intent action (e.g. android.intent.action.VIEW)"),
            ActionArg("data", ArgType.Text(allowBlank = true), default = "", doc = "Data URI string"),
            ActionArg("type", ArgType.Text(allowBlank = true), default = "", doc = "Explicit MIME type"),
            ActionArg("package", ArgType.Text(allowBlank = true), default = "", doc = "Target package name"),
            ActionArg("component", ArgType.Text(allowBlank = true), default = "", doc = "Explicit component as package/class"),
            ActionArg("category", ArgType.Text(allowBlank = true), default = "", doc = "Comma-separated intent categories")
        )

        private val INTENT_FULL_ARGS = INTENT_BASE_ARGS + listOf(
            ActionArg("flags", ArgType.Text(allowBlank = true), default = "", doc = "Comma-separated flag names or hex/int mask"),
            ActionArg("extras", ArgType.Text(allowBlank = true), default = "", doc = "JSON object of intent extras")
        )

        private val NAMED_FLAGS = mapOf(
            "grant_read_uri_permission" to Intent.FLAG_GRANT_READ_URI_PERMISSION,
            "grant_write_uri_permission" to Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            "new_task" to Intent.FLAG_ACTIVITY_NEW_TASK,
            "single_top" to Intent.FLAG_ACTIVITY_SINGLE_TOP,
            "clear_top" to Intent.FLAG_ACTIVITY_CLEAR_TOP,
            "clear_task" to Intent.FLAG_ACTIVITY_CLEAR_TASK,
            "no_history" to Intent.FLAG_ACTIVITY_NO_HISTORY,
            "exclude_from_recents" to Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            "reorder_to_front" to Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
            "receiver_foreground" to Intent.FLAG_RECEIVER_FOREGROUND,
            "receiver_registered_only" to Intent.FLAG_RECEIVER_REGISTERED_ONLY
        )

        internal fun parseFlags(raw: String): Int {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return 0
            var result = 0
            for (token in trimmed.split(',')) {
                val part = token.trim()
                if (part.isEmpty()) {
                    throw ProviderException.InvalidValueException("Empty flag in '$raw'")
                }
                val normalized = part.lowercase().removePrefix("flag_activity_").removePrefix("flag_")
                val flagValue = NAMED_FLAGS[normalized] ?: NAMED_FLAGS[part.lowercase()] ?: parseNumericFlag(part)
                result = result or flagValue
            }
            return result
        }

        private fun parseNumericFlag(token: String): Int {
            val parsed = if (token.startsWith("0x", ignoreCase = true)) {
                token.substring(2).toLongOrNull(16)
            } else {
                token.toLongOrNull()
            }
            if (parsed == null || parsed < 0 || parsed > 0xFFFFFFFFL) {
                throw ProviderException.InvalidValueException("Unknown or invalid intent flag: '$token'")
            }
            return parsed.toInt()
        }
    }
}

internal object IntentExtrasJsonParser {
    fun parse(raw: String): Map<String, IntentExtraValue> {
        val reader = JsonReader(raw)
        val result = reader.readObject()
        reader.skipWhitespace()
        if (!reader.isAtEnd()) {
            throw ProviderException.InvalidValueException("Unexpected trailing content in extras JSON")
        }
        return result
    }

    private class JsonReader(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }

        private fun peek(): Char? = input.getOrNull(pos)

        private fun expect(ch: Char) {
            skipWhitespace()
            if (peek() != ch) {
                throw ProviderException.InvalidValueException(
                    "Invalid extras JSON at index $pos: expected '$ch'"
                )
            }
            pos++
        }

        fun readObject(): Map<String, IntentExtraValue> {
            expect('{')
            skipWhitespace()
            val map = linkedMapOf<String, IntentExtraValue>()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') {
                    throw ProviderException.InvalidValueException(
                        "Invalid extras JSON at index $pos: expected string key"
                    )
                }
                val key = readString()
                expect(':')
                val value = readValue()
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw ProviderException.InvalidValueException(
                        "Invalid extras JSON at index $pos: expected ',' or '}'"
                    )
                }
            }
        }

        private fun readValue(): IntentExtraValue {
            skipWhitespace()
            return when (val ch = peek()) {
                '"' -> IntentExtraValue.StringVal(readString())
                't', 'f' -> IntentExtraValue.BoolVal(readBoolean())
                '[', -> readArray()
                '-', in '0'..'9' -> readNumber()
                'n' -> throw ProviderException.InvalidValueException(
                    "Null values are not supported in extras JSON (at index $pos)"
                )
                '{' -> throw ProviderException.InvalidValueException(
                    "Nested objects are not supported in extras JSON (at index $pos)"
                )
                else -> throw ProviderException.InvalidValueException(
                    "Unexpected token '${ch ?: "EOF"}' in extras JSON at index $pos"
                )
            }
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) {
                            throw ProviderException.InvalidValueException("Unterminated escape in extras JSON")
                        }
                        when (val esc = input[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) {
                                    throw ProviderException.InvalidValueException("Invalid unicode escape in extras JSON")
                                }
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw ProviderException.InvalidValueException("Invalid unicode escape '\\u$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw ProviderException.InvalidValueException("Invalid escape '\\$esc' in extras JSON")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw ProviderException.InvalidValueException("Unterminated string in extras JSON")
        }

        private fun readBoolean(): Boolean = when {
            input.startsWith("true", pos) -> {
                pos += 4
                true
            }
            input.startsWith("false", pos) -> {
                pos += 5
                false
            }
            else -> throw ProviderException.InvalidValueException("Invalid boolean in extras JSON at index $pos")
        }

        private fun readNumber(): IntentExtraValue {
            val start = pos
            if (peek() == '-') pos++
            var hasDigits = false
            while (pos < input.length && input[pos] in '0'..'9') {
                pos++
                hasDigits = true
            }
            if (!hasDigits) {
                throw ProviderException.InvalidValueException("Invalid number in extras JSON at index $start")
            }
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                pos++
                var fracDigits = false
                while (pos < input.length && input[pos] in '0'..'9') {
                    pos++
                    fracDigits = true
                }
                if (!fracDigits) {
                    throw ProviderException.InvalidValueException("Invalid decimal number in extras JSON at index $start")
                }
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                var expDigits = false
                while (pos < input.length && input[pos] in '0'..'9') {
                    pos++
                    expDigits = true
                }
                if (!expDigits) {
                    throw ProviderException.InvalidValueException("Invalid exponent in extras JSON at index $start")
                }
            }
            val token = input.substring(start, pos)
            if (isFloat) {
                val d = token.toDoubleOrNull()
                    ?: throw ProviderException.InvalidValueException("Invalid float in extras JSON: $token")
                return IntentExtraValue.DoubleVal(d)
            }
            val l = token.toLongOrNull()
                ?: throw ProviderException.InvalidValueException("Integer out of range in extras JSON: $token")
            return if (l in Int.MIN_VALUE..Int.MAX_VALUE) {
                IntentExtraValue.IntVal(l.toInt())
            } else {
                IntentExtraValue.LongVal(l)
            }
        }

        private fun readArray(): IntentExtraValue {
            expect('[')
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return IntentExtraValue.StringListVal(emptyList())
            }
            val elements = mutableListOf<IntentExtraValue>()
            while (true) {
                val item = readValue()
                if (item is IntentExtraValue.StringListVal ||
                    item is IntentExtraValue.BoolListVal ||
                    item is IntentExtraValue.IntListVal ||
                    item is IntentExtraValue.LongListVal ||
                    item is IntentExtraValue.DoubleListVal
                ) {
                    throw ProviderException.InvalidValueException(
                        "Nested arrays are not supported in extras JSON"
                    )
                }
                elements.add(item)
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        break
                    }
                    else -> throw ProviderException.InvalidValueException(
                        "Invalid array in extras JSON at index $pos"
                    )
                }
            }
            return coerceArray(elements)
        }

        private fun coerceArray(elements: List<IntentExtraValue>): IntentExtraValue = when {
            elements.all { it is IntentExtraValue.StringVal } ->
                IntentExtraValue.StringListVal(elements.map { (it as IntentExtraValue.StringVal).value })
            elements.all { it is IntentExtraValue.BoolVal } ->
                IntentExtraValue.BoolListVal(elements.map { (it as IntentExtraValue.BoolVal).value })
            elements.all { it is IntentExtraValue.IntVal } ->
                IntentExtraValue.IntListVal(elements.map { (it as IntentExtraValue.IntVal).value })
            elements.all { it is IntentExtraValue.IntVal || it is IntentExtraValue.LongVal } ->
                IntentExtraValue.LongListVal(
                    elements.map {
                        when (it) {
                            is IntentExtraValue.IntVal -> it.value.toLong()
                            is IntentExtraValue.LongVal -> it.value
                            else -> error("unreachable")
                        }
                    }
                )
            elements.all { it is IntentExtraValue.IntVal || it is IntentExtraValue.LongVal || it is IntentExtraValue.DoubleVal } ->
                IntentExtraValue.DoubleListVal(
                    elements.map {
                        when (it) {
                            is IntentExtraValue.IntVal -> it.value.toDouble()
                            is IntentExtraValue.LongVal -> it.value.toDouble()
                            is IntentExtraValue.DoubleVal -> it.value
                            else -> error("unreachable")
                        }
                    }
                )
            else -> throw ProviderException.InvalidValueException(
                "Mixed types are not supported in extras JSON arrays"
            )
        }
    }
}
