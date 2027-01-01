package com.chaya.app.speech

import android.content.Context
import android.content.SharedPreferences
import android.os.LocaleList
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.text.BreakIterator
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.roundToLong

/**
 * TinyASR (`src/main/cpp/chaya_tinyasr.c`): small, quick models that each hear a few languages, one of which the person
 * chooses, so a 34 MB model does for Hindi, Persian or Thai, which Parakeet doesn't know and Whisper Base mishears. It
 * goes quiet for stretches of speech that mixes two languages, so those are heard again ([SecondLook]). Its words come
 * with their times, which [SpeechLines] cuts into lines as it does whisper.cpp's. One at a time.
 */
object TinyAsr {
    /** How much is fed at a time: it can be stopped, and says how far it is, this often. */
    private const val STEP = Sound16k.RATE

    /** The first listen's part of the whole, in percent; the rest is for what is heard again. */
    private const val FIRST_LISTEN = 90

    /** Every language a model of TinyASR's here hears, as the subtitles are tagged. */
    val languages: List<String> by lazy { SpeechModel.entries.flatMap { it.languages } }

    private class Loaded(val folder: File, val handle: Long)

    private var loaded: Loaded? = null

    /** Whether TinyASR is in this build for this phone. */
    val available: Boolean by lazy { runCatching { System.loadLibrary("chaya_tinyasr") }.isSuccess }

    /** The engine that hears [language], or null when TinyASR has none for it. */
    fun engineFor(language: String): Engine.OnPhone? =
        SpeechModel.entries.firstOrNull { language in it.languages }?.let { Engine.OnPhone(it, language) }

    /**
     * The language to offer first: the one [last] chosen, else the first of the phone's own ([phone], most wanted
     * first) that TinyASR hears, else English.
     */
    fun firstLanguage(last: String?, phone: List<Locale>): String =
        last?.takeIf { it in languages } ?: phone.firstNotNullOfOrNull(::languageOf) ?: "en"

    private fun languageOf(locale: Locale): String? {
        // toLanguageTag, not getLanguage, which on a phone still says "iw" for Hebrew and "in" for Indonesian
        val tag = locale.toLanguageTag().split('-')
        val language = if (tag[0] == "nb") "no" else tag[0]
        val script = tag.getOrNull(1)?.takeIf { it.length == 4 }
            ?: "Hant".takeIf { language == "zh" && locale.country in setOf("TW", "HK", "MO") }
        return listOfNotNull(script?.let { "$language-$it" }, language).firstOrNull { it in languages }
    }

    /** What the model's file calls [language], where that isn't its tag. */
    private fun codeOf(language: String) = when (language) {
        "ku" -> "ku-Kurmanji"
        "ckb" -> "ku-Sorani"
        "nn" -> "no-Nynorsk"
        else -> language
    }

    /**
     * What was said in [samples] (16 kHz mono) in [language], heard with the model in [folder] on [threads] threads;
     * [heard] hears how far, in percent; [stopped] is asked every second of sound, and ends it with null. Null too when
     * the model would not load.
     */
    @Synchronized
    fun transcribe(
        folder: File,
        language: String,
        samples: FloatArray,
        threads: Int,
        heard: (Int) -> Unit,
        stopped: () -> Boolean = { false },
    ): Transcript? {
        if (!available) return null
        val models = models(folder, threads) ?: return null
        val first = listen(models, language, samples, stopped) { heard((it * FIRST_LISTEN).toInt()) } ?: return null
        val all = SecondLook.fill(first, samples, { heard(FIRST_LISTEN + (it * (100 - FIRST_LISTEN)).toInt()) }) { stretch ->
            listen(models, language, stretch, stopped) {}
        } ?: return null
        heard(100)
        return transcript(language, all)
    }

    /** One listen through [samples]; null when it was stopped or would not start. */
    private fun listen(models: Long, language: String, samples: FloatArray, stopped: () -> Boolean, far: (Float) -> Unit): List<Heard>? {
        val file = startNative(models, codeOf(language))
        if (file == 0L) return null
        try {
            val words = mutableListOf<Heard>()
            fun take() {
                while (true) words += parse(String(nextNative(file) ?: return, Charsets.UTF_8))
            }
            for (from in samples.indices step STEP) {
                if (stopped()) return null
                val count = minOf(STEP, samples.size - from)
                if (!pushNative(file, samples, from, count)) return null
                take()
                far((from + count) / samples.size.toFloat())
            }
            finishNative(file)
            take()
            return if (stopped()) null else words
        } finally {
            endNative(file)
        }
    }

    /**
     * The model in [folder], loaded once and kept while it is used. Its files come gzipped; they are unpacked beside
     * themselves for the library to read, a part at a time, and deleted once it has.
     */
    private fun models(folder: File, threads: Int): Long? {
        loaded?.takeIf { it.folder == folder }?.let { return it.handle }
        release()
        val packed = folder.listFiles { file -> file.name.endsWith(".gz") }.orEmpty()
        val model = packed.firstOrNull { it.name.endsWith(".tzf.gz") } ?: return null
        val voice = packed.firstOrNull { it.name.endsWith(".onnx.gz") } ?: return null
        val unpacked = mutableListOf<File>()
        try {
            val (modelFile, voiceFile) = listOf(model, voice).map { file ->
                File(folder, file.name.removeSuffix(".gz")).also { unpacked += it; unpack(file, it) }
            }
            val handle = loadNative(modelFile.path, voiceFile.path, threads)
            if (handle == 0L) return null
            loaded = Loaded(folder, handle)
            return handle
        } catch (_: IOException) {
            return null // no room to unpack it
        } finally {
            unpacked.forEach(File::delete)
        }
    }

    internal fun unpack(from: File, to: File) {
        GZIPInputStream(from.inputStream(), 64 * 1024).use { input -> to.outputStream().use { input.copyTo(it, 64 * 1024) } }
    }

    /** Lets the model go, giving its memory back, when making subtitles is done. */
    @Synchronized
    fun release() {
        loaded?.let { freeNative(it.handle) }
        loaded = null
    }

    /** A word as TinyASR says it: in seconds, [join]ed to the one before when no space is written between them. */
    data class Heard(val text: String, val start: Double, val end: Double, val join: Boolean = false)

    /** The words in a piece's JSON. */
    internal fun parse(json: String): List<Heard> = try {
        val words = JSONArray(json)
        (0 until words.length()).map { i ->
            val word = words.getJSONObject(i)
            Heard(word.getString("text"), word.getDouble("start"), word.getDouble("end"), word.optBoolean("join"))
        }
    } catch (_: JSONException) {
        emptyList()
    }

    /**
     * The words as [SpeechLines] takes them. Where a language is written without spaces (Chinese, Thai) each stands
     * alone, a space before the ones written with one; elsewhere a joined one belongs to the word before it.
     */
    internal fun transcript(language: String, heard: List<Heard>): Transcript {
        val unspaced = SpeechLines.isUnspaced(language.substringBefore('-'))
        val words = mutableListOf<Word>()
        for (h in heard.flatMap { inWords(language, it) }.map { it.copy(text = spelled(language, it.text)) }) {
            val start = (h.start * 1000).roundToLong()
            val end = maxOf(start, (h.end * 1000).roundToLong())
            val last = words.lastOrNull()
            when {
                h.text.isBlank() -> Unit
                unspaced -> words += Word(if (h.join || last == null) h.text else " ${h.text}", start, end, 1f)
                h.join && last != null -> words[words.lastIndex] = last.copy(text = last.text + h.text, end = maxOf(last.end, end))
                else -> words += Word(h.text, start, end, 1f)
            }
        }
        if (words.isEmpty()) return Transcript(language, emptyList())
        val text = words.joinToString(if (unspaced) "" else " ") { it.text }
        return Transcript(language, listOf(Segment(words.first().start, words.last().end, text, words)))
    }

    /**
     * Thai, Lao and Burmese come a phrase at a time, which cut by its length breaks inside a word: cut into its words
     * instead, by the phone's own dictionary, each as long as its share of the letters.
     */
    private fun inWords(language: String, heard: Heard): List<Heard> {
        if (language !in setOf("th", "lo", "my") || heard.text.length <= 1) return listOf(heard)
        val breaks = BreakIterator.getWordInstance(Locale.forLanguageTag(language)).apply { setText(heard.text) }
        val cuts = generateSequence(breaks.first()) { breaks.next().takeIf { it != BreakIterator.DONE } }.toList()
        fun at(cut: Int) = heard.start + (heard.end - heard.start) * cut / heard.text.length
        return cuts.zipWithNext { from, to ->
            Heard(heard.text.substring(from, to), at(from), at(to), join = if (from == 0) heard.join else true)
        }
    }

    /** Uzbek as it is written now: the model writes the letters once proposed for sh, ch, oʻ and gʻ. */
    private fun spelled(language: String, text: String): String =
        if (language != "uz") text else text.map { UZBEK[it] ?: it.toString() }.joinToString("")

    private val UZBEK = mapOf('ş' to "sh", 'Ş' to "Sh", 'ç' to "ch", 'Ç' to "Ch", 'ö' to "oʻ", 'Ö' to "Oʻ", 'ğ' to "gʻ", 'Ğ' to "Gʻ")

    @JvmStatic
    private external fun loadNative(model: String, voice: String, threads: Int): Long

    @JvmStatic
    private external fun freeNative(models: Long)

    @JvmStatic
    private external fun startNative(models: Long, language: String): Long

    @JvmStatic
    private external fun pushNative(file: Long, samples: FloatArray, from: Int, count: Int): Boolean

    @JvmStatic
    private external fun finishNative(file: Long)

    @JvmStatic
    private external fun nextNative(file: Long): ByteArray?

    @JvmStatic
    private external fun endNative(file: Long)
}

/** The language last chosen for TinyASR, remembered for the next video. */
class SpokenLanguage(private val prefs: SharedPreferences, private val phone: () -> List<Locale>) {
    /** The language to offer first. */
    fun first(): String = TinyAsr.firstLanguage(prefs.getString(KEY, null), phone())

    fun choose(language: String) = prefs.edit { putString(KEY, language) }

    companion object {
        private const val KEY = "spoken_language"

        fun from(context: Context) = SpokenLanguage(context.getSharedPreferences("chaya_prefs", Context.MODE_PRIVATE)) {
            val locales = LocaleList.getDefault()
            (0 until locales.size()).map(locales::get)
        }
    }
}

/**
 * The second look: TinyASR, listening to a long stretch of Hindi with English in it, says nothing for up to 17 seconds
 * of plain speech, and hears the same seconds well on their own. So every stretch with sound but no words is heard
 * again, in short windows, and the words found are put in their place. Plain Kotlin.
 */
internal object SecondLook {
    /** A stretch without words this long (s) is worth hearing again, where there is sound in it. */
    const val GAP = 2.5

    /** Quieter than this on the whole (root mean square), a stretch is taken to be silent. */
    const val SILENT = 0.01

    /** What is heard again at a time: cut at the quietest 0.2 s between these (samples). */
    const val SHORTEST = 4 * Sound16k.RATE
    const val LONGEST = 8 * Sound16k.RATE
    private const val QUIET_STEP = Sound16k.RATE / 5

    /** A word this close to a stretch's edge (s) may be the end of the word before it, or the start of the one after. */
    private const val CUT_START = 0.3
    private const val CUT_END = 0.1

    /** The stretches of [samples] with sound but none of [words], as ranges of samples. */
    fun gaps(words: List<TinyAsr.Heard>, samples: FloatArray): List<IntRange> {
        val edges = listOf(0.0) + words.flatMap { listOf(it.start, it.end) } + (samples.size.toDouble() / Sound16k.RATE)
        return edges.chunked(2).filter { (from, to) -> to - from >= GAP }.mapNotNull { (from, to) ->
            val range = (from * Sound16k.RATE).toInt() until minOf((to * Sound16k.RATE).toInt(), samples.size)
            range.takeIf { !it.isEmpty() && loudness(samples, it) >= SILENT }
        }
    }

    private fun loudness(samples: FloatArray, range: IntRange): Double {
        var sum = 0.0
        for (i in range) sum += samples[i] * samples[i]
        return kotlin.math.sqrt(sum / (range.last - range.first + 1))
    }

    /**
     * [words] with what [listen] finds (timed from the start of what it is given) in every stretch without any;
     * [far] hears how much of that is done, 0 to 1. Null once [listen] answers null: it was stopped.
     */
    fun fill(
        words: List<TinyAsr.Heard>,
        samples: FloatArray,
        far: (Float) -> Unit = {},
        listen: (FloatArray) -> List<TinyAsr.Heard>?,
    ): List<TinyAsr.Heard>? {
        val gaps = gaps(words, samples)
        val total = gaps.sumOf { it.last - it.first + 1L }
        var done = 0L
        val found = mutableListOf<TinyAsr.Heard>()
        for (gap in gaps) {
            val again = mutableListOf<TinyAsr.Heard>()
            for (window in windows(samples, gap)) {
                val offset = window.first.toDouble() / Sound16k.RATE
                val said = listen(samples.copyOfRange(window.first, window.last + 1)) ?: return null
                again += said.map { it.copy(start = it.start + offset, end = it.end + offset) }
                done += window.last - window.first + 1
                far(done / total.toFloat())
            }
            found += withoutEdges(again, words, gap)
        }
        return if (found.isEmpty()) words else (words + found).sortedBy { it.start }
    }

    /** [range] in windows of [SHORTEST] to [LONGEST], cut where it is quietest. */
    private fun windows(samples: FloatArray, range: IntRange): List<IntRange> {
        val windows = mutableListOf<IntRange>()
        var from = range.first
        while (range.last + 1 - from > LONGEST) {
            val cut = (from + SHORTEST until from + LONGEST step QUIET_STEP)
                .minBy { at -> loudness(samples, at until minOf(at + QUIET_STEP, range.last + 1)) } + QUIET_STEP / 2
            windows += from until cut
            from = cut
        }
        windows += from..range.last
        return windows
    }

    /** [again] without the words at its edges that are the neighbours in [words], heard a second time or cut in half. */
    private fun withoutEdges(again: List<TinyAsr.Heard>, words: List<TinyAsr.Heard>, gap: IntRange): List<TinyAsr.Heard> {
        val from = gap.first.toDouble() / Sound16k.RATE
        val to = (gap.last + 1.0) / Sound16k.RATE
        val before = words.lastOrNull { it.end <= from + 0.01 }
        val after = words.firstOrNull { it.start >= to - 0.01 }
        var kept = again
        if (before != null && kept.firstOrNull()?.let { it.start - from < CUT_START } == true) kept = kept.drop(1)
        if (before != null && kept.firstOrNull()?.let { bare(it) == bare(before) } == true) kept = kept.drop(1)
        if (after != null && kept.lastOrNull()?.let { bare(it) == bare(after) || to - it.end < CUT_END } == true) kept = kept.dropLast(1)
        return kept
    }

    private fun bare(word: TinyAsr.Heard) = SpeechLines.bare(word.text)
}
