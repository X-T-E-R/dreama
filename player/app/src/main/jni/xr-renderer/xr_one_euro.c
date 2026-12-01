#include "xr_one_euro.h"

#include <math.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static float oneEuroAlpha(float dtSec, float cutoffHz) {
    if (dtSec <= 0.0f || cutoffHz <= 0.0f) {
        return 1.0f;
    }
    float tau = 1.0f / (2.0f * (float)M_PI * cutoffHz);
    return 1.0f / (1.0f + tau / dtSec);
}

void oneEuroInit(OneEuro1D* f, float minCutoff, float beta, float dCutoff) {
    if (f == NULL) {
        return;
    }
    memset(f, 0, sizeof(*f));
    f->minCutoff = minCutoff > 0.0f ? minCutoff : ONE_EURO_DEFAULT_MIN_CUTOFF;
    f->beta = beta >= 0.0f ? beta : ONE_EURO_DEFAULT_BETA;
    f->dCutoff = dCutoff > 0.0f ? dCutoff : ONE_EURO_DEFAULT_D_CUTOFF;
}

void oneEuroReset(OneEuro1D* f) {
    if (f == NULL) {
        return;
    }
    f->initialized = 0;
    f->xPrev = 0.0f;
    f->dxPrev = 0.0f;
}

float oneEuroFilter(OneEuro1D* f, float value, float dtSec) {
    if (f == NULL) {
        return value;
    }
    if (!isfinite(value)) {
        return f->initialized ? f->xPrev : 0.0f;
    }
    if (!f->initialized || dtSec <= 1e-6f || !isfinite(dtSec)) {
        f->initialized = 1;
        f->xPrev = value;
        f->dxPrev = 0.0f;
        return value;
    }
    float dCutoff = f->dCutoff > 0.0f ? f->dCutoff : ONE_EURO_DEFAULT_D_CUTOFF;
    float minCutoff = f->minCutoff > 0.0f ? f->minCutoff : ONE_EURO_DEFAULT_MIN_CUTOFF;
    float beta = f->beta >= 0.0f ? f->beta : ONE_EURO_DEFAULT_BETA;

    float dx = (value - f->xPrev) / dtSec;
    float aD = oneEuroAlpha(dtSec, dCutoff);
    float dxHat = aD * dx + (1.0f - aD) * f->dxPrev;

    float cutoff = minCutoff + beta * fabsf(dxHat);
    float aX = oneEuroAlpha(dtSec, cutoff);
    float xHat = aX * value + (1.0f - aX) * f->xPrev;

    f->xPrev = xHat;
    f->dxPrev = dxHat;
    return xHat;
}

void oneEuroInit2D(OneEuro2D* f, float minCutoff, float beta, float dCutoff) {
    if (f == NULL) {
        return;
    }
    oneEuroInit(&f->x, minCutoff, beta, dCutoff);
    oneEuroInit(&f->y, minCutoff, beta, dCutoff);
}

void oneEuroReset2D(OneEuro2D* f) {
    if (f == NULL) {
        return;
    }
    oneEuroReset(&f->x);
    oneEuroReset(&f->y);
}

void oneEuroFilter2D(OneEuro2D* f, float x, float y, float dtSec, float* outX, float* outY) {
    float fx = f != NULL ? oneEuroFilter(&f->x, x, dtSec) : x;
    float fy = f != NULL ? oneEuroFilter(&f->y, y, dtSec) : y;
    if (outX != NULL) *outX = fx;
    if (outY != NULL) *outY = fy;
}

void oneEuroInit3D(OneEuro3D* f, float minCutoff, float beta, float dCutoff) {
    if (f == NULL) {
        return;
    }
    oneEuroInit(&f->x, minCutoff, beta, dCutoff);
    oneEuroInit(&f->y, minCutoff, beta, dCutoff);
    oneEuroInit(&f->z, minCutoff, beta, dCutoff);
}

void oneEuroReset3D(OneEuro3D* f) {
    if (f == NULL) {
        return;
    }
    oneEuroReset(&f->x);
    oneEuroReset(&f->y);
    oneEuroReset(&f->z);
}

Vec3 oneEuroFilter3D(OneEuro3D* f, Vec3 v, float dtSec) {
    if (f == NULL) {
        return v;
    }
    Vec3 out;
    out.x = oneEuroFilter(&f->x, v.x, dtSec);
    out.y = oneEuroFilter(&f->y, v.y, dtSec);
    out.z = oneEuroFilter(&f->z, v.z, dtSec);
    return out;
}

void oneEuroInitQuat(OneEuroQuat* f, float minCutoff, float beta, float dCutoff) {
    if (f == NULL) {
        return;
    }
    memset(f, 0, sizeof(*f));
    f->qPrev.w = 1.0f;
    f->minCutoff = minCutoff > 0.0f ? minCutoff : ONE_EURO_DEFAULT_MIN_CUTOFF;
    f->beta = beta >= 0.0f ? beta : ONE_EURO_DEFAULT_BETA;
    f->dCutoff = dCutoff > 0.0f ? dCutoff : ONE_EURO_DEFAULT_D_CUTOFF;
}

void oneEuroResetQuat(OneEuroQuat* f) {
    if (f == NULL) {
        return;
    }
    f->initialized = 0;
    f->qPrev = (XrQuaternionf){ 0.0f, 0.0f, 0.0f, 1.0f };
    f->dAnglePrev = 0.0f;
}

XrQuaternionf oneEuroFilterQuat(OneEuroQuat* f, XrQuaternionf q, float dtSec) {
    XrQuaternionf qn = quatNorm(q);
    if (f == NULL) {
        return qn;
    }
    if (!f->initialized || dtSec <= 1e-6f || !isfinite(dtSec)) {
        f->initialized = 1;
        f->qPrev = qn;
        f->dAnglePrev = 0.0f;
        return qn;
    }
    float dot = f->qPrev.x * qn.x + f->qPrev.y * qn.y + f->qPrev.z * qn.z + f->qPrev.w * qn.w;
    if (dot < 0.0f) {
        qn.x = -qn.x;
        qn.y = -qn.y;
        qn.z = -qn.z;
        qn.w = -qn.w;
        dot = -dot;
    }
    if (dot > 1.0f) {
        dot = 1.0f;
    }
    float angle = 2.0f * acosf(dot);
    float dAngle = angle / dtSec;

    float dCutoff = f->dCutoff > 0.0f ? f->dCutoff : ONE_EURO_DEFAULT_D_CUTOFF;
    float minCutoff = f->minCutoff > 0.0f ? f->minCutoff : ONE_EURO_DEFAULT_MIN_CUTOFF;
    float beta = f->beta >= 0.0f ? f->beta : ONE_EURO_DEFAULT_BETA;

    float aD = oneEuroAlpha(dtSec, dCutoff);
    float dHat = aD * dAngle + (1.0f - aD) * f->dAnglePrev;

    float cutoff = minCutoff + beta * fabsf(dHat);
    float aQ = oneEuroAlpha(dtSec, cutoff);
    XrQuaternionf blended = {
        f->qPrev.x + aQ * (qn.x - f->qPrev.x),
        f->qPrev.y + aQ * (qn.y - f->qPrev.y),
        f->qPrev.z + aQ * (qn.z - f->qPrev.z),
        f->qPrev.w + aQ * (qn.w - f->qPrev.w)
    };
    blended = quatNorm(blended);
    f->qPrev = blended;
    f->dAnglePrev = dHat;
    return blended;
}

int oneEuroMagneticSnap(float u, float v,
                        float rectX, float rectY, float rectW, float rectH,
                        float slopU, float slopV,
                        float* outU, float* outV) {
    if (rectW <= 0.0f || rectH <= 0.0f) {
        if (outU != NULL) *outU = u;
        if (outV != NULL) *outV = v;
        return 0;
    }
    float su = slopU > 0.0f ? slopU : 0.0f;
    float sv = slopV > 0.0f ? slopV : 0.0f;
    float x0 = rectX;
    float y0 = rectY;
    float x1 = rectX + rectW;
    float y1 = rectY + rectH;
    if (u < x0 - su || u > x1 + su || v < y0 - sv || v > y1 + sv) {
        if (outU != NULL) *outU = u;
        if (outV != NULL) *outV = v;
        return 0;
    }
    float cu = u < x0 ? x0 : (u > x1 ? x1 : u);
    float cv = v < y0 ? y0 : (v > y1 ? y1 : v);
    if (outU != NULL) *outU = cu;
    if (outV != NULL) *outV = cv;
    return 1;
}
