package com.limelight.local.extractor

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.audio.LocalExtractorsFactory
import com.limelight.local.media.CodecNames
import com.limelight.local.media.ContainerSniffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

/**
 * Blu-ray / AVCHD transport streams (.m2ts, .mts), from fixtures FFmpeg wrote
 * with `-f mpegts -mpegts_m2ts_mode 1`, which gives each stream its Blu-ray
 * stream type:
 *
 * - avc_ac3_pgs.m2ts: 2 s of 64x36 H.264 at 10 fps (a key frame each second),
 *   Japanese stereo AC-3 (0x81), and PGS subtitles (0x90) made by hand: a 2x2
 *   bitmap shown at 0.5 s and cleared at 1.5 s. `-copyts -i avc_ac3.mkv -i
 *   sub.sup -map 0 -map 1 -c copy`.
 * - hdmv_audio.m2ts: no video; 0.3 s of 5.1 TrueHD (0x83, English), 0.1 s of
 *   5.1 DTS (0x82, Japanese), 0.1 s of stereo E-AC-3 (0x84, French) and 0.05 s
 *   of stereo LPCM (0x80, German).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class M2tsExtractorTest {

    private val m2ts = fixture("avc_ac3_pgs.m2ts")
    private val hdmvAudio = fixture("hdmv_audio.m2ts")

    private fun m2tsExtractor(textTrackTranscoding: Boolean = true) =
        M2tsExtractor(DefaultSubtitleParserFactory(), textTrackTranscoding)

    /** The TsExtractor local playback uses for 188-byte streams. */
    private fun localTsExtractor(): Extractor = LocalExtractorsFactory.create().createExtractors().single { it is HdmvTsExtractor }

    private fun media3TsExtractor(): Extractor = DefaultExtractorsFactory().createExtractors().single { it is TsExtractor }

    @Test
    fun only192BytePacketsAreTakenAndTheTsExtractorKeepsTheRest() {
        val ts = stripM2tsHeaders(m2ts)
        assertTrue(m2tsExtractor().sniff(input(m2ts)))
        assertFalse(m2tsExtractor().sniff(input(ts)))
        // Why .m2ts was refused before: Media3's TsExtractor takes it for no stream
        assertFalse(media3TsExtractor().sniff(input(m2ts)))
        assertFalse(localTsExtractor().sniff(input(m2ts)))
        assertTrue(localTsExtractor().sniff(input(ts)))
        // Five sync bytes a packet apart or nothing, as ContainerSniffer decides
        assertFalse(m2tsExtractor().sniff(input(m2ts.copyOf(4 + 192 * 4))))
        assertTrue(m2tsExtractor().sniff(input(m2ts.copyOf(4 + 192 * 4 + 1))))
        assertEquals(null, ContainerSniffer.playable(m2ts.copyOf(4 + 192 * 4)))
        assertEquals("M2TS", ContainerSniffer.playable(m2ts.copyOf(4 + 192 * 4 + 1)))
        // Sniffing reads nothing
        val sniffed = input(m2ts)
        m2tsExtractor().sniff(sniffed)
        assertEquals(0L, sniffed.position)
    }

    // The file without its first [cut] bytes, as a capture or a copy that began part-way leaves it
    private fun cutAt(cut: Int) = m2ts.copyOfRange(cut, m2ts.size)

    @Test
    fun aCopyCutOffAtItsStartIsTakenWhereverTheCutFell() {
        // Inside the first header, at its end, inside a packet, a few packets on
        for (cut in listOf(1, 2, 3, 4, 5, 100, 191, 192, 1000, 192 * 7 + 50)) {
            val data = cutAt(cut)
            assertTrue("cut=$cut", m2tsExtractor().sniff(input(data)))
            // What the library's look at the file says, the extractor agrees with
            assertEquals("cut=$cut", "M2TS", ContainerSniffer.playable(data.copyOf(ContainerSniffer.HEAD_BYTES)))
            // Sniffing still reads nothing
            val sniffed = input(data)
            m2tsExtractor().sniff(sniffed)
            assertEquals(0L, sniffed.position)
        }
        // Two sync bytes are still no cadence, wherever they fall
        val noise = ByteArray(4096).also { it[100] = 0x47; it[292] = 0x47 }
        assertFalse(m2tsExtractor().sniff(input(noise)))
        assertEquals(C.INDEX_UNSET, M2tsExtractor.firstSync(noise, noise.size))
    }

    @Test
    fun aCopyCutOffAtItsStartReadsFromItsFirstWholePacket() {
        val full = extract(m2tsExtractor(), m2ts)
        for (cut in listOf(1, 3, 4, 5, 100, 191, 192, 1000, 192 * 7 + 50)) {
            val data = cutAt(cut)
            // The packets left whole, as the 188-byte stream they carry
            val whole = (cut + 191) / 192 * 192
            val first = whole - cut
            val expected = extract(localTsExtractor(), stripM2tsHeaders(m2ts.copyOfRange(whole, m2ts.size)))
            // Sniffed first, as the player does with several extractors, or the only one and not sniffed
            for (sniffed in listOf(true, false)) {
                for (chunk in listOf(Int.MAX_VALUE, 333)) {
                    val extractor = m2tsExtractor()
                    if (sniffed) assertTrue(extractor.sniff(input(data)))
                    val out = extract(extractor, data, chunk)
                    val what = "cut=$cut sniffed=$sniffed chunk=$chunk"
                    assertEquals(what, expected.tracks.keys, out.tracks.keys)
                    for ((id, track) in expected.tracks) {
                        assertEquals("$what track $id", track.formats, out.tracks[id]!!.formats)
                        assertEquals("$what track $id", track.samples, out.tracks[id]!!.samples)
                    }
                    // What it holds is the whole file's end, the same bytes (the clock starts at
                    // the first timestamp left); a cut into the first picture's PES loses that GOP
                    for (mime in listOf(MimeTypes.VIDEO_H264, MimeTypes.AUDIO_AC3)) {
                        val all = full.withMime(mime).samples.map { it.size to it.hash }
                        val got = out.withMime(mime).samples.map { it.size to it.hash }
                        assertTrue("$what $mime", got.size >= all.size / 2)
                        assertEquals("$what $mime", all.takeLast(got.size), got)
                    }
                    // Seek positions are this file's, none inside the cut-off packet
                    val map = out.seekMap!!
                    assertEquals(what, expected.seekMap!!.durationUs, map.durationUs)
                    for (timeUs in listOf(0L, 1_000_000L, 1_900_000L)) {
                        val p = map.getSeekPoints(timeUs).first.position
                        assertEquals(what, M2tsExtractorInput.toPhysical(expected.seekMap!!.getSeekPoints(timeUs).first.position) + first, p)
                        assertTrue(what, p >= first)
                    }
                }
            }
        }
    }

    @Test
    fun localPlaybackTriesItJustBeforeTheTsExtractor() {
        for (uri in listOf(Uri.parse("file:///Film.m2ts"), Uri.parse("http://nas/Clip.MTS"), Uri.parse("http://nas/a.ts"))) {
            val extractors = LocalExtractorsFactory.create().createExtractors(uri, emptyMap()).toList()
            val m2ts = extractors.indexOfFirst { it is M2tsExtractor }
            assertTrue("$uri", m2ts >= 0)
            assertEquals("$uri", 1, extractors.count { it is M2tsExtractor })
            assertTrue("$uri", extractors[m2ts + 1] is HdmvTsExtractor)
            assertTrue("$uri", extractors[m2ts].underlyingImplementation is TsExtractor)
        }
    }

    @Test
    fun itReadsWhatThe188ByteStreamItCarriesHolds() {
        val ts = stripM2tsHeaders(m2ts)
        for (chunk in listOf(Int.MAX_VALUE, 1000, 7)) {
            val fromM2ts = extract(m2tsExtractor(), m2ts, chunk)
            val fromTs = extract(localTsExtractor(), ts, chunk)
            assertEquals(fromTs.tracks.keys, fromM2ts.tracks.keys)
            for ((id, track) in fromTs.tracks) {
                assertEquals("track $id", track.formats, fromM2ts.tracks[id]!!.formats)
                assertEquals("track $id", track.samples, fromM2ts.tracks[id]!!.samples)
            }
            assertEquals(20, fromM2ts.withMime(MimeTypes.VIDEO_H264).samples.size)
            assertEquals(63, fromM2ts.withMime(MimeTypes.AUDIO_AC3).samples.size)

            // The duration is the stream's, and seek positions are the file's
            val m2tsMap = fromM2ts.seekMap!!
            val tsMap = fromTs.seekMap!!
            assertTrue(m2tsMap.isSeekable)
            assertEquals(tsMap.durationUs, m2tsMap.durationUs)
            assertTrue("${m2tsMap.durationUs}", m2tsMap.durationUs in 1_900_000L..2_100_000L)
            for (timeUs in listOf(0L, 700_000L, 1_000_000L, 1_900_000L)) {
                val p = m2tsMap.getSeekPoints(timeUs).first
                val v = tsMap.getSeekPoints(timeUs).first
                assertEquals(v.timeUs, p.timeUs)
                assertEquals(M2tsExtractorInput.toPhysical(v.position), p.position)
                assertTrue(p.position in 0 until m2ts.size)
            }
        }
    }

    @Test
    fun theTracksAreNamedAsTheDiscNamesThem() {
        val out = extract(m2tsExtractor(textTrackTranscoding = false), m2ts)
        val video = out.withMime(MimeTypes.VIDEO_H264).format!!
        assertEquals(64, video.width)
        assertEquals(36, video.height)
        assertEquals(MimeTypes.VIDEO_MP2T, video.containerMimeType)
        val audio = out.withMime(MimeTypes.AUDIO_AC3).format!!
        assertEquals("ja", audio.language)
        assertEquals(2, audio.channelCount)
        assertEquals(48_000, audio.sampleRate)

        // PGS: one key-frame sample per display set, its segments as they came, when the set starts
        val pgs = out.withMime(MimeTypes.APPLICATION_PGS)
        assertEquals(C.TRACK_TYPE_TEXT, pgs.type)
        val start = out.withMime(MimeTypes.VIDEO_H264).samples[0].timeUs
        assertEquals(2, pgs.samples.size)
        assertTrue(pgs.samples.all { it.isKey })
        // Presentation 19 + window 10 + palette 7 + object 19 + end 0, each with its 3-byte header
        assertEquals(3 + 19 + 3 + 10 + 3 + 7 + 3 + 19 + 3, pgs.samples[0].size)
        assertEquals(3 + 11 + 3 + 10 + 3, pgs.samples[1].size)
        assertTrue(abs(pgs.samples[0].timeUs - start - 500_000) < 20)
        assertTrue(abs(pgs.samples[1].timeUs - start - 1_500_000) < 20)
    }

    @Test
    fun pgsSubtitlesBecomeBitmapCuesAsThePlayerReadsThem() {
        val out = extract(m2tsExtractor(), m2ts)
        val text = out.ofType(C.TRACK_TYPE_TEXT).single()
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, text.format!!.sampleMimeType)
        assertEquals(MimeTypes.APPLICATION_PGS, text.format!!.codecs)
        val start = out.withMime(MimeTypes.VIDEO_H264).samples[0].timeUs
        // Shown at 0.5 s, cleared at 1.5 s
        assertEquals(2, text.samples.size)
        assertTrue(abs(text.samples[1].timeUs - start - 1_500_000) < 20)
        // The cleared set's empty cue list does not survive Robolectric's Parcel, so only the first is decoded
        val sample = text.samples[0]
        val shown = CueDecoder().decode(sample.timeUs, text.data.toByteArray(), 0, sample.size)
        assertTrue(abs(shown.startTimeUs - start - 500_000) < 20)
        val bitmap = shown.cues.single().bitmap
        assertNotNull(bitmap)
        assertEquals(2, bitmap!!.width)
        assertEquals(2, bitmap.height)
    }

    @Test
    fun aSeekReadsOnFromWhereTheMapSentIt() {
        val full = extract(m2tsExtractor(), m2ts)
        val keyframe = full.withMime(MimeTypes.VIDEO_H264).samples.filter { it.isKey }[1]

        for (chunk in listOf(Int.MAX_VALUE, 333)) {
            val extractor = m2tsExtractor()
            val out = Recorder()
            extractor.init(out)
            // Read until the seek map and every format have come, as the player prepares
            readOn(extractor, m2ts, chunk = chunk, until = {
                out.seekMap != null && out.tracksEnded && out.tracks.values.all { it.format != null }
            })
            val point = out.seekMap!!.getSeekPoints(keyframe.timeUs).first
            val before = out.tracks.mapValues { it.value.samples.size }
            extractor.seek(point.position, keyframe.timeUs)
            readOn(extractor, m2ts, point.position, chunk)

            for ((id, track) in out.tracks) {
                val after = track.samples.drop(before[id] ?: 0)
                // Nothing read after the seek that the file does not hold
                assertTrue("track $id", full.tracks[id]!!.samples.containsAll(after))
            }
            val videoId = out.tracks.entries.single { it.value.format?.sampleMimeType == MimeTypes.VIDEO_H264 }.key
            val video = out.tracks[videoId]!!.samples.drop(before[videoId] ?: 0)
            assertTrue("the key frame at 1 s", keyframe in video)
            // And it skipped what came before
            assertTrue(video.first().timeUs > full.withMime(MimeTypes.VIDEO_H264).samples[2].timeUs)
        }
    }

    @Test
    fun blurayStreamTypesAreRead() {
        // Media3 alone reads none of it: it knows these types only in private streams
        // (0x06) with a registration, and takes the LPCM (0x80) for DigiCipher II video
        val media3 = extract(media3TsExtractor(), stripM2tsHeaders(hdmvAudio))
        assertTrue(media3.tracks.values.none { it.type == C.TRACK_TYPE_AUDIO })
        assertTrue(media3.tracks.values.all { it.format == null })

        val out = extract(m2tsExtractor(), hdmvAudio)
        val audio = out.ofType(C.TRACK_TYPE_AUDIO).map { it.format!! }
        assertEquals(
            listOf(MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_E_AC3, HdmvPayloadReaderFactory.MIME_LPCM),
            audio.map { it.sampleMimeType })
        assertEquals(listOf("en", "ja", "fr", "de"), audio.map { it.language })
        assertEquals(listOf(6, 6, 2), audio.take(3).map { it.channelCount })
        assertEquals(listOf(48_000, 48_000, 48_000), audio.take(3).map { it.sampleRate })
        // LPCM is listed, with nothing to decode, and named
        assertTrue(out.withMime(HdmvPayloadReaderFactory.MIME_LPCM).samples.isEmpty())
        assertEquals("LPCM", CodecNames.audio(HdmvPayloadReaderFactory.MIME_LPCM))
        assertEquals("VC-1", CodecNames.video(HdmvPayloadReaderFactory.MIME_VC1))
        assertTrue(out.withMime(MimeTypes.AUDIO_DTS).samples.isNotEmpty())
        assertTrue(out.withMime(MimeTypes.AUDIO_E_AC3).samples.isNotEmpty())
    }

    @Test
    fun trueHdComesOutWholeInAccessUnits() {
        val trueHd = extract(m2tsExtractor(), hdmvAudio).withMime(MimeTypes.AUDIO_TRUEHD)
        val units = TrueHdUnits.parse(trueHd.data.toByteArray())
        // 0.3 s at 1200 units a second, each whole, a major sync every 16
        assertEquals(360, units.size)
        assertEquals(units.indices.filter { it % 16 == 0 }, units.indices.filter { units[it].majorSync })
        // Samples of up to 16 units, a new one at each major sync, and only those are key frames
        assertTrue(trueHd.samples.all { it.isKey })
        assertEquals(360 / 16 + 1, trueHd.samples.size)
        val first = trueHd.samples[0].timeUs
        trueHd.samples.forEachIndexed { i, s -> assertTrue("$i", abs(s.timeUs - first - i * 16 * 1_000_000L / 1200) <= 1) }
    }

    // The player

    /** Consumes what it is given; takes its own track type, audio only of the types listed. */
    private class Sink(type: Int, private val mimes: Set<String>?) : BaseRenderer(type) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private val holder = FormatHolder()
        private var ended = false
        override fun getName() = "Sink-$trackType"
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
            MimeTypes.getTrackType(format.sampleMimeType) != trackType -> C.FORMAT_UNSUPPORTED_TYPE
            mimes == null || format.sampleMimeType in mimes -> C.FORMAT_HANDLED
            else -> C.FORMAT_UNSUPPORTED_SUBTYPE
        })
        override fun isReady() = true
        override fun isEnded() = ended
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
            ended = false
        }
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (!ended) {
                buffer.clear()
                when (readSource(holder, buffer, 0)) {
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) ended = true
                    C.RESULT_FORMAT_READ -> continue
                    else -> return
                }
            }
        }
    }

    private fun idle(player: ExoPlayer, error: () -> PlaybackException?, until: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && error() == null && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
        assertNull(error())
    }

    @Test
    fun thePlayerPlaysAnM2tsFromAnyDataSourceAndSeeksInIt() {
        playsAndSeeks(m2ts, 1_900L..2_100L)
    }

    @Test
    fun thePlayerPlaysOneCutOffAtItsStart() {
        // The cut falls inside the fifth packet: sniffed as M2TS, so it has to play as one
        playsAndSeeks(cutAt(1000), 1_700L..2_100L)
    }

    private fun playsAndSeeks(m2ts: ByteArray, durationMs: LongRange) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val renderers = RenderersFactory { _, _, _, _, _ ->
            arrayOf(Sink(C.TRACK_TYPE_VIDEO, null), Sink(C.TRACK_TYPE_AUDIO, setOf(MimeTypes.AUDIO_AC3)), Sink(C.TRACK_TYPE_TEXT, null))
        }
        val player = ExoPlayer.Builder(app, renderers).build()
        var error: PlaybackException? = null
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        try {
            // ByteArrayDataSource stands in for any DataSource: the local file, WebDAV, SMB
            player.setMediaSource(ProgressiveMediaSource.Factory({ ByteArrayDataSource(m2ts) }, LocalExtractorsFactory.create())
                .createMediaSource(MediaItem.fromUri(Uri.parse("data://Concert.m2ts"))))
            player.prepare()
            idle(player, { error }) { player.playbackState == Player.STATE_READY }
            assertEquals(Player.STATE_READY, player.playbackState)
            assertTrue("${player.duration}", player.duration in durationMs)
            val tracks = player.currentTracks
            assertTrue(tracks.isTypeSelected(C.TRACK_TYPE_VIDEO))
            assertTrue(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
            assertEquals(listOf(MimeTypes.APPLICATION_PGS), formats(tracks, C.TRACK_TYPE_TEXT).map { it.codecs })

            player.seekTo(1_000)
            player.playWhenReady = true
            idle(player, { error }) { player.playbackState == Player.STATE_ENDED }
            assertEquals("played to the end", Player.STATE_ENDED, player.playbackState)
        } finally {
            player.release()
        }
    }

    private fun formats(tracks: Tracks, type: Int): List<Format> = tracks.groups
        .filter { it.type == type }
        .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it) } }
}
