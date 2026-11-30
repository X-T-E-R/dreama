// Immersive (VR180 / VR360 equirect) playback: which part of the frame each
// eye sees, where a direction lands in the picture, the heading the sphere is
// centred on, and the part of the picture's image each eye's layer shows.

#include "check.h"
#include "xr_immersive_math.h"

#include <math.h>
#include <string.h>

#define PI 3.14159265358979323846
#define DEG (PI / 180.0)

typedef struct {
    double x, y, z, w;
} Quat;

static Quat qMul(Quat a, Quat b) {
    Quat r;
    r.w = a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z;
    r.x = a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y;
    r.y = a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x;
    r.z = a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w;
    return r;
}

static Quat qAxis(double ax, double ay, double az, double angle) {
    Quat q = { ax * sin(angle / 2), ay * sin(angle / 2), az * sin(angle / 2), cos(angle / 2) };
    return q;
}

// A head turned by yaw (about +Y), then pitched (about its own +X), then
// rolled (about its own -Z), the order a person turns, looks up and tilts
static Quat headPose(double yawDeg, double pitchDeg, double rollDeg) {
    Quat q = qAxis(0, 1, 0, yawDeg * DEG);
    q = qMul(q, qAxis(1, 0, 0, pitchDeg * DEG));
    q = qMul(q, qAxis(0, 0, 1, rollDeg * DEG));
    return q;
}

static void qRotate(Quat q, const double v[3], double out[3]) {
    Quat p = { v[0], v[1], v[2], 0 };
    Quat c = { -q.x, -q.y, -q.z, q.w };
    Quat r = qMul(qMul(q, p), c);
    out[0] = r.x;
    out[1] = r.y;
    out[2] = r.z;
}

static double heading(Quat q) {
    return immersiveHeadingFromOrientation((float)q.x, (float)q.y, (float)q.z, (float)q.w);
}

// The difference of two angles, wrapped to a half turn either way
static double angleDiff(double a, double b) {
    return atan2(sin(a - b), cos(a - b));
}

static void testEyeRects(void) {
    ImmersiveRect r = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 0, 0);
    CHECK_NEAR(r.s0, 0.0, 1e-6);
    CHECK_NEAR(r.t0, 0.0, 1e-6);
    CHECK_NEAR(r.sw, 0.5, 1e-6);
    CHECK_NEAR(r.th, 1.0, 1e-6);
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 1, 0);
    CHECK_NEAR(r.s0, 0.5, 1e-6);
    CHECK_NEAR(r.sw, 0.5, 1e-6);
    // Swapped, each eye sees the other half
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 0, 1);
    CHECK_NEAR(r.s0, 0.5, 1e-6);
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 1, 1);
    CHECK_NEAR(r.s0, 0.0, 1e-6);

    // Over/under: the left eye is the top half, which is t from 0.5 up
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_OU, 0, 0);
    CHECK_NEAR(r.s0, 0.0, 1e-6);
    CHECK_NEAR(r.sw, 1.0, 1e-6);
    CHECK_NEAR(r.t0, 0.5, 1e-6);
    CHECK_NEAR(r.th, 0.5, 1e-6);
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_OU, 1, 0);
    CHECK_NEAR(r.t0, 0.0, 1e-6);
    CHECK_NEAR(r.th, 0.5, 1e-6);
    r = immersiveEyeRect(IMMERSIVE_LAYOUT_OU, 0, 1);
    CHECK_NEAR(r.t0, 0.0, 1e-6);

    // Mono: the whole frame to both eyes, swapped or not
    for (int eye = 0; eye < 2; eye++) {
        for (int swap = 0; swap < 2; swap++) {
            r = immersiveEyeRect(IMMERSIVE_LAYOUT_MONO, eye, swap);
            CHECK_NEAR(r.s0, 0.0, 1e-6);
            CHECK_NEAR(r.t0, 0.0, 1e-6);
            CHECK_NEAR(r.sw, 1.0, 1e-6);
            CHECK_NEAR(r.th, 1.0, 1e-6);
        }
    }
}

static void testUv360(void) {
    float u, v;
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 0, 0, -1, &u, &v));
    CHECK_NEAR(u, 0.5, 1e-6);
    CHECK_NEAR(v, 0.5, 1e-6);
    // A quarter turn right is three quarters across, left one quarter
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 1, 0, 0, &u, &v));
    CHECK_NEAR(u, 0.75, 1e-6);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, -1, 0, 0, &u, &v));
    CHECK_NEAR(u, 0.25, 1e-6);
    // Straight behind is the picture's edge, which a 360 still covers
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 0, 0, 1, &u, &v));
    CHECK(u > 0.999f || u < 0.001f);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 1e-4f, 0, 1, &u, &v));
    CHECK(u > 0.999f);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, -1e-4f, 0, 1, &u, &v));
    CHECK(u < 0.001f);
    // The poles are the top and bottom rows, and half way up is three quarters
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 0, 1, 0, &u, &v));
    CHECK_NEAR(v, 1.0, 1e-6);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 0, -1, 0, &u, &v));
    CHECK_NEAR(v, 0.0, 1e-6);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_360, 0, 1, -1, &u, &v));
    CHECK_NEAR(v, 0.75, 1e-5);
    CHECK_NEAR(u, 0.5, 1e-6);
    // Length does not matter
    float u2, v2;
    immersiveDirToUv(IMMERSIVE_PROJ_360, 3, 2, -5, &u, &v);
    immersiveDirToUv(IMMERSIVE_PROJ_360, 0.3f, 0.2f, -0.5f, &u2, &v2);
    CHECK_NEAR(u, u2, 1e-6);
    CHECK_NEAR(v, v2, 1e-6);
    // Degrees are even across: 30 degrees right of ahead is 30/360 on from the middle
    immersiveDirToUv(IMMERSIVE_PROJ_360, (float)sin(30 * DEG), 0, (float)-cos(30 * DEG), &u, &v);
    CHECK_NEAR(u, 0.5 + 30.0 / 360.0, 1e-5);
    // Nothing to point at
    CHECK(!immersiveDirToUv(IMMERSIVE_PROJ_360, 0, 0, 0, &u, &v));
}

static void testUv180(void) {
    float u, v;
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_180, 0, 0, -1, &u, &v));
    CHECK_NEAR(u, 0.5, 1e-6);
    CHECK_NEAR(v, 0.5, 1e-6);
    // The picture's edges are a quarter turn either way
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_180, 1, 0, 0, &u, &v));
    CHECK_NEAR(u, 1.0, 1e-6);
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_180, -1, 0, 0, &u, &v));
    CHECK_NEAR(u, 0.0, 1e-6);
    immersiveDirToUv(IMMERSIVE_PROJ_180, (float)sin(45 * DEG), 0, (float)-cos(45 * DEG), &u, &v);
    CHECK_NEAR(u, 0.75, 1e-5);
    // Behind, and just past the edge, it covers nothing
    CHECK(!immersiveDirToUv(IMMERSIVE_PROJ_180, 0, 0, 1, &u, &v));
    CHECK(!immersiveDirToUv(IMMERSIVE_PROJ_180, 1, 0, 0.05f, &u, &v));
    CHECK(!immersiveDirToUv(IMMERSIVE_PROJ_180, -1, 0, 0.05f, &u, &v));
    // But straight up it does, from any side
    CHECK(immersiveDirToUv(IMMERSIVE_PROJ_180, 0, 1, -1e-3f, &u, &v));
    CHECK_NEAR(v, 1.0, 1e-3);
    // The full height is 180 degrees in both
    immersiveDirToUv(IMMERSIVE_PROJ_180, 0, (float)sin(30 * DEG), (float)-cos(30 * DEG), &u, &v);
    CHECK_NEAR(v, 0.5 + 30.0 / 180.0, 1e-5);
}

static void testFrameCoords(void) {
    float s, t;
    // Side by side: straight ahead is the middle of each half
    ImmersiveRect left = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 0, 0);
    ImmersiveRect right = immersiveEyeRect(IMMERSIVE_LAYOUT_SBS, 1, 0);
    CHECK(immersiveDirToFrame(IMMERSIVE_PROJ_180, left, 0, 0, -1, &s, &t));
    CHECK_NEAR(s, 0.25, 1e-6);
    CHECK_NEAR(t, 0.5, 1e-6);
    CHECK(immersiveDirToFrame(IMMERSIVE_PROJ_180, right, 0, 0, -1, &s, &t));
    CHECK_NEAR(s, 0.75, 1e-6);
    // The right edge of the left eye is the frame's middle, never past it
    immersiveDirToFrame(IMMERSIVE_PROJ_180, left, 1, 0, 0, &s, &t);
    CHECK_NEAR(s, 0.5, 1e-6);
    immersiveDirToFrame(IMMERSIVE_PROJ_180, right, -1, 0, 0, &s, &t);
    CHECK_NEAR(s, 0.5, 1e-6);

    // Over/under 360: the left eye's middle is three quarters up, the right's
    // a quarter, and the zenith is the top of each half
    ImmersiveRect top = immersiveEyeRect(IMMERSIVE_LAYOUT_OU, 0, 0);
    ImmersiveRect bottom = immersiveEyeRect(IMMERSIVE_LAYOUT_OU, 1, 0);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, top, 0, 0, -1, &s, &t);
    CHECK_NEAR(s, 0.5, 1e-6);
    CHECK_NEAR(t, 0.75, 1e-6);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, bottom, 0, 0, -1, &s, &t);
    CHECK_NEAR(t, 0.25, 1e-6);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, bottom, 0, 1, 0, &s, &t);
    CHECK_NEAR(t, 0.5, 1e-6);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, top, 0, -1, 0, &s, &t);
    CHECK_NEAR(t, 0.5, 1e-6);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, top, 1, 0, 0, &s, &t);
    CHECK_NEAR(s, 0.75, 1e-6);

    // Mono is the whole frame
    ImmersiveRect mono = immersiveEyeRect(IMMERSIVE_LAYOUT_MONO, 1, 0);
    immersiveDirToFrame(IMMERSIVE_PROJ_360, mono, -1, 0, 0, &s, &t);
    CHECK_NEAR(s, 0.25, 1e-6);
    CHECK_NEAR(t, 0.5, 1e-6);
}

static void testHeading(void) {
    Quat id = { 0, 0, 0, 1 };
    CHECK_NEAR(heading(id), 0.0, 1e-6);
    const double yaws[] = { 0, 30, -45, 90, 170, -120, 179 };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        double want = yaws[i] * DEG;
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], 0, 0)), want), 0.0, 1e-5);
        // Looking up or down a little or a lot, and tilted, the heading holds
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], 30, 0)), want), 0.0, 1e-5);
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], -60, 0)), want), 0.0, 1e-5);
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], -89.9, 0)), want), 0.0, 1e-4);
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], 0, 25)), want), 0.0, 1e-5);
        // Straight down or straight up, the top of the head says it
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], -90, 0)), want), 0.0, 1e-4);
        CHECK_NEAR(angleDiff(heading(headPose(yaws[i], 90, 0)), want), 0.0, 1e-4);
    }
    // A layer's own pose reads back as the heading it was made from
    for (int deg = -170; deg <= 180; deg += 35) {
        float q[4];
        immersiveYawQuat((float)(deg * DEG), q);
        Quat qq = { q[0], q[1], q[2], q[3] };
        CHECK_NEAR(angleDiff(heading(qq), deg * DEG), 0.0, 1e-5);
    }
}

static void testSphereFrame(void) {
    // The sphere centred on a heading puts that heading at the picture's middle,
    // and the head's right at the picture's right
    const double yaws[] = { 0, 50, -100, 175 };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        float yaw = (float)(yaws[i] * DEG);
        Quat head = headPose(yaws[i], 0, 0);
        double ahead[3] = { 0, 0, -1 };
        double rightV[3] = { 1, 0, 0 };
        double w[3];
        float in[3];
        float out[3];
        qRotate(head, ahead, w);
        in[0] = (float)w[0];
        in[1] = (float)w[1];
        in[2] = (float)w[2];
        immersiveWorldToSphere(yaw, in, out);
        CHECK_NEAR(out[0], 0.0, 1e-5);
        CHECK_NEAR(out[1], 0.0, 1e-5);
        CHECK_NEAR(out[2], -1.0, 1e-5);
        qRotate(head, rightV, w);
        in[0] = (float)w[0];
        in[1] = (float)w[1];
        in[2] = (float)w[2];
        immersiveWorldToSphere(yaw, in, out);
        CHECK_NEAR(out[0], 1.0, 1e-5);
        CHECK_NEAR(out[2], 0.0, 1e-5);

        // The equirect layer's pose turns its middle (-Z) to the same heading
        float q[4];
        immersiveYawQuat(yaw, q);
        Quat lq = { q[0], q[1], q[2], q[3] };
        double mid[3];
        qRotate(lq, ahead, mid);
        CHECK_NEAR(mid[0], -sin(yaw), 1e-5);
        CHECK_NEAR(mid[2], -cos(yaw), 1e-5);
    }

    // Latched at 50 degrees, the head turned on to 80 (left, from above) looks
    // 30 degrees into the picture's left
    float u, v;
    float in[3] = { (float)-sin(80 * DEG), 0.0f, (float)-cos(80 * DEG) };
    float out[3];
    immersiveWorldToSphere((float)(50 * DEG), in, out);
    immersiveDirToUv(IMMERSIVE_PROJ_360, out[0], out[1], out[2], &u, &v);
    CHECK_NEAR(u, 0.5 - 30.0 / 360.0, 1e-5);
    immersiveDirToUv(IMMERSIVE_PROJ_180, out[0], out[1], out[2], &u, &v);
    CHECK_NEAR(u, 0.5 - 30.0 / 180.0, 1e-5);

    // A recentre re-latches: the same head, latched where it now faces, is
    // back at the middle
    immersiveWorldToSphere((float)(80 * DEG), in, out);
    immersiveDirToUv(IMMERSIVE_PROJ_180, out[0], out[1], out[2], &u, &v);
    CHECK_NEAR(u, 0.5, 1e-5);
    // And a head latched while looking at the floor is centred on where its
    // face would be had it looked up
    float yaw = (float)heading(headPose(-35, -85, 0));
    CHECK_NEAR(angleDiff(yaw, -35 * DEG), 0.0, 1e-4);
}

static void testLayerAngles(void) {
    float c, up, lo;
    immersiveLayerAngles(IMMERSIVE_PROJ_360, &c, &up, &lo);
    CHECK_NEAR(c, 2 * PI, 1e-5);
    CHECK_NEAR(up, PI / 2, 1e-5);
    CHECK_NEAR(lo, -PI / 2, 1e-5);
    immersiveLayerAngles(IMMERSIVE_PROJ_180, &c, &up, &lo);
    CHECK_NEAR(c, PI, 1e-5);
    CHECK_NEAR(up, PI / 2, 1e-5);
    CHECK_NEAR(lo, -PI / 2, 1e-5);
    immersiveLayerAngles(IMMERSIVE_PROJ_FLAT, &c, &up, &lo);
    CHECK_NEAR(c, 0, 1e-9);
    CHECK(immersiveProjectionValid(IMMERSIVE_PROJ_180));
    CHECK(immersiveProjectionValid(IMMERSIVE_PROJ_360));
    CHECK(!immersiveProjectionValid(IMMERSIVE_PROJ_FLAT));
    CHECK(!immersiveProjectionValid(7));
}

// The layer reads each eye straight out of the flat picture's own image,
// where the plain draw left the whole frame upright at its own size
static void testChainEyeTexels(void) {
    int x, y, w, h;
    // Side by side 5760x2880: left eye the left half, a texel off each side
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 0, 0, 5760, 2880, 1, &x, &y, &w, &h);
    CHECK(x == 1 && y == 0 && w == 2878 && h == 2880);
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 1, 0, 5760, 2880, 1, &x, &y, &w, &h);
    CHECK(x == 2881 && y == 0 && w == 2878 && h == 2880);
    // Swapped, each eye the other half
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 0, 1, 5760, 2880, 1, &x, &y, &w, &h);
    CHECK(x == 2881 && w == 2878);
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 1, 1, 5760, 2880, 1, &x, &y, &w, &h);
    CHECK(x == 1 && w == 2878);
    // Over/under 3840x3840: the left eye is the top of the picture, the upper
    // rows of an upright image
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_OU, 0, 0, 3840, 3840, 1, &x, &y, &w, &h);
    CHECK(x == 0 && y == 1921 && w == 3840 && h == 1918);
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_OU, 1, 0, 3840, 3840, 1, &x, &y, &w, &h);
    CHECK(x == 0 && y == 1 && w == 3840 && h == 1918);
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_OU, 0, 1, 3840, 3840, 1, &x, &y, &w, &h);
    CHECK(y == 1);
    // Mono is the whole frame for either eye, nothing taken off
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_MONO, 1, 1, 3840, 1920, 1, &x, &y, &w, &h);
    CHECK(x == 0 && y == 0 && w == 3840 && h == 1920);
    // An odd width splits with the spare column on the right eye, and both
    // eyes still lose the same
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 0, 0, 3841, 1920, 0, &x, &y, &w, &h);
    CHECK(x == 0 && w == 1920);
    immersiveChainEyeTexels(IMMERSIVE_LAYOUT_SBS, 1, 0, 3841, 1920, 0, &x, &y, &w, &h);
    CHECK(x == 1920 && w == 1921);

    // The texel rectangles agree with the texture coordinate halves the
    // shader samples: the same eye, the same half, for every layout and swap
    for (int layout = IMMERSIVE_LAYOUT_MONO; layout <= IMMERSIVE_LAYOUT_OU; layout++) {
        for (int swap = 0; swap < 2; swap++) {
            for (int eye = 0; eye < 2; eye++) {
                ImmersiveRect r = immersiveEyeRect(layout, eye, swap);
                immersiveChainEyeTexels(layout, eye, swap, 4000, 2000, 0, &x, &y, &w, &h);
                CHECK_NEAR(x / 4000.0, r.s0, 1e-9);
                CHECK_NEAR(y / 2000.0, r.t0, 1e-9);
                CHECK_NEAR(w / 4000.0, r.sw, 1e-9);
                CHECK_NEAR(h / 2000.0, r.th, 1e-9);
            }
        }
    }
}

// The chain the compositor's sphere reads from: the decoded frame's own size
// wherever it fits, scaled down with its shape kept where it does not
static void testChainSize(void) {
    int w, h;
    immersiveChainSize(7680, 3840, 0, 0, &w, &h);
    CHECK(w == 7680 && h == 3840);
    immersiveChainSize(5760, 2880, 8192, 8192, &w, &h);
    CHECK(w == 5760 && h == 2880);
    // Bigger than the most it is ever made, whatever the runtime would take
    immersiveChainSize(10000, 5000, 0, 0, &w, &h);
    CHECK(w == 8192 && h == 4096);
    immersiveChainSize(10000, 5000, 16384, 16384, &w, &h);
    CHECK(w == 8192 && h == 4096);
    // A smaller limit of GL's or the runtime's halves an 8K frame
    immersiveChainSize(7680, 3840, 4096, 4096, &w, &h);
    CHECK(w == 4096 && h == 2048);
    immersiveChainSize(4096, 8192, 4096, 4096, &w, &h);
    CHECK(w == 2048 && h == 4096);
    // An odd size that fits is taken as it is
    immersiveChainSize(3841, 1921, 0, 0, &w, &h);
    CHECK(w == 3841 && h == 1921);
    // Scaled down, to even texels
    immersiveChainSize(9000, 4501, 0, 0, &w, &h);
    CHECK(w <= 8192 && h <= 4096 && (w % 2) == 0 && (h % 2) == 0);
    CHECK_NEAR((double)w / h, 9000.0 / 4501.0, 0.002);
    // A frame of no size leaves the chain as it is
    immersiveChainSize(0, 0, 0, 0, &w, &h);
    CHECK(w == 0 && h == 0);
    immersiveChainSize(1920, -1, 0, 0, &w, &h);
    CHECK(w == 0 && h == 0);
}

static void testWrapAndRecentre(void) {
    CHECK_NEAR(immersiveWrapAngle(0.0f), 0.0, 1e-6);
    CHECK_NEAR(immersiveWrapAngle((float)(1.5 * PI)), -0.5 * PI, 1e-5);
    CHECK_NEAR(immersiveWrapAngle((float)(-1.5 * PI)), 0.5 * PI, 1e-5);
    CHECK_NEAR(immersiveWrapAngle((float)(4.25 * PI)), 0.25 * PI, 1e-5);
    CHECK_NEAR(fabs(immersiveWrapAngle((float)PI)), PI, 1e-5);
    CHECK_NEAR(immersiveWrapAngle(NAN), 0.0, 1e-9);
    CHECK_NEAR(immersiveWrapAngle(INFINITY), 0.0, 1e-9);

    // The system's recentre turns the new space's forward to where the head
    // faces: the picture's middle is then straight ahead in the new space
    const double heads[] = { 0, 40, -95, 178, -178 };
    for (unsigned i = 0; i < sizeof(heads) / sizeof(heads[0]); i++) {
        float headYaw = (float)heading(headPose(heads[i], 15, 0));
        float spaceYaw = (float)heading(headPose(heads[i], 0, 0));
        CHECK_NEAR(angleDiff(immersiveRecentredYaw(headYaw, spaceYaw), 0.0), 0.0, 1e-4);
    }
    // Whatever the new space's turn, the new heading put back through it is
    // where the head faced in the old space: the picture lands on the face
    const double spaces[] = { 0, 30, -60, 120, 179 };
    for (unsigned i = 0; i < sizeof(heads) / sizeof(heads[0]); i++) {
        for (unsigned k = 0; k < sizeof(spaces) / sizeof(spaces[0]); k++) {
            float headYaw = (float)(heads[i] * DEG);
            float spaceYaw = (float)(spaces[k] * DEG);
            float yaw = immersiveRecentredYaw(headYaw, spaceYaw);
            CHECK(yaw > -PI - 1e-5 && yaw <= PI + 1e-5);
            CHECK_NEAR(angleDiff(yaw + spaceYaw, headYaw), 0.0, 1e-5);
        }
    }
}

// The panel the subtitles and the bar go against round the viewer: always
// 8 m off and 50 degrees wide from there, facing back
static void testPanel(void) {
    const double D = IMMERSIVE_PANEL_DIST_M;
    CHECK_NEAR(D, 8.0, 1e-9);
    double width = immersivePanelWidthM(IMMERSIVE_PANEL_DIST_M);
    CHECK_NEAR(width, 2.0 * 8.0 * tan(25.0 * DEG), 1e-4);
    CHECK_NEAR(2.0 * atan(0.5 * width / D) / DEG, 50.0, 1e-3);
    // Moved in or out, still 50 degrees wide
    const float dists[] = { IMMERSIVE_PANEL_DIST_MIN_M, 3.5f, IMMERSIVE_PANEL_DIST_MAX_M };
    for (unsigned i = 0; i < sizeof(dists) / sizeof(dists[0]); i++) {
        double w = immersivePanelWidthM(dists[i]);
        CHECK_NEAR(2.0 * atan(0.5 * w / dists[i]) / DEG, 50.0, 1e-3);
    }
    float origin[3] = { 0, 0, 0 };
    float pos[3];
    float q[4];
    immersivePanelPlace(0.0f, IMMERSIVE_PANEL_DIST_M, origin, pos, q);
    CHECK_NEAR(pos[0], 0.0, 1e-6);
    CHECK_NEAR(pos[1], 0.0, 1e-6);
    CHECK_NEAR(pos[2], -D, 1e-5);
    // At a viewer's 3.5 m, that much off
    immersivePanelPlace(0.0f, 3.5f, origin, pos, q);
    CHECK_NEAR(pos[2], -3.5, 1e-5);
    // Turned a quarter left (about +Y), it is off to the left
    immersivePanelPlace((float)(90 * DEG), IMMERSIVE_PANEL_DIST_M, origin, pos, q);
    CHECK_NEAR(pos[0], -D, 1e-5);
    CHECK_NEAR(pos[2], 0.0, 1e-5);
    const double yaws[] = { 0, 35, -80, 150, -179 };
    float anchor[3] = { 0.3f, -0.2f, 0.5f };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        immersivePanelPlace((float)(yaws[i] * DEG), IMMERSIVE_PANEL_DIST_M, anchor, pos, q);
        double d[3] = { anchor[0] - pos[0], anchor[1] - pos[1], anchor[2] - pos[2] };
        // Level with the anchor, the fixed distance off, toward the heading
        CHECK_NEAR(d[1], 0.0, 1e-6);
        CHECK_NEAR(sqrt(d[0] * d[0] + d[2] * d[2]), D, 1e-5);
        CHECK_NEAR(angleDiff(atan2(d[0], d[2]), yaws[i] * DEG), 0.0, 1e-5);
        // Its face (+Z) toward the anchor
        Quat qq = { q[0], q[1], q[2], q[3] };
        double face[3] = { 0, 0, 1 };
        double out[3];
        qRotate(qq, face, out);
        CHECK_NEAR(out[0] * d[0] / D + out[1] * d[1] / D + out[2] * d[2] / D, 1.0, 1e-5);
    }
}

// The viewer's 字幕距离 on the palette's 舒适 tab: nothing, nonsense or not
// above 0 is the default, the rest held to 2.5 to 12 m
static void testPanelDistClamp(void) {
    CHECK(immersivePanelDistClamp(0.0f) == IMMERSIVE_PANEL_DIST_M);
    CHECK(immersivePanelDistClamp(-3.0f) == IMMERSIVE_PANEL_DIST_M);
    CHECK(immersivePanelDistClamp(NAN) == IMMERSIVE_PANEL_DIST_M);
    CHECK(immersivePanelDistClamp(INFINITY) == IMMERSIVE_PANEL_DIST_M);
    CHECK(immersivePanelDistClamp(3.5f) == 3.5f);
    CHECK(immersivePanelDistClamp(8.0f) == 8.0f);
    CHECK(immersivePanelDistClamp(1.0f) == IMMERSIVE_PANEL_DIST_MIN_M);
    CHECK(immersivePanelDistClamp(40.0f) == IMMERSIVE_PANEL_DIST_MAX_M);
    // The 3 to 4 m to set against 8 is inside it, and so is the default
    CHECK(IMMERSIVE_PANEL_DIST_MIN_M <= 3.0f);
    CHECK(IMMERSIVE_PANEL_DIST_M > IMMERSIVE_PANEL_DIST_MIN_M);
    CHECK(IMMERSIVE_PANEL_DIST_M < IMMERSIVE_PANEL_DIST_MAX_M);
    // The palette's 2 m is in front of the panel at its nearest (and kept
    // there: test_palette's testPaletteFarPin)
    CHECK(IMMERSIVE_PALETTE_PIN_DIST_M < IMMERSIVE_PANEL_DIST_MIN_M);
}

#define IPD_M 0.063

// Far enough that the eyes barely turn in from where the picture has them:
// under half a degree of vergence (an eighth of a dioptre to focus), against
// the near-on one and a half degrees the old 2.5 m asked for, and inside what
// the eyes fuse without a second look between the sphere and the panel
static void testPanelVergence(void) {
    double D = IMMERSIVE_PANEL_DIST_M;
    double vergeDeg = 2.0 * atan(0.5 * IPD_M / D) / DEG;
    double oldDeg = 2.0 * atan(0.5 * IPD_M / 2.5) / DEG;
    CHECK(vergeDeg < 0.5);
    CHECK(oldDeg > 1.4);
    CHECK(vergeDeg < oldDeg / 3.0);
    // Focus demand, dioptres
    CHECK(1.0 / D <= 0.125 + 1e-9);
    // In the 6 to 10 m the comfort work puts it in
    CHECK(D >= 6.0 && D <= 10.0);
}

// The toast and the readout hang off the eyes at the panel's distance, as big
// to the eye as they are at their own
static void testHeadUiWidth(void) {
    // A 0.6 m toast at 1.6 m is 2.4 m at 8 m: the same angle
    const float D = IMMERSIVE_PANEL_DIST_M;
    float w = immersiveHeadUiWidthM(0.6f, 1.6f, D);
    CHECK_NEAR(w, 0.6 * 8.0 / 1.6, 1e-5);
    CHECK_NEAR(2.0 * atan(0.5 * w / IMMERSIVE_PANEL_DIST_M), 2.0 * atan(0.5 * 0.6 / 1.6), 1e-6);
    // With the panel moved in, it follows, the same angle again
    float w35 = immersiveHeadUiWidthM(0.6f, 1.6f, 3.5f);
    CHECK_NEAR(2.0 * atan(0.5 * w35 / 3.5), 2.0 * atan(0.5 * 0.6 / 1.6), 1e-6);
    // Already at the panel: as it was
    CHECK_NEAR(immersiveHeadUiWidthM(1.0f, IMMERSIVE_PANEL_DIST_M, D), 1.0, 1e-6);
    // No distance to scale from or to: left alone rather than blown up
    CHECK_NEAR(immersiveHeadUiWidthM(0.5f, 0.0f, D), 0.5, 1e-6);
    CHECK_NEAR(immersiveHeadUiWidthM(0.5f, -1.0f, D), 0.5, 1e-6);
    CHECK_NEAR(immersiveHeadUiWidthM(0.5f, NAN, D), 0.5, 1e-6);
    CHECK_NEAR(immersiveHeadUiWidthM(0.5f, 1.6f, 0.0f), 0.5, 1e-6);
    CHECK_NEAR(immersiveHeadUiWidthM(0.5f, 1.6f, NAN), 0.5, 1e-6);
}

static ImmersiveUiIn uiNothing(void) {
    ImmersiveUiIn in;
    memset(&in, 0, sizeof(in));
    in.paletteGazeDeg = -1.0f;
    return in;
}

// Whether something is up to point at round the viewer, which the ray is
// drawn for: the bar, a panel, a drag, or a palette in use
static void testUiShown(void) {
    ImmersiveUiState st;
    immersiveUiReset(&st);
    ImmersiveUiIn in = uiNothing();
    CHECK(immersiveUiStep(&st, &in) == 0);

    in = uiNothing();
    in.transportShown = 1;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in = uiNothing();
    in.modalOpen = 1;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in = uiNothing();
    in.grabbing = 1;
    CHECK(immersiveUiStep(&st, &in) == 1);

    // A palette left open on the hand out of sight is not something up
    in = uiNothing();
    in.paletteShown = 1;
    in.paletteGazeDeg = 70.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    CHECK(st.paletteInUse == 0);
    // Pointed at, or being dragged, it is, wherever the eyes are
    in.paletteHovered = 1;
    CHECK(immersiveUiStep(&st, &in) == 1);
    CHECK(st.paletteInUse == 1);
    in.paletteHovered = 0;
    in.paletteDragging = 1;
    CHECK(immersiveUiStep(&st, &in) == 1);
    // A drag carries on even as the palette goes out of view
    in.paletteShown = 0;
    CHECK(immersiveUiStep(&st, &in) == 1);
    CHECK(st.paletteInUse == 1);
    in.paletteDragging = 0;
    CHECK(immersiveUiStep(&st, &in) == 0);
    CHECK(st.paletteInUse == 0);
    // Not shown, nothing else counts
    in = uiNothing();
    in.palettePinned = 1;
    in.paletteHovered = 1;
    in.paletteHandMode = 1;
    in.paletteGazeDeg = 0.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    CHECK(st.paletteInUse == 0 && st.paletteAimed == 0);
}

// Pinned, or up on a tracked hand, the palette is in use only while it is
// within 50 degrees of the gaze, the angle it is culled past on the hand: one
// pinned behind the viewer, or a hand left up while they look away at the
// picture, neither dims it nor draws the ray
static void testUiPaletteHeld(void) {
    // The same as PALETTE_CULL_ANGLE_DEG: held to it at compile time in xr_input.c
    CHECK(IMMERSIVE_PALETTE_HELD_LOOK_DEG == 50.0f);
    CHECK(IMMERSIVE_PALETTE_HELD_LOOK_DEG > IMMERSIVE_PALETTE_LOOK_EXIT_DEG);
    for (int mode = 0; mode < 2; mode++) {
        ImmersiveUiState st;
        immersiveUiReset(&st);
        ImmersiveUiIn in = uiNothing();
        in.paletteShown = 1;
        if (mode == 0) {
            in.palettePinned = 1;
        }
        else {
            in.paletteHandMode = 1;
        }
        // Looked away: before, held counted wherever the eyes were
        in.paletteGazeDeg = 70.0f;
        CHECK(immersiveUiStep(&st, &in) == 0);
        CHECK(st.paletteInUse == 0);
        in.paletteGazeDeg = IMMERSIVE_PALETTE_HELD_LOOK_DEG + 0.5f;
        CHECK(immersiveUiStep(&st, &in) == 0);
        // Within 50 degrees, wider than a look on one shown on the hand (30)
        in.paletteGazeDeg = IMMERSIVE_PALETTE_HELD_LOOK_DEG;
        CHECK(immersiveUiStep(&st, &in) == 1);
        CHECK(st.paletteInUse == 1);
        in.paletteGazeDeg = 45.0f;
        CHECK(immersiveUiStep(&st, &in) == 1);
        in.paletteGazeDeg = 20.0f;
        CHECK(immersiveUiStep(&st, &in) == 1);
        // The head not placed: not known to be in view
        in.paletteGazeDeg = -1.0f;
        CHECK(immersiveUiStep(&st, &in) == 0);
        CHECK(st.paletteInUse == 0);
        // Pointed at from out of view still counts
        in.paletteGazeDeg = 80.0f;
        in.paletteHovered = 1;
        CHECK(immersiveUiStep(&st, &in) == 1);
    }
    // Just shown on the hand, a controller's, at 45 degrees: not looked at
    ImmersiveUiState st;
    immersiveUiReset(&st);
    ImmersiveUiIn in = uiNothing();
    in.paletteShown = 1;
    in.paletteGazeDeg = 45.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
}

// Round the viewer the bar's controls are on the palette's dock, so the bar
// is never up there, whatever Java says, but for a session whose dock could
// not be made, where it is Java's word as on a flat picture
static void testBarShown(void) {
    CHECK(immersiveBarShown(0, 0) == 0);
    CHECK(immersiveBarShown(1, 0) == 0);
    CHECK(immersiveBarShown(0, 1) == 0);
    CHECK(immersiveBarShown(1, 1) == 1);
}

static void quatOf(Quat* q, const float f[4]) {
    q->x = f[0];
    q->y = f[1];
    q->z = f[2];
    q->w = f[3];
}

static void comfortDir(float yaw, ImmersiveComfort c, int eye, int stereo, const double v[3],
                       double out[3]) {
    float f[4];
    immersiveComfortQuat(yaw, &c, eye, stereo, f);
    Quat q;
    quatOf(&q, f);
    qRotate(q, v, out);
}

static ImmersiveComfort comfortNone(void) {
    ImmersiveComfort c;
    memset(&c, 0, sizeof(c));
    return c;
}

// Nothing set is the heading alone, exactly as before, for either eye, stereo
// or mono, and a null set the same
static void testComfortIdentity(void) {
    const float yaws[] = { 0.0f, 0.7f, -2.5f, 3.1f };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        float want[4];
        immersiveYawQuat(yaws[i], want);
        ImmersiveComfort c = comfortNone();
        for (int eye = 0; eye < 2; eye++) {
            for (int stereo = 0; stereo < 2; stereo++) {
                float got[4];
                immersiveComfortQuat(yaws[i], &c, eye, stereo, got);
                for (int k = 0; k < 4; k++) {
                    CHECK(got[k] == want[k]);
                }
                immersiveComfortQuat(yaws[i], NULL, eye, stereo, got);
                for (int k = 0; k < 4; k++) {
                    CHECK(got[k] == want[k]);
                }
            }
        }
    }
}

// Which way each one turns the picture, seen by a viewer looking down -Z
static void testComfortSigns(void) {
    const double fwd[3] = { 0, 0, -1 };
    const double up[3] = { 0, 1, 0 };
    double out[3];
    // 抬高: the middle goes up by the angle
    ImmersiveComfort c = comfortNone();
    c.pitchDeg = 10.0f;
    comfortDir(0.0f, c, 0, 1, fwd, out);
    CHECK_NEAR(out[1], sin(10.0 * DEG), 1e-5);
    CHECK_NEAR(out[0], 0.0, 1e-6);
    c.pitchDeg = -20.0f;
    comfortDir(0.0f, c, 1, 1, fwd, out);
    CHECK_NEAR(out[1], -sin(20.0 * DEG), 1e-5);
    // Raised and turned to a heading: up about the horizontal at that heading
    c.pitchDeg = 10.0f;
    comfortDir((float)(90 * DEG), c, 0, 0, fwd, out);
    CHECK_NEAR(out[0], -cos(10.0 * DEG), 1e-5);
    CHECK_NEAR(out[1], sin(10.0 * DEG), 1e-5);
    CHECK_NEAR(out[2], 0.0, 1e-5);
    // 顺时针: the picture's up leans to the right, the middle stays put
    c = comfortNone();
    c.rollDeg = 5.0f;
    comfortDir(0.0f, c, 0, 1, up, out);
    CHECK_NEAR(out[0], sin(5.0 * DEG), 1e-5);
    CHECK_NEAR(out[1], cos(5.0 * DEG), 1e-5);
    comfortDir(0.0f, c, 0, 1, fwd, out);
    CHECK_NEAR(out[0], 0.0, 1e-6);
    CHECK_NEAR(out[1], 0.0, 1e-6);
    // Levelled after it is raised: about the raised line of sight, which stays put
    c.pitchDeg = 30.0f;
    comfortDir(0.0f, c, 0, 0, fwd, out);
    CHECK_NEAR(out[0], 0.0, 1e-6);
    CHECK_NEAR(out[1], sin(30.0 * DEG), 1e-5);
    // 推远: the left eye's picture to the left, the right's to the right, half each
    c = comfortNone();
    c.parallaxDeg = 1.0f;
    comfortDir(0.0f, c, 0, 1, fwd, out);
    CHECK_NEAR(out[0], -sin(0.5 * DEG), 1e-6);
    CHECK_NEAR(out[1], 0.0, 1e-6);
    comfortDir(0.0f, c, 1, 1, fwd, out);
    CHECK_NEAR(out[0], sin(0.5 * DEG), 1e-6);
    // 拉近 the other way
    c.parallaxDeg = -0.6f;
    comfortDir(0.0f, c, 0, 1, fwd, out);
    CHECK_NEAR(out[0], sin(0.3 * DEG), 1e-6);
    comfortDir(0.0f, c, 1, 1, fwd, out);
    CHECK_NEAR(out[0], -sin(0.3 * DEG), 1e-6);
    // 右眼上移: the right eye's picture up, the left's down, half each
    c = comfortNone();
    c.verticalDeg = 0.5f;
    comfortDir(0.0f, c, 1, 1, fwd, out);
    CHECK_NEAR(out[1], sin(0.25 * DEG), 1e-6);
    CHECK_NEAR(out[0], 0.0, 1e-6);
    comfortDir(0.0f, c, 0, 1, fwd, out);
    CHECK_NEAR(out[1], -sin(0.25 * DEG), 1e-6);
    // The two eyes' difference is the whole of what was asked, at any heading
    // and raise: what the eyes have to fuse
    c = comfortNone();
    c.parallaxDeg = 0.8f;
    c.verticalDeg = -0.4f;
    c.pitchDeg = 25.0f;
    c.rollDeg = 4.0f;
    double l[3];
    double r[3];
    comfortDir(1.2f, c, 0, 1, fwd, l);
    comfortDir(1.2f, c, 1, 1, fwd, r);
    double dot = l[0] * r[0] + l[1] * r[1] + l[2] * r[2];
    CHECK_NEAR(acos(dot > 1.0 ? 1.0 : dot) / DEG, sqrt(0.8 * 0.8 + 0.4 * 0.4), 2e-3);
    // Mono: one picture for both eyes, so neither per eye turn
    float a[4];
    float b[4];
    float want[4];
    ImmersiveComfort whole = comfortNone();
    whole.pitchDeg = c.pitchDeg;
    whole.rollDeg = c.rollDeg;
    immersiveComfortQuat(1.2f, &whole, 0, 1, want);
    immersiveComfortQuat(1.2f, &c, 0, 0, a);
    immersiveComfortQuat(1.2f, &c, 1, 0, b);
    for (int k = 0; k < 4; k++) {
        CHECK_NEAR(a[k], want[k], 1e-7);
        CHECK_NEAR(b[k], want[k], 1e-7);
    }
    // Always a unit turn
    double n = a[0] * a[0] + a[1] * a[1] + a[2] * a[2] + a[3] * a[3];
    CHECK_NEAR(n, 1.0, 1e-6);
}

// Held to the ranges the palette offers, a non-number to none
static void testComfortClamp(void) {
    ImmersiveComfort c;
    c.parallaxDeg = 5.0f;
    c.verticalDeg = -3.0f;
    c.pitchDeg = 90.0f;
    c.rollDeg = NAN;
    immersiveComfortClamp(&c);
    CHECK_NEAR(c.parallaxDeg, IMMERSIVE_COMFORT_PARALLAX_MAX_DEG, 1e-9);
    CHECK_NEAR(c.verticalDeg, -IMMERSIVE_COMFORT_VERTICAL_MAX_DEG, 1e-9);
    CHECK_NEAR(c.pitchDeg, IMMERSIVE_COMFORT_PITCH_MAX_DEG, 1e-9);
    CHECK_NEAR(c.rollDeg, 0.0, 1e-9);
    c.parallaxDeg = 0.3f;
    c.verticalDeg = -0.05f;
    c.pitchDeg = -12.0f;
    c.rollDeg = 2.5f;
    immersiveComfortClamp(&c);
    CHECK_NEAR(c.parallaxDeg, 0.3, 1e-6);
    CHECK_NEAR(c.verticalDeg, -0.05, 1e-6);
    CHECK_NEAR(c.pitchDeg, -12.0, 1e-6);
    CHECK_NEAR(c.rollDeg, 2.5, 1e-6);
    immersiveComfortClamp(NULL);
    // Out of range is turned as the most, not past it
    ImmersiveComfort far = comfortNone();
    far.pitchDeg = 80.0f;
    ImmersiveComfort most = comfortNone();
    most.pitchDeg = IMMERSIVE_COMFORT_PITCH_MAX_DEG;
    float a[4];
    float b[4];
    immersiveComfortQuat(0.4f, &far, 0, 1, a);
    immersiveComfortQuat(0.4f, &most, 0, 1, b);
    for (int k = 0; k < 4; k++) {
        CHECK_NEAR(a[k], b[k], 1e-7);
    }
    // The shared ranges, the same the panel distance is held to
    CHECK(IMMERSIVE_COMFORT_PARALLAX_MAX_DEG <= 1.0f);
    CHECK(IMMERSIVE_COMFORT_VERTICAL_MAX_DEG <= 1.0f);
    CHECK(IMMERSIVE_UI_DIST_MIN_M == IMMERSIVE_PANEL_DIST_MIN_M);
    CHECK(IMMERSIVE_UI_DIST_MAX_M == IMMERSIVE_PANEL_DIST_MAX_M);
    CHECK(IMMERSIVE_UI_DIST_DEFAULT_M == IMMERSIVE_PANEL_DIST_M);
}

// Back into the sphere's frame: the inverse of the turn, and with the
// heading alone the same as immersiveWorldToSphere, which the own pass used
static void testQuatRotateInv(void) {
    const double vs[][3] = { { 0, 0, -1 }, { 1, 0, 0 }, { 0.3, -0.5, 0.81 } };
    ImmersiveComfort c = comfortNone();
    c.parallaxDeg = -0.7f;
    c.verticalDeg = 0.3f;
    c.pitchDeg = -17.0f;
    c.rollDeg = 6.0f;
    for (int eye = 0; eye < 2; eye++) {
        float q[4];
        immersiveComfortQuat(-1.9f, &c, eye, 1, q);
        Quat qq;
        quatOf(&qq, q);
        for (unsigned i = 0; i < sizeof(vs) / sizeof(vs[0]); i++) {
            double w[3];
            qRotate(qq, vs[i], w);
            float wf[3] = { (float)w[0], (float)w[1], (float)w[2] };
            float back[3];
            immersiveQuatRotateInv(q, wf, back);
            for (int k = 0; k < 3; k++) {
                CHECK_NEAR(back[k], vs[i][k], 1e-5);
            }
        }
    }
    const float yaws[] = { 0.0f, 0.9f, -2.2f };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        float q[4];
        immersiveYawQuat(yaws[i], q);
        for (unsigned j = 0; j < sizeof(vs) / sizeof(vs[0]); j++) {
            float v[3] = { (float)vs[j][0], (float)vs[j][1], (float)vs[j][2] };
            float a[3];
            float b[3];
            immersiveQuatRotateInv(q, v, a);
            immersiveWorldToSphere(yaws[i], v, b);
            for (int k = 0; k < 3; k++) {
                CHECK_NEAR(a[k], b[k], 1e-6);
            }
        }
    }
}

// The panel raised with the picture: on the line through its middle, the
// same distance off, facing the anchor, its lines still level
static void testPanelPitched(void) {
    float anchor[3] = { 0.2f, 1.1f, -0.4f };
    float pos[3];
    float q[4];
    float pos0[3];
    float q0[4];
    const double yaws[] = { 0, 40, -120 };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        float yaw = (float)(yaws[i] * DEG);
        // Not raised: where it always was
        immersivePanelPlacePitched(yaw, 0.0f, 6.0f, anchor, pos, q);
        immersivePanelPlace(yaw, 6.0f, anchor, pos0, q0);
        for (int k = 0; k < 3; k++) {
            CHECK_NEAR(pos[k], pos0[k], 1e-6);
        }
        for (int k = 0; k < 4; k++) {
            CHECK_NEAR(q[k], q0[k], 1e-6);
        }
        const double pitches[] = { 20, -35 };
        for (unsigned j = 0; j < 2; j++) {
            float pitch = (float)(pitches[j] * DEG);
            immersivePanelPlacePitched(yaw, pitch, 6.0f, anchor, pos, q);
            double d[3] = { pos[0] - anchor[0], pos[1] - anchor[1], pos[2] - anchor[2] };
            double len = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
            CHECK_NEAR(len, 6.0, 1e-4);
            // Along the picture's middle as the comfort turn puts it
            ImmersiveComfort c = comfortNone();
            c.pitchDeg = (float)pitches[j];
            const double fwd[3] = { 0, 0, -1 };
            double mid[3];
            comfortDir(yaw, c, 0, 0, fwd, mid);
            for (int k = 0; k < 3; k++) {
                CHECK_NEAR(d[k] / len, mid[k], 1e-5);
            }
            Quat qq;
            quatOf(&qq, q);
            double face[3] = { 0, 0, 1 };
            double right[3] = { 1, 0, 0 };
            double f[3];
            double r[3];
            qRotate(qq, face, f);
            qRotate(qq, right, r);
            // Face toward the anchor, and its x level
            CHECK_NEAR(-(f[0] * d[0] + f[1] * d[1] + f[2] * d[2]) / len, 1.0, 1e-5);
            CHECK_NEAR(r[1], 0.0, 1e-6);
        }
    }
    // Nonsense raises nothing
    immersivePanelPlacePitched(0.3f, NAN, 6.0f, anchor, pos, q);
    immersivePanelPlace(0.3f, 6.0f, anchor, pos0, q0);
    for (int k = 0; k < 3; k++) {
        CHECK_NEAR(pos[k], pos0[k], 1e-6);
    }
}

// The dim at a viewer's own depth (背景变暗): the default's is as before,
// none leaves the picture alone, and the ways up agree on the light
static void testDimDepth(void) {
    for (int i = 0; i <= 10; i++) {
        float l = (float)i / 10.0f;
        CHECK_NEAR(immersiveDimBrightnessAt(l, IMMERSIVE_DIM_DEPTH), immersiveDimBrightness(l), 1e-9);
        CHECK_NEAR(immersiveDimEncodedScaleAt(l, IMMERSIVE_DIM_DEPTH), immersiveDimEncodedScale(l), 1e-9);
        CHECK_NEAR(immersiveDimQuadScaleAt(l, IMMERSIVE_DIM_DEPTH, 1), immersiveDimQuadScale(l, 1), 1e-9);
        CHECK_NEAR(immersiveDimQuadScaleAt(l, IMMERSIVE_DIM_DEPTH, 0), immersiveDimQuadScale(l, 0), 1e-9);
        // None
        CHECK_NEAR(immersiveDimBrightnessAt(l, 0.0f), 1.0, 1e-9);
        CHECK_NEAR(immersiveDimEncodedScaleAt(l, 0.0f), 1.0, 1e-9);
        CHECK_NEAR(immersiveDimQuadScaleAt(l, 0.0f, 1), 0.0, 1e-9);
        CHECK_NEAR(immersiveDimQuadScaleAt(l, 0.0f, 0), 0.0, 1e-9);
        // Some: the quad's art scaled down to the same light as the own pass
        const float depths[] = { 0.1f, 0.3f, 0.45f };
        for (int j = 0; j < 3; j++) {
            float d = depths[j];
            double want = 1.0 - d * l;
            CHECK_NEAR(immersiveDimBrightnessAt(l, d), want, 1e-6);
            CHECK_NEAR(pow(immersiveDimEncodedScaleAt(l, d), 2.2), want, 1e-4);
            double through = 1.0 - IMMERSIVE_DIM_DEPTH * immersiveDimQuadScaleAt(l, d, 1);
            CHECK_NEAR(through, want, 1e-5);
        }
    }
    // Past the art's depth is held to it; under none is none
    CHECK_NEAR(immersiveDimBrightnessAt(1.0f, 0.9f), immersiveDimBrightness(1.0f), 1e-9);
    CHECK_NEAR(immersiveDimQuadScaleAt(1.0f, 0.9f, 1), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimBrightnessAt(1.0f, -0.2f), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimBrightnessAt(1.0f, NAN), 1.0, 1e-9);
    // No colour scale: all or nothing, nothing under half the art's depth
    CHECK_NEAR(immersiveDimQuadScaleAt(1.0f, 0.3f, 0), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScaleAt(1.0f, 0.2f, 0), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScaleAt(IMMERSIVE_DIM_CUT_MIN - 0.01f, 0.6f, 0), 0.0, 1e-9);
    // The viewer's percentage
    CHECK_NEAR(immersiveDimDepthFromPct(IMMERSIVE_DIM_DEFAULT_PCT), IMMERSIVE_DIM_DEPTH, 1e-6);
    CHECK_NEAR(immersiveDimDepthFromPct(0), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimDepthFromPct(30), 0.3, 1e-6);
    CHECK_NEAR(immersiveDimDepthFromPct(-1), IMMERSIVE_DIM_DEPTH, 1e-6);
    CHECK_NEAR(immersiveDimDepthFromPct(IMMERSIVE_DIM_MAX_PCT + 1), IMMERSIVE_DIM_DEPTH, 1e-6);
    CHECK(IMMERSIVE_DIM_MAX_PCT == IMMERSIVE_DIM_ALPHA_BYTE * 100 / 255);
}

// Looked at, the palette counts: in at 30 degrees, out past 40, so a glance
// along its edge does not flicker the ray and the dim
static void testUiPaletteLook(void) {
    ImmersiveUiState st;
    immersiveUiReset(&st);
    ImmersiveUiIn in = uiNothing();
    in.paletteShown = 1;
    in.paletteGazeDeg = 35.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    in.paletteGazeDeg = IMMERSIVE_PALETTE_LOOK_ENTER_DEG;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in.paletteGazeDeg = 35.0f;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in.paletteGazeDeg = IMMERSIVE_PALETTE_LOOK_EXIT_DEG;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in.paletteGazeDeg = IMMERSIVE_PALETTE_LOOK_EXIT_DEG + 0.5f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    in.paletteGazeDeg = 35.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    // In again, then the palette goes and comes back: the look starts over
    in.paletteGazeDeg = 10.0f;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in.paletteShown = 0;
    CHECK(immersiveUiStep(&st, &in) == 0);
    in.paletteShown = 1;
    in.paletteGazeDeg = 35.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    // The head not placed: no look
    in.paletteGazeDeg = 10.0f;
    CHECK(immersiveUiStep(&st, &in) == 1);
    in.paletteGazeDeg = -1.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    CHECK(st.lookingAtPalette == 0);
    // Reset lets go of it
    in.paletteGazeDeg = 10.0f;
    CHECK(immersiveUiStep(&st, &in) == 1);
    immersiveUiReset(&st);
    in.paletteGazeDeg = 35.0f;
    CHECK(immersiveUiStep(&st, &in) == 0);
    CHECK(IMMERSIVE_PALETTE_LOOK_ENTER_DEG < IMMERSIVE_PALETTE_LOOK_EXIT_DEG);
}

// With nothing up a fresh press brings the bar; with something up it is the
// thing's, and a press something else has spent brings nothing
static void testSummon(void) {
    CHECK(immersiveSummonPress(0, 1, 0) == 1);
    CHECK(immersiveSummonPress(1, 1, 0) == 0);
    CHECK(immersiveSummonPress(0, 0, 0) == 0);
    CHECK(immersiveSummonPress(0, 1, 1) == 0);
    CHECK(immersiveSummonPress(0, 0, 1) == 0);
    CHECK(immersiveSummonPress(1, 0, 0) == 0);
}

// What the dim heads for: all of it under the controls and the panels, half
// under a notice, none with nothing up
static void testDimTarget(void) {
    CHECK_NEAR(immersiveDimTarget(1, 0), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimTarget(1, 1), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimTarget(0, 1), IMMERSIVE_DIM_NOTICE, 1e-9);
    CHECK_NEAR(immersiveDimTarget(0, 0), 0.0, 1e-9);
    CHECK(IMMERSIVE_DIM_NOTICE > 0.0f && IMMERSIVE_DIM_NOTICE < IMMERSIVE_DIM_UI);
}

#define MS 1000000LL

// It comes down in 200 ms and goes back up in 400, never past its target,
// and the same whatever the frame rate
static void testDimStep(void) {
    // Coming in: full in 200 ms at 90 Hz
    float l = 0.0f;
    int frames = 0;
    while (l < 1.0f && frames < 1000) {
        l = immersiveDimStep(l, 1.0f, 11111111LL);
        frames++;
    }
    CHECK_NEAR(l, 1.0, 1e-6);
    CHECK(frames >= 18 && frames <= 19);
    // Half way in at 100 ms
    CHECK_NEAR(immersiveDimStep(0.0f, 1.0f, 100 * MS), 0.5, 1e-5);
    // Going out: twice as slow
    CHECK_NEAR(immersiveDimStep(1.0f, 0.0f, 200 * MS), 0.5, 1e-5);
    CHECK_NEAR(immersiveDimStep(1.0f, 0.0f, 400 * MS), 0.0, 1e-6);
    // Never past the target either way
    CHECK_NEAR(immersiveDimStep(0.4f, 0.5f, 200 * MS), 0.5, 1e-6);
    CHECK_NEAR(immersiveDimStep(0.6f, 0.5f, 400 * MS), 0.5, 1e-6);
    CHECK_NEAR(immersiveDimStep(0.5f, 0.5f, 400 * MS), 0.5, 1e-6);
    // 72 Hz and 120 Hz take the same time in
    float a = 0.0f, b = 0.0f;
    for (int i = 0; i < 6; i++) {
        a = immersiveDimStep(a, 1.0f, 1000000000LL / 72);
    }
    for (int i = 0; i < 10; i++) {
        b = immersiveDimStep(b, 1.0f, 1000000000LL / 120);
    }
    CHECK_NEAR(a, b, 1e-4);
    // No time, or time going back: where it was
    CHECK(immersiveDimStep(0.3f, 1.0f, 0) == 0.3f);
    CHECK(immersiveDimStep(0.3f, 0.0f, -5 * MS) == 0.3f);
    // Out of range in, clamped
    CHECK_NEAR(immersiveDimStep(-1.0f, 0.0f, MS), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimStep(NAN, 0.0f, MS), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimStep(3.0f, 2.0f, MS), 1.0, 1e-9);
    CHECK(IMMERSIVE_DIM_RISE_NS < IMMERSIVE_DIM_FALL_NS);
}

// How much of the picture's light comes through, on both ways up: 40% at
// full, linear in the level, and the own pass's multiplier the same light
// once the display decodes what it writes
static void testDimBrightness(void) {
    CHECK_NEAR(immersiveDimBrightness(0.0f), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimBrightness(1.0f), 0.4, 1e-3);
    CHECK_NEAR(immersiveDimBrightness(0.5f), 0.7, 1e-3);
    CHECK_NEAR(immersiveDimBrightness(-0.5f), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimBrightness(2.0f), immersiveDimBrightness(1.0f), 1e-9);
    CHECK_NEAR(IMMERSIVE_DIM_DEPTH, 153.0 / 255.0, 1e-6);
    // The own pass: encoded, decoded by the display's 2.2 to the same light
    for (int i = 0; i <= 10; i++) {
        float l = (float)i / 10.0f;
        double enc = immersiveDimEncodedScale(l);
        CHECK(enc >= immersiveDimBrightness(l) - 1e-6);
        CHECK(enc <= 1.0 + 1e-9);
        CHECK_NEAR(pow(enc, 2.2), immersiveDimBrightness(l), 1e-4);
    }
    CHECK_NEAR(immersiveDimEncodedScale(0.0f), 1.0, 1e-9);
    // The quad over the compositor's sphere: the dimmer art's alpha scaled by
    // the level leaves the same light through
    for (int i = 0; i <= 10; i++) {
        float l = (float)i / 10.0f;
        float s = immersiveDimQuadScale(l, 1);
        double through = 1.0 - (153.0 / 255.0) * s;
        CHECK_NEAR(through, immersiveDimBrightness(l), 1e-5);
    }
}

// Without a colour scale the quad cannot fade: on at three quarters of the
// way in, off below, so a notice's half dim leaves the picture alone and the
// controls' full dim still comes and goes, once each way
static void testDimQuadCut(void) {
    CHECK_NEAR(immersiveDimQuadScale(0.0f, 1), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(0.0f, 0), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(0.3f, 1), 0.3, 1e-6);
    CHECK_NEAR(immersiveDimQuadScale(1.0f, 1), 1.0, 1e-6);
    CHECK_NEAR(immersiveDimQuadScale(1.5f, 1), 1.0, 1e-6);
    CHECK_NEAR(immersiveDimQuadScale(-0.2f, 1), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(NAN, 1), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(IMMERSIVE_DIM_NOTICE, 0), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(IMMERSIVE_DIM_CUT_MIN - 0.01f, 0), 0.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(IMMERSIVE_DIM_CUT_MIN, 0), 1.0, 1e-9);
    CHECK_NEAR(immersiveDimQuadScale(1.0f, 0), 1.0, 1e-9);
    CHECK(IMMERSIVE_DIM_CUT_MIN > IMMERSIVE_DIM_NOTICE);
    // Stepped in and out, it switches once each way
    float l = 0.0f;
    int prev = 0, flips = 0;
    for (int i = 0; i < 60; i++) {
        l = immersiveDimStep(l, i < 30 ? 1.0f : 0.0f, 11111111LL);
        int on = immersiveDimQuadScale(l, 0) > 0.0f;
        if (on != prev) {
            flips++;
        }
        prev = on;
    }
    CHECK(flips == 2);
}

// The quad is hung off the head at the panel's distance and wide enough that
// its edges are out past the display's field of view whichever way the eyes
// look, so no edge of the dim is ever seen
static void testDimQuadSize(void) {
    double side = immersiveDimQuadSizeM();
    CHECK_NEAR(side, 2.0 * IMMERSIVE_DIM_QUAD_DIST_M * tan(IMMERSIVE_DIM_QUAD_HALF_DEG * DEG), 1e-3);
    double halfDeg = atan(0.5 * side / IMMERSIVE_DIM_QUAD_DIST_M) / DEG;
    // PICO 4's field is about 105 degrees across each eye: past half of it
    // with the eye turned 20 degrees to the side
    CHECK(halfDeg >= 52.5 + 20.0);
    CHECK(halfDeg < 90.0);
    // At the default panel's distance; the viewer moving the panel leaves
    // it there, since it goes under what is drawn over it by its place in
    // the frame
    CHECK_NEAR(IMMERSIVE_DIM_QUAD_DIST_M, IMMERSIVE_PANEL_DIST_M, 1e-9);
}

#define HOLD_MS 1000000LL

// A new file's picture is held back until its shape is known, but never for
// long once frames are coming
static void testPictureHold(void) {
    PictureHold h = { 0, 0 };
    // Not held: shown, frame or none
    CHECK(pictureHoldStep(&h, 0, 0, 0) == 0);
    CHECK(pictureHoldStep(&h, 0, 1, 10 * HOLD_MS) == 0);
    // Held with no frame yet, however long: hidden (the splash has its own
    // ceiling)
    int64_t t = 100 * HOLD_MS;
    CHECK(pictureHoldStep(&h, 1, 0, t) == 1);
    CHECK(pictureHoldStep(&h, 1, 0, t + 20000 * HOLD_MS) == 1);
    // The first frame starts the most it waits
    int64_t first = t + 20000 * HOLD_MS;
    CHECK(pictureHoldStep(&h, 1, 1, first) == 1);
    CHECK(pictureHoldStep(&h, 1, 1, first + 700 * HOLD_MS) == 1);
    CHECK(pictureHoldStep(&h, 1, 0, first + PICTURE_HOLD_MAX_NS - 1) == 1);
    CHECK(pictureHoldStep(&h, 1, 0, first + PICTURE_HOLD_MAX_NS) == 0);
    CHECK(pictureHoldStep(&h, 1, 1, first + PICTURE_HOLD_MAX_NS + 10 * HOLD_MS) == 0);
    // Let go, then held again for the next file: it waits afresh
    CHECK(pictureHoldStep(&h, 0, 1, first + 3000 * HOLD_MS) == 0);
    CHECK(pictureHoldStep(&h, 1, 0, first + 3010 * HOLD_MS) == 1);
    CHECK(pictureHoldStep(&h, 1, 1, first + 3020 * HOLD_MS) == 1);
    CHECK(pictureHoldStep(&h, 0, 0, first + 3030 * HOLD_MS) == 0);
}

// A display frame at 72 Hz, on the judge's clock
#define FRAME_NS 13888889LL
#define SEC_NS 1000000000LL

static int64_t clockNs = 5 * SEC_NS;

// One frame with the sphere and the panels in it, and if the judge asks for a
// probe, the frame after it with the sphere alone. Returns what the judge
// made of the last of them.
static int sphereFrame(ImmersiveFaultJudge* j, int endClass, int aloneClass) {
    CHECK(!immersiveFaultProbeWanted(j));
    clockNs += FRAME_NS;
    int out = immersiveFaultNote(j, IMMERSIVE_FRAME_FULL, endClass, clockNs);
    if (out == IMMERSIVE_JUDGED_PROBE) {
        CHECK(endClass == IMMERSIVE_END_LAYER_FAULT);
        CHECK(immersiveFaultProbeWanted(j));
        clockNs += FRAME_NS;
        out = immersiveFaultNote(j, IMMERSIVE_FRAME_SPHERE_ALONE, aloneClass, clockNs);
        CHECK(out == IMMERSIVE_JUDGED_BLAMED || out == IMMERSIVE_JUDGED_CLEARED
              || out == IMMERSIVE_JUDGED_GIVE_UP);
    }
    CHECK(!immersiveFaultProbeWanted(j));
    return out;
}

static void testFaultJudge(void) {
    ImmersiveFaultJudge j;
    immersiveFaultReset(&j);
    // Good frames never cost the sphere
    for (int i = 0; i < 200; i++) {
        CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == IMMERSIVE_JUDGED_NOTHING);
    }
    CHECK(immersiveFaultCount(&j) == 0);
    // A frame turned down with it in asks for the sphere alone next, which
    // turned down too makes it the sphere's
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_FULL, IMMERSIVE_END_LAYER_FAULT, clockNs)
          == IMMERSIVE_JUDGED_PROBE);
    CHECK(immersiveFaultProbeWanted(&j));
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_SPHERE_ALONE, IMMERSIVE_END_LAYER_FAULT,
                             clockNs + FRAME_NS) == IMMERSIVE_JUDGED_BLAMED);
    CHECK(!immersiveFaultProbeWanted(&j));
    CHECK(immersiveFaultCount(&j) == 1);

    // Another layer's now and then: the sphere alone gets through, so it is
    // not put down to the sphere however often it comes
    immersiveFaultReset(&j);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK)
          == IMMERSIVE_JUDGED_CLEARED);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OTHER)
          == IMMERSIVE_JUDGED_CLEARED);
    // Not a fault a layer can cause: no probe
    CHECK(sphereFrame(&j, IMMERSIVE_END_OTHER, 0) == IMMERSIVE_JUDGED_NOTHING);
    CHECK(immersiveFaultCount(&j) == 0);
    // Frames without the sphere are not judged, and ask for nothing
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_NO_SPHERE, IMMERSIVE_END_LAYER_FAULT, clockNs)
          == IMMERSIVE_JUDGED_NOTHING);
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_NO_SPHERE, IMMERSIVE_END_OK, clockNs)
          == IMMERSIVE_JUDGED_NOTHING);
    CHECK(!immersiveFaultProbeWanted(&j));
    CHECK(immersiveFaultCount(&j) == 0);
    // A probe asked for that could not be made (the sphere was not in the
    // next frame) lapses, judging nothing
    immersiveFaultReset(&j);
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_FULL, IMMERSIVE_END_LAYER_FAULT, clockNs)
          == IMMERSIVE_JUDGED_PROBE);
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_NO_SPHERE, IMMERSIVE_END_OK, clockNs)
          == IMMERSIVE_JUDGED_NOTHING);
    CHECK(!immersiveFaultProbeWanted(&j));
    CHECK(immersiveFaultCount(&j) == 0);

    // Three of its faults with good frames between, not in a row: given up
    // on the third
    immersiveFaultReset(&j);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
          == IMMERSIVE_JUDGED_BLAMED);
    for (int i = 0; i < 4; i++) {
        CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == IMMERSIVE_JUDGED_NOTHING);
    }
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
          == IMMERSIVE_JUDGED_BLAMED);
    CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == IMMERSIVE_JUDGED_NOTHING);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
          == IMMERSIVE_JUDGED_GIVE_UP);
    CHECK(immersiveFaultCount(&j) == IMMERSIVE_FAULT_LIMIT);

    // Turned down every frame, the sphere alone too: given up within a few
    // frames, two to each of its faults
    immersiveFaultReset(&j);
    int frames = 0;
    int judged = IMMERSIVE_JUDGED_NOTHING;
    while (judged != IMMERSIVE_JUDGED_GIVE_UP && frames < 50) {
        clockNs += FRAME_NS;
        frames++;
        int kind = immersiveFaultProbeWanted(&j) ? IMMERSIVE_FRAME_SPHERE_ALONE
                                                 : IMMERSIVE_FRAME_FULL;
        judged = immersiveFaultNote(&j, kind, IMMERSIVE_END_LAYER_FAULT, clockNs);
    }
    CHECK(judged == IMMERSIVE_JUDGED_GIVE_UP);
    CHECK(frames == 2 * IMMERSIVE_FAULT_LIMIT);

    // A rare one, further apart than the window, never adds up
    immersiveFaultReset(&j);
    for (int round = 0; round < 20; round++) {
        // A minute apart, so the probes' budget is never what stops it
        clockNs += IMMERSIVE_PROBE_PERIOD_NS;
        CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
              == IMMERSIVE_JUDGED_BLAMED);
        for (int i = 0; i < IMMERSIVE_FAULT_WINDOW; i++) {
            CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == IMMERSIVE_JUDGED_NOTHING);
        }
    }
    CHECK(immersiveFaultCount(&j) == 0);
    // Two in the window is still under the limit
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
          == IMMERSIVE_JUDGED_BLAMED);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT)
          == IMMERSIVE_JUDGED_BLAMED);
    CHECK(immersiveFaultCount(&j) == 2);
    immersiveFaultReset(&j);
    CHECK(immersiveFaultCount(&j) == 0 && !immersiveFaultProbeWanted(&j));
}

// How many probes a stretch of frames asked for, a fault every periodFrames
// frames, the sphere alone given aloneClass
static int probesOver(ImmersiveFaultJudge* j, int64_t spanNs, int periodFrames, int aloneClass,
                      int* letGo, int* gaveUp) {
    int probes = 0;
    int64_t end = clockNs + spanNs;
    int n = 0;
    while (clockNs < end) {
        n++;
        int endClass = n % periodFrames == 0 ? IMMERSIVE_END_LAYER_FAULT : IMMERSIVE_END_OK;
        clockNs += FRAME_NS;
        int out = immersiveFaultNote(j, IMMERSIVE_FRAME_FULL, endClass, clockNs);
        if (out == IMMERSIVE_JUDGED_LET_GO) {
            (*letGo)++;
        }
        if (out == IMMERSIVE_JUDGED_PROBE) {
            probes++;
            clockNs += FRAME_NS;
            out = immersiveFaultNote(j, IMMERSIVE_FRAME_SPHERE_ALONE, aloneClass, clockNs);
        }
        if (out == IMMERSIVE_JUDGED_GIVE_UP) {
            (*gaveUp)++;
        }
    }
    return probes;
}

static void testProbeBudget(void) {
    ImmersiveFaultJudge j;
    int letGo = 0;
    int gaveUp = 0;

    // Another layer's fault twice a second, under the limit for good: the
    // probes, each a frame without the panels, stop at the budget for the
    // minute and the rest are let go, said but untested
    immersiveFaultReset(&j);
    CHECK(probesOver(&j, IMMERSIVE_PROBE_PERIOD_NS - SEC_NS, 36, IMMERSIVE_END_OK, &letGo,
                     &gaveUp) == IMMERSIVE_PROBE_BUDGET);
    CHECK(letGo > 100);
    CHECK(gaveUp == 0);
    // A minute on from the first, the budget comes back, one probe at a time
    // as each of the minute's probes ages out
    letGo = 0;
    CHECK(probesOver(&j, IMMERSIVE_PROBE_PERIOD_NS, 36, IMMERSIVE_END_OK, &letGo, &gaveUp)
          == IMMERSIVE_PROBE_BUDGET);
    // Five minutes of it: never more than the budget a minute
    letGo = 0;
    int probes = probesOver(&j, 5 * IMMERSIVE_PROBE_PERIOD_NS, 36, IMMERSIVE_END_OK, &letGo,
                            &gaveUp);
    CHECK(probes <= 5 * IMMERSIVE_PROBE_BUDGET + 1);
    CHECK(probes >= 5 * IMMERSIVE_PROBE_BUDGET - 1);
    CHECK(gaveUp == 0);
    CHECK(immersiveFaultCount(&j) == 0);

    // The sphere's own fault once a second, too thin to reach the limit: it
    // is never given up and the probes stop at the budget all the same
    immersiveFaultReset(&j);
    letGo = 0;
    CHECK(probesOver(&j, IMMERSIVE_PROBE_PERIOD_NS - SEC_NS, 72, IMMERSIVE_END_LAYER_FAULT,
                     &letGo, &gaveUp) == IMMERSIVE_PROBE_BUDGET);
    CHECK(gaveUp == 0);
    CHECK(letGo > 50);

    // With the budget spent, a sphere turned down every frame is still found
    // out: the fault straight after another is probed, the frame being lost
    // anyway. From a good frame, so the first fault is not one straight after
    // another.
    clockNs += FRAME_NS;
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_FULL, IMMERSIVE_END_OK, clockNs)
          == IMMERSIVE_JUDGED_NOTHING);
    int frames = 0;
    int judged = IMMERSIVE_JUDGED_NOTHING;
    int sawLetGo = 0;
    while (judged != IMMERSIVE_JUDGED_GIVE_UP && frames < 50) {
        clockNs += FRAME_NS;
        frames++;
        int kind = immersiveFaultProbeWanted(&j) ? IMMERSIVE_FRAME_SPHERE_ALONE
                                                 : IMMERSIVE_FRAME_FULL;
        judged = immersiveFaultNote(&j, kind, IMMERSIVE_END_LAYER_FAULT, clockNs);
        if (judged == IMMERSIVE_JUDGED_LET_GO) {
            sawLetGo++;
        }
    }
    CHECK(judged == IMMERSIVE_JUDGED_GIVE_UP);
    CHECK(sawLetGo == 1);
    CHECK(frames == 2 * IMMERSIVE_FAULT_LIMIT + 1);

    // Another layer turning every frame down with the budget spent: a probe
    // every third frame at most, and the sphere never blamed
    immersiveFaultReset(&j);
    letGo = 0;
    CHECK(probesOver(&j, 10 * SEC_NS, 36, IMMERSIVE_END_OK, &letGo, &gaveUp)
          == IMMERSIVE_PROBE_BUDGET);
    clockNs += FRAME_NS;
    CHECK(immersiveFaultNote(&j, IMMERSIVE_FRAME_FULL, IMMERSIVE_END_OK, clockNs)
          == IMMERSIVE_JUDGED_NOTHING);
    int steadyProbes = 0;
    for (int i = 0; i < 300; i++) {
        clockNs += FRAME_NS;
        int kind = immersiveFaultProbeWanted(&j) ? IMMERSIVE_FRAME_SPHERE_ALONE
                                                 : IMMERSIVE_FRAME_FULL;
        int endClass = kind == IMMERSIVE_FRAME_SPHERE_ALONE ? IMMERSIVE_END_OK
                                                            : IMMERSIVE_END_LAYER_FAULT;
        int out = immersiveFaultNote(&j, kind, endClass, clockNs);
        CHECK(out != IMMERSIVE_JUDGED_GIVE_UP && out != IMMERSIVE_JUDGED_BLAMED);
        if (kind == IMMERSIVE_FRAME_SPHERE_ALONE) {
            steadyProbes++;
        }
    }
    CHECK(steadyProbes == 100);
    CHECK(immersiveFaultCount(&j) == 0);

    // A reset (a new path, or immersive turned on again) starts the budget
    // afresh
    immersiveFaultReset(&j);
    letGo = 0;
    CHECK(probesOver(&j, 10 * SEC_NS, 36, IMMERSIVE_END_OK, &letGo, &gaveUp)
          == IMMERSIVE_PROBE_BUDGET);
}

static void testRecentreClock(void) {
    ImmersiveRecentreClock c = { 0 };
    const int64_t shown = 1000 * SEC_NS;
    // Nothing pending, nothing lands
    CHECK(immersiveRecentreClockStep(&c, shown) == 0);

    // A changeTime ahead: from the first frame displayed at or after it
    CHECK(immersiveRecentreClockStart(&c, shown + 20000000, shown) == IMMERSIVE_RECENTRE_BY_TIME);
    CHECK(c.pending);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + 2 * FRAME_NS) == 1);
    CHECK(!c.pending);
    CHECK(immersiveRecentreClockStep(&c, shown + 3 * FRAME_NS) == 0);
    // One right on the frame last shown is not behind it: the next frame
    CHECK(immersiveRecentreClockStart(&c, shown, shown) == IMMERSIVE_RECENTRE_BY_TIME);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 1);

    // 0, the runtime not saying: not the frame in hand but the one after it
    CHECK(immersiveRecentreClockStart(&c, 0, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(c.pending);
    CHECK(immersiveRecentreClockStep(&c, shown + 2 * FRAME_NS) == 1);
    CHECK(!c.pending);
    // Already past the frame last shown: the same
    CHECK(immersiveRecentreClockStart(&c, shown - 5000000, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + 2 * FRAME_NS) == 1);
    // Negative is no time either
    CHECK(immersiveRecentreClockStart(&c, -1, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    // A frame asked about twice counts once, and one not new not at all
    CHECK(immersiveRecentreClockStart(&c, 0, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + 2 * FRAME_NS) == 1);
    // A frame skipped still counts as one: the second frame drawn after the
    // event, whenever it is shown
    CHECK(immersiveRecentreClockStart(&c, 0, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown + 3 * FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + 4 * FRAME_NS) == 1);
    // Before the first frame was ever shown
    CHECK(immersiveRecentreClockStart(&c, 0, 0) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 1);
    // A second event before the first landed starts it over
    CHECK(immersiveRecentreClockStart(&c, 0, shown) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown + FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStart(&c, 0, shown + FRAME_NS) == IMMERSIVE_RECENTRE_BY_FRAME);
    CHECK(immersiveRecentreClockStep(&c, shown + 2 * FRAME_NS) == 0);
    CHECK(immersiveRecentreClockStep(&c, shown + 3 * FRAME_NS) == 1);
}

int main(void) {
    testEyeRects();
    testUv360();
    testUv180();
    testFrameCoords();
    testHeading();
    testSphereFrame();
    testLayerAngles();
    testChainEyeTexels();
    testChainSize();
    testWrapAndRecentre();
    testPanel();
    testPanelDistClamp();
    testPanelVergence();
    testHeadUiWidth();
    testUiShown();
    testUiPaletteLook();
    testUiPaletteHeld();
    testBarShown();
    testComfortIdentity();
    testComfortSigns();
    testComfortClamp();
    testQuatRotateInv();
    testPanelPitched();
    testDimDepth();
    testSummon();
    testDimTarget();
    testDimStep();
    testDimBrightness();
    testDimQuadCut();
    testDimQuadSize();
    testPictureHold();
    testFaultJudge();
    testProbeBudget();
    testRecentreClock();
    return checksDone("immersive");
}
