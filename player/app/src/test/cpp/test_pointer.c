// The ray and its dot as geometry in the controller models' layer, and the
// near panels' depth there (xr_pointer_geom.c): how far the ray runs and how
// its light falls along it, where it ends round the viewer, its width far
// off, the ribbon and the dot, the palette's and the dock's cards, and which
// layer draws the pointer and goes over the toast
#include <string.h>

#include "check.h"
#include "xr_palette.h"
#include "xr_pointer_geom.h"
#include "xr_shaders.h"
#include "xr_shared.h"

static float len3(Vec3 v) {
    return sqrtf(v.x * v.x + v.y * v.y + v.z * v.z);
}

static Vec3 at(const float* verts, int i) {
    const float* v = verts + i * PTR_VERTEX_FLOATS;
    Vec3 p = { v[0], v[1], v[2] };
    return p;
}

static Vec3 posVec(XrPosef pose) {
    Vec3 p = { pose.position.x, pose.position.y, pose.position.z };
    return p;
}

// Aimed at nothing: 4 m into the room on a flat screen, as it always ran, and
// short round the viewer, shorter than the nearest the panel can be, so it
// never looks as if it lands on it
static void testFreeBeamLength(void) {
    CHECK_NEAR(pointerFreeBeamLengthM(0), 4.0f, 1e-6f);
    CHECK_NEAR(pointerFreeBeamLengthM(1), 1.2f, 1e-6f);
    CHECK_NEAR(pointerFreeBeamFadeM(0), 0.48f, 1e-5f);
    CHECK_NEAR(pointerFreeBeamFadeM(1), 0.9f, 1e-6f);
    CHECK(pointerFreeBeamLengthM(1) < IMMERSIVE_UI_DIST_MIN_M * 0.5f);
    // Most of the short one fades out
    CHECK(pointerFreeBeamFadeM(1) > 0.5f * pointerFreeBeamLengthM(1));
    CHECK(pointerFreeBeamFadeM(1) < pointerFreeBeamLengthM(1));
}

// Round the viewer the panel is not drawn: the ray ends on it only where the
// bar is on it. Off the sphere it is the picture, and the ray ends there.
static void testEndsOnPanel(void) {
    CHECK(pointerEndsOnPanel(0, 0) == 1);
    CHECK(pointerEndsOnPanel(0, 1) == 1);
    CHECK(pointerEndsOnPanel(1, 0) == 0);
    CHECK(pointerEndsOnPanel(1, 1) == 1);
}

// A ray that lands on something: in from nothing over at most 6 cm, then at
// full light all the way into the dot, flat or round the viewer
static void testHitBeamProfile(void) {
    for (int imm = 0; imm < 2; imm++) {
        PointerBeamProfile p = pointerBeamProfile(2.0f, 0, imm);
        CHECK_NEAR(p.startFadeM, PTR_BEAM_START_FADE_MAX_M, 1e-6f);
        CHECK_NEAR(p.endFadeM, 0.0f, 1e-9f);
        CHECK_NEAR(p.tipAlpha, 1.0f, 1e-9f);
        CHECK_NEAR(pointerBeamAlpha(&p, 0.0f, 2.0f), 0.0f, 1e-6f);
        CHECK_NEAR(pointerBeamAlpha(&p, 0.03f, 2.0f), 0.5f, 1e-5f);
        CHECK_NEAR(pointerBeamAlpha(&p, 0.06f, 2.0f), 1.0f, 1e-5f);
        CHECK_NEAR(pointerBeamAlpha(&p, 1.0f, 2.0f), 1.0f, 1e-6f);
        CHECK_NEAR(pointerBeamAlpha(&p, 2.0f, 2.0f), 1.0f, 1e-6f);
    }
    // A short one comes in over its first 12%
    PointerBeamProfile s = pointerBeamProfile(0.2f, 0, 0);
    CHECK_NEAR(s.startFadeM, 0.024f, 1e-6f);
    CHECK_NEAR(pointerBeamAlpha(&s, 0.012f, 0.2f), 0.5f, 1e-4f);
    // Off either end it is held at the end's light
    CHECK_NEAR(pointerBeamAlpha(&s, -1.0f, 0.2f), 0.0f, 1e-6f);
    CHECK_NEAR(pointerBeamAlpha(&s, 5.0f, 0.2f), 1.0f, 1e-6f);
    // Nothing to go on
    CHECK_NEAR(pointerBeamAlpha(NULL, 0.1f, 0.2f), 0.0f, 1e-9f);
    CHECK_NEAR(pointerBeamAlpha(&s, 0.1f, 0.0f), 0.0f, 1e-9f);
    PointerBeamProfile z = pointerBeamProfile(-1.0f, 1, 1);
    CHECK_NEAR(z.startFadeM, 0.0f, 1e-9f);
    CHECK_NEAR(z.endFadeM, 0.0f, 1e-9f);
}

// Aimed at nothing on a flat screen: out to nothing over its last 12%, eased,
// never brighter further on
static void testFreeBeamFadesOut(void) {
    float len = pointerFreeBeamLengthM(0);
    PointerBeamProfile p = pointerBeamProfile(len, 1, 0);
    CHECK_NEAR(p.endFadeM, 0.48f, 1e-5f);
    CHECK_NEAR(pointerBeamAlpha(&p, len, len), 0.0f, 1e-6f);
    CHECK_NEAR(pointerBeamAlpha(&p, len - 0.48f, len), 1.0f, 1e-5f);
    CHECK_NEAR(pointerBeamAlpha(&p, len - 0.24f, len), 0.5f, 1e-4f);
    float last = 2.0f;
    int monotone = 1;
    for (int i = 0; i <= 200; i++) {
        float s = 0.06f + (len - 0.06f) * (float)i / 200.0f;
        float a = pointerBeamAlpha(&p, s, len);
        if (a > last + 1e-6f) {
            monotone = 0;
        }
        last = a;
    }
    CHECK(monotone);
}

// Round the viewer: 1.2 m, at full light to 0.3 m, then out over the rest,
// all but gone in its last few centimetres
static void testImmersiveFreeBeam(void) {
    float len = pointerFreeBeamLengthM(1);
    PointerBeamProfile p = pointerBeamProfile(len, 1, 1);
    CHECK_NEAR(p.startFadeM, 0.06f, 1e-6f);
    CHECK_NEAR(p.endFadeM, 0.9f, 1e-6f);
    CHECK_NEAR(pointerBeamAlpha(&p, 0.3f, len), 1.0f, 1e-4f);
    CHECK_NEAR(pointerBeamAlpha(&p, 0.75f, len), 0.5f, 1e-4f);
    CHECK(pointerBeamAlpha(&p, 1.15f, len) < 0.05f);
    CHECK_NEAR(pointerBeamAlpha(&p, len, len), 0.0f, 1e-6f);
    float last = 2.0f;
    int monotone = 1;
    for (int i = 0; i <= 200; i++) {
        float s = 0.06f + (len - 0.06f) * (float)i / 200.0f;
        float a = pointerBeamAlpha(&p, s, len);
        if (a > last + 1e-6f) {
            monotone = 0;
        }
        last = a;
    }
    CHECK(monotone);
    // Shorter than its fade (the controller up against something): the fade
    // is cut to what is left after the ramp in, which it never eats
    PointerBeamProfile s = pointerBeamProfile(0.5f, 1, 1);
    CHECK_NEAR(s.startFadeM, 0.06f, 1e-6f);
    CHECK_NEAR(s.endFadeM, 0.44f, 1e-5f);
    CHECK_NEAR(pointerBeamAlpha(&s, 0.5f, 0.5f), 0.0f, 1e-6f);
}

// The palette's near ray keeps the light of its strip of art exactly
static void testNearBeamMatchesArt(void) {
    float len = 0.3f;
    PointerBeamProfile p = pointerNearBeamProfile(len, PTR_NEAR_BEAM_START_FRAC,
                                                  PALETTE_NEAR_BEAM_TIP_ALPHA);
    CHECK_NEAR(p.endFadeM, 0.0f, 1e-9f);
    CHECK_NEAR(p.tipAlpha, PALETTE_NEAR_BEAM_TIP_ALPHA, 1e-9f);
    for (int i = 0; i <= 100; i++) {
        float t = (float)i / 100.0f;
        CHECK_NEAR(pointerBeamAlpha(&p, t * len, len), paletteNearBeamAlongAlpha(t), 1e-4f);
    }
    // Held to 0..1
    PointerBeamProfile c = pointerNearBeamProfile(len, 2.0f, -1.0f);
    CHECK_NEAR(c.startFadeM, len, 1e-6f);
    CHECK_NEAR(c.tipAlpha, 0.0f, 1e-9f);
}

// Never under 3 px across: widened as far as that, its light spread over the
// width so it is as bright, and at most 8 times
static void testBeamWidthFarOff(void) {
    float light = 0.0f;
    // Near: 20 px, untouched
    CHECK_NEAR(pointerBeamWidthAt(0.01f, 0.5f, 1000.0f, PTR_BEAM_MIN_PX, &light), 0.01f, 1e-7f);
    CHECK_NEAR(light, 1.0f, 1e-6f);
    // 8 m: 1.25 px, drawn 3 px with its light down as much
    float w = pointerBeamWidthAt(0.01f, 8.0f, 1000.0f, PTR_BEAM_MIN_PX, &light);
    CHECK_NEAR(w, 0.024f, 1e-6f);
    CHECK_NEAR(w * light, 0.01f, 1e-6f);
    CHECK_NEAR(w / 8.0f * 1000.0f, PTR_BEAM_MIN_PX, 1e-3f);
    // 100 m: held to 8 times
    w = pointerBeamWidthAt(0.01f, 100.0f, 1000.0f, PTR_BEAM_MIN_PX, &light);
    CHECK_NEAR(w, 0.01f * PTR_BEAM_MAX_WIDEN, 1e-6f);
    CHECK_NEAR(light, 1.0f / PTR_BEAM_MAX_WIDEN, 1e-6f);
    // Nothing to measure by: as it is
    CHECK_NEAR(pointerBeamWidthAt(0.01f, 8.0f, 0.0f, PTR_BEAM_MIN_PX, &light), 0.01f, 1e-7f);
    CHECK_NEAR(light, 1.0f, 1e-6f);
    CHECK_NEAR(pointerBeamWidthAt(0.01f, 0.0f, 1000.0f, PTR_BEAM_MIN_PX, NULL), 0.01f, 1e-7f);
}

// The ribbon: from the hand to the end, across the line to the head
static void testBeamRibbon(void) {
    float verts[PTR_BEAM_VERTS * PTR_VERTEX_FLOATS];
    Vec3 start = { 0.1f, -0.3f, -0.2f };
    Vec3 end = { 0.1f, -0.1f, -2.2f };
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    PointerBeamProfile p = pointerBeamProfile(len3(vecSub(end, start)), 0, 0);
    int n = pointerBuildBeam(start, end, head, 0.01f, 100000.0f, PTR_BEAM_MIN_PX, &p, verts,
                             PTR_BEAM_VERTS);
    CHECK(n == PTR_BEAM_VERTS);
    CHECK(n == 98);
    // Its two edges at each end straddle the start and the end, 1 cm apart
    Vec3 a0 = at(verts, 0), a1 = at(verts, 1);
    Vec3 b0 = at(verts, n - 2), b1 = at(verts, n - 1);
    CHECK_NEAR((a0.x + a1.x) * 0.5f, start.x, 1e-5f);
    CHECK_NEAR((a0.y + a1.y) * 0.5f, start.y, 1e-5f);
    CHECK_NEAR((a0.z + a1.z) * 0.5f, start.z, 1e-5f);
    CHECK_NEAR((b0.x + b1.x) * 0.5f, end.x, 1e-5f);
    CHECK_NEAR((b0.y + b1.y) * 0.5f, end.y, 1e-5f);
    CHECK_NEAR((b0.z + b1.z) * 0.5f, end.z, 1e-5f);
    CHECK_NEAR(len3(vecSub(a1, a0)), 0.01f, 1e-5f);
    CHECK_NEAR(len3(vecSub(b1, b0)), 0.01f, 1e-5f);
    // Across -1 then +1, along 0 to 1, light 0 at the hand and 1 at the end
    CHECK_NEAR(verts[3], -1.0f, 1e-9f);
    CHECK_NEAR(verts[PTR_VERTEX_FLOATS + 3], 1.0f, 1e-9f);
    CHECK_NEAR(verts[4], 0.0f, 1e-9f);
    CHECK_NEAR(verts[(n - 1) * PTR_VERTEX_FLOATS + 4], 1.0f, 1e-6f);
    CHECK_NEAR(verts[5], 0.0f, 1e-6f);
    CHECK_NEAR(verts[(n - 1) * PTR_VERTEX_FLOATS + 5], 1.0f, 1e-5f);
    // Its side square to the beam and to the line to the head
    Vec3 side = pointerBeamSide(start, end, head);
    Vec3 dir = vecNorm(vecSub(end, start));
    Vec3 mid = { 0.1f, -0.2f, -1.2f };
    Vec3 toHead = vecNorm(vecSub(head, mid));
    CHECK_NEAR(len3(side), 1.0f, 1e-5f);
    CHECK_NEAR(vecDot(side, dir), 0.0f, 1e-5f);
    CHECK_NEAR(vecDot(side, toHead), 0.0f, 1e-5f);
    CHECK_NEAR(vecDot(vecNorm(vecSub(a1, a0)), side), 1.0f, 1e-4f);
    // Far off it is widened, its light down as much
    int nFar = pointerBuildBeam(start, end, head, 0.01f, 200.0f, PTR_BEAM_MIN_PX, &p, verts,
                                PTR_BEAM_VERTS);
    CHECK(nFar == PTR_BEAM_VERTS);
    Vec3 f0 = at(verts, nFar - 2), f1 = at(verts, nFar - 1);
    CHECK(len3(vecSub(f1, f0)) > 0.01f * 1.5f);
    CHECK(verts[(nFar - 1) * PTR_VERTEX_FLOATS + 5] < 0.7f);
    // No beam: too short, no room, nothing to go on
    CHECK(pointerBuildBeam(start, start, head, 0.01f, 1000.0f, PTR_BEAM_MIN_PX, &p, verts,
                           PTR_BEAM_VERTS) == 0);
    CHECK(pointerBuildBeam(start, end, head, 0.01f, 1000.0f, PTR_BEAM_MIN_PX, &p, verts,
                           PTR_BEAM_VERTS - 1) == 0);
    CHECK(pointerBuildBeam(start, end, head, 0.01f, 1000.0f, PTR_BEAM_MIN_PX, NULL, verts,
                           PTR_BEAM_VERTS) == 0);
    CHECK(pointerBuildBeam(start, end, head, 0.0f, 1000.0f, PTR_BEAM_MIN_PX, &p, verts,
                           PTR_BEAM_VERTS) == 0);
    CHECK(pointerBuildBeam(start, end, head, 0.01f, 1000.0f, PTR_BEAM_MIN_PX, &p, NULL,
                           PTR_BEAM_VERTS) == 0);
}

// Looking straight down the beam there is no side facing the head: any
// square to the beam does, a unit one
static void testBeamSideDegenerate(void) {
    Vec3 o = { 0.0f, 0.0f, 0.0f };
    Vec3 ahead = { 0.0f, 0.0f, -1.0f };
    Vec3 behind = { 0.0f, 0.0f, 1.0f };
    Vec3 s = pointerBeamSide(o, ahead, behind);
    CHECK_NEAR(len3(s), 1.0f, 1e-5f);
    CHECK_NEAR(vecDot(s, ahead), 0.0f, 1e-5f);
    // Straight down, looked along from above
    Vec3 down = { 0.0f, -1.0f, 0.0f };
    Vec3 above = { 0.0f, 1.0f, 0.0f };
    s = pointerBeamSide(o, down, above);
    CHECK_NEAR(len3(s), 1.0f, 1e-5f);
    CHECK_NEAR(vecDot(s, down), 0.0f, 1e-5f);
    // No length at all
    s = pointerBeamSide(o, o, behind);
    CHECK_NEAR(len3(s), 1.0f, 1e-5f);
}

// The dot faces the head, upright, lifted 1.2 cm off what it is on toward it
static void testDotPose(void) {
    Vec3 end = { 0.3f, -0.2f, -2.0f };
    Vec3 head = { 0.0f, 0.0f, 0.0f };
    XrPosef pose = pointerDotPose(end, head, PTR_DOT_LIFT_M);
    Vec3 z = quatRotate(pose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    Vec3 x = quatRotate(pose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
    Vec3 y = quatRotate(pose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
    Vec3 toHead = vecNorm(vecSub(head, end));
    CHECK_NEAR(vecDot(z, toHead), 1.0f, 1e-4f);
    CHECK_NEAR(x.y, 0.0f, 1e-4f);
    CHECK(y.y > 0.9f);
    Vec3 lift = vecSub(posVec(pose), end);
    CHECK_NEAR(len3(lift), PTR_DOT_LIFT_M, 1e-5f);
    CHECK_NEAR(vecDot(vecNorm(lift), toHead), 1.0f, 1e-4f);
    CHECK(len3(vecSub(head, posVec(pose))) < len3(vecSub(head, end)));
    // Straight above the head, where up says nothing: still a true basis
    Vec3 overhead = { 0.0f, 2.0f, 0.0f };
    pose = pointerDotPose(overhead, head, PTR_DOT_LIFT_M);
    z = quatRotate(pose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    x = quatRotate(pose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
    CHECK_NEAR(z.y, -1.0f, 1e-4f);
    CHECK_NEAR(len3(x), 1.0f, 1e-4f);
    CHECK_NEAR(vecDot(x, z), 0.0f, 1e-4f);
    CHECK(pose.position.y == pose.position.y);
    CHECK_NEAR(pose.position.y, 2.0f - PTR_DOT_LIFT_M, 1e-5f);
}

// The palette's dot lies on the panel, 2 mm off it along its normal
static void testPaletteDotPose(void) {
    XrQuaternionf q = axisAngleQuat((Vec3){ 1.0f, 0.0f, 0.0f }, -0.6f);
    Vec3 end = { -0.1f, -0.25f, -0.45f };
    XrPosef pose = pointerPaletteDotPose(end, q, PTR_PALETTE_DOT_LIFT_M);
    CHECK_NEAR(pose.orientation.x, q.x, 1e-7f);
    CHECK_NEAR(pose.orientation.w, q.w, 1e-7f);
    Vec3 normal = quatRotate(q, (Vec3){ 0.0f, 0.0f, 1.0f });
    Vec3 lift = vecSub(posVec(pose), end);
    CHECK_NEAR(len3(lift), PTR_PALETTE_DOT_LIFT_M, 1e-6f);
    CHECK_NEAR(vecDot(vecNorm(lift), normal), 1.0f, 1e-4f);
}

// Only a panel up and at least half there hides what is behind it, and
// never one drawn dimmed in software
static void testProxyShown(void) {
    CHECK(pointerProxyShown(1, 1.0f, 0) == 1);
    CHECK(pointerProxyShown(1, PTR_PROXY_MIN_ALPHA, 0) == 1);
    CHECK(pointerProxyShown(1, 0.49f, 0) == 0);
    CHECK(pointerProxyShown(0, 1.0f, 0) == 0);
    CHECK(pointerProxyShown(1, 1.0f, 1) == 0);
}

// The palette's card is the whole of its art, with its corners
static void testPaletteProxy(void) {
    XrPosef pose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, -0.2f, -0.5f } };
    PointerProxy p = pointerPaletteProxy(pose, 0.32f, 0.24f, PALETTE_CORNER_PX, PALETTE_TEX_W);
    CHECK_NEAR(p.halfW, 0.16f, 1e-6f);
    CHECK_NEAR(p.halfH, 0.12f, 1e-6f);
    CHECK_NEAR(p.radius, 0.32f * 48.0f / 1024.0f, 1e-6f);
    CHECK_NEAR(p.pose.position.y, -0.2f, 1e-7f);
    // Corners never past half the card
    p = pointerPaletteProxy(pose, 0.32f, 0.24f, 4096, PALETTE_TEX_W);
    CHECK_NEAR(p.radius, 0.12f, 1e-6f);
    p = pointerPaletteProxy(pose, 0.32f, 0.24f, 48, 0);
    CHECK_NEAR(p.radius, 0.0f, 1e-9f);
}

// The dock's card: its top edge the strip's, its bottom the gap above the
// palette's top edge
static void testDockProxy(void) {
    float dockH = 0.075f;
    XrPosef pose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -0.5f } };
    PointerProxy p = pointerDockProxy(pose, 0.32f, dockH, DOCK_TEX_W, DOCK_TEX_H, DOCK_GAP_H,
                                      PTR_DOCK_CARD_RADIUS_PX);
    float perTexel = dockH / (float)DOCK_TEX_H;
    CHECK_NEAR(p.halfW, 0.16f, 1e-6f);
    CHECK_NEAR(p.halfH, dockH * 112.0f / 240.0f, 1e-6f);
    CHECK_NEAR(p.pose.position.y, dockH * 8.0f / 240.0f, 1e-6f);
    CHECK_NEAR(p.pose.position.y + p.halfH, dockH * 0.5f, 1e-6f);
    CHECK_NEAR(p.pose.position.y - p.halfH, -dockH * 0.5f + (float)DOCK_GAP_H * perTexel, 1e-6f);
    CHECK_NEAR(p.radius, 0.32f * 48.0f / 1024.0f, 1e-6f);
    // Lifted along the dock's own up
    pose.orientation = axisAngleQuat((Vec3){ 0.0f, 0.0f, 1.0f }, (float)(M_PI * 0.5));
    p = pointerDockProxy(pose, 0.32f, dockH, DOCK_TEX_W, DOCK_TEX_H, DOCK_GAP_H,
                         PTR_DOCK_CARD_RADIUS_PX);
    CHECK_NEAR(p.pose.position.x, -dockH * 8.0f / 240.0f, 1e-6f);
    CHECK_NEAR(p.pose.position.y, 0.0f, 1e-6f);
    // No card to make
    p = pointerDockProxy(pose, 0.32f, dockH, DOCK_TEX_W, DOCK_TEX_H, DOCK_TEX_H,
                         PTR_DOCK_CARD_RADIUS_PX);
    CHECK_NEAR(p.halfH, 0.0f, 1e-9f);
    p = pointerDockProxy(pose, 0.32f, dockH, DOCK_TEX_W, 0, 0, PTR_DOCK_CARD_RADIUS_PX);
    CHECK_NEAR(p.halfH, 0.0f, 1e-9f);

    // Side-held flat-mode palette + dock: dock proxy sits directly above the palette
    // proxy in the same tilted plane, covering the dock strip for hand occlusion too
    XrPosef leftGrip = { { 0.0f, 0.0f, 0.0f, 1.0f }, { -0.17f, 1.24f, -0.38f } };
    XrPosef flatPal = paletteComputeHandBasePose(leftGrip, 0, 0);
    PointerProxy palProx = pointerPaletteProxy(flatPal, PALETTE_W_M, PALETTE_H_M,
                                               PALETTE_CORNER_PX, PALETTE_TEX_W);
    float flatDockH = PALETTE_H_M * ((float)DOCK_TEX_H / (float)PALETTE_TEX_H);
    Vec3 palUp = quatRotate(flatPal.orientation, (Vec3){ 0.0f, 0.5f * (PALETTE_H_M + flatDockH), 0.0f });
    XrPosef flatDockPose = flatPal;
    flatDockPose.position.x += palUp.x;
    flatDockPose.position.y += palUp.y;
    flatDockPose.position.z += palUp.z;
    PointerProxy dockProx = pointerDockProxy(flatDockPose, PALETTE_W_M, flatDockH,
                                             DOCK_TEX_W, DOCK_TEX_H, DOCK_GAP_H,
                                             PTR_DOCK_CARD_RADIUS_PX);
    CHECK_NEAR(palProx.halfW, PALETTE_W_M * 0.5f, 1e-6f);
    CHECK_NEAR(dockProx.halfW, PALETTE_W_M * 0.5f, 1e-6f);
    CHECK(dockProx.halfH > 0.0f);
    // Both proxies share the exact same card normal
    Vec3 nPal = quatRotate(palProx.pose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    Vec3 nDock = quatRotate(dockProx.pose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(vecDot(nPal, nDock), 1.0f, 1e-5f);
    // Dock proxy sits strictly in the palette's plane (zero normal offset) and above its top edge
    Vec3 delta = {
        dockProx.pose.position.x - palProx.pose.position.x,
        dockProx.pose.position.y - palProx.pose.position.y,
        dockProx.pose.position.z - palProx.pose.position.z
    };
    CHECK_NEAR(vecDot(delta, nPal), 0.0f, 1e-5f);
    Vec3 uPal = quatRotate(palProx.pose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
    CHECK(vecDot(delta, uPal) > PALETTE_H_M * 0.5f);
}

// The rounded rectangle the shader cuts the proxies with
static void testProxyDistance(void) {
    PointerProxy p;
    memset(&p, 0, sizeof(p));
    p.halfW = 0.16f;
    p.halfH = 0.12f;
    p.radius = 0.015f;
    CHECK_NEAR(pointerProxyDistance(&p, 0.0f, 0.0f), -0.12f, 1e-6f);
    CHECK_NEAR(pointerProxyDistance(&p, 0.17f, 0.0f), 0.01f, 1e-6f);
    CHECK_NEAR(pointerProxyDistance(&p, 0.0f, -0.13f), 0.01f, 1e-6f);
    CHECK(pointerProxyDistance(&p, 0.159f, 0.0f) < 0.0f);
    // The very corner is rounded off
    CHECK_NEAR(pointerProxyDistance(&p, 0.16f, 0.12f), 0.015f * sqrtf(2.0f) - 0.015f, 1e-6f);
    CHECK(pointerProxyDistance(&p, 0.16f, 0.12f) > 0.0f);
    CHECK(pointerProxyDistance(&p, 0.15f, 0.11f) < 0.0f);
    CHECK_NEAR(pointerProxyDistance(NULL, 0.0f, 0.0f), 1.0f, 1e-9f);
    // And the shader has the same sum
    CHECK(strstr(POINTER_FRAGMENT_SRC,
                 "float d = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - u_rect.z;") != NULL);
}

// The screen locked to the head: its points and poses put in the local space
static void testHeadFrame(void) {
    PointerScene scene;
    memset(&scene, 0, sizeof(scene));
    Vec3 p = { 0.0f, 0.0f, -1.0f };
    Vec3 same = pointerToLocal(&scene, p);
    CHECK_NEAR(same.z, -1.0f, 1e-9f);
    same = pointerToLocal(NULL, p);
    CHECK_NEAR(same.z, -1.0f, 1e-9f);
    scene.inHeadFrame = 1;
    scene.headPose.orientation = axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, (float)(M_PI * 0.5));
    scene.headPose.position.x = 0.0f;
    scene.headPose.position.y = 1.6f;
    scene.headPose.position.z = 0.0f;
    // A metre ahead of a head turned a quarter left is a metre to the left
    Vec3 l = pointerToLocal(&scene, p);
    CHECK_NEAR(l.x, -1.0f, 1e-5f);
    CHECK_NEAR(l.y, 1.6f, 1e-5f);
    CHECK_NEAR(l.z, 0.0f, 1e-5f);
    XrPosef pose = { { 0.0f, 0.0f, 0.0f, 1.0f }, { 0.0f, 0.0f, -1.0f } };
    XrPosef lp = pointerPoseToLocal(&scene, pose);
    CHECK_NEAR(lp.position.x, -1.0f, 1e-5f);
    CHECK_NEAR(lp.orientation.y, scene.headPose.orientation.y, 1e-5f);
    CHECK_NEAR(lp.orientation.w, scene.headPose.orientation.w, 1e-5f);
    Vec3 facing = quatRotate(lp.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    CHECK_NEAR(facing.x, 1.0f, 1e-5f);
}

// Which layer draws the pointer, and the models over the toast round the
// viewer only
static void testLayerChoices(void) {
    CHECK(pointerModelsOverToast(0) == 0);
    CHECK(pointerModelsOverToast(1) == 1);
    CHECK(pointerInModels(1, 1) == 1);
    CHECK(pointerInModels(1, 0) == 0);
    CHECK(pointerInModels(0, 1) == 0);
    CHECK(pointerInModels(0, 0) == 0);
    CHECK(POINTER_PROXY_MAX >= 2);
}

// The pass's program: two attributes, the three shapes, depth alone for the
// proxies, premultiplied light
static void testPointerShader(void) {
    CHECK(strstr(POINTER_VERTEX_SRC, "layout(location = 0) in vec3 a_position;") != NULL);
    CHECK(strstr(POINTER_VERTEX_SRC, "layout(location = 1) in vec3 a_coord;") != NULL);
    CHECK(strstr(POINTER_VERTEX_SRC, "uniform mat4 u_viewproj;") != NULL);
    CHECK(strstr(POINTER_FRAGMENT_SRC, "uniform int u_shape;") != NULL);
    CHECK(strstr(POINTER_FRAGMENT_SRC, "uniform vec3 u_rect;") != NULL);
    CHECK(strstr(POINTER_FRAGMENT_SRC, "discard;") != NULL);
    CHECK(strstr(POINTER_FRAGMENT_SRC, "fragColor = vec4(vec3(a * shade), a);") != NULL);
    // The gaussian across the beam is the strip of art's (paletteFillNearBeamStripRgba)
    CHECK(strstr(POINTER_FRAGMENT_SRC, "v_coord.x * 3.2") != NULL);
}

int main(void) {
    testFreeBeamLength();
    testEndsOnPanel();
    testHitBeamProfile();
    testFreeBeamFadesOut();
    testImmersiveFreeBeam();
    testNearBeamMatchesArt();
    testBeamWidthFarOff();
    testBeamRibbon();
    testBeamSideDegenerate();
    testDotPose();
    testPaletteDotPose();
    testProxyShown();
    testPaletteProxy();
    testDockProxy();
    testProxyDistance();
    testHeadFrame();
    testLayerChoices();
    testPointerShader();
    return checksDone("pointer");
}
