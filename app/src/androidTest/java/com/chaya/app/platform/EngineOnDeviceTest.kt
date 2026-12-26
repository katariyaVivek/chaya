package com.chaya.app.platform

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.chaya.app.LiveNetwork
import com.chaya.app.filesearch.FileQuery
import com.chaya.app.filesearch.FileSource
import com.chaya.app.filesearch.FoundAs
import com.chaya.app.filesearch.SearchKind
import com.chaya.app.filesearch.SiteState
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress

/**
 * The engine on a real Android: Python starting, yt-dlp importing, the QuickJS engine running yt-dlp's
 * solver scripts, and a lookup going through yt-dlp over a real socket. Numbers worth knowing (how long the
 * solver takes, how much memory it touches) go to logcat under the tag ChayaDevice.
 */
@RunWith(AndroidJUnit4::class)
class EngineOnDeviceTest {

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun python(): Python {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        return Python.getInstance()
    }

    private fun selftest(function: String): JSONObject =
        JSONObject(python().getModule("chaya_engine.selftest").callAttr(function).toString())

    private fun log(message: String) = Log.i(TAG, message)

    /** Peak resident memory of this process so far, in kilobytes; the engine's share shows as the change. */
    private fun peakMemoryKb(): Long =
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith("VmHWM:") }
            ?.filter { it.isDigit() }
            ?.toLongOrNull() ?: -1

    // ---- Python and yt-dlp ---- //

    @Test
    fun pythonStartsAndYtDlpAndItsSolverProviderAreInPlace() {
        val started = System.nanoTime()
        val status = selftest("status")
        log("engine status: $status (first Python call took ${(System.nanoTime() - started) / 1_000_000} ms)")

        assertTrue(status.getString("yt_dlp").startsWith("20"))
        assertTrue(status.getString("yt_dlp_ejs").isNotEmpty())
        assertTrue("the solver provider is not registered", status.getBoolean("provider_registered"))
        assertTrue(status.getString("gallery_dl").isNotEmpty())
        assertTrue("gallery-dl does not know post links", status.getBoolean("post_links_known"))
    }

    @Test
    fun aFileIsFoundByItsNameThroughTheEnginesSearch() {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = if (request.path.orEmpty().startsWith("/eyedex")) {
                    MockResponse().setHeader("Content-Type", "text/html").setBody(eyedexPage(server.url("/music/Beethoven%20Symphony%205.mp3").toString()))
                } else {
                    MockResponse().setResponseCode(206).setHeader("Content-Type", "audio/mpeg")
                        .setHeader("Content-Range", "bytes 0-0/2048").setBody("x")
                }
            }
            val search = python().getModule("chaya_engine.search")
            val address = search["EYEDEX"]
            val onTheInternet = search["_on_the_internet"]
            try {
                search.put("EYEDEX", server.url("/eyedex").toString())
                // The search never asks a server on this device, which this one is
                search.put("_on_the_internet", python().builtins["bool"])
                val found = runBlocking { PlatformEngine(context).find(FileSource.EYEDEX, FileQuery("beethovn symphony", SearchKind.AUDIO)) }
                assertEquals(listOf("Beethoven Symphony 5.mp3"), found.map { it.name })
                assertEquals(2048L, found.single().sizeBytes)
            } finally {
                search.put("EYEDEX", address)
                search.put("_on_the_internet", onTheInternet)
            }
        }
    }

    /** The phone's Python fetches a plugin, has the box run it, and gives it its page, all from a server on this device. */
    @Test
    fun aSearchPluginIsRunInItsBox() {
        MockWebServer().use { server ->
            // By number: "localhost" is not a site's address
            val site = "http://127.0.0.1:${server.port}/"
            val plugin = """
                from helpers import retrieve_url
                from novaprinter import prettyPrinter
                class moonsite(object):
                    def search(self, what, cat='all'):
                        name, link = retrieve_url('$site?q=' + what).split('|')
                        prettyPrinter({'name': name, 'link': link, 'size': '2 KB', 'seeds': '3', 'leech': '1', 'engine_url': '$site'})
            """.trimIndent()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                    .setBody(if (request.path == "/moonsite.py") plugin else "Moon &amp; stars|magnet:?xt=urn:btih:${"ab".repeat(20)}")
            }
            val plugins = python().getModule("chaya_engine.plugins")
            val onGitHub = plugins["_raw"]
            val search = python().getModule("chaya_engine.search")
            val onTheInternet = search["_on_the_internet"]
            try {
                // Plugins come from GitHub alone, which this server is not
                plugins.put("_raw", python().builtins["str"])
                // Nor is it given a page of a server on this device
                search.put("_on_the_internet", python().builtins["bool"])
                val engine = PlatformEngine(context)
                val address = "${site}moonsite.py"
                assertEquals(mapOf(address to SiteState.Plugin), runBlocking { engine.read(listOf(address)) })
                val found = runBlocking { engine.find(FileSource.MINE, FileQuery("moon", sites = listOf(address))) }.single()
                assertEquals(listOf("Moon & stars", FoundAs.TORRENT, 2048L, 3), listOf(found.name, found.foundAs, found.sizeBytes, found.seeds))
                assertEquals(emptyMap<String, SiteState>(), runBlocking { engine.read(emptyList()) })
            } finally {
                plugins.put("_raw", onGitHub)
                search.put("_on_the_internet", onTheInternet)
            }
        }
    }

    @Test
    fun whatIsRememberedOfASiteIsFoundWithoutAskingIt() {
        MockWebServer().use { server ->
            // By number: "localhost" is no address of a site, so it is not taken for one
            val here = InetAddress.getByName("127.0.0.1")
            server.start(here, 0)
            val site = "http://127.0.0.1:${server.port}/"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path == "/") MockResponse().setHeader("Content-Type", "text/html").setBody("<a href='/moon-garden'>The moon garden</a>")
                    else MockResponse().setResponseCode(404)
            }
            val search = python().getModule("chaya_engine.search")
            val onTheInternet = search["_on_the_internet"]
            try {
                search.put("_on_the_internet", python().builtins["bool"])
                val engine = PlatformEngine(context)
                runBlocking { engine.read(listOf(site)) }
                val asked = server.requestCount
                val found = runBlocking { engine.known(FileQuery("mon gardn", sites = listOf(site))) }.single()
                assertEquals(listOf("The moon garden", FoundAs.PAGE, FileSource.MINE), listOf(found.name, found.foundAs, found.source))
                assertEquals(asked, server.requestCount)
                runBlocking { engine.read(emptyList()) }
            } finally {
                search.put("_on_the_internet", onTheInternet)
            }
        }
    }

    @Test
    fun aDirectVideoLinkIsFoundThroughYtDlpOverARealSocket() {
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse()
                            .setHeader("Content-Type", "video/mp4")
                            .setHeader("Content-Length", "2048")
                            .setBody(Buffer().write(ByteArray(2048)))
                }
                server.start()
                val url = server.url("/clips/zoo.mp4").toString()

                val media = PlatformEngine(context).extract(url)

                val format = media.formats.single()
                assertEquals(url, format.url)
                assertEquals("mp4", format.ext)
                assertTrue("a direct link is a complete file", format.isCompleteFile)
            }
        }
    }

    @Test
    fun aLinkYtDlpCannotUseComesBackAsAnExplainedFailure() {
        runBlocking {
            MockWebServer().use { server ->
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse().setResponseCode(404).setBody("gone")
                }
                server.start()

                val failure = runCatching { PlatformEngine(context).extract(server.url("/missing").toString()) }
                    .exceptionOrNull()

                assertTrue("expected a PlatformException, got $failure", failure is PlatformException)
                log("a dead link comes back as: ${(failure as PlatformException).kind} / ${failure.detail}")
            }
        }
    }

    /** An ordinary page is anyone's, so reading one never asks this phone or its network: here, a server on the phone. */
    @Test
    fun aPageOnTheOwnNetworkIsNotRead() {
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                val failure = runCatching { PlatformEngine(context).extract(server.url("/story").toString(), page = true) }
                    .exceptionOrNull()

                assertTrue("expected a PlatformException, got $failure", failure is PlatformException)
                assertTrue("the engine itself works", (failure as PlatformException).kind != PlatformException.Kind.ENGINE)
                assertEquals(0, server.requestCount)
                log("a page on this phone comes back as: ${failure.kind} / ${failure.detail}")
            }
        }
    }

    // ---- the embedded JavaScript engine ---- //

    @Test
    fun theEmbeddedJavaScriptEngineRunsScriptsAndCapturesConsoleLog() {
        assertEquals("hello\na b\n", JsSolver.run("console.log('hello'); console.log('a', 'b');"))
    }

    @Test
    fun modernJavaScriptWorksInTheEmbeddedEngine() {
        val printed = JsSolver.run(
            """
            class Box { #v = 41; get() { return this.#v + 1; } }
            const o = { a: { b: [1, 2, 3] } };
            console.log(JSON.stringify({
              n: new Box().get(),
              last: o?.a?.b.at(-1),
              big: (2n ** 64n).toString(),
              joined: [...'ab'].join('-'),
            }));
            """.trimIndent(),
        )

        assertEquals("""{"n":42,"last":3,"big":"18446744073709551616","joined":"a-b"}""" + "\n", printed)
    }

    @Test
    fun aScriptThatThrowsSurfacesAsAnException() {
        assertThrows(Exception::class.java) { JsSolver.run("throw new Error('boom')") }
    }

    @Test
    fun aScriptCanBeRunAgainAndAgain() {
        repeat(5) { assertEquals("$it\n", JsSolver.run("console.log('$it')")) }
    }

    // ---- yt-dlp's solver, in that engine ---- //

    @Test
    fun ytDlpsRealSolverScriptsRunInTheEmbeddedEngine() {
        val result = selftest("solver_check")
        log("solver bundle check: $result")

        assertTrue("answer: $result", result.getString("type") in setOf("result", "error"))
        assertTrue(result.getLong("millis") < 60_000)
    }

    @LiveNetwork
    @Test
    fun theSolverPreprocessesTheCurrentYouTubePlayerInReasonableTime() {
        val memoryBefore = peakMemoryKb()
        val result = selftest("player_benchmark")
        log("player benchmark: $result; peak memory $memoryBefore kB -> ${peakMemoryKb()} kB")

        assertTrue("answer: $result", result.getString("type") in setOf("result", "error"))
        // Generous: tells a hung engine from a slow one. The number itself is what we want to see.
        assertTrue("took ${result.getLong("millis")} ms", result.getLong("millis") < 180_000)
    }

    /** Eyedex's table of results, listing the file at [address]. */
    private fun eyedexPage(address: String): String =
        "<table><tr><th>File</th></tr><tr><td></td><th scope=\"row\"><a href='/groups/1'>server</a></th>" +
            "<td><a href='${address.substringBeforeLast('/')}'>folder</a></td><td><a href='$address'>file</a></td><td>1 MB</td></tr></table>"

    private companion object {
        const val TAG = "ChayaDevice"
    }
}
