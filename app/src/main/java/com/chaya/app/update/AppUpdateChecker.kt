package com.chaya.app.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * The single state value produced by [AppUpdateChecker].
 */
sealed interface AppUpdateState {
    /** No check has succeeded yet. */
    data object Unknown : AppUpdateState

    /** The installed version is at least as new as the latest eligible GitHub release. */
    data object UpToDate : AppUpdateState

    /** A newer stable release is published on GitHub. */
    data class Available(
        val version: String,
        val releaseUrl: String,
    ) : AppUpdateState

    /** The latest check attempt failed; nothing was recorded so the next launch will try again. */
    data class Failed(
        val reason: String,
    ) : AppUpdateState

    /** Whether a newer release is waiting for the user. */
    val isUpdateAvailable: Boolean
        get() = this is Available
}

/**
 * App-private JSON cache for [AppUpdateChecker].
 *
 * Stores the timestamp of the last successful check, the response ETag (for `If-None-Match`), and
 * the latest release metadata when an eligible release was seen. Failed checks are never written.
 */
class AppUpdateCache(
    private val file: File,
) {
    data class Entry(
        val checkedAtMillis: Long,
        val etag: String?,
        val latestVersion: String?,
        val releaseUrl: String?,
    )

    @Synchronized
    fun read(): Entry? {
        if (!file.isFile) return null
        return runCatching {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            if (!json.has("checkedAtMillis") || json.isNull("checkedAtMillis")) return null
            val checkedAtMillis = json.getLong("checkedAtMillis")
            val etag = json.optStringOrNull("etag")
            val latestVersion = json.optStringOrNull("latestVersion")
            val rawUrl = json.optStringOrNull("releaseUrl")
            val validatedUrl = rawUrl?.let { AppUpdateChecker.validateReleaseUrl(it) }
            Entry(
                checkedAtMillis = checkedAtMillis,
                etag = etag,
                latestVersion = latestVersion,
                releaseUrl = validatedUrl,
            )
        }.getOrNull()
    }

    @Synchronized
    fun write(entry: Entry) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val json = JSONObject().apply {
            put("checkedAtMillis", entry.checkedAtMillis)
            entry.etag?.let { put("etag", it) }
            entry.latestVersion?.let { put("latestVersion", it) }
            entry.releaseUrl?.let { put("releaseUrl", AppUpdateChecker.validateReleaseUrl(it)) }
        }
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(json.toString(1), Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.delete()
            if (!temp.renameTo(file)) {
                temp.delete()
                throw IOException("Could not write update cache to ${file.name}")
            }
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        val value = opt(key) as? String ?: return null
        return value.ifEmpty { null }
    }
}

/**
 * Checks GitHub's latest release endpoint for a newer Android release of Chaya at most once every
 * 24 hours.
 *
 * Strictly read-only: sends no cookies and nothing about the user or device, never downloads or
 * installs an APK, and validates that any release link stays on `https://github.com/katariyaVivek/chaya/releases/`.
 */
class AppUpdateChecker(
    private val installedVersion: String,
    cacheFile: File,
    client: OkHttpClient = defaultClient(),
    private val releaseUrl: HttpUrl = DEFAULT_RELEASE_URL,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Requires HTTPS for the GitHub API URL and any redirects; disable only in local cleartext tests. */
    private val requireHttps: Boolean = true,
) {
    private val cache = AppUpdateCache(cacheFile)

    private val httpClient: OkHttpClient = if (
        !client.followRedirects &&
        !client.followSslRedirects &&
        client.cookieJar === CookieJar.NO_COOKIES
    ) {
        client
    } else {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }

    private val allowedApiHosts: Set<String> = setOf(releaseUrl.host.lowercase(Locale.ROOT))

    init {
        require(!requireHttps || releaseUrl.isHttps) { "GitHub Releases API URL must use HTTPS" }
    }

    /**
     * Returns whether a network check is due at [nowMillis].
     *
     * Never-checked state is due, a clock set backwards (`nowMillis < lastCheckedAt`) counts as due,
     * and elapsed time >= 24 hours counts as due.
     */
    fun isCheckDue(nowMillis: Long = clock()): Boolean {
        val lastCheckedAt = cache.read()?.checkedAtMillis ?: return true
        return nowMillis < lastCheckedAt || nowMillis - lastCheckedAt >= CHECK_INTERVAL_MILLIS
    }

    /**
     * Returns the state derived from the last successful check without touching the network.
     *
     * Compares any cached version against the currently [installedVersion], so upgrading the app
     * immediately clears a previously cached update.
     */
    fun cachedState(): AppUpdateState {
        val entry = cache.read() ?: return AppUpdateState.Unknown
        return stateFromEntry(entry)
    }

    /**
     * Runs a network check if one is due; otherwise returns [cachedState] without contacting GitHub.
     */
    suspend fun checkIfDue(): AppUpdateState {
        val now = clock()
        if (!isCheckDue(now)) {
            return cachedState()
        }
        return check()
    }

    /**
     * Queries GitHub Releases immediately and updates the cache only when the check succeeds.
     */
    suspend fun check(): AppUpdateState = withContext(Dispatchers.IO) {
        val now = clock()
        val previous = cache.read()
        val request = Request.Builder()
            .url(releaseUrl)
            .header("Accept", GITHUB_ACCEPT_HEADER)
            .header("User-Agent", MINIMAL_USER_AGENT)
            .apply {
                previous?.etag?.let { header("If-None-Match", it) }
            }
            .build()

        try {
            executeWithAllowedRedirects(request).use { response ->
                if (response.code == 304) {
                    if (previous == null) {
                        return@withContext AppUpdateState.Failed("HTTP 304 without cached release")
                    }
                    val refreshed = previous.copy(
                        checkedAtMillis = now,
                        etag = response.header("ETag") ?: previous.etag,
                    )
                    cache.write(refreshed)
                    return@withContext stateFromEntry(refreshed)
                }

                if (!response.isSuccessful) {
                    return@withContext AppUpdateState.Failed("HTTP ${response.code}")
                }

                val bodyText = readBoundedBody(response)
                val json = JSONObject(bodyText)
                val etag = response.header("ETag")

                val isDraft = json.optBoolean("draft", false)
                val isPrerelease = json.optBoolean("prerelease", false)
                if (isDraft || isPrerelease) {
                    cache.write(
                        AppUpdateCache.Entry(
                            checkedAtMillis = now,
                            etag = etag,
                            latestVersion = null,
                            releaseUrl = null,
                        )
                    )
                    return@withContext AppUpdateState.UpToDate
                }

                val rawTag = json.opt("tag_name") as? String
                    ?: return@withContext AppUpdateState.Failed("Missing tag_name in release response")

                val parsedLatest = AppVersion.parse(rawTag)
                if (parsedLatest == null) {
                    cache.write(
                        AppUpdateCache.Entry(
                            checkedAtMillis = now,
                            etag = etag,
                            latestVersion = null,
                            releaseUrl = null,
                        )
                    )
                    return@withContext AppUpdateState.UpToDate
                }

                val rawHtmlUrl = json.opt("html_url") as? String
                val validatedUrl = validateReleaseUrl(rawHtmlUrl)
                val entry = AppUpdateCache.Entry(
                    checkedAtMillis = now,
                    etag = etag,
                    latestVersion = parsedLatest.toString(),
                    releaseUrl = validatedUrl,
                )
                cache.write(entry)
                stateFromEntry(entry)
            }
        } catch (e: IOException) {
            AppUpdateState.Failed(e.message ?: "Network error")
        } catch (e: JSONException) {
            AppUpdateState.Failed(e.message ?: "Malformed JSON")
        }
    }

    private fun stateFromEntry(entry: AppUpdateCache.Entry): AppUpdateState {
        val latest = entry.latestVersion?.let(AppVersion::parse) ?: return AppUpdateState.UpToDate
        val current = AppVersion.parse(installedVersion) ?: return AppUpdateState.UpToDate
        return if (latest > current) {
            AppUpdateState.Available(
                version = latest.toString(),
                releaseUrl = validateReleaseUrl(entry.releaseUrl),
            )
        } else {
            AppUpdateState.UpToDate
        }
    }

    private fun executeWithAllowedRedirects(initialRequest: Request): Response {
        var current = initialRequest
        if (requireHttps && !current.url.isHttps) {
            throw IOException("Refused cleartext request to ${current.url.host}")
        }
        if (current.url.host.lowercase(Locale.ROOT) !in allowedApiHosts) {
            throw IOException("Refused request to disallowed host ${current.url.host}")
        }
        var redirects = 0
        while (true) {
            val response = httpClient.newCall(current).execute()
            if (response.code !in REDIRECT_CODES) return response
            val location = response.header("Location")?.trim()
            if (location.isNullOrEmpty()) return response
            if (redirects >= MAX_REDIRECTS) {
                response.close()
                throw IOException("Too many redirects (exceeded $MAX_REDIRECTS)")
            }
            val target = current.url.resolve(location)
            if (target == null) {
                response.close()
                throw IOException("Blocked redirect to invalid URL")
            }
            if ((requireHttps && !target.isHttps) || (current.url.isHttps && !target.isHttps)) {
                response.close()
                throw IOException("Blocked insecure redirect to ${target.scheme}://${target.host}")
            }
            if (target.host.lowercase(Locale.ROOT) !in allowedApiHosts) {
                response.close()
                throw IOException("Blocked redirect to disallowed host ${target.host}")
            }
            response.close()
            current = current.newBuilder().url(target).build()
            redirects++
        }
    }

    private fun readBoundedBody(response: Response): String {
        val body = response.body ?: throw IOException("Empty response body")
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("Release response exceeded $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val CHECK_INTERVAL_MILLIS: Long = 24L * 60 * 60 * 1000
        const val FALLBACK_RELEASES_URL: String = "https://github.com/katariyaVivek/chaya/releases"
        const val GITHUB_ACCEPT_HEADER: String = "application/vnd.github+json"
        const val MINIMAL_USER_AGENT: String = "Chaya"
        const val MAX_RESPONSE_BYTES: Long = 1L * 1024 * 1024
        const val MAX_REDIRECTS: Int = 5

        val DEFAULT_RELEASE_URL: HttpUrl =
            "https://api.github.com/repos/katariyaVivek/chaya/releases/latest".toHttpUrl()

        private const val ALLOWED_RELEASE_HOST = "github.com"
        private const val ALLOWED_RELEASE_PATH_PREFIX = "/katariyaVivek/chaya/releases/"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

        /**
         * Validates that [rawUrl] is an HTTPS link on `github.com` under
         * `/katariyaVivek/chaya/releases/`. Returns [FALLBACK_RELEASES_URL] otherwise.
         */
        fun validateReleaseUrl(rawUrl: String?): String {
            if (rawUrl.isNullOrBlank()) return FALLBACK_RELEASES_URL
            val url = rawUrl.trim().toHttpUrlOrNull() ?: return FALLBACK_RELEASES_URL
            if (!url.isHttps) return FALLBACK_RELEASES_URL
            if (url.host.lowercase(Locale.ROOT) != ALLOWED_RELEASE_HOST) return FALLBACK_RELEASES_URL
            if (url.port != 443) return FALLBACK_RELEASES_URL
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return FALLBACK_RELEASES_URL
            if (!url.encodedPath.startsWith(ALLOWED_RELEASE_PATH_PREFIX)) return FALLBACK_RELEASES_URL
            if (url.pathSegments.any { it == "." || it == ".." }) return FALLBACK_RELEASES_URL
            return url.toString()
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }
}
