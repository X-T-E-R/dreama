// Immersive cinema rituals, multi-row seat presets, 4-zone directional screen
// bounce UV projection, Moonlit Lake procedural environment builder, and
// Quest 3S compositor layer-settings auto-stepdown governor.
// Pure C with no GL/OpenXR runtime calls for deterministic host testing.

#ifndef XR_CINEMA_H
#define XR_CINEMA_H

#include <stdint.h>
#include <stddef.h>
#include "xr_math.h"
#include "xr_shared.h"

// Seat presets (must match XrRenderer.SEAT_PRESET_*)
#define CINEMA_SEAT_CENTER  0
#define CINEMA_SEAT_FRONT   1
#define CINEMA_SEAT_BACK    2
#define CINEMA_SEAT_RECLINE 3
#define CINEMA_SEAT_COUNT   4

// House-lights ritual timing (seconds)
#define HOUSE_LIGHTS_DIM_SEC       1.8f
#define HOUSE_LIGHTS_LIFT_SEC      0.9f
#define HOUSE_LIGHTS_PAUSE_LIFT    0.35f

// Procedural room surface kinds written to vertex slot 9 (a_surfaceKind)
#define ROOM_SURFACE_STANDARD 0.0f
#define ROOM_SURFACE_WATER    1.0f
#define ROOM_SURFACE_SKY      2.0f

// Moonlit Lake geometry constants
#define MOONLIT_LAKE_WATER_Y       -1.15f
#define MOONLIT_LAKE_WATER_HALF    28.0f
#define MOONLIT_LAKE_SKY_RADIUS    64.0f

// Layer settings auto-stepdown thresholds (4K60 + ZipDepth GPU warp protection)
#define LAYER_GOV_OVER_BUDGET_FRAC  0.85f
#define LAYER_GOV_RECOVER_FRAC      0.65f
#define LAYER_GOV_STEPDOWN_FRAMES   12
#define LAYER_GOV_RECOVER_FRAMES    120

// Suite submission ceiling: min(runtime max, 13, OVERLAY_HARD_MAX_LAYERS) to keep
// headroom for Quest passthrough + dual-eye video + Host strip + active pointer.
#define CINEMA_SUITE_MAX_SUBMIT_LAYERS 13

// Suite-extended composition-layer drop slots (disjoint from OVERLAY_SLOT_* 0..14
// so xr_overlay.h / xr_overlay.c remain byte-identical to upstream).
#define CINEMA_SLOT_COG_DECOR        100 // cogReadout, cogMarks, non-hover cogMark[0..N-1]
#define CINEMA_SLOT_COG_THUMB        101 // inactive cogThumb[s] slider knob overlays
#define CINEMA_SLOT_COG_THUMB_ACTIVE 102 // hovered/dragged cogThumb[s] knob overlay
#define CINEMA_SLOT_LEGACY_CHROME    103 // secondary Moonlight bar toggles under extreme cap
#define CINEMA_SLOT_SCREEN_GLOW      104 // ambient glow quad/cylinder behind picture
#define CINEMA_SLOT_PROTECTED        105 // video picture, Host strip/dock, palette, panels & pointer (never dropped)

typedef struct {
    int playing;
    float liftFactor; // 0.0 = dimmed for playback, 1.0 = warm house lights up (paused)
    int64_t lastNs;
    int initialized;
} HouseLightsState;

typedef struct {
    int overStreak;
    int underStreak;
    int steppedDown;
} LayerSettingsGovernor;

// Clamps seat preset index to [CINEMA_SEAT_CENTER .. CINEMA_SEAT_RECLINE].
int cinemaClampSeatPreset(int preset);

// Returns viewer anchor offset (in room model metres) for a room style (1..4)
// and seat preset (0..3). Positive dz moves back from the screen; positive dy raises eye.
Vec3 cinemaSeatAnchorOffset(int roomStyle, int preset);

// Cinema house-lights smooth ritual state machine.
void houseLightsInit(HouseLightsState* st, int playing);
void houseLightsSetPlaying(HouseLightsState* st, int playing);
float houseLightsStep(HouseLightsState* st, int64_t nowNs);
// Computes effective room ambient dim multiplier and warm tungsten tint weight.
float houseLightsEffectiveDim(float baseDim, float liftFactor);

// 4-zone directional screen bounce UV projection (exact mirror of ROOM_FRAGMENT_SRC):
// maps a room point relative to screen bounds into [0.08..0.92]^2 on ambiTexture/glowEdgeTexture.
void cinemaScreenBounceUv(Vec3 worldPos, Vec3 screenCenter,
                          float screenHalfW, float screenHalfH,
                          float* outU, float* outV);

// Procedural Moonlit Lake mesh (water plane at y = -1.15m + midnight starry sky dome).
// Vertices are packed in ROOM_VERTEX_FLOATS (10 floats/vert):
//   [0..2] pos, [3..5] rgb, [6] spill, [7..8] uv, [9] surfaceKind (1=water, 2=sky).
// Returns 1 on success and writes vertex/index counts; caller provides buffers
// sized at least cinemaMoonlitLakeMaxVerts() / cinemaMoonlitLakeMaxIndices().
int cinemaMoonlitLakeMaxVerts(void);
int cinemaMoonlitLakeMaxIndices(void);
int cinemaBuildMoonlitLakeMesh(float* outVerts, int maxVerts,
                               uint32_t* outIndices, int maxIndices,
                               int* outVertCount, int* outIndexCount,
                               float* outReachM);

// Auto-stepdown governor for XR_FB_composition_layer_settings (sharpening & supersampling).
void layerSettingsGovInit(LayerSettingsGovernor* gov);
// Steps the governor with measured GPU frame time and display period.
// Returns effective sharpen/supersample modes (stepping QUALITY/SUPER down to NORMAL_SHARPENING
// when GPU warp+depth exceeds 85% of the frame budget).
void layerSettingsGovStep(LayerSettingsGovernor* gov,
                          int reqSharpen, int reqSupersample,
                          int64_t gpuFrameNs, int64_t displayPeriodNs,
                          int stereoZipDepthActive,
                          int* outSharpen, int* outSupersample);

// Computes effective submission cap = min(runtimeMaxLayers, CINEMA_SUITE_MAX_SUBMIT_LAYERS,
// OVERLAY_HARD_MAX_LAYERS) and trims secondary layers in priority order (dropping stick badge
// before danmaku/subtitles, and never dropping video, Host session strip, or active pointer).
int cinemaEffectiveSubmitLimit(int runtimeMaxLayers);
int cinemaApplySubmitLayerBudget(const int* slotKinds, int count,
                                 int runtimeMaxLayers, int* keepOut);

#endif
