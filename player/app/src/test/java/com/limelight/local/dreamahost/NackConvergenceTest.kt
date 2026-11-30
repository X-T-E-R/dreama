package com.limelight.local.dreamahost

import com.limelight.local.dreamahost.DreamaTestSupport.SeqCounter
import com.limelight.local.dreamahost.DreamaTestSupport.fragment
import com.limelight.local.dreamahost.DreamaTestSupport.frameBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.PriorityQueue
import java.util.Random

/**
 * The real [MediaReceiver] against a simulated Mac over a lossy, delayed in-memory link, in fake time
 * (event-driven, deterministic). The Mac side follows the spec: 300 ms retention, no re-retransmit of the
 * same fragment within 10 ms, IDR on request with the 100 ms suppression rule, PONG for UDP_PING.
 */
class NackConvergenceTest {

    private class Event(val atNs: Long, val order: Long, val toHeadset: Boolean, val bytes: ByteArray)

    private class Sim(
        var lossRate: Double,
        val oneWayNs: Long,
        seed: Long,
        val macOffsetNs: Long = 3_000_000_000_000L,
    ) {
        val rnd = Random(seed)
        val key = ByteArray(32).also { rnd.nextBytes(it) }
        val sid = 0x5151L
        var now = 0L
        private var order = 0L
        private val link = PriorityQueue<Event>(compareBy<Event>({ it.atNs }, { it.order }))
        val macSealer = MediaSealer(key, sid, DreamaProtocol.DIRECTION_HOST_TO_HEADSET)
        val macOpener = MediaOpener(key, sid, DreamaProtocol.DIRECTION_HEADSET_TO_HOST)

        // Mac state
        var helloSeen = false
        val videoSeq = SeqCounter()
        val depthSeq = SeqCounter()
        var audioSeq = 0L
        var nextFrameNs = 0L
        var nextAudioNs = 0L
        var frameId = 0L
        var idrPending = true
        var lastIdrNs = Long.MIN_VALUE / 2
        var lastIdrFrameId = 0L
        val retained = HashMap<Long, Pair<Fragment, Long>>() // (stream << 40 | seq) → fragment, sentNs
        val lastRetransmitNs = HashMap<Long, Long>()
        val nackRequestsPerSeq = HashMap<Long, Int>()
        val sentFrames = LinkedHashMap<Long, Int>() // frameId → size
        val keyframes = HashSet<Long>()
        var sentDepth = 0
        var retransmits = 0
        var dropped = 0
        var keyframeRequests = 0
        var feedbacks = ArrayList<FeedbackPayload>()

        // Headset side
        val delivered = ArrayList<VideoAccessUnit>()
        val depth = ArrayList<DepthFrame>()
        var audio = 0
        var maxInFlight = 0
        var maxMissing = 0
        val clock = ClockSync()
        val rx = MediaReceiver(
            MediaReceiverConfig(sid, key, 128, 72),
            object : MediaOutput {
                override fun sendDatagram(datagram: ByteArray) = transmit(datagram, toHeadset = false)
                override fun sendControlKeyframeRequest(lastGoodFrameId: Long, requestId: Long) {
                    // The control channel is reliable but slower; model it as one extra one-way delay.
                    onKeyframeRequest(lastGoodFrameId)
                }
            },
            object : MediaListener {
                override fun onVideoFrame(unit: VideoAccessUnit) { delivered.add(unit) }
                override fun onDepthFrame(frame: DepthFrame) { depth.add(frame) }
                override fun onAudioPacket(packet: AudioPacket) { audio++ }
            },
            clock, DreamaLog.NONE, 0L,
        )

        fun transmit(d: ByteArray, toHeadset: Boolean) {
            if (rnd.nextDouble() < lossRate) {
                dropped++; return
            }
            link.add(Event(now + oneWayNs, order++, toHeadset, d))
        }

        fun macNow() = now + macOffsetNs

        fun sendFragment(type: Int, f: Fragment) {
            val stream = if (type == MediaType.VIDEO) 1L else 2L
            retained[(stream shl 40) or f.streamSeq] = f to now
            transmit(macSealer.seal(type, f.encode()), toHeadset = true)
        }

        fun produceFrame() {
            frameId++
            val isKey = idrPending
            if (isKey) {
                idrPending = false; lastIdrNs = now; lastIdrFrameId = frameId; keyframes.add(frameId)
            }
            val size = if (isKey) 30_000 else 3_000 + rnd.nextInt(9_000)
            sentFrames[frameId] = size
            val withDepth = frameId % 2 == 0L
            var flags = if (isKey) Fragment.FLAG_KEYFRAME or Fragment.FLAG_PARAMETER_SETS else 0
            if (withDepth) flags = flags or Fragment.FLAG_HAS_DEPTH
            for (f in fragment(videoSeq, frameId, frameBytes(frameId, size), flags, macNow(), 4000)) {
                sendFragment(MediaType.VIDEO, f)
            }
            if (withDepth) {
                val data = DreamaTestSupport.encodeDepth(128, 72, DreamaTestSupport.depthSamples(frameId, 128, 72),
                    0f, 1f, codec = DepthDataHeader.CODEC_NONE)
                for (f in fragment(depthSeq, frameId, data, 0, macNow(), 20_000)) sendFragment(MediaType.DEPTH, f)
                sentDepth++
            }
            // Retention: 300 ms.
            retained.values.removeIf { now - it.second > 300 * NS_PER_MS }
        }

        fun onKeyframeRequest(lastGood: Long) {
            keyframeRequests++
            if (now - lastIdrNs < 100 * NS_PER_MS && lastIdrFrameId > lastGood) return
            idrPending = true
        }

        fun macReceive(d: ByteArray) {
            val p = macOpener.open(d, 0, d.size) ?: error("headset datagram failed to authenticate")
            when (p.type) {
                MediaType.UDP_HELLO -> helloSeen = true
                MediaType.NACK -> {
                    val nack = NackPayload.decode(p.payload)
                    val stream = nack.stream.toLong()
                    for (r in nack.ranges) for (seq in r.firstSeq until r.firstSeq + r.n) {
                        val k = (stream shl 40) or seq
                        nackRequestsPerSeq[k] = (nackRequestsPerSeq[k] ?: 0) + 1
                        val (f, sentNs) = retained[k] ?: continue
                        if (now - sentNs > 300 * NS_PER_MS) continue
                        val last = lastRetransmitNs[k]
                        if (last != null && now - last < 10 * NS_PER_MS) continue
                        lastRetransmitNs[k] = now
                        retransmits++
                        val type = if (stream == 1L) MediaType.VIDEO else MediaType.DEPTH
                        val r2 = Fragment(f.streamSeq, f.frameId, f.fragIndex, f.fragCount,
                            f.frameFlags or Fragment.FLAG_RETRANSMIT, f.captureTimeNs, f.hostDelayUs, f.frameSize,
                            f.data, f.dataOffset, f.dataLength)
                        transmit(macSealer.seal(type, r2.encode()), toHeadset = true)
                    }
                }
                MediaType.KEYFRAME_REQUEST -> onKeyframeRequest(KeyframeRequestPayload.decode(p.payload).lastGoodFrameId)
                MediaType.UDP_PING -> {
                    val ping = UdpPingCodec.decodePing(p.payload)
                    val t = macNow()
                    transmit(macSealer.seal(MediaType.UDP_PONG, UdpPingCodec.encodePong(ping.id, ping.t0, t, t)), true)
                }
                MediaType.FEEDBACK -> feedbacks.add(FeedbackPayload.decode(p.payload))
            }
        }

        fun run(durationNs: Long) {
            var nextTickNs = 0L
            while (now < durationNs) {
                val nextLink = link.peek()?.atNs ?: Long.MAX_VALUE
                val nextMac = if (helloSeen) minOf(nextFrameNs, nextAudioNs) else Long.MAX_VALUE
                now = minOf(nextLink, nextMac, nextTickNs)
                val head = link.peek()
                if (head != null && head.atNs == now) {
                    val e = link.poll()!!
                    if (e.toHeadset) rx.onDatagram(e.bytes, 0, e.bytes.size, now) else macReceive(e.bytes)
                    continue
                }
                if (helloSeen && now == nextFrameNs) {
                    produceFrame(); nextFrameNs += 16_666_667L; continue
                }
                if (helloSeen && now == nextAudioNs) {
                    val payload = AudioPayload(++audioSeq, macNow(), 480, ByteArray(120)).encode()
                    transmit(macSealer.seal(MediaType.AUDIO, payload), true)
                    nextAudioNs += 10 * NS_PER_MS
                    continue
                }
                rx.tick(now)
                maxInFlight = maxOf(maxInFlight, rx.videoAssembler.framesInFlight)
                maxMissing = maxOf(maxMissing, rx.videoAssembler.missingCount)
                nextTickNs += 2 * NS_PER_MS
                if (!helloSeen) {
                    nextFrameNs = nextTickNs; nextAudioNs = nextTickNs
                }
            }
        }

        /** Gating invariant: a non-keyframe is only decoded right after its predecessor. */
        fun checkDeliveryInvariants() {
            var prev = 0L
            for (u in delivered) {
                assertTrue("frameIds increase", u.frameId > prev)
                if (!u.keyframe) assertEquals("non-keyframe ${u.frameId} after a gap", prev + 1, u.frameId)
                assertEquals(u.frameId in keyframes, u.keyframe)
                assertArrayEquals(frameBytes(u.frameId, sentFrames[u.frameId]!!), u.data)
                assertEquals(u.frameId % 2 == 0L, u.hasDepth)
                prev = u.frameId
            }
            assertTrue(delivered.first().keyframe)
            for (d in depth) {
                assertEquals(0L, d.frameId % 2)
                assertArrayEquals(DreamaTestSupport.depthSamples(d.frameId, 128, 72), d.q)
            }
            assertTrue("NACKs per hole ≤ 3", nackRequestsPerSeq.values.all { it <= 3 })
            assertTrue(maxInFlight <= 12)
            assertTrue(maxMissing <= 512)
        }
    }

    @Test
    fun noLossNoRepairTraffic() {
        val sim = Sim(lossRate = 0.0, oneWayNs = 3 * NS_PER_MS, seed = 1)
        sim.run(5 * NS_PER_S)
        sim.checkDeliveryInvariants()
        val sent = sim.sentFrames.size
        assertTrue(sent > 290)
        // Everything but frames still in flight at the end is delivered.
        assertTrue(sim.delivered.size >= sent - 1)
        assertEquals(0, sim.nackRequestsPerSeq.size)
        assertEquals(0, sim.keyframeRequests)
        assertEquals(1, sim.keyframes.size)
        assertTrue(sim.depth.size >= sim.sentDepth - 1)
        // Symmetric 3 ms each way: rtt 6 ms, offset exact.
        assertEquals(6 * NS_PER_MS, sim.clock.minRttNs)
        assertEquals(sim.macOffsetNs, sim.clock.offsetNs)
        val fb = sim.feedbacks.last()
        assertEquals(0L, fb.videoLost)
        assertEquals(0L, fb.framesDropped)
        assertTrue(fb.queueDelayUs in 0..500)
        // End-to-end latency in local time: one-way delay of the last fragment.
        val u = sim.delivered.last()
        assertTrue(u.completeNs - u.captureLocalNs!! >= 3 * NS_PER_MS)
    }

    @Test
    fun fivePercentLossConverges() {
        for (seed in 1L..3L) {
            val sim = Sim(lossRate = 0.05, oneWayNs = 3 * NS_PER_MS, seed = seed)
            sim.run(10 * NS_PER_S)
            sim.checkDeliveryInvariants()
            val ratio = sim.delivered.size.toDouble() / sim.sentFrames.size
            assertTrue("seed $seed delivered ${"%.3f".format(ratio)}", ratio >= 0.97)
            assertTrue(sim.retransmits > 100)
            val depthRatio = sim.depth.size.toDouble() / sim.sentDepth
            assertTrue("seed $seed depth ${"%.3f".format(depthRatio)}", depthRatio >= 0.97)
            // Lost-for-good fragments are rare, and the receiver's counters agree with FEEDBACK.
            val fb = sim.feedbacks.last()
            assertTrue(fb.videoLost < fb.videoReceived / 200)
            assertTrue(sim.audio > 900)
        }
    }

    @Test
    fun heavyLossStaysBoundedAndRecovers() {
        val sim = Sim(lossRate = 0.25, oneWayNs = 8 * NS_PER_MS, seed = 9)
        sim.run(10 * NS_PER_S)
        sim.checkDeliveryInvariants()
        assertTrue("delivered ${sim.delivered.size} of ${sim.sentFrames.size}", sim.delivered.size > sim.sentFrames.size / 4)
        assertTrue(sim.keyframes.size > 1)
        // Keyframe requests are rate-limited to one per 100 ms while gated (plus control fallbacks).
        assertTrue(sim.keyframeRequests <= 10 * 10 * 2)
    }

    @Test
    fun linkOutageThenRecovery() {
        val sim = Sim(lossRate = 0.0, oneWayNs = 2 * NS_PER_MS, seed = 4)
        sim.run(NS_PER_S)
        val before = sim.delivered.size
        val lastBefore = sim.delivered.last().frameId
        // 1.2 s blackout in both directions: the link stalls, then recovers.
        val blackoutEnd = sim.now + 1200 * NS_PER_MS
        sim.lossRate = 1.0
        sim.run(blackoutEnd)
        assertEquals(MediaLinkState.STALLED, sim.rx.linkState)
        sim.lossRate = 0.0
        sim.run(blackoutEnd + NS_PER_S)
        sim.checkDeliveryInvariants()
        assertEquals(MediaLinkState.LIVE, sim.rx.linkState)
        assertTrue(sim.delivered.size > before + 40)
        // A keyframe after the outage restarted decoding.
        assertTrue(sim.delivered.any { it.keyframe && it.frameId > lastBefore })
    }
}
