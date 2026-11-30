import Accelerate
import CoreVideo
import Foundation
import VideoToolbox

/// Scales and converts a captured frame (NV12 or BGRA, stream size) to the depth model input
/// (BGRA, e.g. 518×294), stretching the whole picture (same geometry as the video, no bars).
public final class FrameScaler {
    public enum Backend: String, Sendable {
        /// VTPixelTransferSession: hardware scaler/GPU, any source format.
        case pixelTransfer
        /// vImage on the CPU; BGRA sources only.
        case vImage
    }

    public let width: Int
    public let height: Int
    public let backend: Backend
    private var transfer: VTPixelTransferSession?
    private var pool: CVPixelBufferPool?

    public init(width: Int, height: Int, backend: Backend = .pixelTransfer) throws {
        self.width = width
        self.height = height
        self.backend = backend
        if backend == .pixelTransfer {
            var session: VTPixelTransferSession?
            let status = VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &session)
            guard status == noErr, let session else {
                throw DepthModelError.unsupportedPixelBuffer("VTPixelTransferSessionCreate \(status)")
            }
            VTSessionSetProperty(session, key: kVTPixelTransferPropertyKey_ScalingMode, value: kVTScalingMode_Normal)
            transfer = session
        }
        let attrs: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey: width,
            kCVPixelBufferHeightKey: height,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
        ]
        var created: CVPixelBufferPool?
        CVPixelBufferPoolCreate(kCFAllocatorDefault, [kCVPixelBufferPoolMinimumBufferCountKey: 3] as CFDictionary,
                                attrs as CFDictionary, &created)
        guard let created else { throw DepthModelError.unsupportedPixelBuffer("pool") }
        pool = created
    }

    deinit {
        if let transfer { VTPixelTransferSessionInvalidate(transfer) }
    }

    /// Returns a new BGRA buffer at the model size. Not thread-safe; use from one queue.
    public func scale(_ source: CVPixelBuffer) throws -> CVPixelBuffer {
        var out: CVPixelBuffer?
        guard let pool, CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &out) == kCVReturnSuccess,
              let out else { throw DepthModelError.unsupportedPixelBuffer("scaler pool exhausted") }
        switch backend {
        case .pixelTransfer:
            guard let transfer else { throw DepthModelError.unsupportedPixelBuffer("no transfer session") }
            let status = VTPixelTransferSessionTransferImage(transfer, from: source, to: out)
            guard status == noErr else { throw DepthModelError.unsupportedPixelBuffer("transfer \(status)") }
        case .vImage:
            guard CVPixelBufferGetPixelFormatType(source) == kCVPixelFormatType_32BGRA else {
                throw DepthModelError.unsupportedPixelBuffer("vImage scaler needs BGRA")
            }
            CVPixelBufferLockBaseAddress(source, .readOnly)
            CVPixelBufferLockBaseAddress(out, [])
            defer {
                CVPixelBufferUnlockBaseAddress(out, [])
                CVPixelBufferUnlockBaseAddress(source, .readOnly)
            }
            var src = vImage_Buffer(data: CVPixelBufferGetBaseAddress(source),
                                    height: vImagePixelCount(CVPixelBufferGetHeight(source)),
                                    width: vImagePixelCount(CVPixelBufferGetWidth(source)),
                                    rowBytes: CVPixelBufferGetBytesPerRow(source))
            var dst = vImage_Buffer(data: CVPixelBufferGetBaseAddress(out), height: vImagePixelCount(height),
                                    width: vImagePixelCount(width), rowBytes: CVPixelBufferGetBytesPerRow(out))
            let err = vImageScale_ARGB8888(&src, &dst, nil, vImage_Flags(kvImageNoFlags))
            guard err == kvImageNoError else { throw DepthModelError.unsupportedPixelBuffer("vImage \(err)") }
        }
        return out
    }
}
