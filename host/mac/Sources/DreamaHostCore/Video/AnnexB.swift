import Foundation

/// AVCC/HVCC (length-prefixed NAL units, as VideoToolbox emits them) to an Annex B byte stream.
public enum AnnexB {
    public static let startCode: [UInt8] = [0, 0, 0, 1]

    public enum ConversionError: Error, Equatable {
        case truncated
        case badLengthSize(Int)
    }

    /// Converts one access unit. `parameterSets` (VPS/SPS/PPS or SPS/PPS, without start codes) are
    /// written first, each with a start code.
    public static func convert(_ avcc: UnsafeRawBufferPointer, nalLengthSize: Int,
                               parameterSets: [Data] = []) throws -> Data {
        guard (1...4).contains(nalLengthSize) else { throw ConversionError.badLengthSize(nalLengthSize) }
        var out = Data()
        out.reserveCapacity(avcc.count + parameterSets.reduce(0) { $0 + $1.count + 4 } + 64)
        for ps in parameterSets {
            out.append(contentsOf: startCode)
            out.append(ps)
        }
        var offset = 0
        while offset < avcc.count {
            guard offset + nalLengthSize <= avcc.count else { throw ConversionError.truncated }
            var length = 0
            for i in 0..<nalLengthSize { length = length << 8 | Int(avcc[offset + i]) }
            offset += nalLengthSize
            guard length > 0 else { continue }
            guard offset + length <= avcc.count else { throw ConversionError.truncated }
            out.append(contentsOf: startCode)
            out.append(contentsOf: UnsafeRawBufferPointer(rebasing: avcc[offset..<offset + length]))
            offset += length
        }
        return out
    }

    public static func convert(_ avcc: Data, nalLengthSize: Int, parameterSets: [Data] = []) throws -> Data {
        try avcc.withUnsafeBytes { try convert($0, nalLengthSize: nalLengthSize, parameterSets: parameterSets) }
    }

    /// Splits an Annex B stream into NAL units (without start codes); accepts 3- and 4-byte codes.
    public static func nalUnits(_ stream: Data) -> [Data] {
        let bytes = [UInt8](stream)
        var units: [Data] = []
        var i = 0, start = -1
        while i + 2 < bytes.count {
            if bytes[i] == 0, bytes[i + 1] == 0, bytes[i + 2] == 1 {
                if start >= 0 {
                    var end = i
                    if end > start, bytes[end - 1] == 0 { end -= 1 }
                    units.append(Data(bytes[start..<end]))
                }
                i += 3
                start = i
            } else {
                i += 1
            }
        }
        if start >= 0, start < bytes.count { units.append(Data(bytes[start...])) }
        return units
    }
}
