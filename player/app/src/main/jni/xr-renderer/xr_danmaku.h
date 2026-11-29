// GPU-accelerated instanced danmaku compositor with 2048x2048 premultiplied RGBA8
// glyph/emoji/stroke atlas, 3072x1152 eye swapchains placed physically at d_mid,
// off-picture soft backing & adjusting outline (0 extra layers), optional screen-plane
// drop shadow (1 lazy layer, default OFF), slot-generation gating, anchor-based
// monotonic 72/90 Hz clock, bounded incremental glTexSubImage2D uploads, and staggered
// 4-stage lazy GL init.
// Strictly gated on ctx->localMedia AND active enabled danmaku so PC streaming and
// videos without active danmaku allocate zero GPU resources.

#ifndef XR_DANMAKU_H
#define XR_DANMAKU_H

#include <stdint.h>
#include <stdatomic.h>
#include <pthread.h>
#include <GLES3/gl3.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>
#include "xr_shared.h"
#include "xr_overlay.h"

// Bounded ring buffer for partial atlas uploads from the danmaku worker thread
#define DANMAKU_UPLOAD_QUEUE_CAP 32
// Max bytes for a single rasterized RGBA8 danmaku patch (1024 x 108 x 4 B = 442,368 B)
#define DANMAKU_PATCH_MAX_BYTES  458752

typedef struct {
    int used;
    int x, y, w, h;
    int byteCount;
    int slotIndex;
    uint32_t slotGen;
    unsigned char* data; // lazily allocated up to DANMAKU_PATCH_MAX_BYTES, reused forever
} DanmakuAtlasPatch;

typedef struct {
    pthread_mutex_t lock;
    int lockReady;

    // Pending atlas operations enqueued from worker, drained on render thread
    int clearAtlasPending;
    DanmakuAtlasPatch uploadQueue[DANMAKU_UPLOAD_QUEUE_CAP];
    int uploadHead;
    int uploadTail;
    int uploadCount;

    // Pending snapshot published by worker, swapped on render thread in O(N) memcpy (< 5 us)
    int snapshotDirty;
    int pendingEnabled;
    int pendingPaused;
    int64_t pendingAnchorTimelineMs;
    int64_t pendingAnchorMonoNs;
    int pendingClockReset;
    float pendingAreaBotFrac;
    float pendingGlobalOpacity;
    int pendingCurveMode;
    float pendingCustomCurvePct;
    int pendingFloatAuto;
    float pendingFloatPct;
    float pendingSpreadPct;
    int pendingPosition;
    int pendingArea;
    float pendingOverhangDeg;
    float pendingGapDeg;
    int pendingRows;
    float pendingFontDeg;
    int pendingBackingMode;
    int pendingShadowOn;
    int pendingDebugLiftInsideCap;
    int pendingOutlineRequested;
    int pendingAnimateDepth;
    int pendingSurroundManual;
    float pendingSurroundAzOffsetDeg;
    float pendingSurroundElevDeg;
    float pendingSurroundRadiusM;
    int pendingSnapHasLayoutMeta;
    int pendingSnapEffectivePos;
    float pendingSnapZoneWidthDeg;
    float pendingSnapZoneHeightDeg;
    float pendingSnapTexMarginDeg;
    int pendingCount;
    DanmakuNativeItem pendingItems[DANMAKU_MAX_ITEMS];

    // Authoritative resolved zone layout published from render thread -> Kotlin (under dm->lock)
    int publishedLayoutValid;
    int publishedLayoutLiveDrag;
    int publishedLayoutReqPos;
    int publishedLayoutReqArea;
    int publishedLayoutReqRows;
    float publishedLayoutReqFontDeg;
    float publishedLayoutReqOverhangDeg;
    float publishedLayoutReqGapDeg;
    int publishedLayoutReqSurroundManual;
    // The latched near-screen state (overlaySurroundNearStep) the layout was resolved with, so
    // Kotlin takes the automatic band's fallback from here instead of reading its own distance
    int publishedScreenNear;
    OverlayDanmakuZoneLayout publishedLayout;

    // Render-thread-only active playback state & shared pure-C frame pipeline
    DanmakuFramePipeline pipe;
    float areaBotFrac;
    float globalOpacity;
    int curveMode;
    float customCurvePct;
    int floatAuto;
    float floatPct;
    float spreadPct;
    int position;
    int area;
    float overhangDeg;
    float gapDeg;
    int rows;
    float fontDeg;
    int backingMode;
    int shadowOn;
    int debugLiftInsideCap;
    int outlineRequested;
    int surroundManual;
    float surroundAzOffsetDeg;
    float surroundElevDeg;
    float surroundRadiusM;
    int snapSurroundInit;
    int snapSurroundManual;
    float snapSurroundAzOffsetDeg;
    float snapSurroundElevDeg;
    float snapSurroundRadiusM;
    float backingAlphaCurrent;
    DanmakuPosFadeState posFade;
    DanmakuStripSideState stripSide;
    // Near-screen latch for the automatic band (overlaySurroundNearStep), from where the screen
    // was put (ctx->screenSetDistM), never from the head's distance
    int screenNear;
    int screenNearSeeded;
    OverlayDanmakuZoneLayout heldFadeLayout;
    int heldFadeScreenNear;
    int hasHeldFadeLayout;

    // Render-thread GL & OpenXR resources (staggered 4-stage lazy init only when enabled)
    int glInitStage; // 0: shaders/VAO, 1: atlas/FBO, 2: left eye chain, 3: right eye chain+scratch, 4: ready
    int glReady;
    DanmakuBucketState bucket;
    int allocTexW;   // current bucketed eye swapchain width (mirrored from bucket.curW)
    int allocTexH;   // current bucketed eye swapchain height (mirrored from bucket.curH)
    atomic_int glFailed; // latched 1 on unrecoverable GL/swapchain error; never retries per frame
    GLuint program;
    GLuint bgProgram;
    GLuint shadowProgram;
    GLuint vao;
    GLuint bgVao;
    GLuint quadVbo;
    GLuint instVbo;
    GLuint atlasTex;
    GLuint fbo;
    GLint eyeSignUniform;
    GLint zoneWidthUniform;
    GLint midPhiUniform;
    GLint globalOpacityUniform;
    GLint featherUUniform;
    GLint atlasUniform;

    // Off-picture backing & outline shader uniforms (bgProgram)
    GLint bgPassModeUniform;
    GLint bgBackingAlphaUniform;
    GLint bgBackingShiftUUniform;
    GLint bgPicRectUniform;
    GLint bgFeatherUVUniform;
    GLint bgOutlineModeUniform;
    GLint bgTexSizeUniform;
    GLint bgZoneVUniform;

    // Optional screen-plane drop shadow shader uniforms & lazy swapchain (default OFF)
    GLint shPicRectUniform;
    GLint shOffsetUVUniform;
    GLint shAtlasUniform;
    GLint shGlobalOpacityUniform;
    GLint shBlurStepUVUniform;
    XrSwapchain shadowSwapchain;
    uint32_t shadowImageCount;
    XrSwapchainImageOpenGLESKHR* shadowImages;
    int shadowInitFailed;

    XrSwapchain eyeSwapchain[2];
    uint32_t eyeImageCount[2];
    XrSwapchainImageOpenGLESKHR* eyeImages[2];

    // Pre-allocated CPU staging buffers (zero per-frame render-thread malloc)
    unsigned char* uploadScratch; // render-thread copy target for race-free glTexSubImage2D
    DanmakuNativeItem snapScratch[DANMAKU_MAX_ITEMS];
    DanmakuGpuInstance gpuInst[DANMAKU_MAX_ITEMS];

    // Rate-limited acquire failure diagnostics
    int64_t lastAcquireFailLogNs;

    // Output state read by addDanmakuLayers() in xr_layers.c & direct drag in xr_input.c
    int zoneActive;      // 1 whenever danmaku is enabled & laid out (independent of off-FOV culling)
    int drawnEyes;       // 0 = no direct eye layers submitted this frame; 1/2 = direct cylinder/quad layers
    int drawnShadow;     // 1 when optional shadow layer rendered this frame
    int drawnTexW;       // dynamic viewport width in [256..DANMAKU_TEX_W]
    int drawnTexH;       // dynamic viewport height in [64..DANMAKU_TEX_H]
    float drawnAreaBotFrac;
    float drawnMidDistM;
    float drawnScreenCenterElevDeg;
    float drawnScreenPitchDeg;
    float drawnSubtitleBelowReserveDeg;
    OverlayDanmakuZoneLayout lastLayout;
    OverlayDepthLayers lastDepth;
    OverlaySurfaceGeom lastSurface;
    int lastSurfaceValid;

    // Segmented projection pass (hinged curved ABOVE/BELOW strips, and cylinderless SURROUND):
    // renders into private mipmapped source textures (projSrcTex[2]) with trilinear/aniso
    // filtering, then draws watertight flat segments into per-eye narrowed-FOV projection
    // swapchains sized for >= headset native px/deg. Falls back to cylinder/quad on GL/XR failure.
    OverlaySurroundAnchor surroundAnchor;
    int surroundReanchorPending;
    // SURROUND band levelled where the viewer looks: the yaw it was last levelled at (held
    // through tracking loss and jitter below 0.05 deg), the yaw its texture is laid out for
    // (following it in steps of overlaySurroundTexYawStepDeg, so head turning alone redraws the
    // texture once per step; the layer is turned the rest of the way), the band frame of that
    // texture, and the clearance fade tables kept between frames.
    float surroundHeadYawRad;
    int surroundHeadYawValid;
    float surroundTexYawRad;
    int surroundTexYawValid;
    OverlaySurroundBandFrame surroundBand;
    OverlaySurroundRemapCache surroundRemapCache;
    // Giving way to the subtitles: each comment's fade, the keep-out it was faded for this frame,
    // the cue that keep-out was for (0 none) and the frame (addSubtitleLayer, later in the same
    // frame, holds back subtitles the comments were not faded for)
    OverlayDanmakuGiveWay giveWay;
    OverlayGiveWayKeepOut giveWayKo;
    uint32_t giveWayCueId;
    int64_t giveWayFrameNs;
    GLuint surroundProjProg;
    GLint surroundProjVpUniform;
    GLint surroundProjTexUniform;
    GLint surroundProjUvClampUniform;
    GLuint surroundProjVao;
    GLuint surroundProjVbo;
    GLuint surroundProjIbo;
    GLuint projSrcTex[2];
    int projSrcW;
    int projSrcH;
    XrSwapchain surroundProjSwapchain[2];
    XrSwapchainImageOpenGLESKHR* surroundProjImages[2];
    uint32_t surroundProjImageCount[2];
    OverlayDanmakuProjPoolState projPool;
    int surroundProjAllocW;
    int surroundProjAllocH;
    int surroundProjDrawW[2];
    int surroundProjDrawH[2];
    int surroundProjReady;
    int surroundProjFailed;
    int surroundProjFallbackLogged;
    int lastProjLogPos;
    int lastProjLogTexW;
    int lastProjLogTexH;
    int lastProjLogAllocW;
    int lastProjLogAllocH;
    int drawnSurroundProj;
    XrView surroundProjViews[2];
    float surroundVerts[OVERLAY_SURROUND_MAX_SEGMENTS * 4 * 6];

    // S3: Cost-control & redundant-render reuse caches (texel-quantized content + pose)
    uint64_t atlasRevision;
    int projSrcMipState; // -1 unset, 0 GL_LINEAR, 1 GL_LINEAR_MIPMAP_LINEAR
    uint64_t lastContentHash;
    int lastContentVisible;
    int lastContentTexW;
    int lastContentTexH;
    int lastContentEyeCount;
    int lastContentOutlineMode;
    int lastContentShowOutline;
    uint64_t lastContentAtlasRev;
    int directCacheValid;
    int directCacheEyeCount;
    int directCacheTexW;
    int directCacheTexH;
    int projSrcCacheValid;
    int projSrcCacheCount;
    int projSrcCacheDrawW;
    int projSrcCacheDrawH;
    int projSrcCacheAllocW;
    int projSrcCacheAllocH;
    int projSwapCacheValid;
    int projSwapCacheAllocW;
    int projSwapCacheAllocH;
    OverlaySurfaceGeom projSwapCacheSurface;
    XrView projSwapCacheViews[2];
    int projSwapCachePvVis[2];
    int projSwapCachePvW[2];
    int projSwapCachePvH[2];
    int shadowCacheValid;
    int shadowCacheVisible;
} DanmakuState;

struct XrCtx;

void danmakuInit(struct XrCtx* ctx);
void danmakuDestroy(struct XrCtx* ctx);
void danmakuInvalidatePublishedLayout(struct XrCtx* ctx);
void danmakuRenderEyes(struct XrCtx* ctx, XrPosef screenPose,
                       float screenWidth, float screenHeight,
                       float screenRadius, int screenCurved,
                       int roomOn, float roomMaxWidthDeg,
                       float screenFovDeg, float screenVFovDeg,
                       float screenDistM, float viewerDistM,
                       float screenCenterElevDeg, float screenPitchDeg,
                       float subtitleBelowReserveDeg,
                       int headLocked, XrSpace viewSpace,
                       float dimmerAlpha, int inRoomOrVoid,
                       int outlineModeOverride,
                       float dt, int64_t frameMonoNs, int stereoActive);

#endif
