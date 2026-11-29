package com.limelight.local.media

import com.limelight.local.extractor.M2tsExtractor

/**
 * What a file's first bytes say it is, for a file whose name says the player
 * cannot open it ([ContainerSupport]). Names lie: a download's .rmvb can be an
 * MP4, a .wmv an MPEG-TS. Looked at once, when the file is opened,
 * never for a library card; the card keeps the badge its name gives it.
 */
object ContainerSniffer {

    /** How many bytes [playable] wants: enough for a few transport packets. */
    const val HEAD_BYTES = 4096

    /**
     * The container the player has an extractor for, by its signature in
     * [head] ("MP4", "Matroska", "MPEG-TS", "M2TS", …), or null when it is
     * none of those (RealMedia, ASF, an ISO image) or too short to tell.
     */
    @JvmStatic
    fun playable(head: ByteArray?): String? {
        val b = head ?: return null
        return when {
            b.size >= 12 && ascii(b, 4, "ftyp") -> "MP4"
            // An MP4 that starts with a free, mdat or moov box rather than ftyp
            b.size >= 8 && (ascii(b, 4, "moov") || ascii(b, 4, "mdat") || ascii(b, 4, "free") ||
                ascii(b, 4, "wide")) -> "MP4"
            b.size >= 4 && u8(b, 0) == 0x1A && u8(b, 1) == 0x45 && u8(b, 2) == 0xDF && u8(b, 3) == 0xA3 -> "Matroska"
            b.size >= 12 && ascii(b, 0, "RIFF") && ascii(b, 8, "AVI ") -> "AVI"
            b.size >= 4 && ascii(b, 0, "FLV") && u8(b, 3) == 1 -> "FLV"
            b.size >= 4 && u8(b, 0) == 0 && u8(b, 1) == 0 && u8(b, 2) == 1 && u8(b, 3) == 0xBA -> "MPEG-PS"
            cadence(b, 0, 188) -> "MPEG-TS"
            // The rule the player's M2TS extractor sniffs by, so a file that passes here opens there
            M2tsExtractor.firstSync(b, b.size) >= 0 -> "M2TS"
            else -> null
        }
    }

    // Sync bytes (0x47) a packet apart, five of them, starting within the
    // first packet, as Media3's TsExtractor sniffs
    private fun cadence(b: ByteArray, first: Int, packet: Int): Boolean {
        for (start in first until first + packet) {
            if (start + 4 * packet >= b.size) return false
            if ((0 until 5).all { k -> u8(b, start + k * packet) == 0x47 }) return true
        }
        return false
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun ascii(b: ByteArray, at: Int, s: String): Boolean {
        if (at + s.length > b.size) return false
        for (k in s.indices) if (b[at + k].toInt() != s[k].code) return false
        return true
    }
}
