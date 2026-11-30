import Foundation

/// Errors raised while decoding untrusted bytes. Decoding never traps: every read is bounds-checked.
public enum WireError: Error, Equatable, CustomStringConvertible {
    /// The input ended before a field that the current protocol version requires.
    case truncated(needed: Int, available: Int)
    /// A field holds a value outside its allowed range (string too long, bad magic, invalid count...).
    case invalidField(String)
    /// A string is not valid UTF-8.
    case invalidUTF8

    public var description: String {
        switch self {
        case let .truncated(needed, available): return "truncated: need \(needed) bytes, have \(available)"
        case let .invalidField(name): return "invalid field: \(name)"
        case .invalidUTF8: return "invalid UTF-8"
        }
    }
}

/// Big-endian writer for wire structures.
public struct ByteWriter {
    public private(set) var data: Data

    public init(capacity: Int = 64) {
        data = Data()
        data.reserveCapacity(capacity)
    }

    public mutating func u8(_ v: UInt8) { data.append(v) }

    public mutating func u16(_ v: UInt16) {
        data.append(UInt8(truncatingIfNeeded: v >> 8))
        data.append(UInt8(truncatingIfNeeded: v))
    }

    public mutating func u32(_ v: UInt32) {
        for shift in stride(from: 24, through: 0, by: -8) { data.append(UInt8(truncatingIfNeeded: v >> UInt32(shift))) }
    }

    public mutating func u64(_ v: UInt64) {
        for shift in stride(from: 56, through: 0, by: -8) { data.append(UInt8(truncatingIfNeeded: v >> UInt64(shift))) }
    }

    public mutating func i16(_ v: Int16) { u16(UInt16(bitPattern: v)) }
    public mutating func i32(_ v: Int32) { u32(UInt32(bitPattern: v)) }
    public mutating func f32(_ v: Float) { u32(v.bitPattern) }

    public mutating func raw<C: Collection>(_ bytes: C) where C.Element == UInt8 { data.append(contentsOf: bytes) }

    /// u16 length + UTF-8. The caller must respect the length cap; `truncating` cuts at a scalar boundary.
    public mutating func string(_ s: String, maxBytes: Int = WireLimits.maxString) {
        var utf8 = Array(s.utf8)
        if utf8.count > maxBytes {
            // Cut on a UTF-8 scalar boundary so the receiver still sees valid UTF-8.
            var cut = maxBytes
            while cut > 0 && (utf8[cut] & 0xC0) == 0x80 { cut -= 1 }
            utf8 = Array(utf8[0..<cut])
        }
        u16(UInt16(utf8.count))
        data.append(contentsOf: utf8)
    }

    /// u16 length + bytes.
    public mutating func bytes(_ b: Data) {
        let n = min(b.count, Int(UInt16.max))
        u16(UInt16(n))
        data.append(b.prefix(n))
    }
}

/// Big-endian, bounds-checked reader over a byte buffer. All reads throw `WireError.truncated` at the end.
public struct ByteReader {
    @usableFromInline let bytes: [UInt8]
    public private(set) var offset: Int

    public init(_ data: Data) {
        bytes = [UInt8](data)
        offset = 0
    }

    public init(_ bytes: [UInt8]) {
        self.bytes = bytes
        offset = 0
    }

    public var remaining: Int { bytes.count - offset }

    @inline(__always)
    private mutating func need(_ n: Int) throws {
        if n < 0 || remaining < n { throw WireError.truncated(needed: offset + n, available: bytes.count) }
    }

    public mutating func u8() throws -> UInt8 {
        try need(1)
        defer { offset += 1 }
        return bytes[offset]
    }

    public mutating func u16() throws -> UInt16 {
        try need(2)
        defer { offset += 2 }
        return UInt16(bytes[offset]) << 8 | UInt16(bytes[offset + 1])
    }

    public mutating func u32() throws -> UInt32 {
        try need(4)
        var v: UInt32 = 0
        for i in 0..<4 { v = v << 8 | UInt32(bytes[offset + i]) }
        offset += 4
        return v
    }

    public mutating func u64() throws -> UInt64 {
        try need(8)
        var v: UInt64 = 0
        for i in 0..<8 { v = v << 8 | UInt64(bytes[offset + i]) }
        offset += 8
        return v
    }

    public mutating func i16() throws -> Int16 { Int16(bitPattern: try u16()) }
    public mutating func i32() throws -> Int32 { Int32(bitPattern: try u32()) }
    public mutating func f32() throws -> Float { Float(bitPattern: try u32()) }

    public mutating func raw(_ n: Int) throws -> Data {
        try need(n)
        defer { offset += n }
        return Data(bytes[offset..<(offset + n)])
    }

    public mutating func rest() -> Data {
        defer { offset = bytes.count }
        return Data(bytes[offset..<bytes.count])
    }

    public mutating func string(maxBytes: Int = WireLimits.maxString) throws -> String {
        let n = Int(try u16())
        if n > maxBytes { throw WireError.invalidField("string length \(n) > \(maxBytes)") }
        let raw = try raw(n)
        guard let s = String(data: raw, encoding: .utf8) else { throw WireError.invalidUTF8 }
        return s
    }

    public mutating func bytesField() throws -> Data {
        let n = Int(try u16())
        return try raw(n)
    }
}

public enum Hex {
    public static func encode<C: Sequence>(_ bytes: C) -> String where C.Element == UInt8 {
        let digits = Array("0123456789abcdef".utf8)
        var out = [UInt8]()
        for b in bytes {
            out.append(digits[Int(b >> 4)])
            out.append(digits[Int(b & 0x0F)])
        }
        return String(decoding: out, as: UTF8.self)
    }

    public static func decode(_ s: String) -> Data? {
        let chars = Array(s.utf8)
        guard chars.count % 2 == 0 else { return nil }
        var out = Data(capacity: chars.count / 2)
        func nibble(_ c: UInt8) -> UInt8? {
            switch c {
            case 0x30...0x39: return c - 0x30
            case 0x41...0x46: return c - 0x41 + 10
            case 0x61...0x66: return c - 0x61 + 10
            default: return nil
            }
        }
        var i = 0
        while i < chars.count {
            guard let hi = nibble(chars[i]), let lo = nibble(chars[i + 1]) else { return nil }
            out.append(hi << 4 | lo)
            i += 2
        }
        return out
    }
}

/// Constant-time byte comparison (length leak only).
public func constantTimeEquals(_ a: Data, _ b: Data) -> Bool {
    guard a.count == b.count else { return false }
    var diff: UInt8 = 0
    a.withUnsafeBytes { pa in
        b.withUnsafeBytes { pb in
            for i in 0..<a.count { diff |= pa[i] ^ pb[i] }
        }
    }
    return diff == 0
}
