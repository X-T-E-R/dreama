// The sums behind immersive (VR180 / VR360 equirect) playback, kept apart from
// GL and OpenXR so the host tests can check them. The sphere's own frame is the
// one the picture is authored in: -Z is the middle of the picture, +X its right
// and +Y up, the same axes OpenXR gives a pose. The frame's texture coordinates
// are the upright ones every pass here uses: s across to the right, t up, both
// 0..1 over the whole decoded frame (the driver's matrix is applied after).

#ifndef XR_IMMERSIVE_MATH_H
#define XR_IMMERSIVE_MATH_H

#include "xr_shared.h"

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

#endif
