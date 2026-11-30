// Dreama Host's 逐帧 depth measured through the renderer's own live gated ring
// (xr_depthalign.c), in the headset's start order and loop order
// (gated_replay.c): synthetic arrivals with known answers, then the arrivals
// recorded from a real Mac host (data/, written by DreamaHostAppInteropTest
// with DREAMA_INTEROP_TRACE_OUT).

#define GATED_REPLAY_NO_MAIN
#include "gated_replay.c"

#include "check.h"

#define TICK_72HZ ((int64_t)llround(1e9 / 72.0))
#define DECODE_NS (6 * REPLAY_MS)

static ReplayTrace synth;

// n frames at fps; every everyDepth-th announces a depth that comes lagMs
// after the frame (never, for every missEvery-th announced one when > 0)
static void synthTrace(int w, int h, int fps, int n, int everyDepth, double lagMs, int missEvery) {
    memset(&synth, 0, sizeof(synth));
    synth.width = w;
    synth.height = h;
    synth.fps = fps;
    synth.depthW = 518;
    synth.depthH = 294;
    synth.depthFps = fps / everyDepth;
    int announced = 0;
    for (int i = 0; i < n; i++) {
        ReplayFrame* f = &synth.frames[synth.count++];
        f->frameId = i;
        f->arrivalNs = (int64_t)llround(i * 1e9 / fps);
        f->hasDepth = (i % everyDepth) == 0;
        f->depthNs = -1;
        if (f->hasDepth) {
            announced++;
            if (missEvery <= 0 || announced % missEvery != 0) {
                f->depthNs = f->arrivalNs + (int64_t)llround(lagMs * 1e6);
            }
        }
    }
}

static void testDepthRightBehindIsNeverAFallback(void) {
    synthTrace(1920, 1080, 60, 600, 1, 4.0, 0);
    ReplayResult r;
    CHECK(replayRun(&synth, TICK_72HZ, DECODE_NS, 1, &r));
    CHECK(r.slots >= DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS);
    CHECK(r.presented >= 590);
    CHECK(r.fallback == 0);
    CHECK(r.between == 0);
    CHECK(r.forced == 0);
    // Here by the latch: its map is made in the next loop, which still counts as exact
    CHECK(r.exact >= 590);
    CHECK(r.holdP95Ms <= 30);
    CHECK(r.meanPictureDelayMs <= 2.0 * TICK_72HZ / 1e6);
    replayPrint("synthetic, depth 4 ms behind", &synth, &r);
}

static void testLateDepthIsHeldForNotSkipped(void) {
    synthTrace(1920, 1080, 60, 600, 1, 30.0, 0);
    ReplayResult r;
    CHECK(replayRun(&synth, TICK_72HZ, DECODE_NS, 1, &r));
    CHECK(r.presented >= 590);
    // The first frames wait under the 2-frame starting bound; then the bound follows the lag
    CHECK(r.fallback <= 15);
    CHECK(r.held >= 500);
    CHECK(r.holdP50Ms >= 15 && r.holdP50Ms <= 45);
    CHECK(r.finalBoundMs >= 30.0 && r.finalBoundMs <= 60.0);
    CHECK(r.finalHoldEwmaMs >= 15.0 && r.finalHoldEwmaMs <= 50.0);
    replayPrint("synthetic, depth 30 ms behind", &synth, &r);
}

static void testMissingDepthFallsBackAndBetweenFramesCount(void) {
    // Every other frame announces a depth; every 10th of those never comes
    synthTrace(1920, 1080, 60, 600, 2, 8.0, 10);
    ReplayResult r;
    CHECK(replayRun(&synth, TICK_72HZ, DECODE_NS, 1, &r));
    CHECK(r.presented >= 590);
    CHECK(r.between >= 280 && r.between <= 300);
    CHECK(r.fallback >= 25 && r.fallback <= 35);
    CHECK(r.forced == 0);
    replayPrint("synthetic, every 10th depth lost", &synth, &r);
}

static void testTooLargeForTheRingIsNotRun(void) {
    synthTrace(7680, 4320, 60, 60, 1, 10.0, 0);
    ReplayResult r;
    CHECK(!replayRun(&synth, TICK_72HZ, DECODE_NS, 1, &r));
}

// The arrivals of a real stream from the Mac host (its default mode, depth
// for about 2 frames in 3), replayed at the headset's 72 Hz
static void testRecordedMacStream(const char* path) {
    static ReplayTrace t;
    if (!replayLoad(path, &t)) {
        fprintf(stderr, "%s: missing (record it: DREAMA_INTEROP_TRACE_OUT, DreamaHostAppInteropTest)\n", path);
        CHECK(0);
        return;
    }
    CHECK(t.width > 0 && t.height > 0 && t.fps > 0);
    // The header carries the depth rate the trace really has (not the Mac's cap, 0 = none)
    {
        int64_t first = t.frames[0].arrivalNs, last = t.frames[t.count - 1].arrivalNs;
        double measured = last > first ? t.depthMaps * 1e9 / (double)(last - first) : 0.0;
        CHECK(t.depthFps > 0);
        CHECK(fabs(t.depthFps - measured) <= 1.0);
    }
    ReplayResult r;
    CHECK(replayRun(&t, TICK_72HZ, DECODE_NS, 1, &r));
    CHECK(r.slots >= DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS);
    CHECK(r.spanMs >= 5000);
    CHECK(r.presented >= r.frames * 9 / 10 - r.latchLost);
    CHECK(r.fallback <= r.announced / 10);
    CHECK(r.held + r.exact >= r.announced * 9 / 10);
    CHECK(r.forced == 0);
    CHECK(r.holdP95Ms <= 60);
    CHECK(r.finalBoundMs <= 60.0 + 1e-6);
    // The sound follows the picture's hold
    CHECK(fabs(r.finalHoldEwmaMs - r.meanPictureDelayMs) <= 10.0);
    replayPrint("recorded Mac stream", &t, &r);

    // How much rides on the headset turning a Mac depth into a map within one
    // loop: at 2 loops most frames still get their own depth; at 3 the lag
    // passes the 60 ms cap and most fall back after the full wait. Either
    // way every frame is shown, in order, and none waits past the cap.
    for (int ready = 2; ready <= 3; ready++) {
        ReplayResult slow;
        CHECK(replayRun(&t, TICK_72HZ, DECODE_NS, ready, &slow));
        CHECK(slow.presented >= slow.frames * 9 / 10 - slow.latchLost);
        CHECK(slow.forced == 0);
        CHECK(slow.holdP95Ms <= 60 + (int)(TICK_72HZ / REPLAY_MS));
        if (ready == 2) {
            CHECK(slow.fallback <= slow.announced / 10);
        }
        char label[64];
        snprintf(label, sizeof(label), "recorded Mac stream, map ready +%d loops", ready);
        replayPrint(label, &t, &slow);
    }
}

int main(void) {
    testDepthRightBehindIsNeverAFallback();
    testLateDepthIsHeldForNotSkipped();
    testMissingDepthFallsBackAndBetweenFramesCount();
    testTooLargeForTheRingIsNotRun();
    testRecordedMacStream("data/dreama_host_1080p60.trace");
    return checksDone("gated_replay");
}
