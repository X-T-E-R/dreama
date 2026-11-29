package com.limelight.local.library

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.WebDav
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceNeedsSetupException
import com.limelight.local.media.WebDavSource
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.util.Locale

data class DiscoveredFolder(
    /** Normalized decoded folder path stored in `library_files.folderPath` (no trailing `/` except `"/"`). */
    val folderPath: String,
    /** Transport path passed to [LibrarySourceDriver.listFolder] (WebDAV encoded href or local path). */
    val transportPath: String,
    /** Decoded folder basename used for skip checks and season-folder detection. */
    val name: String,
    /** Depth relative to source root (root = 0). */
    val depth: Int = 0,
)

data class DiscoveredVideo(
    val itemId: String,
    val fileName: String,
    val sizeBytes: Long,
    /** File modification time in epoch millis (0 when unknown). */
    val modifiedAt: Long,
    val etag: String? = null,
    val durationMs: Long? = null,
    val height: Int? = null,
)

data class FolderListing(
    val folderPath: String,
    val subfolders: List<DiscoveredFolder>,
    val videos: List<DiscoveredVideo>,
    val sidecars: List<SidecarEntry>,
    /** True when the driver truncated results due to the per-source video cap (skips missing detection). */
    val truncatedByCap: Boolean = false,
)

/**
 * Source-agnostic traversal and sidecar reader used by [LibraryScanner].
 * Implemented for WebDAV, Android MediaStore local storage, and plain local directories.
 */
interface LibrarySourceDriver {
    val sourceId: String
    val sourceKind: SourceKind

    fun rootFolder(): DiscoveredFolder

    /**
     * Lists a single folder non-recursively. Must throw on network/auth/timeout/I/O failures
     * so [LibraryScanner] skips the folder without marking existing files missing.
     */
    suspend fun listFolder(folder: DiscoveredFolder): FolderListing

    /**
     * Optional sidecar lookup for a parent folder (e.g. a show folder containing `tvshow.nfo`
     * when MediaStore only reports the child season folder). Returns `null` when unavailable
     * or when BFS traversal already cached parent sidecars.
     */
    suspend fun listSidecarsInFolder(folderPath: String): List<SidecarEntry>? = null

    /**
     * Reads up to [maxBytes] of a sidecar `.nfo` file. Returns `null` if unreadable, missing,
     * oversized, or blocked by missing All Files Access permission.
     */
    suspend fun readSidecarBytes(path: String, maxBytes: Int = NfoParser.MAX_NFO_BYTES): ByteArray?

    /** Best-effort cancellation of any in-flight network requests owned by this driver. */
    fun cancelInFlight() {}
}

/**
 * WebDAV driver backed by [WebDav.listForLibrary] (15 s per-folder timeout) and
 * [WebDav.readBytes] (`Range: bytes=0-1048575`, 10 s timeout).
 */
class WebDavLibraryDriver(
    private val server: WebDav.Server,
    override val sourceId: String = WebDavSource.ID,
    private val session: WebDav.LibrarySession = WebDav.LibrarySession(
        DEFAULT_FOLDER_TIMEOUT_MS,
        DEFAULT_FILE_TIMEOUT_MS,
    ),
) : LibrarySourceDriver {

    override val sourceKind: SourceKind = SourceKind.WEBDAV

    override fun rootFolder(): DiscoveredFolder =
        DiscoveredFolder(folderPath = "/", transportPath = "/", name = "", depth = 0)

    override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
        val rawItems = session.listForLibrary(server, folder.transportPath)
        val subfolders = ArrayList<DiscoveredFolder>()
        val videos = ArrayList<DiscoveredVideo>()
        val sidecars = ArrayList<SidecarEntry>()

        for (item in rawItems) {
            when {
                item.dir -> {
                    val transport = if (item.href.endsWith("/")) item.href else "${item.href}/"
                    val decoded = normalizeFolderPath(WebDav.decode(item.href))
                    subfolders += DiscoveredFolder(
                        folderPath = decoded,
                        transportPath = transport,
                        name = item.name,
                        depth = folder.depth + 1,
                    )
                }
                WebDav.isVideo(item.name, item.size) -> {
                    videos += DiscoveredVideo(
                        itemId = item.href,
                        fileName = item.name,
                        sizeBytes = item.size.coerceAtLeast(0L),
                        modifiedAt = item.modifiedAt,
                        etag = item.etag,
                    )
                }
                WebDav.isNfo(item.name) || WebDav.isSidecarImage(item.name) -> {
                    sidecars += SidecarEntry(
                        name = item.name,
                        path = item.href,
                        sizeBytes = item.size.coerceAtLeast(0L),
                        modifiedAt = item.modifiedAt,
                        etag = item.etag,
                    )
                }
            }
        }
        return FolderListing(
            folderPath = folder.folderPath,
            subfolders = subfolders,
            videos = videos,
            sidecars = sidecars,
        )
    }

    override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? {
        return try {
            session.readBytes(server, path, maxBytes)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            val safe = DiagnosticLogSanitizer.sanitizeMessageHead(e.message)
            LimeLog.warning("depth3d: webdav sidecar read failed ($sourceId): ${e.javaClass.simpleName}: $safe")
            null
        }
    }

    override fun cancelInFlight() {
        session.cancelAll()
    }

    companion object {
        const val DEFAULT_FOLDER_TIMEOUT_MS = 15_000L
        const val DEFAULT_FILE_TIMEOUT_MS = 10_000L

        internal fun normalizeFolderPath(decoded: String): String {
            val trimmed = decoded.replace('\\', '/').trimEnd('/')
            return if (trimmed.isEmpty()) "/" else if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        }
    }
}

/**
 * Local filesystem folder driver for real directory traversal and tests.
 * Reads `.nfo` and sidecar images ONLY when [hasAllFilesAccess] returns true.
 */
class LocalDirectoryLibraryDriver(
    private val rootDir: File,
    override val sourceId: String = LocalVideoSource.ID,
    private val hasAllFilesAccess: () -> Boolean = { true },
    private val itemIdForFile: (File) -> String = { f -> f.absolutePath },
) : LibrarySourceDriver {

    override val sourceKind: SourceKind = SourceKind.LOCAL

    private val canonicalRoot: String = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)

    override fun rootFolder(): DiscoveredFolder = DiscoveredFolder(
        folderPath = normalizeLocalPath(rootDir.absolutePath),
        transportPath = rootDir.absolutePath,
        name = rootDir.name,
        depth = 0,
    )

    override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
        val dir = File(folder.transportPath)
        if (!dir.isDirectory || !dir.canRead()) {
            throw IOException("Directory unreadable: ${folder.folderPath}")
        }
        val children = dir.listFiles() ?: throw IOException("Directory listFiles returned null: ${folder.folderPath}")
        val allowSidecars = hasAllFilesAccess()

        val subfolders = ArrayList<DiscoveredFolder>()
        val videos = ArrayList<DiscoveredVideo>()
        val sidecars = ArrayList<SidecarEntry>()

        for (child in children.sortedBy { it.name.lowercase(Locale.ROOT) }) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                // Guard against symlink cycles escaping root
                val canonical = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!canonical.startsWith(canonicalRoot)) continue
                subfolders += DiscoveredFolder(
                    folderPath = normalizeLocalPath(child.absolutePath),
                    transportPath = child.absolutePath,
                    name = name,
                    depth = folder.depth + 1,
                )
            } else if (child.isFile) {
                // Only a video name costs a stat for the size (a small .ts is a TypeScript source)
                val videoBytes = if (WebDav.isVideo(name)) child.length().coerceAtLeast(0L) else -1L
                when {
                    videoBytes >= 0 && WebDav.isVideo(name, videoBytes) -> {
                        videos += DiscoveredVideo(
                            itemId = itemIdForFile(child),
                            fileName = name,
                            sizeBytes = videoBytes,
                            modifiedAt = child.lastModified().coerceAtLeast(0L),
                        )
                    }
                    allowSidecars && (WebDav.isNfo(name) || WebDav.isSidecarImage(name)) -> {
                        sidecars += SidecarEntry(
                            name = name,
                            path = child.absolutePath,
                            sizeBytes = child.length().coerceAtLeast(0L),
                            modifiedAt = child.lastModified().coerceAtLeast(0L),
                        )
                    }
                }
            }
        }
        return FolderListing(
            folderPath = folder.folderPath,
            subfolders = subfolders,
            videos = videos,
            sidecars = sidecars,
        )
    }

    override suspend fun listSidecarsInFolder(folderPath: String): List<SidecarEntry>? {
        if (!hasAllFilesAccess()) return emptyList()
        return readLocalSidecarsInDir(File(folderPath))
    }

    override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? {
        if (!hasAllFilesAccess()) return null
        return readLocalFileBounded(File(path), maxBytes)
    }
}

/**
 * Production Android local-video library driver backed by [MediaStore.Video.Media] so every
 * video keeps its canonical `"v:<MediaStore._ID>"` id (matching [LocalVideoSource] and
 * `watch_progress`). Reads sidecar `.nfo` and images from the filesystem ONLY when All Files
 * Access (`MANAGE_EXTERNAL_STORAGE` on API 30+, or read storage permission on API < 30) is granted.
 */
class MediaStoreLocalLibraryDriver(
    context: Context,
    private val hasAllFilesAccess: () -> Boolean = { defaultHasAllFilesAccess(context) },
    private val maxDepth: Int = LibraryScanner.MAX_FOLDER_DEPTH,
    private val maxVideosPerSource: Int = LibraryScanner.MAX_VIDEOS_PER_SOURCE,
) : LibrarySourceDriver {

    private val app = context.applicationContext
    override val sourceId: String = LocalVideoSource.ID
    override val sourceKind: SourceKind = SourceKind.LOCAL

    @Volatile
    private var snapshotByFolder: Map<String, List<DiscoveredVideo>> = emptyMap()

    override fun rootFolder(): DiscoveredFolder =
        DiscoveredFolder(folderPath = ROOT_SENTINEL, transportPath = ROOT_SENTINEL, name = "", depth = 0)

    override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
        if (folder.folderPath == ROOT_SENTINEL) {
            if (!LocalVideoSource.hasPermission(app)) {
                throw SourceNeedsSetupException("Missing local video permission")
            }
            val (grouped, truncated) = queryMediaStoreVideosGroupedByFolder()
            snapshotByFolder = grouped
            val subfolders = grouped.keys.sorted().map { dirPath ->
                val baseName = dirPath.trimEnd('/').substringAfterLast('/')
                DiscoveredFolder(
                    folderPath = dirPath,
                    transportPath = dirPath,
                    name = baseName,
                    depth = 1,
                )
            }
            return FolderListing(
                folderPath = ROOT_SENTINEL,
                subfolders = subfolders,
                videos = emptyList(),
                sidecars = emptyList(),
                truncatedByCap = truncated,
            )
        }

        val videos = snapshotByFolder[folder.folderPath].orEmpty()
        val sidecars = if (hasAllFilesAccess()) {
            readLocalSidecarsInDir(File(folder.folderPath))
        } else {
            emptyList()
        }
        return FolderListing(
            folderPath = folder.folderPath,
            subfolders = emptyList(),
            videos = videos,
            sidecars = sidecars,
        )
    }

    override suspend fun listSidecarsInFolder(folderPath: String): List<SidecarEntry>? {
        if (!hasAllFilesAccess()) return emptyList()
        return readLocalSidecarsInDir(File(folderPath))
    }

    override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? {
        if (!hasAllFilesAccess()) return null
        return readLocalFileBounded(File(path), maxBytes)
    }

    private fun queryMediaStoreVideosGroupedByFolder(): Pair<Map<String, List<DiscoveredVideo>>, Boolean> {
        val cols = buildList {
            add(MediaStore.Video.Media._ID)
            add(MediaStore.Video.Media.DISPLAY_NAME)
            add(MediaStore.Video.Media.SIZE)
            add(MediaStore.Video.Media.DATE_MODIFIED)
            add(MediaStore.Video.Media.DURATION)
            add(MediaStore.Video.Media.HEIGHT)
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= 29) {
                add(MediaStore.MediaColumns.RELATIVE_PATH)
            }
        }.toTypedArray()

        val externalRoot = runCatching {
            normalizeLocalPath(Environment.getExternalStorageDirectory().absolutePath)
        }.getOrDefault("/storage/emulated/0")

        val grouped = LinkedHashMap<String, MutableList<DiscoveredVideo>>()
        var truncated = false
        app.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            cols,
            null,
            null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { c ->
            val idIdx = c.getColumnIndex(MediaStore.Video.Media._ID)
            val nameIdx = c.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeIdx = c.getColumnIndex(MediaStore.Video.Media.SIZE)
            val modIdx = c.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
            val durIdx = c.getColumnIndex(MediaStore.Video.Media.DURATION)
            val heightIdx = c.getColumnIndex(MediaStore.Video.Media.HEIGHT)
            val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
            val bucketIdx = c.getColumnIndex(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val relIdx = if (Build.VERSION.SDK_INT >= 29) c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH) else -1

            var discovered = 0
            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                if (name.isNullOrBlank()) continue

                val dataPath = if (dataIdx >= 0) c.getString(dataIdx) else null
                val relPath = if (relIdx >= 0) c.getString(relIdx) else null
                val bucket = if (bucketIdx >= 0) c.getString(bucketIdx) else null

                val folderPath = resolveFolderPath(dataPath, relPath, bucket, externalRoot)
                if (computeRelativeDepth(folderPath, externalRoot) > maxDepth) {
                    continue
                }
                if (FileNameParser.shouldSkip(name, folderPath)) {
                    continue
                }
                if (discovered >= maxVideosPerSource) {
                    truncated = true
                    break
                }

                val sizeBytes = if (sizeIdx >= 0) c.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                // MediaStore.DATE_MODIFIED is in epoch seconds -> convert to epoch millis
                val modSec = if (modIdx >= 0) c.getLong(modIdx).coerceAtLeast(0L) else 0L
                val modifiedAtMs = if (modSec > 10_000_000_000L) modSec else modSec * 1_000L
                val durationMs = if (durIdx >= 0) c.getLong(durIdx).takeIf { it > 0L } else null
                val height = if (heightIdx >= 0) c.getInt(heightIdx).takeIf { it > 0 } else null

                grouped.getOrPut(folderPath) { ArrayList() }.add(
                    DiscoveredVideo(
                        itemId = "v:$id",
                        fileName = name,
                        sizeBytes = sizeBytes,
                        modifiedAt = modifiedAtMs,
                        etag = null,
                        durationMs = durationMs,
                        height = height,
                    ),
                )
                discovered++
            }
        }
        return grouped to truncated
    }

    private fun resolveFolderPath(
        dataPath: String?,
        relPath: String?,
        bucket: String?,
        externalRoot: String,
    ): String {
        if (!dataPath.isNullOrBlank()) {
            val parent = File(dataPath).parent
            if (!parent.isNullOrBlank()) return normalizeLocalPath(parent)
        }
        if (!relPath.isNullOrBlank()) {
            val clean = relPath.replace('\\', '/').trim('/')
            return if (clean.isEmpty()) externalRoot else "$externalRoot/$clean"
        }
        if (!bucket.isNullOrBlank()) {
            return "$externalRoot/${bucket.trim('/')}"
        }
        return externalRoot
    }

    private fun computeRelativeDepth(folderPath: String, rootPrefix: String): Int {
        val normFolder = normalizeLocalPath(folderPath)
        val normRoot = normalizeLocalPath(rootPrefix)
        val relative = if (normFolder.startsWith("$normRoot/")) {
            normFolder.substring(normRoot.length + 1)
        } else if (normFolder == normRoot) {
            ""
        } else {
            normFolder.trimStart('/')
        }
        if (relative.isEmpty()) return 0
        return relative.split('/').count { it.isNotEmpty() }
    }

    companion object {
        private const val ROOT_SENTINEL = "__local_mediastore_root__"

        fun defaultHasAllFilesAccess(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= 30) {
                runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            } else {
                LocalVideoSource.hasPermission(context)
            }
        }
    }
}

internal fun normalizeLocalPath(path: String): String {
    val replaced = path.replace('\\', '/').trimEnd('/')
    return if (replaced.isEmpty()) "/" else replaced
}

internal fun readLocalSidecarsInDir(dir: File): List<SidecarEntry> {
    if (!dir.isDirectory || !dir.canRead()) return emptyList()
    val files = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
    val out = ArrayList<SidecarEntry>()
    for (f in files) {
        if (!f.isFile || !f.canRead()) continue
        val name = f.name
        if (name.startsWith(".")) continue
        if (WebDav.isNfo(name) || WebDav.isSidecarImage(name)) {
            out += SidecarEntry(
                name = name,
                path = f.absolutePath,
                sizeBytes = f.length().coerceAtLeast(0L),
                modifiedAt = f.lastModified().coerceAtLeast(0L),
            )
        }
    }
    return out
}

internal fun readLocalFileBounded(file: File, maxBytes: Int): ByteArray? {
    if (maxBytes <= 0 || !file.isFile || !file.canRead()) return null
    val len = file.length()
    if (len <= 0L || len > maxBytes.toLong()) return null
    return runCatching {
        file.inputStream().use { input ->
            val buf = ByteArray(len.toInt())
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) break
                off += n
            }
            if (off == buf.size) buf else buf.copyOf(off)
        }
    }.getOrNull()
}
