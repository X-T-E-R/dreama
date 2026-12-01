#include "check.h"
#include "xr_cinema.h"
#include "xr_overlay.h"
#include "xr_shared.h"

#include <math.h>
#include <stdlib.h>

static void testSeatPresets(void) {
    // Center preset is always zero offset
    Vec3 c = cinemaSeatAnchorOffset(2, CINEMA_SEAT_CENTER);
    CHECK_NEAR(c.x, 0.0f, 1e-5f);
    CHECK_NEAR(c.y, 0.0f, 1e-5f);
    CHECK_NEAR(c.z, 0.0f, 1e-5f);

    // Front row moves viewer closer to screen (-Z), back row moves further back (+Z) and higher (+Y),
    // recline sits between center and back in Grand Cinema
    Vec3 front = cinemaSeatAnchorOffset(2, CINEMA_SEAT_FRONT);
    Vec3 back = cinemaSeatAnchorOffset(2, CINEMA_SEAT_BACK);
    Vec3 recline = cinemaSeatAnchorOffset(2, CINEMA_SEAT_RECLINE);
    CHECK(front.z < -1.0f);
    CHECK(back.z > 1.5f);
    CHECK(back.y > 0.3f);
    CHECK(recline.y > 0.3f && recline.y < back.y);
    CHECK(recline.z > 0.0f && recline.z < back.z);

    // Out-of-range presets clamp to [CENTER .. RECLINE]
    CHECK(cinemaClampSeatPreset(99) == CINEMA_SEAT_RECLINE);
    CHECK(cinemaClampSeatPreset(-1) == CINEMA_SEAT_CENTER);
    Vec3 clampedHigh = cinemaSeatAnchorOffset(2, 99);
    CHECK_NEAR(clampedHigh.z, recline.z, 1e-5f);

    // Regression: Home Theater (style 1) and Synthwave/Moonlit Lake (styles 3/4)
    // RECLINE offsets must sit forward of sofa backrests (dz < 0) so screen occlusion == 0%.
    Vec3 htRecline = cinemaSeatAnchorOffset(1, CINEMA_SEAT_RECLINE);
    CHECK(htRecline.z < 0.0f && htRecline.y > -0.20f);
    Vec3 swRecline = cinemaSeatAnchorOffset(3, CINEMA_SEAT_RECLINE);
    CHECK(swRecline.z < 0.0f && swRecline.y > -0.25f);
    Vec3 mlRecline = cinemaSeatAnchorOffset(4, CINEMA_SEAT_RECLINE);
    CHECK_NEAR(mlRecline.z, swRecline.z, 1e-5f);

    // Calibrated room defaults & unlocked Grand Cinema resize
    CHECK(ROOM_GRAND_CINEMA_BRIGHTNESS == 42);
    CHECK(ROOM_THEATER_BRIGHTNESS == 48);
    CHECK(ROOM_MOONLIT_LAKE_BRIGHTNESS == 38);
    CHECK(ROOM_GRAND_CINEMA_RESIZABLE == 1);
}

static void testHouseLightsRitual(void) {
    HouseLightsState hs;
    houseLightsInit(&hs, 1);
    CHECK_NEAR(hs.liftFactor, 0.0f, 1e-5f);
    const int64_t ms = 1000000LL;
    int64_t t = 1000LL * ms;
    CHECK_NEAR(houseLightsStep(&hs, t), 0.0f, 1e-5f);

    // Pause -> warm 35% lift over 0.9s
    houseLightsSetPlaying(&hs, 0);
    float cur = 0.0f;
    for (int i = 0; i < 80; i++) {
        t += 15LL * ms;
        cur = houseLightsStep(&hs, t);
    }
    CHECK_NEAR(cur, 1.0f, 0.01f);
    CHECK_NEAR(houseLightsEffectiveDim(0.10f, cur), 0.10f + HOUSE_LIGHTS_PAUSE_LIFT, 0.01f);

    // Resume play -> smooth 1.8s dim back to 0.0 (60 frames * 15ms = 0.9s -> midpoint ~0.5)
    houseLightsSetPlaying(&hs, 1);
    float mid = 1.0f;
    for (int i = 0; i < 60; i++) {
        t += 15LL * ms;
        mid = houseLightsStep(&hs, t);
    }
    CHECK(mid > 0.35f && mid < 0.65f);
    for (int i = 0; i < 70; i++) {
        t += 15LL * ms;
        cur = houseLightsStep(&hs, t);
    }
    CHECK_NEAR(cur, 0.0f, 0.005f);
    CHECK_NEAR(houseLightsEffectiveDim(0.10f, cur), 0.10f, 0.005f);
}

static void testScreenBounce4ZoneUv(void) {
    Vec3 sc = { 0.0f, 1.0f, -3.0f };
    float u = 0.0f, v = 0.0f;
    // OpenGL texture coordinates: bottom = V near 0.08, top = V near 0.92
    // Left wall below screen -> u near 0.08, v near 0.08
    cinemaScreenBounceUv((Vec3){ -5.0f, -1.0f, -2.0f }, sc, 2.0f, 1.125f, &u, &v);
    CHECK(u >= 0.07f && u <= 0.25f);
    CHECK(v >= 0.07f && v <= 0.30f);

    // Right wall above screen -> u near 0.92, v near 0.92
    cinemaScreenBounceUv((Vec3){ 5.0f, 3.0f, -2.0f }, sc, 2.0f, 1.125f, &u, &v);
    CHECK(u >= 0.75f && u <= 0.93f);
    CHECK(v >= 0.70f && v <= 0.93f);

    // Center point maps to (0.5, 0.5)
    cinemaScreenBounceUv(sc, sc, 2.0f, 1.125f, &u, &v);
    CHECK_NEAR(u, 0.5f, 1e-4f);
    CHECK_NEAR(v, 0.5f, 1e-4f);
}

static void testMoonlitLakeMesh(void) {
    int maxV = cinemaMoonlitLakeMaxVerts();
    int maxI = cinemaMoonlitLakeMaxIndices();
    float* verts = (float*)malloc((size_t)maxV * 10 * sizeof(float));
    uint32_t* indices = (uint32_t*)malloc((size_t)maxI * sizeof(uint32_t));
    CHECK(verts != NULL && indices != NULL);

    int vCount = 0;
    int iCount = 0;
    float reach = 0.0f;
    CHECK(cinemaBuildMoonlitLakeMesh(verts, maxV, indices, maxI, &vCount, &iCount, &reach) == 1);
    CHECK(vCount > 100 && vCount <= maxV);
    CHECK(iCount > 300 && iCount <= maxI);
    CHECK(reach >= MOONLIT_LAKE_SKY_RADIUS * 0.95f);

    int hasWater = 0;
    int hasSky = 0;
    for (int i = 0; i < vCount; i++) {
        float y = verts[i * 10 + 1];
        float kind = verts[i * 10 + 9];
        CHECK(isfinite(verts[i * 10 + 0]) && isfinite(y) && isfinite(verts[i * 10 + 2]));
        if (fabsf(kind - ROOM_SURFACE_WATER) < 1e-3f) {
            hasWater = 1;
            CHECK_NEAR(y, MOONLIT_LAKE_WATER_Y, 1e-4f);
        } else if (fabsf(kind - ROOM_SURFACE_SKY) < 1e-3f) {
            hasSky = 1;
            CHECK(y >= -10.0f);
        }
    }
    CHECK(hasWater && hasSky);
    for (int i = 0; i < iCount; i++) {
        CHECK((int)indices[i] < vCount);
    }
    free(verts);
    free(indices);
}

static void testLayerSettingsGovernor(void) {
    LayerSettingsGovernor g;
    layerSettingsGovInit(&g);
    int sh = 2, ss = 2;
    int64_t period = 13888888LL; // 72Hz (~13.89ms)

    // Under budget -> keeps QUALITY_SHARPENING (2) + QUALITY_SUPERSAMPLING (2)
    layerSettingsGovStep(&g, 2, 2, 8000000LL, period, 1, &sh, &ss);
    CHECK(sh == 2 && ss == 2);

    // 12 consecutive frames over 85% GPU budget during stereo ZipDepth -> drops to NORMAL_SHARPENING (1), SS=0
    for (int i = 0; i < LAYER_GOV_STEPDOWN_FRAMES; i++) {
        layerSettingsGovStep(&g, 2, 2, 13000000LL, period, 1, &sh, &ss);
    }
    CHECK(g.steppedDown == 1);
    CHECK(sh == 1 && ss == 0);

    // LAYER_GOV_RECOVER_FRAMES healthy frames (< 65% budget) restores QUALITY settings
    for (int i = 0; i < LAYER_GOV_RECOVER_FRAMES; i++) {
        layerSettingsGovStep(&g, 2, 2, 6000000LL, period, 1, &sh, &ss);
    }
    CHECK(g.steppedDown == 0);
    CHECK(sh == 2 && ss == 2);
}

static void testSubmitLayerBudgetUnderPressure(void) {
    CHECK(cinemaEffectiveSubmitLimit(16) == 13);
    CHECK(cinemaEffectiveSubmitLimit(32) == 13);
    CHECK(cinemaEffectiveSubmitLimit(0) == 13);
    CHECK(cinemaEffectiveSubmitLimit(10) == 10);

    // 16 candidate layers: passthrough + room + 2 video eyes + Host strip + pointer +
    // subtitles + danmaku + danmaku shadow + stick badge + cog(3) + stats + models + toast.
    const int slots[16] = {
        OVERLAY_SLOT_OTHER,          // 0: passthrough
        OVERLAY_SLOT_OTHER,          // 1: room
        CINEMA_SLOT_PROTECTED,       // 2: video left eye
        CINEMA_SLOT_PROTECTED,       // 3: video right eye
        OVERLAY_SLOT_DANMAKU_SHADOW, // 4: danmaku shadow
        OVERLAY_SLOT_DANMAKU,        // 5: danmaku
        OVERLAY_SLOT_SUBTITLE,       // 6: subtitle
        OVERLAY_SLOT_STATS,          // 7: stats
        CINEMA_SLOT_PROTECTED,       // 8: Host session strip / transport
        OVERLAY_SLOT_COG_HOVER,      // 9: cog hover
        OVERLAY_SLOT_COG_BUTTON,     // 10: cog button
        OVERLAY_SLOT_COG_CLOCK,      // 11: cog clock
        OVERLAY_SLOT_MODELS,         // 12: hand/controller models
        OVERLAY_SLOT_STICK_BADGE,    // 13: stick badge
        OVERLAY_SLOT_MODELS_POINTER, // 14: active ray pointer
        OVERLAY_SLOT_TOAST           // 15: toast
    };
    int keep[16];
    int kept = cinemaApplySubmitLayerBudget(slots, 16, 16, keep);
    CHECK(kept == 13);
    // Toast, models, and stats dropped first (3 layers); video, Host strip, pointer,
    // subtitles, danmaku all survive.
    CHECK(keep[0] == 1 && keep[2] == 1 && keep[3] == 1 && keep[8] == 1 && keep[14] == 1);
    CHECK(keep[5] == 1 && keep[6] == 1);
    CHECK(keep[15] == 0);

    // Tighter runtime budget (9): stick badge drops BEFORE danmaku shadow / danmaku / subtitle,
    // while video, Host strip, and active pointer stay protected.
    int keptTight = cinemaApplySubmitLayerBudget(slots, 16, 9, keep);
    CHECK(keptTight == 9);
    CHECK(keep[13] == 0); // stick badge dropped
    CHECK(keep[4] == 1 && keep[5] == 1 && keep[6] == 1); // danmaku + subtitle still kept!
    CHECK(keep[0] == 1 && keep[2] == 1 && keep[3] == 1 && keep[8] == 1 && keep[14] == 1);

    // Moonlight head-locked Screen tab (8 slider thumbs + cogPanel + cogReadout + 2 video + beam + dot = 14):
    // drops cogReadout first so submitted count respects <= 13 while keeping video, cogPanel, all 8 thumbs, and pointer.
    const int cogScreen14[14] = {
        CINEMA_SLOT_PROTECTED,        // 0: video left eye
        CINEMA_SLOT_PROTECTED,        // 1: video right eye
        CINEMA_SLOT_PROTECTED,        // 2: cogPanel
        CINEMA_SLOT_COG_DECOR,        // 3: cogReadout
        CINEMA_SLOT_COG_THUMB,        // 4: thumb 0
        CINEMA_SLOT_COG_THUMB,        // 5: thumb 1
        CINEMA_SLOT_COG_THUMB_ACTIVE, // 6: thumb 2 (hovered/dragged)
        CINEMA_SLOT_COG_THUMB,        // 7: thumb 3
        CINEMA_SLOT_COG_THUMB,        // 8: thumb 4
        CINEMA_SLOT_COG_THUMB,        // 9: thumb 5
        CINEMA_SLOT_COG_THUMB,        // 10: thumb 6
        CINEMA_SLOT_COG_THUMB,        // 11: thumb 7
        CINEMA_SLOT_PROTECTED,        // 12: pointer beam
        CINEMA_SLOT_PROTECTED         // 13: pointer dot
    };
    int keep14[14];
    int kept14 = cinemaApplySubmitLayerBudget(cogScreen14, 14, 16, keep14);
    CHECK(kept14 == 13);
    CHECK(keep14[3] == 0); // cogReadout dropped to fit 13
    CHECK(keep14[0] == 1 && keep14[1] == 1 && keep14[2] == 1 && keep14[12] == 1 && keep14[13] == 1);
    CHECK(keep14[6] == 1); // active thumb kept

    // Heavier 17-layer Screen tab frame (+ passthrough + screen glow + cogClock):
    // drops cogReadout, cogClock, and 2 inactive thumbs -> strictly 13, keeping active thumb + panel + video + pointer.
    const int cogScreen17[17] = {
        OVERLAY_SLOT_OTHER,           // 0: fbPassthrough
        CINEMA_SLOT_SCREEN_GLOW,      // 1: glow
        CINEMA_SLOT_PROTECTED,        // 2: video L
        CINEMA_SLOT_PROTECTED,        // 3: video R
        CINEMA_SLOT_PROTECTED,        // 4: cogPanel
        OVERLAY_SLOT_COG_CLOCK,       // 5: cogClock
        CINEMA_SLOT_COG_DECOR,        // 6: cogReadout
        CINEMA_SLOT_COG_THUMB,        // 7..9: inactive thumbs
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_COG_THUMB_ACTIVE, // 10: dragged thumb
        CINEMA_SLOT_COG_THUMB,        // 11..14: inactive thumbs
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_COG_THUMB,
        CINEMA_SLOT_PROTECTED,        // 15: beam
        CINEMA_SLOT_PROTECTED         // 16: dot
    };
    int keep17[17];
    int kept17 = cinemaApplySubmitLayerBudget(cogScreen17, 17, 16, keep17);
    CHECK(kept17 == 13);
    CHECK(keep17[5] == 0 && keep17[6] == 0); // clock & readout dropped first
    CHECK(keep17[2] == 1 && keep17[3] == 1 && keep17[4] == 1 && keep17[10] == 1 && keep17[15] == 1 && keep17[16] == 1);
}

int main(void) {
    testSeatPresets();
    testHouseLightsRitual();
    testScreenBounce4ZoneUv();
    testMoonlitLakeMesh();
    testLayerSettingsGovernor();
    testSubmitLayerBudgetUnderPressure();
    return checksDone("xr_cinema");
}
