package com.limelight.local.smb

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.limelight.local.media.ItemNotFoundException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbDataSourceTest {

    private val path = "/电影/Blade Runner (1982)/Blade Runner 2049 [Remux] 100%.mkv"
    private val content = fakeContent(3_000_017)
    private val uri: Uri = Uri.parse(TEST_CFG.urlFor(path))
    private val tuning = ReadAhead.Tuning(chunkSize = 128 * 1024, depth = 3, firstChunk = 16 * 1024, readTimeoutMs = 3_000)

    private fun factory(opener: RemoteFileOpener, resolve: (SmbPaths.Parsed) -> SmbServerConfig? = { TEST_CFG }) =
        SmbDataSource.Factory(resolve, opener, tuning)

    private fun readAll(ds: DataSource, step: Int = 64 * 1024): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(step)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun spec(position: Long = 0, length: Long = C.LENGTH_UNSET.toLong()) =
        DataSpec.Builder().setUri(uri).setPosition(position).setLength(length).build()

    @Test
    fun opensWithTheKnownLengthAndReadsToEndOfInput() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()
        assertEquals(content.size.toLong(), ds.open(spec()))
        assertEquals(uri, ds.uri)
        assertArrayEquals(content, readAll(ds))
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(8), 0, 8))
        assertEquals(0, ds.read(ByteArray(8), 0, 0))
        ds.close()
        assertTrue(opener.opened.single().closed.get())
        assertEquals(listOf(path), opener.openedPaths)
    }

    @Test
    fun seekIsAnOpenAtThePositionWithoutReadingThrough() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()
        val rnd = Random(3)
        repeat(20) {
            val at = rnd.nextLong(content.size.toLong())
            assertEquals(content.size - at, ds.open(spec(at)))
            val buf = ByteArray(minOf(5_000, (content.size - at).toInt()))
            var got = 0
            while (got < buf.size) {
                val n = ds.read(buf, got, buf.size - got)
                assertTrue(n > 0)
                got += n
            }
            assertArrayEquals(content.copyOfRange(at.toInt(), at.toInt() + buf.size), buf)
            ds.close()
        }
        // Every request started at or after the seek target: nothing was read through
        opener.opened.forEachIndexed { i, f -> assertTrue("open $i", f.requests.isNotEmpty()) }
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun boundedSpecsStopAtTheirLengthAndAreClampedToTheFile() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()
        assertEquals(1_000L, ds.open(spec(500, 1_000)))
        assertArrayEquals(content.copyOfRange(500, 1_500), readAll(ds, 300))
        assertTrue(opener.opened.last().requests.all { (off, len) -> off + len <= 1_500 })
        ds.close()
        // Asking past the end returns what is there
        assertEquals(17L, ds.open(spec(content.size - 17L, 1_000)))
        assertArrayEquals(content.copyOfRange(content.size - 17, content.size), readAll(ds))
        ds.close()
    }

    @Test
    fun positionAtTheEndIsEmptyAndPastTheEndIsOutOfRange() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()
        assertEquals(0L, ds.open(spec(content.size.toLong())))
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(10), 0, 10))
        ds.close()
        try {
            ds.open(spec(content.size + 1L))
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE, e.reason)
        }
        assertTrue("the handle opened for the bad position was released", opener.opened.last().closed.get())
        ds.close()
    }

    @Test
    fun readAfterCloseFailsAndCloseIsIdempotent() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()
        ds.open(spec())
        ds.read(ByteArray(100), 0, 100)
        ds.close()
        ds.close()
        try {
            ds.read(ByteArray(100), 0, 100)
            fail("read after close must fail")
        } catch (e: IOException) {
            // expected
        }
        assertEquals(null, ds.uri)
        // Closing a never-opened source is fine too
        factory(opener).createDataSource().close()
    }

    @Test
    fun concurrentOpensFromOneFactoryAreIndependent() {
        val opener = FakeOpener(mapOf(path to content)) { _, f -> f.latencyMs = 2 }
        val factory = factory(opener)
        val pool = Executors.newFixedThreadPool(8)
        val failures = Collections.synchronizedList(ArrayList<Throwable>())
        val ranges = (0 until 16).map { i -> (i * 180_000L) to 150_000 }
        val latch = CountDownLatch(ranges.size)
        for ((at, len) in ranges) {
            pool.execute {
                try {
                    val ds = factory.createDataSource()
                    ds.open(spec(at, len.toLong()))
                    val got = readAll(ds, 10_000)
                    ds.close()
                    if (!got.contentEquals(content.copyOfRange(at.toInt(), at.toInt() + len))) {
                        throw AssertionError("wrong bytes at $at")
                    }
                } catch (t: Throwable) {
                    failures += t
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(30, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(ranges.size, opener.opened.size)
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun interruptingTheLoadingThreadCancelsABlockedRead() {
        val opener = FakeOpener(mapOf(path to content)) { _, f -> f.hang = true }
        val ds = factory(opener).createDataSource()
        ds.open(spec())
        val err = AtomicReference<Throwable?>()
        val loader = Thread {
            try {
                ds.read(ByteArray(1_000), 0, 1_000)
            } catch (t: Throwable) {
                err.set(t)
            }
        }
        loader.start()
        Thread.sleep(150)
        val t0 = System.nanoTime()
        // What Media3's Loader.cancelLoad does
        loader.interrupt()
        loader.join(2_000)
        assertFalse(loader.isAlive)
        assertTrue("cancelled in ${(System.nanoTime() - t0) / 1_000_000}ms", (System.nanoTime() - t0) / 1_000_000 < 1_000)
        assertTrue("Media3 treats InterruptedIOException as a cancelled load", err.get() is InterruptedIOException)
        ds.close()
        assertTrue(opener.opened.single().closed.get())
        assertEquals("no reconnect for a cancellation", 1, opener.opened.size)
    }

    @Test
    fun closeFromAnotherThreadUnblocksAReaderOnADeadLink() {
        val opener = FakeOpener(mapOf(path to content)) { _, f -> f.hang = true }
        val ds = factory(opener).createDataSource()
        ds.open(spec())
        val err = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val loader = Thread {
            try {
                ds.read(ByteArray(1_000), 0, 1_000)
            } catch (t: Throwable) {
                err.set(t)
            }
            done.countDown()
        }
        loader.start()
        Thread.sleep(150)
        ds.close()
        assertTrue(done.await(ReadAhead.POLL_MS * 10, TimeUnit.MILLISECONDS))
        assertTrue(err.get() is InterruptedIOException)
    }

    @Test
    fun aDroppedConnectionReconnectsAndResumesAtTheSameByte() {
        val opener = FakeOpener(mapOf(path to content)) { index, f ->
            if (index == 0) f.failAtOffset = 1_234_567
        }
        val ds = factory(opener).createDataSource()
        ds.open(spec())
        assertArrayEquals(content, readAll(ds, 50_000))
        ds.close()
        assertEquals(2, opener.opened.size)
        assertTrue("the dead connection was invalidated", opener.opened[0].invalidated.get())
        assertTrue(opener.opened[0].closed.get())
        val resumeAt = opener.opened[1].requests.first().first
        assertTrue("resumed near the failure, not from 0 (at $resumeAt)", resumeAt in 1..1_234_567)
    }

    @Test
    fun reconnectGivesUpAfterMaxReopensWithANetworkError() {
        val opener = FakeOpener(mapOf(path to content)) { _, f -> f.failAtOffset = 0 }
        val ds = factory(opener).createDataSource()
        ds.open(spec())
        try {
            ds.read(ByteArray(1_000), 0, 1_000)
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, e.reason)
            val domain = e.cause as SmbUnavailableException
            assertEquals(SmbFailure.CONNECTION_LOST, domain.failure)
            assertEquals("nas.local", domain.host)
            assertEquals("影视", domain.share)
        }
        assertEquals(1 + SmbDataSource.MAX_REOPENS, opener.opened.size)
        ds.close()
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun openFailuresCarryTheDomainExceptionTheWallShows() {
        val opener = FakeOpener(mapOf(path to content))
        val ds = factory(opener).createDataSource()

        // Missing file: ItemNotFound with the share path as id, file-not-found code
        try {
            ds.open(DataSpec(Uri.parse(TEST_CFG.urlFor("/gone.mkv"))))
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, e.reason)
            assertEquals("/gone.mkv", (e.cause as ItemNotFoundException).itemId)
        }

        // Wrong password: setup exception naming host and share, no-permission code
        opener.openFailure = { SmbException(SmbFailure.AUTH_FAILED, "fake auth") }
        try {
            ds.open(spec())
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, e.reason)
            val setup = e.cause as SmbSetupException
            assertEquals(SmbFailure.AUTH_FAILED, setup.failure)
            assertEquals("nas.local", setup.host)
            assertEquals("影视", setup.share)
        }

        // Server gone: unavailable, connection-failed code
        opener.openFailure = { SmbException(SmbFailure.HOST_UNREACHABLE, "fake unreachable") }
        try {
            ds.open(spec())
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, e.reason)
            assertEquals(SmbFailure.HOST_UNREACHABLE, (e.cause as SmbUnavailableException).failure)
        }

        // A cancelled open stays a cancellation
        opener.openFailure = { InterruptedIOException("cancelled") }
        try {
            ds.open(spec())
            fail()
        } catch (e: InterruptedIOException) {
            // expected
        }
    }

    @Test
    fun aRemovedSourceAsksForSetupInsteadOfGuessingCredentials() {
        val ds = factory(FakeOpener(mapOf(path to content)), resolve = { null }).createDataSource()
        try {
            ds.open(spec())
            fail()
        } catch (e: DataSourceException) {
            assertEquals(PlaybackException.ERROR_CODE_IO_NO_PERMISSION, e.reason)
            val setup = e.cause as SmbSetupException
            assertEquals("nas.local", setup.host)
            assertEquals("影视", setup.share)
        }
        try {
            ds.open(DataSpec(Uri.parse("http://example.invalid/a.mkv")))
            fail()
        } catch (e: DataSourceException) {
            // not an smb url
        }
    }

    @Test
    fun errorCodesForEveryFailure() {
        val expected = mapOf(
            SmbFailure.HOST_UNREACHABLE to PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            SmbFailure.CONNECTION_LOST to PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            SmbFailure.SESSION_EXPIRED to PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            SmbFailure.TIMEOUT to PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            SmbFailure.NOT_FOUND to PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            SmbFailure.AUTH_FAILED to PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            SmbFailure.GUEST_REJECTED to PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            SmbFailure.SHARE_NOT_FOUND to PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            SmbFailure.ACCESS_DENIED to PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            SmbFailure.SMB1_ONLY to PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            SmbFailure.PROTOCOL to PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
        for ((failure, code) in expected) {
            val e = SmbDataSource.toDataSourceException(SmbException(failure, "x"), TEST_CFG, "/a.mkv") as DataSourceException
            assertEquals(failure.name, code, e.reason)
            val cause = e.cause
            when {
                failure == SmbFailure.NOT_FOUND -> assertTrue(cause is ItemNotFoundException)
                failure.needsSetup -> assertEquals(failure, (cause as SmbSetupException).failure)
                else -> assertEquals(failure, (cause as SmbUnavailableException).failure)
            }
        }
        val cancelled = InterruptedIOException("x")
        assertSame(cancelled, SmbDataSource.toDataSourceException(cancelled))
    }

    @Test
    fun transferListenerSeesOneStartAndEndPerOpen() {
        val events = Collections.synchronizedList(ArrayList<String>())
        val listener = object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "init:$isNetwork" }
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "start" }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {}
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { events += "end" }
        }
        val ds = factory(FakeOpener(mapOf(path to content))).setTransferListener(listener).createDataSource()
        ds.open(spec(0, 10))
        readAll(ds)
        ds.close()
        ds.close()
        assertEquals(listOf("init:true", "start", "end"), events)
    }

    @Test
    fun routingSendsSmbToSmbAndEverythingElseToTheFallback() {
        val opener = FakeOpener(mapOf(path to content))
        val fallbackOpens = ArrayList<Uri>()
        val fallback = object : DataSource {
            private var u: Uri? = null
            override fun addTransferListener(transferListener: TransferListener) {}
            override fun open(dataSpec: DataSpec): Long { u = dataSpec.uri; fallbackOpens += dataSpec.uri; return 3 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
            override fun getUri(): Uri? = u
            override fun close() { u = null }
        }
        val routing = SmbRoutingDataSource.Factory(DataSource.Factory { fallback }, factory(opener)).createDataSource()
        assertEquals(content.size.toLong(), routing.open(spec()))
        assertEquals(uri, routing.uri)
        routing.close()
        val http = Uri.parse("https://example.invalid/movie.mkv")
        assertEquals(3L, routing.open(DataSpec(http)))
        assertEquals(http, routing.uri)
        routing.close()
        assertEquals(listOf(http), fallbackOpens)
        assertEquals(1, opener.opened.size)
        assertTrue(SmbDataSource.isSmb(Uri.parse("SMB://x/y/z")))
        assertFalse(SmbDataSource.isSmb(Uri.parse("file:///sdcard/a.mkv")))
        assertFalse(SmbDataSource.isSmb(null))
    }
}
