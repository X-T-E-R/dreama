package com.limelight.local.extractor

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.ts.TsPayloadReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [PgsReader] fed directly, with segments made here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PgsReaderTest {

    private fun segment(type: Int, size: Int, fill: Int = type) =
        byteArrayOf(type.toByte(), (size shr 8).toByte(), size.toByte()) + ByteArray(size) { (fill + it).toByte() }

    private val presentation = segment(PgsReader.SEGMENT_PRESENTATION, 19)
    private val window = segment(PgsReader.SEGMENT_WINDOW, 10)
    private val palette = segment(PgsReader.SEGMENT_PALETTE, 7)
    private val obj = segment(PgsReader.SEGMENT_OBJECT, 300)
    private val end = segment(PgsReader.SEGMENT_END, 0)
    private val set = presentation + window + palette + obj + end

    private fun reader(): Pair<PgsReader, Recorder.Track> {
        val reader = PgsReader("jpn")
        val out = Recorder()
        reader.createTracks(out, TsPayloadReader.TrackIdGenerator(0, 1))
        return reader to out.tracks.values.single()
    }

    private fun PgsReader.pes(timeUs: Long, payload: ByteArray, piece: Int = payload.size) {
        packetStarted(timeUs, 0)
        var at = 0
        while (at < payload.size) {
            val n = minOf(piece, payload.size - at)
            consume(ParsableByteArray(payload.copyOfRange(at, at + n)))
            at += n
        }
        packetFinished()
    }

    @Test
    fun aDisplaySetIsOneSampleAtItsPresentationTime() {
        for (piece in listOf(Int.MAX_VALUE, 1, 2, 5)) {
            val (reader, out) = reader()
            // One segment a PES, as Blu-ray has it; only the first carries the set's time
            reader.pes(1_000_000, presentation, piece)
            listOf(window, palette, obj, end).forEachIndexed { i, s -> reader.pes(1_000_000 + i + 1L, s, piece) }
            // And a whole set in one PES
            reader.pes(2_000_000, set, piece)
            assertEquals(listOf(Sample(1_000_000, C.BUFFER_FLAG_KEY_FRAME, set.size, set.contentHashCode()),
                Sample(2_000_000, C.BUFFER_FLAG_KEY_FRAME, set.size, set.contentHashCode())), out.samples)
            assertArrayEquals(set + set, out.data.toByteArray())
            assertEquals(MimeTypes.APPLICATION_PGS, out.format!!.sampleMimeType)
            assertEquals("ja", out.format!!.language)
        }
    }

    @Test
    fun whatComesBeforeAPresentationSegmentIsSkipped() {
        val (reader, out) = reader()
        // The tail of a set begun before the file or the seek point
        reader.pes(500_000, obj + end)
        reader.pes(1_000_000, set)
        reader.seek()
        reader.pes(1_500_000, palette + obj)
        reader.pes(1_600_000, end)
        reader.pes(2_000_000, set)
        assertEquals(listOf(1_000_000L, 2_000_000L), out.samples.map { it.timeUs })
        // A set cut off by the seek is not output
        reader.pes(3_000_000, presentation + window)
        reader.seek()
        reader.pes(3_500_000, end)
        assertEquals(2, out.samples.size)
    }

    @Test
    fun aSegmentPgsDoesNotHaveLosesItsSetAndThatPes() {
        val (reader, out) = reader()
        reader.pes(1_000_000, presentation + window + segment(0x42, 20) + palette + obj + end)
        // The next PES starts on a segment again
        reader.pes(2_000_000, set)
        assertEquals(listOf(2_000_000L), out.samples.map { it.timeUs })
        assertArrayEquals(set, out.data.toByteArray())
    }

    @Test
    fun aSetWithNoTimeIsNotShown() {
        val (reader, out) = reader()
        reader.pes(C.TIME_UNSET, set)
        reader.pes(2_000_000, set)
        assertEquals(listOf(2_000_000L), out.samples.map { it.timeUs })
    }

    @Test
    fun aBrokenLengthCannotMakeItHoldTheWholeStream() {
        val (reader, out) = reader()
        // A presentation segment, then objects that would add up past 4 MB before any end
        reader.pes(1_000_000, presentation)
        repeat(70) { reader.pes(1_000_001, segment(PgsReader.SEGMENT_OBJECT, 65_535)) }
        reader.pes(1_000_002, end)
        reader.pes(2_000_000, set)
        assertEquals(listOf(2_000_000L), out.samples.map { it.timeUs })
    }
}
