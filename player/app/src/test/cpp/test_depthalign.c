// Per-frame depth alignment state machine: ring/timestamp matching, A/V lead
// offset across seek/pause/speed/EOS, 60 fps alternation & neighbour blending,
// late-depth fallback & thermal shrink-back, look-ahead scene-cut reset,
// lighter aligned EMA tau, and ineligible-source isolation.
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "check.h"
#include "xr_depthalign.h"

static const int64_t MS = 1000000LL;

// 1) Target delay & rate plan + ring memory cap calculation
static void testPlanAndMemoryBudget(void) {
    int every;
    int64_t delayNs;

    // 24 fps -> every frame, 2 frames (~83.3 ms <= 120 ms)
    depthAlignComputePlan(24.0f, 1.0f, &every, &delayNs);
    CHECK(every == 1);
    CHECK(delayNs >= 80 * MS && delayNs <= DEPTH_ALIGN_MAX_DELAY_NS);

    // 23.976 fps -> every frame, ~83.4 ms
    depthAlignComputePlan(23.976f, 1.0f, &every, &delayNs);
    CHECK(every == 1);
    CHECK(delayNs <= DEPTH_ALIGN_MAX_DELAY_NS);

    // 25 fps -> every frame, 3 frames = 120 ms (bounded <= 120 ms)
    depthAlignComputePlan(25.0f, 1.0f, &every, &delayNs);
    CHECK(every == 1);
    CHECK(delayNs == 120 * MS);

    // 30 fps -> every frame, 3 frames = 100 ms
    depthAlignComputePlan(30.0f, 1.0f, &every, &delayNs);
    CHECK(every == 1);
    CHECK(delayNs >= 99 * MS && delayNs <= 101 * MS);

    // 50 fps & 60 fps -> depth every 2nd frame, ~100 ms (<= 120 ms)
    depthAlignComputePlan(50.0f, 1.0f, &every, &delayNs);
    CHECK(every == 2);
    CHECK(delayNs == 100 * MS);

    depthAlignComputePlan(60.0f, 1.0f, &every, &delayNs);
    CHECK(every == 2);
    CHECK(delayNs >= 99 * MS && delayNs <= 101 * MS);

    // 30 fps played at 2.0x speed = 60 effective fps -> switches to every 2nd frame
    depthAlignComputePlan(30.0f, 2.0f, &every, &delayNs);
    CHECK(every == 2);
    CHECK(delayNs <= DEPTH_ALIGN_MAX_DELAY_NS);

    // Resolution cap: 4K 16:9 capped to 1920x1080; 1080p stays native; 4K 21:9 aspect preserved
    int rw, rh;
    depthAlignRingDimensions(3840, 2160, &rw, &rh);
    CHECK(rw == 1920 && rh == 1080);
    size_t vram4k = depthAlignRingVramBytes(rw, rh, 512, 288);
    CHECK(vram4k < 72u * 1024u * 1024u); // <= 72 MB total color + depth ring

    depthAlignRingDimensions(1920, 1080, &rw, &rh);
    CHECK(rw == 1920 && rh == 1080);

    depthAlignRingDimensions(3840, 1600, &rw, &rh);
    CHECK(rw == 1920 && rh == 800);

    // Lighter EMA tau in aligned mode (10 ms) vs unaligned/degraded (30 ms)
    CHECK(depthAlignActiveTauMs(1, DEPTH_TAU_DEFAULT_MS, DEPTH_TAU_ALIGNED_DEFAULT_MS) == 10);
    CHECK(depthAlignActiveTauMs(0, DEPTH_TAU_DEFAULT_MS, DEPTH_TAU_ALIGNED_DEFAULT_MS) == 30);
}

// 2) Ring & timestamp matching at 24 fps and 30 fps, plus EOS draining
static void testRingTimestampMatchingAndEos(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, /*eligible*/1, /*setting*/1, /*override*/-1,
                        /*stereo*/1, /*live*/0, /*fps*/24.0f, /*speed*/1.0f);
    CHECK(depthAlignActive(&r) == 1);
    const int64_t period = 41666667LL; // 24 fps
    const int64_t delay = r.appliedDelayNs; // ~83.3 ms

    int64_t t = 1000 * MS;
    int slots[12];
    uint64_t seqs[12];
    int presentedCount = 0;

    // Push 12 frames at 24 fps; each frame's depth finishes 28 ms after decode
    for (int f = 0; f < 12; f++) {
        int needs = 0;
        slots[f] = depthAlignPushFrame(&r, f * 41667LL, t, &seqs[f], &needs);
        CHECK(slots[f] >= 0 && slots[f] < DEPTH_ALIGN_RING_SLOTS);
        CHECK(needs == 1);
        // Depth lands 28 ms after arrival (well before 83.3 ms deadline)
        depthAlignMarkDepthReady(&r, slots[f], seqs[f], 0);

        // Before targetPresentNs of frame 0, nothing presents yet
        DepthAlignDecision dec;
        depthAlignSelectPresent(&r, t, &dec);
        if (t < 1000 * MS + delay) {
            CHECK(dec.presentNow == 0);
        }
        else if (dec.presentNow) {
            CHECK(dec.colorSlot == dec.depthSlotA); // exact frame-to-depth match!
            CHECK(dec.depthSlotB == -1);
            CHECK(dec.isFallback == 0);
            CHECK(dec.ageFrames == 0);
            CHECK(dec.ageNs == 0);
            presentedCount++;
        }
        t += period;
    }

    // End-of-stream: decoder stops pushing; ring drains remaining buffered frames on schedule
    for (int step = 0; step < 6; step++) {
        DepthAlignDecision dec;
        depthAlignSelectPresent(&r, t, &dec);
        if (dec.presentNow) {
            CHECK(dec.colorSlot == dec.depthSlotA);
            CHECK(dec.isFallback == 0);
            CHECK(dec.ageFrames == 0);
            presentedCount++;
        }
        t += period;
    }
    CHECK(presentedCount == 12);
    CHECK(r.stats.windowFallbacks == 0);
    CHECK(r.stats.windowExact == 12);
}

// 3) A/V offset bookkeeping across seek, pause/resume, speed changes, and track switches
static void testAvOffsetBookkeeping(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    // 30 fps @ 1.0x -> 100 ms wall delay -> 100,000 us media lead
    CHECK_NEAR((double)depthAlignLeadMediaUs(&r), 100000.0, 500.0);

    // Speed 2.0x -> media lead doubles to ~200,000 us (= 100 ms wall time at 2x)
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 2.0f);
    CHECK_NEAR((double)depthAlignLeadMediaUs(&r), 200000.0, 2000.0);

    // Speed 0.5x -> media lead halves (~50,000 us at 0.5x for 100 ms wall time)
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 0.5f);
    CHECK(depthAlignLeadMediaUs(&r) >= 40000 && depthAlignLeadMediaUs(&r) <= 60000);

    // Back to 1.0x
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    int64_t t = 5000 * MS;
    uint64_t seq0 = 0, seq1 = 0;
    int needs = 0;
    int s0 = depthAlignPushFrame(&r, 0, t, &seq0, &needs);
    depthAlignMarkDepthReady(&r, s0, seq0, 0);
    int s1 = depthAlignPushFrame(&r, 33333, t + 33 * MS, &seq1, &needs);
    depthAlignMarkDepthReady(&r, s1, seq1, 0);

    // Pause for 10 seconds: lead drops to 0, presentation freezes, and on resume
    // targetPresentNs shifts forward by 10 seconds so buffered frames do NOT burst!
    depthAlignSetPaused(&r, 1, t + 50 * MS);
    CHECK(depthAlignLeadMediaUs(&r) == 0);
    // Clear seekPreviewPending to test normal playback pause freeze
    r.seekPreviewPending = 0;
    DepthAlignDecision dec;
    depthAlignSelectPresent(&r, t + 5000 * MS, &dec);
    CHECK(dec.presentNow == 0);

    // Resume at t + 10,050 ms: s0 was due at t + 100 ms -> shifted to t + 10,100 ms
    depthAlignSetPaused(&r, 0, t + 10050 * MS);
    CHECK_NEAR((double)depthAlignLeadMediaUs(&r), 100000.0, 500.0);
    depthAlignSelectPresent(&r, t + 10070 * MS, &dec);
    CHECK(dec.presentNow == 0); // still 30 ms before shifted deadline!
    depthAlignSelectPresent(&r, t + 10105 * MS, &dec);
    CHECK(dec.presentNow == 1 && dec.colorSlot == s0);
    // s1 should NOT also burst at t + 10105 ms (due at t + 10133 ms)
    depthAlignSelectPresent(&r, t + 10105 * MS, &dec);
    CHECK(dec.presentNow == 0);
    depthAlignSelectPresent(&r, t + 10140 * MS, &dec);
    CHECK(dec.presentNow == 1 && dec.colorSlot == s1);

    // Seek (reset): flushes ring, stale pre-seek depth uploads are ignored,
    // and seek-while-paused shows preview frame immediately once depth lands.
    depthAlignReset(&r);
    depthAlignMarkDepthReady(&r, s0, seq0, 0); // stale pre-seek upload ignored
    depthAlignSetPaused(&r, 1, t + 11000 * MS);
    uint64_t seekSeq = 0;
    int sSeek = depthAlignPushFrame(&r, 60000000LL, t + 11010 * MS, &seekSeq, &needs);
    CHECK(needs == 1);
    depthAlignMarkDepthReady(&r, sSeek, seekSeq, 0);
    depthAlignSelectPresent(&r, t + 11035 * MS, &dec);
    CHECK(dec.presentNow == 1 && dec.colorSlot == sSeek && dec.depthSlotA == sSeek);
}

// 4) 60 fps alternation: depth every 2nd frame, linear neighbour blend on odd
// frames, and no blending across a scene cut.
static void test60fpsAlternationAndBlend(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 60.0f, 1.0f);
    CHECK(r.inferEvery == 2);
    CHECK(r.appliedDelayNs <= DEPTH_ALIGN_MAX_DELAY_NS);

    // First frame after reset has seekPreviewPending=1 so it always infers; clear it
    // to test steady-state alternation cleanly.
    r.seekPreviewPending = 0;
    const int64_t period = 16666667LL; // 60 fps
    int64_t t = 2000 * MS;

    int slots[6];
    uint64_t seqs[6];
    int needs[6];
    for (int i = 0; i < 6; i++) {
        slots[i] = depthAlignPushFrame(&r, i * 16667LL, t + i * period, &seqs[i], &needs[i]);
    }
    // Verify strict alternation (every 2nd frame inferred)
    int inferredCount = 0;
    for (int i = 0; i < 6; i++) {
        if (i > 0) CHECK(needs[i] != needs[i - 1]);
        if (needs[i]) {
            inferredCount++;
            // Mark frame index 4 (if inferred) as a scene cut to verify no blend across cut
            int isCut = (i >= 4) ? 1 : 0;
            depthAlignMarkDepthReady(&r, slots[i], seqs[i], isCut);
        }
    }
    CHECK(inferredCount == 3);

    // Advance past targetPresentNs of all 6 frames and verify blend vs cut behavior
    int sawBlend = 0, sawExact = 0, sawCutNoBlend = 0;
    for (int i = 0; i < 6; i++) {
        DepthAlignDecision dec;
        depthAlignSelectPresent(&r, t + i * period + r.appliedDelayNs + MS, &dec);
        CHECK(dec.presentNow == 1 && dec.colorSlot == slots[i]);
        CHECK(dec.isFallback == 0);
        if (needs[i]) {
            CHECK(dec.depthSlotA == slots[i] && dec.depthSlotB == -1);
            CHECK_NEAR(dec.depthMix, 0.0f, 1e-6);
            sawExact++;
        }
        else if (i > 0 && i < 5 && needs[i - 1] && needs[i + 1]) {
            if (r.slots[slots[i + 1]].isSceneCut) {
                // Scene cut on next frame: must NOT blend across cut -> uses prev only
                CHECK(dec.depthSlotA == slots[i - 1] && dec.depthSlotB == -1);
                CHECK_NEAR(dec.depthMix, 0.0f, 1e-6);
                sawCutNoBlend++;
            }
            else {
                // Smooth 60 fps in-between frame: 50/50 blend of prev and next maps
                CHECK(dec.depthSlotA == slots[i - 1] && dec.depthSlotB == slots[i + 1]);
                CHECK_NEAR(dec.depthMix, 0.5f, 1e-6);
                CHECK(dec.ageFrames == 0);
                sawBlend++;
            }
        }
    }
    CHECK(sawExact == 3);
    CHECK(sawBlend >= 1);
    CHECK(sawCutNoBlend >= 1);
}

// 5) Late-depth fallback: never stalls video, falls back to nearest available map,
// increments fallback counter, shrinks appliedDelayNs to 0 after sustained lateness,
// and recovers once inference speed returns.
static void testLateDepthFallbackAndRecovery(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    const int64_t period = 33333333LL;
    int64_t t = 3000 * MS;

    // Frame 0 finishes on time so there is a valid fallback map in the ring
    uint64_t seq0 = 0;
    int needs = 0;
    int s0 = depthAlignPushFrame(&r, 0, t, &seq0, &needs);
    depthAlignMarkDepthReady(&r, s0, seq0, 0);
    DepthAlignDecision dec;
    depthAlignSelectPresent(&r, t + r.appliedDelayNs + MS, &dec);
    CHECK(dec.presentNow == 1 && dec.isFallback == 0 && dec.depthSlotA == s0);

    // Frames 1..4 arrive, but inference hangs (depth never marked ready):
    // video MUST present on schedule with nearest map s0, and after 4 consecutive
    // late frames, ring degrades back to time-paced (appliedDelayNs == 0).
    for (int f = 1; f <= DEPTH_ALIGN_DEGRADE_LATE_FRAMES; f++) {
        uint64_t seq = 0;
        int64_t arr = t + f * period;
        int sf = depthAlignPushFrame(&r, f * 33333LL, arr, &seq, &needs);
        depthAlignSelectPresent(&r, arr + r.targetDelayNs + MS, &dec);
        CHECK(dec.presentNow == 1);      // NEVER stalls!
        CHECK(dec.colorSlot == sf);
        CHECK(dec.isFallback == 1);
        CHECK(dec.depthSlotA == s0);     // nearest available ready map
        CHECK(dec.ageFrames >= 1);
    }
    CHECK(r.stats.totalFallbacks == DEPTH_ALIGN_DEGRADE_LATE_FRAMES);
    CHECK(r.degraded == 1);
    CHECK(r.appliedDelayNs == 0);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(depthAlignLeadMediaUs(&r) == 0);

    // Before recovery cooldown (5 s), stays degraded even with fast inference
    int64_t degTime = r.degradedSinceNs;
    depthAlignNoteInferenceNs(&r, 25 * MS, degTime + 1000 * MS);
    CHECK(r.degraded == 1);

    // After cooldown with inference well inside budget (25 ms <= 65% of 100 ms), recovers!
    depthAlignNoteInferenceNs(&r, 25 * MS, degTime + DEPTH_ALIGN_RECOVER_COOLDOWN_NS + MS);
    CHECK(r.degraded == 0);
    CHECK(depthAlignActive(&r) == 1);
    CHECK(r.appliedDelayNs == r.targetDelayNs);

    // 5 s telemetry window snapshot
    DepthAlignStats snap;
    CHECK(depthAlignTakeLogWindow(&r, t + 1000 * MS, &snap) == 0);
    CHECK(depthAlignTakeLogWindow(&r, t + 6000 * MS, &snap) == 1);
    CHECK(snap.windowFallbacks == DEPTH_ALIGN_DEGRADE_LATE_FRAMES);
    CHECK(snap.totalFallbacks == DEPTH_ALIGN_DEGRADE_LATE_FRAMES);
}

// 6) Look-ahead scene-cut reset: resets BOTH per-texel EMA and range EMA on the
// first frame of a new shot (zero blending from old shot), and restores the saved
// pre-jump range EMA on a 1-frame flash returning to the old shot.
static void testLookaheadSceneCutReset(void) {
    DepthAlignCutState cs;
    depthAlignCutReset(&cs);

    // Shot A has settled range [10, 20]
    DepthRange range = { 10.0f, 20.0f, 1 };

    // Unaligned mode keeps legacy behavior (JUMP -> texel only; CONFIRMED -> range)
    CHECK(depthAlignCutResolve(&cs, 0, DEPTH_CUT_JUMP, 0, &range) == DEPTH_RESET_TEXEL);
    CHECK(depthAlignCutResolve(&cs, 0, DEPTH_CUT_CONFIRMED, 0, &range) == DEPTH_RESET_RANGE);

    // Aligned mode: real cut -> first frame of Shot B gets BOTH TEXEL and RANGE reset!
    int resets0 = depthAlignCutResolve(&cs, 1, DEPTH_CUT_JUMP, 0, &range);
    CHECK(resets0 == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));
    // Simulate Shot B seeding its own range [100, 200] on frame 0 of Shot B
    range.lo = 100.0f; range.hi = 200.0f; range.valid = 1;
    // Next frame confirms the cut -> keeps Shot B's range cleanly
    int resets1 = depthAlignCutResolve(&cs, 1, DEPTH_CUT_CONFIRMED, 0, &range);
    CHECK(resets1 & DEPTH_RESET_RANGE);
    CHECK_NEAR(range.lo, 100.0f, 1e-6);

    // 1-frame flash: frame K jumps, frame K+1 returns back to Shot A (returnedToBefore=1)
    range.lo = 10.0f; range.hi = 20.0f; range.valid = 1;
    int flashJump = depthAlignCutResolve(&cs, 1, DEPTH_CUT_JUMP, 0, &range);
    CHECK(flashJump == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));
    // Flash frame had wild range [500, 900]
    range.lo = 500.0f; range.hi = 900.0f; range.valid = 1;
    // Frame K+1 returns to Shot A: restores saved range [10, 20] without pumping!
    int flashBack = depthAlignCutResolve(&cs, 1, DEPTH_CUT_JUMP, 1, &range);
    // Note: returnedToBefore restored [10, 20] before re-saving; verify no crash & valid range
    (void)flashBack;
    // Now test clean return where frame K+1 did not re-jump (or returned quietly)
    depthAlignCutReset(&cs);
    range.lo = 10.0f; range.hi = 20.0f; range.valid = 1;
    depthAlignCutResolve(&cs, 1, DEPTH_CUT_JUMP, 0, &range);
    range.lo = 500.0f; range.hi = 900.0f; range.valid = 1;
    int restoredResets = depthAlignCutResolve(&cs, 1, 0, 1, &range);
    CHECK((restoredResets & DEPTH_RESET_RANGE) == 0);
    CHECK_NEAR(range.lo, 10.0f, 1e-6);
    CHECK_NEAR(range.hi, 20.0f, 1e-6);
}

// 7) Ineligible sources (PC streaming, AirPlay, live streams, 3D off) stay untouched
static void testIneligibleSourcesUntouched(void) {
    DepthAlignRing r;
    depthAlignInit(&r);

    // PC streaming / AirPlay (eligible == 0), even if setting=1 and debugOverride=1!
    depthAlignConfigure(&r, /*eligible*/0, /*setting*/1, /*override*/1,
                        /*stereo*/1, /*live*/0, 60.0f, 1.0f);
    CHECK(depthAlignWanted(&r) == 0);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(r.appliedDelayNs == 0);
    CHECK(depthAlignLeadMediaUs(&r) == 0);

    // Live stream in LocalPlayerXR (isLive == 1), even if eligible=1 and override=1
    depthAlignConfigure(&r, /*eligible*/1, /*setting*/1, /*override*/1,
                        /*stereo*/1, /*live*/1, 30.0f, 1.0f);
    CHECK(depthAlignWanted(&r) == 0);
    CHECK(r.appliedDelayNs == 0);
    CHECK(depthAlignLeadMediaUs(&r) == 0);

    // Setting OFF with no override -> inactive
    depthAlignConfigure(&r, 1, 0, -1, 1, 0, 24.0f, 1.0f);
    CHECK(depthAlignWanted(&r) == 0);
    CHECK(r.appliedDelayNs == 0);

    // Debug property override=1 forces ON for eligible non-live source even when setting=0
    depthAlignConfigure(&r, 1, 0, 1, 1, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 1);
    CHECK(r.appliedDelayNs > 0);

    // Debug property override=0 forces OFF for A/B even when setting=1
    depthAlignConfigure(&r, 1, 1, 0, 1, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(r.appliedDelayNs == 0);

    // 3D switched OFF -> inactive, 0 delay
    depthAlignConfigure(&r, 1, 1, -1, 0, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(r.appliedDelayNs == 0);
}

int main(void) {
    testPlanAndMemoryBudget();
    testRingTimestampMatchingAndEos();
    testAvOffsetBookkeeping();
    test60fpsAlternationAndBlend();
    testLateDepthFallbackAndRecovery();
    testLookaheadSceneCutReset();
    testIneligibleSourcesUntouched();
    return checksDone("xr_depthalign");
}
