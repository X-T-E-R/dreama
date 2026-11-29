package com.limelight.local.audio;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The headset's audio decoders, less those that have failed in this process.
 *
 * <p>The platform's decoder goes first for every format it claims
 * ({@link LocalRenderersFactory}), but some claim formats they cannot play
 * through: a DTS or TrueHD decoder that fails to configure for one profile,
 * or fails on the first frames. When one does and FFmpeg decodes that format,
 * the player takes the platform's decoders for it out of the running for as
 * long as the process lives and prepares the item again at the same place,
 * so FFmpeg gets the track. Once per format: a second failure is FFmpeg's,
 * or the platform's again with the format already out, and is shown.
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlatformAudioDecoders {

    /** {@code MediaCodecAudioRenderer.getName()}. */
    static final String PLATFORM_RENDERER = "MediaCodecAudioRenderer";

    /** Decides whether FFmpeg decodes a sample MIME type (FfmpegLibrary.supportsFormat on a device). */
    public interface Decodes {
        boolean decodes(String mimeType);
    }

    private static final Set<String> excluded = ConcurrentHashMap.newKeySet();

    private PlatformAudioDecoders() {
    }

    /** The app's selector: the given one, with no decoders for a format taken out. */
    static MediaCodecSelector selector(MediaCodecSelector base) {
        return (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) ->
                mimeType != null && excluded.contains(mimeType)
                        ? Collections.emptyList()
                        : base.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
    }

    /**
     * The format of the track to retry with FFmpeg after this error, or null
     * when it goes to the user: a platform audio decoder failed to start
     * (configure or start) or to decode, the format is not out already, and
     * FFmpeg decodes it.
     */
    @Nullable
    public static Format formatToRetry(PlaybackException error, Decodes ffmpeg) {
        if (!(error instanceof ExoPlaybackException)) {
            return null;
        }
        ExoPlaybackException e = (ExoPlaybackException) error;
        if (e.type != ExoPlaybackException.TYPE_RENDERER || !PLATFORM_RENDERER.equals(e.rendererName)) {
            return null;
        }
        if (e.errorCode != PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                && e.errorCode != PlaybackException.ERROR_CODE_DECODING_FAILED) {
            return null;
        }
        Format format = e.rendererFormat;
        String mime = format != null ? format.sampleMimeType : null;
        if (mime == null || excluded.contains(mime) || !ffmpeg.decodes(mime)) {
            return null;
        }
        return format;
    }

    /**
     * Takes the platform's decoders for the format out of the running, and
     * those of the type the platform decodes it as (E-AC-3 for E-AC-3 JOC).
     * False if they were out already.
     */
    public static boolean exclude(Format format) {
        boolean added = format.sampleMimeType != null && excluded.add(format.sampleMimeType);
        String alternative = MediaCodecUtil.getAlternativeCodecMimeType(format);
        if (alternative != null) {
            excluded.add(alternative);
        }
        return added;
    }

    static boolean isExcluded(String mimeType) {
        return excluded.contains(mimeType);
    }

    /** For tests: every platform decoder back in. */
    static void clear() {
        excluded.clear();
    }
}
