package com.chaya.app.diagnostics

import android.util.Log

/**
 * Scrubbed wrapper around Android's system log for diagnostic warnings.
 *
 * Raw [Throwable] instances are never passed directly to [Log.w] because
 * Android formats their unscrubbed messages and cause chains into logcat.
 * Instead, both [message] and the exception's cause chain are formatted and
 * passed through [ChayaEvent.scrubbedText] before logging.
 */
object DiagnosticLog {
    private const val MAX_CAUSE_DEPTH = 5

    /**
     * Formats a sequence of causes starting at [start] (up to [maxDepth] entries) as
     * `ClassName: message ← ...`, with every URL scrubbed of credentials, query strings,
     * and fragments.
     */
    fun formatCauseChain(start: Throwable?, maxDepth: Int = MAX_CAUSE_DEPTH): String {
        if (start == null || maxDepth <= 0) return ""
        val seen = HashSet<Throwable>()
        return generateSequence(start) { it.cause }
            .takeWhile { seen.add(it) }
            .take(maxDepth)
            .joinToString(" ← ") { cause ->
                val msg = cause.message?.let(ChayaEvent::scrubbedText)
                if (msg != null) "${cause.javaClass.simpleName}: $msg" else cause.javaClass.simpleName
            }
    }

    /** Builds the scrubbed single-string payload written to logcat. */
    fun formatWarning(message: String, throwable: Throwable? = null): String {
        val scrubbedMessage = ChayaEvent.scrubbedText(message)
        val scrubbedCause = formatCauseChain(throwable)
        return if (scrubbedCause.isEmpty()) {
            scrubbedMessage
        } else {
            "$scrubbedMessage ($scrubbedCause)"
        }
    }

    /** Logs a warning to Android logcat with [message] and any [throwable] cause chain scrubbed. */
    fun w(tag: String, message: String, throwable: Throwable? = null) {
        Log.w(tag, formatWarning(message, throwable))
    }
}
