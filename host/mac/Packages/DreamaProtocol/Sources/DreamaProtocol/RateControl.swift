import Foundation

/// Token-bucket pacer with two priority queues (high: audio, retransmits; normal: video / depth).
///
/// Instantaneous rate = max(4 × target bitrate, 60 Mbit/s). The bucket holds `burstWindowNs` worth of
/// bytes (2 ms) so a ~1 ms timer can sustain the rate without large bursts. Queues are bounded by
/// `maxQueuedBytes`; `enqueue` refuses items beyond it so callers drop instead of queueing.
public struct Pacer<Item> {
    public static var minBurstRateBps: Double { 60_000_000 }
    public static var burstWindowNs: UInt64 { 2_000_000 }

    public enum Priority { case high, normal }

    private var high: [(item: Item, size: Int)] = []
    private var highHead = 0
    private var normal: [(item: Item, size: Int)] = []
    private var normalHead = 0

    public private(set) var queuedBytes = 0
    public private(set) var rateBps: Double
    public let maxQueuedBytes: Int
    private var tokens: Double
    private var lastRefillNs: UInt64?

    public init(targetBitrateKbps: UInt32, maxQueuedBytes: Int = 8 * 1024 * 1024) {
        rateBps = Self.burstRate(targetKbps: targetBitrateKbps)
        self.maxQueuedBytes = maxQueuedBytes
        tokens = 0
    }

    public static func burstRate(targetKbps: UInt32) -> Double {
        max(4 * Double(targetKbps) * 1000, minBurstRateBps)
    }

    public var capacityBytes: Double { max(Double(2 * WireLimits.maxDatagram), rateBps / 8 * Double(Self.burstWindowNs) / 1e9) }

    public mutating func setTargetBitrate(kbps: UInt32) { rateBps = Self.burstRate(targetKbps: kbps) }

    public var isEmpty: Bool { queuedCount == 0 }
    public var queuedCount: Int { (high.count - highHead) + (normal.count - normalHead) }

    /// Time to drain the current queue at the pacing rate.
    public var backlogNs: UInt64 {
        let bytes = max(0, Double(queuedBytes) - max(0, tokens))
        return UInt64(bytes * 8 / rateBps * 1e9)
    }

    @discardableResult
    public mutating func enqueue(_ item: Item, size: Int, priority: Priority = .normal) -> Bool {
        guard queuedBytes + size <= maxQueuedBytes || priority == .high && queuedBytes < maxQueuedBytes * 2 else { return false }
        switch priority {
        case .high: high.append((item, size))
        case .normal: normal.append((item, size))
        }
        queuedBytes += size
        return true
    }

    private mutating func refill(_ nowNs: UInt64) {
        if let last = lastRefillNs {
            tokens = min(capacityBytes, tokens + rateBps / 8 * Double(nowNs.since(last)) / 1e9)
        } else {
            tokens = capacityBytes
        }
        lastRefillNs = nowNs
    }

    /// Items allowed to go out now, in priority order.
    public mutating func dequeueReady(nowNs: UInt64, limit: Int = .max) -> [Item] {
        refill(nowNs)
        var out: [Item] = []
        while out.count < limit {
            let useHigh = highHead < high.count
            guard useHigh || normalHead < normal.count else { break }
            let size = useHigh ? high[highHead].size : normal[normalHead].size
            // Allow one packet of debt so a packet bigger than the remaining tokens is not starved.
            guard tokens > 0 else { break }
            tokens -= Double(size)
            queuedBytes -= size
            if useHigh { out.append(high[highHead].item); highHead += 1 } else { out.append(normal[normalHead].item); normalHead += 1 }
        }
        compact()
        return out
    }

    /// Nanoseconds until the next item may be sent (0 if one is ready now; nil if empty).
    public func nextSendDelayNs(nowNs: UInt64) -> UInt64? {
        guard !isEmpty else { return nil }
        var t = tokens
        if let last = lastRefillNs { t = min(capacityBytes, t + rateBps / 8 * Double(nowNs.since(last)) / 1e9) }
        if t > 0 { return 0 }
        return UInt64((-t + 1) * 8 / rateBps * 1e9)
    }

    /// Removes queued normal-priority items matching `predicate` (e.g. a superseded depth frame).
    public mutating func removeNormal(where predicate: (Item) -> Bool, size: (Item) -> Int) {
        var kept: [(item: Item, size: Int)] = []
        for i in normalHead..<normal.count {
            if predicate(normal[i].item) { queuedBytes -= normal[i].size } else { kept.append(normal[i]) }
        }
        normal = kept
        normalHead = 0
    }

    public mutating func removeAll() {
        high.removeAll(); normal.removeAll(); highHead = 0; normalHead = 0; queuedBytes = 0
    }

    private mutating func compact() {
        if highHead > 256 && highHead * 2 > high.count { high.removeFirst(highHead); highHead = 0 }
        if normalHead > 256 && normalHead * 2 > normal.count { normal.removeFirst(normalHead); normalHead = 0 }
        if highHead == high.count { high.removeAll(keepingCapacity: true); highHead = 0 }
        if normalHead == normal.count { normal.removeAll(keepingCapacity: true); normalHead = 0 }
    }
}

/// AIMD target bitrate from FEEDBACK ("码率自适应与不排队"):
/// - final video fragment loss over the last 500 ms > 2 %, or queueDelayUs > 15 ms: B ← 0.85 B, at most
///   once per 300 ms;
/// - 1 s continuously with loss < 0.5 % and queueDelayUs < 5 ms: B ← min(1.05 B, max);
/// - B stays in [2 Mbit/s, maxBitrateKbps].
public final class BitrateController {
    public static let minKbps: UInt32 = 2000
    public static let decreaseIntervalNs: UInt64 = 300_000_000
    public static let increaseAfterNs: UInt64 = 1_000_000_000
    public static let lossWindowNs: UInt64 = 500_000_000

    private struct Sample { var t: UInt64; var received: UInt64; var lost: UInt64 }

    public private(set) var targetKbps: UInt32
    public private(set) var maxKbps: UInt32
    private var samples: [Sample] = []
    private var lastDecreaseNs: UInt64?
    private var cleanSince: Sample?
    private var lastRaw: (received: UInt32, lost: UInt32)?
    private var accReceived: UInt64 = 0
    private var accLost: UInt64 = 0

    public init(initialKbps: UInt32, maxKbps: UInt32, startNs: UInt64) {
        let maxK = max(maxKbps, Self.minKbps)
        self.maxKbps = maxK
        targetKbps = min(max(initialKbps, Self.minKbps), maxK)
        samples = [Sample(t: startNs, received: 0, lost: 0)]
    }

    /// Changes the ceiling (SET_STREAM_PARAMS.maxBitrateKbps). Returns the new target if it changed.
    @discardableResult
    public func setMax(kbps: UInt32) -> UInt32? {
        maxKbps = max(kbps, Self.minKbps)
        if targetKbps > maxKbps { targetKbps = maxKbps; return targetKbps }
        return nil
    }

    /// Loss fraction over (since, now].
    private func loss(from a: Sample, to b: Sample) -> Double {
        let lost = Double(b.lost &- a.lost)
        let recv = Double(b.received &- a.received)
        let total = lost + recv
        return total > 0 ? lost / total : 0
    }

    /// Applies one FEEDBACK. Returns the new target when it changed.
    public func onFeedback(_ fb: FeedbackPacket, nowNs: UInt64) -> UInt32? {
        // FEEDBACK counters are cumulative u32; accumulate deltas so wrap-around or a reset is harmless.
        if let last = lastRaw {
            accReceived &+= UInt64(fb.videoReceived >= last.received ? fb.videoReceived - last.received : fb.videoReceived)
            accLost &+= UInt64(fb.videoLost >= last.lost ? fb.videoLost - last.lost : fb.videoLost)
        } else {
            accReceived = UInt64(fb.videoReceived); accLost = UInt64(fb.videoLost)
        }
        lastRaw = (fb.videoReceived, fb.videoLost)
        let now = Sample(t: nowNs, received: accReceived, lost: accLost)
        samples.append(now)
        // Baseline: the newest sample at least 500 ms old (or the oldest we have).
        while samples.count > 2, nowNs.since(samples[1].t) >= Self.lossWindowNs { samples.removeFirst() }
        let base = samples.first ?? now
        let loss500 = loss(from: base, to: now)
        let qd = fb.queueDelayUs

        let old = targetKbps
        if loss500 > 0.02 || qd > 15_000 {
            cleanSince = nil
            if lastDecreaseNs == nil || nowNs.since(lastDecreaseNs!) >= Self.decreaseIntervalNs {
                targetKbps = max(Self.minKbps, UInt32(Double(targetKbps) * 0.85))
                lastDecreaseNs = nowNs
            }
        } else if loss500 < 0.005 && qd < 5_000 {
            if let since = cleanSince {
                if nowNs.since(since.t) >= Self.increaseAfterNs {
                    if loss(from: since, to: now) < 0.005 {
                        targetKbps = min(maxKbps, UInt32((Double(targetKbps) * 1.05).rounded(.up)))
                    }
                    cleanSince = now
                }
            } else {
                cleanSince = now
            }
        } else {
            cleanSince = nil
        }
        return targetKbps != old ? targetKbps : nil
    }
}

/// Clock offset estimator: offset of the minimum-RTT sample among the last 16.
/// rtt = (t3 − t0) − (t2 − t1); offset = ((t1 − t0) + (t2 − t3)) / 2 (host clock = local clock + offset).
public struct ClockSync: Sendable {
    public static let windowSize = 16

    public struct Sample: Equatable, Sendable {
        public var rttNs: Int64
        public var offsetNs: Int64
    }

    private var samples: [Sample] = []

    public init() {}

    public static func compute(t0: UInt64, t1: UInt64, t2: UInt64, t3: UInt64) -> Sample {
        let d30 = Int64(bitPattern: t3 &- t0)
        let d21 = Int64(bitPattern: t2 &- t1)
        let d10 = Int64(bitPattern: t1 &- t0)
        let d23 = Int64(bitPattern: t2 &- t3)
        return Sample(rttNs: d30 &- d21, offsetNs: (d10 &+ d23) / 2)
    }

    /// Adds a PING/PONG exchange. Samples with negative RTT (clock or wire nonsense) are ignored.
    @discardableResult
    public mutating func add(t0: UInt64, t1: UInt64, t2: UInt64, t3: UInt64) -> Sample? {
        let s = Self.compute(t0: t0, t1: t1, t2: t2, t3: t3)
        guard s.rttNs >= 0, t2 >= t1, t3 >= t0 else { return nil }
        samples.append(s)
        if samples.count > Self.windowSize { samples.removeFirst(samples.count - Self.windowSize) }
        return s
    }

    public var sampleCount: Int { samples.count }
    public var isSynced: Bool { !samples.isEmpty }

    private var best: Sample? { samples.min(by: { $0.rttNs < $1.rttNs }) }

    /// host clock − local clock.
    public var offsetNs: Int64? { best?.offsetNs }
    /// RTT of the best sample.
    public var rttNs: UInt64? { best.map { UInt64(max(0, $0.rttNs)) } }
    /// Most recent RTT sample.
    public var latestRttNs: UInt64? { samples.last.map { UInt64(max(0, $0.rttNs)) } }

    public func toHost(localNs: UInt64) -> UInt64? {
        guard let o = offsetNs else { return nil }
        return UInt64(bitPattern: Int64(bitPattern: localNs) &+ o)
    }

    public func toLocal(hostNs: UInt64) -> UInt64? {
        guard let o = offsetNs else { return nil }
        return UInt64(bitPattern: Int64(bitPattern: hostNs) &- o)
    }

    /// Ping schedule after stream start: every 100 ms for 10 pings, then every 1 s.
    public static func pingInterval(afterPings sent: Int) -> UInt64 { sent < 10 ? 100_000_000 : 1_000_000_000 }
}

/// Host-side keyframe request de-duplication.
/// Ignored when the last IDR was submitted < 100 ms ago and its frameId > lastGoodFrameId, or when an
/// earlier request was forwarded < 100 ms ago and no keyframe has been submitted since.
public struct KeyframeRequestFilter: Sendable {
    public static let windowNs: UInt64 = 100_000_000
    private var lastIdr: (at: UInt64, frameId: UInt32)?
    private var pendingSince: UInt64?
    private var lastRequestId: UInt32?

    public init() {}

    public mutating func noteKeyframeSubmitted(frameId: UInt32, nowNs: UInt64) {
        lastIdr = (nowNs, frameId)
        pendingSince = nil
    }

    public mutating func shouldForward(_ req: KeyframeRequest, nowNs: UInt64) -> Bool {
        if let id = lastRequestId, id == req.requestId, let p = pendingSince, nowNs.since(p) < Self.windowNs { return false }
        lastRequestId = req.requestId
        if let idr = lastIdr, nowNs.since(idr.at) < Self.windowNs, idr.frameId > req.lastGoodFrameId { return false }
        if let p = pendingSince, nowNs.since(p) < Self.windowNs { return false }
        pendingSince = nowNs
        return true
    }

    /// A request generated by the host itself (e.g. media path re-established).
    public mutating func forceRequest(nowNs: UInt64) -> Bool {
        if let p = pendingSince, nowNs.since(p) < Self.windowNs { return false }
        pendingSince = nowNs
        return true
    }
}
