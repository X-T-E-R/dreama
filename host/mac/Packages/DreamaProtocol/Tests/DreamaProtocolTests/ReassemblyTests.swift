@testable import DreamaProtocol
import XCTest

final class ReassemblyTests: XCTestCase {
    // MARK: Fragmenter

    func testFragmentLayout() {
        XCTAssertEqual(Fragmenter.layout(frameSize: 0)?.count, 1)
        XCTAssertEqual(Fragmenter.layout(frameSize: 1)?.count, 1)
        XCTAssertEqual(Fragmenter.layout(frameSize: 1336)?.count, 1)
        XCTAssertEqual(Fragmenter.layout(frameSize: 1337)?.count, 2)
        XCTAssertEqual(Fragmenter.layout(frameSize: 1337)?.chunk, 669)
        XCTAssertNil(Fragmenter.layout(frameSize: WireLimits.maxFrameSize + 1))
        for size in [2, 1000, 2672, 2673, 40_000, 150_000, 1_000_003] {
            guard let (count, chunk) = Fragmenter.layout(frameSize: size) else { return XCTFail("\(size)") }
            XCTAssertLessThanOrEqual(chunk, 1336)
            XCTAssertEqual(chunk, (size + count - 1) / count)
            XCTAssertGreaterThan(size - chunk * (count - 1), 0)
            XCTAssertEqual(count, (size + 1335) / 1336, "minimal count")
        }
    }

    func testFragmentsFitDatagramAndReassemble() throws {
        var f = Fragmenter()
        let data = MediaSimulation.frameData(frameId: 9, size: 150_000)
        let frags = f.fragment(frameId: 9, frameFlags: FrameFlags.keyframe | FrameFlags.retransmit, captureTimeNs: 5, data: data)
        XCTAssertEqual(frags.count, 113)
        XCTAssertEqual(frags.map(\.header.streamSeq), Array(1...113))
        XCTAssertEqual(f.nextSeq, 114)
        let cipher = try MediaCipher(key: Data(count: 32), sessionId: 1)
        for p in frags {
            XCTAssertEqual(p.header.frameFlags, FrameFlags.keyframe, "the fragmenter never sets the retransmit bit")
            XCTAssertEqual(p.data.count, p.header.expectedDataLength())
            XCTAssertLessThanOrEqual(try cipher.seal(type: 1, counter: 1, direction: 1, plaintext: p.encoded()).count, 1400)
        }
        let a = FragmentAssembler(stream: 1)
        var out: AssembledFrame?
        for p in frags.reversed() { out = a.ingest(p, nowNs: 1) ?? out }
        XCTAssertEqual(out?.data, data)
        XCTAssertEqual(out?.isKeyframe, true)
        XCTAssertEqual(out?.fragmentCount, 113)
    }

    func testReorderAndDuplicationDeliverEachFrameOnceInOrder() {
        var f = Fragmenter()
        var packets: [FragmentPacket] = []
        for fid in UInt32(1)...20 {
            let size = fid == 1 ? 20_000 : 3000 + Int(fid) * 100
            packets += f.fragment(frameId: fid, frameFlags: fid == 1 ? FrameFlags.keyframe : 0, captureTimeNs: UInt64(fid),
                                  data: MediaSimulation.frameData(frameId: fid, size: size))
        }
        let rng = DeterministicRandom(seed: 3)
        var stream = packets + packets.filter { _ in rng.unit() < 0.3 } // duplicates
        // Local shuffles (reordering within a window of 8).
        for i in stride(from: 0, to: stream.count - 8, by: 3) {
            let j = i + Int(rng.next() % 8)
            stream.swapAt(i, j)
        }
        let r = VideoReceiver()
        var delivered: [AssembledFrame] = []
        for p in stream { delivered += r.ingest(p, nowNs: 1_000_000) }
        delivered += r.poll(nowNs: 2_000_000, rttNs: 0).delivered
        XCTAssertEqual(delivered.map(\.frameId), Array(UInt32(1)...20))
        for d in delivered {
            XCTAssertEqual(d.data, MediaSimulation.frameData(frameId: d.frameId, size: d.frameId == 1 ? 20_000 : 3000 + Int(d.frameId) * 100))
        }
        XCTAssertGreaterThan(r.assembler.duplicates, 0)
        XCTAssertEqual(r.framesDropped, 0)
    }

    func testNothingDeliveredBeforeFirstKeyframe() {
        var f = Fragmenter()
        let r = VideoReceiver()
        var out: [AssembledFrame] = []
        for fid in UInt32(1)...3 {
            for p in f.fragment(frameId: fid, frameFlags: 0, captureTimeNs: 0, data: Data(count: 100)) { out += r.ingest(p, nowNs: 0) }
        }
        XCTAssertTrue(out.isEmpty)
        let poll = r.poll(nowNs: 1_000_000, rttNs: 0)
        XCTAssertNotNil(poll.keyframeRequest, "complete non-keyframes while waiting ask for a keyframe")
        for p in f.fragment(frameId: 4, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 100)) {
            out += r.ingest(p, nowNs: 2_000_000)
        }
        XCTAssertEqual(out.map(\.frameId), [4])
        XCTAssertEqual(r.framesSkipped, 3)
    }

    func testMalformedFragmentsAreRejected() {
        let a = FragmentAssembler(stream: 1)
        var h = FragmentHeader(streamSeq: 5, frameId: 1, fragIndex: 0, fragCount: 2, frameFlags: 0, captureTimeNs: 0,
                               hostDelayUs: 0, frameSize: 100)
        XCTAssertNil(a.ingest(FragmentPacket(header: h, data: Data(count: 49)), nowNs: 0)) // wrong length
        h.fragIndex = 3
        XCTAssertNil(a.ingest(FragmentPacket(header: h, data: Data(count: 50)), nowNs: 0)) // index out of range
        h = FragmentHeader(streamSeq: 2, frameId: 1, fragIndex: 3, fragCount: 4, frameFlags: 0, captureTimeNs: 0,
                           hostDelayUs: 0, frameSize: 10)
        XCTAssertNil(a.ingest(FragmentPacket(header: h, data: Data(count: 1)), nowNs: 0)) // seq < fragIndex
        XCTAssertEqual(a.malformed, 3)
        // Layout disagreement within one frame.
        let good = FragmentHeader(streamSeq: 10, frameId: 2, fragIndex: 0, fragCount: 2, frameFlags: 0, captureTimeNs: 0,
                                  hostDelayUs: 0, frameSize: 100)
        XCTAssertNil(a.ingest(FragmentPacket(header: good, data: Data(count: 50)), nowNs: 0))
        var bad = good
        bad.streamSeq = 11; bad.fragIndex = 1; bad.frameSize = 98
        XCTAssertNil(a.ingest(FragmentPacket(header: bad, data: Data(count: 48)), nowNs: 0))
        XCTAssertEqual(a.malformed, 4)
    }

    // MARK: NACK scheduling (manual clock)

    func testNackTimingAndRetryLimit() {
        let a = FragmentAssembler(stream: 1)
        var f = Fragmenter()
        let frags = f.fragment(frameId: 1, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 1336 * 3))
        let frags10 = f.fragment(frameId: 2, frameFlags: 0, captureTimeNs: 0, data: Data(count: 1336 * 10))
        let t0: UInt64 = 1_000_000_000
        _ = a.ingest(frags[0], nowNs: t0)
        _ = a.ingest(frags[2], nowNs: t0) // seq 2 missing
        XCTAssertEqual(a.poll(nowNs: t0 + 2_900_000, rttNs: 0).nack, [], "waits 3 ms")
        XCTAssertEqual(a.poll(nowNs: t0 + 3_000_000, rttNs: 0).nack, [2])
        XCTAssertEqual(a.poll(nowNs: t0 + 12_000_000, rttNs: 0).nack, [], "retry interval max(10 ms, 1.5 rtt)")
        XCTAssertEqual(a.poll(nowNs: t0 + 13_000_000, rttNs: 0).nack, [2])
        XCTAssertEqual(a.poll(nowNs: t0 + 23_000_000, rttNs: 0).nack, [2])
        XCTAssertEqual(a.poll(nowNs: t0 + 33_000_000, rttNs: 0).nack, [], "at most 3 NACKs")
        XCTAssertEqual(a.missingCount, 0)

        // A gap followed by two more packets is NACKed without waiting.
        let b = FragmentAssembler(stream: 1)
        _ = b.ingest(frags10[0], nowNs: t0)
        _ = b.ingest(frags10[2], nowNs: t0)
        XCTAssertEqual(b.poll(nowNs: t0, rttNs: 0).nack, [])
        _ = b.ingest(frags10[3], nowNs: t0)
        _ = b.ingest(frags10[4], nowNs: t0)
        XCTAssertEqual(b.poll(nowNs: t0 + 100_000, rttNs: 0).nack, [frags10[1].header.streamSeq])
        // A lost tail produces no gap: once the stream is quiet for 3 ms the rest of the frame is NACKed.
        XCTAssertEqual(b.poll(nowNs: t0 + 2_900_000, rttNs: 0).nack, [])
        XCTAssertEqual(b.poll(nowNs: t0 + 3_000_000, rttNs: 0).nack, frags10[5...].map(\.header.streamSeq))

        // With rtt 20 ms the retry interval is 30 ms.
        let c = FragmentAssembler(stream: 1)
        _ = c.ingest(frags[0], nowNs: t0)
        _ = c.ingest(frags[2], nowNs: t0)
        XCTAssertEqual(c.poll(nowNs: t0 + 3_000_000, rttNs: 20_000_000).nack, [2])
        XCTAssertEqual(c.poll(nowNs: t0 + 32_000_000, rttNs: 20_000_000).nack, [])
        XCTAssertEqual(c.poll(nowNs: t0 + 33_000_000, rttNs: 20_000_000).nack, [2])
    }

    func testAbandonAfterTimeoutThenKeyframeGate() {
        let r = VideoReceiver()
        var f = Fragmenter()
        let t0: UInt64 = 1_000_000_000
        var out: [AssembledFrame] = []
        for p in f.fragment(frameId: 1, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 3000)) {
            out += r.ingest(p, nowNs: t0)
        }
        XCTAssertEqual(out.map(\.frameId), [1])
        let f2 = f.fragment(frameId: 2, frameFlags: 0, captureTimeNs: 0, data: Data(count: 3000))
        out += r.ingest(f2[0], nowNs: t0 + 1_000_000) // fragments 1, 2 lost forever
        for p in f.fragment(frameId: 3, frameFlags: 0, captureTimeNs: 0, data: Data(count: 1000)) { out += r.ingest(p, nowNs: t0 + 2_000_000) }
        XCTAssertEqual(out.map(\.frameId), [1], "frame 3 waits behind frame 2")
        XCTAssertNil(r.poll(nowNs: t0 + 50_000_000, rttNs: 0).keyframeRequest, "abandon after max(50 ms, 4.5 rtt)")
        let p = r.poll(nowNs: t0 + 51_000_000, rttNs: 0)
        XCTAssertEqual(r.framesAbandoned, 1)
        XCTAssertTrue(p.delivered.isEmpty, "frame 3 is gated until the next keyframe")
        XCTAssertEqual(p.keyframeRequest, KeyframeRequest(lastGoodFrameId: 1, requestId: 1))
        XCTAssertNil(r.poll(nowNs: t0 + 100_000_000, rttNs: 0).keyframeRequest)
        XCTAssertEqual(r.poll(nowNs: t0 + 151_000_000, rttNs: 0).keyframeRequest?.requestId, 2, "repeats every 100 ms")
        for p in f.fragment(frameId: 4, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 2000)) {
            out += r.ingest(p, nowNs: t0 + 160_000_000)
        }
        XCTAssertEqual(out.map(\.frameId), [1, 4])
        XCTAssertFalse(r.awaitingKeyframe)
        XCTAssertNil(r.poll(nowNs: t0 + 300_000_000, rttNs: 0).keyframeRequest)
    }

    func testFrameWhoseFragmentsAreAllLostIsAbandoned() {
        let r = VideoReceiver()
        var f = Fragmenter()
        var out: [AssembledFrame] = []
        let t0: UInt64 = 1_000_000_000
        for p in f.fragment(frameId: 1, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 100)) { out += r.ingest(p, nowNs: t0) }
        _ = f.fragment(frameId: 2, frameFlags: 0, captureTimeNs: 0, data: Data(count: 100)) // entirely lost
        for p in f.fragment(frameId: 3, frameFlags: 0, captureTimeNs: 0, data: Data(count: 100)) { out += r.ingest(p, nowNs: t0 + 1_000_000) }
        let p = r.poll(nowNs: t0 + 52_000_000, rttNs: 0)
        XCTAssertEqual(out.map(\.frameId), [1])
        XCTAssertTrue(p.delivered.isEmpty)
        XCTAssertNotNil(p.keyframeRequest)
    }

    // MARK: Retransmit buffer

    func testRetransmitBufferRules() throws {
        let b = RetransmitBuffer()
        var f = Fragmenter()
        let t0: UInt64 = 1_000_000_000
        for p in f.fragment(frameId: 1, frameFlags: FrameFlags.keyframe, captureTimeNs: 0, data: Data(count: 4000)) {
            b.store(stream: 1, seq: p.header.streamSeq, frameId: 1, payload: p.encoded(), nowNs: t0)
        }
        let nack = NackPacket(stream: 1, ranges: [.init(firstSeq: 2, count: 2), .init(firstSeq: 50, count: 1)])
        let first = b.retransmits(for: nack, rttNs: 0, nowNs: t0 + 5_000_000)
        XCTAssertEqual(first.count, 2)
        for d in first {
            let p = try FragmentPacket.decode(d)
            XCTAssertTrue(p.header.isRetransmit)
            XCTAssertTrue(p.header.isKeyframe)
        }
        XCTAssertEqual(try first.map { try FragmentPacket.decode($0).header.streamSeq }, [2, 3], "original streamSeq")
        XCTAssertTrue(b.retransmits(for: nack, rttNs: 0, nowNs: t0 + 14_000_000).isEmpty, "max(10 ms, rtt)")
        XCTAssertTrue(b.retransmits(for: nack, rttNs: 30_000_000, nowNs: t0 + 20_000_000).isEmpty, "rtt 30 ms")
        XCTAssertEqual(b.retransmits(for: nack, rttNs: 0, nowNs: t0 + 20_000_000).count, 2)
        XCTAssertEqual(b.retransmits(for: NackPacket(stream: 1, ranges: [.init(firstSeq: 1, count: 1)]), rttNs: 0,
                                     nowNs: t0 + 300_000_000).count, 1, "still retained at 300 ms")
        XCTAssertTrue(b.retransmits(for: NackPacket(stream: 1, ranges: [.init(firstSeq: 1, count: 1)]), rttNs: 0,
                                    nowNs: t0 + 300_000_001).isEmpty, "expired after 300 ms")
        XCTAssertEqual(b.count(stream: 1), 0)
        // Depth rule: fragments of frames older than minFrameId are skipped.
        b.store(stream: 2, seq: 1, frameId: 7, payload: Data(count: 40), nowNs: t0)
        b.store(stream: 2, seq: 2, frameId: 8, payload: Data(count: 40), nowNs: t0)
        XCTAssertEqual(b.retransmits(for: NackPacket(stream: 2, ranges: [.init(firstSeq: 1, count: 2)]), rttNs: 0, nowNs: t0,
                                     minFrameId: 8).count, 1)
        // A huge range is bounded.
        XCTAssertTrue(b.retransmits(for: NackPacket(stream: 2, ranges: [.init(firstSeq: 100, count: 65535)]), rttNs: 0, nowNs: t0).isEmpty)
    }

    // MARK: Simulated link

    /// 5 % random loss. With the spec's timers (retry max(10 ms, 1.5 rtt), abandon max(50 ms, 4.5 rtt)) a
    /// fragment gets all three retransmission chances; a fragment lost three times still costs a frame
    /// and a keyframe round trip; everything else must converge through NACK alone.
    func testNackConvergenceAtFivePercentLoss() {
        for (upLoss, seed, minDelivered, maxAbandoned) in [(0.0, UInt64(1), 290, 2), (0.05, UInt64(11), 270, 6)] {
            var cfg = MediaSimulation.Config()
            cfg.downLoss = 0.05
            cfg.upLoss = upLoss
            cfg.seed = seed
            let sim = MediaSimulation(cfg)
            sim.run()
            let ids = sim.delivered.map(\.frameId)
            let label = "uplink loss \(upLoss)"
            XCTAssertEqual(ids, ids.sorted(), "in frameId order, \(label)")
            XCTAssertEqual(Set(ids).count, ids.count, "no duplicates, \(label)")
            XCTAssertGreaterThanOrEqual(ids.count, minDelivered, "delivered \(ids.count), \(label)")
            XCTAssertLessThanOrEqual(sim.receiver.framesAbandoned, UInt64(maxAbandoned), label)
            let recovered = sim.delivered.reduce(0) { $0 + $1.retransmittedFragments }
            XCTAssertGreaterThan(recovered, 400, "fragments recovered by retransmission, \(label)")
            for f in sim.delivered { XCTAssertEqual(f.data, sim.sentData[f.frameId], "frame \(f.frameId) bytes") }
            // After any gap the next delivered frame is a keyframe.
            for (a, b) in zip(sim.delivered, sim.delivered.dropFirst()) where b.frameId != a.frameId + 1 {
                XCTAssertTrue(b.isKeyframe, "frame \(b.frameId) after gap, \(label)")
            }
            XCTAssertEqual(ids.last, 300, label)
        }
    }

    func testLossBurstAbandonsThenRecoversOnKeyframe() {
        var cfg = MediaSimulation.Config()
        cfg.downLoss = 0.01
        cfg.burst = (fromNs: 1_000_000_000, toNs: 1_300_000_000, loss: 0.30)
        cfg.seed = 21
        let sim = MediaSimulation(cfg)
        sim.run()
        let ids = sim.delivered.map(\.frameId)
        XCTAssertEqual(ids, ids.sorted())
        XCTAssertGreaterThan(sim.receiver.framesAbandoned, 0, "the burst must abandon frames")
        XCTAssertGreaterThan(sim.keyframeRequestsAtHost, 0)
        XCTAssertGreaterThan(sim.keyframesSent.count, 5, "keyframes on request beyond the periodic ones")
        // Requests while waiting are spaced >= 100 ms apart.
        for (a, b) in zip(sim.keyframeRequestTimes, sim.keyframeRequestTimes.dropFirst()) where b.since(a) < 100_000_000 {
            // Only allowed across separate waiting periods (a keyframe was delivered in between).
            XCTAssertTrue(sim.delivered.contains { $0.isKeyframe && $0.completedAtNs > a && $0.completedAtNs <= b })
        }
        for (a, b) in zip(sim.delivered, sim.delivered.dropFirst()) where b.frameId != a.frameId + 1 {
            XCTAssertTrue(b.isKeyframe)
        }
        // Recovered: the tail is delivered contiguously.
        XCTAssertEqual(ids.last, 300)
        XCTAssertFalse(sim.receiver.awaitingKeyframe)
        let tail = ids.suffix(60)
        XCTAssertEqual(Array(tail), Array((300 - 59)...300).map { UInt32($0) })
    }

    func testDuplicationAndReorderOnLink() {
        var cfg = MediaSimulation.Config()
        cfg.frames = 120
        cfg.downLoss = 0.02
        cfg.duplicateRate = 0.05
        cfg.reorderRate = 0.05
        cfg.seed = 31
        let sim = MediaSimulation(cfg)
        sim.run()
        let ids = sim.delivered.map(\.frameId)
        XCTAssertEqual(ids, ids.sorted())
        XCTAssertEqual(Set(ids).count, ids.count)
        XCTAssertGreaterThanOrEqual(ids.count, 115)
        XCTAssertGreaterThan(sim.receiver.assembler.duplicates, 0)
    }
}
