package com.chaya.app.platform

import com.chaya.app.download.LocalHttpsTestHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The daily check against a PyPI served locally: what is fetched, what is verified, what is refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineUpdaterTest {

    private val server = MockWebServer()
    private lateinit var dir: File
    private var now = 1_000_000_000_000L
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour
    private val bundled = mapOf("yt-dlp" to "2026.8.19", "yt-dlp-ejs" to "0.8.0", "gallery-dl" to "1.32.16")
    private val installed = mutableMapOf("requests" to "2.32.5", "urllib3" to "2.5.0", "certifi" to "2025.8.3")
    private val compiled = mutableListOf<String>()

    /** What the local PyPI knows: package → its releases, the latest last. */
    private val releases = mutableMapOf<String, MutableList<Release>>()
    private val requests = mutableListOf<RecordedRequest>()
    private var pypiDown = false

    private data class Release(
        val name: String,
        val version: String,
        val requires: List<String> = emptyList(),
        val requiresPython: String = ">=3.9",
        val wheel: ByteArray,
        val sha256: String = sha256(wheel),
        val wheelUrl: String? = null,
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("engine-updater").toFile()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (pypiDown) return MockResponse().setResponseCode(503)
                val path = request.path!!
                Regex("^/pypi/([^/]+)/json$").find(path)?.let { found ->
                    val latest = releases[found.groupValues[1]]?.last() ?: return MockResponse().setResponseCode(404)
                    val etag = "\"${latest.name}-${latest.version}\""
                    if (request.getHeader("If-None-Match") == etag) return MockResponse().setResponseCode(304)
                    return MockResponse().setHeader("ETag", etag).setBody(json(latest).toString())
                }
                Regex("^/pypi/([^/]+)/([^/]+)/json$").find(path)?.let { found ->
                    val release = releases[found.groupValues[1]]?.firstOrNull { it.version == found.groupValues[2] }
                        ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setBody(json(release).toString())
                }
                Regex("^/files/(.+)$").find(path)?.let { found ->
                    val release = releases.values.flatten().firstOrNull { fileName(it) == found.groupValues[1] }
                        ?: return MockResponse().setResponseCode(404)
                    return MockResponse().setBody(Buffer().write(release.wheel))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        // What the app carries is on PyPI too.
        publish("yt-dlp", "2026.8.19", requires = listOf("yt-dlp-ejs==0.8.0; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.0")
        publish("gallery-dl", "1.32.16", requires = listOf("requests>=2.11.0"))
    }

    @After
    fun tearDown() {
        server.shutdown()
        dir.deleteRecursively()
    }

    private fun publish(
        name: String,
        version: String,
        requires: List<String> = emptyList(),
        requiresPython: String = ">=3.9",
        wheel: ByteArray = wheel(name, version),
        sha256: String = sha256(wheel),
        wheelUrl: String? = null,
    ) {
        releases.getOrPut(name) { mutableListOf() } += Release(name, version, requires, requiresPython, wheel, sha256, wheelUrl)
    }

    private fun fileName(release: Release) = "${release.name.replace('-', '_')}-${release.version}-py3-none-any.whl"

    private fun json(release: Release) = JSONObject()
        .put("info", JSONObject()
            .put("name", release.name)
            .put("version", release.version)
            .put("requires_python", release.requiresPython)
            .put("requires_dist", JSONArray(release.requires)))
        .put("urls", JSONArray().put(JSONObject()
            .put("filename", fileName(release))
            .put("packagetype", "bdist_wheel")
            .put("url", release.wheelUrl ?: server.url("/files/${fileName(release)}").toString())
            .put("size", release.wheel.size)
            .put("yanked", false)
            .put("digests", JSONObject().put("sha256", release.sha256))))

    /** A wheel as PyPI serves it: the package and its metadata. */
    private fun wheel(name: String, version: String, module: String = name.replace('-', '_')): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("$module/__init__.py"))
            zip.write("__version__ = '$version'\n".toByteArray())
            zip.putNextEntry(ZipEntry("$module-$version.dist-info/METADATA"))
            zip.write("Metadata-Version: 2.1\nName: $name\nVersion: $version\n\nAbout it.\n".toByteArray())
        }
        return bytes.toByteArray()
    }

    private val sets by lazy { EngineSets(dir, bundled) }

    private fun updater(
        targetServer: MockWebServer = server,
        client: OkHttpClient? = null,
        requireHttps: Boolean = false,
        wheelHosts: Set<String> = setOf(targetServer.hostName),
    ) = EngineUpdater(
        sets = sets,
        compile = { wheel, out, _ ->
            compiled += wheel.name
            wheel.copyTo(out, overwrite = true)
        },
        installedVersion = { installed[it] },
        client = client ?: OkHttpClient.Builder().build(),
        pypi = targetServer.url("/"),
        wheelHosts = wheelHosts,
        clock = { now },
        requireHttps = requireHttps,
    )

    private fun customWheel(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun startHttpsServer(handler: (RecordedRequest) -> MockResponse): MockWebServer =
        MockWebServer().apply {
            useHttps(LocalHttpsTestHelper.serverSocketFactory, false)
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
            }
            start()
        }

    private fun httpsClient(): OkHttpClient = LocalHttpsTestHelper.clientBuilder().build()

    private fun paths() = requests.map { it.path!! }

    private fun keptFiles() = dir.listFiles()!!.map { it.name }.filter { it != "state.json" }.sorted()

    @Test
    fun `a check is due once a day, and hours after one that failed`() = runBlocking {
        val updater = updater()
        assertTrue(updater.isUpdateDue())
        assertEquals(EngineUpdater.Outcome.UP_TO_DATE, updater.check())
        assertFalse(updater.isUpdateDue())
        now += day - hour
        assertEquals(EngineUpdater.Outcome.NOT_DUE, updater.updateIfDue())
        now += hour
        assertTrue(updater.isUpdateDue())

        pypiDown = true
        assertEquals(EngineUpdater.Outcome.FAILED, updater.updateIfDue())
        now += 5 * hour
        assertFalse(updater.isUpdateDue())
        now += hour
        assertTrue(updater.isUpdateDue())
    }

    @Test
    fun `with updates turned off nothing is due`() {
        sets.setUpdatesOn(false)
        assertFalse(updater().isUpdateDue())
    }

    @Test
    fun `when PyPI has nothing newer, nothing is fetched`() = runBlocking {
        assertEquals(EngineUpdater.Outcome.UP_TO_DATE, updater().check())

        assertEquals(listOf("/pypi/yt-dlp/json", "/pypi/gallery-dl/json"), paths())
        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
    }

    @Test
    fun `a newer yt-dlp comes with the yt-dlp-ejs it names, verified and compiled, for the next start`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\"", "yt-dlp-ejs==0.8.1; extra == \"pin\""))
        publish("yt-dlp-ejs", "0.8.1")
        // A newer ejs exists, but this yt-dlp was not built with it.
        publish("yt-dlp-ejs", "0.9.0")

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.16"), set.versions)
        assertEquals(EngineSets.Status.NEW, set.status)
        assertEquals(listOf("yt-dlp" to "yt-dlp-2026.9.1.zip", "yt-dlp-ejs" to "yt-dlp-ejs-0.8.1.zip"), set.files.toList())
        assertEquals(listOf("yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())
        assertEquals(listOf("yt-dlp-2026.9.1.whl.download", "yt-dlp-ejs-0.8.1.whl.download"), compiled)
        assertTrue("/pypi/yt-dlp-ejs/0.8.1/json" in paths())
        assertFalse("/pypi/yt-dlp-ejs/json" in paths())
        assertEquals("2026.9.1", sets.status.value.waiting!!["yt-dlp"])
        assertTrue(sets.status.value.note!!.contains("used from the next start"))
    }

    @Test
    fun `a wheel that does not match PyPI's SHA-256 is refused and nothing is kept`() = runBlocking {
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.11.0"), sha256 = "0".repeat(64))

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
        assertEquals(emptyList<String>(), compiled)
        assertTrue(sets.status.value.note!!.contains("SHA-256"))
    }

    @Test
    fun `a corrupt wheel is refused even when its hash matches`() = runBlocking {
        publish("gallery-dl", "1.33.0", wheel = "this is not a zip".toByteArray())

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
    }

    @Test
    fun `a wheel holding another package or another version is refused`() = runBlocking {
        publish("gallery-dl", "1.33.0", wheel = wheel("gallery-dl", "1.33.0", module = "something_else"))
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        publish("gallery-dl", "1.33.1", wheel = wheel("gallery-dl", "1.32.0"))
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())
    }

    @Test
    fun `a release needing a newer library than the app has is refused, and not fetched again`() = runBlocking {
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.40.0", "yt-dlp; extra == \"video\""))

        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertTrue(sets.status.value.note!!.contains("requests >=2.40.0; the app has 2.32.5"))
        now += day
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())

        assertFalse(paths().any { it.startsWith("/files/") })
        assertNull(sets.newest())
    }

    @Test
    fun `an optional library yt-dlp can use must be new enough if the app has it, and may be missing`() = runBlocking {
        publish(
            "yt-dlp", "2026.9.1",
            requires = listOf(
                "yt-dlp-ejs==0.8.0; extra == \"default\"",
                "mutagen; extra == \"default\"",
                "urllib3<3,>=2.6.0; extra == \"default\"",
            ),
        )

        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertTrue(sets.status.value.note!!.contains("urllib3"))

        installed["urllib3"] = "2.6.1"
        publish("yt-dlp", "2026.9.2", requires = listOf("yt-dlp-ejs==0.8.0; extra == \"default\"", "mutagen; extra == \"default\""))
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        // The same ejs as the app's: only yt-dlp is fetched.
        assertEquals(mapOf("yt-dlp" to "yt-dlp-2026.9.2.zip"), sets.newest()!!.files)
    }

    @Test
    fun `a release for another Python, or with no ejs named, is refused`() = runBlocking {
        publish("gallery-dl", "1.33.0", requiresPython = ">=3.14")
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())

        publish("gallery-dl", "1.33.1")
        publish("yt-dlp", "2026.9.1", requires = emptyList())
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertEquals("1.33.1", sets.newest()!!.versions["gallery-dl"])
        assertEquals(bundled["yt-dlp"], sets.newest()!!.versions["yt-dlp"])
        assertTrue(sets.status.value.note!!.contains("gallery-dl 1.33.1"))
        assertTrue(sets.status.value.note!!.contains("does not name its yt-dlp-ejs"))
    }

    @Test
    fun `a wheel offered from another host is refused`() = runBlocking {
        publish("gallery-dl", "1.33.0", wheelUrl = "https://elsewhere.example/gallery_dl-1.33.0-py3-none-any.whl")

        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertNull(sets.newest())
    }

    @Test
    fun `a failed check keeps the set already fetched`() = runBlocking {
        publish("gallery-dl", "1.33.0")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val before = sets.newest()!!

        pypiDown = true
        now += day
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        assertEquals(before, sets.newest())
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
    }

    @Test
    fun `an unchanged answer is asked about with If-None-Match and nothing more is fetched`() = runBlocking {
        publish("gallery-dl", "1.33.0")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        requests.clear()

        now += day
        assertEquals(EngineUpdater.Outcome.UP_TO_DATE, updater().check())

        assertEquals(listOf("/pypi/yt-dlp/json", "/pypi/gallery-dl/json"), paths())
        assertEquals("\"gallery-dl-1.33.0\"", requests.last().getHeader("If-None-Match"))
    }

    @Test
    fun `a package already kept is not fetched again for a newer set`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.0; extra == \"default\""))
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        requests.clear()
        compiled.clear()

        publish("gallery-dl", "1.33.0")
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        assertEquals(mapOf("yt-dlp" to "yt-dlp-2026.9.1.zip", "gallery-dl" to "gallery-dl-1.33.0.zip"), sets.newest()!!.files)
        assertEquals(listOf("gallery-dl-1.33.0.whl.download"), compiled)
        assertFalse(paths().any { it.contains("yt_dlp-2026.9.1") })
    }

    @Test
    fun `a pre-release named as the latest is not taken`() = runBlocking {
        publish("yt-dlp", "2026.9.1.dev0", requires = listOf("yt-dlp-ejs==0.8.0; extra == \"default\""))

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())
    }

    @Test
    fun `a cleartext HTTP wheel URL is refused when HTTPS is required`() = runBlocking {
        val wheelBytes = wheel("gallery-dl", "1.33.0")
        val httpsServer = startHttpsServer { request ->
            val path = request.path!!
            when (path) {
                "/pypi/yt-dlp/json" -> MockResponse().setBody(json(releases.getValue("yt-dlp").last()).toString())
                "/pypi/gallery-dl/json", "/pypi/gallery-dl/1.33.0/json" -> MockResponse().setBody(
                    json(
                        Release(
                            name = "gallery-dl",
                            version = "1.33.0",
                            wheel = wheelBytes,
                            wheelUrl = server.url("/files/gallery_dl-1.33.0-py3-none-any.whl").toString(),
                        ),
                    ).toString(),
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val result = updater(
                targetServer = httpsServer,
                client = httpsClient(),
                requireHttps = true,
                wheelHosts = setOf(server.hostName, httpsServer.hostName),
            ).check()
            assertEquals(EngineUpdater.Outcome.REFUSED, result)
            assertNull(sets.newest())
            assertTrue(sets.status.value.note!!.contains("HTTPS"))
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `a cross-host redirect during wheel download is blocked`() = runBlocking {
        val wheelBytes = wheel("gallery-dl", "1.33.0")
        val otherServer = startHttpsServer { MockResponse().setBody(Buffer().write(wheelBytes)) }
        val httpsServer = startHttpsServer { request ->
            val path = request.path!!
            when (path) {
                "/pypi/yt-dlp/json" -> MockResponse().setBody(json(releases.getValue("yt-dlp").last()).toString())
                "/pypi/gallery-dl/json", "/pypi/gallery-dl/1.33.0/json" -> MockResponse().setBody(
                    json(
                        Release(
                            name = "gallery-dl",
                            version = "1.33.0",
                            wheel = wheelBytes,
                            wheelUrl = request.requestUrl!!.resolve("/files/gallery_dl-1.33.0-py3-none-any.whl")!!.toString(),
                        ),
                    ).toString(),
                )
                "/files/gallery_dl-1.33.0-py3-none-any.whl" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "https://evil.example/gallery_dl-1.33.0-py3-none-any.whl")
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val result = updater(
                targetServer = httpsServer,
                client = httpsClient(),
                requireHttps = true,
                wheelHosts = setOf(httpsServer.hostName),
            ).check()
            assertEquals(EngineUpdater.Outcome.FAILED, result)
            assertNull(sets.newest())
            assertTrue(sets.status.value.note!!.contains("disallowed host"))
        } finally {
            httpsServer.shutdown()
            otherServer.shutdown()
        }
    }

    @Test
    fun `an HTTPS-to-HTTP downgrade redirect is blocked`() = runBlocking {
        val wheelBytes = wheel("gallery-dl", "1.33.0")
        val httpsServer = startHttpsServer { request ->
            val path = request.path!!
            when (path) {
                "/pypi/yt-dlp/json" -> MockResponse().setBody(json(releases.getValue("yt-dlp").last()).toString())
                "/pypi/gallery-dl/json", "/pypi/gallery-dl/1.33.0/json" -> MockResponse().setBody(
                    json(
                        Release(
                            name = "gallery-dl",
                            version = "1.33.0",
                            wheel = wheelBytes,
                            wheelUrl = request.requestUrl!!.resolve("/files/gallery_dl-1.33.0-py3-none-any.whl")!!.toString(),
                        ),
                    ).toString(),
                )
                "/files/gallery_dl-1.33.0-py3-none-any.whl" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", server.url("/files/gallery_dl-1.33.0-py3-none-any.whl").toString())
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val result = updater(
                targetServer = httpsServer,
                client = httpsClient(),
                requireHttps = true,
                wheelHosts = setOf(httpsServer.hostName, server.hostName),
            ).check()
            assertEquals(EngineUpdater.Outcome.FAILED, result)
            assertNull(sets.newest())
            assertTrue(sets.status.value.note!!.contains("insecure redirect"))
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `an allowlisted same-host HTTPS redirect succeeds`() = runBlocking {
        val wheelBytes = wheel("gallery-dl", "1.33.0")
        val httpsServer = startHttpsServer { request ->
            val path = request.path!!
            when (path) {
                "/pypi/yt-dlp/json" -> MockResponse().setBody(json(releases.getValue("yt-dlp").last()).toString())
                "/pypi/gallery-dl/json" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/pypi/gallery-dl/1.33.0/json")
                "/pypi/gallery-dl/1.33.0/json" -> MockResponse().setBody(
                    json(
                        Release(
                            name = "gallery-dl",
                            version = "1.33.0",
                            wheel = wheelBytes,
                            wheelUrl = request.requestUrl!!.resolve("/redirect/gallery_dl-1.33.0-py3-none-any.whl")!!.toString(),
                        ),
                    ).toString(),
                )
                "/redirect/gallery_dl-1.33.0-py3-none-any.whl" -> MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/files/gallery_dl-1.33.0-py3-none-any.whl")
                "/files/gallery_dl-1.33.0-py3-none-any.whl" -> MockResponse().setBody(Buffer().write(wheelBytes))
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            val result = updater(
                targetServer = httpsServer,
                client = httpsClient(),
                requireHttps = true,
                wheelHosts = setOf(httpsServer.hostName),
            ).check()
            assertEquals(EngineUpdater.Outcome.DOWNLOADED, result)
            assertEquals("1.33.0", sets.newest()!!.versions["gallery-dl"])
        } finally {
            httpsServer.shutdown()
        }
    }

    @Test
    fun `a wheel with an extra top-level module is rejected`() = runBlocking {
        val badWheel = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "requests/__init__.py" to "HIJACKED = True\n".toByteArray(),
                "gallery_dl-1.33.0.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.0", wheel = badWheel)

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
    }

    @Test
    fun `a wheel with nested dist-info metadata is rejected`() = runBlocking {
        val badWheel = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "gallery_dl/fake.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.0", wheel = badWheel)

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())
    }

    @Test
    fun `a wheel with a mismatched Name header is rejected and case-insensitive headers are accepted`() = runBlocking {
        val wrongName = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "gallery_dl-1.33.0.dist-info/METADATA" to "Name: some-other-pkg\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.0", wheel = wrongName)
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())

        val lowercaseHeaders = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.1'\n".toByteArray(),
                "gallery_dl-1.33.1.dist-info/METADATA" to "name: Gallery_DL\nversion: 1.33.1\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.1", wheel = lowercaseHeaders)
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertEquals("1.33.1", sets.newest()!!.versions["gallery-dl"])
    }

    @Test
    fun `a wheel with uppercase or versioned native binaries is refused`() = runBlocking {
        val uppercaseSo = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "gallery_dl/native.SO" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
                "gallery_dl-1.33.0.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.0", wheel = uppercaseSo)
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertNull(sets.newest())

        val versionedSo = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.1'\n".toByteArray(),
                "gallery_dl/libhelper.so.1" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
                "gallery_dl-1.33.1.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.1\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.1", wheel = versionedSo)
        now += day
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertNull(sets.newest())
    }

    @Test
    fun `a wheel with path traversal, backslash, or duplicate entry is rejected`() = runBlocking {
        val traversal = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "gallery_dl/../evil.py" to "x = 1\n".toByteArray(),
                "gallery_dl-1.33.0.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.0", wheel = traversal)
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        val backslash = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.1'\n".toByteArray(),
                "gallery_dl\\sub.py" to "x = 1\n".toByteArray(),
                "gallery_dl-1.33.1.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.1\n".toByteArray(),
            ),
        )
        publish("gallery-dl", "1.33.1", wheel = backslash)
        now += day
        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        assertNull(sets.newest())
    }

    @Test
    fun `a wheel exceeding uncompressed entry size limits is rejected`() = runBlocking {
        val bombBytes = ByteArray((EngineUpdater.MAX_WHEEL_ENTRY_BYTES + 1024).toInt())
        val bombWheel = customWheel(
            listOf(
                "gallery_dl/__init__.py" to "__version__ = '1.33.0'\n".toByteArray(),
                "gallery_dl/bomb.dat" to bombBytes,
                "gallery_dl-1.33.0.dist-info/METADATA" to "Name: gallery-dl\nVersion: 1.33.0\n".toByteArray(),
            ),
        )
        assertTrue("Deflated bomb should stay well below compressed wheel cap", bombWheel.size < EngineUpdater.MAX_WHEEL_BYTES)
        publish("gallery-dl", "1.33.0", wheel = bombWheel)

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())
        assertNull(sets.newest())
        assertEquals(emptyList<String>(), compiled)
    }

    @Test
    fun `check after APK upgrade where PyPI matches bundled returns UP_TO_DATE with no stale overlays kept`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.11.0"))

        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        val oldUpdater = EngineUpdater(
            sets = oldSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, oldUpdater.check())
        assertEquals(listOf("gallery-dl-1.33.0.zip", "yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())

        // APK upgrades so bundled matches PyPI's latest versions.
        val upgradedBundled = mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")
        val upgradedSets = EngineSets(dir, upgradedBundled, pythonVersion = "3.13", appVersionCode = 2)
        val upgradedUpdater = EngineUpdater(
            sets = upgradedSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        assertTrue(upgradedUpdater.isUpdateDue())
        assertEquals(EngineUpdater.Outcome.UP_TO_DATE, upgradedUpdater.check())
        assertNull(upgradedSets.newest())
        assertEquals(emptyList<String>(), keptFiles())
        assertTrue(upgradedSets.status.value.fromApp)
        assertEquals(upgradedBundled, upgradedSets.status.value.versions)
    }

    @Test
    fun `a previously skipped release is re-evaluated and downloaded after an APK upgrade satisfies its dependency`() = runBlocking {
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.40.0"))

        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        val oldUpdater = EngineUpdater(
            sets = oldSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )
        assertEquals(EngineUpdater.Outcome.REFUSED, oldUpdater.check())
        assertTrue(oldSets.isSkipped(bundled + ("gallery-dl" to "1.33.0")))

        // APK upgrades with a newer bundled requests library.
        installed["requests"] = "2.41.0"
        now += day
        val upgradedSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 2)
        val upgradedUpdater = EngineUpdater(
            sets = upgradedSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, upgradedUpdater.check())
        assertEquals("1.33.0", upgradedSets.newest()!!.versions["gallery-dl"])
        assertEquals("3.13", upgradedSets.newest()!!.pythonVersion)
    }

    @Test
    fun `a release refused for a newer Python is downloaded after an APK upgrades Python`() = runBlocking {
        publish("gallery-dl", "1.33.0", requiresPython = ">=3.14")

        val oldSets = EngineSets(dir, bundled, pythonVersion = "3.13", appVersionCode = 1)
        val oldUpdater = EngineUpdater(
            sets = oldSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )
        assertEquals(EngineUpdater.Outcome.REFUSED, oldUpdater.check())
        assertTrue(oldSets.isSkipped(bundled + ("gallery-dl" to "1.33.0")))

        now += day
        val upgradedSets = EngineSets(dir, bundled, pythonVersion = "3.14", appVersionCode = 2)
        val upgradedUpdater = EngineUpdater(
            sets = upgradedSets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, upgradedUpdater.check())
        assertEquals("1.33.0", upgradedSets.newest()!!.versions["gallery-dl"])
        assertEquals("3.14", upgradedSets.newest()!!.pythonVersion)
    }

    @Test
    fun `a refused gallery-dl does not block a compatible yt-dlp and yt-dlp-ejs update`() = runBlocking {
        publish("gallery-dl", "1.33.0", requiresPython = ">=3.14")
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.16"), set.versions)
        assertEquals(listOf("yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())
        assertTrue(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertTrue(sets.status.value.note!!.contains("yt-dlp 2026.9.1"))
        assertTrue(sets.status.value.note!!.contains("needs Python >=3.14"))

        // Next check with nothing new returns REFUSED without re-fetching wheels.
        requests.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertFalse(paths().any { it.startsWith("/files/") })
    }

    @Test
    fun `a refused yt-dlp does not block a compatible gallery-dl update and preserves previous yt-dlp`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        requests.clear()
        compiled.clear()

        // yt-dlp 2026.9.2 is refused, while gallery-dl 1.33.0 is compatible.
        publish("yt-dlp", "2026.9.2", requiresPython = ">=3.14", requires = listOf("yt-dlp-ejs==0.8.2; extra == \"default\""))
        publish("gallery-dl", "1.33.0")
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0"), set.versions)
        assertEquals(
            mapOf(
                "yt-dlp" to "yt-dlp-2026.9.1.zip",
                "yt-dlp-ejs" to "yt-dlp-ejs-0.8.1.zip",
                "gallery-dl" to "gallery-dl-1.33.0.zip",
            ),
            set.files,
        )
        assertEquals(listOf("gallery-dl-1.33.0.whl.download"), compiled)
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.2"))
        assertTrue(sets.status.value.note!!.contains("gallery-dl 1.33.0"))
        assertTrue(sets.status.value.note!!.contains("needs Python >=3.14"))
    }

    @Test
    fun `a refused yt-dlp-ejs blocks yt-dlp without downloading yt-dlp wheel while allowing gallery-dl`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1", requiresPython = ">=3.14")
        publish("gallery-dl", "1.33.0")

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.8.19", "yt-dlp-ejs" to "0.8.0", "gallery-dl" to "1.33.0"), set.versions)
        assertEquals(mapOf("gallery-dl" to "gallery-dl-1.33.0.zip"), set.files)
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
        assertEquals(listOf("gallery-dl-1.33.0.whl.download"), compiled)
        assertFalse(paths().any { it.contains("yt_dlp-2026.9.1") })
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertTrue(sets.status.value.note!!.contains("gallery-dl 1.33.0"))
        assertTrue(sets.status.value.note!!.contains("yt-dlp-ejs 0.8.1 needs Python >=3.14"))
    }

    @Test
    fun `a mid-run failure leaves zero leftover zip or tmp files on disk`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0", sha256 = "0".repeat(64))

        assertEquals(EngineUpdater.Outcome.FAILED, updater().check())

        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
    }

    @Test
    fun `a native binary in yt-dlp-ejs wheel cleans up staged yt-dlp tmp while allowing gallery-dl`() = runBlocking {
        val nativeEjs = customWheel(
            listOf(
                "yt_dlp_ejs/__init__.py" to "__version__ = '0.8.1'\n".toByteArray(),
                "yt_dlp_ejs/helper.so" to byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()),
                "yt_dlp_ejs-0.8.1.dist-info/METADATA" to "Name: yt-dlp-ejs\nVersion: 0.8.1\n".toByteArray(),
            ),
        )
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1", wheel = nativeEjs)
        publish("gallery-dl", "1.33.0")

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.8.19", "yt-dlp-ejs" to "0.8.0", "gallery-dl" to "1.33.0"), set.versions)
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertTrue(sets.status.value.note!!.contains("native code"))
    }

    /** Python with an engine from PyPI that never passes its self-test. */
    private val brokenPython = object : EngineRuntime {
        override fun use(files: List<File>) = Unit
        override fun drop() = Unit
        override fun status(): String = throw IllegalStateException("ImportError: broken on purpose")
    }

    @Test
    fun `a set that failed its check is not fetched again every day`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertNull(sets.activate(brokenPython))
        assertNull(sets.newest())

        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertEquals(emptyList<String>(), paths().filter { it.startsWith("/files/") })
        assertEquals(emptyList<String>(), compiled)

        // With yt-dlp's failed release still the latest, a new gallery-dl is fetched on its own immediately.
        publish("gallery-dl", "1.33.0")
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertEquals(bundled + ("gallery-dl" to "1.33.0"), sets.newest()!!.versions)
        assertEquals(listOf("gallery-dl-1.33.0.whl.download"), compiled)
    }

    /** Python runtime that reports healthy status except for units matching [brokenUnits]. */
    private fun runtimeWithFailures(
        brokenUnits: (Map<String, String>) -> Set<String>,
    ): EngineRuntime = object : EngineRuntime {
        private var inUse: List<File> = emptyList()
        override fun use(files: List<File>) {
            inUse = files
        }

        override fun drop() {
            inUse = emptyList()
        }

        override fun status(): String {
            val versions = bundled.toMutableMap()
            inUse.forEach { versions[it.name.substringBeforeLast('-')] = it.name.substringAfterLast('-').removeSuffix(".zip") }
            val failing = brokenUnits(versions)
            return JSONObject().apply {
                if ("yt-dlp" in failing) {
                    put("yt_dlp", JSONObject.NULL)
                    put("yt_dlp_ejs", JSONObject.NULL)
                    put("provider_registered", false)
                    put("yt_dlp_error", "ImportError: yt-dlp broken on purpose")
                } else {
                    put("yt_dlp", versions["yt-dlp"])
                    put("yt_dlp_ejs", versions["yt-dlp-ejs"])
                    put("provider_registered", true)
                }
                if ("gallery-dl" in failing) {
                    put("gallery_dl", JSONObject.NULL)
                    put("post_links_known", false)
                    put("gallery_dl_error", "ImportError: gallery-dl broken on purpose")
                } else {
                    put("gallery_dl", versions["gallery-dl"])
                    put("post_links_known", true)
                }
            }.toString()
        }
    }

    @Test
    fun `broken gallery-dl self-test skips only gallery-dl so healthy yt-dlp and newer yt-dlp still update`() = runBlocking {
        // Day 1: both yt-dlp 2026.9.1 and broken gallery-dl 1.33.0 ship together.
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())

        val python = runtimeWithFailures { versions ->
            if (versions["gallery-dl"] == "1.33.0") setOf("gallery-dl") else emptySet()
        }
        assertNull(sets.activate(python))
        assertTrue(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertFalse(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertEquals(emptyList<String>(), keptFiles())

        // Day 2: healthy yt-dlp + yt-dlp-ejs downloads while broken gallery-dl stays on bundled fallback.
        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val day2Set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.16"), day2Set.versions)
        assertEquals(listOf("yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())
        assertFalse(paths().any { it.contains("gallery_dl-1.33.0") })
        assertEquals(day2Set.id, sets.activate(python)!!.id)

        // Day 3: a newer yt-dlp 2026.9.2 ships while broken gallery-dl 1.33.0 is still latest on PyPI.
        publish("yt-dlp", "2026.9.2", requires = listOf("yt-dlp-ejs==0.8.2; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.2")
        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val day3Set = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.2", "yt-dlp-ejs" to "0.8.2", "gallery-dl" to "1.32.16"), day3Set.versions)
        assertFalse(paths().any { it.contains("gallery_dl-1.33.0") })
        assertEquals(day3Set.id, sets.activate(python)!!.id)
        assertFalse(keptFiles().any { it.endsWith(".tmp") })
    }

    @Test
    fun `unattributed two-unit crash recovers by splitting units on the next check`() = runBlocking {
        // Day 1: both units download together, then crash the process during checking (no JSON).
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertNull(sets.activate(brokenPython))
        assertTrue(sets.isSkipped(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.33.0")))
        assertFalse(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertEquals(emptyList<String>(), keptFiles())

        // Day 2: combined set is skipped, so updater splits and tries yt-dlp alone first.
        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val splitSet = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.16"), splitSet.versions)
        assertEquals(listOf("yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())
        assertFalse(paths().any { it.contains("gallery_dl-1.33.0") })

        // Suppose yt-dlp 2026.9.1 was the one crashing: solo failure infers yt-dlp unit skip.
        assertNull(sets.activate(brokenPython))
        assertTrue(sets.isUnitSkipped("yt-dlp", "2026.9.1"))
        assertFalse(sets.isUnitSkipped("gallery-dl", "1.33.0"))
        assertEquals(emptyList<String>(), keptFiles())

        // Day 3: yt-dlp 2026.9.1 is skipped, so healthy gallery-dl 1.33.0 is fetched and activated.
        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val gdlOnly = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.8.19", "yt-dlp-ejs" to "0.8.0", "gallery-dl" to "1.33.0"), gdlOnly.versions)
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
        assertFalse(paths().any { it.contains("yt_dlp-2026.9.1") })
        assertEquals(gdlOnly.id, sets.activate(runtimeWithFailures { emptySet() })!!.id)
    }

    @Test
    fun `unattributed two-unit crash where yt-dlp is healthy keeps yt-dlp and does not re-download gallery-dl on day 3`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0")
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertNull(sets.activate(brokenPython))

        // Day 2: splits to yt-dlp alone, which passes self-test.
        now += day
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        val ytOnly = sets.newest()!!
        assertEquals(mapOf("yt-dlp" to "2026.9.1", "yt-dlp-ejs" to "0.8.1", "gallery-dl" to "1.32.16"), ytOnly.versions)
        assertEquals(ytOnly.id, sets.activate(runtimeWithFailures { emptySet() })!!.id)

        // Day 3: combined set is still skipped and yt-dlp is already kept; returns REFUSED without downloading wheels.
        requests.clear()
        compiled.clear()
        now += day
        assertEquals(EngineUpdater.Outcome.REFUSED, updater().check())
        assertEquals(emptyList<String>(), paths().filter { it.startsWith("/files/") })
        assertEquals(emptyList<String>(), compiled)
        assertEquals(listOf("yt-dlp-2026.9.1.zip", "yt-dlp-ejs-0.8.1.zip"), keptFiles())
    }

    @Test
    fun `a NEW set marked BAD and pruned mid-check triggers re-plan and persists only existing zips`() = runBlocking {
        // Day 1: fetch a NEW set containing both yt-dlp and gallery-dl (not yet activated).
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.11.0"))
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertEquals(EngineSets.Status.NEW, sets.newest()!!.status)

        // Day 2: gallery-dl 1.33.1 is published; installedVersion triggers activate() which marks
        // the snapshotted NEW set BAD (due to gallery-dl 1.33.0) and prunes all its zips mid-check.
        publish("gallery-dl", "1.33.1", requires = listOf("requests>=2.11.0"))
        requests.clear()
        now += day
        var activatedMidCheck = false
        val midCheckUpdater = EngineUpdater(
            sets = sets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { name ->
                if (!activatedMidCheck) {
                    activatedMidCheck = true
                    sets.activate(runtimeWithFailures { versions ->
                        if (versions["gallery-dl"] == "1.33.0") setOf("gallery-dl") else emptySet()
                    })
                }
                installed[name]
            },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        val outcome = midCheckUpdater.check()

        assertTrue(activatedMidCheck)
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, outcome)
        val persisted = sets.newest()!!
        assertEquals("2026.9.1", persisted.versions["yt-dlp"])
        assertEquals("0.8.1", persisted.versions["yt-dlp-ejs"])
        assertEquals("1.33.1", persisted.versions["gallery-dl"])
        for ((pkg, fileName) in persisted.files) {
            assertTrue("Persisted file $fileName for $pkg must exist on disk", File(dir, fileName).isFile)
        }
        assertEquals(1, paths().count { it == "/pypi/gallery-dl/1.33.1/json" })
    }

    @Test
    fun `overlapping updateIfDue and check calls serialize without collisions and waiting updateIfDue returns NOT_DUE`() = runBlocking {
        publish("gallery-dl", "1.33.0")
        val enteredCompile = CountDownLatch(1)
        val releaseCompile = CountDownLatch(1)
        val compileCalls = AtomicInteger(0)
        val inCompile = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        val u = EngineUpdater(
            sets = sets,
            compile = { wheel, out, _ ->
                val active = inCompile.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, ::maxOf)
                try {
                    if (compileCalls.incrementAndGet() == 1) {
                        enteredCompile.countDown()
                        assertTrue(releaseCompile.await(5, TimeUnit.SECONDS))
                    }
                    wheel.copyTo(out, overwrite = true)
                } finally {
                    inCompile.decrementAndGet()
                }
            },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        val first = async(Dispatchers.Default) { u.updateIfDue() }
        assertTrue("First updateIfDue should reach compile", enteredCompile.await(5, TimeUnit.SECONDS))

        val checkedAtWhenSecondReturned = AtomicLong(-1L)
        val secondEntered = CountDownLatch(1)
        val overlappingCheck = async(Dispatchers.Default) { u.check() }
        val secondUpdateIfDue = async(Dispatchers.Default) {
            secondEntered.countDown()
            u.updateIfDue().also { checkedAtWhenSecondReturned.set(sets.checkedAt()) }
        }
        assertTrue(secondEntered.await(5, TimeUnit.SECONDS))

        releaseCompile.countDown()

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, first.await())
        assertEquals(EngineUpdater.Outcome.UP_TO_DATE, overlappingCheck.await())
        assertEquals(EngineUpdater.Outcome.NOT_DUE, secondUpdateIfDue.await())
        assertEquals("Waiting updateIfDue must not return before first check finishes", now, checkedAtWhenSecondReturned.get())
        assertEquals("Calls must serialize so compile never runs concurrently", 1, maxConcurrent.get())
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
    }

    @Test
    fun `mid-check activate pruning a fallback unit recovers via re-plan instead of returning FAILED`() = runBlocking {
        // Day 1: fetch a NEW set with gallery-dl 1.33.0 (not yet activated).
        publish("gallery-dl", "1.33.0", requires = listOf("requests>=2.11.0"))
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, updater().check())
        assertEquals(EngineSets.Status.NEW, sets.newest()!!.status)

        // Day 2: gallery-dl 1.33.1 requires a newer requests version (so it will be Refused and fall back
        // to the snapshotted gallery-dl 1.33.0), while installedVersion triggers activate() which marks
        // gallery-dl 1.33.0 BAD and deletes its zip mid-check.
        publish("gallery-dl", "1.33.1", requires = listOf("requests>=2.99.0"))
        now += day
        var activated = false
        val midCheckUpdater = EngineUpdater(
            sets = sets,
            compile = { wheel, out, _ -> wheel.copyTo(out, overwrite = true) },
            installedVersion = { name ->
                if (!activated) {
                    activated = true
                    sets.activate(brokenPython)
                }
                installed[name]
            },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        val outcome = midCheckUpdater.check()

        assertTrue(activated)
        assertEquals(EngineUpdater.Outcome.REFUSED, outcome)
        assertNull(sets.newest())
        assertEquals(emptyList<String>(), keptFiles())
    }

    @Test
    fun `a check cancelled part-way releases the lock and deletes its temporary files`() = runBlocking {
        publish("yt-dlp", "2026.9.1", requires = listOf("yt-dlp-ejs==0.8.1; extra == \"default\""))
        publish("yt-dlp-ejs", "0.8.1")
        publish("gallery-dl", "1.33.0")

        val enteredSecondCompile = CountDownLatch(1)
        val releaseSecondCompile = CountDownLatch(1)
        val compileCount = AtomicInteger(0)

        val u = EngineUpdater(
            sets = sets,
            compile = { wheel, out, _ ->
                if (compileCount.incrementAndGet() == 2) {
                    enteredSecondCompile.countDown()
                    assertTrue(releaseSecondCompile.await(5, TimeUnit.SECONDS))
                }
                wheel.copyTo(out, overwrite = true)
            },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        var caughtCancellation = false
        val job = launch(Dispatchers.Default) {
            try {
                u.check()
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }
        assertTrue(enteredSecondCompile.await(5, TimeUnit.SECONDS))
        job.cancel()
        releaseSecondCompile.countDown()
        job.join()

        assertTrue("Cancelled check must propagate CancellationException", caughtCancellation)
        assertNull("Cancelled check must not persist a set", sets.newest())
        assertEquals("Cancelled check must delete all temp files", emptyList<String>(), keptFiles())

        // Lock must have been released so a subsequent check succeeds immediately.
        assertEquals(EngineUpdater.Outcome.DOWNLOADED, u.check())
        assertEquals("2026.9.1", sets.newest()!!.versions["yt-dlp"])
        assertEquals("1.33.0", sets.newest()!!.versions["gallery-dl"])
    }

    @Test
    fun `crash-left temporary files are cleaned up while in-flight temporary files are never pruned`() = runBlocking {
        publish("gallery-dl", "1.33.0")
        val crashedTmp = File(dir, "yt-dlp-2026.9.0.zip.tmp").apply { writeText("crashed") }
        val crashedDownload = File(dir, "yt-dlp-2026.9.0.whl.download").apply { writeText("crashed") }
        val crashedDir = File(dir, "staging-crashed").apply {
            mkdirs()
            File(this, "yt-dlp-2026.9.0.zip.tmp").writeText("crashed")
        }

        var prunedDuringCompile = false
        val u = EngineUpdater(
            sets = sets,
            compile = { wheel, out, _ ->
                // Simulate a concurrent activate()/pruneSuperseded() while staging is in flight.
                sets.pruneSuperseded()
                prunedDuringCompile = true
                assertTrue("In-flight wheel temp file must not be pruned", wheel.isFile)
                wheel.copyTo(out, overwrite = true)
                sets.pruneSuperseded()
                assertTrue("In-flight compiled temp file must not be pruned", out.isFile)
            },
            installedVersion = { installed[it] },
            client = OkHttpClient.Builder().build(),
            pypi = server.url("/"),
            wheelHosts = setOf(server.hostName),
            clock = { now },
            requireHttps = false,
        )

        assertEquals(EngineUpdater.Outcome.DOWNLOADED, u.check())
        assertTrue(prunedDuringCompile)
        assertFalse("Crash-left .zip.tmp must be cleaned up", crashedTmp.exists())
        assertFalse("Crash-left .whl.download must be cleaned up", crashedDownload.exists())
        assertFalse("Crash-left staging directory must be cleaned up", crashedDir.exists())
        assertEquals(listOf("gallery-dl-1.33.0.zip"), keptFiles())
    }

    private companion object {
        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
