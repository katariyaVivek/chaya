package com.chaya.app.download

import com.chaya.app.model.DetectedMedia
import com.chaya.app.subtitles.Chapter
import com.chaya.app.subtitles.SubtitlePipeline
import com.chaya.app.subtitles.SubtitleSource
import java.io.IOException

/**
 * The quality ceiling chosen once for a batch of deferred videos (such as a playlist or channel).
 * Stored in Room as [dbKey] so a queued or paused video remembers what the person asked for across restarts.
 */
enum class QualityCap(
    val dbKey: String,
    val label: String,
    val maxHeight: Int?,
    val audioOnly: Boolean = false,
) {
    BEST("best", "Best", maxHeight = null),
    UP_TO_1080P("1080p", "Up to 1080p", maxHeight = 1080),
    UP_TO_720P("720p", "Up to 720p", maxHeight = 720),
    AUDIO_ONLY("audio", "Audio only", maxHeight = null, audioOnly = true);

    companion object {
        fun fromDb(raw: String?): QualityCap? = entries.firstOrNull { it.dbKey == raw }
    }
}

/** One video chosen from a playlist or channel, queued before its media address is looked up. */
data class DeferredDownloadRequest(
    val url: String,
    val title: String,
    val thumbnailUrl: String? = null,
    val quality: QualityCap,
    val subtitlePipeline: SubtitlePipeline? = null,
)

/** What a deferred lookup found for one video: either a plain file/merge request or a streaming manifest. */
sealed interface DeferredResolution {
    data class File(val request: DownloadRequest) : DeferredResolution

    data class Stream(
        val media: DetectedMedia,
        val subtitles: SubtitleSource? = null,
        val chapters: List<Chapter> = emptyList(),
        val lookup: LookupSource? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
        val subtitlePipeline: SubtitlePipeline? = null,
    ) : DeferredResolution
}

/**
 * Looks up a single deferred video's watch address when its turn in the queue comes.
 * Runs signed out (no cookies). Throws [DeferredLookupException] on a per-video failure.
 */
fun interface DeferredResolver {
    suspend fun resolve(
        url: String,
        quality: QualityCap,
        subtitlePipeline: SubtitlePipeline?,
    ): DeferredResolution
}

/** A deferred video's lookup failed with a plain message for its own card; other videos keep going. */
class DeferredLookupException(
    message: String,
    val retryable: Boolean = true,
    /** The site could not be reached. If the phone is offline the video waits for the connection instead of failing. */
    val unreachable: Boolean = false,
    cause: Throwable? = null,
) : IOException(message, cause)
