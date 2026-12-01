package com.limelight.local.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import com.limelight.R
import com.limelight.local.strm.StrmResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Every video MediaStore knows about on the headset. There is no metadata
 * beyond the file, so the art is a frame of the video itself, and the
 * library's categories are the folders the files sit in.
 *
 * Ids: "v:<MediaStore id>" for a video, "b:<bucket id>" for a folder, and
 * [ALL] for every video, newest first.
 */
class LocalVideoSource internal constructor(
    context: Context,
    private val rowsProvider: (suspend (where: String?, args: Array<String>?) -> List<Row>)?,
) : QueryableMediaSource {
    constructor(context: Context) : this(context, null)

    private val app = context.applicationContext

    override val source = Source(
        ID,
        app.getString(R.string.source_local_name),
        SourceKind.LOCAL,
        app.getString(R.string.source_local_desc),
    )

    override val supportsFilters: Boolean = true
    override val supportsSearch: Boolean = false
    override val usesOpaqueCursor: Boolean = false

    internal class Row(
        val id: Long,
        val title: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val bucketId: String,
        val bucket: String,
        /** MediaStore.Video.Media.DATE_MODIFIED in epoch seconds (0 if unknown). */
        val modified: Long,
        /** The file name, which decides whether opening it first looks inside (ContainerSupport). */
        val fileName: String,
        /** File size in bytes (-1L when unknown). */
        val sizeBytes: Long = -1L,
        /** The container's name when the player cannot open it ("WMV"). */
        val unsupported: String? = null,
    )

    override suspend fun home(): List<Shelf> {
        val rows = loadRows(null, null)
        if (rows.isEmpty()) {
            return emptyList()
        }
        return listOf(Shelf(Category(ALL, app.getString(R.string.source_local_recent), rows.size), rows.take(HOME_ROW).map(::item)))
    }

    override suspend fun filtersForCategory(categoryId: String): FiltersSpec =
        NativeFolderQuery.filtersSpec(defaultSort = NativeFolderQuery.SORT_MODIFIED_DESC)

    override suspend fun browse(categoryId: String, page: Int): Page<Item> {
        if (categoryId == MediaSource.ROOT) {
            return Page(folders(), null)
        }
        val rows = rowsForCategory(categoryId)
        val from = page * PAGE
        val slice = rows.drop(from).take(PAGE).map(::item)
        return Page(slice, if (from + PAGE < rows.size) page + 1 else null)
    }

    override suspend fun browseScoped(
        spec: SourceBrowseSpec,
        cursor: String?,
        filtersSpec: FiltersSpec?,
    ): Page<Item> {
        val clean = spec.normalized()
        val page = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (clean.categoryId == MediaSource.ROOT) {
            if (page > 0) return Page(emptyList(), null)
            val entries = folders().map { f ->
                NativeFolderQuery.Entry(item = f, fileName = f.title)
            }
            val filtered = NativeFolderQuery.filterAndSort(entries, clean, defaultSort = null)
            return Page(filtered, null)
        }
        val rows = rowsForCategory(clean.categoryId)
        // Filter and sort across the complete bucket BEFORE paging (P1-8).
        val entries = rows.map { r ->
            NativeFolderQuery.Entry(
                item = item(r),
                fileName = r.fileName,
                width = r.width,
                height = r.height,
            )
        }
        val ordered = NativeFolderQuery.filterAndSort(entries, clean, defaultSort = null)
        val from = page * PAGE
        val slice = ordered.drop(from).take(PAGE)
        return Page(slice, if (from + PAGE < ordered.size) page + 1 else null)
    }

    private suspend fun rowsForCategory(categoryId: String): List<Row> = when {
        categoryId == ALL -> loadRows(null, null)
        categoryId.startsWith("b:") -> loadRows(
            "${MediaStore.Video.Media.BUCKET_ID} = ?", arrayOf(categoryId.removePrefix("b:")))
        else -> throw ItemNotFoundException(categoryId)
    }

    override suspend fun detail(itemId: String): Item {
        val row = byId(itemId) ?: throw ItemNotFoundException(itemId)
        return item(row)
    }

    override suspend fun playback(itemId: String): PlaybackInfo {
        val row = byId(itemId) ?: throw ItemNotFoundException(itemId)
        val contentUri = uri(row.id)
        if (StrmResolver.isStrmFile(row.fileName)) {
            val text = withContext(Dispatchers.IO) {
                try {
                    (app.contentResolver.openInputStream(contentUri)
                        ?: throw IOException("no stream for $contentUri")).use { s ->
                        val buf = ByteArray(StrmResolver.MAX_STRM_BYTES)
                        var n = 0
                        while (n < buf.size) {
                            val r = s.read(buf, n, buf.size - n)
                            if (r < 0) break
                            n += r
                        }
                        String(buf, 0, n, Charsets.UTF_8)
                    }
                } catch (e: FileNotFoundException) {
                    throw ItemNotFoundException(itemId)
                } catch (e: SecurityException) {
                    throw SourceNeedsSetupException(app.getString(R.string.home_empty_local_perm))
                } catch (e: IOException) {
                    throw SourceUnavailableException(e.message ?: e.toString(), e)
                }
            }
            val target = StrmResolver.parse(text, contentUri.toString())
                ?: throw SourceUnavailableException("Invalid .strm target: ${row.fileName}")
            return PlaybackInfo(
                url = target.streamUri,
                headers = target.requestHeaders,
                title = target.title ?: row.title,
                mimeType = target.mimeType,
                sourceKind = SourceKind.LOCAL,
            )
        }
        // A name the player cannot open, or a .ts that may be a TypeScript source, is checked
        // against the file's first bytes, here only. A file that cannot be read is gone or
        // locked, not of an unsupported format
        withContext(Dispatchers.IO) {
            try {
                ContainerSupport.requirePlayable(row.fileName) { head(uri(row.id)) }
            } catch (e: FileNotFoundException) {
                throw ItemNotFoundException(itemId)
            } catch (e: SecurityException) {
                throw SourceNeedsSetupException(app.getString(R.string.home_empty_local_perm))
            } catch (e: IOException) {
                throw SourceUnavailableException(e.message ?: e.toString(), e)
            }
        }
        return PlaybackInfo(uri(row.id).toString(), title = row.title)
    }

    // A tile per folder plus one for everything, each drawn as a grid of the
    // folder's newest videos since there is nothing else to show for it
    private suspend fun folders(): List<Item> {
        val rows = loadRows(null, null)
        if (rows.isEmpty()) {
            return emptyList()
        }
        val out = ArrayList<Item>()
        val newestAllMs = rows.maxOfOrNull { it.modified }?.takeIf { it > 0L }?.let { it * 1000L }
        out += Item(ALL, ItemKind.FOLDER, app.getString(R.string.source_local_all_videos), childCount = rows.size,
            previews = rows.take(4).map(::art), modifiedAtMs = newestAllMs)
        // query() is newest first, so the folder with the newest video leads
        rows.groupBy { it.bucketId }.values.forEach { inBucket ->
            val newestBucketMs = inBucket.maxOfOrNull { it.modified }?.takeIf { it > 0L }?.let { it * 1000L }
            out += Item("b:${inBucket[0].bucketId}", ItemKind.FOLDER, inBucket[0].bucket,
                childCount = inBucket.size, previews = inBucket.take(4).map(::art), modifiedAtMs = newestBucketMs)
        }
        return out
    }

    private suspend fun byId(itemId: String): Row? {
        val id = itemId.removePrefix("v:").toLongOrNull() ?: return null
        return loadRows("${MediaStore.Video.Media._ID} = ?", arrayOf(id.toString())).firstOrNull()
    }

    private fun uri(id: Long) = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)

    // The first bytes of a file, for ContainerSniffer. A provider that gives no stream has
    // nothing to say about the format: the file cannot be read now, which is the source's failure
    private fun head(uri: android.net.Uri): ByteArray = (app.contentResolver.openInputStream(uri)
        ?: throw IOException("no stream for $uri")).use { s ->
        val b = ByteArray(ContainerSniffer.HEAD_BYTES)
        var n = 0
        while (n < b.size) {
            val r = s.read(b, n, b.size - n)
            if (r < 0) break
            n += r
        }
        b.copyOf(n)
    }

    private fun art(r: Row) = Artwork(uri(r.id).toString(), isVideoFrame = true, cacheKey = "local:${r.id}:${r.modified}")

    private fun item(r: Row): Item {
        val size = if (r.width > 0 && r.height > 0) "${r.width}×${r.height}" else null
        val unsupported = r.unsupported?.let(ContainerSupport::badge)
        return Item(
            id = "v:${r.id}",
            kind = ItemKind.VIDEO,
            title = r.title,
            poster = art(r),
            backdrop = art(r),
            durationMs = r.durationMs.takeIf { it > 0 },
            stereoHint = NativeFolderQuery.inferStereoHint(r.fileName),
            subtitle = listOfNotNull(unsupported, r.bucket.takeIf { it.isNotEmpty() }, size).joinToString(" · "),
            badges = listOfNotNull(unsupported),
            sizeBytes = r.sizeBytes.takeIf { it >= 0L },
            // MediaStore DATE_MODIFIED is epoch seconds -> convert to epoch milliseconds (P1-8).
            modifiedAtMs = r.modified.takeIf { it > 0L }?.let { it * 1000L },
        )
    }

    private suspend fun loadRows(where: String?, args: Array<String>?): List<Row> =
        rowsProvider?.invoke(where, args) ?: query(where, args)

    private suspend fun query(where: String?, args: Array<String>?): List<Row> = withContext(Dispatchers.IO) {
        if (!hasPermission(app)) {
            throw SourceNeedsSetupException(app.getString(R.string.home_empty_local_perm))
        }
        val cols = arrayOf(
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
        val out = ArrayList<Row>()
        app.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols, where, args,
            "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                // MediaStore files a TypeScript source under video/mp2t by its name. Only that
                // rule applies here: MediaStore's other video names stay, ours or not
                val bytes = if (c.isNull(8)) -1L else c.getLong(8)
                if (ContainerSupport.isVideoName(name) && !ContainerSupport.isVideoFile(name, bytes)) continue
                out += Row(
                    id = c.getLong(0),
                    title = name.substringBeforeLast('.', name),
                    durationMs = c.getLong(2),
                    width = c.getInt(3),
                    height = c.getInt(4),
                    bucketId = c.getString(5) ?: "",
                    bucket = c.getString(6) ?: "",
                    modified = c.getLong(7),
                    fileName = name,
                    sizeBytes = bytes,
                    unsupported = ContainerSupport.unsupportedFormat(name),
                )
            }
        }
        out
    }

    companion object {
        const val ID = "local"
        const val ALL = "all"
        private const val HOME_ROW = 20
        private const val PAGE = 60

        // Android 13 split media access by type; before it, one storage grant
        @JvmStatic
        val permission: String
            get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
            else Manifest.permission.READ_EXTERNAL_STORAGE

        fun hasPermission(context: Context) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Shared filter/sort contract for native folder-based [QueryableMediaSource] implementations
 * ([LocalVideoSource], [WebDavSource], [SmbSource]). Filters and sorts the full directory or
 * bucket BEFORE pagination slicing, keeps folders pinned first, and sinks unknown values (P1-8).
 */
internal object NativeFolderQuery {
    const val KEY_SPEC = "spec"
    const val SPEC_4K = "4k"
    const val SPEC_3D = "3d"

    const val SORT_NAME_ASC = "name_asc"
    const val SORT_NAME_DESC = "name_desc"
    const val SORT_MODIFIED_DESC = "modified_desc"
    const val SORT_MODIFIED_ASC = "modified_asc"
    const val SORT_SIZE_DESC = "size_desc"
    const val SORT_SIZE_ASC = "size_asc"

    private val UHD_4K_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(2160p|4k|uhd)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )
    private val SBS_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(hsbs|fsbs|sbs|half[-_.]?sbs|full[-_.]?sbs|lr3d|3d[-_.]?sbs)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )
    private val OU_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(hou|fou|htab|ftab|tab|ou|over[-_.]?under|top[-_.]?bottom|tb3d|3d[-_.]?ou)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )
    private val VR180_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(vr180|180x180|sbs180)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )
    private val VR360_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(vr360|360x180|equirect)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_3D_TOKEN_RE = Regex(
        """(?:^|[\s._\-\[\(])(3d|mvc)(?:$|[\s._\-\]\)])""",
        RegexOption.IGNORE_CASE,
    )

    data class Entry(
        val item: Item,
        val fileName: String,
        val width: Int = 0,
        val height: Int = 0,
    )

    fun filtersSpec(defaultSort: String = SORT_NAME_ASC): FiltersSpec = FiltersSpec(
        sorts = listOf(
            FilterOption(SORT_NAME_ASC, "名称 A-Z"),
            FilterOption(SORT_NAME_DESC, "名称 Z-A"),
            FilterOption(SORT_MODIFIED_DESC, "最近修改"),
            FilterOption(SORT_MODIFIED_ASC, "最早修改"),
            FilterOption(SORT_SIZE_DESC, "文件最大"),
            FilterOption(SORT_SIZE_ASC, "文件最小"),
        ),
        filters = listOf(
            FilterGroup(
                key = KEY_SPEC,
                label = "视频规格",
                kind = FilterGroupKind.SELECT,
                options = listOf(
                    FilterOption("", "全部"),
                    FilterOption(SPEC_4K, "4K"),
                    FilterOption(SPEC_3D, "3D"),
                ),
            ),
        ),
        defaultSort = defaultSort,
        supportsSearchWithFilters = false,
        supportsBrowseQuery = true,
        supportsHideWatched = true,
    )

    fun inferStereoHint(fileName: String): StereoHint = when {
        VR180_TOKEN_RE.containsMatchIn(fileName) -> StereoHint.VR180
        VR360_TOKEN_RE.containsMatchIn(fileName) -> StereoHint.VR360
        SBS_TOKEN_RE.containsMatchIn(fileName) -> StereoHint.SBS
        OU_TOKEN_RE.containsMatchIn(fileName) -> StereoHint.OU
        else -> StereoHint.MONO
    }

    private fun is4k(entry: Entry): Boolean {
        if (entry.item.isFolder) return false
        return entry.width >= 3800 ||
            entry.height >= 2000 ||
            UHD_4K_TOKEN_RE.containsMatchIn(entry.fileName) ||
            UHD_4K_TOKEN_RE.containsMatchIn(entry.item.title)
    }

    private fun is3d(entry: Entry): Boolean {
        if (entry.item.isFolder) return false
        return entry.item.stereoHint != StereoHint.MONO ||
            GENERIC_3D_TOKEN_RE.containsMatchIn(entry.fileName) ||
            GENERIC_3D_TOKEN_RE.containsMatchIn(entry.item.title)
    }

    fun filterAndSort(
        entries: List<Entry>,
        spec: SourceBrowseSpec,
        defaultSort: String? = null,
    ): List<Item> {
        val clean = spec.normalized()
        val queryLower = clean.query.lowercase()
        val videoSpec = (clean.selections[KEY_SPEC] as? FilterSelection.Single)?.value?.lowercase() ?: ""

        val filtered = entries.filter { entry ->
            val matchQuery = queryLower.isEmpty() ||
                entry.item.title.lowercase().contains(queryLower) ||
                entry.fileName.lowercase().contains(queryLower)
            if (!matchQuery) return@filter false
            when (videoSpec) {
                SPEC_4K -> is4k(entry)
                SPEC_3D -> is3d(entry)
                else -> true
            }
        }

        val effectiveSort = clean.sort ?: defaultSort
        if (effectiveSort.isNullOrEmpty()) {
            return filtered.map { it.item }
        }

        val comparator = Comparator<Entry> { a, b ->
            // Folders are always pinned ahead of files
            if (a.item.isFolder != b.item.isFolder) {
                return@Comparator if (a.item.isFolder) -1 else 1
            }
            val primary = when (effectiveSort) {
                SORT_NAME_ASC -> a.item.title.compareTo(b.item.title, ignoreCase = true)
                SORT_NAME_DESC -> b.item.title.compareTo(a.item.title, ignoreCase = true)
                SORT_MODIFIED_DESC -> compareNullablePositive(a.item.modifiedAtMs, b.item.modifiedAtMs, descending = true)
                SORT_MODIFIED_ASC -> compareNullablePositive(a.item.modifiedAtMs, b.item.modifiedAtMs, descending = false)
                SORT_SIZE_DESC -> compareNullablePositive(a.item.sizeBytes, b.item.sizeBytes, descending = true)
                SORT_SIZE_ASC -> compareNullablePositive(a.item.sizeBytes, b.item.sizeBytes, descending = false)
                else -> 0
            }
            if (primary != 0) return@Comparator primary
            val byTitle = a.item.title.compareTo(b.item.title, ignoreCase = true)
            if (byTitle != 0) byTitle else a.item.id.compareTo(b.item.id)
        }
        return filtered.sortedWith(comparator).map { it.item }
    }

    private fun compareNullablePositive(a: Long?, b: Long?, descending: Boolean): Int {
        val av = a?.takeIf { it > 0L }
        val bv = b?.takeIf { it > 0L }
        // Unknown values always sink to the bottom regardless of sort direction
        if (av == null && bv == null) return 0
        if (av == null) return 1
        if (bv == null) return -1
        return if (descending) bv.compareTo(av) else av.compareTo(bv)
    }
}
