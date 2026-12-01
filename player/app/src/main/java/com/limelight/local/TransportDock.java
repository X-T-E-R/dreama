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

/**
 * The transport dock strip rendered directly over the palette's top edge in local playback (both
 * flat and 180° / 360° immersive; shown with the palette by {@code addDockLayer} in
 * {@code xr_layers.c}): play or pause, back and forward 10 s, the title, the time, and the
 * seekable progress bar; or, after an error, its reason with 重试 and 返回. In flat playback it
 * stays in sync with the screen-attached {@link TransportBar}; in immersive playback it replaces
 * the screen-attached bar. The texture is DOCK_TEX_W x DOCK_TEX_H, rows top down like the
 * palette's, the bottom DOCK_GAP_H of them clear so the two read as one panel with a seam.
 *
 * <p>Points on it are the palette's own with py from -DOCK_TEX_H up to 0 (see
 * {@link #isPalettePoint}); {@link #dockY} turns one into the dock's y, and the hit tests below
 * take that. The geometry is xr_shared.h's DOCK_*, which native uses to know the track's press
 * (a drag) from a button's (a click on release), so the two agree.
 */
final class TransportDock {
    static final int TEX_W = XrShared.DOCK_TEX_W;
    static final int TEX_H = XrShared.DOCK_TEX_H;
    /** The card's height: the texture less the clear seam under it */
    static final int CARD_H = XrShared.DOCK_TEX_H - XrShared.DOCK_GAP_H;

    // What a point is over, for the highlight and the press
    static final int HOT_NONE = 0;
    static final int HOT_PLAY = 1;
    static final int HOT_BACK = 2;
    static final int HOT_FWD = 3;
    static final int HOT_TRACK = 4;
    static final int HOT_RETRY = 5;
    static final int HOT_ERR_BACK = 6;
    static final int HOT_EXIT = 7;

    private static final float BTN_PAD = 8f;
    // Native's own slack round the track (paletteDockTrackPressAt)
    private static final float TRACK_PAD_X = 24f;
    private static final float ERR_PAD = 8f;

    private static final float TRACK_X0 = XrShared.DOCK_TRACK_X0;
    private static final float TRACK_X1 = XrShared.DOCK_TRACK_X1;
    private static final float TRACK_Y = XrShared.DOCK_TRACK_Y;
    /** Where the title and the time sit: between skip buttons and the top-right exit button */
    private static final float INFO_X0 = XrShared.DOCK_FWD_X + XrShared.DOCK_BTN_W + 32f;
    private static final float INFO_X1 = XrShared.DOCK_EXIT_X - 24f;
    private static final float ERR_TEXT_X1 = TEX_W - 24f;

    // The palette's tokens (PaletteRenderer), so the dock reads as part of it
    private static final int COLOR_BG = 0xF0121317;
    private static final int COLOR_BORDER = 0x1AFFFFFF;
    private static final int COLOR_CHIP_BG = 0x10FFFFFF;
    private static final int COLOR_CHIP_HOVER_BG = 0x22FFFFFF;
    private static final int COLOR_TRACK_BG = 0x3DFFFFFF;
    private static final int COLOR_TEXT = 0xFFECECEE;
    private static final int COLOR_TEXT2 = 0xFFA6A9B0;
    private static final int COLOR_DISABLED = 0xFF50535A;
    private static final int COLOR_AMBER = 0xFFF0A957;
    private static final int COLOR_ON_AMBER = 0xFF0E0F12;
    private static final int COLOR_DANGER = 0xFFEE8577;
    private static final float CARD_RADIUS = 48f;
    private static final float CHIP_RADIUS = 24f;

    private Bitmap bitmap = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888);
    private Canvas canvas = new Canvas(bitmap);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final Typeface regular = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL);
    private final Typeface bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD);
    private final ByteBuffer[] buffers = new ByteBuffer[2];
    private int next;
    // The last text fitted to a width, so a redraw a frame does not measure it again
    private String fitSource;
    private float fitWidth = -1f;
    private float fitSize;
    private String fitResult;

    TransportDock() {
        for (int i = 0; i < buffers.length; i++) {
            buffers[i] = ByteBuffer.allocateDirect(TEX_W * TEX_H * 4).order(ByteOrder.nativeOrder());
        }
        stroke.setStyle(Paint.Style.STROKE);
    }

    // ---- where a point is ----

    /** Whether a palette point (px, py) is on the dock: above the palette's top edge. */
    static boolean isPalettePoint(float px, float py) {
        return px >= 0f && px <= TEX_W && py < 0f && py >= -TEX_H;
    }

    /** The dock's y of a palette point's py (top down, 0 at the dock's top). */
    static float dockY(float py) {
        return py + TEX_H;
    }

    /** No point on the dock: both of {@link #packPoint}'s halves NaN. */
    static final long NO_POINT = packPoint(Float.NaN, Float.NaN);

    /**
     * A dock point (x, y) as one word, so one thread can hand it to another in a single write
     * and the reader never takes the x of one point with the y of the next. NaN goes through.
     */
    static long packPoint(float x, float y) {
        return ((long) Float.floatToRawIntBits(x) << 32) | (Float.floatToRawIntBits(y) & 0xffffffffL);
    }

    /** The x of a point {@link #packPoint} packed. */
    static float pointX(long point) {
        return Float.intBitsToFloat((int) (point >>> 32));
    }

    /** The y of a point {@link #packPoint} packed. */
    static float pointY(long point) {
        return Float.intBitsToFloat((int) point);
    }

    private static boolean inButton(float x, float y, float bx, float bw) {
        return y >= XrShared.DOCK_BTN_Y0 - BTN_PAD && y <= XrShared.DOCK_BTN_Y1 + BTN_PAD
                && x >= bx - BTN_PAD && x <= bx + bw + BTN_PAD;
    }

    /** The button under a dock point: HOT_PLAY, HOT_BACK, HOT_FWD or HOT_EXIT, else HOT_NONE. */
    static int buttonAt(float x, float y) {
        if (Float.isNaN(x) || Float.isNaN(y)) {
            return HOT_NONE;
        }
        if (inButton(x, y, XrShared.DOCK_PLAY_X, XrShared.DOCK_BTN_W)) {
            return HOT_PLAY;
        }
        if (inButton(x, y, XrShared.DOCK_BACK_X, XrShared.DOCK_BTN_W)) {
            return HOT_BACK;
        }
        if (inButton(x, y, XrShared.DOCK_FWD_X, XrShared.DOCK_BTN_W)) {
            return HOT_FWD;
        }
        if (inButton(x, y, XrShared.DOCK_EXIT_X, XrShared.DOCK_EXIT_W)) {
            return HOT_EXIT;
        }
        return HOT_NONE;
    }

    /** Whether a dock point is on the seek track's band, as native reads a press there. */
    static boolean onTrackBand(float x, float y) {
        return !Float.isNaN(x) && !Float.isNaN(y)
                && x >= TRACK_X0 - TRACK_PAD_X && x <= TRACK_X1 + TRACK_PAD_X
                && y >= XrShared.DOCK_TRACK_BAND_Y0 && y <= XrShared.DOCK_TRACK_BAND_Y1;
    }

    /** 0..1 along the track for a dock x, held to its ends (a drag goes on past them). */
    static float scrubFraction(float x) {
        if (Float.isNaN(x)) {
            return Float.NaN;
        }
        return Math.max(0f, Math.min(1f, (x - TRACK_X0) / (TRACK_X1 - TRACK_X0)));
    }

    /**
     * Effective scrub fraction to display on the dock while either the palette dock or the
     * screen-attached flat bar is being scrubbed (NaN when neither is actively scrubbing).
     */
    static float effectiveScrubFraction(boolean dockScrubbing, float dockFraction,
                                        boolean barScrubbing, float barFraction) {
        if (dockScrubbing && !Float.isNaN(dockFraction)) {
            return Math.max(0f, Math.min(1f, dockFraction));
        }
        if (barScrubbing && !Float.isNaN(barFraction)) {
            return Math.max(0f, Math.min(1f, barFraction));
        }
        return Float.NaN;
    }

    /**
     * Effective playback position in ms for the screen-attached flat bar so scrubbing either
     * the bar or the palette dock keeps both progress indicators visually in sync.
     */
    static long effectivePositionMs(long playerPosMs, long durationMs,
                                    boolean dockScrubbing, float dockFraction,
                                    boolean barScrubbing, float barFraction) {
        float f = effectiveScrubFraction(dockScrubbing, dockFraction, barScrubbing, barFraction);
        if (!Float.isNaN(f) && durationMs > 0) {
            return Math.round(f * durationMs);
        }
        return playerPosMs;
    }

    private static boolean inErrorRow(float y) {
        return y >= XrShared.DOCK_ERR_Y0 - ERR_PAD && y <= XrShared.DOCK_ERR_Y1 + ERR_PAD;
    }

    /** Whether a dock point is on the error card's 重试 (or 切换清晰度) pill. */
    static boolean onErrorRetry(float x, float y) {
        return !Float.isNaN(x) && !Float.isNaN(y) && inErrorRow(y)
                && x >= XrShared.DOCK_ERR_RETRY_X0 - ERR_PAD
                && x < (XrShared.DOCK_ERR_RETRY_X1 + XrShared.DOCK_ERR_BACK_X0) * 0.5f;
    }

    /**
     * Whether a dock point is on the error card's 返回 pill, the whole row's width when there
     * is no retry beside it.
     */
    static boolean onErrorBack(float x, float y, boolean showRetry) {
        if (Float.isNaN(x) || Float.isNaN(y) || !inErrorRow(y)) {
            return false;
        }
        float x0 = showRetry
                ? (XrShared.DOCK_ERR_RETRY_X1 + XrShared.DOCK_ERR_BACK_X0) * 0.5f
                : XrShared.DOCK_ERR_RETRY_X0 - ERR_PAD;
        return x >= x0 && x <= XrShared.DOCK_ERR_BACK_X1 + ERR_PAD;
    }

    /** What a dock point is over, for the highlight (NaN for no point). */
    static int hotAt(float x, float y, boolean errored, boolean showRetry) {
        if (Float.isNaN(x) || Float.isNaN(y)) {
            return HOT_NONE;
        }
        if (errored) {
            if (showRetry && onErrorRetry(x, y)) {
                return HOT_RETRY;
            }
            return onErrorBack(x, y, showRetry) ? HOT_ERR_BACK : HOT_NONE;
        }
        int b = buttonAt(x, y);
        if (b != HOT_NONE) {
            return b;
        }
        return onTrackBand(x, y) ? HOT_TRACK : HOT_NONE;
    }

    // ---- drawing ----

    /**
     * Draws the controls and returns the buffer to post. {@code hoverFrac} is the track
     * fraction under the pointer and {@code scrubFrac} the one a drag is at, each NaN when
     * there is none; a scrub shows where it would land in amber.
     */
    ByteBuffer draw(boolean playing, long posMs, long durMs, boolean seekable, int hot,
                    float hoverFrac, float scrubFrac, String title) {
        if (!begin()) {
            return null;
        }
        float by0 = XrShared.DOCK_BTN_Y0;
        float by1 = XrShared.DOCK_BTN_Y1;
        float bcy = (by0 + by1) * 0.5f;

        // Play or pause
        drawChip(XrShared.DOCK_PLAY_X, XrShared.DOCK_BTN_W, hot == HOT_PLAY, false);
        float pcx = XrShared.DOCK_PLAY_X + XrShared.DOCK_BTN_W * 0.5f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(hot == HOT_PLAY ? COLOR_AMBER : COLOR_TEXT);
        if (playing) {
            rect.set(pcx - 17f, bcy - 22f, pcx - 5f, bcy + 22f);
            canvas.drawRoundRect(rect, 3f, 3f, paint);
            rect.set(pcx + 5f, bcy - 22f, pcx + 17f, bcy + 22f);
            canvas.drawRoundRect(rect, 3f, 3f, paint);
        } else {
            path.reset();
            path.moveTo(pcx - 14f, bcy - 24f);
            path.lineTo(pcx + 22f, bcy);
            path.lineTo(pcx - 14f, bcy + 24f);
            path.close();
            canvas.drawPath(path, paint);
        }

        // Back and forward 10 s
        drawChip(XrShared.DOCK_BACK_X, XrShared.DOCK_BTN_W, hot == HOT_BACK, !seekable);
        drawSkipIcon(XrShared.DOCK_BACK_X + XrShared.DOCK_BTN_W * 0.5f, bcy, false,
                !seekable ? COLOR_DISABLED : hot == HOT_BACK ? COLOR_AMBER : COLOR_TEXT);
        drawChip(XrShared.DOCK_FWD_X, XrShared.DOCK_BTN_W, hot == HOT_FWD, !seekable);
        drawSkipIcon(XrShared.DOCK_FWD_X + XrShared.DOCK_BTN_W * 0.5f, bcy, true,
                !seekable ? COLOR_DISABLED : hot == HOT_FWD ? COLOR_AMBER : COLOR_TEXT);

        // Top-right exit / back capsule button ([<]) so immersive playback keeps one-tap exit
        drawChip(XrShared.DOCK_EXIT_X, XrShared.DOCK_EXIT_W, hot == HOT_EXIT, false);
        drawExitIcon(XrShared.DOCK_EXIT_X + XrShared.DOCK_EXIT_W * 0.5f, bcy,
                hot == HOT_EXIT ? COLOR_AMBER : COLOR_TEXT);

        // The time, right, the amber one where a drag or the pointer would land
        boolean scrubbing = !Float.isNaN(scrubFrac);
        float marker = scrubbing ? scrubFrac : (seekable && hot == HOT_TRACK ? hoverFrac : Float.NaN);
        String total = durMs > 0 ? TransportBar.clock((int) Math.min(Integer.MAX_VALUE, durMs)) : null;
        String now = !Float.isNaN(marker) && durMs > 0
                ? TransportBar.clock((int) (marker * durMs))
                : TransportBar.clock((int) Math.min(Integer.MAX_VALUE, Math.max(0L, posMs)));
        paint.setTypeface(bold);
        paint.setTextSize(34f);
        paint.setTextAlign(Paint.Align.RIGHT);
        float baseline = bcy + 12f;
        float timeLeft = INFO_X1;
        if (total != null) {
            String tail = " / " + total;
            paint.setColor(COLOR_TEXT2);
            canvas.drawText(tail, timeLeft, baseline, paint);
            timeLeft -= paint.measureText(tail);
        }
        paint.setColor(!Float.isNaN(marker) ? COLOR_AMBER : COLOR_TEXT);
        canvas.drawText(now, timeLeft, baseline, paint);
        timeLeft -= paint.measureText(now);

        // The title, left, in what room the time leaves
        if (title != null && !title.isEmpty()) {
            paint.setTypeface(regular);
            paint.setTextAlign(Paint.Align.LEFT);
            paint.setColor(COLOR_TEXT2);
            float room = timeLeft - 28f - INFO_X0;
            if (room > 60f) {
                paint.setTextSize(28f);
                canvas.drawText(fit(title, room), INFO_X0, baseline - 1f, paint);
            }
        }

        // The track
        float frac = durMs > 0 ? Math.max(0f, Math.min(1f, posMs / (float) durMs)) : 0f;
        if (scrubbing) {
            frac = Math.max(0f, Math.min(1f, scrubFrac));
        }
        float h = hot == HOT_TRACK || scrubbing ? 12f : 10f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(COLOR_TRACK_BG);
        rect.set(TRACK_X0, TRACK_Y - h / 2f, TRACK_X1, TRACK_Y + h / 2f);
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint);
        float xp = TRACK_X0 + (TRACK_X1 - TRACK_X0) * frac;
        paint.setColor(seekable ? COLOR_AMBER : COLOR_DISABLED);
        rect.set(TRACK_X0, TRACK_Y - h / 2f, xp, TRACK_Y + h / 2f);
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint);
        if (seekable) {
            canvas.drawCircle(xp, TRACK_Y, scrubbing || hot == HOT_TRACK ? 18f : 14f, paint);
        }
        if (!scrubbing && !Float.isNaN(marker)) {
            float xh = TRACK_X0 + (TRACK_X1 - TRACK_X0) * marker;
            paint.setColor(Color.WHITE);
            canvas.drawRect(xh - 2f, TRACK_Y - 22f, xh + 2f, TRACK_Y + 22f, paint);
        }
        return finish();
    }

    /**
     * Draws the error card: its reason over 重试 (or 切换清晰度) and 返回, at the geometry
     * {@link #onErrorRetry} / {@link #onErrorBack} test, 返回 the row's width with no retry.
     */
    ByteBuffer drawError(String reason, String retryLabel, String backLabel, boolean showRetry,
                         int hot) {
        if (!begin()) {
            return null;
        }
        float cy = (XrShared.DOCK_BTN_Y0 + XrShared.DOCK_BTN_Y1) * 0.5f;
        // Alert icon
        stroke.setStrokeWidth(4.5f);
        stroke.setColor(COLOR_DANGER);
        canvas.drawCircle(64f, cy, 22f, stroke);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(COLOR_DANGER);
        rect.set(61.5f, cy - 12f, 66.5f, cy + 3f);
        canvas.drawRoundRect(rect, 2f, 2f, paint);
        canvas.drawCircle(64f, cy + 11f, 3f, paint);

        paint.setTypeface(regular);
        paint.setTextSize(32f);
        paint.setTextAlign(Paint.Align.LEFT);
        paint.setColor(COLOR_TEXT);
        canvas.drawText(fit(reason != null ? reason : "", ERR_TEXT_X1 - 108f), 108f, cy + 11f, paint);

        float py0 = XrShared.DOCK_ERR_Y0;
        float py1 = XrShared.DOCK_ERR_Y1;
        float pcy = (py0 + py1) * 0.5f;
        float backX0 = showRetry ? XrShared.DOCK_ERR_BACK_X0 : XrShared.DOCK_ERR_RETRY_X0;
        if (showRetry) {
            paint.setColor(hot == HOT_RETRY ? Color.WHITE : COLOR_TEXT);
            rect.set(XrShared.DOCK_ERR_RETRY_X0, py0, XrShared.DOCK_ERR_RETRY_X1, py1);
            canvas.drawRoundRect(rect, CHIP_RADIUS, CHIP_RADIUS, paint);
            paint.setColor(COLOR_ON_AMBER);
            paint.setTypeface(bold);
            paint.setTextSize(32f);
            paint.setTextAlign(Paint.Align.CENTER);
            canvas.drawText(retryLabel != null ? retryLabel : "",
                    (XrShared.DOCK_ERR_RETRY_X0 + XrShared.DOCK_ERR_RETRY_X1) * 0.5f, pcy + 11f, paint);
        }
        paint.setColor(hot == HOT_ERR_BACK ? 0x47FFFFFF : 0x26FFFFFF);
        rect.set(backX0, py0, XrShared.DOCK_ERR_BACK_X1, py1);
        canvas.drawRoundRect(rect, CHIP_RADIUS, CHIP_RADIUS, paint);
        paint.setColor(COLOR_TEXT);
        paint.setTypeface(regular);
        paint.setTextSize(32f);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText(backLabel != null ? backLabel : "",
                (backX0 + XrShared.DOCK_ERR_BACK_X1) * 0.5f, pcy + 11f, paint);
        return finish();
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

    // The card, clear first, the seam under it left clear
    private boolean begin() {
        if (bitmap == null || canvas == null || bitmap.isRecycled()) {
            return false;
        }
        canvas.drawColor(0, PorterDuff.Mode.SRC);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(COLOR_BG);
        rect.set(1f, 1f, TEX_W - 1f, CARD_H - 1f);
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, paint);
        stroke.setStrokeWidth(2f);
        stroke.setColor(COLOR_BORDER);
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, stroke);
        return true;
    }

    private ByteBuffer finish() {
        ByteBuffer buf = buffers[next];
        if (buf == null) {
            return null;
        }
        next = (next + 1) % buffers.length;
        buf.rewind();
        bitmap.copyPixelsToBuffer(buf);
        buf.rewind();
        return buf;
    }

    private void drawChip(float x, float width, boolean hot, boolean disabled) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(disabled ? 0x08FFFFFF : hot ? COLOR_CHIP_HOVER_BG : COLOR_CHIP_BG);
        rect.set(x, XrShared.DOCK_BTN_Y0, x + width, XrShared.DOCK_BTN_Y1);
        canvas.drawRoundRect(rect, CHIP_RADIUS, CHIP_RADIUS, paint);
    }

    private void drawExitIcon(float cx, float cy, int color) {
        stroke.setStrokeWidth(6f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(color);
        path.reset();
        path.moveTo(cx + 8f, cy - 18f);
        path.lineTo(cx - 10f, cy);
        path.lineTo(cx + 8f, cy + 18f);
        canvas.drawPath(path, stroke);
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setStrokeJoin(Paint.Join.MITER);
    }

    // A ring open at the top, turning clockwise (forward) or back, its arrow head at the end of
    // the stroke pointing across the gap the way it turns, with 10 inside
    private void drawSkipIcon(float cx, float cy, boolean forward, int color) {
        float r = 26f;
        stroke.setStrokeWidth(5f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(color);
        rect.set(cx - r, cy - r, cx + r, cy + r);
        if (forward) {
            // From the top right round by the bottom to the top left
            canvas.drawArc(rect, -60f, 300f, false, stroke);
        } else {
            canvas.drawArc(rect, -120f, -300f, false, stroke);
        }
        stroke.setStrokeCap(Paint.Cap.BUTT);
        float endX = forward ? cx - r * 0.5f : cx + r * 0.5f;
        float endY = cy - r * 0.866f;
        float dir = forward ? 1f : -1f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        path.reset();
        path.moveTo(endX + dir * 13f, endY);
        path.lineTo(endX - dir * 4f, endY - 11f);
        path.lineTo(endX - dir * 4f, endY + 11f);
        path.close();
        canvas.drawPath(path, paint);
        paint.setTypeface(bold);
        paint.setTextSize(22f);
        paint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("10", cx, cy + 8f, paint);
    }

    // The text cut to a width with an ellipsis, at the paint's size; the last one kept
    private String fit(String text, float width) {
        float size = paint.getTextSize();
        if (text.equals(fitSource) && width == fitWidth && size == fitSize) {
            return fitResult;
        }
        String out = text;
        if (paint.measureText(text) > width) {
            int cut = Math.max(1, paint.breakText(text, true, Math.max(1f, width - 36f), null));
            if (cut < text.length() && cut > 1 && Character.isLowSurrogate(text.charAt(cut))) {
                cut--; // never split a surrogate pair (emoji, rare CJK) from a plugin's text
            }
            out = text.substring(0, Math.min(cut, text.length())) + "…";
        }
        fitSource = text;
        fitWidth = width;
        fitSize = size;
        fitResult = out;
        return out;
    }
}
