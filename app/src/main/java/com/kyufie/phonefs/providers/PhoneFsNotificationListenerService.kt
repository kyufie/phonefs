package com.kyufie.phonefs.providers

import android.app.Notification
import android.app.NotificationManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

internal enum class DismissStrategy {
    LISTENER_CANCEL,
    OWN_PACKAGE_MANAGER_CANCEL,
    UNDISMISSIBLE
}

internal fun classifyDismissStrategy(
    isOwnPackage: Boolean,
    isOngoing: Boolean,
    isForegroundService: Boolean
): DismissStrategy {
    if (isForegroundService) return DismissStrategy.UNDISMISSIBLE
    if (!isOngoing) return DismissStrategy.LISTENER_CANCEL
    return if (isOwnPackage) {
        DismissStrategy.OWN_PACKAGE_MANAGER_CANCEL
    } else {
        DismissStrategy.UNDISMISSIBLE
    }
}

internal data class PostedNotificationIdentity(
    val androidId: Int,
    val tag: String?
)

internal class NotificationAliasRegistry {
    private val nextAlias = AtomicInteger(1)
    private val keyToAlias = ConcurrentHashMap<String, String>()
    private val aliasToKey = ConcurrentHashMap<String, String>()
    private val reservedByPosted = ConcurrentHashMap<PostedNotificationIdentity, String>()

    fun reserveForPosted(androidId: Int, tag: String?): String {
        val identity = PostedNotificationIdentity(androidId, tag)
        if (tag != null) {
            return reservedByPosted.getOrPut(identity) {
                nextAlias.getAndIncrement().toString()
            }
        }
        val alias = nextAlias.getAndIncrement().toString()
        reservedByPosted[identity] = alias
        return alias
    }

    fun resolveOrAssign(
        androidKey: String,
        isOwnPackage: Boolean = false,
        androidId: Int = 0,
        tag: String? = null
    ): String {
        keyToAlias[androidKey]?.let { return it }

        val reserved = if (isOwnPackage) {
            val identity = PostedNotificationIdentity(androidId, tag)
            if (tag != null) reservedByPosted[identity] else reservedByPosted.remove(identity)
        } else {
            null
        }

        val candidate = reserved ?: nextAlias.getAndIncrement().toString()
        val existing = keyToAlias.putIfAbsent(androidKey, candidate)
        val finalAlias = existing ?: candidate
        aliasToKey[finalAlias] = androidKey
        return finalAlias
    }

    fun resolveKey(aliasOrKey: String): String? {
        aliasToKey[aliasOrKey]?.let { return it }
        if (keyToAlias.containsKey(aliasOrKey)) return aliasOrKey
        return null
    }

    fun removeByKey(
        androidKey: String,
        isOwnPackage: Boolean = false,
        androidId: Int = 0,
        tag: String? = null
    ): String? {
        if (isOwnPackage) {
            reservedByPosted.remove(PostedNotificationIdentity(androidId, tag))
        }
        val alias = keyToAlias.remove(androidKey) ?: return null
        aliasToKey.remove(alias, androidKey)
        return alias
    }

    fun consumeReservedByAlias(alias: String): PostedNotificationIdentity? {
        val iterator = reservedByPosted.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value == alias && reservedByPosted.remove(entry.key, alias)) {
                return entry.key
            }
        }
        return null
    }

    fun pruneInactive(activeKeys: Set<String>) {
        val iterator = keyToAlias.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in activeKeys) {
                iterator.remove()
                aliasToKey.remove(entry.value, entry.key)
            }
        }
    }
}

class PhoneFsNotificationListenerService : NotificationListenerService() {

    interface Listener {
        fun onSnapshotChanged()
        fun onEvent(event: NotificationEvent)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        val activeKeys = try {
            activeNotifications?.mapTo(HashSet()) { it.key }
        } catch (_: SecurityException) {
            null
        }
        if (activeKeys != null) {
            aliases.pruneInactive(activeKeys)
        }
        listeners.forEach { it.onSnapshotChanged() }
    }

    override fun onListenerDisconnected() {
        if (instance === this) {
            instance = null
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val alias = aliases.resolveOrAssign(
            androidKey = sbn.key,
            isOwnPackage = sbn.packageName == packageName,
            androidId = sbn.id,
            tag = sbn.tag
        )
        if (listeners.isEmpty()) return
        val record = sbn.toRecord(alias = alias)
        if (shouldSuppressSummary(sbn.key, record)) {
            listeners.forEach { it.onSnapshotChanged() }
            return
        }
        listeners.forEach {
            it.onEvent(NotificationEvent(NotificationEventType.POSTED, record))
            it.onSnapshotChanged()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val isOwnPackage = sbn.packageName == packageName
        val removedAlias = aliases.removeByKey(
            androidKey = sbn.key,
            isOwnPackage = isOwnPackage,
            androidId = sbn.id,
            tag = sbn.tag
        )
        if (listeners.isEmpty()) return
        val alias = removedAlias
            ?: aliases.resolveOrAssign(
                androidKey = sbn.key,
                isOwnPackage = isOwnPackage,
                androidId = sbn.id,
                tag = sbn.tag
            ).also { aliases.removeByKey(sbn.key) }
        val record = sbn.toRecord(alias = alias)
        if (shouldSuppressSummary(sbn.key, record)) {
            listeners.forEach { it.onSnapshotChanged() }
            return
        }
        listeners.forEach {
            it.onEvent(NotificationEvent(NotificationEventType.REMOVED, record))
            it.onSnapshotChanged()
        }
    }

    fun currentRecords(): List<NotificationRecord> {
        val raw = try {
            val active = activeNotifications ?: return emptyList()
            syncAliases(active)
        } catch (_: SecurityException) {
            emptyList()
        }
        return filterGroupSummaries(raw)
    }

    private fun syncAliases(active: Array<StatusBarNotification>): List<NotificationRecord> {
        val activeKeys = HashSet<String>(active.size)
        val records = active.map { sbn ->
            activeKeys.add(sbn.key)
            val alias = aliases.resolveOrAssign(
                androidKey = sbn.key,
                isOwnPackage = sbn.packageName == packageName,
                androidId = sbn.id,
                tag = sbn.tag
            )
            sbn.toRecord(alias = alias)
        }
        aliases.pruneInactive(activeKeys)
        return records
    }

    fun dismissById(aliasOrKey: String): NotificationDismissResult {
        val active = try {
            activeNotifications
        } catch (_: SecurityException) {
            null
        } ?: return NotificationDismissResult.NOT_FOUND

        val targetKey = aliases.resolveKey(aliasOrKey) ?: run {
            syncAliases(active)
            aliases.resolveKey(aliasOrKey)
        }
        if (targetKey == null) {
            val pending = aliases.consumeReservedByAlias(aliasOrKey)
                ?: return NotificationDismissResult.NOT_FOUND
            val nm = getSystemService(NotificationManager::class.java)
                ?: return NotificationDismissResult.NOT_FOUND
            nm.cancel(pending.tag, pending.androidId)
            return NotificationDismissResult.DISMISSED
        }

        val match = active.firstOrNull { it.key == targetKey }
            ?: return NotificationDismissResult.NOT_FOUND

        val flags = match.notification.flags
        val strategy = classifyDismissStrategy(
            isOwnPackage = match.packageName == packageName,
            isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0,
            isForegroundService = (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        )
        return when (strategy) {
            DismissStrategy.LISTENER_CANCEL -> {
                cancelNotification(match.key)
                NotificationDismissResult.DISMISSED
            }
            DismissStrategy.OWN_PACKAGE_MANAGER_CANCEL -> {
                val nm = getSystemService(NotificationManager::class.java)
                    ?: return NotificationDismissResult.NOT_DISMISSIBLE
                nm.cancel(match.tag, match.id)
                NotificationDismissResult.DISMISSED
            }
            DismissStrategy.UNDISMISSIBLE -> NotificationDismissResult.NOT_DISMISSIBLE
        }
    }

    fun dismissAllActive() {
        cancelAllNotifications()
    }

    private fun shouldSuppressSummary(androidKey: String, record: NotificationRecord): Boolean {
        if (!record.isGroupSummary || record.groupKey == null) return false
        val active = try {
            activeNotifications ?: return false
        } catch (_: SecurityException) {
            return false
        }
        return active.any {
            it.key != androidKey &&
                it.groupKey == record.groupKey &&
                (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        }
    }

    companion object {
        @Volatile
        var instance: PhoneFsNotificationListenerService? = null
            private set

        internal val aliases = NotificationAliasRegistry()

        private val listeners = CopyOnWriteArraySet<Listener>()

        fun addListener(listener: Listener): () -> Unit {
            listeners.add(listener)
            return { listeners.remove(listener) }
        }
    }
}

private fun StatusBarNotification.toRecord(alias: String): NotificationRecord {
    val extras = notification.extras
    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
    val plainText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    val text = bigText ?: plainText.orEmpty()
    val flags = notification.flags
    return NotificationRecord(
        id = alias,
        packageName = packageName.orEmpty(),
        timeMillis = postTime,
        ongoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0,
        title = title,
        text = text,
        isGroupSummary = (flags and Notification.FLAG_GROUP_SUMMARY) != 0,
        groupKey = groupKey
    )
}
