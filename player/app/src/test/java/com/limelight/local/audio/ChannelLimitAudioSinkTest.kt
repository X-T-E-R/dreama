package com.limelight.local.audio

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChannelLimitAudioSinkTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun pcm(channels: Int) = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setChannelCount(channels)
        .setSampleRate(48_000)
        .build()

    @Test
    fun theAppSinkTakesUpToEightChannelsOfPcm() {
        val sink = LocalRenderersFactory(app).buildAudioSink(app, false, false)!!
        assertTrue(sink is ChannelLimitAudioSink)
        for (n in 1..8) {
            assertTrue("$n", sink.supportsFormat(pcm(n)))
            assertEquals("$n", AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, sink.getFormatSupport(pcm(n)))
        }
        for (n in listOf(9, 10, 12, 16, 24)) {
            assertFalse("$n", sink.supportsFormat(pcm(n)))
            assertEquals("$n", AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(pcm(n)))
        }
    }

    @Test
    fun withoutItTheAudioTrackWouldBeOfferedThem() {
        // Why the wrapper is there: the stock sink does not look at the count
        val plain = DefaultAudioSink.Builder(app).build()
        assertTrue(plain.supportsFormat(pcm(10)))
    }

    @Test
    fun compressedFormatsAreLeftToTheSink() {
        val sink = ChannelLimitAudioSink(DefaultAudioSink.Builder(app).build())
        val ac3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setChannelCount(10).setSampleRate(48_000).build()
        assertFalse(ChannelLimitAudioSink.tooManyChannels(ac3))
        assertEquals(DefaultAudioSink.Builder(app).build().getFormatSupport(ac3), sink.getFormatSupport(ac3))
    }
}
