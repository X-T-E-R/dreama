package androidx.media3.decoder.ffmpeg

import androidx.media3.common.MimeTypes
import com.limelight.local.media.CodecNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every audio type Media3 asks FFmpeg for has its decoder in the build
 * (jni/ffmpeg-audio/build-ffmpeg.sh), so none is listed as supported and then
 * fails to open; and every decoder in the build is there for a type.
 */
class FfmpegCodecCoverageTest {

    private val script = listOf(
        "src/main/jni/ffmpeg-audio/build-ffmpeg.sh",
        "app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh",
        "player/app/src/main/jni/ffmpeg-audio/build-ffmpeg.sh",
    ).map(::File).first { it.isFile }

    private val decoders: Set<String> = Regex("^DECODERS=\"([^\"]*)\"", RegexOption.MULTILINE)
        .find(script.readText())!!.groupValues[1].split(' ').filter { it.isNotEmpty() }.toSet()

    /** Each type and the decoder for it. */
    private val audio = mapOf(
        MimeTypes.AUDIO_AAC to "aac",
        MimeTypes.AUDIO_MPEG to "mp3",
        MimeTypes.AUDIO_MPEG_L1 to "mp3",
        MimeTypes.AUDIO_MPEG_L2 to "mp3",
        MimeTypes.AUDIO_AC3 to "ac3",
        MimeTypes.AUDIO_E_AC3 to "eac3",
        MimeTypes.AUDIO_E_AC3_JOC to "eac3",
        MimeTypes.AUDIO_TRUEHD to "truehd",
        MimeTypes.AUDIO_DTS to "dca",
        MimeTypes.AUDIO_DTS_HD to "dca",
        MimeTypes.AUDIO_DTS_EXPRESS to "dca",
        MimeTypes.AUDIO_VORBIS to "vorbis",
        MimeTypes.AUDIO_OPUS to "opus",
        MimeTypes.AUDIO_AMR_NB to "amrnb",
        MimeTypes.AUDIO_AMR_WB to "amrwb",
        MimeTypes.AUDIO_FLAC to "flac",
        MimeTypes.AUDIO_ALAC to "alac",
        MimeTypes.AUDIO_MLAW to "pcm_mulaw",
        MimeTypes.AUDIO_ALAW to "pcm_alaw",
    )

    @Test
    fun everyAudioTypeHasItsDecoderBuilt() {
        for ((mime, decoder) in audio) {
            assertEquals(mime, decoder, FfmpegLibrary.getCodecName(mime))
            assertTrue("$decoder for $mime is not in DECODERS", decoder in decoders)
            assertNotNull("no label for $mime", CodecNames.audio(mime))
        }
    }

    @Test
    fun everyBuiltDecoderIsForAType() {
        // mlp: Media3 has no MLP type (Matroska's A_MLP is not mapped); it shares
        // its code with truehd, so it costs almost nothing to keep ready
        val unused = decoders - audio.values.toSet() - "mlp"
        assertTrue("decoders no type reaches: $unused", unused.isEmpty())
    }

    @Test
    fun noVideoDecoderIsBuilt() {
        assertTrue(decoders.none { it in setOf("h264", "hevc", "vp9", "av1", "mpeg2video", "vc1") })
    }
}
