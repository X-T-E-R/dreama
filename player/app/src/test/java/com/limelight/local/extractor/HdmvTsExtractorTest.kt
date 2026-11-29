package com.limelight.local.extractor

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import com.limelight.local.audio.LocalExtractorsFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A Blu-ray stream saved or renamed as .ts: test-media/hdmv_audio.m2ts (see
 * M2tsExtractorTest) without its 4-byte packet headers. FFmpeg's m2ts mode
 * registers the program as "HDMV", and of the streams only the E-AC-3 one
 * (as "EAC3"), so the LPCM (0x80) is Blu-ray's only by the program's word.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HdmvTsExtractorTest {

    private val ts = stripM2tsHeaders(fixture("hdmv_audio.m2ts"))
    private val pmtPid = 0x100
    private val dtsPid = 0x1101

    private fun m2tsExtractor() = M2tsExtractor(DefaultSubtitleParserFactory(), true)

    /** The extractor local playback uses for 188-byte streams. */
    private fun localTsExtractor(): Extractor =
        LocalExtractorsFactory.create().createExtractors().single { it is HdmvTsExtractor }

    private fun audio(data: ByteArray, chunk: Int = Int.MAX_VALUE) =
        extract(localTsExtractor(), data, chunk).ofType(C.TRACK_TYPE_AUDIO).mapNotNull { it.format?.sampleMimeType }

    @Test
    fun aBlurayStreamSavedAsTsKeepsItsBlurayTypes() {
        for (chunk in listOf(Int.MAX_VALUE, 1000, 7)) {
            assertEquals("chunk $chunk",
                listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_E_AC3, HdmvPayloadReaderFactory.MIME_LPCM),
                audio(ts, chunk))
        }
        // As the .m2ts reads, sample for sample
        val fromTs = extract(localTsExtractor(), ts)
        val fromM2ts = extract(m2tsExtractor(),
            fixture("hdmv_audio.m2ts"))
        for ((id, track) in fromM2ts.tracks) {
            assertEquals("track $id", track.formats, fromTs.tracks[id]!!.formats)
            assertEquals("track $id", track.samples, fromTs.tracks[id]!!.samples)
        }
    }

    @Test
    fun withoutTheProgramsRegistrationLpcmIsNotTakenForIt() {
        val unregistered = withPmt(ts, ::renameProgramRegistration)
        assertFalse(HdmvTsExtractor.programIsHdmv(input(unregistered)))
        assertEquals(listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_E_AC3), audio(unregistered))
    }

    /** DTS-HD Master Audio (0x86), which is SCTE-35 splice information outside Blu-ray. */
    @Test
    fun dtsHdMasterAudioIsReadWhenTheProgramIsBlurays() {
        val masterAudio = withPmt(ts) { data, section -> setStreamType(data, section, dtsPid, 0x86) }
        val out = extract(localTsExtractor(), masterAudio)
        assertTrue(out.withMime(MimeTypes.AUDIO_DTS).samples.isNotEmpty())
        assertEquals("ja", out.withMime(MimeTypes.AUDIO_DTS).format!!.language)

        val outsideBluray = withPmt(masterAudio, ::renameProgramRegistration)
        assertEquals(listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_E_AC3), audio(outsideBluray))
    }

    @Test
    fun theProgramTableIsFoundWhereverTheStreamStarts() {
        assertTrue(HdmvTsExtractor.programIsHdmv(input(ts)))
        assertTrue(HdmvTsExtractor.programIsHdmv(input(ts, chunk = 7)))
        // Cut part-way into a packet, past the first tables: the next ones, 44 kB in
        for (cut in listOf(1, 100, 3 * 188 + 100)) {
            assertTrue("cut at $cut", HdmvTsExtractor.programIsHdmv(input(ts.copyOfRange(cut, ts.size))))
        }
        // A stream without them
        val noTables = withoutPackets(ts) { pid -> pid == 0 || pid == pmtPid }
        assertFalse(HdmvTsExtractor.programIsHdmv(input(noTables)))
        // Looked for in the first SCAN_BYTES only (600 packets): the tables are packets 1 and 2, then 237 and 238
        assertEquals(600 * 188, HdmvTsExtractor.SCAN_BYTES)
        assertTrue(HdmvTsExtractor.programIsHdmv(input(nullPackets(597) + ts)))
        assertFalse(HdmvTsExtractor.programIsHdmv(input(nullPackets(598) + ts)))
        // A stream FFmpeg wrote as plain .ts registers nothing
        assertFalse(HdmvTsExtractor.programIsHdmv(input(fixture("dts_5.1_hdmv.ts"))))
        assertFalse(HdmvTsExtractor.programIsHdmv(input(ByteArray(0))))
        assertFalse(HdmvTsExtractor.programIsHdmv(input(ByteArray(4 * 188))))
    }

    /** Sniffed and read through one input, as the player does: the look ahead leaves the reading as it was. */
    @Test
    fun theExtractorReadsFromTheStartAfterLooking() {
        val expected = extract(m2tsExtractor(), fixture("hdmv_audio.m2ts"))
        val extractor = localTsExtractor()
        var input = input(ts, chunk = 7)
        assertTrue(extractor.sniff(input))
        input.resetPeekPosition()
        val out = Recorder()
        extractor.init(out)
        val seek = PositionHolder()
        while (true) {
            when (extractor.read(input, seek)) {
                Extractor.RESULT_END_OF_INPUT -> break
                Extractor.RESULT_SEEK -> input = input(ts, seek.position, chunk = 7)
            }
        }
        for ((id, track) in expected.tracks) {
            assertEquals("track $id", track.samples, out.tracks[id]!!.samples)
        }
    }

    /** [data] with the packets whose PID [drop] holds for made null packets. */
    private fun withoutPackets(data: ByteArray, drop: (Int) -> Boolean): ByteArray {
        val out = data.copyOf()
        var p = 0
        while (p + 188 <= out.size) {
            if (drop(pid(out, p))) {
                nullPackets(1).copyInto(out, p)
            }
            p += 188
        }
        return out
    }

    private fun nullPackets(count: Int) = ByteArray(count * 188) { i ->
        when (i % 188) {
            0 -> 0x47
            1 -> 0x1F
            2 -> 0xFF
            3 -> 0x10
            else -> 0xFF
        }.toByte()
    }

    private fun pid(data: ByteArray, p: Int) = ((data[p + 1].toInt() and 0x1F) shl 8) or (data[p + 2].toInt() and 0xFF)

    /**
     * [data] with [edit] applied to every program table section (given the
     * stream and the section's start), and the section's CRC made right again.
     */
    private fun withPmt(data: ByteArray, edit: (ByteArray, Int) -> Unit): ByteArray {
        val out = data.copyOf()
        var tables = 0
        var p = 0
        while (p + 188 <= out.size) {
            if (pid(out, p) == pmtPid && (out[p + 1].toInt() and 0x40) != 0) {
                assertEquals("no adaptation field", 0x10, out[p + 3].toInt() and 0x30)
                val section = p + 5 + (out[p + 4].toInt() and 0xFF)
                assertEquals(0x02, out[section].toInt())
                edit(out, section)
                val crcAt = section + 3 + (((out[section + 1].toInt() and 0x0F) shl 8) or (out[section + 2].toInt() and 0xFF)) - 4
                val crc = Util.crc32(out, section, crcAt, -1)
                for (i in 0 until 4) {
                    out[crcAt + i] = (crc ushr (24 - 8 * i)).toByte()
                }
                tables++
            }
            p += 188
        }
        assertEquals(2, tables)
        return out
    }

    private fun ByteArray.programInfo(section: Int) =
        section + 12 until section + 12 + (((this[section + 10].toInt() and 0x0F) shl 8) or (this[section + 11].toInt() and 0xFF))

    /** The program's "HDMV" registration made another one ("XXXX"). */
    private fun renameProgramRegistration(data: ByteArray, section: Int) {
        val info = data.programInfo(section)
        val at = (info.first..info.last - 5).single {
            data[it] == 0x05.toByte() && String(data, it + 2, 4, Charsets.US_ASCII) == "HDMV"
        }
        "XXXX".toByteArray(Charsets.US_ASCII).copyInto(data, at + 2)
    }

    private fun setStreamType(data: ByteArray, section: Int, pid: Int, type: Int) {
        val end = section + 3 + (((data[section + 1].toInt() and 0x0F) shl 8) or (data[section + 2].toInt() and 0xFF)) - 4
        var k = data.programInfo(section).last + 1
        while (k + 5 <= end) {
            val esLength = ((data[k + 3].toInt() and 0x0F) shl 8) or (data[k + 4].toInt() and 0xFF)
            if (pid(data, k) == pid) {
                data[k] = type.toByte()
                return
            }
            k += 5 + esLength
        }
        throw AssertionError("no stream $pid")
    }
}
