package com.limelight.local.dreamahost.app

import android.content.Context
import com.limelight.LimeLog
import com.limelight.binding.video.DepthSource
import com.limelight.local.dreamahost.HostDepthCore
import com.limelight.local.dreamahost.LocalDepthModel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.function.Supplier

/**
 * The renderer's [DepthSource] for a Dreama Host stream: Mac depth matched to the frame each pair was
 * captured from, with the on-device model as fallback ([HostDepthCore] decides). Runs on the renderer's
 * depth thread; the on-device model is built and initialised there, on first need, with the same staging
 * buffers, so it reads the pair's RGB input like it would without this source.
 */
class HostDepthSource(
    private val core: HostDepthCore,
    private val localModel: Supplier<DepthSource>,
) : DepthSource {
    private var context: Context? = null
    private var inputs: Array<ByteBuffer> = emptyArray()
    private var outputs: Array<ByteBuffer> = emptyArray()
    private val pairPts = LongArray(MAX_PAIRS)
    private val pairGated = BooleanArray(MAX_PAIRS)
    private var currentPair = 0
    private val map = FloatArray(core.mapWidth * core.mapHeight)
    @Volatile private var lastMs = 0f

    private var local: DepthSource? = null
    private var localFailed = false
    private var loggedStagingMismatch = false
    private var loggedLocalStagingMismatch = false

    /**
     * Full-capacity native-order [FloatBuffer] view of [buf], regardless of any stale position or limit
     * left behind by a prior TFLite run on the same staging buffer.
     */
    private fun floatView(buf: ByteBuffer): FloatBuffer {
        val dup = buf.duplicate()
        dup.clear()
        return dup.order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    private fun clearStaging() {
        for (b in inputs) b.clear()
        for (b in outputs) b.clear()
    }

    private val local0 = object : LocalDepthModel {
        override val loaded: Boolean get() = local != null

        override fun ensureLoaded(): Boolean {
            if (local != null) return true
            if (localFailed) return false
            val ctx = context ?: return false
            val loadStart = System.nanoTime()
            val m = try {
                localModel.get()
            } catch (e: RuntimeException) {
                LimeLog.warning("depth3d: dreama-host: on-device depth model unavailable: $e")
                localFailed = true
                return false
            }
            val initOk = try {
                m.initialize(ctx, inputs, outputs)
            } catch (e: RuntimeException) {
                LimeLog.warning("depth3d: dreama-host: on-device depth model init failed: $e")
                false
            }
            // Warmup/benchmark inside MidasDepthSource.initialize() advances position to limit on outputs[0].
            clearStaging()
            if (!initOk) {
                LimeLog.warning("depth3d: dreama-host: on-device depth model did not load")
                m.release()
                localFailed = true
                return false
            }
            local = m
            LimeLog.info("depth3d: dreama-host: on-device depth model loaded in " +
                "${(System.nanoTime() - loadStart) / 1_000_000} ms (${m.stageLabel()})")
            return true
        }

        override fun run(out: FloatArray): Boolean {
            val m = local ?: return false
            val pair = currentPair
            if (pair < 0 || pair >= outputs.size) return false
            val ran = try {
                m.estimate(pair)
            } catch (e: RuntimeException) {
                LimeLog.warning("depth3d: dreama-host: on-device depth inference failed: $e")
                outputs[pair].clear()
                return false
            }
            if (!ran) return false
            val buf = outputs[pair]
            val fb = floatView(buf)
            if (fb.remaining() < out.size) {
                if (!loggedLocalStagingMismatch) {
                    loggedLocalStagingMismatch = true
                    LimeLog.severe(
                        "depth3d: dreama-host: local depth staging pair $pair holds ${fb.remaining()} floats " +
                            "(${buf.capacity()} bytes), need ${out.size} (${core.mapWidth}x${core.mapHeight}); " +
                            "ignoring map"
                    )
                }
                buf.clear()
                return false
            }
            loggedLocalStagingMismatch = false
            fb.get(out, 0, out.size)
            buf.clear()
            return true
        }
    }

    override fun initialize(context: Context, inputs: Array<ByteBuffer>, outputs: Array<ByteBuffer>): Boolean {
        val pairs = minOf(inputs.size, outputs.size, MAX_PAIRS)
        if (pairs == 0) return false
        for (i in 0 until pairs) {
            inputs[i].clear()
            inputs[i].order(ByteOrder.nativeOrder())
            outputs[i].clear()
            outputs[i].order(ByteOrder.nativeOrder())
            if (outputs[i].capacity() < map.size * 4) {
                LimeLog.severe("depth3d: dreama-host: depth staging is ${outputs[i].capacity()} bytes, " +
                    "not a ${core.mapWidth}x${core.mapHeight} map's")
                return false
            }
        }
        this.context = context.applicationContext
        this.inputs = Array(pairs) { inputs[it] }
        this.outputs = Array(pairs) { outputs[it] }
        loggedStagingMismatch = false
        loggedLocalStagingMismatch = false
        LimeLog.info("depth3d: dreama-host: Mac depth into a ${core.mapWidth}x${core.mapHeight} map")
        return true
    }

    override fun onPairFrame(pair: Int, presentationTimeUs: Long) = onPairFrame(pair, presentationTimeUs, false)

    override fun onPairFrame(pair: Int, presentationTimeUs: Long, gated: Boolean) {
        if (pair in pairPts.indices) {
            pairPts[pair] = presentationTimeUs
            pairGated[pair] = gated
        }
    }

    private fun writeToStaging(pair: Int, src: FloatArray): Boolean {
        val buf = outputs[pair]
        val fb = floatView(buf)
        if (fb.remaining() < src.size) {
            if (!loggedStagingMismatch) {
                loggedStagingMismatch = true
                LimeLog.severe(
                    "depth3d: dreama-host: depth staging pair $pair holds ${fb.remaining()} floats " +
                        "(${buf.capacity()} bytes), need ${src.size} (${core.mapWidth}x${core.mapHeight}); " +
                        "dropping map instead of overflowing"
                )
            }
            return false
        }
        loggedStagingMismatch = false
        fb.put(src, 0, src.size)
        buf.clear()
        return true
    }

    override fun estimate(pair: Int): Boolean {
        if (pair < 0 || pair >= outputs.size) return false
        val start = System.nanoTime()
        currentPair = pair
        val ok = try {
            core.estimate(pairPts[pair], map, local0, gated = pairGated[pair])
        } catch (e: RuntimeException) {
            LimeLog.warning("depth3d: dreama-host: depth map build failed: $e")
            false
        }
        val wrote = ok && writeToStaging(pair, map)
        lastMs = (System.nanoTime() - start) / 1e6f
        return wrote
    }

    override fun getLastInferenceMs(): Float = lastMs

    override fun isGpuAccelerated(): Boolean = local?.isGpuAccelerated ?: false

    override fun stageLabel(): String = local?.let { "Mac depth + on-device " + it.stageLabel() } ?: "Mac depth"

    override fun release() {
        local?.release()
        local = null
    }

    companion object {
        private const val MAX_PAIRS = 8
    }
}
