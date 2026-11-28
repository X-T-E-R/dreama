// Tuning knobs read over setprop and the frame capture they can request,
// so a headset session can be A/B tested and its warp inputs taken off
// the device for work on a desktop. Debug builds only: polling the property
// store costs syscalls on the frame loop, and a knob left set from one
// session would quietly override the panel in the next, so a release build
// compiles the polling out and only keeps the capture writers.
#include "xr_renderer.h"

#ifdef XR_DEBUG_KNOBS

// Integer valued tuning property, left alone if unset or unparseable
static void propScaled(const char* name, float* target, float scale, long maxRaw) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(name, value) <= 0 || value[0] == '\0') {
        return;
    }
    char* end = NULL;
    long v = strtol(value, &end, 10);
    if (end != value && v >= 0 && v <= maxRaw) {
        *target = v * scale;
    }
}

static void propPercent(const char* name, float* target) {
    propScaled(name, target, 0.01f, 100);
}

void propFlag(const char* name, int* target) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(name, value) <= 0 || value[0] == '\0') {
        return;
    }
    *target = value[0] != '0';
}

// Small integer mode property, left alone if unset or unparseable
static void propInt(const char* name, int* target, long maxRaw) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(name, value) <= 0 || value[0] == '\0') {
        return;
    }
    char* end = NULL;
    long v = strtol(value, &end, 10);
    if (end != value && v >= 0 && v <= maxRaw) {
        *target = (int)v;
    }
}

// The same, saying so in the log when the value moves, so the log of a
// session shows which half of an A/B each stretch of it was
static void propIntEvent(const char* name, int* target, long maxRaw, const char* label) {
    int was = *target;
    propInt(name, target, maxRaw);
    if (*target != was) {
        LOGEV("%s %d", label, *target);
    }
}

// Clamped [minRaw..maxRaw] integer property for atomic fields, logging changes.
static void propAtomicIntRangeEvent(const char* name, atomic_int* target,
                                    long minRaw, long maxRaw, const char* label) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(name, value) <= 0 || value[0] == '\0') {
        return;
    }
    char* end = NULL;
    long v = strtol(value, &end, 10);
    if (end != value && v >= minRaw && v <= maxRaw) {
        int was = atomic_load_explicit(target, memory_order_relaxed);
        if ((int)v != was) {
            atomic_store_explicit(target, (int)v, memory_order_relaxed);
            LOGEV("%s %d", label, (int)v);
        }
    }
}

static void propAtomicFlagEvent(const char* name, atomic_int* target, const char* label) {
    int cur = atomic_load_explicit(target, memory_order_relaxed);
    int was = cur;
    propFlag(name, &cur);
    if (cur != was) {
        atomic_store_explicit(target, cur, memory_order_relaxed);
        LOGEV("%s %d", label, cur);
    }
}

// Reads depth range EMA widening time constant in ms. debug.dreama.depth.rangetau
// takes precedence over legacy debug.moonlight.range_tau so the two never fight
// or emit alternating log events when both are set.
static void readRangeTauKnob(XrCtx* ctx) {
    int next = ctx->rangeTauMs;
    int hadDreama = 0;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_DEPTH_RANGE_TAU, value) > 0 && value[0] != '\0') {
        char* end = NULL;
        long v = strtol(value, &end, 10);
        if (end != value && v >= 0 && v <= DEPTH_RANGE_TAU_MAX_MS) {
            next = (int)v;
            hadDreama = 1;
        }
    }
    if (!hadDreama) {
        propInt(PROP_RANGE_TAU, &next, DEPTH_RANGE_TAU_MAX_MS);
    }
    if (next != ctx->rangeTauMs) {
        ctx->rangeTauMs = next;
        LOGEV("depth range tau ms %d", ctx->rangeTauMs);
    }
}

static void readLayerSamplingKnob(XrCtx* ctx, int logInitial) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    int next = LAYER_SAMPLING_AUTO;
    if (__system_property_get(PROP_LAYER_SAMPLING, value) > 0 && value[0] != '\0') {
        next = depthParseLayerSamplingKnob(value);
    }
    if (next != ctx->layerSamplingMode || (logInitial && ctx->layerSamplingLogged != next)) {
        ctx->layerSamplingMode = next;
        ctx->layerSamplingLogged = next;
        LOGEV("layer sampling: %s", depthLayerSamplingName(next));
    }
}

static void readWarpSepClampKnob(XrCtx* ctx) {
    int was = ctx->warpSepClampEnabled;
    propInt(PROP_WARP_SEP_CLAMP, &ctx->warpSepClampEnabled, 1);
    if (ctx->warpSepClampEnabled != was) {
        ctx->warpRedraw = 1;
        LOGEV("warp sep clamp %d", ctx->warpSepClampEnabled);
    }
}

// Reads debug.dreama.depth.autoconv (0/1). When unset, defaults to local-playback
// only (on for localMedia, off for PC streaming so the convergence slider stays
// absolute unless explicitly enabled).
static void readAutoConvKnob(XrCtx* ctx) {
    int next = depthAutoConvDefaultEnabled(ctx->localMedia);
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_DEPTH_AUTOCONV, value) > 0 && value[0] != '\0') {
        next = value[0] != '0' ? 1 : 0;
    }
    int was = atomic_load_explicit(&ctx->depthAutoConvEnabled, memory_order_relaxed);
    if (next != was) {
        atomic_store_explicit(&ctx->depthAutoConvEnabled, next, memory_order_relaxed);
        ctx->warpRedraw = 1;
        LOGEV("depth auto conv %d", next);
    }
}

// Reads debug.moonlight.edgefade (0..EDGE_FADE_MAX_PX). When unset, leaves
// edgeFadeOverride = -1 so edge fade automatically tracks auto-convergence
// (24 px when active, 8 px when off).
static void readEdgeFadeKnob(XrCtx* ctx) {
    int next = -1;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_EDGE_FADE, value) > 0 && value[0] != '\0') {
        char* end = NULL;
        long v = strtol(value, &end, 10);
        if (end != value && v >= 0 && v <= EDGE_FADE_MAX_PX) {
            next = (int)v;
        }
    }
    if (next != ctx->edgeFadeOverride) {
        ctx->edgeFadeOverride = next;
        ctx->edgeFadePx = next >= 0 ? next : EDGE_FADE_PX;
        ctx->warpRedraw = 1;
        if (next >= 0) {
            LOGEV("warp edge fade px %d", next);
        }
        else {
            LOGEV("warp edge fade px auto");
        }
    }
}

// Reads debug.dreama.depth.jbubox (0 = legacy centre tap, 1 = 4x4 box average, default 1).
static void readJbuBoxKnob(XrCtx* ctx) {
    int next = 1;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_DEPTH_JBU_BOX, value) > 0 && value[0] != '\0') {
        next = depthParseJbuBoxKnob(value, 1);
    }
    if (next != ctx->depthJbuBox) {
        ctx->depthJbuBox = next;
        ctx->warpRedraw = 1;
        LOGEV("depth jbu box %d", next);
    }
}

// Reads debug.dreama.warp.depthcubic (0 = off, 1 = last Newton step, 2 = all steps,
// unset/auto = width-based default: 2 for <=1920 wide, 1 above). Takes precedence
// over legacy debug.moonlight.depthcubic (0 = off, 1 = all steps).
static void readDepthCubicKnob(XrCtx* ctx) {
    int next = -1;
    int hadDreama = 0;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_WARP_DEPTH_CUBIC, value) > 0 && value[0] != '\0') {
        next = depthParseDepthCubicKnob(value);
        hadDreama = 1;
    }
    if (!hadDreama) {
        value[0] = '\0';
        if (__system_property_get(PROP_DEPTH_CUBIC, value) > 0 && value[0] != '\0') {
            int legacy = depthParseDepthCubicKnob(value);
            if (legacy == DEPTH_CUBIC_OFF) {
                next = DEPTH_CUBIC_OFF;
            }
            else if (legacy == DEPTH_CUBIC_LAST || legacy == DEPTH_CUBIC_ALL) {
                next = DEPTH_CUBIC_ALL;
            }
        }
    }
    if (next != ctx->depthCubicOverride) {
        ctx->depthCubicOverride = next;
        ctx->warpRedraw = 1;
        if (next >= 0) {
            LOGEV("warp depth cubic %d", next);
        }
        else {
            LOGEV("warp depth cubic auto (%d)",
                  depthWarpDepthCubicEffective(next, ctx->videoWidth));
        }
    }
}

// Reads debug.moonlight.convergence (0..100). When set, forces a fixed
// convergence value (auto-convergence off) without clobbering the user setting.
static void readConvergenceOverrideKnob(XrCtx* ctx) {
    float next = -1.0f;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_CONVERGENCE, value) > 0 && value[0] != '\0') {
        char* end = NULL;
        long v = strtol(value, &end, 10);
        if (end != value && v >= 0 && v <= 100) {
            next = v * 0.01f;
        }
    }
    if (fabsf(next - ctx->convergenceOverride) > 1e-5f) {
        ctx->convergenceOverride = next;
        storeAtomicFloat(&ctx->convergenceOverrideBits, next, memory_order_relaxed);
        ctx->warpRedraw = 1;
        if (next >= 0.0f) {
            LOGEV("convergence override %.2f (auto off)", next);
        }
        else {
            LOGEV("convergence override cleared");
        }
    }
}

// Milliseconds a panel's fade takes, 0 for the shipped length
static void readFadeKnob(XrCtx* ctx) {
    int ms = ctx->fadeKnobMs;
    propInt(PROP_FADE_MS, &ms, FADE_KNOB_MAX_MS);
    if (ms != ctx->fadeKnobMs) {
        ctx->fadeKnobMs = ms;
        ctx->fadeNs = ms > 0 ? ms * 1000000LL : FADE_NS;
        LOGEV("fade knob %d ms", ms);
    }
}

// Live hand-palette mount tuning: "bottomY_cm,bottomZ_cm,tilt_deg,size_scale[,x_cm]".
// Uses __system_property_get on the render thread at <= 1 Hz: on Android Bionic this
// reads lock-free from the mmap'd prop_area into a stack buffer (allocation-free, ~1-3 us).
static void readPaletteMountKnob(XrCtx* ctx, int64_t now) {
    ctx->paletteMountPollNs = now;
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_PALETTE_MOUNT, value) <= 0) {
        value[0] = '\0';
    }
    if (ctx->paletteMountInitDone && strcmp(value, ctx->lastPaletteMountProp) == 0) {
        return;
    }
    int firstCheck = !ctx->paletteMountInitDone;
    ctx->paletteMountInitDone = 1;
    strncpy(ctx->lastPaletteMountProp, value, sizeof(ctx->lastPaletteMountProp) - 1);
    ctx->lastPaletteMountProp[sizeof(ctx->lastPaletteMountProp) - 1] = '\0';

    PaletteMountParams params;
    int custom = paletteParseMountParams(value, &params);
    paletteSetMountParams(&ctx->palette, params);
    if (!firstCheck || value[0] != '\0') {
        ctx->gripInAimLogPending = 1;
        LOGEV("depth3d: palette mount = y=%.2fcm z=%.2fcm tilt=%.1fdeg scale=%.2f x=%.2fcm%s",
              params.bottomYCm, params.bottomZCm, params.tiltDeg,
              params.sizeScale, params.xCm,
              custom ? "" : " (default)");
    }
}

// The knobs the session acts on as it starts, read once before it does
void readStartKnobs(XrCtx* ctx) {
    // Before the first frame, so the splash fades at the length asked for
    readFadeKnob(ctx);
    readPaletteMountKnob(ctx, nowNs());
    propInt(PROP_REFRESH, &ctx->refreshKnob, RATE_KNOB_MAX);
    if (ctx->refreshKnob > 0) {
        LOGEV("refresh knob %d Hz", ctx->refreshKnob);
    }
    int perf = ctx->perfLevel;
    propInt(PROP_PERF_LEVEL, &ctx->perfLevel, PERF_LEVEL_BOOST);
    if (ctx->perfLevel != perf) {
        LOGEV("performance level knob %d", ctx->perfLevel);
    }
    propFlag(PROP_DEPTH_CROP, &ctx->depthCropEnabled);
    {
        int gpuPost = atomic_load_explicit(&ctx->depthGpuPostEnabled, memory_order_relaxed);
        int was = gpuPost;
        propFlag(PROP_DEPTH_GPU_POST, &gpuPost);
        if (gpuPost != was) {
            atomic_store_explicit(&ctx->depthGpuPostEnabled, gpuPost, memory_order_relaxed);
            LOGEV("depth gpu post %d", gpuPost);
        }
    }
    {
        char av[PROP_VALUE_MAX];
        av[0] = '\0';
        int ov = -1;
        if (__system_property_get(PROP_DEPTH_ALIGNED, av) > 0 && av[0] != '\0') {
            ov = av[0] != '0' ? 1 : 0;
        }
        int was = atomic_load_explicit(&ctx->depthAlignedOverride, memory_order_relaxed);
        if (ov != was) {
            atomic_store_explicit(&ctx->depthAlignedOverride, ov, memory_order_relaxed);
            LOGEV("depth aligned override %d", ov);
        }
    }
    propIntEvent(PROP_DEPTH_TAU_ALIGNED, &ctx->depthTauAlignedMs, DEPTH_TAU_MAX_MS,
                 "depth aligned tau ms");
    propAtomicIntRangeEvent(PROP_DEPTH_GAMMA, &ctx->depthGammaPct,
                            DEPTH_GAMMA_MIN_PCT, DEPTH_GAMMA_MAX_PCT, "depth gamma pct");
    readRangeTauKnob(ctx);
    propAtomicFlagEvent(PROP_DEPTH_LOGO_MASK, &ctx->depthLogoMaskEnabled, "depth logo mask");
    propAtomicFlagEvent(PROP_DEPTH_CONE, &ctx->depthConeEnabled, "depth cone");
    readAutoConvKnob(ctx);
    readEdgeFadeKnob(ctx);
    readJbuBoxKnob(ctx);
    readDepthCubicKnob(ctx);
    propIntEvent(PROP_WARP_CUBIC, &ctx->warpCubic, 1, "warp cubic colour");
    readWarpSepClampKnob(ctx);
    propIntEvent(PROP_DM_PROJ, &ctx->dmProjEnabled, 1, "danmaku proj");
    propIntEvent(PROP_DM_PROJMIP, &ctx->dmProjMipEnabled, 1, "danmaku proj mip");
    readLayerSamplingKnob(ctx, 1);
    readConvergenceOverrideKnob(ctx);
    char fail[PROP_VALUE_MAX];
    fail[0] = '\0';
    if (__system_property_get(PROP_START_FAIL, fail) > 0 && strcmp(fail, "exit") == 0) {
        ctx->exitKnob = 1;
        LOGEV("exit knob: the session will be asked to end %lld s after it is focused",
              EXIT_KNOB_DELAY_NS / 1000000000LL);
    }
}

// Whether the start is to fail for real at this step, which the step then
// brings about with a request the runtime has to refuse
int startFailKnob(const char* step) {
    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(PROP_START_FAIL, value) <= 0 || strcmp(value, step) != 0) {
        return 0;
    }
    LOGEV("start fail knob: %s will fail", step);
    return 1;
}

// Fires once each time the property is set to a value it has not seen. The
// value becomes the filename tag, so setprop 1, 2, 3 gives three captures.
void pollCaptureRequest(XrCtx* ctx) {
    if (++ctx->capturePollCounter < CAPTURE_POLL_FRAMES) {
        return;
    }
    ctx->capturePollCounter = 0;

    // Hz, 0 for the stream's rate and the frame budget
    int refresh = ctx->refreshKnob;
    propInt(PROP_REFRESH, &refresh, RATE_KNOB_MAX);
    if (refresh != ctx->refreshKnob) {
        setRefreshKnob(ctx, refresh);
    }
    // Maps a second, 0 for the setting
    int depthRate = ctx->depthRateKnob;
    propInt(PROP_DEPTH_RATE, &depthRate, DEPTH_RATE_MAX);
    if (depthRate != ctx->depthRateKnob) {
        ctx->depthRateKnob = depthRate;
        setDepthRate(ctx, depthRate > 0 ? depthRate : ctx->depthRateSetting,
                     depthRate > 0 ? "depth rate knob" : "knob cleared, back to the setting");
    }
    // 0 none, 1 sustained high, 2 boost
    int perf = ctx->perfLevel;
    propInt(PROP_PERF_LEVEL, &perf, PERF_LEVEL_BOOST);
    if (perf != ctx->perfLevel) {
        setPerfLevel(ctx, perf);
    }

    readFadeKnob(ctx);
    // Milliseconds, 0 for none. The stage thread reads them at its next map.
    propIntEvent(PROP_DEPTH_TAU, &ctx->depthTauMs, DEPTH_TAU_MAX_MS, "depth tau ms");
    readRangeTauKnob(ctx);
    propAtomicIntRangeEvent(PROP_DEPTH_GAMMA, &ctx->depthGammaPct,
                            DEPTH_GAMMA_MIN_PCT, DEPTH_GAMMA_MAX_PCT, "depth gamma pct");
    propAtomicFlagEvent(PROP_DEPTH_LOGO_MASK, &ctx->depthLogoMaskEnabled, "depth logo mask");
    propAtomicFlagEvent(PROP_DEPTH_CONE, &ctx->depthConeEnabled, "depth cone");
    readAutoConvKnob(ctx);
    readEdgeFadeKnob(ctx);
    readJbuBoxKnob(ctx);
    readDepthCubicKnob(ctx);
    propIntEvent(PROP_WARP_CUBIC, &ctx->warpCubic, 1, "warp cubic colour");
    readWarpSepClampKnob(ctx);
    propIntEvent(PROP_DM_PROJ, &ctx->dmProjEnabled, 1, "danmaku proj");
    propIntEvent(PROP_DM_PROJMIP, &ctx->dmProjMipEnabled, 1, "danmaku proj mip");
    readLayerSamplingKnob(ctx, 1);
    readConvergenceOverrideKnob(ctx);
    // 0 off, 1 on, 2 on with a line per capture
    propIntEvent(PROP_DEPTH_CUT, &ctx->depthCutLevel, 2, "depth cut level");
    // The warp's edge fixes, pixels for the fade
    propIntEvent(PROP_SRC_INSET, &ctx->srcInsetOn, 1, "warp source inset");
    propIntEvent(PROP_SEAM_INSET, &ctx->seamInset, 1, "eye seam inset");
    propPercent(PROP_UPSAMPLE_SIGMA, &ctx->upsampleSigmaR);
    propPercent(PROP_DEPTH_SHARP, &ctx->depthSharp);
    propFlag(PROP_OVERLAY, &ctx->overlayVisible);
    propFlag(PROP_UPSAMPLE, &ctx->upsampleEnabled);
    propFlag(PROP_OCCLUSION, &ctx->occlusionEnabled);
    // Same tenths of a percent of frame width the preference uses
    propScaled(PROP_SEPARATION, &ctx->separationOverride, 0.001f, 50);
    // Tenths of a metre, the same units the preferences use
    propScaled(PROP_DISTANCE, &ctx->distanceOverride, 0.1f, 80);
    propScaled(PROP_SCREEN, &ctx->screenOverride, 0.1f, 120);
    propPercent(PROP_DEPTH_GLOBAL, &ctx->depthGlobal);
    propScaled(PROP_DEPTH_LOCAL, &ctx->depthLocal, 0.01f, 400);
    // Tenths of a Hz, and half units of speed sensitivity
    propScaled(PROP_POINTER_CUTOFF, &ctx->pointerMinCutoff, 0.1f, 200);
    propScaled(PROP_POINTER_BETA, &ctx->pointerBeta, 0.5f, 100);
    propScaled(PROP_AIM_CUTOFF, &ctx->aimMinCutoff, 0.1f, 200);
    propScaled(PROP_AIM_BETA, &ctx->aimBeta, 0.5f, 100);
    // Millimetres
    propScaled(PROP_BEAM_WIDTH, &ctx->beamWidth, 0.001f, 100);
    // Tenths of a second
    propScaled(PROP_POINTER_WAKE, &ctx->pointerWake, 0.1f, 100);
    propScaled(PROP_POINTER_SLEEP, &ctx->pointerSleep, 0.1f, 600);
    // 0 off, 1 normal, 2 quality, both of them
    propInt(PROP_SHARPEN, &ctx->sharpenMode, 2);
    propInt(PROP_SUPERSAMPLE, &ctx->supersampleMode, 2);
    // 0 forces the glow off, 1 to 100 forces it on at that intensity, and
    // unset leaves the panel in charge. Same trap as the rest of these: one
    // left set from an earlier session quietly overrides the panel.
    propInt(PROP_AMBILIGHT, &ctx->ambiOverride, 100);
    propPercent(PROP_AMBI_SMOOTH, &ctx->ambiSmooth);
    // 0 samples the whole frame, black bars and all, and 1 or unset crops the
    // sample to the picture inside them. Same trap again: one left at 0 from an
    // earlier session quietly turns the detection off.
    propFlag(PROP_LETTERBOX, &ctx->ambiBarDetect);
    propFlag(PROP_DEPTH_CROP, &ctx->depthCropEnabled);
    {
        int gpuPost = atomic_load_explicit(&ctx->depthGpuPostEnabled, memory_order_relaxed);
        int was = gpuPost;
        propFlag(PROP_DEPTH_GPU_POST, &gpuPost);
        if (gpuPost != was) {
            atomic_store_explicit(&ctx->depthGpuPostEnabled, gpuPost, memory_order_relaxed);
            LOGEV("depth gpu post %d", gpuPost);
        }
    }
    {
        char av[PROP_VALUE_MAX];
        av[0] = '\0';
        int ov = -1;
        if (__system_property_get(PROP_DEPTH_ALIGNED, av) > 0 && av[0] != '\0') {
            ov = av[0] != '0' ? 1 : 0;
        }
        int was = atomic_load_explicit(&ctx->depthAlignedOverride, memory_order_relaxed);
        if (ov != was) {
            atomic_store_explicit(&ctx->depthAlignedOverride, ov, memory_order_relaxed);
            LOGEV("depth aligned override %d", ov);
        }
    }
    propIntEvent(PROP_DEPTH_TAU_ALIGNED, &ctx->depthTauAlignedMs, DEPTH_TAU_MAX_MS,
                 "depth aligned tau ms");
    // 1 lifts the glow to a steady luma and rolls a dark edge off, as shipped,
    // 0 draws it straight from the sample. Said in the log when it moves.
    propIntEvent(PROP_GLOW_NORM, &ctx->glowNorm, 1, "glow normalisation");
    // 0 forces the room off, a room's style forces that room (1 the home
    // theater, 2 the grand cinema, 3 synthwave), and unset leaves the picker
    // in charge. A room only comes up if it is the one resident, which is the
    // one last picked: any other leaves the void in its place.
    propInt(PROP_ROOM, &ctx->roomOverride, ROOM_STYLE_LAST);
    // Percent, both of them, and 0 hands the value back to the room. The scale
    // reaches the baked rooms only, and moving it rebuilds the geometry, so it
    // is not a knob to sit on a slider.
    propScaled(PROP_ROOM_SCALE, &ctx->roomScaleOverride, 0.01f, 400);
    propScaled(PROP_ROOM_DIM, &ctx->roomDimOverride, 0.01f, 200);

    int64_t now = nowNs();
    if (!ctx->paletteMountInitDone || (now - ctx->paletteMountPollNs) >= PALETTE_MOUNT_POLL_NS) {
        readPaletteMountKnob(ctx, now);
    }

    if (ctx->captureDir[0] == '\0') {
        return;
    }

    char value[PROP_VALUE_MAX];
    value[0] = '\0';
    if (__system_property_get(CAPTURE_PROP, value) <= 0 || value[0] == '\0') {
        return;
    }
    if (strcmp(value, ctx->lastCaptureTag) == 0) {
        return;
    }
    strncpy(ctx->lastCaptureTag, value, sizeof(ctx->lastCaptureTag) - 1);
    strncpy(ctx->captureTag, value, sizeof(ctx->captureTag) - 1);
    ctx->captureRequested = 1;
    LOGI("capture: request %s", ctx->captureTag);
}

#else

// A release build reads no properties at all. Every knob keeps the value the
// panel or the preferences gave it, and a capture can only be taken from a
// debug build.
void readStartKnobs(XrCtx* ctx) {
    (void)ctx;
}

int startFailKnob(const char* step) {
    (void)step;
    return 0;
}

void propFlag(const char* name, int* target) {
    (void)name;
    (void)target;
}

void pollCaptureRequest(XrCtx* ctx) {
    (void)ctx;
}

#endif

void writeCapture(XrCtx* ctx, const char* what, const void* data, size_t bytes) {
    if (data == NULL) {
        return;
    }
    char path[512];
    snprintf(path, sizeof(path), "%s/cap_%s_%s.raw", ctx->captureDir, ctx->captureTag, what);
    FILE* f = fopen(path, "wb");
    if (f == NULL) {
        LOGE("capture: cannot write %s", path);
        return;
    }
    size_t written = fwrite(data, 1, bytes, f);
    fclose(f);
    LOGI("capture: %s %zu bytes", path, written);
}

// Reads back the depth texture the warp actually sampled this frame, so the
// captured warp can be reproduced exactly rather than approximately. Depth is
// the alpha channel, the rgb alongside it is the guide. The caller has already
// waited on whichever fence guards depthTex (both unaligned and aligned paths).
void writeCaptureDepthTexture(XrCtx* ctx, GLuint depthTex, DepthCropRect crop) {
    if (depthTex == 0) {
        return;
    }
    const int w = ctx->depthTexW;
    const int h = ctx->depthTexH;
    const int count = w * h;
    unsigned char* rgba = malloc((size_t)count * 4);
    unsigned char* red = malloc((size_t)count);
    if (rgba == NULL || red == NULL) {
        free(rgba);
        free(red);
        return;
    }

    GLuint fbo = 0;
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D,
                           depthTex, 0);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) {
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rgba);
        for (int i = 0; i < count; i++) {
            red[i] = rgba[i * 4 + 3];
        }
        writeCapture(ctx, "depthtex", red, (size_t)count);
        writeCapture(ctx, "guidetex", rgba, (size_t)count * 4);
        // The map's size, since it is no longer always square, then the active
        // picture rectangle it covers. tools/warp_lab.py reads this to shape
        // the other files.
        if (!ctx->localMedia || crop.w <= 1e-4f || crop.h <= 1e-4f) {
            crop = depthCropFull();
        }
        float shape[6] = { (float)w, (float)h, crop.x0, crop.y0, crop.w, crop.h };
        writeCapture(ctx, "depthrect", shape, sizeof(shape));
    }
    else {
        LOGW("capture: depth texture not readable");
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDeleteFramebuffers(1, &fbo);
    free(rgba);
    free(red);
}
