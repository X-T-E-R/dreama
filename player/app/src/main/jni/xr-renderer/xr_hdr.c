#include "xr_hdr.h"

#include <math.h>

static float clampf01(float x) {
    if (x < 0.0f) return 0.0f;
    if (x > 1.0f) return 1.0f;
    return x;
}

static float pqEotfSingle(float v) {
    const float m1 = 0.1593017578125f;
    const float m2 = 78.84375f;
    const float c1 = 0.8359375f;
    const float c2 = 18.8515625f;
    const float c3 = 18.6875f;
    float vp = powf(clampf01(v), 1.0f / m2);
    float num = vp - c1;
    if (num < 0.0f) num = 0.0f;
    float den = c2 - c3 * vp;
    if (den < 1e-6f) den = 1e-6f;
    // Scale 10000-nit absolute luminance to SDR reference white (~203 nits)
    return powf(num / den, 1.0f / m1) * (10000.0f / 203.0f);
}

static float hlgInvOetfSingle(float v) {
    const float a = 0.17883277f;
    const float b = 0.28466892f;
    const float c = 0.55991073f;
    float x = clampf01(v);
    if (x <= 0.5f) {
        return (x * x) / 3.0f;
    }
    return (expf((x - c) / a) + b) / 12.0f;
}

static float linearToSrgbSingle(float l) {
    float x = clampf01(l);
    if (x <= 0.0031308f) {
        return 12.92f * x;
    }
    return 1.055f * powf(x, 1.0f / 2.4f) - 0.055f;
}

void xrHdrTonemapPixel(const float inRgb[3], int transferMode, float outSrgb[3]) {
    if (transferMode != XR_VIDEO_TRANSFER_PQ && transferMode != XR_VIDEO_TRANSFER_HLG) {
        outSrgb[0] = inRgb[0];
        outSrgb[1] = inRgb[1];
        outSrgb[2] = inRgb[2];
        return;
    }

    float lin2020[3];
    if (transferMode == XR_VIDEO_TRANSFER_PQ) {
        lin2020[0] = pqEotfSingle(inRgb[0]);
        lin2020[1] = pqEotfSingle(inRgb[1]);
        lin2020[2] = pqEotfSingle(inRgb[2]);
    }
    else {
        float s0 = hlgInvOetfSingle(inRgb[0]);
        float s1 = hlgInvOetfSingle(inRgb[1]);
        float s2 = hlgInvOetfSingle(inRgb[2]);
        // HLG OOTF (gamma = 1.2) scaled so SDR diffuse white (~0.75 HLG) maps nicely
        float ys = 0.2627f * s0 + 0.6780f * s1 + 0.0593f * s2;
        float gain = ys > 1e-6f ? powf(ys, 0.2f) * 3.0f : 0.0f;
        lin2020[0] = s0 * gain;
        lin2020[1] = s1 * gain;
        lin2020[2] = s2 * gain;
    }

    // ITU-R BT.2020 linear -> BT.709/sRGB linear matrix
    float lin709[3];
    lin709[0] =  1.660491f * lin2020[0] - 0.587641f * lin2020[1] - 0.072850f * lin2020[2];
    lin709[1] = -0.124550f * lin2020[0] + 1.132900f * lin2020[1] - 0.008349f * lin2020[2];
    lin709[2] = -0.018151f * lin2020[0] - 0.100579f * lin2020[1] + 1.118730f * lin2020[2];
    if (lin709[0] < 0.0f) lin709[0] = 0.0f;
    if (lin709[1] < 0.0f) lin709[1] = 0.0f;
    if (lin709[2] < 0.0f) lin709[2] = 0.0f;

    // Luminance-preserving highlight roll-off (smooth knee at 0.75 -> 1.0 ceiling)
    float y = 0.2126f * lin709[0] + 0.7152f * lin709[1] + 0.0722f * lin709[2];
    float scale = 1.0f;
    if (y > 0.75f) {
        float excess = y - 0.75f;
        float yMapped = 0.75f + 0.25f * (excess / (excess + 0.25f));
        scale = yMapped / y;
    }

    outSrgb[0] = linearToSrgbSingle(lin709[0] * scale);
    outSrgb[1] = linearToSrgbSingle(lin709[1] * scale);
    outSrgb[2] = linearToSrgbSingle(lin709[2] * scale);
}
