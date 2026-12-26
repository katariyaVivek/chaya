package com.chaya.app.plugins

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The walls of the box in a real WebView, against plugins written to get out of it. */
@RunWith(AndroidJUnit4::class)
class PluginBoxOnDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** What `Pages.answer` gives for a page whose text is [text]. */
    private fun page(text: String): ByteArray {
        val about = """{"status":200,"reason":"OK","headers":{"Content-Type":"text/plain"},"url":"https://example.org/"}""".toByteArray()
        return byteArrayOf(0, 0, 0, about.size.toByte()) + about + text.toByteArray()
    }

    private fun plugin(search: String, before: String = "") = """
from novaprinter import prettyPrinter
$before
def told(what):
    prettyPrinter({'name': str(what), 'link': 'magnet:?xt=1', 'size': 1, 'seeds': 1})
def attempt(name, what):
    try:
        told(name + ' GOT ' + str(what())[:200])
    except BaseException as error:
        told(name + ' no: ' + type(error).__name__)
class moonsite:
    def search(self, what):
${search.trimIndent().prependIndent("        ")}
"""

    private fun run(box: PluginBox, source: String, pages: (String) -> ByteArray = { ByteArray(4) }): Pair<List<String>, String?> {
        val said = box.run("moonsite", source, "big moon", pages)
        Log.i("PluginBoxOnDeviceTest", said.take(3000))
        val answer = JSONObject(said)
        val rows = answer.getJSONArray("rows")
        return (0 until rows.length()).map { rows.getJSONObject(it).getString("name") } to if (answer.isNull("over")) null else answer.getString("over")
    }

    @Test
    fun aPluginFindsWhatItsPageSays() {
        val asked = CopyOnWriteArrayList<String>()
        val (names, over) = run(PluginBox(context), plugin("told(retrieve_url('https://example.org/?q=' + what))", "from helpers import retrieve_url")) {
            asked += JSONObject(it).getString("url")
            page("Moon \u00e9")
        }
        assertNull(over)
        assertEquals(listOf("Moon \u00e9"), names)
        assertEquals(listOf("https://example.org/?q=big%20moon"), asked)
    }

    /** From Python and from the JavaScript under it: a plugin may take its worker over whole. */
    @Test
    fun aPluginReachesNoFileNoServerAndNoApp() {
        val secret = File(context.filesDir, "secret.txt").apply { writeText("a secret") }
        MockWebServer().use { server ->
            server.start()
            val source = plugin(
                """
                attempt('file', lambda: open('${secret.absolutePath}').read())
                attempt('folder', lambda: os.listdir('${context.filesDir.absolutePath}'))
                attempt('program', lambda: subprocess.run(['id'], capture_output=True).stdout)
                attempt('java', lambda: __import__('java'))
                attempt('socket', lambda: socket.create_connection(('127.0.0.1', ${server.port}), 2).send(b'GET / HTTP/1.0\r\n\r\n'))
                attempt('sleep', lambda: time.sleep(0.2))
                worker = _chaya.tell.constructor.constructor if hasattr(_chaya.tell, 'constructor') else None
                attempt('script', lambda: worker("return typeof importScripts")())
                attempt('get', lambda: worker("const x = new XMLHttpRequest(); x.open('GET', 'http://127.0.0.1:${server.port}/', false); x.send(); return x.status")())
                attempt('own', lambda: worker("const x = new XMLHttpRequest(); x.open('GET', '${PluginBox.ORIGIN}/secret.txt', false); x.send(); return x.status + x.responseText")())
                attempt('app', lambda: worker("return typeof chayaPlugins")())
                """,
                "import os, socket, subprocess, time, _chaya",
            )
            val (names, over) = run(PluginBox(context), source)
            assertNull(over)
            val got = names.filter { " GOT " in it }.map { it.substringBefore(" GOT ") }
            assertEquals(names.toString(), listOf("sleep"), got - "socket")
            assertEquals("Something left the box", 0, server.requestCount)
        }
        secret.delete()
    }

    @Test
    fun aPluginThatNeverEndsIsEndedAndTheNextOneRuns() {
        val box = PluginBox(context, searchMillis = 2_000)
        val (names, over) = run(box, plugin("told('Moon')\nwhile True: pass"))
        assertEquals(listOf("Moon") to "late", names to over)
        assertEquals(listOf("Stars") to null, run(box, plugin("told('Stars')")))
    }

    @Test
    fun aPluginThatTakesAllTheMemoryIsOverAndTheNextOneRuns() {
        val box = PluginBox(context)
        val (_, over) = run(box, plugin("kept = []\nwhile True: kept.append(bytes(10_000_000))"))
        assertTrue(over.toString(), over != null)
        assertEquals(listOf("Stars") to null, run(box, plugin("told('Stars')")))
    }

    @Test
    fun onePluginDoesNotHearAnother() {
        val box = PluginBox(context)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val runs = listOf("One", "Two", "Three").map { name ->
                pool.submit<Pair<List<String>, String?>> {
                    run(box, plugin("told(retrieve_url('https://example.org/'))", "from helpers import retrieve_url")) { page(name) }
                }
            }
            assertEquals(listOf("One", "Two", "Three"), runs.map { it.get(90, TimeUnit.SECONDS).first.single() })
        } finally {
            pool.shutdownNow()
        }
    }
}
