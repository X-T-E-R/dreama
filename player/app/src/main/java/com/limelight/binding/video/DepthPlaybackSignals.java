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
    }

    /** Ungated playback-state sink implemented by {@link XrRenderer}. */
    public interface Sink {
        void setDepthPlaybackPaused(boolean paused);

        void notifyDepthSeek();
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
}
