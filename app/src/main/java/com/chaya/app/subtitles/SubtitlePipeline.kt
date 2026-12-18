package com.chaya.app.subtitles

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale

/** Stage of a download's post-download subtitle pipeline. Persisted by name in Room (v9+). */
enum class SubtitlePipelineStage {
    /** Waiting for the download to finish, or queued to inspect subtitles. */
    PENDING,

    /** Generating source subtitles via SpeechJobs. */
    TRANSCRIBING,

    /** Translating subtitles via TranslationJobs. */
    TRANSLATING,

    /** All requested subtitle steps completed (or were already satisfied). */
    DONE,

    /** A subtitle step failed; [SubtitlePipeline.error] holds the reason. */
    FAILED,

    /** Stopped by the user; will not auto-resume on restart unless retried. */
    STOPPED,
    ;

    val isInFlight: Boolean
        get() = this == PENDING || this == TRANSCRIBING || this == TRANSLATING

    companion object {
        fun fromDb(raw: String?): SubtitlePipelineStage? =
            raw?.let { name -> entries.firstOrNull { it.name == name } }
    }
}

/**
 * Per-item post-download subtitle plan chosen at paste time and persisted with the download.
 *
 * When [makeSubtitles] is true or [targetLanguage] is non-null, [SubtitlePipelineCoordinator]
 * advances the item through transcription (skipped when source subtitles already exist) and
 * translation (skipped when source subtitles are already in [targetLanguage]) once the download
 * completes.
 */
data class SubtitlePipeline(
    val makeSubtitles: Boolean = false,
    val targetLanguage: String? = null,
    val stage: SubtitlePipelineStage = SubtitlePipelineStage.PENDING,
    val error: String? = null,
) {
    /** True when at least one post-download subtitle step was requested. */
    val hasWork: Boolean get() = makeSubtitles || !targetLanguage.isNullOrBlank()

    /** True while the pipeline is still pending or actively running a stage. */
    val isInFlight: Boolean get() = hasWork && stage.isInFlight

    companion object {
        /** Builds a new pending pipeline, or null when neither transcription nor translation is requested. */
        fun requested(makeSubtitles: Boolean, targetLanguage: String?): SubtitlePipeline? {
            val normalized = targetLanguage?.trim()?.takeIf { it.isNotEmpty() }
            if (!makeSubtitles && normalized == null) return null
            return SubtitlePipeline(
                makeSubtitles = makeSubtitles,
                targetLanguage = normalized,
                stage = SubtitlePipelineStage.PENDING,
                error = null,
            )
        }
    }
}

/** Human-readable language name for a BCP-47 tag (e.g. "en" -> "English"). */
fun pipelineLanguageName(tag: String, displayLocale: Locale = Locale.getDefault()): String {
    val name = Locale.forLanguageTag(tag).getDisplayName(displayLocale)
    if (name.isBlank()) return tag
    return name.replaceFirstChar { ch ->
        if (ch.isLowerCase()) ch.titlecase(displayLocale) else ch.toString()
    }
}

/**
 * One-line pipeline summary shown under the Save button when any subtitle step is selected,
 * e.g. "Download · Transcribe · Translate into English", or null when neither is selected.
 */
fun pipelineCaption(
    makeSubtitles: Boolean,
    targetLanguage: String?,
    languageName: (String) -> String = ::pipelineLanguageName,
): String? {
    val target = targetLanguage?.trim()?.takeIf { it.isNotEmpty() }
    if (!makeSubtitles && target == null) return null
    val steps = buildList {
        add("Download")
        if (makeSubtitles) add("Transcribe")
        if (target != null) add("Translate into ${languageName(target)}")
    }
    return steps.joinToString(" · ")
}

/**
 * Remembers the user's last-chosen paste-time translation target language and recent languages
 * across pasted links.
 */
class SubtitlePipelinePreferences(private val prefs: SharedPreferences) {

    /** Last chosen target language tag ("en", "es", …), or null for Off. */
    var lastTargetLanguage: String?
        get() = prefs.getString(KEY_LAST_TARGET, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            prefs.edit {
                if (normalized == null) remove(KEY_LAST_TARGET) else putString(KEY_LAST_TARGET, normalized)
            }
        }

    /** Recently used target language tags, most recent first. */
    val recentLanguages: List<String>
        get() = prefs.getString(KEY_RECENT_TARGETS, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** Records a chosen target language (or null for Off) when the user saves a link. */
    fun recordTargetLanguage(tag: String?) {
        val normalized = tag?.trim()?.takeIf { it.isNotEmpty() }
        lastTargetLanguage = normalized
        if (normalized != null) {
            val updated = (listOf(normalized) + recentLanguages).distinct().take(MAX_RECENT)
            prefs.edit { putString(KEY_RECENT_TARGETS, updated.joinToString(",")) }
        }
    }

    /**
     * Compact list of quick-pick language tags for the paste-time sheet:
     * currently selected language (if any), device language, recent languages, then common fallbacks.
     */
    fun quickLanguages(
        selected: String? = lastTargetLanguage,
        phone: Locale = Locale.getDefault(),
        maxCount: Int = 3,
    ): List<String> {
        val device = phone.language.takeIf { it.isNotBlank() }
        val candidates = buildList {
            selected?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            device?.let(::add)
            addAll(recentLanguages)
            addAll(FALLBACK_LANGUAGES)
        }
        return candidates.distinct().take(maxCount)
    }

    companion object {
        private const val FILE = "chaya_subtitle_pipeline"
        private const val KEY_LAST_TARGET = "last_target_language"
        private const val KEY_RECENT_TARGETS = "recent_target_languages"
        private const val MAX_RECENT = 6
        private val FALLBACK_LANGUAGES = listOf("en", "es", "ja", "fr", "de", "hi")

        fun from(context: Context): SubtitlePipelinePreferences =
            SubtitlePipelinePreferences(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))
    }
}
