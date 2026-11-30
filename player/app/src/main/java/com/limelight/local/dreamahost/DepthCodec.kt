package com.limelight.local.dreamahost

import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** A depth map from the Mac, matched to the video frame it was computed from (spec "深度"). */
class DepthFrame(
    val frameId: Long,
    val width: Int,
    val height: Int,
    /** 0 = raw relative inverse depth (larger = nearer); 1 = post-processed 0..1 (stage 2). */
    val kind: Int,
    val flags: Int,
    val lo: Float,
    val hi: Float,
    val modelMs10: Int,
    /** width × height u8 samples, row-major, top row first. `value = lo + (hi − lo) × q / 255`. */
    val q: ByteArray,
    val captureTimeNs: Long,
    val hostDelayUs: Long,
    /** Headset monotonic time when the last fragment arrived. */
    val receivedAtNs: Long,
) {
    fun value(index: Int): Float = lo + (hi - lo) * (q[index].toInt() and 0xFF) / 255f
}

/** The 20-byte depth data header. */
class DepthDataHeader(
    val width: Int,
    val height: Int,
    val kind: Int,
    val format: Int,
    val codec: Int,
    val flags: Int,
    val lo: Float,
    val hi: Float,
    val modelMs10: Int,
) {
    fun encode(): ByteArray = ByteWriter(SIZE).u16(width).u16(height).u8(kind).u8(format).u8(codec).u8(flags)
        .f32(lo).f32(hi).u16(modelMs10).u16(0).toByteArray()

    companion object {
        const val SIZE = 20
        const val FORMAT_U8_LINEAR = 0
        const val CODEC_NONE = 0
        const val CODEC_DEFLATE_UP = 1

        fun decode(r: ByteReader): DepthDataHeader {
            val w = r.u16(); val h = r.u16(); val kind = r.u8(); val format = r.u8(); val codec = r.u8()
            val flags = r.u8(); val lo = r.f32(); val hi = r.f32(); val ms = r.u16(); r.u16()
            return DepthDataHeader(w, h, kind, format, codec, flags, lo, hi, ms)
        }
    }
}

/** Sanity checks on STREAM_STARTED before the headset sizes buffers and sockets from it. */
object StreamStartedCheck {
    /** Null when [m] is usable, otherwise what is wrong with it (a protocol error). */
    fun problem(m: ControlMessage.StreamStarted): String? = problem(m.udpPort, m.depthWidth, m.depthHeight)

    fun problem(udpPort: Int, depthWidth: Int, depthHeight: Int): String? {
        if (udpPort !in 1..65535) return "udpPort $udpPort"
        return depthProblem(depthWidth, depthHeight)
    }

    /** 0 × 0 means no depth; otherwise both sides must be set and the map no larger than [DepthCodec.MAX_SAMPLES]. */
    fun depthProblem(depthWidth: Int, depthHeight: Int): String? {
        if (depthWidth !in 0..0xFFFF || depthHeight !in 0..0xFFFF) return "depth size ${depthWidth}x$depthHeight"
        if ((depthWidth == 0) != (depthHeight == 0)) return "depth size ${depthWidth}x$depthHeight"
        if (depthWidth.toLong() * depthHeight > DepthCodec.MAX_SAMPLES) return "depth size ${depthWidth}x$depthHeight"
        return null
    }
}

object DepthCodec {
    /** Upper bound on decoded samples (4096 × 4096) so a hostile header cannot exhaust memory. */
    const val MAX_SAMPLES = 4096 * 4096

    /**
     * Decodes a reassembled DEPTH frame. Throws [ProtocolException] for unknown kind/format/codec,
     * a zero or oversized geometry, a geometry other than the negotiated [expectedWidth] × [expectedHeight]
     * (STREAM_STARTED; 0 × 0 skips that check), or any size mismatch (the spec requires discarding such frames).
     */
    fun decode(
        frameId: Long,
        data: ByteArray,
        captureTimeNs: Long = 0,
        hostDelayUs: Long = 0,
        receivedAtNs: Long = 0,
        inflater: Inflater? = null,
        expectedWidth: Int = 0,
        expectedHeight: Int = 0,
    ): DepthFrame {
        val r = ByteReader(data)
        val h = DepthDataHeader.decode(r)
        if (h.kind != 0 && h.kind != 1) throw ProtocolException("depth kind ${h.kind}")
        if (h.format != DepthDataHeader.FORMAT_U8_LINEAR) throw ProtocolException("depth format ${h.format}")
        val samples = h.width.toLong() * h.height
        if (samples <= 0 || samples > MAX_SAMPLES) throw ProtocolException("depth size ${h.width}x${h.height}")
        if ((expectedWidth != 0 || expectedHeight != 0) && (h.width != expectedWidth || h.height != expectedHeight)) {
            throw ProtocolException("depth size ${h.width}x${h.height}, negotiated ${expectedWidth}x$expectedHeight")
        }
        val n = samples.toInt()
        val q = when (h.codec) {
            DepthDataHeader.CODEC_NONE -> {
                if (r.remaining != n) throw ProtocolException("depth NONE ${r.remaining} != $n")
                r.bytes(n)
            }
            DepthDataHeader.CODEC_DEFLATE_UP -> {
                val filtered = inflateExact(data, r.position, r.remaining, n, inflater)
                unfilterUp(filtered, h.width, h.height)
                filtered
            }
            else -> throw ProtocolException("depth codec ${h.codec}")
        }
        var lo = h.lo
        var hi = h.hi
        if (!lo.isFinite() || !hi.isFinite()) throw ProtocolException("depth range not finite")
        if (hi <= lo) hi = lo + 1e-6f
        return DepthFrame(frameId, h.width, h.height, h.kind, h.flags, lo, hi, h.modelMs10, q,
            captureTimeNs, hostDelayUs, receivedAtNs)
    }

    /** Raw DEFLATE (RFC 1951, no zlib/gzip wrapper) that must produce exactly [expected] bytes. */
    fun inflateExact(src: ByteArray, off: Int, len: Int, expected: Int, reuse: Inflater? = null): ByteArray {
        val inf = reuse ?: Inflater(true)
        try {
            inf.reset()
            inf.setInput(src, off, len)
            val out = ByteArray(expected)
            var filled = 0
            while (filled < expected) {
                val got = inf.inflate(out, filled, expected - filled)
                if (got == 0) break // finished early, truncated input, or a preset dictionary
                filled += got
            }
            if (filled != expected) throw ProtocolException("depth inflated $filled != $expected")
            if (!inf.finished()) {
                // More output than expected, or a stream that never terminates: both are mismatches.
                val probe = ByteArray(1)
                val extra = inf.inflate(probe)
                if (extra > 0 || !inf.finished()) throw ProtocolException("depth stream longer than $expected")
            }
            return out
        } catch (e: DataFormatException) {
            throw ProtocolException("depth deflate: ${e.message}")
        } finally {
            if (reuse == null) inf.end()
        }
    }

    /** In place: q[0][x] = f[0][x] + q[0][x−1]; q[y][x] = f[y][x] + q[y−1][x] (mod 256). */
    fun unfilterUp(buf: ByteArray, width: Int, height: Int) {
        for (x in 1 until width) buf[x] = (buf[x] + buf[x - 1]).toByte()
        for (y in 1 until height) {
            val row = y * width
            val prev = row - width
            for (x in 0 until width) buf[row + x] = (buf[row + x] + buf[prev + x]).toByte()
        }
    }

    /** The inverse of [unfilterUp]; returns a new array. */
    fun filterUp(q: ByteArray, width: Int, height: Int): ByteArray {
        require(q.size == width * height)
        val f = ByteArray(q.size)
        if (q.isEmpty()) return f
        f[0] = q[0]
        for (x in 1 until width) f[x] = (q[x] - q[x - 1]).toByte()
        for (y in 1 until height) {
            val row = y * width
            for (x in 0 until width) f[row + x] = (q[row + x] - q[row - width + x]).toByte()
        }
        return f
    }
}
