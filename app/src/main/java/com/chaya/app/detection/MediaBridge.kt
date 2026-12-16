package com.chaya.app.detection

import android.webkit.JavascriptInterface
import com.chaya.app.model.DetectedMedia
import com.chaya.app.model.DetectionSource
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Keeps each main-document bridge capability beyond practical guessing reach. */
private const val NAVIGATION_CAPABILITY_BYTES = 32

/** Bounds native verification work even when a page repeatedly reports unique endpoints. */
private const val MAX_THOROUGH_SCAN_CANDIDATES = 10

/** Answer types that are always one piece of a stream (MPEG-TS, ISO segments), never a file to save. */
private val STREAM_PIECE_TYPES = setOf("video/mp2t", "audio/mp2t", "video/iso.segment", "audio/iso.segment")

/** Rebinds media destinations safely when the retained WebView returns to its browser screen. */
private data class MediaBridgeCallbacks(
    val onMediaDetected: (DetectedMedia, Long) -> Unit,
    val onMediaCandidate: (DetectedMedia, Long) -> Unit,
    val onPageMeta: (PageMeta, Long) -> Unit,
)

/** Enforces the user's scan consent in native code instead of trusting an arbitrary page script. */
private class MediaBridgeScanState {
    /** Records whether the visible browser UI has authorized deeper verification for this document. */
    private val thoroughScanAuthorized = AtomicBoolean(false)

    /** Deduplicates native verification requests independently of JavaScript's mutable page state. */
    private val reservedCandidateUrls = ConcurrentHashMap.newKeySet<String>()

    /** Prevents one opted-in document from consuming unbounded network and coroutine resources. */
    private val reservedCandidateCount = AtomicInteger(0)

    /** Enables deeper verification only after BrowserScreen receives the user's explicit action. */
    fun authorizeThoroughScan() {
        thoroughScanAuthorized.set(true)
    }

    /** Reserves one unique candidate only when native consent and the per-page limit both permit it. */
    fun reserveCandidate(url: String): Boolean {
        val normalizedUrl = url.substringBefore('#')
        if (!thoroughScanAuthorized.get() || !reservedCandidateUrls.add(normalizedUrl)) return false

        while (true) {
            val currentCount = reservedCandidateCount.get()
            if (currentCount >= MAX_THOROUGH_SCAN_CANDIDATES) {
                reservedCandidateUrls.remove(normalizedUrl)
                return false
            }
            if (reservedCandidateCount.compareAndSet(currentCount, currentCount + 1)) {
                return true
            }
        }
    }
}

/** Binds a token and native consent state to one top-level document generation. */
private data class MediaBridgeSession(
    val capability: String,
    val pageUrl: String,
    val navigationGeneration: Long,
    val scanState: MediaBridgeScanState = MediaBridgeScanState(),
)

/**
 * Receives media reports from the injected main-document detector without
 * trusting calls made by arbitrary WebView frames.
 *
 * `addJavascriptInterface` exposes this object to every frame, including
 * cross-origin iframes. Every exposed callback therefore requires a random
 * capability that BrowserScreen injects only into the active top-level page.
 */
class MediaBridge(
    onMediaDetected: (DetectedMedia, Long) -> Unit,
    onMediaCandidate: (DetectedMedia, Long) -> Unit = { _, _ -> },
    onPageMeta: (PageMeta, Long) -> Unit = { _, _ -> },
    /** Whether the browser requested an address for the current page, in any frame ([MediaInterceptor.wasRequested]). */
    private val wasRequested: (String) -> Boolean = { false },
) {
    /** Produces unpredictable tokens so iframe guesses cannot invoke native code. */
    private val secureRandom = SecureRandom()

    /** Rebinds media destinations safely when Compose reattaches the retained WebView. */
    private val callbacks = AtomicReference(
        MediaBridgeCallbacks(onMediaDetected, onMediaCandidate, onPageMeta),
    )

    /** Publishes one capability, source page, and native scan state across WebView callback threads. */
    private val activeSession = AtomicReference<MediaBridgeSession?>(null)

    /** Starts a document boundary and returns the sole capability accepted for that exact generation. */
    fun beginNavigation(pageUrl: String, navigationGeneration: Long): String {
        val bytes = ByteArray(NAVIGATION_CAPABILITY_BYTES)
        secureRandom.nextBytes(bytes)
        val capability = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)
        activeSession.set(
            MediaBridgeSession(
                capability = capability,
                pageUrl = pageUrl,
                navigationGeneration = navigationGeneration,
            )
        )
        return capability
    }

    /** Immediately rejects reports from the document being navigated away from. */
    fun invalidateNavigation() {
        activeSession.set(null)
    }

    /** Authorizes native fetch/XHR verification only for the document represented by the tapped affordance. */
    fun enableThoroughScan(pageUrl: String, navigationGeneration: Long): Boolean {
        val session = activeSession.get() ?: return false
        if (session.pageUrl != pageUrl || session.navigationGeneration != navigationGeneration) {
            return false
        }

        session.scanState.authorizeThoroughScan()
        return activeSession.get() === session
    }

    /** Replaces stale destination callbacks after the singleton WebView returns to BrowserScreen. */
    fun updateCallbacks(
        onMediaDetected: (DetectedMedia, Long) -> Unit,
        onMediaCandidate: (DetectedMedia, Long) -> Unit,
        onPageMeta: (PageMeta, Long) -> Unit = { _, _ -> },
    ) {
        callbacks.set(MediaBridgeCallbacks(onMediaDetected, onMediaCandidate, onPageMeta))
    }

    /** Accepts DOM reports only when their document holds the active capability. */
    @JavascriptInterface
    fun onMediaDetected(capability: String?, url: String?, tagName: String?) {
        val session = activeSessionFor(capability) ?: return
        report(session, url, tagName, null)
    }

    /** Preserves MIME hints from DOM, fetch, and XHR reports behind the capability boundary. */
    @JavascriptInterface
    fun onMediaDetectedWithType(
        capability: String?,
        url: String?,
        tagName: String?,
        typeAttr: String?,
    ) {
        val session = activeSessionFor(capability) ?: return
        report(session, url, tagName, typeAttr)
    }

    /** Routes an opted-in unknown endpoint to native MIME verification only from its own page origin. */
    @JavascriptInterface
    fun onMediaCandidate(capability: String?, rawUrl: String?, source: String?) {
        val session = activeSessionFor(capability) ?: return

        val url = rawUrl?.trim()?.substringBefore('#')?.takeIf(::isHttpUrl) ?: return
        val isFetchOrXhr = source?.equals("fetch", ignoreCase = true) == true ||
            source?.equals("xhr", ignoreCase = true) == true

        if (!isFetchOrXhr || !isSameOrigin(session.pageUrl, url)) return
        if (!session.scanState.reserveCandidate(url) || activeSession.get() !== session) return

        callbacks.get().onMediaCandidate(
            DetectedMedia(
                url = url,
                pageUrl = session.pageUrl,
                mimeType = null,
                source = DetectionSource.XHR_FETCH,
            ),
            session.navigationGeneration,
        )
    }

    /**
     * Media a player embedded from another server found, relayed by the page's detector (which holds the
     * capability) from `chaya_frame_agent.js` in the frame. Believed only for an address the browser requested for
     * this page; [frameUrl], the player's page, becomes the download's referrer.
     */
    @JavascriptInterface
    fun onFrameMedia(
        capability: String?,
        rawUrl: String?,
        tagName: String?,
        kind: String?,
        contentType: String?,
        frameUrl: String?,
    ) {
        val session = activeSessionFor(capability) ?: return
        val url = rawUrl?.trim()?.substringBefore('#')?.takeIf(::isHttpUrl) ?: return
        if (!wasRequested(url)) return
        val type = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        // A piece of a stream, whatever its address looks like; the frame agent leaves these out too.
        if (type in STREAM_PIECE_TYPES) return
        val mime = when (kind) {
            "hls" -> "application/vnd.apple.mpegurl"
            "dash" -> "application/dash+xml"
            else -> type?.takeIf { it.startsWith("video/") || it.startsWith("audio/") } ?: mimeTypeFor(tagName, url)
        }
        if (activeSession.get() !== session) return
        callbacks.get().onMediaDetected(
            DetectedMedia(
                url = url,
                pageUrl = session.pageUrl,
                mimeType = mime,
                source = detectionSourceFor(tagName),
                refererUrl = frameUrl?.trim()?.substringBefore('#')?.takeIf(::isHttpUrl),
            ),
            session.navigationGeneration,
        )
    }

    /**
     * Accepts page and player hints used only to rank and name media, from the
     * capability-holding main document; malformed or oversized reports are dropped.
     */
    @JavascriptInterface
    fun onPageMeta(capability: String?, json: String?) {
        val session = activeSessionFor(capability) ?: return
        val meta = PageMetaParser.parse(json) ?: return
        if (activeSession.get() !== session) return
        callbacks.get().onPageMeta(meta, session.navigationGeneration)
    }

    /** Avoids comparing malformed token sizes while preserving constant-time checks for viable capabilities. */
    private fun activeSessionFor(capability: String?): MediaBridgeSession? {
        val active = activeSession.get() ?: return null
        val provided = capability ?: return null
        if (provided.length != active.capability.length) return null

        return active.takeIf {
            MessageDigest.isEqual(
                it.capability.toByteArray(StandardCharsets.US_ASCII),
                provided.toByteArray(StandardCharsets.US_ASCII),
            )
        }
    }

    /** Creates a detected-media record only for directly downloadable HTTP(S) targets. */
    private fun report(
        session: MediaBridgeSession,
        rawUrl: String?,
        tagName: String?,
        typeAttr: String?,
    ) {
        val url = rawUrl?.trim()?.takeIf(::isHttpUrl) ?: return

        val mime = typeAttr?.trim()?.takeIf { it.isNotEmpty() }
            ?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
            ?: mimeTypeFor(tagName, url)

        if (activeSession.get() !== session) return

        callbacks.get().onMediaDetected(
            DetectedMedia(
                url = url,
                pageUrl = session.pageUrl,
                mimeType = mime,
                source = detectionSourceFor(tagName),
            ),
            session.navigationGeneration,
        )
    }

    /** Rejects malformed, non-web, and hostless targets before they can reach download state. */
    private fun isHttpUrl(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        return parsed.host != null &&
            (parsed.scheme.equals("http", ignoreCase = true) ||
                parsed.scheme.equals("https", ignoreCase = true))
    }

    /** Labels network-hook reports separately from DOM discoveries in the media sheet. */
    private fun detectionSourceFor(tagName: String?): DetectionSource {
        return when (tagName?.uppercase(Locale.ROOT)) {
            "FETCH", "XHR" -> DetectionSource.XHR_FETCH
            else -> DetectionSource.DOM
        }
    }

    /** Restricts authenticated verification requests to the active document's exact HTTP origin. */
    private fun isSameOrigin(pageUrl: String, targetUrl: String): Boolean {
        val page = runCatching { URI(pageUrl) }.getOrNull() ?: return false
        val target = runCatching { URI(targetUrl) }.getOrNull() ?: return false
        val pageHost = page.host ?: return false
        val targetHost = target.host ?: return false

        if (!page.scheme.equals(target.scheme, ignoreCase = true)) return false
        if (!pageHost.equals(targetHost, ignoreCase = true)) return false
        return effectivePort(page) == effectivePort(target)
    }

    /** Normalizes default HTTP(S) ports so equivalent serialized origins remain equal. */
    private fun effectivePort(uri: URI): Int {
        if (uri.port != -1) return uri.port
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }

    /**
     * Supplies MIME hints for video and audio tags lacking a type attribute. A player given a stream's playlist as its
     * source (`<video src="….m3u8">`, as sites do where the browser plays HLS itself) is that stream's type: called
     * "video/mp4", its qualities were read as one plain file's, and there were none.
     */
    private fun mimeTypeFor(tagName: String?, url: String): String? {
        when (MediaUrlClassifier.extensionOf(url)) {
            "m3u8" -> return "application/vnd.apple.mpegurl"
            "mpd" -> return "application/dash+xml"
        }
        return when (tagName?.uppercase(Locale.ROOT)) {
            "VIDEO" -> "video/mp4"
            "AUDIO" -> "audio/mpeg"
            else -> null
        }
    }
}
