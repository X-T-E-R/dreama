import CoreVideo
import Foundation

/// A deterministic stand-in for the depth model (tests, `--fake-model`): depth = luminance of the
/// input frame, optionally after a fixed artificial delay.
public final class FakeDepthModel: DepthModel {
    public let inputSize: (width: Int, height: Int)
    public let name = "Fake"
    public var delay: TimeInterval
    public private(set) var predictions = 0

    public init(width: Int = 518, height: Int = 294, delay: TimeInterval = 0) {
        inputSize = (width, height)
        self.delay = delay
    }

    public func predict(_ pixelBuffer: CVPixelBuffer) throws -> DepthMap {
        guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA else {
            throw DepthModelError.unsupportedPixelBuffer("expected BGRA")
        }
        if delay > 0 { Thread.sleep(forTimeInterval: delay) }
        predictions += 1
        let w = CVPixelBufferGetWidth(pixelBuffer)
        let h = CVPixelBufferGetHeight(pixelBuffer)
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else {
            throw DepthModelError.unsupportedPixelBuffer("no base address")
        }
        let rowBytes = CVPixelBufferGetBytesPerRow(pixelBuffer)
        var out = [Float](repeating: 0, count: inputSize.width * inputSize.height)
        for y in 0..<inputSize.height {
            let sy = min(h - 1, y * h / inputSize.height)
            let row = base.advanced(by: sy * rowBytes).assumingMemoryBound(to: UInt8.self)
            for x in 0..<inputSize.width {
                let sx = min(w - 1, x * w / inputSize.width) * 4
                let b = Float(row[sx]), g = Float(row[sx + 1]), r = Float(row[sx + 2])
                out[y * inputSize.width + x] = (0.299 * r + 0.587 * g + 0.114 * b) / 255
            }
        }
        return DepthMap(width: inputSize.width, height: inputSize.height, values: out)
    }
}
