package com.chaya.app.download

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import com.chaya.app.R

/**
 * Categorized download failure: a localized string resource (plus English fallback)
 * for the downloads screen and whether retrying could plausibly help.
 *
 * Raw OkHttp/Media3 exception text (e.g. "timeout", "Unable to resolve
 * host...") is never shown verbatim — [DownloadManager.failTask] classifies
 * every failure through [from] first.
 */
sealed class DownloadError(
    val userMessage: String,
    val retryable: Boolean,
    @param:StringRes val messageResId: Int,
    val messageArgs: List<Any> = emptyList(),
) {
    /** The site refused the address (401 or 403): for a download looked up from a link, a fresh lookup may fix it. */
    open val isDenied: Boolean get() = false

    /** Resolves this error's localized message using Android [resources]. */
    open fun localizedMessage(resources: Resources): String =
        if (messageArgs.isEmpty()) resources.getString(messageResId)
        else resources.getString(messageResId, *messageArgs.toTypedArray())

    /** Resolves this error's localized message using [context]. */
    fun localizedMessage(context: Context): String = localizedMessage(context.resources)

    /** Lost connectivity, DNS failure, or socket timeout. */
    data class Network(val cause: Throwable) : DownloadError(
        userMessage = "Connection lost — check your network",
        retryable = true,
        messageResId = R.string.errors_android_network,
    )

    /** HTTP error status from the server. */
    data class HttpStatus(val code: Int) : DownloadError(
        userMessage = when (code) {
            401, 403 -> "Access denied — the link may have expired"
            404 -> "File not found on the server"
            429 -> "Too many requests — try again shortly"
            in 500..599 -> "Server error — try again shortly"
            else -> "Download failed (HTTP $code)"
        },
        retryable = code == 429 || code >= 500,
        messageResId = when (code) {
            401, 403 -> R.string.errors_android_http_denied
            404 -> R.string.errors_android_http_not_found
            429 -> R.string.errors_android_http_rate_limited
            in 500..599 -> R.string.errors_android_http_server
            else -> R.string.errors_android_http_other
        },
        messageArgs = when (code) {
            401, 403, 404, 429, in 500..599 -> emptyList()
            else -> listOf(code)
        },
    ) {
        override val isDenied: Boolean get() = code == 401 || code == 403
    }

    /** A fresh address, looked up after the first denial, was refused too. */
    object RefusedAgain : DownloadError(
        userMessage = "The site refused it again — try again in a little while",
        retryable = false,
        messageResId = R.string.errors_android_refused_again,
    ) {
        override val isDenied: Boolean get() = true
    }

    /** Disk filled mid-download. */
    object StorageFull : DownloadError(
        userMessage = "Not enough storage space. Free up space and try again.",
        retryable = true,
        messageResId = R.string.errors_android_storage_full,
    )

    /** Media the pipeline cannot handle yet. */
    object UnsupportedFormat : DownloadError(
        userMessage = "This format isn't supported yet",
        retryable = false,
        messageResId = R.string.errors_android_unsupported_format,
    )

    /** Picture and sound arrived but could not be joined into one file; retrying only repeats the join. */
    data class CouldNotCombine(val cause: Throwable) : DownloadError(
        userMessage = "Couldn't combine the picture and sound",
        retryable = true,
        messageResId = R.string.errors_android_could_not_combine,
    )

    /** An archive's contents could not be listed; [message] says why (a sign-in is needed, the account is private). */
    data class Listing(val message: String, val canRetry: Boolean = true) : DownloadError(
        userMessage = message,
        retryable = canRetry,
        messageResId = R.string.errors_android_listing_default,
    ) {
        override fun localizedMessage(resources: Resources): String =
            if (message.isNotBlank() && message != DEFAULT_LISTING_MESSAGE) message
            else resources.getString(messageResId)
    }

    /** User-cancelled; recorded for completeness, never shown as a failure. */
    object Cancelled : DownloadError(
        userMessage = "Cancelled",
        retryable = false,
        messageResId = R.string.errors_android_cancelled,
    )

    /** Anything the classifier cannot place; retry stays available. */
    data class Unknown(val cause: Throwable) : DownloadError(
        userMessage = "Couldn't finish the download — try again",
        retryable = true,
        messageResId = R.string.errors_android_unknown,
    )

    companion object {
        private const val DEFAULT_LISTING_MESSAGE = "Couldn't list what to save"
        /** Matches the `IOException("HTTP <code>: ...")` shape HttpDownloader already emits. */
        private val httpStatusPattern = Regex("""HTTP\s+(\d{3})\b""")

        /** Classifies a raw failure into the taxonomy above. */
        fun from(throwable: Throwable): DownloadError {
            if (throwable is java.util.concurrent.CancellationException) return Cancelled
            // Before the join check: a join that ran out of room says so deep in its cause chain.
            if (isStorageFull(throwable)) return StorageFull
            if (throwable is RefusedAgainException) return RefusedAgain
            if (throwable is CombineException) return CouldNotCombine(throwable)
            if (throwable is ArchiveListingException) {
                return Listing(throwable.message ?: "Couldn't list what to save", throwable.retryable)
            }
            httpStatusPattern.find(throwable.message ?: "")?.let { match ->
                return HttpStatus(match.groupValues[1].toInt())
            }
            return when (throwable) {
                is java.net.UnknownHostException,
                is java.net.SocketTimeoutException,
                is java.net.ConnectException,
                is java.net.SocketException,
                is java.io.InterruptedIOException,
                -> Network(throwable)
                is java.io.IOException -> {
                    // IOExceptions wrapping a network cause (e.g. OkHttp's
                    // RouteException chains) are connectivity, not server bugs.
                    if (hasNetworkCause(throwable)) Network(throwable) else Unknown(throwable)
                }
                else -> Unknown(throwable)
            }
        }

        /** Walks the cause chain for ENOSPC / "no space left" signals. */
        private fun isStorageFull(throwable: Throwable): Boolean {
            var current: Throwable? = throwable
            while (current != null) {
                val message = current.message?.lowercase() ?: ""
                if ("enospc" in message || "no space left" in message) return true
                current = current.cause
            }
            return false
        }

        /** Walks the cause chain for connectivity failures wrapped in generic IOExceptions. */
        private fun hasNetworkCause(throwable: Throwable): Boolean {
            var current = throwable.cause
            while (current != null) {
                if (current is java.net.UnknownHostException ||
                    current is java.net.SocketTimeoutException ||
                    current is java.net.ConnectException ||
                    current is java.net.SocketException
                ) return true
                current = current.cause
            }
            return false
        }
    }
}

/** A looked-up download was denied again with the fresh address it was just given. */
class RefusedAgainException : java.io.IOException("The site refused it again")
