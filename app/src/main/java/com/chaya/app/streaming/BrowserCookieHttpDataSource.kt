package com.chaya.app.streaming

import android.net.Uri
import android.webkit.CookieManager
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

/** What the browser would send to [url]: its cookie store applies each cookie's Domain, Path and Secure. */
internal fun browserCookies(url: String): String? = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()

/**
 * A stream's requests as the browser makes them: OkHttp-backed Media3 [HttpDataSource] that follows redirects itself
 * and asks [cookiesFor] at every hop for the cookies of that hop's own address. With the browser's cookie store, that is
 * what the page would send there: a cookie goes only to the domain and path it was set for, a Secure one only over HTTPS,
 * so one site's sign-in never reaches another site's server, a redirect to a sibling host keeps the cookies it shares, and
 * two downloads at once each send their own. A Cookie header from anywhere else is dropped.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class BrowserCookieHttpDataSource internal constructor(
    private val client: OkHttpClient,
    /** Every header but Cookie, for a request that starts at this address. */
    private val headersFor: (url: String) -> Map<String, String>,
    private val cookiesFor: (url: String) -> String? = ::browserCookies,
) : BaseDataSource(/* isNetwork= */ true), HttpDataSource {

    private val requestProperties = HttpDataSource.RequestProperties()

    private var dataSpec: DataSpec? = null
    private var response: Response? = null
    private var responseByteStream: InputStream? = null
    private var opened = false
    private var bytesToRead = 0L
    private var bytesRead = 0L

    override fun getUri(): Uri? = response?.request?.url?.toString()?.let(Uri::parse)

    override fun getResponseCode(): Int = response?.code ?: -1

    override fun getResponseHeaders(): Map<String, List<String>> =
        response?.headers?.toMultimap() ?: emptyMap()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties.set(name, value)
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun open(dataSpec: DataSpec): Long {
        this.dataSpec = dataSpec
        bytesRead = 0L
        bytesToRead = 0L
        transferInitializing(dataSpec)

        val initialUrlString = dataSpec.uri.toString()
        val initialHttpUrl = initialUrlString.toHttpUrlOrNull()
            ?: throw HttpDataSource.HttpDataSourceException(
                "Malformed URL: $initialUrlString",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )

        val finalResponse = executeWithRedirects(
            dataSpec = dataSpec,
            initialUrl = initialHttpUrl,
            headers = headersFor(initialUrlString),
        )
        this.response = finalResponse

        val responseCode = finalResponse.code
        val responseHeaders = finalResponse.headers.toMultimap()

        if (!finalResponse.isSuccessful) {
            if (responseCode == HTTP_RANGE_NOT_SATISFIABLE) {
                val documentSize = HttpUtil.getDocumentSize(finalResponse.header("Content-Range"))
                if (dataSpec.position == documentSize) {
                    opened = true
                    transferStarted(dataSpec)
                    return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else 0L
                }
            }
            val errorBody = try {
                finalResponse.body?.bytes() ?: ByteArray(0)
            } catch (_: IOException) {
                ByteArray(0)
            }
            closeConnectionQuietly()
            val cause = if (responseCode == HTTP_RANGE_NOT_SATISFIABLE) {
                DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            } else {
                null
            }
            throw HttpDataSource.InvalidResponseCodeException(
                responseCode,
                finalResponse.message,
                cause,
                responseHeaders,
                dataSpec,
                errorBody,
            )
        }

        val body = finalResponse.body
            ?: run {
                closeConnectionQuietly()
                throw HttpDataSource.HttpDataSourceException(
                    "Empty response body",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

        val bytesToSkip = if (responseCode == HttpURLConnection.HTTP_OK && dataSpec.position != 0L) {
            dataSpec.position
        } else {
            0L
        }

        if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            bytesToRead = dataSpec.length
        } else {
            val contentLength = HttpUtil.getContentLength(
                finalResponse.header("Content-Length"),
                finalResponse.header("Content-Range"),
            )
            bytesToRead = if (contentLength != C.LENGTH_UNSET.toLong()) {
                (contentLength - bytesToSkip).coerceAtLeast(0L)
            } else {
                C.LENGTH_UNSET.toLong()
            }
        }

        responseByteStream = body.byteStream()
        opened = true
        transferStarted(dataSpec)

        try {
            skipFully(bytesToSkip, dataSpec)
        } catch (e: HttpDataSource.HttpDataSourceException) {
            closeConnectionQuietly()
            opened = false
            throw e
        }

        return bytesToRead
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val currentDataSpec = dataSpec ?: return C.RESULT_END_OF_INPUT
        val stream = responseByteStream ?: return C.RESULT_END_OF_INPUT

        val readLength = if (bytesToRead != C.LENGTH_UNSET.toLong()) {
            val bytesRemaining = bytesToRead - bytesRead
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            minOf(length.toLong(), bytesRemaining).toInt()
        } else {
            length
        }

        val read = try {
            stream.read(buffer, offset, readLength)
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e,
                currentDataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }

        if (read == -1) return C.RESULT_END_OF_INPUT
        bytesRead += read
        bytesTransferred(read)
        return read
    }

    override fun close() {
        if (opened) {
            opened = false
            transferEnded()
        }
        closeConnectionQuietly()
        dataSpec = null
    }

    private fun executeWithRedirects(
        dataSpec: DataSpec,
        initialUrl: HttpUrl,
        headers: Map<String, String>,
    ): Response {
        var currentUrl = initialUrl
        var currentMethod = dataSpec.httpMethod
        var currentBody = dataSpec.httpBody

        for (redirectCount in 0..MAX_REDIRECTS) {
            val request = buildRequest(
                url = currentUrl,
                method = currentMethod,
                body = currentBody,
                dataSpec = dataSpec,
                headers = headers,
                cookie = cookiesFor(currentUrl.toString())?.takeIf { it.isNotBlank() },
            )

            val hopResponse = try {
                client.newCall(request).execute()
            } catch (e: IOException) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    e,
                    dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            if (!isRedirectCode(hopResponse.code)) {
                return hopResponse
            }

            val location = hopResponse.header("Location")
            if (location.isNullOrBlank()) {
                return hopResponse
            }

            if (redirectCount >= MAX_REDIRECTS) {
                hopResponse.close()
                throw HttpDataSource.HttpDataSourceException(
                    "Too many redirects: ${redirectCount + 1}",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            val nextUrl = hopResponse.request.url.resolve(location)
            val code = hopResponse.code
            hopResponse.close()

            if (nextUrl == null || (nextUrl.scheme != "http" && nextUrl.scheme != "https")) {
                throw HttpDataSource.HttpDataSourceException(
                    "Invalid redirect location: $location",
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }

            if (currentMethod == DataSpec.HTTP_METHOD_POST &&
                (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER)
            ) {
                currentMethod = DataSpec.HTTP_METHOD_GET
                currentBody = null
            }

            currentUrl = nextUrl
        }

        throw HttpDataSource.HttpDataSourceException(
            "Too many redirects",
            dataSpec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )
    }

    private fun buildRequest(
        url: HttpUrl,
        method: Int,
        body: ByteArray?,
        dataSpec: DataSpec,
        headers: Map<String, String>,
        cookie: String?,
    ): Request {
        val builder = Request.Builder().url(url)

        for (given in listOf(headers, requestProperties.snapshot, dataSpec.httpRequestHeaders)) {
            for ((name, value) in given) {
                if (!name.equals("Cookie", ignoreCase = true)) builder.header(name, value)
            }
        }
        cookie?.let { builder.header("Cookie", it) }

        val rangeHeader = HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)
        if (rangeHeader != null) {
            builder.header("Range", rangeHeader)
        }

        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)) {
            builder.header("Accept-Encoding", "identity")
        }

        when (method) {
            DataSpec.HTTP_METHOD_GET -> builder.get()
            DataSpec.HTTP_METHOD_HEAD -> builder.head()
            DataSpec.HTTP_METHOD_POST -> builder.post((body ?: ByteArray(0)).toRequestBody(null))
            else -> throw HttpDataSource.HttpDataSourceException(
                "Unsupported HTTP method: $method",
                dataSpec,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }

        return builder.build()
    }

    private fun skipFully(bytesToSkip: Long, dataSpec: DataSpec) {
        if (bytesToSkip <= 0L) return
        val stream = responseByteStream ?: return
        var remaining = bytesToSkip
        val skipBuffer = ByteArray(SKIP_BUFFER_SIZE)
        while (remaining > 0L) {
            if (Thread.currentThread().isInterrupted) {
                throw HttpDataSource.HttpDataSourceException(
                    InterruptedIOException(),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            val toRead = minOf(remaining, skipBuffer.size.toLong()).toInt()
            val read = try {
                stream.read(skipBuffer, 0, toRead)
            } catch (e: IOException) {
                throw HttpDataSource.HttpDataSourceException.createForIOException(
                    e,
                    dataSpec,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            if (read == -1) {
                throw HttpDataSource.HttpDataSourceException(
                    EOFException(),
                    dataSpec,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                )
            }
            remaining -= read
            bytesTransferred(read)
        }
    }

    private fun closeConnectionQuietly() {
        runCatching { responseByteStream?.close() }
        responseByteStream = null
        runCatching { response?.close() }
        response = null
    }

    class Factory internal constructor(
        private val client: OkHttpClient,
        private val headersFor: (url: String) -> Map<String, String>,
        private val cookiesFor: (url: String) -> String? = ::browserCookies,
    ) : DataSource.Factory {

        constructor(
            connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
            headersFor: (url: String) -> Map<String, String>,
            cookiesFor: (url: String) -> String? = ::browserCookies,
        ) : this(
            client = newClient(connectTimeoutMs, readTimeoutMs),
            headersFor = headersFor,
            cookiesFor = cookiesFor,
        )

        override fun createDataSource(): BrowserCookieHttpDataSource =
            BrowserCookieHttpDataSource(client = client, headersFor = headersFor, cookiesFor = cookiesFor)

        companion object {
            const val DEFAULT_CONNECT_TIMEOUT_MS = 30_000L
            const val DEFAULT_READ_TIMEOUT_MS = 60_000L

            internal fun newClient(
                connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
                readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
                configure: OkHttpClient.Builder.() -> Unit = {},
            ): OkHttpClient = OkHttpClient.Builder()
                .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .apply(configure)
                .build()
        }
    }

    companion object {
        const val MAX_REDIRECTS = 5
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val HTTP_TEMPORARY_REDIRECT = 307
        private const val HTTP_PERMANENT_REDIRECT = 308
        private const val SKIP_BUFFER_SIZE = 4096

        private fun isRedirectCode(code: Int): Boolean = when (code) {
            HttpURLConnection.HTTP_MULT_CHOICE,
            HttpURLConnection.HTTP_MOVED_PERM,
            HttpURLConnection.HTTP_MOVED_TEMP,
            HttpURLConnection.HTTP_SEE_OTHER,
            HTTP_TEMPORARY_REDIRECT,
            HTTP_PERMANENT_REDIRECT -> true
            else -> false
        }
    }
}
