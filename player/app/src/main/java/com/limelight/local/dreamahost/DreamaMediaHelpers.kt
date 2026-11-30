package com.limelight.local.dreamahost

import java.util.TreeMap

/**
 * Free MediaCodec input buffer indices, tagged with the codec generation that offered them. [restart] starts a
 * new generation and forgets every index; [offer] from an older generation (a callback of a codec that was
 * stopped meanwhile) is refused, so an index never reaches a codec that did not hand it out. Thread-safe:
 * the codec's callback thread offers, the media thread restarts and polls.
 */
class CodecInputSlots {
    private var generation = Int.MIN_VALUE
    private val free = ArrayDeque<Int>()

    @Synchronized
    fun restart(generation: Int) {
        this.generation = generation
        free.clear()
    }

    /** False when [generation] is not the current one; the index is then dropped. */
    @Synchronized
    fun offer(generation: Int, index: Int): Boolean {
        if (generation != this.generation) return false
        free.addLast(index)
        return true
    }

    @Synchronized
    fun poll(): Int? = free.removeFirstOrNull()

    @Synchronized
    fun isEmpty(): Boolean = free.isEmpty()

    fun isNotEmpty(): Boolean = !isEmpty()

    @get:Synchronized
    val size: Int get() = free.size
}

/**
 * frameId ↔ MediaCodec presentationTimeUs, so the render thread can tell which Mac frame is on screen.
 *
 * The decoder stamps each output buffer released with `releaseOutputBuffer(index, true)` with
 * `presentationTimeUs × 1000` ns; [com.limelight.local.AlignedDepthRenderersFactory.FrameMetadataMatcher]
 * matches SurfaceTexture timestamps against that within 2 ms. A fixed [stepUs] of 10 ms per frame keeps
 * neighbouring frames 10 ms apart whatever the real frame rate, so the match is exact and the frameId comes
 * back by division. Each decoder session (reconnect, new STREAM_STARTED) gets a new epoch at least one second
 * past every earlier timestamp, so a picture still in flight from an old session never maps to a frameId
 * of the new one. Thread-safe: the media thread maps forward, the depth thread maps back.
 */
class FramePtsMap(val stepUs: Long = DEFAULT_STEP_US) {
    private class Epoch(val baseUs: Long, val firstFrameId: Long)

    @Volatile private var epoch: Epoch? = null
    @Volatile private var nextBaseUs: Long = 0
    @Volatile private var maxPtsUs: Long = 0

    init {
        require(stepUs > 2_000) { "frames must sit further apart than the 2 ms matcher tolerance" }
    }

    /** Starts a new epoch; the next [ptsUs] call fixes its first frameId. */
    @Synchronized
    fun newEpoch() {
        epoch = null
        val after = maxOf(maxPtsUs, nextBaseUs) + EPOCH_GAP_US
        nextBaseUs = (after + stepUs - 1) / stepUs * stepUs
    }

    /** The presentation time for [frameId]; ≥ one step, so the surface timestamp is never 0. */
    @Synchronized
    fun ptsUs(frameId: Long): Long {
        val e = epoch ?: Epoch(nextBaseUs, frameId).also { epoch = it }
        val pts = e.baseUs + (frameId - e.firstFrameId + 1) * stepUs
        if (pts > maxPtsUs) maxPtsUs = pts
        return pts
    }

    /** The frameId presented at [ptsUs] in the current epoch, or null (old epoch, not ours, unmatched). */
    fun frameIdOf(ptsUs: Long): Long? {
        val e = epoch ?: return null
        val rel = ptsUs - e.baseUs
        if (rel < stepUs || rel % stepUs != 0L) return null
        return e.firstFrameId + rel / stepUs - 1
    }

    companion object {
        const val DEFAULT_STEP_US = 10_000L
        const val EPOCH_GAP_US = 1_000_000L
    }
}

/**
 * What the video path learnt about recent frames: whether each announced depth (frameFlags.bit3) and when
 * it went to the screen. The depth thread reads it to decide whether to wait for a frame's own depth.
 */
class VideoFrameLog(private val capacity: Int = 64) {
    class Entry(val expectsDepth: Boolean, val shownNs: Long)

    private val map = TreeMap<Long, Entry>()

    @Synchronized
    fun onQueued(frameId: Long, expectsDepth: Boolean, nowNs: Long) {
        map[frameId] = Entry(expectsDepth, nowNs)
        while (map.size > capacity) map.pollFirstEntry()
    }

    /** Called as the decoder releases the frame to the screen: the depth wait counts from here. */
    @Synchronized
    fun onShown(frameId: Long, nowNs: Long) {
        val e = map[frameId] ?: return
        map[frameId] = Entry(e.expectsDepth, nowNs)
    }

    @Synchronized
    fun get(frameId: Long): Entry? = map[frameId]

    @Synchronized
    fun clear() = map.clear()
}

/** RFC 7845 §5.1 identification header. Multi-byte fields are little-endian. */
data class OpusHead(
    val version: Int,
    val channels: Int,
    val preSkip: Int,
    val inputSampleRate: Long,
    val outputGainQ8: Int,
    val mappingFamily: Int,
) {
    /** Pre-skip in nanoseconds; Opus always counts it at 48 kHz. */
    val preSkipNs: Long get() = preSkip * 1_000_000_000L / OPUS_RATE

    companion object {
        const val OPUS_RATE = 48_000L
        private val MAGIC = "OpusHead".toByteArray(Charsets.US_ASCII)

        fun parse(b: ByteArray): OpusHead? {
            if (b.size < 19) return null
            for (i in MAGIC.indices) if (b[i] != MAGIC[i]) return null
            val version = b[8].toInt() and 0xFF
            if (version and 0xF0 != 0) return null // major version must be 0
            val channels = b[9].toInt() and 0xFF
            if (channels == 0) return null
            val preSkip = (b[10].toInt() and 0xFF) or ((b[11].toInt() and 0xFF) shl 8)
            val rate = (b[12].toLong() and 0xFF) or ((b[13].toLong() and 0xFF) shl 8) or
                ((b[14].toLong() and 0xFF) shl 16) or ((b[15].toLong() and 0xFF) shl 24)
            val gain = ((b[16].toInt() and 0xFF) or ((b[17].toInt() and 0xFF) shl 8)).toShort().toInt()
            val family = b[18].toInt() and 0xFF
            return OpusHead(version, channels, preSkip, rate, gain, family)
        }

        /** A plain stereo/mono header for when STREAM_STARTED carried none. */
        fun build(channels: Int, preSkip: Int = 0, inputSampleRate: Long = OPUS_RATE): ByteArray {
            val out = ByteArray(19)
            MAGIC.copyInto(out)
            out[8] = 1
            out[9] = channels.toByte()
            out[10] = (preSkip and 0xFF).toByte()
            out[11] = ((preSkip ushr 8) and 0xFF).toByte()
            for (i in 0 until 4) out[12 + i] = ((inputSampleRate ushr (8 * i)) and 0xFF).toByte()
            return out
        }
    }
}

/** The three codec-specific-data buffers Android's Opus decoder wants. */
class OpusCsd(val csd0: ByteArray, val csd1: ByteArray, val csd2: ByteArray, val head: OpusHead) {
    companion object {
        /** RFC 7845 recommends 80 ms of seek pre-roll. */
        const val SEEK_PREROLL_NS = 80_000_000L

        /**
         * csd-0 = the OpusHead as received; csd-1 = pre-skip and csd-2 = seek pre-roll, each in nanoseconds
         * as an 8-byte little-endian integer. Falls back to a synthesised header when [audioConfig] is
         * not a valid OpusHead (null only when even that cannot describe [channels]).
         */
        fun from(audioConfig: ByteArray, channels: Int): OpusCsd? {
            val parsed = OpusHead.parse(audioConfig)
            val bytes = if (parsed != null) audioConfig else {
                if (channels !in 1..2) return null
                OpusHead.build(channels)
            }
            val head = parsed ?: OpusHead.parse(bytes) ?: return null
            return OpusCsd(bytes.copyOf(), le64(head.preSkipNs), le64(SEEK_PREROLL_NS), head)
        }

        fun le64(v: Long): ByteArray = ByteArray(8) { i -> ((v ushr (8 * i)) and 0xFF).toByte() }
    }
}

/**
 * The audio jitter buffer (spec "声音": about 40 ms, in order, no retransmission). Packets are ordered by
 * their consecutive audio streamSeq; one comes out per frame period. A packet older than the one playing
 * next is late and dropped; a missing one becomes a [Pop.Gap] (the player writes silence) once later
 * packets are queued behind it. Running dry re-primes to [targetNs]; growing past [maxNs] drops the oldest
 * packets to catch up. [setExtraDelayNs] adds a delay on top (the gated depth ring's hold): growing it plays
 * that much silence, shrinking it drops that much of the oldest sound. Thread-safe.
 */
class AudioJitterBuffer(
    private val frameNs: Long,
    private val targetNs: Long = 40 * NS_PER_MS,
    private val maxNs: Long = 120 * NS_PER_MS,
) {
    sealed class Pop {
        class Packet(val packet: AudioPacket) : Pop()
        object Gap : Pop()
        object Empty : Pop()
    }

    private val queue = TreeMap<Long, AudioPacket>()
    private var nextSeq: Long? = null
    private var priming = true

    var late = 0L
        private set
    var gaps = 0L
        private set
    var trimmed = 0L
        private set

    init {
        require(frameNs > 0)
    }

    private var extraPackets = 0L
    private var pendingSilence = 0L

    private val targetPackets get() = maxOf(1L, (targetNs + frameNs - 1) / frameNs) + extraPackets
    private val maxPackets get() = maxOf(targetPackets + 1, maxNs / frameNs + extraPackets)

    /** The extra delay now asked for, ns (whole packets). */
    @get:Synchronized
    val extraDelayNs: Long get() = extraPackets * frameNs

    /**
     * Sets the delay on top of the target to [ns] (rounded to whole packets). More: the next pops are
     * silence ([Pop.Gap], not counted in [gaps]) while sound queues up behind. Less: the oldest queued
     * packets go (counted in [trimmed]).
     */
    @Synchronized
    fun setExtraDelayNs(ns: Long) {
        val want = maxOf(0L, (ns + frameNs / 2) / frameNs)
        val diff = want - extraPackets
        extraPackets = want
        if (diff > 0) {
            pendingSilence += diff
            return
        }
        var drop = -diff
        val cancel = minOf(drop, pendingSilence)
        pendingSilence -= cancel
        drop -= cancel
        while (drop > 0) {
            val dropped = queue.pollFirstEntry() ?: break
            nextSeq = dropped.key + 1
            trimmed++
            drop--
        }
    }

    /** Returns false when the packet was dropped (late or duplicate). */
    @Synchronized
    fun push(p: AudioPacket): Boolean {
        val next = nextSeq
        if (next != null && p.streamSeq < next) {
            late++
            return false
        }
        if (queue.containsKey(p.streamSeq)) return false
        queue[p.streamSeq] = p
        while (queue.size > maxPackets) {
            val dropped = queue.pollFirstEntry() ?: break
            trimmed++
            nextSeq = dropped.key + 1
        }
        return true
    }

    @Synchronized
    fun pop(): Pop {
        if (priming) {
            if (queue.size < targetPackets) return Pop.Empty
            priming = false
            // Priming already queued the whole delay
            pendingSilence = 0
        }
        if (pendingSilence > 0) {
            pendingSilence--
            return Pop.Gap
        }
        val head = queue.firstEntry()
        if (head == null) {
            priming = true
            return Pop.Empty
        }
        val next = nextSeq ?: head.key
        return if (head.key == next) {
            queue.pollFirstEntry()
            nextSeq = next + 1
            Pop.Packet(head.value)
        } else {
            nextSeq = next + 1
            gaps++
            Pop.Gap
        }
    }

    private var largeSinceNs: Long? = null

    /**
     * Drift control: when more than twice the target has been queued for [holdNs] straight, drops the oldest
     * packet (10 ms of sound) and starts counting again. Returns true when it dropped one.
     */
    @Synchronized
    fun trimIfPersistentlyLarge(nowNs: Long, holdNs: Long = NS_PER_S): Boolean {
        if (queue.size <= targetPackets * 2) {
            largeSinceNs = null
            return false
        }
        val since = largeSinceNs ?: nowNs.also { largeSinceNs = it }
        if (nowNs - since < holdNs) return false
        val dropped = queue.pollFirstEntry() ?: return false
        nextSeq = dropped.key + 1
        trimmed++
        largeSinceNs = nowNs
        return true
    }

    @Synchronized
    fun size(): Int = queue.size

    @Synchronized
    fun clear() {
        queue.clear()
        nextSeq = null
        priming = true
        largeSinceNs = null
        pendingSilence = 0
    }
}
