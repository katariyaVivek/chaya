package com.chaya.app.adblock

import com.chaya.app.adblock.NavigationGuard.Verdict.ALLOW
import com.chaya.app.adblock.NavigationGuard.Verdict.BLOCK_AND_OFFER
import com.chaya.app.adblock.NavigationGuard.Verdict.BLOCK_QUIETLY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Chaya's own pop-up and redirect blocker: what the person asked for goes, what a page does on its own is stopped. */
class NavigationGuardTest {

    private var now = 1_000_000L
    private val guard = NavigationGuard(
        siteOf = { host -> host.split('.').takeLast(2).joinToString(".") },
        clock = { now },
    )
    private val page = "https://www.movies.example/watch/1"

    /** The person's finger on a link (or on anything else, for an empty [target]), as the view and the page report it. */
    private fun tap(target: String, frameUrl: String = page, top: Boolean = frameUrl == page) {
        guard.fingerOnPage()
        now += 80
        guard.tapped(target, frameUrl, top)
    }

    private fun go(
        target: String,
        hasGesture: Boolean = true,
        isRedirect: Boolean = false,
        listed: Boolean = false,
        from: String = page,
        history: Collection<String> = emptyList(),
    ) = guard.navigation(target, from, hasGesture, isRedirect, listed) { history }

    // ---- navigations ---- //

    @Test
    fun `a link the person tapped goes, and so do the redirects that follow it`() {
        tap("https://news.example/story")
        assertEquals(ALLOW, go("https://news.example/story"))
        now += 2_000
        assertEquals("the server's redirect", ALLOW, go("https://www.news.example/story", hasGesture = false, isRedirect = true))
        now += 1_000
        assertEquals("a redirect page sending itself on", ALLOW, go("https://cdn.news.example/story", hasGesture = false))
    }

    @Test
    fun `a tap on the player that sends the page to another site is stopped, and offered`() {
        tap("")
        assertEquals(BLOCK_AND_OFFER, go("https://win-a-prize.example/lp?id=9"))
    }

    @Test
    fun `a Download button's script may go to a video or sound file on another site`() {
        tap("")
        assertEquals(ALLOW, go("https://cdn-files.example/v/Clip.MP4?token=1"))
        tap("")
        assertEquals(ALLOW, guard.window("https://cdn-files.example/song.mp3", page, userGesture = true, listed = false))
        tap("")
        assertEquals("an app is no video", BLOCK_AND_OFFER, go("https://win-a-prize.example/get.apk"))
        assertEquals("nothing was tapped", BLOCK_AND_OFFER, go("https://other-files.example/clip.mp4", hasGesture = false))
        assertEquals("the lists name it", BLOCK_AND_OFFER, go("https://ads.example/clip.mp4", listed = true))
    }

    @Test
    fun `a page download counts as asked only soon after a real tap, not after opening a page or any touch`() {
        assertFalse(guard.personTappedWithin(5_000))
        guard.personNavigated()
        assertFalse("opening an address does not count as asking for a download", guard.personTappedWithin(5_000))
        guard.fingerOnPage()
        assertFalse("a raw touch (such as a scroll) does not count as a tap", guard.personTappedWithin(5_000))
        guard.personTapped()
        now += 4_000
        assertTrue(guard.personTappedWithin(5_000))
        now += 1_001
        assertFalse(guard.personTappedWithin(5_000))
    }

    @Test
    fun `a page sending itself to another site long after anything was asked for is stopped`() {
        assertEquals(BLOCK_AND_OFFER, go("https://redirect-ad.example/", hasGesture = false))
        assertEquals(
            "a server's redirect of nothing asked for",
            BLOCK_AND_OFFER,
            go("https://other-ad.example/", hasGesture = false, isRedirect = true),
        )
    }

    @Test
    fun `a page sending itself on after the person touched it again is stopped`() {
        guard.personNavigated()
        now += 1_000
        tap("")
        now += 1_000
        assertEquals(BLOCK_AND_OFFER, go("https://redirect-ad.example/", hasGesture = false))
    }

    @Test
    fun `an address the person opened may send them on at once`() {
        guard.personNavigated()
        now += 500
        assertEquals(ALLOW, go("https://t.example/abc", hasGesture = false, from = "https://short.example/x"))
    }

    @Test
    fun `a redirect page goes on as its document starts, however slow its server, but an ad's timer is stopped`() {
        guard.personNavigated()
        now += 4_000
        guard.documentStarted()
        now += 200
        assertEquals(ALLOW, go("https://t.example/abc", hasGesture = false, from = "https://short.example/x"))

        guard.personNavigated()
        now += 300
        guard.documentStarted()
        now += NavigationGuard.SCRIPT_START_MILLIS + 500
        assertEquals("a page's timer, moments later", BLOCK_AND_OFFER, go("https://timed-ad.example/", hasGesture = false))
        assertEquals(
            "a meta refresh is the same",
            BLOCK_AND_OFFER,
            go("https://refresh-ad.example/", hasGesture = false),
        )
    }

    @Test
    fun `an app sending the person to its sign-in page once it has loaded goes`() {
        guard.personNavigated()
        now += 300
        guard.documentStarted()
        now += 2_500
        assertEquals(ALLOW, go("https://login.microsoftonline.com/common/oauth2/authorize", hasGesture = false))
        now += NavigationGuard.REDIRECT_CHAIN_MILLIS + 1
        assertEquals(
            "not long after",
            BLOCK_AND_OFFER,
            go("https://accounts.google.com/signin", hasGesture = false),
        )
    }

    @Test
    fun `the same site, the sites this tab came from and sign-in pages always go`() {
        assertEquals(ALLOW, go("https://m.movies.example/watch/2", hasGesture = false))
        assertEquals(ALLOW, go("https://shop.example/cart", hasGesture = false, history = listOf("shop.example")))
        assertEquals("not without a tap", BLOCK_AND_OFFER, go("https://accounts.google.com/signin", hasGesture = false))
        tap("")
        assertEquals(ALLOW, go("https://accounts.google.com/o/oauth2/auth?client=1"))
    }

    @Test
    fun `returning to a visited sign-in host goes without a tap, redirect or active loading`() {
        assertEquals(
            "visited sign-in site in history is allowed without gesture",
            ALLOW,
            go("https://accounts.google.com/signin", hasGesture = false, isRedirect = false, history = listOf("google.com")),
        )
        assertEquals(
            "visited github.com in history is allowed without gesture",
            ALLOW,
            go("https://github.com/login", hasGesture = false, isRedirect = false, history = listOf("github.com")),
        )
        assertEquals(
            "unvisited sign-in host without gesture, redirect or loading stays blocked",
            BLOCK_AND_OFFER,
            go("https://login.microsoftonline.com/common/oauth2", hasGesture = false, isRedirect = false, history = listOf("google.com")),
        )
    }

    @Test
    fun `a link that carries the address it leads to counts as a tap on it`() {
        tap("https://www.movies.example/out?url=https%3A%2F%2Fdocs.example.org%2Fpage")
        assertEquals(ALLOW, go("https://docs.example.org/page"))
        tap("https://shop.example/item/42?ref=a")
        assertEquals("the same page with other parameters", ALLOW, go("https://shop.example/item/42?ref=b&utm=1"))
    }

    @Test
    fun `a tap is believed only moments after a finger was on the view, so a page cannot make one up`() {
        guard.tapped("https://pop.example/", page, top = true)
        assertEquals(BLOCK_AND_OFFER, go("https://pop.example/"))

        guard.fingerOnPage()
        now += NavigationGuard.FINGER_MILLIS + 1
        guard.tapped("https://pop2.example/", page, top = true)
        assertEquals(BLOCK_AND_OFFER, go("https://pop2.example/"))
    }

    @Test
    fun `a tap counts for a moment only`() {
        tap("https://news.example/story")
        now += NavigationGuard.TAP_MATCH_MILLIS + 1
        assertEquals(BLOCK_AND_OFFER, go("https://news.example/story"))
    }

    @Test
    fun `a link tapped in an ad's frame does not count for the page`() {
        tap("https://landing.example/", frameUrl = "https://ads.adnet.example/frame", top = false)
        assertEquals(BLOCK_AND_OFFER, go("https://landing.example/"))
        tap("https://player.video.example/full", frameUrl = "https://player.video.example/embed", top = false)
        assertEquals("a frame's own site", ALLOW, go("https://player.video.example/full"))
    }

    @Test
    fun `what the lists name is offered only when the person tapped for it, and quietly stopped otherwise`() {
        assertEquals(BLOCK_QUIETLY, go("https://ads.example/", hasGesture = false, listed = true))
        tap("https://ads.example/")
        assertEquals(BLOCK_AND_OFFER, go("https://ads.example/", listed = true))
    }

    @Test
    fun `a host is offered once a minute, so a page that keeps trying does not keep asking`() {
        tap("")
        assertEquals(BLOCK_AND_OFFER, go("https://redirect-ad.example/a"))
        tap("")
        assertEquals(BLOCK_QUIETLY, go("https://redirect-ad.example/b"))
        now += NavigationGuard.OFFER_QUIET_MILLIS
        tap("")
        assertEquals(BLOCK_AND_OFFER, go("https://redirect-ad.example/c"))
    }

    @Test
    fun `an address with no host is left to the browser`() {
        assertEquals(ALLOW, go("about:blank", hasGesture = false))
    }

    // ---- windows ---- //

    @Test
    fun `a window a page opens without a tap never opens`() {
        assertEquals(BLOCK_QUIETLY, guard.window("https://news.example/", page, userGesture = false, listed = false))
    }

    @Test
    fun `a window opens for a link the person tapped, or for the page's own site`() {
        tap("https://news.example/story")
        assertEquals(ALLOW, guard.window("https://news.example/story", page, userGesture = true, listed = false))
        assertEquals(ALLOW, guard.window("https://help.movies.example/", page, userGesture = true, listed = false))
    }

    @Test
    fun `a pop-under opened on a tap on something else is stopped, and offered`() {
        tap("https://www.movies.example/watch/2")
        assertEquals(BLOCK_AND_OFFER, guard.window("https://popunder.example/", page, userGesture = true, listed = false))
        tap("https://www.movies.example/watch/3")
        assertEquals(BLOCK_QUIETLY, guard.window("https://ads.example/", page, userGesture = true, listed = true))
    }

    // ---- app links ---- //

    @Test
    fun `an app's link opens only when the person tapped exactly it, or a link that redirected to it`() {
        val store = "intent://details?id=com.game#Intent;scheme=market;package=com.android.vending;end"
        assertFalse(guard.appLink(store, isRedirect = false))
        tap(store)
        assertTrue(guard.appLink(store, isRedirect = false))

        now += NavigationGuard.REDIRECT_CHAIN_MILLIS
        tap("https://shop.example/app")
        assertEquals(ALLOW, go("https://shop.example/app"))
        now += 1_000
        assertTrue(guard.appLink("market://details?id=com.shop", isRedirect = true))
    }

    @Test
    fun `a magnet link opens only when the person tapped exactly it, or a link that redirected to it`() {
        val magnet = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Film"
        assertFalse(guard.appLink(magnet, isRedirect = false))
        assertFalse(guard.appLink(magnet, isRedirect = true))

        tap("")
        assertFalse("tapping a non-link element does not allow a magnet link", guard.appLink(magnet, isRedirect = false))

        tap("https://www.movies.example/watch/2")
        assertFalse("tapping a different link does not allow a magnet link", guard.appLink(magnet, isRedirect = false))

        tap(magnet)
        assertTrue(guard.appLink(magnet, isRedirect = false))

        now += NavigationGuard.REDIRECT_CHAIN_MILLIS
        val redirectedMagnet = "magnet:?xt=urn:btih:fedcba9876543210fedcba9876543210fedcba98&dn=Redirected"
        assertFalse(guard.appLink(redirectedMagnet, isRedirect = true))
        tap("https://tracker.example/get")
        assertEquals(ALLOW, go("https://tracker.example/get"))
        now += 1_000
        assertTrue(guard.appLink(redirectedMagnet, isRedirect = true))
    }

    @Test
    fun `leads to`() {
        assertTrue(NavigationGuard.leadsTo("https://a.example/x#top", "https://a.example/x", "a.example"))
        assertTrue(NavigationGuard.leadsTo("https://a.example/x/?q=1", "https://a.example/x?q=2", "a.example"))
        assertFalse(NavigationGuard.leadsTo("https://a.example/x", "https://a.example/y", "a.example"))
        assertTrue(NavigationGuard.leadsTo("https://r.example/go?to=b.example%2Fp", "https://b.example/p", "b.example"))
        assertFalse(
            "a host only inside a longer one",
            NavigationGuard.leadsTo("https://r.example/go?to=notb.example", "https://b.example/", "b.example"),
        )
        assertTrue(
            "a malformed percent before a valid escape still decodes the redirect target",
            NavigationGuard.leadsTo(
                "https://r.example/go?q=100%&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
        )
        assertTrue(
            "a trailing percent does not abort earlier escapes",
            NavigationGuard.leadsTo(
                "https://r.example/go?url=https%3A%2F%2Fdest.example%2Fpage&trail=%",
                "https://dest.example/page",
                "dest.example",
            ),
        )
        assertTrue(
            "double percent preserves the first and decodes the following escape",
            NavigationGuard.leadsTo(
                "https://r.example/go?q=%%2F&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
        )
        assertFalse(
            "invalid UTF-8 bytes fall back to the raw query",
            NavigationGuard.leadsTo(
                "https://r.example/go?bad=%FF%FE&url=https%3A%2F%2Fdest.example%2Fpage",
                "https://dest.example/page",
                "dest.example",
            ),
        )
        assertTrue(
            "invalid UTF-8 bytes still match an unencoded host in the raw query fallback",
            NavigationGuard.leadsTo(
                "https://r.example/go?bad=%FF%FE&url=https://dest.example/page",
                "https://dest.example/page",
                "dest.example",
            ),
        )
    }

    @Test
    fun `siteOfUrl and leadsTo normalize with root locale under Turkish default locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            tap("https://IMAGES.EXAMPLE/item/1?ref=a", frameUrl = "https://INSTAGRAM.COM/feed", top = true)
            assertEquals(ALLOW, go("https://images.example/item/1?ref=b", from = "https://www.instagram.com/feed"))
            assertEquals(ALLOW, go("https://m.instagram.com/reel/1", hasGesture = false, from = "https://WWW.INSTAGRAM.COM/"))
            assertTrue(
                NavigationGuard.leadsTo(
                    "https://R.EXAMPLE/out?url=https%3A%2F%2FIMASDK.GOOGLEAPIS.COM%2Fpage",
                    "https://imasdk.googleapis.com/page",
                    "imasdk.googleapis.com",
                ),
            )
            assertTrue(
                NavigationGuard.leadsTo(
                    "https://IMAGES.EXAMPLE/ITEM/42?a=1",
                    "https://images.example/item/42?b=2",
                    "images.example",
                ),
            )
        } finally {
            Locale.setDefault(previous)
        }
    }
}
