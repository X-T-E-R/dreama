#include "check.h"
#include "xr_imu_still.h"

#include <math.h>

static XrPosef flatPose(float x, float y, float z, float rollRad) {
    XrPosef p;
    p.position.x = x;
    p.position.y = y;
    p.position.z = z;
    p.orientation.x = 0.0f;
    p.orientation.y = 0.0f;
    p.orientation.z = sinf(rollRad * 0.5f);
    p.orientation.w = cosf(rollRad * 0.5f);
    return p;
}

static void testTabletop8SecTriggersOnce(void) {
    ImuStillDetector d;
    imuStillInit(&d);
    int64_t t = 1000LL * 1000000LL;
    XrPosef table = flatPose(0.0f, 0.8f, 0.0f, 0.0f);
    CHECK(imuStillIsFlatTabletop(table.orientation) == 1);

    // 7.5 seconds of total stillness -> not yet triggered
    for (int i = 0; i < 75; i++) {
        CHECK(imuStillStep(&d, table, 1, 1, t) == 0);
        t += 100LL * 1000000LL;
    }
    CHECK(imuStillPollAutoPause(&d) == 0);

    // Crosses 8.0s threshold -> triggers once!
    int fired = 0;
    for (int i = 0; i < 10; i++) {
        if (imuStillStep(&d, table, 1, 1, t)) {
            fired++;
        }
        t += 100LL * 1000000LL;
    }
    CHECK(fired == 1);
    CHECK(imuStillPollAutoPause(&d) == 1);
    // Second poll clears latch
    CHECK(imuStillPollAutoPause(&d) == 0);

    // Staying still does NOT re-trigger while latched
    for (int i = 0; i < 100; i++) {
        CHECK(imuStillStep(&d, table, 1, 1, t) == 0);
        t += 100LL * 1000000LL;
    }

    // Single 100ms table bump does NOT unlatch (debounce against accidental vibration)
    XrPosef bump = flatPose(0.02f, 0.81f, 0.0f, 0.0f);
    CHECK(imuStillStep(&d, bump, 1, 1, t) == 0);
    t += 100LL * 1000000LL;
    CHECK(d.latched == 1);

    // Picking headset back up and moving steadily for 600ms unlatches cleanly
    for (int i = 1; i <= 6; i++) {
        XrPosef worn = flatPose(0.05f * (float)i, 0.8f + 0.1f * (float)i, 0.0f, 0.0f);
        CHECK(imuStillStep(&d, worn, 1, 1, t) == 0);
        t += 100LL * 1000000LL;
    }
    CHECK(d.latched == 0);

    // Putting it back down on the table for 8s triggers a fresh auto-pause
    int firedAgain = 0;
    for (int i = 0; i < 90; i++) {
        if (imuStillStep(&d, table, 1, 1, t)) {
            firedAgain++;
        }
        t += 100LL * 1000000LL;
    }
    CHECK(firedAgain == 1);
}

static void testReclinedHeadsetDoesNotFalseTrigger(void) {
    ImuStillDetector d;
    imuStillInit(&d);
    int64_t t = 1000LL * 1000000LL;
    // Viewer lying flat looking up at ceiling (pitch = 75 deg -> NOT flat tabletop!)
    float half = 75.0f * (3.14159265f / 180.0f) * 0.5f;
    XrPosef reclined = { { sinf(half), 0.0f, 0.0f, cosf(half) }, { 0.0f, 0.9f, 0.0f } };
    CHECK(imuStillIsFlatTabletop(reclined.orientation) == 0);

    for (int i = 0; i < 120; i++) {
        CHECK(imuStillStep(&d, reclined, 1, 1, t) == 0);
        t += 100LL * 1000000LL;
    }
    CHECK(imuStillPollAutoPause(&d) == 0);
}

static void testPausedDoesNotTrigger(void) {
    ImuStillDetector d;
    imuStillInit(&d);
    int64_t t = 1000LL * 1000000LL;
    XrPosef table = flatPose(0.0f, 0.8f, 0.0f, 0.0f);
    for (int i = 0; i < 120; i++) {
        CHECK(imuStillStep(&d, table, 1, 0, t) == 0);
        t += 100LL * 1000000LL;
    }
    CHECK(imuStillPollAutoPause(&d) == 0);
}

int main(void) {
    testTabletop8SecTriggersOnce();
    testReclinedHeadsetDoesNotFalseTrigger();
    testPausedDoesNotTrigger();
    return checksDone("xr_imu_still");
}
