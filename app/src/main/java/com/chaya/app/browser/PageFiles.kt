package com.chaya.app.browser

import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import com.chaya.app.download.HttpDownloader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID

/** A file a page had the browser save (its own Download button, or a link that is a file), as WebView reported it. */
internal data class PageDownload(
    val url: String,
    val pageUrl: String?,
    /** The server's `Content-Disposition`, which may name the file. */
    val disposition: String?,
    val mimeType: String?,
    /** Null when it is not known. */
    val sizeBytes: Long?,
    /** The person touched the page a moment ago; otherwise the page did this by itself, and it is only offered. */
    val asked: Boolean,
    /** The tab was opened for this file and has no page to show. */
    val inEmptyTab: Boolean,
    /** What the page's own script says of the file. */
    val files: PageFiles,
) {
    /** What the server calls it; null when it says only that this is a file to save (`attachment`). */
    val serverName: String? get() = HttpDownloader.parseContentDisposition(disposition)?.ifBlank { null }

    /** The page made the file itself: it is in its memory (`blob:`) or in the address (`data:`), on no server. */
    val isMadeByPage: Boolean get() = url.startsWith("blob:") || url.startsWith("data:")
}

/** What a file a page saves is called, and what it is. */
internal class PageFileNames(
    private val extensionOf: (String) -> String? = { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) },
    private val mimeTypeOf: (String) -> String? = { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) },
) {
    /** The server's name, else the page's ([offered]), else the address's; with an extension when its kind is known. */
    fun nameOf(download: PageDownload, offered: String?): String {
        val named = sequenceOf(download.serverName, offered, lastPartOf(download.url))
            .mapNotNull { name -> name?.substringAfterLast('/')?.substringAfterLast('\\')?.trim()?.trim('.')?.takeIf { it.isNotEmpty() } }
            .firstOrNull() ?: "Download"
        if (extensionIn(named) != null) return named
        val extension = plain(download.mimeType)?.let(extensionOf) ?: return named
        return "$named.$extension"
    }

    /** What the file called [name] is: many servers call every download a stream of bytes, and its name says more. */
    fun mimeTypeOf(download: PageDownload, name: String): String? {
        val said = plain(download.mimeType)
        return said ?: extensionIn(name)?.let { mimeTypeOf(it.lowercase(Locale.ROOT)) } ?: download.mimeType?.ifBlank { null }
    }

    /** The kind the server gave without its parameters; null when it says only that this is a file to save. */
    private fun plain(mimeType: String?): String? =
        mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it !in ANY_FILE }

    private fun extensionIn(name: String): String? =
        name.substringAfterLast('.', "").takeIf { it.length in 1..5 && it.all(Char::isLetterOrDigit) && it.any(Char::isLetter) }

    private fun lastPartOf(url: String): String? {
        if (!url.startsWith("http")) return null
        val part = url.substringBefore('#').substringBefore('?').substringAfter("://").substringAfter('/', "").substringAfterLast('/')
        return runCatching { URLDecoder.decode(part.replace("+", "%2B"), "UTF-8") }.getOrDefault(part)
    }

    private companion object {
        val ANY_FILE = setOf(
            "application/octet-stream", "binary/octet-stream", "application/force-download", "application/x-download",
            "application/download", "application/x-force-download",
        )
    }
}

/**
 * The files one WebView's active top-level page offers: what the script in `chaya_page_files.js` says of a file whose
 * link was clicked, and its bytes when the page made it itself. A page can say anything here, so nothing is asked of
 * it until WebView reports a download of that very address. Only documents of the page's own origin may speak here, and
 * every navigation clears prior offers and advances the generation so outgoing documents cannot spoof or evict them.
 * Main thread.
 */
internal class PageFiles {
    /** A file a page offered; [size] is null when the page does not hold it (it is on a server). */
    class Offer(
        val id: Long,
        val url: String,
        val name: String?,
        val size: Long?,
        val say: (String) -> Unit,
        val generation: Long = 0L,
    )

    private class Asked(val length: Int, val piece: CompletableDeferred<ByteArray>)

    private val offers = ArrayDeque<Offer>()
    private val waiting = mutableMapOf<String, CompletableDeferred<Offer?>>()
    private val asked = mutableMapOf<String, Asked>()
    private var generation = 0L
    private var activeOrigin: String? = null

    /** The canonical `scheme://host[:port]` origin currently allowed to post offers, or null when none is active. */
    val currentOrigin: String? get() = activeOrigin

    /**
     * Starts a new top-level navigation to [pageUrl]: advances the generation, sets the allowed main-frame origin,
     * drops prior offers, completes any pending offer waiters with null, and fails any in-flight piece reads.
     */
    fun beginNavigation(pageUrl: String?) {
        activeOrigin = originOf(pageUrl)
        clear()
    }

    /**
     * Clears queued offers, waiters, and in-flight piece reads and advances the generation, keeping [activeOrigin] so
     * an in-page download that does not commit a new document can still offer files on the same page.
     */
    fun clear() {
        generation++
        offers.clear()
        waiting.values.forEach { it.complete(null) }
        waiting.clear()
        val gone = IOException("the page navigated away")
        asked.values.forEach { it.piece.completeExceptionally(gone) }
        asked.clear()
    }

    /**
     * Accepts a web message [text] only when it comes from the active page's own origin ([sourceOrigin] matches
     * [activeOrigin]). A frame of the page's own origin counts: it can script the page anyway, and a file made in it
     * can be had from nowhere else. A frame from another site, or a sandboxed one (origin "null"), does not.
     */
    fun heardFrom(text: String, sourceOrigin: String?, say: (String) -> Unit) {
        val expected = activeOrigin ?: return
        val actual = originOf(sourceOrigin) ?: return
        if (actual != expected) return
        heard(text, say)
    }

    /** The page's script said [text]; [say] answers the document it came from. */
    fun heard(text: String, say: (String) -> Unit) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optString("t")) {
            "offer" -> {
                val url = json.optString("url").ifEmpty { return }
                val offer = Offer(
                    id = json.optLong("id"),
                    url = url,
                    name = json.optString("name").ifBlank { null },
                    size = json.optLong("size", -1).takeIf { it >= 0 },
                    say = say,
                    generation = generation,
                )
                offers.addLast(offer)
                if (offers.size > MOST_OFFERS) offers.removeFirst()
                waiting.remove(url)?.complete(offer)
            }
            "piece" -> {
                val one = asked.remove(json.optString("ask")) ?: return
                val bytes = runCatching { Base64.decode(json.optString("data"), Base64.DEFAULT) }.getOrNull()
                if (bytes?.size == one.length) one.piece.complete(bytes)
                else one.piece.completeExceptionally(IOException("not the piece asked for"))
            }
            "gone" -> asked.remove(json.optString("ask"))?.piece?.completeExceptionally(IOException("the page let the file go"))
        }
    }

    /** What the page offered at [url], waiting [forMillis] at most: WebView's report and the page's word race. */
    suspend fun offeredAt(url: String, forMillis: Long): Offer? {
        val expectedGeneration = generation
        val key = keyOf(url)
        offers.lastOrNull { it.url == key && it.generation == expectedGeneration }?.let { return it }
        val coming = waiting.getOrPut(key) { CompletableDeferred() }
        val offer = withTimeoutOrNull(forMillis) { coming.await() }
        if (offer == null && waiting[key] === coming) waiting.remove(key)
        return offer?.takeIf { it.generation == expectedGeneration }
    }

    /** Writes the file the page made and [offer]ed to [out], a piece at a time. */
    suspend fun copy(offer: Offer, out: OutputStream) {
        if (offer.generation != generation) throw IOException("the page navigated away")
        val size = offer.size ?: throw IOException("not a file the page holds")
        var at = 0L
        try {
            while (at < size) {
                if (offer.generation != generation) throw IOException("the page navigated away")
                val length = minOf(PIECE_BYTES, size - at).toInt()
                val name = UUID.randomUUID().toString()
                val piece = CompletableDeferred<ByteArray>()
                asked[name] = Asked(length, piece)
                try {
                    offer.say(JSONObject().put("id", offer.id).put("ask", name).put("at", at).put("length", length).toString())
                    // A page behind another app or the Library may be paused; it goes on when it is back
                    val bytes = withTimeout(PIECE_WAIT_MILLIS) { piece.await() }
                    withContext(Dispatchers.IO) { out.write(bytes) }
                } finally {
                    asked.remove(name)
                }
                at += length
            }
        } finally {
            offers.remove(offer)
            runCatching { offer.say(JSONObject().put("id", offer.id).put("done", true).toString()) }
        }
    }

    companion object {
        /** The script's name for the app, in the page and its own site's frames. */
        const val LISTENER = "ChayaFiles"
        const val PIECE_BYTES = 1024L * 1024
        private const val PIECE_WAIT_MILLIS = 5 * 60_000L
        private const val MOST_OFFERS = 8
        private const val LONG_ADDRESS = 1000

        /** Canonical `scheme://host[:port]` origin for an HTTP(S) address, or null for opaque/non-web origins. */
        fun originOf(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val uri = runCatching { url.toUri() }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "http" || it == "https" } ?: return null
            val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
            val port = uri.port
            val defaultPort = if (scheme == "https") 443 else 80
            val authority = if (port > 0 && port != defaultPort) "$host:$port" else host
            return "$scheme://$authority"
        }

        /** The address as the script says it: a `data:` address holds the whole file, so a long one is shortened. */
        fun keyOf(url: String): String = if (url.length > LONG_ADDRESS) url.take(LONG_ADDRESS) + "#" + url.length else url

        /** The bytes in a `data:` address; null when it cannot be read. */
        fun bytesIn(url: String): ByteArray? {
            val comma = url.indexOf(',')
            if (!url.startsWith("data:") || comma < 0) return null
            val body = url.substring(comma + 1).substringBefore('#')
            return runCatching {
                if (url.substring(0, comma).endsWith(";base64", ignoreCase = true)) Base64.decode(Uri.decode(body), Base64.DEFAULT)
                else unescaped(body)
            }.getOrNull()
        }

        /** `%41` as its byte, anything else as it is: not text, which would change bytes that are not UTF-8. */
        private fun unescaped(body: String): ByteArray {
            val out = java.io.ByteArrayOutputStream(body.length)
            var i = 0
            while (i < body.length) {
                val byte = if (body[i] == '%') body.substring(i + 1, minOf(i + 3, body.length)).toIntOrNull(16) else null
                if (byte != null) {
                    out.write(byte)
                    i += 3
                } else {
                    out.write(body[i].toString().toByteArray())
                    i++
                }
            }
            return out.toByteArray()
        }
    }
}
