package com.chaya.app.speech

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** One file of a model, as Chaya pins it: its name, size and SHA-256. */
data class ModelFile(val name: String, val size: Long, val sha256: String)

/** Which engine runs a model. */
enum class SpeechEngine {
    /** whisper.cpp (`src/main/cpp`), any of 99 languages. */
    WHISPER,

    /** sherpa-onnx, with NVIDIA's Parakeet TDT: 25 European languages, far more accurate and faster than Whisper Base. */
    PARAKEET,

    /** TinyASR (`src/main/cpp/chaya_tinyasr.c`): a small model for each few languages, one of them chosen to listen in. */
    TINYASR,
}

/** Where TinyASR's author publishes its models, at the commit Chaya's sizes and sums are of. */
private const val TINYASR_SOURCE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/688bb321efd4609a4ff1378647faba0a6ce4e48e/models"

/** What tells speech from other sound, which each of TinyASR's models listens with. */
private val TINYASR_VOICE = ModelFile("silero_vad.onnx.gz", 1_936_861, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13")

/**
 * A speech model the phone listens with, the smaller and quicker ones only, for a phone's memory and battery: its
 * files, sizes and the SHA-256 Chaya pins for each (as Windows pins its models in `speech/models.json`), where they
 * come from (null: whisper.cpp's own, [SpeechModels.SOURCE]), and for Whisper the attention heads that time its words.
 */
enum class SpeechModel(
    val label: String,
    val note: String,
    val engine: SpeechEngine,
    val files: List<ModelFile>,
    val source: String? = null,
    /** The folder its files are kept in, under the models' own; empty for one file kept on its own. */
    val folder: String = "",
    val dtw: String = "",
    /** The languages (as subtitles are tagged) one of which must be chosen for it; empty for a model that hears any it knows. */
    val languages: List<String> = emptyList(),
) {
    TINY(
        "Tiny", "Fastest", SpeechEngine.WHISPER,
        listOf(ModelFile("ggml-tiny.bin", 77_691_713, "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21")),
        dtw = "tiny",
    ),
    BASE(
        "Base", "More accurate", SpeechEngine.WHISPER,
        listOf(ModelFile("ggml-base.bin", 147_951_465, "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe")),
        dtw = "base",
    ),

    /**
     * NVIDIA's Parakeet TDT 0.6B v3, int8, as sherpa-onnx's author exports it, at a pinned commit: English, Russian,
     * Ukrainian and 22 more European languages, with punctuation and capitals, heard far better than by Whisper Base.
     */
    PARAKEET(
        "Parakeet", "Best on the phone · European languages", SpeechEngine.PARAKEET,
        listOf(
            ModelFile("encoder.int8.onnx", 652_282_294, "1afbe69c1ffdabee94755f42e4daf1d93549131a3da11356bda84fcef0f2c479"),
            ModelFile("decoder.int8.onnx", 11_845_274, "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
            ModelFile("joiner.int8.onnx", 6_355_277, "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
            ModelFile("tokens.txt", 93_939, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        ),
        source = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8/resolve/ed5d745623472f97cfc2e6c2916ee248798fc5a8",
        folder = "parakeet-tdt-0.6b-v3",
    ),

    // TinyASR's models, one for each few languages. Each language is in the model its author recommends for it
    // (models.json beside them).
    TINYASR_EN_RU_UK(ModelFile("en-ru-uk.tzf.gz", 33_400_935, "5215d4e6c90b9c119f1267862d83833ba5b6ea9c28c5df4ebefe4265e26f2f53"), "en ru uk"),
    TINYASR_EN_ES_IT_PT(ModelFile("en-es-it-pt.tzf.gz", 32_201_841, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"), "es it pt"),
    TINYASR_FR_DE(ModelFile("fr-de.tzf.gz", 32_274_593, "bad824503ae2250abab9004e36e863746e540209e01200a2294314e185a6b226"), "fr de"),
    TINYASR_PL_CS_SK(ModelFile("pl-cs-sk.tzf.gz", 31_813_763, "66ecf9a7b787e9dc77e8b1eb56357e38f309101ea8c531825b34961f8da891fd"), "pl cs sk"),
    TINYASR_NL_SV_NO_DA_IS_AF(ModelFile("nl-sv-no-da-is-af.tzf.gz", 38_278_216, "f3953e13b986071c11fc333ae6d9ca973fc0a67e9364fb5203e4ac7082e8d234"), "nl sv no nn da is af"),
    TINYASR_RO_SQ(ModelFile("ro-sq.tzf.gz", 36_809_390, "3ded1e7a2330cf38ebabbf1521d90f91ab6f3c32fbf01be009910fc190546d91"), "ro sq"),
    TINYASR_HU_FI_ET(ModelFile("hu-fi-et.tzf.gz", 37_774_766, "1a9748a89206e1dd0d34111d36e9c26e6ce81118da9258287601adcaaebca353"), "hu fi et"),
    TINYASR_EL(ModelFile("el.tzf.gz", 35_845_004, "d3f8672c1908d2bcc34c92ee33b32ea89deea0c0e94559b923d5b4a7f3cc2361"), "el"),
    TINYASR_BG_SR_HR_BS_SL_MK(ModelFile("bg-sr-hr-bs-sl-mk.tzf.gz", 36_792_910, "5a0818f88129b4ca15a6e5684901329a056661d9b8b8025d69ac8bb242d9d189"), "bg sr sr-Latn hr bs sl mk"),
    TINYASR_BE(ModelFile("be.tzf.gz", 36_771_925, "550c75a2e67f7d9a8f9a294a30d174ea3d4e6823035ce7905581f034c406f744"), "be"),
    TINYASR_LT_LV(ModelFile("lt-lv.tzf.gz", 36_807_639, "908d833e27a77289c20ff114b9567e45836d33eb7b79af037df649906b7d6991"), "lt lv"),
    TINYASR_HI_MR_UR(ModelFile("hi-mr-ur.tzf.gz", 31_845_582, "e3e961db0dfb0fc7508b70015280a1e7aae97d5a458840ca08b7d475e59a94ed"), "hi mr ur"),
    TINYASR_BN(ModelFile("bn.tzf.gz", 35_834_382, "acf676cdf33b97072f83224a5af7af105f1a4d86d7e448b6a4afc5d387cba791"), "bn"),
    TINYASR_GU_BN_PA_SI_OR_AS(ModelFile("gu-bn-pa-si-or-as.tzf.gz", 38_290_793, "5199fb8981ed019731d7baa1b078043607814b9c10ee76f0ef741a4583d9c83d"), "gu pa si or as"),
    TINYASR_TA_TE_KN_ML(ModelFile("ta-te-kn-ml.tzf.gz", 38_749_394, "650a602c38c3472f0edc7aed79419fa059dc1b8887dc2e49e2333503add04853"), "ta te kn ml"),
    TINYASR_ZH(ModelFile("zh.tzf.gz", 37_248_428, "533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59"), "zh zh-Hant"),
    TINYASR_JA(ModelFile("ja.tzf.gz", 38_764_152, "a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7"), "ja"),
    TINYASR_YUE(ModelFile("yue.tzf.gz", 39_728_127, "8e7cce5aed5c546930259bb7f0eb5073b72194c2a403775b5b30e00c32fec29e"), "yue"),
    TINYASR_KO(ModelFile("ko.tzf.gz", 37_771_646, "90628502ceb88b0d06f7d47a0d01f2a2c5be7ff5df940050c8a58837396a24f0"), "ko"),
    TINYASR_AR(ModelFile("ar.tzf.gz", 31_288_180, "ab77dcb6a17fd2b4b0d0ecf1534f6b1147ab28dbabcd6e5a4c4340bdd5eeb4e3"), "ar"),
    TINYASR_FA(ModelFile("fa.tzf.gz", 35_815_690, "88dce8f9af55e337f325834222808017fe5764a35e5a8ac52375b4779808e71f"), "fa"),
    TINYASR_AM(ModelFile("am.tzf.gz", 36_730_123, "51a75b6df8bdc1b1d220015c5a9849499dfe63b8e1c59b7e9d4fa5777f6bb827"), "am"),
    TINYASR_KU(ModelFile("ku.tzf.gz", 36_787_158, "142e1985f19571e75761fecd7d40d27d67f6c21090e4245cdebbb28205b08ae8"), "ku ckb"),
    TINYASR_HE(ModelFile("he.tzf.gz", 37_799_563, "dcda824d137c690816796803af6dfccaab82beb3a1d9387e446803b12aa2d365"), "he"),
    TINYASR_ID_MS(ModelFile("id-ms.tzf.gz", 31_307_736, "5f4dc3a9a59b4ffbac3dfcef3cbd487c1859cb3967f38c1400e7a85230ae7eac"), "id ms"),
    TINYASR_VI(ModelFile("vi.tzf.gz", 36_794_068, "57435cb0ccc03aabd571b15fe550dcb5474f7abc75d4e7f541aaa7d5cf6d25fe"), "vi"),
    TINYASR_TH_LO(ModelFile("th-lo.tzf.gz", 36_804_870, "0293cfe94a3a344c308365e348570427d6436f7bcc737da961d69eedc4c2b7d8"), "th lo"),
    TINYASR_MY(ModelFile("my.tzf.gz", 35_838_550, "d0deec7b8c745e5f66424c3b98e745d300b0c5f881372a040216dfcbdffda7ce"), "my"),
    TINYASR_EN_KM(ModelFile("en-km.tzf.gz", 30_127_841, "3c967ecf85208ef859f8610084df306b844f01a82f072aeda1413f960774d590"), "km"),
    TINYASR_TR_AZ(ModelFile("tr-az.tzf.gz", 31_313_496, "8c24de3262e4615cb0734a32be7ebf9e48eaddf60d9a9bfd4f95d16bb0691a78"), "tr az"),
    TINYASR_UZ(ModelFile("uz.tzf.gz", 34_192_838, "28593eb4d94907077162a508c3953913e25ee1ae7e1c49888812e86e4a955546"), "uz uz-Cyrl"),
    TINYASR_KK_KY(ModelFile("kk-ky.tzf.gz", 37_766_858, "9af0bc3bb49824d7c5e02a9f81118b19d5d8984af75479a8ab18e8e0ccc7bd12"), "kk ky"),
    TINYASR_TG(ModelFile("tg.tzf.gz", 36_742_394, "362f72d70df36b7c7dfeb78b440165d2c3035468dcb39eed0997aa371ebe2f69"), "tg"),
    TINYASR_TK(ModelFile("tk.tzf.gz", 36_778_359, "17c8a03f92f6a80f3d20536fea81b685b8fe801f7b2226c767cf0f27fb27c967"), "tk"),
    TINYASR_MN(ModelFile("mn.tzf.gz", 36_715_471, "4ad0c074a4996f2e7de27a96504b5967fb53dc218b1c701c7c7b34d87f50f295"), "mn"),
    TINYASR_TT_BA(ModelFile("tt-ba.tzf.gz", 37_754_681, "3417ec872ce7cd9fff0935534a01d788d05b66d5c3e1b6c84f2b46d020442052"), "tt ba"),
    TINYASR_KA_HY(ModelFile("ka-hy.tzf.gz", 36_813_389, "28977ea8f4dae34968e1bc8f717dc8c34773fdbad97e5991c4fa369e22e5d73b"), "ka hy"),
    ;

    /** One of TinyASR's: its file, and the languages Chaya offers it for. */
    constructor(file: ModelFile, languages: String) : this(
        "TinyASR", "Small and quick", SpeechEngine.TINYASR, listOf(file, TINYASR_VOICE),
        source = TINYASR_SOURCE,
        folder = "tinyasr-${file.name.removeSuffix(".tzf.gz")}",
        languages = languages.split(' '),
    )

    /** All its files together, in bytes. */
    val size: Long get() = files.sumOf { it.size }

    /** "78 MB". */
    val megabytes: String get() = "${(size + 500_000) / 1_000_000} MB"

    /** A Whisper model's one file. */
    val file: String get() = files.single().name

    companion object {
        /** The models chosen as they are, without a language: all but TinyASR's. */
        val withoutLanguage: List<SpeechModel> get() = entries.filter { it.languages.isEmpty() }
    }
}

/** Why a model could not be had, in words. */
class ModelException(message: String) : IOException(message)

/**
 * The models, fetched once, when first needed, from Hugging Face's copy of whisper.cpp's own (as Windows fetches them),
 * checked against the pinned SHA-256, and kept in the app's files. A model being fetched is "ggml-tiny.bin.part" until
 * it is whole and its sum is right, so a fetch stopped part-way carries on from what arrived, and a file whose sum is
 * wrong is never used.
 */
class SpeechModels(
    private val dir: File,
    client: OkHttpClient = defaultClient(),
    private val source: String = SOURCE,
    private val mirror: String? = null,
) {
    private val httpClient: OkHttpClient = if (!client.followSslRedirects) {
        client
    } else {
        client.newBuilder()
            .followSslRedirects(false)
            .build()
    }
    /** A Whisper model's file, or the folder holding a model of several files. */
    fun path(model: SpeechModel) = if (model.folder.isEmpty()) File(dir, model.file) else File(dir, model.folder)

    private fun fileOf(model: SpeechModel, file: ModelFile) =
        if (model.folder.isEmpty()) file.name else "${model.folder}/${file.name}"

    internal fun urlFor(model: SpeechModel, file: ModelFile): String {
        val from = mirror?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { base ->
            if (model.folder.isEmpty()) base else "$base/${model.folder}"
        } ?: model.source ?: source
        return "$from/${file.name}"
    }

    /** Whether [model] is here, whole. Each file's sum was checked when it arrived, so here only their sizes are. */
    fun isFetched(model: SpeechModel) = model.files.all { File(dir, fileOf(model, it)).length() == it.size }

    /**
     * Fetches whatever of [model] is not here, each file carrying on from its part; [onProgress] hears bytes so far of
     * all its files. Its [path].
     */
    suspend fun fetch(model: SpeechModel, onProgress: (Long, Long) -> Unit): File {
        var before = 0L
        for (file in model.files) {
            val name = fileOf(model, file)
            fetchPinned(Pin(model.label, name, file.size, file.sha256, urlFor(model, file))) { done, _ ->
                onProgress(before + done, model.size)
            }
            before += file.size
        }
        return path(model)
    }

    /**
     * A file Chaya fetches only as it pins it: its name in words, its file (under the models' folder), its size and
     * SHA-256, and where it comes from (null: [source] and the file's name).
     */
    internal class Pin(val label: String, val file: String, val size: Long, val sha256: String, val url: String? = null)

    internal suspend fun fetchPinned(model: Pin, onProgress: (Long, Long) -> Unit): File = withContext(Dispatchers.IO) {
        val whole = File(dir, model.file)
        if (whole.length() == model.size) return@withContext whole
        whole.parentFile?.mkdirs()
        val part = File(dir, "${model.file}.part")
        if (part.length() > model.size) part.delete()
        if (part.length() < model.size) {
            val from = part.length()
            val request = Request.Builder().url(model.url ?: "$source/${model.file}").apply { if (from > 0) header("Range", "bytes=$from-") }.build()
            val call = httpClient.newCall(request)
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw ModelException("Chaya couldn't fetch the ${model.label} model (${response.code}).")
                    // A server that ignores the range sends it all again: start the part over.
                    val append = from > 0 && response.code == 206
                    val startOffset = if (append) from else 0L
                    val body = response.body ?: throw ModelException("Chaya couldn't fetch the ${model.label} model.")
                    val contentLength = body.contentLength()
                    if (contentLength >= 0 && contentLength > model.size - startOffset) {
                        part.delete()
                        throw ModelException("The ${model.label} model that arrived isn't the one Chaya expects, so it wasn't kept. Try again.")
                    }
                    var exceeded = false
                    FileOutputStream(part, append).use { out ->
                        var done = startOffset
                        val buffer = ByteArray(64 * 1024)
                        body.byteStream().use { input ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read.toLong() > model.size - done) {
                                    exceeded = true
                                    break
                                }
                                out.write(buffer, 0, read)
                                done += read
                                onProgress(done, model.size)
                            }
                        }
                    }
                    if (exceeded) {
                        part.delete()
                        throw ModelException("The ${model.label} model that arrived isn't the one Chaya expects, so it wasn't kept. Try again.")
                    }
                }
            } catch (e: ModelException) {
                throw e
            } catch (e: IOException) {
                throw ModelException("The ${model.label} model stopped arriving. Try again: it carries on from where it stopped.")
            }
        }
        if (part.length() != model.size || sha256(part) != model.sha256) {
            part.delete()
            throw ModelException("The ${model.label} model that arrived isn't the one Chaya expects, so it wasn't kept. Try again.")
        }
        if (!part.renameTo(whole)) throw ModelException("Chaya couldn't keep the ${model.label} model.")
        whole
    }

    /** Deletes [model], to free its room. */
    fun delete(model: SpeechModel) {
        model.files.forEach { File(dir, fileOf(model, it)).delete(); File(dir, "${fileOf(model, it)}.part").delete() }
        // All of it: a model being unpacked when the app closed leaves that file there too
        if (model.folder.isNotEmpty()) File(dir, model.folder).deleteRecursively()
    }

    companion object {
        /** Where the models come from: Hugging Face's copy of whisper.cpp's own. */
        const val SOURCE = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun defaultClient() = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
}
