import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

/// Annex B HEVC / H.264 → decoded pixel buffers with VideoToolbox, as a headset would do it. Used
/// by the fake client and the loopback tests to prove the stream decodes.
///
/// Parameter sets travel in-band on IDR frames (`frameFlags` bit2); the format description and the
/// session are (re)built whenever they change. Decoding is synchronous: `decode` returns after the
/// frame was decoded (or failed).
public final class VideoDecoder {
    public let codec: VideoCodec
    public private(set) var decodedFrames = 0
    public private(set) var failedFrames = 0
    /// Frames dropped because no parameter sets had been seen yet.
    public private(set) var framesBeforeParameterSets = 0
    public private(set) var lastSize: (width: Int, height: Int)?

    private var session: VTDecompressionSession?
    private var format: CMVideoFormatDescription?
    private var parameterSets: [Data] = []

    public init(codec: VideoCodec) { self.codec = codec }

    deinit { invalidate() }

    public func invalidate() {
        if let session { VTDecompressionSessionInvalidate(session) }
        session = nil
    }

    private func nalType(_ nal: Data) -> UInt8 {
        guard let first = nal.first else { return 0xff }
        return codec == .hevc ? (first >> 1) & 0x3f : first & 0x1f
    }

    private func isParameterSet(_ type: UInt8) -> Bool {
        codec == .hevc ? (32...34).contains(type) : (type == 7 || type == 8)
    }

    /// Decodes one access unit. Returns the decoded image or nil (counted in `failedFrames` or
    /// `framesBeforeParameterSets`).
    @discardableResult
    public func decode(_ annexB: Data) -> CVPixelBuffer? {
        let units = AnnexB.nalUnits(annexB)
        let sets = units.filter { isParameterSet(nalType($0)) }
        if !sets.isEmpty, sets != parameterSets {
            guard makeFormat(sets) else {
                failedFrames += 1
                return nil
            }
        }
        guard let format else {
            framesBeforeParameterSets += 1
            return nil
        }
        if session == nil, !makeSession(format) {
            failedFrames += 1
            return nil
        }
        var avcc = Data()
        for nal in units where !isParameterSet(nalType(nal)) {
            var length = UInt32(nal.count).bigEndian
            withUnsafeBytes(of: &length) { avcc.append(contentsOf: $0) }
            avcc.append(nal)
        }
        guard !avcc.isEmpty, let sample = makeSample(avcc, format: format), let session else {
            failedFrames += 1
            return nil
        }
        var image: CVPixelBuffer?
        var ok = false
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample, flags: [], infoFlagsOut: nil) {
            status, _, imageBuffer, _, _ in
            if status == noErr, let imageBuffer {
                image = imageBuffer
                ok = true
            }
        }
        guard status == noErr, ok, let image else {
            failedFrames += 1
            return nil
        }
        decodedFrames += 1
        lastSize = (CVPixelBufferGetWidth(image), CVPixelBufferGetHeight(image))
        return image
    }

    private func makeFormat(_ sets: [Data]) -> Bool {
        var description: CMFormatDescription?
        let pointers = sets.map { set -> UnsafeMutablePointer<UInt8> in
            let p = UnsafeMutablePointer<UInt8>.allocate(capacity: set.count)
            set.copyBytes(to: p, count: set.count)
            return p
        }
        defer { pointers.forEach { $0.deallocate() } }
        let constPointers = pointers.map { UnsafePointer($0) }
        let sizes = sets.map(\.count)
        let status: OSStatus = constPointers.withUnsafeBufferPointer { ptrs in
            sizes.withUnsafeBufferPointer { lens in
                if codec == .hevc {
                    return CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                        allocator: kCFAllocatorDefault, parameterSetCount: sets.count, parameterSetPointers: ptrs.baseAddress!,
                        parameterSetSizes: lens.baseAddress!, nalUnitHeaderLength: 4, extensions: nil,
                        formatDescriptionOut: &description)
                }
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault, parameterSetCount: sets.count, parameterSetPointers: ptrs.baseAddress!,
                    parameterSetSizes: lens.baseAddress!, nalUnitHeaderLength: 4, formatDescriptionOut: &description)
            }
        }
        guard status == noErr, let description else { return false }
        parameterSets = sets
        // keep the session when it can take the new format (same codec and size), else rebuild
        if let session, !VTDecompressionSessionCanAcceptFormatDescription(session, formatDescription: description) {
            invalidate()
        }
        format = description
        return true
    }

    private func makeSession(_ format: CMVideoFormatDescription) -> Bool {
        let attributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
        ]
        var session: VTDecompressionSession?
        let status = VTDecompressionSessionCreate(allocator: kCFAllocatorDefault, formatDescription: format,
                                                  decoderSpecification: nil, imageBufferAttributes: attributes as CFDictionary,
                                                  outputCallback: nil, decompressionSessionOut: &session)
        guard status == noErr, let session else { return false }
        VTSessionSetProperty(session, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        self.session = session
        return true
    }

    private func makeSample(_ avcc: Data, format: CMVideoFormatDescription) -> CMSampleBuffer? {
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count,
                                                 blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0,
                                                 dataLength: avcc.count, flags: kCMBlockBufferAssureMemoryNowFlag,
                                                 blockBufferOut: &block) == noErr, let block else { return nil }
        let copied = avcc.withUnsafeBytes { raw in
            CMBlockBufferReplaceDataBytes(with: raw.baseAddress!, blockBuffer: block, offsetIntoDestination: 0,
                                          dataLength: avcc.count)
        }
        guard copied == noErr else { return nil }
        var sample: CMSampleBuffer?
        var size = avcc.count
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format,
                                        sampleCount: 1, sampleTimingEntryCount: 0, sampleTimingArray: nil,
                                        sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample) == noErr
        else { return nil }
        return sample
    }
}
