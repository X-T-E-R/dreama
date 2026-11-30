package com.limelight.local.dreamahost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Picking the Mac depth for the frame on screen (exact frameId, short wait, never a newer one), and the
 * switch to the on-device model and back with a crossfade.
 */
class HostDepthCoreTest {
    private var now = 0L
    private val clock = MonotonicClock { now }
    private val ptsMap = FramePtsMap()
    private val frames = VideoFrameLog()
    private val sleeps = ArrayList<Long>()
    /** Runs on every wait step, after the clock moved. */
    private var onSleep: () -> Unit = {}

    private fun core(waitNs: Long = 20 * NS_PER_MS) = HostDepthCore(
        mapWidth = 4, mapHeight = 2, ptsMap = ptsMap, frames = frames, clock = clock, waitNs = waitNs,
        sleepNs = { ns -> sleeps += ns; now += ns; onSleep() },
    )

    private fun depth(id: Long, value: Int = id.toInt() and 0xFF, w: Int = 4, h: Int = 2, receivedAt: Long = now) =
        DepthFrame(id, w, h, 0, 0, 0f, 255f, 0, ByteArray(w * h) { value.toByte() }, 0, 0, receivedAt)

    private class FakeLocal(var value: Float = 0.25f, var loadOk: Boolean = true) : LocalDepthModel {
        var loads = 0
        var runs = 0
        override var loaded = false
        override fun ensureLoaded(): Boolean {
            loads++
            loaded = loadOk
            return loadOk
        }

        override fun run(out: FloatArray): Boolean {
            runs++
            out.fill(value)
            return true
        }
    }

    /** Registers frameIds from [first] in the pts map (as the decoder would on queueing them). */
    private fun queue(first: Long, last: Long, expectsDepth: Boolean = false) {
        for (id in first..last) {
            ptsMap.ptsUs(id)
            frames.onQueued(id, expectsDepth, now)
        }
    }

    @Test
    fun exactDepthWinsOverNewerAndOlder() {
        val c = core()
        queue(10, 14)
        for (id in 10L..14L) c.onDepthFrame(depth(id))
        assertEquals(12L, c.pickHost(ptsMap.ptsUs(12))!!.frameId)
        assertEquals(0L, c.lastHostLagFrames)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun withoutItsOwnDepthTheNewestOlderOneIsUsedNeverANewerOne() {
        val c = core()
        queue(10, 14)
        c.onDepthFrame(depth(10))
        c.onDepthFrame(depth(13))
        assertEquals(10L, c.pickHost(ptsMap.ptsUs(12))!!.frameId)
        assertEquals(2L, c.lastHostLagFrames)
        assertEquals(13L, c.pickHost(ptsMap.ptsUs(14))!!.frameId)
        assertEquals(1L, c.lastHostLagFrames)
        assertTrue("no frame announced depth: no wait", sleeps.isEmpty())
        // Older than every depth: nothing rather than a newer map.
        queue(15, 15)
        val c2 = core()
        c2.onDepthFrame(depth(14))
        assertNull(c2.pickHost(ptsMap.ptsUs(12)))
    }

    @Test
    fun aFrameThatAnnouncedDepthWaitsForItBriefly() {
        val c = core()
        queue(20, 22, expectsDepth = true)
        c.onDepthFrame(depth(21))
        frames.onShown(22, now)
        onSleep = { if (now >= 5 * NS_PER_MS) c.onDepthFrame(depth(22)) }
        val f = c.pickHost(ptsMap.ptsUs(22))!!
        assertEquals(22L, f.frameId)
        assertEquals(0L, c.lastHostLagFrames)
        assertTrue(now in 5 * NS_PER_MS..6 * NS_PER_MS)
    }

    @Test
    fun theWaitEndsAfterWaitNsWithTheNewestOlderDepth() {
        val c = core(waitNs = 20 * NS_PER_MS)
        queue(30, 32, expectsDepth = true)
        c.onDepthFrame(depth(31))
        frames.onShown(32, now)
        val f = c.pickHost(ptsMap.ptsUs(32))!!
        assertEquals(31L, f.frameId)
        assertTrue("waited the full 20 ms", now >= 20 * NS_PER_MS)
        assertTrue("and not much longer", now < 21 * NS_PER_MS)
    }

    @Test
    fun theWaitCountsFromWhenTheFrameWasShown() {
        val c = core()
        queue(40, 40, expectsDepth = true)
        c.onDepthFrame(depth(39))
        now = 50 * NS_PER_MS
        frames.onShown(40, 10 * NS_PER_MS)
        // Shown 40 ms ago: its depth is not coming in time, no wait at all.
        assertEquals(39L, c.pickHost(ptsMap.ptsUs(40))!!.frameId)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun cancellingEndsTheWait() {
        val c = core()
        queue(50, 50, expectsDepth = true)
        c.onDepthFrame(depth(49))
        frames.onShown(50, now)
        c.cancelled = { true }
        assertEquals(49L, c.pickHost(ptsMap.ptsUs(50))!!.frameId)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun anUnknownPresentationTimeGetsNoMacDepth() {
        val c = core()
        queue(60, 61)
        c.onDepthFrame(depth(60))
        assertNull(c.pickHost(ptsMap.ptsUs(61) + 1))
    }

    @Test
    fun resampleDequantisesAndScalesBilinearly() {
        val f = DepthFrame(1, 2, 1, 0, 0, 1f, 2f, 0, byteArrayOf(0, 0xFF.toByte()), 0, 0, 0)
        val out = FloatArray(4)
        HostDepthCore.resample(f, 4, 1, out)
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(1.25f, out[1], 1e-5f)
        assertEquals(1.75f, out[2], 1e-5f)
        assertEquals(2f, out[3], 1e-5f)
        val same = FloatArray(2)
        HostDepthCore.resample(f, 2, 1, same)
        assertEquals(1f, same[0], 1e-6f)
        assertEquals(2f, same[1], 1e-6f)
    }

    @Test
    fun estimateBuildsTheMacMapAndSkipsAnUnchangedOne() {
        val c = core()
        val local = FakeLocal()
        queue(1, 3)
        c.onDepthFrame(depth(1, value = 100))
        val out = FloatArray(8)
        assertTrue(c.estimate(ptsMap.ptsUs(1), out, local))
        assertEquals(100f, out[0], 1e-4f)
        assertSame(DepthShown.MAC, c.shown)
        // Frame 2 has no depth of its own and 1 is already uploaded: no new map.
        assertFalse(c.estimate(ptsMap.ptsUs(2), out, local))
        assertEquals("the on-device model is not touched while the Mac is healthy", 0, local.loads)
    }

    @Test
    fun macSilenceSwitchesToTheDeviceModelWithACrossfadeAndBack() {
        val c = core()
        val local = FakeLocal(value = 0.5f)
        val out = FloatArray(8)
        var id = 0L
        fun step(ms: Long, withDepth: Boolean): Boolean {
            now += ms * NS_PER_MS
            id++
            queue(id, id)
            if (withDepth) c.onDepthFrame(depth(id, value = 200))
            return c.estimate(ptsMap.ptsUs(id), out, local)
        }

        // Healthy: Mac depth, no on-device model.
        repeat(10) { step(50, true) }
        assertSame(HostDepthHealth.Source.HOST, c.source)
        assertEquals(0, local.loads)

        // Mac depth stops: 500 ms of silence, then 500 ms of grace, then the switch.
        var switchedAt = -1L
        for (i in 0 until 30) {
            step(50, false)
            if (c.source == HostDepthHealth.Source.LOCAL) {
                switchedAt = now; break
            }
        }
        assertTrue("switched to the device", switchedAt > 0)
        assertEquals(1, local.loads)
        assertSame("first device map fades from the last Mac map", DepthShown.CROSSFADE, c.shown)
        assertEquals("alpha 0: still the Mac map", 200f, out[0], 1e-3f)
        step(200, false)
        assertSame(DepthShown.CROSSFADE, c.shown)
        assertTrue(out[0] < 200f && out[0] > 0.5f)
        step(250, false)
        assertSame(DepthShown.DEVICE, c.shown)
        assertEquals(0.5f, out[0], 1e-6f)

        // Mac depth returns: 2 s healthy before going back.
        var backAt = -1L
        for (i in 0 until 60) {
            step(50, true)
            if (c.source == HostDepthHealth.Source.HOST) {
                backAt = now; break
            }
        }
        assertTrue(backAt > 0)
        assertSame(DepthShown.CROSSFADE, c.shown)
        step(450, true)
        assertSame(DepthShown.MAC, c.shown)
        assertEquals(200f, out[0], 1e-3f)
        assertEquals("the model stays loaded", 1, local.loads)
    }

    @Test
    fun aDisconnectSwitchesToTheDeviceAtOnce() {
        val c = core()
        val local = FakeLocal()
        val out = FloatArray(8)
        queue(1, 2)
        c.onDepthFrame(depth(1))
        assertTrue(c.estimate(ptsMap.ptsUs(1), out, local))
        c.connected = false
        now += 10 * NS_PER_MS
        c.estimate(ptsMap.ptsUs(2), out, local)
        assertSame(HostDepthHealth.Source.LOCAL, c.source)
        assertEquals(1, local.loads)
        assertSame("fades from the last Mac map", DepthShown.CROSSFADE, c.shown)
    }

    @Test
    fun noModelOnTheMacFallsBackToo() {
        val c = core()
        val local = FakeLocal()
        val out = FloatArray(8)
        var id = 0L
        c.hostModelAvailable = false
        repeat(20) {
            now += 50 * NS_PER_MS
            id++
            queue(id, id)
            c.estimate(ptsMap.ptsUs(id), out, local)
        }
        assertSame(HostDepthHealth.Source.LOCAL, c.source)
    }

    @Test
    fun aModelThatCannotLoadProducesNoMapSoTheLastOneStays() {
        val c = core()
        val local = FakeLocal(loadOk = false)
        val out = FloatArray(8)
        queue(1, 1)
        c.connected = false
        assertFalse(c.estimate(ptsMap.ptsUs(1), out, local))
        assertSame(DepthShown.DEVICE_LOADING, c.shown)
    }

    @Test
    fun resetStreamDropsOldMacDepth() {
        val c = core()
        queue(1, 2)
        c.onDepthFrame(depth(1))
        c.resetStream()
        assertNull(c.pickHost(ptsMap.ptsUs(2)))
        assertEquals(0, c.ring.size())
    }
}
