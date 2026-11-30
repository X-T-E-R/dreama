import CoreVideo
import Foundation

/// A single-channel float map, row-major, first row is the top of the picture.
public struct DepthMap: Sendable {
    public let width: Int
    public let height: Int
    public var values: [Float]

    public init(width: Int, height: Int, values: [Float]) {
        precondition(width > 0 && height > 0 && values.count == width * height, "depth map size mismatch")
        self.width = width
        self.height = height
        self.values = values
    }

    public init(width: Int, height: Int, repeating value: Float = 0) {
        self.init(width: width, height: height, values: [Float](repeating: value, count: width * height))
    }
}

/// What a depth value means (the `kind` field of a depth frame).
public enum DepthKind: UInt8, Sendable {
    /// Raw relative inverse depth straight from the model: larger = nearer, affine unknown.
    case rawRelative = 0
    /// Normalised and temporally smoothed, 0...1 with 1 = nearest (phase 2, not produced yet).
    case postProcessed = 1
}

/// How a depth payload is compressed (the `codec` field of a depth frame).
public enum DepthCodec: UInt8, Sendable, CaseIterable {
    case none = 0
    /// Up-predictor followed by raw DEFLATE (RFC 1951, no zlib/gzip wrapper).
    case deflateUp = 1
}

/// Stage 2 of the pipeline: a monocular depth model.
///
/// The capture stage hands over BGRA pixel buffers already scaled (by the WindowServer/GPU) to
/// `inputSize`, so a model never resizes or colour-converts on the CPU.
public protocol DepthModel: AnyObject {
    /// Fixed input size in pixels.
    var inputSize: (width: Int, height: Int) { get }
    /// Short human-readable name, e.g. `Depth-Anything-V2-Small`.
    var name: String { get }
    /// Runs the model on one frame. Called from a single serial queue.
    func predict(_ pixelBuffer: CVPixelBuffer) throws -> DepthMap
}

public enum DepthModelError: Error, CustomStringConvertible {
    case unsupportedPixelBuffer(String)
    case unexpectedModel(String)
    case predictionFailed(String)

    public var description: String {
        switch self {
        case .unsupportedPixelBuffer(let s): return "unsupported pixel buffer: \(s)"
        case .unexpectedModel(let s): return "unexpected model: \(s)"
        case .predictionFailed(let s): return "prediction failed: \(s)"
        }
    }
}
