package com.kyufie.phonefs.update

import android.content.Context
import androidx.core.content.edit
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseNotice(
    val tag: String,
    val releaseUrl: String
)

/**
 * Checks GitHub Releases' `version.json` asset for newer versions, throttling network requests
 * and remembering dismissed release tags in [android.content.SharedPreferences].
 */
class ReleaseChecker(
    context: Context,
    repoUrl: String,
    private val currentVersionName: String
) {
    private val baseRepoUrl = repoUrl.trimEnd('/')
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun checkForUpdate(nowMs: Long = System.currentTimeMillis()): ReleaseNotice? {
        val lastChecked = prefs.getLong(KEY_LAST_CHECKED_MS, 0L)
        if (nowMs - lastChecked >= CHECK_INTERVAL_MS) {
            val fetchedTag = fetchLatestTag()
            if (fetchedTag != null) {
                prefs.edit {
                    putString(KEY_CACHED_TAG, fetchedTag)
                    putLong(KEY_LAST_CHECKED_MS, nowMs)
                }
            } else {
                prefs.edit { putLong(KEY_LAST_CHECKED_MS, nowMs) }
            }
        }
        return buildNotice(prefs.getString(KEY_CACHED_TAG, null))
    }

    fun dismiss(tag: String) {
        prefs.edit { putString(KEY_DISMISSED_TAG, tag) }
    }

    private fun buildNotice(latestTag: String?): ReleaseNotice? {
        if (latestTag.isNullOrBlank()) return null
        if (latestTag == prefs.getString(KEY_DISMISSED_TAG, null)) return null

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
        return runCatching {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                parseReleaseTag(body)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }

    companion object {
        private const val PREFS_NAME = "release_checker"
        private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
        private const val KEY_CACHED_TAG = "cached_latest_tag"
        private const val KEY_DISMISSED_TAG = "dismissed_tag"
        private const val METADATA_FILE = "version.json"
        private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val TIMEOUT_MS = 5_000
    }
}
