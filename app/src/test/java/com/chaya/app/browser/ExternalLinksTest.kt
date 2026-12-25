package com.chaya.app.browser

import android.content.Intent
import com.chaya.app.browser.ExternalLinks.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Links that are not web pages: a tapped `tel:` or `intent:` link opened WebView's "net::ERR_UNKNOWN_URL_SCHEME"
 * page, and an ad could send the page to the Play Store on its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExternalLinksTest {

    @Test
    fun `web addresses stay in the browser, tapped or not`() {
        for (url in listOf("https://example.com", "http://a.b/c", "about:blank", "data:text/html,hi", "blob:https://a.b/1", "javascript:void(0)")) {
            assertEquals(url, Route.WEB, ExternalLinks.route(url, hasGesture = false, isRedirect = false, sinceTapMillis = null))
        }
    }

    @Test
    fun `file and content addresses are always blocked, tapped or redirected`() {
        val urls = listOf(
            "file:///data/user/0/com.chaya.app/shared_prefs/prefs.xml",
            "FILE:///data/user/0/com.chaya.app/files/downloads/video.mp4",
            "FiLe:///etc/hosts",
            "content://com.chaya.app.fileprovider/downloads/video.mp4",
            "CONTENT://com.chaya.app.fileprovider/cache/clip.mp4",
            "CoNtEnT://media/external/video/media/1",
        )
        for (url in urls) {
            assertEquals("$url (no gesture)", Route.BLOCK, ExternalLinks.route(url, hasGesture = false, isRedirect = false, sinceTapMillis = null))
            assertEquals("$url (tapped)", Route.BLOCK, ExternalLinks.route(url, hasGesture = true, isRedirect = false, sinceTapMillis = null))
            assertEquals("$url (redirect after tap)", Route.BLOCK, ExternalLinks.route(url, hasGesture = false, isRedirect = true, sinceTapMillis = 200))
            assertEquals("$url (tapped redirect)", Route.BLOCK, ExternalLinks.route(url, hasGesture = true, isRedirect = true, sinceTapMillis = 0))
        }
    }

    @Test
    fun `an app's link the person tapped opens in its app`() {
        for (url in listOf("tel:+15551234", "mailto:a@b.c", "intent://scan/#Intent;scheme=zxing;end", "market://details?id=a.b", "whatsapp://send?text=hi")) {
            assertEquals(url, Route.APP, ExternalLinks.route(url, hasGesture = true, isRedirect = false, sinceTapMillis = null))
        }
    }

    @Test
    fun `a page sending itself to an app with no tap is stopped`() {
        assertEquals(Route.BLOCK, ExternalLinks.route("market://details?id=ad.app", hasGesture = false, isRedirect = false, sinceTapMillis = 100))
        assertEquals(Route.BLOCK, ExternalLinks.route("intent://x#Intent;package=ad.app;end", hasGesture = false, isRedirect = true, sinceTapMillis = null))
    }

    @Test
    fun `a redirect soon after a tap counts as tapped, as a Get the app link through a tracker does`() {
        assertEquals(Route.APP, ExternalLinks.route("market://details?id=a.b", hasGesture = false, isRedirect = true, sinceTapMillis = 1_200))
        val late = ExternalLinks.TAP_LASTS_MILLIS + 1
        assertEquals(Route.BLOCK, ExternalLinks.route("market://details?id=a.b", hasGesture = false, isRedirect = true, sinceTapMillis = late))
    }

    @Test
    fun `an address without a real scheme is left to WebView`() {
        assertNull(ExternalLinks.schemeOf("no-scheme-here"))
        assertNull(ExternalLinks.schemeOf(":odd"))
        assertEquals("tel", ExternalLinks.schemeOf("TEL:123"))
    }

    @Test
    fun `an intent link cannot name a part of an app, only ask apps that take browser links`() {
        val url = "intent://open/#Intent;scheme=myapp;package=com.example;component=com.example/.Secret;" +
            "SEL;action=android.intent.action.DELETE;end"
        val intent = ExternalLinks.intentFor(url)!!
        assertNull(intent.component)
        assertNull(intent.selector)
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertEquals("com.example", intent.`package`)
    }

    @Test
    fun `an intent link's web fallback is used only when it is a web page`() {
        val web = "intent://x/#Intent;scheme=myapp;S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fapp;end"
        assertEquals("https://example.com/app", ExternalLinks.fallbackOf(web))
        val sneaky = "intent://x/#Intent;scheme=myapp;S.browser_fallback_url=javascript%3Aalert(1);end"
        assertNull(ExternalLinks.fallbackOf(sneaky))
        assertNull(ExternalLinks.fallbackOf("tel:123"))
    }

    @Test
    fun `an intent link cannot carry URI grant flags or other attacker launch flags`() {
        val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        val combined = grantFlags or Intent.FLAG_ACTIVITY_CLEAR_TASK
        for (flags in listOf(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            combined
        )) {
            val url = "intent://open/#Intent;scheme=myapp;package=com.example;launchFlags=0x${flags.toString(16)};end"
            val intent = ExternalLinks.intentFor(url)!!
            assertEquals("flags=0x${flags.toString(16)}", Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        }
    }

    @Test
    fun `intent links with content or file data URIs are rejected`() {
        val urls = listOf(
            "intent://com.chaya.app.fileprovider/downloads/video.mp4#Intent;scheme=content;launchFlags=0x1;end",
            "intent://com.chaya.app.fileprovider/cache/clip.mp4#Intent;scheme=CONTENT;end",
            "intent:///data/user/0/com.chaya.app/files/downloads/a.mp4#Intent;scheme=file;end",
            "intent:///data/user/0/com.chaya.app/files/downloads/a.mp4#Intent;scheme=FILE;end",
        )
        for (url in urls) {
            assertNull(url, ExternalLinks.intentFor(url))
        }
    }

    @Test
    fun `direct content and file URLs are rejected`() {
        val urls = listOf(
            "content://com.chaya.app.fileprovider/downloads/video.mp4",
            "CONTENT://com.chaya.app.fileprovider/downloads/video.mp4",
            "file:///data/user/0/com.chaya.app/files/downloads/video.mp4",
            "FILE:///data/user/0/com.chaya.app/files/downloads/video.mp4",
        )
        for (url in urls) {
            assertNull(url, ExternalLinks.intentFor(url))
        }
    }

    @Test
    fun `an intent link cannot pass EXTRA_STREAM or clipData`() {
        val url = "intent://share/#Intent;scheme=myapp;package=com.example;" +
            "S.${Intent.EXTRA_STREAM}=content%3A%2F%2Fcom.chaya.app.fileprovider%2Fdownloads%2Fa.mp4;end"
        val intent = ExternalLinks.intentFor(url)!!
        assertFalse(intent.hasExtra(Intent.EXTRA_STREAM))
        assertNull(intent.clipData)
    }

    @Test
    fun `an intent link targeting Chaya itself is rejected`() {
        val selfUrl = "intent://open/#Intent;scheme=myapp;package=com.chaya.app;end"
        assertNull(ExternalLinks.intentFor(selfUrl))
        val customUrl = "intent://open/#Intent;scheme=myapp;package=com.custom.app;end"
        assertNull(ExternalLinks.intentFor(customUrl, ownPackage = "com.custom.app"))
    }

    @Test
    fun `rejected content intent link still exposes safe https fallback`() {
        val url = "intent://com.chaya.app.fileprovider/downloads/a.mp4#Intent;scheme=content;" +
            "S.browser_fallback_url=https%3A%2F%2Fexample.com%2Fsafe;end"
        assertNull(ExternalLinks.intentFor(url))
        assertEquals("https://example.com/safe", ExternalLinks.fallbackOf(url))
    }

    @Test
    fun `legitimate external links keep opening with NEW_TASK and BROWSABLE`() {
        for (url in listOf("tel:+15551234", "mailto:a@b.c", "market://details?id=com.example")) {
            val intent = ExternalLinks.intentFor(url)!!
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
            assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertNull(intent.clipData)
        }
    }
}
