package com.limelight.local.dreamahost

import android.content.Context
import com.limelight.binding.video.DepthSource
import com.limelight.local.dreamahost.app.HostDepthSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reproduces and verifies fixes for the HOST -> LOCAL -> HOST staging buffer overflow crash
 * (`BufferOverflowException` in `HostDepthSource.estimate`), plus differing depth-map sizes,
 * stale buffer positions/limits, and undersized/corrupted frames.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HostDepthSourceTest {
    private var now = 0L
    private val clock = MonotonicClock { now }
    private val ptsMap = FramePtsMap()
    private val frames = VideoFrameLog()

    private fun depthFrame(
        id: Long,
        width: Int,
        height: Int,
        value: Int,
        receivedAt: Long = now,
    ) = DepthFrame(id, width, height, 0, 0, 0f, 255f, 0, ByteArray(width * height) { value.toByte() }, 0, 0, receivedAt)

    private fun readStagingFloats(buf: ByteBuffer, count: Int): FloatArray {
        val dup = buf.duplicate()
        dup.clear()
        val fb = dup.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val out = FloatArray(count)
        fb.get(out)
        return out
    }

    /**
     * Simulates TFLite's `Interpreter.run(inBuf, outBuf)` leaving `position == limit` on the shared
     * staging `ByteBuffer`s during both warmup in [initialize] and inference in [estimate], and
     * optionally running at a different internal model size resampled into the staging buffer.
     */
    private class TfliteLikeLocalDepthSource(
        private val fillValue: Float,
        private val leaveAtLimit: Boolean = true,
        private val internalWidth: Int = 4,
        private val internalHeight: Int = 4,
    ) : DepthSource {
        private var outputs: Array<ByteBuffer> = emptyArray()
        var initCount = 0
        var estimateCount = 0

        override fun initialize(
            context: Context,
            inputs: Array<ByteBuffer>,
            outputs: Array<ByteBuffer>,
        ): Boolean {
            initCount++
            this.outputs = outputs
            // Warmup + benchmark writes to outputs[0] and leaves position == limit, just like TFLite.
            writeAndExhaust(outputs[0], fillValue)
            return true
        }

        override fun estimate(pair: Int): Boolean {
            estimateCount++
            // Simulate an internal model of size internalWidth x internalHeight producing floats and
            // filling the shared staging output buffer, advancing position to limit.
            val internal = FloatArray(internalWidth * internalHeight) { fillValue }
            writeAndExhaust(outputs[pair], internal[0])
            return true
        }

        private fun writeAndExhaust(buf: ByteBuffer, value: Float) {
            buf.clear()
            buf.order(ByteOrder.nativeOrder())
            val floats = buf.capacity() / 4
            for (i in 0 until floats) {
                buf.putFloat(value)
            }
            if (!leaveAtLimit) {
                buf.clear()
            }
            // When leaveAtLimit is true, buf.position() == buf.limit() == buf.capacity(), matching TFLite.
        }

        override fun getLastInferenceMs(): Float = 12f
        override fun isGpuAccelerated(): Boolean = false
        override fun stageLabel(): String = "fake-local"
        override fun release() {}
    }

    @Test
    fun hostToLocalToHostWithDifferingMapSizesAndExhaustedStagingBuffersNeverOverflows() {
        val mapW = 8
        val mapH = 4
        val pixels = mapW * mapH
        val core = HostDepthCore(
            mapWidth = mapW,
            mapHeight = mapH,
            ptsMap = ptsMap,
            frames = frames,
            clock = clock,
            waitNs = 0L,
            sleepNs = { ns -> now += ns },
        )
        val local = TfliteLikeLocalDepthSource(
            fillValue = 0.75f,
            leaveAtLimit = true,
            internalWidth = 4,
            internalHeight = 4,
        )
        val source = HostDepthSource(core) { local }

        val inputs = Array(2) { ByteBuffer.allocateDirect(pixels * 3 * 4) }
        val outputs = Array(2) { ByteBuffer.allocateDirect(pixels * 4) }
        assertTrue(source.initialize(RuntimeEnvironment.getApplication(), inputs, outputs))

        var frameId = 0L
        fun runFrame(
            stepMs: Long,
            pair: Int,
            depthW: Int? = null,
            depthH: Int? = null,
            depthVal: Int = 180,
            gated: Boolean = false,
        ): Boolean {
            now += stepMs * NS_PER_MS
            frameId++
            val pts = ptsMap.ptsUs(frameId)
            frames.onQueued(frameId, expectsDepth = depthW != null, nowNs = now)
            if (depthW != null && depthH != null) {
                core.onDepthFrame(depthFrame(frameId, depthW, depthH, depthVal))
            }
            source.onPairFrame(pair, pts, gated)
            return source.estimate(pair)
        }

        // Phase 1: HOST mode with 6x3 Mac depth frames (different from 8x4 staging).
        for (i in 0 until 6) {
            assertTrue(runFrame(50, pair = i % 2, depthW = 6, depthH = 3, depthVal = 200, gated = true))
        }
        assertSame(HostDepthHealth.Source.HOST, core.source)
        assertSame(DepthShown.MAC, core.shown)
        assertEquals(0, local.initCount)
        assertEquals(200f, readStagingFloats(outputs[1], pixels)[0], 1e-3f)

        // Phase 2: Mac depth stops -> HOST -> LOCAL fallback.
        var switchedToLocal = false
        for (i in 0 until 40) {
            runFrame(50, pair = i % 2, depthW = null, depthH = null, gated = false)
            if (core.source == HostDepthHealth.Source.LOCAL) {
                switchedToLocal = true
                break
            }
        }
        assertTrue("expected fallback to LOCAL", switchedToLocal)
        assertEquals(1, local.initCount)
        assertTrue("on-device model must actually run instead of returning false on position==limit",
            local.estimateCount > 0)
        // Crossfade finishes to DEVICE (previously stuck in DEVICE_LOADING because duplicate() wasn't cleared).
        for (i in 0 until 12) {
            assertTrue(runFrame(50, pair = i % 2, depthW = null, depthH = null, gated = false))
        }
        assertSame(DepthShown.DEVICE, core.shown)
        assertEquals(0.75f, readStagingFloats(outputs[1], pixels)[0], 1e-5f)

        // Phase 3: Mac depth resumes with yet another size (12x6 -> larger than staging 8x4),
        // switching LOCAL -> HOST and turning gating back on.
        var returnedToHost = false
        var lastPair = 0
        for (i in 0 until 60) {
            lastPair = i % 2
            runFrame(50, pair = lastPair, depthW = 12, depthH = 6, depthVal = 120, gated = false)
            if (core.source == HostDepthHealth.Source.HOST) {
                returnedToHost = true
                break
            }
        }
        assertTrue("expected return to HOST", returnedToHost)
        // First gated HOST frames after switching back: previously threw BufferOverflowException here!
        for (i in 0 until 12) {
            lastPair = i % 2
            assertTrue(runFrame(50, pair = lastPair, depthW = 12, depthH = 6, depthVal = 120, gated = true))
        }
        assertSame(DepthShown.MAC, core.shown)
        val finalMap = readStagingFloats(outputs[lastPair], pixels)
        assertEquals(120f, finalMap[0], 1e-3f)
        assertEquals(120f, finalMap[pixels - 1], 1e-3f)
        // Staging buffers are left positioned at 0..capacity.
        for (buf in outputs) {
            assertEquals(0, buf.position())
            assertEquals(buf.capacity(), buf.limit())
        }
    }

    @Test
    fun stalePositionAndLimitOnStagingBufferAreClearedSafely() {
        val core = HostDepthCore(
            mapWidth = 4,
            mapHeight = 2,
            ptsMap = ptsMap,
            frames = frames,
            clock = clock,
            waitNs = 0L,
        )
        val source = HostDepthSource(core) { TfliteLikeLocalDepthSource(0.5f) }
        val inputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 3 * 4))
        val outputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 4))
        assertTrue(source.initialize(RuntimeEnvironment.getApplication(), inputs, outputs))

        // Corrupt position and limit on outputs[0] to simulate a third-party writer leaving 0 remaining.
        outputs[0].position(outputs[0].capacity())
        outputs[0].limit(outputs[0].capacity())

        val pts = ptsMap.ptsUs(1)
        frames.onQueued(1, expectsDepth = true, nowNs = now)
        core.onDepthFrame(depthFrame(1, width = 10, height = 5, value = 90))
        source.onPairFrame(0, pts, gated = true)

        assertTrue(source.estimate(0))
        assertEquals(90f, readStagingFloats(outputs[0], 8)[0], 1e-3f)
    }

    @Test
    fun undersizedStagingBufferIsRejectedWithoutThrowing() {
        val core = HostDepthCore(
            mapWidth = 8,
            mapHeight = 4,
            ptsMap = ptsMap,
            frames = frames,
            clock = clock,
            waitNs = 0L,
        )
        val source = HostDepthSource(core) { TfliteLikeLocalDepthSource(0.5f) }
        val inputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 3 * 4))
        val tooSmallOutputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 4))
        assertFalse(source.initialize(RuntimeEnvironment.getApplication(), inputs, tooSmallOutputs))
        // Even calling estimate() after a failed init must not throw.
        assertFalse(source.estimate(0))
    }

    @Test
    fun malformedDepthFrameDoesNotCrashDepthThread() {
        val core = HostDepthCore(
            mapWidth = 4,
            mapHeight = 2,
            ptsMap = ptsMap,
            frames = frames,
            clock = clock,
            waitNs = 0L,
        )
        val source = HostDepthSource(core) { TfliteLikeLocalDepthSource(0.5f) }
        val inputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 3 * 4))
        val outputs = arrayOf(ByteBuffer.allocateDirect(4 * 2 * 4))
        assertTrue(source.initialize(RuntimeEnvironment.getApplication(), inputs, outputs))

        val pts = ptsMap.ptsUs(1)
        frames.onQueued(1, expectsDepth = true, nowNs = now)
        // Truncated payload: declares 16x16 but supplies only 3 bytes.
        val bad = DepthFrame(1, 16, 16, 0, 0, 0f, 1f, 0, ByteArray(3), 0, 3, now)
        core.onDepthFrame(bad)
        assertFalse(core.fillFrom(bad, FloatArray(8)))
        source.onPairFrame(0, pts, gated = true)
        assertFalse(source.estimate(0))
    }
}
