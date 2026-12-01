package com.limelight.local;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.limelight.binding.video.XrShared;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * The strip along the bottom of the picture in local playback: play or pause,
 * elapsed time, the track, and the total. Drawn here, shown by the renderer
 * (addTransportLayer in xr_layers.c), and hit tested here off the pointer's
 * place on the picture, so the geometry below has to match that function:
 * the strip is the picture's width less a 2% margin each side, the same
 * margin under it, and TEX_H / TEX_W as tall as it is wide.
 */
final class TransportBar {
    // Shared with xr_shared.h so C hit-testing, curved cylinder rendering, and Java drawing agree
    static final int TEX_W = XrShared.TRANSPORT_WIDTH;
    static final int TEX_H = XrShared.TRANSPORT_HEIGHT;
    private static final float MARGIN = XrShared.TRANSPORT_MARGIN_FRAC;

    // Texture x of each part inside 1536x112 strip:
    // Left permanent Back/Exit pill [<] followed by single [Play/Pause] or multi [|<] [Play/Pause] [>|].
    // Right permanent 「调整」 pill (visible in both controller and hand-tracking modes).
    static final float BACK_X0 = 18f;
    static final float BACK_X1 = 80f;
    static final float PLAY_SINGLE_X0 = 96f;
    static final float PLAY_SINGLE_X1 = 160f;
    private static final float BTN_END = PLAY_SINGLE_X1;
    private static final float TRACK_START = 356f;
    // Multi-episode left controls right of [<]: [|<] [Play/Pause] [>|]
    static final float EP_PREV_X0 = 96f;
    static final float EP_PREV_X1 = 148f;
    static final float EP_PLAY_X0 = 156f;
    static final float EP_PLAY_X1 = 214f;
    static final float EP_NEXT_X0 = 222f;
    static final float EP_NEXT_X1 = 274f;
    private static final float TRACK_START_WITH_EP = 466f;
    private static final float ADJUST_X0 = TEX_W - 188f;          // 1348 (always visible in player)
    private static final float ADJUST_X1 = TEX_W - 24f;           // 1512
    private static final float DANMAKU_W = 78f;
    private static final float DANMAKU_X1_NO_ADJ = TEX_W - 24f;   // 1512
    private static final float DANMAKU_X0_NO_ADJ = DANMAKU_X1_NO_ADJ - DANMAKU_W; // 1434
    private static final float DANMAKU_X1_WITH_ADJ = ADJUST_X0 - 16f; // 1332
    private static final float DANMAKU_X0_WITH_ADJ = DANMAKU_X1_WITH_ADJ - DANMAKU_W; // 1254
    private static final float SPEED_W = 102f;
    private static final float QUALITY_W = 112f;
    private static final float PILL_GAP = 14f;
    private static final float TIME_RIGHT_W = 176f;

    // Error state pill buttons on the right of the strip
    private static final float ERR_RETRY_X0 = TEX_W - 436f;
    private static final float ERR_RETRY_X1 = TEX_W - 236f;
    private static final float ERR_BACK_X0 = TEX_W - 216f;
    private static final float ERR_BACK_X1 = TEX_W - 32f;

    private Bitmap bitmap = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888);
    private Canvas canvas = new Canvas(bitmap);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ByteBuffer[] buffers = new ByteBuffer[2];
    private int next;
    /** Last retry-pill label measured and its fitted size. */
    private String fitLabel;
    private float fitLabelSize;
    private volatile float aspect;  // effective display width over height
    private volatile float yieldVFrac; // downward shift fraction when BELOW danmaku zone is active
    private volatile float barScale = 1.0f; // R9: physical scale >= 1.0 to hold >= 2.2 deg angular height

    TransportBar(int videoWidth, int videoHeight) {
        aspect = (float) videoWidth / Math.max(1, videoHeight);
        for (int i = 0; i < buffers.length; i++) {
            buffers[i] = ByteBuffer.allocateDirect(TEX_W * TEX_H * 4).order(ByteOrder.nativeOrder());
        }
        paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
    }

    /** Updates effective per-eye display aspect (e.g. Full-SBS 3840x1080 -> 16:9). */
    void setDisplayAspect(float widthOverHeight) {
        if (widthOverHeight > 0.1f && widthOverHeight < 10.0f) {
            aspect = widthOverHeight;
        }
    }

    /** R9: Updates transport bar scale factor from current screen FOV & distance. */
    void setScreenScaleFor(float screenFovDeg, float screenDistM) {
        float flatW = com.limelight.binding.video.ScreenReadout.flatWidthMeters(screenFovDeg, screenDistM);
        barScale = com.limelight.binding.video.ScreenReadout.transportScaleForDistance(flatW, screenDistM);
    }

    /** Shared clamp matching native screenClampTransportYieldVFrac (A3). */
    static float clampYieldVFrac(float vFrac) {
        if (!(vFrac > 0f)) {
            return 0f;
        }
        return Math.min(XrShared.TRANSPORT_YIELD_VFRAC_MAX, vFrac);
    }

    /** Pure hit-test helper matching native screenTransportBarHitScaled & drawn bar geometry. */
    static float computeTexX(float u, float v, float aspect, float yieldVFrac, float barScale) {
        float clampedYield = clampYieldVFrac(yieldVFrac);
        float scale = barScale > 1.0f
                ? Math.min(com.limelight.binding.video.ScreenReadout.TRANSPORT_MAX_DIST_SCALE, barScale)
                : 1.0f;
        float barUWidth = (1f - 2f * MARGIN) * scale;
        float uMin = 0.5f - barUWidth * 0.5f;
        float uMax = 0.5f + barUWidth * 0.5f;
        float stripH = barUWidth * TEX_H / TEX_W * aspect;
        float bottom = 1f - MARGIN * aspect + clampedYield;
        float top = bottom - stripH;
        float slack = stripH * 0.35f;
        if (v < top - slack || v > bottom + slack || u < uMin || u > uMax) {
            return Float.NaN;
        }
        return (u - uMin) / barUWidth * TEX_W;
    }

    /** Pure hit-test helper matching native screenTransportBarHitYielded & drawn bar geometry. */
    static float computeTexX(float u, float v, float aspect, float yieldVFrac) {
        return computeTexX(u, v, aspect, yieldVFrac, 1.0f);
    }

    /** Shifts hit-testing downward to match native yielded transport bar placement (G5a §6.13). */
    void setYieldVFrac(float vFrac) {
        yieldVFrac = clampYieldVFrac(vFrac);
    }

    // ---- where the strip is on the picture, u and v in 0..1, v down ----

    /** Texture x under picture u, or NaN when the point is off the strip. */
    float texX(float u, float v) {
        return computeTexX(u, v, aspect, yieldVFrac, barScale);
    }

    static boolean onBackButton(float x) {
        return !Float.isNaN(x) && x >= BACK_X0 - 8f && x <= BACK_X1 + 6f;
    }

    static boolean onButton(float x) {
        return !Float.isNaN(x) && x > BACK_X1 + 6f && x <= BTN_END + 14f;
    }

    static boolean onPlayPauseButton(float x, boolean showEpisodeButtons) {
        if (Float.isNaN(x)) {
            return false;
        }
        if (!showEpisodeButtons) {
            return onButton(x);
        }
        return x > EP_PREV_X1 + 4f && x <= EP_PLAY_X1 + 4f;
    }

    static boolean onPrevEpisodeButton(float x, boolean showEpisodeButtons) {
        return showEpisodeButtons && !Float.isNaN(x) && x > BACK_X1 + 6f && x <= EP_PREV_X1 + 4f;
    }

    static boolean onNextEpisodeButton(float x, boolean showEpisodeButtons) {
        return showEpisodeButtons && !Float.isNaN(x) && x > EP_PLAY_X1 + 4f && x <= EP_NEXT_X1 + 8f;
    }

    static float trackStart(boolean showEpisodeButtons) {
        return showEpisodeButtons ? TRACK_START_WITH_EP : TRACK_START;
    }

    static float danmakuX0(boolean showAdjustButton) {
        return showAdjustButton ? DANMAKU_X0_WITH_ADJ : DANMAKU_X0_NO_ADJ;
    }

    static float danmakuX1(boolean showAdjustButton) {
        return showAdjustButton ? DANMAKU_X1_WITH_ADJ : DANMAKU_X1_NO_ADJ;
    }

    static float speedX1(boolean showAdjustButton, boolean showDanmakuToggle) {
        if (showDanmakuToggle) {
            return danmakuX0(showAdjustButton) - PILL_GAP;
        }
        return showAdjustButton ? (ADJUST_X0 - PILL_GAP) : (TEX_W - 24f);
    }

    static float speedX0(boolean showAdjustButton, boolean showDanmakuToggle) {
        return speedX1(showAdjustButton, showDanmakuToggle) - SPEED_W;
    }

    static float qualityX1(boolean showAdjustButton, boolean showDanmakuToggle, boolean showSpeedButton) {
        if (showSpeedButton) {
            return speedX0(showAdjustButton, showDanmakuToggle) - PILL_GAP;
        }
        if (showDanmakuToggle) {
            return danmakuX0(showAdjustButton) - PILL_GAP;
        }
        return showAdjustButton ? (ADJUST_X0 - PILL_GAP) : (TEX_W - 24f);
    }

    static float qualityX0(boolean showAdjustButton, boolean showDanmakuToggle, boolean showSpeedButton) {
        return qualityX1(showAdjustButton, showDanmakuToggle, showSpeedButton) - QUALITY_W;
    }

    static boolean onQualityButton(float x, boolean showAdjustButton, boolean showDanmakuToggle,
                                   boolean showSpeedButton, boolean showQualityButton) {
        return showQualityButton && !Float.isNaN(x)
                && x >= qualityX0(showAdjustButton, showDanmakuToggle, showSpeedButton) - 6f
                && x <= qualityX1(showAdjustButton, showDanmakuToggle, showSpeedButton) + 6f;
    }

    /** Per-eye resolution badge for local/single-stream video (handles Full-SBS & Full-OU). */
    static String formatResolutionBadge(int videoW, int videoH, StereoSourceFormat format) {
        int[] dims = effectivePerEyeDims(videoW, videoH, format);
        int ew = dims[0];
        int eh = dims[1];
        if (ew <= 0 || eh <= 0) {
            return "画质";
        }
        if (eh >= 2000 || ew >= 3600) {
            return "4K";
        }
        if (eh >= 1350 || ew >= 2400) {
            return "1440P";
        }
        if (eh >= 1000 || ew >= 1800) {
            return "1080P";
        }
        if (eh >= 680 || ew >= 1200) {
            return "720P";
        }
        return "SD";
    }

    /** Full human-readable per-eye spec such as "1080P · 1920×1080", or "" when unknown. */
    static String formatResolutionSpec(int videoW, int videoH, StereoSourceFormat format) {
        int[] dims = effectivePerEyeDims(videoW, videoH, format);
        int ew = dims[0];
        int eh = dims[1];
        if (ew <= 0 || eh <= 0) {
            return "";
        }
        return formatResolutionBadge(videoW, videoH, format) + " · " + ew + "×" + eh;
    }

    private static int[] effectivePerEyeDims(int videoW, int videoH, StereoSourceFormat format) {
        if (videoW <= 0 || videoH <= 0) {
            return new int[] { 0, 0 };
        }
        float raw = (float) videoW / (float) videoH;
        if (format == StereoSourceFormat.SBS && raw >= PaletteController.FULL_SBS_MIN_RATIO) {
            return new int[] { Math.max(1, videoW / 2), videoH };
        }
        if (format == StereoSourceFormat.OU && raw <= PaletteController.FULL_OU_MAX_RATIO) {
            return new int[] { videoW, Math.max(1, videoH / 2) };
        }
        return new int[] { videoW, videoH };
    }

    /** Shortens a plugin quality label so it stays crisp inside the 112px transport pill. */
    static String compactQualityLabel(String rawLabel) {
        if (rawLabel == null) {
            return "画质";
        }
        String s = rawLabel.trim();
        if (s.isEmpty()) {
            return "画质";
        }
        String upper = s.toUpperCase(Locale.ROOT);
        if (s.contains("切换中")) {
            return "切换中";
        }
        if (s.contains("原画") || upper.equals("DIRECT") || upper.equals("RAW")) {
            return "原画";
        }
        if (upper.contains("4K") || upper.contains("2160")) {
            return upper.contains("60") ? "4K60" : "4K";
        }
        if (upper.contains("1440") || upper.contains("2K")) {
            return "1440P";
        }
        if (upper.contains("1080")) {
            return upper.contains("60") ? "1080P60" : "1080P";
        }
        if (upper.contains("720")) {
            return upper.contains("60") ? "720P60" : "720P";
        }
        if (upper.contains("480")) {
            return "480P";
        }
        if (upper.contains("360")) {
            return "360P";
        }
        int paren = s.indexOf('(');
        if (paren > 0) {
            s = s.substring(0, paren).trim();
        }
        int sp = s.indexOf(' ');
        if (sp > 0 && s.length() > 6) {
            s = s.substring(0, sp).trim();
        }
        return s.isEmpty() ? "画质" : s;
    }

    static boolean onAdjustButton(float x, boolean showAdjustButton) {
        return showAdjustButton && !Float.isNaN(x) && x >= ADJUST_X0 - 8f && x <= ADJUST_X1 + 8f;
    }

    static boolean onDanmakuButton(float x, boolean showDanmakuToggle) {
        return onDanmakuButton(x, false, showDanmakuToggle);
    }

    static boolean onDanmakuButton(float x, boolean showAdjustButton, boolean showDanmakuToggle) {
        return showDanmakuToggle && !Float.isNaN(x)
                && x >= danmakuX0(showAdjustButton) - 8f
                && x <= danmakuX1(showAdjustButton) + 8f;
    }

    static boolean onSpeedButton(float x, boolean showAdjustButton, boolean showDanmakuToggle,
                                 boolean showSpeedButton) {
        return showSpeedButton && !Float.isNaN(x)
                && x >= speedX0(showAdjustButton, showDanmakuToggle) - 6f
                && x <= speedX1(showAdjustButton, showDanmakuToggle) + 6f;
    }

    static boolean onErrorRetry(float x) {
        return !Float.isNaN(x) && x >= ERR_RETRY_X0 - 10f && x <= ERR_RETRY_X1 + 10f;
    }

    static boolean onErrorBack(float x) {
        return !Float.isNaN(x) && x >= ERR_BACK_X0 - 10f && x <= ERR_BACK_X1 + 10f;
    }

    static float trackEnd(boolean showDanmakuToggle) {
        return trackEnd(false, showDanmakuToggle, false);
    }

    static float trackEnd(boolean showAdjustButton, boolean showDanmakuToggle) {
        return trackEnd(showAdjustButton, showDanmakuToggle, false);
    }

    static float trackEnd(boolean showAdjustButton, boolean showDanmakuToggle, boolean showSpeedButton) {
        return trackEnd(showAdjustButton, showDanmakuToggle, showSpeedButton, false);
    }

    static float trackEnd(boolean showAdjustButton, boolean showDanmakuToggle,
                          boolean showSpeedButton, boolean showQualityButton) {
        if (showQualityButton) {
            return qualityX0(showAdjustButton, showDanmakuToggle, showSpeedButton) - TIME_RIGHT_W;
        }
        if (showSpeedButton) {
            return speedX0(showAdjustButton, showDanmakuToggle) - TIME_RIGHT_W;
        }
        if (showDanmakuToggle) {
            return danmakuX0(showAdjustButton) - TIME_RIGHT_W;
        }
        return (showAdjustButton ? ADJUST_X0 : (TEX_W - 24f)) - TIME_RIGHT_W;
    }

    /** 0..1 along the track for texture x, or NaN when it is not on the track. */
    static float trackFraction(float x) {
        return trackFraction(x, false, false, false, false, false);
    }

    /** 0..1 along the track for texture x, accounting for the optional 「弹」 button. */
    static float trackFraction(float x, boolean showDanmakuToggle) {
        return trackFraction(x, false, showDanmakuToggle, false, false, false);
    }

    /** 0..1 along the track for texture x, accounting for optional 「调整」 (hand tracking) & 「弹」. */
    static float trackFraction(float x, boolean showAdjustButton, boolean showDanmakuToggle) {
        return trackFraction(x, showAdjustButton, showDanmakuToggle, false, false, false);
    }

    /** Full layout overload accounting for prev/next episode buttons and the speed pill. */
    static float trackFraction(float x, boolean showAdjustButton, boolean showDanmakuToggle,
                               boolean showEpisodeButtons, boolean showSpeedButton) {
        return trackFraction(x, showAdjustButton, showDanmakuToggle, showEpisodeButtons, showSpeedButton, false);
    }

    /** Full layout overload including the permanent quality/resolution capsule left of speed. */
    static float trackFraction(float x, boolean showAdjustButton, boolean showDanmakuToggle,
                               boolean showEpisodeButtons, boolean showSpeedButton, boolean showQualityButton) {
        float start = trackStart(showEpisodeButtons);
        float end = trackEnd(showAdjustButton, showDanmakuToggle, showSpeedButton, showQualityButton);
        if (Float.isNaN(x) || x < start - 30f || x > end + 30f) {
            return Float.NaN;
        }
        return Math.max(0f, Math.min(1f, (x - start) / (end - start)));
    }

    // ---- drawing ----

    /**
     * Draws the strip and returns the buffer to post. hover is the track
     * fraction under the pointer, or NaN. Labels must be supplied from Android string resources.
     */
    ByteBuffer draw(boolean playing, int posMs, int durMs, float hover, boolean buttonHot,
                    String title, String adjustLabel, String danmakuLabel,
                    boolean showAdjustButton, boolean showDanmakuToggle,
                    boolean danmakuOn, boolean paletteOpen,
                    boolean adjustHot, boolean danmakuHot) {
        return draw(playing, posMs, durMs, hover, buttonHot, title, adjustLabel, danmakuLabel,
                showAdjustButton, showDanmakuToggle, danmakuOn, paletteOpen, adjustHot, danmakuHot,
                false, false, false, false, false,
                false, null, false, false);
    }

    /**
     * Full strip renderer including optional Prev/Next episode icons (when queue has >1 item)
     * and the quick playback speed pill (`1.0x`/`1.25x`/`1.5x`/`2.0x`).
     */
    ByteBuffer draw(boolean playing, int posMs, int durMs, float hover, boolean buttonHot,
                    String title, String adjustLabel, String danmakuLabel,
                    boolean showAdjustButton, boolean showDanmakuToggle,
                    boolean danmakuOn, boolean paletteOpen,
                    boolean adjustHot, boolean danmakuHot,
                    boolean showEpisodeButtons, boolean hasPrevEp, boolean hasNextEp,
                    boolean prevHot, boolean nextHot,
                    boolean showSpeedButton, String speedLabel, boolean speedBoosted,
                    boolean speedHot) {
        return draw(playing, posMs, durMs, hover, buttonHot, title, adjustLabel, danmakuLabel,
                showAdjustButton, showDanmakuToggle, danmakuOn, paletteOpen, adjustHot, danmakuHot,
                showEpisodeButtons, hasPrevEp, hasNextEp, prevHot, nextHot,
                showSpeedButton, speedLabel, speedBoosted, speedHot, false);
    }

    /**
     * Full strip renderer including the permanent left [<] Back/Exit pill, optional
     * Prev/Next episode controls, quick speed pill, optional danmaku toggle, and permanent 「调整」 pill.
     */
    ByteBuffer draw(boolean playing, int posMs, int durMs, float hover, boolean buttonHot,
                    String title, String adjustLabel, String danmakuLabel,
                    boolean showAdjustButton, boolean showDanmakuToggle,
                    boolean danmakuOn, boolean paletteOpen,
                    boolean adjustHot, boolean danmakuHot,
                    boolean showEpisodeButtons, boolean hasPrevEp, boolean hasNextEp,
                    boolean prevHot, boolean nextHot,
                    boolean showSpeedButton, String speedLabel, boolean speedBoosted,
                    boolean speedHot, boolean backHot) {
        return draw(playing, posMs, durMs, hover, buttonHot, title, adjustLabel, danmakuLabel,
                showAdjustButton, showDanmakuToggle, danmakuOn, paletteOpen, adjustHot, danmakuHot,
                showEpisodeButtons, hasPrevEp, hasNextEp, prevHot, nextHot,
                showSpeedButton, speedLabel, speedBoosted, speedHot, backHot,
                false, null, false, false);
    }

    /**
     * Full strip renderer including the permanent left [<] Back/Exit pill, optional
     * Prev/Next episode controls, permanent quality/resolution capsule, quick speed pill,
     * optional danmaku toggle, and permanent 「调整」 pill.
     */
    ByteBuffer draw(boolean playing, int posMs, int durMs, float hover, boolean buttonHot,
                    String title, String adjustLabel, String danmakuLabel,
                    boolean showAdjustButton, boolean showDanmakuToggle,
                    boolean danmakuOn, boolean paletteOpen,
                    boolean adjustHot, boolean danmakuHot,
                    boolean showEpisodeButtons, boolean hasPrevEp, boolean hasNextEp,
                    boolean prevHot, boolean nextHot,
                    boolean showSpeedButton, String speedLabel, boolean speedBoosted,
                    boolean speedHot, boolean backHot,
                    boolean showQualityButton, String qualityLabel, boolean qualityActive,
                    boolean qualityHot) {
        if (bitmap == null || canvas == null || bitmap.isRecycled()) {
            return null;
        }
        canvas.drawColor(0, PorterDuff.Mode.SRC);
        canvas.save();
        // Texture rows run bottom up
        canvas.translate(0f, TEX_H);
        canvas.scale(1f, -1f);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xC0101014);
        canvas.drawRoundRect(new RectF(0, 0, TEX_W, TEX_H), TEX_H / 2f, TEX_H / 2f, paint);

        float cy = TEX_H / 2f;

        // Permanent left [<] Back / Exit pill button (visible in both controller & hand-tracking modes)
        float backCx = (BACK_X0 + BACK_X1) * 0.5f;
        paint.setColor(backHot ? 0xFFF0A957 : 0x22FFFFFF);
        canvas.drawRoundRect(new RectF(BACK_X0, 22f, BACK_X1, TEX_H - 22f), 22f, 22f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(5f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(backHot ? 0xFF0E0F12 : 0xFFECECEE);
        Path backChevron = new Path();
        backChevron.moveTo(backCx + 7f, cy - 14f);
        backChevron.lineTo(backCx - 8f, cy);
        backChevron.lineTo(backCx + 7f, cy + 14f);
        canvas.drawPath(backChevron, paint);
        paint.setStyle(Paint.Style.FILL);

        if (showEpisodeButtons) {
            // Previous episode [|<]
            paint.setColor(!hasPrevEp ? 0x44FFFFFF : (prevHot ? 0xFFF0A957 : Color.WHITE));
            canvas.drawRoundRect(new RectF(104f, 36f, 111f, TEX_H - 36f), 2f, 2f, paint);
            Path prevTri = new Path();
            prevTri.moveTo(138f, 36f);
            prevTri.lineTo(114f, cy);
            prevTri.lineTo(138f, TEX_H - 36f);
            prevTri.close();
            canvas.drawPath(prevTri, paint);

            // Center Play / Pause
            paint.setColor(buttonHot ? 0xFFF0A957 : Color.WHITE);
            if (playing) {
                canvas.drawRoundRect(new RectF(168f, 30f, 180f, TEX_H - 30f), 3f, 3f, paint);
                canvas.drawRoundRect(new RectF(190f, 30f, 202f, TEX_H - 30f), 3f, 3f, paint);
            } else {
                Path tri = new Path();
                tri.moveTo(170f, 28f);
                tri.lineTo(208f, cy);
                tri.lineTo(170f, TEX_H - 28f);
                tri.close();
                canvas.drawPath(tri, paint);
            }

            // Next episode [>|]
            paint.setColor(!hasNextEp ? 0x44FFFFFF : (nextHot ? 0xFFF0A957 : Color.WHITE));
            Path nextTri = new Path();
            nextTri.moveTo(232f, 36f);
            nextTri.lineTo(256f, cy);
            nextTri.lineTo(232f, TEX_H - 36f);
            nextTri.close();
            canvas.drawPath(nextTri, paint);
            canvas.drawRoundRect(new RectF(259f, 36f, 266f, TEX_H - 36f), 2f, 2f, paint);
        } else {
            // Single-item Play or Pause right of [<]
            paint.setColor(buttonHot ? 0xFFF0A957 : Color.WHITE);
            if (playing) {
                canvas.drawRoundRect(new RectF(110f, 30f, 123f, TEX_H - 30f), 3f, 3f, paint);
                canvas.drawRoundRect(new RectF(135f, 30f, 148f, TEX_H - 30f), 3f, 3f, paint);
            } else {
                Path tri = new Path();
                tri.moveTo(112f, 28f);
                tri.lineTo(152f, cy);
                tri.lineTo(112f, TEX_H - 28f);
                tri.close();
                canvas.drawPath(tri, paint);
            }
        }

        float x0 = trackStart(showEpisodeButtons);
        float x1 = trackEnd(showAdjustButton, showDanmakuToggle, showSpeedButton, showQualityButton);
        boolean hasPausedTitle = title != null && !title.isEmpty() && !playing;
        boolean hasHover = !Float.isNaN(hover);
        // Drop track slightly when showing paused title or hover preview bubble so nothing collides
        float trackCy = (hasPausedTitle || hasHover) ? 72f : cy;

        float frac = durMs > 0 ? Math.max(0f, Math.min(1f, posMs / (float) durMs)) : 0f;
        paint.setTextSize(38f);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(clock(posMs), x0 - 24f, cy + 13f, paint);

        // Track
        float h = 10f;
        paint.setColor(0x50FFFFFF);
        canvas.drawRoundRect(new RectF(x0, trackCy - h / 2f, x1, trackCy + h / 2f), h / 2f, h / 2f, paint);
        float xp = x0 + (x1 - x0) * frac;
        paint.setColor(0xFFF0A957);
        canvas.drawRoundRect(new RectF(x0, trackCy - h / 2f, xp, trackCy + h / 2f), h / 2f, h / 2f, paint);
        canvas.drawCircle(xp, trackCy, 14f, paint);

        // Always keep total duration readable on the right; show hover time as floating bubble above bar
        paint.setTextSize(38f);
        paint.setColor(0xCCFFFFFF);
        paint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(clock(durMs), x1 + 24f, cy + 13f, paint);

        if (hasHover) {
            float xh = x0 + (x1 - x0) * hover;
            paint.setColor(Color.WHITE);
            canvas.drawRect(xh - 2f, trackCy - 18f, xh + 2f, trackCy + 18f, paint);

            String hoverText = clock((int) (hover * durMs));
            paint.setTextSize(24f);
            float bubbleW = Math.max(88f, paint.measureText(hoverText) + 24f);
            float halfW = bubbleW * 0.5f;
            float bx = Math.max(x0 + halfW, Math.min(x1 - halfW, xh));
            RectF bubbleRect = new RectF(bx - halfW, 12f, bx + halfW, 44f);
            paint.setColor(0xEE1D202A);
            canvas.drawRoundRect(bubbleRect, 12f, 12f, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setColor(0xCCF0A957);
            canvas.drawRoundRect(bubbleRect, 12f, 12f, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFF0A957);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(hoverText, bx, 36f, paint);
        } else if (hasPausedTitle) {
            paint.setTextSize(24f);
            paint.setColor(0xB8FFFFFF);
            paint.setTextAlign(Paint.Align.CENTER);
            String t = fitEllipsize(title, Math.max(80f, x1 - x0 - 12f));
            canvas.drawText(t, (x0 + x1) * 0.5f, 34f, paint);
        }

        // Permanent quality / resolution capsule pill left of speed
        if (showQualityButton) {
            float qX0 = qualityX0(showAdjustButton, showDanmakuToggle, showSpeedButton);
            float qX1 = qualityX1(showAdjustButton, showDanmakuToggle, showSpeedButton);
            int qBg = qualityActive
                    ? (qualityHot ? 0x55F0A957 : 0x33F0A957)
                    : (qualityHot ? 0x3AFFFFFF : 0x1EFFFFFF);
            paint.setColor(qBg);
            canvas.drawRoundRect(new RectF(qX0, 18f, qX1, TEX_H - 18f), 20f, 20f, paint);
            String qText = compactQualityLabel(qualityLabel);
            paint.setTextSize(fitTextSize(qText, 28f, 20f, QUALITY_W - 14f));
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(qualityActive ? 0xFFF0A957 : 0xFFECECEE);
            canvas.drawText(qText, (qX0 + qX1) / 2f, cy + 10f, paint);
        }

        // Quick playback speed cycle pill (1.0x / 1.25x / 1.5x / 2.0x)
        if (showSpeedButton) {
            float spX0 = speedX0(showAdjustButton, showDanmakuToggle);
            float spX1 = speedX1(showAdjustButton, showDanmakuToggle);
            int spBg = speedBoosted
                    ? (speedHot ? 0x55F0A957 : 0x33F0A957)
                    : (speedHot ? 0x3AFFFFFF : 0x1EFFFFFF);
            paint.setColor(spBg);
            canvas.drawRoundRect(new RectF(spX0, 18f, spX1, TEX_H - 18f), 20f, 20f, paint);
            paint.setTextSize(30f);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(speedBoosted ? 0xFFF0A957 : 0xFFECECEE);
            canvas.drawText(speedLabel != null ? speedLabel : "1.0x",
                    (spX0 + spX1) / 2f, cy + 10f, paint);
        }

        // Optional 「弹」 quick toggle pill (hidden when source has no danmaku capability)
        if (showDanmakuToggle) {
            float dmX0 = danmakuX0(showAdjustButton);
            float dmX1 = danmakuX1(showAdjustButton);
            int dmBg = danmakuOn
                    ? (danmakuHot ? 0x55F0A957 : 0x33F0A957)
                    : (danmakuHot ? 0x36FFFFFF : 0x1AFFFFFF);
            paint.setColor(dmBg);
            canvas.drawRoundRect(new RectF(dmX0, 18f, dmX1, TEX_H - 18f), 20f, 20f, paint);
            paint.setTextSize(32f);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(danmakuOn ? 0xFFF0A957 : 0x88ECECEE);
            paint.setStrikeThruText(!danmakuOn);
            canvas.drawText(danmakuLabel != null ? danmakuLabel : "",
                    (dmX0 + dmX1) / 2f, cy + 11f, paint);
            paint.setStrikeThruText(false);
        }

        // Permanent 「调整」 pill button (visible in both controller & hand-tracking modes)
        if (showAdjustButton) {
            int adjBg = paletteOpen
                    ? 0xFFF0A957
                    : (adjustHot ? 0x3AFFFFFF : 0x22FFFFFF);
            paint.setColor(adjBg);
            canvas.drawRoundRect(new RectF(ADJUST_X0, 18f, ADJUST_X1, TEX_H - 18f), 20f, 20f, paint);
            paint.setTextSize(32f);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(paletteOpen ? 0xFF0E0F12 : 0xFFECECEE);
            canvas.drawText(adjustLabel != null ? adjustLabel : "",
                    (ADJUST_X0 + ADJUST_X1) / 2f, cy + 11f, paint);
        }

        canvas.restore();

        ByteBuffer buf = buffers[next];
        next = (next + 1) % buffers.length;
        buf.rewind();
        bitmap.copyPixelsToBuffer(buf);
        buf.rewind();
        return buf;
    }

    private String fitEllipsize(String text, float maxWidth) {
        if (text == null || text.isEmpty() || paint.measureText(text) <= maxWidth) {
            return text != null ? text : "";
        }
        int cut = Math.max(1, paint.breakText(text, true, Math.max(16f, maxWidth - 26f), null));
        if (cut < text.length() && Character.isLowSurrogate(text.charAt(cut)) && cut > 1) {
            cut--;
        }
        return text.substring(0, cut) + "…";
    }

    /**
     * Draws an error state strip with the localized reason plus clickable Retry and Back pills so
     * a failed plugin or network stream never leaves the user on a silent black screen.
     */
    ByteBuffer drawError(String reason, String retryLabel, String backLabel,
                         boolean showRetry, boolean retryHot, boolean backHot) {
        if (bitmap == null || canvas == null || bitmap.isRecycled()) {
            return null;
        }
        canvas.drawColor(0, PorterDuff.Mode.SRC);
        canvas.save();
        canvas.translate(0f, TEX_H);
        canvas.scale(1f, -1f);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xE014151A);
        canvas.drawRoundRect(new RectF(0, 0, TEX_W, TEX_H), TEX_H / 2f, TEX_H / 2f, paint);

        float cy = TEX_H / 2f;
        // Alert icon circle
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(4.5f);
        paint.setColor(0xFFEE8577);
        canvas.drawCircle(64f, cy, 22f, paint);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawRoundRect(new RectF(61.5f, cy - 12f, 66.5f, cy + 3f), 2f, 2f, paint);
        canvas.drawCircle(64f, cy + 11f, 3f, paint);

        // Reason text
        paint.setTextSize(34f);
        paint.setColor(0xFFECECEE);
        paint.setTextAlign(Paint.Align.LEFT);
        String text = reason != null ? reason : "";
        float maxTextW = (showRetry ? ERR_RETRY_X0 : ERR_BACK_X0) - 128f;
        if (paint.measureText(text) > maxTextW && text.length() > 8) {
            int cut = Math.max(1, paint.breakText(text, true, maxTextW - 36f, null));
            if (cut < text.length() && Character.isLowSurrogate(text.charAt(cut)) && cut > 1) {
                cut--; // never split a surrogate pair (emoji, rare CJK) from a plugin's text
            }
            text = text.substring(0, cut) + "…";
        }
        canvas.drawText(text, 108f, cy + 12f, paint);

        // Retry pill (white primary)
        if (showRetry) {
            paint.setColor(retryHot ? Color.WHITE : 0xFFECECEE);
            canvas.drawRoundRect(new RectF(ERR_RETRY_X0, 18f, ERR_RETRY_X1, TEX_H - 18f), 20f, 20f, paint);
            paint.setColor(0xFF0E0F12);
            String label = retryLabel != null ? retryLabel : "";
            paint.setTextSize(retryLabelSize(label));
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(label, (ERR_RETRY_X0 + ERR_RETRY_X1) / 2f, cy + 11f, paint);
        }

        // Back pill (translucent plain)
        paint.setColor(backHot ? 0x47FFFFFF : 0x26FFFFFF);
        canvas.drawRoundRect(new RectF(ERR_BACK_X0, 18f, ERR_BACK_X1, TEX_H - 18f), 20f, 20f, paint);
        paint.setColor(0xFFECECEE);
        paint.setTextSize(32f);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(backLabel != null ? backLabel : "", (ERR_BACK_X0 + ERR_BACK_X1) / 2f, cy + 11f, paint);

        canvas.restore();

        ByteBuffer buf = buffers[next];
        next = (next + 1) % buffers.length;
        buf.rewind();
        bitmap.copyPixelsToBuffer(buf);
        buf.rewind();
        return buf;
    }

    void release() {
        Bitmap b = bitmap;
        bitmap = null;
        canvas = null;
        for (int i = 0; i < buffers.length; i++) {
            buffers[i] = null;
        }
        if (b != null && !b.isRecycled()) {
            b.recycle();
        }
    }

    static String clock(int ms) {
        int s = Math.max(0, ms) / 1000;
        int h = s / 3600;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, (s / 60) % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** Text size of the retry pill's label, measured once per label (the strip redraws every tick). */
    private float retryLabelSize(String label) {
        if (!label.equals(fitLabel)) {
            fitLabelSize = fitTextSize(label, 32f, 22f, ERR_RETRY_X1 - ERR_RETRY_X0 - 24f);
            fitLabel = label;
        }
        return fitLabelSize;
    }

    /** Largest text size from max down to min at which the label fits (a longer one such as 切换其他清晰度). */
    private float fitTextSize(String text, float max, float min, float width) {
        float size = max;
        paint.setTextSize(size);
        while (size > min && paint.measureText(text) > width) {
            size -= 1f;
            paint.setTextSize(size);
        }
        return size;
    }
}
