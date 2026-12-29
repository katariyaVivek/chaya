package com.chaya.app.platform

import android.content.Context
import android.content.ContextWrapper
import android.webkit.CookieManager
import com.chaya.app.ChayaApplication
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class NetscapeCookiesTest {

    @Test
    fun `each cookie becomes a line for the whole site and its subdomains`() {
        val text = NetscapeCookies.format(listOf("instagram.com" to "sessionid=abc123; csrftoken=xyz"))

        assertEquals(
            "# Netscape HTTP Cookie File\n" +
                ".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tabc123\n" +
                ".instagram.com\tTRUE\t/\tTRUE\t0\tcsrftoken\txyz\n",
            text,
        )
    }

    @Test
    fun `several domains each keep their own cookies`() {
        val text = NetscapeCookies.format(listOf("x.com" to "auth_token=1", "twitter.com" to "auth_token=2"))

        assertTrue(".x.com\tTRUE\t/\tTRUE\t0\tauth_token\t1" in text)
        assertTrue(".twitter.com\tTRUE\t/\tTRUE\t0\tauth_token\t2" in text)
    }

    @Test
    fun `a value may contain equals signs`() {
        val text = NetscapeCookies.format(listOf("tiktok.com" to "tt_chain_token=abc==; sid_tt=def"))

        assertTrue("\ttt_chain_token\tabc==\n" in text)
    }

    @Test
    fun `junk and unsafe entries are left out instead of corrupting the file`() {
        val text = NetscapeCookies.format(listOf("a.com" to "ok=1; =novalue; justtext; bad\tname=2; good=3; evil=x\ny"))

        val lines = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(listOf(".a.com\tTRUE\t/\tTRUE\t0\tok\t1", ".a.com\tTRUE\t/\tTRUE\t0\tgood\t3"), lines)
    }

    @Test
    fun `no cookies is just the header line`() {
        assertEquals("# Netscape HTTP Cookie File\n", NetscapeCookies.format(listOf("a.com" to "")))
        assertEquals("# Netscape HTTP Cookie File\n", NetscapeCookies.format(emptyList()))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WebViewSignInTest {

    private val files = mutableListOf<File>()

    @Before
    fun startWithNoCookies() {
        CookieManager.getInstance().removeAllCookies(null)
    }

    @After
    fun cleanUp() {
        files.forEach { it.delete() }
        CookieManager.getInstance().removeAllCookies(null)
    }

    private fun signIn() = WebViewSignIn(RuntimeEnvironment.getApplication())

    @Test
    fun `a browser with no cookies is not signed in anywhere`() {
        Platform.entries.forEach { assertFalse("$it", signIn().isSignedIn(it)) }
        assertNull(signIn().cookieFile(Platform.YOUTUBE))
    }

    @Test
    fun `a login cookie means signed in, and ordinary cookies do not`() {
        CookieManager.getInstance().setCookie("https://www.instagram.com", "sessionid=abc")
        CookieManager.getInstance().setCookie("https://www.youtube.com", "VISITOR_INFO1_LIVE=anon; PREF=x")

        assertTrue(signIn().isSignedIn(Platform.INSTAGRAM))
        assertFalse("visitor cookies are not a sign-in", signIn().isSignedIn(Platform.YOUTUBE))
        assertFalse(signIn().isSignedIn(Platform.TIKTOK))
        assertFalse("generic Other domains never export cookies", signIn().isSignedIn(Platform.OTHER))
        assertNull("generic Other domains never export cookies", signIn().cookieFile(Platform.OTHER))
    }

    @Test
    fun `the cookie file holds the session in the format yt-dlp reads`() {
        CookieManager.getInstance().setCookie("https://www.instagram.com", "sessionid=abc")

        val file = signIn().cookieFile(Platform.INSTAGRAM)!!.also { files += it }

        assertTrue(file.exists())
        val text = file.readText()
        assertTrue(text.startsWith("# Netscape HTTP Cookie File"))
        assertTrue(".instagram.com\tTRUE\t/\tTRUE\t0\tsessionid\tabc" in text)
    }

    @Test
    fun `a cookie file is a fresh temporary file each time`() {
        CookieManager.getInstance().setCookie("https://www.instagram.com", "sessionid=abc")

        val first = signIn().cookieFile(Platform.INSTAGRAM)!!.also { files += it }
        val second = signIn().cookieFile(Platform.INSTAGRAM)!!.also { files += it }

        assertTrue(first.path != second.path)
    }

    @Test
    fun `cookieFile creates the signin folder and cookie file with owner-only POSIX permissions`() {
        CookieManager.getInstance().setCookie("https://www.instagram.com", "sessionid=abc")

        val file = signIn().cookieFile(Platform.INSTAGRAM)!!.also { files += it }

        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(file.toPath()),
        )
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(file.parentFile!!.toPath()),
        )
    }

    @Test
    fun `clearStaleCookieFiles deletes orphaned files in signin and leaves sibling cache folders intact`() {
        val cacheDir = Files.createTempDirectory("chaya-signin-sweep-test").toFile()
        try {
            val signinDir = File(cacheDir, WebViewSignIn.SIGNIN_DIR).apply { mkdirs() }
            val stale1 = File(signinDir, "cookies-old-1.txt").apply { writeText("stale1") }
            val stale2 = File(signinDir, "cookies-old-2.txt").apply { writeText("stale2") }
            val ytdlp = File(File(cacheDir, "yt-dlp").apply { mkdirs() }, "cache.json").apply { writeText("{}") }
            val clips = File(File(cacheDir, "clips").apply { mkdirs() }, "clip.mp4").apply { writeText("mp4") }
            val media3 = File(File(cacheDir, "media3-cache").apply { mkdirs() }, "seg.ts").apply { writeText("ts") }
            val topLevel = File(cacheDir, "other.tmp").apply { writeText("keep") }

            WebViewSignIn.clearStaleCookieFiles(cacheDir)

            assertFalse(stale1.exists())
            assertFalse(stale2.exists())
            assertTrue(ytdlp.exists())
            assertTrue(clips.exists())
            assertTrue(media3.exists())
            assertTrue(topLevel.exists())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `clearStaleCookieFiles tolerates a missing signin folder`() {
        val cacheDir = Files.createTempDirectory("chaya-signin-missing-test").toFile()
        try {
            val signinDir = File(cacheDir, WebViewSignIn.SIGNIN_DIR)
            assertFalse(signinDir.exists())

            WebViewSignIn.clearStaleCookieFiles(cacheDir)

            assertFalse(signinDir.exists())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `clearStaleCookieFiles does not delete a cookie file created by a running lookup`() {
        CookieManager.getInstance().setCookie("https://www.instagram.com", "sessionid=live")
        val cacheDir = RuntimeEnvironment.getApplication().cacheDir
        val live = signIn().cookieFile(Platform.INSTAGRAM)!!.also { files += it }
        val orphaned = File(File(cacheDir, WebViewSignIn.SIGNIN_DIR), "cookies-orphaned.txt").apply {
            writeText("stale")
        }

        try {
            WebViewSignIn.clearStaleCookieFiles(cacheDir)

            assertFalse("orphaned cookie file must be deleted", orphaned.exists())
            assertTrue("in-flight cookie file must not be deleted", live.exists())
            assertTrue("sessionid\tlive" in live.readText())
        } finally {
            orphaned.delete()
        }
    }

    @Test
    fun `clearStaleCookieFiles does not follow symlinks outside signin folder`() {
        val cacheDir = Files.createTempDirectory("chaya-signin-symlink-test").toFile()
        try {
            val signinDir = File(cacheDir, WebViewSignIn.SIGNIN_DIR).apply { mkdirs() }
            val outside = File(cacheDir, "outside.txt").apply { writeText("important") }
            val link = File(signinDir, "cookies-link.txt").toPath()
            Files.createSymbolicLink(link, outside.toPath())

            WebViewSignIn.clearStaleCookieFiles(cacheDir)

            assertFalse("symlink inside signin should be removed", Files.exists(link))
            assertTrue("target outside signin must remain intact", outside.exists())
            assertEquals("important", outside.readText())
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `ChayaApplication onCreate sweeps pre-existing orphaned cookie files before restore completes`() {
        val defaultApp = RuntimeEnvironment.getApplication() as ChayaApplication
        defaultApp.onTerminate()

        val cacheDir = defaultApp.cacheDir
        val signinDir = File(cacheDir, WebViewSignIn.SIGNIN_DIR).apply { mkdirs() }
        val orphaned = File(signinDir, "cookies-orphaned.txt").apply {
            writeText("# Netscape HTTP Cookie File\n")
        }
        val siblingDir = File(cacheDir, "yt-dlp").apply { mkdirs() }
        val siblingFile = File(siblingDir, "keep.txt").apply { writeText("keep") }

        val freshApp = ChayaApplication()
        val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        attach.isAccessible = true
        attach.invoke(freshApp, defaultApp.baseContext)

        try {
            freshApp.onCreate()
            runBlocking { freshApp.downloadManager.restored.first { it } }

            assertFalse("orphaned cookie file must be deleted on startup", orphaned.exists())
            assertTrue("sibling cache folder must stay intact", siblingFile.exists())
            assertEquals("keep", siblingFile.readText())
        } finally {
            freshApp.onTerminate()
            orphaned.delete()
            siblingFile.delete()
            siblingDir.delete()
        }
    }
}
