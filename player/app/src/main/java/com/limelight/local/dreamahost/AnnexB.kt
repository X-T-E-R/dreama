package com.limelight.local.dreamahost

/** Annex B helpers for the video path: where the NAL units are and which carry parameter sets. */
object AnnexB {
    /** A NAL unit's payload (after the start code) inside the access unit. */
    data class Nal(val offset: Int, val length: Int, val type: Int)

    /**
     * The decoder's codec-specific data, in Annex B with start codes: HEVC wants VPS+SPS+PPS together in
     * csd-0; H.264 wants SPS in csd-0 and PPS in csd-1.
     */
    class ParameterSets(val csd0: ByteArray, val csd1: ByteArray?) {
        fun sameAs(other: ParameterSets?): Boolean = other != null && csd0.contentEquals(other.csd0) &&
            ((csd1 == null && other.csd1 == null) ||
                (csd1 != null && other.csd1 != null && csd1.contentEquals(other.csd1)))
    }

    private val START = byteArrayOf(0, 0, 0, 1)

    fun nalType(first: Byte, hevc: Boolean): Int =
        if (hevc) (first.toInt() ushr 1) and 0x3F else first.toInt() and 0x1F

    /** Every NAL unit, split on 3- or 4-byte start codes. */
    fun split(data: ByteArray, hevc: Boolean): List<Nal> {
        val out = ArrayList<Nal>(8)
        var i = 0
        var start = -1
        val n = data.size
        while (i + 2 < n) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var end = i
                    // A 4-byte start code's leading zero (and trailing zeros) belong to neither unit.
                    while (end > start && data[end - 1].toInt() == 0) end--
                    if (end > start) out += Nal(start, end - start, nalType(data[start], hevc))
                }
                i += 3
                start = i
                continue
            }
            i++
        }
        if (start in 0 until n) out += Nal(start, n - start, nalType(data[start], hevc))
        return out
    }

    /** The parameter sets at the front of [data], or null when it carries none (or an incomplete set). */
    fun parameterSets(data: ByteArray, hevc: Boolean): ParameterSets? {
        val nals = split(data, hevc)
        return if (hevc) {
            val vps = nals.filter { it.type == HEVC_VPS }
            val sps = nals.filter { it.type == HEVC_SPS }
            val pps = nals.filter { it.type == HEVC_PPS }
            if (vps.isEmpty() || sps.isEmpty() || pps.isEmpty()) null
            else ParameterSets(join(data, vps + sps + pps), null)
        } else {
            val sps = nals.filter { it.type == AVC_SPS }
            val pps = nals.filter { it.type == AVC_PPS }
            if (sps.isEmpty() || pps.isEmpty()) null else ParameterSets(join(data, sps), join(data, pps))
        }
    }

    private fun join(data: ByteArray, nals: List<Nal>): ByteArray {
        val out = ByteArray(nals.sumOf { it.length + START.size })
        var o = 0
        for (nal in nals) {
            START.copyInto(out, o); o += START.size
            data.copyInto(out, o, nal.offset, nal.offset + nal.length); o += nal.length
        }
        return out
    }

    const val HEVC_VPS = 32
    const val HEVC_SPS = 33
    const val HEVC_PPS = 34
    const val AVC_SPS = 7
    const val AVC_PPS = 8
}

/** AAC AudioSpecificConfig for an AAC-LC stream when STREAM_STARTED carried none (ISO 14496-3 §1.6.2.1). */
object AacConfig {
    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    fun lc(sampleRate: Int, channels: Int): ByteArray? {
        val idx = RATES.indexOf(sampleRate)
        if (idx < 0 || channels !in 1..7) return null
        val v = (2 shl 11) or (idx shl 7) or (channels shl 3)
        return byteArrayOf((v ushr 8).toByte(), v.toByte())
    }
}
