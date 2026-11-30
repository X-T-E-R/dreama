@testable import DreamaProtocol
import XCTest

final class RateControlTests: XCTestCase {
    // MARK: Pacer

    func testPacerRateIsMaxOfFourTimesTargetAnd60Mbps() {
        XCTAssertEqual(Pacer<Int>.burstRate(targetKbps: 10_000), 60_000_000)
        XCTAssertEqual(Pacer<Int>.burstRate(targetKbps: 15_000), 60_000_000)
        XCTAssertEqual(Pacer<Int>.burstRate(targetKbps: 40_000), 160_000_000)
    }

    func testPacerSustainsRateAndReportsBacklog() {
        var p = Pacer<Int>(targetBitrateKbps: 40_000) // 160 Mbit/s = 20 MB/s
        for i in 0..<1000 { XCTAssertTrue(p.enqueue(i, size: 1400)) }
        XCTAssertEqual(p.queuedBytes, 1_400_000)
        // 1.4 MB at 20 MB/s = 70 ms.
        XCTAssertEqual(Double(p.backlogNs) / 1e6, 70, accuracy: 0.5)
        var sent: [Int] = []
        var t: UInt64 = 1_000_000_000
        sent += p.dequeueReady(nowNs: t)
        XCTAssertLessThanOrEqual(sent.count, 30, "initial burst bounded by the 2 ms bucket")
        while !p.isEmpty, t < 2_000_000_000 {
            t += 1_000_000
            sent += p.dequeueReady(nowNs: t)
        }
        XCTAssertEqual(sent, Array(0..<1000), "FIFO within one priority")
        let elapsedMs = Double(t - 1_000_000_000) / 1e6
        XCTAssertEqual(elapsedMs, 70, accuracy: 4)
        XCTAssertEqual(p.backlogNs, 0)
        XCTAssertNil(p.nextSendDelayNs(nowNs: t))
    }

    func testPacerPriorityBoundsAndRemoval() {
        var p = Pacer<String>(targetBitrateKbps: 1000, maxQueuedBytes: 10_000)
        XCTAssertTrue(p.enqueue("v1", size: 6000))
        XCTAssertFalse(p.enqueue("v2", size: 6000), "normal items beyond the cap are refused")
        XCTAssertTrue(p.enqueue("d1", size: 1000))
        XCTAssertTrue(p.enqueue("a1", size: 6000, priority: .high), "high priority may exceed the cap…")
        XCTAssertTrue(p.enqueue("a2", size: 8000, priority: .high))
        XCTAssertFalse(p.enqueue("a3", size: 1, priority: .high), "…but only up to 2×")
        p.removeNormal(where: { $0 == "d1" }, size: { _ in 1000 })
        XCTAssertEqual(p.queuedBytes, 20_000)
        // 60 Mbit/s bucket = 15 000 bytes: a1 + a2, then v1 on one packet of debt.
        let out = p.dequeueReady(nowNs: 1_000_000_000)
        XCTAssertEqual(out, ["a1", "a2", "v1"], "high priority first")
        XCTAssertTrue(p.isEmpty)
        p.enqueue("x", size: 10)
        p.removeAll()
        XCTAssertTrue(p.isEmpty)
        XCTAssertEqual(p.queuedBytes, 0)
    }

    // MARK: Bitrate

    private func feedback(_ received: UInt32, _ lost: UInt32, qdUs: Int32 = 0) -> FeedbackPacket {
        FeedbackPacket(highestVideoSeq: received + lost, videoReceived: received, videoLost: lost, lastDecodedFrameId: 0,
                       framesDropped: 0, queueDelayUs: qdUs, receiveKbps: 0)
    }

    func testBitrateDecreasesOnLossAtMostEvery300ms() {
        var t: UInt64 = 1_000_000_000
        let c = BitrateController(initialKbps: 40_000, maxKbps: 40_000, startNs: t)
        var received: UInt32 = 0, lost: UInt32 = 0
        var changes: [(UInt64, UInt32)] = []
        for _ in 0..<10 { // 1 s at 5 % loss, FEEDBACK every 100 ms
            t += 100_000_000
            received += 950; lost += 50
            if let k = c.onFeedback(feedback(received, lost), nowNs: t) { changes.append((t, k)) }
        }
        XCTAssertEqual(changes.map(\.1), [34_000, 28_900, 24_565, 20_880])
        for (a, b) in zip(changes, changes.dropFirst()) { XCTAssertGreaterThanOrEqual(b.0 - a.0, 300_000_000) }
    }

    func testBitrateDecreasesOnQueueDelayAndRespectsFloor() {
        var t: UInt64 = 1_000_000_000
        let c = BitrateController(initialKbps: 2300, maxKbps: 40_000, startNs: t)
        var r: UInt32 = 0
        t += 100_000_000; r += 1000
        XCTAssertEqual(c.onFeedback(feedback(r, 0, qdUs: 15_000), nowNs: t), nil, "15 ms is not above the threshold")
        t += 100_000_000; r += 1000
        XCTAssertEqual(c.onFeedback(feedback(r, 0, qdUs: 15_001), nowNs: t), 2000, "clamped to 2 Mbit/s")
        t += 400_000_000; r += 1000
        XCTAssertNil(c.onFeedback(feedback(r, 0, qdUs: 30_000), nowNs: t), "already at the floor")
        XCTAssertEqual(c.targetKbps, 2000)
    }

    func testBitrateIncreasesAfterOneCleanSecondUpToMax() {
        var t: UInt64 = 1_000_000_000
        let c = BitrateController(initialKbps: 10_000, maxKbps: 10_800, startNs: t)
        var r: UInt32 = 0
        var changes: [(UInt64, UInt32)] = []
        for _ in 0..<40 {
            t += 100_000_000; r += 1000
            if let k = c.onFeedback(feedback(r, 0, qdUs: 1000), nowNs: t) { changes.append((t, k)) }
        }
        XCTAssertEqual(changes.map(\.1), [10_500, 10_800])
        XCTAssertEqual(changes.first.map { $0.0 - 1_000_000_000 }, 1_100_000_000, "first clean sample at 100 ms + 1 s")
        // A loss spike in between resets the clean period.
        let d = BitrateController(initialKbps: 10_000, maxKbps: 20_000, startNs: t)
        var lost: UInt32 = 0
        var times: [UInt64] = []
        for i in 0..<30 {
            t += 100_000_000; r += 1000
            if i == 5 { lost += 60 } // ~1.2 % loss over 500 ms: neither clean nor bad
            if d.onFeedback(feedback(r, lost, qdUs: 1000), nowNs: t) != nil { times.append(t) }
        }
        XCTAssertFalse(times.isEmpty)
        XCTAssertEqual(d.targetKbps, 10_500, "only one increase within 3 s after the reset at 0.6 s")
        XCTAssertEqual(c.setMax(kbps: 5000), 5000)
        XCTAssertEqual(c.targetKbps, 5000)
        XCTAssertNil(c.setMax(kbps: 50_000))
        XCTAssertEqual(c.setMax(kbps: 100), 2000, "the ceiling never goes below the floor")
    }

    func testBitrateHandlesCounterResetAndWrap() {
        var t: UInt64 = 1_000_000_000
        let c = BitrateController(initialKbps: 10_000, maxKbps: 10_000, startNs: t)
        t += 100_000_000
        _ = c.onFeedback(feedback(UInt32.max - 500, 0), nowNs: t)
        t += 100_000_000
        // Wrapped counter: no bogus huge loss.
        XCTAssertNil(c.onFeedback(feedback(400, 0), nowNs: t))
        XCTAssertEqual(c.targetKbps, 10_000)
    }

    // MARK: Clock sync

    func testClockSyncPicksMinimumRttOfLast16() {
        var cs = ClockSync()
        XCTAssertFalse(cs.isSynced)
        XCTAssertNil(cs.toHost(localNs: 5))
        let offset: Int64 = 3_000_000_000 // host = local + 3 s
        func exchange(t0: UInt64, up: UInt64, down: UInt64) -> ClockSync.Sample? {
            let t1 = UInt64(Int64(t0 + up) + offset)
            let t2 = t1 + 50_000
            let t3 = UInt64(Int64(t2) - offset) + down
            return cs.add(t0: t0, t1: t1, t2: t2, t3: t3)
        }
        _ = exchange(t0: 1_000_000_000, up: 1_000_000, down: 1_000_000)
        XCTAssertEqual(cs.offsetNs, offset)
        // Asymmetric slow sample: offset error is half the asymmetry, but it is not the minimum.
        _ = exchange(t0: 1_100_000_000, up: 9_000_000, down: 1_000_000)
        XCTAssertEqual(cs.offsetNs, offset)
        XCTAssertEqual(cs.rttNs, 2_000_000)
        XCTAssertEqual(cs.latestRttNs, 10_000_000)
        // 16 more slow samples push the good one out of the window.
        for i in 0..<16 { _ = exchange(t0: 1_200_000_000 + UInt64(i) * 100_000_000, up: 4_000_000, down: 2_000_000) }
        XCTAssertEqual(cs.sampleCount, 16)
        XCTAssertEqual(cs.rttNs, 6_000_000)
        XCTAssertEqual(cs.offsetNs, offset + 1_000_000)
        XCTAssertEqual(cs.toHost(localNs: 10), UInt64(10 + offset + 1_000_000))
        XCTAssertEqual(cs.toLocal(hostNs: cs.toHost(localNs: 777)!), 777)
        // Negative RTT is rejected.
        XCTAssertNil(cs.add(t0: 100, t1: 200, t2: 1000, t3: 150))
        XCTAssertEqual(ClockSync.pingInterval(afterPings: 0), 100_000_000)
        XCTAssertEqual(ClockSync.pingInterval(afterPings: 9), 100_000_000)
        XCTAssertEqual(ClockSync.pingInterval(afterPings: 10), 1_000_000_000)
    }

    // MARK: Keyframe filter

    func testKeyframeRequestFilter() {
        var f = KeyframeRequestFilter()
        let t: UInt64 = 1_000_000_000
        f.noteKeyframeSubmitted(frameId: 60, nowNs: t)
        XCTAssertFalse(f.shouldForward(KeyframeRequest(lastGoodFrameId: 59, requestId: 1), nowNs: t + 50_000_000),
                       "an IDR newer than lastGood is already on its way")
        XCTAssertTrue(f.shouldForward(KeyframeRequest(lastGoodFrameId: 61, requestId: 2), nowNs: t + 60_000_000),
                      "the recent IDR is older than what the headset already has")
        XCTAssertFalse(f.shouldForward(KeyframeRequest(lastGoodFrameId: 61, requestId: 3), nowNs: t + 100_000_000),
                       "a forwarded request is pending")
        XCTAssertTrue(f.shouldForward(KeyframeRequest(lastGoodFrameId: 61, requestId: 4), nowNs: t + 160_000_000))
        f.noteKeyframeSubmitted(frameId: 70, nowNs: t + 170_000_000)
        XCTAssertTrue(f.shouldForward(KeyframeRequest(lastGoodFrameId: 75, requestId: 5), nowNs: t + 180_000_000))
        XCTAssertFalse(f.forceRequest(nowNs: t + 190_000_000))
        XCTAssertTrue(f.forceRequest(nowNs: t + 280_000_000))
    }
}
