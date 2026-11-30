// The hands drawn in place of the controller model: how the controller's
// trigger, grip, stick and buttons become a pose, how the pose is smoothed, the
// skeleton and the skinning the vertex shader repeats, the mesh, where the
// hand sits on the grip, and how it fits round the bundled controller
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "check.h"
#include "hand_bounds.h"
#include "xr_hand.h"
#include "xr_palette.h"
#include "xr_roommesh.h"
#include "xr_shaders.h"

static HandPose targetOf(HandInput in) {
    HandPose p;
    handPoseTarget(&in, &p);
    return p;
}

// A controller without a thumb rest, as PICO's are: that touch unknown. The
// thumb's touch and press here are the stick's; the buttons feel nothing, or
// cannot feel either where the stick cannot.
static HandInput inputOf(float trigger, float grip, int triggerTouch, int thumbTouch, int thumbPress) {
    int buttons = thumbTouch == HAND_TOUCH_UNKNOWN ? HAND_TOUCH_UNKNOWN : 0;
    HandInput in = { trigger, grip, triggerTouch, { thumbTouch, buttons, buttons }, { thumbPress, 0, 0 },
                     HAND_TOUCH_UNKNOWN };
    return in;
}

static HandPose target(float trigger, float grip, int triggerTouch, int thumbTouch, int thumbPress) {
    return targetOf(inputOf(trigger, grip, triggerTouch, thumbTouch, thumbPress));
}

// The index on the trigger and the thumb on one spot, felt there
static HandInput onSpot(float trigger, float grip, int spot) {
    HandInput in = inputOf(trigger, grip, 1, 0, 0);
    in.thumbTouch[spot] = 1;
    return in;
}

static float thumbDown(const HandPose* p) {
    float down = 0.0f;
    for (int s = 0; s < HAND_SPOTS; s++) {
        down += p->thumbOn[s];
    }
    return down;
}

static void checkThumbOn(const HandPose* p, float stick, float lower, float upper) {
    CHECK_NEAR(p->thumbOn[HAND_SPOT_STICK], stick, 1e-6);
    CHECK_NEAR(p->thumbOn[HAND_SPOT_LOWER], lower, 1e-6);
    CHECK_NEAR(p->thumbOn[HAND_SPOT_UPPER], upper, 1e-6);
}

static void testInputMapping(void) {
    // Nothing pressed or touched: an open hand at rest, the index off the
    // trigger, the other three relaxed, the thumb off the face
    HandPose p = target(0.0f, 0.0f, 0, 0, 0);
    CHECK_NEAR(p.index, HAND_INDEX_LIFTED, 1e-6);
    CHECK_NEAR(p.middle, 0.0, 1e-6);
    CHECK_NEAR(p.ring, 0.0, 1e-6);
    CHECK_NEAR(p.pinky, 0.0, 1e-6);
    checkThumbOn(&p, 0.0f, 0.0f, 0.0f);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    CHECK_NEAR(p.squeeze, 0.0, 1e-6);
    CHECK_NEAR(handClosed(&p), 0.0, 1e-6);
    CHECK_NEAR(handPointing(&p), 0.0, 1e-6);

    // The index on the trigger rests there; where the controller cannot
    // tell, it rests between
    CHECK_NEAR(target(0.0f, 0.0f, 1, 0, 0).index, HAND_INDEX_ON_TRIGGER, 1e-6);
    CHECK_NEAR(target(0.0f, 0.0f, HAND_TOUCH_UNKNOWN, 0, 0).index, HAND_INDEX_UNKNOWN, 1e-6);
    CHECK(HAND_INDEX_LIFTED < HAND_INDEX_UNKNOWN && HAND_INDEX_UNKNOWN < HAND_INDEX_ON_TRIGGER);

    // The trigger curls the index the rest of the way, from wherever it lay,
    // and a pull puts it on the trigger whatever the sensor says
    CHECK_NEAR(target(1.0f, 0.0f, 1, 0, 0).index, 1.0, 1e-6);
    CHECK_NEAR(target(1.0f, 0.0f, 0, 0, 0).index, 1.0, 1e-6);
    CHECK_NEAR(target(0.5f, 0.0f, 1, 0, 0).index,
               HAND_INDEX_ON_TRIGGER + 0.5f * (1.0f - HAND_INDEX_ON_TRIGGER), 1e-6);
    CHECK_NEAR(target(0.5f, 0.0f, 0, 0, 0).index,
               HAND_INDEX_ON_TRIGGER + 0.5f * (1.0f - HAND_INDEX_ON_TRIGGER), 1e-6);
    // Under the floor a trigger is noise and moves nothing
    CHECK_NEAR(target(HAND_TRIGGER_FLOOR * 0.5f, 0.0f, 0, 0, 0).index, HAND_INDEX_LIFTED, 1e-6);
    // More of the trigger is never less of a curl
    float last = -1.0f;
    for (int i = 0; i <= 20; i++) {
        float c = target((float)i / 20.0f, 0.0f, HAND_TOUCH_UNKNOWN, 0, 0).index;
        CHECK(c >= last - 1e-6f);
        last = c;
    }
    // The trigger moves the index alone
    p = target(1.0f, 0.0f, 1, 1, 0);
    CHECK_NEAR(p.middle + p.ring + p.pinky, 0.0, 1e-6);

    // The grip is the middle, ring and little fingers': it closes them round
    // the handle as far as it is pressed, the middle leading and the little
    // finger last, all three closed at the end of its travel, where it
    // squeezes them
    p = target(0.0f, 1.0f, 0, 0, 0);
    CHECK_NEAR(p.middle, 1.0, 1e-6);
    CHECK_NEAR(p.ring, 1.0, 1e-6);
    CHECK_NEAR(p.pinky, 1.0, 1e-6);
    CHECK_NEAR(p.squeeze, 1.0, 1e-6);
    CHECK_NEAR(handClosed(&p), 1.0, 1e-6);
    float lastMiddle = 0.0f, lastRing = 0.0f, lastPinky = 0.0f;
    for (int i = 1; i < 20; i++) {
        HandPose g = target(0.0f, (float)i / 20.0f, 0, 0, 0);
        CHECK(g.middle >= g.ring && g.ring >= g.pinky);
        CHECK(g.middle >= lastMiddle && g.ring >= lastRing && g.pinky >= lastPinky);
        CHECK(g.middle < 1.0f || i >= 17);
        lastMiddle = g.middle;
        lastRing = g.ring;
        lastPinky = g.pinky;
        // It moves nothing else
        CHECK_NEAR(g.index, HAND_INDEX_LIFTED, 1e-6);
        CHECK_NEAR(thumbDown(&g), 0.0, 1e-6);
    }
    p = target(0.0f, 0.5f, 0, 0, 0);
    CHECK(p.middle > p.ring + 0.03f && p.ring > p.pinky + 0.03f);
    CHECK(p.pinky > 0.3f);
    // A touch of grip starts the middle before the little finger
    p = target(0.0f, 0.08f, 0, 0, 0);
    CHECK(p.middle > 0.05f);
    CHECK_NEAR(p.pinky, 0.0, 1e-6);
    CHECK_NEAR(target(0.0f, 0.85f, 0, 0, 0).squeeze, 0.0, 1e-6);
    CHECK(target(0.0f, 0.95f, 0, 0, 0).squeeze > 0.0f);

    // Pointing: grip closed, index off the trigger
    p = target(0.0f, 1.0f, 0, 1, 0);
    CHECK_NEAR(p.index, 0.0, 1e-6);
    CHECK_NEAR(p.middle, 1.0, 1e-6);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    CHECK_NEAR(handPointing(&p), 1.0, 1e-6);

    // The thumb goes down on the spot it is on, each its own: felt there, or
    // pressing what is there, felt or not. Pressing one wins over touching
    // another, as a thumb slid across to press it.
    for (int s = 0; s < HAND_SPOTS; s++) {
        float want[HAND_SPOTS] = { 0.0f, 0.0f, 0.0f };
        want[s] = 1.0f;
        HandInput in = onSpot(0.0f, 0.0f, s);
        p = targetOf(in);
        checkThumbOn(&p, want[0], want[1], want[2]);
        HandInput pressed = inputOf(0.0f, 0.0f, 1, HAND_TOUCH_UNKNOWN, 0);
        pressed.thumbPress[s] = 1;
        p = targetOf(pressed);
        checkThumbOn(&p, want[0], want[1], want[2]);
        HandInput slid = onSpot(0.0f, 0.0f, (s + 1) % HAND_SPOTS);
        slid.thumbPress[s] = 1;
        p = targetOf(slid);
        checkThumbOn(&p, want[0], want[1], want[2]);
    }
    // Each control the thumb presses has its spot: the stick pushed or
    // clicked, A or X, B or Y. The left menu button, with no pose of its own,
    // puts it on the stick and never on X.
    int press[HAND_SPOTS];
    handThumbPresses(0, 0, 0, 0, press);
    CHECK(press[HAND_SPOT_STICK] == 0 && press[HAND_SPOT_LOWER] == 0 && press[HAND_SPOT_UPPER] == 0);
    handThumbPresses(1, 0, 0, 0, press);
    CHECK(press[HAND_SPOT_STICK] == 1 && press[HAND_SPOT_LOWER] == 0 && press[HAND_SPOT_UPPER] == 0);
    handThumbPresses(0, 1, 0, 0, press);
    CHECK(press[HAND_SPOT_STICK] == 0 && press[HAND_SPOT_LOWER] == 1 && press[HAND_SPOT_UPPER] == 0);
    handThumbPresses(0, 0, 1, 0, press);
    CHECK(press[HAND_SPOT_STICK] == 0 && press[HAND_SPOT_LOWER] == 0 && press[HAND_SPOT_UPPER] == 1);
    handThumbPresses(0, 0, 0, 1, press);
    CHECK(press[HAND_SPOT_STICK] == 1 && press[HAND_SPOT_LOWER] == 0 && press[HAND_SPOT_UPPER] == 0);
    // Truth is truth, whatever value the action read gave
    handThumbPresses(0, 7, 0, 0, press);
    CHECK(press[HAND_SPOT_LOWER] == 1);
    // The menu pressed with nothing felt: the thumb on the stick, so a pull
    // meanwhile clicks rather than pinches
    HandInput menu = inputOf(1.0f, 0.0f, 1, 0, 0);
    handThumbPresses(0, 0, 0, 1, menu.thumbPress);
    p = targetOf(menu);
    checkThumbOn(&p, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);

    // Lying across two, or all three, it is shared between them, never more
    // than one in all
    HandInput across = onSpot(0.0f, 0.0f, HAND_SPOT_STICK);
    across.thumbTouch[HAND_SPOT_LOWER] = 1;
    p = targetOf(across);
    checkThumbOn(&p, 0.5f, 0.5f, 0.0f);
    across.thumbTouch[HAND_SPOT_UPPER] = 1;
    p = targetOf(across);
    checkThumbOn(&p, 1.0f / 3.0f, 1.0f / 3.0f, 1.0f / 3.0f);
    CHECK(thumbDown(&p) <= 1.0f + 1e-6f);
    // Where any of the sensors cannot tell, it hovers most of the way down
    // over the stick
    p = target(0.0f, 0.0f, 0, HAND_TOUCH_UNKNOWN, 0);
    checkThumbOn(&p, HAND_THUMB_UNKNOWN, 0.0f, 0.0f);
    HandInput oneUnknown = inputOf(0.0f, 0.0f, 1, 0, 0);
    oneUnknown.thumbTouch[HAND_SPOT_UPPER] = HAND_TOUCH_UNKNOWN;
    p = targetOf(oneUnknown);
    checkThumbOn(&p, HAND_THUMB_UNKNOWN, 0.0f, 0.0f);

    // The trigger is the pointer's click. Pulled with the thumb on the stick
    // or a button, it clicks and the thumb stays where it is: no pinch.
    p = target(1.0f, 0.0f, 1, 1, 0);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    checkThumbOn(&p, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(p.index, 1.0, 1e-6);
    for (int s = 0; s < HAND_SPOTS; s++) {
        CHECK_NEAR(targetOf(onSpot(1.0f, 0.0f, s)).pinch, 0.0, 1e-6);
        // Nor with the thumb pressing what is there, felt there or not
        HandInput pressed = inputOf(1.0f, 0.0f, 1, 0, 0);
        pressed.thumbPress[s] = 1;
        CHECK_NEAR(targetOf(pressed).pinch, 0.0, 1e-6);
        pressed.thumbTouch[s] = HAND_TOUCH_UNKNOWN;
        CHECK_NEAR(targetOf(pressed).pinch, 0.0, 1e-6);
    }
    // And where anything cannot feel the thumb it is never taken as free
    CHECK_NEAR(target(1.0f, 0.0f, 1, HAND_TOUCH_UNKNOWN, 0).pinch, 0.0, 1e-6);
    CHECK_NEAR(target(1.0f, 0.0f, HAND_TOUCH_UNKNOWN, HAND_TOUCH_UNKNOWN, 0).pinch, 0.0, 1e-6);
    oneUnknown.trigger = 1.0f;
    CHECK_NEAR(targetOf(oneUnknown).pinch, 0.0, 1e-6);
    // Pulled with the thumb felt off everything it works: a pinch, as far as
    // the pull goes. Closing the grip as well turns it into a fist, thumb up.
    CHECK_NEAR(target(1.0f, 0.0f, 1, 0, 0).pinch, 1.0, 1e-6);
    CHECK_NEAR(target(0.5f, 0.0f, 1, 0, 0).pinch, 0.5, 1e-6);
    CHECK_NEAR(target(1.0f, 1.0f, 1, 0, 0).pinch, 0.0, 1e-6);
    CHECK_NEAR(target(0.0f, 0.0f, 1, 0, 0).pinch, 0.0, 1e-6);
    // A thumb on a thumb rest is down on the face, drawn on the lower button
    // beside it, yet free of the controls, so a pull pinches
    HandInput onRest = inputOf(0.0f, 0.0f, 1, 0, 0);
    onRest.thumbrestTouch = 1;
    p = targetOf(onRest);
    checkThumbOn(&p, 0.0f, 1.0f, 0.0f);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    onRest.trigger = 1.0f;
    CHECK_NEAR(targetOf(onRest).pinch, 1.0, 1e-6);
    // On the rest and the stick at once, the stick wins
    onRest.thumbTouch[HAND_SPOT_STICK] = 1;
    p = targetOf(onRest);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    checkThumbOn(&p, 1.0f, 0.0f, 0.0f);
    // A rest that cannot feel, or feels nothing, changes nothing
    HandInput noRest = inputOf(1.0f, 0.0f, 1, 1, 0);
    noRest.thumbrestTouch = 0;
    p = targetOf(noRest);
    CHECK_NEAR(p.pinch, 0.0, 1e-6);
    checkThumbOn(&p, 1.0f, 0.0f, 0.0f);
    noRest.thumbTouch[HAND_SPOT_STICK] = 0;
    p = targetOf(noRest);
    checkThumbOn(&p, 0.0f, 0.0f, 0.0f);

    // Out of range values are clamped, never pass through
    p = target(1.7f, -0.3f, 1, 1, 0);
    CHECK_NEAR(p.index, 1.0, 1e-6);
    CHECK_NEAR(p.middle, 0.0, 1e-6);
    CHECK_NEAR(p.pinky, 0.0, 1e-6);
    p = target(-1.0f, 2.0f, 0, 0, 0);
    CHECK_NEAR(p.index, HAND_INDEX_LIFTED, 1e-6);
    CHECK_NEAR(p.middle, 1.0, 1e-6);
    CHECK_NEAR(p.pinky, 1.0, 1e-6);
}

static float poseField(const HandPose* p, int i) {
    const float* f = &p->index;
    return f[i];
}

static void testFilter(void) {
    CHECK(sizeof(HandPose) == HAND_POSE_FIELDS * sizeof(float));
    HandPose open = target(0.0f, 0.0f, 0, 0, 0);
    HandPose fist = target(1.0f, 1.0f, 1, 1, 0);

    // The first step after a clear lands on the target, whatever the dt
    HandPoseFilter f;
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &fist, 0.0f);
    CHECK(f.valid);
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK_NEAR(poseField(&f.pose, i), poseField(&fist, i), 1e-6);
    }

    // One time constant covers 1 - 1/e of the way
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &open, 0.0f);
    handPoseFilterStep(&f, &fist, HAND_TAU_FINGER_S);
    float want = open.middle + (fist.middle - open.middle) * (1.0f - expf(-1.0f));
    CHECK_NEAR(f.pose.middle, want, 1e-5);

    // No time, a negative one or not a number moves nothing
    HandPose before = f.pose;
    handPoseFilterStep(&f, &open, 0.0f);
    handPoseFilterStep(&f, &open, -0.5f);
    handPoseFilterStep(&f, &open, NAN);
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK_NEAR(poseField(&f.pose, i), poseField(&before, i), 1e-7);
    }

    // A long hitch counts as HAND_DT_MAX_S, so a hand back from a gap eases
    // the last of the way rather than jumping all of it
    HandPoseFilter a, b;
    memset(&a, 0, sizeof(a));
    memset(&b, 0, sizeof(b));
    handPoseFilterStep(&a, &open, 0.0f);
    handPoseFilterStep(&b, &open, 0.0f);
    handPoseFilterStep(&a, &fist, 5.0f);
    handPoseFilterStep(&b, &fist, HAND_DT_MAX_S);
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK_NEAR(poseField(&a.pose, i), poseField(&b.pose, i), 1e-6);
    }

    // At 90 Hz it settles inside a third of a second, never overshooting
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &open, 0.0f);
    float prev = f.pose.middle;
    for (int k = 0; k < 30; k++) {
        handPoseFilterStep(&f, &fist, 1.0f / 90.0f);
        CHECK(f.pose.middle >= prev - 1e-7f);
        CHECK(f.pose.middle <= fist.middle + 1e-6f);
        prev = f.pose.middle;
    }
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK_NEAR(poseField(&f.pose, i), poseField(&fist, i), 0.03);
    }
    // A binary touch never snaps: one frame moves the thumb only part way
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &open, 0.0f);
    HandPose down = open;
    down.thumbOn[HAND_SPOT_STICK] = 1.0f;
    handPoseFilterStep(&f, &down, 1.0f / 90.0f);
    CHECK(f.pose.thumbOn[HAND_SPOT_STICK] > 0.05f && f.pose.thumbOn[HAND_SPOT_STICK] < 0.3f);

    // Sliding from the stick to a button, the weights between them never
    // come to more than one, and it gets there
    HandPose onStick = targetOf(onSpot(0.0f, 0.0f, HAND_SPOT_STICK));
    HandPose onUpper = targetOf(onSpot(0.0f, 0.0f, HAND_SPOT_UPPER));
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &onStick, 0.0f);
    for (int k = 0; k < 40; k++) {
        handPoseFilterStep(&f, &onUpper, 1.0f / 90.0f);
        CHECK(thumbDown(&f.pose) <= 1.0f + 1e-5f);
    }
    CHECK(f.pose.thumbOn[HAND_SPOT_UPPER] > 0.97f);

    // Within 1e-6 of its target a weight lands on it exactly, rather than
    // creeping on for ever; further off it only moves part of the way
    HandPose near = fist;
    near.middle = fist.middle - 5e-7f;
    near.thumbOn[HAND_SPOT_STICK] = fist.thumbOn[HAND_SPOT_STICK] + 9e-7f;
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &near, 0.0f);
    handPoseFilterStep(&f, &fist, 1.0f / 90.0f);
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK(poseField(&f.pose, i) == poseField(&fist, i));
    }
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &open, 0.0f);
    handPoseFilterStep(&f, &fist, 1.0f / 90.0f);
    CHECK(f.pose.middle != fist.middle);
    // Held, every weight comes to rest on its target exactly
    for (int k = 0; k < 2 * 90; k++) {
        handPoseFilterStep(&f, &fist, 1.0f / 90.0f);
    }
    for (int i = 0; i < HAND_POSE_FIELDS; i++) {
        CHECK(poseField(&f.pose, i) == poseField(&fist, i));
    }
    // And sliding between spots the weights still never come to more than
    // one, snapping included
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &onStick, 0.0f);
    for (int k = 0; k < 3 * 90; k++) {
        handPoseFilterStep(&f, &onUpper, 1.0f / 90.0f);
        CHECK(thumbDown(&f.pose) <= 1.0f + 2e-6f);
    }
    CHECK(f.pose.thumbOn[HAND_SPOT_UPPER] == 1.0f && f.pose.thumbOn[HAND_SPOT_STICK] == 0.0f);

    // The grip's three close one after another: the first frame of a full
    // grip takes the middle furthest and the little finger least
    memset(&f, 0, sizeof(f));
    handPoseFilterStep(&f, &open, 0.0f);
    HandPose grip = target(0.0f, 1.0f, 0, 0, 0);
    handPoseFilterStep(&f, &grip, 1.0f / 90.0f);
    CHECK(f.pose.middle > f.pose.ring + 0.01f && f.pose.ring > f.pose.pinky + 0.01f);
    CHECK(HAND_TAU_FINGER_S < HAND_TAU_RING_S && HAND_TAU_RING_S < HAND_TAU_PINKY_S);
}

// --- matrices -------------------------------------------------------------

static Vec3 point(const float* m, Vec3 p) {
    Vec3 o = { m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12], m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13],
               m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14] };
    return o;
}

static Vec3 column(const float* m, int c) {
    Vec3 o = { m[c * 4], m[c * 4 + 1], m[c * 4 + 2] };
    return o;
}

static float det3(const float* m) {
    return vecDot(column(m, 0), vecCross(column(m, 1), column(m, 2)));
}

// The 3x3 a turn, or a turn and a mirror: unit columns at right angles
static int orthonormal(const float* m, float tol) {
    for (int a = 0; a < 3; a++) {
        if (fabsf(vecDot(column(m, a), column(m, a)) - 1.0f) > tol) {
            return 0;
        }
        for (int b = a + 1; b < 3; b++) {
            if (fabsf(vecDot(column(m, a), column(m, b))) > tol) {
                return 0;
            }
        }
    }
    return 1;
}

static float dist(Vec3 a, Vec3 b) {
    Vec3 d = vecSub(a, b);
    return sqrtf(vecDot(d, d));
}

static float angleBetween(Vec3 a, Vec3 b) {
    float c = vecDot(vecNorm(a), vecNorm(b));
    c = c > 1.0f ? 1.0f : (c < -1.0f ? -1.0f : c);
    return acosf(c);
}

static void posed(const HandPose* pose, float world[HAND_BONE_COUNT][16]) {
    HandAngles a;
    handPoseAngles(pose, &a);
    handPoseBones(&a, world);
}

static void testSkeleton(void) {
    // Few enough bones for a uniform array in any GLES 3 vertex shader
    CHECK(HAND_BONE_COUNT <= 20);
    // A parent always comes before its child, so one pass in order poses all
    CHECK(handBoneParent(HAND_BONE_WRIST) == -1);
    for (int b = 1; b < HAND_BONE_COUNT; b++) {
        int parent = handBoneParent(b);
        CHECK(parent >= 0 && parent < b);
        CHECK(handBoneLength(b) > 0.015f && handBoneLength(b) < 0.05f);
    }
    for (int f = 0; f < HAND_FINGERS; f++) {
        CHECK(handBoneParent(HAND_BONE(f, 0)) == HAND_BONE_WRIST);
        CHECK(handBoneParent(HAND_BONE(f, 2)) == HAND_BONE(f, 1));
    }
    CHECK(handBoneParent(HAND_BONE_COUNT) == -1);
    CHECK(handBoneLength(HAND_BONE_WRIST) == 0.0f);

    // Unposed, every bone is at rest and moves its vertices by nothing
    HandAngles zero;
    memset(&zero, 0, sizeof(zero));
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];
    handPoseBones(&zero, world);
    handSkinMatrices(world, skin);
    for (int b = 0; b < HAND_BONE_COUNT; b++) {
        float rest[16];
        handRestFrame(b, rest);
        CHECK(orthonormal(rest, 1e-5f));
        CHECK_NEAR(det3(rest), 1.0, 1e-5);
        for (int k = 0; k < 16; k++) {
            CHECK_NEAR(world[b][k], rest[k], 1e-6);
            CHECK_NEAR(skin[b][k], (k % 5 == 0) ? 1.0 : 0.0, 1e-6);
        }
    }

    // Posed, every bone is still a turn, a child's joint stays at the end of
    // its parent, and a joint bent toward the palm takes the tip toward it
    HandPose fist = target(1.0f, 1.0f, 1, 1, 0);
    HandPoseFilter filter = { 0 };
    handPoseFilterStep(&filter, &fist, 0.0f);
    posed(&filter.pose, world);
    for (int b = 0; b < HAND_BONE_COUNT; b++) {
        CHECK(orthonormal(world[b], 1e-4f));
        CHECK_NEAR(det3(world[b]), 1.0, 1e-4);
        int parent = handBoneParent(b);
        if (parent > HAND_BONE_WRIST) {
            Vec3 end = point(world[parent], (Vec3){ 0.0f, handBoneLength(parent), 0.0f });
            CHECK_NEAR(dist(end, column(world[b], 3)), 0.0, 1e-5);
        }
    }
    // Against the hand laid out straight, no joint bent at all
    float open[HAND_BONE_COUNT][16];
    handPoseBones(&zero, open);
    for (int f = HAND_INDEX; f < HAND_FINGERS; f++) {
        // Curled, a finger's tip comes back down the hand and under the palm
        // (-z in hand space)
        CHECK(handFingerTip(world, f).y < handFingerTip(open, f).y - 0.04f);
        CHECK(handFingerTip(world, f).z < handFingerTip(open, f).z);
    }
    // At rest with nothing pressed the hand is open and relaxed: each finger
    // a little bent, never ruler straight, and nowhere near round the handle,
    // where the grip closes the three it works
    float rest[HAND_BONE_COUNT][16], gripped[HAND_BONE_COUNT][16];
    HandPose idle = target(0.0f, 0.0f, 0, 0, 0);
    HandPose grip = target(0.0f, 1.0f, 0, 0, 0);
    posed(&idle, rest);
    posed(&grip, gripped);
    for (int f = HAND_INDEX; f <= HAND_PINKY; f++) {
        float drop = handFingerTip(open, f).y - handFingerTip(rest, f).y;
        CHECK(drop > 0.002f && drop < 0.03f);
        CHECK(handFingerTip(rest, f).z < handFingerTip(open, f).z - 0.01f);
        if (f >= HAND_MIDDLE) {
            CHECK(handFingerTip(gripped, f).y < handFingerTip(rest, f).y - 0.06f);
        }
    }
    // Curled a little more toward the little finger, as a hand at rest is
    HandAngles idleAngles;
    handPoseAngles(&idle, &idleAngles);
    float lastBend = 0.0f;
    for (int f = HAND_MIDDLE; f <= HAND_PINKY; f++) {
        float bend = 0.0f;
        for (int j = 0; j < 3; j++) {
            bend += idleAngles.flex[HAND_BONE(f, j)];
        }
        CHECK(bend > lastBend);
        lastBend = bend;
    }

    // Grip and trigger both closed is a fist: the index's knuckle well bent,
    // not held out straight off the palm
    HandAngles fistAngles;
    handPoseAngles(&fist, &fistAngles);
    float knuckle = fistAngles.flex[HAND_BONE(HAND_INDEX, 0)];
    CHECK(knuckle >= 0.6f && knuckle <= 0.8f);
}

static void testSkinning(void) {
    // A point on a bone, skinned by that bone, goes where the bone takes it:
    // the tip of each finger, rigidly carried, is where handFingerTip says
    HandPose pinch = target(1.0f, 0.0f, 1, 0, 0);
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];
    posed(&pinch, world);
    handSkinMatrices(world, skin);
    for (int f = 0; f < HAND_FINGERS; f++) {
        int bone = HAND_BONE(f, 2);
        float rest[16];
        handRestFrame(bone, rest);
        Vec3 restTip = point(rest, (Vec3){ 0.0f, handBoneLength(bone), 0.0f });
        float v[HAND_VERTEX_FLOATS] = { restTip.x, restTip.y, restTip.z, 0.0f, 1.0f, 0.0f,
                                        (float)bone, (float)bone, 1.0f, 1.0f };
        Vec3 p, n;
        handSkinVertex(v, skin, &p, &n);
        CHECK_NEAR(dist(p, handFingerTip(world, f)), 0.0, 1e-5);
        CHECK_NEAR(vecDot(n, n), 1.0, 1e-5);
    }
    // Two bones blended by weight: the halfway point of the two placements
    float v[HAND_VERTEX_FLOATS] = { -0.03f, 0.12f, 0.0f, 0.0f, 0.0f, 1.0f,
                                    (float)HAND_BONE(HAND_INDEX, 1), (float)HAND_BONE(HAND_INDEX, 0),
                                    0.25f, 1.0f };
    Vec3 p, n;
    handSkinVertex(v, skin, &p, &n);
    Vec3 p0 = point(skin[HAND_BONE(HAND_INDEX, 1)], (Vec3){ v[0], v[1], v[2] });
    Vec3 p1 = point(skin[HAND_BONE(HAND_INDEX, 0)], (Vec3){ v[0], v[1], v[2] });
    Vec3 mix = { 0.25f * p0.x + 0.75f * p1.x, 0.25f * p0.y + 0.75f * p1.y, 0.25f * p0.z + 0.75f * p1.z };
    CHECK_NEAR(dist(p, mix), 0.0, 1e-6);
    CHECK_NEAR(vecDot(n, n), 1.0, 1e-5);
    // A bone index out of range falls back to the palm rather than reading
    // past the array
    float bad[HAND_VERTEX_FLOATS] = { 0.01f, 0.02f, 0.0f, 0.0f, 0.0f, 1.0f, 99.0f, -3.0f, 1.0f, 1.0f };
    handSkinVertex(bad, skin, &p, &n);
    CHECK_NEAR(dist(p, point(skin[HAND_BONE_WRIST], (Vec3){ 0.01f, 0.02f, 0.0f })), 0.0, 1e-6);
}

static float meshV[HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS];
static uint16_t meshI[HAND_MESH_INDICES_MAX];
static int activeNv;
static int activeNi;

#define HAND_MESH_ASSET "../../main/assets/models/hand.mesh"

static unsigned char* readAssetBytes(const char* path, size_t* outSize) {
    *outSize = 0;
    FILE* f = fopen(path, "rb");
    if (f == NULL) {
        return NULL;
    }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) {
        fclose(f);
        return NULL;
    }
    unsigned char* buf = malloc((size_t)sz);
    if (buf == NULL || fread(buf, 1, (size_t)sz, f) != (size_t)sz) {
        free(buf);
        fclose(f);
        return NULL;
    }
    fclose(f);
    *outSize = (size_t)sz;
    return buf;
}

static int loadHandAsset(const char** outReason) {
    size_t size = 0;
    unsigned char* data = readAssetBytes(HAND_MESH_ASSET, &size);
    if (data == NULL) {
        if (outReason != NULL) {
            *outReason = "cannot open file";
        }
        activeNv = 0;
        activeNi = 0;
        return 0;
    }
    int ok = handMeshParse(data, size, meshV, HAND_MESH_VERTS_MAX,
                           meshI, HAND_MESH_INDICES_MAX,
                           &activeNv, &activeNi, outReason);
    free(data);
    return ok;
}

static int loadBuiltInMesh(void) {
    return handMeshBuild(meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                         &activeNv, &activeNi);
}

static int compareEdges(const void* a, const void* b) {
    uint32_t x = *(const uint32_t*)a, y = *(const uint32_t*)b;
    return x < y ? -1 : (x > y);
}

// How many of the mesh's edges have no triangle running back along them,
// once corners at the same place are taken as one: none, for a closed skin
static int openEdges(int nv, int ni) {
    static int same[HAND_MESH_VERTS_MAX];
    static uint32_t edges[HAND_MESH_INDICES_MAX];
    for (int i = 0; i < nv; i++) {
        same[i] = i;
        const float* a = meshV + (size_t)i * HAND_VERTEX_FLOATS;
        for (int j = 0; j < i; j++) {
            const float* b = meshV + (size_t)j * HAND_VERTEX_FLOATS;
            float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
            if (dx * dx + dy * dy + dz * dz < 1e-12f) {
                same[i] = same[j];
                break;
            }
        }
    }
    int ne = 0;
    for (int t = 0; t + 2 < ni; t += 3) {
        for (int e = 0; e < 3; e++) {
            uint32_t from = (uint32_t)same[meshI[t + e]], to = (uint32_t)same[meshI[t + (e + 1) % 3]];
            edges[ne++] = from << 16 | to;
        }
    }
    qsort(edges, (size_t)ne, sizeof(uint32_t), compareEdges);
    int open = 0;
    for (int k = 0; k < ne; k++) {
        uint32_t back = (edges[k] & 0xFFFFu) << 16 | edges[k] >> 16;
        open += bsearch(&back, edges, (size_t)ne, sizeof(uint32_t), compareEdges) == NULL;
    }
    return open;
}

static void checkMeshGeometry(int nv, int ni, int maxVerts, int maxTris) {
    CHECK(nv > 500 && nv <= maxVerts);
    CHECK(ni % 3 == 0 && ni / 3 <= maxTris);
    int badIndex = 0, badBone = 0, badNormal = 0, badRange = 0;
    float lo[3] = { 1, 1, 1 }, hi[3] = { -1, -1, -1 };
    for (int i = 0; i < ni; i++) {
        badIndex += meshI[i] >= nv;
    }
    for (int i = 0; i < nv; i++) {
        const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
        for (int k = 6; k <= 7; k++) {
            badBone += !(v[k] >= 0.0f && v[k] < HAND_BONE_COUNT && v[k] == floorf(v[k]));
        }
        badRange += !(v[8] >= 0.0f && v[8] <= 1.0f && v[9] >= 0.0f && v[9] <= 1.0f);
        badNormal += fabsf(v[3] * v[3] + v[4] * v[4] + v[5] * v[5] - 1.0f) > 1e-4f;
        for (int k = 0; k < 3; k++) {
            lo[k] = fminf(lo[k], v[k]);
            hi[k] = fmaxf(hi[k], v[k]);
        }
    }
    CHECK(badIndex == 0);
    CHECK(badBone == 0);
    CHECK(badRange == 0);
    CHECK(badNormal == 0);
    // A real hand's size: about 19 cm from the wrist's fade to the middle
    // finger's tip, under 14 cm across with the thumb out, a few deep
    CHECK(hi[1] > 0.17f && hi[1] < 0.21f);
    CHECK(hi[0] - lo[0] > 0.07f && hi[0] - lo[0] < 0.14f);
    CHECK(hi[2] - lo[2] > 0.03f && hi[2] - lo[2] < 0.07f);

    // Every triangle winds counter clockwise seen from outside, so back face
    // culling keeps the outside: its face agrees with its corners' normals
    int wrong = 0, faces = 0;
    for (int i = 0; i + 2 < ni; i += 3) {
        const float* a = meshV + (size_t)meshI[i] * HAND_VERTEX_FLOATS;
        const float* b = meshV + (size_t)meshI[i + 1] * HAND_VERTEX_FLOATS;
        const float* c = meshV + (size_t)meshI[i + 2] * HAND_VERTEX_FLOATS;
        Vec3 pa = { a[0], a[1], a[2] }, pb = { b[0], b[1], b[2] }, pc = { c[0], c[1], c[2] };
        Vec3 face = vecCross(vecSub(pb, pa), vecSub(pc, pa));
        if (vecDot(face, face) < 1e-14f) {
            continue;
        }
        Vec3 n = { a[3] + b[3] + c[3], a[4] + b[4] + c[4], a[5] + b[5] + c[5] };
        faces++;
        wrong += vecDot(face, n) <= 0.0f;
    }
    CHECK(faces > 1000);
    CHECK(wrong == 0);
    // And it is closed all over, the base of the palm as well, so nowhere
    // shows the inside of the skin or lets the film through a gap
    CHECK(openEdges(nv, ni) == 0);

    // The wrist fades out at its far end, and the hand is solid elsewhere
    int faded = 0, solid = 0, belowCut = 0;
    for (int i = 0; i < nv; i++) {
        const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
        faded += v[9] < 0.01f;
        solid += v[9] > 0.99f;
        belowCut += v[9] < HAND_DEPTH_ALPHA_CUT;
        if (v[9] < 0.99f) {
            CHECK(v[1] < 0.0f);
        }
    }
    CHECK(faded > 0);
    CHECK(solid > nv * 3 / 4);
    CHECK(belowCut > 0 && belowCut < nv / 8);
}

static void testMesh(void) {
    int nv = 0, ni = 0;
    CHECK(handMeshBuild(meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX, &nv, &ni));
    checkMeshGeometry(nv, ni, 2400, 4000);

    // Arrays too small are refused, never overrun
    CHECK(!handMeshBuild(meshV, 100, meshI, HAND_MESH_INDICES_MAX, &nv, &ni));
    CHECK(nv == 0 && ni == 0);
    CHECK(!handMeshBuild(meshV, HAND_MESH_VERTS_MAX, meshI, 300, &nv, &ni));
}

static void putLe16(unsigned char* p, uint16_t v) {
    p[0] = (unsigned char)(v & 0xffu);
    p[1] = (unsigned char)(v >> 8);
}

static void putLe32(unsigned char* p, uint32_t v) {
    p[0] = (unsigned char)(v & 0xffu);
    p[1] = (unsigned char)((v >> 8) & 0xffu);
    p[2] = (unsigned char)((v >> 16) & 0xffu);
    p[3] = (unsigned char)((v >> 24) & 0xffu);
}

static void putLeF32(unsigned char* p, float f) {
    uint32_t u;
    memcpy(&u, &f, sizeof(u));
    putLe32(p, u);
}

static void checkAssetSkeletonAlignment(int nv) {
    // Every hand.mesh vertex must lie tightly around its primary bone's rest
    // segment both radially and axially (ly/len in [-0.08, 1.08]), catching
    // both radial and axial skeleton drift independently of skeletonHash.
    int bad = 0;
    for (int i = 0; i < nv; i++) {
        const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
        int b0 = (int)v[6];
        if (b0 == HAND_BONE_WRIST) {
            if (v[0] < -0.050f || v[0] > 0.050f || v[1] < -0.050f || v[1] > 0.105f
                    || v[2] < -0.030f || v[2] > 0.030f) {
                bad++;
            }
            continue;
        }
        float rf[16];
        handRestFrame(b0, rf);
        float len = handBoneLength(b0);
        Vec3 d = { v[0] - rf[12], v[1] - rf[13], v[2] - rf[14] };
        float lx = d.x * rf[0] + d.y * rf[1] + d.z * rf[2];
        float ly = d.x * rf[4] + d.y * rf[5] + d.z * rf[6];
        float lz = d.x * rf[8] + d.y * rf[9] + d.z * rf[10];
        float u = ly / len;
        if (u < -0.08f || u > 1.08f) {
            bad++;
            continue;
        }
        float rad = sqrtf(lx * lx + lz * lz);
        // Thumb metacarpal carries the broad thenar/purlicue bridge (~17 mm);
        // all 14 phalanges sit tightly around their rest bone axis (<= 12 mm).
        float radLimit = (b0 == HAND_BONE(HAND_THUMB, 0)) ? 0.020f : 0.012f;
        if (rad > radLimit) {
            bad++;
        }
    }
    CHECK(bad == 0);
}

static void testHandAsset(void) {
    const char* reason = NULL;
    CHECK(loadHandAsset(&reason));
    if (activeNv > 0) {
        checkMeshGeometry(activeNv, activeNi, 4000, 8000);
        checkAssetSkeletonAlignment(activeNv);
    }

    // Strict validation tests: every malformed input must be rejected cleanly
    size_t size = 0;
    unsigned char* raw = readAssetBytes(HAND_MESH_ASSET, &size);
    CHECK(raw != NULL && size > HAND_MESH_HEADER_BYTES);
    if (raw == NULL) {
        return;
    }
    int nv = 0, ni = 0;
    // NULL / empty / truncated
    CHECK(!handMeshParse(NULL, 0, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                         &nv, &ni, &reason) && reason != NULL);
    CHECK(!handMeshParse(raw, 10, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                         &nv, &ni, &reason) && reason != NULL);
    CHECK(!handMeshParse(raw, size - 2, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                         &nv, &ni, &reason) && reason != NULL);

    // Output buffers too small
    CHECK(!handMeshParse(raw, size, meshV, 100, meshI, HAND_MESH_INDICES_MAX,
                         &nv, &ni, &reason) && nv == 0 && ni == 0);
    CHECK(!handMeshParse(raw, size, meshV, HAND_MESH_VERTS_MAX, meshI, 300,
                         &nv, &ni, &reason) && nv == 0 && ni == 0);

    // Mutate header & vertex fields on copies
    unsigned char* bad = malloc(size);
    CHECK(bad != NULL);
    if (bad != NULL) {
        // Bad magic
        memcpy(bad, raw, size);
        bad[0] = 'X';
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Bad version
        memcpy(bad, raw, size);
        putLe32(bad + 4, 99u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Bad bone count
        memcpy(bad, raw, size);
        putLe32(bad + 16, 12u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Tampered skeleton hash (rest skeleton drift)
        memcpy(bad, raw, size);
        putLe32(bad + 20, handSkeletonHash() ^ 1u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Bone index >= 16
        memcpy(bad, raw, size);
        bad[HAND_MESH_HEADER_BYTES + 24] = HAND_BONE_COUNT;
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Non-zero reserved field
        memcpy(bad, raw, size);
        putLe16(bad + HAND_MESH_HEADER_BYTES + 26, 1u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Weights do not sum to 1
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 28, 0.3f);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 32, 0.3f);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Bad normal (zero)
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 12, 0.0f);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 16, 0.0f);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 20, 0.0f);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Non-finite position
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 0, NAN);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Position magnitude > 0.3 m (single axis and diagonal)
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 0, 0.35f);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 0, 0.20f);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 4, 0.20f);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 8, 0.20f);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Alpha out of range
        memcpy(bad, raw, size);
        putLeF32(bad + HAND_MESH_HEADER_BYTES + 36, 1.5f);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Header count tampering: indexCount % 3 != 0 (matching size and original size)
        memcpy(bad, raw, size);
        putLe32(bad + 12, (uint32_t)activeNi - 1u);
        CHECK(!handMeshParse(bad, size - 2, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Header count tampering: vertexCount = 0xFFFFFFFF / 0, indexCount = 0xFFFFFFFF / 0
        memcpy(bad, raw, size);
        putLe32(bad + 8, 0xFFFFFFFFu);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        memcpy(bad, raw, size);
        putLe32(bad + 8, 0u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        memcpy(bad, raw, size);
        putLe32(bad + 12, 0xFFFFFFFFu);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        memcpy(bad, raw, size);
        putLe32(bad + 12, 0u);
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        // Triangle index out of range — also verify caller buffers stay untouched on failure
        memcpy(bad, raw, size);
        putLe16(bad + size - 2, (uint16_t)activeNv);
        meshV[0] = -77.5f;
        meshI[0] = 43210u;
        CHECK(!handMeshParse(bad, size, meshV, HAND_MESH_VERTS_MAX, meshI, HAND_MESH_INDICES_MAX,
                             &nv, &ni, &reason) && reason != NULL);
        CHECK(nv == 0 && ni == 0);
        CHECK(meshV[0] == -77.5f && meshI[0] == 43210u);
        free(bad);
    }
    // Trailing bytes after valid payload must be rejected
    unsigned char* trailing = malloc(size + 4);
    CHECK(trailing != NULL);
    if (trailing != NULL) {
        memcpy(trailing, raw, size);
        memset(trailing + size, 0, 4);
        CHECK(!handMeshParse(trailing, size + 4, meshV, HAND_MESH_VERTS_MAX,
                             meshI, HAND_MESH_INDICES_MAX, &nv, &ni, &reason) && reason != NULL);
        free(trailing);
    }
    free(raw);
}

// The fit is made against the bundled controller model as drawn at the grip
// (models/controller.room): its trigger's face, its stick, and its handle
// running down and back from the grip's origin
static const Vec3 TRIGGER_FACE = { 0.0f, 0.012f, -0.062f };
static const Vec3 STICK = { -0.008f, 0.0516f, -0.017f };
// The face buttons are not in the model: where the controller has them,
// beside the stick toward the outside, the lower (A or X) nearer the wearer
// than the upper (B or Y), a button's height off the face
static const Vec3 LOWER_BUTTON = { 0.0090f, 0.0545f, -0.0070f };
static const Vec3 UPPER_BUTTON = { 0.0110f, 0.0525f, -0.0225f };
static const Vec3 HANDLE_DOWN = { 0.0f, -0.885f, 0.466f };
#define HANDLE_RADIUS 0.0165f

// The middle of a finger's last pad, as the tests read where it touches
static Vec3 pad(const float world[HAND_BONE_COUNT][16], int finger) {
    int bone = HAND_BONE(finger, 2);
    return point(world[bone], (Vec3){ 0.0f, handBoneLength(bone) * 0.55f, -0.0065f });
}

static void settle(const HandInput* in, HandPose* out) {
    handPoseTarget(in, out);
}

static void testPlacement(void) {
    float right[16], left[16];
    handGripMatrix(0, right);
    handGripMatrix(1, left);
    // A turn for the right hand, the same mirrored across x for the left
    CHECK(orthonormal(right, 1e-5f));
    CHECK(orthonormal(left, 1e-5f));
    CHECK_NEAR(det3(right), 1.0, 1e-5);
    CHECK_NEAR(det3(left), -1.0, 1e-5);
    Vec3 samples[3] = { { 0.01f, 0.05f, -0.02f }, { -0.03f, 0.15f, 0.01f }, { 0.02f, -0.03f, 0.0f } };
    for (int i = 0; i < 3; i++) {
        Vec3 r = point(right, samples[i]), l = point(left, samples[i]);
        CHECK_NEAR(l.x, -r.x, 1e-6);
        CHECK_NEAR(l.y, r.y, 1e-6);
        CHECK_NEAR(l.z, r.z, 1e-6);
    }

    // The right hand's back faces +x and its fingers run ahead, -z
    Vec3 back = vecNorm(vecSub(point(right, (Vec3){ 0, 0, 1 }), point(right, (Vec3){ 0, 0, 0 })));
    Vec3 along = vecNorm(vecSub(point(right, (Vec3){ 0, 1, 0 }), point(right, (Vec3){ 0, 0, 0 })));
    CHECK(back.x > 0.9f);
    CHECK(along.z < -0.9f);

    // Held: the index's pad on the trigger's face, the thumb's on the stick
    HandInput holding = inputOf(0.0f, 0.0f, 1, 1, 0);
    HandPose pose;
    settle(&holding, &pose);
    float world[HAND_BONE_COUNT][16];
    posed(&pose, world);
    CHECK(dist(point(right, pad(world, HAND_INDEX)), TRIGGER_FACE) < 0.012f);
    Vec3 spotPad[HAND_SPOTS];
    spotPad[HAND_SPOT_STICK] = point(right, pad(world, HAND_THUMB));
    CHECK(dist(spotPad[HAND_SPOT_STICK], STICK) < 0.015f);
    // On a button, its pad on that button, the index staying on the trigger
    const Vec3 buttons[HAND_SPOTS] = { STICK, LOWER_BUTTON, UPPER_BUTTON };
    for (int s = HAND_SPOT_LOWER; s <= HAND_SPOT_UPPER; s++) {
        HandInput on = onSpot(0.0f, 0.0f, s);
        settle(&on, &pose);
        posed(&pose, world);
        spotPad[s] = point(right, pad(world, HAND_THUMB));
        CHECK(dist(spotPad[s], buttons[s]) < 0.004f);
        CHECK(dist(point(right, pad(world, HAND_INDEX)), TRIGGER_FACE) < 0.012f);
    }
    // Each spot reads apart from the others
    for (int a = 0; a < HAND_SPOTS; a++) {
        for (int b = a + 1; b < HAND_SPOTS; b++) {
            CHECK(dist(spotPad[a], spotPad[b]) > 0.012f);
        }
    }
    CHECK(spotPad[HAND_SPOT_LOWER].x > spotPad[HAND_SPOT_STICK].x + 0.008f);
    CHECK(spotPad[HAND_SPOT_UPPER].x > spotPad[HAND_SPOT_STICK].x + 0.008f);
    CHECK(spotPad[HAND_SPOT_LOWER].z > spotPad[HAND_SPOT_UPPER].z + 0.01f);

    // Off the face with the hand closed, the thumb stands up clear above the
    // top of the controller, a thumb up; with the hand open it leans forward
    // over the index, lower and further ahead
    HandInput thumbUp = inputOf(0.0f, 1.0f, 1, 0, 0);
    settle(&thumbUp, &pose);
    posed(&pose, world);
    Vec3 upTip = point(right, handFingerTip(world, HAND_THUMB));
    CHECK(upTip.y > 0.075f);
    HandInput loose = inputOf(0.0f, 0.0f, 1, 0, 0);
    settle(&loose, &pose);
    posed(&pose, world);
    Vec3 looseTip = point(right, handFingerTip(world, HAND_THUMB));
    CHECK(looseTip.y < upTip.y - 0.01f);
    CHECK(looseTip.z < upTip.z - 0.015f);
    CHECK(looseTip.y > STICK.y + 0.02f);

    // The palm never sinks into the handle, at rest or in a fist — checked
    // for both the procedural fallback and the loaded Blender hand asset
    Vec3 down = vecNorm(HANDLE_DOWN);
    for (int useAsset = 0; useAsset <= 1; useAsset++) {
        const char* reason = NULL;
        CHECK(useAsset ? loadHandAsset(&reason) : loadBuiltInMesh());
        float nearest = 1.0f;
        for (int i = 0; i < activeNv; i++) {
            const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
            if (v[6] != HAND_BONE_WRIST || v[9] < 1.0f) {
                continue;
            }
            Vec3 p = point(right, (Vec3){ v[0], v[1], v[2] });
            float s = vecDot(p, down);
            if (s < 0.0f || s > 0.09f) {
                continue;
            }
            Vec3 off = { p.x - down.x * s, p.y - down.y * s, p.z - down.z * s };
            nearest = fminf(nearest, sqrtf(vecDot(off, off)));
        }
        CHECK(nearest > HANDLE_RADIUS);
        CHECK(nearest < HANDLE_RADIUS + 0.01f);
    }

    // Gripped, the middle, ring and little fingers come round the front of
    // the handle and close on it; let go they are out loose in front of it,
    // only a little bent. Gripped every one of them is bent a good deal more.
    HandInput gripped = inputOf(0.0f, 1.0f, 1, 1, 0);
    float restBend[HAND_FINGERS] = { 0 };
    for (int g = 0; g <= 1; g++) {
        settle(g ? &gripped : &holding, &pose);
        HandAngles a;
        handPoseAngles(&pose, &a);
        handPoseBones(&a, world);
        for (int f = HAND_MIDDLE; f <= HAND_PINKY; f++) {
            Vec3 tip = point(right, handFingerTip(world, f));
            float s = vecDot(tip, down);
            Vec3 off = { tip.x - down.x * s, tip.y - down.y * s, tip.z - down.z * s };
            float fromAxis = sqrtf(vecDot(off, off));
            if (g) {
                CHECK(fromAxis < 0.03f);
                CHECK(s > -0.02f && s < 0.08f);
            }
            else {
                CHECK(fromAxis > 0.05f);
            }
            float bend = a.flex[HAND_BONE(f, 0)] + a.flex[HAND_BONE(f, 1)] + a.flex[HAND_BONE(f, 2)];
            if (g == 0) {
                restBend[f] = bend;
                CHECK(bend > 0.6f && bend < 1.6f);
            }
            else {
                CHECK(bend > restBend[f] + 1.5f);
            }
        }
    }

    // The model matrix is the grip pose after the placement
    XrPosef grip = { axisAngleQuat(vecNorm((Vec3){ 0.3f, 1.0f, 0.2f }), 0.7f), { 0.1f, 1.2f, -0.4f } };
    float model[16];
    handModelMatrix(grip, 1, model);
    Vec3 local = { 0.02f, 0.1f, -0.01f };
    Vec3 inGrip = point(left, local);
    Vec3 turned = quatRotate(grip.orientation, inGrip);
    Vec3 want = { turned.x + 0.1f, turned.y + 1.2f, turned.z - 0.4f };
    CHECK_NEAR(dist(point(model, local), want), 0.0, 1e-5);
    CHECK_NEAR(det3(model), -1.0, 1e-5);
}

static void testPinch(void) {
    float right[16];
    handGripMatrix(0, right);
    // In a pinch, the trigger pulled with the thumb off the controls, the
    // thumb's pad and the index's meet
    HandPose pose = target(1.0f, 0.0f, 1, 0, 0);
    float world[HAND_BONE_COUNT][16];
    posed(&pose, world);
    CHECK(dist(pad(world, HAND_THUMB), pad(world, HAND_INDEX)) < 0.008f);
    // Pulled with the thumb on the stick it is a click: the thumb's pad
    // stays on the stick and the index curls on the trigger
    pose = target(1.0f, 0.0f, 1, 1, 0);
    posed(&pose, world);
    CHECK(dist(point(right, pad(world, HAND_THUMB)), STICK) < 0.015f);
    CHECK(dist(pad(world, HAND_THUMB), pad(world, HAND_INDEX)) > 0.03f);
    // and in a fist with the thumb down they are apart as well
    pose = target(1.0f, 1.0f, 1, 1, 0);
    posed(&pose, world);
    CHECK(dist(pad(world, HAND_THUMB), pad(world, HAND_INDEX)) > 0.02f);

    // The thumb off the face and on it are far enough apart to read at a
    // glance: loose with the hand open, its tip well off the resting one, and
    // as a thumb up with the hand closed, standing well up over it
    float up[HAND_BONE_COUNT][16], down[HAND_BONE_COUNT][16];
    for (int closed = 0; closed <= 1; closed++) {
        HandPose lifted = target(0.0f, (float)closed, 1, 0, 0);
        HandPose resting = target(0.0f, (float)closed, 1, 1, 0);
        posed(&lifted, up);
        posed(&resting, down);
        Vec3 upTip = point(right, handFingerTip(up, HAND_THUMB));
        Vec3 downTip = point(right, handFingerTip(down, HAND_THUMB));
        CHECK(upTip.y > downTip.y + (closed ? 0.03f : 0.015f));
        CHECK(dist(upTip, downTip) > (closed ? 0.04f : 0.025f));
    }

    // Half-pinch (trigger held halfway with thumb free, pinch = 0.5): a pose
    // users hold, so the thumb must stay curled over/inside the palm moving
    // toward the index tip — never splayed out sideways like a finger-gun "L".
    HandPose halfPinch = target(0.5f, 0.0f, 1, 0, 0);
    posed(&halfPinch, world);
    Vec3 hpThumbTip = handFingerTip(world, HAND_THUMB);
    Vec3 hpIndexTip = handFingerTip(world, HAND_INDEX);
    Vec3 hpThumbBase = column(world[HAND_BONE(HAND_THUMB, 0)], 3);
    Vec3 hpThumbDir = vecSub(hpThumbTip, hpThumbBase);
    float hpSplayRad = atan2f(-hpThumbDir.x,
                              sqrtf(hpThumbDir.y * hpThumbDir.y + hpThumbDir.z * hpThumbDir.z));
    CHECK(dist(hpThumbTip, hpIndexTip) < 0.060f);
    CHECK(hpThumbTip.z < -0.050f);
    CHECK(hpSplayRad < 35.0f * (float)M_PI / 180.0f);
    // Closer to the index tip than relaxed
    HandPose relaxedPose = target(0.0f, 0.0f, 0, 0, 0);
    float relWorld[HAND_BONE_COUNT][16];
    posed(&relaxedPose, relWorld);
    CHECK(dist(hpThumbTip, hpIndexTip)
          < dist(handFingerTip(relWorld, HAND_THUMB), handFingerTip(relWorld, HAND_INDEX)) - 0.020f);
}

static void checkArcMetacarpalTwist(const HandPose* a, const HandPose* b) {
    HandAngles ang0, ang1;
    handPoseAngles(a, &ang0);
    handPoseAngles(b, &ang1);
    float t0 = ang0.twist[HAND_BONE(HAND_THUMB, 0)];
    float t1 = ang1.twist[HAND_BONE(HAND_THUMB, 0)];
    for (int i = 0; i <= 32; i++) {
        float u = i / 32.0f;
        HandPose p;
        p.index = a->index + (b->index - a->index) * u;
        p.middle = a->middle + (b->middle - a->middle) * u;
        p.ring = a->ring + (b->ring - a->ring) * u;
        p.pinky = a->pinky + (b->pinky - a->pinky) * u;
        for (int s = 0; s < HAND_SPOTS; s++) {
            p.thumbOn[s] = a->thumbOn[s] + (b->thumbOn[s] - a->thumbOn[s]) * u;
        }
        p.pinch = a->pinch + (b->pinch - a->pinch) * u;
        p.squeeze = a->squeeze + (b->squeeze - a->squeeze) * u;
        HandAngles ang;
        handPoseAngles(&p, &ang);
        float tw = ang.twist[HAND_BONE(HAND_THUMB, 0)];
        float lin = t0 + (t1 - t0) * u;
        // No corkscrew metacarpal twist along any transition arc
        CHECK(fabsf(tw) <= 1.05f);
        CHECK(fabsf(tw - lin) <= 0.75f);
    }
}

static void testThumbArcTwist(void) {
    HandPose relaxed = target(0.0f, 0.0f, 0, 0, 0);
    HandPose thumbUp = target(0.0f, 1.0f, 1, 0, 0);
    HandPose spots[HAND_SPOTS];
    for (int s = 0; s < HAND_SPOTS; s++) {
        HandInput on = onSpot(0.0f, 0.0f, s);
        handPoseTarget(&on, &spots[s]);
    }
    HandPose pinch = target(1.0f, 0.0f, 1, 0, 0);
    // Off-face transitions and spot-to-spot transitions
    checkArcMetacarpalTwist(&relaxed, &thumbUp);
    for (int s = 0; s < HAND_SPOTS; s++) {
        checkArcMetacarpalTwist(&relaxed, &spots[s]);
        checkArcMetacarpalTwist(&thumbUp, &spots[s]);
        checkArcMetacarpalTwist(&spots[s], &pinch);
        for (int b = s + 1; b < HAND_SPOTS; b++) {
            checkArcMetacarpalTwist(&spots[s], &spots[b]);
        }
    }
    checkArcMetacarpalTwist(&relaxed, &pinch);
    checkArcMetacarpalTwist(&thumbUp, &pinch);
    // Lower-button (thumbrest) -> pinch directly exercises THUMB_PINCH_ARC_ON[LOWER]
    for (int g = 0; g <= 2; g++) {
        HandInput restStart = inputOf(0.0f, g * 0.3f, 1, 0, 0);
        restStart.thumbrestTouch = 1;
        HandInput restEnd = inputOf(1.0f, g * 0.3f, 1, 0, 0);
        restEnd.thumbrestTouch = 1;
        HandPose p0, p1;
        handPoseTarget(&restStart, &p0);
        handPoseTarget(&restEnd, &p1);
        checkArcMetacarpalTwist(&p0, &p1);
    }
}

// The index's line from the knuckle to the tip, in hand space
static Vec3 indexChord(const HandAngles* a) {
    float world[HAND_BONE_COUNT][16];
    handPoseBones(a, world);
    return vecSub(handFingerTip(world, HAND_INDEX), column(world[HAND_BONE(HAND_INDEX, 0)], 3));
}

static void testAimSteering(void) {
    // Pointing, the index's line lands on a ray a little off where it would
    // point by itself
    HandPose point = target(0.0f, 1.0f, 0, 1, 0);
    HandAngles a;
    handPoseAngles(&point, &a);
    Vec3 natural = indexChord(&a);
    Vec3 axes[3] = { { 1, 0, 0 }, { 0, 0, 1 }, { 0.6f, 0, 0.8f } };
    for (int i = 0; i < 3; i++) {
        for (int s = -1; s <= 1; s += 2) {
            Vec3 aim = quatRotate(axisAngleQuat(axes[i], 0.2f * s), natural);
            HandAngles steered = a;
            handSteerIndex(&steered, point.index, aim, 1.0f);
            CHECK(angleBetween(indexChord(&steered), aim) < 3.0f * (float)M_PI / 180.0f);
        }
    }
    // Far off, it goes only so far
    Vec3 far = quatRotate(axisAngleQuat((Vec3){ 1, 0, 0 }, 1.2f), natural);
    HandAngles steered = a;
    handSteerIndex(&steered, point.index, far, 1.0f);
    int k = HAND_BONE(HAND_INDEX, 0);
    CHECK(fabsf(steered.flex[k] - a.flex[k]) <= HAND_AIM_STEER_MAX_RAD + 1e-5f);
    CHECK(fabsf(steered.spread[k] - a.spread[k]) <= HAND_AIM_STEER_MAX_RAD + 1e-5f);
    // Curled round the trigger, without an aim, or at no weight: untouched
    HandPose fist = target(1.0f, 1.0f, 1, 1, 0);
    HandAngles curled;
    handPoseAngles(&fist, &curled);
    Vec3 aim = quatRotate(axisAngleQuat((Vec3){ 1, 0, 0 }, 0.3f), natural);
    HandAngles same = curled;
    handSteerIndex(&same, fist.index, aim, 1.0f);
    CHECK(memcmp(&same, &curled, sizeof(same)) == 0);
    same = a;
    handSteerIndex(&same, point.index, (Vec3){ 0, 0, 0 }, 1.0f);
    CHECK(memcmp(&same, &a, sizeof(same)) == 0);
    handSteerIndex(&same, point.index, aim, 0.0f);
    CHECK(memcmp(&same, &a, sizeof(same)) == 0);
    // Only a pointing index is steered: off the trigger with the hand open
    // it is loose, more bent than pointing, and the ray leaves it be
    HandPose loose = target(0.0f, 0.0f, 0, 1, 0);
    CHECK_NEAR(handPointing(&loose), 0.0, 1e-6);
    CHECK_NEAR(handPointing(&point), 1.0, 1e-6);
    HandAngles la;
    handPoseAngles(&loose, &la);
    float looseBend = 0.0f, pointBend = 0.0f;
    for (int j = 0; j < 3; j++) {
        looseBend += la.flex[HAND_BONE(HAND_INDEX, j)];
        pointBend += a.flex[HAND_BONE(HAND_INDEX, j)];
    }
    CHECK(looseBend > pointBend + 0.3f);
    // and closing the hand turns one into the other smoothly, never backward
    float lastPointing = 0.0f;
    for (int i = 0; i <= 20; i++) {
        HandPose g = target(0.0f, (float)i / 20.0f, 0, 1, 0);
        float w = handPointing(&g);
        CHECK(w >= lastPointing - 1e-6f && w <= 1.0f);
        lastPointing = w;
    }

    // The aim pose's -z, as each hand sees it. Straight ahead of the grip it
    // is along the right hand's fingers, give or take the placement's tilt.
    XrQuaternionf ahead = { 0, 0, 0, 1 };
    Vec3 r = handAimDirection(ahead, 0);
    CHECK_NEAR(vecDot(r, r), 1.0, 1e-5);
    CHECK(r.y > 0.9f);
    // A ray turned toward the right hand's palm side (the grip's -x) and
    // the mirror of it for the left (+x) are the same in each hand's own
    // space, and both lean toward the palm (-z)
    XrQuaternionf toRightPalm = axisAngleQuat((Vec3){ 0, 1, 0 }, 0.3f);
    XrQuaternionf toLeftPalm = axisAngleQuat((Vec3){ 0, 1, 0 }, -0.3f);
    Vec3 rr = handAimDirection(toRightPalm, 0);
    Vec3 ll = handAimDirection(toLeftPalm, 1);
    CHECK_NEAR(dist(rr, ll), 0.0, 1e-5);
    CHECK(rr.z < r.z - 0.2f);
}

static void testFadeIn(void) {
    CHECK_NEAR(handFadeIn(-1.0f), 0.0, 1e-6);
    CHECK_NEAR(handFadeIn(0.0f), 0.0, 1e-6);
    CHECK_NEAR(handFadeIn(HAND_FADE_IN_S), 1.0, 1e-6);
    CHECK_NEAR(handFadeIn(10.0f), 1.0, 1e-6);
    float last = 0.0f;
    for (int i = 1; i <= 12; i++) {
        float v = handFadeIn(HAND_FADE_IN_S * (float)i / 12.0f);
        CHECK(v >= last);
        last = v;
    }
}

// --- the fit round the bundled controller ---------------------------------

#define CONTROLLER_MODEL "../../main/assets/models/controller.room"
// The thumb meeting the index presses into the face a little at the end
#define PINCH_THUMB_IN_MAX 0.0015f

static Vec3* ctrlV;
static uint32_t* ctrlI;
static int ctrlTriangles;
// Each triangle's middle and how far its corners reach from it, to skip
// the far ones quickly
static Vec3* triMiddle;
static float* triReach;

static int loadController(void) {
    FILE* f = fopen(CONTROLLER_MODEL, "rb");
    if (f == NULL) {
        return 0;
    }
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    unsigned char* data = size > 0 ? malloc((size_t)size) : NULL;
    int ok = data != NULL && fread(data, 1, (size_t)size, f) == (size_t)size;
    fclose(f);
    RoomMeshInfo info;
    ok = ok && roomMeshParse(data, (size_t)size, &info) == 1;
    if (ok) {
        ctrlV = malloc(sizeof(Vec3) * info.vertexCount);
        ctrlI = malloc(sizeof(uint32_t) * info.indexCount);
        for (uint32_t i = 0; i < info.vertexCount; i++) {
            float p[3];
            memcpy(p, data + info.vertexOffset + (size_t)i * ROOM_MESH_VERTEX_FLOATS * sizeof(float), sizeof(p));
            ctrlV[i] = (Vec3){ p[0], p[1], p[2] };
        }
        memcpy(ctrlI, data + info.indexOffset, sizeof(uint32_t) * info.indexCount);
        ctrlTriangles = (int)(info.indexCount / 3);
        triMiddle = malloc(sizeof(Vec3) * (size_t)ctrlTriangles);
        triReach = malloc(sizeof(float) * (size_t)ctrlTriangles);
        for (int t = 0; t < ctrlTriangles; t++) {
            Vec3 c[3] = { ctrlV[ctrlI[t * 3]], ctrlV[ctrlI[t * 3 + 1]], ctrlV[ctrlI[t * 3 + 2]] };
            Vec3 m = { (c[0].x + c[1].x + c[2].x) / 3.0f, (c[0].y + c[1].y + c[2].y) / 3.0f,
                       (c[0].z + c[1].z + c[2].z) / 3.0f };
            triMiddle[t] = m;
            triReach[t] = fmaxf(dist(c[0], m), fmaxf(dist(c[1], m), dist(c[2], m)));
        }
    }
    free(data);
    return ok;
}

// How many times the model's surface wraps round a point: about 1 inside,
// about 0 outside, holes and all
static float winding(Vec3 p) {
    double total = 0.0;
    for (int t = 0; t < ctrlTriangles; t++) {
        Vec3 a = vecSub(ctrlV[ctrlI[t * 3]], p), b = vecSub(ctrlV[ctrlI[t * 3 + 1]], p),
             c = vecSub(ctrlV[ctrlI[t * 3 + 2]], p);
        double la = sqrtf(vecDot(a, a)), lb = sqrtf(vecDot(b, b)), lc = sqrtf(vecDot(c, c));
        double det = vecDot(a, vecCross(b, c));
        double den = la * lb * lc + vecDot(a, b) * lc + vecDot(b, c) * la + vecDot(c, a) * lb;
        total += 2.0 * atan2(det, den);
    }
    return (float)(total / (4.0 * M_PI));
}

static Vec3 along(Vec3 a, Vec3 d, float t) {
    Vec3 o = { a.x + d.x * t, a.y + d.y * t, a.z + d.z * t };
    return o;
}

// The point of a triangle nearest p
static Vec3 nearestOnTriangle(Vec3 p, Vec3 a, Vec3 b, Vec3 c) {
    Vec3 ab = vecSub(b, a), ac = vecSub(c, a), ap = vecSub(p, a);
    float d1 = vecDot(ab, ap), d2 = vecDot(ac, ap);
    if (d1 <= 0.0f && d2 <= 0.0f) {
        return a;
    }
    Vec3 bp = vecSub(p, b);
    float d3 = vecDot(ab, bp), d4 = vecDot(ac, bp);
    if (d3 >= 0.0f && d4 <= d3) {
        return b;
    }
    float vc = d1 * d4 - d3 * d2;
    if (vc <= 0.0f && d1 >= 0.0f && d3 <= 0.0f) {
        return along(a, ab, d1 / (d1 - d3));
    }
    Vec3 cp = vecSub(p, c);
    float d5 = vecDot(ab, cp), d6 = vecDot(ac, cp);
    if (d6 >= 0.0f && d5 <= d6) {
        return c;
    }
    float vb = d5 * d2 - d1 * d6;
    if (vb <= 0.0f && d2 >= 0.0f && d6 <= 0.0f) {
        return along(a, ac, d2 / (d2 - d6));
    }
    float va = d3 * d6 - d5 * d4;
    if (va <= 0.0f && (d4 - d3) >= 0.0f && (d5 - d6) >= 0.0f) {
        return along(b, vecSub(c, b), (d4 - d3) / ((d4 - d3) + (d5 - d6)));
    }
    float denom = 1.0f / (va + vb + vc);
    return along(along(a, ab, vb * denom), ac, vc * denom);
}

// How deep a point (grip space) is inside the controller, or, negative, how
// far off it
static float depthIn(Vec3 p) {
    float nearest = 1e9f;
    for (int t = 0; t < ctrlTriangles; t++) {
        if (dist(p, triMiddle[t]) - triReach[t] > nearest) {
            continue;
        }
        Vec3 q = nearestOnTriangle(p, ctrlV[ctrlI[t * 3]], ctrlV[ctrlI[t * 3 + 1]], ctrlV[ctrlI[t * 3 + 2]]);
        nearest = fminf(nearest, dist(p, q));
    }
    if (nearest < 0.03f && fabsf(winding(p)) > 0.5f) {
        return nearest;
    }
    return -nearest;
}

typedef struct {
    float in;   // the deepest the part goes into the controller
    float off;  // and, of its points outside, the nearest to it
} Fit;

// Asks fitOf for the palm. Not HAND_BONE_WRIST: that is 0, the thumb's
// number too, and would measure the palm for the thumb.
#define FIT_PALM (-1)
_Static_assert(FIT_PALM < HAND_THUMB || FIT_PALM > HAND_PINKY, "the palm is told apart from a finger");

// How one finger (or FIT_PALM) sits against the controller, in a set of
// angles, the right hand on the grip (uses the mesh loaded in meshV/activeNv)
static Fit fitOf(const HandAngles* a, int finger) {
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16], right[16];
    handPoseBones(a, world);
    handSkinMatrices(world, skin);
    handGripMatrix(0, right);
    Fit fit = { 0.0f, 1.0f };
    for (int i = 0; i < activeNv; i++) {
        const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
        int bone = (int)v[6];
        int mine = finger == FIT_PALM ? bone == HAND_BONE_WRIST
                                             : bone >= HAND_BONE(finger, 0) && bone <= HAND_BONE(finger, 2);
        if (!mine || v[9] < 0.99f) {
            continue;
        }
        Vec3 p, n;
        handSkinVertex(v, skin, &p, &n);
        float d = depthIn(point(right, p));
        if (d > 0.0f) {
            fit.in = fmaxf(fit.in, d);
        }
        else {
            fit.off = fminf(fit.off, -d);
        }
    }
    return fit;
}

static Fit fitFor(const HandInput* in, int finger) {
    HandPose pose;
    handPoseTarget(in, &pose);
    HandAngles a;
    handPoseAngles(&pose, &a);
    return fitOf(&a, finger);
}

// The angles of a pose with the thumb's weights on the stick, lower and
// upper buttons set by hand, as the filter has them on the way between
static Fit fitWithThumb(const HandInput* in, const float on[HAND_SPOTS], int finger) {
    HandPose pose;
    handPoseTarget(in, &pose);
    for (int s = 0; s < HAND_SPOTS; s++) {
        pose.thumbOn[s] = on[s];
    }
    HandAngles a;
    handPoseAngles(&pose, &a);
    return fitOf(&a, finger);
}

static void checkFitOnLoadedMesh(void) {
    // Let go with nothing pressed, the middle, ring and little fingers are
    // out loose in front of the handle, clear of it
    HandInput loose = inputOf(0.0f, 0.0f, 0, 0, 0);
    HandInput holding = inputOf(0.0f, 0.0f, 1, 1, 0);
    for (int f = HAND_MIDDLE; f <= HAND_PINKY; f++) {
        Fit fit = fitFor(&loose, f);
        CHECK(fit.in <= 0.0f);
        CHECK(fit.off > 0.002f);
    }
    // Pressing the grip closes them on it a step at a time, from open, with
    // the index on the trigger or off it and the thumb anywhere, never
    // sinking more than a couple of millimetres on the way, and squeezing in
    // a little more at the end of the travel
    HandInput starts[4] = { loose, holding, onSpot(0.0f, 0.0f, HAND_SPOT_LOWER),
                            onSpot(0.0f, 0.0f, HAND_SPOT_UPPER) };
    for (int k = 0; k < 4; k++) {
        for (int s = 1; s <= 20; s++) {
            HandInput in = starts[k];
            in.grip = s / 20.0f;
            for (int f = HAND_MIDDLE; f <= HAND_PINKY; f++) {
                CHECK(fitFor(&in, f).in <= (s < 19 ? 0.002f : 0.003f));
            }
            CHECK(fitFor(&in, HAND_INDEX).in <= 0.001f);
            CHECK(fitFor(&in, HAND_THUMB).in <= 0.001f);
            CHECK(fitFor(&in, FIT_PALM).in <= 0.0005f);
        }
    }
    // Let go of after a full squeeze, the squeeze lags the fingers opening:
    // a finger part closed and still squeezing is no deeper in
    for (int s = 0; s <= 10; s++) {
        HandPose pose;
        handPoseTarget(&holding, &pose);
        pose.middle = pose.ring = pose.pinky = s / 10.0f;
        pose.squeeze = 1.0f;
        HandAngles a;
        handPoseAngles(&pose, &a);
        for (int f = HAND_MIDDLE; f <= HAND_PINKY; f++) {
            CHECK(fitOf(&a, f).in <= 0.003f);
        }
    }
    // The index hooked on the trigger and curled round its pull, the thumb on
    // each control, and the palm on the handle stay out of the controller while
    // actually reaching its surfaces (no floating gaps).
    Fit idxHold = fitFor(&holding, HAND_INDEX);
    Fit thStick = fitFor(&holding, HAND_THUMB);
    Fit palmHold = fitFor(&holding, FIT_PALM);
    CHECK(idxHold.in <= 0.001f);
    CHECK(idxHold.off <= 0.0035f);
    CHECK(thStick.in <= 0.001f);
    CHECK(thStick.off <= 0.003f);
    CHECK(palmHold.in <= 0.0005f);
    CHECK(palmHold.off <= 0.005f);
    HandInput onLower = onSpot(0.0f, 0.0f, HAND_SPOT_LOWER);
    HandInput onUpper = onSpot(0.0f, 0.0f, HAND_SPOT_UPPER);
    Fit thLower = fitFor(&onLower, HAND_THUMB);
    Fit thUpper = fitFor(&onUpper, HAND_THUMB);
    CHECK(thLower.in <= 0.001f);
    CHECK(thLower.off <= 0.003f);
    CHECK(thUpper.in <= 0.001f);
    CHECK(thUpper.off <= 0.003f);
    HandInput fist = inputOf(1.0f, 1.0f, 1, 1, 0);
    CHECK(fitFor(&fist, HAND_INDEX).in <= 0.0025f);
    CHECK(fitFor(&fist, HAND_THUMB).in <= 0.001f);
    CHECK(fitFor(&fist, FIT_PALM).in <= 0.0005f);
    // Clicking, the thumb down where it is, the index curls round the pull
    // into the trigger no further than the real one gives
    for (int spot = 0; spot < HAND_SPOTS; spot++) {
        for (int s = 1; s <= 8; s++) {
            HandInput in = onSpot(s / 8.0f, 0.0f, spot);
            CHECK(fitFor(&in, HAND_INDEX).in <= 0.0025f);
            CHECK(fitFor(&in, HAND_THUMB).in <= 0.001f);
        }
    }

    // The thumb on its way down from off the face to each spot, and from one
    // spot to another, goes round the face, the ring and the stick, never
    // through them, the hand open, part closed or closed
    static const float grips[] = { 0.0f, 0.15f, 0.3f, 0.45f, 0.6f, 0.75f, 1.0f };
    for (size_t g = 0; g < sizeof(grips) / sizeof(grips[0]); g++) {
        HandInput free = inputOf(0.0f, grips[g], 1, 0, 0);
        for (int a = 0; a < HAND_SPOTS; a++) {
            for (int s = 0; s <= 20; s++) {
                float on[HAND_SPOTS] = { 0.0f, 0.0f, 0.0f };
                on[a] = s / 20.0f;
                CHECK(fitWithThumb(&free, on, HAND_THUMB).in <= 0.001f);
            }
            for (int b = a + 1; b < HAND_SPOTS; b++) {
                for (int s = 0; s <= 20; s++) {
                    float on[HAND_SPOTS] = { 0.0f, 0.0f, 0.0f };
                    on[a] = 1.0f - s / 20.0f;
                    on[b] = s / 20.0f;
                    CHECK(fitWithThumb(&free, on, HAND_THUMB).in <= 0.001f);
                }
            }
        }
    }
    // and hovers clear where nothing can feel it
    HandInput unknown = inputOf(0.0f, 0.0f, 1, HAND_TOUCH_UNKNOWN, 0);
    CHECK(fitFor(&unknown, HAND_THUMB).in <= 0.001f);
    HandInput unknownClosed = inputOf(0.0f, 1.0f, HAND_TOUCH_UNKNOWN, HAND_TOUCH_UNKNOWN, 0);
    CHECK(fitFor(&unknownClosed, HAND_THUMB).in <= 0.001f);

    // Coming into a pinch, from loose or from a thumb rest, over the pull
    // and with the grip part closed, the thumb stays out of the controller.
    // The index presses into the trigger the model holds still, as far as
    // the real one gives under it, and no further.
    for (int from = 0; from <= 1; from++) {
        for (int g = 0; g <= 2; g++) {
            for (int s = 1; s <= 8; s++) {
                HandInput in = inputOf(s / 8.0f, g * 0.3f, 1, 0, 0);
                in.thumbrestTouch = from;
                CHECK(fitFor(&in, HAND_THUMB).in <= PINCH_THUMB_IN_MAX);
                CHECK(fitFor(&in, HAND_INDEX).in <= 0.008f);
            }
        }
    }
    HandInput pinch = inputOf(1.0f, 0.0f, 1, 0, 0);
    CHECK(fitFor(&pinch, HAND_INDEX).in <= 0.0025f);
}

static void testFitOnTheController(void) {
    if (!loadController()) {
        CHECK(!"the bundled controller model loads");
        return;
    }
    // Every control anchor the poses target must lie within 2 mm of the
    // loaded controller.room surface so fingers actually meet the controls.
    CHECK(fabsf(depthIn(TRIGGER_FACE)) <= 0.002f);
    CHECK(fabsf(depthIn(STICK)) <= 0.002f);
    CHECK(fabsf(depthIn(LOWER_BUTTON)) <= 0.002f);
    CHECK(fabsf(depthIn(UPPER_BUTTON)) <= 0.002f);
    // Check both the Blender hand.mesh asset and the built-in procedural fallback
    const char* reason = NULL;
    CHECK(loadHandAsset(&reason));
    if (activeNv > 0) {
        checkFitOnLoadedMesh();
    }
    CHECK(loadBuiltInMesh());
    if (activeNv > 0) {
        checkFitOnLoadedMesh();
    }
}

static void testShaderDepthCut(void) {
    // The depth pass leaves out what is mostly faded, so the wrist's fade
    // never punches a hole in the other hand or the film behind
    CHECK(HAND_DEPTH_ALPHA_CUT > 0.0f && HAND_DEPTH_ALPHA_CUT < 1.0f);
    CHECK(strstr(HAND_FRAGMENT_SRC, "uniform float u_alphaCut;") != NULL);
    CHECK(strstr(HAND_FRAGMENT_SRC, "if (v_alpha < u_alphaCut)") != NULL);
    CHECK(strstr(HAND_FRAGMENT_SRC, "discard;") != NULL);
    // Some of the hand is faded below the cut, the most of it is not
    for (int useAsset = 0; useAsset <= 1; useAsset++) {
        const char* reason = NULL;
        CHECK(useAsset ? loadHandAsset(&reason) : loadBuiltInMesh());
        int below = 0;
        for (int i = 0; i < activeNv; i++) {
            below += meshV[(size_t)i * HAND_VERTEX_FLOATS + 9] < HAND_DEPTH_ALPHA_CUT;
        }
        CHECK(below > 0 && below < activeNv / 8);
    }
}

static Vec3 gripPoint(const float* m, Vec3 p) {
    return (Vec3){
        m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12],
        m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13],
        m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14]
    };
}

static int segmentIntersectsCardRect(XrPosef palPose, float wM, float totHM, Vec3 a, Vec3 b) {
    Vec3 r = quatRotate(palPose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
    Vec3 u = quatRotate(palPose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
    Vec3 n = quatRotate(palPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    Vec3 c = { palPose.position.x, palPose.position.y, palPose.position.z };
    Vec3 da = vecSub(a, c), db = vecSub(b, c);
    float az = vecDot(da, n), bz = vecDot(db, n);
    if ((az > 0.0f && bz > 0.0f) || (az < 0.0f && bz < 0.0f)) {
        return 0;
    }
    float denom = az - bz;
    float t = fabsf(denom) < 1e-7f ? 0.5f : az / denom;
    Vec3 hit = {
        da.x + (db.x - da.x) * t,
        da.y + (db.y - da.y) * t,
        da.z + (db.z - da.z) * t
    };
    float lx = vecDot(hit, r);
    float ly = vecDot(hit, u);
    return (lx >= -0.5f * wM && lx <= 0.5f * wM
            && ly >= -0.5f * PALETTE_H_M && ly <= -0.5f * PALETTE_H_M + totHM) ? 1 : 0;
}

static HandPose lerpHandPose(const HandPose* a, const HandPose* b, float t) {
    HandPose o;
    o.index = a->index + (b->index - a->index) * t;
    o.middle = a->middle + (b->middle - a->middle) * t;
    o.ring = a->ring + (b->ring - a->ring) * t;
    o.pinky = a->pinky + (b->pinky - a->pinky) * t;
    for (int s = 0; s < HAND_SPOTS; s++) {
        o.thumbOn[s] = a->thumbOn[s] + (b->thumbOn[s] - a->thumbOn[s]) * t;
    }
    o.pinch = a->pinch + (b->pinch - a->pinch) * t;
    o.squeeze = a->squeeze + (b->squeeze - a->squeeze) * t;
    o.hold = a->hold + (b->hold - a->hold) * t;
    return o;
}

static void testPaletteHoldPoseAndSweptBounds(void) {
    // 1. Input mapping & smoothing for paletteHold
    HandInput idle = inputOf(0.0f, 0.0f, 0, 0, 0);
    HandInput holdIdle = idle;
    holdIdle.paletteHold = 1;
    HandPose hp = targetOf(holdIdle);
    CHECK_NEAR(hp.hold, 1.0f, 1e-6f);
    CHECK_NEAR(hp.index, 0.0f, 1e-6f);
    CHECK_NEAR(hp.pinch, 0.0f, 1e-6f);
    CHECK_NEAR(hp.thumbOn[0] + hp.thumbOn[1] + hp.thumbOn[2], 0.0f, 1e-6f);

    // Unknown touch sensors or resting trigger/thumbrest still keep the hold pose intact
    HandInput holdUnknown = inputOf(0.0f, 0.0f, HAND_TOUCH_UNKNOWN, HAND_TOUCH_UNKNOWN, 0);
    holdUnknown.thumbrestTouch = 1;
    holdUnknown.paletteHold = 1;
    hp = targetOf(holdUnknown);
    CHECK_NEAR(hp.hold, 1.0f, 1e-6f);
    CHECK_NEAR(hp.index, 0.0f, 1e-6f);
    CHECK_NEAR(hp.thumbOn[0] + hp.thumbOn[1] + hp.thumbOn[2], 0.0f, 1e-6f);

    // Touching or pressing stick / X / Y / menu moves the thumb to that control while holding
    for (int spot = 0; spot < HAND_SPOTS; spot++) {
        HandInput hSpot = holdIdle;
        hSpot.thumbTouch[spot] = 1;
        HandPose pSpot = targetOf(hSpot);
        CHECK_NEAR(pSpot.hold, 1.0f, 1e-6f);
        CHECK_NEAR(pSpot.thumbOn[spot], 1.0f, 1e-6f);
    }
    HandInput hMenu = holdIdle;
    handThumbPresses(0, 0, 0, 1, hMenu.thumbPress);
    CHECK_NEAR(targetOf(hMenu).thumbOn[HAND_SPOT_STICK], 1.0f, 1e-6f);

    // Trigger and grip still curl their fingers while holding (and never air-pinch)
    HandInput hPull = holdIdle;
    hPull.trigger = 1.0f;
    hPull.grip = 1.0f;
    HandPose pPull = targetOf(hPull);
    CHECK_NEAR(pPull.index, 1.0f, 1e-6f);
    CHECK_NEAR(pPull.middle, 1.0f, 1e-6f);
    CHECK_NEAR(pPull.ring, 1.0f, 1e-6f);
    CHECK_NEAR(pPull.pinky, 1.0f, 1e-6f);
    CHECK_NEAR(pPull.pinch, 0.0f, 1e-6f);

    // Smooth blend into hold and back out via handPoseFilterStep
    HandPoseFilter flt;
    memset(&flt, 0, sizeof(flt));
    HandPose pIdle = targetOf(idle);
    HandPose pHold = targetOf(holdIdle);
    handPoseFilterStep(&flt, &pIdle, 0.0f);
    handPoseFilterStep(&flt, &pHold, HAND_TAU_HOLD_S);
    CHECK_NEAR(flt.pose.hold, 1.0f - expf(-1.0f), 1e-5f);
    for (int k = 0; k < 40; k++) {
        handPoseFilterStep(&flt, &pHold, 1.0f / 90.0f);
    }
    CHECK_NEAR(flt.pose.hold, 1.0f, 0.01f);
    for (int k = 0; k < 40; k++) {
        handPoseFilterStep(&flt, &pIdle, 1.0f / 90.0f);
    }
    CHECK_NEAR(flt.pose.hold, 0.0f, 0.01f);

    // 2-4. Run fingertip/phalanx samples, skinned hold-contact, exhaustive
    //      zero-penetration transitions, and swept-volume invariants against
    //      BOTH the Blender hand.mesh asset (useAsset=1) and the built-in
    //      procedural fallback (useAsset=0), for BOTH hands mirrored.
    float totH = PALETTE_H_M + PALETTE_H_M * ((float)DOCK_TEX_H / (float)PALETTE_TEX_H);
    XrPosef idGrip;
    memset(&idGrip, 0, sizeof(idGrip));
    idGrip.orientation.w = 1.0f;

    HandAngles holdAngles;
    handPoseAngles(&pHold, &holdAngles);
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];

    for (int useAsset = 1; useAsset >= 0; useAsset--) {
        const char* reason = NULL;
        CHECK(useAsset ? loadHandAsset(&reason) : loadBuiltInMesh());
        int nv = activeNv, ni = activeNi;
        if (nv <= 0 || ni <= 0) {
            continue;
        }

        for (int onRightHand = 0; onRightHand <= 1; onRightHand++) {
            int leftHand = onRightHand ? 0 : 1;
            handPoseBones(&holdAngles, world);
            handSkinMatrices(world, skin);
            XrPosef palPose = paletteComputeHandBasePose(idGrip, onRightHand, 0);
            Vec3 palR = quatRotate(palPose.orientation, (Vec3){ 1.0f, 0.0f, 0.0f });
            Vec3 palU = quatRotate(palPose.orientation, (Vec3){ 0.0f, 1.0f, 0.0f });
            Vec3 palN = quatRotate(palPose.orientation, (Vec3){ 0.0f, 0.0f, 1.0f });
            Vec3 palC = { palPose.position.x, palPose.position.y, palPose.position.z };
            float gripMat[16];
            handGripMatrix(leftHand, gripMat);

            // Bone centerline sample points (base, mid, tip of every phalanx) vs card plane:
            // - Thumb strictly on front (+n) side, >= 2 mm centerline (contact surface <= 2 mm)
            // - Index, middle, ring, pinky strictly on back (-n) side, <= -2 mm centerline
            for (int f = 0; f < HAND_FINGERS; f++) {
                for (int j = 0; j < 3; j++) {
                    int bone = HAND_BONE(f, j);
                    float len = handBoneLength(bone);
                    for (int s = 0; s <= 2; s++) {
                        float along = len * (float)s * 0.5f;
                        Vec3 hpLoc = {
                            world[bone][4] * along + world[bone][12],
                            world[bone][5] * along + world[bone][13],
                            world[bone][6] * along + world[bone][14]
                        };
                        Vec3 gp = gripPoint(gripMat, hpLoc);
                        float lz = vecDot(vecSub(gp, palC), palN);
                        if (f == HAND_THUMB) {
                            CHECK(lz >= 0.002f);
                        }
                        else {
                            CHECK(lz <= -0.002f);
                        }
                    }
                }
            }

            // Skinned mesh surface vertices:
            // - Thumb distal pad touches/rests on FRONT face near lower inner corner (0 < padZ <= 2 mm);
            //   thumb non-pad phalanges (j0, j1) >= +2 mm
            // - Index distal pad rests BEHIND card (-2 mm <= padZ < 0);
            //   index non-pad phalanges over card <= -2 mm
            // - Middle strictly behind card (<= -2 mm)
            // - Ring & pinky strictly clear of card (>= PALETTE_HAND_CLEARANCE_M)
            float thumbPadMinZ = 1e9f, thumbOtherMinZ = 1e9f;
            float indexPadMaxZ = -1e9f, indexOtherOverMaxZ = -1e9f;
            float middleMaxZ = -1e9f;
            float ringPinkyMinDist = 1e9f;
            int thumbOver = 0, indexOver = 0, middleOver = 0;
            for (int i = 0; i < nv; i++) {
                const float* v = meshV + (size_t)i * HAND_VERTEX_FLOATS;
                if (v[9] < 0.01f) {
                    continue;
                }
                int b = (int)v[6];
                Vec3 pos, nrm;
                handSkinVertex(v, skin, &pos, &nrm);
                Vec3 g = gripPoint(gripMat, pos);
                Vec3 rel = vecSub(g, palC);
                float lx = vecDot(rel, palR);
                float ly = vecDot(rel, palU);
                float lz = vecDot(rel, palN);
                int overCard = (lx >= -0.5f * PALETTE_W_M - 0.002f
                                && lx <= 0.5f * PALETTE_W_M + 0.002f
                                && ly >= -0.5f * PALETTE_H_M - 0.002f
                                && ly <= -0.5f * PALETTE_H_M + totH + 0.002f);
                if (b == HAND_BONE(HAND_THUMB, 2)) {
                    if (overCard) thumbOver++;
                    if (lz < thumbPadMinZ) thumbPadMinZ = lz;
                }
                else if (b == HAND_BONE(HAND_THUMB, 0) || b == HAND_BONE(HAND_THUMB, 1)) {
                    if (lz < thumbOtherMinZ) thumbOtherMinZ = lz;
                }
                else if (b == HAND_BONE(HAND_INDEX, 2)) {
                    if (overCard) indexOver++;
                    if (lz > indexPadMaxZ) indexPadMaxZ = lz;
                }
                else if (b == HAND_BONE(HAND_INDEX, 0) || b == HAND_BONE(HAND_INDEX, 1)) {
                    if (overCard && lz > indexOtherOverMaxZ) indexOtherOverMaxZ = lz;
                }
                else if (b >= HAND_BONE(HAND_MIDDLE, 0) && b <= HAND_BONE(HAND_MIDDLE, 2)) {
                    if (overCard) middleOver++;
                    if (lz > middleMaxZ) middleMaxZ = lz;
                }
                else if (b >= HAND_BONE(HAND_RING, 0)) {
                    float cx = lx < -0.5f * PALETTE_W_M ? -0.5f * PALETTE_W_M
                            : (lx > 0.5f * PALETTE_W_M ? 0.5f * PALETTE_W_M : lx);
                    float cy = ly < -0.5f * PALETTE_H_M ? -0.5f * PALETTE_H_M
                            : (ly > -0.5f * PALETTE_H_M + totH ? -0.5f * PALETTE_H_M + totH : ly);
                    float d = sqrtf((lx - cx) * (lx - cx) + (ly - cy) * (ly - cy) + lz * lz);
                    if (d < ringPinkyMinDist) ringPinkyMinDist = d;
                }
            }
            CHECK(thumbOver > 0 && thumbPadMinZ > 0.0f && thumbPadMinZ <= 0.002f);
            CHECK(thumbOtherMinZ >= 0.002f);
            CHECK(indexOver > 0 && indexPadMaxZ < 0.0f && indexPadMaxZ >= -0.002f);
            CHECK(indexOtherOverMaxZ <= -0.002f);
            CHECK(middleOver > 0 && middleMaxZ <= -0.002f);
            CHECK(ringPinkyMinDist >= PALETTE_HAND_CLEARANCE_M);

            // 3. Exhaustive zero-penetration check across ALL transitions (relaxed/resting/grip/
            //    point/fist/thumbup/trigger/notouch <-> hold, hold <-> hold+stick/lower/upper/
            //    menu/trigger/grip)
            HandInput hStick = holdIdle; hStick.thumbTouch[HAND_SPOT_STICK] = 1; hStick.thumbPress[HAND_SPOT_STICK] = 1;
            HandInput hLower = holdIdle; hLower.thumbTouch[HAND_SPOT_LOWER] = 1; hLower.thumbPress[HAND_SPOT_LOWER] = 1;
            HandInput hUpper = holdIdle; hUpper.thumbTouch[HAND_SPOT_UPPER] = 1; hUpper.thumbPress[HAND_SPOT_UPPER] = 1;
            HandInput hTrig = holdIdle; hTrig.trigger = 1.0f; hTrig.triggerTouch = 1;
            HandInput hGrip = holdIdle; hGrip.grip = 1.0f;
            HandInput endpoints[] = {
                idle,
                inputOf(0.0f, 0.0f, 1, 1, 0),
                inputOf(0.0f, 1.0f, 0, 0, 0),
                inputOf(0.0f, 1.0f, 0, 1, 0),
                inputOf(1.0f, 1.0f, 1, 1, 0),
                inputOf(1.0f, 1.0f, 1, 0, 0),
                inputOf(1.0f, 0.0f, 1, 1, 0),
                inputOf(0.0f, 0.0f, HAND_TOUCH_UNKNOWN, HAND_TOUCH_UNKNOWN, 0),
                hStick, hLower, hUpper, hMenu, hTrig, hGrip, hPull
            };
            int nEnd = (int)(sizeof(endpoints) / sizeof(endpoints[0]));
            static Vec3 gVerts[HAND_MESH_VERTS_MAX];
            for (int e = 0; e < nEnd; e++) {
                HandPose pOther = targetOf(endpoints[e]);
                for (int step = 0; step <= 16; step++) {
                    HandPose pMid = lerpHandPose(&pHold, &pOther, (float)step / 16.0f);
                    HandAngles aMid;
                    handPoseAngles(&pMid, &aMid);
                    handPoseBones(&aMid, world);
                    handSkinMatrices(world, skin);
                    for (int i = 0; i < nv; i++) {
                        Vec3 pos, nrm;
                        handSkinVertex(meshV + (size_t)i * HAND_VERTEX_FLOATS, skin, &pos, &nrm);
                        gVerts[i] = gripPoint(gripMat, pos);
                    }
                    int triHits = 0;
                    for (int k = 0; k < ni; k += 3) {
                        int i0 = meshI[k], i1 = meshI[k + 1], i2 = meshI[k + 2];
                        if (meshV[(size_t)i0 * HAND_VERTEX_FLOATS + 9] < 0.01f
                                && meshV[(size_t)i1 * HAND_VERTEX_FLOATS + 9] < 0.01f
                                && meshV[(size_t)i2 * HAND_VERTEX_FLOATS + 9] < 0.01f) {
                            continue;
                        }
                        if (segmentIntersectsCardRect(palPose, PALETTE_W_M, totH, gVerts[i0], gVerts[i1])
                                || segmentIntersectsCardRect(palPose, PALETTE_W_M, totH, gVerts[i1], gVerts[i2])
                                || segmentIntersectsCardRect(palPose, PALETTE_W_M, totH, gVerts[i2], gVerts[i0])) {
                            triHits++;
                        }
                    }
                    CHECK(triHits == 0);
                }
            }
        }

        // 4. Swept-volume functions: exact left/right X-mirror symmetry and nesting invariants
        HandBounds stdL, stdR, transL, transR, allL, holdL, bodyL;
        CHECK(handSweptBoundsMesh(meshV, nv, 1, HAND_SWEPT_STANDARD, &stdL) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 0, HAND_SWEPT_STANDARD, &stdR) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 1, HAND_SWEPT_STANDARD_TRANSITIONS, &transL) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 0, HAND_SWEPT_STANDARD_TRANSITIONS, &transR) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 1, HAND_SWEPT_ALL, &allL) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 1, HAND_SWEPT_HOLD, &holdL) == 1);
        CHECK(handSweptBoundsMesh(meshV, nv, 1, HAND_SWEPT_HOLD_BODY, &bodyL) == 1);
        CHECK_NEAR(stdL.lo.x, -stdR.hi.x, 1e-5f);
        CHECK_NEAR(stdL.hi.x, -stdR.lo.x, 1e-5f);
        CHECK_NEAR(stdL.lo.y, stdR.lo.y, 1e-5f);
        CHECK_NEAR(stdL.hi.y, stdR.hi.y, 1e-5f);
        CHECK_NEAR(stdL.lo.z, stdR.lo.z, 1e-5f);
        CHECK_NEAR(stdL.hi.z, stdR.hi.z, 1e-5f);
        CHECK_NEAR(transL.lo.x, -transR.hi.x, 1e-5f);
        CHECK_NEAR(transL.hi.x, -transR.lo.x, 1e-5f);
        // TRANSITIONS encloses STANDARD (captures curling mid-pose arcs + steer extremes)
        CHECK(transL.lo.x <= stdL.lo.x + 1e-5f && transL.hi.x >= stdL.hi.x - 1e-5f);
        // ALL encloses both STANDARD and HOLD
        CHECK(allL.lo.x <= stdL.lo.x + 1e-5f && allL.hi.x >= stdL.hi.x - 1e-5f);
        CHECK(allL.lo.x <= holdL.lo.x + 1e-5f && allL.hi.x >= holdL.hi.x - 1e-5f);
        // HOLD encloses HOLD_BODY
        CHECK(holdL.lo.x <= bodyL.lo.x + 1e-5f && holdL.hi.x >= bodyL.hi.x - 1e-5f);
        // Single-pose bounds helper matches HOLD
        HandBounds singleHold;
        CHECK(handPoseBoundsMesh(meshV, nv, 1, &holdAngles, 0u, &singleHold) == 1);
        CHECK_NEAR(singleHold.lo.x, holdL.lo.x, 1e-5f);
        CHECK_NEAR(singleHold.hi.x, holdL.hi.x, 1e-5f);
    }
}

int main(void) {
    testInputMapping();
    testFilter();
    testSkeleton();
    testSkinning();
    testMesh();
    testHandAsset();
    testPlacement();
    testPinch();
    testThumbArcTwist();
    testAimSteering();
    testFadeIn();
    testFitOnTheController();
    testShaderDepthCut();
    testPaletteHoldPoseAndSweptBounds();
    return checksDone("hand");
}
