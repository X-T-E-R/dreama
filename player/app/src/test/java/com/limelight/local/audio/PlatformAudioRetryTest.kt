package com.limelight.local.audio

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.extractor.fixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The player's side of handing a failed headset decoder's track to FFmpeg:
 * the decision LocalPlayerXR acts on, and the 「缓冲中」 it does not show while
 * the item prepares again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlatformAudioRetryTest {

    private val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(2).setSampleRate(48_000).build()

    @Before
    @After
    fun reset() = PlatformAudioDecoders.clear()

    private fun failure(code: Int, renderer: String = PlatformAudioDecoders.PLATFORM_RENDERER) =
        ExoPlaybackException.createForRenderer(
            IllegalStateException("decoder"), renderer, 1, ac3, C.FORMAT_HANDLED, false, code)

    @Test
    fun theRetryIsQuietUntilThePlayerIsReadyAgain() {
        val retry = PlatformAudioRetry { true }
        retry.startItem("/films/a.m2ts")
        assertFalse(retry.isQuiet)
        assertSame(ac3, retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertTrue(retry.isQuiet)
        // Reported after the error, as the player goes idle with it; then the preparation
        retry.onPlaybackStateChanged(Player.STATE_IDLE)
        assertTrue(retry.isQuiet)
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertTrue(retry.isQuiet)
        retry.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(retry.isQuiet)
        // A stall after that is one
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertFalse(retry.isQuiet)
    }

    @Test
    fun anErrorShownOrANewItemEndsTheQuiet() {
        val retry = PlatformAudioRetry { true }
        retry.startItem("/films/a.m2ts")
        retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertTrue(retry.isQuiet)
        // FFmpeg fails as well: shown, and nothing is waited for any more
        assertNull(retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, "FfmpegAudioRenderer")))
        assertFalse(retry.isQuiet)

        retry.startItem("/films/b.m2ts")
        retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        retry.startItem("/films/c.m2ts")
        assertFalse(retry.isQuiet)
        retry.onPlaybackStateChanged(Player.STATE_ENDED)
        assertFalse(retry.isQuiet)
    }

    /**
     * The quiet lasts [PlatformAudioRetry.QUIET_MS] at most: a retry still
     * buffering after that is a stall, said once, when the player next polls.
     */
    @Test
    fun aRetryStillBufferingAfterTheQuietIsAStall() {
        var now = 10_000L
        val retry = PlatformAudioRetry({ true }, { now })
        retry.startItem("/films/a.m2ts")
        assertSame(ac3, retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        retry.onPlaybackStateChanged(Player.STATE_IDLE)
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        now += PlatformAudioRetry.QUIET_MS - 1
        assertTrue(retry.isQuiet)
        assertFalse(retry.quietRanOut())
        now += 1
        assertFalse(retry.isQuiet)
        assertTrue("still buffering: shown now", retry.quietRanOut())
        assertFalse("once", retry.quietRanOut())
        assertFalse(retry.isQuiet)

        // Ready in time: nothing to say, then or later
        PlatformAudioDecoders.clear()
        retry.startItem("/films/b.m2ts")
        assertSame(ac3, retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        now += 500
        retry.onPlaybackStateChanged(Player.STATE_READY)
        now += PlatformAudioRetry.QUIET_MS
        assertFalse(retry.quietRanOut())
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertFalse(retry.isQuiet)
        assertFalse(retry.quietRanOut())

        // Past the quiet before buffering again: that buffering is shown as it comes
        PlatformAudioDecoders.clear()
        retry.startItem("/films/c.m2ts")
        assertSame(ac3, retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        retry.onPlaybackStateChanged(Player.STATE_IDLE)
        now += PlatformAudioRetry.QUIET_MS
        assertFalse(retry.quietRanOut())
        retry.onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertFalse(retry.isQuiet)
        assertFalse(retry.quietRanOut())
    }

    @Test
    fun aFormatFfmpegCannotDecodeGoesToTheUser() {
        val retry = PlatformAudioRetry { it != MimeTypes.AUDIO_AC3 }
        retry.startItem("/films/a.m2ts")
        assertNull(retry.onPlayerError(failure(PlaybackException.ERROR_CODE_DECODING_FAILED)))
        assertFalse(retry.isQuiet)
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AC3))
    }

    /**
     * A real player, wired as LocalPlayerXR wires it, whose headset AC-3
     * decoder fails part-way through: FFmpeg's renderer takes the track at
     * the same place, the film plays to its end, no error is shown and no
     * 「缓冲中」 either, although the player did buffer again after being ready.
     */
    @Test
    fun aDecoderThatFailsMidFilmHandsItsTrackToFfmpegQuietly() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val platform = FlakyPlatformDecoder(failAtUs = 600_000)
        val ffmpeg = AudioSink("FfmpegAudioRenderer")
        val renderers = RenderersFactory { _, _, _, _, _ ->
            arrayOf(Sink(C.TRACK_TYPE_VIDEO), platform, ffmpeg, Sink(C.TRACK_TYPE_TEXT))
        }
        val player = ExoPlayer.Builder(app, renderers).build()
        val retry = PlatformAudioRetry { it == MimeTypes.AUDIO_AC3 }
        var ready = false
        var shown: PlaybackException? = null
        var bufferingAfterReady = 0
        var bufferingNotices = 0
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                retry.onPlaybackStateChanged(state)
                if (state == Player.STATE_READY) {
                    ready = true
                } else if (state == Player.STATE_BUFFERING && ready) {
                    bufferingAfterReady++
                    if (!retry.isQuiet) {
                        bufferingNotices++
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (retry.onPlayerError(error) != null) {
                    player.seekTo(player.currentPosition)
                    player.prepare()
                } else {
                    shown = error
                }
            }
        })
        try {
            retry.startItem("data://Concert.m2ts")
            player.setMediaSource(ProgressiveMediaSource.Factory({ ByteArrayDataSource(fixture("avc_ac3_pgs.m2ts")) },
                LocalExtractorsFactory.create()).createMediaSource(MediaItem.fromUri(Uri.parse("data://Concert.m2ts"))))
            player.prepare()
            player.playWhenReady = true
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline && shown == null && player.playbackState != Player.STATE_ENDED) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
                Thread.sleep(5)
            }
            assertNull(shown)
            assertEquals("played to the end", Player.STATE_ENDED, player.playbackState)
            assertEquals(1, platform.failures)
            assertTrue("FFmpeg played the rest: ${ffmpeg.samples}", ffmpeg.samples > 0)
            assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AC3))
            // The player did go through buffering again, and said nothing of it
            assertTrue(bufferingAfterReady >= 1)
            assertEquals(0, bufferingNotices)
        } finally {
            player.release()
        }
    }

    /** Takes and drops every sample of its type. */
    private open class Sink(type: Int, private val name: String = "Sink-$type") : BaseRenderer(type) {
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private val holder = FormatHolder()
        private var ended = false
        protected var format: Format? = null
        var samples = 0
        override fun getName() = name
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
            if (MimeTypes.getTrackType(format.sampleMimeType) == trackType) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun isReady() = true
        override fun isEnded() = ended
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
            ended = false
        }
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            beforeRender(positionUs)
            while (!ended) {
                buffer.clear()
                when (readSource(holder, buffer, 0)) {
                    C.RESULT_BUFFER_READ -> if (buffer.isEndOfStream) ended = true else samples++
                    C.RESULT_FORMAT_READ -> format = holder.format
                    else -> return
                }
            }
        }
        open fun beforeRender(positionUs: Long) {}
    }

    private class AudioSink(name: String) : Sink(C.TRACK_TYPE_AUDIO, name)

    /**
     * The headset's AC-3 decoder, under the name the player checks, that fails
     * to decode once playback passes [failAtUs]; out of the running once
     * PlatformAudioDecoders has taken AC-3 out, as MediaCodecAudioRenderer is.
     */
    private class FlakyPlatformDecoder(private val failAtUs: Long) :
        Sink(C.TRACK_TYPE_AUDIO, PlatformAudioDecoders.PLATFORM_RENDERER) {
        var failures = 0
        private var startUs = C.TIME_UNSET
        override fun supportsFormat(format: Format): Int = RendererCapabilities.create(when {
            MimeTypes.getTrackType(format.sampleMimeType) != trackType -> C.FORMAT_UNSUPPORTED_TYPE
            PlatformAudioDecoders.isExcluded(format.sampleMimeType!!) -> C.FORMAT_UNSUPPORTED_SUBTYPE
            else -> C.FORMAT_HANDLED
        })
        override fun beforeRender(positionUs: Long) {
            val f = format ?: return
            // Renderer time starts at an offset: count from the first frame rendered
            if (startUs == C.TIME_UNSET) {
                startUs = positionUs
            }
            if (positionUs - startUs >= failAtUs) {
                failures++
                throw createRendererException(IllegalStateException("decoder stopped"), f,
                    PlaybackException.ERROR_CODE_DECODING_FAILED)
            }
        }
    }
}
