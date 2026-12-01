package com.limelight.local.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.limelight.binding.audio.Hrtf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

@OptIn(UnstableApi::class)
class BinauralAudioProcessorTest {

    private fun kemarLoader(): Hrtf.Loader {
        val local = File("src/main/assets/hrtf/kemar")
        val dir = if (local.isDirectory) local else File("app/src/main/assets/hrtf/kemar")
        assertTrue("KEMAR HRTF assets directory not found at ${dir.absolutePath}", dir.isDirectory)
        return Hrtf.Loader { name -> FileInputStream(File(dir, name)) }
    }

    @Test
    fun stereoAndMonoBypassCleanly() {
        val processor = BinauralAudioProcessor(kemarLoader(), AtomicHeadYaw(), enabledInitially = true)

        val stereoOut = processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        assertEquals(AudioFormat.NOT_SET, stereoOut)
        assertFalse(processor.isActive)

        val monoOut = processor.configure(AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        assertEquals(AudioFormat.NOT_SET, monoOut)
        assertFalse(processor.isActive)

        val quadOut = processor.configure(AudioFormat(48_000, 4, C.ENCODING_PCM_16BIT))
        assertEquals(AudioFormat.NOT_SET, quadOut)
        assertFalse(processor.isActive)
    }

    @Test
    fun downsamples96kHzAnd192kHzSurroundTo48kHzBeforeKemarHrtf() {
        val yaw = AtomicHeadYaw()
        val processor = BinauralAudioProcessor(kemarLoader(), yaw, enabledInitially = true)

        // 96 kHz TrueHD 7.1 MUST be capped to 48 kHz so taps < 256 (AUDIO_FFT_N / 2)
        val out96 = processor.configure(AudioFormat(96_000, 8, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, out96.sampleRate)
        assertEquals(2, out96.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, out96.encoding)
        assertTrue(processor.isActive)

        processor.flush()
        assertEquals(48_000, processor.activeBinauralSampleRate)
        assertTrue(
            "KEMAR taps (${processor.activeTaps}) must stay < 256 so xr_audio.c audioFftCreate never returns NULL",
            processor.activeTaps in 1 until BinauralAudioProcessor.MAX_FFT_SAFE_TAPS,
        )

        // Feed 960 frames of 96 kHz 7.1 audio with a 1 kHz tone on Front-Left (ch 0)
        val inFrames = 960
        val buf = makeInterleavedTone(inFrames, channels = 8, activeChannel = 0, sampleRate = 96_000, freqHz = 1000.0)
        processor.queueInput(buf)
        val outBuf = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        val outFrames = outBuf.remaining() / 4
        // Expect roughly 960 / 2 = ~480 frames (minus initial 6-tap filter lookahead)
        assertTrue("Expected ~470 output frames at 48 kHz, got $outFrames", outFrames in 460..480)

        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (i in 0 until outFrames) {
            val l = outBuf.short.toDouble()
            val r = outBuf.short.toDouble()
            leftEnergy += l * l
            rightEnergy += r * r
        }
        assertTrue("Expected audible binaural energy", leftEnergy > 1e6)
        assertTrue("Front-left speaker should be louder in left ear than right ear", leftEnergy > rightEnergy)

        // Also verify 192 kHz 5.1 caps cleanly to 48 kHz
        val out192 = processor.configure(AudioFormat(192_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals(48_000, out192.sampleRate)
        assertEquals(2, out192.channelCount)
        processor.flush()
        assertEquals(48_000, processor.activeBinauralSampleRate)
        assertTrue(processor.activeTaps < BinauralAudioProcessor.MAX_FFT_SAFE_TAPS)

        processor.reset()
    }

    @Test
    fun flushAndResetClearOverlapTailCompletely() {
        val processor = BinauralAudioProcessor(kemarLoader(), AtomicHeadYaw(), enabledInitially = true)
        processor.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        processor.flush()

        // 1. Feed a loud impulse block into 5.1 center channel so convolution tail is heavily populated
        val loud = makeInterleavedTone(512, channels = 6, activeChannel = 2, sampleRate = 48_000, freqHz = 800.0)
        processor.queueInput(loud)
        val firstOut = processor.output
        assertTrue(firstOut.remaining() > 0)
        firstOut.position(firstOut.limit())

        // 2. Flush (as on seek) and feed pure silence: output MUST be exact zeros (zero tail bleed!)
        processor.flush()
        val silence = ByteBuffer.allocate(512 * 6 * 2).order(ByteOrder.LITTLE_ENDIAN)
        processor.queueInput(silence)
        val afterFlushOut = processor.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(512 * 4, afterFlushOut.remaining())
        var maxAbs = 0
        while (afterFlushOut.hasRemaining()) {
            maxAbs = maxOf(maxAbs, abs(afterFlushOut.short.toInt()))
        }
        assertEquals("Flush must zero KEMAR convolution tail with zero residual bleed", 0, maxAbs)

        processor.reset()
    }

    @Test
    fun headYawShiftsBinauralEarBalance() {
        val yaw = AtomicHeadYaw()
        val processor = BinauralAudioProcessor(kemarLoader(), yaw, enabledInitially = true)
        processor.configure(AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))

        // Facing straight ahead: center channel (azimuth 0) is balanced L == R
        yaw.setHeadYawRadians(0.0f)
        processor.flush()
        processor.queueInput(makeInterleavedTone(480, 6, activeChannel = 2, sampleRate = 48_000, freqHz = 1200.0))
        val (lCenter, rCenter) = measureEarRms(processor.output)
        assertTrue("Center channel at yaw=0 should be nearly balanced", abs(lCenter - rCenter) / lCenter < 0.08)

        // Turn head 45 deg left (+pi/4): screen center swings to listener's RIGHT ear
        yaw.setHeadYawRadians((PI / 4.0).toFloat())
        processor.flush()
        processor.queueInput(makeInterleavedTone(480, 6, activeChannel = 2, sampleRate = 48_000, freqHz = 1200.0))
        val (lTurned, rTurned) = measureEarRms(processor.output)
        assertNotEquals(lTurned, rTurned, 1.0)
        assertTrue("Turning head left must swing center dialogue toward right ear", rTurned > lTurned)

        processor.reset()
    }

    private fun makeInterleavedTone(
        frames: Int,
        channels: Int,
        activeChannel: Int,
        sampleRate: Int,
        freqHz: Double,
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (f in 0 until frames) {
            val sample = (12_000.0 * sin(2.0 * PI * freqHz * f / sampleRate)).toInt().toShort()
            for (ch in 0 until channels) {
                buf.putShort(if (ch == activeChannel) sample else 0)
            }
        }
        buf.flip()
        return buf
    }

    private fun measureEarRms(buf: ByteBuffer): Pair<Double, Double> {
        val le = buf.order(ByteOrder.LITTLE_ENDIAN)
        var sumL = 0.0
        var sumR = 0.0
        var count = 0
        while (le.remaining() >= 4) {
            val l = le.short.toDouble()
            val r = le.short.toDouble()
            sumL += l * l
            sumR += r * r
            count++
        }
        return kotlin.math.sqrt(sumL / count.coerceAtLeast(1)) to kotlin.math.sqrt(sumR / count.coerceAtLeast(1))
    }
}
