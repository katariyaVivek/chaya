package com.chaya.app.platform

import com.chaya.app.download.DownloadNotification.formatFileSize
import com.chaya.app.download.Mp4Merger
import java.util.Locale

/** One thing a person can pick: a quality of the video, or just its audio. */
data class PlatformChoice(
    val label: String,
    /** Facts under the label, e.g. "MP4 · ≈ 48.0 MB" or "WebM · ≈ 95.0 MB". */
    val detail: String,
    /** Picture quality in pixels (the shorter side); null for audio only. */
    val quality: Int?,
    /** What gets downloaded: a complete video, a picture-only track, or an audio-only track. */
    val file: PlatformFormat,
    /** Sound to join to [file] when it has none of its own; null when [file] is already complete. */
    val audioToMerge: PlatformFormat?,
    val isAudioOnly: Boolean,
) {
    val needsMerge: Boolean get() = audioToMerge != null

    /**
     * Container extension of the saved file: a ready-made file or unsavable stream keeps its own, while
     * joined tracks or savable streams become M4A (audio only), MP4 for H.264/HEVC/AV1, or WebM for VP8/VP9.
     */
    val savedAs: String?
        get() = when {
            !needsMerge && !file.isSavableStream -> file.ext
            isAudioOnly -> "m4a"
            FormatSelector.pictureCopiesIntoMp4(file) -> "mp4"
            else -> "webm"
        }

    /** Total download size, when the sites said how big the pieces are. */
    val sizeBytes: Long?
        get() = file.sizeBytes?.let { it + (audioToMerge?.sizeBytes ?: 0L) }
}

/**
 * Turns what yt-dlp found into choices a person can read, best first, ending with "Audio only".
 * Ported from sancika's `qualityGroupsFromYtDlpInfo` and its format preferences, adjusted for a phone:
 * only what chaya can really save is offered.
 */
object FormatSelector {

    /** Prefers higher yt-dlp preference, then MP4 (plays everywhere), then SDR, then the higher bitrate. */
    private val byPreference = compareByDescending<PlatformFormat> { it.preference ?: 0 }
        .thenByDescending { it.ext.equals("mp4", ignoreCase = true) }
        .thenByDescending { it.isStandardRange }
        .thenByDescending { it.bitrateKbps ?: 0.0 }

    /** For picture-only tracks that will be joined to sound: yt-dlp preference, then MP4 container, then H.264, then SDR, then bitrate. */
    private val byMergeCompatibility = compareByDescending<PlatformFormat> { it.preference ?: 0 }
        .thenByDescending { it.ext.equals("mp4", ignoreCase = true) }
        .thenByDescending { it.videoCodec?.lowercase(Locale.ROOT)?.startsWith("avc") == true }
        .thenByDescending { it.isStandardRange }
        .thenByDescending { it.bitrateKbps ?: 0.0 }

    /**
     * Higher yt-dlp preference, then the original-language track (never a dub), then the plain track over the
     * loudness-compressed one, then AAC-compatible MP4/M4A sound (preferring M4A, which joins to MP4 without
     * re-encoding), then the higher bitrate.
     */
    private val byAudioPreference = compareByDescending<PlatformFormat> { it.preference ?: 0 }
        .thenByDescending { it.languagePreference ?: 0 }
        .thenByDescending { !it.isLoudnessCompressed }
        .thenByDescending { soundFitsMp4(it) }
        .thenByDescending { soundFitsMp4(it) && it.ext.equals("m4a", ignoreCase = true) }
        .thenByDescending { it.audioBitrateKbps ?: it.bitrateKbps ?: 0.0 }

    /**
     * Whether a picture track can be copied into an MP4 without re-encoding. VP8 and VP9 (and anything in a
     * WebM container) cannot: they are joined into WebM instead.
     */
    internal fun pictureCopiesIntoMp4(format: PlatformFormat): Boolean {
        val vp = format.videoCodec?.lowercase(Locale.ROOT)?.startsWith("vp") == true
        return !format.ext.equals("webm", ignoreCase = true) && !vp
    }

    /** A VP8 or VP9 picture, which a WebM container holds as it is. */
    internal fun pictureFitsWebm(format: PlatformFormat): Boolean {
        val codec = format.videoCodec?.lowercase(Locale.ROOT)
        return if (codec != null) {
            codec.startsWith("vp8") || codec.startsWith("vp9") || codec.startsWith("vp09")
        } else {
            format.ext.equals("webm", ignoreCase = true)
        }
    }

    /** Sound an MP4 container holds as it is: AAC in M4A or MP4 (falling back to container when codec is unknown). */
    internal fun soundFitsMp4(format: PlatformFormat): Boolean {
        val containerFits = format.ext.equals("m4a", ignoreCase = true) || format.ext.equals("mp4", ignoreCase = true)
        if (!containerFits) return false
        val codec = format.audioCodec?.takeIf { it.isNotBlank() }
        return if (codec != null) Mp4Merger.canJoinMp4Audio(codec) else true
    }

    /** Sound a WebM container holds as it is: Opus or Vorbis. */
    internal fun soundFitsWebm(format: PlatformFormat): Boolean {
        val codec = format.audioCodec?.lowercase(Locale.ROOT)
        return if (codec != null) {
            codec.startsWith("opus") || codec.startsWith("vorbis")
        } else {
            format.ext.equals("webm", ignoreCase = true)
        }
    }

    /** All-or-nothing form of [choices]: either every picture-only track can be joined to sound, or none can. */
    fun choices(media: PlatformMedia, canMerge: Boolean): List<PlatformChoice> =
        choices(media) { canMerge }

    /**
     * [canJoin] says whether the app can put a picture-only track together with a separate sound file into
     * one MP4 or WebM. Qualities that exist only as separate tracks it cannot join are left out rather than
     * offered and then failing.
     */
    fun choices(media: PlatformMedia, canJoin: (PlatformFormat) -> Boolean): List<PlatformChoice> {
        // Saving a live broadcast needs a different approach than saving a finished video.
        if (media.isLive) return emptyList()

        val playable = media.formats.filterNot { it.isUnplayable }
        val hasAnyAudio = playable.any { it.hasAudio }
        val audioOnly = playable.filter { it.isAudioOnly && it.isDirectFile }
        val audioStreams = playable.filter { it.isAudioOnly && it.isSavableStream }
        val bestAudio = audioOnly.sortedWith(byAudioPreference).firstOrNull()
            ?: audioStreams.sortedWith(byAudioPreference).firstOrNull()
        val mergeAudio = audioOnly.filter { soundFitsMp4(it) }
            .sortedWith(byAudioPreference).firstOrNull()
        val webmSound = audioOnly.filter { soundFitsWebm(it) }
            .sortedWith(byAudioPreference).firstOrNull()

        val choices = playable
            .filter { it.hasVideo && !it.isAudioOnly }
            .mapNotNull { format -> format.quality?.let { quality -> quality to format } }
            .groupBy({ (quality, _) -> quality }, { (_, format) -> format })
            .toSortedMap(reverseOrder())
            .mapNotNull { (quality, candidates) -> choiceFor(quality, candidates, mergeAudio, webmSound, hasAnyAudio, canJoin) }
            .toMutableList()

        if (choices.isEmpty()) {
            // A bare link to a video file or unsized stream has no picture size to name a quality by.
            // Prefer a complete direct file (or a silent direct video when the lookup has no sound at all),
            // then a savable stream with sound, keeping an unsavable stream with sound as a last resort.
            val unsizedFile = playable
                .filter {
                    val directVideo = it.isCompleteFile || (!hasAnyAudio && it.isDirectFile && it.hasVideo)
                    directVideo && it.quality == null && !it.isAudioOnly
                }
                .sortedWith(byPreference)
                .firstOrNull()
            val unsizedStream = if (unsizedFile == null) {
                val unsizedStreams = playable
                    .filter { !it.isDirectFile && it.hasAudio && it.quality == null && !it.isAudioOnly }
                unsizedStreams.filter { it.isSavableStream }.sortedWith(byPreference).firstOrNull()
                    ?: unsizedStreams.filter { !it.isSavableStream }.sortedWith(byPreference).firstOrNull()
            } else {
                null
            }
            (unsizedFile ?: unsizedStream)?.let { choices += unsizedVideoChoice(it) }
        }

        bestAudio?.let { choices += audioChoice(it) }
        return choices
    }

    /**
     * One choice per quality. A ready-made file wins (or a silent direct video when no format has sound); then,
     * when joining is possible, a joinable MP4 picture paired with M4A/MP4 sound; then a savable MP4-compatible
     * stream with sound; then a joinable WebM picture (VP8/VP9) paired with Opus or Vorbis WebM sound; an
     * unsavable DASH stream is the last resort.
     */
    private fun choiceFor(
        quality: Int,
        candidates: List<PlatformFormat>,
        mergeAudio: PlatformFormat?,
        webmSound: PlatformFormat?,
        hasAnyAudio: Boolean,
        canJoin: (PlatformFormat) -> Boolean,
    ): PlatformChoice? {
        val completeFile = candidates.filter { it.isCompleteFile }.sortedWith(byPreference).firstOrNull()
        val silentFile = if (!hasAnyAudio) {
            candidates.filter { it.isDirectFile && it.hasVideo && !it.isAudioOnly }.sortedWith(byPreference).firstOrNull()
        } else {
            null
        }
        val mp4Picture = candidates
            .filter {
                it.isDirectFile && it.audioCodec == "none" && it.ext.equals("mp4", ignoreCase = true) &&
                    pictureCopiesIntoMp4(it) && canJoin(it)
            }
            .sortedWith(byMergeCompatibility).firstOrNull()
        val streams = candidates.filter { !it.isDirectFile && pictureCopiesIntoMp4(it) }
        val completeStream = streams.filter { it.isSavableStream && it.hasAudio }.sortedWith(byPreference).firstOrNull()
        val otherStream = streams.filter { !it.isSavableStream && it.hasAudio }.sortedWith(byPreference).firstOrNull()
        val webmPicture = candidates
            .filter { it.isDirectFile && it.audioCodec == "none" && !pictureCopiesIntoMp4(it) && pictureFitsWebm(it) && canJoin(it) }
            .sortedWith(byPreference).firstOrNull()

        return when {
            completeFile != null -> videoChoice(quality, completeFile, null)
            silentFile != null -> videoChoice(quality, silentFile, null)
            mp4Picture != null && mergeAudio != null -> videoChoice(quality, mp4Picture, mergeAudio)
            completeStream != null -> videoChoice(quality, completeStream, null)
            webmPicture != null && webmSound != null -> videoChoice(quality, webmPicture, webmSound)
            otherStream != null -> videoChoice(quality, otherStream, null)
            else -> null
        }
    }

    private fun videoChoice(quality: Int, file: PlatformFormat, audio: PlatformFormat?): PlatformChoice {
        val fps = file.fps?.takeIf { it > 30 }?.toInt()
        val choice = PlatformChoice(
            label = "${quality}p" + (fps?.toString() ?: ""),
            detail = "",
            quality = quality,
            file = file,
            audioToMerge = audio,
            isAudioOnly = false,
        )
        return choice.copy(detail = detailOf(choice))
    }

    private fun unsizedVideoChoice(file: PlatformFormat): PlatformChoice {
        val choice = PlatformChoice(
            label = "Video",
            detail = "",
            quality = null,
            file = file,
            audioToMerge = null,
            isAudioOnly = false,
        )
        return choice.copy(detail = detailOf(choice))
    }

    private fun audioChoice(file: PlatformFormat): PlatformChoice {
        val choice = PlatformChoice(
            label = "Audio only",
            detail = "",
            quality = null,
            file = file,
            audioToMerge = null,
            isAudioOnly = true,
        )
        return choice.copy(detail = detailOf(choice))
    }

    private fun detailOf(choice: PlatformChoice): String {
        val container = choice.savedAs?.let { ext ->
            if (ext.equals("webm", ignoreCase = true)) "WebM" else ext.uppercase(Locale.ROOT)
        }
        return listOfNotNull(
            container,
            choice.sizeBytes?.takeIf { it > 0 }?.let { "≈ ${formatFileSize(it)}" },
        ).joinToString(" · ")
    }
}

/** The tallest picture picked first: past this, a size is rarely worth its file (as Chaya for Windows picks). */
private const val FIRST_PICK_AT_MOST = 1080

/**
 * The choice picked when a video is found (Stage): the best at most 1080p, in the order offered (best first); else the
 * first that is a picture at all; else the first. -1 with none.
 */
fun firstPick(choices: List<PlatformChoice>): Int {
    if (choices.isEmpty()) return -1
    val best = choices.withIndex()
        .filter { (_, choice) -> !choice.isAudioOnly && (choice.quality ?: Int.MAX_VALUE) <= FIRST_PICK_AT_MOST }
        .maxByOrNull { (_, choice) -> choice.quality ?: 0 }
    if (best != null) return best.index
    val picture = choices.indexOfFirst { !it.isAudioOnly }
    return if (picture >= 0) picture else 0
}
