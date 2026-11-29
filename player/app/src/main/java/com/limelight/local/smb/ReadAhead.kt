package com.limelight.local.smb

import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Sequential reader over a [RemoteFile] that keeps up to [Tuning.depth] READ requests in
 * flight, so the link stays busy while the player consumes the previous chunk. A single
 * outstanding READ caps throughput at chunk/RTT; several in flight hide the round trip.
 *
 * Requests start small and double up to [Tuning.chunkSize] (slow start). Media3 often opens
 * at a position only to read a few kilobytes (container headers, cue tables, a seek probe),
 * and bytes already requested still cross the network after a close, so a full window on
 * every open would make seeks slower, not faster.
 *
 * One instance per open, read by one thread. [cancel] may come from any thread (a player
 * release, a sidecar cancel token), and [isCancelled] is asked while waiting: the reader then
 * fails within [POLL_MS] with InterruptedIOException, even when the link is dead and no answer
 * will arrive.
 */
class ReadAhead(
    private val file: RemoteFile,
    start: Long,
    /** Exclusive end offset this reader may request up to. */
    private val end: Long,
    private val tuning: Tuning,
    private val isCancelled: () -> Boolean = { false },
) {
    /**
     * Defaults measured against a Samba NAS on gigabit LAN (SmbIntegrationTest): 512 KiB x 4
     * reached about 31 MB/s sequential, against 17 MB/s with one 1 MiB READ at a time, and kept a
     * seek (open + 2 MB) near 170 ms. 1 MiB x 4 gained a few percent of throughput but, with
     * 4 MiB still in flight at every close, made each seek about 90 ms slower.
     */
    data class Tuning(
        val chunkSize: Int = 512 * 1024,
        val depth: Int = 4,
        val firstChunk: Int = 128 * 1024,
        val readTimeoutMs: Long = 15_000L,
    )

    private class Pending(val offset: Long, val size: Int, val future: Future<ReadResult>)

    private val lock = Any()
    private val queue = ArrayDeque<Pending>()
    @Volatile private var cancelled = false
    private var nextOffset = start
    private var issued = 0
    private var completed = 0
    private var buf: ByteArray = EMPTY
    private var bufPos = 0
    private var bufEnd = 0
    private var eof = false
    /** The largest READ the server has been seen to answer in full; lowered by short reads. */
    private var learnedCap = Int.MAX_VALUE

    /** Offset of the next byte [read] returns. */
    var position: Long = start
        private set

    /** Requests currently in flight (for tests). */
    val inFlight: Int get() = synchronized(lock) { queue.size }

    /** Copies up to [len] bytes. Returns -1 at the end of the range or file. */
    fun read(target: ByteArray, off: Int, len: Int): Int {
        if (cancelled) throw InterruptedIOException("smb read cancelled")
        if (len == 0) return 0
        if (bufPos >= bufEnd) {
            if (eof || position >= end) return -1
            if (!fill()) return -1
        }
        val n = minOf(len, bufEnd - bufPos)
        System.arraycopy(buf, bufPos, target, off, n)
        bufPos += n
        position += n
        return n
    }

    /** Stops this reader for good. Any thread. */
    fun cancel() {
        cancelled = true
        drop()
    }

    /** Abandons the requests in flight; their answers are discarded when they arrive. */
    private fun drop() {
        synchronized(lock) {
            while (true) {
                val p = queue.pollFirst() ?: break
                p.future.cancel(true)
            }
        }
    }

    private fun fill(): Boolean {
        topUp()
        val p = synchronized(lock) { queue.pollFirst() } ?: return false.also { eof = true }
        val r = await(p)
        completed++
        if (r.count <= 0) {
            eof = true
            drop()
            return false
        }
        val n = minOf(r.count, p.size)
        if (n < p.size) {
            // The server granted less than asked (a READ is capped at 64 KiB without multi-credit,
            // and at MaxReadSize with it). Ask again for just the rest, ahead of the requests
            // already in flight: those still start at the right offsets, so none is wasted.
            learnedCap = minOf(learnedCap, maxOf(MIN_LEARNED_CAP, n))
            val restOffset = p.offset + n
            val restSize = p.size - n
            synchronized(lock) {
                if (!cancelled) queue.addFirst(Pending(restOffset, restSize, file.readAsync(restOffset, restSize)))
            }
        }
        buf = r.data
        bufPos = 0
        bufEnd = n
        topUp()
        return true
    }

    private fun topUp() {
        val allowed = minOf(tuning.depth, 1 + completed).coerceAtLeast(1)
        val chunkCap = minOf(tuning.chunkSize, file.maxReadSize, learnedCap).coerceAtLeast(1)
        synchronized(lock) {
            while (!cancelled && queue.size < allowed && nextOffset < end) {
                val ramp = tuning.firstChunk.toLong() shl minOf(issued, 20)
                val size = minOf(chunkCap.toLong(), ramp, end - nextOffset).toInt()
                queue.addLast(Pending(nextOffset, size, file.readAsync(nextOffset, size)))
                nextOffset += size
                issued++
            }
        }
    }

    private fun await(p: Pending): ReadResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(tuning.readTimeoutMs)
        try {
            while (true) {
                if (cancelled || isCancelled()) {
                    p.future.cancel(true)
                    cancel()
                    throw InterruptedIOException("smb read cancelled")
                }
                val left = deadline - System.nanoTime()
                if (left <= 0) throw TimeoutException()
                try {
                    // Short waits, so a cancel from another thread is seen on a dead link too
                    return p.future.get(minOf(left, POLL_NANOS), TimeUnit.NANOSECONDS)
                } catch (e: TimeoutException) {
                    if (p.future.isCancelled) throw java.util.concurrent.CancellationException()
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            p.future.cancel(true)
            cancel()
            throw InterruptedIOException("smb read interrupted")
        } catch (e: TimeoutException) {
            p.future.cancel(true)
            drop()
            throw SmbException(SmbFailure.TIMEOUT, "smb read timed out after ${tuning.readTimeoutMs} ms", e)
        } catch (e: ExecutionException) {
            drop()
            throw SmbErrors.toIOException(e.cause ?: e, what = "smb read")
        } catch (e: java.util.concurrent.CancellationException) {
            throw InterruptedIOException("smb read cancelled")
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            drop()
            throw SmbErrors.toIOException(e, what = "smb read")
        } catch (e: RuntimeException) {
            drop()
            throw SmbErrors.toIOException(e, what = "smb read")
        }
    }

    companion object {
        /** How often a waiting reader looks for a cancel from another thread. */
        const val POLL_MS = 100L
        private val POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(POLL_MS)
        private val EMPTY = ByteArray(0)
        /** A short read never shrinks later requests below this (a READ every server grants). */
        private const val MIN_LEARNED_CAP = 64 * 1024
    }
}
