#include "xr_imu_still.h"

#include <math.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static float quatAngleDeg(XrQuaternionf a, XrQuaternionf b) {
    float dot = fabsf(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w);
    if (dot > 1.0f) {
        dot = 1.0f;
    }
    return 2.0f * acosf(dot) * (180.0f / (float)M_PI);
}

int imuStillIsFlatTabletop(XrQuaternionf ori) {
    XrQuaternionf q = quatNorm(ori);
    // World-space forward (-Z) and right (+X) vectors of the headset
    Vec3 fwd = quatRotate(q, (Vec3){ 0.0f, 0.0f, -1.0f });
    Vec3 right = quatRotate(q, (Vec3){ 1.0f, 0.0f, 0.0f });
    Vec3 up = quatRotate(q, (Vec3){ 0.0f, 1.0f, 0.0f });
    // Upright headset sitting flat on a table has up.y > 0 and both pitch/roll within +/-25 deg.
    if (up.y < 0.0f) {
        return 0;
    }
    float pitchDeg = fabsf(asinf(fmaxf(-1.0f, fminf(1.0f, fwd.y))) * (180.0f / (float)M_PI));
    float rollDeg = fabsf(asinf(fmaxf(-1.0f, fminf(1.0f, right.y))) * (180.0f / (float)M_PI));
    return (pitchDeg <= IMU_STILL_FLAT_MAX_TILT_DEG && rollDeg <= IMU_STILL_FLAT_MAX_TILT_DEG) ? 1 : 0;
}

void imuStillInit(ImuStillDetector* st) {
    if (st == NULL) {
        return;
    }
    memset(st, 0, sizeof(*st));
}

void imuStillReset(ImuStillDetector* st) {
    imuStillInit(st);
}

int imuStillStep(ImuStillDetector* st, XrPosef headPose, int poseValid,
                 int playing, int64_t nowNs) {
    if (st == NULL) {
        return 0;
    }
    if (!poseValid) {
        st->stillSec = 0.0f;
        st->hasLast = 0;
        return 0;
    }
    if (!st->hasLast || nowNs <= st->lastNs) {
        st->hasLast = 1;
        st->lastPose = headPose;
        st->lastNs = nowNs;
        return 0;
    }

    float dt = (float)(nowNs - st->lastNs) * 1e-9f;
    // Clamp giant pauses (e.g. OS suspend) so a single frame jump cannot spoof 8s stillness
    if (dt > 0.5f) {
        st->lastPose = headPose;
        st->lastNs = nowNs;
        st->stillSec = 0.0f;
        return 0;
    }

    Vec3 p0 = { st->lastPose.position.x, st->lastPose.position.y, st->lastPose.position.z };
    Vec3 p1 = { headPose.position.x, headPose.position.y, headPose.position.z };
    Vec3 dp = vecSub(p1, p0);
    float linSpeed = sqrtf(vecDot(dp, dp)) / dt;
    float angSpeed = quatAngleDeg(headPose.orientation, st->lastPose.orientation) / dt;

    st->lastPose = headPose;
    st->lastNs = nowNs;

    // Unlatch once deliberate movement resumes (even while paused)
    if (st->latched) {
        if (linSpeed > IMU_STILL_RESUME_LIN_MS || angSpeed > IMU_STILL_RESUME_ANG_DS) {
            st->movingSec += dt;
            if (st->movingSec >= IMU_STILL_RESUME_HOLD_SEC) {
                st->latched = 0;
                st->movingSec = 0.0f;
                st->stillSec = 0.0f;
            }
        }
        else {
            st->movingSec = 0.0f;
        }
        return 0;
    }

    if (!playing) {
        st->stillSec = 0.0f;
        return 0;
    }

    int isFlat = imuStillIsFlatTabletop(headPose.orientation);
    if (isFlat && linSpeed <= IMU_STILL_MAX_LIN_SPEED_MS && angSpeed <= IMU_STILL_MAX_ANG_SPEED_DS) {
        st->stillSec += dt;
        if (st->stillSec >= IMU_STILL_THRESHOLD_SEC) {
            st->latched = 1;
            st->movingSec = 0.0f;
            st->pendingAutoPause = 1;
            return 1;
        }
    }
    else {
        st->stillSec = 0.0f;
    }
    return 0;
}

int imuStillPollAutoPause(ImuStillDetector* st) {
    if (st == NULL || !st->pendingAutoPause) {
        return 0;
    }
    st->pendingAutoPause = 0;
    return 1;
}
