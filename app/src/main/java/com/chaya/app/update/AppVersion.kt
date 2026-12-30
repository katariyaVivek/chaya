package com.chaya.app.update

/**
 * A numeric `major.minor.patch` app version (e.g. `0.6.0` or `v0.10.0`).
 *
 * Pre-release suffixes, build metadata, and non-numeric tags are intentionally rejected by [parse]
 * so only stable release versions are compared.
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
) : Comparable<AppVersion> {

    init {
        require(major >= 0 && minor >= 0 && patch >= 0) {
            "Version components must be non-negative: $major.$minor.$patch"
        }
    }

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        return patch.compareTo(other.patch)
    }

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        /**
         * Parses a version string such as `"0.6.0"` or `"v0.10.0"`.
         *
         * Strips at most one leading `'v'`. Returns `null` for malformed tags, pre-release or
         * build-metadata suffixes, negative numbers, extra segments, or integer overflow.
         */
        fun parse(raw: String): AppVersion? {
            if (raw.isEmpty()) return null
            val withoutPrefix = raw.removePrefix("v")
            val parts = withoutPrefix.split('.')
            if (parts.size != 3) return null
            val numbers = IntArray(3)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty() || !part.all { it in '0'..'9' }) return null
                numbers[i] = part.toIntOrNull() ?: return null
            }
            return AppVersion(numbers[0], numbers[1], numbers[2])
        }
    }
}
