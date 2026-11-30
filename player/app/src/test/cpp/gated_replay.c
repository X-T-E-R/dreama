// Replays a Dreama Host arrival trace through the renderer's own live
// depth-gated ring (xr_depthalign.c, the code the headset runs), in the order
// the headset runs it, to measure how frames and their Mac depth meet:
//
//   nativeInit:      depthAlignInitEligible / depthAlignInitFps (Dreama Host:
//                    a stream, not local media, with the live gate)
//   initDepthModel:  depthAlignInitRingSlots for the stream's size
//   each 72 Hz loop (XrRenderer.onDrawFrame, then nativeRenderFrame):
//     latch the newest decoded picture (older ones that tick are lost, as with
//       a SurfaceTexture) -> depthAlignPushFrameGated (nativeAlignIngestGated)
//     drainGatedDepth: a depth that is here is captured and its map is READY
//       readyTicks loops later; one not here GATED_LATE_GRACE past the bound
//       is given up on (late)
//     syncDepthAlignState: configure, depthAlignMarkDepthReadyAt, lag samples
//     depthAlignSelectPresentAt -> depthAlignSelectGated (tick = display period)
//   every 100 ms (DreamaHostPlayerActivity.gateStep): the lags go through the
//     hold bound estimator (HoldBoundEstimator, same rule) for the next bound.
//
// What is modelled rather than run: the decode time (fixed), the depth
// thread's turnaround (readyTicks, two capture pairs), the latch, and the
// display tick (no dropped compositor frames). What is run: every rule of the
// ring, at the size and rate nativeInit and initDepthModel plan it for. The trace comes from DreamaHostAppInteropTest
// (DREAMA_INTEROP_TRACE_OUT) against a real Mac host:
//
//   # dreama-host gated trace v1
//   stream <w> <h> <fps> <depthW> <depthH> <depthFps> [<depthCap>]
//                  depthFps: depth maps received per second over the trace's
//                  video span, rounded; depthCap: the Mac's STREAM_STARTED
//                  depthFps (0 = no cap; older traces leave it out)
//   v <frameId> <hasDepth 0|1> <arrival us>     one per video frame received
//   d <frameId> <arrival us>                    one per depth map received
//
// make -C app/src/test/cpp replay TRACE=/path/to/trace prints the figures.

#include <inttypes.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "xr_depthalign.h"

#define REPLAY_MS 1000000LL
#define REPLAY_MAX_FRAMES 20000
#define REPLAY_EST_SAMPLES 32
#define REPLAY_EST_MIN 8
#define REPLAY_EST_CAP_NS (60 * REPLAY_MS)
#define REPLAY_LATE_GRACE_NS (50 * REPLAY_MS)   // XrRenderer.GATED_LATE_GRACE_NS
#define REPLAY_GATE_PERIOD_NS (100 * REPLAY_MS) // DreamaHostPlayerActivity.GATE_PERIOD_MS
#define REPLAY_DEPTH_PAIRS 2                    // XrRenderer's capture pairs
#define REPLAY_PENDING_MAX 16                   // XrRenderer.GATED_PENDING_MAX

typedef struct {
    int64_t frameId;
    int hasDepth;
    int64_t arrivalNs;
    int64_t depthNs;      // when its depth came (-1: never)
} ReplayFrame;

typedef struct {
    int width, height, fps, depthW, depthH, depthFps, depthCap;
    int depthMaps;        // d lines read
    int count;
    ReplayFrame frames[REPLAY_MAX_FRAMES];
} ReplayTrace;

typedef struct {
    int frames;           // video frames in the trace
    int announced;        // of them, with a depth announced
    int slots;            // ring slots planned (start order)
    int presented, exact, held, fallback, between, forced, latchLost;
    int holdP50Ms, holdP95Ms;   // held frames (bucket floor), -1 with none
    double meanPictureDelayMs;  // present - arrival over all presented frames
    double lagP50Ms;            // ingest -> READY over all lag samples
    double finalBoundMs;
    double finalHoldEwmaMs;     // what the sound is delayed by
    int64_t spanMs;
} ReplayResult;

// HoldBoundEstimator (GatedDepth.kt): clamp(median of the last 32 lags + one
// frame, one frame, 60 ms); 2 frames until 8 lags are in.
typedef struct {
    int64_t ring[REPLAY_EST_SAMPLES];
    int count, next;
    int64_t frameNs;
} ReplayHoldEst;

static int cmpI64(const void* a, const void* b) {
    int64_t x = *(const int64_t*)a, y = *(const int64_t*)b;
    return x < y ? -1 : (x > y ? 1 : 0);
}

static void replayEstAdd(ReplayHoldEst* e, int64_t lag) {
    e->ring[e->next] = lag > 0 ? lag : 0;
    e->next = (e->next + 1) % REPLAY_EST_SAMPLES;
    if (e->count < REPLAY_EST_SAMPLES) e->count++;
}

static int64_t replayClamp(int64_t v, int64_t lo, int64_t hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static int64_t replayEstBound(const ReplayHoldEst* e) {
    int64_t floorNs = e->frameNs;
    int64_t cap = REPLAY_EST_CAP_NS > floorNs ? REPLAY_EST_CAP_NS : floorNs;
    if (e->count < REPLAY_EST_MIN) {
        return replayClamp(2 * e->frameNs, floorNs, cap);
    }
    int64_t s[REPLAY_EST_SAMPLES];
    memcpy(s, e->ring, sizeof(s[0]) * (size_t)e->count);
    qsort(s, (size_t)e->count, sizeof(s[0]), cmpI64);
    int64_t m = (e->count % 2 == 1) ? s[e->count / 2]
            : (s[e->count / 2 - 1] + s[e->count / 2]) / 2;
    return replayClamp(m + e->frameNs, floorNs, cap);
}

static int cmpFrameArrival(const void* a, const void* b) {
    const ReplayFrame* x = a;
    const ReplayFrame* y = b;
    return x->arrivalNs < y->arrivalNs ? -1 : (x->arrivalNs > y->arrivalNs ? 1 : 0);
}

// Returns 1 when the trace was read with at least one frame.
static int replayLoad(const char* path, ReplayTrace* t) {
    FILE* f = fopen(path, "r");
    if (f == NULL) {
        return 0;
    }
    memset(t, 0, sizeof(*t));
    char line[256];
    while (fgets(line, sizeof(line), f) != NULL) {
        if (line[0] == 'v' && t->count < REPLAY_MAX_FRAMES) {
            long long id, us;
            int hd;
            if (sscanf(line + 1, "%lld %d %lld", &id, &hd, &us) == 3) {
                ReplayFrame* fr = &t->frames[t->count++];
                fr->frameId = id;
                fr->hasDepth = hd ? 1 : 0;
                fr->arrivalNs = (int64_t)us * 1000;
                fr->depthNs = -1;
            }
        }
        else if (line[0] == 's') {
            sscanf(line, "stream %d %d %d %d %d %d %d", &t->width, &t->height, &t->fps,
                   &t->depthW, &t->depthH, &t->depthFps, &t->depthCap);
        }
    }
    // Depths second, matched by frameId (they may come before their frame)
    rewind(f);
    while (fgets(line, sizeof(line), f) != NULL) {
        long long id, us;
        if (line[0] == 'd' && sscanf(line + 1, "%lld %lld", &id, &us) == 2) {
            t->depthMaps++;
            for (int i = 0; i < t->count; i++) {
                if (t->frames[i].frameId == id) {
                    if (t->frames[i].depthNs < 0) t->frames[i].depthNs = (int64_t)us * 1000;
                    break;
                }
            }
        }
    }
    fclose(f);
    qsort(t->frames, (size_t)t->count, sizeof(t->frames[0]), cmpFrameArrival);
    return t->count > 0;
}

typedef struct {
    int slot;
    uint64_t seq;
    int frame;            // index in the trace
    int64_t ingestNs;
    int64_t readyAtNs;    // 0 until captured; READY reported from then on
} ReplayPending;

static void replayAddWindow(DepthAlignStats* sum, const DepthAlignStats* w) {
    sum->windowPresented += w->windowPresented;
    sum->windowExact += w->windowExact;
    sum->windowHeld += w->windowHeld;
    sum->windowFallbacks += w->windowFallbacks;
    sum->windowBetween += w->windowBetween;
    sum->windowForced += w->windowForced;
    sum->windowHoldNsSum += w->windowHoldNsSum;
    for (int i = 0; i < DEPTH_ALIGN_GATED_HIST_MS; i++) {
        sum->windowHoldHistMs[i] += w->windowHoldHistMs[i];
    }
}

// Runs the trace with the given display tick, decode time and depth thread
// turnaround (in loops). Returns 0 when the ring could not be planned.
static int replayRun(const ReplayTrace* t, int64_t tickNs, int64_t decodeNs, int readyTicks,
                     ReplayResult* out) {
    memset(out, 0, sizeof(*out));
    out->frames = t->count;
    for (int i = 0; i < t->count; i++) {
        out->announced += t->frames[i].hasDepth;
    }
    float fps = depthAlignInitFps(1, (float)t->fps, t->fps);
    int eligible = depthAlignInitEligible(/*localMedia*/0, /*alignedEligible*/0, /*liveGated*/1);
    int ringW = 0, ringH = 0, overCap = 0;
    size_t bytes = 0;
    int slots = depthAlignInitRingSlots(eligible, t->width, t->height,
                                        t->depthW > 0 ? t->depthW : 518,
                                        t->depthH > 0 ? t->depthH : 294,
                                        fps, &ringW, &ringH, &bytes, &overCap);
    out->slots = slots;
    int minSlots = fps > 35.0f ? DEPTH_ALIGN_MIN_SLOTS_HIGH_FPS : DEPTH_ALIGN_MIN_SLOTS;
    if (slots < minSlots) {
        return 0;
    }

    static DepthAlignRing ring;
    DepthAlignRing* r = &ring;
    depthAlignInit(r);
    depthAlignSetCapacity(r, slots);
    ReplayHoldEst est;
    memset(&est, 0, sizeof(est));
    est.frameNs = (int64_t)llround(1e9 / (double)(t->fps > 0 ? t->fps : 60));
    int64_t bound = replayEstBound(&est);

    static ReplayPending pend[64];
    int npend = 0;
    static int64_t lagsAll[REPLAY_MAX_FRAMES];
    int nlagsAll = 0;
    DepthAlignStats sum;
    memset(&sum, 0, sizeof(sum));
    double delaySumNs = 0.0;

    int64_t t0 = t->frames[0].arrivalNs;
    int64_t end = t->frames[t->count - 1].arrivalNs + 300 * REPLAY_MS;
    int64_t lastGate = t0;
    int next = 0;
    for (int64_t now = t0; now <= end; now += tickNs) {
        // Java, onDrawFrame: latch the newest decoded picture and ingest it
        int latched = -1;
        while (next < t->count && t->frames[next].arrivalNs + decodeNs <= now) {
            if (latched >= 0) out->latchLost++;
            latched = next++;
        }
        int useRing = depthAlignUseRing(r);
        if (latched >= 0 && useRing) {
            uint64_t seq = 0;
            int needs = t->frames[latched].hasDepth;
            int slot = depthAlignPushFrameGated(r, t->frames[latched].arrivalNs / 1000, now, needs, &seq);
            if (slot >= 0 && r->slots[slot].needsDepth) {
                // queueGatedDepth: 16 waiting at most, the oldest goes (late)
                int waiting = 0, oldest = -1;
                for (int i = 0; i < npend; i++) {
                    if (pend[i].readyAtNs == 0) {
                        if (oldest < 0) oldest = i;
                        waiting++;
                    }
                }
                if (waiting >= REPLAY_PENDING_MAX) {
                    depthAlignMarkDepthSkippedAt(r, pend[oldest].slot, pend[oldest].seq, now, 1);
                    memmove(&pend[oldest], &pend[oldest + 1], sizeof(pend[0]) * (size_t)(npend - oldest - 1));
                    npend--;
                }
                pend[npend].slot = slot;
                pend[npend].seq = seq;
                pend[npend].frame = latched;
                pend[npend].ingestNs = now;
                pend[npend].readyAtNs = 0;
                npend++;
            }
        }
        // drainGatedDepth: capture what is here (while one of the two depth
        // pairs is free; in order, the rest wait for the next loop), give up on
        // what is far too late
        int busy = 0;
        for (int i = 0; i < npend; i++) {
            busy += pend[i].readyAtNs > 0;
        }
        for (int i = 0; i < npend;) {
            ReplayPending* p = &pend[i];
            if (p->readyAtNs > 0) {
                i++;
                continue;
            }
            int64_t dNs = t->frames[p->frame].depthNs;
            if (dNs >= 0 && dNs <= now) {
                if (busy >= REPLAY_DEPTH_PAIRS) {
                    break;
                }
                busy++;
                p->readyAtNs = now + (int64_t)readyTicks * tickNs;
                i++;
                continue;
            }
            if (now - p->ingestNs > bound + REPLAY_LATE_GRACE_NS) {
                depthAlignMarkDepthSkippedAt(r, p->slot, p->seq, now, 1);
                memmove(&pend[i], &pend[i + 1], sizeof(pend[0]) * (size_t)(npend - i - 1));
                npend--;
                continue;
            }
            i++;
        }

        // nativeRenderFrame -> syncDepthAlignState
        depthAlignSetLiveGated(r, 1);
        depthAlignSetGating(r, 1);
        depthAlignSetHoldBoundNs(r, bound);
        depthAlignConfigure(r, eligible, 0, -1, /*stereo*/1, /*live*/1, fps, 1.0f);
        for (int i = 0; i < npend;) {
            if (pend[i].readyAtNs > 0 && pend[i].readyAtNs <= now) {
                depthAlignMarkDepthReadyAt(r, pend[i].slot, pend[i].seq, 0, now);
                memmove(&pend[i], &pend[i + 1], sizeof(pend[0]) * (size_t)(npend - i - 1));
                npend--;
                continue;
            }
            i++;
        }
        depthAlignGatedNoteInUse(r, depthAlignUseRing(r));
        int64_t lags[DEPTH_ALIGN_GATED_LAG_SAMPLES];
        int n = depthAlignTakeLagSamples(r, lags, DEPTH_ALIGN_GATED_LAG_SAMPLES);
        for (int k = 0; k < n; k++) {
            replayEstAdd(&est, lags[k]);
            if (nlagsAll < REPLAY_MAX_FRAMES) lagsAll[nlagsAll++] = lags[k];
        }
        DepthAlignStats w;
        if (depthAlignTakeLogWindow(r, now, &w)) {
            replayAddWindow(&sum, &w);
        }

        DepthAlignDecision d;
        depthAlignSelectPresentAt(r, now, 0, tickNs, &d);
        if (d.presentNow && d.colorSlot >= 0) {
            delaySumNs += (double)(now - r->slots[d.colorSlot].arrivalNs);
        }

        // gateStep, every 100 ms (the samples above are what the ring gave Java)
        if (now - lastGate >= REPLAY_GATE_PERIOD_NS) {
            bound = replayEstBound(&est);
            lastGate = now;
        }
    }
    replayAddWindow(&sum, &r->stats);

    out->presented = sum.windowPresented;
    out->exact = sum.windowExact;
    out->held = sum.windowHeld;
    out->fallback = sum.windowFallbacks;
    out->between = sum.windowBetween;
    out->forced = sum.windowForced;
    out->holdP50Ms = depthAlignGatedHoldPercentileMs(&sum, 50);
    out->holdP95Ms = depthAlignGatedHoldPercentileMs(&sum, 95);
    out->meanPictureDelayMs = sum.windowPresented > 0 ? delaySumNs / sum.windowPresented / 1e6 : 0.0;
    if (nlagsAll > 0) {
        qsort(lagsAll, (size_t)nlagsAll, sizeof(lagsAll[0]), cmpI64);
        out->lagP50Ms = lagsAll[nlagsAll / 2] / 1e6;
    }
    out->finalBoundMs = bound / 1e6;
    out->finalHoldEwmaMs = r->holdEwmaNs / 1e6;
    out->spanMs = (t->frames[t->count - 1].arrivalNs - t0) / REPLAY_MS;
    return 1;
}

static double replayPct(const ReplayResult* res, int n) {
    return res->presented > 0 ? n * 100.0 / res->presented : 0.0;
}

static void replayPrint(const char* label, const ReplayTrace* t, const ReplayResult* res) {
    printf("%s: %dx%d@%d, depth %dx%d@%d, %d ring slots; %d frames (%d announced a depth) over %" PRId64
           " ms -> presented %d: exact %.1f%% held %.1f%% fallback %.1f%% between %.1f%% "
           "(forced %d, latch lost %d), hold p50 %d ms p95 %d ms, depth lag p50 %.1f ms, "
           "bound %.1f ms, mean picture delay %.1f ms, sound delay %.1f ms\n",
           label, t->width, t->height, t->fps, t->depthW, t->depthH, t->depthFps, res->slots,
           res->frames, res->announced, res->spanMs, res->presented,
           replayPct(res, res->exact), replayPct(res, res->held), replayPct(res, res->fallback),
           replayPct(res, res->between), res->forced, res->latchLost, res->holdP50Ms, res->holdP95Ms,
           res->lagP50Ms, res->finalBoundMs, res->meanPictureDelayMs, res->finalHoldEwmaMs);
}

#ifndef GATED_REPLAY_NO_MAIN
int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <trace> [display Hz] [decode ms] [ready loops]\n", argv[0]);
        return 2;
    }
    static ReplayTrace t;
    if (!replayLoad(argv[1], &t)) {
        fprintf(stderr, "could not read a trace from %s\n", argv[1]);
        return 1;
    }
    double hz = argc > 2 ? atof(argv[2]) : 72.0;
    double decodeMs = argc > 3 ? atof(argv[3]) : 6.0;
    int ready = argc > 4 ? atoi(argv[4]) : 1;
    ReplayResult res;
    if (!replayRun(&t, (int64_t)llround(1e9 / hz), (int64_t)llround(decodeMs * 1e6), ready, &res)) {
        fprintf(stderr, "the ring could not be planned for %dx%d@%d (%d slots)\n",
                t.width, t.height, t.fps, res.slots);
        return 1;
    }
    char label[64];
    snprintf(label, sizeof(label), "gated replay (%.0f Hz, decode %.0f ms, ready +%d)", hz, decodeMs, ready);
    replayPrint(label, &t, &res);
    return 0;
}
#endif
