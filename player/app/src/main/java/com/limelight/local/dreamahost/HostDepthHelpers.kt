package com.limelight.local.dreamahost

/**
 * The most recent Mac depth frames, for matching against the frame on screen (spec "头显的深度回退"):
 * the depth with the same frameId if present, otherwise the newest one with frameId ≤ the displayed
 * frame — never a newer one. Bounded ([capacity]); thread-safe (media thread writes, render thread reads).
 */
class DepthFrameRing(private val capacity: Int = 8) {
    private val frames = java.util.TreeMap<Long, DepthFrame>()

    init {
        require(capacity >= 1)
    }

    @Synchronized
    fun put(frame: DepthFrame) {
        frames[frame.frameId] = frame
        while (frames.size > capacity) frames.pollFirstEntry()
    }

    /** Best depth for [displayedFrameId], or null when every stored depth is newer than the frame. */
    @Synchronized
    fun select(displayedFrameId: Long): DepthFrame? = frames.floorEntry(displayedFrameId)?.value

    @Synchronized
    fun exact(frameId: Long): DepthFrame? = frames[frameId]

    @Synchronized
    fun newest(): DepthFrame? = frames.lastEntry()?.value

    @Synchronized
    fun clear() = frames.clear()

    @Synchronized
    fun size(): Int = frames.size

    /**
     * Whether to hold the frame briefly for its own depth: it announced one (frameFlags.bit3), that depth
     * is not here yet, and the frame has waited less than [waitNs] (reference 20 ms).
     */
    fun shouldWait(displayedFrameId: Long, expectsDepth: Boolean, frameReadyNs: Long, nowNs: Long,
                   waitNs: Long = 20 * NS_PER_MS): Boolean =
        expectsDepth && exact(displayedFrameId) == null && nowNs - frameReadyNs < waitNs
}

/**
 * Mac-depth health and the switch to the on-device model (spec "头显的深度回退"):
 *
 * - unhealthy = depth requested but nothing received for [silenceNs] (500 ms), or STATUS says the model
 *   is unavailable;
 * - unhealthy for [toFallbackNs] (500 ms) → [Source.LOCAL]; a disconnect switches immediately;
 * - healthy again for [toHostNs] (2 s) → [Source.HOST].
 *
 * While depth is not requested (2D mode, depth paused) the source does not change. Every switch
 * reports its time so the caller can start a [DepthCrossfade]. Not thread-safe: drive it from one thread.
 */
class HostDepthHealth(
    private val silenceNs: Long = 500 * NS_PER_MS,
    private val toFallbackNs: Long = 500 * NS_PER_MS,
    private val toHostNs: Long = 2 * NS_PER_S,
) {
    enum class Source { HOST, LOCAL }

    var source: Source = Source.HOST
        private set
    /** Time of the last switch, or null if it never switched. */
    var switchedAtNs: Long? = null
        private set

    private var requested = false
    private var modelAvailable = true
    private var connected = true
    private var lastDepthNs = Long.MIN_VALUE
    private var requestedSinceNs = 0L
    private var unhealthySinceNs: Long? = null
    private var healthySinceNs: Long? = null

    fun setDepthRequested(value: Boolean, nowNs: Long) {
        if (value && !requested) requestedSinceNs = nowNs
        requested = value
    }

    fun onDepthFrame(nowNs: Long) {
        lastDepthNs = nowNs
    }

    fun onStatus(depthModelAvailable: Boolean) {
        modelAvailable = depthModelAvailable
    }

    fun onDisconnected(nowNs: Long) {
        connected = false
        if (source != Source.LOCAL) switchTo(Source.LOCAL, nowNs)
        healthySinceNs = null
    }

    fun onConnected() {
        connected = true
    }

    /** Re-evaluates; returns the new source when it switched at [nowNs], else null. */
    fun tick(nowNs: Long): Source? {
        if (!requested) {
            unhealthySinceNs = null; healthySinceNs = null
            return null
        }
        val since = if (lastDepthNs == Long.MIN_VALUE) requestedSinceNs else maxOf(lastDepthNs, requestedSinceNs)
        val healthy = connected && modelAvailable && nowNs - since < silenceNs
        if (healthy) {
            unhealthySinceNs = null
            if (source == Source.LOCAL) {
                val start = healthySinceNs ?: nowNs.also { healthySinceNs = it }
                if (nowNs - start >= toHostNs) return switchTo(Source.HOST, nowNs)
            }
        } else {
            healthySinceNs = null
            if (source == Source.HOST) {
                // The silence itself counts from the last depth; the 500 ms grace starts once it is unhealthy.
                val start = unhealthySinceNs ?: nowNs.also { unhealthySinceNs = it }
                if (!connected || nowNs - start >= toFallbackNs) return switchTo(Source.LOCAL, nowNs)
            }
        }
        return null
    }

    private fun switchTo(s: Source, nowNs: Long): Source {
        source = s
        switchedAtNs = nowNs
        unhealthySinceNs = null
        healthySinceNs = null
        return s
    }
}

/** A 2 %–98 % range used to normalise a depth source. */
data class DepthRange(val lo: Float, val hi: Float) {
    val span: Float get() = if (hi - lo > EPS) hi - lo else EPS

    companion object {
        const val EPS = 1e-6f

        /** Percentile range of quantised samples (histogram; no allocation beyond 256 ints). */
        fun ofQuantized(q: ByteArray, lo: Float, hi: Float, pLo: Double = 0.02, pHi: Double = 0.98): DepthRange {
            val hist = IntArray(256)
            for (b in q) hist[b.toInt() and 0xFF]++
            val a = percentileBin(hist, q.size, pLo)
            val b = percentileBin(hist, q.size, pHi)
            val scale = (hi - lo) / 255f
            return DepthRange(lo + a * scale, lo + b * scale)
        }

        /** Percentile range of float samples (sorts a copy; meant for the 400 ms crossfade only). */
        fun ofFloats(v: FloatArray, pLo: Double = 0.02, pHi: Double = 0.98): DepthRange {
            if (v.isEmpty()) return DepthRange(0f, 1f)
            val s = v.copyOf().also { it.sort() }
            val i = ((s.size - 1) * pLo).toInt().coerceIn(0, s.size - 1)
            val j = ((s.size - 1) * pHi).toInt().coerceIn(0, s.size - 1)
            return DepthRange(s[i], s[j])
        }

        private fun percentileBin(hist: IntArray, n: Int, p: Double): Int {
            if (n == 0) return 0
            val target = (n - 1) * p
            var acc = 0
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc > target) return i
            }
            return 255
        }
    }
}

/**
 * The 400 ms source-switch crossfade in normalised space (spec "头显的深度回退"): each side is mapped to
 * 0..1 by its own 2 %/98 % range, mixed linearly in time, and mapped back through a range that moves
 * linearly from the old range to the new one. At alpha 0 the output is exactly A; at alpha 1 exactly B.
 */
class DepthCrossfade(private val durationNs: Long = 400 * NS_PER_MS) {
    private var startNs: Long? = null

    fun start(nowNs: Long) {
        startNs = nowNs
    }

    fun cancel() {
        startNs = null
    }

    /** Blend weight of the new source, or null when no fade is running (use the new source alone). */
    fun alpha(nowNs: Long): Float? {
        val s = startNs ?: return null
        val a = (nowNs - s).toDouble() / durationNs
        if (a >= 1.0) {
            startNs = null; return null
        }
        return a.coerceAtLeast(0.0).toFloat()
    }

    companion object {
        fun blendValue(a: Float, rangeA: DepthRange, b: Float, rangeB: DepthRange, alpha: Float): Float {
            if (alpha <= 0f) return a
            if (alpha >= 1f) return b
            val na = (a - rangeA.lo) / rangeA.span
            val nb = (b - rangeB.lo) / rangeB.span
            val n = na + (nb - na) * alpha
            val lo = rangeA.lo + (rangeB.lo - rangeA.lo) * alpha
            val hi = rangeA.hi + (rangeB.hi - rangeA.hi) * alpha
            return lo + n * (hi - lo)
        }

        /** Blends whole maps of equal size into [out] (which may alias neither input). */
        fun blend(a: FloatArray, rangeA: DepthRange, b: FloatArray, rangeB: DepthRange, alpha: Float, out: FloatArray) {
            require(a.size == b.size && out.size == a.size)
            if (alpha <= 0f) {
                System.arraycopy(a, 0, out, 0, a.size); return
            }
            if (alpha >= 1f) {
                System.arraycopy(b, 0, out, 0, b.size); return
            }
            for (i in a.indices) out[i] = blendValue(a[i], rangeA, b[i], rangeB, alpha)
        }
    }
}
