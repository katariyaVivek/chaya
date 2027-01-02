package com.chaya.app.ask

/** A video whose subtitles can be searched by [PassageIndex]. */
data class AskVideo(val id: Long, val title: String)

/**
 * One ranked spoken moment from a saved video: a 20 to 60 second passage window ([windowStartMs]..[windowEndMs]),
 * the specific answering sentence ([excerpt]) starting at [answerStartMs], and the playback entry point ([playAtMs])
 * just before that sentence.
 */
data class SpokenMoment(
    val rank: Int,
    val videoId: Long,
    val videoTitle: String,
    val language: String,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val answerStartMs: Long,
    val playAtMs: Long,
    val excerpt: String,
    val passageText: String,
    val score: Double,
)

/** One verified sentence in a grounded AI answer, guaranteed to carry at least one valid moment number. */
data class CitedSentence(
    val text: String,
    val citations: List<Int>,
)

/** A grounded AI answer whose every sentence has been verified against the displayed moment numbers. */
data class GroundedAnswer(
    val sentences: List<CitedSentence>,
)
