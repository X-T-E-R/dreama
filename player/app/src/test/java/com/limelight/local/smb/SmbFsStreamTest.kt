package com.limelight.local.smb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The sequential stream and small-file read used for subtitles, danmaku XML, NFO and sidecar art. */
class SmbFsStreamTest {

    private val subs = "/电影/雾港 (2025)/雾港.zh-CN.ass"
    private val content = fakeContent(1_300_000)

    @Test
    fun aStreamReadsTheWholeFileAndReleasesTheHandle() {
        val opener = FakeOpener(mapOf(subs to content))
        val out = SmbFs.openStream(TEST_CFG, subs, opener).use { it.readBytes() }
        assertArrayEquals(content, out)
        assertEquals(listOf(subs), opener.openedPaths.toList())
        assertTrue(opener.opened.single().closed.get())
    }

    @Test
    fun smallFilesAreReadWholeAndOversizedOnesSkipped() {
        val opener = FakeOpener(mapOf(subs to content))
        assertArrayEquals(content, SmbFs.readBytes(TEST_CFG, subs, content.size, opener))
        assertNull("larger than the cap is skipped, not truncated", SmbFs.readBytes(TEST_CFG, subs, content.size - 1, opener))
        assertTrue(opener.opened.all { it.closed.get() })
        try {
            SmbFs.readBytes(TEST_CFG, "/missing.nfo", 1024, opener)
            fail()
        } catch (e: SmbException) {
            assertEquals(SmbFailure.NOT_FOUND, e.failure)
        }
    }

    @Test
    fun theCancelFlagStopsTheNextRead() {
        var cancelled = false
        val input = SmbFs.openStream(TEST_CFG, subs, FakeOpener(mapOf(subs to content))) { cancelled }
        assertTrue(input.read(ByteArray(1000)) > 0)
        cancelled = true
        try {
            input.read(ByteArray(1000))
            fail()
        } catch (e: InterruptedIOException) {
            // expected
        }
        input.close()
    }

    @Test
    fun closingFromAnotherThreadWakesABlockedRead() {
        val opener = FakeOpener(mapOf(subs to content)) { _, f -> f.hang = true }
        val input = SmbFs.openStream(TEST_CFG, subs, opener)
        val started = CountDownLatch(1)
        val outcome = AtomicReference<Throwable?>()
        val reader = Thread {
            started.countDown()
            try {
                input.read(ByteArray(4096))
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        reader.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)
        val t0 = System.nanoTime()
        input.close()
        reader.join(3_000)
        assertTrue("reader still blocked", !reader.isAlive)
        assertTrue("woke in ${(System.nanoTime() - t0) / 1_000_000} ms", (System.nanoTime() - t0) / 1_000_000 < 1_500)
        assertTrue(outcome.get() is java.io.IOException)
        assertTrue(opener.opened.single().closed.get())
        assertTrue(opener.opened.single().hanging.all { it.isCancelled })
    }
}
