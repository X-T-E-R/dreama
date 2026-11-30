// The ray and its dot as geometry in the controller models' layer, and the
// near panels' depth (see xr_pointer_geom.h)
#include "xr_pointer_geom.h"

#include <math.h>
#include <stddef.h>

static float vlen(Vec3 v) {
    return sqrtf(v.x * v.x + v.y * v.y + v.z * v.z);
}

static Vec3 vscale(Vec3 v, float s) {
    Vec3 r = { v.x * s, v.y * s, v.z * s };
    return r;
}

static Vec3 vadd(Vec3 a, Vec3 b) {
    Vec3 r = { a.x + b.x, a.y + b.y, a.z + b.z };
    return r;
}

static float clamp01(float v) {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

float pointerFreeBeamLengthM(int immersive) {
    return immersive ? IMMERSIVE_FREE_BEAM_M : FREE_BEAM_M;
}

float pointerFreeBeamFadeM(int immersive) {
    return immersive ? IMMERSIVE_FREE_BEAM_FADE_M : FREE_BEAM_FADE_FRAC * FREE_BEAM_M;
}

int pointerEndsOnPanel(int immersiveLocal, int barShown) {
    return (!immersiveLocal || barShown) ? 1 : 0;
}

PointerBeamProfile pointerBeamProfile(float lengthM, int free, int immersive) {
    PointerBeamProfile p;
    float len = lengthM > 0.0f ? lengthM : 0.0f;
    p.startFadeM = len * PTR_BEAM_START_FADE_FRAC;
    if (p.startFadeM > PTR_BEAM_START_FADE_MAX_M) {
        p.startFadeM = PTR_BEAM_START_FADE_MAX_M;
    }
    p.tipAlpha = 1.0f;
    p.endFadeM = 0.0f;
    if (free) {
        p.endFadeM = pointerFreeBeamFadeM(immersive);
        // Never so long it eats the ramp in
        float room = len - p.startFadeM;
        if (p.endFadeM > room) {
            p.endFadeM = room > 0.0f ? room : 0.0f;
        }
    }
    return p;
}

PointerBeamProfile pointerNearBeamProfile(float lengthM, float startFrac, float tipAlpha) {
    PointerBeamProfile p;
    float len = lengthM > 0.0f ? lengthM : 0.0f;
    p.startFadeM = len * clamp01(startFrac);
    p.tipAlpha = clamp01(tipAlpha);
    p.endFadeM = 0.0f;
    return p;
}

float pointerBeamAlpha(const PointerBeamProfile* p, float s, float lengthM) {
    if (p == NULL || !(lengthM > 0.0f)) {
        return 0.0f;
    }
    float at = s < 0.0f ? 0.0f : (s > lengthM ? lengthM : s);
    float a = 1.0f;
    if (p->startFadeM > 1e-6f && at < p->startFadeM) {
        a *= at / p->startFadeM;
    }
    a *= 1.0f - (1.0f - p->tipAlpha) * (at / lengthM);
    if (p->endFadeM > 1e-6f) {
        float r = (lengthM - at) / p->endFadeM;
        if (r < 1.0f) {
            r = clamp01(r);
            // Eased at both ends of the fade, so it has no edge to see
            a *= r * r * (3.0f - 2.0f * r);
        }
    }
    return clamp01(a);
}

float pointerBeamWidthAt(float widthM, float distM, float pxPerRad, float minPx,
                         float* outAlphaScale) {
    float widen = 1.0f;
    if (widthM > 0.0f && distM > 1e-4f && pxPerRad > 0.0f && minPx > 0.0f) {
        float px = widthM / distM * pxPerRad;
        if (px < minPx) {
            widen = px > 1e-6f ? minPx / px : PTR_BEAM_MAX_WIDEN;
            if (widen > PTR_BEAM_MAX_WIDEN) {
                widen = PTR_BEAM_MAX_WIDEN;
            }
        }
    }
    if (outAlphaScale != NULL) {
        *outAlphaScale = 1.0f / widen;
    }
    return widthM * widen;
}

Vec3 pointerBeamSide(Vec3 start, Vec3 end, Vec3 head) {
    Vec3 along = vecSub(end, start);
    Vec3 dir = vecNorm(along);
    if (vlen(dir) < 0.5f) {
        Vec3 ahead = { 0.0f, 0.0f, -1.0f };
        dir = ahead;
    }
    Vec3 mid = vscale(vadd(start, end), 0.5f);
    Vec3 side = vecCross(dir, vecNorm(vecSub(head, mid)));
    // A quad has one orientation, so the ribbon is turned to face the head.
    // Aimed nearly along the line of sight there is no such direction to
    // find, and any perpendicular will do: the ribbon is edge on either way.
    if (vlen(side) < 0.15f) {
        Vec3 up = { 0.0f, 1.0f, 0.0f };
        side = vecCross(dir, up);
        if (vlen(side) < 0.15f) {
            Vec3 x = { 1.0f, 0.0f, 0.0f };
            side = vecCross(dir, x);
        }
    }
    return vecNorm(side);
}

int pointerBuildBeam(Vec3 start, Vec3 end, Vec3 head, float widthM, float pxPerRad,
                     float minPx, const PointerBeamProfile* profile, float* out,
                     int maxVerts) {
    if (out == NULL || profile == NULL || maxVerts < PTR_BEAM_VERTS || !(widthM > 0.0f)) {
        return 0;
    }
    Vec3 along = vecSub(end, start);
    float length = vlen(along);
    if (!(length > 1e-4f)) {
        return 0;
    }
    Vec3 side = pointerBeamSide(start, end, head);
    int n = 0;
    for (int i = 0; i <= PTR_BEAM_SEGMENTS; i++) {
        float t = (float)i / (float)PTR_BEAM_SEGMENTS;
        Vec3 p = vadd(start, vscale(along, t));
        float light = 1.0f;
        float w = pointerBeamWidthAt(widthM, vlen(vecSub(head, p)), pxPerRad, minPx, &light);
        float a = pointerBeamAlpha(profile, t * length, length) * light;
        for (int e = 0; e < 2; e++) {
            float across = e == 0 ? -1.0f : 1.0f;
            Vec3 at = vadd(p, vscale(side, across * w * 0.5f));
            float* v = out + n * PTR_VERTEX_FLOATS;
            v[0] = at.x;
            v[1] = at.y;
            v[2] = at.z;
            v[3] = across;
            v[4] = t;
            v[5] = a;
            n++;
        }
    }
    return n;
}

int pointerBuildQuad(XrPosef pose, float halfX, float halfY, float coordX, float coordY,
                     float alpha, float* out) {
    if (out == NULL) {
        return 0;
    }
    Vec3 x = quatRotate(pose.orientation, (Vec3){ halfX, 0.0f, 0.0f });
    Vec3 y = quatRotate(pose.orientation, (Vec3){ 0.0f, halfY, 0.0f });
    Vec3 c = { pose.position.x, pose.position.y, pose.position.z };
    // Strip order: bottom left, bottom right, top left, top right
    static const float SX[PTR_QUAD_VERTS] = { -1.0f, 1.0f, -1.0f, 1.0f };
    static const float SY[PTR_QUAD_VERTS] = { -1.0f, -1.0f, 1.0f, 1.0f };
    for (int i = 0; i < PTR_QUAD_VERTS; i++) {
        Vec3 at = vadd(c, vadd(vscale(x, SX[i]), vscale(y, SY[i])));
        float* v = out + i * PTR_VERTEX_FLOATS;
        v[0] = at.x;
        v[1] = at.y;
        v[2] = at.z;
        v[3] = SX[i] * coordX;
        v[4] = SY[i] * coordY;
        v[5] = alpha;
    }
    return PTR_QUAD_VERTS;
}

XrPosef pointerDotPose(Vec3 end, Vec3 head, float liftM) {
    Vec3 toHead = vecSub(head, end);
    Vec3 z = vecNorm(toHead);
    if (vlen(z) < 0.5f) {
        Vec3 back = { 0.0f, 0.0f, 1.0f };
        z = back;
    }
    Vec3 up = { 0.0f, 1.0f, 0.0f };
    Vec3 x = vecCross(up, z);
    if (vlen(x) < 1e-3f) {
        // Straight above or below the head, where up says nothing
        Vec3 side = { 1.0f, 0.0f, 0.0f };
        Vec3 across = vecCross(z, side);
        x = vecCross(across, z);
    }
    x = vecNorm(x);
    Vec3 y = vecCross(z, x);
    XrPosef pose;
    pose.orientation = quatFromBasis(x, y, z);
    pose.position.x = end.x + z.x * liftM;
    pose.position.y = end.y + z.y * liftM;
    pose.position.z = end.z + z.z * liftM;
    return pose;
}

XrPosef pointerPaletteDotPose(Vec3 end, XrQuaternionf paletteOrientation, float liftM) {
    Vec3 normal = quatRotate(paletteOrientation, (Vec3){ 0.0f, 0.0f, 1.0f });
    XrPosef pose;
    pose.orientation = paletteOrientation;
    pose.position.x = end.x + normal.x * liftM;
    pose.position.y = end.y + normal.y * liftM;
    pose.position.z = end.z + normal.z * liftM;
    return pose;
}

int pointerProxyShown(int layerShown, float alpha, int dimFallback) {
    return (layerShown && !dimFallback && alpha >= PTR_PROXY_MIN_ALPHA) ? 1 : 0;
}

PointerProxy pointerPaletteProxy(XrPosef palettePose, float palW, float palH, int cornerPx,
                                 int texW) {
    PointerProxy p;
    p.pose = palettePose;
    p.halfW = palW * 0.5f;
    p.halfH = palH * 0.5f;
    p.radius = texW > 0 ? palW * (float)cornerPx / (float)texW : 0.0f;
    float most = p.halfW < p.halfH ? p.halfW : p.halfH;
    if (p.radius > most) {
        p.radius = most;
    }
    if (p.radius < 0.0f) {
        p.radius = 0.0f;
    }
    return p;
}

PointerProxy pointerDockProxy(XrPosef dockPose, float palW, float dockH, int texW, int texH,
                              int gapH, int cornerPx) {
    PointerProxy p;
    p.pose = dockPose;
    p.halfW = palW * 0.5f;
    p.halfH = 0.0f;
    p.radius = 0.0f;
    if (texH <= 0 || texW <= 0 || gapH < 0 || gapH >= texH) {
        return p;
    }
    // Texel rows run down from the strip's top edge; the gap is the bottom
    // gapH of them, so the card's centre is half the gap above the strip's
    float perTexel = dockH / (float)texH;
    float cardH = (float)(texH - gapH) * perTexel;
    Vec3 up = { 0.0f, 0.5f * (float)gapH * perTexel, 0.0f };
    Vec3 lift = quatRotate(dockPose.orientation, up);
    p.pose.position.x += lift.x;
    p.pose.position.y += lift.y;
    p.pose.position.z += lift.z;
    p.halfH = cardH * 0.5f;
    p.radius = palW * (float)cornerPx / (float)texW;
    float most = p.halfW < p.halfH ? p.halfW : p.halfH;
    if (p.radius > most) {
        p.radius = most;
    }
    if (p.radius < 0.0f) {
        p.radius = 0.0f;
    }
    return p;
}

float pointerProxyDistance(const PointerProxy* proxy, float x, float y) {
    if (proxy == NULL) {
        return 1.0f;
    }
    float r = proxy->radius;
    float qx = fabsf(x) - (proxy->halfW - r);
    float qy = fabsf(y) - (proxy->halfH - r);
    float ox = qx > 0.0f ? qx : 0.0f;
    float oy = qy > 0.0f ? qy : 0.0f;
    float inside = qx > qy ? qx : qy;
    if (inside > 0.0f) {
        inside = 0.0f;
    }
    return sqrtf(ox * ox + oy * oy) + inside - r;
}

Vec3 pointerToLocal(const PointerScene* scene, Vec3 p) {
    if (scene == NULL || !scene->inHeadFrame) {
        return p;
    }
    Vec3 turned = quatRotate(scene->headPose.orientation, p);
    Vec3 r = { turned.x + scene->headPose.position.x, turned.y + scene->headPose.position.y,
               turned.z + scene->headPose.position.z };
    return r;
}

XrPosef pointerPoseToLocal(const PointerScene* scene, XrPosef pose) {
    if (scene == NULL || !scene->inHeadFrame) {
        return pose;
    }
    XrPosef out;
    out.orientation = quatNorm(quatMul(scene->headPose.orientation, pose.orientation));
    Vec3 at = { pose.position.x, pose.position.y, pose.position.z };
    Vec3 local = pointerToLocal(scene, at);
    out.position.x = local.x;
    out.position.y = local.y;
    out.position.z = local.z;
    return out;
}

int pointerModelsOverToast(int immersive) {
    return immersive ? 1 : 0;
}

int pointerInModels(int modelsLayerUp, int imageHasPointer) {
    return (modelsLayerUp && imageHasPointer) ? 1 : 0;
}
