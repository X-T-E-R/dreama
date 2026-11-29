package com.limelight.local.audio

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.test.core.app.ApplicationProvider
import com.limelight.local.AlignedDepthRenderersFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocalRenderersFactoryTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun renderers(factory: DefaultRenderersFactory): Array<Renderer> = factory.createRenderers(
        Handler(Looper.getMainLooper()),
        object : VideoRendererEventListener {},
        object : AudioRendererEventListener {},
        { _ -> },
        { _ -> },
    )

    private fun assertPlatformFirst(rs: Array<Renderer>) {
        val platform = rs.indexOfFirst { it is MediaCodecAudioRenderer }
        val ffmpeg = rs.indexOfFirst { it is FfmpegAudioRenderer }
        assertTrue("no platform audio renderer", platform >= 0)
        assertTrue("no FFmpeg audio renderer", ffmpeg >= 0)
        // The track selector gives a track to the first renderer among the best
        // supported, so this order is what makes the platform win every tie
        assertTrue("FFmpeg ($ffmpeg) before the platform ($platform)", platform < ffmpeg)
        assertEquals(1, rs.count { it is FfmpegAudioRenderer })
        assertEquals(1, rs.count { it is MediaCodecAudioRenderer })
        assertEquals(2, rs.count { it.trackType == C.TRACK_TYPE_AUDIO })
    }

    @Test
    fun localPlaybackPrefersThePlatformDecoder() {
        assertPlatformFirst(renderers(LocalRenderersFactory(app)))
    }

    @Test
    fun alignedDepthPlaybackHasTheSameAudioRenderers() {
        assertPlatformFirst(renderers(AlignedDepthRenderersFactory(app)))
    }

    @Test
    fun withoutTheNativeLibraryFfmpegTakesNothing() {
        // As on the ABIs that get the stub: every format stays with the platform
        val ffmpeg = renderers(LocalRenderersFactory(app)).first { it is FfmpegAudioRenderer }
        val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(6).setSampleRate(48_000).build()
        assertEquals(C.FORMAT_UNSUPPORTED_TYPE,
            RendererCapabilities.getFormatSupport(ffmpeg.capabilities.supportsFormat(ac3)))
    }
}
