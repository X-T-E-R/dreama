// The hands drawn in place of the controller model: a low poly hand made here
// at load, with a skeleton of sixteen bones, posed from the controller's
// trigger, grip and thumb and held at the grip the way a real hand holds the
// controller. Plain arithmetic over values handed in, no GL, no OpenXR calls
// and no context, so the host tests reach all of it and the preview tool
// draws exactly what the headset does.
//
// Hand space, the one the mesh and the skeleton are made in, is a right hand
// laid flat: the wrist at the origin, +y along the fingers, +z out of the back
// of the hand and the thumb toward -x, in metres. The left hand is the same
// hand mirrored across the grip's x, as the controller model is.

#ifndef XR_HAND_H
#define XR_HAND_H

#include <stdint.h>
#include "xr_math.h"

// Thumb, index, middle, ring and little finger, in that order
#define HAND_FINGERS 5
#define HAND_THUMB 0
#define HAND_INDEX 1
#define HAND_MIDDLE 2
#define HAND_RING 3
#define HAND_PINKY 4

// The palm, then three bones a finger from the knuckle out: the thumb's
// metacarpal and two phalanges, and each finger's three phalanges
#define HAND_BONE_WRIST 0
#define HAND_BONE(finger, joint) (1 + (finger) * 3 + (joint))
#define HAND_BONE_COUNT 16

// A vertex as the buffer holds it: position, normal, the two bones it follows
// (as floats, for a vertex attribute), the first bone's weight (the second
// has the rest) and how opaque it is, which fades the wrist out
#define HAND_VERTEX_FLOATS 10
#define HAND_MESH_VERTS_MAX 2400
#define HAND_MESH_INDICES_MAX 15000

// What a controller says it knows. Touch is 1 or 0 where the profile has a
// capacitive sensor for it and it was bound, HAND_TOUCH_UNKNOWN where not.
#define HAND_TOUCH_UNKNOWN (-1)

typedef struct {
    float trigger;
    float grip;
    // The index on the trigger, and the thumb on the stick or a face button
    int triggerTouch;
    int thumbTouch;
    // A face button or the stick pressed, or the stick pushed over: the thumb
    // is on them whether or not the controller can feel it
    int thumbPress;
    // The thumb on a rest of its own beside the buttons, which only some
    // controllers have: down on the face, but not on anything it works
    int thumbrestTouch;
} HandInput;

// The pose as a handful of weights, each 0 to 1, which is what is smoothed
// from frame to frame. The index's curl is 0 straight out and 1 round the
// trigger pulled all the way. The other three never leave the handle: their
// curl is 0 lying on it, as a hand holds a controller, and 1 gripping it.
typedef struct {
    float index;
    float middle;
    float ring;
    float pinky;
    // 1 with the thumb down on the face of the controller, 0 lifted off it
    float thumbRest;
    // How far the index and thumb have come together: the trigger pulled
    // with the thumb on nothing it works
    float pinch;
    // The grip pressed all the way: the fingers squeeze in a little more
    float squeeze;
} HandPose;

#define HAND_POSE_FIELDS 7

// Where the index sits off the trigger and resting on it, as curls
#define HAND_INDEX_LIFTED 0.0f
#define HAND_INDEX_ON_TRIGGER 0.30f
// Where the index rests where nothing says whether it is on the trigger
#define HAND_INDEX_UNKNOWN 0.12f
// How far down the thumb sits where nothing says whether it is touching
#define HAND_THUMB_UNKNOWN 0.6f
// Under this the trigger is taken as not pulled at all
#define HAND_TRIGGER_FLOOR 0.02f

// How fast each part follows its target, a time constant in seconds: quick
// enough that a press reads at once, slow enough that a binary touch does not
// snap
#define HAND_TAU_FINGER_S 0.040f
#define HAND_TAU_THUMB_S 0.060f
#define HAND_TAU_PINCH_S 0.050f
#define HAND_TAU_SQUEEZE_S 0.080f
// A frame longer than this, a hitch or the first after a gap, is taken as
// this long, so a hand that comes back never jumps through the whole way
#define HAND_DT_MAX_S 0.1f

typedef struct {
    int valid;
    HandPose pose;
} HandPoseFilter;

// The pose the controller asks for this frame
void handPoseTarget(const HandInput* in, HandPose* out);

// One step of the smoothing toward target, dt seconds on from the last. The
// first step after the filter is cleared lands on the target.
void handPoseFilterStep(HandPoseFilter* filter, const HandPose* target, float dt);

// Each bone's turn against its rest: flexion toward the palm, spread toward
// the thumb side and twist about the bone, in radians
typedef struct {
    float flex[HAND_BONE_COUNT];
    float spread[HAND_BONE_COUNT];
    float twist[HAND_BONE_COUNT];
} HandAngles;

void handPoseAngles(const HandPose* pose, HandAngles* out);

// How far the index's knuckle may be turned to lay a pointing finger along
// the ray, and how straight the finger has to be before it is
#define HAND_AIM_STEER_MAX_RAD 0.42f
#define HAND_AIM_STEER_CURL 0.5f

// The direction the aim pose points (its -z), given in grip space, as hand
// space sees it for that hand
Vec3 handAimDirection(XrQuaternionf aimInGrip, int leftHand);

// Turns the index's knuckle so a straight index lies along aimDir (hand
// space), by at most HAND_AIM_STEER_MAX_RAD in each of its two axes, and only
// as far as the finger is straight: a curled index is left where it is.
// weight scales the whole of it, 0 where there is no aim pose.
void handSteerIndex(HandAngles* angles, float indexCurl, Vec3 aimDir, float weight);

// The skeleton. A bone's frame has +y along it, +z out of its back (the nail
// side) and +x the third axis, at the joint it turns about. World here is
// hand space. Matrices are column major 4x4, as the renderer's are.
void handRestFrame(int bone, float* out16);
int handBoneParent(int bone);
float handBoneLength(int bone);

// Every bone's frame posed by these angles
void handPoseBones(const HandAngles* angles, float world[HAND_BONE_COUNT][16]);

// What each bone moves its vertices by: its posed frame after its rest one
// undone, the matrices the vertex shader blends
void handSkinMatrices(const float world[HAND_BONE_COUNT][16], float skin[HAND_BONE_COUNT][16]);

// Where the tip of a finger is, posed
Vec3 handFingerTip(const float world[HAND_BONE_COUNT][16], int finger);

// One vertex of the mesh as the shader moves it: the two bones blended by
// its weight, the position and the normal
void handSkinVertex(const float* vertex, const float skin[HAND_BONE_COUNT][16], Vec3* outPos,
                    Vec3* outNormal);

// Makes the mesh into the arrays given, in the HAND_VERTEX_FLOATS layout.
// Returns 0 if they are too small, which with the _MAX sizes they never are.
int handMeshBuild(float* vertices, int maxVertices, uint16_t* indices, int maxIndices,
                  int* outVertexCount, int* outIndexCount);

// Hand space to grip space for one hand: the right hand placed round the
// handle, mirrored across the grip's x for the left. Its 3x3 is a turn and at
// most a mirror, so it carries the normals as it is.
void handGripMatrix(int leftHand, float* out16);

// Hand space to the space the grip pose is given in
void handModelMatrix(XrPosef grip, int leftHand, float* out16);

// The depth pass, which keeps the far side of a hand from showing through
// its near side, leaves out what of the mesh is less opaque than this: the
// wrist fading into nothing, which would otherwise hide the other hand, or
// the picture, behind a part that is barely drawn
#define HAND_DEPTH_ALPHA_CUT 0.5f

// How opaque a hand that came into view sinceS seconds ago is drawn
#define HAND_FADE_IN_S 0.12f
float handFadeIn(float sinceS);

#endif
