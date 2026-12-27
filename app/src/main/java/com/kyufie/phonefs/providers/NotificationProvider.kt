package com.kyufie.phonefs.providers

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.kyufie.phonefs.R
import com.kyufie.phonefs.vfs.DirectoryNode
import com.kyufie.phonefs.vfs.FileNode
import com.kyufie.phonefs.vfs.VfsDriver
import com.kyufie.phonefs.vfs.ActionArg
import com.kyufie.phonefs.vfs.ActionOutput
import com.kyufie.phonefs.vfs.ActionArgs
import com.kyufie.phonefs.vfs.ArgType
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsOperation
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VfsRegistry
import com.kyufie.phonefs.vfs.WatchMode
import java.util.concurrent.atomic.AtomicInteger

enum class NotificationEventType(val wireName: String) {
    POSTED("posted"),
    REMOVED("removed")
}

enum class NotificationPriority(val wireName: String) {
    LOW("low"),
    DEFAULT("default"),
    HIGH("high");

    companion object {
        fun parse(value: String): NotificationPriority? {
            return entries.firstOrNull { it.wireName == value }
        }
    }
}

data class NotificationRecord(
    val id: String,
    val packageName: String,
    val timeMillis: Long,
    val ongoing: Boolean,
    val title: String,
    val text: String,
    val isGroupSummary: Boolean = false,
    val groupKey: String? = null
)

data class NotificationEvent(
    val type: NotificationEventType,
    val record: NotificationRecord
)

data class NotificationPostRequest(
    val title: String,
    val text: String,
    val priority: NotificationPriority = NotificationPriority.DEFAULT,
    val ongoing: Boolean = false
)

enum class NotificationDismissResult {
    DISMISSED,
    NOT_FOUND,
    NOT_DISMISSIBLE
}

interface NotificationSource {
    fun activeNotifications(): List<NotificationRecord>
    fun watch(
        onSnapshotChanged: () -> Unit,
        onEvent: (NotificationEvent) -> Unit
    ): () -> Unit
    fun dismiss(id: String): NotificationDismissResult
    fun dismissAll()
    fun post(request: NotificationPostRequest): String
}

internal fun filterGroupSummaries(records: List<NotificationRecord>): List<NotificationRecord> {
    val groupsWithChildren = records
        .asSequence()
        .filter { !it.isGroupSummary && it.groupKey != null }
        .mapNotNull { it.groupKey }
        .toSet()
    return records.filter { record ->
        !(record.isGroupSummary && record.groupKey != null && record.groupKey in groupsWithChildren)
    }
}

internal object NotificationFormat {

    fun escapeTsv(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\t' -> sb.append("\\t")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> {
                    val code = ch.code
                    if (code < 0x20 || code == 0x7F) {
                        sb.append("\\x")
                        sb.append(code.toString(16).padStart(2, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    fun unescapeValue(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch != '\\') {
                sb.append(ch)
                i++
                continue
            }
            if (i + 1 >= value.length) {
                throw ProviderException.InvalidValueException("Trailing backslash in escaped value")
            }
            when (val next = value[i + 1]) {
                '\\' -> {
                    sb.append('\\')
                    i += 2
                }
                't' -> {
                    sb.append('\t')
                    i += 2
                }
                'n' -> {
                    sb.append('\n')
                    i += 2
                }
                'r' -> {
                    sb.append('\r')
                    i += 2
                }
                'x' -> {
                    if (i + 3 >= value.length) {
                        throw ProviderException.InvalidValueException("Incomplete \\x escape sequence")
                    }
                    val hex = value.substring(i + 2, i + 4)
                    val code = hex.toIntOrNull(16)
                        ?: throw ProviderException.InvalidValueException("Invalid hex escape: \\x$hex")
                    sb.append(code.toChar())
                    i += 4
                }
                else -> throw ProviderException.InvalidValueException("Unknown escape sequence: \\$next")
            }
        }
        return sb.toString()
    }

    fun formatRecordRow(record: NotificationRecord): String {
        return listOf(
            escapeTsv(record.id),
            escapeTsv(record.packageName),
            record.timeMillis.toString(),
            record.ongoing.toString(),
            escapeTsv(record.title),
            escapeTsv(record.text)
        ).joinToString("\t")
    }

    fun formatList(records: List<NotificationRecord>): String {
        if (records.isEmpty()) return ""
        return records.joinToString(separator = "\n", postfix = "\n") { formatRecordRow(it) }
    }

    fun formatEvent(event: NotificationEvent): String {
        return "${event.type.wireName}\t${formatRecordRow(event.record)}\n"
    }

}

class AndroidNotificationSource(private val context: Context) : NotificationSource {

    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private val nextPostId = AtomicInteger(2000)

    override fun activeNotifications(): List<NotificationRecord> {
        return PhoneFsNotificationListenerService.instance?.currentRecords() ?: emptyList()
    }

    override fun watch(
        onSnapshotChanged: () -> Unit,
        onEvent: (NotificationEvent) -> Unit
    ): () -> Unit {
        val listener = object : PhoneFsNotificationListenerService.Listener {
            override fun onSnapshotChanged() = onSnapshotChanged()
            override fun onEvent(event: NotificationEvent) = onEvent(event)
        }
        return PhoneFsNotificationListenerService.addListener(listener)
    }

    override fun dismiss(id: String): NotificationDismissResult {
        val service = PhoneFsNotificationListenerService.instance
            ?: return NotificationDismissResult.NOT_FOUND
        return service.dismissById(id)
    }

    override fun dismissAll() {
        PhoneFsNotificationListenerService.instance?.dismissAllActive()
    }

    override fun post(request: NotificationPostRequest): String {
        ensureChannels()
        val channelId = channelIdFor(request.priority)
        val compatPriority = when (request.priority) {
            NotificationPriority.LOW -> NotificationCompat.PRIORITY_LOW
            NotificationPriority.DEFAULT -> NotificationCompat.PRIORITY_DEFAULT
            NotificationPriority.HIGH -> NotificationCompat.PRIORITY_HIGH
        }
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(request.title)
            .setContentText(request.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(request.text))
            .setPriority(compatPriority)
            .setOngoing(request.ongoing)
            .build()

        val androidId = nextPostId.getAndIncrement()
        val alias = PhoneFsNotificationListenerService.aliases
            .reserveForPosted(androidId = androidId, tag = null)
        notificationManager.notify(androidId, notification)
        return alias
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channels = listOf(
            NotificationChannel(
                CHANNEL_LOW,
                "PhoneFS Low Priority",
                NotificationManager.IMPORTANCE_LOW
            ),
            NotificationChannel(
                CHANNEL_DEFAULT,
                "PhoneFS Notifications",
                NotificationManager.IMPORTANCE_DEFAULT
            ),
            NotificationChannel(
                CHANNEL_HIGH,
                "PhoneFS High Priority",
                NotificationManager.IMPORTANCE_HIGH
            )
        )
        notificationManager.createNotificationChannels(channels)
    }

    private fun channelIdFor(priority: NotificationPriority): String = when (priority) {
        NotificationPriority.LOW -> CHANNEL_LOW
        NotificationPriority.DEFAULT -> CHANNEL_DEFAULT
        NotificationPriority.HIGH -> CHANNEL_HIGH
    }

    companion object {
        private const val CHANNEL_LOW = "phonefs_posted_low"
        private const val CHANNEL_DEFAULT = "phonefs_posted_default"
        private const val CHANNEL_HIGH = "phonefs_posted_high"
    }
}

class NotificationProvider(
    private val source: NotificationSource
) : VfsDriver {

    constructor(context: Context) : this(AndroidNotificationSource(context))

    override fun register(registry: VfsRegistry) {
        val dir = DirectoryNode().apply {
            put("list", ListNode())
            put("events", EventsNode())
            put("dismiss", DismissNode())
            put("post", PostNode())
        }
        registry.registerDirectory("/notification", dir)
    }

    private inner class ListNode : FileNode {
        override val doc =
            "Active notifications as TSV (id, package, time_ms, ongoing, title, text)"

        override val capabilities = setOf(VfsOperation.READ, VfsOperation.WATCH)

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return setOf(VfsPermissions.NOTIFICATION_LISTENER)
        }

        override fun read(): String {
            return NotificationFormat.formatList(source.activeNotifications())
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            val stateLock = Any()
            var lastEmitted = read()
            return source.watch(
                onSnapshotChanged = {
                    val toEmit = synchronized(stateLock) {
                        val current = read()
                        if (current != lastEmitted) {
                            lastEmitted = current
                            current
                        } else {
                            null
                        }
                    }
                    if (toEmit != null) {
                        emit(toEmit)
                    }
                },
                onEvent = {}
            )
        }
    }

    private inner class EventsNode : FileNode {
        override val doc =
            "Notification lifecycle events as TSV (event, id, package, time_ms, ongoing, title, text)"

        override val capabilities = setOf(VfsOperation.WATCH)

        override val watchMode = WatchMode.EVENT

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return setOf(VfsPermissions.NOTIFICATION_LISTENER)
        }

        override fun read(): String {
            throw UnsupportedOperationException("Notification events are watch-only")
        }

        override fun subscribe(emit: (String) -> Unit): () -> Unit {
            return source.watch(
                onSnapshotChanged = {},
                onEvent = { event ->
                    emit(NotificationFormat.formatEvent(event))
                }
            )
        }
    }

    private inner class DismissNode : FileNode {
        override val doc = "Dismiss a notification by id, or 'all' for all dismissible"

        override val capabilities = setOf(VfsOperation.ACTION)
        override val actionArgs = listOf(ActionArg("id", ArgType.Text(), required = true, doc = "Notification id, or 'all' for all dismissible"))

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return setOf(VfsPermissions.NOTIFICATION_LISTENER)
        }

        override fun read(): String {
            throw UnsupportedOperationException("Notification dismiss node is action-only")
        }

        override fun action(args: ActionArgs): ActionOutput {
            val target = args.string("id").trim()
            if (target == "all") {
                source.dismissAll()
                return ActionOutput.Text("")
            }
            when (source.dismiss(target)) {
                NotificationDismissResult.DISMISSED -> return ActionOutput.Text("")
                NotificationDismissResult.NOT_FOUND ->
                    throw ProviderException.InvalidValueException("No active notification with id: $target")
                NotificationDismissResult.NOT_DISMISSIBLE ->
                    throw ProviderException.InvalidValueException("Notification $target is ongoing and cannot be dismissed")
            }
        }
    }

    private inner class PostNode : FileNode {
        override val doc = "Post a plain-text notification with default title and auto-generated id"

        override val capabilities = setOf(VfsOperation.ACTION)
        override val actionArgs = listOf(
            ActionArg("text", ArgType.Text(), required = true, doc = "Notification body text"),
            ActionArg("title", ArgType.Text(allowBlank = true), default = "PhoneFS", doc = "Optional notification title"),
            ActionArg("priority", ArgType.Choice(listOf("low", "default", "high")), default = "default", doc = "Notification priority"),
            ActionArg("ongoing", ArgType.Bool, default = "false", doc = "Whether the notification is ongoing")
        )

        override fun requiredPermissions(op: VfsOperation): Set<VfsPermission> {
            return setOf(VfsPermissions.POST_NOTIFICATIONS)
        }

        override fun read(): String {
            throw UnsupportedOperationException("Notification post node is action-only")
        }

        override fun action(args: ActionArgs): ActionOutput {
            val request = NotificationPostRequest(
                title = args.string("title"), text = args.string("text"),
                priority = NotificationPriority.parse(args.string("priority"))!!,
                ongoing = args.bool("ongoing")
            )
            return ActionOutput.Text("${source.post(request)}\n")
        }
    }
}
