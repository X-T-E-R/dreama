// Casiez et al. (CHI 2012) 1-Euro adaptive low-pass filter for VR controller
// aim rays and hand pinch coordinates, plus expanded magnetic hit-slop around
// transport and palette controls.
// Pure C with no GL/OpenXR runtime calls so host unit tests exercise every path.

#ifndef XR_ONE_EURO_H
#define XR_ONE_EURO_H

#include "xr_math.h"

// Quest 3S tuned defaults: strong tremor suppression at rest (1.2 Hz cutoff)
// with near-zero flick latency (beta = 0.04, dCutoff = 1.0 Hz).
#define ONE_EURO_DEFAULT_MIN_CUTOFF 1.2f
#define ONE_EURO_DEFAULT_BETA       0.04f
#define ONE_EURO_DEFAULT_D_CUTOFF   1.0f

typedef struct {
    int initialized;
    float xPrev;
    float dxPrev;
    float minCutoff;
    float beta;
    float dCutoff;
} OneEuro1D;

typedef struct {
    OneEuro1D x;
    OneEuro1D y;
} OneEuro2D;

typedef struct {
    OneEuro1D x;
    OneEuro1D y;
    OneEuro1D z;
} OneEuro3D;

typedef struct {
    int initialized;
    XrQuaternionf qPrev;
    float dAnglePrev;
    float minCutoff;
    float beta;
    float dCutoff;
} OneEuroQuat;

void oneEuroInit(OneEuro1D* f, float minCutoff, float beta, float dCutoff);
void oneEuroReset(OneEuro1D* f);
float oneEuroFilter(OneEuro1D* f, float value, float dtSec);

void oneEuroInit2D(OneEuro2D* f, float minCutoff, float beta, float dCutoff);
void oneEuroReset2D(OneEuro2D* f);
void oneEuroFilter2D(OneEuro2D* f, float x, float y, float dtSec, float* outX, float* outY);

void oneEuroInit3D(OneEuro3D* f, float minCutoff, float beta, float dCutoff);
void oneEuroReset3D(OneEuro3D* f);
Vec3 oneEuroFilter3D(OneEuro3D* f, Vec3 v, float dtSec);

void oneEuroInitQuat(OneEuroQuat* f, float minCutoff, float beta, float dCutoff);
void oneEuroResetQuat(OneEuroQuat* f);
XrQuaternionf oneEuroFilterQuat(OneEuroQuat* f, XrQuaternionf q, float dtSec);

// Expanded magnetic hit-slop for distant VR buttons/scrubbers: if (u, v) falls
// inside [rectX - slopU .. rectX + rectW + slopU] x [rectY - slopV .. rectY + rectH + slopV],
// snaps (outU, outV) smoothly onto the control rect and returns 1; else returns 0.
int oneEuroMagneticSnap(float u, float v,
                        float rectX, float rectY, float rectW, float rectH,
                        float slopU, float slopV,
                        float* outU, float* outV);

#endif
