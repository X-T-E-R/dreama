// Pure C VR Quick Palette geometry, raise-to-show state machine, near-ray
// 1-Euro filter / 60 ms lookback / 32 px release-lock / 4 cm snap band /
// vertical target-centerline snap, ray-hand-only haptics, left-handed discovery,
// hand-tracking palm-up & poke, dragging, and fade/dimming controller
// (ux-spec.md §6.3-§6.5).

#include "xr_palette.h"
#include "xr_layout.h"
#include "xr_screen_ctrl.h"
#include <math.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static float vecLen(Vec3 v) {
    return sqrtf(v.x * v.x + v.y * v.y + v.z * v.z);
}

static float radToDeg(float r) {
    return r * (180.0f / (float)M_PI);
}

static float degToRad(float d) {
    return d * ((float)M_PI / 180.0f);
}

static float quatAngleDeg(XrQuaternionf a, XrQuaternionf b) {
    float dot = fabsf(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w);
    if (dot > 1.0f) {
        dot = 1.0f;
    }
    return radToDeg(2.0f * acosf(dot));
}

// Shortest-arc normalized slerp (falls back to nlerp for tiny angles)
static XrQuaternionf quatSlerp(XrQuaternionf a, XrQuaternionf b, float t) {
    t = clampf(t, 0.0f, 1.0f);
    float dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w;
    if (dot < 0.0f) {
        b.x = -b.x;
        b.y = -b.y;
        b.z = -b.z;
        b.w = -b.w;
        dot = -dot;
    }
    if (dot > 0.9995f) {
        XrQuaternionf r = {
            a.x + (b.x - a.x) * t,
            a.y + (b.y - a.y) * t,
            a.z + (b.z - a.z) * t,
            a.w + (b.w - a.w) * t
        };
        return quatNorm(r);
    }
    float theta0 = acosf(clampf(dot, -1.0f, 1.0f));
    float theta = theta0 * t;
    float sin0 = sinf(theta0);
    float s0 = cosf(theta) - dot * sinf(theta) / sin0;
    float s1 = sinf(theta) / sin0;
    XrQuaternionf r = {
        s0 * a.x + s1 * b.x,
        s0 * a.y + s1 * b.y,
        s0 * a.z + s1 * b.z,
        s0 * a.w + s1 * b.w
    };
    return quatNorm(r);
}

static XrPosef poseLerp(XrPosef a, XrPosef b, float t) {
    // Cubic ease-out per §5.6 motion curve
    t = clampf(t, 0.0f, 1.0f);
    float u = 1.0f - t;
    float eased = 1.0f - u * u * u;
    XrPosef out;
    out.position.x = a.position.x + (b.position.x - a.position.x) * eased;
    out.position.y = a.position.y + (b.position.y - a.position.y) * eased;
    out.position.z = a.position.z + (b.position.z - a.position.z) * eased;
    out.orientation = quatSlerp(a.orientation, b.orientation, eased);
    return out;
}

// Minimum rotation taking unit vector `from` onto unit vector `to`, clamped to maxRad
static XrQuaternionf clampedAlignQuat(Vec3 from, Vec3 to, float maxRad) {
    float dot = clampf(vecDot(from, to), -1.0f, 1.0f);
    float angle = acosf(dot);
    if (angle < 1e-5f) {
        XrQuaternionf id = { 0.0f, 0.0f, 0.0f, 1.0f };
        return id;
    }
    Vec3 axis = vecCross(from, to);
    float len = vecLen(axis);
    if (len < 1e-5f) {
        XrQuaternionf id = { 0.0f, 0.0f, 0.0f, 1.0f };
        return id;
    }
    axis.x /= len;
    axis.y /= len;
    axis.z /= len;
    if (angle > maxRad) {
        angle = maxRad;
    }
    return axisAngleQuat(axis, angle);
}

static void clearLookbackRing(PaletteState* st) {
    st->lookbackHead = 0;
    st->lookbackCount = 0;
}

static void clearPokeLookbackRing(PaletteState* st) {
    st->pokeLookbackHead = 0;
    st->pokeLookbackCount = 0;
}

static void resetNearRayCursorOnly(PaletteState* st) {
    st->nearRayActive = 0;
    st->nearFilterPx.valid = 0;
    st->nearFilterPy.valid = 0;
    clearLookbackRing(st);
    st->hoverZone = PALETTE_HIT_NONE;
    st->hoverIndex = -1;
}

static void resetNearRayState(PaletteState* st) {
    resetNearRayCursorOnly(st);
    st->activeRaySrc = -1;
    st->prevHitOnPanel = 0;
    st->prevTargetZone = PALETTE_HIT_NONE;
    st->prevTargetIndex = -1;
    st->pressLockActive = 0;
    st->pressLockHand = -1;
    st->pokeActive = 0;
    st->pokePressed = 0;
    st->pokeFrontArmed = 0;
    clearPokeLookbackRing(st);
}

void paletteInit(PaletteState* st) {
    memset(st, 0, sizeof(*st));
    st->mount = paletteDefaultMountParams();
    st->raiseToShowEnabled = 1;
    st->currentPose.orientation.w = 1.0f;
    st->pinnedPose.orientation.w = 1.0f;
    st->lpfOrient.w = 1.0f;
    st->fadeOutLastPose.orientation.w = 1.0f;
    st->hoverIndex = -1;
    st->handRowIdx = -1;
    st->prevTargetIndex = -1;
    st->pressLockHand = -1;
    st->activeRaySrc = -1;
}

void paletteSetHand(PaletteState* st, int onRightHand) {
    int want = onRightHand ? 1 : 0;
    if (st->onRightHand != want) {
        st->onRightHand = want;
        st->lpfValid = 0;
        st->motionCount = 0;
        st->motionHead = 0;
        st->mountTrigCount = 0;
        resetNearRayState(st);
    }
}

void paletteSetRaiseToShow(PaletteState* st, int enabled) {
    st->raiseToShowEnabled = enabled ? 1 : 0;
    if (!st->raiseToShowEnabled) {
        st->raiseEnterTracking = 0;
    }
}

void paletteSetDebugPoke(PaletteState* st, int enabled) {
    st->debugPokeEnabled = enabled ? 1 : 0;
    if (!st->debugPokeEnabled) {
        st->pokeActive = 0;
        st->pokePressed = 0;
        st->pokeFrontArmed = 0;
        clearPokeLookbackRing(st);
    }
}

void paletteSetDebugHandRaise(PaletteState* st, int enabled) {
    st->debugHandRaiseEnabled = enabled ? 1 : 0;
    if (!st->debugHandRaiseEnabled) {
        st->raiseEnterTracking = 0;
    }
}

void paletteSetDebugHandPoke(PaletteState* st, int enabled) {
    st->debugHandPokeEnabled = enabled ? 1 : 0;
    if (!st->debugHandPokeEnabled) {
        st->pokeActive = 0;
        st->pokePressed = 0;
        st->pokeFrontArmed = 0;
        clearPokeLookbackRing(st);
    }
}

void paletteClassifyLocationFlags(uint64_t locationFlags, int* outValid, int* outTracked) {
    const uint64_t validMask = PALETTE_LOC_POSITION_VALID_BIT | PALETTE_LOC_ORIENTATION_VALID_BIT;
    const uint64_t trackedMask = PALETTE_LOC_POSITION_TRACKED_BIT | PALETTE_LOC_ORIENTATION_TRACKED_BIT;
    int valid = (locationFlags & validMask) == validMask ? 1 : 0;
    int tracked = valid && ((locationFlags & trackedMask) == trackedMask) ? 1 : 0;
    if (outValid != NULL) *outValid = valid;
    if (outTracked != NULL) *outTracked = tracked;
}

void paletteTrackingLatchReset(PaletteTrackingLatch* latch) {
    if (latch == NULL) {
        return;
    }
    memset(latch, 0, sizeof(*latch));
}

int paletteClassifyLocationFlagsForHand(PaletteTrackingLatch* latch, int hand,
                                        uint64_t locationFlags, int* outValid, int* outTracked) {
    int rawValid = 0;
    int rawTracked = 0;
    paletteClassifyLocationFlags(locationFlags, &rawValid, &rawTracked);
    if (latch == NULL || hand < 0 || hand > 1) {
        if (outValid != NULL) *outValid = rawValid;
        if (outTracked != NULL) *outTracked = rawTracked;
        return PALETTE_TRACK_MODE_NONE;
    }
    if (rawTracked) {
        latch->trackedSeen[hand] = 1;
    }
    int effTracked = latch->trackedSeen[hand] ? rawTracked : rawValid;
    if (outValid != NULL) *outValid = rawValid;
    if (outTracked != NULL) *outTracked = effTracked;
    if (!rawValid) {
        return PALETTE_TRACK_MODE_NONE;
    }
    int mode = latch->trackedSeen[hand]
            ? PALETTE_TRACK_MODE_TRACKED_BIT
            : PALETTE_TRACK_MODE_VALID_ONLY;
    if (latch->modeLogged[hand] != mode) {
        latch->modeLogged[hand] = mode;
        return mode;
    }
    return PALETTE_TRACK_MODE_NONE;
}

int paletteIsHandLogicallyShown(const PaletteState* st) {
    if (st == NULL) {
        return 0;
    }
    return (st->open && !st->pinned && st->poseValid && st->lastWantVisible) ? 1 : 0;
}

float paletteNearBeamAlongAlpha(float along01) {
    float a = clampf(along01, 0.0f, 1.0f);
    // Short 8% soft ramp-in at controller aim origin, then smooth fade down to 10% at panel tip (§6.3)
    float originFade = a < 0.08f ? (a / 0.08f) : 1.0f;
    float tipFade = 1.0f - (1.0f - PALETTE_NEAR_BEAM_TIP_ALPHA) * a;
    return originFade * tipFade;
}

void paletteFillNearBeamStripRgba(unsigned char* outRgba, int width, int height) {
    if (outRgba == NULL || width <= 0 || height <= 0) {
        return;
    }
    const float halfH = (float)height * 0.5f;
    for (int y = 0; y < height; y++) {
        // Strictly Y-symmetric Gaussian cross-section: pixel(x, y) == pixel(x, height - 1 - y)
        float r = fabsf(((float)y + 0.5f) - halfH) / halfH;
        float t = r * 3.2f;
        float crossFade = expf(-t * t);
        for (int x = 0; x < width; x++) {
            // Hand-to-tip longitudinal fade strictly along +X (x=0 -> -width/2 hand, x=W-1 -> +width/2 tip)
            float along = ((float)x + 0.5f) / (float)width;
            float a = crossFade * paletteNearBeamAlongAlpha(along);
            unsigned char lit = (unsigned char)(a * 255.0f + 0.5f);
            unsigned char* p = outRgba + ((y * width) + x) * 4;
            p[0] = lit;
            p[1] = lit;
            p[2] = lit;
            p[3] = lit;
        }
    }
}

void paletteBuildNearBeamQuad(Vec3 start, Vec3 end, Vec3 head, float beamWidth,
                              XrPosef* outPose, float* outQuadW, float* outQuadH) {
    Vec3 along = vecSub(end, start);
    float length = vecLen(along);
    Vec3 mid = { (start.x + end.x) * 0.5f, (start.y + end.y) * 0.5f, (start.z + end.z) * 0.5f };
    Vec3 quadX = length > 1e-6f ? vecNorm(along) : (Vec3){ 1.0f, 0.0f, 0.0f };
    Vec3 toHead = vecNorm(vecSub(head, mid));
    Vec3 quadY = vecCross(toHead, quadX);
    if (vecLen(quadY) < 0.15f) {
        Vec3 up = { 0.0f, 1.0f, 0.0f };
        quadY = vecCross(up, quadX);
        if (vecLen(quadY) < 0.15f) {
            Vec3 side = { 1.0f, 0.0f, 0.0f };
            quadY = vecCross(side, quadX);
        }
    }
    quadY = vecNorm(quadY);
    Vec3 quadZ = vecCross(quadX, quadY);
    if (outPose != NULL) {
        outPose->orientation = quatFromBasis(quadX, quadY, quadZ);
        outPose->position.x = mid.x;
        outPose->position.y = mid.y;
        outPose->position.z = mid.z;
    }
    if (outQuadW != NULL) {
        *outQuadW = length;
    }
    if (outQuadH != NULL) {
        *outQuadH = beamWidth;
    }
}

void paletteMailboxPostPlaybackStart(PalettePlaybackMailbox* mb) {
    if (mb != NULL) {
        mb->playbackStarted = 1;
    }
}

void paletteMailboxPostMarkEdited(PalettePlaybackMailbox* mb) {
    if (mb != NULL) {
        mb->markEdited = 1;
    }
}

int paletteMailboxDrain(PalettePlaybackMailbox* mb, PaletteState* st, int64_t nowNs) {
    if (mb == NULL || st == NULL) {
        return 0;
    }
    int appliedCooldown = 0;
    if (mb->playbackStarted) {
        mb->playbackStarted = 0;
        paletteOnPlaybackStartOrRecenter(st, nowNs);
        appliedCooldown = 1;
    }
    if (mb->markEdited) {
        mb->markEdited = 0;
        paletteMarkEdited(st, nowNs);
    }
    return appliedCooldown;
}

int paletteMountHand(const PaletteState* st) {
    return st->onRightHand ? 1 : 0;
}

int paletteOpHand(const PaletteState* st) {
    return st->onRightHand ? 0 : 1;
}

int paletteShouldSuppressHand(const PaletteState* st, int hand, int handTracking) {
    if (st == NULL || !st->open || st->pinned || handTracking) {
        return 0;
    }
    // N3 defence-in-depth: never suppress the mount hand while the palette is not visible
    // (e.g. culled by tracking loss or angle); paletteStepSuppressLatch and postFadeClickGuard
    // handle the short post-hide swallow separately.
    if (!st->poseValid || !st->fadeTarget) {
        return 0;
    }
    return hand == paletteMountHand(st) ? 1 : 0;
}

int paletteShouldShowControllers(const PaletteState* st, const PaletteRenderPose* rp) {
    if (st == NULL || rp == NULL) {
        return 0;
    }
    return (st->open && rp->visible && !st->handTrackingMode) ? 1 : 0;
}

int paletteShouldHoldHandPose(const PaletteState* st, const PaletteRenderPose* rp, int hand) {
    if (st == NULL || rp == NULL || !st->open || st->pinned || st->handTrackingMode) {
        return 0;
    }
    if (!rp->visible || !st->poseValid || !st->fadeTarget) {
        return 0;
    }
    return hand == paletteMountHand(st) ? 1 : 0;
}

float paletteCardDistanceToAabb(XrPosef palettePose, float widthM, float heightM, int includeDock,
                                Vec3 aabbLo, Vec3 aabbHi, int gridSteps) {
    if (widthM <= 0.0f || heightM <= 0.0f) {
        return 0.0f;
    }
    if (gridSteps < 2) {
        gridSteps = 2;
    }
    float dockH = includeDock
            ? heightM * ((float)DOCK_TEX_H / (float)PALETTE_TEX_H)
            : 0.0f;
    float yMin = -0.5f * heightM;
    float yMax = 0.5f * heightM + dockH;
    float xMin = -0.5f * widthM;
    float xMax = 0.5f * widthM;

    Vec3 right = quatRotate(palettePose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
    Vec3 up = quatRotate(palettePose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
    Vec3 center = { palettePose.position.x, palettePose.position.y, palettePose.position.z };

    float best = 1e9f;
    for (int iu = 0; iu <= gridSteps; iu++) {
        float lx = xMin + (xMax - xMin) * ((float)iu / (float)gridSteps);
        for (int iv = 0; iv <= gridSteps; iv++) {
            float ly = yMin + (yMax - yMin) * ((float)iv / (float)gridSteps);
            Vec3 p = {
                center.x + right.x * lx + up.x * ly,
                center.y + right.y * lx + up.y * ly,
                center.z + right.z * lx + up.z * ly
            };
            float dx = p.x < aabbLo.x ? (aabbLo.x - p.x) : (p.x > aabbHi.x ? (p.x - aabbHi.x) : 0.0f);
            float dy = p.y < aabbLo.y ? (aabbLo.y - p.y) : (p.y > aabbHi.y ? (p.y - aabbHi.y) : 0.0f);
            float dz = p.z < aabbLo.z ? (aabbLo.z - p.z) : (p.z > aabbHi.z ? (p.z - aabbHi.z) : 0.0f);
            float d = sqrtf(dx * dx + dy * dy + dz * dz);
            if (d < best) {
                best = d;
            }
        }
    }
    return best;
}

XrPosef paletteComputeUprightPose(Vec3 position, Vec3 headPos) {
    Vec3 toHead = vecSub(headPos, position);
    float len = vecLen(toHead);
    Vec3 zAxis;
    if (len < 1e-4f) {
        zAxis.x = 0.0f;
        zAxis.y = 0.0f;
        zAxis.z = 1.0f;
    }
    else {
        zAxis.x = toHead.x / len;
        zAxis.y = toHead.y / len;
        zAxis.z = toHead.z / len;
    }
    // Keep horizontal axis level with world up so pinned palette stands upright
    Vec3 worldUp = { 0.0f, 1.0f, 0.0f };
    Vec3 xAxis = vecCross(worldUp, zAxis);
    if (vecLen(xAxis) < 1e-3f) {
        xAxis.x = 1.0f;
        xAxis.y = 0.0f;
        xAxis.z = 0.0f;
    }
    else {
        xAxis = vecNorm(xAxis);
    }
    Vec3 yAxis = vecNorm(vecCross(zAxis, xAxis));

    XrPosef pose;
    pose.position.x = position.x;
    pose.position.y = position.y;
    pose.position.z = position.z;
    pose.orientation = quatFromBasis(xAxis, yAxis, zAxis);
    return pose;
}

XrPosef paletteComputeBarOpenPose(XrPosef headPose) {
    return paletteComputeBarOpenPoseAt(headPose, PALETTE_PIN_DIST_M);
}

XrPosef paletteComputeBarOpenPoseAt(XrPosef headPose, float distM) {
    // 20 deg below current gaze direction, 0.50 m (or distM) in front of eyes
    if (!(distM > 0.0f)) {
        distM = PALETTE_PIN_DIST_M;
    }
    float dropRad = degToRad(PALETTE_PIN_DROP_DEG);
    Vec3 dirLocal = { 0.0f, -sinf(dropRad), -cosf(dropRad) };
    Vec3 dirWorld = quatRotate(headPose.orientation, dirLocal);
    Vec3 head = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 pos = {
        head.x + dirWorld.x * distM,
        head.y + dirWorld.y * distM,
        head.z + dirWorld.z * distM
    };
    return paletteComputeUprightPose(pos, head);
}

PaletteMountParams paletteDefaultMountParams(void) {
    PaletteMountParams p;
    p.bottomYCm = PALETTE_MOUNT_BOTTOM_Y_CM_DEFAULT;
    p.bottomZCm = PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT;
    p.tiltDeg   = PALETTE_MOUNT_TILT_DEG_DEFAULT;
    p.sizeScale = PALETTE_MOUNT_SCALE_DEFAULT;
    p.xCm       = PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT;
    return p;
}

PaletteMountParams paletteClampMountParams(PaletteMountParams p) {
    PaletteMountParams def = paletteDefaultMountParams();
    p.bottomYCm = isfinite(p.bottomYCm)
            ? clampf(p.bottomYCm, PALETTE_MOUNT_Y_CM_MIN, PALETTE_MOUNT_Y_CM_MAX)
            : def.bottomYCm;
    p.bottomZCm = isfinite(p.bottomZCm)
            ? clampf(p.bottomZCm, PALETTE_MOUNT_Z_CM_MIN, PALETTE_MOUNT_Z_CM_MAX)
            : def.bottomZCm;
    p.tiltDeg = isfinite(p.tiltDeg)
            ? clampf(p.tiltDeg, PALETTE_MOUNT_TILT_DEG_MIN, PALETTE_MOUNT_TILT_DEG_MAX)
            : def.tiltDeg;
    p.sizeScale = isfinite(p.sizeScale)
            ? clampf(p.sizeScale, PALETTE_MOUNT_SCALE_MIN, PALETTE_MOUNT_SCALE_MAX)
            : def.sizeScale;
    p.xCm = isfinite(p.xCm)
            ? clampf(p.xCm, PALETTE_MOUNT_X_CM_MIN, PALETTE_MOUNT_X_CM_MAX)
            : def.xCm;
    return p;
}

static const char* skipMountSpaces(const char* p) {
    while (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n') {
        p++;
    }
    return p;
}

int paletteParseMountParams(const char* str, PaletteMountParams* out) {
    PaletteMountParams def = paletteDefaultMountParams();
    if (out != NULL) {
        *out = def;
    }
    if (str == NULL) {
        return 0;
    }
    const char* p = skipMountSpaces(str);
    if (*p == '\0') {
        return 0;
    }

    float vals[5] = {
        def.bottomYCm, def.bottomZCm, def.tiltDeg, def.sizeScale, def.xCm
    };
    int count = 0;
    while (count < 5) {
        p = skipMountSpaces(p);
        if (*p == '\0') {
            return 0;
        }
        char* end = NULL;
        float v = strtof(p, &end);
        if (end == p || !isfinite(v)) {
            return 0;
        }
        vals[count++] = v;
        p = skipMountSpaces(end);
        if (*p == '\0') {
            break;
        }
        if (*p != ',') {
            return 0;
        }
        p++;
        if (count == 5) {
            return 0;
        }
    }
    if (count < 4) {
        return 0;
    }

    PaletteMountParams parsed;
    parsed.bottomYCm = vals[0];
    parsed.bottomZCm = vals[1];
    parsed.tiltDeg   = vals[2];
    parsed.sizeScale = vals[3];
    parsed.xCm       = (count == 5) ? vals[4] : def.xCm;
    parsed = paletteClampMountParams(parsed);
    if (out != NULL) {
        *out = parsed;
    }
    return 1;
}

void paletteSetMountParams(PaletteState* st, PaletteMountParams params) {
    if (st == NULL) {
        return;
    }
    st->mount = paletteClampMountParams(params);
}

static float effectiveMountScale(const PaletteState* st) {
    if (st == NULL || !isfinite(st->mount.sizeScale) || st->mount.sizeScale <= 0.0f) {
        return PALETTE_MOUNT_SCALE_DEFAULT;
    }
    return clampf(st->mount.sizeScale, PALETTE_MOUNT_SCALE_MIN, PALETTE_MOUNT_SCALE_MAX);
}

// Pinned, the size it was pinned at; flying between the hand and a pin, the
// size on the way; on the hand, its own. Every hit test and the drawing go by
// it (paletteWidthM), so what is pointed at is what is seen.
static float pinnedScale(const PaletteState* st) {
    if (st == NULL) {
        return 1.0f;
    }
    if ((st->animMode == PALETTE_ANIM_TO_PINNED || st->animMode == PALETTE_ANIM_TO_HAND)
            && st->animScale > 0.0f && isfinite(st->animScale)) {
        return st->animScale;
    }
    if (!st->pinned || !(st->pinScale > 0.0f) || !isfinite(st->pinScale)) {
        return 1.0f;
    }
    return st->pinScale;
}

static float easeOutCubic(float t) {
    t = clampf(t, 0.0f, 1.0f);
    float u = 1.0f - t;
    return 1.0f - u * u * u;
}

// A flight begins at the size shown now
static void startScaleFlight(PaletteState* st, float fromScale) {
    st->animFromScale = fromScale > 0.0f && isfinite(fromScale) ? fromScale : 1.0f;
    st->animScale = st->animFromScale;
}

static void stepScaleFlight(PaletteState* st, float toScale, float frac) {
    float to = toScale > 0.0f && isfinite(toScale) ? toScale : 1.0f;
    st->animScale = st->animFromScale + (to - st->animFromScale) * easeOutCubic(frac);
}

float paletteWidthM(const PaletteState* st) {
    return PALETTE_W_M * effectiveMountScale(st) * pinnedScale(st);
}

float paletteHeightM(const PaletteState* st) {
    return PALETTE_H_M * effectiveMountScale(st) * pinnedScale(st);
}

float palettePinDistM(const PaletteState* st) {
    return screenHeadUiDistM(PALETTE_PIN_DIST_M, st != NULL ? st->screenViewDistM : 0.0f);
}

float paletteRaiseDistMaxEnterM(const PaletteState* st) {
    return screenHeadUiDistM(PALETTE_RAISE_DIST_MAX_ENTER_M,
                             st != NULL ? st->screenViewDistM : 0.0f);
}

// The staying limit keeps its margin over the entering one, but not up to the picture:
// it ends at 0.95 of its distance, so the palette goes before it reaches the picture
float paletteRaiseDistMaxExitM(const PaletteState* st) {
    float enter = paletteRaiseDistMaxEnterM(st);
    float d = st != NULL ? st->screenViewDistM : 0.0f;
    float exitM = enter + (PALETTE_RAISE_DIST_MAX_EXIT_M - PALETTE_RAISE_DIST_MAX_ENTER_M);
    if (d > 0.0f && exitM > 0.95f * d) {
        exitM = 0.95f * d;
    }
    if (exitM > PALETTE_RAISE_DIST_MAX_EXIT_M) {
        exitM = PALETTE_RAISE_DIST_MAX_EXIT_M;
    }
    return exitM > enter ? exitM : enter;
}

float paletteRaiseDistMinEnterM(const PaletteState* st) {
    float m = paletteRaiseDistMaxEnterM(st) - PALETTE_RAISE_DIST_MIN_WINDOW_M;
    if (m > PALETTE_RAISE_DIST_MIN_ENTER_M) {
        m = PALETTE_RAISE_DIST_MIN_ENTER_M;
    }
    return m > PALETTE_RAISE_DIST_FLOOR_M ? m : PALETTE_RAISE_DIST_FLOOR_M;
}

float paletteRaiseDistMinExitM(const PaletteState* st) {
    float m = paletteRaiseDistMinEnterM(st) - (PALETTE_RAISE_DIST_MIN_ENTER_M - PALETTE_RAISE_DIST_MIN_EXIT_M);
    return m > SCREEN_HEAD_UI_MIN_M ? m : SCREEN_HEAD_UI_MIN_M;
}

// A spot that would be behind (or at) a near picture, seen from the head
static int pastNearScreen(const PaletteState* st, Vec3 pos, Vec3 head) {
    float len = vecLen(vecSub(pos, head));
    return st->screenViewDistM > 0.0f && screenHeadUiDistM(len, st->screenViewDistM) < len - 1e-4f;
}

// Whether a palette opened pinned in front now goes out to farPinDistM: round
// the viewer with a controller, never with the fingers
static int farPinWanted(const PaletteState* st, int handTracking) {
    return !handTracking && st->farPinDistM > PALETTE_PIN_DIST_M + 1e-3f;
}

// Opening pinned in front of the eyes: as near as a near picture asks, or out
// at farPinDistM round the viewer with a controller, the size following so it
// covers the same angle as at PALETTE_PIN_DIST_M
static XrPosef pinInFront(PaletteState* st, XrPosef headPose, int handTracking) {
    int far = farPinWanted(st, handTracking);
    float distM = far ? screenHeadUiDistM(st->farPinDistM, st->screenViewDistM)
                      : palettePinDistM(st);
    st->pinScale = distM / PALETTE_PIN_DIST_M;
    st->pinFar = far;
    return paletteComputeBarOpenPoseAt(headPose, distM);
}

void paletteComputeGripInAim(XrPosef aimPose, XrPosef gripPose, PaletteGripInAim* out) {
    if (out == NULL) {
        return;
    }
    XrPosef rel = poseInFrame(aimPose, gripPose);
    XrQuaternionf q = quatNorm(rel.orientation);
    if (q.w < 0.0f) {
        q.x = -q.x;
        q.y = -q.y;
        q.z = -q.z;
        q.w = -q.w;
    }
    out->quat = q;
    out->posInAim.x = rel.position.x;
    out->posInAim.y = rel.position.y;
    out->posInAim.z = rel.position.z;
    Vec3 ex = { 1.0f, 0.0f, 0.0f };
    Vec3 ey = { 0.0f, 1.0f, 0.0f };
    Vec3 ez = { 0.0f, 0.0f, 1.0f };
    out->gripXInAim = quatRotate(q, ex);
    out->gripYInAim = quatRotate(q, ey);
    out->gripZInAim = quatRotate(q, ez);
}

// Built-in default aim -> grip transform when grip has never been valid in this
// session yet: places the 42-deg grip mount near the ~20-deg aim viewing angle
// (rotX(-22 deg) * rotX(42-90 deg) = rotX(-70 deg)) and shifts bottom edge to
// the comfortable aim-space offset (~y=+3.0 cm, z=+1.7 cm, x=+-14.8 cm).
#define PALETTE_AIM_FALLBACK_PITCH_DEG (-22.0f)
#define PALETTE_AIM_FALLBACK_POS_Y_M   0.020f
#define PALETTE_AIM_FALLBACK_POS_Z_M   0.020f

XrPosef paletteResolveGripFallbackFromAim(XrPosef aimPose, const XrPosef* cachedGripInAim,
                                          int hasCachedGripInAim) {
    XrPosef rel;
    if (hasCachedGripInAim && cachedGripInAim != NULL) {
        rel = *cachedGripInAim;
    }
    else {
        Vec3 localX = { 1.0f, 0.0f, 0.0f };
        rel.orientation = axisAngleQuat(localX, degToRad(PALETTE_AIM_FALLBACK_PITCH_DEG));
        rel.position.x = 0.0f;
        rel.position.y = PALETTE_AIM_FALLBACK_POS_Y_M;
        rel.position.z = PALETTE_AIM_FALLBACK_POS_Z_M;
    }
    XrPosef out;
    out.orientation = quatNorm(quatMul(aimPose.orientation, rel.orientation));
    Vec3 off = quatRotate(aimPose.orientation, (Vec3){
        rel.position.x, rel.position.y, rel.position.z
    });
    out.position.x = aimPose.position.x + off.x;
    out.position.y = aimPose.position.y + off.y;
    out.position.z = aimPose.position.z + off.z;
    return out;
}

// First-principles derivation of controller hand-mount pose in controller GRIP space:
//
// 1. Controller GRIP pose axes (/user/hand/{left,right}/input/grip/pose), matching
//    xr_hand.c (handModelMatrix) and xr_controller.c (controllerModelMatrix):
//      Origin = palm/grip centre inside the handle
//      +X     = right (medial palm normal for left hand; mirrored across X for right hand)
//      +Y     = up out of the top of the controller
//      -Z     = forward along the trigger/fingers (+Z back toward the wrist)
//    Because both hands and controller models are drawn in grip space, mounting the
//    palette in grip space guarantees millimetre-exact registration with zero runtime
//    aim-to-grip offset drift (falling back to aim pose only if grip is invalid).
//
// 2. Quad layer local axes (XrCompositionLayerQuad):
//      +X (r) = right across the panel face (text reads left-to-right for either hand)
//      +Y (u) = up along the panel face (from bottom edge to top edge; text up)
//      +Z (n) = front face normal
//
// 3. Orientation (side-held tablet plane, tilt alpha = tiltDeg from grip +Y toward +Z):
//      n = (0, cos(alpha),  sin(alpha))   (alpha = 0 -> flat +Y; alpha = 90 -> upright +Z)
//      u = (0, sin(alpha), -cos(alpha))   (alpha = 0 -> forward -Z; alpha = 90 -> up +Y)
//      r = (1, 0, 0)                      (no roll; r x u = n, right-handed for all alpha)
//    Relative to the identity quad (r=+X, u=+Y, n=+Z), this is a single right-handed
//    rotation around local +X by phi = alpha - 90 deg.
//    At default alpha = 42 deg (phi = -48 deg):
//      n_grip = (0.0000, +0.7431, +0.6691)
//      u_grip = (0.0000, +0.6691, -0.7431)
//      r_grip = (1.0000,  0.0000,  0.0000)
//
// 4. Position (bottom edge anchored beside/in front of grip, size W x H = 20 x 15 cm):
//    - bottom_grip = (onRightHand ? -x : +x, bottomY, bottomZ)
//      Default (left hand): (+0.1480, +0.0100, +0.0010) m -> nearest edge at x = +4.8 cm,
//      clearing controller.room (>= 22.3 mm), all non-hold hand poses & steer extremes
//      (>= 15.8 mm AABB) and all pairwise pose transitions (>= 16.2 mm exact) by at least
//      PALETTE_HAND_CLEARANCE_M (1.5 cm), while letting the hold pose pinch the lower
//      inner corner cleanly (thumb on front, index and middle behind).
//    - With H = PALETTE_H_M * sizeScale (0.15 m at scale 1.0, H/2 = 0.075 m):
//      centre_grip = bottom_grip + (H/2) * u_grip
//
// Hand-tracking palm mode (handTracking != 0): bottom 6 cm above palm centre along +Z.
XrPosef paletteComputeHandBasePoseWithParams(XrPosef gripPose, int onRightHand, int handTracking,
                                             const PaletteMountParams* params) {
    PaletteMountParams p = (params != NULL)
            ? paletteClampMountParams(*params)
            : paletteDefaultMountParams();
    float halfH = PALETTE_H_M * p.sizeScale * 0.5f;

    XrPosef out;
    if (handTracking) {
        // Palm pose convention: +Z normal out of palm toward eyes, +Y toward fingers
        Vec3 offsetLocal = { 0.0f, 0.0f, PALETTE_HAND_MOUNT_UP_M + halfH };
        Vec3 offsetWorld = quatRotate(gripPose.orientation, offsetLocal);
        out.position.x = gripPose.position.x + offsetWorld.x;
        out.position.y = gripPose.position.y + offsetWorld.y;
        out.position.z = gripPose.position.z + offsetWorld.z;
        out.orientation = quatNorm(gripPose.orientation);
        return out;
    }

    float rotXRad = degToRad(p.tiltDeg - 90.0f);
    Vec3 localX = { 1.0f, 0.0f, 0.0f };
    XrQuaternionf mountRot = axisAngleQuat(localX, rotXRad);
    XrQuaternionf baseOrient = quatNorm(quatMul(gripPose.orientation, mountRot));

    float xM = p.xCm * 0.01f;
    Vec3 bottomLocal = {
        onRightHand ? -xM : xM,
        p.bottomYCm * 0.01f,
        p.bottomZCm * 0.01f
    };
    Vec3 bottomWorld = quatRotate(gripPose.orientation, bottomLocal);
    Vec3 halfUpLocal = { 0.0f, halfH, 0.0f };
    Vec3 halfUpWorld = quatRotate(baseOrient, halfUpLocal);

    out.position.x = gripPose.position.x + bottomWorld.x + halfUpWorld.x;
    out.position.y = gripPose.position.y + bottomWorld.y + halfUpWorld.y;
    out.position.z = gripPose.position.z + bottomWorld.z + halfUpWorld.z;
    out.orientation = baseOrient;
    return out;
}

XrPosef paletteComputeHandBasePose(XrPosef gripPose, int onRightHand, int handTracking) {
    return paletteComputeHandBasePoseWithParams(gripPose, onRightHand, handTracking, NULL);
}

static XrPosef computeHandPoseInternal(XrPosef gripPose, Vec3 headPos, int onRightHand,
                                       int handTracking, const PaletteMountParams* mount,
                                       XrQuaternionf* lpfOrient, int* lpfValid, float dt) {
    XrPosef base = paletteComputeHandBasePoseWithParams(gripPose, onRightHand, handTracking, mount);
    Vec3 center = { base.position.x, base.position.y, base.position.z };

    // Rigid mount — eye-correction (PALETTE_EYE_CORRECT_MAX_DEG = 0) and orientation LPF
    // (PALETTE_EYE_LPF_TAU_S = 0) are disabled so the board tracks the controller 1:1 with
    // zero lag and its bottom edge stays rigidly anchored above the thumbstick.
    XrQuaternionf targetOrient = base.orientation;
    if (PALETTE_EYE_CORRECT_MAX_DEG > 1e-4f) {
        Vec3 fwdNormalLocal = { 0.0f, 0.0f, 1.0f };
        Vec3 baseNormal = quatRotate(base.orientation, fwdNormalLocal);
        Vec3 toEye = vecSub(headPos, center);
        float dist = vecLen(toEye);
        if (dist > 1e-4f) {
            toEye.x /= dist;
            toEye.y /= dist;
            toEye.z /= dist;
            XrQuaternionf corr = clampedAlignQuat(baseNormal, toEye,
                                                  degToRad(PALETTE_EYE_CORRECT_MAX_DEG));
            targetOrient = quatNorm(quatMul(corr, base.orientation));
        }
    }

    XrQuaternionf finalOrient = targetOrient;
    if (lpfOrient != NULL && lpfValid != NULL) {
        if (PALETTE_EYE_LPF_TAU_S <= 1e-4f || !*lpfValid || dt <= 0.0f) {
            *lpfOrient = targetOrient;
            *lpfValid = 1;
        }
        else {
            float alpha = 1.0f - expf(-dt / PALETTE_EYE_LPF_TAU_S);
            *lpfOrient = quatSlerp(*lpfOrient, targetOrient, alpha);
        }
        finalOrient = *lpfOrient;
    }

    XrPosef out;
    out.position = base.position;
    out.orientation = finalOrient;
    return out;
}

XrPosef paletteComputeHandPose(XrPosef gripPose, Vec3 headPos, int onRightHand,
                               XrQuaternionf* lpfOrient, int* lpfValid, float dt) {
    return computeHandPoseInternal(gripPose, headPos, onRightHand, 0, NULL, lpfOrient, lpfValid, dt);
}

float paletteNormalAngleDeg(XrPosef palettePose, Vec3 headPos) {
    Vec3 center = { palettePose.position.x, palettePose.position.y, palettePose.position.z };
    Vec3 toHead = vecSub(headPos, center);
    float len = vecLen(toHead);
    if (len < 1e-4f) {
        return 0.0f;
    }
    toHead.x /= len;
    toHead.y /= len;
    toHead.z /= len;
    Vec3 normalLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 normal = quatRotate(palettePose.orientation, normalLocal);
    float dot = clampf(vecDot(normal, toHead), -1.0f, 1.0f);
    return radToDeg(acosf(dot));
}

float paletteGazeAngleDeg(XrPosef palettePose, XrPosef headPose) {
    Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 palPos = { palettePose.position.x, palettePose.position.y, palettePose.position.z };
    Vec3 toPal = vecSub(palPos, headPos);
    float len = vecLen(toPal);
    if (len < 1e-4f) {
        return 0.0f;
    }
    toPal.x /= len;
    toPal.y /= len;
    toPal.z /= len;
    Vec3 gazeLocal = { 0.0f, 0.0f, -1.0f };
    Vec3 gaze = quatRotate(headPose.orientation, gazeLocal);
    float dot = clampf(vecDot(gaze, toPal), -1.0f, 1.0f);
    return radToDeg(acosf(dot));
}

int paletteWithinReopenCone(XrPosef pinnedPose, XrPosef headPose) {
    Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 pinPos = { pinnedPose.position.x, pinnedPose.position.y, pinnedPose.position.z };
    if (vecLen(vecSub(pinPos, headPos)) < 0.05f) {
        return 0;
    }
    return paletteGazeAngleDeg(pinnedPose, headPose) <= PALETTE_REOPEN_PIN_MAX_DEG ? 1 : 0;
}

static void startFade(PaletteState* st, int target, int64_t nowNs) {
    if (st->fadeTarget == target && (st->fadeRunning || st->fadeAlpha == (target ? 1.0f : 0.0f))) {
        return;
    }
    if (target == 0 && st->fadeAlpha > 0.01f && st->poseValid) {
        // §6.3: record fade-out start & pose for 300 ms click-through protection
        st->fadeOutStartNs = nowNs;
        st->fadeOutLastPose = st->currentPose;
        st->fadeOutPoseValid = 1;
    }
    st->fadeTarget = target;
    st->fadeStartNs = nowNs;
    st->fadeStartAlpha = st->fadeAlpha;
    st->fadeRunning = 1;
}

static void recordMountMotion(PaletteState* st, XrPosef gripPose, int64_t nowNs) {
    PaletteMotionSample s;
    s.timeNs = nowNs;
    s.pos.x = gripPose.position.x;
    s.pos.y = gripPose.position.y;
    s.pos.z = gripPose.position.z;
    s.orient = quatNorm(gripPose.orientation);
    st->motionRing[st->motionHead] = s;
    st->motionHead = (st->motionHead + 1) % PALETTE_MOTION_CAP;
    if (st->motionCount < PALETTE_MOTION_CAP) {
        st->motionCount++;
    }
}

// Computes average linear (m/s) & angular (deg/s) speeds over the last ~150 ms window (§6.3)
static void measureMountMotion(const PaletteState* st, XrPosef curGrip, int64_t nowNs,
                               float* outLinSpeed, float* outAngSpeedDegS) {
    *outLinSpeed = 0.0f;
    *outAngSpeedDegS = 0.0f;
    if (st->motionCount <= 0) {
        return;
    }
    int bestIdx = -1;
    int64_t bestDt = 0;
    for (int i = 0; i < st->motionCount; i++) {
        int idx = (st->motionHead - 1 - i + PALETTE_MOTION_CAP) % PALETTE_MOTION_CAP;
        int64_t dtNs = nowNs - st->motionRing[idx].timeNs;
        if (dtNs <= 0) {
            continue;
        }
        if (dtNs <= PALETTE_RAISE_STEADY_WIN_NS && dtNs > bestDt) {
            bestDt = dtNs;
            bestIdx = idx;
        }
        else if (bestIdx < 0 && dtNs > PALETTE_RAISE_STEADY_WIN_NS && dtNs <= PALETTE_RAISE_STEADY_WIN_NS * 2) {
            bestDt = dtNs;
            bestIdx = idx;
            break;
        }
    }
    if (bestIdx < 0 || bestDt < 5000000LL) {
        return;
    }
    float dtSec = (float)bestDt / 1e9f;
    Vec3 curPos = { curGrip.position.x, curGrip.position.y, curGrip.position.z };
    float dist = vecLen(vecSub(curPos, st->motionRing[bestIdx].pos));
    float angDeg = quatAngleDeg(st->motionRing[bestIdx].orient, quatNorm(curGrip.orientation));
    *outLinSpeed = dist / dtSec;
    *outAngSpeedDegS = angDeg / dtSec;
}

static void recordHeadMotion(PaletteState* st, XrQuaternionf headOrient,
                             float scalarRateDegS, int64_t nowNs) {
    PaletteHeadSample s;
    s.timeNs = nowNs;
    s.orient = quatNorm(headOrient);
    s.scalarRateDegS = fabsf(scalarRateDegS);
    st->headMotionRing[st->headMotionHead] = s;
    st->headMotionHead = (st->headMotionHead + 1) % PALETTE_MOTION_CAP;
    if (st->headMotionCount < PALETTE_MOTION_CAP) {
        st->headMotionCount++;
    }
}

// Q7: Smooth head angular speed over the same 150 ms window as mount-hand velocity
// so single-frame 90 Hz tracking jitter never spikes above 60 deg/s and resets dwell.
static float measureHeadTurnRate150ms(const PaletteState* st, XrQuaternionf curHeadOrient,
                                      float curScalarRateDegS, int64_t nowNs) {
    float orientRate = 0.0f;
    int bestIdx = -1;
    int64_t bestDt = 0;
    float scalarSum = fabsf(curScalarRateDegS);
    int scalarSamples = 1;
    for (int i = 0; i < st->headMotionCount; i++) {
        int idx = (st->headMotionHead - 1 - i + PALETTE_MOTION_CAP) % PALETTE_MOTION_CAP;
        int64_t dtNs = nowNs - st->headMotionRing[idx].timeNs;
        if (dtNs <= 0) {
            continue;
        }
        if (dtNs <= PALETTE_RAISE_STEADY_WIN_NS) {
            scalarSum += st->headMotionRing[idx].scalarRateDegS;
            scalarSamples++;
            if (dtNs > bestDt) {
                bestDt = dtNs;
                bestIdx = idx;
            }
        }
        else if (bestIdx < 0 && dtNs <= PALETTE_RAISE_STEADY_WIN_NS * 2) {
            bestDt = dtNs;
            bestIdx = idx;
            break;
        }
    }
    if (bestIdx >= 0 && bestDt >= 5000000LL) {
        float dtSec = (float)bestDt / 1e9f;
        float angDeg = quatAngleDeg(st->headMotionRing[bestIdx].orient, quatNorm(curHeadOrient));
        orientRate = angDeg / dtSec;
    }
    float avgScalarRate = scalarSum / (float)scalarSamples;
    return orientRate > avgScalarRate ? orientRate : avgScalarRate;
}

void paletteMarkEdited(PaletteState* st, int64_t nowNs) {
    st->lastEditNs = nowNs;
}

void paletteOnPlaybackStartOrRecenter(PaletteState* st, int64_t nowNs) {
    // F1: Startup cooldown for raise-to-show removed; palette shows immediately when tracked.
    (void)nowNs;
    st->suppressUntilNs = 0;
    st->raiseEnterTracking = 0;
    st->headMotionCount = 0;
    st->headMotionHead = 0;
}

void paletteOnSystemOverlay(PaletteState* st, int64_t nowNs) {
    st->raiseEnterTracking = 0;
    st->raiseExitTracking = 0;
    if (st->open) {
        paletteClose(st, nowNs);
    }
}

int paletteRaiseStep(PaletteState* st, const PaletteRaiseIn* in) {
    if (st == NULL || in == NULL) {
        return 0;
    }
    int64_t now = in->nowNs;
    st->sliderDraggingActive = in->sliderDragging ? 1 : 0;

    if (in->systemOverlayActive) {
        // System menu / boundary: hides palette while active
        paletteOnSystemOverlay(st, now);
        return 0;
    }

    // P4: Optical tracking requires TRACKED bits (or VALID-only fallback latch)
    int gripTracked = (in->gripValid && in->gripTracked) ? 1 : 0;

    // Pinned palette: stays pinned in world; never opens a second palette
    if (st->open && st->pinned) {
        st->raiseEnterTracking = 0;
        st->raiseExitTracking = 0;
        return 0;
    }

    // F1: Controller mode — palette is ALWAYS mounted on the left (mount) controller whenever
    // that controller is tracked and the user has not hidden it via long-press ≡.
    // No gaze cone, no panel-normal test, no distance window, no hand-speed test, no dwell.
    if (!in->handTracking) {
        st->raiseEnterTracking = 0;
        st->raiseExitTracking = 0;
        st->bDismissPending = 0;
        st->bDismissDropSinceNs = 0;
        if (!st->raiseToShowEnabled) {
            if (st->open && !st->pinned) {
                paletteClose(st, now);
            }
            return 0;
        }
        if (gripTracked) {
            st->trackLostSinceNs = 0;
            if (!st->open) {
                Vec3 headPos = { in->headPose.position.x, in->headPose.position.y,
                                 in->headPose.position.z };
                st->open = 1;
                st->pinned = 0;
                st->shownByRaise = 1;
                st->handTrackingMode = 0;
                st->dragging = 0;
                st->handRowDragging = 0;
                st->hoverZone = PALETTE_HIT_NONE;
                st->hoverIndex = -1;
                st->animMode = PALETTE_ANIM_NONE;
                st->lpfValid = 0;
                st->currentPose = computeHandPoseInternal(in->gripPose, headPos, st->onRightHand,
                                                          0, &st->mount, &st->lpfOrient,
                                                          &st->lpfValid, 0.0f);
                st->poseValid = 1;
                startFade(st, 1, now);
                return 1;
            }
        }
        else if (st->open && !st->pinned) {
            if (st->trackLostSinceNs == 0) {
                st->trackLostSinceNs = now;
            }
            int64_t freezeLimit = in->sliderDragging
                    ? PALETTE_DRAG_TRACK_LOSS_CAP_NS
                    : PALETTE_RAISE_TRACK_LOSS_FREEZE_NS;
            if (now - st->trackLostSinceNs >= freezeLimit) {
                paletteClose(st, now);
                st->shownByRaise = 0;
            }
        }
        return 0;
    }

    // Hand-tracking mode: unchanged (always pinned in front unless debugHandRaiseEnabled is on).
    if (in->otherHandBusy) {
        int64_t until = now + PALETTE_RAISE_OTHER_HAND_COOL_NS;
        if (until > st->otherHandBusyUntilNs) {
            st->otherHandBusyUntilNs = until;
        }
    }

    XrQuaternionf headOrient = in->headWorldOrientValid ? in->headWorldOrient : in->headPose.orientation;
    float headTurnRate150ms = measureHeadTurnRate150ms(st, headOrient, in->headTurnRateDegS, now);
    recordHeadMotion(st, headOrient, in->headTurnRateDegS, now);

    float handLinVel = 0.0f;
    float handAngVel = 0.0f;
    if (gripTracked) {
        measureMountMotion(st, in->gripPose, now, &handLinVel, &handAngVel);
        recordMountMotion(st, in->gripPose, now);
        st->trackLostSinceNs = 0;
    }

    Vec3 headPos = { in->headPose.position.x, in->headPose.position.y, in->headPose.position.z };
    int geomEnterOk = 0;
    int geomStayOk = 0;
    if (gripTracked) {
        XrPosef basePose = paletteComputeHandBasePose(in->gripPose, st->onRightHand, 1);
        Vec3 palCenter = { basePose.position.x, basePose.position.y, basePose.position.z };
        float distM = vecLen(vecSub(palCenter, headPos));
        float gazeDeg = paletteGazeAngleDeg(basePose, in->headPose);
        float normDeg = paletteNormalAngleDeg(basePose, headPos);
        int palmOk = in->palmOpen != 0;

        geomEnterOk = palmOk
                && gazeDeg <= PALETTE_RAISE_GAZE_ENTER_DEG
                && normDeg <= PALETTE_RAISE_NORM_ENTER_DEG
                && distM >= paletteRaiseDistMinEnterM(st)
                && distM <= paletteRaiseDistMaxEnterM(st);

        geomStayOk = palmOk
                && gazeDeg <= PALETTE_RAISE_GAZE_EXIT_DEG
                && normDeg <= PALETTE_RAISE_NORM_EXIT_DEG
                && distM >= paletteRaiseDistMinExitM(st)
                && distM <= paletteRaiseDistMaxExitM(st);
    }

    if (st->bDismissPending) {
        if (!geomEnterOk) {
            if (st->bDismissDropSinceNs == 0) {
                st->bDismissDropSinceNs = now;
            }
            else if (now - st->bDismissDropSinceNs >= PALETTE_RAISE_B_DISMISS_DROP_NS) {
                st->bDismissPending = 0;
                st->bDismissDropSinceNs = 0;
            }
        }
        else {
            st->bDismissDropSinceNs = 0;
        }
    }

    if (st->open && !st->pinned) {
        int raiseDriven = (st->raiseToShowEnabled
                && (st->shownByRaise || st->animMode == PALETTE_ANIM_TO_HAND)) ? 1 : 0;
        if (!gripTracked) {
            if (st->trackLostSinceNs == 0) {
                st->trackLostSinceNs = now;
            }
            st->raiseExitTracking = 0;
            int64_t freezeLimit = in->sliderDragging
                    ? PALETTE_DRAG_TRACK_LOSS_CAP_NS
                    : PALETTE_RAISE_TRACK_LOSS_FREEZE_NS;
            if (raiseDriven && (now - st->trackLostSinceNs >= freezeLimit)) {
                paletteClose(st, now);
                st->shownByRaise = 0;
                st->raiseExitTracking = 0;
            }
            return 0;
        }
        if (st->animMode == PALETTE_ANIM_TO_HAND || in->sliderDragging) {
            st->raiseExitTracking = 0;
            return 0;
        }
        if (geomStayOk) {
            st->raiseExitTracking = 0;
            return 0;
        }
        int recentEdit = st->lastEditNs != 0 && (now - st->lastEditNs) <= PALETTE_RAISE_RECENT_EDIT_NS;
        int64_t exitDwell = (in->rayOnPalette || recentEdit)
                ? PALETTE_RAISE_ACTIVE_EXIT_DWELL_NS
                : PALETTE_RAISE_EXIT_DWELL_NS;
        if (!st->raiseExitTracking) {
            st->raiseExitTracking = 1;
            st->raiseExitSinceNs = now;
        }
        else if (now - st->raiseExitSinceNs >= exitDwell) {
            paletteClose(st, now);
            st->shownByRaise = 0;
            st->raiseExitTracking = 0;
        }
        return 0;
    }

    if (!st->debugHandRaiseEnabled || !st->raiseToShowEnabled) {
        st->raiseEnterTracking = 0;
        return 0;
    }
    int suppressed = st->bDismissPending
            || (now < st->suppressUntilNs)
            || (now < st->otherHandBusyUntilNs);
    if (suppressed) {
        st->raiseEnterTracking = 0;
        return 0;
    }

    int steadyOk = handLinVel < PALETTE_RAISE_HAND_VEL_MAX_MS
            && handAngVel < PALETTE_RAISE_HAND_ANG_MAX_DEGS
            && headTurnRate150ms < PALETTE_RAISE_HEAD_ANG_MAX_DEGS;

    if (!geomEnterOk || !steadyOk) {
        st->raiseEnterTracking = 0;
        return 0;
    }

    int midFadeOut = st->fadeRunning && st->fadeTarget == 0 && st->fadeAlpha > 0.01f;
    if (midFadeOut) {
        st->open = 1;
        st->pinned = 0;
        st->shownByRaise = 1;
        st->handTrackingMode = 1;
        st->animMode = PALETTE_ANIM_NONE;
        st->raiseEnterTracking = 0;
        st->raiseExitTracking = 0;
        st->currentPose = computeHandPoseInternal(in->gripPose, headPos, st->onRightHand,
                                                  1, &st->mount, &st->lpfOrient, &st->lpfValid, 0.0f);
        st->poseValid = 1;
        startFade(st, 1, now);
        return 0;
    }

    if (!st->raiseEnterTracking) {
        st->raiseEnterTracking = 1;
        st->raiseEnterSinceNs = now;
        return 0;
    }
    if (now - st->raiseEnterSinceNs >= PALETTE_RAISE_HAND_ENTER_DWELL_NS) {
        st->open = 1;
        st->pinned = 0;
        st->shownByRaise = 1;
        st->handTrackingMode = 1;
        st->dragging = 0;
        st->handRowDragging = 0;
        st->hoverZone = PALETTE_HIT_NONE;
        st->hoverIndex = -1;
        st->animMode = PALETTE_ANIM_NONE;
        st->lpfValid = 0;
        st->raiseEnterTracking = 0;
        st->raiseExitTracking = 0;
        st->currentPose = computeHandPoseInternal(in->gripPose, headPos, st->onRightHand,
                                                  1, &st->mount, &st->lpfOrient, &st->lpfValid, 0.0f);
        st->poseValid = 1;
        startFade(st, 1, now);
        return 1;
    }
    return 0;
}

int paletteTrackMountTrigger(PaletteState* st, int handVisible, int rawMountTriggerDown,
                             int handTracking, int64_t nowNs) {
    if (st == NULL) {
        return 0;
    }
    int edge = rawMountTriggerDown && !st->prevMountRawTrigger;
    st->prevMountRawTrigger = rawMountTriggerDown ? 1 : 0;
    if (!edge || !handVisible || handTracking || st->pinned || st->leftHandHintEmitted) {
        return 0;
    }
    // Keep only timestamps within PALETTE_LEFTHAND_WINDOW_NS
    int keep = 0;
    for (int i = 0; i < st->mountTrigCount && i < PALETTE_LEFTHAND_PRESS_COUNT; i++) {
        if (nowNs - st->mountTrigTimesNs[i] <= PALETTE_LEFTHAND_WINDOW_NS) {
            st->mountTrigTimesNs[keep++] = st->mountTrigTimesNs[i];
        }
    }
    if (keep < PALETTE_LEFTHAND_PRESS_COUNT) {
        st->mountTrigTimesNs[keep++] = nowNs;
    }
    else {
        st->mountTrigTimesNs[0] = st->mountTrigTimesNs[1];
        st->mountTrigTimesNs[1] = st->mountTrigTimesNs[2];
        st->mountTrigTimesNs[2] = nowNs;
        keep = PALETTE_LEFTHAND_PRESS_COUNT;
    }
    st->mountTrigCount = keep;
    if (keep >= PALETTE_LEFTHAND_PRESS_COUNT
            && (st->mountTrigTimesNs[keep - 1] - st->mountTrigTimesNs[0]) <= PALETTE_LEFTHAND_WINDOW_NS) {
        st->leftHandHintEmitted = 1;
        st->mountTrigCount = 0;
        return 1;
    }
    return 0;
}

void paletteOpenFromMenu(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                         int gripValid, int handTracking, int64_t nowNs) {
    st->open = 1;
    st->shownByRaise = 0;
    st->handTrackingMode = handTracking ? 1 : 0;
    st->dragging = 0;
    st->handRowDragging = 0;
    st->hoverZone = PALETTE_HIT_NONE;
    st->hoverIndex = -1;
    st->animMode = PALETTE_ANIM_NONE;
    st->lpfValid = 0;
    st->bDismissPending = 0;
    st->bDismissDropSinceNs = 0;
    st->raiseExitTracking = 0;

    Vec3 openHead = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 lastPin = { st->pinnedPose.position.x, st->pinnedPose.position.y,
                     st->pinnedPose.position.z };
    // The last pinned spot is reused when it is still in view, and still in front of
    // the picture: one the picture has since come nearer than is not. Nor is one
    // put out far round the viewer, once the picture is flat or the fingers are
    // what points: it is out of their reach and sized for there.
    int reuse = st->hasLastPinned && paletteWithinReopenCone(st->pinnedPose, headPose)
            && !pastNearScreen(st, lastPin, openHead)
            && (!st->pinFar || farPinWanted(st, handTracking));
    if (handTracking || !gripValid) {
        st->pinned = 1;
        if (reuse) {
            Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
            Vec3 pinPos = { st->pinnedPose.position.x, st->pinnedPose.position.y,
                            st->pinnedPose.position.z };
            st->pinnedPose = paletteComputeUprightPose(pinPos, headPos);
        }
        else {
            st->pinnedPose = pinInFront(st, headPose, handTracking);
        }
        st->hasLastPinned = 1;
        st->currentPose = st->pinnedPose;
        st->poseValid = 1;
    }
    else if (reuse) {
        Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
        Vec3 pinPos = { st->pinnedPose.position.x, st->pinnedPose.position.y,
                        st->pinnedPose.position.z };
        st->pinned = 1;
        st->pinnedPose = paletteComputeUprightPose(pinPos, headPos);
        st->currentPose = st->pinnedPose;
        st->poseValid = 1;
    }
    else {
        st->pinned = 0;
        Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
        st->currentPose = computeHandPoseInternal(gripPose, headPos, st->onRightHand, 0,
                                                  &st->mount, &st->lpfOrient, &st->lpfValid, 0.0f);
        st->poseValid = 1;
    }
    startFade(st, 1, nowNs);
}

XrPosef paletteComputeSteadyFrontPose(XrPosef headPose, float distM) {
    float d = (isfinite(distM) && distM >= 0.30f) ? distM : PALETTE_STEADY_DIST_M;
    Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };
    XrQuaternionf hq = quatNorm(headPose.orientation);
    Vec3 fwd = quatRotate(hq, (Vec3){ 0.0f, 0.0f, -1.0f });
    Vec3 horiz = { fwd.x, 0.0f, fwd.z };
    float hLen = vecLen(horiz);
    if (hLen < 1e-4f) {
        horiz = (Vec3){ 0.0f, 0.0f, -1.0f };
    }
    else {
        horiz.x /= hLen;
        horiz.z /= hLen;
    }
    float dropRad = PALETTE_STEADY_DROP_DEG * ((float)M_PI / 180.0f);
    Vec3 pos = {
        headPos.x + horiz.x * (d * cosf(dropRad)),
        headPos.y - (d * sinf(dropRad)),
        headPos.z + horiz.z * (d * cosf(dropRad))
    };
    return paletteComputeUprightPose(pos, headPos);
}

void paletteToggleSteadyFront(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs) {
    if (st == NULL) {
        return;
    }
    if (st->open && st->pinned) {
        paletteClose(st, nowNs);
        return;
    }
    float distM = screenHeadUiDistM(PALETTE_STEADY_DIST_M, st->screenViewDistM);
    XrPosef target = paletteComputeSteadyFrontPose(headPose, distM);
    st->open = 1;
    st->pinned = 1;
    st->pinFar = 0;
    st->shownByRaise = 0;
    st->handTrackingMode = handTracking ? 1 : 0;
    st->dragging = 0;
    st->handRowDragging = 0;
    st->hoverZone = PALETTE_HIT_NONE;
    st->hoverIndex = -1;
    st->bDismissPending = 0;
    st->bDismissDropSinceNs = 0;
    st->raiseExitTracking = 0;
    st->pinnedPose = target;
    st->pinScale = PALETTE_STEADY_SCALE * (distM / PALETTE_STEADY_DIST_M);
    st->hasLastPinned = 1;
    st->animMode = PALETTE_ANIM_NONE;
    st->currentPose = target;
    st->poseValid = 1;
    startFade(st, 1, nowNs);
}

void paletteOpenFromBar(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs) {
    float shownScale = pinnedScale(st);
    float keepScale = st->pinScale;
    int keepFar = st->pinFar;
    XrPosef target = pinInFront(st, headPose, handTracking);
    if (st->open && st->pinned) {
        Vec3 curPos = { st->currentPose.position.x, st->currentPose.position.y,
                        st->currentPose.position.z };
        Vec3 tgtPos = { target.position.x, target.position.y, target.position.z };
        if (vecLen(vecSub(curPos, tgtPos)) > 0.15f) {
            // §6.3: already pinned elsewhere -> smoothly fly to in-front-of-user pose
            st->animFromPose = st->currentPose;
            startScaleFlight(st, shownScale);
            st->pinnedPose = target;
            st->hasLastPinned = 1;
            st->animMode = PALETTE_ANIM_TO_PINNED;
            st->animStartNs = nowNs;
            st->dragging = 0;
            st->handRowDragging = 0;
            st->bDismissPending = 0;
            st->bDismissDropSinceNs = 0;
        }
        else {
            // Closing where it is: it keeps the size it was shown at
            st->pinScale = keepScale;
            st->pinFar = keepFar;
            paletteClose(st, nowNs);
        }
        return;
    }
    int wasOpenOnHand = st->open && !st->pinned && st->poseValid;
    st->open = 1;
    st->pinned = 1;
    st->shownByRaise = 0;
    st->handTrackingMode = handTracking ? 1 : 0;
    st->dragging = 0;
    st->handRowDragging = 0;
    st->hoverZone = PALETTE_HIT_NONE;
    st->hoverIndex = -1;
    st->bDismissPending = 0;
    st->bDismissDropSinceNs = 0;
    st->raiseExitTracking = 0;
    st->pinnedPose = target;
    st->hasLastPinned = 1;
    if (wasOpenOnHand) {
        st->animFromPose = st->currentPose;
        startScaleFlight(st, shownScale);
        st->animMode = PALETTE_ANIM_TO_PINNED;
        st->animStartNs = nowNs;
    }
    else {
        st->animMode = PALETTE_ANIM_NONE;
        st->currentPose = target;
        st->poseValid = 1;
        startFade(st, 1, nowNs);
    }
}

int paletteSummon(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs) {
    if (st == NULL) {
        return 0;
    }
    if (st->open && st->pinned && st->animMode == PALETTE_ANIM_NONE) {
        // Already up in front, where pinInFront would put it: left as it is,
        // where opening from the bar would take it away
        int far = farPinWanted(st, handTracking);
        float distM = far ? screenHeadUiDistM(st->farPinDistM, st->screenViewDistM)
                          : palettePinDistM(st);
        XrPosef target = paletteComputeBarOpenPoseAt(headPose, distM);
        Vec3 curPos = { st->currentPose.position.x, st->currentPose.position.y,
                        st->currentPose.position.z };
        Vec3 tgtPos = { target.position.x, target.position.y, target.position.z };
        if (vecLen(vecSub(curPos, tgtPos)) <= 0.15f) {
            return 0;
        }
    }
    else if (st->open && st->pinned) {
        // On its way in front already
        return 0;
    }
    // Shut, on the hand, or pinned away from the eyes: in front, as from the bar
    paletteOpenFromBar(st, headPose, handTracking, nowNs);
    return 1;
}

void paletteTogglePin(PaletteState* st, Vec3 headPos, int handTracking, int64_t nowNs) {
    (void)headPos;
    if (!st->open) {
        return;
    }
    if (handTracking && st->pinned) {
        // In hand-tracking pinned mode, top-right × closes it
        paletteClose(st, nowNs);
        return;
    }
    if (!st->pinned) {
        // F1: Pin in the world at exact current pose & size (stays floating where it currently is)
        st->pinned = 1;
        st->shownByRaise = 0;
        st->pinnedPose = st->currentPose;
        st->pinScale = 1.0f;
        st->pinFar = 0;
        st->hasLastPinned = 1;
        st->animMode = PALETTE_ANIM_NONE;
        st->raiseExitTracking = 0;
    }
    else {
        // Unpin: fly back smoothly from pinned spot to palette hand over 200 ms,
        // from the size it was pinned at to its own
        startScaleFlight(st, pinnedScale(st));
        st->pinned = 0;
        st->hasLastPinned = 0;
        st->dragging = 0;
        st->animMode = PALETTE_ANIM_TO_HAND;
        st->animStartNs = nowNs;
        st->animFromPose = st->currentPose;
        st->lpfValid = 0;
        st->raiseExitTracking = 0;
    }
}

void paletteHandleMenuShortPress(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                                 int gripTracked, int handVisible, int handTracking,
                                 int64_t nowNs, int* outUnhid, int* outUntrackedToast) {
    if (outUnhid != NULL) *outUnhid = 0;
    if (outUntrackedToast != NULL) *outUntrackedToast = 0;
    Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };

    if (handTracking) {
        // Hand-tracking mode: unchanged (always pinned in front)
        if (st->open && st->pinned) {
            paletteClose(st, nowNs);
        }
        else {
            paletteOpenFromBar(st, headPose, 1, nowNs);
        }
        return;
    }

    if (st->open && st->pinned) {
        // Pinned -> fly back to left controller if tracked, else toast
        if (gripTracked) {
            paletteTogglePin(st, headPos, 0, nowNs);
        }
        else if (outUntrackedToast != NULL) {
            *outUntrackedToast = 1;
        }
        return;
    }
    if (!st->raiseToShowEnabled) {
        // Hidden via long-press ≡ -> short press shows it again on hand if tracked, else toast
        if (gripTracked) {
            st->raiseToShowEnabled = 1;
            st->open = 1;
            st->pinned = 0;
            st->shownByRaise = 1;
            st->handTrackingMode = 0;
            st->dragging = 0;
            st->handRowDragging = 0;
            st->hoverZone = PALETTE_HIT_NONE;
            st->hoverIndex = -1;
            st->animMode = PALETTE_ANIM_NONE;
            st->lpfValid = 0;
            st->trackLostSinceNs = 0;
            st->currentPose = computeHandPoseInternal(gripPose, headPos, st->onRightHand,
                                                      0, &st->mount, &st->lpfOrient,
                                                      &st->lpfValid, 0.0f);
            st->poseValid = 1;
            startFade(st, 1, nowNs);
            if (outUnhid != NULL) *outUnhid = 1;
        }
        else if (outUntrackedToast != NULL) {
            *outUntrackedToast = 1;
        }
        return;
    }
    if (st->open && !st->pinned && (handVisible || gripTracked)) {
        // On hand & visible/tracked -> pin in place at exact current pose!
        paletteTogglePin(st, headPos, 0, nowNs);
        return;
    }
    // Left controller untracked -> do nothing except toast (no longer opens pinned in front)
    if (outUntrackedToast != NULL) {
        *outUntrackedToast = 1;
    }
}

int paletteHandleMenuLongPress(PaletteState* st, int64_t nowNs) {
    int next = !st->raiseToShowEnabled;
    paletteSetRaiseToShow(st, next);
    if (!next) {
        st->pinned = 0;
        paletteClose(st, nowNs);
    }
    return st->raiseToShowEnabled;
}

int paletteHandleBButton(PaletteState* st, Vec3 headPos, int gripTracked,
                         int handTracking, int64_t nowNs, int* outUntrackedToast) {
    if (outUntrackedToast != NULL) {
        *outUntrackedToast = 0;
    }
    if (!st->open) {
        return 0;
    }
    if (st->pinned) {
        // B on pinned palette returns it to hand (or closes in hand-tracking / hidden mode).
        // A10: When hand-mounted palette is enabled with controllers and mount hand is untracked,
        // keep palette pinned and emit the untracked toast — identical to ≡ short press.
        if (!st->raiseToShowEnabled || handTracking) {
            paletteClose(st, nowNs);
        }
        else if (gripTracked) {
            paletteTogglePin(st, headPos, handTracking, nowNs);
        }
        else if (outUntrackedToast != NULL) {
            *outUntrackedToast = 1;
        }
        return 1;
    }
    // F1: B no longer hides an unpinned hand palette
    return 0;
}

void paletteClose(PaletteState* st, int64_t nowNs) {
    if (!st->open) {
        return;
    }
    if (st->lastWantVisible && st->poseValid) {
        st->fadeOutStartNs = nowNs;
        st->fadeOutLastPose = st->currentPose;
        st->fadeOutPoseValid = 1;
    }
    st->open = 0;
    st->shownByRaise = 0;
    st->lastWantVisible = 0;
    st->sliderDraggingActive = 0;
    st->dragging = 0;
    st->handRowDragging = 0;
    st->hoverZone = PALETTE_HIT_NONE;
    st->hoverIndex = -1;
    st->raiseExitTracking = 0;
    resetNearRayState(st);
    startFade(st, 0, nowNs);
}

void paletteStartDrag(PaletteState* st, XrPosef aimPose, Vec3 headPos, int byGrip, int64_t nowNs) {
    if (!st->open || !st->poseValid) {
        return;
    }
    if (!st->pinned) {
        Vec3 curPos = { st->currentPose.position.x, st->currentPose.position.y,
                        st->currentPose.position.z };
        st->pinned = 1;
        st->shownByRaise = 0;
        st->pinnedPose = paletteComputeUprightPose(curPos, headPos);
        st->pinScale = 1.0f;
        st->pinFar = 0;
        st->hasLastPinned = 1;
        st->animMode = PALETTE_ANIM_NONE;
    }
    st->dragging = 1;
    st->dragByGrip = byGrip ? 1 : 0;
    st->dragStartAim = aimPose;
    st->dragStartPose = st->pinnedPose;
    st->dragStartScale = st->pinFar && st->pinScale > 1.0f && isfinite(st->pinScale)
            ? st->pinScale : 1.0f;
    (void)nowNs;
}

void paletteStepDrag(PaletteState* st, XrPosef curAimPose, Vec3 headPos) {
    if (!st->dragging) {
        return;
    }
    XrQuaternionf turn = quatMul(curAimPose.orientation, quatConj(st->dragStartAim.orientation));
    Vec3 offset = {
        st->dragStartPose.position.x - st->dragStartAim.position.x,
        st->dragStartPose.position.y - st->dragStartAim.position.y,
        st->dragStartPose.position.z - st->dragStartAim.position.z
    };
    Vec3 moved = quatRotate(turn, offset);
    Vec3 newPos = {
        curAimPose.position.x + moved.x,
        curAimPose.position.y + moved.y,
        curAimPose.position.z + moved.z
    };
    // Dragged out past a near picture, it stops in front of it, along the line from the eyes
    Vec3 out = vecSub(newPos, headPos);
    float outLen = vecLen(out);
    if (outLen > 1e-4f && pastNearScreen(st, newPos, headPos)) {
        float keep = screenHeadUiDistM(outLen, st->screenViewDistM) / outLen;
        newPos.x = headPos.x + out.x * keep;
        newPos.y = headPos.y + out.y * keep;
        newPos.z = headPos.z + out.z * keep;
    }
    // A far pin keeps its angle on the way: brought in towards the eyes it
    // shrinks to its own size, not 4 times it at arm's length
    if (st->pinFar) {
        float dist = vecLen(vecSub(newPos, headPos));
        float most = st->dragStartScale > 1.0f ? st->dragStartScale : 1.0f;
        st->pinScale = clampf(dist / PALETTE_PIN_DIST_M, 1.0f, most);
    }
    st->pinnedPose = paletteComputeUprightPose(newPos, headPos);
    st->currentPose = st->pinnedPose;
    st->hasLastPinned = 1;
}

void paletteEndDrag(PaletteState* st) {
    st->dragging = 0;
    // Left at its own size it is a near pin now, reused as any other
    if (st->pinFar && !(st->pinScale > 1.0f + 1e-3f)) {
        st->pinFar = 0;
        st->pinScale = 1.0f;
    }
}

void paletteFollowFarPin(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs) {
    if (st == NULL) {
        return;
    }
    // Round the viewer a far pin is where it belongs; once the picture is
    // flat it is left over, and checked every frame rather than on the switch
    // alone, as the flat distance may not be known yet then, or the screen
    // be brought in past it later. Brought in it is a near pin, so once only.
    if (st->farPinDistM > PALETTE_PIN_DIST_M + 1e-3f) {
        return;
    }
    if (!st->open || !st->pinned || !st->pinFar || st->dragging) {
        return;
    }
    Vec3 head = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 pin = { st->pinnedPose.position.x, st->pinnedPose.position.y,
                 st->pinnedPose.position.z };
    if (!pastNearScreen(st, pin, head)) {
        return;
    }
    // Past the flat picture come back: in front of it as if opened now, the
    // size easing down on the way
    float shownScale = pinnedScale(st);
    st->animFromPose = st->currentPose;
    startScaleFlight(st, shownScale);
    st->pinnedPose = pinInFront(st, headPose, handTracking);
    st->hasLastPinned = 1;
    st->animMode = PALETTE_ANIM_TO_PINNED;
    st->animStartNs = nowNs;
}

static void stepFadeValue(PaletteState* st, int wantVisible, int64_t nowNs,
                          int colorScaleSupported) {
    if (wantVisible != st->fadeTarget) {
        startFade(st, wantVisible, nowNs);
    }
    if (!colorScaleSupported) {
        st->fadeAlpha = wantVisible ? 1.0f : 0.0f;
        st->fadeRunning = 0;
        return;
    }
    if (!st->fadeRunning) {
        st->fadeAlpha = wantVisible ? 1.0f : 0.0f;
        return;
    }
    int64_t dur = wantVisible ? PALETTE_OPEN_FADE_NS : PALETTE_CLOSE_FADE_NS;
    float elapsed = (float)(nowNs - st->fadeStartNs);
    float frac = dur > 0 ? clampf(elapsed / (float)dur, 0.0f, 1.0f) : 1.0f;
    float targetVal = wantVisible ? 1.0f : 0.0f;
    st->fadeAlpha = st->fadeStartAlpha + (targetVal - st->fadeStartAlpha) * frac;
    if (frac >= 1.0f) {
        st->fadeAlpha = targetVal;
        st->fadeRunning = 0;
    }
}

void paletteStepPoseAndFade(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                            int gripValid, int gripTracked, int handTracking, int screenAdjustActive,
                            float dt, int64_t nowNs, int colorScaleSupported,
                            PaletteRenderPose* out) {
    memset(out, 0, sizeof(*out));
    out->scale = 1.0f;
    Vec3 headPos = { headPose.position.x, headPose.position.y, headPose.position.z };

    int tracked = (gripValid && gripTracked) ? 1 : 0;
    int culledByAngle = 0;
    int fadingWhileFlying = 0;
    if (st->open) {
        st->handTrackingMode = handTracking ? 1 : 0;
        if (st->pinned) {
            if (st->animMode == PALETTE_ANIM_TO_PINNED) {
                float frac = (float)(nowNs - st->animStartNs) / (float)PALETTE_FLY_NS;
                if (frac >= 1.0f) {
                    st->currentPose = st->pinnedPose;
                    st->animMode = PALETTE_ANIM_NONE;
                }
                else {
                    st->currentPose = poseLerp(st->animFromPose, st->pinnedPose, frac);
                    stepScaleFlight(st, st->pinScale, frac);
                }
            }
            else {
                st->currentPose = st->pinnedPose;
            }
            st->poseValid = 1;
        }
        else if (tracked) {
            st->trackLostSinceNs = 0;
            XrPosef handTarget = computeHandPoseInternal(gripPose, headPos, st->onRightHand,
                                                         handTracking, &st->mount, &st->lpfOrient,
                                                         &st->lpfValid, dt);
            if (st->animMode == PALETTE_ANIM_TO_HAND) {
                float frac = (float)(nowNs - st->animStartNs) / (float)PALETTE_FLY_NS;
                // F1: In controller mode, always fly back cleanly onto hand without lowered-hand fade-out.
                if (handTracking) {
                    XrPosef basePose = paletteComputeHandBasePose(gripPose, st->onRightHand, 1);
                    float baseNormDeg = paletteNormalAngleDeg(basePose, headPos);
                    float baseGazeDeg = paletteGazeAngleDeg(basePose, headPose);
                    if (baseNormDeg > PALETTE_RAISE_NORM_EXIT_DEG
                            || baseGazeDeg > PALETTE_RAISE_GAZE_EXIT_DEG) {
                        fadingWhileFlying = 1;
                    }
                }
                if (frac >= 1.0f) {
                    st->currentPose = handTarget;
                    st->animMode = PALETTE_ANIM_NONE;
                    if (fadingWhileFlying) {
                        st->open = 0;
                        st->shownByRaise = 0;
                    }
                    else {
                        st->shownByRaise = st->raiseToShowEnabled ? 1 : 0;
                        st->raiseExitTracking = 0;
                    }
                }
                else {
                    st->currentPose = poseLerp(st->animFromPose, handTarget, frac);
                    stepScaleFlight(st, 1.0f, frac);
                }
            }
            else {
                st->currentPose = handTarget;
            }
            st->poseValid = 1;
            // F1: No angle cull in controller mode (palette is always on hand while tracked).
            if (handTracking && (!st->shownByRaise || !st->raiseToShowEnabled)
                    && st->animMode == PALETTE_ANIM_NONE) {
                XrPosef basePose = paletteComputeHandBasePose(gripPose, st->onRightHand, 1);
                if (paletteNormalAngleDeg(basePose, headPos) > PALETTE_CULL_ANGLE_DEG) {
                    culledByAngle = 1;
                }
            }
        }
        else {
            // P3 + P4: Tracking lost (either !gripValid OR valid-but-not-tracked IMU extrapolation).
            // Never chase drifting IMU-extrapolated positions; seed from VALID pose only if no frozen
            // pose existed yet. Freeze in EVERY shown state for 300 ms (or up to 2 s during active
            // slider drag) so tracking blips never hide the palette or cancel an active drag!
            if (!st->poseValid && gripValid) {
                st->currentPose = computeHandPoseInternal(gripPose, headPos, st->onRightHand,
                                                          handTracking, &st->mount, &st->lpfOrient,
                                                          &st->lpfValid, 0.0f);
                st->poseValid = 1;
            }
            if (st->poseValid) {
                if (st->trackLostSinceNs == 0) {
                    st->trackLostSinceNs = nowNs;
                }
                int64_t freezeLimit = st->sliderDraggingActive
                        ? PALETTE_DRAG_TRACK_LOSS_CAP_NS
                        : PALETTE_RAISE_TRACK_LOSS_FREEZE_NS;
                if ((nowNs - st->trackLostSinceNs) >= freezeLimit) {
                    culledByAngle = 1;
                }
            }
            else {
                culledByAngle = 1;
            }
        }
    }

    int wantVisible = st->open && st->poseValid && !culledByAngle && !fadingWhileFlying;
    if (st->lastWantVisible && !wantVisible && st->poseValid) {
        // Q5: Visibility transition (visible -> hidden/culled) arms the 300 ms post-fade
        // click-through guard regardless of whether st->open is still 1!
        st->fadeOutStartNs = nowNs;
        st->fadeOutLastPose = st->currentPose;
        st->fadeOutPoseValid = 1;
    }
    st->lastWantVisible = wantVisible;
    stepFadeValue(st, wantVisible, nowNs, colorScaleSupported);

    // §6.3: fade-in scales gently from 0.96 -> 1.0 over 150 ms
    float scale = 1.0f;
    if (st->fadeTarget == 1 && st->fadeAlpha < 1.0f) {
        scale = PALETTE_RAISE_SCALE_MIN + (1.0f - PALETTE_RAISE_SCALE_MIN) * clampf(st->fadeAlpha, 0.0f, 1.0f);
    }

    float alpha = st->fadeAlpha;
    int dimFallback = 0;
    if (screenAdjustActive && st->open) {
        if (colorScaleSupported) {
            alpha *= PALETTE_DIM_ALPHA;
        }
        else {
            dimFallback = 1;
        }
    }

    int postFadeGuard = (!wantVisible && st->fadeOutPoseValid && st->fadeOutStartNs != 0
                         && (nowNs - st->fadeOutStartNs) <= PALETTE_RAISE_POST_FADE_BLOCK_NS) ? 1 : 0;

    out->visible = st->poseValid && alpha > 0.001f ? 1 : 0;
    // §6.3: input stops immediately when fade-out begins!
    out->inputAllowed = (wantVisible && st->animMode == PALETTE_ANIM_NONE) ? 1 : 0;
    out->pose = st->currentPose;
    out->alpha = clampf(alpha, 0.0f, 1.0f);
    out->scale = scale;
    out->dimFallback = dimFallback;
    out->postFadeClickGuard = postFadeGuard;
}

static int pointInRect(float px, float py, float x, float y, float w, float h, float pad) {
    return px >= x - pad && px <= x + w + pad && py >= y - pad && py <= y + h + pad;
}

static void getTabRect(int tab, float* x, float* y, float* w, float* h) {
    static const float TAB_X[PALETTE_TAB_COUNT] = {
        PALETTE_TAB0_X, PALETTE_TAB1_X, PALETTE_TAB2_X, PALETTE_TAB3_X
    };
    static const float TAB_W[PALETTE_TAB_COUNT] = {
        PALETTE_TAB0_W, PALETTE_TAB1_W, PALETTE_TAB2_W, PALETTE_TAB3_W
    };
    *x = TAB_X[tab];
    *y = (float)PALETTE_TAB_Y;
    *w = TAB_W[tab];
    *h = (float)PALETTE_TAB_H;
}

static void getRowRect(int row, float* x, float* y, float* w, float* h) {
    *x = (float)PALETTE_ROW_X;
    *y = (float)(PALETTE_ROW_Y0 + row * PALETTE_ROW_H);
    *w = (float)PALETTE_ROW_W;
    *h = (float)PALETTE_ROW_H;
}

static void classifyPointStrict(float px, float py, int* outZone, int* outIdx) {
    // Above the top edge is only ever reached with the dock up (paletteFaceVMin)
    if (py < 0.0f) {
        *outZone = PALETTE_HIT_DOCK;
        *outIdx = -1;
        return;
    }
    for (int t = 0; t < PALETTE_TAB_COUNT; t++) {
        float x, y, w, h;
        getTabRect(t, &x, &y, &w, &h);
        if (pointInRect(px, py, x, y, w, h, 0.0f)) {
            *outZone = PALETTE_HIT_TAB;
            *outIdx = t;
            return;
        }
    }
    if (pointInRect(px, py, (float)PALETTE_PIN_X, (float)PALETTE_PIN_Y,
                    (float)PALETTE_PIN_SIZE, (float)PALETTE_PIN_SIZE, 0.0f)) {
        *outZone = PALETTE_HIT_PIN;
        *outIdx = -1;
        return;
    }
    if (py < (float)PALETTE_ROW_Y0) {
        *outZone = PALETTE_HIT_DRAGBAR;
        *outIdx = -1;
        return;
    }
    for (int r = 0; r < PALETTE_MAX_ROWS; r++) {
        float x, y, w, h;
        getRowRect(r, &x, &y, &w, &h);
        if (pointInRect(px, py, x, y, w, h, 0.0f)) {
            *outZone = PALETTE_HIT_ROW;
            *outIdx = r;
            return;
        }
    }
    *outZone = PALETTE_HIT_OTHER;
    *outIdx = -1;
}

static int insideExpandedRect(int zone, int idx, float px, float py, float pad) {
    if (zone == PALETTE_HIT_TAB && idx >= 0 && idx < PALETTE_TAB_COUNT) {
        float x, y, w, h;
        getTabRect(idx, &x, &y, &w, &h);
        return pointInRect(px, py, x, y, w, h, pad);
    }
    if (zone == PALETTE_HIT_PIN) {
        return pointInRect(px, py, (float)PALETTE_PIN_X, (float)PALETTE_PIN_Y,
                           (float)PALETTE_PIN_SIZE, (float)PALETTE_PIN_SIZE, pad);
    }
    if (zone == PALETTE_HIT_ROW && idx >= 0 && idx < PALETTE_MAX_ROWS) {
        float x, y, w, h;
        getRowRect(idx, &x, &y, &w, &h);
        return pointInRect(px, py, x, y, w, h, pad);
    }
    if (zone == PALETTE_HIT_DOCK) {
        return pointInRect(px, py, 0.0f, -(float)DOCK_TEX_H, (float)DOCK_TEX_W,
                           (float)DOCK_TEX_H, pad);
    }
    return 0;
}

void paletteSetDock(PaletteState* st, int shown, int scrub) {
    if (st == NULL) {
        return;
    }
    st->dockShown = shown ? 1 : 0;
    st->dockScrub = shown && scrub ? 1 : 0;
}

float paletteFaceVMin(const PaletteState* st) {
    return (st != NULL && st->dockShown) ? -(float)DOCK_TEX_H / (float)PALETTE_TEX_H : 0.0f;
}

float paletteDockHeightM(const PaletteState* st) {
    return paletteHeightM(st) * (float)DOCK_TEX_H / (float)PALETTE_TEX_H;
}

void paletteClassifyPoint(const PaletteState* st, float px, float py, int* outZone, int* outIdx) {
    if (py < 0.0f && !(st != NULL && st->dockShown)) {
        *outZone = PALETTE_HIT_DRAGBAR;
        *outIdx = -1;
        return;
    }
    classifyPointStrict(px, py, outZone, outIdx);
}

int paletteDockTrackPressAt(const PaletteState* st, float px, float py) {
    if (st == NULL || !st->dockShown || !st->dockScrub) {
        return 0;
    }
    // The track's own length and the thumb's radius past either end, like a row's slider
    float y = py + (float)DOCK_TEX_H;
    return (px >= (float)DOCK_TRACK_X0 - 24.0f && px <= (float)DOCK_TRACK_X1 + 24.0f
            && y >= (float)DOCK_TRACK_BAND_Y0 && y <= (float)DOCK_TRACK_BAND_Y1) ? 1 : 0;
}

// The face's bounds in v, the dock's height over the top edge while it is up
static int onFace(const PaletteState* st, float u, float v) {
    return u >= 0.0f && u <= 1.0f && v >= paletteFaceVMin(st) && v <= 1.0f;
}

static float faceTopPx(const PaletteState* st) {
    return paletteFaceVMin(st) * (float)PALETTE_TEX_H;
}

int paletteInsideReleaseLock(int zone, int idx, float px, float py) {
    if (zone == PALETTE_HIT_OTHER || zone == PALETTE_HIT_DRAGBAR) {
        return (px >= -PALETTE_RELEASE_LOCK_PX && px <= (float)PALETTE_TEX_W + PALETTE_RELEASE_LOCK_PX
                && py >= -PALETTE_RELEASE_LOCK_PX && py <= (float)PALETTE_TEX_H + PALETTE_RELEASE_LOCK_PX) ? 1 : 0;
    }
    return insideExpandedRect(zone, idx, px, py, PALETTE_RELEASE_LOCK_PX);
}

static void recordLookbackSampleRing(PaletteCursorSample* ring, int* head, int* count,
                                     float px, float py, int64_t nowNs) {
    PaletteCursorSample s;
    s.timeNs = nowNs;
    s.px = px;
    s.py = py;
    s.valid = 1;
    ring[*head] = s;
    *head = (*head + 1) % PALETTE_LOOKBACK_CAP;
    if (*count < PALETTE_LOOKBACK_CAP) {
        (*count)++;
    }
}

static void recordPokeLookbackSample(PaletteState* st, float px, float py, int64_t nowNs) {
    recordLookbackSampleRing(st->pokeLookbackRing, &st->pokeLookbackHead, &st->pokeLookbackCount,
                             px, py, nowNs);
}

// Q2: Ignore samples older than PALETTE_LOOKBACK_MAX_AGE_NS (~120 ms) so stale cursor
// samples from an earlier visit can never pull a press back onto a wrong target.
static void sampleLookbackRing(const PaletteCursorSample* ring, int head, int count,
                               int64_t nowNs, int64_t lookbackNs,
                               float fallbackPx, float fallbackPy, float* outPx, float* outPy) {
    *outPx = fallbackPx;
    *outPy = fallbackPy;
    if (ring == NULL || count <= 0 || lookbackNs <= 0) {
        return;
    }
    int64_t targetNs = nowNs - lookbackNs;
    int olderIdx = -1;
    int newerIdx = -1;
    for (int i = 0; i < count; i++) {
        int idx = (head - 1 - i + PALETTE_LOOKBACK_CAP) % PALETTE_LOOKBACK_CAP;
        const PaletteCursorSample* cur = &ring[idx];
        if (!cur->valid || cur->timeNs > nowNs) {
            continue;
        }
        if ((nowNs - cur->timeNs) > PALETTE_LOOKBACK_MAX_AGE_NS) {
            break;
        }
        if (cur->timeNs <= targetNs) {
            olderIdx = idx;
            break;
        }
        newerIdx = idx;
    }
    if (olderIdx >= 0 && newerIdx >= 0) {
        const PaletteCursorSample* a = &ring[olderIdx];
        const PaletteCursorSample* b = &ring[newerIdx];
        int64_t span = b->timeNs - a->timeNs;
        if (span > 0) {
            float t = clampf((float)(targetNs - a->timeNs) / (float)span, 0.0f, 1.0f);
            *outPx = a->px + (b->px - a->px) * t;
            *outPy = a->py + (b->py - a->py) * t;
            return;
        }
    }
    if (olderIdx >= 0) {
        *outPx = ring[olderIdx].px;
        *outPy = ring[olderIdx].py;
    }
    else if (newerIdx >= 0) {
        // Ring hasn't filled lookbackNs yet -> use oldest fresh (<= 120 ms) sample
        *outPx = ring[newerIdx].px;
        *outPy = ring[newerIdx].py;
    }
}

void paletteLookbackSample(const PaletteState* st, int64_t nowNs, int64_t lookbackNs,
                           float fallbackPx, float fallbackPy, float* outPx, float* outPy) {
    if (st == NULL) {
        *outPx = fallbackPx;
        *outPy = fallbackPy;
        return;
    }
    sampleLookbackRing(st->lookbackRing, st->lookbackHead, st->lookbackCount,
                       nowNs, lookbackNs, fallbackPx, fallbackPy, outPx, outPy);
}

void paletteRayHit(PaletteState* st, XrPosef palettePose, XrPosef aimPose,
                   int activeRowMask, PaletteHit* out) {
    memset(out, 0, sizeof(*out));
    out->zone = PALETTE_HIT_NONE;
    out->index = -1;
    out->px = -1.0f;
    out->py = -1.0f;

    float palW = paletteWidthM(st);
    float palH = paletteHeightM(st);
    float u = 0.0f, v = 0.0f;
    if (!screenProject(aimPose, palettePose, palW, palH, 0.0f, 0, &u, &v)) {
        st->hoverZone = PALETTE_HIT_NONE;
        st->hoverIndex = -1;
        return;
    }

    // F2: Strict panel bounds — zero outer deadzone/snap band, zero sticky hover hysteresis.
    if (!onFace(st, u, v)) {
        st->hoverZone = PALETTE_HIT_NONE;
        st->hoverIndex = -1;
        return;
    }

    out->u = u;
    out->v = v;
    out->cursorU = u;
    out->cursorV = v;

    float px = u * (float)PALETTE_TEX_W;
    float py = v * (float)PALETTE_TEX_H;
    out->px = px;
    out->py = py;

    int strictZone = PALETTE_HIT_OTHER;
    int strictIdx = -1;
    classifyPointStrict(px, py, &strictZone, &strictIdx);

    st->hoverZone = strictZone;
    st->hoverIndex = strictIdx;
    st->hoverPx = px;
    st->hoverPy = py;

    out->zone = strictZone;
    out->index = strictIdx;
    if (strictZone == PALETTE_HIT_ROW && strictIdx >= 0 && strictIdx < PALETTE_MAX_ROWS) {
        out->rowAdjustable = (activeRowMask & (1 << strictIdx)) ? 1 : 0;
    }
}

void paletteNearRayStep(PaletteState* st, XrPosef palettePose, XrPosef aimPose,
                        int activeRowMask, float dt, int64_t nowNs, PaletteHit* out) {
    (void)nowNs;
    memset(out, 0, sizeof(*out));
    out->zone = PALETTE_HIT_NONE;
    out->index = -1;
    out->px = -1.0f;
    out->py = -1.0f;

    float palW = paletteWidthM(st);
    float palH = paletteHeightM(st);
    float u = 0.0f, v = 0.0f;
    if (!screenProject(aimPose, palettePose, palW, palH, 0.0f, 0, &u, &v)
            || !onFace(st, u, v)) {
        // F2: Strict [0..1] x [0..1] hit test (the dock's height over the top while it is up) —
        // no 4 cm snap band, no 6 cm exit band, no 1.5 cm deadzone
        resetNearRayCursorOnly(st);
        return;
    }

    // Distance from ray origin to palette plane along palette normal (+Z) controls visual
    // near-ray beam width / dot size ONLY — it never attracts or snaps the cursor.
    Vec3 palCenter = { palettePose.position.x, palettePose.position.y, palettePose.position.z };
    Vec3 aimPos = { aimPose.position.x, aimPose.position.y, aimPose.position.z };
    Vec3 normalLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 palNormal = quatRotate(palettePose.orientation, normalLocal);
    float planeDistM = fabsf(vecDot(vecSub(aimPos, palCenter), palNormal));

    if (!st->nearRayActive) {
        if (planeDistM <= PALETTE_NEAR_ENTER_DIST_M) {
            st->nearRayActive = 1;
        }
    }
    else if (planeDistM > PALETTE_NEAR_EXIT_DIST_M) {
        st->nearRayActive = 0;
    }

    // F2: Single light 1-Euro smoothing in panel-local texel coordinates for BOTH near and far rays
    // (minCutoff = 8.0 Hz, beta = 0.08 -> <= 19.9 ms lag at rest, <= 10 ms at normal hand speed).
    float rawPx = u * (float)PALETTE_TEX_W;
    float rawPy = v * (float)PALETTE_TEX_H;
    float filtPx = clampf(euroFilter(&st->nearFilterPx, rawPx, dt,
                                     PALETTE_NEAR_1EURO_MIN_CUTOFF, PALETTE_NEAR_1EURO_BETA),
                          0.0f, (float)PALETTE_TEX_W);
    float filtPy = clampf(euroFilter(&st->nearFilterPy, rawPy, dt,
                                     PALETTE_NEAR_1EURO_MIN_CUTOFF, PALETTE_NEAR_1EURO_BETA),
                          faceTopPx(st), (float)PALETTE_TEX_H);

    float fu = filtPx / (float)PALETTE_TEX_W;
    float fv = filtPy / (float)PALETTE_TEX_H;
    out->nearRay = st->nearRayActive;
    out->u = fu;
    out->v = fv;
    // F2: Drawn cursor is strictly where the smoothed ray hits (no vertical centerline snap!)
    out->cursorU = fu;
    out->cursorV = fv;
    out->px = filtPx;
    out->py = filtPy;

    // F2: Hover highlight corresponds strictly to what is under the drawn cursor (no 20 px magnetism!)
    int strictZone = PALETTE_HIT_OTHER;
    int strictIdx = -1;
    classifyPointStrict(filtPx, filtPy, &strictZone, &strictIdx);

    st->hoverZone = strictZone;
    st->hoverIndex = strictIdx;
    st->hoverPx = filtPx;
    st->hoverPy = filtPy;

    out->zone = strictZone;
    out->index = strictIdx;
    if (strictZone == PALETTE_HIT_ROW && strictIdx >= 0 && strictIdx < PALETTE_MAX_ROWS) {
        out->rowAdjustable = (activeRowMask & (1 << strictIdx)) ? 1 : 0;
    }
}

int paletteFadeOutBlocksClick(const PaletteState* st, XrPosef aimPose, int64_t nowNs) {
    // Q5: Guard on logical visibility transition (!st->lastWantVisible), NOT on !st->open,
    // so an angle-culled or tracking-lost palette that still has open==1 also blocks clicks!
    if (st == NULL || st->lastWantVisible || !st->fadeOutPoseValid || st->fadeOutStartNs == 0) {
        return 0;
    }
    if (nowNs - st->fadeOutStartNs > PALETTE_RAISE_POST_FADE_BLOCK_NS) {
        return 0;
    }
    float u = 0.0f, v = 0.0f;
    if (!screenProject(aimPose, st->fadeOutLastPose, paletteWidthM(st), paletteHeightM(st),
                       0.0f, 0, &u, &v)) {
        return 0;
    }
    return onFace(st, u, v);
}

int palettePokeStep(PaletteState* st, XrPosef palettePose, Vec3 tipPos, int tipValid,
                    int activeRowMask, int isDebugController, int triggerDown,
                    int64_t nowNs, PaletteHit* outHit, int* outPressEdge, int* outReleaseEdge) {
    if (outPressEdge != NULL) *outPressEdge = 0;
    if (outReleaseEdge != NULL) *outReleaseEdge = 0;
    if (st == NULL || outHit == NULL || !tipValid) {
        if (st != NULL) {
            st->pokeActive = 0;
            st->pokePressed = 0;
            st->pokeFrontArmed = 0;
            clearPokeLookbackRing(st);
        }
        return 0;
    }
    // P2: BOTH controller poke AND hand-tracking index poke are strictly behind debug-only flags (default OFF)
    if (isDebugController && !st->debugPokeEnabled) {
        return 0;
    }
    if (!isDebugController && !st->debugHandPokeEnabled) {
        st->pokeActive = 0;
        st->pokePressed = 0;
        st->pokeFrontArmed = 0;
        clearPokeLookbackRing(st);
        return 0;
    }

    // Transform tip position into palette local frame
    XrPosef tipPose;
    memset(&tipPose, 0, sizeof(tipPose));
    tipPose.position.x = tipPos.x;
    tipPose.position.y = tipPos.y;
    tipPose.position.z = tipPos.z;
    tipPose.orientation.w = 1.0f;
    XrPosef local = poseInFrame(palettePose, tipPose);

    float u = local.position.x / paletteWidthM(st) + 0.5f;
    float v = 0.5f - local.position.y / paletteHeightM(st);
    float vMin = paletteFaceVMin(st);
    float signedZ = local.position.z; // > 0 in front of panel, <= 0 crossed plane

    if (u < -0.05f || u > 1.05f || v < vMin - 0.05f || v > 1.05f
            || signedZ > PALETTE_POKE_HOVER_M || signedZ < -0.08f) {
        int wasPressed = st->pokePressed;
        st->pokeActive = 0;
        st->pokePressed = 0;
        st->pokeFrontArmed = 0;
        clearPokeLookbackRing(st);
        if (wasPressed && outReleaseEdge != NULL) {
            *outReleaseEdge = 1;
        }
        return 0;
    }

    // P2: Require approach from the front (+Z side hover first) so reaching through the panel
    // from behind or entering directly at signedZ <= 0 never fires a false click or steals input!
    if (signedZ > 0.0f) {
        st->pokeFrontArmed = 1;
    }
    if (!st->pokeFrontArmed) {
        st->pokeActive = 0;
        st->pokePressed = 0;
        clearPokeLookbackRing(st);
        return 0;
    }

    if (!st->pokeActive) {
        clearPokeLookbackRing(st);
    }

    float px = clampf(u * (float)PALETTE_TEX_W, 0.0f, (float)PALETTE_TEX_W);
    float py = clampf(v * (float)PALETTE_TEX_H, vMin * (float)PALETTE_TEX_H, (float)PALETTE_TEX_H);
    recordPokeLookbackSample(st, px, py, nowNs);

    int zone = PALETTE_HIT_OTHER;
    int idx = -1;
    classifyPointStrict(px, py, &zone, &idx);

    memset(outHit, 0, sizeof(*outHit));
    outHit->zone = zone;
    outHit->index = idx;
    outHit->isPoke = 1;
    outHit->nearRay = 1;
    outHit->u = clampf(u, 0.0f, 1.0f);
    outHit->v = clampf(v, vMin, 1.0f);
    outHit->cursorU = outHit->u;
    outHit->cursorV = outHit->v;
    outHit->px = px;
    outHit->py = py;
    if (zone == PALETTE_HIT_ROW && idx >= 0 && idx < PALETTE_MAX_ROWS) {
        outHit->rowAdjustable = (activeRowMask & (1 << idx)) ? 1 : 0;
    }

    int wantPressed = st->pokePressed;
    if (isDebugController) {
        // §6.3 debug poke: push 1.5 cm past plane (after front hover) OR press trigger = click
        if (!wantPressed) {
            if (signedZ <= -PALETTE_DEBUG_POKE_PUSH_M || triggerDown) {
                wantPressed = 1;
            }
        }
        else if (signedZ >= PALETTE_POKE_RELEASE_M && !triggerDown) {
            wantPressed = 0;
        }
    }
    else {
        // §6.3 hand-tracking index poke: cross plane (<= 0, after +Z front hover) = press, retract 1 cm = release
        if (!wantPressed) {
            if (signedZ <= 0.0f) {
                wantPressed = 1;
            }
        }
        else if (signedZ >= PALETTE_POKE_RELEASE_M) {
            wantPressed = 0;
        }
    }

    if (wantPressed && !st->pokePressed) {
        // Apply 80 ms lookback for hand poke / 60 ms for debug controller poke from dedicated poke ring (Q2)
        float lbPx = px, lbPy = py;
        int64_t lbNs = isDebugController ? PALETTE_NEAR_LOOKBACK_NS : PALETTE_HAND_POKE_LOOKBACK_NS;
        sampleLookbackRing(st->pokeLookbackRing, st->pokeLookbackHead, st->pokeLookbackCount,
                           nowNs, lbNs, px, py, &lbPx, &lbPy);
        outHit->px = lbPx;
        outHit->py = lbPy;
        classifyPointStrict(lbPx, lbPy, &outHit->zone, &outHit->index);
        if (outPressEdge != NULL) *outPressEdge = 1;
    }
    else if (!wantPressed && st->pokePressed) {
        if (outReleaseEdge != NULL) *outReleaseEdge = 1;
    }

    st->pokeActive = 1;
    st->pokePressed = wantPressed;
    return 1;
}

int paletteHandRowDragStep(PaletteState* st, int pinchingOnRow, int rowIdx,
                           Vec3 handPos, Vec3 paletteRight) {
    if (!pinchingOnRow || rowIdx < 0 || rowIdx >= PALETTE_MAX_ROWS) {
        st->handRowDragging = 0;
        st->handRowIdx = -1;
        st->handRowAccumM = 0.0f;
        return 0;
    }
    if (!st->handRowDragging || st->handRowIdx != rowIdx) {
        st->handRowDragging = 1;
        st->handRowIdx = rowIdx;
        st->handRowAnchor = handPos;
        st->handRowAccumM = 0.0f;
        return 0;
    }
    Vec3 delta = vecSub(handPos, st->handRowAnchor);
    float dx = vecDot(delta, paletteRight);
    int steps = 0;
    if (dx >= PALETTE_HAND_DRAG_STEP_M) {
        steps = (int)(dx / PALETTE_HAND_DRAG_STEP_M);
    }
    else if (dx <= -PALETTE_HAND_DRAG_STEP_M) {
        steps = -(int)((-dx) / PALETTE_HAND_DRAG_STEP_M);
    }
    if (steps != 0) {
        float consumed = (float)steps * PALETTE_HAND_DRAG_STEP_M;
        st->handRowAnchor.x += paletteRight.x * consumed;
        st->handRowAnchor.y += paletteRight.y * consumed;
        st->handRowAnchor.z += paletteRight.z * consumed;
    }
    return steps;
}

int paletteShowLayer(int localMedia, int paletteVisible, int paletteArtReady, float alpha) {
    return localMedia && paletteVisible && paletteArtReady && alpha > 0.001f ? 1 : 0;
}

int paletteShowDock(int paletteLayerShown, int dockArtReady, int dockChainMade) {
    return (paletteLayerShown && dockArtReady && dockChainMade) ? 1 : 0;
}

int paletteShowDimmerLayer(int localMedia, int roomOn, int passthrough,
                           int passthroughDim, int dimmerArtReady) {
    return (localMedia && !roomOn && passthrough && passthroughDim && dimmerArtReady) ? 1 : 0;
}

int paletteNeedsDepthInference(int stereoMode, int stereoLive, int stereoSourceFormat,
                               int depthGaveUp) {
    return (stereoMode != DEPTH_MODE_OFF && stereoLive && !depthGaveUp
            && stereoSourceFormat == STEREO_SRC_AUTO) ? 1 : 0;
}

int paletteNeedStereoSwapchain(int localMedia, int stereoMode, int stereoLive,
                               int stereoSourceFormat, int depthGaveUp) {
    if (!localMedia) {
        return stereoMode != DEPTH_MODE_OFF ? 1 : 0;
    }
    if (stereoSourceFormat == STEREO_SRC_SBS || stereoSourceFormat == STEREO_SRC_OU) {
        return 1;
    }
    return (stereoMode != DEPTH_MODE_OFF && stereoLive && !depthGaveUp) ? 1 : 0;
}

int paletteMergeHaptic(int currentKind, int incomingKind) {
    if (incomingKind <= PALETTE_HAPTIC_NONE) {
        return currentKind;
    }
    return incomingKind > currentKind ? incomingKind : currentKind;
}

float paletteVideoHeightOverWidth(int videoW, int videoH, int stereoSourceFormat) {
    if (videoW <= 0 || videoH <= 0) {
        return 9.0f / 16.0f;
    }
    float rawRatio = (float)videoW / (float)videoH;
    if (stereoSourceFormat == STEREO_SRC_SBS && rawRatio >= PALETTE_FULL_SBS_MIN_RATIO) {
        return (2.0f * (float)videoH) / (float)videoW;
    }
    if (stereoSourceFormat == STEREO_SRC_OU && rawRatio <= PALETTE_FULL_OU_MAX_RATIO) {
        return (0.5f * (float)videoH) / (float)videoW;
    }
    return (float)videoH / (float)videoW;
}

void paletteSuppressLatchReset(PaletteSuppressLatch* latch) {
    memset(latch, 0, sizeof(*latch));
}

void paletteStepSuppressLatch(int suppressed, int rawTriggerDown, float rawTriggerVal,
                              float rawGripVal, float pressOff,
                              int* triggerLatch, int* gripLatch,
                              int* outBlockTrigger, int* outBlockGrip) {
    int trigHeld = rawTriggerDown || rawTriggerVal > pressOff;
    int gripHeld = rawGripVal > pressOff;
    if (suppressed) {
        *triggerLatch = trigHeld ? 1 : 0;
        *gripLatch = gripHeld ? 1 : 0;
        *outBlockTrigger = 1;
        *outBlockGrip = 1;
        return;
    }
    if (*triggerLatch) {
        if (trigHeld) {
            *outBlockTrigger = 1;
        }
        else {
            *triggerLatch = 0;
            *outBlockTrigger = 0;
        }
    }
    else {
        *outBlockTrigger = 0;
    }
    if (*gripLatch) {
        if (gripHeld) {
            *outBlockGrip = 1;
        }
        else {
            *gripLatch = 0;
            *outBlockGrip = 0;
        }
    }
    else {
        *outBlockGrip = 0;
    }
}

void paletteGluePreStep(PaletteState* st, PaletteSuppressLatch* latch,
                        const PalettePreGlueIn* in, PalettePreGlueOut* out) {
    memset(out, 0, sizeof(*out));
    Vec3 head = { in->headPose.position.x, in->headPose.position.y, in->headPose.position.z };

    paletteFollowFarPin(st, in->headPose, in->handTracking, in->nowNs);
    if (in->closeRequested) {
        paletteClose(st, in->nowNs);
        out->clearActiveDrags = 1;
    }
    if (in->barOpenRequested) {
        paletteOpenFromBar(st, in->headPose, in->handTracking, in->nowNs);
        out->hapticKind = PALETTE_HAPTIC_TICK;
    }
    if (in->summonRequested && paletteSummon(st, in->headPose, in->handTracking, in->nowNs)) {
        out->hapticKind = PALETTE_HAPTIC_TICK;
    }
    if (in->pinToggleRequested) {
        paletteTogglePin(st, head, in->handTracking, in->nowNs);
        out->hapticKind = PALETTE_HAPTIC_TICK;
    }

    // G5b: evaluate raise-to-show before stepping pose & fade
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = in->headPose;
    rin.headWorldOrientValid = in->headWorldOrientValid;
    rin.headWorldOrient = in->headWorldOrient;
    rin.gripPose = in->gripPose;
    rin.gripValid = in->gripValid;
    rin.gripTracked = in->gripTracked;
    rin.handTracking = in->handTracking;
    rin.palmOpen = in->palmOpen;
    rin.headTurnRateDegS = in->headTurnRateDegS;
    rin.otherHandBusy = in->otherHandBusy;
    rin.systemOverlayActive = in->systemOverlayActive;
    rin.rayOnPalette = in->rayOnPaletteLastFrame;
    rin.sliderDragging = in->sliderDragging;
    rin.nowNs = in->nowNs;
    int raisedNow = paletteRaiseStep(st, &rin);

    paletteStepPoseAndFade(st, in->headPose, in->gripPose, in->gripValid, in->gripTracked,
                           in->handTracking, in->screenAdjustActive, in->dt, in->nowNs,
                           in->colorScaleSupported, &out->renderPose);
    out->renderPose.justShownByRaise = raisedNow;
    out->shownByRaisePulse = raisedNow;
    out->shouldShowControllers = paletteShouldShowControllers(st, &out->renderPose);

    // G5b: left-handed discovery — 3 presses of inactive mount-hand trigger within 3 s
    int palH = paletteMountHand(st);
    int handVisible = paletteIsHandLogicallyShown(st);
    out->leftHandHintPulse = paletteTrackMountTrigger(st, handVisible,
                                                      in->rawTriggerDown[palH],
                                                      in->handTracking, in->nowNs);

    for (int h = 0; h < 2; h++) {
        int suppressed = paletteShouldSuppressHand(st, h, in->handTracking);
        out->suppressRay[h] = suppressed;
        paletteStepSuppressLatch(suppressed, in->rawTriggerDown[h], in->rawTriggerVal[h],
                                 in->rawGripVal[h], in->pressOff,
                                 &latch->triggerWaitRelease[h], &latch->gripWaitRelease[h],
                                 &out->blockTrigger[h], &out->blockGrip[h]);
    }
}

static int isSliderPressAt(int rowMask, int rowIdx, float px) {
    if (rowIdx < 0 || rowIdx >= PALETTE_MAX_ROWS) {
        return 0;
    }
    int sliderBits = (rowMask >> 4) & 0x0F;
    if ((sliderBits & (1 << rowIdx)) == 0) {
        return 0;
    }
    // Only the track itself takes a drag: localX (the row starts at PALETTE_ROW_X) on a full
    // slider's [520..816], or on the short one beside a chip (bits 8..11: [600..816], the chip
    // before it a click), with the +/- 12 px thumb radius of PaletteState.kt hitTest
    int shortTrack = (((rowMask >> 8) & 0x0F) & (1 << rowIdx)) != 0;
    float x0 = (float)(shortTrack ? PALETTE_FLOAT_SLIDER_OFFSET_X : PALETTE_SLIDER_OFFSET_X);
    float w = (float)(shortTrack ? PALETTE_FLOAT_SLIDER_W : PALETTE_SLIDER_W);
    float localX = px - (float)PALETTE_ROW_X;
    return (localX >= x0 - 12.0f && localX <= x0 + w + 12.0f) ? 1 : 0;
}

static void tryPostFadeSwallow(const PaletteState* st, const PalettePostGlueIn* in,
                               PalettePostGlueOut* out) {
    if (!in->renderPose.postFadeClickGuard) {
        return;
    }
    int order[2];
    order[0] = paletteOpHand(st);
    order[1] = paletteMountHand(st);
    for (int i = 0; i < 2; i++) {
        int h = order[i];
        if (h < 0 || h >= 2) {
            continue;
        }
        if (in->aimValid[h] && in->triggerEdge[h]
                && paletteFadeOutBlocksClick(st, in->aimPoses[h], in->nowNs)) {
            out->swallowHand = h;
            out->postFadeSwallowed = 1;
            return;
        }
    }
}

// F2: Pure side-effect-free candidate probe (1 = strictly hits [0..1] x [0..1] panel, 0 = outside).
static int probeCandidateNearRay(const PaletteState* st, XrPosef palettePose,
                                 XrPosef aimPose, int isActiveSrc) {
    (void)isActiveSrc;
    float palW = paletteWidthM(st);
    float palH = paletteHeightM(st);
    float u = 0.0f, v = 0.0f;
    if (!screenProject(aimPose, palettePose, palW, palH, 0.0f, 0, &u, &v)) {
        return 0;
    }
    return onFace(st, u, v);
}

int paletteGlueOutIsEdit(const PalettePostGlueOut* out) {
    return (out != NULL && (out->clickState == 1 || out->rowStep != 0)) ? 1 : 0;
}

void paletteGluePostStep(PaletteState* st, const PalettePostGlueIn* in, PalettePostGlueOut* out) {
    memset(out, 0, sizeof(*out));
    out->hit.zone = PALETTE_HIT_NONE;
    out->hit.index = -1;
    out->hit.px = -1.0f;
    out->hit.py = -1.0f;
    out->claimedHand = -1;
    out->swallowHand = -1;
    out->hapticHand = paletteOpHand(st);
    out->nextDragHand = in->dragHand;
    out->nextSliderDragging = in->sliderDragging;
    out->nextSliderHand = in->sliderHand;
    out->updatedPose = in->renderPose.pose;

    Vec3 zero = { 0.0f, 0.0f, 0.0f };
    if (!st->open) {
        // §6.3 + Q5: 300 ms post-fade-out click-through guard prevents accidental video pause
        tryPostFadeSwallow(st, in, out);
        out->nextSliderDragging = 0;
        out->nextSliderHand = -1;
        out->nextDragHand = -1;
        st->pressLockActive = 0;
        st->pressLockHand = -1;
        paletteHandRowDragStep(st, 0, -1, zero, zero);
        return;
    }

    Vec3 head = { in->headPose.position.x, in->headPose.position.y, in->headPose.position.z };

    // 1. Active reposition drag continuation (controller grip or hand-tracking tab bar)
    if (st->dragging) {
        int dh = in->dragHand;
        int held = dh >= 0 && dh < 3 && in->aimValid[dh]
                && (st->dragByGrip ? (dh < 2 && in->grabVal[dh] > in->pressOff)
                                   : in->triggerDown[dh]);
        if (held) {
            paletteStepDrag(st, in->aimPoses[dh], head);
            out->updatedPose = st->currentPose;
            out->poseUpdated = 1;
            out->claimed = 1;
            out->claimedHand = dh;
            out->claimedHover = HOVER_PALETTE;
            out->claimedU = 0.5f;
            out->claimedV = 0.5f;
            out->swallowHand = dh;
            return;
        }
        paletteEndDrag(st);
        out->nextDragHand = -1;
    }

    // 2. Active controller slider drag continuation (capture stays on slider until release;
    //    cursor stays strictly at the smoothed ray hit — NO vertical centerline snap!)
    if (in->sliderDragging && !in->handTracking) {
        int sh = in->sliderHand;
        float u = 0.0f, v = 0.0f;
        if (sh >= 0 && sh < 2 && in->triggerDown[sh]
                && in->renderPose.inputAllowed && in->aimValid[sh]
                && screenProject(in->aimPoses[sh], in->renderPose.pose,
                                 paletteWidthM(st), paletteHeightM(st), 0.0f, 0, &u, &v)) {
            float rawPx = u * (float)PALETTE_TEX_W;
            float rawPy = v * (float)PALETTE_TEX_H;
            float filtPx = euroFilter(&st->nearFilterPx, rawPx, in->dt,
                                      PALETTE_NEAR_1EURO_MIN_CUTOFF, PALETTE_NEAR_1EURO_BETA);
            float filtPy = euroFilter(&st->nearFilterPy, rawPy, in->dt,
                                      PALETTE_NEAR_1EURO_MIN_CUTOFF, PALETTE_NEAR_1EURO_BETA);
            float cPx = clampf(filtPx, 0.0f, (float)PALETTE_TEX_W);
            // The dock's track keeps to the dock, whose points are the ones above the top
            // edge, so Java goes on reading the drag as the track's wherever the ray goes
            int onDock = st->sliderOnDock && st->dockShown;
            float cPy = onDock ? clampf(filtPy, -(float)DOCK_TEX_H, -1.0f)
                               : clampf(filtPy, 0.0f, (float)PALETTE_TEX_H);
            float cu = cPx / (float)PALETTE_TEX_W;
            float cv = cPy / (float)PALETTE_TEX_H;
            out->hit.zone = onDock ? PALETTE_HIT_DOCK : PALETTE_HIT_ROW;
            out->hit.index = onDock ? -1 : st->hoverIndex;
            out->hit.rowAdjustable = onDock ? 0 : 1;
            out->hit.nearRay = st->nearRayActive;
            out->hit.u = cu;
            out->hit.v = cv;
            out->hit.cursorU = cu;
            out->hit.cursorV = cv;
            out->hit.px = cPx;
            out->hit.py = cPy;
            out->clickState = 2;
            // Seeking is no edit of the palette's settings
            out->valueEditHint = onDock ? 0 : 1;
            out->claimed = 1;
            out->claimedHand = sh;
            out->claimedHover = HOVER_PALETTE;
            out->claimedU = out->hit.cursorU;
            out->claimedV = out->hit.cursorV;
            out->nearRayActive = st->nearRayActive;
            return;
        }
        out->nextSliderDragging = 0;
        out->nextSliderHand = -1;
        st->sliderOnDock = 0;
    }

    if (!in->renderPose.inputAllowed || in->screenAdjustActive || in->grabMode != 0) {
        // Q5: Even when st->open == 1, if palette was visually culled/fading out, swallow
        // trigger clicks landing on its last pose for 300 ms so video is not paused!
        if (!in->renderPose.inputAllowed && !in->screenAdjustActive && in->grabMode == 0) {
            tryPostFadeSwallow(st, in, out);
        }
        st->pressLockActive = 0;
        st->pressLockHand = -1;
        paletteHandRowDragStep(st, 0, -1, zero, zero);
        return;
    }

    int activeBits = in->activeRowMask & 0x0F;

    // 2.5 Debug-only hand-tracking index-finger poke OR debug-only controller poke (P2, §6.3, §8 #43)
    int opH = paletteOpHand(st);
    if (in->handTracking && st->debugHandPokeEnabled && opH >= 0 && opH < 2 && in->indexTipValid[opH]) {
        PaletteHit pokeHit;
        int pEdge = 0, rEdge = 0;
        if (palettePokeStep(st, in->renderPose.pose, in->indexTipPos[opH], 1,
                            activeBits, 0, 0, in->nowNs, &pokeHit, &pEdge, &rEdge)) {
            out->hit = pokeHit;
            out->claimed = 1;
            out->claimedHand = opH;
            out->claimedHover = HOVER_PALETTE;
            out->claimedU = pokeHit.cursorU;
            out->claimedV = pokeHit.cursorV;
            out->nearRayActive = 1;
            // P2: Swallow pinch on the poking hand so reaching/poking never leaks a pinch click!
            out->swallowHand = opH;
            if (pEdge) {
                if (pokeHit.zone == PALETTE_HIT_PIN) {
                    paletteTogglePin(st, head, in->handTracking, in->nowNs);
                    out->clickSound = 1;
                }
                else {
                    out->clickState = 1;
                    out->clickPx = pokeHit.px;
                    out->clickPy = pokeHit.py;
                    out->clickSound = 1;
                }
            }
            else if (st->pokePressed && pokeHit.zone == PALETTE_HIT_ROW) {
                out->clickState = 2;
                out->valueEditHint = pokeHit.rowAdjustable ? 1 : 0;
            }
            return;
        }
    }
    else if (!in->handTracking && st->debugPokeEnabled && opH >= 0 && opH < 2 && in->aimValid[opH]) {
        Vec3 tip = { in->aimPoses[opH].position.x, in->aimPoses[opH].position.y,
                     in->aimPoses[opH].position.z };
        PaletteHit pokeHit;
        int pEdge = 0, rEdge = 0;
        if (palettePokeStep(st, in->renderPose.pose, tip, 1, activeBits, 1,
                            in->triggerDown[opH], in->nowNs, &pokeHit, &pEdge, &rEdge)) {
            out->hit = pokeHit;
            out->claimed = 1;
            out->claimedHand = opH;
            out->claimedHover = HOVER_PALETTE;
            out->claimedU = pokeHit.cursorU;
            out->claimedV = pokeHit.cursorV;
            out->nearRayActive = 1;
            out->hapticHand = opH;
            if (pEdge) {
                out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                out->clickSound = 1;
                out->swallowHand = opH;
                if (pokeHit.zone == PALETTE_HIT_PIN) {
                    paletteTogglePin(st, head, 0, in->nowNs);
                }
                else {
                    out->clickState = 1;
                    out->clickPx = pokeHit.px;
                    out->clickPy = pokeHit.py;
                }
            }
            return;
        }
    }

    // 3. Q3: Pick ONE winning candidate source via pure side-effect-free probe FIRST, then step
    //    paletteNearRayStep ONCE so two rays on a pinned palette never corrupt shared 1-Euro/hover/lookback state!
    int cands[3];
    int candCount = 0;
    if (in->handTracking) {
        cands[candCount++] = 1; // HAND_RIGHT
        cands[candCount++] = 0; // HAND_LEFT
        cands[candCount++] = 2; // SRC_GAZE
    }
    else {
        int palH = paletteMountHand(st);
        cands[candCount++] = opH;
        if (st->pinned) {
            cands[candCount++] = palH;
        }
    }

    int chosenSrc = -1;
    // Keep active release-lock hand sticky while trigger is held if it still hits
    if (st->pressLockActive && st->pressLockHand >= 0 && st->pressLockHand < 3) {
        for (int i = 0; i < candCount; i++) {
            int s = cands[i];
            if (s == st->pressLockHand && in->canPoint[s] && in->aimValid[s]
                    && probeCandidateNearRay(st, in->renderPose.pose, in->aimPoses[s],
                                             s == st->activeRaySrc) == 1) {
                chosenSrc = s;
                break;
            }
        }
    }
    if (chosenSrc < 0) {
        for (int i = 0; i < candCount; i++) {
            int s = cands[i];
            if (!in->canPoint[s] || !in->aimValid[s]) {
                continue;
            }
            if (probeCandidateNearRay(st, in->renderPose.pose, in->aimPoses[s],
                                      s == st->activeRaySrc) == 1) {
                chosenSrc = s;
                break;
            }
        }
    }

    int hitAnyInterior = 0;
    if (chosenSrc >= 0) {
        if (chosenSrc != st->activeRaySrc) {
            resetNearRayCursorOnly(st);
            st->activeRaySrc = chosenSrc;
        }
        int src = chosenSrc;
        PaletteHit hit;
        paletteNearRayStep(st, in->renderPose.pose, in->aimPoses[src], activeBits,
                           in->dt, in->nowNs, &hit);
        if (hit.zone != PALETTE_HIT_NONE) {
            out->hit = hit;
            out->claimed = 1;
            out->claimedHand = src;
            out->claimedU = hit.cursorU;
            out->claimedV = hit.cursorV;
            out->nearRayActive = hit.nearRay;
            // Ray-hand-only haptics (§6.3): NEVER vibrate the mount hand when hand-mounted!
            out->hapticHand = (!st->pinned && src == paletteMountHand(st)) ? opH : src;

            if (hit.zone == PALETTE_HIT_DEADZONE) {
                out->claimedHover = HOVER_PALETTE_DEADZONE;
                if (in->triggerEdge[src]) {
                    out->swallowHand = src;
                }
                // If a release-lock press was active, check whether release still lands within 32 texel!
                if (st->pressLockActive && st->pressLockHand == src && !in->triggerDown[src]) {
                    float curPx = hit.u * (float)PALETTE_TEX_W;
                    float curPy = hit.v * (float)PALETTE_TEX_H;
                    if (paletteInsideReleaseLock(st->pressLockZone, st->pressLockIndex, curPx, curPy)) {
                        out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                        out->clickSound = 1;
                        if (st->pressLockZone == PALETTE_HIT_PIN) {
                            paletteTogglePin(st, head, in->handTracking, in->nowNs);
                        }
                        else {
                            out->clickState = 1;
                            out->clickPx = st->pressLockPx;
                            out->clickPy = st->pressLockPy;
                        }
                    }
                    st->pressLockActive = 0;
                    st->pressLockHand = -1;
                }
                st->prevHitOnPanel = 0;
                st->prevTargetZone = PALETTE_HIT_NONE;
                st->prevTargetIndex = -1;
            }
            else {
                hitAnyInterior = 1;
                out->claimedHover = HOVER_PALETTE;

                // §6.3 ray-hand-only hover haptics: land on panel (5 ms/0.15) & switch target (5 ms/0.20)
                if (!in->handTracking) {
                    if (!st->prevHitOnPanel) {
                        out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_LAND);
                    }
                    else if ((hit.zone == PALETTE_HIT_ROW || hit.zone == PALETTE_HIT_TAB
                              || hit.zone == PALETTE_HIT_PIN || hit.zone == PALETTE_HIT_DOCK)
                             && (hit.zone != st->prevTargetZone || hit.index != st->prevTargetIndex)) {
                        out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_ROW);
                    }
                }
                st->prevHitOnPanel = 1;
                st->prevTargetZone = hit.zone;
                st->prevTargetIndex = hit.index;

                // Controller grip on palette: detach from hand & drag reposition (§6.3)
                int gripEdge = !in->handTracking && src < 2
                        && in->grabVal[src] > in->pressOn && !in->grabDown[src];
                int dragStarted = 0;
                if (gripEdge) {
                    st->pressLockActive = 0;
                    st->pressLockHand = -1;
                    paletteStartDrag(st, in->aimPoses[src], head, 1, in->nowNs);
                    out->nextDragHand = src;
                    out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_TICK);
                    out->clickSound = 1;
                    dragStarted = 1;
                }
                else if (in->handTracking && hit.zone == PALETTE_HIT_DRAGBAR && in->triggerEdge[src]) {
                    // Hand-tracking pinch on top blank bar: drag reposition
                    paletteStartDrag(st, in->aimPoses[src], head, 0, in->nowNs);
                    out->nextDragHand = src;
                    out->swallowHand = src;
                    dragStarted = 1;
                }

                if (!dragStarted) {
                    // F2: Press starts at exact drawn cursor (no 60 ms lookback).
                    // Sliders enter immediate drag capture; discrete controls use uniform press-lock
                    // (both near & far rays) so a press stays on its control until release without
                    // moving the cursor.
                    if (in->triggerEdge[src]) {
                        out->swallowHand = src;
                        float pressPx = hit.px;
                        float pressPy = hit.py;
                        int pressZone = PALETTE_HIT_OTHER;
                        int pressIdx = -1;
                        classifyPointStrict(pressPx, pressPy, &pressZone, &pressIdx);

                        int isSlider = !in->handTracking && pressZone == PALETTE_HIT_ROW
                                && isSliderPressAt(in->activeRowMask, pressIdx, pressPx);
                        // The dock's seek track takes hold like a slider, the press itself
                        // where the scrub starts; a tracked hand's pinch is a tap to seek
                        int isDockScrub = !in->handTracking && pressZone == PALETTE_HIT_DOCK
                                && paletteDockTrackPressAt(st, pressPx, pressPy);

                        if (isSlider || isDockScrub) {
                            st->hoverIndex = pressIdx;
                            st->sliderOnDock = isDockScrub;
                            out->clickState = 1;
                            out->clickPx = pressPx;
                            out->clickPy = pressPy;
                            out->nextSliderDragging = 1;
                            out->nextSliderHand = src;
                            out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                            out->clickSound = 1;
                            st->pressLockActive = 0;
                            st->pressLockHand = -1;
                        }
                        else if (!in->handTracking && in->triggerDown[src]) {
                            st->pressLockActive = 1;
                            st->pressLockHand = src;
                            st->pressLockZone = pressZone;
                            st->pressLockIndex = pressIdx;
                            st->pressLockPx = pressPx;
                            st->pressLockPy = pressPy;
                        }
                        else if (pressZone == PALETTE_HIT_PIN) {
                            paletteTogglePin(st, head, in->handTracking, in->nowNs);
                            out->clickSound = 1;
                            out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                        }
                        else {
                            out->clickState = 1;
                            out->clickPx = pressPx;
                            out->clickPy = pressPy;
                            out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                            out->clickSound = 1;
                        }
                    }
                    else if (st->pressLockActive && st->pressLockHand == src) {
                        if (in->triggerDown[src]) {
                            out->swallowHand = src;
                        }
                        else {
                            if (paletteInsideReleaseLock(st->pressLockZone, st->pressLockIndex,
                                                         hit.px, hit.py)) {
                                out->hapticKind = paletteMergeHaptic(out->hapticKind,
                                                                     PALETTE_HAPTIC_CLICK);
                                out->clickSound = 1;
                                if (st->pressLockZone == PALETTE_HIT_PIN) {
                                    paletteTogglePin(st, head, in->handTracking, in->nowNs);
                                }
                                else {
                                    out->clickState = 1;
                                    out->clickPx = st->pressLockPx;
                                    out->clickPy = st->pressLockPy;
                                }
                            }
                            st->pressLockActive = 0;
                            st->pressLockHand = -1;
                        }
                    }

                    // Hand-tracking horizontal row value drag: 8 mm = 1 discrete step (§6.3)
                    if (in->handTracking && hit.zone == PALETTE_HIT_ROW && hit.rowAdjustable && src < 2) {
                        Vec3 rxLocal = { 1.0f, 0.0f, 0.0f };
                        Vec3 paletteRight = quatRotate(in->renderPose.pose.orientation, rxLocal);
                        out->rowStep = paletteHandRowDragStep(st, in->triggerDown[src], hit.index,
                                                              in->handDragPos[src], paletteRight);
                        if (out->rowStep != 0) {
                            out->valueEditHint = 1;
                        }
                    }
                    else {
                        paletteHandRowDragStep(st, 0, -1, zero, zero);
                    }
                }
            }
        }
    }
    else {
        // F2: No candidate hits [0..1] x [0..1] panel.
        resetNearRayCursorOnly(st);
        st->activeRaySrc = -1;
    }

    if (!hitAnyInterior) {
        if (st->pressLockActive && st->pressLockHand >= 0 && st->pressLockHand < 3) {
            int ph = st->pressLockHand;
            if (in->triggerDown[ph]) {
                // Keep press locked on its control until release without moving cursor
                out->swallowHand = ph;
            }
            else {
                // On release after minor recoil past an edge control (e.g. Pin/Tab0), commit if
                // within the 32 px release-lock tolerance; otherwise cancel cleanly.
                float ru = 0.0f, rv = 0.0f;
                if (in->aimValid[ph]
                        && screenProject(in->aimPoses[ph], in->renderPose.pose,
                                         paletteWidthM(st), paletteHeightM(st), 0.0f, 0, &ru, &rv)
                        && paletteInsideReleaseLock(st->pressLockZone, st->pressLockIndex,
                                                    ru * (float)PALETTE_TEX_W,
                                                    rv * (float)PALETTE_TEX_H)) {
                    out->hapticKind = paletteMergeHaptic(out->hapticKind, PALETTE_HAPTIC_CLICK);
                    out->clickSound = 1;
                    if (st->pressLockZone == PALETTE_HIT_PIN) {
                        paletteTogglePin(st, head, in->handTracking, in->nowNs);
                    }
                    else {
                        out->clickState = 1;
                        out->clickPx = st->pressLockPx;
                        out->clickPy = st->pressLockPy;
                    }
                }
                st->pressLockActive = 0;
                st->pressLockHand = -1;
            }
        }
        if (out->hit.zone == PALETTE_HIT_NONE) {
            st->prevHitOnPanel = 0;
            st->prevTargetZone = PALETTE_HIT_NONE;
            st->prevTargetIndex = -1;
        }
        paletteHandRowDragStep(st, 0, -1, zero, zero);
    }
}

void paletteGlueMirrorSticks(const PaletteState* st, const int profileIsController[2],
                             float leftX, float leftY, int leftStickClick,
                             float rightX, float rightY, int rightStickClick,
                             float* outOpX, float* outOpY, int* outOpStickClick,
                             float* outPalX, float* outPalY) {
    int opH = st->open ? paletteOpHand(st) : 1;
    int palH = st->open ? paletteMountHand(st) : 0;
    float xs[2] = { leftX, rightX };
    float ys[2] = { leftY, rightY };
    int clicks[2] = { leftStickClick, rightStickClick };

    if (profileIsController[opH]) {
        *outOpX = xs[opH];
        *outOpY = ys[opH];
        *outOpStickClick = clicks[opH];
    }
    else {
        *outOpX = 0.0f;
        *outOpY = 0.0f;
        *outOpStickClick = 0;
    }
    if (profileIsController[palH]) {
        *outPalX = xs[palH];
        *outPalY = ys[palH];
    }
    else {
        *outPalX = 0.0f;
        *outPalY = 0.0f;
    }
}

int paletteGlueApplyCloseOnB(PaletteState* st, int isClosePaletteB, Vec3 headPos,
                             int gripTracked, int handTracking, int64_t nowNs,
                             int* outClearDrags, int* outUntrackedToast) {
    if (outClearDrags != NULL) {
        *outClearDrags = 0;
    }
    if (outUntrackedToast != NULL) {
        *outUntrackedToast = 0;
    }
    if (!isClosePaletteB || !st->open) {
        return 0;
    }
    int untracked = 0;
    if (!paletteHandleBButton(st, headPos, gripTracked, handTracking, nowNs, &untracked)) {
        return 0;
    }
    if (outUntrackedToast != NULL) {
        *outUntrackedToast = untracked;
    }
    if (outClearDrags != NULL && !untracked) {
        *outClearDrags = 1;
    }
    return 1;
}
