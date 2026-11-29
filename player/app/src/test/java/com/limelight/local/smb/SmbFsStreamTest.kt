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

    /** Runs one read on another thread against a server that never answers, then [wake]s it. */
    private fun blockedReadEndsAfter(wake: (Thread) -> Unit, flag: () -> Boolean = { false }): Pair<Throwable?, Long> {
        val opener = FakeOpener(mapOf(subs to content)) { _, f -> f.hang = true }
        val outcome = AtomicReference<Throwable?>()
        val started = CountDownLatch(1)
        val reader = Thread {
            try {
                SmbFs.openStream(TEST_CFG, subs, opener, flag).use {
                    started.countDown()
                    it.read(ByteArray(4096))
                }
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        reader.start()
        assertTrue(started.await(2, TimeUnit.SECONDS))
        Thread.sleep(150)
        val t0 = System.nanoTime()
        wake(reader)
        reader.join(5_000)
        assertTrue("reader still blocked", !reader.isAlive)
        assertTrue(opener.opened.single().closed.get())
        assertTrue(opener.opened.single().hanging.all { it.isCancelled })
        return outcome.get() to (System.nanoTime() - t0) / 1_000_000
    }

    @Test
    fun theCancelFlagAlsoEndsAReadWaitingOnADeadLink() {
        // The player's danmaku XML stream: the flag is "the player is finishing"
        val finishing = java.util.concurrent.atomic.AtomicBoolean(false)
        val (e, ms) = blockedReadEndsAfter({ finishing.set(true) }) { finishing.get() }
        assertTrue("$e", e is InterruptedIOException)
        assertTrue("woke in $ms ms", ms < 1_000)
    }

    @Test
    fun anInterruptEndsABlockedRead() {
        // What the danmaku manager's close does to its IO thread (shutdownNow)
        val (e, ms) = blockedReadEndsAfter({ it.interrupt() })
        assertTrue("$e", e is InterruptedIOException)
        assertTrue("woke in $ms ms", ms < 1_000)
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
    // The head a file is told by when its name is one the player cannot open (ContainerSupport)

    private val film = "/电影/旧片 (2003)/旧片.rmvb"

    @Test
    fun theHeadIsOneOpenAndOneReadAtTheStart() {
        val big = fakeContent(5_000_000)
        val opener = FakeOpener(mapOf(film to big))
        assertArrayEquals(big.copyOf(4096), SmbFs.readHead(TEST_CFG, film, 4096, opener))
        val file = opener.opened.single()
        // No read-ahead window behind it: the stream's first 64 KiB would be 16 times as much
        assertEquals(listOf(0L to 4096), file.requests.toList())
        assertTrue(file.closed.get())
    }

    @Test
    fun aShortAnswerIsAskedAgainForTheRestOnly() {
        val big = fakeContent(100_000)
        val opener = FakeOpener(mapOf(film to big)) { _, f -> f.perReadCap = 1_500 }
        assertArrayEquals(big.copyOf(4096), SmbFs.readHead(TEST_CFG, film, 4096, opener))
        assertEquals(listOf(0L to 4096, 1_500L to 2_596, 3_000L to 1_096), opener.opened.single().requests.toList())
    }

    @Test
    fun aShortFileIsReadWholeAndAnEmptyOneNotAtAll() {
        val small = fakeContent(1_000)
        val opener = FakeOpener(mapOf(film to small, "/空.wmv" to ByteArray(0)))
        assertArrayEquals(small, SmbFs.readHead(TEST_CFG, film, 4096, opener))
        assertEquals(listOf(0L to 1_000), opener.opened[0].requests.toList())
        assertArrayEquals(ByteArray(0), SmbFs.readHead(TEST_CFG, "/空.wmv", 4096, opener))
        assertTrue(opener.opened[1].requests.isEmpty())
        assertTrue(opener.opened.all { it.closed.get() })
    }

    @Test
    fun aHeadThatCannotBeReadFailsAsTheShareFails() {
        val opener = FakeOpener(mapOf(film to fakeContent(10_000))) { _, f -> f.failAtOffset = 0 }
        try {
            SmbFs.readHead(TEST_CFG, film, 4096, opener)
            fail()
        } catch (e: SmbException) {
            assertEquals(SmbFailure.CONNECTION_LOST, e.failure)
        }
        assertTrue(opener.opened.single().closed.get())
        try {
            SmbFs.readHead(TEST_CFG, "/missing.rmvb", 4096, opener)
            fail()
        } catch (e: SmbException) {
            assertEquals(SmbFailure.NOT_FOUND, e.failure)
        }
    }

    @Test
    fun anInterruptEndsAHeadReadWaitingOnADeadLink() {
        // How a playback the user left is called off (runInterruptible)
        val opener = FakeOpener(mapOf(film to fakeContent(10_000))) { _, f -> f.hang = true }
        val outcome = AtomicReference<Throwable?>()
        val reader = Thread {
            try {
                SmbFs.readHead(TEST_CFG, film, 4096, opener)
            } catch (t: Throwable) {
                outcome.set(t)
            }
        }
        reader.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (opener.opened.firstOrNull()?.hanging?.isEmpty() != false && System.nanoTime() < deadline) Thread.sleep(5)
        reader.interrupt()
        reader.join(3_000)
        assertTrue("reader still blocked", !reader.isAlive)
        assertTrue("${outcome.get()}", outcome.get() is InterruptedIOException)
        assertTrue(opener.opened.single().closed.get())
    }
}
