import Compression
import Foundation
import zlib

/// `DEFLATE_UP`: an "up" predictor followed by raw DEFLATE (RFC 1951, no zlib/gzip wrapper).
///
/// ```
/// f[0][0] = q[0][0]
/// f[0][x] = (q[0][x] − q[0][x−1]) mod 256      x ≥ 1
/// f[y][x] = (q[y][x] − q[y−1][x]) mod 256      y ≥ 1
/// ```
public enum UpPredictor {
    public static func filter(_ q: [UInt8], width: Int, height: Int) -> [UInt8] {
        precondition(q.count == width * height && width > 0 && height > 0, "size mismatch")
        var f = [UInt8](repeating: 0, count: q.count)
        q.withUnsafeBufferPointer { src in
            f.withUnsafeMutableBufferPointer { dst in
                dst[0] = src[0]
                for x in 1..<width { dst[x] = src[x] &- src[x - 1] }
                var row = width
                while row < q.count {
                    for x in 0..<width { dst[row + x] = src[row + x] &- src[row + x - width] }
                    row += width
                }
            }
        }
        return f
    }

    public static func unfilter(_ f: [UInt8], width: Int, height: Int) -> [UInt8] {
        precondition(f.count == width * height && width > 0 && height > 0, "size mismatch")
        var q = f
        q.withUnsafeMutableBufferPointer { p in
            for x in 1..<width { p[x] = p[x] &+ p[x - 1] }
            var row = width
            while row < p.count {
                for x in 0..<width { p[row + x] = p[row + x] &+ p[row + x - width] }
                row += width
            }
        }
        return q
    }
}

public enum DeflateError: Error, CustomStringConvertible {
    case initFailed(Int32)
    case compressFailed(Int32)
    case decompressFailed(String)
    case sizeMismatch(expected: Int, got: Int)

    public var description: String {
        switch self {
        case .initFailed(let c): return "zlib init failed (\(c))"
        case .compressFailed(let c): return "deflate failed (\(c))"
        case .decompressFailed(let s): return "inflate failed: \(s)"
        case .sizeMismatch(let e, let g): return "decoded \(g) bytes, expected \(e)"
        }
    }
}

/// Raw DEFLATE compressor. Not thread-safe: use one per encoding queue.
public protocol RawDeflater: AnyObject {
    var label: String { get }
    func compress(_ input: [UInt8]) throws -> [UInt8]
}

/// System libz (`deflateInit2` with `windowBits = −15`), level selectable. Reuses its stream
/// state between frames (`deflateReset`), so per-frame setup is free.
public final class ZlibRawDeflater: RawDeflater {
    public let level: Int32
    private var stream = z_stream()
    private var ready = false

    public var label: String { "zlib-\(level)" }

    public init(level: Int32 = 6) throws {
        self.level = level
        let rc = deflateInit2_(&stream, level, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY,
                               ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard rc == Z_OK else { throw DeflateError.initFailed(rc) }
        ready = true
    }

    deinit {
        if ready { deflateEnd(&stream) }
    }

    public func compress(_ input: [UInt8]) throws -> [UInt8] {
        deflateReset(&stream)
        let bound = Int(deflateBound(&stream, uLong(input.count)))
        var output = [UInt8](repeating: 0, count: bound)
        var input = input
        let produced: Int = try input.withUnsafeMutableBufferPointer { inBuf in
            try output.withUnsafeMutableBufferPointer { outBuf in
                stream.next_in = inBuf.baseAddress
                stream.avail_in = uInt(inBuf.count)
                stream.next_out = outBuf.baseAddress
                stream.avail_out = uInt(outBuf.count)
                let rc = deflate(&stream, Z_FINISH)
                stream.next_in = nil
                stream.next_out = nil
                guard rc == Z_STREAM_END else { throw DeflateError.compressFailed(rc) }
                return outBuf.count - Int(stream.avail_out)
            }
        }
        output.removeSubrange(produced...)
        return output
    }
}

/// Apple's Compression framework, `COMPRESSION_ZLIB`, which emits raw DEFLATE (no zlib header)
/// at a fixed level (documented as level 5).
public final class AppleRawDeflater: RawDeflater {
    private let scratch: UnsafeMutableRawPointer
    public var label: String { "compression-zlib" }

    public init() {
        scratch = .allocate(byteCount: max(1, compression_encode_scratch_buffer_size(COMPRESSION_ZLIB)),
                            alignment: 16)
    }

    deinit { scratch.deallocate() }

    public func compress(_ input: [UInt8]) throws -> [UInt8] {
        // stored-block worst case: 5 bytes per 64 KiB block plus slack
        let capacity = input.count + input.count / 1000 + 64
        var output = [UInt8](repeating: 0, count: capacity)
        let n = input.withUnsafeBufferPointer { src in
            output.withUnsafeMutableBufferPointer { dst in
                compression_encode_buffer(dst.baseAddress!, capacity, src.baseAddress!, src.count,
                                          scratch, COMPRESSION_ZLIB)
            }
        }
        guard n > 0 else { throw DeflateError.compressFailed(0) }
        output.removeSubrange(n...)
        return output
    }
}

/// Raw DEFLATE decoders, used by the probe client and the tests.
public enum RawInflate {
    /// Inflates with system libz and requires exactly `expectedSize` output bytes.
    public static func zlib(_ input: [UInt8], expectedSize: Int) throws -> [UInt8] {
        var stream = z_stream()
        var rc = inflateInit2_(&stream, -15, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size))
        guard rc == Z_OK else { throw DeflateError.initFailed(rc) }
        defer { inflateEnd(&stream) }
        // one spare byte detects "more output than expected"
        var output = [UInt8](repeating: 0, count: expectedSize + 1)
        var input = input
        let produced: Int = input.withUnsafeMutableBufferPointer { inBuf in
            output.withUnsafeMutableBufferPointer { outBuf in
                stream.next_in = inBuf.baseAddress
                stream.avail_in = uInt(inBuf.count)
                stream.next_out = outBuf.baseAddress
                stream.avail_out = uInt(outBuf.count)
                rc = inflate(&stream, Z_FINISH)
                return outBuf.count - Int(stream.avail_out)
            }
        }
        guard rc == Z_STREAM_END else { throw DeflateError.decompressFailed("zlib rc \(rc)") }
        guard produced == expectedSize else { throw DeflateError.sizeMismatch(expected: expectedSize, got: produced) }
        output.removeLast()
        return output
    }

    /// Inflates with Apple's Compression framework (`COMPRESSION_ZLIB` decodes raw DEFLATE).
    public static func apple(_ input: [UInt8], expectedSize: Int) throws -> [UInt8] {
        var output = [UInt8](repeating: 0, count: expectedSize + 1)
        let n = input.withUnsafeBufferPointer { src in
            output.withUnsafeMutableBufferPointer { dst in
                compression_decode_buffer(dst.baseAddress!, dst.count, src.baseAddress!, src.count,
                                          nil, COMPRESSION_ZLIB)
            }
        }
        guard n == expectedSize else { throw DeflateError.sizeMismatch(expected: expectedSize, got: n) }
        output.removeLast()
        return output
    }
}

/// Encodes / decodes the pixel payload of a depth frame.
public enum DepthPayloadCodec {
    public static func encode(_ q: [UInt8], width: Int, height: Int, codec: DepthCodec,
                              deflater: RawDeflater) throws -> [UInt8] {
        switch codec {
        case .none: return q
        case .deflateUp: return try deflater.compress(UpPredictor.filter(q, width: width, height: height))
        }
    }

    public static func decode(_ payload: [UInt8], width: Int, height: Int, codec: DepthCodec) throws -> [UInt8] {
        let expected = width * height
        switch codec {
        case .none:
            guard payload.count == expected else { throw DeflateError.sizeMismatch(expected: expected, got: payload.count) }
            return payload
        case .deflateUp:
            let filtered = try RawInflate.zlib(payload, expectedSize: expected)
            return UpPredictor.unfilter(filtered, width: width, height: height)
        }
    }
}
