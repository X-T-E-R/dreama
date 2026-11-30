// The hands drawn in place of the controller model: a low poly hand made here
// at load, with a skeleton of sixteen bones, posed from the controller's
// trigger, grip, stick and buttons, each moving the finger that works it,
// and held at the grip the way a real hand holds the controller. Plain arithmetic over values handed in, no GL, no OpenXR calls
// and no context, so the host tests reach all of it and the preview tool
// draws exactly what the headset does.
//
// Hand space, the one the mesh and the skeleton are made in, is a right hand
// laid flat: the wrist at the origin, +y along the fingers, +z out of the back
// of the hand and the thumb toward -x, in metres. The left hand is the same
// hand mirrored across the grip's x, as the controller model is.

#ifndef XR_HAND_H
#define XR_HAND_H

#include <stddef.h>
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
#define HAND_MESH_VERTS_MAX 4096
#define HAND_MESH_INDICES_MAX 24576

// Binary hand mesh asset format (assets/models/hand.mesh), little-endian,
// authored in hand space (right hand laid flat in metres, wrist crease at the
// origin, +y along the fingers, +z out of the back, thumb toward -x; placed
// into OpenXR controller grip space at runtime by handGripMatrix):
//
//   Header (24 bytes):
//     char[4]   magic         "DRMH"
//     uint32    version       1
//     uint32    vertexCount   1 .. HAND_MESH_VERTS_MAX
//     uint32    indexCount    multiple of 3, 3 .. HAND_MESH_INDICES_MAX
//     uint32    boneCount     HAND_BONE_COUNT (16)
//     uint32    skeletonHash  FNV-1a 32-bit hash of the rest skeleton (handSkeletonHash)
//   Vertices (vertexCount * 40 bytes):
//     float32[3] position     (x, y, z) in hand space (metres, |pos| <= HAND_MESH_POS_MAX_M)
//     float32[3] normal       unit outward normal
//     uint8      bone0        primary bone index (0 .. 15)
//     uint8      bone1        secondary bone index (0 .. 15)
//     uint16     reserved     must be 0
//     float32    weight0      in [0, 1]
//     float32    weight1      in [0, 1], weight0 + weight1 ≈ 1
//     float32    alpha        wrist opacity in [0, 1]
//   Indices (indexCount * 2 bytes):
//     uint16[indexCount]      CCW triangle indices, each < vertexCount
#define HAND_MESH_MAGIC "DRMH"
#define HAND_MESH_VERSION 1u
#define HAND_MESH_HEADER_BYTES 24
#define HAND_MESH_VERTEX_BYTES 40
// Maximum Euclidean distance of any hand-space vertex from the wrist origin
#define HAND_MESH_POS_MAX_M 0.3f

// What a controller says it knows. Touch is 1 or 0 where the profile has a
// capacitive sensor for it and it was bound, HAND_TOUCH_UNKNOWN where not.
#define HAND_TOUCH_UNKNOWN (-1)

// The places on the controller's face the thumb works: the stick, the lower
// face button (A on the right controller, X on the left) and the upper one
// (B or Y). Each has a pose of its own, so the thumb is seen on the one it
// is on.
#define HAND_SPOT_STICK 0
#define HAND_SPOT_LOWER 1
#define HAND_SPOT_UPPER 2
#define HAND_SPOTS 3

typedef struct {
    float trigger;
    float grip;
    // The index on the trigger
    int triggerTouch;
    // The thumb on each spot, by its own sensor
    int thumbTouch[HAND_SPOTS];
    // What is at each spot pressed: the stick pushed over or clicked, a
    // button down. The thumb is on it whether or not the controller can feel
    // it.
    int thumbPress[HAND_SPOTS];
    // The thumb on a rest of its own beside the buttons, which only some
    // controllers have: down on the face, but not on anything it works
    int thumbrestTouch;
    // 1 while the hand-mounted palette is up on this hand: blends into a
    // pinch-hold of the card's lower inner corner (thumb pad on the front
    // face, index and middle curled behind, ring and little relaxed).
    // Touching/moving the stick or pressing buttons still moves the thumb to
    // that control; trigger and grip still curl their fingers.
    int paletteHold;
} HandInput;

// The pose as a handful of weights, each 0 to 1, which is what is smoothed
// from frame to frame. The index's curl is 0 off the trigger and 1 round the
// trigger pulled all the way. The other three are the grip's: their curl is
// 0 with the hand relaxed and open, the fingers loose in front of the
// handle, and 1 closed round it. How far the hand is closed also decides
// what an index off the trigger and a thumb off the face do: loose with the
// hand open, a point and a thumb up with it closed.
typedef struct {
    float index;
    float middle;
    float ring;
    float pinky;
    // How far down the thumb is on each spot, together at most 1: 1 on one
    // of them, 0 everywhere lifted off the face, and shared between two while
    // it slides from one to the other
    float thumbOn[HAND_SPOTS];
    // How far the index and thumb have come together: the trigger pulled
    // with the thumb on nothing it works
    float pinch;
    // The grip pressed all the way: the fingers squeeze in a little more
    float squeeze;
    // How far into the palette edge pinch-hold pose (0 normal, 1 holding)
    float hold;
} HandPose;

#define HAND_POSE_FIELDS 10

// Where the index sits off the trigger and resting on it, as curls
#define HAND_INDEX_LIFTED 0.0f
#define HAND_INDEX_ON_TRIGGER 0.30f
// Where the index rests where nothing says whether it is on the trigger
#define HAND_INDEX_UNKNOWN 0.12f
// How far down onto the stick the thumb sits where nothing says whether it
// is touching anything
#define HAND_THUMB_UNKNOWN 0.6f
// Under this the trigger is taken as not pulled at all
#define HAND_TRIGGER_FLOOR 0.02f

// How fast each part follows its target, a time constant in seconds: quick
// enough that a press reads at once, slow enough that a binary touch does not
// snap. The grip's three fingers close one after another, the middle first
// and the little finger last, as a hand closing does.
#define HAND_TAU_FINGER_S 0.040f
#define HAND_TAU_RING_S 0.050f
#define HAND_TAU_PINKY_S 0.060f
#define HAND_TAU_THUMB_S 0.060f
#define HAND_TAU_PINCH_S 0.050f
#define HAND_TAU_SQUEEZE_S 0.080f
#define HAND_TAU_HOLD_S 0.060f
// A frame longer than this, a hitch or the first after a gap, is taken as
// this long, so a hand that comes back never jumps through the whole way
#define HAND_DT_MAX_S 0.1f

typedef struct {
    int valid;
    HandPose pose;
} HandPoseFilter;

// Which spot each control the thumb presses puts it on, for
// HandInput.thumbPress: the stick pushed over or clicked on the stick, A or X
// on the lower button, B or Y on the upper. The left menu button has no pose
// of its own; a thumb pressing it is drawn on the stick, its place at rest on
// the face, and never on X, which it is not pressing. Either way it is busy,
// so a pull meanwhile clicks rather than pinches.
void handThumbPresses(int stick, int lowerButton, int upperButton, int menu,
                      int press[HAND_SPOTS]);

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

// How far the hand is closed, 0 relaxed and open to 1 with the grip's three
// fingers round the handle
float handClosed(const HandPose* pose);

// How much an index off the trigger is a pointing finger rather than a
// loose one, from how far the hand is closed: the weight the ray steers it by
float handPointing(const HandPose* pose);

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
// Deterministic FNV-1a 32-bit digest of the rest skeleton definition
// (FINGERS[].knuckle/fan/length, THUMB_DIR, THUMB_NAIL as IEEE-754 float32),
// embedded in hand.mesh so runtime and tests detect any skeleton drift.
uint32_t handSkeletonHash(void);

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

// Makes the procedural fallback mesh into the arrays given, in the
// HAND_VERTEX_FLOATS layout. Returns 0 if they are too small, which with the
// _MAX sizes they never are.
int handMeshBuild(float* vertices, int maxVertices, uint16_t* indices, int maxIndices,
                  int* outVertexCount, int* outIndexCount);

// Parses and strictly validates a binary hand.mesh asset into the runtime
// HAND_VERTEX_FLOATS / uint16_t arrays. Checks magic, version, bone count,
// exact byte length, vertex/index counts, finite coordinates with
// |position| <= HAND_MESH_POS_MAX_M, unit normals, bone indices <
// HAND_BONE_COUNT, normalized weights summing to ~1, alpha in [0, 1], and
// every triangle index in range. Normalises and orders the two influences so
// the heavier bone is stored first (matching the shader and fit tests).
// Validates all vertices and indices before writing to vertices/indices, so
// on rejection (returns 0, sets *outVertexCount = *outIndexCount = 0 and
// *outReason to a static short description when non-NULL) the caller's
// vertices and indices buffers remain untouched.
int handMeshParse(const unsigned char* data, size_t size,
                  float* vertices, int maxVertices,
                  uint16_t* indices, int maxIndices,
                  int* outVertexCount, int* outIndexCount,
                  const char** outReason);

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
