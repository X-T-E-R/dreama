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
// where the head faces as it turns on, as each new file starts, and again
// after the system's recentre. What goes against the screen (the subtitles,
// the bar, the panels) goes against a panel of its own at a fixed distance and
// size instead, whatever 巨幕 or a room had the screen at. A new file's
// picture is held back until its shape is known, so a round one never shows
// flat first. The flat screen's furniture (the room, the glow, the passthrough, the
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
    // The system's recentre: the heading the picture's middle goes to in the
    // new space and where the head is in it, worked out at the event and put
    // in from the frame the change lands
    ImmersiveRecentreClock recentreClock;
    float recentreYaw;
    float recentreAnchor[3];
    // For the log, to check on the headset which frame the space really
    // changed under: the head's heading in the old space at the event, how
    // many frames while it was landing have been said, and the frames after
    // it landed still to be said
    float recentreHeadYaw;
    int recentreHeadValid;
    int recentreFramesSaid;
    int recentreSayAfter;
    // Where the head was as the picture was centred, which the panel the
    // subtitles and the bar go against hangs off
    float anchor[3];
    // A new file has begun: centred again where the head faces once it shows
    uint32_t newVideoSeen;
    int recentreOnShow;

    // From Java on any thread: hold the picture back until its shape is known,
    // and take our own pass whatever the runtime offers (the palette's way out
    // for a runtime that takes the sphere and shows nothing)
    _Atomic int holdWanted;
    _Atomic int ownPassWanted;
    // From Java on any thread, what the viewer set for their own eyes on the
    // palette's 舒适 tab (immersiveSetComfort): the distance for the panel
    // and what hangs off the head in millimetres, 0 for the default
    // (immersiveUiDistM); the sphere's turns (ImmersiveComfort) in
    // millidegrees; and the dim's depth as a percentage plus one, 0 for the
    // default (immersiveDimDepth)
    _Atomic int uiDistMm;
    _Atomic int parallaxMdeg;
    _Atomic int verticalMdeg;
    _Atomic int pitchMdeg;
    _Atomic int rollMdeg;
    _Atomic int dimPctPlus1;
    PictureHold hold;
    int hidden;
    int holdSeen;
    int ownPass;

    // Whose fault the frames the compositor turned down were, and whether that
    // has ruled the layer out for the session
    ImmersiveFaultJudge faults;
    int faultsSaid;
    int layerRuledOut;
    // The layers went into the frame just ended, and whether they went up
    // alone, the probe of a frame turned down with them in
    int layersSubmitted;
    int sphereAlone;
    // What xrEndFrame turned the probed frame down with, for the log
    int probeCause;
    // Faults let go untested since last said, and when that was (0: never)
    int letGoCount;
    int64_t letGoSaidNs;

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
    GLint meshHdrTransfer;
    GLint meshDim;

    // Whether something is up to point at (immersiveUiStep), which the ray
    // is drawn for and a press with nothing up brings, worked out in the
    // input pass; and the dim over the picture it and the notices bring,
    // stepped as the frame is put together, which our own pass draws with
    // and the dim quad over the compositor's sphere is faded by
    ImmersiveUiState ui;
    int uiShown;
    int uiShownSaid;
    float dimLevel;
    int64_t dimLastNs;
    int dimSaid;

    // Said once a session
    int saidPath;
    int saidRuledOut;
} XrImmersive;

// Java's request, from any thread. A projection that is not one of the
// immersive ones turns it off.
void immersiveRequest(struct XrCtx* ctx, int projection, int layout);

// Java's hold on a new file's picture, and its ask for our own pass, from any
// thread
void immersiveSetHold(struct XrCtx* ctx, int on);
void immersiveSetOwnPass(struct XrCtx* ctx, int on);

// Once a frame on the render thread, before anything reads immersiveActive:
// takes a change from Java, picks the way up, and takes the heading. newFrame
// is whether a decoded frame was taken this frame.
void immersiveFrameStep(struct XrCtx* ctx, int newFrame, int64_t nowNs);

// Whether the picture is held back this frame, round the viewer or flat
int immersivePictureHidden(const struct XrCtx* ctx);

// What the viewer set round the viewer for their own eyes (the palette's
// 舒适 tab), from Java on any thread and taken from the next frame: the
// panel's distance (0 for the default, else held within
// IMMERSIVE_PANEL_DIST_MIN_M to _MAX_M), the sphere's turns (each held to
// its IMMERSIVE_COMFORT_*_MAX_DEG), and the dim's depth in percent (0 to
// IMMERSIVE_DIM_MAX_PCT, anything else the default)
void immersiveSetComfort(struct XrCtx* ctx, float uiDistM, const ImmersiveComfort* c,
                         int dimPct);

// The turns as set, held to their ranges
ImmersiveComfort immersiveComfortNow(const struct XrCtx* ctx);

// The dim's depth as set: IMMERSIVE_DIM_DEPTH unless the viewer chose less
float immersiveDimDepth(const struct XrCtx* ctx);

// Where the panel hangs and what hangs off the head goes out to round the
// viewer: IMMERSIVE_PANEL_DIST_M unless the viewer moved it; and the
// panel's width there, the same 50 degrees
float immersiveUiDistM(const struct XrCtx* ctx);
float immersiveUiPanelWidthM(const struct XrCtx* ctx);

// The panel the subtitles, the bar and the pointer go against with the
// picture round the viewer: in the local space, or in the view space with the
// screen locked to the head
XrPosef immersivePanelPose(const struct XrCtx* ctx, int headLocked);

// Whether the picture is round the viewer this frame
int immersiveActive(const struct XrCtx* ctx);

// Whether the local bar is up to draw and to point at: Java's word, but
// round the viewer not at all, its controls being on the palette's dock
// there, unless the dock could not be made (immersiveBarShown)
int immersiveTransportShown(const struct XrCtx* ctx);

// Whether the transport dock strip over the palette's top edge is drawn,
// hit-tested and covered by a pointer depth proxy this frame: local playback
// (both flat and immersive), with the palette drawn and the dock's first sheet up
int paletteDockShown(const struct XrCtx* ctx);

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

// The frame being put together is the probe of one turned down with the
// sphere in: only the sphere's own layers are to go up in it
int immersiveSphereAloneWanted(const struct XrCtx* ctx);

// What xrEndFrame said about a frame, so a layer the compositor will not take
// gives way to our own pass
void immersiveFrameEnded(struct XrCtx* ctx, XrResult result);

// The system's recentre of the local space. With the new space's pose in the
// old (spaceInOld) the picture's new heading is worked out now and put in from
// changeTime, or the frame after the one in hand when changeTime is 0 or
// already past (immersiveRecentreClockStart), so it moves once, with the
// space; without it the picture goes
// straight ahead in the new space and the heading is read afresh once the
// change has surely landed (notBefore).
void immersiveRecentre(struct XrCtx* ctx, XrTime changeTime, XrTime notBefore, int poseValid,
                       XrPosef spaceInOld);

// At the session's end, with the GL context current
void immersiveDestroy(struct XrCtx* ctx);

#endif
