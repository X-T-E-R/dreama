// Comprehensive host-side unit tests for G1:
// - Screen size/distance/inches & continuous curvature math (ux-spec.md §6.12)
// - Coaxial curved strip geometry & TransportBar hit test
// - Grip sphere drag distance invariance
// - §6.5 composition layer budget verification
// - Exhaustive table-driven coverage of every cell & all 12 rules of ux-spec.md §6.4
#include <math.h>
#include <string.h>

#include "check.h"
#include "xr_screen_ctrl.h"

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

#define MS(x) ((int64_t)(x) * 1000000LL)

static ScreenInputFrame baseFrame(int64_t nowNs, float dt) {
    ScreenInputFrame f;
    memset(&f, 0, sizeof(f));
    f.nowNs = nowNs;
    f.dt = dt;
    f.target = SCREEN_TARGET_SCREEN;
    f.triggerAdjustEnabled = 1;
    f.aimDir.x = 0.0f;
    f.aimDir.y = 0.0f;
    f.aimDir.z = -1.0f;
    f.headRight.x = 1.0f;
    f.headForward.z = -1.0f;
    f.curFovDeg = 50.0f;
    f.curDistM = 3.0f;
    return f;
}

// Lets a stick adjust that was just let go of glide to rest: frames of f->dt with the trigger /
// grip as the test left them. Returns how many frames saved it, counting the one already in
// res (one is right: on the frame it comes to rest), or -1 if it never came to rest.
static int glideToRest(ScreenInputState* st, ScreenInputFrame* f, ScreenInputResult* res) {
    int saves = res->adjustSaved ? 1 : 0;
    float dt = f->dt > 0.0f ? f->dt : 1.0f / 72.0f;
    for (int i = 0; i < 2000 && res->adjustGliding; i++) {
        f->nowNs += (int64_t)(dt * 1e9f);
        f->dt = dt;
        screenInputStep(st, f, res);
        if (res->adjustSaved) {
            saves++;
        }
    }
    return res->adjustGliding ? -1 : saves;
}

// How far the stick moves an axis in t seconds of holding it at rate cmd from rest: the ramp
// (SCREEN_ADJUST_RAMP_TAU_S) leaves it rate x tau behind the instant response
static float rampTravel(float cmd, float t) {
    return cmd * (t - SCREEN_ADJUST_RAMP_TAU_S * (1.0f - expf(-t / SCREEN_ADJUST_RAMP_TAU_S)));
}

static void testInchesAndNorms(void) {
    // Exact spec §6.12 worked examples
    CHECK(screenDiagonalInches(50.0f, 3.0f) == 126);
    CHECK(screenDiagonalInches(50.0f, 3.4f) == 143);
    CHECK(screenDiagonalInches(62.0f, 3.0f) == 163);

    // Preset indices match 40 / 50 / 62 / 80 deg
    CHECK(screenSizePresetIndex(40.0f) == SCREEN_PRESET_SMALL);
    CHECK(screenSizePresetIndex(50.0f) == SCREEN_PRESET_MEDIUM);
    CHECK(screenSizePresetIndex(62.0f) == SCREEN_PRESET_LARGE);
    CHECK(screenSizePresetIndex(80.0f) == SCREEN_PRESET_GIANT);
    CHECK(screenSizePresetIndex(54.0f) == SCREEN_PRESET_NONE);

    // Log distance scale (C2: 0.5..40 m) and linear size scale (30..90 deg) endpoints & detents
    CHECK_NEAR(screenDistNorm(0.5f), 0.0f, 1e-5);
    CHECK_NEAR(screenDistNorm(40.0f), 1.0f, 1e-5);
    CHECK_NEAR(screenDistNorm(sqrtf(0.5f * 40.0f)), 0.5f, 1e-5); // geometric midpoint of 0.5..40
    CHECK_NEAR(screenDistNorm(SCREEN_DIST_COMFORT_M), logf(2.4f) / logf(80.0f), 1e-5); // 0.1998
    CHECK_NEAR(screenDistNorm(SCREEN_GIANT_DIST_M), logf(60.0f) / logf(80.0f), 1e-5); // 0.934
    CHECK_NEAR(screenSizeNorm(30.0f), 0.0f, 1e-5);
    CHECK_NEAR(screenSizeNorm(60.0f), 0.5f, 1e-5);
    CHECK_NEAR(screenSizeNorm(90.0f), 1.0f, 1e-5);

    // Curvature 5% quantization
    CHECK_NEAR(screenQuantizeCurve(0.0f), 0.0f, 1e-5);
    CHECK_NEAR(screenQuantizeCurve(0.02f), 0.0f, 1e-5);
    CHECK_NEAR(screenQuantizeCurve(0.03f), 0.05f, 1e-5);
    CHECK_NEAR(screenQuantizeCurve(0.47f), 0.45f, 1e-5);
    CHECK_NEAR(screenQuantizeCurve(0.48f), 0.50f, 1e-5);
    CHECK_NEAR(screenQuantizeCurve(1.0f), 1.0f, 1e-5);
}

static void testCurvatureFormulaAndAngularInvariance(void) {
    // R = D / c, flat when c <= 0.005
    CHECK_NEAR(screenCurvatureRadius(3.0f, 0.0f), 0.0f, 1e-5);
    CHECK_NEAR(screenCurvatureRadius(3.0f, 0.004f), 0.0f, 1e-5);
    CHECK_NEAR(screenCurvatureRadius(3.0f, 1.0f), 3.0f, 1e-4);
    CHECK_NEAR(screenCurvatureRadius(3.0f, 0.5f), 6.0f, 1e-4);
    CHECK_NEAR(screenCurvatureRadius(4.0f, 0.25f), 16.0f, 1e-4);
    CHECK_NEAR(screenCurvatureRadius(3.0f, 0.05f), 60.0f, 1e-3);

    // At c = 1 (R = D), arc length equals D * fov_rad
    float arc1 = screenCurvedArcWidth(60.0f, 3.0f, 1.0f);
    CHECK_NEAR(arc1, 3.0f * (float)M_PI / 3.0f, 1e-3);

    // Angular width invariance across all combinations of FOV, distance, curvature
    const float fovs[] = { 30.0f, 40.0f, 50.0f, 62.0f, 80.0f, 90.0f };
    const float dists[] = { 2.0f, 3.0f, 5.0f, 8.0f };
    const float curves[] = { 0.0f, 0.05f, 0.25f, 0.5f, 0.75f, 1.0f };
    for (int fi = 0; fi < 6; fi++) {
        for (int di = 0; di < 4; di++) {
            for (int ci = 0; ci < 6; ci++) {
                float fov = fovs[fi];
                float d = dists[di];
                float c = curves[ci];
                int curved = c > SCREEN_CURVE_EPS;
                float r = screenCurvatureRadius(d, c);
                float w = screenCurvedArcWidth(fov, d, c);
                float back = screenFovFromPlacement(w, d, r, curved);
                CHECK_NEAR(back, fov, 0.02);
            }
        }
    }

    // Unified screenPlacementForFov (R1: strictly matches main's 30..90 deg & 16 m PC streaming bounds):
    // 2 m, 100% curvature, oversized target FOV clamps to 90 deg (never wraps 229 deg!)
    float w2, r2;
    screenPlacementForFov(160.0f, 2.0f, 1.0f, 1, &w2, &r2);
    CHECK_NEAR(r2, 2.0f, 1e-4);
    CHECK_NEAR(cylinderAngle(w2, r2), 90.0f * (float)M_PI / 180.0f, 1e-3); // exact 90 deg arc
    CHECK_NEAR(screenFovFromPlacement(w2, 2.0f, r2, 1), 90.0f, 0.05);

    // Local-playback placement helper (C2) allows distance-pushed 12..110 deg angular width:
    float w2Local, r2Local;
    screenPlacementForLocal(160.0f, 2.0f, 1.0f, 1, &w2Local, &r2Local);
    CHECK_NEAR(r2Local, 2.0f, 1e-4);
    CHECK_NEAR(cylinderAngle(w2Local, r2Local), 110.0f * (float)M_PI / 180.0f, 1e-3);
    CHECK_NEAR(screenFovFromPlacement(w2Local, 2.0f, r2Local, 1), 110.0f, 0.05);

    // 8 m @ 62 deg and 90 deg flat are NEVER truncated to 8 m (SCREEN_MAX_WIDTH = 16 m)
    float w8_62, r8_62, w8_90, r8_90;
    screenPlacementForFov(62.0f, 8.0f, 0.0f, 1, &w8_62, &r8_62);
    CHECK_NEAR(w8_62, screenFlatWidth(62.0f, 8.0f), 1e-3);
    CHECK(w8_62 > 9.5f && w8_62 <= SCREEN_MAX_WIDTH);
    screenPlacementForFov(90.0f, 8.0f, 0.0f, 1, &w8_90, &r8_90);
    CHECK_NEAR(w8_90, 16.0f, 1e-3);

    // Legacy pose migration (Review #9):
    // Old formula stored R = D * (1 + 3*(1-c)) = 7.95 m at D=3 m, c=0.45, W=3.0 m.
    // Migrating recomputes R = D/c = 6.667 m while preserving exact angular FOV.
    XrPosef legacyPose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    float oldR = 3.0f * (1.0f + 3.0f * (1.0f - 0.45f));
    float oldW = 3.0f;
    float oldFov = screenFovFromPlacement(oldW, 3.0f, oldR, 1);
    float migW = 0.0f, migR = 0.0f;
    screenMigratePoseGeometry(legacyPose, origin, oldW, oldR, 0.45f, 1, &migW, &migR);
    CHECK_NEAR(migR, 3.0f / 0.45f, 1e-3);
    CHECK_NEAR(screenFovFromPlacement(migW, 3.0f, migR, 1), oldFov, 0.05);
    // Already-migrated pose is stable (idempotent)
    float migW2 = 0.0f, migR2 = 0.0f;
    screenMigratePoseGeometry(legacyPose, origin, migW, migR, 0.45f, 1, &migW2, &migR2);
    CHECK_NEAR(migW2, migW, 1e-4);
    CHECK_NEAR(migR2, migR, 1e-4);

    // Unified viewer distance reference (Review #10): non-origin head position
    XrPosef offPose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.3f, 0.2f, -3.5f } };
    Vec3 leanedHead = { 0.3f, 0.2f, -0.5f };
    CHECK_NEAR(screenDistanceFrom(offPose, leanedHead), 3.0f, 1e-4);

    // Exact §6.12 readout dimensions fit inside toast swapchain (Review #12)
    CHECK(READOUT_TEX_W == 960 && READOUT_TEX_H == 112);
    CHECK(READOUT_TEX_W <= TOAST_TEX_W && READOUT_TEX_H <= TOAST_TEX_H);
    CHECK_NEAR(SCREEN_READOUT_FOV_W_DEG, 24.0f, 1e-5);
    CHECK_NEAR(SCREEN_READOUT_FOV_H_DEG, 2.8f, 1e-5);
}

static void testCurvedTransportStripAndHit(void) {
    XrPosef screen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    float fov = 62.0f;
    float d = 3.0f;
    float c = 0.5f;
    float r = screenCurvatureRadius(d, c);
    float w = screenCurvedArcWidth(fov, d, c);
    float videoAspect = 16.0f / 9.0f;
    float h = w / videoAspect;
    float texAspect = (float)TRANSPORT_WIDTH / (float)TRANSPORT_HEIGHT;

    CurvedStrip strip;
    CHECK(screenCurvedStrip(screen, w, h, r, TRANSPORT_MARGIN_FRAC, texAspect,
                            TRANSPORT_PROUD_M, &strip) == 1);
    // Coaxial with video cylinder, proud by 1.2 cm toward viewer
    CHECK_NEAR(strip.radius, r - TRANSPORT_PROUD_M, 1e-5);
    CHECK_NEAR(strip.axisPose.position.z, screen.position.z + r, 1e-5);
    CHECK_NEAR(strip.axisPose.position.x, 0.0f, 1e-5);
    CHECK(strip.axisPose.position.y < 0.0f);
    CHECK_NEAR(strip.centralAngle, (1.0f - 2.0f * TRANSPORT_MARGIN_FRAC) * cylinderAngle(w, r),
               1e-4);
    CHECK_NEAR(strip.aspectRatio, texAspect, 1e-5);

    // Chord z offset is 0 at 0 angle and positive for curved half-angle
    CHECK_NEAR(screenCurvedChordZ(r, 0.0f), 0.0f, 1e-5);
    CHECK_NEAR(screenCurvedChordZ(3.0f, (float)M_PI / 3.0f), 1.5f, 1e-4);

    // TransportBar hit test matches Java bounds
    CHECK(screenTransportBarHit(0.5f, 0.90f, videoAspect) == 1);
    CHECK(screenTransportBarHit(0.01f, 0.90f, videoAspect) == 0);  // left margin
    CHECK(screenTransportBarHit(0.99f, 0.90f, videoAspect) == 0);  // right margin
    CHECK(screenTransportBarHit(0.5f, 0.50f, videoAspect) == 0);   // screen center
    CHECK(screenTransportBarHit(0.5f, 0.10f, videoAspect) == 0);   // screen top
}

static void testSphereDragPreservesDistance(void) {
    XrPosef screen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.5f } };
    XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.2f, -0.2f, -0.3f } };
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    XrPosef curAim = grabAim;
    curAim.orientation = axisAngleQuat(up, 0.45f);
    Vec3 head = { 0.0f, 0.0f, 0.0f };

    XrPosef moved = screenSphereDrag(screen, grabAim, curAim, head, 0.0f, 0.0f);
    float dist = sqrtf(moved.position.x * moved.position.x
                       + moved.position.y * moved.position.y
                       + moved.position.z * moved.position.z);
    CHECK_NEAR(dist, 3.5f, 1e-4);
    // Moved horizontally (left because +Y rotation swings -Z toward -X)
    CHECK(moved.position.x < -1.0f);
    // Screen faces back toward viewer (+Z local points toward head)
    Vec3 fwd = { 0.0f, 0.0f, 1.0f };
    Vec3 screenNormal = quatRotate(moved.orientation, fwd);
    Vec3 toHead = vecNorm(vecSub(head, (Vec3){ moved.position.x, moved.position.y, moved.position.z }));
    CHECK_NEAR(vecDot(screenNormal, toHead), 1.0f, 1e-3);
}

static void testLayerBudgetPerSpec65(void) {
    // Shared xr_layers.c predicates (Review #13):
    // Control bar hidden during local screen adjust; PC streaming unaffected
    CHECK(screenShowTransportLayer(1, 0, 1, 0, 1) == 1);
    CHECK(screenShowTransportLayer(1, 1, 1, 0, 1) == 0);
    CHECK(screenShowTransportLayer(0, 1, 0, 1, 1) == 1);
    // Bar area suppressed during local screen adjust
    CHECK(screenShowBarArea(1, 0, 0, 1) == 1);
    CHECK(screenShowBarArea(1, 1, 0, 1) == 0);
    // Readout & notice toast are mutually exclusive on the single toast slot
    CHECK(screenShowReadoutLayer(1, 1, 1, TOAST_SCREEN_READOUT) == 1);
    CHECK(screenShowNoticeToastLayer(1, 1, 1, TOAST_SCREEN_READOUT, 1, 1) == 0);
    CHECK(screenShowReadoutLayer(1, 0, 1, TOAST_SCREEN_READOUT) == 0);
    CHECK(screenShowNoticeToastLayer(1, 0, 1, TOAST_SCREEN_HINT, 1, 1) == 1);

    // Every §6.5 state counts dimmer/room = 1 regardless of inRoom=0 (passthrough dimmer) or inRoom=1 (3D room)
    for (int inRoom = 0; inRoom <= 1; inRoom++) {
        // 1. Immersive playback: dimmer/room(1) + stereo(2) + danmaku(2) + subtitle(1) = 6
        LayerBudgetScene s;
        memset(&s, 0, sizeof(s));
        s.inRoom = inRoom; s.stereo = 1; s.hasDanmaku = 1; s.hasSubtitle = 1;
        CHECK(screenLayerBudgetCount(&s) == 6);

        // 2. Toast / buffering: 7
        s.hasToast = 1;
        CHECK(screenLayerBudgetCount(&s) == 7);
        s.hasToast = 0; s.hasCard = 1;
        CHECK(screenLayerBudgetCount(&s) == 7);
        s.hasCard = 0;

        // 3. Control bar shown: +bar(1) + ray/dot(2) + controller(1) = 10
        s.hasControlBar = 1; s.hasPointer = 1; s.hasController = 1;
        CHECK(screenLayerBudgetCount(&s) == 10);

        // 4. Palette open: 10; Palette + control bar: 11; + card: 12; + glow: 13
        s.hasControlBar = 0; s.hasPalette = 1;
        CHECK(screenLayerBudgetCount(&s) == 10);
        s.hasControlBar = 1;
        CHECK(screenLayerBudgetCount(&s) == 11);
        s.hasCard = 1;
        CHECK(screenLayerBudgetCount(&s) == 12);
        s.hasGlow = 1;
        int cMaxBar = screenLayerBudgetCount(&s);
        CHECK(cMaxBar == 13);
        CHECK(screenLayerBudgetOk(cMaxBar, LAYER_BUDGET_DESIGN_MAX));
        CHECK(screenLayerBudgetOk(cMaxBar, LAYER_BUDGET_HARDWARE_MAX));

        // 5. Screen adjust (hides control bar via shared predicate, reuses toast slot):
        //    base 6 + readout 1 + pointer 2 + controller 1 = 10; + palette = 11; + glow = 12
        s.hasGlow = 0; s.hasCard = 0; s.hasPalette = 0;
        s.hasControlBar = 1; s.hasReadout = 1; s.hasToast = 1;
        CHECK(screenLayerBudgetCount(&s) == 10);
        s.hasPalette = 1;
        CHECK(screenLayerBudgetCount(&s) == 11);
        s.hasGlow = 1; s.hasCard = 1;
        int cMaxAdj = screenLayerBudgetCount(&s);
        CHECK(cMaxAdj == 13);
        CHECK(screenLayerBudgetOk(cMaxAdj, LAYER_BUDGET_DESIGN_MAX));
        CHECK(screenLayerBudgetOk(cMaxAdj, LAYER_BUDGET_HARDWARE_MAX));
    }
}

// Rule 1 & Rule 2: trigger on control never adjusts; quick release on screen toggles play/pause
static void testRules1And2ClickVsControl(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // Rule 1: trigger held on TransportBar/control + stick > 0.5 NEVER enters adjust
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.target = SCREEN_TARGET_CONTROL;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.clickControl == 1);
    CHECK(res.adjustActive == 0);

    f.nowNs = MS(1400);
    f.rStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.showHintToast == 0);

    f.nowNs = MS(1450);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.adjustSaved == 0);

    // Rule 2: trigger on screen released at 200 ms (< 350 ms) with stick in deadzone -> playPause
    f = baseFrame(MS(2000), 0.016f);
    f.triggerDown = 1;
    f.rStickX = 0.15f; // inside deadzone 0.25
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.adjustActive == 0);

    f.nowNs = MS(2200);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);

    // F4(d): stick leaving deadzone (0.30 > 0.25) while trigger held on screen immediately enters adjust
    // and saves once it has come to rest after the release, without triggering playPause!
    f = baseFrame(MS(3000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3100);
    f.rStickX = 0.30f; // > 0.25 deadzone -> starts adjusting immediately!
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    CHECK(res.adjustStarted == 1);
    f.nowNs = MS(3200);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK(res.playPause == 0);
}

// Rule 3, Rule 4, Rule 6: immediate adjust, 350 ms hold hint, mid-hold ray leave
static void testRules3And4And6AdjustAndHint(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // Rule 3: immediate stick push at 50 ms (< 350 ms) enters adjust right away
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);

    f.nowNs = MS(1050);
    f.rStickX = 0.8f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.adjustAxis == ADJUST_AXIS_SIZE);
    CHECK(res.hideControlBar == 1);

    // Moving ray off screen AFTER adjust started does NOT cancel adjust
    f.nowNs = MS(1100);
    f.target = SCREEN_TARGET_NONE;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);

    // Release glides to rest, then saves, and does NOT toggle play/pause; the bar stays
    // hidden until the screen has stopped
    f.nowNs = MS(1150);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 0);
    CHECK(res.adjustActive == 0);
    CHECK(res.adjustGliding == 1);
    CHECK(res.hideControlBar == 1);
    CHECK(res.playPause == 0);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK(res.adjustGliding == 0);
    CHECK(res.hideControlBar == 0);
    CHECK(res.playPause == 0);

    // Rule 4 (G1): hold >= 350 ms without stick push -> old text hint toast is replaced by
    // controller stick badge (stickBadgeArmed == 1, showHintToast == 0), no pause on release.
    f = baseFrame(MS(2000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 1);
    f.nowNs = MS(2340);
    screenInputStep(&st, &f, &res);
    CHECK(res.showHintToast == 0);
    CHECK(res.stickBadgeArmed == 1);
    f.nowNs = MS(2350);
    screenInputStep(&st, &f, &res);
    CHECK(res.showHintToast == 0);
    CHECK(res.stickBadgeArmed == 1);
    // Second frame does not fire old hint either
    f.nowNs = MS(2400);
    screenInputStep(&st, &f, &res);
    CHECK(res.showHintToast == 0);
    // Release after >= 350 ms -> nothing happens (no playPause)
    f.nowNs = MS(2500);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.adjustSaved == 0);
    CHECK(res.stickBadgeArmed == 0);

    // Rule 4 -> Rule 3: pushing stick AFTER 350 ms hold still enters adjust
    f = baseFrame(MS(3000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3400);
    screenInputStep(&st, &f, &res);
    CHECK(res.showHintToast == 0);
    CHECK(res.stickBadgeArmed == 1);
    f.nowNs = MS(3500);
    f.rStickY = 0.8f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.adjustAxis == ADJUST_AXIS_DIST);
    f.nowNs = MS(3550);
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);

    // Rule 6: ray leaves screen before adjust begins -> cancels, release does not pause
    f = baseFrame(MS(4000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(4100);
    f.target = SCREEN_TARGET_NONE;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(4150);
    f.target = SCREEN_TARGET_SCREEN;
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.adjustActive == 0);
}

// Rule 5: pre-pushed stick continues seeking until returning to deadzone, then enters adjust
static void testRule5PrePushedStick(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // User already seeking right
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.rStickX = 0.85f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    // Presses trigger while stick is still pushed -> MUST NOT enter adjust yet
    f.nowNs = MS(1400);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.seekDeltaSec == 10); // seek continues!

    // Stick returns to center while trigger stays held
    f.nowNs = MS(1500);
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);

    // Now pushing stick > 0.5 enters adjust!
    f.nowNs = MS(1550);
    f.rStickY = 0.8f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.adjustAxis == ADJUST_AXIS_DIST);
}

// F4(a)+(b)+(e)+(f): Simultaneous X+Y axes (no Rule 7 axis lock), independent 0.25 deadzones,
// squared fine-control curve, forward/back changes distance at constant PHYSICAL width (+Y = farther),
// left/right changes physical size at constant distance (+X = bigger), and 2.5 s full-deflection speeds.
static void testF4SimultaneousAxesConstantPhysicalWidthAndSquaredCurve(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // 1. Forward (+Y) moves screen farther away at CONSTANT physical width (angular FOV shrinks!)
    ScreenInputFrame f = baseFrame(MS(1000), 0.1f);
    f.curFovDeg = 60.0f;
    f.curDistM = 3.0f;
    float origPhysW = screenFlatWidth(60.0f, 3.0f);
    int origInches = screenDiagonalInches(60.0f, 3.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    f.nowNs = MS(1500);
    f.dt = 0.5f;
    f.rStickX = 0.0f;
    f.rStickY = 1.0f; // +Y forward = move away!
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    CHECK(res.distM > 3.5f);
    CHECK_NEAR(res.distM, 3.0f * expf(rampTravel(logf(SCREEN_DIST_LOG_RATE), 0.5f)), 1e-3f);
    CHECK(res.fovDeg < 60.0f); // visibly shrinks as it recedes!
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), origPhysW, 1e-3f);
    CHECK(screenDiagonalInches(res.fovDeg, res.distM) == origInches);

    // Pull back (-Y) moves closer and grows angular size back at the SAME physical width!
    // (the half second turns the push around through the ramp, so it lands short of 3 m)
    float distAfterPush = res.distM;
    float fovAfterPush = res.fovDeg;
    f.nowNs = MS(2000);
    f.dt = 0.5f;
    f.rStickY = -1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.distM < distAfterPush);
    CHECK(res.fovDeg > fovAfterPush);
    CHECK(res.distM > 3.0f && res.distM < 3.3f);
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), origPhysW, 1e-3f);
    // Another half second pulling brings it well inside 3 m, at the same physical width
    f.nowNs = MS(2500);
    screenInputStep(&st, &f, &res);
    CHECK(res.distM < 2.6f);
    CHECK(res.fovDeg > 60.0f);
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), origPhysW, 1e-3f);

    // 2. Simultaneous X and Y act together (no Rule 7 axis lock!)
    screenInputInit(&st);
    f = baseFrame(MS(2200), 0.1f);
    f.curFovDeg = 60.0f;
    f.curDistM = 3.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(2600);
    f.dt = 0.4f;
    f.rStickX = 1.0f; // bigger
    f.rStickY = 1.0f; // farther
    screenInputStep(&st, &f, &res);
    CHECK(res.distM > 3.2f);
    CHECK(screenFlatWidth(res.fovDeg, res.distM) > origPhysW + 0.1f); // X grew physical size while Y moved away!

    // 3. Squared response curve: half-range deflection (0.625 -> norm=0.5) moves at 0.25x of full speed!
    screenInputInit(&st);
    f = baseFrame(MS(3000), 0.1f);
    f.curFovDeg = 50.0f;
    f.curDistM = 3.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3100);
    f.dt = 0.5f;
    f.rStickX = 0.625f; // (0.625 - 0.25) / 0.75 = 0.5 -> 0.5^2 = 0.25 -> 24 * 0.25 = 6 deg/s
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 50.0f + rampTravel(6.0f, 0.5f), 1e-3f); // 52.40: 3 deg less the ramp
    CHECK_NEAR(res.distM, 3.0f, 1e-5f);

    // 4. Full-deflection speeds (F4e), after the ramp (0.1 s time constant: 95% of the rate
    //    by 0.3 s, and from then on 0.1 s behind where the instant response would be):
    //    - Size: 30 deg -> 90 deg at 24.0 deg/s, so 2.5 s of it plus the 0.1 s the ramp costs
    screenInputInit(&st);
    f = baseFrame(MS(4000), 0.1f);
    f.curFovDeg = 30.0f;
    f.curDistM = 3.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int step = 1; step <= 25; step++) {
        f.nowNs = MS(4000 + step * 100);
        f.dt = 0.1f;
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
        if (step == 3) {
            CHECK(st.sizeMotion.vel > 0.95f * SCREEN_FOV_SPEED_DEG_S); // full rate by 0.3 s
            CHECK(st.sizeMotion.vel < SCREEN_FOV_SPEED_DEG_S);
        }
    }
    CHECK_NEAR(res.fovDeg, 90.0f - SCREEN_FOV_SPEED_DEG_S * SCREEN_ADJUST_RAMP_TAU_S, 1e-3f);
    f.nowNs = MS(6600);
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 90.0f, 1e-4f);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_LIMIT);

    //    - Distance: log rate 1.7411011f covers 4x (e.g. 1.5->6 m or 2->8 m) in 2.5 s;
    //      starting at 90 deg @ 2.0 m reaches 30 deg angular limit at D = 2/tan(15 deg) = 7.4641 m in ~2.37 s!
    screenInputInit(&st);
    f = baseFrame(MS(7000), 0.1f);
    f.curFovDeg = 90.0f;
    f.curDistM = 2.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(8250);
    f.dt = 1.25f; // half of 2.5 s -> 2.0x distance (2.0 -> 4.0 m), less the ramp
    f.rStickY = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.distM, 2.0f * expf(rampTravel(logf(SCREEN_DIST_LOG_RATE), 1.25f)), 1e-3f);
    CHECK(res.distM > 3.7f && res.distM < 3.8f);
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), screenFlatWidth(90.0f, 2.0f), 1e-3f);
}

// Rule 8 & Rule 11: stick X seek (10s -> 30s after 1s), palette row lock without leaking to seek,
// and stick Y no-op outside adjust
static void testRules8And11StickSeekAndPalette(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // Rule 11: stick Y up/down outside adjust does NOTHING
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.rStickY = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    CHECK(res.adjustActive == 0);
    f.nowNs = MS(1100);
    f.rStickY = -1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);

    // Rule 8: stick X right seeks +10s immediately, +10s at 400ms & 800ms, +30s after >= 1.0s
    f = baseFrame(MS(2000), 0.016f);
    f.rStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    f.nowNs = MS(2200);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);

    f.nowNs = MS(2400);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    f.nowNs = MS(2800);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    f.nowNs = MS(3200); // 1.2 s held -> 30 s/step!
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 30);

    // Return to center
    f.nowNs = MS(3300);
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);

    // Rule 8: on palette row -> adjusts row; sliding ray off row stops repeat and NEVER seeks
    f = baseFrame(MS(4000), 0.016f);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.rStickX = -0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == -1);
    CHECK(res.seekDeltaSec == 0);

    // Ray slides onto screen while stick still held left -> must NOT become seek!
    f.nowNs = MS(4500);
    f.target = SCREEN_TARGET_SCREEN;
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 0);
    CHECK(res.seekDeltaSec == 0);

    // Only after returning to deadzone can it seek again
    f.nowNs = MS(4600);
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(4700);
    f.rStickX = -0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == -10);
}

// Rule 9 & Rule 10 & Rule 12: non-modal palette, B priority chain, double-B exit, trigger setting OFF
static void testRules9And10And12(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // Rule 9: palette open, pointing at screen -> adjust works & dims palette
    ScreenInputFrame f = baseFrame(MS(1000), 0.1f);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_SCREEN;
    f.curFovDeg = 50.0f;
    f.curDistM = 3.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(1050);
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    CHECK(res.paletteDimmed == 1);
    CHECK(res.fovDeg > 50.0f);

    // Rule 10 priority 1: B during adjust undoes adjust and restores pre-adjust values
    // even while palette is also open! AND still-deflected stick must NOT seek (Review #1).
    f.nowNs = MS(1100);
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_UNDO_ADJUST);
    CHECK(res.adjustUndone == 1);
    CHECK(res.adjustActive == 0);
    CHECK(res.seekDeltaSec == 0);
    CHECK_NEAR(res.fovDeg, 50.0f, 1e-4);
    CHECK_NEAR(res.distM, 3.0f, 1e-4);

    // Still holding trigger & stick deflected after B undo must NOT re-enter adjust,
    // must NOT seek (even past 400 ms / 1200 ms), and must NOT pause on release
    f.nowNs = MS(1550);
    f.btnB = 0;
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.seekDeltaSec == 0);
    f.nowNs = MS(2300);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    f.nowNs = MS(2350);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.seekDeltaSec == 0);

    // Review #1: Releasing trigger while stick is STILL deflected must NOT fire seek!
    screenInputInit(&st);
    f = baseFrame(MS(1000), 0.05f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(1050);
    f.rStickX = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    // Release trigger while X is STILL 0.95 -> glides to rest and saves, zero seek!
    f.nowNs = MS(1100);
    f.triggerDown = 0;
    f.rStickX = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.seekDeltaSec == 0);
    float fovAtRelease = res.fovDeg;
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK(res.fovDeg > fovAtRelease); // carried on gliding, the held stick did not drive it
    CHECK(res.fovDeg < fovAtRelease + 2.0f);
    CHECK(res.seekDeltaSec == 0);
    // Holding deflected for 1.5 s still produces ZERO seek until stick returns to deadzone
    f.nowNs = MS(1600);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    f.nowNs = MS(2500);
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    // Return to deadzone, then push right -> normal +10 s seek resumes
    f.nowNs = MS(2550);
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(2600);
    f.rStickX = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    // Review #1 (Y -> X roll): releasing grip while pushing Y and rolling straight
    // to X without centering must ALSO produce zero seek until both axes center!
    screenInputInit(&st);
    f = baseFrame(MS(1000), 0.05f);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(1050);
    f.rStickY = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    f.nowNs = MS(1100);
    f.gripDown = 0;
    f.rStickY = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK(res.seekDeltaSec == 0);
    // Roll stick directly from Y=0.95 to X=0.95 without passing through deadzone
    f.nowNs = MS(1150);
    f.rStickY = 0.4f;
    f.rStickX = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 0);
    // Center both axes, then push X -> seeks normally
    f.nowNs = MS(1200);
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(1250);
    f.rStickX = 0.95f;
    screenInputStep(&st, &f, &res);
    CHECK(res.seekDeltaSec == 10);

    // Rule 10 priority 2: B with card + palette open closes card first
    f = baseFrame(MS(2000), 0.016f);
    f.paletteOpen = 1;
    f.cardKind = SCREEN_CARD_ERROR;
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_CLOSE_CARD);

    // Rule 10 priority 3: B with palette open (no card) closes palette
    f.nowNs = MS(2050); f.btnB = 0;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(2100); f.cardKind = SCREEN_CARD_NONE; f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_CLOSE_PALETTE);

    // Rule 10 priority 4: double-B within 2s exits playback; >2s re-prompts
    f.nowNs = MS(2150); f.paletteOpen = 0; f.btnB = 0;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3000); f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_EXIT_PROMPT);

    f.nowNs = MS(3100); f.btnB = 0;
    screenInputStep(&st, &f, &res);
    // > 2s later -> prompts again instead of exiting
    f.nowNs = MS(5500); f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_EXIT_PROMPT);

    f.nowNs = MS(5600); f.btnB = 0;
    screenInputStep(&st, &f, &res);
    // Within 2s -> exits!
    f.nowNs = MS(6800); f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_EXIT_CONFIRM);

    // Rule 12 (Review #3): setting "按住扳机调整屏幕" OFF disables Rules 3-7 on trigger,
    // while Rule 2 (< 350 ms release + stick stayed in deadzone) STILL applies!
    screenInputInit(&st);
    f = baseFrame(MS(1000), 0.1f);
    f.triggerAdjustEnabled = 0;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    // Long hold (500 ms) + stick push -> no adjust, no hint, AND no playPause on release!
    f.nowNs = MS(1500);
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.showHintToast == 0);
    f.nowNs = MS(1600);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);

    // Long hold (400 ms) without stick push when OFF -> still NO playPause (Rule 2)
    f.nowNs = MS(1700);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(2100);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);

    // Short click (< 350 ms, stick in deadzone) when OFF -> toggles playPause!
    f.nowNs = MS(2200);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(2400);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);

    // Grip + stick STILL works when triggerAdjustEnabled == 0
    f.nowNs = MS(2500);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.sphereDragActive == 1);
    f.nowNs = MS(2600);
    f.rStickY = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.sphereDragActive == 0);
    f.nowNs = MS(2700);
    f.gripDown = 0;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
}

// F4(c)+(a): Light detent haptic tick with ZERO freeze/snap while moving, plus FOV & distance
// LIMIT haptics; detents only pull at rest (a glide re-timed onto one, or a settle)
static void testF4DetentTickWithoutFreezeAndLimits(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // 1. Crossing 62 deg detent fires SCREEN_HAPTIC_DETENT with ZERO freeze!
    ScreenInputFrame f = baseFrame(MS(1000), 0.05f);
    f.curFovDeg = 60.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    int detentTicks = 0;
    float prevFov = 60.0f;
    int monotonic = 1;
    for (int i = 1; i <= 8; i++) { // 0.4 s full right: 60 -> ~67.3 deg
        f.nowNs = MS(1000 + i * 50);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_DETENT) {
            detentTicks++;
            CHECK(prevFov < 62.0f && res.fovDeg > 62.0f); // on the frame that crosses it
        }
        if (res.fovDeg <= prevFov) {
            monotonic = 0;
        }
        prevFov = res.fovDeg;
    }
    CHECK(res.adjustActive == 1);
    CHECK(detentTicks == 1);
    CHECK(monotonic); // never held on the detent
    CHECK_NEAR(res.fovDeg, 60.0f + rampTravel(SCREEN_FOV_SPEED_DEG_S, 0.4f), 1e-3f);

    // Let go just past 62 deg (63.2 deg) at full speed: the glide carries on forward a third of
    // speed x 0.35 s and never comes back for the detent behind it, nor overshoots its end
    st.adjustFovDeg = 63.2f;
    float vAtRelease = st.sizeMotion.vel;
    float expectEnd = 63.2f + vAtRelease * SCREEN_ADJUST_GLIDE_S / 3.0f;
    f.nowNs = MS(1600);
    f.dt = 1.0f / 72.0f;
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 0);
    CHECK(res.adjustGliding == 1);
    CHECK(res.fovDeg > 63.2f);
    prevFov = res.fovDeg;
    monotonic = 1;
    int over = 0;
    int saves = 0;
    while (res.adjustGliding) {
        f.nowNs += MS(14);
        screenInputStep(&st, &f, &res);
        if (res.fovDeg < prevFov - 1e-5f) {
            monotonic = 0;
        }
        if (res.fovDeg > expectEnd + 1e-4f) {
            over = 1;
        }
        saves += res.adjustSaved;
        prevFov = res.fovDeg;
    }
    CHECK(saves == 1);
    CHECK(monotonic);
    CHECK(!over);
    CHECK_NEAR(res.fovDeg, expectEnd, 1e-3f);
    CHECK(res.fovDeg > 65.5f); // ~66 deg, 62 deg is well behind

    // 2. Let go at rest within snapping reach of the 3 m detent (3.10 m, 3.3% < 4%): it eases
    //    onto 3 m from rest over SCREEN_ADJUST_SETTLE_S (no jump on the release frame), keeps the
    //    physical width, ticks once on landing and saves exactly 3 m
    screenInputInit(&st);
    f = baseFrame(MS(3000), 0.1f);
    f.curDistM = 3.10f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3050);
    f.rStickY = 0.6f;
    f.dt = 0.001f;
    screenInputStep(&st, &f, &res);
    // Stick centred with the trigger still held: the nudge glides out to rest first
    f.rStickY = 0.0f;
    f.dt = 0.05f;
    for (int i = 0; i < 10; i++) {
        f.nowNs += MS(50);
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    CHECK(res.distM > 3.10f && res.distM < 3.102f);
    float distBeforeRel = res.distM;
    float widthBeforeRel = screenFlatWidth(res.fovDeg, res.distM);
    f.nowNs += MS(11);
    f.dt = 1.0f / 90.0f;
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustGliding == 1);
    CHECK_NEAR(res.distM, distBeforeRel, 5e-3f);
    float maxStep = 0.0f;
    float prevDist = res.distM;
    detentTicks = 0;
    saves = 0;
    float settleT = 0.0f;
    while (res.adjustGliding) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        settleT += f.dt;
        maxStep = fmaxf(maxStep, fabsf(res.distM - prevDist));
        prevDist = res.distM;
        detentTicks += res.hapticEvent == SCREEN_HAPTIC_DETENT;
        saves += res.adjustSaved;
    }
    CHECK(saves == 1);
    CHECK(detentTicks == 1);
    CHECK_NEAR(res.distM, 3.0f, 1e-5f);
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), widthBeforeRel, 1e-3f);
    CHECK(maxStep < 0.02f); // 0.1 m over 0.2 s: 1.5x the mean step at most
    CHECK(settleT > SCREEN_ADJUST_SETTLE_S - 0.02f && settleT < SCREEN_ADJUST_SETTLE_S + 0.03f);

    //    3.20 m (6.7%) is out of reach: it stays where the nudge's glide left it
    screenInputInit(&st);
    f = baseFrame(MS(3500), 0.1f);
    f.curDistM = 3.20f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3550);
    f.rStickY = 0.6f;
    f.dt = 0.001f;
    screenInputStep(&st, &f, &res);
    distBeforeRel = res.distM;
    f.nowNs = MS(3600);
    f.dt = 1.0f / 90.0f;
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK(res.distM >= distBeforeRel && res.distM < distBeforeRel + 1e-3f);

    //    A size-only adjust near a FOV detent settles the size; the distance it never drove
    //    stays as it was even though 2.95 m is near the 3 m detent
    screenInputInit(&st);
    f = baseFrame(MS(3800), 0.1f);
    f.curFovDeg = 49.0f;
    f.curDistM = 2.95f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3850);
    f.rStickX = 0.6f;
    f.dt = 0.001f;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3900);
    f.dt = 1.0f / 72.0f;
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.fovDeg, 50.0f, 1e-5f);
    CHECK_NEAR(res.distM, 2.95f, 1e-5f);

    // 3. Limit haptic fires ONCE when hitting 90 deg max FOV, holds exactly there, and the glide
    //    after letting go does not carry it past
    screenInputInit(&st);
    f = baseFrame(MS(4000), 0.1f);
    f.curFovDeg = 89.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    int limitTicks = 0;
    for (int i = 1; i <= 6; i++) {
        f.nowNs = MS(4000 + i * 100);
        f.dt = 0.1f;
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
        limitTicks += res.hapticEvent == SCREEN_HAPTIC_LIMIT;
        CHECK(res.fovDeg <= 90.0f);
    }
    CHECK_NEAR(res.fovDeg, 90.0f, 1e-4);
    CHECK(limitTicks == 1);
    f.nowNs = MS(4700);
    screenInputStep(&st, &f, &res);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);
    CHECK_NEAR(st.sizeMotion.vel, 0.0f, 1e-6f); // stopped dead at the limit
    f.nowNs = MS(4800);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.fovDeg, 90.0f, 1e-5f);

    // 4. F4(a) + C2: Distance push forward keeps the width until the screen is 12 deg wide
    //    (30 deg @ 2.0 m: halfW = 2*tan(15 deg) = 0.53590 m -> 12 deg at 5.0987 m), then holds
    //    12 deg by growing, and goes on out to 40 m: ONE limit haptic, there and nowhere else
    screenInputInit(&st);
    f = baseFrame(MS(5000), 0.1f);
    f.curFovDeg = 30.0f;
    f.curDistM = 2.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    float expectedDistAt12 = (2.0f * tanf(15.0f * (float)M_PI / 180.0f)) / tanf(6.0f * (float)M_PI / 180.0f);
    int limitCount = 0;
    prevDist = 2.0f;
    for (int step = 1; step <= 80; step++) {
        f.nowNs = MS(5000 + step * 100);
        f.dt = 0.1f;
        f.rStickY = 1.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_LIMIT) {
            limitCount++;
            CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
        }
        CHECK(res.distM >= prevDist - 1e-5f); // never sticks, never comes back
        if (res.distM < expectedDistAt12 - 1e-2f) {
            CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), screenFlatWidth(30.0f, 2.0f), 1e-3f);
        }
        else if (res.distM > expectedDistAt12 + 1e-2f) {
            CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
        }
        prevDist = res.distM;
    }
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK(limitCount == 1); // latched: fires ONCE, at 40 m

    // 5. F4(a) + C2: Pulling closer keeps the width until the screen is 110 deg wide
    //    (80 deg @ 6.0 m: halfW = 6*tan(40 deg) = 5.03460 m -> 110 deg at 3.52527 m), then holds
    //    110 deg by shrinking, and comes on in to 0.5 m: ONE limit haptic, there
    screenInputInit(&st);
    f = baseFrame(MS(20000), 0.1f);
    f.curFovDeg = 80.0f;
    f.curDistM = 6.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    float expectedDistAt110 = (6.0f * tanf(40.0f * (float)M_PI / 180.0f)) / tanf(55.0f * (float)M_PI / 180.0f);
    limitCount = 0;
    prevDist = 6.0f;
    for (int step = 1; step <= 60; step++) {
        f.nowNs = MS(20000 + step * 100);
        f.dt = 0.1f;
        f.rStickY = -1.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_LIMIT) {
            limitCount++;
            CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
        }
        CHECK(res.distM <= prevDist + 1e-5f);
        if (res.distM > expectedDistAt110 + 1e-2f) {
            CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), screenFlatWidth(80.0f, 6.0f), 2e-3f);
        }
        else if (res.distM < expectedDistAt110 - 1e-2f) {
            CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MAX_DEG, 1e-3f);
        }
        prevDist = res.distM;
    }
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MAX_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK(limitCount == 1);
}

// Hand-tracking pinch-hold 350 ms (< 1.5° drift) adjust, 1 cm/deg, 1.5 cm/x1.05, no haptics
static void testHandTrackingAdjust(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // Drift >= 1.5 deg before 350 ms cancels hand adjust
    ScreenInputFrame f = baseFrame(MS(1000), 0.05f);
    f.isHandTracking = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    // Rotate aimDir by 3 degrees
    float rad = 3.0f * (float)M_PI / 180.0f;
    f.aimDir.x = sinf(rad);
    f.aimDir.z = -cosf(rad);
    f.nowNs = MS(1200);
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(1400);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    f.nowNs = MS(1450);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);

    // Steady pinch (< 1.5 deg drift) for 350 ms enters hand adjust with NO haptics
    screenInputInit(&st);
    f = baseFrame(MS(2000), 0.05f);
    f.isHandTracking = 1;
    f.curFovDeg = 50.0f;
    f.curDistM = 3.0f;
    f.handPos = (Vec3){ 0.0f, 0.0f, -0.3f };
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    f.nowNs = MS(2350);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);

    // Move hand right 2 cm (> 1.5 cm deadzone) -> locks SIZE axis
    f.nowNs = MS(2400);
    f.handPos.x = 0.02f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustAxis == ADJUST_AXIS_SIZE);

    // Move another 8 cm right -> +8 deg (50 -> 58 deg) while accidental forward drift is ignored
    f.nowNs = MS(2500);
    f.handPos.x = 0.10f;
    f.handPos.z = -0.35f; // orthogonal drift during SIZE lock must NOT change distance
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 58.0f, 0.2);
    CHECK_NEAR(res.distM, 3.0f, 1e-3);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);

    // Review #11: pausing hand along locked axis for 300 ms releases axis lock
    // so user can switch to DIST within the SAME pinch without losing 58 deg!
    f.nowNs = MS(2810); // 310 ms pause with hand still at x = 0.10
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustAxis == ADJUST_AXIS_NONE);
    CHECK_NEAR(res.fovDeg, 58.0f, 0.2);

    // Now push forward 2 cm -> locks DIST; then push 4.5 cm more -> scales distance while keeping 58 deg
    f.nowNs = MS(2860);
    f.handPos.z = -0.37f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustAxis == ADJUST_AXIS_DIST);
    f.nowNs = MS(2960);
    f.handPos.z = -0.415f;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 58.0f, 0.2);
    CHECK_NEAR(res.distM, 3.0f * powf(1.05f, 3.0f), 0.05);

    // Release saves BOTH adjusted FOV and adjusted distance
    f.nowNs = MS(3010);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK_NEAR(res.fovDeg, 58.0f, 0.2);
    CHECK_NEAR(res.distM, 3.0f * powf(1.05f, 3.0f), 0.05);

    // Hand forward push -> distance scales x1.05 per 1.5 cm
    screenInputInit(&st);
    f = baseFrame(MS(3000), 0.05f);
    f.isHandTracking = 1;
    f.curDistM = 3.0f;
    f.handPos = (Vec3){ 0.0f, 0.0f, -0.3f };
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3360);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    // Push forward (toward -Z) by 2 cm to lock DIST
    f.nowNs = MS(3400);
    f.handPos.z = -0.32f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustAxis == ADJUST_AXIS_DIST);
    // Push another 4.5 cm (3 steps of 1.5 cm -> 3.0 * 1.05^3 = 3.4729 m)
    f.nowNs = MS(3500);
    f.handPos.z = -0.365f;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.distM, 3.0f * powf(1.05f, 3.0f), 0.05);
}

// Full §6.4 matrix sweep for A, Y, Menu, RStickClick, LStick across all 5 states + room check
static void testSection64MatrixButtonsAndLeftStick(void) {
    ScreenInputState st;
    ScreenInputResult res;

    // 1. PLAYING: A=play/pause, Y=danmaku, Menu short press (<0.8s)=palette, RStickClick=none, LStick=none
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.btnA = 1; f.btnY = 1; f.btnMenu = 1; f.rStickClick = 1; f.lStickX = 0.9f; f.lStickY = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);
    CHECK(res.yToggleDanmaku == 1);
    CHECK(res.menuTogglePalette == 0); // G5b: short press resolves on release < 800 ms
    CHECK(res.menuLongPress == 0);
    CHECK(res.paletteRowReset == 0);
    CHECK(res.paletteTabStep == 0);
    CHECK(res.palettePageStep == 0);
    f.nowNs = MS(1200);
    f.btnA = 0; f.btnY = 0; f.btnMenu = 0; f.rStickClick = 0; f.lStickX = 0.0f; f.lStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.menuTogglePalette == 1);
    CHECK(res.menuLongPress == 0);

    // G5b: ≡ long press (>= 800 ms) fires menuLongPress and suppresses short press on release
    f.nowNs = MS(1300);
    f.btnMenu = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.menuLongPress == 0);
    f.nowNs = MS(2099);
    screenInputStep(&st, &f, &res);
    CHECK(res.menuLongPress == 0);
    f.nowNs = MS(2100);
    screenInputStep(&st, &f, &res);
    CHECK(res.menuLongPress == 1);
    CHECK(res.menuTogglePalette == 0);
    f.nowNs = MS(2200);
    f.btnMenu = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.menuLongPress == 0);
    CHECK(res.menuTogglePalette == 0);

    // 2. PALETTE_HOVER_ROW (Review #4): A=play/pause in EVERY non-adjust column!
    screenInputInit(&st);
    f = baseFrame(MS(2000), 0.016f);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.btnA = 1; f.rStickClick = 1; f.lStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);
    CHECK(res.clickControl == 0);
    CHECK(res.paletteRowReset == 1);
    CHECK(res.paletteTabStep == 1);

    // A button also toggles play/pause over CONTROL (TransportBar/modal) and CARD
    screenInputInit(&st);
    f = baseFrame(MS(2500), 0.016f);
    f.target = SCREEN_TARGET_CONTROL;
    f.btnA = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);

    screenInputInit(&st);
    f = baseFrame(MS(2600), 0.016f);
    f.cardKind = SCREEN_CARD_NEXT_EP;
    f.target = SCREEN_TARGET_CARD;
    f.btnA = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);

    // 3. PALETTE_HOVER_OTHER: A=play/pause, RStickClick=none, RStickX=none, LStickY=pageStep
    screenInputInit(&st);
    f = baseFrame(MS(3000), 0.016f);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_OTHER;
    f.btnA = 1; f.rStickClick = 1; f.rStickX = 0.9f; f.lStickY = -0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);
    CHECK(res.paletteRowReset == 0);
    CHECK(res.paletteRowStep == 0);
    CHECK(res.seekDeltaSec == 0);
    CHECK(res.palettePageStep == -1);

    // 4. ADJUSTING: A, Y, Menu, RStickClick, LStick ALL ignored!
    screenInputInit(&st);
    f = baseFrame(MS(4000), 0.05f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(4050);
    f.rStickX = 0.8f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);

    f.nowNs = MS(4100);
    f.btnA = 1; f.btnY = 1; f.btnMenu = 1; f.rStickClick = 1; f.lStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);
    CHECK(res.yToggleDanmaku == 0);
    CHECK(res.menuTogglePalette == 0);
    CHECK(res.paletteRowReset == 0);
    CHECK(res.paletteTabStep == 0);

    // 5. In 3D cinema room (Review #3): long hold NEVER pauses, short click (<350 ms) pauses
    screenInputInit(&st);
    f = baseFrame(MS(5000), 0.05f);
    f.inRoom = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(5400);
    f.rStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.showHintToast == 0);
    f.nowNs = MS(5450);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 0);

    // Short click in room -> toggles play/pause
    f.nowNs = MS(5600);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(5800);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);
}

// Review #5 & #14: updateLocalMediaInput glue helpers (target classification,
// suppressLeft lifecycle, A-over-modal, and applyGrab <-> screenAdjust mutual exclusion)
static void testLocalMediaGlueAndMutualExclusion(void) {
    float aspect = 16.0f / 9.0f;

    // Target classification across all HOVER_* cases
    CHECK(screenClassifyLocalTarget(1, HOVER_SCREEN, 0, 0.5f, 0.5f, aspect) == SCREEN_TARGET_CONTROL);
    CHECK(screenClassifyLocalTarget(0, HOVER_SCREEN, 0, 0.5f, 0.90f, aspect) == SCREEN_TARGET_SCREEN);
    CHECK(screenClassifyLocalTarget(0, HOVER_SCREEN, 1, 0.5f, 0.50f, aspect) == SCREEN_TARGET_SCREEN);
    CHECK(screenClassifyLocalTarget(0, HOVER_SCREEN, 1, 0.5f, 0.90f, aspect) == SCREEN_TARGET_CONTROL);
    CHECK(screenClassifyLocalTarget(0, HOVER_BAR, 0, 0.5f, 0.5f, aspect) == SCREEN_TARGET_CONTROL);
    CHECK(screenClassifyLocalTarget(0, HOVER_CORNER, 0, 0.5f, 0.5f, aspect) == SCREEN_TARGET_CONTROL);
    CHECK(screenClassifyLocalTarget(0, HOVER_COGPANEL, 0, 0.5f, 0.5f, aspect) == SCREEN_TARGET_CONTROL);
    CHECK(screenClassifyLocalTarget(0, HOVER_NONE, 1, 0.5f, 0.90f, aspect) == SCREEN_TARGET_NONE);
    CHECK(screenClassifyLocalTarget(0, HOVER_HALO, 1, 0.5f, 0.90f, aspect) == SCREEN_TARGET_NONE);

    // suppressLeft lifecycle: clicking visible TransportBar passes left-down then left-up, no playPause
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.target = screenClassifyLocalTarget(0, HOVER_SCREEN, 1, 0.5f, 0.90f, aspect);
    CHECK(f.target == SCREEN_TARGET_CONTROL);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(screenShouldSuppressLeft(&st, 0) == 0); // left button DOWN goes to Java TransportBar
    CHECK(res.playPause == 0);
    f.nowNs = MS(1100);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(screenShouldSuppressLeft(&st, 0) == 1); // left button UP delivered via mask drop
    CHECK(res.playPause == 0);

    // Clicking bare screen suppresses VR_BUTTON_LEFT on EVERY frame and fires IN_LOCAL_PLAY_PAUSE once
    f = baseFrame(MS(2000), 0.016f);
    f.target = screenClassifyLocalTarget(0, HOVER_SCREEN, 1, 0.5f, 0.50f, aspect);
    CHECK(f.target == SCREEN_TARGET_SCREEN);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(screenShouldSuppressLeft(&st, 0) == 1);
    f.nowNs = MS(2100);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(screenShouldSuppressLeft(&st, 0) == 1);
    CHECK(res.playPause == 1);

    // A button while cog/picker modal is open (modalOpen=1 -> target=CONTROL) STILL toggles playPause
    f = baseFrame(MS(2500), 0.016f);
    f.target = screenClassifyLocalTarget(1, HOVER_COGPANEL, 0, 0.5f, 0.5f, aspect);
    f.paletteOpen = 1;
    f.btnA = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);

    // Mutual exclusion #5 (direction A): while adjusting screen, applyGrab is blocked
    screenInputInit(&st);
    CHECK(screenAllowExternalGrab(GRAB_NONE, &st) == 1);
    CHECK(screenAllowExternalGrab(GRAB_SPHERE, &st) == 0);
    f = baseFrame(MS(3000), 0.05f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(3050);
    f.rStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    CHECK(screenAllowExternalGrab(GRAB_NONE, &st) == 0); // cannot start GRAB_MOVE / GRAB_RESIZE mid-adjust!

    // Mutual exclusion #5 (direction B): during GRAB_RESIZE / GRAB_MOVE, adjust never starts
    // and releasing the grab's trigger/grip produces zero stale adjustSaved or playPause
    screenInputInit(&st);
    CHECK(screenIsExternalGrabBusy(GRAB_NONE) == 0);
    CHECK(screenIsExternalGrabBusy(GRAB_SPHERE) == 0);
    CHECK(screenIsExternalGrabBusy(GRAB_MOVE) == 1);
    CHECK(screenIsExternalGrabBusy(GRAB_RESIZE) == 1);

    f = baseFrame(MS(4000), 0.05f);
    f.externalGrabActive = 1;
    f.triggerDown = 1;
    f.gripDown = 1;
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 0);
    CHECK(res.playPause == 0);
    CHECK(screenShouldSuppressLeft(&st, 1) == 1);

    // Grab ends and trigger/grip release on next frame -> zero stale save or pause!
    f.nowNs = MS(4100);
    f.externalGrabActive = 0;
    f.triggerDown = 0;
    f.gripDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 0);
    CHECK(res.playPause == 0);
    CHECK(res.adjustActive == 0);
}

static void testPaletteStickRepeatAndTargetClassifier(void) {
    // Target classifier maps HOVER_PALETTE (adjustable vs non-adjustable) & DEADZONE cleanly
    CHECK(screenClassifyLocalTargetWithPalette(0, HOVER_PALETTE, 1, 0, 0.5f, 0.5f, 16.0f / 9.0f)
          == SCREEN_TARGET_PALETTE_ROW);
    CHECK(screenClassifyLocalTargetWithPalette(0, HOVER_PALETTE, 0, 0, 0.5f, 0.5f, 16.0f / 9.0f)
          == SCREEN_TARGET_PALETTE_OTHER);
    CHECK(screenClassifyLocalTargetWithPalette(0, HOVER_PALETTE_DEADZONE, 1, 0, 1.02f, 0.5f, 16.0f / 9.0f)
          == SCREEN_TARGET_PALETTE_OTHER);
    CHECK(screenClassifyLocalTargetWithPalette(0, HOVER_SCREEN, 0, 0, 0.5f, 0.5f, 16.0f / 9.0f)
          == SCREEN_TARGET_SCREEN);

    // §6.3 / §6.4: stick-X on PALETTE_ROW repeats after 400 ms delay at 8 Hz (125 ms interval)
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.rStickX = 0.9f;
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 1);
    CHECK(res.seekDeltaSec == 0);

    // At +390 ms (< 400 ms delay): no repeat yet
    f.nowNs = MS(1390);
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 0);

    // At +400 ms: first repeat fires
    f.nowNs = MS(1400);
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 1);

    // At +520 ms (< 125 ms interval): no repeat
    f.nowNs = MS(1520);
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 0);

    // At +525 ms (8 Hz): second repeat fires
    f.nowNs = MS(1525);
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 1);

    // Sliding off row onto screen while stick still held must NEVER become seek!
    f.nowNs = MS(1650);
    f.target = SCREEN_TARGET_SCREEN;
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 0);
    CHECK(res.seekDeltaSec == 0);
}

// G2 review #1: setting screen size/distance/curve from the VR Quick Palette must
// preserve a custom grabbed pose and must NOT trigger sliderMoved reseed on the
// next frame when Java keeps passing launch-time distance/quadWidth.
static void testSetLocalDimsPreservesGrabbedPoseAcrossUpdatePlacement(void) {
    ScreenPlacementState ps;
    memset(&ps, 0, sizeof(ps));
    Vec3 head = { 0.0f, 0.0f, 0.0f };

    // Initial seed at launch prefs: 3.0 m, 50 deg (~2.798 m flat width)
    float launchDist = 3.0f;
    float launchWidth = screenFlatWidth(50.0f, launchDist);
    int migrated = 0;
    CHECK(screenUpdatePlacement(&ps, head, launchDist, launchWidth, 0.0f, 1, &migrated) == 1);
    CHECK(ps.placementValid == 1);
    CHECK(ps.sliderSeen == 1);
    ps.poseDirty = 0;

    // User sphere-drags screen off to the right (30 deg yaw) and slightly up
    float yawRad = 0.5236f; // 30 deg
    Vec3 customDir = vecNorm((Vec3){ sinf(yawRad), 0.20f, -cosf(yawRad) });
    ps.screenPose.position.x = customDir.x * 3.0f;
    ps.screenPose.position.y = customDir.y * 3.0f;
    ps.screenPose.position.z = customDir.z * 3.0f;
    Vec3 yAxis = { 0.0f, 1.0f, 0.0f };
    ps.screenPose.orientation = axisAngleQuat(yAxis, -yawRad);
    XrQuaternionf grabbedOrient = ps.screenPose.orientation;

    // Palette changes screen to 62 deg @ 4.5 m, 35% curvature
    float panelCurve = -1.0f;
    screenApplyLocalDims(&ps, head, 62.0f, 4.5f, 0.35f, 1, 0, &panelCurve);
    CHECK_NEAR(panelCurve, 0.35f, 1e-4f);
    CHECK(ps.poseDirty == 1);
    float expectedW = 0.0f, expectedR = 0.0f;
    screenPlacementForFov(62.0f, 4.5f, 0.35f, 1, &expectedW, &expectedR);
    CHECK_NEAR(ps.screenWidth, expectedW, 1e-4f);
    CHECK_NEAR(ps.screenRadius, expectedR, 1e-4f);
    CHECK_NEAR(ps.screenPose.position.x, customDir.x * 4.5f, 1e-3f);
    CHECK_NEAR(ps.screenPose.position.y, customDir.y * 4.5f, 1e-3f);
    CHECK_NEAR(ps.screenPose.position.z, customDir.z * 4.5f, 1e-3f);

    // Next frame: runFrameLoop passes UNCHANGED launch distance/quadWidth to updatePlacement!
    int reseeded = screenUpdatePlacement(&ps, head, launchDist, launchWidth, panelCurve, 1, &migrated);
    CHECK(reseeded == 0);
    // Custom grabbed orientation & off-axis direction + new palette width/distance are preserved!
    CHECK_NEAR(ps.screenPose.orientation.x, grabbedOrient.x, 1e-5f);
    CHECK_NEAR(ps.screenPose.orientation.y, grabbedOrient.y, 1e-5f);
    CHECK_NEAR(ps.screenPose.orientation.z, grabbedOrient.z, 1e-5f);
    CHECK_NEAR(ps.screenPose.orientation.w, grabbedOrient.w, 1e-5f);
    CHECK_NEAR(ps.screenPose.position.x, customDir.x * 4.5f, 1e-3f);
    CHECK_NEAR(ps.screenPose.position.y, customDir.y * 4.5f, 1e-3f);
    CHECK_NEAR(ps.screenPose.position.z, customDir.z * 4.5f, 1e-3f);
    CHECK_NEAR(ps.screenWidth, expectedW, 1e-4f);
    CHECK_NEAR(ps.screenRadius, expectedR, 1e-4f);

    // When in a 3D theater room, screenApplyLocalDims must not alter the room wall pose
    ps.poseDirty = 0;
    float beforeW = ps.screenWidth;
    screenApplyLocalDims(&ps, head, 40.0f, 2.0f, 0.50f, 1, 1 /* roomOn */, &panelCurve);
    CHECK_NEAR(ps.screenWidth, beforeW, 1e-4f);
    CHECK(ps.poseDirty == 0);
}

// B-button priority ladder when VR Quick Palette is open (Rule 10):
// adjust-undo > close-card > close-palette > exit-prompt > exit-confirm.
static void testPaletteOpenBPriorityLadder(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);

    // 1. Palette open AND screen adjust active -> B undoes adjust first, NOT close palette!
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.paletteOpen = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    f.nowNs = MS(1050);
    f.rStickX = 0.8f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);

    f.nowNs = MS(1100);
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_UNDO_ADJUST);
    CHECK(res.adjustUndone == 1);
    CHECK(res.adjustActive == 0);

    // Release B, trigger, stick -> settle
    f.nowNs = MS(1150);
    f.btnB = 0;
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);

    // 2. Palette open AND card open (no adjust) -> B closes card first!
    f.nowNs = MS(1200);
    f.cardKind = SCREEN_CARD_NEXT_EP;
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_CLOSE_CARD);

    f.nowNs = MS(1250);
    f.btnB = 0;
    f.cardKind = SCREEN_CARD_NONE;
    screenInputStep(&st, &f, &res);

    // 3. Pinned palette open (paletteOnHand == 0) -> B returns pinned palette to hand!
    f.nowNs = MS(1300);
    f.paletteOnHand = 0;
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_CLOSE_PALETTE);

    f.nowNs = MS(1350);
    f.btnB = 0;
    screenInputStep(&st, &f, &res);

    // 4. F1: Always-on hand palette (paletteOpen == 1, paletteOnHand == 1) -> B falls through to double-B exit!
    f.nowNs = MS(1400);
    f.paletteOpen = 1;
    f.paletteOnHand = 1;
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_EXIT_PROMPT);

    f.nowNs = MS(1500);
    f.btnB = 0;
    screenInputStep(&st, &f, &res);

    f.nowNs = MS(1800);
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.bAction == SCREEN_B_EXIT_CONFIRM);
}

// A3: Control bar yield fraction uses one shared clamp; drawn strip center must always match hit-test.
static void testA3ControlBarYieldClampDrawnEqualsHitTest(void) {
    XrPosef screen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    float aspect = 16.0f / 9.0f;
    float w = screenFlatWidth(30.0f, 3.0f);
    float h = w / aspect;
    float texAspect = (float)TRANSPORT_WIDTH / (float)TRANSPORT_HEIGHT;
    float margin = TRANSPORT_MARGIN_FRAC;
    float stripH = (1.0f - 2.0f * margin) * ((float)TRANSPORT_HEIGHT / (float)TRANSPORT_WIDTH) * aspect;

    // Test both typical 30 deg BELOW 5-row yield (1.05 > old 0.8 Java cap) and an oversized yield (3.0)
    // With shared clamp, drawn curved strip Y center and hit-test V center must agree for ALL yields!
    const float yields[2] = { 1.05f, 3.0f };
    for (int i = 0; i < 2; i++) {
        float yReq = yields[i];
        CurvedStrip strip;
        float r = screenCurvatureRadius(3.0f, 0.5f);
        float cw = screenCurvedArcWidth(30.0f, 3.0f, 0.5f);
        float ch = cw / aspect;
        CHECK(screenCurvedStripYielded(screen, cw, ch, r, margin, texAspect,
                                       TRANSPORT_PROUD_M, yReq, &strip) == 1);
        // Reconstruct effective clamped yield from drawn strip axis Y relative to un-yielded strip
        CurvedStrip baseStrip;
        CHECK(screenCurvedStripYielded(screen, cw, ch, r, margin, texAspect,
                                       TRANSPORT_PROUD_M, 0.0f, &baseStrip) == 1);
        float drawnYieldV = (baseStrip.axisPose.position.y - strip.axisPose.position.y) / ch;
        // Oversized 3.0 MUST be clamped (never unbounded!)
        if (yReq > 2.5f) {
            CHECK(drawnYieldV <= 2.01f);
        } else {
            CHECK_NEAR(drawnYieldV, yReq, 1e-4f);
        }
        float vDrawnCenter = 1.0f - margin * aspect - stripH * 0.5f + drawnYieldV;
        CHECK(screenTransportBarHitYielded(0.5f, vDrawnCenter, aspect, yReq) == 1);
        CHECK(screenTransportBarHitYielded(0.5f, vDrawnCenter, aspect, drawnYieldV) == 1);
        // Old unclamped center for yReq=3.0 must NOT hit when clamped!
        if (yReq > 2.5f) {
            float vUnclamped = 1.0f - margin * aspect - stripH * 0.5f + yReq;
            CHECK(screenTransportBarHitYielded(0.5f, vUnclamped, aspect, yReq) == 0);
        }
    }
    (void)w;
    (void)h;
}

// M1/T1: GRAB_MOVE (rigid-attach & gaze-carry), sphere drag, palette slider, and release ALL
// measure screenPlacedDistM from the canonical reference origin (0, 0, 0) ignoring head lean.
// Grabbing and releasing the bar while standing 0.6 m in front of origin leaves the cache unchanged.
static void testM1GrabMoveUpdatesPlacedDistEveryFrameAndRelease(void) {
    XrPosef grabScreen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.5f } };
    XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -0.5f } };
    Vec3 headFwd = { 0.0f, 0.0f, -0.5f }; // user stepped 0.5 m forward; origin dist = 3.5 m
    Vec3 zeroCarry = { 0.0f, 0.0f, 0.0f };

    // 1. Rigid-attach GRAB_MOVE pulling screen from z=-3.5 to -3.0 then -2.5 -> placedDist = 3.0 then 2.5 m
    XrPosef screenPose = grabScreen;
    float placedDist = 3.5f;
    XrPosef curAim1 = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, 0.0f } }; // +0.5 m toward viewer
    screenGrabMoveStep(0, grabScreen, grabAim, curAim1, zeroCarry, 1.0f,
                       headFwd, 0.0f, 0.0f, &screenPose, &placedDist);
    CHECK_NEAR(screenPose.position.z, -3.0f, 1e-4f);
    CHECK_NEAR(placedDist, 3.0f, 1e-4f);

    XrPosef curAim2 = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, 0.5f } }; // +1.0 m toward viewer
    screenGrabMoveStep(0, grabScreen, grabAim, curAim2, zeroCarry, 1.0f,
                       headFwd, 0.0f, 0.0f, &screenPose, &placedDist);
    CHECK_NEAR(screenPose.position.z, -2.5f, 1e-4f);
    CHECK_NEAR(placedDist, 2.5f, 1e-4f);

    // Release preserves exact 2.5 m origin distance regardless of head lean, and stamps where it
    // was put as the distance from the head let go at (2.0 m, what the stick's readout starts
    // from), which the near-screen latch reads while the screen stays there
    ScreenSetDist set;
    memset(&set, 0, sizeof(set));
    screenGrabMoveFinish(screenPose, headFwd, &placedDist, &set);
    CHECK_NEAR(placedDist, 2.5f, 1e-4f);
    CHECK(set.valid == 1);
    CHECK_NEAR(screenSetDistRead(&set, screenPose), 2.0f, 1e-4f);
    CHECK_NEAR(screenSetDistRead(&set, screenPose), screenDistanceFrom(screenPose, headFwd), 1e-6f);
    {
        // Moved on from there (any other placement), it reads the origin's again
        XrPosef moved = screenPose;
        moved.position.z -= 0.001f;
        CHECK_NEAR(screenSetDistRead(&set, moved), 2.501f, 1e-4f);
    }

    // 2. T1: User standing 0.6 m in front of origin grabs and releases bar WITHOUT moving:
    //    screenPlacedDistM MUST remain 3.0 m (NOT change to 2.4 m)!
    XrPosef scr3m = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    Vec3 head06 = { 0.0f, 0.0f, -0.6f };
    XrPosef aimAt06 = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.1f, -0.1f, -0.8f } };
    XrPosef stillPose = scr3m;
    float stillDist = screenPlacedDistanceFromOrigin(stillPose);
    CHECK_NEAR(stillDist, 3.0f, 1e-4f);
    screenGrabMoveStep(0, scr3m, aimAt06, aimAt06, zeroCarry, 1.0f,
                       head06, 0.0f, 0.0f, &stillPose, &stillDist);
    CHECK_NEAR(stillPose.position.z, -3.0f, 1e-4f);
    CHECK_NEAR(stillDist, 3.0f, 1e-4f); // cache UNCHANGED (would have dropped to 2.4 m before T1!)
    screenGrabMoveFinish(stillPose, head06, &stillDist, &set);
    CHECK_NEAR(stillDist, 3.0f, 1e-4f);
    CHECK_NEAR(screenSetDistRead(&set, stillPose), 2.4f, 1e-4f);

    // Sphere drag without moving while standing 0.6 m forward also keeps origin distance 3.0 m
    XrPosef sphereStill = screenSphereDrag(scr3m, aimAt06, aimAt06, head06, 0.0f, 0.0f);
    CHECK_NEAR(screenPlacedDistanceFromOrigin(sphereStill), 3.0f, 1e-4f);

    // Palette slider (screenApplyLocalDims) + screenPlacedDistanceFromOrigin agrees with grab-release
    ScreenPlacementState pSlider;
    memset(&pSlider, 0, sizeof(pSlider));
    pSlider.placementValid = 1;
    pSlider.screenPose = scr3m;
    float pCurve = 0.0f;
    screenApplyLocalDims(&pSlider, head06, 50.0f, 3.0f, 0.0f, 1, 0, &pCurve);
    float sliderDist = screenPlacedDistanceFromOrigin(pSlider.screenPose);
    float afterReleaseDist = 0.0f;
    screenGrabMoveFinish(pSlider.screenPose, head06, &afterReleaseDist, NULL);
    CHECK_NEAR(sliderDist, afterReleaseDist, 1e-4f);

    // 3. Gaze-carry GRAB_MOVE pulling 3.0 m screen to 2.0 m
    XrPosef gazeGrabScreen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    XrPosef gazeScreen = gazeGrabScreen;
    float gazeDist = 3.0f;
    Vec3 carry = { 0.0f, 0.0f, 0.5f }; // scaled by 2.0 -> +1.0 m toward origin
    screenGrabMoveStep(1, gazeGrabScreen, grabAim, grabAim, carry, 2.0f,
                       head06, 0.0f, 0.0f, &gazeScreen, &gazeDist);
    CHECK_NEAR(gazeScreen.position.z, -2.0f, 1e-4f);
    CHECK_NEAR(gazeDist, 2.0f, 1e-4f);
    screenGrabMoveFinish(gazeScreen, origin, &gazeDist, &set);
    CHECK_NEAR(gazeDist, 2.0f, 1e-4f);
    CHECK_NEAR(screenSetDistRead(&set, gazeScreen), 2.0f, 1e-4f);

    // 4. Legacy curve migration in screenUpdatePlacement uses the passed origin (not stale head)
    ScreenPlacementState ps;
    memset(&ps, 0, sizeof(ps));
    ps.placementValid = 1;
    ps.poseNeedsCurveMigration = 1;
    ps.screenPose = gazeGrabScreen; // at z = -3.0 from origin
    ps.screenWidth = screenCurvedArcWidth(50.0f, 3.0f, 0.25f); // legacy R = 12 m (c = 0.25)
    ps.screenRadius = 12.0f;
    int migrated = 0;
    CHECK(screenUpdatePlacement(&ps, origin, 3.0f, ps.screenWidth, 0.5f, 1, &migrated) == 0);
    CHECK(migrated == 1);
    CHECK_NEAR(ps.screenRadius, screenCurvatureRadius(3.0f, 0.5f), 1e-3f);
    CHECK_NEAR(screenFovFromPlacement(ps.screenWidth, 3.0f, ps.screenRadius, 1), 50.0f, 0.1f);
}

// M2: Focus loss during screen adjust restores pose, width, radius AND screenPlacedDistM.
static void testM2ScreenAdjustFocusLossRestoresPlacedDist(void) {
    XrPosef origPose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    float origW = screenFlatWidth(50.0f, 3.0f);
    float origR = screenCurvatureRadius(3.0f, 0.5f);
    float origDist = 3.0f;

    ScreenAdjustSnapshot snap;
    memset(&snap, 0, sizeof(snap));
    screenAdjustSnapshotCapture(&snap, origPose, origW, origR, origDist);
    CHECK(snap.valid == 1);

    // Simulate active adjust mutating pose, width, radius, and screenPlacedDistM to 2.0 m / 62 deg
    XrPosef curPose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -2.0f } };
    float curW = screenFlatWidth(62.0f, 2.0f);
    float curR = screenCurvatureRadius(2.0f, 0.5f);
    float curDist = 2.0f;

    // Focus loss calls screenAdjustSnapshotRestore (same path as B-undo): all 4 fields revert!
    CHECK(screenAdjustSnapshotRestore(&snap, &curPose, &curW, &curR, &curDist) == 1);
    CHECK(snap.valid == 0);
    CHECK_NEAR(curPose.position.z, -3.0f, 1e-5f);
    CHECK_NEAR(curW, origW, 1e-5f);
    CHECK_NEAR(curR, origR, 1e-5f);
    CHECK_NEAR(curDist, 3.0f, 1e-5f);
    // Second restore is a no-op once snapshot is consumed
    CHECK(screenAdjustSnapshotRestore(&snap, &curPose, &curW, &curR, &curDist) == 0);
}

// G2: Pose math at elevations 0 deg, +40 deg, -20 deg, combined yaw 30 deg, zero roll,
// and tilted flat + curved screen ray hit-test round-trip.
static void testG2ScreenTiltsToFaceViewerPoseMath(void) {
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    const float deg2rad = (float)M_PI / 180.0f;

    // 1. Elevation 0 deg: straight ahead, vertical, normal = (0, 0, 1), zero roll
    Vec3 pos0 = { 0.0f, 0.0f, -3.0f };
    XrQuaternionf q0 = screenOrientFaceViewer(pos0, head, 0.0f);
    Vec3 n0 = quatRotate(q0, zLocal);
    Vec3 r0 = quatRotate(q0, xLocal);
    Vec3 u0 = quatRotate(q0, yLocal);
    CHECK_NEAR(n0.x, 0.0f, 1e-4f);
    CHECK_NEAR(n0.y, 0.0f, 1e-4f);
    CHECK_NEAR(n0.z, 1.0f, 1e-4f);
    CHECK_NEAR(r0.y, 0.0f, 1e-5f);
    CHECK_NEAR(u0.y, 1.0f, 1e-4f);

    // 2. Elevation +40 deg: pitched 40 deg toward viewer, normal = (0, -sin40, +cos40), zero roll
    float e40 = 40.0f * deg2rad;
    Vec3 pos40 = { 0.0f, 3.0f * sinf(e40), -3.0f * cosf(e40) };
    XrQuaternionf q40 = screenOrientFaceViewer(pos40, head, 0.0f);
    Vec3 n40 = quatRotate(q40, zLocal);
    Vec3 r40 = quatRotate(q40, xLocal);
    Vec3 u40 = quatRotate(q40, yLocal);
    CHECK_NEAR(n40.x, 0.0f, 1e-4f);
    CHECK_NEAR(n40.y, -sinf(e40), 1e-4f);
    CHECK_NEAR(n40.z,  cosf(e40), 1e-4f);
    CHECK_NEAR(r40.x, 1.0f, 1e-4f);
    CHECK_NEAR(r40.y, 0.0f, 1e-5f); // top edge strictly horizontal (no roll)
    CHECK_NEAR(r40.z, 0.0f, 1e-4f);
    CHECK_NEAR(u40.y, cosf(e40), 1e-4f);
    CHECK_NEAR(u40.z, sinf(e40), 1e-4f);

    // 3. Elevation -20 deg: pitched 20 deg upward toward viewer, normal = (0, +sin20, +cos20), no roll
    float eNeg20 = -20.0f * deg2rad;
    Vec3 posM20 = { 0.0f, 3.0f * sinf(eNeg20), -3.0f * cosf(eNeg20) };
    XrQuaternionf qM20 = screenOrientFaceViewer(posM20, head, 0.0f);
    Vec3 nM20 = quatRotate(qM20, zLocal);
    Vec3 rM20 = quatRotate(qM20, xLocal);
    CHECK_NEAR(nM20.x, 0.0f, 1e-4f);
    CHECK_NEAR(nM20.y, -sinf(eNeg20), 1e-4f); // +sin(20 deg)
    CHECK_NEAR(nM20.z,  cosf(eNeg20), 1e-4f);
    CHECK_NEAR(rM20.y, 0.0f, 1e-5f);

    // 4. Combined yaw 30 deg + elevation +40 deg: normal points at head, top edge stays horizontal
    float yaw30 = 30.0f * deg2rad;
    Vec3 posCombo = {
        3.0f * cosf(e40) * sinf(yaw30),
        3.0f * sinf(e40),
        -3.0f * cosf(e40) * cosf(yaw30)
    };
    XrQuaternionf qCombo = screenOrientFaceViewer(posCombo, head, 0.0f);
    Vec3 nCombo = quatRotate(qCombo, zLocal);
    Vec3 rCombo = quatRotate(qCombo, xLocal);
    Vec3 toHead = vecNorm(vecSub(head, posCombo));
    CHECK_NEAR(nCombo.x, toHead.x, 1e-4f);
    CHECK_NEAR(nCombo.y, toHead.y, 1e-4f);
    CHECK_NEAR(nCombo.z, toHead.z, 1e-4f);
    CHECK_NEAR(rCombo.y, 0.0f, 1e-5f); // zero roll even with combined yaw + pitch
    CHECK_NEAR(vecDot(nCombo, rCombo), 0.0f, 1e-5f);

    // 5. Tilted flat AND curved screens round-trip ray hit tests cleanly (screenPoint -> screenProject)
    XrPosef tiltedFlat = { qCombo, { posCombo.x, posCombo.y, posCombo.z } };
    float sw = 2.8f, sh = sw * (9.0f / 16.0f);
    float testU = 0.72f, testV = 0.28f;
    Vec3 ptFlat = screenPoint(testU, testV, tiltedFlat, sw, sh, 0.0f, 0);
    Vec3 rayDir = vecNorm(vecSub(ptFlat, head));
    Vec3 worldUp = { 0.0f, 1.0f, 0.0f };
    Vec3 rayZ = { -rayDir.x, -rayDir.y, -rayDir.z };
    Vec3 rayX = vecNorm(vecCross(worldUp, rayZ));
    Vec3 rayY = vecCross(rayZ, rayX);
    XrPosef aimFlat = { quatFromBasis(rayX, rayY, rayZ), { 0.0f, 0.0f, 0.0f } };
    float outU = -1.0f, outV = -1.0f;
    CHECK(screenProject(aimFlat, tiltedFlat, sw, sh, 0.0f, 0, &outU, &outV) == 1);
    CHECK_NEAR(outU, testU, 1e-3f);
    CHECK_NEAR(outV, testV, 1e-3f);

    float curvedW = 0.0f, curvedR = 0.0f;
    screenPlacementForFov(60.0f, 3.0f, 0.50f, 1, &curvedW, &curvedR);
    float curvedH = curvedW * (9.0f / 16.0f);
    Vec3 ptCurved = screenPoint(testU, testV, tiltedFlat, curvedW, curvedH, curvedR, 1);
    Vec3 cDir = vecNorm(vecSub(ptCurved, head));
    Vec3 cZ = { -cDir.x, -cDir.y, -cDir.z };
    Vec3 cX = vecNorm(vecCross(worldUp, cZ));
    Vec3 cY = vecCross(cZ, cX);
    XrPosef aimCurved = { quatFromBasis(cX, cY, cZ), { 0.0f, 0.0f, 0.0f } };
    float cU = -1.0f, cV = -1.0f;
    CHECK(screenProject(aimCurved, tiltedFlat, curvedW, curvedH, curvedR, 1, &cU, &cV) == 1);
    CHECK_NEAR(cU, testU, 1e-3f);
    CHECK_NEAR(cV, testV, 1e-3f);
}

// G2: Drag sequence (sphere drag & move bar), save/restore round-trip, recentre, and setting OFF.
static void testG2DragSequenceSaveRestoreRecentreAndSettingOff(void) {
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    const float deg2rad = (float)M_PI / 180.0f;

    XrPosef startScreen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.2f, -0.2f, -0.3f } };

    // 1. Continuous sphere drag upward to +40 deg with faceViewer ON:
    //    normal continuously points at headPos with zero roll, distance stays 3.0 m.
    //    The start pose already faces the head square, so there is nothing to ease out.
    XrPosef dragged = startScreen;
    ScreenLevel lvl;
    screenLevelBegin(&lvl, SCREEN_DRAG_FACE, startScreen, grabAim.orientation, head, 0);
    for (int deg = 10; deg <= 40; deg += 10) {
        XrPosef curAim = grabAim;
        // Positive rotation around +X pitches aim -Z upward to +Y!
        curAim.orientation = axisAngleQuat(xLocal, (float)deg * deg2rad);
        dragged = screenSphereDragLevel(&lvl, startScreen, grabAim, curAim, head, head,
                                        (int64_t)deg * 11000000LL);
        float d = sqrtf(dragged.position.x * dragged.position.x
                        + dragged.position.y * dragged.position.y
                        + dragged.position.z * dragged.position.z);
        CHECK_NEAR(d, 3.0f, 1e-3f);
        Vec3 pos = { dragged.position.x, dragged.position.y, dragged.position.z };
        Vec3 n = quatRotate(dragged.orientation, zLocal);
        Vec3 r = quatRotate(dragged.orientation, xLocal);
        Vec3 expectedN = vecNorm(vecSub(head, pos));
        CHECK_NEAR(n.x, expectedN.x, 1e-4f);
        CHECK_NEAR(n.y, expectedN.y, 1e-4f);
        CHECK_NEAR(n.z, expectedN.z, 1e-4f);
        CHECK_NEAR(r.y, 0.0f, 1e-5f);
    }
    CHECK_NEAR(dragged.position.y, 3.0f * sinf(40.0f * deg2rad), 1e-3f);

    // 2. Move-bar drag upward (GRAB_MOVE) with faceViewer ON also tilts to face head with zero roll
    XrPosef barMoved = startScreen;
    float placedDist = 3.0f;
    Vec3 carryUp = { 0.0f, 1.0f, 0.0f }; // +2.0 m up (scale 2.0)
    screenLevelBegin(&lvl, SCREEN_DRAG_FACE, startScreen, grabAim.orientation, head, 0);
    screenGrabMoveStepLevel(&lvl, 1, startScreen, grabAim, grabAim, carryUp, 2.0f,
                            head, 11000000LL, &barMoved, &placedDist);
    Vec3 barPos = { barMoved.position.x, barMoved.position.y, barMoved.position.z };
    Vec3 barN = quatRotate(barMoved.orientation, zLocal);
    Vec3 barR = quatRotate(barMoved.orientation, xLocal);
    Vec3 barExpN = vecNorm(vecSub(head, barPos));
    CHECK(barN.y < -0.5f); // pitched downward toward head
    CHECK_NEAR(barN.x, barExpN.x, 1e-4f);
    CHECK_NEAR(barN.y, barExpN.y, 1e-4f);
    CHECK_NEAR(barN.z, barExpN.z, 1e-4f);
    CHECK_NEAR(barR.y, 0.0f, 1e-5f);

    // 3. Save/restore round-trip:
    //    - Full saved pose restored with faceViewer ON preserves exact tilted orientation.
    //    - Legacy saved vertical elevated pose upgrades to face viewer when faceViewer ON.
    //    - Saved pose restored with faceViewer OFF is a no-op (exact pre-G2 main behavior).
    XrPosef restored = dragged;
    screenApplyFaceViewerPose(&restored, head, 0.0f, 1);
    Vec3 nSaved = quatRotate(dragged.orientation, zLocal);
    Vec3 nRest = quatRotate(restored.orientation, zLocal);
    CHECK_NEAR(nRest.x, nSaved.x, 1e-5f);
    CHECK_NEAR(nRest.y, nSaved.y, 1e-5f);
    CHECK_NEAR(nRest.z, nSaved.z, 1e-5f);

    XrPosef legacyElevatedVertical = { { 0.0f, 0.0f, 0.0f, 1.0f }, dragged.position };
    screenApplyFaceViewerPose(&legacyElevatedVertical, head, 0.0f, 1);
    Vec3 nUpgraded = quatRotate(legacyElevatedVertical.orientation, zLocal);
    CHECK_NEAR(nUpgraded.y, -sinf(40.0f * deg2rad), 1e-4f);

    XrPosef restoredOff = dragged;
    screenApplyFaceViewerPose(&restoredOff, head, 0.0f, 0);
    Vec3 nRestOff = quatRotate(restoredOff.orientation, zLocal);
    CHECK_NEAR(nRestOff.x, nSaved.x, 1e-5f);
    CHECK_NEAR(nRestOff.y, nSaved.y, 1e-5f);
    CHECK_NEAR(nRestOff.z, nSaved.z, 1e-5f);

    // 4. A1: Recentre keeps main's height (out.position.y == dragged.position.y), zeroes x,
    //    sets z = -hypot(x, z), and tilts to face viewer from canonical origin when faceActive == 1.
    XrPosef rec = screenRecentrePose(dragged, 1);
    CHECK_NEAR(rec.position.x, 0.0f, 1e-5f);
    CHECK_NEAR(rec.position.y, dragged.position.y, 1e-5f);
    float expectedZ = -hypotf(dragged.position.x, dragged.position.z);
    CHECK_NEAR(rec.position.z, expectedZ, 1e-4f);
    Vec3 recPos = { rec.position.x, rec.position.y, rec.position.z };
    Vec3 nRec = quatRotate(rec.orientation, zLocal);
    Vec3 rRec = quatRotate(rec.orientation, xLocal);
    Vec3 expRecN = vecNorm(vecSub(head, recPos));
    CHECK_NEAR(nRec.x, expRecN.x, 1e-4f);
    CHECK_NEAR(nRec.y, expRecN.y, 1e-4f);
    CHECK_NEAR(nRec.z, expRecN.z, 1e-4f);
    CHECK_NEAR(rRec.y, 0.0f, 1e-5f);

    // 5. Setting OFF: sphere drag & move-bar drag keep screen strictly vertical (old behavior)
    XrPosef aimUp40 = grabAim;
    aimUp40.orientation = axisAngleQuat(xLocal, 40.0f * deg2rad);
    screenLevelBegin(&lvl, SCREEN_DRAG_LEVEL, startScreen, grabAim.orientation, head, 0);
    XrPosef draggedOff = screenSphereDragLevel(&lvl, startScreen, grabAim, aimUp40, head, head,
                                               11000000LL);
    CHECK_NEAR(draggedOff.position.y, 3.0f * sinf(40.0f * deg2rad), 1e-3f);
    Vec3 nOff = quatRotate(draggedOff.orientation, zLocal);
    CHECK_NEAR(nOff.y, 0.0f, 1e-5f);
    CHECK_NEAR(nOff.z, 1.0f, 1e-4f);

    XrPosef barMovedOff = startScreen;
    screenLevelBegin(&lvl, SCREEN_DRAG_LEVEL, startScreen, grabAim.orientation, head, 0);
    screenGrabMoveStepLevel(&lvl, 1, startScreen, grabAim, grabAim, carryUp, 2.0f,
                            head, 11000000LL, &barMovedOff, &placedDist);
    Vec3 barNOff = quatRotate(barMovedOff.orientation, zLocal);
    CHECK_NEAR(barNOff.y, 0.0f, 1e-5f);
}

// Angle between two orientations, radians
static float quatAngleBetween(XrQuaternionf a, XrQuaternionf b) {
    // atan2 of the vector part, not acos(w): acos loses everything near zero in float (one
    // ulp under w = 1 is already 0.04 deg), so a check for "no turn" depended on the libm
    XrQuaternionf d = quatMul(quatConj(a), b);
    float v = sqrtf(d.x * d.x + d.y * d.y + d.z * d.z);
    return 2.0f * atan2f(v, fabsf(d.w));
}

// The screen as the viewer sees it: square to the head with no roll. Its normal points at the
// head (FACE) or level at it (LEVEL, pitch held), its left and right edges sit at one height
// and one distance from the head, flat or curved.
static void checkSquareToHead(XrPosef pose, Vec3 head, int mode, float heldPitch,
                              float width, float height, float radius, int curved) {
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 pos = { pose.position.x, pose.position.y, pose.position.z };
    Vec3 n = quatRotate(pose.orientation, zLocal);
    Vec3 r = quatRotate(pose.orientation, xLocal);
    Vec3 toHead = vecNorm(vecSub(head, pos));
    CHECK_NEAR(r.y, 0.0f, 1e-5f);
    CHECK_NEAR(screenPoseRoll(pose.orientation), 0.0f, 1e-4f);
    // Horizontally the normal always points at the head
    float nh = sqrtf(n.x * n.x + n.z * n.z);
    float th = sqrtf(toHead.x * toHead.x + toHead.z * toHead.z);
    CHECK_NEAR((n.x * toHead.x + n.z * toHead.z) / (nh * th), 1.0f, 1e-5f);
    if (mode == SCREEN_DRAG_FACE) {
        float want = screenAutoFacingPitch(pos, head);
        if (want > SCREEN_LEVEL_PITCH_MAX_RAD) {
            want = SCREEN_LEVEL_PITCH_MAX_RAD;
        }
        if (want < -SCREEN_LEVEL_PITCH_MAX_RAD) {
            want = -SCREEN_LEVEL_PITCH_MAX_RAD;
        }
        CHECK_NEAR(screenPosePitch(pose.orientation), want, 1e-4f);
        if (fabsf(want) < SCREEN_LEVEL_PITCH_MAX_RAD) {
            CHECK_NEAR(vecDot(n, toHead), 1.0f, 1e-5f);
        }
    }
    else {
        CHECK_NEAR(screenPosePitch(pose.orientation), heldPitch, 1e-4f);
    }
    Vec3 left = screenPoint(0.0f, 0.5f, pose, width, height, radius, curved);
    Vec3 right = screenPoint(1.0f, 0.5f, pose, width, height, radius, curved);
    CHECK_NEAR(left.y, right.y, 1e-4f);
    float dl = sqrtf(vecDot(vecSub(left, head), vecSub(left, head)));
    float dr = sqrtf(vecDot(vecSub(right, head), vecSub(right, head)));
    CHECK_NEAR(dl, dr, 1e-3f);
}

// Report 1: the screen faces the viewer while it is dragged and after it is let go. Any drag
// (sphere or bar, controller rolled, pitched or turned right round) leaves it with no roll and
// its normal at the live head within the pitch clamp, in FACE and LEVEL, flat and curved, with
// the head on the origin (world or head locked) or moved off it. Void and passthrough are the
// same case (neither is a room); a room pins the screen to its wall and is never dragged.
static void testScreenDragSquaresUpToTheViewer(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const int64_t frameNs = 11111111LL;
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };

    CHECK(screenDragOrientMode(1, 0, 1) == SCREEN_DRAG_FACE);
    CHECK(screenDragOrientMode(1, 0, 0) == SCREEN_DRAG_LEVEL);
    CHECK(screenDragOrientMode(1, 1, 1) == SCREEN_DRAG_LEVEL);
    CHECK(screenFaceViewerActive(1, 1, 1) == 0);

    Vec3 heads[2] = { { 0.0f, 0.0f, 0.0f }, { 0.25f, -0.35f, 0.3f } };
    for (int mode = SCREEN_DRAG_LEVEL; mode <= SCREEN_DRAG_FACE; mode++) {
        for (int curved = 0; curved <= 1; curved++) {
            for (int hi = 0; hi < 2; hi++) {
                Vec3 head = heads[hi];
                float width = 2.4f, height = 1.35f, radius = curved ? 3.0f : 0.0f;
                // Picked up turned off square: a cog Tilt of 12 deg and a Rotate of 30 deg
                XrPosef start = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.3f, 0.4f, -3.0f } };
                start.orientation = quatNorm(quatMul(
                        axisAngleQuat(yLocal, -5.0f * deg2rad),
                        quatMul(axisAngleQuat(xLocal, 12.0f * deg2rad),
                                axisAngleQuat(zLocal, 30.0f * deg2rad))));
                float heldPitch = screenPosePitch(start.orientation);
                // The controller is held rolled 35 deg and pitched down 10 deg
                XrPosef grabAim = { quatNorm(quatMul(axisAngleQuat(xLocal, -10.0f * deg2rad),
                                                     axisAngleQuat(zLocal, 35.0f * deg2rad))),
                                    { 0.2f, -0.3f, -0.35f } };

                for (int bar = 0; bar <= 1; bar++) {
                    ScreenLevel lvl;
                    screenLevelBegin(&lvl, mode, start, grabAim.orientation, head, 0);
                    XrPosef pose = start;
                    float dist = 3.0f;
                    XrQuaternionf prevQ = start.orientation;
                    float worstStep = 0.0f;
                    // Sweep: right 40 deg, up 35 deg, wrist rolled a further 50 deg on the way
                    for (int i = 0; i <= 60; i++) {
                        float k = (float)i / 60.0f;
                        XrPosef aim = grabAim;
                        aim.orientation = quatNorm(quatMul(
                                axisAngleQuat(yLocal, -40.0f * deg2rad * k),
                                quatMul(axisAngleQuat(xLocal, (-10.0f + 35.0f * k) * deg2rad),
                                        axisAngleQuat(zLocal, (35.0f + 50.0f * k) * deg2rad))));
                        aim.position.x += 0.1f * k;
                        int64_t now = (int64_t)i * frameNs;
                        if (bar) {
                            screenGrabMoveStepLevel(&lvl, 0, start, grabAim, aim,
                                                    (Vec3){ 0.0f, 0.0f, 0.0f }, 1.0f, head, now,
                                                    &pose, &dist);
                        }
                        else {
                            pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head,
                                                         now);
                        }
                        if (i == 0) {
                            // No jump at the grab: the first frame is the pose picked up
                            CHECK(quatAngleBetween(pose.orientation, start.orientation) < 1e-4f);
                        }
                        float step = quatAngleBetween(prevQ, pose.orientation);
                        if (step > worstStep) {
                            worstStep = step;
                        }
                        prevQ = pose.orientation;
                    }
                    // A 30 deg roll and a few degrees of tilt eased out over 0.3 s plus the
                    // sweep itself: never more than 2 deg in one 90 Hz frame
                    CHECK(worstStep < 2.0f * deg2rad);
                    checkSquareToHead(pose, head, mode, heldPitch, width, height, radius, curved);
                    if (!bar) {
                        Vec3 off = vecSub((Vec3){ pose.position.x, pose.position.y,
                                                  pose.position.z }, head);
                        Vec3 off0 = vecSub((Vec3){ start.position.x, start.position.y,
                                                   start.position.z }, head);
                        CHECK_NEAR(sqrtf(vecDot(off, off)), sqrtf(vecDot(off0, off0)), 1e-4f);
                    }
                    // Released at rest: nothing left to settle
                    CHECK(screenLevelRelease(&lvl, pose, head) == 0);
                    CHECK(lvl.active == 0);
                }
            }
        }
    }

    // Rolling the wrist about the ray moves nothing; main's drag swung the screen round with it
    {
        Vec3 head = { 0.0f, 0.0f, 0.0f };
        XrPosef start = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.8f, -0.2f, -2.5f } };
        XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.2f, -0.3f, -0.35f } };
        XrPosef twisted = grabAim;
        twisted.orientation = axisAngleQuat(zLocal, 60.0f * deg2rad);
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        XrPosef sphere = screenSphereDragLevel(&lvl, start, grabAim, twisted, head, head, 0);
        CHECK_NEAR(sphere.position.x, start.position.x, 1e-5f);
        CHECK_NEAR(sphere.position.y, start.position.y, 1e-5f);
        CHECK_NEAR(sphere.position.z, start.position.z, 1e-5f);
        XrPosef barPose = start;
        float d = 0.0f;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        screenGrabMoveStepLevel(&lvl, 0, start, grabAim, twisted, (Vec3){ 0.0f, 0.0f, 0.0f },
                                1.0f, head, 0, &barPose, &d);
        CHECK_NEAR(barPose.position.x, start.position.x, 1e-5f);
        CHECK_NEAR(barPose.position.y, start.position.y, 1e-5f);
        CHECK_NEAR(barPose.position.z, start.position.z, 1e-5f);
        XrPosef mainSphere = screenSphereDrag(start, grabAim, twisted, head, 0.0f, 0.0f);
        CHECK(fabsf(mainSphere.position.x - start.position.x) > 0.1f);
    }

    // Turned right round with the screen, and up through the pitch clamp: the turret keeps the
    // distance, never jumps, and the screen stays square to the head with no roll
    {
        Vec3 head = { 0.0f, 0.0f, 0.0f };
        XrPosef start = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -2.0f } };
        XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.2f, -0.3f, -0.35f } };
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        Vec3 prev = { 0.0f, 0.0f, -2.0f };
        float worstMove = 0.0f;
        XrPosef pose = start;
        for (int deg = 0; deg <= 360; deg += 2) {
            XrPosef aim = grabAim;
            aim.orientation = axisAngleQuat(yLocal, (float)deg * deg2rad);
            pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head,
                                         (int64_t)deg * frameNs);
            Vec3 p = { pose.position.x, pose.position.y, pose.position.z };
            float mv = sqrtf(vecDot(vecSub(p, prev), vecSub(p, prev)));
            if (mv > worstMove) {
                worstMove = mv;
            }
            prev = p;
            CHECK_NEAR(sqrtf(vecDot(p, p)), 2.0f, 1e-4f);
            CHECK_NEAR(p.y, 0.0f, 1e-4f);
            checkSquareToHead(pose, head, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
        }
        // 2 deg of arc at 2 m is 7 cm
        CHECK(worstMove < 0.08f);
        // Up to 88 deg: the screen stops pitching at the clamp and keeps its heading
        XrPosef up88 = grabAim;
        up88.orientation = axisAngleQuat(xLocal, 88.0f * deg2rad);
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        pose = screenSphereDragLevel(&lvl, start, grabAim, up88, head, head, SCREEN_LEVEL_EASE_NS);
        CHECK_NEAR(pose.position.y, 2.0f * sinf(88.0f * deg2rad), 1e-3f);
        checkSquareToHead(pose, head, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
        CHECK_NEAR(screenPosePitch(pose.orientation), -SCREEN_LEVEL_PITCH_MAX_RAD, 1e-4f);
        // Near the zenith the heading the screen squares up with is held, so jitter there
        // cannot spin the screen round the head, and the screen goes no further than the aim
        float heldYaw = lvl.faceYaw;
        CHECK(lvl.yawHeld == 1);
        XrPosef nearZenith = grabAim;
        nearZenith.orientation = quatNorm(quatMul(axisAngleQuat(yLocal, 2.0f),
                                                  axisAngleQuat(xLocal, 87.0f * deg2rad)));
        XrPosef jittered = screenSphereDragLevel(&lvl, start, grabAim, nearZenith, head, head,
                                                 SCREEN_LEVEL_EASE_NS + frameNs);
        CHECK_NEAR(lvl.faceYaw, heldYaw, 1e-6f);
        CHECK(quatAngleBetween(pose.orientation, jittered.orientation) < 1.5f * deg2rad);
        Vec3 jp = { jittered.position.x - pose.position.x, jittered.position.y - pose.position.y,
                    jittered.position.z - pose.position.z };
        Vec3 ahead = { 0.0f, 0.0f, -1.0f };
        float aimArc = acosf(fminf(1.0f, vecDot(quatRotate(up88.orientation, ahead),
                                                quatRotate(nearZenith.orientation, ahead))));
        CHECK(sqrtf(vecDot(jp, jp)) <= 1.4f * 2.0f * aimArc + 1e-4f);
    }

    // Let go halfway through the ease: it finishes on its own toward the head as it was at the
    // release, without a jump, lands exactly square and asks for the pose to be saved
    {
        Vec3 head = { 0.1f, -0.2f, 0.15f };
        XrPosef start = { { 0.0f, 0.0f, 0.0f, 1.0f }, { -0.4f, 0.6f, -2.6f } };
        start.orientation = quatNorm(axisAngleQuat(zLocal, -25.0f * deg2rad));
        XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.2f, -0.3f, -0.35f } };
        XrPosef aim = grabAim;
        aim.orientation = axisAngleQuat(yLocal, 6.0f * deg2rad);
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        XrPosef pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head,
                                             SCREEN_LEVEL_EASE_NS / 2);
        CHECK(fabsf(screenPoseRoll(pose.orientation)) > 5.0f * deg2rad);
        CHECK(screenLevelRelease(&lvl, pose, head) == 1);
        XrQuaternionf prevQ = pose.orientation;
        int landed = 0, landedAt = -1;
        Vec3 headLater = { 0.6f, 0.3f, -0.4f };  // the head moving after the release is ignored
        for (int i = 1; i <= 40 && !landed; i++) {
            int64_t now = SCREEN_LEVEL_EASE_NS / 2 + (int64_t)i * frameNs;
            (void)headLater;
            landed = screenLevelSettle(&lvl, &pose, now);
            CHECK(quatAngleBetween(prevQ, pose.orientation) < 2.0f * deg2rad);
            prevQ = pose.orientation;
            if (landed) {
                landedAt = i;
            }
        }
        CHECK(landed == 1);
        CHECK(landedAt > 5 && landedAt <= 15);
        CHECK(lvl.active == 0);
        checkSquareToHead(pose, head, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
        // Settled: further frames leave it alone
        XrPosef still = pose;
        CHECK(screenLevelSettle(&lvl, &pose, SCREEN_LEVEL_EASE_NS * 4) == 0);
        CHECK(memcmp(&still, &pose, sizeof(XrPosef)) == 0);

        // Something else turning the screen during the settle (recentre, cog, restore) wins
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
        pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head, frameNs);
        CHECK(screenLevelRelease(&lvl, pose, head) == 1);
        pose.orientation = axisAngleQuat(yLocal, 0.3f);
        XrPosef external = pose;
        CHECK(screenLevelSettle(&lvl, &pose, 2 * frameNs) == 0);
        CHECK(lvl.active == 0);
        CHECK(memcmp(&external, &pose, sizeof(XrPosef)) == 0);

        // Focus lost mid-ease: lands square at once
        screenLevelBegin(&lvl, SCREEN_DRAG_LEVEL, start, grabAim.orientation, head, 0);
        pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head, frameNs);
        CHECK(fabsf(screenPoseRoll(pose.orientation)) > 5.0f * deg2rad);
        screenLevelSnap(&lvl, &pose, head);
        CHECK(lvl.active == 0);
        checkSquareToHead(pose, head, SCREEN_DRAG_LEVEL, 0.0f, 1.6f, 0.9f, 0.0f, 0);
    }
}

// Part A review fixes: A1 (cog Tilt offset, Rotate roll preservation, single reference point,
// Height re-tilt, recentre height), A2 (local playback only / PC streaming byte-identical to main),
// A7 (active holding hand owns stick + badge; whole-disc 2 cm occlusion hysteresis),
// A12 (single haptic tick at FOV 30/90 limit until stick returns to centre + dimmed badge direction).
static void testPartAReviewFixesA1A2A7A12(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 origin = screenPlacementOrigin();

    // --- A2: G2 active ONLY for localMedia && !inRoom && pref ---
    CHECK(screenFaceViewerActive(1, 0, 1) == 1);
    CHECK(screenFaceViewerActive(0, 0, 1) == 0); // PC streaming ignores pref!
    CHECK(screenFaceViewerActive(1, 1, 1) == 0); // Room mode ignores pref!
    CHECK(screenFaceViewerActive(1, 0, 0) == 0); // Setting OFF!
    CHECK(screenFaceViewerActive(0, 1, 1) == 0);

    // PC streaming (faceActive == 0) is byte-for-byte identical to pre-G2 main helpers:
    // sphere drag, move-bar drag, restore, and recentre preserve arbitrary cog Tilt + Rotate roll.
    float cogTilt = 18.0f * deg2rad;
    float cogRoll = -25.0f * deg2rad;
    XrQuaternionf tiltedRolledQ = quatNorm(quatMul(
            axisAngleQuat(yLocal, 12.0f * deg2rad),
            quatMul(axisAngleQuat(xLocal, cogTilt), axisAngleQuat(zLocal, cogRoll))));
    XrPosef pcScreen = { tiltedRolledQ, { -0.6f, 0.9f, -2.8f } };
    XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.1f, -0.2f, -0.3f } };
    XrPosef curAim = grabAim;
    curAim.orientation = axisAngleQuat(xLocal, 22.0f * deg2rad);
    Vec3 shiftedHead = { 0.12f, 0.18f, -0.09f };

    // PC streaming drags with main's helpers (SCREEN_DRAG_HOLD), whatever the setting or
    // environment, and those hold the grab's tilt and roll and turn only the yaw to the head
    CHECK(screenDragOrientMode(0, 0, 1) == SCREEN_DRAG_HOLD);
    CHECK(screenDragOrientMode(0, 0, 0) == SCREEN_DRAG_HOLD);
    CHECK(screenDragOrientMode(0, 1, 1) == SCREEN_DRAG_HOLD);
    XrPosef pcSphere = screenSphereDrag(pcScreen, grabAim, curAim, shiftedHead, cogTilt, cogRoll);
    CHECK_NEAR(screenPosePitch(pcSphere.orientation), cogTilt, 1e-4f);
    CHECK_NEAR(screenPoseRoll(pcSphere.orientation), cogRoll, 1e-4f);
    Vec3 pcSpherePos = { pcSphere.position.x, pcSphere.position.y, pcSphere.position.z };
    CHECK_NEAR(screenPoseYaw(pcSphere.orientation),
               screenAutoFacingYaw(pcSpherePos, shiftedHead, 0.0f), 1e-4f);
    // Main's sphere drag turns the offset by the aim's whole rotation
    Vec3 pcOff = vecSub((Vec3){ pcScreen.position.x, pcScreen.position.y, pcScreen.position.z },
                        shiftedHead);
    Vec3 pcTurned = quatRotate(quatMul(curAim.orientation, quatConj(grabAim.orientation)), pcOff);
    CHECK_NEAR(pcSphere.position.x, shiftedHead.x + pcTurned.x, 1e-4f);
    CHECK_NEAR(pcSphere.position.y, shiftedHead.y + pcTurned.y, 1e-4f);
    CHECK_NEAR(pcSphere.position.z, shiftedHead.z + pcTurned.z, 1e-4f);

    XrPosef pcMove = pcScreen;
    float dMove = 3.0f;
    Vec3 carry = { 0.2f, 0.4f, -0.1f };
    screenGrabMoveStep(1, pcScreen, grabAim, curAim, carry, 2.0f, shiftedHead, cogTilt, cogRoll,
                       &pcMove, &dMove);
    CHECK_NEAR(pcMove.position.x, pcScreen.position.x + 0.4f, 1e-5f);
    CHECK_NEAR(pcMove.position.y, pcScreen.position.y + 0.8f, 1e-5f);
    CHECK_NEAR(pcMove.position.z, pcScreen.position.z - 0.2f, 1e-5f);
    CHECK_NEAR(screenPosePitch(pcMove.orientation), cogTilt, 1e-4f);
    CHECK_NEAR(screenPoseRoll(pcMove.orientation), cogRoll, 1e-4f);
    CHECK_NEAR(dMove, screenPlacedDistanceFromOrigin(pcMove), 1e-6f);

    XrPosef pcRecMain = poseRecentred(pcScreen);
    XrPosef pcRecNew = screenRecentrePose(pcScreen, screenFaceViewerActive(0, 0, 1));
    CHECK(memcmp(&pcRecMain, &pcRecNew, sizeof(XrPosef)) == 0);

    XrPosef pcRestored = pcScreen;
    screenApplyFaceViewerPose(&pcRestored, origin, 0.0f, screenFaceViewerActive(0, 0, 1));
    CHECK(memcmp(&pcScreen, &pcRestored, sizeof(XrPosef)) == 0);

    // --- A1: Setting ON preserves Rotate (roll), treats cog Tilt as offset on auto-pitch,
    //         re-tilts on cog Height, uses ONE canonical reference point so restore == drag,
    //         and keeps main's recentre height. ---
    XrPosef localScreen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    float tiltOff = 0.0f;
    // Set cog Rotate = +30 deg, then cog Tilt offset = +12 deg at eye level
    localScreen.orientation = quatNorm(axisAngleQuat(zLocal, 30.0f * deg2rad));
    screenCogApplyTiltRad(&localScreen, origin, 1, 12.0f * deg2rad, &tiltOff);
    CHECK_NEAR(tiltOff, 12.0f * deg2rad, 1e-5f);
    CHECK_NEAR(screenPoseRoll(localScreen.orientation), 30.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenCogReadTiltRad(localScreen, origin, 1, 40.0f * deg2rad), 12.0f * deg2rad, 1e-4f);

    // Cog Height slider moves Y up to +1.5 m -> auto-pitch tilts down by atan2(-1.5, 3) = -26.57 deg,
    // while preserving the +12 deg Tilt offset and +30 deg Rotate roll!
    screenCogApplyHeightY(&localScreen, origin, 1, 1.5f, &tiltOff);
    float autoAt15 = screenAutoFacingPitch((Vec3){ 0.0f, 1.5f, -3.0f }, origin);
    CHECK_NEAR(screenPosePitch(localScreen.orientation), autoAt15 + 12.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenPoseRoll(localScreen.orientation), 30.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenCogReadTiltRad(localScreen, origin, 1, 40.0f * deg2rad), 12.0f * deg2rad, 1e-4f);

    // Drag (superseded expectation): a local drag now squares the screen up to the LIVE head
    // with no roll, easing the +12 deg Tilt offset and +30 deg Rotate out instead of carrying
    // them through the drag. The grab itself turns nothing (no jump) and what the drag lands
    // on restores identically.
    float gRoll = screenPoseRoll(localScreen.orientation);
    ScreenLevel lvlA1;
    screenLevelBegin(&lvlA1, SCREEN_DRAG_FACE, localScreen, grabAim.orientation, shiftedHead, 0);
    XrPosef grabbedA1 = screenSphereDragLevel(&lvlA1, localScreen, grabAim, grabAim, shiftedHead,
                                              shiftedHead, 0);
    CHECK_NEAR(screenPoseRoll(grabbedA1.orientation), gRoll, 1e-4f);
    CHECK_NEAR(fabsf(quatMul(quatConj(grabbedA1.orientation), localScreen.orientation).w), 1.0f,
               1e-6f);
    XrPosef draggedA1 = screenSphereDragLevel(&lvlA1, localScreen, grabAim, curAim, shiftedHead,
                                              shiftedHead, SCREEN_LEVEL_EASE_NS);
    Vec3 draggedA1Pos = { draggedA1.position.x, draggedA1.position.y, draggedA1.position.z };
    Vec3 nToHead = vecNorm(vecSub(shiftedHead, draggedA1Pos));
    Vec3 nDragA1 = quatRotate(draggedA1.orientation, zLocal);
    CHECK_NEAR(screenPoseRoll(draggedA1.orientation), 0.0f, 1e-4f);
    CHECK_NEAR(vecDot(nDragA1, nToHead), 1.0f, 1e-5f);

    XrPosef restoredA1 = draggedA1;
    float recTiltOff = screenCogReadTiltRad(restoredA1, origin, 1, 40.0f * deg2rad);
    screenApplyFaceViewerPose(&restoredA1, origin, recTiltOff, 1);
    Vec3 nRestA1 = quatRotate(restoredA1.orientation, zLocal);
    Vec3 rDragA1 = quatRotate(draggedA1.orientation, xLocal);
    Vec3 rRestA1 = quatRotate(restoredA1.orientation, xLocal);
    // Restore re-aims the yaw at the origin, the seat the next session starts from; pitch
    // and roll come back exactly
    CHECK_NEAR(screenPosePitch(restoredA1.orientation), screenPosePitch(draggedA1.orientation),
               1e-4f);
    CHECK_NEAR(screenPoseRoll(restoredA1.orientation), 0.0f, 1e-4f);
    CHECK_NEAR(rRestA1.y, 0.0f, 1e-5f);
    CHECK_NEAR(rDragA1.y, 0.0f, 1e-5f);
    CHECK_NEAR(vecDot(nRestA1, vecNorm(vecSub(origin, draggedA1Pos))),
               cosf(screenPosePitch(draggedA1.orientation)
                    - screenAutoFacingPitch(draggedA1Pos, origin)), 1e-4f);

    // Move-bar drag with a shifted live headPos: square to that head, no roll, once eased
    XrPosef barA1 = localScreen;
    float barDist = 3.0f;
    screenLevelBegin(&lvlA1, SCREEN_DRAG_FACE, localScreen, grabAim.orientation, shiftedHead, 0);
    screenGrabMoveStepLevel(&lvlA1, 1, localScreen, grabAim, grabAim, (Vec3){ 0.5f, 0.3f, 0.0f },
                            2.0f, shiftedHead, SCREEN_LEVEL_EASE_NS + 1, &barA1, &barDist);
    Vec3 barA1Pos = { barA1.position.x, barA1.position.y, barA1.position.z };
    CHECK_NEAR(screenPoseRoll(barA1.orientation), 0.0f, 1e-4f);
    CHECK_NEAR(vecDot(quatRotate(barA1.orientation, zLocal),
                      vecNorm(vecSub(shiftedHead, barA1Pos))), 1.0f, 1e-5f);

    // Recentre with Setting ON keeps main's height AND preserves a cog tilt offset + roll.
    // Taken off a screen set by the cog off to the side, since a drag no longer keeps them.
    XrPosef sideA1 = localScreen;
    sideA1.position.x = 1.0f;
    sideA1.position.y = 0.8f;
    screenApplyFaceViewerPose(&sideA1, origin, 12.0f * deg2rad, 1);
    CHECK_NEAR(screenPoseRoll(sideA1.orientation), 30.0f * deg2rad, 1e-4f);
    XrPosef recA1 = screenRecentrePose(sideA1, 1);
    CHECK_NEAR(recA1.position.x, 0.0f, 1e-5f);
    CHECK_NEAR(recA1.position.y, sideA1.position.y, 1e-5f);
    CHECK_NEAR(screenPoseRoll(recA1.orientation), 30.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenCogReadTiltRad(recA1, origin, 1, 40.0f * deg2rad), 12.0f * deg2rad, 1e-4f);

    // Live toggle OFF -> ON round-trip preserves tilt offset + roll
    XrPosef toggled = sideA1;
    float capturedOff = screenCogReadTiltRad(toggled, origin, 1, 40.0f * deg2rad);
    screenToggleFaceViewerPose(&toggled, origin, capturedOff, 0);
    CHECK_NEAR(screenPosePitch(toggled.orientation), 12.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenPoseRoll(toggled.orientation), 30.0f * deg2rad, 1e-4f);
    screenToggleFaceViewerPose(&toggled, origin, capturedOff, 1);
    CHECK_NEAR(screenCogReadTiltRad(toggled, origin, 1, 40.0f * deg2rad), 12.0f * deg2rad, 1e-4f);
    CHECK_NEAR(screenPoseRoll(toggled.orientation), 30.0f * deg2rad, 1e-4f);

    // --- A7: Active holding controller hand owns stick adjust & badge; whole-disc 2 cm hysteresis ---
    int bothCtrl[2] = { 1, 1 };
    int noSwallow[2] = { 0, 0 };
    int leftTrig[2] = { 1, 0 };
    int rightTrig[2] = { 0, 1 };
    int noHold[2] = { 0, 0 };
    int leftGrip[2] = { 1, 0 };
    // Left trigger on screen -> left hand (0) owns stick & badge
    int hL = screenResolveAdjustControllerHand(-1, 1, 0, 0, 0, SCREEN_GRIP_IDLE,
                                               SCREEN_TARGET_SCREEN, bothCtrl,
                                               leftTrig, noSwallow, noHold, 0);
    CHECK(hL == 0);
    // Right trigger on screen -> right hand (1) owns stick & badge
    int hR = screenResolveAdjustControllerHand(-1, 1, 0, 0, 0, SCREEN_GRIP_IDLE,
                                               SCREEN_TARGET_SCREEN, bothCtrl,
                                               rightTrig, noSwallow, noHold, 1);
    CHECK(hR == 1);
    // While actively adjusting with left hand, stays latched to left even if right trigger also presses
    int bothTrig[2] = { 1, 1 };
    int hLatched = screenResolveAdjustControllerHand(0, 1, 1, 0, 0, SCREEN_GRIP_IDLE,
                                                     SCREEN_TARGET_SCREEN, bothCtrl,
                                                     bothTrig, noSwallow, noHold, 1);
    CHECK(hLatched == 0);
    // Left grip on screen -> left hand owns sphere drag / grip adjust
    int hLGrip = screenResolveAdjustControllerHand(-1, 1, 0, 0, 0, SCREEN_GRIP_SPHERE,
                                                   SCREEN_TARGET_SCREEN, bothCtrl,
                                                   noHold, noSwallow, leftGrip, 0);
    CHECK(hLGrip == 0);

    // Whole-disc cover check with 2 cm hysteresis (enter radius = 5.0 cm, exit radius = 7.0 cm)
    XrPosef aimBadge = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, -0.06f, -0.34f } };
    // Unshifted badge sits at (0.0, 0.0, -0.50), facing +Z toward head (0,0,0), disc radius = 4.5 cm.
    XrPosef bp;
    int hystShifted = 0;
    // Ray at x = 0.047 m on badge plane (< 5.0 cm enter radius) -> enters shifted!
    Vec3 cEnter = { 0.047f * 6.0f, 0.0f, -0.50f * 6.0f };
    screenComputeStickBadgePose(aimBadge, origin, cEnter, 1, 0, &bp, &hystShifted);
    CHECK(hystShifted == 1);
    // Move ray to x = 0.060 m (between 5.0 cm enter and 7.0 cm exit) -> STAYS shifted (no flicker)!
    Vec3 cMid = { 0.060f * 6.0f, 0.0f, -0.50f * 6.0f };
    screenComputeStickBadgePose(aimBadge, origin, cMid, 1, 0, &bp, &hystShifted);
    CHECK(hystShifted == 1);
    // Move ray to x = 0.072 m (> 7.0 cm exit radius) -> unshifts cleanly!
    Vec3 cExit = { 0.072f * 6.0f, 0.0f, -0.50f * 6.0f };
    screenComputeStickBadgePose(aimBadge, origin, cExit, 1, 0, &bp, &hystShifted);
    CHECK(hystShifted == 0);
    // Move ray back to x = 0.060 m (still > 5.0 cm enter radius) -> STAYS unshifted!
    screenComputeStickBadgePose(aimBadge, origin, cMid, 1, 0, &bp, &hystShifted);
    CHECK(hystShifted == 0);

    // --- A12 + C2: One haptic tick at the distance limit (40 / 0.5 m), silence until stick centres ---
    // 12 / 110 deg are no limit: a screen at 12.2 deg pushed on out reaches 12 deg and keeps going
    // (it grows to hold 12 deg) with no tick and no FAR on the badge
    ScreenInputState st;
    screenInputInit(&st);
    ScreenInputResult res;
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.curFovDeg = 12.2f; // just above 12 deg min distance angular width
    f.curDistM = 3.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 1; i <= 25; i++) {
        f.nowNs = MS(1000 + i * 16);
        f.rStickY = 1.0f;
        f.rStickX = 0.0f;
        screenInputStep(&st, &f, &res);
        CHECK(res.hapticEvent != SCREEN_HAPTIC_LIMIT);
        CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) == 0);
    }
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MIN_DEG, 1e-2f);
    CHECK(res.distM > 3.1f);

    // Near the 40 m end: one tick there, and FAR held while it is pushed into it
    screenInputInit(&st);
    f = baseFrame(MS(1000), 0.016f);
    f.curFovDeg = 12.2f;
    f.curDistM = 39.5f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    int limitTicks = 0;
    for (int i = 1; i <= 25; i++) {
        f.nowNs = MS(1000 + i * 16);
        f.rStickY = 1.0f; // push farther -> 40 m
        f.rStickX = 0.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_LIMIT) {
            limitTicks++;
        }
        if (i >= 20) {
            // Badge MUST dim the FAR direction while blocked at 40 m
            CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) != 0);
        }
    }
    CHECK(limitTicks == 1); // Exactly ONE tick, never buzzes repeatedly!
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    // Still wider than 12 deg there: the width it had (12.05 deg at 40 m)
    CHECK_NEAR(res.fovDeg, screenFovFromFlatWidth(screenFlatWidth(12.2f, 39.5f), 40.0f), 1e-2f);

    // Return stick Y to centre -> latch resets, pushing forward again emits ONE tick
    f.nowNs = MS(1500);
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);

    f.nowNs = MS(1516);
    f.rStickY = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_LIMIT);
    f.nowNs = MS(1532);
    screenInputStep(&st, &f, &res);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);

    // Same for pulling nearer into the 0.5 m floor; 110 deg on the way is no limit
    screenInputInit(&st);
    f = baseFrame(MS(2000), 0.016f);
    f.curFovDeg = 109.8f;
    f.curDistM = 0.52f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);

    int nearTicks = 0;
    for (int i = 1; i <= 25; i++) {
        f.nowNs = MS(2000 + i * 16);
        f.rStickY = -1.0f; // pull nearer -> 0.5 m
        f.rStickX = 0.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_LIMIT) {
            nearTicks++;
        }
        if (i >= 20) {
            CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_NEAR) != 0);
        }
    }
    CHECK(nearTicks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MAX_DEG, 1e-2f);
}

// G1: Stick badge hold delay (120 ms), fade-in (100 ms), fade-out (150 ms), arming rules,
// 4-direction limit mask, controller-attached placement, and cursor occlusion shift.
static void testG1StickBadgeTimingArmingLimitsAndPose(void) {
    ScreenInputState st;
    screenInputInit(&st);
    ScreenStickBadgeState badge;
    screenStickBadgeReset(&badge);
    ScreenInputResult res;
    ScreenStickBadgeOut bout;

    // 1. Quick tap (< 120 ms) on trigger toggles play/pause and NEVER flashes badge
    ScreenInputFrame f = baseFrame(MS(1000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 1);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);
    CHECK_NEAR(bout.alpha, 0.0f, 1e-5f);

    f.nowNs = MS(1080); // 80 ms hold
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);

    f.nowNs = MS(1090); // release at 90 ms -> play/pause, still invisible
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.playPause == 1);
    CHECK(res.stickBadgeArmed == 0);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);

    // 2. Hold trigger >= 120 ms: stays hidden at 119 ms, fades in over 100 ms (120..220 ms),
    //    stays up across 350 ms (no old showHintToast!), fades out over 150 ms on release.
    f = baseFrame(MS(2000), 0.016f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);

    f.nowNs = MS(2119);
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);

    f.nowNs = MS(2120); // exact 120 ms threshold starts fade-in
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK_NEAR(bout.alpha, 0.0f, 1e-4f);

    f.nowNs = MS(2170); // 50 ms into 100 ms fade-in -> alpha = 0.5
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 1);
    CHECK_NEAR(bout.alpha, 0.5f, 1e-3f);

    f.nowNs = MS(2220); // 100 ms fade-in complete -> alpha = 1.0
    screenInputStep(&st, &f, &res);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 1);
    CHECK_NEAR(bout.alpha, 1.0f, 1e-4f);

    // Deflect stick while held -> exported to badge
    f.nowNs = MS(2400);
    f.rStickY = 0.8f;
    f.rStickX = -0.5f;
    screenInputStep(&st, &f, &res);
    CHECK(res.showHintToast == 0);
    CHECK(res.adjustActive == 1);
    CHECK(res.stickBadgeArmed == 1);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK_NEAR(bout.stickY, 0.8f, 1e-4f);
    CHECK_NEAR(bout.stickX, -0.5f, 1e-4f);

    // Release at 2500 ms -> 150 ms fade-out (halfway at 2575 ms, gone at 2650 ms)
    f.nowNs = MS(2500);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 0);
    screenStickBadgeStep(&badge, res.stickBadgeArmed, res.stickBadgeStickX, res.stickBadgeStickY,
                         res.stickBadgeLimits, f.nowNs, 1, &bout);
    CHECK(bout.visible == 1);
    CHECK_NEAR(bout.alpha, 1.0f, 1e-4f);

    f.nowNs = MS(2575);
    screenStickBadgeStep(&badge, 0, 0.0f, 0.0f, 0, f.nowNs, 1, &bout);
    CHECK(bout.visible == 1);
    CHECK_NEAR(bout.alpha, 0.5f, 1e-3f);
    CHECK_NEAR(bout.stickX, 0.0f, 1e-5f);
    CHECK_NEAR(bout.stickY, 0.0f, 1e-5f);

    f.nowNs = MS(2650);
    screenStickBadgeStep(&badge, 0, 0.0f, 0.0f, 0, f.nowNs, 1, &bout);
    CHECK(bout.visible == 0);
    CHECK_NEAR(bout.alpha, 0.0f, 1e-4f);

    // 3. Grip on screen arms badge even when triggerAdjustEnabled == 0; room & hand tracking do NOT
    f = baseFrame(MS(4000), 0.016f);
    f.triggerAdjustEnabled = 0;
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 1);
    f.nowNs = MS(4050);
    f.gripDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 0);

    f = baseFrame(MS(5000), 0.016f);
    f.inRoom = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 0);

    f = baseFrame(MS(6000), 0.016f);
    f.isHandTracking = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.stickBadgeArmed == 0);

    // 4. 4-direction limit bitmask (C2: distance stops only at 0.5 / 40 m, whatever the size;
    //    size keeps 30..90 deg)
    CHECK(screenComputeStickBadgeLimits(50.0f, 3.0f, 0, 0) == 0);
    int limMaxSizeFov = screenComputeStickBadgeLimits(90.0f, 3.0f, 0, 0);
    CHECK((limMaxSizeFov & STICK_BADGE_LIMIT_ENLARGE) != 0);
    CHECK((limMaxSizeFov & STICK_BADGE_LIMIT_NEAR) == 0);
    CHECK((limMaxSizeFov & STICK_BADGE_LIMIT_SHRINK) == 0);
    int limMinSizeFov = screenComputeStickBadgeLimits(30.0f, 3.0f, 0, 0);
    CHECK((limMinSizeFov & STICK_BADGE_LIMIT_SHRINK) != 0);
    CHECK((limMinSizeFov & STICK_BADGE_LIMIT_FAR) == 0);
    // 110 / 12 deg wide at 3 m: the size is at its end, the distance is not
    int limMaxDistFov = screenComputeStickBadgeLimits(110.0f, 3.0f, 0, 0);
    CHECK((limMaxDistFov & STICK_BADGE_LIMIT_NEAR) == 0);
    CHECK((limMaxDistFov & STICK_BADGE_LIMIT_FAR) == 0);
    CHECK((limMaxDistFov & STICK_BADGE_LIMIT_ENLARGE) != 0);
    int limMinDistFov = screenComputeStickBadgeLimits(12.0f, 3.0f, 0, 0);
    CHECK((limMinDistFov & STICK_BADGE_LIMIT_FAR) == 0);
    CHECK((limMinDistFov & STICK_BADGE_LIMIT_NEAR) == 0);
    CHECK((limMinDistFov & STICK_BADGE_LIMIT_SHRINK) != 0);
    // FAR at 40 m for every size, and nowhere short of it
    float sizes[] = { 12.0f, 30.0f, 50.0f, 80.0f, 90.0f, 110.0f };
    for (int i = 0; i < (int)(sizeof(sizes) / sizeof(sizes[0])); i++) {
        CHECK((screenComputeStickBadgeLimits(sizes[i], 40.0f, 0, 0) & STICK_BADGE_LIMIT_FAR) != 0);
        CHECK((screenComputeStickBadgeLimits(sizes[i], 13.31f, 0, 0) & STICK_BADGE_LIMIT_FAR) == 0);
        CHECK((screenComputeStickBadgeLimits(sizes[i], 39.5f, 0, 0) & STICK_BADGE_LIMIT_FAR) == 0);
        CHECK((screenComputeStickBadgeLimits(sizes[i], 0.5f, 0, 0) & STICK_BADGE_LIMIT_NEAR) != 0);
        CHECK((screenComputeStickBadgeLimits(sizes[i], 0.98f, 0, 0) & STICK_BADGE_LIMIT_NEAR) == 0);
    }
    CHECK((screenComputeStickBadgeLimits(50.0f, 12.0f, 0, 0) & STICK_BADGE_LIMIT_FAR) == 0);
    CHECK((screenComputeStickBadgeLimits(SCREEN_GIANT_FOV_DEG, SCREEN_GIANT_DIST_M, 0, 0)
           & STICK_BADGE_LIMIT_FAR) == 0);
    // 30 deg at the 0.5 m floor reads NEAR; at the former 1.2 m floor it can still come closer
    int limMinDist = screenComputeStickBadgeLimits(30.0f, 0.5f, 0, 0);
    CHECK((limMinDist & STICK_BADGE_LIMIT_NEAR) != 0);
    int limComfort = screenComputeStickBadgeLimits(50.0f, 1.2f, 0, 0);
    CHECK((limComfort & STICK_BADGE_LIMIT_NEAR) == 0);
    // The latched direction from the stick reads as the limit too
    CHECK((screenComputeStickBadgeLimits(50.0f, 3.0f, 1, 0) & STICK_BADGE_LIMIT_FAR) != 0);
    CHECK((screenComputeStickBadgeLimits(50.0f, 3.0f, -1, 0) & STICK_BADGE_LIMIT_NEAR) != 0);

    // 5. Placement: 6 cm above + 16 cm forward along aim -Z, upright billboard toward head
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    XrPosef aimRight = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.25f, -0.20f, -0.35f } };
    Vec3 farCursor = { -1.5f, 0.8f, -3.0f }; // nowhere near badge line of sight
    XrPosef bPose;
    int shifted = 0;
    screenComputeStickBadgePose(aimRight, head, farCursor, 1, 0, &bPose, &shifted);
    CHECK(shifted == 0);
    CHECK_NEAR(bPose.position.x, 0.25f, 1e-4f);
    CHECK_NEAR(bPose.position.y, -0.20f + STICK_BADGE_UP_M, 1e-4f);
    CHECK_NEAR(bPose.position.z, -0.35f - STICK_BADGE_FWD_M, 1e-4f);
    Vec3 bPos = { bPose.position.x, bPose.position.y, bPose.position.z };
    Vec3 bN = quatRotate(bPose.orientation, zLocal);
    Vec3 bR = quatRotate(bPose.orientation, xLocal);
    Vec3 toHead = vecNorm(vecSub(head, bPos));
    CHECK_NEAR(bN.x, toHead.x, 1e-4f);
    CHECK_NEAR(bN.y, toHead.y, 1e-4f);
    CHECK_NEAR(bN.z, toHead.z, 1e-4f);
    CHECK_NEAR(bR.y, 0.0f, 1e-5f); // upright billboard (no roll)

    // 6. Cursor occlusion avoidance: place cursor directly behind badge as seen from head ->
    //    must shift sideways outward by exact diameter (9 cm) for right (+X) and left (-X) hands.
    Vec3 occludedCursor = { bPos.x * 6.0f, bPos.y * 6.0f, bPos.z * 6.0f };
    XrPosef shiftedRight;
    int shiftedR = 0;
    screenComputeStickBadgePose(aimRight, head, occludedCursor, 1, 0, &shiftedRight, &shiftedR);
    CHECK(shiftedR == 1);
    float moveR = sqrtf((shiftedRight.position.x - bPose.position.x)
                        * (shiftedRight.position.x - bPose.position.x)
                        + (shiftedRight.position.y - bPose.position.y)
                        * (shiftedRight.position.y - bPose.position.y)
                        + (shiftedRight.position.z - bPose.position.z)
                        * (shiftedRight.position.z - bPose.position.z));
    CHECK_NEAR(moveR, STICK_BADGE_DIAMETER_M, 1e-4f);
    CHECK(shiftedRight.position.x > bPose.position.x + 0.05f); // shifted outward (+X right)
    Vec3 srRightAxis = quatRotate(shiftedRight.orientation, xLocal);
    CHECK_NEAR(srRightAxis.y, 0.0f, 1e-5f); // remains upright after shift

    // Left hand shifts outward toward -X
    XrPosef aimLeft = { { 0.0f, 0.0f, 0.0f, 1.0f }, { -0.25f, -0.20f, -0.35f } };
    XrPosef baseLeft;
    screenComputeStickBadgePose(aimLeft, head, farCursor, 0, 1, &baseLeft, &shifted);
    Vec3 occLeft = { baseLeft.position.x * 6.0f, baseLeft.position.y * 6.0f,
                     baseLeft.position.z * 6.0f };
    XrPosef shiftedLeft;
    int shiftedL = 0;
    screenComputeStickBadgePose(aimLeft, head, occLeft, 1, 1, &shiftedLeft, &shiftedL);
    CHECK(shiftedL == 1);
    CHECK(shiftedLeft.position.x < baseLeft.position.x - 0.05f); // shifted outward (-X left)
}

// Part C: C2 (distance 0.5..12 m, distance angular-width limits 12..110 deg separate from size 30..90 deg,
// saved poses outside old limits) + C3 (ground reference visibility predicate, 600 ms hold + 250 ms fade,
// passthrough line+glow only, floor height & screen-bottom floor line geometry).
static void testPartCC2LimitsAndC3GroundRefTimingVisibilityFloorAndLine(void) {
    // --- C2: Distance range 0.5..40.0 m & angular width 12..110 deg ---
    CHECK_NEAR(screenClampDist(0.3f), 0.5f, 1e-4f);
    CHECK_NEAR(screenClampDist(0.5f), 0.5f, 1e-4f);
    CHECK_NEAR(screenClampDist(1.2f), 1.2f, 1e-4f);
    CHECK_NEAR(screenClampDist(20.0f), 20.0f, 1e-4f);
    CHECK_NEAR(screenClampDist(55.0f), 40.0f, 1e-4f);
    CHECK_NEAR(screenDistNorm(0.5f), 0.0f, 1e-4f);
    CHECK_NEAR(screenDistNorm(0.3f), 0.0f, 1e-4f);
    CHECK_NEAR(screenDistNorm(40.0f), 1.0f, 1e-4f);

    // 1. Default 50 deg screen at 3.0 m (W = 2.798 m) keeps its width out to 13.31 m, where it
    //    is 12 deg wide, then grows to stay 12 deg wide on out to 40 m (8.41 m wide there); in,
    //    it keeps its width to 0.98 m (110 deg) and shrinks to stay 110 deg on in to 0.5 m.
    float fov = 0.0f, dist = 0.0f;
    float w50 = screenFlatWidth(50.0f, 3.0f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 12.0f, &fov, &dist) == 0); // 12 m is no limit now
    CHECK_NEAR(dist, 12.0f, 1e-3f);
    CHECK(fov > 12.5f && fov < 14.5f); // ~13.3 deg, cleanly below old 30 deg clamp!
    CHECK_NEAR(screenFlatWidth(fov, dist), w50, 1e-3f);
    float d12 = w50 / (2.0f * tanf(6.0f * (float)M_PI / 180.0f));
    CHECK(d12 > 13.2f && d12 < 13.4f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 20.0f, &fov, &dist) == 0); // 12 deg is no stop
    CHECK_NEAR(dist, 20.0f, 1e-4f);
    CHECK_NEAR(fov, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 40.0f, &fov, &dist) == 1); // the 40 m end
    CHECK_NEAR(dist, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(fov, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
    CHECK_NEAR(screenFlatWidth(fov, dist), 2.0f * 40.0f * tanf(6.0f * (float)M_PI / 180.0f), 1e-3f);
    // Already at 12 deg (the old dead end: it returned 1 and stayed put) it still recedes
    CHECK(screenApplyDistanceKeepingPhysicalWidth(12.0f, 13.31f, 14.0f, &fov, &dist) == 0);
    CHECK_NEAR(dist, 14.0f, 1e-4f);
    CHECK_NEAR(fov, SCREEN_DIST_FOV_MIN_DEG, 1e-4f);
    // At 40 m, pushing on is the limit and moves nothing
    CHECK(screenApplyDistanceKeepingPhysicalWidth(12.0f, 40.0f, 41.0f, &fov, &dist) == 1);
    CHECK_NEAR(dist, SCREEN_DIST_MAX_M, 1e-5f);
    CHECK_NEAR(fov, 12.0f, 1e-3f);
    // The 巨幕 (80 deg at 30 m, 50.3 m wide) goes out to the 40 m cap, 64.3 deg wide there
    CHECK(screenApplyDistanceKeepingPhysicalWidth(SCREEN_GIANT_FOV_DEG, SCREEN_GIANT_DIST_M, 60.0f,
                                                  &fov, &dist) == 1);
    CHECK_NEAR(dist, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(screenFlatWidth(fov, dist), screenFlatWidth(80.0f, 30.0f), 1e-2f);
    CHECK(fov > 64.0f && fov < 64.6f);

    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 1.2f, &fov, &dist) == 0); // 1.2 m is no limit now
    CHECK_NEAR(dist, 1.2f, 1e-3f);
    CHECK(fov > 97.0f && fov < 101.0f); // ~98.7 deg, cleanly above old 90 deg clamp!
    CHECK_NEAR(screenFlatWidth(fov, dist), w50, 1e-3f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 0.75f, &fov, &dist) == 0); // 110 deg is no stop
    CHECK_NEAR(dist, 0.75f, 1e-4f);
    CHECK_NEAR(fov, SCREEN_DIST_FOV_MAX_DEG, 1e-3f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 0.5f, &fov, &dist) == 1); // the 0.5 m end
    CHECK_NEAR(dist, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK_NEAR(fov, SCREEN_DIST_FOV_MAX_DEG, 1e-3f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(110.0f, 0.98f, 0.9f, &fov, &dist) == 0);
    CHECK_NEAR(dist, 0.9f, 1e-4f);
    CHECK(screenApplyDistanceKeepingPhysicalWidth(110.0f, 0.5f, 0.4f, &fov, &dist) == 1);
    CHECK_NEAR(dist, SCREEN_DIST_MIN_M, 1e-5f);
    // A non-finite target stays where it is
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, NAN, &fov, &dist) == 0);
    CHECK_NEAR(dist, 3.0f, 1e-5f);
    CHECK_NEAR(fov, 50.0f, 1e-3f);

    // 2. Small 30 deg screen at 2.0 m passes the old 30 deg floor, is 12 deg wide at ~5.10 m and
    //    goes on to 12 m without stopping
    CHECK(screenApplyDistanceKeepingPhysicalWidth(30.0f, 2.0f, 4.0f, &fov, &dist) == 0);
    CHECK_NEAR(dist, 4.0f, 1e-3f);
    CHECK(fov < 16.0f && fov > 14.5f); // ~15.27 deg
    CHECK(screenApplyDistanceKeepingPhysicalWidth(30.0f, 2.0f, 12.0f, &fov, &dist) == 0);
    CHECK_NEAR(fov, 12.0f, 1e-3f);
    CHECK_NEAR(dist, 12.0f, 1e-4f);

    // Every size, every start: the far end is 40 m and the near end 0.5 m, and the result
    // stays inside 12..110 deg and the width cap
    for (int fi = 0; fi <= 20; fi++) {
        float f0 = 12.0f + 98.0f * (float)fi / 20.0f;
        for (int di = 0; di <= 20; di++) {
            float d0 = SCREEN_DIST_MIN_M * powf(SCREEN_DIST_MAX_M / SCREEN_DIST_MIN_M, (float)di / 20.0f);
            float of = 0.0f, od = 0.0f;
            int hit = screenApplyDistanceKeepingPhysicalWidth(f0, d0, 1000.0f, &of, &od);
            CHECK_NEAR(od, SCREEN_DIST_MAX_M, 1e-5f);
            CHECK(hit == 1);
            CHECK(of >= SCREEN_DIST_FOV_MIN_DEG - 1e-4f && of <= SCREEN_DIST_FOV_MAX_DEG + 1e-4f);
            hit = screenApplyDistanceKeepingPhysicalWidth(f0, d0, 0.01f, &of, &od);
            CHECK_NEAR(od, SCREEN_DIST_MIN_M, 1e-6f);
            CHECK(hit == 1);
            CHECK(of >= SCREEN_DIST_FOV_MIN_DEG - 1e-4f && of <= SCREEN_DIST_FOV_MAX_DEG + 1e-4f);
            for (int ci = 0; ci <= 20; ci++) {
                float w = 0.0f, r = 0.0f;
                screenPlacementForLocal(of, od, (float)ci / 20.0f, 1, &w, &r);
                CHECK(w < SCREEN_LOCAL_MAX_WIDTH);
            }
        }
    }
    // The widest any local screen can be, 110 deg at 40 m flat, is under the 120 m cap
    CHECK(screenFlatWidth(SCREEN_DIST_FOV_MAX_DEG, SCREEN_DIST_MAX_M) < SCREEN_LOCAL_MAX_WIDTH);

    // 3. Size axis keeps 30..90 deg limits; when starting at 18 deg (from a far push),
    //    shrinking hits size limit without snapping up to 30 deg, while enlarging grows smoothly!
    ScreenInputState st;
    screenInputInit(&st);
    ScreenInputResult res;
    ScreenInputFrame f = baseFrame(MS(1000), 0.1f);
    f.curFovDeg = 18.0f;
    f.curDistM = 8.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 18.0f, 1e-3f); // saved/current pose outside 30..90 loads cleanly!

    f.nowNs = MS(1100);
    f.rStickX = -1.0f; // try shrinking below 30 deg
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.fovDeg, 18.0f, 1e-3f); // stays 18 deg, NEVER snaps to 30 deg!
    CHECK(res.hapticEvent == SCREEN_HAPTIC_LIMIT);

    f.nowNs = MS(1200);
    f.rStickX = 1.0f; // enlarge smoothly from 18 deg
    screenInputStep(&st, &f, &res);
    CHECK(res.fovDeg > 18.5f && res.fovDeg < 22.0f); // smooth ramp from rest, no jump to 30 deg!

    // Enlarge all the way -> stops cleanly at size-axis max 90 deg
    for (int i = 1; i <= 40; i++) {
        f.nowNs = MS(1200 + i * 100);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MAX_DEG, 1e-3f);

    // Saved wide local pose at 12 m @ 105 deg fits inside SCREEN_LOCAL_MAX_WIDTH = 120 m without truncation
    float w12_105 = 0.0f, r12_105 = 0.0f;
    screenPlacementForLocal(105.0f, 12.0f, 0.0f, 1, &w12_105, &r12_105);
    CHECK_NEAR(w12_105, screenFlatWidth(105.0f, 12.0f), 1e-2f);
    CHECK(w12_105 > 30.0f && w12_105 <= SCREEN_LOCAL_MAX_WIDTH);
    // ... and so does the widest the range allows: 110 deg at 40 m (114.25 m flat)
    float w40_110 = 0.0f, r40_110 = 0.0f;
    screenPlacementForLocal(110.0f, 40.0f, 0.0f, 1, &w40_110, &r40_110);
    CHECK_NEAR(w40_110, screenFlatWidth(110.0f, 40.0f), 1e-2f);
    CHECK(w40_110 > 114.0f && w40_110 <= SCREEN_LOCAL_MAX_WIDTH);

    // --- C3: Ground reference visibility predicate & 600 ms hold + 250 ms fade timing ---
    ScreenGroundRefState gr;
    ScreenGroundRefOut gout;
    screenGroundRefReset(&gr);

    // Never visible at idle
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(1000), &gout);
    CHECK(gout.visible == 0 && gout.showGrid == 0 && gout.showLineAndGlow == 0);
    CHECK_NEAR(gout.alpha, 0.0f, 1e-5f);

    // Never visible in PC streaming (localMedia = 0) or in a 3D room (inRoom = 1)
    screenGroundRefStep(&gr, 0, 0, 0, 1, MS(1100), &gout);
    CHECK(gout.visible == 0);
    screenGroundRefStep(&gr, 1, 1, 0, 1, MS(1200), &gout);
    CHECK(gout.visible == 0);

    // Non-room, non-passthrough local adjust -> grid + line + glow at alpha 1.0
    screenGroundRefStep(&gr, 1, 0, 0, 1, MS(2000), &gout);
    CHECK(gout.visible == 1 && gout.showGrid == 1 && gout.showLineAndGlow == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-5f);

    // Passthrough local adjust -> ONLY line & glow (no grid!)
    screenGroundRefStep(&gr, 1, 0, 1, 1, MS(2100), &gout);
    CHECK(gout.visible == 1 && gout.showGrid == 0 && gout.showLineAndGlow == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-5f);

    // Release adjust at 3000 ms -> holds at alpha 1.0 for 600 ms (3000..3600 ms)
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(3000), &gout);
    CHECK(gout.visible == 1 && gout.showGrid == 1 && gout.showLineAndGlow == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-5f);

    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(3599), &gout);
    CHECK(gout.visible == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-4f);

    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(3600), &gout);
    CHECK(gout.visible == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-4f);

    // Fades linearly over 250 ms (3600..3850 ms): halfway at 3725 ms -> alpha = 0.5
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(3725), &gout);
    CHECK(gout.visible == 1 && gout.showGrid == 1);
    CHECK_NEAR(gout.alpha, 0.5f, 1e-3f);

    // Gone cleanly at 3850 ms (600 + 250 ms) and stays gone
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(3850), &gout);
    CHECK(gout.visible == 0 && gout.showGrid == 0 && gout.showLineAndGlow == 0);
    CHECK_NEAR(gout.alpha, 0.0f, 1e-5f);

    // Re-entering adjust mid-fade restores alpha = 1.0; entering a room hides immediately
    screenGroundRefStep(&gr, 1, 0, 0, 1, MS(4000), &gout);
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(4100), &gout);
    screenGroundRefStep(&gr, 1, 0, 0, 0, MS(4825), &gout); // halfway through fade
    CHECK_NEAR(gout.alpha, 0.5f, 1e-3f);
    screenGroundRefStep(&gr, 1, 0, 0, 1, MS(4850), &gout);
    CHECK(gout.visible == 1);
    CHECK_NEAR(gout.alpha, 1.0f, 1e-5f);
    screenGroundRefStep(&gr, 1, 1, 0, 0, MS(4900), &gout); // entered room
    CHECK(gout.visible == 0);

    // Floor height: known stage floor vs fallback headY - 1.2 m
    CHECK_NEAR(screenComputeGroundFloorY(1, -1.35f, 0.2f), -1.35f, 1e-5f);
    CHECK_NEAR(screenComputeGroundFloorY(0, -1.35f, 0.2f), -1.0f, 1e-5f);

    // Floor line lies directly under screen's bottom edge at y = floorY and tracks distance
    XrPosef sp3 = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.3f, -3.0f } };
    Vec3 a3, b3;
    float h3 = 0.0f;
    screenComputeGroundLine(sp3, 2.8f, 1.575f, 0.0f, 0, -1.2f, &a3, &b3, &h3);
    CHECK_NEAR(a3.x, -1.4f, 1e-4f);
    CHECK_NEAR(b3.x,  1.4f, 1e-4f);
    CHECK_NEAR(a3.y, -1.2f, 1e-4f);
    CHECK_NEAR(b3.y, -1.2f, 1e-4f);
    CHECK_NEAR(a3.z, -3.0f, 1e-4f);
    CHECK_NEAR(b3.z, -3.0f, 1e-4f);
    CHECK_NEAR(h3, (0.3f - 1.575f * 0.5f) - (-1.2f), 1e-4f);

    XrPosef sp8 = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.3f, -8.0f } };
    Vec3 a8, b8;
    float h8 = 0.0f;
    screenComputeGroundLine(sp8, 2.8f, 1.575f, 0.0f, 0, -1.2f, &a8, &b8, &h8);
    CHECK_NEAR(a8.z, -8.0f, 1e-4f);
    CHECK_NEAR(b8.z, -8.0f, 1e-4f);
    CHECK_NEAR(b8.x - a8.x, 2.8f, 1e-4f);
}

// Review Round 2 fixes: R1 (PC streaming parity with main + local size 30..90),
// R3 (lightweight floor quad geometry, 1 cm cache, world-fixed head-locked floor),
// R4 (no-jump size slider from outside 30..90), R8 (explicit-pitch pose restore),
// and R9 (transport bar >= 2.2 deg & subtitle >= 0.6x physical growth beyond ~6 m).
static void testReviewRound2R1R3R4R8R9(void) {
    // --- R1: PC streaming constants strictly equal main (commit 5720107) ---
    CHECK_NEAR(SCREEN_STREAM_MIN_WIDTH, 0.25f, 1e-6f);
    CHECK_NEAR(SCREEN_STREAM_MAX_WIDTH, 16.0f, 1e-6f);
    CHECK_NEAR(SCREEN_MIN_WIDTH, 0.25f, 1e-6f);
    CHECK_NEAR(SCREEN_MAX_WIDTH, 16.0f, 1e-6f);
    CHECK_NEAR(SCREEN_STREAM_FOV_MIN_DEG, 30.0f, 1e-6f);
    CHECK_NEAR(SCREEN_STREAM_FOV_MAX_DEG, 90.0f, 1e-6f);
    CHECK_NEAR(SCREEN_STREAM_DIST_MIN_M, 2.0f, 1e-6f);
    CHECK_NEAR(SCREEN_STREAM_DIST_MAX_M, 8.0f, 1e-6f);

    // PC streaming placement clamps strictly to 30..90 deg and 16 m max width
    float sw = 0.0f, sr = 0.0f;
    screenPlacementForFov(12.0f, 3.0f, 0.0f, 1, &sw, &sr);
    CHECK_NEAR(screenFovFromPlacement(sw, 3.0f, sr, 0), 30.0f, 0.05f);
    screenPlacementForFov(110.0f, 3.0f, 0.0f, 1, &sw, &sr);
    CHECK_NEAR(screenFovFromPlacement(sw, 3.0f, sr, 0), 90.0f, 0.05f);
    screenPlacementForFov(105.0f, 12.0f, 0.0f, 1, &sw, &sr);
    CHECK(sw <= SCREEN_STREAM_MAX_WIDTH + 1e-4f);

    // screenUpdatePlacement (PC streaming) rejects/clamps local out-of-range values into 2..8 m / 30..90 deg / <= 16 m
    ScreenPlacementState ps;
    memset(&ps, 0, sizeof(ps));
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    screenUpdatePlacement(&ps, origin, 1.2f, screenFlatWidth(110.0f, 2.0f), 0.0f, 1, NULL);
    CHECK_NEAR(-ps.screenPose.position.z, 2.0f, 1e-4f);
    CHECK_NEAR(screenFovFromPlacement(ps.screenWidth, 2.0f, ps.screenRadius, 0), 90.0f, 0.1f);
    CHECK(ps.screenWidth <= SCREEN_STREAM_MAX_WIDTH + 1e-4f);

    memset(&ps, 0, sizeof(ps));
    screenUpdatePlacement(&ps, origin, 12.0f, screenFlatWidth(15.0f, 12.0f), 0.0f, 1, NULL);
    CHECK_NEAR(-ps.screenPose.position.z, 8.0f, 1e-4f);
    CHECK_NEAR(screenFovFromPlacement(ps.screenWidth, 8.0f, ps.screenRadius, 0), 30.0f, 0.1f);

    // Local size operations (corner drag / stick X / sliders) clamp inside 30..90 when starting inside,
    // and never jump or push further outside when starting from a distance-pushed FOV (18 deg or 105 deg).
    CHECK_NEAR(screenClampLocalSizeTarget(50.0f, 18.0f), 30.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(50.0f, 105.0f), 90.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(18.0f, 14.0f), 18.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(18.0f, 24.0f), 24.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(18.0f, 100.0f), 90.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(105.0f, 110.0f), 105.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(105.0f, 96.0f), 96.0f, 1e-4f);
    CHECK_NEAR(screenClampLocalSizeTarget(105.0f, 20.0f), 30.0f, 1e-4f);

    // --- R3: Lightweight floor quads, 1 cm cache, and world-fixed floor in head-locked mode ---
    ScreenGroundCache gc;
    memset(&gc, 0, sizeof(gc));
    ScreenGroundQuads gq;
    XrPosef idPose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, 0.0f } };
    XrPosef scr = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.25f, 0.4f, -3.5f } };
    Vec3 viewerPos = { 1.4f, 0.1f, -2.7f };

    int updated = screenComputeGroundQuads(&gc, scr, 0, idPose, 2.8f, 1.575f, 0.0f, 0,
                                           viewerPos, -1.2f, &gq);
    CHECK(updated == 1);
    CHECK_NEAR(gq.gridSizeM, SCREEN_GROUND_GRID_SIZE_M, 1e-4f);
    // Floor grid snaps to integer metres near viewer and lies flat on floor (local +Z == world +Y)
    CHECK_NEAR(gq.gridPose.position.x, 1.0f, 1e-4f);
    CHECK_NEAR(gq.gridPose.position.y, -1.2f, 1e-4f);
    CHECK_NEAR(gq.gridPose.position.z, -3.0f, 1e-4f);
    Vec3 gridNormal = quatRotate(gq.gridPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(gridNormal.x, 0.0f, 1e-4f);
    CHECK_NEAR(gridNormal.y, 1.0f, 1e-4f);
    CHECK_NEAR(gridNormal.z, 0.0f, 1e-4f);
    // Contact quad sits 3 mm above floor directly under screen bottom edge
    CHECK_NEAR(gq.contactPose.position.x, 0.25f, 1e-3f);
    CHECK_NEAR(gq.contactPose.position.y, -1.2f + SCREEN_GROUND_CONTACT_LIFT_M, 1e-4f);
    CHECK_NEAR(gq.contactPose.position.z, -3.5f, 1e-3f);
    CHECK_NEAR(gq.contactWidthM, 2.8f / SCREEN_GROUND_LINE_SPAN_FRAC, 1e-3f);
    Vec3 contactNormal = quatRotate(gq.contactPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(contactNormal.y, 1.0f, 1e-4f);

    // Moving screen by < 1 cm (4 mm) reuses cached contact quad (returns 0)
    XrPosef scrTiny = scr;
    scrTiny.position.z -= 0.004f;
    ScreenGroundQuads gqTiny;
    CHECK(screenComputeGroundQuads(&gc, scrTiny, 0, idPose, 2.8f, 1.575f, 0.0f, 0,
                                   viewerPos, -1.2f, &gqTiny) == 0);
    CHECK_NEAR(gqTiny.contactPose.position.z, -3.5f, 1e-4f);

    // Moving screen by >= 1 cm (2 cm) updates contact quad (returns 1)
    XrPosef scrMove = scr;
    scrMove.position.z -= 0.02f;
    ScreenGroundQuads gqMove;
    CHECK(screenComputeGroundQuads(&gc, scrMove, 0, idPose, 2.8f, 1.575f, 0.0f, 0,
                                   viewerPos, -1.2f, &gqMove) == 1);
    CHECK_NEAR(gqMove.contactPose.position.z, -3.52f, 1e-3f);

    // Head-locked mode: screen is in viewSpace at (0, 0, -3.0); head turns 90 deg left (+Y yaw)
    // and pitches up 20 deg at world (0.5, 0.2, 0.0). Floor MUST stay world-fixed (+Y normal, y = floorY),
    // and contact line projects along world -X (where rotated head looks)!
    XrPosef scrView = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -3.0f } };
    XrPosef headWorld = {
        quatMul(axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, (float)M_PI * 0.5f),
                axisAngleQuat((Vec3){ 1.0f, 0.0f, 0.0f }, 20.0f * (float)M_PI / 180.0f)),
        { 0.5f, 0.2f, 0.0f }
    };
    ScreenGroundQuads gqHL;
    CHECK(screenComputeGroundQuads(&gc, scrView, 1, headWorld, 2.8f, 1.575f, 0.0f, 0,
                                   (Vec3){ 0.5f, 0.2f, 0.0f }, -1.2f, &gqHL) == 1);
    Vec3 hlGridNormal = quatRotate(gqHL.gridPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    Vec3 hlContactNormal = quatRotate(gqHL.contactPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(hlGridNormal.y, 1.0f, 1e-4f);
    CHECK_NEAR(hlContactNormal.y, 1.0f, 1e-4f);
    CHECK_NEAR(gqHL.gridPose.position.y, -1.2f, 1e-4f);
    CHECK_NEAR(gqHL.contactPose.position.y, -1.2f + SCREEN_GROUND_CONTACT_LIFT_M, 1e-4f);
    // Rotated head looks toward -X: projected screen bottom sits near x = 0.5 - 3*cos(20°) ~ -2.32, z ~ 0
    CHECK(gqHL.contactPose.position.x < -1.5f);
    CHECK_NEAR(gqHL.contactPose.position.z, 0.0f, 0.1f);

    // --- R4: Size slider touching outside 30..90 moves relatively with ZERO jump ---
    CHECK_NEAR(screenSizeSliderTargetFov(18.0f, 0.5f, 0.5f, 1), 18.0f, 1e-4f);   // touch mid-track -> no jump
    CHECK_NEAR(screenSizeSliderTargetFov(18.0f, 0.0f, 0.0f, 1), 18.0f, 1e-4f);   // touch left edge -> no jump
    CHECK_NEAR(screenSizeSliderTargetFov(18.0f, 0.2f, 0.1f, 1), 18.0f, 1e-4f);   // drag left -> clamped at 18
    CHECK_NEAR(screenSizeSliderTargetFov(18.0f, 0.2f, 0.4f, 1), 30.0f, 1e-3f);   // drag +0.2 (+12 deg) -> 30
    CHECK_NEAR(screenSizeSliderTargetFov(105.0f, 0.8f, 0.8f, 1), 105.0f, 1e-4f); // touch -> no jump
    CHECK_NEAR(screenSizeSliderTargetFov(105.0f, 0.8f, 0.9f, 1), 105.0f, 1e-4f); // drag right -> clamped at 105
    CHECK_NEAR(screenSizeSliderTargetFov(105.0f, 0.8f, 0.5f, 1), 87.0f, 1e-3f);  // drag -0.3 (-18 deg) -> 87
    // Inside 30..90 or PC streaming -> absolute 30..90 mapping
    CHECK_NEAR(screenSizeSliderTargetFov(50.0f, 0.5f, 0.5f, 1), 60.0f, 1e-4f);
    CHECK_NEAR(screenSizeSliderTargetFov(18.0f, 0.5f, 0.5f, 0), 60.0f, 1e-4f);

    // --- R8: Pose restore uses explicit hasExplicitPitch flag (savedPitch == 0 is NOT legacy!) ---
    float maxTilt = 30.0f * (float)M_PI / 180.0f;
    // Elevated screen at y = +1.0, z = -3.0 (autoPitch = -atan2(1, 3) ~ -18.43 deg) where user
    // deliberately set cog Tilt so final savedPitch == 0.0f!
    XrPosef explicitZero = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 1.0f, -3.0f } };
    float tiltOut = 0.0f;
    screenRestorePoseOrientation(&explicitZero, origin, 1, 1 /* hasExplicitPitch */, maxTilt, &tiltOut);
    CHECK_NEAR(screenPosePitch(explicitZero.orientation), 0.0f, 1e-3f); // exact pitch == 0 preserved!
    float autoP = screenAutoFacingPitch((Vec3){ 0.0f, 1.0f, -3.0f }, origin);
    CHECK_NEAR(tiltOut, -autoP, 1e-3f); // cog Tilt offset recovered cleanly!

    // Legacy pose (hasExplicitPitch == 0) with savedPitch == 0 upgrades to auto-facing with tiltOffset == 0
    XrPosef legacyZero = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 1.0f, -3.0f } };
    float legacyTilt = 99.0f;
    screenRestorePoseOrientation(&legacyZero, origin, 1, 0 /* legacy */, maxTilt, &legacyTilt);
    CHECK_NEAR(legacyTilt, 0.0f, 1e-4f);
    CHECK_NEAR(screenPosePitch(legacyZero.orientation), autoP, 1e-3f);

    // --- R9: Transport bar & subtitles keep physical size until ~5-6 m, then enforce min angular legibility ---
    float wPhys = screenFlatWidth(50.0f, 3.0f);
    float hPhys = wPhys * (9.0f / 16.0f);
    // Transport bar stays 1.0x physical scale at 2..5 m (constant physical size relative to screen!)
    CHECK_NEAR(screenTransportScaleForDistance(wPhys, 2.0f), 1.0f, 1e-5f);
    CHECK_NEAR(screenTransportScaleForDistance(wPhys, 3.0f), 1.0f, 1e-5f);
    CHECK_NEAR(screenTransportScaleForDistance(wPhys, 5.0f), 1.0f, 1e-5f);

    // Beyond ~5.1-6 m (6 m, 8 m, 12 m), transport bar grows physically to guarantee >= 2.2 deg angular height
    const float farDists[] = { 6.0f, 8.0f, 12.0f };
    const float barBaseWFrac = 1.0f - 2.0f * TRANSPORT_MARGIN_FRAC;
    const float barAspectInv = (float)TRANSPORT_HEIGHT / (float)TRANSPORT_WIDTH;
    for (int i = 0; i < 3; i++) {
        float d = farDists[i];
        float sc = screenTransportScaleForDistance(wPhys, d);
        CHECK(sc > 1.01f);
        float barW = wPhys * barBaseWFrac * sc;
        float barH = barW * barAspectInv;
        float angH = 2.0f * atanf(barH / (2.0f * d)) * (180.0f / (float)M_PI);
        CHECK_NEAR(angH, TRANSPORT_MIN_ANGULAR_H_DEG, 0.02f);

        // Curved strip scales identically and hit test matches enlarged bar
        XrPosef p = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -d } };
        float r = screenCurvatureRadius(d, 0.45f);
        CurvedStrip cs1, csScaled;
        CHECK(screenCurvedStripScaled(p, wPhys, hPhys, r, TRANSPORT_MARGIN_FRAC,
                                      (float)TRANSPORT_WIDTH / (float)TRANSPORT_HEIGHT,
                                      0.02f, 0.0f, 1.0f, &cs1) == 1);
        CHECK(screenCurvedStripScaled(p, wPhys, hPhys, r, TRANSPORT_MARGIN_FRAC,
                                      (float)TRANSPORT_WIDTH / (float)TRANSPORT_HEIGHT,
                                      0.02f, 0.0f, sc, &csScaled) == 1);
        CHECK_NEAR(csScaled.centralAngle, cs1.centralAngle * sc, 1e-3f);
        CHECK_NEAR(csScaled.aspectRatio, cs1.aspectRatio, 1e-4f);
        float h1 = (cs1.radius * cs1.centralAngle) / cs1.aspectRatio;
        float hScaled = (csScaled.radius * csScaled.centralAngle) / csScaled.aspectRatio;
        CHECK_NEAR(hScaled, h1 * sc, 1e-3f);
        // Hit near widened edge (outside 1.0x [0.02..0.98], inside scaled half-width) succeeds ONLY with sc
        float edgeU = 0.5f + 0.5f * barBaseWFrac * sc - 0.02f;
        float barHFrac = barBaseWFrac * sc * (16.0f / 9.0f) * barAspectInv;
        float midV = 1.0f - (TRANSPORT_MARGIN_FRAC + barHFrac * 0.5f);
        if (edgeU > 0.99f) {
            CHECK(screenTransportBarHitScaled(edgeU, midV, 16.0f / 9.0f, 0.0f, 1.0f) == 0);
            CHECK(screenTransportBarHitScaled(edgeU, midV, 16.0f / 9.0f, 0.0f, sc) == 1);
        }
    }

    // Subtitles stay 1.0x physical size through 5 m, then grow physically to guarantee >= 0.6x chosen angular size
    CHECK_NEAR(screenSubtitlePhysicalScale(50.0f, 3.0f), 1.0f, 1e-5f);
    CHECK_NEAR(screenSubtitlePhysicalScale(screenFovFromFlatWidth(wPhys, 5.0f), 5.0f), 1.0f, 1e-5f);
    for (int i = 0; i < 3; i++) {
        float d = farDists[i];
        float curFov = screenFovFromFlatWidth(wPhys, d);
        float refFov = screenPhysicalRefFovDeg(curFov, d);
        float sc = screenSubtitlePhysicalScale(curFov, d);
        CHECK(sc > 1.01f);
        // Effective angular scale = (curFov / refFov) * sc == 0.60 exactly!
        CHECK_NEAR((curFov / refFov) * sc, SUBTITLE_MIN_ANGULAR_FRAC, 1e-3f);
    }
}

// Item 3: local playback pulls the screen in to 0.5 m; 1.2 m, the old floor,
// stays as a felt detent; PC streaming keeps 2..8 m
static void testNearFloorLimitsDetentsAndStreamingUnchanged(void) {
    CHECK_NEAR(SCREEN_DIST_MIN_M, 0.5f, 1e-6f);
    CHECK_NEAR(SCREEN_DIST_COMFORT_M, 1.2f, 1e-6f);
    CHECK_NEAR(SCREEN_DIST_MAX_M, 40.0f, 1e-6f);
    CHECK(SCREEN_DIST_DETENT_COUNT == 4);
    CHECK_NEAR(SCREEN_DIST_DETENTS[0], 1.2f, 1e-6f);
    CHECK_NEAR(SCREEN_DIST_DETENTS[1], 2.0f, 1e-6f);
    CHECK_NEAR(SCREEN_DIST_DETENTS[2], 3.0f, 1e-6f);
    CHECK_NEAR(SCREEN_DIST_DETENTS[3], 5.0f, 1e-6f);

    CHECK_NEAR(screenClampDist(0.3f), 0.5f, 1e-6f);
    CHECK_NEAR(screenClampDist(0.5f), 0.5f, 1e-6f);
    CHECK_NEAR(screenClampDist(0.8f), 0.8f, 1e-6f);   // was held at 1.2
    CHECK_NEAR(screenClampDist(1.2f), 1.2f, 1e-6f);
    CHECK_NEAR(screenClampDist(20.0f), 20.0f, 1e-6f);
    CHECK_NEAR(screenClampDist(50.0f), 40.0f, 1e-6f);

    // Streaming: same limits as before
    CHECK_NEAR(screenStreamClampDist(0.5f), SCREEN_STREAM_DIST_MIN_M, 1e-6f);
    CHECK_NEAR(screenStreamClampDist(1.0f), SCREEN_STREAM_DIST_MIN_M, 1e-6f);
    CHECK_NEAR(screenStreamClampDist(1.2f), SCREEN_STREAM_DIST_MIN_M, 1e-6f);
    CHECK_NEAR(screenStreamClampDist(9.0f), SCREEN_STREAM_DIST_MAX_M, 1e-6f);
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    ScreenPlacementState ps;
    memset(&ps, 0, sizeof(ps));
    (void)screenUpdatePlacementForMode(&ps, head, 0.5f, 0.6f, 0.0f, 0, 0, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -SCREEN_STREAM_DIST_MIN_M, 1e-5f);
    memset(&ps, 0, sizeof(ps));
    (void)screenUpdatePlacementForMode(&ps, head, 0.5f, 0.6f, 0.0f, 0, 1, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -0.5f, 1e-5f);

    // Stick: a 30 deg screen at 1.5 m (0.804 m wide) pulled all the way in
    // ticks once at the 1.2 m comfort line and stops at 0.5 m, 77.6 deg wide
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 0.05f);
    f.curFovDeg = 30.0f;
    f.curDistM = 1.5f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    float widthM = 2.0f * 1.5f * tanf(15.0f * (float)M_PI / 180.0f);
    int detents = 0;
    int limits = 0;
    int detentAtComfort = 0;
    float prev = res.distM;
    for (int step = 1; step <= 80; step++) {
        f.nowNs = MS(1000 + step * 50);
        f.rStickY = -1.0f;
        screenInputStep(&st, &f, &res);
        CHECK(res.distM <= prev + 1e-6f);
        if (res.hapticEvent == SCREEN_HAPTIC_DETENT) {
            detents++;
            if (prev > 1.2f && res.distM <= 1.2f) {
                detentAtComfort = 1;
            }
        }
        if (res.hapticEvent == SCREEN_HAPTIC_LIMIT) {
            limits++;
        }
        prev = res.distM;
    }
    CHECK(detents == 1);
    CHECK(detentAtComfort == 1);
    CHECK(limits == 1);
    CHECK_NEAR(res.distM, 0.5f, 1e-5f);
    // The physical width held all the way in
    CHECK_NEAR(screenFlatWidth(res.fovDeg, res.distM), widthM, 1e-3f);
    CHECK_NEAR(res.fovDeg, 2.0f * atanf(0.5f * widthM / 0.5f) * 180.0f / (float)M_PI, 0.05f);
    CHECK_NEAR(res.fovDeg, 77.6f, 0.1f);

    // Pushed back out it ticks at 1.2 m again (and at 2.0 m beyond it)
    int outDetents = 0;
    int outAtComfort = 0;
    prev = res.distM;
    for (int step = 1; step <= 40; step++) {
        f.nowNs = MS(6000 + step * 50);
        f.rStickY = 1.0f;
        screenInputStep(&st, &f, &res);
        if (res.hapticEvent == SCREEN_HAPTIC_DETENT) {
            outDetents++;
            if (prev < 1.2f && res.distM >= 1.2f) {
                outAtComfort = 1;
            }
        }
        prev = res.distM;
    }
    CHECK(outAtComfort == 1);
    CHECK(outDetents >= 1);
    CHECK(res.distM > 1.2f);

    // Starting right on the comfort line and pulling in does not tick at once
    screenInputInit(&st);
    f = baseFrame(MS(10000), 0.05f);
    f.curFovDeg = 30.0f;
    f.curDistM = 1.2f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs = MS(10050);
    f.rStickY = -1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.distM < 1.2f);
    CHECK(res.hapticEvent == SCREEN_HAPTIC_NONE);

    // 0.5..1.2 m takes about 1.6 s at full deflection (log rate unchanged)
    CHECK_NEAR(logf(1.2f / 0.5f) / logf(SCREEN_DIST_LOG_RATE), 1.58f, 0.01f);
    CHECK_NEAR(logf(12.0f / 0.5f) / logf(SCREEN_DIST_LOG_RATE), 5.73f, 0.01f);
}

// A placement saved at the old 1.2 m floor comes back where it was: no jump
// on load, on an adjust that does not move the stick, or on set-dims
static void testOldComfortPlacementLoadsWithoutJump(void) {
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 0.1f);
    f.curFovDeg = 50.0f;
    f.curDistM = 1.2f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    // An adjust that only touches the size starts from 1.2 m and saves 1.2 m
    f.nowNs = MS(1050);
    f.dt = 0.001f;
    f.rStickX = 0.6f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustActive == 1);
    CHECK_NEAR(res.distM, 1.2f, 1e-6f);
    CHECK(res.fovDeg > 50.0f && res.fovDeg < 50.1f);
    f.nowNs = MS(1400);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    screenInputStep(&st, &f, &res);
    float fovBefore = res.fovDeg;
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.distM, 1.2f, 1e-6f);
    // Let go still moving away from the 50 deg detent: the nudge glides on a little and stays
    // (a settle never turns back against the glide)
    CHECK(res.fovDeg >= fovBefore && res.fovDeg < fovBefore + 0.01f);

    Vec3 head = { 0.0f, 0.0f, 0.0f };
    ScreenPlacementState ps;
    memset(&ps, 0, sizeof(ps));
    ps.placementValid = 1;
    ps.screenPose.orientation.w = 1.0f;
    ps.screenPose.position.z = -1.2f;
    screenApplyLocalDims(&ps, head, 50.0f, 1.2f, 0.0f, 0, 0, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -1.2f, 1e-6f);
    CHECK_NEAR(ps.screenWidth, screenFlatWidth(50.0f, 1.2f), 1e-5f);
    // Nearer now goes through rather than stopping at 1.2 m
    screenApplyLocalDims(&ps, head, 30.0f, 0.6f, 0.0f, 0, 0, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -0.6f, 1e-6f);
    screenApplyLocalDims(&ps, head, 30.0f, 0.3f, 0.0f, 0, 0, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -0.5f, 1e-6f);
    // A room pins the screen: set-dims leaves it alone
    ps.screenPose.position.z = -2.5f;
    screenApplyLocalDims(&ps, head, 30.0f, 0.5f, 0.0f, 0, 1, NULL);
    CHECK_NEAR(ps.screenPose.position.z, -2.5f, 1e-6f);

    memset(&ps, 0, sizeof(ps));
    (void)screenUpdatePlacementForMode(&ps, head, 1.2f, screenFlatWidth(50.0f, 1.2f), 0.0f, 0, 1,
                                       NULL);
    CHECK_NEAR(ps.screenPose.position.z, -1.2f, 1e-5f);
}

static float distTo(XrPosef p, Vec3 head) {
    Vec3 pos = { p.position.x, p.position.y, p.position.z };
    Vec3 off = vecSub(pos, head);
    return sqrtf(vecDot(off, off));
}

static float stepLen(XrPosef a, XrPosef b) {
    float dx = a.position.x - b.position.x;
    float dy = a.position.y - b.position.y;
    float dz = a.position.z - b.position.z;
    return sqrtf(dx * dx + dy * dy + dz * dz);
}

static int facesHead(XrPosef p, Vec3 head) {
    Vec3 zLocal = { 0.0f, 0.0f, 1.0f };
    Vec3 pos = { p.position.x, p.position.y, p.position.z };
    Vec3 n = quatRotate(p.orientation, zLocal);
    Vec3 want = vecNorm(vecSub(head, pos));
    return vecDot(n, want) > 0.9999f;
}

// Item 3: a hand drag holds the same 0.5 m floor from the head, without a jump
static void testGrabDragHoldsNearFloorOffTheHead(void) {
    XrQuaternionf ident = { 0.0f, 0.0f, 0.0f, 1.0f };
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    const float eps = 1e-4f;

    // 1. Sphere drag at 0.6 m, head leaning in 0.3 m: untouched until the head
    //    is within 0.5 m, then held there, moving no more than the head does
    {
        XrPosef start = { ident, { 0.0f, 0.0f, -0.6f } };
        XrPosef grabAim = { ident, { 0.2f, -0.2f, -0.3f } };
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
        CHECK_NEAR(lvl.floorM, SCREEN_DIST_MIN_M, 1e-6f);
        XrPosef prevPose = start;
        for (int k = 0; k <= 60; k++) {
            Vec3 headNow = { 0.0f, 0.0f, -0.005f * (float)k };
            XrPosef pose = screenSphereDragLevel(&lvl, start, grabAim, grabAim, origin, headNow,
                                                 MS(11 * k));
            CHECK(distTo(pose, headNow) >= SCREEN_DIST_MIN_M - eps);
            CHECK(stepLen(pose, prevPose) <= 0.005f + eps);
            CHECK(facesHead(pose, headNow));
            if (k <= 20) {
                CHECK_NEAR(pose.position.z, -0.6f, 1e-6f);
            }
            else {
                CHECK_NEAR(pose.position.z, headNow.z - SCREEN_DIST_MIN_M, 1e-5f);
            }
            CHECK(isfinite(pose.position.x) && isfinite(pose.position.y));
            prevPose = pose;
        }
        // Swinging it round while leant in keeps it on the floor
        Vec3 yAxis = { 0.0f, 1.0f, 0.0f };
        Vec3 leant = { 0.0f, 0.0f, -0.3f };
        for (int k = 1; k <= 30; k++) {
            XrPosef aim = grabAim;
            aim.orientation = axisAngleQuat(yAxis, 0.02f * (float)k);
            XrPosef pose = screenSphereDragLevel(&lvl, start, grabAim, aim, origin, leant,
                                                 MS(700 + 11 * k));
            CHECK(distTo(pose, leant) >= SCREEN_DIST_MIN_M - eps);
            CHECK(stepLen(pose, prevPose) <= 0.02f);
            prevPose = pose;
        }
    }

    // 2. Picked up already nearer (the head leant in to 0.4 m): no jump at the
    //    grab, held at 0.4 m, and the floor comes back to 0.5 m once clear
    {
        XrPosef start = { ident, { 0.0f, 0.0f, -0.4f } };
        XrPosef grabAim = { ident, { 0.2f, -0.2f, -0.2f } };
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
        CHECK_NEAR(lvl.floorM, 0.4f, 1e-6f);
        XrPosef pose = screenSphereDragLevel(&lvl, start, grabAim, grabAim, origin, origin, 0);
        CHECK_NEAR(pose.position.z, -0.4f, 1e-6f);
        XrPosef prevPose = pose;
        // In by 5 cm, back out by 25 cm, in again to the grab head
        float path[] = { -0.01f, -0.02f, -0.03f, -0.04f, -0.05f, -0.03f, -0.01f, 0.0f, 0.02f,
                         0.05f, 0.08f, 0.1f, 0.15f, 0.2f, 0.15f, 0.12f, 0.1f, 0.08f, 0.05f,
                         0.02f, 0.0f };
        float prevZ = 0.0f;
        for (int i = 0; i < (int)(sizeof(path) / sizeof(path[0])); i++) {
            Vec3 headNow = { 0.0f, 0.0f, path[i] };
            pose = screenSphereDragLevel(&lvl, start, grabAim, grabAim, origin, headNow,
                                         MS(11 * (i + 1)));
            CHECK(stepLen(pose, prevPose) <= fabsf(path[i] - prevZ) + eps);
            CHECK(distTo(pose, headNow) >= 0.4f - eps);
            prevPose = pose;
            prevZ = path[i];
        }
        CHECK_NEAR(lvl.floorM, SCREEN_DIST_MIN_M, 1e-6f);
        CHECK_NEAR(pose.position.z, -SCREEN_DIST_MIN_M, 1e-5f);
    }

    // 3. A bar drag riding on the aim, pulled straight back through the head:
    //    free down to 0.5 m, then held there in front, never flipped behind,
    //    and free again once the pull comes back out past 0.5 m
    for (int lateral = 0; lateral < 2; lateral++) {
        float x = lateral ? 0.2f : 0.0f;
        XrPosef start = { ident, { x, 0.0f, -1.0f } };
        // Already square to the head, so there is no grab ease to wait out
        Vec3 startPos = { x, 0.0f, -1.0f };
        start.orientation = screenLevelTarget(startPos, origin, SCREEN_DRAG_FACE, 0.0f, 0.0f);
        XrPosef grabAim = { ident, { x, -0.2f, -0.4f } };
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
        XrPosef pose = start;
        XrPosef prevPose = start;
        float placed = 1.0f;
        Vec3 zero = { 0.0f, 0.0f, 0.0f };
        int heldFrames = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int j = 0; j <= 150; j++) {
                int k = pass == 0 ? j : 150 - j;
                XrPosef aim = grabAim;
                aim.position.z = -0.4f + 0.01f * (float)k;
                screenGrabMoveStepLevel(&lvl, 0, start, grabAim, aim, zero, 1.0f, origin,
                                        MS(11 * (pass * 151 + j)), &pose, &placed);
                float rawZ = -1.0f + 0.01f * (float)k;
                float rawD = sqrtf(x * x + rawZ * rawZ);
                CHECK(distTo(pose, origin) >= SCREEN_DIST_MIN_M - eps);
                CHECK(pose.position.z < 0.0f);
                CHECK(stepLen(pose, prevPose) <= (lateral ? 0.025f : 0.01f + eps));
                CHECK(facesHead(pose, origin));
                CHECK_NEAR(placed, distTo(pose, origin), 1e-5f);
                if (rawD >= SCREEN_DIST_MIN_M + 1e-3f && rawZ < 0.0f) {
                    CHECK_NEAR(pose.position.x, x, 1e-5f);
                    CHECK_NEAR(pose.position.z, rawZ, 1e-5f);
                }
                else {
                    heldFrames++;
                }
                prevPose = pose;
            }
        }
        CHECK(heldFrames > 100);
        // Back where it started once the aim is
        CHECK_NEAR(pose.position.z, -1.0f, 1e-5f);
        CHECK_NEAR(pose.position.x, x, 1e-5f);
    }

    // 4. Degenerate and unconstrained cases stay finite and untouched
    {
        ScreenLevel lvl;
        XrPosef onHead = { ident, { 0.0f, 0.0f, 0.0f } };
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, onHead, ident, origin, 0);
        CHECK(isfinite(lvl.floorM));
        Vec3 p = { 0.0f, 0.0f, 0.0f };
        CHECK(screenLevelHoldOffHead(&lvl, &p, origin) == 0);
        CHECK(isfinite(p.x) && isfinite(p.y) && isfinite(p.z));
        Vec3 out = { 0.0f, 0.0f, -0.7f };
        CHECK(screenLevelHoldOffHead(&lvl, &out, origin) == 0);
        CHECK_NEAR(lvl.floorM, SCREEN_DIST_MIN_M, 1e-6f);
        Vec3 nanPos = { NAN, 0.0f, -1.0f };
        CHECK(screenLevelHoldOffHead(&lvl, &nanPos, origin) == 0);
        Vec3 far = { 0.3f, 0.1f, -2.0f };
        Vec3 farCopy = far;
        CHECK(screenLevelHoldOffHead(&lvl, &far, origin) == 0);
        CHECK(memcmp(&far, &farCopy, sizeof(far)) == 0);
        CHECK(screenLevelHoldOffHead(NULL, &far, origin) == 0);
    }
}

// The head-locked readout and toast hang in front of a screen pulled nearer
// than they are, at the same size to the eye (待头显验证: 0.85 of the screen distance)
static void testHeadUiStaysInFrontOfNearScreen(void) {
    CHECK_NEAR(screenHeadUiDistM(0.8f, 3.0f), 0.8f, 1e-6f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 1.2f), 0.8f, 1e-6f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.95f), 0.8f, 1e-6f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.9f), 0.765f, 1e-5f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.5f), 0.425f, 1e-5f);
    // A head leaning in to 0.2-0.29 m of the screen: still in front of it, not
    // held at a 0.25 m floor behind it
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.2f), 0.17f, 1e-5f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.28f), 0.238f, 1e-5f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.01f), SCREEN_HEAD_UI_MIN_M, 1e-6f);
    for (float d = 0.06f; d <= 1.2f; d += 0.01f) {
        CHECK(screenHeadUiDistM(SCREEN_READOUT_DIST_M, d) < d);
    }
    CHECK_NEAR(screenHeadUiDistM(0.8f, 0.0f), 0.8f, 1e-6f);
    CHECK_NEAR(screenHeadUiDistM(0.8f, NAN), 0.8f, 1e-6f);
    for (float d = SCREEN_DIST_MIN_M; d <= SCREEN_DIST_COMFORT_M + 1e-4f; d += 0.05f) {
        float ui = screenHeadUiDistM(0.8f, d);
        CHECK(ui < d);
        CHECK(ui > 0.0f);
        // Nearer than the screen by at least the old 1.2 m margin's vergence
        // share at 0.5 m: 2 atan(0.0315 / ui) - 2 atan(0.0315 / d) > 1 deg
        float gapDeg = 2.0f * (atanf(0.0315f / ui) - atanf(0.0315f / d)) * 180.0f / (float)M_PI;
        CHECK(gapDeg > 0.5f);
    }
}

// An aim at hand, turned yawDeg about world up, then pitched pitchDeg (up positive)
static XrPosef reviewAim(Vec3 hand, float yawDeg, float pitchDeg) {
    const float deg2rad = (float)M_PI / 180.0f;
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    Vec3 right = { 1.0f, 0.0f, 0.0f };
    XrPosef a;
    a.orientation = quatNorm(quatMul(axisAngleQuat(up, yawDeg * deg2rad),
                                     axisAngleQuat(right, pitchDeg * deg2rad)));
    a.position.x = hand.x;
    a.position.y = hand.y;
    a.position.z = hand.z;
    return a;
}

static XrPosef reviewFacing(Vec3 pos, Vec3 ref, float tiltRad, float rollRad) {
    XrPosef p;
    p.position.x = pos.x;
    p.position.y = pos.y;
    p.position.z = pos.z;
    p.orientation = screenComputeFacingOrientation(pos, ref, tiltRad, rollRad, 0.0f);
    return p;
}

// Review of the drag branch: A1 aim lost mid drag, A2 through the zenith, the interrupted
// ease, MUST 2 face viewer against the head a drag squared to, the 1.2 m detent on a slow
// crossing, and C6 the held head distance
static void testDragReviewFixesFaceRefPoleAimLostDetentViewDist(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const int64_t frameNs = 11111111LL;
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    Vec3 hand = { 0.2f, -0.3f, -0.25f };

    // A2: the aim pitched up through the zenith and on over the back, 180 deg in 144 frames,
    // sphere and bar, near and far. Before: the screen jumped 196 mm (1 m) and 588 mm (3 m)
    // in one frame at the pole (bar up to 1205 mm) and turned round 180 deg in one frame.
    // After: no step longer than about one frame of arc, and the turn round at the pole is
    // eased (about 10 deg a frame over 0.3 s).
    for (int bar = 0; bar <= 1; bar++) {
        for (int di = 0; di < 2; di++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                float dist = di ? 3.0f : 1.0f;
                XrPosef start = reviewFacing((Vec3){ 0.0f, 0.0f, -dist }, origin, 0.0f, 0.0f);
                XrPosef grabAim = reviewAim(hand, 0.0f, 0.0f);
                ScreenLevel lvl;
                screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
                XrPosef pose = start;
                XrPosef prev = start;
                float placed = dist;
                float worstMove = 0.0f;
                float worstTurn = 0.0f;
                for (int f = 1; f <= 144; f++) {
                    XrPosef aim = reviewAim(hand, 0.0f, (float)sign * 180.0f * (float)f / 144.0f);
                    int64_t now = (int64_t)f * frameNs;
                    if (bar) {
                        screenGrabMoveStepLevel(&lvl, 0, start, grabAim, aim, origin, 1.0f,
                                                origin, now, &pose, &placed);
                    }
                    else {
                        pose = screenSphereDragLevel(&lvl, start, grabAim, aim, origin, origin,
                                                     now);
                    }
                    float mv = stepLen(prev, pose);
                    float turn = quatAngleBetween(prev.orientation, pose.orientation);
                    if (mv > worstMove) {
                        worstMove = mv;
                    }
                    if (turn > worstTurn) {
                        worstTurn = turn;
                    }
                    prev = pose;
                }
                float arc = dist * 1.25f * deg2rad;
                CHECK(worstMove < 1.7f * arc);
                CHECK(worstTurn < 12.0f * deg2rad);
                // Over the head and down the back: behind the viewer, upright and square to
                // the head once the turn round has eased out
                CHECK(pose.position.z > 0.0f);
                checkSquareToHead(pose, origin, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
            }
        }
    }

    // A1: the aim drops out for frames 5-29 at 72 Hz of a sphere drag picked up rolled 30 and
    // tilted 20 deg. Frozen meanwhile, the ease clock ran on and the frame the aim came back
    // turned the screen 32.7 deg at once; held with screenLevelHoldPose (what xr_input does on
    // those frames) the ease runs on through them.
    for (int hold = 0; hold <= 1; hold++) {
        XrPosef start = reviewFacing((Vec3){ 0.0f, 0.0f, -2.0f }, origin, 20.0f * deg2rad,
                                     30.0f * deg2rad);
        XrPosef grabAim = reviewAim(hand, 0.0f, 0.0f);
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
        XrPosef pose = start;
        XrPosef prev = start;
        float worstTurn = 0.0f;
        for (int f = 1; f <= 60; f++) {
            int64_t now = (int64_t)llround((double)f / 72.0 * 1e9);
            if (f < 5 || f >= 30) {
                pose = screenSphereDragLevel(&lvl, start, grabAim, grabAim, origin, origin, now);
            }
            else if (hold) {
                XrPosef before = pose;
                pose = screenLevelHoldPose(&lvl, pose, origin, now);
                // It stays where it was
                CHECK(stepLen(before, pose) < 1e-6f);
            }
            float turn = quatAngleBetween(prev.orientation, pose.orientation);
            if (turn > worstTurn) {
                worstTurn = turn;
            }
            prev = pose;
        }
        if (hold) {
            CHECK(worstTurn < 3.0f * deg2rad);
            checkSquareToHead(pose, origin, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
        }
        else {
            CHECK(worstTurn > 30.0f * deg2rad);
        }
    }
    {
        ScreenLevel off;
        memset(&off, 0, sizeof(off));
        XrPosef p = reviewFacing((Vec3){ 0.3f, 0.1f, -1.0f }, origin, 0.2f, 0.4f);
        XrPosef same = screenLevelHoldPose(&off, p, origin, 0);
        CHECK(memcmp(&same, &p, sizeof(p)) == 0);
        same = screenLevelHoldPose(NULL, p, origin, 0);
        CHECK(memcmp(&same, &p, sizeof(p)) == 0);
    }

    // Interrupted ease: an undo snapshot, recentre, a room or hands locked mid ease takes the
    // pose the ease lands on, not one frame of it (which kept part of the roll and tilt)
    {
        XrPosef start = reviewFacing((Vec3){ 0.4f, 0.2f, -2.0f }, origin, 20.0f * deg2rad,
                                     30.0f * deg2rad);
        XrPosef grabAim = reviewAim(hand, 0.0f, 0.0f);
        ScreenLevel lvl;
        screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, origin, 0);
        XrPosef pose = start;
        for (int f = 1; f <= 9; f++) {
            pose = screenSphereDragLevel(&lvl, start, grabAim,
                                         reviewAim(hand, -1.0f * (float)f, 0.5f * (float)f),
                                         origin, origin, (int64_t)f * frameNs);
        }
        // A tenth of a second in, most of the roll is still there
        CHECK(fabsf(screenPoseRoll(pose.orientation)) > 10.0f * deg2rad);
        ScreenLevel before = lvl;
        XrPosef landed = screenLevelLandedPose(&lvl, pose, origin);
        CHECK(memcmp(&before, &lvl, sizeof(lvl)) == 0);
        CHECK(lvl.active == 1);
        CHECK(stepLen(landed, pose) < 1e-6f);
        checkSquareToHead(landed, origin, SCREEN_DRAG_FACE, 0.0f, 1.6f, 0.9f, 0.0f, 0);
        XrPosef snapped = pose;
        ScreenLevel copy = lvl;
        screenLevelSnap(&copy, &snapped, origin);
        CHECK(memcmp(&snapped, &landed, sizeof(landed)) == 0);
        CHECK(copy.active == 0);
        // Recentre straight after the snap: no roll comes back
        XrPosef rec = screenRecentrePoseFrom(snapped, 1, origin);
        CHECK_NEAR(screenPoseRoll(rec.orientation), 0.0f, 1e-4f);
        // Nothing running: the pose as it is
        ScreenLevel idle;
        memset(&idle, 0, sizeof(idle));
        XrPosef asIs = screenLevelLandedPose(&idle, pose, origin);
        CHECK(memcmp(&asIs, &pose, sizeof(pose)) == 0);
        asIs = screenLevelLandedPose(NULL, pose, origin);
        CHECK(memcmp(&asIs, &pose, sizeof(pose)) == 0);
    }

    // MUST 2: with face viewer on, a drag squares the screen to the live head. The point the
    // screen faces is that head from then on, so the Tilt readout reads 0 and nudging Height,
    // re-setting Tilt or toggling face viewer off and on turns nothing. Before (against the
    // origin) at 0.5 m with the head 0.1 / 0.2 / 0.3 m off it: readout 11 / 20 / 25 deg (the
    // clamp), a Height nudge turned it 1.9 / 3.4 / 4.7 deg, the toggle 11 / 20 / 27 deg.
    {
        CHECK(screenFaceRefAfterDrag(NULL, origin, (Vec3){ 1.0f, 2.0f, 3.0f }).x == 0.0f);
        float offs[3] = { 0.1f, 0.2f, 0.3f };
        for (int k = 0; k < 3; k++) {
            Vec3 head = { 0.0f, offs[k], 0.5f * offs[k] };
            XrPosef start = reviewFacing((Vec3){ 0.1f, 0.0f, -0.5f }, origin, 0.0f, 0.0f);
            XrPosef grabAim = reviewAim(hand, 0.0f, 0.0f);
            ScreenLevel lvl;
            screenLevelBegin(&lvl, SCREEN_DRAG_FACE, start, grabAim.orientation, head, 0);
            XrPosef pose = start;
            Vec3 ref = origin;
            for (int f = 1; f <= 40; f++) {
                XrPosef aim = reviewAim(hand, -10.0f * (float)f / 40.0f,
                                        15.0f * (float)f / 40.0f);
                pose = screenSphereDragLevel(&lvl, start, grabAim, aim, head, head,
                                             (int64_t)f * frameNs);
                ref = screenFaceRefAfterDrag(&lvl, ref, head);
            }
            CHECK_NEAR(ref.x, head.x, 1e-7f);
            CHECK_NEAR(ref.y, head.y, 1e-7f);
            CHECK_NEAR(ref.z, head.z, 1e-7f);
            screenLevelRelease(&lvl, pose, head);
            screenLevelSettle(&lvl, &pose, 2000000000LL);
            float maxTilt = 25.0f * deg2rad;
            CHECK_NEAR(screenCogReadTiltRad(pose, ref, 1, maxTilt), 0.0f, 1e-4f);
            // The origin's readout is what the gear showed before
            CHECK(fabsf(screenCogReadTiltRad(pose, origin, 1, maxTilt)) > 10.0f * deg2rad);
            // Height nudged 1 mm: still square to the head, turned by no more than the
            // millimetre itself turns it (0.1 deg at 0.5 m)
            XrPosef h = pose;
            float tiltOff = 0.0f;
            screenCogApplyHeightY(&h, ref, 1, pose.position.y + 0.001f, &tiltOff);
            CHECK(quatAngleBetween(h.orientation, pose.orientation) < 0.2f * deg2rad);
            CHECK_NEAR(tiltOff, 0.0f, 1e-4f);
            XrPosef hOrigin = pose;
            float tiltOffOrigin = 0.0f;
            screenCogApplyHeightY(&hOrigin, origin, 1, pose.position.y + 0.001f, &tiltOffOrigin);
            CHECK(quatAngleBetween(hOrigin.orientation, pose.orientation) > 1.5f * deg2rad);
            // Tilt set to what it reads: nothing moves
            XrPosef t = pose;
            float tiltOff2 = 0.0f;
            screenCogApplyTiltRad(&t, ref, 1, screenCogReadTiltRad(pose, ref, 1, maxTilt),
                                  &tiltOff2);
            CHECK(quatAngleBetween(t.orientation, pose.orientation) < 1e-3f * deg2rad + 1e-4f);
            // Toggle off, then on (turning on sets the reference to the head)
            XrPosef g = pose;
            float captured = screenCogReadTiltRad(g, ref, 1, maxTilt);
            screenToggleFaceViewerPose(&g, ref, captured, 0);
            screenToggleFaceViewerPose(&g, head, 0.0f, 1);
            CHECK(quatAngleBetween(g.orientation, pose.orientation) < 1e-3f);
            // Recentre faces the origin again and keeps a zero offset, not the old error
            XrPosef rec = screenRecentrePoseFrom(pose, 1, ref);
            CHECK_NEAR(screenCogReadTiltRad(rec, origin, 1, maxTilt), 0.0f, 1e-4f);
            CHECK_NEAR(screenPoseRoll(rec.orientation), 0.0f, 1e-4f);
            // LEVEL, nothing active, or a NaN head keep the reference as it was
            ScreenLevel lv2;
            screenLevelBegin(&lv2, SCREEN_DRAG_LEVEL, start, grabAim.orientation, head, 0);
            Vec3 kept = screenFaceRefAfterDrag(&lv2, origin, head);
            CHECK(kept.x == 0.0f && kept.y == 0.0f && kept.z == 0.0f);
            lv2.mode = SCREEN_DRAG_FACE;
            lv2.active = 0;
            kept = screenFaceRefAfterDrag(&lv2, origin, head);
            CHECK(kept.x == 0.0f && kept.y == 0.0f && kept.z == 0.0f);
            lv2.active = 1;
            kept = screenFaceRefAfterDrag(&lv2, origin, (Vec3){ NAN, 0.0f, 0.0f });
            CHECK(kept.x == 0.0f && kept.y == 0.0f && kept.z == 0.0f);
        }
    }

    // Detent at 1.2 m on a slow crossing (half stick, 72 Hz, 2.5 m in to 0.5 m). Before: the
    // 2.0 m tick came and the 1.2 m one was missed (each step was smaller than its 1e-4 m
    // margin); after: both, once each. Starting on 1.2 m and moving off it ticks nothing.
    {
        ScreenInputState st;
        ScreenInputResult r;
        screenInputInit(&st);
        ScreenInputFrame f = baseFrame(MS(1000), 1.0f / 72.0f);
        f.curFovDeg = 30.0f;
        f.curDistM = 2.5f;
        f.triggerDown = 1;
        screenInputStep(&st, &f, &r);
        float prevD = r.distM;
        int ticks = 0;
        int at12 = 0;
        int at20 = 0;
        for (int i = 1; i <= 9000; i++) {
            f.nowNs = MS(1000) + (int64_t)((double)i / 72.0 * 1e9);
            f.rStickY = -0.35f;
            screenInputStep(&st, &f, &r);
            if (r.hapticEvent == SCREEN_HAPTIC_DETENT) {
                ticks++;
                if (prevD > 1.2f && r.distM <= 1.2f) {
                    at12++;
                }
                if (prevD > 2.0f && r.distM <= 2.0f) {
                    at20++;
                }
            }
            prevD = r.distM;
        }
        CHECK(at12 == 1);
        CHECK(at20 == 1);
        CHECK(ticks == 2);
        CHECK(r.distM < 1.2f);
        for (int dir = -1; dir <= 1; dir += 2) {
            screenInputInit(&st);
            f = baseFrame(MS(1000), 1.0f / 90.0f);
            f.curFovDeg = 30.0f;
            f.curDistM = 1.2f;
            f.triggerDown = 1;
            screenInputStep(&st, &f, &r);
            int detents = 0;
            for (int i = 1; i <= 40; i++) {
                f.nowNs = MS(1000) + (int64_t)((double)i / 90.0 * 1e9);
                f.rStickY = (float)dir;
                screenInputStep(&st, &f, &r);
                if (r.hapticEvent == SCREEN_HAPTIC_DETENT) {
                    detents++;
                }
            }
            CHECK(detents == 0);
        }
    }

    // C6: the viewing distance the overlays size against, from the head, held against sway
    {
        XrPosef screen = reviewFacing((Vec3){ 0.0f, 0.0f, -0.5f }, origin, 0.0f, 0.0f);
        ScreenViewDist vd;
        memset(&vd, 0, sizeof(vd));
        CHECK_NEAR(screenViewDistStep(&vd, screen, origin), 0.5f, 1e-6f);
        // Swaying 2.5 cm to and fro (inside the 3 cm band): nothing moves
        float worst = 0.0f;
        for (int i = 0; i < 400; i++) {
            Vec3 head = { 0.01f * sinf((float)i * 0.3f), 0.0f, -0.025f * sinf((float)i * 0.1f) };
            float d = screenViewDistStep(&vd, screen, head);
            if (fabsf(d - 0.5f) > worst) {
                worst = fabsf(d - 0.5f);
            }
        }
        CHECK(worst < 1e-6f);
        // Leaning in 10 cm: it follows, 3 cm of play kept
        float lean = screenViewDistStep(&vd, screen, (Vec3){ 0.0f, 0.0f, -0.1f });
        CHECK_NEAR(lean, 0.43f, 1e-5f);
        // Back 2 cm: held
        CHECK_NEAR(screenViewDistStep(&vd, screen, (Vec3){ 0.0f, 0.0f, -0.08f }), 0.43f, 1e-5f);
        // At 3 m the band is 6%: 18 cm
        XrPosef far = reviewFacing((Vec3){ 0.0f, 0.0f, -3.0f }, origin, 0.0f, 0.0f);
        CHECK_NEAR(screenViewDistStep(&vd, far, origin), 3.0f, 1e-5f);
        CHECK_NEAR(screenViewDistStep(&vd, far, (Vec3){ 0.0f, 0.0f, -0.15f }), 3.0f, 1e-5f);
        CHECK_NEAR(screenViewDistStep(&vd, far, (Vec3){ 0.0f, 0.0f, -0.3f }), 2.88f, 1e-4f);
        // The screen moved: exact at once
        XrPosef moved = far;
        moved.position.x = 0.4f;
        float exact = sqrtf(0.4f * 0.4f + 2.7f * 2.7f);
        CHECK_NEAR(screenViewDistStep(&vd, moved, (Vec3){ 0.0f, 0.0f, -0.3f }), exact, 1e-5f);
        // Second review: a screen nudged by less than the band is carried by the nudge, not
        // re-seeded to the live head. Before: 1 mm put it at the head's 2.851 m (15 cm at once).
        {
            ScreenViewDist nv;
            memset(&nv, 0, sizeof(nv));
            XrPosef s3 = reviewFacing((Vec3){ 0.0f, 0.0f, -3.0f }, origin, 0.0f, 0.0f);
            Vec3 lean = { 0.0f, 0.0f, -0.15f };
            CHECK_NEAR(screenViewDistStep(&nv, s3, origin), 3.0f, 1e-5f);
            CHECK_NEAR(screenViewDistStep(&nv, s3, lean), 3.0f, 1e-5f);
            XrPosef s3n = s3;
            s3n.position.z -= 0.001f;
            CHECK_NEAR(screenViewDistStep(&nv, s3n, lean), 3.001f, 1e-5f);
            // Nudged +-1 mm for 600 frames: it goes with the screen, never towards the head
            float worstOff = 0.0f;
            for (int i = 0; i < 600; i++) {
                XrPosef p = s3;
                p.position.z -= (i & 1) ? 0.001f : 0.0f;
                float d = screenViewDistStep(&nv, p, lean);
                float want = 3.0f + ((i & 1) ? 0.001f : 0.0f);
                if (fabsf(d - want) > worstOff) worstOff = fabsf(d - want);
            }
            CHECK(worstOff < 1e-4f);
            // Carried 1 m nearer in 1 mm steps: it ends within the band of the live distance
            float d = 0.0f;
            for (int i = 1; i <= 1000; i++) {
                XrPosef p = s3;
                p.position.z = -3.0f + 0.001f * (float)i;
                d = screenViewDistStep(&nv, p, lean);
            }
            float live = 2.0f - 0.15f;
            CHECK(d > live);
            CHECK(d - live <= SCREEN_VIEW_DIST_BAND_FRAC * d + 2e-3f);
        }
        // Where the screen was put (ScreenSetDist): the stick's distance while the screen is where
        // it left it, the origin's once anything else moves it
        {
            ScreenSetDist sd;
            memset(&sd, 0, sizeof(sd));
            XrPosef put = reviewFacing((Vec3){ 0.0f, 0.0f, -1.25f }, origin, 0.0f, 0.0f);
            CHECK_NEAR(screenSetDistRead(&sd, put), 1.25f, 1e-5f);
            screenSetDistStamp(&sd, put, 1.2f);
            CHECK_NEAR(screenSetDistRead(&sd, put), 1.2f, 1e-6f);
            XrPosef other = put;
            other.position.z -= 0.001f;
            CHECK_NEAR(screenSetDistRead(&sd, other), 1.251f, 1e-5f);
            CHECK_NEAR(screenSetDistRead(&sd, put), 1.2f, 1e-6f);
            CHECK_NEAR(screenSetDistRead(NULL, put), 1.25f, 1e-5f);
            screenSetDistStamp(&sd, put, NAN);
            CHECK_NEAR(screenSetDistRead(&sd, put), 1.25f, 1e-5f);
            screenSetDistStamp(&sd, put, 0.0f);
            CHECK(sd.valid == 0);
            screenSetDistStamp(NULL, put, 1.2f);
        }
        // A head right at the screen reads the 0.25 m floor, not 3 m
        XrPosef nearS = reviewFacing((Vec3){ 0.0f, 0.0f, -0.5f }, origin, 0.0f, 0.0f);
        CHECK_NEAR(screenViewDistStep(&vd, nearS, (Vec3){ 0.0f, 0.0f, -0.45f }),
                   SCREEN_VIEW_DIST_MIN_M, 1e-6f);
        // A non-finite head keeps what is held; nothing held reads the default
        CHECK_NEAR(screenViewDistStep(&vd, nearS, (Vec3){ NAN, 0.0f, 0.0f }),
                   SCREEN_VIEW_DIST_MIN_M, 1e-6f);
        ScreenViewDist fresh;
        memset(&fresh, 0, sizeof(fresh));
        CHECK_NEAR(screenViewDistStep(&fresh, nearS, (Vec3){ NAN, 0.0f, 0.0f }),
                   SCREEN_DIST_DEFAULT_M, 1e-6f);
        // No state: the raw distance, floored
        CHECK_NEAR(screenViewDistStep(NULL, nearS, (Vec3){ 0.0f, 0.0f, -0.1f }), 0.4f, 1e-5f);
        CHECK_NEAR(screenViewDistStep(NULL, nearS, (Vec3){ 0.0f, 0.0f, -0.4f }),
                   SCREEN_VIEW_DIST_MIN_M, 1e-6f);
        CHECK_NEAR(screenViewDistStep(NULL, nearS, (Vec3){ NAN, 0.0f, 0.0f }),
                   SCREEN_VIEW_DIST_MIN_M, 1e-6f);
    }
}

// Second review, M1: the aim carried past the zenith or the nadir a few degrees to one side.
// Before: the frame it left the 5 deg hold picked the heading round the wrong way, so the
// screen jumped up to 133 mm (sphere, 1 m) and 656 mm (hand carry) in one frame and turned up
// to 88 deg in one frame; wobbling +-4 deg over the zenith for 10 s jumped 80-90 mm (hand
// 350-566 mm) 4-5 times and restarted the ease 14 times. Now the screen is carried by the aim's
// own step and turns round at a bounded rate: every frame it moves at most 1.5 times the aim's
// arc that frame and turns at most 12 deg, d = 0-6 deg, 30-360 deg/s, 72 and 90 Hz, sphere and
// hand carry, zenith and nadir, FACE and LEVEL.
static uint32_t poleRand = 1;
static float poleNoise(void) {
    poleRand = poleRand * 1664525u + 1013904223u;
    return (float)(poleRand >> 8) / 16777216.0f - 0.5f;
}

typedef struct {
    float worstRatio;
    float worstTurn;
    int turns;
    float headingTravel;
    int measured;
} PoleRun;

// wobble 0: the aim pitched from level on past the pole at speedDeg/s, offDeg beside it.
// wobble 1: up to the pole over 2 s, then 10 s wobbling ampDeg about it offDeg to the side.
static PoleRun runPolePass(int wobble, int mode, int hz, int hand, float offDeg, float speedDeg,
                           int nadir, float ampDeg) {
    const float deg2rad = (float)M_PI / 180.0f;
    Vec3 xLocal = { 1.0f, 0.0f, 0.0f };
    Vec3 yLocal = { 0.0f, 1.0f, 0.0f };
    Vec3 ahead = { 0.0f, 0.0f, -1.0f };
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    PoleRun r = { 0.0f, 0.0f, 0, 0.0f, 0 };
    int64_t frameNs = 1000000000LL / hz;
    float dt = 1.0f / (float)hz;
    XrPosef screen = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -1.0f } };
    screen.orientation = screenComputeFacingOrientation((Vec3){ 0.0f, 0.0f, -1.0f }, head,
                                                        0.0f, 0.0f, 0.0f);
    XrPosef grabAim = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, 0.0f } };
    if (hand) {
        grabAim.position.x = 0.2f;
        grabAim.position.y = -0.3f;
        grabAim.position.z = -0.25f;
    }
    grabAim.orientation = axisAngleQuat(yLocal, wobble ? 0.0f : -offDeg * deg2rad);
    Vec3 lever = { screen.position.x - grabAim.position.x, screen.position.y - grabAim.position.y,
                   screen.position.z - grabAim.position.z };
    float leverM = sqrtf(vecDot(lever, lever));
    ScreenLevel lvl;
    int64_t now = 1000000000LL;
    screenLevelBegin(&lvl, mode, screen, grabAim.orientation, head, now);
    XrPosef prev = screen;
    Vec3 prevF = quatRotate(grabAim.orientation, ahead);
    int pending = 0;
    float placed = 1.0f;
    int frames = wobble ? 12 * hz : (int)(200.0f / speedDeg * (float)hz) + 1;
    poleRand = 1;
    for (int f = 1; f <= frames; f++) {
        now += frameNs;
        float t = (float)f * dt;
        float pitch;
        float side = offDeg;
        if (!wobble) {
            pitch = speedDeg * t;
        }
        else if (t < 2.0f) {
            pitch = 90.0f * t / 2.0f;
            side = (offDeg + 0.5f * ampDeg) * t / 2.0f;
        }
        else {
            float tt = t - 2.0f;
            pitch = 90.0f + ampDeg * sinf(2.0f * (float)M_PI * 0.7f * tt) + 0.3f * poleNoise();
            side = offDeg + 0.5f * ampDeg * cosf(2.0f * (float)M_PI * 0.45f * tt);
        }
        if (nadir) {
            pitch = -pitch;
        }
        XrPosef aim = grabAim;
        aim.orientation = quatMul(axisAngleQuat(xLocal, pitch * deg2rad),
                                  axisAngleQuat(yLocal, -side * deg2rad));
        XrPosef pose = prev;
        if (hand) {
            screenGrabMoveStepLevel(&lvl, 0, screen, grabAim, aim, head, 1.0f, head, now,
                                    &pose, &placed);
        }
        else {
            pose = screenSphereDragLevel(&lvl, screen, grabAim, aim, head, head, now);
        }
        Vec3 f1 = quatRotate(aim.orientation, ahead);
        Vec3 c = vecCross(prevF, f1);
        float arc = leverM * atan2f(sqrtf(vecDot(c, c)), vecDot(prevF, f1));
        prevF = f1;
        int measure = !wobble || t >= 2.05f;
        // On a pass a hand pulling the screen through the head's 0.5 m floor slides it round
        // the floor's rim (testGrabDragHoldsNearFloorOffTheHead), which is not the pole: those
        // frames are left out. Wobbling over the head it stays on the floor and is measured.
        Vec3 pp = { prev.position.x, prev.position.y, prev.position.z };
        Vec3 cp = { pose.position.x, pose.position.y, pose.position.z };
        int onFloor = !wobble && (sqrtf(vecDot(pp, pp)) < lvl.floorM + 1e-3f
                                  || sqrtf(vecDot(cp, cp)) < lvl.floorM + 1e-3f);
        if (measure && !onFloor) {
            Vec3 d = vecSub(cp, pp);
            float ratio = (sqrtf(vecDot(d, d)) - 1e-4f) / fmaxf(arc, 1e-6f);
            r.worstRatio = fmaxf(r.worstRatio, ratio);
            r.measured++;
        }
        if (measure) {
            r.worstTurn = fmaxf(r.worstTurn, quatAngleBetween(prev.orientation, pose.orientation));
            r.headingTravel += fabsf(atan2f(sinf(screenPoseYaw(pose.orientation)
                                                 - screenPoseYaw(prev.orientation)),
                                            cosf(screenPoseYaw(pose.orientation)
                                                 - screenPoseYaw(prev.orientation))));
            if (lvl.yawPending && !pending) {
                r.turns++;
            }
        }
        pending = lvl.yawPending;
        prev = pose;
    }
    return r;
}

static void testDragBesideThePoleStaysContinuous(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const float offs[] = { 0.0f, 1.0f, 2.0f, 3.0f, 4.5f, 6.0f };
    const float speeds[] = { 30.0f, 90.0f, 180.0f, 360.0f };
    const int hzs[] = { 72, 90 };
    const int modes[] = { SCREEN_DRAG_FACE, SCREEN_DRAG_LEVEL };
    float worstRatio = 0.0f;
    float worstTurn = 0.0f;
    int worstTurns = 0;
    for (int mi = 0; mi < 2; mi++)
    for (int hi = 0; hi < 2; hi++)
    for (int hand = 0; hand <= 1; hand++)
    for (int oi = 0; oi < 6; oi++)
    for (int si = 0; si < 4; si++)
    for (int nadir = 0; nadir <= 1; nadir++) {
        PoleRun r = runPolePass(0, modes[mi], hzs[hi], hand, offs[oi], speeds[si], nadir, 0.0f);
        CHECK(r.measured > 10);
        CHECK(r.worstRatio <= 1.5f);
        CHECK(r.worstTurn <= 12.0f * deg2rad);
        // One turn round over the pole, a few short ones where the head's bearing swings
        // fastest beside it, never one per frame
        CHECK(r.turns <= 4);
        worstRatio = fmaxf(worstRatio, r.worstRatio);
        worstTurn = fmaxf(worstTurn, r.worstTurn);
        worstTurns = r.turns > worstTurns ? r.turns : worstTurns;
    }
    printf("  pole pass: worst step %.2f x the aim's arc, worst turn %.2f deg a frame, "
           "at most %d turn rounds\n", worstRatio, worstTurn / deg2rad, worstTurns);

    // 10 s of wobble over the pole: no step over 1.5 arcs or turn over 12 deg, a bounded number
    // of turns, and straight through the pole on the sphere the heading never moves
    const float amps[] = { 0.5f, 1.0f, 2.0f, 4.0f };
    const float sides[] = { 0.0f, 1.0f, 2.0f, 3.0f, 6.0f };
    worstRatio = 0.0f;
    worstTurn = 0.0f;
    worstTurns = 0;
    for (int mi = 0; mi < 2; mi++)
    for (int hi = 0; hi < 2; hi++)
    for (int hand = 0; hand <= 1; hand++)
    for (int oi = 0; oi < 5; oi++)
    for (int ai = 0; ai < 4; ai++)
    for (int nadir = 0; nadir <= 1; nadir++) {
        PoleRun r = runPolePass(1, modes[mi], hzs[hi], hand, sides[oi], 0.0f, nadir, amps[ai]);
        CHECK(r.measured > 99 * hzs[hi] / 10);
        CHECK(r.worstRatio <= 1.5f);
        CHECK(r.worstTurn <= 12.0f * deg2rad);
        CHECK(r.turns <= 8);
        if (!hand && sides[oi] == 0.0f) {
            CHECK(r.turns == 0);
            CHECK(r.headingTravel < 1e-3f);
        }
        worstRatio = fmaxf(worstRatio, r.worstRatio);
        worstTurn = fmaxf(worstTurn, r.worstTurn);
        worstTurns = r.turns > worstTurns ? r.turns : worstTurns;
    }
    printf("  pole wobble: worst step %.2f x the aim's arc, worst turn %.2f deg a frame, "
           "at most %d turn rounds in 10 s\n", worstRatio, worstTurn / deg2rad, worstTurns);
}

// Third review, MUST 1: a drag let go while the heading is still turning toward the head's
// bearing (the ease itself done) finishes that turn after the release. Before, the release
// ended it there: a sphere drag flicked at 1200 deg/s for 0.25 s and let go was left 19.8 deg
// off the head for good (73.2 deg let go at 0.32 s, 95.1 deg carried by the hand, 71.7 deg let
// go just after crossing the zenith at 180 deg/s), saved so, and the next cog Tilt or Height
// nudge squared it 20-95 deg at once. Now within 0.5 s of the release it is square to the head
// (to 0.5 deg), the pose saved is the one shown, and a nudge moves only what was asked.
static XrQuaternionf releaseAim(float yawRad, float elevRad) {
    Vec3 xAxis = { 1.0f, 0.0f, 0.0f };
    Vec3 yAxis = { 0.0f, 1.0f, 0.0f };
    return quatMul(axisAngleQuat(yAxis, yawRad), axisAngleQuat(xAxis, elevRad));
}

static float releaseYawErr(XrPosef p, Vec3 head) {
    Vec3 n = quatRotate(p.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    float dx = head.x - p.position.x;
    float dz = head.z - p.position.z;
    if (n.x * n.x + n.z * n.z < 1e-8f || dx * dx + dz * dz < 1e-8f) {
        return 0.0f;
    }
    float a = atan2f(n.x, n.z) - atan2f(dx, dz);
    return fabsf(atan2f(sinf(a), cosf(a)));
}

static void testReleaseFinishesTheTurnTowardTheHead(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const float hz = 72.0f;
    const int64_t frameNs = (int64_t)(1e9f / hz);
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    Vec3 handPos = { 0.2f, -0.3f, -0.25f };
    // hand, path (0 a yaw flick of speed for flickS, 1 over the zenith), release after relS
    struct { int hand; int path; float speed; float flickS; float relS; } cases[] = {
        { 0, 0, 1200.0f, 0.25f, 0.25f }, { 0, 0, 1200.0f, 0.40f, 0.32f },
        { 1, 0, 1200.0f, 0.40f, 0.32f }, { 0, 1, 180.0f, 0.40f, 0.40f },
        { 1, 0, 1200.0f, 0.25f, 0.25f }, { 0, 1, 360.0f, 0.30f, 0.35f },
    };
    float worstAtRelease = 0.0f;
    float worstAfter = 0.0f;
    float worstSavedOff = 0.0f, worstReleaseOff = 0.0f;
    for (size_t ci = 0; ci < sizeof(cases) / sizeof(cases[0]); ci++) {
        for (int mi = 0; mi < 2; mi++) {
            int mode = mi ? SCREEN_DRAG_LEVEL : SCREEN_DRAG_FACE;
            int hand = cases[ci].hand;
            Vec3 org = hand ? handPos : head;
            float e0 = cases[ci].path ? 60.0f * deg2rad : 0.0f;
            Vec3 dir = quatRotate(releaseAim(0.0f, e0), (Vec3){ 0.0f, 0.0f, -1.0f });
            Vec3 sp = { org.x + 1.5f * dir.x, org.y + 1.5f * dir.y, org.z + 1.5f * dir.z };
            XrPosef screen = { screenComputeFacingOrientation(sp, head, 0.0f, 0.0f, 0.0f),
                               { sp.x, sp.y, sp.z } };
            XrPosef grabAim = { releaseAim(0.0f, e0), { handPos.x, handPos.y, handPos.z } };
            ScreenLevel lvl;
            int64_t now = 1000000000LL;
            screenLevelBegin(&lvl, mode, screen, grabAim.orientation, head, now);
            XrPosef pose = screen;
            float yaw = 0.0f;
            float el = e0;
            int relFrames = (int)(cases[ci].relS * hz);
            for (int f = 1; f <= relFrames; f++) {
                now += frameNs;
                float t = (float)f / hz;
                if (cases[ci].path == 0) {
                    float sn = t < cases[ci].flickS ? sinf((float)M_PI * t / cases[ci].flickS) : 0.0f;
                    yaw += cases[ci].speed * deg2rad * sn * sn / hz;
                }
                else if (t < cases[ci].flickS) {
                    el += cases[ci].speed * deg2rad / hz;
                }
                XrPosef aim = grabAim;
                aim.orientation = releaseAim(yaw, el);
                if (hand) {
                    float placed = 1.5f;
                    screenGrabMoveStepLevel(&lvl, 0, screen, grabAim, aim, (Vec3){ 0.0f, 0.0f, 0.0f },
                                            1.0f, head, now, &pose, &placed);
                }
                else {
                    pose = screenSphereDragLevel(&lvl, screen, grabAim, aim, head, head, now);
                }
            }
            float atRelease = releaseYawErr(pose, head);
            worstAtRelease = fmaxf(worstAtRelease, atRelease);
            // What xr_input does: the release saves the pose, and so does the settle landing it.
            // What the release saves (writeInputPose) is where the settle lands, not the frame
            // of it the release is on, so a video switch or a restart before it lands (the app
            // restoring that save) keeps the pose it was going to
            XrPosef atRel = pose;
            int running = screenLevelRelease(&lvl, pose, head);
            XrPosef saved = screenLevelLandedPose(&lvl, pose, head);
            XrPosef savedAtRelease = saved;
            if (atRelease > 1.0f * deg2rad) {
                CHECK(running == 1);
            }
            int landed = !running;
            float after = 0.0f;
            for (int f = 1; f <= (int)hz; f++) {
                now += frameNs;
                if (screenLevelSettle(&lvl, &pose, now)) {
                    saved = screenLevelLandedPose(&lvl, pose, head);
                    landed = 1;
                }
                if ((float)f / hz >= 0.5f) {
                    after = fmaxf(after, releaseYawErr(pose, head));
                }
            }
            worstAfter = fmaxf(worstAfter, after);
            CHECK(landed);
            CHECK(lvl.active == 0);
            CHECK(after <= 0.5f * deg2rad);
            CHECK(memcmp(&saved, &pose, sizeof(pose)) == 0);
            // Saved at the release: the landed pose (where it is, turned as it lands), where
            // the frame of the release was as much as atRelease off it
            CHECK(memcmp(&savedAtRelease.position, &pose.position, sizeof(pose.position)) == 0);
            float savedOff = quatAngleBetween(savedAtRelease.orientation, pose.orientation);
            worstSavedOff = fmaxf(worstSavedOff, savedOff);
            CHECK(savedOff < 0.05f * deg2rad);
            if (running) {
                worstReleaseOff = fmaxf(worstReleaseOff,
                                        quatAngleBetween(atRel.orientation, pose.orientation));
            }
            // A Height nudge on what was saved turns it no more than it would a screen squared
            // up there in the first place, and moves it only up
            if (mode == SCREEN_DRAG_FACE) {
                Vec3 at = { saved.position.x, saved.position.y, saved.position.z };
                XrPosef square = { screenComputeFacingOrientation(at, head, 0.0f, 0.0f, 0.0f),
                                   saved.position };
                XrPosef nudged = saved;
                float tilt = screenCogReadTiltRad(saved, head, 1, 0.6981f);
                screenCogApplyHeightY(&nudged, head, 1, saved.position.y + 0.01f, &tilt);
                XrPosef nudgedSquare = square;
                float tiltSquare = 0.0f;
                screenCogApplyHeightY(&nudgedSquare, head, 1, square.position.y + 0.01f,
                                      &tiltSquare);
                CHECK(quatAngleBetween(nudged.orientation, nudgedSquare.orientation)
                      < 0.6f * deg2rad);
                CHECK(quatAngleBetween(nudged.orientation, saved.orientation) < 1.5f * deg2rad);
                CHECK_NEAR(nudged.position.x, saved.position.x, 1e-6f);
                CHECK_NEAR(nudged.position.z, saved.position.z, 1e-6f);
                CHECK_NEAR(nudged.position.y, saved.position.y + 0.01f, 1e-5f);
            }
        }
    }
    CHECK(worstAtRelease > 60.0f * deg2rad);
    CHECK(worstReleaseOff > 10.0f * deg2rad);
    printf("  release: up to %.1f deg off the head when let go, %.2f deg 0.5 s later; saved at"
           " the release %.3f deg off where it lands (the release's own frame %.1f)\n",
           worstAtRelease / deg2rad, worstAfter / deg2rad, worstSavedOff / deg2rad,
           worstReleaseOff / deg2rad);
}

// Third review, SHOULD 1: a screen grabbed away from its centre (0.5 m right, 0.2 m up) and
// swept 90 deg sideways and back high up comes back where it was. Before, carried by the aim's
// own step and only drawn toward the turret by 0.4 of it, it twisted away by about the sweep
// times the sine of the elevation: the centre came back 180.6 mm off at 40 deg, 213.8 at 50
// and about 281 mm after five trips. Now away from the poles it steps as the turret does, so
// the same holds round a box that does not retrace its way (which the aim's own step alone,
// carried without any draw toward the turret, would leave twisted by the area it went round).
static void testOffCentreRoundTripComesBack(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const float hz = 72.0f;
    const int64_t frameNs = (int64_t)(1e9f / hz);
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    Vec3 handPos = { 0.2f, -0.3f, -0.25f };
    float worst = 0.0f;
    for (int hand = 0; hand <= 1; hand++)
    for (int mi = 0; mi < 2; mi++)
    for (int ei = 0; ei <= 7; ei++)
    for (int loops = 1; loops <= 5; loops += 4)
    for (int shape = 0; shape <= 1; shape++) {
        int mode = mi ? SCREEN_DRAG_LEVEL : SCREEN_DRAG_FACE;
        float e = (float)(ei * 10) * deg2rad;
        Vec3 org = hand ? handPos : head;
        Vec3 dir = quatRotate(releaseAim(0.0f, e), (Vec3){ 0.0f, 0.0f, -1.0f });
        Vec3 hit = { org.x + 1.5f * dir.x, org.y + 1.5f * dir.y, org.z + 1.5f * dir.z };
        XrQuaternionf ori = screenComputeFacingOrientation(hit, head, 0.0f, 0.0f, 0.0f);
        Vec3 lx = quatRotate(ori, (Vec3){ 1.0f, 0.0f, 0.0f });
        Vec3 ly = quatRotate(ori, (Vec3){ 0.0f, 1.0f, 0.0f });
        Vec3 c = { hit.x + 0.5f * lx.x + 0.2f * ly.x, hit.y + 0.5f * lx.y + 0.2f * ly.y,
                   hit.z + 0.5f * lx.z + 0.2f * ly.z };
        XrPosef screen = { ori, { c.x, c.y, c.z } };
        XrPosef grabAim = { releaseAim(0.0f, e), { handPos.x, handPos.y, handPos.z } };
        ScreenLevel lvl;
        int64_t now = 1000000000LL;
        screenLevelBegin(&lvl, mode, screen, grabAim.orientation, head, now);
        XrPosef pose = screen;
        int n = (int)(2.0f * hz);
        for (int lp = 0; lp < loops; lp++) {
            for (int f = 1; f <= n; f++) {
                now += frameNs;
                float u = (float)f / (float)n;
                float y;
                float el = e;
                if (shape == 0) {
                    // 90 deg sideways and back along the same way
                    float a = u < 0.5f ? 2.0f * u : 2.0f - 2.0f * u;
                    y = 90.0f * deg2rad * 0.5f * (1.0f - cosf((float)M_PI * a));
                }
                else {
                    // Round a box: 60 deg sideways, 20 deg down (up from level), back, and up
                    // again, which a turn carried by the aim's own step does not close
                    float q = fminf(u * 4.0f, 3.9999f);
                    int side = (int)q;
                    float k = 0.5f * (1.0f - cosf((float)M_PI * (q - (float)side)));
                    float de = (ei >= 2 ? -20.0f : 20.0f) * deg2rad;
                    y = 60.0f * deg2rad * (side == 0 ? k : side == 1 ? 1.0f : side == 2 ? 1.0f - k : 0.0f);
                    el = e + de * (side == 0 ? 0.0f : side == 1 ? k : side == 2 ? 1.0f : 1.0f - k);
                    if (f == n) {
                        y = 0.0f;
                        el = e;
                    }
                }
                XrPosef aim = grabAim;
                aim.orientation = releaseAim(y, el);
                if (hand) {
                    float placed = 1.5f;
                    screenGrabMoveStepLevel(&lvl, 0, screen, grabAim, aim, (Vec3){ 0.0f, 0.0f, 0.0f },
                                            1.0f, head, now, &pose, &placed);
                }
                else {
                    pose = screenSphereDragLevel(&lvl, screen, grabAim, aim, head, head, now);
                }
            }
        }
        float dx = pose.position.x - c.x;
        float dy = pose.position.y - c.y;
        float dz = pose.position.z - c.z;
        float off = sqrtf(dx * dx + dy * dy + dz * dz);
        worst = fmaxf(worst, off);
        CHECK(off <= 0.001f);
    }
    printf("  off-centre round trips at 0-70 deg: the centre comes back within %.3f mm\n",
           worst * 1000.0f);
}

// Second review, S1: a saved placement comes back exactly as it was last seen. Drags square the
// screen to the live head, so the restore re-aiming it at the origin swung it on every launch
// (14.8 deg at 0.6 m with the head 0.15 m right, 40.6 deg at worst). The reference it was squared
// to is saved with it, so the first Height nudge after the restart moves it no more than it
// would have before; old placements (saved by main, no reference) restore exactly as main
// restores them, re-aimed at the origin.
static void testRestoreKeepsTheSavedPoseAndFaceRef(void) {
    const float deg2rad = (float)M_PI / 180.0f;
    const float tiltMax = 0.6981f;
    Vec3 origin = { 0.0f, 0.0f, 0.0f };
    const Vec3 heads[] = { { 0.3f, 0.0f, 0.0f }, { 0.0f, -0.35f, 0.2f }, { -0.4f, 0.1f, 0.1f },
                           { 0.15f, 0.05f, 0.05f } };
    const float dists[] = { 0.6f, 1.0f, 2.0f };
    float worstBefore = 0.0f;
    for (int k = 0; k < 4; k++) {
        for (int j = 0; j < 3; j++) {
            Vec3 h = heads[k];
            float d = dists[j];
            Vec3 sp = { h.x + 0.2f * d, h.y + 0.25f * d, h.z - d };
            for (int ti = 0; ti < 2; ti++) {
                float tilt = ti ? 8.0f * deg2rad : 0.0f;
                XrPosef saved = { screenComputeFacingOrientation(sp, h, tilt, 0.0f, 0.0f),
                                  { sp.x, sp.y, sp.z } };
                // Before: re-aimed at the origin
                XrPosef old = saved;
                float oldTilt = 0.0f;
                screenRestorePoseOrientation(&old, origin, 1, 1, tiltMax, &oldTilt);
                worstBefore = fmaxf(worstBefore,
                                    quatAngleBetween(saved.orientation, old.orientation));
                // Now: exactly the saved pose, the tilt read against the saved reference
                XrPosef back = saved;
                float tiltBack = -1.0f;
                Vec3 ref = { 9.0f, 9.0f, 9.0f };
                screenRestoreSavedPose(&back, 1, 1, 1, h, tiltMax, &tiltBack, &ref);
                CHECK(memcmp(&back, &saved, sizeof(saved)) == 0);
                CHECK_NEAR(tiltBack, tilt, 1e-4f);
                CHECK_NEAR(ref.x, h.x, 0.0f);
                CHECK_NEAR(ref.y, h.y, 0.0f);
                CHECK_NEAR(ref.z, h.z, 0.0f);
                // A Height nudge after the restart turns it no more than it would have before
                XrPosef nudged = back;
                float nudgeTilt = tiltBack;
                screenCogApplyHeightY(&nudged, ref, 1, back.position.y + 0.01f, &nudgeTilt);
                XrPosef live = saved;
                float liveTilt = tilt;
                screenCogApplyHeightY(&live, h, 1, saved.position.y + 0.01f, &liveTilt);
                CHECK(quatAngleBetween(nudged.orientation, live.orientation) < 1e-4f);
                CHECK(quatAngleBetween(nudged.orientation, back.orientation) < 1.5f * deg2rad);
            }
        }
    }
    CHECK(worstBefore > 14.0f * deg2rad);
    printf("  restore: before turned the screen up to %.1f deg, now 0\n", worstBefore / deg2rad);

    // Old placements, saved by main with the explicit pitch flag and no reference: restored
    // exactly as main restores them (re-aimed at the origin, the same Tilt read), bit for bit,
    // the reference the origin. Facing the origin with a cog Tilt, and off it (rolled, turned
    // 6 deg away, as a hand-edited or older pose might be), which main squares back up
    for (int ti = -1; ti <= 1; ti++) {
        for (int off = 0; off < 2; off++) {
            Vec3 sp = { 0.4f, 0.3f, -1.8f };
            float tilt = (float)ti * 10.0f * deg2rad;
            XrQuaternionf o = screenComputeFacingOrientation(sp, origin, tilt, 0.0f, 0.0f);
            if (off) {
                o = quatNorm(quatMul(axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, 6.0f * deg2rad),
                                     quatMul(o, axisAngleQuat((Vec3){ 0.0f, 0.0f, 1.0f },
                                                              4.0f * deg2rad))));
            }
            XrPosef saved = { o, { sp.x, sp.y, sp.z } };
            XrPosef mainWay = saved;
            float mainTilt = 0.0f;
            screenRestorePoseOrientation(&mainWay, origin, 1, 1, tiltMax, &mainTilt);
            XrPosef back = saved;
            float tiltBack = 0.0f;
            Vec3 ref = { 1.0f, 1.0f, 1.0f };
            Vec3 none = { 0.0f, 0.0f, 0.0f };
            screenRestoreSavedPose(&back, 1, 1, 0, none, tiltMax, &tiltBack, &ref);
            CHECK(memcmp(&back, &mainWay, sizeof(back)) == 0);
            CHECK(tiltBack == mainTilt);
            CHECK_NEAR(ref.x * ref.x + ref.y * ref.y + ref.z * ref.z, 0.0f, 0.0f);
            // Turned away, main swings it back to the origin: so does the restore now
            if (off) CHECK(quatAngleBetween(back.orientation, saved.orientation) > 5.0f * deg2rad);
        }
    }
    // Legacy data without the explicit pitch flag is re-derived as it always was, against the
    // origin whatever reference came with it
    {
        Vec3 sp = { 0.0f, 0.5f, -2.0f };
        XrPosef saved = { { 0.0f, 0.0f, 0.0f, 1.0f }, { sp.x, sp.y, sp.z } };
        XrPosef mainWay = saved;
        float mainTilt = 0.0f;
        screenRestorePoseOrientation(&mainWay, origin, 1, 0, tiltMax, &mainTilt);
        XrPosef back = saved;
        float tiltBack = 5.0f;
        Vec3 ref = { 1.0f, 1.0f, 1.0f };
        Vec3 bogus = { 0.3f, 0.0f, 0.0f };
        screenRestoreSavedPose(&back, 1, 0, 1, bogus, tiltMax, &tiltBack, &ref);
        CHECK(memcmp(&back, &mainWay, sizeof(back)) == 0);
        CHECK_NEAR(tiltBack, mainTilt, 0.0f);
        CHECK_NEAR(ref.x, 0.0f, 0.0f);
    }
    // Face viewer off: nothing changes; a reference that is not finite reads as the origin
    {
        XrPosef saved = { quatNorm(axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, 0.4f)),
                          { 0.2f, 0.1f, -1.5f } };
        XrPosef back = saved;
        float tiltBack = 0.25f;
        Vec3 ref = { 1.0f, 1.0f, 1.0f };
        Vec3 h = { 0.1f, 0.0f, 0.0f };
        screenRestoreSavedPose(&back, 0, 1, 1, h, tiltMax, &tiltBack, &ref);
        CHECK(memcmp(&back, &saved, sizeof(saved)) == 0);
        CHECK_NEAR(tiltBack, 0.25f, 0.0f);
        CHECK_NEAR(ref.x, 0.1f, 0.0f);
        Vec3 bad = { NAN, 0.0f, 0.0f };
        screenRestoreSavedPose(&back, 1, 1, 1, bad, tiltMax, &tiltBack, &ref);
        CHECK_NEAR(ref.x, 0.0f, 0.0f);
        CHECK(isfinite(tiltBack));
        screenRestoreSavedPose(NULL, 1, 1, 1, h, tiltMax, NULL, NULL);
    }
}

// ---- Inertia of the stick adjust: ramp, glide, detents at rest, limits, frame rate ----

typedef struct {
    float vel03;           // rate 0.3 s into the push (deg/s for size, ln m/s for distance)
    float velAtRelease;    // rate on the last held frame
    float maxVelAfter;     // fastest frame after the release
    float valAtRelease;    // fov (size) or distance on the release frame
    float valMid;          // 1/6 s after the release (release frame counted)
    float valEnd;          // where it came to rest
    float widthEnd;        // flat width at rest
    float glideS;          // release frame to the frame that saved, inclusive
    int saves;
    int monotonic;         // never turned back after the release
    int pastEnd;           // went beyond where it came to rest
    int detentTicks;       // after the release
    int limitTicks;        // after the release
    int hiddenBarThrough;  // the bar stayed hidden until the save frame
} GlideRun;

// Holds the trigger on the picture and the stick at (sx, sy) for holdS at hz, then lets go of
// both on the same frame and runs to rest
static GlideRun runGlide(int hz, float fov0, float dist0, float sx, float sy, float holdS) {
    GlideRun r;
    memset(&r, 0, sizeof(r));
    int isDist = sy != 0.0f;
    float dt = 1.0f / (float)hz;
    int64_t stepNs = (int64_t)(1e9 / hz);
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), dt);
    f.curFovDeg = fov0;
    f.curDistM = dist0;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    int holdFrames = (int)lroundf(holdS * (float)hz);
    int at03 = (int)lroundf(0.3f * (float)hz);
    float prev = isDist ? logf(dist0) : fov0;
    for (int i = 1; i <= holdFrames; i++) {
        f.nowNs += stepNs;
        f.rStickX = sx;
        f.rStickY = sy;
        screenInputStep(&st, &f, &res);
        float v = isDist ? logf(res.distM) : res.fovDeg;
        float rate = (v - prev) / dt;
        if (i == at03) {
            r.vel03 = rate;
        }
        r.velAtRelease = rate;
        prev = v;
    }
    int dir = (sx + sy) > 0.0f ? 1 : -1;
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    int frames = 0;
    int midFrame = hz / 6;
    float vals[2048];
    r.monotonic = 1;
    r.hiddenBarThrough = 1;
    do {
        f.nowNs += stepNs;
        screenInputStep(&st, &f, &res);
        float v = isDist ? logf(res.distM) : res.fovDeg;
        float rate = (v - prev) / dt;
        if ((float)dir * (v - prev) < -1e-5f) {
            r.monotonic = 0;
        }
        r.maxVelAfter = fmaxf(r.maxVelAfter, fabsf(rate));
        prev = v;
        if (frames < 2048) {
            vals[frames] = isDist ? res.distM : res.fovDeg;
        }
        frames++;
        if (frames == 1) {
            r.valAtRelease = isDist ? res.distM : res.fovDeg;
        }
        if (frames == midFrame) {
            r.valMid = isDist ? res.distM : res.fovDeg;
        }
        r.saves += res.adjustSaved;
        r.detentTicks += res.hapticEvent == SCREEN_HAPTIC_DETENT;
        r.limitTicks += res.hapticEvent == SCREEN_HAPTIC_LIMIT;
        if (!res.hideControlBar && !res.adjustSaved) {
            r.hiddenBarThrough = 0;
        }
    } while (res.adjustGliding && frames < 2000);
    r.glideS = (float)frames * dt;
    r.valEnd = isDist ? res.distM : res.fovDeg;
    r.widthEnd = screenFlatWidth(res.fovDeg, res.distM);
    for (int i = 0; i < frames && i < 2048; i++) {
        if ((float)dir * (vals[i] - r.valEnd) > 1e-5f) {
            r.pastEnd = 1;
        }
    }
    return r;
}

static void testStickRampGlideAndFrameRateIndependence(void) {
    const int rates[3] = { 72, 90, 120 };
    GlideRun size[3];
    GlideRun dist[3];
    for (int k = 0; k < 3; k++) {
        // Size: 40 deg, full right for 0.5 s -> 49.6 deg at release, glides on 2.78 deg to 52.4
        // (no detent within reach ahead)
        size[k] = runGlide(rates[k], 40.0f, 3.0f, 1.0f, 0.0f, 0.5f);
        GlideRun* s = &size[k];
        // Ramp: 95% of the 24 deg/s by 0.3 s (the frame's mean rate lags the end-of-frame one)
        CHECK(s->vel03 > 0.93f * SCREEN_FOV_SPEED_DEG_S && s->vel03 < SCREEN_FOV_SPEED_DEG_S);
        CHECK(s->velAtRelease > 0.98f * SCREEN_FOV_SPEED_DEG_S);
        // Glide: no faster than at the release, never back, never past where it stops
        CHECK(s->maxVelAfter <= s->velAtRelease * 1.001f);
        CHECK(s->monotonic);
        CHECK(!s->pastEnd);
        CHECK(s->saves == 1);
        CHECK(s->detentTicks == 0);
        CHECK(s->hiddenBarThrough);
        // ~0.35 s, a third of release speed x 0.35 s
        CHECK(s->glideS >= SCREEN_ADJUST_GLIDE_S - 1e-4f);
        CHECK(s->glideS < SCREEN_ADJUST_GLIDE_S + 1.0f / (float)rates[k] + 1e-4f);
        float startFov = 40.0f + rampTravel(SCREEN_FOV_SPEED_DEG_S, 0.5f);
        float vRel = SCREEN_FOV_SPEED_DEG_S * (1.0f - expf(-0.5f / SCREEN_ADJUST_RAMP_TAU_S));
        CHECK_NEAR(s->valEnd, startFov + vRel * SCREEN_ADJUST_GLIDE_S / 3.0f, 1e-3f);
        CHECK(s->valEnd > 52.0f && s->valEnd < 52.6f);

        // Distance: 3 m, full forward for 0.5 s -> 3.75 m, glides on to ~4.0 m
        dist[k] = runGlide(rates[k], 50.0f, 3.0f, 0.0f, 1.0f, 0.5f);
        GlideRun* d = &dist[k];
        float lnRate = logf(SCREEN_DIST_LOG_RATE);
        CHECK(d->vel03 > 0.93f * lnRate && d->vel03 < lnRate);
        CHECK(d->maxVelAfter <= d->velAtRelease * 1.001f);
        CHECK(d->monotonic);
        CHECK(!d->pastEnd);
        CHECK(d->saves == 1);
        CHECK(d->hiddenBarThrough);
        CHECK(d->glideS < SCREEN_ADJUST_GLIDE_S + 1.0f / (float)rates[k] + 1e-4f);
        float vlRel = lnRate * (1.0f - expf(-0.5f / SCREEN_ADJUST_RAMP_TAU_S));
        CHECK_NEAR(d->valEnd, 3.0f * expf(rampTravel(lnRate, 0.5f) + vlRel * SCREEN_ADJUST_GLIDE_S / 3.0f),
                   1e-3f);
        CHECK_NEAR(d->widthEnd, screenFlatWidth(50.0f, 3.0f), 1e-3f); // constant physical width
    }
    // The same push lands in the same place at 72, 90 and 120 Hz, and is in the same place
    // 1/6 s into the glide
    for (int k = 1; k < 3; k++) {
        CHECK_NEAR(size[k].valEnd, size[0].valEnd, 1e-3f);
        CHECK_NEAR(size[k].valMid, size[0].valMid, 2e-3f);
        CHECK_NEAR(dist[k].valEnd, dist[0].valEnd, 1e-4f);
        CHECK_NEAR(dist[k].valMid, dist[0].valMid, 2e-4f);
    }
    // The glide eases out: 1/6 s in (~48% of its time) it has covered most of the way
    float sizeGlide = size[0].valEnd - (40.0f + rampTravel(SCREEN_FOV_SPEED_DEG_S, 0.5f));
    float sizeMidDone = size[0].valMid - (40.0f + rampTravel(SCREEN_FOV_SPEED_DEG_S, 0.5f));
    CHECK(sizeMidDone > 0.8f * sizeGlide && sizeMidDone < 0.9f * sizeGlide); // 1-(1-0.476)^3 = 0.856
    printf("  stick inertia: 95%% rate by 0.3 s (%.1f deg/s of 24 at 72 Hz), glide %.3f / %.3f / %.3f s"
           " at 72 / 90 / 120 Hz, ends %.4f / %.4f / %.4f deg\n",
           size[0].vel03, size[0].glideS, size[1].glideS, size[2].glideS,
           size[0].valEnd, size[1].valEnd, size[2].valEnd);
}

static void testGlideLandsOnDetentsAheadAndStopsAtLimits(void) {
    const int rates[3] = { 72, 90, 120 };
    for (int k = 0; k < 3; k++) {
        // Size: 49 deg, full right 0.5 s -> 58.6 deg, natural end 61.4 deg: re-timed to land
        // on 62 exactly, without passing it, one tick on landing
        GlideRun s = runGlide(rates[k], 49.0f, 3.0f, 1.0f, 0.0f, 0.5f);
        CHECK_NEAR(s.valEnd, 62.0f, 1e-5f);
        CHECK(s.monotonic);
        CHECK(!s.pastEnd);
        CHECK(s.detentTicks == 1);
        CHECK(s.saves == 1);
        CHECK(s.maxVelAfter <= s.velAtRelease * 1.001f);

        // Distance: 3.7 m, full forward 0.5 s -> 4.63 m, natural end 4.93 m (1.5% short of 5 m):
        // lands on 5 m exactly, at the same physical width
        GlideRun d = runGlide(rates[k], 50.0f, 3.7f, 0.0f, 1.0f, 0.5f);
        CHECK_NEAR(d.valEnd, 5.0f, 1e-5f);
        CHECK(d.monotonic);
        CHECK(!d.pastEnd);
        CHECK(d.detentTicks == 1);
        CHECK_NEAR(d.widthEnd, screenFlatWidth(50.0f, 3.7f), 1e-3f);

        // Past a detent on the way out: no coming back for it (natural end 52.4, 50 is behind)
        GlideRun past = runGlide(rates[k], 40.0f, 3.0f, 1.0f, 0.0f, 0.5f);
        CHECK(past.valEnd > 52.0f);
        CHECK(past.detentTicks == 0);

        // Size limit mid-glide: 83 deg, full right 0.3 s -> 87.9 deg, would glide to 90.6:
        // stops at 90 exactly, never beyond
        GlideRun lim = runGlide(rates[k], 83.0f, 3.0f, 1.0f, 0.0f, 0.3f);
        CHECK_NEAR(lim.valEnd, SCREEN_FOV_MAX_DEG, 1e-5f);
        CHECK(!lim.pastEnd);
        CHECK(lim.monotonic);
        CHECK(lim.saves == 1);

        // Far limit mid-glide: the 巨幕's 80 deg at 35 m, forward 0.3 s -> 39.2 m, would glide
        // to 41.7 m: stops at 40 m exactly, the physical width kept
        GlideRun far = runGlide(rates[k], 80.0f, 35.0f, 0.0f, 1.0f, 0.3f);
        CHECK_NEAR(far.valEnd, SCREEN_DIST_MAX_M, 1e-4f);
        CHECK(!far.pastEnd);
        CHECK(far.saves == 1);
        CHECK_NEAR(far.widthEnd, screenFlatWidth(80.0f, 35.0f), 1e-2f);

        // Near limit mid-glide: a 30 deg screen pulled in from 0.86 m for 1 s (0.52 m, would
        // glide to 0.49 m) stops at the 0.5 m floor
        GlideRun nearRun = runGlide(rates[k], 30.0f, 0.86f, 0.0f, -1.0f, 1.0f);
        CHECK_NEAR(nearRun.valEnd, SCREEN_DIST_MIN_M, 1e-5f);
        CHECK(!nearRun.pastEnd);
    }

    // Held into the far limit: stops at 40 m exactly with one limit tick, and stays there
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 1.0f / 90.0f);
    f.curFovDeg = 80.0f;
    f.curDistM = 38.0f;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    int limitTicks = 0;
    for (int i = 0; i < 90; i++) {
        f.nowNs += MS(11);
        f.rStickY = 1.0f;
        screenInputStep(&st, &f, &res);
        limitTicks += res.hapticEvent == SCREEN_HAPTIC_LIMIT;
        CHECK(res.distM <= SCREEN_DIST_MAX_M);
    }
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-5f);
    CHECK(limitTicks == 1);
    CHECK((screenComputeStickBadgeLimits(res.fovDeg, res.distM, 0, 0) & STICK_BADGE_LIMIT_FAR) != 0);
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-5f);
}

static void testGlideUndoCommitAndHandOff(void) {
    ScreenInputState st;
    ScreenInputResult res;

    // B while it glides undoes the whole adjust: back to where it started, never saved
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 1.0f / 72.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 22; i++) {
        f.nowNs += MS(14);
        f.rStickX = 1.0f;
        f.rStickY = 0.7f;
        screenInputStep(&st, &f, &res);
    }
    CHECK(screenInputAdjustHoldsScreen(&st) == 1);
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    int saves = 0;
    for (int i = 0; i < 6; i++) {
        f.nowNs += MS(14);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
    }
    CHECK(res.adjustActive == 0);
    CHECK(res.adjustGliding == 1);
    CHECK(screenInputAdjustHoldsScreen(&st) == 1);
    f.nowNs += MS(14);
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    saves += res.adjustSaved;
    CHECK(res.bAction == SCREEN_B_UNDO_ADJUST);
    CHECK(res.adjustUndone == 1);
    CHECK(res.adjustGliding == 0);
    CHECK_NEAR(res.fovDeg, 50.0f, 1e-5f);
    CHECK_NEAR(res.distM, 3.0f, 1e-5f);
    CHECK(screenInputAdjustHoldsScreen(&st) == 0);
    f.btnB = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(14);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
        CHECK_NEAR(res.fovDeg, 50.0f, 1e-5f);
    }
    CHECK(saves == 0);

    // A new trigger press while it glides lands it where it is and saves there
    screenInputInit(&st);
    f = baseFrame(MS(5000), 1.0f / 90.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 30; i++) {
        f.nowNs += MS(11);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    for (int i = 0; i < 8; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        CHECK(res.adjustSaved == 0);
    }
    float fovMidGlide = res.fovDeg;
    f.nowNs += MS(11);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
    CHECK_NEAR(res.fovDeg, fovMidGlide, 1e-5f);
    // ... and the press goes on as a fresh hold on the picture (from the saved size, which is
    // what the screen now reports)
    f.curFovDeg = res.fovDeg;
    f.nowNs += MS(11);
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.fovDeg > fovMidGlide);

    // A grab taking the screen mid-glide saves it where the glide had it
    screenInputInit(&st);
    f = baseFrame(MS(8000), 1.0f / 90.0f);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 30; i++) {
        f.nowNs += MS(11);
        f.rStickY = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    f.gripDown = 0;
    f.rStickY = 0.0f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustGliding == 1);
    float distMidGlide = res.distM;
    f.nowNs += MS(11);
    f.externalGrabActive = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustUndone == 0);
    CHECK(res.adjustGliding == 0);
    CHECK_NEAR(res.distM, distMidGlide, 1e-5f);

    // Something else setting the screen (palette, recentre) stops a glide without a save
    screenInputInit(&st);
    f = baseFrame(MS(9000), 1.0f / 90.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 20; i++) {
        f.nowNs += MS(11);
        f.rStickX = -1.0f;
        screenInputStep(&st, &f, &res);
    }
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(screenInputStopGlide(&st) == 1);
    CHECK(screenInputStopGlide(&st) == 0);
    CHECK(screenInputAdjustHoldsScreen(&st) == 0);
    f.curFovDeg = 62.0f; // what the palette set
    saves = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
    }
    CHECK(saves == 0);
    CHECK_NEAR(res.fovDeg, 62.0f, 1e-5f); // follows the frame's own size again
    CHECK(screenInputAdjustHoldsScreen(NULL) == 0);
    CHECK(screenInputStopGlide(NULL) == 0);

    // The stick centred while the trigger is still held glides to a stop too (no save until
    // the trigger is let go, and nothing more to glide then)
    screenInputInit(&st);
    f = baseFrame(MS(11000), 1.0f / 120.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(8);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    float fovStickLet = res.fovDeg;
    f.rStickX = 0.0f;
    for (int i = 0; i < 60; i++) {
        f.nowNs += MS(8);
        screenInputStep(&st, &f, &res);
        CHECK(res.adjustSaved == 0);
    }
    CHECK(res.adjustActive == 1);
    CHECK(res.fovDeg > fovStickLet + 2.0f); // carried on ~2.8 deg after the stick came back
    float fovHeldRest = res.fovDeg;
    f.triggerDown = 0;
    f.nowNs += MS(8);
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.fovDeg, fovHeldRest, 1e-5f); // 50 + ~8.7 = 58.7: no detent in reach

    // Hand-tracking pinch keeps its own release: saved on the release frame, no glide
    screenInputInit(&st);
    f = baseFrame(MS(13000), 1.0f / 72.0f);
    f.isHandTracking = 1;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 40 && !res.adjustActive; i++) {
        f.nowNs += MS(14);
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    f.nowNs += MS(14);
    f.triggerDown = 0;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
}

static void testGiantPlacementPose(void) {
    // Head off the origin; screen 3 m ahead of it, square to it
    Vec3 head = { 0.2f, 0.1f, -0.3f };
    XrPosef cur;
    memset(&cur, 0, sizeof(cur));
    cur.orientation.w = 1.0f;
    cur.position.x = head.x;
    cur.position.y = head.y;
    cur.position.z = head.z - 3.0f;
    XrPosef g = screenGiantPose(cur, head, head, SCREEN_GIANT_DIST_M, SCREEN_GIANT_ELEV_DEG, 1);
    Vec3 gp = { g.position.x, g.position.y, g.position.z };
    Vec3 rel = vecSub(gp, head);
    CHECK_NEAR(sqrtf(vecDot(rel, rel)), 30.0f, 1e-3f);
    CHECK_NEAR(asinf(rel.y / 30.0f) * 180.0f / (float)M_PI, SCREEN_GIANT_ELEV_DEG, 1e-3f);
    CHECK_NEAR(rel.x, 0.0f, 1e-4f); // same bearing
    CHECK(rel.z < -29.0f);
    // Faces the head: its back (+Z) points straight at it, so tilted back by the elevation
    Vec3 back = { 0.0f, 0.0f, 1.0f };
    Vec3 n = quatRotate(g.orientation, back);
    Vec3 toHead = vecNorm(vecSub(head, gp));
    CHECK(vecDot(n, toHead) > 0.99999f);
    CHECK_NEAR(screenPosePitch(g.orientation) * 180.0f / (float)M_PI, -SCREEN_GIANT_ELEV_DEG, 1e-2f);
    CHECK_NEAR(screenPoseRoll(g.orientation), 0.0f, 1e-4f);
    // Its centre sits 3.4 m above the eye; 80 deg wide flat it is 50.3 m across
    CHECK(rel.y > 3.3f && rel.y < 3.45f);
    CHECK_NEAR(screenFlatWidth(SCREEN_GIANT_FOV_DEG, SCREEN_GIANT_DIST_M), 50.35f, 0.05f);
    float w = 0.0f, r = 0.0f;
    screenPlacementForLocal(SCREEN_GIANT_FOV_DEG, SCREEN_GIANT_DIST_M, 0.0f, 1, &w, &r);
    CHECK_NEAR(w, screenFlatWidth(80.0f, 30.0f), 1e-2f); // inside SCREEN_LOCAL_MAX_WIDTH
    screenPlacementForLocal(SCREEN_GIANT_FOV_DEG, SCREEN_GIANT_DIST_M, 0.25f, 1, &w, &r);
    CHECK_NEAR(r, 120.0f, 1e-2f); // 25% curve: a 120 m radius, PICO's own runs ~130 m
    CHECK(w > 46.5f && w < 47.2f); // the arc: its edges come nearer than a flat screen's

    // A screen off to the side keeps its bearing; a cog Tilt offset and roll are kept
    XrPosef side = cur;
    float yaw = 40.0f * (float)M_PI / 180.0f;
    side.position.x = head.x - sinf(yaw) * 4.0f;
    side.position.z = head.z - cosf(yaw) * 4.0f;
    side.orientation = screenComputeFacingOrientation((Vec3){ side.position.x, side.position.y, side.position.z }, head, 0.05f, 0.03f, 0.0f);
    XrPosef gs = screenGiantPose(side, head, head, 30.0f, SCREEN_GIANT_ELEV_DEG, 1);
    Vec3 rs = vecSub((Vec3){ gs.position.x, gs.position.y, gs.position.z }, head);
    CHECK_NEAR(atan2f(-rs.x, -rs.z), yaw, 1e-4f);
    CHECK_NEAR(screenPoseYaw(gs.orientation), yaw, 1e-3f);
    CHECK_NEAR(screenPoseRoll(gs.orientation), 0.03f, 1e-3f);
    CHECK_NEAR(screenPosePitch(gs.orientation),
               0.05f - SCREEN_GIANT_ELEV_DEG * (float)M_PI / 180.0f, 1e-3f);

    // Face viewer off: turned to the head but upright as it was
    XrPosef gu = screenGiantPose(cur, head, head, 30.0f, SCREEN_GIANT_ELEV_DEG, 0);
    CHECK_NEAR(screenPosePitch(gu.orientation), 0.0f, 1e-4f);
    CHECK_NEAR(screenPoseYaw(gu.orientation), 0.0f, 1e-4f);

    // Straight overhead: goes out the way it faces
    XrPosef up = cur;
    up.position.x = head.x;
    up.position.y = head.y + 2.0f;
    up.position.z = head.z;
    XrPosef gup = screenGiantPose(up, head, head, 30.0f, SCREEN_GIANT_ELEV_DEG, 1);
    CHECK(gup.position.z < head.z - 29.0f);
    CHECK(isfinite(gup.orientation.w));

    // Asked past the cap it stays on the 40 m range
    XrPosef gfar = screenGiantPose(cur, head, head, 90.0f, 0.0f, 1);
    Vec3 rf = vecSub((Vec3){ gfar.position.x, gfar.position.y, gfar.position.z }, head);
    CHECK_NEAR(sqrtf(vecDot(rf, rf)), SCREEN_DIST_MAX_M, 1e-3f);
}

// A trigger adjust from f: the stick held at (sx, sy) for n frames of stepMs, then the trigger
// and the stick let go together. It is gliding on return.
static void startGlide(ScreenInputState* st, ScreenInputFrame* f, ScreenInputResult* res,
                       float sx, float sy, int n, int stepMs) {
    f->triggerDown = 1;
    screenInputStep(st, f, res);
    for (int i = 0; i < n; i++) {
        f->nowNs += MS(stepMs);
        f->rStickX = sx;
        f->rStickY = sy;
        screenInputStep(st, f, res);
    }
    f->triggerDown = 0;
    f->rStickX = 0.0f;
    f->rStickY = 0.0f;
    f->nowNs += MS(stepMs);
    screenInputStep(st, f, res);
}

static void testGlideLandsBeforeAPaletteEditADragOrANewAdjust(void) {
    ScreenInputState st;
    ScreenInputResult res;
    ScreenInputFrame f;
    int saves;

    // A palette press (a poke here: the screen sees no trigger) asks the glide to land: the next
    // step saves it where the last frame had it, before the press is heard
    screenInputInit(&st);
    f = baseFrame(MS(20000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 1.0f, 0.0f, 30, 11);
    CHECK(res.adjustGliding == 1);
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustGliding == 1);
    CHECK(res.adjustSaved == 0);
    float fovAtPress = res.fovDeg;
    float distAtPress = res.distM;
    CHECK(fovAtPress > 52.0f); // the adjust's size, not the 50 it started from
    CHECK(screenInputRequestGlideCommit(&st) == 1);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
    CHECK(res.adjustActive == 0);
    CHECK(res.adjustUndone == 0);
    CHECK_NEAR(res.fovDeg, fovAtPress, 1e-5f);
    CHECK_NEAR(res.distM, distAtPress, 1e-5f);
    CHECK(screenInputAdjustHoldsScreen(&st) == 0);
    // From then on the frame's own numbers (where the glue put it), and no second save
    f.curFovDeg = res.fovDeg;
    f.curDistM = res.distM;
    saves = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
    }
    CHECK(saves == 0);
    CHECK_NEAR(res.fovDeg, fovAtPress, 1e-5f);
    // Nothing gliding: nothing to land
    CHECK(screenInputRequestGlideCommit(&st) == 0);
    CHECK(screenInputRequestGlideCommit(NULL) == 0);
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 0);

    // The palette's numbers overtaking the request (StopGlide) drop it with the glide
    screenInputInit(&st);
    f = baseFrame(MS(22000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 1.0f, 0.0f, 30, 11);
    CHECK(screenInputRequestGlideCommit(&st) == 1);
    CHECK(screenInputStopGlide(&st) == 1);
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 0);
    CHECK(res.adjustSavedInPlace == 0);

    // A palette row the stick steps while it glides lands it first, on the same frame
    screenInputInit(&st);
    f = baseFrame(MS(24000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 1.0f, 0.0f, 30, 11);
    CHECK(res.adjustGliding == 1);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.nowNs += MS(11);
    f.rStickX = 1.0f;
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowStep == 1);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
    CHECK(res.fovDeg > 52.0f);
    float fovStepped = res.fovDeg;
    f.curFovDeg = res.fovDeg;
    f.rStickX = 0.0f;
    saves = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
    }
    CHECK(saves == 0);
    CHECK_NEAR(res.fovDeg, fovStepped, 1e-5f);
    // ... and so does the stick click resetting a row
    screenInputInit(&st);
    f = baseFrame(MS(26000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 0.0f, 1.0f, 30, 11);
    CHECK(res.adjustGliding == 1);
    f.paletteOpen = 1;
    f.target = SCREEN_TARGET_PALETTE_ROW;
    f.rStickClick = 1;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.paletteRowReset == 1);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
    CHECK(res.distM > 3.2f);

    // The grip held on the picture through a trigger adjust takes it as a drag again when the
    // trigger is let go: the glide lands first, saved, and the drag holds that distance
    screenInputInit(&st);
    f = baseFrame(MS(28000), 1.0f / 90.0f);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.sphereDragActive == 1);
    f.nowNs += MS(11);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 30; i++) {
        f.nowNs += MS(11);
        f.rStickY = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    CHECK(st.adjustByGrip == 0);
    CHECK(res.sphereDragActive == 0);
    float distHeld = res.distM;
    CHECK(distHeld > 3.2f);
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
    CHECK(res.sphereDragActive == 1);
    float distSaved = res.distM;
    CHECK(distSaved >= distHeld - 1e-4f);
    f.curDistM = distSaved;
    saves = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved;
        CHECK(res.sphereDragActive == 1);
        CHECK(res.adjustGliding == 0);
    }
    CHECK(saves == 0);
    CHECK_NEAR(res.distM, distSaved, 1e-5f);

    // The trigger let go with the stick still pushed and the grip still held: the trigger
    // adjust's glide lands and is saved first, and the grip's adjust starts on the next frame
    // from there, so B then undoes the grip's adjust alone
    screenInputInit(&st);
    f = baseFrame(MS(32000), 1.0f / 90.0f);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    f.nowNs += MS(11);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 30; i++) {
        f.nowNs += MS(11);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    CHECK(st.adjustByGrip == 0);
    float fovTrigHeld = res.fovDeg;
    f.triggerDown = 0;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustStarted == 0);
    CHECK(res.adjustActive == 0);
    CHECK(res.adjustGliding == 0);
    CHECK(res.sphereDragActive == 0); // not a drag on the frame between
    CHECK(res.seekDeltaSec == 0);
    float fovLanded = res.fovDeg;
    CHECK(fovLanded >= fovTrigHeld - 1e-4f);
    f.curFovDeg = res.fovDeg; // what the glue put the screen at
    f.curDistM = res.distM;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustStarted == 1);
    CHECK(res.adjustActive == 1);
    CHECK(res.adjustSaved == 0);
    CHECK(st.adjustByGrip == 1);
    CHECK_NEAR(st.preAdjustFovDeg, fovLanded, 1e-5f);
    for (int i = 0; i < 10; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.fovDeg > fovLanded + 0.5f);
    f.nowNs += MS(11);
    f.btnB = 1;
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustUndone == 1);
    CHECK_NEAR(res.fovDeg, fovLanded, 1e-5f);

    // The same with the grip's own adjust glided off and the trigger held, stick pushed again
    screenInputInit(&st);
    f = baseFrame(MS(36000), 1.0f / 90.0f);
    f.gripDown = 1;
    screenInputStep(&st, &f, &res);
    for (int i = 0; i < 30; i++) {
        f.nowNs += MS(11);
        f.rStickX = 1.0f;
        screenInputStep(&st, &f, &res);
    }
    CHECK(res.adjustActive == 1);
    CHECK(st.adjustByGrip == 1);
    f.gripDown = 0;
    f.rStickX = 0.0f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustGliding == 1);
    f.nowNs += MS(11);
    f.triggerDown = 1; // the press itself lands it
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSaved == 1);
    CHECK(res.adjustGliding == 0);
}

static void testLandGlideAndRecentreSaveInPlace(void) {
    ScreenInputState st;
    ScreenInputResult res;
    ScreenInputFrame f;

    // Focus going: the glide lands where it is and the caller saves those numbers
    screenInputInit(&st);
    f = baseFrame(MS(40000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 0.0f, 1.0f, 30, 11);
    CHECK(res.adjustGliding == 1);
    float fl = -1.0f, dl = -1.0f;
    CHECK(screenInputLandGlide(&st, &fl, &dl) == 1);
    CHECK_NEAR(fl, res.fovDeg, 1e-5f);
    CHECK_NEAR(dl, res.distM, 1e-5f);
    CHECK(dl > 3.2f);
    CHECK(screenInputAdjustHoldsScreen(&st) == 0);
    fl = -1.0f;
    dl = -1.0f;
    CHECK(screenInputLandGlide(&st, &fl, &dl) == 0);
    CHECK(fl == -1.0f && dl == -1.0f);
    CHECK(screenInputLandGlide(NULL, &fl, &dl) == 0);
    f.curFovDeg = res.fovDeg;
    f.curDistM = res.distM;
    int saves = 0;
    for (int i = 0; i < 40; i++) {
        f.nowNs += MS(11);
        screenInputStep(&st, &f, &res);
        saves += res.adjustSaved + res.adjustSavedInPlace;
    }
    CHECK(saves == 0);
    // Out on the range's far end mid glide: the numbers handed back are the range's
    st.adjustGliding = 1;
    st.adjustDistM = 99.0f;
    CHECK(screenInputLandGlide(&st, &fl, &dl) == 1);
    CHECK_NEAR(dl, SCREEN_DIST_MAX_M, 1e-5f);
    CHECK(screenInputLandGlide(&st, NULL, NULL) == 0);

    // A recentre stopping it: the next step saves the screen as it then reads (turned round,
    // not placed again from the adjust's old bearing)
    screenInputInit(&st);
    f = baseFrame(MS(44000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 1.0f, 0.0f, 30, 11);
    CHECK(res.adjustGliding == 1);
    CHECK(screenInputStopGlideSaveNext(&st) == 1);
    CHECK(screenInputAdjustHoldsScreen(&st) == 0);
    f.curFovDeg = 57.5f;
    f.curDistM = 3.4f;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSavedInPlace == 1);
    CHECK(res.adjustSaved == 0);
    CHECK(res.adjustGliding == 0);
    CHECK_NEAR(res.fovDeg, 57.5f, 1e-4f);
    CHECK_NEAR(res.distM, 3.4f, 1e-4f);
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSavedInPlace == 0);
    // Nothing gliding: nothing to save
    CHECK(screenInputStopGlideSaveNext(&st) == 0);
    CHECK(screenInputStopGlideSaveNext(NULL) == 0);
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSavedInPlace == 0);
    // A grab taking the screen on that next frame does not lose the save
    screenInputInit(&st);
    f = baseFrame(MS(48000), 1.0f / 90.0f);
    startGlide(&st, &f, &res, 1.0f, 0.0f, 30, 11);
    CHECK(screenInputStopGlideSaveNext(&st) == 1);
    f.externalGrabActive = 1;
    f.nowNs += MS(11);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSavedInPlace == 1);
    CHECK(res.adjustSaved == 0);
}

static void testGiantToggleSnapshotAndLocalCmdOrder(void) {
    Vec3 head = { 0.2f, 0.1f, -0.3f };
    XrPosef cur;
    memset(&cur, 0, sizeof(cur));
    cur.orientation.w = 1.0f;
    cur.position.x = head.x;
    cur.position.y = head.y;
    cur.position.z = head.z - 3.0f;
    const Vec3 faceRef0 = { 0.0f, 0.0f, 0.0f };
    ScreenGiantSnap snap;
    memset(&snap, 0, sizeof(snap));
    Vec3 faceRef = faceRef0;

    // On: the far giant pose, what it replaced kept, the face reference turned to the head
    XrPosef on = screenGiantToggle(&snap, 1, cur, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    XrPosef want = screenGiantPose(cur, head, faceRef0, SCREEN_GIANT_DIST_M, SCREEN_GIANT_ELEV_DEG, 1);
    CHECK(memcmp(&on, &want, sizeof(on)) == 0);
    CHECK(snap.valid == 1);
    CHECK(memcmp(&snap.pose, &cur, sizeof(cur)) == 0);
    CHECK(memcmp(&snap.appliedPose, &on, sizeof(on)) == 0);
    CHECK(snap.faceRef.x == faceRef0.x && snap.faceRef.y == faceRef0.y && snap.faceRef.z == faceRef0.z);
    CHECK(faceRef.x == head.x && faceRef.y == head.y && faceRef.z == head.z);
    // Off while it still sits there: exactly what it replaced, face reference and all
    XrPosef off = screenGiantToggle(&snap, 0, on, &faceRef, head, 3.0f, 1);
    CHECK(memcmp(&off, &cur, sizeof(off)) == 0);
    CHECK(faceRef.x == faceRef0.x && faceRef.y == faceRef0.y && faceRef.z == faceRef0.z);
    CHECK(snap.valid == 0);

    // On again while still on it keeps the first snapshot, and off goes back to that
    faceRef = faceRef0;
    XrPosef on1 = screenGiantToggle(&snap, 1, cur, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    XrPosef on2 = screenGiantToggle(&snap, 1, on1, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    CHECK(screenPoseNear(on1, on2) == 1);
    CHECK(memcmp(&snap.pose, &cur, sizeof(cur)) == 0);
    off = screenGiantToggle(&snap, 0, on2, &faceRef, head, 3.0f, 1);
    CHECK(memcmp(&off, &cur, sizeof(off)) == 0);
    CHECK(faceRef.x == faceRef0.x && faceRef.y == faceRef0.y && faceRef.z == faceRef0.z);

    // Moved since: off puts it level with the eye at the distance asked, on the bearing it is
    // on now, and the snapshot is spent
    faceRef = faceRef0;
    on1 = screenGiantToggle(&snap, 1, cur, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    XrPosef moved = on1;
    moved.position.x += 4.0f;
    off = screenGiantToggle(&snap, 0, moved, &faceRef, head, 3.0f, 1);
    CHECK(snap.valid == 0);
    Vec3 rel = vecSub((Vec3){ off.position.x, off.position.y, off.position.z }, head);
    CHECK_NEAR(sqrtf(vecDot(rel, rel)), 3.0f, 1e-3f);
    CHECK_NEAR(rel.y, 0.0f, 1e-3f);
    CHECK(rel.x > 0.2f); // its new bearing, not the old pose's straight ahead
    CHECK(screenPoseNear(off, cur) == 0);
    CHECK(faceRef.x == head.x && faceRef.y == head.y && faceRef.z == head.z);
    // ... and an on after a move takes a new snapshot
    faceRef = faceRef0;
    on1 = screenGiantToggle(&snap, 1, cur, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    moved = on1;
    moved.position.x += 4.0f;
    screenGiantToggle(&snap, 1, moved, &faceRef, head, SCREEN_GIANT_DIST_M, 1);
    CHECK(memcmp(&snap.pose, &moved, sizeof(moved)) == 0);

    // Face viewer off leaves the face reference alone; past the range it stays on its far end
    memset(&snap, 0, sizeof(snap));
    faceRef = faceRef0;
    on = screenGiantToggle(&snap, 1, cur, &faceRef, head, 90.0f, 0);
    CHECK(faceRef.x == faceRef0.x && faceRef.y == faceRef0.y && faceRef.z == faceRef0.z);
    rel = vecSub((Vec3){ on.position.x, on.position.y, on.position.z }, head);
    CHECK_NEAR(sqrtf(vecDot(rel, rel)), SCREEN_DIST_MAX_M, 1e-3f);

    // Near: within a millimetre and a hair of rotation
    XrPosef p = cur;
    CHECK(screenPoseNear(p, cur) == 1);
    p.position.x += 5e-4f;
    CHECK(screenPoseNear(p, cur) == 1);
    p.position.x += 1e-3f;
    CHECK(screenPoseNear(p, cur) == 0);
    p = cur;
    p.orientation.y += 2e-4f;
    CHECK(screenPoseNear(p, cur) == 0);

    // Two screen commands in one batch run in the order sent, the counter wrapping
    CHECK(screenLocalCmdGiantFirst(5u, 4u) == 1);
    CHECK(screenLocalCmdGiantFirst(4u, 5u) == 0);
    CHECK(screenLocalCmdGiantFirst(1u, 0xFFFFFFFFu) == 1);
    CHECK(screenLocalCmdGiantFirst(0xFFFFFFFFu, 2u) == 0);
    CHECK(screenLocalCmdGiantFirst(7u, 7u) == 0);
}

// Held stick frames of 1/72 s with the trigger down; returns how many LIMIT ticks fired and
// leaves the last frame's result in res
static int holdStick(ScreenInputState* st, ScreenInputFrame* f, ScreenInputResult* res,
                     float sx, float sy, float seconds) {
    int ticks = 0;
    int frames = (int)(seconds * 72.0f + 0.5f);
    for (int i = 0; i < frames; i++) {
        f->nowNs += MS(14);
        f->dt = 1.0f / 72.0f;
        f->triggerDown = 1;
        f->rStickX = sx;
        f->rStickY = sy;
        screenInputStep(st, f, res);
        ticks += res->hapticEvent == SCREEN_HAPTIC_LIMIT;
    }
    return ticks;
}

// Review: past 12 / 110 deg the distance rewrote the width for good, so a distance round trip
// changed the size (50 deg at 3 m out to 40 m and back came back 109 deg; in to 0.5 m and back,
// 26.8 deg). The nominal width is kept through distance changes, and only the size sets it.
static void testNominalWidthRoundTrip(void) {
    const float w0 = screenFlatWidth(50.0f, 3.0f); // 2.7978 m
    float fov = 0.0f;
    float dist = 0.0f;

    // --- The helpers, with the numbers the JVM test holds too ---
    CHECK(screenApplyDistanceNominal(w0, 3.0f, 40.0f, &fov, &dist) == 1);
    CHECK_NEAR(dist, 40.0f, 1e-5f);
    CHECK_NEAR(fov, 12.0f, 1e-4f);
    CHECK(screenApplyDistanceNominal(w0, 40.0f, 3.0f, &fov, &dist) == 0);
    CHECK_NEAR(dist, 3.0f, 1e-5f);
    CHECK_NEAR(fov, 50.0f, 1e-3f);
    CHECK(screenApplyDistanceNominal(w0, 3.0f, 0.5f, &fov, &dist) == 1);
    CHECK_NEAR(fov, 110.0f, 1e-4f);
    CHECK(screenApplyDistanceNominal(w0, 0.5f, 3.0f, &fov, &dist) == 0);
    CHECK_NEAR(fov, 50.0f, 1e-3f);
    CHECK_NEAR(screenFovForNominalWidth(w0, 7.0f), 22.6029f, 2e-3f);
    CHECK_NEAR(screenFovForNominalWidth(w0, 13.3f), 12.0088f, 2e-3f);
    CHECK_NEAR(screenFovForNominalWidth(w0, 20.0f), 12.0f, 1e-4f);
    CHECK_NEAR(screenFovForNominalWidth(w0, 1.5f), 86.0061f, 2e-3f);
    CHECK_NEAR(screenFovForNominalWidth(w0, 0.98f), 109.9745f, 2e-3f);
    CHECK_NEAR(screenFovForNominalWidth(screenFlatWidth(80.0f, 30.0f), 3.0f), 110.0f, 1e-4f);
    // Small steps out to the end and back, as a held stick takes it: back to 50 deg
    float d = 3.0f;
    float fv = 50.0f;
    for (int i = 0; i < 200; i++) {
        screenApplyDistanceNominal(w0, d, d * 1.03f, &fv, &d);
    }
    CHECK_NEAR(d, 40.0f, 1e-5f);
    CHECK_NEAR(fv, 12.0f, 1e-4f);
    for (int i = 0; i < 400 && d > 3.0f + 1e-4f; i++) {
        float next = d / 1.03f < 3.0f ? 3.0f : d / 1.03f;
        screenApplyDistanceNominal(w0, d, next, &fv, &d);
    }
    CHECK_NEAR(d, 3.0f, 1e-5f);
    CHECK_NEAR(fv, 50.0f, 1e-3f);
    for (int i = 0; i < 200; i++) {
        screenApplyDistanceNominal(w0, d, d / 1.03f, &fv, &d);
    }
    CHECK_NEAR(d, 0.5f, 1e-5f);
    CHECK_NEAR(fv, 110.0f, 1e-4f);
    for (int i = 0; i < 400 && d < 3.0f - 1e-4f; i++) {
        float next = d * 1.03f > 3.0f ? 3.0f : d * 1.03f;
        screenApplyDistanceNominal(w0, d, next, &fv, &d);
    }
    CHECK_NEAR(fv, 50.0f, 1e-3f);
    // A screen whose width is the one it shows: the old call is the same thing
    CHECK(screenApplyDistanceKeepingPhysicalWidth(50.0f, 3.0f, 40.0f, &fov, &dist) == 1);
    CHECK_NEAR(fov, 12.0f, 1e-4f);

    // --- What a kept width is worth (screenNominalWidthFor) ---
    CHECK_NEAR(screenNominalWidthFor(0.0f, 50.0f, 3.0f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(-1.0f, 50.0f, 3.0f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(NAN, 50.0f, 3.0f), w0, 1e-5f);
    // Pushed out past 12 deg: the narrower width it was given is kept, also with the head a
    // little off where it was (12.09 deg read at 39.7 m)
    CHECK_NEAR(screenNominalWidthFor(w0, 12.0f, 40.0f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(w0, 12.09f, 39.7f), w0, 1e-5f);
    // ...but one wider than a 12 deg screen shows cannot be (it would show more than 12 deg)
    CHECK_NEAR(screenNominalWidthFor(screenFlatWidth(20.0f, 40.0f), 12.0f, 40.0f),
               screenFlatWidth(12.0f, 40.0f), 1e-4f);
    // Pulled in past 110 deg: the wider width is kept, a narrower one cannot be
    CHECK_NEAR(screenNominalWidthFor(w0, 110.0f, 0.5f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(0.5f, 110.0f, 0.5f), screenFlatWidth(110.0f, 0.5f), 1e-4f);
    // In between, it has to be the width shown, give or take 1%: else the size was changed
    // somewhere that keeps none (2D Settings, a corner resize) and the width shown is the one
    CHECK_NEAR(screenNominalWidthFor(w0 * 1.005f, 50.0f, 3.0f), w0 * 1.005f, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(w0 * 1.2f, 50.0f, 3.0f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(w0, 30.0f, 3.0f), screenFlatWidth(30.0f, 3.0f), 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(1000.0f, 110.0f, 40.0f), SCREEN_NOMINAL_MAX_W, 1e-3f);
    CHECK_NEAR(SCREEN_NOMINAL_MAX_W, screenFlatWidth(110.0f, 40.0f), 1e-3f);
    CHECK_NEAR(SCREEN_NOMINAL_MIN_W, screenFlatWidth(12.0f, 0.5f), 1e-5f);

    // --- One gesture: out to 40 m and back in, the angle follows the width it started with ---
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 1.0f / 72.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 1.0f, 6.0f);
    CHECK_NEAR(res.distM, 40.0f, 1e-4f);
    CHECK_NEAR(res.fovDeg, 12.0f, 1e-4f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f);
    holdStick(&st, &f, &res, 0.0f, -1.0f, 3.0f);
    CHECK(res.distM > 1.0f && res.distM < 13.0f);
    CHECK_NEAR(res.fovDeg, screenFovFromFlatWidth(w0, res.distM), 1e-2f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
    // On in past 110 deg and back out to about 3 m: still the width it started with
    holdStick(&st, &f, &res, 0.0f, -1.0f, 6.0f);
    CHECK_NEAR(res.distM, 0.5f, 1e-4f);
    CHECK_NEAR(res.fovDeg, 110.0f, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f);
    holdStick(&st, &f, &res, 0.0f, 1.0f, 2.0f);
    CHECK(res.distM > 1.0f && res.distM < 13.0f);
    CHECK_NEAR(res.fovDeg, screenFovFromFlatWidth(w0, res.distM), 1e-2f);
    // Let go: the glide (and its detent) keeps it, and the save carries it
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.fovDeg, screenFovFromFlatWidth(w0, res.distM), 1e-2f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);

    // --- Two gestures: saved pushed out at 40 m (12 deg), then brought back by another ---
    screenInputInit(&st);
    f = baseFrame(MS(100000), 1.0f / 72.0f);
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    holdStick(&st, &f, &res, 0.0f, 1.0f, 6.0f);
    f.triggerDown = 0;
    f.rStickY = 0.0f;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.distM, 40.0f, 1e-4f);
    CHECK_NEAR(res.fovDeg, 12.0f, 1e-4f);
    float savedW = res.nominalWidthM;
    CHECK_NEAR(savedW, w0, 1e-4f);
    // What the caller keeps: the screen as placed (read off the head, a little off), and W
    for (int kept = 0; kept < 2; kept++) {
        ScreenInputState st2;
        screenInputInit(&st2);
        ScreenInputFrame g = baseFrame(MS(200000 + kept * 100000), 1.0f / 72.0f);
        g.curFovDeg = 12.05f;
        g.curDistM = 39.8f;
        g.curNominalWidthM = kept ? savedW : 0.0f;
        for (int i = 0; i < 5; i++) { // idle frames first: they keep it as well
            g.nowNs += MS(14);
            screenInputStep(&st2, &g, &res);
        }
        g.triggerDown = 1;
        g.nowNs += MS(14);
        screenInputStep(&st2, &g, &res);
        holdStick(&st2, &g, &res, 0.0f, -1.0f, 3.5f);
        CHECK(res.distM > 1.0f && res.distM < 13.0f);
        if (kept) {
            CHECK_NEAR(res.fovDeg, screenFovFromFlatWidth(w0, res.distM), 1e-2f);
            CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
        }
        else {
            // Without it (an old save): the width the 12 deg screen shows, so it comes in larger
            CHECK(res.fovDeg > screenFovFromFlatWidth(w0, res.distM) + 5.0f);
        }
    }
    // Right back to 3 m by the palette's way in (one call): 50 deg, as it left
    CHECK(screenApplyDistanceNominal(savedW, 40.0f, 3.0f, &fov, &dist) == 0);
    CHECK_NEAR(fov, 50.0f, 1e-3f);

    // --- A new size after the push sets the width from the angle shown; B puts the old back ---
    screenInputInit(&st);
    f = baseFrame(MS(500000), 1.0f / 72.0f);
    f.curFovDeg = 12.0f;
    f.curDistM = 40.0f;
    f.curNominalWidthM = w0;
    f.triggerDown = 1;
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
    // Smaller at 12 deg: at the limit, nothing changes (the narrower width is kept)
    holdStick(&st, &f, &res, -1.0f, 0.0f, 0.5f);
    CHECK_NEAR(res.fovDeg, 12.0f, 1e-4f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f);
    holdStick(&st, &f, &res, 1.0f, 0.0f, 1.0f);
    CHECK(res.fovDeg > 20.0f);
    CHECK_NEAR(res.distM, 40.0f, 1e-4f);
    CHECK_NEAR(res.nominalWidthM, screenFlatWidth(res.fovDeg, 40.0f), 1e-3f);
    // ...and the distance keeps that one now (once the size has stopped gliding)
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f);
    CHECK_NEAR(res.nominalWidthM, screenFlatWidth(res.fovDeg, 40.0f), 1e-3f);
    float wBig = res.nominalWidthM;
    holdStick(&st, &f, &res, 0.0f, -1.0f, 1.0f);
    CHECK(res.distM < 39.0f);
    CHECK_NEAR(res.fovDeg, screenFovForNominalWidth(wBig, res.distM), 1e-2f);
    CHECK_NEAR(res.nominalWidthM, wBig, 1e-3f);
    // B: all of it undone, the pushed-out width with it
    f.btnB = 1;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustUndone == 1);
    CHECK_NEAR(res.fovDeg, 12.0f, 1e-4f);
    CHECK_NEAR(res.distM, 40.0f, 1e-4f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-4f);
}

// Review: at 0.5 m and 110 deg a head 5 mm back reads 109.5 deg off the same screen, which the
// adjust used to take for a screen of that width (W dropped: back at 3 m it was 26.8 deg). The
// W the caller keeps is the screen's whatever the head reads; only a save is checked, once.
static void headOffKeepsW(float setDist, float headDist, float pushTo) {
    const float w0 = screenFlatWidth(50.0f, 3.0f);
    float shownFov = screenFovForNominalWidth(w0, setDist);
    float physical = screenFlatWidth(shownFov, setDist);
    ScreenInputState st;
    ScreenInputResult res;
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(900000), 1.0f / 72.0f);
    f.curDistM = headDist;
    f.curFovDeg = screenClampDistFov(screenFovFromFlatWidth(physical, headDist));
    f.curNominalWidthM = w0;
    for (int i = 0; i < 5; i++) { // idle frames with the head off: W stays
        f.nowNs += MS(14);
        screenInputStep(&st, &f, &res);
        CHECK_NEAR(screenInputNominalWidth(&st), w0, 1e-5f);
    }
    // A recentre's save in place, read off the head: W with it
    st.restSavePending = 1;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK(res.adjustSavedInPlace == 1);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-5f);
    // The stick from there: the angle is W's wherever it goes
    f.triggerDown = 1;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-5f);
    holdStick(&st, &f, &res, 0.0f, pushTo > headDist ? 1.0f : -1.0f, 1.5f);
    CHECK(fabsf(res.distM - headDist) > 0.3f);
    CHECK_NEAR(res.fovDeg, screenFovForNominalWidth(w0, res.distM), 1e-2f);
    CHECK_NEAR(res.nominalWidthM, w0, 1e-5f);
    // ...and on to 3 m, the way the palette takes it: 50 deg, as it left
    float fov = 0.0f, dist = 0.0f;
    screenApplyDistanceNominal(res.nominalWidthM, res.distM, 3.0f, &fov, &dist);
    CHECK_NEAR(fov, 50.0f, 1e-3f);
}

static void testNominalWidthSurvivesTheHead(void) {
    const float w0 = screenFlatWidth(50.0f, 3.0f);
    // 0.5 m, 110 deg, head 5 mm back
    headOffKeepsW(0.5f, 0.505f, 3.0f);
    // 0.8 m (still 110 deg for W0), head 1 cm back
    headOffKeepsW(0.8f, 0.81f, 3.0f);
    // 14 m, 12 deg, head 0.6 m forward
    headOffKeepsW(14.0f, 13.4f, 3.0f);
    // 40 m, 12 deg, head 0.6 m forward
    headOffKeepsW(40.0f, 39.4f, 3.0f);

    // screenKeptNominalWidth: the one kept, as it is; none, the width shown
    CHECK_NEAR(screenKeptNominalWidth(w0, 109.5f, 0.505f), w0, 1e-6f);
    CHECK_NEAR(screenKeptNominalWidth(w0, 40.0f, 3.0f), w0, 1e-6f);
    CHECK_NEAR(screenKeptNominalWidth(0.0f, 40.0f, 3.0f), screenFlatWidth(40.0f, 3.0f), 1e-5f);
    CHECK_NEAR(screenKeptNominalWidth(NAN, 40.0f, 3.0f), screenFlatWidth(40.0f, 3.0f), 1e-5f);
    CHECK_NEAR(screenKeptNominalWidth(1000.0f, 40.0f, 3.0f), SCREEN_NOMINAL_MAX_W, 1e-3f);
    CHECK_NEAR(screenKeptNominalWidth(0.01f, 40.0f, 3.0f), SCREEN_NOMINAL_MIN_W, 1e-6f);

    // The one check, of a save: one saved in place reads its angle off the head too, and keeps W
    float p05 = screenFlatWidth(110.0f, 0.5f);
    CHECK_NEAR(screenNominalWidthFor(w0, screenFovFromFlatWidth(p05, 0.505f), 0.505f), w0, 1e-5f);
    CHECK_NEAR(screenNominalWidthFor(w0, screenFovFromFlatWidth(p05, 0.52f), 0.52f), w0, 1e-5f);
    float p14 = screenFlatWidth(12.0f, 14.0f);
    CHECK_NEAR(screenNominalWidthFor(w0, screenFovFromFlatWidth(p14, 13.4f), 13.4f), w0, 1e-5f);
    // ...while one that does not fit the size saved with it is still the width that size makes
    CHECK_NEAR(screenNominalWidthFor(w0, 20.0f, 40.0f), screenFlatWidth(20.0f, 40.0f), 1e-4f);
    CHECK_NEAR(screenNominalWidthFor(w0, 100.0f, 0.5f), screenFlatWidth(100.0f, 0.5f), 1e-4f);
}

// Review report: 50 deg at 3 m dragged by a corner to 70 deg at 3 m, restarted, then pushed to
// 3.1 m came back 48.6 deg: the startup check took W against the size and distance keys (still
// 50 deg, as the resize only saved the pose) and swapped it for their width. Now the resize is
// saved as an adjust is (keys and palette, xr_input.c emitResizeSave) and the check is against
// the restored pose itself (screenNominalWidthForPlacement), so either way W survives.
static void testCornerResizeKeepsWAcrossRestart(void) {
    const float w0 = screenFlatWidth(50.0f, 3.0f);
    const float curves[2] = { 0.0f, 0.5f };
    for (int i = 0; i < 2; i++) {
        float curve = curves[i];
        int curved = curve > SCREEN_CURVE_EPS;
        // The resize: the placement it makes and the W it sets (xr_input.c applyGrab)
        float pw = 0.0f, pr = 0.0f;
        screenPlacementForLocal(70.0f, 3.0f, curve, 1, &pw, &pr);
        float w = screenKeptNominalWidth(0.0f, 70.0f, 3.0f);
        CHECK_NEAR(w, screenFlatWidth(70.0f, 3.0f), 1e-5f);
        CHECK_NEAR(screenFovFromPlacement(pw, 3.0f, pr, curved), 70.0f, 0.05f);

        // Restart: W read back (mm in the prefs) and checked against the pose put back
        float wSaved = roundf(w * 1000.0f) / 1000.0f;
        float wBack = screenNominalWidthForPlacement(wSaved, pw, 3.0f, pr, curved);
        CHECK_NEAR(wBack, wSaved, 1e-6f);
        // ...and the first push keeps the angle the resize left (no jump to the 50 deg width)
        float fov31 = screenFovForNominalWidth(wBack, 3.1f);
        CHECK_NEAR(fov31, 2.0f * atanf(wSaved / 6.2f) * 180.0f / (float)M_PI, 1e-3f);
        CHECK(fov31 > 68.0f && fov31 < 69.0f);
        // What the old check did: against the stale 50 deg keys, W became theirs, and 3.1 m
        // showed 48.6 deg
        float wOld = screenNominalWidthFor(wSaved, 50.0f, 3.0f);
        CHECK_NEAR(wOld, w0, 1e-5f);
        CHECK_NEAR(screenFovForNominalWidth(wOld, 3.1f), 48.6f, 0.1f);

        // A pose saved by an older resize (W from before it, 50 deg's): the check against the
        // pose swaps it for the width the pose makes, so the push starts from 70 deg there too
        float wLegacy = screenNominalWidthForPlacement(w0, pw, 3.0f, pr, curved);
        CHECK_NEAR(screenFovForNominalWidth(wLegacy, 3.0f), 70.0f, 0.05f);
        CHECK(screenFovForNominalWidth(wLegacy, 3.1f) > 68.0f);
    }
    // Flat: the placed distance read a little off the one it was resized at (the head was off the
    // origin) still keeps W, as a flat screen's width is W whatever the distance
    {
        float pw = 0.0f, pr = 0.0f;
        screenPlacementForLocal(70.0f, 3.0f, 0.0f, 1, &pw, &pr);
        float w = screenKeptNominalWidth(0.0f, 70.0f, 3.0f);
        CHECK_NEAR(screenNominalWidthForPlacement(w, pw, 3.3f, pr, 0), w, 1e-6f);
        CHECK_NEAR(screenNominalWidthForPlacement(w, pw, 2.7f, pr, 0), w, 1e-6f);
        // None saved: the width the pose makes
        CHECK_NEAR(screenNominalWidthForPlacement(0.0f, pw, 3.0f, pr, 0), pw, 1e-4f);
        // A placed distance out of range reads as the nearest end
        CHECK_NEAR(screenNominalWidthForPlacement(w, pw, 0.1f, pr, 0),
                   screenNominalWidthFor(w, screenFovFromPlacement(pw, 0.5f, pr, 0), 0.5f), 1e-6f);
    }
}

// Review report: the 巨幕 W (50.3 m) pulled in to 0.6 m (110 deg), moved by the bar out to 1.0 m
// (81.2 deg, the screen keeps its width), then pushed by the stick to 1.05 m jumped to 110 deg:
// W still read 50 m. The move's end now checks W against the screen where it was let go
// (screenNominalWidthAfterMove, from grabMoveFinished), so the push goes on from 81 deg.
static void testMoveRechecksNominalWidth(void) {
    const float wGiant = 50.3f;
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    XrPosef pose;
    memset(&pose, 0, sizeof(pose));
    pose.orientation.w = 1.0f;

    float pw = 0.0f, pr = 0.0f;
    screenPlacementForLocal(110.0f, 0.6f, 0.0f, 1, &pw, &pr);
    pose.position.z = -1.0f;
    float shown = screenFovFromPlacement(pw, 1.0f, pr, 0);
    CHECK_NEAR(shown, 81.2f, 0.1f);
    float w = screenNominalWidthAfterMove(wGiant, pose, head, pw, pr, 0);
    CHECK_NEAR(w, pw, 1e-3f);
    CHECK_NEAR(screenFovForNominalWidth(w, 1.0f), shown, 0.05f);
    float pushed = screenFovForNominalWidth(w, 1.05f);
    CHECK_NEAR(pushed, 78.4f, 0.15f);
    // What it did before: 110 deg at 1.05 m
    CHECK_NEAR(screenFovForNominalWidth(wGiant, 1.05f), 110.0f, 1e-3f);
    // ...and the stick's distance step from there agrees
    float outFov = 0.0f;
    float outDist = 0.0f;
    screenApplyDistanceNominal(w, 1.0f, 1.05f, &outFov, &outDist);
    CHECK_NEAR(outDist, 1.05f, 1e-4f);
    CHECK_NEAR(outFov, pushed, 0.05f);

    // Off the head's axis (moved sideways and up): the head's distance is the one read
    pose.position.x = 0.6f;
    pose.position.y = 0.8f;
    pose.position.z = 0.0f;
    CHECK_NEAR(screenNominalWidthAfterMove(wGiant, pose, head, pw, pr, 0), pw, 1e-3f);

    // A move that leaves the angle where W puts it keeps W: 12 deg at 40 m moved sideways
    // (still 40 m) keeps the narrower width it was pushed out with
    const float w0 = screenFlatWidth(50.0f, 3.0f);
    float fw = 0.0f, fr = 0.0f;
    screenPlacementForLocal(12.0f, 40.0f, 0.0f, 1, &fw, &fr);
    pose.position.x = 40.0f * sinf(0.5f);
    pose.position.y = 0.0f;
    pose.position.z = -40.0f * cosf(0.5f);
    CHECK_NEAR(screenNominalWidthAfterMove(w0, pose, head, fw, fr, 0), w0, 1e-5f);
    // ...and a mid-range screen moved, not nearer or farther, keeps its own
    float mw = 0.0f, mr = 0.0f;
    screenPlacementForLocal(70.0f, 3.0f, 0.0f, 1, &mw, &mr);
    float w70 = screenFlatWidth(70.0f, 3.0f);
    pose.position.x = 3.0f * sinf(-0.4f);
    pose.position.z = -3.0f * cosf(-0.4f);
    CHECK_NEAR(screenNominalWidthAfterMove(w70, pose, head, mw, mr, 0), w70, 1e-5f);

    // Curved: the same, by the angle the arc shows from the head
    float cw = 0.0f, cr = 0.0f;
    screenPlacementForLocal(110.0f, 0.6f, 0.5f, 1, &cw, &cr);
    pose.position.x = 0.0f;
    pose.position.z = -1.0f;
    float cShown = screenFovFromPlacement(cw, 1.0f, cr, 1);
    float cwN = screenNominalWidthAfterMove(wGiant, pose, head, cw, cr, 1);
    CHECK_NEAR(screenFovForNominalWidth(cwN, 1.0f), cShown, 0.05f);
    CHECK(screenFovForNominalWidth(cwN, 1.05f) < cShown);
}

// Headset report: pushed as far as it goes, then made bigger or smaller, the screen was no longer
// as far as it goes (the far end was where the screen got to 12 deg wide, so it moved with the
// size). Now the far end is 40 m and the near end 0.5 m for every size, and a resize never
// moves the distance.
static void testFarthestStaysFarthestAcrossResize(void) {
    ScreenInputState st;
    ScreenInputResult res;

    // --- Far ---
    screenInputInit(&st);
    ScreenInputFrame f = baseFrame(MS(1000), 1.0f / 72.0f);
    f.triggerDown = 1; // default 50 deg at 3 m
    screenInputStep(&st, &f, &res);
    // All the way out: 3 -> 40 m is ln(13.3) / ln(1.741) = 4.7 s at full deflection
    int ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 6.0f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
    CHECK(ticks == 1);
    CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) != 0);
    // Centre, then enlarge for a second: the distance stays at 40 m
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, 1.0f, 0.0f, 1.0f);
    CHECK(res.fovDeg > 25.0f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) != 0);
    // Pushing on is at the limit at once: one tick, nothing moves
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    float fovBig = res.fovDeg;
    ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 0.5f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(res.fovDeg, fovBig, 1e-3f);
    // Enlarge to the 90 deg end, then shrink to the 30 deg end: still 40 m, still the limit
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, 1.0f, 0.0f, 4.0f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MAX_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 0.3f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, -1.0f, 0.0f, 4.0f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MIN_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 0.3f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MIN_DEG, 1e-3f);
    CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) != 0);
    // Let go: it is saved at 40 m
    f.triggerDown = 0;
    f.rStickX = 0.0f;
    f.rStickY = 0.0f;
    f.nowNs += MS(14);
    screenInputStep(&st, &f, &res);
    CHECK(glideToRest(&st, &f, &res) == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MIN_DEG, 1e-3f);

    // A new adjust on that saved 40 m screen, after a resize at 40 m, is at the far limit at once
    float sizesAt40[] = { 12.0f, 30.0f, 50.0f, 64.3f, 90.0f, 110.0f };
    for (int i = 0; i < (int)(sizeof(sizesAt40) / sizeof(sizesAt40[0])); i++) {
        screenInputInit(&st);
        f = baseFrame(MS(100000), 1.0f / 72.0f);
        f.curFovDeg = sizesAt40[i];
        f.curDistM = SCREEN_DIST_MAX_M;
        f.triggerDown = 1;
        screenInputStep(&st, &f, &res);
        CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_FAR) != 0);
        ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 0.3f);
        CHECK(ticks == 1);
        CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
        CHECK_NEAR(res.fovDeg, sizesAt40[i], 1e-3f);
    }

    // --- Near ---
    screenInputInit(&st);
    f = baseFrame(MS(200000), 1.0f / 72.0f);
    f.triggerDown = 1; // default 50 deg at 3 m: 110 deg at 0.98 m, then it shrinks to hold 110
    screenInputStep(&st, &f, &res);
    ticks = holdStick(&st, &f, &res, 0.0f, -1.0f, 4.5f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MAX_DEG, 1e-3f);
    CHECK(ticks == 1);
    CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_NEAR) != 0);
    // Shrink (110 deg is past the size axis's 90, so it comes back into range), then pull on
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, -1.0f, 0.0f, 1.0f);
    CHECK(res.fovDeg < 100.0f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    float fovSmall = res.fovDeg;
    ticks = holdStick(&st, &f, &res, 0.0f, -1.0f, 0.3f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK_NEAR(res.fovDeg, fovSmall, 1e-3f);
    // Shrink to the 30 deg end, enlarge to the 90 deg end: still 0.5 m, still the limit
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, -1.0f, 0.0f, 4.0f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MIN_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    ticks = holdStick(&st, &f, &res, 0.0f, -1.0f, 0.3f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    holdStick(&st, &f, &res, 1.0f, 0.0f, 4.0f);
    CHECK_NEAR(res.fovDeg, SCREEN_FOV_MAX_DEG, 1e-3f);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    ticks = holdStick(&st, &f, &res, 0.0f, -1.0f, 0.3f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MIN_M, 1e-5f);
    CHECK((res.stickBadgeLimits & STICK_BADGE_LIMIT_NEAR) != 0);

    // From the near end straight back out to the far end, whatever the size became
    holdStick(&st, &f, &res, 0.0f, 0.0f, 0.5f); // centred: anything still gliding stops
    ticks = holdStick(&st, &f, &res, 0.0f, 1.0f, 9.0f);
    CHECK(ticks == 1);
    CHECK_NEAR(res.distM, SCREEN_DIST_MAX_M, 1e-4f);
    CHECK_NEAR(res.fovDeg, SCREEN_DIST_FOV_MIN_DEG, 1e-3f);
}

static void testDreamaHostSessionGatingAndInputRouting(void) {
    // Transport bar visibility by session kind:
    // - LOCAL_FILE shows transport strip when visible and not adjusting
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_LOCAL_FILE, 0, 1, 0, 1) == 1);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_LOCAL_FILE, 1, 1, 0, 1) == 0);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_LOCAL_FILE, 0, 0, 1, 1) == 0);
    // - DREAMA_HOST NEVER shows a file transport bar (nothing to seek in a live desktop)
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_DREAMA_HOST, 0, 1, 1, 1) == 0);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_DREAMA_HOST, 0, 1, 0, 1) == 0);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_DREAMA_HOST, 1, 1, 1, 1) == 0);
    // - MOONLIGHT stays unchanged (shows on transportVisible || barArea)
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_MOONLIGHT, 0, 0, 1, 1) == 1);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_MOONLIGHT, 1, 0, 1, 1) == 1);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_MOONLIGHT, 0, 1, 0, 1) == 1);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_MOONLIGHT, 0, 0, 0, 1) == 0);
    CHECK(screenShowTransportLayerForSession(SESSION_KIND_MOONLIGHT, 0, 1, 1, 0) == 0);

    // Remote desktop mouse routing (Dreama Host, hasPalette=1):
    // allowed on screen/corner, strictly blocked on palette/deadzone/adjust/grab
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, 1, 0, 0, 0, GRAB_NONE) == 1);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_CORNER, 0, 0, 0, 0, GRAB_NONE) == 1);
    // Hovering palette or its deadzone MUST NOT drive Mac mouse or click through
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_PALETTE, 1, 0, 0, 0, GRAB_NONE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_PALETTE_DEADZONE, 1, 0, 0, 0, GRAB_NONE) == 0);
    // Busy palette drag / slider drag, screen adjust, grab, rayHidden, or gaze block Mac mouse
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, 1, 0, 1, 0, GRAB_NONE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, 1, 0, 0, 1, GRAB_NONE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, 1, 0, 0, 0, GRAB_SPHERE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, 1, 1, 0, 0, GRAB_NONE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_SCREEN, SRC_GAZE, 0, 0, 0, GRAB_NONE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(1, HOVER_NONE, 1, 0, 0, 0, GRAB_NONE) == 0);

    // Moonlight (hasPalette=0): behavior is identical to main — grabMode active still reports
    // screen/corner hits, and only rayHidden / SRC_GAZE / non-screen hovers clear hit.
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_SCREEN, 1, 0, 0, 0, GRAB_NONE) == 1);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_SCREEN, 1, 0, 0, 0, GRAB_SPHERE) == 1);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_SCREEN, 1, 0, 0, 0, GRAB_MOVE) == 1);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_CORNER, 1, 0, 0, 0, GRAB_RESIZE) == 1);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_SCREEN, SRC_GAZE, 0, 0, 0, GRAB_SPHERE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_SCREEN, 1, 1, 0, 0, GRAB_SPHERE) == 0);
    CHECK(screenRemoteDesktopMouseAllowed(0, HOVER_BAR, 1, 0, 0, 0, GRAB_NONE) == 0);

    // Remote desktop scroll hand routing:
    // - Moonlight (!hasPalette): always either hand (-1)
    CHECK(screenRemoteDesktopScrollHand(0, 0, 1, HOVER_SCREEN, 0, 0) == -1);
    CHECK(screenRemoteDesktopScrollHand(0, 1, 1, HOVER_PALETTE, 0, 0) == -1);
    // - Dreama Host palette closed on screen: either hand (-1)
    CHECK(screenRemoteDesktopScrollHand(1, 0, 1, HOVER_SCREEN, 0, 0) == -1);
    // - Dreama Host palette open on left hand (opHand=1) while pointing at screen:
    //   only operating hand (1) scrolls Mac; left palette stick switches palette tabs/pages
    CHECK(screenRemoteDesktopScrollHand(1, 1, 1, HOVER_SCREEN, 0, 0) == 1);
    // - Dreama Host palette mounted on right hand (opHand=0): only left hand (0) scrolls Mac
    CHECK(screenRemoteDesktopScrollHand(1, 1, 0, HOVER_SCREEN, 0, 0) == 0);
    // - Hovering palette / deadzone, dragging palette, or adjusting screen: suppress scroll (-2)
    CHECK(screenRemoteDesktopScrollHand(1, 1, 1, HOVER_PALETTE, 0, 0) == -2);
    CHECK(screenRemoteDesktopScrollHand(1, 1, 1, HOVER_PALETTE_DEADZONE, 0, 0) == -2);
    CHECK(screenRemoteDesktopScrollHand(1, 1, 1, HOVER_SCREEN, 1, 0) == -2);
    CHECK(screenRemoteDesktopScrollHand(1, 0, 1, HOVER_SCREEN, 0, 1) == -2);
}

int main(void) {
    testInchesAndNorms();
    testCurvatureFormulaAndAngularInvariance();
    testCurvedTransportStripAndHit();
    testSphereDragPreservesDistance();
    testLayerBudgetPerSpec65();
    testRules1And2ClickVsControl();
    testRules3And4And6AdjustAndHint();
    testRule5PrePushedStick();
    testF4SimultaneousAxesConstantPhysicalWidthAndSquaredCurve();
    testRules8And11StickSeekAndPalette();
    testRules9And10And12();
    testF4DetentTickWithoutFreezeAndLimits();
    testHandTrackingAdjust();
    testSection64MatrixButtonsAndLeftStick();
    testLocalMediaGlueAndMutualExclusion();
    testPaletteStickRepeatAndTargetClassifier();
    testSetLocalDimsPreservesGrabbedPoseAcrossUpdatePlacement();
    testPaletteOpenBPriorityLadder();
    testA3ControlBarYieldClampDrawnEqualsHitTest();
    testM1GrabMoveUpdatesPlacedDistEveryFrameAndRelease();
    testM2ScreenAdjustFocusLossRestoresPlacedDist();
    testG2ScreenTiltsToFaceViewerPoseMath();
    testG2DragSequenceSaveRestoreRecentreAndSettingOff();
    testPartAReviewFixesA1A2A7A12();
    testScreenDragSquaresUpToTheViewer();
    testG1StickBadgeTimingArmingLimitsAndPose();
    testPartCC2LimitsAndC3GroundRefTimingVisibilityFloorAndLine();
    testReviewRound2R1R3R4R8R9();
    testNearFloorLimitsDetentsAndStreamingUnchanged();
    testOldComfortPlacementLoadsWithoutJump();
    testGrabDragHoldsNearFloorOffTheHead();
    testHeadUiStaysInFrontOfNearScreen();
    testDragReviewFixesFaceRefPoleAimLostDetentViewDist();
    testDragBesideThePoleStaysContinuous();
    testReleaseFinishesTheTurnTowardTheHead();
    testOffCentreRoundTripComesBack();
    testRestoreKeepsTheSavedPoseAndFaceRef();
    testStickRampGlideAndFrameRateIndependence();
    testGlideLandsOnDetentsAheadAndStopsAtLimits();
    testGlideUndoCommitAndHandOff();
    testGiantPlacementPose();
    testGlideLandsBeforeAPaletteEditADragOrANewAdjust();
    testLandGlideAndRecentreSaveInPlace();
    testGiantToggleSnapshotAndLocalCmdOrder();
    testFarthestStaysFarthestAcrossResize();
    testNominalWidthRoundTrip();
    testNominalWidthSurvivesTheHead();
    testCornerResizeKeepsWAcrossRestart();
    testMoveRechecksNominalWidth();
    testDreamaHostSessionGatingAndInputRouting();
    return checksDone("xr_screen_ctrl");
}
