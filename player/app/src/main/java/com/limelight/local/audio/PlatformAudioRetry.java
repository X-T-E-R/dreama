package com.limelight.local.audio;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;

/**
 * One player's side of {@link PlatformAudioDecoders#retry}: whether an error
 * goes to FFmpeg instead of the user, and the quiet while the item prepares
 * again.
 *
 * <p>The retry prepares the item again at the same place, and the player
 * passes through buffering on its way back to ready. That is not the network
 * stalling, so it shows no 「缓冲中」: {@link #isQuiet} holds from the retry
 * until the player is ready or has ended, or the next error is shown. Not
 * until it is idle: the error that started the retry is itself reported as
 * the player going idle, after the error.
 *
 * <p>Called on the player's application thread.
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlatformAudioRetry {

    private final PlatformAudioDecoders.Decodes ffmpeg;
    private boolean preparingAgain;

    /** @param ffmpeg whether FFmpeg decodes a type (FfmpegLibrary::supportsFormat) */
    public PlatformAudioRetry(PlatformAudioDecoders.Decodes ffmpeg) {
        this.ffmpeg = ffmpeg;
    }

    /** An item is about to be played; see {@link PlatformAudioDecoders#startItem}. */
    public void startItem(@Nullable String key) {
        preparingAgain = false;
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
        return format;
    }

    /** Whether buffering now is the retry preparing the item again, which says nothing. */
    public boolean isQuiet() {
        return preparingAgain;
    }

    /** The player's {@code onPlaybackStateChanged}. */
    public void onPlaybackStateChanged(@Player.State int state) {
        if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
            preparingAgain = false;
        }
    }
}
