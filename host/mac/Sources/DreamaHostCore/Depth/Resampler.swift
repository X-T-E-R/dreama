import Accelerate

/// Resizes float maps with vImage (no Core Image, no GPU round trip).
public enum Resampler {
    /// Scales `map` to `width × height`. Identity sizes return the values unchanged.
    public static func resize(_ map: DepthMap, width: Int, height: Int) -> [Float] {
        precondition(width > 0 && height > 0, "target size must be positive")
        if map.width == width && map.height == height { return map.values }
        var src = map.values
        var dst = [Float](repeating: 0, count: width * height)
        let status: vImage_Error = src.withUnsafeMutableBytes { srcBytes in
            dst.withUnsafeMutableBytes { dstBytes in
                var srcBuffer = vImage_Buffer(data: srcBytes.baseAddress, height: vImagePixelCount(map.height),
                                              width: vImagePixelCount(map.width),
                                              rowBytes: map.width * MemoryLayout<Float>.stride)
                var dstBuffer = vImage_Buffer(data: dstBytes.baseAddress, height: vImagePixelCount(height),
                                              width: vImagePixelCount(width),
                                              rowBytes: width * MemoryLayout<Float>.stride)
                // Lanczos (the default); kvImageEdgeExtend keeps the border from fading to black
                return vImageScale_PlanarF(&srcBuffer, &dstBuffer, nil, vImage_Flags(kvImageEdgeExtend))
            }
        }
        if status != kvImageNoError {
            // vImage only fails on invalid buffers, which the preconditions rule out; fall back to
            // nearest neighbour rather than returning garbage
            return nearest(map, width: width, height: height)
        }
        return dst
    }

    static func nearest(_ map: DepthMap, width: Int, height: Int) -> [Float] {
        var out = [Float](repeating: 0, count: width * height)
        for y in 0..<height {
            let sy = min(map.height - 1, y * map.height / height)
            for x in 0..<width {
                let sx = min(map.width - 1, x * map.width / width)
                out[y * width + x] = map.values[sy * map.width + sx]
            }
        }
        return out
    }
}
