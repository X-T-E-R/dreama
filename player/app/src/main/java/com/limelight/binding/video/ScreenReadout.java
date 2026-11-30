package com.limelight.binding.video;

import android.content.Context;

import com.limelight.R;

import java.util.Locale;

import static com.limelight.binding.video.XrShared.*;

/**
 * Pure screen-adjustment readout formatter, change-gated upload cache, screen
 * geometry helpers, and §6.5 layer-budget verifier matching native
 * xr_screen_ctrl.c verbatim so both sides agree and JVM unit tests exercise
 * every boundary without Android dependencies.
 */
public final class ScreenReadout {

    // PC streaming limits — strictly identical to main (never widened by Part C local distance push)
    public static final float STREAM_FOV_MIN_DEG = 30.0f;
    public static final float STREAM_FOV_MAX_DEG = 90.0f;
    public static final float STREAM_DIST_MIN_M = 2.0f;
    public static final float STREAM_DIST_MAX_M = 8.0f;
    public static final int STREAM_MIN_SIZE_DM = 8;
    public static final int STREAM_MAX_SIZE_DM = 160;
    public static final int STREAM_MIN_DIST_DM = 20;
    public static final int STREAM_MAX_DIST_DM = 80;

    public static final float FOV_MIN_DEG = 30.0f;
    public static final float FOV_MAX_DEG = 90.0f;
    public static final float DIST_FOV_MIN_DEG = 12.0f;
    public static final float DIST_FOV_MAX_DEG = 110.0f;
    public static final float FOV_DEFAULT_DEG = 50.0f;
    public static final float[] FOV_DETENTS = { 40.0f, 50.0f, 62.0f, 80.0f };

    // Local playback 0.5..40 m (native SCREEN_DIST_MIN_M / MAX_M); 1.2 m, the former floor, is a
    // detent (SCREEN_DIST_COMFORT_M): the line below which the distance is felt in the eyes. The
    // far end leaves room for the 巨幕 preset (30 m) and a little past it.
    public static final float DIST_MIN_M = 0.5f;
    public static final float DIST_COMFORT_M = 1.2f;
    public static final float DIST_MAX_M = 40.0f;
    public static final float DIST_DEFAULT_M = 3.0f;
    public static final float[] DIST_DETENTS = { DIST_COMFORT_M, 2.0f, 3.0f, 5.0f };

    // The palette's 巨幕 preset (native SCREEN_GIANT_*): as the headset's own giant screen,
    // far, wide, its centre a little above the eye and facing the viewer
    public static final float GIANT_FOV_DEG = 80.0f;
    public static final float GIANT_DIST_M = 30.0f;
    public static final float GIANT_ELEV_DEG = 6.5f;

    public static final float SURROUND_DIST_MIN_M = 0.8f;
    public static final float SURROUND_DIST_MAX_M = 6.0f;
    public static final float SURROUND_ELEV_MIN_DEG = -70.0f;
    public static final float SURROUND_ELEV_MAX_DEG = 70.0f;

    // Local-playback screen width & distance preference bounds in decimetres (C2):
    // min 3 dm (0.3 m): the smallest screen, 30 deg at 0.5 m, is 0.27 m and rounds to 3 dm
    // (native SCREEN_MIN_WIDTH = 0.25 m);
    // max 1200 dm (120 m) covers 110 deg flat width at 40 m (114.25 m), matching SCREEN_LOCAL_MAX_WIDTH.
    public static final int MIN_SCREEN_SIZE_DM = 3;
    public static final int MAX_SCREEN_SIZE_DM = 1200;
    public static final int MIN_SCREEN_DIST_DM = 5;
    public static final int MAX_SCREEN_DIST_DM = 400;
    // The same placement in centimetres, kept beside the decimetre keys: a screen
    // pulled in to 0.54 m would come back at 0.5 m and a 0.27 m width at 0.3 m
    // (33.4 deg for 30) off decimetres alone. The width floor is native's
    // SCREEN_MIN_WIDTH, 0.25 m.
    public static final int MIN_SCREEN_SIZE_CM = 25;
    public static final int MAX_SCREEN_SIZE_CM = MAX_SCREEN_SIZE_DM * 10;
    public static final int MIN_SCREEN_DIST_CM = MIN_SCREEN_DIST_DM * 10;
    public static final int MAX_SCREEN_DIST_CM = MAX_SCREEN_DIST_DM * 10;

    // R9: C4 legibility floors on far distance pushes
    public static final float TRANSPORT_MIN_ANGULAR_H_DEG = 2.2f;
    public static final float TRANSPORT_MAX_DIST_SCALE = 4.0f;
    public static final float SUBTITLE_MIN_ANGULAR_FRAC = 0.6f;
    public static final float SUBTITLE_MAX_DIST_SCALE = 4.0f;

    public static final int CURVATURE_STEP = 5;
    public static final float DIAG_WIDTH_RATIO = 0.8716f;
    public static final float METRES_PER_INCH = 0.0254f;

    // Coarse slider quantization for readout texture upload gating (1/64 steps)
    public static final int PROGRESS_BUCKETS = 64;

    public static final int LAYER_BUDGET_HARDWARE_MAX = 16;
    public static final int LAYER_BUDGET_DESIGN_MAX = 13;

    public static final String[] DIST_TICK_LABELS = { "1.2", "2", "3", "5" };
    public static final String[] SIZE_TICK_LABELS = { "40", "50", "62", "80" };
    public static final float[] DIST_TICK_POSITIONS = {
            distNorm(DIST_COMFORT_M), distNorm(2.0f), distNorm(3.0f), distNorm(5.0f)
    };
    public static final float[] SIZE_TICK_POSITIONS = {
            sizeNorm(40.0f), sizeNorm(50.0f), sizeNorm(62.0f), sizeNorm(80.0f)
    };

    private ScreenReadout() {
    }

    public static float clampFov(float fovDeg) {
        return Math.max(FOV_MIN_DEG, Math.min(FOV_MAX_DEG, fovDeg));
    }

    /** C2: Distance-axis angular width clamp [12°..110°], separate from the 30°..90° size axis. */
    public static float clampDistFov(float fovDeg) {
        return Math.max(DIST_FOV_MIN_DEG, Math.min(DIST_FOV_MAX_DEG, fovDeg));
    }

    public static float clampDist(float distM) {
        return Math.max(DIST_MIN_M, Math.min(DIST_MAX_M, distM));
    }

    public static float clampStreamDist(float distM) {
        return Math.max(STREAM_DIST_MIN_M, Math.min(STREAM_DIST_MAX_M, distM));
    }

    public static float clampStreamFov(float fovDeg) {
        return Math.max(STREAM_FOV_MIN_DEG, Math.min(STREAM_FOV_MAX_DEG, fovDeg));
    }

    /**
     * R1/R4: Clamps a local size operation strictly to [30..90°] when starting inside [30..90°],
     * or prevents moving further outside [30..90°] without jumping when starting from an
     * out-of-range distance-pushed FOV. Matches native screenClampLocalSizeTarget verbatim.
     */
    public static float clampLocalSizeTarget(float startFovDeg, float rawTargetFovDeg) {
        float s = clampDistFov(startFovDeg);
        float lo = Math.min(FOV_MIN_DEG, s);
        float hi = Math.max(FOV_MAX_DEG, s);
        return Math.max(lo, Math.min(hi, rawTargetFovDeg));
    }

    /**
     * R4: Computes target FOV for a 30..90° size slider in local playback; when startFovDeg is
     * outside [30..90°], moves relatively from startFovDeg with zero jump on initial touch.
     * Matches native screenSizeSliderTargetFov verbatim.
     */
    public static float sizeSliderTargetFov(float startFovDeg, float startNorm, float curNorm) {
        float t = Math.max(0.0f, Math.min(1.0f, curNorm));
        float s = clampDistFov(startFovDeg);
        if (s < FOV_MIN_DEG - 0.05f || s > FOV_MAX_DEG + 0.05f) {
            float dt = t - Math.max(0.0f, Math.min(1.0f, startNorm));
            float raw = s + dt * (FOV_MAX_DEG - FOV_MIN_DEG);
            return clampLocalSizeTarget(s, raw);
        }
        return FOV_MIN_DEG + t * (FOV_MAX_DEG - FOV_MIN_DEG);
    }

    /** C4: Reference angular FOV at default 3.0 m distance (invariant across distance pushes). */
    public static float physicalRefFovDeg(float fovDeg, float distM) {
        return clampDistFov(fovDegFromFlatWidth(flatWidthMeters(fovDeg, distM), DIST_DEFAULT_M));
    }

    /**
     * R9: Physical growth multiplier (>= 1.0) so the transport bar keeps >= 2.2° angular height
     * on far distance pushes (~6..40 m). Matches native screenTransportScaleForDistance verbatim.
     */
    public static float transportScaleForDistance(float screenWidthM, float distM) {
        if (screenWidthM <= 1e-4f || distM <= 1e-4f) {
            return 1.0f;
        }
        float normalW = screenWidthM * (1.0f - 2.0f * TRANSPORT_MARGIN_FRAC);
        float normalH = normalW * ((float) TRANSPORT_HEIGHT / (float) TRANSPORT_WIDTH);
        float minH = (float) (2.0 * distM * Math.tan(Math.toRadians(TRANSPORT_MIN_ANGULAR_H_DEG * 0.5)));
        if (normalH <= 1e-4f || minH <= normalH) {
            return 1.0f;
        }
        return Math.min(TRANSPORT_MAX_DIST_SCALE, minH / normalH);
    }

    /**
     * R9: Physical growth multiplier (>= 1.0) so subtitle text holds >= 0.6x of the user's chosen
     * angular size on far distance pushes. Matches native screenSubtitlePhysicalScale verbatim.
     */
    public static float subtitlePhysicalScale(float curFovDeg, float distM) {
        if (curFovDeg <= 1e-3f || distM <= 1e-3f) {
            return 1.0f;
        }
        float refFov = physicalRefFovDeg(curFovDeg, distM);
        if (refFov <= 1e-3f) {
            return 1.0f;
        }
        float ratio = curFovDeg / refFov;
        if (ratio >= SUBTITLE_MIN_ANGULAR_FRAC) {
            return 1.0f;
        }
        return Math.min(SUBTITLE_MAX_DIST_SCALE, SUBTITLE_MIN_ANGULAR_FRAC / Math.max(1e-3f, ratio));
    }

    /** Effective angular height of subtitle text seen by the viewer after R9 floor scaling. */
    public static float subtitleEffectiveAngularDeg(float chosenFontDeg, float curFovDeg, float distM) {
        float refFov = physicalRefFovDeg(curFovDeg, distM);
        if (refFov <= 1e-3f) {
            return chosenFontDeg;
        }
        float scale = subtitlePhysicalScale(curFovDeg, distM);
        return chosenFontDeg * (curFovDeg / refFov) * scale;
    }

    public static int clampCurvature(int percent) {
        return Math.max(0, Math.min(100, percent));
    }

    public static int quantizeCurvature(int percent) {
        int clamped = clampCurvature(percent);
        return Math.round(clamped / (float)CURVATURE_STEP) * CURVATURE_STEP;
    }

    /** Flat physical width in metres: 2 * distM * tan(fovDeg / 2). */
    public static float flatWidthMeters(float fovDeg, float distM) {
        float fov = Math.max(1.0f, Math.min(170.0f, fovDeg));
        float d = Math.max(0.05f, distM);
        return (float)(2.0 * d * Math.tan(Math.toRadians(fov * 0.5)));
    }

    /** Horizontal angular width in degrees from flat physical width and viewing distance. */
    public static float fovDegFromFlatWidth(float flatWidthM, float distM) {
        if (flatWidthM <= 1e-4f || distM <= 1e-4f) {
            return FOV_DEFAULT_DEG;
        }
        return (float)Math.toDegrees(2.0 * Math.atan2(flatWidthM * 0.5, distM));
    }

    // The nominal width's tolerances and range: native SCREEN_NOMINAL_* in xr_screen_ctrl.h
    public static final float NOMINAL_EDGE_TOL_DEG = 3.0f;
    public static final float NOMINAL_WIDTH_TOL = 0.01f;
    public static final float NOMINAL_MIN_W = 0.105104f; // 12 deg at 0.5 m
    public static final float NOMINAL_MAX_W = 114.2518f; // 110 deg at 40 m

    /**
     * The local screen's nominal flat width W, as native screenNominalWidthFor: what the size
     * controls set and a distance change keeps. A W kept by the caller stands while it accounts for
     * what is shown (at the 12° edge one no wider than shown, at the 110° edge one no narrower,
     * in between one within 1% of it); otherwise (none kept, 0; or the size was changed somewhere
     * that keeps none, such as 2D Settings) it is the width shown, fovDeg at distM.
     */
    public static float nominalWidthFor(float keptW, float fovDeg, float distM) {
        float d = clampDist(distM);
        float f = clampDistFov(fovDeg);
        float shown = Math.max(NOMINAL_MIN_W, Math.min(NOMINAL_MAX_W, flatWidthMeters(f, d)));
        if (!Float.isFinite(keptW) || keptW <= 0.0f) {
            return shown;
        }
        float w = Math.max(NOMINAL_MIN_W, Math.min(NOMINAL_MAX_W, keptW));
        if (f <= DIST_FOV_MIN_DEG + NOMINAL_EDGE_TOL_DEG && w <= shown * (1.0f + NOMINAL_WIDTH_TOL)) {
            return w;
        }
        if (f >= DIST_FOV_MAX_DEG - NOMINAL_EDGE_TOL_DEG && w >= shown * (1.0f - NOMINAL_WIDTH_TOL)) {
            return w;
        }
        if (Math.abs(w - shown) <= shown * NOMINAL_WIDTH_TOL) {
            return w;
        }
        return shown;
    }

    /**
     * The W the screen has, as native screenKeptNominalWidth: keptW where there is one (> 0, held
     * to the range), else the width shown, fovDeg at distM. Not checked against what is shown: a
     * head a little off the screen reads another angle off the same screen. nominalWidthFor is
     * the check, made once, for a W read back from a save against the size and distance saved
     * with it.
     */
    public static float keptNominalWidth(float keptW, float fovDeg, float distM) {
        if (Float.isFinite(keptW) && keptW > 0.0f) {
            return Math.max(NOMINAL_MIN_W, Math.min(NOMINAL_MAX_W, keptW));
        }
        return Math.max(NOMINAL_MIN_W, Math.min(NOMINAL_MAX_W,
                flatWidthMeters(clampDistFov(fovDeg), clampDist(distM))));
    }

    /** The angle a screen of nominal width W shows at distM, held to 12°..110° (native screenFovForNominalWidth). */
    public static float fovForNominalWidth(float nominalW, float distM) {
        return clampDistFov(fovDegFromFlatWidth(nominalW, clampDist(distM)));
    }

    /**
     * F4/C2: Applies a distance change to a screen of nominal width W, matching native
     * screenApplyDistanceNominal in xr_screen_ctrl.c verbatim. The distance stops only at its own
     * ends [0.5..40.0 m], the same for every screen size; W is kept and shown at
     * fovForNominalWidth (past 12° / 110° the width shown gives way to hold the angle, W does
     * not, so bringing the screen back puts back the angle it had). Writes [newFovDeg, newDistM]
     * into outFovAndDist (length >= 2) and returns true if the move was clamped at 0.5 or 40 m in
     * its direction.
     */
    public static boolean applyDistanceNominal(
            float nominalW, float curDistM, float targetDistM, float[] outFovAndDist) {
        float d0 = clampDist(curDistM);
        float target = Float.isFinite(targetDistM) ? targetDistM : d0;
        float w = (Float.isFinite(nominalW) && nominalW > 0.0f)
                ? Math.max(NOMINAL_MIN_W, Math.min(NOMINAL_MAX_W, nominalW))
                : flatWidthMeters(FOV_DEFAULT_DEG, d0);
        boolean hitLimit = false;
        float dNew;
        if (target > d0 + 1e-6f && target >= DIST_MAX_M - 1e-4f) {
            dNew = DIST_MAX_M;
            hitLimit = true;
        } else if (target < d0 - 1e-6f && target <= DIST_MIN_M + 1e-4f) {
            dNew = DIST_MIN_M;
            hitLimit = true;
        } else {
            dNew = clampDist(target);
        }
        float fovNew = fovForNominalWidth(w, dNew);
        if (outFovAndDist != null && outFovAndDist.length >= 2) {
            outFovAndDist[0] = fovNew;
            outFovAndDist[1] = dNew;
        }
        return hitLimit;
    }

    /**
     * applyDistanceNominal for a screen whose nominal width is the one it shows (curFovDeg at
     * curDistM): native screenApplyDistanceKeepingPhysicalWidth.
     */
    public static boolean applyDistanceKeepingPhysicalWidth(
            float curFovDeg, float curDistM, float targetDistM, float[] outFovAndDist) {
        float d0 = clampDist(curDistM);
        return applyDistanceNominal(flatWidthMeters(clampDistFov(curFovDeg), d0), d0,
                targetDistM, outFovAndDist);
    }

    /**
     * R8: Formats a 10-float screen pose with an explicit 11th field encoding whether the saved
     * orientation carries an intentional pitch (1) vs legacy vertical-only pose (0).
     */
    public static String formatSavedPose(float[] src, int offset, boolean hasExplicitPitch) {
        return formatSavedPose(src, offset, hasExplicitPitch, null, 0);
    }

    /**
     * The same, followed by the point the screen was last squared to (fields 12-14), so a
     * restored placement reads its cog Tilt against it rather than the origin. A null or
     * non-finite reference is left out.
     */
    public static String formatSavedPose(float[] src, int offset, boolean hasExplicitPitch,
                                         float[] faceRef, int faceRefOffset) {
        return formatSavedPose(src, offset, hasExplicitPitch, faceRef, faceRefOffset, null, 0);
    }

    /**
     * The same, followed after the face reference by the near-screen state the placement is in
     * (field 15: 1 the strip, 0 the band) and the distance it reads (field 16, metres: where the
     * screen was put), so a restored screen starts in the same state. Left out with the face
     * reference, or when null or not usable.
     */
    public static String formatSavedPose(float[] src, int offset, boolean hasExplicitPitch,
                                         float[] faceRef, int faceRefOffset,
                                         float[] near, int nearOffset) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) sb.append(',');
            sb.append(src[offset + i]);
        }
        sb.append(',').append(hasExplicitPitch ? '1' : '0');
        if (faceRef != null && faceRef.length >= faceRefOffset + 3) {
            boolean finite = true;
            for (int i = 0; i < 3; i++) {
                finite &= Float.isFinite(faceRef[faceRefOffset + i]);
            }
            if (finite) {
                for (int i = 0; i < 3; i++) {
                    sb.append(',').append(faceRef[faceRefOffset + i]);
                }
                if (near != null && near.length >= nearOffset + 2
                        && Float.isFinite(near[nearOffset]) && Float.isFinite(near[nearOffset + 1])
                        && near[nearOffset + 1] > 0.0f) {
                    sb.append(',').append(near[nearOffset] >= 0.5f ? '1' : '0');
                    sb.append(',').append(near[nearOffset + 1]);
                }
            }
        }
        return sb.toString();
    }

    /**
     * R8: Parses a saved pose string (10-field legacy format or 11-field format with explicit pitch
     * flag) into outPose[0..9] and outHasExplicitPitch[0]. Returns false if malformed.
     */
    public static boolean parseSavedPose(String saved, float[] outPose, boolean[] outHasExplicitPitch) {
        return parseSavedPose(saved, outPose, outHasExplicitPitch, null);
    }

    /**
     * The same, also reading the face reference (fields 12-14) into outFaceRef[0..2], with
     * outFaceRef[3] set to 1 when one was there and 0 when not (a pose saved by an earlier build,
     * or malformed reference fields, still parses, without it).
     */
    public static boolean parseSavedPose(String saved, float[] outPose, boolean[] outHasExplicitPitch,
                                         float[] outFaceRef) {
        return parseSavedPose(saved, outPose, outHasExplicitPitch, outFaceRef, null);
    }

    /**
     * The same, also reading the near-screen state and its distance (fields 15-16) into
     * outNear[0..1], with outNear[2] set to 1 when they were there and 0 when not (a pose saved by
     * an earlier build, or malformed fields, still parses, without them).
     */
    public static boolean parseSavedPose(String saved, float[] outPose, boolean[] outHasExplicitPitch,
                                         float[] outFaceRef, float[] outNear) {
        if (saved == null || outPose == null || outPose.length < 10) {
            return false;
        }
        String[] parts = saved.split(",");
        if (parts.length < 9) {
            return false;
        }
        try {
            for (int i = 0; i < 9; i++) {
                outPose[i] = Float.parseFloat(parts[i]);
            }
            outPose[9] = parts.length >= 10 ? Float.parseFloat(parts[9]) : -1.0f;
            boolean explicitPitch = parts.length >= 11 && "1".equals(parts[10].trim());
            if (outHasExplicitPitch != null && outHasExplicitPitch.length > 0) {
                outHasExplicitPitch[0] = explicitPitch;
            }
        } catch (NumberFormatException e) {
            return false;
        }
        if (outFaceRef != null && outFaceRef.length >= 4) {
            outFaceRef[3] = 0.0f;
            if (parts.length >= 14) {
                try {
                    float x = Float.parseFloat(parts[11]);
                    float y = Float.parseFloat(parts[12]);
                    float z = Float.parseFloat(parts[13]);
                    if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z)) {
                        outFaceRef[0] = x;
                        outFaceRef[1] = y;
                        outFaceRef[2] = z;
                        outFaceRef[3] = 1.0f;
                    }
                } catch (NumberFormatException e) {
                    // The pose itself is good: restore it against the origin
                }
            }
        }
        if (outNear != null && outNear.length >= 3) {
            outNear[2] = 0.0f;
            if (parts.length >= 16) {
                try {
                    String state = parts[14].trim();
                    float d = Float.parseFloat(parts[15]);
                    if (("0".equals(state) || "1".equals(state)) && Float.isFinite(d) && d > 0.0f) {
                        outNear[0] = "1".equals(state) ? 1.0f : 0.0f;
                        outNear[1] = d;
                        outNear[2] = 1.0f;
                    }
                } catch (NumberFormatException e) {
                    // The pose itself is good: the latch starts unseeded, as for an earlier build's
                }
            }
        }
        return true;
    }

    /** Equivalent 16:9 diagonal inches per ux-spec.md §6.12. */
    public static int diagonalInches(float fovDeg, float distM) {
        float widthM = flatWidthMeters(fovDeg, distM);
        float diagM = widthM / DIAG_WIDTH_RATIO;
        return Math.round(diagM / METRES_PER_INCH);
    }

    /** Continuous curvature radius R = D / c, or 0 when flat (<= 0%). */
    public static float curvatureRadiusMeters(float distM, int curvaturePercent) {
        int clamped = clampCurvature(curvaturePercent);
        if (clamped <= 0) {
            return 0.0f;
        }
        float c = clamped / 100.0f;
        return Math.max(0.05f, distM) / c;
    }

    /** Normalized [0..1] scale bar position for size (linear 30°..90°). */
    public static float sizeNorm(float fovDeg) {
        float clamped = clampFov(fovDeg);
        return (clamped - FOV_MIN_DEG) / (FOV_MAX_DEG - FOV_MIN_DEG);
    }

    /** Normalized [0..1] scale bar position for distance (logarithmic 0.5 m..40 m). */
    public static float distNorm(float distM) {
        float clamped = clampDist(distM);
        return (float)(Math.log(clamped / DIST_MIN_M) / Math.log(DIST_MAX_M / DIST_MIN_M));
    }

    /** Quantizes normalized slider progress [0..1] into [0..PROGRESS_BUCKETS]. */
    public static int quantizeProgressBucket(float norm) {
        float clamped = Math.max(0.0f, Math.min(1.0f, norm));
        return Math.round(clamped * PROGRESS_BUCKETS);
    }

    /** Converts a quantized progress bucket back to [0..1]. */
    public static float quantizedProgress(int bucket) {
        int clamped = Math.max(0, Math.min(PROGRESS_BUCKETS, bucket));
        return clamped / (float)PROGRESS_BUCKETS;
    }

    /** Preset index 0..3 if within 0.55° of a detent, else SCREEN_PRESET_NONE (-1). */
    public static int sizePresetIndex(float fovDeg) {
        for (int i = 0; i < FOV_DETENTS.length; i++) {
            if (Math.abs(fovDeg - FOV_DETENTS[i]) <= 0.55f) {
                return i;
            }
        }
        return SCREEN_PRESET_NONE;
    }

    /**
     * Formats the screen-adjust readout line from already-rounded displayed units
     * without allocating String.format Formatter instances:
     *   Distance: "↕ 3.4 m · 中 50° · 143 寸"
     *   Size:     "↔ 大 62° · 3.0 m · 163 寸"
     */
    public static String formatReadoutDisplay(int axis, int fovDegRounded, int distTenths,
                                              int inches, int presetIdx,
                                              String[] presetLabels, String inchUnit) {
        int safeDist = Math.max(0, distTenths);
        StringBuilder sb = new StringBuilder(32);
        String preset = (presetLabels != null && presetIdx >= 0 && presetIdx < presetLabels.length)
                ? presetLabels[presetIdx] : null;
        if (axis == ADJUST_AXIS_DIST) {
            sb.append("↕ ")
              .append(safeDist / 10).append('.').append(safeDist % 10).append(" m · ");
            if (preset != null && !preset.isEmpty()) {
                sb.append(preset).append(' ');
            }
            sb.append(fovDegRounded).append("° · ")
              .append(inches).append(' ').append(inchUnit != null ? inchUnit : "");
        } else {
            sb.append("↔ ");
            if (preset != null && !preset.isEmpty()) {
                sb.append(preset).append(' ');
            }
            sb.append(fovDegRounded).append("° · ")
              .append(safeDist / 10).append('.').append(safeDist % 10).append(" m · ")
              .append(inches).append(' ').append(inchUnit != null ? inchUnit : "");
        }
        return sb.toString();
    }

    /** Convenience overload accepting 0.1° and cm inputs directly. */
    public static String formatReadoutText(int axis, int fovTenths, int distCm, int inches,
                                           int presetIdx, String[] presetLabels, String inchUnit) {
        int fovRounded = Math.round(fovTenths / 10.0f);
        int distTenths = Math.round(distCm / 10.0f);
        return formatReadoutDisplay(axis, fovRounded, distTenths, inches, presetIdx,
                presetLabels, inchUnit);
    }

    /**
     * Change-gated cache for the screen-adjust readout HUD:
     * - Rebuilds the formatted string ONLY when displayed integer units change
     * - Signals a texture redraw/upload ONLY when the formatted string OR the
     *   1/64-quantized slider bucket changes
     */
    public static final class ReadoutCache {
        private int textAxis = Integer.MIN_VALUE;
        private int textFovDeg = Integer.MIN_VALUE;
        private int textDistTenths = Integer.MIN_VALUE;
        private int textInches = Integer.MIN_VALUE;
        private int textPreset = Integer.MIN_VALUE;
        private String cachedText = "";
        private String uploadedText = null;
        private int uploadedBucket = Integer.MIN_VALUE;
        private int stringFormatCount = 0;

        public void reset() {
            textAxis = Integer.MIN_VALUE;
            textFovDeg = Integer.MIN_VALUE;
            textDistTenths = Integer.MIN_VALUE;
            textInches = Integer.MIN_VALUE;
            textPreset = Integer.MIN_VALUE;
            cachedText = "";
            uploadedText = null;
            uploadedBucket = Integer.MIN_VALUE;
        }

        public boolean update(int axis, int fovTenths, int distCm, int inches, int presetIdx,
                              String[] presetLabels, String inchUnit) {
            int fovDeg = Math.round(fovTenths / 10.0f);
            int distTenths = Math.round(distCm / 10.0f);
            if (axis != textAxis || fovDeg != textFovDeg || distTenths != textDistTenths
                    || inches != textInches || presetIdx != textPreset) {
                textAxis = axis;
                textFovDeg = fovDeg;
                textDistTenths = distTenths;
                textInches = inches;
                textPreset = presetIdx;
                cachedText = formatReadoutDisplay(axis, fovDeg, distTenths, inches, presetIdx,
                        presetLabels, inchUnit);
                stringFormatCount++;
            }
            float progress = axis == ADJUST_AXIS_DIST
                    ? distNorm(distCm / 100.0f)
                    : sizeNorm(fovTenths / 10.0f);
            int bucket = quantizeProgressBucket(progress);
            if (bucket != uploadedBucket || !cachedText.equals(uploadedText)) {
                uploadedBucket = bucket;
                uploadedText = cachedText;
                return true;
            }
            return false;
        }

        public String getText() {
            return cachedText;
        }

        public float getQuantizedProgress() {
            return quantizedProgress(uploadedBucket);
        }

        public int getProgressBucket() {
            return uploadedBucket;
        }

        public int getStringFormatCount() {
            return stringFormatCount;
        }
    }

    /**
     * Computes simultaneous OpenXR composition layers per ux-spec.md §6.5.
     * Matches native screenLayerBudgetCount in xr_screen_ctrl.c: the dimmer/room
     * slot is always counted (1 layer in every playback state).
     */
    public static int layerBudgetCount(boolean inRoom, boolean stereo, boolean hasDanmaku,
                                       boolean hasSubtitle, boolean hasControlBar,
                                       boolean hasPalette, boolean hasReadout, boolean hasToast,
                                       boolean hasCard, boolean hasPointer,
                                       boolean hasController, boolean hasGlow) {
        int count = 1; // §6.5: dimmer (passthrough/void) OR 3D room is always 1 slot
        if (hasGlow) count += 1;
        count += stereo ? 2 : 1;
        if (hasDanmaku) count += 2;
        if (hasSubtitle) count += 1;
        if (hasControlBar && !hasReadout) count += 1;
        if (hasPalette) count += 1;
        if (hasReadout || hasToast) count += 1;
        if (hasCard) count += 1;
        if (hasPointer) count += 2;
        if (hasController) count += 1;
        return count;
    }

    /** Formats §6.13 direct danmaku-zone drag readout strings from Android string resources (B9c). */
    public static String formatDanmakuZoneReadout(Context ctx, int axis, int totalW,
                                                  int gapTenths, int rows, int effPos,
                                                  int areaOrd, int clampMask) {
        int clampedRows = Math.max(1, Math.min(5, rows));
        float gapDeg = gapTenths / 10.0f;
        if (axis == DMZONE_AXIS_GAP) {
            if (gapDeg < -0.05f) {
                return ctx.getString(R.string.vr_dmzone_readout_gap_overlap,
                        String.format(Locale.US, "%.1f", Math.abs(gapDeg)), totalW, clampedRows);
            }
            String gapStr = Math.abs(gapDeg) < 0.05f
                    ? "0.0" : String.format(Locale.US, "%.1f", gapDeg);
            return ctx.getString(R.string.vr_dmzone_readout_gap, gapStr, totalW, clampedRows);
        }
        if (axis == DMZONE_AXIS_ROWS) {
            if (gapDeg < -0.05f) {
                return ctx.getString(R.string.vr_dmzone_readout_rows_overlap,
                        clampedRows, totalW, String.format(Locale.US, "%.1f", Math.abs(gapDeg)));
            }
            String gapStr = Math.abs(gapDeg) < 0.05f
                    ? "0.0" : String.format(Locale.US, "%.1f", gapDeg);
            return ctx.getString(R.string.vr_dmzone_readout_rows, clampedRows, totalW, gapStr);
        }
        String posLabel;
        if (effPos == DANMAKU_POS_ABOVE) {
            posLabel = ctx.getString(R.string.vr_palette_dm_pos_above);
        } else if (effPos == DANMAKU_POS_BELOW) {
            posLabel = ctx.getString(R.string.vr_palette_dm_pos_below);
        } else if (effPos == DANMAKU_POS_SURROUND) {
            posLabel = ctx.getString(R.string.vr_palette_dm_pos_surround);
        } else if (effPos == DANMAKU_POS_INSIDE) {
            posLabel = ctx.getString(R.string.vr_palette_dm_pos_inside);
        } else {
            posLabel = ctx.getString(R.string.vr_palette_dm_pos_cross);
        }
        String clampWhy = (clampMask & DANMAKU_CLAMP_NO_CYL) != 0
                ? ctx.getString(R.string.vr_palette_dm_clamp_no_cyl)
                : ((clampMask & DANMAKU_CLAMP_ROOM_WIDTH) != 0
                        ? ctx.getString(R.string.vr_palette_dm_clamp_room) : null);
        if (effPos == DANMAKU_POS_CROSS || effPos == DANMAKU_POS_INSIDE) {
            int areaRes = areaOrd == 0 ? R.string.vr_palette_area_full
                    : (areaOrd == 2 ? R.string.vr_palette_area_quarter : R.string.vr_palette_area_half);
            String areaLabel = ctx.getString(areaRes);
            return clampWhy != null
                    ? ctx.getString(R.string.vr_dmzone_readout_width_cross_clamped,
                            totalW, posLabel, areaLabel, clampWhy)
                    : ctx.getString(R.string.vr_dmzone_readout_width_cross,
                            totalW, posLabel, areaLabel);
        }
        return clampWhy != null
                ? ctx.getString(R.string.vr_dmzone_readout_width_strip_clamped,
                        totalW, posLabel, clampedRows, clampWhy)
                : ctx.getString(R.string.vr_dmzone_readout_width_strip,
                        totalW, posLabel, clampedRows);
    }

    /** S5: Pure readout bar geometry driven directly by native lastLayout drawn width & min/max. */
    public static final class DanmakuZoneReadoutBar {
        public final int displayWidthDeg;
        public final float progress;
        public final float[] ticks;
        public final String[] tickLabels;

        public DanmakuZoneReadoutBar(int displayWidthDeg, float progress,
                                     float[] ticks, String[] tickLabels) {
            this.displayWidthDeg = displayWidthDeg;
            this.progress = progress;
            this.ticks = ticks;
            this.tickLabels = tickLabels;
        }
    }

    public static DanmakuZoneReadoutBar computeDanmakuZoneReadoutBar(
            int axis, float effWidthDeg, float minWidthDeg, float maxWidthDeg,
            float screenFovDeg, int gapTenths, int rows, int effPos) {
        int displayW = Math.round(effWidthDeg);
        if (axis == DMZONE_AXIS_GAP) {
            float gapDeg = gapTenths / 10.0f;
            float minG = 1.0f;
            float progress = Math.max(0.0f, Math.min(1.0f, (gapDeg - minG) / (6.0f - minG)));
            float[] ticks = new float[] { 0.0f };
            String[] tickLabels = new String[] { "+1°" };
            return new DanmakuZoneReadoutBar(displayW, progress, ticks, tickLabels);
        }
        if (axis == DMZONE_AXIS_ROWS) {
            int clampedRows = Math.max(1, Math.min(5, rows));
            float progress = (clampedRows - 1) / 4.0f;
            return new DanmakuZoneReadoutBar(
                    displayW, progress,
                    new float[] { 0.0f, 0.5f, 1.0f },
                    new String[] { "1", "3", "5" });
        }
        float minW = minWidthDeg;
        float maxW = Math.max(minW, maxWidthDeg);
        float span = maxW - minW;
        float progress = span > 0.05f
                ? Math.max(0.0f, Math.min(1.0f, (effWidthDeg - minW) / span))
                : 1.0f;
        if (span <= 0.5f) {
            return new DanmakuZoneReadoutBar(
                    displayW, progress,
                    new float[] { 0.0f },
                    new String[] { Math.round(maxW) + "°" });
        }
        // T4 / F3: CROSS ticks are S+8 / S+20 / max; ABOVE / BELOW include S+20 (F3 default) and S+40.
        float[] posBuf = new float[4];
        String[] lblBuf = new String[4];
        int n = 0;
        posBuf[n] = 0.0f;
        lblBuf[n] = Math.round(minW) + "°";
        n++;
        float w20 = screenFovDeg + 20.0f;
        if (w20 > minW + 0.5f && w20 < maxW - 0.5f) {
            posBuf[n] = (w20 - minW) / span;
            lblBuf[n] = Math.round(w20) + "°";
            n++;
        }
        if (effPos != DANMAKU_POS_CROSS) {
            float w40 = screenFovDeg + 40.0f;
            if (w40 > minW + 0.5f && w40 < maxW - 0.5f) {
                posBuf[n] = (w40 - minW) / span;
                lblBuf[n] = Math.round(w40) + "°";
                n++;
            }
        }
        posBuf[n] = 1.0f;
        lblBuf[n] = Math.round(maxW) + "°";
        n++;
        float[] ticks = new float[n];
        String[] tickLabels = new String[n];
        System.arraycopy(posBuf, 0, ticks, 0, n);
        System.arraycopy(lblBuf, 0, tickLabels, 0, n);
        return new DanmakuZoneReadoutBar(displayW, progress, ticks, tickLabels);
    }

    /** Normalized [0..1] logarithmic bar position for surround sphere radius (0.8..6.0 m). */
    public static float surroundDistNorm(float distM) {
        float clamped = Math.max(SURROUND_DIST_MIN_M, Math.min(SURROUND_DIST_MAX_M, distM));
        return (float)(Math.log(clamped / SURROUND_DIST_MIN_M)
                / Math.log(SURROUND_DIST_MAX_M / SURROUND_DIST_MIN_M));
    }

    /** Normalized [0..1] linear bar position for surround band elevation (-70..+70 deg). */
    public static float surroundElevNorm(float elevDeg) {
        float clamped = Math.max(SURROUND_ELEV_MIN_DEG, Math.min(SURROUND_ELEV_MAX_DEG, elevDeg));
        return (clamped - SURROUND_ELEV_MIN_DEG) / (SURROUND_ELEV_MAX_DEG - SURROUND_ELEV_MIN_DEG);
    }

    /** Pure Context-free formatter for surround sphere-drag readout (elevation deg, distance m). */
    public static String formatSurroundReadoutDisplay(int axis, int elevTenths, int radiusCm) {
        int elevRounded = Math.round(elevTenths / 10.0f);
        String elevStr = elevRounded > 0 ? ("+" + elevRounded) : String.valueOf(elevRounded);
        float distM = Math.max(SURROUND_DIST_MIN_M, Math.min(SURROUND_DIST_MAX_M, radiusCm / 100.0f));
        String distStr = String.format(Locale.US, "%.1f", distM);
        if (axis == DMZONE_AXIS_SURROUND_DIST) {
            return "↕ 距离 " + distStr + " m · 仰角 " + elevStr + "°";
        }
        return "◎ 仰角 " + elevStr + "° · 距离 " + distStr + " m";
    }

    /** Formats localized surround sphere-drag readout (elevation deg, distance m) for TOAST_DMZONE_READOUT. */
    public static String formatSurroundReadout(Context ctx, int axis, int elevTenths, int radiusCm) {
        int elevRounded = Math.round(elevTenths / 10.0f);
        String elevStr = elevRounded > 0 ? ("+" + elevRounded) : String.valueOf(elevRounded);
        float distM = Math.max(SURROUND_DIST_MIN_M, Math.min(SURROUND_DIST_MAX_M, radiusCm / 100.0f));
        String distStr = String.format(Locale.US, "%.1f", distM);
        if (axis == DMZONE_AXIS_SURROUND_DIST) {
            return ctx.getString(R.string.vr_dmzone_readout_surround_dist, distStr, elevStr);
        }
        return ctx.getString(R.string.vr_dmzone_readout_surround_pos, elevStr, distStr);
    }

    /** Computes readout scale bar geometry for surround elevation (-70..+70 deg) or radius (0.8..6.0 m). */
    public static DanmakuZoneReadoutBar computeSurroundReadoutBar(int axis, int elevTenths, int radiusCm) {
        if (axis == DMZONE_AXIS_SURROUND_DIST) {
            float distM = Math.max(SURROUND_DIST_MIN_M, Math.min(SURROUND_DIST_MAX_M, radiusCm / 100.0f));
            return new DanmakuZoneReadoutBar(
                    Math.round(elevTenths / 10.0f),
                    surroundDistNorm(distM),
                    new float[] {
                            0.0f,
                            surroundDistNorm(1.8f),
                            surroundDistNorm(3.0f),
                            1.0f
                    },
                    new String[] { "0.8", "1.8", "3.0", "6.0" });
        }
        float elevDeg = elevTenths / 10.0f;
        return new DanmakuZoneReadoutBar(
                Math.round(elevDeg),
                surroundElevNorm(elevDeg),
                new float[] { 0.0f, 0.5f, 1.0f },
                new String[] { "-70°", "0°", "+70°" });
    }

    /**
     * A local placement value in centimetres, from its decimetre key and the centimetre key
     * beside it. The centimetre key counts only while it still rounds to the decimetre key:
     * anything that writes decimetres alone (an older build, 2D Settings) has moved the value
     * since, and what it wrote stands. Without one (stores from before the centimetre keys)
     * the decimetres are the value.
     */
    public static int localCentimetres(int dm, boolean hasCm, int cm) {
        if (hasCm && Math.abs(cm - dm * 10) <= 5) {
            return cm;
        }
        return dm * 10;
    }

    public static int clampLocalDistCm(int cm) {
        return Math.max(MIN_SCREEN_DIST_CM, Math.min(MAX_SCREEN_DIST_CM, cm));
    }

    public static int clampLocalSizeCm(int cm) {
        return Math.max(MIN_SCREEN_SIZE_CM, Math.min(MAX_SCREEN_SIZE_CM, cm));
    }
}
