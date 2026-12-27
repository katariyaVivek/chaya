package com.chaya.app.diagnostics

/**
 * Privacy-scrubbed diagnostics events for the on-device log. Raw URLs never
 * reach the log: [scrubbed] strips embedded credentials, query parameters and
 * fragments (where session tokens live) before recording.
 */
sealed class ChayaEvent {
    abstract val timestamp: Long

    /** Media surfaced to the user, by detection layer and MIME type. */
    data class MediaDetected(
        val url: String,
        val source: String,
        val mimeType: String?,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : ChayaEvent()

    /** Every DownloadManager state flip, from the single choke points. */
    data class DownloadStateChanged(
        val taskId: Long,
        val from: String,
        val to: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : ChayaEvent()

    /** Classified failure (kind + retryable), never the raw exception text. */
    data class DownloadFailed(
        val taskId: Long,
        val errorKind: String,
        val retryable: Boolean,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : ChayaEvent()

    /** Top-level page load completed. */
    data class PageLoaded(
        val url: String,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : ChayaEvent()

    /** Caught (non-fatal) exception with its tag. */
    data class CaughtException(
        val tag: String,
        val message: String?,
        override val timestamp: Long = System.currentTimeMillis(),
    ) : ChayaEvent()

    companion object {
        private val urlInText = Regex(
            "[a-zA-Z][a-zA-Z0-9+.-]*://[^\\s'\"<>]+|\\bmagnet:[?#][^\\s'\"<>]*",
            RegexOption.IGNORE_CASE,
        )

        /** [text] with every address in it cut to scheme, host, port and path, as [scrubbed] does for one address. */
        fun scrubbedText(text: String): String =
            urlInText.replace(text) { scrubUrl(it.value) }

        /** Strips embedded userinfo, query and fragment; keeps scheme/host/port/path for debugging. */
        fun scrubbed(rawUrl: String?): String? {
            if (rawUrl.isNullOrBlank()) return null
            return scrubUrl(rawUrl)
        }

        private fun scrubUrl(url: String): String {
            val withoutQueryOrFragment = url.substringBefore('#').substringBefore('?')
            val schemeEnd = withoutQueryOrFragment.indexOf("://")
            if (schemeEnd < 0) return withoutQueryOrFragment
            val afterScheme = schemeEnd + 3
            val pathStart = withoutQueryOrFragment.indexOf('/', afterScheme)
            val authority = if (pathStart >= 0) {
                withoutQueryOrFragment.substring(afterScheme, pathStart)
            } else {
                withoutQueryOrFragment.substring(afterScheme)
            }
            val cleanAuthority = authority.substringAfterLast('@')
            val path = if (pathStart >= 0) withoutQueryOrFragment.substring(pathStart) else ""
            return withoutQueryOrFragment.substring(0, afterScheme) + cleanAuthority + path
        }
    }
}
