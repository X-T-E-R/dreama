package com.limelight.local.library

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * TMDB / sidecar metadata artwork kinds and their exact spec dimensions (`docs/specs/09-infuse-home.md`):
 * - Poster: `w342` (prefetched during library scan)
 * - Backdrop: `w1280` (loaded on demand)
 * - Profile: `w185` (loaded on demand)
 * - Episode still: `w300` (loaded on demand)
 */
enum class MetaArtKind(val tmdbSize: String, val maxPx: Int) {
    POSTER("w342", 513),
    BACKDROP("w1280", 1280),
    PROFILE("w185", 278),
    STILL("w300", 300),
}

/**
 * Disk LRU cache for metadata artwork stored under `cacheDir/meta-art/` (`09-infuse-home.md`):
 * - Max budget: 400 MB; when exceeded, evicts least-recently-used files down to 300 MB.
 * - Checked on startup and at the end of every library scan.
 * - Stable cache keys:
 *   - TMDB relative path (`/abc.jpg`): `"tmdb:<size>:<path>"` (changing image proxy URL does NOT invalidate cache!)
 *   - Sidecar locator (`sidecar://...`): `"sidecar:<sourceId>:<path>:<etag|mtime>:<size>"`
 */
object MetaArtCache {
    const val DIR_NAME = "meta-art"
    const val MAX_BYTES: Long = 400L * 1024 * 1024 // 400 MB
    const val TARGET_BYTES: Long = 300L * 1024 * 1024 // 300 MB
    private const val TOUCH_THROTTLE_MS = 60_000L
    private val tmpSeq = AtomicLong(0L)

    fun cacheDir(context: Context): File = File(context.cacheDir, DIR_NAME).apply { mkdirs() }

    /**
     * Computes a deterministic, host-independent cache key for [locator] + [kind], or `null` if
     * [locator] is blank/unsupported.
     */
    fun cacheKey(locator: String?, kind: MetaArtKind): String? {
        val clean = locator?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (clean.startsWith("/")) {
            return "tmdb:${kind.tmdbSize}:$clean"
        }
        val sidecar = SidecarArtLocator.decode(clean)
        if (sidecar != null) {
            return "sidecar:${sidecar.cacheKey()}:${kind.tmdbSize}"
        }
        val pluginMeta = PluginMetaArtLocator.decode(clean)
        if (pluginMeta != null) {
            return "plugin-meta:${pluginMeta.pluginId}:${kind.tmdbSize}:${pluginMeta.url}"
        }
        return "url:${kind.tmdbSize}:$clean"
    }

    /** Resolves a TMDB relative path (e.g. `/abc.jpg`) against [imageBaseUrl] and [kind]. */
    fun buildTmdbImageUrl(imageBaseUrl: String, tmdbPath: String, kind: MetaArtKind): String {
        val base = imageBaseUrl.trimEnd('/')
        val cleanPath = if (tmdbPath.startsWith("/")) tmdbPath else "/$tmdbPath"
        return "$base/t/p/${kind.tmdbSize}$cleanPath"
    }

    fun isTmdbRelativePath(locator: String?): Boolean =
        locator != null && locator.startsWith("/") && !locator.startsWith("//")

    fun fileForKey(dir: File, key: String): File = File(dir, "${sha1Hex(key)}.img")

    fun getFileIfPresent(dir: File, key: String, nowMs: Long = System.currentTimeMillis()): File? {
        val f = fileForKey(dir, key)
        if (!f.isFile || f.length() <= 0L) return null
        if (nowMs - f.lastModified() >= TOUCH_THROTTLE_MS) {
            runCatching { f.setLastModified(nowMs) }
        }
        return f
    }

    /** Atomically writes raw image bytes into [dir] for [key]. */
    fun putBytes(dir: File, key: String, bytes: ByteArray, nowMs: Long = System.currentTimeMillis()): File? {
        if (bytes.isEmpty()) return null
        dir.mkdirs()
        val target = fileForKey(dir, key)
        val tmp = File(dir, "${target.name}.${tmpSeq.incrementAndGet()}.tmp")
        return try {
            tmp.writeBytes(bytes)
            runCatching { tmp.setLastModified(nowMs) }
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            runCatching { target.setLastModified(nowMs) }
            target
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    fun totalSizeBytes(dir: File): Long {
        val files = dir.listFiles() ?: return 0L
        var total = 0L
        for (f in files) {
            if (f.isFile) total += f.length()
        }
        return total
    }

    /**
     * Enforces the LRU cache budget: if total size in [dir] exceeds [maxBytes], deletes the
     * oldest-modified files until total size is `<= targetBytes`. Returns the number of deleted files.
     */
    fun trimToBudget(
        dir: File,
        maxBytes: Long = MAX_BYTES,
        targetBytes: Long = TARGET_BYTES,
    ): Int {
        if (!dir.isDirectory) return 0
        val entries = dir.listFiles()?.filter { it.isFile } ?: return 0
        var total = 0L
        var deleted = 0
        val cachedFiles = ArrayList<File>(entries.size)
        for (f in entries) {
            if (f.name.endsWith(".tmp")) {
                if (f.delete()) deleted++
                continue
            }
            total += f.length()
            cachedFiles += f
        }
        if (total <= maxBytes) return deleted
        cachedFiles.sortBy { it.lastModified() }
        for (f in cachedFiles) {
            if (total <= targetBytes) break
            val len = f.length()
            if (f.delete()) {
                total -= len
                deleted++
            }
        }
        return deleted
    }

    fun trimDefault(context: Context): Int = trimToBudget(cacheDir(context))

    private fun sha1Hex(input: String): String =
        MessageDigest.getInstance("SHA-1")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
