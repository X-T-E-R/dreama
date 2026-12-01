package com.limelight.local.usb

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import com.limelight.local.media.Artwork
import com.limelight.local.media.Category
import com.limelight.local.media.ContainerSniffer
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Page
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.Shelf
import com.limelight.local.media.Source
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.PrefsStore
import com.limelight.local.strm.StrmResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

/** One mounted removable USB OTG flash drive / SSD volume or persisted SAF tree root. */
data class UsbVolume(
    val id: String,
    val label: String,
    val rootPath: String?,
    val uuid: String? = null,
    val isRemovable: Boolean = true,
    val isMounted: Boolean = true,
    val safTreeUri: String? = null,
) {
    val sourceId: String get() = "usb:$id"

    val hasReadableDirectory: Boolean
        get() = rootPath != null && File(rootPath).let { it.isDirectory && it.canRead() }
}

/** Injectable provider so USB OTG enumeration can be tested deterministically on JVM. */
fun interface UsbVolumeProvider {
    fun listMountedRemovableVolumes(): List<UsbVolume>
}

/**
 * Enumerates USB-C flash drives and external SSDs attached to Quest 3S via Android's
 * [StorageManager.getStorageVolumes] (with SAF `ACTION_OPEN_DOCUMENT_TREE` fallback storage).
 */
object UsbVolumeHelper {
    const val SOURCE_ID_PREFIX = "usb:"
    private const val PREFS_NAME = "depth3d_usb_saf_trees"
    private const val KEY_TREES = "tree_uris"

    @JvmStatic
    fun isUsbSourceId(sourceId: String): Boolean = sourceId.startsWith(SOURCE_ID_PREFIX)

    @JvmStatic
    fun safSourceIdForTreeUri(treeUri: String): String =
        "${SOURCE_ID_PREFIX}saf_${treeUri.hashCode().toUInt().toString(16)}"

    @JvmStatic
    fun enumerateRemovableVolumes(context: Context): List<UsbVolume> {
        val out = ArrayList<UsbVolume>()
        val seenPaths = HashSet<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            val volumes = runCatching { sm?.storageVolumes }.getOrNull().orEmpty()
            for ((index, vol) in volumes.withIndex()) {
                if (!vol.isRemovable || vol.isPrimary) continue
                if (vol.state != Environment.MEDIA_MOUNTED && vol.state != Environment.MEDIA_MOUNTED_READ_ONLY) {
                    continue
                }
                val dir = resolveVolumeDirectory(vol)
                val path = dir?.absolutePath
                if (path != null && !seenPaths.add(path)) continue
                val uuid = vol.uuid?.takeIf { it.isNotBlank() }
                val id = uuid ?: "otg_$index"
                val label = runCatching { vol.getDescription(context) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "USB Storage"
                out.add(
                    UsbVolume(
                        id = id,
                        label = label,
                        rootPath = path,
                        uuid = uuid,
                        isRemovable = true,
                        isMounted = true,
                    ),
                )
            }
        }
        // Append any user-granted SAF tree URIs that are not already covered by direct paths
        val savedTrees = loadSavedSafTreeUris(context)
        for ((idx, treeUri) in savedTrees.withIndex()) {
            val alreadyRepresented = out.any { it.safTreeUri == treeUri }
            if (!alreadyRepresented) {
                val label = Uri.parse(treeUri).lastPathSegment
                    ?.substringAfterLast(':')
                    ?.substringAfterLast('/')
                    ?.takeIf { it.isNotBlank() } ?: "USB OTG #${idx + 1}"
                out.add(
                    UsbVolume(
                        id = "saf_${treeUri.hashCode().toUInt().toString(16)}",
                        label = label,
                        rootPath = null,
                        isRemovable = true,
                        isMounted = true,
                        safTreeUri = treeUri,
                    ),
                )
            }
        }
        return out
    }

    /** Creates the standard Android SAF directory picker Intent for USB OTG fallback access. */
    @JvmStatic
    fun createSafTreePickerIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }

    /** Persists a SAF tree URI returned from [createSafTreePickerIntent]. */
    @JvmStatic
    fun persistSafTreeUri(context: Context, treeUri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val prefs = AndroidPrefsStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
        saveSafTreeUri(prefs, treeUri.toString())
    }

    @JvmStatic
    fun loadSavedSafTreeUris(context: Context): List<String> {
        val prefs = AndroidPrefsStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
        return loadSavedSafTreeUris(prefs)
    }

    /**
     * Revokes any persisted SAF tree permission and stored URI matching [sourceId] (used by
     * 忘记密码 so SAF USB grants do not resurrect). Physical media files are never modified.
     */
    @JvmStatic
    fun revokeSafTreeForSource(context: Context, sourceId: String): Boolean {
        val app = context.applicationContext ?: context
        val prefs = AndroidPrefsStore(app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
        val existing = loadSavedSafTreeUris(prefs)
        val matched = existing.filter { safSourceIdForTreeUri(it) == sourceId }
        if (matched.isEmpty()) return false
        for (uriStr in matched) {
            runCatching {
                app.contentResolver.releasePersistableUriPermission(
                    Uri.parse(uriStr),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        val remaining = existing.filterNot { it in matched }
        prefs.batch { p ->
            if (remaining.isEmpty()) p.remove(KEY_TREES) else p.putString(KEY_TREES, remaining.joinToString("\n"))
        }
        return true
    }

    /**
     * Resolves all mounted USB volume / persisted SAF tree source IDs whose root or tree URI
     * covers [uriString] (used by [com.limelight.local.privacy.PrivacyLaunchGate]).
     */
    @JvmStatic
    fun resolveSourceIdsForUri(context: Context, uriString: String): Set<String> =
        resolveSourceIdsForUri(uriString, enumerateRemovableVolumes(context))

    internal fun resolveSourceIdsForUri(uriString: String, volumes: List<UsbVolume>): Set<String> {
        if (uriString.isBlank() || volumes.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull()
        val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
        if (scheme == "file" || uriString.startsWith("/")) {
            val rawPath = if (scheme == "file") parsed?.path else uriString
            if (!rawPath.isNullOrBlank()) {
                val canonicalTarget = runCatching { File(rawPath).canonicalPath }.getOrElse { rawPath }
                for (vol in volumes) {
                    val root = vol.rootPath ?: continue
                    val canonicalRoot = runCatching { File(root).canonicalPath }.getOrElse { root }
                    val prefix = if (canonicalRoot.endsWith(File.separator)) canonicalRoot else canonicalRoot + File.separator
                    if (canonicalTarget == canonicalRoot || canonicalTarget.startsWith(prefix)) {
                        out += vol.sourceId
                    }
                }
            }
        } else if (scheme == "content") {
            val targetAuth = parsed?.authority
            val targetTreeDocId = runCatching { DocumentsContract.getTreeDocumentId(parsed) }.getOrNull()
            for (vol in volumes) {
                val safTree = vol.safTreeUri ?: continue
                if (uriString.equals(safTree, ignoreCase = true) ||
                    uriString.startsWith("$safTree/") ||
                    uriString.startsWith("$safTree?")
                ) {
                    out += vol.sourceId
                    continue
                }
                val treeParsed = runCatching { Uri.parse(safTree) }.getOrNull() ?: continue
                if (targetAuth != null && targetAuth.equals(treeParsed.authority, ignoreCase = true)) {
                    val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeParsed) }.getOrNull()
                    if (treeDocId != null && targetTreeDocId != null && treeDocId == targetTreeDocId) {
                        out += vol.sourceId
                    }
                }
            }
        }
        return out
    }

    internal fun saveSafTreeUri(prefs: PrefsStore, uriString: String) {
        val existing = loadSavedSafTreeUris(prefs).toMutableList()
        if (uriString !in existing) {
            existing.add(uriString)
            prefs.batch { p -> p.putString(KEY_TREES, existing.joinToString("\n")) }
        }
    }

    internal fun loadSavedSafTreeUris(prefs: PrefsStore): List<String> =
        prefs.getString(KEY_TREES, null)
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

    private fun resolveVolumeDirectory(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { volume.directory }.getOrNull()?.let { return it }
        }
        val uuid = volume.uuid?.takeIf { it.isNotBlank() }
        if (uuid != null) {
            val candidate = File("/storage/$uuid")
            if (candidate.isDirectory) return candidate
        }
        return runCatching {
            val method = volume.javaClass.getMethod("getPathFile")
            method.invoke(volume) as? File
        }.getOrNull()
    }
}

/**
 * [MediaSource] exposing a mounted USB OTG drive in the Wall browser, supporting both direct
 * filesystem paths (`/storage/<uuid>`) AND Android SAF `DocumentsContract` tree traversal when
 * Scoped Storage restricts direct file access. Supports folders, video containers, and `.strm`.
 */
class UsbVideoSource(
    val volume: UsbVolume,
    private val context: Context? = null,
) : MediaSource {

    override val source = Source(
        id = volume.sourceId,
        name = volume.label,
        kind = SourceKind.LOCAL,
        description = "USB OTG · ${volume.rootPath ?: "SAF"}",
    )

    override suspend fun home(): List<Shelf> {
        val items = listFolder(MediaSource.ROOT)
        return if (items.isEmpty()) emptyList()
        else listOf(Shelf(Category(MediaSource.ROOT, volume.label, items.size), items.take(HOME_ROW)))
    }

    override suspend fun browse(categoryId: String, page: Int): Page<Item> {
        if (page > 0) return Page(emptyList(), null)
        return Page(listFolder(categoryId), null)
    }

    override suspend fun detail(itemId: String): Item {
        if (volume.rootPath == null && volume.safTreeUri != null) {
            val name = itemId.substringAfterLast('|', itemId.substringAfterLast('/'))
            return Item(
                id = itemId,
                kind = if (itemId.startsWith(SAF_DIR_PREFIX)) ItemKind.FOLDER else ItemKind.VIDEO,
                title = name.substringBeforeLast('.', name),
            )
        }
        val file = resolveFile(itemId) ?: throw ItemNotFoundException(itemId)
        return toItem(file)
    }

    override suspend fun playback(itemId: String): PlaybackInfo = withContext(Dispatchers.IO) {
        if (volume.rootPath == null && volume.safTreeUri != null) {
            return@withContext playbackSafItem(itemId)
        }
        val file = resolveFile(itemId) ?: throw ItemNotFoundException(itemId)
        if (!file.isFile || !file.canRead()) {
            throw SourceUnavailableException("USB file unreadable: ${file.name}")
        }
        if (StrmResolver.isStrmFile(file.name)) {
            val text = readSmallText(file)
            val target = StrmResolver.parse(text, file.toURI().toString())
                ?: throw SourceUnavailableException("Invalid .strm target: ${file.name}")
            return@withContext PlaybackInfo(
                url = target.streamUri,
                headers = target.requestHeaders,
                title = target.title ?: file.nameWithoutExtension,
                mimeType = target.mimeType,
                sourceKind = SourceKind.LOCAL,
            )
        }
        ContainerSupport.requirePlayable(file.name) { readHead(file) }
        PlaybackInfo(
            url = file.toURI().toString(),
            title = file.nameWithoutExtension,
            sourceKind = SourceKind.LOCAL,
        )
    }

    private suspend fun listFolder(categoryId: String): List<Item> = withContext(Dispatchers.IO) {
        val rootPath = volume.rootPath
        if (rootPath != null) {
            val rootDir = File(rootPath)
            if (rootDir.isDirectory && rootDir.canRead()) {
                val targetDir = if (categoryId == MediaSource.ROOT || categoryId == "/") {
                    rootDir
                } else {
                    resolveFile(categoryId) ?: return@withContext emptyList()
                }
                val children = targetDir.listFiles() ?: return@withContext emptyList()
                return@withContext children
                    .filter { !it.name.startsWith(".") && it.canRead() }
                    .filter { f ->
                        f.isDirectory || StrmResolver.isStrmFile(f.name) ||
                            ContainerSupport.isVideoFile(f.name, f.length())
                    }
                    .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
                    .map(::toItem)
            }
        }
        val safRoot = volume.safTreeUri
        val app = context?.applicationContext
        if (safRoot != null && app != null) {
            return@withContext listSafFolder(app, Uri.parse(safRoot), categoryId)
        }
        emptyList()
    }

    private fun listSafFolder(app: Context, treeUri: Uri, categoryId: String): List<Item> {
        val parentDocId = if (categoryId == MediaSource.ROOT || categoryId == "/") {
            DocumentsContract.getTreeDocumentId(treeUri)
        } else {
            categoryId.removePrefix(SAF_DIR_PREFIX).substringBefore('|')
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = ArrayList<Item>()
        runCatching {
            app.contentResolver.query(childrenUri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val docId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val mime = c.getString(2).orEmpty()
                    val size = if (c.isNull(3)) -1L else c.getLong(3)
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (isDir) {
                        out.add(Item(id = "$SAF_DIR_PREFIX$docId|$name", kind = ItemKind.FOLDER, title = name))
                    } else if (StrmResolver.isStrmFile(name) || ContainerSupport.isVideoFile(name, size)) {
                        val isStrm = StrmResolver.isStrmFile(name)
                        val unsupported = if (isStrm) null else ContainerSupport.unsupportedFormat(name)?.let(ContainerSupport::badge)
                        val sizeStr = if (!isStrm && size > 0L) String.format(Locale.ROOT, "%.1f GB", size / 1e9) else if (isStrm) "STRM" else null
                        out.add(
                            Item(
                                id = "$SAF_FILE_PREFIX$docId|$name",
                                kind = ItemKind.VIDEO,
                                title = name.substringBeforeLast('.', name),
                                subtitle = listOfNotNull(unsupported, sizeStr).joinToString(" · "),
                                badges = listOfNotNull(unsupported, if (isStrm) "STRM" else null),
                            ),
                        )
                    }
                }
            }
        }
        return out.sortedWith(compareByDescending<Item> { it.isFolder }.thenBy { it.title.lowercase(Locale.ROOT) })
    }

    private fun playbackSafItem(itemId: String): PlaybackInfo {
        val app = context?.applicationContext
            ?: throw SourceUnavailableException("SAF context unavailable")
        val treeUri = Uri.parse(volume.safTreeUri ?: throw ItemNotFoundException(itemId))
        val stripped = itemId.removePrefix(SAF_FILE_PREFIX)
        val docId = stripped.substringBefore('|')
        val name = stripped.substringAfter('|', docId)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        if (StrmResolver.isStrmFile(name)) {
            val text = (app.contentResolver.openInputStream(docUri)
                ?: throw SourceUnavailableException("Unable to open SAF .strm: $name")).use { s ->
                val buf = ByteArray(StrmResolver.MAX_STRM_BYTES)
                var n = 0
                while (n < buf.size) {
                    val r = s.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                String(buf, 0, n, Charsets.UTF_8)
            }
            val target = StrmResolver.parse(text, docUri.toString())
                ?: throw SourceUnavailableException("Invalid SAF .strm target: $name")
            return PlaybackInfo(
                url = target.streamUri,
                headers = target.requestHeaders,
                title = target.title ?: name.substringBeforeLast('.', name),
                mimeType = target.mimeType,
                sourceKind = SourceKind.LOCAL,
            )
        }
        ContainerSupport.requirePlayable(name) {
            app.contentResolver.openInputStream(docUri)?.use { s ->
                val buf = ByteArray(ContainerSniffer.HEAD_BYTES)
                var n = 0
                while (n < buf.size) {
                    val r = s.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                buf.copyOf(n)
            }
        }
        return PlaybackInfo(
            url = docUri.toString(),
            title = name.substringBeforeLast('.', name),
            sourceKind = SourceKind.LOCAL,
        )
    }

    private fun resolveFile(itemId: String): File? {
        val rootPath = volume.rootPath ?: return null
        val rootCanonical = runCatching { File(rootPath).canonicalFile }.getOrNull() ?: return null
        val rel = itemId.removePrefix("/").trimEnd('/')
        val candidate = if (rel.isEmpty()) rootCanonical else File(rootCanonical, rel)
        val resolved = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        if (resolved.path != rootCanonical.path && !resolved.path.startsWith(rootPrefix)) {
            return null
        }
        return resolved
    }

    private fun relativeId(file: File): String {
        val rootPath = volume.rootPath ?: return file.name
        val rootCanonical = runCatching { File(rootPath).canonicalFile }.getOrElse { File(rootPath) }
        val fileCanonical = runCatching { file.canonicalFile }.getOrElse { file }
        val rel = fileCanonical.toRelativeString(rootCanonical).replace(File.separatorChar, '/')
        return if (file.isDirectory) "/${rel.trim('/')}/" else "/${rel.trim('/')}"
    }

    private fun toItem(file: File): Item {
        val id = relativeId(file)
        if (file.isDirectory) {
            return Item(id = id, kind = ItemKind.FOLDER, title = file.name)
        }
        val isStrm = StrmResolver.isStrmFile(file.name)
        val unsupported = if (isStrm) null else ContainerSupport.unsupportedFormat(file.name)?.let(ContainerSupport::badge)
        val sizeStr = if (!isStrm && file.length() > 0L) {
            String.format(Locale.ROOT, "%.1f GB", file.length() / 1e9)
        } else if (isStrm) {
            "STRM"
        } else {
            null
        }
        val uriStr = file.toURI().toString()
        val art = if (isStrm) null else Artwork(uriStr, isVideoFrame = true, cacheKey = "usb:$uriStr:${file.lastModified()}")
        return Item(
            id = id,
            kind = ItemKind.VIDEO,
            title = file.nameWithoutExtension,
            poster = art,
            backdrop = art,
            subtitle = listOfNotNull(unsupported, file.parentFile?.name, sizeStr).joinToString(" · "),
            badges = listOfNotNull(unsupported, if (isStrm) "STRM" else null),
        )
    }

    private fun readHead(file: File): ByteArray {
        return file.inputStream().use { s ->
            val buf = ByteArray(ContainerSniffer.HEAD_BYTES)
            var n = 0
            while (n < buf.size) {
                val r = s.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            buf.copyOf(n)
        }
    }

    private fun readSmallText(file: File): String {
        if (file.length() > StrmResolver.MAX_STRM_BYTES) {
            throw IOException("STRM file exceeds ${StrmResolver.MAX_STRM_BYTES} bytes")
        }
        return file.readText(Charsets.UTF_8)
    }

    companion object {
        private const val HOME_ROW = 20
        private const val SAF_DIR_PREFIX = "saf-dir:"
        private const val SAF_FILE_PREFIX = "saf-file:"
    }
}
