// The sums behind immersive (VR180 / VR360 equirect) playback, kept apart from
// GL and OpenXR so the host tests can check them. The sphere's own frame is the
// one the picture is authored in: -Z is the middle of the picture, +X its right
// and +Y up, the same axes OpenXR gives a pose. The frame's texture coordinates
// are the upright ones every pass here uses: s across to the right, t up, both
// 0..1 over the whole decoded frame (the driver's matrix is applied after).

#ifndef XR_IMMERSIVE_MATH_H
#define XR_IMMERSIVE_MATH_H

#include "xr_shared.h"

#include <stdint.h>

// A rectangle of the frame in upright texture coordinates
typedef struct {
    float s0;
    float t0;
    float sw;
    float th;
} ImmersiveRect;

// Whether a projection code is one of the immersive ones
int immersiveProjectionValid(int projection);

// The part of the decoded frame one eye sees. Side by side has the left eye in
// the left half; over/under has it in the top half (t from 0.5 up), which is
// how every VR180 and VR360 file packs them. eyeSwap hands each eye the other
// half, as the flat picture's swap does. Mono is the whole frame for both.
ImmersiveRect immersiveEyeRect(int layout, int eye, int eyeSwap);

// How far across the sphere the picture reaches either side of its middle:
// a quarter turn for a 180, half a turn for a 360
float immersiveHalfSpan(int projection);

// A direction in the sphere's frame (any length but zero) to the picture's
// own 0..1 coordinates: u across the projection's span from its left edge, v
// from the bottom pole up. Returns 0, with u and v still set, for a direction
// the picture does not cover (behind a 180).
int immersiveDirToUv(int projection, float dx, float dy, float dz, float* u, float* v);

// The same direction straight to the frame, through one eye's rectangle
int immersiveDirToFrame(int projection, ImmersiveRect rect, float dx, float dy, float dz,
                        float* s, float* t);

// The heading of a head orientation (x, y, z, w): the yaw about +Y that turns
// -Z to where the head faces, flattened to the floor. Straight up or down the
// face's direction says nothing about heading, so the top of the head, which
// then points the way the face would, is read instead.
float immersiveHeadingFromOrientation(float qx, float qy, float qz, float qw);

// A rotation of yaw about +Y as a quaternion (x, y, z, w)
void immersiveYawQuat(float yaw, float out[4]);

// A direction in the world turned into the frame of a sphere whose middle has
// been put at the given yaw
void immersiveWorldToSphere(float yaw, const float in[3], float out[3]);

// The angles an XrCompositionLayerEquirect2KHR takes for a projection
void immersiveLayerAngles(int projection, float* centralHorizontal, float* upperVertical,
                          float* lowerVertical);

// The texels of the video's own image one eye's layer shows. The flat
// picture's plain draw puts the whole frame at the image's origin at its own
// size, upright (rows from the bottom, as GL has them and as the layer's
// rectangle is read), so each eye is its part of the frame there. With two
// eyes inset texels come off both ends across the way they are split, so the
// compositor's filter never reads the other eye and both lose the same.
void immersiveChainEyeTexels(int layout, int eye, int eyeSwap, int frameW, int frameH,
                             int inset, int* x, int* y, int* w, int* h);

// The most either side of the compositor's sphere's chain is made, whatever
// the runtime and GL would take: an 8K frame in full, and nothing bigger
#define IMMERSIVE_CHAIN_MAX 8192

// The size of the chain the compositor's sphere reads a decoded frame of
// srcW x srcH from: the frame's own, or where it is wider or taller than
// maxW / maxH (0 for no limit of their own) or IMMERSIVE_CHAIN_MAX, scaled
// down to fit with its shape kept, to even texels. 0 x 0 for a frame of no
// size, which leaves the chain as it is.
void immersiveChainSize(int srcW, int srcH, int maxW, int maxH, int* w, int* h);

// An angle brought round into -pi..pi
float immersiveWrapAngle(float a);

// The system's recentre turns the local space. What the head faced at
// headYaw in the old space is at the returned heading in the new one, whose
// own forward was at spaceYaw in the old: the picture's middle goes there, so
// it is where the head faces, as the recentre meant, from the frame the new
// space takes over.
float immersiveRecentredYaw(float headYaw, float spaceYaw);

// The panel nobody sees that the subtitles, the bar and the pointer go
// against with the picture round the viewer: always this far, and this wide
// as an angle from there, whatever the screen is set to (巨幕, a room)
#define IMMERSIVE_PANEL_DIST_M 2.5f
#define IMMERSIVE_PANEL_FOV_DEG 50.0f

// Its width in metres
float immersivePanelWidthM(void);

// Where it hangs: level, that far from the anchor (where the head was as the
// picture was centred) toward heading yaw, its face turned back to the anchor.
// pos is x, y, z and quat x, y, z, w.
void immersivePanelPlace(float yaw, const float anchor[3], float pos[3], float quat[4]);

// A new file's picture is held back until Java knows its shape (whether it
// goes round the viewer, which only its tracks may say), so a round picture
// never shows flat for a moment first. A hold that is never let go stops
// hiding it this long after its first frame came.
#define PICTURE_HOLD_MAX_NS 1500000000LL

typedef struct {
    int sawFrame;
    int64_t firstFrameNs;
} PictureHold;

// One frame of it: whether the picture stays hidden. held is Java's ask,
// newFrame whether a decoded frame was taken this frame.
int pictureHoldStep(PictureHold* h, int held, int newFrame, int64_t nowNs);

// Whether the compositor's sphere is to blame for the frames xrEndFrame turns
// down. A frame turned down with the sphere in is not counted at once: the
// next frame goes without it, and only if that one is taken is the fault the
// sphere's; one its absence did not cure is someone else's. The sphere is
// given up once IMMERSIVE_FAULT_LIMIT of the last IMMERSIVE_FAULT_WINDOW
// judged frames were its fault, so a rare fault does not cost it and a steady
// one does within half a second, however the faults fall between good frames.
#define IMMERSIVE_FAULT_WINDOW 30
#define IMMERSIVE_FAULT_LIMIT 3

// What xrEndFrame said, as the judge reads it
#define IMMERSIVE_END_OK 0
#define IMMERSIVE_END_LAYER_FAULT 1
#define IMMERSIVE_END_OTHER 2

typedef struct {
    // A bit a judged frame, newest lowest: 1 for the sphere's fault
    uint32_t window;
    // The next frame goes without the sphere
    int probe;
} ImmersiveFaultJudge;

void immersiveFaultReset(ImmersiveFaultJudge* j);

int immersiveFaultProbeWanted(const ImmersiveFaultJudge* j);

// A frame ended, with the sphere's layers in it or not. Returns 1 once the
// sphere is to be given up.
int immersiveFaultNote(ImmersiveFaultJudge* j, int sphereIn, int endClass);

// How many of the window's judged frames were the sphere's fault
int immersiveFaultCount(const ImmersiveFaultJudge* j);

#endif
