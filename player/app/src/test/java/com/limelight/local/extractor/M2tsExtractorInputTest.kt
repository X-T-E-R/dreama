package com.limelight.local.extractor

import androidx.media3.common.C
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import kotlin.random.Random

/**
 * The 192-byte stream seen as the 188-byte one it carries, over a stream of
 * known bytes: each header 0xEE, each packet's content counting up from where
 * the last one stopped, so any byte read tells where it came from.
 */
class M2tsExtractorInputTest {

    private val packets = 12
    private val physical = ByteArray(packets * 192).also { b ->
        var v = 0
        for (i in b.indices) {
            b[i] = if (i % 192 < 4) 0xEE.toByte() else (v++ % 251).toByte()
        }
    }
    private val virtual = stripM2tsHeaders(physical)

    private fun wrapped(position: Long, chunk: Int = Int.MAX_VALUE) =
        M2tsExtractorInput(input(physical, position, chunk))

    @Test
    fun positionsMapBothWays() {
        for (v in 0L..packets * 188L) {
            assertEquals("v=$v", v, M2tsExtractorInput.toVirtual(M2tsExtractorInput.toPhysical(v)))
        }
        // A packet boundary is its header's start; a header byte is its packet's start
        assertEquals(192L * 3, M2tsExtractorInput.toPhysical(188L * 3))
        assertEquals(192L * 3 + 4 + 1, M2tsExtractorInput.toPhysical(188L * 3 + 1))
        for (r in 0..4) assertEquals(188L * 3, M2tsExtractorInput.toVirtual(192L * 3 + r))
        // Monotonic, and the length maps as positions do
        var last = -1L
        for (p in 0L..packets * 192L) {
            val v = M2tsExtractorInput.toVirtual(p)
            assertTrue(v >= last)
            last = v
        }
        assertEquals(virtual.size.toLong(), wrapped(0).length)
        assertEquals(C.LENGTH_UNSET.toLong(), M2tsExtractorInput(
            androidx.media3.extractor.DefaultExtractorInput(BytesReader(physical, 0), 0, C.LENGTH_UNSET.toLong())).length)
    }

    @Test
    fun readsGiveTheContentAndNeverAHeader() {
        // From the start, from inside a header, from inside a packet; whole reads and dribbles
        for (start in listOf(0L, 1L, 3L, 4L, 5L, 191L, 192L, 194L, 200L, 1000L)) {
            for (chunk in listOf(Int.MAX_VALUE, 1, 3, 7, 190, 400)) {
                val input = wrapped(start, chunk)
                val from = M2tsExtractorInput.toVirtual(start).toInt()
                assertEquals(from.toLong(), input.position)
                val got = ByteArray(virtual.size - from)
                input.readFully(got, 0, got.size)
                assertArrayEquals("start=$start chunk=$chunk", virtual.copyOfRange(from, virtual.size), got)
                assertEquals(virtual.size.toLong(), input.position)
                assertFalse(input.readFully(ByteArray(1), 0, 1, true))
                assertEquals(C.RESULT_END_OF_INPUT, input.read(ByteArray(1), 0, 1))
            }
        }
    }

    @Test
    fun partialReadsSkipsAndPeeksAgree() {
        val random = Random(7)
        for (round in 0 until 40) {
            val input = wrapped(0, chunk = 1 + random.nextInt(300))
            var at = 0
            while (at < virtual.size) {
                val n = minOf(1 + random.nextInt(500), virtual.size - at)
                when (random.nextInt(4)) {
                    0 -> {
                        val buffer = ByteArray(n)
                        val got = input.read(buffer, 0, n)
                        assertTrue(got in 1..n)
                        assertArrayEquals(virtual.copyOfRange(at, at + got), buffer.copyOf(got))
                        at += got
                    }
                    1 -> {
                        val got = input.skip(n)
                        assertTrue(got in 1..n)
                        at += got
                    }
                    2 -> {
                        input.skipFully(n)
                        at += n
                    }
                    else -> {
                        // Peek over some, peek the rest, then read it all: the same bytes
                        val over = random.nextInt(n + 1)
                        input.advancePeekPosition(over)
                        assertEquals((at + over).toLong(), input.peekPosition)
                        val peeked = ByteArray(n - over)
                        input.peekFully(peeked, 0, peeked.size)
                        assertArrayEquals(virtual.copyOfRange(at + over, at + n), peeked)
                        input.resetPeekPosition()
                        val read = ByteArray(n)
                        input.readFully(read, 0, n)
                        assertArrayEquals(virtual.copyOfRange(at, at + n), read)
                        at += n
                    }
                }
                assertEquals("round $round", at.toLong(), input.position)
            }
        }
    }

    @Test
    fun runningOutBehavesAsTheInputItWraps() {
        val tail = 188 * 2 + 10
        val input = wrapped(M2tsExtractorInput.toPhysical((virtual.size - tail).toLong()))
        // A peek that runs past the end fails and leaves the peek position where it stood
        input.advancePeekPosition(5)
        for (allowEndOfInput in listOf(false, true)) {
            try {
                input.peekFully(ByteArray(tail), 0, tail, allowEndOfInput)
                throw AssertionError("peeked past the end")
            } catch (e: EOFException) {
                assertEquals((virtual.size - tail + 5).toLong(), input.peekPosition)
            }
        }
        // Up to the end it goes; at the end there is nothing more
        input.advancePeekPosition(tail - 5)
        assertEquals(virtual.size.toLong(), input.peekPosition)
        assertFalse(input.advancePeekPosition(1, true))
        assertFalse(input.peekFully(ByteArray(1), 0, 1, true))
        assertEquals(virtual.size.toLong(), input.peekPosition)
        // The rest reads
        input.resetPeekPosition()
        input.skipFully(tail)
        assertFalse(input.skipFully(1, true))
        assertFalse(input.peekFully(ByteArray(1), 0, 1, true))
        assertEquals(C.RESULT_END_OF_INPUT, input.skip(1))
    }

    @Test
    fun aFileCutInsideAHeaderEndsThere() {
        val cut = physical.copyOf(192 * 5 + 2)
        val input = M2tsExtractorInput(input(cut, 0))
        assertEquals(188L * 5, input.length)
        val got = ByteArray(188 * 5)
        input.readFully(got, 0, got.size)
        assertArrayEquals(virtual.copyOf(188 * 5), got)
        assertFalse(input.readFully(ByteArray(1), 0, 1, true))
    }
}
