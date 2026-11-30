import Foundation

/// A finished depth frame: `payload` is the spec depth data (20-byte header + pixels).
public struct DepthFrameOutput: Sendable {
    /// The video frame the depth was computed from.
    public let frameId: UInt32
    public let captureNs: UInt64
    /// When the depth data was ready, `CLOCK_UPTIME_RAW` ns.
    public let doneNs: UInt64
    public let modelNs: UInt64
    public let payload: Data

    /// Capture → depth done, µs (the `DEPTH` fragment header's `hostDelayUs`).
    public var hostDelayUs: UInt32 { UInt32(min(UInt64(UInt32.max), (doneNs &- captureNs) / 1000)) }
}

/// One encoded audio frame (an Opus packet or one raw AAC frame).
public struct AudioPacketOutput: Sendable {
    /// Time of the first sample, `CLOCK_UPTIME_RAW` ns.
    public let captureNs: UInt64
    public let samples: UInt16
    public let data: Data
    /// When the encoder produced it.
    public let encodedNs: UInt64
}

/// Where the pipeline delivers media: the network server in the app, a recorder in tests and
/// benchmarks. Calls arrive on the pipeline's output queue, in order.
public protocol MediaSink: AnyObject {
    func submitVideo(_ frame: EncodedVideoFrame)
    func submitDepth(_ frame: DepthFrameOutput)
    func submitAudio(_ packet: AudioPacketOutput)
    /// Data queued in the sender's pacer, expressed as time at the current rate (ns). The pipeline
    /// skips a captured frame before encoding while this exceeds one frame interval.
    var sendBacklogNs: UInt64 { get }
}
