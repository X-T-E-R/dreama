#include <math.h>
#include <stdlib.h>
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

void depthBoxBlur(const float* src, float* dst, float* scratch, float* colSums,
                  int w, int h, int rx, int ry) {
    if (src == NULL || dst == NULL || scratch == NULL || colSums == NULL || w <= 0 || h <= 0) {
        return;
    }
    boxBlurH(src, scratch, w, h, rx);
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
    float tauNarrow = tauSec * DEPTH_RANGE_TAU_NARROW_MULT;
    // Asymmetric range EMA: widening (lo falling or hi rising) uses tauSec
    // (default 800 ms); narrowing uses 1.875x (default 1500 ms) so a transient
    // near object entering does not pump the background depth.
    float aLo = depthTauAlpha(dtSec, lo < r->lo ? tauSec : tauNarrow);
    float aHi = depthTauAlpha(dtSec, hi > r->hi ? tauSec : tauNarrow);
    r->lo += aLo * (lo - r->lo);
    r->hi += aHi * (hi - r->hi);
}

void depthConeH(const float* src, float* dst, int w, int h, int radius, float slope) {
    if (src == NULL || dst == NULL || w <= 0 || h <= 0) {
        return;
    }
    if (radius <= 0 || !(slope > 0.0f)) {
        if (dst != src) {
            memcpy(dst, src, (size_t)w * (size_t)h * sizeof(float));
        }
        return;
    }
    for (int y = 0; y < h; y++) {
        const float* s = src + (size_t)y * (size_t)w;
        float* d = dst + (size_t)y * (size_t)w;
        for (int x = 0; x < w; x++) {
            float best = s[x];
            for (int t = 1; t <= radius; t++) {
                float pen = slope * (float)t;
                int xl = x - t;
                if (xl < 0) xl = 0;
                int xr = x + t;
                if (xr >= w) xr = w - 1;
                float vl = s[xl] - pen;
                float vr = s[xr] - pen;
                if (vl > best) best = vl;
                if (vr > best) best = vr;
            }
            if (best < 0.0f) best = 0.0f;
            if (best > 1.0f) best = 1.0f;
            d[x] = best;
        }
    }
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

#define BAR_SCAN_MAX 256

static int barSymmetryTol(int dim) {
    if (dim <= 96) {
        return 1;
    }
    int t = dim / 128;
    if (t < 1) t = 1;
    if (t > 2) t = 2;
    return t;
}

static int barMaxThickness(int dim) {
    int m = (int)floorf((float)dim * DEPTH_BAR_MAX_FRAC);
    if (m < 0) m = 0;
    if (m >= dim / 2) m = (dim / 2) - 1;
    return m < 0 ? 0 : m;
}

static void evalRowStats(const unsigned char* rgba, int w, int y,
                         float* outMax, float* outMean, float* outVar,
                         float* outDarkFrac, float* outHoldDarkFrac) {
    const unsigned char* row = rgba + (size_t)y * (size_t)w * 4u;
    const float inv255 = 1.0f / 255.0f;
    // Pixel counts as enter-black if max(r,g,b)/255 < DEPTH_BAR_ENTER_MAX (0.03 -> byte <= 7),
    // and hold-black if max(r,g,b)/255 < DEPTH_BAR_HOLD_MAX (0.045 -> byte <= 11).
    const int darkByteLimit = (int)floorf(DEPTH_BAR_ENTER_MAX * 255.0f);
    const int holdDarkByteLimit = (int)floorf(DEPTH_BAR_HOLD_MAX * 255.0f);
    int maxByte = 0;
    int darkCount = 0;
    int holdDarkCount = 0;
    double sum = 0.0;
    double sumSq = 0.0;
    for (int x = 0; x < w; x++) {
        const unsigned char* p = row + (size_t)x * 4u;
        int m = p[0] > p[1] ? p[0] : p[1];
        if (p[2] > m) m = p[2];
        if (m > maxByte) maxByte = m;
        if (m <= darkByteLimit) darkCount++;
        if (m <= holdDarkByteLimit) holdDarkCount++;
        double v = (double)m * (double)inv255;
        sum += v;
        sumSq += v * v;
    }
    double mean = w > 0 ? sum / (double)w : 0.0;
    double var = w > 0 ? (sumSq / (double)w - mean * mean) : 0.0;
    if (var < 0.0) var = 0.0;
    *outMax = (float)maxByte * inv255;
    *outMean = (float)mean;
    *outVar = (float)var;
    *outDarkFrac = w > 0 ? (float)darkCount / (float)w : 0.0f;
    *outHoldDarkFrac = w > 0 ? (float)holdDarkCount / (float)w : 0.0f;
}

static void evalColStats(const unsigned char* rgba, int w, int y0, int y1, int x,
                         float* outMax, float* outMean, float* outVar,
                         float* outDarkFrac, float* outHoldDarkFrac) {
    const float inv255 = 1.0f / 255.0f;
    const int darkByteLimit = (int)floorf(DEPTH_BAR_ENTER_MAX * 255.0f);
    const int holdDarkByteLimit = (int)floorf(DEPTH_BAR_HOLD_MAX * 255.0f);
    int maxByte = 0;
    int darkCount = 0;
    int holdDarkCount = 0;
    double sum = 0.0;
    double sumSq = 0.0;
    int count = y1 - y0;
    for (int y = y0; y < y1; y++) {
        const unsigned char* p = rgba + ((size_t)y * (size_t)w + (size_t)x) * 4u;
        int m = p[0] > p[1] ? p[0] : p[1];
        if (p[2] > m) m = p[2];
        if (m > maxByte) maxByte = m;
        if (m <= darkByteLimit) darkCount++;
        if (m <= holdDarkByteLimit) holdDarkCount++;
        double v = (double)m * (double)inv255;
        sum += v;
        sumSq += v * v;
    }
    double mean = count > 0 ? sum / (double)count : 0.0;
    double var = count > 0 ? (sumSq / (double)count - mean * mean) : 0.0;
    if (var < 0.0) var = 0.0;
    *outMax = (float)maxByte * inv255;
    *outMean = (float)mean;
    *outVar = (float)var;
    *outDarkFrac = count > 0 ? (float)darkCount / (float)count : 0.0f;
    *outHoldDarkFrac = count > 0 ? (float)holdDarkCount / (float)count : 0.0f;
}

// Measures candidate bar thickness from the picture edge outward, tolerating
// isolated bright overlays inside a bar (hard-subbed subtitles, corner logos,
// timecodes) provided clean black lines separate them from the picture boundary
// and the bar region remains predominantly near-black.
static int measureEnterBarEdge(int maxK, int strip,
                               const float* meanCh, const float* darkFrac,
                               const unsigned char* isEnter) {
    if (maxK <= 0 || strip <= 0) {
        return 0;
    }
    // Never look past the first full-picture line (low black margin + bright mean),
    // so an internal black stripe inside the active scene cannot be mistaken for a bar.
    int stopLimit = maxK;
    for (int k = 0; k < maxK; k++) {
        if (darkFrac[k] < DEPTH_BAR_ROW_DARK_MIN && meanCh[k] >= DEPTH_BAR_BOUNDARY_STEP) {
            stopLimit = k;
            break;
        }
    }
    if (stopLimit <= 0) {
        return 0;
    }

    int sepMin = maxK >= 40 ? 2 : 1;
    // Walk from the picture edge (stopLimit) outward to find the picture boundary b.
    for (int b = stopLimit; b >= 1; b--) {
        if (!isEnter[b - 1]) {
            continue;
        }
        if (b < stopLimit && isEnter[b]) {
            continue;
        }
        // Require a sharp luma step across the boundary from bar into picture.
        double picSum = 0.0;
        for (int s = 0; s < strip; s++) {
            picSum += (double)meanCh[b + s];
        }
        float picMean = (float)(picSum / (double)strip);
        if ((picMean - meanCh[b - 1]) < DEPTH_BAR_BOUNDARY_STEP) {
            continue;
        }
        // Measure the contiguous clean-black band touching the picture boundary b.
        int contigBlack = 0;
        for (int k = b - 1; k >= 0; k--) {
            if (isEnter[k]) {
                contigBlack++;
            }
            else {
                break;
            }
        }
        if (contigBlack == b) {
            return b;
        }
        // Isolated bright content (subtitle, logo, timecode) exists deeper inside
        // the bar [0..b-contigBlack-1]: require clean black separation from the
        // picture edge, predominantly black bar region, and non-full-picture outer edge.
        if (contigBlack < sepMin || darkFrac[0] < 0.50f) {
            continue;
        }
        double darkSum = 0.0;
        for (int k = 0; k < b; k++) {
            darkSum += (double)darkFrac[k];
        }
        if ((float)(darkSum / (double)b) >= DEPTH_BAR_REGION_DARK_MIN) {
            return b;
        }
    }
    return 0;
}

// Measures hold-bar extent for fast shrink from the currently adopted picture
// edge outward: shrink triggers ONLY when rows/columns immediately adjacent to
// the adopted picture edge stop being hold-black (real aspect change). Bright
// content inside the bar separated from the picture edge by black rows is ignored.
static int measureHoldBarEdge(int appliedEdge, int maxK, const unsigned char* isHold) {
    if (appliedEdge > 0) {
        int a = appliedEdge <= maxK ? appliedEdge : maxK;
        if (a <= 0) {
            return 0;
        }
        if (isHold[a - 1]) {
            // Row/column immediately adjacent to the active picture edge is still
            // black -> no aspect-ratio opening, ignore any subtitle/logo deeper inside.
            return a;
        }
        // Picture content crossed the adopted boundary: walk outward while contiguous
        // non-black content continues to find the new true bar thickness.
        int k = a - 1;
        while (k >= 0 && !isHold[k]) {
            k--;
        }
        return k + 1;
    }
    // No adopted bar on this edge yet: standard inward hold count for diagnostics.
    int count = 0;
    for (int k = 0; k < maxK; k++) {
        if (isHold[k]) {
            count++;
        }
        else {
            break;
        }
    }
    return count;
}

static float regionMeanLuma(const unsigned char* rgba, int w, int h,
                            int x0, int x1, int y0, int y1) {
    if (x0 < 0) x0 = 0;
    if (x1 > w) x1 = w;
    if (y0 < 0) y0 = 0;
    if (y1 > h) y1 = h;
    int rw = x1 - x0;
    int rh = y1 - y0;
    if (rw <= 0 || rh <= 0) {
        return 0.0f;
    }
    int sx = rw > 128 ? (rw / 128) : 1;
    int sy = rh > 72 ? (rh / 72) : 1;
    double sum = 0.0;
    int count = 0;
    const float inv255 = 1.0f / 255.0f;
    for (int y = y0 + sy / 2; y < y1; y += sy) {
        const unsigned char* row = rgba + (size_t)y * (size_t)w * 4u;
        for (int x = x0 + sx / 2; x < x1; x += sx) {
            const unsigned char* p = row + (size_t)x * 4u;
            int m = p[0] > p[1] ? p[0] : p[1];
            if (p[2] > m) m = p[2];
            sum += (double)m * (double)inv255;
            count++;
        }
    }
    return count > 0 ? (float)(sum / (double)count) : 0.0f;
}

// Evaluates whether an adopted symmetric bar pair (edgeA, edgeB) still qualifies
// as a bar strictly inside the adopted bar region [0..applied-1], completely
// independent of the boundary contrast into the active picture.
// Releases the axis (sets barAreaBars < applied) ONLY when:
//   (1) an adopted edge's outermost line is not hold-black (holdDarkFrac[0] < 0.50), OR
//   (2) ALL adopted edges on the axis drop below 0.60 hold-dark fraction (requiring
//       both bars of a symmetric pair prevents an opaque 80%-wide bottom subtitle box
//       or corner logo in one bar from releasing while the opposite bar stays black), OR
//   (3) an adopted edge is no longer strict-black (enterDarkFrac[0] < 0.50 &&
//       enterDarkMean < 0.60) AND contains >= 2% bright pixels > DEPTH_BAR_HOLD_MAX
//       (holdDarkMean < 0.98), separating dark-margin full-frame scenes with bright
//       objects from a uniform drifted 9/255 bar (whose holdDarkMean == 1.00).
static void evalAdoptedBarAxis(int appA, int enterA, int maxA,
                               const float* enterDarkA, const float* holdDarkA,
                               int appB, int enterB, int maxB,
                               const float* enterDarkB, const float* holdDarkB,
                               int* outBarAreaA, int* outBarAreaB) {
    *outBarAreaA = appA;
    *outBarAreaB = appB;
    int hasA = appA > 0;
    int hasB = appB > 0;
    if (!hasA && !hasB) {
        return;
    }
    int outerBroken = 0;
    int elevatedBright = 0;
    int belowHoldA = 1;
    int belowHoldB = 1;
    if (hasA) {
        int a = appA <= maxA ? appA : maxA;
        double eSum = 0.0, hSum = 0.0;
        for (int k = 0; k < a; k++) {
            eSum += (double)enterDarkA[k];
            hSum += (double)holdDarkA[k];
        }
        float eMean = a > 0 ? (float)(eSum / (double)a) : 1.0f;
        float hMean = a > 0 ? (float)(hSum / (double)a) : 1.0f;
        if (a > 0 && holdDarkA[0] < 0.50f) {
            outerBroken = 1;
        }
        if (a > 0 && enterDarkA[0] < 0.50f && eMean < DEPTH_BAR_REGION_DARK_MIN
                && hMean < DEPTH_BAR_ELEVATED_HOLD_MAX) {
            elevatedBright = 1;
        }
        belowHoldA = (hMean < DEPTH_BAR_REGION_DARK_MIN) ? 1 : 0;
    }
    if (hasB) {
        int b = appB <= maxB ? appB : maxB;
        double eSum = 0.0, hSum = 0.0;
        for (int k = 0; k < b; k++) {
            eSum += (double)enterDarkB[k];
            hSum += (double)holdDarkB[k];
        }
        float eMean = b > 0 ? (float)(eSum / (double)b) : 1.0f;
        float hMean = b > 0 ? (float)(hSum / (double)b) : 1.0f;
        if (b > 0 && holdDarkB[0] < 0.50f) {
            outerBroken = 1;
        }
        if (b > 0 && enterDarkB[0] < 0.50f && eMean < DEPTH_BAR_REGION_DARK_MIN
                && hMean < DEPTH_BAR_ELEVATED_HOLD_MAX) {
            elevatedBright = 1;
        }
        belowHoldB = (hMean < DEPTH_BAR_REGION_DARK_MIN) ? 1 : 0;
    }
    int allAdoptedBelowHold = (!hasA || belowHoldA) && (!hasB || belowHoldB);
    if (outerBroken || allAdoptedBelowHold || elevatedBright) {
        if (hasA) *outBarAreaA = enterA < appA ? enterA : 0;
        if (hasB) *outBarAreaB = enterB < appB ? enterB : 0;
    }
}

void depthBarMeasureFine(const unsigned char* rgba, int w, int h,
                         const int applied[DEPTH_CROP_EDGES], DepthBarSample* out) {
    memset(out, 0, sizeof(*out));
    if (rgba == NULL || w < 8 || h < 8) {
        return;
    }
    out->gridW = w;
    out->gridH = h;

    int app[DEPTH_CROP_EDGES] = { 0, 0, 0, 0 };
    if (applied != NULL) {
        memcpy(app, applied, sizeof(app));
    }

    int stripY = h >= 128 ? (h / 128) : 1;
    int stripX = w >= 128 ? (w / 128) : 1;
    int maxY = barMaxThickness(h);
    int maxX = barMaxThickness(w);
    if (maxY + stripY > BAR_SCAN_MAX) maxY = BAR_SCAN_MAX - stripY;
    if (maxX + stripX > BAR_SCAN_MAX) maxX = BAR_SCAN_MAX - stripX;
    if (maxY < 0) maxY = 0;
    if (maxX < 0) maxX = 0;

    float meanCh[BAR_SCAN_MAX];
    float enterDarkA[BAR_SCAN_MAX];
    float holdDarkA[BAR_SCAN_MAX];
    float enterDarkB[BAR_SCAN_MAX];
    float holdDarkB[BAR_SCAN_MAX];
    unsigned char isEnter[BAR_SCAN_MAX];
    unsigned char isHold[BAR_SCAN_MAX];

    // 1) Bottom edge (y = 0 .. maxY + stripY - 1)
    for (int k = 0; k < maxY + stripY; k++) {
        float mx, mn, vr, df, hdf;
        evalRowStats(rgba, w, k, &mx, &mn, &vr, &df, &hdf);
        meanCh[k] = mn;
        enterDarkA[k] = df;
        holdDarkA[k] = hdf;
        isEnter[k] = (mx < DEPTH_BAR_ENTER_MAX && vr < DEPTH_BAR_ENTER_VAR) ? 1 : 0;
        isHold[k] = (mx < DEPTH_BAR_HOLD_MAX && vr < DEPTH_BAR_HOLD_VAR) ? 1 : 0;
    }
    int botEnter = measureEnterBarEdge(maxY, stripY, meanCh, enterDarkA, isEnter);
    int botHold = measureHoldBarEdge(app[DEPTH_CROP_EDGE_BOTTOM], maxY, isHold);

    // 2) Top edge (y = h - 1 - k)
    for (int k = 0; k < maxY + stripY; k++) {
        float mx, mn, vr, df, hdf;
        evalRowStats(rgba, w, h - 1 - k, &mx, &mn, &vr, &df, &hdf);
        meanCh[k] = mn;
        enterDarkB[k] = df;
        holdDarkB[k] = hdf;
        isEnter[k] = (mx < DEPTH_BAR_ENTER_MAX && vr < DEPTH_BAR_ENTER_VAR) ? 1 : 0;
        isHold[k] = (mx < DEPTH_BAR_HOLD_MAX && vr < DEPTH_BAR_HOLD_VAR) ? 1 : 0;
    }
    int topEnter = measureEnterBarEdge(maxY, stripY, meanCh, enterDarkB, isEnter);
    int topHold = measureHoldBarEdge(app[DEPTH_CROP_EDGE_TOP], maxY, isHold);

    // Symmetry gate for letterbox adoption (both bars already tolerate internal
    // subtitles/logos/timecode so hard-subbed 2.39:1 remains symmetric).
    int symY = barSymmetryTol(h);
    if (!(botEnter > 0 && topEnter > 0 && abs(topEnter - botEnter) <= symY)) {
        botEnter = 0;
        topEnter = 0;
    }
    int botArea = app[DEPTH_CROP_EDGE_BOTTOM];
    int topArea = app[DEPTH_CROP_EDGE_TOP];
    evalAdoptedBarAxis(app[DEPTH_CROP_EDGE_BOTTOM], botEnter, maxY, enterDarkA, holdDarkA,
                       app[DEPTH_CROP_EDGE_TOP], topEnter, maxY, enterDarkB, holdDarkB,
                       &botArea, &topArea);

    // Active vertical slice for pillarbox scan so letterbox bars don't dilute column stats.
    int colY0 = botEnter > app[DEPTH_CROP_EDGE_BOTTOM] ? botEnter : app[DEPTH_CROP_EDGE_BOTTOM];
    int colTop = topEnter > app[DEPTH_CROP_EDGE_TOP] ? topEnter : app[DEPTH_CROP_EDGE_TOP];
    int colY1 = h - colTop;
    if (colY1 <= colY0 + 4) {
        colY0 = 0;
        colY1 = h;
    }

    // 3) Left edge (x = 0 .. maxX + stripX - 1)
    for (int k = 0; k < maxX + stripX; k++) {
        float mx, mn, vr, df, hdf;
        evalColStats(rgba, w, colY0, colY1, k, &mx, &mn, &vr, &df, &hdf);
        meanCh[k] = mn;
        enterDarkA[k] = df;
        holdDarkA[k] = hdf;
        isEnter[k] = (mx < DEPTH_BAR_ENTER_MAX && vr < DEPTH_BAR_ENTER_VAR) ? 1 : 0;
        isHold[k] = (mx < DEPTH_BAR_HOLD_MAX && vr < DEPTH_BAR_HOLD_VAR) ? 1 : 0;
    }
    int leftEnter = measureEnterBarEdge(maxX, stripX, meanCh, enterDarkA, isEnter);
    int leftHold = measureHoldBarEdge(app[DEPTH_CROP_EDGE_LEFT], maxX, isHold);

    // 4) Right edge (x = w - 1 - k)
    for (int k = 0; k < maxX + stripX; k++) {
        float mx, mn, vr, df, hdf;
        evalColStats(rgba, w, colY0, colY1, w - 1 - k, &mx, &mn, &vr, &df, &hdf);
        meanCh[k] = mn;
        enterDarkB[k] = df;
        holdDarkB[k] = hdf;
        isEnter[k] = (mx < DEPTH_BAR_ENTER_MAX && vr < DEPTH_BAR_ENTER_VAR) ? 1 : 0;
        isHold[k] = (mx < DEPTH_BAR_HOLD_MAX && vr < DEPTH_BAR_HOLD_VAR) ? 1 : 0;
    }
    int rightEnter = measureEnterBarEdge(maxX, stripX, meanCh, enterDarkB, isEnter);
    int rightHold = measureHoldBarEdge(app[DEPTH_CROP_EDGE_RIGHT], maxX, isHold);

    int symX = barSymmetryTol(w);
    if (!(leftEnter > 0 && rightEnter > 0 && abs(leftEnter - rightEnter) <= symX)) {
        leftEnter = 0;
        rightEnter = 0;
    }
    int leftArea = app[DEPTH_CROP_EDGE_LEFT];
    int rightArea = app[DEPTH_CROP_EDGE_RIGHT];
    evalAdoptedBarAxis(app[DEPTH_CROP_EDGE_LEFT], leftEnter, maxX, enterDarkA, holdDarkA,
                       app[DEPTH_CROP_EDGE_RIGHT], rightEnter, maxX, enterDarkB, holdDarkB,
                       &leftArea, &rightArea);

    out->enterBars[DEPTH_CROP_EDGE_LEFT] = leftEnter;
    out->enterBars[DEPTH_CROP_EDGE_RIGHT] = rightEnter;
    out->enterBars[DEPTH_CROP_EDGE_BOTTOM] = botEnter;
    out->enterBars[DEPTH_CROP_EDGE_TOP] = topEnter;

    out->holdBars[DEPTH_CROP_EDGE_LEFT] = leftHold;
    out->holdBars[DEPTH_CROP_EDGE_RIGHT] = rightHold;
    out->holdBars[DEPTH_CROP_EDGE_BOTTOM] = botHold;
    out->holdBars[DEPTH_CROP_EDGE_TOP] = topHold;

    out->barAreaBars[DEPTH_CROP_EDGE_LEFT] = leftArea;
    out->barAreaBars[DEPTH_CROP_EDGE_RIGHT] = rightArea;
    out->barAreaBars[DEPTH_CROP_EDGE_BOTTOM] = botArea;
    out->barAreaBars[DEPTH_CROP_EDGE_TOP] = topArea;

    // 5) Darkness gate evaluated over the CANDIDATE ACTIVE PICTURE area (excluding
    //    candidate bars so wide 2.39:1 bars do not drag a dark film below 0.08).
    int picX0 = leftEnter;
    int picX1 = w - rightEnter;
    int picY0 = botEnter;
    int picY1 = h - topEnter;
    if (picX1 <= picX0 || picY1 <= picY0) {
        picX0 = 0; picX1 = w;
        picY0 = 0; picY1 = h;
    }
    out->frameMeanLuma = regionMeanLuma(rgba, w, h, picX0, picX1, picY0, picY1);
    out->nonDark = out->frameMeanLuma >= DEPTH_BAR_FRAME_LUMA_MIN ? 1 : 0;
}

DepthCropRect depthCropRectFromBarsWH(const int bars[DEPTH_CROP_EDGES], int gridW, int gridH) {
    if (bars == NULL || gridW <= 0 || gridH <= 0) {
        return depthCropFull();
    }
    int maxX = barMaxThickness(gridW);
    int maxY = barMaxThickness(gridH);
    int left = bars[DEPTH_CROP_EDGE_LEFT];
    int right = bars[DEPTH_CROP_EDGE_RIGHT];
    int bottom = bars[DEPTH_CROP_EDGE_BOTTOM];
    int top = bars[DEPTH_CROP_EDGE_TOP];
    if (left < 0) left = 0;
    if (right < 0) right = 0;
    if (bottom < 0) bottom = 0;
    if (top < 0) top = 0;
    if (left > maxX) left = maxX;
    if (right > maxX) right = maxX;
    if (bottom > maxY) bottom = maxY;
    if (top > maxY) top = maxY;
    if (left + right >= gridW || bottom + top >= gridH) {
        return depthCropFull();
    }
    DepthCropRect r;
    r.x0 = (float)left / (float)gridW;
    r.y0 = (float)bottom / (float)gridH;
    r.w = (float)(gridW - left - right) / (float)gridW;
    r.h = (float)(gridH - bottom - top) / (float)gridH;
    return r;
}

void depthCropInit(DepthCropState* s) {
    memset(s, 0, sizeof(*s));
    s->rect = depthCropFull();
    s->targetRect = depthCropFull();
    s->fadeStartRect = depthCropFull();
}

void depthCropReset(DepthCropState* s) {
    depthCropInit(s);
}

void depthCropTickFade(DepthCropState* s, int64_t nowNs) {
    if (s == NULL || !s->fading) {
        return;
    }
    int64_t elapsed = nowNs - s->fadeStartNs;
    if (elapsed <= 0) {
        s->rect = s->fadeStartRect;
        return;
    }
    if (elapsed >= DEPTH_CROP_FADE_NS) {
        s->rect = s->targetRect;
        s->fading = 0;
        return;
    }
    float t = (float)elapsed / (float)DEPTH_CROP_FADE_NS;
    s->rect.x0 = s->fadeStartRect.x0 + t * (s->targetRect.x0 - s->fadeStartRect.x0);
    s->rect.y0 = s->fadeStartRect.y0 + t * (s->targetRect.y0 - s->fadeStartRect.y0);
    s->rect.w = s->fadeStartRect.w + t * (s->targetRect.w - s->fadeStartRect.w);
    s->rect.h = s->fadeStartRect.h + t * (s->targetRect.h - s->fadeStartRect.h);
}

int depthCropStepFine(DepthCropState* s, const DepthBarSample* sample, int64_t nowNs) {
    if (s == NULL || sample == NULL || sample->gridW <= 0 || sample->gridH <= 0) {
        return 0;
    }
    depthCropTickFade(s, nowNs);

    if (s->gridW != sample->gridW || s->gridH != sample->gridH) {
        if (s->gridW > 0 && s->gridH > 0) {
            s->applied[DEPTH_CROP_EDGE_LEFT] =
                    (s->applied[DEPTH_CROP_EDGE_LEFT] * sample->gridW) / s->gridW;
            s->applied[DEPTH_CROP_EDGE_RIGHT] =
                    (s->applied[DEPTH_CROP_EDGE_RIGHT] * sample->gridW) / s->gridW;
            s->applied[DEPTH_CROP_EDGE_BOTTOM] =
                    (s->applied[DEPTH_CROP_EDGE_BOTTOM] * sample->gridH) / s->gridH;
            s->applied[DEPTH_CROP_EDGE_TOP] =
                    (s->applied[DEPTH_CROP_EDGE_TOP] * sample->gridH) / s->gridH;
        }
        s->gridW = sample->gridW;
        s->gridH = sample->gridH;
        s->growActive = 0;
        s->growSamples = 0;
        s->growFailSamples = 0;
        s->growConsecFails = 0;
        s->shrinkStreak = 0;
        s->releaseActive = 0;
        s->releaseSamples = 0;
    }

    // 1) Fast shrink check: shrink ONLY when rows/columns immediately adjacent
    //    to the adopted picture edge stop being hold-black (real aspect change).
    int wantsShrink = 0;
    for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
        if (s->applied[e] > 0 && sample->holdBars[e] < s->applied[e]) {
            wantsShrink = 1;
            break;
        }
    }
    if (wantsShrink) {
        s->growActive = 0;
        s->growSamples = 0;
        s->growFailSamples = 0;
        s->growConsecFails = 0;
        s->releaseActive = 0;
        s->releaseSamples = 0;
        if (s->shrinkStreak == 0) {
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                s->shrinkMin[e] = sample->holdBars[e] < s->applied[e]
                        ? sample->holdBars[e] : s->applied[e];
            }
        }
        else {
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                int v = sample->holdBars[e] < s->applied[e]
                        ? sample->holdBars[e] : s->applied[e];
                if (v < s->shrinkMin[e]) {
                    s->shrinkMin[e] = v;
                }
            }
        }
        s->shrinkStreak++;
        if (s->shrinkStreak >= DEPTH_CROP_SHRINK_SAMPLES) {
            s->shrinkStreak = 0;
            int next[DEPTH_CROP_EDGES];
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                next[e] = s->shrinkMin[e];
            }
            // Keep opposite edges symmetric when shrinking (if content appeared
            // in one bar, shrink the opposite bar to match so no asymmetric bar remains).
            int symY = barSymmetryTol(sample->gridH);
            int symX = barSymmetryTol(sample->gridW);
            if (abs(next[DEPTH_CROP_EDGE_TOP] - next[DEPTH_CROP_EDGE_BOTTOM]) > symY) {
                int m = next[DEPTH_CROP_EDGE_TOP] < next[DEPTH_CROP_EDGE_BOTTOM]
                        ? next[DEPTH_CROP_EDGE_TOP] : next[DEPTH_CROP_EDGE_BOTTOM];
                next[DEPTH_CROP_EDGE_TOP] = m;
                next[DEPTH_CROP_EDGE_BOTTOM] = m;
            }
            if (abs(next[DEPTH_CROP_EDGE_LEFT] - next[DEPTH_CROP_EDGE_RIGHT]) > symX) {
                int m = next[DEPTH_CROP_EDGE_LEFT] < next[DEPTH_CROP_EDGE_RIGHT]
                        ? next[DEPTH_CROP_EDGE_LEFT] : next[DEPTH_CROP_EDGE_RIGHT];
                next[DEPTH_CROP_EDGE_LEFT] = m;
                next[DEPTH_CROP_EDGE_RIGHT] = m;
            }
            int changed = 0;
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                if (next[e] != s->applied[e]) changed = 1;
                s->applied[e] = next[e];
            }
            if (changed) {
                s->targetRect = depthCropRectFromBarsWH(s->applied, s->gridW, s->gridH);
                // Reveal newly active picture immediately (EMA remaps cleanly in upload).
                s->rect = s->targetRect;
                s->fadeStartRect = s->targetRect;
                s->fading = 0;
                return 1;
            }
        }
        return 0;
    }
    s->shrinkStreak = 0;

    // 1.5) Slow release: based strictly on the adopted bar region itself
    //      (sample->barAreaBars, independent of boundary contrast into dark skies).
    //      If the adopted bar area stops qualifying as a bar on non-dark samples for
    //      an entire >= 1.0 s window, cross-fade down to that window's minimum.
    int anySmaller = 0;
    if (sample->nonDark) {
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            if (s->applied[e] > 0 && sample->barAreaBars[e] < s->applied[e]) {
                anySmaller = 1;
                break;
            }
        }
    }
    if (!anySmaller) {
        s->releaseActive = 0;
        s->releaseSamples = 0;
    }
    else if (!s->releaseActive) {
        s->releaseActive = 1;
        s->releaseStartNs = nowNs;
        s->releaseSamples = 1;
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            s->releaseMin[e] = sample->barAreaBars[e] < s->applied[e]
                    ? sample->barAreaBars[e] : s->applied[e];
        }
    }
    else {
        s->releaseSamples++;
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            int v = sample->barAreaBars[e] < s->applied[e]
                    ? sample->barAreaBars[e] : s->applied[e];
            if (v < s->releaseMin[e]) {
                s->releaseMin[e] = v;
            }
        }
        if (nowNs - s->releaseStartNs >= DEPTH_CROP_CONFIRM_NS && s->releaseSamples >= 2) {
            int symY = barSymmetryTol(sample->gridH);
            int symX = barSymmetryTol(sample->gridW);
            int next[DEPTH_CROP_EDGES];
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                next[e] = s->releaseMin[e] < s->applied[e] ? s->releaseMin[e] : s->applied[e];
            }
            if (abs(next[DEPTH_CROP_EDGE_TOP] - next[DEPTH_CROP_EDGE_BOTTOM]) > symY) {
                int m = next[DEPTH_CROP_EDGE_TOP] < next[DEPTH_CROP_EDGE_BOTTOM]
                        ? next[DEPTH_CROP_EDGE_TOP] : next[DEPTH_CROP_EDGE_BOTTOM];
                next[DEPTH_CROP_EDGE_TOP] = m;
                next[DEPTH_CROP_EDGE_BOTTOM] = m;
            }
            if (abs(next[DEPTH_CROP_EDGE_LEFT] - next[DEPTH_CROP_EDGE_RIGHT]) > symX) {
                int m = next[DEPTH_CROP_EDGE_LEFT] < next[DEPTH_CROP_EDGE_RIGHT]
                        ? next[DEPTH_CROP_EDGE_LEFT] : next[DEPTH_CROP_EDGE_RIGHT];
                next[DEPTH_CROP_EDGE_LEFT] = m;
                next[DEPTH_CROP_EDGE_RIGHT] = m;
            }
            s->releaseActive = 0;
            s->releaseSamples = 0;
            s->growActive = 0;
            s->growSamples = 0;
            s->growFailSamples = 0;
            s->growConsecFails = 0;
            int changed = 0;
            for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                if (next[e] != s->applied[e]) changed = 1;
                s->applied[e] = next[e];
            }
            if (changed) {
                s->fadeStartRect = s->rect;
                s->targetRect = depthCropRectFromBarsWH(s->applied, s->gridW, s->gridH);
                s->fadeStartNs = nowNs;
                s->fading = 1;
                return 1;
            }
        }
    }

    // 2) Slow windowed adoption / growth: track the minimum strict enterBars
    //    observed across >= 1.0 s of non-dark frames. Isolated failed samples
    //    (e.g. a single dark cut or transient) do NOT restart the whole 1.0 s
    //    window: up to 20% failed samples are tolerated across the window, while
    //    >= 3 consecutive failures or > 20% failures at confirmation abort it.
    int anyLarger = 0;
    if (sample->nonDark) {
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            if (sample->enterBars[e] > s->applied[e]) {
                anyLarger = 1;
                break;
            }
        }
    }

    if (!s->growActive) {
        if (!anyLarger) {
            return 0;
        }
        s->growActive = 1;
        s->growStartNs = nowNs;
        s->growSamples = 1;
        s->growFailSamples = 0;
        s->growConsecFails = 0;
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            s->growMin[e] = sample->enterBars[e];
        }
        return 0;
    }

    // Check whether this sample sustains a candidate bar larger than applied.
    int samplePassed = 0;
    int candMin[DEPTH_CROP_EDGES];
    if (anyLarger) {
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            candMin[e] = sample->enterBars[e] < s->growMin[e]
                    ? sample->enterBars[e] : s->growMin[e];
            if (candMin[e] > s->applied[e]) {
                samplePassed = 1;
            }
        }
    }

    if (!samplePassed) {
        s->growFailSamples++;
        s->growConsecFails++;
        int total = s->growSamples + s->growFailSamples;
        if (s->growConsecFails >= DEPTH_CROP_CONSEC_FAIL_ABORT
                || (s->growFailSamples > 2 && s->growFailSamples * 100 > total * DEPTH_CROP_FAIL_MAX_PCT)
                || (nowNs - s->growStartNs >= DEPTH_CROP_CONFIRM_NS
                    && s->growFailSamples * 100 > total * DEPTH_CROP_FAIL_MAX_PCT)) {
            s->growActive = 0;
            s->growSamples = 0;
            s->growFailSamples = 0;
            s->growConsecFails = 0;
        }
        return 0;
    }

    s->growSamples++;
    s->growConsecFails = 0;
    for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
        s->growMin[e] = candMin[e];
    }

    int total = s->growSamples + s->growFailSamples;
    if (nowNs - s->growStartNs >= DEPTH_CROP_CONFIRM_NS && s->growSamples >= 2) {
        if (s->growFailSamples * 100 > total * DEPTH_CROP_FAIL_MAX_PCT) {
            // Allow 1-2 extra samples past 1.0 s when fail count is small (e.g. 2/9 -> 2/10 = 20%);
            // otherwise the window failed the 20% gate -> re-seed from this passing sample.
            if (s->growFailSamples > 2 || nowNs - s->growStartNs >= DEPTH_CROP_CONFIRM_NS + 250000000LL) {
                s->growStartNs = nowNs;
                s->growSamples = 1;
                s->growFailSamples = 0;
                s->growConsecFails = 0;
                for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
                    s->growMin[e] = sample->enterBars[e];
                }
            }
            return 0;
        }
        int symY = barSymmetryTol(sample->gridH);
        int symX = barSymmetryTol(sample->gridW);
        int next[DEPTH_CROP_EDGES];
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            next[e] = s->growMin[e] > s->applied[e] ? s->growMin[e] : s->applied[e];
        }
        if (abs(next[DEPTH_CROP_EDGE_TOP] - next[DEPTH_CROP_EDGE_BOTTOM]) > symY) {
            int m = next[DEPTH_CROP_EDGE_TOP] < next[DEPTH_CROP_EDGE_BOTTOM]
                    ? next[DEPTH_CROP_EDGE_TOP] : next[DEPTH_CROP_EDGE_BOTTOM];
            next[DEPTH_CROP_EDGE_TOP] = m;
            next[DEPTH_CROP_EDGE_BOTTOM] = m;
        }
        if (abs(next[DEPTH_CROP_EDGE_LEFT] - next[DEPTH_CROP_EDGE_RIGHT]) > symX) {
            int m = next[DEPTH_CROP_EDGE_LEFT] < next[DEPTH_CROP_EDGE_RIGHT]
                    ? next[DEPTH_CROP_EDGE_LEFT] : next[DEPTH_CROP_EDGE_RIGHT];
            next[DEPTH_CROP_EDGE_LEFT] = m;
            next[DEPTH_CROP_EDGE_RIGHT] = m;
        }
        s->growActive = 0;
        s->growSamples = 0;
        s->growFailSamples = 0;
        s->growConsecFails = 0;
        int changed = 0;
        for (int e = 0; e < DEPTH_CROP_EDGES; e++) {
            if (next[e] != s->applied[e]) changed = 1;
            s->applied[e] = next[e];
        }
        if (changed) {
            s->fadeStartRect = s->rect;
            s->targetRect = depthCropRectFromBarsWH(s->applied, s->gridW, s->gridH);
            s->fadeStartNs = nowNs;
            s->fading = 1;
            return 1;
        }
    }
    return 0;
}

void depthTauRemap(float* emaBuf, float* scratch, int w, int h, int bottomUp,
                   DepthCropRect prevCrop, DepthCropRect curCrop) {
    if (emaBuf == NULL || scratch == NULL || w <= 0 || h <= 0
            || depthCropEqual(prevCrop, curCrop)) {
        return;
    }
    const float pw = prevCrop.w > 1e-6f ? prevCrop.w : 1.0f;
    const float ph = prevCrop.h > 1e-6f ? prevCrop.h : 1.0f;
    for (int y = 0; y < h; y++) {
        // vGl runs bottom-up [0..1] in plain quad space
        float curV = bottomUp ? (((float)y + 0.5f) / (float)h)
                              : (1.0f - ((float)y + 0.5f) / (float)h);
        float fullV = curCrop.y0 + curV * curCrop.h;
        float prevV = (fullV - prevCrop.y0) / ph;
        for (int x = 0; x < w; x++) {
            float curU = ((float)x + 0.5f) / (float)w;
            float fullU = curCrop.x0 + curU * curCrop.w;
            float prevU = (fullU - prevCrop.x0) / pw;
            if (prevU < 0.0f || prevU > 1.0f || prevV < 0.0f || prevV > 1.0f) {
                scratch[(size_t)y * w + x] = NAN;
                continue;
            }
            float fx = prevU * (float)w - 0.5f;
            float fy = (bottomUp ? prevV : (1.0f - prevV)) * (float)h - 0.5f;
            int x0 = (int)floorf(fx);
            int y0 = (int)floorf(fy);
            float tx = fx - (float)x0;
            float ty = fy - (float)y0;
            int x1 = x0 + 1;
            int y1 = y0 + 1;
            if (x0 < 0) x0 = 0;
            if (x0 >= w) x0 = w - 1;
            if (x1 < 0) x1 = 0;
            if (x1 >= w) x1 = w - 1;
            if (y0 < 0) y0 = 0;
            if (y0 >= h) y0 = h - 1;
            if (y1 < 0) y1 = 0;
            if (y1 >= h) y1 = h - 1;
            float s00 = emaBuf[(size_t)y0 * w + x0];
            float s10 = emaBuf[(size_t)y0 * w + x1];
            float s01 = emaBuf[(size_t)y1 * w + x0];
            float s11 = emaBuf[(size_t)y1 * w + x1];
            float wSum = 0.0f, vSum = 0.0f;
            float w00 = (1.0f - tx) * (1.0f - ty);
            float w10 = tx * (1.0f - ty);
            float w01 = (1.0f - tx) * ty;
            float w11 = tx * ty;
            if (isfinite(s00)) { vSum += w00 * s00; wSum += w00; }
            if (isfinite(s10)) { vSum += w10 * s10; wSum += w10; }
            if (isfinite(s01)) { vSum += w01 * s01; wSum += w01; }
            if (isfinite(s11)) { vSum += w11 * s11; wSum += w11; }
            scratch[(size_t)y * w + x] = wSum > 1e-6f ? (vSum / wSum) : NAN;
        }
    }
    memcpy(emaBuf, scratch, (size_t)w * (size_t)h * sizeof(float));
}

float overlayHistogram98PercentileRawTopDown(const float* rawTopDown, int w, int h,
                                             float vTopFrac, float vBotFrac,
                                             float fallbackLo, float rangeLo, float rangeScale,
                                             float gamma,
                                             float convergence, float separation,
                                             float screenFovDeg) {
    if (rawTopDown == NULL || w <= 0 || h <= 0 || separation <= 0.0f || screenFovDeg <= 1.0f) {
        return 0.0f;
    }
    float topF = vTopFrac < 0.0f ? 0.0f : (vTopFrac > 1.0f ? 1.0f : vTopFrac);
    float botF = vBotFrac < topF ? topF : (vBotFrac > 1.0f ? 1.0f : vBotFrac);
    if (botF <= topF + 1e-4f) {
        return 0.0f;
    }
    // Match overlayHistogram98Percentile's exact bottom-up row range [yMin, yMax)
    // mapped into top-down rawTopDown row index (h - 1 - yGl).
    int yMinGl = (int)floorf((1.0f - botF) * (float)h);
    int yMaxGl = (int)ceilf((1.0f - topF) * (float)h);
    if (yMinGl < 0) yMinGl = 0;
    if (yMaxGl > h) yMaxGl = h;
    if (yMinGl >= yMaxGl) {
        return 0.0f;
    }
    // Because n -> pow(n, gamma) is strictly increasing on [0, 1] for gamma > 0,
    // Q_98(pow(n, gamma)) == pow(Q_98(n), gamma). Binning linearly into 1024 bins
    // and applying depthApplyGamma once to d98 avoids ~70k per-pixel powf() calls
    // while giving 4x finer resolution than 256 bins.
    int bins[1024];
    memset(bins, 0, sizeof(bins));
    int total = 0;
    for (int yGl = yMinGl; yGl < yMaxGl; yGl++) {
        const float* row = rawTopDown + (size_t)(h - 1 - yGl) * (size_t)w;
        for (int x = 0; x < w; x++) {
            float v = (depthRead(row[x], fallbackLo) - rangeLo) * rangeScale;
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            int b = (int)(v * 1023.0f + 0.5f);
            if (b < 0) b = 0;
            if (b >= 1024) b = 1023;
            bins[b]++;
            total++;
        }
    }
    if (total <= 0) {
        return 0.0f;
    }
    int targetCount = (total * 98 + 99) / 100;
    int accum = 0;
    int p98Bin = 0;
    for (int b = 0; b < 1024; b++) {
        accum += bins[b];
        if (accum >= targetCount) {
            p98Bin = b;
            break;
        }
    }
    float d98 = depthApplyGamma((float)p98Bin / 1023.0f, gamma);
    float popOutNorm = d98 - convergence;
    if (popOutNorm <= 0.0f) {
        return 0.0f;
    }
    float phiDeg = 2.0f * separation * popOutNorm * screenFovDeg;
    if (phiDeg < 0.0f) phiDeg = 0.0f;
    if (phiDeg > 3.5f) phiDeg = 3.5f;
    return phiDeg;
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

void depthRgbaToLumaU8(const unsigned char* rgbaBottomUp, uint8_t* lumaBottomUp, int w, int h) {
    if (rgbaBottomUp == NULL || lumaBottomUp == NULL || w <= 0 || h <= 0) {
        return;
    }
    const int count = w * h;
    int i = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    const uint8x8_t wr = vdup_n_u8(77);
    const uint8x8_t wg = vdup_n_u8(150);
    const uint8x8_t wb = vdup_n_u8(29);
    for (; i + 8 <= count; i += 8) {
        uint8x8x4_t px = vld4_u8(rgbaBottomUp + (size_t)i * 4u);
        uint16x8_t acc = vmull_u8(px.val[0], wr);
        acc = vmlal_u8(acc, px.val[1], wg);
        acc = vmlal_u8(acc, px.val[2], wb);
        vst1_u8(lumaBottomUp + i, vrshrn_n_u16(acc, 8));
    }
#endif
    for (; i < count; i++) {
        const unsigned char* p = rgbaBottomUp + (size_t)i * 4u;
        lumaBottomUp[i] = (uint8_t)((77u * p[0] + 150u * p[1] + 29u * p[2] + 128u) >> 8);
    }
}

int depthLogoAlloc(DepthLogoState* st, int w, int h) {
    if (st == NULL || w <= 0 || h <= 0) {
        return 0;
    }
    memset(st, 0, sizeof(*st));
    const size_t count = (size_t)w * (size_t)h;
    const size_t maxDim = (size_t)(w > h ? w : h);
    st->w = w;
    st->h = h;
    st->mean = malloc(count * sizeof(float));
    st->dev = malloc(count * sizeof(float));
    st->bufA = malloc(count);
    st->bufB = malloc(count);
    st->lastValid = malloc(count);
    st->weight = calloc(count, 1);
    st->rowScratch = malloc(maxDim);
    st->rowFlags = malloc((size_t)h);
    st->dilRowFlags = malloc((size_t)h);
    if (st->mean == NULL || st->dev == NULL || st->bufA == NULL || st->bufB == NULL
            || st->lastValid == NULL || st->weight == NULL || st->rowScratch == NULL
            || st->rowFlags == NULL || st->dilRowFlags == NULL) {
        depthLogoFree(st);
        return 0;
    }
    return 1;
}

void depthLogoFree(DepthLogoState* st) {
    if (st == NULL) {
        return;
    }
    free(st->mean);
    free(st->dev);
    free(st->bufA);
    free(st->bufB);
    free(st->lastValid);
    free(st->weight);
    free(st->rowScratch);
    free(st->rowFlags);
    free(st->dilRowFlags);
    memset(st, 0, sizeof(*st));
}

void depthLogoReset(DepthLogoState* st) {
    if (st == NULL) {
        return;
    }
    st->seeded = 0;
    st->elapsedSec = 0.0f;
    st->fade = 0.0f;
    st->hasLastValid = 0;
    st->weightNonZero = 0;
    if (st->w > 0 && st->h > 0) {
        const size_t count = (size_t)st->w * (size_t)st->h;
        if (st->lastValid != NULL) {
            memset(st->lastValid, 0, count);
        }
        if (st->weight != NULL) {
            memset(st->weight, 0, count);
        }
    }
}

void depthLogoRemapCrop(DepthLogoState* st, float* scratch,
                        DepthCropRect prevCrop, DepthCropRect curCrop) {
    if (st == NULL || scratch == NULL || !st->seeded || st->mean == NULL || st->dev == NULL
            || depthCropEqual(prevCrop, curCrop)) {
        return;
    }
    depthTauRemap(st->mean, scratch, st->w, st->h, 1, prevCrop, curCrop);
    depthTauRemap(st->dev, scratch, st->w, st->h, 1, prevCrop, curCrop);
    // Active-picture coordinates just shifted: drop pre-crop mask immediately so
    // it cannot fade out at stale screen coordinates.
    st->hasLastValid = 0;
    st->fade = 0.0f;
    st->weightNonZero = 0;
    const size_t count = (size_t)st->w * (size_t)st->h;
    if (st->lastValid != NULL) {
        memset(st->lastValid, 0, count);
    }
    if (st->weight != NULL) {
        memset(st->weight, 0, count);
    }
}

// Scales src[0..count-1] by fadeQ/256 into dst and returns 1 iff any output byte is > 0.
static int scaleLogoWeight(const uint8_t* src, uint8_t* dst, int count, int fadeQ) {
    if (fadeQ <= 0) {
        memset(dst, 0, (size_t)count);
        return 0;
    }
    if (fadeQ >= 256) {
        if (dst != src) {
            memcpy(dst, src, (size_t)count);
        }
        int i = 0;
        uint8_t any = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
        uint8x16_t acc = vdupq_n_u8(0);
        for (; i + 16 <= count; i += 16) {
            acc = vorrq_u8(acc, vld1q_u8(dst + i));
        }
        uint64x2_t acc64 = vreinterpretq_u64_u8(acc);
        if ((vgetq_lane_u64(acc64, 0) | vgetq_lane_u64(acc64, 1)) != 0u) {
            any = 1;
        }
#endif
        for (; i < count; i++) {
            any |= dst[i];
        }
        return any != 0 ? 1 : 0;
    }
    int i = 0;
    uint8_t any = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
    const uint16x8_t fq = vdupq_n_u16((uint16_t)fadeQ);
    uint8x8_t acc = vdup_n_u8(0);
    for (; i + 8 <= count; i += 8) {
        uint16x8_t v = vmovl_u8(vld1_u8(src + i));
        uint16x8_t prod = vmulq_u16(v, fq);
        uint8x8_t out = vrshrn_n_u16(prod, 8);
        vst1_u8(dst + i, out);
        acc = vorr_u8(acc, out);
    }
    if (vget_lane_u64(vreinterpret_u64_u8(acc), 0) != 0u) {
        any = 1;
    }
#endif
    for (; i < count; i++) {
        uint8_t out = (uint8_t)(((unsigned)src[i] * (unsigned)fadeQ + 128u) >> 8);
        dst[i] = out;
        any |= out;
    }
    return any != 0 ? 1 : 0;
}

// Lookup table for 7x7 box sum s in [0..49] -> clamp((s / 49) * 1.5, 0, 1) * 255.
static const uint8_t LOGO_FEATHER_LUT[50] = {
      0,   8,  16,  23,  31,  39,  47,  55,  62,  70,
     78,  86,  94, 101, 109, 117, 125, 133, 141, 148,
    156, 164, 172, 180, 187, 195, 203, 211, 219, 226,
    234, 242, 250, 255, 255, 255, 255, 255, 255, 255,
    255, 255, 255, 255, 255, 255, 255, 255, 255, 255
};

int depthLogoStep(DepthLogoState* st, const uint8_t* lumaBottomUp,
                  float dtSec, int enabled, int paused) {
    if (st == NULL || lumaBottomUp == NULL || st->mean == NULL || st->w <= 0 || st->h <= 0) {
        return 0;
    }
    // When disabled (e.g. debug.dreama.depth.logomask=0), skip the detector
    // entirely including Pass 1 EMA/histogram work.
    if (!enabled) {
        if (st->seeded || st->weightNonZero || st->fade > 0.0f || st->hasLastValid) {
            depthLogoReset(st);
        }
        return 0;
    }
    const int w = st->w;
    const int h = st->h;
    const int count = w * h;
    const float inv255 = 1.0f / 255.0f;

    float dt = dtSec;
    if (!(dt > 0.0f)) dt = 0.0f;
    if (dt > 1.0f) dt = 1.0f;

    if (!st->seeded) {
        if (paused) {
            return 0;
        }
        for (int i = 0; i < count; i++) {
            st->mean[i] = (float)lumaBottomUp[i] * inv255;
            st->dev[i] = DEPTH_LOGO_SEED_DEV;
        }
        st->seeded = 1;
        st->elapsedSec = 0.0f;
        st->fade = 0.0f;
        st->hasLastValid = 0;
        if (st->weightNonZero) {
            memset(st->weight, 0, (size_t)count);
            st->weightNonZero = 0;
        }
        return 0;
    }

    // While paused, freeze mean/dev EMA and warmup clock so a paused frame does
    // not turn the whole picture static, and fade out any active mask over 1 s.
    if (paused) {
        if (st->fade > 0.0f && dt > 0.0f) {
            st->fade -= dt / DEPTH_LOGO_FADE_SEC;
            if (st->fade < 0.0f) st->fade = 0.0f;
        }
        if (st->fade > 0.0f && st->hasLastValid) {
            int fadeQ = (int)(st->fade * 256.0f + 0.5f);
            st->weightNonZero = scaleLogoWeight(st->lastValid, st->weight, count, fadeQ);
        }
        else {
            if (st->weightNonZero) {
                memset(st->weight, 0, (size_t)count);
                st->weightNonZero = 0;
            }
        }
        return st->weightNonZero;
    }

    // Pass 1: EMA (tau = 8 s) of luma and per-texel |luma - mean|, fused with a
    // 512-bin deviation histogram (0.001 resolution; stride-4 subsampled on maps
    // >= 64x64 -> 128x72 = 9,216 samples, matching DEPTH_STATS_STRIDE) when active.
    const float alpha = dt > 0.0f ? (1.0f - expf(-dt / DEPTH_LOGO_TAU_SEC)) : 0.0f;
    st->elapsedSec += dt;
    const int needMask = (st->elapsedSec >= DEPTH_LOGO_WARMUP_SEC);
    const int histStride = (w >= 64 && h >= 64) ? DEPTH_STATS_STRIDE : 1;
    const int histOff = histStride > 1 ? (histStride / 2) : 0;

    int hist[512];
    int histSamples = 0;
    if (needMask) {
        memset(hist, 0, sizeof(hist));
    }

    float* mean = st->mean;
    float* dev = st->dev;
#if defined(__ARM_NEON) || defined(__aarch64__)
    const float32x4_t vInv255 = vdupq_n_f32(inv255);
    const float32x4_t vAlpha = vdupq_n_f32(alpha);
    const float32x4_t vSeedDev = vdupq_n_f32(DEPTH_LOGO_SEED_DEV);
#endif
    for (int y = 0; y < h; y++) {
        const uint8_t* lRow = lumaBottomUp + (size_t)y * (size_t)w;
        float* mRow = mean + (size_t)y * (size_t)w;
        float* dRow = dev + (size_t)y * (size_t)w;
        int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
        for (; x + 8 <= w; x += 8) {
            uint16x8_t u16 = vmovl_u8(vld1_u8(lRow + x));
            float32x4_t l0 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_low_u16(u16))), vInv255);
            float32x4_t l1 = vmulq_f32(vcvtq_f32_u32(vmovl_u16(vget_high_u16(u16))), vInv255);

            float32x4_t m0 = vld1q_f32(mRow + x);
            float32x4_t v0 = vld1q_f32(dRow + x);
            uint32x4_t fin0 = vandq_u32(vceqq_f32(m0, m0), vceqq_f32(v0, v0));
            float32x4_t diff0 = vabdq_f32(l0, m0);
            v0 = vbslq_f32(fin0, vmlaq_f32(v0, vAlpha, vsubq_f32(diff0, v0)), vSeedDev);
            m0 = vbslq_f32(fin0, vmlaq_f32(m0, vAlpha, vsubq_f32(l0, m0)), l0);
            vst1q_f32(mRow + x, m0);
            vst1q_f32(dRow + x, v0);

            float32x4_t m1 = vld1q_f32(mRow + x + 4);
            float32x4_t v1 = vld1q_f32(dRow + x + 4);
            uint32x4_t fin1 = vandq_u32(vceqq_f32(m1, m1), vceqq_f32(v1, v1));
            float32x4_t diff1 = vabdq_f32(l1, m1);
            v1 = vbslq_f32(fin1, vmlaq_f32(v1, vAlpha, vsubq_f32(diff1, v1)), vSeedDev);
            m1 = vbslq_f32(fin1, vmlaq_f32(m1, vAlpha, vsubq_f32(l1, m1)), l1);
            vst1q_f32(mRow + x + 4, m1);
            vst1q_f32(dRow + x + 4, v1);
        }
#endif
        for (; x < w; x++) {
            float l = (float)lRow[x] * inv255;
            float m = mRow[x];
            float v = dRow[x];
            if (!isfinite(m) || !isfinite(v)) {
                m = l;
                v = DEPTH_LOGO_SEED_DEV;
            }
            else {
                float d = fabsf(l - m);
                v += alpha * (d - v);
                m += alpha * (l - m);
            }
            mRow[x] = m;
            dRow[x] = v;
        }
        if (needMask && (histStride == 1 || (y % histStride) == histOff)) {
            for (int hx = histOff; hx < w; hx += histStride) {
                int b = (int)(dRow[hx] * 1000.0f);
                if (b < 0) b = 0;
                if (b > 511) b = 511;
                hist[b]++;
                histSamples++;
            }
        }
    }

    int maskValid = 0;
    if (needMask && histSamples > 0) {
        // Median deviation from 512-bin histogram
        const int half = histSamples / 2;
        int acc = 0;
        int medBin = 511;
        for (int b = 0; b < 512; b++) {
            acc += hist[b];
            if (acc > half) {
                medBin = b;
                break;
            }
        }
        const float medDev = ((float)medBin + 0.5f) * 0.001f;

        if (medDev >= DEPTH_LOGO_MED_DEV_FLOOR) {
            // Pass 2: gradient magnitude of temporal mean > 0.06 (max(|gx|, |gy|) > 0.06)
            // fused with horizontal 5-wide zero-padded max-pool (OR) into bufA (edgeH).
            uint8_t* edgeH = st->bufA;
            uint8_t* edgeRow = st->rowScratch;
            for (int y = 0; y < h; y++) {
                const float* mRow = mean + (size_t)y * (size_t)w;
                const float* mNext = (y + 1 < h) ? (mRow + w) : mRow;
                int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
                const float32x4_t vThresh = vdupq_n_f32(DEPTH_LOGO_EDGE_THRESH);
                const uint8x16_t vOne = vdupq_n_u8(1);
                for (; x + 16 < w; x += 16) {
                    float32x4_t g0 = vmaxq_f32(vabdq_f32(vld1q_f32(mRow + x + 1), vld1q_f32(mRow + x + 0)),
                                               vabdq_f32(vld1q_f32(mNext + x + 0), vld1q_f32(mRow + x + 0)));
                    float32x4_t g1 = vmaxq_f32(vabdq_f32(vld1q_f32(mRow + x + 5), vld1q_f32(mRow + x + 4)),
                                               vabdq_f32(vld1q_f32(mNext + x + 4), vld1q_f32(mRow + x + 4)));
                    float32x4_t g2 = vmaxq_f32(vabdq_f32(vld1q_f32(mRow + x + 9), vld1q_f32(mRow + x + 8)),
                                               vabdq_f32(vld1q_f32(mNext + x + 8), vld1q_f32(mRow + x + 8)));
                    float32x4_t g3 = vmaxq_f32(vabdq_f32(vld1q_f32(mRow + x + 13), vld1q_f32(mRow + x + 12)),
                                               vabdq_f32(vld1q_f32(mNext + x + 12), vld1q_f32(mRow + x + 12)));
                    uint16x8_t n01 = vcombine_u16(vmovn_u32(vcgtq_f32(g0, vThresh)),
                                                  vmovn_u32(vcgtq_f32(g1, vThresh)));
                    uint16x8_t n23 = vcombine_u16(vmovn_u32(vcgtq_f32(g2, vThresh)),
                                                  vmovn_u32(vcgtq_f32(g3, vThresh)));
                    uint8x16_t bits = vandq_u8(vcombine_u8(vmovn_u16(n01), vmovn_u16(n23)), vOne);
                    vst1q_u8(edgeRow + x, bits);
                }
#endif
                for (; x < w; x++) {
                    float gx = (x + 1 < w) ? fabsf(mRow[x + 1] - mRow[x]) : 0.0f;
                    float gy = fabsf(mNext[x] - mRow[x]);
                    edgeRow[x] = (gx > DEPTH_LOGO_EDGE_THRESH || gy > DEPTH_LOGO_EDGE_THRESH)
                            ? 1u : 0u;
                }

                uint8_t* outRow = edgeH + (size_t)y * (size_t)w;
                if (w < 5) {
                    for (int xi = 0; xi < w; xi++) {
                        uint8_t o = 0;
                        int x0 = xi - 2 < 0 ? 0 : xi - 2;
                        int x1 = xi + 2 >= w ? w - 1 : xi + 2;
                        for (int k = x0; k <= x1; k++) o |= edgeRow[k];
                        outRow[xi] = o;
                    }
                }
                else {
                    outRow[0] = edgeRow[0] | edgeRow[1] | edgeRow[2];
                    outRow[1] = edgeRow[0] | edgeRow[1] | edgeRow[2] | edgeRow[3];
                    int xi = 2;
#if defined(__ARM_NEON) || defined(__aarch64__)
                    for (; xi + 16 <= w - 2; xi += 16) {
                        uint8x16_t a0 = vld1q_u8(edgeRow + xi - 2);
                        uint8x16_t a1 = vld1q_u8(edgeRow + xi - 1);
                        uint8x16_t a2 = vld1q_u8(edgeRow + xi);
                        uint8x16_t a3 = vld1q_u8(edgeRow + xi + 1);
                        uint8x16_t a4 = vld1q_u8(edgeRow + xi + 2);
                        vst1q_u8(outRow + xi,
                                 vorrq_u8(vorrq_u8(vorrq_u8(a0, a1), vorrq_u8(a2, a3)), a4));
                    }
#endif
                    for (; xi < w - 2; xi++) {
                        outRow[xi] = edgeRow[xi - 2] | edgeRow[xi - 1] | edgeRow[xi]
                                | edgeRow[xi + 1] | edgeRow[xi + 2];
                    }
                    outRow[w - 2] = edgeRow[w - 4] | edgeRow[w - 3] | edgeRow[w - 2] | edgeRow[w - 1];
                    outRow[w - 1] = edgeRow[w - 3] | edgeRow[w - 2] | edgeRow[w - 1];
                }
            }

            // Pass 3: vertical 5-high zero-padded max-pool of edgeH AND
            // (dev < min(0.35 * medDev, DEPTH_LOGO_ABS_DEV_MAX)) -> binary static
            // mask in bufB, zeroed within DEPTH_LOGO_BORDER_MARGIN texels of any
            // active-picture border.
            const float relDevThresh = DEPTH_LOGO_DEV_MED_RATIO * medDev;
            const float devThresh = relDevThresh < DEPTH_LOGO_ABS_DEV_MAX
                    ? relDevThresh : DEPTH_LOGO_ABS_DEV_MAX;
            const int border = DEPTH_LOGO_BORDER_MARGIN;
            uint8_t* mask = st->bufB;
            uint8_t* rowFlags = st->rowFlags;
            int maskCount = 0;
            for (int y = 0; y < h; y++) {
                uint8_t* mRow = mask + (size_t)y * (size_t)w;
                if (y < border || y >= h - border || w <= 2 * border) {
                    memset(mRow, 0, (size_t)w);
                    rowFlags[y] = 0;
                    continue;
                }
                int y0 = y - 2 < 0 ? 0 : y - 2;
                int y1 = y + 2 >= h ? h - 1 : y + 2;
                const uint8_t* r0 = edgeH + (size_t)y0 * (size_t)w;
                const uint8_t* r1 = edgeH + (size_t)(y0 + 1 <= y1 ? y0 + 1 : y1) * (size_t)w;
                const uint8_t* r2 = edgeH + (size_t)(y0 + 2 <= y1 ? y0 + 2 : y1) * (size_t)w;
                const uint8_t* r3 = edgeH + (size_t)(y0 + 3 <= y1 ? y0 + 3 : y1) * (size_t)w;
                const uint8_t* r4 = edgeH + (size_t)y1 * (size_t)w;
                const float* dRow = dev + (size_t)y * (size_t)w;
                int rowCnt = 0;
                int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
                const float32x4_t vDevT = vdupq_n_f32(devThresh);
                for (; x + 16 <= w; x += 16) {
                    uint8x16_t ev = vorrq_u8(
                            vorrq_u8(vorrq_u8(vld1q_u8(r0 + x), vld1q_u8(r1 + x)),
                                     vorrq_u8(vld1q_u8(r2 + x), vld1q_u8(r3 + x))),
                            vld1q_u8(r4 + x));
                    // Fast skip when all 16 texels lack edge support
                    uint64x2_t ev64 = vreinterpretq_u64_u8(ev);
                    if ((vgetq_lane_u64(ev64, 0) | vgetq_lane_u64(ev64, 1)) == 0u) {
                        vst1q_u8(mRow + x, vdupq_n_u8(0));
                        continue;
                    }
                    uint32x4_t c0 = vcltq_f32(vld1q_f32(dRow + x + 0), vDevT);
                    uint32x4_t c1 = vcltq_f32(vld1q_f32(dRow + x + 4), vDevT);
                    uint32x4_t c2 = vcltq_f32(vld1q_f32(dRow + x + 8), vDevT);
                    uint32x4_t c3 = vcltq_f32(vld1q_f32(dRow + x + 12), vDevT);
                    uint16x8_t n01 = vcombine_u16(vmovn_u32(c0), vmovn_u32(c1));
                    uint16x8_t n23 = vcombine_u16(vmovn_u32(c2), vmovn_u32(c3));
                    uint8x16_t dm = vcombine_u8(vmovn_u16(n01), vmovn_u16(n23));
                    uint8x16_t hit = vandq_u8(ev, dm);
                    vst1q_u8(mRow + x, hit);
                    // Sum 16 bytes (each 0 or 1)
                    uint16x8_t s16 = vpaddlq_u8(hit);
                    uint32x4_t s32 = vpaddlq_u16(s16);
                    uint64x2_t s64 = vpaddlq_u32(s32);
                    rowCnt += (int)(vgetq_lane_u64(s64, 0) + vgetq_lane_u64(s64, 1));
                }
#endif
                for (; x < w; x++) {
                    uint8_t ev = r0[x] | r1[x] | r2[x] | r3[x] | r4[x];
                    uint8_t hit = (ev && dRow[x] < devThresh) ? 1u : 0u;
                    mRow[x] = hit;
                    rowCnt += hit;
                }
                for (int bx = 0; bx < border; bx++) {
                    rowCnt -= mRow[bx];
                    mRow[bx] = 0;
                    int rxCol = w - 1 - bx;
                    rowCnt -= mRow[rxCol];
                    mRow[rxCol] = 0;
                }
                rowFlags[y] = rowCnt > 0 ? 1u : 0u;
                maskCount += rowCnt;
            }

            // Raw mask must cover > 0 and <= 2% of the active frame
            maskValid = (maskCount > 0 && (int64_t)maskCount * 50 <= (int64_t)count);
        }
    }

    if (needMask && maskValid) {
        // Pass 4a: horizontal dilate rx=4 (9 wide, zero-padded) from mask (bufB) -> dilH (bufA).
        // Only touch rows where rowFlags[y] != 0.
        const uint8_t* mask = st->bufB;
        uint8_t* dilH = st->bufA;
        const uint8_t* rowFlags = st->rowFlags;
        const int rx = DEPTH_LOGO_DILATE_RX;
        for (int y = 0; y < h; y++) {
            if (!rowFlags[y]) {
                continue;
            }
            const uint8_t* s = mask + (size_t)y * (size_t)w;
            uint8_t* d = dilH + (size_t)y * (size_t)w;
            int sum = 0;
            int initEnd = rx < w ? rx : (w - 1);
            for (int k = 0; k <= initEnd; k++) {
                sum += s[k];
            }
            for (int x = 0; x < w; x++) {
                d[x] = sum > 0 ? 1u : 0u;
                int add = x + rx + 1;
                int sub = x - rx;
                if (add < w) sum += s[add];
                if (sub >= 0) sum -= s[sub];
            }
        }

        // Pass 4b: vertical dilate ry=2 (5 high, zero-padded) from dilH (bufA) -> dil (bufB).
        uint8_t* dil = st->bufB;
        uint8_t* dilRowFlags = st->dilRowFlags;
        const int ry = DEPTH_LOGO_DILATE_RY;
        for (int y = 0; y < h; y++) {
            int y0 = y - ry < 0 ? 0 : y - ry;
            int y1 = y + ry >= h ? h - 1 : y + ry;
            const uint8_t* activeRows[5];
            int nAct = 0;
            for (int yy = y0; yy <= y1; yy++) {
                if (rowFlags[yy]) {
                    activeRows[nAct++] = dilH + (size_t)yy * (size_t)w;
                }
            }
            uint8_t* d = dil + (size_t)y * (size_t)w;
            if (nAct == 0) {
                dilRowFlags[y] = 0;
                memset(d, 0, (size_t)w);
                continue;
            }
            dilRowFlags[y] = 1;
            if (nAct == 1) {
                memcpy(d, activeRows[0], (size_t)w);
                continue;
            }
            int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
            for (; x + 16 <= w; x += 16) {
                uint8x16_t acc = vld1q_u8(activeRows[0] + x);
                for (int k = 1; k < nAct; k++) {
                    acc = vorrq_u8(acc, vld1q_u8(activeRows[k] + x));
                }
                vst1q_u8(d + x, acc);
            }
#endif
            for (; x < w; x++) {
                uint8_t acc = activeRows[0][x];
                for (int k = 1; k < nAct; k++) {
                    acc |= activeRows[k][x];
                }
                d[x] = acc;
            }
        }

        // Pass 5a: 7x7 replicate-padded box feather (horizontal sum r=3 -> bufA, values 0..7).
        uint8_t* fh = st->bufA;
        const int fr = DEPTH_LOGO_FEATHER_R;
        for (int y = 0; y < h; y++) {
            uint8_t* d = fh + (size_t)y * (size_t)w;
            if (!dilRowFlags[y]) {
                memset(d, 0, (size_t)w);
                continue;
            }
            const uint8_t* s = dil + (size_t)y * (size_t)w;
            int sum = 0;
            for (int k = -fr; k <= fr; k++) {
                int sx = k < 0 ? 0 : (k >= w ? w - 1 : k);
                sum += s[sx];
            }
            for (int x = 0; x < w; x++) {
                d[x] = (uint8_t)sum;
                int add = x + fr + 1;
                int sub = x - fr;
                sum += s[add >= w ? w - 1 : add] - s[sub < 0 ? 0 : sub];
            }
        }

        // Pass 5b: vertical 7-high replicate-padded sum (values 0..49) + LUT (*1.5 clamp 1)
        // into candidate buffer (bufB, now free after Pass 5a) while counting feathered
        // non-zero texels for the post-dilation+feather <= 5% coverage guard.
        uint8_t* cand = st->bufB;
        uint8_t* colSum = st->rowScratch;
        memset(colSum, 0, (size_t)w);
        for (int k = -fr; k <= fr; k++) {
            int sy = k < 0 ? 0 : (k >= h ? h - 1 : k);
            if (!dilRowFlags[sy]) {
                continue;
            }
            const uint8_t* sr = fh + (size_t)sy * (size_t)w;
            for (int x = 0; x < w; x++) {
                colSum[x] = (uint8_t)(colSum[x] + sr[x]);
            }
        }
        int featheredNonZero = 0;
        for (int y = 0; y < h; y++) {
            uint8_t* cRow = cand + (size_t)y * (size_t)w;
            int y0 = y - fr < 0 ? 0 : y - fr;
            int y1 = y + fr >= h ? h - 1 : y + fr;
            int any = 0;
            for (int yy = y0; yy <= y1; yy++) {
                if (dilRowFlags[yy]) {
                    any = 1;
                    break;
                }
            }
            if (!any) {
                memset(cRow, 0, (size_t)w);
            }
            else {
                for (int x = 0; x < w; x++) {
                    uint8_t v = LOGO_FEATHER_LUT[colSum[x]];
                    cRow[x] = v;
                    if (v > 0) {
                        featheredNonZero++;
                    }
                }
            }

            int addY = y + fr + 1;
            if (addY >= h) addY = h - 1;
            int subY = y - fr;
            if (subY < 0) subY = 0;
            if (dilRowFlags[addY] || dilRowFlags[subY]) {
                const uint8_t* aRow = fh + (size_t)addY * (size_t)w;
                const uint8_t* sRow = fh + (size_t)subY * (size_t)w;
                int x = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
                for (; x + 16 <= w; x += 16) {
                    uint8x16_t cur = vld1q_u8(colSum + x);
                    cur = vaddq_u8(cur, vld1q_u8(aRow + x));
                    cur = vsubq_u8(cur, vld1q_u8(sRow + x));
                    vst1q_u8(colSum + x, cur);
                }
#endif
                for (; x < w; x++) {
                    colSum[x] = (uint8_t)(colSum[x] + aRow[x] - sRow[x]);
                }
            }
        }

        // Post-dilation+feather coverage guard: <= 5% of texels with w > 0.
        if (featheredNonZero > 0 && (int64_t)featheredNonZero * 20 <= (int64_t)count) {
            if (st->fade < 1.0f) {
                st->fade += dt > 0.0f ? (dt / DEPTH_LOGO_FADE_SEC) : 1.0f;
                if (st->fade > 1.0f) st->fade = 1.0f;
            }
            memcpy(st->lastValid, cand, (size_t)count);
            st->hasLastValid = 1;
            const int fadeQ = (int)(st->fade * 256.0f + 0.5f);
            st->weightNonZero = scaleLogoWeight(st->lastValid, st->weight, count, fadeQ);
            return st->weightNonZero;
        }
    }

    // Disabled (warmup, >2% raw or >5% feathered coverage, or static scene): fade out over 1 s.
    if (st->fade > 0.0f && dt > 0.0f) {
        st->fade -= dt / DEPTH_LOGO_FADE_SEC;
        if (st->fade < 0.0f) st->fade = 0.0f;
    }
    if (st->fade > 0.0f && st->hasLastValid) {
        int fadeQ = (int)(st->fade * 256.0f + 0.5f);
        st->weightNonZero = scaleLogoWeight(st->lastValid, st->weight, count, fadeQ);
    }
    else {
        if (st->weightNonZero) {
            memset(st->weight, 0, (size_t)count);
            st->weightNonZero = 0;
        }
        if (!needMask) {
            st->hasLastValid = 0;
        }
    }
    return st->weightNonZero;
}

int depthAutoConvDefaultEnabled(int localMedia) {
    return localMedia ? 1 : 0;
}

int depthEffectiveEdgeFadePx(int autoActive, int edgeFadeOverridePx) {
    if (edgeFadeOverridePx >= 0) {
        return edgeFadeOverridePx;
    }
    return autoActive ? DEPTH_EDGE_FADE_AUTOCONV_PX : DEPTH_EDGE_FADE_DEFAULT_PX;
}

void depthWarpSourceSize(int use2D, int alignRingW, int alignRingH,
                         int sourceVideoW, int sourceVideoH,
                         int startupVideoW, int startupVideoH,
                         int* outW, int* outH) {
    int fallbackW = startupVideoW > 0 ? startupVideoW : 1;
    int fallbackH = startupVideoH > 0 ? startupVideoH : 1;
    int w, h;
    if (use2D) {
        w = alignRingW > 0 ? alignRingW : fallbackW;
        h = alignRingH > 0 ? alignRingH : fallbackH;
    }
    else {
        w = sourceVideoW > 0 ? sourceVideoW : fallbackW;
        h = sourceVideoH > 0 ? sourceVideoH : fallbackH;
    }
    if (outW != NULL) *outW = w;
    if (outH != NULL) *outH = h;
}

int depthWarpSourceWidth(int use2D, int alignRingW, int sourceVideoW, int startupVideoW) {
    int w = 1;
    depthWarpSourceSize(use2D, alignRingW, 1, sourceVideoW, 1, startupVideoW, 1, &w, NULL);
    return w;
}

void depthUpsampleSrcTexel(int use2D, int alignRingW, int alignRingH,
                           int sourceVideoW, int sourceVideoH,
                           int startupVideoW, int startupVideoH,
                           float* outTexelX, float* outTexelY) {
    int w = 1, h = 1;
    depthWarpSourceSize(use2D, alignRingW, alignRingH,
                        sourceVideoW, sourceVideoH,
                        startupVideoW, startupVideoH,
                        &w, &h);
    if (outTexelX != NULL) *outTexelX = 1.0f / (float)w;
    if (outTexelY != NULL) *outTexelY = 1.0f / (float)h;
}

void depthUpsampleBoxOffset(int upsampleW, int upsampleH,
                            float* outOffX, float* outOffY) {
    int w = upsampleW > 0 ? upsampleW : 1;
    int h = upsampleH > 0 ? upsampleH : 1;
    if (outOffX != NULL) *outOffX = 0.25f / (float)w;
    if (outOffY != NULL) *outOffY = 0.25f / (float)h;
}

int depthWarpDepthCubicDefault(int videoWidth) {
    return (videoWidth > DEPTH_CUBIC_ALL_MAX_WIDTH) ? DEPTH_CUBIC_LAST : DEPTH_CUBIC_ALL;
}

int depthWarpDepthCubicEffective(int overrideMode, int videoWidth) {
    if (overrideMode >= DEPTH_CUBIC_OFF && overrideMode <= DEPTH_CUBIC_ALL) {
        return overrideMode;
    }
    return depthWarpDepthCubicDefault(videoWidth);
}

int depthParseJbuBoxKnob(const char* value, int defaultVal) {
    if (value == NULL || value[0] == '\0') {
        return defaultVal;
    }
    char* end = NULL;
    long v = strtol(value, &end, 10);
    if (end != value && *end == '\0' && (v == 0 || v == 1)) {
        return (int)v;
    }
    return defaultVal;
}

int depthParseDepthCubicKnob(const char* value) {
    if (value == NULL || value[0] == '\0' || strcmp(value, "auto") == 0) {
        return -1;
    }
    char* end = NULL;
    long v = strtol(value, &end, 10);
    if (end != value && *end == '\0' && v >= DEPTH_CUBIC_OFF && v <= DEPTH_CUBIC_ALL) {
        return (int)v;
    }
    return -1;
}

void depthAutoConvSnapTrackerInit(DepthAutoConvSnapTracker* t) {
    if (t == NULL) {
        return;
    }
    memset(t, 0, sizeof(*t));
}

uint64_t depthAutoConvSnapTrackerStep(DepthAutoConvSnapTracker* t, int rangeReset,
                                      uint32_t pairSeekSeq, uint32_t pairNewVideoSeq,
                                      uint32_t pairAlignResetSeq) {
    if (t == NULL) {
        return 0;
    }
    if (pairSeekSeq != t->lastSeekSeq
            || pairNewVideoSeq != t->lastNewVideoSeq
            || pairAlignResetSeq != t->lastAlignResetSeq) {
        t->lastSeekSeq = pairSeekSeq;
        t->lastNewVideoSeq = pairNewVideoSeq;
        t->lastAlignResetSeq = pairAlignResetSeq;
        // Snap on the first map captured after seek/reset plus one extra map so
        // a pre-seek OES frame still latched right after seek cannot steal the snap.
        t->postSeekSnapsRemaining = 2;
    }
    int bump = (rangeReset != 0);
    if (t->postSeekSnapsRemaining > 0) {
        bump = 1;
        t->postSeekSnapsRemaining--;
    }
    if (bump) {
        t->snapSeq++;
    }
    return t->snapSeq;
}

int depthAutoConvShouldSnap(const DepthAutoConvFilter* f, uint64_t mapSnapSeq,
                            uint64_t* lastSeenSnapSeq) {
    int snap = (f == NULL || !f->initialized) ? 1 : 0;
    if (lastSeenSnapSeq != NULL && mapSnapSeq > *lastSeenSnapSeq) {
        snap = 1;
        *lastSeenSnapSeq = mapSnapSeq;
    }
    return snap;
}

float depthAutoConvSubjectPct(const float* normTopDown, int w, int h) {
    if (normTopDown == NULL || w <= 0 || h <= 0) {
        return 0.5f;
    }
    double histW[DEPTH_AUTOCONV_HIST_BINS];
    memset(histW, 0, sizeof(histW));

    // Precompute horizontal Gaussian weights on stack for common widths (<= 512)
    float wxBuf[512];
    const float invW = 1.0f / (float)w;
    const float invH = 1.0f / (float)h;
    const float invSx = 1.0f / DEPTH_AUTOCONV_SIGMA_X;
    const float invSy = 1.0f / DEPTH_AUTOCONV_SIGMA_Y;
    const int useWxBuf = (w <= 512);
    if (useWxBuf) {
        for (int x = 0; x < w; x++) {
            float dx = (((float)x + 0.5f) * invW - DEPTH_AUTOCONV_CX) * invSx;
            wxBuf[x] = expf(-0.5f * dx * dx);
        }
    }

    double totalW = 0.0;
    const float binScale = (float)(DEPTH_AUTOCONV_HIST_BINS - 1);
    for (int y = 0; y < h; y++) {
        float dy = (((float)y + 0.5f) * invH - DEPTH_AUTOCONV_CY) * invSy;
        float wy = expf(-0.5f * dy * dy);
        const float* row = normTopDown + (size_t)y * (size_t)w;
        for (int x = 0; x < w; x++) {
            float v = row[x];
            if (!isfinite(v)) {
                continue;
            }
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            float wx;
            if (useWxBuf) {
                wx = wxBuf[x];
            }
            else {
                float dx = (((float)x + 0.5f) * invW - DEPTH_AUTOCONV_CX) * invSx;
                wx = expf(-0.5f * dx * dx);
            }
            double wt = (double)wx * (double)wy;
            int b = (int)(v * binScale + 0.5f);
            if (b < 0) b = 0;
            if (b >= DEPTH_AUTOCONV_HIST_BINS) b = DEPTH_AUTOCONV_HIST_BINS - 1;
            histW[b] += wt;
            totalW += wt;
        }
    }

    if (!(totalW > 0.0)) {
        return 0.5f;
    }
    const double targetW = (double)DEPTH_AUTOCONV_PCT * totalW;
    double acc = 0.0;
    for (int b = 0; b < DEPTH_AUTOCONV_HIST_BINS; b++) {
        acc += histW[b];
        if (acc >= targetW) {
            return (float)b / binScale;
        }
    }
    return 1.0f;
}

float depthAutoConvBaseTarget(float subjectPct) {
    if (!isfinite(subjectPct)) {
        subjectPct = 0.5f;
    }
    float t = subjectPct + DEPTH_AUTOCONV_OFFSET;
    if (t < DEPTH_AUTOCONV_BASE_LO) t = DEPTH_AUTOCONV_BASE_LO;
    if (t > DEPTH_AUTOCONV_BASE_HI) t = DEPTH_AUTOCONV_BASE_HI;
    return t;
}

float depthAutoConvApplyBias(float baseTarget, float userConv) {
    if (!isfinite(baseTarget)) {
        baseTarget = 0.5f;
    }
    if (!isfinite(userConv)) {
        userConv = 0.5f;
    }
    float t = baseTarget + (userConv - 0.5f);
    if (t < DEPTH_AUTOCONV_FINAL_LO) t = DEPTH_AUTOCONV_FINAL_LO;
    if (t > DEPTH_AUTOCONV_FINAL_HI) t = DEPTH_AUTOCONV_FINAL_HI;
    return t;
}

float depthAutoConvTarget(float subjectPct, float userConv) {
    return depthAutoConvApplyBias(depthAutoConvBaseTarget(subjectPct), userConv);
}

void depthAutoConvInit(DepthAutoConvFilter* f, float initialConv) {
    if (f == NULL) {
        return;
    }
    memset(f, 0, sizeof(*f));
    f->cur = isfinite(initialConv) ? initialConv : 0.5f;
}

void depthAutoConvReset(DepthAutoConvFilter* f) {
    if (f == NULL) {
        return;
    }
    f->initialized = 0;
    f->vel = 0.0f;
}

float depthAutoConvStep(DepthAutoConvFilter* f, float target, float dtSec, int snap) {
    if (f == NULL) {
        return isfinite(target) ? target : 0.5f;
    }
    if (!isfinite(target)) {
        target = f->initialized ? f->cur : 0.5f;
    }
    if (target < DEPTH_AUTOCONV_FINAL_LO) target = DEPTH_AUTOCONV_FINAL_LO;
    if (target > DEPTH_AUTOCONV_FINAL_HI) target = DEPTH_AUTOCONV_FINAL_HI;

    if (!f->initialized || snap) {
        f->cur = target;
        f->vel = 0.0f;
        f->initialized = 1;
        return f->cur;
    }

    float dt = dtSec;
    if (!(dt > 0.0f)) {
        return f->cur;
    }
    if (dt > DEPTH_AUTOCONV_DT_MAX_S) {
        dt = DEPTH_AUTOCONV_DT_MAX_S;
    }

    // Semi-implicit Euler critically damped spring (omega = 4 rad/s, slew <= 0.5/s),
    // matching sim.py step-for-step for dt <= 0.05 s and substepping larger stalls
    // so semi-implicit integration never overshoots.
    const float w = DEPTH_AUTOCONV_OMEGA;
    const float w2 = w * w;
    const float twoW = 2.0f * w;
    const float slew = DEPTH_AUTOCONV_SLEW;
    int steps = 1;
    if (dt > 0.05f) {
        steps = (int)ceilf(dt / 0.05f);
        if (steps < 1) steps = 1;
    }
    float h = dt / (float)steps;
    float cur = f->cur;
    float vel = f->vel;
    for (int i = 0; i < steps; i++) {
        float acc = w2 * (target - cur) - twoW * vel;
        vel += acc * h;
        if (vel > slew) vel = slew;
        if (vel < -slew) vel = -slew;
        cur += vel * h;
        if (cur < DEPTH_AUTOCONV_FINAL_LO) {
            cur = DEPTH_AUTOCONV_FINAL_LO;
            if (vel < 0.0f) vel = 0.0f;
        }
        else if (cur > DEPTH_AUTOCONV_FINAL_HI) {
            cur = DEPTH_AUTOCONV_FINAL_HI;
            if (vel > 0.0f) vel = 0.0f;
        }
    }
    f->cur = cur;
    f->vel = vel;
    return cur;
}

int depthAutoConvRecordTelemetry(DepthAutoConvFilter* f, float conv, int snapped,
                                 int64_t nowNs, float* outMin, float* outMean,
                                 float* outMax, int* outSnaps, int* outSamples) {
    if (f == NULL) {
        return 0;
    }
    if (f->logStartNs == 0) {
        f->logStartNs = nowNs;
        f->samples = 0;
        f->snaps = 0;
        f->minVal = 0.0f;
        f->maxVal = 0.0f;
        f->sumVal = 0.0;
    }
    if (f->samples == 0) {
        f->minVal = conv;
        f->maxVal = conv;
    }
    else {
        if (conv < f->minVal) f->minVal = conv;
        if (conv > f->maxVal) f->maxVal = conv;
    }
    f->sumVal += (double)conv;
    f->samples++;
    if (snapped) {
        f->snaps++;
    }
    if (nowNs - f->logStartNs < DEPTH_AUTOCONV_LOG_NS || f->samples <= 0) {
        return 0;
    }
    if (outMin != NULL) *outMin = f->minVal;
    if (outMean != NULL) *outMean = (float)(f->sumVal / (double)f->samples);
    if (outMax != NULL) *outMax = f->maxVal;
    if (outSnaps != NULL) *outSnaps = f->snaps;
    if (outSamples != NULL) *outSamples = f->samples;
    f->logStartNs = nowNs;
    f->samples = 0;
    f->snaps = 0;
    f->minVal = 0.0f;
    f->maxVal = 0.0f;
    f->sumVal = 0.0;
    return 1;
}

void depthWarpCatmullRomWeights(float f, float outW[4]) {
    if (outW == NULL) {
        return;
    }
    float f2 = f * f;
    float f3 = f2 * f;
    outW[0] = 0.5f * (-f + 2.0f * f2 - f3);
    outW[1] = 0.5f * (2.0f - 5.0f * f2 + 3.0f * f3);
    outW[2] = 0.5f * (f + 4.0f * f2 - 3.0f * f3);
    outW[3] = 0.5f * (-f2 + f3);
}

static void sampleLinearRowRgb(const float* rowRgb, int width, float uvX, float outRgb[3]) {
    float fx = uvX * (float)width - 0.5f;
    if (fx < 0.0f) fx = 0.0f;
    if (fx > (float)(width - 1)) fx = (float)(width - 1);
    int x0 = (int)floorf(fx);
    int x1 = x0 + 1 < width ? x0 + 1 : width - 1;
    float t = fx - (float)x0;
    for (int c = 0; c < 3; c++) {
        float a = rowRgb[(size_t)x0 * 3u + c];
        float b = rowRgb[(size_t)x1 * 3u + c];
        outRgb[c] = a + t * (b - a);
    }
}

void depthWarpSampleRowCatmullRom(const float* rowRgb, int width, float uvX,
                                  float clampLo, float clampHi, float outRgb[3]) {
    if (rowRgb == NULL || outRgb == NULL || width <= 0) {
        return;
    }
    if (uvX < clampLo) uvX = clampLo;
    if (uvX > clampHi) uvX = clampHi;
    float fw = (float)width;
    float invFw = 1.0f / fw;
    float fx = uvX * fw - 0.5f;
    float i0 = floorf(fx);
    float f = fx - i0;
    float w[4];
    depthWarpCatmullRomWeights(f, w);

    float xs[4] = {
        (i0 - 1.0f + 0.5f) * invFw,
        (i0 + 0.5f) * invFw,
        (i0 + 1.0f + 0.5f) * invFw,
        (i0 + 2.0f + 0.5f) * invFw
    };
    float taps[4][3];
    for (int k = 0; k < 4; k++) {
        float x = xs[k];
        if (x < clampLo) x = clampLo;
        if (x > clampHi) x = clampHi;
        sampleLinearRowRgb(rowRgb, width, x, taps[k]);
    }
    for (int c = 0; c < 3; c++) {
        float res = w[0] * taps[0][c] + w[1] * taps[1][c]
                  + w[2] * taps[2][c] + w[3] * taps[3][c];
        float lo = taps[1][c] < taps[2][c] ? taps[1][c] : taps[2][c];
        float hi = taps[1][c] > taps[2][c] ? taps[1][c] : taps[2][c];
        if (res < lo) res = lo;
        if (res > hi) res = hi;
        outRgb[c] = res;
    }
}

static float quantizeUnorm8(float v) {
    if (v < 0.0f) v = 0.0f;
    if (v > 1.0f) v = 1.0f;
    return floorf(v * 255.0f + 0.5f) / 255.0f;
}

static float clampfRef(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static void sampleBilinearRgb(const float* imgRgb, int w, int h, float u, float v, float out[3]) {
    float fx = clampfRef(u * (float)w - 0.5f, 0.0f, (float)(w - 1));
    float fy = clampfRef(v * (float)h - 0.5f, 0.0f, (float)(h - 1));
    int x0 = (int)floorf(fx);
    int y0 = (int)floorf(fy);
    int x1 = x0 + 1 < w ? x0 + 1 : w - 1;
    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
    float tx = fx - (float)x0;
    float ty = fy - (float)y0;
    const float* p00 = imgRgb + ((size_t)y0 * (size_t)w + (size_t)x0) * 3u;
    const float* p10 = imgRgb + ((size_t)y0 * (size_t)w + (size_t)x1) * 3u;
    const float* p01 = imgRgb + ((size_t)y1 * (size_t)w + (size_t)x0) * 3u;
    const float* p11 = imgRgb + ((size_t)y1 * (size_t)w + (size_t)x1) * 3u;
    for (int c = 0; c < 3; c++) {
        float top = p00[c] + tx * (p10[c] - p00[c]);
        float bot = p01[c] + tx * (p11[c] - p01[c]);
        out[c] = top + ty * (bot - top);
    }
}

static float sampleBilinearScalar(const float* img, int w, int h, float u, float v) {
    float fx = clampfRef(u * (float)w - 0.5f, 0.0f, (float)(w - 1));
    float fy = clampfRef(v * (float)h - 0.5f, 0.0f, (float)(h - 1));
    int x0 = (int)floorf(fx);
    int y0 = (int)floorf(fy);
    int x1 = x0 + 1 < w ? x0 + 1 : w - 1;
    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
    float tx = fx - (float)x0;
    float ty = fy - (float)y0;
    float a00 = img[(size_t)y0 * (size_t)w + (size_t)x0];
    float a10 = img[(size_t)y0 * (size_t)w + (size_t)x1];
    float a01 = img[(size_t)y1 * (size_t)w + (size_t)x0];
    float a11 = img[(size_t)y1 * (size_t)w + (size_t)x1];
    float r0 = a00 + tx * (a10 - a00);
    float r1 = a01 + tx * (a11 - a01);
    return r0 + ty * (r1 - r0);
}

static void sampleBilinearRg(const float* imgRg, int w, int h, float u, float v, float out[2]) {
    float fx = clampfRef(u * (float)w - 0.5f, 0.0f, (float)(w - 1));
    float fy = clampfRef(v * (float)h - 0.5f, 0.0f, (float)(h - 1));
    int x0 = (int)floorf(fx);
    int y0 = (int)floorf(fy);
    int x1 = x0 + 1 < w ? x0 + 1 : w - 1;
    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
    float tx = fx - (float)x0;
    float ty = fy - (float)y0;
    const float* p00 = imgRg + ((size_t)y0 * (size_t)w + (size_t)x0) * 2u;
    const float* p10 = imgRg + ((size_t)y0 * (size_t)w + (size_t)x1) * 2u;
    const float* p01 = imgRg + ((size_t)y1 * (size_t)w + (size_t)x0) * 2u;
    const float* p11 = imgRg + ((size_t)y1 * (size_t)w + (size_t)x1) * 2u;
    for (int c = 0; c < 2; c++) {
        float r0 = p00[c] + tx * (p10[c] - p00[c]);
        float r1 = p01[c] + tx * (p11[c] - p01[c]);
        out[c] = r0 + ty * (r1 - r0);
    }
}

static void splineAxisRef(float t, float out[3]) {
    float base = floorf(t);
    float f = t - base;
    float f2 = f * f;
    float g0 = 5.0f + f * (-3.0f + f * (-3.0f + 2.0f * f));
    float w1 = 4.0f + f2 * (-6.0f + 3.0f * f);
    out[0] = base - 0.5f + w1 / g0;
    out[1] = base + 1.5f + f2 * f / (6.0f - g0);
    out[2] = g0 / 6.0f;
}

void depthJbuUpsampleRef(const float* colorRgb, int vidW, int vidH,
                         const float* guideDepthRgba, int dw, int dh,
                         int upW, int upH, float sigmaR, int jbuBox,
                         float* outDepth) {
    if (colorRgb == NULL || guideDepthRgba == NULL || outDepth == NULL
            || vidW <= 0 || vidH <= 0 || dw <= 0 || dh <= 0 || upW <= 0 || upH <= 0) {
        return;
    }
    const float sigmaS = 1.5f;
    const float inv2SigS2 = 1.0f / (2.0f * sigmaS * sigmaS);
    const float inv2SigR2 = 1.0f / (2.0f * sigmaR * sigmaR);
    const float texelX = 1.0f / (float)vidW;
    const float texelY = 1.0f / (float)vidH;
    float boxOffX = 0.0f, boxOffY = 0.0f;
    depthUpsampleBoxOffset(upW, upH, &boxOffX, &boxOffY);
    const float tapLoX = 0.5f * texelX;
    const float tapLoY = 0.5f * texelY;
    const float tapHiX = fmaxf(1.0f - tapLoX, tapLoX);
    const float tapHiY = fmaxf(1.0f - tapLoY, tapLoY);

    for (int y = 0; y < upH; y++) {
        float vy = ((float)y + 0.5f) / (float)upH;
        float lpy = vy * (float)dh - 0.5f;
        int baseY = (int)floorf(lpy);
        for (int x = 0; x < upW; x++) {
            float vx = ((float)x + 0.5f) / (float)upW;
            float lpx = vx * (float)dw - 0.5f;
            int baseX = (int)floorf(lpx);

            float hi[3] = { 0.0f, 0.0f, 0.0f };
            if (jbuBox) {
                for (int k = 0; k < 4; k++) {
                    float ox = ((k & 1) != 0 ? 1.0f : -1.0f) * boxOffX;
                    float oy = ((k & 2) != 0 ? 1.0f : -1.0f) * boxOffY;
                    float tcx = clampfRef(vx + ox, tapLoX, tapHiX);
                    float tcy = clampfRef(vy + oy, tapLoY, tapHiY);
                    float tap[3];
                    sampleBilinearRgb(colorRgb, vidW, vidH, tcx, tcy, tap);
                    hi[0] += tap[0];
                    hi[1] += tap[1];
                    hi[2] += tap[2];
                }
                hi[0] *= 0.25f;
                hi[1] *= 0.25f;
                hi[2] *= 0.25f;
            }
            else {
                sampleBilinearRgb(colorRgb, vidW, vidH, vx, vy, hi);
            }

            float num = 0.0f;
            float den = 0.0f;
            for (int dy = -2; dy <= 2; dy++) {
                int qy = baseY + dy;
                if (qy < 0) qy = 0;
                if (qy >= dh) qy = dh - 1;
                float offY = (float)qy - lpy;
                for (int dx = -2; dx <= 2; dx++) {
                    int qx = baseX + dx;
                    if (qx < 0) qx = 0;
                    if (qx >= dw) qx = dw - 1;
                    float offX = (float)qx - lpx;
                    const float* s = guideDepthRgba + ((size_t)qy * (size_t)dw + (size_t)qx) * 4u;
                    float ws = expf(-(offX * offX + offY * offY) * inv2SigS2);
                    float dr = hi[0] - s[0];
                    float dg = hi[1] - s[1];
                    float db = hi[2] - s[2];
                    float wr = expf(-(dr * dr + dg * dg + db * db) * inv2SigR2);
                    float w = ws * wr;
                    num += w * s[3];
                    den += w;
                }
            }
            float d = num / (den > 1e-6f ? den : 1e-6f);
            outDepth[(size_t)y * (size_t)upW + (size_t)x] = quantizeUnorm8(d);
        }
    }
}

void depthOffsetSearchRef(const float* upDepth, int upW, int upH,
                          float dispTexels, float convergence,
                          float* outOffsetsRg) {
    if (upDepth == NULL || outOffsetsRg == NULL || upW <= 0 || upH <= 0) {
        return;
    }
    int reach = (int)ceilf(fabsf(dispTexels)
            * fmaxf(convergence, 1.0f - convergence)) + 2;
    for (int y = 0; y < upH; y++) {
        const float* row = upDepth + (size_t)y * (size_t)upW;
        for (int x = 0; x < upW; x++) {
            float here = row[x];
            for (int eye = 0; eye < 2; eye++) {
                float disp = (eye == 0) ? dispTexels : -dispTexels;
                float bestD = -1.0f;
                float bestOff = -disp * (here - convergence);
                int xStart = x - reach;
                if (xStart < 0) xStart = 0;
                if (xStart >= upW) xStart = upW - 1;
                float pd = row[xStart];
                float pe = (float)(-reach) + disp * (pd - convergence);
                for (int t = -reach + 1; t <= reach; t++) {
                    int xt = x + t;
                    if (xt < 0) xt = 0;
                    if (xt >= upW) xt = upW - 1;
                    float cd = row[xt];
                    float ce = (float)t + disp * (cd - convergence);
                    float span = ce - pe;
                    if (pe * ce <= 0.0f && fabsf(span) > 1e-6f) {
                        float f = clampfRef(-pe / span, 0.0f, 1.0f);
                        float rd = pd + f * (cd - pd);
                        if (rd > bestD) {
                            bestD = rd;
                            bestOff = (float)(t - 1) + f;
                        }
                    }
                    pd = cd;
                    pe = ce;
                }
                float enc = bestOff / (2.0f * (float)reach) + 0.5f;
                outOffsetsRg[((size_t)y * (size_t)upW + (size_t)x) * 2u + (size_t)eye] =
                        quantizeUnorm8(enc);
            }
        }
    }
}

void depthWarpNewtonRef(const float* colorRgb, int vidW, int vidH,
                        const float* upDepth, const float* offsetsRg,
                        int upW, int upH, float separation, float convergence,
                        int eyeIndex, int depthCubicMode, float* outRgb) {
    if (colorRgb == NULL || upDepth == NULL || offsetsRg == NULL || outRgb == NULL
            || vidW <= 0 || vidH <= 0 || upW <= 0 || upH <= 0) {
        return;
    }
    const float dispTexels = separation * (float)upW;
    const float uDisparity = (eyeIndex == 0) ? separation : -separation;
    const int reach = (int)ceilf(fabsf(dispTexels)
            * fmaxf(convergence, 1.0f - convergence)) + 2;
    const float h = 1.0f / (float)vidW;
    const float actUvMinX = 0.5f / (float)upW;
    const float actUvMaxX = ((float)upW - 0.5f) / (float)upW;
    const float actUvMinY = 0.5f / (float)upH;
    const float actUvMaxY = ((float)upH - 0.5f) / (float)upH;
    const float depthTexelX = 1.0f / (float)upW;
    const float edgeFade = (float)DEPTH_EDGE_FADE_DEFAULT_PX / (float)vidW;
    const float clampLo = 0.5f / (float)vidW;
    const float clampHi = 1.0f - clampLo;

    for (int y = 0; y < vidH; y++) {
        float vy = ((float)y + 0.5f) / (float)vidH;
        float depthRowY0 = 0.0f, depthRowY1 = 0.0f, depthRowW = 0.0f;
        if (depthCubicMode > 0) {
            float sy[3];
            splineAxisRef(vy * (float)upH - 0.5f, sy);
            depthRowY0 = clampfRef(sy[0] / (float)upH, actUvMinY, actUvMaxY);
            depthRowY1 = clampfRef(sy[1] / (float)upH, actUvMinY, actUvMaxY);
            depthRowW = sy[2];
        }
        const float* srcRow = colorRgb + (size_t)y * (size_t)vidW * 3u;
        float* dstRow = outRgb + (size_t)y * (size_t)vidW * 3u;
        for (int x = 0; x < vidW; x++) {
            float vx = ((float)x + 0.5f) / (float)vidW;
            float distEdge = fminf(vx, 1.0f - vx);
            float tEdge = clampfRef(distEdge / fmaxf(edgeFade, 1e-6f), 0.0f, 1.0f);
            float edgeW = tEdge * tEdge * (3.0f - 2.0f * tEdge);
            float disp = edgeW * uDisparity;

            float enc[2];
            sampleBilinearRg(offsetsRg, upW, upH,
                             clampfRef(vx, actUvMinX, actUvMaxX),
                             clampfRef(vy, actUvMinY, actUvMaxY), enc);
            float off = ((eyeIndex == 0) ? enc[0] : enc[1]) - 0.5f;
            float tcx = clampfRef(vx + edgeW * off * 2.0f * (float)reach / (float)upW,
                                  0.0f, 1.0f);

            const int last = 1;
            for (int i = 0; i < 2; i++) {
                float d0;
                if (depthCubicMode >= DEPTH_CUBIC_ALL
                        || (depthCubicMode >= DEPTH_CUBIC_LAST && i == last)) {
                    float sx[3];
                    splineAxisRef(tcx * (float)upW - 0.5f, sx);
                    float hx0 = clampfRef(sx[0] * depthTexelX, actUvMinX, actUvMaxX);
                    float hx1 = clampfRef(sx[1] * depthTexelX, actUvMinX, actUvMaxX);
                    float a00 = sampleBilinearScalar(upDepth, upW, upH, hx0, depthRowY0);
                    float a10 = sampleBilinearScalar(upDepth, upW, upH, hx1, depthRowY0);
                    float a01 = sampleBilinearScalar(upDepth, upW, upH, hx0, depthRowY1);
                    float a11 = sampleBilinearScalar(upDepth, upW, upH, hx1, depthRowY1);
                    float row1 = a11 + sx[2] * (a01 - a11);
                    float row0 = a10 + sx[2] * (a00 - a10);
                    d0 = row1 + depthRowW * (row0 - row1);
                }
                else {
                    d0 = sampleBilinearScalar(upDepth, upW, upH,
                                              clampfRef(tcx, actUvMinX, actUvMaxX),
                                              clampfRef(vy, actUvMinY, actUvMaxY));
                }
                float dm = sampleBilinearScalar(upDepth, upW, upH,
                                                clampfRef(tcx - h, actUvMinX, actUvMaxX),
                                                clampfRef(vy, actUvMinY, actUvMaxY));
                float dp = sampleBilinearScalar(upDepth, upW, upH,
                                                clampfRef(tcx + h, actUvMinX, actUvMaxX),
                                                clampfRef(vy, actUvMinY, actUvMaxY));
                float e = (tcx - vx) + disp * (d0 - convergence);
                float slope = 1.0f + disp * (dp - dm) / (2.0f * h);
                if (fabsf(slope) < 0.25f) {
                    slope = 0.25f;
                }
                tcx = clampfRef(tcx - clampfRef(e / slope, -4.0f * h, 4.0f * h), 0.0f, 1.0f);
            }

            tcx = clampfRef(tcx, clampLo, clampHi);
            depthWarpSampleRowCatmullRom(srcRow, vidW, tcx, clampLo, clampHi,
                                         dstRow + (size_t)x * 3u);
        }
    }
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

void depthGpuRefRemapCrop(DepthGpuRefState* st, float* scratch, int w, int h,
                          DepthCropRect prevCrop, DepthCropRect curCrop) {
    if (st == NULL || scratch == NULL || !st->emaValid || depthCropEqual(prevCrop, curCrop)) {
        return;
    }
    depthTauRemap(st->emaR32f, scratch, w, h, 1, prevCrop, curCrop);
    if (st->subW > 0 && st->subH > 0) {
        depthTauRemap(st->subTau, scratch, st->subW, st->subH, 0, prevCrop, curCrop);
    }
}

void depthGpuRefStep(DepthGpuRefState* st, const float* modelOutput,
                     const unsigned char* guideRgbaBottomUp,
                     int w, int h, float dtSec, float tauSec, float rangeTauSec,
                     int resetTexel, int resetRange,
                     float gamma,
                     int remapping, int rx, int ry,
                     float conv, float kg, float kl,
                     int coneOn,
                     const uint8_t* logoWeightBottomUp,
                     unsigned char* outRgbaBottomUp) {
    if (resetTexel) {
        st->emaValid = 0;
    }
    if (resetRange) {
        st->range.valid = 0;
    }

    int seed = !(tauSec > 0.0f) || !st->emaValid;
    float alpha = seed ? 1.0f : depthTauAlpha(dtSec, tauSec);

    // 1) CPU subsampled EMA + 2/98 percentile + asymmetric range EMA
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

    // 2) GPU Pass 1 (DEPTH_EMA_NORM_FRAGMENT_SRC): R32F EMA + gamma + R16F normalized depth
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
            n = depthApplyGamma(n, gamma);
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

    // 4) Optional wide 33x17 (rx=16, ry=8) separable box low-pass of the remapped
    //    (+ optional cone) depth when the logo mask is active, so masked areas
    //    flatten locally at their own depth instead of pulling toward convergence.
    const float* lowBuf = st->blurB;
    float* logoFlat = NULL;
    if (logoWeightBottomUp != NULL) {
        logoFlat = malloc((size_t)w * (size_t)h * sizeof(float));
        if (logoFlat != NULL) {
            if (!remapping && !coneOn) {
                gpuBlurPassRef(st->normR16f, st->blurA, w, h, DEPTH_LOGO_FLAT_RX, 1);
                gpuBlurPassRef(st->blurA, logoFlat, w, h, DEPTH_LOGO_FLAT_RY, 0);
            }
            else {
                for (int y = 0; y < h; y++) {
                    const float* normRow = st->normR16f + (size_t)y * w;
                    const float* lowRow = lowBuf + (size_t)y * w;
                    float* outRow = logoFlat + (size_t)y * w;
                    for (int x = 0; x < w; x++) {
                        float v;
                        if (coneOn) {
                            float n0 = normRow[x];
                            float best = remapping
                                    ? (conv + kg * (lowRow[x] - conv) + kl * (n0 - lowRow[x])) : n0;
                            if (best < 0.0f) best = 0.0f;
                            if (best > 1.0f) best = 1.0f;
                            for (int t = 1; t <= DEPTH_CONE_RADIUS; t++) {
                                float pen = DEPTH_CONE_SLOPE * (float)t;
                                int xl = x - t < 0 ? 0 : x - t;
                                int xr = x + t >= w ? w - 1 : x + t;
                                float nl = normRow[xl];
                                float vl = remapping
                                        ? (conv + kg * (lowRow[xl] - conv) + kl * (nl - lowRow[xl])) : nl;
                                if (vl < 0.0f) vl = 0.0f;
                                if (vl > 1.0f) vl = 1.0f;
                                float nr = normRow[xr];
                                float vr = remapping
                                        ? (conv + kg * (lowRow[xr] - conv) + kl * (nr - lowRow[xr])) : nr;
                                if (vr < 0.0f) vr = 0.0f;
                                if (vr > 1.0f) vr = 1.0f;
                                if (vl - pen > best) best = vl - pen;
                                if (vr - pen > best) best = vr - pen;
                            }
                            v = best;
                        }
                        else {
                            float n = normRow[x];
                            v = conv + kg * (lowRow[x] - conv) + kl * (n - lowRow[x]);
                        }
                        if (v < 0.0f) v = 0.0f;
                        if (v > 1.0f) v = 1.0f;
                        outRow[x] = depthQuantizeFp16(v);
                    }
                }
                gpuBlurPassRef(logoFlat, st->blurA, w, h, DEPTH_LOGO_FLAT_RX, 1);
                gpuBlurPassRef(st->blurA, logoFlat, w, h, DEPTH_LOGO_FLAT_RY, 0);
            }
        }
    }

    // 5) GPU Final Pass (DEPTH_REMAP_PACK_FRAGMENT_SRC): remap + optional cone + logo mask + pack
    for (int y = 0; y < h; y++) {
        const float* normRow = st->normR16f + (size_t)y * w;
        const float* lowRow = lowBuf + (size_t)y * w;
        const float* flatRow = logoFlat != NULL ? (logoFlat + (size_t)y * w) : NULL;
        const unsigned char* gRow = guideRgbaBottomUp + (size_t)y * w * 4;
        const uint8_t* lwRow = (logoWeightBottomUp != NULL && flatRow != NULL)
                ? (logoWeightBottomUp + (size_t)y * w) : NULL;
        unsigned char* dst = outRgbaBottomUp + (size_t)y * w * 4;
        for (int x = 0; x < w; x++) {
            float v;
            if (coneOn) {
                float n0 = normRow[x];
                float best = remapping
                        ? (conv + kg * (lowRow[x] - conv) + kl * (n0 - lowRow[x])) : n0;
                if (best < 0.0f) best = 0.0f;
                if (best > 1.0f) best = 1.0f;
                for (int t = 1; t <= DEPTH_CONE_RADIUS; t++) {
                    float pen = DEPTH_CONE_SLOPE * (float)t;
                    int xl = x - t < 0 ? 0 : x - t;
                    int xr = x + t >= w ? w - 1 : x + t;
                    float nl = normRow[xl];
                    float vl = remapping
                            ? (conv + kg * (lowRow[xl] - conv) + kl * (nl - lowRow[xl])) : nl;
                    if (vl < 0.0f) vl = 0.0f;
                    if (vl > 1.0f) vl = 1.0f;
                    float nr = normRow[xr];
                    float vr = remapping
                            ? (conv + kg * (lowRow[xr] - conv) + kl * (nr - lowRow[xr])) : nr;
                    if (vr < 0.0f) vr = 0.0f;
                    if (vr > 1.0f) vr = 1.0f;
                    if (vl - pen > best) best = vl - pen;
                    if (vr - pen > best) best = vr - pen;
                }
                v = best;
            }
            else {
                float n = normRow[x];
                v = remapping ? (conv + kg * (lowRow[x] - conv) + kl * (n - lowRow[x])) : n;
            }
            if (v < 0.0f) v = 0.0f;
            if (v > 1.0f) v = 1.0f;
            if (lwRow != NULL) {
                float lw = (float)lwRow[x] * (1.0f / 255.0f);
                v = v + (flatRow[x] - v) * lw;
            }
            dst[x * 4 + 0] = gRow[x * 4 + 0];
            dst[x * 4 + 1] = gRow[x * 4 + 1];
            dst[x * 4 + 2] = gRow[x * 4 + 2];
            dst[x * 4 + 3] = (unsigned char)(v * 255.0f + 0.5f);
        }
    }
    free(logoFlat);
}

void depthSepClampInit(DepthSepClamp* s) {
    if (s == NULL) {
        return;
    }
    s->current = 0.0f;
    s->initialized = 0;
    s->easing = 0;
}

const char* depthSepClampReasonName(int reason) {
    switch (reason) {
        case DEPTH_SEP_CLAMP_DIVERGENCE: return "divergence";
        case DEPTH_SEP_CLAMP_ANGLE:      return "angle";
        case DEPTH_SEP_CLAMP_BOTH:       return "divergence+angle";
        default:                         return "none";
    }
}

int depthSepChangeVisible(float prevSep, float newSep, int eyeWidthPx) {
    if (!isfinite(prevSep) || !isfinite(newSep) || eyeWidthPx <= 0) {
        return 0;
    }
    return fabsf(newSep - prevSep) * 2.0f * (float)eyeWidthPx > 0.25f ? 1 : 0;
}

float depthComputeSafeSeparation(float reqSep, float conv, float widthM,
                                 float distM, float ipdM,
                                 int* outClamped, int* outReason,
                                 float* outPFarM, float* outPNearM) {
    if (outClamped != NULL) *outClamped = 0;
    if (outReason != NULL) *outReason = DEPTH_SEP_CLAMP_NONE;
    if (outPFarM != NULL) *outPFarM = 0.0f;
    if (outPNearM != NULL) *outPNearM = 0.0f;
    if (!isfinite(reqSep) || reqSep <= 0.0f) {
        return 0.0f;
    }
    float c = isfinite(conv) ? conv : 0.5f;
    if (c < 0.0f) c = 0.0f;
    if (c > 1.0f) c = 1.0f;

    if (!isfinite(widthM) || widthM <= 1e-4f || !isfinite(distM) || distM <= 1e-4f) {
        return reqSep;
    }
    float ipd = (isfinite(ipdM) && ipdM >= DEPTH_IPD_MIN_M && ipdM <= DEPTH_IPD_MAX_M)
            ? ipdM : DEPTH_DEFAULT_IPD_M;

    float cap = reqSep;
    int hasDivCap = 0;
    float divCap = reqSep;
    // Divergence guard: uncrossed far parallax pFar = 2 * sep * c * W <= 0.85 * e
    if (c > 1e-4f) {
        divCap = (DEPTH_DIVERGENCE_IPD_FRAC * ipd) / (2.0f * c * widthM);
        hasDivCap = 1;
        if (divCap < cap) {
            cap = divCap;
        }
    }
    // Angular disparity budget: max(pFar, pNear) / D <= thetaMax (1.0 deg)
    int hasAngCap = 0;
    float angCap = reqSep;
    float maxC = c > (1.0f - c) ? c : (1.0f - c);
    if (maxC > 1e-4f) {
        const float thetaMaxRad = DEPTH_MAX_DISPARITY_DEG * ((float)M_PI / 180.0f);
        angCap = (thetaMaxRad * distM) / (2.0f * maxC * widthM);
        hasAngCap = 1;
        if (angCap < cap) {
            cap = angCap;
        }
    }
    if (cap < 0.0f) {
        cap = 0.0f;
    }
    int isClamped = (cap < reqSep - 1e-6f) ? 1 : 0;
    int reason = DEPTH_SEP_CLAMP_NONE;
    if (isClamped) {
        int divHit = hasDivCap && (divCap <= cap + 1e-5f);
        int angHit = hasAngCap && (angCap <= cap + 1e-5f);
        if (divHit && angHit) {
            reason = DEPTH_SEP_CLAMP_BOTH;
        }
        else if (divHit) {
            reason = DEPTH_SEP_CLAMP_DIVERGENCE;
        }
        else if (angHit) {
            reason = DEPTH_SEP_CLAMP_ANGLE;
        }
    }
    if (outClamped != NULL) {
        *outClamped = isClamped;
    }
    if (outReason != NULL) {
        *outReason = reason;
    }
    if (outPFarM != NULL) {
        *outPFarM = 2.0f * cap * c * widthM;
    }
    if (outPNearM != NULL) {
        *outPNearM = 2.0f * cap * (1.0f - c) * widthM;
    }
    return cap;
}

float depthSepClampStep(DepthSepClamp* s, float reqSep, float conv,
                        float widthM, float distM, float ipdM,
                        float dtSec, int enabled,
                        int* outClamped, int* outReason, float* outTarget,
                        float* outPFarM, float* outPNearM) {
    float req = (isfinite(reqSep) && reqSep > 0.0f) ? reqSep : 0.0f;
    int clamped = 0;
    int reason = DEPTH_SEP_CLAMP_NONE;
    float pFar = 0.0f, pNear = 0.0f;
    float target = req;
    if (enabled) {
        target = depthComputeSafeSeparation(req, conv, widthM, distM, ipdM,
                                            &clamped, &reason, &pFar, &pNear);
    }
    else {
        float c = isfinite(conv) ? conv : 0.5f;
        if (c < 0.0f) c = 0.0f;
        if (c > 1.0f) c = 1.0f;
        if (isfinite(widthM) && widthM > 0.0f) {
            pFar = 2.0f * req * c * widthM;
            pNear = 2.0f * req * (1.0f - c) * widthM;
        }
    }
    if (outClamped != NULL) *outClamped = clamped;
    if (outReason != NULL) *outReason = reason;
    if (outTarget != NULL) *outTarget = target;
    if (outPFarM != NULL) *outPFarM = pFar;
    if (outPNearM != NULL) *outPNearM = pNear;

    if (s == NULL) {
        return target;
    }
    if (!enabled || !s->initialized) {
        s->current = target;
        s->initialized = 1;
        s->easing = clamped ? 1 : 0;
        return s->current;
    }
    if (!clamped) {
        // S3(a): No smoothing when the clamp is inactive (or when the user drags
        // the slider down below the current clamped value) so slider drags never lag.
        // Only ease upward when releasing from an active clamp.
        if (!s->easing || target <= s->current) {
            s->current = target;
            s->easing = 0;
            return s->current;
        }
    }
    else {
        // If previously unclamped and user dragged the slider up into the cap,
        // snap crisply to the cap rather than lagging behind the slider; smooth
        // only when the clamp limit itself drops below current or moves while active.
        if (!s->easing && target >= s->current) {
            s->current = target;
            s->easing = 1;
            return s->current;
        }
        s->easing = 1;
    }
    if (isfinite(dtSec) && dtSec > 0.0f) {
        float dt = dtSec > 0.5f ? 0.5f : dtSec;
        float alpha = 1.0f - expf(-dt / DEPTH_SEP_CLAMP_TAU_S);
        s->current += alpha * (target - s->current);
        if (fabsf(target - s->current) <= 1e-5f) {
            s->current = target;
            if (!clamped) {
                s->easing = 0;
            }
        }
    }
    return s->current;
}

int depthParseLayerSamplingKnob(const char* value) {
    if (value == NULL || value[0] == '\0' || strcmp(value, "auto") == 0) {
        return LAYER_SAMPLING_AUTO;
    }
    if (strcmp(value, "super") == 0) {
        return LAYER_SAMPLING_SUPER;
    }
    if (strcmp(value, "sharp") == 0) {
        return LAYER_SAMPLING_SHARP;
    }
    if (strcmp(value, "none") == 0) {
        return LAYER_SAMPLING_NONE;
    }
    return LAYER_SAMPLING_AUTO;
}

const char* depthLayerSamplingName(int mode) {
    switch (mode) {
        case LAYER_SAMPLING_SUPER: return "super";
        case LAYER_SAMPLING_SHARP: return "sharp";
        case LAYER_SAMPLING_NONE:  return "none";
        default:                   return "auto";
    }
}
