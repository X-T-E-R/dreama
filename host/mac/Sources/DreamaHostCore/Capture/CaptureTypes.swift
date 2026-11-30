import CoreGraphics
import CoreVideo

/// What a stream asks a capture source for.
public struct CaptureRequest: Equatable, Sendable {
    /// `CGDirectDisplayID` to capture.
    public var displayID: CGDirectDisplayID
    /// Output size (the encoded stream size): the WindowServer/GPU does the scaling.
    public var width: Int
    public var height: Int
    public var fps: Int
    /// `kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange` (default) or `kCVPixelFormatType_32BGRA`.
    public var pixelFormat: OSType
    public var showsCursor: Bool
    /// Also capture system audio (48 kHz stereo, without this process's own audio).
    public var captureAudio: Bool

    public init(displayID: CGDirectDisplayID, width: Int, height: Int, fps: Int,
                pixelFormat: OSType = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                showsCursor: Bool = true, captureAudio: Bool = false) {
        self.displayID = displayID
        self.width = width
        self.height = height
        self.fps = max(1, fps)
        self.pixelFormat = pixelFormat
        self.showsCursor = showsCursor
        self.captureAudio = captureAudio
    }
}

/// One captured picture at the stream size.
public struct CapturedFrame: @unchecked Sendable {
    public let pixelBuffer: CVPixelBuffer
    /// When the picture was captured, `CLOCK_UPTIME_RAW` ns (see `HostClock`).
    public let captureNs: UInt64
}

/// A run of captured system-audio samples, interleaved float32.
public struct CapturedAudio: Sendable {
    public let samples: [Float]
    public let frameCount: Int
    public let channels: Int
    public let sampleRate: Int
    /// Time of the first sample, `CLOCK_UPTIME_RAW` ns.
    public let captureNs: UInt64

    public init(samples: [Float], frameCount: Int, channels: Int, sampleRate: Int, captureNs: UInt64) {
        self.samples = samples
        self.frameCount = frameCount
        self.channels = channels
        self.sampleRate = sampleRate
        self.captureNs = captureNs
    }
}

public enum CaptureFailure: Error, Equatable, Sendable, CustomStringConvertible {
    /// Screen Recording permission is not granted.
    case permissionDenied
    case displayNotFound(CGDirectDisplayID)
    case streamFailed(String)

    public var description: String {
        switch self {
        case .permissionDenied: return "screen recording permission not granted"
        case .displayNotFound(let id): return "display \(id) not found"
        case .streamFailed(let s): return "capture stream failed: \(s)"
        }
    }
}

public enum CaptureEvent: @unchecked Sendable {
    case frame(CapturedFrame)
    /// The screen did not change; the previous frame is still current.
    case idle(captureNs: UInt64)
    case failed(CaptureFailure)
}

/// The capture stage. Video events arrive on the source's video queue, audio on a separate
/// audio queue, so audio work never delays a video frame.
public protocol CaptureSource: AnyObject {
    var label: String { get }
    /// Starts capturing. Errors arrive as `.failed` events.
    func start(_ request: CaptureRequest, video: @escaping (CaptureEvent) -> Void,
               audio: @escaping (CapturedAudio) -> Void)
    /// Changes the frame rate of a running capture.
    func setFrameRate(_ fps: Int)
    /// Stops capturing and releases the capture session. Idempotent; never call it from a
    /// handler.
    func stop()
}
