package com.chaya.app.speech

import com.chaya.app.ai.AiError
import com.chaya.app.ai.AiResult
import com.chaya.app.ai.Endpoint
import com.chaya.app.ai.failure
import com.chaya.app.subtitles.Subtitles
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** How a [CloudSpeech] service is asked to listen. */
enum class Wire {
    /** OpenAI's `/audio/transcriptions`, which Groq and many others speak: a WAV file up, `verbose_json` back. */
    WHISPER,

    /** Google's Interactions API (`/interactions`), for Gemini Transcribe: the WAV in the request, each word's time back. */
    GEMINI,
}

/**
 * A service that writes subtitles from the sound, with the person's own key (Settings › AI model): a large Whisper or
 * Gemini Transcribe, far more accurate than a phone can run and done in seconds, for cents an hour; or a service the
 * person names ([OwnSpeech]). The sound is sent to it, so this is only ever chosen by the person, never by default.
 */
enum class CloudSpeech(
    /** The AI model service whose key it uses ([com.chaya.app.ai.AiService]), or [OwnSpeech.ID]. */
    val service: String,
    val label: String,
    val model: String,
    /** Its price, as the card says it. */
    val price: String,
    val wire: Wire = Wire.WHISPER,
) {
    GROQ("groq", "Groq", "whisper-large-v3", "about 11¢ an hour of video"),
    // The only OpenAI model that gives each word's time; OpenAI says it ends in February 2027.
    OPENAI("openai", "OpenAI", "whisper-1", "about 36¢ an hour of video"),
    // Google's blended estimate is $0.0032 a minute; its free tier is free, and Google may learn from what is sent there.
    GEMINI(
        "gemini",
        "Gemini",
        "gemini-transcribe-1",
        "about 19¢ an hour of video, or free on Google's free tier, where Google may use it to improve its products",
        Wire.GEMINI,
    ),

    /** The person's own: its address, model and key are theirs ([OwnSpeech]), and so is its price. */
    OWN(OwnSpeech.ID, "Your service", "", ""),
}

/**
 * The person's own subtitle service (Settings › AI model › *Subtitles from another service*): any address that answers
 * OpenAI's `/audio/transcriptions`, such as a Whisper server on their PC or a host of their choosing, and the model to
 * ask for. Its key, if it takes one, is kept by [com.chaya.app.ai.AiKeys] under [ID].
 */
data class OwnSpeech(
    /** Where it answers, ending before `/audio/transcriptions`. */
    val address: String? = null,
    val model: String? = null,
) {
    /** An address and a model: it can be offered. */
    val ready: Boolean get() = !address.isNullOrBlank() && !model.isNullOrBlank()

    /** Its host, which names it where the sound is sent ("api.example.com", "192.168.1.10"). */
    val host: String? get() = address?.trim()?.toHttpUrlOrNull()?.host

    fun toJson(): String = JSONObject().apply {
        address?.let { put("address", it) }
        model?.let { put("model", it) }
    }.toString()

    companion object {
        /** Its key's name among the AI model's keys; no [com.chaya.app.ai.AiService] has it. */
        const val ID = "speech"

        fun fromJson(text: String?): OwnSpeech {
            val json = text?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return OwnSpeech()
            fun field(name: String) = json.optString(name).takeIf { json.has(name) && it.isNotEmpty() }
            return OwnSpeech(field("address"), field("model"))
        }
    }
}

/**
 * Sends a piece of sound to a [CloudSpeech] service and reads back what was said, with each word's time, as a
 * [Transcript] that [SpeechLines] cuts into lines as it does whisper.cpp's: through `/audio/transcriptions` for those
 * that speak OpenAI's, through `/interactions` for Gemini Transcribe.
 */
class CloudListener internal constructor(
    private val client: OkHttpClient,
    private val pause: (Long, CountDownLatch) -> Boolean,
) {
    constructor(client: OkHttpClient = defaultClient()) : this(
        client,
        { millis, latch -> latch.await(millis, TimeUnit.MILLISECONDS) },
    )

    internal constructor(pause: (Long, CountDownLatch) -> Boolean) : this(defaultClient(), pause)

    /**
     * What was said in [samples] (16 kHz mono); [language] (ISO 639-1) when it is known, else the service hears it.
     * [model] is the service's own, or the one the person named for theirs.
     */
    fun transcribe(
        endpoint: Endpoint,
        speech: CloudSpeech,
        samples: FloatArray,
        language: String?,
        model: String = speech.model,
    ): AiResult<Transcript> {
        synchronized(lock) {
            cancelled = false
        }
        val request = when (speech.wire) {
            Wire.WHISPER -> whisper(endpoint, model, samples, language)
            Wire.GEMINI -> gemini(endpoint, model, samples, language)
        }
        for (tried in 1..RATE_TRIES) {
            val call = synchronized(lock) {
                if (cancelled) return AiResult.Failed(AiError.Unreachable)
                client.newCall(request).also { current = it }
            }
            val outcome = try {
                call.execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        AiResult.Failed(failure(response.code, response.header("Retry-After"), text))
                    } else {
                        val heard = when (speech.wire) {
                            Wire.WHISPER -> fromVerbose(text)
                            Wire.GEMINI -> fromGemini(text, samples.size * 1000L / Sound16k.RATE)
                        }
                        // An answer without the times asked for would make subtitles with nothing to place them by
                        heard?.let { AiResult.Done(it) } ?: AiResult.Failed(failedIn(text) ?: AiError.NotJson)
                    }
                }
            } catch (_: IOException) {
                AiResult.Failed(AiError.Unreachable)
            } finally {
                synchronized(lock) {
                    if (current === call) current = null
                }
            }
            if (outcome is AiResult.Failed && outcome.error is AiError.RateLimited && tried < RATE_TRIES) {
                val waitMs = (outcome.error.seconds ?: DEFAULT_RETRY_AFTER).coerceIn(0L, LONGEST_WAIT) * 1000L
                if (!sleepForRetry(waitMs)) return AiResult.Failed(AiError.Unreachable)
                continue
            }
            return outcome
        }
        return AiResult.Failed(AiError.Unreachable)
    }

    private fun sleepForRetry(waitMs: Long): Boolean {
        val latch = CountDownLatch(1)
        synchronized(lock) {
            if (cancelled) return false
            waitLatch = latch
        }
        return try {
            val stopped = pause(waitMs, latch)
            !stopped && !synchronized(lock) { cancelled }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            synchronized(lock) {
                if (waitLatch === latch) waitLatch = null
            }
        }
    }

    /** OpenAI's `/audio/transcriptions`: the sound as a WAV file, and every word's time asked for. */
    private fun whisper(endpoint: Endpoint, model: String, samples: FloatArray, language: String?): Request {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "sound.wav", wav(samples).toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "word")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .addFormDataPart("temperature", "0")
            .apply { language?.let { addFormDataPart("language", it) } }
            .build()
        return Request.Builder().url(endpoint.at("audio/transcriptions")).post(body)
            .apply { endpoint.key?.let { header("Authorization", "Bearer $it") } }
            .build()
    }

    /**
     * Gemini's `/interactions`, beside the OpenAI-compatible address its key is kept with: verbatim, every word's time,
     * and not stored by Google for later. The sound goes in the request, written straight from its bytes (five minutes
     * is 13 MB of base64, never built as one string).
     */
    private fun gemini(endpoint: Endpoint, model: String, samples: FloatArray, language: String?): Request {
        val mode = JSONObject().put("type", "verbatim").put("timestamp_granularities", JSONArray().put("word"))
        val config = JSONObject().put("mode", mode).apply { language?.let { put("language_codes", JSONArray().put(it)) } }
        val head = JSONObject()
            .put("model", model)
            .put("store", false)
            .put("generation_config", JSONObject().put("transcription_config", config))
            .toString()
        val body = (head.dropLast(1) + ",\"input\":[{\"type\":\"audio\",\"mime_type\":\"audio/wav\",\"data\":\"").toByteArray() +
            Base64.getEncoder().encode(wav(samples)) + "\"}]}".toByteArray()
        return Request.Builder().url(geminiAddress(endpoint) + "interactions")
            .post(body.toRequestBody("application/json".toMediaType()))
            .header("Api-Revision", GEMINI_REVISION)
            .apply { endpoint.key?.let { header("x-goog-api-key", it) } }
            .build()
    }

    private val lock = Any()
    private var cancelled = false

    /** The upload or answer under way. */
    private var current: Call? = null

    /** The rate-limit backoff under way. */
    private var waitLatch: CountDownLatch? = null

    /** Ends the upload, answer, or rate-limit wait under way: *Stop*. It answers [AiError.Unreachable], which is not shown once stopped. */
    fun cancel() {
        val call: Call?
        val latch: CountDownLatch?
        synchronized(lock) {
            cancelled = true
            call = current
            latch = waitLatch
        }
        call?.cancel()
        latch?.countDown()
    }

    companion object {
        /** How often a request refused for too many requests is tried again, the wait when `Retry-After` is omitted, and the longest wait before retrying. */
        private const val RATE_TRIES = 4
        private const val DEFAULT_RETRY_AFTER = 20L
        private const val LONGEST_WAIT = 90L

        /** Five minutes of sound is 9.6 MB as WAV: an upload takes a while on a phone's connection. */
        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.MINUTES)
            .readTimeout(5, TimeUnit.MINUTES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /** [samples] (16 kHz mono, -1 to 1) as a 16-bit WAV file. */
        fun wav(samples: FloatArray): ByteArray {
            val data = samples.size * 2
            val out = ByteArrayOutputStream(44 + data)
            fun int(v: Int) = repeat(4) { out.write((v ushr (8 * it)) and 0xff) }
            fun short(v: Int) = repeat(2) { out.write((v ushr (8 * it)) and 0xff) }
            out.write("RIFF".toByteArray())
            int(36 + data)
            out.write("WAVEfmt ".toByteArray())
            int(16)
            short(1) // PCM
            short(1) // one channel
            int(Sound16k.RATE)
            int(Sound16k.RATE * 2)
            short(2)
            short(16)
            out.write("data".toByteArray())
            int(data)
            for (s in samples) short((s.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt())
            return out.toByteArray()
        }

        /** Whisper's languages, as services name them in `verbose_json` ("English", "english") and their codes. */
        private val LANGUAGES: Map<String, String> = (
            "en english,zh chinese,de german,es spanish,ru russian,ko korean,fr french,ja japanese," +
                "pt portuguese,tr turkish,pl polish,ca catalan,nl dutch,ar arabic,sv swedish,it italian,id indonesian,hi hindi," +
                "fi finnish,vi vietnamese,he hebrew,uk ukrainian,el greek,ms malay,cs czech,ro romanian,da danish,hu hungarian," +
                "ta tamil,no norwegian,th thai,ur urdu,hr croatian,bg bulgarian,lt lithuanian,la latin,mi maori,ml malayalam," +
                "cy welsh,sk slovak,te telugu,fa persian,lv latvian,bn bengali,sr serbian,az azerbaijani,sl slovenian,kn kannada," +
                "et estonian,mk macedonian,br breton,eu basque,is icelandic,hy armenian,ne nepali,mn mongolian,bs bosnian," +
                "kk kazakh,sq albanian,sw swahili,gl galician,mr marathi,pa punjabi,si sinhala,km khmer,sn shona,yo yoruba," +
                "so somali,af afrikaans,oc occitan,ka georgian,be belarusian,tg tajik,sd sindhi,gu gujarati,am amharic," +
                "yi yiddish,lo lao,uz uzbek,fo faroese,ht haitian creole,ps pashto,tk turkmen,nn nynorsk,mt maltese," +
                "sa sanskrit,lb luxembourgish,my myanmar,bo tibetan,tl tagalog,mg malagasy,as assamese,tt tatar,haw hawaiian," +
                "ln lingala,ha hausa,ba bashkir,jw javanese,su sundanese,yue cantonese"
            ).split(',').associate { pair ->
            val space = pair.indexOf(' ')
            pair.substring(space + 1) to pair.substring(0, space)
        }

        /** "en" for "en", "english" or "English": services name the language either way. Empty when it is none of them. */
        fun languageCode(said: String): String {
            val name = said.trim().lowercase(Locale.ROOT)
            if (name.length in 2..3 && name.all { it in 'a'..'z' }) return name
            return LANGUAGES[name].orEmpty()
        }

        private fun JSONObject.stringOrNull(key: String): String? =
            if (isNull(key)) null else opt(key) as? String

        /**
         * The service's `verbose_json`: its segments, each with the words it gave in its time (by their middle); a
         * segment given without words has them spread evenly over it, so lines can still be cut. Null when it is not that,
         * or when it gives what was said without any times (a service that answered `json` or `text` instead).
         */
        fun fromVerbose(json: String): Transcript? {
            val root = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return null
            }
            fun ms(seconds: Double): Long {
                val millis = seconds * 1000.0
                return if (!seconds.isFinite() || !millis.isFinite() || millis <= 0.0) 0L else millis.roundToLong()
            }
            val words = root.optJSONArray("words")?.let { list ->
                (0 until list.length()).mapNotNull { i ->
                    val w = list.optJSONObject(i) ?: return@mapNotNull null
                    val text = w.stringOrNull("word")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    Word(text, ms(w.optDouble("start", 0.0)), ms(w.optDouble("end", 0.0)), 1f)
                }
            }.orEmpty()
            val list = root.optJSONArray("segments")
            val segments = if (list == null || list.length() == 0) {
                // Words only: one segment holding them all
                if (words.isEmpty()) emptyList()
                else listOf(Segment(words.first().start, words.last().end, words.joinToString(" ") { it.text }, words))
            } else {
                (0 until list.length()).mapNotNull { i ->
                    val s = list.optJSONObject(i) ?: return@mapNotNull null
                    val rawStart = s.optDouble("start")
                    val rawEnd = s.optDouble("end")
                    if (!rawStart.isFinite() || !rawEnd.isFinite()) return@mapNotNull null
                    val start = ms(rawStart)
                    val end = ms(rawEnd)
                    val text = s.stringOrNull("text").orEmpty().trim()
                    val inside = words.filter { (it.start + it.end) / 2 in start until maxOf(end, start + 1) }
                    Segment(start, end, text, inside.ifEmpty { spread(text, start, end) })
                }
            }
            val said = root.stringOrNull("text")
            if (segments.isEmpty() && (said == null || said.isNotBlank())) return null
            return Transcript(languageCode(root.stringOrNull("language").orEmpty()), segments)
        }

        /** The revision of Google's Interactions API whose answers [fromGemini] reads. */
        const val GEMINI_REVISION = "2026-05-20"

        /** Gemini's own API, where its OpenAI-compatible one is kept: `…/v1beta/openai/` is beside `…/v1beta/`. */
        fun geminiAddress(endpoint: Endpoint): String = endpoint.address.removeSuffix("openai/")

        /** The words of an answer that came back but said it failed: Gemini's `errors`, or a step's `error`. */
        private fun failedIn(json: String): AiError? {
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val error = root.optJSONArray("errors")?.optJSONObject(0)
                ?: root.optJSONArray("steps")?.let { steps -> (0 until steps.length()).firstNotNullOfOrNull { steps.optJSONObject(it)?.optJSONObject("error") } }
            return error?.stringOrNull("message")?.trim()?.takeIf { it.isNotEmpty() }?.let { AiError.Said(it.take(200).trim()) }
        }

        /**
         * Gemini Transcribe's answer: the text of its model output, and a `word_info` for each word with its time
         * ("1.200s"). A word is shown as the text from where it starts to where the next does, so it keeps the
         * punctuation after it; segments end with sentences. A text given without times is spread over the piece
         * ([length], in ms). Null when it is not that answer.
         */
        fun fromGemini(json: String, length: Long): Transcript? {
            val root = try {
                JSONObject(json)
            } catch (_: JSONException) {
                return null
            }
            val blocks = buildList {
                val steps = root.optJSONArray("steps") ?: return@buildList
                for (i in 0 until steps.length()) {
                    val step = steps.optJSONObject(i)?.takeIf { it.optString("type") == "model_output" } ?: continue
                    val content = step.optJSONArray("content") ?: continue
                    for (j in 0 until content.length()) content.optJSONObject(j)?.takeIf { it.optString("type") == "text" }?.let(::add)
                }
            }
            if (blocks.isEmpty()) return null
            val languages = mutableListOf<String>()
            val segments = blocks.flatMap { geminiSegments(it, length, languages) }
            val language = languages.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            return Transcript(language, segments)
        }

        /** A word as Gemini placed it: what is shown, with the space after it, and when it was said. */
        private class Heard(val shown: String, val start: Long, val end: Long)

        private fun geminiSegments(block: JSONObject, length: Long, languages: MutableList<String>): List<Segment> {
            val text = block.stringOrNull("text").orEmpty()
            val bytes = text.toByteArray(Charsets.UTF_8)
            val infos = block.optJSONArray("annotations")?.let { list ->
                (0 until list.length()).mapNotNull { list.optJSONObject(it)?.takeIf { a -> a.optString("type") == "word_info" } }
            }.orEmpty()
            infos.mapNotNull { it.stringOrNull("language_code")?.takeIf(String::isNotBlank) }
                .forEach { languages += it.substringBefore('-').lowercase(Locale.ROOT) }
            // Where each word starts in the text, while they run in order on character boundaries; else each word's own text
            val at = infos.map { it.optInt("start_index", -1) }
            val placed = at.all { it in 0..bytes.size && (it == bytes.size || (bytes[it].toInt() and 0xC0) != 0x80) } &&
                at.zipWithNext().all { (a, b) -> a <= b }
            val heard = infos.mapIndexedNotNull { i, info ->
                val start = offset(info.opt("start_offset")) ?: return@mapIndexedNotNull null
                val end = offset(info.opt("end_offset")) ?: start
                val shown = if (placed) String(bytes, at[i], (at.getOrNull(i + 1) ?: bytes.size) - at[i], Charsets.UTF_8)
                else info.stringOrNull("text").orEmpty() + " "
                Heard(shown, start, maxOf(start, end)).takeIf { shown.isNotBlank() }
            }
            if (heard.isEmpty()) {
                val said = text.trim()
                return if (said.isEmpty()) emptyList() else listOf(Segment(0, length, said, spread(said, 0, length)))
            }
            // A segment to each sentence, so a language written without spaces still has lines of a sentence each
            val sentences = mutableListOf<List<Heard>>()
            var open = mutableListOf<Heard>()
            for (word in heard) {
                open += word
                if (word.shown.trimEnd().lastOrNull()?.let { it in SENTENCE_ENDS } == true) {
                    sentences += open
                    open = mutableListOf()
                }
            }
            if (open.isNotEmpty()) sentences += open
            return sentences.map { words ->
                Segment(
                    words.first().start,
                    words.last().end,
                    words.joinToString("") { it.shown }.trim(),
                    words.map { Word(it.shown.trim(), it.start, it.end, 1f) },
                )
            }
        }

        private const val SENTENCE_ENDS = ".!?…。！？"

        /** "1.200s" (or a number of seconds) in ms; null when it is neither. */
        private fun offset(value: Any?): Long? {
            val seconds = when (value) {
                is Number -> value.toDouble()
                is String -> value.trim().removeSuffix("s").toDoubleOrNull()
                else -> null
            } ?: return null
            val millis = seconds * 1000.0
            if (!seconds.isFinite() || !millis.isFinite() || seconds < 0.0) return null
            return millis.roundToLong()
        }

        /** [text]'s words spread evenly from [start] to [end]. */
        private fun spread(text: String, start: Long, end: Long): List<Word> {
            val words = Subtitles.words(text)
            if (words.isEmpty()) return emptyList()
            val each = maxOf(1L, (end - start).coerceAtLeast(0L) / words.size)
            return words.mapIndexed { i, w -> Word(w, start + i * each, start + (i + 1) * each, 1f) }
        }
    }
}
