import Accelerate

/// Percentile estimation and 8-bit quantisation of depth maps.
public enum Quantiser {
    public static let lowPercentile: Double = 0.005
    public static let highPercentile: Double = 0.995
    /// Minimum `hi − lo`; when the picture is flat `hi` becomes `lo + minimumSpan`.
    public static let minimumSpan: Float = 1e-6

    /// The p0.5 / p99.5 bounds used as `lo` / `hi` for a raw (kind 0) frame.
    public static func bounds(of values: [Float]) -> (lo: Float, hi: Float) {
        let p = percentiles(values, [lowPercentile, highPercentile])
        var lo = p[0], hi = p[1]
        if !lo.isFinite { lo = 0 }
        if !hi.isFinite || hi <= lo { hi = lo + minimumSpan }
        return (lo, hi)
    }

    /// Exact percentiles with linear interpolation between ranks (numpy's default), ignoring
    /// NaN/±inf. Quickselect on a copy, O(n): a histogram is cheaper but a single extreme outlier
    /// makes its bins too coarse to locate p99.5 at all.
    public static func percentiles(_ values: [Float], _ fractions: [Double]) -> [Float] {
        var a = values.filter(\.isFinite)
        let n = a.count
        guard n > 0 else { return fractions.map { _ in 0 } }
        // ascending order of rank so each selection only narrows the range above the previous one
        let order = fractions.indices.sorted { fractions[$0] < fractions[$1] }
        var result = [Float](repeating: 0, count: fractions.count)
        a.withUnsafeMutableBufferPointer { buf in
            var from = 0
            for index in order {
                let position = max(0, min(1, fractions[index])) * Double(n - 1)
                let k = Int(position.rounded(.down))
                select(buf, k, from: from)
                from = k
                var value = buf[k]
                let t = Float(position - Double(k))
                if t > 0, k + 1 < n {
                    // after selection everything right of k is ≥ buf[k]: the next rank is their minimum
                    var next = buf[k + 1]
                    for i in (k + 2)..<n where buf[i] < next { next = buf[i] }
                    value += (next - value) * t
                }
                result[index] = value
            }
        }
        return result
    }

    /// Hoare quickselect: afterwards `a[k]` is the k-th smallest of `a[from...]`, everything in
    /// `a[from..<k]` is ≤ it and everything after it is ≥ it.
    static func select(_ a: UnsafeMutableBufferPointer<Float>, _ k: Int, from: Int) {
        var l = from, r = a.count - 1
        while r > l {
            let m = l + (r - l) / 2
            if a[m] < a[l] { a.swapAt(m, l) }
            if a[r] < a[l] { a.swapAt(r, l) }
            if a[r] < a[m] { a.swapAt(r, m) }
            let pivot = a[m]
            var i = l, j = r
            while i <= j {
                while a[i] < pivot { i += 1 }
                while a[j] > pivot { j -= 1 }
                if i <= j {
                    a.swapAt(i, j)
                    i += 1
                    j -= 1
                }
            }
            if k <= j { r = j } else if k >= i { l = i } else { return }
        }
    }

    /// Quantises a full map: `q = round((v − lo) / (hi − lo) × 255)` clamped to 0...255 (NaN → 0).
    public static func quantise(_ values: [Float], lo: Float, hi: Float) -> [UInt8] {
        let n = values.count
        var out = [UInt8](repeating: 0, count: n)
        guard n > 0 else { return out }
        let span = max(hi - lo, minimumSpan)
        var scale = 255 / span
        var offset = -lo * scale
        var scaled = [Float](repeating: 0, count: n)
        vDSP_vsmsa(values, 1, &scale, &offset, &scaled, 1, vDSP_Length(n))
        var zero: Float = 0, top: Float = 255
        vDSP_vclip(scaled, 1, &zero, &top, &scaled, 1, vDSP_Length(n))
        // NaN survives vclip; map it to 0 explicitly
        out.withUnsafeMutableBufferPointer { dst in
            scaled.withUnsafeBufferPointer { src in
                for i in 0..<n {
                    let v = src[i]
                    dst[i] = v.isNaN ? 0 : UInt8(v + 0.5)
                }
            }
        }
        return out
    }

    /// Inverse of `quantise` for one value: `lo + (hi − lo) × q / 255`.
    @inline(__always)
    public static func dequantise(_ q: UInt8, lo: Float, hi: Float) -> Float {
        lo + (hi - lo) * Float(q) / 255
    }
}
