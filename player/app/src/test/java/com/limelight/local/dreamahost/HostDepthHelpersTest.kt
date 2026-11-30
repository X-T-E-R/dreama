package com.limelight.local.dreamahost

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostDepthHelpersTest {
    private fun depth(id: Long) = DepthFrame(id, 2, 1, 0, 0, 0f, 1f, 0, byteArrayOf(0, 1), 0, 0, 0)

    @Test
    fun ringSelectsSameOrOlderNeverNewer() {
        val ring = DepthFrameRing(4)
        assertNull(ring.select(10))
        for (id in listOf(2L, 4L, 6L, 8L, 10L)) ring.put(depth(id))
        assertEquals(4, ring.size())
        assertNull("2 was evicted", ring.exact(2))
        assertEquals(6L, ring.select(6)?.frameId)
        assertEquals(6L, ring.select(7)?.frameId)
        assertEquals(10L, ring.select(99)?.frameId)
        assertNull("only newer depth available", ring.select(3))
        assertEquals(10L, ring.newest()?.frameId)
        // Out-of-order arrival is fine.
        ring.put(depth(9))
        assertEquals(9L, ring.select(9)?.frameId)
        assertNull(ring.exact(4))
        ring.clear()
        assertEquals(0, ring.size())
    }

    @Test
    fun waitForOwnDepthAtMost20ms() {
        val ring = DepthFrameRing()
        ring.put(depth(4))
        assertTrue(ring.shouldWait(6, true, 0, 19 * NS_PER_MS))
        assertFalse(ring.shouldWait(6, true, 0, 20 * NS_PER_MS))
        assertFalse("no depth announced", ring.shouldWait(6, false, 0, 0))
        ring.put(depth(6))
        assertFalse("already here", ring.shouldWait(6, true, 0, 0))
    }

    @Test
    fun healthFallsBackAfterSilencePlusGraceAndReturnsAfterTwoSeconds() {
        val h = HostDepthHealth()
        val ms = NS_PER_MS
        h.setDepthRequested(true, 0)
        h.onDepthFrame(0)
        assertNull(h.tick(400 * ms))
        assertNull("silent ≥ 500 ms: unhealthy, grace starts", h.tick(500 * ms))
        assertNull(h.tick(999 * ms))
        assertEquals(HostDepthHealth.Source.LOCAL, h.tick(1000 * ms))
        assertEquals(1000 * ms, h.switchedAtNs)
        // Healthy again: back to HOST only after 2 s of continuous health.
        h.onDepthFrame(1100 * ms)
        assertNull(h.tick(1100 * ms))
        for (t in 1200L..3000L step 100) {
            h.onDepthFrame(t * ms)
            assertNull("t=$t", h.tick(t * ms))
        }
        h.onDepthFrame(3100 * ms)
        assertEquals(HostDepthHealth.Source.HOST, h.tick(3100 * ms))
    }

    @Test
    fun healthFlapResetsTheTwoSecondTimer() {
        val h = HostDepthHealth()
        val ms = NS_PER_MS
        h.setDepthRequested(true, 0)
        h.onDisconnected(0)
        assertEquals("disconnect switches immediately", HostDepthHealth.Source.LOCAL, h.source)
        h.onConnected()
        h.onDepthFrame(10 * ms)
        assertNull(h.tick(10 * ms))
        h.onDepthFrame(1500 * ms)
        assertNull(h.tick(1500 * ms))
        h.onStatus(depthModelAvailable = false)
        assertNull(h.tick(1600 * ms))
        h.onStatus(depthModelAvailable = true)
        h.onDepthFrame(1700 * ms)
        assertNull(h.tick(1700 * ms))
        h.onDepthFrame(3600 * ms)
        assertNull("only 1.9 s healthy since the flap", h.tick(3600 * ms))
        h.onDepthFrame(3700 * ms)
        assertEquals(HostDepthHealth.Source.HOST, h.tick(3700 * ms))
    }

    @Test
    fun statusWithoutModelFallsBackEvenWhileFramesArrive() {
        val h = HostDepthHealth()
        val ms = NS_PER_MS
        h.setDepthRequested(true, 0)
        h.onStatus(depthModelAvailable = false)
        h.onDepthFrame(0)
        assertNull(h.tick(0))
        h.onDepthFrame(499 * ms)
        assertNull(h.tick(499 * ms))
        assertEquals(HostDepthHealth.Source.LOCAL, h.tick(500 * ms))
    }

    @Test
    fun notRequestedNeverSwitches() {
        val h = HostDepthHealth()
        assertNull(h.tick(10 * NS_PER_S))
        assertEquals(HostDepthHealth.Source.HOST, h.source)
        h.setDepthRequested(true, 10 * NS_PER_S)
        assertNull("silence counts from the request", h.tick(10 * NS_PER_S + 400 * NS_PER_MS))
    }

    @Test
    fun crossfadeEndpointsAreExact() {
        val a = floatArrayOf(0.1f, 0.5f, 0.9f, 2f)
        val b = floatArrayOf(10f, 20f, 30f, 40f)
        val ra = DepthRange.ofFloats(a, 0.0, 1.0)
        val rb = DepthRange.ofFloats(b, 0.0, 1.0)
        val out = FloatArray(4)
        DepthCrossfade.blend(a, ra, b, rb, 0f, out)
        assertArrayEquals(a, out, 0f)
        DepthCrossfade.blend(a, ra, b, rb, 1f, out)
        assertArrayEquals(b, out, 0f)
        // Midway, values sit between the two ranges and keep their order.
        DepthCrossfade.blend(a, ra, b, rb, 0.5f, out)
        for (i in 1 until 4) assertTrue(out[i] > out[i - 1])
        assertEquals((ra.lo + rb.lo) / 2, out[0], 1e-4f)
        assertEquals((ra.hi + rb.hi) / 2, out[3], 1e-4f)
        // A flat range does not divide by zero.
        val flat = DepthRange(1f, 1f)
        assertTrue(DepthCrossfade.blendValue(1f, flat, 5f, rb, 0.5f).isFinite())
    }

    @Test
    fun crossfadeTimeline() {
        val f = DepthCrossfade()
        assertNull(f.alpha(0))
        f.start(1000)
        assertEquals(0f, f.alpha(1000)!!, 0f)
        assertEquals(0.5f, f.alpha(1000 + 200 * NS_PER_MS)!!, 1e-6f)
        assertNull("done after 400 ms", f.alpha(1000 + 400 * NS_PER_MS))
        assertNull(f.alpha(1000 + 100 * NS_PER_MS))
        f.start(0); f.cancel()
        assertNull(f.alpha(1))
    }

    @Test
    fun quantizedPercentiles() {
        val q = ByteArray(1000) { (it % 256).toByte() }
        val r = DepthRange.ofQuantized(q, 0f, 255f)
        assertEquals(4f, r.lo, 0f)
        assertEquals(249f, r.hi, 0f) // 232 values ×4 + 18 ×3 > 0.98 × 999
        val flat = DepthRange.ofQuantized(ByteArray(10) { 7 }, 0f, 255f)
        assertEquals(DepthRange.EPS, flat.span, 0f)
    }
}
