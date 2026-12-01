#include "check.h"
#include "xr_hdr.h"

#include <math.h>

static void testSdrPassThrough(void) {
    const float in[3] = { 0.25f, 0.50f, 0.75f };
    float out[3] = { 0.0f, 0.0f, 0.0f };
    xrHdrTonemapPixel(in, XR_VIDEO_TRANSFER_SDR, out);
    CHECK_NEAR(out[0], 0.25f, 1e-5f);
    CHECK_NEAR(out[1], 0.50f, 1e-5f);
    CHECK_NEAR(out[2], 0.75f, 1e-5f);
}

static void testPqMonotonicAndNoWashout(void) {
    const float zero[3] = { 0.0f, 0.0f, 0.0f };
    const float mid[3] = { 0.508f, 0.508f, 0.508f };
    const float high[3] = { 0.90f, 0.90f, 0.90f };
    const float red2020[3] = { 0.55f, 0.15f, 0.15f };
    float o0[3], oMid[3], oHigh[3], oRed[3];

    // PQ black stays black
    xrHdrTonemapPixel(zero, XR_VIDEO_TRANSFER_PQ, o0);
    CHECK_NEAR(o0[0], 0.0f, 1e-4f);
    CHECK_NEAR(o0[1], 0.0f, 1e-4f);
    CHECK_NEAR(o0[2], 0.0f, 1e-4f);

    // PQ ~100 nits diffuse white (~0.508 signal) maps to clean bright SDR (NOT dark washed grey)
    xrHdrTonemapPixel(mid, XR_VIDEO_TRANSFER_PQ, oMid);
    CHECK(oMid[0] > 0.65f && oMid[0] < 0.95f);
    CHECK_NEAR(oMid[0], oMid[1], 1e-3f);
    CHECK_NEAR(oMid[1], oMid[2], 1e-3f);

    // PQ 4000-nit specular highlight rolls off smoothly below 1.0 without clipping inversion
    xrHdrTonemapPixel(high, XR_VIDEO_TRANSFER_PQ, oHigh);
    CHECK(oHigh[0] > oMid[0] && oHigh[0] <= 1.0f);

    // Saturated BT.2020 red stays vividly red after BT.2020->BT.709 matrix + gamut clamp
    xrHdrTonemapPixel(red2020, XR_VIDEO_TRANSFER_PQ, oRed);
    CHECK(oRed[0] > 0.70f && oRed[1] < 0.25f && oRed[2] < 0.25f);
}

static void testHlgMonotonicAndBounded(void) {
    float prev = -1.0f;
    for (int i = 0; i <= 10; i++) {
        float x = (float)i * 0.1f;
        const float in[3] = { x, x, x };
        float out[3];
        xrHdrTonemapPixel(in, XR_VIDEO_TRANSFER_HLG, out);
        CHECK(isfinite(out[0]) && out[0] >= 0.0f && out[0] <= 1.0f);
        CHECK(out[0] >= prev - 1e-5f);
        prev = out[0];
    }
    CHECK(prev > 0.85f);
}

int main(void) {
    testSdrPassThrough();
    testPqMonotonicAndNoWashout();
    testHlgMonotonicAndBounded();
    return checksDone("xr_hdr");
}
