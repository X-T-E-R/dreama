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
 */
@OptIn(markerClass = UnstableApi.class)
public class AlignedDepthRenderersFactory extends DefaultRenderersFactory {

    /**
     * Pure, Android-free A/V clock bookkeeping helpers shared by the video renderer and
     * JVM unit tests.
     */
    public static final class DepthAlignClockMath {
        public static final long MAX_APPLIED_DELAY_NS = 120_000_000L;
        public static final long MAX_RELEASE_LEAD_CLAMP_NS = 60_000_000L;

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
            if (isDecodeOnlyBuffer) {
                return audioPositionUs;
            }
            return audioPositionUs + computeLeadMediaUs(
                    appliedDelayNs, playbackSpeed, playing, isLive, eligible);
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

    private volatile XrRenderer attachedRenderer;
    private volatile boolean playing;
    private volatile float playbackSpeed = 1.0f;
    private volatile boolean isLive;
    private volatile float contentFps = 30.0f;

    public AlignedDepthRenderersFactory(Context context) {
        super(context);
    }

    /** Attaches (or detaches when {@code null}) the active OpenXR renderer for this session. */
    public void attachRenderer(@Nullable XrRenderer renderer) {
        this.attachedRenderer = renderer;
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
            long appliedDelayNs = (r != null) ? r.getAppliedDepthDelayNs() : 0L;
            long shiftedPosUs = DepthAlignClockMath.shiftedPositionUs(
                    positionUs, appliedDelayNs, playbackSpeed, playing, isLive,
                    r != null, isDecodeOnlyBuffer);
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
