package com.limelight.local.extractor

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.SectionReader
import androidx.media3.extractor.ts.TsPayloadReader
import com.limelight.local.media.CodecNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HdmvPayloadReaderFactoryTest {

    private val hdmvRegistration = byteArrayOf(0x05, 0x04, 'H'.code.toByte(), 'D'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte())
    private val language = byteArrayOf(0x0A, 0x04, 'd'.code.toByte(), 'e'.code.toByte(), 'u'.code.toByte(), 0)

    private fun esInfo(type: Int, descriptors: ByteArray = ByteArray(0), lang: String? = null) =
        TsPayloadReader.EsInfo(type, lang, 0, emptyList(), descriptors)

    /** The reader for [type], started as TsExtractor starts it; what it outputs. */
    private fun created(factory: HdmvPayloadReaderFactory, type: Int, esInfo: TsPayloadReader.EsInfo = esInfo(type)): Pair<TsPayloadReader?, Recorder> {
        val reader = factory.createPayloadReader(type, esInfo)
        val out = Recorder()
        reader?.init(TimestampAdjuster(0), out, TsPayloadReader.TrackIdGenerator(0, 1, 8192))
        return reader to out
    }

    @Test
    fun scte35StaysScte35OutsideBluray() {
        // Plain .ts: SCTE-35 splice information, a section
        assertTrue(created(HdmvPayloadReaderFactory(false), 0x86).first is SectionReader)
        // Registered as HDMV, or any .m2ts: DTS-HD Master Audio
        assertTrue(created(HdmvPayloadReaderFactory(false), 0x86, esInfo(0x86, language + hdmvRegistration)).first is PesReader)
        val (reader, out) = created(HdmvPayloadReaderFactory(true), 0x86)
        assertTrue(reader is PesReader)
        assertEquals(listOf(C.TRACK_TYPE_AUDIO), out.tracks.values.map { it.type })
    }

    @Test
    fun lpcmIsNamedOnlyInBluray() {
        // Plain .ts: DigiCipher II video, as Media3 reads it
        val (_, ts) = created(HdmvPayloadReaderFactory(false), 0x80)
        assertEquals(listOf(C.TRACK_TYPE_VIDEO), ts.tracks.values.map { it.type })
        // Any .m2ts, or a .ts registered as HDMV
        for ((factory, descriptors) in listOf(HdmvPayloadReaderFactory(true) to ByteArray(0), HdmvPayloadReaderFactory(false) to hdmvRegistration)) {
            val (_, out) = created(factory, 0x80, esInfo(0x80, descriptors, "de"))
            val track = out.tracks.values.single()
            assertEquals(C.TRACK_TYPE_AUDIO, track.type)
            assertEquals(HdmvPayloadReaderFactory.MIME_LPCM, track.format!!.sampleMimeType)
            assertEquals("de", track.format!!.language)
            assertEquals(MimeTypes.VIDEO_MP2T, track.format!!.containerMimeType)
        }
        assertEquals("LPCM", CodecNames.audio(HdmvPayloadReaderFactory.MIME_LPCM))
    }

    @Test
    fun vc1IsListedAsAPictureNothingDecodes() {
        val (reader, out) = created(HdmvPayloadReaderFactory(false), 0xEA)
        assertTrue(reader is PesReader)
        val track = out.tracks.values.single()
        assertEquals(C.TRACK_TYPE_VIDEO, track.type)
        assertEquals(HdmvPayloadReaderFactory.MIME_VC1, track.format!!.sampleMimeType)
        assertEquals("VC-1", CodecNames.video(HdmvPayloadReaderFactory.MIME_VC1))
        assertEquals("VC-1", CodecNames.video(MimeTypes.VIDEO_VC1))
    }

    @Test
    fun theOtherBlurayTypesAreReadAnywhere() {
        for (forceHdmv in listOf(false, true)) {
            val factory = HdmvPayloadReaderFactory(forceHdmv)
            for (type in listOf(0x83, 0x84, 0x85, 0x90, 0xA1, 0xA2)) {
                val (reader, out) = created(factory, type)
                assertTrue("0x${type.toString(16)}", reader is PesReader)
                assertEquals("0x${type.toString(16)}", 1, out.tracks.size)
            }
            // Interactive menus and text subtitles: nothing to show
            assertNull(factory.createPayloadReader(0x91, esInfo(0x91)))
            assertNull(factory.createPayloadReader(0x92, esInfo(0x92)))
            // What Media3 reads, it still reads
            assertNotNull(factory.createPayloadReader(0x1B, esInfo(0x1B)))
            assertNotNull(factory.createPayloadReader(0x81, esInfo(0x81)))
            assertNotNull(factory.createPayloadReader(0x82, esInfo(0x82)))
        }
    }

    @Test
    fun theRegistrationIsLookedForInEveryDescriptor() {
        assertTrue(HdmvPayloadReaderFactory.hasHdmvRegistration(hdmvRegistration))
        assertTrue(HdmvPayloadReaderFactory.hasHdmvRegistration(language + hdmvRegistration))
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(ByteArray(0)))
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(language))
        // Another registration
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(byteArrayOf(0x05, 0x04, 0x45, 0x41, 0x43, 0x33)))
        // "HDMV" not in a registration descriptor
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(byteArrayOf(0x0A, 0x04) + hdmvRegistration.copyOfRange(2, 6)))
        // Cut short
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(hdmvRegistration.copyOf(5)))
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(byteArrayOf(0x05)))
        // A descriptor whose length runs past the end hides nothing after it
        assertFalse(HdmvPayloadReaderFactory.hasHdmvRegistration(byteArrayOf(0x0A, 0x7F) + hdmvRegistration))
    }
}
