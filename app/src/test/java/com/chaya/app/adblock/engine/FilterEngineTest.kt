package com.chaya.app.adblock.engine

import com.chaya.app.adblock.engine.RequestType.IMAGE
import com.chaya.app.adblock.engine.RequestType.SCRIPT
import com.chaya.app.adblock.engine.RequestType.STYLESHEET
import com.chaya.app.adblock.engine.RequestType.SUBDOCUMENT
import com.chaya.app.adblock.engine.RequestType.UNKNOWN
import com.chaya.app.adblock.engine.RequestType.XHR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** The rule syntax EasyList and EasyPrivacy use, rule by rule, against a stand-in for the public suffix list. */
class FilterEngineTest {

    /** Enough of the public suffix list for these tests: two labels, or three under co.uk. */
    private val sites = DomainResolver { host ->
        val labels = host.split('.')
        val keep = if (host.endsWith(".co.uk")) 3 else 2
        labels.takeLast(keep).joinToString(".")
    }

    private fun engine(vararg rules: String) = FilterEngine.Builder(sites).apply { rules.forEach(::add) }.build()

    private fun FilterEngine.blocks(url: String, page: String = "https://news.example/article", type: Int = UNKNOWN) =
        shouldBlock(url, type, page(page))

    // ---- addresses ---- //

    @Test
    fun `a bare host rule blocks that host and every host under it, and nothing else`() {
        val e = engine("||ads.example.com^")

        assertTrue(e.blocks("https://ads.example.com/banner.png"))
        assertTrue(e.blocks("https://cdn.ads.example.com/x.js?y=1"))
        assertTrue(e.blocks("http://ads.example.com:8080/"))
        assertTrue(e.blocks("https://ads.example.com"))
        assertFalse(e.blocks("https://badads.example.com/"))
        assertFalse(e.blocks("https://example.com/ads.example.com/"))
        assertFalse(e.blocks("https://ads.example.com.evil.net/"))
    }

    @Test
    fun `a host rule with a path matches from the start of a host label`() {
        val e = engine("||tracker.net/collect^")

        assertTrue(e.blocks("https://tracker.net/collect?id=1"))
        assertTrue(e.blocks("https://eu.tracker.net/collect"))
        assertFalse(e.blocks("https://tracker.net/collector"))
        assertFalse(e.blocks("https://mytracker.net/collect"))
    }

    @Test
    fun `wildcards, separators and anchors`() {
        val e = engine("/banner/*/ad_", "|https://pop.", "swf|", "&ad_type=^")

        assertTrue(e.blocks("https://site.example/banner/300x250/ad_1.png"))
        assertFalse(e.blocks("https://site.example/banner/ad_1.png"))
        assertTrue(e.blocks("https://pop.example/"))
        assertFalse(e.blocks("https://x.example/?u=https://pop.example/"))
        assertTrue(e.blocks("https://x.example/movie.swf"))
        assertFalse(e.blocks("https://x.example/movie.swf?x"))
        assertTrue(e.blocks("https://x.example/?a=1&ad_type=&b"))
        assertTrue("a separator also matches the end", e.blocks("https://x.example/?a=1&ad_type="))
    }

    @Test
    fun `separators and wildcards handle non-ASCII punctuation and letters consistently`() {
        val e = engine("||example.com/ad^", "||example.com/ad^1", "||example.com/p*z^", "^ad^", "café^")

        assertTrue("section sign is a separator", e.blocks("https://example.com/ad§1"))
        assertTrue("euro sign is a separator", e.blocks("https://example.com/ad€1"))
        assertFalse("accented letter is not a separator", e.blocks("https://example.com/adé1"))
        assertTrue("wildcard backtracks cleanly across multi-byte characters", e.blocks("https://example.com/p§é€z§"))
        assertFalse("wildcard does not treat accented letter as trailing separator", e.blocks("https://example.com/p§zée"))
        assertTrue("leading separator matches non-ASCII punctuation", e.blocks("https://site.example/§ad€"))
        assertFalse("leading separator does not match non-ASCII letter", e.blocks("https://site.example/éad§"))
        assertTrue("non-ASCII literal followed by separator", e.blocks("https://site.example/café§1"))
        assertFalse("non-ASCII literal not followed by separator", e.blocks("https://site.example/caféé"))
    }

    @Test
    fun `rules match whatever the case of the address, unless they ask not to`() {
        val e = engine("/AdServer/*", "/TrackMe\$match-case")

        assertTrue(e.blocks("https://x.example/adserver/a.js"))
        assertTrue(e.blocks("https://x.example/ADSERVER/a.js"))
        assertTrue(e.blocks("https://x.example/TrackMe"))
        assertFalse(e.blocks("https://x.example/trackme"))
    }

    // ---- options ---- //

    @Test
    fun `third-party rules block only what other sites send`() {
        val e = engine("||cdn.widgets.example^\$third-party", "||stats.example^\$~third-party")

        assertTrue(e.blocks("https://cdn.widgets.example/w.js", page = "https://news.example/"))
        assertFalse(e.blocks("https://cdn.widgets.example/w.js", page = "https://www.widgets.example/"))
        assertTrue(e.blocks("https://stats.example/p", page = "https://www.stats.example/"))
        assertFalse(e.blocks("https://stats.example/p", page = "https://news.example/"))
    }

    @Test
    fun `third party compares registered names, so a site's own subdomains are first party`() {
        val e = engine("||img.shop.co.uk^\$third-party")

        assertFalse(e.blocks("https://img.shop.co.uk/a.png", page = "https://www.shop.co.uk/"))
        assertTrue(e.blocks("https://img.shop.co.uk/a.png", page = "https://www.other.co.uk/"))
    }

    @Test
    fun `domain rules apply only on the pages they name`() {
        val e = engine("/sponsor.js\$domain=news.example|~sport.news.example", "/promo.\$domain=shop.*")

        assertTrue(e.blocks("https://cdn.example/sponsor.js", page = "https://www.news.example/"))
        assertFalse(e.blocks("https://cdn.example/sponsor.js", page = "https://sport.news.example/"))
        assertFalse(e.blocks("https://cdn.example/sponsor.js", page = "https://blog.example/"))
        assertTrue(e.blocks("https://cdn.example/promo.png", page = "https://www.shop.co.uk/"))
        assertTrue(e.blocks("https://cdn.example/promo.png", page = "https://shop.de/"))
        assertFalse(e.blocks("https://cdn.example/promo.png", page = "https://workshop.de/"))
    }

    @Test
    fun `a rule naming kinds of request never matches a request whose kind is unknown`() {
        val e = engine("/adframe.\$subdocument", "/pixel.\$~image", "/plain-ad.")

        assertTrue(e.blocks("https://x.example/adframe.html", type = SUBDOCUMENT))
        assertFalse(e.blocks("https://x.example/adframe.html", type = SCRIPT))
        assertFalse(e.blocks("https://x.example/adframe.html", type = UNKNOWN))
        assertTrue(e.blocks("https://x.example/pixel.js", type = SCRIPT))
        assertFalse(e.blocks("https://x.example/pixel.gif", type = IMAGE))
        assertFalse(e.blocks("https://x.example/pixel.gif", type = UNKNOWN))
        assertTrue(e.blocks("https://x.example/plain-ad.css", type = STYLESHEET))
        assertTrue(e.blocks("https://x.example/plain-ad.css", type = UNKNOWN))
    }

    @Test
    fun `exceptions win over blocks, and important blocks win over exceptions`() {
        val e = engine(
            "||ads.example^", "@@||ads.example/needed.js",
            "||track.example^\$important", "@@||track.example^",
        )

        assertTrue(e.blocks("https://ads.example/banner.js"))
        assertFalse(e.blocks("https://ads.example/needed.js"))
        assertTrue(e.blocks("https://track.example/t.gif"))
    }

    @Test
    fun `a page-wide exception turns everything off on that page only`() {
        val e = engine("||ads.example^", "##.ad-box", "@@||friendly.example^\$document")

        assertFalse(e.blocks("https://ads.example/a.js", page = "https://friendly.example/home"))
        assertEquals("", e.pageCss(e.page("https://friendly.example/home")))
        assertTrue(e.blocks("https://ads.example/a.js", page = "https://other.example/"))
    }

    @Test
    fun `pop-up rules apply to new windows only`() {
        val e = engine("||popads.example^\$popup", "||both.example^\$popup,third-party")

        assertFalse(e.blocks("https://popads.example/go"))
        assertTrue(e.shouldBlockPopup("https://popads.example/go", e.page("https://news.example/")))
        assertFalse(e.shouldBlockPopup("https://other.example/", e.page("https://news.example/")))
    }

    @Test
    fun `rules this engine cannot apply faithfully are skipped`() {
        val e = engine(
            "/^https?:\\/\\/[a-z]+\\./", // a regular expression with no word to find it by, for every request
            "/adserver/", // also read as a regular expression, as Adblock Plus reads it
            "||x.example^\$csp=script-src 'none'", // rewrites a header
            "||y.example^\$removeparam=utm", // rewrites the address
            "||z.example^\$redirect-rule=noop.js", // only redirects when something else blocks
            "\$third-party", // would block every third-party request
            "news.example##+js(trusted-set, adsbygoogle, {})", // only uBlock Origin's own lists may use it
            "news.example##+js(no-such-scriptlet)", // a scriptlet Chaya does not carry
            "##.ad:has-text(Sponsored)", // procedural, for every site (uBlock Origin applies those only where named)
            "news.example##.ad:shadow(.x)", // procedural, with an operator the page script does not run
        )

        assertFalse(e.blocks("https://ads.example/"))
        assertFalse(e.blocks("https://adserver.example/"))
        assertFalse(e.blocks("https://x.example/"))
        assertFalse(e.blocks("https://y.example/?utm=1"))
        assertFalse(e.blocks("https://z.example/a.js"))
        assertFalse(e.blocks("https://cdn.other/a.js"))
        assertEquals("", e.pageCss(e.page("https://news.example/")))
        assertEquals(emptyList<String>(), e.procedural(e.page("https://news.example/")))
        assertEquals(0, e.ruleCount)
    }

    @Test
    fun `a redirect rule still blocks`() {
        assertTrue(engine("||ads.example/gpt.js\$script,redirect=googletagservices_gpt.js").blocks(
            "https://ads.example/gpt.js", type = SCRIPT,
        ))
    }

    @Test
    fun `priority tier precedence for bare host, redirect, important and exceptions`() {
        val pageUrl = "https://news.example/story"

        // Bare-host + non-important redirect: redirect wins when not excepted.
        val e1 = engine("||ads.example^", "||ads.example/player.js\$script,redirect=noop.js")
        val p1 = e1.page(pageUrl)
        assertEquals("noop.js", e1.block("https://ads.example/player.js", SCRIPT, p1)?.redirect)
        val plain = e1.block("https://ads.example/other.js", SCRIPT, p1)
        assertNotNull(plain)
        assertNull(plain?.redirect)

        // Bare-host + non-important redirect + exception: exception wins over both.
        val e2 = engine(
            "||ads.example^",
            "||ads.example/player.js\$script,redirect=noop.js",
            "@@||ads.example/player.js\$script",
        )
        assertNull(e2.block("https://ads.example/player.js", SCRIPT, e2.page(pageUrl)))

        // Bare-host + redirect + exception + plain important: important beats exception.
        val e3 = engine(
            "||ads.example^",
            "||ads.example/player.js\$script,redirect=noop.js",
            "@@||ads.example/player.js\$script",
            "||ads.example/player.js\$script,important",
        )
        val imp = e3.block("https://ads.example/player.js", SCRIPT, e3.page(pageUrl))
        assertNotNull(imp)
        assertNull(imp?.redirect)
    }

    @Test
    fun `important redirect beats exceptions and non-important redirects`() {
        val e = engine(
            "||ads.example^",
            "||ads.example/player.js\$script,redirect=other.js",
            "@@||ads.example/player.js\$script",
            "||ads.example/player.js\$script,important,redirect=google-ima.js",
        )
        assertEquals("google-ima.js", e.block("https://ads.example/player.js", SCRIPT, e.page("https://news.example/"))?.redirect)
    }

    @Test
    fun `iterative wildcard matching handles multi-star, end-of-url separator and end anchors`() {
        val e = engine(
            "/a/*/b/*/c^",
            "|https://track.example/*foo|",
            "||cdn.example/x**y^|",
            "||end.example/path*^",
        )
        assertTrue(e.blocks("https://site.example/a/1/b/2/c?k=v"))
        assertTrue(e.blocks("https://site.example/a/1/2/b/3/4/c"))
        assertFalse(e.blocks("https://site.example/a/1/b/2/cat"))
        assertFalse(e.blocks("https://site.example/a/1/b/2/d"))

        assertTrue(e.blocks("https://track.example/barfoobazfoo"))
        assertFalse(e.blocks("https://track.example/barfoobaz"))

        assertTrue(e.blocks("https://cdn.example/x123y"))
        assertTrue(e.blocks("https://cdn.example/x123y/"))
        assertFalse(e.blocks("https://cdn.example/x123y/extra"))

        assertTrue(e.blocks("https://end.example/path"))
        assertTrue(e.blocks("https://end.example/path/sub"))

        val nasty = engine("a*a*a*a*a*a*a*a*b")
        assertFalse(nasty.blocks("https://x.example/" + "a".repeat(60)))
    }

    @Test
    fun `unique tokens deduplicate repeated words and skip single characters`() {
        assertEquals(
            listOf("https", "cdn", "example", "com", "js"),
            FilterEngine.uniqueTokens("https://cdn.example.com/a/js/cdn?x=1&js=cdn"),
        )
        val many = (1..40).joinToString("&") { "tok$it=tok$it" }
        val tokens = FilterEngine.uniqueTokens("https://example.com/?$many")
        assertEquals(43, tokens.size) // https, example, com, tok1..tok40
    }

    @Test
    fun `only http and https requests are ever blocked`() {
        val e = engine("/ad.")
        assertFalse(e.blocks("data:text/plain,/ad.x"))
        assertFalse(e.blocks("blob:https://x.example/ad.1"))
    }

    // ---- hiding page elements ---- //

    @Test
    fun `site rules are hidden on that site and its subdomains, minus exceptions`() {
        val e = engine("news.example,~live.news.example##.sponsor", "news.example##div[data-ad]", "www.news.example#@#.sponsor")

        val css = e.pageCss(e.page("https://m.news.example/a"))
        assertTrue(css.contains(".sponsor{display:none!important}"))
        assertTrue(css.contains("div[data-ad]{display:none!important}"))
        assertFalse(e.pageCss(e.page("https://live.news.example/")).contains(".sponsor"))
        assertFalse(e.pageCss(e.page("https://www.news.example/")).contains(".sponsor"))
        assertEquals("", e.pageCss(e.page("https://other.example/")))
    }

    @Test
    fun `rules for every site are handed out by the classes and ids a page has`() {
        val e = engine("##.ad-banner", "##.ad-banner > .inner", "###top-ad", "##a[href^=\"https://ads.\"]", "~safe.example##.promo")
        val page = e.page("https://news.example/")

        val generic = e.genericCss(page, listOf(".ad-banner", ".article", "#top-ad"))
        assertTrue(generic.contains(".ad-banner{display:none!important}"))
        assertTrue(generic.contains(".ad-banner > .inner{display:none!important}"))
        assertTrue(generic.contains("#top-ad{display:none!important}"))
        assertEquals("", e.genericCss(page, listOf(".article")))
        val always = e.pageCss(page)
        assertTrue("selectors without a class or id are always included", always.contains("a[href^=\"https://ads.\"]"))
        assertTrue(always.contains(".promo"))
        assertFalse(e.pageCss(e.page("https://safe.example/")).contains(".promo"))
    }

    @Test
    fun `generichide keeps only a site's own rules, and a generic exception removes a rule everywhere`() {
        val e = engine("##.ad-banner", "##div[id^=\"ad-\"]", "shop.example##.deal-ad", "@@||shop.example^\$generichide", "#@#.ad-banner")

        val shop = e.page("https://shop.example/")
        assertEquals("", e.genericCss(shop, listOf(".ad-banner")))
        assertEquals(".deal-ad{display:none!important}\n", e.pageCss(shop))
        assertFalse(e.hidesGenerically(shop))
        assertEquals("", e.genericCss(e.page("https://news.example/"), listOf(".ad-banner")))
    }

    @Test
    fun `selectors that could break out of their CSS rule are refused`() {
        val e = engine("##.a{}body{display:none", "##.b</style>", "news.example##.c\\{")
        assertEquals("", e.pageCss(e.page("https://news.example/")))
        assertEquals("", e.genericCss(e.page("https://news.example/"), listOf(".a", ".b")))
    }

    // ---- what uBlock Origin's lists use ---- //

    @Test
    fun `a regular expression rule applies when it has a word to find it by, or options that narrow it`() {
        val e = engine(
            "/^https?:\\/\\/ads\\.[a-z]+\\/pop/",
            "/[0-9a-f]{32}\\.js\$/\$script,3p",
            "/^https:\\/\\/[a-z]{8}\\.(?:com|net)\\/[a-z0-9]{12}\$/\$document",
        )
        assertTrue(e.blocks("https://ads.example/pop?id=1"))
        assertTrue("as written, whatever the case", e.blocks("https://ADS.example/Pop"))
        assertFalse(e.blocks("https://ads.example/video"))
        assertTrue(e.blocks("https://cdn.other/0123456789abcdef0123456789abcdef.js", type = SCRIPT))
        assertFalse("only scripts", e.blocks("https://cdn.other/0123456789abcdef0123456789abcdef.js", type = IMAGE))
        assertFalse("only from other sites", e.blocks("https://news.example/0123456789abcdef0123456789abcdef.js", type = SCRIPT))
        val page = e.page("https://news.example/")
        assertTrue(e.isBlockedPage("https://qwertyui.com/abcdef123456", page))
        assertFalse(e.isBlockedPage("https://news.example/abcdef123456", page))
    }

    @Test
    fun `a regular expression's word is one the address must hold`() {
        assertEquals("ads", FilterEngine.regexToken("^https?:\\/\\/ads\\.[a-z]+\\/"))
        assertEquals("banner", FilterEngine.regexToken("\\/banner\\/[0-9]+\\.gif"))
        assertNull("an alternative may not hold it", FilterEngine.regexToken("\\/(?:ads|banner)\\/"))
        assertNull("the whole rule is a choice", FilterEngine.regexToken("\\/ads\\/|\\/banner\\/"))
        assertNull("an optional word may be missing", FilterEngine.regexToken("\\/(?:ads)?\\/x"))
        assertNull("a word that may go on", FilterEngine.regexToken("adserver"))
        assertNull("this phone's regular expressions refuse it", FilterEngine.compileRegex("[^]", matchCase = false))
    }

    @Test
    fun `regex dialect guards and validation refuse what this phone reads differently`() {
        val rejected = engine(
            "/[unclosed/\$domain=news.example",
            "/\\/(?<name>ads)\\/\\k<name>/",
            "/\\/(?<name>ads)\\//",
            "/\\/(?P<name>ads)\\//",
            "/\\/ads\\/[^]/",
            "/\\/ads\\/[a-z&&[^bc]]/",
            "//",
        )
        assertEquals(0, rejected.ruleCount)
        assertFalse(rejected.blocks("https://x.example/ads/foo"))
        assertFalse(rejected.blocks("https://x.example/ads/ads"))
        assertFalse(rejected.blocks("https://x.example/ads/a"))

        val accepted = engine(
            "/\\/ads\\/\\\\1/",
            "/\\/ads\\/a&&b/",
            "/\\/ads\\/[(?=a)]/",
            "/\\/ads\\/[\\&&]/",
            "/\\/Ü\\//\$domain=news.example",
            "/\\/Ö\\//\$match-case,domain=news.example",
        )
        assertEquals(6, accepted.ruleCount)
        assertTrue(accepted.blocks("https://x.example/ads/\\1"))
        assertTrue(accepted.blocks("https://x.example/ads/a&&b"))
        assertTrue(accepted.blocks("https://x.example/ads/?"))
        assertTrue(accepted.blocks("https://x.example/ads/&"))
        assertTrue(accepted.blocks("https://x.example/ü/"))
        assertTrue(accepted.blocks("https://x.example/Ü/"))
        assertTrue(accepted.blocks("https://x.example/Ö/"))
        assertFalse(accepted.blocks("https://x.example/ö/"))
    }

    @Test
    fun `look-arounds and back-references, which uBlock Origin's lists use, keep working`() {
        val ahead = engine("/\\.cloudfront\\.net\\/(?=[a-z]{0,6}\\d)[a-f0-9]{7}\\.js\$/\$domain=news.example,match-case")
        assertEquals(1, ahead.ruleCount)
        assertTrue(ahead.blocks("https://d1.cloudfront.net/abc12de.js"))
        assertFalse("no digit", ahead.blocks("https://d1.cloudfront.net/abcdefa.js"))

        val notAhead = engine("/^https?:\\/\\/(?!assets|static)[a-z]{6}\\.example\\/x\\.js\$/\$domain=news.example")
        assertTrue(notAhead.blocks("https://qwerty.example/x.js"))
        assertFalse(notAhead.blocks("https://static.example/x.js"))

        val behind = engine("/(?<=\\/ads)\\/x/\$domain=news.example", "/(?<!\\/ok)\\/banner\\//\$domain=news.example")
        assertEquals(2, behind.ruleCount)
        assertTrue(behind.blocks("https://x.example/ads/x"))
        assertTrue(behind.blocks("https://x.example/a/banner/"))
        assertFalse(behind.blocks("https://x.example/ok/banner/"))

        val back = engine("/\\/(ads|pop)\\/\\1\\//\$domain=news.example")
        assertTrue(back.blocks("https://x.example/ads/ads/"))
        assertFalse(back.blocks("https://x.example/ads/pop/"))
    }

    @Test
    fun `adblock normalization uses root locale under Turkish default locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            val e = engine(
                "||ADS.IMAGE.EXAMPLE^\$IMAGE",
                "*\$SCRIPT,3p,denyallow=IMAGE.CDN.EXAMPLE,domain=INSTAGRAM.COM",
                "||IMASDK.GOOGLEAPIS.COM/js/ima3.js\$SCRIPT,redirect=GOOGLE-IMA.JS",
                "||POP.IMAGE.EXAMPLE^\$POPUP",
                "||SCAM.IMAGE.EXAMPLE^\$DOCUMENT",
                "INSTAGRAM.COM,~IMAGES.INSTAGRAM.COM##.ad-box",
                "INSTAGRAM.COM##.unsafe:style(background: IMAGE-SET(url(x)))",
                "INSTAGRAM.COM##.proc:has-text(Ad):style(background: IMAGE-SET(url(x)))",
            )

            val page = e.page("https://WWW.INSTAGRAM.COM/reel/1")
            assertEquals("www.instagram.com", page.host)
            assertEquals("instagram.com", page.site)

            assertTrue(e.shouldBlock("https://ADS.IMAGE.EXAMPLE/banner.png", IMAGE, page))
            assertTrue(e.shouldBlock("https://OTHER.AD.EXAMPLE/x.js", SCRIPT, page))
            assertFalse(e.shouldBlock("https://IMAGE.CDN.EXAMPLE/lib.js", SCRIPT, page))
            assertEquals(
                "google-ima.js",
                e.block("https://IMASDK.GOOGLEAPIS.COM/js/ima3.js", SCRIPT, page)?.redirect,
            )
            assertTrue(e.shouldBlockPopup("https://POP.IMAGE.EXAMPLE/landing", page))
            assertTrue(e.isBlockedPage("https://SCAM.IMAGE.EXAMPLE/win", page))

            assertEquals("images", FilterEngine.bestToken("/IMAGES/", anchoredStart = false, anchoredEnd = false))
            assertEquals("imasdk.googleapis.com", FilterEngine.hostOf("https://IMASDK.GOOGLEAPIS.COM/js/ima3.js"))

            val constraint = DomainConstraint.parse("INSTAGRAM.COM|~IMAGES.INSTAGRAM.COM", '|')
            assertNotNull(constraint)
            assertTrue(constraint!!.allows("www.instagram.com", "instagram.com"))
            assertFalse(constraint.allows("images.instagram.com", "instagram.com"))

            assertEquals(".ad-box{display:none!important}\n", e.pageCss(page))
            assertEquals("", e.pageCss(e.page("https://IMAGES.INSTAGRAM.COM/")))
            assertEquals(emptyList<String>(), e.procedural(page))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `denyallow blocks what a page loads from anywhere but the sites it names`() {
        val e = engine("*\$script,3p,denyallow=cdn.example|jsdelivr.net,domain=pirate.example")
        val page = "https://www.pirate.example/watch"
        assertTrue(e.blocks("https://ads.other/x.js", page, SCRIPT))
        assertFalse(e.blocks("https://cdn.example/lib.js", page, SCRIPT))
        assertFalse(e.blocks("https://fast.jsdelivr.net/npm/lib.js", page, SCRIPT))
        assertFalse("other pages", e.blocks("https://ads.other/x.js", type = SCRIPT))
    }

    @Test
    fun `to names the hosts a rule blocks requests to`() {
        val e = engine("/pop.js\$script,to=adnet.example|~safe.adnet.example")
        assertTrue(e.blocks("https://x.adnet.example/pop.js", type = SCRIPT))
        assertFalse(e.blocks("https://safe.adnet.example/pop.js", type = SCRIPT))
        assertFalse(e.blocks("https://other.example/pop.js", type = SCRIPT))
    }

    @Test
    fun `badfilter takes back a rule another list wrote, whatever the order of its options`() {
        val e = engine(
            "||ads.example^", "||ads.example^\$badfilter",
            "||t.example^\$script,3p", "||t.example^\$3p,script,badfilter",
            "||kept.example^",
        )
        assertFalse(e.blocks("https://ads.example/a.js"))
        assertFalse(e.blocks("https://t.example/a.js", type = SCRIPT))
        assertTrue(e.blocks("https://kept.example/a.js"))
    }

    @Test
    fun `badfilter handles whitespace-padded options and ignores badfilter substrings in URLs and regexes`() {
        val e = engine(
            "||padded.example^",
            "||padded.example^\$ badfilter ",
            "||mixed.example^\$script,3p",
            "||mixed.example^\$3p, badfilter , script",
            "||path.example/\$badfilter,1\$script",
            "/^https?:\\/\\/regex\\.example\\/\\\$badfilter/",
        )
        assertFalse("sole badfilter option with whitespace", e.blocks("https://padded.example/a.js"))
        assertFalse("mixed options with whitespace-padded badfilter", e.blocks("https://mixed.example/a.js", type = SCRIPT))
        assertTrue("URL path containing \$badfilter, before real options is not treated as badfilter", e.blocks("https://path.example/\$badfilter,1", type = SCRIPT))
        assertTrue("pure regex rule containing badfilter without \$ options suffix is not treated as badfilter", e.blocks("https://regex.example/\$badfilter"))
    }

    @Test
    fun `a document rule keeps the person from a page, and blocks nothing it loads`() {
        val e = engine("||scam.example^\$document", "@@||scam.example/help^\$document")
        val page = e.page("https://news.example/")
        assertTrue(e.isBlockedPage("https://win.scam.example/prize", page))
        assertTrue(e.shouldBlockNavigation("https://win.scam.example/prize", page))
        assertFalse(e.blocks("https://scam.example/a.js", type = SCRIPT))
        assertFalse("its own exception", e.isBlockedPage("https://scam.example/help", page))
    }

    @Test
    fun `all blocks requests, pop-ups and pages`() {
        val e = engine("||malware.example^\$all")
        val page = e.page("https://news.example/")
        assertTrue(e.blocks("https://malware.example/a.js", type = SCRIPT))
        assertTrue(e.shouldBlockPopup("https://malware.example/", page))
        assertTrue(e.isBlockedPage("https://malware.example/", page))
    }

    @Test
    fun `a list's !#if sections apply as they would in uBlock Origin on a phone`() {
        val e = FilterEngine.Builder(sites).apply {
            addAll(
                sequenceOf(
                    "!#if env_mobile", "||mobile-ads.example^", "!#else", "||desktop-ads.example^", "!#endif",
                    "!#if cap_html_filtering", "||html.example^", "!#endif",
                    "!#if !ext_ubol && (env_chromium || env_firefox)", "||full.example^", "!#endif",
                    "!#if env_safari", "||never.example^",
                ),
            )
            addAll(sequenceOf("||next-list.example^"))
        }.build()
        assertTrue(e.blocks("https://mobile-ads.example/"))
        assertFalse(e.blocks("https://desktop-ads.example/"))
        assertFalse(e.blocks("https://html.example/"))
        assertTrue(e.blocks("https://full.example/"))
        assertFalse(e.blocks("https://never.example/"))
        assertTrue("a section left open ends with its list", e.blocks("https://next-list.example/"))
    }

    @Test
    fun `a blocked request gets the stand-in a rule names, even when a plain rule matches too`() {
        val e = engine("||imasdk.example^", "||imasdk.example/ima3.js\$script,redirect=google-ima.js", "||vast.example^\$xhr,empty")
        val page = e.page("https://news.example/")
        assertEquals("google-ima.js", e.block("https://imasdk.example/ima3.js", SCRIPT, page)?.redirect)
        assertNull(e.block("https://imasdk.example/other.js", SCRIPT, page)?.redirect)
        assertEquals("empty", e.block("https://vast.example/ad", XHR, page)?.redirect)
        assertNotNull(e.block("https://imasdk.example/other.js", SCRIPT, page))
    }

    @Test
    fun `scriptlets kept for uBlock Origin's own lists come only from them`() {
        val rule = "news.example##+js(trusted-set-constant, ads.config, json:{})"
        val page = { e: FilterEngine -> e.scriptlets(e.page("https://news.example/")) }
        assertEquals(emptyList<List<String>>(), page(engine(rule)))
        val trusted = FilterEngine.Builder(sites).apply { trusted = true; add(rule) }.build()
        assertEquals(listOf(listOf("trusted-set-constant", "ads.config", "json:{}")), page(trusted))
    }

    @Test
    fun `a site's scriptlets marked for its frames run in every frame of its pages`() {
        val e = engine("news.example>>##+js(nowoif)")
        val top = e.page("https://news.example/")
        val frame = e.page("https://player.other/embed")
        assertEquals(listOf(listOf("no-window-open-if")), e.scriptlets(top))
        assertEquals(listOf(listOf("no-window-open-if")), e.scriptlets(frame, top))
        assertEquals(emptyList<List<String>>(), e.scriptlets(frame, e.page("https://shop.example/")))
    }

    @Test
    fun `styled and removed elements, as uBlock Origin writes them`() {
        val e = engine(
            "news.example##.sticky-ad:style(position: static !important)",
            "news.example##.pop-ad:remove()",
            "news.example##.x:style(background: url(https://evil.example/))",
            "news.example##.y:style(color: red} body{display:none)",
        )
        assertEquals(
            ".sticky-ad{position: static !important}\n.pop-ad{display:none!important}\n",
            e.pageCss(e.page("https://news.example/")),
        )
    }

    @Test
    fun `a site's procedural rules are handed to its pages, minus exceptions, and never applied everywhere`() {
        val e = engine(
            "news.example##.post:has-text(Sponsored)",
            "news.example,~live.news.example##.label:upward(2)",
            "news.example#?#div:-abp-has(> .adv)",
            "shop.*##.tile:has-text(/^Ad$/)",
            "news.example#@#.label:upward(2)",
            "other.example##.x:has-text(y)",
            "##.everywhere:has-text(Ad)",
            "news.example##.z:has-text(y):style(background: url(https://evil.example/))",
            "news.example##.plain-ad",
        )
        val page = e.page("https://www.news.example/story")
        assertEquals(listOf(".post:has-text(Sponsored)", "div:-abp-has(> .adv)"), e.procedural(page))
        assertEquals("plain CSS still goes the CSS way", ".plain-ad{display:none!important}\n", e.pageCss(page))
        assertEquals(listOf(".tile:has-text(/^Ad\$/)"), e.procedural(e.page("https://shop.co.uk/")))
        assertEquals(emptyList<String>(), e.procedural(e.page("https://elsewhere.example/")))

        val hidden = engine("news.example##.post:has-text(Sponsored)", "@@||news.example^\$elemhide")
        assertEquals("a page where nothing is hidden runs none", emptyList<String>(), hidden.procedural(hidden.page("https://news.example/")))
    }

    // ---- helpers ---- //

    @Test
    fun `rules are indexed by a whole word of their pattern`() {
        assertEquals("adserver", FilterEngine.bestToken("/adserver/", anchoredStart = false, anchoredEnd = false))
        assertNull("a word next to a wildcard may be part of a longer word", FilterEngine.bestToken("ad*", false, false))
        assertEquals("banner", FilterEngine.bestToken("com/banner^", anchoredStart = true, anchoredEnd = false))
        assertNull("a word at an unanchored end may continue in the address", FilterEngine.bestToken("tracker", false, false))
    }

    @Test
    fun `the host of an address`() {
        assertEquals("ads.example.com", FilterEngine.hostOf("https://user:pw@ADS.example.com:8443/x?y#z"))
        assertEquals("a.example", FilterEngine.hostOf("http://a.example"))
        assertEquals("", FilterEngine.hostOf("about:blank"))
        assertEquals("[::1]", FilterEngine.hostOf("https://[::1]/path"))
        assertEquals("[::1]", FilterEngine.hostOf("https://[::1]:8080/path"))
        assertEquals("[2001:db8::1]", FilterEngine.hostOf("https://user:pw@[2001:DB8::1]:443/x?y#z"))
        assertEquals("[::1", FilterEngine.hostOf("https://[::1/path"))
    }
}
