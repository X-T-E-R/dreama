package com.limelight.local.audio;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;

/**
 * {@link StereoDownmix} in the audio sink's processor chain, so platform and
 * FFmpeg decoded audio are folded down the same way. The sink hands its
 * processors 16-bit PCM; anything else, mono and stereo pass through.
 */
@OptIn(markerClass = UnstableApi.class)
public final class StereoDownmixAudioProcessor extends BaseAudioProcessor {

    @Nullable
    private StereoDownmix mix;

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                || !StereoDownmix.mixes(inputAudioFormat.channelCount)
                || inputAudioFormat.sampleRate <= 0) {
            return AudioFormat.NOT_SET;
        }
        return new AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT);
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        StereoDownmix m = mix;
        if (m == null) {
            // Not flushed since configure; nothing sensible to output
            inputBuffer.position(inputBuffer.limit());
            return;
        }
        int frameBytes = 2 * inputAudioFormat.channelCount;
        int frames = inputBuffer.remaining() / frameBytes;
        ByteBuffer out = replaceOutputBuffer(frames * 4);
        m.process(inputBuffer, out);
        // A partial frame cannot be mixed; the sink only queues whole ones
        inputBuffer.position(inputBuffer.limit());
        out.flip();
    }

    @Override
    protected void onFlush(AudioProcessor.StreamMetadata streamMetadata) {
        if (inputAudioFormat != AudioFormat.NOT_SET && StereoDownmix.mixes(inputAudioFormat.channelCount)) {
            StereoDownmix m = mix;
            if (m != null && m.matches(inputAudioFormat.channelCount, inputAudioFormat.sampleRate)) {
                m.reset();
            } else {
                mix = new StereoDownmix(inputAudioFormat.channelCount, inputAudioFormat.sampleRate);
            }
        } else {
            mix = null;
        }
    }

    @Override
    protected void onReset() {
        mix = null;
    }
}
