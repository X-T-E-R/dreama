import Foundation

/// Pre-encode frame skipping (spec「码率自适应与不排队」): when the sender's pacer holds more than
/// one frame interval of data, or the encoder already has more than one frame in flight, the next
/// captured frame is not encoded at all. Encoded frames are never dropped.
public enum FrameSkipPolicy {
    public enum Reason: Equatable, Sendable {
        case sendBacklog
        case encoderBusy
    }

    public static func skipReason(sendBacklogNs: UInt64, frameIntervalNs: UInt64, encoderInFlight: Int) -> Reason? {
        if sendBacklogNs > frameIntervalNs { return .sendBacklog }
        if encoderInFlight > 1 { return .encoderBusy }
        return nil
    }
}

/// Orders video and depth for the sender.
///
/// Default (low-latency) mode: everything goes out as soon as it is ready.
///
/// Aligned mode (`START_STREAM.flags.bit3`): each video frame with `hasDepth` is held until its
/// depth is done, then the depth goes out immediately followed by the video; frames without depth
/// wait behind their predecessor so order never changes; a frame is held at most `timeoutNs` past
/// its capture time, after which it goes without waiting (its depth, if it arrives, follows).
///
/// Not thread-safe: used on the pipeline's output queue.
public final class FrameAligner {
    public enum Output: Sendable {
        case video(EncodedVideoFrame)
        case depth(DepthFrameOutput)
    }

    public let aligned: Bool
    public var timeoutNs: UInt64
    private var held: [EncodedVideoFrame] = []
    private var depthReady: [UInt32: DepthFrameOutput] = [:]
    /// Highest frameId whose video went out.
    private var releasedUpTo: UInt32 = 0
    public private(set) var timeouts = 0

    public init(aligned: Bool, timeoutNs: UInt64 = 50_000_000) {
        self.aligned = aligned
        self.timeoutNs = timeoutNs
    }

    public func addVideo(_ frame: EncodedVideoFrame, now: UInt64) -> [Output] {
        guard aligned else { return [.video(frame)] }
        held.append(frame)
        return drain(now: now)
    }

    public func addDepth(_ depth: DepthFrameOutput, now: UInt64) -> [Output] {
        guard aligned, depth.frameId > releasedUpTo else { return [.depth(depth)] }
        depthReady[depth.frameId] = depth
        return drain(now: now)
    }

    /// Releases frames whose wait timed out.
    public func poll(now: UInt64) -> [Output] {
        guard aligned else { return [] }
        return drain(now: now)
    }

    /// When the head frame times out (nil when nothing waits on depth).
    public var nextDeadlineNs: UInt64? {
        guard aligned, let head = held.first, head.hasDepth else { return nil }
        return head.captureNs + timeoutNs
    }

    public var heldCount: Int { held.count }

    /// Everything still held, in order (stream stop).
    public func flush() -> [Output] {
        var out: [Output] = []
        for frame in held {
            if let d = depthReady.removeValue(forKey: frame.frameId) { out.append(.depth(d)) }
            out.append(.video(frame))
            releasedUpTo = max(releasedUpTo, frame.frameId)
        }
        held.removeAll()
        for d in depthReady.values.sorted(by: { $0.frameId < $1.frameId }) { out.append(.depth(d)) }
        depthReady.removeAll()
        return out
    }

    private func drain(now: UInt64) -> [Output] {
        var out: [Output] = []
        while let head = held.first {
            if head.hasDepth {
                if let depth = depthReady.removeValue(forKey: head.frameId) {
                    out.append(.depth(depth))
                } else if now >= head.captureNs + timeoutNs {
                    timeouts += 1
                } else {
                    break
                }
            }
            held.removeFirst()
            releasedUpTo = max(releasedUpTo, head.frameId)
            out.append(.video(head))
            // depth whose video never came (encoder dropped it) is not held forever
            for id in depthReady.keys.filter({ $0 < head.frameId }).sorted() {
                if let orphan = depthReady.removeValue(forKey: id) { out.append(.depth(orphan)) }
            }
        }
        return out
    }
}

/// Aligned mode delays audio by the running median of the video delay (capture → handed to the
/// sender) over the last second, so sound stays in sync with the held-back picture.
public struct AudioDelayLine: Sendable {
    private var videoDelays = RollingWindow(spanNs: 1_000_000_000)
    private var pending: [AudioPacketOutput] = []

    public init() {}

    public mutating func recordVideo(captureNs: UInt64, releasedNs: UInt64) {
        videoDelays.add(Double(releasedNs &- captureNs), at: releasedNs)
    }

    public var medianDelayNs: UInt64 { UInt64(max(0, videoDelays.median() ?? 0)) }

    public mutating func add(_ packet: AudioPacketOutput, now: UInt64) -> [AudioPacketOutput] {
        pending.append(packet)
        return poll(now: now)
    }

    public mutating func poll(now: UInt64) -> [AudioPacketOutput] {
        let delay = medianDelayNs
        var out: [AudioPacketOutput] = []
        while let head = pending.first, now >= head.captureNs + delay {
            out.append(pending.removeFirst())
        }
        return out
    }

    public var nextDeadlineNs: UInt64? { pending.first.map { $0.captureNs + medianDelayNs } }

    public mutating func flush() -> [AudioPacketOutput] {
        defer { pending.removeAll() }
        return pending
    }
}
