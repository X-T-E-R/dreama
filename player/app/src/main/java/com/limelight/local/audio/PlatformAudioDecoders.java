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
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The headset's audio decoders, less those that have failed.
 *
 * <p>The platform's decoder goes first for every format it claims
 * ({@link LocalRenderersFactory}), but some claim formats they cannot play
 * through: a DTS or TrueHD decoder that fails to configure for one profile,
 * or fails on the first frames. When one does and FFmpeg decodes that format,
 * the player takes the platform's decoders for it out of the running and
 * prepares the item again at the same place, so FFmpeg gets the track
 * ({@link #retry}). Once per format and item: a second failure is FFmpeg's,
 * or the platform's again with the format already out, and is shown.
 *
 * <p>A failure can also pass: while the player switches items the old one
 * may still hold the only instance of a codec, and the new one's fails to
 * start. So a format is taken out for the item being played only
 * ({@link #startItem}), and for the rest of the run (this process) only once
 * a second item has failed the same way: the same format, failing to start
 * both times or to decode both times.
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlatformAudioDecoders {

    /** {@code MediaCodecAudioRenderer.getName()}. */
    static final String PLATFORM_RENDERER = "MediaCodecAudioRenderer";

    /** Decides whether FFmpeg decodes a sample MIME type (FfmpegLibrary.supportsFormat on a device). */
    public interface Decodes {
        boolean decodes(String mimeType);
    }

    // Read on the playback thread by the selector, written under the class lock
    private static final Set<String> excludedForRun = ConcurrentHashMap.newKeySet();
    private static final Set<String> excludedForItem = ConcurrentHashMap.newKeySet();
    // Format and failure ("audio/ac3 4001") to the item it first happened on
    private static final Map<String, Long> firstFailures = new HashMap<>();
    @Nullable
    private static String itemKey;
    private static long item;

    private PlatformAudioDecoders() {
    }

    /** The app's selector: the given one, with no decoders for a format taken out. */
    static MediaCodecSelector selector(MediaCodecSelector base) {
        return (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) ->
                mimeType != null && isExcluded(mimeType)
                        ? Collections.emptyList()
                        : base.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
    }

    /**
     * An item is about to be played: what was taken out for the last one is
     * back in, unless it is the same item again (a retry, a quality switch, the
     * activity started again for it).
     *
     * @param key what the item is (its URI, the plugin's item id)
     */
    public static synchronized void startItem(@Nullable String key) {
        if (key != null && key.equals(itemKey)) {
            return;
        }
        itemKey = key;
        item++;
        excludedForItem.clear();
    }

    /**
     * What the player does about this error: the format whose track to prepare
     * again, now that the platform's decoders for it are out (for this item, or
     * for the run when an earlier item failed the same way), or null to show
     * the error. See {@link #formatToRetry}.
     */
    @Nullable
    public static synchronized Format retry(PlaybackException error, Decodes ffmpeg) {
        Format format = formatToRetry(error, ffmpeg);
        if (format == null) {
            return null;
        }
        String failure = format.sampleMimeType + " " + error.errorCode;
        Long first = firstFailures.get(failure);
        if (first == null) {
            firstFailures.put(failure, item);
        }
        exclude(format, first != null && first != item ? excludedForRun : excludedForItem);
        return format;
    }

    /**
     * The format of the track to retry with FFmpeg after this error, or null
     * when it goes to the user: a platform audio decoder failed to start
     * (configure or start) or to decode, the format is not out already, and
     * FFmpeg decodes it.
     */
    @Nullable
    static Format formatToRetry(PlaybackException error, Decodes ffmpeg) {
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
        if (mime == null || isExcluded(mime) || !ffmpeg.decodes(mime)) {
            return null;
        }
        return format;
    }

    /**
     * Takes the platform's decoders for the format out of the running, and
     * those of the type the platform decodes it as (E-AC-3 for E-AC-3 JOC).
     */
    private static void exclude(Format format, Set<String> into) {
        into.add(Objects.requireNonNull(format.sampleMimeType));
        String alternative = MediaCodecUtil.getAlternativeCodecMimeType(format);
        if (alternative != null) {
            into.add(alternative);
        }
    }

    /** Whether the platform's decoders for the type are out, for this item or the run. */
    static boolean isExcluded(String mimeType) {
        return excludedForRun.contains(mimeType) || excludedForItem.contains(mimeType);
    }

    /** Whether they are out for the rest of the run. */
    static boolean isExcludedForRun(String mimeType) {
        return excludedForRun.contains(mimeType);
    }

    /** For tests: every platform decoder back in, every failure forgotten. */
    static synchronized void clear() {
        excludedForRun.clear();
        excludedForItem.clear();
        firstFailures.clear();
        itemKey = null;
        item = 0;
    }
}
