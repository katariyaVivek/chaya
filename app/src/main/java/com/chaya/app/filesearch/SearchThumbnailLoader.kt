package com.chaya.app.filesearch

import android.content.Context
import coil3.ImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Isolated network fetcher and Coil [ImageLoader] for *Find files* thumbnails:
 * - No cookies (`CookieJar.NO_COOKIES`, plus stripping any `Cookie`/`Authorization` headers).
 * - Public internet addresses only, verified and pinned at connect time on every hop ([PublicOnlyDns]).
 * - HTTPS-only requests with at most [HttpsOnlyRedirectInterceptor.MAX_REDIRECTS] (3) `https://` redirect hops.
 */
internal object SearchThumbnailLoader {

    @Volatile
    private var cached: Pair<Context, ImageLoader>? = null

    fun forContext(context: Context): ImageLoader {
        val appContext = context.applicationContext ?: context
        cached?.let { (owner, loader) ->
            if (owner === appContext) return loader
        }
        return synchronized(this) {
            cached?.let { (owner, loader) ->
                if (owner === appContext) return@synchronized loader
            }
            createImageLoader(appContext).also { cached = appContext to it }
        }
    }

    fun createOkHttpClient(
        dns: Dns = Dns.SYSTEM,
        isPublic: (InetAddress) -> Boolean = ::isPublicAddress,
        maxRedirects: Int = HttpsOnlyRedirectInterceptor.MAX_REDIRECTS,
        configure: OkHttpClient.Builder.() -> Unit = {},
    ): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .dns(PublicOnlyDns(delegate = dns, isPublic = isPublic))
        .addInterceptor(HttpsOnlyRedirectInterceptor(maxRedirects = maxRedirects, isPublic = isPublic))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .apply(configure)
        .build()

    fun createImageLoader(
        context: Context,
        client: OkHttpClient = createOkHttpClient(),
    ): ImageLoader {
        val appContext = context.applicationContext ?: context
        return ImageLoader.Builder(appContext)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { client }))
            }
            .build()
    }
}

/**
 * Custom OkHttp [Dns] resolver that rejects any host resolving to an empty list or to any non-public
 * [InetAddress], and returns the exact verified addresses so OkHttp pins the connection.
 */
internal class PublicOnlyDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val isPublic: (InetAddress) -> Boolean = ::isPublicAddress,
) : Dns {

    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname).toList()
        if (resolved.isEmpty() || resolved.any { !isPublic(it) }) {
            throw UnknownHostException("Blocked non-public address for $hostname")
        }
        return resolved
    }
}

/**
 * Enforces HTTPS-only thumbnail fetches with at most [maxRedirects] `https://` redirect hops and no
 * `Cookie` or `Authorization` headers. Clients must disable OkHttp's automatic redirect following so
 * every hop is checked here and resolved through [PublicOnlyDns].
 */
internal class HttpsOnlyRedirectInterceptor(
    private val maxRedirects: Int = MAX_REDIRECTS,
    private val isPublic: (InetAddress) -> Boolean = ::isPublicAddress,
) : Interceptor {

    init {
        require(maxRedirects >= 0) { "maxRedirects must be non-negative, was $maxRedirects" }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = stripCredentials(chain.request())
        var redirectCount = 0

        while (true) {
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }
            if (!currentRequest.url.isHttps) {
                throw ProtocolException("Blocked non-HTTPS thumbnail request")
            }
            refuseLocalAddress(currentRequest.url.host)

            val response = chain.proceed(currentRequest)
            if (response.code !in REDIRECT_CODES) {
                return response
            }

            val rawLocation = response.header("Location")?.trim()
            if (rawLocation.isNullOrEmpty()) {
                return response
            }

            if (redirectCount >= maxRedirects) {
                response.close()
                throw ProtocolException("Too many redirects (exceeded $maxRedirects)")
            }

            val targetUrl = currentRequest.url.resolve(rawLocation)
                ?.takeIf { it.isHttps }
                ?: run {
                    response.close()
                    throw ProtocolException("Blocked non-HTTPS redirect")
                }

            val statusCode = response.code
            response.close()

            currentRequest = buildRedirectRequest(
                previousRequest = currentRequest,
                targetUrl = targetUrl,
                statusCode = statusCode,
            )
            redirectCount++
        }
    }

    /** OkHttp connects to a host that is already an address without asking [PublicOnlyDns], so it is checked here. */
    private fun refuseLocalAddress(host: String) {
        val isAddress = ':' in host || host.all { it.isDigit() || it == '.' }
        if (isAddress && !isPublic(InetAddress.getByName(host))) {
            throw UnknownHostException("Blocked non-public address $host")
        }
    }

    private fun stripCredentials(request: Request): Request =
        if (request.header("Cookie") == null && request.header("Authorization") == null) {
            request
        } else {
            request.newBuilder()
                .removeHeader("Cookie")
                .removeHeader("Authorization")
                .build()
        }

    private fun buildRedirectRequest(
        previousRequest: Request,
        targetUrl: okhttp3.HttpUrl,
        statusCode: Int,
    ): Request {
        val builder = previousRequest.newBuilder()
            .url(targetUrl)
            .removeHeader("Cookie")
            .removeHeader("Authorization")
            .removeHeader("Host")

        if (statusCode in METHOD_TO_GET_CODES &&
            previousRequest.method != "GET" &&
            previousRequest.method != "HEAD"
        ) {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }

        return builder.build()
    }

    companion object {
        const val MAX_REDIRECTS = 3

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val METHOD_TO_GET_CODES = setOf(301, 302, 303)
    }
}

/**
 * Whether [address] is a globally routable public internet address. Rejects loopback, site-local,
 * link-local, multicast, unspecified, CGNAT (`100.64.0.0/10`), documentation/benchmark/reserved
 * IPv4 blocks, IPv6 unique local (`fc00::/7`), non-global IPv6 prefixes, and IPv4-mapped / NAT64 /
 * 6to4 addresses embedding non-public IPv4 addresses.
 */
internal fun isPublicAddress(address: InetAddress): Boolean {
    val bytes = address.address
    return when (bytes.size) {
        4 -> !isLocalFlagged(address) && isPublicIpv4(bytes, offset = 0)
        16 -> isPublicIpv6(address, bytes)
        else -> false
    }
}

private fun isLocalFlagged(address: InetAddress): Boolean =
    address.isAnyLocalAddress ||
        address.isLoopbackAddress ||
        address.isLinkLocalAddress ||
        address.isSiteLocalAddress ||
        address.isMulticastAddress

private fun isPublicIpv4(bytes: ByteArray, offset: Int): Boolean {
    val b0 = bytes[offset].toInt() and 0xFF
    val b1 = bytes[offset + 1].toInt() and 0xFF
    val b2 = bytes[offset + 2].toInt() and 0xFF
    return when {
        b0 == 0 -> false // 0.0.0.0/8 (unspecified / this network)
        b0 == 10 -> false // 10.0.0.0/8 (RFC 1918 private)
        b0 == 100 && (b1 and 0xC0) == 64 -> false // 100.64.0.0/10 (RFC 6598 CGNAT)
        b0 == 127 -> false // 127.0.0.0/8 (loopback)
        b0 == 169 && b1 == 254 -> false // 169.254.0.0/16 (link-local)
        b0 == 172 && (b1 and 0xF0) == 16 -> false // 172.16.0.0/12 (RFC 1918 private)
        b0 == 192 && b1 == 0 && b2 == 0 -> false // 192.0.0.0/24 (IETF protocol assignments)
        b0 == 192 && b1 == 0 && b2 == 2 -> false // 192.0.2.0/24 (TEST-NET-1)
        b0 == 192 && b1 == 168 -> false // 192.168.0.0/16 (RFC 1918 private)
        b0 == 198 && (b1 and 0xFE) == 18 -> false // 198.18.0.0/15 (benchmarking)
        b0 == 198 && b1 == 51 && b2 == 100 -> false // 198.51.100.0/24 (TEST-NET-2)
        b0 == 203 && b1 == 0 && b2 == 113 -> false // 203.0.113.0/24 (TEST-NET-3)
        b0 >= 224 -> false // 224.0.0.0/4 (multicast) and 240.0.0.0/4 (reserved / broadcast)
        else -> true
    }
}

private fun isPublicIpv6(address: InetAddress, bytes: ByteArray): Boolean {
    // IPv4-mapped IPv6 (::ffff:0:0/96): validate the embedded IPv4 address.
    if (isIpv4MappedIpv6(bytes)) {
        return isPublicIpv4(bytes, offset = 12)
    }
    if (isLocalFlagged(address)) {
        return false
    }
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    val b3 = bytes[3].toInt() and 0xFF

    // Unique Local Address (fc00::/7)
    if ((b0 and 0xFE) == 0xFC) return false
    // Link-local (fe80::/10) and deprecated site-local (fec0::/10)
    if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
    if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false
    // Multicast (ff00::/8)
    if (b0 == 0xFF) return false
    // Documentation (2001:db8::/32)
    if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
    // 6to4 (2002::/16): embeds IPv4 in bytes 2..5
    if (b0 == 0x20 && b1 == 0x02) {
        return isPublicIpv4(bytes, offset = 2)
    }
    // NAT64 well-known prefix (64:ff9b::/96): embeds IPv4 in bytes 12..15
    if (isNat64WellKnownPrefix(bytes)) {
        return isPublicIpv4(bytes, offset = 12)
    }
    // Only IANA Global Unicast (2000::/3) is globally routable.
    return (b0 and 0xE0) == 0x20
}

private fun isIpv4MappedIpv6(bytes: ByteArray): Boolean {
    for (i in 0 until 10) {
        if (bytes[i] != 0.toByte()) return false
    }
    return (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
}

private fun isNat64WellKnownPrefix(bytes: ByteArray): Boolean {
    if ((bytes[0].toInt() and 0xFF) != 0x00 ||
        (bytes[1].toInt() and 0xFF) != 0x64 ||
        (bytes[2].toInt() and 0xFF) != 0xFF ||
        (bytes[3].toInt() and 0xFF) != 0x9B
    ) {
        return false
    }
    for (i in 4 until 12) {
        if (bytes[i] != 0.toByte()) return false
    }
    return true
}
