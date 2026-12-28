package com.kyufie.phonefs.update

import android.content.Context
import androidx.core.content.edit
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseNotice(
    val tag: String,
    val releaseUrl: String
)

/** Persisted state for throttling update checks and remembering dismissed notices. */
internal data class ReleaseCheckState(
    val lastCheckedMs: Long = 0L,
    val cachedLatestTag: String? = null,
    val dismissedTag: String? = null
)

/** Persistence abstraction so [ReleaseChecker] can be unit-tested without Android [Context]. */
internal interface ReleaseCheckStore {
    fun load(): ReleaseCheckState
    fun saveLastChecked(nowMs: Long, latestTag: String)
    fun saveDismissedTag(tag: String)
}

private class SharedPreferencesReleaseCheckStore(context: Context) : ReleaseCheckStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): ReleaseCheckState = ReleaseCheckState(
        lastCheckedMs = prefs.getLong(KEY_LAST_CHECKED_MS, 0L),
        cachedLatestTag = prefs.getString(KEY_CACHED_TAG, null),
        dismissedTag = prefs.getString(KEY_DISMISSED_TAG, null)
    )

    override fun saveLastChecked(nowMs: Long, latestTag: String) {
        prefs.edit {
            putLong(KEY_LAST_CHECKED_MS, nowMs)
            putString(KEY_CACHED_TAG, latestTag)
        }
    }

    override fun saveDismissedTag(tag: String) {
        prefs.edit { putString(KEY_DISMISSED_TAG, tag) }
    }

    companion object {
        private const val PREFS_NAME = "release_checker"
        private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
        private const val KEY_CACHED_TAG = "cached_latest_tag"
        private const val KEY_DISMISSED_TAG = "dismissed_tag"
    }
}

/**
 * Checks GitHub Releases' `version.json` asset for newer versions, throttling network requests
 * and remembering dismissed release tags in [android.content.SharedPreferences].
 */
class ReleaseChecker internal constructor(
    repoUrl: String,
    private val currentVersionName: String,
    private val store: ReleaseCheckStore,
    private val fetchMetadata: (url: String) -> String? = ::fetchUrlText
) {
    constructor(
        context: Context,
        repoUrl: String,
        currentVersionName: String
    ) : this(
        repoUrl = repoUrl,
        currentVersionName = currentVersionName,
        store = SharedPreferencesReleaseCheckStore(context)
    )

    private val baseRepoUrl = repoUrl.trimEnd('/')

    fun checkForUpdate(nowMs: Long = System.currentTimeMillis()): ReleaseNotice? {
        var state = store.load()
        if (nowMs - state.lastCheckedMs >= CHECK_INTERVAL_MS) {
            val fetchedTag = fetchLatestTag()
            if (fetchedTag != null) {
                store.saveLastChecked(nowMs, fetchedTag)
                state = state.copy(lastCheckedMs = nowMs, cachedLatestTag = fetchedTag)
            }
        }
        return buildNotice(state)
    }

    fun dismiss(tag: String) {
        store.saveDismissedTag(tag)
    }

    private fun buildNotice(state: ReleaseCheckState): ReleaseNotice? {
        val latestTag = state.cachedLatestTag
        if (latestTag.isNullOrBlank()) return null
        if (latestTag == state.dismissedTag) return null

        val current = SemanticVersion.parse(currentVersionName) ?: return null
        val latest = SemanticVersion.parse(latestTag) ?: return null
        if (latest <= current) return null

        return ReleaseNotice(
            tag = latestTag,
            releaseUrl = "$baseRepoUrl/releases/tag/$latestTag"
        )
    }

    private fun fetchLatestTag(): String? {
        val url = "$baseRepoUrl/releases/latest/download/$METADATA_FILE"
        val body = fetchMetadata(url) ?: return null
        return parseReleaseTag(body)
    }

    companion object {
        private const val METADATA_FILE = "version.json"
        internal const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val TIMEOUT_MS = 30_000
        internal const val MAX_RESPONSE_BYTES = 16 * 1024

        internal fun fetchUrlText(url: String): String? {
            return runCatching {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                }
                try {
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                    if (connection.contentLengthLong > MAX_RESPONSE_BYTES) return@runCatching null
                    connection.inputStream.use { input ->
                        readBoundedText(input, MAX_RESPONSE_BYTES)
                    }
                } finally {
                    connection.disconnect()
                }
            }.getOrNull()
        }

        private fun readBoundedText(input: java.io.InputStream, maxBytes: Int): String? {
            val buffer = ByteArray(maxBytes + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read == -1) break
                total += read
            }
            if (total > maxBytes) return null
            return String(buffer, 0, total, Charsets.UTF_8)
        }
    }
}
