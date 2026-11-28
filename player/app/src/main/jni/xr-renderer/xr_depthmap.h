
// CPU filtering of the depth model output: the robust range the map is
// normalised against, the low pass that splits it into overall shape and
// local detail, the averages over time, and the scene cut detector on the
// model input. Plain arrays in and out, so it builds anywhere.

#ifndef XR_DEPTHMAP_H
#define XR_DEPTHMAP_H

#include <math.h>
#include <stdint.h>

#include "xr_shared.h"

// Bins for the percentile search over the model output
#define DEPTH_HIST_BINS 512

// Only finite values count toward the range, so a NaN or an infinity out of
// the model cannot become it
void robustRange(const float* v, int count, float* outLo, float* outHi);

// The narrowest a range starting at lo may be: 1e-6 near zero, and more at
// larger values, so hi - lo never rounds to nothing and one over it stays
// finite
float depthSpanFloor(float lo);

// A model output value as the map reads it: anything not finite reads as lo,
// the far end of the range, rather than going into the smoothing and staying
static inline float depthRead(float v, float lo) {
    return isfinite(v) ? v : lo;
}

// A w by h map, rx and ry the box radius across and down (3 box passes ~ gaussian)
void lowPass(const float* src, float* dst, float* scratch, float* colSums, int w, int h,
             int rx, int ry);

// Single-pass separable box blur (width 2*rx+1, height 2*ry+1, clamp-to-edge).
// src, dst and scratch must not alias.
void depthBoxBlur(const float* src, float* dst, float* scratch, float* colSums,
                  int w, int h, int rx, int ry);

// Whether a depth map of w by h fits: 64 up to DEPTH_TEX_W_MAX by
// DEPTH_TEX_H_MAX, both sides multiples of 8
int depthSizeOk(int w, int h);

// Both averages below step over real time rather than once per map, so they
// settle in the same time whatever rate the model manages. The time since the
// last map counts as at least 1/60 s, so a burst of maps cannot stall them,
// and at most a second, so one map after a pause cannot count for more.
#define DEPTH_TAU_DT_MIN_S (1.0f / 60.0f)
#define DEPTH_TAU_DT_MAX_S 1.0f

// Time constants in milliseconds. The per texel average takes the model's
// flicker off without a lag the eye follows. The range is much slower on
// purpose: it should follow the scene, not the frame, and narrows slower than
// it widens (800 ms widening / 1500 ms narrowing = 1.875x) so a near subject
// entering does not pump the background. The maxima are only for the debug knobs.
#define DEPTH_TAU_DEFAULT_MS 30
#define DEPTH_TAU_MAX_MS 10000
#define DEPTH_RANGE_TAU_DEFAULT_MS 800
#define DEPTH_RANGE_TAU_NARROW_MULT 1.875f
#define DEPTH_RANGE_TAU_MAX_MS 10000

// Compressive depth curve applied after 0..1 normalisation and before quantising,
// blur and remap: n' = pow(n, gamma). Percent knob in [30..100], default 60 (0.6).
#define DEPTH_GAMMA_DEFAULT_PCT 60
#define DEPTH_GAMMA_MIN_PCT 30
#define DEPTH_GAMMA_MAX_PCT 100
#define DEPTH_GAMMA_DEFAULT 0.6f

static inline float depthApplyGamma(float n, float gamma) {
    if (n <= 0.0f) return 0.0f;
    if (n >= 1.0f) return 1.0f;
    return fabsf(gamma - 1.0f) < 1e-4f ? n : powf(n, gamma);
}

// Optional one-sided horizontal slope limit on remapped depth (cone pass, off by
// default behind debug.dreama.depth.cone): d'(x) = max_{|t|<=R} (d(x+t) - slope*|t|).
#define DEPTH_CONE_RADIUS 8
#define DEPTH_CONE_SLOPE 0.08f

void depthConeH(const float* src, float* dst, int w, int h, int radius, float slope);

// How far a texel moves towards the newest map: 1 - exp(-dt / tau) with dt
// held to the limits above, and 1, no averaging, when tau is 0
float depthTauAlpha(float dtSec, float tauSec);

// Each texel of avg a step of alpha towards v, or v itself on a seed. A value
// that is not finite leaves its texel alone, and a texel that is not finite
// takes the next value that is, so one NaN out of the model cannot stay.
void depthTauBlend(float* avg, const float* v, int count, float alpha, int seed);

// The range the map is normalised against, smoothed the same way. A relative
// depth model re-normalises every frame, so without this the whole scene's
// depth breathes with whatever happens to be nearest and furthest in shot,
// which reads as the picture swelling and shrinking on a pan. A confirmed cut
// starts it again rather than waiting it out.
typedef struct {
    float lo, hi;
    int valid;
} DepthRange;

// A step towards this map's lo and hi, or the two taken as they are when the
// range holds nothing yet or tau is 0
void depthRangeStep(DepthRange* r, float lo, float hi, float dtSec, float tauSec);

// One over the span, held to at least depthSpanFloor(lo): the two ends are
// smoothed apart, and a span that rounds to nothing would make every texel of
// the map NaN
float depthRangeScale(const DepthRange* r);

// Scene cuts, found on the model input before the model runs. Each capture is
// boiled down to a grid of box averaged luma and a coarse luma histogram, and
// compared with the captures before it.
#define DEPTH_CUT_GRID 16
#define DEPTH_CUT_BINS 16

typedef struct {
    float grid[DEPTH_CUT_GRID * DEPTH_CUT_GRID];
    float hist[DEPTH_CUT_BINS];
} DepthThumb;

// From a w by h RGB float image, 0..1. An image smaller than the grid on
// either side gives an empty thumb.
void depthThumbMake(DepthThumb* t, const float* rgb, int w, int h);
// Mean absolute difference of the two grids, 0..1
float depthThumbDiff(const DepthThumb* a, const DepthThumb* b);
// Half the L1 distance of the two histograms, 0 the same, 1 no overlap
float depthThumbHistDiff(const DepthThumb* a, const DepthThumb* b);
// Correlation of the two grids, -1..1, and 0 when either is flat, since a
// flat grid has no layout to keep
float depthThumbCorr(const DepthThumb* a, const DepthThumb* b);

// Set from a Quest 3 log of an 81 s film reel with 31 cuts, each gate in the
// middle of the gap between the cuts and the jumps that were not cuts.
//
// A jump is a grid step over 0.06 or a histogram distance over 0.5. Every cut
// stepped the grid by 0.094 or more, and a jump that is not a cut only costs
// one map without the average, so the gates below do the rejecting.
#define DEPTH_CUT_JUMP_DIFF 0.06f
#define DEPTH_CUT_JUMP_HIST 0.50f
// The capture after a cut stays this close to it. A flash jumps back by as
// much as it jumped, which is further.
#define DEPTH_CUT_SAME_DIFF 0.06f
#define DEPTH_CUT_SAME_HIST 0.20f
// The jumps that were not cuts (an exposure pulse, fireworks, a fast zoom)
// kept the layout, the grid correlating 0.725 or more with the one before
// where no cut passed 0.505. They stood out from the steps either side 2.3
// times at most where cuts did 5 times or more. And they carried on the
// motion before them, landing at least 1.23 times as far from the capture two
// back as from the last one, where a cut stays about as far from both.
#define DEPTH_CUT_CORR_MAX 0.60f
#define DEPTH_CUT_STAND_OUT 3.0f
#define DEPTH_CUT_TWO_BACK 1.12f
// A grid whose cells vary by less than this, as a variance, is flat
#define DEPTH_CUT_FLAT 1e-5f

typedef struct {
    DepthThumb last;
    // The capture before the last one
    DepthThumb older;
    // The capture ahead of a jump that waits on the next one to confirm it
    DepthThumb before;
    int haveLast;
    int haveOlder;
    int lastJumped;
    int pending;
    // The last step's grid difference, the step into the capture ahead of
    // the waiting jump, the jump against the capture two back, and the jump
    float lastDiff;
    float settledDiff;
    float twoBackDiff;
    float jumpDiff;
    float jumpHist;
    // The last confirmed cut's correlation, for the log
    float corr;
} DepthCut;

// A capture far from the last one: the per texel average starts again
#define DEPTH_CUT_JUMP 1
// The capture after a jump stayed with the new picture, and the jump changed
// the layout, stood out from the steps around it and did not carry on the
// motion before it: the range starts again as well
#define DEPTH_CUT_CONFIRMED 2

// Takes the next capture's thumb and says what it was, as the flags above.
// On a confirmed cut diff and hist are the jump's, otherwise this step's.
int depthCutStep(DepthCut* c, const DepthThumb* t, float* diff, float* hist);

// Forgets every capture, so the next one only seeds the detector
static inline void depthCutClear(DepthCut* c) {
    c->haveLast = 0;
    c->haveOlder = 0;
    c->lastJumped = 0;
    c->pending = 0;
}

// What a capture's cut check asks of the map made from it: the per texel
// average and the range started again
#define DEPTH_RESET_TEXEL 1
#define DEPTH_RESET_RANGE 2

// The resets a depthCutStep result asks for: a jump starts the per texel
// average again, and a confirmed cut the range as well
static inline int depthCutResets(int cut) {
    return ((cut & DEPTH_CUT_JUMP) ? DEPTH_RESET_TEXEL : 0)
            | ((cut & DEPTH_CUT_CONFIRMED) ? DEPTH_RESET_RANGE : 0);
}

// The resets waiting on their maps, one set per pair of staging. A capture is
// checked as soon as it is read back, often before the map from the capture
// ahead of it has gone up, so each pair keeps its own until its map does. A
// capture that makes no map hands its resets on to the next map that is made,
// since the picture it saw is the one that carries on.
typedef struct {
    int pair[DEPTH_PAIRS];
    int carry;
} DepthResets;

// What the check on the capture now in this pair found, as the flags above
void depthResetsSet(DepthResets* r, int pair, int flags);
// The resets due at the map made from this pair, handed over and forgotten
int depthResetsTake(DepthResets* r, int pair);
// This pair's capture made no map, so its resets go to the next one made
void depthResetsDrop(DepthResets* r, int pair);

// Black-bar cropping for the depth model: conservative fine-resolution detector
// (measured at model-input resolution, e.g. 512x288) completely independent of
// ambilight. A bar edge must be near-black (max channel < 0.03), low variance
// along its length, symmetric (top~bottom / left~right), and show a sharp luma
// step into the active picture; dark frames (candidate active picture mean < 0.08,
// excluding candidate bars) never adopt. New bars adopt only after the minimum
// observed bar over >= 1.0 s of non-dark frames remains positive (tolerating up
// to 20% failed samples), with ~200 ms smooth transition and EMA remapping (no
// hard reset). Picture content expanding across an adopted boundary shrinks it
// quickly (within 2 samples) using a Schmitt hysteresis band [0.03, 0.045], and
// if the adopted bar region itself stops qualifying as a bar across >= 1.0 s of
// non-dark frames, a slow release cross-fades down to the window's minimum.
#define DEPTH_CROP_EDGE_LEFT 0
#define DEPTH_CROP_EDGE_RIGHT 1
#define DEPTH_CROP_EDGE_BOTTOM 2
#define DEPTH_CROP_EDGE_TOP 3
#define DEPTH_CROP_EDGES 4

#define DEPTH_BAR_ENTER_MAX 0.03f
#define DEPTH_BAR_HOLD_MAX 0.045f
#define DEPTH_BAR_ENTER_VAR 0.0001f
#define DEPTH_BAR_HOLD_VAR 0.00025f
#define DEPTH_BAR_FRAME_LUMA_MIN 0.08f
#define DEPTH_BAR_BOUNDARY_STEP 0.06f
#define DEPTH_BAR_MAX_FRAC 0.30f
// Tolerate isolated bright content inside a bar (hard-subbed subtitles, corner
// logos, timecodes) as long as clean black rows separate it from the picture
// edge, each row still has >= 25% black margin, and >= 60% of the bar region is black.
#define DEPTH_BAR_ROW_DARK_MIN 0.25f
#define DEPTH_BAR_REGION_DARK_MIN 0.60f
// Elevated non-black bar region (enterDarkFrac[0] < 0.50 & enterDarkMean < 0.60)
// triggers slow release only when >= 2% of its pixels exceed DEPTH_BAR_HOLD_MAX
// (holdDarkMean < 0.98), separating dark-margin picture objects from uniform 9/255 drift.
#define DEPTH_BAR_ELEVATED_HOLD_MAX 0.98f

#define DEPTH_CROP_CONFIRM_NS 1000000000LL
#define DEPTH_CROP_FAIL_MAX_PCT 20
#define DEPTH_CROP_CONSEC_FAIL_ABORT 3
#define DEPTH_CROP_SHRINK_SAMPLES 2
#define DEPTH_CROP_FADE_NS 200000000LL
#define DEPTH_BAR_DETECT_PERIOD_NS 125000000LL

// Active picture rectangle in plain quad UV space (x0, y0, w, h), with
// (0, 0, 1, 1) representing the uncropped full frame.
typedef struct {
    float x0, y0, w, h;
} DepthCropRect;

typedef struct {
    int enterBars[DEPTH_CROP_EDGES];
    int holdBars[DEPTH_CROP_EDGES];
    // Per-edge release target evaluated strictly on the adopted bar area [0..applied-1]
    // (independent of active-picture boundary contrast); equals applied[e] while valid.
    int barAreaBars[DEPTH_CROP_EDGES];
    float frameMeanLuma;
    int nonDark;
    int gridW;
    int gridH;
} DepthBarSample;

typedef struct {
    int applied[DEPTH_CROP_EDGES];
    int gridW;
    int gridH;
    // Grow/adopt window: tracks minimum confirmed bar across >= 1.0 s of non-dark
    // frames, tolerating up to 20% isolated failed samples without restarting.
    int growActive;
    int growMin[DEPTH_CROP_EDGES];
    int growSamples;
    int growFailSamples;
    int growConsecFails;
    int64_t growStartNs;
    // Fast shrink: tracks picture content expanding across an adopted edge (2 samples).
    int shrinkStreak;
    int shrinkMin[DEPTH_CROP_EDGES];
    // Slow release: if the adopted bar region itself is no longer a bar across
    // >= 1.0 s of non-dark frames (barAreaBars < applied), cross-fade down to
    // the window's minimum without reacting to dark scenes or boundary sky.
    int releaseActive;
    int releaseMin[DEPTH_CROP_EDGES];
    int releaseSamples;
    int64_t releaseStartNs;
    // Smooth ~200 ms crop cross-fade on growth/slow release so boundaries never pop.
    DepthCropRect targetRect;
    DepthCropRect fadeStartRect;
    int64_t fadeStartNs;
    int fading;
    DepthCropRect rect;
} DepthCropState;

static inline DepthCropRect depthCropFull(void) {
    DepthCropRect r = { 0.0f, 0.0f, 1.0f, 1.0f };
    return r;
}

static inline int depthCropEqual(DepthCropRect a, DepthCropRect b) {
    return fabsf(a.x0 - b.x0) < 1e-6f && fabsf(a.y0 - b.y0) < 1e-6f
            && fabsf(a.w - b.w) < 1e-6f && fabsf(a.h - b.h) < 1e-6f;
}

// Conservative fine-resolution bar detector on a w x h RGBA8 bottom-up frame
// (row 0 = v = 0, row h-1 = v = 1). Measures bars from the picture edge outward,
// ignoring isolated bright content inside a bar (subtitles, logos, timecode)
// when separated from the picture edge by black rows/columns. When applied is
// non-NULL, holdBars checks rows/columns immediately adjacent to applied edges
// so shrink triggers ONLY on genuine aspect-ratio changes.
void depthBarMeasureFine(const unsigned char* rgba, int w, int h,
                         const int applied[DEPTH_CROP_EDGES], DepthBarSample* out);

// Converts bar counts on a gridW x gridH grid into a normalised active rectangle.
DepthCropRect depthCropRectFromBarsWH(const int bars[DEPTH_CROP_EDGES], int gridW, int gridH);

// Initialises / resets crop state immediately to no-crop (0,0,1,1).
void depthCropInit(DepthCropState* s);
void depthCropReset(DepthCropState* s);

// Feeds one conservative bar measurement at timestamp nowNs.
// Returns 1 if the target adopted bar set changed.
int depthCropStepFine(DepthCropState* s, const DepthBarSample* sample, int64_t nowNs);

// Advances any in-progress ~200 ms crop cross-fade to timestamp nowNs.
void depthCropTickFade(DepthCropState* s, int64_t nowNs);

// Remaps an EMA buffer from prevCrop into curCrop (bilinear overlap, NAN on
// newly exposed border texels so they seed cleanly without hard-resetting the interior).
void depthTauRemap(float* emaBuf, float* scratch, int w, int h, int bottomUp,
                   DepthCropRect prevCrop, DepthCropRect curCrop);

// Full-resolution 98th-percentile foreground disparity inside a vertical band of
// a raw top-down model output map (restores full 512x288 sampling density on the
// GPU post-processing path without touching xr_overlay.c), applying the same
// compressive gamma curve as the warped picture.
float overlayHistogram98PercentileRawTopDown(const float* rawTopDown, int w, int h,
                                             float vTopFrac, float vBotFrac,
                                             float fallbackLo, float rangeLo, float rangeScale,
                                             float gamma,
                                             float convergence, float separation,
                                             float screenFovDeg);

// Returns 1 if full-frame UV (u, v) lies inside the active rectangle r.
int depthCropContains(DepthCropRect r, float u, float v);

// Maps full-frame UV to cropped active-picture UV [0..1]^2 and back.
void depthCropFullToActive(DepthCropRect r, float fullU, float fullV, float* outU, float* outV);
void depthCropActiveToFull(DepthCropRect r, float actU, float actV, float* outU, float* outV);

// Maps a full-frame top-down vertical band [vTopFrac, vBotFrac] (0 = top, 1 = bottom)
// onto the active cropped depth map's top-down vertical coordinates. Returns 0 if the
// band lies completely inside black bars (no overlap with the active picture).
int depthCropMapOverlayBand(DepthCropRect r, float vTopFrac, float vBotFrac,
                            float* outTopFrac, float* outBotFrac);

// Exact active texel index bounds [minX..maxX] x [minY..maxY] in a w x h full-frame
// texture (upsample / offset map), matching the GPU shaders so active sampling never
// touches bar texels.
void depthCropTexelBounds(DepthCropRect r, int w, int h,
                          int* outMinX, int* outMaxX, int* outMinY, int* outMaxY);

// Host-side reference matching the warp/upsample cropped depth read: returns exact
// convergence (zero disparity) outside r, and bilinearly samples activeDepth strictly
// inside r with zero bar bleeding.
float depthCropEvalDepth(const float* activeDepth, int dw, int dh, DepthCropRect r,
                         float fullU, float fullV, float convergence);

// 2nd/98th percentile over finite texels inside active rect r of a full-frame map,
// ignoring black bar regions.
void robustRangeCropped(const float* fullMap, int w, int h, DepthCropRect r,
                        float* outLo, float* outHi);

// Input conversion: bottom-up RGBA8 PBO pixels -> top-down float32 RGB [0..1].
// Uses ARM NEON row-vectorisation on AArch64 / ARMv7+NEON, scalar elsewhere.
void depthRgbaToRgbFloat(const unsigned char* rgbaBottomUp, float* rgbTopDown, int w, int h);
// Portable scalar reference for unit-test parity verification.
void depthRgbaToRgbFloatScalar(const unsigned char* rgbaBottomUp, float* rgbTopDown, int w, int h);
// Bottom-up RGBA8 guide pixels -> bottom-up uint8 luma [0..255] (Rec.601).
void depthRgbaToLumaU8(const unsigned char* rgbaBottomUp, uint8_t* lumaBottomUp, int w, int h);

// Static overlay (channel logo) detector & mask generator at depth-map resolution.
// Runs once per map on the stage thread in active-picture coordinates with zero
// per-map allocations: EMA (tau 8 s) of luma and per-texel |luma - mean|;
// static = (dev < min(0.35 * median_dev, DEPTH_LOGO_ABS_DEV_MAX))
//          && (max_pool_5(grad_mag(mean)) > 0.06), zeroed within 3 texels of the
// active-picture border; dilate 5 high x 9 wide (ry=2, rx=4 per logo.py), 7x7
// replicate box feather, clamp(feather * 1.5, 0, 1). Disabled (faded over 1 s)
// when raw coverage > 2% or feathered coverage > 5%, when median_dev is below
// DEPTH_LOGO_MED_DEV_FLOOR (static/mostly-static camera), during the first 20 s
// after seek/start/source change, or when paused. Masked texels blend toward a
// wide 33x17 (rx=16, ry=8) separable box low-pass of the remapped depth.
#define DEPTH_LOGO_TAU_SEC 8.0f
#define DEPTH_LOGO_SEED_DEV 0.1f
#define DEPTH_LOGO_DEV_MED_RATIO 0.35f
#define DEPTH_LOGO_ABS_DEV_MAX 0.015f
#define DEPTH_LOGO_EDGE_THRESH 0.06f
#define DEPTH_LOGO_EDGE_POOL_R 2
#define DEPTH_LOGO_BORDER_MARGIN 3
#define DEPTH_LOGO_DILATE_RX 4
#define DEPTH_LOGO_DILATE_RY 2
#define DEPTH_LOGO_FEATHER_R 3
#define DEPTH_LOGO_WEIGHT_GAIN 1.5f
#define DEPTH_LOGO_MAX_COVERAGE 0.02f
#define DEPTH_LOGO_MAX_FEATHER_COVERAGE 0.05f
#define DEPTH_LOGO_WARMUP_SEC 20.0f
#define DEPTH_LOGO_FADE_SEC 1.0f
#define DEPTH_LOGO_MED_DEV_FLOOR 0.015f
#define DEPTH_LOGO_FLAT_RX 16
#define DEPTH_LOGO_FLAT_RY 8

typedef struct {
    int w;
    int h;
    int seeded;
    float elapsedSec;
    float fade;
    int hasLastValid;
    int weightNonZero;
    float* mean;            // w * h, bottom-up GL order, [0..1]
    float* dev;             // w * h, bottom-up GL order, [0..1]
    uint8_t* bufA;          // w * h scratch (edgeH / dilH / featherH)
    uint8_t* bufB;          // w * h scratch (mask / dil)
    uint8_t* lastValid;     // w * h unscaled 0..255 last valid mask
    uint8_t* weight;        // w * h final R8 output 0..255 (scaled by fade)
    uint8_t* rowScratch;    // max(w, h) bytes
    uint8_t* rowFlags;      // h bytes
    uint8_t* dilRowFlags;   // h bytes
} DepthLogoState;

int depthLogoAlloc(DepthLogoState* st, int w, int h);
void depthLogoFree(DepthLogoState* st);
void depthLogoReset(DepthLogoState* st);
void depthLogoRemapCrop(DepthLogoState* st, float* scratch,
                        DepthCropRect prevCrop, DepthCropRect curCrop);
// Steps the detector for one map. Returns 1 if st->weight has any non-zero texel.
int depthLogoStep(DepthLogoState* st, const uint8_t* lumaBottomUp,
                  float dtSec, int enabled, int paused);

// Subsampling stride used on CPU for 2nd/98th percentile statistics and overlay
// foreground histograms on the GPU post-processing path (4 -> 128x72 at 512x288,
// 16x fewer samples, zero GPU readback stall).
#define DEPTH_STATS_STRIDE 4

// Subject-anchored auto-convergence: centre-weighted 85th percentile of
// normalised+curved depth on the stride-4 stats grid in active-picture
// coordinates, filtered per frame on the render thread with a critically damped
// second-order filter (omega = 4 rad/s, slew <= 0.5 depth units/s), snapping on
// range-resetting cuts, first map, seek, and source change.
#define DEPTH_AUTOCONV_CX 0.50f
#define DEPTH_AUTOCONV_CY 0.45f
#define DEPTH_AUTOCONV_SIGMA_X 0.22f
#define DEPTH_AUTOCONV_SIGMA_Y 0.30f
#define DEPTH_AUTOCONV_PCT 0.85f
#define DEPTH_AUTOCONV_OFFSET 0.02f
#define DEPTH_AUTOCONV_BASE_LO 0.30f
#define DEPTH_AUTOCONV_BASE_HI 0.95f
#define DEPTH_AUTOCONV_FINAL_LO 0.05f
#define DEPTH_AUTOCONV_FINAL_HI 0.95f
#define DEPTH_AUTOCONV_OMEGA 4.0f
#define DEPTH_AUTOCONV_SLEW 0.5f
#define DEPTH_AUTOCONV_DT_MAX_S 0.25f
#define DEPTH_AUTOCONV_HIST_BINS 1024
#define DEPTH_AUTOCONV_LOG_NS 5000000000LL
#define DEPTH_EDGE_FADE_DEFAULT_PX 8
#define DEPTH_EDGE_FADE_AUTOCONV_PX 24

typedef struct {
    float cur;
    float vel;
    int initialized;
    // 5-second telemetry window (render thread only)
    int64_t logStartNs;
    int samples;
    int snaps;
    float minVal;
    float maxVal;
    double sumVal;
} DepthAutoConvFilter;

// Stage-thread monotonic snap counter for auto-convergence. Carried with every
// depth slot so a cut or seek snap is never lost when intermediate slots are
// overwritten or skipped before presentation. Seek/reset snaps are tied to
// pair-captured sequence numbers (never pre-seek in-flight frames) and fire on
// the first captured post-seek map plus one extra map to cover a pre-seek OES
// frame that was still latched when the seek fired.
typedef struct {
    uint64_t snapSeq;
    uint32_t lastSeekSeq;
    uint32_t lastNewVideoSeq;
    uint32_t lastAlignResetSeq;
    int postSeekSnapsRemaining;
} DepthAutoConvSnapTracker;

// Cubic B-spline depth read modes in FRAGMENT_SRC (u_depthCubic):
// 0 = off (bilinear), 1 = last Newton step only, 2 = all Newton steps.
#define DEPTH_CUBIC_OFF  0
#define DEPTH_CUBIC_LAST 1
#define DEPTH_CUBIC_ALL  2
#define DEPTH_CUBIC_ALL_MAX_WIDTH 1920

// Default auto-convergence enablement: ON for local playback, OFF for PC streaming
// unless debug.dreama.depth.autoconv=1 is explicitly set.
int depthAutoConvDefaultEnabled(int localMedia);
// Effective side edge fade in pixels: explicit debug override if >= 0, otherwise
// 24 px while auto-convergence is active and 8 px when off.
int depthEffectiveEdgeFadePx(int autoActive, int edgeFadeOverridePx);
// Texture width fed into u_frameWidth for Catmull-Rom warp sampling: aligned
// 2D ring path uses the ring texture's own width; OES path uses the decoder's
// live video width (falling back to startup width).
int depthWarpSourceWidth(int use2D, int alignRingW, int sourceVideoW, int startupVideoW);
// Texture dimensions sampled by the warp and JBU upsample passes: aligned 2D
// ring path uses the ring texture's own dimensions; OES path uses the decoder's
// live cropped video dimensions (falling back to startup dimensions).
void depthWarpSourceSize(int use2D, int alignRingW, int alignRingH,
                         int sourceVideoW, int sourceVideoH,
                         int startupVideoW, int startupVideoH,
                         int* outW, int* outH);
// Computes u_srcTexel = (1/srcW, 1/srcH) for the half-source-texel active-picture
// clamp inside the JBU colour reference pass.
void depthUpsampleSrcTexel(int use2D, int alignRingW, int alignRingH,
                           int sourceVideoW, int sourceVideoH,
                           int startupVideoW, int startupVideoH,
                           float* outTexelX, float* outTexelY);
// Ratio-independent quadrant tap offset for the JBU 4-tap colour box in plain
// UV space: (+-0.25/upsampleW, +-0.25/upsampleH). Identical to +-1/srcSize at
// exact 4x quarter-res, and stays centred on the target texel's quadrants when
// the live source size changes (e.g. adaptive 8x switch).
void depthUpsampleBoxOffset(int upsampleW, int upsampleH,
                            float* outOffX, float* outOffY);
// Auto cubic depth mode by video width: full cubic (2) when <= 1920 wide,
// last-Newton-step cubic (1) for wider frames (e.g. 1440p / 4K).
int depthWarpDepthCubicDefault(int videoWidth);
// Effective cubic depth mode (0/1/2) given explicit override (-1 = auto) and width.
int depthWarpDepthCubicEffective(int overrideMode, int videoWidth);
// Parses debug.dreama.depth.jbubox ("0" -> 0, "1" -> 1, unset/invalid -> defaultVal).
int depthParseJbuBoxKnob(const char* value, int defaultVal);
// Parses debug.dreama.warp.depthcubic ("0" -> 0, "1" -> 1, "2" -> 2,
// unset/"auto"/invalid -> -1 for width-based auto).
int depthParseDepthCubicKnob(const char* value);

void depthAutoConvSnapTrackerInit(DepthAutoConvSnapTracker* t);
uint64_t depthAutoConvSnapTrackerStep(DepthAutoConvSnapTracker* t, int rangeReset,
                                      uint32_t pairSeekSeq, uint32_t pairNewVideoSeq,
                                      uint32_t pairAlignResetSeq);
// Render-thread snap predicate: returns 1 on first map (!initialized) or whenever
// the presented map's monotonic snap counter advances past *lastSeenSnapSeq
// (mapSnapSeq > *lastSeenSnapSeq), updating *lastSeenSnapSeq to mapSnapSeq.
// Falling back to an older map (mapSnapSeq < *lastSeenSnapSeq) never snaps.
int depthAutoConvShouldSnap(const DepthAutoConvFilter* f, uint64_t mapSnapSeq,
                            uint64_t* lastSeenSnapSeq);

// Gaussian centre-weighted 85th percentile of a top-down [0..1] normalised+curved
// depth grid in active-picture coordinates (cx=0.50, cy=0.45, sx=0.22, sy=0.30).
float depthAutoConvSubjectPct(const float* normTopDown, int w, int h);
// Clamped subject base target before user bias: clamp(subjectPct + 0.02, 0.30, 0.95).
float depthAutoConvBaseTarget(float subjectPct);
// Applies user convergence setting bias (userConv - 0.5, so default 0.5 adds 0)
// and clamps final target to [0.05, 0.95].
float depthAutoConvApplyBias(float baseTarget, float userConv);
// Convenience composition: depthAutoConvApplyBias(depthAutoConvBaseTarget(s), userConv).
float depthAutoConvTarget(float subjectPct, float userConv);

void depthAutoConvInit(DepthAutoConvFilter* f, float initialConv);
void depthAutoConvReset(DepthAutoConvFilter* f);
// Advances the critically damped filter (omega=4/s, slew<=0.5/s) toward target.
// Snaps directly to target (vel=0) when !initialized or snap != 0.
float depthAutoConvStep(DepthAutoConvFilter* f, float target, float dtSec, int snap);
// Accumulates 5 s min/mean/max/snaps telemetry; returns 1 when a window closes.
int depthAutoConvRecordTelemetry(DepthAutoConvFilter* f, float conv, int snapped,
                                 int64_t nowNs, float* outMin, float* outMean,
                                 float* outMax, int* outSnaps, int* outSamples);

// GLSL-equivalent C reference for FRAGMENT_SRC's horizontal 4-tap Catmull-Rom
// colour read with per-channel anti-ringing clamp to [min(c1, c2), max(c1, c2)].
void depthWarpCatmullRomWeights(float f, float outW[4]);
void depthWarpSampleRowCatmullRom(const float* rowRgb, int width, float uvX,
                                  float clampLo, float clampHi, float outRgb[3]);

// GLSL-equivalent host C references for UPSAMPLE_FRAGMENT_SRC (JBU with optional
// 4x4 box colour reference), OFFSET_FRAGMENT_SRC (occlusion offset search), and
// FRAGMENT_SRC (2-step Newton warp with bilinear / last-step cubic / all-steps
// cubic B-spline depth reads), quantizing intermediate FBO textures to RGBA8.
void depthJbuUpsampleRef(const float* colorRgb, int vidW, int vidH,
                         const float* guideDepthRgba, int dw, int dh,
                         int upW, int upH, float sigmaR, int jbuBox,
                         float* outDepth);
void depthOffsetSearchRef(const float* upDepth, int upW, int upH,
                          float dispTexels, float convergence,
                          float* outOffsetsRg);
void depthWarpNewtonRef(const float* colorRgb, int vidW, int vidH,
                        const float* upDepth, const float* offsetsRg,
                        int upW, int upH, float separation, float convergence,
                        int eyeIndex, int depthCubicMode, float* outRgb);

// Extracts every stride-th texel on both axes (centred at stride/2) from a w x h
// raw top-down depth map into outSub (dimensions outSubW x outSubH).
void depthSubsampleRaw(const float* raw, int w, int h, int stride,
                       float* outSub, int* outSubW, int* outSubH);

// 2nd/98th percentile computed directly on a strided grid (no scratch allocation).
void robustRangeSubsampled(const float* v, int w, int h, int stride,
                           float* outLo, float* outHi);

// Rounds a float to IEEE-754 binary16 (GL_R16F) precision for host-side reference
// testing of the GPU fragment shader pipeline.
float depthQuantizeFp16(float x);

// Host-side C port of the GPU post-processing shaders (R32F temporal EMA + R16F
// norm + 3x separable paired-bilinear box blur + remap + RGBA8 quantization) plus
// stride-4 subsampled percentile statistics, used to verify parity with the CPU path.
typedef struct {
    float* emaR32f;     // w * h, bottom-up GL order (matches gpuEmaTex)
    int emaValid;
    float* subRaw;      // subW * subH
    float* subTau;      // subW * subH
    int subW, subH;
    DepthRange range;
    float* normR16f;    // w * h, bottom-up GL order
    float* blurA;       // w * h
    float* blurB;       // w * h
} DepthGpuRefState;

void depthGpuRefRemapCrop(DepthGpuRefState* st, float* scratch, int w, int h,
                          DepthCropRect prevCrop, DepthCropRect curCrop);

void depthGpuRefStep(DepthGpuRefState* st, const float* modelOutput,
                     const unsigned char* guideRgbaBottomUp,
                     int w, int h, float dtSec, float tauSec, float rangeTauSec,
                     int resetTexel, int resetRange,
                     float gamma,
                     int remapping, int rx, int ry,
                     float conv, float kg, float kl,
                     int coneOn,
                     const uint8_t* logoWeightBottomUp,
                     unsigned char* outRgbaBottomUp);

// Safe disparity clamping (S4): prevent uncrossed divergence past 0.85 * IPD
// and bound total angular disparity (crossed or uncrossed) to <= 1.0 deg.
// sep is in screen-width fraction units (e.g. 0.006 for slider value 6).
#define DEPTH_DEFAULT_IPD_M         0.063f
#define DEPTH_IPD_MIN_M             0.045f
#define DEPTH_IPD_MAX_M             0.085f
#define DEPTH_DIVERGENCE_IPD_FRAC   0.85f
#define DEPTH_MAX_DISPARITY_DEG     1.0f
// One-pole smoothing time constant (0.10 s -> ~95% settled in 300 ms) so
// resizing the screen never causes a sudden disparity pop.
#define DEPTH_SEP_CLAMP_TAU_S       0.10f

// Limiting reason when safe separation clamp is active
#define DEPTH_SEP_CLAMP_NONE       0
#define DEPTH_SEP_CLAMP_DIVERGENCE 1
#define DEPTH_SEP_CLAMP_ANGLE      2
#define DEPTH_SEP_CLAMP_BOTH       3

typedef struct {
    float current;
    int initialized;
    int easing; // 1 only while smoothing transitions of the clamp limit (never unclamped slider drags)
} DepthSepClamp;

void depthSepClampInit(DepthSepClamp* s);
const char* depthSepClampReasonName(int reason);

// Returns 1 iff the total stereo disparity delta at eyeWidthPx exceeds 0.25 px.
int depthSepChangeVisible(float prevSep, float newSep, int eyeWidthPx);

// Computes instantaneous safe separation:
//   sepEff = min(sep, 0.85*e/(2*c*W), thetaMax*D/(2*max(c,1-c)*W))
// Optionally reports whether clamping engaged, which limit bound it, and the
// resulting max uncrossed (pFar) and crossed (pNear) screen parallax in metres.
float depthComputeSafeSeparation(float reqSep, float conv, float widthM,
                                 float distM, float ipdM,
                                 int* outClamped, int* outReason,
                                 float* outPFarM, float* outPNearM);

// Steps effective separation with ~300 ms smoothing ONLY on clamp-limit
// transitions. When unclamped (and not releasing from a prior clamp), snaps
// immediately to reqSep so slider drags never lag. When enabled == 0, bypasses
// clamping and tracks reqSep immediately.
float depthSepClampStep(DepthSepClamp* s, float reqSep, float conv,
                        float widthM, float distM, float ipdM,
                        float dtSec, int enabled,
                        int* outClamped, int* outReason, float* outTarget,
                        float* outPFarM, float* outPNearM);

// Video layer compositor sampling mode (S5: debug.dreama.layer.sampling).
#define LAYER_SAMPLING_AUTO   0
#define LAYER_SAMPLING_SUPER  1
#define LAYER_SAMPLING_SHARP  2
#define LAYER_SAMPLING_NONE   3

int depthParseLayerSamplingKnob(const char* value);
const char* depthLayerSamplingName(int mode);

#endif
