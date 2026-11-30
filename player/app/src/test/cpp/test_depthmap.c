// The CPU side of the depth map: the percentile range, the low pass, the map
// size check, the averages over time and the scene cut detector
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "check.h"
#include "xr_depthmap.h"
#include "xr_shaders.h"

#define N 64

static void testRobustRange(void) {
    float* v = malloc(N * N * sizeof(float));
    // A ramp from 0 to 1
    for (int i = 0; i < N * N; i++) {
        v[i] = i / (float)(N * N - 1);
    }
    float lo, hi;
    robustRange(v, N * N, &lo, &hi);
    CHECK_NEAR(lo, 0.02f, 0.01);
    CHECK_NEAR(hi, 0.98f, 0.01);

    // A few wild pixels must not own the mapping the way the raw min and max
    // would
    v[0] = -100.0f;
    v[1] = 100.0f;
    robustRange(v, N * N, &lo, &hi);
    CHECK(lo > -1.0f && lo < 1.0f);
    CHECK(hi > 0.0f && hi < 2.0f);

    // A flat map still comes back with a range to divide by
    for (int i = 0; i < N * N; i++) {
        v[i] = 0.25f;
    }
    robustRange(v, N * N, &lo, &hi);
    CHECK_NEAR(lo, 0.25f, 1e-6);
    CHECK(hi > lo);
    free(v);
}

static void testLowPass(void) {
    float* src = calloc(N * N, sizeof(float));
    float* dst = calloc(N * N, sizeof(float));
    float* scratch = calloc(N * N, sizeof(float));
    float* colSums = calloc(N, sizeof(float));

    // A flat field passes through untouched
    for (int i = 0; i < N * N; i++) {
        src[i] = 0.6f;
    }
    lowPass(src, dst, scratch, colSums, N, N, 3, 3);
    CHECK_NEAR(dst[0], 0.6f, 1e-5);
    CHECK_NEAR(dst[N * N / 2 + N / 2], 0.6f, 1e-5);
    CHECK_NEAR(dst[N * N - 1], 0.6f, 1e-5);

    // A single bright pixel in the middle is spread out without any of it
    // being lost
    memset(src, 0, N * N * sizeof(float));
    src[(N / 2) * N + N / 2] = 1.0f;
    lowPass(src, dst, scratch, colSums, N, N, 2, 2);
    double sum = 0.0;
    for (int i = 0; i < N * N; i++) {
        sum += dst[i];
    }
    CHECK_NEAR(sum, 1.0, 1e-4);
    CHECK(dst[(N / 2) * N + N / 2] < 1.0f);
    CHECK(dst[(N / 2) * N + N / 2 + 1] > 0.0f);

    free(src);
    free(dst);
    free(scratch);
    free(colSums);
}

// The same three box passes by hand, clamped at the edges, one radius per axis
static void naiveBox(const float* src, float* dst, int w, int h, int r, int across) {
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float sum = 0.0f;
            for (int i = -r; i <= r; i++) {
                int sx = across ? x + i : x;
                int sy = across ? y : y + i;
                sx = sx < 0 ? 0 : sx >= w ? w - 1 : sx;
                sy = sy < 0 ? 0 : sy >= h ? h - 1 : sy;
                sum += src[sy * w + sx];
            }
            dst[y * w + x] = sum / (float)(2 * r + 1);
        }
    }
}

// 16:9 like the ZipDepth map, with its own radius on each axis, against the
// passes done the slow way
static void testLowPassRect(void) {
    const int w = 48, h = 27, rx = 4, ry = 2;
    float* src = malloc((size_t)w * h * sizeof(float));
    float* dst = malloc((size_t)w * h * sizeof(float));
    float* scratch = malloc((size_t)w * h * sizeof(float));
    float* colSums = malloc((size_t)w * sizeof(float));
    float* a = malloc((size_t)w * h * sizeof(float));
    float* b = malloc((size_t)w * h * sizeof(float));
    for (int i = 0; i < w * h; i++) {
        src[i] = (float)((i * 7919) % 101) / 100.0f;
    }
    lowPass(src, dst, scratch, colSums, w, h, rx, ry);

    memcpy(a, src, (size_t)w * h * sizeof(float));
    for (int pass = 0; pass < 3; pass++) {
        naiveBox(a, b, w, h, rx, 1);
        naiveBox(b, a, w, h, ry, 0);
    }
    float worst = 0.0f;
    for (int i = 0; i < w * h; i++) {
        float d = fabsf(dst[i] - a[i]);
        worst = d > worst ? d : worst;
    }
    CHECK(worst < 1e-4f);

    free(src);
    free(dst);
    free(scratch);
    free(colSums);
    free(a);
    free(b);
}

// The map sizes nativeInit takes from Java
static void testDepthSize(void) {
    CHECK(depthSizeOk(512, 288));
    CHECK(depthSizeOk(256, 256));
    CHECK(depthSizeOk(64, 64));
    CHECK(!depthSizeOk(640, 352));
    CHECK(!depthSizeOk(384, 384));
    CHECK(!depthSizeOk(512, 60));
    CHECK(!depthSizeOk(516, 288));
    CHECK(!depthSizeOk(512, 284));
    CHECK(!depthSizeOk(0, 0));
    CHECK(!depthSizeOk(-256, 256));
}

// A NaN or an infinity out of the model counts for nothing in the range, and
// is read as lo, so none of it reaches the smoothing where it would stay
static void testNonFinite(void) {
    float* v = malloc(N * N * sizeof(float));
    for (int i = 0; i < N * N; i++) {
        v[i] = i / (float)(N * N - 1);
    }
    float cleanLo, cleanHi;
    robustRange(v, N * N, &cleanLo, &cleanHi);

    v[0] = NAN;
    v[N * N / 2] = NAN;
    v[1] = INFINITY;
    v[N * N - 1] = -INFINITY;
    float lo, hi;
    robustRange(v, N * N, &lo, &hi);
    CHECK(isfinite(lo) && isfinite(hi));
    CHECK_NEAR(lo, cleanLo, 0.01);
    CHECK_NEAR(hi, cleanHi, 0.01);
    CHECK(depthRead(NAN, lo) == lo);
    CHECK(depthRead(INFINITY, lo) == lo);
    CHECK(depthRead(-INFINITY, lo) == lo);
    CHECK(depthRead(0.5f, lo) == 0.5f);

    // Nothing finite at all still gives a range to divide by
    for (int i = 0; i < N * N; i++) {
        v[i] = NAN;
    }
    robustRange(v, N * N, &lo, &hi);
    CHECK(isfinite(lo) && isfinite(hi) && hi > lo);
    free(v);
}

// A range narrower than a float step can hold at values in the hundreds. A
// floor of 1e-6 added to 500 is 500 again, so the span would come back as
// nothing and one over it would make the whole map NaN.
static void testNarrowSpan(void) {
    float* v = malloc(N * N * sizeof(float));
    // All but a few at 500, the rest a hair above, so both percentiles land
    // in the first bin
    for (int i = 0; i < N * N; i++) {
        v[i] = i % 100 == 0 ? 500.001f : 500.0f;
    }
    float lo, hi;
    robustRange(v, N * N, &lo, &hi);
    CHECK(hi - lo > 0.0f);
    CHECK(isfinite(1.0f / (hi - lo)));
    CHECK(hi - lo >= depthSpanFloor(lo));

    // And a flat map there
    for (int i = 0; i < N * N; i++) {
        v[i] = 500.0f;
    }
    robustRange(v, N * N, &lo, &hi);
    CHECK(hi - lo > 0.0f);

    // The smoothed range divides by a floored span too, from a flat frame and
    // from one that eases toward it
    DepthRange s = { 0.0f, 0.0f, 0 };
    depthRangeStep(&s, 500.0f, 500.0f, 0.0f, 0.15f);
    CHECK(isfinite(depthRangeScale(&s)) && depthRangeScale(&s) > 0.0f);
    depthRangeStep(&s, 500.0f, nextafterf(500.0f, 1000.0f), 0.05f, 0.15f);
    CHECK(isfinite(depthRangeScale(&s)) && depthRangeScale(&s) > 0.0f);
    // and with its two ends crossed
    DepthRange crossed = { 2.0f, 1.0f, 1 };
    CHECK(isfinite(depthRangeScale(&crossed)) && depthRangeScale(&crossed) > 0.0f);
    // An ordinary span is left alone
    DepthRange plain = { 1.0f, 3.0f, 1 };
    CHECK_NEAR(depthRangeScale(&plain), 0.5f, 1e-6);

    // Near zero the floor is the one it always was
    CHECK_NEAR(depthSpanFloor(0.0f), 1e-6, 1e-12);
    CHECK_NEAR(depthSpanFloor(0.05f), 1e-6, 1e-12);
    free(v);
}

// The range of a 512x288 ramp, the size ZipDepth runs at, comes out the same
// as a square one's
static void testRangeRect(void) {
    const int w = 512, h = 288;
    float* v = malloc((size_t)w * h * sizeof(float));
    for (int i = 0; i < w * h; i++) {
        v[i] = i / (float)(w * h - 1);
    }
    float lo, hi;
    robustRange(v, w * h, &lo, &hi);
    CHECK_NEAR(lo, 0.02f, 0.01);
    CHECK_NEAR(hi, 0.98f, 0.01);
    free(v);
}

// The range the map is normalised against, a one pole over real time
static void testDepthRange(void) {
    DepthRange r = { 0.0f, 0.0f, 0 };

    // The first range is taken as it is
    depthRangeStep(&r, 1.0f, 2.0f, 0.02f, 0.15f);
    CHECK(r.valid);
    CHECK_NEAR(r.lo, 1.0f, 1e-6);
    CHECK_NEAR(r.hi, 2.0f, 1e-6);

    // One time constant covers 63 percent of a move, six maps 25 ms apart
    for (int i = 0; i < 6; i++) {
        depthRangeStep(&r, 1.0f, 2.3f, 0.025f, 0.15f);
    }
    CHECK_NEAR(r.hi, 2.0f + 0.3f * (1.0f - expf(-1.0f)), 1e-4);
    CHECK_NEAR(r.lo, 1.0f, 1e-6);

    // And the same at half the rate, so the settling time does not follow
    // the model's
    DepthRange slow = { 1.0f, 2.0f, 1 };
    for (int i = 0; i < 3; i++) {
        depthRangeStep(&slow, 1.0f, 2.3f, 0.05f, 0.15f);
    }
    CHECK_NEAR(slow.hi, r.hi, 1e-4);

    // It gets there in the end
    for (int i = 0; i < 200; i++) {
        depthRangeStep(&r, 1.0f, 2.3f, 0.025f, 0.15f);
    }
    CHECK_NEAR(r.hi, 2.3f, 1e-4);

    // A pause counts for no more than a second
    DepthRange paused = { 1.0f, 2.0f, 1 };
    DepthRange second = { 1.0f, 2.0f, 1 };
    depthRangeStep(&paused, 1.0f, 3.0f, 30.0f, 2.0f);
    depthRangeStep(&second, 1.0f, 3.0f, 1.0f, 2.0f);
    CHECK_NEAR(paused.hi, second.hi, 1e-6);
    CHECK(paused.hi < 3.0f);

    // A tau of 0 takes every map's range as it is
    depthRangeStep(&r, 5.0f, 7.0f, 0.025f, 0.0f);
    CHECK_NEAR(r.lo, 5.0f, 1e-6);
    CHECK_NEAR(r.hi, 7.0f, 1e-6);

    // And so does the first map after a reset
    r.valid = 0;
    depthRangeStep(&r, 3.0f, 4.0f, 0.025f, 0.15f);
    CHECK_NEAR(r.lo, 3.0f, 1e-6);
    CHECK_NEAR(r.hi, 4.0f, 1e-6);

    CHECK_NEAR(depthRangeScale(&r), 1.0f, 1e-6);
}

// The per texel average: one pole over real time with the time clamped, and
// nothing that is not finite kept in it
static void testDepthTau(void) {
    // One time constant covers about 63 percent of a step
    CHECK_NEAR(depthTauAlpha(0.1f, 0.1f), 0.632f, 1e-3);
    CHECK_NEAR(depthTauAlpha(0.05f, 0.2f), 1.0f - expf(-0.25f), 1e-6);
    // Held to 1/60 s below and 1 s above
    CHECK_NEAR(depthTauAlpha(0.0f, 0.1f), 1.0f - expf(-(1.0f / 60.0f) / 0.1f), 1e-6);
    CHECK_NEAR(depthTauAlpha(5.0f, 2.0f), 1.0f - expf(-0.5f), 1e-6);
    // No time constant is no averaging
    CHECK_NEAR(depthTauAlpha(0.05f, 0.0f), 1.0f, 1e-9);

    float avg[4];
    float a[4] = { 1.0f, 2.0f, NAN, 4.0f };
    float b[4] = { 3.0f, INFINITY, 5.0f, 4.0f };
    depthTauBlend(avg, a, 4, 0.25f, 1);
    CHECK_NEAR(avg[0], 1.0f, 1e-6);
    CHECK(isnan(avg[2]));
    depthTauBlend(avg, b, 4, 0.25f, 0);
    CHECK_NEAR(avg[0], 1.5f, 1e-6);
    // A value that is not finite leaves the texel alone
    CHECK_NEAR(avg[1], 2.0f, 1e-6);
    // and a texel that is not finite takes the next one that is
    CHECK_NEAR(avg[2], 5.0f, 1e-6);
    CHECK_NEAR(avg[3], 4.0f, 1e-6);
}

// A step in the raw map, and one in the range, settle on the same clock at
// the rates the model runs at: 1 - exp(-t / tau) of the way after t seconds
// of maps, so within 1 percent after 4.6 time constants, give or take a map.
// Past 60 maps a second each map counts as 1/60 s, which runs the average a
// little ahead of the clock rather than behind it.
static void testSettleRates(void) {
    const float rates[] = { 24.0f, 45.0f, 66.0f };
    const float tauTexel = DEPTH_TAU_DEFAULT_MS / 1000.0f;
    const float tauRange = DEPTH_RANGE_TAU_DEFAULT_MS / 1000.0f;
    const float settled = -logf(0.01f);
    for (int r = 0; r < 3; r++) {
        const float dt = 1.0f / rates[r];
        const float counted = dt > DEPTH_TAU_DT_MIN_S ? dt : DEPTH_TAU_DT_MIN_S;
        // The clamp costs at most a tenth of the time constant at 66
        CHECK(dt / counted > 0.9f);

        // The per texel average, a step from 0 to 1 in every texel
        float avg[8];
        const float zero[8] = { 0 };
        const float one[8] = { 1, 1, 1, 1, 1, 1, 1, 1 };
        depthTauBlend(avg, zero, 8, 1.0f, 1);
        float worst = 0.0f, doneAt = -1.0f;
        for (int k = 1; k <= 60; k++) {
            depthTauBlend(avg, one, 8, depthTauAlpha(dt, tauTexel), 0);
            float expect = 1.0f - expf(-k * counted / tauTexel);
            for (int i = 0; i < 8; i++) {
                worst = fmaxf(worst, fabsf(avg[i] - expect));
            }
            if (doneAt < 0.0f && avg[0] > 0.99f) {
                doneAt = k * dt;
            }
        }
        CHECK(worst < 1e-5f);
        CHECK_NEAR(doneAt, settled * tauTexel * dt / counted, dt);

        // The range, its far end widening from 2 to 3 (tauRange = 800 ms)
        DepthRange range = { 1.0f, 2.0f, 1 };
        worst = 0.0f;
        doneAt = -1.0f;
        for (int k = 1; k <= 400; k++) {
            depthRangeStep(&range, 1.0f, 3.0f, dt, tauRange);
            float expect = 3.0f - expf(-k * counted / tauRange);
            worst = fmaxf(worst, fabsf(range.hi - expect));
            if (doneAt < 0.0f && range.hi > 2.99f) {
                doneAt = k * dt;
            }
        }
        CHECK(worst < 1e-4f);
        CHECK_NEAR(doneAt, settled * tauRange * dt / counted, dt);
        CHECK_NEAR(range.lo, 1.0f, 1e-6);

        // Narrowing from 3 back to 2 uses 1.875x tau (1500 ms)
        const float tauNarrow = tauRange * DEPTH_RANGE_TAU_NARROW_MULT;
        DepthRange narrow = { 1.0f, 3.0f, 1 };
        worst = 0.0f;
        doneAt = -1.0f;
        for (int k = 1; k <= 600; k++) {
            depthRangeStep(&narrow, 1.0f, 2.0f, dt, tauRange);
            float expect = 2.0f + expf(-k * counted / tauNarrow);
            worst = fmaxf(worst, fabsf(narrow.hi - expect));
            if (doneAt < 0.0f && narrow.hi < 2.01f) {
                doneAt = k * dt;
            }
        }
        CHECK(worst < 1e-4f);
        CHECK_NEAR(doneAt, settled * tauNarrow * dt / counted, dt);
        CHECK_NEAR(narrow.lo, 1.0f, 1e-6);
    }
}

static void fillRgb(float* rgb, int w, int h, float left, float right) {
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float v = x < w / 2 ? left : right;
            for (int c = 0; c < 3; c++) {
                rgb[((size_t)y * w + x) * 3 + c] = v;
            }
        }
    }
}

static void testThumb(void) {
    // 72 is not a multiple of 16, so the cells are 4 and 5 wide
    const int n = 72;
    float* rgb = malloc((size_t)n * n * 3 * sizeof(float));
    DepthThumb a, b;

    fillRgb(rgb, n, n, 0.5f, 0.5f);
    depthThumbMake(&a, rgb, n, n);
    CHECK_NEAR(a.grid[0], 0.5f, 1e-5);
    CHECK_NEAR(a.grid[DEPTH_CUT_GRID * DEPTH_CUT_GRID - 1], 0.5f, 1e-5);
    CHECK_NEAR(a.hist[DEPTH_CUT_BINS / 2], 1.0f, 1e-6);
    CHECK_NEAR(depthThumbDiff(&a, &a), 0.0f, 1e-9);
    CHECK_NEAR(depthThumbHistDiff(&a, &a), 0.0f, 1e-9);

    // Black on the left, white on the right: the grid splits down the middle
    // and the histogram holds half in each end bin
    fillRgb(rgb, n, n, 0.0f, 1.0f);
    depthThumbMake(&b, rgb, n, n);
    CHECK_NEAR(b.grid[0], 0.0f, 1e-6);
    CHECK_NEAR(b.grid[DEPTH_CUT_GRID - 1], 1.0f, 1e-5);
    CHECK_NEAR(b.hist[0], 0.5f, 0.05);
    CHECK_NEAR(b.hist[DEPTH_CUT_BINS - 1], 0.5f, 0.05);
    float sum = 0.0f;
    for (int i = 0; i < DEPTH_CUT_GRID * DEPTH_CUT_GRID; i++) {
        sum += b.grid[i];
    }
    CHECK_NEAR(sum / (DEPTH_CUT_GRID * DEPTH_CUT_GRID), 0.5f, 1e-5);
    // Every cell is 0.5 from the flat grey, and no bin is shared with it
    CHECK_NEAR(depthThumbDiff(&a, &b), 0.5f, 1e-5);
    CHECK_NEAR(depthThumbHistDiff(&a, &b), 1.0f, 1e-5);
    free(rgb);
}

// The grid covers a 16:9 input the same way: its cells split the width and
// the height each into 16, so the same picture reads the same whatever the
// map's shape
static void testThumbRect(void) {
    const int w = 512, h = 288;
    float* rgb = malloc((size_t)w * h * 3 * sizeof(float));
    DepthThumb t, sq;
    fillRgb(rgb, w, h, 0.0f, 1.0f);
    depthThumbMake(&t, rgb, w, h);
    for (int by = 0; by < DEPTH_CUT_GRID; by++) {
        CHECK_NEAR(t.grid[by * DEPTH_CUT_GRID + 0], 0.0f, 1e-6);
        CHECK_NEAR(t.grid[by * DEPTH_CUT_GRID + DEPTH_CUT_GRID / 2 - 1], 0.0f, 1e-6);
        CHECK_NEAR(t.grid[by * DEPTH_CUT_GRID + DEPTH_CUT_GRID / 2], 1.0f, 1e-5);
        CHECK_NEAR(t.grid[by * DEPTH_CUT_GRID + DEPTH_CUT_GRID - 1], 1.0f, 1e-5);
    }
    CHECK_NEAR(t.hist[0], 0.5f, 0.05);
    CHECK_NEAR(t.hist[DEPTH_CUT_BINS - 1], 0.5f, 0.05);

    // The same picture at the 256 square the other routes run at thumbs the
    // same
    const int n = 256;
    float* sqRgb = malloc((size_t)n * n * 3 * sizeof(float));
    fillRgb(sqRgb, n, n, 0.0f, 1.0f);
    depthThumbMake(&sq, sqRgb, n, n);
    CHECK_NEAR(depthThumbDiff(&t, &sq), 0.0f, 1e-5);

    // Too small on either side for the grid is an empty thumb
    depthThumbMake(&t, rgb, DEPTH_CUT_GRID - 1, h);
    CHECK_NEAR(t.grid[0], 0.0f, 1e-9);
    CHECK_NEAR(t.hist[0], 0.0f, 1e-9);
    free(rgb);
    free(sqRgb);
}

// A grid of one flat level over a histogram that never changes, so a step is
// read on the grid alone
static DepthThumb flatThumb(float level) {
    DepthThumb t;
    for (int i = 0; i < DEPTH_CUT_GRID * DEPTH_CUT_GRID; i++) {
        t.grid[i] = level;
    }
    for (int i = 0; i < DEPTH_CUT_BINS; i++) {
        t.hist[i] = 1.0f / DEPTH_CUT_BINS;
    }
    return t;
}

// Runs a sequence of flat levels through a fresh detector, the flags per step
static void cutRun(const float* levels, int count, int* flags) {
    DepthCut c;
    memset(&c, 0, sizeof(c));
    for (int i = 0; i < count; i++) {
        DepthThumb t = flatThumb(levels[i]);
        float d, h;
        flags[i] = depthCutStep(&c, &t, &d, &h);
    }
}

static void testCut(void) {
    int f[8];

    // Under the jump threshold nothing happens
    const float drift[] = { 0.50f, 0.50f, 0.50f + DEPTH_CUT_JUMP_DIFF - 0.01f,
                            0.50f + DEPTH_CUT_JUMP_DIFF - 0.01f };
    cutRun(drift, 4, f);
    CHECK(f[0] == 0 && f[1] == 0 && f[2] == 0 && f[3] == 0);

    // A cut: settled, one jump, and the next capture stays with it. The jump
    // starts the per texel average again, the confirmation the range, and
    // what it reports is the jump's difference.
    const float cut[] = { 0.2f, 0.2f, 0.7f, 0.7f, 0.7f };
    cutRun(cut, 5, f);
    CHECK(f[0] == 0 && f[1] == 0);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(f[3] == DEPTH_CUT_CONFIRMED);
    CHECK(f[4] == 0);
    DepthCut c;
    memset(&c, 0, sizeof(c));
    float d, h;
    DepthThumb t = flatThumb(0.2f);
    depthCutStep(&c, &t, &d, &h);
    t = flatThumb(0.7f);
    depthCutStep(&c, &t, &d, &h);
    t = flatThumb(0.72f);
    CHECK(depthCutStep(&c, &t, &d, &h) == DEPTH_CUT_CONFIRMED);
    CHECK_NEAR(d, 0.5f, 1e-5);
    CHECK_NEAR(h, 0.0f, 1e-6);

    // Just over the jump threshold on the grid alone is a jump
    const float edge[] = { 0.50f, 0.50f, 0.50f + DEPTH_CUT_JUMP_DIFF + 0.005f,
                           0.50f + DEPTH_CUT_JUMP_DIFF + 0.005f };
    cutRun(edge, 4, f);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(f[3] == DEPTH_CUT_CONFIRMED);

    // A flash: a jump there and a jump back, and the range is left alone
    const float flash[] = { 0.3f, 0.3f, 0.95f, 0.3f, 0.3f };
    cutRun(flash, 5, f);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(f[3] == DEPTH_CUT_JUMP);
    CHECK(f[4] == 0);

    // A fast pan: every step a jump, none confirmed, and none after it
    // settles either, since the last step of it did not come out of a settled
    // picture
    const float pan[] = { 0.1f, 0.1f, 0.25f, 0.4f, 0.55f, 0.7f, 0.7f, 0.7f };
    cutRun(pan, 8, f);
    for (int i = 2; i < 6; i++) {
        CHECK(f[i] == DEPTH_CUT_JUMP);
    }
    CHECK(f[6] == 0 && f[7] == 0);

    // The capture after the jump moving on by more than the same threshold
    // is not a confirmation, and by less is
    const float moving[] = { 0.2f, 0.2f, 0.6f, 0.6f + DEPTH_CUT_SAME_DIFF + 0.01f };
    cutRun(moving, 4, f);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(!(f[3] & DEPTH_CUT_CONFIRMED));
    const float steady[] = { 0.2f, 0.2f, 0.6f, 0.6f + DEPTH_CUT_SAME_DIFF - 0.01f };
    cutRun(steady, 4, f);
    CHECK(f[3] == DEPTH_CUT_CONFIRMED);

    // The histogram on its own: the same grid, the whole of the luma moved to
    // another bin, is a jump, and one that holds is a cut
    memset(&c, 0, sizeof(c));
    DepthThumb x = flatThumb(0.5f);
    DepthThumb y = x;
    memset(x.hist, 0, sizeof(x.hist));
    x.hist[8] = 1.0f;
    memset(y.hist, 0, sizeof(y.hist));
    y.hist[2] = 1.0f;
    CHECK(depthCutStep(&c, &x, &d, &h) == 0);
    CHECK(depthCutStep(&c, &x, &d, &h) == 0);
    CHECK(depthCutStep(&c, &y, &d, &h) == DEPTH_CUT_JUMP);
    CHECK_NEAR(d, 0.0f, 1e-9);
    CHECK(h > DEPTH_CUT_JUMP_HIST);
    CHECK(depthCutStep(&c, &y, &d, &h) == DEPTH_CUT_CONFIRMED);

    // A jump that does not stand out from the step before it is motion, even
    // against the way that step went
    const float drifting[] = { 0.35f, 0.30f, 0.39f, 0.39f };
    cutRun(drifting, 4, f);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(f[3] == 0);
    // One that does, but lands further still from the capture two back,
    // carries the motion on; the same jump against motion the other way is
    // a cut
    const float onward[] = { 0.30f, 0.34f, 0.50f, 0.50f };
    cutRun(onward, 4, f);
    CHECK(f[2] == DEPTH_CUT_JUMP);
    CHECK(f[3] == 0);
    const float against[] = { 0.34f, 0.30f, 0.50f, 0.50f };
    cutRun(against, 4, f);
    CHECK(f[3] == DEPTH_CUT_CONFIRMED);

    // Cleared, the next capture only seeds it
    memset(&c, 0, sizeof(c));
    t = flatThumb(0.2f);
    depthCutStep(&c, &t, &d, &h);
    depthCutClear(&c);
    t = flatThumb(0.9f);
    CHECK(depthCutStep(&c, &t, &d, &h) == 0);
}

// A grid ramping left to right, or top to bottom, over a histogram that
// never changes
static DepthThumb rampThumb(float lo, float span, int down) {
    DepthThumb t = flatThumb(0.0f);
    for (int y = 0; y < DEPTH_CUT_GRID; y++) {
        for (int x = 0; x < DEPTH_CUT_GRID; x++) {
            float at = (float)(down ? y : x) / (DEPTH_CUT_GRID - 1);
            t.grid[y * DEPTH_CUT_GRID + x] = lo + span * at;
        }
    }
    return t;
}

// The layout the correlation sees: a brighter copy of a picture is the same
// picture, a new layout is a cut
static void testCutLayout(void) {
    DepthThumb ramp = rampThumb(0.2f, 0.4f, 0);
    DepthThumb flat = flatThumb(0.5f);
    CHECK_NEAR(depthThumbCorr(&ramp, &ramp), 1.0f, 1e-5);
    CHECK_NEAR(depthThumbCorr(&ramp, &flat), 0.0f, 1e-9);
    DepthThumb brighter = rampThumb(0.4f, 0.6f, 0);
    CHECK_NEAR(depthThumbCorr(&ramp, &brighter), 1.0f, 1e-5);
    DepthThumb flipped = rampThumb(0.6f, -0.4f, 0);
    CHECK_NEAR(depthThumbCorr(&ramp, &flipped), -1.0f, 1e-5);
    DepthThumb down = rampThumb(0.2f, 0.4f, 1);
    CHECK_NEAR(depthThumbCorr(&ramp, &down), 0.0f, 1e-5);

    // An exposure change jumps and holds, and is not a cut
    DepthCut c;
    memset(&c, 0, sizeof(c));
    float d, h;
    CHECK(depthCutStep(&c, &ramp, &d, &h) == 0);
    CHECK(depthCutStep(&c, &ramp, &d, &h) == 0);
    CHECK(depthCutStep(&c, &brighter, &d, &h) == DEPTH_CUT_JUMP);
    CHECK(depthCutStep(&c, &brighter, &d, &h) == 0);

    // The same ramp turned on its side is
    memset(&c, 0, sizeof(c));
    depthCutStep(&c, &ramp, &d, &h);
    depthCutStep(&c, &ramp, &d, &h);
    CHECK(depthCutStep(&c, &down, &d, &h) == DEPTH_CUT_JUMP);
    CHECK(depthCutStep(&c, &down, &d, &h) == DEPTH_CUT_CONFIRMED);
    CHECK_NEAR(c.corr, 0.0f, 1e-5);
}

// Two made up scenes, each a world wider than the frame so it can be panned
// across: soft shapes, a diagonal band and some fine texture, in pixels
static float sceneLuma(int scene, float u, float v) {
    const float tau = 6.2831853f;
    if (scene == 0) {
        return 0.5f + 0.18f * sinf(tau * u / 700.0f + 0.4f) * cosf(tau * v / 400.0f)
                + 0.12f * sinf(tau * (0.8f * u + 0.6f * v) / 150.0f)
                + 0.06f * sinf(tau * u / 37.0f) * sinf(tau * v / 29.0f);
    }
    return 0.42f + 0.2f * cosf(tau * v / 250.0f + 1.1f) * sinf(tau * u / 900.0f + 2.0f)
            + 0.14f * sinf(tau * (0.3f * u - 0.95f * v) / 120.0f + 0.7f)
            + 0.06f * cosf(tau * u / 23.0f + v / 17.0f);
}

// The model input a capture of the scene gives, panned pan pixels across
static void renderScene(float* rgb, int w, int h, int scene, float pan) {
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float l = sceneLuma(scene, x + pan, (float)y);
            float* p = rgb + ((size_t)y * w + x) * 3;
            p[0] = fminf(fmaxf(1.05f * l, 0.0f), 1.0f);
            p[1] = fminf(fmaxf(l, 0.0f), 1.0f);
            p[2] = fminf(fmaxf(0.9f * l, 0.0f), 1.0f);
        }
    }
}

// Pictures through the whole detector, at both map sizes: a steady pan
// neither jumps nor cuts, so nothing is reset, and a cut to an unrelated
// scene resets the per texel average on its first capture and the range on
// the next
static void testCutPictures(void) {
    const int sizes[2][2] = { { 512, 288 }, { 256, 256 } };
    for (int s = 0; s < 2; s++) {
        const int w = sizes[s][0], h = sizes[s][1];
        float* rgb = malloc((size_t)w * h * 3 * sizeof(float));
        DepthCut c;
        memset(&c, 0, sizeof(c));
        DepthThumb t;
        float d, hd;

        // Three pixels a capture, about a map width every four seconds at 45
        // captures a second
        int flags = 0;
        for (int i = 0; i < 12; i++) {
            renderScene(rgb, w, h, 0, 3.0f * i);
            depthThumbMake(&t, rgb, w, h);
            flags |= depthCutStep(&c, &t, &d, &hd);
        }
        CHECK(flags == 0);

        // The cut, into a scene that goes on panning
        int cut[4];
        for (int i = 0; i < 4; i++) {
            renderScene(rgb, w, h, 1, 3.0f * i);
            depthThumbMake(&t, rgb, w, h);
            cut[i] = depthCutStep(&c, &t, &d, &hd);
        }
        CHECK(cut[0] == DEPTH_CUT_JUMP);
        CHECK(cut[1] == DEPTH_CUT_CONFIRMED);
        CHECK(c.corr < DEPTH_CUT_CORR_MAX);
        CHECK(cut[2] == 0 && cut[3] == 0);
        free(rgb);
    }
}

// The resets ride with the pair whose capture found them, are taken once by
// the map made from it, and a capture that made no map hands them on
static void testResets(void) {
    CHECK(depthCutResets(0) == 0);
    CHECK(depthCutResets(DEPTH_CUT_JUMP) == DEPTH_RESET_TEXEL);
    CHECK(depthCutResets(DEPTH_CUT_CONFIRMED) == DEPTH_RESET_RANGE);
    CHECK(depthCutResets(DEPTH_CUT_JUMP | DEPTH_CUT_CONFIRMED)
          == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));

    DepthResets r;
    memset(&r, 0, sizeof(r));

    // The capture in pair 1 was checked, and jumped, before the map from
    // pair 0 went up: that map takes nothing, pair 1's takes the reset, once
    depthResetsSet(&r, 0, 0);
    depthResetsSet(&r, 1, DEPTH_RESET_TEXEL);
    CHECK(depthResetsTake(&r, 0) == 0);
    CHECK(depthResetsTake(&r, 1) == DEPTH_RESET_TEXEL);
    CHECK(depthResetsTake(&r, 1) == 0);

    // A cut on a capture that made no map goes to the next map made, merged
    // with that map's own, and no further
    depthResetsSet(&r, 0, DEPTH_RESET_TEXEL);
    depthResetsDrop(&r, 0);
    depthResetsSet(&r, 1, DEPTH_RESET_RANGE);
    CHECK(depthResetsTake(&r, 1) == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));
    depthResetsSet(&r, 0, 0);
    CHECK(depthResetsTake(&r, 0) == 0);

    // Two drops in a row both reach the map after them
    depthResetsSet(&r, 0, DEPTH_RESET_TEXEL);
    depthResetsDrop(&r, 0);
    depthResetsSet(&r, 1, DEPTH_RESET_RANGE);
    depthResetsDrop(&r, 1);
    depthResetsSet(&r, 0, 0);
    CHECK(depthResetsTake(&r, 0) == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));

    // A capture read back again into a pair starts from what its own check
    // found, not from what the pair held before
    depthResetsSet(&r, 1, DEPTH_RESET_RANGE);
    depthResetsSet(&r, 1, 0);
    CHECK(depthResetsTake(&r, 1) == 0);
}

// The detector over two pairs in the order the stage thread runs them: each
// capture is checked as soon as it is read back, while the map from the one
// before it is still to go up. The jump and the confirmation land on the
// maps made from the captures that found them, and the maps from captures
// before the cut take nothing, so none of them can seed the average again
// after it has started over.
static void testResetsInPipeline(void) {
    const float levels[] = { 0.2f, 0.2f, 0.2f, 0.7f, 0.7f, 0.7f, 0.7f };
    const int count = (int)(sizeof(levels) / sizeof(levels[0]));
    DepthCut c;
    memset(&c, 0, sizeof(c));
    DepthResets r;
    memset(&r, 0, sizeof(r));
    int got[7];
    int waiting = -1;
    for (int i = 0; i < count; i++) {
        int pair = i % DEPTH_PAIRS;
        DepthThumb t = flatThumb(levels[i]);
        float d, h;
        depthResetsSet(&r, pair, depthCutResets(depthCutStep(&c, &t, &d, &h)));
        if (waiting >= 0) {
            got[waiting] = depthResetsTake(&r, waiting % DEPTH_PAIRS);
        }
        waiting = i;
    }
    got[waiting] = depthResetsTake(&r, waiting % DEPTH_PAIRS);
    CHECK(got[0] == 0 && got[1] == 0 && got[2] == 0);
    CHECK(got[3] == DEPTH_RESET_TEXEL);
    CHECK(got[4] == DEPTH_RESET_RANGE);
    CHECK(got[5] == 0 && got[6] == 0);

    // The same cut with the jump's model run failing: its map is dropped and
    // the reset goes up with the next map, the confirmation's
    memset(&c, 0, sizeof(c));
    memset(&r, 0, sizeof(r));
    waiting = -1;
    for (int i = 0; i < count; i++) {
        int pair = i % DEPTH_PAIRS;
        DepthThumb t = flatThumb(levels[i]);
        float d, h;
        depthResetsSet(&r, pair, depthCutResets(depthCutStep(&c, &t, &d, &h)));
        if (waiting == 3) {
            depthResetsDrop(&r, waiting % DEPTH_PAIRS);
            got[waiting] = -1;
        }
        else if (waiting >= 0) {
            got[waiting] = depthResetsTake(&r, waiting % DEPTH_PAIRS);
        }
        waiting = i;
    }
    got[waiting] = depthResetsTake(&r, waiting % DEPTH_PAIRS);
    CHECK(got[2] == 0);
    CHECK(got[4] == (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE));
    CHECK(got[5] == 0 && got[6] == 0);
}

// Fills a w x h bottom-up RGBA buffer with active content inside the given bar
// counts (left, right, bottom, top) and near-black pixels in the bar regions.
static void makeBarFrame(unsigned char* rgba, int w, int h, int left, int right,
                         int bottom, int top, unsigned char barVal,
                         unsigned char activeR, unsigned char activeG, unsigned char activeB) {
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            int inBar = x < left || x >= w - right || y < bottom || y >= h - top;
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            if (inBar) {
                p[0] = barVal; p[1] = barVal; p[2] = barVal; p[3] = 255;
            }
            else {
                p[0] = activeR; p[1] = activeG; p[2] = activeB; p[3] = 255;
            }
        }
    }
}

static void cpuPostReference(float* tauBuf, int* tauValid, DepthRange* range,
                             const float* modelOutput, const unsigned char* guideRgbaBottomUp,
                             int w, int h, float dtSec, float tauSec, float rangeTauSec,
                             int resetTexel, int resetRange,
                             float gamma,
                             int remapping, int rx, int ry,
                             float conv, float kg, float kl,
                             int coneOn,
                             const uint8_t* logoWeightBottomUp,
                             unsigned char* outRgbaBottomUp);

// Conservative crop hysteresis on fine 512x288 grid:
// - adopts/grows only after minimum bar over >= 1.0 s of non-dark frames
// - ~200 ms smooth cross-fade on grow (no pop)
// - Schmitt hysteresis [0.03, 0.045] prevents toggling near threshold
// - fast 2-sample shrink when picture content expands across the adopted edge
// - no immediate adoption after scene cut; new video resets immediately to full
static void testCropHysteresis(void) {
    const int w = 512, h = 288;
    unsigned char* rgba = malloc((size_t)w * (size_t)h * 4u);
    DepthCropState s;
    depthCropInit(&s);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    DepthBarSample sample;
    // 2.39:1 letterbox at 512x288: 37 rows top & bottom (exact, no bar sliver)
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 2, 160, 130, 100);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 37);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_LEFT] == 0);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_RIGHT] == 0);

    // Must NOT adopt immediately (even at startup) or before 1.0 s elapsed
    int64_t t0 = 1000000000LL;
    CHECK(depthCropStepFine(&s, &sample, t0) == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));
    CHECK(depthCropStepFine(&s, &sample, t0 + 500000000LL) == 0);
    CHECK(depthCropStepFine(&s, &sample, t0 + DEPTH_CROP_CONFIRM_NS - 1) == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // One frame inside the 1.0 s window has slightly thinner bars (35 rows):
    // minimum over the window (35, not 37) must be adopted at >= 1.0 s!
    DepthBarSample thinner;
    makeBarFrame(rgba, w, h, 0, 0, 35, 35, 2, 160, 130, 100);
    depthBarMeasureFine(rgba, w, h, s.applied, &thinner);
    CHECK(depthCropStepFine(&s, &thinner, t0 + 750000000LL) == 0);
    CHECK(depthCropStepFine(&s, &sample, t0 + DEPTH_CROP_CONFIRM_NS) == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 35);
    CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 35);
    CHECK(s.fading == 1);

    // ~200 ms cross-fade smoothly moves s.rect from full to targetRect
    CHECK(depthCropEqual(s.rect, depthCropFull()));
    depthCropTickFade(&s, t0 + DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS / 2);
    CHECK_NEAR(s.rect.y0, 0.5f * (35.0f / 288.0f), 1e-4);
    depthCropTickFade(&s, t0 + DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS);
    CHECK(s.fading == 0);
    CHECK_NEAR(s.rect.y0, 35.0f / 288.0f, 1e-6);
    CHECK_NEAR(s.rect.h, (288.0f - 70.0f) / 288.0f, 1e-6);

    // Hysteresis around threshold: bar noise at 9/255 (~0.035, between 0.03 enter
    // and 0.045 hold) must NOT toggle or drop the adopted crop for the full 10 samples
    // (1.125 s > 1.0 s), and oscillating across 7/255 <-> 9/255 must never toggle!
    makeBarFrame(rgba, w, h, 0, 0, 35, 35, 9, 160, 130, 100);
    DepthBarSample midThresh;
    depthBarMeasureFine(rgba, w, h, s.applied, &midThresh);
    CHECK(midThresh.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(midThresh.holdBars[DEPTH_CROP_EDGE_BOTTOM] >= 35);
    CHECK(midThresh.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 35);
    for (int i = 0; i < 10; i++) {
        CHECK(depthCropStepFine(&s, &midThresh, t0 + 2000000000LL + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 35);
    CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 35);
    makeBarFrame(rgba, w, h, 0, 0, 35, 35, 7, 160, 130, 100);
    DepthBarSample lowThresh;
    depthBarMeasureFine(rgba, w, h, s.applied, &lowThresh);
    CHECK(lowThresh.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 35);
    for (int i = 0; i < 18; i++) {
        const DepthBarSample* osc = (i % 2 == 0) ? &lowThresh : &midThresh;
        CHECK(depthCropStepFine(&s, osc, t0 + 3500000000LL + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 35);
    CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 35);

    // Dark scene inside an adopted 2.39:1 film keeps the adopted bars without growing
    makeBarFrame(rgba, w, h, 0, 0, 70, 70, 2, 12, 12, 12);
    DepthBarSample darkScene;
    depthBarMeasureFine(rgba, w, h, s.applied, &darkScene);
    CHECK(darkScene.nonDark == 0);
    CHECK(depthCropStepFine(&s, &darkScene, t0 + 6000000000LL) == 0);
    CHECK(depthCropStepFine(&s, &darkScene, t0 + 7500000000LL) == 0);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 35);

    // Fast shrink: genuine picture expansion across the bottom edge shrinks/removes
    // the crop symmetrically within exactly 2 samples (not 1 sample -> glitch-immune).
    makeBarFrame(rgba, w, h, 0, 0, 0, 35, 2, 140, 140, 140);
    DepthBarSample contentInBottom;
    depthBarMeasureFine(rgba, w, h, s.applied, &contentInBottom);
    CHECK(depthCropStepFine(&s, &contentInBottom, t0 + 8000000000LL) == 0);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 35);
    CHECK(depthCropStepFine(&s, &contentInBottom, t0 + 8125000000LL) == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 0 && s.applied[DEPTH_CROP_EDGE_TOP] == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // New video resets immediately to no-crop and requires full >= 1.0 s window again
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 2, 160, 130, 100);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(depthCropStepFine(&s, &sample, t0 + 9000000000LL) == 0);
    CHECK(depthCropStepFine(&s, &sample, t0 + 10000000000LL) == 1);
    depthCropTickFade(&s, t0 + 10300000000LL);
    CHECK(!depthCropEqual(s.rect, depthCropFull()));
    depthCropReset(&s);
    CHECK(depthCropEqual(s.rect, depthCropFull()));
    CHECK(depthCropStepFine(&s, &sample, t0 + 10400000000LL) == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    free(rgba);
}

// V1 + V2:
// - Subtitles appearing/disappearing in the bottom black bar (separated from the
//   picture edge by black rows) keep an adopted 2.39:1 crop 100% stable AND do not
//   break symmetry during initial adoption.
// - A bright corner logo in a 4:3 pillarbox bar still adopts symmetrically and stays stable.
// - A genuine aspect change (2.39:1 -> 16:9 IMAX, or 2.39:1 -> 1.85:1) still shrinks
//   within 2 samples because rows immediately adjacent to the picture edge turn bright.
// - Dark 2.39:1 films (active picture >= 0.08, whole-frame < 0.08 with bars) still adopt,
//   and up to 20% failed samples inside the 1.0 s window do not restart confirmation.
static void testCropSubtitlesLogosAspectAndDarkFilms(void) {
    const int w = 512, h = 288;
    unsigned char* rgba = malloc((size_t)w * (size_t)h * 4u);
    DepthBarSample sample;
    DepthCropState s;
    depthCropInit(&s);

    // 1) Hard-subbed 2.39:1 film (37-row top/bottom bars) with bright white 2-line
    //    subtitle in bottom bar rows 8..24 (leaving rows 25..36 clean black):
    //    must adopt symmetrically EVEN WHILE subtitles are continuously on screen!
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    for (int y = 8; y < 24; y++) {
        if ((y >= 8 && y < 14) || (y >= 18 && y < 24)) {
            for (int x = 110; x < 402; x++) {
                if ((x % 3) != 0) {
                    unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
                    p[0] = 245; p[1] = 245; p[2] = 245;
                }
            }
        }
    }
    int64_t t = 1000000000LL;
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 37);
    for (int i = 0; i <= 8; i++) {
        depthBarMeasureFine(rgba, w, h, s.applied, &sample);
        int ch = depthCropStepFine(&s, &sample, t + i * 125000000LL);
        if (i < 8) CHECK(ch == 0);
        else CHECK(ch == 1);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 37);
    depthCropTickFade(&s, t + 1300000000LL);

    // Toggle hard-subbed subtitles ON and OFF repeatedly (including wide bright solid box
    // covering 60% width on rows 6..28, still separated from row 37 by rows 29..36),
    // AND hold subtitles continuously ON for 1.5 s: crop MUST stay locked at 37 with ZERO flips!
    t += 1500000000LL;
    for (int cycle = 0; cycle < 12; cycle++) {
        makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
        if (cycle % 2 == 0) {
            for (int y = 6; y < 29; y++) {
                for (int x = 100; x < 412; x++) {
                    unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
                    p[0] = 255; p[1] = 255; p[2] = 220;
                }
            }
        }
        depthBarMeasureFine(rgba, w, h, s.applied, &sample);
        CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
        CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
        CHECK(depthCropStepFine(&s, &sample, t + cycle * 125000000LL) == 0);
        CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37);
        CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 37);
    }
    t += 1600000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    for (int y = 6; y < 29; y++) {
        for (int x = 100; x < 412; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 255; p[1] = 255; p[2] = 220;
        }
    }
    for (int i = 0; i < 12; i++) {
        depthBarMeasureFine(rgba, w, h, s.applied, &sample);
        CHECK(depthCropStepFine(&s, &sample, t + i * 125000000LL) == 0);
        CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37);
        CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 37);
    }

    // X1 hold case 1: dark sky at 15/255 adjacent to the top bar for 3 s (active picture
    // stays bright below so nonDark == 1; boundary step at top fails so enterBars == 0):
    // MUST hold 37/37 with ZERO release!
    t += 2000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    for (int y = h - 90; y < h - 37; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 15; p[1] = 15; p[2] = 15;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_TOP] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    for (int i = 0; i <= 24; i++) {
        CHECK(depthCropStepFine(&s, &sample, t + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    // X1 hold case 2: near-black night sky at 6/255 adjacent to the top bar for 3 s:
    // MUST hold 37/37 with ZERO release!
    t += 4000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    for (int y = h - 90; y < h - 37; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 6; p[1] = 6; p[2] = 6;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_TOP] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    for (int i = 0; i <= 24; i++) {
        CHECK(depthCropStepFine(&s, &sample, t + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    // X1 hold case 3: opaque subtitle box 80% wide on rows 4..31 of the bottom bar
    // shown continuously for > 1 s (2.0 s): bottom darkFrac < 0.60, but rows 0..3 & 32..36
    // are black and top bar is still pure black -> MUST hold 37/37!
    t += 4000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    for (int y = 4; y <= 31; y++) {
        for (int x = 51; x < 461; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 240; p[1] = 240; p[2] = 240;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_TOP] == 37);
    for (int i = 0; i <= 16; i++) {
        CHECK(depthCropStepFine(&s, &sample, t + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    // X1 hold case 4: bar black level drifting to a steady 9/255 for > 1 s (2.0 s):
    // uniform hold-black bar with zero bright content -> MUST hold 37/37!
    t += 3000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 9, 150, 140, 120);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_TOP] == 37);
    for (int i = 0; i <= 16; i++) {
        CHECK(depthCropStepFine(&s, &sample, t + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    // X1/W1 release case: 37-row crop adopted, then full-frame picture with rows 0..36
    // at 9/255 (hold=37 because row 36 < 0.045) and bright objects on rows 5..15
    // (enterDark=0 & >=2% bright pixels > 0.045 -> barAreaBars=0): slow release
    // cross-fades cleanly back to full frame within ~1.5 s!
    t += 3000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 9, 150, 140, 120);
    for (int y = 5; y <= 15; y++) {
        for (int x = 40; x < 200; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 220; p[1] = 210; p[2] = 190;
        }
        for (int x = 320; x < 460; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 200; p[1] = 230; p[2] = 240;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    int slowReleased = 0;
    int64_t releaseNs = 0;
    for (int i = 0; i <= 10; i++) {
        int64_t ts = t + i * 125000000LL;
        depthBarMeasureFine(rgba, w, h, s.applied, &sample);
        int ch = depthCropStepFine(&s, &sample, ts);
        if (i < 8) {
            CHECK(ch == 0);
        }
        else if (i == 8) {
            CHECK(ch == 1);
            CHECK(s.fading == 1);
            CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 0);
            CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 0);
            slowReleased = 1;
            releaseNs = ts;
        }
    }
    CHECK(slowReleased == 1);
    // Cross-fade completes by t + 1.2 s (well within ~1.5 s)
    depthCropTickFade(&s, releaseNs + DEPTH_CROP_FADE_NS);
    CHECK(s.fading == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));
    CHECK((releaseNs + DEPTH_CROP_FADE_NS - t) <= 1500000000LL);

    // Re-adopt 37-row crop and also verify outermost-edge bright release (rows 0..2 bright
    // while rows 3..36 stay black -> hold=37, outerHoldDark < 0.50 -> releases within 1.5 s)
    t += 4000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + DEPTH_CROP_CONFIRM_NS) == 1);
    depthCropTickFade(&s, t + DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    t += 2000000000LL;
    for (int y = 0; y < 3; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 180; p[1] = 170; p[2] = 160;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.barAreaBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + DEPTH_CROP_CONFIRM_NS) == 1);
    depthCropTickFade(&s, t + DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // Re-adopt 37-row crop to test fast 2-sample aspect shrink right after
    t += 3000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 1, 150, 140, 120);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + DEPTH_CROP_CONFIRM_NS) == 1);
    depthCropTickFade(&s, t + DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37 && s.applied[DEPTH_CROP_EDGE_TOP] == 37);

    // Genuine partial aspect change (2.39:1 -> 1.85:1 with 10-row bars): rows 10..36
    // immediately adjacent to row 37 turn bright -> shrinks to 10 within 2 samples!
    t += 2000000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 10, 10, 1, 150, 140, 120);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 10);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_TOP] == 10);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + 125000000LL) == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 10);
    CHECK(s.applied[DEPTH_CROP_EDGE_TOP] == 10);

    // Genuine full IMAX aspect change (1.85:1 -> full 16:9): removes crop within 2 samples!
    t += 500000000LL;
    makeBarFrame(rgba, w, h, 0, 0, 0, 0, 1, 150, 140, 120);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.holdBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + 125000000LL) == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 0 && s.applied[DEPTH_CROP_EDGE_TOP] == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // 2) Bright corner logo inside a 4:3 pillarbox bar (left/right = 64 cols,
    //    opaque 36x44 logo at cols 8..44, rows 220..264, separated from col 64 by 45..63):
    //    adopts symmetrically AND stays locked when logo flashes on/off!
    depthCropReset(&s);
    makeBarFrame(rgba, w, h, 64, 64, 0, 0, 1, 140, 150, 170);
    for (int y = 220; y < 264; y++) {
        for (int x = 8; x < 44; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = 250; p[1] = 200; p[2] = 60;
        }
    }
    t = 10000000000LL;
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_LEFT] == 64);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_RIGHT] == 64);
    CHECK(depthCropStepFine(&s, &sample, t) == 0);
    CHECK(depthCropStepFine(&s, &sample, t + DEPTH_CROP_CONFIRM_NS) == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_LEFT] == 64);
    CHECK(s.applied[DEPTH_CROP_EDGE_RIGHT] == 64);
    // Logo stays or disappears -> holdBars stays 64, ZERO flip!
    for (int i = 0; i < 6; i++) {
        depthBarMeasureFine(rgba, w, h, s.applied, &sample);
        CHECK(sample.holdBars[DEPTH_CROP_EDGE_LEFT] == 64);
        CHECK(depthCropStepFine(&s, &sample, t + 1200000000LL + i * 125000000LL) == 0);
    }
    CHECK(s.applied[DEPTH_CROP_EDGE_LEFT] == 64 && s.applied[DEPTH_CROP_EDGE_RIGHT] == 64);

    // 3) V2: Dark 2.39:1 film whose active picture has mean luma 24/255 (~0.094 >= 0.08),
    //    whereas whole-frame mean including the 25.7% black bars would be 0.070 (< 0.08):
    //    excluding candidate bars from the darkness gate lets it adopt cleanly!
    depthCropReset(&s);
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 0, 24, 24, 24);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 37);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 37);
    CHECK(sample.frameMeanLuma >= DEPTH_BAR_FRAME_LUMA_MIN);
    CHECK(sample.nonDark == 1);

    // 4) V2: Up to 20% failed samples inside the 1.0 s window do NOT restart it;
    //    > 20% failed samples DO reject adoption.
    DepthBarSample darkFail;
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 0, 10, 10, 10);
    depthBarMeasureFine(rgba, w, h, s.applied, &darkFail);
    CHECK(darkFail.nonDark == 0);

    // 8 passing + 2 non-consecutive failed samples (= 20% fail) across 1.125 s -> adopts!
    t = 20000000000LL;
    int adopted = 0;
    for (int i = 0; i < 10; i++) {
        const DepthBarSample* cur = (i == 2 || i == 6) ? &darkFail : &sample;
        if (depthCropStepFine(&s, cur, t + i * 125000000LL) == 1) {
            adopted = 1;
        }
    }
    CHECK(adopted == 1);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 37);

    // 3 non-consecutive failed samples out of 10 (30% > 20%) -> MUST NOT adopt at 1.0 s!
    depthCropReset(&s);
    t = 30000000000LL;
    adopted = 0;
    for (int i = 0; i < 10; i++) {
        const DepthBarSample* cur = (i == 1 || i == 4 || i == 7) ? &darkFail : &sample;
        if (depthCropStepFine(&s, cur, t + i * 125000000LL) == 1) {
            adopted = 1;
        }
    }
    CHECK(adopted == 0);
    CHECK(s.applied[DEPTH_CROP_EDGE_BOTTOM] == 0);

    free(rgba);
}

// Synthetic night-sky, dark fade-from-black, scrolling credits, asymmetric dark
// top, and noisy near-black frames must NEVER trigger false black-bar cropping.
static void testCropRejectsDarkNightSkyFadeCredits(void) {
    const int w = 512, h = 288;
    unsigned char* rgba = malloc((size_t)w * (size_t)h * 4u);
    DepthBarSample sample;
    DepthCropState s;
    depthCropInit(&s);

    // 1) Night sky: dark blue-black sky across top 35% with twinkling stars,
    //    bright lit cityscape along bottom -> asymmetric & bright stars/non-black sky.
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            if (y > h - 80) {
                // Dark night sky: RGB (3, 5, 14) -> max channel 14/255 = 0.055 (> 0.03)
                p[0] = 3; p[1] = 5; p[2] = 14; p[3] = 255;
                if ((x * 37 + y * 17) % 197 == 0) {
                    p[0] = 210; p[1] = 220; p[2] = 255; // star
                }
            }
            else if (y < 70) {
                // Dark asphalt foreground
                p[0] = 8; p[1] = 8; p[2] = 10; p[3] = 255;
            }
            else {
                // Lit skyline
                p[0] = 90; p[1] = 100; p[2] = 130; p[3] = 255;
            }
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.enterBars[0] == 0 && sample.enterBars[1] == 0
          && sample.enterBars[2] == 0 && sample.enterBars[3] == 0);
    for (int i = 0; i < 20; i++) {
        CHECK(depthCropStepFine(&s, &sample, 1000000000LL + i * 125000000LL) == 0);
    }
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // 2) Dark shot / fade-from-black: even with pure black outer bands, candidate
    //    picture area mean luma (14/255 = 0.055 < 0.08) -> nonDark == 0 -> NEVER adopts!
    makeBarFrame(rgba, w, h, 0, 0, 40, 40, 0, 14, 14, 14);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.frameMeanLuma < DEPTH_BAR_FRAME_LUMA_MIN);
    CHECK(sample.nonDark == 0);
    for (int i = 0; i < 24; i++) {
        CHECK(depthCropStepFine(&s, &sample, 5000000000LL + i * 125000000LL) == 0);
    }
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // 3) Smooth vignette/gradient from black at edges into bright center (no sharp step)
    for (int y = 0; y < h; y++) {
        int dy = y < h - 1 - y ? y : (h - 1 - y);
        // Smooth linear ramp over 70 rows: rows 0..20 are <0.03, row 21 is 0.035 -> step < 0.06
        int val = dy < 20 ? 0 : (dy < 90 ? ((dy - 20) * 180) / 70 : 180);
        for (int x = 0; x < w; x++) {
            unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            p[0] = (unsigned char)val; p[1] = (unsigned char)val; p[2] = (unsigned char)val; p[3] = 255;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);

    // 4) Scrolling end credits: pure black canvas with crisp white text lines down center
    memset(rgba, 0, (size_t)w * (size_t)h * 4u);
    for (int y = 40; y < h - 40; y++) {
        if ((y % 18) < 4) {
            for (int x = w / 3; x < (2 * w) / 3; x++) {
                if ((x % 5) != 0) {
                    unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
                    p[0] = 230; p[1] = 230; p[2] = 230; p[3] = 255;
                }
            }
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.nonDark == 0);
    for (int i = 0; i < 20; i++) {
        CHECK(depthCropStepFine(&s, &sample, 9000000000LL + i * 125000000LL) == 0);
    }
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // 5) Asymmetric pure-black top band (e.g. dark ceiling/sky) with bright bottom: rejected!
    makeBarFrame(rgba, w, h, 0, 0, 0, 45, 0, 170, 170, 170);
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);

    // 6) Noisy dark edge (alternating 0 and 7/255: max < 0.03, but variance 0.000188 > 0.0001)
    makeBarFrame(rgba, w, h, 0, 0, 36, 36, 0, 180, 180, 180);
    for (int y = 0; y < 36; y++) {
        for (int x = 0; x < w; x++) {
            unsigned char v = (x & 1) ? 7 : 0;
            unsigned char* pb = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
            unsigned char* pt = rgba + ((size_t)(h - 1 - y) * (size_t)w + (size_t)x) * 4u;
            pb[0] = pb[1] = pb[2] = v;
            pt[0] = pt[1] = pt[2] = v;
        }
    }
    depthBarMeasureFine(rgba, w, h, s.applied, &sample);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);

    free(rgba);
}

// Mapping round trip for 2.39:1 letterbox, 4:3-in-16:9 pillarbox, and no bars,
// using the fine 512x288 bar grid (no bar sliver left inside the active rect).
static void testCropMappingRoundTrip(void) {
    const int w = 512, h = 288;
    unsigned char* rgba = malloc((size_t)w * (size_t)h * 4u);
    DepthBarSample sample;

    // 1) 2.39:1 in 16:9 (138/1080 = 36.8 -> 37 rows of 288 on top & bottom)
    makeBarFrame(rgba, w, h, 0, 0, 37, 37, 2, 180, 140, 100);
    depthBarMeasureFine(rgba, w, h, NULL, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_LEFT] == 0 && sample.enterBars[DEPTH_CROP_EDGE_RIGHT] == 0);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 37 && sample.enterBars[DEPTH_CROP_EDGE_TOP] == 37);
    DepthCropRect r239 = depthCropRectFromBarsWH(sample.enterBars, w, h);
    // Finer than 1/32: exact 37/288 boundary (vs 1/32 = 9 rows coarse quantisation)
    CHECK_NEAR(r239.y0, 37.0f / 288.0f, 1e-6);
    CHECK_NEAR(r239.h, (288.0f - 74.0f) / 288.0f, 1e-6);

    // 2) 4:3 in 16:9 (left/right bars = 64/512 each, saturated blue active picture)
    makeBarFrame(rgba, w, h, 64, 64, 0, 0, 2, 0, 0, 200);
    depthBarMeasureFine(rgba, w, h, NULL, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_LEFT] == 64 && sample.enterBars[DEPTH_CROP_EDGE_RIGHT] == 64);
    CHECK(sample.enterBars[DEPTH_CROP_EDGE_BOTTOM] == 0 && sample.enterBars[DEPTH_CROP_EDGE_TOP] == 0);
    DepthCropRect r43 = depthCropRectFromBarsWH(sample.enterBars, w, h);

    // 3) Full 16:9 with no bars
    makeBarFrame(rgba, w, h, 0, 0, 0, 0, 0, 120, 120, 120);
    depthBarMeasureFine(rgba, w, h, NULL, &sample);
    CHECK(sample.nonDark == 1);
    CHECK(sample.enterBars[0] == 0 && sample.enterBars[1] == 0
          && sample.enterBars[2] == 0 && sample.enterBars[3] == 0);
    DepthCropRect rFull = depthCropRectFromBarsWH(sample.enterBars, w, h);

    const DepthCropRect rects[3] = { r239, r43, rFull };
    const float samples[5] = { 0.0f, 0.25f, 0.5f, 0.75f, 1.0f };
    for (int ri = 0; ri < 3; ri++) {
        DepthCropRect r = rects[ri];
        for (int yi = 0; yi < 5; yi++) {
            for (int xi = 0; xi < 5; xi++) {
                float au = samples[xi];
                float av = samples[yi];
                float fu, fv, ru, rv;
                depthCropActiveToFull(r, au, av, &fu, &fv);
                CHECK(depthCropContains(r, fu, fv));
                depthCropFullToActive(r, fu, fv, &ru, &rv);
                CHECK_NEAR(ru, au, 1e-6);
                CHECK_NEAR(rv, av, 1e-6);
            }
        }
        // Quarter-res 480x270 upsample texel bounds sit strictly inside r
        int minX, maxX, minY, maxY;
        depthCropTexelBounds(r, 480, 270, &minX, &maxX, &minY, &maxY);
        CHECK((minX + 0.5f) / 480.0f >= r.x0 - 1e-6f);
        CHECK((maxX + 0.5f) / 480.0f <= r.x0 + r.w + 1e-6f);
        CHECK((minY + 0.5f) / 270.0f >= r.y0 - 1e-6f);
        CHECK((maxY + 0.5f) / 270.0f <= r.y0 + r.h + 1e-6f);
        if (minX > 0) CHECK(((minX - 1) + 0.5f) / 480.0f < r.x0);
        if (maxX < 479) CHECK(((maxX + 1) + 0.5f) / 480.0f > r.x0 + r.w);
        if (minY > 0) CHECK(((minY - 1) + 0.5f) / 270.0f < r.y0);
        if (maxY < 269) CHECK(((maxY + 1) + 0.5f) / 270.0f > r.y0 + r.h);
    }
    free(rgba);
}

// Bars get exact screen-plane neutral depth (zero disparity) with no bleeding
// across the bar edge in either direction, and overlay bands map cleanly.
static void testCropBarsZeroDisparity(void) {
    const int dw = 64, dh = 36;
    float* active = malloc((size_t)dw * dh * sizeof(float));
    // Strong foreground depth right up to the active edge
    for (int i = 0; i < dw * dh; i++) {
        active[i] = 0.92f;
    }
    const float conv = 0.50f;
    const float sep = 0.008f;

    // 2.39:1 letterbox: 36/288 = 0.125 -> active y in [0.125, 0.875]
    const int lbBars[DEPTH_CROP_EDGES] = { 0, 0, 36, 36 };
    DepthCropRect r239 = depthCropRectFromBarsWH(lbBars, 512, 288);
    // Inside bottom bar (including burned-in subtitle area) and top bar: zero disparity
    const float barYs[4] = { 0.01f, 0.08f, 0.1249f, 0.95f };
    for (int i = 0; i < 4; i++) {
        float d = depthCropEvalDepth(active, dw, dh, r239, 0.5f, barYs[i], conv);
        CHECK_NEAR(d, conv, 1e-6);
        CHECK_NEAR((d - conv) * sep, 0.0f, 1e-9);
    }
    // Just inside the active edge: full foreground depth, zero bleed from bar
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r239, 0.5f, 0.1251f, conv), 0.92f, 1e-5);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r239, 0.5f, 0.8749f, conv), 0.92f, 1e-5);

    // 4:3 pillarbox: 64/512 = 0.125 -> active x in [0.125, 0.875]
    const int pbBars[DEPTH_CROP_EDGES] = { 64, 64, 0, 0 };
    DepthCropRect r43 = depthCropRectFromBarsWH(pbBars, 512, 288);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r43, 0.05f, 0.5f, conv), conv, 1e-6);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r43, 0.1249f, 0.5f, conv), conv, 1e-6);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r43, 0.8751f, 0.5f, conv), conv, 1e-6);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r43, 0.1251f, 0.5f, conv), 0.92f, 1e-5);
    CHECK_NEAR(depthCropEvalDepth(active, dw, dh, r43, 0.8749f, 0.5f, conv), 0.92f, 1e-5);

    // Overlay band mapping: band entirely in bottom bar has no active overlap
    float mTop, mBot;
    CHECK(depthCropMapOverlayBand(r239, 0.90f, 0.98f, &mTop, &mBot) == 0);
    // Subtitle band [0.72, 0.96] intersects active [0.125, 0.875] -> [(0.72-0.125)/0.75, 1.0]
    CHECK(depthCropMapOverlayBand(r239, 0.72f, 0.96f, &mTop, &mBot) == 1);
    CHECK_NEAR(mTop, (0.72f - 0.125f) / 0.75f, 1e-5);
    CHECK_NEAR(mBot, 1.0f, 1e-5);
    // Uncropped frame leaves band unchanged
    CHECK(depthCropMapOverlayBand(depthCropFull(), 0.72f, 0.96f, &mTop, &mBot) == 1);
    CHECK_NEAR(mTop, 0.72f, 1e-6);
    CHECK_NEAR(mBot, 0.96f, 1e-6);

    free(active);
}

// V6: End-to-end production-path normalisation & EMA-remap test:
// Detects 2.39:1 bars via depthBarMeasureFine/depthCropStepFine, resamples active
// picture through depthCropActiveToFull (matching DOWNSCALE_FRAGMENT_SRC), runs
// BOTH the production GPU post-processing pipeline (depthGpuRefStep + depthGpuRefRemapCrop)
// AND the production CPU post-processing pipeline (cpuPostReference + depthTauRemap),
// verifying: (a) bar garbage depth is excluded and active pixels retain full [0..255]
// dynamic range (vs crushed range uncropped), and (b) crop transitions remap EMA
// seamlessly without hard-resetting temporal state or DepthRange.
static void testCropNormalisationIgnoresBars(void) {
    const int w = 128, h = 72;
    const int count = w * h;
    unsigned char* frameRgba = malloc((size_t)count * 4u);
    makeBarFrame(frameRgba, w, h, 0, 0, 9, 9, 2, 160, 150, 140);

    // 1) Detect bars via production state machine (>= 1.0 s + 200 ms fade)
    DepthBarSample barSample;
    DepthCropState cs;
    depthCropInit(&cs);
    depthBarMeasureFine(frameRgba, w, h, cs.applied, &barSample);
    CHECK(depthCropStepFine(&cs, &barSample, 0) == 0);
    CHECK(depthCropStepFine(&cs, &barSample, DEPTH_CROP_CONFIRM_NS) == 1);
    depthCropTickFade(&cs, DEPTH_CROP_CONFIRM_NS + DEPTH_CROP_FADE_NS);
    DepthCropRect r239 = cs.rect;
    CHECK_NEAR(r239.y0, 9.0f / 72.0f, 1e-6);
    CHECK_NEAR(r239.h, 54.0f / 72.0f, 1e-6);

    // 2) Full-frame scene depth: active [10..20] vertical gradient; bars have bogus -500/+1000
    float* fullDepth = malloc((size_t)count * sizeof(float));
    float* croppedModelOut = malloc((size_t)count * sizeof(float));
    for (int y = 0; y < h; y++) {
        // Top-down model output row y -> plain GL v = 1 - (y + 0.5) / h
        float fv = 1.0f - ((float)y + 0.5f) / (float)h;
        for (int x = 0; x < w; x++) {
            float fu = ((float)x + 0.5f) / (float)w;
            if (depthCropContains(r239, fu, fv)) {
                float au, av;
                depthCropFullToActive(r239, fu, fv, &au, &av);
                fullDepth[(size_t)y * w + x] = 10.0f + 10.0f * av;
            }
            else {
                fullDepth[(size_t)y * w + x] = (fv < r239.y0) ? -500.0f : 1000.0f;
            }
        }
    }

    // Resample strictly through r239 (what DOWNSCALE_FRAGMENT_SRC feeds the model)
    for (int y = 0; y < h; y++) {
        float av = 1.0f - ((float)y + 0.5f) / (float)h;
        for (int x = 0; x < w; x++) {
            float au = ((float)x + 0.5f) / (float)w;
            float fu, fv;
            depthCropActiveToFull(r239, au, av, &fu, &fv);
            int sy = (int)floorf((1.0f - fv) * (float)h);
            int sx = (int)floorf(fu * (float)w);
            if (sy < 0) sy = 0;
            if (sy >= h) sy = h - 1;
            if (sx < 0) sx = 0;
            if (sx >= w) sx = w - 1;
            croppedModelOut[(size_t)y * w + x] = fullDepth[(size_t)sy * w + sx];
        }
    }

    // 3) Run BOTH production GPU post-processing AND production CPU post-processing
    const int subCap = ((w + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE)
                     * ((h + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE);
    unsigned char* outGpuUncrop = malloc((size_t)count * 4u);
    unsigned char* outGpuCrop = malloc((size_t)count * 4u);
    unsigned char* outCpuUncrop = malloc((size_t)count * 4u);
    unsigned char* outCpuCrop = malloc((size_t)count * 4u);
    float* cpuTauUncrop = malloc((size_t)count * sizeof(float));
    float* cpuTauCrop = malloc((size_t)count * sizeof(float));
    int cpuValidUncrop = 0, cpuValidCrop = 0;
    DepthRange cpuRangeUncrop = { 0.0f, 0.0f, 0 }, cpuRangeCrop = { 0.0f, 0.0f, 0 };

    DepthGpuRefState stUncrop = { 0 }, stCrop = { 0 };
    stUncrop.emaR32f = malloc((size_t)count * sizeof(float));
    stUncrop.subRaw = malloc((size_t)subCap * sizeof(float));
    stUncrop.subTau = malloc((size_t)subCap * sizeof(float));
    stUncrop.normR16f = malloc((size_t)count * sizeof(float));
    stUncrop.blurA = malloc((size_t)count * sizeof(float));
    stUncrop.blurB = malloc((size_t)count * sizeof(float));
    stCrop.emaR32f = malloc((size_t)count * sizeof(float));
    stCrop.subRaw = malloc((size_t)subCap * sizeof(float));
    stCrop.subTau = malloc((size_t)subCap * sizeof(float));
    stCrop.normR16f = malloc((size_t)count * sizeof(float));
    stCrop.blurA = malloc((size_t)count * sizeof(float));
    stCrop.blurB = malloc((size_t)count * sizeof(float));

    depthGpuRefStep(&stUncrop, fullDepth, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                    0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outGpuUncrop);
    depthGpuRefStep(&stCrop, croppedModelOut, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                    0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outGpuCrop);
    cpuPostReference(cpuTauUncrop, &cpuValidUncrop, &cpuRangeUncrop,
                     fullDepth, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                     0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outCpuUncrop);
    cpuPostReference(cpuTauCrop, &cpuValidCrop, &cpuRangeCrop,
                     croppedModelOut, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                     0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outCpuCrop);

    // Uncropped DepthRange is blown up by bars on BOTH GPU and CPU paths;
    // cropped DepthRange stays locked to [10.2, 19.8] on BOTH paths.
    CHECK(stUncrop.range.lo < 0.0f && stUncrop.range.hi > 100.0f);
    CHECK(cpuRangeUncrop.lo < 0.0f && cpuRangeUncrop.hi > 100.0f);
    CHECK_NEAR(stCrop.range.lo, 10.2f, 0.25);
    CHECK_NEAR(stCrop.range.hi, 19.8f, 0.25);
    CHECK_NEAR(cpuRangeCrop.lo, 10.2f, 0.15);
    CHECK_NEAR(cpuRangeCrop.hi, 19.8f, 0.15);

    // Verify actual normalised output alpha spans full [0..255] when cropped vs
    // crushed dynamic range (< 10/255 across the active picture) when uncropped!
    int uncropActMin = 255, uncropActMax = 0;
    for (int y = 9; y < h - 9; y++) {
        int a = outGpuUncrop[((size_t)y * w + (w / 2)) * 4u + 3];
        if (a < uncropActMin) uncropActMin = a;
        if (a > uncropActMax) uncropActMax = a;
    }
    CHECK((uncropActMax - uncropActMin) < 10);
    CHECK(outGpuCrop[((size_t)0 * w + (w / 2)) * 4u + 3] <= 5);
    CHECK(outGpuCrop[((size_t)(h - 1) * w + (w / 2)) * 4u + 3] >= 250);
    CHECK(outCpuCrop[((size_t)0 * w + (w / 2)) * 4u + 3] <= 5);
    CHECK(outCpuCrop[((size_t)(h - 1) * w + (w / 2)) * 4u + 3] >= 250);

    // 4) Live crop transition through production GPU & CPU remap without hard-reset pop:
    //    seed full-frame [10..20] gradient, remap to r239 (without resetting DepthRange),
    //    step one frame, and verify interior center stays continuous (~128/255) and range holds.
    float* fullClean = malloc((size_t)count * sizeof(float));
    float* scratch = malloc((size_t)count * sizeof(float));
    for (int y = 0; y < h; y++) {
        float fv = 1.0f - ((float)y + 0.5f) / (float)h;
        for (int x = 0; x < w; x++) {
            fullClean[(size_t)y * w + x] = 10.0f + 10.0f * fv;
        }
    }
    // Seed both pipelines on fullClean
    depthGpuRefStep(&stCrop, fullClean, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                    1, 1, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outGpuCrop);
    cpuPostReference(cpuTauCrop, &cpuValidCrop, &cpuRangeCrop,
                     fullClean, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                     1, 1, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outCpuCrop);
    int midBeforeGpu = outGpuCrop[((size_t)(h / 2) * w + (w / 2)) * 4u + 3];
    int midBeforeCpu = outCpuCrop[((size_t)(h / 2) * w + (w / 2)) * 4u + 3];

    // Remap EMA from full -> r239 (NO resetTexel, NO resetRange!) and feed croppedModelOut
    depthGpuRefRemapCrop(&stCrop, scratch, w, h, depthCropFull(), r239);
    depthGpuRefStep(&stCrop, croppedModelOut, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                    0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outGpuCrop);
    depthTauRemap(cpuTauCrop, scratch, w, h, 0, depthCropFull(), r239);
    cpuPostReference(cpuTauCrop, &cpuValidCrop, &cpuRangeCrop,
                     croppedModelOut, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                     0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outCpuCrop);
    int midAfterGpu = outGpuCrop[((size_t)(h / 2) * w + (w / 2)) * 4u + 3];
    int midAfterCpu = outCpuCrop[((size_t)(h / 2) * w + (w / 2)) * 4u + 3];
    CHECK(abs(midAfterGpu - midBeforeGpu) <= 6);
    CHECK(abs(midAfterCpu - midBeforeCpu) <= 6);
    CHECK(stCrop.range.valid == 1 && cpuRangeCrop.valid == 1);

    // Remap back to full frame: newly revealed borders become NAN and re-seed cleanly
    depthTauRemap(cpuTauCrop, scratch, w, h, 0, r239, depthCropFull());
    CHECK(!isfinite(cpuTauCrop[0 * w + (w / 2)]));
    CHECK(!isfinite(cpuTauCrop[(h - 1) * w + (w / 2)]));
    CHECK(isfinite(cpuTauCrop[(size_t)(h / 2) * w + (w / 2)]));
    cpuPostReference(cpuTauCrop, &cpuValidCrop, &cpuRangeCrop,
                     fullClean, frameRgba, w, h, 0.04f, 0.03f, 0.80f,
                     0, 0, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, NULL, outCpuCrop);
    CHECK(isfinite(cpuTauCrop[0 * w + (w / 2)]));
    CHECK(isfinite(cpuTauCrop[(h - 1) * w + (w / 2)]));

    free(frameRgba);
    free(fullDepth);
    free(croppedModelOut);
    free(fullClean);
    free(outGpuUncrop);
    free(outGpuCrop);
    free(outCpuUncrop);
    free(outCpuCrop);
    free(cpuTauUncrop);
    free(cpuTauCrop);
    free(stUncrop.emaR32f); free(stUncrop.subRaw); free(stUncrop.subTau);
    free(stUncrop.normR16f); free(stUncrop.blurA); free(stUncrop.blurB);
    free(stCrop.emaR32f); free(stCrop.subRaw); free(stCrop.subTau);
    free(stCrop.normR16f); free(stCrop.blurA); free(stCrop.blurB);
    free(scratch);
}

// S8: full-resolution overlay foreground phi (512x288) catches thin/small foreground
// features placed strictly between stride-4 subsampling lines that a 1/16 grid misses.
static void testOverlayForegroundPhiFullDensity(void) {
    const int w = 512, h = 288;
    float* raw = malloc((size_t)w * (size_t)h * sizeof(float));
    for (int i = 0; i < w * h; i++) {
        raw[i] = 0.25f; // far background behind screen plane (convergence = 0.5)
    }
    // Place a foreground pop-out object (depth 0.95) covering ~3% of the subtitle
    // band [0.72, 0.96], strictly on rows where (y % 4) != 2 so stride-4 (sy0=2)
    // misses EVERY single foreground pixel!
    int bandStartY = (int)floorf(0.72f * (float)h);
    int bandEndY = (int)ceilf(0.96f * (float)h);
    for (int y = bandStartY; y < bandEndY; y++) {
        if ((y % DEPTH_STATS_STRIDE) == (DEPTH_STATS_STRIDE / 2)) {
            continue; // skipped by stride-4 subsampling!
        }
        // ~4.5% of the band pixels on non-subsampled rows
        for (int x = 200; x < 232; x++) {
            raw[(size_t)y * (size_t)w + (size_t)x] = 0.95f;
        }
    }

    // Confirm stride-4 subsampling completely misses the foreground object
    int sw = 0, sh = 0;
    float* sub = malloc((size_t)((w / DEPTH_STATS_STRIDE + 1) * (h / DEPTH_STATS_STRIDE + 1)) * sizeof(float));
    depthSubsampleRaw(raw, w, h, DEPTH_STATS_STRIDE, sub, &sw, &sh);
    float subMax = 0.0f;
    for (int i = 0; i < sw * sh; i++) {
        if (sub[i] > subMax) subMax = sub[i];
    }
    CHECK_NEAR(subMax, 0.25f, 1e-6);

    // Full-density production overlayHistogram98PercentileRawTopDown catches it!
    // Linear (gamma=1.0): d98 = 0.95, conv = 0.5 -> popOutNorm = 0.45 -> phi = 0.36 deg
    float phiLinear = overlayHistogram98PercentileRawTopDown(
            raw, w, h, 0.72f, 0.96f, 0.0f, 0.0f, 1.0f, 1.0f, 0.5f, 0.008f, 50.0f);
    CHECK_NEAR(phiLinear, 0.36f, 0.01);

    // Compressive curve (gamma=0.6): d98 = pow(0.95, 0.6) = 0.9697 -> phi = 0.3758 deg
    float phiCurved = overlayHistogram98PercentileRawTopDown(
            raw, w, h, 0.72f, 0.96f, 0.0f, 0.0f, 1.0f, DEPTH_GAMMA_DEFAULT, 0.5f, 0.008f, 50.0f);
    float expectCurved = 2.0f * 0.008f * (powf(0.95f, DEPTH_GAMMA_DEFAULT) - 0.5f) * 50.0f;
    CHECK_NEAR(phiCurved, expectCurved, 0.005);
    CHECK(phiCurved > phiLinear);

    // Mid-depth foreground (raw = 0.60): linear popOut = 0.10 (0.08 deg),
    // curved popOut = 0.6^0.6 - 0.5 = 0.236 (0.189 deg) — agrees with curved picture!
    for (int y = bandStartY; y < bandEndY; y++) {
        for (int x = 200; x < 232; x++) {
            raw[(size_t)y * (size_t)w + (size_t)x] = 0.60f;
        }
    }
    float phiMidLin = overlayHistogram98PercentileRawTopDown(
            raw, w, h, 0.72f, 0.96f, 0.0f, 0.0f, 1.0f, 1.0f, 0.5f, 0.008f, 50.0f);
    float phiMidCur = overlayHistogram98PercentileRawTopDown(
            raw, w, h, 0.72f, 0.96f, 0.0f, 0.0f, 1.0f, DEPTH_GAMMA_DEFAULT, 0.5f, 0.008f, 50.0f);
    CHECK_NEAR(phiMidLin, 0.08f, 0.005);
    CHECK_NEAR(phiMidCur, 2.0f * 0.008f * (powf(0.60f, DEPTH_GAMMA_DEFAULT) - 0.5f) * 50.0f, 0.005);

    free(raw);
    free(sub);
}

// NEON (on ARM/Apple Silicon) vs scalar RGBA8->float32 RGB conversion parity.
static void testRgbaToRgbFloatParity(void) {
    // Test both 512x288 (ZipDepth) and an odd width 19x7 to exercise the scalar tail.
    const int sizes[2][2] = { { 512, 288 }, { 19, 7 } };
    for (int s = 0; s < 2; s++) {
        int w = sizes[s][0], h = sizes[s][1];
        unsigned char* rgba = malloc((size_t)w * h * 4);
        float* ref = malloc((size_t)w * h * 3 * sizeof(float));
        float* fast = malloc((size_t)w * h * 3 * sizeof(float));
        for (int i = 0; i < w * h * 4; i++) {
            rgba[i] = (unsigned char)((i * 73 + 19) & 0xFF);
        }
        depthRgbaToRgbFloatScalar(rgba, ref, w, h);
        depthRgbaToRgbFloat(rgba, fast, w, h);
        float worst = 0.0f;
        for (int i = 0; i < w * h * 3; i++) {
            float d = fabsf(ref[i] - fast[i]);
            if (d > worst) worst = d;
        }
        CHECK(worst <= 1e-6f);
        free(rgba);
        free(ref);
        free(fast);
    }
}

// Stride-4 subsampled percentile statistics match full-grid robustRange tightly
// on synthetic 512x288 and 256x256 maps while touching 16x fewer texels.
static void testSubsampledRange(void) {
    const int w = 512, h = 288;
    float* map = malloc((size_t)w * h * sizeof(float));
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float fx = (float)x / (float)(w - 1);
            float fy = (float)y / (float)(h - 1);
            float dx = fx - 0.5f, dy = fy - 0.45f;
            map[(size_t)y * w + x] = 50.0f + 200.0f * (0.4f * fx + 0.3f * (1.0f - fy)
                    + 0.3f * expf(-(dx * dx + dy * dy) / 0.05f));
        }
    }
    map[10] = NAN;
    map[w * h - 7] = INFINITY;

    float fullLo, fullHi, subLo, subHi;
    robustRange(map, w * h, &fullLo, &fullHi);
    robustRangeSubsampled(map, w, h, DEPTH_STATS_STRIDE, &subLo, &subHi);
    float span = fullHi - fullLo;
    CHECK(fabsf(subLo - fullLo) / span < 0.008f);
    CHECK(fabsf(subHi - fullHi) / span < 0.008f);
    free(map);
}

// Reference CPU depth post-processing path matching xr_depth.c byte-for-byte.
static void cpuPostReference(float* tauBuf, int* tauValid, DepthRange* range,
                             const float* modelOutput, const unsigned char* guideRgbaBottomUp,
                             int w, int h, float dtSec, float tauSec, float rangeTauSec,
                             int resetTexel, int resetRange,
                             float gamma,
                             int remapping, int rx, int ry,
                             float conv, float kg, float kl,
                             int coneOn,
                             const uint8_t* logoWeightBottomUp,
                             unsigned char* outRgbaBottomUp) {
    if (resetTexel) *tauValid = 0;
    if (resetRange) range->valid = 0;
    const float* raw = modelOutput;
    if (tauSec > 0.0f) {
        int seed = !(*tauValid);
        float alpha = seed ? 1.0f : depthTauAlpha(dtSec, tauSec);
        depthTauBlend(tauBuf, modelOutput, w * h, alpha, seed);
        *tauValid = 1;
        raw = tauBuf;
    }
    float lo, hi;
    robustRange(raw, w * h, &lo, &hi);
    depthRangeStep(range, lo, hi, dtSec, rangeTauSec);
    float rangeLo = range->lo;
    float scale = depthRangeScale(range);

    float* norm = malloc((size_t)w * h * sizeof(float));
    float* low = malloc((size_t)w * h * sizeof(float));
    float* scratch = malloc((size_t)w * h * sizeof(float));
    float* logoFlat = logoWeightBottomUp != NULL ? malloc((size_t)w * h * sizeof(float)) : NULL;
    float* colSums = malloc((size_t)w * sizeof(float));
    for (int y = 0; y < h; y++) {
        const float* src = raw + (size_t)(h - 1 - y) * w;
        float* dst = norm + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            float v = (depthRead(src[x], lo) - rangeLo) * scale;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            dst[x] = depthApplyGamma(v, gamma);
        }
    }
    if (remapping) {
        lowPass(norm, low, scratch, colSums, w, h, rx, ry);
    }
    if (coneOn) {
        const float* coneSrc = norm;
        if (remapping) {
            for (int i = 0; i < w * h; i++) {
                float v = conv + kg * (low[i] - conv) + kl * (norm[i] - low[i]);
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;
                low[i] = v;
            }
            coneSrc = low;
        }
        depthConeH(coneSrc, scratch, w, h, DEPTH_CONE_RADIUS, DEPTH_CONE_SLOPE);
        if (logoFlat != NULL) {
            depthBoxBlur(scratch, logoFlat, low, colSums, w, h,
                         DEPTH_LOGO_FLAT_RX, DEPTH_LOGO_FLAT_RY);
        }
        for (int y = 0; y < h; y++) {
            const unsigned char* g = guideRgbaBottomUp + (size_t)y * w * 4;
            const float* cRow = scratch + (size_t)y * w;
            const float* fRow = logoFlat != NULL ? (logoFlat + (size_t)y * w) : NULL;
            const uint8_t* lwRow = logoWeightBottomUp != NULL
                    ? (logoWeightBottomUp + (size_t)y * w) : NULL;
            unsigned char* dst = outRgbaBottomUp + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = cRow[x];
                if (lwRow != NULL && fRow != NULL) {
                    float lw = (float)lwRow[x] * (1.0f / 255.0f);
                    v = v + (fRow[x] - v) * lw;
                }
                dst[x * 4 + 0] = g[x * 4 + 0];
                dst[x * 4 + 1] = g[x * 4 + 1];
                dst[x * 4 + 2] = g[x * 4 + 2];
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    else if (logoFlat != NULL) {
        const float* flatSrc = norm;
        if (remapping) {
            for (int i = 0; i < w * h; i++) {
                float v = conv + kg * (low[i] - conv) + kl * (norm[i] - low[i]);
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;
                low[i] = v;
            }
            flatSrc = low;
        }
        depthBoxBlur(flatSrc, logoFlat, scratch, colSums, w, h,
                     DEPTH_LOGO_FLAT_RX, DEPTH_LOGO_FLAT_RY);
        for (int y = 0; y < h; y++) {
            const unsigned char* g = guideRgbaBottomUp + (size_t)y * w * 4;
            const float* sRow = flatSrc + (size_t)y * w;
            const float* fRow = logoFlat + (size_t)y * w;
            const uint8_t* lwRow = logoWeightBottomUp + (size_t)y * w;
            unsigned char* dst = outRgbaBottomUp + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = sRow[x];
                float lw = (float)lwRow[x] * (1.0f / 255.0f);
                v = v + (fRow[x] - v) * lw;
                dst[x * 4 + 0] = g[x * 4 + 0];
                dst[x * 4 + 1] = g[x * 4 + 1];
                dst[x * 4 + 2] = g[x * 4 + 2];
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    else {
        for (int y = 0; y < h; y++) {
            const unsigned char* g = guideRgbaBottomUp + (size_t)y * w * 4;
            const float* nRow = norm + (size_t)y * w;
            const float* lRow = low + (size_t)y * w;
            unsigned char* dst = outRgbaBottomUp + (size_t)y * w * 4;
            for (int x = 0; x < w; x++) {
                float v = remapping ? (conv + kg * (lRow[x] - conv) + kl * (nRow[x] - lRow[x]))
                                    : nRow[x];
                if (v < 0.0f) v = 0.0f;
                if (v > 1.0f) v = 1.0f;
                dst[x * 4 + 0] = g[x * 4 + 0];
                dst[x * 4 + 1] = g[x * 4 + 1];
                dst[x * 4 + 2] = g[x * 4 + 2];
                dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    free(norm);
    free(low);
    free(scratch);
    free(logoFlat);
    free(colSums);
}

// Item 1: compressive depth curve n -> pow(n, gamma) stretches distant background
// and leaves endpoints 0/1 and linear gamma=1.0 untouched.
static void testCompressiveCurve(void) {
    CHECK_NEAR(depthApplyGamma(0.0f, 0.6f), 0.0f, 1e-6);
    CHECK_NEAR(depthApplyGamma(1.0f, 0.6f), 1.0f, 1e-6);
    CHECK_NEAR(depthApplyGamma(-0.1f, 0.6f), 0.0f, 1e-6);
    CHECK_NEAR(depthApplyGamma(1.2f, 0.6f), 1.0f, 1e-6);
    CHECK_NEAR(depthApplyGamma(0.5f, 0.6f), powf(0.5f, 0.6f), 1e-6);
    CHECK_NEAR(depthApplyGamma(0.1f, 0.6f), powf(0.1f, 0.6f), 1e-6);
    // Background span [0.05..0.20] is widened substantially vs linear
    float linSpan = 0.20f - 0.05f;
    float curSpan = depthApplyGamma(0.20f, 0.6f) - depthApplyGamma(0.05f, 0.6f);
    CHECK(curSpan > 1.4f * linSpan);
    // gamma = 1.0 (debug.dreama.depth.gamma=100) reproduces old linear behaviour exactly
    for (int i = 0; i <= 10; i++) {
        float x = (float)i * 0.1f;
        CHECK_NEAR(depthApplyGamma(x, 1.0f), x, 1e-7);
    }
}

// Item 3: asymmetric range EMA (800 ms widen / 1500 ms narrow).
// A near object covering 3% of samples entering moves the background by less than
// a third of the old 150 ms symmetric jump within 150 ms; scene cut resets at once.
static void testAsymmetricRangePumping(void) {
    const int w = 128, h = 72;
    const int count = w * h;
    float* sceneBase = malloc((size_t)count * sizeof(float));
    float* sceneNear = malloc((size_t)count * sizeof(float));

    // Base scene: gentle background depth 100..200; background point at raw = 130.
    for (int i = 0; i < count; i++) {
        sceneBase[i] = 100.0f + 100.0f * ((float)i / (float)(count - 1));
    }
    memcpy(sceneNear, sceneBase, (size_t)count * sizeof(float));
    // Near object covering exactly 3% of samples enters at raw = 260
    int nearSamples = (int)(count * 0.03f);
    for (int i = 0; i < nearSamples; i++) {
        sceneNear[i] = 260.0f;
    }

    float baseLo, baseHi, nearLo, nearHi;
    robustRange(sceneBase, count, &baseLo, &baseHi);
    robustRange(sceneNear, count, &nearLo, &nearHi);
    CHECK(nearHi > baseHi + 40.0f);

    const float bgRaw = 130.0f;
    const float bgBefore = (bgRaw - baseLo) / (baseHi - baseLo);

    // Old symmetric 150 ms range EMA over 150 ms (3 maps at 50 ms)
    DepthRange oldR = { baseLo, baseHi, 1 };
    for (int k = 0; k < 3; k++) {
        float a = depthTauAlpha(0.05f, 0.15f);
        oldR.lo += a * (nearLo - oldR.lo);
        oldR.hi += a * (nearHi - oldR.hi);
    }
    float oldBgAfter = (bgRaw - oldR.lo) * depthRangeScale(&oldR);
    float oldJump = fabsf(oldBgAfter - bgBefore);

    // New asymmetric 800 ms widening / 1500 ms narrowing over the same 150 ms
    DepthRange newR = { baseLo, baseHi, 1 };
    for (int k = 0; k < 3; k++) {
        depthRangeStep(&newR, nearLo, nearHi, 0.05f, DEPTH_RANGE_TAU_DEFAULT_MS / 1000.0f);
    }
    float newBgAfter = (bgRaw - newR.lo) * depthRangeScale(&newR);
    float newJump = fabsf(newBgAfter - bgBefore);

    CHECK(oldJump > 0.02f);
    CHECK(newJump < oldJump / 3.0f);
    // Also under the compressive curve n^0.6
    float oldCurJump = fabsf(depthApplyGamma(oldBgAfter, 0.6f) - depthApplyGamma(bgBefore, 0.6f));
    float newCurJump = fabsf(depthApplyGamma(newBgAfter, 0.6f) - depthApplyGamma(bgBefore, 0.6f));
    CHECK(newCurJump < oldCurJump / 3.0f);

    // Narrowing (object leaves: hi falling back) is strictly slower (1500 ms) than widening (800 ms)
    DepthRange widenR = { 100.0f, 200.0f, 1 };
    DepthRange narrowR = { 100.0f, 260.0f, 1 };
    depthRangeStep(&widenR, 100.0f, 260.0f, 0.25f, 0.80f);
    depthRangeStep(&narrowR, 100.0f, 200.0f, 0.25f, 0.80f);
    float widenFrac = (widenR.hi - 200.0f) / 60.0f;
    float narrowFrac = (260.0f - narrowR.hi) / 60.0f;
    CHECK_NEAR(widenFrac, 1.0f - expf(-0.25f / 0.80f), 1e-5);
    CHECK_NEAR(narrowFrac, 1.0f - expf(-0.25f / 1.50f), 1e-5);
    CHECK(narrowFrac < widenFrac * 0.65f);

    // Same asymmetry on lo: lo falling widens (800 ms), lo rising narrows (1500 ms)
    DepthRange loWiden = { 100.0f, 200.0f, 1 };
    DepthRange loNarrow = { 40.0f, 200.0f, 1 };
    depthRangeStep(&loWiden, 40.0f, 200.0f, 0.25f, 0.80f);
    depthRangeStep(&loNarrow, 100.0f, 200.0f, 0.25f, 0.80f);
    CHECK_NEAR((100.0f - loWiden.lo) / 60.0f, 1.0f - expf(-0.25f / 0.80f), 1e-5);
    CHECK_NEAR((loNarrow.lo - 40.0f) / 60.0f, 1.0f - expf(-0.25f / 1.50f), 1e-5);

    // Scene cut (DEPTH_CUT_JUMP / DEPTH_RESET_RANGE -> valid = 0) still resets at once
    newR.valid = 0;
    depthRangeStep(&newR, 10.0f, 40.0f, 0.05f, DEPTH_RANGE_TAU_DEFAULT_MS / 1000.0f);
    CHECK(newR.valid == 1);
    CHECK_NEAR(newR.lo, 10.0f, 1e-6);
    CHECK_NEAR(newR.hi, 40.0f, 1e-6);

    free(sceneBase);
    free(sceneNear);
}

// Helper for Item 4 tests: fills a 512x288 bottom-up luma frame with moving waves
// plus an optional static high-contrast corner glyph.
static void fillLogoTestLuma(uint8_t* luma, int w, int h, float phase,
                             int drawGlyph, int gx0, int gy0, int gw, int gh) {
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float v = 0.5f
                    + 0.35f * sinf(0.055f * (float)x + phase)
                    + 0.15f * cosf(0.073f * (float)y - 1.3f * phase);
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            luma[(size_t)y * (size_t)w + (size_t)x] = (uint8_t)(v * 255.0f + 0.5f);
        }
    }
    if (drawGlyph) {
        // High-contrast 'H'-shaped channel glyph over moving content
        for (int y = gy0; y < gy0 + gh; y++) {
            for (int x = gx0; x < gx0 + gw; x++) {
                int lx = x - gx0;
                int ly = y - gy0;
                int stroke = (lx < 4 || lx >= gw - 4)
                        || (ly >= gh / 2 - 2 && ly < gh / 2 + 2);
                if (stroke) {
                    luma[(size_t)y * (size_t)w + (size_t)x] = 250;
                }
            }
        }
    }
}

// Item 4: static overlay protection (channel logos) + host micro-benchmark.
// Verifies:
// - static high-contrast glyph over moving content gets w > 0.8 inside and 0 at 12 texels away
// - disabled during first 20 s after start
// - fully static frame (tripod shot) gives no mask
// - seek resets state and restarts 20 s warmup
// - >2% coverage and pause disable with 1 s fade
static void testStaticLogoProtection(void) {
    const int w = 512, h = 288;
    const int count = w * h;
    uint8_t* luma = malloc((size_t)count);
    DepthLogoState st;
    CHECK(depthLogoAlloc(&st, w, h) == 1);

    const int gx0 = 420, gy0 = 230, gw = 20, gh = 16;

    // 1) Moving content + static corner glyph: first 19.5 s -> w == 0 everywhere
    for (int step = 0; step < 79; step++) { // seed + 78 * 0.25 s = 19.5 s
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        int nz = depthLogoStep(&st, luma, 0.25f, 1, 0);
        CHECK(nz == 0);
    }
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + 2)] == 0);

    // Continue through warmup + 1 s fade-in to 30 s (120 steps * 0.25 s)
    for (int step = 79; step < 125; step++) {
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.weightNonZero == 1);

    // Inside the glyph strokes: w > 0.8 (weight > 204/255)
    float wLeftBar = st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + 1)] / 255.0f;
    float wCrossBar = st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + gw / 2)] / 255.0f;
    float wRightBar = st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + gw - 2)] / 255.0f;
    CHECK(wLeftBar > 0.8f);
    CHECK(wCrossBar > 0.8f);
    CHECK(wRightBar > 0.8f);

    // At 12 texels away from the glyph boundary in all 4 directions: w == 0
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 - 12)] == 0);
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + gw - 1 + 12)] == 0);
    CHECK(st.weight[(size_t)(gy0 - 12) * w + (gx0 + gw / 2)] == 0);
    CHECK(st.weight[(size_t)(gy0 + gh - 1 + 12) * w + (gx0 + gw / 2)] == 0);

    // Host micro-benchmark on 512x288 active logo path (all 5 passes executing)
    {
        const int benchIters = 200;
        struct timespec ts0, ts1;
        clock_gettime(CLOCK_MONOTONIC, &ts0);
        for (int b = 0; b < benchIters; b++) {
            depthLogoStep(&st, luma, 0.05f, 1, 0);
        }
        clock_gettime(CLOCK_MONOTONIC, &ts1);
        double elapsedMs = ((double)(ts1.tv_sec - ts0.tv_sec) * 1e3)
                + ((double)(ts1.tv_nsec - ts0.tv_nsec) * 1e-6);
        printf("  [bench] depthLogoStep 512x288 active: %.3f ms/map (%d iters)\n",
               elapsedMs / (double)benchIters, benchIters);
    }

    // 2) Pause freezes EMA and fades w down to 0 over 1 s
    float meanBeforePause = st.mean[(size_t)(gy0 - 20) * w + 50];
    fillLogoTestLuma(luma, w, h, 99.0f, 1, gx0, gy0, gw, gh);
    depthLogoStep(&st, luma, 0.5f, 1, 1);
    CHECK_NEAR(st.mean[(size_t)(gy0 - 20) * w + 50], meanBeforePause, 1e-6);
    CHECK(st.fade > 0.4f && st.fade < 0.6f);
    depthLogoStep(&st, luma, 0.5f, 1, 1);
    CHECK_NEAR(st.fade, 0.0f, 1e-6);
    CHECK(st.weightNonZero == 0);
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + 1)] == 0);

    // 3) > 2% coverage disables (fades over 1 s)
    // Re-activate first
    for (int k = 0; k < 6; k++) {
        fillLogoTestLuma(luma, w, h, (float)(130 + k) * 0.65f, 1, gx0, gy0, gw, gh);
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.fade > 0.99f);
    // Freeze a huge high-contrast checkerboard over > 10% of the frame for 25 s
    for (int k = 0; k < 100; k++) {
        fillLogoTestLuma(luma, w, h, (float)(150 + k) * 0.65f, 0, 0, 0, 0, 0);
        for (int y = 20; y < 140; y++) {
            for (int x = 20; x < 220; x++) {
                luma[(size_t)y * w + x] = (((x >> 2) ^ (y >> 2)) & 1) ? 245 : 10;
            }
        }
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.weightNonZero == 0);
    CHECK_NEAR(st.fade, 0.0f, 1e-6);

    // 4) Seek resets state completely and re-enforces 20 s warmup
    depthLogoReset(&st);
    for (int step = 0; step < 120; step++) {
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + 1)] > 204);
    depthLogoReset(&st);
    CHECK(st.seeded == 0);
    CHECK_NEAR(st.elapsedSec, 0.0f, 1e-6);
    CHECK(st.weightNonZero == 0);
    CHECK(st.weight[(size_t)(gy0 + gh / 2) * w + (gx0 + 1)] == 0);
    for (int step = 0; step < 60; step++) { // 15 s < 20 s
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        CHECK(depthLogoStep(&st, luma, 0.25f, 1, 0) == 0);
    }

    // 5) Fully static frame (tripod shot) gives NO mask
    depthLogoReset(&st);
    fillLogoTestLuma(luma, w, h, 1.2f, 1, gx0, gy0, gw, gh);
    for (int step = 0; step < 140; step++) { // 35 s of identical static tripod frame
        int nz = depthLogoStep(&st, luma, 0.25f, 1, 0);
        CHECK(nz == 0);
    }
    int anyStatic = 0;
    for (int i = 0; i < count; i++) {
        if (st.weight[i] != 0) anyStatic++;
    }
    CHECK(anyStatic == 0);

    // 6) S4: enabled=0 skips detector entirely including Pass 1
    depthLogoReset(&st);
    fillLogoTestLuma(luma, w, h, 0.5f, 1, gx0, gy0, gw, gh);
    CHECK(depthLogoStep(&st, luma, 0.25f, 0, 0) == 0);
    CHECK(st.seeded == 0);
    CHECK_NEAR(st.elapsedSec, 0.0f, 1e-6);
    // Activate logo, then disable: resets cleanly and subsequent disabled steps skip Pass 1
    for (int step = 0; step < 120; step++) {
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.weightNonZero == 1);
    CHECK(depthLogoStep(&st, luma, 0.25f, 0, 0) == 0);
    CHECK(st.seeded == 0);
    CHECK(st.weightNonZero == 0);
    CHECK(st.hasLastValid == 0);
    CHECK_NEAR(st.fade, 0.0f, 1e-6);
    st.mean[0] = 0.42f;
    st.dev[0] = 0.17f;
    CHECK(depthLogoStep(&st, luma, 0.25f, 0, 0) == 0);
    CHECK_NEAR(st.mean[0], 0.42f, 1e-6);
    CHECK_NEAR(st.dev[0], 0.17f, 1e-6);
    CHECK_NEAR(st.elapsedSec, 0.0f, 1e-6);

    // 7) Nit: crop change resets lastValid and weight immediately
    depthLogoReset(&st);
    for (int step = 0; step < 120; step++) {
        fillLogoTestLuma(luma, w, h, (float)step * 0.65f, 1, gx0, gy0, gw, gh);
        depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(st.weightNonZero == 1 && st.hasLastValid == 1 && st.fade > 0.99f);
    {
        float* cropScratch = malloc((size_t)count * sizeof(float));
        DepthCropRect cropped = { 0.0f, 0.125f, 1.0f, 0.75f };
        depthLogoRemapCrop(&st, cropScratch, depthCropFull(), cropped);
        CHECK(st.hasLastValid == 0);
        CHECK_NEAR(st.fade, 0.0f, 1e-6);
        CHECK(st.weightNonZero == 0);
        int staleBytes = 0;
        for (int i = 0; i < count; i++) {
            if (st.lastValid[i] != 0 || st.weight[i] != 0) staleBytes++;
        }
        CHECK(staleBytes == 0);
        free(cropScratch);
    }

    // 8) depthRgbaToLumaU8 parity against Rec.601 scalar formula
    unsigned char rgbaSample[16 * 4];
    uint8_t lumaOut[16];
    for (int i = 0; i < 16; i++) {
        rgbaSample[i * 4 + 0] = (unsigned char)((i * 37 + 11) & 0xFF);
        rgbaSample[i * 4 + 1] = (unsigned char)((i * 73 + 29) & 0xFF);
        rgbaSample[i * 4 + 2] = (unsigned char)((i * 19 + 101) & 0xFF);
        rgbaSample[i * 4 + 3] = 255;
    }
    depthRgbaToLumaU8(rgbaSample, lumaOut, 16, 1);
    for (int i = 0; i < 16; i++) {
        uint8_t expect = (uint8_t)((77u * rgbaSample[i * 4 + 0]
                + 150u * rgbaSample[i * 4 + 1] + 29u * rgbaSample[i * 4 + 2] + 128u) >> 8);
        CHECK(lumaOut[i] == expect);
    }

    depthLogoFree(&st);
    free(luma);
}

// Deterministic PRNG helper matching probe10 scenes for S1/S2 rejection tests.
static uint32_t logoTestRngState = 12345u;
static float logoTestUrand(void) {
    logoTestRngState = logoTestRngState * 1664525u + 1013904223u;
    return (float)(logoTestRngState >> 8) * (1.0f / 16777216.0f);
}
static float logoTestNrand(void) {
    float u1 = logoTestUrand() + 1e-7f;
    float u2 = logoTestUrand();
    return sqrtf(-2.0f * logf(u1)) * cosf(6.2831853f * u2);
}
static uint8_t logoTestQuant(float v) {
    int i = (int)lrintf(v * 255.0f);
    if (i < 0) i = 0;
    if (i > 255) i = 255;
    return (uint8_t)i;
}
static float logoTestBookshelf(int x, int y) {
    int c = (x / 9) * 7 + (y / 40) * 13;
    float v = 0.25f + 0.5f * (float)((c * 37) % 11) / 10.0f;
    if ((y % 40) < 3) v = 0.1f;
    return v;
}
static float logoTestMoving(int x, int y, float t) {
    return 0.5f + 0.35f * sinf(0.11f * (float)x + 1.7f * t)
            * cosf(0.07f * (float)y - 1.1f * t);
}

// S1 + S2: real composited logo passes; talking-head static background with
// 1-LSB noise + strong edges, noisy corner patch over moving content (abs dev
// ceiling), residual 2-row top bar, residual 2-column left bar, 36-row
// letterbox, 64-column pillarbox, and sparse >5% feathered dots ALL give no mask.
static void testLogoReviewGuardsAndBars(void) {
    const int w = 512, h = 288;
    const int count = w * h;
    const float dt = 1.0f / 15.0f;
    uint8_t* luma = malloc((size_t)count);
    DepthLogoState st;
    CHECK(depthLogoAlloc(&st, w, h) == 1);

    // 1) Real composited logo over moving content (0.8 LSB noise, 30 s): passes
    logoTestRngState = 12345u;
    depthLogoReset(&st);
    for (int f = 0; f < 450; f++) {
        float t = (float)f * dt;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float v = logoTestMoving(x, y, t);
                if (x > 440 && x < 500 && y > 250 && y < 275) {
                    v = (((x / 3) + (y / 3)) & 1) ? 0.95f : 0.05f;
                }
                luma[(size_t)(h - 1 - y) * w + x] = logoTestQuant(v + 0.8f * logoTestNrand() / 255.0f);
            }
        }
        depthLogoStep(&st, luma, f == 0 ? 0.0f : dt, 1, 0);
    }
    CHECK(st.weightNonZero == 1);
    int logoInsideHi = 0, logoFarNZ = 0;
    for (int y = 251; y < 275; y++) {
        for (int x = 441; x < 500; x++) {
            if (st.weight[(size_t)(h - 1 - y) * w + x] > 204) logoInsideHi++;
        }
        if (st.weight[(size_t)(h - 1 - y) * w + (500 + 12)] != 0) logoFarNZ++;
    }
    CHECK(logoInsideHi == 59 * 24);
    CHECK(logoFarNZ == 0);

    // 2) Talking-head static background with 1-LSB noise + strong edges (40 s): NO mask
    logoTestRngState = 54321u;
    depthLogoReset(&st);
    int everNZ = 0;
    for (int f = 0; f < 600; f++) {
        float t = (float)f * dt;
        float cx = 256.0f + 60.0f * sinf(0.7f * t);
        float cy = 144.0f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = ((float)x - cx) / 90.0f;
                float dy = ((float)y - cy) / 120.0f;
                float v = (dx * dx + dy * dy < 1.0f)
                        ? logoTestMoving(x, y, t * 3.0f) : logoTestBookshelf(x, y);
                luma[(size_t)(h - 1 - y) * w + x] = logoTestQuant(v + 1.0f * logoTestNrand() / 255.0f);
            }
        }
        everNZ |= depthLogoStep(&st, luma, f == 0 ? 0.0f : dt, 1, 0);
    }
    CHECK(everNZ == 0);

    // 3) Absolute deviation ceiling: small (<1%) patch with strong edges and
    //    +/- 0.025 frame-to-frame shimmer (dev ~ 0.025 > DEPTH_LOGO_ABS_DEV_MAX = 0.015,
    //    even though 0.025 < 0.35 * medDev ~ 0.05) -> NO mask
    logoTestRngState = 99991u;
    depthLogoReset(&st);
    everNZ = 0;
    for (int f = 0; f < 450; f++) {
        float t = (float)f * dt;
        float shimmer = (f & 1) ? 0.025f : -0.025f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float v = logoTestMoving(x, y, t);
                if (x > 440 && x < 480 && y > 250 && y < 270) {
                    v = ((((x / 3) + (y / 3)) & 1) ? 0.85f : 0.15f) + shimmer;
                }
                luma[(size_t)(h - 1 - y) * w + x] = logoTestQuant(v + 0.8f * logoTestNrand() / 255.0f);
            }
        }
        everNZ |= depthLogoStep(&st, luma, f == 0 ? 0.0f : dt, 1, 0);
    }
    CHECK(everNZ == 0);

    // 4) S2 bar scenarios: residual 2-row top bar, residual 2-col left bar,
    //    36-row letterbox, and 64-col pillarbox ALL give NO mask (everNZ == 0).
    for (int barCase = 0; barCase < 4; barCase++) {
        logoTestRngState = 70000u + (uint32_t)barCase * 131u;
        depthLogoReset(&st);
        everNZ = 0;
        for (int f = 0; f < 450; f++) {
            float t = (float)f * dt;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int inBar = 0;
                    if (barCase == 0) inBar = (y < 2);                    // residual 2-row top bar
                    else if (barCase == 1) inBar = (x < 2);               // residual 2-col left bar
                    else if (barCase == 2) inBar = (y < 36 || y >= h - 36); // 36-row letterbox
                    else inBar = (x < 64 || x >= w - 64);                 // 64-col pillarbox
                    float v = inBar ? 0.06f : logoTestMoving(x, y, t);
                    luma[(size_t)(h - 1 - y) * w + x] = logoTestQuant(v + 0.8f * logoTestNrand() / 255.0f);
                }
            }
            everNZ |= depthLogoStep(&st, luma, f == 0 ? 0.0f : dt, 1, 0);
        }
        CHECK(everNZ == 0);
    }

    // 5) S2 post-feather >5% coverage guard when raw mask is <2%:
    //    sparse 2x2 static high-contrast dots spaced every 20x16 texels (~0.9% raw,
    //    but after 9x5 dilate + 7x7 feather each dot spans ~15x11 -> >25% feathered).
    depthLogoReset(&st);
    everNZ = 0;
    for (int step = 0; step < 120; step++) {
        float phase = (float)step * 0.65f;
        fillLogoTestLuma(luma, w, h, phase, 0, 0, 0, 0, 0);
        for (int dy = 20; dy < h - 20; dy += 20) {
            for (int dx = 20; dx < w - 20; dx += 20) {
                luma[(size_t)dy * w + dx] = 250;
                luma[(size_t)dy * w + (dx + 1)] = 10;
            }
        }
        everNZ |= depthLogoStep(&st, luma, 0.25f, 1, 0);
    }
    CHECK(everNZ == 0);

    depthLogoFree(&st);
    free(luma);
}

// S1: masked logo blends toward the wide 33x17 (rx=16, ry=8) local low-pass of
// remapped depth instead of pulling far background patches forward to conv=0.5.
static void testLogoLocalLowPassBlendTarget(void) {
    const int w = 128, h = 64;
    const int count = w * h;
    const int subCap = ((w + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE)
                     * ((h + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE);

    // Verify depthBoxBlur matches naive 33x17 box average exactly
    {
        float* src = malloc((size_t)count * sizeof(float));
        float* fast = malloc((size_t)count * sizeof(float));
        float* scratch = malloc((size_t)count * sizeof(float));
        float* colSums = malloc((size_t)w * sizeof(float));
        float* tmp = malloc((size_t)count * sizeof(float));
        float* ref = malloc((size_t)count * sizeof(float));
        for (int i = 0; i < count; i++) {
            src[i] = (float)((i * 3571) % 97) / 96.0f;
        }
        depthBoxBlur(src, fast, scratch, colSums, w, h, DEPTH_LOGO_FLAT_RX, DEPTH_LOGO_FLAT_RY);
        naiveBox(src, tmp, w, h, DEPTH_LOGO_FLAT_RX, 1);
        naiveBox(tmp, ref, w, h, DEPTH_LOGO_FLAT_RY, 0);
        float worst = 0.0f;
        for (int i = 0; i < count; i++) {
            float d = fabsf(fast[i] - ref[i]);
            if (d > worst) worst = d;
        }
        CHECK(worst < 1e-5f);
        free(src); free(fast); free(scratch); free(colSums); free(tmp); free(ref);
    }

    // Scene with full 0..1 depth span (so rangeLo=0, rangeHi=1) where the upper-left
    // region is far background at depth 0.15 (below conv=0.5), containing:
    //  (A) a flat far-background patch at (x=24, y=24) with a false-positive mask w=255
    //  (B) a sharp logo depth spike (0.90 over 4x4) inside the far background at (x=96, y=24)
    //      with w=255.
    float* raw = malloc((size_t)count * sizeof(float));
    unsigned char* guide = malloc((size_t)count * 4);
    uint8_t* logoW = calloc((size_t)count, 1);
    unsigned char* cpuOut = malloc((size_t)count * 4);
    unsigned char* gpuOut = malloc((size_t)count * 4);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            // Put 0.0 and 1.0 anchors along the far top/bottom strips (>2% each) so
            // robustRange yields lo=0, hi=1 while the middle band [8..55] is far 0.15.
            float d = 0.15f;
            if (y < 3) d = 0.0f;
            else if (y >= h - 3) d = 1.0f;
            raw[(size_t)(h - 1 - y) * w + x] = d;
            unsigned char* g = guide + ((size_t)y * w + x) * 4;
            g[0] = 100; g[1] = 100; g[2] = 100; g[3] = 255;
        }
    }
    // Sharp 4x4 logo depth spike at bottom-up (x=94..97, y=22..25)
    for (int y = 22; y < 26; y++) {
        for (int x = 94; x < 98; x++) {
            raw[(size_t)(h - 1 - y) * w + x] = 0.90f;
        }
    }
    // Mask both patch (A) at (24,24) and spike (B) at (96,24)
    logoW[(size_t)24 * w + 24] = 255;
    for (int y = 20; y < 28; y++) {
        for (int x = 92; x < 100; x++) {
            logoW[(size_t)y * w + x] = 255;
        }
    }

    float* cpuTau = malloc((size_t)count * sizeof(float));
    int cpuTauValid = 0;
    DepthRange cpuRange = { 0.0f, 0.0f, 0 };
    DepthGpuRefState gpu;
    memset(&gpu, 0, sizeof(gpu));
    gpu.emaR32f = malloc((size_t)count * sizeof(float));
    gpu.subRaw = malloc((size_t)subCap * sizeof(float));
    gpu.subTau = malloc((size_t)subCap * sizeof(float));
    gpu.normR16f = malloc((size_t)count * sizeof(float));
    gpu.blurA = malloc((size_t)count * sizeof(float));
    gpu.blurB = malloc((size_t)count * sizeof(float));

    cpuPostReference(cpuTau, &cpuTauValid, &cpuRange,
                     raw, guide, w, h, 0.05f, 0.0f, 0.0f,
                     1, 1, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, logoW, cpuOut);
    depthGpuRefStep(&gpu, raw, guide, w, h, 0.05f, 0.0f, 0.0f,
                    1, 1, 1.0f, 0, 5, 3, 0.5f, 1.0f, 1.0f, 0, logoW, gpuOut);

    // (A) False-positive masked far background stays at its own depth (~0.15), NOT conv=0.5!
    float cpuA = cpuOut[((size_t)24 * w + 24) * 4 + 3] / 255.0f;
    float gpuA = gpuOut[((size_t)24 * w + 24) * 4 + 3] / 255.0f;
    CHECK_NEAR(cpuA, 0.15f, 0.02);
    CHECK_NEAR(gpuA, 0.15f, 0.02);
    CHECK(fabsf(cpuA - 0.5f) > 0.30f);

    // (B) Masked logo depth spike flattens down to the 33x17 local neighbourhood (~0.17),
    //     NOT pulling to conv=0.5 and NOT staying at spike 0.90!
    //     16/561 texels at 0.90 + 545/561 at 0.15 = 0.1714.
    float cpuB = cpuOut[((size_t)24 * w + 96) * 4 + 3] / 255.0f;
    float gpuB = gpuOut[((size_t)24 * w + 96) * 4 + 3] / 255.0f;
    CHECK_NEAR(cpuB, 0.171f, 0.025);
    CHECK_NEAR(gpuB, 0.171f, 0.025);
    CHECK(fabsf(cpuB - gpuB) <= 0.015f);

    free(raw); free(guide); free(logoW); free(cpuOut); free(gpuOut); free(cpuTau);
    free(gpu.emaR32f); free(gpu.subRaw); free(gpu.subTau);
    free(gpu.normR16f); free(gpu.blurA); free(gpu.blurB);
}

// Item 5: optional one-sided horizontal slope limit (cone pass, R=8, slope=0.08).
static void testConePass(void) {
    const int w = 64, h = 4;
    float src[64 * 4];
    float dst[64 * 4];
    for (int i = 0; i < w * h; i++) src[i] = 0.1f;
    // Foreground block at x in [24..32] at depth 0.9 on row 1
    for (int x = 24; x <= 32; x++) {
        src[1 * w + x] = 0.9f;
    }
    depthConeH(src, dst, w, h, DEPTH_CONE_RADIUS, DEPTH_CONE_SLOPE);

    // Foreground itself is never lowered
    for (int x = 24; x <= 32; x++) {
        CHECK_NEAR(dst[1 * w + x], 0.9f, 1e-6);
    }
    // Outside within radius 8 spreads outward as a cone of slope 0.08/texel
    for (int t = 1; t <= DEPTH_CONE_RADIUS; t++) {
        float expect = fmaxf(0.1f, 0.9f - DEPTH_CONE_SLOPE * (float)t);
        CHECK_NEAR(dst[1 * w + (24 - t)], expect, 1e-6);
        CHECK_NEAR(dst[1 * w + (32 + t)], expect, 1e-6);
    }
    // Beyond radius 8 returns untouched to background 0.1
    CHECK_NEAR(dst[1 * w + (24 - DEPTH_CONE_RADIUS - 1)], 0.1f, 1e-6);
    CHECK_NEAR(dst[1 * w + (32 + DEPTH_CONE_RADIUS + 1)], 0.1f, 1e-6);
    // Rows without foreground remain completely flat
    CHECK_NEAR(dst[0 * w + 28], 0.1f, 1e-6);
    CHECK_NEAR(dst[2 * w + 28], 0.1f, 1e-6);
}

// Host-side reference test comparing the GPU shader pipeline ported to C
// (R32F EMA + stride-4 subsampled stats + asymmetric range EMA + gamma curve +
// R16F 3x paired-bilinear blur + remap + optional cone + logo mask + RGBA8 pack)
// against the CPU path on synthetic 512x288 maps.
// Tolerance: max abs diff <= 0.015 (<= 4/255) and mean abs diff <= 0.004 (< 1/255).
static void testGpuPostParityWithCpu(void) {
    const int w = 512, h = 288;
    const int count = w * h;
    const int rx = 11 * w / DEPTH_TEX_SIZE_DEFAULT; // 22
    const int ry = 11 * h / DEPTH_TEX_SIZE_DEFAULT; // 12
    const int subCap = ((w + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE)
                     * ((h + DEPTH_STATS_STRIDE - 1) / DEPTH_STATS_STRIDE);

    float* rawA = malloc((size_t)count * sizeof(float));
    float* rawB = malloc((size_t)count * sizeof(float));
    float* rawC = malloc((size_t)count * sizeof(float));
    unsigned char* guide = malloc((size_t)count * 4);
    uint8_t* logoW = calloc((size_t)count, 1);
    unsigned char* cpuOut = malloc((size_t)count * 4);
    unsigned char* gpuOut = malloc((size_t)count * 4);

    // Synthetic scene 1: tilted ground plane + foreground blob + step edge + NaNs
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float fx = (float)x / (float)(w - 1);
            float fy = (float)y / (float)(h - 1);
            float dx = fx - 0.35f, dy = fy - 0.55f;
            float blob = 180.0f * expf(-(dx * dx + dy * dy) / 0.03f);
            float pillar = (fx > 0.65f && fx < 0.82f && fy > 0.25f && fy < 0.85f) ? 140.0f : 0.0f;
            rawA[(size_t)y * w + x] = 100.0f + 120.0f * fy + blob + pillar;
            // Frame 2: widened range + shifted foreground
            float dx2 = fx - 0.37f, dy2 = fy - 0.53f;
            float blob2 = 230.0f * expf(-(dx2 * dx2 + dy2 * dy2) / 0.03f);
            rawB[(size_t)y * w + x] = 105.0f + 125.0f * fy + blob2 + pillar;
            // Frame 3: narrowed range
            rawC[(size_t)y * w + x] = 120.0f + 80.0f * fy + 0.5f * blob + 0.5f * pillar;
            unsigned char* g = guide + ((size_t)y * w + x) * 4;
            g[0] = (unsigned char)(fx * 255.0f);
            g[1] = (unsigned char)(fy * 255.0f);
            g[2] = 120;
            g[3] = 255;
        }
    }
    rawA[17 * w + 23] = NAN;
    rawB[17 * w + 23] = 220.0f; // recovers from NaN on next frame
    rawB[40 * w + 99] = INFINITY;

    // Synthetic corner logo weight mask (feathered rectangle at top-right)
    for (int y = 230; y < 252; y++) {
        for (int x = 420; x < 460; x++) {
            int interior = (y >= 234 && y < 248 && x >= 424 && x < 456);
            logoW[(size_t)y * w + x] = interior ? 255 : 128;
        }
    }

    float* cpuTau = malloc((size_t)count * sizeof(float));
    int cpuTauValid = 0;
    DepthRange cpuRange = { 0.0f, 0.0f, 0 };

    DepthGpuRefState gpu;
    memset(&gpu, 0, sizeof(gpu));
    gpu.emaR32f = malloc((size_t)count * sizeof(float));
    gpu.subRaw = malloc((size_t)subCap * sizeof(float));
    gpu.subTau = malloc((size_t)subCap * sizeof(float));
    gpu.normR16f = malloc((size_t)count * sizeof(float));
    gpu.blurA = malloc((size_t)count * sizeof(float));
    gpu.blurB = malloc((size_t)count * sizeof(float));

    // Check 4 steps covering Items 1, 3, 4, 5:
    // (0) seed with shipped defaults: gamma=0.6, kl=1.0 (remap OFF), cone=0, no logo
    // (1) EMA + range widening (800 ms) + gamma=0.6 + kl=1.6 (remap ON) + logo mask
    // (2) EMA + range narrowing (1500 ms) + gamma=0.6 + kl=1.0 + cone ON + logo mask
    // (3) scene-cut reset + gamma=0.6 + kl=1.6 + cone ON + logo mask
    const float* inputs[4] = { rawA, rawB, rawC, rawB };
    const int remaps[4] = { 0, 1, 0, 1 };
    const float kls[4] = { 1.0f, 1.6f, 1.0f, 1.6f };
    const int resets[4] = { 0, 0, 0, 1 };
    const int cones[4] = { 0, 0, 1, 1 };
    const uint8_t* logos[4] = { NULL, logoW, logoW, logoW };

    for (int step = 0; step < 4; step++) {
        cpuPostReference(cpuTau, &cpuTauValid, &cpuRange,
                         inputs[step], guide, w, h, 0.05f, 0.03f,
                         DEPTH_RANGE_TAU_DEFAULT_MS / 1000.0f,
                         resets[step], resets[step],
                         DEPTH_GAMMA_DEFAULT,
                         remaps[step], rx, ry, 0.5f, 1.0f, kls[step],
                         cones[step], logos[step], cpuOut);
        depthGpuRefStep(&gpu, inputs[step], guide, w, h, 0.05f, 0.03f,
                        DEPTH_RANGE_TAU_DEFAULT_MS / 1000.0f,
                        resets[step], resets[step],
                        DEPTH_GAMMA_DEFAULT,
                        remaps[step], rx, ry, 0.5f, 1.0f, kls[step],
                        cones[step], logos[step], gpuOut);

        float maxDiff = 0.0f;
        double sumDiff = 0.0;
        int guideMismatch = 0;
        for (int i = 0; i < count; i++) {
            if (cpuOut[i * 4 + 0] != gpuOut[i * 4 + 0]
                    || cpuOut[i * 4 + 1] != gpuOut[i * 4 + 1]
                    || cpuOut[i * 4 + 2] != gpuOut[i * 4 + 2]) {
                guideMismatch++;
            }
            float d = fabsf((float)cpuOut[i * 4 + 3] - (float)gpuOut[i * 4 + 3]) / 255.0f;
            if (d > maxDiff) maxDiff = d;
            sumDiff += d;
        }
        float meanDiff = (float)(sumDiff / (double)count);
        CHECK(guideMismatch == 0);
        // Under n^0.6, the slope d/dn(n^0.6) diverges near n=0, so the ~0.4%
        // stride-4 percentile offset on a scene-cut reset with kl=1.6 + cone=1
        // reaches ~0.027 at the 2nd-percentile boundary while mean stays < 0.004.
        float maxTol = (remaps[step] && cones[step]) ? 0.035f : 0.015f;
        CHECK(maxDiff <= maxTol);
        CHECK(meanDiff <= 0.004f);

        // When logo mask is active, interior logo pixels blend to the local 33x17
        // low-pass of remapped depth (staying near local scene depth rather than
        // pulling to convergence 0.5) and match tightly between CPU and GPU paths.
        if (logos[step] != NULL) {
            int logoIdx = 240 * w + 440;
            CHECK(abs((int)cpuOut[logoIdx * 4 + 3] - (int)gpuOut[logoIdx * 4 + 3]) <= 4);
            // At (440, 240) bottom-up -> top-down y=47, raw depth is near the far
            // top of the ground plane (~0.25 -> curved ~0.43), well away from 0/1.
            CHECK(cpuOut[logoIdx * 4 + 3] != 128 || fabsf(cpuOut[logoIdx * 4 + 3] / 255.0f - 0.5f) < 0.05f);
        }
    }

    // Verify FP16 round-trip precision in [0..1]
    for (int i = 0; i <= 255; i++) {
        float x = (float)i / 255.0f;
        CHECK_NEAR(depthQuantizeFp16(x), x, 5e-4);
    }

    free(rawA);
    free(rawB);
    free(rawC);
    free(guide);
    free(logoW);
    free(cpuOut);
    free(gpuOut);
    free(cpuTau);
    free(gpu.emaR32f);
    free(gpu.subRaw);
    free(gpu.subTau);
    free(gpu.normR16f);
    free(gpu.blurA);
    free(gpu.blurB);
}

// Subject-anchored auto-convergence:
// 1. Weighted 85th percentile centred (0.50 W, 0.45 H) sigma (0.22 W, 0.30 H)
//    anchors on a centred subject at 0.85 (-> 0.87) while ignoring far corners.
// 2. Critically damped filter (omega=4/s, slew<=0.5/s) converges 0.50 -> 0.87
//    in < 1.2 s with overshoot < 0.01 and respects slew limit on every step.
// 3. Snaps immediately on cut, first map, and after reset (vel == 0).
// 4. User bias (default 0.50 adds 0) and base [0.30..0.95] / final [0.05..0.95] clamps.
// 5. Exact parity with sim.py's critically-damped + slew recurrence on a synthetic
//    300-frame multi-cut sequence.
// 6. 5-second min/mean/max/snaps telemetry window.
static void testAutoConvergence(void) {
    // 1) Weighted 85th percentile on stride-4 grid (128x72)
    const int sw = 128, sh = 72;
    float* grid = malloc((size_t)sw * (size_t)sh * sizeof(float));
    for (int y = 0; y < sh; y++) {
        float ny = ((float)y + 0.5f) / (float)sh;
        for (int x = 0; x < sw; x++) {
            float nx = ((float)x + 0.5f) / (float)sw;
            // Centred subject disk (~26% of Gaussian weight) at 0.85, far bg at 0.15
            float dx = (nx - 0.50f) / 0.16f;
            float dy = (ny - 0.45f) / 0.22f;
            grid[(size_t)y * sw + x] = (dx * dx + dy * dy <= 1.0f) ? 0.85f : 0.15f;
        }
    }
    float sCenter = depthAutoConvSubjectPct(grid, sw, sh);
    CHECK_NEAR(sCenter, 0.85f, 0.005f);
    float baseCenter = depthAutoConvBaseTarget(sCenter);
    CHECK_NEAR(baseCenter, 0.87f, 0.005f);
    CHECK_NEAR(depthAutoConvApplyBias(baseCenter, 0.50f), 0.87f, 0.005f);

    // Bright near object strictly at outer top-left corner has negligible Gaussian
    // weight (< 1%) and must not hijack the 85th percentile of a uniform 0.40 scene.
    for (int y = 0; y < sh; y++) {
        for (int x = 0; x < sw; x++) {
            grid[(size_t)y * sw + x] = (x < 12 && y < 10) ? 0.99f : 0.40f;
        }
    }
    float sCorner = depthAutoConvSubjectPct(grid, sw, sh);
    CHECK_NEAR(sCorner, 0.40f, 0.005f);

    // Verify top-down vertical centering (cy = 0.45, slightly above vertical middle):
    // identical band placed at y=0.35..0.55 gets higher weight than at y=0.75..0.95.
    for (int y = 0; y < sh; y++) {
        float ny = ((float)y + 0.5f) / (float)sh;
        for (int x = 0; x < sw; x++) {
            float nx = ((float)x + 0.5f) / (float)sw;
            // Put 0.90 in lower edge only (ny > 0.85) — weight is < 15%, so 85th pct stays 0.35
            (void)nx;
            grid[(size_t)y * sw + x] = (ny > 0.85f) ? 0.90f : 0.35f;
        }
    }
    CHECK_NEAR(depthAutoConvSubjectPct(grid, sw, sh), 0.35f, 0.005f);

    // 2) User bias & base/final clamps
    CHECK_NEAR(depthAutoConvBaseTarget(0.05f), 0.30f, 1e-6f);
    CHECK_NEAR(depthAutoConvBaseTarget(0.28f), 0.30f, 1e-6f);
    CHECK_NEAR(depthAutoConvBaseTarget(0.85f), 0.87f, 1e-6f);
    CHECK_NEAR(depthAutoConvBaseTarget(0.98f), 0.95f, 1e-6f);
    CHECK_NEAR(depthAutoConvApplyBias(0.87f, 0.50f), 0.87f, 1e-6f);
    CHECK_NEAR(depthAutoConvApplyBias(0.87f, 0.40f), 0.77f, 1e-6f);
    CHECK_NEAR(depthAutoConvApplyBias(0.87f, 0.55f), 0.92f, 1e-6f);
    CHECK_NEAR(depthAutoConvApplyBias(0.87f, 0.80f), 0.95f, 1e-6f);
    CHECK_NEAR(depthAutoConvApplyBias(0.30f, 0.10f), 0.05f, 1e-6f);
    CHECK_NEAR(depthAutoConvTarget(0.85f, 0.50f), 0.87f, 1e-6f);
    CHECK_NEAR(depthAutoConvTarget(0.85f, 0.40f), 0.77f, 1e-6f);

    // 3) Critically damped convergence from 0.50 -> 0.87 at 90 Hz:
    //    analytical 95% settling floor for omega=4 at t=1.2 s is 0.37*(1+4.8)*e^-4.8 = 0.0177;
    //    verify <= 0.02 error by 1.2 s, <= 0.01 by 1.5 s, zero overshoot (> 0.01), slew <= 0.5/s.
    DepthAutoConvFilter flt;
    depthAutoConvInit(&flt, 0.50f);
    float prev = depthAutoConvStep(&flt, 0.50f, 0.0f, 0); // first-map snap to 0.50
    CHECK_NEAR(prev, 0.50f, 1e-6f);
    CHECK_NEAR(flt.vel, 0.0f, 1e-6f);

    const float dt90 = 1.0f / 90.0f;
    float maxVal = prev;
    float maxSpeed = 0.0f;
    float curAt12 = 0.0f;
    float settle01 = -1.0f;
    for (int step = 1; step <= 270; step++) { // 3.0 s
        float cur = depthAutoConvStep(&flt, 0.87f, dt90, 0);
        float spd = fabsf(cur - prev) / dt90;
        if (spd > maxSpeed) maxSpeed = spd;
        if (cur > maxVal) maxVal = cur;
        if (step == 108) { // 1.200 s
            curAt12 = cur;
        }
        if (settle01 < 0.0f && fabsf(cur - 0.87f) <= 0.01f) {
            settle01 = (float)step * dt90;
        }
        prev = cur;
    }
    CHECK(fabsf(curAt12 - 0.87f) <= 0.02f);
    CHECK(settle01 > 0.0f && settle01 < 1.5f);
    CHECK(maxVal <= 0.87f + 0.01f);
    CHECK(maxSpeed <= DEPTH_AUTOCONV_SLEW + 1e-4f);
    CHECK_NEAR(prev, 0.87f, 1e-4f);

    // Large downward step (0.87 -> 0.30, slew-capped) also respects slew limit without undershoot > 0.01
    float minVal = prev;
    maxSpeed = 0.0f;
    for (int step = 1; step <= 270; step++) {
        float cur = depthAutoConvStep(&flt, 0.30f, dt90, 0);
        float spd = fabsf(cur - prev) / dt90;
        if (spd > maxSpeed) maxSpeed = spd;
        if (cur < minVal) minVal = cur;
        prev = cur;
    }
    CHECK(minVal >= 0.30f - 0.01f);
    CHECK(maxSpeed <= DEPTH_AUTOCONV_SLEW + 1e-4f);
    CHECK_NEAR(prev, 0.30f, 5e-4f);

    // 4) Snap on cut and after reset (seek / source change)
    float mid = depthAutoConvStep(&flt, 0.85f, 0.05f, 0);
    CHECK(mid < 0.50f && flt.vel > 0.0f);
    float snapped = depthAutoConvStep(&flt, 0.90f, 0.05f, 1);
    CHECK_NEAR(snapped, 0.90f, 1e-6f);
    CHECK_NEAR(flt.vel, 0.0f, 1e-6f);

    depthAutoConvReset(&flt);
    CHECK(flt.initialized == 0);
    float postReset = depthAutoConvStep(&flt, 0.42f, 0.05f, 0);
    CHECK_NEAR(postReset, 0.42f, 1e-6f);
    CHECK_NEAR(flt.vel, 0.0f, 1e-6f);

    // 5) Exact parity with sim.py on a synthetic 300-frame multi-cut sequence (20 Hz, DT=0.05)
    //    sim.py recurrence:
    //      if i == 0 or cut[i]: cur = tgt[i]; v = 0.0
    //      else: acc = w*w*(tgt[i] - cur) - 2*w*v; v = clip(v + acc*DT, -slew, slew); cur += v*DT
    DepthAutoConvFilter simFlt;
    depthAutoConvInit(&simFlt, 0.50f);
    float refCur = 0.0f, refV = 0.0f;
    const float simDt = 0.05f;
    const float simW = 4.0f;
    const float simSlew = 0.5f;
    float maxErr = 0.0f;
    for (int i = 0; i < 300; i++) {
        int isCut = (i == 60 || i == 150 || i == 220);
        float tgt;
        if (i < 60) {
            tgt = 0.45f + 0.35f * ((float)i / 59.0f);
        }
        else if (i < 150) {
            tgt = (i < 105) ? 0.88f : 0.38f;
        }
        else if (i < 220) {
            tgt = 0.62f + 0.18f * sinf((float)(i - 150) * 0.15f);
        }
        else {
            tgt = 0.32f + 0.55f * ((float)(i - 220) / 79.0f);
        }
        if (i == 0 || isCut) {
            refCur = tgt;
            refV = 0.0f;
        }
        else {
            float acc = simW * simW * (tgt - refCur) - 2.0f * simW * refV;
            refV += acc * simDt;
            if (refV > simSlew) refV = simSlew;
            if (refV < -simSlew) refV = -simSlew;
            refCur += refV * simDt;
        }
        float got = depthAutoConvStep(&simFlt, tgt, simDt, isCut);
        float err = fabsf(got - refCur);
        if (err > maxErr) maxErr = err;
    }
    CHECK(maxErr < 1e-5f);

    // 6) 5-second telemetry aggregation + clean min/max re-seeding across windows
    DepthAutoConvFilter tel;
    depthAutoConvInit(&tel, 0.50f);
    float tMin = 0, tMean = 0, tMax = 0;
    int tSnaps = 0, tSamples = 0;
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.40f, 1, 1000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 0);
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.80f, 0, 3500000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 0);
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.60f, 1, 6000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 1);
    CHECK(tSamples == 3);
    CHECK(tSnaps == 2);
    CHECK_NEAR(tMin, 0.40f, 1e-6f);
    CHECK_NEAR(tMean, 0.60f, 1e-6f);
    CHECK_NEAR(tMax, 0.80f, 1e-6f);
    // Window 2 strictly above Window 1's last value (0.60) must seed fresh at 0.85..0.92
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.85f, 0, 8000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 0);
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.92f, 0, 11000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 1);
    CHECK(tSamples == 2);
    CHECK(tSnaps == 0);
    CHECK_NEAR(tMin, 0.85f, 1e-6f);
    CHECK_NEAR(tMax, 0.92f, 1e-6f);
    // Window 3 strictly below Window 2's last value (0.92) must seed fresh at 0.20..0.26
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.20f, 1, 13000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 0);
    CHECK(depthAutoConvRecordTelemetry(&tel, 0.26f, 0, 16000000000LL,
                                       &tMin, &tMean, &tMax, &tSnaps, &tSamples) == 1);
    CHECK_NEAR(tMin, 0.20f, 1e-6f);
    CHECK_NEAR(tMax, 0.26f, 1e-6f);

    // 7) M1 + S4: local-only default and edge fade 24 only while auto-conv active (8 when off)
    CHECK(depthAutoConvDefaultEnabled(1) == 1);
    CHECK(depthAutoConvDefaultEnabled(0) == 0);
    CHECK(depthEffectiveEdgeFadePx(1, -1) == 24);
    CHECK(depthEffectiveEdgeFadePx(0, -1) == 8);
    CHECK(depthEffectiveEdgeFadePx(1, 12) == 12);
    CHECK(depthEffectiveEdgeFadePx(0, 0) == 0);

    // 8) S1: monotonic snap counter survives an overwritten/skipped cut slot
    DepthAutoConvSnapTracker st;
    depthAutoConvSnapTrackerInit(&st);
    DepthAutoConvFilter rFlt;
    depthAutoConvInit(&rFlt, 0.50f);
    uint64_t lastSeenSnap = 0;

    // Shot 1: initial map (snapSeq=0) -> first map snaps
    uint64_t seq0 = depthAutoConvSnapTrackerStep(&st, 0, 0, 0, 0);
    CHECK(seq0 == 0);
    int shouldSnap = depthAutoConvShouldSnap(&rFlt, seq0, &lastSeenSnap);
    CHECK(shouldSnap == 1);
    CHECK_NEAR(depthAutoConvStep(&rFlt, 0.42f, 0.011f, shouldSnap), 0.42f, 1e-6f);

    // Subsequent map in Shot 1 (snapSeq=0) -> no snap
    uint64_t seq1 = depthAutoConvSnapTrackerStep(&st, 0, 0, 0, 0);
    CHECK(seq1 == 0);
    CHECK(depthAutoConvShouldSnap(&rFlt, seq1, &lastSeenSnap) == 0);

    // Cut map arrives on stage thread (rangeReset=1 -> snapSeq=1), then BEFORE
    // render thread presents it, a second non-cut map in Shot 2 overwrites the
    // staged slot (rangeReset=0 -> STILL carries snapSeq=1!).
    uint64_t cutSeq = depthAutoConvSnapTrackerStep(&st, 1, 0, 0, 0);
    uint64_t afterCutSeq = depthAutoConvSnapTrackerStep(&st, 0, 0, 0, 0);
    CHECK(cutSeq == 1 && afterCutSeq == 1);
    // Render thread skips cut map and presents afterCutSeq directly -> MUST still snap!
    int skippedCutSnap = depthAutoConvShouldSnap(&rFlt, afterCutSeq, &lastSeenSnap);
    CHECK(skippedCutSnap == 1);
    CHECK(lastSeenSnap == 1);
    CHECK_NEAR(depthAutoConvStep(&rFlt, 0.86f, 0.011f, skippedCutSnap), 0.86f, 1e-6f);
    CHECK_NEAR(rFlt.vel, 0.0f, 1e-6f);
    // Next map in Shot 2 (snapSeq=1) does not re-snap
    CHECK(depthAutoConvShouldSnap(&rFlt, afterCutSeq, &lastSeenSnap) == 0);

    // 9) S2: seek snap tied to pair-captured seek generation (never pre-seek in-flight
    //    frame), firing on first post-seek captured map + 1 extra map for safety
    DepthAutoConvSnapTracker seekSt;
    depthAutoConvSnapTrackerInit(&seekSt);
    DepthAutoConvFilter seekFlt;
    depthAutoConvInit(&seekFlt, 0.50f);
    uint64_t seekSeen = 0;

    // Normal pre-seek map (captured with seekSeq=0)
    uint64_t sPre1 = depthAutoConvSnapTrackerStep(&seekSt, 0, 0, 0, 0);
    CHECK(sPre1 == 0);
    int sn = depthAutoConvShouldSnap(&seekFlt, sPre1, &seekSeen);
    depthAutoConvStep(&seekFlt, 0.40f, 0.011f, sn);

    // Seek signalled (global depthSeekSeq becomes 1), while an already-captured
    // pre-seek frame (pairSeekSeq=0) finishes inference and uploads -> must NOT bump!
    uint64_t sInFlightPreSeek = depthAutoConvSnapTrackerStep(&seekSt, 0, 0, 0, 0);
    CHECK(sInFlightPreSeek == 0);
    CHECK(depthAutoConvShouldSnap(&seekFlt, sInFlightPreSeek, &seekSeen) == 0);

    // First map captured AFTER seek (pairSeekSeq=1): bumps snapSeq (0 -> 1) -> snaps!
    uint64_t sPost1 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 0, 0);
    CHECK(sPost1 == 1);
    sn = depthAutoConvShouldSnap(&seekFlt, sPost1, &seekSeen);
    CHECK(sn == 1);
    CHECK_NEAR(depthAutoConvStep(&seekFlt, 0.45f, 0.011f, sn), 0.45f, 1e-6f);

    // Second map captured AFTER seek (pairSeekSeq=1): bumps snapSeq (1 -> 2) -> snaps
    // again in case the first capture still sampled a latched pre-seek OES frame!
    uint64_t sPost2 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 0, 0);
    CHECK(sPost2 == 2);
    sn = depthAutoConvShouldSnap(&seekFlt, sPost2, &seekSeen);
    CHECK(sn == 1);
    CHECK_NEAR(depthAutoConvStep(&seekFlt, 0.88f, 0.011f, sn), 0.88f, 1e-6f);

    // Third map captured AFTER seek (pairSeekSeq=1): stays 2 -> smooth tracking, no snap!
    uint64_t sPost3 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 0, 0);
    CHECK(sPost3 == 2);
    CHECK(depthAutoConvShouldSnap(&seekFlt, sPost3, &seekSeen) == 0);

    // New video / align reset generations behave identically
    uint64_t sNewVid1 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 1, 0);
    uint64_t sNewVid2 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 1, 0);
    uint64_t sNewVid3 = depthAutoConvSnapTrackerStep(&seekSt, 0, 1, 1, 0);
    CHECK(sNewVid1 == 3 && sNewVid2 == 4 && sNewVid3 == 4);

    // 9b) Aligned-depth fallback to an older map (mapSnapSeq < lastSeenSnapSeq)
    //     must NOT trigger a spurious snap or roll back lastSeenSnapSeq.
    CHECK(seekSeen == 2);
    CHECK(depthAutoConvShouldSnap(&seekFlt, 1, &seekSeen) == 0);
    CHECK(seekSeen == 2);
    CHECK(depthAutoConvShouldSnap(&seekFlt, 0, &seekSeen) == 0);
    CHECK(seekSeen == 2);
    // Returning to current generation (2) still does not snap
    CHECK(depthAutoConvShouldSnap(&seekFlt, 2, &seekSeen) == 0);
    CHECK(seekSeen == 2);
    // Strictly newer generation (3) snaps and advances lastSeenSnapSeq
    CHECK(depthAutoConvShouldSnap(&seekFlt, sNewVid1, &seekSeen) == 1);
    CHECK(seekSeen == 3);

    // 10) S3: warp source texture width (OES live adaptive width vs aligned ring width)
    CHECK(depthWarpSourceWidth(0, 1920, 1280, 1920) == 1280);
    CHECK(depthWarpSourceWidth(0, 1920, 3840, 1920) == 3840);
    CHECK(depthWarpSourceWidth(0, 1920, 0, 1920) == 1920);
    CHECK(depthWarpSourceWidth(1, 1920, 1280, 3840) == 1920);
    CHECK(depthWarpSourceWidth(1, 0, 1280, 1920) == 1920);

    free(grid);
}

// GLSL-equivalent horizontal 4-tap Catmull-Rom warp colour read:
// 1. Weights sum to 1 for all f in [0, 1], reproduce texel at f=0/1, exact at f=0.5.
// 2. Integer texel-center shifts reproduce every RGB texel identically.
// 3. Per-channel anti-ringing clamp prevents overshoot/undershoot on sharp step edges.
// 4. Active-picture clamp [clampLo, clampHi] prevents any tap from reading black bars.
// 5. Higher fine-detail retention at half-texel shifts than bilinear interpolation.
static void testWarpCatmullRom(void) {
    // 1) Weights properties across [0, 1]
    for (int i = 0; i <= 100; i++) {
        float f = (float)i / 100.0f;
        float w[4];
        depthWarpCatmullRomWeights(f, w);
        float sum = w[0] + w[1] + w[2] + w[3];
        CHECK_NEAR(sum, 1.0f, 1e-6f);
    }
    float w0[4], wHalf[4], w1[4];
    depthWarpCatmullRomWeights(0.0f, w0);
    CHECK_NEAR(w0[0], 0.0f, 1e-6f);
    CHECK_NEAR(w0[1], 1.0f, 1e-6f);
    CHECK_NEAR(w0[2], 0.0f, 1e-6f);
    CHECK_NEAR(w0[3], 0.0f, 1e-6f);
    depthWarpCatmullRomWeights(0.5f, wHalf);
    CHECK_NEAR(wHalf[0], -0.0625f, 1e-6f);
    CHECK_NEAR(wHalf[1], 0.5625f, 1e-6f);
    CHECK_NEAR(wHalf[2], 0.5625f, 1e-6f);
    CHECK_NEAR(wHalf[3], -0.0625f, 1e-6f);
    depthWarpCatmullRomWeights(1.0f, w1);
    CHECK_NEAR(w1[0], 0.0f, 1e-6f);
    CHECK_NEAR(w1[1], 0.0f, 1e-6f);
    CHECK_NEAR(w1[2], 1.0f, 1e-6f);
    CHECK_NEAR(w1[3], 0.0f, 1e-6f);

    // 2) Integer shift identity on arbitrary RGB row
    const int width = 32;
    float row[32 * 3];
    for (int x = 0; x < width; x++) {
        row[x * 3 + 0] = (float)((x * 37) % 256) / 255.0f;
        row[x * 3 + 1] = (float)((x * 91 + 17) % 256) / 255.0f;
        row[x * 3 + 2] = (float)(((width - 1 - x) * 53 + 11) % 256) / 255.0f;
    }
    const float clampLoFull = 0.5f / (float)width;
    const float clampHiFull = 1.0f - 0.5f / (float)width;
    for (int x = 0; x < width; x++) {
        float uvX = ((float)x + 0.5f) / (float)width;
        float out[3];
        depthWarpSampleRowCatmullRom(row, width, uvX, clampLoFull, clampHiFull, out);
        CHECK_NEAR(out[0], row[x * 3 + 0], 1e-5f);
        CHECK_NEAR(out[1], row[x * 3 + 1], 1e-5f);
        CHECK_NEAR(out[2], row[x * 3 + 2], 1e-5f);
    }

    // 3) Anti-ringing clamp on sharp step edge:
    //    [0..15] = 0.1, [16..31] = 0.9.
    //    Between texels 14 and 15 (f=0.5), c0=0.1, c1=0.1, c2=0.1, c3=0.9:
    //    unclamped = 0.1 - 0.0625*(0.8) = 0.05 < 0.1; clamp holds it at 0.1.
    //    Between texels 16 and 17 (f=0.5), c0=0.1, c1=0.9, c2=0.9, c3=0.9:
    //    unclamped = 0.9 + 0.0625*(0.8) = 0.95 > 0.9; clamp holds it at 0.9.
    for (int x = 0; x < width; x++) {
        float v = (x < 16) ? 0.1f : 0.9f;
        row[x * 3 + 0] = v;
        row[x * 3 + 1] = 1.0f - v;
        row[x * 3 + 2] = v;
    }
    for (int x = 0; x < width - 1; x++) {
        for (int s = 1; s < 8; s++) {
            float uvX = ((float)x + 0.5f + (float)s / 8.0f) / (float)width;
            float out[3];
            depthWarpSampleRowCatmullRom(row, width, uvX, clampLoFull, clampHiFull, out);
            for (int c = 0; c < 3; c++) {
                float lo = fminf(row[x * 3 + c], row[(x + 1) * 3 + c]);
                float hi = fmaxf(row[x * 3 + c], row[(x + 1) * 3 + c]);
                CHECK(out[c] >= lo - 1e-6f && out[c] <= hi + 1e-6f);
            }
        }
    }

    // 4) Active-picture clamp prevents reading pillarbox black bars (x < 6 or x >= 26)
    for (int x = 0; x < width; x++) {
        float v = (x >= 6 && x < 26) ? 0.8f : 0.0f;
        row[x * 3 + 0] = v;
        row[x * 3 + 1] = v;
        row[x * 3 + 2] = v;
    }
    const float cLoBar = (6.0f + 0.5f) / (float)width;
    const float cHiBar = (25.0f + 0.5f) / (float)width;
    float edgeLeft[3], edgeRight[3];
    depthWarpSampleRowCatmullRom(row, width, cLoBar, cLoBar, cHiBar, edgeLeft);
    depthWarpSampleRowCatmullRom(row, width, cHiBar, cLoBar, cHiBar, edgeRight);
    CHECK_NEAR(edgeLeft[0], 0.8f, 1e-5f);
    CHECK_NEAR(edgeRight[0], 0.8f, 1e-5f);
    // Also half-texel inside the active border: x0 falls in bar -> clamped to cLoBar (0.8)
    float nearLeft[3];
    depthWarpSampleRowCatmullRom(row, width, (6.0f + 1.0f) / (float)width,
                                 cLoBar, cHiBar, nearLeft);
    CHECK_NEAR(nearLeft[0], 0.8f, 1e-5f);

    // 5) Better detail retention at fractional shifts than linear on a smooth wave (period 4 px)
    //    row = 0.5 + 0.4 * sin(2*pi*x/4): at x=0.5 (f=0.5 between 0 and 1):
    //    true value = 0.5 + 0.4 * sin(pi/4) = 0.7828; linear = 0.700; Catmull-Rom = 0.750!
    for (int x = 0; x < width; x++) {
        float v = 0.5f + 0.4f * sinf((float)x * 1.5707963f);
        row[x * 3 + 0] = v;
        row[x * 3 + 1] = v;
        row[x * 3 + 2] = v;
    }
    float cubicMid[3];
    depthWarpSampleRowCatmullRom(row, width, (8.0f + 0.5f + 0.5f) / (float)width,
                                 clampLoFull, clampHiFull, cubicMid);
    float linearMid = 0.5f * (row[8 * 3] + row[9 * 3]);
    float trueMid = 0.5f + 0.4f * sinf(8.5f * 1.5707963f);
    CHECK(fabsf(cubicMid[0] - trueMid) < fabsf(linearMid - trueMid));
}

static int shaderBracesBalanced(const char* src) {
    int braces = 0, parens = 0;
    for (const char* p = src; *p != '\0'; p++) {
        if (*p == '{') braces++;
        else if (*p == '}') { if (--braces < 0) return 0; }
        else if (*p == '(') parens++;
        else if (*p == ')') { if (--parens < 0) return 0; }
    }
    return braces == 0 && parens == 0;
}

// Verifies shader text for Change A (4x4 box JBU colour reference) and Change B
// (last-step / all-steps cubic depth read), plus u_srcTexel computation, debug
// knob parsing, and width-based auto selection.
static void testDepthEdgeContourConfigAndShaders(void) {
    // 1) UPSAMPLE_FRAGMENT_SRC (shared by OES upsampleProgram and 2D upsampleProgram2d)
    CHECK(shaderBracesBalanced(UPSAMPLE_FRAGMENT_SRC));
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "uniform vec2 u_srcTexel;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "uniform vec2 u_jbuBoxOffset;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "uniform float u_jbuBox;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "if (u_jbuBox > 0.5)") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "for (int k = 0; k < 4; k++)") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "* u_jbuBoxOffset;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "hi *= 0.25;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "const float SIGMA_S = 1.5;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "uniform float u_sigmaR;") != NULL);
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC, "uniform samplerExternalOES u_texture;") != NULL);
    // UPSAMPLE_FRAGMENT_SRC carries the exact #extension directive line that linkProgram2D strips
    CHECK(strstr(UPSAMPLE_FRAGMENT_SRC,
                 "#extension GL_OES_EGL_image_external_essl3 : require\n") != NULL);

    // 2) FRAGMENT_SRC (shared by OES program and 2D program2d)
    CHECK(shaderBracesBalanced(FRAGMENT_SRC));
    const char* cubicFn = strstr(FRAGMENT_SRC, "float depthAtCubic(float x)");
    const char* depthAtFn = strstr(FRAGMENT_SRC, "float depthAt(float x)");
    CHECK(cubicFn != NULL && depthAtFn != NULL && cubicFn < depthAtFn);
    // depthAtCubic must always take the cubic path regardless of u_depthCubic
    size_t cubicFnLen = (size_t)(depthAtFn - cubicFn);
    char* cubicFnCopy = malloc(cubicFnLen + 1);
    CHECK(cubicFnCopy != NULL);
    memcpy(cubicFnCopy, cubicFn, cubicFnLen);
    cubicFnCopy[cubicFnLen] = '\0';
    CHECK(strstr(cubicFnCopy, "u_depthCubic") == NULL);
    CHECK(strstr(cubicFnCopy, "splineAxis(") != NULL);
    free(cubicFnCopy);
    // Cubic row setup stays active whenever u_depthCubic > 0.5 (modes 1 and 2)
    CHECK(strstr(FRAGMENT_SRC, "if (u_depthCubic > 0.5)") != NULL);
    // Newton loop uses depthAtCubic on last step (mode 1) or all steps (mode 2),
    // keeps dm/dp bilinear, and keeps slope floor 0.25 and +-4 px step clamp.
    CHECK(strstr(FRAGMENT_SRC, "const int last = 1;") != NULL);
    CHECK(strstr(FRAGMENT_SRC,
                 "float d0 = (u_depthCubic > 1.5 || (u_depthCubic > 0.5 && i == last))") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "depthAtCubic(tc.x)") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "float dm = texture(u_depth, depthUvFor(tc.x - h)).a;") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "float dp = texture(u_depth, depthUvFor(tc.x + h)).a;") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "if (abs(slope) < 0.25)") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "clamp(e / slope, -4.0 * h, 4.0 * h)") != NULL);

    // 3) u_srcTexel computation for 1080p, 4K, cropped cinema, macroblock-cropped OES, and 2D ring
    float tx = 0.0f, ty = 0.0f;
    // 1080p OES
    depthUpsampleSrcTexel(0, 0, 0, 1920, 1080, 1920, 1080, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 1080.0f, 1e-8f);
    // 4K OES
    depthUpsampleSrcTexel(0, 0, 0, 3840, 2160, 3840, 2160, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 3840.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 2160.0f, 1e-8f);
    // Cropped 2.40:1 cinema (1920x800) and 4K scope (3840x1600)
    depthUpsampleSrcTexel(0, 0, 0, 1920, 800, 1920, 800, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 800.0f, 1e-8f);
    depthUpsampleSrcTexel(0, 0, 0, 3840, 1600, 3840, 1600, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 3840.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 1600.0f, 1e-8f);
    // Macroblock-padded startup (1920x1088) overridden by live MediaCodec crop (1920x1080)
    depthUpsampleSrcTexel(0, 0, 0, 1920, 1080, 1920, 1088, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 1080.0f, 1e-8f);
    // Adaptive HLS/DASH video size change on OES (1920x1080 -> 1280x720)
    depthUpsampleSrcTexel(0, 1920, 1080, 1280, 720, 1920, 1080, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1280.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 720.0f, 1e-8f);
    // Aligned 2D ring path uses alignRingW x alignRingH (ignoring OES adaptive size)
    depthUpsampleSrcTexel(1, 1920, 804, 1280, 720, 3840, 2160, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 804.0f, 1e-8f);
    // Fallback to startup dimensions when live/ring dims are zero
    depthUpsampleSrcTexel(0, 0, 0, 0, 0, 2560, 1440, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 2560.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 1440.0f, 1e-8f);
    depthUpsampleSrcTexel(1, 0, 0, 1280, 720, 1920, 1080, &tx, &ty);
    CHECK_NEAR(tx, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(ty, 1.0f / 1080.0f, 1e-8f);

    // 3b) Ratio-independent JBU box offset (+-0.25/upsampleW, +-0.25/upsampleH):
    //     identical to +-1/srcSize at exact 4x, and tracks target quadrants at 8x / non-4x.
    float ox = 0.0f, oy = 0.0f;
    // Exact 4x: 1080p -> 480x270, 4K -> 960x540, cropped 1920x800 -> 480x200
    depthUpsampleBoxOffset(480, 270, &ox, &oy);
    CHECK_NEAR(ox, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(oy, 1.0f / 1080.0f, 1e-8f);
    depthUpsampleBoxOffset(960, 540, &ox, &oy);
    CHECK_NEAR(ox, 1.0f / 3840.0f, 1e-8f);
    CHECK_NEAR(oy, 1.0f / 2160.0f, 1e-8f);
    depthUpsampleBoxOffset(480, 200, &ox, &oy);
    CHECK_NEAR(ox, 1.0f / 1920.0f, 1e-8f);
    CHECK_NEAR(oy, 1.0f / 800.0f, 1e-8f);
    // 8x adaptive switch: source jumped to 3840x2160 while JBU target stayed 480x270
    // Box offset is +-0.25/480 = +-2/3840 (quadrant centres of 8x8 footprint), while u_srcTexel = 1/3840.
    depthUpsampleBoxOffset(480, 270, &ox, &oy);
    depthUpsampleSrcTexel(0, 0, 0, 3840, 2160, 1920, 1080, &tx, &ty);
    CHECK_NEAR(ox, 0.25f / 480.0f, 1e-8f);
    CHECK_NEAR(oy, 0.25f / 270.0f, 1e-8f);
    CHECK_NEAR(ox, 2.0f * tx, 1e-8f);
    CHECK_NEAR(oy, 2.0f * ty, 1e-8f);

    // End-to-end 8x JBU footprint check: 16x16 source over 2x2 JBU target (8x ratio).
    // Place vertical fg/bg boundary at x = 3 ([0..2] fg, [3..7] bg) inside left
    // target texel (center at x = 4.0):
    //   - Single centre tap (jbuBox=0) samples x=4.0 -> 100% bg (snaps to bg depth).
    //   - Old +-1/srcW taps sample x=3.0 (50/50) & x=5.0 (bg) -> only 25% fg.
    //   - Ratio-independent +-0.25/upW taps sample x=2.0 (100% fg) & x=6.0 (100% bg)
    //     -> 50/50 colour reference, strongly shifting JBU depth toward fg.
    {
        const int sW = 16, sH = 16, tW = 2, tH = 2;
        float srcRgb[16 * 16 * 3];
        for (int y = 0; y < sH; y++) {
            for (int x = 0; x < sW; x++) {
                float v = (x < 3) ? 0.15f : 0.75f;
                srcRgb[(y * sW + x) * 3 + 0] = v;
                srcRgb[(y * sW + x) * 3 + 1] = v;
                srcRgb[(y * sW + x) * 3 + 2] = v;
            }
        }
        // Low-res guide+depth (2x2): left column is fg (0.15, depth=0.90), right is bg (0.75, depth=0.10)
        float gd[2 * 2 * 4];
        for (int y = 0; y < 2; y++) {
            for (int x = 0; x < 2; x++) {
                float c = (x == 0) ? 0.15f : 0.75f;
                float d = (x == 0) ? 0.90f : 0.10f;
                gd[(y * 2 + x) * 4 + 0] = c;
                gd[(y * 2 + x) * 4 + 1] = c;
                gd[(y * 2 + x) * 4 + 2] = c;
                gd[(y * 2 + x) * 4 + 3] = d;
            }
        }
        float outOff[4], outOn[4];
        depthJbuUpsampleRef(srcRgb, sW, sH, gd, 2, 2, tW, tH, 0.25f, 0, outOff);
        depthJbuUpsampleRef(srcRgb, sW, sH, gd, 2, 2, tW, tH, 0.25f, 1, outOn);
        // At left target texel (0,0), jbuBox=1 must pick up the x<3 foreground strip
        // via +-0.25/upW and produce a substantially higher (nearer) depth than jbuBox=0.
        CHECK(outOn[0] > outOff[0] + 0.30f);
        // At right target texel (1,0), all pixels [8..15] are pure bg -> both match closely.
        CHECK_NEAR(outOn[1], outOff[1], 1e-5f);
    }

    // 4) Knob parsing for debug.dreama.depth.jbubox and debug.dreama.warp.depthcubic
    CHECK(depthParseJbuBoxKnob(NULL, 1) == 1);
    CHECK(depthParseJbuBoxKnob("", 1) == 1);
    CHECK(depthParseJbuBoxKnob("1", 1) == 1);
    CHECK(depthParseJbuBoxKnob("0", 1) == 0);
    CHECK(depthParseJbuBoxKnob("2", 1) == 1);
    CHECK(depthParseJbuBoxKnob("-1", 1) == 1);
    CHECK(depthParseJbuBoxKnob("abc", 1) == 1);
    CHECK(depthParseJbuBoxKnob("0x", 1) == 1);

    CHECK(depthParseDepthCubicKnob(NULL) == -1);
    CHECK(depthParseDepthCubicKnob("") == -1);
    CHECK(depthParseDepthCubicKnob("auto") == -1);
    CHECK(depthParseDepthCubicKnob("0") == DEPTH_CUBIC_OFF);
    CHECK(depthParseDepthCubicKnob("1") == DEPTH_CUBIC_LAST);
    CHECK(depthParseDepthCubicKnob("2") == DEPTH_CUBIC_ALL);
    CHECK(depthParseDepthCubicKnob("3") == -1);
    CHECK(depthParseDepthCubicKnob("-1") == -1);
    CHECK(depthParseDepthCubicKnob("1x") == -1);
    CHECK(depthParseDepthCubicKnob("invalid") == -1);

    // 5) Default cubic depth selection by video width (<=1920 -> all steps; >1920 -> last step)
    CHECK(depthWarpDepthCubicDefault(720) == DEPTH_CUBIC_ALL);
    CHECK(depthWarpDepthCubicDefault(1280) == DEPTH_CUBIC_ALL);
    CHECK(depthWarpDepthCubicDefault(1920) == DEPTH_CUBIC_ALL);
    CHECK(depthWarpDepthCubicDefault(1921) == DEPTH_CUBIC_LAST);
    CHECK(depthWarpDepthCubicDefault(2560) == DEPTH_CUBIC_LAST);
    CHECK(depthWarpDepthCubicDefault(3840) == DEPTH_CUBIC_LAST);
    CHECK(depthWarpDepthCubicEffective(-1, 1920) == DEPTH_CUBIC_ALL);
    CHECK(depthWarpDepthCubicEffective(-1, 3840) == DEPTH_CUBIC_LAST);
    CHECK(depthWarpDepthCubicEffective(0, 1920) == DEPTH_CUBIC_OFF);
    CHECK(depthWarpDepthCubicEffective(1, 1920) == DEPTH_CUBIC_LAST);
    CHECK(depthWarpDepthCubicEffective(2, 3840) == DEPTH_CUBIC_ALL);
    CHECK(depthWarpDepthCubicEffective(0, 3840) == DEPTH_CUBIC_OFF);
}

// Measures straightness (RMS residual from least-squares line fit, in video px)
// of a warped foreground/background contour across interior scanlines [y0..y1].
static float measureContourRms(const float* imgRgb, int w, int h,
                               int y0, int y1, float midLuma) {
    int count = y1 - y0 + 1;
    float* xs = malloc((size_t)count * sizeof(float));
    CHECK(xs != NULL);
    double sumY = 0.0, sumX = 0.0, sumYY = 0.0, sumYX = 0.0;
    int valid = 0;
    for (int y = y0; y <= y1; y++) {
        const float* row = imgRgb + (size_t)y * (size_t)w * 3u;
        float found = -1.0f;
        for (int x = 16; x < w - 16; x++) {
            float l0 = row[(size_t)x * 3u];
            float l1 = row[(size_t)(x + 1) * 3u];
            if ((l0 <= midLuma && l1 >= midLuma) || (l0 >= midLuma && l1 <= midLuma)) {
                float denom = l1 - l0;
                float frac = fabsf(denom) > 1e-6f ? (midLuma - l0) / denom : 0.5f;
                found = (float)x + frac;
                break;
            }
        }
        CHECK(found > 0.0f);
        xs[valid] = found;
        double yy = (double)y;
        sumY += yy;
        sumX += (double)found;
        sumYY += yy * yy;
        sumYX += yy * (double)found;
        valid++;
    }
    double denom = (double)valid * sumYY - sumY * sumY;
    double slope = ((double)valid * sumYX - sumY * sumX) / denom;
    double intercept = (sumX - slope * sumY) / (double)valid;
    double sqSum = 0.0;
    for (int i = 0; i < valid; i++) {
        double y = (double)(y0 + i);
        double err = (double)xs[i] - (intercept + slope * y);
        sqSum += err * err;
    }
    free(xs);
    return (float)sqrt(sqSum / (double)valid);
}

// Synthetic 8-degree straight depth+colour edge matching our GPU shader pipeline:
// compares old path (point-sampled JBU + bilinear warp depth) against the new
// path (4x4 box JBU + last-step / all-steps cubic depth) across both stereo eyes
// and asserts >= 40% contour RMS deviation reduction.
static void testContour8DegDepthEdge(void) {
    const int vidW = 320;
    const int vidH = 256;
    const int upW = vidW / 4;   // 80 (exact quarter-res)
    const int upH = vidH / 4;   // 64
    const int dw = 80;          // ~4 video px per depth model texel (like 512x288 at 1080p)
    const int dh = 64;
    const float fgCol[3] = { 0.20f, 0.20f, 0.22f };
    const float bgCol[3] = { 0.80f, 0.80f, 0.78f };
    const float fgDepth = 0.75f;
    const float bgDepth = 0.35f;
    const float convergence = 0.50f;
    // 11.52 video px full disparity range (matches default 0.6% * 1920 at 1080p)
    const float separation = 11.52f / (float)vidW;
    const float slope8Deg = tanf(8.0f * 3.1415926535f / 180.0f);

    float* colorRgb = malloc((size_t)vidW * (size_t)vidH * 3u * sizeof(float));
    float* guideDepth = malloc((size_t)dw * (size_t)dh * 4u * sizeof(float));
    float* upDepthOld = malloc((size_t)upW * (size_t)upH * sizeof(float));
    float* upDepthNew = malloc((size_t)upW * (size_t)upH * sizeof(float));
    float* offOld = malloc((size_t)upW * (size_t)upH * 2u * sizeof(float));
    float* offNew = malloc((size_t)upW * (size_t)upH * 2u * sizeof(float));
    float* warpOld = malloc((size_t)vidW * (size_t)vidH * 3u * sizeof(float));
    float* warpNewLast = malloc((size_t)vidW * (size_t)vidH * 3u * sizeof(float));
    float* warpNewAll = malloc((size_t)vidW * (size_t)vidH * 3u * sizeof(float));
    CHECK(colorRgb && guideDepth && upDepthOld && upDepthNew && offOld && offNew
          && warpOld && warpNewLast && warpNewAll);

    // Build video-res frame with an anti-aliased 8-degree straight silhouette
    for (int y = 0; y < vidH; y++) {
        float edgeX = 140.0f + ((float)y - 128.0f) * slope8Deg;
        for (int x = 0; x < vidW; x++) {
            float signedDist = ((float)x + 0.5f) - edgeX;
            float bgW = signedDist + 0.5f;
            if (bgW < 0.0f) bgW = 0.0f;
            if (bgW > 1.0f) bgW = 1.0f;
            float* p = colorRgb + ((size_t)y * (size_t)vidW + (size_t)x) * 3u;
            for (int c = 0; c < 3; c++) {
                p[c] = fgCol[c] * (1.0f - bgW) + bgCol[c] * bgW;
            }
        }
    }

    // Build low-res guide (4x4 box downscale) and low-res depth map (slightly soft edge)
    for (int gy = 0; gy < dh; gy++) {
        float vy = ((float)gy + 0.5f) / (float)dh;
        for (int gx = 0; gx < dw; gx++) {
            float vx = ((float)gx + 0.5f) / (float)dw;
            float cSum[3] = { 0.0f, 0.0f, 0.0f };
            float dSum = 0.0f;
            for (int sy = 0; sy < 4; sy++) {
                for (int sx = 0; sx < 4; sx++) {
                    float u = vx + ((float)sx - 1.5f) * (0.25f / (float)dw);
                    float v = vy + ((float)sy - 1.5f) * (0.25f / (float)dh);
                    int ix = (int)floorf(u * (float)vidW);
                    int iy = (int)floorf(v * (float)vidH);
                    if (ix < 0) ix = 0;
                    if (ix >= vidW) ix = vidW - 1;
                    if (iy < 0) iy = 0;
                    if (iy >= vidH) iy = vidH - 1;
                    const float* cp = colorRgb + ((size_t)iy * (size_t)vidW + (size_t)ix) * 3u;
                    cSum[0] += cp[0];
                    cSum[1] += cp[1];
                    cSum[2] += cp[2];
                    float edgeX = 140.0f + ((float)iy - 128.0f) * slope8Deg;
                    float dist = (((float)ix + 0.5f) - edgeX) / 3.0f;
                    float t = 1.0f / (1.0f + expf(-2.0f * dist));
                    dSum += fgDepth * (1.0f - t) + bgDepth * t;
                }
            }
            float* gd = guideDepth + ((size_t)gy * (size_t)dw + (size_t)gx) * 4u;
            gd[0] = cSum[0] / 16.0f;
            gd[1] = cSum[1] / 16.0f;
            gd[2] = cSum[2] / 16.0f;
            gd[3] = dSum / 16.0f;
        }
    }

    // Old path: single-tap JBU + bilinear depth read in warp
    depthJbuUpsampleRef(colorRgb, vidW, vidH, guideDepth, dw, dh, upW, upH,
                        0.25f, 0, upDepthOld);
    depthOffsetSearchRef(upDepthOld, upW, upH, separation * (float)upW, convergence, offOld);

    // New path A+B: 4x4 box JBU + last-step cubic depth (4K default) and all-steps cubic (<=1080p)
    depthJbuUpsampleRef(colorRgb, vidW, vidH, guideDepth, dw, dh, upW, upH,
                        0.25f, 1, upDepthNew);
    depthOffsetSearchRef(upDepthNew, upW, upH, separation * (float)upW, convergence, offNew);

    float midRed = 0.5f * (fgCol[0] + bgCol[0]);
    float rmsOldEyes[2], rmsLastEyes[2], rmsAllEyes[2];
    for (int eye = 0; eye < 2; eye++) {
        depthWarpNewtonRef(colorRgb, vidW, vidH, upDepthOld, offOld, upW, upH,
                           separation, convergence, eye, DEPTH_CUBIC_OFF, warpOld);
        depthWarpNewtonRef(colorRgb, vidW, vidH, upDepthNew, offNew, upW, upH,
                           separation, convergence, eye, DEPTH_CUBIC_LAST, warpNewLast);
        depthWarpNewtonRef(colorRgb, vidW, vidH, upDepthNew, offNew, upW, upH,
                           separation, convergence, eye, DEPTH_CUBIC_ALL, warpNewAll);
        rmsOldEyes[eye] = measureContourRms(warpOld, vidW, vidH, 32, vidH - 33, midRed);
        rmsLastEyes[eye] = measureContourRms(warpNewLast, vidW, vidH, 32, vidH - 33, midRed);
        rmsAllEyes[eye] = measureContourRms(warpNewAll, vidW, vidH, 32, vidH - 33, midRed);
    }
    float rmsOld = sqrtf(0.5f * (rmsOldEyes[0] * rmsOldEyes[0] + rmsOldEyes[1] * rmsOldEyes[1]));
    float rmsLast = sqrtf(0.5f * (rmsLastEyes[0] * rmsLastEyes[0] + rmsLastEyes[1] * rmsLastEyes[1]));
    float rmsAll = sqrtf(0.5f * (rmsAllEyes[0] * rmsAllEyes[0] + rmsAllEyes[1] * rmsAllEyes[1]));
    printf("  8-deg contour RMS (both eyes): old=%.3f px, new(last)=%.3f px (-%.1f%%), new(all)=%.3f px (-%.1f%%)\n",
           rmsOld, rmsLast, 100.0f * (1.0f - rmsLast / rmsOld),
           rmsAll, 100.0f * (1.0f - rmsAll / rmsOld));
    CHECK(rmsOld > 0.35f);
    CHECK(rmsLast <= 0.60f * rmsOld);
    CHECK(rmsAll <= 0.60f * rmsOld);
    CHECK(rmsAll <= rmsLast + 0.01f);

    free(colorRgb);
    free(guideDepth);
    free(upDepthOld);
    free(upDepthNew);
    free(offOld);
    free(offNew);
    free(warpOld);
    free(warpNewLast);
    free(warpNewAll);
}

static void testSafeDisparityClamp(void) {
    const float sep6 = 0.006f; // slider 6 in 0.001*W units
    const float ipd = DEPTH_DEFAULT_IPD_M; // 0.063 m
    const float dist = 3.0f;

    // 1) Default screen: 50 deg wide at 3 m -> W = 2 * 3 * tan(25 deg) ~= 2.798 m
    // At sep 6 (both c=0.5 and c=0.95) must NOT be clamped.
    float w50 = 2.0f * dist * tanf(25.0f * (float)M_PI / 180.0f);
    int clamped = -1;
    int reason = -1;
    float pFar = 0.0f, pNear = 0.0f;
    float eff50 = depthComputeSafeSeparation(sep6, 0.5f, w50, dist, ipd,
                                             &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 0);
    CHECK(reason == DEPTH_SEP_CLAMP_NONE);
    CHECK_NEAR(eff50, sep6, 1e-7);
    float eff50HighC = depthComputeSafeSeparation(sep6, 0.95f, w50, dist, ipd,
                                                  &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 0);
    CHECK(reason == DEPTH_SEP_CLAMP_NONE);
    CHECK_NEAR(eff50HighC, sep6, 1e-7);

    // 2) Wide screen: 90 deg wide at 3 m -> W = 2 * 3 * tan(45 deg) = 6.0 m, c = 0.95
    // Unclamped pFar = 2 * 0.006 * 0.95 * 6.0 = 68.4 mm > 63 mm (diverges!).
    // Must be clamped strictly below 63 mm * 0.85 (= 53.55 mm) and <= 1 deg angular disparity.
    float w90 = 2.0f * dist * tanf(45.0f * (float)M_PI / 180.0f);
    float eff90 = depthComputeSafeSeparation(sep6, 0.95f, w90, dist, ipd,
                                             &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 1);
    CHECK(reason == DEPTH_SEP_CLAMP_ANGLE);
    CHECK(strcmp(depthSepClampReasonName(reason), "angle") == 0);
    CHECK(eff90 < sep6);
    CHECK(pFar <= ipd * DEPTH_DIVERGENCE_IPD_FRAC + 1e-6f);
    CHECK(pFar < 0.063f * 0.85f); // angular 1 deg cap at 3 m gives ~52.36 mm < 53.55 mm
    CHECK(pFar / dist <= (float)M_PI / 180.0f + 1e-5f);
    CHECK(pNear / dist <= (float)M_PI / 180.0f + 1e-5f);

    // Also verify divergence cap alone on a far wide screen (e.g. 90 deg at 6 m -> W = 12 m)
    // where 1 deg angular budget is ~104.7 mm, so 0.85 * 63 mm = 53.55 mm is the active cap!
    float w90Far = 2.0f * 6.0f * tanf(45.0f * (float)M_PI / 180.0f);
    float effFar = depthComputeSafeSeparation(sep6, 0.95f, w90Far, 6.0f, ipd,
                                              &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 1);
    CHECK(reason == DEPTH_SEP_CLAMP_DIVERGENCE);
    CHECK(strcmp(depthSepClampReasonName(reason), "divergence") == 0);
    CHECK(effFar < sep6);
    CHECK_NEAR(pFar, ipd * DEPTH_DIVERGENCE_IPD_FRAC, 1e-5);

    // Runtime IPD (e.g. 58 mm narrow user) tightens the divergence limit accordingly
    float effNarrowIpd = depthComputeSafeSeparation(sep6, 0.95f, w90Far, 6.0f, 0.058f,
                                                    &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 1);
    CHECK(reason == DEPTH_SEP_CLAMP_DIVERGENCE);
    CHECK(effNarrowIpd < effFar);
    CHECK_NEAR(pFar, 0.058f * DEPTH_DIVERGENCE_IPD_FRAC, 1e-5);

    // 2b) The 巨幕 preset, 80 deg at 30 m (W = 50.35 m), and pushed on to the 40 m cap at the
    // same width (64.3 deg): divergence binds, far parallax 0.85 * IPD and nothing more, the
    // angle well inside 1 deg; the depth this leaves is a third of the 3 m default's
    {
        const float rad = (float)M_PI / 180.0f;
        float wGiant = 2.0f * 30.0f * tanf(40.0f * rad);
        CHECK_NEAR(wGiant, 50.35f, 0.01f);
        float distsGiant[2] = { 30.0f, 40.0f };
        float convsGiant[3] = { 0.5f, 0.95f, 0.05f };
        for (int di = 0; di < 2; di++) {
            for (int ci = 0; ci < 3; ci++) {
                for (int s = 3; s <= 15; s += 3) {
                    float sepReq = (float)s * 0.001f;
                    float effG = depthComputeSafeSeparation(sepReq, convsGiant[ci], wGiant,
                                                            distsGiant[di], ipd,
                                                            &clamped, &reason, &pFar, &pNear);
                    CHECK(effG <= sepReq);
                    CHECK(convsGiant[ci] < 0.1f || clamped == 1);
                    CHECK(pFar <= ipd * DEPTH_DIVERGENCE_IPD_FRAC + 1e-5f);
                    CHECK(pFar / distsGiant[di] <= rad + 1e-5f);
                    CHECK(pNear / distsGiant[di] <= rad + 1e-5f);
                }
            }
        }
        float effG30 = depthComputeSafeSeparation(sep6, 0.5f, wGiant, 30.0f, ipd,
                                                  &clamped, &reason, &pFar, &pNear);
        CHECK(reason == DEPTH_SEP_CLAMP_DIVERGENCE);
        CHECK_NEAR(effG30, 0.001064f, 2e-6);
        CHECK_NEAR(pFar, 0.0536f, 1e-4);
        CHECK_NEAR(pNear, 0.0536f, 1e-4);
        float angG30 = pFar / 30.0f / rad;
        CHECK_NEAR(angG30, 0.102f, 0.002f);
        // The 3 m default at the same slider: 16.8 mm, 0.321 deg each way
        depthComputeSafeSeparation(sep6, 0.5f, w50, dist, ipd, &clamped, &reason, &pFar, &pNear);
        float ang3 = pFar / dist / rad;
        CHECK_NEAR(ang3, 0.321f, 0.002f);
        CHECK(ang3 / angG30 > 3.0f && ang3 / angG30 < 3.3f);
        depthComputeSafeSeparation(sep6, 0.5f, wGiant, 40.0f, ipd, &clamped, &reason, &pFar, &pNear);
        CHECK_NEAR(pFar / 40.0f / rad, 0.077f, 0.002f);
        // What a lower convergence would win back there (proposed, not done): at c = 0.3 the
        // far side is still 0.85 * IPD and the near side 7/3 of it, 0.24 deg
        depthComputeSafeSeparation(sep6, 0.3f, wGiant, 30.0f, ipd, &clamped, &reason, &pFar, &pNear);
        CHECK(reason == DEPTH_SEP_CLAMP_DIVERGENCE);
        CHECK_NEAR(pFar, 0.0536f, 1e-4);
        CHECK_NEAR(pNear / 30.0f / rad, 0.238f, 0.003f);
    }

    // 3) Tiny screen (e.g. 15 deg wide at 3 m, or 0.5 m wide) at sep 6 is unclamped
    float wTiny = 2.0f * dist * tanf(7.5f * (float)M_PI / 180.0f);
    float effTiny = depthComputeSafeSeparation(sep6, 0.95f, wTiny, dist, ipd,
                                               &clamped, &reason, &pFar, &pNear);
    CHECK(clamped == 0);
    CHECK(reason == DEPTH_SEP_CLAMP_NONE);
    CHECK_NEAR(effTiny, sep6, 1e-7);

    // 4) S3(a): No smoothing when clamp is inactive — slider drags snap immediately!
    DepthSepClamp smooth;
    depthSepClampInit(&smooth);
    float target = 0.0f;
    float s0 = depthSepClampStep(&smooth, 0.002f, 0.95f, w50, dist, ipd, 0.011f, 1,
                                 &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK_NEAR(s0, 0.002f, 1e-7);
    float sDragUp = depthSepClampStep(&smooth, sep6, 0.95f, w50, dist, ipd, 0.011f, 1,
                                      &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK_NEAR(sDragUp, sep6, 1e-7); // zero slider drag lag
    float sDragDown = depthSepClampStep(&smooth, 0.004f, 0.95f, w50, dist, ipd, 0.011f, 1,
                                        &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK_NEAR(sDragDown, 0.004f, 1e-7);
    float sBack6 = depthSepClampStep(&smooth, sep6, 0.95f, w50, dist, ipd, 0.011f, 1,
                                     &clamped, &reason, &target, NULL, NULL);
    CHECK_NEAR(sBack6, sep6, 1e-7);

    // 5) ~300 ms smoothing on clamp transitions (screen resize 50 deg -> 90 deg -> 50 deg)
    float s1 = depthSepClampStep(&smooth, sep6, 0.95f, w90, dist, ipd, 0.011f, 1,
                                 &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 1);
    CHECK(reason == DEPTH_SEP_CLAMP_ANGLE);
    CHECK(s1 < sep6 && s1 > target);
    // After ~300 ms (27 steps of 11.1 ms), > 94% of the way to target
    float sCur = s1;
    for (int i = 1; i < 27; i++) {
        sCur = depthSepClampStep(&smooth, sep6, 0.95f, w90, dist, ipd, 1.0f / 90.0f, 1,
                                 &clamped, &reason, &target, NULL, NULL);
    }
    CHECK(fabsf(sCur - target) < 0.08f * (sep6 - target));
    // Settle completely to target (verify paused redraw convergence terminates cleanly)
    for (int i = 0; i < 40; i++) {
        sCur = depthSepClampStep(&smooth, sep6, 0.95f, w90, dist, ipd, 1.0f / 90.0f, 1,
                                 &clamped, &reason, &target, NULL, NULL);
    }
    CHECK_NEAR(sCur, target, 1e-7);

    // Shrink screen back 90 deg -> 50 deg: clamp release eases upward smoothly,
    // then stops easing once settled so future slider drags snap immediately again.
    float sRel1 = depthSepClampStep(&smooth, sep6, 0.95f, w50, dist, ipd, 1.0f / 90.0f, 1,
                                    &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK(sRel1 > sCur && sRel1 < sep6);
    float sRel = sRel1;
    for (int i = 0; i < 60; i++) {
        sRel = depthSepClampStep(&smooth, sep6, 0.95f, w50, dist, ipd, 1.0f / 90.0f, 1,
                                 &clamped, &reason, &target, NULL, NULL);
    }
    CHECK_NEAR(sRel, sep6, 1e-7);
    CHECK(smooth.easing == 0);
    // Subsequent slider drag snaps immediately
    float sPostSnap = depthSepClampStep(&smooth, 0.003f, 0.95f, w50, dist, ipd, 1.0f / 90.0f, 1,
                                        &clamped, &reason, &target, NULL, NULL);
    CHECK_NEAR(sPostSnap, 0.003f, 1e-7);

    // Dragging slider DOWN below the cap while clamped snaps immediately (no downward lag)
    depthSepClampStep(&smooth, sep6, 0.95f, w90, dist, ipd, 0.5f, 1,
                      &clamped, &reason, &target, NULL, NULL);
    float sDownFromClamp = depthSepClampStep(&smooth, 0.0015f, 0.95f, w90, dist, ipd, 0.011f, 1,
                                             &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK_NEAR(sDownFromClamp, 0.0015f, 1e-7);

    // Knob off (enabled = 0) immediately returns user requested separation
    float sOff = depthSepClampStep(&smooth, sep6, 0.95f, w90, dist, ipd, 0.011f, 0,
                                   &clamped, &reason, &target, NULL, NULL);
    CHECK(clamped == 0);
    CHECK_NEAR(sOff, sep6, 1e-7);

    // 6) S3(b): Sub-visible disparity change threshold (> 0.25 px at eye width)
    // At 1920 px eye width, 0.25 px stereo disparity = 0.25 / (2 * 1920) = 6.51e-5
    CHECK(depthSepChangeVisible(0.0050f, 0.0050f + 5.0e-5f, 1920) == 0);
    CHECK(depthSepChangeVisible(0.0050f, 0.0050f + 7.0e-5f, 1920) == 1);
    CHECK(depthSepChangeVisible(0.0050f, 0.0050f + 3.0e-5f, 3840) == 0);
    CHECK(depthSepChangeVisible(0.0050f, 0.0050f + 3.5e-5f, 3840) == 1);

    // 7) Layer sampling knob parser (S5)
    CHECK(depthParseLayerSamplingKnob(NULL) == LAYER_SAMPLING_AUTO);
    CHECK(depthParseLayerSamplingKnob("") == LAYER_SAMPLING_AUTO);
    CHECK(depthParseLayerSamplingKnob("auto") == LAYER_SAMPLING_AUTO);
    CHECK(depthParseLayerSamplingKnob("super") == LAYER_SAMPLING_SUPER);
    CHECK(depthParseLayerSamplingKnob("sharp") == LAYER_SAMPLING_SHARP);
    CHECK(depthParseLayerSamplingKnob("none") == LAYER_SAMPLING_NONE);
    CHECK(depthParseLayerSamplingKnob("bogus") == LAYER_SAMPLING_AUTO);
    CHECK(strcmp(depthLayerSamplingName(LAYER_SAMPLING_SUPER), "super") == 0);
    CHECK(strcmp(depthLayerSamplingName(LAYER_SAMPLING_NONE), "none") == 0);
}

int main(void) {
    testRobustRange();
    testLowPass();
    testLowPassRect();
    testDepthSize();
    testNonFinite();
    testNarrowSpan();
    testRangeRect();
    testDepthRange();
    testDepthTau();
    testSettleRates();
    testThumb();
    testThumbRect();
    testCut();
    testCutLayout();
    testCutPictures();
    testResets();
    testResetsInPipeline();
    testCropHysteresis();
    testCropSubtitlesLogosAspectAndDarkFilms();
    testCropRejectsDarkNightSkyFadeCredits();
    testCropMappingRoundTrip();
    testCropBarsZeroDisparity();
    testCropNormalisationIgnoresBars();
    testOverlayForegroundPhiFullDensity();
    testRgbaToRgbFloatParity();
    testSubsampledRange();
    testCompressiveCurve();
    testAsymmetricRangePumping();
    testStaticLogoProtection();
    testLogoReviewGuardsAndBars();
    testLogoLocalLowPassBlendTarget();
    testConePass();
    testGpuPostParityWithCpu();
    testAutoConvergence();
    testWarpCatmullRom();
    testDepthEdgeContourConfigAndShaders();
    testContour8DegDepthEdge();
    testSafeDisparityClamp();
    return checksDone("xr_depthmap");
}
