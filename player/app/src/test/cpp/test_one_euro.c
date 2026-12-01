#include "check.h"
#include "xr_one_euro.h"

#include <math.h>

static void testStaticJitterSuppression(void) {
    OneEuro1D f;
    oneEuroInit(&f, ONE_EURO_DEFAULT_MIN_CUTOFF, ONE_EURO_DEFAULT_BETA,
                ONE_EURO_DEFAULT_D_CUTOFF);
    float dt = 1.0f / 72.0f;
    float inRms = 0.0f;
    float outRms = 0.0f;
    int n = 120;
    for (int i = 0; i < n; i++) {
        // High-frequency +-0.01 micro-tremor around 0.5
        float raw = 0.5f + ((i & 1) ? 0.01f : -0.01f);
        float y = oneEuroFilter(&f, raw, dt);
        if (i >= 20) {
            float ei = raw - 0.5f;
            float eo = y - 0.5f;
            inRms += ei * ei;
            outRms += eo * eo;
        }
    }
    inRms = sqrtf(inRms / (float)(n - 20));
    outRms = sqrtf(outRms / (float)(n - 20));
    // Must strongly attenuate high-frequency jitter while remaining finite
    CHECK(isfinite(outRms));
    CHECK(outRms < inRms * 0.25f);
}

static void testFastSaccadeLowLag(void) {
    OneEuro1D f;
    oneEuroInit(&f, ONE_EURO_DEFAULT_MIN_CUTOFF, ONE_EURO_DEFAULT_BETA,
                ONE_EURO_DEFAULT_D_CUTOFF);
    float dt = 1.0f / 72.0f;
    for (int i = 0; i < 10; i++) {
        oneEuroFilter(&f, 0.0f, dt);
    }
    // Fast ramp at 2.0 units/s (e.g. sweeping across screen quickly)
    float lastErr = 0.0f;
    for (int i = 1; i <= 36; i++) {
        float target = (float)i * dt * 2.0f;
        float y = oneEuroFilter(&f, target, dt);
        lastErr = fabsf(target - y);
    }
    // Adaptive beta lifts cutoff during fast motion so tracking error stays small
    CHECK(lastErr < 0.25f);
}

static void test3DAndQuatAndMagneticSnap(void) {
    OneEuro3D f3;
    oneEuroInit3D(&f3, 1.2f, 0.04f, 1.0f);
    Vec3 p0 = { 1.0f, 2.0f, -3.0f };
    Vec3 out0 = oneEuroFilter3D(&f3, p0, 1.0f / 72.0f);
    CHECK_NEAR(out0.x, 1.0f, 1e-5f);
    CHECK_NEAR(out0.y, 2.0f, 1e-5f);
    CHECK_NEAR(out0.z, -3.0f, 1e-5f);

    // Double-cover quaternion safety: q and -q represent the same rotation
    OneEuroQuat fq;
    oneEuroInitQuat(&fq, 1.2f, 0.04f, 1.0f);
    XrQuaternionf q1 = { 0.0f, 0.0f, 0.0f, 1.0f };
    XrQuaternionf qNeg = { 0.0f, 0.0f, 0.0f, -1.0f };
    oneEuroFilterQuat(&fq, q1, 1.0f / 72.0f);
    XrQuaternionf qOut = oneEuroFilterQuat(&fq, qNeg, 1.0f / 72.0f);
    CHECK_NEAR(fabsf(qOut.w), 1.0f, 1e-4f);
    CHECK_NEAR(qOut.x * qOut.x + qOut.y * qOut.y + qOut.z * qOut.z + qOut.w * qOut.w, 1.0f, 1e-4f);

    // Magnetic hit-slop pulls near-miss pointer inside bar rect, ignores far hits
    float su = 0.0f, sv = 0.0f;
    CHECK(oneEuroMagneticSnap(0.50f, 0.89f, 0.1f, 0.90f, 0.8f, 0.08f, 0.02f, 0.02f, &su, &sv) == 1);
    CHECK_NEAR(sv, 0.90f, 1e-5f);
    CHECK(oneEuroMagneticSnap(0.50f, 0.50f, 0.1f, 0.90f, 0.8f, 0.08f, 0.02f, 0.02f, &su, &sv) == 0);
    CHECK_NEAR(sv, 0.50f, 1e-5f);
}

int main(void) {
    testStaticJitterSuppression();
    testFastSaccadeLowLag();
    test3DAndQuatAndMagneticSnap();
    return checksDone("xr_one_euro");
}
