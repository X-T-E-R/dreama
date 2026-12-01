// Quest 3S (panther) IMU 8-second tabletop stillness detector.
// Meta Quest 3S has no physical proximity sensor, so removing the headset and
// setting it flat on a table does not trigger OpenXR STOPPING immediately.
// When head linear & angular velocity remain near zero and the headset sits
// near-level for >= 8.0 s while video is playing, this fires a one-shot
// auto-pause signal and stays latched until deliberate head motion resumes.

#ifndef XR_IMU_STILL_H
#define XR_IMU_STILL_H

#include <stdint.h>
#include "xr_math.h"

#define IMU_STILL_THRESHOLD_SEC     8.0f
#define IMU_STILL_MAX_LIN_SPEED_MS  0.012f
#define IMU_STILL_MAX_ANG_SPEED_DS  0.35f
#define IMU_STILL_FLAT_MAX_TILT_DEG 25.0f

// Motion required to unlatch the detector after auto-pause has fired
#define IMU_STILL_RESUME_LIN_MS     0.04f
#define IMU_STILL_RESUME_ANG_DS     3.0f
#define IMU_STILL_RESUME_HOLD_SEC   0.25f

typedef struct {
    int hasLast;
    XrPosef lastPose;
    int64_t lastNs;
    float stillSec;
    float movingSec;
    int latched;
    int pendingAutoPause;
} ImuStillDetector;

void imuStillInit(ImuStillDetector* st);
void imuStillReset(ImuStillDetector* st);

// Advances the detector by one frame. Returns 1 on the exact frame the
// one-shot auto-pause triggers, 0 otherwise.
int imuStillStep(ImuStillDetector* st, XrPosef headPose, int poseValid,
                 int playing, int64_t nowNs);

// Polls and atomically clears the one-shot auto-pause trigger.
int imuStillPollAutoPause(ImuStillDetector* st);

// Helper returning 1 if headPose pitch and roll are within flat tabletop bounds.
int imuStillIsFlatTabletop(XrQuaternionf ori);

#endif
