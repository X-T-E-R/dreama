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
    private val aac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setChannelCount(2).setSampleRate(48_000).build()
    private val init = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
    private val decoding = PlaybackException.ERROR_CODE_DECODING_FAILED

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
    fun eachFormatIsRetriedOncePerItem() {
        PlatformAudioDecoders.startItem("/films/a.mkv")
        val e = failure(decoding)
        assertSame(dts, PlatformAudioDecoders.retry(e, ffmpegDecodesAll))
        assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_DTS_HD))
        // The same failure again: the platform no longer has the format, so it goes to the user
        assertNull(PlatformAudioDecoders.retry(e, ffmpegDecodesAll))
        // Another format still gets its retry
        assertSame(ac3, PlatformAudioDecoders.retry(failure(decoding, ac3), ffmpegDecodesAll))
        // Errors that are not the platform's take nothing out
        assertNull(PlatformAudioDecoders.retry(failure(init, aac, "FfmpegAudioRenderer"), ffmpegDecodesAll))
        assertNull(PlatformAudioDecoders.retry(failure(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, aac), ffmpegDecodesAll))
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AAC))
    }

    @Test
    fun aDecoderThatFailsOnceIsBackForTheNextItem() {
        // The switch: the old player still holds the AAC decoder and the new item's cannot start
        PlatformAudioDecoders.startItem("/films/a.mkv")
        PlatformAudioDecoders.startItem("/films/b.mkv")
        assertSame(aac, PlatformAudioDecoders.retry(failure(init, aac), ffmpegDecodesAll))
        assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AAC))
        assertFalse(PlatformAudioDecoders.isExcludedForRun(MimeTypes.AUDIO_AAC))
        // The same item again (the error screen's retry, the activity started again for it): still out
        PlatformAudioDecoders.startItem("/films/b.mkv")
        assertTrue(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AAC))
        // The next one plays AAC with the headset's decoder
        PlatformAudioDecoders.startItem("/films/c.mkv")
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AAC))
        val aacDecoder = MediaCodecInfo.newInstance("c2.test.aac.decoder", MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AAC,
            null, true, false, false, false, false)
        val selector = PlatformAudioDecoders.selector { _, _, _ -> listOf(aacDecoder) }
        assertEquals(listOf(aacDecoder), selector.getDecoderInfos(MimeTypes.AUDIO_AAC, false, false))
    }

    @Test
    fun aSecondItemFailingTheSameWayTakesTheDecoderOutForTheRun() {
        PlatformAudioDecoders.startItem("/films/a.mkv")
        assertSame(aac, PlatformAudioDecoders.retry(failure(init, aac), ffmpegDecodesAll))
        // Failing to decode is not failing to start: still only for that item
        PlatformAudioDecoders.startItem("/films/b.mkv")
        assertSame(aac, PlatformAudioDecoders.retry(failure(decoding, aac), ffmpegDecodesAll))
        assertFalse(PlatformAudioDecoders.isExcludedForRun(MimeTypes.AUDIO_AAC))
        // Nor is another format failing to start
        PlatformAudioDecoders.startItem("/films/c.mkv")
        assertSame(ac3, PlatformAudioDecoders.retry(failure(init, ac3), ffmpegDecodesAll))
        assertFalse(PlatformAudioDecoders.isExcludedForRun(MimeTypes.AUDIO_AC3))
        // A second item whose AAC decoder cannot start: out for the rest of the run
        assertSame(aac, PlatformAudioDecoders.retry(failure(init, aac), ffmpegDecodesAll))
        assertTrue(PlatformAudioDecoders.isExcludedForRun(MimeTypes.AUDIO_AAC))
        for (next in listOf("/films/d.mkv", "plugin\nepisode-2")) {
            PlatformAudioDecoders.startItem(next)
            assertTrue(next, PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AAC))
            // And as the platform has no AAC decoder any more, FFmpeg's failing is shown
            assertNull(PlatformAudioDecoders.retry(failure(init, aac), ffmpegDecodesAll))
        }
        assertFalse(PlatformAudioDecoders.isExcluded(MimeTypes.AUDIO_AC3))
    }

    @Test
    fun theSameItemFailingAgainIsNotASecondItem() {
        PlatformAudioDecoders.startItem("/films/a.mkv")
        assertSame(aac, PlatformAudioDecoders.retry(failure(decoding, aac), ffmpegDecodesAll))
        // The user tries the same file again: what was out for it stays out, nothing new is counted
        PlatformAudioDecoders.startItem("/films/a.mkv")
        assertNull(PlatformAudioDecoders.retry(failure(decoding, aac), ffmpegDecodesAll))
        assertFalse(PlatformAudioDecoders.isExcludedForRun(MimeTypes.AUDIO_AAC))
    }

    @Test
    fun theSelectorHasNoDecodersForAFormatTakenOut() {
        val ac3Decoder = MediaCodecInfo.newInstance("c2.test.ac3.decoder", MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_AC3,
            null, false, false, false, false, false)
        val base = MediaCodecSelector { _, _, _ -> listOf(ac3Decoder) }
        val selector = PlatformAudioDecoders.selector(base)
        assertEquals(1, selector.getDecoderInfos(MimeTypes.AUDIO_AC3, false, false).size)
        PlatformAudioDecoders.retry(failure(init, ac3), ffmpegDecodesAll)
        assertTrue(selector.getDecoderInfos(MimeTypes.AUDIO_AC3, false, false).isEmpty())
        assertEquals(1, selector.getDecoderInfos(MimeTypes.AUDIO_E_AC3, false, false).size)
    }

    @Test
    fun takingOutJocTakesOutTheEac3DecodersThePlatformPlaysItWith() {
        assertSame(joc, PlatformAudioDecoders.retry(failure(init, joc), ffmpegDecodesAll))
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
        PlatformAudioDecoders.retry(failure(decoding, ac3), ffmpegDecodesAll)
        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE,
            RendererCapabilities.getFormatSupport(platform.capabilities.supportsFormat(ac3)))
    }
}
