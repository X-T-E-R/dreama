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

    /**
     * The whole block, or up to the true end of the file. A server may answer with fewer bytes
     * than asked (a READ is capped at its MaxReadSize, 64 KiB without multi-credit), so this
     * keeps reading the rest; a short block cached as if it were whole would make every read
     * past its end look like EOF.
     */
    private fun fetch(index: Long): ByteArray {
        val start = index * BLOCK
        val want = minOf(BLOCK.toLong(), file.length - start).toInt()
        val out = ByteArray(want)
        var got = 0
        while (got < want) {
            val r = try {
                file.readAsync(start + got, want - got).get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("smb probe interrupted")
            } catch (e: Exception) {
                throw SmbErrors.toIOException((e as? java.util.concurrent.ExecutionException)?.cause ?: e, what = "smb probe")
            }
            if (r.count <= 0) break // the file really ends here (it shrank since it was opened)
            val n = minOf(r.count, want - got)
            System.arraycopy(r.data, 0, out, got, n)
            got += n
        }
        return if (got == want) out else out.copyOf(got)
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
