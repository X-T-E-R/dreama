// Immersive playback, the render thread's side: which way it goes up, the
// heading it is centred on, the compositor's sphere and our own pass. See
// xr_immersive.h for the two ways and why.
#include "xr_renderer.h"
#include "xr_shaders.h"

// Debug builds only: 0 picks as below, 1 asks for the compositor's sphere
// (still only where the runtime offers it), 2 always takes our own pass
#define PROP_IMMERSIVE_PATH "debug.dreama.immersive.path"

// Unpacked from the request word: a sequence number in the top 24 bits, then
// the projection and the layout four bits each
#define IMM_PACK(seq, proj, layout) \
    ((((uint32_t)(seq) & 0xFFFFFFu) << 8) | (((uint32_t)(proj) & 0xFu) << 4) \
     | ((uint32_t)(layout) & 0xFu))

static const char* projectionName(int projection) {
    return projection == IMMERSIVE_PROJ_360 ? "360" : projection == IMMERSIVE_PROJ_180 ? "180"
                                                                                       : "flat";
}

static const char* layoutName(int layout) {
    return layout == IMMERSIVE_LAYOUT_SBS ? "side by side"
         : layout == IMMERSIVE_LAYOUT_OU ? "over/under" : "mono";
}

void immersiveRequest(XrCtx* ctx, int projection, int layout) {
    if (ctx == NULL) {
        return;
    }
    if (!immersiveProjectionValid(projection)) {
        projection = IMMERSIVE_PROJ_FLAT;
        layout = IMMERSIVE_LAYOUT_MONO;
    }
    if (layout < IMMERSIVE_LAYOUT_MONO || layout > IMMERSIVE_LAYOUT_OU) {
        layout = IMMERSIVE_LAYOUT_MONO;
    }
    uint32_t prev = atomic_load_explicit(&ctx->imm.pending, memory_order_relaxed);
    uint32_t next;
    do {
        next = IMM_PACK((prev >> 8) + 1, projection, layout);
    } while (!atomic_compare_exchange_weak_explicit(&ctx->imm.pending, &prev, next,
                                                    memory_order_release,
                                                    memory_order_relaxed));
}

void immersiveSetHold(XrCtx* ctx, int on) {
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->imm.holdWanted, on ? 1 : 0, memory_order_release);
    }
}

void immersiveSetOwnPass(XrCtx* ctx, int on) {
    if (ctx != NULL) {
        atomic_store_explicit(&ctx->imm.ownPassWanted, on ? 1 : 0, memory_order_relaxed);
    }
}

int immersivePictureHidden(const XrCtx* ctx) {
    return ctx != NULL && ctx->imm.hidden;
}

int immersiveActive(const XrCtx* ctx) {
    return ctx != NULL && ctx->imm.active && !ctx->imm.broken;
}

int immersiveTransportShown(const XrCtx* ctx) {
    if (ctx == NULL) {
        return 0;
    }
    if (!ctx->localMedia || !immersiveActive(ctx)) {
        return ctx->transportVisible ? 1 : 0;
    }
    return immersiveBarShown(ctx->transportVisible, ctx->dockSwapchainFailed);
}

int paletteDockShown(const struct XrCtx* ctx) {
    int hasPal = sessionHasPalette(ctx);
    if (!hasPal) {
        return 0;
    }
    return paletteShowDock(paletteShowLayer(hasPal, ctx->palettePose.visible,
                                            ctx->paletteArtReady, ctx->palettePose.alpha),
                           ctx->dockArtReady, ctx->dockSwapchain != XR_NULL_HANDLE);
}

int immersiveUsesFlatImage(const XrCtx* ctx) {
    return immersiveActive(ctx) && ctx->imm.path == IMMERSIVE_PATH_LAYER;
}

float screenHOverW(const XrCtx* ctx) {
    if (immersiveActive(ctx)) {
        return 9.0f / 16.0f;
    }
    int overrideMilli = atomic_load_explicit(&ctx->aspectRatioOverrideMilli, memory_order_relaxed);
    if (overrideMilli >= 500 && overrideMilli <= 4000) {
        return 1000.0f / (float)overrideMilli;
    }
    return paletteVideoHeightOverWidth(ctx->videoWidth, ctx->videoHeight,
                                       ctx->stereoSourceFormat);
}

static int pathKnob(void) {
#ifdef XR_DEBUG_KNOBS
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_IMMERSIVE_PATH, value) > 0) {
        if (value[0] == '1') {
            return IMMERSIVE_PATH_LAYER;
        }
        if (value[0] == '2') {
            return IMMERSIVE_PATH_MESH;
        }
    }
#endif
    return IMMERSIVE_PATH_AUTO;
}

static int layerPossible(const XrCtx* ctx) {
    return ctx->equirect2Supported && !ctx->imm.layerRuledOut;
}

// The compositor's sphere where the runtime has one and has not turned it
// down, since it costs nothing per display frame and the compositor samples
// the picture once, at the display's own resolution. Our own pass otherwise.
static int choosePath(XrCtx* ctx) {
    int knob = pathKnob();
    // The palette's 兼容 asks for our own pass: a runtime can take the sphere
    // and show nothing, which no error code says, so only the viewer can
    if ((knob == IMMERSIVE_PATH_MESH || ctx->imm.ownPass) && !ctx->imm.meshFailed) {
        return IMMERSIVE_PATH_MESH;
    }
    if (layerPossible(ctx)) {
        return IMMERSIVE_PATH_LAYER;
    }
    return ctx->imm.meshFailed ? IMMERSIVE_PATH_AUTO : IMMERSIVE_PATH_MESH;
}

static void sayPath(XrCtx* ctx, const char* why) {
    XrImmersive* im = &ctx->imm;
    if (im->broken) {
        LOGW("immersive %s %s: nothing can show it, the picture stays flat (%s)",
             projectionName(im->projection), layoutName(im->layout), why);
        return;
    }
    LOGEV("immersive %s %s on the %s (%s, equirect2 %s)",
          projectionName(im->projection), layoutName(im->layout),
          im->path == IMMERSIVE_PATH_LAYER ? "compositor's sphere" : "own sphere pass",
          why, ctx->equirect2Supported ? "offered" : "not offered");
}

// Where the head is in the local space for this frame: its orientation, and
// its position where tracking has one (the origin otherwise)
static int locateHead(XrCtx* ctx, XrQuaternionf* q, float pos[3]) {
    if (ctx->viewSpace == XR_NULL_HANDLE || ctx->localSpace == XR_NULL_HANDLE
            || ctx->predictedDisplayTime <= 0) {
        return 0;
    }
    XrSpaceLocation loc = { XR_TYPE_SPACE_LOCATION };
    if (XR_FAILED(xrLocateSpace(ctx->viewSpace, ctx->localSpace, ctx->predictedDisplayTime,
                                &loc))
            || !(loc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) {
        return 0;
    }
    *q = loc.pose.orientation;
    int placed = (loc.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) != 0;
    pos[0] = placed ? loc.pose.position.x : 0.0f;
    pos[1] = placed ? loc.pose.position.y : 0.0f;
    pos[2] = placed ? loc.pose.position.z : 0.0f;
    return 1;
}

// The heading the head faces now, which the picture's middle goes to
static void latchYaw(XrCtx* ctx) {
    XrImmersive* im = &ctx->imm;
    XrQuaternionf q;
    float pos[3];
    if (!locateHead(ctx, &q, pos)) {
        return;
    }
    im->yaw = immersiveHeadingFromOrientation(q.x, q.y, q.z, q.w);
    im->anchor[0] = pos[0];
    im->anchor[1] = pos[1];
    im->anchor[2] = pos[2];
    im->yawValid = 1;
    LOGI("immersive picture centred at heading %.1f deg", im->yaw * (180.0f / (float)M_PI));
}

// A frame while the system's recentre lands, and the one after, said so the
// headset's log shows on which frame the space really changed: the head's
// heading in the local space jumps by the recentre's turn on that frame,
// however still the head is
#define IMMERSIVE_RECENTRE_FRAMES_SAID 6

static void sayRecentreFrame(XrCtx* ctx, const char* state) {
    XrImmersive* im = &ctx->imm;
    if (im->recentreFramesSaid >= IMMERSIVE_RECENTRE_FRAMES_SAID) {
        return;
    }
    im->recentreFramesSaid++;
    XrQuaternionf q;
    float pos[3];
    float rad = 180.0f / (float)M_PI;
    if (!locateHead(ctx, &q, pos)) {
        LOGI("immersive recentre frame: predictedDisplayTime=%lld, head not located, %s",
             (long long)ctx->predictedDisplayTime, state);
        return;
    }
    float head = immersiveHeadingFromOrientation(q.x, q.y, q.z, q.w);
    if (im->recentreHeadValid) {
        LOGI("immersive recentre frame: predictedDisplayTime=%lld, head heading %.1f deg "
             "(%.1f at the event), %s",
             (long long)ctx->predictedDisplayTime, head * rad, im->recentreHeadYaw * rad, state);
    }
    else {
        LOGI("immersive recentre frame: predictedDisplayTime=%lld, head heading %.1f deg, %s",
             (long long)ctx->predictedDisplayTime, head * rad, state);
    }
}

// Our own pass's image, a display's worth per eye, given back once the pass
// is no longer the way up. The program and the framebuffer are kept, being
// small, and the image is made again if the pass is wanted again.
static void releaseOwnPass(XrCtx* ctx) {
    XrImmersive* im = &ctx->imm;
    if (im->meshChain != XR_NULL_HANDLE) {
        destroyArtSwapchain(ctx, &im->meshChain, &im->meshImages);
        im->meshImageCount = 0;
        LOGI("immersive own pass image released, swapchains alive %d", ctx->swapchainsAlive);
    }
    im->meshHasFrame = 0;
}

// Hands the picture over to another way up (IMMERSIVE_PATH_AUTO: none, the
// picture goes back on the screen)
static void switchPath(XrCtx* ctx, int path, const char* why) {
    XrImmersive* im = &ctx->imm;
    if (im->path == IMMERSIVE_PATH_MESH && path != IMMERSIVE_PATH_MESH) {
        releaseOwnPass(ctx);
    }
    im->path = path;
    im->broken = path == IMMERSIVE_PATH_AUTO;
    im->meshHasFrame = 0;
    immersiveFaultReset(&im->faults);
    sayPath(ctx, why);
    ctx->warpRedraw = 1;
}

static int toMdeg(float deg) {
    return (int)lroundf(deg * 1000.0f);
}

void immersiveSetComfort(XrCtx* ctx, float uiDistM, const ImmersiveComfort* c, int dimPct) {
    if (ctx == NULL) {
        return;
    }
    XrImmersive* im = &ctx->imm;
    // 0 for the default; anything else held within the range, in millimetres
    int mm = 0;
    if (isfinite(uiDistM) && uiDistM > 0.0f) {
        mm = (int)lroundf(immersivePanelDistClamp(uiDistM) * 1000.0f);
    }
    ImmersiveComfort k;
    memset(&k, 0, sizeof(k));
    if (c != NULL) {
        k = *c;
    }
    immersiveComfortClamp(&k);
    int dim = (dimPct >= 0 && dimPct <= IMMERSIVE_DIM_MAX_PCT) ? dimPct + 1 : 0;
    int changed = 0;
    changed |= atomic_exchange_explicit(&im->uiDistMm, mm, memory_order_relaxed) != mm;
    changed |= atomic_exchange_explicit(&im->parallaxMdeg, toMdeg(k.parallaxDeg),
                                        memory_order_relaxed) != toMdeg(k.parallaxDeg);
    changed |= atomic_exchange_explicit(&im->verticalMdeg, toMdeg(k.verticalDeg),
                                        memory_order_relaxed) != toMdeg(k.verticalDeg);
    changed |= atomic_exchange_explicit(&im->pitchMdeg, toMdeg(k.pitchDeg),
                                        memory_order_relaxed) != toMdeg(k.pitchDeg);
    changed |= atomic_exchange_explicit(&im->rollMdeg, toMdeg(k.rollDeg),
                                        memory_order_relaxed) != toMdeg(k.rollDeg);
    changed |= atomic_exchange_explicit(&im->dimPctPlus1, dim, memory_order_relaxed) != dim;
    if (changed) {
        LOGI("immersive: comfort ui %.2f m, apart %.2f, right eye up %.2f, raised %.1f, "
             "turned %.1f deg, dim %.0f pct", immersiveUiDistM(ctx), k.parallaxDeg,
             k.verticalDeg, k.pitchDeg, k.rollDeg, immersiveDimDepth(ctx) * 100.0f);
    }
}

ImmersiveComfort immersiveComfortNow(const XrCtx* ctx) {
    ImmersiveComfort c;
    memset(&c, 0, sizeof(c));
    if (ctx == NULL) {
        return c;
    }
    const XrImmersive* im = &ctx->imm;
    c.parallaxDeg = (float)atomic_load_explicit(&im->parallaxMdeg, memory_order_relaxed) / 1000.0f;
    c.verticalDeg = (float)atomic_load_explicit(&im->verticalMdeg, memory_order_relaxed) / 1000.0f;
    c.pitchDeg = (float)atomic_load_explicit(&im->pitchMdeg, memory_order_relaxed) / 1000.0f;
    c.rollDeg = (float)atomic_load_explicit(&im->rollMdeg, memory_order_relaxed) / 1000.0f;
    immersiveComfortClamp(&c);
    return c;
}

float immersiveDimDepth(const XrCtx* ctx) {
    if (ctx == NULL) {
        return IMMERSIVE_DIM_DEPTH;
    }
    int v = atomic_load_explicit(&ctx->imm.dimPctPlus1, memory_order_relaxed);
    return v > 0 ? immersiveDimDepthFromPct(v - 1) : IMMERSIVE_DIM_DEPTH;
}

float immersiveUiDistM(const XrCtx* ctx) {
    if (ctx == NULL) {
        return IMMERSIVE_PANEL_DIST_M;
    }
    int mm = atomic_load_explicit(&ctx->imm.uiDistMm, memory_order_relaxed);
    return immersivePanelDistClamp((float)mm / 1000.0f);
}

float immersiveUiPanelWidthM(const XrCtx* ctx) {
    return immersivePanelWidthM(immersiveUiDistM(ctx));
}

XrPosef immersivePanelPose(const XrCtx* ctx, int headLocked) {
    XrPosef pose;
    memset(&pose, 0, sizeof(pose));
    pose.orientation.w = 1.0f;
    float dist = immersiveUiDistM(ctx);
    if (headLocked) {
        pose.position.z = -dist;
        return pose;
    }
    const XrImmersive* im = &ctx->imm;
    float origin[3] = { 0.0f, 0.0f, 0.0f };
    float pos[3];
    float q[4];
    // Raised or lowered with the picture, so the subtitles keep their place
    // under its middle; a roll leaves the lines level
    ImmersiveComfort c = immersiveComfortNow(ctx);
    immersivePanelPlacePitched(im->yawValid ? im->yaw : 0.0f, c.pitchDeg * ((float)M_PI / 180.0f),
                               dist, im->yawValid ? im->anchor : origin, pos, q);
    pose.position.x = pos[0];
    pose.position.y = pos[1];
    pose.position.z = pos[2];
    pose.orientation.x = q[0];
    pose.orientation.y = q[1];
    pose.orientation.z = q[2];
    pose.orientation.w = q[3];
    return pose;
}

void immersiveFrameStep(XrCtx* ctx, int newFrame, int64_t nowNs) {
    XrImmersive* im = &ctx->imm;
    // Java lets the hold go only after it has asked for the way the new file
    // goes up, so the hold is read first: seen let go, the ask is seen too
    int held = atomic_load_explicit(&im->holdWanted, memory_order_acquire);
    // A new file is centred again where the head faces once it shows, and its
    // hold's time runs from its own first frame, not one of the file before
    uint32_t newVideo = atomic_load_explicit(&ctx->depthNewVideoSeq, memory_order_acquire);
    if (newVideo != im->newVideoSeen) {
        im->newVideoSeen = newVideo;
        im->recentreOnShow = 1;
        im->hold.sawFrame = 0;
        im->hold.firstFrameNs = 0;
    }
    int wasHidden = im->hidden;
    im->hidden = pictureHoldStep(&im->hold, held, newFrame, nowNs);
    int shownNow = wasHidden && !im->hidden;
    if (im->hidden && !wasHidden) {
        im->holdSeen = 1;
        LOGI("picture held back until its shape is known");
    }
    else if (shownNow) {
        LOGEV("picture shown (%s)", held ? "the hold ran out" : "its shape is known");
        im->recentreOnShow = 1;
    }
    int own = atomic_load_explicit(&im->ownPassWanted, memory_order_relaxed) ? 1 : 0;
    int ownChanged = own != im->ownPass;
    im->ownPass = own;

    uint32_t packed = atomic_load_explicit(&im->pending, memory_order_acquire);
    if (packed != im->appliedSeq) {
        im->appliedSeq = packed;
        int projection = (int)((packed >> 4) & 0xFu);
        int layout = (int)(packed & 0xFu);
        int want = immersiveProjectionValid(projection);
        int wasUp = immersiveActive(ctx);
        im->projection = want ? projection : IMMERSIVE_PROJ_FLAT;
        im->layout = want ? layout : IMMERSIVE_LAYOUT_MONO;
        if (want && !im->active) {
            im->active = 1;
            im->yawValid = 0;
            im->relatchPending = 0;
            im->recentreClock.pending = 0;
            im->recentreOnShow = 0;
            im->meshHasFrame = 0;
            immersiveFaultReset(&im->faults);
            im->path = choosePath(ctx);
            im->broken = im->path == IMMERSIVE_PATH_AUTO;
            sayPath(ctx, "turned on");
        }
        else if (want) {
            LOGEV("immersive now %s %s", projectionName(im->projection), layoutName(im->layout));
        }
        else if (im->active) {
            im->active = 0;
            im->broken = 0;
            im->layersSubmitted = 0;
            im->sphereAlone = 0;
            releaseOwnPass(ctx);
            LOGEV("immersive off, back to the screen");
        }
        // The frame already latched goes up again the new way, since the
        // decoder sends nothing while the picture stands still
        if (wasUp != immersiveActive(ctx) || want) {
            ctx->warpRedraw = 1;
        }
    }
    if (!im->active) {
        return;
    }

    // The palette's 标准 / 兼容 changed while it is up
    if (ownChanged) {
        int path = choosePath(ctx);
        if (path != im->path) {
            switchPath(ctx, path, own ? "the palette asked for the own pass"
                                      : "the palette asked for the standard way");
        }
    }
    // A way that has stopped working hands over to the other, or failing
    // that the picture goes back on the screen
    if (!im->broken && im->path == IMMERSIVE_PATH_LAYER && im->layerRuledOut) {
        switchPath(ctx, im->meshFailed ? IMMERSIVE_PATH_AUTO : IMMERSIVE_PATH_MESH,
                   "the compositor turned its sphere down");
    }
    if (!im->broken && im->path == IMMERSIVE_PATH_MESH && im->meshFailed) {
        switchPath(ctx, layerPossible(ctx) ? IMMERSIVE_PATH_LAYER : IMMERSIVE_PATH_AUTO,
                   "the own pass could not be set up");
    }
    if (im->broken) {
        return;
    }

    // The system's recentre, from the frame the new space takes over: the
    // heading worked out for it at the event, so the picture moves once, with
    // the space, rather than with it and again when the heading is read afresh
    if (!im->recentreClock.pending && im->recentreSayAfter > 0) {
        im->recentreSayAfter--;
        sayRecentreFrame(ctx, "after");
    }
    if (im->recentreClock.pending) {
        int lands = immersiveRecentreClockStep(&im->recentreClock, ctx->predictedDisplayTime);
        sayRecentreFrame(ctx, lands ? "lands" : "waiting");
        if (lands) {
            im->recentreSayAfter = 1;
            im->yaw = im->recentreYaw;
            im->anchor[0] = im->recentreAnchor[0];
            im->anchor[1] = im->recentreAnchor[1];
            im->anchor[2] = im->recentreAnchor[2];
            im->yawValid = 1;
            LOGI("immersive picture centred at heading %.1f deg in the recentred space "
                 "(predictedDisplayTime=%lld)",
                 im->yaw * (180.0f / (float)M_PI), (long long)ctx->predictedDisplayTime);
        }
    }
    // Not before the recentre itself has gone in, however slow the frames
    if (im->relatchPending && !im->recentreClock.pending
            && ctx->predictedDisplayTime >= im->relatchAt) {
        im->relatchPending = 0;
        im->yawValid = 0;
    }
    // A new file, as its picture first shows. A recentre still landing puts
    // it ahead anyway.
    if (im->recentreOnShow && !im->hidden && (newFrame || shownNow)) {
        im->recentreOnShow = 0;
        if (!im->recentreClock.pending && !im->relatchPending) {
            im->yawValid = 0;
        }
    }
    if (!im->yawValid && !im->relatchPending) {
        latchYaw(ctx);
    }
}

void immersiveRecentre(XrCtx* ctx, XrTime changeTime, XrTime notBefore, int poseValid,
                       XrPosef spaceInOld) {
    XrImmersive* im = &ctx->imm;
    int mode = immersiveRecentreClockStart(&im->recentreClock, (int64_t)changeTime,
                                           (int64_t)ctx->predictedDisplayTime);
    if (immersiveActive(ctx)) {
        LOGI("immersive recentre: changeTime=%lld predictedDisplayTime=%lld (%+.1f ms), "
             "poseValid=%d, the new heading goes in %s",
             (long long)changeTime, (long long)ctx->predictedDisplayTime,
             changeTime > 0 ? (double)(changeTime - ctx->predictedDisplayTime) / 1e6 : 0.0,
             poseValid,
             mode == IMMERSIVE_RECENTRE_BY_FRAME
                 ? "with the frame after the next (changeTime 0 or already past)"
                 : "from changeTime");
    }
    im->recentreFramesSaid = 0;
    im->recentreSayAfter = 0;
    im->recentreHeadValid = ctx->headWorldOriValid;
    if (ctx->headWorldOriValid) {
        XrQuaternionf h = ctx->headWorldOri;
        im->recentreHeadYaw = immersiveHeadingFromOrientation(h.x, h.y, h.z, h.w);
    }
    if (poseValid && ctx->headWorldOriValid) {
        // Where the head faced and was in the old space, the last frame
        // before the event, seen from the new one
        XrQuaternionf h = ctx->headWorldOri;
        XrQuaternionf s = quatNorm(spaceInOld.orientation);
        float headYaw = immersiveHeadingFromOrientation(h.x, h.y, h.z, h.w);
        float spaceYaw = immersiveHeadingFromOrientation(s.x, s.y, s.z, s.w);
        im->recentreYaw = immersiveRecentredYaw(headYaw, spaceYaw);
        Vec3 rel = { ctx->headPos.x - spaceInOld.position.x,
                     ctx->headPos.y - spaceInOld.position.y,
                     ctx->headPos.z - spaceInOld.position.z };
        Vec3 inNew = quatRotate(quatConj(s), rel);
        im->recentreAnchor[0] = inNew.x;
        im->recentreAnchor[1] = inNew.y;
        im->recentreAnchor[2] = inNew.z;
        im->relatchPending = 0;
        return;
    }
    // Without the new space's pose: a recentre puts the new space's forward
    // where the head faces, so straight ahead in it from the change, and the
    // heading read afresh once the change has surely landed puts right
    // whatever that missed
    im->recentreYaw = 0.0f;
    im->recentreAnchor[0] = 0.0f;
    im->recentreAnchor[1] = 0.0f;
    im->recentreAnchor[2] = 0.0f;
    im->relatchPending = 1;
    im->relatchAt = changeTime > notBefore ? changeTime : notBefore;
}

// ---- The compositor's sphere ----------------------------------------------

int immersiveEquirectLayers(XrCtx* ctx, int eyeSwap, XrCompositionLayerEquirect2KHR out[2]) {
    XrImmersive* im = &ctx->imm;
    im->layersSubmitted = 0;
    if (!immersiveUsesFlatImage(ctx) || !im->yawValid || ctx->swapchain == XR_NULL_HANDLE
            || !ctx->swapchainHasFrame || ctx->chainEyeW <= 0 || ctx->chainEyeH <= 0) {
        return 0;
    }
    // A frame just turned down with it in still has it: the probe leaves the
    // rest out instead (immersiveSphereAloneWanted), so the picture never goes
    float central;
    float upper;
    float lower;
    immersiveLayerAngles(im->projection, &central, &upper, &lower);
    int count = im->layout == IMMERSIVE_LAYOUT_MONO ? 1 : 2;
    // The heading, and what the viewer set for their eyes: each eye's own
    // turn where there are two pictures
    ImmersiveComfort comfort = immersiveComfortNow(ctx);
    for (int i = 0; i < count; i++) {
        float q[4];
        immersiveComfortQuat(im->yaw, &comfort, i, count == 2, q);
        XrCompositionLayerEquirect2KHR* layer = &out[i];
        memset(layer, 0, sizeof(*layer));
        layer->type = XR_TYPE_COMPOSITION_LAYER_EQUIRECT2_KHR;
        layer->next = NULL;
        // Opaque, the backmost layer: nothing is behind it to show through
        layer->layerFlags = 0;
        layer->space = ctx->localSpace;
        layer->eyeVisibility = count == 1 ? XR_EYE_VISIBILITY_BOTH
                             : (i == 0 ? XR_EYE_VISIBILITY_LEFT : XR_EYE_VISIBILITY_RIGHT);
        int x;
        int y;
        int w;
        int h;
        // A texel off each side where the eyes meet, so the compositor's
        // filter never reaches into the other eye's half
        immersiveChainEyeTexels(im->layout, i, eyeSwap, ctx->chainEyeW, ctx->chainEyeH,
                                count == 1 ? 0 : 1, &x, &y, &w, &h);
        layer->subImage.swapchain = ctx->swapchain;
        layer->subImage.imageRect.offset.x = x;
        layer->subImage.imageRect.offset.y = y;
        layer->subImage.imageRect.extent.width = w;
        layer->subImage.imageRect.extent.height = h;
        layer->subImage.imageArrayIndex = 0;
        layer->pose.orientation.x = q[0];
        layer->pose.orientation.y = q[1];
        layer->pose.orientation.z = q[2];
        layer->pose.orientation.w = q[3];
        layer->pose.position.x = 0.0f;
        layer->pose.position.y = 0.0f;
        layer->pose.position.z = 0.0f;
        // Zero is an infinite sphere: the head's position never moves it
        layer->radius = 0.0f;
        layer->centralHorizontalAngle = central;
        layer->upperVerticalAngle = upper;
        layer->lowerVerticalAngle = lower;
    }
    im->layersSubmitted = count;
    return count;
}

int immersiveSphereAloneWanted(const XrCtx* ctx) {
    const XrImmersive* im = &ctx->imm;
    return immersiveActive(ctx) && im->path == IMMERSIVE_PATH_LAYER && !im->layerRuledOut
        && immersiveFaultProbeWanted(&im->faults);
}

// Said for the first few of a session, after which only the faults let go
// are, once a minute
#define IMMERSIVE_FAULTS_SAID 8

void immersiveFrameEnded(XrCtx* ctx, XrResult result) {
    XrImmersive* im = &ctx->imm;
    if (!immersiveActive(ctx) || im->path != IMMERSIVE_PATH_LAYER || im->layerRuledOut) {
        return;
    }
    int frame = im->layersSubmitted <= 0 ? IMMERSIVE_FRAME_NO_SPHERE
              : im->sphereAlone ? IMMERSIVE_FRAME_SPHERE_ALONE
              : IMMERSIVE_FRAME_FULL;
    int endClass = IMMERSIVE_END_OK;
    if (XR_FAILED(result)) {
        // Only what a layer can be turned down with; a lost session is not the
        // sphere's fault
        int layerFault = result == XR_ERROR_LAYER_INVALID
                || result == XR_ERROR_VALIDATION_FAILURE
                || result == XR_ERROR_SWAPCHAIN_RECT_INVALID
                || result == XR_ERROR_LAYER_LIMIT_EXCEEDED
                || result == XR_ERROR_FEATURE_UNSUPPORTED;
        endClass = layerFault ? IMMERSIVE_END_LAYER_FAULT : IMMERSIVE_END_OTHER;
    }
    int64_t now = nowNs();
    int judged = immersiveFaultNote(&im->faults, frame, endClass, now);
    int say = im->faultsSaid < IMMERSIVE_FAULTS_SAID;
    switch (judged) {
        case IMMERSIVE_JUDGED_PROBE:
            im->probeCause = (int)result;
            if (say) {
                im->faultsSaid++;
                LOGW("immersive: xrEndFrame turned a frame with the sphere in down (%d); the "
                     "next goes up with the sphere alone to see whose fault it was", (int)result);
            }
            break;
        case IMMERSIVE_JUDGED_BLAMED:
            if (say) {
                im->faultsSaid++;
                LOGW("immersive: the sphere alone was turned down too (%d): its fault, %d of the "
                     "last %d frames judged", (int)result, immersiveFaultCount(&im->faults),
                     IMMERSIVE_FAULT_WINDOW);
            }
            break;
        case IMMERSIVE_JUDGED_CLEARED:
            if (say) {
                im->faultsSaid++;
                LOGI("immersive: the sphere alone went up (%d) after a frame turned down with %d: "
                     "another layer's fault, not counted against it", (int)result,
                     im->probeCause);
            }
            break;
        case IMMERSIVE_JUDGED_LET_GO:
            // The panels are not made to blink more than a few times a minute
            // for faults that come and go
            im->letGoCount++;
            if (im->letGoSaidNs == 0 || now - im->letGoSaidNs >= IMMERSIVE_PROBE_PERIOD_NS) {
                LOGW("immersive: %d frame(s) with the sphere in turned down (last %d) let go "
                     "untested since last said, the %d probes a minute being spent",
                     im->letGoCount, (int)result, IMMERSIVE_PROBE_BUDGET);
                im->letGoCount = 0;
                im->letGoSaidNs = now != 0 ? now : 1;
            }
            break;
        case IMMERSIVE_JUDGED_GIVE_UP:
            im->layerRuledOut = 1;
            if (!im->saidRuledOut) {
                im->saidRuledOut = 1;
                LOGW("immersive: the equirect2 layer was to blame for %d of the last %d frames "
                     "judged, taking the own sphere pass for the rest of the session",
                     immersiveFaultCount(&im->faults), IMMERSIVE_FAULT_WINDOW);
            }
            break;
        default:
            break;
    }
}

// ---- Our own pass ----------------------------------------------------------

// A direction per pixel: the eye's own view ray, from its field of view,
// turned into the sphere's frame. Linear across the eye's image plane, so
// interpolating it between the corners is exact.
static const char* const IMMERSIVE_VERTEX_SRC =
    "#version 300 es\n"
    "in vec4 a_position;\n"
    "in vec4 a_texcoord;\n"
    // tan of the left, right, down and up half angles
    "uniform vec4 u_tan;\n"
    "uniform mat3 u_rot;\n"
    "out vec3 v_dir;\n"
    "void main() {\n"
    "    gl_Position = a_position;\n"
    "    vec3 d = vec3(mix(u_tan.x, u_tan.y, a_texcoord.x),\n"
    "                  mix(u_tan.z, u_tan.w, a_texcoord.y), -1.0);\n"
    "    v_dir = u_rot * d;\n"
    "}\n";

// The direction to the picture's longitude and latitude, and from those to
// the eye's part of the frame. The decoded frame has no mipmaps (an external
// image cannot), so where a pixel covers more than a texel and a half of it,
// as an 8K frame on a small field of view does, four taps on a rotated grid
// across the pixel's footprint stand in for them. The seam at the back of a
// 360, where u wraps from 1 to 0, is kept out of the footprint by measuring u
// both ways round and taking the smaller. Colour as the flat picture's: the
// frame's own gamma encoded values, graded the same, written as they are,
// times the dim while something is up over the picture (u_dim, already
// encoded by immersiveDimEncodedScale, so the light it leaves is the same as
// the dim quad leaves over the compositor's sphere).
static const char* const IMMERSIVE_FRAGMENT_SRC =
    "#version 300 es\n"
    "#extension GL_OES_EGL_image_external_essl3 : require\n"
    "precision highp float;\n"
    "in vec3 v_dir;\n"
    "uniform samplerExternalOES u_texture;\n"
    "uniform mat4 u_texmatrix;\n"
    // The eye's rectangle of the frame (s0, t0, width, height), and what a
    // sample is held inside: half a texel in from its edges
    "uniform vec4 u_eyeRect;\n"
    "uniform vec4 u_clampRect;\n"
    "uniform vec2 u_eyeTexels;\n"
    "uniform float u_halfSpan;\n"
    "uniform float u_wrap;\n"
    // The dim while something is up over the picture, on the encoded value
    // (immersiveDimEncodedScale), 1 for none
    "uniform float u_dim;\n"
    GRADE_GLSL
    HDR_TONEMAP_GLSL
    "out vec4 fragColor;\n"
    "const float PI = 3.14159265358979;\n"
    "vec3 tap(vec2 uv) {\n"
    "    if (u_wrap > 0.5) {\n"
    "        uv.x = fract(uv.x);\n"
    "    }\n"
    "    vec2 st = clamp(u_eyeRect.xy + uv * u_eyeRect.zw, u_clampRect.xy, u_clampRect.zw);\n"
    "    return texture(u_texture, (u_texmatrix * vec4(st, 0.0, 1.0)).xy).rgb;\n"
    "}\n"
    "void main() {\n"
    "    vec3 d = normalize(v_dir);\n"
    "    float lon = atan(d.x, -d.z);\n"
    "    float lat = asin(clamp(d.y, -1.0, 1.0));\n"
    "    vec2 uv = vec2(0.5 + 0.5 * lon / u_halfSpan, 0.5 + lat / PI);\n"
    // Every derivative before any branch, so each is taken across the quad
    "    vec2 dx = dFdx(uv);\n"
    "    vec2 dy = dFdy(uv);\n"
    "    float uw = fract(uv.x + 0.5);\n"
    "    float wx = dFdx(uw);\n"
    "    float wy = dFdy(uw);\n"
    "    float lonW = min(fwidth(lon), fwidth(mod(lon + 2.0 * PI, 2.0 * PI)));\n"
    "    if (abs(wx) < abs(dx.x)) {\n"
    "        dx.x = wx;\n"
    "    }\n"
    "    if (abs(wy) < abs(dy.x)) {\n"
    "        dy.x = wy;\n"
    "    }\n"
    "    float footprint = max(length(dx * u_eyeTexels), length(dy * u_eyeTexels));\n"
    "    vec3 c;\n"
    "    if (footprint > 1.5) {\n"
    "        c = 0.25 * (tap(uv + dx * -0.125 + dy * -0.375)\n"
    "                  + tap(uv + dx * 0.375 + dy * -0.125)\n"
    "                  + tap(uv + dx * 0.125 + dy * 0.375)\n"
    "                  + tap(uv + dx * -0.375 + dy * 0.125));\n"
    "    }\n"
    "    else {\n"
    "        c = tap(uv);\n"
    "    }\n"
    "    c = hdrTonemap(c);\n"
    "    if (u_gradeOn > 0.5) {\n"
    "        c = grade(c);\n"
    "    }\n"
    // Behind a 180 is black, its edge softened over a pixel rather than stair
    // stepped
    "    if (u_wrap < 0.5) {\n"
    "        c *= clamp((u_halfSpan - abs(lon)) / max(lonW, 1e-6) + 0.5, 0.0, 1.0);\n"
    "    }\n"
    "    fragColor = vec4(c * u_dim, 1.0);\n"
    "}\n";

static GLuint linkImmersiveProgram(void) {
    GLuint vs = compileShader(GL_VERTEX_SHADER, IMMERSIVE_VERTEX_SRC);
    GLuint fs = compileShader(GL_FRAGMENT_SHADER, IMMERSIVE_FRAGMENT_SRC);
    if (vs == 0 || fs == 0) {
        if (vs != 0) glDeleteShader(vs);
        if (fs != 0) glDeleteShader(fs);
        return 0;
    }
    GLuint program = glCreateProgram();
    glAttachShader(program, vs);
    glAttachShader(program, fs);
    glBindAttribLocation(program, 0, "a_position");
    glBindAttribLocation(program, 1, "a_texcoord");
    glLinkProgram(program);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint linked = 0;
    glGetProgramiv(program, GL_LINK_STATUS, &linked);
    if (!linked) {
        char log[512];
        glGetProgramInfoLog(program, sizeof(log), NULL, log);
        LOGE("immersive program link failed: %s", log);
        glDeleteProgram(program);
        return 0;
    }
    return program;
}

// The pass's program, its framebuffer and its image, made the first time it
// is the way up. The image is each eye at the size the runtime recommends,
// the size at which a pixel of it is a pixel of the display at the middle.
static int initMesh(XrCtx* ctx) {
    XrImmersive* im = &ctx->imm;
    if (im->meshChain != XR_NULL_HANDLE && im->meshProgram != 0) {
        return 1;
    }
    if (im->meshFailed) {
        return 0;
    }
    im->meshFailed = 1;

    if (im->meshProgram == 0) {
        im->meshProgram = linkImmersiveProgram();
        if (im->meshProgram == 0) {
            return 0;
        }
        GLuint p = im->meshProgram;
        im->meshTexMatrix = glGetUniformLocation(p, "u_texmatrix");
        im->meshTan = glGetUniformLocation(p, "u_tan");
        im->meshRot = glGetUniformLocation(p, "u_rot");
        im->meshEyeRect = glGetUniformLocation(p, "u_eyeRect");
        im->meshClampRect = glGetUniformLocation(p, "u_clampRect");
        im->meshEyeTexels = glGetUniformLocation(p, "u_eyeTexels");
        im->meshHalfSpan = glGetUniformLocation(p, "u_halfSpan");
        im->meshWrap = glGetUniformLocation(p, "u_wrap");
        im->meshGradeOn = glGetUniformLocation(p, "u_gradeOn");
        im->meshGrade = glGetUniformLocation(p, "u_grade");
        im->meshHdrTransfer = glGetUniformLocation(p, "u_hdrTransfer");
        im->meshDim = glGetUniformLocation(p, "u_dim");
        glUseProgram(p);
        glUniform1i(glGetUniformLocation(p, "u_texture"), 0);
        if (im->meshHdrTransfer >= 0) {
            glUniform1i(im->meshHdrTransfer, VIDEO_HDR_TRANSFER_SDR);
        }
        glUniform1f(im->meshDim, 1.0f);
        glUseProgram(0);
    }
    if (im->fbo == 0) {
        glGenFramebuffers(1, &im->fbo);
    }

    int eyeW = ctx->recommendedEyeWidth > 0 ? ctx->recommendedEyeWidth : 1440;
    int eyeH = ctx->recommendedEyeHeight > 0 ? ctx->recommendedEyeHeight : 1440;
    if (ctx->maxEyeWidth > 0 && eyeW > ctx->maxEyeWidth) {
        eyeW = ctx->maxEyeWidth;
    }
    if (ctx->maxEyeHeight > 0 && eyeH > ctx->maxEyeHeight) {
        eyeH = ctx->maxEyeHeight;
    }
    if (!createArtSwapchain(ctx, eyeW * 2, eyeH, "create immersive swapchain", &im->meshChain,
                            &im->meshImages, &im->meshImageCount)) {
        return 0;
    }
    im->meshEyeW = eyeW;
    im->meshEyeH = eyeH;
    im->meshFailed = 0;
    LOGEV("immersive own pass ready at %dx%d per eye, swapchains alive %d", eyeW, eyeH,
          ctx->swapchainsAlive);
    return 1;
}

static int locateMeshViews(XrCtx* ctx) {
    XrViewLocateInfo locateInfo = { XR_TYPE_VIEW_LOCATE_INFO };
    locateInfo.viewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    locateInfo.displayTime = ctx->predictedDisplayTime;
    locateInfo.space = ctx->localSpace;
    XrViewState state = { XR_TYPE_VIEW_STATE };
    XrView views[2];
    for (int eye = 0; eye < 2; eye++) {
        views[eye].type = XR_TYPE_VIEW;
        views[eye].next = NULL;
    }
    uint32_t count = 0;
    if (XR_FAILED(xrLocateViews(ctx->session, &locateInfo, &state, 2, &count, views))
            || count < 2) {
        return 0;
    }
    // Only which way each eye looks matters to a sphere at infinity
    if (!(state.viewStateFlags & XR_VIEW_STATE_ORIENTATION_VALID_BIT)) {
        return 0;
    }
    ctx->imm.meshViews[0] = views[0];
    ctx->imm.meshViews[1] = views[1];
    return 1;
}

// The eye's view space into the sphere's frame, column major: the eye's
// orientation, then back through the turn that puts the picture's middle at
// the heading with what the viewer set for that eye (immersiveComfortQuat)
static void eyeToSphere(XrQuaternionf q, const float sphere[4], float out[9]) {
    float x = q.x;
    float y = q.y;
    float z = q.z;
    float w = q.w;
    float r[3][3] = {
        { 1.0f - 2.0f * (y * y + z * z), 2.0f * (x * y - z * w), 2.0f * (x * z + y * w) },
        { 2.0f * (x * y + z * w), 1.0f - 2.0f * (x * x + z * z), 2.0f * (y * z - x * w) },
        { 2.0f * (x * z - y * w), 2.0f * (y * z + x * w), 1.0f - 2.0f * (x * x + y * y) },
    };
    for (int col = 0; col < 3; col++) {
        float in[3] = { r[0][col], r[1][col], r[2][col] };
        float turned[3];
        immersiveQuatRotateInv(sphere, in, turned);
        out[col * 3 + 0] = turned[0];
        out[col * 3 + 1] = turned[1];
        out[col * 3 + 2] = turned[2];
    }
}

int immersiveRender(XrCtx* ctx, const float* texMatrix, int eyeSwap) {
    XrImmersive* im = &ctx->imm;
    if (!immersiveActive(ctx) || im->path != IMMERSIVE_PATH_MESH || !ctx->shouldRender
            || !im->yawValid) {
        return 0;
    }
    if (!initMesh(ctx)) {
        // The next frame's step hands over to the layer or back to the screen
        return 0;
    }
    if (!locateMeshViews(ctx)) {
        return 0;
    }

    uint32_t index = 0;
    XrSwapchainImageAcquireInfo acquire = { XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO };
    if (!checkXr(xrAcquireSwapchainImage(im->meshChain, &acquire, &index),
                 "acquire immersive image")) {
        return 0;
    }
    XrSwapchainImageWaitInfo wait = { XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO };
    wait.timeout = XR_INFINITE_DURATION;
    xrWaitSwapchainImage(im->meshChain, &wait);

    int timerSlot = gpuTimerStageBegin(ctx, GPU_STAGE_OTHER);

    glBindFramebuffer(GL_FRAMEBUFFER, im->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           im->meshImages[index].image, 0);
    if (!im->meshHasFrame) {
        GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            LOGE("immersive framebuffer incomplete: 0x%x", status);
        }
    }
    // The frame's values as they are, already gamma encoded, the way the
    // flat picture writes them
    if (ctx->srgbWriteControl) {
        glDisable(GL_FRAMEBUFFER_SRGB_EXT);
    }
    // And the rest of the state it draws with, whatever the pass before left
    // on: no blend, scissor, depth or culling, every channel written
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_CULL_FACE);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);

    glUseProgram(im->meshProgram);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, ctx->oesTexture);
    glUniformMatrix4fv(im->meshTexMatrix, 1, GL_FALSE, texMatrix);
    glUniform1f(im->meshHalfSpan, immersiveHalfSpan(im->projection));
    glUniform1f(im->meshWrap, im->projection == IMMERSIVE_PROJ_360 ? 1.0f : 0.0f);
    setGradeUniforms(ctx, im->meshGradeOn, im->meshGrade, ctx->gradeOn);
    if (im->meshHdrTransfer >= 0) {
        glUniform1i(im->meshHdrTransfer,
                    atomic_load_explicit(&ctx->videoHdrTransfer, memory_order_relaxed));
    }
    // Dimmed here rather than by a quad over it: the same light as the quad
    // gives the compositor's sphere, faded smoothly whatever the runtime
    // offers, at no layer's cost
    glUniform1f(im->meshDim, immersiveDimEncodedScaleAt(im->dimLevel, immersiveDimDepth(ctx)));

    // The decoded frame's own size, which the half texel hold and the
    // footprint are measured in
    int srcW = atomic_load_explicit(&ctx->sourceVideoWidth, memory_order_relaxed);
    int srcH = atomic_load_explicit(&ctx->sourceVideoHeight, memory_order_relaxed);
    if (srcW <= 0 || srcH <= 0) {
        srcW = ctx->videoWidth > 0 ? ctx->videoWidth : 1;
        srcH = ctx->videoHeight > 0 ? ctx->videoHeight : 1;
    }

    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 16, VERTEX_DATA + 2);
    glEnableVertexAttribArray(1);

    ImmersiveComfort comfort = immersiveComfortNow(ctx);
    int stereo = im->layout != IMMERSIVE_LAYOUT_MONO;
    for (int eye = 0; eye < 2; eye++) {
        const XrView* v = &im->meshViews[eye];
        glViewport(eye * im->meshEyeW, 0, im->meshEyeW, im->meshEyeH);
        glUniform4f(im->meshTan, tanf(v->fov.angleLeft), tanf(v->fov.angleRight),
                    tanf(v->fov.angleDown), tanf(v->fov.angleUp));
        float sphere[4];
        immersiveComfortQuat(im->yaw, &comfort, eye, stereo, sphere);
        float rot[9];
        eyeToSphere(v->pose.orientation, sphere, rot);
        glUniformMatrix3fv(im->meshRot, 1, GL_FALSE, rot);
        ImmersiveRect r = immersiveEyeRect(im->layout, eye, eyeSwap);
        float hs = 0.5f / (float)srcW;
        float ht = 0.5f / (float)srcH;
        glUniform4f(im->meshEyeRect, r.s0, r.t0, r.sw, r.th);
        glUniform4f(im->meshClampRect, r.s0 + hs, r.t0 + ht, r.s0 + r.sw - hs, r.t0 + r.th - ht);
        glUniform2f(im->meshEyeTexels, r.sw * (float)srcW, r.th * (float)srcH);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    }

    gpuTimerStageEnd(ctx, GPU_STAGE_OTHER, timerSlot);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);

    XrSwapchainImageReleaseInfo release = { XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO };
    xrReleaseSwapchainImage(im->meshChain, &release);
    im->meshHasFrame = 1;
    return 1;
}

int immersiveProjectionLayer(XrCtx* ctx, XrCompositionLayerProjection* out,
                             XrCompositionLayerProjectionView views[2]) {
    XrImmersive* im = &ctx->imm;
    if (!immersiveActive(ctx) || im->path != IMMERSIVE_PATH_MESH || !im->meshHasFrame
            || im->meshChain == XR_NULL_HANDLE) {
        return 0;
    }
    memset(out, 0, sizeof(*out));
    memset(views, 0, 2 * sizeof(views[0]));
    out->type = XR_TYPE_COMPOSITION_LAYER_PROJECTION;
    // Opaque and backmost, like the compositor's sphere
    out->layerFlags = 0;
    out->space = ctx->localSpace;
    out->viewCount = 2;
    out->views = views;
    for (int eye = 0; eye < 2; eye++) {
        XrCompositionLayerProjectionView* pv = &views[eye];
        pv->type = XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW;
        pv->pose = im->meshViews[eye].pose;
        pv->fov = im->meshViews[eye].fov;
        pv->subImage.swapchain = im->meshChain;
        pv->subImage.imageRect.offset.x = eye * im->meshEyeW;
        pv->subImage.imageRect.offset.y = 0;
        pv->subImage.imageRect.extent.width = im->meshEyeW;
        pv->subImage.imageRect.extent.height = im->meshEyeH;
        pv->subImage.imageArrayIndex = 0;
    }
    return 1;
}

void immersiveDestroy(XrCtx* ctx) {
    XrImmersive* im = &ctx->imm;
    if (im->meshProgram != 0) {
        glDeleteProgram(im->meshProgram);
        im->meshProgram = 0;
    }
    if (im->fbo != 0) {
        glDeleteFramebuffers(1, &im->fbo);
        im->fbo = 0;
    }
    destroyArtSwapchain(ctx, &im->meshChain, &im->meshImages);
    im->meshImageCount = 0;
    im->meshHasFrame = 0;
}

// Java's switch, any thread: the projection (IMMERSIVE_PROJ_*) and how the
// two eyes are packed (IMMERSIVE_LAYOUT_*). Flat turns it off.
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetImmersiveMode(JNIEnv* env, jobject thiz,
                                                                    jlong handle,
                                                                    jint projection,
                                                                    jint layout) {
    (void)env;
    (void)thiz;
    XrCtx* ctx = (XrCtx*)(intptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    immersiveRequest(ctx, (int)projection, (int)layout);
}

// Java's hold on a new file's picture until its shape is known, any thread
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetPictureHold(JNIEnv* env, jobject thiz,
                                                                  jlong handle, jboolean on) {
    (void)env;
    (void)thiz;
    immersiveSetHold((XrCtx*)(intptr_t)handle, on ? 1 : 0);
}

// The palette's 兼容: our own pass for a picture round the viewer, any thread
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetImmersiveOwnPass(JNIEnv* env, jobject thiz,
                                                                       jlong handle,
                                                                       jboolean on) {
    (void)env;
    (void)thiz;
    immersiveSetOwnPass((XrCtx*)(intptr_t)handle, on ? 1 : 0);
}

// What the viewer set round the viewer for their own eyes on the palette's
// 舒适 tab, any thread (immersiveSetComfort): the panel's distance (0 for the
// default), the two eyes apart and the right one up, the picture raised and
// turned, in degrees, and the dim in percent
JNIEXPORT void JNICALL
Java_com_limelight_binding_video_XrRenderer_nativeSetImmersiveComfort(JNIEnv* env, jobject thiz,
                                                                       jlong handle,
                                                                       jfloat uiDistM,
                                                                       jfloat parallaxDeg,
                                                                       jfloat verticalDeg,
                                                                       jfloat pitchDeg,
                                                                       jfloat rollDeg,
                                                                       jint dimPct) {
    (void)env;
    (void)thiz;
    ImmersiveComfort c;
    c.parallaxDeg = (float)parallaxDeg;
    c.verticalDeg = (float)verticalDeg;
    c.pitchDeg = (float)pitchDeg;
    c.rollDeg = (float)rollDeg;
    immersiveSetComfort((XrCtx*)(intptr_t)handle, (float)uiDistM, &c, (int)dimPct);
}
