package com.chaya.app.download

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.chaya.app.library.LibraryIntents
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaStoreExportTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        FakeMediaStoreProvider.reset(folder.newFolder("mediastore"))
        Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)
    }

    @Test
    @Config(sdk = [28])
    fun `returns null on API 28 without touching MediaStore`() = runBlocking {
        val src = folder.newFile("clip.mp4").apply { writeText("video bytes") }

        assertNull(exportToMediaStore(context, src, "clip.mp4", "video/mp4"))
        assertFalse(LibraryIntents.saveToPhone(context, src, "clip.mp4", "video/mp4"))
        assertTrue(FakeMediaStoreProvider.inserted.isEmpty())
    }

    @Test
    fun `routes MIME types to matching MediaStore collection and folder`() = runBlocking {
        val cases = listOf(
            Triple("video/mp4", MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_MOVIES),
            Triple("audio/mpeg", MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_MUSIC),
            Triple("image/png", MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), Environment.DIRECTORY_PICTURES),
            Triple("application/pdf", MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS),
        )

        for ((mime, expectedCollection, expectedFolder) in cases) {
            FakeMediaStoreProvider.reset(folder.newFolder())
            val src = folder.newFile("sample-${mime.substringAfter('/')}").apply { writeText("data-$mime") }

            val uri = exportToMediaStore(context, src, src.name, mime)

            assertNotNull("expected non-null URI for $mime", uri)
            val insert = FakeMediaStoreProvider.inserted.single()
            assertEquals("collection for $mime", expectedCollection, insert.collection)
            assertEquals("relative path for $mime", expectedFolder, insert.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
            assertEquals("mime type for $mime", mime, insert.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
            assertEquals("display name for $mime", src.name, insert.values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
            assertEquals("initial IS_PENDING for $mime", 1, insert.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        }
    }

    @Test
    fun `copies bytes and clears IS_PENDING on success`() = runBlocking {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 42, 99)
        val src = folder.newFile("movie.mp4").apply { writeBytes(payload) }

        val uri = exportToMediaStore(context, src, "movie.mp4", "video/mp4")

        assertNotNull(uri)
        val written = FakeMediaStoreProvider.writtenFiles[uri]
        assertNotNull(written)
        assertArrayEquals(payload, written!!.readBytes())

        val update = FakeMediaStoreProvider.updated.single()
        assertEquals(uri, update.uri)
        assertEquals(0, update.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertTrue(FakeMediaStoreProvider.deleted.isEmpty())

        assertTrue(LibraryIntents.saveToPhone(context, src, "movie.mp4", "video/mp4"))
    }

    @Test
    fun `deletes pending URI when stream copying fails`() = runBlocking {
        val missing = File(folder.root, "does-not-exist.mp4")

        val uri = exportToMediaStore(context, missing, "does-not-exist.mp4", "video/mp4")

        assertNull(uri)
        assertEquals(1, FakeMediaStoreProvider.inserted.size)
        val insertedUri = FakeMediaStoreProvider.inserted.single().returnedUri
        assertEquals(listOf(insertedUri), FakeMediaStoreProvider.deleted)
        assertTrue(FakeMediaStoreProvider.updated.isEmpty())
    }

    @Test
    fun `deletes pending URI when openOutputStream fails`() = runBlocking {
        val src = folder.newFile("song.mp3").apply { writeText("audio") }
        FakeMediaStoreProvider.failOpenFile = true

        val uri = exportToMediaStore(context, src, "song.mp3", "audio/mpeg")

        assertNull(uri)
        assertEquals(1, FakeMediaStoreProvider.inserted.size)
        val insertedUri = FakeMediaStoreProvider.inserted.single().returnedUri
        assertEquals(listOf(insertedUri), FakeMediaStoreProvider.deleted)
        assertTrue(FakeMediaStoreProvider.updated.isEmpty())
    }

    @Test
    fun `returns null when MediaStore insert throws`() = runBlocking {
        val src = folder.newFile("photo.png").apply { writeText("pixels") }
        FakeMediaStoreProvider.failInsert = true

        assertNull(exportToMediaStore(context, src, "photo.png", "image/png"))
        assertTrue(FakeMediaStoreProvider.deleted.isEmpty())
        assertTrue(FakeMediaStoreProvider.updated.isEmpty())
    }
}

class FakeMediaStoreProvider : ContentProvider() {
    data class InsertCall(val collection: Uri, val values: ContentValues, val returnedUri: Uri)
    data class UpdateCall(val uri: Uri, val values: ContentValues)

    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (failInsert) throw SecurityException("simulated insert failure")
        val id = ++nextId
        val returned = uri.buildUpon().appendPath(id.toString()).build()
        inserted.add(InsertCall(uri, ContentValues(values), returned))
        return returned
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        updated.add(UpdateCall(uri, ContentValues(values)))
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        deleted.add(uri)
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (failOpenFile) throw FileNotFoundException("simulated openFile failure")
        val target = File(backingDir, "item-${uri.lastPathSegment}.bin")
        writtenFiles[uri] = target
        return ParcelFileDescriptor.open(
            target,
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )
    }

    companion object {
        private var nextId = 0
        private lateinit var backingDir: File
        var failInsert = false
        var failOpenFile = false
        val inserted = mutableListOf<InsertCall>()
        val updated = mutableListOf<UpdateCall>()
        val deleted = mutableListOf<Uri>()
        val writtenFiles = mutableMapOf<Uri, File>()

        fun reset(dir: File) {
            backingDir = dir
            nextId = 0
            failInsert = false
            failOpenFile = false
            inserted.clear()
            updated.clear()
            deleted.clear()
            writtenFiles.clear()
        }
    }
}
