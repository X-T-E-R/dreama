#include <math.h>
#include <string.h>
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "xr_depthmap.h"
#include "xr_shared.h"

float depthSpanFloor(float lo) {
    // About eighty float steps at lo
    float floor = fabsf(lo) * 1e-5f;
    return floor > 1e-6f ? floor : 1e-6f;
}

// 2nd and 98th percentile of the model output, via a histogram. Using the
// raw min and max lets one stray pixel own the whole mapping: on a measured
// frame the 2..98 span was 638 of an 805 wide min/max range, so a fifth of
// the output range was being spent on a handful of pixels.
void robustRange(const float* v, int count, float* outLo, float* outHi) {
    float lo = INFINITY, hi = -INFINITY;
    int finite = 0;
    for (int i = 0; i < count; i++) {
        float x = v[i];
        if (!isfinite(x)) {
            continue;
        }
        if (x < lo) lo = x;
        if (x > hi) hi = x;
        finite++;
    }
    if (finite == 0) {
        *outLo = 0.0f;
        *outHi = 1.0f;
        return;
    }
    if (hi <= lo) {
        *outLo = lo;
        *outHi = lo + fmaxf(1.0f, depthSpanFloor(lo));
        return;
    }

    int hist[DEPTH_HIST_BINS];
    memset(hist, 0, sizeof(hist));
    float scale = DEPTH_HIST_BINS / (hi - lo);
    for (int i = 0; i < count; i++) {
        if (!isfinite(v[i])) {
            continue;
        }
        int b = (int)((v[i] - lo) * scale);
        if (b < 0) b = 0;
        if (b >= DEPTH_HIST_BINS) b = DEPTH_HIST_BINS - 1;
        hist[b]++;
    }

    int loTarget = (int)(finite * 0.02f);
    int hiTarget = (int)(finite * 0.98f);
    int acc = 0, loBin = 0, hiBin = DEPTH_HIST_BINS - 1;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= loTarget) {
            loBin = b;
            break;
        }
    }
    acc = 0;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= hiTarget) {
            hiBin = b;
            break;
        }
    }

    *outLo = lo + loBin / scale;
    *outHi = lo + (hiBin + 1) / scale;
    // Written so a NaN span takes the floor too
    if (!(*outHi - *outLo >= depthSpanFloor(*outLo))) {
        *outHi = *outLo + depthSpanFloor(*outLo);
    }
}

static void boxBlurH(const float* src, float* dst, int w, int h, int r) {
    float inv = 1.0f / (float)(2 * r + 1);
    for (int y = 0; y < h; y++) {
        const float* s = src + (size_t)y * w;
        float* d = dst + (size_t)y * w;
        float sum = 0.0f;
        for (int i = -r; i <= r; i++) {
            int x = i < 0 ? 0 : (i >= w ? w - 1 : i);
            sum += s[x];
        }
        for (int x = 0; x < w; x++) {
            d[x] = sum * inv;
            int add = x + r + 1;
            int sub = x - r;
            sum += s[add >= w ? w - 1 : add] - s[sub < 0 ? 0 : sub];
        }
    }
}

// Column sums carried a row at a time. The obvious version, one column at a
// time, strides a whole row between reads and misses cache on every access,
// which cost 15 ms here rather than 1.
static void boxBlurV(const float* src, float* dst, int w, int h, int r, float* colSums) {
    float inv = 1.0f / (float)(2 * r + 1);
    memset(colSums, 0, (size_t)w * sizeof(float));
    for (int i = -r; i <= r; i++) {
        int y = i < 0 ? 0 : (i >= h ? h - 1 : i);
        const float* s = src + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            colSums[x] += s[x];
        }
    }
    for (int y = 0; y < h; y++) {
        float* d = dst + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            d[x] = colSums[x] * inv;
        }
        int add = y + r + 1;
        int sub = y - r;
        const float* a = src + (size_t)(add >= h ? h - 1 : add) * w;
        const float* b = src + (size_t)(sub < 0 ? 0 : sub) * w;
        for (int x = 0; x < w; x++) {
            colSums[x] += a[x] - b[x];
        }
    }
}

// Three box passes is close enough to a gaussian
void lowPass(const float* src, float* dst, float* scratch, float* colSums, int w, int h,
             int rx, int ry) {
    boxBlurH(src, scratch, w, h, rx);
    boxBlurV(scratch, dst, w, h, ry, colSums);
    boxBlurH(dst, scratch, w, h, rx);
    boxBlurV(scratch, dst, w, h, ry, colSums);
    boxBlurH(dst, scratch, w, h, rx);
    boxBlurV(scratch, dst, w, h, ry, colSums);
}

int depthSizeOk(int w, int h) {
    return w >= 64 && h >= 64 && w <= DEPTH_TEX_W_MAX && h <= DEPTH_TEX_H_MAX
            && w % 8 == 0 && h % 8 == 0;
}

// Averaging over real time rather than per map was prompted by Nightfall
// (github.com/tB0nE/nightfall, GPLv3), which smooths its maps this way; the
// code here is our own.
float depthTauAlpha(float dtSec, float tauSec) {
    if (!(tauSec > 0.0f)) {
        return 1.0f;
    }
    float dt = dtSec < DEPTH_TAU_DT_MIN_S ? DEPTH_TAU_DT_MIN_S
             : dtSec > DEPTH_TAU_DT_MAX_S ? DEPTH_TAU_DT_MAX_S : dtSec;
    return 1.0f - expf(-dt / tauSec);
}

void depthTauBlend(float* avg, const float* v, int count, float alpha, int seed) {
    for (int i = 0; i < count; i++) {
        float x = v[i];
        if (seed) {
            avg[i] = x;
        }
        else if (isfinite(x)) {
            float a = avg[i];
            avg[i] = isfinite(a) ? a + alpha * (x - a) : x;
        }
    }
}

void depthRangeStep(DepthRange* r, float lo, float hi, float dtSec, float tauSec) {
    if (!r->valid || !(tauSec > 0.0f)) {
        r->lo = lo;
        r->hi = hi;
        r->valid = 1;
        return;
    }
    float a = depthTauAlpha(dtSec, tauSec);
    r->lo += a * (lo - r->lo);
    r->hi += a * (hi - r->hi);
}

float depthRangeScale(const DepthRange* r) {
    float span = r->hi - r->lo;
    float least = depthSpanFloor(r->lo);
    return 1.0f / (span >= least ? span : least);
}

// Cell edges come from h * i / 16 and w * i / 16, so a side 16 does not divide
// still has every pixel in a cell. Each band of rows is summed a column at a
// time first, which vectorises, and the luma weights go on once per cell. The
// histogram samples a lattice of about 64 by 64 pixels, plenty for 16 bins,
// into four sets of counts in turn, so a run of pixels in one bin is not a
// chain of increments each waiting on the one before.
void depthThumbMake(DepthThumb* t, const float* rgb, int w, int h) {
    if (w < DEPTH_CUT_GRID || h < DEPTH_CUT_GRID) {
        memset(t, 0, sizeof(*t));
        return;
    }
    float cols[3 * w];
    for (int by = 0; by < DEPTH_CUT_GRID; by++) {
        int y0 = by * h / DEPTH_CUT_GRID;
        int y1 = (by + 1) * h / DEPTH_CUT_GRID;
        memset(cols, 0, sizeof(cols));
        for (int y = y0; y < y1; y++) {
            const float* row = rgb + (size_t)y * w * 3;
            for (int i = 0; i < 3 * w; i++) {
                cols[i] += row[i];
            }
        }
        for (int bx = 0; bx < DEPTH_CUT_GRID; bx++) {
            int x0 = bx * w / DEPTH_CUT_GRID;
            int x1 = (bx + 1) * w / DEPTH_CUT_GRID;
            float r = 0.0f, g = 0.0f, b = 0.0f;
            for (int x = x0; x < x1; x++) {
                r += cols[x * 3 + 0];
                g += cols[x * 3 + 1];
                b += cols[x * 3 + 2];
            }
            int count = (y1 - y0) * (x1 - x0);
            t->grid[by * DEPTH_CUT_GRID + bx] = count > 0
                    ? (0.299f * r + 0.587f * g + 0.114f * b) / (float)count : 0.0f;
        }
    }

    int hist[4][DEPTH_CUT_BINS];
    memset(hist, 0, sizeof(hist));
    int stepX = w / 64 > 1 ? w / 64 : 1;
    int stepY = h / 64 > 1 ? h / 64 : 1;
    int samples = 0;
    for (int y = stepY / 2; y < h; y += stepY) {
        const float* row = rgb + (size_t)y * w * 3;
        for (int x = stepX / 2, i = 0; x < w; x += stepX, i++) {
            const float* q = row + x * 3;
            float l = 0.299f * q[0] + 0.587f * q[1] + 0.114f * q[2];
            int bin = (int)(l * DEPTH_CUT_BINS);
            bin = bin < 0 ? 0 : bin >= DEPTH_CUT_BINS ? DEPTH_CUT_BINS - 1 : bin;
            hist[i & 3][bin]++;
            samples++;
        }
    }
    float inv = samples > 0 ? 1.0f / (float)samples : 0.0f;
    for (int bin = 0; bin < DEPTH_CUT_BINS; bin++) {
        t->hist[bin] = (hist[0][bin] + hist[1][bin] + hist[2][bin] + hist[3][bin]) * inv;
    }
}

float depthThumbDiff(const DepthThumb* a, const DepthThumb* b) {
    float sum = 0.0f;
    for (int i = 0; i < DEPTH_CUT_GRID * DEPTH_CUT_GRID; i++) {
        sum += fabsf(a->grid[i] - b->grid[i]);
    }
    return sum / (DEPTH_CUT_GRID * DEPTH_CUT_GRID);
}

float depthThumbHistDiff(const DepthThumb* a, const DepthThumb* b) {
    float sum = 0.0f;
    for (int i = 0; i < DEPTH_CUT_BINS; i++) {
        sum += fabsf(a->hist[i] - b->hist[i]);
    }
    return 0.5f * sum;
}

float depthThumbCorr(const DepthThumb* a, const DepthThumb* b) {
    const int count = DEPTH_CUT_GRID * DEPTH_CUT_GRID;
    float ma = 0.0f, mb = 0.0f;
    for (int i = 0; i < count; i++) {
        ma += a->grid[i];
        mb += b->grid[i];
    }
    ma /= count;
    mb /= count;
    float ab = 0.0f, aa = 0.0f, bb = 0.0f;
    for (int i = 0; i < count; i++) {
        float x = a->grid[i] - ma;
        float y = b->grid[i] - mb;
        ab += x * y;
        aa += x * x;
        bb += y * y;
    }
    if (aa < DEPTH_CUT_FLAT * count || bb < DEPTH_CUT_FLAT * count) {
        return 0.0f;
    }
    return ab / sqrtf(aa * bb);
}

// A cut is a settled picture, one jump, then a capture that stays with where
// the jump went. A flash jumps there and back and a fast pan is a run of
// jumps, so neither is confirmed, though the per texel average still starts
// again at every jump, which costs one map without it. A fade or an exposure
// change keeps the layout, which the correlation sees, and a pan across a
// skipped capture moves about as far on the steps either side of it and
// further again from the capture two back.
int depthCutStep(DepthCut* c, const DepthThumb* t, float* diff, float* hist) {
    if (!c->haveLast) {
        c->last = *t;
        c->haveLast = 1;
        c->haveOlder = 0;
        c->lastJumped = 0;
        c->pending = 0;
        c->lastDiff = 0.0f;
        *diff = 0.0f;
        *hist = 0.0f;
        return 0;
    }
    float d = depthThumbDiff(t, &c->last);
    float h = depthThumbHistDiff(t, &c->last);
    int jump = d > DEPTH_CUT_JUMP_DIFF || h > DEPTH_CUT_JUMP_HIST;
    int result = jump ? DEPTH_CUT_JUMP : 0;
    *diff = d;
    *hist = h;

    if (c->pending) {
        c->pending = 0;
        int farFromBefore = depthThumbDiff(t, &c->before) > DEPTH_CUT_JUMP_DIFF
                || depthThumbHistDiff(t, &c->before) > DEPTH_CUT_JUMP_HIST;
        int nearLast = d < DEPTH_CUT_SAME_DIFF && h < DEPTH_CUT_SAME_HIST;
        float corr = depthThumbCorr(&c->last, &c->before);
        float around = c->settledDiff > d ? c->settledDiff : d;
        if (farFromBefore && nearLast && corr < DEPTH_CUT_CORR_MAX
                && c->jumpDiff >= DEPTH_CUT_STAND_OUT * around
                && c->twoBackDiff <= DEPTH_CUT_TWO_BACK * c->jumpDiff) {
            result |= DEPTH_CUT_CONFIRMED;
            *diff = c->jumpDiff;
            *hist = c->jumpHist;
            c->corr = corr;
        }
    }
    // Only a jump out of a capture that did not jump waits for confirmation,
    // so this never arms over one already waiting
    if (jump && !c->lastJumped) {
        c->pending = 1;
        c->before = c->last;
        c->settledDiff = c->lastDiff;
        c->twoBackDiff = c->haveOlder ? depthThumbDiff(t, &c->older) : d;
        c->jumpDiff = d;
        c->jumpHist = h;
    }
    c->lastJumped = jump;
    c->lastDiff = d;
    c->older = c->last;
    c->haveOlder = 1;
    c->last = *t;
    return result;
}

void depthResetsSet(DepthResets* r, int pair, int flags) {
    r->pair[pair] = flags;
}

int depthResetsTake(DepthResets* r, int pair) {
    int due = r->pair[pair] | r->carry;
    r->pair[pair] = 0;
    r->carry = 0;
    return due;
}

void depthResetsDrop(DepthResets* r, int pair) {
    r->carry |= r->pair[pair];
    r->pair[pair] = 0;
}

int depthBarMeasure(const unsigned char* rgba, int n, int outBars[DEPTH_CROP_EDGES]) {
    memset(outBars, 0, DEPTH_CROP_EDGES * sizeof(int));
    if (rgba == NULL || n <= 0 || n > DEPTH_BAR_SAMPLE_TEX) {
        return 0;
    }
    float rowSum[DEPTH_BAR_SAMPLE_TEX];
    float colSum[DEPTH_BAR_SAMPLE_TEX];
    for (int i = 0; i < n; i++) {
        rowSum[i] = 0.0f;
        colSum[i] = 0.0f;
    }
    for (int y = 0; y < n; y++) {
        for (int x = 0; x < n; x++) {
            const unsigned char* p = rgba + ((size_t)y * n + x) * 4;
            // Brightest channel rather than weighted luma so saturated blue at
            // the picture edge is not mistaken for a black bar.
            int m = p[0] > p[1] ? p[0] : p[1];
            if (p[2] > m) {
                m = p[2];
            }
            float l = m * (1.0f / 255.0f);
            rowSum[y] += l;
            colSum[x] += l;
        }
    }

    int rowBar[DEPTH_BAR_SAMPLE_TEX];
    int colBar[DEPTH_BAR_SAMPLE_TEX];
    int rowsBar = 0;
    int colsBar = 0;
    for (int i = 0; i < n; i++) {
        rowBar[i] = rowSum[i] * (1.0f / (float)n) < DEPTH_BAR_LUMA;
        colBar[i] = colSum[i] * (1.0f / (float)n) < DEPTH_BAR_LUMA;
        rowsBar += rowBar[i];
        colsBar += colBar[i];
    }

    // All-black frame (fade to black or stall): report invalid so depth crop
    // holds its active rectangle instead of collapsing or resetting.
    if (rowsBar >= n || colsBar >= n) {
        return 0;
    }

    while (outBars[DEPTH_CROP_EDGE_BOTTOM] < n && rowBar[outBars[DEPTH_CROP_EDGE_BOTTOM]]) {
        outBars[DEPTH_CROP_EDGE_BOTTOM]++;
    }
    while (outBars[DEPTH_CROP_EDGE_TOP] < n && rowBar[n - 1 - outBars[DEPTH_CROP_EDGE_TOP]]) {
        outBars[DEPTH_CROP_EDGE_TOP]++;
    }
    while (outBars[DEPTH_CROP_EDGE_LEFT] < n && colBar[outBars[DEPTH_CROP_EDGE_LEFT]]) {
        outBars[DEPTH_CROP_EDGE_LEFT]++;
    }
    while (outBars[DEPTH_CROP_EDGE_RIGHT] < n && colBar[n - 1 - outBars[DEPTH_CROP_EDGE_RIGHT]]) {
        outBars[DEPTH_CROP_EDGE_RIGHT]++;
    }
    for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
        if (outBars[e] > DEPTH_BAR_MAX) {
            outBars[e] = DEPTH_BAR_MAX;
        }
    }
    return 1;
}

DepthCropRect depthCropRectFromBars(const int bars[DEPTH_CROP_EDGES], int sampleTex) {
    if (bars == NULL || sampleTex <= 0) {
        return depthCropFull();
    }
    int left = bars[DEPTH_CROP_EDGE_LEFT];
    int right = bars[DEPTH_CROP_EDGE_RIGHT];
    int bottom = bars[DEPTH_CROP_EDGE_BOTTOM];
    int top = bars[DEPTH_CROP_EDGE_TOP];
    if (left < 0) left = 0;
    if (right < 0) right = 0;
    if (bottom < 0) bottom = 0;
    if (top < 0) top = 0;
    if (left > DEPTH_BAR_MAX) left = DEPTH_BAR_MAX;
    if (right > DEPTH_BAR_MAX) right = DEPTH_BAR_MAX;
    if (bottom > DEPTH_BAR_MAX) bottom = DEPTH_BAR_MAX;
    if (top > DEPTH_BAR_MAX) top = DEPTH_BAR_MAX;
    if (left + right >= sampleTex || bottom + top >= sampleTex) {
        return depthCropFull();
    }
    DepthCropRect r;
    r.x0 = (float)left / (float)sampleTex;
    r.y0 = (float)bottom / (float)sampleTex;
    r.w = (float)(sampleTex - left - right) / (float)sampleTex;
    r.h = (float)(sampleTex - bottom - top) / (float)sampleTex;
    return r;
}

void depthCropInit(DepthCropState* s) {
    memset(s, 0, sizeof(*s));
    s->rect = depthCropFull();
    s->immediateNext = 1;
}

void depthCropReset(DepthCropState* s) {
    depthCropInit(s);
}

void depthCropOnSceneCut(DepthCropState* s) {
    s->immediateNext = 1;
    s->hasCandidate = 0;
}

static int barsEqual(const int a[DEPTH_CROP_EDGES], const int b[DEPTH_CROP_EDGES]) {
    for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
        if (a[e] != b[e]) {
            return 0;
        }
    }
    return 1;
}

int depthCropStep(DepthCropState* s, const int measured[DEPTH_CROP_EDGES], int validFrame,
                  int64_t nowNs) {
    if (s == NULL || measured == NULL || !validFrame) {
        if (s != NULL && !validFrame) {
            s->hasCandidate = 0;
        }
        return 0;
    }

    int clamped[DEPTH_CROP_EDGES];
    for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
        int v = measured[e];
        if (v < 0) v = 0;
        if (v > DEPTH_BAR_MAX) v = DEPTH_BAR_MAX;
        clamped[e] = v;
    }

    if (s->immediateNext) {
        s->immediateNext = 0;
        s->hasCandidate = 0;
        if (barsEqual(clamped, s->applied)) {
            return 0;
        }
        memcpy(s->applied, clamped, sizeof(clamped));
        s->rect = depthCropRectFromBars(s->applied, DEPTH_BAR_SAMPLE_TEX);
        return 1;
    }

    if (barsEqual(clamped, s->applied)) {
        s->hasCandidate = 0;
        return 0;
    }

    if (s->hasCandidate && barsEqual(clamped, s->candidate)) {
        if (nowNs - s->candidateSinceNs >= DEPTH_CROP_HOLD_NS) {
            memcpy(s->applied, clamped, sizeof(clamped));
            s->rect = depthCropRectFromBars(s->applied, DEPTH_BAR_SAMPLE_TEX);
            s->hasCandidate = 0;
            return 1;
        }
        return 0;
    }

    memcpy(s->candidate, clamped, sizeof(clamped));
    s->hasCandidate = 1;
    s->candidateSinceNs = nowNs;
    return 0;
}

int depthCropContains(DepthCropRect r, float u, float v) {
    return u >= r.x0 && u <= r.x0 + r.w && v >= r.y0 && v <= r.y0 + r.h;
}

void depthCropFullToActive(DepthCropRect r, float fullU, float fullV, float* outU, float* outV) {
    float u = r.w > 1e-6f ? (fullU - r.x0) / r.w : 0.0f;
    float v = r.h > 1e-6f ? (fullV - r.y0) / r.h : 0.0f;
    if (u < 0.0f) u = 0.0f;
    if (u > 1.0f) u = 1.0f;
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    if (outU != NULL) *outU = u;
    if (outV != NULL) *outV = v;
}

void depthCropActiveToFull(DepthCropRect r, float actU, float actV, float* outU, float* outV) {
    if (actU < 0.0f) actU = 0.0f;
    if (actU > 1.0f) actU = 1.0f;
    if (actV < 0.0f) actV = 0.0f;
    if (actV > 1.0f) actV = 1.0f;
    if (outU != NULL) *outU = r.x0 + actU * r.w;
    if (outV != NULL) *outV = r.y0 + actV * r.h;
}

int depthCropMapOverlayBand(DepthCropRect r, float vTopFrac, float vBotFrac,
                            float* outTopFrac, float* outBotFrac) {
    if (r.h <= 1e-6f) {
        return 0;
    }
    // Top-down [0..1] fraction of the active picture inside the full frame:
    // v_plain.y = 1.0 is top (f = 0), v_plain.y = 0.0 is bottom (f = 1).
    float activeTop = 1.0f - (r.y0 + r.h);
    float activeBot = 1.0f - r.y0;
    float lo = vTopFrac > activeTop ? vTopFrac : activeTop;
    float hi = vBotFrac < activeBot ? vBotFrac : activeBot;
    if (hi <= lo + 1e-4f) {
        return 0;
    }
    float mappedTop = (lo - activeTop) / r.h;
    float mappedBot = (hi - activeTop) / r.h;
    if (mappedTop < 0.0f) mappedTop = 0.0f;
    if (mappedTop > 1.0f) mappedTop = 1.0f;
    if (mappedBot < 0.0f) mappedBot = 0.0f;
    if (mappedBot > 1.0f) mappedBot = 1.0f;
    if (mappedBot <= mappedTop + 1e-4f) {
        return 0;
    }
    if (outTopFrac != NULL) *outTopFrac = mappedTop;
    if (outBotFrac != NULL) *outBotFrac = mappedBot;
    return 1;
}

void depthCropTexelBounds(DepthCropRect r, int w, int h,
                          int* outMinX, int* outMaxX, int* outMinY, int* outMaxY) {
    int minX = (int)ceilf(r.x0 * (float)w - 0.5f);
    int maxX = (int)floorf((r.x0 + r.w) * (float)w - 0.5f);
    int minY = (int)ceilf(r.y0 * (float)h - 0.5f);
    int maxY = (int)floorf((r.y0 + r.h) * (float)h - 0.5f);
    if (minX < 0) minX = 0;
    if (minX > w - 1) minX = w - 1;
    if (maxX < minX) maxX = minX;
    if (maxX > w - 1) maxX = w - 1;
    if (minY < 0) minY = 0;
    if (minY > h - 1) minY = h - 1;
    if (maxY < minY) maxY = minY;
    if (maxY > h - 1) maxY = h - 1;
    if (outMinX != NULL) *outMinX = minX;
    if (outMaxX != NULL) *outMaxX = maxX;
    if (outMinY != NULL) *outMinY = minY;
    if (outMaxY != NULL) *outMaxY = maxY;
}

float depthCropEvalDepth(const float* activeDepth, int dw, int dh, DepthCropRect r,
                         float fullU, float fullV, float convergence) {
    if (activeDepth == NULL || dw <= 0 || dh <= 0 || !depthCropContains(r, fullU, fullV)) {
        return convergence;
    }
    float au, av;
    depthCropFullToActive(r, fullU, fullV, &au, &av);
    float fx = au * (float)dw - 0.5f;
    float fy = av * (float)dh - 0.5f;
    int x0 = (int)floorf(fx);
    int y0 = (int)floorf(fy);
    float tx = fx - (float)x0;
    float ty = fy - (float)y0;
    int x1 = x0 + 1;
    int y1 = y0 + 1;
    if (x0 < 0) x0 = 0;
    if (x0 >= dw) x0 = dw - 1;
    if (x1 < 0) x1 = 0;
    if (x1 >= dw) x1 = dw - 1;
    if (y0 < 0) y0 = 0;
    if (y0 >= dh) y0 = dh - 1;
    if (y1 < 0) y1 = 0;
    if (y1 >= dh) y1 = dh - 1;
    float d00 = activeDepth[(size_t)y0 * dw + x0];
    float d10 = activeDepth[(size_t)y0 * dw + x1];
    float d01 = activeDepth[(size_t)y1 * dw + x0];
    float d11 = activeDepth[(size_t)y1 * dw + x1];
    float d0 = d00 + tx * (d10 - d00);
    float d1 = d01 + tx * (d11 - d01);
    return d0 + ty * (d1 - d0);
}

void robustRangeCropped(const float* fullMap, int w, int h, DepthCropRect r,
                        float* outLo, float* outHi) {
    if (fullMap == NULL || w <= 0 || h <= 0) {
        *outLo = 0.0f;
        *outHi = 1.0f;
        return;
    }
    int minX, maxX, minY, maxY;
    depthCropTexelBounds(r, w, h, &minX, &maxX, &minY, &maxY);
    float lo = INFINITY, hi = -INFINITY;
    int finite = 0;
    for (int y = minY; y <= maxY; y++) {
        const float* row = fullMap + (size_t)y * w;
        for (int x = minX; x <= maxX; x++) {
            float v = row[x];
            if (!isfinite(v)) {
                continue;
            }
            if (v < lo) lo = v;
            if (v > hi) hi = v;
            finite++;
        }
    }
    if (finite == 0) {
        *outLo = 0.0f;
        *outHi = 1.0f;
        return;
    }
    if (hi <= lo) {
        *outLo = lo;
        *outHi = lo + fmaxf(1.0f, depthSpanFloor(lo));
        return;
    }
    int hist[DEPTH_HIST_BINS];
    memset(hist, 0, sizeof(hist));
    float scale = DEPTH_HIST_BINS / (hi - lo);
    for (int y = minY; y <= maxY; y++) {
        const float* row = fullMap + (size_t)y * w;
        for (int x = minX; x <= maxX; x++) {
            float v = row[x];
            if (!isfinite(v)) {
                continue;
            }
            int b = (int)((v - lo) * scale);
            if (b < 0) b = 0;
            if (b >= DEPTH_HIST_BINS) b = DEPTH_HIST_BINS - 1;
            hist[b]++;
        }
    }
    int loTarget = (int)(finite * 0.02f);
    int hiTarget = (int)(finite * 0.98f);
    int acc = 0, loBin = 0, hiBin = DEPTH_HIST_BINS - 1;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= loTarget) {
            loBin = b;
            break;
        }
    }
    acc = 0;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= hiTarget) {
            hiBin = b;
            break;
        }
    }
    *outLo = lo + loBin / scale;
    *outHi = lo + (hiBin + 1) / scale;
    if (!(*outHi - *outLo >= depthSpanFloor(*outLo))) {
        *outHi = *outLo + depthSpanFloor(*outLo);
    }
}

void depthRgbaToRgbFloatScalar(const unsigned char* rgbaBottomUp, float* rgbTopDown, int w, int h) {
    const float inv255 = 1.0f / 255.0f;
    for (int y = 0; y < h; y++) {
        const unsigned char* src = rgbaBottomUp + (size_t)(h - 1 - y) * w * 4;
        float* dst = rgbTopDown + (size_t)y * w * 3;
        for (int x = 0; x < w; x++) {
            dst[x * 3 + 0] = src[x * 4 + 0] * inv255;
            dst[x * 3 + 1] = src[x * 4 + 1] * inv255;
            dst[x * 3 + 2] = src[x * 4 + 2] * inv255;
        }
    }
}

void depthRgbaToRgbFloat(const unsigned char* rgbaBottomUp, float* rgbTopDown, int w, int h) {
#if defined(__ARM_NEON) || defined(__aarch64__)
    const float inv255 = 1.0f / 255.0f;
    const float32x4_t scale = vdupq_n_f32(inv255);
    for (int y = 0; y < h; y++) {
        const unsigned char* src = rgbaBottomUp + (size_t)(h - 1 - y) * w * 4;
        float* dst = rgbTopDown + (size_t)y * w * 3;
        int x = 0;
        for (; x + 8 <= w; x += 8) {
            uint8x8x4_t px = vld4_u8(src + (size_t)x * 4);
            uint16x8_t r16 = vmovl_u8(px.val[0]);
            uint16x8_t g16 = vmovl_u8(px.val[1]);
            uint16x8_t b16 = vmovl_u8(px.val[2]);

            float32x4x3_t lo;
            lo.val[0] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(r16))), scale);
            lo.val[1] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(g16))), scale);
            lo.val[2] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(b16))), scale);
            vst3q_f32(dst + (size_t)x * 3, lo);

            float32x4x3_t hi;
            hi.val[0] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(r16))), scale);
            hi.val[1] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(g16))), scale);
            hi.val[2] = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(b16))), scale);
            vst3q_f32(dst + (size_t)(x + 4) * 3, hi);
        }
        for (; x < w; x++) {
            dst[x * 3 + 0] = src[x * 4 + 0] * inv255;
            dst[x * 3 + 1] = src[x * 4 + 1] * inv255;
            dst[x * 3 + 2] = src[x * 4 + 2] * inv255;
        }
    }
#else
    depthRgbaToRgbFloatScalar(rgbaBottomUp, rgbTopDown, w, h);
#endif
}

void depthSubsampleRaw(const float* raw, int w, int h, int stride,
                       float* outSub, int* outSubW, int* outSubH) {
    if (stride < 1) stride = 1;
    int sx0 = w >= stride ? stride / 2 : 0;
    int sy0 = h >= stride ? stride / 2 : 0;
    int sw = 0, sh = 0;
    for (int y = sy0; y < h; y += stride) {
        const float* row = raw + (size_t)y * w;
        int col = 0;
        for (int x = sx0; x < w; x += stride) {
            outSub[(size_t)sh * ((w - sx0 + stride - 1) / stride) + col] = row[x];
            col++;
        }
        sw = col;
        sh++;
    }
    if (outSubW != NULL) *outSubW = sw;
    if (outSubH != NULL) *outSubH = sh;
}

void robustRangeSubsampled(const float* v, int w, int h, int stride,
                           float* outLo, float* outHi) {
    if (v == NULL || w <= 0 || h <= 0) {
        *outLo = 0.0f;
        *outHi = 1.0f;
        return;
    }
    if (stride < 1) stride = 1;
    int sx0 = w >= stride ? stride / 2 : 0;
    int sy0 = h >= stride ? stride / 2 : 0;
    float lo = INFINITY, hi = -INFINITY;
    int finite = 0;
    for (int y = sy0; y < h; y += stride) {
        const float* row = v + (size_t)y * w;
        for (int x = sx0; x < w; x += stride) {
            float val = row[x];
            if (!isfinite(val)) {
                continue;
            }
            if (val < lo) lo = val;
            if (val > hi) hi = val;
            finite++;
        }
    }
    if (finite == 0) {
        *outLo = 0.0f;
        *outHi = 1.0f;
        return;
    }
    if (hi <= lo) {
        *outLo = lo;
        *outHi = lo + fmaxf(1.0f, depthSpanFloor(lo));
        return;
    }
    int hist[DEPTH_HIST_BINS];
    memset(hist, 0, sizeof(hist));
    float scale = DEPTH_HIST_BINS / (hi - lo);
    for (int y = sy0; y < h; y += stride) {
        const float* row = v + (size_t)y * w;
        for (int x = sx0; x < w; x += stride) {
            float val = row[x];
            if (!isfinite(val)) {
                continue;
            }
            int b = (int)((val - lo) * scale);
            if (b < 0) b = 0;
            if (b >= DEPTH_HIST_BINS) b = DEPTH_HIST_BINS - 1;
            hist[b]++;
        }
    }
    int loTarget = (int)(finite * 0.02f);
    int hiTarget = (int)(finite * 0.98f);
    int acc = 0, loBin = 0, hiBin = DEPTH_HIST_BINS - 1;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= loTarget) {
            loBin = b;
            break;
        }
    }
    acc = 0;
    for (int b = 0; b < DEPTH_HIST_BINS; b++) {
        acc += hist[b];
        if (acc >= hiTarget) {
            hiBin = b;
            break;
        }
    }
    *outLo = lo + loBin / scale;
    *outHi = lo + (hiBin + 1) / scale;
    if (!(*outHi - *outLo >= depthSpanFloor(*outLo))) {
        *outHi = *outLo + depthSpanFloor(*outLo);
    }
}

float depthQuantizeFp16(float x) {
    if (!isfinite(x)) {
        return x;
    }
    uint32_t bits = 0;
    memcpy(&bits, &x, sizeof(bits));
    uint32_t sign = (bits >> 31) & 1u;
    int exp = (int)((bits >> 23) & 0xFFu) - 127;
    uint32_t mant = bits & 0x7FFFFFu;
    if (exp > 15) {
        return sign ? -65504.0f : 65504.0f;
    }
    if (exp < -24) {
        return sign ? -0.0f : 0.0f;
    }
    if (exp < -14) {
        // Subnormal binary16: 10-bit mantissa shifted down
        uint32_t fullMant = mant | 0x800000u;
        int shift = -14 - exp + 13;
        uint32_t halfMant = (fullMant + (1u << (shift - 1))) >> shift;
        float res = ldexpf((float)halfMant, -24);
        return sign ? -res : res;
    }
    // Normal binary16: round 23-bit mantissa to 10 bits (round-to-nearest-even)
    uint32_t roundBit = (mant >> 12) & 1u;
    uint32_t sticky = mant & 0xFFFu;
    uint32_t hMant = mant >> 13;
    if (roundBit && (sticky || (hMant & 1u))) {
        hMant++;
        if (hMant == 0x400u) {
            hMant = 0;
            exp++;
            if (exp > 15) {
                return sign ? -65504.0f : 65504.0f;
            }
        }
    }
    uint32_t outBits = (sign << 31) | ((uint32_t)(exp + 127) << 23) | (hMant << 13);
    float out = 0.0f;
    memcpy(&out, &outBits, sizeof(out));
    return out;
}

// Simulates GL_LINEAR + GL_CLAMP_TO_EDGE 1D sampling along one axis, matching
// DEPTH_BLUR_FRAGMENT_SRC's paired-bilinear shader exactly.
static float sampleLinear1D(const float* src, int w, int h, int x, int y,
                            float uvOffX, float uvOffY) {
    float fx = ((float)x + 0.5f) + uvOffX * (float)w - 0.5f;
    float fy = ((float)y + 0.5f) + uvOffY * (float)h - 0.5f;
    if (fx < 0.0f) fx = 0.0f;
    if (fx > (float)(w - 1)) fx = (float)(w - 1);
    if (fy < 0.0f) fy = 0.0f;
    if (fy > (float)(h - 1)) fy = (float)(h - 1);
    int x0 = (int)floorf(fx);
    int y0 = (int)floorf(fy);
    int x1 = x0 + 1 < w ? x0 + 1 : w - 1;
    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
    float tx = fx - (float)x0;
    float ty = fy - (float)y0;
    float s00 = src[(size_t)y0 * w + x0];
    float s10 = src[(size_t)y0 * w + x1];
    float s01 = src[(size_t)y1 * w + x0];
    float s11 = src[(size_t)y1 * w + x1];
    float a = s00 + tx * (s10 - s00);
    float b = s01 + tx * (s11 - s01);
    return a + ty * (b - a);
}

static void gpuBlurPassRef(const float* src, float* dst, int w, int h, int radius, int horiz) {
    float stepX = horiz ? 1.0f / (float)w : 0.0f;
    float stepY = horiz ? 0.0f : 1.0f / (float)h;
    float inv = 1.0f / (float)(2 * radius + 1);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            float sum = sampleLinear1D(src, w, h, x, y, 0.0f, 0.0f);
            int k = 1;
            for (; k + 1 <= radius; k += 2) {
                float off = (float)k + 0.5f;
                sum += 2.0f * (sampleLinear1D(src, w, h, x, y, off * stepX, off * stepY)
                             + sampleLinear1D(src, w, h, x, y, -off * stepX, -off * stepY));
            }
            if (k <= radius) {
                float off = (float)k;
                sum += sampleLinear1D(src, w, h, x, y, off * stepX, off * stepY)
                     + sampleLinear1D(src, w, h, x, y, -off * stepX, -off * stepY);
            }
            dst[(size_t)y * w + x] = depthQuantizeFp16(sum * inv);
        }
    }
}

void depthGpuRefStep(DepthGpuRefState* st, const float* modelOutput,
                     const unsigned char* guideRgbaBottomUp,
                     int w, int h, float dtSec, float tauSec, float rangeTauSec,
                     int resetTexel, int resetRange,
                     int remapping, int rx, int ry,
                     float conv, float kg, float kl,
                     unsigned char* outRgbaBottomUp) {
    if (resetTexel) {
        st->emaValid = 0;
    }
    if (resetRange) {
        st->range.valid = 0;
    }

    int seed = !(tauSec > 0.0f) || !st->emaValid;
    float alpha = seed ? 1.0f : depthTauAlpha(dtSec, tauSec);

    // 1) CPU subsampled EMA + 2/98 percentile + range EMA
    int sw = 0, sh = 0;
    depthSubsampleRaw(modelOutput, w, h, DEPTH_STATS_STRIDE, st->subRaw, &sw, &sh);
    st->subW = sw;
    st->subH = sh;
    depthTauBlend(st->subTau, st->subRaw, sw * sh, alpha, seed);
    float lo, hi;
    robustRange(st->subTau, sw * sh, &lo, &hi);
    depthRangeStep(&st->range, lo, hi, dtSec, rangeTauSec);
    float rangeLo = st->range.lo;
    float rangeScale = depthRangeScale(&st->range);

    // 2) GPU Pass 1 (DEPTH_EMA_NORM_FRAGMENT_SRC): R32F EMA + R16F normalized depth
    for (int y = 0; y < h; y++) {
        const float* rawRow = modelOutput + (size_t)(h - 1 - y) * w;
        float* emaRow = st->emaR32f + (size_t)y * w;
        float* normRow = st->normR16f + (size_t)y * w;
        for (int x = 0; x < w; x++) {
            float rawVal = rawRow[x];
            int rawFinite = isfinite(rawVal);
            float emaVal;
            if (seed) {
                emaVal = rawVal;
            }
            else {
                float prevVal = emaRow[x];
                int prevFinite = isfinite(prevVal);
                if (rawFinite) {
                    emaVal = prevFinite ? (prevVal + alpha * (rawVal - prevVal)) : rawVal;
                }
                else {
                    emaVal = prevVal;
                }
            }
            emaRow[x] = emaVal;
            float readVal = isfinite(emaVal) ? emaVal : lo;
            float n = (readVal - rangeLo) * rangeScale;
            if (n < 0.0f) n = 0.0f;
            if (n > 1.0f) n = 1.0f;
            normRow[x] = depthQuantizeFp16(n);
        }
    }
    st->emaValid = (tauSec > 0.0f) ? 1 : 0;

    // 3) GPU Passes 2-7 (DEPTH_BLUR_FRAGMENT_SRC): 3x separable paired-bilinear box blur
    if (remapping) {
        gpuBlurPassRef(st->normR16f, st->blurA, w, h, rx, 1);
        gpuBlurPassRef(st->blurA, st->blurB, w, h, ry, 0);
        gpuBlurPassRef(st->blurB, st->blurA, w, h, rx, 1);
        gpuBlurPassRef(st->blurA, st->blurB, w, h, ry, 0);
        gpuBlurPassRef(st->blurB, st->blurA, w, h, rx, 1);
        gpuBlurPassRef(st->blurA, st->blurB, w, h, ry, 0);
    }

    // 4) GPU Final Pass (DEPTH_REMAP_PACK_FRAGMENT_SRC): remap + pack into RGBA8
    for (int y = 0; y < h; y++) {
        const float* normRow = st->normR16f + (size_t)y * w;
        const float* lowRow = st->blurB + (size_t)y * w;
        const unsigned char* gRow = guideRgbaBottomUp + (size_t)y * w * 4;
        unsigned char* dst = outRgbaBottomUp + (size_t)y * w * 4;
        for (int x = 0; x < w; x++) {
            float n = normRow[x];
            float v = remapping ? (conv + kg * (lowRow[x] - conv) + kl * (n - lowRow[x])) : n;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            dst[x * 4 + 0] = gRow[x * 4 + 0];
            dst[x * 4 + 1] = gRow[x * 4 + 1];
            dst[x * 4 + 2] = gRow[x * 4 + 2];
            dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
        }
    }
}
