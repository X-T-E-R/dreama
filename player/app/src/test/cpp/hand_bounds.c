#include "hand_bounds.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "xr_shared.h"

int handBoundsLoadAsset(const char* path, float* vertices, int maxVertices,
                        uint16_t* indices, int maxIndices,
                        int* outVertexCount, int* outIndexCount) {
    if (path == NULL) {
        return 0;
    }
    FILE* f = fopen(path, "rb");
    if (f == NULL) {
        return 0;
    }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) {
        fclose(f);
        return 0;
    }
    unsigned char* raw = (unsigned char*)malloc((size_t)sz);
    if (raw == NULL) {
        fclose(f);
        return 0;
    }
    size_t nread = fread(raw, 1, (size_t)sz, f);
    fclose(f);
    if (nread != (size_t)sz) {
        free(raw);
        return 0;
    }
    const char* reason = NULL;
    int ok = handMeshParse(raw, (size_t)sz, vertices, maxVertices,
                           indices, maxIndices, outVertexCount, outIndexCount, &reason);
    free(raw);
    return ok;
}

static Vec3 matPt(const float* m, Vec3 p) {
    Vec3 out = { m[0] * p.x + m[4] * p.y + m[8] * p.z + m[12],
                 m[1] * p.x + m[5] * p.y + m[9] * p.z + m[13],
                 m[2] * p.x + m[6] * p.y + m[10] * p.z + m[14] };
    return out;
}

static float mixf(float a, float b, float t) {
    return a + (b - a) * t;
}

static HandPose lerpPose(const HandPose* a, const HandPose* b, float t) {
    HandPose o;
    o.index = mixf(a->index, b->index, t);
    o.middle = mixf(a->middle, b->middle, t);
    o.ring = mixf(a->ring, b->ring, t);
    o.pinky = mixf(a->pinky, b->pinky, t);
    for (int s = 0; s < HAND_SPOTS; s++) {
        o.thumbOn[s] = mixf(a->thumbOn[s], b->thumbOn[s], t);
    }
    o.pinch = mixf(a->pinch, b->pinch, t);
    o.squeeze = mixf(a->squeeze, b->squeeze, t);
    o.hold = mixf(a->hold, b->hold, t);
    return o;
}

static void boundsInit(HandBounds* b) {
    b->lo = (Vec3){ 1e9f, 1e9f, 1e9f };
    b->hi = (Vec3){ -1e9f, -1e9f, -1e9f };
}

static void boundsAdd(HandBounds* b, Vec3 p) {
    if (p.x < b->lo.x) b->lo.x = p.x;
    if (p.y < b->lo.y) b->lo.y = p.y;
    if (p.z < b->lo.z) b->lo.z = p.z;
    if (p.x > b->hi.x) b->hi.x = p.x;
    if (p.y > b->hi.y) b->hi.y = p.y;
    if (p.z > b->hi.z) b->hi.z = p.z;
}

static int accumPoseBounds(const float* verts, int nv, const float* gripMat,
                           const HandAngles* angles, unsigned int boneMask, HandBounds* b) {
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];
    handPoseBones(angles, world);
    handSkinMatrices(world, skin);
    int any = 0;
    for (int i = 0; i < nv; i++) {
        const float* v = verts + i * HAND_VERTEX_FLOATS;
        if (v[9] < 0.01f) {
            continue;
        }
        int b0 = (int)v[6];
        if (boneMask != 0u
                && (b0 < 0 || b0 >= HAND_BONE_COUNT || ((boneMask & (1u << b0)) == 0u))) {
            continue;
        }
        Vec3 pos, nrm;
        handSkinVertex(v, skin, &pos, &nrm);
        boundsAdd(b, matPt(gripMat, pos));
        any = 1;
    }
    return any;
}

// Distance from a grip-space point to the palette (+ optional dock strip) rectangle
static float pointToCardDist(XrPosef cardPose, float cardW, float cardH, int includeDock,
                             Vec3 ptGrip) {
    Vec3 d = { ptGrip.x - cardPose.position.x,
               ptGrip.y - cardPose.position.y,
               ptGrip.z - cardPose.position.z };
    XrQuaternionf qi = { -cardPose.orientation.x, -cardPose.orientation.y,
                         -cardPose.orientation.z,  cardPose.orientation.w };
    Vec3 loc = quatRotate(qi, d);
    float halfW = cardW * 0.5f;
    float halfH = cardH * 0.5f;
    float topY = halfH + (includeDock ? cardH * ((float)DOCK_TEX_H / (float)PALETTE_TEX_H) : 0.0f);
    float cx = loc.x < -halfW ? -halfW : (loc.x > halfW ? halfW : loc.x);
    float cy = loc.y < -halfH ? -halfH : (loc.y > topY ? topY : loc.y);
    float dx = loc.x - cx;
    float dy = loc.y - cy;
    return sqrtf(dx * dx + dy * dy + loc.z * loc.z);
}

static float poseMinCardDist(const float* verts, int nv, const float* gripMat,
                             const HandAngles* angles, XrPosef cardPose,
                             float cardW, float cardH, int includeDock) {
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];
    handPoseBones(angles, world);
    handSkinMatrices(world, skin);
    float minD = 1e9f;
    for (int i = 0; i < nv; i++) {
        const float* v = verts + i * HAND_VERTEX_FLOATS;
        if (v[9] < 0.01f) {
            continue;
        }
        Vec3 pos, nrm;
        handSkinVertex(v, skin, &pos, &nrm);
        float d = pointToCardDist(cardPose, cardW, cardH, includeDock, matPt(gripMat, pos));
        if (d < minD) {
            minD = d;
        }
    }
    return minD;
}

#define STD_POSE_COUNT 13

static void fillStandardInputs(HandInput stdInputs[STD_POSE_COUNT]) {
    memset(stdInputs, 0, sizeof(HandInput) * STD_POSE_COUNT);
    // 0: relaxed
    // 1: resting (trigger + stick touch)
    stdInputs[1].triggerTouch = 1;
    stdInputs[1].thumbTouch[HAND_SPOT_STICK] = 1;
    // 2: full grip
    stdInputs[2].grip = 1.0f;
    // 3: point (full grip, index lifted, thumb on stick)
    stdInputs[3].grip = 1.0f;
    stdInputs[3].thumbTouch[HAND_SPOT_STICK] = 1;
    // 4: fist (trigger + grip + stick)
    stdInputs[4].trigger = 1.0f;
    stdInputs[4].grip = 1.0f;
    stdInputs[4].triggerTouch = 1;
    stdInputs[4].thumbTouch[HAND_SPOT_STICK] = 1;
    // 5: thumbup (trigger + grip, thumb lifted)
    stdInputs[5].trigger = 1.0f;
    stdInputs[5].grip = 1.0f;
    stdInputs[5].triggerTouch = 1;
    // 6: trigger pulled (thumb resting on stick)
    stdInputs[6].trigger = 1.0f;
    stdInputs[6].triggerTouch = 1;
    stdInputs[6].thumbTouch[HAND_SPOT_STICK] = 1;
    // 7: thumb on stick
    stdInputs[7].thumbTouch[HAND_SPOT_STICK] = 1;
    stdInputs[7].thumbPress[HAND_SPOT_STICK] = 1;
    // 8: thumb on lower button (X/A)
    stdInputs[8].thumbTouch[HAND_SPOT_LOWER] = 1;
    stdInputs[8].thumbPress[HAND_SPOT_LOWER] = 1;
    // 9: thumb on upper button (Y/B)
    stdInputs[9].thumbTouch[HAND_SPOT_UPPER] = 1;
    stdInputs[9].thumbPress[HAND_SPOT_UPPER] = 1;
    // 10: thumb on menu button
    handThumbPresses(0, 0, 0, 1, stdInputs[10].thumbPress);
    // 11: thumbrest touch
    stdInputs[11].thumbrestTouch = 1;
    // 12: no capacitive sensors (all HAND_TOUCH_UNKNOWN)
    stdInputs[12].triggerTouch = HAND_TOUCH_UNKNOWN;
    stdInputs[12].thumbTouch[0] = HAND_TOUCH_UNKNOWN;
    stdInputs[12].thumbTouch[1] = HAND_TOUCH_UNKNOWN;
    stdInputs[12].thumbTouch[2] = HAND_TOUCH_UNKNOWN;
    stdInputs[12].thumbrestTouch = HAND_TOUCH_UNKNOWN;
}

// Samples handSteerIndex across aim directions that saturate +-HAND_AIM_STEER_MAX_RAD
// in both yaw and pitch whenever handPointing(pose) > 0 and index is uncurled.
static void accumSteerBounds(const float* verts, int nv, const float* gripMat, int leftHand,
                             const HandPose* pose, HandBounds* b, int* any) {
    float w = handPointing(pose) * (1.0f - pose->hold);
    if (w <= 0.0f || pose->index >= HAND_AIM_STEER_CURL) {
        return;
    }
    const float anglesRad[3] = { -1.2f, 0.0f, 1.2f };
    for (int yi = 0; yi < 3; yi++) {
        for (int pi = 0; pi < 3; pi++) {
            XrQuaternionf q = quatMul(
                axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, anglesRad[yi]),
                axisAngleQuat((Vec3){ 1.0f, 0.0f, 0.0f }, anglesRad[pi]));
            Vec3 along = handAimDirection(q, leftHand);
            HandAngles ha;
            handPoseAngles(pose, &ha);
            handSteerIndex(&ha, pose->index, along, w);
            *any |= accumPoseBounds(verts, nv, gripMat, &ha, 0u, b);
        }
    }
}

static void checkSteerMinDist(const float* verts, int nv, const float* gripMat, int leftHand,
                              const HandPose* pose, XrPosef cardPose, float cardW, float cardH,
                              int includeDock, float* minD) {
    float w = handPointing(pose) * (1.0f - pose->hold);
    if (w <= 0.0f || pose->index >= HAND_AIM_STEER_CURL) {
        return;
    }
    const float anglesRad[3] = { -1.2f, 0.0f, 1.2f };
    for (int yi = 0; yi < 3; yi++) {
        for (int pi = 0; pi < 3; pi++) {
            XrQuaternionf q = quatMul(
                axisAngleQuat((Vec3){ 0.0f, 1.0f, 0.0f }, anglesRad[yi]),
                axisAngleQuat((Vec3){ 1.0f, 0.0f, 0.0f }, anglesRad[pi]));
            Vec3 along = handAimDirection(q, leftHand);
            HandAngles ha;
            handPoseAngles(pose, &ha);
            handSteerIndex(&ha, pose->index, along, w);
            float d = poseMinCardDist(verts, nv, gripMat, &ha, cardPose, cardW, cardH, includeDock);
            if (d < *minD) {
                *minD = d;
            }
        }
    }
}

int handPoseBoundsMesh(const float* verts, int nv, int leftHand,
                       const HandAngles* angles, unsigned int boneMask,
                       HandBounds* out) {
    if (verts == NULL || nv <= 0 || angles == NULL || out == NULL) {
        return 0;
    }
    float gripMat[16];
    handGripMatrix(leftHand, gripMat);
    boundsInit(out);
    return accumPoseBounds(verts, nv, gripMat, angles, boneMask, out);
}

int handPoseBounds(int leftHand, const HandAngles* angles, unsigned int boneMask,
                   HandBounds* out) {
    if (angles == NULL || out == NULL) {
        return 0;
    }
    float* verts = (float*)malloc(sizeof(float) * HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS);
    uint16_t* indices = (uint16_t*)malloc(sizeof(uint16_t) * HAND_MESH_INDICES_MAX);
    if (verts == NULL || indices == NULL) {
        free(verts);
        free(indices);
        return 0;
    }
    int nv = 0, ni = 0;
    int ok = handMeshBuild(verts, HAND_MESH_VERTS_MAX, indices, HAND_MESH_INDICES_MAX, &nv, &ni);
    free(indices);
    if (!ok || nv <= 0) {
        free(verts);
        return 0;
    }
    int any = handPoseBoundsMesh(verts, nv, leftHand, angles, boneMask, out);
    free(verts);
    return any;
}

int handSweptBoundsMesh(const float* verts, int nv, int leftHand, int poseSet,
                        HandBounds* out) {
    if (verts == NULL || nv <= 0 || out == NULL) {
        return 0;
    }

    float gripMat[16];
    handGripMatrix(leftHand, gripMat);
    boundsInit(out);

    HandInput stdInputs[STD_POSE_COUNT];
    fillStandardInputs(stdInputs);
    HandPose stdPoses[STD_POSE_COUNT];
    for (int i = 0; i < STD_POSE_COUNT; i++) {
        handPoseTarget(&stdInputs[i], &stdPoses[i]);
    }

    // Hold pose + active control variants while holding
    HandInput holdInputs[7];
    memset(holdInputs, 0, sizeof(holdInputs));
    for (int i = 0; i < 7; i++) {
        holdInputs[i].paletteHold = 1;
    }
    holdInputs[1].thumbTouch[HAND_SPOT_STICK] = 1;
    holdInputs[1].thumbPress[HAND_SPOT_STICK] = 1;
    holdInputs[2].thumbTouch[HAND_SPOT_LOWER] = 1;
    holdInputs[2].thumbPress[HAND_SPOT_LOWER] = 1;
    holdInputs[3].thumbTouch[HAND_SPOT_UPPER] = 1;
    holdInputs[3].thumbPress[HAND_SPOT_UPPER] = 1;
    handThumbPresses(0, 0, 0, 1, holdInputs[4].thumbPress);
    holdInputs[5].trigger = 1.0f;
    holdInputs[5].triggerTouch = 1;
    holdInputs[6].grip = 1.0f;

    int any = 0;
    if (poseSet == HAND_SWEPT_STANDARD || poseSet == HAND_SWEPT_ALL
            || poseSet == HAND_SWEPT_STANDARD_TRANSITIONS) {
        for (int i = 0; i < STD_POSE_COUNT; i++) {
            HandAngles ha;
            handPoseAngles(&stdPoses[i], &ha);
            any |= accumPoseBounds(verts, nv, gripMat, &ha, 0u, out);
            accumSteerBounds(verts, nv, gripMat, leftHand, &stdPoses[i], out, &any);
        }
    }
    if (poseSet == HAND_SWEPT_STANDARD_TRANSITIONS) {
        // Pairwise intermediate poses (t = 0.25, 0.50, 0.75) across all standard pairs
        for (int i = 0; i < STD_POSE_COUNT; i++) {
            for (int j = i + 1; j < STD_POSE_COUNT; j++) {
                for (int s = 1; s <= 3; s++) {
                    HandPose hp = lerpPose(&stdPoses[i], &stdPoses[j], (float)s * 0.25f);
                    HandAngles ha;
                    handPoseAngles(&hp, &ha);
                    any |= accumPoseBounds(verts, nv, gripMat, &ha, 0u, out);
                    accumSteerBounds(verts, nv, gripMat, leftHand, &hp, out, &any);
                }
            }
        }
    }
    if (poseSet == HAND_SWEPT_ALL || poseSet == HAND_SWEPT_HOLD) {
        int count = (poseSet == HAND_SWEPT_ALL) ? 7 : 1;
        for (int i = 0; i < count; i++) {
            HandPose hp;
            HandAngles ha;
            handPoseTarget(&holdInputs[i], &hp);
            handPoseAngles(&hp, &ha);
            any |= accumPoseBounds(verts, nv, gripMat, &ha, 0u, out);
        }
    }
    else if (poseSet == HAND_SWEPT_HOLD_BODY) {
        unsigned int bodyMask = (1u << HAND_BONE_WRIST);
        for (int j = 0; j < 3; j++) {
            bodyMask |= (1u << HAND_BONE(HAND_RING, j));
            bodyMask |= (1u << HAND_BONE(HAND_PINKY, j));
        }
        HandPose hp;
        HandAngles ha;
        handPoseTarget(&holdInputs[0], &hp);
        handPoseAngles(&hp, &ha);
        any |= accumPoseBounds(verts, nv, gripMat, &ha, bodyMask, out);
    }

    return any;
}

int handSweptBounds(int leftHand, int poseSet, HandBounds* out) {
    if (out == NULL) {
        return 0;
    }
    float* verts = (float*)malloc(sizeof(float) * HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS);
    uint16_t* indices = (uint16_t*)malloc(sizeof(uint16_t) * HAND_MESH_INDICES_MAX);
    if (verts == NULL || indices == NULL) {
        free(verts);
        free(indices);
        return 0;
    }
    int nv = 0, ni = 0;
    int ok = handMeshBuild(verts, HAND_MESH_VERTS_MAX, indices, HAND_MESH_INDICES_MAX, &nv, &ni);
    free(indices);
    if (!ok || nv <= 0) {
        free(verts);
        return 0;
    }
    int any = handSweptBoundsMesh(verts, nv, leftHand, poseSet, out);
    free(verts);
    return any;
}

float handSweptMinCardDistMesh(const float* verts, int nv, int leftHand,
                               int includeTransitions, int includeSteer,
                               XrPosef cardPose, float cardW, float cardH,
                               int includeDock) {
    if (verts == NULL || nv <= 0) {
        return -1.0f;
    }

    float gripMat[16];
    handGripMatrix(leftHand, gripMat);

    HandInput stdInputs[STD_POSE_COUNT];
    fillStandardInputs(stdInputs);
    HandPose stdPoses[STD_POSE_COUNT];
    for (int i = 0; i < STD_POSE_COUNT; i++) {
        handPoseTarget(&stdInputs[i], &stdPoses[i]);
    }

    float minD = 1e9f;
    for (int i = 0; i < STD_POSE_COUNT; i++) {
        HandAngles ha;
        handPoseAngles(&stdPoses[i], &ha);
        float d = poseMinCardDist(verts, nv, gripMat, &ha, cardPose, cardW, cardH, includeDock);
        if (d < minD) minD = d;
        if (includeSteer) {
            checkSteerMinDist(verts, nv, gripMat, leftHand, &stdPoses[i], cardPose, cardW, cardH,
                              includeDock, &minD);
        }
    }

    if (includeTransitions) {
        // 1. All 13x13 pairwise linear transition intermediates (t = 0.25, 0.50, 0.75)
        for (int i = 0; i < STD_POSE_COUNT; i++) {
            for (int j = i + 1; j < STD_POSE_COUNT; j++) {
                for (int s = 1; s <= 3; s++) {
                    HandPose hp = lerpPose(&stdPoses[i], &stdPoses[j], (float)s * 0.25f);
                    HandAngles ha;
                    handPoseAngles(&hp, &ha);
                    float d = poseMinCardDist(verts, nv, gripMat, &ha, cardPose, cardW, cardH,
                                              includeDock);
                    if (d < minD) minD = d;
                    if (includeSteer) {
                        checkSteerMinDist(verts, nv, gripMat, leftHand, &hp, cardPose, cardW,
                                          cardH, includeDock, &minD);
                    }
                }
            }
        }
        // 2. Real handPoseFilterStep exponential trajectories (different per-finger taus:
        //    middle curls faster than ring/pinky) between open/resting/grip/point/fist/thumbup
        const int keyIdx[] = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9 };
        int nKey = (int)(sizeof(keyIdx) / sizeof(keyIdx[0]));
        for (int a = 0; a < nKey; a++) {
            for (int b = 0; b < nKey; b++) {
                if (a == b) continue;
                HandPoseFilter flt;
                flt.valid = 1;
                flt.pose = stdPoses[keyIdx[a]];
                for (int step = 1; step <= 10; step++) {
                    handPoseFilterStep(&flt, &stdPoses[keyIdx[b]], 0.016f);
                    HandAngles ha;
                    handPoseAngles(&flt.pose, &ha);
                    float d = poseMinCardDist(verts, nv, gripMat, &ha, cardPose, cardW, cardH,
                                              includeDock);
                    if (d < minD) minD = d;
                }
            }
        }
    }

    return minD;
}

float handSweptMinCardDist(int leftHand, int includeTransitions, int includeSteer,
                           XrPosef cardPose, float cardW, float cardH, int includeDock) {
    float* verts = (float*)malloc(sizeof(float) * HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS);
    uint16_t* indices = (uint16_t*)malloc(sizeof(uint16_t) * HAND_MESH_INDICES_MAX);
    if (verts == NULL || indices == NULL) {
        free(verts);
        free(indices);
        return -1.0f;
    }
    int nv = 0, ni = 0;
    int ok = handMeshBuild(verts, HAND_MESH_VERTS_MAX, indices, HAND_MESH_INDICES_MAX, &nv, &ni);
    free(indices);
    if (!ok || nv <= 0) {
        free(verts);
        return -1.0f;
    }
    float minD = handSweptMinCardDistMesh(verts, nv, leftHand, includeTransitions,
                                          includeSteer, cardPose, cardW, cardH, includeDock);
    free(verts);
    return minD;
}

int handControllerBounds(const float* roomVerts, int vertexCount, int strideFloats,
                         int leftHand, HandBounds* out) {
    if (roomVerts == NULL || vertexCount <= 0 || strideFloats < 3 || out == NULL) {
        return 0;
    }
    boundsInit(out);
    float xSign = leftHand ? -1.0f : 1.0f;
    for (int i = 0; i < vertexCount; i++) {
        const float* v = roomVerts + i * strideFloats;
        Vec3 p = { xSign * v[0], v[1], v[2] };
        boundsAdd(out, p);
    }
    return 1;
}

float handControllerMinCardDist(const float* roomVerts, int vertexCount, int strideFloats,
                                int leftHand, XrPosef cardPose, float cardW, float cardH,
                                int includeDock) {
    if (roomVerts == NULL || vertexCount <= 0 || strideFloats < 3) {
        return -1.0f;
    }
    float xSign = leftHand ? -1.0f : 1.0f;
    float minD = 1e9f;
    for (int i = 0; i < vertexCount; i++) {
        const float* v = roomVerts + i * strideFloats;
        Vec3 p = { xSign * v[0], v[1], v[2] };
        float d = pointToCardDist(cardPose, cardW, cardH, includeDock, p);
        if (d < minD) {
            minD = d;
        }
    }
    return minD;
}
