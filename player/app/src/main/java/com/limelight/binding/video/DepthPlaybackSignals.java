package com.limelight.binding.video;

/**
 * Pure-Java routing boundary for depth playback state (pause / seek).
 * <p>
 * Frame-exact depth alignment calls remain gated on {@code depthAlignedEligible},
 * whereas playback pause and seek notifications for depth post-processing
 * (e.g. the static-overlay / logo detector) are ALWAYS forwarded regardless of
 * whether frame-exact alignment is enabled.
 */
public final class DepthPlaybackSignals {

    private DepthPlaybackSignals() {
    }

    /** Native JNI dispatch target implemented by {@link XrRenderer}. */
    public interface NativeCallbacks {
        void setDepthAlignedPlayback(long ctx, boolean playing, float speed,
                                     boolean isLive, float contentFps);

        void resetDepthAlignment(long ctx);

        void setDepthPlaybackPaused(long ctx, boolean paused);

        void notifyDepthSeek(long ctx);

        void setSourceVideoSize(long ctx, int width, int height);
    }

    /** Ungated playback-state sink implemented by {@link XrRenderer}. */
    public interface Sink {
        void setDepthPlaybackPaused(boolean paused);

        void notifyDepthSeek();

        void setSourceVideoSize(int width, int height);
    }

    /** Gated on {@code depthAlignedEligible}: updates alignment ring playback state. */
    public static void forwardAlignedPlayback(boolean depthAlignedEligible, long ctx,
                                              boolean playing, float speed, boolean isLive,
                                              float contentFps, NativeCallbacks cb) {
        if (!depthAlignedEligible || ctx == 0L || cb == null) {
            return;
        }
        cb.setDepthAlignedPlayback(ctx, playing, speed, isLive, contentFps);
    }

    /** Gated on {@code depthAlignedEligible}: flushes buffered frames in alignment ring. */
    public static void forwardResetAlignment(boolean depthAlignedEligible, long ctx,
                                             NativeCallbacks cb) {
        if (!depthAlignedEligible || ctx == 0L || cb == null) {
            return;
        }
        cb.resetDepthAlignment(ctx);
    }

    /** Ungated: always forwards playback pause state to native depth post-processing. */
    public static void forwardPlaybackPaused(long ctx, boolean paused, NativeCallbacks cb) {
        if (ctx == 0L || cb == null) {
            return;
        }
        cb.setDepthPlaybackPaused(ctx, paused);
    }

    /** Ungated: always forwards seek/discontinuity resets to native depth post-processing. */
    public static void forwardDepthSeek(long ctx, NativeCallbacks cb) {
        if (ctx == 0L || cb == null) {
            return;
        }
        cb.notifyDepthSeek(ctx);
    }

    /** Unconditional player-side pause dispatch (never gated on alignment). */
    public static void dispatchPlayingChanged(Sink sink, boolean isPlaying) {
        if (sink != null) {
            sink.setDepthPlaybackPaused(!isPlaying);
        }
    }

    /** Unconditional player-side seek dispatch (never gated on alignment). */
    public static void dispatchDiscontinuity(Sink sink, boolean isSeekOrAutoTransition) {
        if (sink != null && isSeekOrAutoTransition) {
            sink.notifyDepthSeek();
        }
    }

    /** Ungated: forwards live decoded video texture dimensions to the OES warp path. */
    public static void forwardSourceVideoSize(long ctx, int width, int height, NativeCallbacks cb) {
        if (ctx == 0L || width <= 0 || height <= 0 || cb == null) {
            return;
        }
        cb.setSourceVideoSize(ctx, width, height);
    }

    /** Unconditional player/decoder-side video size dispatch (adaptive HLS/DASH & MediaCodec). */
    public static void dispatchVideoSizeChanged(Sink sink, int width, int height) {
        if (sink != null && width > 0 && height > 0) {
            sink.setSourceVideoSize(width, height);
        }
    }

    /**
     * Resolves visible decoded texture dimensions from a MediaCodec output format's
     * crop rectangle (when present, stripping macroblock padding such as 1088 -> 1080)
     * or falls back to {@code KEY_WIDTH}/{@code KEY_HEIGHT}.
     */
    public static int[] resolveDecoderDimensions(boolean hasCrop, int cropLeft, int cropRight,
                                                 int cropTop, int cropBottom,
                                                 int keyWidth, int keyHeight) {
        int w = keyWidth;
        int h = keyHeight;
        if (hasCrop && cropRight >= cropLeft && cropBottom >= cropTop) {
            w = cropRight - cropLeft + 1;
            h = cropBottom - cropTop + 1;
        }
        if (w <= 0 || h <= 0) {
            return new int[]{0, 0};
        }
        return new int[]{w, h};
    }
}
