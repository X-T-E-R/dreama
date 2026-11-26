// Host unit tests for xr_palette.c: hand-mounted pose & right-hand mirror,
// 20-deg eye correction & 100 ms LPF, 60-deg angle cull, 160/120 ms fade,
// pin/unpin 200 ms cubic ease-out, Control Bar 20-deg drop @ 0.5 m open,
// +-60 deg reopen cone, 1.5 cm edge deadzone, 20 px hover hysteresis,
// palette-hand suppression, grip & hand-tracking drag, and 40% adjust dimming.

#include "check.h"
#include "xr_palette.h"
#include <math.h>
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
    // Left hand shifts +2 cm toward midline (+X), right hand shifts -2 cm (-X)
    CHECK_NEAR(pL.position.x, -0.15f + PALETTE_MOUNT_IN_M, 1e-4f);
    CHECK_NEAR(pR.position.x,  0.15f - PALETTE_MOUNT_IN_M, 1e-4f);
    // Exact horizontal mirror: X is negated, Y and Z are identical
    CHECK_NEAR(pL.position.x, -pR.position.x, 1e-4f);
    CHECK_NEAR(pL.position.y,  pR.position.y, 1e-4f);
    CHECK_NEAR(pL.position.z,  pR.position.z, 1e-4f);

    // Bottom edge is 8 cm above grip, center adds half-height rotated by 40 deg pitch back
    float pitchRad = PALETTE_MOUNT_PITCH_DEG * (float)M_PI / 180.0f;
    float expectedY = -0.25f + PALETTE_MOUNT_UP_M + (PALETTE_H_M * 0.5f) * cosf(pitchRad);
    float expectedZ = -0.45f - (PALETTE_H_M * 0.5f) * sinf(pitchRad);
    CHECK_NEAR(pL.position.y, expectedY, 1e-4f);
    CHECK_NEAR(pL.position.z, expectedZ, 1e-4f);

    // Eye-facing correction capped at <= 20 deg from base normal:
    // Turn grip 90 deg left so base normal points along -X; eye correction must
    // NOT rotate normal more than 20 deg toward head.
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef sideGrip = identityPose(0.0f, -0.20f, -0.50f);
    sideGrip.orientation = axisAngleQuat(up, (float)M_PI * 0.5f);
    XrPosef pSide = paletteComputeHandPose(sideGrip, head, 0, NULL, NULL, 0.0f);
    Vec3 localX = { 1.0f, 0.0f, 0.0f };
    XrQuaternionf baseQ = quatNorm(quatMul(sideGrip.orientation,
                                           axisAngleQuat(localX, -pitchRad)));
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 baseN = quatRotate(baseQ, zLocal);
    Vec3 corrN = quatRotate(pSide.orientation, zLocal);
    float dot = vecDot(baseN, corrN);
    if (dot > 1.0f) dot = 1.0f;
    float corrDeg = acosf(dot) * 180.0f / (float)M_PI;
    CHECK(corrDeg <= PALETTE_EYE_CORRECT_MAX_DEG + 0.1f);
    CHECK(corrDeg >= PALETTE_EYE_CORRECT_MAX_DEG - 0.5f);

    // 100 ms LPF damps a sudden 30 deg wrist jump rather than snapping in 1 frame
    XrQuaternionf lpf = { 0, 0, 0, 1 };
    int lpfOk = 0;
    XrPosef p0 = paletteComputeHandPose(leftGrip, head, 0, &lpf, &lpfOk, 0.016f);
    XrPosef jumpedGrip = leftGrip;
    jumpedGrip.orientation = axisAngleQuat(up, 30.0f * (float)M_PI / 180.0f);
    XrPosef p1 = paletteComputeHandPose(jumpedGrip, head, 0, &lpf, &lpfOk, 0.016f);
    XrPosef pTarget = paletteComputeHandPose(jumpedGrip, head, 0, NULL, NULL, 0.0f);
    Vec3 n0 = quatRotate(p0.orientation, zLocal);
    Vec3 n1 = quatRotate(p1.orientation, zLocal);
    Vec3 nT = quatRotate(pTarget.orientation, zLocal);
    float dStart = acosf(fminf(1.0f, vecDot(n0, nT)));
    float dStep = acosf(fminf(1.0f, vecDot(n0, n1)));
    CHECK(dStep > 0.0f && dStep < dStart * 0.35f);
    // After 500 ms (5 * tau), LPF converges close to target
    XrPosef pConv = p1;
    for (int i = 0; i < 30; i++) {
        pConv = paletteComputeHandPose(jumpedGrip, head, 0, &lpf, &lpfOk, 0.016f);
    }
    Vec3 nC = quatRotate(pConv.orientation, zLocal);
    CHECK(acosf(fminf(1.0f, vecDot(nC, nT))) * 180.0f / (float)M_PI < 1.0f);
}

static void testAngleCullAndFade(void) {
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

    // Turn controller away 180 deg -> uncorrected normal angle > 50 deg -> input culled & fades out (250 ms)
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef flippedGrip = grip;
    flippedGrip.orientation = axisAngleQuat(up, (float)M_PI);
    // Step several frames past 250 ms fade-out
    for (int i = 0; i < 40; i++) {
        paletteStepPoseAndFade(&st, head, flippedGrip, 1, 1, 0, 0, 0.02f, MS(1220 + i * 20), 1, &rp);
    }
    CHECK(rp.inputAllowed == 0);
    CHECK(rp.visible == 0);
    CHECK_NEAR(rp.alpha, 0.0f, 1e-4f);

    // Close palette: 250 ms fade out from alpha=1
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

static void testPinUnpinFlyBackAndReopenCone(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef grip = identityPose(-0.20f, -0.25f, -0.45f);
    PaletteRenderPose rp;

    // Open via Control Bar: pinned 20 deg below gaze at 0.50 m
    paletteOpenFromBar(&st, head, 0, MS(1000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    float dropRad = PALETTE_PIN_DROP_DEG * (float)M_PI / 180.0f;
    CHECK_NEAR(st.pinnedPose.position.x, 0.0f, 1e-4f);
    CHECK_NEAR(st.pinnedPose.position.y, -PALETTE_PIN_DIST_M * sinf(dropRad), 1e-4f);
    CHECK_NEAR(st.pinnedPose.position.z, -PALETTE_PIN_DIST_M * cosf(dropRad), 1e-4f);
    // Upright facing eye -> normal angle ~0 deg
    CHECK(paletteNormalAngleDeg(st.pinnedPose, headPos) < 1.0f);

    // §6.3: Re-clicking Bar "调整" while already pinned elsewhere flies smoothly to front of viewer
    st.pinnedPose = identityPose(0.55f, 0.0f, -0.50f);
    st.currentPose = st.pinnedPose;
    paletteOpenFromBar(&st, head, 0, MS(1050));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED);
    CHECK_NEAR(st.pinnedPose.position.x, 0.0f, 1e-4f);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(1300), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    // Clicking Bar again when already right in front toggles closed cleanly
    paletteOpenFromBar(&st, head, 0, MS(1350));
    CHECK(st.open == 0);
    // Re-open via Bar for subsequent reopen-cone assertions
    paletteOpenFromBar(&st, head, 0, MS(1400));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);

    // Close and reopen while still facing forward (inside ±60 deg cone) -> stays pinned there!
    paletteClose(&st, MS(1500));
    paletteOpenFromMenu(&st, head, grip, 1, 0, MS(2000));
    CHECK(st.pinned == 1);
    CHECK_NEAR(st.pinnedPose.position.z, -PALETTE_PIN_DIST_M * cosf(dropRad), 1e-4f);

    // Turn head 90 deg away (outside ±60 deg cone) and reopen -> resets to hand-mounted!
    paletteClose(&st, MS(2100));
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef turnedHead = head;
    turnedHead.orientation = axisAngleQuat(up, (float)M_PI * 0.5f);
    CHECK(paletteWithinReopenCone(st.pinnedPose, turnedHead) == 0);
    paletteOpenFromMenu(&st, turnedHead, grip, 1, 0, MS(2200));
    CHECK(st.pinned == 0);

    // Pin in place -> animates upright over 200 ms
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(2300), 1, &rp);
    paletteTogglePin(&st, headPos, 0, MS(2300));
    CHECK(st.pinned == 1);
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED);
    // Mid-animation blocks input, ends at 200 ms
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(2400), 1, &rp);
    CHECK(rp.inputAllowed == 0);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(2510), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK(rp.inputAllowed == 1);

    // Unpin -> flies back to hand over 200 ms
    paletteTogglePin(&st, headPos, 0, MS(2600));
    CHECK(st.pinned == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(2700), 1, &rp);
    CHECK(rp.inputAllowed == 0);
    paletteStepPoseAndFade(&st, head, grip, 1, 1, 0, 0, 0.016f, MS(2810), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK(rp.inputAllowed == 1);

    // Hand-tracking mode: opens pinned and top-right button (×) closes it
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, grip, 0, 1, MS(3000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(st.handTrackingMode == 1);
    paletteTogglePin(&st, headPos, 1, MS(3100));
    CHECK(st.open == 0);
}

static void testDeadzoneAndHoverHysteresis(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.50f);
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    PaletteHit hit;

    // 1. Inside 1.5 cm deadzone right of panel (+0.10 m edge + 0.008 m = +0.108 m)
    Vec3 dirDead = { 0.108f, 0.0f, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirDead), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_DEADZONE);

    // 2. Outside 1.5 cm deadzone (+0.10 m + 0.020 m = +0.120 m) -> NONE
    Vec3 dirFar = { 0.120f, 0.0f, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirFar), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_NONE);

    // 3. Aim squarely at Tab 0 center (px=88, py=66 -> u=88/1024, v=66/768)
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab0 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 dirTab0 = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTab0) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirTab0), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_TAB);
    CHECK(hit.index == 0);

    // 4. Move 10 px below Tab 0 bottom (inside 20 px hysteresis) -> STILL holds Tab 0!
    float vBelow10 = (PALETTE_TAB_Y + PALETTE_TAB_H + 10.0f) / (float)PALETTE_TEX_H;
    Vec3 dirHyst = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vBelow10) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirHyst), 0xF, &hit);
    CHECK(hit.zone == PALETTE_HIT_TAB);
    CHECK(hit.index == 0);

    // 5. Move 25 px below Tab 0 bottom (> 20 px hysteresis) -> leaves Tab 0
    float vBelow25 = (PALETTE_TAB_Y + PALETTE_TAB_H + 25.0f) / (float)PALETTE_TEX_H;
    Vec3 dirLeave = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vBelow25) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirLeave), 0xF, &hit);
    CHECK(hit.zone != PALETTE_HIT_TAB);

    // 6. Row hit with activeRowMask: row 2 adjustable only when bit 2 is set
    float uRow = 0.5f;
    float vRow2 = (PALETTE_ROW_Y0 + 2.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 dirRow2 = { (uRow - 0.5f) * PALETTE_W_M, (0.5f - vRow2) * PALETTE_H_M, -0.50f };
    paletteRayHit(&st, panel, aimToward(eye, dirRow2), 0xB, &hit); // bit 2 cleared (e.g. curvature in room)
    CHECK(hit.zone == PALETTE_HIT_ROW);
    CHECK(hit.index == 2);
    CHECK(hit.rowAdjustable == 0);

    paletteRayHit(&st, panel, aimToward(eye, dirRow2), 0xF, &hit); // bit 2 set
    CHECK(hit.zone == PALETTE_HIT_ROW);
    CHECK(hit.index == 2);
    CHECK(hit.rowAdjustable == 1);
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

    // Frame 2: palette closes (or pins) while left trigger & left grip are STILL held!
    in.nowNs = MS(1216);
    in.closeRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 0);
    CHECK(out.suppressRay[0] == 0);
    // Latched: MUST stay blocked so readSources/applyGrab cannot emit phantom edges!
    CHECK(out.blockTrigger[0] == 1);
    CHECK(out.blockGrip[0] == 1);

    // Frame 3: trigger dips to 0.50 (> PRESS_OFF) and grip stays 0.45 (> PRESS_OFF) -> still blocked
    in.closeRequested = 0;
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

    // 1. Right controller clicks row 0 -> clickState == 1, swallows trigger, starts slider drag
    float vRow0 = (PALETTE_ROW_Y0 + 0.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 eye = { 0.0f, 0.0f, 0.0f };
    Vec3 dirRow0 = { 0.0f, (0.5f - vRow0) * PALETTE_H_M, -0.50f };

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0xF;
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
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 1);
    CHECK(pout.clickState == 2);
    CHECK_NEAR(pout.hit.u, 1.0f, 1e-4f);

    // 3. Release trigger -> slider drag terminates cleanly
    pin.triggerDown[1] = 0;
    pin.sliderDragging = pout.nextSliderDragging;
    pin.sliderHand = pout.nextSliderHand;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nextSliderDragging == 0);
    CHECK(pout.nextSliderHand == -1);

    // 4. Deadzone trigger click is swallowed (does not leak to video)
    Vec3 dirDead = { 0.108f, 0.0f, -0.50f };
    pin.sliderDragging = 0;
    pin.sliderHand = -1;
    pin.aimPoses[1] = aimToward(eye, dirDead);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimed == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_DEADZONE);
    CHECK(pout.swallowHand == 1);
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

    // 6. B-button glue: pinned palette returns to hand on B; hand-mounted palette closes + latches B drop
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    int clearDrags = 0;
    CHECK(paletteGlueApplyCloseOnB(&st, 0, headPos, 0, MS(1900), &clearDrags) == 0);
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(clearDrags == 0);

    // Pinned -> B unpins and flies back to hand!
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 0, MS(1950), &clearDrags) == 1);
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    CHECK(clearDrags == 1);

    // Hand-mounted -> B dismisses palette and arms 1 s B-drop latch
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 0, MS(1960), &clearDrags) == 1);
    CHECK(st.open == 0);
    CHECK(st.bDismissPending == 1);
    CHECK(clearDrags == 1);
    // Repeated close on already-closed palette is a clean no-op
    CHECK(paletteGlueApplyCloseOnB(&st, 1, headPos, 0, MS(1970), &clearDrags) == 0);
    CHECK(clearDrags == 0);

    // Closed palette: right stick always operates regardless of right-hand mount setting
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

static void testRaiseToShowHysteresisDwellSteadyAndSuppressions(void) {
    PaletteState st;
    paletteInit(&st);
    CHECK(st.raiseToShowEnabled == 1);

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    XrPosef lap = identityPose(-0.20f, -0.55f, -0.25f); // > 60 deg below gaze

    // Verify raised pose satisfies enter geometry (gaze <= 30, uncorrected normal <= 35, dist 20-60 cm)
    XrPosef baseP = paletteComputeHandBasePose(raised, 0, 0);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    CHECK(paletteGazeAngleDeg(baseP, head) <= PALETTE_RAISE_GAZE_ENTER_DEG);
    CHECK(paletteNormalAngleDeg(baseP, headPos) <= PALETTE_RAISE_NORM_ENTER_DEG);

    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = 1;
    rin.gripTracked = 1;

    // 1. Enter dwell: 240 ms is NOT enough, 250 ms reveals palette!
    rin.nowNs = MS(1000);
    CHECK(paletteRaiseStep(&st, &rin) == 0);
    CHECK(st.open == 0);
    rin.nowNs = MS(1240);
    CHECK(paletteRaiseStep(&st, &rin) == 0);
    CHECK(st.open == 0);
    rin.nowNs = MS(1250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    CHECK(st.shownByRaise == 1);
    PaletteRenderPose rp;
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1450), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK_NEAR(rp.alpha, 1.0f, 1e-4f);

    // 2. Brief drop (200 ms < 400 ms exit dwell) does NOT dismiss
    rin.gripPose = lap;
    rin.nowNs = MS(1500);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(1700);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);

    // Return to raised -> resets exit dwell
    rin.gripPose = raised;
    rin.nowNs = MS(1750);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);

    // 3. Active grace: while rayOnPalette == 1, 500 ms drop does NOT dismiss, 1000 ms DOES!
    rin.gripPose = lap;
    rin.rayOnPalette = 1;
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2500);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    rin.nowNs = MS(3000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // 4. Mid-fade-out recovery: during 250 ms fade-out (at 3100 ms), raising hand again
    //    immediately restores palette WITHOUT waiting 250 ms dwell!
    paletteStepPoseAndFade(&st, head, lap, 1, 1, 0, 0, 0.016f, MS(3100), 1, &rp);
    CHECK(rp.visible == 1);
    CHECK(rp.inputAllowed == 0); // input stops immediately on fade-out!
    CHECK(rp.postFadeClickGuard == 1);
    // Post-fade 300 ms click guard swallows screen click at last palette pose
    Vec3 toLast = { st.fadeOutLastPose.position.x, st.fadeOutLastPose.position.y, st.fadeOutLastPose.position.z };
    CHECK(paletteFadeOutBlocksClick(&st, aimToward(headPos, toLast), MS(3150)) == 1);
    CHECK(paletteFadeOutBlocksClick(&st, aimToward(headPos, toLast), MS(3350)) == 0);

    rin.rayOnPalette = 0;
    rin.gripPose = raised;
    st.motionCount = 0; // steady at raised pose
    rin.nowNs = MS(3110);
    CHECK(paletteRaiseStep(&st, &rin) == 0); // recovery returns 0 (same raise, no duplicate intro hint)
    CHECK(st.open == 1);

    // 5. Slider drag freezes dismissal indefinitely even if hand drops for 2 s
    rin.gripPose = lap;
    rin.sliderDragging = 1;
    rin.nowNs = MS(4000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(6000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 1);
    rin.sliderDragging = 0;

    // 6. Tracking-loss freeze: gripValid = 0 freezes pose for 300 ms, then closes
    rin.gripValid = 0;
    rin.gripTracked = 0;
    rin.nowNs = MS(6100);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, lap, 0, 0, 0, 0, 0.016f, MS(6250), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.inputAllowed == 1); // still clickable while frozen <= 300 ms!
    rin.nowNs = MS(6400);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // 7. Velocity gates: fast head turn (>= 60 deg/s) or fast hand move (>= 0.35 m/s) blocks enter
    paletteInit(&st);
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.gripPose = raised;
    rin.headTurnRateDegS = 75.0f;
    rin.nowNs = MS(10000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(10400);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    // Hand moving fast (> 0.35 m/s over 100 ms -> 0.05 m in 0.1 s = 0.50 m/s) blocks enter
    rin.headTurnRateDegS = 0.0f;
    st.motionCount = 0;
    XrPosef movedRaised = raised;
    rin.nowNs = MS(11000);
    paletteRaiseStep(&st, &rin);
    movedRaised.position.x += 0.06f;
    rin.gripPose = movedRaised;
    rin.nowNs = MS(11100);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    CHECK(st.raiseEnterTracking == 0);

    // 8. Suppression: otherHandBusy + 500 ms cooldown after release
    paletteInit(&st);
    rin.gripPose = raised;
    rin.otherHandBusy = 1;
    rin.nowNs = MS(20000);
    paletteRaiseStep(&st, &rin);
    rin.otherHandBusy = 0;
    // Still inside 500 ms cooldown at 20400 ms -> blocked
    rin.nowNs = MS(20400);
    paletteRaiseStep(&st, &rin);
    CHECK(st.raiseEnterTracking == 0);
    // After 500 ms cooldown (20500 ms) + 250 ms dwell (20750 ms) -> opens!
    rin.nowNs = MS(20500);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(20750);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);

    // 9. System overlay hides already-open palette immediately
    rin.systemOverlayActive = 1;
    rin.nowNs = MS(21000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    rin.systemOverlayActive = 0;

    // 10. Playback start / recenter 1 s cooldown + B-dismiss 1 s hand-drop latch
    paletteInit(&st);
    paletteOnPlaybackStartOrRecenter(&st, MS(30000));
    rin.gripPose = raised;
    rin.nowNs = MS(30500);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(30900);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0); // inside 1 s startup/recenter cooldown
    rin.nowNs = MS(31000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(31250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);

    // Press B on hand-mounted palette -> closes & requires hand dropped >= 1 s!
    CHECK(paletteHandleBButton(&st, headPos, 0, MS(32000)) == 1);
    CHECK(st.open == 0);
    CHECK(st.bDismissPending == 1);
    // Keeping hand raised does NOT reopen!
    rin.nowNs = MS(33500);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    // Drop hand for 1000 ms clears latch, then raising 250 ms opens again
    rin.gripPose = lap;
    rin.nowNs = MS(34000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(35000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.bDismissPending == 0);
    rin.gripPose = raised;
    st.motionCount = 0;
    rin.nowNs = MS(35100);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(35350);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);
}

static void testNearRayFilterLookbackReleaseLockSnapBandAndHaptics(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    st.open = 1;
    st.pinned = 0; // hand-mounted on left hand (0) -> ray hand is right hand (1)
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

    // Aim origin 22 cm in front of panel (<= 30 cm -> enters near-ray mode!)
    Vec3 nearOrigin = { 0.0f, 0.0f, -0.23f };
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.45f };

    // 1. Hover steadily on Tab 1 for 100 ms so 1-Euro filter & 60 ms lookback settle on Tab 1
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0x4F; // all 4 rows active; bit 6 (0x40) = Row 2 is a continuous slider
    pin.dt = 0.02f;
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(tab1Pt, nearOrigin));
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    int sawLandHaptic = 0;
    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1000 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
        if (i == 0 && pout.hapticKind == PALETTE_HAPTIC_LAND) {
            sawLandHaptic = 1;
            CHECK(pout.hapticHand == 1); // ray hand ONLY, never mount hand 0!
        }
    }
    CHECK(sawLandHaptic == 1);
    CHECK(pout.nearRayActive == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB);
    CHECK(pout.hit.index == 1);

    // 2. Near-ray hysteresis: move back to 35 cm (>30, <=38 cm) -> STAYS near ray; 40 cm (>38 cm) -> exits
    Vec3 midOrigin = { 0.0f, 0.0f, -0.10f }; // 35 cm from panel
    pin.aimPoses[1] = aimToward(midOrigin, vecSub(tab1Pt, midOrigin));
    pin.nowNs = MS(1120);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nearRayActive == 1);

    Vec3 farOrigin = { 0.0f, 0.0f, 0.05f }; // 50 cm from panel (> 38 cm)
    pin.aimPoses[1] = aimToward(farOrigin, vecSub(tab1Pt, farOrigin));
    pin.nowNs = MS(1140);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nearRayActive == 0);

    // Re-enter near ray on Tab 1 and settle lookback ring on Tab 1
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(tab1Pt, nearOrigin));
    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1200 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(pout.nearRayActive == 1);

    // 3. 60 ms lookback on press + 32 texel release lock:
    //    On press frame (1320 ms), aim dips sharply downward toward Row 0 — 60 ms lookback
    //    (1260 ms) was cleanly on Tab 1, so press MUST lock onto Tab 1!
    float vRow0Top = (PALETTE_ROW_Y0 + 30.0f) / (float)PALETTE_TEX_H;
    Vec3 dippedPt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vRow0Top) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(dippedPt, nearOrigin));
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1320);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1);
    CHECK(st.pressLockZone == PALETTE_HIT_TAB);
    CHECK(st.pressLockIndex == 1);
    CHECK(pout.clickState == 0); // waits for release within 32 texel!

    // Release back near Tab 1 (within 32 texel expansion) -> commits Tab 1 click + CLICK haptic on ray hand!
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(tab1Pt, nearOrigin));
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.nowNs = MS(1340);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.hapticKind == PALETTE_HAPTIC_CLICK);
    CHECK(pout.hapticHand == 1);
    CHECK(pout.clickPx >= PALETTE_TAB1_X && pout.clickPx <= PALETTE_TAB1_X + PALETTE_TAB1_W);

    // 4. Drag far away (> 32 texel) before releasing -> click cancelled!
    for (int i = 0; i < 4; i++) {
        pin.nowNs = MS(1400 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(1480);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1);
    // Drag all the way down to Row 3 before releasing
    float vRow3 = (PALETTE_ROW_Y0 + 3.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row3Pt = { 0.0f, (0.5f - vRow3) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(row3Pt, nearOrigin));
    pin.triggerEdge[1] = 0;
    for (int i = 0; i < 12; i++) {
        pin.nowNs = MS(1500 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.triggerDown[1] = 0;
    pin.nowNs = MS(1760);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 0);
    CHECK(st.pressLockActive == 0);

    // 5. Vertical centerline snap on Row 2 + ROW switch haptic on ray hand + immediate slider drag
    float uSlider = 680.0f / (float)PALETTE_TEX_W;
    float vRow2Off = (PALETTE_ROW_Y0 + 2.0f * PALETTE_ROW_H + 22.0f) / (float)PALETTE_TEX_H; // top edge of row 2
    Vec3 row2OffPt = { (uSlider - 0.5f) * PALETTE_W_M, (0.5f - vRow2Off) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(row2OffPt, nearOrigin));
    int sawRowHaptic = 0;
    for (int i = 0; i < 15; i++) {
        pin.nowNs = MS(1800 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
        if (pout.hapticKind == PALETTE_HAPTIC_ROW) {
            sawRowHaptic = 1;
            CHECK(pout.hapticHand == 1);
        }
    }
    CHECK(sawRowHaptic == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_ROW);
    CHECK(pout.hit.index == 2);
    float expectedCenterV = (PALETTE_ROW_Y0 + 2.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    CHECK_NEAR(pout.hit.cursorV, expectedCenterV, 1e-4f);

    // Pressing on Row 2 slider starts IMMEDIATE slider drag (not waiting for release!)
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(2120);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.nextSliderDragging == 1);

    // 6. 4 cm outer snap band in near-ray mode clamps cursor to edge & swallows trigger click!
    pin.triggerDown[1] = 0;
    pin.triggerEdge[1] = 0;
    pin.sliderDragging = 0;
    pin.sliderHand = -1;
    Vec3 snapRightPt = { PALETTE_W_M * 0.5f + 0.025f, 0.0f, -0.45f }; // 2.5 cm outside right edge (< 4 cm)
    pin.aimPoses[1] = aimToward(nearOrigin, vecSub(snapRightPt, nearOrigin));
    for (int i = 0; i < 15; i++) {
        pin.nowNs = MS(2200 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
    }
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.nowNs = MS(2520);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.nearRayActive == 1);
    CHECK(pout.claimed == 1);
    CHECK(pout.hit.zone == PALETTE_HIT_DEADZONE);
    CHECK_NEAR(pout.claimedU, 1.0f, 1e-4f); // clamped right onto right edge!
    CHECK(pout.swallowHand == 1);           // trigger swallowed — never pauses video!
    CHECK(pout.clickState == 0);
}

static void testMenuShortLongLeftHandDiscoveryAndPoke(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);

    // 1. ≡ short press when lowered -> opens pinned in front
    paletteHandleMenuShortPress(&st, head, 0, 0, MS(1000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);

    // ≡ short press when pinned -> flies back to hand
    paletteHandleMenuShortPress(&st, head, 0, 0, MS(1500));
    CHECK(st.open == 1);
    CHECK(st.pinned == 0);
    CHECK(st.animMode == PALETTE_ANIM_TO_HAND);
    st.animMode = PALETTE_ANIM_NONE;

    // ≡ short press when visible on hand -> pins in place!
    paletteHandleMenuShortPress(&st, head, 1, 0, MS(2000));
    CHECK(st.open == 1);
    CHECK(st.pinned == 1);
    CHECK(st.animMode == PALETTE_ANIM_TO_PINNED);

    // 2. ≡ long press toggles raiseToShowEnabled ON <-> OFF
    CHECK(st.raiseToShowEnabled == 1);
    CHECK(paletteHandleMenuLongPress(&st) == 0);
    CHECK(st.raiseToShowEnabled == 0);
    CHECK(paletteHandleMenuLongPress(&st) == 1);
    CHECK(st.raiseToShowEnabled == 1);

    // 3. Left-handed discovery: 3 presses of inactive mount-hand trigger within 3 s fires ONCE
    paletteInit(&st);
    st.open = 1;
    st.pinned = 0;
    // Spread > 3 s does not fire
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(1000)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(1050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(2000)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(2050)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(5000)) == 0); // 5000 - 1000 > 3000 ms
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(5050)) == 0);
    // 2000, 5000, 5500 -> 5500 - 2000 = 3500 > 3000; add 6000 -> [5000, 5500, 6000] = 1000 ms <= 3000 ms!
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(5500)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(5550)) == 0);
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(6000)) == 1);
    CHECK(paletteTrackMountTrigger(&st, 1, 0, 0, MS(6050)) == 0);
    // Subsequent presses never re-fire once emitted
    CHECK(paletteTrackMountTrigger(&st, 1, 1, 0, MS(6200)) == 0);

    // 4. P1 + P2: Hand-tracking palm-up raise & index poke are DEBUG-ONLY and DEFAULT OFF!
    paletteInit(&st);
    CHECK(st.debugHandRaiseEnabled == 0);
    CHECK(st.debugHandPokeEnabled == 0);
    CHECK(st.debugPokeEnabled == 0);
    XrPosef palm = identityPose(0.0f, -0.02f, -0.45f); // palm +Z faces eye directly at 45 cm
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = palm;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.handTracking = 1;
    rin.palmOpen = 1;
    // Default OFF: palm-up dwell NEVER opens palette in hand-tracking mode!
    rin.nowNs = MS(1000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(1500);
    CHECK(paletteRaiseStep(&st, &rin) == 0);
    CHECK(st.open == 0);

    // When debugHandRaiseEnabled is explicitly turned ON: 300 ms dwell with palmOpen required
    paletteSetDebugHandRaise(&st, 1);
    rin.palmOpen = 0; // fist / pinching -> blocked!
    rin.nowNs = MS(1600);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);

    rin.palmOpen = 1;
    rin.nowNs = MS(2100);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2350); // 250 ms < 300 ms hand dwell -> not yet!
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
    rin.nowNs = MS(2400); // 300 ms -> opens!
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);

    // Index-finger direct poke: OFF by default; when debugHandPokeEnabled ON, requires +Z front hover first!
    XrPosef panel = identityPose(0.0f, 0.0f, -0.40f);
    PaletteHit phit;
    int pEdge = 0, rEdge = 0;
    Vec3 tipHover = { 0.0f, 0.0f, -0.38f }; // 2 cm in front of panel (+Z)
    Vec3 tipPress = { 0.0f, 0.0f, -0.405f }; // crossed plane by 5 mm (-Z)
    Vec3 tipRetract = { 0.0f, 0.0f, -0.385f }; // retracted 1.5 cm (> 1 cm)
    CHECK(palettePokeStep(&st, panel, tipHover, 1, 0xF, 0, 0, MS(2900), &phit, &pEdge, &rEdge) == 0);
    paletteSetDebugHandPoke(&st, 1);
    // Reaching directly to signedZ <= 0 with NO prior +Z hover MUST NOT click!
    CHECK(palettePokeStep(&st, panel, tipPress, 1, 0xF, 0, 0, MS(2950), &phit, &pEdge, &rEdge) == 0);
    CHECK(pEdge == 0);
    // Proper front approach: hover on +Z side -> cross plane <= 0 -> retract >= 1 cm
    CHECK(palettePokeStep(&st, panel, tipHover, 1, 0xF, 0, 0, MS(3000), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 0);
    CHECK(palettePokeStep(&st, panel, tipPress, 1, 0xF, 0, 0, MS(3050), &phit, &pEdge, &rEdge) == 1);
    CHECK(pEdge == 1);
    CHECK(rEdge == 0);
    CHECK(palettePokeStep(&st, panel, tipRetract, 1, 0xF, 0, 0, MS(3100), &phit, &pEdge, &rEdge) == 1);
    CHECK(rEdge == 1);

    // Debug controller poke: disabled by default, requires front hover then -1.5 cm push when enabled
    Vec3 ctrlHover = { 0.0f, 0.0f, -0.385f }; // +1.5 cm in front
    Vec3 ctrlTip = { 0.0f, 0.0f, -0.42f }; // 2 cm past plane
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
    rin.nowNs = MS(1250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1500), 1, &rp);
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
    rin.nowNs = MS(6250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(6400), 1, &rp);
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
    CHECK(valid == 1 && tracked == 0); // IMU orientation tracked, position NOT optically tracked -> lost!
    paletteClassifyLocationFlags(fullTracked, &valid, &tracked);
    CHECK(valid == 1 && tracked == 1);
    paletteClassifyLocationFlags(0ULL, &valid, &tracked);
    CHECK(valid == 0 && tracked == 0);

    // 2. State machine: VALID-but-NOT-TRACKED (occluded IMU extrapolation) NEVER triggers raise enter!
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
        CHECK(paletteRaiseStep(&st, &rin) == 0);
    }
    CHECK(st.open == 0);

    // 3. When open and controller becomes occluded (VALID=1, TRACKED=0 with drifted IMU position):
    //    pose MUST freeze at last TRACKED pose (ignoring drifted IMU pose!), stay clickable < 300 ms,
    //    and close after 300 ms!
    rin.gripTracked = 1;
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    PaletteRenderPose rp;
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(2450), 1, &rp);
    XrPosef lastTrackedPose = rp.pose;

    // Occlusion starts: VALID=1, TRACKED=0, IMU drifts +15 cm in X!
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
    // Frozen at lastTrackedPose — MUST NOT drift toward driftedImuGrip!
    CHECK_NEAR(rp.pose.position.x, lastTrackedPose.position.x, 1e-5f);
    // After 300 ms occluded -> closes!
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

static void testQ1FlyBackToRaisedHandAndThresholdOscillationNoFlicker(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef raised = raisedLeftGripPose();
    PaletteRenderPose rp;

    // 1. Q1: Pin palette, then paletteTogglePin fly-back onto raised hand -> enters shownByRaise=1 directly!
    paletteOpenFromBar(&st, head, 0, MS(1000));
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    paletteTogglePin(&st, headPos, 0, MS(1250));
    CHECK(st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1460), 1, &rp);
    CHECK(st.animMode == PALETTE_ANIM_NONE);
    CHECK(st.open == 1);
    CHECK(st.shownByRaise == 1); // Q1: directly in raise-shown state!
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // 2. Oscillate normal angle across 50 deg (48 deg <-> 53 deg every 50 ms) after fly-back:
    //    MUST NOT flicker or drop inputAllowed (400 ms exit hysteresis protects it!)
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef near50In = raised;
    near50In.orientation = quatMul(axisAngleQuat(up, 45.0f * (float)M_PI / 180.0f), raised.orientation);
    XrPosef near50Out = raised;
    near50Out.orientation = quatMul(axisAngleQuat(up, 62.0f * (float)M_PI / 180.0f), raised.orientation);
    CHECK(paletteNormalAngleDeg(paletteComputeHandBasePose(near50In, 0, 0), headPos) < PALETTE_RAISE_NORM_EXIT_DEG);
    CHECK(paletteNormalAngleDeg(paletteComputeHandBasePose(near50Out, 0, 0), headPos) > PALETTE_RAISE_NORM_EXIT_DEG);

    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    for (int i = 0; i < 20; i++) {
        rin.gripPose = (i % 2 == 0) ? near50Out : near50In;
        rin.nowNs = MS(1500 + i * 50);
        paletteRaiseStep(&st, &rin);
        paletteStepPoseAndFade(&st, head, rin.gripPose, 1, 1, 0, 0, 0.05f, rin.nowNs, 1, &rp);
        CHECK(st.open == 1);
        CHECK(rp.visible == 1);
        CHECK(rp.inputAllowed == 1); // ZERO flicker or input toggling!
    }

    // 3. Oscillate around gaze threshold (33 deg <-> 38 deg, between 30 enter & 40 exit):
    //    stays open when open, stays closed when closed!
    XrPosef gaze35 = identityPose(-0.34f, -0.15f, -0.42f); // ~34 deg off gaze
    XrPosef gazeBase = paletteComputeHandBasePose(gaze35, 0, 0);
    float gDeg = paletteGazeAngleDeg(gazeBase, head);
    CHECK(gDeg > PALETTE_RAISE_GAZE_ENTER_DEG && gDeg < PALETTE_RAISE_GAZE_EXIT_DEG);
    rin.gripPose = gaze35;
    for (int i = 0; i < 10; i++) {
        rin.nowNs = MS(3000 + i * 100);
        paletteRaiseStep(&st, &rin);
        CHECK(st.open == 1); // stays open inside 30..40 hysteresis band!
    }
    // Same band when closed -> stays closed!
    paletteClose(&st, MS(4000));
    for (int i = 0; i < 10; i++) {
        rin.nowNs = MS(4500 + i * 100);
        paletteRaiseStep(&st, &rin);
        CHECK(st.open == 0);
    }

    // 4. Oscillate around distance threshold (63 cm <-> 67 cm, between 60 cm enter & 70 cm exit):
    paletteInit(&st);
    rin.gripPose = raised;
    rin.nowNs = MS(5000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(5250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    XrPosef dist65 = raised;
    dist65.position.z = -0.60f; // base center ~65 cm from eye
    float d65 = sqrtf(paletteComputeHandBasePose(dist65, 0, 0).position.x * paletteComputeHandBasePose(dist65, 0, 0).position.x
                      + paletteComputeHandBasePose(dist65, 0, 0).position.y * paletteComputeHandBasePose(dist65, 0, 0).position.y
                      + paletteComputeHandBasePose(dist65, 0, 0).position.z * paletteComputeHandBasePose(dist65, 0, 0).position.z);
    CHECK(d65 > PALETTE_RAISE_DIST_MAX_ENTER_M && d65 < PALETTE_RAISE_DIST_MAX_EXIT_M);
    for (int i = 0; i < 10; i++) {
        XrPosef p = dist65;
        p.position.z = (i % 2 == 0) ? -0.58f : -0.62f;
        rin.gripPose = p;
        rin.nowNs = MS(5400 + i * 100);
        paletteRaiseStep(&st, &rin);
        CHECK(st.open == 1); // zero flicker inside 60..70 cm hysteresis band!
    }

    // 5. Near-ray distance oscillation (32 cm <-> 36 cm, between 30 cm enter & 38 cm exit): no flicker!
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
        CHECK(st.nearRayActive == 1); // stays near-ray without flickering!
    }
}

static void testQ2LookbackRingClearOnEntryExitPokeIsolationAndStaleAge(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef panel = identityPose(0.0f, 0.0f, -0.45f);
    PaletteHit hit;
    Vec3 nearOrigin = { 0.0f, 0.0f, -0.23f }; // 22 cm -> near ray
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab0 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab0Pt = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTab0) * PALETTE_H_M, -0.45f };

    // 1. Seed near-ray lookback on Tab 0 at t=1000 ms, then leave panel -> ring MUST clear!
    paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(tab0Pt, nearOrigin)),
                       0xF, 0.016f, MS(1000), &hit);
    CHECK(st.lookbackCount == 1);
    Vec3 farMiss = { 0.80f, 0.0f, -0.45f };
    paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(farMiss, nearOrigin)),
                       0xF, 0.016f, MS(1020), &hit);
    CHECK(st.lookbackCount == 0);

    // 2. Stale sample > 120 ms old MUST be ignored by paletteLookbackSample!
    paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(tab0Pt, nearOrigin)),
                       0xF, 0.016f, MS(2000), &hit);
    CHECK(st.lookbackCount == 1);
    float outPx = 0.0f, outPy = 0.0f;
    // Query 200 ms later (> 120 ms max age): stale sample at 2000 ms MUST NOT pull fallback (800, 500)!
    paletteLookbackSample(&st, MS(2200), PALETTE_NEAR_LOOKBACK_NS, 800.0f, 500.0f, &outPx, &outPy);
    CHECK_NEAR(outPx, 800.0f, 1e-3f);
    CHECK_NEAR(outPy, 500.0f, 1e-3f);
    // Query 70 ms later (<= 120 ms max age): fresh sample IS returned!
    paletteLookbackSample(&st, MS(2070), PALETTE_NEAR_LOOKBACK_NS, 800.0f, 500.0f, &outPx, &outPy);
    CHECK_NEAR(outPx, PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f, 2.0f);

    // 3. Far-ray sample cleared upon entering near-ray mode!
    paletteInit(&st);
    Vec3 farOrigin = { 0.0f, 0.0f, 0.15f }; // 60 cm -> far mode
    paletteNearRayStep(&st, panel, aimToward(farOrigin, vecSub(tab0Pt, farOrigin)),
                       0xF, 0.016f, MS(3000), &hit);
    CHECK(st.nearRayActive == 0 && st.lookbackCount == 1);
    // Enter near ray at Tab 2 -> old Tab 0 sample cleared on near-ray entry!
    float uTab2 = (PALETTE_TAB2_X + PALETTE_TAB2_W * 0.5f) / (float)PALETTE_TEX_W;
    Vec3 tab2Pt = { (uTab2 - 0.5f) * PALETTE_W_M, (0.5f - vTab0) * PALETTE_H_M, -0.45f };
    paletteNearRayStep(&st, panel, aimToward(nearOrigin, vecSub(tab2Pt, nearOrigin)),
                       0xF, 0.016f, MS(3020), &hit);
    CHECK(st.nearRayActive == 1 && st.lookbackCount == 1);
    paletteLookbackSample(&st, MS(3030), PALETTE_NEAR_LOOKBACK_NS, 0.0f, 0.0f, &outPx, &outPy);
    CHECK_NEAR(outPx, PALETTE_TAB2_X + PALETTE_TAB2_W * 0.5f, 3.0f);

    // 4. Poke uses isolated pokeLookbackRing and NEVER pollutes near-ray lookbackRing!
    paletteSetDebugHandPoke(&st, 1);
    int pEdge = 0, rEdge = 0;
    Vec3 pokeHover = { -0.08f, -0.05f, -0.43f };
    CHECK(palettePokeStep(&st, panel, pokeHover, 1, 0xF, 0, 0, MS(3040), &hit, &pEdge, &rEdge) == 1);
    CHECK(st.pokeLookbackCount == 1);
    CHECK(st.lookbackCount == 1); // untouched!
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

    // Pinned palette: right hand (opH = 1, candidate 0) points AWAY at video while left hand
    // (palH = 0, candidate 1) aims steadily in near-ray mode at Tab 1!
    Vec3 nearLeft = { -0.05f, 0.0f, -0.23f }; // 22 cm from panel -> near ray
    Vec3 farRight = { 0.20f, 0.0f, -0.10f };
    Vec3 videoPt = { 0.80f, 0.40f, -2.50f }; // completely off palette
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.45f };

    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.activeRowMask = 0xF;
    pin.dt = 0.02f;
    pin.pressOn = 0.65f;
    pin.pressOff = 0.35f;
    pin.canPoint[0] = 1;
    pin.canPoint[1] = 1;
    pin.aimValid[0] = 1;
    pin.aimValid[1] = 1;
    pin.aimPoses[1] = aimToward(farRight, vecSub(videoPt, farRight)); // right hand misses!
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab1Pt, nearLeft));  // left hand hits Tab 1!
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;

    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1200 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
        CHECK(pout.claimed == 1);
        CHECK(pout.claimedHand == 0);
        CHECK(pout.nearRayActive == 1);
        CHECK(st.nearFilterPx.valid == 1); // NOT wiped by right hand miss!
    }
    CHECK(st.lookbackCount >= 5); // lookback accumulated cleanly!

    // Dip left hand on press frame -> 60 ms lookback STILL resolves Tab 1!
    float vRow0Top = (PALETTE_ROW_Y0 + 30.0f) / (float)PALETTE_TEX_H;
    Vec3 dippedPt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vRow0Top) * PALETTE_H_M, -0.45f };
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(dippedPt, nearLeft));
    pin.triggerDown[0] = 1;
    pin.triggerEdge[0] = 1;
    pin.nowNs = MS(1320);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.pressLockActive == 1);
    CHECK(st.pressLockZone == PALETTE_HIT_TAB);
    CHECK(st.pressLockIndex == 1);
    CHECK(st.pressLockHand == 0);

    // Even if right hand briefly points onto Row 3 while left hand holds pressLock, left stays sticky!
    float vRow3 = (PALETTE_ROW_Y0 + 3.5f * PALETTE_ROW_H) / (float)PALETTE_TEX_H;
    Vec3 row3Pt = { 0.0f, (0.5f - vRow3) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(nearLeft, vecSub(row3Pt, nearLeft));
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab1Pt, nearLeft));
    pin.triggerEdge[0] = 0;
    pin.triggerDown[0] = 0; // release on Tab 1 -> commits Tab 1 cleanly!
    pin.nowNs = MS(1340);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.claimedHand == 0);
    CHECK(pout.clickState == 1);
    CHECK(pout.clickPx >= PALETTE_TAB1_X && pout.clickPx <= PALETTE_TAB1_X + PALETTE_TAB1_W);

    // S10 Q3: Switching active pointing ray from Hand 0 (aimed at Tab 0 on left) to Hand 1
    // (aimed at Tab 3 on right) MUST reset the 1-Euro cursor filter and lookback ring so
    // Hand 1's very first frame lands directly on Tab 3 with zero pull from Hand 0's Tab 0!
    float uTab0 = (PALETTE_TAB0_X + PALETTE_TAB0_W * 0.5f) / (float)PALETTE_TEX_W;
    float uTab3 = (PALETTE_TAB3_X + PALETTE_TAB3_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTabs = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab0Pt = { (uTab0 - 0.5f) * PALETTE_W_M, (0.5f - vTabs) * PALETTE_H_M, -0.45f };
    Vec3 tab3Pt = { (uTab3 - 0.5f) * PALETTE_W_M, (0.5f - vTabs) * PALETTE_H_M, -0.45f };
    pin.aimPoses[1] = aimToward(farRight, vecSub(videoPt, farRight)); // right misses
    pin.aimPoses[0] = aimToward(nearLeft, vecSub(tab0Pt, nearLeft));  // left settles on Tab 0
    for (int i = 0; i < 6; i++) {
        pin.nowNs = MS(1500 + i * 20);
        paletteGluePostStep(&st, &pin, &pout);
    }
    CHECK(st.activeRaySrc == 0);
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 0);
    CHECK(st.lookbackCount >= 5);

    // Next frame: Hand 0 leaves palette and Hand 1 aims directly at Tab 3 in near-ray mode!
    Vec3 nearRight = { 0.08f, 0.0f, -0.23f };
    pin.aimPoses[0] = aimToward(farRight, vecSub(videoPt, farRight)); // left misses
    pin.aimPoses[1] = aimToward(nearRight, vecSub(tab3Pt, nearRight)); // right hits Tab 3
    pin.nowNs = MS(1640);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(st.activeRaySrc == 1);
    CHECK(pout.claimedHand == 1);
    CHECK(st.lookbackCount == 1); // old Hand 0 lookback cleared on hand switch!
    CHECK(pout.hit.zone == PALETTE_HIT_TAB && pout.hit.index == 3);
    float tab3CenterPx = PALETTE_TAB3_X + PALETTE_TAB3_W * 0.5f;
    CHECK_NEAR(pout.hit.px, tab3CenterPx, 6.0f); // zero 1-Euro lag pull from Tab 0!
}

static void testQ4Q5Q6Q7Q8LifecyclePostFadeMenuHeadSmoothAndBeamTipFade(void) {
    PaletteState st;
    paletteInit(&st);
    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    Vec3 headPos = { 0.0f, 0.0f, 0.0f };
    XrPosef raised = raisedLeftGripPose();
    PaletteRenderPose rp;

    // Q4 + S10: Drive playback-start cooldown through the actual cross-thread mailbox path
    // (paletteMailboxPostPlaybackStart -> paletteMailboxDrain -> paletteRaiseStep), NOT direct call!
    PalettePlaybackMailbox mailbox;
    memset(&mailbox, 0, sizeof(mailbox));
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    paletteMailboxPostPlaybackStart(&mailbox);
    CHECK(paletteMailboxDrain(&mailbox, &st, MS(1000)) == 1);
    CHECK(paletteMailboxDrain(&mailbox, &st, MS(1010)) == 0); // drained once
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    paletteClose(&st, MS(2500));
    // Episode 2 starts at 10000 ms via mailbox -> blocked until 11000 ms!
    paletteMailboxPostPlaybackStart(&mailbox);
    CHECK(paletteMailboxDrain(&mailbox, &st, MS(10000)) == 1);
    rin.nowNs = MS(10500);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(10900);
    CHECK(paletteRaiseStep(&st, &rin) == 0);
    CHECK(st.open == 0);
    rin.nowNs = MS(11000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(11250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);

    // Q5 + Q6: When open==1 (shownByRaise==0) and wrist turns > 50 deg -> visually culled & fading out:
    //   - Q6: paletteIsHandLogicallyShown returns 0 IMMEDIATELY even while rp.visible == 1!
    //   - Q5: Post-fade click guard swallows trigger click over last pose EVEN THOUGH st.open == 1!
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(20000));
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(20200), 1, &rp);
    CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);
    CHECK(paletteIsHandLogicallyShown(&st) == 1);

    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef flippedGrip = raised;
    flippedGrip.orientation = axisAngleQuat(up, (float)M_PI);
    paletteStepPoseAndFade(&st, head, flippedGrip, 1, 1, 0, 0, 0.016f, MS(20250), 1, &rp);
    CHECK(st.open == 1);             // still open==1!
    CHECK(rp.visible == 1);          // still mid fade-out alpha > 0!
    CHECK(rp.inputAllowed == 0);     // input stopped immediately
    CHECK(rp.postFadeClickGuard == 1);
    CHECK(paletteIsHandLogicallyShown(&st) == 0); // Q6: logically NOT shown!

    // Q5: Trigger click over last palette pose MUST be swallowed even though st.open == 1!
    PalettePostGlueIn pin;
    PalettePostGlueOut pout;
    memset(&pin, 0, sizeof(pin));
    pin.headPose = head;
    pin.nowNs = MS(20300);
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

    // Q6: Menu short press using paletteIsHandLogicallyShown opens pinned in front (instead of pinning fading hand!)
    paletteHandleMenuShortPress(&st, head, paletteIsHandLogicallyShown(&st), 0, MS(20320));
    CHECK(st.open == 1 && st.pinned == 1);
    float dropRad = PALETTE_PIN_DROP_DEG * (float)M_PI / 180.0f;
    CHECK_NEAR(st.pinnedPose.position.z, -PALETTE_PIN_DIST_M * cosf(dropRad), 1e-3f);

    // Q7a: Tab click & Pin click MUST NOT set valueEditHint (restrict paletteMarkEdited to value changes!)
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
    pin.nowNs = MS(30100);
    pin.canPoint[1] = 1;
    pin.aimValid[1] = 1;
    float uTab1 = (PALETTE_TAB1_X + PALETTE_TAB1_W * 0.5f) / (float)PALETTE_TEX_W;
    float vTab1 = (PALETTE_TAB_Y + PALETTE_TAB_H * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 tab1Pt = { (uTab1 - 0.5f) * PALETTE_W_M, (0.5f - vTab1) * PALETTE_H_M, -0.50f };
    pin.aimPoses[1] = aimToward(headPos, tab1Pt);
    pin.triggerDown[1] = 1;
    pin.triggerEdge[1] = 1;
    pin.dragHand = -1;
    pin.sliderHand = -1;
    pin.renderPose = rp;
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.clickState == 1);
    CHECK(pout.valueEditHint == 0); // Tab click -> NOT a value edit!

    // Pin click -> NOT a value edit!
    float uPin = (PALETTE_PIN_X + PALETTE_PIN_SIZE * 0.5f) / (float)PALETTE_TEX_W;
    float vPin = (PALETTE_PIN_Y + PALETTE_PIN_SIZE * 0.5f) / (float)PALETTE_TEX_H;
    Vec3 pinPt = { (uPin - 0.5f) * PALETTE_W_M, (0.5f - vPin) * PALETTE_H_M, -0.50f };
    pin.aimPoses[1] = aimToward(headPos, pinPt);
    pin.nowNs = MS(30200);
    paletteGluePostStep(&st, &pin, &pout);
    CHECK(pout.valueEditHint == 0);

    // Q7b: Head turn rate smoothed over 150 ms:
    //  - Single 11 ms frame jitter spike (~1 deg = 90 deg/s instantaneous!) does NOT break dwell!
    //  - Sustained 80 deg/s rotation over 150 ms DOES block raise enter!
    paletteInit(&st);
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.headWorldOrientValid = 1;
    rin.headWorldOrient = head.orientation;
    rin.gripPose = raised;
    rin.gripValid = 1;
    rin.gripTracked = 1;
    for (int i = 0; i <= 25; i++) {
        rin.nowNs = MS(40000 + i * 11);
        // Inject a 1-frame 1.0 deg jitter spike at frame 10 (~91 deg/s raw 1-frame derivative!)
        if (i == 10) {
            rin.headWorldOrient = axisAngleQuat(up, 1.0f * (float)M_PI / 180.0f);
        }
        else {
            rin.headWorldOrient = head.orientation;
        }
        paletteRaiseStep(&st, &rin);
    }
    CHECK(st.open == 1); // 150 ms smoothing absorbed the single-frame jitter spike!

    // Sustained 80 deg/s world head turn over 300 ms -> blocks enter!
    paletteInit(&st);
    for (int i = 0; i <= 20; i++) {
        rin.nowNs = MS(50000 + i * 20);
        float angleDeg = (float)(i * 20) * 0.080f; // 80 deg/s
        rin.headWorldOrient = axisAngleQuat(up, angleDeg * (float)M_PI / 180.0f);
        paletteRaiseStep(&st, &rin);
    }
    CHECK(st.open == 0);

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
          == PALETTE_TRACK_MODE_VALID_ONLY); // logs once
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&st.gripTrackLatch, 0, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE); // never re-logs on subsequent frames
    CHECK(v == 1 && t == 1);

    // Raise-to-show MUST fire on this valid-only runtime!
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;
    rin.gripValid = v;
    rin.gripTracked = t;
    rin.nowNs = MS(2000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(2250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1);

    // And a menu-opened palette stays open past 500 ms on this valid-only runtime!
    paletteInit(&st);
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(3000));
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

    // Mode 2: Runtime reports TRACKED on Hand 0 -> latches Hand 0, logs once, then occlusion
    // (VALID-only) classifies as tracked=0! Hand 1 stays independent until it sees TRACKED.
    PaletteTrackingLatch latch;
    paletteTrackingLatchReset(&latch);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_TRACKED_BIT);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    // Hand 0 occluded -> VALID without TRACKED -> tracked=0!
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 0, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(v == 1 && t == 0);
    // Hand 1 never saw TRACKED -> still treated as tracked=1 in VALID-only mode!
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_VALID_ONLY);
    CHECK(v == 1 && t == 1);
    // Hand 1 later receives TRACKED -> upgrades mode and logs once!
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, fullTracked, &v, &t)
          == PALETTE_TRACK_MODE_TRACKED_BIT);
    CHECK(v == 1 && t == 1);
    CHECK(paletteClassifyLocationFlagsForHand(&latch, 1, validOnly, &v, &t)
          == PALETTE_TRACK_MODE_NONE);
    CHECK(v == 1 && t == 0);
}

// M4: With raise-to-show OFF (or shownByRaise==0), 400 ms valid-but-untracked hides (culls)
// without calling paletteClose, and restores immediately when tracking returns!
static void testM4RaiseOffMenuOpenedCullsOnTrackingLossAndRestores(void) {
    PaletteState st;
    paletteInit(&st);
    paletteSetRaiseToShow(&st, 0); // raise-to-show OFF!

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    PaletteRenderPose rp;
    PaletteRaiseIn rin;
    memset(&rin, 0, sizeof(rin));
    rin.headPose = head;
    rin.gripPose = raised;

    // Open via ≡ menu -> st.open == 1, st.shownByRaise == 0
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(1000));
    CHECK(st.open == 1 && st.shownByRaise == 0);
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(1200);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1200), 1, &rp);
    CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);

    // 400 ms of valid-but-untracked (IMU extrapolation):
    // - At 200 ms (< 300 ms): frozen visible & inputAllowed
    // - At 400 ms (>= 300 ms): hidden/culled (rp.inputAllowed == 0, fades to visible == 0)
    //   BUT st.open MUST STAY 1 (never closed by paletteClose)!
    rin.gripValid = 1;
    rin.gripTracked = 0;
    for (int ms = 1250; ms <= 1650; ms += 50) {
        rin.nowNs = MS(ms);
        paletteRaiseStep(&st, &rin);
        paletteStepPoseAndFade(&st, head, raised, 1, 0, 0, 0, 0.05f, MS(ms), 1, &rp);
        if (ms == 1450) { // 200 ms lost -> still frozen!
            CHECK(st.open == 1 && rp.visible == 1 && rp.inputAllowed == 1);
        }
    }
    CHECK(st.open == 1); // MUST NOT have called paletteClose!
    CHECK(rp.inputAllowed == 0);
    // Advance another 160 ms while still untracked -> fade-out completes -> rp.visible == 0 (hidden)
    rin.nowNs = MS(1850);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 1, 0, 0, 0, 0.05f, MS(1850), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 0 && rp.inputAllowed == 0);

    // Tracking returns -> palette IMMEDIATELY begins fading back in & restores without raise dwell!
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(1900);
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(1900), 1, &rp);
    CHECK(st.open == 1 && st.fadeTarget == 1);
    rin.nowNs = MS(2060); // 160 ms fade-in completes -> fully visible & interactive!
    paletteRaiseStep(&st, &rin);
    paletteStepPoseAndFade(&st, head, raised, 1, 1, 0, 0, 0.016f, MS(2060), 1, &rp);
    CHECK(st.open == 1);
    CHECK(rp.visible == 1 && rp.inputAllowed == 1);

    // Contrast: raise-to-show ON & raise-shown palette STILL closes after 300 ms tracking loss
    paletteInit(&st);
    rin.gripValid = 1;
    rin.gripTracked = 1;
    rin.nowNs = MS(5000);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(5250);
    CHECK(paletteRaiseStep(&st, &rin) == 1);
    CHECK(st.open == 1 && st.shownByRaise == 1);
    rin.gripTracked = 0;
    rin.nowNs = MS(5300);
    paletteRaiseStep(&st, &rin);
    rin.nowNs = MS(5700); // 400 ms lost -> raise-shown closes so it returns via dwell
    paletteRaiseStep(&st, &rin);
    CHECK(st.open == 0);
}

// N3: With raise-to-show OFF, opening pinned via bar -> unpinning to raised hand -> lowering hand
// MUST close via geometry exit dwell (open=0, visible=0, no hand suppression), AND as defence,
// paletteShouldSuppressHand must never return 1 while the palette is hidden (e.g. M4 tracking loss).
static void testN3RaiseOffUnpinLowerHandClosesAndNoInvisibleSuppression(void) {
    PaletteState st;
    PaletteSuppressLatch latch;
    paletteInit(&st);
    paletteSuppressLatchReset(&latch);
    paletteSetRaiseToShow(&st, 0); // raise-to-show OFF!

    XrPosef head = identityPose(0.0f, 0.0f, 0.0f);
    XrPosef raised = raisedLeftGripPose();
    Vec3 rightAxis = { 1.0f, 0.0f, 0.0f };
    XrPosef lowered = identityPose(-0.22f, -0.55f, -0.35f);
    lowered.orientation = axisAngleQuat(rightAxis, -90.0f * (float)M_PI / 180.0f);

    PalettePreGlueIn in;
    PalettePreGlueOut out;
    memset(&in, 0, sizeof(in));
    in.headPose = head;
    in.gripPose = raised;
    in.gripValid = 1;
    in.gripTracked = 1;
    in.colorScaleSupported = 1;
    in.dt = 0.016f;
    in.pressOff = 0.35f;

    // 1. 「调整」 opens pinned -> mount hand NOT suppressed
    in.nowNs = MS(1000);
    in.barOpenRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    in.barOpenRequested = 0;
    CHECK(st.open == 1 && st.pinned == 1);
    CHECK(out.suppressRay[0] == 0);

    // 2. Tap 图钉 -> unpins and flies to raised hand over 200 ms
    in.nowNs = MS(1200);
    in.pinToggleRequested = 1;
    paletteGluePreStep(&st, &latch, &in, &out);
    in.pinToggleRequested = 0;
    CHECK(st.open == 1 && st.pinned == 0 && st.animMode == PALETTE_ANIM_TO_HAND);
    for (int ms = 1250; ms <= 1450; ms += 50) {
        in.nowNs = MS(ms);
        in.dt = 0.05f;
        paletteGluePreStep(&st, &latch, &in, &out);
    }
    CHECK(st.open == 1 && st.pinned == 0 && st.animMode == PALETTE_ANIM_NONE);
    CHECK(out.renderPose.visible == 1 && out.renderPose.inputAllowed == 1);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 1);
    CHECK(out.suppressRay[0] == 1);

    // 3. Lower hand -> angle cull hides it immediately, and after 400 ms geometry exit dwell
    //    it MUST close (open=0) with zero hand suppression!
    in.gripPose = lowered;
    for (int ms = 1500; ms <= 2200; ms += 50) {
        in.nowNs = MS(ms);
        in.dt = 0.05f;
        paletteGluePreStep(&st, &latch, &in, &out);
        if (!out.renderPose.visible) {
            CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);
            CHECK(out.suppressRay[0] == 0);
        }
    }
    CHECK(st.open == 0);
    CHECK(out.renderPose.visible == 0);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0);
    CHECK(out.suppressRay[0] == 0);

    // 4. Defence-in-depth: M4 tracking-loss hidden state (raise-to-show OFF, menu-opened,
    //    open=1, visible=0 after 300 ms freeze + 250 ms fade-out) MUST NOT suppress mount hand!
    paletteInit(&st);
    paletteSuppressLatchReset(&latch);
    paletteSetRaiseToShow(&st, 0);
    paletteOpenFromMenu(&st, head, raised, 1, 0, MS(5000));
    in.gripPose = raised;
    in.gripValid = 1;
    in.gripTracked = 1;
    in.nowNs = MS(5200);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 1 && out.renderPose.visible == 1 && out.suppressRay[0] == 1);

    in.gripTracked = 0; // tracking lost (> 300 ms freeze + 250 ms fade)
    for (int ms = 5250; ms <= 5900; ms += 50) {
        in.nowNs = MS(ms);
        paletteGluePreStep(&st, &latch, &in, &out);
    }
    CHECK(st.open == 1); // M4: still open so tracking return restores immediately
    CHECK(out.renderPose.visible == 0);
    CHECK(paletteShouldSuppressHand(&st, 0, 0) == 0); // N3 defence: invisible => NEVER suppress!
    CHECK(out.suppressRay[0] == 0);

    // Tracking returns -> visible again and mount hand suppressed again
    in.gripTracked = 1;
    in.nowNs = MS(6000);
    paletteGluePreStep(&st, &latch, &in, &out);
    in.nowNs = MS(6160);
    paletteGluePreStep(&st, &latch, &in, &out);
    CHECK(st.open == 1 && out.renderPose.visible == 1);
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

int main(void) {
    testHandMountPoseAndRightHandMirror();
    testAngleCullAndFade();
    testPinUnpinFlyBackAndReopenCone();
    testDeadzoneAndHoverHysteresis();
    testHandSuppressionAndDragging();
    testScreenAdjustDimmingAndLayerPredicate();
    testDimmerDepthGatingAndStereoAspect();
    testSuppressReleaseLatchNoPhantomEdge();
    testPaletteGluePostAndStickMirror();
    testRaiseToShowHysteresisDwellSteadyAndSuppressions();
    testNearRayFilterLookbackReleaseLockSnapBandAndHaptics();
    testMenuShortLongLeftHandDiscoveryAndPoke();
    testP1P2HandTrackingDefaultPinnedAndDebugGatedPokePinchSwallow();
    testP3TrackingLossFreezeDuringSliderDragAndAllShownStates();
    testP4TrackedVsValidAtStateMachineLevel();
    testQ1FlyBackToRaisedHandAndThresholdOscillationNoFlicker();
    testQ2LookbackRingClearOnEntryExitPokeIsolationAndStaleAge();
    testQ3TwoRayPinnedNoStateCorruption();
    testQ4Q5Q6Q7Q8LifecyclePostFadeMenuHeadSmoothAndBeamTipFade();
    testM3PerHandTrackingLatchBothModesAndLogOnce();
    testM4RaiseOffMenuOpenedCullsOnTrackingLossAndRestores();
    testN3RaiseOffUnpinLowerHandClosesAndNoInvisibleSuppression();
    testS9NearBeamOrientationIndependent();
    return checksDone("xr_palette");
}
