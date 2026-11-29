package com.limelight.local.library

import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.WebDav
import com.limelight.local.media.SourceKind
import com.limelight.local.smb.SmbEntry
import com.limelight.local.smb.SmbFs
import com.limelight.local.smb.SmbPaths
import com.limelight.local.smb.SmbServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Collections

/**
 * Library traversal over an SMB share. One directory listing per folder; size and mtime come
 * from that listing, so there is no per-file stat. Folder paths and item ids are share paths
 * (see [SmbPaths]); the root is the source's configured subfolder.
 *
 * [cancelInFlight] interrupts blocked listings so a starting playback gets the link at once;
 * the scanner then re-queues the folder instead of counting it as failed.
 */
class SmbLibraryDriver(
    private val config: SmbServerConfig,
    private val lister: (SmbServerConfig, String) -> List<SmbEntry> = { cfg, path -> SmbFs.list(cfg, path) },
    private val reader: (SmbServerConfig, String, Int) -> ByteArray? = { cfg, path, max -> SmbFs.readBytes(cfg, path, max) },
) : LibrarySourceDriver {

    override val sourceId: String = config.id
    override val sourceKind: SourceKind = SourceKind.SMB

    private val inFlight: MutableSet<Thread> = Collections.synchronizedSet(HashSet())

    override fun rootFolder(): DiscoveredFolder {
        val root = SmbPaths.normalize(config.rootPath)
        return DiscoveredFolder(folderPath = root, transportPath = root, name = SmbPaths.name(root), depth = 0)
    }

    override suspend fun listFolder(folder: DiscoveredFolder): FolderListing {
        val entries = blocking { lister(config, folder.transportPath) }
        val subfolders = ArrayList<DiscoveredFolder>()
        val videos = ArrayList<DiscoveredVideo>()
        val sidecars = ArrayList<SidecarEntry>()
        for (e in entries) {
            when {
                e.dir -> subfolders += DiscoveredFolder(
                    folderPath = SmbPaths.normalize(e.path),
                    transportPath = SmbPaths.normalize(e.path),
                    name = e.name,
                    depth = folder.depth + 1,
                )
                WebDav.isVideo(e.name, e.size) -> videos += DiscoveredVideo(
                    itemId = SmbPaths.normalize(e.path),
                    fileName = e.name,
                    sizeBytes = e.size,
                    modifiedAt = e.modifiedAt,
                )
                WebDav.isNfo(e.name) || WebDav.isSidecarImage(e.name) -> sidecars += SidecarEntry(
                    name = e.name,
                    path = SmbPaths.normalize(e.path),
                    sizeBytes = e.size,
                    modifiedAt = e.modifiedAt,
                )
            }
        }
        return FolderListing(folder.folderPath, subfolders, videos, sidecars)
    }

    override suspend fun readSidecarBytes(path: String, maxBytes: Int): ByteArray? = try {
        blocking { reader(config, path, maxBytes) }
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: IOException) {
        val safe = DiagnosticLogSanitizer.sanitizeMessageHead(e.message)
        LimeLog.warning("depth3d: smb sidecar read failed ($sourceId): ${e.javaClass.simpleName}: $safe")
        null
    }

    override fun cancelInFlight() {
        synchronized(inFlight) { inFlight.forEach { it.interrupt() } }
    }

    private suspend fun <T> blocking(block: () -> T): T = withContext(Dispatchers.IO) {
        runInterruptible {
            val me = Thread.currentThread()
            inFlight.add(me)
            try {
                block()
            } finally {
                inFlight.remove(me)
                // cancelInFlight may have interrupted this pooled IO thread; never hand it back
                // interrupted, or the next task on it fails its first blocking call
                Thread.interrupted()
            }
        }
    }
}
