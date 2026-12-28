package com.chaya.app.platform

import android.content.Context
import android.webkit.CookieManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Writes cookies in the Netscape file format that yt-dlp reads. */
object NetscapeCookies {

    /**
     * [headers] pairs a domain with a Cookie header value ("name=value; name2=value2"), which is how WebView
     * reports a site's cookies. Each cookie is written for that domain and its subdomains, for the whole site.
     * WebView does not say when a cookie expires, so each is written as a session cookie, which yt-dlp reads
     * and uses for its run.
     */
    fun format(headers: List<Pair<String, String>>): String = buildString {
        append("# Netscape HTTP Cookie File\n")
        for ((domain, header) in headers) {
            for (cookie in header.split(';')) {
                val equals = cookie.indexOf('=')
                if (equals <= 0) continue
                val name = cookie.substring(0, equals).trim()
                val value = cookie.substring(equals + 1).trim()
                if (name.isEmpty() || !name.isSafe() || !value.isSafe()) continue
                append('.').append(domain).append("\tTRUE\t/\tTRUE\t0\t").append(name).append('\t').append(value).append('\n')
            }
        }
    }

    /** A tab or line break would split the cookie across fields or lines. */
    private fun String.isSafe() = '\t' !in this && '\n' !in this && '\r' !in this
}

/**
 * The sign-in the browser here already has, read from WebView's cookies. Using it is always the person's
 * choice: yt-dlp's own guidance warns that sites can limit accounts that are used for automated downloads.
 */
class WebViewSignIn(private val context: Context) : SignIn {

    override fun isSignedIn(platform: Platform): Boolean {
        val markers = LOGIN_COOKIES[platform] ?: return false
        val names = cookieHeaders(platform)
            .flatMap { (_, header) -> header.split(';') }
            .map { it.substringBefore('=').trim() }
            .toSet()
        return markers.any { it in names }
    }

    override fun cookieFile(platform: Platform): File? {
        val headers = cookieHeaders(platform).filter { (_, header) -> header.isNotBlank() }
        if (headers.isEmpty()) return null
        val content = NetscapeCookies.format(headers)
        val file = synchronized(sweepLock) {
            pruneCreatedFiles()
            val folder = ensureSigninDir(context.cacheDir)
            createPrivateCookieFile(folder).also { created ->
                runCatching { created.canonicalFile }.getOrNull()?.let { createdFiles += it }
            }
        }
        try {
            file.writeText(content)
        } catch (e: Throwable) {
            // Half-written cookies must not stay on disk, and nobody else has the file to delete.
            synchronized(sweepLock) {
                runCatching { file.canonicalFile }.getOrNull()?.let { createdFiles -= it }
            }
            file.delete()
            throw e
        }
        return file
    }

    /** The cookies WebView holds for each address of [platform], as (domain, header) pairs. */
    private fun cookieHeaders(platform: Platform): List<Pair<String, String>> =
        (SITES[platform] ?: emptyList()).map { domain ->
            domain to (runCatching { CookieManager.getInstance().getCookie("https://www.$domain") }.getOrNull() ?: "")
        }

    companion object {
        const val SIGNIN_DIR = "signin"

        private val OWNER_ONLY_DIR = PosixFilePermissions.fromString("rwx------")
        private val OWNER_ONLY_FILE = PosixFilePermissions.fromString("rw-------")

        private val sweepLock = Any()

        /** Cookie files created in this process; skipped by [clearStaleCookieFiles] so a running lookup is never disrupted. */
        private val createdFiles = mutableSetOf<File>()

        private val SITES = mapOf(
            Platform.YOUTUBE to listOf("youtube.com"),
            Platform.INSTAGRAM to listOf("instagram.com"),
            Platform.TIKTOK to listOf("tiktok.com"),
            Platform.TWITTER to listOf("x.com", "twitter.com"),
        )

        /** Cookies that exist only while signed in; their presence is how we tell. */
        private val LOGIN_COOKIES = mapOf(
            Platform.YOUTUBE to setOf("SAPISID", "__Secure-3PAPISID", "SID"),
            Platform.INSTAGRAM to setOf("sessionid"),
            Platform.TIKTOK to setOf("sessionid", "sid_tt"),
            Platform.TWITTER to setOf("auth_token"),
        )

        /**
         * Deletes orphaned temporary cookie files left in `[cacheDir]/[SIGNIN_DIR]` by a previous process.
         * Ignores missing folders, skips files created by this process, catches per-file deletion failures,
         * and touches nothing outside `[cacheDir]/[SIGNIN_DIR]`.
         */
        fun clearStaleCookieFiles(cacheDir: File) {
            synchronized(sweepLock) {
                pruneCreatedFiles()
                val folder = File(cacheDir, SIGNIN_DIR)
                if (!folder.isDirectory || Files.isSymbolicLink(folder.toPath())) return
                val entries = runCatching { folder.listFiles() }.getOrNull() ?: return
                for (entry in entries) {
                    val canonical = runCatching { entry.canonicalFile }.getOrNull()
                    if (canonical != null && canonical in createdFiles) continue
                    runCatching { deleteEntry(entry) }
                }
            }
        }

        private fun pruneCreatedFiles() {
            createdFiles.removeAll { !it.exists() }
        }

        private fun deleteEntry(entry: File) {
            val path = entry.toPath()
            if (Files.isSymbolicLink(path)) {
                Files.deleteIfExists(path)
                return
            }
            if (entry.isDirectory) {
                entry.listFiles()?.forEach { child -> runCatching { deleteEntry(child) } }
            }
            entry.delete()
        }

        private fun ensureSigninDir(cacheDir: File): File {
            val folder = File(cacheDir, SIGNIN_DIR)
            val path = folder.toPath()
            try {
                if (!folder.exists()) {
                    Files.createDirectories(path, PosixFilePermissions.asFileAttribute(OWNER_ONLY_DIR))
                }
                Files.setPosixFilePermissions(path, OWNER_ONLY_DIR)
            } catch (_: UnsupportedOperationException) {
                restrictDirFallback(folder)
            } catch (_: IOException) {
                restrictDirFallback(folder)
            }
            return folder
        }

        private fun restrictDirFallback(folder: File) {
            if (!folder.isDirectory) folder.mkdirs()
            folder.setReadable(false, false)
            folder.setWritable(false, false)
            folder.setExecutable(false, false)
            folder.setReadable(true, true)
            folder.setWritable(true, true)
            folder.setExecutable(true, true)
        }

        private fun createPrivateCookieFile(folder: File): File {
            return try {
                Files.createTempFile(
                    folder.toPath(),
                    "cookies-",
                    ".txt",
                    PosixFilePermissions.asFileAttribute(OWNER_ONLY_FILE),
                ).toFile()
            } catch (_: UnsupportedOperationException) {
                createPrivateCookieFileFallback(folder)
            }
        }

        private fun createPrivateCookieFileFallback(folder: File): File {
            val file = File.createTempFile("cookies-", ".txt", folder)
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            return file
        }
    }
}
