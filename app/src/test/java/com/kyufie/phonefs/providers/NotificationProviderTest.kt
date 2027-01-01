package com.kyufie.phonefs.providers

import com.kyufie.phonefs.commands.CommandRunner
import com.kyufie.phonefs.vfs.PermissionChecker
import com.kyufie.phonefs.vfs.ProviderException
import com.kyufie.phonefs.vfs.VfsException
import com.kyufie.phonefs.vfs.VfsOutput
import com.kyufie.phonefs.vfs.VfsPermission
import com.kyufie.phonefs.vfs.VfsPermissions
import com.kyufie.phonefs.vfs.VirtualFileSystem
import com.kyufie.phonefs.vfs.WatchStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NotificationProviderTest {

    private class FakeNotificationSource : NotificationSource {
        val active = mutableListOf<NotificationRecord>()
        val postedRequests = mutableListOf<NotificationPostRequest>()
        val dismissedIds = mutableListOf<String>()
        val undismissibleIds = mutableSetOf<String>()
        var dismissedAllCount = 0

        private val nextPostedAlias = AtomicInteger(1)
        private var snapshotListener: (() -> Unit)? = null
        private var eventListener: ((NotificationEvent) -> Unit)? = null
        val subscribedLatch = CountDownLatch(1)

        override fun activeNotifications(): List<NotificationRecord> = filterGroupSummaries(active.toList())

        override fun watch(
            onSnapshotChanged: () -> Unit,
            onEvent: (NotificationEvent) -> Unit
        ): () -> Unit {
            snapshotListener = onSnapshotChanged
            eventListener = onEvent
            subscribedLatch.countDown()
            return {
                snapshotListener = null
                eventListener = null
            }
        }

        override fun dismiss(id: String): NotificationDismissResult {
            if (id in undismissibleIds && active.any { it.id == id }) {
                return NotificationDismissResult.NOT_DISMISSIBLE
            }
            val removed = active.removeAll { it.id == id }
            if (!removed) {
                return NotificationDismissResult.NOT_FOUND
            }
            dismissedIds.add(id)
            snapshotListener?.invoke()
            return NotificationDismissResult.DISMISSED
        }

        override fun dismissAll() {
            dismissedAllCount++
            active.removeAll { !it.ongoing }
            snapshotListener?.invoke()
        }

        override fun post(request: NotificationPostRequest): String {
            postedRequests.add(request)
            return nextPostedAlias.getAndIncrement().toString()
        }

        fun emitEvent(event: NotificationEvent) {
            eventListener?.invoke(event)
        }

        fun emitSnapshotChanged() {
            snapshotListener?.invoke()
        }
    }

    private fun buildVfs(
        source: FakeNotificationSource,
        granted: Set<VfsPermission> = setOf(
            VfsPermissions.NOTIFICATION_LISTENER,
            VfsPermissions.POST_NOTIFICATIONS
        )
    ): VirtualFileSystem {
        return VirtualFileSystem(
            drivers = listOf(NotificationProvider(source)),
            permissionChecker = PermissionChecker { it in granted }
        )
    }

    @Test
    fun `escapes and unescapes tabs newlines backslashes and control characters`() {
        val raw = "a\\b\tc\nd\re\u0001f\u007Fg 🚀"
        val escaped = NotificationFormat.escapeTsv(raw)
        assertEquals("a\\\\b\\tc\\nd\\re\\x01f\\x7fg 🚀", escaped)
        assertFalse(escaped.contains('\t'))
        assertFalse(escaped.contains('\n'))
        assertFalse(escaped.contains('\r'))
        assertEquals(raw, NotificationFormat.unescapeValue(escaped))
    }

    @Test
    fun `list formats headerless TSV and filters redundant group summaries`() {
        val source = FakeNotificationSource().apply {
            active.addAll(
                listOf(
                    NotificationRecord(
                        id = "summary-1",
                        packageName = "com.chat",
                        timeMillis = 1000L,
                        ongoing = false,
                        title = "2 new messages",
                        text = "",
                        isGroupSummary = true,
                        groupKey = "chat-grp"
                    ),
                    NotificationRecord(
                        id = "msg-1",
                        packageName = "com.chat",
                        timeMillis = 1001L,
                        ongoing = false,
                        title = "Alice",
                        text = "Hi\tthere\nHow are you?",
                        isGroupSummary = false,
                        groupKey = "chat-grp"
                    ),
                    NotificationRecord(
                        id = "standalone-summary",
                        packageName = "com.mail",
                        timeMillis = 1002L,
                        ongoing = true,
                        title = "Syncing",
                        text = "100%",
                        isGroupSummary = true,
                        groupKey = "mail-grp"
                    )
                )
            )
        }
        val vfs = buildVfs(source)

        val content = vfs.read("/notification/list")
        assertEquals(
            VfsOutput.Text(
                "msg-1\tcom.chat\t1001\tfalse\tAlice\tHi\\tthere\\nHow are you?\n" +
                    "standalone-summary\tcom.mail\t1002\ttrue\tSyncing\t100%\n"
            ),
            content
        )
    }

    @Test
    fun `empty list returns empty string`() {
        val vfs = buildVfs(FakeNotificationSource())
        assertEquals(VfsOutput.Text(""), vfs.read("/notification/list"))
    }

    @Test
    fun `watch on list does not emit initial value and only emits on change`() {
        val initial = NotificationRecord("n0", "com.example", 1000L, false, "Init", "Body")
        val added = NotificationRecord("n1", "com.example", 2000L, false, "New", "Msg")
        val source = FakeNotificationSource().apply {
            active.add(initial)
        }
        val vfs = buildVfs(source)
        val received = CopyOnWriteArrayList<String>()
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)

        val thread = Thread {
            started.countDown()
            val reason = vfs.watch(
                rawPath = "/notification/list",
                once = false,
                durationMillis = 400L,
                onValue = { received.add(it) },
                registerCancel = {}
            )
            assertEquals(WatchStopReason.DURATION_ELAPSED, reason)
            done.countDown()
        }
        thread.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertTrue(source.subscribedLatch.await(1, TimeUnit.SECONDS))

        // Unchanged snapshot should not emit
        source.emitSnapshotChanged()
        // Changed snapshot should emit once
        source.active.add(added)
        source.emitSnapshotChanged()
        // Subsequent unchanged snapshot should not emit
        source.emitSnapshotChanged()

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                "n0\tcom.example\t1000\tfalse\tInit\tBody\n" +
                    "n1\tcom.example\t2000\tfalse\tNew\tMsg\n"
            ),
            received.toList()
        )
    }

    @Test
    fun `events streams discrete posted and removed events without deduplication`() {
        val source = FakeNotificationSource()
        val vfs = buildVfs(source)
        val received = CopyOnWriteArrayList<String>()
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)

        val event = NotificationEvent(
            type = NotificationEventType.POSTED,
            record = NotificationRecord(
                id = "n1",
                packageName = "com.example",
                timeMillis = 5000L,
                ongoing = false,
                title = "Ping",
                text = "Hello"
            )
        )

        val thread = Thread {
            started.countDown()
            val reason = vfs.watch(
                rawPath = "/notification/events",
                once = false,
                durationMillis = 400L,
                onValue = { received.add(it) },
                registerCancel = {}
            )
            assertEquals(WatchStopReason.DURATION_ELAPSED, reason)
            done.countDown()
        }
        thread.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        assertTrue(source.subscribedLatch.await(1, TimeUnit.SECONDS))

        // Emit identical consecutive events to verify WatchMode.EVENT does not deduplicate
        source.emitEvent(event)
        source.emitEvent(event)
        source.emitEvent(event.copy(type = NotificationEventType.REMOVED))

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(
            listOf(
                "posted\tn1\tcom.example\t5000\tfalse\tPing\tHello\n",
                "posted\tn1\tcom.example\t5000\tfalse\tPing\tHello\n",
                "removed\tn1\tcom.example\t5000\tfalse\tPing\tHello\n"
            ),
            received.toList()
        )
    }

    @Test
    fun `dismiss cancels by id or all and rejects unknown, blank, or undismissible id`() {
        val source = FakeNotificationSource().apply {
            active.add(
                NotificationRecord("k1", "com.a", 1L, false, "A", "Body")
            )
            active.add(
                NotificationRecord("k2", "com.b", 2L, true, "B", "Ongoing")
            )
            undismissibleIds.add("k2")
        }
        val vfs = buildVfs(source)

        assertEquals(
            com.kyufie.phonefs.vfs.ActionOutput.Ok,
            vfs.action("/notification/dismiss", rawArgs = listOf("k1"))
        )
        assertEquals(listOf("k1"), source.dismissedIds)
        assertEquals(1, source.active.size)

        val err = assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/dismiss", rawArgs = listOf("k2"))
        }
        assertTrue(err.message.orEmpty().contains("ongoing"))
        assertEquals(1, source.active.size)

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/dismiss", rawArgs = listOf("missing"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/dismiss", rawArgs = listOf("   "))
        }

        assertEquals(
            com.kyufie.phonefs.vfs.ActionOutput.Ok,
            vfs.action("/notification/dismiss", rawArgs = listOf("all"))
        )
        assertEquals(1, source.dismissedAllCount)
    }

    @Test
    fun `classifyDismissStrategy selects listener, notification manager, or undismissible`() {
        assertEquals(
            DismissStrategy.LISTENER_CANCEL,
            classifyDismissStrategy(isOwnPackage = false, isOngoing = false, isForegroundService = false)
        )
        assertEquals(
            DismissStrategy.LISTENER_CANCEL,
            classifyDismissStrategy(isOwnPackage = true, isOngoing = false, isForegroundService = false)
        )
        assertEquals(
            DismissStrategy.OWN_PACKAGE_MANAGER_CANCEL,
            classifyDismissStrategy(isOwnPackage = true, isOngoing = true, isForegroundService = false)
        )
        assertEquals(
            DismissStrategy.UNDISMISSIBLE,
            classifyDismissStrategy(isOwnPackage = false, isOngoing = true, isForegroundService = false)
        )
        assertEquals(
            DismissStrategy.UNDISMISSIBLE,
            classifyDismissStrategy(isOwnPackage = true, isOngoing = true, isForegroundService = true)
        )
        assertEquals(
            DismissStrategy.UNDISMISSIBLE,
            classifyDismissStrategy(isOwnPackage = false, isOngoing = true, isForegroundService = true)
        )
    }

    @Test
    fun `post writes plain text body with default title and auto-generated id`() {
        val source = FakeNotificationSource()
        val vfs = buildVfs(source)

        val generatedId = vfs.action("/notification/post", rawArgs = listOf("Build finished\nLine 2"))
        assertEquals("1\n", (generatedId as com.kyufie.phonefs.vfs.ActionOutput.Text).text)
        assertEquals(1, source.postedRequests.size)
        val req = source.postedRequests.single()
        assertEquals("PhoneFS", req.title)
        assertEquals("Build finished\nLine 2", req.text)
        assertEquals(NotificationPriority.DEFAULT, req.priority)
        assertFalse(req.ongoing)

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/post", rawArgs = listOf("  "))
        }
    }

    @Test
    fun `post action accepts named args and validates input`() {
        val source = FakeNotificationSource()
        val vfs = buildVfs(source)

        val generatedId = vfs.action("/notification/post", rawArgs = listOf("text=a=b+c\nLine 2", "title=Build Status", "priority=high", "ongoing=true"))
        assertEquals("1\n", (generatedId as com.kyufie.phonefs.vfs.ActionOutput.Text).text)

        val req = source.postedRequests.single()
        assertEquals("Build Status", req.title)
        assertEquals("a=b+c\nLine 2", req.text)
        assertEquals(NotificationPriority.HIGH, req.priority)
        assertTrue(req.ongoing)

        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/post", rawArgs = listOf("title=OnlyTitle"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/post", rawArgs = listOf("text=Hi", "id=build-1"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/post", rawArgs = listOf("text=Hi", "priority=urgent"))
        }
        assertThrows(ProviderException.InvalidValueException::class.java) {
            vfs.action("/notification/post", rawArgs = listOf("text="))
        }
    }

    @Test
    fun `permissions are enforced for listener and post nodes`() {
        val source = FakeNotificationSource()
        val vfsNoPerms = buildVfs(source, granted = emptySet())

        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfsNoPerms.read("/notification/list")
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfsNoPerms.action("/notification/dismiss", rawArgs = listOf("all"))
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfsNoPerms.action("/notification/post", rawArgs = listOf("hi"))
        }
        assertThrows(VfsException.PermissionDeniedException::class.java) {
            vfsNoPerms.action("/notification/post", rawArgs = listOf("text=hi"))
        }
    }

    @Test
    fun `README is generated with all notification nodes`() {
        val vfs = buildVfs(FakeNotificationSource())
        val readme = (vfs.read("/notification/README") as VfsOutput.Text).text
        assertTrue(readme.contains("list"))
        assertTrue(readme.contains("events"))
        assertTrue(readme.contains("dismiss"))
        assertTrue(readme.contains("post"))
        assertTrue(readme.contains("Output Formats:"))
        assertTrue(readme.contains("notification_listener"))
        assertTrue(readme.contains("post_notifications"))
    }

    @Test
    fun `alias registry assigns numeric aliases and reuses reserved aliases for posted notifications`() {
        val registry = NotificationAliasRegistry()

        val reservedAuto = registry.reserveForPosted(androidId = 2000, tag = null)
        assertEquals("1", reservedAuto)

        val resolvedAuto = registry.resolveOrAssign(
            androidKey = "0|com.kyufie.phonefs|2000|null|10235",
            isOwnPackage = true,
            androidId = 2000,
            tag = null
        )
        assertEquals("1", resolvedAuto)
        assertEquals("0|com.kyufie.phonefs|2000|null|10235", registry.resolveKey("1"))

        val reservedTagged = registry.reserveForPosted(androidId = 0, tag = "build-1")
        assertEquals("2", reservedTagged)
        assertEquals("2", registry.reserveForPosted(androidId = 0, tag = "build-1"))

        val resolvedTagged = registry.resolveOrAssign(
            androidKey = "0|com.kyufie.phonefs|0|build-1|10235",
            isOwnPackage = true,
            androidId = 0,
            tag = "build-1"
        )
        assertEquals("2", resolvedTagged)

        val thirdParty = registry.resolveOrAssign("0|com.chat|42|null|10100")
        assertEquals("3", thirdParty)

        assertEquals("1", registry.removeByKey("0|com.kyufie.phonefs|2000|null|10235"))
        assertNull(registry.resolveKey("1"))
    }

    @Test
    fun `alias registry prunes inactive keys and cleans up tagged reservations on removal`() {
        val registry = NotificationAliasRegistry()

        val activeKey = "0|com.chat|1|null|10100"
        val staleKey = "0|com.chat|2|null|10100"
        val activeAlias = registry.resolveOrAssign(activeKey)
        val staleAlias = registry.resolveOrAssign(staleKey)

        registry.pruneInactive(setOf(activeKey))

        assertEquals(activeKey, registry.resolveKey(activeAlias))
        assertNull(registry.resolveKey(staleAlias))
        assertNull(registry.resolveKey(staleKey))

        val taggedAlias = registry.reserveForPosted(androidId = 0, tag = "build-1")
        val taggedKey = "0|com.kyufie.phonefs|0|build-1|10235"
        assertEquals(taggedAlias, registry.resolveOrAssign(taggedKey, isOwnPackage = true, androidId = 0, tag = "build-1"))

        assertEquals(
            taggedAlias,
            registry.removeByKey(taggedKey, isOwnPackage = true, androidId = 0, tag = "build-1")
        )
        assertNull(registry.resolveKey(taggedAlias))

        // Re-reserving the same tag after removal should allocate a fresh alias rather than reusing the old one.
        val nextTaggedAlias = registry.reserveForPosted(androidId = 0, tag = "build-1")
        assertFalse(nextTaggedAlias == taggedAlias)
    }

    @Test
    fun `alias registry resolves reserved alias on active sync and remains idempotent on subsequent resolve`() {
        val registry = NotificationAliasRegistry()
        val postedAlias = registry.reserveForPosted(androidId = 2006, tag = null)
        val androidKey = "0|com.kyufie.phonefs|2006|null|10235"

        // Before sync/onNotificationPosted, resolveKey cannot map the reserved alias yet.
        assertNull(registry.resolveKey(postedAlias))

        // Simulates dismissById fallback sync (or onNotificationPosted with no listeners).
        val firstResolved = registry.resolveOrAssign(
            androidKey = androidKey,
            isOwnPackage = true,
            androidId = 2006,
            tag = null
        )
        assertEquals(postedAlias, firstResolved)
        assertEquals(androidKey, registry.resolveKey(postedAlias))

        // Subsequent onNotificationPosted or list read returns the same alias without allocating a new one.
        val secondResolved = registry.resolveOrAssign(
            androidKey = androidKey,
            isOwnPackage = true,
            androidId = 2006,
            tag = null
        )
        assertEquals(postedAlias, secondResolved)
        assertEquals(androidKey, registry.resolveKey(postedAlias))
    }

    @Test
    fun `alias registry consumes pending reserved alias when dismissed before system posts notification`() {
        val registry = NotificationAliasRegistry()
        val postedAlias = registry.reserveForPosted(androidId = 2007, tag = null)

        val consumed = registry.consumeReservedByAlias(postedAlias)
        assertEquals(PostedNotificationIdentity(androidId = 2007, tag = null), consumed)
        assertNull(registry.consumeReservedByAlias(postedAlias))
    }

    @Test
    fun `command runner prints generated id from post action`() {
        val source = FakeNotificationSource()
        val vfs = buildVfs(source)
        val runner = CommandRunner(vfs)
        val outWriter = StringWriter()
        val errWriter = StringWriter()

        val result = runner.execute(
            rawLine = "action /notification/post Hello",
            cwd = "/",
            isShell = true,
            stdout = PrintWriter(outWriter),
            stderr = PrintWriter(errWriter)
        )

        assertEquals(0, result.exitCode)
        assertEquals("", errWriter.toString())
        assertEquals("1\n", outWriter.toString())
    }

    @Test
    fun `reading watch-only or write-only notification nodes throws UnsupportedReadException`() {
        val vfs = buildVfs(FakeNotificationSource())
        assertThrows(VfsException.UnsupportedReadException::class.java) {
            vfs.read("/notification/events")
        }
        assertThrows(VfsException.UnsupportedReadException::class.java) {
            vfs.read("/notification/dismiss")
        }
        assertThrows(VfsException.UnsupportedReadException::class.java) {
            vfs.read("/notification/post")
        }
    }
}
