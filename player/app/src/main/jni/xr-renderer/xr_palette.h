// Controller-mounted & pinnable VR Quick Palette spatial math, raise-to-show
// state machine, near-ray 1-Euro filter / 60 ms lookback / 32 px release-lock /
// 4 cm snap band / vertical centerline snap, pose filter, ray-hand-only haptics,
// left-handed discovery, hand-tracking palm-up & poke, and fade/dimming controller
// (ux-spec.md §6.3-§6.5, §8 #42-#47).
// Pure C with zero GL, Android, or OpenXR runtime calls so host unit tests
// verify every angle, hysteresis, dwell, filter, lookback, and transition deterministically.

#ifndef XR_PALETTE_H
#define XR_PALETTE_H

#include <stdint.h>
#include "xr_math.h"
#include "xr_shared.h"

// ============================================================================
// Tunable spatial, ergonomic, raise-to-show & near-ray constants (待头显验证)
// Centralized here so headset tuning modifies a single header.
// ============================================================================

// Physical panel size (metres): 20 x 15 cm hand-mounted; 32 x 24 cm steady front-floating
#define PALETTE_W_M                         0.20f
#define PALETTE_H_M                         0.15f
#define PALETTE_STEADY_DIST_M               0.62f
#define PALETTE_STEADY_DROP_DEG             12.0f
#define PALETTE_STEADY_SCALE                1.60f
#define PALETTE_STEADY_W_M                  (PALETTE_W_M * PALETTE_STEADY_SCALE)
#define PALETTE_STEADY_H_M                  (PALETTE_H_M * PALETTE_STEADY_SCALE)

// Default side-held hand-mount geometry in controller GRIP space (matching
// xr_hand.c and xr_controller.c; falls back to aim space only if grip is unavailable):
// - Panel sits beside/in front of the left hand (mirrored across X for the right hand)
//   like a small tablet held by its lower inner edge, tilted 42 deg toward the user so it
//   faces the eyes comfortably at chest height while keeping near-ray & poke ergonomic.
// - Nearest edge is at +4.8 cm (bottom edge centre at x = +14.8 cm for 20 cm width),
//   clearing controller.room (>= 22.3 mm) and all non-hold hand poses (>= 15.8 mm) by at
//   least PALETTE_HAND_CLEARANCE_M (1.5 cm).
// - Panel normal tilts 42 deg from grip +Y toward +Z: n = (0, cos42, sin42).
// - Panel up (text up) points forward-up: u = (0, sin42, -cos42); right = grip +X (no roll).
// - Panel centre = bottom + (H/2) * u.
// - Rigidly attached at predictedDisplayTime with zero multi-frame lag (no eye-correction
//   pivot and no orientation LPF).
#define PALETTE_HAND_CLEARANCE_M            0.015f
#define PALETTE_MOUNT_BOTTOM_X_CM_DEFAULT   14.8f
#define PALETTE_MOUNT_BOTTOM_Y_CM_DEFAULT   1.0f
#define PALETTE_MOUNT_BOTTOM_Z_CM_DEFAULT   0.1f
#define PALETTE_MOUNT_TILT_DEG_DEFAULT      42.0f
#define PALETTE_MOUNT_SCALE_DEFAULT         1.0f

// Clamping bounds for live mount tuning (debug.dreama.palette.gripmount)
#define PALETTE_MOUNT_X_CM_MIN             -25.0f
#define PALETTE_MOUNT_X_CM_MAX              25.0f
#define PALETTE_MOUNT_Y_CM_MIN             -5.0f
#define PALETTE_MOUNT_Y_CM_MAX              30.0f
#define PALETTE_MOUNT_Z_CM_MIN             -30.0f
#define PALETTE_MOUNT_Z_CM_MAX              15.0f
#define PALETTE_MOUNT_TILT_DEG_MIN         -30.0f
#define PALETTE_MOUNT_TILT_DEG_MAX          120.0f
#define PALETTE_MOUNT_SCALE_MIN             0.5f
#define PALETTE_MOUNT_SCALE_MAX             1.5f

// Hand-tracking palm-up mount: 6 cm above palm center (§6.3, 待头显验证)
#define PALETTE_HAND_MOUNT_UP_M             0.06f
// Rigid mount — disabled eye-correction (0 deg) and orientation LPF (0 s, <= 1 frame lag)
#define PALETTE_EYE_CORRECT_MAX_DEG         0.0f
#define PALETTE_EYE_LPF_TAU_S               0.0f
// Uncorrected normal-to-eye cull angle (§6.3: lowered from 60 deg to 50 deg)
#define PALETTE_CULL_ANGLE_DEG              50.0f

// G5b Raise-to-show hysteresis thresholds (§6.3, §8 #42, 待头显验证)
// Enter requires ALL conditions held for 250 ms (300 ms hand tracking);
// Exit fires when ANY condition exceeds exit threshold for 400 ms (1000 ms while active).
#define PALETTE_RAISE_GAZE_ENTER_DEG        30.0f
#define PALETTE_RAISE_GAZE_EXIT_DEG         40.0f
#define PALETTE_RAISE_NORM_ENTER_DEG        35.0f
#define PALETTE_RAISE_NORM_EXIT_DEG         50.0f
#define PALETTE_RAISE_DIST_MIN_ENTER_M      0.20f
#define PALETTE_RAISE_DIST_MAX_ENTER_M      0.60f
#define PALETTE_RAISE_DIST_MIN_EXIT_M       0.15f
#define PALETTE_RAISE_DIST_MAX_EXIT_M       0.70f
// In front of a near picture the far ends come in (paletteRaiseDistMaxEnterM); the near ends
// come in with them so the entering window stays at least this deep (at 0.25 m it was 1.25 cm,
// 0.20..0.2125 m), down to PALETTE_RAISE_DIST_FLOOR_M, the staying one keeping its margin
#define PALETTE_RAISE_DIST_MIN_WINDOW_M     0.10f
#define PALETTE_RAISE_DIST_FLOOR_M          0.10f
#define PALETTE_RAISE_HAND_VEL_MAX_MS       0.35f
#define PALETTE_RAISE_HAND_ANG_MAX_DEGS     90.0f
#define PALETTE_RAISE_HEAD_ANG_MAX_DEGS     60.0f
#define PALETTE_RAISE_STEADY_WIN_NS         150000000LL
#define PALETTE_RAISE_ENTER_DWELL_NS        250000000LL
#define PALETTE_RAISE_HAND_ENTER_DWELL_NS   300000000LL
#define PALETTE_RAISE_EXIT_DWELL_NS         400000000LL
#define PALETTE_RAISE_ACTIVE_EXIT_DWELL_NS  1000000000LL
#define PALETTE_RAISE_RECENT_EDIT_NS        1500000000LL
#define PALETTE_RAISE_TRACK_LOSS_FREEZE_NS  300000000LL
#define PALETTE_DRAG_TRACK_LOSS_CAP_NS      2000000000LL
#define PALETTE_RAISE_POST_FADE_BLOCK_NS    300000000LL
#define PALETTE_RAISE_OTHER_HAND_COOL_NS    500000000LL
#define PALETTE_RAISE_STARTUP_COOL_NS       1000000000LL
#define PALETTE_RAISE_B_DISMISS_DROP_NS     1000000000LL
#define PALETTE_RAISE_SCALE_MIN             0.96f

// Left-handed discovery: 3 presses of inactive mount-hand trigger within 3 s (§6.3)
#define PALETTE_LEFTHAND_WINDOW_NS          3000000000LL
#define PALETTE_LEFTHAND_PRESS_COUNT        3

// Control Bar 「调整」 / ≡-when-lowered pinned placement (待头显验证)
#define PALETTE_PIN_DIST_M                  0.50f
#define PALETTE_PIN_DROP_DEG                20.0f
// Re-opening keeps previous pinned pose if within ±60 deg of gaze
#define PALETTE_REOPEN_PIN_MAX_DEG          60.0f

// Motion & fade timings (§5.6, §6.3, 待头显验证): 150 ms fade-in, 250 ms fade-out, 200 ms fly
#define PALETTE_FLY_NS                      200000000LL
#define PALETTE_OPEN_FADE_NS                150000000LL
#define PALETTE_CLOSE_FADE_NS               250000000LL
// Opacity while adjusting screen (§6.3)
#define PALETTE_DIM_ALPHA                   0.40f

// Near-ray visual distance hysteresis (beam width & cursor dot size only — NO cursor snapping!)
#define PALETTE_NEAR_ENTER_DIST_M           0.30f
#define PALETTE_NEAR_EXIT_DIST_M            0.38f
// F2: Single light 1-Euro cursor filter in panel-local texel coordinates (applied uniformly to
// both near and far palette rays on raw un-filtered aim poses).
// minCutoff = 8.0 Hz, beta = 0.08 (dCutoff = 1.0 Hz):
//   worst-case effective lag tau = 1/(2*pi*8) = 19.9 ms at rest;
//   ~10.0 ms at 100 px/s (~2 cm/s), ~5.0 ms at 300 px/s (~6 cm/s).
#define PALETTE_NEAR_1EURO_MIN_CUTOFF       8.0f
#define PALETTE_NEAR_1EURO_BETA             0.08f
// Press lookback ring (retained for debug-only hand-tracking poke)
#define PALETTE_NEAR_LOOKBACK_NS            60000000LL
#define PALETTE_HAND_POKE_LOOKBACK_NS       80000000LL
#define PALETTE_LOOKBACK_MAX_AGE_NS         120000000LL
#define PALETTE_LOOKBACK_CAP                16
// Release-lock hitbox expansion: 32 texel (~0.6 cm); keeps a press locked without moving cursor
#define PALETTE_RELEASE_LOCK_PX             32.0f
// Near-ray visual geometry: 0.6 cm (31 texel) cursor dot, half-width beam, 10% tip fade (§6.3)
#define PALETTE_NEAR_CURSOR_M               0.006f
#define PALETTE_NEAR_BEAM_WIDTH_SCALE       0.50f
#define PALETTE_NEAR_BEAM_TIP_ALPHA         0.10f
// Portable XrSpaceLocationFlags bit constants matching OpenXR 1.0 (P4: VALID vs TRACKED)
#define PALETTE_LOC_ORIENTATION_VALID_BIT   (1ULL << 0)
#define PALETTE_LOC_POSITION_VALID_BIT      (1ULL << 1)
#define PALETTE_LOC_ORIENTATION_TRACKED_BIT (1ULL << 2)
#define PALETTE_LOC_POSITION_TRACKED_BIT    (1ULL << 3)
// Hand-tracking index-finger poke & debug-only controller poke thresholds (§6.3, §8 #43)
#define PALETTE_POKE_HOVER_M                0.030f
#define PALETTE_POKE_RELEASE_M              0.010f
#define PALETTE_DEBUG_POKE_PUSH_M           0.015f

// Hand-tracking horizontal row drag distance per discrete step (8 mm, 待头显验证)
#define PALETTE_HAND_DRAG_STEP_M            0.008f

// Palette UI haptics strictly on ray/operating hand (§4.5, §6.3, 待头显验证)
// Mount hand NEVER vibrates so the panel does not shake in the user's hand.
#define PALETTE_HAPTIC_LAND_MS              5
#define PALETTE_HAPTIC_LAND_AMP             0.15f
#define PALETTE_HAPTIC_ROW_MS               5
#define PALETTE_HAPTIC_ROW_AMP              0.20f
#define PALETTE_HAPTIC_TICK_MS              8
#define PALETTE_HAPTIC_TICK_AMP             0.22f
#define PALETTE_HAPTIC_CLICK_MS             15
#define PALETTE_HAPTIC_CLICK_AMP            0.50f
#define PALETTE_HAPTIC_DETENT_MS            15
#define PALETTE_HAPTIC_DETENT_AMP           0.50f
#define PALETTE_HAPTIC_LIMIT_MS             10
#define PALETTE_HAPTIC_LIMIT_AMP            0.40f
#define PALETTE_HAPTIC_LIMIT_GAP_MS         60

// Palette hit classification
#define PALETTE_HIT_NONE      0
#define PALETTE_HIT_DEADZONE  1
#define PALETTE_HIT_TAB       2
#define PALETTE_HIT_PIN       3
#define PALETTE_HIT_DRAGBAR   4
#define PALETTE_HIT_ROW       5
#define PALETTE_HIT_OTHER     6
// The transport's dock over the palette's top edge round the viewer, py
// from -DOCK_TEX_H to 0 (paletteSetDock)
#define PALETTE_HIT_DOCK      7

// Palette animation modes
#define PALETTE_ANIM_NONE          0
#define PALETTE_ANIM_TO_PINNED     1
#define PALETTE_ANIM_TO_HAND       2

#define PALETTE_MOTION_CAP         16

typedef struct {
    int64_t timeNs;
    Vec3 pos;
    XrQuaternionf orient;
} PaletteMotionSample;

typedef struct {
    int64_t timeNs;
    XrQuaternionf orient;
    float scalarRateDegS;
} PaletteHeadSample;

typedef struct {
    int64_t timeNs;
    float px;
    float py;
    int valid;
} PaletteCursorSample;

// M3: Per-hand session latch for runtimes that never report POSITION_TRACKED/ORIENTATION_TRACKED.
// Until TRACKED is seen on a hand, VALID is treated as tracked; once TRACKED is ever seen on that
// hand, optical TRACKED bits are required. modeLogged tracks which mode was logged (0/1/2).
#define PALETTE_TRACK_MODE_NONE        0
#define PALETTE_TRACK_MODE_VALID_ONLY  1
#define PALETTE_TRACK_MODE_TRACKED_BIT 2

typedef struct {
    int trackedSeen[2];
    int modeLogged[2];
} PaletteTrackingLatch;

// Controller hand-mount tuning parameters in controller GRIP space (default in
// release, live-tunable in debug via debug.dreama.palette.gripmount).
typedef struct {
    float bottomYCm; // grip +Y of bottom edge centre, cm [-5..30], default 1.0
    float bottomZCm; // grip +Z of bottom edge centre, cm [-30..15] (negative = forward), default +0.1
    float tiltDeg;   // normal tilt from grip +Y toward +Z, deg [-30..120] (0=flat, 90=upright), default 42
    float sizeScale; // uniform panel size multiplier [0.5..1.5], default 1.0
    float xCm;       // lateral offset of bottom edge centre, cm [-25..25] (mirrored on right hand), default 14.8
} PaletteMountParams;

// Diagnostic relative transform aim -> grip (logged as "depth3d: grip-in-aim")
typedef struct {
    XrQuaternionf quat; // canonical relative rotation aim -> grip: conj(aim) * grip (w >= 0)
    Vec3 posInAim;      // grip origin expressed in aim frame (m)
    Vec3 gripXInAim;    // grip +X axis expressed in aim frame
    Vec3 gripYInAim;    // grip +Y axis expressed in aim frame
    Vec3 gripZInAim;    // grip +Z axis expressed in aim frame
} PaletteGripInAim;

// S10 Q4: Pure-C cross-thread playback-start mailbox drained onto PaletteState on the render thread.
typedef struct {
    int playbackStarted;
    int markEdited;
} PalettePlaybackMailbox;

typedef struct {
    int open;
    int pinned;
    int onRightHand;      // 0 = left hand (default), 1 = right hand (mirrored)
    int handTrackingMode; // 1 = operating in hand tracking
    PaletteMountParams mount; // Active hand-mount parameters (defaults unless tuned in debug)

    // G5b raise-to-show & debug-only experimental flags
    int raiseToShowEnabled;    // 1 by default (controllers, §3.8, §6.3)
    int debugPokeEnabled;      // 0 by default (debug builds only: controller poke, §8 #43)
    int debugHandRaiseEnabled; // 0 by default (debug builds only: hand-tracking palm-up raise, P1)
    int debugHandPokeEnabled;  // 0 by default (debug builds only: hand-tracking index poke, P2)
    int shownByRaise;          // 1 when currently raised by hand/palm gesture or landed raised
    int sliderDraggingActive;  // 1 while controller slider drag is active (extends tracking-loss freeze cap to 2 s, P3)
    int lastWantVisible;       // logical visibility from last pose/fade step (Q5/Q6)

    int hasLastPinned;
    XrPosef pinnedPose;
    // The picture's viewing distance when it can be near enough to matter
    // (local playback, world locked, out of a room), else 0; set by the caller
    // each frame. Whatever is shown in front of the face (the pinned palette, the
    // one raised on the hand, one dragged about) stays in front of it,
    // screenHeadUiDistM of it, as it is drawn over it.
    float screenViewDistM;
    // The pinned palette's size against its own: pulled in nearer than
    // PALETTE_PIN_DIST_M in front of a near picture, it shrinks with the distance
    // so it covers the same angle. 0 or 1 is its own size; one pinned where it
    // stood (from the hand) keeps its own. Pinned out at farPinDistM it grows
    // the same way, above 1.
    float pinScale;
    // How far in front the palette opens pinned for a controller with the
    // picture round the viewer (IMMERSIVE_PALETTE_PIN_DIST_M), else 0; set by
    // the caller each frame. Hand tracking keeps PALETTE_PIN_DIST_M, within
    // reach of the fingers. pinFar: the pinned spot is one of those, which is
    // not reused where it is not wanted, and once the picture is flat is
    // brought in front of it if it is past it (paletteFollowFarPin).
    float farPinDistM;
    int pinFar;

    int animMode;
    int64_t animStartNs;
    XrPosef animFromPose;
    // The size against its own it flies from, and is at while it flies, so
    // one going between the hand and a far pin grows or shrinks on the way
    float animFromScale;
    float animScale;

    // Eye-correction orientation low-pass filter state
    int lpfValid;
    XrQuaternionf lpfOrient;

    // Current rendered pose & fade state
    int poseValid;
    XrPosef currentPose;
    float fadeAlpha;
    int fadeRunning;
    int fadeTarget;
    int64_t fadeStartNs;
    float fadeStartAlpha;

    // G5b raise-to-show dwell, cooldown, tracking-loss freeze, and post-fade guard
    int raiseEnterTracking;
    int64_t raiseEnterSinceNs;
    int raiseExitTracking;
    int64_t raiseExitSinceNs;
    int bDismissPending;
    int64_t bDismissDropSinceNs;
    int64_t suppressUntilNs;
    int64_t otherHandBusyUntilNs;
    int64_t lastEditNs;
    int64_t trackLostSinceNs;
    int64_t fadeOutStartNs;
    int fadeOutPoseValid;
    XrPosef fadeOutLastPose;

    // Rolling 150 ms mount-hand pose ring for steadiness velocity checks
    PaletteMotionSample motionRing[PALETTE_MOTION_CAP];
    int motionHead;
    int motionCount;

    // Rolling 150 ms head orientation/rate ring for smoothed headTurnRate (Q7)
    PaletteHeadSample headMotionRing[PALETTE_MOTION_CAP];
    int headMotionHead;
    int headMotionCount;

    // Left-handed discovery (3 mount-hand trigger presses within 3 s while hand palette visible)
    int prevMountRawTrigger;
    int64_t mountTrigTimesNs[PALETTE_LEFTHAND_PRESS_COUNT];
    int mountTrigCount;
    int leftHandHintEmitted;

    // Hover hysteresis state (last interior hit zone)
    int hoverZone;
    int hoverIndex; // tab index 0..3 or row index 0..3
    float hoverPx;
    float hoverPy;

    // G5b near-ray 1-Euro filter, 60 ms lookback ring, release-lock & ray-hand haptics
    int activeRaySrc; // currently tracked pointing source (-1 if none, Q3)
    int nearRayActive;
    EuroState nearFilterPx;
    EuroState nearFilterPy;
    PaletteCursorSample lookbackRing[PALETTE_LOOKBACK_CAP];
    int lookbackHead;
    int lookbackCount;
    int prevHitOnPanel;
    int prevTargetZone;
    int prevTargetIndex;

    // Discrete press-and-release lock (32 texel = 0.6 cm expansion, 60 ms lookback)
    int pressLockActive;
    int pressLockHand;
    int pressLockZone;
    int pressLockIndex;
    float pressLockPx;
    float pressLockPy;

    // The transport's dock over the top edge, this frame (paletteSetDock):
    // whether it is up, so the face reaches DOCK_TEX_H texels higher, and
    // whether a press on its track drags it; and whether the slider drag
    // going on is that track's rather than a row's
    int dockShown;
    int dockScrub;
    int sliderOnDock;

    // Fingertip / debug-controller direct poke state & dedicated lookback ring (P2/Q2)
    int pokeActive;
    int pokePressed;
    int pokeFrontArmed; // 1 only after hovering on +Z front side before crossing plane (P2)
    PaletteCursorSample pokeLookbackRing[PALETTE_LOOKBACK_CAP];
    int pokeLookbackHead;
    int pokeLookbackCount;

    // Grip / hand-tracking reposition drag state
    int dragging;
    int dragByGrip;
    XrPosef dragStartAim;
    XrPosef dragStartPose;
    // A far pin's size when its drag began, the most it grows back to as it
    // goes out again (paletteStepDrag)
    float dragStartScale;

    // Hand-tracking horizontal row value drag state (8 mm / step)
    int handRowDragging;
    int handRowIdx;
    Vec3 handRowAnchor;
    float handRowAccumM;

    // M3: Per-hand session tracking-bit latches (controller aim/grip & hand-tracking palm)
    PaletteTrackingLatch aimTrackLatch;
    PaletteTrackingLatch gripTrackLatch;
    PaletteTrackingLatch palmTrackLatch;
} PaletteState;

typedef struct {
    int visible;           // 1 if layer should be submitted this frame
    int inputAllowed;      // 1 if ray hit-testing & stick controls are active
    XrPosef pose;
    float alpha;           // final colorScale alpha (includes 40% screen-adjust dimming)
    float scale;           // 0.96 -> 1.0 during 150 ms raise fade-in, else 1.0
    int dimFallback;       // 1 if dimmed AND colorScaleSupported == 0 (Java redraws at 40%)
    int justShownByRaise;  // 1-frame pulse when raise-to-show brings palette up
    int postFadeClickGuard;// 1 while inside 300 ms post-fade-out click-through guard
} PaletteRenderPose;

typedef struct {
    int zone;          // PALETTE_HIT_*
    int index;         // tab 0..3 or row 0..3, else -1
    int rowAdjustable; // 1 if zone == PALETTE_HIT_ROW and row bit is set in activeRowMask
    int nearRay;       // 1 when near-ray mode active
    int isPoke;        // 1 when hit via fingertip or debug controller poke
    float u;           // normalized [0..1] (may be outside [0..1] in deadzone/snap band)
    float v;           // normalized [0..1]
    float cursorU;     // visual cursor U (clamped to [0..1] in 4 cm snap band)
    float cursorV;     // visual cursor V (vertically snapped to target centerline when inside target)
    float px;          // texture pixel X [0..1024]
    float py;          // texture pixel Y [0..768]
} PaletteHit;

typedef struct {
    XrPosef headPose;
    int headWorldOrientValid;  // 1 if headWorldOrient holds world-space head orientation (Q7)
    XrQuaternionf headWorldOrient;
    XrPosef gripPose;          // controller grip OR palm pose in hand-tracking mode
    int gripValid;             // 1 if POSITION_VALID | ORIENTATION_VALID (renderable)
    int gripTracked;           // 1 if POSITION_TRACKED | ORIENTATION_TRACKED (optically tracked, P4)
    int handTracking;          // 1 if operating with hands
    int palmOpen;              // 1 if hand is open (not fist / not pinching) in hand-tracking mode
    float headTurnRateDegS;    // optional scalar head angular speed override (smoothed over 150 ms, Q7)
    int otherHandBusy;         // 1 if other hand trigger/grip held (screen adjust/drag/scrub)
    int systemOverlayActive;   // 1 if session lost focus / system menu / guardian showing
    int rayOnPalette;          // 1 if ray currently on palette (extends exit dwell to 1000 ms)
    int sliderDragging;        // 1 if trigger dragging a slider on palette (freezes exit; 2 s cap on tracking loss)
    int64_t nowNs;
} PaletteRaiseIn;

void paletteInit(PaletteState* st);
void paletteSetHand(PaletteState* st, int onRightHand);
void paletteSetRaiseToShow(PaletteState* st, int enabled);
void paletteSetDebugPoke(PaletteState* st, int enabled);
void paletteSetDebugHandRaise(PaletteState* st, int enabled);
void paletteSetDebugHandPoke(PaletteState* st, int enabled);
// P4: separates VALID (renderable frozen pose) from TRACKED (optical tracking required for freeze/hide)
void paletteClassifyLocationFlags(uint64_t locationFlags, int* outValid, int* outTracked);
// M3: Per-hand session-latched classification: until TRACKED is seen on `hand`, VALID counts as tracked.
// Returns PALETTE_TRACK_MODE_VALID_ONLY (1) or PALETTE_TRACK_MODE_TRACKED_BIT (2) ONCE when the hand's
// effective mode enters/upgrades so the caller can log once; returns 0 on subsequent unchanged frames.
void paletteTrackingLatchReset(PaletteTrackingLatch* latch);
int paletteClassifyLocationFlagsForHand(PaletteTrackingLatch* latch, int hand,
                                        uint64_t locationFlags, int* outValid, int* outTracked);
// Q6: logical hand-mounted shown state (excludes fade-out alpha / angle-culled frames)
int paletteIsHandLogicallyShown(const PaletteState* st);
// Q8/S9: longitudinal opacity along near-ray beam [0=hand .. 1=panel tip], fading smoothly to 10% at tip
float paletteNearBeamAlongAlpha(float along01);
// S9: Orientation-independent near-ray beam strip generator & quad pose builder.
// The RGBA strip places the hand->tip alpha fade strictly along +X (width) and a Y-symmetric Gaussian
// cross-section along Y (height), so runtime vertical texture flip (v -> 1-v) is an exact identity.
// The quad builder sets local +X = normalize(end - start) (hand=-W/2, tip=+W/2) with +Z facing head.
void paletteFillNearBeamStripRgba(unsigned char* outRgba, int width, int height);
void paletteBuildNearBeamQuad(Vec3 start, Vec3 end, Vec3 head, float beamWidth,
                              XrPosef* outPose, float* outQuadW, float* outQuadH);
// S10 Q4: Pure-C playback-start / edit mailbox helpers shared by JNI enqueue, xr_input drain & tests.
void paletteMailboxPostPlaybackStart(PalettePlaybackMailbox* mb);
void paletteMailboxPostMarkEdited(PalettePlaybackMailbox* mb);
int paletteMailboxDrain(PalettePlaybackMailbox* mb, PaletteState* st, int64_t nowNs);
int paletteMountHand(const PaletteState* st);
int paletteOpHand(const PaletteState* st);

// Returns 1 when `hand` is the hand holding a hand-mounted palette in
// controller mode (its ray, trigger, and grip are disabled per §6.3).
int paletteShouldSuppressHand(const PaletteState* st, int hand, int handTracking);

// Returns 1 when palette visibility requires both controller models & ray awake (§6.3).
int paletteShouldShowControllers(const PaletteState* st, const PaletteRenderPose* rp);

// Returns 1 when `hand` should blend into the palette-edge pinch-hold pose in hand mode:
// the palette is open, hand-mounted (not pinned), visible, fading in/held, and mounted on `hand`.
int paletteShouldHoldHandPose(const PaletteState* st, const PaletteRenderPose* rp, int hand);

// Samples the palette (and, when includeDock != 0, the transport dock strip directly
// above its top edge) on a gridSteps x gridSteps grid against [aabbLo, aabbHi] in the
// same coordinate frame, returning the minimum Euclidean distance in metres (0.0f on intersection).
float paletteCardDistanceToAabb(XrPosef palettePose, float widthM, float heightM, int includeDock,
                                Vec3 aabbLo, Vec3 aabbHi, int gridSteps);

// Hand-mount tuning parameter helpers (pure C, allocation-free, host-tested)
PaletteMountParams paletteDefaultMountParams(void);
PaletteMountParams paletteClampMountParams(PaletteMountParams params);
// Parses "bottomY_cm,bottomZ_cm,tilt_deg,size_scale[,x_cm]"; returns 1 if valid, 0 if empty/invalid
// (in which case *out receives built-in defaults).
int paletteParseMountParams(const char* str, PaletteMountParams* out);
void paletteSetMountParams(PaletteState* st, PaletteMountParams params);
float paletteWidthM(const PaletteState* st);
float paletteHeightM(const PaletteState* st);
void paletteComputeGripInAim(XrPosef aimPose, XrPosef gripPose, PaletteGripInAim* out);
// Reconstructs a controller GRIP pose when grip drops out and only AIM is valid:
// composes aimPose * cachedGripInAim for exact zero-jump continuity when a runtime
// grip-in-aim offset has been seen for this hand, or applies a built-in default
// aim->grip offset (landing near the ~20-deg aim viewing angle) when grip has never
// been valid yet.
XrPosef paletteResolveGripFallbackFromAim(XrPosef aimPose, const XrPosef* cachedGripInAim,
                                          int hasCachedGripInAim);

// Pure spatial pose calculators
// Single parameterized hand/palm mount pose function (NULL params = built-in defaults)
XrPosef paletteComputeHandBasePoseWithParams(XrPosef gripPose, int onRightHand, int handTracking,
                                             const PaletteMountParams* params);
// Uncorrected base hand/palm pose using built-in defaults
XrPosef paletteComputeHandBasePose(XrPosef gripPose, int onRightHand, int handTracking);
XrPosef paletteComputeHandPose(XrPosef gripPose, Vec3 headPos, int onRightHand,
                               XrQuaternionf* lpfOrient, int* lpfValid, float dt);
XrPosef paletteComputeUprightPose(Vec3 position, Vec3 headPos);
XrPosef paletteComputeBarOpenPose(XrPosef headPose);
// The same at distM in front of the eyes
XrPosef paletteComputeBarOpenPoseAt(XrPosef headPose, float distM);
// How far in front of the eyes the pinned palette opens: PALETTE_PIN_DIST_M, or
// nearer to stay in front of a near picture
float palettePinDistM(const PaletteState* st);
// The raise-to-show distance window, the entering and the staying limits,
// brought in to stay in front of a near picture; the near ones come in with the far
// ones so the window stays PALETTE_RAISE_DIST_MIN_WINDOW_M deep
float paletteRaiseDistMaxEnterM(const PaletteState* st);
float paletteRaiseDistMaxExitM(const PaletteState* st);
float paletteRaiseDistMinEnterM(const PaletteState* st);
float paletteRaiseDistMinExitM(const PaletteState* st);
float paletteNormalAngleDeg(XrPosef palettePose, Vec3 headPos);
float paletteGazeAngleDeg(XrPosef palettePose, XrPosef headPose);
int paletteWithinReopenCone(XrPosef pinnedPose, XrPosef headPose);

// G5b raise-to-show & lifecycle hooks (§6.3)
void paletteMarkEdited(PaletteState* st, int64_t nowNs);
void paletteOnPlaybackStartOrRecenter(PaletteState* st, int64_t nowNs);
void paletteOnSystemOverlay(PaletteState* st, int64_t nowNs);
// Returns 1 on the frame raise-to-show newly reveals the hand palette
int paletteRaiseStep(PaletteState* st, const PaletteRaiseIn* in);
// Tracks 3 presses of inactive mount-hand trigger within 3 s -> returns 1 once (§6.3)
int paletteTrackMountTrigger(PaletteState* st, int handVisible, int rawMountTriggerDown,
                             int handTracking, int64_t nowNs);

// State transitions (§6.3)
void paletteOpenFromMenu(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                         int gripValid, int handTracking, int64_t nowNs);
void paletteOpenFromBar(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs);
// Round the viewer, where the bar's controls are on the palette: a press with
// nothing up brings it in front, as from the bar, but never shuts it, the
// bar's palette button toggling where this only opens. Shut, on the hand, or
// pinned out of the way it comes in front (1); already there, or flying
// there, it stays (0).
int paletteSummon(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs);
void paletteTogglePin(PaletteState* st, Vec3 headPos, int handTracking, int64_t nowNs);
void paletteClose(PaletteState* st, int64_t nowNs);
// F1 ≡ short press:
// - pinned -> fly back to hand
// - hidden (!raiseToShowEnabled) -> if tracked, re-enable & show on hand (*outUnhid=1); else toast
// - on hand & visible -> pin in place at exact current pose
// - untracked -> do nothing, set *outUntrackedToast = 1
void paletteHandleMenuShortPress(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                                 int gripTracked, int handVisible, int handTracking,
                                 int64_t nowNs, int* outUnhid, int* outUntrackedToast);
// F1 ≡ long press (0.8 s): toggles palette visibility (1 = shown, 0 = hidden completely)
int paletteHandleMenuLongPress(PaletteState* st, int64_t nowNs);
// F1 / A10 B button: pinned -> fly back to hand if tracked (else toast & stay pinned, same as ≡);
// hand-tracking / hidden -> close; hand-mounted -> ignored (returns 0)
int paletteHandleBButton(PaletteState* st, Vec3 headPos, int gripTracked,
                         int handTracking, int64_t nowNs, int* outUntrackedToast);

// Dragging (grip detach/drag or hand-tracking tab-bar drag). A palette pinned
// out far (pinFar) keeps the angle it covers as it goes, its size following
// the distance from the eyes down to its own and back up to what it had
// (dragStartScale); brought in to its own size it is a near pin after.
void paletteStartDrag(PaletteState* st, XrPosef aimPose, Vec3 headPos, int byGrip, int64_t nowNs);
void paletteStepDrag(PaletteState* st, XrPosef curAimPose, Vec3 headPos);
void paletteEndDrag(PaletteState* st);

// Each frame, with farPinDistM and screenViewDistM as the caller set them:
// while the picture is flat (farPinDistM not out past PALETTE_PIN_DIST_M), a
// palette open and pinned out far (pinFar, left from round the viewer) that is
// past the picture flies in front of it by the half-metre rule
// (palettePinDistM), its size easing to its own; one in front of the picture
// stays until the picture is brought past it. Not while dragged or closed.
// Called by paletteGluePreStep.
void paletteFollowFarPin(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs);

// Per-frame pose, fly-back, 50-deg cull (when not driven by raise), fade & dimming step
void paletteStepPoseAndFade(PaletteState* st, XrPosef headPose, XrPosef gripPose,
                            int gripValid, int gripTracked, int handTracking, int screenAdjustActive,
                            float dt, int64_t nowNs, int colorScaleSupported,
                            PaletteRenderPose* out);

// Exact ray hit-test against [0..1] x [0..1] panel bounds (F2: zero snap band, zero sticky hover)
void paletteRayHit(PaletteState* st, XrPosef palettePose, XrPosef aimPose,
                   int activeRowMask, PaletteHit* out);

// F2: Exact mouse-like ray hit-test with light 1-Euro cursor smoothing (8.0 Hz, beta 0.08)
// and zero snapping (no 4 cm snap band, no vertical centerline snap, no sticky hover).
void paletteNearRayStep(PaletteState* st, XrPosef palettePose, XrPosef aimPose,
                        int activeRowMask, float dt, int64_t nowNs, PaletteHit* out);

// Samples cursor position `lookbackNs` earlier from the lookback ring (fallback to current)
void paletteLookbackSample(const PaletteState* st, int64_t nowNs, int64_t lookbackNs,
                           float fallbackPx, float fallbackPy, float* outPx, float* outPy);

// Checks whether a point (px, py) stays within the pressed target expanded by 32 texel (0.6 cm)
int paletteInsideReleaseLock(int zone, int idx, float px, float py);

// Round the viewer, each frame ahead of the glue: whether the transport's
// dock is up over the palette's top edge (its face then reaches up to
// py = -DOCK_TEX_H, PALETTE_HIT_DOCK), and whether a press on its seek track
// takes hold and drags like a slider rather than clicking on release
void paletteSetDock(PaletteState* st, int shown, int scrub);
// The face's top and bottom in the palette's v (0 at its top edge, 1 at the
// bottom): above 0 by the dock's height while it is up
float paletteFaceVMin(const PaletteState* st);
// The dock's height in the palette's metres at its present size
float paletteDockHeightM(const PaletteState* st);
// Where a point lands in texels, zone and index, as every hit test here
// classifies it (tabs, pin, top bar, rows, the dock above)
void paletteClassifyPoint(const PaletteState* st, float px, float py, int* outZone, int* outIdx);
// Whether a press at (px, py) on the dock is on its seek track while it can
// be dragged
int paletteDockTrackPressAt(const PaletteState* st, float px, float py);

// Checks whether a trigger click within 300 ms of fade-out start lands over the last palette pose
int paletteFadeOutBlocksClick(const PaletteState* st, XrPosef aimPose, int64_t nowNs);

// Hand-tracking index-finger poke (3 cm hover, plane crossing press, 1 cm retract release)
// or debug-only controller poke (1.5 cm push or trigger = click)
int palettePokeStep(PaletteState* st, XrPosef palettePose, Vec3 tipPos, int tipValid,
                    int activeRowMask, int isDebugController, int triggerDown,
                    int64_t nowNs, PaletteHit* outHit, int* outPressEdge, int* outReleaseEdge);

// Hand-tracking horizontal row value drag (8 mm per discrete step)
int paletteHandRowDragStep(PaletteState* st, int pinchingOnRow, int rowIdx,
                           Vec3 handPos, Vec3 paletteRight);

// Predicate matching xr_layers.c single-layer submission
int paletteShowLayer(int localMedia, int paletteVisible, int paletteArtReady, float alpha);
// The transport's dock over the palette round the viewer goes up with the
// palette's own layer, once its first sheet is in a chain made for it
int paletteShowDock(int paletteLayerShown, int dockArtReady, int dockChainMade);

// Predicate matching xr_layers.c passthrough dimmer submission (strictly localMedia only)
int paletteShowDimmerLayer(int localMedia, int roomOn, int passthrough,
                           int passthroughDim, int dimmerArtReady);

// Whether depth model inference should run (false for native SBS/OU or after depthGaveUp)
int paletteNeedsDepthInference(int stereoMode, int stereoLive, int stereoSourceFormat,
                               int depthGaveUp);

// Whether the video eye-buffer swapchain needs double width (videoWidth * 2).
int paletteNeedStereoSwapchain(int localMedia, int stereoMode, int stereoLive,
                               int stereoSourceFormat, int depthGaveUp);

// Coalesces multiple palette haptic requests within one frame by priority
// (LIMIT > DETENT/CLICK > TICK/ROW > LAND > NONE).
int paletteMergeHaptic(int currentKind, int incomingKind);

// Aspect-ratio heuristic separating Half-SBS (<=2.55) from Full-SBS (>=2.67) and
// Full-OU (<=1.20) from Half-OU (>=1.33) for standard 4:3 / 16:9 / 2.39:1 sources.
#define PALETTE_FULL_SBS_MIN_RATIO 2.60f
#define PALETTE_FULL_OU_MAX_RATIO  1.25f

// Effective per-eye display height / width ratio accounting for Full-SBS & Full-OU.
float paletteVideoHeightOverWidth(int videoW, int videoH, int stereoSourceFormat);

// Per-hand release latch preventing phantom trigger/grip edges when palette-hand
// suppression lifts while a button is still physically held down.
typedef struct {
    int triggerWaitRelease[2];
    int gripWaitRelease[2];
} PaletteSuppressLatch;

void paletteSuppressLatchReset(PaletteSuppressLatch* latch);

void paletteStepSuppressLatch(int suppressed, int rawTriggerDown, float rawTriggerVal,
                              float rawGripVal, float pressOff,
                              int* triggerLatch, int* gripLatch,
                              int* outBlockTrigger, int* outBlockGrip);

// ---- Pure-C glue matching xr_input.c updateLocalPalettePre / Post / stick mirror ----

typedef struct {
    XrPosef headPose;
    int headWorldOrientValid;
    XrQuaternionf headWorldOrient;
    XrPosef gripPose;
    int gripValid;
    int gripTracked;
    int handTracking;
    int palmOpen;
    float headTurnRateDegS;
    int otherHandBusy;
    int systemOverlayActive;
    int rayOnPaletteLastFrame;
    int sliderDragging;
    int screenAdjustActive;
    int colorScaleSupported;
    float dt;
    int64_t nowNs;
    int closeRequested;
    int barOpenRequested;
    // paletteSummon: the immersive summon press, which opens and never shuts
    int summonRequested;
    int pinToggleRequested;
    int rawTriggerDown[2];
    float rawTriggerVal[2];
    float rawGripVal[2];
    float pressOff;
} PalettePreGlueIn;

typedef struct {
    PaletteRenderPose renderPose;
    int clearActiveDrags;
    int hapticKind;
    int suppressRay[2];
    int blockTrigger[2];
    int blockGrip[2];
    int shownByRaisePulse;
    int leftHandHintPulse;
    int shouldShowControllers;
} PalettePreGlueOut;

void paletteGluePreStep(PaletteState* st, PaletteSuppressLatch* latch,
                        const PalettePreGlueIn* in, PalettePreGlueOut* out);

typedef struct {
    XrPosef headPose;
    int handTracking;
    int screenAdjustActive;
    int grabMode;
    // bits 0..3: adjustable rows; bits 4..7: continuous slider rows; bits 8..11: those of them
    // that are a chip and a short track (PALETTE_FLOAT_SLIDER_*), whose chip is a click
    int activeRowMask;
    float dt;
    int64_t nowNs;
    float pressOn;
    float pressOff;
    int canPoint[3];
    int aimValid[3];
    XrPosef aimPoses[3];
    int triggerDown[3];
    int triggerEdge[3];
    int triggerRelease[3];
    float grabVal[2];
    int grabDown[2];
    Vec3 handDragPos[2];
    int indexTipValid[2];
    Vec3 indexTipPos[2];
    int dragHand;
    int sliderDragging;
    int sliderHand;
    PaletteRenderPose renderPose;
} PalettePostGlueIn;

typedef struct {
    PaletteHit hit;
    int claimed;
    int claimedHand;
    int claimedHover; // HOVER_PALETTE or HOVER_PALETTE_DEADZONE
    float claimedU;
    float claimedV;
    int clickState;   // 0=none, 1=committed click / slider start, 2=slider hold
    float clickPx;    // exact lookback-resolved click px when clickState == 1
    float clickPy;    // exact lookback-resolved click py when clickState == 1
    int rowStep;
    int valueEditHint;// 1 only for continuous value drags (slider hold / hand row drag), NEVER tab/pin clicks (Q7)
    int hapticKind;
    int hapticHand;   // ALWAYS operating/ray hand, NEVER mount hand (§6.3)
    int clickSound;
    int swallowHand;  // -1 if none, else src index
    int nearRayActive;
    int postFadeSwallowed;
    int nextDragHand;
    int nextSliderDragging;
    int nextSliderHand;
    XrPosef updatedPose;
    int poseUpdated;
} PalettePostGlueOut;

void paletteGluePostStep(PaletteState* st, const PalettePostGlueIn* in, PalettePostGlueOut* out);
// The step pressed or stepped something that can change a setting (a click, a slider press, a
// hand row step), as against hovering or dragging what was already pressed
int paletteGlueOutIsEdit(const PalettePostGlueOut* out);

// Mirrors operating vs palette-hand sticks when palette is open on right hand (§6.3).
void paletteGlueMirrorSticks(const PaletteState* st, const int profileIsController[2],
                             float leftX, float leftY, int leftStickClick,
                             float rightX, float rightY, int rightStickClick,
                             float* outOpX, float* outOpY, int* outOpStickClick,
                             float* outPalX, float* outPalY);

// Steady front-floating Quick Console (0.62 m ahead of eyes, -12 deg down, 32 x 24 cm,
// always facing the viewer with zero wrist wobble).
XrPosef paletteComputeSteadyFrontPose(XrPosef headPose, float distM);
void paletteToggleSteadyFront(PaletteState* st, XrPosef headPose, int handTracking, int64_t nowNs);

// Applies a local-playback B-button decision to the palette: pinned -> fly back to hand if tracked
// (or stay pinned + toast if untracked, matching ≡); hand-mounted -> ignored. Returns 1 if handled.
int paletteGlueApplyCloseOnB(PaletteState* st, int isClosePaletteB, Vec3 headPos,
                             int gripTracked, int handTracking, int64_t nowNs,
                             int* outClearDrags, int* outUntrackedToast);

#endif
