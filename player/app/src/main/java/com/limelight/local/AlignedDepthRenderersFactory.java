package com.limelight.local;

import android.content.Context;
import android.os.Handler;

import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;
import androidx.media3.exoplayer.video.VideoRendererEventListener;

import com.limelight.binding.video.XrRenderer;
import com.limelight.local.audio.LocalRenderersFactory;

import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * Custom ExoPlayer {@link DefaultRenderersFactory} for local / WebDAV / DLNA / plugin VOD
 * playback that advances video buffer release by the exact wall-clock delay held in
 * {@link XrRenderer}'s frame-aligned depth ring.
 *
 * <p>Because ExoPlayer's audio sink, subtitle cues, and danmaku clock remain driven by the
 * unshifted master audio clock {@code P_audio}, releasing video frames {@code +leadMediaUs}
 * early into {@code SurfaceTexture} and holding them in the GL ring for {@code appliedDelayNs}
 * while depth runs yields 0 ms A/V offset, frame-exact depth warping, and automatic
 * subtitle/danmaku sync across seek, pause/resume, playback speed changes, track switches,
 * and end-of-stream.
 *
 * <p>Audio renderers and sink come from {@link LocalRenderersFactory}, the same as
 * without alignment.
 */
@OptIn(markerClass = UnstableApi.class)
public class AlignedDepthRenderersFactory extends LocalRenderersFactory {

    /**
     * Pure, Android-free A/V clock bookkeeping helpers shared by the video renderer and
     * JVM unit tests.
     */
    public static final class DepthAlignClockMath {
        public static final long MAX_APPLIED_DELAY_NS = 120_000_000L;
        public static final long MAX_RELEASE_LEAD_CLAMP_NS = 60_000_000L;
        public static final long MAX_BT_AUDIO_LAG_MS = 500L;

        private DepthAlignClockMath() {
        }

        /**
         * Returns whether a playback source is eligible for per-frame delayed alignment.
         * PC streaming and AirPlay mirroring never use {@link AlignedDepthRenderersFactory};
         * live HLS/DASH streams are excluded as well.
         */
        public static boolean isSourceEligible(boolean isLocalVodPlayer, boolean isLiveStream) {
            return isLocalVodPlayer && !isLiveStream;
        }

        /**
         * Computes the media-time lead (in microseconds) to add to {@code positionUs} when
         * scheduling video buffer release so that after holding each frame for
         * {@code appliedDelayNs} wall-clock nanoseconds in the GL ring, presentation lands
         * at exact audio time {@code P_audio == PTS}.
         */
        public static long computeLeadMediaUs(long appliedDelayNs, float playbackSpeed,
                                              boolean playing, boolean isLive,
                                              boolean eligible) {
            if (!eligible || isLive || !playing || appliedDelayNs <= 0L) {
                return 0L;
            }
            long clampedDelayNs = Math.min(appliedDelayNs, MAX_APPLIED_DELAY_NS);
            float spd = (Float.isFinite(playbackSpeed)
                    && playbackSpeed >= 0.25f && playbackSpeed <= 4.0f)
                    ? playbackSpeed : 1.0f;
            return Math.round((clampedDelayNs / 1000.0) * (double) spd);
        }

        /**
         * Applies the media-time lead to {@code positionUs}, leaving decode-only pre-seek
         * frames untouched so MediaCodec seek accuracy is preserved.
         */
        public static long shiftedPositionUs(long audioPositionUs, long appliedDelayNs,
                                             float playbackSpeed, boolean playing,
                                             boolean isLive, boolean eligible,
                                             boolean isDecodeOnlyBuffer) {
            return shiftedPositionUsWithAudioLag(
                    audioPositionUs, appliedDelayNs, 0L, playbackSpeed, playing,
                    isLive, eligible, isDecodeOnlyBuffer);
        }

        public static long computeEffectiveVideoLeadUs(long appliedDelayNs, long btAudioLagMs,
                                                       float playbackSpeed, boolean playing,
                                                       boolean isLive, boolean depthAlignEligible) {
            long depthLeadUs = computeLeadMediaUs(
                    appliedDelayNs, playbackSpeed, playing, isLive, depthAlignEligible);
            if (!playing || btAudioLagMs == 0L) {
                return depthLeadUs;
            }
            long clampedLagMs = Math.max(-MAX_BT_AUDIO_LAG_MS, Math.min(MAX_BT_AUDIO_LAG_MS, btAudioLagMs));
            float spd = (Float.isFinite(playbackSpeed)
                    && playbackSpeed >= 0.25f && playbackSpeed <= 4.0f)
                    ? playbackSpeed : 1.0f;
            long btLagMediaUs = Math.round((clampedLagMs * 1000.0) * (double) spd);
            return depthLeadUs - btLagMediaUs;
        }

        public static long shiftedPositionUsWithAudioLag(long audioPositionUs, long appliedDelayNs,
                                                         long btAudioLagMs, float playbackSpeed,
                                                         boolean playing, boolean isLive,
                                                         boolean depthAlignEligible,
                                                         boolean isDecodeOnlyBuffer) {
            if (isDecodeOnlyBuffer) {
                return audioPositionUs;
            }
            return audioPositionUs + computeEffectiveVideoLeadUs(
                    appliedDelayNs, btAudioLagMs, playbackSpeed, playing, isLive, depthAlignEligible);
        }

        /**
         * Returns whether ExoPlayer should install {@link AlignedDepthRenderersFactory} at
         * launch rather than keeping stock renderers: returns {@code false} for live-only
         * URI schemes or when alignment is disabled (unless forced on by the debug override).
         */
        public static boolean isEligibleAtLaunch(@Nullable String uriScheme,
                                                 boolean vrDepthAlignedPref,
                                                 int debugAlignedOverride) {
            if (uriScheme != null) {
                String s = uriScheme.toLowerCase(java.util.Locale.ROOT);
                if ("rtsp".equals(s) || "rtsps".equals(s) || "rtmp".equals(s)
                        || "rtmps".equals(s) || "rtp".equals(s) || "udp".equals(s)
                        || "mms".equals(s) || "srt".equals(s)) {
                    return false;
                }
            }
            if (debugAlignedOverride == 0) {
                return false;
            }
            if (debugAlignedOverride == 1) {
                return true;
            }
            return vrDepthAlignedPref;
        }

        /**
         * Computes the monotonic wall-clock presentation deadline for a frame ingested into
         * the ring, anchoring on ExoPlayer's scheduled {@code releaseTimeNs} (clamped safely)
         * to cancel SurfaceTexture early-queue jitter.
         */
        public static long computeTargetPresentWallNs(long nowMonoNs, long releaseTimeNs,
                                                      long appliedDelayNs) {
            long anchorNs = (releaseTimeNs > nowMonoNs
                    && (releaseTimeNs - nowMonoNs) <= MAX_RELEASE_LEAD_CLAMP_NS)
                    ? releaseTimeNs : nowMonoNs;
            long clampedDelayNs = Math.max(0L, Math.min(MAX_APPLIED_DELAY_NS, appliedDelayNs));
            return anchorNs + clampedDelayNs;
        }
    }

    /**
     * Zero-allocation timestamp matcher pairing ExoPlayer's
     * {@code VideoFrameMetadataListener(presentationTimeUs, releaseTimeNs)} records to the
     * frame actually latched by {@code SurfaceTexture.updateTexImage()} via
     * {@code surfaceTexture.getTimestamp()}. Handles coalesced/dropped SurfaceTexture frames
     * cleanly without count drift.
     */
    public static final class FrameMetadataMatcher {
        private static final int CAP = 16;
        private static final long MATCH_TOLERANCE_NS = 2_000_000L;

        private final long[] ptsUs = new long[CAP];
        private final long[] releaseNs = new long[CAP];
        private int head;
        private int count;

        public synchronized void record(long presentationTimeUs, long releaseTimeNs) {
            if (count == CAP) {
                head = (head + 1) % CAP;
                count--;
            }
            int tail = (head + count) % CAP;
            ptsUs[tail] = presentationTimeUs;
            releaseNs[tail] = releaseTimeNs;
            count++;
        }

        public synchronized void clear() {
            head = 0;
            count = 0;
        }

        /**
         * Matches {@code surfaceTexTimestampNs} against recorded ExoPlayer frames and writes
         * {@code [ptsUs, releaseTimeNs]} into {@code outPtsAndRelease}. Returns {@code true}
         * on a timestamp match; falls back to the newest recorded frame if unmatched and
         * discards stale older entries so coalesced frames never cause drift.
         */
        public synchronized boolean match(long surfaceTexTimestampNs, long[] outPtsAndRelease) {
            if (count == 0) {
                outPtsAndRelease[0] = 0L;
                outPtsAndRelease[1] = 0L;
                return false;
            }
            int bestOffset = -1;
            if (surfaceTexTimestampNs > 0L) {
                long bestDiff = Long.MAX_VALUE;
                // Pass 1: Media3 passes releaseTimeNs to codec.releaseOutputBuffer(index, releaseTimeNs),
                // so SurfaceTexture.getTimestamp() equals releaseTimeNs on standard Android codecs.
                for (int i = 0; i < count; i++) {
                    int idx = (head + i) % CAP;
                    long diff = Math.abs(releaseNs[idx] - surfaceTexTimestampNs);
                    if (diff <= MATCH_TOLERANCE_NS && diff <= bestDiff) {
                        bestDiff = diff;
                        bestOffset = i;
                    }
                }
                // Pass 2: fallback for codecs that stamp presentationTimeUs * 1000 instead of releaseTimeNs.
                if (bestOffset < 0) {
                    bestDiff = Long.MAX_VALUE;
                    for (int i = 0; i < count; i++) {
                        int idx = (head + i) % CAP;
                        long diff = Math.abs(ptsUs[idx] * 1000L - surfaceTexTimestampNs);
                        if (diff <= MATCH_TOLERANCE_NS && diff <= bestDiff) {
                            bestDiff = diff;
                            bestOffset = i;
                        }
                    }
                }
            }
            if (bestOffset >= 0) {
                int idx = (head + bestOffset) % CAP;
                outPtsAndRelease[0] = ptsUs[idx];
                outPtsAndRelease[1] = releaseNs[idx];
                int drop = bestOffset + 1;
                head = (head + drop) % CAP;
                count -= drop;
                return true;
            }
            // No timestamp match (e.g. timestamp 0 or distinct clock domain): adopt the newest
            // metadata and drop stale older entries rather than lagging behind by count.
            int newestIdx = (head + count - 1) % CAP;
            outPtsAndRelease[0] = ptsUs[newestIdx];
            outPtsAndRelease[1] = releaseNs[newestIdx];
            head = (head + count) % CAP;
            count = 0;
            return false;
        }
    }

    /** Convenience wrapper for {@link DepthAlignClockMath#isEligibleAtLaunch}. */
    public static boolean isEligibleAtLaunch(@Nullable String uriScheme,
                                             boolean vrDepthAlignedPref,
                                             int debugAlignedOverride) {
        return DepthAlignClockMath.isEligibleAtLaunch(
                uriScheme, vrDepthAlignedPref, debugAlignedOverride);
    }

    private volatile XrRenderer attachedRenderer;
    private volatile boolean playing;
    private volatile float playbackSpeed = 1.0f;
    private volatile boolean isLive;
    private volatile float contentFps = 30.0f;
    private volatile boolean depthAlignEnabled = true;
    private volatile long bluetoothAudioLagMs = 0L;

    public AlignedDepthRenderersFactory(Context context) {
        super(context);
    }

    public void setDepthAlignEnabled(boolean enabled) {
        this.depthAlignEnabled = enabled;
    }

    public void setBluetoothAudioLagMs(long lagMs) {
        this.bluetoothAudioLagMs = Math.max(
                -DepthAlignClockMath.MAX_BT_AUDIO_LAG_MS,
                Math.min(DepthAlignClockMath.MAX_BT_AUDIO_LAG_MS, lagMs));
    }

    public long getBluetoothAudioLagMs() {
        return this.bluetoothAudioLagMs;
    }

    /** Attaches (or detaches when {@code null}) the active OpenXR renderer for this session. */
    public void attachRenderer(@Nullable XrRenderer renderer) {
        this.attachedRenderer = renderer;
        setHeadYawSupplier(renderer != null ? renderer::getHeadYaw : null);
        pushPlaybackState();
    }

    /** Updates whether the current media item is a live stream (disables delayed alignment). */
    public void setLiveStream(boolean live) {
        boolean changed = (this.isLive != live);
        this.isLive = live;
        if (changed) {
            pushPlaybackState();
            if (live) {
                notifyDiscontinuity();
            }
        }
    }

    /** Updates detected content frame rate when known from tracks or metadata. */
    public void setContentFps(float fps) {
        if (Float.isFinite(fps) && fps >= 5.0f && fps <= 240.0f
                && Math.abs(fps - this.contentFps) > 0.05f) {
            this.contentFps = fps;
            pushPlaybackState();
        }
    }

    /** Flushes any buffered frames in the alignment ring (new video / explicit discontinuity). */
    public void notifyDiscontinuity() {
        XrRenderer r = attachedRenderer;
        if (r != null) {
            r.resetDepthAlignment();
        }
    }

    private void pushPlaybackState() {
        XrRenderer r = attachedRenderer;
        if (r != null) {
            r.setDepthAlignedPlayback(playing, playbackSpeed, isLive, contentFps);
        }
    }

    @Override
    protected void buildVideoRenderers(
            Context context,
            int extensionRendererMode,
            MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback,
            Handler eventHandler,
            VideoRendererEventListener eventListener,
            long allowedVideoJoiningTimeMs,
            ArrayList<Renderer> out) {
        MediaCodecVideoRenderer.Builder builder = new MediaCodecVideoRenderer.Builder(context)
                .setCodecAdapterFactory(getCodecAdapterFactory())
                .setMediaCodecSelector(mediaCodecSelector)
                .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                .setEnableDecoderFallback(enableDecoderFallback)
                .setEventHandler(eventHandler)
                .setEventListener(eventListener)
                .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY);
        out.add(new LeadTimeMediaCodecVideoRenderer(builder));
    }

    private final class LeadTimeMediaCodecVideoRenderer extends MediaCodecVideoRenderer {
        LeadTimeMediaCodecVideoRenderer(Builder builder) {
            super(builder);
        }

        @Override
        protected boolean processOutputBuffer(
                long positionUs,
                long elapsedRealtimeUs,
                @Nullable MediaCodecAdapter codec,
                @Nullable ByteBuffer buffer,
                int bufferIndex,
                int bufferFlags,
                int sampleCount,
                long bufferPresentationTimeUs,
                boolean isDecodeOnlyBuffer,
                boolean isLastBuffer,
                Format format) throws ExoPlaybackException {
            XrRenderer r = attachedRenderer;
            boolean alignOn = depthAlignEnabled && r != null;
            long appliedDelayNs = alignOn ? r.getAppliedDepthDelayNs() : 0L;
            long shiftedPosUs = DepthAlignClockMath.shiftedPositionUsWithAudioLag(
                    positionUs, appliedDelayNs, bluetoothAudioLagMs, playbackSpeed, playing,
                    isLive, alignOn, isDecodeOnlyBuffer);
            return super.processOutputBuffer(
                    shiftedPosUs,
                    elapsedRealtimeUs,
                    codec,
                    buffer,
                    bufferIndex,
                    bufferFlags,
                    sampleCount,
                    bufferPresentationTimeUs,
                    isDecodeOnlyBuffer,
                    isLastBuffer,
                    format);
        }

        @Override
        protected void onPositionReset(long positionUs, boolean joining,
                                       boolean sampleStreamIsResetToKeyFrame)
                throws ExoPlaybackException {
            super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame);
            notifyDiscontinuity();
        }

        @Override
        protected void onStreamChanged(Format[] formats, long startPositionUs, long offsetUs,
                                       MediaSource.MediaPeriodId mediaPeriodId)
                throws ExoPlaybackException {
            super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId);
            if (formats != null && formats.length > 0 && formats[0] != null) {
                setContentFps(formats[0].frameRate);
            }
            notifyDiscontinuity();
        }

        @Override
        protected void onStarted() {
            super.onStarted();
            playing = true;
            pushPlaybackState();
        }

        @Override
        protected void onStopped() {
            super.onStopped();
            playing = false;
            pushPlaybackState();
        }

        @Override
        protected void onDisabled() {
            super.onDisabled();
            playing = false;
            notifyDiscontinuity();
            pushPlaybackState();
        }

        @Override
        public void setPlaybackSpeed(float currentPlaybackSpeed, float targetPlaybackSpeed)
                throws ExoPlaybackException {
            super.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed);
            if (Float.isFinite(currentPlaybackSpeed) && currentPlaybackSpeed > 0.0f) {
                playbackSpeed = currentPlaybackSpeed;
                pushPlaybackState();
            }
        }
    }
}
