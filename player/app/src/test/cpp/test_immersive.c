// Immersive (VR180 / VR360 equirect) playback: which part of the frame each
// eye sees, where a direction lands in the picture, the heading the sphere is
// centred on, and the part of the picture's image each eye's layer shows.

#include "check.h"
#include "xr_immersive_math.h"

#include <math.h>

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
// 2.5 m off and 50 degrees wide from there, facing back
static void testPanel(void) {
    double width = immersivePanelWidthM();
    CHECK_NEAR(width, 2.0 * 2.5 * tan(25.0 * DEG), 1e-5);
    CHECK_NEAR(2.0 * atan(0.5 * width / IMMERSIVE_PANEL_DIST_M) / DEG, 50.0, 1e-3);
    float origin[3] = { 0, 0, 0 };
    float pos[3];
    float q[4];
    immersivePanelPlace(0.0f, origin, pos, q);
    CHECK_NEAR(pos[0], 0.0, 1e-6);
    CHECK_NEAR(pos[1], 0.0, 1e-6);
    CHECK_NEAR(pos[2], -2.5, 1e-6);
    // Turned a quarter left (about +Y), it is off to the left
    immersivePanelPlace((float)(90 * DEG), origin, pos, q);
    CHECK_NEAR(pos[0], -2.5, 1e-5);
    CHECK_NEAR(pos[2], 0.0, 1e-5);
    const double yaws[] = { 0, 35, -80, 150, -179 };
    float anchor[3] = { 0.3f, -0.2f, 0.5f };
    for (unsigned i = 0; i < sizeof(yaws) / sizeof(yaws[0]); i++) {
        immersivePanelPlace((float)(yaws[i] * DEG), anchor, pos, q);
        double d[3] = { anchor[0] - pos[0], anchor[1] - pos[1], anchor[2] - pos[2] };
        // Level with the anchor, the fixed distance off, toward the heading
        CHECK_NEAR(d[1], 0.0, 1e-6);
        CHECK_NEAR(sqrt(d[0] * d[0] + d[2] * d[2]), 2.5, 1e-5);
        CHECK_NEAR(angleDiff(atan2(d[0], d[2]), yaws[i] * DEG), 0.0, 1e-5);
        // Its face (+Z) toward the anchor
        Quat qq = { q[0], q[1], q[2], q[3] };
        double face[3] = { 0, 0, 1 };
        double out[3];
        qRotate(qq, face, out);
        CHECK_NEAR(out[0] * d[0] / 2.5 + out[1] * d[1] / 2.5 + out[2] * d[2] / 2.5, 1.0, 1e-5);
    }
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

// One frame through the judge: a sphere frame, and if it was turned down for
// a layer fault, the probe frame after it, without the sphere
static int sphereFrame(ImmersiveFaultJudge* j, int endClass, int probeClass) {
    CHECK(!immersiveFaultProbeWanted(j));
    int out = immersiveFaultNote(j, 1, endClass);
    if (endClass == IMMERSIVE_END_LAYER_FAULT) {
        CHECK(out == 0);
        CHECK(immersiveFaultProbeWanted(j));
        out = immersiveFaultNote(j, 0, probeClass);
        CHECK(!immersiveFaultProbeWanted(j));
    }
    return out;
}

static void testFaultJudge(void) {
    ImmersiveFaultJudge j;
    immersiveFaultReset(&j);
    // Good frames never cost the sphere
    for (int i = 0; i < 200; i++) {
        CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == 0);
    }
    CHECK(immersiveFaultCount(&j) == 0);
    // A frame turned down with it in, cured by its absence: the sphere's
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
    CHECK(immersiveFaultCount(&j) == 1);
    // Not cured by its absence, or not a fault a layer can cause: not its
    immersiveFaultReset(&j);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_LAYER_FAULT) == 0);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OTHER) == 0);
    CHECK(sphereFrame(&j, IMMERSIVE_END_OTHER, 0) == 0);
    CHECK(immersiveFaultCount(&j) == 0);
    // Frames without the sphere and no probe asked for are not judged
    CHECK(immersiveFaultNote(&j, 0, IMMERSIVE_END_LAYER_FAULT) == 0);
    CHECK(immersiveFaultNote(&j, 0, IMMERSIVE_END_OK) == 0);
    CHECK(immersiveFaultCount(&j) == 0);

    // Three of its faults with good frames between, not in a row: given up
    // on the third
    immersiveFaultReset(&j);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
    for (int i = 0; i < 4; i++) {
        CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == 0);
    }
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
    CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == 0);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 1);
    CHECK(immersiveFaultCount(&j) == IMMERSIVE_FAULT_LIMIT);

    // Every other frame its fault: given up just the same
    immersiveFaultReset(&j);
    int gaveUp = 0;
    for (int i = 0; i < 10 && !gaveUp; i++) {
        gaveUp = sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK);
        if (!gaveUp) {
            gaveUp = sphereFrame(&j, IMMERSIVE_END_OK, 0);
        }
    }
    CHECK(gaveUp);

    // A rare one, further apart than the window, never adds up
    immersiveFaultReset(&j);
    for (int round = 0; round < 20; round++) {
        CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
        for (int i = 0; i < IMMERSIVE_FAULT_WINDOW; i++) {
            CHECK(sphereFrame(&j, IMMERSIVE_END_OK, 0) == 0);
        }
    }
    CHECK(immersiveFaultCount(&j) == 0);
    // Two in the window is still under the limit
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
    CHECK(sphereFrame(&j, IMMERSIVE_END_LAYER_FAULT, IMMERSIVE_END_OK) == 0);
    CHECK(immersiveFaultCount(&j) == 2);
    immersiveFaultReset(&j);
    CHECK(immersiveFaultCount(&j) == 0 && !immersiveFaultProbeWanted(&j));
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
    testPictureHold();
    testFaultJudge();
    return checksDone("immersive");
}
