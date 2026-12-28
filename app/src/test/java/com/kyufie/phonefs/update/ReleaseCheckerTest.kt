package com.kyufie.phonefs.update

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseCheckerTest {

    private class FakeReleaseCheckStore(
        var state: ReleaseCheckState = ReleaseCheckState()
    ) : ReleaseCheckStore {
        override fun load(): ReleaseCheckState = state

        override fun saveLastChecked(nowMs: Long, latestTag: String) {
            state = state.copy(lastCheckedMs = nowMs, cachedLatestTag = latestTag)
        }

        override fun saveDismissedTag(tag: String) {
            state = state.copy(dismissedTag = tag)
        }
    }

    @Test
    fun `returns notice with trimmed repo url when fetched release is newer`() {
        val store = FakeReleaseCheckStore()
        var requestedUrl: String? = null
        val checker = ReleaseChecker(
            repoUrl = "https://github.com/kyufie/phonefs/",
            currentVersionName = "0.1.0",
            store = store,
            fetchMetadata = { url ->
                requestedUrl = url
                """{"tag":"v0.2.0"}"""
            }
        )

        val notice = checker.checkForUpdate(nowMs = ReleaseChecker.CHECK_INTERVAL_MS)

        assertEquals("https://github.com/kyufie/phonefs/releases/latest/download/version.json", requestedUrl)
        assertEquals(
            ReleaseNotice(
                tag = "v0.2.0",
                releaseUrl = "https://github.com/kyufie/phonefs/releases/tag/v0.2.0"
            ),
            notice
        )
    }

    @Test
    fun `returns null when fetched release is same or older or invalid`() {
        val cases = listOf(
            "0.1.0" to """{"tag":"v0.1.0"}""",
            "0.2.0" to """{"tag":"v0.1.0"}""",
            "0.2.0" to """{"tag":"v0.2.0-rc1"}""",
            "0.1.0" to """{"tag":"not-a-version"}""",
            "invalid" to """{"tag":"v0.2.0"}"""
        )

        for ((currentVersion, payload) in cases) {
            val checker = ReleaseChecker(
                repoUrl = "https://github.com/kyufie/phonefs",
                currentVersionName = currentVersion,
                store = FakeReleaseCheckStore(),
                fetchMetadata = { payload }
            )

            assertNull(
                "Expected null for current=$currentVersion payload=$payload",
                checker.checkForUpdate(nowMs = ReleaseChecker.CHECK_INTERVAL_MS)
            )
        }
    }

    @Test
    fun `throttles network requests within check interval and refreshes afterwards`() {
        val store = FakeReleaseCheckStore()
        var fetchCount = 0
        var latestPayload = """{"tag":"v0.2.0"}"""
        val checker = ReleaseChecker(
            repoUrl = "https://github.com/kyufie/phonefs",
            currentVersionName = "0.1.0",
            store = store,
            fetchMetadata = {
                fetchCount++
                latestPayload
            }
        )

        val t0 = ReleaseChecker.CHECK_INTERVAL_MS
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = t0)?.tag)
        assertEquals(1, fetchCount)

        latestPayload = """{"tag":"v0.3.0"}"""
        val beforeExpiry = t0 + ReleaseChecker.CHECK_INTERVAL_MS - 1
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = beforeExpiry)?.tag)
        assertEquals(1, fetchCount)

        val atExpiry = t0 + ReleaseChecker.CHECK_INTERVAL_MS
        assertEquals("v0.3.0", checker.checkForUpdate(nowMs = atExpiry)?.tag)
        assertEquals(2, fetchCount)
    }

    @Test
    fun `failed fetch does not start cooldown and retains cached notice`() {
        val store = FakeReleaseCheckStore()
        var fetchCount = 0
        var shouldFail = false
        val checker = ReleaseChecker(
            repoUrl = "https://github.com/kyufie/phonefs",
            currentVersionName = "0.1.0",
            store = store,
            fetchMetadata = {
                fetchCount++
                if (shouldFail) null else """{"tag":"v0.2.0"}"""
            }
        )

        val t0 = ReleaseChecker.CHECK_INTERVAL_MS
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = t0)?.tag)

        shouldFail = true
        val t1 = t0 + ReleaseChecker.CHECK_INTERVAL_MS
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = t1)?.tag)
        assertEquals(2, fetchCount)
        assertEquals(t0, store.state.lastCheckedMs)

        // Failed check does not block retrying once connectivity recovers.
        shouldFail = false
        val t2 = t1 + 1_000L
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = t2)?.tag)
        assertEquals(3, fetchCount)
        assertEquals(t2, store.state.lastCheckedMs)
    }

    @Test
    fun `dismiss hides dismissed tag until a newer tag is fetched`() {
        val store = FakeReleaseCheckStore()
        var latestTag = "v0.2.0"
        val checker = ReleaseChecker(
            repoUrl = "https://github.com/kyufie/phonefs",
            currentVersionName = "0.1.0",
            store = store,
            fetchMetadata = { """{"tag":"$latestTag"}""" }
        )

        val t0 = ReleaseChecker.CHECK_INTERVAL_MS
        assertEquals("v0.2.0", checker.checkForUpdate(nowMs = t0)?.tag)

        checker.dismiss("v0.2.0")
        assertNull(checker.checkForUpdate(nowMs = t0 + 1_000L))
        assertNull(checker.checkForUpdate(nowMs = t0 + ReleaseChecker.CHECK_INTERVAL_MS))

        latestTag = "v0.3.0"
        assertEquals("v0.3.0", checker.checkForUpdate(nowMs = t0 + 2 * ReleaseChecker.CHECK_INTERVAL_MS)?.tag)
    }

    @Test
    fun `default http fetcher handles 200 redirects and non-200 responses`() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        try {
            server.createContext("/releases/latest/download/version.json") { exchange ->
                exchange.responseHeaders.add("Location", "/cdn/version.json")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            server.createContext("/cdn/version.json") { exchange ->
                val bytes = """{"tag":"v0.2.0"}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.createContext("/missing/releases/latest/download/version.json") { exchange ->
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
            }
            server.createContext("/huge/releases/latest/download/version.json") { exchange ->
                val padding = " ".repeat(ReleaseChecker.MAX_RESPONSE_BYTES + 128)
                val bytes = """{"tag":"v0.2.0"}$padding""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()

            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val okChecker = ReleaseChecker(
                repoUrl = baseUrl,
                currentVersionName = "0.1.0",
                store = FakeReleaseCheckStore()
            )
            assertEquals(
                ReleaseNotice(
                    tag = "v0.2.0",
                    releaseUrl = "$baseUrl/releases/tag/v0.2.0"
                ),
                okChecker.checkForUpdate(nowMs = ReleaseChecker.CHECK_INTERVAL_MS)
            )

            val missingChecker = ReleaseChecker(
                repoUrl = "$baseUrl/missing",
                currentVersionName = "0.1.0",
                store = FakeReleaseCheckStore()
            )
            assertNull(missingChecker.checkForUpdate(nowMs = ReleaseChecker.CHECK_INTERVAL_MS))

            val hugeChecker = ReleaseChecker(
                repoUrl = "$baseUrl/huge",
                currentVersionName = "0.1.0",
                store = FakeReleaseCheckStore()
            )
            assertNull(hugeChecker.checkForUpdate(nowMs = ReleaseChecker.CHECK_INTERVAL_MS))
        } finally {
            server.stop(0)
        }
    }
}
