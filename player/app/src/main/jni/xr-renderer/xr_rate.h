// Which display refresh rate to ask the runtime for, whether the frame loop
// is holding the rate it is on, and how often the depth model runs, which is
// cut before the display rate is. Plain arithmetic over the list of rates the
// runtime offers and the frame loop's clock, with no OpenXR calls and no
// context, so the host tests reach all of it.

#ifndef XR_RATE_H
#define XR_RATE_H

#include <stdint.h>

#include "xr_shared.h"

// Runtimes report 90.0 and 119.88 alike, so rates this close are the same one
#define RATE_TOLERANCE 0.5f
// The frame budget never pushes the display below this. A stream asking for
// less than it still gets its own rate.
#define RATE_FLOOR_HZ 72.0f
// The most rates kept from the runtime's list
#define RATE_MAX 16
// The highest rate the debug property can force
#define RATE_KNOB_MAX 240

// The frame loop's own frame times are judged a window at a time. A rate is
// only stepped down after this many windows in a row over its period, so one
// slow moment, a scene cut or a room loading, never costs the session its rate.
#define RATE_WINDOW_NS INT64_C(2000000000)
#define RATE_OVER_WINDOWS 3
// Windows thrown away after the rate, the 3D or the focus changes: the change
// itself costs a frame or two, and that is not what is being measured
#define RATE_SETTLE_WINDOWS 1
// Fewer warps than this in a window and its GPU time is not trusted. A desktop
// standing still sends next to no frames.
#define RATE_MIN_GPU_SAMPLES 30
// A frame loop that misses more than this share of the refreshes is not
// holding the rate either, whatever each warp measures on its own: a GPU kept
// busy end to end makes every frame late without any one of them being slow.
// Past it the loop's own pace, the time between the frames it submits, counts
// as its frame time. The odd miss at a scene cut stays well under it.
#define RATE_MISSED_PERCENT 10

// What one window said
#define RATE_WINDOW_FILLING  0
#define RATE_WINDOW_SETTLING 1
#define RATE_WINDOW_HELD     2
#define RATE_WINDOW_SLIPPING 3
#define RATE_WINDOW_OVER     4

// The offered rate matching hz, or 0 when the runtime has no such rate
float rateOffered(float hz, const float* rates, int count);

// The rate for a stream at fps: its own if offered; else, with multiples set,
// the lowest offered rate that is a whole multiple of it, which shows every
// frame for the same number of refreshes; else the nearest offered rate above
// it, else the highest offered. 0 with nothing offered or no fps.
float rateForStream(float fps, const float* rates, int count, int multiples);

// Whether hz is an integer multiple >= 2 of fps (e.g. 90 for 30, 72 for 24)
int rateIsMultiple(float hz, float fps);

// Resolves effective stream fps: uses floatFps (e.g. 29.97 / 23.976 / 59.94)
// only when round(floatFps) == intFps so a defaulted aligned fps (e.g. 30.0
// when ExoPlayer reports no frame rate) never overrides the real stream fps.
float rateEffectiveStreamFps(int intFps, float floatFps);

// The next offered rate below hz that is still at least floorHz, or 0 when
// there is none
float rateStepDown(float hz, const float* rates, int count, float floorHz);

// The rate to ask for. The stream's rate with the 3D warp off, a whole
// multiple of it where the stream's own is not offered. With 3D on, when an
// integer multiple of the stream rate is offered (e.g. 90 Hz for 30 fps,
// 72 Hz for 24 fps, 120 Hz for 60 fps when offered), rateForStream already
// chooses the lowest offered multiple so rateChoose holds it even when over
// budget (degrading depth maps/s instead of stepping down to an uneven cadence).
// When no integer multiple is offered (e.g. 25/50/60 fps on {72,90}) or the
// stream runs at an exact high rate (90/120 fps), steps down one offered rate
// at a time down to RATE_FLOOR_HZ.
float rateChoose(float fps, const float* rates, int count, int warpOn, float heldHz,
                 float frameMs);

// Whether the session's display rate has settled, after which a change is
// news worth a toast: a throttle, a step down, a forced rate. It has once the
// session has drawn a focused frame and its first request has landed, was in
// force already, or was given up on; with nothing asked for, the focused frame
// is enough. Once settled it stays so, whatever is asked for later.
int rateSettled(int settled, int focusedFrame, float asked, int confirmed);

// Per-refresh GPU accumulator slots for sequence-keyed stage queries. Queries
// complete asynchronously within a few refreshes of submission, so 32 slots
// comfortably keep every in-flight refresh open until all its stages land.
#define RATE_BUDGET_SEQ_SLOTS 32

typedef struct {
    uint64_t seq;
    int64_t totalNs;
    int hasWarp;
} RateGpuRefresh;

typedef struct {
    int64_t startNs;
    int settle;
    int overWindows;
    // The frame loop's own time from xrBeginFrame to xrEndFrame
    int64_t cpuTotalNs;
    long cpuFrames;
    // Legacy non-sequenced GPU accumulators (warp + room, kept for callers/tests
    // that do not supply a per-refresh sequence number)
    int64_t gpuTotalNs;
    long gpuFrames;
    int64_t roomTotalNs;
    long roomFrames;
    // Per-refresh sequence-keyed GPU accumulators: sums all stages that ran on
    // each refresh, then averages over warp refreshes (or all refreshes with any
    // GPU stage when no warp ran in the window).
    RateGpuRefresh seqSlots[RATE_BUDGET_SEQ_SLOTS];
    int64_t seqWarpTotalNs;
    long seqWarpCount;
    int64_t seqAnyTotalNs;
    long seqAnyCount;
    // Display refreshes the frame loop was not there for
    long missed;
    // What the last full window measured, for the log line. The frame time
    // is the slowest of the three that count.
    float cpuMs;
    float gpuMs;
    float paceMs;
    float frameMs;
    long lastMissed;
    long lastFrames;
    long lastGpuFrames;
} RateBudget;

// Starts measuring again from now, throwing the next settle windows away
void rateBudgetStart(RateBudget* b, int64_t nowNs, int settle);
void rateBudgetCpu(RateBudget* b, int64_t frameNs);
void rateBudgetGpu(RateBudget* b, int64_t gpuNs);
void rateBudgetRoom(RateBudget* b, int64_t gpuNs);
void rateBudgetGpuStage(RateBudget* b, uint64_t frameSeq, int64_t gpuNs, int isWarp);
void rateBudgetMissed(RateBudget* b, long refreshes);

// Called once a frame. Says RATE_WINDOW_FILLING until a window is full, then
// what that window's frame time said against the period of hz: thrown away,
// held, slipping (over, but not yet for RATE_OVER_WINDOWS in a row), or over,
// which is the call to step down. The window's numbers stay in the budget for
// the log until the next one is full.
int rateBudgetTick(RateBudget* b, int64_t nowNs, float hz);

// The depth model's rate, in maps a second, DEPTH_RATE_MIN to DEPTH_RATE_MAX.
// The preference sets the most it may run at, and the frame loop captures by
// time rather than by frame count, so a 120 fps stream costs the model what a
// 60 fps one does.

// After a cut the budget is given this long to show it before the next move
#define DEPTH_HOLD_NS 10000000000LL
// The budget has to hold this long without a break before the rate climbs a
// step. Any cut that arrives before a step up has held for DEPTH_RAISE_HELD_NS
// (120 s, or the current wait when longer) doubles the wait before the next
// raise attempt, up to DEPTH_RECOVER_MAX_NS (240 s); once a step up holds at
// the ceiling for that long, the wait goes back to DEPTH_RECOVER_NS.
#define DEPTH_RECOVER_NS 30000000000LL
#define DEPTH_RECOVER_MAX_NS 240000000000LL
#define DEPTH_RAISE_HELD_NS 120000000000LL

// The preference's value in range
int depthRateClamp(int perSecond);

// When the next capture is due, and when the gate last saw a new frame
typedef struct {
    int64_t dueNs;
    int64_t lastNs;
} DepthGate;

// Whether the new frame in hand at nowNs is the one to capture for a rate of
// perSecond. Captures come a period apart counted from when each was due, not
// from when it was taken, so the rate holds on average whatever the frame
// rate, and the frame nearest the due time is the one taken. A gate more than
// a period behind starts again from now rather than catching up in a burst.
int depthGateDue(DepthGate* g, int64_t nowNs, int perSecond);

// A capture taken at nowNs regardless of the gate, as when the 3D comes back
// on, which the next one is then counted from
void depthGateTaken(DepthGate* g, int64_t nowNs, int perSecond);

// What the governor did with a judged window or a notice from the runtime
#define DEPTH_MOVE_NONE    0
// The depth target halved
#define DEPTH_MOVE_CUT     1
// Doubled again, up to the preference
#define DEPTH_MOVE_RAISED  2
// Over budget, but within DEPTH_HOLD_NS of a cut that has yet to show
#define DEPTH_MOVE_HOLDING 3
// Over budget with the depth target already at DEPTH_RATE_MIN, or no model
// running to cut: the display rate's turn to step down
#define DEPTH_MOVE_DISPLAY 4
// The last step up held DEPTH_RAISE_HELD_NS, so the wait went back to
// DEPTH_RECOVER_NS
#define DEPTH_MOVE_RAISE_HELD 5

// The depth rate spent before the display rate. Over budget, the target is
// halved first, down to DEPTH_RATE_MIN, each cut held DEPTH_HOLD_NS before
// another; only past that does the display step down. After recoverNs (30 s
// initially) of uninterrupted held windows, the target climbs back one step
// at a time (e.g. 5->10->20) up to the preference. Any budget cut while a
// raise has not yet held for DEPTH_RAISE_HELD_NS doubles the recovery wait up
// to DEPTH_RECOVER_MAX_NS (240 s). Reset on a new playback session (keeping
// the current target while throttled).
typedef struct {
    // The preference and what the gate runs at now, maps a second
    int cap;
    int target;
    // When the target was last cut, 0 for never
    int64_t cutNs;
    // Since when every judged window has held, 0 for not holding
    int64_t heldSinceNs;
    // The runtime says a CPU or GPU domain is throttled, which keeps the
    // target from climbing
    int throttled;
    // The held budget the next step up waits for, and when the last step up
    // was, 0 once it has been judged
    int64_t recoverNs;
    int64_t raisedNs;
} DepthGovernor;

void depthGovernorStart(DepthGovernor* g, int cap);

// Resets recovery backoff and timers for a new playback session. While the
// runtime throttle flag is still set, keeps the current reduced target instead
// of jumping back up to the cap.
void depthGovernorResetSession(DepthGovernor* g);

// A new preference, mid session or at its start. A different one starts the
// governor again at it, the recovery wait forgotten, and returns 1; the same
// one changes nothing and returns 0.
int depthGovernorSetCap(DepthGovernor* g, int cap);

// The most the target climbs back to: the preference cap.
int depthGovernorCeiling(const DepthGovernor* g);

// The recovery wait after a step up fails: doubled, up to DEPTH_RECOVER_MAX_NS
int64_t depthRecoverBackoff(int64_t waitNs);

// A judged window from rateBudgetTick at nowNs. live says the depth model is
// running, with the 3D on: without it there is nothing to cut or raise.
int depthGovernorWindow(DepthGovernor* g, int64_t nowNs, int verdict, int live);

// A performance notice from the runtime: worse when a domain moved to a
// warning or worse, throttled while any domain is still off normal. A throttle
// cuts like a budget miss, held the same way; it never steps the display.
int depthGovernorThrottle(DepthGovernor* g, int64_t nowNs, int worse, int throttled, int live);

#endif
