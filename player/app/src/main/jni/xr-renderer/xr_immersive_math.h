// The sums behind immersive (VR180 / VR360 equirect) playback, kept apart from
// GL and OpenXR so the host tests can check them. The sphere's own frame is the
// one the picture is authored in: -Z is the middle of the picture, +X its right
// and +Y up, the same axes OpenXR gives a pose. The frame's texture coordinates
// are the upright ones every pass here uses: s across to the right, t up, both
// 0..1 over the whole decoded frame (the driver's matrix is applied after).

#ifndef XR_IMMERSIVE_MATH_H
#define XR_IMMERSIVE_MATH_H

#include "xr_shared.h"

#include <stdint.h>

// A rectangle of the frame in upright texture coordinates
typedef struct {
    float s0;
    float t0;
    float sw;
    float th;
} ImmersiveRect;

// Whether a projection code is one of the immersive ones
int immersiveProjectionValid(int projection);

// The part of the decoded frame one eye sees. Side by side has the left eye in
// the left half; over/under has it in the top half (t from 0.5 up), which is
// how every VR180 and VR360 file packs them. eyeSwap hands each eye the other
// half, as the flat picture's swap does. Mono is the whole frame for both.
ImmersiveRect immersiveEyeRect(int layout, int eye, int eyeSwap);

// How far across the sphere the picture reaches either side of its middle:
// a quarter turn for a 180, half a turn for a 360
float immersiveHalfSpan(int projection);

// A direction in the sphere's frame (any length but zero) to the picture's
// own 0..1 coordinates: u across the projection's span from its left edge, v
// from the bottom pole up. Returns 0, with u and v still set, for a direction
// the picture does not cover (behind a 180).
int immersiveDirToUv(int projection, float dx, float dy, float dz, float* u, float* v);

// The same direction straight to the frame, through one eye's rectangle
int immersiveDirToFrame(int projection, ImmersiveRect rect, float dx, float dy, float dz,
                        float* s, float* t);

// The heading of a head orientation (x, y, z, w): the yaw about +Y that turns
// -Z to where the head faces, flattened to the floor. Straight up or down the
// face's direction says nothing about heading, so the top of the head, which
// then points the way the face would, is read instead.
float immersiveHeadingFromOrientation(float qx, float qy, float qz, float qw);

// A rotation of yaw about +Y as a quaternion (x, y, z, w)
void immersiveYawQuat(float yaw, float out[4]);

// A direction in the world turned into the frame of a sphere whose middle has
// been put at the given yaw
void immersiveWorldToSphere(float yaw, const float in[3], float out[3]);

// The angles an XrCompositionLayerEquirect2KHR takes for a projection
void immersiveLayerAngles(int projection, float* centralHorizontal, float* upperVertical,
                          float* lowerVertical);

// The texels of the video's own image one eye's layer shows. The flat
// picture's plain draw puts the whole frame at the image's origin at its own
// size, upright (rows from the bottom, as GL has them and as the layer's
// rectangle is read), so each eye is its part of the frame there. With two
// eyes inset texels come off both ends across the way they are split, so the
// compositor's filter never reads the other eye and both lose the same.
void immersiveChainEyeTexels(int layout, int eye, int eyeSwap, int frameW, int frameH,
                             int inset, int* x, int* y, int* w, int* h);

// The most either side of the compositor's sphere's chain is made, whatever
// the runtime and GL would take: an 8K frame in full, and nothing bigger
#define IMMERSIVE_CHAIN_MAX 8192

// The size of the chain the compositor's sphere reads a decoded frame of
// srcW x srcH from: the frame's own, or where it is wider or taller than
// maxW / maxH (0 for no limit of their own) or IMMERSIVE_CHAIN_MAX, scaled
// down to fit with its shape kept, to even texels. 0 x 0 for a frame of no
// size, which leaves the chain as it is.
void immersiveChainSize(int srcW, int srcH, int maxW, int maxH, int* w, int* h);

// An angle brought round into -pi..pi
float immersiveWrapAngle(float a);

// The system's recentre turns the local space. What the head faced at
// headYaw in the old space is at the returned heading in the new one, whose
// own forward was at spaceYaw in the old: the picture's middle goes there, so
// it is where the head faces, as the recentre meant, from the frame the new
// space takes over.
float immersiveRecentredYaw(float headYaw, float spaceYaw);

// The panel nobody sees that the subtitles, the bar and the pointer go
// against with the picture round the viewer: this far, and this wide as an
// angle from there, whatever the screen is set to (巨幕, a room).
//
// Far, because most of a 180 or 360 picture is far: watching it the eyes are
// all but parallel, and anything near makes them converge to read it and
// diverge again after. At 2.5 m that was 1.44 degrees of vergence (0.4
// dioptres) to put on and take off at every glance; at 8 m it is 0.45
// (0.125 D), inside the 15 to 30 arcminutes of fusion slack. Not farther:
// past about 10 m the gain is a few hundredths of a degree, while the ray
// from the hand gets long and its end harder to hold still. The width keeps
// the same 50 degrees, so everything on it is as big to the eye as it was
// (the bar's texture is about 32 texels a degree, the subtitles' about 29,
// both over the display's 20 or so pixels a degree).
//
// What it gives up: a stereo film's near subject (someone a metre or two from
// the camera) is seen nearer than the panel, and the panel is drawn over it
// all the same, so the subtitles and the bar cover something the eyes put in
// front of them. That is a known trade, for the far scene the eyes rest on
// most of the time; the dim under the controls makes it quieter, and the
// viewer can move the panel on the palette (字幕距离, from MIN_M to MAX_M) to
// set the two against each other for their own eyes.
#define IMMERSIVE_PANEL_DIST_M IMMERSIVE_UI_DIST_DEFAULT_M
#define IMMERSIVE_PANEL_DIST_MIN_M IMMERSIVE_UI_DIST_MIN_M
#define IMMERSIVE_PANEL_DIST_MAX_M IMMERSIVE_UI_DIST_MAX_M
#define IMMERSIVE_PANEL_FOV_DEG 50.0f

// The distance to hang it at, from what the viewer asked for: the default
// for nothing (0), a negative or a non-number, else held within MIN_M to MAX_M
float immersivePanelDistClamp(float distM);

// Its width in metres at a distance
float immersivePanelWidthM(float distM);

// Where it hangs: level, distM from the anchor (where the head was as the
// picture was centred) toward heading yaw, its face turned back to the anchor.
// pos is x, y, z and quat x, y, z, w.
void immersivePanelPlace(float yaw, float distM, const float anchor[3], float pos[3],
                         float quat[4]);

// The panel raised or lowered with the picture (pitchRad, + up), still
// distM from the anchor and facing it, on the line through the picture's
// middle, so the subtitles keep their place under it
void immersivePanelPlacePitched(float yaw, float pitchRad, float distM, const float anchor[3],
                                float pos[3], float quat[4]);

// ---- What the viewer sets for their own eyes (the palette's 舒适 tab) ----
//
// Each is a turn of a sphere, so none of them moves anything nearer or
// farther than the film has it and none bends the picture: the two eyes'
// pictures turned apart (parallaxDeg > 0, 推远: what is filmed is seen
// farther off) or together (< 0, 拉近), in total, half to each eye about the
// vertical; the right eye's turned up (verticalDeg > 0) against the left's,
// half each about the horizontal, the one thing a rig's misalignment leaves
// that eyes cannot fuse past a few arcminutes; the whole picture raised
// (pitchDeg > 0) about the horizontal through the viewer, for a viewer lying
// back or looking down; and turned clockwise to the viewer (rollDeg > 0)
// about the line of sight through its middle, for a horizon that is not
// level. The per eye turns are taken in the picture's own frame, where a rig
// misaligns, before it is levelled and raised; a mono film has one picture
// for both eyes and none of them.
typedef struct {
    float parallaxDeg;
    float verticalDeg;
    float pitchDeg;
    float rollDeg;
} ImmersiveComfort;

// Each held within its +-MAX_DEG (IMMERSIVE_COMFORT_*), a non-number 0
void immersiveComfortClamp(ImmersiveComfort* c);

// The sphere's orientation (x, y, z, w) for one display eye (0 left, 1 right):
// the heading's turn, the raise, the level, then that eye's share of the two
// apart and the two up. A null c, or all zero, is the heading alone, as
// immersiveYawQuat; stereo 0 leaves the per eye shares out.
void immersiveComfortQuat(float yaw, const ImmersiveComfort* c, int eye, int stereo,
                          float out[4]);

// A direction turned back by the inverse of q (x, y, z, w): from the world
// into the frame of a sphere put at q
void immersiveQuatRotateInv(const float q[4], const float in[3], float out[3]);

// What hangs off the head round the viewer (the notices and the readouts)
// goes as far as the panel, at the size to the eye it has at its own
// distance: a thing baseWidthM wide at baseDistM, out at the panel's distM
float immersiveHeadUiWidthM(float baseWidthM, float baseDistM, float distM);

// The palette pinned in front of the eyes for a controller, round the viewer:
// out at 2 m rather than half a metre, a quarter of the focus (0.5 D for 2),
// grown with the distance so it covers the same angle. A palette raised by a
// tracked hand stays where the hand can poke it.
#define IMMERSIVE_PALETTE_PIN_DIST_M 2.0f

// Whether something is up for the viewer to point at round the viewer, which
// the ray and the dim follow. The ray (and its dot) is drawn only then, so a
// hand moving in the lap never puts a line across the picture: the bar (its
// error card too), an open panel, a grab, or the palette in use. The palette
// is in use while it is pointed at or dragged, or looked at (in from ENTER
// degrees off the gaze, out past EXIT, so a look on the edge of it does not
// flicker the ray); pinned, or raised by a tracked hand, while it is within
// HELD_LOOK degrees of the gaze, the palette's own cull angle
// (PALETTE_CULL_ANGLE_DEG): one pinned behind the viewer, or a hand left up
// while they look away, dims nothing and draws no ray.
#define IMMERSIVE_PALETTE_LOOK_ENTER_DEG 30.0f
#define IMMERSIVE_PALETTE_LOOK_EXIT_DEG 40.0f
#define IMMERSIVE_PALETTE_HELD_LOOK_DEG 50.0f

typedef struct {
    int transportShown;
    int modalOpen;
    int grabbing;
    int paletteShown;
    int palettePinned;
    int paletteHovered;
    int paletteDragging;
    int paletteHandMode;
    // Between the head's forward and the palette, negative when not known
    float paletteGazeDeg;
} ImmersiveUiIn;

typedef struct {
    int lookingAtPalette;
    // Out: the palette was in use on the last step (the dim and the ray)
    int paletteInUse;
    // Out: the ray was on the palette, or it was being dragged, on the last
    // step. A look alone is not, as a palette pinned under the gaze is looked
    // at whenever the viewer looks ahead.
    int paletteAimed;
} ImmersiveUiState;

void immersiveUiReset(ImmersiveUiState* st);

// One input frame: 1 when something is up to point at
int immersiveUiStep(ImmersiveUiState* st, const ImmersiveUiIn* in);

// Whether the bar is drawn and taken as a target this frame round the
// viewer. Its controls are on the palette's dock there (play, seek, the error
// card's retry and back), so it never is, but for a session the dock's chain
// could not be made in, where it is Java's word as on a flat picture.
int immersiveBarShown(int transportShown, int dockFailed);

// With nothing up, a press of the trigger (or a pinch) is not a click on the
// picture: it brings the controls up (the palette with the dock on it, which
// paletteSummon never shuts), and with them the ray. 1 when this frame's
// press does that, which the caller then swallows.
int immersiveSummonPress(int uiShown, int pressEdge, int pressSwallowed);

// The dim over the picture while something is up over it, so what is read is
// the brightest thing in view and the picture behind it quieter to look
// through. One level from 0 (none) to 1 (full), taken off the picture's light
// as 1 - DEPTH x level: at full the picture keeps 40 % of its light, about
// two thirds of its brightness to the eye. A notice alone dims it half as
// much; the bar, a panel or the palette in use dim it fully. It comes on over
// RISE_NS and goes over FALL_NS, a little slower, so it lifts rather than
// snaps. The depth is the dimmer art's alpha (DIMMER_ALPHA_BYTE), which the
// compositor's sphere is dimmed with.
#define IMMERSIVE_DIM_ALPHA_BYTE 153
#define IMMERSIVE_DIM_DEPTH ((float)IMMERSIVE_DIM_ALPHA_BYTE / 255.0f)
#define IMMERSIVE_DIM_UI 1.0f
#define IMMERSIVE_DIM_NOTICE 0.5f
#define IMMERSIVE_DIM_RISE_NS 200000000LL
#define IMMERSIVE_DIM_FALL_NS 400000000LL
// Where the runtime cannot scale a layer's colour the dim quad is all or
// nothing: on from this level, so a notice alone never dims there
#define IMMERSIVE_DIM_CUT_MIN 0.75f
// The quad that dims the compositor's sphere hangs off the head this far and
// reaches this far either side of the gaze, past the edge of the view. Where
// the panel is does not move it: it goes in between the sphere and the rest
// by its place in the frame's list, not its depth, and a flat dark has no
// detail to put it at a depth by, so it stays at the default's 8 m.
#define IMMERSIVE_DIM_QUAD_DIST_M 8.0f
#define IMMERSIVE_DIM_QUAD_HALF_DEG 75.0f
// The gamma our own pass's encoded values are taken at
#define IMMERSIVE_DIM_GAMMA 2.2f

// The level to head for: full with something up, half for a notice alone
float immersiveDimTarget(int uiShown, int noticeShown);

// The level dtNs later, heading for target at the rise or the fall rate
float immersiveDimStep(float level, float target, int64_t dtNs);

// The picture's light kept at a level, as a linear multiplier
float immersiveDimBrightness(float level);

// The same for our own pass, which writes encoded values into an sRGB image
// the compositor decodes: the multiplier on the encoded value whose decoded
// light is the dim quad's over the compositor's sphere, so the two ways up
// dim alike
float immersiveDimEncodedScale(float level);

// The dim quad's colour scale at a level: the level itself where the runtime
// scales colour, else 1 (the whole of the art) from CUT_MIN up and 0 (no
// quad) under it
float immersiveDimQuadScale(float level, int colorScaleSupported);

// The three above at the depth a viewer chose (背景变暗) rather than the
// art's DEPTH: the light kept is 1 - depth x level either way up. The quad's
// art is DEPTH deep, so where colour scales its scale is level x depth /
// DEPTH; where it cannot, the quad is all or nothing, and with a depth under
// half of DEPTH it is nothing. A depth past DEPTH is held to it, under 0 to 0.
float immersiveDimBrightnessAt(float level, float depth);
float immersiveDimEncodedScaleAt(float level, float depth);
float immersiveDimQuadScaleAt(float level, float depth, int colorScaleSupported);

// A viewer's percentage as a depth: 0 to IMMERSIVE_DIM_MAX_PCT, else the
// default's
float immersiveDimDepthFromPct(int pct);

// The dim quad's side, square, at its distance
float immersiveDimQuadSizeM(void);

// A new file's picture is held back until Java knows its shape (whether it
// goes round the viewer, which only its tracks may say), so a round picture
// never shows flat for a moment first. A hold that is never let go stops
// hiding it this long after its first frame came.
#define PICTURE_HOLD_MAX_NS 1500000000LL

typedef struct {
    int sawFrame;
    int64_t firstFrameNs;
} PictureHold;

// One frame of it: whether the picture stays hidden. held is Java's ask,
// newFrame whether a decoded frame was taken this frame.
int pictureHoldStep(PictureHold* h, int held, int newFrame, int64_t nowNs);

// Whether the compositor's sphere is to blame for the frames xrEndFrame turns
// down. A frame turned down with the sphere in is not counted at once: the
// next frame (the probe) goes up with the sphere alone, the panels, subtitles
// and the rest left out of it, so for that one frame it is they that go and
// not the picture. The fault is the sphere's only if the sphere alone is
// turned down too; one it gets through was some other layer's. The sphere is
// given up once IMMERSIVE_FAULT_LIMIT of the last IMMERSIVE_FAULT_WINDOW
// judged frames were its fault, so a rare fault does not cost it and a steady
// one does within a few frames, however the faults fall between good frames.
#define IMMERSIVE_FAULT_WINDOW 30
#define IMMERSIVE_FAULT_LIMIT 3

// Each probe has the panels blink for a frame, so faults now and then, too few
// to reach the limit, would have them blink for good. A probe after a good
// frame spends one of IMMERSIVE_PROBE_BUDGET a IMMERSIVE_PROBE_PERIOD_NS; with
// those spent such a fault is let go untested and only said. One straight
// after another frame turned down is probed whatever the budget: that frame
// was lost anyway, so the probe costs nothing to see, and a sphere turned
// down every frame is still found out within a few frames.
#define IMMERSIVE_PROBE_BUDGET 3
#define IMMERSIVE_PROBE_PERIOD_NS 60000000000LL

// What xrEndFrame said, as the judge reads it
#define IMMERSIVE_END_OK 0
#define IMMERSIVE_END_LAYER_FAULT 1
#define IMMERSIVE_END_OTHER 2

// What went up in the frame
#define IMMERSIVE_FRAME_NO_SPHERE 0
#define IMMERSIVE_FRAME_FULL 1
#define IMMERSIVE_FRAME_SPHERE_ALONE 2

// What the judge made of it
#define IMMERSIVE_JUDGED_NOTHING 0
// Turned down for a layer: the next frame goes up with the sphere alone
#define IMMERSIVE_JUDGED_PROBE 1
// Turned down for a layer, the budget spent: let go untested
#define IMMERSIVE_JUDGED_LET_GO 2
// The sphere alone was turned down too: its fault
#define IMMERSIVE_JUDGED_BLAMED 3
// The sphere alone got through: some other layer's fault
#define IMMERSIVE_JUDGED_CLEARED 4
// Its faults have reached the limit: the sphere is to be given up
#define IMMERSIVE_JUDGED_GIVE_UP 5

typedef struct {
    // A bit a judged frame, newest lowest: 1 for the sphere's fault
    uint32_t window;
    // The next frame goes up with the sphere alone
    int probe;
    // Frames with the sphere in turned down for a layer, in a row
    int streak;
    // When the budget's probes went, a ring: spentNext is the oldest once it
    // is full
    int64_t spentAt[IMMERSIVE_PROBE_BUDGET];
    int spentCount;
    int spentNext;
} ImmersiveFaultJudge;

void immersiveFaultReset(ImmersiveFaultJudge* j);

// The next frame is to go up with the sphere alone
int immersiveFaultProbeWanted(const ImmersiveFaultJudge* j);

// A frame ended: what went up in it (IMMERSIVE_FRAME_*), what xrEndFrame said
// (IMMERSIVE_END_*), on a monotonic clock. Returns IMMERSIVE_JUDGED_*.
int immersiveFaultNote(ImmersiveFaultJudge* j, int frame, int endClass, int64_t nowNs);

// How many of the window's judged frames were the sphere's fault
int immersiveFaultCount(const ImmersiveFaultJudge* j);

// When the system's recentre lands. A changeTime ahead of the frame last
// shown is when the new space takes over, and the new heading goes in with
// the first frame displayed at or after it. One that is 0 (the runtime did
// not say) or already behind tells nothing of when the space really changes,
// which may be under the very frame in hand; the heading then goes in with
// the frame after that one, once the space has surely changed, so the picture
// does not turn first in the old space and then again with the new one.
#define IMMERSIVE_RECENTRE_BY_TIME 0
#define IMMERSIVE_RECENTRE_BY_FRAME 1

typedef struct {
    int pending;
    int mode;
    // By time: from the first frame displayed at or after this
    int64_t at;
    // By frame: frames still to come, and the last one counted
    int framesLeft;
    int64_t lastCounted;
} ImmersiveRecentreClock;

// The event's changeTime, against the predicted display time of the frame
// last shown (0 before the first). Returns the mode it is timed by.
int immersiveRecentreClockStart(ImmersiveRecentreClock* c, int64_t changeTime,
                                int64_t predictedDisplayTime);

// A frame about to be drawn for predictedDisplayTime: 1 if the recentre lands
// with it, after which it is no longer pending
int immersiveRecentreClockStep(ImmersiveRecentreClock* c, int64_t predictedDisplayTime);

#endif
