package com.chaya.app.platform

import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.Chapters
import com.chaya.app.subtitles.ListedChapter
import com.chaya.app.subtitles.Subtitles
import com.chaya.app.subtitles.SubtitleTrack
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/** One file or stream yt-dlp found for a video: a quality, audio only, or a ready-made combination. */
data class PlatformFormat(
    val id: String,
    val url: String,
    val ext: String?,
    val protocol: String?,
    val width: Int?,
    val height: Int?,
    val fps: Double?,
    val videoCodec: String?,
    val audioCodec: String?,
    /** Average bitrate in kilobits per second, when yt-dlp knows it. */
    val bitrateKbps: Double?,
    val audioBitrateKbps: Double?,
    val sizeBytes: Long?,
    val note: String?,
    val language: String?,
    /** Headers the file's server expects (referer, user agent...), applied when downloading. */
    val headers: Map<String, String>,
    /** yt-dlp's rank for an audio track's language: 10 original, 5 the site's default, -1 other dubs, -10 descriptive. */
    val languagePreference: Int? = null,
    /** yt-dlp's rank for the format itself: negative for unplayable (-100), damaged (-10), or watermarked (-2) copies. */
    val preference: Int? = null,
    /** "SDR", "HDR10", "HLG" and so on; null when unknown. */
    val dynamicRange: String? = null,
    /** yt-dlp's own `format_id`; null when it gave none ([id] is then made up from the address, and is no identity). */
    val formatId: String? = null,
    /** yt-dlp's exact `filesize`; null when it had only an estimate (`filesize_approx`), which is no identity. */
    val exactSize: Long? = null,
    /** A DASH format's pieces in order (its initialization section first), as yt-dlp found them in the manifest; empty for anything else. */
    val fragments: List<String> = emptyList(),
) {
    // yt-dlp writes "none" for a missing track. Anything else, including unknown, counts as present:
    // simple extractors often leave the codecs out of a file that has both.
    val hasVideo: Boolean get() = videoCodec != "none"
    val hasAudio: Boolean get() = audioCodec != "none"

    /** No picture, and sound that is present or at least not ruled out (a bare audio link often leaves the codec out). */
    val isAudioOnly: Boolean
        get() = audioCodec != "none" && (videoCodec == "none" || (videoCodec == null && !audioCodec.isNullOrEmpty()))

    /** A plain file at one address, as opposed to an HLS or DASH manifest of many pieces. */
    val isDirectFile: Boolean
        get() {
            val proto = protocol?.lowercase(Locale.ROOT).orEmpty()
            val address = url.lowercase(Locale.ROOT)
            if ("m3u8" in proto || "dash" in proto || "m3u" in proto) return false
            return ".m3u8" !in address && ".mpd" !in address
        }

    /** An HLS stream: a playlist of pieces. */
    val isHls: Boolean
        get() {
            val proto = protocol?.lowercase(Locale.ROOT).orEmpty()
            return "m3u" in proto || ("dash" !in proto && ".m3u8" in url.lowercase(Locale.ROOT))
        }

    /** A stream the app can save: HLS, whose playlist lists its pieces, or DASH, whose pieces yt-dlp listed. */
    val isSavableStream: Boolean get() = !isDirectFile && (isHls || fragments.isNotEmpty())

    /** A single file with both picture and sound. */
    val isCompleteFile: Boolean get() = isDirectFile && hasVideo && hasAudio

    /** YouTube's "DRC" tracks are the same sound with its loudness range squeezed; the plain track is preferred. */
    val isLoudnessCompressed: Boolean
        get() = note?.contains("DRC", ignoreCase = true) == true || id.endsWith("-drc", ignoreCase = true)

    /** HDR pictures look washed out on screens and players that cannot show HDR, so SDR is preferred. */
    val isStandardRange: Boolean get() = dynamicRange == null || dynamicRange.equals("SDR", ignoreCase = true)

    /** Formats yt-dlp flags as unplayable (such as TikTok's `bytevc2` tracks), which players cannot open. */
    val isUnplayable: Boolean
        get() {
            val codec = videoCodec?.lowercase(Locale.ROOT)
            if (codec == "bytevc2" || codec?.startsWith("bytevc2.") == true) return true
            return note?.lowercase(Locale.ROOT)?.contains("unplayable") == true
        }

    /**
     * The side of the picture people name a quality by: 1920x1080 and 1080x1920 are both "1080p".
     * Falls back to the height when the width is unknown.
     */
    val quality: Int?
        get() = when {
            width != null && height != null && width > 0 && height > 0 -> minOf(width, height)
            height != null && height > 0 -> height
            else -> null
        }
}

/** What one file of a post is, and what it is called on the sheet. */
enum class ItemKind(val noun: String) {
    PICTURE("picture"),
    VIDEO("video"),
    /** Only from an ordinary page read for what it has, such as an album's. */
    SOUND("sound"),
}

/** One picture, video or sound in a post: an Instagram carousel, a tweet with several photos, a page's files. */
data class PostItem(
    val url: String,
    val kind: ItemKind,
    /** "jpg", "webp", "mp4"... as the site serves it. */
    val ext: String,
    val width: Int?,
    val height: Int?,
    /** Headers the file's server expects, applied when downloading. */
    val headers: Map<String, String> = emptyMap(),
) {
    val mimeType: String
        get() = when (ext.lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            else -> if (kind == ItemKind.PICTURE) "image/jpeg" else mimeTypeFor(ext.lowercase(Locale.ROOT), kind == ItemKind.SOUND)
        }
}

/**
 * Everything the app needs to know about a link: what it is and what it can be saved as. A post with pictures
 * has [items], every file in it, and no [formats].
 */
data class PlatformMedia(
    val id: String?,
    val title: String,
    val author: String?,
    val durationSeconds: Double?,
    val thumbnailUrl: String?,
    val pageUrl: String?,
    val extractor: String?,
    val isLive: Boolean,
    val formats: List<PlatformFormat>,
    val items: List<PostItem> = emptyList(),
    /** The language spoken, when the site says ("en"). */
    val language: String? = null,
    /** The subtitles the site has for the video, in kinds Chaya reads (`chaya_engine.extract._subtitle_tracks`). */
    val subtitles: List<SubtitleTrack> = emptyList(),
    /** The video's chapters, put right ([Chapters.read]); none when the site lists fewer than two. */
    val chapters: List<Chapter> = emptyList(),
) {
    companion object {
        /**
         * Reads the JSON `chaya_engine.extract` returns.
         * @throws PlatformException when the engine reported an error or the text is not what it promised.
         */
        fun parse(json: String): PlatformMedia {
            val root = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw PlatformException(PlatformException.Kind.ENGINE, "Unreadable engine output: ${e.message}")
            }

            root.optJSONObject("error")?.let { error ->
                throw PlatformException(
                    PlatformException.Kind.fromEngine(error.str("kind")),
                    error.str("detail"),
                )
            }

            val media = root.optJSONObject("media")
                ?: throw PlatformException(PlatformException.Kind.ENGINE, "The engine returned neither media nor an error.")

            val formats = media.optJSONArray("formats")?.let { array ->
                (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let { parseFormat(it) } }
            }.orEmpty()

            return PlatformMedia(
                id = media.str("id"),
                title = media.str("title") ?: "Untitled",
                author = media.str("uploader") ?: media.str("channel"),
                durationSeconds = media.dbl("duration")?.takeIf { it > 0 },
                thumbnailUrl = media.str("thumbnail"),
                pageUrl = media.str("webpage_url"),
                extractor = media.str("extractor_key"),
                isLive = (media.opt("is_live") as? Boolean ?: false) ||
                    media.str("live_status")?.let {
                        it.equals("is_live", ignoreCase = true) || it.equals("is_upcoming", ignoreCase = true)
                    } == true,
                formats = formats,
                items = media.optJSONArray("items")?.let { array ->
                    (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let { parseItem(it) } }
                }.orEmpty(),
                language = media.str("language"),
                subtitles = media.optJSONArray("subtitles")?.let { array ->
                    (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let { parseTrack(it) } }
                }.orEmpty(),
                chapters = Chapters.read(
                    media.optJSONArray("chapters")?.let { array ->
                        (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let { parseChapter(it) } }
                    }.orEmpty(),
                    media.dbl("duration"),
                ),
            )
        }

        private fun parseChapter(chapter: JSONObject) = ListedChapter(
            start = chapter.dbl("start"),
            end = chapter.dbl("end"),
            title = chapter.str("title"),
        )

        private fun parseTrack(track: JSONObject): SubtitleTrack? = SubtitleTrack(
            language = track.str("language") ?: return null,
            url = track.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null,
            automatic = track.opt("automatic") as? Boolean ?: false,
        )

        private fun parseItem(item: JSONObject): PostItem? {
            val url = item.str("url") ?: return null
            return PostItem(
                url = url,
                kind = when (item.str("kind")) {
                    "video" -> ItemKind.VIDEO
                    "audio" -> ItemKind.SOUND
                    else -> ItemKind.PICTURE
                },
                ext = item.str("ext") ?: "jpg",
                width = item.int("width"),
                height = item.int("height"),
                headers = headersOf(item),
            )
        }

        private fun headersOf(json: JSONObject): Map<String, String> =
            json.optJSONObject("http_headers")?.let { h ->
                h.keys().asSequence().mapNotNull { key ->
                    (h.opt(key) as? String)?.let(Subtitles::trimSpaces)?.takeIf { it.isNotEmpty() }?.let { key to it }
                }.toMap()
            }.orEmpty()

        private fun parseFormat(f: JSONObject): PlatformFormat? {
            val url = f.str("url") ?: return null
            val formatId = f.str("format_id")
            val headers = headersOf(f)
            return PlatformFormat(
                id = formatId ?: url.hashCode().toString(),
                url = url,
                ext = f.str("ext"),
                protocol = f.str("protocol"),
                width = f.int("width"),
                height = f.int("height"),
                fps = f.dbl("fps"),
                videoCodec = f.str("vcodec"),
                audioCodec = f.str("acodec"),
                bitrateKbps = f.dbl("tbr"),
                audioBitrateKbps = f.dbl("abr"),
                sizeBytes = f.sizeBytes("filesize") ?: f.sizeBytes("filesize_approx"),
                note = f.str("format_note"),
                language = f.str("language"),
                headers = headers,
                languagePreference = f.int("language_preference"),
                preference = f.int("preference"),
                dynamicRange = f.str("dynamic_range"),
                formatId = formatId,
                exactSize = f.exactSize("filesize"),
                fragments = f.optJSONArray("fragments")?.let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        (array.opt(index) as? String)?.let(Subtitles::trimSpaces)?.takeIf { it.isNotEmpty() }
                    }
                }.orEmpty(),
            )
        }

        private const val MAX_SAFE_SIZE_BOUND = 9_223_372_036_854_775_808.0

        // Strict JSON reads matching desktop/core/src/media.rs: no org.json type coercion, Unicode White_Space trim.
        private fun JSONObject.str(key: String): String? {
            val raw = opt(key)
            val text = (raw as? String)?.let(Subtitles::trimSpaces) ?: (raw as? Number)?.toString()
            return text?.takeIf { it.isNotEmpty() }
        }

        private fun JSONObject.dbl(key: String): Double? =
            (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }

        private fun JSONObject.int(key: String): Int? = dbl(key)?.toInt()

        private fun JSONObject.sizeBytes(key: String): Long? {
            val raw = opt(key) as? Number ?: return null
            // Whole numbers are read as they are: a Double cannot hold every Long.
            if (raw is Long || raw is Int) return raw.toLong().takeIf { it >= 0L }
            return raw.toDouble().takeIf { it.isFinite() && it >= 0.0 && it < MAX_SAFE_SIZE_BOUND }?.toLong()
        }

        /** [sizeBytes], but only when the number is whole: a fraction is an estimate, not an identity. */
        private fun JSONObject.exactSize(key: String): Long? =
            sizeBytes(key)?.takeIf { (opt(key) as? Number)?.toDouble()?.rem(1.0) == 0.0 }
    }
}

/** Why a link could not be turned into something to download. [message] is fit to show to a person. */
class PlatformException(val kind: Kind, val detail: String? = null) : Exception(kind.message) {

    enum class Kind(val message: String) {
        BOT_CHECK("YouTube wants to check that you're not a bot. Signing in to YouTube in this browser can help."),
        PRIVATE("This video is private."),
        NEEDS_LOGIN("This needs a signed-in account. Sign in to the site in this browser, then try again."),
        GEO("This video isn't available in your country."),
        UNSUPPORTED("This link isn't supported."),
        NOTHING_HERE("Nothing to save was found in this page. Open it and play the video: Chaya looks again as it plays."),
        UNAVAILABLE("This video is unavailable or has been removed."),
        LIVE("This is a live broadcast. Live videos can't be saved yet."),
        NO_FORMAT("Chaya can't save any of this video's formats yet."),
        RATE_LIMITED("The site is limiting requests right now. Wait a moment and try again."),
        NETWORK("Couldn't reach the site. Check your connection and try again."),
        ENGINE("The video finder couldn't start. Try again in a moment."),
        UNKNOWN("Couldn't find a video to download at this link."),
        ;

        companion object {
            /** Maps the engine's lowercase kind names; anything unrecognized is [UNKNOWN]. */
            fun fromEngine(name: String?): Kind =
                entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: UNKNOWN
        }
    }
}
