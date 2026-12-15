package com.chaya.app.download

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ProtocolException

/**
 * Follows HTTP redirects (301, 302, 303, 307, 308) with origin- and scheme-aware
 * credential handling so authenticated WebView cookies never leak across origins
 * or over cleartext HTTP downgrades.
 *
 * Clients installing this interceptor must disable OkHttp's built-in redirect
 * following ([OkHttpClient.Builder.followRedirects] and
 * [OkHttpClient.Builder.followSslRedirects] set to `false`); see [withSafeRedirects].
 */
class SafeRedirectInterceptor(
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    private val cookieLookup: ((url: String) -> String?)? = null,
) : Interceptor {

    init {
        require(maxRedirects >= 0) { "maxRedirects must be non-negative, was $maxRedirects" }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        var currentRequest = chain.request()
        var redirectCount = 0

        while (true) {
            if (chain.call().isCanceled()) {
                throw IOException("Canceled")
            }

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

            val previousUrl = currentRequest.url
            val targetUrl = previousUrl.resolve(rawLocation)
                ?.takeIf { it.scheme == "http" || it.scheme == "https" }
                ?: run {
                    response.close()
                    throw ProtocolException("Blocked redirect to unsupported URL")
                }

            val statusCode = response.code
            response.close()

            currentRequest = buildRedirectRequest(
                previousRequest = currentRequest,
                previousUrl = previousUrl,
                targetUrl = targetUrl,
                statusCode = statusCode,
            )
            redirectCount++
        }
    }

    private fun buildRedirectRequest(
        previousRequest: Request,
        previousUrl: HttpUrl,
        targetUrl: HttpUrl,
        statusCode: Int,
    ): Request {
        val sameOrigin = isSameOrigin(previousUrl, targetUrl)
        val builder = previousRequest.newBuilder().url(targetUrl)

        if (statusCode in METHOD_TO_GET_CODES &&
            previousRequest.method != "GET" &&
            previousRequest.method != "HEAD"
        ) {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }

        if (!sameOrigin) {
            builder.removeHeader("Cookie")
            builder.removeHeader("Authorization")
            builder.removeHeader("Host")

            // Never attach cookies on cleartext HTTP targets or HTTPS-to-HTTP downgrades.
            if (targetUrl.isHttps && cookieLookup != null) {
                val freshCookie = cookieLookup.invoke(targetUrl.toString())?.takeIf { it.isNotBlank() }
                if (freshCookie != null) {
                    builder.header("Cookie", freshCookie)
                }
            }
        }

        return builder.build()
    }

    companion object {
        const val DEFAULT_MAX_REDIRECTS = 10

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val METHOD_TO_GET_CODES = setOf(301, 302, 303)

        /** Whether [first] and [second] share the same scheme, host, and effective port. */
        internal fun isSameOrigin(first: HttpUrl, second: HttpUrl): Boolean =
            first.scheme == second.scheme &&
                first.host == second.host &&
                first.port == second.port
    }
}

/**
 * Returns an [OkHttpClient] with automatic OkHttp redirects disabled and
 * [SafeRedirectInterceptor] installed.
 */
fun OkHttpClient.withSafeRedirects(
    maxRedirects: Int = SafeRedirectInterceptor.DEFAULT_MAX_REDIRECTS,
    cookieLookup: ((url: String) -> String?)? = null,
): OkHttpClient {
    if (!followRedirects && !followSslRedirects && cookieLookup == null &&
        interceptors.any { it is SafeRedirectInterceptor }
    ) {
        return this
    }
    return newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            interceptors().removeAll { it is SafeRedirectInterceptor }
            addInterceptor(SafeRedirectInterceptor(maxRedirects = maxRedirects, cookieLookup = cookieLookup))
        }
        .build()
}
