package com.limelight.local

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import com.limelight.R
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.SourceKind
import com.limelight.local.stream.XmlStringLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The container, codec and audio output errors say which format failed (PluginPlayerSession.formatPlayerError). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayerFormatErrorTest {

    private val strings = XmlStringLookup

    private fun rendererError(mime: String, code: Int, video: Boolean): ExoPlaybackException {
        val f = Format.Builder().setSampleMimeType(mime).apply {
            if (video) setWidth(1920).setHeight(1080) else setChannelCount(6).setSampleRate(48_000)
        }.build()
        return ExoPlaybackException.createForRenderer(
            RuntimeException("decoder"), if (video) "video" else "audio", if (video) 0 else 1, f,
            C.FORMAT_UNSUPPORTED_SUBTYPE, false, code)
    }

    private fun ui(e: Throwable, media: String? = null, kind: SourceKind = SourceKind.WEBDAV) =
        PluginPlayerSession.formatPlayerError(e, kind, "NAS", strings, mediaName = media)

    @Test
    fun anUndecodableVideoCodecIsNamedAndNotRetried() {
        for (code in listOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)) {
            val u = ui(rendererError(MimeTypes.VIDEO_VC1, code, video = true))
            assertEquals("这台头显无法解码 VC-1 视频", u.reason)
            assertFalse(u.canRetry)
        }
        val unknown = ui(rendererError("video/x-odd", PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, video = true))
        assertEquals(strings.get(R.string.player_error_video_codec), unknown.reason)
    }

    @Test
    fun aVideoBeyondTheDecoderIsSaidSo() {
        val u = ui(rendererError(MimeTypes.VIDEO_H265, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES, video = true))
        assertEquals("HEVC 视频的分辨率或帧率超出了这台头显的解码能力", u.reason)
        assertFalse(u.canRetry)
        val failed = ui(rendererError(MimeTypes.VIDEO_H264, PlaybackException.ERROR_CODE_DECODING_FAILED, video = true))
        assertEquals(strings.get(R.string.player_error_video_decode_failed), failed.reason)
        assertTrue(failed.canRetry)
    }

    @Test
    fun undecodableAudioIsNamed() {
        val u = ui(rendererError(MimeTypes.AUDIO_DTS_X, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, video = false))
        assertEquals("DTS:X 音频无法解码", u.reason)
        assertFalse(u.canRetry)
        val out = ui(PlaybackException("track", null, PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertEquals(strings.get(R.string.player_error_audio_output), out.reason)
        assertTrue(out.canRetry)
    }

    @Test
    fun audioThatFailsPartWayIsNamedAndCanBeRetried() {
        // A decoder that started but failed on the stream (a damaged stretch): not "cannot decode"
        val u = ui(rendererError(MimeTypes.AUDIO_TRUEHD, PlaybackException.ERROR_CODE_DECODING_FAILED, video = false))
        assertEquals("TrueHD 音频解码出错，请重试", u.reason)
        assertTrue(u.canRetry)
        val unknown = ui(rendererError("audio/x-odd", PlaybackException.ERROR_CODE_DECODING_FAILED, video = false))
        assertEquals(strings.get(R.string.player_error_audio_decode_failed), unknown.reason)
        assertTrue(unknown.canRetry)
    }

    @Test
    fun anUnrecognisedContainerIsNamedFromTheFile() {
        val e = PlaybackException("none", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
        val named = ui(e, "http://nas:5005/dav/Old.WMV?x=1")
        assertEquals(ContainerSupport.message("WMV"), named.reason)
        assertFalse(named.canRetry)
        for (media in listOf(null, "content://media/external/video/media/42", "http://nas/dav/odd.mkv")) {
            val generic = ui(e, media, SourceKind.LOCAL)
            assertEquals(strings.get(R.string.player_error_container_unsupported), generic.reason)
            assertFalse(generic.canRetry)
        }
    }

    private fun videoError(w: Int, h: Int, support: Int, code: Int, mime: String = MimeTypes.VIDEO_H265): ExoPlaybackException {
        val f = Format.Builder().setSampleMimeType(mime).setWidth(w).setHeight(h).build()
        return ExoPlaybackException.createForRenderer(RuntimeException("decoder"), "video", 0, f, support, false, code)
    }

    @Test
    fun aPictureTooBigForTheDecoderSaysItsSize() {
        val cases = listOf(
            C.FORMAT_HANDLED to PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            C.FORMAT_EXCEEDS_CAPABILITIES to PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            C.FORMAT_HANDLED to PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            C.FORMAT_EXCEEDS_CAPABILITIES to PlaybackException.ERROR_CODE_DECODING_FAILED,
        )
        for ((support, code) in cases) {
            val u = ui(videoError(7680, 4320, support, code))
            assertEquals("$support/$code", "这个视频的画面是 7680×4320，超出了这台头显的解码能力。换一个分辨率低一些的版本试试", u.reason)
            assertFalse(u.canRetry)
        }
        // A 4K too fast for the decoder keeps the codec's 分辨率或帧率 message
        assertEquals(
            "HEVC 视频的分辨率或帧率超出了这台头显的解码能力",
            ui(videoError(3840, 2160, C.FORMAT_EXCEEDS_CAPABILITIES, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES)).reason,
        )
        // A codec nothing decodes is named, whatever its size
        assertEquals(
            "这台头显无法解码 VC-1 视频",
            ui(videoError(7680, 4320, C.FORMAT_UNSUPPORTED_SUBTYPE, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, MimeTypes.VIDEO_VC1)).reason,
        )
        // An 8K that failed part way on a decoder that took it is a decode failure, and retried
        val failed = ui(videoError(7680, 4320, C.FORMAT_HANDLED, PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertEquals(strings.get(R.string.player_error_video_decode_failed), failed.reason)
        assertTrue(failed.canRetry)
    }

    @Test
    fun otherDecodingErrorsKeepTheirMessage() {
        // No renderer format: the message from before, still retryable
        val e = PlaybackException("x", null, PlaybackException.ERROR_CODE_DECODING_FAILED)
        val u = ui(e)
        assertEquals(strings.get(R.string.plugin_player_error_format), u.reason)
        assertTrue(u.canRetry)
    }
}
