// Draws the hands on the desktop, the way the headset does, into PNG files:
// the same mesh, the same skeleton and skinning, the same placement on the
// grip and the same shading as the hand shader, rasterised in software. One
// image per pose, from where the wearer sees it and from round about, with
// the bundled controller drawn into the hand on a second row so the fit can
// be checked against it.
//
//     make -C app/src/test/cpp hand-preview
//
// writes app/build/hand-preview/*.png. Not a test: it checks nothing, it is
// there to be looked at.

#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#include "xr_hand.h"
#include "xr_roommesh.h"

#define VIEW_PX 420

typedef struct {
    int w, h;
    float* rgb;
    float* depth;
} Image;

static Image imageMake(int w, int h, float r, float g, float b) {
    Image im = { w, h, malloc((size_t)w * h * 3 * sizeof(float)),
                 malloc((size_t)w * h * sizeof(float)) };
    for (int i = 0; i < w * h; i++) {
        im.rgb[i * 3] = r;
        im.rgb[i * 3 + 1] = g;
        im.rgb[i * 3 + 2] = b;
        im.depth[i] = 1e30f;
    }
    return im;
}

static void clearDepth(Image* im) {
    for (int i = 0; i < im->w * im->h; i++) {
        im->depth[i] = 1e30f;
    }
}

// ---------------------------------------------------------------------------
// PNG, stored rather than deflated: big, but nothing to link

static uint32_t crcTable[256];

static void crcInit(void) {
    for (uint32_t n = 0; n < 256; n++) {
        uint32_t c = n;
        for (int k = 0; k < 8; k++) {
            c = (c & 1) ? 0xedb88320u ^ (c >> 1) : c >> 1;
        }
        crcTable[n] = c;
    }
}

static uint32_t crc(uint32_t c, const unsigned char* buf, size_t len) {
    c ^= 0xffffffffu;
    for (size_t i = 0; i < len; i++) {
        c = crcTable[(c ^ buf[i]) & 0xff] ^ (c >> 8);
    }
    return c ^ 0xffffffffu;
}

static void put32(unsigned char* p, uint32_t v) {
    p[0] = (unsigned char)(v >> 24);
    p[1] = (unsigned char)(v >> 16);
    p[2] = (unsigned char)(v >> 8);
    p[3] = (unsigned char)v;
}

static void chunk(FILE* f, const char* type, const unsigned char* data, uint32_t len) {
    unsigned char head[8];
    put32(head, len);
    memcpy(head + 4, type, 4);
    fwrite(head, 1, 8, f);
    if (len > 0) {
        fwrite(data, 1, len, f);
    }
    uint32_t c = crc(0, (const unsigned char*)type, 4);
    c = crc(c, data, len);
    unsigned char tail[4];
    put32(tail, c);
    fwrite(tail, 1, 4, f);
}

static int writePng(const char* path, const Image* im) {
    FILE* f = fopen(path, "wb");
    if (f == NULL) {
        fprintf(stderr, "cannot write %s: %s\n", path, strerror(errno));
        return 0;
    }
    static const unsigned char sig[8] = { 137, 80, 78, 71, 13, 10, 26, 10 };
    fwrite(sig, 1, 8, f);
    unsigned char ihdr[13];
    put32(ihdr, (uint32_t)im->w);
    put32(ihdr + 4, (uint32_t)im->h);
    ihdr[8] = 8;
    ihdr[9] = 2;
    ihdr[10] = ihdr[11] = ihdr[12] = 0;
    chunk(f, "IHDR", ihdr, 13);

    size_t row = (size_t)im->w * 3 + 1;
    size_t raw = row * im->h;
    unsigned char* pixels = malloc(raw);
    for (int y = 0; y < im->h; y++) {
        pixels[y * row] = 0;
        for (int x = 0; x < im->w; x++) {
            for (int c = 0; c < 3; c++) {
                float v = im->rgb[((size_t)y * im->w + x) * 3 + c];
                v = v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
                pixels[y * row + 1 + x * 3 + c] = (unsigned char)(v * 255.0f + 0.5f);
            }
        }
    }
    size_t blocks = (raw + 65534) / 65535;
    size_t zlen = 2 + raw + blocks * 5 + 4;
    unsigned char* z = malloc(zlen);
    size_t o = 0;
    z[o++] = 0x78;
    z[o++] = 0x01;
    uint32_t a = 1, b = 0;
    for (size_t i = 0; i < raw; i++) {
        a = (a + pixels[i]) % 65521;
        b = (b + a) % 65521;
    }
    for (size_t at = 0; at < raw; at += 65535) {
        size_t n = raw - at < 65535 ? raw - at : 65535;
        z[o++] = at + n >= raw ? 1 : 0;
        z[o++] = (unsigned char)(n & 0xff);
        z[o++] = (unsigned char)(n >> 8);
        z[o++] = (unsigned char)(~n & 0xff);
        z[o++] = (unsigned char)((~n >> 8) & 0xff);
        memcpy(z + o, pixels + at, n);
        o += n;
    }
    put32(z + o, (b << 16) | a);
    o += 4;
    chunk(f, "IDAT", z, (uint32_t)o);
    chunk(f, "IEND", NULL, 0);
    free(z);
    free(pixels);
    fclose(f);
    return 1;
}

// ---------------------------------------------------------------------------
// The camera and the rasteriser

typedef struct {
    float view[16];
    float proj[16];
    Vec3 eye;
    int x0, y0, w, h;
} Camera;

static Camera cameraLookAt(Vec3 eye, Vec3 at, Vec3 up, float fovDeg, int x0, int y0, int w,
                           int h) {
    Camera cam;
    Vec3 f = vecNorm(vecSub(at, eye));
    Vec3 s = vecNorm(vecCross(f, up));
    Vec3 u = vecCross(s, f);
    float* v = cam.view;
    v[0] = s.x; v[4] = s.y; v[8] = s.z; v[12] = -vecDot(s, eye);
    v[1] = u.x; v[5] = u.y; v[9] = u.z; v[13] = -vecDot(u, eye);
    v[2] = -f.x; v[6] = -f.y; v[10] = -f.z; v[14] = vecDot(f, eye);
    v[3] = v[7] = v[11] = 0.0f;
    v[15] = 1.0f;
    float half = tanf(fovDeg * (float)M_PI / 360.0f);
    XrFovf fov = { -atanf(half), atanf(half), atanf(half), -atanf(half) };
    projectionFromFov(cam.proj, fov, 0.05f, 10.0f);
    cam.eye = eye;
    cam.x0 = x0;
    cam.y0 = y0;
    cam.w = w;
    cam.h = h;
    return cam;
}

typedef struct {
    Vec3 pos;
    Vec3 normal;
    Vec3 color;
    float alpha;
} DrawVertex;

// The hand shader's look, in the same gamma encoded terms as the GLSL in
// xr_shaders.c (HAND_FRAGMENT_SRC)
static void shadeHand(Vec3 n, Vec3 toEye, float vertexAlpha, float* outRgb, float* outA) {
    n = vecNorm(n);
    toEye = vecNorm(toEye);
    Vec3 key = vecNorm((Vec3){ -0.30f, 0.80f, 0.50f });
    float wrap = (vecDot(n, key) + 0.6f) / 1.6f;
    wrap = wrap < 0.0f ? 0.0f : wrap;
    float sky = n.y * 0.5f + 0.5f;
    float facing = vecDot(n, toEye);
    facing = facing < 0.0f ? 0.0f : (facing > 1.0f ? 1.0f : facing);
    float fres = powf(1.0f - facing, 3.0f);
    Vec3 base = { 0.80f, 0.78f, 0.76f };
    Vec3 ground = { 0.52f, 0.50f, 0.50f };
    Vec3 skyCol = { 0.70f, 0.72f, 0.76f };
    float ambR = ground.x + (skyCol.x - ground.x) * sky;
    float ambG = ground.y + (skyCol.y - ground.y) * sky;
    float ambB = ground.z + (skyCol.z - ground.z) * sky;
    float light = 0.62f * wrap;
    float rgb[3] = { base.x * (ambR * 0.55f + light) + 0.30f * fres,
                     base.y * (ambG * 0.55f + light) + 0.31f * fres,
                     base.z * (ambB * 0.55f + light) + 0.33f * fres };
    float a = (0.94f - 0.40f * fres) * vertexAlpha;
    for (int c = 0; c < 3; c++) {
        outRgb[c] = rgb[c];
    }
    *outA = a;
}

// The controller model's look, MODEL_VERTEX_SRC
static void shadeModel(Vec3 n, Vec3 color, float* outRgb, float* outA) {
    n = vecNorm(n);
    Vec3 key = { -0.303f, 0.808f, 0.505f };
    float d = vecDot(n, key);
    float lit = 0.45f + 0.55f * (d > 0.0f ? d : 0.0f);
    outRgb[0] = color.x * lit;
    outRgb[1] = color.y * lit;
    outRgb[2] = color.z * lit;
    *outA = 1.0f;
}

static Vec3 project(const Camera* cam, Vec3 p, float* outW) {
    float vp[16];
    matMul(vp, cam->proj, cam->view);
    float x = vp[0] * p.x + vp[4] * p.y + vp[8] * p.z + vp[12];
    float y = vp[1] * p.x + vp[5] * p.y + vp[9] * p.z + vp[13];
    float z = vp[2] * p.x + vp[6] * p.y + vp[10] * p.z + vp[14];
    float w = vp[3] * p.x + vp[7] * p.y + vp[11] * p.z + vp[15];
    *outW = w;
    Vec3 s = { cam->x0 + (x / w * 0.5f + 0.5f) * cam->w,
               cam->y0 + (0.5f - y / w * 0.5f) * cam->h, z / w };
    return s;
}

// The controller model in one opaque pass; a hand in the headset's two, its
// depth first, where the mesh is at least HAND_DEPTH_ALPHA_CUT opaque, then
// its colour where it is the nearest thing
#define PASS_MODEL 0
#define PASS_HAND_DEPTH 1
#define PASS_HAND_COLOUR 2

// Triangles with a depth test and, for the hand, premultiplied blending over
// what is there, both faces culled as the headset culls them: counter
// clockwise in front, clockwise where mirror says the hand is mirrored
static void drawTriangles(Image* im, const Camera* cam, const DrawVertex* v, const uint32_t* idx,
                          int indexCount, int pass, int mirror) {
    int hand = pass != PASS_MODEL;
    for (int t = 0; t + 2 < indexCount; t += 3) {
        const DrawVertex* tv[3] = { &v[idx[t]], &v[idx[t + 1]], &v[idx[t + 2]] };
        Vec3 s[3];
        int behind = 0;
        for (int k = 0; k < 3; k++) {
            float w;
            s[k] = project(cam, tv[k]->pos, &w);
            if (w <= 0.0f) {
                behind = 1;
            }
        }
        if (behind) {
            continue;
        }
        // Screen y runs down, so counter clockwise in GL is negative here
        float area = (s[1].x - s[0].x) * (s[2].y - s[0].y) - (s[2].x - s[0].x) * (s[1].y - s[0].y);
        if (hand && ((area >= 0.0f) != (mirror != 0))) {
            continue;
        }
        if (fabsf(area) < 1e-9f) {
            continue;
        }
        int minX = (int)floorf(fminf(s[0].x, fminf(s[1].x, s[2].x)));
        int maxX = (int)ceilf(fmaxf(s[0].x, fmaxf(s[1].x, s[2].x)));
        int minY = (int)floorf(fminf(s[0].y, fminf(s[1].y, s[2].y)));
        int maxY = (int)ceilf(fmaxf(s[0].y, fmaxf(s[1].y, s[2].y)));
        if (minX < cam->x0) minX = cam->x0;
        if (minY < cam->y0) minY = cam->y0;
        if (maxX > cam->x0 + cam->w - 1) maxX = cam->x0 + cam->w - 1;
        if (maxY > cam->y0 + cam->h - 1) maxY = cam->y0 + cam->h - 1;
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                float px = x + 0.5f, py = y + 0.5f;
                float w0 = (s[1].x - px) * (s[2].y - py) - (s[2].x - px) * (s[1].y - py);
                float w1 = (s[2].x - px) * (s[0].y - py) - (s[0].x - px) * (s[2].y - py);
                float w2 = (s[0].x - px) * (s[1].y - py) - (s[1].x - px) * (s[0].y - py);
                w0 /= area;
                w1 /= area;
                w2 /= area;
                if (w0 < 0.0f || w1 < 0.0f || w2 < 0.0f) {
                    continue;
                }
                float z = w0 * s[0].z + w1 * s[1].z + w2 * s[2].z;
                size_t at = (size_t)y * im->w + x;
                // GL_LESS, and GL_LEQUAL for the colour over the hand's depth
                if (pass == PASS_HAND_COLOUR ? z > im->depth[at] : z >= im->depth[at]) {
                    continue;
                }
                if (pass == PASS_HAND_DEPTH) {
                    float va = w0 * tv[0]->alpha + w1 * tv[1]->alpha + w2 * tv[2]->alpha;
                    if (va >= HAND_DEPTH_ALPHA_CUT) {
                        im->depth[at] = z;
                    }
                    continue;
                }
                Vec3 n = { w0 * tv[0]->normal.x + w1 * tv[1]->normal.x + w2 * tv[2]->normal.x,
                           w0 * tv[0]->normal.y + w1 * tv[1]->normal.y + w2 * tv[2]->normal.y,
                           w0 * tv[0]->normal.z + w1 * tv[1]->normal.z + w2 * tv[2]->normal.z };
                Vec3 p = { w0 * tv[0]->pos.x + w1 * tv[1]->pos.x + w2 * tv[2]->pos.x,
                           w0 * tv[0]->pos.y + w1 * tv[1]->pos.y + w2 * tv[2]->pos.y,
                           w0 * tv[0]->pos.z + w1 * tv[1]->pos.z + w2 * tv[2]->pos.z };
                float rgb[3], a;
                if (hand) {
                    float va = w0 * tv[0]->alpha + w1 * tv[1]->alpha + w2 * tv[2]->alpha;
                    shadeHand(n, vecSub(cam->eye, p), va, rgb, &a);
                    if (a < 0.02f) {
                        continue;
                    }
                }
                else {
                    Vec3 col = { w0 * tv[0]->color.x + w1 * tv[1]->color.x + w2 * tv[2]->color.x,
                                 w0 * tv[0]->color.y + w1 * tv[1]->color.y + w2 * tv[2]->color.y,
                                 w0 * tv[0]->color.z + w1 * tv[1]->color.z + w2 * tv[2]->color.z };
                    shadeModel(n, col, rgb, &a);
                    im->depth[at] = z;
                }
                for (int c = 0; c < 3; c++) {
                    im->rgb[at * 3 + c] = rgb[c] * a + im->rgb[at * 3 + c] * (1.0f - a);
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// The scene: the wearer's hands where a controller is usually held

static float handVerts[HAND_MESH_VERTS_MAX * HAND_VERTEX_FLOATS];
static uint16_t handIdx16[HAND_MESH_INDICES_MAX];
static uint32_t handIdx[HAND_MESH_INDICES_MAX];
static int handVertexCount, handIndexCount;

static DrawVertex* modelVerts;
static uint32_t* modelIdx;
static int modelVertexCount, modelIndexCount;

// A grip held out in front of the wearer, the controller pointing ahead with
// its top tipped a little back toward the wearer. The grip's frame is the
// one the bundled controller model is drawn in: +y up out of the top, -z
// ahead past the trigger.
static XrPosef gripPose(int left) {
    float pitch = 10.0f * (float)M_PI / 180.0f;
    Vec3 x = { 1.0f, 0.0f, 0.0f };
    Vec3 y = { 0.0f, cosf(pitch), sinf(pitch) };
    Vec3 z = vecCross(x, y);
    XrPosef pose;
    pose.orientation = quatFromBasis(x, y, z);
    pose.position.x = left ? -0.17f : 0.17f;
    pose.position.y = 1.05f;
    pose.position.z = -0.38f;
    return pose;
}

static Vec3 poseApply(XrPosef pose, Vec3 p) {
    Vec3 r = quatRotate(pose.orientation, p);
    Vec3 out = { r.x + pose.position.x, r.y + pose.position.y, r.z + pose.position.z };
    return out;
}

// One of a hand's two passes, PASS_HAND_DEPTH or PASS_HAND_COLOUR
static void drawHand(Image* im, const Camera* cam, const HandPose* pose, int left,
                     XrPosef grip, const Vec3* aimGrip, int pass) {
    HandAngles angles;
    handPoseAngles(pose, &angles);
    if (aimGrip != NULL) {
        XrQuaternionf q = { 0.0f, 0.0f, 0.0f, 1.0f };
        // The aim as a turn of the grip's -z onto aimGrip
        Vec3 fwd = { 0.0f, 0.0f, -1.0f };
        Vec3 a = vecNorm(*aimGrip);
        Vec3 axis = vecCross(fwd, a);
        float s = sqrtf(vecDot(axis, axis));
        if (s > 1e-6f) {
            q = axisAngleQuat(vecNorm(axis), atan2f(s, vecDot(fwd, a)));
        }
        handSteerIndex(&angles, pose->index, handAimDirection(q, left), handPointing(pose));
    }
    float world[HAND_BONE_COUNT][16], skin[HAND_BONE_COUNT][16];
    handPoseBones(&angles, world);
    handSkinMatrices(world, skin);
    float model[16];
    handModelMatrix(grip, left, model);
    static DrawVertex out[HAND_MESH_VERTS_MAX];
    for (int i = 0; i < handVertexCount; i++) {
        Vec3 p, n;
        handSkinVertex(handVerts + (size_t)i * HAND_VERTEX_FLOATS, skin, &p, &n);
        Vec3 wp = { model[0] * p.x + model[4] * p.y + model[8] * p.z + model[12],
                    model[1] * p.x + model[5] * p.y + model[9] * p.z + model[13],
                    model[2] * p.x + model[6] * p.y + model[10] * p.z + model[14] };
        Vec3 wn = { model[0] * n.x + model[4] * n.y + model[8] * n.z,
                    model[1] * n.x + model[5] * n.y + model[9] * n.z,
                    model[2] * n.x + model[6] * n.y + model[10] * n.z };
        out[i].pos = wp;
        out[i].normal = wn;
        out[i].alpha = handVerts[(size_t)i * HAND_VERTEX_FLOATS + 9];
    }
    drawTriangles(im, cam, out, handIdx, handIndexCount, pass, left);
}

static void drawModel(Image* im, const Camera* cam, int left, XrPosef grip) {
    if (modelVerts == NULL) {
        return;
    }
    static DrawVertex* out;
    if (out == NULL) {
        out = malloc((size_t)modelVertexCount * sizeof(DrawVertex));
    }
    for (int i = 0; i < modelVertexCount; i++) {
        Vec3 p = modelVerts[i].pos, n = modelVerts[i].normal;
        if (left) {
            p.x = -p.x;
            n.x = -n.x;
        }
        out[i].pos = poseApply(grip, p);
        out[i].normal = quatRotate(grip.orientation, n);
        out[i].color = modelVerts[i].color;
        out[i].alpha = 1.0f;
    }
    drawTriangles(im, cam, out, modelIdx, modelIndexCount, PASS_MODEL, 0);
}

static int loadModel(const char* path) {
    FILE* f = fopen(path, "rb");
    if (f == NULL) {
        fprintf(stderr, "no controller model at %s, the fit row is left out\n", path);
        return 0;
    }
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    unsigned char* data = malloc((size_t)size);
    if (fread(data, 1, (size_t)size, f) != (size_t)size) {
        fclose(f);
        free(data);
        return 0;
    }
    fclose(f);
    RoomMeshInfo info;
    if (!roomMeshParse(data, (size_t)size, &info)) {
        fprintf(stderr, "%s is not a mesh\n", path);
        free(data);
        return 0;
    }
    modelVertexCount = (int)info.vertexCount;
    modelIndexCount = (int)info.indexCount;
    modelVerts = malloc((size_t)modelVertexCount * sizeof(DrawVertex));
    modelIdx = malloc((size_t)modelIndexCount * sizeof(uint32_t));
    const float* fv = (const float*)(data + info.vertexOffset);
    for (int i = 0; i < modelVertexCount; i++) {
        const float* s = fv + (size_t)i * ROOM_MESH_VERTEX_FLOATS;
        modelVerts[i].pos = (Vec3){ s[0], s[1], s[2] };
        modelVerts[i].normal = (Vec3){ s[3], s[4], s[5] };
        modelVerts[i].color = (Vec3){ s[8], s[9], s[10] };
        modelVerts[i].alpha = 1.0f;
    }
    memcpy(modelIdx, data + info.indexOffset, (size_t)modelIndexCount * sizeof(uint32_t));
    free(data);
    return 1;
}

// ---------------------------------------------------------------------------

typedef struct {
    const char* name;
    HandInput input;
} PoseCase;

// A controller with touch sensing and no thumb rest, as PICO's are: the
// trigger, the grip, the index on the trigger and the thumb on the stick, the
// lower button (A or X) and the upper (B or Y), with nothing pressed
#define UNK HAND_TOUCH_UNKNOWN
#define IN(trigger, grip, onTrigger, onStick, onLower, onUpper) \
    { (trigger), (grip), (onTrigger), { (onStick), (onLower), (onUpper) }, { 0, 0, 0 }, UNK }

static const PoseCase CASES[] = {
    // Nothing touched or pressed: an open hand at rest, the fingers loose in
    // front of the handle, the thumb loose beside the face
    { "relaxed", IN(0.0f, 0.0f, 0, 0, 0, 0) },
    // Pressing the grip closes the middle, ring and little fingers one after
    // another, from open to round the handle
    { "grip25", IN(0.0f, 0.25f, 0, 0, 0, 0) },
    { "grip50", IN(0.0f, 0.5f, 0, 0, 0, 0) },
    { "grip75", IN(0.0f, 0.75f, 0, 0, 0, 0) },
    // Index on the trigger, thumb on the stick: how the controller is held
    { "resting", IN(0.0f, 0.0f, 1, 1, 0, 0) },
    // The thumb on each face button, each its own place
    { "thumb-lower", IN(0.0f, 0.0f, 1, 0, 1, 0) },
    { "thumb-upper", IN(0.0f, 0.0f, 1, 0, 0, 1) },
    // Grip closed, index off the trigger, thumb on the stick: pointing
    { "point", IN(0.0f, 1.0f, 0, 1, 0, 0) },
    // Grip and trigger closed with the thumb on the stick: a fist
    { "fist", IN(1.0f, 1.0f, 1, 1, 0, 0) },
    // Grip and trigger closed, the thumb lifted: a thumb up
    { "thumbup", IN(1.0f, 1.0f, 1, 0, 0, 0) },
    // Trigger pulled with the thumb on the stick: a click, the thumb stays
    { "click", IN(1.0f, 0.0f, 1, 1, 0, 0) },
    // Trigger pulled with the thumb lifted off everything, grip open: a pinch
    { "pinch", IN(1.0f, 0.0f, 1, 0, 0, 0) },
    // Half the trigger with the thumb lifted: half way into the pinch
    { "halfpinch", IN(0.5f, 0.0f, 1, 0, 0, 0) },
    // Half a trigger, half a grip, thumb on the stick
    { "half", IN(0.5f, 0.5f, 1, 1, 0, 0) },
    // A runtime with no touch sensing and nothing pressed: the thumb hovers
    // over the stick
    { "notouch", IN(0.0f, 0.0f, UNK, UNK, UNK, UNK) },
};
#define CASE_COUNT ((int)(sizeof(CASES) / sizeof(CASES[0])))

static HandPose poseFor(const HandInput* in) {
    HandPose target;
    handPoseTarget(in, &target);
    // Run the filter long enough to settle, as the headset would
    HandPoseFilter filter = { 0 };
    HandPose start;
    HandInput idle = IN(0.0f, 0.0f, 0, 0, 0, 0);
    handPoseTarget(&idle, &start);
    handPoseFilterStep(&filter, &start, 0.0f);
    for (int i = 0; i < 90; i++) {
        handPoseFilterStep(&filter, &target, 1.0f / 90.0f);
    }
    return filter.pose;
}

// Where the views of one hand are taken from, round the grip
static void viewsOfRight(Camera* cams, int row) {
    XrPosef grip = gripPose(0);
    Vec3 c = poseApply(grip, (Vec3){ 0.0f, -0.005f, 0.015f });
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    // The wearer's own eye, behind and above
    Vec3 eye = { 0.04f, 1.62f, 0.02f };
    cams[0] = cameraLookAt(eye, c, up, 22.0f, 0, row * VIEW_PX, VIEW_PX, VIEW_PX);
    // From the right, the back of the hand
    Vec3 side = { c.x + 0.50f, c.y + 0.05f, c.z + 0.02f };
    cams[1] = cameraLookAt(side, c, up, 30.0f, VIEW_PX, row * VIEW_PX, VIEW_PX, VIEW_PX);
    // From the left, the palm and the fingers round the handle
    Vec3 inner = { c.x - 0.50f, c.y + 0.05f, c.z - 0.02f };
    cams[2] = cameraLookAt(inner, c, up, 30.0f, 2 * VIEW_PX, row * VIEW_PX, VIEW_PX, VIEW_PX);
    // From in front, a little below, looking back at the wearer
    Vec3 front = { c.x - 0.05f, c.y + 0.02f, c.z - 0.50f };
    cams[3] = cameraLookAt(front, c, up, 30.0f, 3 * VIEW_PX, row * VIEW_PX, VIEW_PX, VIEW_PX);
}

static void renderCase(const char* dir, const PoseCase* pc, int withModel) {
    HandPose pose = poseFor(&pc->input);
    int rows = withModel ? 2 : 1;
    Image im = imageMake(4 * VIEW_PX, rows * VIEW_PX, 0.10f, 0.11f, 0.13f);
    XrPosef grip = gripPose(0);
    Vec3 aim = { 0.0f, -0.10f, -0.995f };
    for (int row = 0; row < rows; row++) {
        Camera cams[4];
        viewsOfRight(cams, row);
        for (int v = 0; v < 4; v++) {
            clearDepth(&im);
            if (row == 1) {
                drawModel(&im, &cams[v], 0, grip);
            }
            drawHand(&im, &cams[v], &pose, 0, grip, &aim, PASS_HAND_DEPTH);
            drawHand(&im, &cams[v], &pose, 0, grip, &aim, PASS_HAND_COLOUR);
        }
    }
    char path[512];
    snprintf(path, sizeof(path), "%s/hand-%s.png", dir, pc->name);
    if (writePng(path, &im)) {
        printf("  %s\n", path);
    }
    free(im.rgb);
    free(im.depth);
}

// Both hands from the wearer's eyes, the left in one pose and the right in
// another, as they would be seen in the headset
static void renderPair(const char* dir, const char* name, const HandInput* leftIn,
                       const HandInput* rightIn) {
    Image im = imageMake(2 * VIEW_PX, VIEW_PX, 0.10f, 0.11f, 0.13f);
    Camera cam = cameraLookAt((Vec3){ 0.0f, 1.62f, 0.05f }, (Vec3){ 0.0f, 1.08f, -0.40f },
                              (Vec3){ 0.0f, 1.0f, 0.0f }, 26.0f, 0, 0, 2 * VIEW_PX, VIEW_PX);
    // Square pixels over a wide frame
    float aspect = 2.0f;
    cam.proj[0] /= aspect;
    HandPose l = poseFor(leftIn), r = poseFor(rightIn);
    Vec3 aim = { 0.0f, -0.10f, -0.995f };
    // Each hand its depth then its colour, the left first, as the headset
    // draws them
    drawHand(&im, &cam, &l, 1, gripPose(1), &aim, PASS_HAND_DEPTH);
    drawHand(&im, &cam, &l, 1, gripPose(1), &aim, PASS_HAND_COLOUR);
    drawHand(&im, &cam, &r, 0, gripPose(0), &aim, PASS_HAND_DEPTH);
    drawHand(&im, &cam, &r, 0, gripPose(0), &aim, PASS_HAND_COLOUR);
    char path[512];
    snprintf(path, sizeof(path), "%s/hands-%s.png", dir, name);
    if (writePng(path, &im)) {
        printf("  %s\n", path);
    }
    free(im.rgb);
    free(im.depth);
}

int main(int argc, char** argv) {
    const char* dir = argc > 1 ? argv[1] : "hand-preview";
    const char* modelPath = argc > 2 ? argv[2] : NULL;
    crcInit();
    mkdir(dir, 0755);
    if (!handMeshBuild(handVerts, HAND_MESH_VERTS_MAX, handIdx16, HAND_MESH_INDICES_MAX,
                       &handVertexCount, &handIndexCount)) {
        fprintf(stderr, "the hand mesh did not fit\n");
        return 1;
    }
    for (int i = 0; i < handIndexCount; i++) {
        handIdx[i] = handIdx16[i];
    }
    printf("hand mesh: %d vertices, %d triangles\n", handVertexCount, handIndexCount / 3);
    int withModel = modelPath != NULL && loadModel(modelPath);
    for (int c = 0; c < CASE_COUNT; c++) {
        renderCase(dir, &CASES[c], withModel);
    }
    HandInput relaxed = IN(0.0f, 0.0f, 0, 0, 0, 0);
    HandInput resting = IN(0.0f, 0.0f, 1, 1, 0, 0);
    HandInput lower = IN(0.0f, 0.0f, 1, 0, 1, 0);
    HandInput upper = IN(0.0f, 0.0f, 1, 0, 0, 1);
    HandInput point = IN(0.0f, 1.0f, 0, 1, 0, 0);
    HandInput pinch = IN(1.0f, 0.0f, 1, 0, 0, 0);
    HandInput fist = IN(1.0f, 1.0f, 1, 1, 0, 0);
    HandInput click = IN(1.0f, 0.0f, 1, 1, 0, 0);
    renderPair(dir, "relaxed", &relaxed, &relaxed);
    renderPair(dir, "resting", &resting, &resting);
    renderPair(dir, "lower-upper", &lower, &upper);
    renderPair(dir, "point-pinch", &point, &pinch);
    renderPair(dir, "fist-resting", &fist, &resting);
    renderPair(dir, "resting-click", &resting, &click);
    return 0;
}
