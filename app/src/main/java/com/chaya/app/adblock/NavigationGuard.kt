package com.chaya.app.adblock

import com.chaya.app.adblock.engine.FilterEngine
import com.chaya.app.detection.MediaUrlClassifier
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Chaya's own pop-up and redirect blocker, for one browser view, beside the lists (which know ad hosts by name and
 * so miss the new ones ad networks register every day). It tells what the person asked for from what a page does on
 * its own:
 *
 * - **Asked for**: a link or form the person tapped (the page's guard script reports which, see [tapped]), an
 *   address the person opened ([personNavigated]), and the redirects that follow either within moments.
 * - **Not asked for**: a page sending itself to another site when the person tapped something that is not a link to
 *   it (the play button of a page whose click handler goes to an ad instead), or long after anything was tapped; a
 *   window a page opens to another site on a tap that was not on a link to it (a pop-under). A video or sound file on
 *   another site is no ad's page: a Download button's script may go there on a tap ([savesMedia]).
 *
 * What was not asked for is blocked, and the person is offered the way through ([Verdict.BLOCK_AND_OFFER]), since a
 * guess can be wrong; the same site, a site this tab came from (a sign-in returning), and well-known sign-in pages
 * always go through. Thread-safe: taps arrive on the WebView's JavaScript thread, decisions on the main thread.
 */
class NavigationGuard(
    /** The site an address's host is registered under (www.example.co.uk → example.co.uk). */
    private val siteOf: (String) -> String,
    private val clock: () -> Long,
) {
    enum class Verdict {
        ALLOW,

        /** Blocked without a word: a page doing something on its own the lists name as an ad. */
        BLOCK_QUIETLY,

        /** Blocked, and the person is offered to go there anyway. */
        BLOCK_AND_OFFER,
    }

    /** A link or form the person tapped, in the page or a frame of it, as the guard script reported it. */
    private class Tap(val target: String, val frameSite: String, val top: Boolean, val at: Long)

    private val taps = ArrayDeque<Tap>()
    /** When a finger last went down on or came up from the browser view: what lets [tapped] believe a report. */
    private var fingerAt = NEVER
    /** When the person last tapped (not scrolled) or activated a link with a keyboard or TalkBack. */
    private var tappedAt = NEVER
    /** When the person last tapped in the page, link or not. */
    private var touchedAt = NEVER
    /** When a navigation the person asked for (or one following it) last went ahead. */
    private var hopAt = NEVER
    /** When the person last opened an address themselves. */
    private var openedAt = NEVER
    /** When the page shown's own document started. */
    private var startedAt = NEVER
    /** When each host was last offered, so a page that keeps trying is offered once. */
    private val offeredAt = HashMap<String, Long>()

    /** A finger went down on, or came up from, the browser view (Android's touch event, which no page can make). */
    @Synchronized
    fun fingerOnPage() {
        fingerAt = clock()
    }

    /** The person tapped the page (not a scroll) or activated a link with a keyboard or TalkBack. */
    @Synchronized
    fun personTapped() {
        tappedAt = clock()
    }

    /** Whether the person tapped or activated something on the page in the last [millis]. */
    @Synchronized
    fun personTappedWithin(millis: Long): Boolean = clock() - tappedAt <= millis

    /**
     * The guard script saw the person tap: [target] is the address of the link or form tapped, empty for anything
     * else; [frameUrl] is the document it was in, [top] whether that is the page itself. A page can call this too, so
     * a link is believed only when a finger was on the view a moment ago ([fingerOnPage]).
     */
    @Synchronized
    fun tapped(target: String, frameUrl: String, top: Boolean) {
        val now = clock()
        touchedAt = now
        if (target.isEmpty() || now - fingerAt > FINGER_MILLIS) return
        taps.addLast(Tap(target, siteOfUrl(frameUrl), top, now))
        while (taps.size > MAX_TAPS) taps.removeFirst()
    }

    /**
     * Whether the person asked for an app's link ([url]: `intent:`, `market:`, `tel:`): they tapped a link to exactly
     * it moments ago, or it is a server's redirect ([isRedirect]) of a navigation they asked for (a shop's link that
     * opens its app).
     */
    @Synchronized
    fun appLink(url: String, isRedirect: Boolean): Boolean {
        val now = clock()
        if (isRedirect && now - hopAt <= REDIRECT_CHAIN_MILLIS) return true
        // Compared whole: an `intent:` link's meaning is after its `#`.
        return taps.any { now - it.at <= TAP_MATCH_MILLIS && it.target == url }
    }

    /** The page shown's own document started (WebView's report, which no page can make). */
    @Synchronized
    fun documentStarted() {
        startedAt = clock()
    }

    /** The person opened an address themselves (the address bar, a bookmark, *Open anyway*). */
    @Synchronized
    fun personNavigated() {
        hopAt = clock()
        openedAt = hopAt
    }

    /**
     * The page at [page] is about to go to [target]. [hasGesture] and [isRedirect] are WebView's: whether the person's
     * tap started it, and whether it is a server's redirect of a navigation already going. [listed]: the lists say no.
     * [historySites]: the sites in this tab's back history.
     */
    @Synchronized
    fun navigation(
        target: String,
        page: String,
        hasGesture: Boolean,
        isRedirect: Boolean,
        listed: Boolean,
        historySites: () -> Collection<String>,
    ): Verdict {
        val now = clock()
        val targetHost = FilterEngine.hostOf(target)
        if (targetHost.isEmpty()) return Verdict.ALLOW
        val inChain = when {
            isRedirect -> now - hopAt <= REDIRECT_CHAIN_MILLIS
            hasGesture -> false
            // A page sending itself on without a tap: a redirect page (t.co, a search engine's) does it as its
            // document starts; an ad's timer a while later.
            startedAt >= hopAt -> touchedAt <= hopAt && now - startedAt <= SCRIPT_START_MILLIS &&
                now - hopAt <= REDIRECT_CHAIN_MILLIS
            else -> touchedAt <= hopAt && now - hopAt <= SCRIPT_CHAIN_MILLIS
        }
        if (listed) return offerIf(hasGesture || inChain, targetHost, now)
        val targetSite = siteOf(targetHost)
        val pageSite = siteOfUrl(page)
        val asked = pageSite.isEmpty() ||
            targetSite == pageSite ||
            (hasGesture && matchesTap(target, targetHost, targetSite, pageSite, now)) ||
            inChain ||
            (targetHost in SIGN_IN_HOSTS && (hasGesture || isRedirect || loading(now))) ||
            (hasGesture && savesMedia(target)) ||
            targetSite in historySites()
        if (!asked) return offerIf(true, targetHost, now)
        if (hasGesture || inChain) hopAt = now
        return Verdict.ALLOW
    }

    /**
     * The page at [page] opens a new window for [target]; [userGesture] is WebView's, whether a tap started it.
     * [listed]: the lists say it is an ad pop-up or an ad host.
     */
    @Synchronized
    fun window(target: String, page: String, userGesture: Boolean, listed: Boolean): Verdict {
        if (!userGesture) return Verdict.BLOCK_QUIETLY
        val now = clock()
        val targetHost = FilterEngine.hostOf(target)
        if (targetHost.isEmpty()) return Verdict.BLOCK_QUIETLY
        val targetSite = siteOf(targetHost)
        val pageSite = siteOfUrl(page)
        val tappedLink = matchesTap(target, targetHost, targetSite, pageSite, now)
        if (listed) return offerIf(tappedLink, targetHost, now)
        if (tappedLink || targetSite == pageSite || targetHost in SIGN_IN_HOSTS || savesMedia(target)) return Verdict.ALLOW
        return offerIf(true, targetHost, now)
    }

    /** Whether [target] is a video or sound file by its name, which sites keep on a server of another name. */
    private fun savesMedia(target: String): Boolean = MediaUrlClassifier.extensionOf(target) in MEDIA_FILES

    /**
     * Whether the page is still on its way from a navigation the person asked for, with no tap since: an app sending
     * the person to its sign-in page once it has loaded.
     */
    private fun loading(now: Long): Boolean = now - hopAt <= REDIRECT_CHAIN_MILLIS && touchedAt <= hopAt

    private fun offerIf(offer: Boolean, host: String, now: Long): Verdict {
        if (!offer) return Verdict.BLOCK_QUIETLY
        val last = offeredAt[host]
        if (last != null && now - last < OFFER_QUIET_MILLIS) return Verdict.BLOCK_QUIETLY
        if (offeredAt.size > MAX_OFFERED) offeredAt.clear()
        offeredAt[host] = now
        return Verdict.BLOCK_AND_OFFER
    }

    /**
     * Whether the person tapped, moments ago, a link or form that leads to [target]: its address, the same page with
     * other parameters, or an address that carries [target]'s host inside it (a site's `/out?url=` link). A tap in a
     * frame from another site counts only for that frame's own site: an ad frame's link is not the page's.
     */
    private fun matchesTap(target: String, targetHost: String, targetSite: String, pageSite: String, now: Long): Boolean =
        taps.any { tap ->
            now - tap.at <= TAP_MATCH_MILLIS &&
                (tap.top || tap.frameSite == pageSite || tap.frameSite == targetSite) &&
                leadsTo(tap.target, target, targetHost)
        }

    private fun siteOfUrl(url: String): String {
        val host = FilterEngine.hostOf(url.lowercase(Locale.ROOT))
        return if (host.isEmpty()) "" else siteOf(host)
    }

    internal companion object {
        private val MEDIA_FILES = setOf(
            "mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "mp3", "m4a", "aac", "ogg", "oga", "opus", "wav", "flac",
        )
        private const val NEVER = Long.MIN_VALUE / 2
        /** How long after a tap the navigation or window it started may come. */
        const val TAP_MATCH_MILLIS = 3_000L
        /** How long after a navigation the person asked for its server's redirects may come. */
        const val REDIRECT_CHAIN_MILLIS = 15_000L
        /**
         * How long after a navigation the person asked for the page may send itself on, if not touched since, when
         * its document has not started yet.
         */
        const val SCRIPT_CHAIN_MILLIS = 5_000L
        /**
         * How long after its document started a page may send itself on, if not touched since: a redirect page (t.co,
         * a search engine's) goes on at once; an ad's timer fires later.
         */
        const val SCRIPT_START_MILLIS = 1_000L
        /** How long a host blocked and offered is then blocked without offering again. */
        const val OFFER_QUIET_MILLIS = 60_000L
        /** How long after a finger left the view the page's report of a tapped link is believed (a long press). */
        const val FINGER_MILLIS = 1_500L
        private const val MAX_TAPS = 8
        private const val MAX_OFFERED = 64

        /** Sign-in and payment pages a site sends the person to on a tap, never an ad's destination. */
        val SIGN_IN_HOSTS = setOf(
            "accounts.google.com", "github.com", "login.microsoftonline.com", "login.live.com", "appleid.apple.com",
            "www.facebook.com", "m.facebook.com", "api.twitter.com", "x.com", "twitter.com", "discord.com",
            "www.paypal.com", "checkout.stripe.com", "www.instagram.com",
        )

        /** Whether a link to [link] leads to [target]: the same address, the same page, or one carrying it. */
        fun leadsTo(link: String, target: String, targetHost: String): Boolean {
            if (link.substringBefore('#') == target.substringBefore('#')) return true
            val linkLower = link.lowercase(Locale.ROOT)
            val targetLower = target.lowercase(Locale.ROOT)
            if (FilterEngine.hostOf(linkLower) == targetHost && pathOf(linkLower) == pathOf(targetLower)) return true
            if (targetHost.length < 4) return false
            val query = linkLower.substringAfter('?', "")
            if (query.isEmpty()) return false
            val decoded = percentDecoded(query)
            return Regex("""(^|[/.=:@])${Regex.escape(targetHost)}([/?#:&]|$)""").containsMatchIn(decoded)
        }

        private fun pathOf(url: String): String =
            url.substringAfter("://").substringBefore('#').substringBefore('?').substringAfter('/', "").trimEnd('/')

        /**
         * `%2F` and `+` read back as `/` and a space, as a form's parameters are written; malformed `%` sequences are
         * copied literally and bytes that do not make valid UTF-8 fall back to the raw text.
         */
        private fun percentDecoded(text: String): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val out = ByteArray(bytes.size)
            var outLen = 0
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i]
                if (b == '%'.code.toByte() && i + 2 < bytes.size) {
                    val high = hexDigit(bytes[i + 1])
                    val low = hexDigit(bytes[i + 2])
                    if (high >= 0 && low >= 0) {
                        out[outLen++] = ((high shl 4) or low).toByte()
                        i += 3
                        continue
                    }
                    out[outLen++] = b
                } else if (b == '+'.code.toByte()) {
                    out[outLen++] = ' '.code.toByte()
                } else {
                    out[outLen++] = b
                }
                i++
            }
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return runCatching { decoder.decode(ByteBuffer.wrap(out, 0, outLen)).toString() }.getOrDefault(text)
        }

        private fun hexDigit(b: Byte): Int = when (val c = b.toInt() and 0xFF) {
            in '0'.code..'9'.code -> c - '0'.code
            in 'a'.code..'f'.code -> c - 'a'.code + 10
            in 'A'.code..'F'.code -> c - 'A'.code + 10
            else -> -1
        }
    }
}
