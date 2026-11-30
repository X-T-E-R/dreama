package com.limelight.binding.video;

/**
 * Pure per-frame gating decision & transition helper shared directly by {@link XrRenderer}
 * and JVM tests (B1: LOW_LATENCY must execute main's exact non-gated render/capture path).
 *
 * <ul>
 *   <li>While {@code gatingOn == false} (LOW_LATENCY or draining), {@link #dispatchNewFrame}
 *       never calls {@code frameNeedsDepth} or {@code nativeAlignIngestGated} and instead falls
 *       straight into the {@code !handledAligned} non-gated {@code startDepthCapture()} path
 *       (nearest-frame HOST depth pairing).</li>
 *   <li>On a {@code false -> true} switch (LOW_LATENCY -> EXACT), {@link #onSetDepthGating}
 *       resets the ring before enabling gating so the next frame starts fresh.</li>
 *   <li>On a {@code true -> false} switch (EXACT -> LOW_LATENCY), {@link #onSetDepthGating}
 *       disables gating without resetting so native drains buffered slots while ingestion stops
 *       immediately.</li>
 * </ul>
 */
final class LiveGatedFramePath {

    interface Ops {
        boolean isDepthAlignedActive();
        boolean frameNeedsDepth(long ptsUs);
        long alignIngestGated(long ptsUs, boolean wantsDepth);
        void queueGatedDepth(int slot, long seq, long ptsUs);
        boolean wantsDeviceDepth();
        long alignIngestVod(long ptsUs, long releaseNs);
        void startDepthCaptureForSlot(int slot, long seq);
        void markDepthSkipped(int slot, long seq);
        boolean isDepthDue(boolean forceCapture);
        void startDepthCapture();
        void onAlignedFrameHandled();
        void onNonAlignedDepthTick();
    }

    interface ToggleOps {
        void resetRing();
        void setNativeDepthGating(boolean on);
    }

    private LiveGatedFramePath() {}

    /** Whether a newly latched frame should be ingested into the live depth-gated ring. */
    static boolean shouldIngestGated(boolean hasGate, boolean gatingOn, boolean ringActive) {
        return hasGate && gatingOn && ringActive;
    }

    /** Whether queued gated depth entries should still wait / capture gated pairs. */
    static boolean shouldDrainGated(boolean hasGate, boolean gatingOn,
                                    boolean depthReady, boolean stereoOn, boolean ringActive) {
        return hasGate && gatingOn && depthReady && stereoOn && ringActive;
    }

    /** Applies a gating transition: false->true resets the ring first; true->false drains without reset. */
    static void onSetDepthGating(boolean prevOn, boolean newOn, ToggleOps ops) {
        if (newOn && !prevOn) {
            ops.resetRing();
        }
        ops.setNativeDepthGating(newOn);
    }

    /**
     * Executes XrRenderer's per-new-frame depth capture dispatch.
     *
     * @return {@code true} if an aligned ring path handled the frame, {@code false} if the
     *         non-gated path ran (or depth was inactive).
     */
    static boolean dispatchNewFrame(
            boolean hasGate,
            boolean gatingOn,
            boolean depthAlignedEligible,
            boolean depthReady,
            boolean stereoOn,
            boolean stereoBack,
            boolean forceFirstCapture,
            long framePtsUs,
            long frameReleaseNs,
            Ops ops) {
        boolean handledAligned = false;
        if (hasGate && gatingOn && ops.isDepthAlignedActive()) {
            boolean wants = depthReady && stereoOn && ops.frameNeedsDepth(framePtsUs);
            long ingest = ops.alignIngestGated(framePtsUs, wants);
            if (ingest >= 0L) {
                handledAligned = true;
                ops.onAlignedFrameHandled();
                if ((ingest & 1L) != 0L) {
                    ops.queueGatedDepth((int) ((ingest >>> 1) & 0x3FL), ingest >>> 8, framePtsUs);
                }
                if (depthReady && stereoOn && ops.wantsDeviceDepth()
                        && ops.isDepthDue(stereoBack)) {
                    ops.startDepthCapture();
                }
            }
        } else if (!hasGate && depthAlignedEligible && ops.isDepthAlignedActive()) {
            long ingest = ops.alignIngestVod(framePtsUs, frameReleaseNs);
            if (ingest >= 0L) {
                handledAligned = true;
                int alignSlot = (int) ((ingest >>> 1) & 0x3FL);
                boolean needsDepth = (ingest & 1L) != 0L;
                boolean wantLegacyDepth = (ingest & 0x80L) != 0L;
                long frameSeq = ingest >>> 8;
                ops.onAlignedFrameHandled();
                if (needsDepth && depthReady && stereoOn) {
                    ops.startDepthCaptureForSlot(alignSlot, frameSeq);
                } else if (needsDepth) {
                    ops.markDepthSkipped(alignSlot, frameSeq);
                } else if (wantLegacyDepth && depthReady && stereoOn) {
                    if (ops.isDepthDue(false)) {
                        ops.startDepthCapture();
                    }
                }
            }
        }

        if (!handledAligned && depthReady && stereoOn) {
            boolean forceCapture = stereoBack || forceFirstCapture;
            if (ops.isDepthDue(forceCapture)) {
                ops.startDepthCapture();
            }
            ops.onNonAlignedDepthTick();
        }
        return handledAligned;
    }
}
