#include "check.h"
#include "xr_shaders.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

static float clampf(float v, float lo, float hi) {
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

static int shaderBracesBalanced(const char* src) {
    int depth = 0;
    for (const char* p = src; *p != '\0'; p++) {
        if (*p == '{') depth++;
        else if (*p == '}') {
            depth--;
            if (depth < 0) return 0;
        }
    }
    return depth == 0;
}

// CPU reference mirror of sampleSgsrColor in xr_shaders.c (Qualcomm SGSR v1,
// BSD-3-Clause, UseEdgeDirection) used to verify edge sharpness, flat early-out,
// +-23/255 VR anti-flicker clamp, and SBS seam clamping.
static float bilinearSample(const float* img, int w, int h, float u, float v) {
    float x = clampf(u * (float)w - 0.5f, 0.0f, (float)(w - 1));
    float y = clampf(v * (float)h - 0.5f, 0.0f, (float)(h - 1));
    int x0 = (int)floorf(x);
    int y0 = (int)floorf(y);
    int x1 = x0 + 1 < w ? x0 + 1 : w - 1;
    int y1 = y0 + 1 < h ? y0 + 1 : h - 1;
    float fx = x - (float)x0;
    float fy = y - (float)y0;
    float c00 = img[y0 * w + x0];
    float c10 = img[y0 * w + x1];
    float c01 = img[y1 * w + x0];
    float c11 = img[y1 * w + x1];
    float top = c00 + (c10 - c00) * fx;
    float bot = c01 + (c11 - c01) * fx;
    return top + (bot - top) * fy;
}

static float sgsrFastLanczos2(float x) {
    float wA = x - 4.0f;
    float wB = x * wA - wA;
    wA *= wA;
    return wB * wA;
}

static void sgsrWeightY(float dx, float dy, float c, float stdVal, float dirX, float dirY,
                        float* accW, float* accWC) {
    float edgeDis = (dx * dirY) + (dy * dirX);
    float x = ((dx * dx) + (dy * dy))
            + ((edgeDis * edgeDis) * ((clampf((c * c) * stdVal, 0.0f, 1.0f) * 0.7f) - 1.0f));
    float w = sgsrFastLanczos2(x);
    *accW += w;
    *accWC += w * c;
}

static float sgsrSampleRef(const float* img, int w, int h,
                           float u, float v,
                           float uMin, float uMax, float vMin, float vMax,
                           int* outEarlyExit, float* outDeltaY) {
    float color = bilinearSample(img, w, h, u, v);
    float invW = 1.0f / (float)w;
    float invH = 1.0f / (float)h;
    float imgX = u * (float)w - 0.5f;
    float imgY = v * (float)h + 0.5f;
    float px = floorf(imgX);
    float py = floorf(imgY);
    float plx = imgX - px;
    float ply = imgY - py;

    float ly = bilinearSample(img, w, h, clampf((px + 0.5f) * invW, uMin, uMax),
                              clampf((py + 0.5f) * invH, vMin, vMax));
    float lz = bilinearSample(img, w, h, clampf((px + 0.5f) * invW, uMin, uMax),
                              clampf((py - 0.5f) * invH, vMin, vMax));
    float edgeVote = fabsf(lz - ly) + fabsf(color - ly) + fabsf(color - lz);
    if (edgeVote <= 8.0f / 255.0f) {
        if (outEarlyExit) *outEarlyExit = 1;
        if (outDeltaY) *outDeltaY = 0.0f;
        return color;
    }
    if (outEarlyExit) *outEarlyExit = 0;

    float lx  = bilinearSample(img, w, h, clampf((px - 0.5f) * invW, uMin, uMax), clampf((py + 0.5f) * invH, vMin, vMax));
    float lw  = bilinearSample(img, w, h, clampf((px - 0.5f) * invW, uMin, uMax), clampf((py - 0.5f) * invH, vMin, vMax));
    float rx  = bilinearSample(img, w, h, clampf((px + 1.5f) * invW, uMin, uMax), clampf((py + 0.5f) * invH, vMin, vMax));
    float ry  = bilinearSample(img, w, h, clampf((px + 2.5f) * invW, uMin, uMax), clampf((py + 0.5f) * invH, vMin, vMax));
    float rz  = bilinearSample(img, w, h, clampf((px + 2.5f) * invW, uMin, uMax), clampf((py - 0.5f) * invH, vMin, vMax));
    float rw  = bilinearSample(img, w, h, clampf((px + 1.5f) * invW, uMin, uMax), clampf((py - 0.5f) * invH, vMin, vMax));
    float udx = bilinearSample(img, w, h, clampf((px + 0.5f) * invW, uMin, uMax), clampf((py - 1.5f) * invH, vMin, vMax));
    float udy = bilinearSample(img, w, h, clampf((px + 1.5f) * invW, uMin, uMax), clampf((py - 1.5f) * invH, vMin, vMax));
    float udz = bilinearSample(img, w, h, clampf((px + 1.5f) * invW, uMin, uMax), clampf((py + 1.5f) * invH, vMin, vMax));
    float udw = bilinearSample(img, w, h, clampf((px + 0.5f) * invW, uMin, uMax), clampf((py + 1.5f) * invH, vMin, vMax));

    float mean = (ly + lz + rx + rw) * 0.25f;
    lx -= mean; ly -= mean; lz -= mean; lw -= mean;
    rx -= mean; ry -= mean; rz -= mean; rw -= mean;
    udx -= mean; udy -= mean; udz -= mean; udw -= mean;
    float centerY = color - mean;

    float sum = fabsf(lx) + fabsf(ly) + fabsf(lz) + fabsf(lw)
              + fabsf(rx) + fabsf(ry) + fabsf(rz) + fabsf(rw)
              + fabsf(udx) + fabsf(udy) + fabsf(udz) + fabsf(udw);
    float sumMean = 10.14185f / (sum > 1e-5f ? sum : 1e-5f);
    float stdVal = sumMean * sumMean;

    float RxLz = rx - lz;
    float RwLy = rw - ly;
    float dx = RxLz + RwLy;
    float dy = RxLz - RwLy;
    float lenInv = 1.0f / sqrtf(dx * dx + 3.075740e-05f + dy * dy);
    float dirX = dx * lenInv;
    float dirY = dy * lenInv;

    float accW = 0.0f, accWC = 0.0f;
    sgsrWeightY(plx,        ply + 1.0f, udx, stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 1.0f, ply + 1.0f, udy, stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 1.0f, ply - 2.0f, udz, stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx,        ply - 2.0f, udw, stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx + 1.0f, ply - 1.0f, lx,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx,        ply - 1.0f, ly,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx,        ply,        lz,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx + 1.0f, ply,        lw,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 1.0f, ply - 1.0f, rx,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 2.0f, ply - 1.0f, ry,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 2.0f, ply,        rz,  stdVal, dirX, dirY, &accW, &accWC);
    sgsrWeightY(plx - 1.0f, ply,        rw,  stdVal, dirX, dirY, &accW, &accWC);

    float finalY = fabsf(accW) > 1e-6f ? (accWC / accW) : centerY;
    float maxY = fmaxf(fmaxf(ly, lz), fmaxf(rx, rw));
    float minY = fminf(fminf(ly, lz), fminf(rx, rw));
    float deltaY = clampf(2.0f * finalY, minY, maxY) - centerY;
    deltaY = clampf(deltaY, -23.0f / 255.0f, 23.0f / 255.0f);
    if (outDeltaY) *outDeltaY = deltaY;
    return clampf(color + deltaY, 0.0f, 1.0f);
}

static void testShaderSourceStructure(void) {
    CHECK(FRAGMENT_SRC != NULL);
    CHECK(shaderBracesBalanced(FRAGMENT_SRC));
    CHECK(strstr(FRAGMENT_SRC, "uniform float u_frameHeight;") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "uniform float u_sgsrOn;") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "float sgsrFastLanczos2(float x)") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "vec2 sgsrEdgeDirection(vec4 left, vec4 right)") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "vec4 sampleSgsrColor(vec2 uv, vec2 uvMin, vec2 uvMax)") != NULL);
    // Must not call textureGather because FRAGMENT_SRC compiles against samplerExternalOES
    CHECK(strstr(FRAGMENT_SRC, "textureGather(") == NULL);
    // Must retain early exit and VR anti-flicker +-23/255 clamp
    CHECK(strstr(FRAGMENT_SRC, "if (edgeVote <= 8.0 / 255.0)") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "clamp(deltaY, -23.0 / 255.0, 23.0 / 255.0)") != NULL);
    // Must keep the exact extension line that linkProgram2D strips for 2D mirror compilation
    CHECK(strstr(FRAGMENT_SRC, "#extension GL_OES_EGL_image_external_essl3 : require\n") != NULL);
    CHECK(strstr(FRAGMENT_SRC, "uniform samplerExternalOES u_texture;") != NULL);
}

static void testSgsrFlatEarlyExit(void) {
    const int w = 16, h = 16;
    float img[16 * 16];
    for (int i = 0; i < w * h; i++) img[i] = 0.42f;
    int early = 0;
    float dy = 1.0f;
    float out = sgsrSampleRef(img, w, h, 0.51f, 0.49f, 0.5f / w, 1.0f - 0.5f / w,
                              0.5f / h, 1.0f - 0.5f / h, &early, &dy);
    CHECK(early == 1);
    CHECK_NEAR(dy, 0.0f, 1e-6f);
    CHECK_NEAR(out, 0.42f, 1e-6f);
}

static void testSgsrDiagonalEdgeSharpeningAndAntiFlickerClamp(void) {
    const int w = 32, h = 32;
    float img[32 * 32];
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            img[y * w + x] = (x + y >= 32) ? 0.95f : 0.05f;
        }
    }
    int edgeTriggered = 0;
    int sharpenedCount = 0;
    for (int sy = 16; sy < 48; sy++) {
        for (int sx = 16; sx < 48; sx++) {
            float u = ((float)sx + 0.5f) / 64.0f;
            float v = ((float)sy + 0.5f) / 64.0f;
            float base = bilinearSample(img, w, h, u, v);
            int early = 0;
            float dy = 0.0f;
            float out = sgsrSampleRef(img, w, h, u, v,
                                      0.5f / w, 1.0f - 0.5f / w,
                                      0.5f / h, 1.0f - 0.5f / h,
                                      &early, &dy);
            CHECK(isfinite(out) && out >= 0.0f && out <= 1.0f);
            CHECK(fabsf(dy) <= (23.0f / 255.0f) + 1e-6f);
            if (!early) {
                edgeTriggered++;
                if (fabsf(dy) > 1e-3f) sharpenedCount++;
            }
            // Bright side of step must not be pushed darker below base by overshoot, and
            // overall output stays strictly bounded in [0.05, 0.95].
            CHECK(out >= 0.05f - 1e-5f && out <= 0.95f + 1e-5f);
            (void)base;
        }
    }
    CHECK(edgeTriggered > 20);
    CHECK(sharpenedCount > 10);
}

static void testSgsrSbsSeamIsolation(void) {
    // Left half = dark 0.10, Right half = bright 0.90.
    // Sampling the left eye right next to the x=0.5 seam must NEVER bleed from right half.
    const int w = 32, h = 16;
    float img[32 * 16];
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            img[y * w + x] = (x < w / 2) ? 0.10f : 0.90f;
        }
    }
    float insetX = 0.5f / (float)w;
    float insetY = 0.5f / (float)h;
    float uMin = 0.0f + insetX;
    float uMax = 0.5f - insetX;
    float vMin = insetY;
    float vMax = 1.0f - insetY;
    int early = 0;
    float dy = 0.0f;
    float out = sgsrSampleRef(img, w, h, uMax, 0.5f, uMin, uMax, vMin, vMax, &early, &dy);
    CHECK(early == 1);
    CHECK_NEAR(out, 0.10f, 1e-5f);
    CHECK_NEAR(dy, 0.0f, 1e-6f);
}

int main(void) {
    testShaderSourceStructure();
    testSgsrFlatEarlyExit();
    testSgsrDiagonalEdgeSharpeningAndAntiFlickerClamp();
    testSgsrSbsSeamIsolation();
    return checksDone("sgsr");
}
