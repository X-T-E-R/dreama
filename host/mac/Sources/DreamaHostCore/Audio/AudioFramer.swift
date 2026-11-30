import Foundation

/// Cuts captured PCM runs (any length) into fixed encoder frames (e.g. 480 samples = 10 ms Opus)
/// and timestamps each frame with the time of its first sample.
///
/// A run whose timestamp is more than half a frame away from where the previous run ended is a
/// discontinuity (capture restarted, samples lost): the partial frame is dropped and framing
/// restarts at the new run.
public struct AudioFramer: Sendable {
    public struct Frame: Sendable, Equatable {
        /// Interleaved float32, `frameSamples × channels`.
        public let samples: [Float]
        public let captureNs: UInt64
    }

    public let frameSamples: Int
    public let channels: Int
    public let sampleRate: Int
    private var pending: [Float] = []
    /// Time of `pending[0]`.
    private var pendingStartNs: UInt64 = 0
    /// Where the next run is expected to start.
    private var expectedNs: UInt64?
    public private(set) var discontinuities = 0

    public init(frameSamples: Int, channels: Int, sampleRate: Int) {
        precondition(frameSamples > 0 && channels > 0 && sampleRate > 0)
        self.frameSamples = frameSamples
        self.channels = channels
        self.sampleRate = sampleRate
    }

    func ns(forFrames n: Int) -> UInt64 { UInt64(n) * 1_000_000_000 / UInt64(sampleRate) }

    public mutating func push(_ samples: [Float], frameCount: Int, captureNs: UInt64) -> [Frame] {
        guard frameCount > 0, samples.count >= frameCount * channels else { return [] }
        if let expected = expectedNs {
            let gap = captureNs > expected ? captureNs - expected : expected - captureNs
            if gap > ns(forFrames: frameSamples) / 2 {
                discontinuities += 1
                pending.removeAll(keepingCapacity: true)
            }
        }
        if pending.isEmpty { pendingStartNs = captureNs }
        pending.append(contentsOf: samples.prefix(frameCount * channels))
        expectedNs = captureNs + ns(forFrames: frameCount)

        var frames: [Frame] = []
        let perFrame = frameSamples * channels
        var consumed = 0
        while pending.count - consumed >= perFrame {
            let start = pendingStartNs + ns(forFrames: consumed / channels)
            frames.append(Frame(samples: Array(pending[consumed..<consumed + perFrame]), captureNs: start))
            consumed += perFrame
        }
        if consumed > 0 {
            pending.removeFirst(consumed)
            pendingStartNs += ns(forFrames: consumed / channels)
        }
        return frames
    }

    public mutating func reset() {
        pending.removeAll()
        expectedNs = nil
    }
}
