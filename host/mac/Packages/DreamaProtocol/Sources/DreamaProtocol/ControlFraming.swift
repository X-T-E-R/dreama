import Foundation

/// One control-channel frame: `u32 length` (type + payload) + `u8 type` + payload.
public struct ControlFrame: Equatable {
    public var type: UInt8
    public var payload: Data

    public init(type: UInt8, payload: Data) {
        self.type = type
        self.payload = payload
    }

    /// Serialises the frame. Payloads longer than 65535 bytes are a programming error: they are cut so
    /// the result is still a valid frame (the caller's encoders never produce them).
    public func encoded() -> Data {
        let body = payload.prefix(WireLimits.maxFrameLength - 1)
        var w = ByteWriter(capacity: 5 + body.count)
        w.u32(UInt32(1 + body.count))
        w.u8(type)
        w.raw(body)
        return w.data
    }
}

public enum ControlFramingError: Error, Equatable {
    /// `length` outside `1...65536`. The stream cannot be resynchronised; the connection must end
    /// with `BYE(reason=3)`.
    case invalidLength(UInt32)
}

/// Streaming decoder for control frames: accepts arbitrary chunking (byte at a time, many frames per
/// chunk) and holds at most one frame's worth of buffered bytes.
public struct ControlFrameDecoder {
    private var buffer = Data()
    private var failed = false

    public init() {}

    /// Bytes currently buffered (bounded by 4 + 65536).
    public var bufferedCount: Int { buffer.count }

    /// Appends `chunk` and returns every complete frame. After an error the decoder stays failed.
    public mutating func feed(_ chunk: Data) throws -> [ControlFrame] {
        if failed { throw ControlFramingError.invalidLength(0) }
        buffer.append(chunk)
        var frames: [ControlFrame] = []
        while true {
            guard buffer.count >= 4 else { break }
            let base = buffer.startIndex
            var length: UInt32 = 0
            for i in 0..<4 { length = length << 8 | UInt32(buffer[base + i]) }
            guard length >= UInt32(WireLimits.minFrameLength), length <= UInt32(WireLimits.maxFrameLength) else {
                failed = true
                buffer.removeAll()
                throw ControlFramingError.invalidLength(length)
            }
            let total = 4 + Int(length)
            guard buffer.count >= total else { break }
            let type = buffer[base + 4]
            let payload = Data(buffer[(base + 5)..<(base + total)])
            frames.append(ControlFrame(type: type, payload: payload))
            buffer.removeSubrange(base..<(base + total))
        }
        if buffer.isEmpty { buffer = Data() } // drop the grown backing store between frames
        return frames
    }
}
