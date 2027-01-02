package com.chaya.app.parts

import android.os.Build
import java.io.File

/**
 * Supplies the native torrent library on demand to [com.chaya.app.download.DownloadManager] and
 * [com.chaya.app.torrent.LibtorrentDownloader].
 */
interface TorrentPartProvider {
    /** Human name shown on the download row ("what torrents need"). */
    val label: String

    /** Compressed download size in bytes (~6 MB). */
    val downloadBytes: Long

    /** Free space required to download and unpack the library. */
    val requiredFreeBytes: Long

    /** Fast check (no hashing) for whether the library is already present on disk. */
    fun isInstalledFast(): Boolean

    /**
     * Ensures the verified, read-only `libtorrent4j.so` is on disk and points `libtorrent4j.jni.path` at it
     * before any `org.libtorrent4j.*` class initializes.
     */
    suspend fun ensureReady(onProgress: (Long, Long) -> Unit = { _, _ -> }): File
}

/**
 * Pinned Maven Central coordinates, byte sizes, and SHA-256 sums for `libtorrent4j` `2.1.0-39` on Android.
 */
object LibtorrentPart {
    const val VERSION = "2.1.0-39"
    const val LABEL = "what torrents need"
    const val JNI_PATH_PROPERTY = "libtorrent4j.jni.path"

    val ARM64 = PinnedPart(
        id = "libtorrent4j-$VERSION-arm64-v8a",
        label = LABEL,
        url = "https://repo1.maven.org/maven2/org/libtorrent4j/libtorrent4j-android-arm64/$VERSION/libtorrent4j-android-arm64-$VERSION.jar",
        jarSize = 6_210_960L,
        jarSha256 = "59aa4c32c0dc62c95e24c2e3fdf805624625a1f8214e2442fae492e381ecbbdc",
        zipEntry = "lib/arm64-v8a/libtorrent4j.so",
        fileName = "libtorrent4j-$VERSION-arm64-v8a.so",
        fileSize = 15_883_152L,
        fileSha256 = "6428158f8e012f048f85eb790317e55cf8557ba4018d53e543e86dd9c25cef2f",
    )

    val X86_64 = PinnedPart(
        id = "libtorrent4j-$VERSION-x86_64",
        label = LABEL,
        url = "https://repo1.maven.org/maven2/org/libtorrent4j/libtorrent4j-android-x86_64/$VERSION/libtorrent4j-android-x86_64-$VERSION.jar",
        jarSize = 6_025_969L,
        jarSha256 = "07ed97a0cbffbd8573a838e42549aa139b04d00ae2769eeef1a6a5402aba0cf3",
        zipEntry = "lib/x86_64/libtorrent4j.so",
        fileName = "libtorrent4j-$VERSION-x86_64.so",
        fileSize = 16_358_808L,
        fileSha256 = "5c48c09033912792451ebe8d0c495b9655ce44c921bed8c78b2e08a7c1d6a399",
    )

    /** Picks the first pinned part matching the device's supported ABIs, or null on an unsupported CPU. */
    fun forAbis(abis: Array<String> = Build.SUPPORTED_ABIS): PinnedPart? {
        for (abi in abis) {
            when (abi) {
                "arm64-v8a" -> return ARM64
                "x86_64" -> return X86_64
            }
        }
        return null
    }

    /** Marks [file] read-only and sets `libtorrent4j.jni.path` so libtorrent4j loads it from private storage. */
    fun installJniPath(file: File): File {
        file.setReadOnly()
        System.setProperty(JNI_PATH_PROPERTY, file.absolutePath)
        return file
    }
}

/** [TorrentPartProvider] backed by [PinnedPartFetcher] and a pinned [LibtorrentPart]. */
class LibtorrentPartProvider(
    private val fetcher: PinnedPartFetcher,
    private val part: PinnedPart,
) : TorrentPartProvider {
    override val label: String get() = part.label
    override val downloadBytes: Long get() = part.jarSize
    override val requiredFreeBytes: Long get() = part.requiredFreeBytes

    override fun isInstalledFast(): Boolean = fetcher.isInstalledFast(part)

    override suspend fun ensureReady(onProgress: (Long, Long) -> Unit): File {
        val file = fetcher.ensureReady(part, onProgress)
        return LibtorrentPart.installJniPath(file)
    }
}
