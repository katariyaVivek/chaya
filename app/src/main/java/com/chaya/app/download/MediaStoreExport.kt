package com.chaya.app.download

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Copies a finished download into public storage (MediaStore) and removes an exported entry when it is no longer
 * wanted. Replaced in unit tests so gallery export can be held, failed, or observed deterministically.
 */
interface GalleryExporter {
    suspend fun export(file: File, displayName: String, mimeType: String): String?
    fun delete(uri: String)
}

class MediaStoreGalleryExporter(private val context: Context) : GalleryExporter {
    override suspend fun export(file: File, displayName: String, mimeType: String): String? =
        exportToMediaStore(context, file, displayName, mimeType)?.toString()

    override fun delete(uri: String) {
        runCatching { context.contentResolver.delete(uri.toUri(), null, null) }
    }
}

/**
 * Copies [file] into public storage (Movies, Music, Pictures or Download, by [mimeType]) via MediaStore.
 * Needs Android 10 (API 29) or newer; returns the created content [Uri], or null if the export failed.
 */
internal suspend fun exportToMediaStore(
    context: Context,
    file: File,
    displayName: String,
    mimeType: String,
): Uri? = withContext(Dispatchers.IO) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext null
    val (collection, folder) = when {
        mimeType.startsWith("video/") ->
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES
        mimeType.startsWith("audio/") ->
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MUSIC
        mimeType.startsWith("image/") ->
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
        else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
    }
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return@withContext null
    try {
        resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            ?: throw IOException("Could not write $displayName")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        uri
    } catch (_: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        null
    }
}
