import Foundation

/// The depth data a `DEPTH` frame carries (spec「深度」): a 20-byte big-endian header followed by
/// the pixel data (`width × height` u8, row 0 = top, optionally `DEFLATE_UP`-compressed).
public struct DepthPayloadHeader: Equatable, Sendable {
    public static let size = 20

    public var width: UInt16
    public var height: UInt16
    public var kind: DepthKind
    /// 0 = `U8_LINEAR`.
    public var format: UInt8
    public var codec: DepthCodec
    /// bit0 scene cut (phase 2).
    public var flags: UInt8
    public var lo: Float
    public var hi: Float
    /// Inference time, 0.1 ms.
    public var modelMs10: UInt16

    public init(width: UInt16, height: UInt16, kind: DepthKind = .rawRelative, format: UInt8 = 0,
                codec: DepthCodec, flags: UInt8 = 0, lo: Float, hi: Float, modelMs10: UInt16) {
        self.width = width
        self.height = height
        self.kind = kind
        self.format = format
        self.codec = codec
        self.flags = flags
        self.lo = lo
        self.hi = hi
        self.modelMs10 = modelMs10
    }
}

public enum DepthPayloadError: Error, Equatable {
    case tooShort
    case unknownKind(UInt8)
    case unknownCodec(UInt8)
    case unknownFormat(UInt8)
    case sizeMismatch
}

public enum DepthPayload {
    public static func build(_ header: DepthPayloadHeader, pixelData: [UInt8]) -> Data {
        var out = Data(capacity: DepthPayloadHeader.size + pixelData.count)
        func u16(_ v: UInt16) { out.append(UInt8(v >> 8)); out.append(UInt8(v & 0xff)) }
        func u32(_ v: UInt32) { u16(UInt16(v >> 16)); u16(UInt16(v & 0xffff)) }
        u16(header.width)
        u16(header.height)
        out.append(header.kind.rawValue)
        out.append(header.format)
        out.append(header.codec.rawValue)
        out.append(header.flags)
        u32(header.lo.bitPattern)
        u32(header.hi.bitPattern)
        u16(header.modelMs10)
        u16(0)
        out.append(contentsOf: pixelData)
        return out
    }

    public static func parseHeader(_ data: Data) throws -> DepthPayloadHeader {
        guard data.count >= DepthPayloadHeader.size else { throw DepthPayloadError.tooShort }
        let b = [UInt8](data.prefix(DepthPayloadHeader.size))
        func u16(_ i: Int) -> UInt16 { UInt16(b[i]) << 8 | UInt16(b[i + 1]) }
        func u32(_ i: Int) -> UInt32 { UInt32(u16(i)) << 16 | UInt32(u16(i + 2)) }
        guard let kind = DepthKind(rawValue: b[4]) else { throw DepthPayloadError.unknownKind(b[4]) }
        guard b[5] == 0 else { throw DepthPayloadError.unknownFormat(b[5]) }
        guard let codec = DepthCodec(rawValue: b[6]) else { throw DepthPayloadError.unknownCodec(b[6]) }
        return DepthPayloadHeader(width: u16(0), height: u16(2), kind: kind, format: b[5], codec: codec, flags: b[7],
                                  lo: Float(bitPattern: u32(8)), hi: Float(bitPattern: u32(12)), modelMs10: u16(16))
    }

    /// Header plus the decoded `width × height` quantised pixels (the receiver's view).
    public static func decode(_ data: Data) throws -> (header: DepthPayloadHeader, q: [UInt8]) {
        let header = try parseHeader(data)
        let body = [UInt8](data.dropFirst(DepthPayloadHeader.size))
        let w = Int(header.width), h = Int(header.height)
        do {
            let q = try DepthPayloadCodec.decode(body, width: w, height: h, codec: header.codec)
            return (header, q)
        } catch {
            throw DepthPayloadError.sizeMismatch
        }
    }
}

/// Model output → spec depth data: resize to the requested size, 0.5 %/99.5 % bounds, quantise,
/// `DEFLATE_UP`, header.
public final class DepthFrameEncoder {
    public let width: Int
    public let height: Int
    public let codec: DepthCodec
    private let deflater: RawDeflater

    public init(width: Int, height: Int, codec: DepthCodec, deflater: RawDeflater? = nil) throws {
        precondition(width > 0 && height > 0 && width <= 0xffff && height <= 0xffff)
        self.width = width
        self.height = height
        self.codec = codec
        // level 1: ~0.9 ms vs ~8 ms for level 6 on a 512x288 frame (M1 Max), ~40 % larger; depth
        // latency matters more than its few Mbit/s (the spec allows any encoder: decoding is identical)
        self.deflater = try deflater ?? ZlibRawDeflater(level: 1)
    }

    public struct Output {
        public let payload: Data
        public let lo: Float
        public let hi: Float
    }

    public func encode(_ map: DepthMap, modelNs: UInt64) throws -> Output {
        let values = (map.width == width && map.height == height) ? map.values
            : Resampler.resize(map, width: width, height: height)
        let (lo, hi) = Quantiser.bounds(of: values)
        let q = Quantiser.quantise(values, lo: lo, hi: hi)
        let pixels = try DepthPayloadCodec.encode(q, width: width, height: height, codec: codec, deflater: deflater)
        let ms10 = UInt16(min(Double(UInt16.max), (Double(modelNs) / 100_000).rounded()))
        let header = DepthPayloadHeader(width: UInt16(width), height: UInt16(height), codec: codec,
                                        lo: lo, hi: hi, modelMs10: ms10)
        return Output(payload: DepthPayload.build(header, pixelData: pixels), lo: lo, hi: hi)
    }
}
