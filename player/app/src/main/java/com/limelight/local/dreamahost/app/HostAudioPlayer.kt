package com.limelight.local.dreamahost.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import com.limelight.LimeLog
import com.limelight.local.dreamahost.AacConfig
import com.limelight.local.dreamahost.AudioJitterBuffer
import com.limelight.local.dreamahost.AudioPacket
import com.limelight.local.dreamahost.OpusCsd
import com.limelight.local.dreamahost.StreamInfo
import java.nio.ByteBuffer

/**
 * The Mac's sound: packets into a small jitter buffer (about 40 ms), then one at a time through a MediaCodec
 * decoder (Opus or AAC) into an AudioTrack. The play thread is paced by the AudioTrack's blocking writes; a
 * missing packet plays as one frame of silence, late packets are dropped, and a buffer that stays large is
 * trimmed a packet at a time so the delay does not creep up.
 */
class HostAudioPlayer private constructor(
    private val codec: MediaCodec,
    private val track: AudioTrack,
    private val frameSamples: Int,
    private val channels: Int,
    sampleRate: Int,
) {
    private val frameNs = frameSamples * 1_000_000_000L / sampleRate
    val jitter = AudioJitterBuffer(frameNs)
    private val silence = ByteArray(frameSamples * channels * 2)
    @Volatile private var running = true
    private val thread = Thread({ playLoop() }, "dreama-host-audio")
    private var pts = 0L

    init {
        thread.start()
    }

    /** Media thread. */
    fun push(p: AudioPacket) {
        if (running) jitter.push(p)
    }

    /** Reconnect: the next stream starts over. */
    fun clear() = jitter.clear()

    /**
     * Stops playback without waiting: the play thread notices within one blocking write or codec wait and
     * frees the decoder and the track itself, so the caller (often the main thread) never blocks here.
     */
    fun release() {
        running = false
        jitter.clear()
        thread.interrupt()
    }

    /** Play thread, on its way out: nothing else touches the codec or the track any more. */
    private fun freeResources() {
        try {
            codec.stop()
        } catch (_: RuntimeException) {
        }
        try {
            codec.release()
        } catch (_: RuntimeException) {
        }
        try {
            track.pause()
            track.flush()
            track.stop()
        } catch (_: RuntimeException) {
        }
        try {
            track.release()
        } catch (_: RuntimeException) {
        }
    }

    private fun playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val info = MediaCodec.BufferInfo()
        try {
            track.play()
            while (running) {
                jitter.trimIfPersistentlyLarge(System.nanoTime())
                when (val pop = jitter.pop()) {
                    is AudioJitterBuffer.Pop.Packet -> decode(pop.packet, info)
                    AudioJitterBuffer.Pop.Gap -> track.write(silence, 0, silence.size)
                    AudioJitterBuffer.Pop.Empty -> Thread.sleep(2)
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: RuntimeException) {
            if (running) LimeLog.warning("depth3d: dreama-host: audio stopped: $e")
        } finally {
            running = false
            freeResources()
        }
    }

    private fun decode(p: AudioPacket, info: MediaCodec.BufferInfo) {
        val index = codec.dequeueInputBuffer(INPUT_WAIT_US)
        if (index < 0) {
            track.write(silence, 0, silence.size)
            return
        }
        val buf = codec.getInputBuffer(index) ?: return
        buf.clear()
        if (p.data.size > buf.capacity()) {
            codec.queueInputBuffer(index, 0, 0, pts, 0)
            return
        }
        buf.put(p.data)
        codec.queueInputBuffer(index, 0, p.data.size, pts, 0)
        pts += frameNs / 1000
        drain(info, OUTPUT_WAIT_US)
    }

    private fun drain(info: MediaCodec.BufferInfo, firstWaitUs: Long) {
        var wait = firstWaitUs
        while (running) {
            val out = codec.dequeueOutputBuffer(info, wait)
            wait = 0
            if (out < 0) return
            val buf: ByteBuffer? = codec.getOutputBuffer(out)
            if (buf != null && info.size > 0) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                track.write(buf, info.size, AudioTrack.WRITE_BLOCKING)
            }
            codec.releaseOutputBuffer(out, false)
        }
    }

    companion object {
        private const val INPUT_WAIT_US = 5_000L
        private const val OUTPUT_WAIT_US = 10_000L

        /** A player for this stream, or null when it has no sound or the decoder will not start. */
        fun create(stream: StreamInfo): HostAudioPlayer? {
            val rate = stream.audioSampleRate.toInt().takeIf { it > 0 } ?: 48_000
            val channels = stream.audioChannels.coerceIn(1, 2)
            val frame = stream.audioFrameSamples.takeIf { it > 0 } ?: (rate / 100)
            val format: MediaFormat = when (stream.audioCodec) {
                AUDIO_OPUS -> {
                    val csd = OpusCsd.from(stream.audioConfig, channels) ?: return null
                    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, channels).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd.csd0))
                        setByteBuffer("csd-1", ByteBuffer.wrap(csd.csd1))
                        setByteBuffer("csd-2", ByteBuffer.wrap(csd.csd2))
                    }
                }
                AUDIO_AAC_LC, AUDIO_AAC_ELD -> {
                    val asc = stream.audioConfig.takeIf { it.isNotEmpty() } ?: AacConfig.lc(rate, channels) ?: return null
                    MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                    }
                }
                else -> return null
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var created: MediaCodec? = null
            val mc = try {
                MediaCodec.createDecoderByType(mime).also {
                    created = it
                    it.configure(format, null, null, 0)
                    it.start()
                }
            } catch (e: Exception) {
                LimeLog.warning("depth3d: dreama-host: audio decoder $mime did not start: $e")
                // A codec that was created but would not configure or start still holds a hardware slot.
                try {
                    created?.release()
                } catch (_: RuntimeException) {
                }
                return null
            }
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val min = AudioTrack.getMinBufferSize(rate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            // Room for a little over two frames beyond the platform minimum; the jitter buffer holds the rest.
            val bytes = maxOf(min, frame * channels * 2 * 4)
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .build())
                    .setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (e: Exception) {
                LimeLog.warning("depth3d: dreama-host: audio track did not start: $e")
                try {
                    mc.stop()
                } catch (_: RuntimeException) {
                }
                mc.release()
                return null
            }
            LimeLog.info("depth3d: dreama-host: audio $mime ${rate}Hz ${channels}ch, ${frame} samples/packet")
            return HostAudioPlayer(mc, track, frame, channels, rate)
        }

        // STREAM_STARTED.audioCodec
        const val AUDIO_OPUS = 1
        const val AUDIO_AAC_LC = 2
        const val AUDIO_AAC_ELD = 3
    }
}
