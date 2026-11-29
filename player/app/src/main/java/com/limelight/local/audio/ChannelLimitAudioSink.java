package com.limelight.local.audio;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;

/**
 * Turns away PCM of more than {@link ChannelPlacement#MAX_CHANNELS} channels.
 *
 * <p>{@link StereoDownmixAudioProcessor} folds up to eight channels in
 * Android's order to stereo; a decoder giving it more would have the stream
 * go to the AudioTrack unmixed, and the AudioTrack has no channel mask for
 * it. MediaCodec gives no layout for those counts, so a platform decoder is
 * not given such a track at all (its renderer asks the sink whether it takes
 * the decoded format first) and FFmpeg, which knows each channel and folds
 * the stream into eight (ChannelPlacement), gets it instead.
 */
@OptIn(markerClass = UnstableApi.class)
final class ChannelLimitAudioSink extends ForwardingAudioSink {

    ChannelLimitAudioSink(AudioSink sink) {
        super(sink);
    }

    static boolean tooManyChannels(Format format) {
        return MimeTypes.AUDIO_RAW.equals(format.sampleMimeType)
                && format.channelCount > ChannelPlacement.MAX_CHANNELS;
    }

    @Override
    public boolean supportsFormat(Format format) {
        return !tooManyChannels(format) && super.supportsFormat(format);
    }

    @Override
    public @SinkFormatSupport int getFormatSupport(Format format) {
        return tooManyChannels(format) ? SINK_FORMAT_UNSUPPORTED : super.getFormatSupport(format);
    }
}
