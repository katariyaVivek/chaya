package com.chaya.app.platform

import com.chaya.app.subtitles.Subtitles
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

internal data class ParsedHttpUrl(
    val trimmed: String,
    val httpUrl: HttpUrl,
) {
    val host: String
        get() = httpUrl.host.lowercase(Locale.ROOT)

    val segments: List<String>
        get() = httpUrl.encodedPathSegments.filter { it.isNotEmpty() }
}

internal fun parseHttpUrl(input: String): ParsedHttpUrl? {
    val trimmed = input.trim(Subtitles::isSpace)
    val httpUrl = trimmed.toHttpUrlOrNull() ?: return null
    return ParsedHttpUrl(trimmed, httpUrl)
}

/** The sites chaya can fetch a video from when given a link to it. */
enum class Platform(val displayName: String) {
    YOUTUBE("YouTube"),
    INSTAGRAM("Instagram"),
    TIKTOK("TikTok"),
    TWITTER("X"),
    PINTEREST("Pinterest"),
    OTHER("Other"),
}

/** [url] is the link as given; [id] identifies the video within [platform]. */
data class PlatformMatch(
    val platform: Platform,
    val id: String,
    val url: String,
    /** Normalized lowercase hostname (without leading `www.`) for [Platform.OTHER]. */
    val host: String? = null,
) {
    /** The site name shown in the UI: a known platform's brand name, or the normalized hostname for [Platform.OTHER]. */
    val siteName: String
        get() = if (platform == Platform.OTHER && !host.isNullOrBlank()) host else platform.displayName

    /**
     * What the lookup is finding, for "Finding the video…": an Instagram post or a tweet may hold only pictures,
     * so for those it is the post, and a Pinterest pin is a pin; a reel, a YouTube or a TikTok link is a video.
     */
    val lookingFor: String
        get() = when {
            platform == Platform.TWITTER -> "post"
            platform == Platform.PINTEREST -> "pin"
            platform == Platform.INSTAGRAM && id.substringBefore('/') == "p" -> "post"
            else -> "video"
        }
}

/** What kind of YouTube collection a [PlaylistMatch] points to. */
enum class PlaylistKind {
    PLAYLIST,
    CHANNEL,
    WATCH_PLAYLIST,
}

/** A YouTube playlist, channel, or watch link that also names a playlist (`list=`). */
data class PlaylistMatch(
    val platform: Platform,
    val kind: PlaylistKind,
    val id: String,
    val url: String,
    /** The single video's id when [kind] is [PlaylistKind.WATCH_PLAYLIST]; null otherwise. */
    val videoId: String? = null,
)

/**
 * Recognizes links to a single video on a supported site. Ported from sancika's matcher, so the two
 * apps agree on which links count. Profile pages, search pages and other sites return null.
 */
object PlatformMatcher {
    private val youtubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com")
    private val youtubeChannelPrefixes = setOf("channel", "c", "user")
    private val youtubeChannelTabs = setOf("videos", "shorts", "streams", "featured")
    private val tiktokHosts = setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com", "vm.tiktok.com", "vt.tiktok.com")
    private val instagramHosts = setOf("instagram.com", "www.instagram.com", "m.instagram.com")
    private val twitterHosts = setOf("twitter.com", "www.twitter.com", "mobile.twitter.com", "x.com", "www.x.com", "mobile.x.com", "t.co")

    /** pinterest.com, its country sites (pinterest.co.uk, de.pinterest.com...), and pin.it short links. */
    private val pinterestHost = Regex("""(?:[a-z0-9-]+\.)*pinterest\.(?:com|[a-z]{2}|co\.[a-z]{2}|com\.[a-z]{2})|pin\.it""")

    fun match(input: String): PlatformMatch? {
        val parsed = parseHttpUrl(input) ?: return null
        val host = parsed.host
        val url = parsed.trimmed

        return when {
            host in youtubeHosts || host.endsWith(".youtube.com") || host == "youtu.be" -> matchYouTube(parsed, host, url)
            host in tiktokHosts -> matchTikTok(parsed, host, url)
            host in instagramHosts -> matchInstagram(parsed, url)
            host in twitterHosts -> matchTwitter(parsed, host, url)
            pinterestHost.matches(host) -> matchPinterest(parsed, host, url)
            else -> null
        }
    }

    /**
     * Recognizes a link on the five fast-matched sites, or any other valid `http`/`https` URL as [Platform.OTHER]
     * carrying its normalized hostname. Non-media pages on the five known sites (such as channels, profiles, or
     * home pages) still return null.
     */
    fun matchAny(input: String): PlatformMatch? {
        match(input)?.let { return it }
        val parsed = parseHttpUrl(input) ?: return null
        val host = parsed.host
        if (host.isEmpty() || isKnownSiteHost(host)) return null
        return PlatformMatch(Platform.OTHER, id = parsed.trimmed, url = parsed.trimmed, host = normalizeHost(host))
    }

    /**
     * Recognizes a YouTube playlist (`/playlist?list=...`), channel (`/@handle`, `/channel/...`, `/c/...`, `/user/...`),
     * or watch link that also carries `list=`. Kept separate from [match] and [matchAny] so single-video matching
     * stays unchanged.
     */
    fun matchPlaylist(input: String): PlaylistMatch? {
        val parsed = parseHttpUrl(input) ?: return null
        val host = parsed.host
        val url = parsed.trimmed
        val parts = parsed.segments

        if (host == "youtu.be") {
            val videoId = parts.firstOrNull() ?: return null
            val listId = queryParam(parsed.httpUrl, "list") ?: return null
            return PlaylistMatch(Platform.YOUTUBE, PlaylistKind.WATCH_PLAYLIST, listId, url, videoId = videoId)
        }
        if (host !in youtubeHosts && !host.endsWith(".youtube.com")) return null

        val listId = queryParam(parsed.httpUrl, "list")
        if (parts.size == 1 && parts[0] == "playlist") {
            return listId?.let { PlaylistMatch(Platform.YOUTUBE, PlaylistKind.PLAYLIST, it, url) }
        }
        val videoId = queryParam(parsed.httpUrl, "v")
        if (videoId != null && listId != null) {
            return PlaylistMatch(Platform.YOUTUBE, PlaylistKind.WATCH_PLAYLIST, listId, url, videoId = videoId)
        }
        val first = parts.firstOrNull() ?: return null
        if (first.startsWith("@") && first.length > 1) {
            if (parts.size == 1 || (parts.size == 2 && parts[1] in youtubeChannelTabs)) {
                return PlaylistMatch(Platform.YOUTUBE, PlaylistKind.CHANNEL, first, url)
            }
            return null
        }
        if (parts.size >= 2 && first in youtubeChannelPrefixes) {
            if (parts.size == 2 || (parts.size == 3 && parts[2] in youtubeChannelTabs)) {
                return PlaylistMatch(Platform.YOUTUBE, PlaylistKind.CHANNEL, "$first/${parts[1]}", url)
            }
        }
        return null
    }

    /** Normalizes a hostname for display: lowercase, without a leading `www.`. */
    fun normalizeHost(host: String): String =
        host.lowercase(Locale.ROOT).removePrefix("www.")

    private fun isKnownSiteHost(host: String): Boolean =
        host in youtubeHosts ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be" ||
            host in tiktokHosts ||
            host in instagramHosts ||
            host in twitterHosts ||
            pinterestHost.matches(host)

    private fun matchYouTube(parsed: ParsedHttpUrl, host: String, url: String): PlatformMatch? {
        if (host == "youtu.be") {
            return parsed.segments.firstOrNull()?.let { PlatformMatch(Platform.YOUTUBE, it, url) }
        }
        queryParam(parsed.httpUrl, "v")?.let { return PlatformMatch(Platform.YOUTUBE, it, url) }
        val parts = parsed.segments
        if (parts.size >= 2 && parts[0] in setOf("shorts", "embed", "live")) {
            return PlatformMatch(Platform.YOUTUBE, parts[1], url)
        }
        return null
    }

    private fun matchTikTok(parsed: ParsedHttpUrl, host: String, url: String): PlatformMatch? {
        val parts = parsed.segments
        val videoIndex = parts.indexOf("video")
        if (videoIndex >= 0 && parts.getOrNull(videoIndex + 1) != null) {
            return PlatformMatch(Platform.TIKTOK, parts[videoIndex + 1], url)
        }
        if (parts.size >= 2 && parts[0] == "t") {
            return PlatformMatch(Platform.TIKTOK, parts[1], url)
        }
        if (host == "vm.tiktok.com" || host == "vt.tiktok.com") {
            return parts.firstOrNull()?.let { PlatformMatch(Platform.TIKTOK, it, url) }
        }
        return null
    }

    private fun matchInstagram(parsed: ParsedHttpUrl, url: String): PlatformMatch? {
        val parts = parsed.segments
        val shareKinds = setOf("p", "reel", "reels", "tv")
        if (parts.firstOrNull() == "share") {
            return when {
                parts.size == 2 && parts[1] !in shareKinds ->
                    PlatformMatch(Platform.INSTAGRAM, "share/${parts[1]}", url)
                parts.size >= 3 && parts[1] in shareKinds ->
                    PlatformMatch(Platform.INSTAGRAM, "${parts[1]}/${parts[2]}", url)
                else -> null
            }
        }
        if (parts.size >= 2 && parts[0] in setOf("p", "reel", "reels", "tv", "stories")) {
            return PlatformMatch(Platform.INSTAGRAM, parts.take(3).joinToString("/"), url)
        }
        if (parts.size >= 3 && parts[1] in shareKinds) {
            return PlatformMatch(Platform.INSTAGRAM, "${parts[1]}/${parts[2]}", url)
        }
        return null
    }

    private fun matchTwitter(parsed: ParsedHttpUrl, host: String, url: String): PlatformMatch? {
        if (host == "t.co") {
            return parsed.segments.firstOrNull()?.let { PlatformMatch(Platform.TWITTER, it, url) }
        }
        val parts = parsed.segments
        val statusIndex = parts.indexOf("status")
        if (statusIndex >= 0 && parts.getOrNull(statusIndex + 1) != null) {
            return PlatformMatch(Platform.TWITTER, parts[statusIndex + 1], url)
        }
        return null
    }

    private fun matchPinterest(parsed: ParsedHttpUrl, host: String, url: String): PlatformMatch? {
        val parts = parsed.segments
        if (host == "pin.it") {
            return parts.firstOrNull()?.let { PlatformMatch(Platform.PINTEREST, it, url) }
        }
        // "/pin/123/", or "/pin/some-title--123/" as newer links have it.
        if (parts.size >= 2 && parts[0] == "pin") {
            return PlatformMatch(Platform.PINTEREST, parts[1].substringAfterLast("--"), url)
        }
        return null
    }

    private fun queryParam(url: HttpUrl, name: String): String? =
        url.encodedQuery?.split('&')
            ?.map { it.substringBefore('=') to it.substringAfter('=', "") }
            ?.firstOrNull { (key, value) -> key == name && value.isNotEmpty() }
            ?.second
}
