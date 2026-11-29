package com.limelight.local.extractor

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.audio.LocalExtractorsFactory
import com.limelight.local.media.PlaybackFormatErrors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * test-media/mlp_and_ac3.mkv is 0.1 s of 16x16 MPEG-4 video with two stereo
 * audio tracks, MLP ("Commentary", Japanese) then AC-3 (English), made with
 * `ffmpeg -f lavfi -i testsrc2=s=16x16:r=10:d=0.1 -f lavfi -i sine=d=0.1
 * -map 0:v -map 1:a -map 1:a -c:v mpeg4 -c:a:0 mlp -strict -2 -c:a:1 ac3 …`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MatroskaAllAudioExtractorTest {

    private val bytes = javaClass.classLoader!!.getResourceAsStream("test-media/mlp_and_ac3.mkv")!!.use { it.readBytes() }

    private class Reader(private val data: ByteArray, private var pos: Int) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, buffer, offset, n)
            pos += n
            return n
        }
    }

    private class Output : ExtractorOutput {
        val formats = ArrayList<Format>()
        val samples = HashMap<String, Int>()
        override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
            private var format: Format? = null
            override fun format(format: Format) {
                this.format = format
                formats += format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
                input.read(ByteArray(length), 0, length)

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                data.skipBytes(length)
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                val mime = format?.sampleMimeType ?: return
                samples[mime] = (samples[mime] ?: 0) + 1
            }
        }

        override fun endTracks() {}
        override fun seekMap(seekMap: SeekMap) {}
    }

    private fun extract(extractor: Extractor): Output {
        assertTrue(extractor.sniff(DefaultExtractorInput(Reader(bytes, 0), 0, bytes.size.toLong())))
        val out = Output()
        extractor.init(out)
        var input = DefaultExtractorInput(Reader(bytes, 0), 0, bytes.size.toLong())
        val seek = PositionHolder()
        while (true) {
            when (extractor.read(input, seek)) {
                Extractor.RESULT_END_OF_INPUT -> return out
                Extractor.RESULT_SEEK -> input = DefaultExtractorInput(
                    Reader(bytes, seek.position.toInt()), seek.position, bytes.size.toLong())
            }
        }
    }

    @Test
    fun anMlpTrackIsListedWhereMedia3LeavesItOut() {
        val media3 = extract(MatroskaExtractor(DefaultSubtitleParserFactory(), 0)).formats
        assertEquals(listOf(MimeTypes.AUDIO_AC3), media3.mapNotNull { it.sampleMimeType }.filter(MimeTypes::isAudio))

        val out = extract(MatroskaAllAudioExtractor(DefaultSubtitleParserFactory(), 0))
        val audio = out.formats.filter { MimeTypes.isAudio(it.sampleMimeType) }
        assertEquals(listOf(MatroskaAllAudioExtractor.MIME_MLP, MimeTypes.AUDIO_AC3), audio.map { it.sampleMimeType })
        val mlp = audio[0]
        assertEquals("ja", mlp.language)
        assertEquals("Commentary", mlp.label)
        assertEquals(2, mlp.channelCount)
        assertEquals(48_000, mlp.sampleRate)
        assertEquals("A_MLP", mlp.codecs)
        assertEquals(MimeTypes.VIDEO_MATROSKA, mlp.containerMimeType)
        // Its samples are still skipped; the rest of the file is read as before
        assertNull(out.samples[MatroskaAllAudioExtractor.MIME_MLP])
        assertTrue((out.samples[MimeTypes.AUDIO_AC3] ?: 0) > 0)
        assertTrue((out.samples[MimeTypes.VIDEO_MP4V] ?: 0) > 0)
        assertEquals(media3.map { it.sampleMimeType }.toSet() + MatroskaAllAudioExtractor.MIME_MLP,
            out.formats.map { it.sampleMimeType }.toSet())
    }

    @Test
    fun otherCodecsMedia3CannotReadAreListedUnnamed() {
        assertEquals("audio/x-matroska-a_real-cook", MatroskaAllAudioExtractor.placeholderMime("A_REAL/COOK"))
        assertEquals("audio/x-matroska-a_wavpack4", MatroskaAllAudioExtractor.placeholderMime("A_WAVPACK4"))
        assertEquals("MLP", com.limelight.local.media.CodecNames.audio(MatroskaAllAudioExtractor.MIME_MLP))
        assertNull(com.limelight.local.media.CodecNames.audio("audio/x-matroska-a_real-cook"))
    }

    @Test
    fun localPlaybackUsesIt() {
        val matroska = LocalExtractorsFactory.create().createExtractors()
            .filter { it.underlyingImplementation is MatroskaExtractor }
        assertEquals(1, matroska.size)
        assertTrue(matroska[0] is MatroskaAllAudioExtractor)
    }

    /** Consumes what it is given; takes video and the audio types listed. */
    private class Sink(type: Int, private val mimes: Set<String>?) : BaseRenderer(type) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private val holder = androidx.media3.exoplayer.FormatHolder()
        private var ended = false
        override fun getName() = "Sink-$trackType"
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
            MimeTypes.getTrackType(format.sampleMimeType) != trackType -> C.FORMAT_UNSUPPORTED_TYPE
            mimes == null || format.sampleMimeType in mimes -> C.FORMAT_HANDLED
            // What MediaCodecAudioRenderer says of an audio type it has no decoder for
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

    /** Plays the fixture to the end with a player whose audio renderer takes [audioMimes]; its tracks. */
    private fun play(audioMimes: Set<String>): Tracks {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val renderers = RenderersFactory { _, _, _, _, _ ->
            arrayOf(Sink(C.TRACK_TYPE_VIDEO, null), Sink(C.TRACK_TYPE_AUDIO, audioMimes))
        }
        val player = ExoPlayer.Builder(app, renderers).build()
        var error: PlaybackException? = null
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = e
            }
        })
        try {
            player.setMediaSource(ProgressiveMediaSource.Factory({ ByteArrayDataSource(bytes) }, LocalExtractorsFactory.create())
                .createMediaSource(MediaItem.fromUri(Uri.parse("data://mlp_and_ac3.mkv"))))
            player.playWhenReady = true
            player.prepare()
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && error == null && player.playbackState != Player.STATE_ENDED) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
                Thread.sleep(5)
            }
            assertNull(error)
            assertEquals("played to the end", Player.STATE_ENDED, player.playbackState)
            return player.currentTracks
        } finally {
            player.release()
        }
    }

    private fun audio(tracks: Tracks): List<Pair<String?, Boolean>> = tracks.groups
        .filter { it.type == C.TRACK_TYPE_AUDIO }
        .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).sampleMimeType to g.isTrackSupported(it, true) } }

    @Test
    fun thePlayerListsItAsUnplayableAndPlaysTheRest() {
        val tracks = play(setOf(MimeTypes.AUDIO_AC3))
        assertEquals(listOf(MatroskaAllAudioExtractor.MIME_MLP to false, MimeTypes.AUDIO_AC3 to true), audio(tracks))
        assertTrue(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
        assertNull(PlaybackFormatErrors.undecodableAudio(audio(tracks)))
    }

    @Test
    fun withNothingElseToPlayThePlayerSaysMlpCannotBeDecoded() {
        val tracks = play(emptySet())
        assertTrue(audio(tracks).none { it.second })
        assertFalse(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
        // What checkUndecodableTracks names in its notice
        assertEquals("MLP", PlaybackFormatErrors.undecodableAudio(audio(tracks)))
    }
}
