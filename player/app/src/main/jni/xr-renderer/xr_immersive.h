// Immersive playback: a VR180 or VR360 equirect video put up round the viewer
// rather than on the screen. Two ways up, picked when it turns on:
//
//  - the compositor's own sphere (XR_KHR_composition_layer_equirect2), one
//    layer per eye, each reading its half straight out of the flat picture's
//    own image. With the 3D off the flat pass draws the decoded frame into
//    that image as it is, graded, once per decoded frame, so the sphere costs
//    no memory and no drawing beyond what a flat 2D picture does, and the
//    compositor samples it at the display's own rate and resolution.
//  - where the runtime has no such layer, or turns the frame down with it in,
//    a pass of our own: each eye's view drawn every display frame straight
//    from the decoded frame, a direction per pixel to the picture, into a
//    projection layer.
//
// Both are an infinite sphere: only which way the head looks matters, never
// where it is, so the picture neither swims nor gets closer. Its middle is put
// where the head faces as it turns on, and again after the system's recentre.
// The flat screen's furniture (the room, the glow, the passthrough, the
// danmaku, the depth model) stands down while it is up and comes back as it
// was after.
//
// Fisheye VR180 (two circles side by side) is not taken: it wants a lens
// model per camera, which is its own piece of work.
//
// Included from xr_renderer.h, after the OpenXR and GL headers.

#ifndef XR_IMMERSIVE_H
#define XR_IMMERSIVE_H

#include "xr_immersive_math.h"

// Declared ahead, since this is included before the context is defined
struct XrCtx;

typedef struct {
    // From Java on any thread: a sequence number over the projection and the
    // layout, so the render thread takes each change once
    _Atomic uint32_t pending;
    uint32_t appliedSeq;

    // What is asked for, and whether it is up
    int projection;
    int layout;
    int active;
    // IMMERSIVE_PATH_LAYER or _MESH while active
    int path;
    // Nothing could be made to show it: the frame goes on the flat screen
    int broken;

    // The heading the picture's middle is put at, in the local space
    float yaw;
    int yawValid;
    // A recentre waiting to land before the heading is taken again
    int relatchPending;
    XrTime relatchAt;

    // How many frames running the compositor turned down with the layers in,
    // and whether that has ruled the layer out for the session
    int layerFailures;
    int layerRuledOut;
    // The layers went into the frame just ended
    int layersSubmitted;

    // Our own pass
    XrSwapchain meshChain;
    XrSwapchainImageOpenGLESKHR* meshImages;
    uint32_t meshImageCount;
    int meshEyeW;
    int meshEyeH;
    int meshHasFrame;
    // A decoded frame has been latched since the session began, so the pass
    // has a picture to draw rather than an empty texture
    int meshSawVideo;
    int meshFailed;
    XrView meshViews[2];
    GLuint fbo;
    GLuint meshProgram;
    GLint meshTexMatrix;
    GLint meshTan;
    GLint meshRot;
    GLint meshEyeRect;
    GLint meshClampRect;
    GLint meshEyeTexels;
    GLint meshHalfSpan;
    GLint meshWrap;
    GLint meshGradeOn;
    GLint meshGrade;

    // Said once a session
    int saidPath;
    int saidRuledOut;
} XrImmersive;

// Java's request, from any thread. A projection that is not one of the
// immersive ones turns it off.
void immersiveRequest(struct XrCtx* ctx, int projection, int layout);

// Once a frame on the render thread, before anything reads immersiveActive:
// takes a change from Java, picks the way up, and takes the heading
void immersiveFrameStep(struct XrCtx* ctx);

// Whether the picture is round the viewer this frame
int immersiveActive(const struct XrCtx* ctx);

// Whether the compositor's sphere shows the flat picture's image this frame,
// which the flat pass then keeps drawing as usual, in 2D
int immersiveUsesFlatImage(const struct XrCtx* ctx);

// The screen's height over its width: the picture's own, or with the picture
// round the viewer, a 16:9 panel nobody sees that the subtitles, the bar and
// the pointer are placed against
float screenHOverW(const struct XrCtx* ctx);

// Our own pass, every display frame it is the way up. Returns 1 when it drew.
int immersiveRender(struct XrCtx* ctx, const float* texMatrix, int eyeSwap);

// The compositor's sphere for the frame, into storage the frame holds.
// Returns how many layers went in (0 to 2).
int immersiveEquirectLayers(struct XrCtx* ctx, int eyeSwap, XrCompositionLayerEquirect2KHR out[2]);

// Our own pass's layer, 1 when it has an image to show
int immersiveProjectionLayer(struct XrCtx* ctx, XrCompositionLayerProjection* out,
                             XrCompositionLayerProjectionView views[2]);

// What xrEndFrame said about a frame, so a layer the compositor will not take
// gives way to our own pass
void immersiveFrameEnded(struct XrCtx* ctx, XrResult result);

// The system's recentre: the heading is taken again once it lands
void immersiveRecentre(struct XrCtx* ctx, XrTime changeTime, XrTime notBefore);

// At the session's end, with the GL context current
void immersiveDestroy(struct XrCtx* ctx);

#endif
