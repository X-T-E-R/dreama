package com.limelight.local.audio;

import android.content.Context;
import android.os.Handler;

import androidx.annotation.OptIn;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;

import com.limelight.binding.audio.HeadYaw;

import java.util.ArrayList;

/**
 * Renderers for local, WebDAV, DLNA and plugin playback: Media3's defaults,
 * plus FFmpeg audio decoding behind the platform's ("on, prefer platform").
 *
 * <p>The platform {@link androidx.media3.exoplayer.audio.MediaCodecAudioRenderer}
 * comes first and {@link FfmpegAudioRenderer} after it, so a format both can
 * play goes to the platform decoder (the track selector gives a track to the
 * first renderer among those with the best support) and FFmpeg only takes
 * what the headset has no decoder for: AC-3, E-AC-3, DTS, TrueHD and the like.
 * Both write to one {@link AudioSink}, so either drives the same audio clock
 * video is released against, and both go through {@link StereoDownmixAudioProcessor}.
 *
 * <p>Where libffmpegJNI is a stub (every ABI but arm64-v8a) the FFmpeg
 * renderer reports every format unsupported and playback is as before.
 */
@OptIn(markerClass = UnstableApi.class)
public class LocalRenderersFactory extends DefaultRenderersFactory {

    private final AtomicHeadYaw headYaw = new AtomicHeadYaw();
    private volatile HeadYaw headYawSupplier = headYaw;
    private volatile boolean binauralEnabled = true;
    private volatile BinauralAudioProcessor binauralProcessor;

    public LocalRenderersFactory(Context context) {
        super(context);
    }

    public void setHeadYawRadians(float radians) {
        headYaw.setHeadYawRadians(radians);
    }

    public void setHeadYawSupplier(HeadYaw supplier) {
        this.headYawSupplier = supplier != null ? supplier : headYaw;
    }

    public HeadYaw getHeadYaw() {
        return () -> headYawSupplier.headYawRadians();
    }

    public void setBinauralEnabled(boolean enabled) {
        this.binauralEnabled = enabled;
        BinauralAudioProcessor p = this.binauralProcessor;
        if (p != null) {
            p.setEnabled(enabled);
        }
    }

    @Override
    protected void buildAudioRenderers(
            Context context,
            @ExtensionRendererMode int extensionRendererMode,
            MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback,
            AudioSink audioSink,
            Handler eventHandler,
            AudioRendererEventListener eventListener,
            ArrayList<Renderer> out) {
        // The platform renderer only: extensions are added here, explicitly.
        // Without the decoders that failed in this process (PlatformAudioDecoders)
        super.buildAudioRenderers(context, EXTENSION_RENDERER_MODE_OFF,
                PlatformAudioDecoders.selector(mediaCodecSelector),
                enableDecoderFallback, audioSink, eventHandler, eventListener, out);
        // After it, so it loses every tie. Loading the library waits until a
        // track's support is first asked, on the playback thread.
        out.add(new FfmpegAudioRenderer(eventHandler, eventListener, audioSink));
    }

    @Override
    protected AudioSink buildAudioSink(
            Context context, boolean enableFloatOutput, boolean enableAudioOutputPlaybackParams) {
        BinauralAudioProcessor binaural = BinauralAudioProcessor.forContext(
                context, getHeadYaw(), binauralEnabled);
        this.binauralProcessor = binaural;
        return new ChannelLimitAudioSink(new DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                .setAudioProcessors(new AudioProcessor[] {
                        binaural,
                        new StereoDownmixAudioProcessor()
                })
                .build());
    }
}
