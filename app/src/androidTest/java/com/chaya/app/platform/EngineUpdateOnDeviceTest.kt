package com.chaya.app.platform

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.chaya.app.BuildConfig
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Updating the engine on a real Android: wheels fetched from a local PyPI served on the phone, compiled by the
 * phone's Python, checked, and imported in place of the app's copy; and a broken set falling back to it.
 */
@RunWith(AndroidJUnit4::class)
class EngineUpdateOnDeviceTest {

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File

    private fun python(): Python {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        return Python.getInstance()
    }

    private fun status(): JSONObject = JSONObject(python().getModule("chaya_engine.selftest").callAttr("status").toString())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun buildWheel(name: String, version: String, files: Map<String, String>): ByteArray {
        val dist = "${name.replace('-', '_')}-$version.dist-info"
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, content) in files) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("$dist/METADATA"))
            zip.write("Metadata-Version: 2.1\nName: $name\nVersion: $version\n\nSynthetic wheel.\n".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun syntheticRelease(
        name: String,
        version: String,
        wheelFileName: String,
        wheelBytes: ByteArray,
        requiresDist: List<String> = emptyList(),
    ): JSONObject = JSONObject()
        .put(
            "info",
            JSONObject()
                .put("name", name)
                .put("version", version)
                .put("requires_python", ">=3.9")
                .put("requires_dist", JSONArray(requiresDist)),
        )
        .put(
            "urls",
            JSONArray().put(
                JSONObject()
                    .put("filename", wheelFileName)
                    .put("packagetype", "bdist_wheel")
                    .put("size", wheelBytes.size)
                    .put("yanked", false)
                    .put("digests", JSONObject().put("sha256", sha256(wheelBytes))),
            ),
        )

    @Before
    fun setUp() {
        dir = File(context.cacheDir, "engine-update-test").apply { deleteRecursively() }
    }

    @After
    fun tearDown() {
        // Back to the app's copy for the other tests in this process.
        python().getModule("chaya_engine.paths").callAttr("drop")
        dir.deleteRecursively()
    }

    @Test
    fun aNewerSetFromALocalPyPiIsCompiledCheckedAndImportedOnTheNextStart() {
        val pins = EngineSets.parsePins(BuildConfig.ENGINE_PACKAGES)
        val ytDlpVersion = pins.getValue("yt-dlp")
        val ejsVersion = pins.getValue("yt-dlp-ejs")
        val galleryDlVersion = pins.getValue("gallery-dl")

        val ytDlpWheel = buildWheel(
            "yt-dlp",
            ytDlpVersion,
            mapOf(
                "yt_dlp/__init__.py" to "",
                "yt_dlp/version.py" to "__version__ = '$ytDlpVersion'\n",
                "yt_dlp/extractor/__init__.py" to "",
                "yt_dlp/extractor/youtube/__init__.py" to "",
                "yt_dlp/extractor/youtube/jsc/__init__.py" to "",
                "yt_dlp/extractor/youtube/jsc/_registry.py" to
                    "class _Registry:\n    def __init__(self):\n        self.value = {}\n_jsc_providers = _Registry()\n",
                "yt_dlp/extractor/youtube/jsc/_builtin/__init__.py" to "",
                "yt_dlp/extractor/youtube/jsc/_builtin/ejs.py" to
                    "class EJSBaseJCP:\n    _available = True\n",
                "yt_dlp/extractor/youtube/jsc/provider.py" to
                    "from yt_dlp.extractor.youtube.jsc._registry import _jsc_providers\n" +
                    "class JsChallengeProviderError(Exception):\n    pass\n" +
                    "def register_provider(cls):\n    _jsc_providers.value[cls.__name__.removesuffix('JCP')] = cls\n    return cls\n" +
                    "def register_preference(*args, **kwargs):\n    return lambda fn: fn\n",
            ),
        )
        val ejsWheel = buildWheel(
            "yt-dlp-ejs",
            ejsVersion,
            mapOf("yt_dlp_ejs/__init__.py" to "version = '$ejsVersion'\n"),
        )
        val galleryDlWheel = buildWheel(
            "gallery-dl",
            galleryDlVersion,
            mapOf(
                "gallery_dl/__init__.py" to "",
                "gallery_dl/version.py" to "__version__ = '$galleryDlVersion'\n",
                "gallery_dl/extractor.py" to "def find(url):\n    return object()\n",
            ),
        )

        val ytDlpFile = "yt_dlp-$ytDlpVersion-py3-none-any.whl"
        val ejsFile = "yt_dlp_ejs-$ejsVersion-py3-none-any.whl"
        val galleryDlFile = "gallery_dl-$galleryDlVersion-py3-none-any.whl"
        val wheels = mapOf(
            ytDlpFile to ytDlpWheel,
            ejsFile to ejsWheel,
            galleryDlFile to galleryDlWheel,
        )
        val releases = mapOf(
            "yt-dlp" to syntheticRelease(
                "yt-dlp",
                ytDlpVersion,
                ytDlpFile,
                ytDlpWheel,
                requiresDist = listOf("""yt-dlp-ejs==$ejsVersion; extra == "default""""),
            ),
            "yt-dlp-ejs" to syntheticRelease("yt-dlp-ejs", ejsVersion, ejsFile, ejsWheel),
            "gallery-dl" to syntheticRelease("gallery-dl", galleryDlVersion, galleryDlFile, galleryDlWheel),
        )

        MockWebServer().use { server ->
            // Asked for once, here: asking inside dispatch takes the lock shutdown() holds while it waits for dispatch.
            server.start()
            val files = server.url("/files/")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path!!
                    Regex("^/pypi/([^/]+)/(?:[^/]+/)?json$").find(path)?.let { found ->
                        val release = JSONObject(releases[found.groupValues[1]]!!.toString())
                        val urls = release.getJSONArray("urls")
                        for (i in 0 until urls.length()) {
                            val file = urls.getJSONObject(i)
                            file.put("url", "$files${file.getString("filename")}")
                        }
                        return MockResponse().setBody(release.toString())
                    }
                    val wheel = wheels[path.removePrefix("/files/")] ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setBody(Buffer().write(wheel))
                }
            }

            val older = mapOf("yt-dlp" to "2000.1.1", "yt-dlp-ejs" to "0.0.1", "gallery-dl" to "1.0.0")
            val engine = PlatformEngine(context)
            val updater = EngineUpdater(
                EngineSets(dir, older),
                compile = engine::compileWheel,
                installedVersion = engine::installedVersion,
                pypi = server.url("/"),
                wheelHosts = setOf(server.hostName),
                requireHttps = false,
            )

            val started = System.nanoTime()
            val outcome = runBlocking { updater.check() }
            Log.i(TAG, "fetching and compiling the engine took ${(System.nanoTime() - started) / 1_000_000} ms")
            assertEquals(EngineSets(dir, older).status.value.note, EngineUpdater.Outcome.DOWNLOADED, outcome)
        }

        // The next start: a fresh EngineSets reads what was fetched, checks it and puts it on sys.path.
        val sets = EngineSets(dir, mapOf("yt-dlp" to "2000.1.1", "yt-dlp-ejs" to "0.0.1", "gallery-dl" to "1.0.0"))
        val active = sets.activate(PlatformEngine.ChaquopyRuntime(python()))

        assertEquals(sets.status.value.note, EngineSets.Status.TRUSTED, active?.status)
        val status = status()
        val files = status.getJSONArray("files")
        assertEquals(3, files.length())
        assertTrue(files.getString(0).startsWith(dir.absolutePath))
        val imported = python().getModule("yt_dlp").get("__file__").toString()
        assertTrue("yt_dlp came from $imported", imported.startsWith(dir.absolutePath))
        assertTrue(status.getBoolean("provider_registered"))
        Log.i(TAG, "engine status with the updated copy: $status")
    }

    @Test
    fun aSetThatFailsItsCheckFallsBackToTheCopyInTheApp() {
        val bundled = JSONObject(status().toString())
        val broken = File(dir.apply { mkdirs() }, "yt-dlp-2099.1.1.zip")
        ZipOutputStream(broken.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("yt_dlp/__init__.py"))
            zip.write("raise ImportError('broken on purpose')\n".toByteArray())
        }
        val app = mapOf(
            "yt-dlp" to bundled.getString("yt_dlp"),
            "yt-dlp-ejs" to bundled.getString("yt_dlp_ejs"),
            "gallery-dl" to bundled.getString("gallery_dl"),
        )
        val sets = EngineSets(dir, app)
        val set = EngineSets.EngineSet(app + ("yt-dlp" to "2099.1.1"), mapOf("yt-dlp" to broken.name), 1, EngineSets.Status.NEW)
        sets.add(set)

        assertNull(sets.activate(PlatformEngine.ChaquopyRuntime(python())))

        assertTrue(sets.isSkipped(set.versions))
        assertTrue(sets.status.value.note!!, sets.status.value.note!!.contains("broken on purpose"))
        val after = status()
        assertEquals(bundled.getString("yt_dlp"), after.getString("yt_dlp"))
        assertEquals(0, after.getJSONArray("files").length())
        assertTrue(after.getBoolean("provider_registered"))
    }

    private companion object {
        const val TAG = "ChayaDevice"
    }
}
