package com.limelight.local.dreamahost

/**
 * Headset ↔ Mac clock estimate (spec "时钟同步").
 *
 *     rtt    = (t3 − t0) − (t2 − t1)
 *     offset = ((t1 − t0) + (t2 − t3)) / 2        // Mac clock = headset clock + offset
 *
 * The estimate is the offset of the lowest-rtt sample among the last 16. Thread-safe: control PONGs arrive
 * on the control reader thread, UDP PONGs on the media thread.
 */
class ClockSync(private val windowSize: Int = 16) {
    data class Sample(val rttNs: Long, val offsetNs: Long)

    private val samples = ArrayDeque<Sample>()
    private val outstanding = LinkedHashMap<Long, Long>() // id -> t0
    private var nextId = 1L
    private var best: Sample? = null

    /** Allocates a ping id and remembers its t0 so the matching PONG can be validated. */
    @Synchronized
    fun newPing(t0: Long): Long {
        val id = nextId
        nextId = if (nextId >= 0xFFFF_FFFFL) 1L else nextId + 1
        outstanding[id] = t0
        while (outstanding.size > 32) outstanding.remove(outstanding.keys.first())
        return id
    }

    /**
     * Applies a PONG received at headset time [t3]. Ignores unknown or duplicate ids, mismatched t0,
     * and samples with a negative rtt. Returns true when the sample was accepted.
     */
    @Synchronized
    fun onPong(id: Long, t0: Long, t1: Long, t2: Long, t3: Long): Boolean {
        val sentT0 = outstanding.remove(id) ?: return false
        if (sentT0 != t0) return false
        val s = compute(t0, t1, t2, t3) ?: return false
        samples.addLast(s)
        while (samples.size > windowSize) samples.removeFirst()
        best = samples.minByOrNull { it.rttNs }
        return true
    }

    val isSynced: Boolean @Synchronized get() = best != null

    /** Mac clock − headset clock, from the lowest-rtt recent sample; 0 before the first sample. */
    val offsetNs: Long @Synchronized get() = best?.offsetNs ?: 0L

    /** rtt of the sample the offset came from (the recent minimum). */
    val minRttNs: Long @Synchronized get() = best?.rttNs ?: 0L

    /** Median rtt of the recent window: the figure used for retransmit and abandon timers. */
    val typicalRttNs: Long
        @Synchronized get() {
            if (samples.isEmpty()) return 0L
            val sorted = samples.map { it.rttNs }.sorted()
            return sorted[sorted.size / 2]
        }

    /** Converts a Mac-clock timestamp to the headset clock, or null before sync. */
    @Synchronized
    fun hostToLocal(hostNs: Long): Long? = best?.let { hostNs - it.offsetNs }

    companion object {
        fun compute(t0: Long, t1: Long, t2: Long, t3: Long): Sample? {
            val rtt = (t3 - t0) - (t2 - t1)
            if (rtt < 0 || t3 < t0 || t2 < t1) return null
            // Halve each difference before adding so huge clock distances cannot overflow.
            val a = t1 - t0
            val b = t2 - t3
            val offset = a / 2 + b / 2 + (a % 2 + b % 2) / 2
            return Sample(rtt, offset)
        }
    }
}

/** UDP_PING cadence: ten pings 100 ms apart once the stream starts, then one per second. */
class PingSchedule(private val burstCount: Int = 10, private val burstIntervalNs: Long = 100 * NS_PER_MS,
                   private val steadyIntervalNs: Long = NS_PER_S) {
    private var sent = 0
    private var lastNs = 0L

    fun due(nowNs: Long): Boolean {
        if (sent == 0) return true
        val interval = if (sent < burstCount) burstIntervalNs else steadyIntervalNs
        return nowNs - lastNs >= interval
    }

    fun markSent(nowNs: Long) {
        sent++
        lastNs = nowNs
    }
}
