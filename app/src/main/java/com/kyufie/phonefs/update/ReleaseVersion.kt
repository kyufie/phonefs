package com.kyufie.phonefs.update

import java.math.BigInteger

/**
 * Semantic version (`major.minor.patch`) parsed from a version string or git tag such as `v0.1.0`.
 * Pre-release identifiers (e.g. `-rc1`, `-alpha.1`) follow SemVer 2.0.0 ordering below the
 * corresponding final release, and optional `+build` metadata is ignored during comparison.
 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null
) : Comparable<SemanticVersion> {

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        return when {
            preRelease == other.preRelease -> 0
            preRelease == null -> 1
            other.preRelease == null -> -1
            else -> comparePreRelease(preRelease, other.preRelease)
        }
    }

    companion object {
        private val VERSION_REGEX = Regex(
            """^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"""
        )

        fun parse(raw: String): SemanticVersion? {
            val match = VERSION_REGEX.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val preRelease = match.groupValues[4].takeIf { it.isNotEmpty() }
            return SemanticVersion(major, minor, patch, preRelease)
        }

        private fun comparePreRelease(a: String, b: String): Int {
            val aParts = a.split('.')
            val bParts = b.split('.')
            val count = minOf(aParts.size, bParts.size)
            for (i in 0 until count) {
                val aPart = aParts[i]
                val bPart = bParts[i]
                val aNum = aPart.toBigIntegerOrNullIfDigits()
                val bNum = bPart.toBigIntegerOrNullIfDigits()
                val cmp = when {
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    aNum != null -> -1
                    bNum != null -> 1
                    else -> aPart.compareTo(bPart)
                }
                if (cmp != 0) return cmp
            }
            return aParts.size.compareTo(bParts.size)
        }

        private fun String.toBigIntegerOrNullIfDigits(): BigInteger? =
            if (isNotEmpty() && all { it in '0'..'9' }) BigInteger(this) else null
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
