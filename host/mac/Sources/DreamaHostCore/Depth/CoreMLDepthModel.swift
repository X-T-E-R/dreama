import Accelerate
import CoreML
import CoreVideo
import Foundation

/// Depth Anything V2 Small running through Core ML (by default on the CPU and Neural Engine).
///
/// Accepts either model flavour produced by `scripts/convert_model.py`:
/// - `--input image` (default): an image input (BGRA pixel buffers go straight in; scale 1/255 is
///   in the image preprocessing and the ImageNet mean/std inside the graph), or
/// - `--input tensor`: a `1×3×H×W` float input "x", RGB 0...1, filled here with vImage.
///
/// The output "depth" (`1×H×W`, relative inverse depth, larger = nearer) is copied into a
/// `DepthMap` honouring the array's strides (the Neural Engine pads rows).
public final class CoreMLDepthModel: DepthModel {
    public enum InputKind: String, Sendable { case image, tensor }

    public let inputSize: (width: Int, height: Int)
    public let name: String
    public let inputKind: InputKind
    public let computeUnits: MLComputeUnits
    /// Wall time of loading (compile if needed + load + first prediction), seconds.
    public private(set) var loadSeconds: Double = 0

    private let model: MLModel
    private let inputName: String
    private let outputName: String
    private var tensorInput: MLMultiArray?

    public static let defaultName = "Depth-Anything-V2-Small"
    public static let defaultPackageName = "DepthAnythingV2Small-518x294.mlpackage"

    /// `~/Library/Application Support/Dreama Host/Models/`
    public static var defaultModelDirectory: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Application Support/Dreama Host/Models", isDirectory: true)
    }

    public static var defaultModelURL: URL {
        defaultModelDirectory.appendingPathComponent(defaultPackageName, isDirectory: true)
    }

    /// - Parameters:
    ///   - url: an `.mlpackage`, `.mlmodel` or compiled `.mlmodelc`.
    ///   - compiledCacheDirectory: where compiled packages are cached (default: next to the
    ///     package in a `Compiled` folder).
    public init(url: URL, computeUnits: MLComputeUnits = .cpuAndNeuralEngine,
                compiledCacheDirectory: URL? = nil, name: String = CoreMLDepthModel.defaultName) throws {
        let start = HostClock.nowNs()
        self.computeUnits = computeUnits
        self.name = name
        let compiledURL = try Self.compiledModel(for: url, cacheDirectory: compiledCacheDirectory)
        let config = MLModelConfiguration()
        config.computeUnits = computeUnits
        model = try MLModel(contentsOf: compiledURL, configuration: config)

        let inputs = model.modelDescription.inputDescriptionsByName
        guard inputs.count == 1, let first = inputs.first else {
            throw DepthModelError.unexpectedModel("expected one input, found \(inputs.count)")
        }
        let inDesc = first.value
        inputName = first.key
        switch inDesc.type {
        case .image:
            guard let constraint = inDesc.imageConstraint else {
                throw DepthModelError.unexpectedModel("image input without constraint")
            }
            inputKind = .image
            inputSize = (constraint.pixelsWide, constraint.pixelsHigh)
        case .multiArray:
            guard let shape = inDesc.multiArrayConstraint?.shape.map(\.intValue), shape.count == 4, shape[1] == 3 else {
                throw DepthModelError.unexpectedModel("expected a 1x3xHxW tensor input")
            }
            inputKind = .tensor
            inputSize = (shape[3], shape[2])
            tensorInput = try MLMultiArray(shape: [1, 3, NSNumber(value: shape[2]), NSNumber(value: shape[3])],
                                           dataType: .float32)
        default:
            throw DepthModelError.unexpectedModel("unsupported input type")
        }
        let outputs = model.modelDescription.outputDescriptionsByName
        if outputs["depth"] != nil {
            outputName = "depth"
        } else if outputs.count == 1, let only = outputs.keys.first {
            outputName = only
        } else {
            throw DepthModelError.unexpectedModel("no \"depth\" output")
        }
        // the first prediction builds the Neural Engine program; do it now rather than on frame 1
        let warm = try Self.makeBGRABuffer(width: inputSize.width, height: inputSize.height)
        _ = try predict(warm)
        loadSeconds = Double(HostClock.nowNs() - start) / 1e9
    }

    public func predict(_ pixelBuffer: CVPixelBuffer) throws -> DepthMap {
        guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA else {
            throw DepthModelError.unsupportedPixelBuffer("expected BGRA")
        }
        guard CVPixelBufferGetWidth(pixelBuffer) == inputSize.width,
              CVPixelBufferGetHeight(pixelBuffer) == inputSize.height else {
            throw DepthModelError.unsupportedPixelBuffer(
                "expected \(inputSize.width)x\(inputSize.height), got "
                + "\(CVPixelBufferGetWidth(pixelBuffer))x\(CVPixelBufferGetHeight(pixelBuffer))")
        }
        let value: MLFeatureValue
        switch inputKind {
        case .image:
            value = MLFeatureValue(pixelBuffer: pixelBuffer)
        case .tensor:
            guard let tensor = tensorInput else { throw DepthModelError.unexpectedModel("no tensor buffer") }
            try Self.fillRGBPlanes(from: pixelBuffer, into: tensor, width: inputSize.width, height: inputSize.height)
            value = MLFeatureValue(multiArray: tensor)
        }
        let provider = try MLDictionaryFeatureProvider(dictionary: [inputName: value])
        let result = try model.prediction(from: provider)
        guard let array = result.featureValue(for: outputName)?.multiArrayValue else {
            throw DepthModelError.predictionFailed("missing output")
        }
        return try Self.depthMap(from: array)
    }

    // MARK: - Helpers

    static func depthMap(from array: MLMultiArray) throws -> DepthMap {
        let shape = array.shape.map(\.intValue)
        let strides = array.strides.map(\.intValue)
        guard shape.count >= 2 else { throw DepthModelError.predictionFailed("output rank \(shape.count)") }
        let h = shape[shape.count - 2], w = shape[shape.count - 1]
        let rowStride = strides[strides.count - 2], colStride = strides[strides.count - 1]
        var out = [Float](repeating: 0, count: w * h)
        switch array.dataType {
        case .float32:
            let p = array.dataPointer.assumingMemoryBound(to: Float.self)
            for y in 0..<h {
                for x in 0..<w { out[y * w + x] = p[y * rowStride + x * colStride] }
            }
        case .float16:
            let p = array.dataPointer.assumingMemoryBound(to: Float16.self)
            for y in 0..<h {
                for x in 0..<w { out[y * w + x] = Float(p[y * rowStride + x * colStride]) }
            }
        case .double:
            let p = array.dataPointer.assumingMemoryBound(to: Double.self)
            for y in 0..<h {
                for x in 0..<w { out[y * w + x] = Float(p[y * rowStride + x * colStride]) }
            }
        default:
            throw DepthModelError.predictionFailed("unsupported output type")
        }
        return DepthMap(width: w, height: h, values: out)
    }

    /// BGRA8 → three float planes R, G, B in 0...1, written straight into the tensor's memory.
    static func fillRGBPlanes(from pixelBuffer: CVPixelBuffer, into tensor: MLMultiArray,
                              width: Int, height: Int) throws {
        let strides = tensor.strides.map(\.intValue)
        guard strides[3] == 1, strides[2] == width, strides[1] == width * height else {
            throw DepthModelError.unexpectedModel("non-contiguous tensor input")
        }
        CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(pixelBuffer) else {
            throw DepthModelError.unsupportedPixelBuffer("no base address")
        }
        var src = vImage_Buffer(data: base, height: vImagePixelCount(height), width: vImagePixelCount(width),
                                rowBytes: CVPixelBufferGetBytesPerRow(pixelBuffer))
        let plane = width * height
        let p = tensor.dataPointer.assumingMemoryBound(to: Float.self)
        let rowBytes = width * MemoryLayout<Float>.stride
        func buffer(_ i: Int) -> vImage_Buffer {
            vImage_Buffer(data: p.advanced(by: i * plane), height: vImagePixelCount(height),
                          width: vImagePixelCount(width), rowBytes: rowBytes)
        }
        var r = buffer(0), g = buffer(1), b = buffer(2)
        var alpha = [Float](repeating: 0, count: plane)
        let status: vImage_Error = alpha.withUnsafeMutableBytes { alphaBytes in
            var a = vImage_Buffer(data: alphaBytes.baseAddress, height: vImagePixelCount(height),
                                  width: vImagePixelCount(width), rowBytes: rowBytes)
            // memory order B,G,R,A is read as "A,R,G,B" channels 0...3
            let maxF: [Float] = [1, 1, 1, 1], minF: [Float] = [0, 0, 0, 0]
            return vImageConvert_ARGB8888toPlanarF(&src, &b, &g, &r, &a, maxF, minF, vImage_Flags(kvImageNoFlags))
        }
        guard status == kvImageNoError else { throw DepthModelError.predictionFailed("vImage \(status)") }
    }

    public static func makeBGRABuffer(width: Int, height: Int) throws -> CVPixelBuffer {
        var buffer: CVPixelBuffer?
        let attrs: [CFString: Any] = [kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary]
        let rc = CVPixelBufferCreate(kCFAllocatorDefault, width, height, kCVPixelFormatType_32BGRA,
                                     attrs as CFDictionary, &buffer)
        guard rc == kCVReturnSuccess, let buffer else {
            throw DepthModelError.unsupportedPixelBuffer("CVPixelBufferCreate \(rc)")
        }
        CVPixelBufferLockBaseAddress(buffer, [])
        if let base = CVPixelBufferGetBaseAddress(buffer) {
            memset(base, 0x80, CVPixelBufferGetBytesPerRow(buffer) * height)
        }
        CVPixelBufferUnlockBaseAddress(buffer, [])
        return buffer
    }

    /// Compiles an `.mlpackage` / `.mlmodel` once and caches the `.mlmodelc`, keyed by the
    /// package's size and modification time.
    static func compiledModel(for url: URL, cacheDirectory: URL?) throws -> URL {
        if url.pathExtension == "mlmodelc" { return url }
        let fm = FileManager.default
        guard fm.fileExists(atPath: url.path) else {
            throw DepthModelError.unexpectedModel("model not found")
        }
        let cacheDir = cacheDirectory ?? url.deletingLastPathComponent().appendingPathComponent("Compiled")
        try fm.createDirectory(at: cacheDir, withIntermediateDirectories: true)
        var totalSize = 0, latest = 0.0
        if let walker = fm.enumerator(at: url, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey]) {
            for case let file as URL in walker {
                let values = try? file.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
                totalSize += values?.fileSize ?? 0
                latest = max(latest, values?.contentModificationDate?.timeIntervalSince1970 ?? 0)
            }
        }
        let stem = url.deletingPathExtension().lastPathComponent
        let target = cacheDir.appendingPathComponent("\(stem)-\(totalSize)-\(Int(latest)).mlmodelc")
        if fm.fileExists(atPath: target.path) { return target }
        let temp = try MLModel.compileModel(at: url)
        // drop stale compilations of the same package
        if let old = try? fm.contentsOfDirectory(at: cacheDir, includingPropertiesForKeys: nil) {
            for item in old where item.lastPathComponent.hasPrefix("\(stem)-") { try? fm.removeItem(at: item) }
        }
        try fm.moveItem(at: temp, to: target)
        return target
    }
}
