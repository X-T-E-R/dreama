package com.limelight.local.smb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.random.Random

/** The MediaMetadataRetriever/MediaExtractor probe source, against the in-memory file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmbMediaDataSourceTest {

    private val block = 256 * 1024
    private val content = fakeContent(3 * block + 12_345)

    @Test
    fun scatteredReadsReturnTheRightBytesFromCachedBlocks() {
        val f = FakeRemoteFile(content)
        val ds = SmbMediaDataSource(f)
        assertEquals(content.size.toLong(), ds.size)
        val rnd = Random(11)
        repeat(200) {
            val at = rnd.nextInt(content.size)
            val want = rnd.nextInt(1, 40_000)
            val buf = ByteArray(want + 8)
            val n = ds.readAt(at.toLong(), buf, 8, want)
            val expect = minOf(want, content.size - at)
            assertEquals(expect, n)
            assertArrayEquals(content.copyOfRange(at, at + expect), buf.copyOfRange(8, 8 + expect))
        }
        // 4 blocks in all, at most 8 kept: nothing is fetched twice
        assertEquals(4, f.requests.size)
        assertEquals(f.requests.size, f.requests.map { it.first }.toSet().size)
        assertTrue(f.requests.all { (off, _) -> off % block == 0L })
    }

    @Test
    fun aReadAcrossABlockEdgeAndTheEnds() {
        val ds = SmbMediaDataSource(FakeRemoteFile(content))
        val edge = ByteArray(1000)
        assertEquals(1000, ds.readAt(block - 500L, edge, 0, 1000))
        assertArrayEquals(content.copyOfRange(block - 500, block + 500), edge)
        assertEquals(10, ds.readAt(content.size - 10L, ByteArray(100), 0, 100))
        assertEquals(-1, ds.readAt(content.size.toLong(), ByteArray(10), 0, 10))
        assertEquals(-1, ds.readAt(content.size + 5L, ByteArray(10), 0, 10))
        assertEquals(0, ds.readAt(0, ByteArray(10), 0, 0))
    }

    @Test
    fun aServerErrorIsAnIOExceptionAndCloseReleasesTheHandle() {
        val f = FakeRemoteFile(content)
        f.failAtOffset = 0
        f.failure = { SmbException(SmbFailure.ACCESS_DENIED, "fake denied") }
        val ds = SmbMediaDataSource(f)
        try {
            ds.readAt(0, ByteArray(10), 0, 10)
            fail()
        } catch (e: IOException) {
            assertEquals(SmbFailure.ACCESS_DENIED, (e as SmbException).failure)
        }
        ds.close()
        assertTrue(f.closed.get())
    }
}
