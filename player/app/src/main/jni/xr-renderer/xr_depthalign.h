// Per-frame depth alignment for local / DLNA / plugin VOD playback.
// Holds a bounded ring of decoded video frames (target 2-3 frames at 24/30 fps,
// <= 120 ms) so each displayed frame is warped with the depth map computed from
// that exact frame (or, at 50/60 fps, a cheap linear blend of its two inferred
// neighbours). Pure C with no GL/OpenXR dependencies so host tests cover every
// rule directly.

#ifndef XR_DEPTHALIGN_H
#define XR_DEPTHALIGN_H

#include <stdint.h>

#include "xr_depthmap.h"

// Maximum ring capacity (static array size) and minimum useful ring length
// (2 buffered frames + 1 currently presented + 1 incoming write slot).
#define DEPTH_ALIGN_RING_SLOTS 8
#define DEPTH_ALIGN_MIN_SLOTS  4
#define DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS 6

// Total VRAM budget (~300 MB) for native-resolution color ring + depth ring.
// Ring slots are sized at full displayed source resolution (never downscaled);
// if 8 slots exceed 300 MB, ring length is reduced first, and if even the minimum
// ring length exceeds 300 MB, aligned mode is bypassed for that source and logged.
#define DEPTH_ALIGN_VRAM_BUDGET_BYTES (300ULL * 1024ULL * 1024ULL)

// Smooth lead ramp: move appliedDelayNs toward desiredDelayNs over ~1 s by at
// most 1 ms per frame so toggling 3D on/off or degrading never skips or freezes.
#define DEPTH_ALIGN_RAMP_MAX_STEP_NS 1000000LL
#define DEPTH_ALIGN_RAMP_DIVISOR 10

// Maximum allowed presentation delay (120 ms) and minimum useful delay (60 ms).
#define DEPTH_ALIGN_MAX_DELAY_NS 120000000LL
#define DEPTH_ALIGN_MIN_DELAY_NS 60000000LL
// Default delay used before content frame rate is known (~3 frames at 30 fps).
#define DEPTH_ALIGN_DEFAULT_DELAY_NS 100000000LL

// Lighter per-texel EMA time constant when depth is frame-exact (vs 30 ms
// unaligned): at 24-30 fps alpha is 0.964-0.985, removing motion smear while
// damping single-frame fp16 noise on static backgrounds.
#define DEPTH_TAU_ALIGNED_DEFAULT_MS 10

// Thermal/slow-device graceful degradation thresholds: never stall video.
// After 4 consecutive late frames, shrink appliedDelayNs to 0 (time-paced);
// probe recovery after 5 s once inference fits cleanly inside the delay budget.
#define DEPTH_ALIGN_DEGRADE_LATE_FRAMES 4
#define DEPTH_ALIGN_RECOVER_GOOD_FRAMES 30
#define DEPTH_ALIGN_RECOVER_COOLDOWN_NS 5000000000LL
#define DEPTH_ALIGN_LOG_NS 5000000000LL
// Phase-lock hysteresis (M2): consecutive frames with signed error > 0.75 * P
// required before shifting the locked vsync phase by one refresh period.
#define DEPTH_ALIGN_PHASE_DRIFT_FRAMES 5

// Ring slot depth status
#define DEPTH_ALIGN_DEPTH_NONE    0  // In-between frame at 50/60 fps (not inferred)
#define DEPTH_ALIGN_DEPTH_PENDING 1  // Inference queued / in flight
#define DEPTH_ALIGN_DEPTH_READY   2  // Depth map uploaded and fence ready
#define DEPTH_ALIGN_DEPTH_SKIPPED 3  // Inference skipped because pairs were busy

// Live depth-gated mode (Dreama Host only, off unless depthAlignSetLiveGated):
// each frame says whether its own depth is coming (the Mac announced one); a
// frame is presented as soon as that depth is READY (or it needs none) and
// every earlier frame has been presented, or at arrivalNs + holdBoundNs with
// the newest READY depth not after it. No fixed delay, no vsync phase lock.
#define DEPTH_ALIGN_GATED_MAX_HOLD_NS 100000000LL
#define DEPTH_ALIGN_GATED_HIST_MS 128   // 1 ms hold buckets; the last one holds the overflow
#define DEPTH_ALIGN_GATED_LAG_SAMPLES 64

typedef struct {
    int occupied;
    uint64_t frameSeq;
    int64_t mediaPtsUs;
    int64_t arrivalNs;
    int64_t targetPresentNs;
    int needsDepth;
    int depthState;
    int isSceneCut;
    int presented;
    int64_t readyNs;      // live gated: when depth turned READY (0 = not yet)
} DepthAlignSlot;

// What the render thread should display on this frame loop tick.
typedef struct {
    int presentNow;       // 1 if a new frame is due to present now
    int colorSlot;        // ring slot for the video color texture (-1 if none)
    int depthSlotA;       // primary depth ring slot (-1 -> fall back to legacy depthReadIndex)
    int depthSlotB;       // optional second depth slot for 50/60 fps linear blend (-1 if none)
    float depthMix;       // 0.0 -> use depthSlotA only; 0.5 -> mix(A, B, 0.5)
    int isFallback;       // 1 if depth for this frame was late/missing
    int ageFrames;        // 0 for exact aligned / interpolated frames
    int64_t ageNs;        // 0 for exact aligned / interpolated frames
} DepthAlignDecision;

typedef struct {
    int windowExact;      // age == 0
    int windowAge1;       // age == 1 frame
    int windowAge2Plus;   // age >= 2 frames
    int windowFallbacks;
    int totalFallbacks;
    int windowCuts;
    int windowBlends;
    int windowPresented;
    int64_t windowAgeNsSum;
    int64_t windowAgeNsWorst;
    int64_t windowStartNs;
    // Live gated mode: windowExact = own depth READY at ingest or within one
    // display tick, windowFallbacks = own depth announced but not READY in time;
    // held = own depth after waiting longer than a tick; between = no depth of
    // its own (the newest earlier one is used); forced = presented early
    // because the ring was full. The histogram is the held frames' hold
    // (present - arrival).
    int windowHeld;
    int windowBetween;
    int windowForced;
    int64_t windowHoldNsSum;
    int windowHoldHistMs[DEPTH_ALIGN_GATED_HIST_MS];
} DepthAlignStats;

typedef struct {
    // Configuration / eligibility
    int eligible;         // 1 only for local / WebDAV / DLNA / plugin VOD (never PC/AirPlay)
    int settingEnabled;   // user setting "深度逐帧对齐" (default 1)
    int debugOverride;    // -1 unset, 0 force off, 1 force on (debug.dreama.depth.aligned)
    int isLive;           // 1 if live stream -> forces aligned off
    int stereoActive;     // 1 when AI 3D depth model warp is active
    float contentFps;     // detected video fps (default 30)
    float playbackSpeed;  // current playback speed (default 1.0)

    // Derived schedule
    int inferEvery;       // 1 for effective <= 35 fps, 2 for 50/60 fps
    int ringCapacity;     // active slot count [DEPTH_ALIGN_MIN_SLOTS..DEPTH_ALIGN_RING_SLOTS]
    int64_t targetDelayNs;
    int64_t desiredDelayNs; // targetDelayNs when active, 0 when inactive or degraded
    int64_t appliedDelayNs; // smoothly ramped toward desiredDelayNs (<= 1 ms/frame)
    int64_t lastRampNs;

    // Playback state
    int paused;
    int64_t pauseStartedNs;
    int seekPreviewPending;

    // Degradation / recovery state
    int degraded;
    int consecutiveLate;
    int consecutiveOnTime;
    int64_t degradedSinceNs;
    int64_t lastInferDurationNs;

    // Ring slots
    DepthAlignSlot slots[DEPTH_ALIGN_RING_SLOTS];
    uint64_t nextFrameSeq;
    int writeSlot;        // round-robin write cursor
    int presentedSlot;    // slot currently shown on screen (-1 if none)
    int lastReadyDepthSlot; // most recent slot with DEPTH_ALIGN_DEPTH_READY (-1 if none)
    uint64_t lastReadyDepthSeq;

    // Vsync-locked presentation timing (M2): preserves main's average CPU timing
    // and depth delay budget via a slow (~1 s) EMA of (displayTimeNs - nowNs)
    // while locking frame cadence to the vsync grid with +-0.75 P hysteresis so
    // frames near P/2 from vsync never flap 2/4.
    double leadEmaNs;
    int leadValid;
    int leadSamples;
    int64_t lastSelectDisplayNs;
    int64_t lastSelectPeriodNs;
    int phaseLocked;
    int64_t phaseGridNs;
    uint64_t phaseLastSeq;
    int64_t phaseLastPtsUs;
    double phaseErrEmaNs;
    int phaseErrValid;
    int phaseDriftStreak;
    int phaseDriftSign;

    // Live depth-gated mode (Dreama Host only)
    int liveGated;        // 1: the rules of depthAlignSelectGated replace the delayed schedule
    int gatingOn;         // 0: drain in order without waiting for depth
    int64_t holdBoundNs;  // longest wait for a frame's own depth, from its arrival
    int64_t holdEwmaNs;   // smoothed present - arrival over presented frames (audio delay)
    int holdEwmaValid;
    // ingest -> READY lag per announced frame (a SKIPPED one counts as at least
    // the bound), drained by depthAlignTakeLagSamples
    int64_t lagSamples[DEPTH_ALIGN_GATED_LAG_SAMPLES];
    int lagCount;
    int gatedWasInUse;    // depthAlignGatedNoteInUse: the ring was in use last loop
    uint64_t gatedPresentedTotal; // frames the gated rule presented, whole session

    // 5 s telemetry window
    DepthAlignStats stats;
} DepthAlignRing;

// Computes inference stride (1 for effective fps <= 35, 2 for 50/60 fps) and
// bounded target presentation delay (2-3 frames at 24/30 fps, strictly <= 120 ms).
void depthAlignComputePlan(float contentFps, float playbackSpeed,
                           int* outInferEvery, int64_t* outDelayNs);

// Plans full-resolution ring dimensions and slot count within the ~300 MB VRAM
// budget. Never downscales below displayed source resolution: reduces ring length
// first, and returns 0 (outSlots=0) if even the minimum useful ring does not fit
// so the caller bypasses aligned mode for that source and logs it.
int depthAlignPlanRingMemory(int displayW, int displayH, int depthW, int depthH,
                             float contentFps, float playbackSpeed,
                             int* outW, int* outH, int* outSlots, size_t* outBytes);
size_t depthAlignRingVramBytes(int ringW, int ringH, int depthW, int depthH, int slots);

// Sets active ring capacity [DEPTH_ALIGN_MIN_SLOTS..DEPTH_ALIGN_RING_SLOTS].
void depthAlignSetCapacity(DepthAlignRing* r, int slots);

// Advances appliedDelayNs smoothly toward desiredDelayNs over ~1 s (<= 1 ms/frame).
int64_t depthAlignStepRamp(DepthAlignRing* r, int64_t nowNs);

// Returns 1 while the ring should remain in use (either active or ramping down /
// draining buffered frames to 0 so toggling 3D or degrading never skips or freezes).
int depthAlignUseRing(const DepthAlignRing* r);

// Selects lighter EMA tau in aligned mode and legacy tau in unaligned/degraded mode.
int depthAlignActiveTauMs(int alignedActive, int unalignedTauMs, int alignedTauMs);

// Returns whether aligned mode is currently requested (eligible, not live, stereo
// active, and enabled by setting or debug override).
int depthAlignWanted(const DepthAlignRing* r);

// Returns whether aligned mode is actively delaying frames (wanted and not degraded).
int depthAlignActive(const DepthAlignRing* r);

// Computes the exact media-time lead (microseconds) the video renderer adds to
// ExoPlayer's audio clock so delayed video presentation stays in 0 ms A/V sync
// across playback speed changes, pause, live streams, and degradation.
int64_t depthAlignLeadMediaUs(const DepthAlignRing* r);

void depthAlignInit(DepthAlignRing* r);

// Clears all buffered frames (seek, track switch, new video, disable) while
// preserving eligibility/settings/cumulative fallback counter.
void depthAlignReset(DepthAlignRing* r);

void depthAlignConfigure(DepthAlignRing* r, int eligible, int settingEnabled,
                         int debugOverride, int stereoActive, int isLive,
                         float contentFps, float playbackSpeed);

// Freezes presentation on pause; on resume shifts every buffered slot's
// targetPresentNs by the paused duration so buffered frames resume smoothly.
void depthAlignSetPaused(DepthAlignRing* r, int paused, int64_t nowNs);

// Records latest observed end-to-end depth map latency for degradation recovery probes.
void depthAlignNoteInferenceNs(DepthAlignRing* r, int64_t inferNs, int64_t nowNs);

// Ingests a newly decoded video frame into a free ring slot (never overwriting
// presentedSlot). Returns the chosen slot index [0..DEPTH_ALIGN_RING_SLOTS-1]
// and outputs frameSeq and whether this frame should run depth inference.
int depthAlignPushFrame(DepthAlignRing* r, int64_t mediaPtsUs, int64_t nowNs,
                        uint64_t* outFrameSeq, int* outNeedsDepth);

// Marks a ring slot's depth as ready (only if the slot still holds frameSeq).
void depthAlignMarkDepthReady(DepthAlignRing* r, int slot, uint64_t frameSeq, int isSceneCut);

// Marks a ring slot's depth as skipped (pairs busy).
void depthAlignMarkDepthSkipped(DepthAlignRing* r, int slot, uint64_t frameSeq);

// Decides what to display at nowNs. Never stalls video: when targetPresentNs
// arrives before depth is ready, falls back to the nearest available depth map,
// increments fallback counters, and shrinks appliedDelayNs to 0 after sustained
// lateness.
// When displayTimeNs > 0 (xrFrameState.predictedDisplayTime in monotonic ns),
// compares targetPresentNs against displayTimeNs (with half-period nearest-vsync
// rounding when displayPeriodNs > 0) so each video frame maps to a stable set of
// refreshes regardless of CPU wakeup jitter; falls back to nowNs when <= 0.
void depthAlignSelectPresentAt(DepthAlignRing* r, int64_t nowNs,
                               int64_t displayTimeNs, int64_t displayPeriodNs,
                               DepthAlignDecision* out);
void depthAlignSelectPresent(DepthAlignRing* r, int64_t nowNs, DepthAlignDecision* out);

// Returns 1 if the 5 s telemetry window has elapsed, fills outStats with a
// snapshot of the window, and resets the window accumulators.
int depthAlignTakeLogWindow(DepthAlignRing* r, int64_t nowNs, DepthAlignStats* outStats);

// ---- Live depth-gated mode (Dreama Host only) ----

// Turns the mode on or off (off by default; local / VOD / AirPlay never call it).
// On: no fixed delay, no ExoPlayer lead, isLive and the setting are ignored.
void depthAlignSetLiveGated(DepthAlignRing* r, int on);
// Gating off drains the buffered frames in order, one per tick, without
// waiting for depth (the on-device model or LOW_LATENCY took over); on waits again.
void depthAlignSetGating(DepthAlignRing* r, int on);
// 1 iff the live depth-gated ring should ingest newly latched frames right now.
// Strictly 0 while gating is off (including during drain after switching to LOW_LATENCY)
// so LOW_LATENCY never copies frames into the ring and takes the non-gated path.
int depthAlignCanIngestGated(const DepthAlignRing* r);
// Longest wait for a frame's own depth, clamped to [0, DEPTH_ALIGN_GATED_MAX_HOLD_NS].
void depthAlignSetHoldBoundNs(DepthAlignRing* r, int64_t holdNs);
// Ingests a frame whose own depth is (needsDepth) or is not coming. Same slot
// choice as depthAlignPushFrame. Returns the slot and its frameSeq.
int depthAlignPushFrameGated(DepthAlignRing* r, int64_t mediaPtsUs, int64_t nowNs,
                             int needsDepth, uint64_t* outFrameSeq);
// depthAlignMarkDepthReady / Skipped that also note when (for the gated stats
// and lag samples). Idempotent: only the first transition counts.
void depthAlignMarkDepthReadyAt(DepthAlignRing* r, int slot, uint64_t frameSeq,
                                int isSceneCut, int64_t nowNs);
// late: the depth was given up on for lateness (counts as a lag of at least the
// bound); 0: it will not come at all (dropped by the Mac or failed here), which
// says nothing about how late depths are and is left out of the lag samples.
void depthAlignMarkDepthSkippedAt(DepthAlignRing* r, int slot, uint64_t frameSeq,
                                  int64_t nowNs, int late);
// The gated present rule (depthAlignSelectPresentAt calls it when liveGated):
// - the oldest unpresented frame only (strict order), at most one per call;
// - presented once its own depth is READY or it needs none, or once
//   arrivalNs + holdBoundNs has passed, or its depth was SKIPPED, or the ring
//   is full; without its own depth it gets the newest READY depth whose
//   frameSeq is not after it (never a newer one), else the legacy map;
// - with gating off every buffered frame presents in turn without waiting.
// tickNs (display period, 0 = one content frame) decides exact vs held.
void depthAlignSelectGated(DepthAlignRing* r, int64_t nowNs, int64_t tickNs,
                           DepthAlignDecision* out);
// Copies up to max ingest->READY lag samples into out and clears them.
int depthAlignTakeLagSamples(DepthAlignRing* r, int64_t* out, int max);
// Render thread, every loop: whether the ring is in use now. When it stops
// being used (3D off, depth from elsewhere, drained) it forgets its frames, so
// using it again never shows a picture from before. Returns 1 when it reset.
int depthAlignGatedNoteInUse(DepthAlignRing* r, int inUse);

// ---- Live depth-gated ring: the session's start order ----
// The ring's memory is planned once, in initGl (initDepthModel), from what
// nativeInit decided; nothing later can give a ring memory it was not planned
// with. So whether the session is eligible, and at what rate, comes in through
// nativeInit itself, never through a setter called after it.

// nativeInit: 1 when this session plans a ring: local media that asked for
// frame-exact depth, or Dreama Host's live depth-gated ring (a stream).
int depthAlignInitEligible(int localMedia, int alignedEligible, int liveDepthGated);
// nativeInit: the content rate the ring is planned and scheduled for.
float depthAlignInitFps(int liveDepthGated, float liveGateFps, int streamFps);
// initDepthModel: the ring's slots (0: not eligible, or over the VRAM cap; then
// *outOverCap says which). Same plan as depthAlignPlanRingMemory at 1x speed.
int depthAlignInitRingSlots(int eligible, int videoW, int videoH, int depthW, int depthH,
                            float fps, int* outW, int* outH, size_t* outBytes,
                            int* outOverCap);

#define DEPTH_ALIGN_GATED_STATE_OFF      0  // not asked for (every session but Dreama Host)
#define DEPTH_ALIGN_GATED_STATE_WAITING  1  // asked for, the depth model is not up yet (3D off so far)
#define DEPTH_ALIGN_GATED_STATE_READY    2  // has its memory, not holding frames now (3D off, depth not flowing)
#define DEPTH_ALIGN_GATED_STATE_ACTIVE   3  // holding frames for their own depth
#define DEPTH_ALIGN_GATED_STATE_MISSING  4  // asked for and the model is up, but no memory was planned
#define DEPTH_ALIGN_GATED_STATE_OVER_CAP 5  // asked for, the source does not fit the VRAM cap
#define DEPTH_ALIGN_GATED_STATE_GL_FAILED 6 // asked for and planned, its GL objects could not be made
// What the live depth-gated ring is doing, for the one-time log and the
// player's on-device check (XrRenderer.getGatedRingStatus). overCap: the plan
// did not fit the VRAM cap; glFailed: the ring cannot be used (set with
// overCap too, or alone for a GL or allocation failure).
int depthAlignGatedState(int liveGated, int depthModelReady, int ringSlots, int minSlots,
                         int overCap, int glFailed, int inUse);
// nativeInit: the state before the first render loop (WAITING when asked for,
// so the player never reads OFF for a ring that is on its way).
int depthAlignGatedInitState(int liveDepthGated);
const char* depthAlignGatedStateName(int state);
// Hold (ms, bucket floor) at the given percentile of a window's held frames, or -1 with none.
int depthAlignGatedHoldPercentileMs(const DepthAlignStats* st, int percent);

// Look-ahead scene-cut helper for aligned mode: resets BOTH per-texel EMA and
// range EMA on the very first frame of a new shot (DEPTH_CUT_JUMP), saving the
// previous range so a 1-frame flash returning to the old shot restores it.
typedef struct {
    DepthRange savedRange;
    int hasSavedRange;
    int pendingJump;
} DepthAlignCutState;

void depthAlignCutReset(DepthAlignCutState* s);
// Given the cut flags for the current capture (DEPTH_CUT_JUMP / DEPTH_CUT_CONFIRMED)
// and whether aligned mode is active, returns the reset bitmask (DEPTH_RESET_*) to
// apply to this frame and optionally restores range on a rejected 1-frame flash.
int depthAlignCutResolve(DepthAlignCutState* s, int alignedActive, int cutFlags,
                         int returnedToBefore, DepthRange* range);

#endif
