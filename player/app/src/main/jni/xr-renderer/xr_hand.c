// The hands drawn in place of the controller model, see xr_hand.h. Every
// length is in metres and every angle in radians.
#include "xr_hand.h"

#include <string.h>

// ---------------------------------------------------------------------------
// The hand itself: a medium adult hand, about 18.5 cm from the wrist crease to
// the tip of the middle finger and 7.5 cm across the knuckles

typedef struct {
    // The knuckle the finger turns at (the thumb's is the joint at the base
    // of its metacarpal), at rest in hand space
    Vec3 knuckle;
    // How far the finger fans toward the thumb at rest
    float fan;
    // Knuckle to middle joint, middle to end joint, end joint to the tip
    float length[3];
    // Across the finger at the knuckle, at the two joints and at the tip
    float radius[4];
} FingerSpec;

static const FingerSpec FINGERS[HAND_FINGERS] = {
    // The thumb, whose direction is THUMB_DIR rather than a fan
    { { -0.0205f, 0.0230f, -0.0085f }, 0.0f, { 0.044f, 0.031f, 0.028f },
      { 0.0150f, 0.0108f, 0.0098f, 0.0088f } },
    { { -0.0275f, 0.0880f, -0.0020f }, 0.07f, { 0.042f, 0.025f, 0.022f },
      { 0.0098f, 0.0090f, 0.0082f, 0.0074f } },
    { { -0.0090f, 0.0915f, -0.0020f }, 0.01f, { 0.046f, 0.029f, 0.023f },
      { 0.0100f, 0.0092f, 0.0084f, 0.0076f } },
    { { 0.0095f, 0.0875f, -0.0030f }, -0.07f, { 0.043f, 0.027f, 0.022f },
      { 0.0094f, 0.0087f, 0.0079f, 0.0071f } },
    { { 0.0262f, 0.0790f, -0.0045f }, -0.15f, { 0.034f, 0.021f, 0.020f },
      { 0.0083f, 0.0076f, 0.0069f, 0.0062f } },
};

// The thumb's metacarpal at rest, out from the base of the palm toward the
// index side and a little under the palm, and which way its nail faces
static const Vec3 THUMB_DIR = { -0.55f, 0.78f, -0.30f };
static const Vec3 THUMB_NAIL = { -0.70f, -0.05f, 0.71f };

// Flexion of the knuckle, the middle joint and the end joint. The index off
// the trigger, loose with the hand open and straight out pointing with it
// closed; hooked on the trigger at rest (curl HAND_INDEX_ON_TRIGGER) and with
// the trigger pulled all the way, its pad on the trigger's face both times
// and its knuckle well bent at the end, so a full grip and a full pull make a
// fist; and the index in a pinch, its pad on the thumb's.
static const float INDEX_RELAXED[3] = { 0.22f, 0.36f, 0.20f };
static const float INDEX_POINT[3] = { 0.06f, 0.10f, 0.06f };
static const float INDEX_ON_TRIGGER[3] = { 0.11f, 1.22f, 0.76f };
static const float INDEX_FIST[3] = { 0.62f, 1.32f, 0.92f };
static const float INDEX_PINCH[3] = { 1.37f, 0.39f, 0.59f };
// Palette edge pinch-hold constants (retune together with THUMB_HOLD /
// THUMB_HOLD_ARC when swapping the hand mesh, e.g. for the Blender mesh;
// clearance & penetration tests in test_hand.c / test_palette.c are
// data-driven): index and middle curl behind the lower inner corner of the
// side-held card (x=+14.8 cm, y=+1.0 cm, z=+0.1 cm, tilt=42 deg) while ring
// and little stay relaxed. Index pad sits ~1.4 mm behind the card on
// hand.mesh (~0.6 mm on built-in); middle curls cleanly behind it with zero
// penetration across all blends.
static const float INDEX_HOLD[3] = { 1.43f, 0.57f, 0.10f };
static const float INDEX_HOLD_SPREAD = 0.00f;
static const float MIDDLE_HOLD[3] = { 1.35f, 0.52f, 0.38f };
static const float MIDDLE_HOLD_SPREAD = -0.16f;
// The middle, ring and little fingers relaxed with the grip let go, loose in
// front of the handle and curled a little more toward the little finger, as
// an open hand at rest is; and closed round the handle with the grip
// pressed. Solved against the bundled controller model: relaxed each is
// clear of it, gripped each wraps it pressing in 2-3 mm as a squeezing
// hand's skin does, and every step between goes in under 2 mm, so a half
// pressed grip never sinks a finger through. The middle closes under the
// trigger, where the handle is deep, so it curls the least.
static const float FINGER_RELAXED[HAND_FINGERS][3] = {
    { 0 }, { 0 }, { 0.30f, 0.45f, 0.25f }, { 0.36f, 0.52f, 0.28f }, { 0.42f, 0.58f, 0.30f },
};
static const float FINGER_GRIP[HAND_FINGERS][3] = {
    { 0 }, { 0 }, { 1.42f, 1.22f, 0.76f }, { 1.00f, 1.90f, 1.30f }, { 1.10f, 1.90f, 1.30f },
};
// On the way round, the middle passes under the trigger's lower end, which
// comes down past its knuckle: it is turned toward the little finger by this
// much halfway there, and the ring with it to keep out of its way, so it goes
// under rather than through. None at either end.
static const float FINGER_DODGE[HAND_FINGERS] = { 0.0f, 0.0f, 0.25f, 0.12f, 0.0f };
#define DODGE_FROM 0.15f
#define DODGE_TO 0.95f
// How each joint of the three follows their curl, as a power of it. The ring
// and little fingers curl their two end joints first and the knuckle last,
// as a hand closing round a handle does, so each tip comes in round the
// handle and not through it. The middle bends all three evenly: knuckle last
// would swing its tip up into the trigger's lower end, which it passes under.
static const float FINGER_EASE[HAND_FINGERS][3] = {
    { 0 }, { 0 }, { 1.0f, 1.0f, 1.0f }, { 2.0f, 0.7f, 0.7f }, { 2.0f, 0.7f, 0.7f },
};
// What a grip pressed all the way adds to the three fingers' knuckles
#define SQUEEZE_FLEX 0.03f
// How much of its fan the index gives up as it curls, and each of the other
// three relaxed and round the handle
#define FAN_CLOSE 0.6f
#define FAN_RELAXED 0.0f
#define FAN_HELD 0.48f

// The thumb's poses: flexion, spread and twist of the metacarpal, then
// flexion of the two joints past it
typedef struct {
    float metaFlex;
    float metaSpread;
    float metaTwist;
    float baseFlex;
    float tipFlex;
} ThumbKey;

// Solved against the bundled controller model. Off the face it is loose with
// the hand open, out from the side of the hand and leaning forward over the
// index, slightly bent, clear of the tracking ring; and with the hand closed
// it stands up clear of the top of the controller, a thumb up, so the two
// read apart at a glance. Down on the face its pad lies on the spot it works:
// the stick, the lower button or the upper one, laid flat along the face. In
// a pinch its pad meets the index's with neither in the controller by more
// than a couple of millimetres. The face buttons are not in the model, so
// their places are where the controller has them, beside the stick toward
// the outside, the pad a button's height off the face.
static const ThumbKey THUMB_RELAXED = { -0.48f, 0.05f, -0.22f, 0.22f, 0.10f };
static const ThumbKey THUMB_UP = { -0.87f, 0.98f, -0.57f, 0.31f, -0.11f };
static const ThumbKey THUMB_ON[HAND_SPOTS] = {
    { -0.48f, 0.21f, -0.07f, 0.77f, 0.34f },
    { -0.76f, 0.03f, 0.19f, 0.96f, 0.75f },
    { -0.57f, 0.07f, -0.20f, 0.68f, 0.57f },
};
static const ThumbKey THUMB_PINCH = { 0.38f, 0.41f, -0.62f, 0.66f, -0.12f };
// Palette edge pinch-hold thumb constants (retune together with INDEX_HOLD /
// MIDDLE_HOLD when swapping hand mesh): thumb pad resting on the front face of
// the hand-mounted palette near its lower inner corner (~1.1 mm off the card
// plane on hand.mesh, ~0.7 mm on built-in), and the upward bow arc lifting it
// clear of the card edge while moving to or from the stick, buttons or relaxed
// pose.
static const ThumbKey THUMB_HOLD = { 0.538f, 0.61f, -0.85f, 0.30f, 0.15f };
static const ThumbKey THUMB_HOLD_ARC = { -0.25f, 0.25f, 0.15f, -0.15f, -0.10f };
// A straight mix of two of those can cut through the controller on the way:
// from loose to a thumb up through the ring, from a thumb up down onto the
// face through the ring again, and from anywhere into a pinch down through
// the face. Each way is bowed out round it instead, by an arc added in full
// halfway and not at all at either end, which depends on where the thumb
// sets out from; the thumb up's way down is wanted from when the thumb is
// halfway up. Solved against the same model.
static const ThumbKey THUMB_UP_ARC = { -0.10f, 0.09f, 0.03f, -0.09f, -0.04f };
static const ThumbKey THUMB_DOWN_ARC_RELAXED = { 0.0f, -0.16f, 0.0f, 0.0f, 0.0f };
static const ThumbKey THUMB_DOWN_ARC_UP = { 0.0f, -0.40f, 0.0f, 0.0f, 0.0f };
static const ThumbKey THUMB_PINCH_ARC_RELAXED = { -0.01f, 0.62f, 0.06f, 0.73f, 0.0f };
static const ThumbKey THUMB_PINCH_ARC_UP = { 0.0f, 0.40f, 0.0f, 0.0f, 0.0f };
static const ThumbKey THUMB_PINCH_ARC_ON[HAND_SPOTS] = {
    { 0.0f, 0.40f, 0.0f, 0.0f, 0.0f },
    { 0.17f, 0.49f, -0.66f, -0.17f, -0.56f },
    { 0.10f, 0.61f, -0.13f, 0.11f, -0.25f },
};

// Where the hand sits on the grip, fitted to the bundled controller model as
// it is drawn there (models/controller.room): +y up out of the top of the
// controller, -z forward past the trigger, the handle leaning back toward the
// wrist below the grip's origin. How far the handle leans from +y, how far
// it runs across the palm from square to the fingers, the hand turned about
// the handle, and the point in hand space that lands on the grip's origin,
// on the handle's axis inside the curled fingers.
#define GRIP_HANDLE_LEAN 0.34f
#define GRIP_TILT 0.30f
#define GRIP_ROLL 0.0f
static const Vec3 GRIP_CENTRE = { -0.012f, 0.062f, -0.036f };

// ---------------------------------------------------------------------------
// Column major 4x4 helpers

static void matIdentity(float* m) {
    memset(m, 0, 16 * sizeof(float));
    m[0] = m[5] = m[10] = m[15] = 1.0f;
}

static void matFrame(Vec3 x, Vec3 y, Vec3 z, Vec3 origin, float* m) {
    m[0] = x.x; m[1] = x.y; m[2] = x.z; m[3] = 0.0f;
    m[4] = y.x; m[5] = y.y; m[6] = y.z; m[7] = 0.0f;
    m[8] = z.x; m[9] = z.y; m[10] = z.z; m[11] = 0.0f;
    m[12] = origin.x; m[13] = origin.y; m[14] = origin.z; m[15] = 1.0f;
}

// The inverse of a turn and a move
static void matRigidInverse(const float* m, float* out) {
    for (int c = 0; c < 3; c++) {
        for (int r = 0; r < 3; r++) {
            out[c * 4 + r] = m[r * 4 + c];
        }
        out[c * 4 + 3] = 0.0f;
    }
    for (int r = 0; r < 3; r++) {
        out[12 + r] = -(out[r] * m[12] + out[4 + r] * m[13] + out[8 + r] * m[14]);
    }
    out[15] = 1.0f;
}

static Vec3 matPoint(const float* m, Vec3 p) {
    Vec3 out = { m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12],
                 m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13],
                 m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14] };
    return out;
}

static Vec3 matDir(const float* m, Vec3 d) {
    Vec3 out = { m[0] * d.x + m[4] * d.y + m[8] * d.z,
                 m[1] * d.x + m[5] * d.y + m[9] * d.z,
                 m[2] * d.x + m[6] * d.y + m[10] * d.z };
    return out;
}

static Vec3 vecScale(Vec3 v, float s) {
    Vec3 out = { v.x * s, v.y * s, v.z * s };
    return out;
}

static Vec3 vecAdd(Vec3 a, Vec3 b) {
    Vec3 out = { a.x + b.x, a.y + b.y, a.z + b.z };
    return out;
}

static float clamp01(float v) {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

static float mixf(float a, float b, float t) {
    return a + (b - a) * t;
}

static float smoothstepf(float e0, float e1, float x) {
    float t = clamp01((x - e0) / (e1 - e0));
    return t * t * (3.0f - 2.0f * t);
}

static float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

// The turn a bone makes against its rest: spread about its back, then
// flexion about its side toward the palm, then a twist about itself
static void boneTurn(float flex, float spread, float twist, float* m) {
    float cs = cosf(spread), ss = sinf(spread);
    float cf = cosf(-flex), sf = sinf(-flex);
    float ct = cosf(twist), st = sinf(twist);
    // Rz(spread) * Rx(-flex) * Ry(twist)
    float rz[16], rx[16], ry[16], t[16];
    matIdentity(rz);
    rz[0] = cs; rz[1] = ss; rz[4] = -ss; rz[5] = cs;
    matIdentity(rx);
    rx[5] = cf; rx[6] = sf; rx[9] = -sf; rx[10] = cf;
    matIdentity(ry);
    ry[0] = ct; ry[2] = -st; ry[8] = st; ry[10] = ct;
    matMul(t, rz, rx);
    matMul(m, t, ry);
}

// ---------------------------------------------------------------------------
// The skeleton

int handBoneParent(int bone) {
    if (bone <= HAND_BONE_WRIST || bone >= HAND_BONE_COUNT) {
        return -1;
    }
    int joint = (bone - 1) % 3;
    return joint == 0 ? HAND_BONE_WRIST : bone - 1;
}

float handBoneLength(int bone) {
    if (bone <= HAND_BONE_WRIST || bone >= HAND_BONE_COUNT) {
        return 0.0f;
    }
    return FINGERS[(bone - 1) / 3].length[(bone - 1) % 3];
}

// Along the finger, its back and its side, at rest
static void fingerAxes(int finger, Vec3* x, Vec3* y, Vec3* z) {
    if (finger == HAND_THUMB) {
        *y = vecNorm(THUMB_DIR);
        Vec3 nail = THUMB_NAIL;
        *z = vecNorm(vecSub(nail, vecScale(*y, vecDot(nail, *y))));
    }
    else {
        float fan = FINGERS[finger].fan;
        Vec3 along = { -sinf(fan), cosf(fan), 0.0f };
        Vec3 back = { 0.0f, 0.0f, 1.0f };
        *y = along;
        *z = back;
    }
    *x = vecCross(*y, *z);
}

void handRestFrame(int bone, float* out16) {
    if (bone <= HAND_BONE_WRIST || bone >= HAND_BONE_COUNT) {
        matIdentity(out16);
        return;
    }
    int finger = (bone - 1) / 3;
    int joint = (bone - 1) % 3;
    Vec3 x, y, z;
    fingerAxes(finger, &x, &y, &z);
    Vec3 head = FINGERS[finger].knuckle;
    for (int j = 0; j < joint; j++) {
        head = vecAdd(head, vecScale(y, FINGERS[finger].length[j]));
    }
    matFrame(x, y, z, head, out16);
}

void handPoseBones(const HandAngles* angles, float world[HAND_BONE_COUNT][16]) {
    float rest[HAND_BONE_COUNT][16];
    for (int b = 0; b < HAND_BONE_COUNT; b++) {
        handRestFrame(b, rest[b]);
    }
    for (int b = 0; b < HAND_BONE_COUNT; b++) {
        float turn[16];
        boneTurn(angles->flex[b], angles->spread[b], angles->twist[b], turn);
        int parent = handBoneParent(b);
        if (parent < 0) {
            matMul(world[b], rest[b], turn);
            continue;
        }
        // The bone's rest seen from its parent's rest, then hung off the
        // parent as it is posed
        float parentInverse[16], local[16], posedLocal[16];
        matRigidInverse(rest[parent], parentInverse);
        matMul(local, parentInverse, rest[b]);
        matMul(posedLocal, local, turn);
        matMul(world[b], world[parent], posedLocal);
    }
}

void handSkinMatrices(const float world[HAND_BONE_COUNT][16], float skin[HAND_BONE_COUNT][16]) {
    for (int b = 0; b < HAND_BONE_COUNT; b++) {
        float rest[16], restInverse[16];
        handRestFrame(b, rest);
        matRigidInverse(rest, restInverse);
        matMul(skin[b], world[b], restInverse);
    }
}

Vec3 handFingerTip(const float world[HAND_BONE_COUNT][16], int finger) {
    int bone = HAND_BONE(finger, 2);
    Vec3 tip = { 0.0f, handBoneLength(bone), 0.0f };
    return matPoint(world[bone], tip);
}

void handSkinVertex(const float* vertex, const float skin[HAND_BONE_COUNT][16], Vec3* outPos,
                    Vec3* outNormal) {
    Vec3 p = { vertex[0], vertex[1], vertex[2] };
    Vec3 n = { vertex[3], vertex[4], vertex[5] };
    int b0 = (int)vertex[6];
    int b1 = (int)vertex[7];
    float w = vertex[8];
    if (b0 < 0 || b0 >= HAND_BONE_COUNT) {
        b0 = 0;
    }
    if (b1 < 0 || b1 >= HAND_BONE_COUNT) {
        b1 = 0;
    }
    Vec3 p0 = matPoint(skin[b0], p), p1 = matPoint(skin[b1], p);
    Vec3 n0 = matDir(skin[b0], n), n1 = matDir(skin[b1], n);
    *outPos = vecAdd(vecScale(p0, w), vecScale(p1, 1.0f - w));
    *outNormal = vecNorm(vecAdd(vecScale(n0, w), vecScale(n1, 1.0f - w)));
}

// ---------------------------------------------------------------------------
// From the controller to the pose

void handThumbPresses(int stick, int lowerButton, int upperButton, int menu,
                      int press[HAND_SPOTS]) {
    press[HAND_SPOT_STICK] = stick || menu;
    press[HAND_SPOT_LOWER] = lowerButton != 0;
    press[HAND_SPOT_UPPER] = upperButton != 0;
}

void handPoseTarget(const HandInput* in, HandPose* out) {
    memset(out, 0, sizeof(*out));
    float trigger = clamp01(in->trigger);
    if (trigger < HAND_TRIGGER_FLOOR) {
        trigger = 0.0f;
    }
    float grip = clamp01(in->grip);

    int hold = in->paletteHold != 0;
    // The index lies on the trigger, off it, or where neither is known
    // somewhere between; a pull says it is on, whatever the sensor says.
    // While holding the palette, resting on the trigger does not pull the
    // index off the back of the card, while pulling the trigger still curls it.
    if (hold) {
        out->index = trigger;
    }
    else {
        float indexBase = HAND_INDEX_UNKNOWN;
        if (in->triggerTouch == 1 || trigger > 0.0f) {
            indexBase = HAND_INDEX_ON_TRIGGER;
        }
        else if (in->triggerTouch == 0) {
            indexBase = HAND_INDEX_LIFTED;
        }
        out->index = indexBase + (1.0f - indexBase) * trigger;
    }
    // The other three are the grip's, relaxed with it let go and closed round
    // the handle with it pressed. The middle leads and the little finger
    // follows, so a grip part pressed shows them closing one after another.
    out->middle = clamp01(grip / 0.85f);
    out->ring = clamp01((grip - 0.05f) / 0.88f);
    out->pinky = clamp01((grip - 0.10f) / 0.90f);

    // The thumb is down on what it is pressing, or else on what the
    // controller feels it on, shared between two it lies across; on a thumb
    // rest it is drawn on the lower button, which the rest is beside. Where
    // nothing can feel it, it hovers most of the way down over the stick, as
    // a thumb mostly is. While holding the palette, an idle thumb rests on the
    // card's front face rather than hovering over the stick or thumb rest.
    int pressed = 0, touched = 0, felt = 1;
    for (int s = 0; s < HAND_SPOTS; s++) {
        pressed += in->thumbPress[s] != 0;
        touched += in->thumbTouch[s] == 1;
        felt = felt && in->thumbTouch[s] != HAND_TOUCH_UNKNOWN;
    }
    for (int s = 0; s < HAND_SPOTS; s++) {
        if (pressed > 0) {
            out->thumbOn[s] = in->thumbPress[s] ? 1.0f / (float)pressed : 0.0f;
        }
        else if (touched > 0) {
            out->thumbOn[s] = in->thumbTouch[s] == 1 ? 1.0f / (float)touched : 0.0f;
        }
        else {
            out->thumbOn[s] = 0.0f;
        }
    }
    if (!hold && pressed == 0 && touched == 0) {
        if (in->thumbrestTouch == 1) {
            out->thumbOn[HAND_SPOT_LOWER] = 1.0f;
        }
        else if (!felt) {
            out->thumbOn[HAND_SPOT_STICK] = HAND_THUMB_UNKNOWN;
        }
    }

    // The trigger is the pointer's click, so a pull only pinches with the
    // thumb known to be off the stick and the buttons: lifted, or on a thumb
    // rest. A thumb on the stick stays there while the index pulls, and
    // where the controller cannot feel the thumb it is never taken as free.
    // With the grip closed as well it is a fist instead. Holding the palette
    // never air-pinches.
    int thumbFree = pressed == 0 && touched == 0 && felt;
    out->pinch = (!hold && thumbFree) ? trigger * (1.0f - grip) : 0.0f;
    out->squeeze = smoothstepf(0.90f, 1.0f, grip);
    out->hold = hold ? 1.0f : 0.0f;
}

// Within this of its target a weight is there: it lands on it exactly
// rather than creeping on toward it for ever
#define HAND_FOLLOW_SNAP 1e-6f

static float follow(float from, float to, float dt, float tau) {
    float next = from + (to - from) * (1.0f - expf(-dt / tau));
    return fabsf(to - next) < HAND_FOLLOW_SNAP ? to : next;
}

void handPoseFilterStep(HandPoseFilter* filter, const HandPose* target, float dt) {
    if (!filter->valid) {
        filter->pose = *target;
        filter->valid = 1;
        return;
    }
    if (!(dt > 0.0f)) {
        return;
    }
    if (dt > HAND_DT_MAX_S) {
        dt = HAND_DT_MAX_S;
    }
    HandPose* p = &filter->pose;
    p->index = follow(p->index, target->index, dt, HAND_TAU_FINGER_S);
    p->middle = follow(p->middle, target->middle, dt, HAND_TAU_FINGER_S);
    p->ring = follow(p->ring, target->ring, dt, HAND_TAU_RING_S);
    p->pinky = follow(p->pinky, target->pinky, dt, HAND_TAU_PINKY_S);
    // All at the one rate, so the spots' weights between them never come to
    // more than one
    for (int s = 0; s < HAND_SPOTS; s++) {
        p->thumbOn[s] = follow(p->thumbOn[s], target->thumbOn[s], dt, HAND_TAU_THUMB_S);
    }
    p->pinch = follow(p->pinch, target->pinch, dt, HAND_TAU_PINCH_S);
    p->squeeze = follow(p->squeeze, target->squeeze, dt, HAND_TAU_SQUEEZE_S);
    p->hold = follow(p->hold, target->hold, dt, HAND_TAU_HOLD_S);
}

// From a to b as t goes from 0 to 1, bowed out by arc: all of it at t = 0.5,
// none at either end
static ThumbKey mixThumb(ThumbKey a, ThumbKey b, ThumbKey arc, float t) {
    float bow = 4.0f * t * (1.0f - t);
    ThumbKey out = { mixf(a.metaFlex, b.metaFlex, t) + bow * arc.metaFlex,
                     mixf(a.metaSpread, b.metaSpread, t) + bow * arc.metaSpread,
                     mixf(a.metaTwist, b.metaTwist, t) + bow * arc.metaTwist,
                     mixf(a.baseFlex, b.baseFlex, t) + bow * arc.baseFlex,
                     mixf(a.tipFlex, b.tipFlex, t) + bow * arc.tipFlex };
    return out;
}

// sum += k * w
static void addKey(ThumbKey* sum, ThumbKey k, float w) {
    sum->metaFlex += w * k.metaFlex;
    sum->metaSpread += w * k.metaSpread;
    sum->metaTwist += w * k.metaTwist;
    sum->baseFlex += w * k.baseFlex;
    sum->tipFlex += w * k.tipFlex;
}

float handClosed(const HandPose* pose) {
    return clamp01((pose->middle + pose->ring + pose->pinky) / 3.0f);
}

float handPointing(const HandPose* pose) {
    return smoothstepf(0.25f, 0.85f, handClosed(pose));
}

// 0 at either end of the way round the handle, 1 in the middle of it
static float dodgeOf(float c) {
    float t = clamp01((c - DODGE_FROM) / (DODGE_TO - DODGE_FROM));
    float s = sinf((float)M_PI * t);
    return s * s;
}

void handPoseAngles(const HandPose* pose, HandAngles* out) {
    memset(out, 0, sizeof(*out));
    float curls[HAND_FINGERS] = { 0.0f, pose->index, pose->middle, pose->ring, pose->pinky };
    float pinch = clamp01(pose->pinch);
    float squeeze = clamp01(pose->squeeze);
    float point = handPointing(pose);
    for (int f = HAND_INDEX; f < HAND_FINGERS; f++) {
        float c = clamp01(curls[f]);
        for (int j = 0; j < 3; j++) {
            float flex;
            if (f == HAND_INDEX) {
                // Off the trigger, loose or pointing; to hooked on the
                // trigger, then on round the pull
                float lifted = mixf(INDEX_RELAXED[j], INDEX_POINT[j], point);
                if (c <= HAND_INDEX_ON_TRIGGER) {
                    flex = mixf(lifted, INDEX_ON_TRIGGER[j], c / HAND_INDEX_ON_TRIGGER);
                }
                else {
                    flex = mixf(INDEX_ON_TRIGGER[j], INDEX_FIST[j],
                                (c - HAND_INDEX_ON_TRIGGER) / (1.0f - HAND_INDEX_ON_TRIGGER));
                }
                flex = mixf(flex, INDEX_PINCH[j], pinch);
            }
            else {
                // From relaxed and open to closed round the handle
                flex = mixf(FINGER_RELAXED[f][j], FINGER_GRIP[f][j], powf(c, FINGER_EASE[f][j]));
                if (j == 0) {
                    flex += SQUEEZE_FLEX * squeeze;
                }
            }
            out->flex[HAND_BONE(f, j)] = flex;
        }
        float fanClose = f == HAND_INDEX ? FAN_CLOSE * c : mixf(FAN_RELAXED, FAN_HELD, c);
        out->spread[HAND_BONE(f, 0)] = -FINGERS[f].fan * fanClose - FINGER_DODGE[f] * dodgeOf(c);
    }

    // Off the face, loose or a thumb up as the hand closes
    ThumbKey thumb = mixThumb(THUMB_RELAXED, THUMB_UP, THUMB_UP_ARC, point);
    // Down on the spots it is on, the weights between them placing it, and
    // bowed on the way by what it comes down from
    float on[HAND_SPOTS], down = 0.0f;
    for (int s = 0; s < HAND_SPOTS; s++) {
        on[s] = clamp01(pose->thumbOn[s]);
        down += on[s];
    }
    if (down > 1.0f) {
        for (int s = 0; s < HAND_SPOTS; s++) {
            on[s] /= down;
        }
        down = 1.0f;
    }
    ThumbKey spot = THUMB_ON[HAND_SPOT_STICK];
    if (down > 1e-4f) {
        spot = (ThumbKey){ 0.0f, 0.0f, 0.0f, 0.0f, 0.0f };
        for (int s = 0; s < HAND_SPOTS; s++) {
            addKey(&spot, THUMB_ON[s], on[s] / down);
        }
    }
    float upWay = clamp01(2.0f * point);
    ThumbKey arc = { 0.0f, 0.0f, 0.0f, 0.0f, 0.0f };
    addKey(&arc, THUMB_DOWN_ARC_RELAXED, 1.0f - upWay);
    addKey(&arc, THUMB_DOWN_ARC_UP, upWay);
    thumb = mixThumb(thumb, spot, arc, down);
    // Then into a pinch, bowed by the arc of each place it sets out from, as
    // much as it was there
    arc = (ThumbKey){ 0.0f, 0.0f, 0.0f, 0.0f, 0.0f };
    addKey(&arc, THUMB_PINCH_ARC_RELAXED, (1.0f - down) * (1.0f - point));
    addKey(&arc, THUMB_PINCH_ARC_UP, (1.0f - down) * point);
    for (int s = 0; s < HAND_SPOTS; s++) {
        addKey(&arc, THUMB_PINCH_ARC_ON[s], on[s]);
    }
    thumb = mixThumb(thumb, THUMB_PINCH, arc, pinch);

    // Blend into the palette edge pinch-hold pose while the hand-mounted
    // palette is up: thumb onto the front lower-inner corner whenever it is
    // not working the stick or face buttons (bowed clear of the edge on the
    // way), index and middle curled behind the card while not pulled/gripped,
    // ring and little left relaxed.
    float hold = clamp01(pose->hold);
    if (hold > 0.0f) {
        float ci = clamp01(pose->index);
        float holdIndex = hold * (1.0f - ci);
        for (int j = 0; j < 3; j++) {
            int b = HAND_BONE(HAND_INDEX, j);
            out->flex[b] = mixf(out->flex[b], INDEX_HOLD[j], holdIndex);
        }
        out->spread[HAND_BONE(HAND_INDEX, 0)] =
                mixf(out->spread[HAND_BONE(HAND_INDEX, 0)], INDEX_HOLD_SPREAD, holdIndex);

        float cm = clamp01(pose->middle);
        float holdMiddle = hold * (1.0f - cm);
        for (int j = 0; j < 3; j++) {
            int b = HAND_BONE(HAND_MIDDLE, j);
            out->flex[b] = mixf(out->flex[b], MIDDLE_HOLD[j], holdMiddle);
        }
        out->spread[HAND_BONE(HAND_MIDDLE, 0)] =
                mixf(out->spread[HAND_BONE(HAND_MIDDLE, 0)], MIDDLE_HOLD_SPREAD, holdMiddle);

        float holdThumb = hold * (1.0f - down);
        thumb = mixThumb(thumb, THUMB_HOLD, THUMB_HOLD_ARC, holdThumb);
    }

    out->flex[HAND_BONE(HAND_THUMB, 0)] = thumb.metaFlex;
    out->spread[HAND_BONE(HAND_THUMB, 0)] = thumb.metaSpread;
    out->twist[HAND_BONE(HAND_THUMB, 0)] = thumb.metaTwist;
    out->flex[HAND_BONE(HAND_THUMB, 1)] = thumb.baseFlex;
    out->flex[HAND_BONE(HAND_THUMB, 2)] = thumb.tipFlex;
}

// ---------------------------------------------------------------------------
// The index along the ray

void handSteerIndex(HandAngles* angles, float indexCurl, Vec3 aimDir, float weight) {
    float straight = 1.0f - smoothstepf(0.0f, HAND_AIM_STEER_CURL, indexCurl);
    float w = clamp01(weight) * straight;
    float len = sqrtf(vecDot(aimDir, aimDir));
    if (w <= 0.0f || len < 1e-6f) {
        return;
    }
    int knuckle = HAND_BONE(HAND_INDEX, 0);
    float rest[16];
    handRestFrame(knuckle, rest);
    // The aim in the knuckle's rest frame, whose parent, the palm, never moves
    Vec3 a = vecScale(aimDir, 1.0f / len);
    Vec3 local = { rest[0] * a.x + rest[1] * a.y + rest[2] * a.z,
                   rest[4] * a.x + rest[5] * a.y + rest[6] * a.z,
                   rest[8] * a.x + rest[9] * a.y + rest[10] * a.z };
    // The two joints past the knuckle bend the line from it to the tip away
    // from the bone, by this much, toward the palm
    float l0 = handBoneLength(knuckle);
    float l1 = handBoneLength(knuckle + 1);
    float l2 = handBoneLength(knuckle + 2);
    float a1 = angles->flex[knuckle + 1];
    float a2 = a1 + angles->flex[knuckle + 2];
    float chord = atan2f(l1 * sinf(a1) + l2 * sinf(a2), l0 + l1 * cosf(a1) + l2 * cosf(a2));
    // Spread s then flexion f carry the bone to (-cos f sin s, cos f cos s,
    // -sin f), so the chord lies along the aim with these
    float wantFlex = -asinf(clampf(local.z, -1.0f, 1.0f)) - chord;
    float wantSpread = atan2f(-local.x, local.y);
    float dFlex = clampf(wantFlex - angles->flex[knuckle], -HAND_AIM_STEER_MAX_RAD,
                         HAND_AIM_STEER_MAX_RAD);
    float dSpread = clampf(wantSpread - angles->spread[knuckle], -HAND_AIM_STEER_MAX_RAD,
                           HAND_AIM_STEER_MAX_RAD);
    angles->flex[knuckle] += dFlex * w;
    angles->spread[knuckle] += dSpread * w;
}

// ---------------------------------------------------------------------------
// Placement

// Hand space to grip space for the right hand, the turn alone
static void gripTurn(float* m) {
    // In grip space: up the handle, out of the back of the hand (the right
    // hand's back faces +x, turned about the handle by the roll), and the
    // third, forward and a little down, where the fingers point
    Vec3 up = { 0.0f, cosf(GRIP_HANDLE_LEAN), -sinf(GRIP_HANDLE_LEAN) };
    Vec3 right = { 1.0f, 0.0f, 0.0f };
    Vec3 across = vecCross(up, right);
    Vec3 out = vecNorm(vecAdd(vecScale(right, cosf(GRIP_ROLL)),
                              vecScale(across, sinf(GRIP_ROLL))));
    Vec3 ahead = vecCross(up, out);
    // The same three in hand space: from the little finger to the thumb
    // along the handle, which crosses the palm at GRIP_TILT, out of the back
    // of the hand, and the third, along the fingers
    Vec3 along = { -cosf(GRIP_TILT), sinf(GRIP_TILT), 0.0f };
    Vec3 back = { 0.0f, 0.0f, 1.0f };
    Vec3 fingers = vecCross(along, back);
    // Hand to grip carries each hand-space axis of the triple onto its grip
    // one: the grip triple after the hand triple undone
    Vec3 zero = { 0.0f, 0.0f, 0.0f };
    float g[16], h[16], hInverse[16];
    matFrame(up, out, ahead, zero, g);
    matFrame(along, back, fingers, zero, h);
    matRigidInverse(h, hInverse);
    matMul(m, g, hInverse);
}

void handGripMatrix(int leftHand, float* out16) {
    float turn[16];
    gripTurn(turn);
    Vec3 centre = matDir(turn, GRIP_CENTRE);
    turn[12] = -centre.x;
    turn[13] = -centre.y;
    turn[14] = -centre.z;
    memcpy(out16, turn, sizeof(turn));
    if (leftHand) {
        // Mirrored across the grip's x: the first row's sign flips
        out16[0] = -out16[0];
        out16[4] = -out16[4];
        out16[8] = -out16[8];
        out16[12] = -out16[12];
    }
}

void handModelMatrix(XrPosef grip, int leftHand, float* out16) {
    Vec3 ex = { 1.0f, 0.0f, 0.0f };
    Vec3 ey = { 0.0f, 1.0f, 0.0f };
    Vec3 ez = { 0.0f, 0.0f, 1.0f };
    Vec3 origin = { grip.position.x, grip.position.y, grip.position.z };
    float pose[16];
    matFrame(quatRotate(grip.orientation, ex), quatRotate(grip.orientation, ey),
             quatRotate(grip.orientation, ez), origin, pose);
    float hand[16];
    handGripMatrix(leftHand, hand);
    matMul(out16, pose, hand);
}

Vec3 handAimDirection(XrQuaternionf aimInGrip, int leftHand) {
    Vec3 forward = { 0.0f, 0.0f, -1.0f };
    Vec3 d = quatRotate(aimInGrip, forward);
    if (leftHand) {
        d.x = -d.x;
    }
    float turn[16];
    gripTurn(turn);
    // Grip back to hand space: the turn's transpose
    Vec3 out = { turn[0] * d.x + turn[1] * d.y + turn[2] * d.z,
                 turn[4] * d.x + turn[5] * d.y + turn[6] * d.z,
                 turn[8] * d.x + turn[9] * d.y + turn[10] * d.z };
    return out;
}

float handFadeIn(float sinceS) {
    return smoothstepf(0.0f, HAND_FADE_IN_S, sinceS);
}

// ---------------------------------------------------------------------------
// The mesh: a rounded capsule for each bone of each finger, rigid to its bone
// so a bent joint never pinches, and a lofted palm with the wrist fading out
// below it

// Around a capsule or the palm, and how many rings round each end of a capsule
#define CAPSULE_SIDES 12
#define CAPSULE_CAP_RINGS 3
#define PALM_SIDES 24
// How much flatter a finger is from back to front than across
#define FINGER_DEPTH 0.86f

typedef struct {
    float* v;
    uint16_t* idx;
    int maxV;
    int maxI;
    int nv;
    int ni;
    int overflow;
} MeshOut;

static int addVertex(MeshOut* m, Vec3 p, int bone0, int bone1, float weight, float alpha) {
    if (m->nv >= m->maxV) {
        m->overflow = 1;
        return 0;
    }
    float* v = m->v + (size_t)m->nv * HAND_VERTEX_FLOATS;
    v[0] = p.x;
    v[1] = p.y;
    v[2] = p.z;
    v[3] = v[4] = v[5] = 0.0f;
    v[6] = (float)bone0;
    v[7] = (float)bone1;
    v[8] = weight;
    v[9] = alpha;
    return m->nv++;
}

static void addTriangle(MeshOut* m, int a, int b, int c) {
    if (m->ni + 3 > m->maxI) {
        m->overflow = 1;
        return;
    }
    m->idx[m->ni++] = (uint16_t)a;
    m->idx[m->ni++] = (uint16_t)b;
    m->idx[m->ni++] = (uint16_t)c;
}

// Rings stitched into a band, each ring of sides vertices starting at first,
// so that the outside winds counter clockwise
static void stitchRings(MeshOut* m, int lower, int upper, int sides) {
    for (int j = 0; j < sides; j++) {
        int k = (j + 1) % sides;
        int a = lower + j, b = lower + k, c = upper + k, d = upper + j;
        addTriangle(m, a, d, c);
        addTriangle(m, a, c, b);
    }
}

static void capBottom(MeshOut* m, int pole, int ring, int sides) {
    for (int j = 0; j < sides; j++) {
        addTriangle(m, pole, ring + j, ring + (j + 1) % sides);
    }
}

static void capTop(MeshOut* m, int pole, int ring, int sides) {
    for (int j = 0; j < sides; j++) {
        addTriangle(m, pole, ring + (j + 1) % sides, ring + j);
    }
}

// Smooth normals over one part, from its own faces alone, so parts that cross
// keep a crease where they meet
static void partNormals(MeshOut* m, int firstVertex, int firstIndex) {
    for (int i = firstIndex; i + 2 < m->ni; i += 3) {
        float* a = m->v + (size_t)m->idx[i] * HAND_VERTEX_FLOATS;
        float* b = m->v + (size_t)m->idx[i + 1] * HAND_VERTEX_FLOATS;
        float* c = m->v + (size_t)m->idx[i + 2] * HAND_VERTEX_FLOATS;
        Vec3 pa = { a[0], a[1], a[2] }, pb = { b[0], b[1], b[2] }, pc = { c[0], c[1], c[2] };
        Vec3 n = vecCross(vecSub(pb, pa), vecSub(pc, pa));
        float* corners[3] = { a, b, c };
        for (int k = 0; k < 3; k++) {
            corners[k][3] += n.x;
            corners[k][4] += n.y;
            corners[k][5] += n.z;
        }
    }
    for (int i = firstVertex; i < m->nv; i++) {
        float* v = m->v + (size_t)i * HAND_VERTEX_FLOATS;
        Vec3 n = { v[3], v[4], v[5] };
        if (vecDot(n, n) < 1e-20f) {
            n.x = 0.0f;
            n.y = 1.0f;
            n.z = 0.0f;
        }
        n = vecNorm(n);
        v[3] = n.x;
        v[4] = n.y;
        v[5] = n.z;
    }
}

// One bone's capsule in its own frame: along +y from start to end, a rounded
// end of radius r0 round start and of r1 round end, flattened front to back
static void addCapsule(MeshOut* m, const float* frame, int bone, float start, float end,
                       float r0, float r1, float tipLength) {
    int firstVertex = m->nv;
    int firstIndex = m->ni;
    Vec3 bottom = { 0.0f, start - r0, 0.0f };
    int pole0 = addVertex(m, matPoint(frame, bottom), bone, bone, 1.0f, 1.0f);
    int rings = 0;
    int firstRing = m->nv;
    // Rings from the bottom pole to the top one: the bottom cap, the two
    // ends of the side, the top cap
    for (int r = 0; r < 2 * CAPSULE_CAP_RINGS + 2; r++) {
        float y, radius;
        if (r < CAPSULE_CAP_RINGS) {
            float a = (float)M_PI * 0.5f * (float)(r + 1) / (float)(CAPSULE_CAP_RINGS + 1);
            y = start - r0 * cosf(a);
            radius = r0 * sinf(a);
        }
        else if (r == CAPSULE_CAP_RINGS) {
            y = start;
            radius = r0;
        }
        else if (r == CAPSULE_CAP_RINGS + 1) {
            y = end;
            radius = r1;
        }
        else {
            int k = r - CAPSULE_CAP_RINGS - 2;
            float a = (float)M_PI * 0.5f * (float)(k + 1) / (float)(CAPSULE_CAP_RINGS + 1);
            y = end + r1 * tipLength * sinf(a);
            radius = r1 * cosf(a);
        }
        for (int j = 0; j < CAPSULE_SIDES; j++) {
            float th = 2.0f * (float)M_PI * (float)j / (float)CAPSULE_SIDES;
            Vec3 local = { radius * cosf(th), y, radius * FINGER_DEPTH * sinf(th) };
            addVertex(m, matPoint(frame, local), bone, bone, 1.0f, 1.0f);
        }
        rings++;
    }
    Vec3 top = { 0.0f, end + r1 * tipLength, 0.0f };
    int pole1 = addVertex(m, matPoint(frame, top), bone, bone, 1.0f, 1.0f);
    capBottom(m, pole0, firstRing, CAPSULE_SIDES);
    for (int r = 0; r + 1 < rings; r++) {
        stitchRings(m, firstRing + r * CAPSULE_SIDES, firstRing + (r + 1) * CAPSULE_SIDES,
                    CAPSULE_SIDES);
    }
    capTop(m, pole1, firstRing + (rings - 1) * CAPSULE_SIDES, CAPSULE_SIDES);
    partNormals(m, firstVertex, firstIndex);
}

static void addFinger(MeshOut* m, int finger) {
    const FingerSpec* spec = &FINGERS[finger];
    for (int j = 0; j < 3; j++) {
        int bone = HAND_BONE(finger, j);
        float frame[16];
        handRestFrame(bone, frame);
        float len = spec->length[j];
        float r0 = spec->radius[j];
        float r1 = spec->radius[j + 1];
        if (j < 2) {
            // Round both joints, the next bone's capsule starting where this
            // one's end is centred
            addCapsule(m, frame, bone, 0.0f, len, r0, r1, 1.0f);
        }
        else {
            // The fingertip: the end's centre drawn back so the pad ends at
            // the tip, a little longer than round
            float tip = 1.15f;
            addCapsule(m, frame, bone, 0.0f, len - r1 * tip, r0, r1, tip);
        }
    }
}

// A cross-section of the palm: a rounded rectangle, fuller at the front
typedef struct {
    float y;
    float halfWidth;
    float back;
    float front;
    float alpha;
} PalmSection;

static const PalmSection PALM[] = {
    { -0.044f, 0.0255f, 0.0165f, 0.0170f, 0.0f },
    { -0.028f, 0.0262f, 0.0160f, 0.0168f, 0.45f },
    { -0.012f, 0.0275f, 0.0155f, 0.0172f, 1.0f },
    { 0.006f, 0.0310f, 0.0140f, 0.0185f, 1.0f },
    { 0.028f, 0.0355f, 0.0125f, 0.0180f, 1.0f },
    { 0.050f, 0.0375f, 0.0115f, 0.0165f, 1.0f },
    { 0.068f, 0.0378f, 0.0110f, 0.0145f, 1.0f },
    { 0.080f, 0.0370f, 0.0104f, 0.0120f, 1.0f },
    { 0.087f, 0.0340f, 0.0085f, 0.0090f, 1.0f },
    { 0.091f, 0.0260f, 0.0050f, 0.0050f, 1.0f },
};
#define PALM_SECTIONS ((int)(sizeof(PALM) / sizeof(PALM[0])))
#define PALM_CENTRE_X (-0.0010f)
#define PALM_CENTRE_Z (-0.0020f)
// The knuckle line slopes from the index down to the little finger
#define PALM_KNUCKLE_SLOPE (-0.17f)
// How square the palm's section is: 2 an ellipse, more a box
#define PALM_SQUARENESS 2.6f

static float superAxis(float c) {
    float e = 2.0f / PALM_SQUARENESS;
    return c < 0.0f ? -powf(-c, e) : powf(c, e);
}

static void addPalm(MeshOut* m) {
    int firstVertex = m->nv;
    int firstIndex = m->ni;
    int firstRing = m->nv;
    for (int s = 0; s < PALM_SECTIONS; s++) {
        const PalmSection* sec = &PALM[s];
        float slope = smoothstepf(0.030f, 0.075f, sec->y) * PALM_KNUCKLE_SLOPE;
        for (int j = 0; j < PALM_SIDES; j++) {
            float th = 2.0f * (float)M_PI * (float)j / (float)PALM_SIDES;
            float cx = superAxis(cosf(th));
            float sz = superAxis(sinf(th));
            float x = PALM_CENTRE_X + sec->halfWidth * cx;
            float z = PALM_CENTRE_Z + (sz > 0.0f ? sec->back : sec->front) * sz;
            Vec3 p = { x, sec->y + slope * (x - PALM_CENTRE_X), z };
            addVertex(m, p, HAND_BONE_WRIST, HAND_BONE_WRIST, 1.0f, sec->alpha);
        }
    }
    const PalmSection* last = &PALM[PALM_SECTIONS - 1];
    Vec3 top = { PALM_CENTRE_X, last->y + 0.0012f, PALM_CENTRE_Z };
    int pole = addVertex(m, top, HAND_BONE_WRIST, HAND_BONE_WRIST, 1.0f, 1.0f);
    // The wrist's end closed too, as faded out as the ring round it, so the
    // palm is shut all round and nothing looks into it from below
    Vec3 bottom = { PALM_CENTRE_X, PALM[0].y - 0.0012f, PALM_CENTRE_Z };
    int pole0 = addVertex(m, bottom, HAND_BONE_WRIST, HAND_BONE_WRIST, 1.0f, PALM[0].alpha);
    for (int s = 0; s + 1 < PALM_SECTIONS; s++) {
        stitchRings(m, firstRing + s * PALM_SIDES, firstRing + (s + 1) * PALM_SIDES, PALM_SIDES);
    }
    capBottom(m, pole0, firstRing, PALM_SIDES);
    capTop(m, pole, firstRing + (PALM_SECTIONS - 1) * PALM_SIDES, PALM_SIDES);
    partNormals(m, firstVertex, firstIndex);
}

static void addThumb(MeshOut* m) {
    const FingerSpec* spec = &FINGERS[HAND_THUMB];
    for (int j = 0; j < 3; j++) {
        int bone = HAND_BONE(HAND_THUMB, j);
        float frame[16];
        handRestFrame(bone, frame);
        float len = spec->length[j];
        float r0 = spec->radius[j];
        float r1 = spec->radius[j + 1];
        if (j < 2) {
            addCapsule(m, frame, bone, 0.0f, len, r0, r1, 1.0f);
        }
        else {
            float tip = 1.1f;
            addCapsule(m, frame, bone, 0.0f, len - r1 * tip, r0, r1, tip);
        }
    }
}

int handMeshBuild(float* vertices, int maxVertices, uint16_t* indices, int maxIndices,
                  int* outVertexCount, int* outIndexCount) {
    MeshOut m = { vertices, indices, maxVertices, maxIndices, 0, 0, 0 };
    addPalm(&m);
    addThumb(&m);
    for (int f = HAND_INDEX; f < HAND_FINGERS; f++) {
        addFinger(&m, f);
    }
    if (m.overflow || m.nv > 65535) {
        *outVertexCount = 0;
        *outIndexCount = 0;
        return 0;
    }
    *outVertexCount = m.nv;
    *outIndexCount = m.ni;
    return 1;
}

// ---------------------------------------------------------------------------
// Binary hand.mesh asset parser (see xr_hand.h for the layout)

static uint16_t readLe16(const unsigned char* p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t readLe32(const unsigned char* p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8)
            | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static float readLeF32(const unsigned char* p) {
    uint32_t u = readLe32(p);
    float f;
    memcpy(&f, &u, sizeof(f));
    return f;
}

static uint32_t fnv1aFloat(uint32_t h, float v) {
    if (v == 0.0f) {
        v = 0.0f;  // canonicalize -0.0f
    }
    uint32_t bits = 0;
    memcpy(&bits, &v, sizeof(bits));
    for (int i = 0; i < 4; i++) {
        h ^= (bits >> (i * 8)) & 0xffu;
        h *= 16777619u;
    }
    return h;
}

uint32_t handSkeletonHash(void) {
    uint32_t h = 2166136261u;
    for (int f = 0; f < HAND_FINGERS; f++) {
        h = fnv1aFloat(h, FINGERS[f].knuckle.x);
        h = fnv1aFloat(h, FINGERS[f].knuckle.y);
        h = fnv1aFloat(h, FINGERS[f].knuckle.z);
        h = fnv1aFloat(h, FINGERS[f].fan);
        for (int j = 0; j < 3; j++) {
            h = fnv1aFloat(h, FINGERS[f].length[j]);
        }
    }
    h = fnv1aFloat(h, THUMB_DIR.x);
    h = fnv1aFloat(h, THUMB_DIR.y);
    h = fnv1aFloat(h, THUMB_DIR.z);
    h = fnv1aFloat(h, THUMB_NAIL.x);
    h = fnv1aFloat(h, THUMB_NAIL.y);
    h = fnv1aFloat(h, THUMB_NAIL.z);
    return h;
}

static int rejectHandMesh(int* outVertexCount, int* outIndexCount,
                          const char** outReason, const char* reason) {
    if (outVertexCount != NULL) {
        *outVertexCount = 0;
    }
    if (outIndexCount != NULL) {
        *outIndexCount = 0;
    }
    if (outReason != NULL) {
        *outReason = reason;
    }
    return 0;
}

int handMeshParse(const unsigned char* data, size_t size,
                  float* vertices, int maxVertices,
                  uint16_t* indices, int maxIndices,
                  int* outVertexCount, int* outIndexCount,
                  const char** outReason) {
    if (outReason != NULL) {
        *outReason = NULL;
    }
    if (data == NULL || size == 0) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "missing");
    }
    if (vertices == NULL || indices == NULL || maxVertices <= 0 || maxIndices <= 0) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "bad output buffer");
    }
    if (size < HAND_MESH_HEADER_BYTES) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "truncated header");
    }
    if (memcmp(data, HAND_MESH_MAGIC, 4) != 0) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "bad magic");
    }
    uint32_t version = readLe32(data + 4);
    if (version != HAND_MESH_VERSION) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "unsupported version");
    }
    uint32_t vertexCount = readLe32(data + 8);
    uint32_t indexCount = readLe32(data + 12);
    uint32_t boneCount = readLe32(data + 16);
    uint32_t skeletonHash = readLe32(data + 20);
    if (boneCount != HAND_BONE_COUNT) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "bad bone count");
    }
    if (skeletonHash != handSkeletonHash()) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "skeleton mismatch");
    }
    if (vertexCount == 0 || vertexCount > HAND_MESH_VERTS_MAX
            || vertexCount > (uint32_t)maxVertices || vertexCount > 65535u) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "vertex count out of range");
    }
    if (indexCount == 0 || indexCount % 3u != 0u || indexCount > HAND_MESH_INDICES_MAX
            || indexCount > (uint32_t)maxIndices) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "index count out of range");
    }
    size_t vertexBytes = (size_t)vertexCount * HAND_MESH_VERTEX_BYTES;
    size_t indexBytes = (size_t)indexCount * sizeof(uint16_t);
    if (size - HAND_MESH_HEADER_BYTES != vertexBytes + indexBytes) {
        return rejectHandMesh(outVertexCount, outIndexCount, outReason, "size mismatch");
    }

    // Pass 1: validate every vertex and triangle index before mutating the
    // caller's output buffers, so a rejection leaves vertices/indices intact.
    const unsigned char* vSrc = data + HAND_MESH_HEADER_BYTES;
    const float posMaxSq = HAND_MESH_POS_MAX_M * HAND_MESH_POS_MAX_M;
    for (uint32_t i = 0; i < vertexCount; i++) {
        const unsigned char* rec = vSrc + (size_t)i * HAND_MESH_VERTEX_BYTES;
        float px = readLeF32(rec + 0);
        float py = readLeF32(rec + 4);
        float pz = readLeF32(rec + 8);
        float nx = readLeF32(rec + 12);
        float ny = readLeF32(rec + 16);
        float nz = readLeF32(rec + 20);
        uint8_t b0 = rec[24];
        uint8_t b1 = rec[25];
        uint16_t reserved = readLe16(rec + 26);
        float w0 = readLeF32(rec + 28);
        float w1 = readLeF32(rec + 32);
        float alpha = readLeF32(rec + 36);

        if (!isfinite(px) || !isfinite(py) || !isfinite(pz)
                || !isfinite(nx) || !isfinite(ny) || !isfinite(nz)
                || !isfinite(w0) || !isfinite(w1) || !isfinite(alpha)) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "non-finite vertex");
        }
        if (fabsf(px) > HAND_MESH_POS_MAX_M || fabsf(py) > HAND_MESH_POS_MAX_M
                || fabsf(pz) > HAND_MESH_POS_MAX_M
                || px * px + py * py + pz * pz > posMaxSq) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "position out of range");
        }
        float n2 = nx * nx + ny * ny + nz * nz;
        if (fabsf(n2 - 1.0f) > 1e-2f) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "bad normal");
        }
        if (b0 >= HAND_BONE_COUNT || b1 >= HAND_BONE_COUNT) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "bone index out of range");
        }
        if (reserved != 0) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "non-zero reserved field");
        }
        if (w0 < -1e-4f || w0 > 1.0f + 1e-4f || w1 < -1e-4f || w1 > 1.0f + 1e-4f) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "weight out of range");
        }
        float wSum = w0 + w1;
        if (fabsf(wSum - 1.0f) > 1e-2f) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "weights do not sum to 1");
        }
        if (alpha < 0.0f || alpha > 1.0f) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "alpha out of range");
        }
    }

    const unsigned char* iSrc = vSrc + vertexBytes;
    for (uint32_t i = 0; i < indexCount; i++) {
        uint16_t idx = readLe16(iSrc + (size_t)i * 2);
        if (idx >= vertexCount) {
            return rejectHandMesh(outVertexCount, outIndexCount, outReason, "index out of range");
        }
    }

    // Pass 2: unpack validated vertices and indices into caller buffers
    for (uint32_t i = 0; i < vertexCount; i++) {
        const unsigned char* rec = vSrc + (size_t)i * HAND_MESH_VERTEX_BYTES;
        float px = readLeF32(rec + 0);
        float py = readLeF32(rec + 4);
        float pz = readLeF32(rec + 8);
        float nx = readLeF32(rec + 12);
        float ny = readLeF32(rec + 16);
        float nz = readLeF32(rec + 20);
        uint8_t b0 = rec[24];
        uint8_t b1 = rec[25];
        float w0 = readLeF32(rec + 28);
        float w1 = readLeF32(rec + 32);
        float alpha = readLeF32(rec + 36);

        float invN = 1.0f / sqrtf(nx * nx + ny * ny + nz * nz);
        float wSum = w0 + w1;
        w0 = clamp01(w0 / wSum);
        w1 = 1.0f - w0;
        if (w1 > w0) {
            uint8_t tmpB = b0;
            b0 = b1;
            b1 = tmpB;
            w0 = w1;
        }
        float* dst = vertices + (size_t)i * HAND_VERTEX_FLOATS;
        dst[0] = px;
        dst[1] = py;
        dst[2] = pz;
        dst[3] = nx * invN;
        dst[4] = ny * invN;
        dst[5] = nz * invN;
        dst[6] = (float)b0;
        dst[7] = (float)b1;
        dst[8] = w0;
        dst[9] = alpha;
    }
    for (uint32_t i = 0; i < indexCount; i++) {
        indices[i] = readLe16(iSrc + (size_t)i * 2);
    }

    if (outVertexCount != NULL) {
        *outVertexCount = (int)vertexCount;
    }
    if (outIndexCount != NULL) {
        *outIndexCount = (int)indexCount;
    }
    return 1;
}
