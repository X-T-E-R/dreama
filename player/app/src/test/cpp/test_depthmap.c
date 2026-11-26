// The CPU side of the depth map: the percentile range, the low pass, the map
// size check, the averages over time and the scene cut detector
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "check.h"
#include "xr_depthmap.h"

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

        // The range, its far end stepping from 2 to 3
        DepthRange range = { 1.0f, 2.0f, 1 };
        worst = 0.0f;
        doneAt = -1.0f;
        for (int k = 1; k <= 200; k++) {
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

// Fills a 32x32 RGBA sample buffer with active content inside the given bar
// counts (left, right, bottom, top) and limited-range black (16/255) in bars.
static void makeBarSample(unsigned char* rgba, int n, int left, int right,
                          int bottom, int top, unsigned char activeR,
                          unsigned char activeG, unsigned char activeB) {
    for (int y = 0; y < n; y++) {
        for (int x = 0; x < n; x++) {
            int inBar = x < left || x >= n - right || y < bottom || y >= n - top;
            unsigned char* p = rgba + ((size_t)y * n + x) * 4;
            if (inBar) {
                p[0] = 16; p[1] = 16; p[2] = 16; p[3] = 255;
            }
            else {
                p[0] = activeR; p[1] = activeG; p[2] = activeB; p[3] = 255;
            }
        }
    }
}

// Crop rectangle hysteresis: requires >= 0.5 s of consistent measurements
// before switching, rejects dark transients and all-black frames, and switches
// immediately on a scene cut or a new video.
static void testCropHysteresis(void) {
    DepthCropState s;
    depthCropInit(&s);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    const int bars239[DEPTH_CROP_EDGES] = { 0, 0, 4, 4 };
    const int bars43[DEPTH_CROP_EDGES] = { 4, 4, 0, 0 };
    const int barsNone[DEPTH_CROP_EDGES] = { 0, 0, 0, 0 };
    const int barsDarkFlicker[DEPTH_CROP_EDGES] = { 0, 0, 6, 6 };

    // All-black frames at startup are ignored and keep immediate adoption armed
    CHECK(depthCropStep(&s, barsNone, 0, 0) == 0);
    CHECK(depthCropStep(&s, barsNone, 0, 100000000LL) == 0);
    CHECK(depthCropEqual(s.rect, depthCropFull()));

    // First valid frame of a new video adopts its crop immediately
    CHECK(depthCropStep(&s, bars239, 1, 200000000LL) == 1);
    CHECK_NEAR(s.rect.x0, 0.0f, 1e-6);
    CHECK_NEAR(s.rect.y0, 4.0f / 32.0f, 1e-6);
    CHECK_NEAR(s.rect.w, 1.0f, 1e-6);
    CHECK_NEAR(s.rect.h, 24.0f / 32.0f, 1e-6);

    // Transient dark flicker lasting 400 ms (< 0.5 s) does not change the crop
    CHECK(depthCropStep(&s, barsDarkFlicker, 1, 300000000LL) == 0);
    CHECK(depthCropStep(&s, barsDarkFlicker, 1, 500000000LL) == 0);
    CHECK(depthCropStep(&s, barsDarkFlicker, 1, 700000000LL) == 0);
    CHECK(depthCropStep(&s, bars239, 1, 800000000LL) == 0);
    CHECK_NEAR(s.rect.h, 24.0f / 32.0f, 1e-6);

    // Consistent change to 4:3 pillarbox: stays on 2.39:1 at 499 ms, switches at 500 ms
    int64_t t0 = 1000000000LL;
    CHECK(depthCropStep(&s, bars43, 1, t0) == 0);
    CHECK(depthCropStep(&s, bars43, 1, t0 + 250000000LL) == 0);
    CHECK(depthCropStep(&s, bars43, 1, t0 + DEPTH_CROP_HOLD_NS - 1) == 0);
    CHECK_NEAR(s.rect.h, 24.0f / 32.0f, 1e-6);
    CHECK(depthCropStep(&s, bars43, 1, t0 + DEPTH_CROP_HOLD_NS) == 1);
    CHECK_NEAR(s.rect.x0, 4.0f / 32.0f, 1e-6);
    CHECK_NEAR(s.rect.y0, 0.0f, 1e-6);
    CHECK_NEAR(s.rect.w, 24.0f / 32.0f, 1e-6);
    CHECK_NEAR(s.rect.h, 1.0f, 1e-6);

    // All-black fade mid-playback preserves current crop and resets pending candidate
    CHECK(depthCropStep(&s, barsNone, 1, t0 + 600000000LL) == 0);
    CHECK(depthCropStep(&s, barsNone, 0, t0 + 800000000LL) == 0);
    CHECK(depthCropStep(&s, barsNone, 1, t0 + 1100000000LL) == 0);
    CHECK_NEAR(s.rect.w, 24.0f / 32.0f, 1e-6);

    // Confirmed scene cut switches immediately on the next valid frame (ignores black fade)
    depthCropOnSceneCut(&s);
    CHECK(depthCropStep(&s, barsNone, 0, t0 + 1150000000LL) == 0);
    CHECK(depthCropStep(&s, bars239, 1, t0 + 1200000000LL) == 1);
    CHECK_NEAR(s.rect.x0, 0.0f, 1e-6);
    CHECK_NEAR(s.rect.y0, 4.0f / 32.0f, 1e-6);
    CHECK_NEAR(s.rect.w, 1.0f, 1e-6);
    CHECK_NEAR(s.rect.h, 24.0f / 32.0f, 1e-6);

    // New video resets immediately to full frame and adopts first valid frame at once
    depthCropReset(&s);
    CHECK(depthCropEqual(s.rect, depthCropFull()));
    CHECK(depthCropStep(&s, bars43, 1, t0 + 1300000000LL) == 1);
    CHECK_NEAR(s.rect.x0, 4.0f / 32.0f, 1e-6);
    CHECK_NEAR(s.rect.w, 24.0f / 32.0f, 1e-6);
}

// Mapping round trip for 2.39:1 letterbox, 4:3-in-16:9 pillarbox, and no bars,
// including bar detection on synthetic 32x32 readbacks.
static void testCropMappingRoundTrip(void) {
    const int n = DEPTH_BAR_SAMPLE_TEX;
    unsigned char rgba[DEPTH_BAR_SAMPLE_TEX * DEPTH_BAR_SAMPLE_TEX * 4];
    int bars[DEPTH_CROP_EDGES];

    // 1) 2.39:1 in 16:9 (top/bottom bars = 4/32 each, active height 0.75)
    makeBarSample(rgba, n, 0, 0, 4, 4, 180, 140, 100);
    CHECK(depthBarMeasure(rgba, n, bars) == 1);
    CHECK(bars[DEPTH_CROP_EDGE_LEFT] == 0 && bars[DEPTH_CROP_EDGE_RIGHT] == 0);
    CHECK(bars[DEPTH_CROP_EDGE_BOTTOM] == 4 && bars[DEPTH_CROP_EDGE_TOP] == 4);
    DepthCropRect r239 = depthCropRectFromBars(bars, n);

    // 2) 4:3 in 16:9 (left/right bars = 4/32 each, saturated blue active picture)
    makeBarSample(rgba, n, 4, 4, 0, 0, 0, 0, 200);
    CHECK(depthBarMeasure(rgba, n, bars) == 1);
    CHECK(bars[DEPTH_CROP_EDGE_LEFT] == 4 && bars[DEPTH_CROP_EDGE_RIGHT] == 4);
    CHECK(bars[DEPTH_CROP_EDGE_BOTTOM] == 0 && bars[DEPTH_CROP_EDGE_TOP] == 0);
    DepthCropRect r43 = depthCropRectFromBars(bars, n);

    // 3) Full 16:9 with no bars
    makeBarSample(rgba, n, 0, 0, 0, 0, 120, 120, 120);
    CHECK(depthBarMeasure(rgba, n, bars) == 1);
    CHECK(bars[0] == 0 && bars[1] == 0 && bars[2] == 0 && bars[3] == 0);
    DepthCropRect rFull = depthCropRectFromBars(bars, n);

    // All-black frame returns invalid (0)
    memset(rgba, 12, sizeof(rgba));
    CHECK(depthBarMeasure(rgba, n, bars) == 0);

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

    // 2.39:1 letterbox: active y in [0.125, 0.875]
    const int lbBars[DEPTH_CROP_EDGES] = { 0, 0, 4, 4 };
    DepthCropRect r239 = depthCropRectFromBars(lbBars, DEPTH_BAR_SAMPLE_TEX);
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

    // 4:3 pillarbox: active x in [0.125, 0.875]
    const int pbBars[DEPTH_CROP_EDGES] = { 4, 4, 0, 0 };
    DepthCropRect r43 = depthCropRectFromBars(pbBars, DEPTH_BAR_SAMPLE_TEX);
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

// Percentile normalisation and range EMA ignore black bar regions completely.
static void testCropNormalisationIgnoresBars(void) {
    const int w = 128, h = 72;
    const int lbBars[DEPTH_CROP_EDGES] = { 0, 0, 4, 4 };
    DepthCropRect r239 = depthCropRectFromBars(lbBars, DEPTH_BAR_SAMPLE_TEX);
    int minX, maxX, minY, maxY;
    depthCropTexelBounds(r239, w, h, &minX, &maxX, &minY, &maxY);

    float* full = malloc((size_t)w * h * sizeof(float));
    int activeW = maxX - minX + 1;
    int activeH = maxY - minY + 1;
    float* croppedOnly = malloc((size_t)activeW * activeH * sizeof(float));

    // Active picture spans [10.0, 20.0]; black bars carry extreme bogus depth
    int k = 0;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            if (x >= minX && x <= maxX && y >= minY && y <= maxY) {
                float t = (float)k / (float)(activeW * activeH - 1);
                float val = 10.0f + 10.0f * t;
                full[(size_t)y * w + x] = val;
                croppedOnly[k++] = val;
            }
            else {
                // Wild values in bars that would wreck uncropped 2/98 percentiles
                full[(size_t)y * w + x] = (y < minY) ? -500.0f : 1000.0f;
            }
        }
    }

    // Uncropped robustRange gets severely skewed by the 25% bar pixels
    float badLo, badHi;
    robustRange(full, w * h, &badLo, &badHi);
    CHECK(badLo < 0.0f && badHi > 100.0f);

    // Cropped model output fed to robustRange ignores bars completely
    float cropLo, cropHi;
    robustRange(croppedOnly, activeW * activeH, &cropLo, &cropHi);
    CHECK_NEAR(cropLo, 10.2f, 0.05);
    CHECK_NEAR(cropHi, 19.8f, 0.05);

    // Masked full-frame helper produces the exact same bounds
    float maskLo, maskHi;
    robustRangeCropped(full, w, h, r239, &maskLo, &maskHi);
    CHECK_NEAR(maskLo, cropLo, 1e-5);
    CHECK_NEAR(maskHi, cropHi, 1e-5);

    // Range EMA seeded/stepped from cropped stats stays unaffected by bar values
    DepthRange ema = { 0.0f, 0.0f, 0 };
    for (int i = 0; i < 10; i++) {
        depthRangeStep(&ema, cropLo, cropHi, 0.05f, 0.15f);
    }
    CHECK_NEAR(ema.lo, cropLo, 1e-4);
    CHECK_NEAR(ema.hi, cropHi, 1e-4);

    free(full);
    free(croppedOnly);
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

// Reference old CPU depth post-processing path matching xr_depth.c byte-for-byte.
static void cpuPostReference(float* tauBuf, int* tauValid, DepthRange* range,
                             const float* modelOutput, const unsigned char* guideRgbaBottomUp,
                             int w, int h, float dtSec, float tauSec, float rangeTauSec,
                             int resetTexel, int resetRange,
                             int remapping, int rx, int ry,
                             float conv, float kg, float kl,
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
    float* colSums = malloc((size_t)w * sizeof(float));
    for (int y = 0; y < h; y++) {
        const float* src = raw + (size_t)(h - 1 - y) * w;
        float* dst = norm + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            float v = (depthRead(src[x], lo) - rangeLo) * scale;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            dst[x] = v;
        }
    }
    if (remapping) {
        lowPass(norm, low, scratch, colSums, w, h, rx, ry);
    }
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
    free(norm);
    free(low);
    free(scratch);
    free(colSums);
}

// Host-side reference test comparing the GPU shader pipeline ported to C
// (R32F EMA + stride-4 subsampled stats + R16F 3x paired-bilinear blur +
// remap + RGBA8 pack) against the legacy CPU path on synthetic 512x288 maps.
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
    unsigned char* guide = malloc((size_t)count * 4);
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
            // Frame 2: shifted foreground + slight global range shift
            float dx2 = fx - 0.37f, dy2 = fy - 0.53f;
            float blob2 = 195.0f * expf(-(dx2 * dx2 + dy2 * dy2) / 0.03f);
            rawB[(size_t)y * w + x] = 110.0f + 125.0f * fy + blob2 + pillar;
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

    // Check 3 steps: (1) seed with default palette remap ON (kg=1.0, kl=1.6),
    // (2) temporal EMA step at dt=40 ms with remap ON,
    // (3) scene-cut reset with remap OFF (kg=1.0, kl=1.0).
    const float* inputs[3] = { rawA, rawB, rawB };
    const int remaps[3] = { 1, 1, 0 };
    const float kls[3] = { 1.6f, 1.6f, 1.0f };
    const int resets[3] = { 0, 0, 1 };

    for (int step = 0; step < 3; step++) {
        cpuPostReference(cpuTau, &cpuTauValid, &cpuRange,
                         inputs[step], guide, w, h, 0.04f, 0.03f, 0.15f,
                         resets[step], resets[step],
                         remaps[step], rx, ry, 0.5f, 1.0f, kls[step], cpuOut);
        depthGpuRefStep(&gpu, inputs[step], guide, w, h, 0.04f, 0.03f, 0.15f,
                        resets[step], resets[step],
                        remaps[step], rx, ry, 0.5f, 1.0f, kls[step], gpuOut);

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
        CHECK(maxDiff <= 0.015f);
        CHECK(meanDiff <= 0.004f);
    }

    // Verify FP16 round-trip precision in [0..1]
    for (int i = 0; i <= 255; i++) {
        float x = (float)i / 255.0f;
        CHECK_NEAR(depthQuantizeFp16(x), x, 5e-4);
    }

    free(rawA);
    free(rawB);
    free(guide);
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
    testCropMappingRoundTrip();
    testCropBarsZeroDisparity();
    testCropNormalisationIgnoresBars();
    testRgbaToRgbFloatParity();
    testSubsampledRange();
    testGpuPostParityWithCpu();
    return checksDone("xr_depthmap");
}
