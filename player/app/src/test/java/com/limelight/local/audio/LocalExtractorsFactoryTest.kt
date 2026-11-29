package com.limelight.local.audio

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.TsExtractor
import com.limelight.local.extractor.HdmvTsExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * DTS in MPEG-TS as Blu-ray tools and FFmpeg write it (stream type 0x82):
 * test-media/dts_5.1_hdmv.ts is 0.3 s of 5.1 DTS, made with
 * `ffmpeg -f lavfi -i sine=d=0.3 -af pan=5.1|… -c:a dca -strict -2 -f mpegts`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalExtractorsFactoryTest {

    private val bytes = listOf(
        "src/test/resources/test-media/dts_5.1_hdmv.ts",
        "app/src/test/resources/test-media/dts_5.1_hdmv.ts",
        "player/app/src/test/resources/test-media/dts_5.1_hdmv.ts",
    ).map(::File).first { it.isFile }.readBytes()

    private class Reader(private val data: ByteArray, private var pos: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, n)
            pos += n
            return n
        }
    }

    private class Tracks : ExtractorOutput {
        val formats = ArrayList<Format>()
        override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
            override fun format(format: Format) {
                formats += format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
                input.read(ByteArray(length), 0, length)

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                data.skipBytes(length)
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            }
        }

        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
    }

    /** Formats the factory's TS extractor finds in the fixture. */
    private fun formats(factory: ExtractorsFactory): List<Format> {
        val ts: Extractor = factory.createExtractors().first { it is TsExtractor || it is HdmvTsExtractor }
        assertTrue(ts.sniff(DefaultExtractorInput(Reader(bytes, 0), 0, C.LENGTH_UNSET.toLong())))
        val out = Tracks()
        ts.init(out)
        var input = DefaultExtractorInput(Reader(bytes, 0), 0, C.LENGTH_UNSET.toLong())
        val seek = PositionHolder()
        while (true) {
            when (ts.read(input, seek)) {
                Extractor.RESULT_END_OF_INPUT -> return out.formats
                Extractor.RESULT_SEEK -> input = DefaultExtractorInput(
                    Reader(bytes, seek.position.toInt()), seek.position, C.LENGTH_UNSET.toLong())
            }
        }
    }

    @Test
    fun localPlaybackFindsHdmvDts() {
        val dts = formats(LocalExtractorsFactory.create()).filter { it.sampleMimeType == MimeTypes.AUDIO_DTS }
        assertEquals(1, dts.size)
        assertEquals(6, dts[0].channelCount)
        assertEquals(48_000, dts[0].sampleRate)
    }

    @Test
    fun mediaDefaultsLeaveItOut() {
        // Why LocalExtractorsFactory exists: without the flag the file plays silent
        assertTrue(formats(DefaultExtractorsFactory()).none { MimeTypes.isAudio(it.sampleMimeType) })
    }
}
