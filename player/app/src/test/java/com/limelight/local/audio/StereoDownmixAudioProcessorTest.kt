package com.limelight.local.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class StereoDownmixAudioProcessorTest {

    private fun pcm(frames: Int, channels: Int, sample: (Int) -> Int): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * channels * 2).order(ByteOrder.nativeOrder())
        for (f in 0 until frames) for (c in 0 until channels) b.putShort(sample(c).toShort())
        b.flip()
        return b
    }

    @Test
    fun foldsMultichannel16BitToStereo() {
        for (n in 3..8) {
            val p = StereoDownmixAudioProcessor()
            val out = p.configure(AudioFormat(48_000, n, C.ENCODING_PCM_16BIT))
            assertTrue(p.isActive)
            assertEquals(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT), out)
        }
    }

    @Test
    fun passesMonoStereoAndOtherEncodings() {
        for (f in listOf(
            AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT),
            AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT),
            AudioFormat(48_000, 10, C.ENCODING_PCM_16BIT),
            // Float output is off in the app; were it on, the sink would leave this out
            AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT),
        )) {
            val p = StereoDownmixAudioProcessor()
            p.configure(f)
            assertFalse("$f", p.isActive)
        }
    }

    @Test
    fun mixesWhatIsQueued() {
        val p = StereoDownmixAudioProcessor()
        p.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        // Dialogue in the centre only
        p.queueInput(pcm(100, 6) { c -> if (c == 2) 10_000 else 0 })
        val out = p.output.order(ByteOrder.nativeOrder())
        assertEquals(100 * 4, out.remaining())
        val expected = (10_000 * StereoDownmix.MINUS_3DB * StereoDownmix.OUTPUT_GAIN).roundToInt()
        repeat(100) {
            assertEquals(expected.toDouble(), out.short.toDouble(), 1.0)
            assertEquals(expected.toDouble(), out.short.toDouble(), 1.0)
        }
    }

    @Test
    fun aNewLayoutAfterFlushIsMixedForItsCount() {
        val p = StereoDownmixAudioProcessor()
        p.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        p.queueInput(pcm(10, 6) { 0 })
        p.output
        p.configure(AudioFormat(44_100, 8, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        p.queueInput(pcm(10, 8) { c -> if (c == 7) 8_000 else 0 })
        val out = p.output.order(ByteOrder.nativeOrder())
        assertEquals(40, out.remaining())
        // Side right: right only
        assertEquals(0, out.short.toInt())
        assertEquals((8_000 * 0.5f * StereoDownmix.OUTPUT_GAIN).roundToInt().toDouble(), out.short.toDouble(), 1.0)
    }
}
