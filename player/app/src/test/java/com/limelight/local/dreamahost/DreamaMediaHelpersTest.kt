package com.limelight.local.dreamahost

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The headset media helpers: frameId ↔ presentation time, Opus csd, the audio jitter buffer, Annex B. */
class DreamaMediaHelpersTest {

    // ---- FramePtsMap ----

    @Test
    fun ptsRoundTripsToTheSameFrameId() {
        val m = FramePtsMap()
        for (id in 1000L..1300L) {
            val pts = m.ptsUs(id)
            assertEquals(id, m.frameIdOf(pts))
        }
    }

    @Test
    fun ptsIsNeverZeroAndStepsByTenMs() {
        val m = FramePtsMap()
        val first = m.ptsUs(42)
        assertTrue(first > 0)
        assertEquals(first + 10_000, m.ptsUs(43))
        // A gap in frameIds (dropped frames) keeps the mapping exact.
        assertEquals(first + 10 * 10_000, m.ptsUs(52))
        assertEquals(52L, m.frameIdOf(first + 10 * 10_000))
    }

    @Test
    fun ptsSurvivesTheMatcherMicrosecondToNanosecondTrip() {
        // FrameMetadataMatcher matches pts × 1000 within 2 ms, then XrRenderer hands back the µs value.
        val m = FramePtsMap()
        val pts = m.ptsUs(7)
        val surfaceNs = pts * 1000
        assertEquals(7L, m.frameIdOf(surfaceNs / 1000))
    }

    @Test
    fun timesBetweenFramesOrBeforeTheEpochAreUnmatched() {
        val m = FramePtsMap()
        assertNull(m.frameIdOf(10_000))
        val pts = m.ptsUs(5)
        assertNull(m.frameIdOf(pts + 1))
        assertNull(m.frameIdOf(pts - 3_000))
        assertNull(m.frameIdOf(0))
    }

    @Test
    fun newEpochMovesPastEveryEarlierTimeAndForgetsOldFrames() {
        val m = FramePtsMap()
        val oldPts = m.ptsUs(900)
        m.ptsUs(901)
        m.newEpoch()
        // The reconnected stream restarts its frameIds.
        val fresh = m.ptsUs(0)
        assertTrue("new epoch at least 1 s past the old one", fresh >= oldPts + 10_000 + FramePtsMap.EPOCH_GAP_US)
        assertEquals(0L, m.frameIdOf(fresh))
        assertEquals(1L, m.frameIdOf(m.ptsUs(1)))
        // A frame of the old stream still in the pipeline maps to nothing (not to a new frameId).
        assertNull(m.frameIdOf(oldPts))
    }

    @Test(expected = IllegalArgumentException::class)
    fun stepMustExceedTheMatcherTolerance() {
        FramePtsMap(stepUs = 2_000)
    }

    // ---- OpusHead / OpusCsd ----

    private val realHead = byteArrayOf(
        'O'.code.toByte(), 'p'.code.toByte(), 'u'.code.toByte(), 's'.code.toByte(),
        'H'.code.toByte(), 'e'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(),
        1, 2, 0x38, 0x01, 0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0,
    )

    @Test
    fun opusHeadParsesLittleEndianFields() {
        val h = OpusHead.parse(realHead)!!
        assertEquals(1, h.version)
        assertEquals(2, h.channels)
        assertEquals(312, h.preSkip)
        assertEquals(48_000L, h.inputSampleRate)
        assertEquals(0, h.outputGainQ8)
        assertEquals(0, h.mappingFamily)
        assertEquals(6_500_000L, h.preSkipNs)
    }

    @Test
    fun opusHeadRejectsBadInput() {
        assertNull(OpusHead.parse(realHead.copyOf(18)))
        val badMagic = realHead.copyOf().also { it[0] = 'X'.code.toByte() }
        assertNull(OpusHead.parse(badMagic))
        val major1 = realHead.copyOf().also { it[8] = 0x10 }
        assertNull(OpusHead.parse(major1))
        val noChannels = realHead.copyOf().also { it[9] = 0 }
        assertNull(OpusHead.parse(noChannels))
    }

    @Test
    fun opusHeadBuildRoundTrips() {
        val b = OpusHead.build(2, preSkip = 312)
        assertEquals(19, b.size)
        assertArrayEquals(realHead, b)
    }

    @Test
    fun opusCsdKeepsTheMacHeadAndWritesLe64Nanoseconds() {
        val csd = OpusCsd.from(realHead, channels = 2)!!
        assertArrayEquals(realHead, csd.csd0)
        // 312 samples at 48 kHz = 6.5 ms = 6 500 000 ns = 0x632EA0
        assertArrayEquals(byteArrayOf(0xA0.toByte(), 0x2E, 0x63, 0, 0, 0, 0, 0), csd.csd1)
        // 80 ms seek pre-roll = 80 000 000 ns = 0x04C4B400
        assertArrayEquals(byteArrayOf(0x00, 0xB4.toByte(), 0xC4.toByte(), 0x04, 0, 0, 0, 0), csd.csd2)
    }

    @Test
    fun opusCsdSynthesisesAHeadWhenTheMacSentNone() {
        val csd = OpusCsd.from(ByteArray(0), channels = 2)!!
        val h = OpusHead.parse(csd.csd0)!!
        assertEquals(2, h.channels)
        assertEquals(0, h.preSkip)
        assertArrayEquals(ByteArray(8), csd.csd1)
        assertEquals(8, csd.csd2.size)
    }

    @Test
    fun le64IsLittleEndian() {
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), OpusCsd.le64(0x0807060504030201L))
    }

    // ---- AudioJitterBuffer ----

    private fun pkt(seq: Long) = AudioPacket(seq, seq * 10_000_000L, null, 480, byteArrayOf(seq.toByte()), 0)

    private fun seqOf(p: AudioJitterBuffer.Pop): Long = (p as AudioJitterBuffer.Pop.Packet).packet.streamSeq

    @Test
    fun jitterBufferPrimesThenPlaysInOrder() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 30 * NS_PER_MS)
        j.push(pkt(11))
        j.push(pkt(10))
        assertSame(AudioJitterBuffer.Pop.Empty, j.pop())
        j.push(pkt(12))
        assertEquals(10L, seqOf(j.pop()))
        assertEquals(11L, seqOf(j.pop()))
        assertEquals(12L, seqOf(j.pop()))
        // Ran dry: it primes again instead of playing one packet at a time.
        assertSame(AudioJitterBuffer.Pop.Empty, j.pop())
        j.push(pkt(13))
        assertSame(AudioJitterBuffer.Pop.Empty, j.pop())
    }

    @Test
    fun jitterBufferDropsLatePacketsAndDuplicates() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 10 * NS_PER_MS)
        assertTrue(j.push(pkt(5)))
        assertFalse(j.push(pkt(5)))
        assertEquals(5L, seqOf(j.pop()))
        assertFalse("already played past it", j.push(pkt(4)))
        assertEquals(1L, j.late)
    }

    @Test
    fun jitterBufferReportsAGapAndMovesOn() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 10 * NS_PER_MS)
        j.push(pkt(1))
        assertEquals(1L, seqOf(j.pop()))
        j.push(pkt(3))
        assertSame(AudioJitterBuffer.Pop.Gap, j.pop())
        assertEquals(3L, seqOf(j.pop()))
        assertEquals(1L, j.gaps)
        // The missing packet arriving afterwards is late.
        assertFalse(j.push(pkt(2)))
    }

    @Test
    fun jitterBufferTrimsTheOldestWhenFull() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 20 * NS_PER_MS, maxNs = 50 * NS_PER_MS)
        for (s in 0L until 8) j.push(pkt(s))
        assertEquals(5, j.size())
        assertEquals(3L, j.trimmed)
        assertEquals(3L, seqOf(j.pop()))
    }

    @Test
    fun jitterBufferTrimsAPersistentBacklog() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 20 * NS_PER_MS, maxNs = 100 * NS_PER_MS)
        for (s in 0L until 6) j.push(pkt(s))
        assertFalse(j.trimIfPersistentlyLarge(0))
        assertFalse(j.trimIfPersistentlyLarge(500 * NS_PER_MS))
        assertTrue(j.trimIfPersistentlyLarge(NS_PER_S))
        assertEquals(5, j.size())
        assertEquals(1L, seqOf(j.pop()))
    }

    // ---- AnnexB ----

    private fun hevcNal(type: Int, vararg body: Int) = byteArrayOf((type shl 1).toByte(), 1) + body.map { it.toByte() }

    private val sc4 = byteArrayOf(0, 0, 0, 1)
    private val sc3 = byteArrayOf(0, 0, 1)

    @Test
    fun hevcParameterSetsGoTogetherInCsd0() {
        val vps = hevcNal(AnnexB.HEVC_VPS, 0xAA)
        val sps = hevcNal(AnnexB.HEVC_SPS, 0xBB, 0xBC)
        val pps = hevcNal(AnnexB.HEVC_PPS, 0xCC)
        val idr = hevcNal(19, 0x11, 0x22, 0x33)
        val au = sc4 + vps + sc4 + sps + sc3 + pps + sc4 + idr
        val nals = AnnexB.split(au, hevc = true)
        assertEquals(listOf(32, 33, 34, 19), nals.map { it.type })
        val ps = AnnexB.parameterSets(au, hevc = true)!!
        assertArrayEquals(sc4 + vps + sc4 + sps + sc4 + pps, ps.csd0)
        assertNull(ps.csd1)
        assertTrue(ps.sameAs(AnnexB.parameterSets(au, true)))
        assertNull("a P frame carries none", AnnexB.parameterSets(sc4 + hevcNal(1, 0x44), true))
        assertNull("incomplete set", AnnexB.parameterSets(sc4 + sps + sc4 + pps + sc4 + idr, true))
    }

    @Test
    fun h264SplitsSpsAndPps() {
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)
        val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte())
        val au = sc4 + sps + sc4 + pps + sc4 + idr
        val ps = AnnexB.parameterSets(au, hevc = false)!!
        assertArrayEquals(sc4 + sps, ps.csd0)
        assertArrayEquals(sc4 + pps, ps.csd1)
        val other = AnnexB.parameterSets(sc4 + sps + sc4 + byteArrayOf(0x68, 0x01) + sc4 + idr, false)
        assertNotNull(other)
        assertFalse(ps.sameAs(other))
    }

    @Test
    fun aacLcConfigFor48kStereo() {
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), AacConfig.lc(48_000, 2))
        assertArrayEquals(byteArrayOf(0x12, 0x10), AacConfig.lc(44_100, 2))
        assertNull(AacConfig.lc(47_000, 2))
    }

    // ---- CodecInputSlots ----

    @Test
    fun inputIndicesNeverCarryOverToARestartedCodec() {
        val slots = CodecInputSlots()
        slots.restart(1)
        assertTrue(slots.offer(1, 0))
        assertTrue(slots.offer(1, 3))
        assertEquals(2, slots.size)
        // The codec restarts (a new keyframe's parameter sets, a codec error): generation 2.
        slots.restart(2)
        assertTrue(slots.isEmpty())
        // A late callback of the old codec offers its index: refused, it is not the new codec's to use.
        assertFalse(slots.offer(1, 5))
        assertNull(slots.poll())
        assertTrue(slots.offer(2, 7))
        assertEquals(7, slots.poll())
        assertNull(slots.poll())
        // Stopped (no codec): nothing is accepted from any earlier codec.
        slots.restart(3)
        assertFalse(slots.offer(2, 1))
        assertTrue(slots.isEmpty())
    }

    @Test
    fun staleOffersRacingARestartAreAllRefused() {
        repeat(50) { round ->
            val slots = CodecInputSlots()
            slots.restart(0)
            val start = java.util.concurrent.CountDownLatch(1)
            // The old codec's callback thread keeps offering while the media thread restarts.
            val old = Thread {
                start.await()
                repeat(2_000) { slots.offer(0, 1_000 + it) }
            }.apply { start() }
            start.countDown()
            slots.restart(1)
            old.join()
            assertTrue(slots.offer(1, round))
            val left = generateSequence { slots.poll() }.toList()
            assertEquals("only the new codec's index survives", listOf(round), left)
        }
    }
}
