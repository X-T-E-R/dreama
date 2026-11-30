#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "xr_depthalign.h"

void depthAlignComputePlan(float contentFps, float playbackSpeed,
                           int* outInferEvery, int64_t* outDelayNs) {
    float fps = (isfinite(contentFps) && contentFps >= 5.0f && contentFps <= 240.0f)
            ? contentFps : 30.0f;
    float spd = (isfinite(playbackSpeed) && playbackSpeed >= 0.25f && playbackSpeed <= 4.0f)
            ? playbackSpeed : 1.0f;
    float effFps = fps * spd;

    int inferEvery = effFps > 35.0f ? 2 : 1;
    int64_t framePeriodNs = (int64_t)llround(1e9 / (double)effFps);
    int64_t delayNs;
    if (inferEvery == 1) {
        // Target 2-3 frames at 24/30 fps, strictly bounded <= 120 ms:
        // 24 fps -> 2 frames (~83.3 ms), 25 fps -> 3 frames (120 ms),
        // 30 fps -> 3 frames (100 ms).
        int frames = (int)(DEPTH_ALIGN_MAX_DELAY_NS / (framePeriodNs > 0 ? framePeriodNs : 1));
        if (frames < 2) frames = 2;
        if (frames > 3) frames = 3;
        delayNs = (int64_t)frames * framePeriodNs;
    }
    else {
        // 50/60 fps: alternate frames (25/30 maps/s) with ~100 ms buffer so
        // both neighbouring inferred maps (N-1 and N+1) are ready before N displays.
        int frames = (int)llround(0.100 * (double)effFps);
        if (frames < 4) frames = 4;
        if (frames > 6) frames = 6;
        delayNs = (int64_t)frames * framePeriodNs;
    }
    if (delayNs > DEPTH_ALIGN_MAX_DELAY_NS) {
        delayNs = DEPTH_ALIGN_MAX_DELAY_NS;
    }
    if (delayNs < DEPTH_ALIGN_MIN_DELAY_NS) {
        delayNs = DEPTH_ALIGN_MIN_DELAY_NS;
    }
    if (outInferEvery != NULL) *outInferEvery = inferEvery;
    if (outDelayNs != NULL) *outDelayNs = delayNs;
}

size_t depthAlignRingVramBytes(int ringW, int ringH, int depthW, int depthH, int slots) {
    if (ringW <= 0 || ringH <= 0 || depthW <= 0 || depthH <= 0 || slots <= 0) {
        return 0;
    }
    size_t colorBytes = (size_t)ringW * (size_t)ringH * 4u * (size_t)slots;
    // slots per-slot depth textures + 1 blended scratch depth texture (all RGBA8)
    size_t depthBytes = (size_t)depthW * (size_t)depthH * 4u * (size_t)(slots + 1);
    return colorBytes + depthBytes;
}

int depthAlignPlanRingMemory(int displayW, int displayH, int depthW, int depthH,
                             float contentFps, float playbackSpeed,
                             int* outW, int* outH, int* outSlots, size_t* outBytes) {
    int w = displayW > 0 ? displayW : 1920;
    int h = displayH > 0 ? displayH : 1080;
    int dw = depthW > 0 ? depthW : 512;
    int dh = depthH > 0 ? depthH : 288;
    float fps = (isfinite(contentFps) && contentFps >= 5.0f && contentFps <= 240.0f)
            ? contentFps : 30.0f;
    float spd = (isfinite(playbackSpeed) && playbackSpeed >= 0.25f && playbackSpeed <= 4.0f)
            ? playbackSpeed : 1.0f;
    int minNeeded = (fps * spd > 35.0f) ? DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS : DEPTH_ALIGN_MIN_SLOTS;

    size_t slotBytes = (size_t)w * (size_t)h * 4u + (size_t)dw * (size_t)dh * 4u;
    size_t fixedBytes = (size_t)dw * (size_t)dh * 4u;
    int fitSlots = 0;
    if (slotBytes > 0 && DEPTH_ALIGN_VRAM_BUDGET_BYTES > fixedBytes) {
        size_t n = (DEPTH_ALIGN_VRAM_BUDGET_BYTES - fixedBytes) / slotBytes;
        fitSlots = n > DEPTH_ALIGN_RING_SLOTS ? DEPTH_ALIGN_RING_SLOTS : (int)n;
    }

    if (outW != NULL) *outW = w;
    if (outH != NULL) *outH = h;
    if (fitSlots < minNeeded) {
        if (outSlots != NULL) *outSlots = 0;
        if (outBytes != NULL) *outBytes = depthAlignRingVramBytes(w, h, dw, dh, minNeeded);
        return 0;
    }
    if (outSlots != NULL) *outSlots = fitSlots;
    if (outBytes != NULL) *outBytes = depthAlignRingVramBytes(w, h, dw, dh, fitSlots);
    return 1;
}

static int activeCap(const DepthAlignRing* r) {
    if (r == NULL) return DEPTH_ALIGN_RING_SLOTS;
    if (r->ringCapacity < DEPTH_ALIGN_MIN_SLOTS) return DEPTH_ALIGN_MIN_SLOTS;
    if (r->ringCapacity > DEPTH_ALIGN_RING_SLOTS) return DEPTH_ALIGN_RING_SLOTS;
    return r->ringCapacity;
}

static int hasUnpresentedSlots(const DepthAlignRing* r) {
    int cap = activeCap(r);
    for (int i = 0; i < cap; i++) {
        if (r->slots[i].occupied && !r->slots[i].presented) {
            return 1;
        }
    }
    return 0;
}

int depthAlignActiveTauMs(int alignedActive, int unalignedTauMs, int alignedTauMs) {
    int tau = alignedActive ? alignedTauMs : unalignedTauMs;
    return tau < 0 ? 0 : tau;
}

int depthAlignWanted(const DepthAlignRing* r) {
    if (r != NULL && r->liveGated) {
        return r->eligible && r->stereoActive && r->gatingOn;
    }
    if (r == NULL || !r->eligible || r->isLive || !r->stereoActive) {
        return 0;
    }
    if (r->debugOverride >= 0) {
        return r->debugOverride != 0;
    }
    return r->settingEnabled != 0;
}

int depthAlignActive(const DepthAlignRing* r) {
    return depthAlignWanted(r) && !r->degraded;
}

int depthAlignUseRing(const DepthAlignRing* r) {
    if (r == NULL || !r->eligible || (r->isLive && !r->liveGated)) {
        return 0;
    }
    if (depthAlignActive(r)) {
        return 1;
    }
    return r->appliedDelayNs > 0 || hasUnpresentedSlots(r);
}

int64_t depthAlignLeadMediaUs(const DepthAlignRing* r) {
    if (r == NULL || !depthAlignUseRing(r) || r->paused || r->appliedDelayNs <= 0) {
        return 0;
    }
    float spd = (isfinite(r->playbackSpeed) && r->playbackSpeed > 0.0f) ? r->playbackSpeed : 1.0f;
    return (int64_t)llround(((double)r->appliedDelayNs / 1000.0) * (double)spd);
}

static void refreshSchedule(DepthAlignRing* r) {
    depthAlignComputePlan(r->contentFps, r->playbackSpeed, &r->inferEvery, &r->targetDelayNs);
    // Respect reduced ring capacity (e.g. 4 slots for 5K) by keeping buffered
    // frames <= ringCapacity - 2 (1 presented + 1 incoming write slot).
    int cap = activeCap(r);
    int maxBuffered = cap - 2;
    if (maxBuffered < 2) maxBuffered = 2;
    float effFps = r->contentFps * r->playbackSpeed;
    if (isfinite(effFps) && effFps >= 5.0f) {
        int64_t frameNs = (int64_t)llround(1e9 / (double)effFps);
        int64_t capDelayNs = (int64_t)maxBuffered * frameNs;
        if (capDelayNs < r->targetDelayNs) {
            r->targetDelayNs = capDelayNs;
        }
    }
    // Live gated mode holds each frame only until its own depth is READY: no fixed delay.
    r->desiredDelayNs = (depthAlignActive(r) && !r->liveGated) ? r->targetDelayNs : 0;
}

void depthAlignSetCapacity(DepthAlignRing* r, int slots) {
    if (r == NULL) return;
    if (slots < DEPTH_ALIGN_MIN_SLOTS) slots = DEPTH_ALIGN_MIN_SLOTS;
    if (slots > DEPTH_ALIGN_RING_SLOTS) slots = DEPTH_ALIGN_RING_SLOTS;
    r->ringCapacity = slots;
    refreshSchedule(r);
}

int64_t depthAlignStepRamp(DepthAlignRing* r, int64_t nowNs) {
    if (r == NULL) return 0;
    if (!r->eligible || r->isLive) {
        r->desiredDelayNs = 0;
        r->appliedDelayNs = 0;
        r->lastRampNs = nowNs;
        return 0;
    }
    if (r->paused) {
        r->lastRampNs = nowNs;
        return r->appliedDelayNs;
    }
    int64_t dtNs = (r->lastRampNs > 0 && nowNs > r->lastRampNs)
            ? (nowNs - r->lastRampNs) : 11111111LL;
    if (dtNs < 1000000LL) dtNs = 1000000LL;
    if (dtNs > 50000000LL) dtNs = 50000000LL;
    r->lastRampNs = nowNs;

    // Rate ~100 ms/s (1 s for 100 ms), strictly capped at <= 1 ms per frame.
    int64_t step = dtNs / DEPTH_ALIGN_RAMP_DIVISOR;
    if (step < 1) step = 1;
    if (step > DEPTH_ALIGN_RAMP_MAX_STEP_NS) step = DEPTH_ALIGN_RAMP_MAX_STEP_NS;

    if (r->appliedDelayNs < r->desiredDelayNs) {
        r->appliedDelayNs += step;
        if (r->appliedDelayNs > r->desiredDelayNs) {
            r->appliedDelayNs = r->desiredDelayNs;
        }
    }
    else if (r->appliedDelayNs > r->desiredDelayNs) {
        r->appliedDelayNs -= step;
        if (r->appliedDelayNs < r->desiredDelayNs) {
            r->appliedDelayNs = r->desiredDelayNs;
        }
    }
    return r->appliedDelayNs;
}

static void resetPhaseLock(DepthAlignRing* r) {
    if (r == NULL) {
        return;
    }
    r->phaseLocked = 0;
    r->phaseGridNs = 0;
    r->phaseLastSeq = 0;
    r->phaseLastPtsUs = -1;
    r->phaseErrEmaNs = 0.0;
    r->phaseErrValid = 0;
    r->phaseDriftStreak = 0;
    r->phaseDriftSign = 0;
}

void depthAlignInit(DepthAlignRing* r) {
    memset(r, 0, sizeof(*r));
    r->settingEnabled = 1;
    r->debugOverride = -1;
    r->contentFps = 30.0f;
    r->playbackSpeed = 1.0f;
    r->ringCapacity = DEPTH_ALIGN_RING_SLOTS;
    r->presentedSlot = -1;
    r->lastReadyDepthSlot = -1;
    r->gatingOn = 1;
    resetPhaseLock(r);
    refreshSchedule(r);
}

void depthAlignReset(DepthAlignRing* r) {
    if (r == NULL) {
        return;
    }
    memset(r->slots, 0, sizeof(r->slots));
    r->writeSlot = 0;
    r->presentedSlot = -1;
    r->lastReadyDepthSlot = -1;
    r->lastReadyDepthSeq = 0;
    r->consecutiveLate = 0;
    r->consecutiveOnTime = 0;
    r->seekPreviewPending = 1;
    resetPhaseLock(r);
    if (!depthAlignActive(r)) {
        r->appliedDelayNs = 0;
    }
    // Keep nextFrameSeq monotonic so in-flight depth uploads from before a seek
    // can never match new slots even if they land on the same ring index.
    r->nextFrameSeq += DEPTH_ALIGN_RING_SLOTS;
}

void depthAlignConfigure(DepthAlignRing* r, int eligible, int settingEnabled,
                         int debugOverride, int stereoActive, int isLive,
                         float contentFps, float playbackSpeed) {
    if (r == NULL) {
        return;
    }
    int prevEligible = r->eligible;
    int prevLive = r->isLive;
    float prevFps = r->contentFps;
    float prevSpeed = r->playbackSpeed;
    r->eligible = eligible ? 1 : 0;
    r->settingEnabled = settingEnabled ? 1 : 0;
    r->debugOverride = debugOverride < 0 ? -1 : (debugOverride ? 1 : 0);
    r->stereoActive = stereoActive ? 1 : 0;
    r->isLive = isLive ? 1 : 0;
    if (isfinite(contentFps) && contentFps >= 5.0f && contentFps <= 240.0f) {
        r->contentFps = contentFps;
    }
    if (isfinite(playbackSpeed) && playbackSpeed >= 0.25f && playbackSpeed <= 4.0f) {
        r->playbackSpeed = playbackSpeed;
    }
    if (fabsf(r->contentFps - prevFps) > 0.01f
            || fabsf(r->playbackSpeed - prevSpeed) > 0.01f) {
        resetPhaseLock(r);
    }
    if (!depthAlignWanted(r)) {
        r->degraded = 0;
        r->consecutiveLate = 0;
        r->consecutiveOnTime = 0;
    }
    refreshSchedule(r);
    // Hard-reset only on eligibility/live loss; 3D on/off and degrade transitions
    // ramp appliedDelayNs smoothly via depthAlignStepRamp so playback never skips.
    if (!r->eligible || (r->isLive && !r->liveGated)) {
        r->appliedDelayNs = 0;
        if (prevEligible != r->eligible || prevLive != r->isLive) {
            depthAlignReset(r);
        }
    }
}

void depthAlignSetPaused(DepthAlignRing* r, int paused, int64_t nowNs) {
    if (r == NULL) {
        return;
    }
    int p = paused ? 1 : 0;
    if (p == r->paused) {
        return;
    }
    r->paused = p;
    resetPhaseLock(r);
    if (p) {
        r->pauseStartedNs = nowNs;
    }
    else if (r->pauseStartedNs > 0 && nowNs > r->pauseStartedNs) {
        int64_t deltaNs = nowNs - r->pauseStartedNs;
        int cap = activeCap(r);
        for (int i = 0; i < cap; i++) {
            if (r->slots[i].occupied && !r->slots[i].presented) {
                r->slots[i].targetPresentNs += deltaNs;
            }
        }
        r->pauseStartedNs = 0;
    }
}

void depthAlignNoteInferenceNs(DepthAlignRing* r, int64_t inferNs, int64_t nowNs) {
    if (r == NULL || inferNs <= 0) {
        return;
    }
    if (r->lastInferDurationNs == 0) {
        r->lastInferDurationNs = inferNs;
    }
    else {
        r->lastInferDurationNs = (r->lastInferDurationNs * 3 + inferNs) / 4;
    }
    if (r->degraded && depthAlignWanted(r)
            && nowNs - r->degradedSinceNs >= DEPTH_ALIGN_RECOVER_COOLDOWN_NS
            && r->lastInferDurationNs <= (r->targetDelayNs * 65) / 100) {
        r->degraded = 0;
        r->consecutiveLate = 0;
        r->consecutiveOnTime = 0;
        refreshSchedule(r);
        // Do NOT hard-reset or jump appliedDelayNs: depthAlignStepRamp ramps it back up smoothly.
    }
}

static int chooseWriteSlot(const DepthAlignRing* r) {
    int cap = activeCap(r);
    // Choose a free slot first; if full, recycle the oldest slot that is NOT
    // currently presented on screen.
    int chosen = -1;
    for (int k = 0; k < cap; k++) {
        int idx = (r->writeSlot + k) % cap;
        if (idx == r->presentedSlot) {
            continue;
        }
        if (!r->slots[idx].occupied || r->slots[idx].presented) {
            chosen = idx;
            break;
        }
    }
    if (chosen < 0) {
        uint64_t oldestSeq = UINT64_MAX;
        for (int idx = 0; idx < cap; idx++) {
            if (idx == r->presentedSlot) {
                continue;
            }
            if (r->slots[idx].frameSeq < oldestSeq) {
                oldestSeq = r->slots[idx].frameSeq;
                chosen = idx;
            }
        }
    }
    if (chosen < 0) {
        chosen = 0;
    }
    return chosen;
}

int depthAlignPushFrame(DepthAlignRing* r, int64_t mediaPtsUs, int64_t nowNs,
                        uint64_t* outFrameSeq, int* outNeedsDepth) {
    if (r == NULL) {
        return -1;
    }
    int cap = activeCap(r);
    int chosen = chooseWriteSlot(r);

    uint64_t seq = ++r->nextFrameSeq;
    int needsDepth = depthAlignActive(r)
            && ((r->inferEvery <= 1) || ((seq % (uint64_t)r->inferEvery) == 0)
                || r->seekPreviewPending);

    DepthAlignSlot* s = &r->slots[chosen];
    s->occupied = 1;
    s->frameSeq = seq;
    s->mediaPtsUs = mediaPtsUs;
    s->arrivalNs = nowNs;
    s->targetPresentNs = nowNs + r->appliedDelayNs;
    s->needsDepth = needsDepth;
    s->depthState = needsDepth ? DEPTH_ALIGN_DEPTH_PENDING : DEPTH_ALIGN_DEPTH_NONE;
    s->isSceneCut = 0;
    s->presented = 0;
    s->readyNs = 0;

    if (chosen == r->lastReadyDepthSlot) {
        r->lastReadyDepthSlot = -1;
        r->lastReadyDepthSeq = 0;
    }

    r->writeSlot = (chosen + 1) % cap;
    if (outFrameSeq != NULL) *outFrameSeq = seq;
    if (outNeedsDepth != NULL) *outNeedsDepth = needsDepth;
    return chosen;
}

void depthAlignMarkDepthReady(DepthAlignRing* r, int slot, uint64_t frameSeq, int isSceneCut) {
    if (r == NULL || slot < 0 || slot >= activeCap(r)) {
        return;
    }
    DepthAlignSlot* s = &r->slots[slot];
    if (!s->occupied || s->frameSeq != frameSeq) {
        return;
    }
    s->depthState = DEPTH_ALIGN_DEPTH_READY;
    s->isSceneCut = isSceneCut ? 1 : 0;
    if (isSceneCut) {
        r->stats.windowCuts++;
    }
    if (r->lastReadyDepthSlot < 0 || frameSeq >= r->lastReadyDepthSeq) {
        r->lastReadyDepthSlot = slot;
        r->lastReadyDepthSeq = frameSeq;
    }
}

void depthAlignMarkDepthSkipped(DepthAlignRing* r, int slot, uint64_t frameSeq) {
    if (r == NULL || slot < 0 || slot >= activeCap(r)) {
        return;
    }
    DepthAlignSlot* s = &r->slots[slot];
    if (!s->occupied || s->frameSeq != frameSeq) {
        return;
    }
    if (s->depthState == DEPTH_ALIGN_DEPTH_PENDING) {
        s->depthState = DEPTH_ALIGN_DEPTH_SKIPPED;
    }
}

static int findSlotBySeq(const DepthAlignRing* r, uint64_t seq) {
    int cap = activeCap(r);
    for (int i = 0; i < cap; i++) {
        if (r->slots[i].occupied && r->slots[i].frameSeq == seq) {
            return i;
        }
    }
    return -1;
}

static int findNearestReadyDepth(const DepthAlignRing* r, uint64_t targetSeq,
                                 uint64_t* outSeq, int64_t* outArrivalNs) {
    int best = -1;
    uint64_t bestDist = UINT64_MAX;
    int cap = activeCap(r);
    for (int i = 0; i < cap; i++) {
        const DepthAlignSlot* s = &r->slots[i];
        if (!s->occupied || s->depthState != DEPTH_ALIGN_DEPTH_READY) {
            continue;
        }
        uint64_t dist = s->frameSeq >= targetSeq
                ? (s->frameSeq - targetSeq) : (targetSeq - s->frameSeq);
        if (dist < bestDist) {
            bestDist = dist;
            best = i;
        }
    }
    if (best >= 0) {
        if (outSeq != NULL) *outSeq = r->slots[best].frameSeq;
        if (outArrivalNs != NULL) *outArrivalNs = r->slots[best].arrivalNs;
    }
    return best;
}

static void recordStats(DepthAlignRing* r, const DepthAlignDecision* d, int64_t nowNs) {
    if (r->stats.windowStartNs == 0) {
        r->stats.windowStartNs = nowNs;
    }
    r->stats.windowPresented++;
    if (d->ageFrames == 0) {
        r->stats.windowExact++;
    }
    else if (d->ageFrames == 1) {
        r->stats.windowAge1++;
    }
    else {
        r->stats.windowAge2Plus++;
    }
    if (d->depthSlotB >= 0 && d->depthMix > 0.0f) {
        r->stats.windowBlends++;
    }
    if (d->isFallback) {
        r->stats.windowFallbacks++;
        r->stats.totalFallbacks++;
    }
    r->stats.windowAgeNsSum += d->ageNs;
    if (d->ageNs > r->stats.windowAgeNsWorst) {
        r->stats.windowAgeNsWorst = d->ageNs;
    }
}

static void updateDisplayLeadEstimate(DepthAlignRing* r, int64_t nowNs,
                                      int64_t displayTimeNs, int64_t displayPeriodNs) {
    if (displayTimeNs <= 0 || displayPeriodNs <= 0) {
        return;
    }
    // Reset phase lock on display rate change or timeline discontinuity.
    if (r->lastSelectPeriodNs > 0
            && llabs(displayPeriodNs - r->lastSelectPeriodNs) > displayPeriodNs / 20) {
        resetPhaseLock(r);
        r->leadValid = 0;
        r->leadSamples = 0;
    }
    else if (r->lastSelectDisplayNs > 0
            && (displayTimeNs <= r->lastSelectDisplayNs
                || displayTimeNs - r->lastSelectDisplayNs > 500000000LL)) {
        resetPhaseLock(r);
    }

    // Slow (~1 s) EMA of (displayTimeNs - nowNs), with a short running-mean
    // warmup over the first 16 refreshes so initial wake jitter averages out
    // before locking a stream's phase.
    double obsLead = (double)(displayTimeNs - nowNs);
    if (!r->leadValid) {
        r->leadEmaNs = obsLead;
        r->leadValid = 1;
        r->leadSamples = 1;
    }
    else if (displayTimeNs > r->lastSelectDisplayNs) {
        double dt = (double)(displayTimeNs - r->lastSelectDisplayNs) / 1e9;
        if (dt < 0.001) dt = 0.001;
        if (dt > 0.2) dt = 0.2;
        double alpha = 1.0 - exp(-dt / 1.0);
        if (r->leadSamples < 16) {
            r->leadSamples++;
            double warmAlpha = 1.0 / (double)r->leadSamples;
            if (warmAlpha > alpha) {
                alpha = warmAlpha;
            }
        }
        r->leadEmaNs += alpha * (obsLead - r->leadEmaNs);
    }
    r->lastSelectDisplayNs = displayTimeNs;
    r->lastSelectPeriodNs = displayPeriodNs;
}

void depthAlignSelectPresentAt(DepthAlignRing* r, int64_t nowNs,
                               int64_t displayTimeNs, int64_t displayPeriodNs,
                               DepthAlignDecision* out) {
    memset(out, 0, sizeof(*out));
    out->colorSlot = r != NULL ? r->presentedSlot : -1;
    out->depthSlotA = -1;
    out->depthSlotB = -1;
    if (r == NULL) {
        return;
    }
    if (r->liveGated) {
        depthAlignSelectGated(r, nowNs, displayPeriodNs, out);
        return;
    }

    int useDisplayClock = (displayTimeNs > 0 && displayPeriodNs > 0) ? 1 : 0;
    if (useDisplayClock) {
        updateDisplayLeadEstimate(r, nowNs, displayTimeNs, displayPeriodNs);
    }
    else if (r->phaseLocked) {
        resetPhaseLock(r);
    }

    // Find the oldest unpresented slot in FIFO frameSeq order.
    int nextSlot = -1;
    uint64_t oldestSeq = UINT64_MAX;
    int cap = activeCap(r);
    for (int i = 0; i < cap; i++) {
        if (r->slots[i].occupied && !r->slots[i].presented
                && r->slots[i].frameSeq < oldestSeq) {
            oldestSeq = r->slots[i].frameSeq;
            nextSlot = i;
        }
    }
    if (nextSlot < 0) {
        return;
    }

    DepthAlignSlot* s = &r->slots[nextSlot];
    if (r->paused) {
        // When paused after a seek, show the seek preview frame once its depth
        // lands (or after max delay); otherwise stay frozen on presentedSlot.
        if (!r->seekPreviewPending) {
            return;
        }
        int readyNow = (s->depthState == DEPTH_ALIGN_DEPTH_READY)
                || (nowNs >= s->arrivalNs + DEPTH_ALIGN_MAX_DELAY_NS);
        if (!readyNow) {
            return;
        }
    }
    else if (useDisplayClock && r->leadValid) {
        // Wait until targetPresentNs so A/V sync and depth delay budget match
        // main's nowNs >= targetPresentNs rule on average (E[now] = target + P/2),
        // while locking frame selection strictly to OpenXR's vsync grid so wake
        // jitter and release-time jitter near P/2 from vsync never flap 2/4.
        int64_t halfPeriod = displayPeriodNs / 2;
        int64_t leadNs = (int64_t)llround(r->leadEmaNs);
        if (r->phaseLocked) {
            if (s->frameSeq <= r->phaseLastSeq) {
                resetPhaseLock(r);
            }
            else {
                double fps = (r->contentFps >= 5.0f && r->contentFps <= 240.0f)
                        ? (double)r->contentFps : 30.0;
                double spd = (r->playbackSpeed >= 0.25f && r->playbackSpeed <= 4.0f)
                        ? (double)r->playbackSpeed : 1.0;
                double nomStepNs = 1e9 / (fps * spd);
                uint64_t seqDelta = s->frameSeq - r->phaseLastSeq;
                int64_t stepNs = (int64_t)llround((double)seqDelta * nomStepNs);
                int ptsJumpReset = 0;
                if (s->mediaPtsUs > r->phaseLastPtsUs && r->phaseLastPtsUs >= 0) {
                    double ptsStepD = (double)(s->mediaPtsUs - r->phaseLastPtsUs) * 1000.0 / spd;
                    // Accept timestamp gaps near k * nomStepNs (k = 1..16) so 1+
                    // dropped frames advance the schedule by k steps instead of
                    // running early.
                    double kNearest = round(ptsStepD / nomStepNs);
                    if (kNearest >= 1.0 && kNearest <= 16.0
                            && fabs(ptsStepD - kNearest * nomStepNs) <= 0.30 * nomStepNs) {
                        stepNs = (int64_t)llround(ptsStepD);
                    }
                    else if (ptsStepD > 16.5 * nomStepNs) {
                        ptsJumpReset = 1;
                    }
                }
                int64_t expectedDisplayNs = r->phaseGridNs + stepNs;
                // Ideal display time corresponding to main's mean selection time
                // E[now] = targetPresentNs + P/2 -> E[display] = target + lead + P/2.
                int64_t idealDisplayNs = s->targetPresentNs + leadNs + halfPeriod;
                int64_t errNs = idealDisplayNs - expectedDisplayNs;
                int64_t relockThresh = (displayPeriodNs * 3) / 2;
                if (ptsJumpReset || llabs(errNs) >= relockThresh) {
                    // Discontinuity / dropped-frame mismatch / large ramp jump:
                    // re-lock immediately (multi-frame hysteresis guards only +-P).
                    resetPhaseLock(r);
                }
                else {
                    // Hard invariant: never select a frame more than P/2 before
                    // main's nowNs >= targetPresentNs rule would select it.
                    if (displayTimeNs + halfPeriod < expectedDisplayNs
                            || nowNs + halfPeriod < s->targetPresentNs) {
                        return;
                    }
                    // Frame is due on the locked vsync phase. Filter errNs across frames
                    // so +-3 ms per-frame jitter neither masks real drift nor triggers
                    // false shifts at the P/2 boundary; shift only on sustained > 0.75 P.
                    if (!r->phaseErrValid) {
                        r->phaseErrEmaNs = (double)errNs;
                        r->phaseErrValid = 1;
                    }
                    else {
                        r->phaseErrEmaNs += 0.25 * ((double)errNs - r->phaseErrEmaNs);
                    }
                    int64_t nextGridNs = llabs(displayTimeNs - expectedDisplayNs) > displayPeriodNs
                            ? displayTimeNs : expectedDisplayNs;
                    double driftThresh = 0.75 * (double)displayPeriodNs;
                    if (fabs(r->phaseErrEmaNs) > driftThresh) {
                        int sign = r->phaseErrEmaNs > 0.0 ? 1 : -1;
                        if (sign == r->phaseDriftSign) {
                            r->phaseDriftStreak++;
                        }
                        else {
                            r->phaseDriftSign = sign;
                            r->phaseDriftStreak = 1;
                        }
                        if (r->phaseDriftStreak >= DEPTH_ALIGN_PHASE_DRIFT_FRAMES) {
                            nextGridNs += (int64_t)sign * displayPeriodNs;
                            r->phaseErrEmaNs -= (double)sign * (double)displayPeriodNs;
                            r->phaseDriftStreak = 0;
                            r->phaseDriftSign = 0;
                        }
                    }
                    else {
                        r->phaseDriftStreak = 0;
                        r->phaseDriftSign = 0;
                    }
                    r->phaseGridNs = nextGridNs;
                    r->phaseLastSeq = s->frameSeq;
                    r->phaseLastPtsUs = s->mediaPtsUs;
                }
            }
        }
        if (!r->phaseLocked) {
            // Average implied targetPresentNs across any already-buffered unpresented
            // frames in the ring so a single +-3 ms release outlier on frame 0 does
            // not lock the whole stream onto an off-by-one refresh.
            double fps = (r->contentFps >= 5.0f && r->contentFps <= 240.0f)
                    ? (double)r->contentFps : 30.0;
            double spd = (r->playbackSpeed >= 0.25f && r->playbackSpeed <= 4.0f)
                    ? (double)r->playbackSpeed : 1.0;
            double nomStepNs = 1e9 / (fps * spd);
            double sumDelta = 0.0;
            int estCount = 1;
            for (int i = 0; i < cap; i++) {
                if (i == nextSlot || !r->slots[i].occupied || r->slots[i].presented
                        || r->slots[i].frameSeq <= s->frameSeq) {
                    continue;
                }
                uint64_t dq = r->slots[i].frameSeq - s->frameSeq;
                int64_t stepNs = (int64_t)llround((double)dq * nomStepNs);
                if (r->slots[i].mediaPtsUs > s->mediaPtsUs && s->mediaPtsUs >= 0) {
                    double ptsStepD = (double)(r->slots[i].mediaPtsUs - s->mediaPtsUs) * 1000.0 / spd;
                    double kNearest = round(ptsStepD / nomStepNs);
                    if (kNearest >= 1.0 && kNearest <= 16.0
                            && fabs(ptsStepD - kNearest * nomStepNs) <= 0.30 * nomStepNs) {
                        stepNs = (int64_t)llround(ptsStepD);
                    }
                }
                int64_t projectedTarget = r->slots[i].targetPresentNs - stepNs;
                int64_t delta = projectedTarget - s->targetPresentNs;
                if (llabs(delta) <= displayPeriodNs * 2) {
                    sumDelta += (double)delta;
                    estCount++;
                }
            }
            int64_t estTargetNs = s->targetPresentNs
                    + (int64_t)llround(sumDelta / (double)estCount);
            // Small +P/12 guard on initial acquisition prevents locking onto a
            // refresh slightly before estTargetNs (which would cut into the depth
            // delay budget and fall > P/2 earlier than main's now>=target mean).
            // Also enforce the hard >= target - P/2 invariant on nowNs.
            if (displayTimeNs - leadNs < estTargetNs + displayPeriodNs / 12
                    || nowNs + halfPeriod < s->targetPresentNs) {
                return;
            }
            r->phaseLocked = 1;
            // For integer-multiple ratios (30@90, 24@72, 29.97@90), anchor phaseGridNs
            // onto the exact vsync timestamp for full +-0.5 P jitter immunity. For
            // fractional ratios (60@72, 30@72, 24@90), anchor at main's ideal center
            // (estTarget + lead + P/2) so displayTimeNs stays in [target, target+P)
            // instead of riding up to +1.4 P late and overflowing the 8-slot ring.
            double ratio = nomStepNs / (double)displayPeriodNs;
            int nearIntRatio = fabs(ratio - round(ratio)) < 0.05;
            r->phaseGridNs = nearIntRatio
                    ? displayTimeNs
                    : (estTargetNs + leadNs + halfPeriod);
            r->phaseLastSeq = s->frameSeq;
            r->phaseLastPtsUs = s->mediaPtsUs;
            r->phaseErrEmaNs = (double)((estTargetNs + leadNs + halfPeriod) - r->phaseGridNs);
            r->phaseErrValid = 1;
            r->phaseDriftStreak = 0;
            r->phaseDriftSign = 0;
        }
    }
    else {
        if (nowNs < s->targetPresentNs) {
            return;
        }
    }

    // Frame is due! Never stall video: select exact depth, neighbour blend, or
    // nearest available fallback immediately.
    out->presentNow = 1;
    out->colorSlot = nextSlot;
    r->seekPreviewPending = 0;

    if (s->depthState == DEPTH_ALIGN_DEPTH_READY) {
        out->depthSlotA = nextSlot;
        out->depthSlotB = -1;
        out->depthMix = 0.0f;
        out->isFallback = 0;
        out->ageFrames = 0;
        out->ageNs = 0;
    }
    else if (!s->needsDepth && r->inferEvery == 2) {
        // 50/60 fps in-between frame: blend prev (N-1) and next (N+1) if both
        // are ready and no scene cut sits on N+1; else use prev map cleanly.
        int prevSlot = findSlotBySeq(r, s->frameSeq - 1);
        int nextDepthSlot = findSlotBySeq(r, s->frameSeq + 1);
        int prevReady = prevSlot >= 0 && r->slots[prevSlot].depthState == DEPTH_ALIGN_DEPTH_READY;
        int nextReady = nextDepthSlot >= 0
                && r->slots[nextDepthSlot].depthState == DEPTH_ALIGN_DEPTH_READY;
        if (prevReady && nextReady && !r->slots[nextDepthSlot].isSceneCut) {
            out->depthSlotA = prevSlot;
            out->depthSlotB = nextDepthSlot;
            out->depthMix = 0.5f;
            out->isFallback = 0;
            out->ageFrames = 0;
            out->ageNs = 0;
        }
        else if (prevReady) {
            out->depthSlotA = prevSlot;
            out->depthSlotB = -1;
            out->depthMix = 0.0f;
            out->isFallback = 0;
            out->ageFrames = 1;
            int64_t age = s->arrivalNs - r->slots[prevSlot].arrivalNs;
            out->ageNs = age > 0 ? age : 0;
        }
        else if (nextReady) {
            out->depthSlotA = nextDepthSlot;
            out->depthSlotB = -1;
            out->depthMix = 0.0f;
            out->isFallback = 0;
            out->ageFrames = 1;
            int64_t age = r->slots[nextDepthSlot].arrivalNs - s->arrivalNs;
            out->ageNs = age > 0 ? age : 0;
        }
        else {
            uint64_t nearSeq = 0;
            int64_t nearArr = 0;
            int nearSlot = findNearestReadyDepth(r, s->frameSeq, &nearSeq, &nearArr);
            out->depthSlotA = nearSlot;
            out->isFallback = 1;
            if (nearSlot >= 0) {
                uint64_t df = s->frameSeq >= nearSeq ? (s->frameSeq - nearSeq)
                                                     : (nearSeq - s->frameSeq);
                out->ageFrames = (int)df;
                int64_t da = s->arrivalNs >= nearArr ? (s->arrivalNs - nearArr)
                                                     : (nearArr - s->arrivalNs);
                out->ageNs = da;
            }
            else {
                out->ageFrames = 2;
                out->ageNs = r->appliedDelayNs;
            }
        }
    }
    else if (!s->needsDepth && !depthAlignActive(r)) {
        // Smooth ramp-down after 3D off or graceful degrade: never stall, never
        // inflate fallback counters, and sample the live legacy depth texture.
        out->depthSlotA = -1;
        out->depthSlotB = -1;
        out->depthMix = 0.0f;
        out->isFallback = 0;
        out->ageFrames = 0;
        out->ageNs = 0;
    }
    else {
        // Depth for an inferred frame did not finish in time (thermal throttle
        // or slow device): fall back to nearest available map without stalling.
        uint64_t nearSeq = 0;
        int64_t nearArr = 0;
        int nearSlot = findNearestReadyDepth(r, s->frameSeq, &nearSeq, &nearArr);
        out->depthSlotA = nearSlot;
        out->isFallback = 1;
        if (nearSlot >= 0) {
            uint64_t df = s->frameSeq >= nearSeq ? (s->frameSeq - nearSeq)
                                                 : (nearSeq - s->frameSeq);
            out->ageFrames = (int)df;
            int64_t da = s->arrivalNs >= nearArr ? (s->arrivalNs - nearArr)
                                                 : (nearArr - s->arrivalNs);
            out->ageNs = da;
        }
        else {
            out->ageFrames = 2;
            out->ageNs = r->appliedDelayNs;
        }
    }

    s->presented = 1;
    r->presentedSlot = nextSlot;
    recordStats(r, out, nowNs);

    if (out->isFallback) {
        // Ignore ramp-up frames whose delay has not yet reached targetDelayNs;
        // once at steady state, 4 consecutive late frames trigger graceful
        // degradation with a smooth ramp down (desiredDelayNs = 0, never jumping).
        if (depthAlignActive(r) && r->appliedDelayNs >= r->targetDelayNs) {
            r->consecutiveLate++;
            r->consecutiveOnTime = 0;
            if (!r->degraded && r->consecutiveLate >= DEPTH_ALIGN_DEGRADE_LATE_FRAMES) {
                r->degraded = 1;
                r->degradedSinceNs = nowNs;
                r->desiredDelayNs = 0;
            }
        }
    }
    else {
        r->consecutiveLate = 0;
        r->consecutiveOnTime++;
    }
}

void depthAlignSelectPresent(DepthAlignRing* r, int64_t nowNs, DepthAlignDecision* out) {
    depthAlignSelectPresentAt(r, nowNs, 0, 0, out);
}

int depthAlignTakeLogWindow(DepthAlignRing* r, int64_t nowNs, DepthAlignStats* outStats) {
    if (r == NULL || outStats == NULL) {
        return 0;
    }
    if (r->stats.windowStartNs == 0) {
        r->stats.windowStartNs = nowNs;
        return 0;
    }
    if (nowNs - r->stats.windowStartNs < DEPTH_ALIGN_LOG_NS || r->stats.windowPresented <= 0) {
        return 0;
    }
    *outStats = r->stats;
    int totalFb = r->stats.totalFallbacks;
    memset(&r->stats, 0, sizeof(r->stats));
    r->stats.totalFallbacks = totalFb;
    r->stats.windowStartNs = nowNs;
    return 1;
}

// ---- Live depth-gated mode (Dreama Host only) ----

void depthAlignSetLiveGated(DepthAlignRing* r, int on) {
    if (r == NULL) {
        return;
    }
    int v = on ? 1 : 0;
    if (v == r->liveGated) {
        return;
    }
    r->liveGated = v;
    r->appliedDelayNs = 0;
    r->holdEwmaNs = 0;
    r->holdEwmaValid = 0;
    r->lagCount = 0;
    resetPhaseLock(r);
    refreshSchedule(r);
}

void depthAlignSetGating(DepthAlignRing* r, int on) {
    if (r == NULL) {
        return;
    }
    int v = on ? 1 : 0;
    if (v == r->gatingOn) {
        return;
    }
    r->gatingOn = v;
    refreshSchedule(r);
}

int depthAlignCanIngestGated(const DepthAlignRing* r) {
    return (r != NULL && r->liveGated && r->gatingOn && depthAlignActive(r)) ? 1 : 0;
}

void depthAlignSetHoldBoundNs(DepthAlignRing* r, int64_t holdNs) {
    if (r == NULL) {
        return;
    }
    if (holdNs < 0) holdNs = 0;
    if (holdNs > DEPTH_ALIGN_GATED_MAX_HOLD_NS) holdNs = DEPTH_ALIGN_GATED_MAX_HOLD_NS;
    r->holdBoundNs = holdNs;
}

int depthAlignPushFrameGated(DepthAlignRing* r, int64_t mediaPtsUs, int64_t nowNs,
                             int needsDepth, uint64_t* outFrameSeq) {
    if (r == NULL) {
        return -1;
    }
    int cap = activeCap(r);
    int chosen = chooseWriteSlot(r);
    uint64_t seq = ++r->nextFrameSeq;
    int wants = needsDepth ? 1 : 0;

    DepthAlignSlot* s = &r->slots[chosen];
    s->occupied = 1;
    s->frameSeq = seq;
    s->mediaPtsUs = mediaPtsUs;
    s->arrivalNs = nowNs;
    s->targetPresentNs = nowNs;
    s->needsDepth = wants;
    s->depthState = wants ? DEPTH_ALIGN_DEPTH_PENDING : DEPTH_ALIGN_DEPTH_NONE;
    s->isSceneCut = 0;
    s->presented = 0;
    s->readyNs = 0;

    if (chosen == r->lastReadyDepthSlot) {
        r->lastReadyDepthSlot = -1;
        r->lastReadyDepthSeq = 0;
    }
    r->writeSlot = (chosen + 1) % cap;
    if (outFrameSeq != NULL) *outFrameSeq = seq;
    return chosen;
}

static void pushLagSample(DepthAlignRing* r, int64_t lagNs) {
    if (lagNs < 0) lagNs = 0;
    if (r->lagCount >= DEPTH_ALIGN_GATED_LAG_SAMPLES) {
        memmove(&r->lagSamples[0], &r->lagSamples[1],
                sizeof(r->lagSamples[0]) * (DEPTH_ALIGN_GATED_LAG_SAMPLES - 1));
        r->lagCount = DEPTH_ALIGN_GATED_LAG_SAMPLES - 1;
    }
    r->lagSamples[r->lagCount++] = lagNs;
}

void depthAlignMarkDepthReadyAt(DepthAlignRing* r, int slot, uint64_t frameSeq,
                                int isSceneCut, int64_t nowNs) {
    if (r == NULL || slot < 0 || slot >= activeCap(r)) {
        return;
    }
    DepthAlignSlot* s = &r->slots[slot];
    if (!s->occupied || s->frameSeq != frameSeq) {
        return;
    }
    int transition = s->depthState != DEPTH_ALIGN_DEPTH_READY;
    depthAlignMarkDepthReady(r, slot, frameSeq, isSceneCut);
    if (transition && nowNs > 0) {
        s->readyNs = nowNs;
        if (r->liveGated && s->needsDepth) {
            pushLagSample(r, nowNs - s->arrivalNs);
        }
    }
}

void depthAlignMarkDepthSkippedAt(DepthAlignRing* r, int slot, uint64_t frameSeq,
                                  int64_t nowNs, int late) {
    if (r == NULL || slot < 0 || slot >= activeCap(r)) {
        return;
    }
    DepthAlignSlot* s = &r->slots[slot];
    if (!s->occupied || s->frameSeq != frameSeq) {
        return;
    }
    int transition = s->depthState == DEPTH_ALIGN_DEPTH_PENDING;
    depthAlignMarkDepthSkipped(r, slot, frameSeq);
    if (transition && late && r->liveGated && s->needsDepth && nowNs > 0) {
        // Censored: the depth was at least this late (it never made it)
        int64_t lag = nowNs - s->arrivalNs;
        pushLagSample(r, lag > r->holdBoundNs ? lag : r->holdBoundNs);
    }
}

// Newest READY depth whose frame is not after targetSeq (never a newer one).
static int findFloorReadyDepth(const DepthAlignRing* r, uint64_t targetSeq) {
    int best = -1;
    uint64_t bestSeq = 0;
    int cap = activeCap(r);
    for (int i = 0; i < cap; i++) {
        const DepthAlignSlot* s = &r->slots[i];
        if (!s->occupied || s->depthState != DEPTH_ALIGN_DEPTH_READY
                || s->frameSeq > targetSeq) {
            continue;
        }
        if (best < 0 || s->frameSeq > bestSeq) {
            best = i;
            bestSeq = s->frameSeq;
        }
    }
    return best;
}

void depthAlignSelectGated(DepthAlignRing* r, int64_t nowNs, int64_t tickNs,
                           DepthAlignDecision* out) {
    memset(out, 0, sizeof(*out));
    out->colorSlot = r != NULL ? r->presentedSlot : -1;
    out->depthSlotA = -1;
    out->depthSlotB = -1;
    if (r == NULL) {
        return;
    }
    int cap = activeCap(r);
    int next = -1;
    int unpresented = 0;
    uint64_t oldestSeq = UINT64_MAX;
    for (int i = 0; i < cap; i++) {
        const DepthAlignSlot* c = &r->slots[i];
        if (c->occupied && !c->presented) {
            unpresented++;
            if (c->frameSeq < oldestSeq) {
                oldestSeq = c->frameSeq;
                next = i;
            }
        }
    }
    if (next < 0) {
        return;
    }
    DepthAlignSlot* s = &r->slots[next];
    int own = s->needsDepth && s->depthState == DEPTH_ALIGN_DEPTH_READY;
    int waiting = s->needsDepth && s->depthState == DEPTH_ALIGN_DEPTH_PENDING;
    int gate = r->gatingOn && r->eligible && r->stereoActive;
    // One slot stays on screen and one takes the next frame
    int full = unpresented >= cap - 1;
    int pastBound = nowNs - s->arrivalNs >= r->holdBoundNs;
    if (gate && waiting && !pastBound && !full) {
        return;
    }
    int forced = gate && waiting && !pastBound && full;

    out->presentNow = 1;
    out->colorSlot = next;
    if (own) {
        out->depthSlotA = next;
    }
    else {
        int floorSlot = findFloorReadyDepth(r, s->frameSeq);
        out->depthSlotA = floorSlot;
        out->isFallback = s->needsDepth ? 1 : 0;
        if (floorSlot >= 0) {
            const DepthAlignSlot* f = &r->slots[floorSlot];
            uint64_t age = s->frameSeq - f->frameSeq;
            out->ageFrames = age > 1000 ? 1000 : (int)age;
            out->ageNs = s->arrivalNs > f->arrivalNs ? s->arrivalNs - f->arrivalNs : 0;
        }
    }

    int64_t hold = nowNs - s->arrivalNs;
    if (hold < 0) hold = 0;
    if (r->stats.windowStartNs == 0) {
        r->stats.windowStartNs = nowNs;
    }
    r->stats.windowPresented++;
    if (!s->needsDepth) {
        r->stats.windowBetween++;
    }
    else if (own) {
        int64_t tick = tickNs > 0 ? tickNs
                : (int64_t)llround(1e9 / (double)(r->contentFps >= 5.0f ? r->contentFps : 30.0f));
        if (s->readyNs > 0 && s->readyNs - s->arrivalNs <= tick) {
            r->stats.windowExact++;
        }
        else {
            r->stats.windowHeld++;
            r->stats.windowHoldNsSum += hold;
            int64_t ms = hold / 1000000LL;
            int bucket = ms >= DEPTH_ALIGN_GATED_HIST_MS ? DEPTH_ALIGN_GATED_HIST_MS - 1 : (int)ms;
            r->stats.windowHoldHistMs[bucket]++;
        }
    }
    else {
        r->stats.windowFallbacks++;
        r->stats.totalFallbacks++;
    }
    if (forced) {
        r->stats.windowForced++;
    }
    if (out->ageNs > r->stats.windowAgeNsWorst) {
        r->stats.windowAgeNsWorst = out->ageNs;
    }
    r->stats.windowAgeNsSum += out->ageNs;

    if (gate) {
        r->holdEwmaNs = r->holdEwmaValid ? (r->holdEwmaNs * 31 + hold) / 32 : hold;
        r->holdEwmaValid = 1;
    }
    else {
        // Draining: the hold goes away with the buffered frames
        r->holdEwmaNs = (r->holdEwmaNs * 31) / 32;
    }
    s->presented = 1;
    r->presentedSlot = next;
    r->gatedPresentedTotal++;
}

int depthAlignGatedNoteInUse(DepthAlignRing* r, int inUse) {
    if (r == NULL) {
        return 0;
    }
    int was = r->gatedWasInUse;
    r->gatedWasInUse = inUse ? 1 : 0;
    if (was && !inUse) {
        depthAlignReset(r);
        return 1;
    }
    return 0;
}

int depthAlignInitEligible(int localMedia, int alignedEligible, int liveDepthGated) {
    if (liveDepthGated) {
        return 1;
    }
    return (localMedia && alignedEligible) ? 1 : 0;
}

float depthAlignInitFps(int liveDepthGated, float liveGateFps, int streamFps) {
    if (liveDepthGated && isfinite(liveGateFps) && liveGateFps >= 5.0f && liveGateFps <= 240.0f) {
        return liveGateFps;
    }
    if (liveDepthGated) {
        return streamFps >= 5 && streamFps <= 240 ? (float)streamFps : 60.0f;
    }
    return streamFps > 0 ? (float)streamFps : 30.0f;
}

int depthAlignInitRingSlots(int eligible, int videoW, int videoH, int depthW, int depthH,
                            float fps, int* outW, int* outH, size_t* outBytes,
                            int* outOverCap) {
    if (outW != NULL) *outW = 0;
    if (outH != NULL) *outH = 0;
    if (outBytes != NULL) *outBytes = 0;
    if (outOverCap != NULL) *outOverCap = 0;
    if (!eligible) {
        return 0;
    }
    int slots = 0;
    int ok = depthAlignPlanRingMemory(videoW, videoH, depthW, depthH, fps, 1.0f,
                                      outW, outH, &slots, outBytes);
    if (!ok || slots <= 0) {
        if (outOverCap != NULL) *outOverCap = 1;
        return 0;
    }
    return slots;
}

int depthAlignGatedState(int liveGated, int depthModelReady, int ringSlots, int minSlots,
                         int overCap, int glFailed, int inUse) {
    if (!liveGated) {
        return DEPTH_ALIGN_GATED_STATE_OFF;
    }
    if (!depthModelReady) {
        return DEPTH_ALIGN_GATED_STATE_WAITING;
    }
    if (overCap) {
        return DEPTH_ALIGN_GATED_STATE_OVER_CAP;
    }
    if (glFailed) {
        // Planned (or would have been), but its textures, programs or buffers failed
        return DEPTH_ALIGN_GATED_STATE_GL_FAILED;
    }
    if (ringSlots <= 0) {
        return DEPTH_ALIGN_GATED_STATE_MISSING;
    }
    if (ringSlots < minSlots) {
        // Fits, but not with the slots this rate needs
        return DEPTH_ALIGN_GATED_STATE_OVER_CAP;
    }
    return inUse ? DEPTH_ALIGN_GATED_STATE_ACTIVE : DEPTH_ALIGN_GATED_STATE_READY;
}

int depthAlignGatedInitState(int liveDepthGated) {
    return liveDepthGated ? DEPTH_ALIGN_GATED_STATE_WAITING : DEPTH_ALIGN_GATED_STATE_OFF;
}

const char* depthAlignGatedStateName(int state) {
    switch (state) {
        case DEPTH_ALIGN_GATED_STATE_OFF: return "off";
        case DEPTH_ALIGN_GATED_STATE_WAITING: return "waiting for the depth model";
        case DEPTH_ALIGN_GATED_STATE_READY: return "ready";
        case DEPTH_ALIGN_GATED_STATE_ACTIVE: return "active";
        case DEPTH_ALIGN_GATED_STATE_MISSING: return "MISSING (no ring memory planned)";
        case DEPTH_ALIGN_GATED_STATE_OVER_CAP: return "over the VRAM cap";
        case DEPTH_ALIGN_GATED_STATE_GL_FAILED: return "GL setup FAILED (textures, programs or buffers)";
        default: return "?";
    }
}

int depthAlignTakeLagSamples(DepthAlignRing* r, int64_t* out, int max) {
    if (r == NULL || out == NULL || max <= 0) {
        return 0;
    }
    int n = r->lagCount < max ? r->lagCount : max;
    memcpy(out, r->lagSamples, sizeof(r->lagSamples[0]) * (size_t)n);
    if (n < r->lagCount) {
        memmove(&r->lagSamples[0], &r->lagSamples[n],
                sizeof(r->lagSamples[0]) * (size_t)(r->lagCount - n));
    }
    r->lagCount -= n;
    return n;
}

int depthAlignGatedHoldPercentileMs(const DepthAlignStats* st, int percent) {
    if (st == NULL || st->windowHeld <= 0) {
        return -1;
    }
    if (percent < 0) percent = 0;
    if (percent > 100) percent = 100;
    // Nearest rank: the smallest hold with at least percent% of held frames at or below it
    int64_t rank = ((int64_t)st->windowHeld * percent + 99) / 100;
    if (rank < 1) rank = 1;
    int64_t seen = 0;
    for (int b = 0; b < DEPTH_ALIGN_GATED_HIST_MS; b++) {
        seen += st->windowHoldHistMs[b];
        if (seen >= rank) {
            return b;
        }
    }
    return DEPTH_ALIGN_GATED_HIST_MS - 1;
}

void depthAlignCutReset(DepthAlignCutState* s) {
    if (s != NULL) {
        memset(s, 0, sizeof(*s));
    }
}

int depthAlignCutResolve(DepthAlignCutState* s, int alignedActive, int cutFlags,
                         int returnedToBefore, DepthRange* range) {
    if (!alignedActive || s == NULL) {
        return depthCutResets(cutFlags);
    }

    int resets = depthCutResets(cutFlags);

    // If the previous frame jumped and this frame did NOT confirm a cut AND
    // returned back to the scene before the jump (e.g. a 1-frame camera flash),
    // restore the saved pre-jump range EMA so the shot's range stays smooth.
    if (s->pendingJump) {
        s->pendingJump = 0;
        if ((cutFlags & DEPTH_CUT_CONFIRMED) == 0 && returnedToBefore
                && s->hasSavedRange && range != NULL) {
            *range = s->savedRange;
            s->hasSavedRange = 0;
            resets &= ~DEPTH_RESET_RANGE;
        }
        else {
            s->hasSavedRange = 0;
        }
    }

    // Look-ahead cut reset: on the very first frame of a new shot (DEPTH_CUT_JUMP),
    // save the current range EMA and reset BOTH per-texel EMA AND range EMA on
    // this frame itself so frame 0 of the new shot has zero blending from the old shot.
    if (cutFlags & DEPTH_CUT_JUMP) {
        if (range != NULL && range->valid) {
            s->savedRange = *range;
            s->hasSavedRange = 1;
        }
        else {
            s->hasSavedRange = 0;
        }
        s->pendingJump = 1;
        resets |= (DEPTH_RESET_TEXEL | DEPTH_RESET_RANGE);
    }

    return resets;
}
