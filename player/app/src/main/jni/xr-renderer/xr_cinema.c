#include "xr_cinema.h"
#include "xr_overlay.h"

#include <math.h>
#include <string.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static float clamp01(float x) {
    if (x < 0.0f) return 0.0f;
    if (x > 1.0f) return 1.0f;
    return x;
}

int cinemaClampSeatPreset(int preset) {
    if (preset < CINEMA_SEAT_CENTER) return CINEMA_SEAT_CENTER;
    if (preset >= CINEMA_SEAT_COUNT) return CINEMA_SEAT_RECLINE;
    return preset;
}

Vec3 cinemaSeatAnchorOffset(int roomStyle, int preset) {
    int p = cinemaClampSeatPreset(preset);
    // Home Theater (style 1), Grand Cinema (style 2), Synthwave (style 3), Moonlit Lake (style 4)
    static const Vec3 THEATER_OFFSETS[CINEMA_SEAT_COUNT] = {
        { 0.0f,  0.00f,  0.00f }, // CENTER (sweet-spot)
        { 0.0f, -0.10f, -0.85f }, // FRONT (closer, immersive)
        { 0.0f,  0.14f,  0.95f }, // BACK (panorama)
        { 0.0f, -0.14f, -0.35f }, // RECLINE (lounged over seat cushion, clear of sofa backrest)
    };
    static const Vec3 GRAND_CINEMA_OFFSETS[CINEMA_SEAT_COUNT] = {
        { 0.0f,  0.00f,  0.00f }, // CENTER (mid-rake sweet-spot)
        { 0.0f, -1.45f, -4.80f }, // FRONT (lower rake, giant IMAX fill)
        { 0.0f,  1.35f,  4.50f }, // BACK (upper rake panorama)
        { 0.0f,  0.90f,  2.80f }, // RECLINE (balcony comfort tier)
    };
    static const Vec3 OPEN_ENV_OFFSETS[CINEMA_SEAT_COUNT] = {
        { 0.0f,  0.00f,  0.00f }, // CENTER
        { 0.0f, -0.15f, -2.50f }, // FRONT
        { 0.0f,  0.30f,  3.00f }, // BACK
        { 0.0f, -0.18f, -0.50f }, // RECLINE (lounged forward clear of synthwave sofa backrest)
    };
    if (roomStyle == 1) {
        return THEATER_OFFSETS[p];
    }
    if (roomStyle == 2) {
        return GRAND_CINEMA_OFFSETS[p];
    }
    if (roomStyle == 3 || roomStyle == 4) {
        return OPEN_ENV_OFFSETS[p];
    }
    return (Vec3){ 0.0f, 0.0f, 0.0f };
}

void houseLightsInit(HouseLightsState* st, int playing) {
    if (st == NULL) {
        return;
    }
    memset(st, 0, sizeof(*st));
    st->playing = playing ? 1 : 0;
    st->liftFactor = playing ? 0.0f : 1.0f;
}

void houseLightsSetPlaying(HouseLightsState* st, int playing) {
    if (st == NULL) {
        return;
    }
    st->playing = playing ? 1 : 0;
}

float houseLightsStep(HouseLightsState* st, int64_t nowNs) {
    if (st == NULL) {
        return 0.0f;
    }
    if (!st->initialized || nowNs <= st->lastNs) {
        st->initialized = 1;
        st->lastNs = nowNs;
        return st->liftFactor;
    }
    float dt = (float)(nowNs - st->lastNs) * 1e-9f;
    st->lastNs = nowNs;
    if (dt > 0.25f) {
        dt = 0.25f;
    }
    if (st->playing) {
        // 1.8s smooth fade down into darkened cinema mode
        st->liftFactor = clamp01(st->liftFactor - dt / HOUSE_LIGHTS_DIM_SEC);
    }
    else {
        // 0.9s warm house-lights lift on pause
        st->liftFactor = clamp01(st->liftFactor + dt / HOUSE_LIGHTS_LIFT_SEC);
    }
    // Smoothstep S-curve for natural theater dimmer perception
    float t = st->liftFactor;
    return t * t * (3.0f - 2.0f * t);
}

float houseLightsEffectiveDim(float baseDim, float liftFactor) {
    float b = baseDim < 0.05f ? 0.05f : baseDim;
    float lf = clamp01(liftFactor);
    float pausedTarget = b + HOUSE_LIGHTS_PAUSE_LIFT;
    if (pausedTarget < HOUSE_LIGHTS_PAUSE_LIFT) {
        pausedTarget = HOUSE_LIGHTS_PAUSE_LIFT;
    }
    if (pausedTarget > 1.35f) {
        pausedTarget = 1.35f;
    }
    return b + (pausedTarget - b) * lf;
}

void cinemaScreenBounceUv(Vec3 worldPos, Vec3 screenCenter,
                          float screenHalfW, float screenHalfH,
                          float* outU, float* outV) {
    float hw = screenHalfW > 0.25f ? screenHalfW : 1.5f;
    float hh = screenHalfH > 0.25f ? screenHalfH : 0.85f;
    float nx = (worldPos.x - screenCenter.x) / (2.0f * hw);
    float ny = (worldPos.y - screenCenter.y) / (2.0f * hh);
    float u = 0.5f + nx;
    float v = 0.5f + ny;
    if (u < 0.08f) u = 0.08f;
    if (u > 0.92f) u = 0.92f;
    if (v < 0.08f) v = 0.08f;
    if (v > 0.92f) v = 0.92f;
    if (outU != NULL) *outU = u;
    if (outV != NULL) *outV = v;
}

// Grid dimensions for Moonlit Lake procedural scene
#define LAKE_WATER_SEG 16
#define LAKE_SKY_LON   24
#define LAKE_SKY_LAT   12

int cinemaMoonlitLakeMaxVerts(void) {
    int waterVerts = (LAKE_WATER_SEG + 1) * (LAKE_WATER_SEG + 1);
    int skyVerts = (LAKE_SKY_LON + 1) * (LAKE_SKY_LAT + 1);
    return waterVerts + skyVerts;
}

int cinemaMoonlitLakeMaxIndices(void) {
    int waterIdx = LAKE_WATER_SEG * LAKE_WATER_SEG * 6;
    int skyIdx = LAKE_SKY_LON * LAKE_SKY_LAT * 6;
    return waterIdx + skyIdx;
}

static void writeProcVert(float* verts, int idx, Vec3 pos,
                          float r, float g, float b, float spill,
                          float u, float v, float surfaceKind) {
    float* dst = verts + (size_t)idx * 10;
    dst[0] = pos.x;
    dst[1] = pos.y;
    dst[2] = pos.z;
    dst[3] = r;
    dst[4] = g;
    dst[5] = b;
    dst[6] = spill;
    dst[7] = u;
    dst[8] = v;
    dst[9] = surfaceKind;
}

int cinemaBuildMoonlitLakeMesh(float* outVerts, int maxVerts,
                               uint32_t* outIndices, int maxIndices,
                               int* outVertCount, int* outIndexCount,
                               float* outReachM) {
    int needV = cinemaMoonlitLakeMaxVerts();
    int needI = cinemaMoonlitLakeMaxIndices();
    if (outVerts == NULL || outIndices == NULL || maxVerts < needV || maxIndices < needI) {
        return 0;
    }

    int vCount = 0;
    int iCount = 0;

    // 1. Calm mirror-water plane at y = -1.15m (dark calibrated slate base to prevent Fresnel glare)
    int waterBase = vCount;
    for (int iz = 0; iz <= LAKE_WATER_SEG; iz++) {
        float vz = (float)iz / (float)LAKE_WATER_SEG;
        float z = -MOONLIT_LAKE_WATER_HALF + vz * (2.0f * MOONLIT_LAKE_WATER_HALF);
        for (int ix = 0; ix <= LAKE_WATER_SEG; ix++) {
            float ux = (float)ix / (float)LAKE_WATER_SEG;
            float x = -MOONLIT_LAKE_WATER_HALF + ux * (2.0f * MOONLIT_LAKE_WATER_HALF);
            float dist = sqrtf(x * x + z * z);
            float spill = 1.0f / (1.0f + (dist / 10.0f) * (dist / 10.0f));
            // Subtle dark slate-navy water base (#050810)
            writeProcVert(outVerts, vCount++, (Vec3){ x, MOONLIT_LAKE_WATER_Y, z },
                          0.020f, 0.031f, 0.063f, spill, ux, vz, ROOM_SURFACE_WATER);
        }
    }
    int strideW = LAKE_WATER_SEG + 1;
    for (int iz = 0; iz < LAKE_WATER_SEG; iz++) {
        for (int ix = 0; ix < LAKE_WATER_SEG; ix++) {
            uint32_t a = (uint32_t)(waterBase + iz * strideW + ix);
            uint32_t b = a + 1;
            uint32_t c = a + (uint32_t)strideW;
            uint32_t d = c + 1;
            outIndices[iCount++] = a;
            outIndices[iCount++] = c;
            outIndices[iCount++] = b;
            outIndices[iCount++] = b;
            outIndices[iCount++] = c;
            outIndices[iCount++] = d;
        }
    }

    // 2. Midnight starry sky hemisphere dome centered at viewer
    int skyBase = vCount;
    for (int ilat = 0; ilat <= LAKE_SKY_LAT; ilat++) {
        float tLat = (float)ilat / (float)LAKE_SKY_LAT;
        // Extend slightly below horizon (-6 deg) to 90 deg zenith so horizon seam is watertight
        float elev = (-0.105f) + tLat * ((float)M_PI * 0.5f + 0.105f);
        float cosE = cosf(elev);
        float sinE = sinf(elev);
        for (int ilon = 0; ilon <= LAKE_SKY_LON; ilon++) {
            float tLon = (float)ilon / (float)LAKE_SKY_LON;
            float az = tLon * (2.0f * (float)M_PI);
            Vec3 pos = {
                MOONLIT_LAKE_SKY_RADIUS * cosE * sinf(az),
                MOONLIT_LAKE_SKY_RADIUS * sinE,
                -MOONLIT_LAKE_SKY_RADIUS * cosE * cosf(az)
            };
            // Deep midnight sky gradient: slightly lighter slate-blue at horizon, deep indigo overhead
            float hMix = clamp01(sinE);
            float r = 0.035f * (1.0f - hMix) + 0.014f * hMix;
            float g = 0.055f * (1.0f - hMix) + 0.020f * hMix;
            float b = 0.105f * (1.0f - hMix) + 0.048f * hMix;
            writeProcVert(outVerts, vCount++, pos, r, g, b, 0.08f * (1.0f - hMix),
                          tLon, tLat, ROOM_SURFACE_SKY);
        }
    }
    int strideS = LAKE_SKY_LON + 1;
    for (int ilat = 0; ilat < LAKE_SKY_LAT; ilat++) {
        for (int ilon = 0; ilon < LAKE_SKY_LON; ilon++) {
            uint32_t a = (uint32_t)(skyBase + ilat * strideS + ilon);
            uint32_t b = a + 1;
            uint32_t c = a + (uint32_t)strideS;
            uint32_t d = c + 1;
            outIndices[iCount++] = a;
            outIndices[iCount++] = b;
            outIndices[iCount++] = c;
            outIndices[iCount++] = b;
            outIndices[iCount++] = d;
            outIndices[iCount++] = c;
        }
    }

    if (outVertCount != NULL) *outVertCount = vCount;
    if (outIndexCount != NULL) *outIndexCount = iCount;
    if (outReachM != NULL) *outReachM = MOONLIT_LAKE_SKY_RADIUS;
    return 1;
}

void layerSettingsGovInit(LayerSettingsGovernor* gov) {
    if (gov == NULL) {
        return;
    }
    memset(gov, 0, sizeof(*gov));
}

void layerSettingsGovStep(LayerSettingsGovernor* gov,
                          int reqSharpen, int reqSupersample,
                          int64_t gpuFrameNs, int64_t displayPeriodNs,
                          int stereoZipDepthActive,
                          int* outSharpen, int* outSupersample) {
    int effSharp = reqSharpen;
    int effSuper = reqSupersample;

    if (gov != NULL && displayPeriodNs > 0 && gpuFrameNs > 0) {
        float load = (float)gpuFrameNs / (float)displayPeriodNs;
        int heavyFilterRequested = (reqSupersample > 0 || reqSharpen >= 2);
        if (stereoZipDepthActive && heavyFilterRequested && load > LAYER_GOV_OVER_BUDGET_FRAC) {
            gov->overStreak++;
            gov->underStreak = 0;
            if (gov->overStreak >= LAYER_GOV_STEPDOWN_FRAMES) {
                gov->steppedDown = 1;
            }
        }
        else if (load < LAYER_GOV_RECOVER_FRAC || !stereoZipDepthActive) {
            gov->overStreak = 0;
            if (gov->steppedDown) {
                gov->underStreak++;
                if (gov->underStreak >= LAYER_GOV_RECOVER_FRAMES) {
                    gov->steppedDown = 0;
                    gov->underStreak = 0;
                }
            }
        }
        else {
            gov->overStreak = 0;
            gov->underStreak = 0;
        }

        if (gov->steppedDown && stereoZipDepthActive) {
            // Auto-step down from QUALITY_SUPERSAMPLING / QUALITY_SHARPENING to NORMAL_SHARPENING
            effSuper = 0;
            if (effSharp >= 2) {
                effSharp = 1;
            }
        }
    }

    if (outSharpen != NULL) *outSharpen = effSharp;
    if (outSupersample != NULL) *outSupersample = effSuper;
}

int cinemaEffectiveSubmitLimit(int runtimeMaxLayers) {
    int limit = CINEMA_SUITE_MAX_SUBMIT_LAYERS;
    if (limit > OVERLAY_HARD_MAX_LAYERS) {
        limit = OVERLAY_HARD_MAX_LAYERS;
    }
    if (runtimeMaxLayers > 0 && runtimeMaxLayers < limit) {
        limit = runtimeMaxLayers;
    }
    return limit;
}

int cinemaApplySubmitLayerBudget(const int* slotKinds, int count,
                                 int runtimeMaxLayers, int* keepOut) {
    if (slotKinds == NULL || keepOut == NULL || count <= 0) {
        return 0;
    }
    int limit = cinemaEffectiveSubmitLimit(runtimeMaxLayers);
    for (int i = 0; i < count; i++) {
        keepOut[i] = 1;
    }
    int kept = count;
    if (kept <= limit) {
        return kept;
    }
    // Priority drop ladder for cinema-suite compositions:
    // - CINEMA_SLOT_PROTECTED (video picture, Host session strip/dock, palette, transport,
    //   cog/kb/picker/modal sheets, and ray beam/dot) and OVERLAY_SLOT_MODELS_POINTER are
    //   never dropped;
    // - Cog decorations/thumbs and stick badge drop before danmaku/subtitles so both
    //   8-slider Moonlight Screen-tab frames and local/Host frames respect <= limit.
    static const int DROP_ORDER[] = {
        OVERLAY_SLOT_TOAST,
        OVERLAY_SLOT_IMMERSIVE_DIM,
        OVERLAY_SLOT_GROUND_GLOW,
        OVERLAY_SLOT_GROUND_GRID,
        OVERLAY_SLOT_MODELS,
        OVERLAY_SLOT_STATS,
        OVERLAY_SLOT_COG_HOVER,
        CINEMA_SLOT_COG_DECOR,
        OVERLAY_SLOT_COG_CLOCK,
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_COG_THUMB_ACTIVE,
        OVERLAY_SLOT_COG_BUTTON,
        CINEMA_SLOT_LEGACY_CHROME,
        OVERLAY_SLOT_STICK_BADGE,
        CINEMA_SLOT_SCREEN_GLOW,
        OVERLAY_SLOT_DANMAKU_SHADOW,
        OVERLAY_SLOT_DANMAKU,
        OVERLAY_SLOT_SUBTITLE,
        OVERLAY_SLOT_OTHER
    };
    const int numStages = (int)(sizeof(DROP_ORDER) / sizeof(DROP_ORDER[0]));
    for (int s = 0; s < numStages && kept > limit; s++) {
        int kind = DROP_ORDER[s];
        if (kind == OVERLAY_SLOT_DANMAKU) {
            for (int i = count - 1; i >= 0; i--) {
                if (keepOut[i] && slotKinds[i] == kind) {
                    keepOut[i] = 0;
                    kept--;
                }
            }
        }
        else {
            for (int i = count - 1; i >= 0 && kept > limit; i--) {
                if (keepOut[i] && slotKinds[i] == kind) {
                    keepOut[i] = 0;
                    kept--;
                }
            }
        }
    }
    return kept;
}
