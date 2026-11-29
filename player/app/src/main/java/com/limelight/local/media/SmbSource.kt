package com.limelight.local.media

import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbEntry
import com.limelight.local.smb.SmbErrors
import com.limelight.local.smb.SmbException
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbFs
import com.limelight.local.smb.SmbPaths
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbSetupException
import com.limelight.local.smb.SmbUnavailableException
import com.limelight.local.smb.SmbjFileOpener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * An SMB2/3 share (NAS, Windows or macOS file sharing), browsed like the WebDAV source:
 * folders are categories, ids are share paths (decoded, `/`-separated, folders ending in `/`),
 * and playback hands the player an `smb://` URL that carries only the source id; the data
 * source looks the password up in [com.limelight.local.smb.SmbStore].
 */
class SmbSource(
    val config: SmbServerConfig,
    private val pool: SmbClientPool = SmbClientPool.shared,
    // A file's first bytes, read only when one whose name the player cannot open is played,
    // or a .ts that may be a TypeScript source
    private val head: (String) -> ByteArray? = {
        SmbFs.readHead(config, it, ContainerSniffer.HEAD_BYTES, SmbjFileOpener(pool))
    },
) : MediaSource, ReachabilityProbe {

    override val source = Source(config.id, config.name, SourceKind.SMB, "SMB · " + config.displayAddress)

    private val known = ConcurrentHashMap<String, Item>()

    private val rootId: String get() = SmbPaths.folderId(config.rootPath)

    override suspend fun home(): List<Shelf> {
        val items = list(rootId)
        return if (items.isEmpty()) emptyList()
        else listOf(Shelf(Category(rootId, "", items.size), items.take(HOME_ROW)))
    }

    override suspend fun browse(categoryId: String, page: Int): Page<Item> {
        val path = if (categoryId == MediaSource.ROOT) rootId else categoryId
        // One QUERY_DIRECTORY answers the whole folder, so there is only ever one page
        return Page(if (page == 0) list(path) else emptyList(), null)
    }

    override suspend fun detail(itemId: String): Item = known[itemId]
        ?: if (itemId.endsWith("/")) folder(SmbPaths.normalize(itemId), SmbPaths.name(itemId))
        else video(SmbPaths.normalize(itemId), SmbPaths.name(itemId), -1)

    override suspend fun playback(itemId: String): PlaybackInfo {
        if (itemId.endsWith("/")) throw ItemNotFoundException(itemId)
        // A name the player cannot open is checked against the file's first bytes, here only, as
        // for WebDAV. A read that fails is the share's failure, not the format's: reported as the
        // listing and the probe report theirs, so the wall offers 重试 or 检查设置
        withContext(Dispatchers.IO) {
            try {
                runInterruptible { ContainerSupport.requirePlayable(itemId) { head(itemId) } }
            } catch (e: UnsupportedFormatException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw sourceError(e, itemId)
            }
        }
        return PlaybackInfo(
            url = config.urlFor(itemId),
            title = detail(itemId).title,
            sourceKind = SourceKind.SMB,
        )
    }

    /** Logs in (or reuses the pooled session) and lists the root folder within [timeoutMs]. */
    override suspend fun probeReachable(timeoutMs: Long) {
        val probePool = pool
        withContext(Dispatchers.IO) {
            kotlinx.coroutines.withTimeout(timeoutMs) {
                try {
                    runInterruptible {
                        probePool.withShare(config) { share ->
                            if (config.rootPath != "/" && !share.folderExists(SmbPaths.toSmbjPath(config.rootPath))) {
                                throw SmbException(SmbFailure.NOT_FOUND, "smb probe: root folder missing")
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw sourceError(e, itemId = null)
                }
            }
        }
    }

    /**
     * The user is starting a play on this share: a login it refused a moment ago is asked again
     * once (the password may have been fixed on the server since). What follows from the same
     * play (the format check, the player's open and its retries) shares that one attempt.
     */
    fun forgetRefusedLogin() = pool.forgetAuthFailure(config)

    private suspend fun list(folderId: String): List<Item> = withContext(Dispatchers.IO) {
        val listed = try {
            runInterruptible { SmbFs.list(config, folderId, pool) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A missing root is a setup problem, not a vanished item
            throw sourceError(e, itemId = folderId.takeIf { it != rootId })
        }
        listed.mapNotNull(::item).onEach { known[it.id] = it }
    }

    private fun sourceError(e: Exception, itemId: String?): Exception {
        val mapped = SmbErrors.toSourceException(e, itemId, config.guest, SmbPaths.formatHost(config.host), config.share)
        // The configured folder itself is gone: 检查设置, not 重试
        if (itemId == null && mapped is SmbUnavailableException && mapped.failure == SmbFailure.NOT_FOUND) {
            return SmbSetupException(SmbFailure.NOT_FOUND, mapped.message ?: "not found", mapped.host, mapped.share)
        }
        return mapped
    }

    private fun item(e: SmbEntry): Item? = when {
        e.dir -> folder(e.path, e.name)
        ContainerSupport.isVideoFile(e.name, e.size) -> video(e.path, e.name, e.size)
        else -> null
    }

    private fun folder(path: String, name: String) = Item(SmbPaths.folderId(path), ItemKind.FOLDER, name)

    private fun video(path: String, name: String, bytes: Long): Item {
        val parent = SmbPaths.name(SmbPaths.parent(path))
        val size = if (bytes > 0) String.format(Locale.ROOT, "%.1f GB", bytes / 1e9) else null
        val unsupported = ContainerSupport.unsupportedFormat(name)?.let(ContainerSupport::badge)
        return Item(
            id = SmbPaths.normalize(path),
            kind = ItemKind.VIDEO,
            title = name.substringBeforeLast('.', name),
            subtitle = listOfNotNull(unsupported, parent.takeIf { it.isNotEmpty() }, size).joinToString(" · "),
            badges = listOfNotNull(unsupported),
        )
    }

    companion object {
        private const val HOME_ROW = 20
    }
}
