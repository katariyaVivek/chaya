package com.chaya.app.plugins

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One search by one plugin: what it told so far, and whether it is over. Told from the page's thread, waited for on another. */
internal class PluginRun(val id: String, val plugin: JSONObject, val pages: (String) -> ByteArray) {
    private enum class Stage { STARTING, SEARCHING, OVER }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var stage = Stage.STARTING
    private val rows = JSONArray()
    private var why: Any? = null

    /** What the plugin's worker says: anything at all may be in it. */
    fun hear(said: String) = lock.withLock {
        val told = try {
            if (said.length > LONGEST_ROW || !isFlat(said)) null else JSONObject(said)
        } catch (_: JSONException) {
            null
        }
        when {
            stage == Stage.OVER -> Unit
            told == null -> end("It said what no plugin says")
            told.has("over") -> end(told.opt("over"))
            told.has("row") -> {
                told.optJSONObject("row")?.let(rows::put)
                if (rows.length() >= MOST_ROWS) end(null)
            }
            told.has("started") && stage == Stage.STARTING -> move(Stage.SEARCHING)
        }
    }

    /** Ends it, [why] being null when the plugin came to its own end. */
    fun end(why: Any?) = lock.withLock {
        if (stage != Stage.OVER) {
            this.why = why
            move(Stage.OVER)
        }
    }

    private fun move(to: Stage) {
        stage = to
        changed.signalAll()
    }

    /** Waits for the plugin to start, then to end; what it told by then, as `plugins._Boxed` reads it. */
    fun await(startMillis: Long, searchMillis: Long): String = lock.withLock {
        waitWhile(startMillis) { stage == Stage.STARTING }
        waitWhile(searchMillis) { stage == Stage.SEARCHING }
        end("late")
        JSONObject().put("rows", rows).put("over", why ?: JSONObject.NULL).toString()
    }

    private fun waitWhile(millis: Long, so: () -> Boolean) {
        var left = TimeUnit.MILLISECONDS.toNanos(millis)
        while (so() && left > 0) left = changed.awaitNanos(left)
    }

    companion object {
        /** As many as the engine takes (`plugins.MOST_ROWS`). */
        const val MOST_ROWS = 500
        const val LONGEST_ROW = 32_000

        /**
         * Whether [said] holds a row at most, and nothing in that: all `runner.py` says. Told before it is read, as reading
         * JSON nested thousands deep would end the app (StackOverflowError).
         */
        internal fun isFlat(said: String): Boolean {
            var depth = 0
            var isWord = false
            var isEscaped = false
            for (letter in said) {
                when {
                    isEscaped -> isEscaped = false
                    isWord -> if (letter == '\\') isEscaped = true else if (letter == '"') isWord = false
                    letter == '"' -> isWord = true
                    letter == '{' -> if (++depth > 2) return false
                    letter == '}' -> depth--
                    // Lists, and what Android's reader takes besides JSON: 'words' and remarks, where a quote opens nothing
                    letter in "['#/\\" -> return false
                }
            }
            return true
        }
    }
}

/**
 * Runs search plugins, programs strangers wrote, where they can reach nothing of the person's. A plugin runs in Python
 * compiled to WebAssembly (`assets/plugins`), in a worker of a hidden page of its own, in the process Android gives web
 * pages: one with no permission, no file of Chaya's and no way to another app.
 *
 * Every address the page asks for is answered here ([answerTo]): its own few files, and pages the plugin wants, which the
 * engine fetches or refuses ([run]'s `pages`). Nothing else is answered, and the page's own rules ([RULES]) refuse even to
 * ask. So a plugin that took the whole page over would still have only that. A plugin that does not end is ended.
 */
class PluginBox(
    context: Context,
    private val startMillis: Long = 30_000,
    private val searchMillis: Long = 20_000,
) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val runs = ConcurrentHashMap<String, PluginRun>()

    /** Each takes some 50 MB. */
    private val room = Semaphore(MOST_AT_ONCE, true)

    /** The hidden page, there only while a plugin runs. Main thread only, as the two below. */
    private var page: WebView? = null
    private var isLoaded = false
    private val waiting = mutableListOf<PluginRun>()

    /**
     * Runs the plugin [name], whose program is [source], for [query], and waits for it: never on the main thread. [pages]
     * is asked for each page it wants, from another thread. The answer is JSON (`plugins._Boxed`). Never throws.
     */
    fun run(name: String, source: String, query: String, pages: (String) -> ByteArray): String {
        val plugin = JSONObject().put("name", name).put("source", source).put("query", query)
        val run = PluginRun(UUID.randomUUID().toString(), plugin, pages)
        if (!room.tryAcquire(startMillis + searchMillis, TimeUnit.MILLISECONDS)) {
            run.end("late")
            return run.await(0, 0)
        }
        try {
            runs[run.id] = run
            main.post { start(run) }
            return run.await(startMillis, searchMillis)
        } finally {
            runs.remove(run.id)
            main.post { stop(run) }
            room.release()
        }
    }

    /** Whether this phone's WebView can be a box. An older one runs no plugin, rather than one unboxed. */
    fun isPossible(): Boolean = try {
        isNewEnough(WebSettings.getDefaultUserAgent(appContext)) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    } catch (_: RuntimeException) {
        // No WebView on this phone, or one being updated
        false
    }

    private fun start(run: PluginRun) {
        // Given up before it began
        if (!runs.containsKey(run.id)) return
        try {
            val page = page ?: open().also { page = it }
            if (isLoaded) tell(page, run) else waiting += run
        } catch (e: RuntimeException) {
            // No WebView on this phone, or one being updated
            run.end("The plugin box could not be opened: ${e.message}")
        }
    }

    private fun tell(page: WebView, run: PluginRun) {
        page.evaluateJavascript("start(${JSONObject.quote(run.id)}, ${run.plugin})", null)
    }

    private fun stop(run: PluginRun) {
        waiting -= run
        val page = page ?: return
        page.evaluateJavascript("stop(${JSONObject.quote(run.id)})", null)
        if (runs.isEmpty()) close()
    }

    private fun close() {
        page?.destroy()
        page = null
        isLoaded = false
    }

    // Nothing in the page is a stranger's: a plugin is in a worker of it, under [RULES]
    @SuppressLint("SetJavaScriptEnabled")
    private fun open(): WebView {
        if (!isPossible()) throw UnsupportedOperationException("This phone's WebView is too old")
        return WebView(appContext).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            // Reaches the page alone: a worker has no `window`
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(this, "chayaPlugins", setOf(ORIGIN)) { _, message, _, isMainFrame, _ ->
                    val said = runCatching { JSONObject(message.data.orEmpty()) }.getOrNull()
                    if (isMainFrame && said != null) runs[said.optString("run")]?.hear(said.optString("said"))
                }
            }
            webViewClient = Client()
            loadUrl("$ORIGIN/box.html")
        }
    }

    private inner class Client : WebViewClient() {
        // Never null, which would send the request to the internet
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
            answerTo(request.method, request.url.toString())

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

        override fun onPageFinished(view: WebView, url: String) {
            if (view !== page || isLoaded) return
            isLoaded = true
            waiting.forEach { tell(view, it) }
            waiting.clear()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === page) {
                close()
                waiting.clear()
                runs.values.forEach { it.end("Its process ended") }
            } else {
                view.destroy()
            }
            return true
        }
    }

    /** What the page is given for [url]: one of its own files, a page a running plugin asks for, or nothing. */
    internal fun answerTo(method: String, url: String): WebResourceResponse {
        val path = url.removePrefix("$ORIGIN/")
        if (method != "GET" || path == url) return refusal()
        if (path.startsWith(ASK)) {
            val run = runs[path.removePrefix(ASK).substringBefore('?')] ?: return refusal()
            val asked = Uri.decode(path.substringAfter('?', ""))
            // Fetched as it is read: this method holds up every other request while it runs
            return response(200, "application/octet-stream", FetchedPage { run.pages(asked) })
        }
        val type = FILES[path] ?: return refusal()
        return try {
            response(200, type, appContext.assets.open("plugins/$path"))
        } catch (_: IOException) {
            refusal()
        }
    }

    private fun refusal() = response(403, "text/plain", ByteArrayInputStream(ByteArray(0)))

    private fun response(status: Int, type: String, body: InputStream) = WebResourceResponse(
        type, if (type.startsWith("text/")) "utf-8" else null, status, if (status == 200) "OK" else "Forbidden",
        mapOf("Content-Security-Policy" to RULES, "X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"),
        body,
    )

    /** A page that is fetched when it is first read. */
    private class FetchedPage(fetch: () -> ByteArray) : InputStream() {
        private val page by lazy {
            ByteArrayInputStream(try {
                fetch()
            } catch (_: RuntimeException) {
                // The engine answers everything; without its answer the plugin is told of none
                ByteArray(4)
            })
        }

        override fun read(): Int = page.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = page.read(b, off, len)

        // Not known before it is fetched, and asked before
        override fun available(): Int = 0
    }

    internal companion object {
        fun isNewEnough(userAgent: String): Boolean =
            (Regex("Chrome/(\\d+)").find(userAgent)?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= OLDEST_CHROME

        /** Nobody's address, on the internet or off it: `.invalid` never is one. */
        const val ORIGIN = "https://plugins.chaya.invalid"
        const val ASK = "ask/"
        const val MOST_AT_ONCE = 3

        /** The oldest browser the box's Python is made for (pyodide.org, "Supported browsers"). */
        const val OLDEST_CHROME = 112

        /** What the page and its workers may do: run these files and WebAssembly, and ask this address. */
        const val RULES = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; worker-src 'self'; connect-src 'self'; " +
            "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

        val FILES = mapOf(
            "box.html" to "text/html",
            "box.js" to "text/javascript",
            "worker.js" to "text/javascript",
            "runner.py" to "text/plain",
            "pyodide/pyodide.mjs" to "text/javascript",
            "pyodide/pyodide.asm.mjs" to "text/javascript",
            "pyodide/pyodide.asm.wasm" to "application/wasm",
            "pyodide/python_stdlib.zip" to "application/zip",
        )
    }
}
