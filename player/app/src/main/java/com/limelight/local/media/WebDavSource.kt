package com.limelight.local.media

import com.limelight.local.WebDav
import com.limelight.local.strm.StrmResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A WebDAV share, in practice Google Drive served by rclone on the Mac
 * (scripts/serve-gdrive.sh). Folders are the categories; an id is the path the
 * server sent, percent-encoded, with folders ending in "/".
 *
 * There is no art: grabbing a frame means pulling part of the file over the
 * network for every poster, so remote items are drawn as placeholders.
 */
class WebDavSource(
    private val server: WebDav.Server,
    private val sourceId: String = ID,
    private val strmReader: (String) -> ByteArray? = { WebDav.readBytes(server, it, StrmResolver.MAX_STRM_BYTES) },
    // A file's first bytes, read only when one whose name the player cannot open is played,
    // or a .ts that may be a TypeScript source
    private val head: (String) -> ByteArray? = { WebDav.readHead(server, it, ContainerSniffer.HEAD_BYTES) },
) : QueryableMediaSource, ReachabilityProbe {

    internal var directoryLister: (String) -> List<WebDav.Item> = { WebDav.list(server, it) }

    constructor(config: WebDavServerConfig) : this(
        server = config.toWebDavServer(),
        sourceId = config.id,
    )

    override val source = Source(sourceId, server.name ?: "WebDAV", SourceKind.WEBDAV,
        "WebDAV · " + server.base.substringAfter("://"))

    override val supportsFilters: Boolean = true
    override val supportsSearch: Boolean = false
    override val usesOpaqueCursor: Boolean = false

    // What each id looked like when last listed, so detail() needs no request
    private val known = ConcurrentHashMap<String, Item>()

    override suspend fun home(): List<Shelf> {
        val items = list("/")
        return if (items.isEmpty()) emptyList()
        else listOf(Shelf(Category("/", "", items.size), items.take(HOME_ROW)))
    }

    override suspend fun filtersForCategory(categoryId: String): FiltersSpec =
        NativeFolderQuery.filtersSpec(defaultSort = NativeFolderQuery.SORT_NAME_ASC)

    override suspend fun browse(categoryId: String, page: Int): Page<Item> {
        val path = if (categoryId == MediaSource.ROOT) "/" else categoryId
        // A share lists a folder in one answer, so there is only ever one page
        return Page(if (page == 0) list(path) else emptyList(), null)
    }

    override suspend fun browseScoped(
        spec: SourceBrowseSpec,
        cursor: String?,
        filtersSpec: FiltersSpec?,
    ): Page<Item> {
        val page = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        if (page > 0) return Page(emptyList(), null)
        val clean = spec.normalized()
        val path = if (clean.categoryId == MediaSource.ROOT) "/" else clean.categoryId
        val entries = listRaw(path).map { raw ->
            val mapped = item(raw).also { known[it.id] = it }
            NativeFolderQuery.Entry(item = mapped, fileName = raw.name)
        }
        val ordered = NativeFolderQuery.filterAndSort(
            entries = entries,
            spec = clean,
            defaultSort = NativeFolderQuery.SORT_NAME_ASC,
        )
        return Page(ordered, null)
    }

    // Ids outlive the listing that produced them (继续观看 is stored in Room),
    // so an unseen one is rebuilt from the path alone
    override suspend fun detail(itemId: String): Item = known[itemId]
        ?: if (itemId.endsWith("/")) folder(itemId, WebDav.decode(itemId).trimEnd('/').substringAfterLast('/'), 0L)
        else video(itemId, WebDav.decode(itemId).substringAfterLast('/'), -1L, 0L)

    override suspend fun playback(itemId: String): PlaybackInfo {
        if (itemId.endsWith("/")) {
            throw ItemNotFoundException(itemId)
        }
        val decodedName = WebDav.decode(itemId)
        if (StrmResolver.isStrmFile(decodedName)) {
            val raw = withContext(Dispatchers.IO) {
                try {
                    strmReader(itemId)
                } catch (e: WebDav.WebDavException) {
                    throw when {
                        e.reason == WebDav.WebDavException.Reason.UNAUTHORIZED -> SourceNeedsAuthException("HTTP ${e.statusCode}")
                        e.statusCode == 404 -> ItemNotFoundException(itemId)
                        else -> SourceUnavailableException(e.message ?: e.toString(), e)
                    }
                } catch (e: IOException) {
                    throw SourceUnavailableException(e.message ?: e.toString(), e)
                }
            } ?: throw SourceUnavailableException("Unable to read .strm file: $decodedName")
            val target = StrmResolver.parse(String(raw, Charsets.UTF_8), server.base + itemId)
                ?: throw SourceUnavailableException("Invalid .strm target: $decodedName")
            // Never forward WebDAV Basic Auth onto an external .strm target URL
            return PlaybackInfo(
                url = target.streamUri,
                headers = target.requestHeaders,
                title = target.title ?: detail(itemId).title,
                mimeType = target.mimeType,
                sourceKind = SourceKind.WEBDAV,
            )
        }
        // A name the player cannot open is checked against the file's first bytes, here only.
        // A read that fails is the share's failure, not the format's: reported as the
        // listing and the probe report theirs, so the wall offers a retry or a sign-in
        withContext(Dispatchers.IO) {
            try {
                ContainerSupport.requirePlayable(decodedName) { head(itemId) }
            } catch (e: WebDav.WebDavException) {
                throw when {
                    e.reason == WebDav.WebDavException.Reason.UNAUTHORIZED -> SourceNeedsAuthException("HTTP ${e.statusCode}")
                    e.statusCode == 404 -> ItemNotFoundException(itemId)
                    else -> SourceUnavailableException(e.message ?: e.toString(), e)
                }
            } catch (e: IOException) {
                throw SourceUnavailableException(e.message ?: e.toString(), e)
            }
        }
        return PlaybackInfo(server.base + itemId, mapOf("Authorization" to server.auth()),
            detail(itemId).title)
    }

    /**
     * Fast, cooperatively cancellable reachability probe with a bounded [timeoutMs] call timeout.
     * Cancels the underlying HTTP socket immediately when the calling coroutine is cancelled,
     * and throws [SourceUnavailableException] or [SourceNeedsAuthException] on failure.
     */
    override suspend fun probeReachable(timeoutMs: Long): Unit = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            val handle = WebDav.enqueueProbe(
                server,
                timeoutMs,
                object : WebDav.ProbeCallback {
                    override fun onSuccess() {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onUnauthorized(statusCode: Int) {
                        if (cont.isActive) {
                            cont.resumeWithException(SourceNeedsAuthException("HTTP $statusCode"))
                        }
                    }

                    override fun onFailure(error: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(SourceUnavailableException(error.message ?: error.toString(), error))
                        }
                    }
                },
            )
            cont.invokeOnCancellation { handle.cancel() }
        }
    }

    private suspend fun listRaw(path: String): List<WebDav.Item> = withContext(Dispatchers.IO) {
        try {
            directoryLister(path)
        } catch (e: IOException) {
            throw SourceUnavailableException(e.message ?: e.toString(), e)
        }
    }

    private suspend fun list(path: String): List<Item> =
        listRaw(path).map { item(it) }.onEach { known[it.id] = it }

    private fun item(i: WebDav.Item): Item =
        if (i.dir) folder(if (i.href.endsWith("/")) i.href else i.href + "/", i.name, i.modifiedAt)
        else video(i.href, i.name, i.size, i.modifiedAt)

    private fun folder(href: String, name: String, modifiedAt: Long) = Item(
        id = href,
        kind = ItemKind.FOLDER,
        title = name,
        modifiedAtMs = modifiedAt.takeIf { it > 0L },
    )

    private fun video(href: String, name: String, bytes: Long, modifiedAt: Long): Item {
        val folder = WebDav.decode(href).substringBeforeLast('/', "").substringAfterLast('/')
        val size = if (bytes > 0) String.format(Locale.ROOT, "%.1f GB", bytes / 1e9) else null
        val unsupported = ContainerSupport.unsupportedFormat(name)?.let(ContainerSupport::badge)
        return Item(
            id = href,
            kind = ItemKind.VIDEO,
            title = name.substringBeforeLast('.', name),
            stereoHint = NativeFolderQuery.inferStereoHint(name),
            subtitle = listOfNotNull(unsupported, folder.takeIf { it.isNotEmpty() }, size).joinToString(" · "),
            badges = listOfNotNull(unsupported),
            sizeBytes = bytes.takeIf { it >= 0L },
            modifiedAtMs = modifiedAt.takeIf { it > 0L },
        )
    }

    companion object {
        const val ID = "webdav"
        const val DEFAULT_PROBE_TIMEOUT_MS = ReachabilityProbe.DEFAULT_PROBE_TIMEOUT_MS
        private const val HOME_ROW = 20
    }
}
