package com.limelight.local.media

import android.Manifest
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * The device's own videos through MediaStore: TypeScript sources MediaStore files as video/mp2t
 * by their name stay out of the list, a .ts that is no stream says so when opened, and a file the
 * provider gives no stream for is the source's failure, not an unsupported format.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalVideoSourceFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** MediaStore rows (id to name and size) and what opening each gives; no file is no stream. */
    class FakeMediaStore : ContentProvider() {
        val rows = LinkedHashMap<Long, Pair<String, Long>>()
        val files = HashMap<Long, File>()

        override fun onCreate() = true

        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?,
        ): Cursor {
            val cols = projection!!
            val c = MatrixCursor(cols)
            val only = selectionArgs?.firstOrNull()?.takeIf { selection?.startsWith(MediaStore.Video.Media._ID) == true }
            for ((id, row) in rows) {
                if (only != null && only != id.toString()) continue
                c.addRow(cols.map { col ->
                    when (col) {
                        MediaStore.Video.Media._ID -> id
                        MediaStore.Video.Media.DISPLAY_NAME -> row.first
                        MediaStore.Video.Media.SIZE -> row.second
                        MediaStore.Video.Media.BUCKET_ID -> "1"
                        MediaStore.Video.Media.BUCKET_DISPLAY_NAME -> "Download"
                        else -> 0L
                    }
                })
            }
            return c
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
            files[ContentUris.parseId(uri)]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private lateinit var store: FakeMediaStore
    private lateinit var source: LocalVideoSource

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VIDEO)
        store = Robolectric.setupContentProvider(FakeMediaStore::class.java, MediaStore.AUTHORITY)
        source = LocalVideoSource(app)
    }

    private fun file(name: String, bytes: ByteArray) = temp.newFile(name).apply { writeBytes(bytes) }

    @Test
    fun typeScriptSourcesAreNotListedAndOneThatSlipsThroughSaysSo() = runBlocking {
        store.rows[1] = "index.ts" to 3L * 1024
        store.rows[2] = "lib.dom.d.ts" to 1_800L * 1024
        store.rows[3] = "Recording.ts" to 6L * 1024 * 1024
        store.rows[4] = "Big.generated.ts" to ContainerSupport.MIN_TS_BYTES
        store.rows[5] = "Short.mp4" to 10L
        store.files[3] = file("rec.ts", ByteArray(4096) { if (it % 188 == 0) 0x47 else 0 })
        store.files[4] = file("gen.ts", "export const table = [\n".repeat(400).toByteArray())

        val listed = source.browse(LocalVideoSource.ALL, 0).items.map { it.title }
        assertEquals(listOf("Recording", "Big.generated", "Short"), listed)

        assertTrue(source.playback("v:3").url.endsWith("/3"))
        try {
            source.playback("v:4")
            fail("a TypeScript source is no video")
        } catch (e: UnsupportedFormatException) {
            assertTrue(e.notAVideo)
            assertEquals(ContainerSupport.NOT_A_VIDEO, e.message)
        }
    }

    @Test
    fun aFileTheProviderGivesNoStreamForIsUnavailableNotUnsupported() = runBlocking {
        store.rows[7] = "Old.rmvb" to 50L * 1024 * 1024
        try {
            source.playback("v:7")
            fail("nothing to read")
        } catch (e: SourceUnavailableException) {
            // The source's failure, with its retry, not 「暂不支持」
            assertTrue(e.message, e.message!!.startsWith("no stream for content://media/"))
        }
        Unit
    }
}
