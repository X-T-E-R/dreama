package com.limelight.local.audio

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlatformAudioDecodersTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private val dts = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_DTS_HD).setChannelCount(8).setSampleRate(48_000).build()
    private val joc = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3_JOC).setChannelCount(6).setSampleRate(48_000).build()
    private val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).setSampleRate(48_000).build()

    private val ffmpegDecodesAll = PlatformAudioDecoders.Decodes { true }

    @Before
    @After
    fun reset() = PlatformAudioDecoders.clear()

    private fun failure(code: Int, format: Format? = dts, renderer: String = "MediaCodecAudioRenderer") =
        ExoPlaybackException.createForRenderer(
            IllegalStateException("decoder"), renderer, 1, format, C.FORMAT_HANDLED, false, code)

    @Test
    fun aPlatformDecoderThatFailsToStartOrToDecodeIsRetriedWithFfmpeg() {
        for (code in listOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED)) {
            assertSame("$code", dts, PlatformAudioDecoders.formatToRetry(failure(code), ffmpegDecodesAll))
        }
    }

    @Test
    fun otherErrorsGoToTheUser() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        )) {
            assertNull("$code", PlatformAudioDecoders.formatToRetry(failure(code), ffmpegDecodesAll))
        }
        // FFmpeg's own failure, the video decoder's, the source's, one with no format
        val init = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        assertNull(PlatformAudioDecoders.formatToRetry(failure(init, renderer = "FfmpegAudioRenderer"), ffmpegDecodesAll))
        assertNull(PlatformAudioDecoders.formatToRetry(failure(init, renderer = "MediaCodecVideoRenderer"), ffmpegDecodesAll))
        assertNull(PlatformAudioDecoders.formatToRetry(
            ExoPlaybackException.createForSource(IOException("x"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED), ffmpegDecodesAll))
        assertNull(PlatformAudioDecoders.formatToRetry(failure(init, format = null), ffmpegDecodesAll))
        assertNull(PlatformAudioDecoders.formatToRetry(
            PlaybackException("x", null, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED), ffmpegDecodesAll))
    }

    @Test
    fun aFormatFfmpegCannotDecodeIsNotRetried() {
        val onlyAc3 = PlatformAudioDecoders.Decodes { it == MimeTypes.AUDIO_AC3 }
        assertNull(PlatformAudioDecoders.formatToRetry(failure(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED), onlyAc3))
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_DTS_HD))
    }

    @Test
    fun eachFormatIsRetriedOnce() {
        val e = failure(PlaybackException.ERROR_CODE_DECODING_FAILED)
        val format = PlatformAudioDecoders.formatToRetry(e, ffmpegDecodesAll)!!
        assertTrue(PlatformAudioDecoders.exclude(format))
        assertFalse(PlatformAudioDecoders.exclude(format))
        // The same failure again: the platform no longer has the format, so it goes to the user
        assertNull(PlatformAudioDecoders.formatToRetry(e, ffmpegDecodesAll))
        // Another format still gets its retry
        assertSame(ac3, PlatformAudioDecoders.formatToRetry(
            failure(PlaybackException.ERROR_CODE_DECODING_FAILED, ac3), ffmpegDecodesAll))
    }

    @Test
    fun theSelectorHasNoDecodersForAFormatTakenOut() {
        val ac3Decoder = MediaCodecInfo.newInstance("c2.test.ac3.decoder", MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_AC3,
            null, false, false, false, false, false)
        val base = MediaCodecSelector { _, _, _ -> listOf(ac3Decoder) }
        val selector = PlatformAudioDecoders.selector(base)
        assertEquals(1, selector.getDecoderInfos(MimeTypes.AUDIO_AC3, false, false).size)
        PlatformAudioDecoders.exclude(ac3)
        assertTrue(selector.getDecoderInfos(MimeTypes.AUDIO_AC3, false, false).isEmpty())
        assertEquals(1, selector.getDecoderInfos(MimeTypes.AUDIO_E_AC3, false, false).size)
    }

    @Test
    fun takingOutJocTakesOutTheEac3DecodersThePlatformPlaysItWith() {
        assertTrue(PlatformAudioDecoders.exclude(joc))
        assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_E_AC3_JOC))
        assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_E_AC3))
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AC3))
    }

    @Test
    fun thePlayersPlatformRendererStopsClaimingAFormatTakenOut() {
        // A headset with an AC-3 decoder
        val ac3Decoder = MediaCodecInfo.newInstance("c2.test.ac3.decoder", MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_AC3,
            null, false, false, false, false, false)
        val factory = LocalRenderersFactory(app)
        factory.setMediaCodecSelector { mime, _, _ -> if (mime == MimeTypes.AUDIO_AC3) listOf(ac3Decoder) else emptyList() }
        val renderers = factory.createRenderers(Handler(Looper.getMainLooper()),
            object : VideoRendererEventListener {}, object : AudioRendererEventListener {}, { _ -> }, { _ -> })
        val platform = renderers.first { it is MediaCodecAudioRenderer }
        assertTrue(renderers.any { it is FfmpegAudioRenderer })
        // Claimed (beyond its stated limits only because the stand-in decoder states none)
        assertTrue(RendererCapabilities.getFormatSupport(platform.capabilities.supportsFormat(ac3)) >
            C.FORMAT_UNSUPPORTED_SUBTYPE)
        PlatformAudioDecoders.exclude(ac3)
        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE,
            RendererCapabilities.getFormatSupport(platform.capabilities.supportsFormat(ac3)))
    }
}
