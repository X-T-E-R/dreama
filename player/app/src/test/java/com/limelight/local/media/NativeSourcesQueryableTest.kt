package com.limelight.local.media

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import com.limelight.local.WebDav
import com.limelight.local.smb.SmbEntry
import com.limelight.local.smb.SmbServerConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies QueryableMediaSource + P1-8 invariants for LocalVideoSource, WebDavSource, and SmbSource:
 * - LocalVideoSource reads MediaStore SIZE -> sizeBytes and converts DATE_MODIFIED seconds -> epoch ms (* 1000L).
 * - Filtering and sorting run across the FULL bucket/directory BEFORE pagination slicing (page 2 smallest item
 *   surfaces at index 0 on page 1 when sorting by size_asc).
 * - Folders stay pinned ahead of files; unknown size/mtime values sink to the bottom in both asc and desc sorts.
 * - Video spec filters (4K / 3D) match real dimensions & exact tokens (e.g. "Spring.Tour.mkv" is NOT matched as 3D OU).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NativeSourcesQueryableTest {

    data class MediaRow(
        val id: Long,
        val displayName: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val bucketId: String,
        val bucketName: String,
        val dateModifiedSec: Long,
        val sizeBytes: Long,
    )

    class FakeMediaStoreProvider : ContentProvider() {
        val rows = ArrayList<MediaRow>()

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.WIDTH,
                MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.BUCKET_ID,
                MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Video.Media.DATE_MODIFIED,
                MediaStore.Video.Media.SIZE,
            )
            val filtered = rows.filter { r ->
                when {
                    selection == null -> true
                    selection.contains(MediaStore.Video.Media.BUCKET_ID) -> r.bucketId == selectionArgs?.firstOrNull()
                    selection.contains(MediaStore.Video.Media._ID) -> r.id.toString() == selectionArgs?.firstOrNull()
                    else -> true
                }
            }
            val cursor = MatrixCursor(cols)
            for (r in filtered) {
                cursor.addRow(
                    cols.map<String, Any?> { col ->
                        when (col) {
                            MediaStore.Video.Media._ID -> r.id
                            MediaStore.Video.Media.DISPLAY_NAME -> r.displayName
                            MediaStore.Video.Media.DURATION -> r.durationMs
                            MediaStore.Video.Media.WIDTH -> r.width
                            MediaStore.Video.Media.HEIGHT -> r.height
                            MediaStore.Video.Media.BUCKET_ID -> r.bucketId
                            MediaStore.Video.Media.BUCKET_DISPLAY_NAME -> r.bucketName
                            MediaStore.Video.Media.DATE_MODIFIED -> r.dateModifiedSec
                            MediaStore.Video.Media.SIZE -> if (r.sizeBytes < 0L) null else r.sizeBytes
                            else -> null
                        }
                    }.toTypedArray(),
                )
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private lateinit var store: FakeMediaStoreProvider

    @Before
    fun setUp() {
        store = Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        )
    }

    @Test
    fun localVideoSource_convertsSecondsToMillis_sortsFullBucketBeforePaging_andFiltersSpecs() = runBlocking {
        // Populate 65 videos (> PAGE=60) so item #65 is the smallest and newest, living past page 1 in raw order.
        for (i in 1..64) {
            store.rows += MediaRow(
                id = i.toLong(),
                displayName = String.format("Clip_%02d_1080p.mp4", i),
                durationMs = 120_000L,
                width = 1920,
                height = 1080,
                bucketId = "b1",
                bucketName = "OpenMovies",
                dateModifiedSec = 1_700_000_000L + i,
                sizeBytes = 100_000_000L + i * 1_000_000L,
            )
        }
        // Item #65: smallest known size, newest mtime, 4K + HSBS 3D
        store.rows += MediaRow(
            id = 65L,
            displayName = "Sintel.2010.2160p.HSBS.mkv",
            durationMs = 888_000L,
            width = 3840,
            height = 2160,
            bucketId = "b1",
            bucketName = "OpenMovies",
            dateModifiedSec = 1_750_000_000L,
            sizeBytes = 5_000_000L,
        )
        // Item #66: unknown size & mtime (must sink to bottom), title contains "Tour" (must NOT match 3D OU!)
        store.rows += MediaRow(
            id = 66L,
            displayName = "Spring.Tour.1080p.mkv",
            durationMs = 464_000L,
            width = 1920,
            height = 1080,
            bucketId = "b1",
            bucketName = "OpenMovies",
            dateModifiedSec = 0L,
            sizeBytes = -1L,
        )

        val src = LocalVideoSource(RuntimeEnvironment.getApplication())
        val resolved = SourceCapabilityResolver.resolve(src, "b:b1")
        assertTrue(resolved.hasFiltersCapability)
        assertTrue(resolved.supportsBrowseQuery)
        assertFalse(resolved.supportsSearch)
        assertFalse(resolved.usesOpaqueCursor)
        assertEquals(6, resolved.filtersSpec.sorts.size)

        // 1. Sort by size_asc across full 66-item bucket BEFORE slicing page 0 (60) and page 1 (6)
        val p0 = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = "b:b1", sort = NativeFolderQuery.SORT_SIZE_ASC),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(60, p0.items.size)
        assertEquals(1, p0.nextPage)
        assertEquals("v:65", p0.items.first().id)
        assertEquals(5_000_000L, p0.items.first().sizeBytes)
        // DATE_MODIFIED seconds * 1000L == ms
        assertEquals(1_750_000_000_000L, p0.items.first().modifiedAtMs)
        assertEquals(StereoHint.SBS, p0.items.first().stereoHint)

        val p1 = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = "b:b1", sort = NativeFolderQuery.SORT_SIZE_ASC),
            cursor = "1",
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(6, p1.items.size)
        assertNull(p1.nextPage)
        // Unknown size item (#66) must sink to the very last position even in ascending order
        assertEquals("v:66", p1.items.last().id)
        assertNull(p1.items.last().sizeBytes)
        assertNull(p1.items.last().modifiedAtMs)

        // 2. Video spec 3D filter matches Sintel HSBS and rejects "Spring.Tour" false-positive OU
        val only3d = src.browseScoped(
            SourceBrowseSpec(
                sourceId = src.source.id,
                categoryId = "b:b1",
                selections = mapOf(NativeFolderQuery.KEY_SPEC to FilterSelection.Single(NativeFolderQuery.SPEC_3D)),
            ),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("v:65"), only3d.items.map { it.id })

        // 3. Video spec 4K filter + in-bucket filename query
        val only4k = src.browseScoped(
            SourceBrowseSpec(
                sourceId = src.source.id,
                categoryId = "b:b1",
                selections = mapOf(NativeFolderQuery.KEY_SPEC to FilterSelection.Single(NativeFolderQuery.SPEC_4K)),
            ),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("v:65"), only4k.items.map { it.id })

        val qHit = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = "b:b1", query = "spring.tour"),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("v:66"), qHit.items.map { it.id })
    }

    @Test
    fun webDavSource_pinsFoldersFirst_sinksUnknowns_andSupportsQuerySpecAndSixSorts() = runBlocking {
        val davItems = listOf(
            WebDav.Item("/movies/Zeta.1080p.mkv", "Zeta.1080p.mkv", false, 2_000_000_000L, 1_710_000_000_000L, null),
            WebDav.Item("/movies/Alpha.2160p.HSBS.mkv", "Alpha.2160p.HSBS.mkv", false, 8_000_000_000L, 1_730_000_000_000L, null),
            WebDav.Item("/movies/UnknownMeta.mkv", "UnknownMeta.mkv", false, -1L, 0L, null),
            WebDav.Item("/movies/Extras/", "Extras", true, 0L, 1_700_000_000_000L, null),
            WebDav.Item("/movies/Anime/", "Anime", true, 0L, 1_740_000_000_000L, null),
        )
        val src = WebDavSource(
            server = WebDav.Server("http://192.168.1.50:8080", "u", "p", "NAS-DAV"),
        ).apply {
            directoryLister = { davItems }
        }

        val resolved = SourceCapabilityResolver.resolve(src, "/movies/")
        assertTrue(resolved.hasFiltersCapability)
        assertTrue(resolved.supportsBrowseQuery)

        // Size desc: folders stay pinned first, then Alpha (8GB) > Zeta (2GB) > UnknownMeta (null sinks last)
        val bySizeDesc = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = "/movies/", sort = NativeFolderQuery.SORT_SIZE_DESC),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(
            listOf("/movies/Anime/", "/movies/Extras/", "/movies/Alpha.2160p.HSBS.mkv", "/movies/Zeta.1080p.mkv", "/movies/UnknownMeta.mkv"),
            bySizeDesc.items.map { it.id },
        )
        assertEquals(8_000_000_000L, bySizeDesc.items[2].sizeBytes)
        assertEquals(1_730_000_000_000L, bySizeDesc.items[2].modifiedAtMs)
        assertNull(bySizeDesc.items.last().sizeBytes)
        assertNull(bySizeDesc.items.last().modifiedAtMs)

        // Modified asc: folders still pinned first (Extras older than Anime), then Zeta < Alpha, UnknownMeta sinks last
        val byModAsc = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = "/movies/", sort = NativeFolderQuery.SORT_MODIFIED_ASC),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(
            listOf("/movies/Extras/", "/movies/Anime/", "/movies/Zeta.1080p.mkv", "/movies/Alpha.2160p.HSBS.mkv", "/movies/UnknownMeta.mkv"),
            byModAsc.items.map { it.id },
        )

        // Query + 4K filter
        val q4k = src.browseScoped(
            SourceBrowseSpec(
                sourceId = src.source.id,
                categoryId = "/movies/",
                query = "alpha",
                selections = mapOf(NativeFolderQuery.KEY_SPEC to FilterSelection.Single(NativeFolderQuery.SPEC_4K)),
            ),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("/movies/Alpha.2160p.HSBS.mkv"), q4k.items.map { it.id })
    }

    @Test
    fun smbSource_exposesSizeAndMtime_andFiltersSortsFullDirectory() = runBlocking {
        val entries = listOf(
            SmbEntry(name = "FolderB", path = "/FolderB", dir = true, size = 0L, modifiedAt = 1_720_000_000_000L),
            SmbEntry(name = "Tears.of.Steel.4K.mkv", path = "/Tears.of.Steel.4K.mkv", dir = false, size = 6_500_000_000L, modifiedAt = 1_735_000_000_000L),
            SmbEntry(name = "Big.Buck.Bunny.OU.mkv", path = "/Big.Buck.Bunny.OU.mkv", dir = false, size = 1_200_000_000L, modifiedAt = 1_715_000_000_000L),
            SmbEntry(name = "NoDate.mp4", path = "/NoDate.mp4", dir = false, size = 0L, modifiedAt = 0L),
            SmbEntry(name = "readme.txt", path = "/readme.txt", dir = false, size = 128L, modifiedAt = 1_730_000_000_000L),
        )
        val cfg = SmbServerConfig(
            id = "smb-test",
            name = "TestNAS",
            host = "192.168.1.99",
            port = 445,
            share = "media",
            user = "guest",
            password = "",
        )
        val src = SmbSource(config = cfg).apply {
            directoryLister = { entries }
        }

        val resolved = SourceCapabilityResolver.resolve(src, MediaSource.ROOT)
        assertTrue(resolved.hasFiltersCapability)
        assertTrue(resolved.supportsBrowseQuery)

        // Modified desc: FolderB pinned first, then Tears (newer) > Bunny (older) > NoDate (unknown sinks)
        val byModDesc = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = MediaSource.ROOT, sort = NativeFolderQuery.SORT_MODIFIED_DESC),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(
            listOf("/FolderB/", "/Tears.of.Steel.4K.mkv", "/Big.Buck.Bunny.OU.mkv", "/NoDate.mp4"),
            byModDesc.items.map { it.id },
        )
        val tears = byModDesc.items[1]
        assertEquals(6_500_000_000L, tears.sizeBytes)
        assertEquals(1_735_000_000_000L, tears.modifiedAtMs)
        assertNotNull(byModDesc.items.first().modifiedAtMs)

        // 3D filter picks Big.Buck.Bunny.OU.mkv (OU token)
        val only3d = src.browseScoped(
            SourceBrowseSpec(
                sourceId = src.source.id,
                categoryId = MediaSource.ROOT,
                selections = mapOf(NativeFolderQuery.KEY_SPEC to FilterSelection.Single(NativeFolderQuery.SPEC_3D)),
            ),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("/Big.Buck.Bunny.OU.mkv"), only3d.items.map { it.id })
        assertEquals(StereoHint.OU, only3d.items.first().stereoHint)

        // Query filter matches Tears of Steel
        val queryRes = src.browseScoped(
            SourceBrowseSpec(sourceId = src.source.id, categoryId = MediaSource.ROOT, query = "steel"),
            cursor = null,
            filtersSpec = resolved.filtersSpec,
        )
        assertEquals(listOf("/Tears.of.Steel.4K.mkv"), queryRes.items.map { it.id })
    }
}
