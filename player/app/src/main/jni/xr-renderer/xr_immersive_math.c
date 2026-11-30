#include "xr_immersive_math.h"

#include <math.h>
#include <stddef.h>

#define IMM_PI 3.14159265358979323846f

int immersiveProjectionValid(int projection) {
    return projection == IMMERSIVE_PROJ_180 || projection == IMMERSIVE_PROJ_360;
}

ImmersiveRect immersiveEyeRect(int layout, int eye, int eyeSwap) {
    ImmersiveRect r = { 0.0f, 0.0f, 1.0f, 1.0f };
    int e = eye != 0 ? 1 : 0;
    if (eyeSwap) {
        e = 1 - e;
    }
    if (layout == IMMERSIVE_LAYOUT_SBS) {
        r.s0 = e == 0 ? 0.0f : 0.5f;
        r.sw = 0.5f;
    }
    else if (layout == IMMERSIVE_LAYOUT_OU) {
        // The left eye is the top half, which is the upper half of t
        r.t0 = e == 0 ? 0.5f : 0.0f;
        r.th = 0.5f;
    }
    return r;
}

float immersiveHalfSpan(int projection) {
    return projection == IMMERSIVE_PROJ_360 ? IMM_PI : 0.5f * IMM_PI;
}

int immersiveDirToUv(int projection, float dx, float dy, float dz, float* u, float* v) {
    float len = sqrtf(dx * dx + dy * dy + dz * dz);
    if (!(len > 0.0f)) {
        *u = 0.5f;
        *v = 0.5f;
        return 0;
    }
    float y = dy / len;
    if (y > 1.0f) y = 1.0f;
    if (y < -1.0f) y = -1.0f;
    // Longitude 0 straight ahead (-Z), growing to the right (+X)
    float lon = atan2f(dx, -dz);
    float lat = asinf(y);
    float half = immersiveHalfSpan(projection);
    float uu = 0.5f + 0.5f * lon / half;
    int inside = fabsf(lon) <= half + 1e-5f;
    if (uu < 0.0f) uu = 0.0f;
    if (uu > 1.0f) uu = 1.0f;
    *u = uu;
    *v = 0.5f + lat / IMM_PI;
    return inside;
}

int immersiveDirToFrame(int projection, ImmersiveRect rect, float dx, float dy, float dz,
                        float* s, float* t) {
    float u;
    float v;
    int inside = immersiveDirToUv(projection, dx, dy, dz, &u, &v);
    *s = rect.s0 + u * rect.sw;
    *t = rect.t0 + v * rect.th;
    return inside;
}

float immersiveHeadingFromOrientation(float qx, float qy, float qz, float qw) {
    // Where the face points (-Z turned) and where the top of the head points
    // (+Y turned), from the rotation's matrix columns
    float fx = -2.0f * (qx * qz + qy * qw);
    float fy = -2.0f * (qy * qz - qx * qw);
    float fz = -(1.0f - 2.0f * (qx * qx + qy * qy));
    float ux = 2.0f * (qx * qy - qz * qw);
    float uz = 2.0f * (qy * qz + qx * qw);
    // Level, the face's own heading. Pitched, the top of the head leans the
    // way the face points (looking down) or away from it (looking up), by just
    // as much as the face's heading shrinks, so the sum never goes to nothing
    // and turns smoothly through straight up and straight down.
    float hx = fx - fy * ux;
    float hz = fz - fy * uz;
    if (hx * hx + hz * hz < 1e-12f) {
        return 0.0f;
    }
    return atan2f(-hx, -hz);
}

void immersiveYawQuat(float yaw, float out[4]) {
    out[0] = 0.0f;
    out[1] = sinf(0.5f * yaw);
    out[2] = 0.0f;
    out[3] = cosf(0.5f * yaw);
}

void immersiveWorldToSphere(float yaw, const float in[3], float out[3]) {
    float c = cosf(yaw);
    float s = sinf(yaw);
    float x = in[0];
    float z = in[2];
    out[0] = c * x - s * z;
    out[1] = in[1];
    out[2] = s * x + c * z;
}

// Hamilton product a x b, (x, y, z, w)
static void quatMul4(const float a[4], const float b[4], float out[4]) {
    float x = a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1];
    float y = a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0];
    float z = a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3];
    float w = a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2];
    out[0] = x;
    out[1] = y;
    out[2] = z;
    out[3] = w;
}

// A turn of rad about a unit axis
static void quatAxis4(float ax, float ay, float az, float rad, float out[4]) {
    float s = sinf(0.5f * rad);
    out[0] = ax * s;
    out[1] = ay * s;
    out[2] = az * s;
    out[3] = cosf(0.5f * rad);
}

static float clampComfort(float v, float maxAbs) {
    if (!isfinite(v)) {
        return 0.0f;
    }
    if (v > maxAbs) {
        return maxAbs;
    }
    return v < -maxAbs ? -maxAbs : v;
}

void immersiveComfortClamp(ImmersiveComfort* c) {
    if (c == NULL) {
        return;
    }
    c->parallaxDeg = clampComfort(c->parallaxDeg, IMMERSIVE_COMFORT_PARALLAX_MAX_DEG);
    c->verticalDeg = clampComfort(c->verticalDeg, IMMERSIVE_COMFORT_VERTICAL_MAX_DEG);
    c->pitchDeg = clampComfort(c->pitchDeg, IMMERSIVE_COMFORT_PITCH_MAX_DEG);
    c->rollDeg = clampComfort(c->rollDeg, IMMERSIVE_COMFORT_ROLL_MAX_DEG);
}

void immersiveComfortQuat(float yaw, const ImmersiveComfort* c, int eye, int stereo,
                          float out[4]) {
    immersiveYawQuat(yaw, out);
    if (c == NULL) {
        return;
    }
    ImmersiveComfort k = *c;
    immersiveComfortClamp(&k);
    const float deg = IMM_PI / 180.0f;
    float q[4];
    // Raised about +X (the middle goes up), then levelled about the line of
    // sight: +Z turns it counter-clockwise to a viewer looking down -Z, so
    // clockwise is the negative turn
    if (k.pitchDeg != 0.0f) {
        quatAxis4(1.0f, 0.0f, 0.0f, k.pitchDeg * deg, q);
        quatMul4(out, q, out);
    }
    if (k.rollDeg != 0.0f) {
        quatAxis4(0.0f, 0.0f, 1.0f, -k.rollDeg * deg, q);
        quatMul4(out, q, out);
    }
    if (!stereo) {
        return;
    }
    // Apart: the left eye's picture to the left (+Y moves the middle left),
    // the right's to the right. Up: the right eye's up, the left's down.
    float side = eye == 0 ? 1.0f : -1.0f;
    if (k.parallaxDeg != 0.0f) {
        quatAxis4(0.0f, 1.0f, 0.0f, side * 0.5f * k.parallaxDeg * deg, q);
        quatMul4(out, q, out);
    }
    if (k.verticalDeg != 0.0f) {
        quatAxis4(1.0f, 0.0f, 0.0f, -side * 0.5f * k.verticalDeg * deg, q);
        quatMul4(out, q, out);
    }
}

void immersiveQuatRotateInv(const float q[4], const float in[3], float out[3]) {
    // v' = q* v q, as t = 2 (u x v), v' = v + w t + u x t with u = -q.xyz
    float ux = -q[0];
    float uy = -q[1];
    float uz = -q[2];
    float w = q[3];
    float tx = 2.0f * (uy * in[2] - uz * in[1]);
    float ty = 2.0f * (uz * in[0] - ux * in[2]);
    float tz = 2.0f * (ux * in[1] - uy * in[0]);
    out[0] = in[0] + w * tx + (uy * tz - uz * ty);
    out[1] = in[1] + w * ty + (uz * tx - ux * tz);
    out[2] = in[2] + w * tz + (ux * ty - uy * tx);
}

void immersiveLayerAngles(int projection, float* centralHorizontal, float* upperVertical,
                          float* lowerVertical) {
    if (!immersiveProjectionValid(projection)) {
        *centralHorizontal = 0.0f;
        *upperVertical = 0.0f;
        *lowerVertical = 0.0f;
        return;
    }
    *centralHorizontal = 2.0f * immersiveHalfSpan(projection);
    *upperVertical = 0.5f * IMM_PI;
    *lowerVertical = -0.5f * IMM_PI;
}

void immersiveChainEyeTexels(int layout, int eye, int eyeSwap, int frameW, int frameH,
                             int inset, int* x, int* y, int* w, int* h) {
    int rx = 0;
    int ry = 0;
    int rw = frameW;
    int rh = frameH;
    int e = (eye != 0) != (eyeSwap != 0) ? 1 : 0;
    if (layout == IMMERSIVE_LAYOUT_SBS) {
        int half = frameW / 2;
        rx = e == 0 ? 0 : half;
        rw = e == 0 ? half : frameW - half;
        if (inset > 0 && rw > 2 * inset) {
            rx += inset;
            rw -= 2 * inset;
        }
    }
    else if (layout == IMMERSIVE_LAYOUT_OU) {
        // The left eye is the top half, the upper rows
        int half = frameH / 2;
        ry = e == 0 ? half : 0;
        rh = e == 0 ? frameH - half : half;
        if (inset > 0 && rh > 2 * inset) {
            ry += inset;
            rh -= 2 * inset;
        }
    }
    *x = rx;
    *y = ry;
    *w = rw;
    *h = rh;
}

float immersiveWrapAngle(float a) {
    if (!isfinite(a)) {
        return 0.0f;
    }
    float twoPi = 2.0f * IMM_PI;
    a = fmodf(a, twoPi);
    if (a > IMM_PI) {
        a -= twoPi;
    }
    else if (a <= -IMM_PI) {
        a += twoPi;
    }
    return a;
}

float immersiveRecentredYaw(float headYaw, float spaceYaw) {
    return immersiveWrapAngle(headYaw - spaceYaw);
}

float immersivePanelDistClamp(float distM) {
    if (!isfinite(distM) || !(distM > 0.0f)) {
        return IMMERSIVE_PANEL_DIST_M;
    }
    if (distM < IMMERSIVE_PANEL_DIST_MIN_M) {
        return IMMERSIVE_PANEL_DIST_MIN_M;
    }
    return distM > IMMERSIVE_PANEL_DIST_MAX_M ? IMMERSIVE_PANEL_DIST_MAX_M : distM;
}

float immersivePanelWidthM(float distM) {
    return 2.0f * distM * tanf(0.5f * IMMERSIVE_PANEL_FOV_DEG * (IMM_PI / 180.0f));
}

void immersivePanelPlace(float yaw, float distM, const float anchor[3], float pos[3],
                         float quat[4]) {
    // -Z turned by yaw about +Y
    pos[0] = anchor[0] - sinf(yaw) * distM;
    pos[1] = anchor[1];
    pos[2] = anchor[2] - cosf(yaw) * distM;
    // A panel's face is its +Z, so the same turn faces it back at the anchor
    immersiveYawQuat(yaw, quat);
}

void immersivePanelPlacePitched(float yaw, float pitchRad, float distM, const float anchor[3],
                                float pos[3], float quat[4]) {
    if (!isfinite(pitchRad)) {
        pitchRad = 0.0f;
    }
    float cp = cosf(pitchRad);
    float sp = sinf(pitchRad);
    // -Z raised by pitch about +X, then turned by yaw about +Y
    pos[0] = anchor[0] - sinf(yaw) * cp * distM;
    pos[1] = anchor[1] + sp * distM;
    pos[2] = anchor[2] - cosf(yaw) * cp * distM;
    // Facing back at the anchor: the yaw, then the raise, and never a roll,
    // so the lines of the subtitles stay level
    float y[4];
    float p[4];
    immersiveYawQuat(yaw, y);
    quatAxis4(1.0f, 0.0f, 0.0f, pitchRad, p);
    quatMul4(y, p, quat);
}

float immersiveHeadUiWidthM(float baseWidthM, float baseDistM, float distM) {
    if (!(baseDistM > 0.0f) || !(distM > 0.0f)) {
        return baseWidthM;
    }
    return baseWidthM * (distM / baseDistM);
}

void immersiveUiReset(ImmersiveUiState* st) {
    st->lookingAtPalette = 0;
    st->paletteInUse = 0;
    st->paletteAimed = 0;
}

int immersiveUiStep(ImmersiveUiState* st, const ImmersiveUiIn* in) {
    int gazeKnown = in->paletteGazeDeg >= 0.0f;
    // The look only counts while there is a palette to look at, and starts
    // over each time it shows
    if (!in->paletteShown || !gazeKnown) {
        st->lookingAtPalette = 0;
    }
    else if (st->lookingAtPalette) {
        st->lookingAtPalette = in->paletteGazeDeg <= IMMERSIVE_PALETTE_LOOK_EXIT_DEG;
    }
    else {
        st->lookingAtPalette = in->paletteGazeDeg <= IMMERSIVE_PALETTE_LOOK_ENTER_DEG;
    }
    // Pinned, or up on a tracked hand, it is there to be used only while it
    // is in the gaze's way, the angle it is culled past on the hand
    int heldInView = (in->palettePinned || in->paletteHandMode) && gazeKnown
            && in->paletteGazeDeg <= IMMERSIVE_PALETTE_HELD_LOOK_DEG;
    // A drag carries on wherever the palette has got to; the rest need it shown
    st->paletteAimed = (in->paletteDragging || (in->paletteShown && in->paletteHovered)) ? 1 : 0;
    st->paletteInUse = (st->paletteAimed
            || (in->paletteShown && (st->lookingAtPalette || heldInView))) ? 1 : 0;
    return (in->transportShown || in->modalOpen || in->grabbing || st->paletteInUse) ? 1 : 0;
}

int immersiveBarShown(int transportShown, int dockFailed) {
    return (transportShown && dockFailed) ? 1 : 0;
}

int immersiveSummonPress(int uiShown, int pressEdge, int pressSwallowed) {
    return (!uiShown && pressEdge && !pressSwallowed) ? 1 : 0;
}

float immersiveDimTarget(int uiShown, int noticeShown) {
    if (uiShown) {
        return IMMERSIVE_DIM_UI;
    }
    return noticeShown ? IMMERSIVE_DIM_NOTICE : 0.0f;
}

float immersiveDimStep(float level, float target, int64_t dtNs) {
    if (!(level >= 0.0f)) {
        level = 0.0f;
    }
    if (level > 1.0f) {
        level = 1.0f;
    }
    if (target < 0.0f) {
        target = 0.0f;
    }
    if (target > 1.0f) {
        target = 1.0f;
    }
    if (dtNs <= 0) {
        return level;
    }
    // Full scale in the rise or the fall time, whichever way it is going
    if (target > level) {
        float step = (float)dtNs / (float)IMMERSIVE_DIM_RISE_NS;
        return level + step >= target ? target : level + step;
    }
    float step = (float)dtNs / (float)IMMERSIVE_DIM_FALL_NS;
    return level - step <= target ? target : level - step;
}

float immersiveDimBrightness(float level) {
    return immersiveDimBrightnessAt(level, IMMERSIVE_DIM_DEPTH);
}

float immersiveDimEncodedScale(float level) {
    return immersiveDimEncodedScaleAt(level, IMMERSIVE_DIM_DEPTH);
}

float immersiveDimQuadScale(float level, int colorScaleSupported) {
    return immersiveDimQuadScaleAt(level, IMMERSIVE_DIM_DEPTH, colorScaleSupported);
}

static float clampDepth(float depth) {
    if (!(depth > 0.0f)) {
        return 0.0f;
    }
    return depth > IMMERSIVE_DIM_DEPTH ? IMMERSIVE_DIM_DEPTH : depth;
}

float immersiveDimBrightnessAt(float level, float depth) {
    if (!(level > 0.0f)) {
        return 1.0f;
    }
    if (level > 1.0f) {
        level = 1.0f;
    }
    return 1.0f - clampDepth(depth) * level;
}

float immersiveDimEncodedScaleAt(float level, float depth) {
    return powf(immersiveDimBrightnessAt(level, depth), 1.0f / IMMERSIVE_DIM_GAMMA);
}

float immersiveDimQuadScaleAt(float level, float depth, int colorScaleSupported) {
    float d = clampDepth(depth);
    if (!(level > 0.0f) || !(d > 0.0f)) {
        return 0.0f;
    }
    if (level > 1.0f) {
        level = 1.0f;
    }
    if (colorScaleSupported) {
        float s = level * d / IMMERSIVE_DIM_DEPTH;
        return s > 1.0f ? 1.0f : s;
    }
    return (level >= IMMERSIVE_DIM_CUT_MIN && d >= 0.5f * IMMERSIVE_DIM_DEPTH) ? 1.0f : 0.0f;
}

float immersiveDimDepthFromPct(int pct) {
    if (pct < 0 || pct > IMMERSIVE_DIM_MAX_PCT) {
        pct = IMMERSIVE_DIM_DEFAULT_PCT;
    }
    return (float)pct / 100.0f;
}

float immersiveDimQuadSizeM(void) {
    return 2.0f * IMMERSIVE_DIM_QUAD_DIST_M
            * tanf(IMMERSIVE_DIM_QUAD_HALF_DEG * (IMM_PI / 180.0f));
}

int pictureHoldStep(PictureHold* h, int held, int newFrame, int64_t nowNs) {
    if (!held) {
        h->sawFrame = 0;
        h->firstFrameNs = 0;
        return 0;
    }
    if (newFrame && !h->sawFrame) {
        h->sawFrame = 1;
        h->firstFrameNs = nowNs;
    }
    return !(h->sawFrame && nowNs - h->firstFrameNs >= PICTURE_HOLD_MAX_NS);
}

#define IMM_FAULT_MASK ((1u << IMMERSIVE_FAULT_WINDOW) - 1u)

static void faultPush(ImmersiveFaultJudge* j, int fault) {
    j->window = ((j->window << 1) | (fault ? 1u : 0u)) & IMM_FAULT_MASK;
}

void immersiveFaultReset(ImmersiveFaultJudge* j) {
    j->window = 0;
    j->probe = 0;
    j->streak = 0;
    for (int i = 0; i < IMMERSIVE_PROBE_BUDGET; i++) {
        j->spentAt[i] = 0;
    }
    j->spentCount = 0;
    j->spentNext = 0;
}

int immersiveFaultProbeWanted(const ImmersiveFaultJudge* j) {
    return j->probe;
}

static int probeBudgetLeft(const ImmersiveFaultJudge* j, int64_t nowNs) {
    if (j->spentCount < IMMERSIVE_PROBE_BUDGET) {
        return 1;
    }
    return nowNs - j->spentAt[j->spentNext] >= IMMERSIVE_PROBE_PERIOD_NS;
}

static void probeBudgetSpend(ImmersiveFaultJudge* j, int64_t nowNs) {
    j->spentAt[j->spentNext] = nowNs;
    j->spentNext = (j->spentNext + 1) % IMMERSIVE_PROBE_BUDGET;
    if (j->spentCount < IMMERSIVE_PROBE_BUDGET) {
        j->spentCount++;
    }
}

int immersiveFaultNote(ImmersiveFaultJudge* j, int frame, int endClass, int64_t nowNs) {
    // A probe asked for lasts the one frame, taken or not
    j->probe = 0;
    if (frame != IMMERSIVE_FRAME_FULL && frame != IMMERSIVE_FRAME_SPHERE_ALONE) {
        // Says nothing of the sphere, and breaks any run of faults
        j->streak = 0;
        return IMMERSIVE_JUDGED_NOTHING;
    }
    int fault = endClass == IMMERSIVE_END_LAYER_FAULT;
    int afterFault = j->streak > 0;
    j->streak = fault ? j->streak + 1 : 0;
    if (frame == IMMERSIVE_FRAME_SPHERE_ALONE) {
        faultPush(j, fault);
        if (immersiveFaultCount(j) >= IMMERSIVE_FAULT_LIMIT) {
            return IMMERSIVE_JUDGED_GIVE_UP;
        }
        return fault ? IMMERSIVE_JUDGED_BLAMED : IMMERSIVE_JUDGED_CLEARED;
    }
    if (!fault) {
        faultPush(j, 0);
        return immersiveFaultCount(j) >= IMMERSIVE_FAULT_LIMIT ? IMMERSIVE_JUDGED_GIVE_UP
                                                                : IMMERSIVE_JUDGED_NOTHING;
    }
    if (afterFault) {
        j->probe = 1;
        return IMMERSIVE_JUDGED_PROBE;
    }
    if (probeBudgetLeft(j, nowNs)) {
        probeBudgetSpend(j, nowNs);
        j->probe = 1;
        return IMMERSIVE_JUDGED_PROBE;
    }
    return IMMERSIVE_JUDGED_LET_GO;
}

int immersiveRecentreClockStart(ImmersiveRecentreClock* c, int64_t changeTime,
                                int64_t predictedDisplayTime) {
    c->pending = 1;
    c->at = changeTime;
    c->lastCounted = predictedDisplayTime;
    if (changeTime <= 0 || changeTime < predictedDisplayTime) {
        // The frame in hand, then the one after it
        c->mode = IMMERSIVE_RECENTRE_BY_FRAME;
        c->framesLeft = 2;
    }
    else {
        c->mode = IMMERSIVE_RECENTRE_BY_TIME;
        c->framesLeft = 0;
    }
    return c->mode;
}

int immersiveRecentreClockStep(ImmersiveRecentreClock* c, int64_t predictedDisplayTime) {
    if (!c->pending) {
        return 0;
    }
    if (c->mode == IMMERSIVE_RECENTRE_BY_FRAME) {
        // A frame counts once, however often it is asked about
        if (predictedDisplayTime > c->lastCounted) {
            c->lastCounted = predictedDisplayTime;
            c->framesLeft--;
        }
        if (c->framesLeft > 0) {
            return 0;
        }
    }
    else if (predictedDisplayTime < c->at) {
        return 0;
    }
    c->pending = 0;
    return 1;
}

int immersiveFaultCount(const ImmersiveFaultJudge* j) {
    uint32_t v = j->window & IMM_FAULT_MASK;
    int n = 0;
    while (v != 0) {
        v &= v - 1u;
        n++;
    }
    return n;
}

void immersiveChainSize(int srcW, int srcH, int maxW, int maxH, int* w, int* h) {
    if (srcW <= 0 || srcH <= 0) {
        *w = 0;
        *h = 0;
        return;
    }
    int capW = maxW > 0 && maxW < IMMERSIVE_CHAIN_MAX ? maxW : IMMERSIVE_CHAIN_MAX;
    int capH = maxH > 0 && maxH < IMMERSIVE_CHAIN_MAX ? maxH : IMMERSIVE_CHAIN_MAX;
    if (srcW <= capW && srcH <= capH) {
        *w = srcW;
        *h = srcH;
        return;
    }
    double scale = (double)capW / (double)srcW;
    if ((double)capH / (double)srcH < scale) {
        scale = (double)capH / (double)srcH;
    }
    int ow = (int)((double)srcW * scale) & ~1;
    int oh = (int)((double)srcH * scale) & ~1;
    *w = ow < 2 ? 2 : ow;
    *h = oh < 2 ? 2 : oh;
}
