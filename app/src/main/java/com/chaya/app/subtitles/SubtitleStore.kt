package com.chaya.app.subtitles

import com.chaya.app.download.SafeRedirectInterceptor
import com.chaya.app.download.withSafeRedirects
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** A video's subtitles as Chaya kept them: their language ("en") and lines, with which line shows when. */
class SavedSubtitles(val language: String, val lines: List<SubtitleLine>) {
    val spans: List<SubtitleSpan> = Subtitles.timeline(lines)

    /** The line shown at [atMs], by its index in [lines]; null between lines. */
    fun lineAt(atMs: Long): Int? = Subtitles.lineAt(spans, atMs)
}

/**
 * The subtitles saved with videos: fetched from the site when the download starts (its addresses expire), kept as SRT
 * in the app's own files ("12.en.srt", by download), read by the player, and deleted with the download. Nothing is
 * kept when the site's answer is not subtitles, and a fetch that fails never touches the download itself.
 *
 * A video's chapters are kept beside them the same way ("12.chapters", [Chapters.toText]), and go with them.
 */
class SubtitleStore(
    private val dir: File,
    client: OkHttpClient = defaultClient(),
) {
    private val client: OkHttpClient = client.withSafeRedirects()
    /** Fetches [source] for download [id] and keeps it; whether anything was kept. Never throws. */
    suspend fun save(
        id: Long,
        source: SubtitleSource,
        shouldWrite: () -> Boolean = { true },
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching { fetch(source) }.getOrNull()?.let { text ->
            val lines = Subtitles.parse(text)
            if (lines.isEmpty()) return@withContext false
            // The language was made safe for a file's name by Subtitles.fileLanguage; checked again all the same
            val language = Subtitles.fileLanguage(source.language)?.takeIf { it == source.language }
                ?: return@withContext false
            if (!shouldWrite()) return@withContext false
            writeTextAtomically(File(dir, "$id.$language.srt"), Subtitles.toSrt(lines))
        } ?: false
    }

    private suspend fun fetch(source: SubtitleSource): String? {
        val url = source.url.toHttpUrlOrNull() ?: return null
        val request = Request.Builder().url(url).apply {
            source.headers.forEach { (name, value) -> runCatching { header(name, value) } }
        }.build()
        val call = client.newCall(request)
        val response = suspendCancellableCoroutine<Response> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response) { _, value, _ -> value.close() }
                    } else {
                        response.close()
                    }
                }
            })
        }
        return response.use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            // A subtitles file is small; anything far bigger is not one
            if (body.contentLength() > MAX_BYTES) return null
            val bodySource = body.source()
            // Reads until there is more than the most allowed, or the answer ends
            if (bodySource.request(MAX_BYTES + 1)) return null
            bodySource.buffer.readUtf8()
        }
    }

    /** The subtitles kept for download [id], read; null when there are none. Reads a file, so not on the main thread. */
    fun load(id: Long): SavedSubtitles? {
        val file = fileFor(id) ?: return null
        val language = file.name.removePrefix("$id.").removeSuffix(".srt")
        val lines = runCatching { Subtitles.parse(file.readText()) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return SavedSubtitles(language, lines)
    }

    /** Keeps [chapters] for download [id], or nothing when it has none; whether they were kept. Never throws. */
    fun saveChapters(id: Long, chapters: List<Chapter>): Boolean {
        if (chapters.size < 2) return false
        return writeTextAtomically(chaptersFile(id), Chapters.toText(chapters))
    }

    /** The chapters kept for download [id]; none when it has none. Reads a file, so not on the main thread. */
    fun loadChapters(id: Long): List<Chapter> =
        runCatching { chaptersFile(id).takeIf { it.isFile }?.readText()?.let(Chapters::fromText) }.getOrNull().orEmpty()

    private fun chaptersFile(id: Long) = File(dir, "$id.chapters")

    private fun wordsFile(id: Long) = File(dir, "$id.words.json")

    /** Keeps per-word timestamps [words] atomically in `<id>.words.json`; removes the sidecar if [words] is empty. */
    fun saveWords(id: Long, words: List<SubtitleWord>): Boolean {
        val file = wordsFile(id)
        if (words.isEmpty()) {
            file.delete()
            return false
        }
        return runCatching {
            dir.mkdirs()
            val partial = File(dir, "${file.name}.part")
            partial.writeText(CaptionLooks.encodeWords(words))
            partial.renameTo(file).also { kept -> if (!kept) partial.delete() }
        }.getOrDefault(false)
    }

    /** Per-word timestamps kept for download [id], or empty when none are saved. Reads a file, so not on the main thread. */
    fun loadWords(id: Long): List<SubtitleWord> =
        runCatching { wordsFile(id).takeIf { it.isFile }?.readText()?.let(CaptionLooks::decodeWords) }.getOrNull().orEmpty()

    /** Whether download [id] has a saved `<id>.words.json` sidecar. */
    fun hasWords(id: Long): Boolean = wordsFile(id).isFile

    /** Raw JSON of `<id>.words.json` for download [id], or null when absent. */
    fun rawWords(id: Long): String? =
        wordsFile(id).takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }

    /** Atomically writes raw JSON [text] to `<id>.words.json`, or deletes it when [text] is null. */
    fun writeWordsRaw(id: Long, text: String?): Boolean {
        val file = wordsFile(id)
        if (text == null) {
            file.delete()
            return true
        }
        return runCatching {
            dir.mkdirs()
            val partial = File(dir, "${file.name}.part")
            partial.writeText(text)
            partial.renameTo(file).also { kept -> if (!kept) partial.delete() }
        }.getOrDefault(false)
    }

    /** The file of download [id]'s subtitles, by name ("12.en.srt"), and what it says; null when it has none. */
    fun raw(id: Long): Pair<String, String>? {
        val file = fileFor(id) ?: return null
        return runCatching { file.name to file.readText() }.getOrNull()
    }

    /**
     * Writes [text] as download [id]'s subtitles file [name] (one [raw] gave), whole to a file beside it first so a
     * crash never leaves half. Whether it was written.
     */
    fun write(id: Long, name: String, text: String): Boolean {
        if (!name.startsWith("$id.") || !name.endsWith(".srt") || '/' in name) return false
        return writeTextAtomically(File(dir, name), text)
    }

    /**
     * Download [id]'s subtitles replaced by [lines] in [language] ("en"): written whole first, then the file they
     * replace and the word timings, which were the old words', deleted. Whether they were written; nothing changes
     * when they could not be.
     */
    fun replace(id: Long, language: String, lines: List<SubtitleLine>): Boolean {
        if (lines.isEmpty() || Subtitles.fileLanguage(language) != language) return false
        val target = File(dir, "$id.$language.srt")
        if (!writeTextAtomically(target, Subtitles.toSrt(lines))) return false
        dir.listFiles { file -> file.name.startsWith("$id.") && file.name.endsWith(".srt") && file.name != target.name }
            ?.forEach { it.delete() }
        wordsFile(id).delete()
        return true
    }

    /** Whether download [id] has subtitles kept. */
    fun has(id: Long): Boolean = fileFor(id) != null

    /**
     * Download [id]'s subtitles deleted, so new ones can be made (a better model, or a service): with them go what was
     * made from their lines, the word timestamps, translations and highlights, which would no longer match. Its
     * chapters and clips, which are times in the video, stay. Whether anything was there to delete.
     */
    fun forgetSubtitles(id: Long): Boolean {
        val made = dir.listFiles { file ->
            file.name.startsWith("$id.") &&
                (
                    file.name.endsWith(".srt") ||
                        file.name == "$id.words.json" ||
                        file.name == "$id.translations.json" ||
                        file.name == "$id.highlights.json"
                    )
        }.orEmpty()
        made.forEach { it.delete() }
        return made.any { it.name.endsWith(".srt") }
    }

    /** A download deleted: its subtitles and chapters go with it. */
    fun forget(id: Long) {
        dir.listFiles { file -> file.name.startsWith("$id.") }?.forEach { it.delete() }
    }

    private fun fileFor(id: Long): File? =
        dir.listFiles { file -> file.name.startsWith("$id.") && file.name.endsWith(".srt") }?.firstOrNull()

    companion object {
        /** Far above any film's subtitles (a feature film's SRT is about 100 KB). */
        const val MAX_BYTES = 5L * 1024 * 1024

        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(SafeRedirectInterceptor())
            .build()

        /** Headers that carry a sign-in; Chaya for Windows leaves out the same ones (`subtitles.rs`). */
        private val CREDENTIAL_HEADERS = setOf("cookie", "authorization", "proxy-authorization")

        /**
         * The headers to send for subtitles at [subtitlesUrl], from those of the video's file at [fileUrl]: all of
         * them, but a cookie or an authorization only to the same origin (scheme, host and port), so a sign-in never
         * goes to another site, nor over plain HTTP when it was given over HTTPS.
         */
        fun headersFor(subtitlesUrl: String, fileUrl: String, headers: Map<String, String>): Map<String, String> {
            val subtitles = subtitlesUrl.toHttpUrlOrNull()
            val file = fileUrl.toHttpUrlOrNull()
            val sameOrigin = subtitles != null && file != null &&
                subtitles.scheme == file.scheme && subtitles.host == file.host && subtitles.port == file.port
            return if (sameOrigin) headers else headers.filterKeys { it.lowercase(Locale.ROOT) !in CREDENTIAL_HEADERS }
        }
    }
}

/**
 * Writes [text] (UTF-8) to `[target].part` beside [target], then renames it into place so a crash never leaves half a
 * file. Creates [target]'s parent directory if needed, deletes the `.part` file if renaming fails, and never throws.
 */
internal fun writeTextAtomically(target: File, text: String): Boolean = runCatching {
    target.parentFile?.mkdirs()
    val partial = File(target.parentFile, "${target.name}.part")
    partial.writeText(text)
    partial.renameTo(target).also { written -> if (!written) partial.delete() }
}.getOrDefault(false)
