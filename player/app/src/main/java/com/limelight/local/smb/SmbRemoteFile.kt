package com.limelight.local.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2FileId
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.messages.SMB2Close
import com.hierynomus.mssmb2.messages.SMB2CreateRequest
import com.hierynomus.mssmb2.messages.SMB2CreateResponse
import com.hierynomus.mssmb2.messages.SMB2ReadRequest
import com.hierynomus.mssmb2.messages.SMB2ReadResponse
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.common.SmbPath
import java.io.Closeable
import java.io.InterruptedIOException
import java.util.EnumSet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** One answer to a positional read: [count] bytes of [data], or `count == -1` at end of file. */
class ReadResult(val data: ByteArray, val count: Int) {
    companion object {
        val EOF = ReadResult(ByteArray(0), -1)
    }
}

/**
 * A read-only open file on a remote share. The seam between the Media3 data source and smbj,
 * so the data source contract is tested against a fake.
 *
 * [readAsync] must be safe to call several times before earlier reads complete (that is how
 * read-ahead is pipelined) and the returned futures must fail, not hang, once [close] ran or
 * the connection dropped.
 */
interface RemoteFile : Closeable {
    /** File size in bytes, known at open. */
    val length: Long

    /** Largest single read the server accepts. */
    val maxReadSize: Int

    fun readAsync(offset: Long, length: Int): Future<ReadResult>

    /** Releases the handle without waiting for the server. Idempotent. */
    override fun close()

    /** Called when a read proved the connection dead, so the next open reconnects. */
    fun invalidate() {}
}

/** Opens [RemoteFile]s for share paths. */
fun interface RemoteFileOpener {
    /** Blocking. Throws [SmbException] (or InterruptedIOException when cancelled). */
    fun open(cfg: SmbServerConfig, path: String): RemoteFile
}

/** The real opener: a pooled session, a read-only CREATE, and pipelined SMB2 READs. */
class SmbjFileOpener(private val pool: SmbClientPool = SmbClientPool.shared) : RemoteFileOpener {

    override fun open(cfg: SmbServerConfig, path: String): RemoteFile {
        var attempt = 0
        while (true) {
            val lease = pool.acquire(cfg)
            // Whether this thread still owns the lease (not handed to LateCreates)
            var leaseHeld = true
            try {
                // The CREATE is sent and waited for here rather than through smbj's openFile, whose
                // wait gives up on an interrupt and drops the answer, handle and all
                val sent: Future<SMB2CreateResponse> = lease.session.send(createRequest(lease, path))
                val created = try {
                    MappedFuture(sent) { it }.get(pool.requestTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    if (e is InterruptedException || e is TimeoutException) {
                        LateCreates.closeWhenAnswered(sent, lease, pool.requestTimeoutMs)
                        leaseHeld = false
                    }
                    throw e
                }
                if (created.header.statusCode != STATUS_SUCCESS) throw SMBApiException(created.header, "CREATE failed")
                val fileId = created.fileId
                val length = try {
                    lease.share.getFileInformation(fileId, FileStandardInformation::class.java).endOfFile
                } catch (t: Throwable) {
                    sendClose(lease, fileId)
                    throw t
                }
                return SmbjRemoteFile(lease, fileId, length)
            } catch (t: Throwable) {
                // An interrupt reaches here in many shapes (smbj's credit wait throws a bare
                // "Got interrupted" runtime exception, without a cause): the flag decides
                val interrupted = Thread.currentThread().isInterrupted
                val failure = if (interrupted) SmbFailure.CANCELLED else SmbErrors.classify(t, cfg.guest)
                if (failure.reconnectable || failure == SmbFailure.TIMEOUT) lease.invalidate()
                if (leaseHeld) lease.close()
                if (attempt == 0 && failure.reconnectable) {
                    attempt++
                    continue
                }
                if (t is Error) throw t
                if (interrupted) throw (t as? InterruptedIOException ?: InterruptedIOException("smb open interrupted").also { it.initCause(t) })
                throw SmbErrors.toIOException(t, cfg.guest, "smb open")
            }
        }
    }

    /** A read-only open that never locks others out (the NAS may be writing or seeding the file). */
    private fun createRequest(lease: SmbClientPool.Lease, path: String) = SMB2CreateRequest(
        lease.entry.dialect,
        lease.session.sessionId,
        lease.share.treeConnect.treeId,
        null, // smbj's own default, as its openFile sends
        EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.SYNCHRONIZE),
        null,
        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
        SMB2CreateDisposition.FILE_OPEN,
        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        SmbPath(lease.share.getSmbPath(), SmbPaths.toSmbjPath(path)), // the field of that name is protected
    )

    private companion object {
        const val STATUS_SUCCESS = 0L
    }
}

/**
 * Opens whose caller stopped waiting while the CREATE was on the wire: Media3 interrupts its
 * loading thread on every seek during a load and on release, and a slow server may run past
 * the request timeout. The server opens the file all the same, and the handle in its late
 * answer would stay open for as long as the pooled session lives (a seek-heavy session leaks
 * one per seek). The caller returns at once; the answer is waited for here, off its thread,
 * and its handle closed. The lease goes with it, so the session is neither reaped nor logged
 * off under the late answer.
 */
private object LateCreates {
    private val executor = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread(r, "dreama-smb-late-close").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    fun closeWhenAnswered(sent: Future<SMB2CreateResponse>, lease: SmbClientPool.Lease, waitMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        executor.execute {
            try {
                // An answer that never comes (the host went away) is given up at the deadline;
                // the session's end then releases whatever the server holds
                val left = (deadline - System.nanoTime()).coerceAtLeast(0)
                val created = runCatching { MappedFuture(sent) { it }.get(left, TimeUnit.NANOSECONDS) }.getOrNull()
                if (created != null && created.header.statusCode == 0L) sendClose(lease, created.fileId)
            } finally {
                lease.close()
            }
        }
    }
}

private class SmbjRemoteFile(
    private val lease: SmbClientPool.Lease,
    private val fileId: SMB2FileId,
    override val length: Long,
) : RemoteFile {

    private val closed = AtomicBoolean(false)
    private val entry = lease.entry
    private val sessionId = lease.session.sessionId
    private val treeId = lease.share.treeConnect.treeId

    override val maxReadSize: Int = entry.maxReadSize

    override fun readAsync(offset: Long, length: Int): Future<ReadResult> {
        if (closed.get()) throw SmbException(SmbFailure.CONNECTION_LOST, "smb read after close")
        val req = SMB2ReadRequest(entry.dialect, fileId, sessionId, treeId, offset, length.coerceAtMost(maxReadSize))
        val sent: Future<SMB2ReadResponse> = try {
            lease.session.send(req)
        } catch (t: Throwable) {
            throw SmbErrors.toIOException(t, what = "smb read")
        }
        return MappedFuture(sent) { resp ->
            val status = resp.header.statusCode
            when (status) {
                STATUS_SUCCESS -> ReadResult(resp.data, resp.dataLength.coerceAtMost(resp.data.size))
                STATUS_END_OF_FILE -> ReadResult.EOF
                else -> throw SMBApiException(resp.header, "READ failed")
            }
        }
    }

    override fun invalidate() = lease.invalidate()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sendClose(lease, fileId)
        lease.close()
    }

    companion object {
        private const val STATUS_SUCCESS = 0L
        private const val STATUS_END_OF_FILE = 0xC0000011L
    }
}

/**
 * Lets go of a handle without waiting for the answer: a player release must not wait a round
 * trip, or a timeout on a dead link. smbj takes a credit for every request it sends with a wait
 * that gives up at once on an interrupted thread, and Media3 interrupts its loading thread to
 * cancel a load (every seek during a read, and the release) before closing the data source on
 * it; the flag is held off while the CLOSE goes out, or the handle would stay open on the
 * server for as long as the pooled session lives.
 */
private fun sendClose(lease: SmbClientPool.Lease, fileId: SMB2FileId) {
    if (!lease.entry.connection.isConnected) return
    val interrupted = Thread.interrupted()
    try {
        runCatching {
            lease.session.send<SMB2Close>(
                SMB2Close(lease.entry.dialect, lease.session.sessionId, lease.share.treeConnect.treeId, fileId),
            )
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/**
 * Maps a future's value lazily on the consuming thread; cancellation passes through.
 *
 * smbj's futures break the [Future] contract: a timed `get` that runs out throws an
 * [ExecutionException] around an `SMBRuntimeException` around the [TimeoutException], and an
 * interrupt arrives wrapped the same way. Both are unwrapped here, so a short poll (see
 * [ReadAhead]) reads as "not yet" instead of as a failed read.
 */
internal class MappedFuture<S, T>(private val src: Future<S>, private val map: (S) -> T) : Future<T> {
    override fun cancel(mayInterruptIfRunning: Boolean): Boolean = src.cancel(mayInterruptIfRunning)
    override fun isCancelled(): Boolean = src.isCancelled
    override fun isDone(): Boolean = src.isDone
    override fun get(): T = map(unwrapped { src.get() })
    override fun get(timeout: Long, unit: TimeUnit): T = map(unwrapped { src.get(timeout, unit) })

    private inline fun <R> unwrapped(block: () -> R): R = try {
        block()
    } catch (e: ExecutionException) {
        throw unwrap(e)
    } catch (e: RuntimeException) {
        throw unwrap(e)
    }

    private fun unwrap(e: Exception): Exception {
        var t: Throwable? = e.cause
        var depth = 0
        // Only smbj's own wrappers are looked through; a real failure keeps its wrapper
        while (t != null && depth++ < 4) {
            when (t) {
                is TimeoutException -> return t
                is InterruptedException -> {
                    Thread.currentThread().interrupt()
                    return t
                }
                is SMBRuntimeException, is ExecutionException -> t = t.cause
                else -> return e
            }
        }
        return e
    }
}
