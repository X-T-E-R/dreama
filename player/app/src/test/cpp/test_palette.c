// Host unit tests for xr_palette.c: hand-mounted pose & right-hand mirror,
// 20-deg eye correction & 100 ms LPF, 60-deg angle cull, 160/120 ms fade,
// pin/unpin 200 ms cubic ease-out, Control Bar 20-deg drop @ 0.5 m open,
// +-60 deg reopen cone, 1.5 cm edge deadzone, 20 px hover hysteresis,
// palette-hand suppression, grip & hand-tracking drag, and 40% adjust dimming.

#include "check.h"
#include "hand_bounds.h"
#include "xr_palette.h"
#include "xr_hand.h"
#include "xr_roommesh.h"
#include "xr_screen_ctrl.h"
#include "xr_immersive_math.h"
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define MS(x) ((int64_t)(x) * 1000000LL)

static XrPosef identityPose(float x, float y, float z) {
    XrPosef p;
    memset(&p, 0, sizeof(p));
    p.orientation.w = 1.0f;
    p.position.x = x;
    p.position.y = y;
    p.position.z = z;
    return p;
}

// Aim pose at `origin` pointing along unit `dir`
static XrPosef aimToward(Vec3 origin, Vec3 dir) {
    Vec3 fwd = vecNorm(dir);
    Vec3 zAxis = { -fwd.x, -fwd.y, -fwd.z };
    Vec3 worldUp = { 0.0f, 1.0f, 0.0f };
    Vec3 xAxis = vecCross(worldUp, zAxis);
    if (sqrtf(vecDot(xAxis, xAxis)) < 1e-3f) {
        xAxis.x = 1.0f; xAxis.y = 0.0f; xAxis.z = 0.0f;
    } else {
        xAxis = vecNorm(xAxis);
    }
    Vec3 yAxis = vecNorm(vecCross(zAxis, xAxis));
    XrPosef p;
    p.position.x = origin.x;
    p.position.y = origin.y;
    p.position.z = origin.z;
    p.orientation = quatFromBasis(xAxis, yAxis, zAxis);
    return p;
}

static void testHandMountPoseAndRightHandMirror(void) {
    // Grip sits 0.45 m in front of eye, 0.25 m below eye, 0.15 m left/right
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    XrPosef leftGrip = identityPose(-0.15f, -0.25f, -0.45f);
    XrPosef rightGrip = identityPose(0.15f, -0.25f, -0.45f);

    XrQuaternionf lpfL = { 0, 0, 0, 1 }, lpfR = { 0, 0, 0, 1 };
    int validL = 0, validR = 0;

    XrPosef pL = paletteComputeHandPose(leftGrip, head, 0, &lpfL, &validL, 0.0f);
    XrPosef pR = paletteComputeHandPose(rightGrip, head, 1, &lpfR, &validR, 0.0f);

    CHECK(validL == 1);
    CHECK(validR == 1);
    // Side-held mount: bottom-edge centre offset laterally by +xCm (+14.8 cm on left, -14.8 cm on right)
    float xM = PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT * 0.01f;
    CHECK_NEAR(pL.position.x, -0.15f + xM, 1e-4f);
    CHECK_NEAR(pR.position.x,  0.15f - xM, 1e-4f);
    // Exact horizontal mirror: X is negated, Y and Z are identical
    CHECK_NEAR(pL.position.x, -pR.position.x, 1e-4f);
    CHECK_NEAR(pL.position.y,  pR.position.y, 1e-4f);
    CHECK_NEAR(pL.position.z,  pR.position.z, 1e-4f);

    // 1. Identity grip pose (side-held tablet plane in controller GRIP space):
    // Bottom edge sits at grip (+14.8 cm, +1.0 cm, +0.1 cm) for left hand (nearest edge +4.8 cm).
    // Normal tilts 42 deg from grip +Y toward +Z: n = (0, cos42, sin42); text-up points
    // forward-up: u = (0, sin42, -cos42); no roll: r = (1, 0, 0).
    float tiltRad = PALETTE_MOUNT_TILT_DEG_DEFAULT * (float)M_PI / 180.0f;
    float bottomYM = PALETTE_MOUNT_BOTTOM_Y_CM_DEFAULT * 0.01f;
    float bottomZM = PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT * 0.01f;
    float halfH = PALETTE_H_M * 0.5f;
    float centerYLocal = bottomYM + halfH * sinf(tiltRad);
    float centerZLocal = bottomZM - halfH * cosf(tiltRad);
    CHECK_NEAR(PALETTE_W_M, 0.20f, 1e-5f);
    CHECK_NEAR(PALETTE_H_M, 0.15f, 1e-5f);
    CHECK_NEAR(PALETTE_HAND_CLEARANCE_M, 0.015f, 1e-5f);
    CHECK_NEAR(PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT, 14.8f, 1e-4f);
    CHECK_NEAR(PALETTE_MOUNT_BOTTOM_Y_CM_DEFAULT, 1.0f, 1e-4f);
    CHECK_NEAR(PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT, 0.1f, 1e-4f);
    CHECK_NEAR(PALETTE_MOUNT_TILT_DEG_DEFAULT, 42.0f, 1e-4f);
    CHECK_NEAR(PALETTE_MOUNT_SCALE_DEFAULT, 1.0f, 1e-4f);
    CHECK_NEAR(pL.position.y, -0.25f + centerYLocal, 1e-4f);
    CHECK_NEAR(pL.position.z, -0.45f + centerZLocal, 1e-4f);

    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 rId = quatRotate(pL.orientation, xLocal);
    Vec3 uId = quatRotate(pL.orientation, yLocal);
    Vec3 nId = quatRotate(pL.orientation, zLocal);
    // No roll: right = grip +X for both left and right hands (text reads left-to-right)
    Vec3 rRight = quatRotate(pR.orientation, xLocal);
    CHECK_NEAR(rId.x, 1.0f, 1e-4f);
    CHECK_NEAR(rId.y, 0.0f, 1e-4f);
    CHECK_NEAR(rId.z, 0.0f, 1e-4f);
    CHECK_NEAR(rRight.x, 1.0f, 1e-4f);
    CHECK_NEAR(rRight.y, 0.0f, 1e-4f);
    CHECK_NEAR(rRight.z, 0.0f, 1e-4f);
    CHECK_NEAR(uId.x, 0.0f, 1e-4f);
    CHECK_NEAR(uId.y, sinf(tiltRad), 1e-4f);
    CHECK_NEAR(uId.z, -cosf(tiltRad), 1e-4f);
    CHECK_NEAR(nId.x, 0.0f, 1e-4f);
    CHECK_NEAR(nId.y, cosf(tiltRad), 1e-4f);
    CHECK_NEAR(nId.z, sinf(tiltRad), 1e-4f);

    // Verify bottom edge sits exactly at grip-frame (+0.148, +0.002, -0.001) m
    float botX = pL.position.x - halfH * uId.x;
    float botY = pL.position.y - halfH * uId.y;
    float botZ = pL.position.z - halfH * uId.z;
    CHECK_NEAR(botX, -0.15f + xM, 1e-4f);
    CHECK_NEAR(botY, -0.25f + bottomYM, 1e-4f);
    CHECK_NEAR(botZ, -0.45f + bottomZM, 1e-4f);

    // 2. Yaw +90 deg grip pose (controller pointing along -X):
    // Local (xM, cy, cz) rotates to (+cz, cy, -xM); normal (0, cos42, sin42) rotates to (+sin42, cos42, 0).
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef yaw90Grip = identityPose(-0.10f, -0.20f, -0.50f);
    yaw90Grip.orientation = axisAngleQuat(up, (float)M_PI * 0.5f);
    XrPosef pYaw90 = paletteComputeHandPose(yaw90Grip, head, 0, NULL, NULL, 0.0f);
    CHECK_NEAR(pYaw90.position.x, -0.10f + centerZLocal, 1e-4f);
    CHECK_NEAR(pYaw90.position.y, -0.20f + centerYLocal, 1e-4f);
    CHECK_NEAR(pYaw90.position.z, -0.50f - xM, 1e-4f);
    Vec3 nYaw90 = quatRotate(pYaw90.orientation, zLocal);
    Vec3 uYaw90 = quatRotate(pYaw90.orientation, yLocal);
    CHECK_NEAR(nYaw90.x, sinf(tiltRad), 1e-4f);
    CHECK_NEAR(nYaw90.y, cosf(tiltRad), 1e-4f);
    CHECK_NEAR(nYaw90.z, 0.0f, 1e-4f);
    CHECK_NEAR(uYaw90.x, -cosf(tiltRad), 1e-4f);
    CHECK_NEAR(uYaw90.y, sinf(tiltRad), 1e-4f);
    CHECK_NEAR(uYaw90.z, 0.0f, 1e-4f);

    // 3. Pitched +45 deg (tilted back toward viewer) AND -45 deg (pitched forward):
    // Centre and normal rotate rigidly with grip orientation around local +X.
    Vec3 localX = { 1.0f, 0.0f, 0.0f };
    float deg45 = 45.0f * (float)M_PI / 180.0f;
    XrPosef pitchUp45 = identityPose(0.0f, -0.20f, -0.45f);
    pitchUp45.orientation = axisAngleQuat(localX, deg45);
    XrPosef pUp45 = paletteComputeHandPose(pitchUp45, head, 0, NULL, NULL, 0.0f);
    CHECK_NEAR(pUp45.position.x, xM, 1e-4f);
    CHECK_NEAR(pUp45.position.y, -0.20f + centerYLocal * cosf(deg45) - centerZLocal * sinf(deg45), 1e-4f);
    CHECK_NEAR(pUp45.position.z, -0.45f + centerYLocal * sinf(deg45) + centerZLocal * cosf(deg45), 1e-4f);
    Vec3 nUp45 = quatRotate(pUp45.orientation, zLocal);
    float tiltUpRad = tiltRad + deg45; // 42 + 45 = 87 deg from +Y toward +Z
    CHECK_NEAR(nUp45.x, 0.0f, 1e-4f);
    CHECK_NEAR(nUp45.y, cosf(tiltUpRad), 1e-4f);
    CHECK_NEAR(nUp45.z, sinf(tiltUpRad), 1e-4f);

    XrPosef pitchFwd45 = identityPose(0.0f, -0.20f, -0.45f);
    pitchFwd45.orientation = axisAngleQuat(localX, -deg45);
    XrPosef pFwd45 = paletteComputeHandPose(pitchFwd45, head, 0, NULL, NULL, 0.0f);
    CHECK_NEAR(pFwd45.position.x, xM, 1e-4f);
    CHECK_NEAR(pFwd45.position.y, -0.20f + centerYLocal * cosf(deg45) + centerZLocal * sinf(deg45), 1e-4f);
    CHECK_NEAR(pFwd45.position.z, -0.45f - centerYLocal * sinf(deg45) + centerZLocal * cosf(deg45), 1e-4f);
    Vec3 nFwd45 = quatRotate(pFwd45.orientation, zLocal);
    float tiltFwdRad = tiltRad - deg45; // 20 - 45 = -25 deg from +Y toward +Z
    CHECK_NEAR(nFwd45.x, 0.0f, 1e-4f);
    CHECK_NEAR(nFwd45.y, cosf(tiltFwdRad), 1e-4f);
    CHECK_NEAR(nFwd45.z, sinf(tiltFwdRad), 1e-4f);

    // 4. Rigid tracking (zero multi-frame lag): sudden 30 deg wrist jump + 20 cm translation
    // lands on exact target pose on the very first frame (<= 1 frame lag, zero LPF tail).
    XrQuaternionf lpf = { 0, 0, 0, 1 };
    int lpfOk = 0;
    (void)paletteComputeHandPose(leftGrip, head, 0, &lpf, &lpfOk, 0.011f);
    XrPosef jumpedGrip = leftGrip;
    jumpedGrip.position.x += 0.20f;
    jumpedGrip.orientation = axisAngleQuat(up, 30.0f * (float)M_PI / 180.0f);
    XrPosef p1 = paletteComputeHandPose(jumpedGrip, head, 0, &lpf, &lpfOk, 0.011f);
    XrPosef pTarget = paletteComputeHandBasePose(jumpedGrip, 0, 0);
    CHECK_NEAR(p1.position.x, pTarget.position.x, 1e-5f);
    CHECK_NEAR(p1.position.y, pTarget.position.y, 1e-5f);
    CHECK_NEAR(p1.position.z, pTarget.position.z, 1e-5f);
    Vec3 n1 = quatRotate(p1.orientation, zLocal);
    Vec3 nT = quatRotate(pTarget.orientation, zLocal);
    CHECK_NEAR(n1.x, nT.x, 1e-5f);
    CHECK_NEAR(n1.y, nT.y, 1e-5f);
    CHECK_NEAR(n1.z, nT.z, 1e-5f);
}

static void testTrackingFadeAndNoAngleCullInControllerMode(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef grip = identityPose(-0.15f, -0.25f, -0.45f);
    PaletteRenderPose rp;

    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);

    // Mid-way through 150 ms open fade (75 ms -> alpha ~0.5, scale ~0.98)
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1075), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK(rp.inputAllowed == 1);
    CHECK_NEAR(rp.alpha, 0.5f, 0.05f);
    CHECK_NEAR(rp.scale, 0.98f, 0.005f);

    // Complete 150 ms fade -> alpha == 1.0, scale == 1.0
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);
    CHECK_NEAR(rp.scale, 1.0f, 1e-4f);

    // F1: Turning controller away 180 deg does NOT angle-cull in controller mode (always attached!)
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef flippedGrip = grip;
    flippedGrip.orientation = axisAngleQuat(up, (float)M_PI);
    for (int i = 0; i < 40; i++) {
        paletteStepPoseAndFade(&st, head, flippedGrip, 1, 1, 0, 0, 0.02f, MS(1220 + i * 20), 1, &rp);
    }
    CHECK(rp.inputAllowed == 1);
    CHECK(rp.visible == 1);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);

    // Close palette (e.g. tracking loss or user long-press hide): 250 ms fade out from alpha=1
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);
    paletteClose(&st, MS(1200));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1325), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK(rp.inputAllowed == 0);
    CHECK_NEAR(rp.alpha, 0.5f, 0.05f);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1460), 1, &rp);
    CHECK(rp.visible == 0);
    CHECK_NEAR(rp.alpha, 0.0f, 1e-4f);
}

static void testPinInPlaceUnpinFlyBackAndHandTracking(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef grip = identityPose(-0.20f, -0.25f, -0.45f);
    PaletteRenderPose rp;

    // Show on hand first and settle pose
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK(st.open == 1 && st.pinned == 0);
    XrPosef handPoseBeforePin = st.currentPose;

    // F1: Pin in place stays floating at the EXACT current pose & same size (no jump/re-orient!)
    paletteTogglePin(&st, headPos, 0, MS(1300));
    CHECK(st.pinned == 1);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK_NEAR(st.pinnedPose.position.x, handPoseBeforePin.position.x, 1e-5f);
    CHECK_NEAR(st.pinnedPose.position.y, handPoseBeforePin.position.y, 1e-5f);
    CHECK_NEAR(st.pinnedPose.position.z, handPoseBeforePin.position.z, 1e-5f);
    CHECK_NEAR(st.pinnedPose.orientation.x, handPoseBeforePin.orientation.x, 1e-5f);
    CHECK_NEAR(st.pinnedPose.orientation.y, handPoseBeforePin.orientation.y, 1e-5f);
    CHECK_NEAR(st.pinnedPose.orientation.z, handPoseBeforePin.orientation.z, 1e-5f);
    CHECK_NEAR(st.pinnedPose.orientation.w, handPoseBeforePin.orientation.w, 1e-5f);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1316), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    CHECK_NEAR(rp.scale, 1.0f, 1e-4f);

    // Unpin -> flies back to hand over 200 ms cubic ease-out (PALETTE_ANIM_TO_HAND)
    paletteTogglePin(&st, headPos, 0, MS(1600));
    CHECK(st.pinned == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1700), 1, &rp);
    CHECK(rp.inputAllowed == 0);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1810), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK(rp.inputAllowed == 1);

    // Hand-tracking mode: unchanged (opens pinned in front, top-right button × closes it)
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, grip, 0, 1, MS(3000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(st.handTrackingMode == 1);
    float dropRad = PALETTE_PIN_DROP_DEG * (float)M_PI / 180.0f;
    CHECK_NEAR(st.pinnedPose.position.z, -PALETTE_PIN_DIST_M * cosf(dropRad), 1e-4f);
    CHECK(paletteNormalAngleDeg(st.pinnedPose, headPos) < 1.0f);
    paletteTogglePin(&st, headPos, 1, MS(3100));
    CHECK(st.open == 0);
}

static void testStrictNoSnapNoDeadzoneNoStickyHover(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    PaletteHit hit;

    // F2: 1 mm outside panel edge (+0.101 m) -> PALETTE_HIT_NONE (zero deadzone / snap band!)
    Vec3 dirJustOut = { PALETTE_W_M * 0.5f + 0.001f, 0.0f, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirJustOut), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);

    // 8 mm outside panel edge -> also PALETTE_HIT_NONE (old 1.5 cm deadzone removed)
    Vec3 dirDead = { 0.108f, 0.0f, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirDead), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);

    // Aim squarely at Tab 0 center -> exact hit on Tab 0, cursor == exact hit
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab0 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 dirTab0 = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTab0) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirTab0), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_TAB);
    CHECK(hit.index == 0);
    CHECK_NEAR(hit.cursorU, hit.u, 1e-5f);
    CHECK_NEAR(hit.cursorV, hit.v, 1e-5f);

    // F2: Move just 4 px below Tab 0 bottom -> IMMEDIATELY leaves Tab 0 (zero 20 px sticky hover!)
    float vBelow4 = (PALETTE_TAB_Y + PALETTE_TAB_H + 4.0f) / (float)PALETTE_TEX_H;
    Vec3 dirLeave = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vBelow4) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirLeave), 0xF, &hit);
    CHECK(hit.zone != PALETTE_HIT_TAB);
    CHECK_NEAR(hit.cursorV, vBelow4, 1e-3f);

    // Row hit with activeRowMask: row 2 adjustable only when bit 2 is set, and cursorV is NOT centerline-snapped!
    float uRow = 0.5f;
    float vRow2Top = (PALETTE_ROW_Y0 + 2.0f * PALETTE_ROW_H + 15.0f) / (float)PALETTE_TEX_H;
    Vec3 dirRow2 = { (uRow - 0.5f) * PALETTE_W_M, (0.5f - vRow2Top) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirRow2), 0xB, &hit);
    CHECK(hit.zone == PALETTE_HIT_ROW);
    CHECK(hit.index == 2);
    CHECK(hit.rowAdjustable == 0);
    CHECK_NEAR(hit.cursorV, vRow2Top, 1e-3f);

    paletteRayHit(&st, panel, aimToward(eye, dirRow2), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_ROW);
    CHECK(hit.index == 2);
    CHECK(hit.rowAdjustable == 1);
    CHECK_NEAR(hit.cursorV, vRow2Top, 1e-3f);
}

static void testHandSuppressionAndDragging(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef grip = identityPose(-0.15f, -0.20f, -0.45f);

    // Closed -> neither hand suppressed
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);
    CHECK(paletteShouldSuppressHand(&st, 1, 0) == 0);

    // Open on left hand (default) -> hand 0 suppressed, hand 1 operates
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    CHECK(paletteMountHand(&st) == 0);
    CHECK(paletteOpHand(&st) == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 1);
    CHECK(paletteShouldSuppressHand(&st, 1, 0) == 0);

    // Swap to right hand -> hand 1 suppressed, hand 0 operates
    paletteSetHand(&st, 1);
    CHECK(paletteMountHand(&st) == 1);
    CHECK(paletteOpHand(&st) == 0);
    CHECK(paletteShouldSuppressHand(&st, 1, 0) == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);

    // Hand-tracking -> never suppresses either hand
    CHECK(paletteShouldSuppressHand(&st, 1, 1) == 0);

    // Grip detach & drag: detaches into pinned state and moves panel while keeping upright
    XrPosef aimStart = identityPose(0.15f, -0.15f, -0.25f);
    paletteStartDrag(&st, aimStart, headPos, 1, MS(1200));
    CHECK(st.pinned == 1);
    CHECK(st.dragging == 1);
    // Pinned -> mount hand is no longer suppressed!
    CHECK(paletteShouldSuppressHand(&st, 1, 0) == 0);

    XrPosef aimMoved = identityPose(0.35f, -0.05f, -0.25f);
    float oldX = st.pinnedPose.position.x;
    paletteStepDrag(&st, aimMoved, headPos);
    CHECK(st.pinnedPose.position.x > oldX + 0.15f);
    CHECK(paletteNormalAngleDeg(st.pinnedPose, headPos) < 1.0f);
    paletteEndDrag(&st);
    CHECK(st.dragging == 0);

    // Hand-tracking 8 mm horizontal row drag
    Vec3 rightAxis = { 1.0f, 0.0f, 0.0f };
    Vec3 h0 = { 0.0f, 0.0f, -0.40f };
    CHECK(paletteHandRowDragStep(&st, 1, 1, h0, rightAxis) == 0);
    Vec3 h5mm = { 0.005f, 0.0f, -0.40f };
    CHECK(paletteHandRowDragStep(&st, 1, 1, h5mm, rightAxis) == 0);
    Vec3 h9mm = { 0.009f, 0.0f, -0.40f };
    CHECK(paletteHandRowDragStep(&st, 1, 1, h9mm, rightAxis) == 1);
    // Anchor advanced by 8 mm, so moving to -10 mm (-18 mm from 8 mm anchor) emits -2 steps
    Vec3 hNeg = { -0.010f, 0.0f, -0.40f };
    CHECK(paletteHandRowDragStep(&st, 1, 1, hNeg, rightAxis) == -2);
    // Release resets drag cleanly
    CHECK(paletteHandRowDragStep(&st, 0, -1, hNeg, rightAxis) == 0);
    CHECK(st.handRowDragging == 0);
}

static void testScreenAdjustDimmingAndLayerPredicate(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef grip = identityPose(-0.15f, -0.20f, -0.45f);
    PaletteRenderPose rp;

    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    // With colorScale supported: screenAdjustActive dims alpha to 40%, dimFallback = 0
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 1, 0.016f, MS(1300), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK_NEAR(rp.alpha, PALETTE_DIM_ALPHA, 1e-4f);
    CHECK(rp.dimFallback == 0);

    // Without colorScale extension: alpha stays 1.0 and dimFallback = 1 triggers Java 40% redraw
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 1, 0.016f, MS(1320), 0, &rp);
    CHECK(rp.visible == 1);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);
    CHECK(rp.dimFallback == 1);

    // Layer predicate matches xr_layers.c single-layer submission
    CHECK(paletteShowLayer(1, 1, 1, 0.4f) == 1);
    CHECK(paletteShowLayer(0, 1, 1, 1.0f) == 0);
    CHECK(paletteShowLayer(1, 0, 1, 1.0f) == 0);
    CHECK(paletteShowLayer(1, 1, 0, 1.0f) == 0);
    CHECK(paletteShowLayer(1, 1, 1, 0.0f) == 0);
}

// G2 review #4 & Should-Fix #3/#4: dimmer gated on localMedia, SBS/OU stops depth
// inference, and Full-SBS / Full-OU single-eye aspect ratio heuristic.
static void testDimmerDepthGatingAndStereoAspect(void) {
    // Passthrough dimmer MUST NOT fire in PC streaming (localMedia == 0)
    CHECK(paletteShowDimmerLayer(0, 0, 1, 1, 1) == 0);
    CHECK(paletteShowDimmerLayer(1, 0, 1, 1, 1) == 1);
    CHECK(paletteShowDimmerLayer(1, 1, 1, 1, 1) == 0); // mutually exclusive with 3D room
    CHECK(paletteShowDimmerLayer(1, 0, 0, 1, 1) == 0); // void/non-passthrough
    CHECK(paletteShowDimmerLayer(1, 0, 1, 0, 1) == 0); // dim off
    CHECK(paletteShowDimmerLayer(1, 0, 1, 1, 0) == 0); // art not ready

    // Depth inference only runs when stereoMode != OFF, stereoLive == 1, AUTO, and !depthGaveUp
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_MODEL, 1, STEREO_SRC_AUTO, 0) == 1);
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_MODEL, 1, STEREO_SRC_AUTO, 1) == 0);
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_MODEL, 1, STEREO_SRC_SBS, 0) == 0);
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_MODEL, 1, STEREO_SRC_OU, 0) == 0);
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_MODEL, 0, STEREO_SRC_AUTO, 0) == 0);
    CHECK(paletteNeedsDepthInference(DEPTH_MODE_OFF, 1, STEREO_SRC_AUTO, 0) == 0);

    // Swapchain stereo sizing: local 2D starts single-wide, upgrades on 3D ON or SBS/OU;
    // PC streaming keeps legacy stereoMode != OFF behavior untouched.
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_OFF, 0, STEREO_SRC_AUTO, 0) == 0);
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_MODEL, 0, STEREO_SRC_AUTO, 0) == 0);
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_MODEL, 1, STEREO_SRC_AUTO, 0) == 1);
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_MODEL, 1, STEREO_SRC_AUTO, 1) == 0);
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_OFF, 0, STEREO_SRC_SBS, 0) == 1);
    CHECK(paletteNeedStereoSwapchain(1, DEPTH_MODE_OFF, 0, STEREO_SRC_OU, 1) == 1);
    CHECK(paletteNeedStereoSwapchain(0, DEPTH_MODE_OFF, 0, STEREO_SRC_AUTO, 0) == 0);
    CHECK(paletteNeedStereoSwapchain(0, DEPTH_MODE_MODEL, 0, STEREO_SRC_AUTO, 0) == 1);

    // Haptic priority merge: LIMIT > DETENT > TICK > NONE (weaker tick never clobbers detent/limit)
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_NONE, PALETTE_HAPTIC_TICK) == PALETTE_HAPTIC_TICK);
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_DETENT, PALETTE_HAPTIC_TICK) == PALETTE_HAPTIC_DETENT);
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_TICK, PALETTE_HAPTIC_DETENT) == PALETTE_HAPTIC_DETENT);
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_DETENT, PALETTE_HAPTIC_LIMIT) == PALETTE_HAPTIC_LIMIT);
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_LIMIT, PALETTE_HAPTIC_DETENT) == PALETTE_HAPTIC_LIMIT);
    CHECK(paletteMergeHaptic(PALETTE_HAPTIC_DETENT, PALETTE_HAPTIC_NONE) == PALETTE_HAPTIC_DETENT);

    // Aspect ratio: Full-SBS 3840x1080 -> 16:9 per eye (0.5625), Half-SBS 1920x1080 -> 0.5625
    CHECK_NEAR(paletteVideoHeightOverWidth(3840, 1080, STEREO_SRC_SBS), 9.0f / 16.0f, 1e-4f);
    CHECK_NEAR(paletteVideoHeightOverWidth(1920, 1080, STEREO_SRC_SBS), 9.0f / 16.0f, 1e-4f);
    // Full-OU 1920x2160 -> 16:9 per eye (0.5625), Half-OU 1920x1080 -> 0.5625
    CHECK_NEAR(paletteVideoHeightOverWidth(1920, 2160, STEREO_SRC_OU), 9.0f / 16.0f, 1e-4f);
    CHECK_NEAR(paletteVideoHeightOverWidth(1920, 1080, STEREO_SRC_OU), 9.0f / 16.0f, 1e-4f);
    // AUTO uses raw frame aspect
    CHECK_NEAR(paletteVideoHeightOverWidth(3840, 1080, STEREO_SRC_AUTO), 1080.0f / 3840.0f, 1e-4f);
    // 2.39:1 cinema Half-SBS (2560x1072, ratio ~2.388 < 2.60) stays Half-SBS; Full-SBS (5120x1072) halves width
    CHECK_NEAR(paletteVideoHeightOverWidth(2560, 1072, STEREO_SRC_SBS), 1072.0f / 2560.0f, 1e-4f);
    CHECK_NEAR(paletteVideoHeightOverWidth(5120, 1072, STEREO_SRC_SBS), 2144.0f / 5120.0f, 1e-4f);
}

// G2 review #7: lifting palette-hand suppression while trigger or grip is still held
// MUST NOT produce a phantom click/grab until physically released below PRESS_OFF.
static void testSuppressReleaseLatchNoPhantomEdge(void) {
    PaletteState st;
    PaletteSuppressLatch latch;
    paletteInit(&st);
    paletteSuppressLatchReset(&latch);

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef grip = identityPose(-0.15f, -0.20f, -0.45f);
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));

    // Frame 1: palette open on left hand (0), user holds BOTH left trigger and left grip
    PalettePreGlueIn in;
    PalettePreGlueOut out;
    memset(&in, 0, sizeof(in));
    in.headPose = head;
    in.gripPose = grip;
    in.gripValid = 1;
    in.gripTracked = 1;
    in.colorScaleSupported = 1;
    in.dt = 0.016f;
    in.nowNs = MS(1200);
    in.rawTriggerDown[0] = 1;
    in.rawTriggerVal[0] = 0.95f;
    in.rawGripVal[0] = 0.90f;
    in.pressOff = 0.35f;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(out.suppressRay[0] == 1);
    CHECK(out.blockTrigger[0] == 1);
    CHECK(out.blockGrip[0] == 1);
    CHECK(latch.triggerWaitRelease[0] == 1);
    CHECK(latch.gripWaitRelease[0] == 1);

    // Frame 2: palette pins (or hides) while left trigger & left grip are STILL held!
    in.nowNs = MS(1216);
    in.pinToggleRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 1 && st.pinned == 1);
    CHECK(out.suppressRay[0] == 0);
    // Latched: MUST stay blocked so readSources/applyGrab cannot emit phantom edges!
    CHECK(out.blockTrigger[0] == 1);
    CHECK(out.blockGrip[0] == 1);

    // Frame 3: trigger dips to 0.50 (> PRESS_OFF) and grip stays 0.45 (> PRESS_OFF) -> still blocked
    in.pinToggleRequested = 0;
    in.nowNs = MS(1232);
    in.rawTriggerDown[0] = 0;
    in.rawTriggerVal[0] = 0.50f;
    in.rawGripVal[0] = 0.45f;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(out.blockTrigger[0] == 1);
    CHECK(out.blockGrip[0] == 1);

    // Frame 4: user releases both below PRESS_OFF -> latches clear cleanly
    in.nowNs = MS(1248);
    in.rawTriggerDown[0] = 0;
    in.rawTriggerVal[0] = 0.10f;
    in.rawGripVal[0] = 0.05f;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(out.blockTrigger[0] == 0);
    CHECK(out.blockGrip[0] == 0);
    CHECK(latch.triggerWaitRelease[0] == 0);
    CHECK(latch.gripWaitRelease[0] == 0);

    // Frame 5: fresh deliberate press after release goes through immediately!
    in.nowNs = MS(1264);
    in.rawTriggerDown[0] = 1;
    in.rawTriggerVal[0] = 0.90f;
    in.rawGripVal[0] = 0.90f;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(out.blockTrigger[0] == 0);
    CHECK(out.blockGrip[0] == 0);
}

// Pure-C xr_input.c glue tests: updateLocalPalettePost (click, slider drag continuation,
// deadzone swallow, grip detach drag, pin toggle) and right-hand stick mirroring.
static void testPaletteGluePostAndStickMirror(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    paletteOpenFromBar(&st, head, 0, MS(1000));
    st.pinnedPose = panel;
    st.currentPose = panel;
    st.poseValid = 1;

    PaletteRenderPose rp;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;

    // 1. Right controller clicks slider area of Row 0 -> immediate slider drag (clickState == 1)
    float uSlider = (PALETTE_ROW_X + PALETTE_SLIDER_OFFSET_X + 120.0f) / (float)PALETTE_TEX_W;
    float vRow0 = (PALETTE_ROW_Y0 + 0.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 dirRow0 = { (uSlider - 0.5f) * PALETTE_W_M, (0.5f - vRow0) * PALETTE_H_M, -0.50f };

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0x1F; // bit 4 (0x10) = Row 0 is a continuous slider
    pin.dt = 0.016f;
    pin.nowNs = MS(1200);
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(eye, dirRow0);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 1);
    CHECK(pout.claimedHand == 1);
    CHECK(pout.clickState == 1);
    CHECK(pout.swallowHand == 1);
    CHECK(pout.nextSliderDragging == 1);
    CHECK(pout.nextSliderHand == 1);

    // 2. While holding trigger and drifting slightly past right edge, slider drag continues (clickState == 2)
    Vec3 dirRightEdge = { 0.12f, (0.5f - vRow0) * PALETTE_H_M, -0.50f };
    pin.aimPoses[1] = aimToward(eye, dirRightEdge);
    pin.triggerEdge[1] = 0;
    pin.triggerDown[1] = 1;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    pin.nowNs = MS(1220);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 1);
    CHECK(pout.clickState == 2);
    CHECK_NEAR(pout.hit.u, 1.0f, 1e-4f);

    // 3. Release trigger -> slider drag terminates cleanly
    pin.triggerDown[1] = 0;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    pin.nowNs = MS(1240);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(pout.nextSliderHand == -1);

    // 4. F2: 8 mm outside panel edge is NOT claimed (no deadzone / snap band!)
    Vec3 dirOut = { 0.108f, 0.0f, -0.50f };
    pin.sliderDragging = 0;
    pin.sliderHand = -1;
    pin.aimPoses[1] = aimToward(eye, dirOut);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1260);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 0);
    CHECK(pout.hit.zone == PALETTE_HIT_NONE);
    CHECK(pout.swallowHand == -1);
    CHECK(pout.clickState == 0);

    // 5. Stick mirroring when palette is open on left hand vs right hand (§6.3)
    int bothCtrl[2] = { 1, 1 };
    float opX = 0, opY = 0, palX = 0, palY = 0;
    int opClick = 0;
    // Left-mounted (default): right stick operates (0.8, -0.4, click=1), left stick switches tabs (-0.7, 0.6)
    paletteSetHand(&st, 0);
    paletteGlueMirrorSticks(&st, bothCtrl, -0.7f, 0.6f, 0, 0.8f, -0.4f, 1,
                            &opX, &opY, &opClick, &palX, &palY);
    CHECK_NEAR(opX, 0.8f, 1e-5f);
    CHECK_NEAR(opY, -0.4f, 1e-5f);
    CHECK(opClick == 1);
    CHECK_NEAR(palX, -0.7f, 1e-5f);
    CHECK_NEAR(palY, 0.6f, 1e-5f);

    // Right-mounted: mirrored! Left stick operates (-0.7, 0.6, click=1), right stick switches tabs (0.8, -0.4)
    paletteSetHand(&st, 1);
    paletteGlueMirrorSticks(&st, bothCtrl, -0.7f, 0.6f, 1, 0.8f, -0.4f, 0,
                            &opX, &opY, &opClick, &palX, &palY);
    CHECK_NEAR(opX, -0.7f, 1e-5f);
    CHECK_NEAR(opY, 0.6f, 1e-5f);
    CHECK(opClick == 1);
    CHECK_NEAR(palX, 0.8f, 1e-5f);
    CHECK_NEAR(palY, -0.4f, 1e-5f);

    // 6. F1 + A10 B-button glue: pinned palette returns to hand on B (when tracked);
    //    untracked hand stays pinned with toast; unpinned hand palette ignores B!
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    int clearDrags = 0;
    int untrackedToast = 0;
    CHECK(paletteGlueApplyCloseOnB(&st, 0, headPos, 1, 0, MS(1900), &clearDrags, &untrackedToast) == 0);
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(clearDrags == 0);
    CHECK(untrackedToast == 0);

    // A10: Pinned with untracked mount hand -> B stays pinned and emits untracked toast (same as ≡)
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 0, 0, MS(1920), &clearDrags, &untrackedToast) == 1);
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(untrackedToast == 1);

    // Pinned with tracked mount hand -> B unpins and flies back to hand!
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 1, 0, MS(1950), &clearDrags, &untrackedToast) == 1);
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    CHECK(clearDrags == 1);
    CHECK(untrackedToast == 0);

    // F1: Hand-mounted -> B does NOT hide/dismiss palette (returns 0, leaves st.open == 1!)
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 1, 0, MS(1960), &clearDrags, &untrackedToast) == 0);
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    CHECK(clearDrags == 0);
    CHECK(untrackedToast == 0);

    // Closed palette: right stick always operates regardless of right-hand mount setting
    paletteClose(&st, MS(1970));
    paletteGlueMirrorSticks(&st, bothCtrl, -0.7f, 0.6f, 1, 0.8f, -0.4f, 0,
                            &opX, &opY, &opClick, &palX, &palY);
    CHECK_NEAR(opX, 0.8f, 1e-5f);
    CHECK(opClick == 0);
}

// Helper: grip pose at natural raised position (45 cm forward, -15 cm down, pitched so base normal faces eyes)
static XrPosef raisedLeftGripPose(void) {
    XrPosef g = identityPose(-0.02f, -0.25f, -0.42f);
    // Counter-pitch grip slightly so base normal (+Z rotated by -40 deg around X) points straight at eye (0,0,0)
    Vec3 localX = { 1.0f, 0.0f, 0.0f };
    g.orientation = axisAngleQuat(localX, 15.0f * (float)M_PI / 180.0f);
    return g;
}

static void testF1AlwaysOnHandPaletteAndTrackingFreeze(void) {
    PaletteState st;
    paletteInit(&st);
    CHECK(st.raiseToShowEnabled == 1);

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    // Controller in lap, facing away, far from eyes — still shows IMMEDIATELY (zero raise-to-show gating!)
    XrPosef lapAway = identityPose(-0.35f, -0.65f, -1.20f);
    lapAway.orientation = axisAngleQuat(up, (float)M_PI);

    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = lapAway;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.headTurnRateDegS = 140.0f;
    rin.otherHandBusy = 1;

    // 1. Even right after playback start / recenter (no 1 s startup cooldown!), 0 ms dwell -> opens immediately!
    paletteOnPlaybackStartOrRecenter(&st, MS(1000));
    rin.nowNs = MS(1000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    PaletteRenderPose rp;
    paletteStepPoseAndFade(&st, head, lapAway, 1, 1, 0, 0, 0.016f, MS(1160), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK(rp.inputAllowed == 1);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);

    // 2. Stays open indefinitely in lap / fast motion / fast head turn (zero exit dwell!)
    rin.nowNs = MS(5000);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, lapAway, 1, 1, 0, 0, 0.016f, MS(5000), 1, &rp);
    CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);

    // 3. System overlay hides hand palette while active, then always-on restores immediately after!
    rin.systemOverlayActive = 1;
    rin.nowNs = MS(5500);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    rin.systemOverlayActive = 0;
    rin.nowNs = MS(5600);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);

    // 4. Tracking-loss freeze: freezes pose for 300 ms (still clickable!), then closes/fades out;
    //    regaining tracking immediately restores & fades back in (150 ms)!
    paletteStepPoseAndFade(&st, head, lapAway, 1, 1, 0, 0, 0.016f, MS(5800), 1, &rp);
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(6000);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, lapAway, 0, 0, 0, 0, 0.016f, MS(6200), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    rin.nowNs = MS(6300);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    // Mid-fade-out click guard swallows click over last pose
    paletteStepPoseAndFade(&st, head, lapAway, 0, 0, 0, 0, 0.016f, MS(6400), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 0 && rp.postFadeClickGuard == 1);
    // Tracking returns -> immediately re-opens & fades back in!
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(6450);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1 && st.fadeTarget == 1);

    // 5. User hides palette via long-press ≡ (raiseToShowEnabled == 0) -> stays hidden even when tracked!
    CHECK(paletteHandleMenuLongPress(&st, MS(7000)) == 0);
    CHECK(st.raiseToShowEnabled == 0);
    CHECK(st.open == 0);
    rin.nowNs = MS(7500);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
}

static void testF2NoCursorSnappingLowLag1EuroAndUniformPressLock(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    st.open = 1;
    st.pinned = 0;
    st.currentPose = panel;
    st.poseValid = 1;
    st.fadeAlpha = 1.0f;

    PaletteRenderPose rp;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;
    rp.scale = 1.0f;

    Vec3 nearOrigin = { 0.0f, 0.0f, -0.23f }; // 22 cm -> near ray
    Vec3 farOrigin  = { 0.0f, 0.0f,  0.15f }; // 60 cm -> far ray
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.45f };

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0x4F; // bit 6 (0x40) = Row 2 is a continuous slider
    pin.dt = 1.0f / 90.0f;
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(tab1Pt, nearOrigin));
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    // 1. LAND haptic on ray hand only
    int sawLandHaptic = 0;
    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1000 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
        if (i == 0 && pout.hapticKind == PALETTE_HAPTIC_LAND) {
            sawLandHaptic = 1;
            CHECK(pout.hapticHand == 1);
        }
    }
    CHECK(sawLandHaptic == 1);
    CHECK(pout.nearRayActive == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 1);

    // 2. F2: ZERO 60 ms lookback on press! Moving onto Row 0 and pressing locks Row 0 (where cursor IS), NOT Tab 1!
    float vRow0Mid = (PALETTE_ROW_Y0 + 0.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row0Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vRow0Mid) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(row0Pt, nearOrigin));
    for (int i = 0; i < 6; i++) { // settle cursor onto Row 0 (< 60 ms after Tab 1)
        pin.nowNs = MS(1070 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1140);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1);
    CHECK(st.pressLockZone == PALETTE_HIT_ROW);
    CHECK(st.pressLockIndex == 0);
    CHECK(pout.clickState == 0);
    // Release on Row 0 -> commits click on Row 0 with CLICK haptic!
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.nowNs = MS(1160);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.hapticKind == PALETTE_HAPTIC_CLICK);
    CHECK(pout.hapticHand == 1);
    CHECK(pout.clickPy >= PALETTE_ROW_Y0 && pout.clickPy <= PALETTE_ROW_Y0 + PALETTE_ROW_H);

    // 3. Uniform press lock also works in FAR ray (pinned) mode without moving cursor; dragging far off cancels click!
    st.pinned = 1;
    pin.aimPoses[1] = aimToward(farOrigin, vecSub(tab1Pt, farOrigin));
    for (int i = 0; i < 8; i++) {
        pin.nowNs = MS(1300 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(pout.nearRayActive == 0);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1400);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1 && st.pressLockZone == PALETTE_HIT_TAB && st.pressLockIndex == 1);
    // Drag down to Row 3 -> click cancelled on release!
    float vRow3 = (PALETTE_ROW_Y0 + 3.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row3Pt = { 0.0f, (0.5f - vRow3) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(farOrigin, vecSub(row3Pt, farOrigin));
    pin.triggerEdge[1] = 0;
    for (int i = 0; i < 12; i++) {
        pin.nowNs = MS(1420 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.triggerDown[1] = 0;
    pin.nowNs = MS(1560);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 0);
    CHECK(st.pressLockActive == 0);

    // 4. F2: ZERO vertical centerline snap on Row 2 (near ray & slider drag), plus immediate slider drag!
    st.pinned = 0;
    float uSlider = (PALETTE_ROW_X + PALETTE_SLIDER_OFFSET_X + 120.0f) / (float)PALETTE_TEX_W;
    float vRow2Off = (PALETTE_ROW_Y0 + 2.0f * PALETTE_ROW_H + 18.0f) / (float)PALETTE_TEX_H;
    float row2CenterV = (PALETTE_ROW_Y0 + 2.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row2OffPt = { (uSlider - 0.5f) * PALETTE_W_M, (0.5f - vRow2Off) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(row2OffPt, nearOrigin));
    int sawRowHaptic = 0;
    for (int i = 0; i < 20; i++) {
        pin.nowNs = MS(1800 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
        if (pout.hapticKind == PALETTE_HAPTIC_ROW) {
            sawRowHaptic = 1;
            CHECK(pout.hapticHand == 1);
        }
    }
    CHECK(sawRowHaptic == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_ROW && pout.hit.index == 2);
    // Drawn cursor stays at actual ray V (NOT pulled to row2CenterV!)
    CHECK_NEAR(pout.hit.cursorV, vRow2Off, 2e-3f);
    CHECK(fabsf(pout.hit.cursorV - row2CenterV) > 0.03f);

    // Pressing on Row 2 slider starts IMMEDIATE slider drag AND keeps exact cursorV during drag!
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(2050);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);
    pin.triggerEdge[1] = 0;
    pin.sliderDragging = 1;
    pin.sliderHand = 1;
    pin.nowNs = MS(2070);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 2);
    CHECK_NEAR(pout.hit.cursorV, vRow2Off, 2e-3f);
    CHECK(fabsf(pout.hit.cursorV - row2CenterV) > 0.03f);

    // 5. F2: ZERO 4 cm snap band in near-ray mode (2.5 cm outside panel -> NOT claimed!)
    pin.triggerDown[1] = 0;
    pin.sliderDragging = 0;
    pin.sliderHand = -1;
    Vec3 snapRightPt = { PALETTE_W_M * 0.5f + 0.025f, 0.0f, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(snapRightPt, nearOrigin));
    for (int i = 0; i < 10; i++) {
        pin.nowNs = MS(2200 + i * 11);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(pout.claimed == 0);
    CHECK(pout.hit.zone == PALETTE_HIT_NONE);
    CHECK(pout.swallowHand == -1);

    // 6. F2: 1-Euro effective lag <= 20 ms at normal hand speed (150 px/s and 300 px/s at 90 Hz)
    const float speeds[2] = { 150.0f, 300.0f };
    for (int si = 0; si < 2; si++) {
        paletteInit(&st);
        st.open = 1;
        st.pinned = 0;
        st.currentPose = panel;
        st.poseValid = 1;
        st.fadeAlpha = 1.0f;
        float speedPxS = speeds[si];
        float dt = 1.0f / 90.0f;
        float startPx = 150.0f;
        float yPx = PALETTE_ROW_Y0 + 1.5f * PALETTE_ROW_H;
        float lastLagMs = 999.0f;
        for (int k = 0; k <= 90; k++) {
            float rawPx = startPx + speedPxS * (k * dt);
            float u = rawPx / (float)PALETTE_TEX_W;
            float v = yPx / (float)PALETTE_TEX_H;
            Vec3 pt = { (u - 0.5f) * PALETTE_W_M, (0.5f - v) * PALETTE_H_M, -0.45f };
            PaletteHit nhit;
            paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(pt, nearOrigin)),
                               0xF, dt, MS(5000 + (int64_t)(k * dt * 1000.0f)), &nhit);
            if (k == 90) {
                float lagPx = rawPx - nhit.px;
                lastLagMs = (lagPx / speedPxS) * 1000.0f;
            }
        }
        CHECK(lastLagMs >= 0.0f && lastLagMs <= 20.0f);
    }
}

static void testF1MenuShortLongUntrackedToastAndDebugFlags(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef grip = raisedLeftGripPose();
    PaletteRenderPose rp;

    // 1. F1: ≡ short press when left controller is UNTRACKED -> does NOT open pinned in front; emits toast!
    int unhid = 0, untrackedToast = 0;
    paletteHandleMenuShortPress(&st, head, grip, 0 /* untracked */, 0, 0, MS(1000), &unhid, &untrackedToast);
    CHECK(st.open == 0);
    CHECK(st.pinned == 0);
    CHECK(unhid == 0);
    CHECK(untrackedToast == 1);

    // 2. Tracked on hand -> ≡ short press pins at EXACT current pose (same pose & size, animMode == NONE)
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1100));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1300), 1, &rp);
    XrPosef handPose = st.currentPose;
    paletteHandleMenuShortPress(&st, head, grip, 1, 1, 0, MS(1400), &unhid, &untrackedToast);
    CHECK(st.open == 1 && st.pinned == 1 && st.animMode == PALETTE_ANIM_NONE);
    CHECK(unhid == 0 && untrackedToast == 0);
    CHECK_NEAR(st.pinnedPose.position.x, handPose.position.x, 1e-5f);
    CHECK_NEAR(st.pinnedPose.position.y, handPose.position.y, 1e-5f);
    CHECK_NEAR(st.pinnedPose.position.z, handPose.position.z, 1e-5f);

    // 3. While pinned: ≡ short press with UNTRACKED hand -> stays pinned + emits untracked toast!
    paletteHandleMenuShortPress(&st, head, grip, 0, 0, 0, MS(1500), &unhid, &untrackedToast);
    CHECK(st.open == 1 && st.pinned == 1);
    CHECK(untrackedToast == 1);

    // 4. While pinned: ≡ short press with TRACKED hand -> flies back to left controller!
    paletteHandleMenuShortPress(&st, head, grip, 1, 0, 0, MS(1600), &unhid, &untrackedToast);
    CHECK(st.open == 1 && st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    CHECK(untrackedToast == 0);

    // 5. F1: ≡ long press 0.8 s hides palette entirely (persisted pref = 0), and toggles back ON!
    CHECK(st.raiseToShowEnabled == 1);
    CHECK(paletteHandleMenuLongPress(&st, MS(2000)) == 0);
    CHECK(st.raiseToShowEnabled == 0);
    CHECK(st.open == 0);

    // 6. While hidden: short press with UNTRACKED hand stays hidden + emits untracked toast!
    paletteHandleMenuShortPress(&st, head, grip, 0, 0, 0, MS(2100), &unhid, &untrackedToast);
    CHECK(st.raiseToShowEnabled == 0 && st.open == 0);
    CHECK(unhid == 0 && untrackedToast == 1);

    // 7. While hidden: short press with TRACKED hand shows palette again on hand (outUnhid == 1)!
    paletteHandleMenuShortPress(&st, head, grip, 1, 0, 0, MS(2200), &unhid, &untrackedToast);
    CHECK(st.raiseToShowEnabled == 1 && st.open == 1 && st.pinned == 0);
    CHECK(unhid == 1 && untrackedToast == 0);

    // Long press while pinned ALSO hides palette completely, and second long press re-enables!
    st.pinned = 1;
    CHECK(paletteHandleMenuLongPress(&st, MS(2500)) == 0);
    CHECK(st.raiseToShowEnabled == 0 && st.open == 0);
    CHECK(paletteHandleMenuLongPress(&st, MS(2600)) == 1);
    CHECK(st.raiseToShowEnabled == 1);

    // 8. Left-handed discovery: 3 presses of inactive mount-hand trigger within 3 s fires ONCE
    paletteInit(&st);
    st.open = 1;
    st.pinned = 0;
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(1000)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(1050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(2000)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(2050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(5000)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(5050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(5500)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(5550)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(6000)) == 1);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(6050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(6200)) == 0);

    // 9. P1 + P2: Hand-tracking palm-up raise & index poke remain DEBUG-ONLY and DEFAULT OFF!
    paletteInit(&st);
    CHECK(st.debugHandRaiseEnabled == 0);
    CHECK(st.debugHandPokeEnabled == 0);
    CHECK(st.debugPokeEnabled == 0);
    XrPosef palm = identityPose(0.0f, -0.02f, -0.45f);
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = palm;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.handTracking = 1;
    rin.palmOpen = 1;
    rin.nowNs = MS(1000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(1500);
    CHECK(paletteRaiseStep(&st, &rin) == 0);
    CHECK(st.open == 0);

    paletteSetDebugHandRaise(&st, 1);
    rin.palmOpen = 0;
    rin.nowNs = MS(1600);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    rin.palmOpen = 1;
    rin.nowNs = MS(2100);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2350);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    rin.nowNs = MS(2400);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);

    // Index-finger & controller debug poke (OFF by default, front-hover gated when ON, zero centerline snap)
    XrPosef panel = identityPose(0.0f, 0.0f, -0.40f);
    PaletteHit phit;
    int pEdge = 0, rEdge = 0;
    Vec3 tipHover = { 0.0f, 0.0f, -0.38f };
    Vec3 tipPress = { 0.0f, 0.0f, -0.405f };
    Vec3 tipRetract = { 0.0f, 0.0f, -0.385f };
    CHECK(palettePokeStep(&st, panel, tipHover, 1, 0xF, 0, 0, MS(2900), &phit, &pEdge, &rEdge) == 0);
    paletteSetDebugHandPoke(&st, 1);
    CHECK(palettePokeStep(&st, panel, tipPress, 1, 0xF, 0, 0, MS(2950), &phit, &pEdge, &rEdge) == 0);
    CHECK(pEdge == 0);
    CHECK(palettePokeStep(&st, panel, tipHover, 1, 0xF, 0, 0, MS(3000), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 0);
    CHECK_NEAR(phit.cursorV, phit.v, 1e-5f);
    CHECK(palettePokeStep(&st, panel, tipPress, 1, 0xF, 0, 0, MS(3050), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 1 && rEdge == 0);
    CHECK(palettePokeStep(&st, panel, tipRetract, 1, 0xF, 0, 0, MS(3100), &phit, &pEdge, &rEdge) == 1);
    CHECK(rEdge == 1);

    Vec3 ctrlHover = { 0.0f, 0.0f, -0.385f };
    Vec3 ctrlTip = { 0.0f, 0.0f, -0.42f };
    CHECK(palettePokeStep(&st, panel, ctrlTip, 1, 0xF, 1, 0, MS(3200), &phit, &pEdge, &rEdge) == 0);
    paletteSetDebugPoke(&st, 1);
    CHECK(palettePokeStep(&st, panel, ctrlHover, 1, 0xF, 1, 0, MS(3220), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 0);
    CHECK(palettePokeStep(&st, panel, ctrlTip, 1, 0xF, 1, 0, MS(3250), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 1);
}

static void testP1P2HandTrackingDefaultPinnedAndDebugGatedPokePinchSwallow(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.40f);
    PaletteRenderPose rp;

    // P1: Default hand tracking = always pinned opened from 「调整」; palm-up never auto-opens
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = identityPose(0.0f, -0.02f, -0.45f);
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.handTracking = 1;
    rin.palmOpen = 1;
    for (int t = 1000; t <= 2000; t += 50) {
        rin.nowNs = MS(t);
        CHECK(paletteRaiseStep(&st, &rin) == 0);
    }
    CHECK(st.open == 0);

    paletteOpenFromBar(&st, head, 1, MS(2100));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(st.handTrackingMode == 1);
    st.pinnedPose = panel;
    st.currentPose = panel;
    st.poseValid = 1;
    paletteStepPoseAndFade(&st, head, rin.gripPose, 0, 0, 1, 0, 0.016f, MS(2300), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // P2: With debugHandPokeEnabled OFF (default), hand reaching through pinned palette
    // (signedZ <= 0) does NOT poke; pinch ray remains active hand-tracking input!
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.handTracking = 1;
    pin.activeRowMask = 0xF;
    pin.dt = 0.016f;
    pin.nowNs = MS(2400);
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.40f };
    pin.aimPoses[1] = aimToward(eye, tab1Pt);
    pin.indexTipValid[1] = 1;
    pin.indexTipPos[1].x = 0.0f;
    pin.indexTipPos[1].y = 0.0f;
    pin.indexTipPos[1].z = -0.405f; // reaching through panel!
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.hit.isPoke == 0);
    CHECK(pout.claimed == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB);
    CHECK(pout.hit.index == 1);
    CHECK(pout.clickState == 0);

    // Enable debugHandPokeEnabled: reaching directly to signedZ <= 0 without prior +Z hover STILL
    // must NOT click or steal input; hovering +Z first then crossing <= 0 clicks AND swallows pinch!
    paletteSetDebugHandPoke(&st, 1);
    pin.nowNs = MS(2450);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.hit.isPoke == 0);
    CHECK(pout.clickState == 0);

    // Front approach (+Z hover -> plane crossing) with pinch edge simultaneously -> poke clicks & swallows pinch!
    pin.indexTipPos[1].x = tab1Pt.x;
    pin.indexTipPos[1].y = tab1Pt.y;
    pin.indexTipPos[1].z = -0.380f; // +2 cm in front of panel
    pin.nowNs = MS(2500);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.hit.isPoke == 1);
    CHECK(pout.clickState == 0);
    CHECK(pout.swallowHand == 1); // swallows pinch during poke hover too!

    pin.indexTipPos[1].z = -0.405f; // crossed plane from front!
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(2550);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.hit.isPoke == 1);
    CHECK(pout.clickState == 1);
    CHECK(pout.swallowHand == 1); // pinch swallowed!
}

static void testP3TrackingLossFreezeDuringSliderDragAndAllShownStates(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    PaletteRenderPose rp;

    // 1. Tracking blip during active slider drag: stays frozen up to 2 s cap, slider drag continues,
    //    resumes cleanly when tracking returns, and closes when trigger released or 2 s cap exceeded!
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(1000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    XrPosef frozenPose = rp.pose;

    // Begin slider drag and drop tracking for 800 ms (> 300 ms normal freeze, < 2 s drag cap)
    rin.sliderDragging = 1;
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(1600);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(1600), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    CHECK_NEAR(rp.pose.position.x, frozenPose.position.x, 1e-5f);
    CHECK_NEAR(rp.pose.position.z, frozenPose.position.z, 1e-5f);

    rin.nowNs = MS(2400); // 800 ms into drag tracking loss
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(2400), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // Verify slider drag continues in paletteGluePostStep while pose is frozen!
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0x4F;
    pin.dt = 0.016f;
    pin.nowNs = MS(2400);
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 palPt = { rp.pose.position.x, rp.pose.position.y, rp.pose.position.z };
    pin.aimPoses[1] = aimToward(eye, palPt);
    pin.triggerDown[1] = 1;
    pin.sliderDragging = 1;
    pin.sliderHand = 1;
    pin.dragHand = -1;
    pin.renderPose = rp;
    st.hoverIndex = 2;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 2);
    CHECK(pout.nextSliderDragging == 1);

    // Tracking returns at 2500 ms -> clears trackLostSinceNs cleanly!
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(2500);
    paletteRaiseStep(&st, &rin);
    CHECK(st.trackLostSinceNs == 0);
    CHECK(st.open == 1);

    // Lose tracking again during drag and exceed 2 s cap -> closes cleanly at 2 s!
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(3000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(4900); // 1.9 s < 2 s cap -> still open & frozen
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(4900), 1, &rp);
    CHECK(st.open == 1 && rp.inputAllowed == 1);
    rin.nowNs = MS(5000); // 2.0 s cap reached -> closes!
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // Releasing trigger while tracking has been lost > 300 ms during drag closes immediately!
    paletteInit(&st);
    rin.sliderDragging = 0;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(6000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(6200), 1, &rp);
    rin.sliderDragging = 1;
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(6500);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(7000); // 500 ms lost during drag -> stays open
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    rin.sliderDragging = 0; // trigger released while still lost > 300 ms -> closes!
    rin.nowNs = MS(7020);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // 2. shownByRaise == 0 (opened from menu): tracking blip freezes for 300 ms (not instant cull!)
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(8000));
    CHECK(st.shownByRaise == 0);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(8200), 1, &rp);
    CHECK(rp.inputAllowed == 1);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(8300), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(8550), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1); // 250 ms < 300 ms
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(8650), 1, &rp);
    CHECK(rp.inputAllowed == 0); // 350 ms >= 300 ms -> culled!

    // 3. ANIM_TO_HAND: tracking blip during fly-back freezes pose for 300 ms (not instant cull!)
    paletteInit(&st);
    paletteOpenFromBar(&st, head, 0, MS(9000));
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(9200), 1, &rp);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    paletteTogglePin(&st, headPos, 0, MS(9250));
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(9300), 1, &rp);
    XrPosef midFlyPose = rp.pose;
    rin.sliderDragging = 0;
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(9350);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(9350), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1);
    CHECK_NEAR(rp.pose.position.x, midFlyPose.position.x, 1e-5f);
    rin.nowNs = MS(9700); // > 300 ms lost during fly-back -> closes!
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
}

static void testP4TrackedVsValidAtStateMachineLevel(void) {
    // 1. Flag classification: VALID without TRACKED -> valid=1, tracked=0!
    int valid = -1, tracked = -1;
    uint64_t validOnly = PALETTE_LOC_POSITION_VALID_BIT | PALETTE_LOC_ORIENTATION_VALID_BIT;
    uint64_t validOriTrackedOnly = validOnly | PALETTE_LOC_ORIENTATION_TRACKED_BIT;
    uint64_t fullTracked = validOnly | PALETTE_LOC_POSITION_TRACKED_BIT | PALETTE_LOC_ORIENTATION_TRACKED_BIT;
    paletteClassifyLocationFlags(validOnly, &valid, &tracked);
    CHECK(valid == 1 && tracked == 0);
    paletteClassifyLocationFlags(validOriTrackedOnly, &valid, &tracked);
    CHECK(valid == 1 && tracked == 0);
    paletteClassifyLocationFlags(fullTracked, &valid, &tracked);
    CHECK(valid == 1 && tracked == 1);
    paletteClassifyLocationFlags(0ULL, &valid, &tracked);
    CHECK(valid == 0 && tracked == 0);

    // 2. State machine: VALID-but-NOT-TRACKED (occluded IMU extrapolation) NEVER reveals palette!
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = 1;
    rin.gripTracked = 0; // occluded!
    for (int t = 1000; t <= 1500; t += 50) {
        rin.nowNs = MS(t);
        paletteRaiseStep(&st, &rin);
    }
    CHECK(st.open == 0);

    // 3. When open and controller becomes occluded (VALID=1, TRACKED=0 with drifted IMU position):
    //    pose MUST freeze at last TRACKED pose (ignoring drifted IMU pose!), stay clickable < 300 ms,
    //    and close after 300 ms!
    rin.gripTracked = 1;
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    PaletteRenderPose rp;
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(2200), 1, &rp);
    XrPosef lastTrackedPose = rp.pose;

    XrPosef driftedImuGrip = raised;
    driftedImuGrip.position.x += 0.15f;
    rin.gripPose = driftedImuGrip;
    rin.gripValid = 1;
    rin.gripTracked = 0;
    rin.nowNs = MS(2500);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, driftedImuGrip, 1, 0, 0, 0, 0.016f, MS(2650), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);
    CHECK_NEAR(rp.pose.position.x, lastTrackedPose.position.x, 1e-5f);
    rin.nowNs = MS(2800);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // 4. VALID pose is still usable for rendering frozen pose if opened with no prior poseValid
    paletteInit(&st);
    st.open = 1;
    st.pinned = 0;
    st.poseValid = 0;
    paletteStepPoseAndFade(&st, head, raised, 1, 0, 0, 0, 0.016f, MS(3000), 1, &rp);
    paletteStepPoseAndFade(&st, head, raised, 1, 0, 0, 0, 0.016f, MS(3050), 1, &rp);
    CHECK(st.poseValid == 1);
    CHECK(rp.visible == 1);
}

static void testF1FlyBackToAnyHandPoseNoLoweredCullAndNearRayHysteresis(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    Vec3 rightAxis = { 1.0f, 0.0f, 0.0f };
    XrPosef lowered = identityPose(-0.22f, -0.55f, -0.35f);
    lowered.orientation = axisAngleQuat(rightAxis, -90.0f * (float)M_PI / 180.0f);
    PaletteRenderPose rp;

    // 1. F1: Unpin fly-back to a lowered/angled tracked hand finishes cleanly and STAYS visible!
    paletteOpenFromBar(&st, head, 0, MS(1000));
    paletteStepPoseAndFade(&st, head, lowered, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    paletteTogglePin(&st, headPos, 0, MS(1250));
    CHECK(st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, lowered, 1, 1, 0, 0, 0.016f, MS(1460), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // Keeps staying open even when wrist angle crosses 50..90 deg (no exit dwell, no flicker!)
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = lowered;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    for (int i = 0; i < 20; i++) {
        rin.nowNs = MS(1500 + i * 50);
        paletteRaiseStep(&st, &rin);
        paletteStepPoseAndFade(&st, head, lowered, 1, 1, 0, 0, 0.05f, rin.nowNs, 1, &rp);
        CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);
    }

    // 2. Near-ray distance oscillation (32 cm <-> 36 cm, between 30 cm enter & 38 cm exit): no flicker!
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    PaletteHit nhit;
    Vec3 enterOrigin = { 0.0f, 0.0f, -0.20f }; // 25 cm (<= 30 cm) -> enters near ray
    Vec3 centerPt = { 0.0f, 0.0f, -0.45f };
    paletteNearRayStep(&st, panel, aimToward(enterOrigin, vecSub(centerPt, enterOrigin)),
                       0xF, 0.016f, MS(7000), &nhit);
    CHECK(st.nearRayActive == 1);
    for (int i = 0; i < 10; i++) {
        float z = (i % 2 == 0) ? -0.13f : -0.09f; // 32 cm <-> 36 cm
        Vec3 o = { 0.0f, 0.0f, z };
        paletteNearRayStep(&st, panel, aimToward(o, vecSub(centerPt, o)),
                           0xF, 0.016f, MS(7020 + i * 20), &nhit);
        CHECK(st.nearRayActive == 1);
    }
}

static void testQ2PokeLookbackIsolationAndStaleAge(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    PaletteHit hit;
    Vec3 nearOrigin = { 0.0f, 0.0f, -0.23f };
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab0 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab0Pt = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTab0) * PALETTE_H_M, -0.45f };

    // F2: Near-ray hover does NOT record controller lookback samples (no 60 ms cursor jump on press!)
    paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(tab0Pt, nearOrigin)),
                       0xF, 0.016f, MS(1000), &hit);
    CHECK(st.lookbackCount == 0);
    float outPx = 0.0f, outPy = 0.0f;
    paletteLookbackSample(&st, MS(1050), PALETTE_NEAR_LOOKBACK_NS, 800.0f, 500.0f, &outPx, &outPy);
    CHECK_NEAR(outPx, 800.0f, 1e-3f);
    CHECK_NEAR(outPy, 500.0f, 1e-3f);

    // Debug poke still maintains its isolated pokeLookbackRing
    paletteSetDebugHandPoke(&st, 1);
    int pEdge = 0, rEdge = 0;
    Vec3 pokeHover = { -0.08f, -0.05f, -0.43f };
    CHECK(palettePokeStep(&st, panel, pokeHover, 1, 0xF, 0, 0, MS(3040), &hit, &pEdge, &rEdge) == 1);
    CHECK(st.pokeLookbackCount == 1);
    CHECK(st.lookbackCount == 0);
}

static void testQ3TwoRayPinnedNoStateCorruption(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    paletteOpenFromBar(&st, head, 0, MS(1000));
    st.pinnedPose = panel;
    st.currentPose = panel;
    st.poseValid = 1;
    st.fadeAlpha = 1.0f;

    PaletteRenderPose rp;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;
    rp.scale = 1.0f;

    // Pinned palette: right hand points AWAY at video while left hand aims steadily at Tab 1!
    Vec3 nearLeft = { -0.05f, 0.0f, -0.23f };
    Vec3 farRight = { 0.20f, 0.0f, -0.10f };
    Vec3 videoPt = { 0.80f, 0.40f, -2.50f };
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.45f };

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0xF;
    pin.dt = 0.016f;
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[0] = 1;
    pin.canPoint[1] = 1;
    pin.aimValid[0] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(farRight, vecSub(videoPt, farRight));
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab1Pt, nearLeft));
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1200 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
        CHECK(pout.claimed == 1);
        CHECK(pout.claimedHand == 0);
        CHECK(pout.nearRayActive == 1);
        CHECK(st.nearFilterPx.valid == 1);
    }

    // Press on Tab 1 locks Tab 1 to hand 0; right hand pointing onto Row 3 cannot steal pressLock!
    pin.triggerDown[0] = 1;
    pin.triggerEdge[0] = 1;
    pin.nowNs = MS(1320);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1);
    CHECK(st.pressLockZone == PALETTE_HIT_TAB);
    CHECK(st.pressLockIndex == 1);
    CHECK(st.pressLockHand == 0);

    float vRow3 = (PALETTE_ROW_Y0 + 3.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row3Pt = { 0.0f, (0.5f - vRow3) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearLeft, vecSub(row3Pt, nearLeft));
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab1Pt, nearLeft));
    pin.triggerEdge[0] = 0;
    pin.triggerDown[0] = 0;
    pin.nowNs = MS(1340);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimedHand == 0);
    CHECK(pout.clickState == 1);
    CHECK(pout.clickPx >= PALETTE_TAB1_X && pout.clickPx <= PALETTE_TAB1_X + PALETTE_TAB1_W);

    // Switching active pointing ray from Hand 0 (Tab 0) to Hand 1 (Tab 3) resets 1-Euro cursor filter cleanly!
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float uTab3 = (PALETTE_TAB3_X + PALETTE_TAB3_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTabs = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab0Pt = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTabs) * PALETTE_H_M, -0.45f };
    Vec3 tab3Pt = { (uTab3 - 0.5f) * PALETTE_W_M, (0.5f - vTabs) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(farRight, vecSub(videoPt, farRight));
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab0Pt, nearLeft));
    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1500 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(st.activeRaySrc == 0);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 0);

    Vec3 nearRight = { 0.08f, 0.0f, -0.23f };
    pin.aimPoses[0] = aimToward(farRight, vecSub(videoPt, farRight));
    pin.aimPoses[1] = aimToward(nearRight, vecSub(tab3Pt, nearRight));
    pin.nowNs = MS(1640);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.activeRaySrc == 1);
    CHECK(pout.claimedHand == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 3);
    float tab3CenterPx = PALETTE_TAB3_X + PALETTE_TAB3_W * 0.5f;
    CHECK_NEAR(pout.hit.px, tab3CenterPx, 6.0f);
}

static void testQ4Q5Q6Q7Q8PostFadeGuardValueEditHintAndBeamTipFade(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef raised = raisedLeftGripPose();
    PaletteRenderPose rp;

    // Post-fade click guard on tracking-loss fade-out swallows click over last pose!
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(20000));
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(20200), 1, &rp);
    CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);
    CHECK(paletteIsHandLogicallyShown(&st) == 1);

    // Lose tracking > 300 ms -> enters fade-out and arms post-fade click guard!
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(20250), 1, &rp);
    paletteStepPoseAndFade(&st, head, raised, 0, 0, 0, 0, 0.016f, MS(20600), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 0 && rp.postFadeClickGuard == 1);
    CHECK(paletteIsHandLogicallyShown(&st) == 0);

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.nowNs = MS(20650);
    pin.aimValid[1] = 1;
    Vec3 lastPt = { st.fadeOutLastPose.position.x, st.fadeOutLastPose.position.y, st.fadeOutLastPose.position.z };
    pin.aimPoses[1] = aimToward(headPos, lastPt);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.postFadeSwallowed == 1);
    CHECK(pout.swallowHand == 1);

    // Q7a: Tab click & Pin click MUST NOT set valueEditHint!
    paletteInit(&st);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    paletteOpenFromBar(&st, head, 0, MS(30000));
    st.pinnedPose = panel;
    st.currentPose = panel;
    st.poseValid = 1;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0xF;
    pin.dt = 0.016f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.50f };
    pin.aimPoses[1] = aimToward(headPos, tab1Pt);
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;
    // Uniform press lock: press on Tab 1 then release on Tab 1 commits clickState == 1 with valueEditHint == 0
    pin.nowNs = MS(30100);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    paletteGluePostStep(&st, &pin, &pout);
    pin.nowNs = MS(30120);
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.valueEditHint == 0);

    // Pin click -> press + release -> valueEditHint == 0!
    float uPin = (PALETTE_PIN_X + PALETTE_PIN_SIZE * 0.5f) / (float)PALETTE_TEX_W;
    float vPin = (PALETTE_PIN_Y + PALETTE_PIN_SIZE * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 pinPt = { (uPin - 0.5f) * PALETTE_W_M, (0.5f - vPin) * PALETTE_H_M, -0.50f };
    pin.aimPoses[1] = aimToward(headPos, pinPt);
    for (int i = 0; i < 8; i++) {
        pin.nowNs = MS(30200 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.nowNs = MS(30350);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    paletteGluePostStep(&st, &pin, &pout);
    pin.nowNs = MS(30370);
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.valueEditHint == 0);

    // Q8: Near-ray beam longitudinal opacity fades smoothly to 10% at panel tip (along=1.0)
    CHECK_NEAR(paletteNearBeamAlongAlpha(0.0f), 0.0f, 1e-4f);
    CHECK(paletteNearBeamAlongAlpha(0.10f) > 0.85f);
    CHECK(paletteNearBeamAlongAlpha(0.50f) > 0.50f && paletteNearBeamAlongAlpha(0.50f) < 0.60f);
    CHECK_NEAR(paletteNearBeamAlongAlpha(1.0f), PALETTE_NEAR_BEAM_TIP_ALPHA, 1e-4f);
    CHECK_NEAR(paletteNearBeamAlongAlpha(1.0f), 0.10f, 1e-4f);
}

// M3: Per-hand session latch for runtimes that never report POSITION_TRACKED/ORIENTATION_TRACKED
// vs runtimes that do report TRACKED bits (plus log-once mode transitions & per-hand independence).
static void testM3PerHandTrackingLatchBothModesAndLogOnce(void) {
    uint64_t validOnly = PALETTE_LOC_POSITION_VALID_BIT | PALETTE_LOC_ORIENTATION_VALID_BIT;
    uint64_t fullTracked = validOnly | PALETTE_LOC_POSITION_TRACKED_BIT | PALETTE_LOC_ORIENTATION_TRACKED_BIT;
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();

    // Mode 1: Runtime NEVER reports TRACKED bits -> VALID is treated as tracked!
    PaletteState st;
    paletteInit(&st);
    int v = 0, t = 0;
    CHECK(paletteClassifyLocationFlagsForHand(&st.gripTrackLatch, 0, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_VALID_ONLY);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&st.gripTrackLatch, 0, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(v == 1 && t == 1);

    // F1 always-on shows IMMEDIATELY on valid-only runtime (0 dwell)!
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = v;
    rin.gripTracked = t;
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);

    // And stays open past 500 ms on this valid-only runtime!
    PaletteRenderPose rp;
    for (int i = 0; i <= 10; i++) {
        paletteClassifyLocationFlagsForHand(&st.gripTrackLatch, 0, validOnly, &v, &t);
        rin.gripValid = v;
        rin.gripTracked = t;
        rin.nowNs = MS(3000 + i * 50);
        paletteRaiseStep(&st, &rin);
        paletteStepPoseAndFade(&st, head, raised, v, t, 0, 0, 0.05f, rin.nowNs, 1, &rp);
    }
    CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);

    // Mode 2: Runtime reports TRACKED on Hand 0 -> latches Hand 0, logs once, then occlusion classifies tracked=0
    PaletteTrackingLatch latch;
    paletteTrackingLatchReset(&latch);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_TRACKED_BIT);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(v == 1 && t == 0);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_VALID_ONLY);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_TRACKED_BIT);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(v == 1 && t == 0);
}

// F1 + M4 + N3: Hidden pref stays hidden, tracking-loss fades out cleanly and restores on regain,
// and paletteShouldSuppressHand is 1 ONLY while palette is on hand AND visible (never when pinned or hidden)!
static void testF1TrackingLossFadeRestoreAndHandSuppressionSafety(void) {
    PaletteState st;
    PaletteSuppressLatch latch;
    paletteInit(&st);
    paletteSuppressLatchReset(&latch);

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    PalettePreGlueIn in;
    PalettePreGlueOut out;
    memset(&in, 0, sizeof(in));
    in.headPose = head;
    in.gripPose = raised;
    in.gripValid = 1;
    in.gripTracked = 1;
    in.colorScaleSupported = 1;
    in.dt = 0.05f;
    in.pressOff = 0.35f;

    // 1. Always-on opens on tracked hand and suppresses left hand ray
    in.nowNs = MS(1000);
    paletteGluePreStep(&st, &latch, &in, &out);
    in.nowNs = MS(1200);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 1 && st.pinned == 0);
    CHECK(out.renderPose.visible == 1 && out.renderPose.inputAllowed == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 1);
    CHECK(out.suppressRay[0] == 1);

    // 2. Pin in place -> mount hand is NO LONGER suppressed!
    in.nowNs = MS(1300);
    in.pinToggleRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    in.pinToggleRequested = 0;
    CHECK(st.open == 1 && st.pinned == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);
    CHECK(out.suppressRay[0] == 0);

    // 3. Unpin back to hand -> mount hand suppressed again
    in.nowNs = MS(1400);
    in.pinToggleRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    in.pinToggleRequested = 0;
    for (int ms = 1450; ms <= 1650; ms += 50) {
        in.nowNs = MS(ms);
        paletteGluePreStep(&st, &latch, &in, &out);
    }
    CHECK(st.open == 1 && st.pinned == 0 && st.animMode == PALETTE_ANIM_NONE);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 1);

    // 4. Tracking lost > 300 ms freeze + 250 ms fade-out -> invisible and NEVER suppresses hand!
    in.gripTracked = 0;
    for (int ms = 1700; ms <= 2350; ms += 50) {
        in.nowNs = MS(ms);
        paletteGluePreStep(&st, &latch, &in, &out);
    }
    CHECK(st.open == 0);
    CHECK(out.renderPose.visible == 0);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);
    CHECK(out.suppressRay[0] == 0);

    // 5. Tracking returns -> immediately restores and fades back in!
    in.gripTracked = 1;
    in.nowNs = MS(2400);
    paletteGluePreStep(&st, &latch, &in, &out);
    in.nowNs = MS(2600);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 1 && out.renderPose.visible == 1 && out.renderPose.inputAllowed == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 1);
    CHECK(out.suppressRay[0] == 1);
}

// S9: Near-ray beam strip is strictly Y-symmetric with +X hand->tip fade, and quad geometry
// maps local -W/2 to hand `start` and +W/2 to tip `end` with +Z facing viewer!
static void testS9NearBeamOrientationIndependent(void) {
    const int W = 64, H = 64;
    unsigned char rgba[64 * 64 * 4];
    paletteFillNearBeamStripRgba(rgba, W, H);

    // 1. Exact vertical symmetry: vertical texture flip (y -> H-1-y) is a bit-for-bit identity!
    for (int y = 0; y < H / 2; y++) {
        int mirY = H - 1 - y;
        for (int x = 0; x < W; x++) {
            const unsigned char* a = rgba + ((y * W) + x) * 4;
            const unsigned char* b = rgba + ((mirY * W) + x) * 4;
            CHECK(a[0] == b[0] && a[1] == b[1] && a[2] == b[2] && a[3] == b[3]);
        }
    }
    // 2. Along +X centerline: hand end (x=6, ~10% along) is bright, panel tip (x=63) is ~10% alpha!
    unsigned char handAlpha = rgba[((H / 2) * W + 6) * 4 + 3];
    unsigned char tipAlpha = rgba[((H / 2) * W + (W - 1)) * 4 + 3];
    CHECK(handAlpha > 210);
    CHECK(tipAlpha >= 20 && tipAlpha <= 30);

    // 3. Quad builder places local (-W/2,0,0) at hand `start`, (+W/2,0,0) at tip `end`, +Z toward head
    Vec3 starts[2] = { { 0.15f, -0.10f, -0.20f }, { 0.0f, 0.0f, -0.20f } };
    Vec3 ends[2] = { { -0.12f, -0.18f, -0.45f }, { 0.0f, 0.0f, -0.45f } }; // case 1: general; case 2: along sight line
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    for (int c = 0; c < 2; c++) {
        XrPosef pose;
        float qw = 0.0f, qh = 0.0f;
        paletteBuildNearBeamQuad(starts[c], ends[c], head, 0.0024f, &pose, &qw, &qh);
        Vec3 diff = vecSub(ends[c], starts[c]);
        float expLen = sqrtf(vecDot(diff, diff));
        CHECK_NEAR(qw, expLen, 1e-5f);
        CHECK_NEAR(qh, 0.0024f, 1e-6f);

        Vec3 negHalf = quatRotate(pose.orientation, (Vec3){ -qw * 0.5f, 0.0f, 0.0f });
        Vec3 posHalf = quatRotate(pose.orientation, (Vec3){  qw * 0.5f, 0.0f, 0.0f });
        Vec3 worldHand = { pose.position.x + negHalf.x, pose.position.y + negHalf.y, pose.position.z + negHalf.z };
        Vec3 worldTip  = { pose.position.x + posHalf.x, pose.position.y + posHalf.y, pose.position.z + posHalf.z };
        CHECK_NEAR(worldHand.x, starts[c].x, 1e-4f);
        CHECK_NEAR(worldHand.y, starts[c].y, 1e-4f);
        CHECK_NEAR(worldHand.z, starts[c].z, 1e-4f);
        CHECK_NEAR(worldTip.x, ends[c].x, 1e-4f);
        CHECK_NEAR(worldTip.y, ends[c].y, 1e-4f);
        CHECK_NEAR(worldTip.z, ends[c].z, 1e-4f);

        Vec3 qx = quatRotate(pose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
        Vec3 qy = quatRotate(pose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
        Vec3 qz = quatRotate(pose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
        // Right-handed basis: dot(qx x qy, qz) == +1
        CHECK_NEAR(vecDot(vecCross(qx, qy), qz), 1.0f, 1e-4f);
        if (c == 0) {
            Vec3 toHead = vecSub(head, (Vec3){ pose.position.x, pose.position.y, pose.position.z });
            CHECK(vecDot(qz, toHead) > 0.0f); // faces viewer
        }
    }
}

// H2: Parameterized mount pose (identity default, tilt=90 upright, tilt=0 flat, size_scale & x_cm)
// and debug.dreama.palette.gripmount string parsing / clamping (valid, partial, garbage).
static void testMountParamsGeometryParsingAndClamping(void) {
    XrPosef idGrip = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };

    // 1. Identity grip with default params -> expected side-held centre and normal
    PaletteMountParams def = paletteDefaultMountParams();
    XrPosef pDef = paletteComputeHandBasePoseWithParams(idGrip, 0, 0, &def);
    float defTiltRad = PALETTE_MOUNT_TILT_DEG_DEFAULT * (float)M_PI / 180.0f;
    float defX = PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT * 0.01f;
    float defY = PALETTE_MOUNT_BOTTOM_Y_CM_DEFAULT * 0.01f;
    float defZ = PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT * 0.01f;
    float rad20 = 20.0f * (float)M_PI / 180.0f;
    CHECK_NEAR(pDef.position.x, defX, 1e-5f);
    CHECK_NEAR(pDef.position.y, defY + 0.075f * sinf(defTiltRad), 1e-5f);
    CHECK_NEAR(pDef.position.z, defZ - 0.075f * cosf(defTiltRad), 1e-5f);
    Vec3 nDef = quatRotate(pDef.orientation, zLocal);
    Vec3 uDef = quatRotate(pDef.orientation, yLocal);
    Vec3 rDef = quatRotate(pDef.orientation, xLocal);
    CHECK_NEAR(nDef.x, 0.0f, 1e-5f);
    CHECK_NEAR(nDef.y, cosf(defTiltRad), 1e-5f);
    CHECK_NEAR(nDef.z, sinf(defTiltRad), 1e-5f);
    CHECK_NEAR(uDef.x, 0.0f, 1e-5f);
    CHECK_NEAR(uDef.y, sinf(defTiltRad), 1e-5f);
    CHECK_NEAR(uDef.z, -cosf(defTiltRad), 1e-5f);
    CHECK_NEAR(rDef.x, 1.0f, 1e-5f);
    CHECK_NEAR(rDef.y, 0.0f, 1e-5f);
    CHECK_NEAR(rDef.z, 0.0f, 1e-5f);

    // 2. tilt = 90 deg reproduces an upright panel facing the user (+Z normal, +Y up, +X right)
    PaletteMountParams upright = def;
    upright.tiltDeg = 90.0f;
    XrPosef pUp = paletteComputeHandBasePoseWithParams(idGrip, 0, 0, &upright);
    Vec3 nUp = quatRotate(pUp.orientation, zLocal);
    Vec3 uUp = quatRotate(pUp.orientation, yLocal);
    Vec3 rUp = quatRotate(pUp.orientation, xLocal);
    CHECK_NEAR(nUp.x, 0.0f, 1e-5f);
    CHECK_NEAR(nUp.y, 0.0f, 1e-5f);
    CHECK_NEAR(nUp.z, 1.0f, 1e-5f);
    CHECK_NEAR(uUp.x, 0.0f, 1e-5f);
    CHECK_NEAR(uUp.y, 1.0f, 1e-5f);
    CHECK_NEAR(uUp.z, 0.0f, 1e-5f);
    CHECK_NEAR(rUp.x, 1.0f, 1e-5f);
    CHECK_NEAR(pUp.position.x, defX, 1e-5f);
    CHECK_NEAR(pUp.position.y, defY + 0.075f, 1e-5f);
    CHECK_NEAR(pUp.position.z, defZ, 1e-5f);

    // 3. tilt = 0 deg lies flat (+Y normal, -Z up)
    PaletteMountParams flat = def;
    flat.tiltDeg = 0.0f;
    XrPosef pFlat = paletteComputeHandBasePoseWithParams(idGrip, 0, 0, &flat);
    Vec3 nFlat = quatRotate(pFlat.orientation, zLocal);
    Vec3 uFlat = quatRotate(pFlat.orientation, yLocal);
    CHECK_NEAR(nFlat.x, 0.0f, 1e-5f);
    CHECK_NEAR(nFlat.y, 1.0f, 1e-5f);
    CHECK_NEAR(nFlat.z, 0.0f, 1e-5f);
    CHECK_NEAR(uFlat.x, 0.0f, 1e-5f);
    CHECK_NEAR(uFlat.y, 0.0f, 1e-5f);
    CHECK_NEAR(uFlat.z, -1.0f, 1e-5f);
    CHECK_NEAR(pFlat.position.y, defY, 1e-5f);
    CHECK_NEAR(pFlat.position.z, defZ - 0.075f, 1e-5f);

    // 4. sizeScale and xCm: bottom edge stays anchored, right hand mirrors xCm, ray hit uses scaled size
    PaletteMountParams scaled = { 6.0f, -3.0f, 20.0f, 1.25f, 2.5f };
    XrPosef pScaleL = paletteComputeHandBasePoseWithParams(idGrip, 0, 0, &scaled);
    XrPosef pScaleR = paletteComputeHandBasePoseWithParams(idGrip, 1, 0, &scaled);
    float scaledHalfH = PALETTE_H_M * 1.25f * 0.5f;
    CHECK_NEAR(pScaleL.position.x,  0.025f, 1e-5f);
    CHECK_NEAR(pScaleR.position.x, -0.025f, 1e-5f);
    CHECK_NEAR(pScaleL.position.y, 0.060f + scaledHalfH * sinf(rad20), 1e-5f);
    CHECK_NEAR(pScaleL.position.z, -0.030f - scaledHalfH * cosf(rad20), 1e-5f);

    PaletteState st;
    paletteInit(&st);
    paletteSetMountParams(&st, scaled);
    CHECK_NEAR(paletteWidthM(&st), 0.25f, 1e-5f);
    CHECK_NEAR(paletteHeightM(&st), 0.1875f, 1e-5f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    PaletteHit hit;
    // x = +0.115 m is outside 20 cm default (halfW=0.10) but inside 25 cm scaled (halfW=0.125)
    paletteRayHit(&st, panel, aimToward(eye, (Vec3){ 0.115f, 0.0f, -0.50f }), 0xF, &hit);
    CHECK(hit.zone != PALETTE_HIT_NONE);
    paletteRayHit(&st, panel, aimToward(eye, (Vec3){ 0.128f, 0.0f, -0.50f }), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);

    // 5. String parsing: valid 4-field (defaults xCm) & 5-field (with spaces)
    PaletteMountParams p;
    CHECK(paletteParseMountParams("3.0,2.0,20,1.0", &p) == 1);
    CHECK_NEAR(p.bottomYCm, 3.0f, 1e-4f);
    CHECK_NEAR(p.bottomZCm, 2.0f, 1e-4f);
    CHECK_NEAR(p.tiltDeg, 20.0f, 1e-4f);
    CHECK_NEAR(p.sizeScale, 1.0f, 1e-4f);
    CHECK_NEAR(p.xCm, PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT, 1e-4f);

    CHECK(paletteParseMountParams(" 6.5 , -3.25 , 35 , 1.25 , -2.5 ", &p) == 1);
    CHECK_NEAR(p.bottomYCm, 6.5f, 1e-4f);
    CHECK_NEAR(p.bottomZCm, -3.25f, 1e-4f);
    CHECK_NEAR(p.tiltDeg, 35.0f, 1e-4f);
    CHECK_NEAR(p.sizeScale, 1.25f, 1e-4f);
    CHECK_NEAR(p.xCm, -2.5f, 1e-4f);

    // 6. Clamping to sane ranges: y -5..30, z -30..15, tilt -30..120, scale 0.5..1.5, x -25..25
    CHECK(paletteParseMountParams("50,-80,180,3.0,40", &p) == 1);
    CHECK_NEAR(p.bottomYCm, 30.0f, 1e-4f);
    CHECK_NEAR(p.bottomZCm, -30.0f, 1e-4f);
    CHECK_NEAR(p.tiltDeg, 120.0f, 1e-4f);
    CHECK_NEAR(p.sizeScale, 1.5f, 1e-4f);
    CHECK_NEAR(p.xCm, 25.0f, 1e-4f);

    CHECK(paletteParseMountParams("-20,50,-60,0.1,-40", &p) == 1);
    CHECK_NEAR(p.bottomYCm, -5.0f, 1e-4f);
    CHECK_NEAR(p.bottomZCm, 15.0f, 1e-4f);
    CHECK_NEAR(p.tiltDeg, -30.0f, 1e-4f);
    CHECK_NEAR(p.sizeScale, 0.5f, 1e-4f);
    CHECK_NEAR(p.xCm, -25.0f, 1e-4f);

    // 7. Partial strings -> rejected (returns 0) and falls back cleanly to built-in default
    const char* partials[] = {
        "6",
        "6,-3",
        "6,-3,25",
        "6,-3,25,",
        "6,-3,25,1.0,"
    };
    for (int i = 0; i < 5; i++) {
        p.bottomYCm = 99.0f;
        CHECK(paletteParseMountParams(partials[i], &p) == 0);
        CHECK_NEAR(p.bottomYCm, def.bottomYCm, 1e-4f);
        CHECK_NEAR(p.bottomZCm, def.bottomZCm, 1e-4f);
        CHECK_NEAR(p.tiltDeg, def.tiltDeg, 1e-4f);
        CHECK_NEAR(p.sizeScale, def.sizeScale, 1e-4f);
        CHECK_NEAR(p.xCm, def.xCm, 1e-4f);
    }

    // 8. Empty & garbage strings -> rejected (returns 0) and falls back cleanly to built-in default
    const char* garbage[] = {
        NULL,
        "",
        "   \t\n ",
        "garbage",
        "6,-3,foo,1.0",
        "6,-3,20,1.0xyz",
        "6,-3,20,1.0,0,99",
        "6,-3,20,1.0,0,",
        "nan,-2,20,1.0",
        "inf,-2,20,1.0",
        ",4.5,-2,20,1.0",
        "4.5,,20,1.0"
    };
    for (int i = 0; i < 12; i++) {
        p.bottomYCm = -99.0f;
        CHECK(paletteParseMountParams(garbage[i], &p) == 0);
        CHECK_NEAR(p.bottomYCm, def.bottomYCm, 1e-4f);
        CHECK_NEAR(p.bottomZCm, def.bottomZCm, 1e-4f);
        CHECK_NEAR(p.tiltDeg, def.tiltDeg, 1e-4f);
        CHECK_NEAR(p.sizeScale, def.sizeScale, 1e-4f);
        CHECK_NEAR(p.xCm, def.xCm, 1e-4f);
    }
}

// H1: Verify near-ray interaction from the other hand, back-side rejection, pin-in-place,
// and fly-back work cleanly with the new thumb-web pose.
static void testThumbWebNearRayPinAndFlyBack(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef leftGrip = identityPose(-0.15f, -0.30f, -0.40f);
    PaletteRenderPose rp;

    // Open always-on hand palette in thumb-web pose
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = leftGrip;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(1000);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, leftGrip, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // Compute world point of Tab 1 centre on the thumb-web panel
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1World = screenPoint(uTab1, vTab1, rp.pose, paletteWidthM(&st), paletteHeightM(&st), 0.0f, 0);

    // 1. Right hand aiming from above/front onto Tab 1 activates near-ray and commits click
    Vec3 rightAbove = { 0.12f, -0.16f, -0.34f };
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0x1F;
    pin.dt = 0.016f;
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(rightAbove, vecSub(tab1World, rightAbove));
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1220 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(pout.claimed == 1 && pout.claimedHand == 1);
    CHECK(pout.nearRayActive == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 1);

    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1320);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1 && st.pressLockZone == PALETTE_HIT_TAB && st.pressLockIndex == 1);

    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.nowNs = MS(1340);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.clickPx >= PALETTE_TAB1_X && pout.clickPx <= PALETTE_TAB1_X + PALETTE_TAB1_W);

    // 2. Ray originating from underneath/behind the thumb-web plane is rejected (front-side only)
    Vec3 rightUnder = { 0.12f, -0.38f, -0.48f };
    pin.aimPoses[1] = aimToward(rightUnder, vecSub(tab1World, rightUnder));
    pin.nowNs = MS(1360);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 0 && pout.hit.zone == PALETTE_HIT_NONE);

    // 3. Pin in place keeps exact thumb-web pose; right hand continues interacting after left hand moves
    XrPosef pinnedBefore = rp.pose;
    paletteTogglePin(&st, headPos, 0, MS(1400));
    CHECK(st.pinned == 1);
    XrPosef movedLeftGrip = identityPose(-0.30f, -0.40f, -0.35f);
    Vec3 upAxis = { 0.0f, 1.0f, 0.0f };
    movedLeftGrip.orientation = axisAngleQuat(upAxis, 0.5f);
    paletteStepPoseAndFade(&st, head, movedLeftGrip, 1, 1, 0, 0, 0.016f, MS(1450), 1, &rp);
    CHECK_NEAR(rp.pose.position.x, pinnedBefore.position.x, 1e-5f);
    CHECK_NEAR(rp.pose.position.y, pinnedBefore.position.y, 1e-5f);
    CHECK_NEAR(rp.pose.position.z, pinnedBefore.position.z, 1e-5f);

    pin.renderPose = rp;
    pin.aimPoses[1] = aimToward(rightAbove, vecSub(tab1World, rightAbove));
    pin.nowNs = MS(1460);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 1 && pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 1);

    // 4. Unpin flies back smoothly over 200 ms to the moved/rotated left hand's thumb-web pose
    paletteTogglePin(&st, headPos, 0, MS(1500));
    CHECK(st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, movedLeftGrip, 1, 1, 0, 0, 0.016f, MS(1600), 1, &rp);
    CHECK(rp.visible == 1 && rp.inputAllowed == 0);
    paletteStepPoseAndFade(&st, head, movedLeftGrip, 1, 1, 0, 0, 0.016f, MS(1710), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE && rp.visible == 1 && rp.inputAllowed == 1);
    XrPosef expectedTarget = paletteComputeHandBasePose(movedLeftGrip, 0, 0);
    CHECK_NEAR(rp.pose.position.x, expectedTarget.position.x, 1e-4f);
    CHECK_NEAR(rp.pose.position.y, expectedTarget.position.y, 1e-4f);
    CHECK_NEAR(rp.pose.position.z, expectedTarget.position.z, 1e-4f);
}

// Amendment: Natural hold visibility & forward extent (grip pitched +15 deg and -30 deg,
// eye 35 cm above and 35 cm behind): front face must be visible from eye (normal within
// 75 deg of eye direction) and panel must extend forward ahead of grip origin (not behind
// toward the wrist). Also tests paletteComputeGripInAim diagnostic transform.
static void testGripMountNaturalHoldAndGripInAim(void) {
    Vec3 localX = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 gripOrigin = { -0.10f, -0.35f, -0.35f };
    // Eye sits 35 cm above and 35 cm behind the grip origin
    Vec3 eye = { gripOrigin.x, gripOrigin.y + 0.35f, gripOrigin.z + 0.35f };
    const float pitchesDeg[2] = { 15.0f, -30.0f };
    float halfH = PALETTE_H_M * 0.5f;

    for (int i = 0; i < 2; i++) {
        XrPosef grip = identityPose(gripOrigin.x, gripOrigin.y, gripOrigin.z);
        grip.orientation = axisAngleQuat(localX, pitchesDeg[i] * (float)M_PI / 180.0f);
        XrPosef pal = paletteComputeHandBasePose(grip, 0, 0);

        // Front face visible from eye: normal within 75 deg of eye direction
        float normAngleDeg = paletteNormalAngleDeg(pal, eye);
        CHECK(normAngleDeg < 75.0f);
        Vec3 palN = quatRotate(pal.orientation, zLocal);
        Vec3 toEye = vecSub(eye, (Vec3){ pal.position.x, pal.position.y, pal.position.z });
        CHECK(vecDot(palN, toEye) > 0.0f);

        // Panel extends forward ahead of the grip origin (does not pass behind toward wrist)
        Vec3 palU = quatRotate(pal.orientation, yLocal);
        Vec3 topWorld = {
            pal.position.x + halfH * palU.x,
            pal.position.y + halfH * palU.y,
            pal.position.z + halfH * palU.z
        };
        Vec3 botWorld = {
            pal.position.x - halfH * palU.x,
            pal.position.y - halfH * palU.y,
            pal.position.z - halfH * palU.z
        };
        CHECK(pal.position.z < grip.position.z);
        CHECK(topWorld.z < pal.position.z);
        CHECK(botWorld.z <= grip.position.z + 0.030f);

        // In grip local frame: centre and top are strictly forward (-Z), bottom anchored at default bottomZ
        XrPosef palInGrip = poseInFrame(grip, pal);
        Vec3 uInGrip = quatRotate(palInGrip.orientation, yLocal);
        CHECK(palInGrip.position.z < 0.0f);
        CHECK(uInGrip.z < 0.0f);
        CHECK_NEAR(palInGrip.position.z - halfH * uInGrip.z,
                   PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT * 0.01f, 1e-4f);
        CHECK(palInGrip.position.z + halfH * uInGrip.z < palInGrip.position.z);
    }

    // Diagnostic aim->grip relative transform: exact quaternion, axes & world-pose invariance
    XrPosef baseAim = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef baseGrip = identityPose(0.01f, -0.02f, 0.04f);
    // Simulate a grip rotated -45 deg around X and +90 deg around Z relative to aim
    XrQuaternionf qRelExp = quatNorm(quatMul(
            axisAngleQuat(localX, -45.0f * (float)M_PI / 180.0f),
            axisAngleQuat(zLocal, 90.0f * (float)M_PI / 180.0f)));
    baseGrip.orientation = qRelExp;

    PaletteGripInAim gia0;
    paletteComputeGripInAim(baseAim, baseGrip, &gia0);
    CHECK(gia0.quat.w >= 0.0f);
    CHECK_NEAR(gia0.posInAim.x, 0.01f, 1e-5f);
    CHECK_NEAR(gia0.posInAim.y, -0.02f, 1e-5f);
    CHECK_NEAR(gia0.posInAim.z, 0.04f, 1e-5f);
    // Grip axes in aim frame must match rotating basis vectors by qRelExp
    Vec3 expX = quatRotate(qRelExp, (Vec3){ 1.0f, 0.0f, 0.0f });
    Vec3 expY = quatRotate(qRelExp, (Vec3){ 0.0f, 1.0f, 0.0f });
    Vec3 expZ = quatRotate(qRelExp, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(gia0.gripXInAim.x, expX.x, 1e-4f);
    CHECK_NEAR(gia0.gripXInAim.y, expX.y, 1e-4f);
    CHECK_NEAR(gia0.gripXInAim.z, expX.z, 1e-4f);
    CHECK_NEAR(gia0.gripYInAim.x, expY.x, 1e-4f);
    CHECK_NEAR(gia0.gripYInAim.y, expY.y, 1e-4f);
    CHECK_NEAR(gia0.gripYInAim.z, expY.z, 1e-4f);
    CHECK_NEAR(gia0.gripZInAim.x, expZ.x, 1e-4f);
    CHECK_NEAR(gia0.gripZInAim.y, expZ.y, 1e-4f);
    CHECK_NEAR(gia0.gripZInAim.z, expZ.z, 1e-4f);
    // Right-handed orthonormal axes
    CHECK_NEAR(vecDot(vecCross(gia0.gripXInAim, gia0.gripYInAim), gia0.gripZInAim), 1.0f, 1e-4f);

    // Apply arbitrary world transform to both aim and grip -> grip-in-aim is strictly invariant!
    XrQuaternionf worldRot = quatNorm(quatMul(
            axisAngleQuat(yLocal, 1.1f),
            axisAngleQuat(localX, -0.4f)));
    Vec3 worldTrans = { -0.25f, 0.40f, -0.60f };
    XrPosef movedAim;
    movedAim.orientation = worldRot;
    movedAim.position.x = worldTrans.x;
    movedAim.position.y = worldTrans.y;
    movedAim.position.z = worldTrans.z;
    Vec3 offsetWorld = quatRotate(worldRot, (Vec3){ 0.01f, -0.02f, 0.04f });
    XrPosef movedGrip;
    movedGrip.orientation = quatNorm(quatMul(worldRot, qRelExp));
    movedGrip.position.x = worldTrans.x + offsetWorld.x;
    movedGrip.position.y = worldTrans.y + offsetWorld.y;
    movedGrip.position.z = worldTrans.z + offsetWorld.z;

    PaletteGripInAim gia1;
    paletteComputeGripInAim(movedAim, movedGrip, &gia1);
    CHECK_NEAR(gia1.quat.x, gia0.quat.x, 1e-4f);
    CHECK_NEAR(gia1.quat.y, gia0.quat.y, 1e-4f);
    CHECK_NEAR(gia1.quat.z, gia0.quat.z, 1e-4f);
    CHECK_NEAR(gia1.quat.w, gia0.quat.w, 1e-4f);
    CHECK_NEAR(gia1.posInAim.x, gia0.posInAim.x, 1e-4f);
    CHECK_NEAR(gia1.posInAim.y, gia0.posInAim.y, 1e-4f);
    CHECK_NEAR(gia1.posInAim.z, gia0.posInAim.z, 1e-4f);
    CHECK_NEAR(gia1.gripZInAim.x, gia0.gripZInAim.x, 1e-4f);
    CHECK_NEAR(gia1.gripZInAim.y, gia0.gripZInAim.y, 1e-4f);
    CHECK_NEAR(gia1.gripZInAim.z, gia0.gripZInAim.z, 1e-4f);
}

static float distFromOrigin(XrPosef p) {
    return sqrtf(p.position.x * p.position.x + p.position.y * p.position.y
                 + p.position.z * p.position.z);
}

// C8: what the palette shows in front of the face stays in front of a near
// picture (0.85 of its viewing distance, screenHeadUiDistM), the pinned one
// keeping the angle it covers at PALETTE_PIN_DIST_M
static void testPaletteStaysInFrontOfNearScreen(void) {
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    PaletteState st;
    paletteInit(&st);

    // No near picture (streaming, a room, head locked) or a far one: as it was
    CHECK_NEAR(palettePinDistM(&st), PALETTE_PIN_DIST_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMaxEnterM(&st), PALETTE_RAISE_DIST_MAX_ENTER_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMaxExitM(&st), PALETTE_RAISE_DIST_MAX_EXIT_M, 1e-6f);
    st.screenViewDistM = 2.0f;
    CHECK_NEAR(palettePinDistM(&st), PALETTE_PIN_DIST_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMaxEnterM(&st), PALETTE_RAISE_DIST_MAX_ENTER_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMaxExitM(&st), PALETTE_RAISE_DIST_MAX_EXIT_M, 1e-6f);
    paletteOpenFromBar(&st, head, 1, MS(1000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteWidthM(&st), PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT, 1e-6f);

    // A picture at 0.5 m: before, the pinned palette opened at 0.5 m, at the picture
    // and drawn over it; the raise window let a palette in up to 0.6 m and kept it to 0.7
    paletteInit(&st);
    st.screenViewDistM = 0.5f;
    CHECK_NEAR(palettePinDistM(&st), 0.425f, 1e-5f);
    CHECK_NEAR(paletteRaiseDistMaxEnterM(&st), 0.425f, 1e-5f);
    CHECK_NEAR(paletteRaiseDistMaxExitM(&st), 0.475f, 1e-5f);
    CHECK(paletteRaiseDistMaxExitM(&st) < st.screenViewDistM);
    paletteOpenFromBar(&st, head, 1, MS(1000));
    CHECK(st.open && st.pinned);
    float pinD = distFromOrigin(st.pinnedPose);
    CHECK_NEAR(pinD, 0.425f, 1e-4f);
    CHECK(pinD < st.screenViewDistM);
    // The same angle as at PALETTE_PIN_DIST_M: width over distance unchanged
    CHECK_NEAR(paletteWidthM(&st) / pinD,
               PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT / PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteHeightM(&st) / pinD,
               PALETTE_H_M * PALETTE_MOUNT_SCALE_DEFAULT / PALETTE_PIN_DIST_M, 1e-4f);

    // Dragged out past the picture, it stops in front of it on the line from the eyes
    XrPosef aim = identityPose(0.0f, -0.1f, -0.1f);
    paletteStartDrag(&st, aim, headPos, 1, MS(1100));
    XrPosef pushed = aim;
    pushed.position.z = -0.6f;
    paletteStepDrag(&st, pushed, headPos);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), 0.425f, 1e-3f);
    // Pulled back in, it follows the hand again
    XrPosef pulled = aim;
    pulled.position.z = -0.05f;
    paletteStepDrag(&st, pulled, headPos);
    CHECK(distFromOrigin(st.pinnedPose) < 0.42f);
    paletteEndDrag(&st);

    // Pinned at 0.5 m before the picture came nearer: reopened in view, it does not
    // come back at the old spot behind the picture
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, head, 0, 1, MS(2000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    paletteClose(&st, MS(2100));
    st.screenViewDistM = 0.5f;
    paletteOpenFromMenu(&st, head, head, 0, 1, MS(3000));
    CHECK(st.open && st.pinned);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), 0.425f, 1e-4f);
    // One still in front of it is reused where it was
    paletteClose(&st, MS(3100));
    st.screenViewDistM = 0.6f;
    paletteOpenFromMenu(&st, head, head, 0, 1, MS(4000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), 0.425f, 1e-4f);

    // NIT: the raise window at the nearest picture (0.25 m): the far end at 0.85 of it, and
    // before the near end stayed at 0.20 m, a window of 1.25 cm; it now keeps 10 cm
    paletteInit(&st);
    CHECK_NEAR(paletteRaiseDistMinEnterM(&st), PALETTE_RAISE_DIST_MIN_ENTER_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMinExitM(&st), PALETTE_RAISE_DIST_MIN_EXIT_M, 1e-6f);
    st.screenViewDistM = 0.5f;
    CHECK_NEAR(paletteRaiseDistMinEnterM(&st), PALETTE_RAISE_DIST_MIN_ENTER_M, 1e-6f);
    CHECK_NEAR(paletteRaiseDistMinExitM(&st), PALETTE_RAISE_DIST_MIN_EXIT_M, 1e-6f);
    for (float d = SCREEN_VIEW_DIST_MIN_M; d <= 3.0f; d += 0.01f) {
        st.screenViewDistM = d;
        float minE = paletteRaiseDistMinEnterM(&st), maxE = paletteRaiseDistMaxEnterM(&st);
        float minX = paletteRaiseDistMinExitM(&st), maxX = paletteRaiseDistMaxExitM(&st);
        CHECK(maxE - minE >= PALETTE_RAISE_DIST_MIN_WINDOW_M - 1e-5f);
        CHECK(minE <= PALETTE_RAISE_DIST_MIN_ENTER_M && minE >= PALETTE_RAISE_DIST_FLOOR_M);
        CHECK(minX < minE && maxX >= maxE && maxX < d);
        CHECK_NEAR(minE - minX, PALETTE_RAISE_DIST_MIN_ENTER_M - PALETTE_RAISE_DIST_MIN_EXIT_M, 1e-5f);
    }
    st.screenViewDistM = 0.25f;
    CHECK_NEAR(paletteRaiseDistMaxEnterM(&st), 0.2125f, 1e-5f);
    CHECK_NEAR(paletteRaiseDistMinEnterM(&st), 0.1125f, 1e-5f);
    {
        // A palm raised 16 cm from the eyes in front of that picture opens it (before, under
        // the 0.20 m near end, it could not)
        float zAt = 0.0f, distAt = 0.0f;
        for (float z = -0.08f; z >= -0.30f; z -= 0.0025f) {
            XrPosef base = paletteComputeHandBasePose(identityPose(0.0f, -0.02f, z), 0, 1);
            float dd = distFromOrigin(base);
            if (dd >= 0.155f && dd <= 0.165f) {
                zAt = z;
                distAt = dd;
                break;
            }
        }
        CHECK(distAt > 0.15f && distAt < PALETTE_RAISE_DIST_MIN_ENTER_M);
        paletteSetDebugHandRaise(&st, 1);
        PaletteRaiseIn rin;
        memset(&rin, 0, sizeof(rin));
        rin.headPose = head;
        rin.gripPose = identityPose(0.0f, -0.02f, zAt);
        rin.gripValid = 1;
        rin.gripTracked = 1;
        rin.handTracking = 1;
        rin.palmOpen = 1;
        rin.nowNs = MS(9000);
        paletteRaiseStep(&st, &rin);
        rin.nowNs = MS(9400);
        CHECK(paletteRaiseStep(&st, &rin) == 1);
        CHECK(st.open == 1);
        // The same palm with the picture at 2 m (the near end back at 0.20 m) does not
        paletteInit(&st);
        paletteSetDebugHandRaise(&st, 1);
        st.screenViewDistM = 2.0f;
        rin.nowNs = MS(10000);
        paletteRaiseStep(&st, &rin);
        rin.nowNs = MS(10400);
        CHECK(paletteRaiseStep(&st, &rin) == 0);
        CHECK(st.open == 0);
    }

    // Pinned where it stood (taken off the hand), it keeps its own size
    paletteInit(&st);
    st.screenViewDistM = 0.5f;
    st.open = 1;
    st.pinned = 0;
    st.poseValid = 1;
    st.currentPose = identityPose(0.0f, -0.2f, -0.3f);
    paletteTogglePin(&st, headPos, 0, MS(5000));
    CHECK(st.pinned);
    CHECK_NEAR(paletteWidthM(&st), PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT, 1e-6f);
}

// The ray from the eyes through the point (u, v) of the palette as shown
static XrPosef aimAtPalette(XrPosef palettePose, const PaletteState* st, float u, float v) {
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 at = screenPoint(u, v, palettePose, paletteWidthM(st), paletteHeightM(st), 0.0f, 0);
    return aimToward(eye, vecSub(at, eye));
}

// Round the viewer with a controller the palette opens pinned 2 m out, grown
// 4 times so it covers the angle it does at half a metre, every hit test going
// by the size drawn; the fingers keep it at half a metre; it grows and shrinks
// on the way between the hand and the pin; and a far pin is not reused flat
static void testPaletteFarPin(void) {
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    const float ownW = PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT;
    PaletteState st;

    // Flat (no far distance): half a metre, its own size, as ever
    paletteInit(&st);
    CHECK(st.farPinDistM == 0.0f);
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    CHECK(st.pinFar == 0);

    // A controller, round the viewer
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK(st.open && st.pinned && st.pinFar);
    float d = distFromOrigin(st.pinnedPose);
    CHECK_NEAR(d, IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(st.pinScale, IMMERSIVE_PALETTE_PIN_DIST_M / PALETTE_PIN_DIST_M, 1e-5f);
    // The same angle as at half a metre (before, the size was held to 1 and
    // above it the palette was a quarter the size to the eye)
    CHECK_NEAR(paletteWidthM(&st) / d, ownW / PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteHeightM(&st) / d,
               PALETTE_H_M * PALETTE_MOUNT_SCALE_DEFAULT / PALETTE_PIN_DIST_M, 1e-4f);
    // The same 20 degrees under the gaze
    CHECK_NEAR(paletteGazeAngleDeg(st.pinnedPose, head), PALETTE_PIN_DROP_DEG, 0.05f);
    // Pointed at: the edges are where the drawn palette's are
    PaletteHit hit;
    XrPosef inside = aimAtPalette(st.pinnedPose, &st, 0.97f, 0.5f);
    paletteRayHit(&st, st.pinnedPose, inside, 0, &hit);
    CHECK(hit.zone != PALETTE_HIT_NONE);
    CHECK_NEAR(hit.u, 0.97f, 2e-3f);
    CHECK_NEAR(hit.v, 0.5f, 2e-3f);
    XrPosef outside = aimAtPalette(st.pinnedPose, &st, 1.03f, 0.5f);
    paletteRayHit(&st, st.pinnedPose, outside, 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);
    XrPosef below = aimAtPalette(st.pinnedPose, &st, 0.5f, 1.03f);
    paletteRayHit(&st, st.pinnedPose, below, 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);
    // Opened again where it is: it closes, keeping what it was
    paletteOpenFromBar(&st, head, 0, MS(2000));
    CHECK(st.open == 0);
    CHECK(st.pinFar == 1);
    CHECK_NEAR(st.pinScale, 4.0f, 1e-5f);

    // The fingers, round the viewer: half a metre still, within their reach
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 1, MS(1000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    CHECK(st.pinFar == 0);
    paletteClose(&st, MS(1100));
    paletteOpenFromMenu(&st, head, head, 0, 1, MS(1200));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);

    // Kept in front of a panel the viewer brought in to its nearest
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_MIN_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    CHECK(distFromOrigin(st.pinnedPose) < IMMERSIVE_PANEL_DIST_MIN_M);

    // Sent from the hand to the pin: it grows on the way, from its own size
    // to 4 times, never past, rather than at the hand at once
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    st.open = 1;
    st.pinned = 0;
    st.poseValid = 1;
    st.currentPose = identityPose(0.0f, -0.2f, -0.35f);
    paletteOpenFromBar(&st, head, 0, MS(3000));
    CHECK(st.pinned && st.animMode == PALETTE_ANIM_TO_PINNED);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    XrPosef grip = identityPose(0.0f, -0.25f, -0.4f);
    PaletteRenderPose rp;
    float prevW = paletteWidthM(&st);
    for (int i = 1; i <= 12; i++) {
        paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(3000 + i * 20), 1, &rp);
        float w = paletteWidthM(&st);
        CHECK(w >= prevW - 1e-6f);
        CHECK(w <= ownW * 4.0f + 1e-5f);
        prevW = w;
    }
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK_NEAR(paletteWidthM(&st), ownW * 4.0f, 1e-5f);
    // Half way through the flight it was neither size
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    st.open = 1;
    st.poseValid = 1;
    st.currentPose = identityPose(0.0f, -0.2f, -0.35f);
    paletteOpenFromBar(&st, head, 0, MS(3000));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(3100), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED);
    CHECK(paletteWidthM(&st) > ownW * 1.5f && paletteWidthM(&st) < ownW * 4.0f);

    // Back to the hand: from 4 times down to its own on the way
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(3300), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    paletteTogglePin(&st, headPos, 0, MS(4000));
    CHECK(st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    CHECK_NEAR(paletteWidthM(&st), ownW * 4.0f, 1e-5f);
    prevW = paletteWidthM(&st);
    for (int i = 1; i <= 12; i++) {
        paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(4000 + i * 20), 1, &rp);
        float w = paletteWidthM(&st);
        CHECK(w <= prevW + 1e-6f);
        CHECK(w >= ownW - 1e-6f);
        prevW = w;
    }
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    // Taken off the hand where it is: pinned at its own size, not a far pin
    paletteTogglePin(&st, headPos, 0, MS(5000));
    CHECK(st.pinned && st.pinFar == 0);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);

    // A far pin reopened round the viewer is reused where it was, its size
    // kept; once the picture is flat it is not, and opens at half a metre
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromMenu(&st, head, head, 0, 0, MS(6000));
    CHECK(st.pinned && st.pinFar);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    paletteClose(&st, MS(6100));
    paletteOpenFromMenu(&st, head, head, 0, 0, MS(6200));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteWidthM(&st), ownW * 4.0f, 1e-5f);
    paletteClose(&st, MS(6300));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 0.0f;
    paletteOpenFromMenu(&st, head, head, 0, 0, MS(6400));
    CHECK(st.pinned && st.pinFar == 0);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
}

static Vec3 vecScale(Vec3 v, float k) {
    Vec3 r = { v.x * k, v.y * k, v.z * k };
    return r;
}

// The aim that puts a dragged palette at pos, the drag's offset from its start
static XrPosef dragAimFor(const PaletteState* st, Vec3 pos) {
    Vec3 offset = { st->dragStartPose.position.x - st->dragStartAim.position.x,
                    st->dragStartPose.position.y - st->dragStartAim.position.y,
                    st->dragStartPose.position.z - st->dragStartAim.position.z };
    XrPosef aim = st->dragStartAim;
    aim.position.x = pos.x - offset.x;
    aim.position.y = pos.y - offset.y;
    aim.position.z = pos.z - offset.z;
    return aim;
}

// Dragged, a palette pinned 2 m out keeps the angle it covers: brought in to
// the eyes it is its own size, not 4 times it; taken back out it grows again,
// up to what it had; left near it is an ordinary pin. One pinned off the hand
// keeps its own size wherever it goes, as ever.
static void testPaletteFarPinDrag(void) {
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    const float ownW = PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT;
    PaletteState st;
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK(st.pinFar && st.pinScale > 3.99f);
    Vec3 start = { st.pinnedPose.position.x, st.pinnedPose.position.y,
                   st.pinnedPose.position.z };

    paletteStartDrag(&st, identityPose(0.1f, -0.3f, -0.4f), headPos, 1, MS(1100));
    CHECK(st.dragging);
    CHECK_NEAR(st.dragStartScale, 4.0f, 1e-5f);
    // Along the line to the eyes, from 2 m in to 0.3: the angle held to 0.5 m,
    // its own size nearer than that
    float prevW = paletteWidthM(&st);
    for (int i = 0; i <= 17; i++) {
        float d = 2.0f - 0.1f * (float)i;
        Vec3 pos = vecScale(start, d / IMMERSIVE_PALETTE_PIN_DIST_M);
        paletteStepDrag(&st, dragAimFor(&st, pos), headPos);
        float got = distFromOrigin(st.pinnedPose);
        CHECK_NEAR(got, d, 1e-3f);
        float w = paletteWidthM(&st);
        CHECK(w <= prevW + 1e-6f);
        if (d >= PALETTE_PIN_DIST_M) {
            CHECK_NEAR(w / got, ownW / PALETTE_PIN_DIST_M, 1e-3f);
        }
        else {
            CHECK_NEAR(w, ownW, 1e-6f);
        }
        prevW = w;
    }
    // At the eyes it is its own size, and the edges are where it is drawn
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    PaletteHit hit;
    paletteRayHit(&st, st.pinnedPose, aimAtPalette(st.pinnedPose, &st, 0.97f, 0.5f), 0, &hit);
    CHECK(hit.zone != PALETTE_HIT_NONE);
    paletteRayHit(&st, st.pinnedPose, aimAtPalette(st.pinnedPose, &st, 1.03f, 0.5f), 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);
    // Back out to 1.5 m and past 2: grows again, to no more than it had
    paletteStepDrag(&st, dragAimFor(&st, vecScale(start, 0.75f)), headPos);
    CHECK_NEAR(paletteWidthM(&st), ownW * 3.0f, 1e-4f);
    paletteStepDrag(&st, dragAimFor(&st, vecScale(start, 1.5f)), headPos);
    CHECK_NEAR(paletteWidthM(&st), ownW * 4.0f, 1e-5f);
    // Let go at 1.2 m: still a far pin, at the size it was left at
    paletteStepDrag(&st, dragAimFor(&st, vecScale(start, 0.6f)), headPos);
    paletteEndDrag(&st);
    CHECK(st.dragging == 0 && st.pinFar == 1);
    CHECK_NEAR(st.pinScale, 2.4f, 1e-4f);
    // Taken again from there it grows back only as far as 2.4
    paletteStartDrag(&st, identityPose(0.0f, -0.3f, -0.4f), headPos, 0, MS(1200));
    CHECK_NEAR(st.dragStartScale, 2.4f, 1e-4f);
    paletteStepDrag(&st, dragAimFor(&st, vecScale(start, 1.0f)), headPos);
    CHECK_NEAR(st.pinScale, 2.4f, 1e-4f);
    // Let go at the eyes: an ordinary pin at its own size
    paletteStepDrag(&st, dragAimFor(&st, vecScale(start, 0.15f)), headPos);
    paletteEndDrag(&st);
    CHECK(st.pinFar == 0);
    CHECK_NEAR(st.pinScale, 1.0f, 1e-6f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    // Which a drag back out no longer grows
    paletteStartDrag(&st, identityPose(0.0f, -0.3f, -0.4f), headPos, 1, MS(1300));
    paletteStepDrag(&st, dragAimFor(&st, start), headPos);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    paletteEndDrag(&st);

    // Pinned off the hand by a drag: its own size, out at 2 m too
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    st.open = 1;
    st.poseValid = 1;
    st.currentPose = identityPose(0.0f, -0.2f, -0.35f);
    paletteStartDrag(&st, identityPose(0.0f, -0.3f, -0.3f), headPos, 1, MS(2000));
    CHECK(st.pinned && st.pinFar == 0);
    CHECK_NEAR(st.dragStartScale, 1.0f, 1e-6f);
    paletteStepDrag(&st, dragAimFor(&st, start), headPos);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-3f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    paletteEndDrag(&st);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
}

// Steps the palette's flight to its end
static void flyOut(PaletteState* st, XrPosef head, int64_t fromNs) {
    XrPosef grip = identityPose(0.0f, -0.25f, -0.4f);
    PaletteRenderPose rp;
    for (int i = 1; i <= 15 && st->animMode != PALETTE_ANIM_NONE; i++) {
        paletteStepPoseAndFade(st, head, grip, 1, 1, 0, 0, 0.016f, fromNs + MS(i * 20), 1, &rp);
    }
}

// A palette pinned 2 m out round the viewer once the source is flat: past a
// flat picture nearer than that it comes in front of it by the half-metre
// rule, the size easing back to its own; in front of one further off it stays,
// until the picture is brought in front of it
static void testPaletteFarPinGoneFlat(void) {
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    const float ownW = PALETTE_W_M * PALETTE_MOUNT_SCALE_DEFAULT;
    PaletteState st;

    // Round the viewer, then flat with the screen at 1.5 m
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK(st.pinFar);
    // Still round the viewer: nothing moves, even with the panel near
    paletteFollowFarPin(&st, head, 0, MS(1050));
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1060));
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    CHECK(st.open && st.pinned && st.pinFar == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    // It sets off at the size it was shown at, and comes down to its own
    CHECK_NEAR(paletteWidthM(&st), ownW * 4.0f, 1e-5f);
    flyOut(&st, head, MS(1100));
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK_NEAR(distFromOrigin(st.currentPose), PALETTE_PIN_DIST_M, 1e-3f);
    CHECK_NEAR(paletteWidthM(&st), ownW, 1e-6f);
    CHECK_NEAR(paletteGazeAngleDeg(st.pinnedPose, head), PALETTE_PIN_DROP_DEG, 0.05f);
    // Once only: the next frame leaves it be
    paletteFollowFarPin(&st, head, 0, MS(1500));
    CHECK(st.animMode == PALETTE_ANIM_NONE);

    // Flat with a near screen (0.5 m): in front of that, smaller still
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteFollowFarPin(&st, head, 0, MS(900));
    paletteOpenFromBar(&st, head, 0, MS(1000));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 0.5f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    flyOut(&st, head, MS(1100));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), screenHeadUiDistM(PALETTE_PIN_DIST_M, 0.5f), 1e-4f);
    CHECK(distFromOrigin(st.pinnedPose) < 0.5f);
    CHECK(paletteWidthM(&st) < ownW);

    // Flat with the screen at 3 m: 2 m is in front of it, so it stays ...
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 3.0f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    CHECK(st.animMode == PALETTE_ANIM_NONE && st.pinFar);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    paletteFollowFarPin(&st, head, 0, MS(1200));
    CHECK(st.animMode == PALETTE_ANIM_NONE && st.pinFar);
    // ... until the screen is brought in to 1.5 m, past it: then it comes in
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1300));
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED && st.pinFar == 0);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    // No flat screen distance known (head locked, a room, or not yet settled
    // the frame it went flat): it stays, and comes in once one is known
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 0.0f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    CHECK(st.animMode == PALETTE_ANIM_NONE && st.pinFar);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1116));
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED && st.pinFar == 0);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);

    // Closed, or in the middle of a drag, when it goes flat: left as it is
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    paletteClose(&st, MS(1050));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    CHECK(st.open == 0 && st.animMode == PALETTE_ANIM_NONE);
    // (opened again flat it is not reused, testPaletteFarPin: half a metre)
    paletteOpenFromMenu(&st, head, head, 0, 0, MS(1200));
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    paletteOpenFromBar(&st, head, 0, MS(1000));
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    paletteStartDrag(&st, identityPose(0.0f, -0.3f, -0.4f), headPos, 1, MS(1050));
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 1.5f;
    paletteFollowFarPin(&st, head, 0, MS(1100));
    CHECK(st.dragging && st.animMode == PALETTE_ANIM_NONE);
    // (the drag keeps it in front of the screen, and let go far it is still
    // a far pin, which the next frame brings in if it is past)
    paletteEndDrag(&st);

    // Through the glue, as the input frame calls it
    paletteInit(&st);
    PaletteSuppressLatch latch;
    paletteSuppressLatchReset(&latch);
    PalettePreGlueIn in;
    PalettePreGlueOut out;
    memset(&in, 0, sizeof(in));
    in.headPose = head;
    in.colorScaleSupported = 1;
    in.dt = 0.016f;
    in.pressOff = 0.35f;
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    in.nowNs = MS(1000);
    in.barOpenRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open && st.pinFar);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    in.barOpenRequested = 0;
    st.farPinDistM = 0.0f;
    st.screenViewDistM = 1.5f;
    in.nowNs = MS(1100);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.pinFar == 0);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
}

// A right-hand press by ray at the palette's (px, py), rows as `mask` packs them, on a freshly
// opened palette: the controller's trigger, or with `hands` a tracked hand's pinch. pin is left
// as it was for the frames after
static PalettePostGlueOut pressPaletteAt(PaletteState* st, PalettePostGlueIn* pin, int mask,
                                        int hands, float px, float py) {
    paletteInit(st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    paletteOpenFromBar(st, head, hands, MS(1000));
    st->pinnedPose = panel;
    st->currentPose = panel;
    st->poseValid = 1;

    PaletteRenderPose rp;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;

    float u = px / (float)PALETTE_TEX_W;
    float v = py / (float)PALETTE_TEX_H;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 dir = { (u - 0.5f) * PALETTE_W_M, (0.5f - v) * PALETTE_H_M, -0.50f };

    memset(pin, 0, sizeof(*pin));
    pin->headPose = head;
    pin->handTracking = hands;
    pin->activeRowMask = mask;
    pin->dt = 0.016f;
    pin->nowNs = MS(1200);
    pin->pressOn = 0.65f;
    pin->pressOff = 0.35f;
    pin->canPoint[1] = 1;
    pin->aimValid[1] = 1;
    pin->aimPoses[1] = aimToward(eye, dir);
    pin->triggerDown[1] = 1;
    pin->triggerEdge[1] = 1;
    pin->dragHand = -1;
    pin->sliderHand = -1;
    pin->renderPose = rp;

    PalettePostGlueOut pout;
    paletteGluePostStep(st, pin, &pout);
    return pout;
}

// A right-controller trigger press by ray at localX along palette row `row`, rows as `mask`
// packs them, on a freshly opened palette; pin is left as it was for the frames after
static PalettePostGlueOut pressPaletteRowAt(PaletteState* st, PalettePostGlueIn* pin, int mask,
                                           int row, float localX) {
    return pressPaletteAt(st, pin, mask, 0, PALETTE_ROW_X + localX,
                          PALETTE_ROW_Y0 + (row + 0.5f) * PALETTE_ROW_H);
}

// The 「手模式 ›」 link on the first page of 舒适 round the viewer (and of 屏幕 on a flat
// screen): PaletteController.SCREEN_MORE_BTN_X0..X1 = 804..984 across, SUB_MORE_FOOTER_Y0..Y1 =
// 714..764 down, its upper part over row 3 (600..744) and its lower part under the rows. The
// page's rows as PaletteController.nativeRowMask packs them, 0x077: rows 0..2 sliders on full
// tracks, row 3 (更多 ›) nothing to adjust. Native hands the press to Java as a click at the
// point pressed, as with any other button, where Java's hit test finds the link: never a drag
// of row 3's slider, which it has none of, nor a step of its value.
static void testHandModeLinkPressIsAClickWherePressed(void) {
    PaletteState st;
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    const int comfortPage0 = 0x077;
    const float linkX[3] = { 810.0f, 894.0f, 978.0f };
    const float linkY[3] = { 720.0f, 740.0f, 758.0f };
    for (int i = 0; i < 3; i++) {
        for (int j = 0; j < 3; j++) {
            // The trigger: held on the link, nothing yet; let go there, a click where it went down
            pout = pressPaletteAt(&st, &pin, comfortPage0, 0, linkX[i], linkY[j]);
            CHECK(pout.claimed == 1);
            CHECK(pout.clickState == 0);
            CHECK(pout.nextSliderDragging == 0);
            CHECK(pout.rowStep == 0);
            CHECK(st.pressLockActive == 1);
            CHECK(st.pressLockZone == (linkY[j] < PALETTE_ROW_Y0 + 4 * PALETTE_ROW_H
                                       ? PALETTE_HIT_ROW : PALETTE_HIT_OTHER));
            pin.triggerDown[1] = 0;
            pin.triggerEdge[1] = 0;
            pin.nowNs = MS(1220);
            paletteGluePostStep(&st, &pin, &pout);
            CHECK(pout.clickState == 1);
            CHECK(pout.nextSliderDragging == 0);
            CHECK_NEAR(pout.clickPx, linkX[i], 1.0f);
            CHECK_NEAR(pout.clickPy, linkY[j], 1.0f);

            // A tracked hand's pinch: a click at once, where it pinched, and no step of row 3
            pout = pressPaletteAt(&st, &pin, comfortPage0, 1, linkX[i], linkY[j]);
            CHECK(pout.claimed == 1);
            CHECK(pout.clickState == 1);
            CHECK(pout.nextSliderDragging == 0);
            CHECK(pout.rowStep == 0);
            CHECK_NEAR(pout.clickPx, linkX[i], 1.0f);
            CHECK_NEAR(pout.clickPy, linkY[j], 1.0f);
        }
    }
    // Were row 3 a slider the left of the link over it would take hold as its track instead,
    // which is why the page's mask must keep row 3's bits clear (ImmersiveComfortTest)
    pout = pressPaletteAt(&st, &pin, comfortPage0 | 0x088, 0, linkX[0], linkY[0]);
    CHECK(pout.nextSliderDragging == 1);
}

static void testFloatSliderShortTrackAndPressLandsGlide(void) {
    PaletteState st;
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;

    // Screen tab, 0x27F: rows 0..2 are sliders, row 1 (距离) the 巨幕 chip and a short track
    // [600..816]. Down in the gap before it is no drag: a press like any other, a click on
    // release (Java's hit test finds nothing there)
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 550.0f);
    CHECK(pout.claimed == 1);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(st.pressLockActive == 1);
    CHECK(st.pressLockZone == PALETTE_HIT_ROW && st.pressLockIndex == 1);
    // Held on across onto the track it still is not one
    float uTrack = (PALETTE_ROW_X + 700.0f) / (float)PALETTE_TEX_W;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 dirTrack = { (uTrack - 0.5f) * PALETTE_W_M, 0.0f, -0.50f };
    pin.aimPoses[1] = aimToward(eye, dirTrack);
    pin.triggerEdge[1] = 0;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    pin.nowNs = MS(1220);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    // ... and on the chip it is a click, on release
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 300.0f);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.nowNs = MS(1220);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 0);
    // On the short track, or within the thumb's 12 px of its ends, it drags at once
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 700.0f);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 592.0f);
    CHECK(pout.clickState == 1);
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 824.0f);
    CHECK(pout.clickState == 1);
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 1, 580.0f);
    CHECK(pout.clickState == 0);
    // Row 0 is a full track [520..816]: 550 is on it
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 0, 550.0f);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);
    // Without the short-track bit row 1 is a full one again
    pout = pressPaletteRowAt(&st, &pin, 0x07F, 1, 550.0f);
    CHECK(pout.clickState == 1);
    // 3D tab, 0x44F: row 2 (漂浮感: the 自动 chip and a short track) the same
    pout = pressPaletteRowAt(&st, &pin, 0x44F, 2, 550.0f);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    pout = pressPaletteRowAt(&st, &pin, 0x44F, 2, 700.0f);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);

    // What counts as an edit for a glide to land first: a press or a step, not a held drag
    PalettePostGlueOut o;
    memset(&o, 0, sizeof(o));
    CHECK(paletteGlueOutIsEdit(NULL) == 0);
    CHECK(paletteGlueOutIsEdit(&o) == 0);
    o.clickState = 2;
    CHECK(paletteGlueOutIsEdit(&o) == 0);
    o.clickState = 1;
    CHECK(paletteGlueOutIsEdit(&o) == 1);
    o.clickState = 0;
    o.rowStep = -1;
    CHECK(paletteGlueOutIsEdit(&o) == 1);

    // The glue's path: a stick adjust gliding to rest, then a press on the palette (a poke here,
    // so the screen's own input sees no trigger) lands it where it was and saves it on the
    // press's own frame, the adjust's size and not the one from before it
    ScreenInputState ss;
    ScreenInputResult sr;
    ScreenInputFrame sf;
    screenInputInit(&ss);
    memset(&sf, 0, sizeof(sf));
    sf.nowNs = MS(5000);
    sf.dt = 1.0f / 90.0f;
    sf.target = SCREEN_TARGET_SCREEN;
    sf.triggerAdjustEnabled = 1;
    sf.aimDir.z = -1.0f;
    sf.headRight.x = 1.0f;
    sf.headForward.z = -1.0f;
    sf.curFovDeg = 50.0f;
    sf.curDistM = 3.0f;
    sf.triggerDown = 1;
    screenInputStep(&ss, &sf, &sr);
    for (int i = 0; i < 30; i++) {
        sf.nowNs += MS(11);
        sf.rStickX = 1.0f;
        screenInputStep(&ss, &sf, &sr);
    }
    sf.triggerDown = 0;
    sf.rStickX = 0.0f;
    sf.nowNs += MS(11);
    screenInputStep(&ss, &sf, &sr);
    CHECK(sr.adjustGliding == 1);
    float fovGlide = sr.fovDeg;
    pout = pressPaletteRowAt(&st, &pin, 0x27F, 2, 700.0f);
    CHECK(pout.clickState == 1);
    CHECK(paletteGlueOutIsEdit(&pout) == 1);
    CHECK(screenInputRequestGlideCommit(&ss) == 1);
    sf.paletteOpen = 1;
    sf.target = SCREEN_TARGET_PALETTE_ROW;
    sf.nowNs += MS(11);
    screenInputStep(&ss, &sf, &sr);
    CHECK(sr.adjustSaved == 1);
    CHECK(sr.adjustGliding == 0);
    CHECK_NEAR(sr.fovDeg, fovGlide, 1e-5f);
    CHECK(sr.fovDeg > 52.0f);
    // A drag held on after it is no new edit, and there is nothing left to land
    pin.triggerEdge[1] = 0;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    pin.nowNs = MS(1220);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 2);
    CHECK(paletteGlueOutIsEdit(&pout) == 0);
    CHECK(screenInputRequestGlideCommit(&ss) == 0);
}

// Round the viewer the first trigger press brings the palette up in front,
// with the dock: it opens it, flies one on the hand or pinned away to the
// eyes, and never shuts one already there, where opening from the bar would
static void testPaletteSummon(void) {
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    PaletteState st;

    CHECK(paletteSummon(NULL, head, 0, MS(1000)) == 0);

    // Shut: up in front, as from the bar
    paletteInit(&st);
    CHECK(paletteSummon(&st, head, 0, MS(1000)) == 1);
    CHECK(st.open && st.pinned);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    // Again where it is: left as it is
    XrPosef was = st.pinnedPose;
    CHECK(paletteSummon(&st, head, 0, MS(1200)) == 0);
    CHECK(st.open && st.pinned);
    CHECK_NEAR(st.pinnedPose.position.z, was.position.z, 1e-6f);
    // ... where the bar's own press shuts it
    paletteOpenFromBar(&st, head, 0, MS(1300));
    CHECK(st.open == 0);

    // Pinned away from the eyes: flown back in front
    paletteInit(&st);
    paletteSummon(&st, head, 0, MS(1000));
    XrPosef turned = head;
    turned.orientation.y = sinf((float)M_PI / 4.0f);
    turned.orientation.w = cosf((float)M_PI / 4.0f);
    CHECK(paletteSummon(&st, turned, 0, MS(2000)) == 1);
    CHECK(st.open && st.pinned && st.animMode == PALETTE_ANIM_TO_PINNED);
    // Turned 90 degrees left: in front is now -X
    CHECK(st.pinnedPose.position.x < -0.3f);
    // Again while on its way: nothing more
    CHECK(paletteSummon(&st, turned, 0, MS(2050)) == 0);
    CHECK(st.open && st.pinned);

    // On the hand: off it to in front
    paletteInit(&st);
    st.open = 1;
    st.pinned = 0;
    st.poseValid = 1;
    st.currentPose = identityPose(0.0f, -0.2f, -0.35f);
    CHECK(paletteSummon(&st, head, 0, MS(3000)) == 1);
    CHECK(st.open && st.pinned);

    // A far pin round the viewer (4 times its size 2 m out): a second press
    // finds it where it is, the size already grown
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    CHECK(paletteSummon(&st, head, 0, MS(4000)) == 1);
    CHECK(st.pinFar);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), IMMERSIVE_PALETTE_PIN_DIST_M, 1e-4f);
    float w = paletteWidthM(&st);
    CHECK(paletteSummon(&st, head, 0, MS(4200)) == 0);
    CHECK(st.open && st.pinFar);
    CHECK_NEAR(paletteWidthM(&st), w, 1e-6f);

    // The fingers: at half a metre, then left there too
    paletteInit(&st);
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    st.screenViewDistM = IMMERSIVE_PANEL_DIST_M;
    CHECK(paletteSummon(&st, head, 1, MS(5000)) == 1);
    CHECK_NEAR(distFromOrigin(st.pinnedPose), PALETTE_PIN_DIST_M, 1e-4f);
    CHECK(paletteSummon(&st, head, 1, MS(5200)) == 0);
    CHECK(st.open);

    // Through the pre glue: once, with a tick, and the request is all it takes
    paletteInit(&st);
    PaletteSuppressLatch latch;
    memset(&latch, 0, sizeof(latch));
    PalettePreGlueIn in;
    PalettePreGlueOut out;
    memset(&in, 0, sizeof(in));
    in.headPose = head;
    in.dt = 0.016f;
    in.nowNs = MS(6000);
    in.pressOff = 0.35f;
    in.summonRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open && st.pinned);
    CHECK(out.hapticKind == PALETTE_HAPTIC_TICK);
    in.nowNs = MS(6100);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open);
    CHECK(out.hapticKind != PALETTE_HAPTIC_TICK);
}

// The dock: the bar's controls in a strip over the palette's top edge, in the
// same plane and the same texels' size, there only while Java has drawn it
static void testDockGeometryAndHit(void) {
    PaletteState st;
    paletteInit(&st);
    CHECK(st.dockShown == 0 && st.dockScrub == 0);
    CHECK(paletteFaceVMin(&st) == 0.0f);
    CHECK(paletteFaceVMin(NULL) == 0.0f);
    paletteSetDock(&st, 0, 1);
    CHECK(st.dockShown == 0 && st.dockScrub == 0);
    paletteSetDock(&st, 1, 0);
    CHECK(st.dockShown == 1 && st.dockScrub == 0);
    paletteSetDock(&st, 1, 1);
    CHECK(st.dockScrub == 1);
    CHECK_NEAR(paletteFaceVMin(&st), -(float)DOCK_TEX_H / (float)PALETTE_TEX_H, 1e-7f);
    CHECK_NEAR(paletteDockHeightM(&st) / paletteHeightM(&st),
               (float)DOCK_TEX_H / (float)PALETTE_TEX_H, 1e-6f);
    paletteSetDock(NULL, 1, 1);
    // Its texels are the palette's: as wide, so a dock texel is a palette one
    CHECK(DOCK_TEX_W == PALETTE_TEX_W);
    // Its parts inside it
    CHECK(DOCK_TRACK_BAND_Y0 < DOCK_TRACK_Y && DOCK_TRACK_Y < DOCK_TRACK_BAND_Y1);
    CHECK(DOCK_TRACK_BAND_Y1 <= DOCK_TEX_H && DOCK_BTN_Y1 <= DOCK_TRACK_BAND_Y0);
    CHECK(DOCK_FWD_X + DOCK_BTN_W <= DOCK_TEX_W && DOCK_ERR_BACK_X1 <= DOCK_TEX_W);

    // Above the top edge: the dock while it is up, the drag bar's edge else
    int zone = -1;
    int idx = -2;
    paletteSetDock(&st, 0, 0);
    paletteClassifyPoint(&st, 500.0f, -100.0f, &zone, &idx);
    CHECK(zone == PALETTE_HIT_DRAGBAR && idx == -1);
    paletteSetDock(&st, 1, 1);
    paletteClassifyPoint(&st, 500.0f, -100.0f, &zone, &idx);
    CHECK(zone == PALETTE_HIT_DOCK && idx == -1);
    // The face itself as ever
    paletteClassifyPoint(&st, 500.0f, (float)PALETTE_ROW_Y0 + 10.0f, &zone, &idx);
    CHECK(zone == PALETTE_HIT_ROW && idx == 0);

    // A press held there lets go on the dock, or just past its edge
    CHECK(paletteInsideReleaseLock(PALETTE_HIT_DOCK, -1, 500.0f, -100.0f) == 1);
    CHECK(paletteInsideReleaseLock(PALETTE_HIT_DOCK, -1, 500.0f, 10.0f) == 1);
    CHECK(paletteInsideReleaseLock(PALETTE_HIT_DOCK, -1, 500.0f, 100.0f) == 0);
    CHECK(paletteInsideReleaseLock(PALETTE_HIT_DOCK, -1, 500.0f, -(float)DOCK_TEX_H - 60.0f) == 0);

    // Where a press takes hold to scrub: the track's band, while it seeks
    float trackPy = (float)DOCK_TRACK_Y - (float)DOCK_TEX_H;
    CHECK(paletteDockTrackPressAt(&st, 500.0f, trackPy) == 1);
    CHECK(paletteDockTrackPressAt(&st, (float)DOCK_TRACK_X0 - 20.0f, trackPy) == 1);
    CHECK(paletteDockTrackPressAt(&st, (float)DOCK_TRACK_X0 - 30.0f, trackPy) == 0);
    CHECK(paletteDockTrackPressAt(&st, (float)DOCK_TRACK_X1 + 20.0f, trackPy) == 1);
    float btnPy = (float)(DOCK_BTN_Y0 + DOCK_BTN_Y1) * 0.5f - (float)DOCK_TEX_H;
    CHECK(paletteDockTrackPressAt(&st, 500.0f, btnPy) == 0);
    paletteSetDock(&st, 1, 0);
    CHECK(paletteDockTrackPressAt(&st, 500.0f, trackPy) == 0);
    paletteSetDock(&st, 0, 1);
    CHECK(paletteDockTrackPressAt(&st, 500.0f, trackPy) == 0);
    CHECK(paletteDockTrackPressAt(NULL, 500.0f, trackPy) == 0);

    // Pointed at: over the top edge is the dock only while it is up, and no
    // further than its own height
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    paletteInit(&st);
    paletteOpenFromBar(&st, head, 0, MS(1000));
    PaletteHit hit;
    float vDock = -0.5f * (float)DOCK_TEX_H / (float)PALETTE_TEX_H;
    XrPosef onDock = aimAtPalette(st.pinnedPose, &st, 0.5f, vDock);
    paletteRayHit(&st, st.pinnedPose, onDock, 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);
    paletteSetDock(&st, 1, 1);
    paletteRayHit(&st, st.pinnedPose, onDock, 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_DOCK);
    CHECK_NEAR(hit.v, vDock, 2e-3f);
    CHECK_NEAR(hit.py, vDock * (float)PALETTE_TEX_H, 2.0f);
    XrPosef past = aimAtPalette(st.pinnedPose, &st, 0.5f, paletteFaceVMin(&st) - 0.03f);
    paletteRayHit(&st, st.pinnedPose, past, 0, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);
    XrPosef face = aimAtPalette(st.pinnedPose, &st, 0.5f, 0.5f);
    paletteRayHit(&st, st.pinnedPose, face, 0, &hit);
    CHECK(hit.zone != PALETTE_HIT_NONE && hit.zone != PALETTE_HIT_DOCK);

    // Drawn only with the palette, and once it has art and a swapchain
    CHECK(paletteShowDock(1, 1, 1) == 1);
    CHECK(paletteShowDock(0, 1, 1) == 0);
    CHECK(paletteShowDock(1, 0, 1) == 0);
    CHECK(paletteShowDock(1, 1, 0) == 0);
}

// A press on the dock at texel (px, dock y) through the post glue, the dock up
static PalettePostGlueOut pressDockAt(PaletteState* st, PalettePostGlueIn* pin, float px,
                                      float dockY, int handTracking, int scrub) {
    paletteInit(st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    paletteOpenFromBar(st, head, handTracking, MS(1000));
    st->pinnedPose = panel;
    st->currentPose = panel;
    st->poseValid = 1;
    paletteSetDock(st, 1, scrub);

    PaletteRenderPose rp;
    memset(&rp, 0, sizeof(rp));
    rp.visible = 1;
    rp.inputAllowed = 1;
    rp.pose = panel;
    rp.alpha = 1.0f;

    float u = px / (float)PALETTE_TEX_W;
    float v = (dockY - (float)DOCK_TEX_H) / (float)PALETTE_TEX_H;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 dir = { (u - 0.5f) * paletteWidthM(st), (0.5f - v) * paletteHeightM(st), -0.50f };

    memset(pin, 0, sizeof(*pin));
    pin->headPose = head;
    pin->handTracking = handTracking;
    pin->activeRowMask = 0x0F;
    pin->dt = 0.016f;
    pin->nowNs = MS(1200);
    pin->pressOn = 0.65f;
    pin->pressOff = 0.35f;
    pin->canPoint[1] = 1;
    pin->aimValid[1] = 1;
    pin->aimPoses[1] = aimToward(eye, dir);
    pin->triggerDown[1] = 1;
    pin->triggerEdge[1] = 1;
    pin->dragHand = -1;
    pin->sliderHand = -1;
    pin->renderPose = rp;

    PalettePostGlueOut pout;
    paletteGluePostStep(st, pin, &pout);
    return pout;
}

// Pressed with a controller the dock's track takes hold like a slider, the
// press where the scrub starts, and the drag stays the track's wherever the
// ray goes until the trigger lets go; a button is a click on release, and a
// tracked hand's pinch a tap
static void testDockPressScrubAndTap(void) {
    PaletteState st;
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;

    pout = pressDockAt(&st, &pin, 500.0f, (float)DOCK_TRACK_Y, 0, 1);
    CHECK(pout.claimed == 1);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);
    CHECK(st.sliderOnDock == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_DOCK);
    CHECK_NEAR(pout.clickPx, 500.0f, 3.0f);
    CHECK_NEAR(pout.clickPy, (float)DOCK_TRACK_Y - (float)DOCK_TEX_H, 3.0f);
    // Seeking is no edit of a setting
    CHECK(pout.valueEditHint == 0);

    // Held, and the ray goes down over the rows: still the track, at the dock's bottom
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 low = { 0.05f, -0.05f, -0.50f };
    pin.aimPoses[1] = aimToward(eye, low);
    pin.triggerEdge[1] = 0;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    for (int i = 0; i < 20; i++) {
        pin.nowNs = MS(1216 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
        pin.sliderDragging = pout.nextSliderDragging;
        pin.sliderHand = pout.nextSliderHand;
    }
    CHECK(pout.clickState == 2);
    CHECK(pout.hit.zone == PALETTE_HIT_DOCK);
    CHECK(pout.hit.index == -1);
    CHECK(pout.hit.rowAdjustable == 0);
    CHECK(pout.hit.py >= -(float)DOCK_TEX_H && pout.hit.py <= -1.0f);
    CHECK_NEAR(pout.hit.py, -1.0f, 1e-4f);
    CHECK(pout.valueEditHint == 0);
    // ... and far up over the top
    Vec3 high = { -0.05f, 0.4f, -0.50f };
    pin.aimPoses[1] = aimToward(eye, high);
    for (int i = 0; i < 20; i++) {
        pin.nowNs = MS(1600 + i * 16);
        paletteGluePostStep(&st, &pin, &pout);
        pin.sliderDragging = pout.nextSliderDragging;
        pin.sliderHand = pout.nextSliderHand;
    }
    CHECK(pout.clickState == 2);
    CHECK_NEAR(pout.hit.py, -(float)DOCK_TEX_H, 1e-4f);
    // Let go: the drag ends, the track no longer held
    pin.triggerDown[1] = 0;
    pin.nowNs = MS(2000);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(st.sliderOnDock == 0);

    // A row slider held after it is a row's again, not clamped to the dock
    pout = pressPaletteRowAt(&st, &pin, 0x1F, 0, 600.0f);
    CHECK(pout.nextSliderDragging == 1);
    CHECK(st.sliderOnDock == 0);
    CHECK(pout.hit.zone == PALETTE_HIT_ROW);

    // The track with nothing to seek (an error, a live source): a plain press
    pout = pressDockAt(&st, &pin, 500.0f, (float)DOCK_TRACK_Y, 0, 0);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(st.pressLockActive == 1 && st.pressLockZone == PALETTE_HIT_DOCK);

    // A button: held, then a click where it was pressed, on release
    float btnY = (float)(DOCK_BTN_Y0 + DOCK_BTN_Y1) * 0.5f;
    float playX = (float)DOCK_PLAY_X + (float)DOCK_BTN_W * 0.5f;
    pout = pressDockAt(&st, &pin, playX, btnY, 0, 1);
    CHECK(pout.clickState == 0);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(st.pressLockActive == 1 && st.pressLockZone == PALETTE_HIT_DOCK);
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.nowNs = MS(1220);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK_NEAR(pout.clickPx, playX, 3.0f);
    CHECK_NEAR(pout.clickPy, btnY - (float)DOCK_TEX_H, 3.0f);
    CHECK(pout.clickPy < 0.0f);

    // A tracked hand's pinch on the track: a tap to seek there, no drag
    pout = pressDockAt(&st, &pin, 400.0f, (float)DOCK_TRACK_Y, 1, 1);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(st.sliderOnDock == 0);
    CHECK(pout.clickPy < 0.0f);
}

// Samples the hand-mounted palette+dock card rectangles against the swept bounding
// volumes of BOTH the hand (all standard poses + handSteerIndex extremes + pairwise
// transition intermediates + handPoseFilterStep trajectories, and hold-pose non-pinching
// body) and the bundled controller model (models/controller.room), for BOTH handedness
// mirrors, asserting zero intersection and >= PALETTE_HAND_CLEARANCE_M (1.5 cm).
// Data-driven: reads whatever mesh handMeshBuild() produces and whatever controller.room
// is on disk. Also verifies chest-height ergonomics, near-ray/poke reachability, and
// unchanged pinned/far-pin poses.
static void testPaletteClearedOfHandAndControllerSweptVolumes(void) {
    FILE* f = fopen("../../main/assets/models/controller.room", "rb");
    CHECK(f != NULL);
    if (f == NULL) {
        return;
    }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    CHECK(sz > 0);
    if (sz <= 0) {
        fclose(f);
        return;
    }
    unsigned char* raw = (unsigned char*)malloc((size_t)sz);
    CHECK(raw != NULL);
    if (raw == NULL) {
        fclose(f);
        return;
    }
    long nread = (long)fread(raw, 1, (size_t)sz, f);
    fclose(f);
    CHECK(nread == sz);
    if (nread != sz) {
        free(raw);
        return;
    }

    RoomMeshInfo info;
    int parsed = roomMeshParse(raw, (size_t)sz, &info);
    CHECK(parsed == 1);
    if (parsed != 1) {
        free(raw);
        return;
    }
    const float* ctrlVerts = (const float*)(raw + info.vertexOffset);

    // Load BOTH the Blender hand.mesh asset and the procedural fallback mesh
    float* handVerts[2] = { NULL, NULL };
    int handNv[2] = { 0, 0 };
    uint16_t* tmpIdx = (uint16_t*)malloc(sizeof(uint16_t) * HAND_MESH_INDICES_MAX);
    handVerts[0] = (float*)malloc(sizeof(float) * HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS);
    handVerts[1] = (float*)malloc(sizeof(float) * HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS);
    CHECK(tmpIdx != NULL && handVerts[0] != NULL && handVerts[1] != NULL);
    int tmpNi = 0;
    if (tmpIdx != NULL && handVerts[0] != NULL && handVerts[1] != NULL) {
        CHECK(handBoundsLoadAsset("../../main/assets/models/hand.mesh",
                                  handVerts[0], HAND_MESH_VERTS_MAX,
                                  tmpIdx, HAND_MESH_INDICES_MAX,
                                  &handNv[0], &tmpNi) == 1);
        CHECK(handMeshBuild(handVerts[1], HAND_MESH_VERTS_MAX,
                            tmpIdx, HAND_MESH_INDICES_MAX,
                            &handNv[1], &tmpNi) == 1);
    }
    free(tmpIdx);

    XrPosef idGrip = identityPose(0.0f, 0.0f, 0.0f);
    for (int onRightHand = 0; onRightHand <= 1; onRightHand++) {
        int leftHand = onRightHand ? 0 : 1;
        XrPosef palPose = paletteComputeHandBasePose(idGrip, onRightHand, 0);

        // 1. Controller mode: palette + dock clears controller.room swept AABB and
        //    every mesh vertex (incl. tracking ring) by >= 1.5 cm
        HandBounds ctrlBounds;
        CHECK(handControllerBounds(ctrlVerts, (int)info.vertexCount,
                                   ROOM_MESH_VERTEX_FLOATS, leftHand, &ctrlBounds) == 1);
        float dCtrlAabb = paletteCardDistanceToAabb(palPose, PALETTE_W_M, PALETTE_H_M, 1,
                                                    ctrlBounds.lo, ctrlBounds.hi, 48);
        CHECK(dCtrlAabb > 0.0f);
        CHECK(dCtrlAabb >= PALETTE_HAND_CLEARANCE_M);

        float minCtrlVert = handControllerMinCardDist(ctrlVerts, (int)info.vertexCount,
                                                      ROOM_MESH_VERTEX_FLOATS, leftHand,
                                                      palPose, PALETTE_W_M, PALETTE_H_M, 1);
        CHECK(minCtrlVert >= PALETTE_HAND_CLEARANCE_M);

        // 2-4. Hand mode: check BOTH Blender hand.mesh (m=0) and built-in fallback (m=1)
        for (int m = 0; m < 2; m++) {
            if (handVerts[m] == NULL || handNv[m] <= 0) {
                continue;
            }
            // 2. Palette + dock clears swept AABB of all standard poses (incl.
            //    handSteerIndex extremes) AND exact 3D vertex clearance across ALL pairwise
            //    intermediate transitions + handPoseFilterStep trajectories + steer extremes
            //    by >= 1.5 cm
            HandBounds handStdBounds;
            CHECK(handSweptBoundsMesh(handVerts[m], handNv[m], leftHand,
                                      HAND_SWEPT_STANDARD, &handStdBounds) == 1);
            float dHandStd = paletteCardDistanceToAabb(palPose, PALETTE_W_M, PALETTE_H_M, 1,
                                                       handStdBounds.lo, handStdBounds.hi, 48);
            CHECK(dHandStd > 0.0f);
            CHECK(dHandStd >= PALETTE_HAND_CLEARANCE_M);

            float minTransVert = handSweptMinCardDistMesh(handVerts[m], handNv[m], leftHand,
                                                          1, 1, palPose,
                                                          PALETTE_W_M, PALETTE_H_M, 1);
            CHECK(minTransVert > 0.0f);
            CHECK(minTransVert >= PALETTE_HAND_CLEARANCE_M);

            // 3. Hold pose non-pinching body (palm/wrist/ring/little) also clears by >= 1.5 cm
            HandBounds holdBodyBounds;
            CHECK(handSweptBoundsMesh(handVerts[m], handNv[m], leftHand,
                                      HAND_SWEPT_HOLD_BODY, &holdBodyBounds) == 1);
            float dHoldBody = paletteCardDistanceToAabb(palPose, PALETTE_W_M, PALETTE_H_M, 1,
                                                        holdBodyBounds.lo, holdBodyBounds.hi, 48);
            CHECK(dHoldBody > 0.0f);
            CHECK(dHoldBody >= PALETTE_HAND_CLEARANCE_M);

            // 4. Dock strip alone clears the FULL hold pose (incl. pinching thumb/index/middle)
            //    by >= 1.5 cm (in addition to clearing HAND_SWEPT_STANDARD above)
            HandBounds handHoldBounds;
            CHECK(handSweptBoundsMesh(handVerts[m], handNv[m], leftHand,
                                      HAND_SWEPT_HOLD, &handHoldBounds) == 1);
            float dockH = PALETTE_H_M * ((float)DOCK_TEX_H / (float)PALETTE_TEX_H);
            Vec3 palU = quatRotate(palPose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
            XrPosef dockPose = palPose;
            dockPose.position.x += palU.x * 0.5f * (PALETTE_H_M + dockH);
            dockPose.position.y += palU.y * 0.5f * (PALETTE_H_M + dockH);
            dockPose.position.z += palU.z * 0.5f * (PALETTE_H_M + dockH);
            float dDockHold = paletteCardDistanceToAabb(dockPose, PALETTE_W_M, dockH, 0,
                                                        handHoldBounds.lo, handHoldBounds.hi, 32);
            CHECK(dDockHold >= PALETTE_HAND_CLEARANCE_M);
        }
    }
    free(handVerts[0]);
    free(handVerts[1]);
    free(raw);

    // 5. Ergonomics at natural chest height: faces eyes (< raise enter 35 deg), comfortable
    //    distance (~0.45-0.55 m), and right hand is well within near-ray enter threshold (< 30 cm).
    Vec3 head = { 0.0f, 1.55f, 0.0f };
    XrPosef leftHeld = identityPose(-0.17f, 1.24f, -0.38f);
    leftHeld.orientation = axisAngleQuat((Vec3){ 1.0f, 0.0f, 0.0f }, 10.0f * (float)M_PI / 180.0f);
    XrPosef heldPal = paletteComputeHandBasePose(leftHeld, 0, 0);
    Vec3 palC = { heldPal.position.x, heldPal.position.y, heldPal.position.z };
    Vec3 toEye = vecSub(palC, head);
    float eyeDist = sqrtf(vecDot(toEye, toEye));
    CHECK(eyeDist >= 0.40f && eyeDist <= 0.58f);
    CHECK(paletteNormalAngleDeg(heldPal, head) < PALETTE_RAISE_NORM_ENTER_DEG);
    Vec3 rightAimOrigin = { 0.17f, 1.24f, -0.36f };
    Vec3 toRight = vecSub(palC, rightAimOrigin);
    float rightDist = sqrtf(vecDot(toRight, toRight));
    CHECK(rightDist < PALETTE_NEAR_ENTER_DIST_M);

    // 6. Pinned (0.5 m) and far-pin (2.0 m immersive) placements remain unchanged
    PaletteState st;
    paletteInit(&st);
    XrPosef headPose = identityPose(0.0f, 1.55f, 0.0f);
    paletteOpenFromBar(&st, headPose, 0, MS(1000));
    CHECK(st.pinned == 1);
    Vec3 pinOff = vecSub((Vec3){ st.pinnedPose.position.x, st.pinnedPose.position.y,
                                 st.pinnedPose.position.z }, head);
    float pinDist = sqrtf(vecDot(pinOff, pinOff));
    CHECK_NEAR(pinDist, PALETTE_PIN_DIST_M, 1e-3f);
    paletteClose(&st, MS(1500));
    st.farPinDistM = IMMERSIVE_PALETTE_PIN_DIST_M;
    paletteOpenFromBar(&st, headPose, 0, MS(2000));
    Vec3 farOff = vecSub((Vec3){ st.pinnedPose.position.x, st.pinnedPose.position.y,
                                 st.pinnedPose.position.z }, head);
    float farDist = sqrtf(vecDot(farOff, farOff));
    CHECK_NEAR(farDist, IMMERSIVE_PALETTE_PIN_DIST_M, 1e-3f);
}

static void testPaletteHoldPosePredicateAndDockPoke(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef grip = identityPose(-0.15f, -0.25f, -0.45f);
    PaletteRenderPose rp;

    // Closed -> neither hand holds
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(100), 1, &rp);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 0);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 1) == 0);

    // Hand-mounted open on left hand -> left holds, right does not
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(1000));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 1);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 1) == 0);

    // Right-handed mirror -> right holds, left does not
    paletteSetHand(&st, 1);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 0);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 1) == 1);
    paletteSetHand(&st, 0);

    // Pinned -> neither hand holds
    paletteTogglePin(&st, (Vec3){ 0, 0, 0 }, 0, MS(1300));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1400), 1, &rp);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 0);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 1) == 0);

    // Optical hand tracking mode -> never controller-driven hold pose
    paletteTogglePin(&st, (Vec3){ 0, 0, 0 }, 0, MS(1500));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1800), 1, &rp);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 1);
    st.handTrackingMode = 1;
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 0);
    st.handTrackingMode = 0;

    // Closing (fading out) -> immediately releases hold pose
    paletteClose(&st, MS(1900));
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1950), 1, &rp);
    CHECK(paletteShouldHoldHandPose(&st, &rp, 0) == 0);

    // Direct poke on the dock strip when dockShown == 1 (works in flat & immersive local playback)
    paletteInit(&st);
    paletteSetDebugHandPoke(&st, 1);
    paletteSetDock(&st, 1, 1);
    XrPosef pal = identityPose(0.0f, 0.0f, -0.45f);
    float dockH = paletteDockHeightM(&st);
    Vec3 hoverDock = { 0.0f, 0.5f * PALETTE_H_M + 0.5f * dockH, -0.45f + 0.02f };
    Vec3 pressDock = { 0.0f, 0.5f * PALETTE_H_M + 0.5f * dockH, -0.45f - 0.005f };
    PaletteHit hit;
    int pressEdge = 0, releaseEdge = 0;
    CHECK(palettePokeStep(&st, pal, hoverDock, 1, 0xF, 0, 0, MS(2000), &hit, &pressEdge, &releaseEdge) == 1);
    CHECK(hit.zone == PALETTE_HIT_DOCK);
    CHECK(hit.py < 0.0f);
    CHECK(hit.v < 0.0f);
    CHECK(pressEdge == 0);
    CHECK(palettePokeStep(&st, pal, pressDock, 1, 0xF, 0, 0, MS(2020), &hit, &pressEdge, &releaseEdge) == 1);
    CHECK(hit.zone == PALETTE_HIT_DOCK);
    CHECK(pressEdge == 1);
    // With dock hidden, poking above top edge does not register
    paletteSetDock(&st, 0, 0);
    CHECK(palettePokeStep(&st, pal, hoverDock, 1, 0xF, 0, 0, MS(2050), &hit, &pressEdge, &releaseEdge) == 0);
}

// L1: grip->aim fallback must not jump the card when a runtime grip-in-aim offset
// has been observed, and must land on a comfortable aim-space viewing plane when
// grip has never been valid yet.
static void testGripToAimFallbackContinuity(void) {
    Vec3 xAxis = { 1.0f, 0.0f, 0.0f };
    Vec3 yAxis = { 0.0f, 1.0f, 0.0f };
    Vec3 zAxis = { 0.0f, 0.0f, 1.0f };

    // 1. Simulate a controller with a non-trivial aim->grip offset (e.g. PICO 4),
    //    observed once on frame A, then grip drops out on frame B after hand moves/rotates.
    XrPosef trueGripInAim = identityPose(0.008f, -0.024f, 0.045f);
    trueGripInAim.orientation = quatNorm(quatMul(
            axisAngleQuat(xAxis, -26.0f * (float)M_PI / 180.0f),
            axisAngleQuat(yAxis, 5.0f * (float)M_PI / 180.0f)));

    // Frame A: both aim and grip valid -> cache lastGripInAim = poseInFrame(aimA, gripA)
    XrPosef aimA = identityPose(-0.20f, 1.18f, -0.40f);
    aimA.orientation = quatNorm(quatMul(
            axisAngleQuat(yAxis, 0.35f),
            axisAngleQuat(xAxis, -0.20f)));
    XrPosef gripA = paletteResolveGripFallbackFromAim(aimA, &trueGripInAim, 1);
    XrPosef cached = poseInFrame(aimA, gripA);

    // Frame B: hand moves & rotates freely; grip drops out -> reconstruct from aimB + cached
    XrPosef aimB = identityPose(-0.14f, 1.29f, -0.34f);
    aimB.orientation = quatNorm(quatMul(
            axisAngleQuat(zAxis, -0.25f),
            quatMul(axisAngleQuat(yAxis, -0.40f), axisAngleQuat(xAxis, 0.30f))));
    XrPosef expectedGripB = paletteResolveGripFallbackFromAim(aimB, &trueGripInAim, 1);
    XrPosef fallbackGripB = paletteResolveGripFallbackFromAim(aimB, &cached, 1);

    for (int onRightHand = 0; onRightHand <= 1; onRightHand++) {
        XrPosef palExpected = paletteComputeHandBasePose(expectedGripB, onRightHand, 0);
        XrPosef palFallback = paletteComputeHandBasePose(fallbackGripB, onRightHand, 0);
        // Zero-jump continuity: exact match in position (< 0.01 mm) and orientation
        CHECK_NEAR(palFallback.position.x, palExpected.position.x, 1e-5f);
        CHECK_NEAR(palFallback.position.y, palExpected.position.y, 1e-5f);
        CHECK_NEAR(palFallback.position.z, palExpected.position.z, 1e-5f);
        Vec3 nExp = quatRotate(palExpected.orientation, zAxis);
        Vec3 nFb  = quatRotate(palFallback.orientation, zAxis);
        CHECK(vecDot(nExp, nFb) > 0.999999f);
    }

    // 2. Cold start (grip never valid yet: hasCachedGripInAim == 0):
    //    Applies built-in aim->grip fallback so card sits comfortably beside aim at ~20-deg tilt
    //    facing the viewer rather than pitching steeply onto the raw aim frame.
    XrPosef idAim = identityPose(-0.17f, 1.24f, -0.38f);
    XrPosef coldGrip = paletteResolveGripFallbackFromAim(idAim, NULL, 0);
    XrPosef palCold = paletteComputeHandBasePose(coldGrip, 0, 0);
    Vec3 nCold = quatRotate(palCold.orientation, zAxis);
    float expectedTiltRad = 20.0f * (float)M_PI / 180.0f;
    CHECK_NEAR(nCold.x, 0.0f, 1e-4f);
    CHECK_NEAR(nCold.y, cosf(expectedTiltRad), 1e-4f);
    CHECK_NEAR(nCold.z, sinf(expectedTiltRad), 1e-4f);
    // Lateral offset stays cleanly outside the controller on the left hand (+14.8 cm)
    CHECK_NEAR(palCold.position.x - idAim.position.x,
               PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT * 0.01f, 1e-4f);
    // Front face clearly visible from head at natural chest height (both level and +10 deg held)
    Vec3 head = { 0.0f, 1.55f, 0.0f };
    CHECK(paletteNormalAngleDeg(palCold, head) < PALETTE_CULL_ANGLE_DEG);
    XrPosef heldAim = idAim;
    heldAim.orientation = axisAngleQuat(xAxis, 10.0f * (float)M_PI / 180.0f);
    XrPosef palColdHeld = paletteComputeHandBasePose(
            paletteResolveGripFallbackFromAim(heldAim, NULL, 0), 0, 0);
    CHECK(paletteNormalAngleDeg(palColdHeld, head) < PALETTE_RAISE_NORM_ENTER_DEG);
}

static void testSteadyFrontQuickConsole(void) {
    PaletteState st;
    paletteInit(&st);
    paletteSetRaiseToShow(&st, 0);
    XrPosef head = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 1.5f, 0.0f } };

    st.pinFar = 1;
    paletteToggleSteadyFront(&st, head, 0, 1000000000LL);
    CHECK(st.open == 1 && st.pinned == 1 && st.pinFar == 0);
    CHECK_NEAR(paletteWidthM(&st), 0.32f, 1e-3f);
    CHECK_NEAR(paletteHeightM(&st), 0.24f, 1e-3f);
    Vec3 delta = {
        st.currentPose.position.x - head.position.x,
        st.currentPose.position.y - head.position.y,
        st.currentPose.position.z - head.position.z
    };
    float dLen = sqrtf(delta.x * delta.x + delta.y * delta.y + delta.z * delta.z);
    CHECK_NEAR(dLen, PALETTE_STEADY_DIST_M, 1e-3f);
    CHECK(delta.y < -0.10f && delta.z < -0.55f);

    paletteToggleSteadyFront(&st, head, 0, 1500000000LL);
    CHECK(st.open == 0);
}

int main(void) {
    testPaletteStaysInFrontOfNearScreen();
    testSteadyFrontQuickConsole();
    testPaletteFarPin();
    testPaletteFarPinDrag();
    testPaletteFarPinGoneFlat();
    testHandMountPoseAndRightHandMirror();
    testMountParamsGeometryParsingAndClamping();
    testThumbWebNearRayPinAndFlyBack();
    testGripMountNaturalHoldAndGripInAim();
    testTrackingFadeAndNoAngleCullInControllerMode();
    testPinInPlaceUnpinFlyBackAndHandTracking();
    testStrictNoSnapNoDeadzoneNoStickyHover();
    testHandSuppressionAndDragging();
    testScreenAdjustDimmingAndLayerPredicate();
    testDimmerDepthGatingAndStereoAspect();
    testSuppressReleaseLatchNoPhantomEdge();
    testPaletteGluePostAndStickMirror();
    testF1AlwaysOnHandPaletteAndTrackingFreeze();
    testF2NoCursorSnappingLowLag1EuroAndUniformPressLock();
    testF1MenuShortLongUntrackedToastAndDebugFlags();
    testP1P2HandTrackingDefaultPinnedAndDebugGatedPokePinchSwallow();
    testP3TrackingLossFreezeDuringSliderDragAndAllShownStates();
    testP4TrackedVsValidAtStateMachineLevel();
    testF1FlyBackToAnyHandPoseNoLoweredCullAndNearRayHysteresis();
    testQ2PokeLookbackIsolationAndStaleAge();
    testQ3TwoRayPinnedNoStateCorruption();
    testQ4Q5Q6Q7Q8PostFadeGuardValueEditHintAndBeamTipFade();
    testM3PerHandTrackingLatchBothModesAndLogOnce();
    testF1TrackingLossFadeRestoreAndHandSuppressionSafety();
    testS9NearBeamOrientationIndependent();
    testFloatSliderShortTrackAndPressLandsGlide();
    testHandModeLinkPressIsAClickWherePressed();
    testPaletteSummon();
    testDockGeometryAndHit();
    testDockPressScrubAndTap();
    testPaletteClearedOfHandAndControllerSweptVolumes();
    testPaletteHoldPosePredicateAndDockPoke();
    testGripToAimFallbackContinuity();
    return checksDone("xr_palette");
}
