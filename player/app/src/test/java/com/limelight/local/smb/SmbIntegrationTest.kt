package com.limelight.local.smb

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import com.limelight.local.WebDav
import com.limelight.local.library.DiscoveredFolder
import com.limelight.local.library.SmbLibraryDriver
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.random.Random

/**
 * Against a real server, only when `DREAMA_SMB_HOST`, `DREAMA_SMB_SHARE`, `DREAMA_SMB_USER` and
 * `DREAMA_SMB_PASS` are set (credentials live in the environment only, never in the repo).
 * Optional `DREAMA_SMB_VIDEO` names a share path to measure instead of the largest video found;
 * `DREAMA_SMB_TUNING=chunkKiB,depth,firstKiB` and `DREAMA_SMB_SEQ_MB` vary the read-ahead.
 *
 * STRICTLY READ-ONLY: it lists folders and reads files, nothing else. Every handle is opened
 * with read access only (see [SmbjFileOpener]).
 *
 * Prints throughput and seek timings; file names never appear in the output, only sizes and
 * extensions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbIntegrationTest {

    private lateinit var cfg: SmbServerConfig
    private lateinit var pool: SmbClientPool

    @Before
    fun setUp() {
        val host = System.getenv("DREAMA_SMB_HOST").orEmpty()
        val share = System.getenv("DREAMA_SMB_SHARE").orEmpty()
        assumeTrue("DREAMA_SMB_HOST/SHARE not set; skipping the real-network test", host.isNotBlank() && share.isNotBlank())
        // Never touch a backup target, even read-only
        skipUnless(!share.equals("timemachine", ignoreCase = true), "a Time Machine share is never opened")
        val user = System.getenv("DREAMA_SMB_USER").orEmpty()
        cfg = SmbServerConfig(
            id = "smb-it",
            name = "it",
            host = host,
            share = share,
            user = user,
            password = System.getenv("DREAMA_SMB_PASS").orEmpty(),
            guest = user.isBlank(),
        )
        pool = SmbClientPool()
    }

    @After
    fun tearDown() {
        if (::pool.isInitialized) pool.closeAll()
    }

    @Test
    fun connectsListsSharesAndReportsSpecificErrors() {
        SmbConnector.validate(cfg, pool)
        val shares = SmbConnector.listShares(cfg, pool)
        assertNotNull("this server allows enumeration", shares)
        assertTrue(shares!!.any { it.name.equals(cfg.share, ignoreCase = true) })
        println("smb-it: ${shares.size} browsable disk shares")

        val noShare = cfg.copy(share = "dreama-no-such-share-" + Random.nextInt(1_000_000))
        assertEquals(SmbFailure.SHARE_NOT_FOUND, failureOf { SmbConnector.validate(noShare, pool) })

        if (!cfg.guest) {
            val badPass = cfg.copy(password = cfg.password + "-wrong")
            assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbConnector.validate(badPass, pool) })
            // What follows a refused playback (probe, sidecars, Media3's own retry) is answered
            // from memory: one refused login on the server, not one per request
            val r0 = System.nanoTime()
            repeat(5) { assertEquals(SmbFailure.AUTH_FAILED, failureOf { SmbjFileOpener(pool).open(badPass, "/a.mkv") }) }
            val rMs = (System.nanoTime() - r0) / 1_000_000
            println("smb-it: 5 opens with the refused password answered in $rMs ms without logging in")
            assertTrue(rMs < 500)
        }

        val noHost = cfg.copy(host = "192.0.2.1") // TEST-NET-1: never routed
        val t0 = System.nanoTime()
        assertEquals(SmbFailure.HOST_UNREACHABLE, failureOf { SmbConnector.validate(noHost, SmbClientPool(connectTimeoutMs = 1_500)) })
        assertTrue("connect timeout honoured", (System.nanoTime() - t0) / 1_000_000 < 10_000)
    }

    /**
     * Breadth-first over at most [maxFolders] folders, three levels deep; (share path, size) of
     * each video. The share root must list (a failure there fails the test, it does not turn
     * into "no video found"); a subfolder this account may not read is counted and skipped.
     */
    private suspend fun walk(maxFolders: Int): Pair<Int, List<Pair<String, Long>>> {
        val driver = SmbLibraryDriver(cfg, lister = { c, p -> SmbFs.list(c, p, pool) })
        val videos = ArrayList<Pair<String, Long>>()
        val root = driver.rootFolder()
        val queue = ArrayDeque(listOf(root))
        var folders = 0
        var unreadable = 0
        while (queue.isNotEmpty() && folders < maxFolders) {
            val f: DiscoveredFolder = queue.removeFirst()
            val listing = try {
                driver.listFolder(f)
            } catch (e: Exception) {
                if (f === root) throw AssertionError("the share root does not list", e)
                unreadable++
                continue
            }
            folders++
            listing.videos.forEach { videos += it.itemId to it.sizeBytes }
            if (f.depth < 3) queue.addAll(listing.subfolders)
        }
        if (unreadable > 0) println("smb-it: $unreadable subfolders could not be listed and were skipped")
        return folders to videos
    }

    /** One mkv and one mp4 when the share has them, else whatever video it has. */
    private suspend fun byteCompareSamples(): List<Pair<String, Long>> {
        val (folders, videos) = walk(40)
        val preferred = listOf("mkv", "mp4").mapNotNull { ext -> videos.firstOrNull { SmbPaths.extension(it.first) == ext } }
        val samples = preferred.ifEmpty { videos.take(1) }
        skipUnless(samples.isNotEmpty(), "no video in the first $folders folders of this share to compare bytes with")
        return samples
    }

    /** A skip that says why in the test output too (Gradle does not print assumption messages). */
    private fun skipUnless(condition: Boolean, reason: String) {
        if (!condition) println("smb-it: SKIPPED: $reason")
        assumeTrue(reason, condition)
    }

    @Test
    fun walksMeasuresThroughputAndSeeks() = runBlocking {
        val t0 = System.nanoTime()
        val (folders, videos) = walk(40)
        val walkMs = (System.nanoTime() - t0) / 1_000_000
        println("smb-it: walked $folders folders in $walkMs ms, ${videos.size} videos")
        val exts = videos.groupingBy { SmbPaths.extension(it.first) }.eachCount()
        println("smb-it: video extensions $exts")

        val target = System.getenv("DREAMA_SMB_VIDEO")?.takeIf { it.isNotBlank() }?.let { SmbPaths.normalize(it) }
            ?: videos.maxByOrNull { it.second }?.first
        skipUnless(target != null && WebDav.isVideo(target), "no video in the first $folders folders of this share to measure")
        val path = target!!
        val tuning = System.getenv("DREAMA_SMB_TUNING")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }
            ?.takeIf { it.size == 3 }
            ?.let { (chunk, depth, first) -> ReadAhead.Tuning(chunkSize = chunk * 1024, depth = depth, firstChunk = first * 1024) }
            ?: ReadAhead.Tuning()
        println("smb-it: tuning chunk=${tuning.chunkSize / 1024} KiB depth=${tuning.depth} first=${tuning.firstChunk / 1024} KiB")
        val seqBytes = System.getenv("DREAMA_SMB_SEQ_MB")?.toLongOrNull()?.let { it * 1024 * 1024 } ?: SEQ_BYTES
        val factory = SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool), tuning)
        val uri = Uri.parse(cfg.urlFor(path))

        // Sequential: what a playing film asks for, in Media3's typical 32-256 KiB reads
        val ds = factory.createDataSource()
        val length = ds.open(DataSpec(uri))
        assertTrue(length > 0)
        val budget = minOf(length, seqBytes)
        val buf = ByteArray(256 * 1024)
        var total = 0L
        val s0 = System.nanoTime()
        while (total < budget) {
            val n = ds.read(buf, 0, minOf(buf.size.toLong(), budget - total).toInt())
            if (n == C.RESULT_END_OF_INPUT) break
            total += n
        }
        val seqS = (System.nanoTime() - s0) / 1e9
        ds.close()
        val mbps = total / 1e6 / seqS
        println(
            String.format(
                Locale.ROOT, "smb-it: file %.2f GB .%s; sequential %.0f MB in %.2f s = %.1f MB/s (%.0f Mbit/s)",
                length / 1e9, SmbPaths.extension(path), total / 1e6, seqS, mbps, mbps * 8,
            ),
        )

        // 20 seeks: open at a random position and read the first 2 MB, as a seek in a remux does
        val rnd = Random(42)
        val perSeek = ArrayList<Long>()
        val firstByte = ArrayList<Long>()
        val k0 = System.nanoTime()
        repeat(SEEKS) {
            val at = (rnd.nextDouble() * (length - SEEK_READ)).toLong().coerceAtLeast(0)
            val one = System.nanoTime()
            val d = factory.createDataSource()
            val left = d.open(DataSpec.Builder().setUri(uri).setPosition(at).build())
            assertEquals(length - at, left)
            var got = 0
            while (got < SEEK_READ) {
                val n = d.read(buf, 0, minOf(buf.size, SEEK_READ - got))
                if (n == C.RESULT_END_OF_INPUT) break
                if (got == 0) firstByte += (System.nanoTime() - one) / 1_000_000
                got += n
            }
            d.close()
            perSeek += (System.nanoTime() - one) / 1_000_000
        }
        val seekMs = (System.nanoTime() - k0) / 1_000_000
        perSeek.sort()
        firstByte.sort()
        println(
            "smb-it: $SEEKS seeks (open + 2 MB) in $seekMs ms; median ${perSeek[perSeek.size / 2]} ms, " +
                "max ${perSeek.last()} ms; first byte median ${firstByte[firstByte.size / 2]} ms",
        )

        // One session served all of that
        assertEquals(1, pool.openConnectionCount())
        pool.closeAll()
        val deadline = System.currentTimeMillis() + 5_000
        while (pool.openConnectionCount() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("no connection left open", 0, pool.openConnectionCount())
    }

    @Test
    fun probeReadsThroughMediaDataSourceMatchSmbj() = runBlocking {
        val samples = byteCompareSamples().filter { it.second >= 300_000 }
        skipUnless(samples.isNotEmpty(), "every sample video is too small for the scattered probe reads")
        for ((path, size) in samples) {
            val ds = SmbMediaDataSource(SmbjFileOpener(pool).open(cfg, path))
            try {
                assertEquals(size, ds.size)
                // Scattered reads the way MediaMetadataRetriever probes: head, tail, across a block edge
                for ((at, n) in listOf(0L to 12, size - 4096 to 4096, 256L * 1024 - 500 to 1000, size / 3 to 70_000)) {
                    val buf = ByteArray(n)
                    assertEquals(n, ds.readAt(at, buf, 0, n))
                    assertTrue("probe bytes at $at", buf.contentEquals(smbjRead(path, at, n)))
                }
                assertEquals(-1, ds.readAt(size, ByteArray(10), 0, 10))
                println("smb-it: probed ${"%.2f".format(size / 1e9)} GB .${SmbPaths.extension(path)} through SmbMediaDataSource")
            } finally {
                ds.close()
            }
        }
    }

    /**
     * The READ size this server settles on, and how many READs 16 MiB takes: without
     * multi-credit smbj puts at most 64 KiB on the wire whatever is asked, so asking for more
     * must not cost a second round trip for the rest of every request.
     */
    @Test
    fun readSizeAndRequestCountMatchWhatTheServerGrants() = runBlocking {
        val (path, size) = byteCompareSamples().maxByOrNull { it.second }!!
        skipUnless(size >= 16L * 1024 * 1024, "no sample video of 16 MiB or more")
        val opened = SmbjFileOpener(pool).open(cfg, path)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val shortReads = java.util.concurrent.atomic.AtomicInteger()
        val asked = java.util.concurrent.atomic.AtomicLong()
        val counting = object : RemoteFile by opened {
            override fun readAsync(offset: Long, length: Int): java.util.concurrent.Future<ReadResult> {
                requests.incrementAndGet()
                asked.addAndGet(length.toLong())
                val f = opened.readAsync(offset, length)
                return object : java.util.concurrent.Future<ReadResult> by f {
                    override fun get(timeout: Long, unit: java.util.concurrent.TimeUnit): ReadResult =
                        f.get(timeout, unit).also { if (it.count in 0 until length) shortReads.incrementAndGet() }
                }
            }
        }
        val multiCredit: Boolean
        val negotiated: Int
        pool.acquire(cfg).use { lease ->
            multiCredit = lease.entry.connection.connectionContext.supportsMultiCredit()
            negotiated = lease.entry.connection.negotiatedProtocol.maxReadSize
            println("smb-it: dialect ${lease.entry.dialect}, multi-credit $multiCredit, server MaxReadSize ${negotiated / 1024} KiB, " +
                "reads sized ${lease.entry.maxReadSize / 1024} KiB")
            assertEquals(SmbClientPool.effectiveMaxReadSize(multiCredit, negotiated), lease.entry.maxReadSize)
            if (!multiCredit) assertEquals(64 * 1024, lease.entry.maxReadSize)
        }
        val want = 16 * 1024 * 1024
        val ahead = ReadAhead(counting, 0, want.toLong(), ReadAhead.Tuning())
        val out = ByteArray(want)
        var got = 0
        val t0 = System.nanoTime()
        try {
            while (got < want) {
                val n = ahead.read(out, got, minOf(256 * 1024, want - got))
                if (n < 0) break
                got += n
            }
        } finally {
            ahead.cancel()
            counting.close()
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(want, got)
        val perRead = minOf(ReadAhead.Tuning().chunkSize, SmbClientPool.effectiveMaxReadSize(multiCredit, negotiated))
        println("smb-it: 16 MiB in ${requests.get()} READs ($shortReads short, ${asked.get() / 1024} KiB asked) in $ms ms")
        assertTrue("${requests.get()} READs", requests.get() <= want / perRead + 8)
        assertTrue("${asked.get()} bytes asked", asked.get() <= want + 1024L * 1024)
        assertTrue(out.contentEquals(smbjRead(path, 0, want)))
    }

    /** An interrupt while a file opens is a cancellation, and the session stays usable. */
    @Test
    fun anInterruptedOpenIsACancellationAndTheSessionSurvives() = runBlocking {
        val (path, _) = byteCompareSamples().first()
        val opener = SmbjFileOpener(pool)
        opener.open(cfg, path).close() // logged in, as when a seek reopens the file
        var ok = 0
        var cancelled = 0
        val other = ArrayList<String>()
        for (i in 0 until 30) {
            val res = java.util.concurrent.atomic.AtomicReference<Any?>()
            val t = Thread { res.set(runCatching { opener.open(cfg, path).close() }.exceptionOrNull() ?: "ok") }
            t.start()
            Thread.sleep(0, (i % 10) * 100_000)
            t.interrupt()
            t.join(5_000)
            assertTrue("open still running 5 s after the interrupt", !t.isAlive)
            when (val r = res.get()) {
                "ok" -> ok++
                is java.io.InterruptedIOException -> cancelled++
                else -> other += "${(r as? Throwable)?.javaClass?.simpleName}/${(r as? SmbException)?.failure}"
            }
        }
        println("smb-it: 30 interrupted opens: $ok finished first, $cancelled cancelled, others $other")
        assertEquals("an interrupt is a cancellation, never a server error", emptyList<String>(), other)
        opener.open(cfg, path).close()
        assertEquals(1, pool.openConnectionCount())
    }

    /** Our pipelined READs against smbj's own File.read, byte for byte, at the start, middle and end. */
    @Test
    fun pipelinedReadsMatchSmbjsOwnReader() = runBlocking {
        val factory = SmbDataSource.Factory({ cfg }, SmbjFileOpener(pool))
        for ((path, size) in byteCompareSamples()) {
            for (at in listOf(0L, size / 2, maxOf(0L, size - 3_000_000))) {
                val want = minOf(3_000_000L, size - at).toInt()
                val ours = ByteArray(want)
                val ds = factory.createDataSource()
                ds.open(DataSpec.Builder().setUri(Uri.parse(cfg.urlFor(path))).setPosition(at).setLength(want.toLong()).build())
                var got = 0
                while (got < want) {
                    val n = ds.read(ours, got, want - got)
                    if (n == C.RESULT_END_OF_INPUT) break
                    got += n
                }
                ds.close()
                assertEquals(want, got)
                val theirs = smbjRead(path, at, want)
                val firstDiff = ours.indices.firstOrNull { ours[it] != theirs[it] }
                assertEquals("bytes differ at +$firstDiff from offset $at", null, firstDiff)
            }
            println("smb-it: ${"%.2f".format(size / 1e9)} GB .${SmbPaths.extension(path)} matches smbj at start/middle/end")
        }
    }

    /** smbj's own synchronous File.read, as the reference for our readers. */
    private fun smbjRead(path: String, at: Long, want: Int): ByteArray {
        val out = ByteArray(want)
        pool.withShare(cfg) { share ->
            share.openFile(
                SmbPaths.toSmbjPath(path),
                java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_READ),
                null,
                com.hierynomus.mssmb2.SMB2ShareAccess.ALL,
                com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN,
                java.util.EnumSet.of(com.hierynomus.mssmb2.SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            ).use { f ->
                var done = 0
                while (done < want) {
                    val n = f.read(out, at + done, done, want - done)
                    if (n <= 0) break
                    done += n
                }
            }
        }
        return out
    }

    private fun failureOf(block: () -> Unit): SmbFailure? = try {
        block()
        fail("expected a failure")
        null
    } catch (e: SmbException) {
        println("smb-it: failure ${e.failure} via ${SmbErrors.causeChain(e).joinToString(" <- ") { it.javaClass.simpleName }}")
        e.failure
    }

    private companion object {
        const val SEQ_BYTES = 600L * 1024 * 1024
        const val SEEKS = 20
        const val SEEK_READ = 2 * 1024 * 1024
    }
}
