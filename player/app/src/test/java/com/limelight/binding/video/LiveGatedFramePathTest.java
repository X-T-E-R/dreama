package com.limelight.binding.video;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies B1: LOW_LATENCY executes main's exact non-gated per-frame call sequence (never
 * calling nativeAlignIngestGated or queueGatedDepth), and switching EXACT <-> LOW_LATENCY
 * both ways resets on EXACT and drains/stops ingesting immediately on LOW_LATENCY.
 */
public class LiveGatedFramePathTest {

    private static final class RecordingOps implements LiveGatedFramePath.Ops {
        final List<String> calls = new ArrayList<>();
        boolean ringActive = false;
        boolean needsDepth = true;
        boolean deviceFallback = false;
        boolean depthDue = true;
        long nextSeq = 1L;
        int nextSlot = 0;

        @Override
        public boolean isDepthAlignedActive() {
            calls.add("isDepthAlignedActive");
            return ringActive;
        }

        @Override
        public boolean frameNeedsDepth(long ptsUs) {
            calls.add("frameNeedsDepth:" + ptsUs);
            return needsDepth;
        }

        @Override
        public long alignIngestGated(long ptsUs, boolean wantsDepth) {
            calls.add("alignIngestGated:" + ptsUs + ":" + wantsDepth);
            int slot = nextSlot++ & 7;
            long seq = nextSeq++;
            return (seq << 8) | ((long) (slot & 0x3F) << 1) | (wantsDepth ? 1L : 0L);
        }

        @Override
        public void queueGatedDepth(int slot, long seq, long ptsUs) {
            calls.add("queueGatedDepth:" + slot + ":" + seq + ":" + ptsUs);
        }

        @Override
        public boolean wantsDeviceDepth() {
            calls.add("wantsDeviceDepth");
            return deviceFallback;
        }

        @Override
        public long alignIngestVod(long ptsUs, long releaseNs) {
            calls.add("alignIngestVod:" + ptsUs);
            return -1L;
        }

        @Override
        public void startDepthCaptureForSlot(int slot, long seq) {
            calls.add("startDepthCaptureForSlot:" + slot + ":" + seq);
        }

        @Override
        public void markDepthSkipped(int slot, long seq) {
            calls.add("markDepthSkipped:" + slot + ":" + seq);
        }

        @Override
        public boolean isDepthDue(boolean forceCapture) {
            calls.add("isDepthDue:" + forceCapture);
            return depthDue;
        }

        @Override
        public void startDepthCapture() {
            calls.add("startDepthCapture");
        }

        @Override
        public void onAlignedFrameHandled() {
            calls.add("onAlignedFrameHandled");
        }

        @Override
        public void onNonAlignedDepthTick() {
            calls.add("onNonAlignedDepthTick");
        }
    }

    @Test
    public void lowLatencyPerFrameSequenceMatchesMainNonGatedExactly() {
        // Baseline on main: no LiveDepthGate attached at all
        RecordingOps mainOps = new RecordingOps();
        mainOps.ringActive = false;
        boolean mainHandled = LiveGatedFramePath.dispatchNewFrame(
                /*hasGate*/ false, /*gatingOn*/ false, /*depthAlignedEligible*/ false,
                /*depthReady*/ true, /*stereoOn*/ true, /*stereoBack*/ false,
                /*forceFirstCapture*/ false, /*ptsUs*/ 1000L, /*releaseNs*/ 0L, mainOps);

        // Host-UI LOW_LATENCY: LiveDepthGate attached (ring planned for hot switch), gating OFF
        RecordingOps lowLatOps = new RecordingOps();
        lowLatOps.ringActive = false;
        boolean lowLatHandled = LiveGatedFramePath.dispatchNewFrame(
                /*hasGate*/ true, /*gatingOn*/ false, /*depthAlignedEligible*/ false,
                /*depthReady*/ true, /*stereoOn*/ true, /*stereoBack*/ false,
                /*forceFirstCapture*/ false, /*ptsUs*/ 1000L, /*releaseNs*/ 0L, lowLatOps);

        // Even if the ring is still draining buffered slots (ringActive == true), LOW_LATENCY
        // must STILL skip nativeAlignIngestGated and run the exact same non-gated sequence!
        RecordingOps drainingOps = new RecordingOps();
        drainingOps.ringActive = true;
        boolean drainingHandled = LiveGatedFramePath.dispatchNewFrame(
                /*hasGate*/ true, /*gatingOn*/ false, /*depthAlignedEligible*/ false,
                /*depthReady*/ true, /*stereoOn*/ true, /*stereoBack*/ false,
                /*forceFirstCapture*/ false, /*ptsUs*/ 1000L, /*releaseNs*/ 0L, drainingOps);

        assertFalse(mainHandled);
        assertFalse(lowLatHandled);
        assertFalse(drainingHandled);
        List<String> expected = Arrays.asList(
                "isDepthDue:false",
                "startDepthCapture",
                "onNonAlignedDepthTick");
        assertEquals(expected, mainOps.calls);
        assertEquals("LOW_LATENCY must match main's call sequence 1-for-1", mainOps.calls, lowLatOps.calls);
        assertEquals("Draining LOW_LATENCY must immediately stop ingesting and match main", mainOps.calls, drainingOps.calls);
    }

    @Test
    public void switchingBothWaysBetweenLowLatencyAndExact() {
        List<String> toggles = new ArrayList<>();
        LiveGatedFramePath.ToggleOps toggleOps = new LiveGatedFramePath.ToggleOps() {
            @Override public void resetRing() { toggles.add("resetRing"); }
            @Override public void setNativeDepthGating(boolean on) { toggles.add("setGating:" + on); }
        };

        // 1. Start in LOW_LATENCY (gating=false) -> non-gated path
        boolean gating = false;
        RecordingOps ops = new RecordingOps();
        ops.ringActive = false;
        assertFalse(LiveGatedFramePath.shouldDrainGated(true, gating, true, true, false));
        assertFalse(LiveGatedFramePath.dispatchNewFrame(
                true, gating, false, true, true, false, true, 100L, 0L, ops));
        assertEquals(Arrays.asList("isDepthDue:true", "startDepthCapture", "onNonAlignedDepthTick"), ops.calls);

        // 2. Switch LOW_LATENCY -> EXACT: resets ring BEFORE enabling gating
        LiveGatedFramePath.onSetDepthGating(gating, true, toggleOps);
        gating = true;
        assertEquals(Arrays.asList("resetRing", "setGating:true"), toggles);

        // While ring GL is initializing (ringActive == false), gracefully keeps non-gated path
        ops.calls.clear();
        assertFalse(LiveGatedFramePath.dispatchNewFrame(
                true, gating, false, true, true, false, false, 200L, 0L, ops));
        assertEquals(Arrays.asList(
                "isDepthAlignedActive",
                "isDepthDue:false",
                "startDepthCapture",
                "onNonAlignedDepthTick"), ops.calls);

        // Next frame once ring is active: ingests gated frame and queues its depth
        ops.calls.clear();
        ops.ringActive = true;
        assertTrue(LiveGatedFramePath.shouldDrainGated(true, gating, true, true, true));
        assertTrue(LiveGatedFramePath.dispatchNewFrame(
                true, gating, false, true, true, false, false, 300L, 0L, ops));
        assertEquals(Arrays.asList(
                "isDepthAlignedActive",
                "frameNeedsDepth:300",
                "alignIngestGated:300:true",
                "onAlignedFrameHandled",
                "queueGatedDepth:0:1:300",
                "wantsDeviceDepth"), ops.calls);

        // 3. Switch EXACT -> LOW_LATENCY: does NOT reset (drains existing slots), stops ingesting at once
        toggles.clear();
        LiveGatedFramePath.onSetDepthGating(gating, false, toggleOps);
        gating = false;
        assertEquals(Arrays.asList("setGating:false"), toggles);
        assertFalse("drainGatedDepth must release pending slots when gating turns off",
                LiveGatedFramePath.shouldDrainGated(true, gating, true, true, true));

        ops.calls.clear();
        assertFalse(LiveGatedFramePath.dispatchNewFrame(
                true, gating, false, true, true, false, false, 400L, 0L, ops));
        assertEquals(Arrays.asList("isDepthDue:false", "startDepthCapture", "onNonAlignedDepthTick"), ops.calls);

        // 4. Switch LOW_LATENCY -> EXACT again: resets ring and resumes gated ingest cleanly
        toggles.clear();
        LiveGatedFramePath.onSetDepthGating(gating, true, toggleOps);
        gating = true;
        assertEquals(Arrays.asList("resetRing", "setGating:true"), toggles);

        ops.calls.clear();
        ops.ringActive = true;
        assertTrue(LiveGatedFramePath.dispatchNewFrame(
                true, gating, false, true, true, false, false, 500L, 0L, ops));
        assertEquals(Arrays.asList(
                "isDepthAlignedActive",
                "frameNeedsDepth:500",
                "alignIngestGated:500:true",
                "onAlignedFrameHandled",
                "queueGatedDepth:1:2:500",
                "wantsDeviceDepth"), ops.calls);

        // Idempotent setDepthGating(true) while already true must NOT reset the ring
        toggles.clear();
        LiveGatedFramePath.onSetDepthGating(true, true, toggleOps);
        assertEquals(Arrays.asList("setGating:true"), toggles);
    }
}
