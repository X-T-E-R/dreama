package com.limelight.local.dreamahost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 逐帧 depth helpers: hold bound, sound delay, jitter-buffer extra delay, gating decision. */
class GatedDepthTest {
    private val frame60 = NS_PER_S / 60

    // ---- Hold bound ----

    @Test
    fun boundStartsAtTwoFramesUntilEnoughLags() {
        val e = HoldBoundEstimator(frame60)
        assertEquals(2 * frame60, e.boundNs)
        repeat(7) { e.add(5 * NS_PER_MS) }
        assertNull(e.medianLagNs())
        assertEquals(2 * frame60, e.boundNs)
        e.add(5 * NS_PER_MS)
        assertEquals(5 * NS_PER_MS, e.medianLagNs())
        assertEquals(5 * NS_PER_MS + frame60, e.boundNs)
    }

    @Test
    fun boundIsMedianPlusOneFrameClamped() {
        val e = HoldBoundEstimator(frame60)
        // Median of a skewed set: outliers do not move it
        repeat(20) { e.add(10 * NS_PER_MS) }
        repeat(12) { e.add(90 * NS_PER_MS) }
        assertEquals(10 * NS_PER_MS + frame60, e.boundNs)
        // Ready before arrival (negative) or tiny: never below one frame
        val low = HoldBoundEstimator(frame60)
        repeat(32) { low.add(-3 * NS_PER_MS) }
        assertEquals(frame60, low.boundNs)
        // Very late depth: capped at 60 ms
        val high = HoldBoundEstimator(frame60)
        repeat(32) { high.add(200 * NS_PER_MS) }
        assertEquals(60 * NS_PER_MS, high.boundNs)
        // At 10 fps one frame is above the cap: the frame wins
        val slow = HoldBoundEstimator(100 * NS_PER_MS)
        assertEquals(100 * NS_PER_MS, slow.boundNs)
    }

    @Test
    fun boundFollowsOnlyTheLast32Lags() {
        val e = HoldBoundEstimator(frame60)
        repeat(32) { e.add(40 * NS_PER_MS) }
        assertEquals(40 * NS_PER_MS + frame60, e.boundNs)
        repeat(32) { e.add(4 * NS_PER_MS) }
        assertEquals(4 * NS_PER_MS + frame60, e.boundNs)
    }

    @Test
    fun boundLogIsRateLimitedTo5s() {
        val e = HoldBoundEstimator(frame60)
        assertNotNull(e.takeLogLine(0))
        assertNull("unchanged", e.takeLogLine(NS_PER_S))
        repeat(32) { e.add(20 * NS_PER_MS) }
        assertNull("changed, but within 5 s of the last line", e.takeLogLine(3 * NS_PER_S))
        val line = e.takeLogLine(5 * NS_PER_S)
        assertNotNull(line)
        assertTrue(line, line!!.startsWith("depth hold bound 36.7 ms (median depth lag 20.0 ms"))
        repeat(32) { e.add(30 * NS_PER_MS) }
        assertNull(e.takeLogLine(9 * NS_PER_S))
        assertNotNull(e.takeLogLine(10 * NS_PER_S))
        assertNull("unchanged", e.takeLogLine(20 * NS_PER_S))
    }

    // ---- Sound delay ----

    @Test
    fun audioDelayRoundsTo10msCapsAndWaits2s() {
        val a = AudioDelayController()
        assertNull("nothing held", a.update(3 * NS_PER_MS, 0))
        assertEquals(10 * NS_PER_MS, a.update(14 * NS_PER_MS, 0))
        assertNull("too soon", a.update(26 * NS_PER_MS, NS_PER_S))
        assertNull("same step", a.update(12 * NS_PER_MS, 3 * NS_PER_S))
        assertEquals(30 * NS_PER_MS, a.update(26 * NS_PER_MS, 3 * NS_PER_S))
        assertEquals(60 * NS_PER_MS, a.update(500 * NS_PER_MS, 5 * NS_PER_S))
        assertEquals("gating off: back to none", 0L, a.update(0, 8 * NS_PER_S))
        assertEquals(0L, a.appliedNs)
    }

    // ---- Jitter buffer extra delay ----

    private fun pkt(seq: Long) = AudioPacket(seq, seq * 10_000_000L, null, 480, byteArrayOf(seq.toByte()), 0)

    private fun seqOf(p: AudioJitterBuffer.Pop): Long = (p as AudioJitterBuffer.Pop.Packet).packet.streamSeq

    @Test
    fun extraDelayPlaysSilenceThenTheSameSound() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 20 * NS_PER_MS)
        j.push(pkt(1)); j.push(pkt(2))
        assertEquals(1L, seqOf(j.pop()))
        j.setExtraDelayNs(30 * NS_PER_MS)
        assertEquals(30 * NS_PER_MS, j.extraDelayNs)
        // Three packets of silence while sound queues behind, then on in order
        j.push(pkt(3))
        repeat(3) { assertSame(AudioJitterBuffer.Pop.Gap, j.pop()) }
        assertEquals(2L, seqOf(j.pop()))
        assertEquals(3L, seqOf(j.pop()))
        assertEquals("inserted silence is not a network gap", 0L, j.gaps)
    }

    @Test
    fun extraDelayShrinkDropsTheOldest() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 10 * NS_PER_MS)
        j.setExtraDelayNs(30 * NS_PER_MS)
        // Priming waits for the whole delay, so no extra silence afterwards
        for (s in 1L..3L) j.push(pkt(s))
        assertSame(AudioJitterBuffer.Pop.Empty, j.pop())
        j.push(pkt(4))
        assertEquals(1L, seqOf(j.pop()))
        j.setExtraDelayNs(10 * NS_PER_MS)
        // 2 packets fewer: 2 and 3 go, 4 plays
        assertEquals(4L, seqOf(j.pop()))
        assertEquals(2L, j.trimmed)
        // Shrinking while silence is still owed cancels the silence first
        j.setExtraDelayNs(40 * NS_PER_MS)
        j.setExtraDelayNs(30 * NS_PER_MS)
        j.push(pkt(5))
        repeat(2) { assertSame(AudioJitterBuffer.Pop.Gap, j.pop()) }
        assertEquals(5L, seqOf(j.pop()))
        assertEquals(2L, j.trimmed)
    }

    @Test
    fun extraDelayRaisesTheTrimThreshold() {
        val j = AudioJitterBuffer(frameNs = 10 * NS_PER_MS, targetNs = 10 * NS_PER_MS, maxNs = 40 * NS_PER_MS)
        j.setExtraDelayNs(30 * NS_PER_MS)
        for (s in 1L..7L) j.push(pkt(s))
        assertEquals("max grows by the extra too", 7, j.size())
        assertFalse(j.trimIfPersistentlyLarge(0))
        assertFalse("8 packets would be twice the target", j.trimIfPersistentlyLarge(2 * NS_PER_S))
    }

    // ---- Gating decision ----

    @Test
    fun gatingOnlyWithExactModeMacDepthAndNoCrossfade() {
        val host = HostDepthHealth.Source.HOST
        assertTrue(gatingWanted(DreamaDepthAlign.EXACT, true, host, DepthShown.MAC))
        assertTrue(gatingWanted(DreamaDepthAlign.EXACT, true, host, DepthShown.NONE))
        assertFalse(gatingWanted(DreamaDepthAlign.LOW_LATENCY, true, host, DepthShown.MAC))
        assertFalse(gatingWanted(DreamaDepthAlign.EXACT, false, host, DepthShown.MAC))
        assertFalse(gatingWanted(DreamaDepthAlign.EXACT, true, HostDepthHealth.Source.LOCAL, DepthShown.DEVICE))
        assertFalse(gatingWanted(DreamaDepthAlign.EXACT, true, host, DepthShown.CROSSFADE))
    }

    // ---- On-device check of the ring (the ring itself: test_depthalign.c, test_gated_replay.c) ----

    private fun status(state: Int, slots: Long = 8, inUse: Long = 1, presented: Long = 0) =
        longArrayOf(state.toLong(), slots, inUse, presented)

    @Test
    fun ringCheckSaysActiveOnceFramesArePresented() {
        val c = GatedRingCheck()
        assertNull(c.step(null))
        assertNull("before the depth model is up", c.step(status(XrRendererStates.WAITING, slots = 0, inUse = 0)))
        assertNull("depth not flowing yet", c.step(status(XrRendererStates.READY, inUse = 0)))
        assertNull("in use, nothing presented yet", c.step(status(XrRendererStates.ACTIVE)))
        val line = c.step(status(XrRendererStates.ACTIVE, presented = 12))
        assertNotNull(line)
        assertFalse(line!!.error)
        assertTrue(line.text, line.text.contains("8 slots"))
        assertEquals(GatedRingCheck.Verdict.ACTIVE, c.verdict)
        assertNull("said once", c.step(status(XrRendererStates.ACTIVE, presented = 400)))
        assertNull("3D off: still in place", c.step(status(XrRendererStates.READY, inUse = 0, presented = 400)))
        assertFalse(c.failed)
    }

    @Test
    fun ringCheckFlagsARingThatWasNotPlanned() {
        // What the first device build did: the gate set after nativeInit, the ring planned without it
        val c = GatedRingCheck()
        val line = c.step(status(XrRendererStates.MISSING, slots = 0, inUse = 0))
        assertNotNull(line)
        assertTrue(line!!.error)
        assertTrue(line.text, line.text.contains("NOT in place"))
        assertTrue(c.failed)
        assertNull("said once", c.step(status(XrRendererStates.MISSING, slots = 0, inUse = 0)))

        val big = GatedRingCheck()
        val l2 = big.step(status(XrRendererStates.OVER_CAP, slots = 0, inUse = 0))
        assertTrue(l2!!.error)
        assertTrue(l2.text, l2.text.contains("VRAM"))
        assertEquals(GatedRingCheck.Verdict.OVER_CAP, big.verdict)
        assertTrue(big.failed)
    }

    @Test
    fun ringCheckFlagsARendererStartedWithoutTheGate() {
        // 逐帧 asked for (the player steps the check only then), the renderer reads OFF: a late
        // setLiveDepthGate, which XrRenderer now ignores, or a gate that never reached nativeInit
        val c = GatedRingCheck()
        val line = c.step(status(XrRendererStates.OFF, slots = 0, inUse = 0))
        assertNotNull(line)
        assertTrue(line!!.error)
        assertTrue(line.text, line.text.contains("NOT in place") && line.text.contains("without the gate"))
        assertEquals(GatedRingCheck.Verdict.NOT_IN_PLACE, c.verdict)
        assertTrue(c.failed)
    }

    @Test
    fun ringCheckTellsAGlFailureFromTheVramCap() {
        val c = GatedRingCheck()
        val line = c.step(status(XrRendererStates.GL_FAILED, slots = 8, inUse = 0))
        assertNotNull(line)
        assertTrue(line!!.error)
        assertTrue(line.text, line.text.contains("GL"))
        assertFalse(line.text, line.text.contains("VRAM"))
        assertEquals(GatedRingCheck.Verdict.GL_FAILED, c.verdict)
        assertTrue(c.failed)
        val labels = GatedDepthWindow.Labels("逐帧", "等过", "回退", "无深度", "等待", notInPlace = "没有生效",
            overCap = "超出上限", glFailed = "没有建好")
        assertEquals("没有建好", labels.ringLine(GatedRingCheck.Verdict.GL_FAILED))
        assertEquals("超出上限", labels.ringLine(GatedRingCheck.Verdict.OVER_CAP))
        assertEquals("没有生效", labels.ringLine(GatedRingCheck.Verdict.NOT_IN_PLACE))
        assertNull(labels.ringLine(GatedRingCheck.Verdict.ACTIVE))
        assertNull(labels.ringLine(GatedRingCheck.Verdict.PENDING))
    }

    @Test
    fun ringCheckStatesMatchTheRenderer() {
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_ACTIVE, GatedRingCheck.STATE_ACTIVE)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_MISSING, GatedRingCheck.STATE_MISSING)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_OVER_CAP, GatedRingCheck.STATE_OVER_CAP)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_OFF, GatedRingCheck.STATE_OFF)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_GL_FAILED, GatedRingCheck.STATE_GL_FAILED)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_OFF, XrRendererStates.OFF)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_WAITING, XrRendererStates.WAITING)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_READY, XrRendererStates.READY)
        assertEquals(com.limelight.binding.video.XrRenderer.GATED_RING_GL_FAILED, XrRendererStates.GL_FAILED)
    }

    /** XrRenderer.GATED_RING_* without loading the renderer's class for every case. */
    private object XrRendererStates {
        const val OFF = 0
        const val WAITING = 1
        const val READY = 2
        const val ACTIVE = 3
        const val MISSING = 4
        const val OVER_CAP = 5
        const val GL_FAILED = 6
    }
}
