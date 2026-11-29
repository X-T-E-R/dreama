package com.limelight.local.smb

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.Locale

/** One directory entry, straight from the listing (no extra stat round trip). */
data class SmbEntry(
    val name: String,
    /** Share path, decoded; folders without a trailing slash. */
    val path: String,
    val dir: Boolean,
    val size: Long,
    /** Last write time, epoch millis. */
    val modifiedAt: Long,
)

/**
 * Directory listing, small-file reads and sequential streams on a share, all through the
 * shared session pool. Every call is blocking and throws [SmbException] (or an
 * InterruptedIOException when the thread was interrupted).
 */
object SmbFs {

    private const val FILE_ATTRIBUTE_DIRECTORY = 0x10L

    /**
     * One QUERY_DIRECTORY pass over [path]. Size and mtime come from the listing itself, so a
     * library scan costs one round trip sequence per folder, not one per file.
     */
    fun list(cfg: SmbServerConfig, path: String, pool: SmbClientPool = SmbClientPool.shared): List<SmbEntry> {
        val dir = SmbPaths.normalize(path)
        val raw = pool.withShare(cfg) { share -> share.list(SmbPaths.toSmbjPath(dir)) }
        val out = ArrayList<SmbEntry>(raw.size)
        for (info in raw) {
            val name = info.fileName ?: continue
            if (!isListable(name)) continue
            out += SmbEntry(
                name = name,
                path = SmbPaths.join(dir, name),
                dir = (info.fileAttributes and FILE_ATTRIBUTE_DIRECTORY) != 0L,
                size = info.endOfFile.coerceAtLeast(0L),
                modifiedAt = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L).coerceAtLeast(0L),
            )
        }
        return sorted(out)
    }

    /** Dot entries, macOS AppleDouble `._x.mkv` shadows and Office lock files are never media. */
    fun isListable(name: String): Boolean =
        name != "." && name != ".." && !name.startsWith("._") && !name.startsWith("~$") &&
            !name.equals(".DS_Store", ignoreCase = true) && !name.equals("Thumbs.db", ignoreCase = true)

    fun sorted(entries: List<SmbEntry>): List<SmbEntry> =
        entries.sortedWith(compareBy<SmbEntry> { !it.dir }.thenBy { it.name.lowercase(Locale.ROOT) })

    /**
     * Reads a small file whole (NFO, sidecar art). Like [com.limelight.local.WebDav.readBytes],
     * a file larger than [maxBytes] is skipped (null) rather than truncated.
     */
    fun readBytes(
        cfg: SmbServerConfig,
        path: String,
        maxBytes: Int,
        opener: RemoteFileOpener = SmbjFileOpener(),
    ): ByteArray? {
        if (maxBytes <= 0) return null
        val file = opener.open(cfg, path)
        if (file.length > maxBytes) {
            file.close()
            return null
        }
        streamOf(file) { false }.use { input ->
            val out = java.io.ByteArrayOutputStream(file.length.toInt().coerceIn(16, maxBytes))
            val buf = ByteArray(64 * 1024)
            while (out.size() < maxBytes) {
                val n = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    /**
     * A sequential stream with read-ahead, for subtitles, danmaku XML and sidecar art.
     * [isCancelled] is polled between chunks; interrupting the reading thread also works.
     */
    fun openStream(
        cfg: SmbServerConfig,
        path: String,
        opener: RemoteFileOpener = SmbjFileOpener(),
        isCancelled: () -> Boolean = { false },
    ): InputStream {
        return streamOf(opener.open(cfg, path), isCancelled)
    }

    private fun streamOf(file: RemoteFile, isCancelled: () -> Boolean): InputStream = try {
        RemoteFileInputStream(file, isCancelled)
    } catch (t: Throwable) {
        file.close()
        throw t
    }

    /** Parses [url] and opens it with the credentials saved for it. */
    fun openStream(store: SmbStore, url: String, isCancelled: () -> Boolean = { false }): InputStream {
        val parsed = SmbPaths.parse(url) ?: throw IOException("not an smb url")
        val cfg = store.resolve(parsed) ?: throw SmbException(SmbFailure.AUTH_FAILED, "smb: no saved source for this share")
        return openStream(cfg, parsed.path, isCancelled = isCancelled)
    }

    internal class RemoteFileInputStream(
        private val file: RemoteFile,
        private val isCancelled: () -> Boolean,
    ) : InputStream() {
        private val ahead = ReadAhead(file, 0L, file.length, ReadAhead.Tuning(chunkSize = 512 * 1024, depth = 2, firstChunk = 64 * 1024))

        // close() may come from a cancel token on another thread while a read waits
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed.get()) throw InterruptedIOException("smb stream closed")
            if (isCancelled()) throw InterruptedIOException("smb stream cancelled")
            return ahead.read(b, off, len)
        }

        override fun available(): Int = 0

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            ahead.cancel()
            file.close()
        }
    }
}

/** Connection checks for the add-source form. */
object SmbConnector {

    /**
     * Checks host, login, share and subfolder, in that order, so the error names the first
     * thing that is wrong. Throws [SmbException] with a specific [SmbFailure].
     */
    fun validate(cfg: SmbServerConfig, pool: SmbClientPool = SmbClientPool.shared) {
        // A fresh login: a changed password must not be masked by a pooled session
        pool.evict(cfg)
        try {
            pool.withShare(cfg) { share -> share.list(SmbPaths.toSmbjPath(cfg.rootPath)) }
        } catch (e: SmbException) {
            throw refineNegotiationFailure(cfg, e)
        }
    }

    /**
     * Logs in and lists the browsable disk shares. Returns null when login worked but the
     * server refused enumeration (the user types the share name then).
     */
    fun listShares(cfg: SmbServerConfig, pool: SmbClientPool = SmbClientPool.shared): List<SmbShareEnum.ShareInfo>? {
        return try {
            SmbShareEnum.list(cfg, pool).filter(SmbShareEnum::isBrowsableDisk).sortedBy { it.name.lowercase(Locale.ROOT) }
        } catch (e: SmbException) {
            when (e.failure) {
                SmbFailure.HOST_UNREACHABLE, SmbFailure.AUTH_FAILED, SmbFailure.GUEST_REJECTED,
                SmbFailure.TIMEOUT, SmbFailure.CANCELLED -> throw e
                SmbFailure.CONNECTION_LOST -> throw refineNegotiationFailure(cfg, e)
                else -> null
            }
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            // RPC-level refusal (bind nak, fault, WERR_ACCESS_DENIED)
            null
        }
    }

    /**
     * An SMB1-only server drops an SMB2 NEGOTIATE without an answer. When the first attempt
     * failed that way, a second connection offers SMB2 inside an SMB1 NEGOTIATE; a server that
     * answers in SMB1 can only speak SMB1.
     */
    private fun refineNegotiationFailure(cfg: SmbServerConfig, e: SmbException): SmbException {
        if (e.failure != SmbFailure.CONNECTION_LOST && e.failure != SmbFailure.PROTOCOL) return e
        val probe = SmbClientPool(multiProtocolNegotiate = true, connectTimeoutMs = 3_000, requestTimeoutMs = 5_000)
        return try {
            probe.openBareSession(cfg).close()
            e
        } catch (second: SmbException) {
            if (second.failure == SmbFailure.SMB1_ONLY) SmbException(SmbFailure.SMB1_ONLY, "smb: server speaks only SMB1", second) else e
        } catch (other: IOException) {
            e
        }
    }
}
