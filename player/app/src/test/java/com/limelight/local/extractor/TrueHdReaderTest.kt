package com.limelight.local.extractor

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.ts.TsPayloadReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.random.Random

/** TrueHD access units, found by their length fields. */
internal object TrueHdUnits {
    data class Unit(val offset: Int, val length: Int, val majorSync: Boolean)

    fun parse(stream: ByteArray): List<Unit> {
        val units = ArrayList<Unit>()
        var at = 0
        while (at < stream.size) {
            val length = ((stream[at].toInt() and 0x0F) shl 8 or (stream[at + 1].toInt() and 0xFF)) * 2
            assertTrue("unit at $at runs past the end", length >= 4 && at + length <= stream.size)
            val major = length >= 8 && stream[at + 4] == 0xF8.toByte() && stream[at + 5] == 0x72.toByte() &&
                stream[at + 6] == 0x6F.toByte() && stream[at + 7] == 0xBA.toByte()
            units += Unit(at, length, major)
            at += length
        }
        return units
    }
}

/**
 * [TrueHdReader] fed directly, with the TrueHD of test-media/hdmv_audio.m2ts
 * (0.3 s of 5.1, 360 units, a major sync every 16) cut into PES packets as
 * other muxers and discs cut it, the AC-3 core between them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TrueHdReaderTest {

    private class Pes(val timeUs: Long, val payload: ByteArray)

    /** The PES packets of [pid] in a 192-byte stream, read here without Media3. */
    private fun pesPackets(m2ts: ByteArray, pid: Int): List<Pes> {
        val packets = ArrayList<ByteArray>()
        var current: ByteArrayOutputStream? = null
        for (p in 0 until m2ts.size / 192) {
            val o = p * 192 + 4
            if (((m2ts[o + 1].toInt() and 0x1F) shl 8 or (m2ts[o + 2].toInt() and 0xFF)) != pid) continue
            val control = m2ts[o + 3].toInt() shr 4 and 3
            if (control and 1 == 0) continue
            val start = if (control and 2 != 0) o + 5 + (m2ts[o + 4].toInt() and 0xFF) else o + 4
            if (m2ts[o + 1].toInt() and 0x40 != 0) {
                current?.let { packets += it.toByteArray() }
                current = ByteArrayOutputStream()
            }
            current?.write(m2ts, start, o + 188 - start)
        }
        current?.let { packets += it.toByteArray() }
        return packets.map { pes ->
            val headerEnd = 9 + (pes[8].toInt() and 0xFF)
            val b = { i: Int -> (pes[i].toLong() and 0xFF) }
            val pts = (b(9) shr 1 and 7 shl 30) or (b(10) shl 22) or (b(11) shr 1 shl 15) or (b(12) shl 7) or (b(13) shr 1)
            val length = (pes[4].toInt() and 0xFF) shl 8 or (pes[5].toInt() and 0xFF)
            Pes(pts * 1_000_000 / 90_000, pes.copyOfRange(headerEnd, if (length == 0) pes.size else 6 + length))
        }
    }

    private val filePes = pesPackets(fixture("hdmv_audio.m2ts"), 0x1100)
    private val stream = ByteArrayOutputStream().also { out -> filePes.forEach { out.write(it.payload) } }.toByteArray()
    private val units = TrueHdUnits.parse(stream)
    private val startUs = filePes[0].timeUs

    /** When unit [i] plays: PTS steps of 75 at 90 kHz. */
    private fun unitTimeUs(i: Int) = startUs + i * 75L * 1_000_000 / 90_000

    private fun reader(): Pair<TrueHdReader, Recorder.Track> {
        val reader = TrueHdReader("eng", 0)
        val out = Recorder()
        reader.createTracks(out, TsPayloadReader.TrackIdGenerator(0, 1))
        return reader to out.tracks.values.single()
    }

    /** Feeds one PES, its payload handed over in pieces as TS packets cut it. */
    private fun TrueHdReader.pes(timeUs: Long, payload: ByteArray, random: Random? = null) {
        packetStarted(timeUs, 0)
        var at = 0
        while (at < payload.size) {
            val n = if (random == null) payload.size else minOf(payload.size - at, 1 + random.nextInt(184))
            consume(ParsableByteArray(payload.copyOfRange(at, at + n)))
            at += n
        }
        packetFinished()
    }

    @Test
    fun theFixtureIsWhatItSaysItIs() {
        assertEquals(360, units.size)
        assertEquals(units.indices.filter { it % 16 == 0 }, units.indices.filter { units[it].majorSync })
        assertTrue(filePes.size > 1)
    }

    @Test
    fun aStreamInWholeUnitsComesOutAsIs() {
        val (reader, out) = reader()
        filePes.forEach { reader.pes(it.timeUs, it.payload) }
        reader.endOfInputReached()

        val format = out.format!!
        assertEquals(MimeTypes.AUDIO_TRUEHD, format.sampleMimeType)
        assertEquals(6, format.channelCount)
        assertEquals(48_000, format.sampleRate)
        assertEquals("en", format.language)
        assertEquals(1, out.formats.size)
        assertArrayEquals(stream, out.data.toByteArray())
        // Each sample a major sync's 16 units, at the first one's time
        assertEquals(23, out.samples.size)
        out.samples.forEachIndexed { i, s ->
            assertTrue(s.isKey)
            assertEquals(units.drop(i * 16).take(16).sumOf { it.length }, s.size)
            assertTrue("$i: ${s.timeUs}", abs(s.timeUs - unitTimeUs(i * 16)) <= 1)
        }
    }

    @Test
    fun unitsAreFoundHoweverPesPacketsCutThemAndTheAc3CoreIsDropped() {
        for (seed in 1..20) {
            val random = Random(seed)
            val (reader, out) = reader()
            var at = 0
            while (at < stream.size) {
                val end = minOf(stream.size, at + 1 + random.nextInt(if (seed % 2 == 0) 600 else 3000))
                // A PES's PTS is that of the first unit to start in it; with none, it has none
                val first = units.indexOfFirst { it.offset in at until end }
                reader.pes(if (first < 0) C.TIME_UNSET else unitTimeUs(first), stream.copyOfRange(at, end), random)
                at = end
                if (random.nextInt(3) == 0) {
                    // The AC-3 core Blu-ray interleaves on the same PID, in PES packets of its own
                    val frame = ByteArray(200 + random.nextInt(1500)).also { random.nextBytes(it); it[0] = 0x0B; it[1] = 0x77 }
                    reader.pes(unitTimeUs(units.indexOfFirst { it.offset >= at }.coerceAtLeast(0)), frame, random)
                }
            }
            reader.endOfInputReached()
            assertArrayEquals("seed $seed", stream, out.data.toByteArray())
            assertEquals("seed $seed", 23, out.samples.size)
            out.samples.forEachIndexed { i, s ->
                assertTrue(s.isKey)
                assertTrue("seed $seed sample $i: ${s.timeUs}", abs(s.timeUs - unitTimeUs(i * 16)) <= 1)
            }
        }
    }

    @Test
    fun afterASeekNothingIsOutputButFromAMajorSyncAtItsTrueTime() {
        val random = Random(3)
        for (resumeUnit in listOf(37, 48, 100, 200)) {
            for (midUnit in listOf(0, 9)) {
                val (reader, out) = reader()
                // Part of the stream, then a seek, then on from inside or at the start of a unit
                reader.pes(unitTimeUs(0), stream.copyOfRange(0, units[20].offset))
                reader.seek()
                val samplesBefore = out.samples.size
                val bytesBefore = out.data.size()
                val resumeAt = units[resumeUnit].offset + midUnit
                val pesStarts = ArrayList<Int>()
                var at = resumeAt
                while (at < stream.size) {
                    pesStarts += at
                    val end = minOf(stream.size, at + 300 + random.nextInt(3000))
                    val first = units.indexOfFirst { it.offset in at until end }
                    reader.pes(if (first < 0) C.TIME_UNSET else unitTimeUs(first), stream.copyOfRange(at, end))
                    at = end
                }
                reader.endOfInputReached()

                val after = out.samples.drop(samplesBefore)
                val data = out.data.toByteArray().copyOfRange(bytesBefore, out.data.size())
                assertTrue(after.isNotEmpty())
                // What comes out is the stream's own tail, from a unit on
                val from = units.first { it.offset == stream.size - data.size }
                assertArrayEquals(stream.copyOfRange(from.offset, stream.size), data)
                val fromIndex = units.indexOf(from)
                assertTrue("resume $resumeUnit+$midUnit from $fromIndex", fromIndex >= resumeUnit)
                // Each sample at its first unit's time; the key ones start at major syncs
                var unit = fromIndex
                for (s in after) {
                    assertTrue("resume $resumeUnit+$midUnit unit $unit", abs(s.timeUs - unitTimeUs(unit)) <= 1)
                    assertEquals(units[unit].majorSync, s.isKey)
                    var bytes = 0
                    while (bytes < s.size) bytes += units[unit++].length
                    assertEquals(s.size, bytes)
                }
                val firstKey = after.indexOfFirst { it.isKey }
                assertTrue(firstKey >= 0)
                // Units without a known time are let go, not given a wrong one, but only
                // until the first PES to start after the major sync it found
                val sync = units.first { it.majorSync && it.offset >= resumeAt }.offset
                val nextPes = pesStarts.first { it >= sync }
                assertTrue("resume $resumeUnit+$midUnit from $fromIndex", fromIndex <= units.indexOfFirst { it.offset >= nextPes })
            }
        }
    }

    @Test
    fun aDamagedUnitCostsOnlyUntilTheNextMajorSync() {
        val damaged = stream.copyOf()
        // Unit 40 (no major sync) fails its parity check
        damaged[units[40].offset + 2] = (damaged[units[40].offset + 2].toInt() xor 0x01).toByte()
        val (reader, out) = reader()
        var at = 0
        for (i in units.indices step 8) {
            val end = if (i + 8 < units.size) units[i + 8].offset else damaged.size
            reader.pes(unitTimeUs(i), damaged.copyOfRange(at, end))
            at = end
        }
        reader.endOfInputReached()
        val expected = ByteArrayOutputStream().apply {
            write(stream, 0, units[40].offset)
            write(stream, units[48].offset, stream.size - units[48].offset)
        }.toByteArray()
        assertArrayEquals(expected, out.data.toByteArray())
        // The sample cut short at the damage, then on from the next major sync at its time
        val resumed = out.samples.first { it.timeUs > unitTimeUs(40) }
        assertTrue(resumed.isKey)
        assertTrue(abs(resumed.timeUs - unitTimeUs(48)) <= 1)
    }

    @Test
    fun theChannelCountIsThatOfThePresentationFfmpegDecodes() {
        // One substream: its 6-channel field. More: the 8-channel one, if it names any
        assertEquals(6, TrueHdReader.channelCount(1, 6, 8))
        assertEquals(8, TrueHdReader.channelCount(3, 6, 8))
        assertEquals(6, TrueHdReader.channelCount(2, 6, 0))
        // An Atmos stream's 16-channel presentation is never asked for: the 7.1 bed
        assertEquals(8, TrueHdReader.channelCount(4, 6, 8))
        assertEquals(8, TrueHdReader.channelCount(4, 6, 12))
        // L R, C, LFE, Ls Rs: 5.1
        assertEquals(6, TrueHdReader.channelsOf(0b1111))
        assertEquals(2, TrueHdReader.channelsOf(0b1))
    }
}
