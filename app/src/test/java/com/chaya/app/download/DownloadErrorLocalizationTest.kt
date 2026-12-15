package com.chaya.app.download

import com.chaya.app.R
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * Verifies every [DownloadError] variant maps to its generated Android string resource ID
 * and format arguments without relying on hardcoded English text.
 */
class DownloadErrorLocalizationTest {

    @Test
    fun `every DownloadError variant exposes its string resource id and args`() {
        assertEquals(R.string.errors_android_network, DownloadError.Network(IOException()).messageResId)
        assertEquals(emptyList<Any>(), DownloadError.Network(IOException()).messageArgs)

        assertEquals(R.string.errors_android_http_denied, DownloadError.HttpStatus(401).messageResId)
        assertEquals(R.string.errors_android_http_denied, DownloadError.HttpStatus(403).messageResId)
        assertEquals(R.string.errors_android_http_not_found, DownloadError.HttpStatus(404).messageResId)
        assertEquals(R.string.errors_android_http_rate_limited, DownloadError.HttpStatus(429).messageResId)
        assertEquals(R.string.errors_android_http_server, DownloadError.HttpStatus(503).messageResId)

        val otherHttp = DownloadError.HttpStatus(418)
        assertEquals(R.string.errors_android_http_other, otherHttp.messageResId)
        assertEquals(listOf(418), otherHttp.messageArgs)

        assertEquals(R.string.errors_android_refused_again, DownloadError.RefusedAgain.messageResId)
        assertEquals(R.string.errors_android_storage_full, DownloadError.StorageFull.messageResId)
        assertEquals(R.string.errors_android_unsupported_format, DownloadError.UnsupportedFormat.messageResId)
        assertEquals(R.string.errors_android_could_not_combine, DownloadError.CouldNotCombine(IOException()).messageResId)
        assertEquals(R.string.errors_android_listing_default, DownloadError.Listing("custom").messageResId)
        assertEquals(R.string.errors_android_cancelled, DownloadError.Cancelled.messageResId)
        assertEquals(R.string.errors_android_unknown, DownloadError.Unknown(RuntimeException()).messageResId)
    }
}
