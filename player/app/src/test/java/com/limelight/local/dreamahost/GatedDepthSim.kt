package com.limelight.local.dreamahost

import java.util.Locale
import kotlin.math.ceil

/**
 * A model of the renderer's live depth-gated ring (xr_depthalign.c depthAlignSelectGated + XrRenderer's
 * drainGatedDepth), driven by measured network arrival times so a real Mac's timing can be judged without a
 * headset. Per render tick (72 Hz on PICO 4):
 *
 * - the newest picture decoded by then is latched and enters the ring (older ones in the same tick are
 *   lost, as with a SurfaceTexture), arrival = that tick;
 * - a frame that announced a depth gets it captured at the first tick its depth is here (and the frame is
 *   in the ring), and READY [readyTicks] ticks later (depth thread finish + copy + upload); a depth not here
 *   [lateGraceNs] past the bound is skipped and leaves a censored lag (max(lag, bound));
 * - the oldest unpresented frame is shown when its own depth is READY, it needs none, it is [holdBound]
 *   past arrival (fallback) or the ring is full (forced); one per tick, strict order;
 * - every 100 ms the lags go through [HoldBoundEstimator] for the next bound.
 *
 * Decode time is a fixed [decodeNs]; the Mac's own capture/encode times are in the arrivals.
 */
class GatedDepthSim(
    private val fps: Int,
    private val tickNs: Long = NS_PER_S / 72,
    private val decodeNs: Long = 6 * NS_PER_MS,
    private val readyTicks: Int = 1,
    private val cap: Int = 8,
    private val lateGraceNs: Long = 50 * NS_PER_MS,
) {
    class VideoArrival(val frameId: Long, val hasDepth: Boolean, val arrivalNs: Long)

    class Result(
        val presented: Int,
        val exact: Int,
        val held: Int,
        val fallback: Int,
        val between: Int,
        val forced: Int,
        val latchLost: Int,
        val holdP50Ms: Long,
        val holdP95Ms: Long,
        val lagP50Ms: Double,
        val finalBoundMs: Double,
        val meanPictureDelayMs: Double,
        val spanMs: Long,
    ) {
        fun pct(n: Int) = if (presented > 0) n * 100.0 / presented else 0.0

        override fun toString(): String = String.format(Locale.ROOT,
            "%d frames over %d ms: exact %.1f%% held %.1f%% fallback %.1f%% between %.1f%% (forced %d, " +
                "latch lost %d), hold p50 %d ms p95 %d ms, depth lag p50 %.1f ms, bound %.1f ms, " +
                "mean picture delay %.1f ms",
            presented, spanMs, pct(exact), pct(held), pct(fallback), pct(between), forced, latchLost,
            holdP50Ms, holdP95Ms, lagP50Ms, finalBoundMs, meanPictureDelayMs)
    }

    private class Slot(val frameId: Long, val needsDepth: Boolean, val arrivalNs: Long) {
        var readyNs = Long.MAX_VALUE
        var skipped = false
        var captured = false
    }

    fun run(video: List<VideoArrival>, depthArrivalNs: Map<Long, Long>): Result {
        require(video.isNotEmpty())
        val sorted = video.sortedBy { it.arrivalNs }
        val est = HoldBoundEstimator(NS_PER_S / maxOf(1, fps))
        var bound = est.boundNs
        val t0 = sorted.first().arrivalNs
        val end = sorted.last().arrivalNs + 300 * NS_PER_MS
        val ring = ArrayDeque<Slot>()
        // Depth still awaited, presented or not (the Java FIFO outlives the presentation)
        val awaiting = ArrayList<Slot>()
        val lags = ArrayList<Long>()
        val allLags = ArrayList<Long>()
        val holdsMs = ArrayList<Long>()
        var next = 0
        var exact = 0; var held = 0; var fallback = 0; var between = 0; var forced = 0; var lost = 0
        var presented = 0
        var delaySum = 0L
        var lastBoundUpdate = t0
        var now = t0
        while (now <= end) {
            // Latch: the newest decoded picture
            var latched: VideoArrival? = null
            while (next < sorted.size && sorted[next].arrivalNs + decodeNs <= now) {
                if (latched != null) lost++
                latched = sorted[next++]
            }
            if (latched != null) {
                if (ring.size >= cap) ring.removeFirst()
                val slot = Slot(latched.frameId, latched.hasDepth, now)
                ring.addLast(slot)
                if (slot.needsDepth) awaiting.add(slot)
            }
            // Depth drain: capture when here, ready a tick later; skip when far too late
            val iter = awaiting.iterator()
            while (iter.hasNext()) {
                val s = iter.next()
                val d = depthArrivalNs[s.frameId]
                if (d != null && d <= now) {
                    s.captured = true
                    s.readyNs = now + readyTicks * tickNs
                    val lag = s.readyNs - s.arrivalNs
                    lags.add(lag); allLags.add(lag)
                    iter.remove()
                } else if (now - s.arrivalNs > bound + lateGraceNs) {
                    s.skipped = true
                    val lag = maxOf(now - s.arrivalNs, bound)
                    lags.add(lag); allLags.add(lag)
                    iter.remove()
                }
            }
            // Present the oldest unpresented one
            val s = ring.firstOrNull()
            if (s != null) {
                val own = s.needsDepth && s.readyNs <= now
                val waiting = s.needsDepth && !own && !s.skipped
                val full = ring.size >= cap - 1
                val pastBound = now - s.arrivalNs >= bound
                if (!(waiting && !pastBound && !full)) {
                    ring.removeFirst()
                    presented++
                    val hold = now - s.arrivalNs
                    delaySum += hold
                    when {
                        !s.needsDepth -> between++
                        own -> if (s.readyNs - s.arrivalNs <= tickNs) exact++ else {
                            held++
                            holdsMs.add(hold / NS_PER_MS)
                        }
                        else -> fallback++
                    }
                    if (waiting && !pastBound) forced++
                }
            }
            if (now - lastBoundUpdate >= 100 * NS_PER_MS) {
                lags.forEach(est::add)
                lags.clear()
                bound = est.boundNs
                lastBoundUpdate = now
            }
            now += tickNs
        }
        holdsMs.sort()
        allLags.sort()
        fun rank(p: Int): Long = if (holdsMs.isEmpty()) -1
        else holdsMs[(ceil(p / 100.0 * holdsMs.size).toInt() - 1).coerceIn(0, holdsMs.size - 1)]
        return Result(presented, exact, held, fallback, between, forced, lost, rank(50), rank(95),
            if (allLags.isEmpty()) 0.0 else allLags[allLags.size / 2] / 1e6, bound / 1e6,
            if (presented > 0) delaySum / 1e6 / presented else 0.0,
            (sorted.last().arrivalNs - t0) / NS_PER_MS)
    }
}
