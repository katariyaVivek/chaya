package com.chaya.app.speech

import java.io.File

/**
 * transcribe.cpp, built into the app (`src/main/cpp/chaya_transcribe.c`), listening on the phone's processor with Cohere
 * Transcribe or Parakeet. The sound is heard a window at a time, each cut at a quiet moment; a model is loaded once and
 * kept while it is used. Which language it heard neither says, so it is told from the words ([LanguageGuess]). One at a
 * time.
 */
object Transcriber {
    /** A window is no shorter and no longer than this (samples), cut at the quietest 0.2 s between. */
    const val SHORTEST = 20 * Sound16k.RATE
    const val LONGEST = 30 * Sound16k.RATE
    private const val QUIET_STEP = Sound16k.RATE / 5

    /** A window the model got stuck on is heard again in halves, down to this (samples). */
    private const val SMALLEST = 4 * Sound16k.RATE

    private class Loaded(val file: File, val handle: Long)

    private var loaded: Loaded? = null

    /**
     * Whether transcribe.cpp is in this build for this phone. Its build is the fast one where the phone's cores do
     * half-precision and dot products, else the baseline.
     */
    val available: Boolean by lazy {
        val cpu = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        val fast = CpuChoice.fastBuild(cpu, android.os.Build.SUPPORTED_ABIS.firstOrNull())
        (fast && runCatching { System.loadLibrary("chaya_transcribe_fp16") }.isSuccess) ||
            runCatching { System.loadLibrary("chaya_transcribe") }.isSuccess
    }

    /**
     * What was said in [samples] (16 kHz mono), heard with the model in [file] on [threads] threads, in [language], or
     * the one it detects when null; [heard] hears how far after every window; [stopped] is asked between windows, and ends it
     * with null, as [stop] does within one. Null too when the model would not load, or listening failed.
     */
    @Synchronized
    fun transcribe(
        file: File,
        samples: FloatArray,
        threads: Int,
        language: String?,
        heard: (Far) -> Unit,
        stopped: () -> Boolean = { false },
    ): Transcript? {
        if (!available) return null
        // A stop meant for the video before is not this one's; one meant for this one is also in [stopped]
        stopNative(false)
        if (stopped()) return null
        val model = model(file, threads) ?: return null
        return listen(samples, language, heard, stopped) { range ->
            hearNative(model, samples, range.first, range.last - range.first + 1, language)?.let { read(String(it, Charsets.UTF_8), language) }
        }
    }

    /** What the model heard in a window: its words, timed from the window's start (ms), or that it got [stuck]. */
    internal class Heard(val text: String, val words: List<Word>, val stuck: Boolean)

    /** [samples] heard by [hear], a window at a time, put together. Plain Kotlin, so it is tested without a model. */
    internal fun listen(
        samples: FloatArray,
        language: String?,
        heard: (Far) -> Unit,
        stopped: () -> Boolean,
        hear: (IntRange) -> Heard?,
    ): Transcript? {
        val segments = mutableListOf<Segment>()

        /** False when it was stopped or failed. */
        fun take(range: IntRange): Boolean {
            if (stopped()) return false
            val said = hear(range) ?: return false
            if (said.stuck) {
                val size = range.last - range.first + 1
                // Said one thing over and over until it ran out of room. Half the sound gets most of them through; what
                // is stuck even so can't be told from the repeats, and is left out.
                if (size < 2 * SMALLEST) return true
                val cut = quietest(samples, range.first + size / 4, range.last + 1 - size / 4)
                return take(range.first until cut) && take(cut..range.last)
            }
            if (said.words.isEmpty()) return true
            val offset = range.first * 1000L / Sound16k.RATE
            val end = (range.last + 1) * 1000L / Sound16k.RATE
            val words = said.words.map {
                val start = (it.start + offset).coerceIn(offset, end)
                it.copy(start = start, end = (it.end + offset).coerceIn(start, end))
            }
            segments += Segment(words.first().start, words.last().end, said.text, words)
            return true
        }

        val windows = windows(samples)
        windows.forEachIndexed { i, range ->
            if (!take(range)) return null
            heard(Far((i + 1) * 100 / windows.size, range.last + 1, Transcript.dropRepeats(segments)))
        }
        return Transcript(language ?: LanguageGuess.of(segments.joinToString(" ") { it.text }), Transcript.dropRepeats(segments))
    }

    /**
     * The bridge's answer, in lines: "ok" or "stuck", the whole text, then each word with its times. A word comes
     * without the space before it, so that is taken from the text, and the words put together as [Transcript] does.
     */
    internal fun read(answer: String, language: String?): Heard {
        val lines = answer.split('\n')
        val text = lines.getOrElse(1) { "" }.trim()
        val unspaced = SpeechLines.isUnspaced(language ?: LanguageGuess.of(text))
        val words = mutableListOf<Word>()
        var at = 0
        for (line in lines.drop(2)) {
            val parts = line.split('\t', limit = 3)
            val start = parts[0].toLongOrNull() ?: continue
            val end = parts.getOrNull(1)?.toLongOrNull() ?: continue
            val word = parts.getOrNull(2)?.trim().orEmpty()
            if (word.isEmpty()) continue
            val found = text.indexOf(word, at)
            val space = found <= 0 || text[found - 1] == ' '
            if (found >= 0) at = found + word.length
            Transcript.push(words, if (space) " $word" else word, start, end, 1f, unspaced)
        }
        return Heard(text, words, stuck = lines.first() == "stuck")
    }

    /** The model in [file], loaded once and kept while it is used. */
    private fun model(file: File, threads: Int): Long? {
        loaded?.takeIf { it.file == file }?.let { return it.handle }
        release()
        val handle = loadNative(file.path, threads)
        if (handle == 0L) return null
        loaded = Loaded(file, handle)
        return handle
    }

    /** Ends the listening under way; it answers null. */
    fun stop() {
        if (available) stopNative(true)
    }

    /** Lets the model go, giving its memory back, when making subtitles is done. */
    @Synchronized
    fun release() {
        loaded?.let { freeNative(it.handle) }
        loaded = null
    }

    /**
     * [samples] cut into windows (as ranges of indices) of [SHORTEST] to [LONGEST], each ending at the quietest 0.2 s
     * in that stretch, so a cut falls between words rather than through one.
     */
    fun windows(samples: FloatArray): List<IntRange> {
        val cuts = mutableListOf<IntRange>()
        var from = 0
        while (samples.size - from > LONGEST) {
            val cut = quietest(samples, from + SHORTEST, from + LONGEST)
            cuts += from until cut
            from = cut
        }
        if (from < samples.size) cuts += from until samples.size
        return cuts
    }

    /** The middle of the quietest 0.2 s of [samples] between [from] and [to]. */
    private fun quietest(samples: FloatArray, from: Int, to: Int): Int {
        var quietest = to
        var least = Double.MAX_VALUE
        var at = from
        while (at + QUIET_STEP <= to) {
            var sum = 0.0
            for (i in at until at + QUIET_STEP) sum += samples[i] * samples[i]
            if (sum < least) {
                least = sum
                quietest = at + QUIET_STEP / 2
            }
            at += QUIET_STEP / 2
        }
        return quietest
    }

    @JvmStatic
    private external fun loadNative(model: String, threads: Int): Long

    @JvmStatic
    private external fun freeNative(model: Long)

    @JvmStatic
    private external fun hearNative(model: Long, samples: FloatArray, from: Int, count: Int, language: String?): ByteArray?

    @JvmStatic
    private external fun stopNative(stop: Boolean)
}
