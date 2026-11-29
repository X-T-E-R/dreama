#include "xr_immersive_math.h"

#include <math.h>

#define IMM_PI 3.14159265358979323846f

int immersiveProjectionValid(int projection) {
    return projection == IMMERSIVE_PROJ_180 || projection == IMMERSIVE_PROJ_360;
}

ImmersiveRect immersiveEyeRect(int layout, int eye, int eyeSwap) {
    ImmersiveRect r = { 0.0f, 0.0f, 1.0f, 1.0f };
    int e = eye != 0 ? 1 : 0;
    if (eyeSwap) {
        e = 1 - e;
    }
    if (layout == IMMERSIVE_LAYOUT_SBS) {
        r.s0 = e == 0 ? 0.0f : 0.5f;
        r.sw = 0.5f;
    }
    else if (layout == IMMERSIVE_LAYOUT_OU) {
        // The left eye is the top half, which is the upper half of t
        r.t0 = e == 0 ? 0.5f : 0.0f;
        r.th = 0.5f;
    }
    return r;
}

float immersiveHalfSpan(int projection) {
    return projection == IMMERSIVE_PROJ_360 ? IMM_PI : 0.5f * IMM_PI;
}

int immersiveDirToUv(int projection, float dx, float dy, float dz, float* u, float* v) {
    float len = sqrtf(dx * dx + dy * dy + dz * dz);
    if (!(len > 0.0f)) {
        *u = 0.5f;
        *v = 0.5f;
        return 0;
    }
    float y = dy / len;
    if (y > 1.0f) y = 1.0f;
    if (y < -1.0f) y = -1.0f;
    // Longitude 0 straight ahead (-Z), growing to the right (+X)
    float lon = atan2f(dx, -dz);
    float lat = asinf(y);
    float half = immersiveHalfSpan(projection);
    float uu = 0.5f + 0.5f * lon / half;
    int inside = fabsf(lon) <= half + 1e-5f;
    if (uu < 0.0f) uu = 0.0f;
    if (uu > 1.0f) uu = 1.0f;
    *u = uu;
    *v = 0.5f + lat / IMM_PI;
    return inside;
}

int immersiveDirToFrame(int projection, ImmersiveRect rect, float dx, float dy, float dz,
                        float* s, float* t) {
    float u;
    float v;
    int inside = immersiveDirToUv(projection, dx, dy, dz, &u, &v);
    *s = rect.s0 + u * rect.sw;
    *t = rect.t0 + v * rect.th;
    return inside;
}

float immersiveHeadingFromOrientation(float qx, float qy, float qz, float qw) {
    // Where the face points (-Z turned) and where the top of the head points
    // (+Y turned), from the rotation's matrix columns
    float fx = -2.0f * (qx * qz + qy * qw);
    float fy = -2.0f * (qy * qz - qx * qw);
    float fz = -(1.0f - 2.0f * (qx * qx + qy * qy));
    float ux = 2.0f * (qx * qy - qz * qw);
    float uz = 2.0f * (qy * qz + qx * qw);
    // Level, the face's own heading. Pitched, the top of the head leans the
    // way the face points (looking down) or away from it (looking up), by just
    // as much as the face's heading shrinks, so the sum never goes to nothing
    // and turns smoothly through straight up and straight down.
    float hx = fx - fy * ux;
    float hz = fz - fy * uz;
    if (hx * hx + hz * hz < 1e-12f) {
        return 0.0f;
    }
    return atan2f(-hx, -hz);
}

void immersiveYawQuat(float yaw, float out[4]) {
    out[0] = 0.0f;
    out[1] = sinf(0.5f * yaw);
    out[2] = 0.0f;
    out[3] = cosf(0.5f * yaw);
}

void immersiveWorldToSphere(float yaw, const float in[3], float out[3]) {
    float c = cosf(yaw);
    float s = sinf(yaw);
    float x = in[0];
    float z = in[2];
    out[0] = c * x - s * z;
    out[1] = in[1];
    out[2] = s * x + c * z;
}

void immersiveLayerAngles(int projection, float* centralHorizontal, float* upperVertical,
                          float* lowerVertical) {
    if (!immersiveProjectionValid(projection)) {
        *centralHorizontal = 0.0f;
        *upperVertical = 0.0f;
        *lowerVertical = 0.0f;
        return;
    }
    *centralHorizontal = 2.0f * immersiveHalfSpan(projection);
    *upperVertical = 0.5f * IMM_PI;
    *lowerVertical = -0.5f * IMM_PI;
}

void immersiveChainEyeTexels(int layout, int eye, int eyeSwap, int frameW, int frameH,
                             int inset, int* x, int* y, int* w, int* h) {
    int rx = 0;
    int ry = 0;
    int rw = frameW;
    int rh = frameH;
    int e = (eye != 0) != (eyeSwap != 0) ? 1 : 0;
    if (layout == IMMERSIVE_LAYOUT_SBS) {
        int half = frameW / 2;
        rx = e == 0 ? 0 : half;
        rw = e == 0 ? half : frameW - half;
        if (inset > 0 && rw > 2 * inset) {
            rx += inset;
            rw -= 2 * inset;
        }
    }
    else if (layout == IMMERSIVE_LAYOUT_OU) {
        // The left eye is the top half, the upper rows
        int half = frameH / 2;
        ry = e == 0 ? half : 0;
        rh = e == 0 ? frameH - half : half;
        if (inset > 0 && rh > 2 * inset) {
            ry += inset;
            rh -= 2 * inset;
        }
    }
    *x = rx;
    *y = ry;
    *w = rw;
    *h = rh;
}
