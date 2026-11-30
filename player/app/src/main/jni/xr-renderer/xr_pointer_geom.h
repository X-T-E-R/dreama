// The ray and its dot as geometry in the controller models' own layer, and
// the near panels whose depth they and the hands are tested against.
//
// The compositor has no depth between its layers: each is laid over the ones
// before it. Drawn as quads of their own, the beam and the dot went over the
// hands whatever was nearer, and the hands over the palette held under them,
// so what the eyes fused as near was covered by what they fused as far, and
// the other way round. Drawn into the models' layer they share its depth
// buffer: a finger in front of the beam hides it, a hand under the palette is
// hidden by it, a ray going behind the palette goes out of sight there.
//
// Plain arithmetic over values handed in: no GL, no OpenXR calls and no
// context, so the host tests reach all of it.

#ifndef XR_POINTER_GEOM_H
#define XR_POINTER_GEOM_H

#include "xr_math.h"

// How far the ray runs when it is aimed at nothing at all, in metres, and
// over how much of its end it fades out. On a flat screen it runs into the
// room, as it always has. Round the viewer the picture is no surface, so a
// ray that ran on for metres seemed to land on something that was not there:
// it is short there and fades out over most of its length, showing where the
// hand points without suggesting a place.
#define FREE_BEAM_M 4.0f
#define FREE_BEAM_FADE_FRAC 0.12f
#define IMMERSIVE_FREE_BEAM_M 1.2f
#define IMMERSIVE_FREE_BEAM_FADE_M 0.9f

float pointerFreeBeamLengthM(int immersive);
float pointerFreeBeamFadeM(int immersive);

// Round the viewer the ray is tested against the panel the subtitles hang
// on, which is not drawn, so a ray on it lands on nothing: it ends there only
// where the bar is on it (the dock could not be made). Off the sphere the
// panel is the picture, and the ray ends on it.
int pointerEndsOnPanel(int immersiveLocal, int barShown);

// How the beam's light runs from the hand to its end: in from nothing over
// startFadeM, then straight down from 1 to tipAlpha at the end, and out to
// nothing over the last endFadeM (0 for none)
typedef struct {
    float startFadeM;
    float tipAlpha;
    float endFadeM;
} PointerBeamProfile;

// A beam that lands on something comes in over PTR_BEAM_START_FADE_FRAC of
// its length, at most PTR_BEAM_START_FADE_MAX_M, and runs at full light into
// the dot; one aimed at nothing fades out over pointerFreeBeamFadeM
#define PTR_BEAM_START_FADE_FRAC 0.12f
#define PTR_BEAM_START_FADE_MAX_M 0.06f
PointerBeamProfile pointerBeamProfile(float lengthM, int free, int immersive);

// The palette's near ray (§6.3): in over startFrac of its length, then
// straight down to tipAlpha at the panel, as its strip of art has it
// (paletteNearBeamAlongAlpha, PTR_NEAR_BEAM_START_FRAC in and
// PALETTE_NEAR_BEAM_TIP_ALPHA at the tip)
#define PTR_NEAR_BEAM_START_FRAC 0.08f
PointerBeamProfile pointerNearBeamProfile(float lengthM, float startFrac, float tipAlpha);

// The beam's light s metres from the hand along a beam lengthM long
float pointerBeamAlpha(const PointerBeamProfile* p, float s, float lengthM);

// Never thinner on the image than PTR_BEAM_MIN_PX across (its whole width,
// the light being a gaussian across it about half that), so a far beam does
// not break up into crawling pixels: where it would be, it is drawn as wide
// as that with its light spread over it, alpha down by as much, so it is as
// bright as before. Held to PTR_BEAM_MAX_WIDEN times its width.
#define PTR_BEAM_MIN_PX 3.0f
#define PTR_BEAM_MAX_WIDEN 8.0f

// The width to draw a beam widthM across, distM from the eyes, on an image of
// pxPerRad pixels a radian; *outAlphaScale (if not NULL) what its light is
// multiplied by
float pointerBeamWidthAt(float widthM, float distM, float pxPerRad, float minPx,
                         float* outAlphaScale);

// Every vertex the pass draws the pointer and the proxies with: where it is
// (x, y, z), where in its shape (two coordinates) and its light
#define PTR_VERTEX_FLOATS 6

// The beam as one triangle strip, a ribbon turned to face the head (a
// tube, seen from there), PTR_BEAM_SEGMENTS long so its light and width can
// change along it: for each of the PTR_BEAM_SEGMENTS + 1 points from start to
// end, its two edges, across -1 and +1, then the distance along over the
// length, then the light. Returns how many vertices, 0 when there is no beam
// (too short, out is too small, nothing to go on).
#define PTR_BEAM_SEGMENTS 48
#define PTR_BEAM_VERTS ((PTR_BEAM_SEGMENTS + 1) * 2)
int pointerBuildBeam(Vec3 start, Vec3 end, Vec3 head, float widthM, float pxPerRad,
                     float minPx, const PointerBeamProfile* profile, float* out,
                     int maxVerts);

// The side the ribbon spreads to: square to the beam and to the line from the
// head to it, which is the same side from every point of a straight beam, so
// it faces the head along its whole length. Looking nearly down the beam
// there is no such side, and any square to the beam does.
Vec3 pointerBeamSide(Vec3 start, Vec3 end, Vec3 head);

// A rectangle as a four vertex strip: centred on pose, halfX by halfY along
// its x and y, with the shape coordinates running -coordX..coordX and
// -coordY..coordY across it and the one light. Returns 4.
#define PTR_QUAD_VERTS 4
int pointerBuildQuad(XrPosef pose, float halfX, float halfY, float coordX, float coordY,
                     float alpha, float* out);

// The dot, a disc square to the line to the head, lifted liftM off the
// surface toward it so it never sinks into what it is on, and upright as far
// as the line allows (up is the frame's up)
#define PTR_DOT_LIFT_M 0.012f
XrPosef pointerDotPose(Vec3 end, Vec3 head, float liftM);

// The palette's near ray's dot instead lies flat on the panel, liftM off it
// along the panel's normal (its +z)
#define PTR_PALETTE_DOT_LIFT_M 0.002f
XrPosef pointerPaletteDotPose(Vec3 end, XrQuaternionf paletteOrientation, float liftM);

// The near panels whose depth goes into the models' layer before anything
// else is drawn there, so a hand behind one is hidden by it and a beam going
// behind one is: the palette, and the dock over it round the viewer. Only once
// a panel is at least PTR_PROXY_MIN_ALPHA there (the palette's card is nearly
// opaque; a panel fading in or out, or dimmed during screen adjust, hides
// nothing), and not where it is drawn dimmed in software.
#define PTR_PROXY_MIN_ALPHA 0.5f
int pointerProxyShown(int layerShown, float alpha, int dimFallback);

// A panel's card as a rounded rectangle: its centre, half sizes and the
// radius of its corners, in metres
typedef struct {
    XrPosef pose;
    float halfW;
    float halfH;
    float radius;
} PointerProxy;

// The palette's card: the whole of its art, palW x palH, corners
// cornerPx of its texW texels across
PointerProxy pointerPaletteProxy(XrPosef palettePose, float palW, float palH, int cornerPx,
                                 int texW);

// The dock's card: the dock is the strip texH texels tall over the palette's
// top edge (dockPose its centre, palW x dockH), the bottom gapH of its texels
// clear, the card the rest, corners cornerPx of its texW texels across. Its
// corners are TransportDock's CARD_RADIUS, the palette's PALETTE_CORNER_PX.
#define PTR_DOCK_CARD_RADIUS_PX 48
PointerProxy pointerDockProxy(XrPosef dockPose, float palW, float dockH, int texW, int texH,
                              int gapH, int cornerPx);

// The proxy's rounded rectangle at a point on it, local (x, y) in metres from
// its centre: under 0 inside, over 0 outside, as the shader has it
float pointerProxyDistance(const PointerProxy* proxy, float x, float y);

// The pointer and the proxies of one frame, as the input pass and the
// palette left them, in the space the frame's quads are in. When that is the
// head's (the screen locked to it), headPose places it in the local space the
// models' layer is drawn in, and placed is 0 on a frame the head could not be
// put anywhere yet, when the quads draw the pointer and no proxy goes in.
#define POINTER_PROXY_MAX 2
typedef struct {
    int placed;             // it can be put in the local space
    int beam;               // the beam is drawn
    int dot;                // the dot is drawn
    int nearPalette;        // the palette's near ray: narrower, its own light
    int paletteDot;         // the dot lies flat on the palette rather than facing the head
    Vec3 start;
    Vec3 end;
    Vec3 head;
    float beamWidthM;
    PointerBeamProfile profile;
    XrPosef dotPose;
    float dotSizeM;
    PointerProxy proxy[POINTER_PROXY_MAX];
    int proxyCount;
    int inHeadFrame;
    XrPosef headPose;
} PointerScene;

// A point and a pose of the frame's space in the local one
Vec3 pointerToLocal(const PointerScene* scene, Vec3 p);
XrPosef pointerPoseToLocal(const PointerScene* scene, XrPosef pose);

// Whether the controller models' layer goes over the toast. Round the viewer
// the toast is out at the panel's distance (2.5 m and more), past anything a
// hand holds and past every end the ray has there, so the hands and the ray
// go over it. On a flat screen it is 0.8 m off the eyes, nearer than the far
// half of a ray, and stays over everything as it always has.
int pointerModelsOverToast(int immersive);

// Whether the frame's ray and dot are the models' layer's to show, so their
// quads stay out: the layer goes up this frame and its image was drawn with
// them. Without the layer (no model showing, passthrough) or with an image
// drawn without them (the pass's program could not be made, the head could
// not be placed) the quads draw them as they always have.
int pointerInModels(int modelsLayerUp, int imageHasPointer);

#endif
