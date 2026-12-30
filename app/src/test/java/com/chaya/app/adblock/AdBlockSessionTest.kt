package com.chaya.app.adblock

import android.net.Uri
import android.webkit.WebResourceRequest
import com.chaya.app.adblock.NavigationGuard.Verdict.ALLOW
import com.chaya.app.adblock.NavigationGuard.Verdict.BLOCK_AND_OFFER
import com.chaya.app.adblock.NavigationGuard.Verdict.BLOCK_QUIETLY
import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.adblock.engine.RequestType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** One browser view's ad blocking: the page it judges by, the person's switches, the count, the page script. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdBlockSessionTest {

    private lateinit var settings: AdBlockSettings
    private lateinit var blocker: AdBlocker
    private lateinit var session: AdBlockSession

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("adblock-test", 0).apply { edit().clear().commit() }
        settings = AdBlockSettings(prefs)
        val lists = FilterLists(File(context.cacheDir, "lists"), { error("not read here") }, prefs)
        blocker = AdBlocker(settings, lists)
        blocker.useEngine(
            FilterEngine.Builder(PublicSuffixSites).apply {
                listOf(
                    "||ads.example^", "/banner.\$image", "||popads.example^\$popup",
                    "news.example##.sponsor", "##.ad-banner", "@@||friendly.example^\$document",
                    "news.example##+js(nowoif, /pop/)",
                    "||imasdk.example/ima3.js\$script,redirect=google-ima.js",
                    "news.example##.post:has-text(Sponsored)",
                ).forEach(::add)
            }.build(),
        )
        session = blocker.newSession()
    }

    @Test
    fun `a document gets its scriptlets as JSON, by its own address, and none where ads are allowed`() {
        session.beginPage("https://www.news.example/story")
        val calls = org.json.JSONArray(session.scriptletsFor("https://www.news.example/story"))
        assertEquals(5, calls.length())
        assertEquals("Chaya's own come first", "chaya-guard", calls.getJSONArray(0).getString(0))
        assertEquals("chaya-video-ads", calls.getJSONArray(1).getString(0))
        assertEquals("chaya-youtube", calls.getJSONArray(2).getString(0))
        assertEquals("no-window-open-if", calls.getJSONArray(3).getString(0))
        assertEquals("/pop/", calls.getJSONArray(3).getString(1))
        assertEquals("the site's procedural hiding comes last, in one call", "[\"chaya-hide\",\".post:has-text(Sponsored)\"]", calls.getJSONArray(4).toString())
        assertEquals(
            "a frame from elsewhere gets that site's",
            "[[\"chaya-guard\"],[\"chaya-video-ads\"],[\"chaya-youtube\"]]",
            session.scriptletsFor("https://player.example/embed"),
        )
        assertEquals("[]", session.scriptletsFor("about:blank"))
        assertEquals("a frame the lists exempt", "[]", session.scriptletsFor("https://friendly.example/embed"))

        settings.setAllowed("news.example", true)
        assertEquals("[]", session.scriptletsFor("https://www.news.example/story"))
    }

    @Test
    fun `the page may not go to a blocked host on its own, and each stop is counted`() {
        session.beginPage("https://www.news.example/story")
        assertTrue(session.shouldBlockNavigation("https://ads.example/landing"))
        assertTrue(session.shouldBlockNavigation("https://popads.example/go"))
        assertFalse(session.shouldBlockNavigation("https://other.example/story"))
        assertEquals(2, session.blocked.value)
    }

    @Test
    fun `requests are judged by the page shown, and each one blocked is counted`() {
        session.beginPage("https://www.news.example/story")

        assertTrue(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
        assertTrue(session.shouldBlock("https://cdn.example/banner.gif", RequestType.IMAGE))
        assertFalse(session.shouldBlock("https://cdn.example/photo.jpg", RequestType.IMAGE))
        assertEquals(2, session.blocked.value)
        assertEquals("news.example", session.site.value)

        session.beginPage("https://www.news.example/next")
        assertEquals("a new page counts afresh", 0, session.blocked.value)
    }

    @Test
    fun `nothing is blocked when the person turns blocking off, or allows the site`() {
        session.beginPage("https://www.news.example/story")

        settings.setEnabled(false)
        assertFalse(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
        assertNull(session.cosmeticScript())

        settings.setEnabled(true)
        settings.setAllowed("news.example", allowed = true)
        assertFalse(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
        assertNull(session.cosmeticScript())

        settings.setAllowed("news.example", allowed = false)
        assertTrue(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
    }

    @Test
    fun `the page itself is never blocked, only what it loads`() {
        session.beginPage("https://www.news.example/story")

        assertNull(session.intercept(request("https://ads.example/landing", mainFrame = true)))
        val blocked = session.intercept(request("https://ads.example/a.js", mainFrame = false))
        assertNotNull(blocked)
        assertEquals(204, blocked!!.statusCode)
        assertEquals(0, blocked.data.available())
        assertNull(session.intercept(request("https://cdn.example/app.js", mainFrame = false)))
    }

    @Test
    fun `a request a list answers with a stand-in gets it, so the page's player carries on`() {
        session.beginPage("https://www.news.example/story")

        val ima = session.intercept(request("https://imasdk.example/ima3.js", mainFrame = false, accept = "*/*", dest = "script"))
        assertNotNull(ima)
        assertEquals(200, ima!!.statusCode)
        assertEquals("application/javascript", ima.mimeType)
        assertTrue(ima.data.readBytes().decodeToString().contains("google.ima"))
        assertEquals("https://www.news.example", ima.responseHeaders["Access-Control-Allow-Origin"])
    }

    @Test
    fun `Google's video ad library gets its stand-in wherever the lists block it, so players go on to the video`() {
        blocker.useEngine(FilterEngine.Builder(PublicSuffixSites).apply { add("||imasdk.googleapis.com^") }.build())
        session.beginPage("https://www.news.example/story")

        val ima = session.intercept(request("https://imasdk.googleapis.com/js/sdkloader/ima3.js?v=2", mainFrame = false))
        assertEquals(200, ima!!.statusCode)
        assertTrue(ima.data.readBytes().decodeToString().contains("AdsLoader"))
        val other = session.intercept(request("https://imasdk.googleapis.com/pal/sdkloader/pal.js", mainFrame = false))
        assertEquals("anything else there is blocked empty", 204, other!!.statusCode)
    }

    @Test
    fun `the guard stops a page sending the person elsewhere on a tap that was not on a link there`() {
        session.beginPage("https://www.news.example/story")
        val page = "https://www.news.example/story"

        session.fingerOnPage()
        session.tapped("https://other.example/story", page, top = true)
        assertEquals(ALLOW, session.judgeNavigation("https://other.example/story", page, true, false) { emptyList() })
        session.fingerOnPage()
        session.tapped("", page, top = true)
        assertEquals(BLOCK_AND_OFFER, session.judgeNavigation("https://prize.example/", page, true, false) { emptyList() })
        assertEquals(BLOCK_AND_OFFER, session.judgeWindow("https://popunder.example/", page, userGesture = true))
        assertEquals(BLOCK_QUIETLY, session.judgeWindow("", page, userGesture = false))
        assertEquals(3, session.blocked.value)

        settings.setAllowed("news.example", true)
        assertEquals(ALLOW, session.judgeNavigation("https://prize2.example/", page, true, false) { emptyList() })
        assertEquals(ALLOW, session.judgeWindow("https://popunder.example/", page, userGesture = true))
        assertEquals(BLOCK_QUIETLY, session.judgeWindow("", page, userGesture = false))
        assertTrue(session.appLinkAsked("market://details?id=x", isRedirect = false))
    }

    @Test
    fun `TalkBack link activation counts as a tap, while an unassisted script report does not`() {
        val page = "https://www.news.example/story"
        val unassisted = ScriptletBridge(session) { false }
        unassisted.tap("https://cdn.example/clip.mp4", page, top = true)
        assertFalse(session.personTappedWithin(5_000))

        val talkBack = ScriptletBridge(session) { true }
        talkBack.tap("https://cdn.example/clip.mp4", page, top = true)
        assertTrue(session.personTappedWithin(5_000))
    }

    @Test
    fun `a page's own request begins it, so its first files are judged by it even before the WebView reports it`() {
        session.beginPage("https://friendly.example/")

        session.intercept(request("https://www.news.example/story", mainFrame = true))
        assertNotNull(session.intercept(request("https://ads.example/a.js", mainFrame = false)))
        assertEquals("news.example", session.site.value)

        // The WebView's own report of the same page comes later and keeps the count.
        session.pageStarted("https://www.news.example/story")
        assertEquals(1, session.blocked.value)

        // A reload asks for the page again, and counts afresh.
        session.intercept(request("https://www.news.example/story", mainFrame = true))
        assertEquals(0, session.blocked.value)

        // A page shown without a request (the back-forward cache) begins when it is reported.
        session.pageStarted("https://friendly.example/")
        assertEquals("friendly.example", session.site.value)
        assertFalse(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
    }

    @Test
    fun `a page the lists exempt, or a page before any is shown, blocks nothing`() {
        assertFalse(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))

        session.beginPage("https://friendly.example/")
        assertFalse(session.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
        assertNull(session.cosmeticScript())
    }

    @Test
    fun `before the lists are read nothing is blocked, and the page is judged once they are`() {
        val fresh = AdBlocker(settings, FilterLists(File("unused"), { error("unused") }, prefsOf("fresh"))).newSession()
        fresh.beginPage("https://www.news.example/")
        assertFalse(fresh.shouldBlock("https://ads.example/a.js", RequestType.SCRIPT))
        assertEquals("the site is known without the lists", "news.example", fresh.site.value)
    }

    @Test
    fun `ad pop-ups are refused`() {
        session.beginPage("https://www.news.example/")
        assertTrue(session.shouldBlockPopup("https://popads.example/go"))
        assertFalse(session.shouldBlockPopup("https://shop.example/"))
    }

    @Test
    fun `the page script carries the site's hiding rules and asks for the rest by class and id`() {
        session.beginPage("https://www.news.example/")

        val script = session.cosmeticScript()!!
        assertTrue(script.contains(".sponsor{display:none!important}"))
        assertTrue(script.contains("var generic = true;"))
        assertTrue(script.contains("ChayaCosmetic"))

        val bridge = CosmeticBridge(session)
        assertEquals(".ad-banner{display:none!important}\n", bridge.generic("""[".ad-banner", ".article"]"""))
        assertEquals("", bridge.generic("not json"))
        assertEquals("", bridge.generic(null))
    }

    @Test
    fun `what a site's service worker fetches is judged by that site, as its pages' requests are`() {
        val worker = "https://www.news.example/sw.js"
        val ad = blocker.interceptForWorker(request("https://ads.example/push.js", false, dest = "script", referer = worker))
        assertNotNull("an ad host, fetched by a worker", ad)
        assertEquals(0, ad!!.data.readBytes().size)
        val player = blocker.interceptForWorker(request("https://imasdk.example/ima3.js", false, dest = "script", referer = worker))
        assertTrue("a rule's stand-in", player!!.data.readBytes().isNotEmpty())
        assertNull(blocker.interceptForWorker(request("https://cdn.example/photo.jpg", false, dest = "image", referer = worker)))
        assertNotNull("no referrer: judged by its own site", blocker.interceptForWorker(request("https://ads.example/a.js", false)))
        assertEquals("nothing counted on a page", 0, session.blocked.value)

        settings.setAllowed("news.example", true)
        assertNull("a site the person allows", blocker.interceptForWorker(request("https://ads.example/push.js", false, referer = worker)))
        settings.setAllowed("news.example", false)
        settings.setEnabled(false)
        assertNull("blocking off", blocker.interceptForWorker(request("https://ads.example/push.js", false, referer = worker)))
    }

    @Test
    fun `about blank and the start page have no site`() {
        session.beginPage("about:blank")
        assertEquals("", session.site.value)
    }

    private fun prefsOf(name: String) = RuntimeEnvironment.getApplication().getSharedPreferences(name, 0)

    private fun request(
        url: String,
        mainFrame: Boolean,
        accept: String = "*/*",
        dest: String? = null,
        referer: String? = null,
    ) =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame() = mainFrame
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders(): Map<String, String> = buildMap {
                put("Accept", accept)
                put("Origin", "https://www.news.example")
                if (dest != null) put("Sec-Fetch-Dest", dest)
                if (referer != null) put("Referer", referer)
            }
        }
}
