package com.limelight.local.extractor

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream
import java.io.EOFException

/** Test helpers: running an extractor over bytes and keeping what it outputs. */

internal fun fixture(name: String): ByteArray =
    Recorder::class.java.classLoader!!.getResourceAsStream("test-media/$name")!!.use { it.readBytes() }

/** The 188-byte stream a 192-byte one carries: each packet without its 4-byte header. */
internal fun stripM2tsHeaders(m2ts: ByteArray): ByteArray {
    val out = ByteArrayOutputStream(m2ts.size)
    var p = 0
    while (p < m2ts.size) {
        val start = minOf(p + 4, m2ts.size)
        out.write(m2ts, start, minOf(p + 192, m2ts.size) - start)
        p += 192
    }
    return out.toByteArray()
}

/** Reads [data] from [start], at most [chunk] bytes a call, as a network source might. */
internal class BytesReader(private val data: ByteArray, start: Long, private val chunk: Int = Int.MAX_VALUE) : DataReader {
    private var pos = start.toInt()
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (pos >= data.size) return C.RESULT_END_OF_INPUT
        val n = minOf(length, data.size - pos, chunk)
        System.arraycopy(data, pos, buffer, offset, n)
        pos += n
        return n
    }
}

internal fun input(data: ByteArray, position: Long = 0, chunk: Int = Int.MAX_VALUE) =
    DefaultExtractorInput(BytesReader(data, position, chunk), position, data.size.toLong())

internal data class Sample(val timeUs: Long, val flags: Int, val size: Int, val hash: Int) {
    val isKey get() = flags and C.BUFFER_FLAG_KEY_FRAME != 0
}

/** An [ExtractorOutput] that keeps every track's formats, samples and sample bytes. */
internal class Recorder : ExtractorOutput {

    class Track(val type: Int) : TrackOutput {
        val formats = ArrayList<Format>()
        val samples = ArrayList<Sample>()
        /** Every sample's bytes, one after another. */
        val data = ByteArrayOutputStream()
        val format get() = formats.lastOrNull()
        private val pending = ByteArrayOutputStream()

        override fun format(format: Format) {
            formats += format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            val n = input.read(buffer, 0, length)
            if (n == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return n
                throw EOFException()
            }
            pending.write(buffer, 0, n)
            return n
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val buffer = ByteArray(length)
            data.readBytes(buffer, 0, length)
            pending.write(buffer)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            val all = pending.toByteArray()
            val end = all.size - offset
            val bytes = all.copyOfRange(end - size, end)
            samples += Sample(timeUs, flags, size, bytes.contentHashCode())
            data.write(bytes)
            pending.reset()
            pending.write(all, end, all.size - end)
        }
    }

    val tracks = LinkedHashMap<Int, Track>()
    var seekMap: SeekMap? = null
    var tracksEnded = false

    override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { Track(type) }

    override fun endTracks() {
        tracksEnded = true
    }

    override fun seekMap(seekMap: SeekMap) {
        this.seekMap = seekMap
    }

    fun withMime(mime: String): Track = tracks.values.single { it.format?.sampleMimeType == mime }

    fun ofType(type: Int): List<Track> = tracks.values.filter { it.type == type }
}

/**
 * Reads [extractor] (initialised by the caller) from [position] to the end, a
 * new input at each seek it asks for, as the player does. Stops early when
 * [until] holds after a read.
 */
internal fun readOn(
    extractor: Extractor, data: ByteArray, position: Long = 0, chunk: Int = Int.MAX_VALUE,
    until: () -> Boolean = { false },
) {
    var input = input(data, position, chunk)
    val seek = PositionHolder()
    while (true) {
        when (extractor.read(input, seek)) {
            Extractor.RESULT_END_OF_INPUT -> return
            Extractor.RESULT_SEEK -> input = input(data, seek.position, chunk)
        }
        if (until()) return
    }
}

/** What [extractor] outputs reading all of [data]. */
internal fun extract(extractor: Extractor, data: ByteArray, chunk: Int = Int.MAX_VALUE): Recorder {
    val out = Recorder()
    extractor.init(out)
    readOn(extractor, data, chunk = chunk)
    return out
}
