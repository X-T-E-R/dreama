import Foundation

/// Minimal reader for NumPy `.npy` float arrays (benchmarks and tests on recorded depth maps).
public enum NpyReader {
    public enum NpyError: Error, CustomStringConvertible {
        case malformed(String)
        public var description: String { if case .malformed(let s) = self { return "npy: \(s)" }; return "npy" }
    }

    /// Reads a little-endian float16/32/64 array whose last two dimensions are H×W.
    public static func readDepthMap(_ url: URL) throws -> DepthMap {
        let data = try Data(contentsOf: url)
        guard data.count > 10, data.prefix(6) == Data([0x93]) + Data("NUMPY".utf8) else {
            throw NpyError.malformed("bad magic")
        }
        let major = data[6]
        let headerLength: Int
        let headerStart: Int
        if major == 1 {
            headerLength = Int(data[8]) | Int(data[9]) << 8
            headerStart = 10
        } else {
            headerLength = Int(data[8]) | Int(data[9]) << 8 | Int(data[10]) << 16 | Int(data[11]) << 24
            headerStart = 12
        }
        guard let header = String(data: data[headerStart..<headerStart + headerLength], encoding: .ascii) else {
            throw NpyError.malformed("header")
        }
        guard !header.contains("'fortran_order': True") else { throw NpyError.malformed("fortran order") }
        let descr: String
        if header.contains("'<f4'") { descr = "f4" } else if header.contains("'<f2'") { descr = "f2" }
        else if header.contains("'<f8'") { descr = "f8" } else { throw NpyError.malformed("dtype") }
        guard let open = header.range(of: "'shape': ("), let close = header[open.upperBound...].firstIndex(of: ")") else {
            throw NpyError.malformed("shape")
        }
        let dims = header[open.upperBound..<close].split(separator: ",")
            .compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }
        guard dims.count >= 2 else { throw NpyError.malformed("rank") }
        let h = dims[dims.count - 2], w = dims[dims.count - 1]
        let count = dims.reduce(1, *)
        guard count == w * h else { throw NpyError.malformed("only one H×W map per file") }
        let body = data[(headerStart + headerLength)...]
        let itemSize = descr == "f2" ? 2 : (descr == "f4" ? 4 : 8)
        guard body.count >= count * itemSize else { throw NpyError.malformed("truncated data") }
        var values = [Float](repeating: 0, count: count)
        body.withUnsafeBytes { raw in
            switch descr {
            case "f4":
                for i in 0..<count { values[i] = Float(bitPattern: UInt32(littleEndian: raw.loadUnaligned(fromByteOffset: i * 4, as: UInt32.self))) }
            case "f2":
                for i in 0..<count { values[i] = Float(Float16(bitPattern: UInt16(littleEndian: raw.loadUnaligned(fromByteOffset: i * 2, as: UInt16.self)))) }
            default:
                for i in 0..<count { values[i] = Float(Double(bitPattern: UInt64(littleEndian: raw.loadUnaligned(fromByteOffset: i * 8, as: UInt64.self)))) }
            }
        }
        return DepthMap(width: w, height: h, values: values)
    }
}
