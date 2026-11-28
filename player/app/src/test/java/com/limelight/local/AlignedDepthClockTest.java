package com.limelight.local;

import com.limelight.binding.video.DepthPlaybackSignals;
import com.limelight.local.AlignedDepthRenderersFactory.DepthAlignClockMath;
import com.limelight.local.AlignedDepthRenderersFactory.FrameMetadataMatcher;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for per-frame depth alignment A/V clock offset bookkeeping across
 * playback speed changes, pause/resume, seeks (decode-only frames), live streams,
 * and ineligible sources (PC streaming / AirPlay).
 */
public class AlignedDepthClockTest {

    @Test
    public void sourceEligibilityRejectsLiveAndNonLocalSources() {
        assertTrue(DepthAlignClockMath.isSourceEligible(true, false));
        assertFalse("Live streams must disable delayed alignment",
                DepthAlignClockMath.isSourceEligible(true, true));
        assertFalse("PC streaming and AirPlay must stay ineligible",
                DepthAlignClockMath.isSourceEligible(false, false));
        assertFalse(DepthAlignClockMath.isSourceEligible(false, true));
    }

    @Test
    public void depthPlaybackPauseAndSeekReachNativeStateWhenAlignedIsOnOrOff() {
        final List<Boolean> pausedEvents = new ArrayList<>();
        final AtomicInteger seekCount = new AtomicInteger();
        final AtomicInteger alignedPlaybackCount = new AtomicInteger();
        final AtomicInteger alignedResetCount = new AtomicInteger();

        DepthPlaybackSignals.NativeCallbacks cb = new DepthPlaybackSignals.NativeCallbacks() {
            @Override
            public void setDepthAlignedPlayback(long ctx, boolean playing, float speed,
                                                boolean isLive, float contentFps) {
                alignedPlaybackCount.incrementAndGet();
            }

            @Override
            public void resetDepthAlignment(long ctx) {
                alignedResetCount.incrementAndGet();
            }

            @Override
            public void setDepthPlaybackPaused(long ctx, boolean paused) {
                pausedEvents.add(paused);
            }

            @Override
            public void notifyDepthSeek(long ctx) {
                seekCount.incrementAndGet();
            }

            @Override
            public void setSourceVideoSize(long ctx, int width, int height) {
            }
        };

        final long liveCtx = 42L;

        // Aligned depth OFF (depthAlignedEligible = false): aligned calls stay gated,
        // while dedicated ungated pause/seek calls ALWAYS reach native logo state.
        DepthPlaybackSignals.forwardAlignedPlayback(false, liveCtx, false, 1.0f, false, 30f, cb);
        DepthPlaybackSignals.forwardResetAlignment(false, liveCtx, cb);
        assertEquals(0, alignedPlaybackCount.get());
        assertEquals(0, alignedResetCount.get());

        DepthPlaybackSignals.Sink rendererAlignedOff = new DepthPlaybackSignals.Sink() {
            @Override
            public void setDepthPlaybackPaused(boolean paused) {
                DepthPlaybackSignals.forwardPlaybackPaused(liveCtx, paused, cb);
            }

            @Override
            public void notifyDepthSeek() {
                DepthPlaybackSignals.forwardDepthSeek(liveCtx, cb);
            }

            @Override
            public void setSourceVideoSize(int width, int height) {
                DepthPlaybackSignals.forwardSourceVideoSize(liveCtx, width, height, cb);
            }
        };
        DepthPlaybackSignals.dispatchPlayingChanged(rendererAlignedOff, false);
        DepthPlaybackSignals.dispatchPlayingChanged(rendererAlignedOff, true);
        DepthPlaybackSignals.dispatchDiscontinuity(rendererAlignedOff, false);
        DepthPlaybackSignals.dispatchDiscontinuity(rendererAlignedOff, true);
        assertEquals(2, pausedEvents.size());
        assertTrue(pausedEvents.get(0));
        assertFalse(pausedEvents.get(1));
        assertEquals(1, seekCount.get());

        // Aligned depth ON (depthAlignedEligible = true): aligned AND ungated calls both deliver.
        DepthPlaybackSignals.forwardAlignedPlayback(true, liveCtx, true, 1.0f, false, 30f, cb);
        DepthPlaybackSignals.forwardResetAlignment(true, liveCtx, cb);
        DepthPlaybackSignals.forwardPlaybackPaused(liveCtx, true, cb);
        DepthPlaybackSignals.forwardDepthSeek(liveCtx, cb);
        assertEquals(1, alignedPlaybackCount.get());
        assertEquals(1, alignedResetCount.get());
        assertEquals(3, pausedEvents.size());
        assertTrue(pausedEvents.get(2));
        assertEquals(2, seekCount.get());

        // Null/torn-down native context (0) safely drops all calls.
        DepthPlaybackSignals.forwardPlaybackPaused(0L, false, cb);
        DepthPlaybackSignals.forwardDepthSeek(0L, cb);
        DepthPlaybackSignals.dispatchPlayingChanged(null, false);
        DepthPlaybackSignals.dispatchDiscontinuity(null, true);
        assertEquals(3, pausedEvents.size());
        assertEquals(2, seekCount.get());
    }

    @Test
    public void sourceVideoSizePlumbingTracksAdaptiveAndDecoderFormatChanges() {
        final List<String> sizes = new ArrayList<>();
        DepthPlaybackSignals.NativeCallbacks cb = new DepthPlaybackSignals.NativeCallbacks() {
            @Override
            public void setDepthAlignedPlayback(long ctx, boolean playing, float speed,
                                                boolean isLive, float contentFps) {
            }

            @Override
            public void resetDepthAlignment(long ctx) {
            }

            @Override
            public void setDepthPlaybackPaused(long ctx, boolean paused) {
            }

            @Override
            public void notifyDepthSeek(long ctx) {
            }

            @Override
            public void setSourceVideoSize(long ctx, int width, int height) {
                sizes.add(ctx + ":" + width + "x" + height);
            }
        };
        DepthPlaybackSignals.Sink sink = new DepthPlaybackSignals.Sink() {
            @Override
            public void setDepthPlaybackPaused(boolean paused) {
            }

            @Override
            public void notifyDepthSeek() {
            }

            @Override
            public void setSourceVideoSize(int width, int height) {
                DepthPlaybackSignals.forwardSourceVideoSize(99L, width, height, cb);
            }
        };

        // Adaptive HLS/DASH variant switches forward live decoded sizes; invalid/null ignored
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, 1920, 1080);
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, 1280, 720);
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, 3840, 2160);
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, 0, 1080);
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, 1920, -1);
        DepthPlaybackSignals.dispatchVideoSizeChanged(null, 1280, 720);
        DepthPlaybackSignals.forwardSourceVideoSize(0L, 1280, 720, cb);
        assertEquals(3, sizes.size());
        assertEquals("99:1920x1080", sizes.get(0));
        assertEquals("99:1280x720", sizes.get(1));
        assertEquals("99:3840x2160", sizes.get(2));

        // PC streaming MediaCodec output format: crop rect strips macroblock padding (1088 -> 1080)
        int[] cropped = DepthPlaybackSignals.resolveDecoderDimensions(
                true, 0, 1919, 0, 1079, 1920, 1088);
        assertEquals(1920, cropped[0]);
        assertEquals(1080, cropped[1]);

        // Without crop keys, falls back to KEY_WIDTH x KEY_HEIGHT
        int[] uncropped = DepthPlaybackSignals.resolveDecoderDimensions(
                false, 0, 0, 0, 0, 2560, 1440);
        assertEquals(2560, uncropped[0]);
        assertEquals(1440, uncropped[1]);

        // Invalid dimensions return 0x0 and are dropped by dispatchVideoSizeChanged
        int[] invalid = DepthPlaybackSignals.resolveDecoderDimensions(
                false, 0, 0, 0, 0, 0, 0);
        assertEquals(0, invalid[0]);
        assertEquals(0, invalid[1]);
        DepthPlaybackSignals.dispatchVideoSizeChanged(sink, invalid[0], invalid[1]);
        assertEquals(3, sizes.size());
    }

    @Test
    public void leadMediaUsTracksAppliedDelayAndPlaybackSpeed() {
        long delay100ms = 100_000_000L;
        assertEquals(100_000L, DepthAlignClockMath.computeLeadMediaUs(delay100ms, 1.0f, true, false, true));
        assertEquals(50_000L, DepthAlignClockMath.computeLeadMediaUs(delay100ms, 0.5f, true, false, true));
        assertEquals(150_000L, DepthAlignClockMath.computeLeadMediaUs(delay100ms, 1.5f, true, false, true));
        assertEquals(200_000L, DepthAlignClockMath.computeLeadMediaUs(delay100ms, 2.0f, true, false, true));

        // 24 fps 2-frame delay (~83.333 ms)
        long delay24 = 83_333_333L;
        assertEquals(83_333L, DepthAlignClockMath.computeLeadMediaUs(delay24, 1.0f, true, false, true));
    }

    @Test
    public void leadMediaUsDropsToZeroOnPauseLiveIneligibleOrDegraded() {
        long delay = 100_000_000L;
        assertEquals("Paused playback must hold 0 lead",
                0L, DepthAlignClockMath.computeLeadMediaUs(delay, 1.0f, false, false, true));
        assertEquals("Live stream must hold 0 lead",
                0L, DepthAlignClockMath.computeLeadMediaUs(delay, 1.0f, true, true, true));
        assertEquals("Ineligible source (PC / AirPlay) must hold 0 lead",
                0L, DepthAlignClockMath.computeLeadMediaUs(delay, 1.0f, true, false, false));
        assertEquals("Degraded (appliedDelayNs == 0) must hold 0 lead",
                0L, DepthAlignClockMath.computeLeadMediaUs(0L, 1.0f, true, false, true));
        assertEquals("Negative delay clamps to 0",
                0L, DepthAlignClockMath.computeLeadMediaUs(-5_000_000L, 1.0f, true, false, true));
    }

    @Test
    public void leadMediaUsClampsDelayAt120MsCeiling() {
        long over = 500_000_000L;
        assertEquals(120_000L, DepthAlignClockMath.computeLeadMediaUs(over, 1.0f, true, false, true));
        assertEquals(240_000L, DepthAlignClockMath.computeLeadMediaUs(over, 2.0f, true, false, true));
    }

    @Test
    public void decodeOnlyPreSeekFramesNeverShiftClock() {
        long audioPos = 42_000_000L;
        long delay = 100_000_000L;
        assertEquals(42_100_000L, DepthAlignClockMath.shiftedPositionUs(
                audioPos, delay, 1.0f, true, false, true, false));
        assertEquals("Decode-only seek frames keep raw audio position",
                audioPos, DepthAlignClockMath.shiftedPositionUs(
                        audioPos, delay, 1.0f, true, false, true, true));
    }

    @Test
    public void targetPresentWallNsCancelsEarlyQueueJitterAndMaintainsZeroAvError() {
        // Audio at t=10.000s (now=1000ms), speed=1.0, appliedDelay=100ms, frame PTS=10.130s:
        // ExoPlayer releases 30ms early with releaseTimeNs=1030ms; ring adds 100ms -> 1130ms,
        // matching audio reaching 10.130s with 0 ms error.
        long now = 1_000_000_000L;
        long releaseTime = 1_030_000_000L;
        long delay = 100_000_000L;
        assertEquals(1_130_000_000L,
                DepthAlignClockMath.computeTargetPresentWallNs(now, releaseTime, delay));

        // Immediate release (releaseTime <= now) anchors on now
        assertEquals(1_100_000_000L,
                DepthAlignClockMath.computeTargetPresentWallNs(now, now - 5_000_000L, delay));

        // Wildly future bogus releaseTime (> 60 ms ahead) falls back safely to now
        assertEquals(1_100_000_000L,
                DepthAlignClockMath.computeTargetPresentWallNs(now, now + 500_000_000L, delay));
    }

    @Test
    public void launchEligibilityKeepsStockRenderersForIneligibleOrDisabledSources() {
        // Eligible VOD schemes when preference is on
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch("file", true, -1));
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch("content", true, -1));
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch("http", true, -1));
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch("https", true, -1));
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch(null, true, -1)); // plugin source

        // Live-only schemes ALWAYS keep stock renderers, even if debug override=1
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("rtsp", true, 1));
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("rtmp", true, 1));
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("rtp", true, 1));
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("udp", true, 1));

        // Disabled preference keeps stock renderers unless debug override=1
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("file", false, -1));
        assertFalse(DepthAlignClockMath.isEligibleAtLaunch("file", true, 0));
        assertTrue(DepthAlignClockMath.isEligibleAtLaunch("file", false, 1));
    }

    @Test
    public void frameMetadataMatcherPairsBySurfaceTextureTimestampAndSurvivesCoalescedDrops() {
        FrameMetadataMatcher matcher = new FrameMetadataMatcher();
        long[] out = new long[2];

        // Normal 1:1 pairing by exact releaseTimeNs (Media3 codec.releaseOutputBuffer timestamp)
        matcher.record(100_000L, 5_000_000_000L);
        matcher.record(133_333L, 5_033_333_000L);
        assertTrue(matcher.match(5_000_000_000L, out));
        assertEquals(100_000L, out[0]);
        assertEquals(5_000_000_000L, out[1]);

        // Coalesced frames: ExoPlayer emits frames B, C, D while render thread was busy;
        // SurfaceTexture coalesces B & C and latches D -> matcher MUST return D (not B!)
        // and discard stale B & C so no permanent count drift occurs.
        matcher.record(166_667L, 5_066_667_000L);
        matcher.record(200_000L, 5_100_000_000L);
        assertTrue(matcher.match(5_100_000_000L, out));
        assertEquals(200_000L, out[0]);
        assertEquals(5_100_000_000L, out[1]);

        // Subsequent frame E matches cleanly with zero drift
        matcher.record(233_333L, 5_133_333_000L);
        assertTrue(matcher.match(5_133_333_500L, out)); // within 2 ms tolerance
        assertEquals(233_333L, out[0]);
        assertEquals(5_133_333_000L, out[1]);

        // Fallback match against ptsUs * 1000L for codecs that stamp PTS onto SurfaceTexture
        matcher.record(300_000L, 6_000_000_000L);
        assertTrue(matcher.match(300_000_000L, out));
        assertEquals(300_000L, out[0]);
        assertEquals(6_000_000_000L, out[1]);

        // Unmatched timestamp (e.g. 0) adopts newest and flushes stale older entries
        matcher.record(400_000L, 7_000_000_000L);
        matcher.record(433_333L, 7_033_333_000L);
        assertFalse(matcher.match(0L, out));
        assertEquals(433_333L, out[0]);
        assertEquals(7_033_333_000L, out[1]);
    }
}
