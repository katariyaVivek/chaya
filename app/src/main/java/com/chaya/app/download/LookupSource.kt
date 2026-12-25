package com.chaya.app.download

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * What tells one file from another when a download is looked up again: the site's own id for the format, the file's
 * exact size, and (for YouTube's addresses) the time the encode was last changed. Each part is kept only when the
 * site really gave it: an id made up from the address, or an estimated size, says nothing about which file it is.
 */
data class TrackIdentity(
    /** yt-dlp's `format_id`; null when it gave none. */
    val formatId: String? = null,
    /** yt-dlp's `filesize`; null when it only had an estimate. */
    val exactSize: Long? = null,
    /** A googlevideo.com address's `lmt`; null for any other address. */
    val version: String? = null,
) {
    /**
     * Whether bytes saved under this identity may be carried on from a file with [fresh]'s: all three parts present
     * on both sides and equal. Anything less cannot show it is the same file, so it is not.
     */
    fun sameFileAs(fresh: TrackIdentity): Boolean =
        formatId != null && formatId == fresh.formatId &&
            exactSize != null && exactSize == fresh.exactSize &&
            version != null && version == fresh.version

    companion object {
        /** The `lmt` of a googlevideo.com [url], the encode's last-modified time; null for any other address. */
        fun versionOf(url: String): String? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            val host = parsed.host
            if (host != "googlevideo.com" && !host.endsWith(".googlevideo.com")) return null
            return parsed.queryParameter("lmt")?.takeIf { it.isNotBlank() }
        }
    }
}

/**
 * The link a download was looked up from, kept with it so the address can be looked up again once it expires.
 * A download saved from a page has none, and a refused address is final there.
 */
data class LookupSource(
    /** The link the person pasted or shared. */
    val url: String,
    /** Whether the lookup used the browser's sign-in; a refresh uses it only if the first did. */
    val usedSignIn: Boolean = false,
    /** The choice the person made ("720p", "Audio only", "item:1"), for finding it again when ids are missing. */
    val choice: String? = null,
    val picture: TrackIdentity = TrackIdentity(),
    /** The separate sound track's identity; null when the download has none. */
    val sound: TrackIdentity? = null,
)

/** One track of a fresh lookup: where to fetch it now and which file it is. */
data class FreshTrack(
    val url: String,
    val headers: Map<String, String>,
    val identity: TrackIdentity,
)

/** What a fresh lookup of a [LookupSource] found for the same choice. */
data class FreshTracks(val picture: FreshTrack, val sound: FreshTrack?)

/** Looks a download's link up again. [com.chaya.app.platform.LinkRelookup] is the real one; tests use a stand-in. */
fun interface Relookup {
    /**
     * The fresh addresses for [source]'s choice, or null when the lookup failed or the same choice is not there.
     * [wantSound] says the download joins a separate sound track.
     */
    suspend fun find(source: LookupSource, wantSound: Boolean): FreshTracks?

    /**
     * As [find], for a download that is an HLS or DASH stream: the fresh address is a stream's too, never a plain
     * file's, as [find]'s is never a stream's.
     */
    suspend fun findStream(source: LookupSource): FreshTracks? = find(source, wantSound = false)
}
