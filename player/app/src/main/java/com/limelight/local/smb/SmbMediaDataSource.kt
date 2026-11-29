package com.limelight.local.smb

import android.content.Context
import android.media.MediaDataSource
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * [MediaDataSource] over an SMB file, for MediaMetadataRetriever and MediaExtractor probes
 * (video size, frame rate). They read small pieces at scattered offsets, so this keeps a few
 * aligned blocks instead of one round trip per call.
 */
class SmbMediaDataSource internal constructor(private val file: RemoteFile) : MediaDataSource() {

    private val blocks = object : LinkedHashMap<Long, ByteArray>(MAX_BLOCKS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > MAX_BLOCKS
    }

    override fun getSize(): Long = file.length

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= file.length) return -1
        if (size <= 0) return 0
        var done = 0
        var pos = position
        while (done < size && pos < file.length) {
            val index = pos / BLOCK
            val block = blocks[index] ?: fetch(index).also { blocks[index] = it }
            val inBlock = (pos - index * BLOCK).toInt()
            if (inBlock >= block.size) break
            val n = minOf(size - done, block.size - inBlock)
            System.arraycopy(block, inBlock, buffer, offset + done, n)
            done += n
            pos += n
        }
        return if (done == 0) -1 else done
    }

    @Synchronized
    override fun close() {
        blocks.clear()
        file.close()
    }

    private fun fetch(index: Long): ByteArray {
        val start = index * BLOCK
        val want = minOf(BLOCK.toLong(), file.length - start).toInt()
        val r = try {
            file.readAsync(start, want).get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            throw SmbErrors.toIOException((e as? java.util.concurrent.ExecutionException)?.cause ?: e, what = "smb probe")
        }
        if (r.count <= 0) return ByteArray(0)
        return if (r.count == r.data.size) r.data else r.data.copyOf(r.count)
    }

    companion object {
        private const val BLOCK = 256 * 1024
        private const val MAX_BLOCKS = 8
        private const val TIMEOUT_MS = 10_000L

        /** Opens [url] with the credentials saved for it. Blocking; call off the main thread. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        fun open(context: Context, url: String, opener: RemoteFileOpener = SmbjFileOpener()): SmbMediaDataSource {
            val parsed = SmbPaths.parse(url) ?: throw IOException("not an smb url")
            val cfg = SmbStore.of(context).resolve(parsed)
                ?: throw SmbException(SmbFailure.AUTH_FAILED, "smb: no saved source for this share")
            return SmbMediaDataSource(opener.open(cfg, parsed.path))
        }
    }
}
