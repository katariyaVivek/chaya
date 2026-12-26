package com.chaya.app.browser

import android.net.Uri
import android.util.Base64
import android.webkit.MimeTypeMap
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
 * The files one WebView's pages offer: what the script in `chaya_page_files.js` says of a file whose link was clicked,
 * and its bytes when the page made it itself. A page can say anything here, so nothing is asked of it until WebView
 * reports a download of that very address. Every frame can speak here, an ad's too, so each piece is asked for under a
 * name of its own that only the document with the file is told and nobody can guess. Main thread.
 */
internal class PageFiles {
    /** A file a page offered; [size] is null when the page does not hold it (it is on a server). */
    class Offer(val id: Long, val url: String, val name: String?, val size: Long?, val say: (String) -> Unit)

    private class Asked(val length: Int, val piece: CompletableDeferred<ByteArray>)

    private val offers = ArrayDeque<Offer>()
    private val waiting = mutableMapOf<String, CompletableDeferred<Offer>>()
    private val asked = mutableMapOf<String, Asked>()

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
        val key = keyOf(url)
        offers.lastOrNull { it.url == key }?.let { return it }
        val coming = waiting.getOrPut(key) { CompletableDeferred() }
        return withTimeoutOrNull(forMillis) { coming.await() }.also { if (it == null) waiting.remove(key) }
    }

    /** Writes the file the page made and [offer]ed to [out], a piece at a time. */
    suspend fun copy(offer: Offer, out: OutputStream) {
        val size = offer.size ?: throw IOException("not a file the page holds")
        var at = 0L
        try {
            while (at < size) {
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
        /** The script's name for the app, in every frame. */
        const val LISTENER = "ChayaFiles"
        const val PIECE_BYTES = 1024L * 1024
        private const val PIECE_WAIT_MILLIS = 5 * 60_000L
        private const val MOST_OFFERS = 8
        private const val LONG_ADDRESS = 1000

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
