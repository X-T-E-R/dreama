package com.limelight.local.smb

import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ReadAheadTest {

    private val tuning = ReadAhead.Tuning(chunkSize = 64 * 1024, depth = 4, firstChunk = 8 * 1024, readTimeoutMs = 5_000)

    private fun drain(ahead: ReadAhead, step: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(step)
        while (true) {
            val n = ahead.read(buf, 0, buf.size)
            if (n < 0) break
            assertTrue("read never returns 0 for a non-empty request", n > 0)
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun readsTheWholeFileInOrderWhateverTheCallerBufferSize() {
        val content = fakeContent(1_000_003)
        for (step in listOf(1, 1000, 4096, 65_536, 300_000)) {
            val f = FakeRemoteFile(content)
            val ahead = ReadAhead(f, 0, f.length, tuning)
            assertArrayEquals("step $step", content, drain(ahead, step))
            assertEquals(-1, ahead.read(ByteArray(10), 0, 10))
            assertEquals(f.length, ahead.position)
        }
    }

    @Test
    fun slowStartDoublesUpToTheChunkAndKeepsDepthInFlight() {
        val content = fakeContent(2_000_000)
        val f = FakeRemoteFile(content)
        f.latencyMs = 5
        val ahead = ReadAhead(f, 0, f.length, tuning)
        assertArrayEquals(content, drain(ahead, 32 * 1024))
        val sizes = f.requests.map { it.second }
        assertEquals(listOf(8 * 1024, 16 * 1024, 32 * 1024, 64 * 1024, 64 * 1024), sizes.take(5))
        assertTrue("never more than the chunk size", sizes.all { it <= 64 * 1024 })
        assertTrue("never more than depth in flight", f.maxInFlight.get() <= tuning.depth)
        assertTrue("pipelined: more than one read in flight", f.maxInFlight.get() > 1)
        // Requests tile the file without gaps or overlaps
        var expected = 0L
        for ((off, len) in f.requests) {
            assertEquals(expected, off)
            expected += len
        }
        assertEquals(f.length, expected)
    }

    @Test
    fun chunkIsCappedByTheServerMaxReadSize() {
        val f = FakeRemoteFile(fakeContent(500_000), maxReadSize = 20_000)
        drain(ReadAhead(f, 0, f.length, tuning), 50_000)
        assertTrue(f.requests.all { it.second <= 20_000 })
    }

    @Test
    fun aBoundedRangeNeverRequestsPastItsEnd() {
        val content = fakeContent(300_000)
        val f = FakeRemoteFile(content)
        val ahead = ReadAhead(f, 100_000, 150_001, tuning)
        assertArrayEquals(content.copyOfRange(100_000, 150_001), drain(ahead, 7_000))
        assertTrue(f.requests.all { (off, len) -> off >= 100_000 && off + len <= 150_001 })
    }

    @Test
    fun aShortReadMidFileRealignsTheQueuedRequests() {
        val content = fakeContent(400_000)
        val f = FakeRemoteFile(content)
        f.shortAtOffset = 8 * 1024 + 16 * 1024 // the third request
        f.shortCount = 1_000
        f.latencyMs = 2
        assertArrayEquals(content, drain(ReadAhead(f, 0, f.length, tuning), 10_000))
    }

    @Test
    fun creditLimitedReadsAskOnlyForWhatIsMissing() {
        // smbj sends at most one credit's 64 KiB per READ without multi-credit, however much
        // the reader asks for: 16 MiB is then 256 READs, none of them for bytes already here
        val content = fakeContent(16 * 1024 * 1024)
        val f = FakeRemoteFile(content, maxReadSize = 8 * 1024 * 1024).apply { perReadCap = 64 * 1024 }
        val ahead = ReadAhead(f, 0, f.length, ReadAhead.Tuning())
        assertArrayEquals(content, drain(ahead, 256 * 1024))
        val reads = f.requests.size
        assertTrue("$reads READs", reads in 256..260)
        assertEquals("no range asked twice", reads, f.requests.map { it.first }.toSet().size)
        val asked = f.requests.sumOf { it.second.toLong() }
        assertTrue("asked for $asked bytes", asked <= content.size + 256 * 1024)
        // What came back tiles the file: every READ starts where the bytes before it ended
        val starts = f.requests.map { it.first }.sorted()
        assertEquals((0 until 256).map { it * 64L * 1024 }, starts.take(256))
        assertTrue("still pipelined", f.maxInFlight.get() > 1)
        // Later requests were sized to what the server grants
        assertTrue(f.requests.drop(20).all { it.second <= 64 * 1024 })
    }

    @Test
    fun aShortReadKeepsTheRequestsAlreadyInFlight() {
        val content = fakeContent(400_000)
        val f = FakeRemoteFile(content)
        f.shortAtOffset = 8 * 1024 // the second request comes back with 1_000 of its 16 KiB
        f.shortCount = 1_000
        f.latencyMs = 2
        assertArrayEquals(content, drain(ReadAhead(f, 0, f.length, tuning), 10_000))
        // The rest of it is asked for once; nothing already requested is asked again
        assertTrue(f.requests.contains(8 * 1024L + 1_000 to 16 * 1024 - 1_000))
        assertEquals(f.requests.size, f.requests.map { it.first }.toSet().size)
    }

    @Test
    fun endOfFileFromTheServerEndsTheStreamEarly() {
        // The server says EOF before the length known at open (file truncated meanwhile)
        val content = fakeContent(50_000)
        val f = FakeRemoteFile(content)
        val ahead = ReadAhead(f, 0, 80_000, tuning)
        assertArrayEquals(content, drain(ahead, 10_000))
    }

    @Test
    fun aDeadLinkTimesOutWithTimeoutFailure() {
        val f = FakeRemoteFile(fakeContent(100_000))
        f.hang = true
        val ahead = ReadAhead(f, 0, f.length, tuning.copy(readTimeoutMs = 400))
        val t0 = System.nanoTime()
        try {
            ahead.read(ByteArray(100), 0, 100)
            fail("expected a timeout")
        } catch (e: SmbException) {
            assertEquals(SmbFailure.TIMEOUT, e.failure)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("timed out after ${ms}ms", ms in 350..3_000)
        assertTrue("queued reads were dropped", f.hanging.all { it.isCancelled })
    }

    @Test
    fun cancelFromAnotherThreadUnblocksAReaderOnADeadLink() {
        val f = FakeRemoteFile(fakeContent(100_000))
        f.hang = true
        val ahead = ReadAhead(f, 0, f.length, tuning.copy(readTimeoutMs = 60_000))
        val err = AtomicReference<Throwable?>()
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val reader = Thread {
            started.countDown()
            try {
                ahead.read(ByteArray(100), 0, 100)
            } catch (t: Throwable) {
                err.set(t)
            }
            done.countDown()
        }
        reader.start()
        started.await()
        Thread.sleep(150)
        val t0 = System.nanoTime()
        ahead.cancel()
        assertTrue("reader must give up promptly", done.await(ReadAhead.POLL_MS * 10, TimeUnit.MILLISECONDS))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("unblocked in ${ms}ms", ms <= ReadAhead.POLL_MS * 5)
        assertTrue(err.get() is InterruptedIOException)
        // And a read after cancel fails at once
        try {
            ahead.read(ByteArray(1), 0, 1)
            fail()
        } catch (e: InterruptedIOException) {
            // expected
        }
    }

    @Test
    fun interruptingTheReaderIsACancellation() {
        val f = FakeRemoteFile(fakeContent(100_000))
        f.hang = true
        val ahead = ReadAhead(f, 0, f.length, tuning.copy(readTimeoutMs = 60_000))
        val err = AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                ahead.read(ByteArray(100), 0, 100)
            } catch (t: Throwable) {
                err.set(t)
            }
        }
        reader.start()
        Thread.sleep(150)
        reader.interrupt()
        reader.join(2_000)
        assertTrue(!reader.isAlive)
        assertTrue(err.get() is InterruptedIOException)
        assertTrue(f.hanging.all { it.isCancelled })
    }

    @Test
    fun aServerErrorKeepsItsFailureKind() {
        val f = FakeRemoteFile(fakeContent(200_000))
        f.failAtOffset = 30_000
        f.failure = { SmbException(SmbFailure.ACCESS_DENIED, "fake denied") }
        val ahead = ReadAhead(f, 0, f.length, tuning)
        try {
            drain(ahead, 4_096)
            fail()
        } catch (e: SmbException) {
            assertEquals(SmbFailure.ACCESS_DENIED, e.failure)
        }
        // Position is the first byte not delivered, so a reconnect can resume there
        assertTrue(ahead.position <= 30_000)
    }

    /**
     * smbj's timed get reports "not yet" as ExecutionException(SMBRuntimeException(TimeoutException)).
     * The polling reader must treat that as a poll, not as a failed read: a read slower than
     * [ReadAhead.POLL_MS] is normal on Wi-Fi.
     */
    @Test
    fun smbjStyleWrappedTimeoutsAreJustPolls() {
        val content = fakeContent(10_000)
        val polls = AtomicInteger(0)
        val slow = object : Future<ReadResult> {
            override fun cancel(mayInterruptIfRunning: Boolean) = false
            override fun isCancelled() = false
            override fun isDone() = polls.get() >= 4
            override fun get(): ReadResult = ReadResult(content, content.size)
            override fun get(timeout: Long, unit: TimeUnit): ReadResult {
                if (polls.incrementAndGet() < 4) {
                    Thread.sleep(unit.toMillis(timeout))
                    throw ExecutionException(SMBRuntimeException(TimeoutException("Timeout expired")))
                }
                return ReadResult(content, content.size)
            }
        }
        val file = object : RemoteFile {
            override val length = content.size.toLong()
            override val maxReadSize = 1 shl 20
            override fun readAsync(offset: Long, length: Int): Future<ReadResult> =
                if (offset == 0L) MappedFuture(slow) { it } else MappedFuture(java.util.concurrent.CompletableFuture.completedFuture(ReadResult.EOF)) { it }
            override fun close() {}
        }
        val ahead = ReadAhead(file, 0, file.length, tuning.copy(firstChunk = 10_000, depth = 1))
        val buf = ByteArray(10_000)
        assertEquals(10_000, ahead.read(buf, 0, buf.size))
        assertArrayEquals(content, buf)
        assertTrue(polls.get() >= 4)
    }

    @Test
    fun mappedFutureKeepsRealFailuresWrapped() {
        val boom = object : Future<Int> {
            override fun cancel(mayInterruptIfRunning: Boolean) = false
            override fun isCancelled() = false
            override fun isDone() = true
            override fun get(): Int = throw ExecutionException(SMBRuntimeException(java.io.EOFException("gone")))
            override fun get(timeout: Long, unit: TimeUnit): Int = get()
        }
        try {
            MappedFuture(boom) { it }.get(10, TimeUnit.MILLISECONDS)
            fail()
        } catch (e: ExecutionException) {
            assertEquals(SmbFailure.CONNECTION_LOST, SmbErrors.classify(e))
        }
    }
}
