@testable import DreamaProtocol
import Foundation

/// Deterministic end-to-end simulation of the media plane without sockets: host fragmenter +
/// retransmit buffer + keyframe filter, a lossy link with fixed one-way latency, and the headset
/// `VideoReceiver` with its NACK / abandonment / keyframe gating, all on a `ManualClock`.
final class MediaSimulation {
    struct Config {
        var frames = 300
        var frameIntervalNs: UInt64 = 16_666_667
        var keyframeInterval = 60
        var pFrameSize = 40_000
        var keyframeSize = 150_000
        var oneWayDelayNs: UInt64 = 5_000_000
        var downLoss = 0.0
        var upLoss = 0.0
        var duplicateRate = 0.0
        var reorderRate = 0.0
        /// Packet spacing at the sender (pacing), ns per datagram.
        var pacingNs: UInt64 = 20_000
        var seed: UInt64 = 1
        /// Optional loss override: (start, end) times relative to the simulation start, with rate.
        var burst: (fromNs: UInt64, toNs: UInt64, loss: Double)?
    }

    let cfg: Config
    let clock = ManualClock(startNs: 1_000_000_000)
    let rng: DeterministicRandom
    var fragmenter = Fragmenter()
    let retransmit = RetransmitBuffer()
    var keyframeFilter = KeyframeRequestFilter()
    let receiver = VideoReceiver()
    /// Downlink queue kept sorted by arrival time; `downHead` is the next element to deliver.
    private var down: [(at: UInt64, payload: Data)] = []
    private var downHead = 0
    /// Exact bytes of every frame sent, for integrity checks.
    private(set) var sentData: [UInt32: Data] = [:]
    private var up: [(at: UInt64, kind: Int, payload: Data)] = []
    private var nextSendAt: UInt64 = 0

    private(set) var delivered: [AssembledFrame] = []
    private(set) var keyframesSent: [UInt32] = []
    private(set) var keyframeRequestsAtHost = 0
    private(set) var keyframeRequestTimes: [UInt64] = []
    private(set) var retransmitsSent = 0
    private(set) var nackPackets = 0
    private var forceKeyframe = false
    let startNs: UInt64

    init(_ cfg: Config) {
        self.cfg = cfg
        rng = DeterministicRandom(seed: cfg.seed)
        startNs = clock.nowNs()
    }

    static func frameData(frameId: UInt32, size: Int) -> Data {
        var d = [UInt8](repeating: 0, count: size)
        var x = (UInt32(truncatingIfNeeded: frameId) &* 2_654_435_761) | 1
        for i in 0..<size {
            x ^= x << 13; x ^= x >> 17; x ^= x << 5
            d[i] = UInt8(truncatingIfNeeded: x)
        }
        return Data(d)
    }

    private func lossRate(at now: UInt64) -> Double {
        if let b = cfg.burst, now.since(startNs) >= b.fromNs, now.since(startNs) < b.toNs { return b.loss }
        return cfg.downLoss
    }

    private func transmitDown(_ payload: Data) {
        let now = clock.nowNs()
        nextSendAt = max(nextSendAt, now) + cfg.pacingNs
        if rng.unit() < lossRate(at: nextSendAt) { return }
        var at = nextSendAt + cfg.oneWayDelayNs
        if rng.unit() < cfg.reorderRate { at += 2 * cfg.pacingNs + 1 }
        insertDown(at, payload)
        if rng.unit() < cfg.duplicateRate { insertDown(at + 1, payload) }
    }

    private func insertDown(_ at: UInt64, _ payload: Data) {
        var lo = downHead, hi = down.count
        while lo < hi {
            let mid = (lo + hi) / 2
            if down[mid].at <= at { lo = mid + 1 } else { hi = mid }
        }
        down.insert((at, payload), at: lo)
    }

    private func transmitUp(kind: Int, _ payload: Data) {
        if rng.unit() < cfg.upLoss { return }
        up.append((clock.nowNs() + cfg.oneWayDelayNs, kind, payload))
    }

    private func sendFrame(_ fid: UInt32) {
        let now = clock.nowNs()
        let key = fid == 1 || forceKeyframe || (Int(fid) - 1) % cfg.keyframeInterval == 0
        forceKeyframe = false
        let data = Self.frameData(frameId: fid, size: key ? cfg.keyframeSize : cfg.pFrameSize)
        sentData[fid] = data
        if key {
            keyframeFilter.noteKeyframeSubmitted(frameId: fid, nowNs: now)
            keyframesSent.append(fid)
        }
        for f in fragmenter.fragment(frameId: fid, frameFlags: key ? FrameFlags.keyframe : 0, captureTimeNs: now, data: data) {
            let payload = f.encoded()
            retransmit.store(stream: 1, seq: f.header.streamSeq, frameId: fid, payload: payload, nowNs: now)
            transmitDown(payload)
        }
    }

    /// Runs the whole simulation (1 ms steps for the receiver timers, exact arrival times for packets).
    func run(tailNs: UInt64 = 500_000_000) {
        var nextFrameAt = clock.nowNs()
        var fid: UInt32 = 0
        let end = startNs + UInt64(cfg.frames) * cfg.frameIntervalNs + tailNs
        while clock.nowNs() < end {
            let now = clock.nowNs()
            if fid < UInt32(cfg.frames), now >= nextFrameAt {
                fid += 1
                sendFrame(fid)
                nextFrameAt += cfg.frameIntervalNs
            }
            // Deliver due downlink packets in arrival order.
            while downHead < down.count, down[downHead].at <= now {
                let payload = down[downHead].payload
                downHead += 1
                if let p = try? FragmentPacket.decode(payload) {
                    delivered += receiver.ingest(p, nowNs: now)
                }
            }
            if downHead > 4096 {
                down.removeFirst(downHead)
                downHead = 0
            }
            // Deliver due uplink messages.
            while let first = up.first, first.at <= now {
                up.removeFirst()
                if first.kind == 0, let nack = try? NackPacket.decode(first.payload) {
                    for p in retransmit.retransmits(for: nack, rttNs: 2 * cfg.oneWayDelayNs, nowNs: now) {
                        retransmitsSent += 1
                        transmitDown(p)
                    }
                } else if first.kind == 1, let k = try? KeyframeRequest.decode(first.payload) {
                    if keyframeFilter.shouldForward(k, nowNs: now) {
                        keyframeRequestsAtHost += 1
                        forceKeyframe = true
                    }
                }
            }
            let r = receiver.poll(nowNs: now, rttNs: 2 * cfg.oneWayDelayNs)
            delivered += r.delivered
            for n in r.nacks { nackPackets += 1; transmitUp(kind: 0, n.encoded()) }
            if let k = r.keyframeRequest {
                keyframeRequestTimes.append(now)
                transmitUp(kind: 1, k.encoded())
            }
            clock.advance(ns: 1_000_000)
        }
    }
}
