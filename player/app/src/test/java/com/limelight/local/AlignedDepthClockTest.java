package com.limelight.local;

import com.limelight.local.AlignedDepthRenderersFactory.DepthAlignClockMath;

import org.junit.Test;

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
}
