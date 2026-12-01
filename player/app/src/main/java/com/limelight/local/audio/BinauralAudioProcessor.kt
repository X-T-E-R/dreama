package com.limelight.local.audio

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.limelight.LimeLog
import com.limelight.binding.audio.BinauralRenderer
import com.limelight.binding.audio.HeadYaw
import com.limelight.binding.audio.Hrtf
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lock-free head-yaw channel carrying radians across XR render thread -> ExoPlayer audio thread
 * without allocations or locks.
 */
class AtomicHeadYaw : HeadYaw {
    private val yawBits = AtomicInteger(java.lang.Float.floatToRawIntBits(0.0f))

    fun setHeadYawRadians(radians: Float) {
        val safe = if (radians.isFinite()) radians else 0.0f
        yawBits.set(java.lang.Float.floatToRawIntBits(safe))
    }

    override fun headYawRadians(): Float {
        val v = java.lang.Float.intBitsToFloat(yawBits.get())
        return if (v.isFinite()) v else 0.0f
    }
}

/**
 * Anti-aliased multichannel PCM16 downsampler capping sample rates above [targetRate] (e.g.
 * 88.2 / 96 / 192 kHz TrueHD & Hi-Res FLAC) to 48 kHz BEFORE [BinauralRenderer] convolution.
 *
 * `xr_audio.c` rejects `taps >= AUDIO_FFT_N / 2` (256). At 96 kHz KEMAR
 * expands to ~349 taps and `audioFftCreate` returns NULL; at <= 48 kHz `taps <= 175 < 256` so
 * the native FFT overlap-save kernel always succeeds.
 */
internal class MultichannelDownsampler(
    private val channels: Int,
    private val inputRate: Int,
    private val outputRate: Int,
) {
    private val step: Double = inputRate.toDouble() / outputRate.toDouble()
    private val halfWidth: Int = HALF_WIDTH
    private val kernelSize: Int = halfWidth * 2
    private val cutoff: Double = (outputRate.toDouble() / inputRate.toDouble()).coerceIn(0.1, 1.0) * 0.92

    // Circular/shifted history of the last (kernelSize) input frames across chunks
    private var ring = ShortArray(0)
    private var ringFrames: Int = 0
    private var phase: Double = 0.0

    fun reset() {
        ringFrames = 0
        phase = 0.0
        if (ring.isNotEmpty()) {
            ring.fill(0)
        }
    }

    /**
     * Downsamples [inFrames] interleaved PCM16 frames from [input] into an interleaved short array
     * at [outputRate]. Maintains continuity across chunk boundaries without clicks.
     */
    fun process(input: ShortArray, inFrames: Int): ShortArray {
        if (inFrames <= 0) return EMPTY_SHORTS
        val totalFrames = ringFrames + inFrames
        val combined = ShortArray(totalFrames * channels)
        if (ringFrames > 0) {
            System.arraycopy(ring, 0, combined, 0, ringFrames * channels)
        }
        System.arraycopy(input, 0, combined, ringFrames * channels, inFrames * channels)

        // Ensure enough lookahead samples for the windowed-sinc filter
        val maxPos = (totalFrames - halfWidth - 1).toDouble()
        if (maxPos < halfWidth.toDouble()) {
            // Buffer until we have enough context frames
            ring = combined
            ringFrames = totalFrames
            return EMPTY_SHORTS
        }

        val startPos = if (phase < halfWidth.toDouble()) halfWidth.toDouble() else phase
        val estOutFrames = (((maxPos - startPos) / step).toInt() + 2).coerceAtLeast(0)
        val out = ShortArray(estOutFrames * channels)
        var outCount = 0
        var pos = startPos

        while (pos <= maxPos) {
            val center = floor(pos).toInt()
            val frac = pos - center
            val outBase = outCount * channels
            for (ch in 0 until channels) {
                var acc = 0.0
                var weightSum = 0.0
                for (k in -halfWidth + 1..halfWidth) {
                    val idx = center + k
                    val x = k.toDouble() - frac
                    val w = windowedSinc(x)
                    acc += combined[idx * channels + ch].toDouble() * w
                    weightSum += w
                }
                val sample = if (weightSum != 0.0) acc / weightSum else 0.0
                out[outBase + ch] = clampPcm16(sample)
            }
            outCount++
            pos += step
        }

        // Advance consumed prefix, preserving [keepFrom .. totalFrames) for next chunk
        val consumed = (floor(pos).toInt() - halfWidth).coerceIn(0, totalFrames)
        val remaining = totalFrames - consumed
        ring = ShortArray(remaining * channels)
        if (remaining > 0) {
            System.arraycopy(combined, consumed * channels, ring, 0, remaining * channels)
        }
        ringFrames = remaining
        phase = pos - consumed.toDouble()

        return if (outCount == estOutFrames) out else out.copyOf(outCount * channels)
    }

    private fun windowedSinc(x: Double): Double {
        val scaled = cutoff * x
        val sinc = if (kotlin.math.abs(scaled) < 1e-9) 1.0 else sin(PI * scaled) / (PI * scaled)
        // Blackman window over [-halfWidth, +halfWidth]
        val u = (x + halfWidth) / kernelSize.toDouble()
        if (u < 0.0 || u > 1.0) return 0.0
        val win = 0.42 - 0.5 * cos(2.0 * PI * u) + 0.08 * cos(4.0 * PI * u)
        return cutoff * sinc * win
    }

    companion object {
        private const val HALF_WIDTH = 6
        private val EMPTY_SHORTS = ShortArray(0)

        private fun clampPcm16(v: Double): Short {
            val r = v.roundToInt()
            return when {
                r > Short.MAX_VALUE -> Short.MAX_VALUE
                r < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> r.toShort()
            }
        }
    }
}

/**
 * Media3 [AudioProcessor] bridging local / WebDAV / SMB / plugin 5.1 & 7.1 surround tracks
 * through `dreama`'s KEMAR HRTF [BinauralRenderer] with head-tracked yaw.
 *
 * Hard invariants:
 * 1. `<= 2` channel mono/stereo tracks bypass cleanly (`AudioFormat.NOT_SET`), zero overhead.
 * 2. Any `> 48 kHz` multichannel track (`88.2 / 96 / 192 kHz` TrueHD/FLAC) is downsampled to
 *    `48 kHz` BEFORE [BinauralRenderer.configure] & [BinauralRenderer.render] so `taps < 256`
 *    and `xr_audio.c:351` (`audioFftCreate`) never returns NULL.
 * 3. [onFlush] and [onReset] zero the downsampler history and reset the binaural convolver's
 *    overlap/tail state so seeks and track switches never bleed old audio into the new position.
 */
@OptIn(UnstableApi::class)
class BinauralAudioProcessor(
    private val hrtfLoader: Hrtf.Loader?,
    private val headYaw: HeadYaw = AtomicHeadYaw(),
    enabledInitially: Boolean = true,
) : BaseAudioProcessor() {

    private val enabled = AtomicBoolean(enabledInitially)

    @Volatile
    private var cachedHrtf: Hrtf? = null

    private var renderer: BinauralRenderer? = null
    private var downsampler: MultichannelDownsampler? = null
    private var configuredChannels: Int = 0
    private var configuredInputRate: Int = 0
    private var configuredBinauralRate: Int = 0
    private var inputScratch: ShortArray = ShortArray(0)
    private var stereoScratch: ShortArray = ShortArray(0)

    /** Exposed for tests & diagnostics: effective sample rate handed to [BinauralRenderer]. */
    val activeBinauralSampleRate: Int
        get() = configuredBinauralRate

    /** Exposed for tests & diagnostics: KEMAR tap count at [activeBinauralSampleRate]. */
    val activeTaps: Int
        get() = renderer?.taps() ?: 0

    fun setEnabled(on: Boolean) {
        enabled.set(on)
    }

    fun isEnabled(): Boolean = enabled.get()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (!enabled.get() || hrtfLoader == null) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        // Cleanly bypass mono, 2.0 stereo, and non-5.1/7.1 layouts (3/4/5/7ch fall through to StereoDownmix)
        val ch = inputAudioFormat.channelCount
        if (ch != 6 && ch != 8) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        val hrtf = getOrLoadHrtf() ?: return AudioProcessor.AudioFormat.NOT_SET
        val targetRate = capSampleRate(inputAudioFormat.sampleRate)
        if (hrtf.taps(targetRate) >= MAX_FFT_SAFE_TAPS) {
            LimeLog.warning("depth3d: binaural taps ${hrtf.taps(targetRate)} >= $MAX_FFT_SAFE_TAPS at $targetRate Hz; bypassing")
            return AudioProcessor.AudioFormat.NOT_SET
        }
        return AudioProcessor.AudioFormat(targetRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val fmt = inputAudioFormat
        if (fmt == AudioProcessor.AudioFormat.NOT_SET || !isActive) {
            releaseRenderer()
            return
        }
        val hrtf = getOrLoadHrtf()
        if (hrtf == null) {
            releaseRenderer()
            return
        }
        val targetRate = capSampleRate(fmt.sampleRate)
        val needsRebuild = renderer == null ||
            configuredChannels != fmt.channelCount ||
            configuredBinauralRate != targetRate

        if (needsRebuild) {
            releaseRenderer()
            val r = BinauralRenderer()
            r.configure(fmt.channelCount, targetRate, hrtf, 0.0f, DEFAULT_BLOCK_FRAMES)
            renderer = r
            configuredChannels = fmt.channelCount
            configuredBinauralRate = targetRate
        } else {
            renderer?.reset()
        }

        if (fmt.sampleRate > MAX_BINAURAL_SAMPLE_RATE) {
            if (downsampler == null || configuredInputRate != fmt.sampleRate || configuredChannels != fmt.channelCount) {
                downsampler = MultichannelDownsampler(fmt.channelCount, fmt.sampleRate, targetRate)
            } else {
                downsampler?.reset()
            }
        } else {
            downsampler = null
        }
        configuredInputRate = fmt.sampleRate
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val r = renderer
        val ch = inputAudioFormat.channelCount
        if (r == null || (ch != 6 && ch != 8)) {
            inputBuffer.position(inputBuffer.limit())
            return
        }
        val frameBytes = ch * 2
        val inFrames = inputBuffer.remaining() / frameBytes
        if (inFrames <= 0) {
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val sampleCount = inFrames * ch
        if (inputScratch.size < sampleCount) {
            inputScratch = ShortArray(sampleCount)
        }
        val le = inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        le.asShortBuffer().get(inputScratch, 0, sampleCount)
        inputBuffer.position(inputBuffer.position() + inFrames * frameBytes)

        val pcmForHrtf: ShortArray
        val hrtfFrames: Int
        val ds = downsampler
        if (ds != null) {
            pcmForHrtf = ds.process(inputScratch, inFrames)
            hrtfFrames = pcmForHrtf.size / ch
            if (hrtfFrames <= 0) {
                return
            }
        } else {
            pcmForHrtf = inputScratch
            hrtfFrames = inFrames
        }

        val stereoSamples = hrtfFrames * 2
        if (stereoScratch.size < stereoSamples) {
            stereoScratch = ShortArray(stereoSamples)
        }
        val yaw = headYaw.headYawRadians().let { if (it.isFinite()) it else 0.0f }
        r.render(pcmForHrtf, hrtfFrames, yaw, stereoScratch)

        val out = replaceOutputBuffer(stereoSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        out.asShortBuffer().put(stereoScratch, 0, stereoSamples)
        out.position(stereoSamples * 2)
        out.flip()
    }

    override fun onReset() {
        releaseRenderer()
        downsampler = null
        configuredChannels = 0
        configuredInputRate = 0
        configuredBinauralRate = 0
        inputScratch = ShortArray(0)
        stereoScratch = ShortArray(0)
    }

    private fun releaseRenderer() {
        renderer?.let { r ->
            r.reset()
            r.release()
        }
        renderer = null
        downsampler?.reset()
    }

    private fun getOrLoadHrtf(): Hrtf? {
        cachedHrtf?.let { return it }
        val loader = hrtfLoader ?: return null
        return try {
            Hrtf(loader).also { cachedHrtf = it }
        } catch (e: IOException) {
            LimeLog.warning("depth3d: failed to load KEMAR HRTF assets for local binaural: ${e.message}")
            null
        }
    }

    companion object {
        /** Hard upper bound keeping KEMAR taps (<= 175) safely below xr_audio AUDIO_FFT_N / 2 (256). */
        const val MAX_BINAURAL_SAMPLE_RATE = 48_000
        const val MAX_FFT_SAFE_TAPS = 256
        private const val DEFAULT_BLOCK_FRAMES = 512
        private const val KEMAR_ASSET_DIR = "hrtf/kemar/"

        @JvmStatic
        fun capSampleRate(sampleRate: Int): Int =
            if (sampleRate > MAX_BINAURAL_SAMPLE_RATE) MAX_BINAURAL_SAMPLE_RATE else sampleRate

        @JvmStatic
        fun forContext(
            context: Context,
            headYaw: HeadYaw,
            enabled: Boolean = true,
        ): BinauralAudioProcessor {
            val assets = context.applicationContext.assets
            val loader = Hrtf.Loader { name -> assets.open(KEMAR_ASSET_DIR + name) }
            return BinauralAudioProcessor(loader, headYaw, enabled)
        }
    }
}
