package com.limelight.local.audio;

import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;

import java.util.function.LongSupplier;

/**
 * One player's side of {@link PlatformAudioDecoders#retry}: whether an error
 * goes to FFmpeg instead of the user, and the quiet while the item prepares
 * again.
 *
 * <p>The retry prepares the item again at the same place, and the player
 * passes through buffering on its way back to ready. That is not the network
 * stalling, so it shows no 「缓冲中」: {@link #isQuiet} holds from the retry
 * until the player is ready or has ended, or the next error is shown, and for
 * {@value #QUIET_MS} ms at most: a retry still buffering after that is
 * stalling after all ({@link #quietRanOut}). Not until it is idle: the error
 * that started the retry is itself reported as the player going idle, after
 * the error.
 *
 * <p>Called on the player's application thread.
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlatformAudioRetry {

    /** The longest the retry's buffering says nothing. */
    static final long QUIET_MS = 2_000;

    private final PlatformAudioDecoders.Decodes ffmpeg;
    private final LongSupplier elapsedRealtimeMs;
    private boolean preparingAgain;
    private long retriedAtMs;
    private boolean buffering;

    /** @param ffmpeg whether FFmpeg decodes a type (FfmpegLibrary::supportsFormat) */
    public PlatformAudioRetry(PlatformAudioDecoders.Decodes ffmpeg) {
        this(ffmpeg, SystemClock::elapsedRealtime);
    }

    PlatformAudioRetry(PlatformAudioDecoders.Decodes ffmpeg, LongSupplier elapsedRealtimeMs) {
        this.ffmpeg = ffmpeg;
        this.elapsedRealtimeMs = elapsedRealtimeMs;
    }

    /** An item is about to be played; see {@link PlatformAudioDecoders#startItem}. */
    public void startItem(@Nullable String key) {
        preparingAgain = false;
        buffering = false;
        PlatformAudioDecoders.startItem(key);
    }

    /**
     * The format whose track to prepare again for FFmpeg, now that the
     * platform's decoders for it are out; null to show the error.
     */
    @Nullable
    public Format onPlayerError(PlaybackException error) {
        Format format = PlatformAudioDecoders.retry(error, ffmpeg);
        preparingAgain = format != null;
        retriedAtMs = elapsedRealtimeMs.getAsLong();
        return format;
    }

    /** Whether buffering now is the retry preparing the item again, which says nothing. */
    public boolean isQuiet() {
        return preparingAgain && elapsedRealtimeMs.getAsLong() - retriedAtMs < QUIET_MS;
    }

    /**
     * Whether the quiet has run out with the player still buffering, so that
     * buffering is to be shown now; true once. For the player to poll: a
     * stall that began quiet changes no state when the quiet runs out.
     */
    public boolean quietRanOut() {
        if (!preparingAgain || isQuiet()) {
            return false;
        }
        preparingAgain = false;
        return buffering;
    }

    /** The player's {@code onPlaybackStateChanged}. */
    public void onPlaybackStateChanged(@Player.State int state) {
        buffering = state == Player.STATE_BUFFERING;
        if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
            preparingAgain = false;
        }
    }
}
