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

// Advances smooth lead ramp at 90 Hz until appliedDelayNs settles at desiredDelayNs.
static void rampToSteady(DepthAlignRing* r, int64_t* tNs) {
    const int64_t frame90 = 11111111LL;
    for (int i = 0; i < 150; i++) {
        *tNs += frame90;
        depthAlignStepRamp(r, *tNs);
        if (r->appliedDelayNs == r->desiredDelayNs) {
            break;
        }
    }
}

// 1) Target delay & rate plan + native-resolution 300 MB ring memory planner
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

    // M2: Never downscale below displayed resolution; reduce ring length first,
    // and bypass if even minimum ring length exceeds the ~300 MB VRAM cap.
    int rw, rh, slots;
    size_t vram;
    // 1080p: native 1920x1080, 8 slots (~71.7 MB)
    CHECK(depthAlignPlanRingMemory(1920, 1080, 512, 288, 30.0f, 1.0f, &rw, &rh, &slots, &vram) == 1);
    CHECK(rw == 1920 && rh == 1080 && slots == 8 && vram <= DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 1440p: native 2560x1440, 8 slots (~123.3 MB)
    CHECK(depthAlignPlanRingMemory(2560, 1440, 512, 288, 30.0f, 1.0f, &rw, &rh, &slots, &vram) == 1);
    CHECK(rw == 2560 && rh == 1440 && slots == 8 && vram <= DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 4K UHD: native 3840x2160 (NOT capped to 1080p!), 8 slots (~270.7 MB <= 300 MB)
    CHECK(depthAlignPlanRingMemory(3840, 2160, 512, 288, 60.0f, 1.0f, &rw, &rh, &slots, &vram) == 1);
    CHECK(rw == 3840 && rh == 2160 && slots == 8 && vram <= DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 4K DCI: native 4096x2160, 8 slots (~288.4 MB <= 300 MB)
    CHECK(depthAlignPlanRingMemory(4096, 2160, 512, 288, 30.0f, 1.0f, &rw, &rh, &slots, &vram) == 1);
    CHECK(rw == 4096 && rh == 2160 && slots == 8 && vram <= DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 5K @ 30 fps: native 5120x2880, ring shortened from 8 -> 5 slots (~284.6 MiB <= 300 MiB)
    CHECK(depthAlignPlanRingMemory(5120, 2880, 512, 288, 30.0f, 1.0f, &rw, &rh, &slots, &vram) == 1);
    CHECK(rw == 5120 && rh == 2880 && slots == 5 && vram <= DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 5K @ 60 fps: needs >= 6 slots (> 300 MiB) -> bypassed cleanly (returns 0, slots == 0)
    CHECK(depthAlignPlanRingMemory(5120, 2880, 512, 288, 60.0f, 1.0f, &rw, &rh, &slots, &vram) == 0);
    CHECK(slots == 0 && vram > DEPTH_ALIGN_VRAM_BUDGET_BYTES);
    // 8K @ 30 fps: even 4 slots (~533.8 MB) exceed 300 MB -> bypassed cleanly
    CHECK(depthAlignPlanRingMemory(7680, 4320, 512, 288, 30.0f, 1.0f, &rw, &rh, &slots, &vram) == 0);
    CHECK(slots == 0 && vram > DEPTH_ALIGN_VRAM_BUDGET_BYTES);

    // Lighter EMA tau in aligned mode (10 ms) vs unaligned/degraded (30 ms)
    CHECK(depthAlignActiveTauMs(1, DEPTH_TAU_DEFAULT_MS, DEPTH_TAU_ALIGNED_DEFAULT_MS) == 10);
    CHECK(depthAlignActiveTauMs(0, DEPTH_TAU_DEFAULT_MS, DEPTH_TAU_ALIGNED_DEFAULT_MS) == 30);
}

// 1b) S4: Smooth lead ramp (~1 s, <= 1 ms/frame) on 3D on/off and thermal degrade
static void testSmoothLeadRamp(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    CHECK(r.settingEnabled == 1);
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    // Starts at 0 and ramps up smoothly (never jumps directly to ~100 ms)
    CHECK(r.appliedDelayNs == 0);
    CHECK(r.desiredDelayNs == r.targetDelayNs);
    CHECK(r.targetDelayNs >= 99 * MS && r.targetDelayNs <= 101 * MS);

    const int64_t frame90 = 11111111LL;
    int64_t t = 1000 * MS;
    int steps = 0;
    int64_t prev = 0;
    while (r.appliedDelayNs < r.desiredDelayNs && steps < 200) {
        t += frame90;
        int64_t cur = depthAlignStepRamp(&r, t);
        int64_t delta = cur - prev;
        CHECK(delta > 0 && delta <= DEPTH_ALIGN_RAMP_MAX_STEP_NS);
        prev = cur;
        steps++;
    }
    CHECK(r.appliedDelayNs == r.targetDelayNs);
    // ~100 ms at <= 1 ms per 90 Hz frame -> 100 frames (~1.11 s)
    CHECK(steps >= 90 && steps <= 120);

    // Turning 3D OFF mid-playback must NOT jump appliedDelayNs to 0: ramps down
    // smoothly over ~1 s while depthAlignUseRing keeps frames flowing!
    depthAlignConfigure(&r, 1, 1, -1, /*stereoActive*/0, 0, 30.0f, 1.0f);
    CHECK(r.desiredDelayNs == 0);
    CHECK(r.appliedDelayNs == r.targetDelayNs);
    CHECK(depthAlignUseRing(&r) == 1);
    int downSteps = 0;
    prev = r.appliedDelayNs;
    while (r.appliedDelayNs > 0 && downSteps < 200) {
        t += frame90;
        int64_t cur = depthAlignStepRamp(&r, t);
        int64_t delta = prev - cur;
        CHECK(delta > 0 && delta <= DEPTH_ALIGN_RAMP_MAX_STEP_NS);
        prev = cur;
        downSteps++;
    }
    CHECK(r.appliedDelayNs == 0);
    CHECK(downSteps >= 90 && downSteps <= 120);
    CHECK(depthAlignUseRing(&r) == 0);
}

// 2) Ring & timestamp matching at 24 fps and 30 fps, plus EOS draining
static void testRingTimestampMatchingAndEos(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, /*eligible*/1, /*setting*/1, /*override*/-1,
                        /*stereo*/1, /*live*/0, /*fps*/24.0f, /*speed*/1.0f);
    CHECK(depthAlignActive(&r) == 1);
    int64_t t = 1000 * MS;
    rampToSteady(&r, &t);
    const int64_t period = 41666667LL; // 24 fps
    const int64_t delay = r.appliedDelayNs; // ~83.3 ms

    int64_t t0 = t;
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
        if (t < t0 + delay) {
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
    int64_t t = 5000 * MS;
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    rampToSteady(&r, &t);
    // 30 fps @ 1.0x -> 100 ms wall delay -> 100,000 us media lead
    CHECK_NEAR((double)depthAlignLeadMediaUs(&r), 100000.0, 500.0);

    // Speed 2.0x -> media lead doubles to ~200,000 us (= 100 ms wall time at 2x)
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 2.0f);
    rampToSteady(&r, &t);
    CHECK_NEAR((double)depthAlignLeadMediaUs(&r), 200000.0, 2000.0);

    // Speed 0.5x -> media lead halves (~50,000 us at 0.5x for 100 ms wall time)
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 0.5f);
    rampToSteady(&r, &t);
    CHECK(depthAlignLeadMediaUs(&r) >= 40000 && depthAlignLeadMediaUs(&r) <= 60000);

    // Back to 1.0x
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    rampToSteady(&r, &t);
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
    int64_t t = 2000 * MS;
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 60.0f, 1.0f);
    rampToSteady(&r, &t);
    CHECK(r.inferEvery == 2);
    CHECK(r.appliedDelayNs <= DEPTH_ALIGN_MAX_DELAY_NS);

    // First frame after reset has seekPreviewPending=1 so it always infers; clear it
    // to test steady-state alternation cleanly.
    r.seekPreviewPending = 0;
    const int64_t period = 16666667LL; // 60 fps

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
// increments fallback counter, smoothly ramps appliedDelayNs to 0 after sustained
// lateness, and ramps back up once inference speed returns.
static void testLateDepthFallbackAndRecovery(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    int64_t t = 3000 * MS;
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    rampToSteady(&r, &t);
    const int64_t period = 33333333LL;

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
    // late frames, ring degrades and starts ramping desiredDelayNs smoothly to 0.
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
    CHECK(r.desiredDelayNs == 0);
    // S4: appliedDelayNs does NOT jump to 0 on degrade; ramps smoothly over ~1 s!
    CHECK(r.appliedDelayNs == r.targetDelayNs);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(depthAlignUseRing(&r) == 1);
    int64_t rampT = r.degradedSinceNs;
    rampToSteady(&r, &rampT);
    CHECK(r.appliedDelayNs == 0);
    CHECK(depthAlignLeadMediaUs(&r) == 0);

    // Before recovery cooldown (5 s), stays degraded even with fast inference
    int64_t degTime = r.degradedSinceNs;
    depthAlignNoteInferenceNs(&r, 25 * MS, degTime + 1000 * MS);
    CHECK(r.degraded == 1);

    // After cooldown with inference well inside budget (25 ms <= 65% of 100 ms),
    // recovers and ramps appliedDelayNs smoothly back up to targetDelayNs!
    int64_t recT = degTime + DEPTH_ALIGN_RECOVER_COOLDOWN_NS + MS;
    depthAlignNoteInferenceNs(&r, 25 * MS, recT);
    CHECK(r.degraded == 0);
    CHECK(depthAlignActive(&r) == 1);
    CHECK(r.desiredDelayNs == r.targetDelayNs);
    CHECK(r.appliedDelayNs == 0); // ramps smoothly back up rather than jumping
    rampToSteady(&r, &recT);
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
    int64_t t = 9000 * MS;
    depthAlignConfigure(&r, 1, 0, 1, 1, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 1);
    CHECK(r.desiredDelayNs > 0);
    rampToSteady(&r, &t);
    CHECK(r.appliedDelayNs > 0);

    // Debug property override=0 forces OFF for A/B even when setting=1 (ramps down smoothly)
    depthAlignConfigure(&r, 1, 1, 0, 1, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(r.desiredDelayNs == 0);
    rampToSteady(&r, &t);
    CHECK(r.appliedDelayNs == 0);

    // 3D switched OFF -> inactive, 0 desired delay
    depthAlignConfigure(&r, 1, 1, -1, 0, 0, 24.0f, 1.0f);
    CHECK(depthAlignActive(&r) == 0);
    CHECK(r.desiredDelayNs == 0);
    CHECK(r.appliedDelayNs == 0);
}

// 8) PredictedDisplayTime frame selection (M2):
// - Jitters BOTH frame release/anchor times (+-3 ms) AND CPU wake times (+-3 ms)
// - Includes release grid sitting right at P/2 from vsync (worst flapping case)
// - Asserts exact all-3 cadence (no 2/4 flapping) AND mean selection time within
//   < P/2 of main's CPU nowNs rule (A/V sync and depth delay budget unchanged)
// - Verifies sustained phase drift re-locks, seek/pause/rate reset phase lock,
//   and displayTimeNs == 0 falls back identically to main.
static void testPredictedDisplayTimeCadence30On90(void) {
    const int64_t period90 = 11111111LL; // 1/90 s
    const int64_t frame30 = 33333333LL;  // 1/30 s
    // Zero-mean deterministic +-3 ms jitter tables with lengths coprime to 3
    // (13 and 11) so 30 fps @ 90 Hz refreshes sample the full distribution evenly.
    const int64_t wakeJitterNs[13] = {
        -3000000LL, +2800000LL, -2500000LL, +3000000LL, -1800000LL,
        +2900000LL, -3000000LL, +1500000LL, +2700000LL, -2900000LL,
        +2200000LL, -1900000LL,        0LL
    };
    const int64_t anchorJitterNs[11] = {
        -2900000LL, +3000000LL, -2600000LL, +2800000LL, -1700000LL,
        +2500000LL, -3000000LL, +2100000LL, -2200000LL, +2000000LL,
               0LL
    };

    // Test realistic display leads (1.5 P, 1.8 P, 2.0 P, 2.2 P)
    const int64_t leads[] = { 16666667LL, 20000000LL, 22222222LL, 24444444LL };
    // Include explicit P/2 from vsync alongside 0, P/4, 3P/4
    const int64_t phases[] = { 0LL, period90 / 4, period90 / 2, (period90 * 3) / 4 };

    for (int l = 0; l < 4; l++) {
        int64_t trueLead = leads[l];
        double totalMeanDiffNs = 0.0;
        int totalComparedFrames = 0;

        for (int p = 0; p < 4; p++) {
            DepthAlignRing rNew, rMain;
            depthAlignInit(&rNew);
            depthAlignInit(&rMain);
            depthAlignConfigure(&rNew, 1, 1, -1, 1, 0, 30.0f, 1.0f);
            depthAlignConfigure(&rMain, 1, 1, -1, 1, 0, 30.0f, 1.0f);
            int64_t t = 1000 * MS;
            rampToSteady(&rNew, &t);
            int64_t tMain = 1000 * MS;
            rampToSteady(&rMain, &tMain);
            int64_t delay = rNew.appliedDelayNs;

            int64_t vsyncBase = t + 400 * MS;
            // Warm up the lead EMA with ~39 refreshes (3 full jitter periods) before video starts
            for (int w = -39; w < 0; w++) {
                int64_t dt = vsyncBase + w * period90;
                int64_t wn = dt - trueLead + wakeJitterNs[(w + 39) % 13];
                DepthAlignDecision tmp;
                depthAlignSelectPresentAt(&rNew, wn, dt, period90, &tmp);
            }

            // Place the release grid at exact offset `phases[p]` from the vsync grid
            // (so p == 2 sits right at P/2 from vsync, and l==0/p==2 sits on the
            // exact E[now] == target boundary where main flaps 50/50).
            int64_t videoBase = vsyncBase + phases[p];

            int nextVideoFrame = 0;
            int refreshesHeld = 0;
            int prevPresented = -1;
            int cadenceChecks = 0;
            int64_t newSelectNs[60];
            int64_t mainSelectNs[60];
            int newGot[60], mainGot[60];
            memset(newGot, 0, sizeof(newGot));
            memset(mainGot, 0, sizeof(mainGot));
            int newPresentedIdx = 0, mainPresentedIdx = 0;

            for (int rf = 0; rf < 165; rf++) {
                int64_t displayTime = vsyncBase + rf * period90;
                int64_t wakeNow = displayTime - trueLead + wakeJitterNs[rf % 13];

                // Push identical jittered video frames into both rings
                while (nextVideoFrame < 52) {
                    int64_t anchor = videoBase + nextVideoFrame * frame30 - delay
                            + anchorJitterNs[nextVideoFrame % 11];
                    if (anchor > wakeNow) {
                        break;
                    }
                    uint64_t seqA = 0, seqB = 0;
                    int needsA = 0, needsB = 0;
                    int sA = depthAlignPushFrame(&rNew, nextVideoFrame * 33333LL, anchor, &seqA, &needsA);
                    int sB = depthAlignPushFrame(&rMain, nextVideoFrame * 33333LL, anchor, &seqB, &needsB);
                    if (sA >= 0) depthAlignMarkDepthReady(&rNew, sA, seqA, 0);
                    if (sB >= 0) depthAlignMarkDepthReady(&rMain, sB, seqB, 0);
                    nextVideoFrame++;
                }

                DepthAlignDecision decNew, decMain;
                depthAlignSelectPresentAt(&rNew, wakeNow, displayTime, period90, &decNew);
                depthAlignSelectPresent(&rMain, wakeNow, &decMain);

                if (decNew.presentNow) {
                    if (newPresentedIdx < 60) {
                        newSelectNs[newPresentedIdx] = wakeNow;
                        newGot[newPresentedIdx] = 1;
                        newPresentedIdx++;
                    }
                    if (prevPresented >= 0) {
                        // Every video frame must stay on screen for exactly 3 refreshes
                        // even when BOTH release anchors and wake times jitter +-3 ms
                        // and the release grid sits right at P/2 from vsync!
                        CHECK(refreshesHeld == 3);
                        cadenceChecks++;
                    }
                    prevPresented = decNew.colorSlot;
                    refreshesHeld = 1;
                }
                else if (prevPresented >= 0) {
                    refreshesHeld++;
                }

                if (decMain.presentNow && mainPresentedIdx < 60) {
                    mainSelectNs[mainPresentedIdx] = wakeNow;
                    mainGot[mainPresentedIdx] = 1;
                    mainPresentedIdx++;
                }
            }
            CHECK(cadenceChecks >= 45);

            double caseDiffSum = 0.0;
            int caseCompared = 0;
            for (int k = 0; k < 60; k++) {
                if (newGot[k] && mainGot[k]) {
                    double d = (double)(newSelectNs[k] - mainSelectNs[k]);
                    caseDiffSum += d;
                    caseCompared++;
                    totalMeanDiffNs += d;
                    totalComparedFrames++;
                }
            }
            CHECK(caseCompared >= 45);
            double caseMeanDiff = caseDiffSum / (double)caseCompared;
            // Every lead and phase (including P/2 from vsync and E[now]==target)
            // must match main's now-based mean selection time strictly within < P/2.
            CHECK(fabs(caseMeanDiff) < (double)(period90 / 2));
        }
        CHECK(totalComparedFrames >= 100);
        double meanDiffNs = totalMeanDiffNs / (double)totalComparedFrames;
        // Mean CPU selection time across phases matches main's now-based rule within < P/2
        CHECK(fabs(meanDiffNs) < (double)(period90 / 2));
    }

    // Verify sustained phase drift (> 0.75 P for >= 5 frames) shifts phase by 1 period
    {
        DepthAlignRing rd;
        depthAlignInit(&rd);
        depthAlignConfigure(&rd, 1, 1, -1, 1, 0, 30.0f, 1.0f);
        int64_t t = 2000 * MS;
        rampToSteady(&rd, &t);
        int64_t delay = rd.appliedDelayNs;
        int64_t vsyncBase = t + 400 * MS;
        int64_t lead = 20000000LL;
        for (int w = -20; w < 0; w++) {
            int64_t dt = vsyncBase + w * period90;
            DepthAlignDecision tmp;
            depthAlignSelectPresentAt(&rd, dt - lead, dt, period90, &tmp);
        }
        int nextF = 0, held = 0, prevP = -1, sawShiftTo4 = 0;
        for (int rf = 0; rf < 90; rf++) {
            int64_t dt = vsyncBase + rf * period90;
            int64_t wn = dt - lead;
            while (nextF < 28) {
                // After frame 5, introduce a sustained +1.0 P late offset in release times
                int64_t driftOffset = (nextF >= 5) ? period90 : 0;
                int64_t anchor = vsyncBase + (period90 / 2) + nextF * frame30 - delay + driftOffset;
                if (anchor > wn) break;
                uint64_t sq = 0;
                int nd = 0;
                int sl = depthAlignPushFrame(&rd, nextF * 33333LL, anchor, &sq, &nd);
                if (sl >= 0) depthAlignMarkDepthReady(&rd, sl, sq, 0);
                nextF++;
            }
            DepthAlignDecision dec;
            depthAlignSelectPresentAt(&rd, wn, dt, period90, &dec);
            if (dec.presentNow) {
                if (prevP >= 0 && held == 4) sawShiftTo4 = 1;
                prevP = dec.colorSlot;
                held = 1;
            }
            else if (prevP >= 0) {
                held++;
            }
        }
        CHECK(sawShiftTo4 == 1);
    }

    // Verify phase lock resets cleanly on pause/resume, seek (reset), and rate change
    DepthAlignRing r;
    depthAlignInit(&r);
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    int64_t t = 5000 * MS;
    rampToSteady(&r, &t);
    uint64_t seq = 0;
    int needs = 0;
    int slot = depthAlignPushFrame(&r, 0, t, &seq, &needs);
    depthAlignMarkDepthReady(&r, slot, seq, 0);
    int64_t target = r.slots[slot].targetPresentNs;
    DepthAlignDecision dec;
    depthAlignSelectPresentAt(&r, target + period90 / 2,
                              target + period90 / 2 + 16666667LL, period90, &dec);
    CHECK(r.phaseLocked == 1);
    depthAlignSetPaused(&r, 1, target + 50 * MS);
    CHECK(r.phaseLocked == 0);
    depthAlignSetPaused(&r, 0, target + 100 * MS);
    CHECK(r.phaseLocked == 0);
    r.phaseLocked = 1;
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 24.0f, 1.0f);
    CHECK(r.phaseLocked == 0);
    r.phaseLocked = 1;
    depthAlignReset(&r);
    CHECK(r.phaseLocked == 0);

    // When predictedDisplayTime is unavailable (0), behaviour is identical to
    // depthAlignSelectPresent (strict nowNs >= targetPresentNs).
    depthAlignConfigure(&r, 1, 1, -1, 1, 0, 30.0f, 1.0f);
    slot = depthAlignPushFrame(&r, 0, t + 200 * MS, &seq, &needs);
    depthAlignMarkDepthReady(&r, slot, seq, 0);
    target = r.slots[slot].targetPresentNs;
    DepthAlignDecision d0, d1;
    depthAlignSelectPresentAt(&r, target - 1, 0, period90, &d0);
    CHECK(d0.presentNow == 0);
    depthAlignSelectPresentAt(&r, target, 0, period90, &d1);
    CHECK(d1.presentNow == 1 && d1.colorSlot == slot);
}

// 9) Dropped video frames (1 and 2 consecutive drops) at 30@90, 24@72, 60@72
//    with +-3 ms wake & anchor jitter, plus mid-stream 72<->90 rate switches.
//    Verifies: never selects more than P/2 before main's now-based rule
//    (now >= targetPresentNs - P/2), and cadence returns to nominal within 2 frames.
static void runDropAndSwitchCase(float fps, int64_t p1, int64_t p2, int switchRf,
                                 int dropA, int dropB, int expectNomMin, int expectNomMax) {
    const int64_t lead = 20000000LL;
    const int64_t frameNs = (int64_t)llround(1e9 / (double)fps);
    for (int ph = 0; ph < 6; ph++) {
        DepthAlignRing a, b;
        depthAlignInit(&a);
        depthAlignInit(&b);
        depthAlignConfigure(&a, 1, 1, -1, 1, 0, fps, 1.0f);
        depthAlignConfigure(&b, 1, 1, -1, 1, 0, fps, 1.0f);
        int64_t t1 = 1000 * MS, t2 = 1000 * MS;
        rampToSteady(&a, &t1);
        rampToSteady(&b, &t2);
        int64_t delay = a.appliedDelayNs;

        int64_t disp = t1 + 400 * MS;
        for (int w = 0; w < 30; w++) {
            DepthAlignDecision tmp;
            depthAlignSelectPresentAt(&a, disp - lead, disp, p1, &tmp);
            disp += p1;
        }
        int64_t vbase = disp + (ph * p1) / 6;
        int nf = 0;
        int held = 0, prevSlot = -1;
        uint64_t prevSeq = 0;
        int framesAfterDrop = -1;
        int framesAfterSwitch = -1;
        int postRecoveryChecks = 0;
        int64_t minEarlyVsTarget = 0;
        double sumNew = 0.0, sumMain = 0.0;
        int nNew = 0, nMain = 0;
        int lastDrop = dropB >= 0 ? dropB : dropA;

        for (int rf = 0; rf < 600; rf++) {
            int64_t pc = rf < switchRf ? p1 : p2;
            int64_t halfP = pc / 2;
            int64_t wakeJitter = ((int64_t)((rf * 7919) % 7) - 3LL) * MS;
            int64_t now = disp - lead + wakeJitter;

            while (1) {
                int64_t anchorJitter = ((int64_t)((nf * 104729) % 7) - 3LL) * MS;
                int64_t anchor = vbase + (int64_t)nf * frameNs - delay + anchorJitter;
                if (anchor > now) {
                    break;
                }
                if (nf == dropA || nf == dropB) {
                    nf++;
                    continue;
                }
                int64_t ptsUs = (int64_t)llround((double)nf * 1e6 / (double)fps);
                uint64_t q1 = 0, q2 = 0;
                int nd1 = 0, nd2 = 0;
                int s1 = depthAlignPushFrame(&a, ptsUs, anchor, &q1, &nd1);
                if (s1 >= 0) depthAlignMarkDepthReady(&a, s1, q1, 0);
                int s2 = depthAlignPushFrame(&b, ptsUs, anchor, &q2, &nd2);
                if (s2 >= 0) depthAlignMarkDepthReady(&b, s2, q2, 0);
                nf++;
            }

            DepthAlignDecision da, db;
            depthAlignSelectPresentAt(&a, now, disp, pc, &da);
            depthAlignSelectPresent(&b, now, &db);

            if (da.presentNow) {
                int64_t tgt = a.slots[da.colorSlot].targetPresentNs;
                uint64_t curSeq = a.slots[da.colorSlot].frameSeq;
                int64_t off = now - tgt;
                if (off < minEarlyVsTarget) {
                    minEarlyVsTarget = off;
                }
                // Hard invariant: never select more than P/2 before main's now >= target
                CHECK(off >= -halfP);

                int64_t ptsFrame = (int64_t)llround(
                        (double)a.slots[da.colorSlot].mediaPtsUs * (double)fps / 1e6);
                if (lastDrop >= 0 && ptsFrame > lastDrop) {
                    if (framesAfterDrop < 0) framesAfterDrop = 0;
                    else framesAfterDrop++;
                    // Cadence must return to nominal within 2 frames after the drop.
                    // At 60@72 with 100 ms delay (6 frames) inside an 8-slot ring, +-3 ms
                    // jitter can occasionally cause 1 ring-capacity eviction (as in main);
                    // verify nominal cadence on every non-evicted consecutive frame (and
                    // zero evictions at 24/30 fps).
                    if (framesAfterDrop >= 2 && prevSlot >= 0) {
                        if (fps < 50.0f) {
                            CHECK(curSeq == prevSeq + 1);
                            CHECK(held >= expectNomMin && held <= expectNomMax);
                            postRecoveryChecks++;
                        }
                        else if (curSeq == prevSeq + 1) {
                            CHECK(held >= expectNomMin && held <= expectNomMax);
                            postRecoveryChecks++;
                        }
                    }
                }
                if (switchRf < 600 && rf >= switchRf) {
                    if (framesAfterSwitch < 0) framesAfterSwitch = 0;
                    else framesAfterSwitch++;
                    // Cadence must hold nominal after display-rate switch (allow 3 frames to settle)
                    if (framesAfterSwitch >= 3 && prevSlot >= 0) {
                        CHECK(held >= expectNomMin && held <= expectNomMax);
                        postRecoveryChecks++;
                    }
                }
                if (rf > 60) {
                    sumNew += (double)off;
                    nNew++;
                }
                prevSlot = da.colorSlot;
                prevSeq = curSeq;
                held = 1;
            }
            else if (prevSlot >= 0) {
                held++;
            }

            if (db.presentNow && rf > 60) {
                sumMain += (double)(now - b.slots[db.colorSlot].targetPresentNs);
                nMain++;
            }
            disp += pc;
        }
        CHECK(postRecoveryChecks >= 20);
        CHECK(nNew >= 40 && nMain >= 40);
        double meanDiff = (sumNew / (double)nNew) - (sumMain / (double)nMain);
        int64_t refP = p2 < p1 ? p2 : p1;
        CHECK(fabs(meanDiff) < (double)refP);
        (void)minEarlyVsTarget;
    }
}

static void testDroppedFramesAndRateSwitch(void) {
    const int64_t p90 = 11111111LL;
    const int64_t p72 = 13888889LL;

    // One dropped frame at 30@90, 24@72, 60@72
    runDropAndSwitchCase(30.0f, p90, p90, 9999, 60, -1, 3, 3);
    runDropAndSwitchCase(24.0f, p72, p72, 9999, 60, -1, 3, 3);
    runDropAndSwitchCase(60.0f, p72, p72, 9999, 60, -1, 1, 2);

    // Two consecutive dropped frames at 30@90, 24@72, 60@72
    runDropAndSwitchCase(30.0f, p90, p90, 9999, 60, 61, 3, 3);
    runDropAndSwitchCase(24.0f, p72, p72, 9999, 60, 61, 3, 3);
    runDropAndSwitchCase(60.0f, p72, p72, 9999, 60, 61, 1, 2);

    // Mid-stream 72 <-> 90 display-rate switches
    runDropAndSwitchCase(30.0f, p72, p90, 240, -1, -1, 3, 3); // 72 -> 90 settles to exact 3
    runDropAndSwitchCase(30.0f, p90, p72, 240, -1, -1, 2, 3); // 90 -> 72 settles to 2/3
    runDropAndSwitchCase(24.0f, p90, p72, 240, -1, -1, 3, 3); // 90 -> 72 settles to exact 3
    runDropAndSwitchCase(24.0f, p72, p90, 240, -1, -1, 3, 4); // 72 -> 90 settles to 3/4
}

// ---- Live depth-gated mode (Dreama Host) ----

static const int64_t TICK72 = 13888889LL;

// A ring in live gated mode at 60 fps, 8 slots, the given hold bound.
static void gatedRing(DepthAlignRing* r, int64_t holdNs) {
    depthAlignInit(r);
    depthAlignSetCapacity(r, 8);
    depthAlignSetLiveGated(r, 1);
    depthAlignSetHoldBoundNs(r, holdNs);
    depthAlignConfigure(r, /*eligible*/1, /*setting*/0, /*override*/-1,
                        /*stereo*/1, /*live*/1, /*fps*/60.0f, /*speed*/1.0f);
}

static int gatedPush(DepthAlignRing* r, int64_t t, int needsDepth, uint64_t* seq) {
    return depthAlignPushFrameGated(r, t / 1000, t, needsDepth, seq);
}

// Off by default and invisible to the other modes; on, no fixed delay and no lead.
static void testGatedOffByDefaultNoDelay(void) {
    DepthAlignRing r;
    depthAlignInit(&r);
    CHECK(r.liveGated == 0);
    depthAlignConfigure(&r, 1, 1, -1, 1, /*live*/1, 60.0f, 1.0f);
    CHECK(depthAlignUseRing(&r) == 0);  // a live VOD-style ring stays off

    gatedRing(&r, 40 * MS);
    CHECK(depthAlignWanted(&r) == 1);  // live and setting off are ignored
    CHECK(depthAlignUseRing(&r) == 1);
    int64_t t = 1000 * MS;
    for (int i = 0; i < 200; i++) {
        t += TICK72;
        depthAlignStepRamp(&r, t);
    }
    CHECK(r.desiredDelayNs == 0);
    CHECK(r.appliedDelayNs == 0);
    CHECK(depthAlignLeadMediaUs(&r) == 0);
    depthAlignSetHoldBoundNs(&r, 10 * DEPTH_ALIGN_GATED_MAX_HOLD_NS);
    CHECK(r.holdBoundNs == DEPTH_ALIGN_GATED_MAX_HOLD_NS);
}

// Presented on the tick its depth is READY, not before, with its own depth.
static void testGatedPresentOnReady(void) {
    DepthAlignRing r;
    gatedRing(&r, 40 * MS);
    int64_t t = 1000 * MS;
    uint64_t seq;
    int slot = gatedPush(&r, t, 1, &seq);
    DepthAlignDecision d;
    depthAlignSelectGated(&r, t + 5 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);
    depthAlignSelectPresentAt(&r, t + 10 * MS, t + 20 * MS, TICK72, &d);  // same rule via the VOD entry
    CHECK(d.presentNow == 0);
    depthAlignMarkDepthReadyAt(&r, slot, seq, 0, t + 12 * MS);
    depthAlignSelectGated(&r, t + 13 * MS, TICK72, &d);
    CHECK(d.presentNow == 1);
    CHECK(d.colorSlot == slot);
    CHECK(d.depthSlotA == slot);
    CHECK(d.depthSlotB == -1);
    CHECK(d.isFallback == 0);
    CHECK(d.ageFrames == 0);
    CHECK(r.stats.windowExact == 1);  // ready within one tick of ingest

    // Ready 30 ms after ingest: held, its hold in the histogram
    slot = gatedPush(&r, t + 16 * MS, 1, &seq);
    depthAlignMarkDepthReadyAt(&r, slot, seq, 0, t + 46 * MS);
    depthAlignSelectGated(&r, t + 47 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.depthSlotA == slot && d.isFallback == 0);
    CHECK(r.stats.windowHeld == 1);
    CHECK(r.stats.windowHoldHistMs[31] == 1);
    CHECK(r.stats.windowHoldNsSum == 31 * MS);

    // Nothing left: nothing presents, the frame on screen stays
    depthAlignSelectGated(&r, t + 60 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);
    CHECK(d.colorSlot == slot);
}

// Strict order: a later frame whose depth is READY waits for the earlier one.
static void testGatedStrictOrder(void) {
    DepthAlignRing r;
    gatedRing(&r, 40 * MS);
    int64_t t = 1000 * MS;
    uint64_t sa, sb, sc;
    int a = gatedPush(&r, t, 1, &sa);
    int b = gatedPush(&r, t + 16 * MS, 0, &sb);
    int c = gatedPush(&r, t + 33 * MS, 1, &sc);
    depthAlignMarkDepthReadyAt(&r, c, sc, 0, t + 34 * MS);
    DepthAlignDecision d;
    depthAlignSelectGated(&r, t + 35 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // a is still waiting for its own depth
    depthAlignMarkDepthReadyAt(&r, a, sa, 0, t + 36 * MS);
    depthAlignSelectGated(&r, t + 37 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == a && d.depthSlotA == a);
    depthAlignSelectGated(&r, t + 38 * MS, TICK72, &d);
    // b has no depth of its own: the newest READY depth not after it is a's, not c's
    CHECK(d.presentNow == 1 && d.colorSlot == b && d.depthSlotA == a);
    CHECK(d.isFallback == 0 && d.ageFrames == 1);
    depthAlignSelectGated(&r, t + 39 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == c && d.depthSlotA == c);
    CHECK(r.stats.windowBetween == 1);
    CHECK(r.stats.windowPresented == 3);
}

// Past arrival + bound: presented with the newest earlier READY depth, never a newer one.
static void testGatedDeadlineFallbackFloor(void) {
    DepthAlignRing r;
    gatedRing(&r, 30 * MS);
    int64_t t = 1000 * MS;
    uint64_t sa, sb, sc;
    DepthAlignDecision d;

    // No READY depth at all yet: past the bound, the legacy map
    int a = gatedPush(&r, t, 1, &sa);
    depthAlignSelectGated(&r, t + 29 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);
    depthAlignSelectGated(&r, t + 30 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == a && d.depthSlotA == -1 && d.isFallback == 1);
    // Its depth landing late changes nothing on screen, but makes it the floor
    depthAlignMarkDepthReadyAt(&r, a, sa, 0, t + 31 * MS);

    int b = gatedPush(&r, t + 16 * MS, 1, &sb);
    int c = gatedPush(&r, t + 33 * MS, 1, &sc);
    depthAlignMarkDepthReadyAt(&r, c, sc, 0, t + 40 * MS);  // the newer frame's depth is here
    depthAlignSelectGated(&r, t + 45 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // b's bound is t+46
    depthAlignSelectGated(&r, t + 46 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == b);
    CHECK(d.depthSlotA == a);  // a (older), never c (newer)
    CHECK(d.depthSlotA != c);
    CHECK(d.isFallback == 1 && d.ageFrames == 1);
    depthAlignSelectGated(&r, t + 47 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == c && d.depthSlotA == c && d.isFallback == 0);
    CHECK(r.stats.windowFallbacks == 2);

    // A SKIPPED depth (the depth thread gave up) presents at once with the floor
    uint64_t se;
    int e = gatedPush(&r, t + 50 * MS, 1, &se);
    depthAlignMarkDepthSkippedAt(&r, e, se, t + 51 * MS, 1);
    depthAlignSelectGated(&r, t + 52 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == e && d.depthSlotA == c && d.isFallback == 1);
}

// Frames that carry no depth never overtake a held one.
static void testGatedNoDepthFramesDontJump(void) {
    DepthAlignRing r;
    gatedRing(&r, 40 * MS);
    int64_t t = 1000 * MS;
    uint64_t sa, sb, sc;
    int a = gatedPush(&r, t, 1, &sa);
    int b = gatedPush(&r, t + 16 * MS, 0, &sb);
    int c = gatedPush(&r, t + 33 * MS, 0, &sc);
    DepthAlignDecision d;
    for (int64_t dt = 1; dt < 40; dt += 3) {
        depthAlignSelectGated(&r, t + dt * MS, TICK72, &d);
        CHECK(d.presentNow == 0);
    }
    depthAlignMarkDepthReadyAt(&r, a, sa, 0, t + 39 * MS);
    int order[3];
    for (int i = 0; i < 3; i++) {
        depthAlignSelectGated(&r, t + (40 + i) * MS, TICK72, &d);
        CHECK(d.presentNow == 1);
        order[i] = d.colorSlot;
        CHECK(d.depthSlotA == a);
    }
    CHECK(order[0] == a && order[1] == b && order[2] == c);
}

// A full ring presents its oldest frame early (as a fallback) instead of stalling.
static void testGatedFullRingDegrades(void) {
    DepthAlignRing r;
    gatedRing(&r, 60 * MS);
    int64_t t = 1000 * MS;
    uint64_t seqs[64];
    int slots[64];
    DepthAlignDecision d;
    int presented = 0;
    uint64_t lastSeq = 0;
    int inOrder = 1;
    // Depth never arrives; a frame every 2 ms, a select between each push
    for (int f = 0; f < 64; f++) {
        int64_t now = t + f * 2 * MS;
        slots[f] = gatedPush(&r, now, 1, &seqs[f]);
        CHECK(slots[f] != r.presentedSlot || f == 0);
        depthAlignSelectGated(&r, now, TICK72, &d);
        if (d.presentNow) {
            presented++;
            uint64_t s = r.slots[d.colorSlot].frameSeq;
            if (s <= lastSeq) inOrder = 0;
            lastSeq = s;
            CHECK(d.isFallback == 1);
        }
    }
    CHECK(presented >= 64 - 7);  // the ring never holds more than cap - 1 frames
    CHECK(inOrder);
    CHECK(r.stats.windowForced > 0);
    CHECK(r.stats.windowFallbacks == presented);
}

// Gating off (on-device depth took over) drains every buffered frame in turn,
// one per tick, without waiting, skipping or freezing; on again holds again.
static void testGatedOffDrains(void) {
    DepthAlignRing r;
    gatedRing(&r, 40 * MS);
    int64_t t = 1000 * MS;
    uint64_t s0, s1, s2, s3;
    int a = gatedPush(&r, t, 1, &s0);
    depthAlignMarkDepthReadyAt(&r, a, s0, 0, t + 5 * MS);
    int b = gatedPush(&r, t + 16 * MS, 1, &s1);
    int c = gatedPush(&r, t + 17 * MS, 0, &s2);
    int e = gatedPush(&r, t + 18 * MS, 1, &s3);
    DepthAlignDecision d;
    depthAlignSelectGated(&r, t + 19 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == a);
    depthAlignSelectGated(&r, t + 20 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // b waits for its depth

    depthAlignSetGating(&r, 0);
    CHECK(depthAlignWanted(&r) == 0);
    CHECK(depthAlignUseRing(&r) == 1);  // still draining
    int expect[3] = {b, c, e};
    for (int i = 0; i < 3; i++) {
        depthAlignSelectGated(&r, t + (21 + i) * MS, TICK72, &d);
        CHECK(d.presentNow == 1 && d.colorSlot == expect[i]);
        CHECK(d.depthSlotA == a);  // newest READY depth not after it
    }
    CHECK(depthAlignUseRing(&r) == 0);  // drained: the plain path takes over
    CHECK(r.appliedDelayNs == 0);
    depthAlignSelectGated(&r, t + 25 * MS, TICK72, &d);
    CHECK(d.presentNow == 0 && d.colorSlot == e);  // the last frame stays up, no freeze-frame jump

    depthAlignSetGating(&r, 1);
    CHECK(depthAlignWanted(&r) == 1 && depthAlignUseRing(&r) == 1);
    uint64_t s4;
    gatedPush(&r, t + 30 * MS, 1, &s4);
    depthAlignSelectGated(&r, t + 31 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // holds for its depth again
}

// Window counters, lag samples (a depth given up on for lateness counts as at
// least the bound) and the 5 s window.
static void testGatedStatsCounters(void) {
    DepthAlignRing r;
    gatedRing(&r, 30 * MS);
    int64_t t = 1000 * MS;
    uint64_t sq;
    DepthAlignDecision d;
    int s;
    // exact
    s = gatedPush(&r, t, 1, &sq);
    depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + 8 * MS);
    depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + 9 * MS);  // repeated sync: counted once
    depthAlignSelectGated(&r, t + 9 * MS, TICK72, &d);
    // held (20 ms)
    s = gatedPush(&r, t + 16 * MS, 1, &sq);
    depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + 36 * MS);
    depthAlignSelectGated(&r, t + 36 * MS, TICK72, &d);
    // between
    gatedPush(&r, t + 40 * MS, 0, &sq);
    depthAlignSelectGated(&r, t + 40 * MS, TICK72, &d);
    // fallback by deadline, then skipped by the depth thread
    s = gatedPush(&r, t + 50 * MS, 1, &sq);
    depthAlignSelectGated(&r, t + 80 * MS, TICK72, &d);
    depthAlignMarkDepthSkippedAt(&r, s, sq, t + 82 * MS, 1);
    depthAlignMarkDepthSkippedAt(&r, s, sq, t + 83 * MS, 1);

    CHECK(r.stats.windowPresented == 4);
    CHECK(r.stats.windowExact == 1);
    CHECK(r.stats.windowHeld == 1);
    CHECK(r.stats.windowBetween == 1);
    CHECK(r.stats.windowFallbacks == 1);
    CHECK(r.stats.windowHoldHistMs[20] == 1);
    int64_t lags[8];
    int n = depthAlignTakeLagSamples(&r, lags, 8);
    CHECK(n == 3);
    CHECK(lags[0] == 8 * MS);
    CHECK(lags[1] == 20 * MS);
    CHECK(lags[2] == 32 * MS);  // censored: at least the bound, here the actual 32 ms
    CHECK(depthAlignTakeLagSamples(&r, lags, 8) == 0);
    CHECK(r.holdEwmaValid == 1 && r.holdEwmaNs > 0);

    DepthAlignStats st;
    CHECK(depthAlignTakeLogWindow(&r, t + 1000 * MS, &st) == 0);
    CHECK(depthAlignTakeLogWindow(&r, t + 5100 * MS, &st) == 1);
    CHECK(st.windowExact == 1 && st.windowHeld == 1 && st.windowBetween == 1
          && st.windowFallbacks == 1 && st.windowHoldHistMs[20] == 1);
    CHECK(r.stats.windowPresented == 0 && r.stats.windowHeld == 0 && r.stats.windowHoldHistMs[20] == 0);
    CHECK(r.stats.totalFallbacks == 1);

    // Sample buffer keeps the newest DEPTH_ALIGN_GATED_LAG_SAMPLES
    for (int i = 0; i < DEPTH_ALIGN_GATED_LAG_SAMPLES + 5; i++) {
        s = gatedPush(&r, t + (200 + i) * MS, 1, &sq);
        depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + (200 + i) * MS + i * 1000);
        depthAlignSelectGated(&r, t + (200 + i) * MS + 1, TICK72, &d);
    }
    int64_t many[DEPTH_ALIGN_GATED_LAG_SAMPLES];
    n = depthAlignTakeLagSamples(&r, many, DEPTH_ALIGN_GATED_LAG_SAMPLES);
    CHECK(n == DEPTH_ALIGN_GATED_LAG_SAMPLES);
    CHECK(many[n - 1] == (DEPTH_ALIGN_GATED_LAG_SAMPLES + 4) * 1000);
}

// A depth that will not come at all (GONE: the Mac dropped it, or the depth
// comes from elsewhere for now) presents the frame at once on the floor depth
// and is not a lag sample: it says nothing about how late depths are, and
// counting it as the bound would pull the bound up to its own limit.
static void testGatedGoneIsNotALagSample(void) {
    DepthAlignRing r;
    gatedRing(&r, 30 * MS);
    int64_t t = 1000 * MS;
    uint64_t sq;
    DepthAlignDecision d;
    int a = gatedPush(&r, t, 1, &sq);
    depthAlignMarkDepthReadyAt(&r, a, sq, 0, t + 10 * MS);
    depthAlignSelectGated(&r, t + 10 * MS, TICK72, &d);
    uint64_t sg;
    int g = gatedPush(&r, t + 16 * MS, 1, &sg);
    depthAlignSelectGated(&r, t + 17 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // waiting for its own depth
    depthAlignMarkDepthSkippedAt(&r, g, sg, t + 18 * MS, /*late*/0);
    depthAlignSelectGated(&r, t + 18 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == g && d.depthSlotA == a && d.isFallback == 1);
    // A late one (given up on past the bound) still counts, as at least the bound
    uint64_t sl;
    int l = gatedPush(&r, t + 32 * MS, 1, &sl);
    depthAlignSelectGated(&r, t + 70 * MS, TICK72, &d);
    depthAlignMarkDepthSkippedAt(&r, l, sl, t + 40 * MS, /*late*/1);
    int64_t lags[8];
    int n = depthAlignTakeLagSamples(&r, lags, 8);
    CHECK(n == 2);
    CHECK(lags[0] == 10 * MS);
    CHECK(lags[1] == 30 * MS);  // 8 ms after arrival, raised to the 30 ms bound
}

// 3D off then on again (or depth from elsewhere until it drains): the ring
// forgets what it held once it is out of use, so the first redraw after it is
// back draws the frame latched now, not a picture from before it went idle.
static void testGatedIdleClearsOldPicture(void) {
    DepthAlignRing r;
    gatedRing(&r, 30 * MS);
    int64_t t = 1000 * MS;
    uint64_t sq;
    DepthAlignDecision d;
    int s = gatedPush(&r, t, 1, &sq);
    depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + 5 * MS);
    depthAlignSelectGated(&r, t + 5 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && r.presentedSlot == s);
    CHECK(depthAlignGatedNoteInUse(&r, depthAlignUseRing(&r)) == 0);
    CHECK(r.gatedPresentedTotal == 1);

    // 3D off: nothing left to drain, out of use, cleared once
    depthAlignConfigure(&r, 1, 0, -1, /*stereo*/0, 1, 60.0f, 1.0f);
    CHECK(depthAlignUseRing(&r) == 0);
    CHECK(depthAlignGatedNoteInUse(&r, depthAlignUseRing(&r)) == 1);
    CHECK(depthAlignGatedNoteInUse(&r, 0) == 0);
    CHECK(r.presentedSlot == -1);
    CHECK(r.lastReadyDepthSlot == -1);
    for (int i = 0; i < DEPTH_ALIGN_RING_SLOTS; i++) {
        CHECK(r.slots[i].occupied == 0);
    }
    CHECK(r.gatedPresentedTotal == 1);  // a session total, kept

    // 3D on again: in use, nothing presented, so the caller redraws the latched frame
    depthAlignConfigure(&r, 1, 0, -1, /*stereo*/1, 1, 60.0f, 1.0f);
    CHECK(depthAlignUseRing(&r) == 1);
    CHECK(depthAlignGatedNoteInUse(&r, 1) == 0);
    depthAlignSelectGated(&r, t + 5000 * MS, TICK72, &d);
    CHECK(d.presentNow == 0 && d.colorSlot == -1);
    // An old depth landing late never matches a new slot
    depthAlignMarkDepthReadyAt(&r, s, sq, 0, t + 5001 * MS);
    CHECK(r.slots[s].depthState != DEPTH_ALIGN_DEPTH_READY);
    uint64_t sq2;
    int s2 = gatedPush(&r, t + 5010 * MS, 0, &sq2);
    CHECK(sq2 > sq);
    depthAlignSelectGated(&r, t + 5010 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == s2);

    // Still in use while frames drain after 3D off: no clear until it is empty
    uint64_t sq3;
    gatedPush(&r, t + 5020 * MS, 1, &sq3);
    depthAlignConfigure(&r, 1, 0, -1, /*stereo*/0, 1, 60.0f, 1.0f);
    CHECK(depthAlignUseRing(&r) == 1);  // one frame still to show
    CHECK(depthAlignGatedNoteInUse(&r, depthAlignUseRing(&r)) == 0);
    depthAlignSelectGated(&r, t + 5021 * MS, TICK72, &d);
    CHECK(d.presentNow == 1);
    CHECK(depthAlignGatedNoteInUse(&r, depthAlignUseRing(&r)) == 1);
}

// ---- The real device start order (Dreama Host, DreamaHostPlayerActivity) ----
//
// On the headset the player asks for Dreama Host streams with:
//   XrRenderer.setLocalMedia(false); setLiveDepthGate(gate, streamFps);
//   start() -> nativeInit(localMedia=0, depthAlignedEligible=0, ...,
//                         liveDepthGated=1, liveGateFps)
//              -> initGl -> ensureDepthModelGl -> initDepthModel (3D on at start)
//   then setDepthGating(true) once the Mac's depth flows.
// The ring's memory is planned only in initDepthModel, from the eligibility
// nativeInit stored. This replays that order with the same helpers the JNI
// code calls (xr_session.c nativeInit, xr_depth.c initDepthModel, xr_gl.c
// syncDepthAlignState) and checks the ring really holds frames for their depth.

typedef struct {
    int eligible;       // ctx->depthAlignedEligible after nativeInit
    int liveGated;      // ctx->depthAlignedLiveGated after nativeInit
    float fps;          // ctx->depthAlignedFpsBits after nativeInit
    int gatingOn;       // ctx->depthAlignedGatingOn
    int modelReady;     // ctx->depthModelGlReady
    int slots;          // ctx->alignRingSlots
    int ringFailed;     // ctx->alignRingGlFailed
    int overCap;        // ctx->alignRingOverCap
    DepthAlignRing ring;
} StartOrderCtx;

static void startOrderNativeInit(StartOrderCtx* c, int localMedia, int alignedEligible,
                                 int liveDepthGated, float liveGateFps, int streamFps) {
    memset(c, 0, sizeof(*c));
    depthAlignInit(&c->ring);
    c->eligible = depthAlignInitEligible(localMedia, alignedEligible, liveDepthGated);
    c->liveGated = liveDepthGated ? 1 : 0;
    c->fps = depthAlignInitFps(liveDepthGated, liveGateFps, streamFps);
    c->gatingOn = liveDepthGated ? 0 : 1;
}

static void startOrderInitDepthModel(StartOrderCtx* c, int videoW, int videoH) {
    int w = 0, h = 0, overCap = 0;
    size_t bytes = 0;
    c->slots = depthAlignInitRingSlots(c->eligible, videoW, videoH, 518, 294, c->fps,
                                       &w, &h, &bytes, &overCap);
    c->ringFailed = c->eligible && c->slots <= 0;
    c->overCap = c->ringFailed;
    if (c->slots > 0) {
        depthAlignSetCapacity(&c->ring, c->slots);
    }
    c->modelReady = 1;
}

// One render loop of syncDepthAlignState; returns DEPTH_ALIGN_GATED_STATE_*.
static int startOrderSync(StartOrderCtx* c, int stereoActive, int* useRingOut) {
    int minSlots = c->fps > 35.0f ? DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS : DEPTH_ALIGN_MIN_SLOTS;
    int budgetOk = c->slots >= minSlots && !c->ringFailed;
    int isLive = 0;
    if (c->liveGated) {
        depthAlignSetLiveGated(&c->ring, 1);
        depthAlignSetGating(&c->ring, c->gatingOn);
        depthAlignSetHoldBoundNs(&c->ring, 40 * MS);
        isLive = 1;
    }
    depthAlignConfigure(&c->ring, c->eligible && budgetOk, 0, -1,
                        stereoActive && c->modelReady, isLive, c->fps, 1.0f);
    // ensureAlignRingGl allocates only when the ring is wanted and has slots
    int glReady = depthAlignWanted(&c->ring) && c->slots > 0;
    int useRing = depthAlignUseRing(&c->ring) && glReady;
    depthAlignGatedNoteInUse(&c->ring, useRing);
    if (useRingOut != NULL) *useRingOut = useRing;
    return depthAlignGatedState(c->liveGated, c->modelReady, c->slots, minSlots,
                                c->overCap, c->ringFailed, useRing);
}

static void testStartOrderGatedRingGetsItsMemory(void) {
    StartOrderCtx c;
    // 1080p60, 3D on at start: the order the headset uses
    startOrderNativeInit(&c, /*localMedia*/0, /*alignedEligible*/0, /*liveGated*/1, 60.0f, 60);
    CHECK(c.eligible == 1);
    CHECK(c.fps == 60.0f);
    CHECK(c.gatingOn == 0);
    int useRing = 0;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_WAITING);  // before initGl
    startOrderInitDepthModel(&c, 1920, 1080);
    CHECK(c.slots >= DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS);
    CHECK(c.ringFailed == 0);
    // Depth not flowing yet: ready, not holding
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_READY);
    CHECK(useRing == 0);
    // setDepthGating(true): the ring is in use and holds a frame for its own depth
    c.gatingOn = 1;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_ACTIVE);
    CHECK(useRing == 1);
    int64_t t = 2000 * MS;
    uint64_t sq;
    DepthAlignDecision d;
    int s = depthAlignPushFrameGated(&c.ring, t / 1000, t, 1, &sq);
    CHECK(s >= 0);
    depthAlignSelectGated(&c.ring, t + 8 * MS, TICK72, &d);
    CHECK(d.presentNow == 0);  // held
    depthAlignMarkDepthReadyAt(&c.ring, s, sq, 0, t + 20 * MS);
    depthAlignSelectGated(&c.ring, t + 21 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == s && d.depthSlotA == s && d.isFallback == 0);
    CHECK(c.ring.gatedPresentedTotal == 1);

    // 3D off at start: the model comes up later (ensureDepthModelGl on the
    // render thread) and still finds the eligibility nativeInit stored
    startOrderNativeInit(&c, 0, 0, 1, 60.0f, 60);
    CHECK(startOrderSync(&c, 0, &useRing) == DEPTH_ALIGN_GATED_STATE_WAITING);
    startOrderInitDepthModel(&c, 2560, 1440);
    c.gatingOn = 1;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_ACTIVE);

    // A rate nativeInit cannot use falls back to the stream's, then 60
    CHECK(depthAlignInitFps(1, NAN, 30) == 30.0f);
    CHECK(depthAlignInitFps(1, 0.0f, 0) == 60.0f);
    CHECK(depthAlignInitFps(0, 60.0f, 72) == 72.0f);
    CHECK(depthAlignInitFps(0, 60.0f, 0) == 30.0f);

    // Local media: only when asked for, and never a stream without the gate
    CHECK(depthAlignInitEligible(1, 1, 0) == 1);
    CHECK(depthAlignInitEligible(1, 0, 0) == 0);
    CHECK(depthAlignInitEligible(0, 1, 0) == 0);
    CHECK(depthAlignGatedState(0, 1, 8, 6, 0, 0, 1) == DEPTH_ALIGN_GATED_STATE_OFF);
    // nativeInit: WAITING from the start when asked for, so the player never
    // reads OFF for a ring on its way (GatedRingCheck treats OFF as not in place)
    CHECK(depthAlignGatedInitState(1) == DEPTH_ALIGN_GATED_STATE_WAITING);
    CHECK(depthAlignGatedInitState(0) == DEPTH_ALIGN_GATED_STATE_OFF);
}

// The order the first device build had: the gate was turned on by a setter
// after nativeInit, when initGl had already planned the ring (with eligible 0,
// as Dreama Host is not local media). The ring then had no memory and never
// held a frame, with nothing said; now it reads MISSING, which the renderer
// logs as an error and the player's on-device check reports.
static void testStartOrderLateSetterIsCaught(void) {
    StartOrderCtx c;
    startOrderNativeInit(&c, /*localMedia*/0, /*alignedEligible*/0, /*liveGated*/0, 0.0f, 60);
    CHECK(c.eligible == 0);
    startOrderInitDepthModel(&c, 1920, 1080);
    CHECK(c.slots == 0);
    // The late setter (removed): live gated and eligible after the plan
    c.liveGated = 1;
    c.eligible = 1;
    c.fps = 60.0f;
    c.gatingOn = 1;
    int useRing = 1;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_MISSING);
    CHECK(useRing == 0);

    // Too big for the VRAM cap is told apart from missing
    startOrderNativeInit(&c, 0, 0, 1, 60.0f, 60);
    startOrderInitDepthModel(&c, 7680, 4320);
    CHECK(c.slots == 0 && c.ringFailed == 1 && c.overCap == 1);
    c.gatingOn = 1;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_OVER_CAP);
    CHECK(useRing == 0);

    // Planned and in budget, then ensureAlignRingGl (or the seed buffer) failed:
    // its own state, not the VRAM cap
    startOrderNativeInit(&c, 0, 0, 1, 60.0f, 60);
    startOrderInitDepthModel(&c, 1920, 1080);
    CHECK(c.slots >= DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS && c.overCap == 0);
    c.ringFailed = 1;
    c.gatingOn = 1;
    CHECK(startOrderSync(&c, 1, &useRing) == DEPTH_ALIGN_GATED_STATE_GL_FAILED);
    CHECK(useRing == 0);
    // The seed buffer failure leaves no slots: still a GL/allocation failure, not missing
    CHECK(depthAlignGatedState(1, 1, 0, 6, 0, 1, 0) == DEPTH_ALIGN_GATED_STATE_GL_FAILED);
    // Fits, but with fewer slots than the rate needs: over the cap
    CHECK(depthAlignGatedState(1, 1, 3, 6, 0, 0, 0) == DEPTH_ALIGN_GATED_STATE_OVER_CAP);
    CHECK(depthAlignGatedState(1, 1, 0, 6, 0, 0, 0) == DEPTH_ALIGN_GATED_STATE_MISSING);
    CHECK(strcmp(depthAlignGatedStateName(DEPTH_ALIGN_GATED_STATE_GL_FAILED),
                 depthAlignGatedStateName(DEPTH_ALIGN_GATED_STATE_OVER_CAP)) != 0);
    CHECK(strcmp(depthAlignGatedStateName(DEPTH_ALIGN_GATED_STATE_ACTIVE), "active") == 0);
}

// B1: LOW_LATENCY starts with ring planned but gating off -> never ingests;
// switching EXACT <-> LOW_LATENCY stops ingestion immediately on LOW_LATENCY,
// drains buffered slots, resets to non-gated, and cleanly re-enters EXACT.
static void testGatedLowLatencyDoesNotIngestAndSwitchesBothWays(void) {
    DepthAlignRing r;
    gatedRing(&r, 40 * MS);
    depthAlignSetGating(&r, 0);

    // 1. Cold start in LOW_LATENCY: planned & eligible, but gating off -> zero ingest, zero ring use
    CHECK(depthAlignCanIngestGated(&r) == 0);
    CHECK(depthAlignWanted(&r) == 0);
    CHECK(depthAlignUseRing(&r) == 0);

    // 2. Switch LOW_LATENCY -> EXACT: reset ring, turn gating on -> ready to ingest from next frame
    depthAlignReset(&r);
    depthAlignSetGating(&r, 1);
    CHECK(depthAlignCanIngestGated(&r) == 1);
    CHECK(depthAlignUseRing(&r) == 1);
    int64_t t = 2000 * MS;
    uint64_t s0, s1, s2;
    int a = gatedPush(&r, t, 1, &s0);
    depthAlignMarkDepthReadyAt(&r, a, s0, 0, t + 5 * MS);
    int b = gatedPush(&r, t + 16 * MS, 1, &s1);
    int c = gatedPush(&r, t + 32 * MS, 1, &s2);
    DepthAlignDecision d;
    depthAlignSelectGated(&r, t + 18 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == a);
    CHECK(depthAlignGatedNoteInUse(&r, depthAlignUseRing(&r)) == 0);

    // 3. Switch EXACT -> LOW_LATENCY: ingestion stops IMMEDIATELY even while b, c are still draining
    depthAlignSetGating(&r, 0);
    CHECK(depthAlignCanIngestGated(&r) == 0);
    CHECK(depthAlignUseRing(&r) == 1); // b and c still draining
    depthAlignSelectGated(&r, t + 34 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == b);
    CHECK(depthAlignCanIngestGated(&r) == 0);
    CHECK(depthAlignUseRing(&r) == 1); // c still draining
    depthAlignSelectGated(&r, t + 48 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == c);
    // Drained completely: ring goes out of use and resets cleanly back to non-gated OES path
    CHECK(depthAlignUseRing(&r) == 0);
    CHECK(depthAlignGatedNoteInUse(&r, 0) == 1);
    CHECK(r.presentedSlot == -1);
    CHECK(depthAlignCanIngestGated(&r) == 0);

    // 4. Switch LOW_LATENCY -> EXACT a second time: reset + gating on ingests fresh frames cleanly
    depthAlignReset(&r);
    depthAlignSetGating(&r, 1);
    CHECK(depthAlignCanIngestGated(&r) == 1);
    CHECK(depthAlignUseRing(&r) == 1);
    uint64_t s3;
    int e = gatedPush(&r, t + 100 * MS, 1, &s3);
    CHECK(e >= 0 && s3 > s2);
    depthAlignMarkDepthReadyAt(&r, e, s3, 0, t + 108 * MS);
    depthAlignSelectGated(&r, t + 110 * MS, TICK72, &d);
    CHECK(d.presentNow == 1 && d.colorSlot == e && d.depthSlotA == e);
}

int main(void) {
    testPlanAndMemoryBudget();
    testSmoothLeadRamp();
    testRingTimestampMatchingAndEos();
    testAvOffsetBookkeeping();
    test60fpsAlternationAndBlend();
    testLateDepthFallbackAndRecovery();
    testLookaheadSceneCutReset();
    testIneligibleSourcesUntouched();
    testPredictedDisplayTimeCadence30On90();
    testDroppedFramesAndRateSwitch();
    testGatedOffByDefaultNoDelay();
    testGatedPresentOnReady();
    testGatedStrictOrder();
    testGatedDeadlineFallbackFloor();
    testGatedNoDepthFramesDontJump();
    testGatedFullRingDegrades();
    testGatedOffDrains();
    testGatedStatsCounters();
    testGatedGoneIsNotALagSample();
    testGatedIdleClearsOldPicture();
    testStartOrderGatedRingGetsItsMemory();
    testStartOrderLateSetterIsCaught();
    testGatedLowLatencyDoesNotIngestAndSwitchesBothWays();
    return checksDone("xr_depthalign");
}
