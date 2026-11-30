// Test-only offline swept bounding volumes and exact clearance samplers in the
// controller grip frame. Kept out of the Android APK build (uses malloc and
// iterates dense transition/steering grids). Data-driven: works with both the
// Blender hand.mesh asset and the procedural handMeshBuild() fallback, plus
// whatever controller.room is on disk.
#ifndef HAND_BOUNDS_H
#define HAND_BOUNDS_H

#include "xr_hand.h"
#include "xr_palette.h"

// Axis-aligned bounding volume in the controller grip frame (metres)
typedef struct {
    Vec3 lo;
    Vec3 hi;
} HandBounds;

// Loads and validates a binary hand.mesh asset from disk into caller buffers.
// Returns 1 on success, 0 on failure.
int handBoundsLoadAsset(const char* path, float* vertices, int maxVertices,
                        uint16_t* indices, int maxIndices,
                        int* outVertexCount, int* outIndexCount);

// Pose sets for handSweptBounds (in controller grip frame):
// - HAND_SWEPT_STANDARD: all 13 standard non-hold controller poses plus
//   handSteerIndex extremes across pointing poses
// - HAND_SWEPT_ALL: standard poses (incl. steering) plus palette hold & hold+control variants
// - HAND_SWEPT_HOLD_BODY: non-pinching body of the hold pose (wrist/palm, ring, little)
// - HAND_SWEPT_HOLD: full hold pose alone
// - HAND_SWEPT_STANDARD_TRANSITIONS: HAND_SWEPT_STANDARD plus all pairwise
//   intermediate transition poses and handPoseFilterStep trajectories
#define HAND_SWEPT_STANDARD             0
#define HAND_SWEPT_ALL                  1
#define HAND_SWEPT_HOLD_BODY            2
#define HAND_SWEPT_HOLD                 3
#define HAND_SWEPT_STANDARD_TRANSITIONS 4

// Computes the AABB of a single posed hand using the given vertex buffer
// (HAND_VERTEX_FLOATS stride) in the controller grip frame. When boneMask != 0,
// only vertices whose primary bone bit (1u << bone) is set are included.
int handPoseBoundsMesh(const float* verts, int nv, int leftHand,
                       const HandAngles* angles, unsigned int boneMask,
                       HandBounds* out);

// Convenience wrapper using the procedural handMeshBuild() fallback mesh.
int handPoseBounds(int leftHand, const HandAngles* angles, unsigned int boneMask,
                   HandBounds* out);

// Computes the swept AABB of the given hand mesh across poseSet in the
// controller grip frame. Returns 1 on success, 0 on failure.
int handSweptBoundsMesh(const float* verts, int nv, int leftHand, int poseSet,
                        HandBounds* out);

// Convenience wrapper using the procedural handMeshBuild() fallback mesh.
int handSweptBounds(int leftHand, int poseSet, HandBounds* out);

// Computes the exact minimum 3D Euclidean distance (metres) from every skinned
// vertex of the given hand mesh across all 13 standard poses (plus pairwise
// intermediate transitions + handPoseFilterStep trajectories when
// includeTransitions != 0, and handSteerIndex extremes when includeSteer != 0)
// to the palette (and optional dock strip) rectangle in controller grip space.
// Returns negative on invalid input.
float handSweptMinCardDistMesh(const float* verts, int nv, int leftHand,
                               int includeTransitions, int includeSteer,
                               XrPosef cardPose, float cardW, float cardH,
                               int includeDock);

// Convenience wrapper using the procedural handMeshBuild() fallback mesh.
float handSweptMinCardDist(int leftHand, int includeTransitions, int includeSteer,
                           XrPosef cardPose, float cardW, float cardH, int includeDock);

// Computes the AABB of a controller .room mesh (vertex positions at strideFloats)
// in the controller grip frame (leftHand = 1 mirrors X as controllerModelMatrix does).
// Returns 1 on success, 0 on failure.
int handControllerBounds(const float* roomVerts, int vertexCount, int strideFloats,
                         int leftHand, HandBounds* out);

// Computes the exact minimum 3D Euclidean distance (metres) from every vertex
// of a controller .room mesh to the palette (+ optional dock) rectangle.
float handControllerMinCardDist(const float* roomVerts, int vertexCount, int strideFloats,
                                int leftHand, XrPosef cardPose, float cardW, float cardH,
                                int includeDock);

#endif
