package com.kyufie.phonefs.update

/**
 * Semantic version (`major.minor.patch`) parsed from a version string or git tag such as `v0.1.0`.
 * Any pre-release suffix (e.g. `-rc1`) sorts below the corresponding final release.
 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val isPreRelease: Boolean = false
) : Comparable<SemanticVersion> {

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        return when {
            isPreRelease == other.isPreRelease -> 0
            isPreRelease -> -1
            else -> 1
        }
    }

    companion object {
        private val VERSION_REGEX = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:-(.+))?$""")

        fun parse(raw: String): SemanticVersion? {
            val match = VERSION_REGEX.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val isPreRelease = match.groupValues[4].isNotEmpty()
            return SemanticVersion(major, minor, patch, isPreRelease)
        }
    }
}

/**
 * Extracts the release tag from a minimal `version.json` payload (e.g. `{"tag":"v0.2.0"}`).
 */
internal fun parseReleaseTag(json: String): String? {
    val match = Regex(""""tag"\s*:\s*"([^"]+)"""").find(json) ?: return null
    val tag = match.groupValues[1].trim()
    return tag.takeIf { SemanticVersion.parse(it) != null }
}
