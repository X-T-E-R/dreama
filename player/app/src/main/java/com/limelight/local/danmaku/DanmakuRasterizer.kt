package com.limelight.local.danmaku

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Worker-thread-only premultiplied `GL_RGBA8` glyph + emoji + outline + soft-shadow rasterizer
 * for danmaku items (ux-spec.md §6.10, §7).
 *
 * - Runs strictly on the dedicated `depth3d-danmaku` worker thread — NEVER on the XR render thread.
 * - Uses a single premultiplied RGBA8 Canvas pass so colored text, full-color Android NotoColorEmoji,
 *   `0.08 em` `#0E0F12` stroke, and `1 px` soft drop shadow render together cleanly (zero monochrome
 *   emoji silhouettes, zero dual-bitmap overhead).
 * - Explicitly resolves CJK Bold 700 (`noto-sans-cjk-sc` / `sans-serif` weight 700) rather than
 *   relying on `Typeface.DEFAULT_BOLD`.
 * - Reuses a single scratch [Bitmap], [Canvas], [IntArray], and direct [ByteBuffer] (zero steady-state
 *   heap allocations).
 */
class DanmakuRasterizer : DanmakuTextMeasurer {
    private val maxPatchW = 1280
    private val maxPatchH = 108

    private var bitmap: Bitmap? = Bitmap.createBitmap(maxPatchW, maxPatchH, Bitmap.Config.ARGB_8888)
    private var canvas: Canvas? = bitmap?.let { Canvas(it) }
    private var pixels: IntArray? = IntArray(maxPatchW * maxPatchH)
    private var rgbaBuffer: ByteBuffer? = ByteBuffer
        .allocateDirect(maxPatchW * maxPatchH * 4)
        .order(ByteOrder.nativeOrder())

    private val cjkBoldTypeface: Typeface = resolveCjkBoldTypeface()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = cjkBoldTypeface
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = cjkBoldTypeface
        color = STROKE_COLOR_ARGB
        // SRC_IN tint ensures color-bitmap glyphs (NotoColorEmoji) draw a dark outline
        // silhouette rather than an unfiltered colored duplicate underneath.
        colorFilter = PorterDuffColorFilter(STROKE_COLOR_ARGB, PorterDuff.Mode.SRC_IN)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = cjkBoldTypeface
        // Keep paint color opaque so SRC_IN applies SHADOW_COLOR_ARGB alpha once (not squared)
        // for both standard text glyphs and full-color bitmap emoji.
        color = STROKE_COLOR_ARGB
        colorFilter = PorterDuffColorFilter(SHADOW_COLOR_ARGB, PorterDuff.Mode.SRC_IN)
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
    }

    private var currentFovDeg: Float = 50.0f
    private var texelsPerDeg: Float = 40.0f

    fun setScreenFovDeg(fovDeg: Float) {
        currentFovDeg = fovDeg.coerceIn(30.0f, 90.0f)
    }

    /** Sets dynamic zone texel density (`drawnTexW / zoneWidthDeg`, max 40 texel/deg per §6.13). */
    fun setTexelsPerDeg(density: Float) {
        texelsPerDeg = density.coerceIn(20.0f, 40.0f)
    }

    override fun measureWidthDeg(text: String, fontDeg: Float): Float {
        val pxPerDeg = texelsPerDeg
        val textPx = (fontDeg * pxPerDeg).coerceIn(26f, 76f)
        fillPaint.textSize = textPx
        val rawW = fillPaint.measureText(text)
        val padPx = textPx * 0.24f + 10f
        return (rawW + padPx) / pxPerDeg
    }

    /**
     * Rasterizes [text] with [colorRgb] into the reusable direct [ByteBuffer] sized
     * `[slot.width x slot.height]` in premultiplied `GL_RGBA8` format (top-down row order).
     * Clears the entire `[0..w, 0..h)` patch to transparent zero before drawing so reused
     * atlas regions carry zero stale pixels.
     */
    fun rasterizeToRgbaBuffer(text: String, colorRgb: Int, slot: DanmakuAtlasSlot): ByteBuffer {
        val bmp = bitmap
        val c = canvas
        val px = pixels
        val out = rgbaBuffer
        if (bmp == null || c == null || px == null || out == null || bmp.isRecycled) {
            return ByteBuffer.allocate(0)
        }
        val w = slot.width.coerceIn(1, maxPatchW)
        val h = slot.height.coerceIn(1, maxPatchH)

        val textPx = (h * 0.71f).coerceIn(26f, 76f)
        val strokePx = (textPx * 0.16f).coerceIn(3.0f, 11.0f) // 0.08 em radius

        fillPaint.textSize = textPx
        fillPaint.color = (colorRgb and 0xFFFFFF) or 0xFF000000.toInt()
        strokePaint.textSize = textPx
        strokePaint.strokeWidth = strokePx
        shadowPaint.textSize = textPx
        shadowPaint.strokeWidth = strokePx * 0.85f

        val availW = (w - strokePx - 8f).coerceAtLeast(16f)
        val measured = fillPaint.measureText(text)
        if (measured > availW && measured > 1f) {
            val scale = availW / measured
            fillPaint.textSize = textPx * scale
            strokePaint.textSize = textPx * scale
            strokePaint.strokeWidth = strokePx * scale
            shadowPaint.textSize = textPx * scale
            shadowPaint.strokeWidth = strokePx * 0.85f * scale
        }

        val fm = fillPaint.fontMetrics
        val baselineY = (h - (fm.descent - fm.ascent)) * 0.5f - fm.ascent
        val drawX = (strokePaint.strokeWidth * 0.5f) + 3.0f

        c.save()
        c.clipRect(0, 0, w, h)
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        // 1. Soft 1-px offset drop shadow
        c.drawText(text, drawX + 1.0f, baselineY + 1.5f, shadowPaint)
        // 2. Crisp 0.08 em dark outline (#0E0F12)
        c.drawText(text, drawX, baselineY, strokePaint)
        // 3. Colored text fill (Android NotoColorEmoji automatically draws in full color!)
        c.drawText(text, drawX, baselineY, fillPaint)
        c.restore()

        bmp.getPixels(px, 0, w, 0, 0, w, h)

        out.clear()
        val total = w * h
        for (i in 0 until total) {
            val argb = px[i]
            val a = (argb ushr 24) and 0xFF
            if (a == 0) {
                out.put(0)
                out.put(0)
                out.put(0)
                out.put(0)
            } else if (a == 255) {
                out.put(((argb ushr 16) and 0xFF).toByte())
                out.put(((argb ushr 8) and 0xFF).toByte())
                out.put((argb and 0xFF).toByte())
                out.put(0xFF.toByte())
            } else {
                // Premultiply RGB by alpha to match glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
                val r = (((argb ushr 16) and 0xFF) * a + 127) / 255
                val g = (((argb ushr 8) and 0xFF) * a + 127) / 255
                val b = ((argb and 0xFF) * a + 127) / 255
                out.put(r.toByte())
                out.put(g.toByte())
                out.put(b.toByte())
                out.put(a.toByte())
            }
        }
        out.flip()
        return out
    }

    fun release() {
        val bmp = bitmap
        bitmap = null
        canvas = null
        pixels = null
        rgbaBuffer = null
        if (bmp != null && !bmp.isRecycled) bmp.recycle()
    }

    companion object {
        private const val STROKE_COLOR_ARGB = 0xFF0E0F12.toInt()
        private const val SHADOW_COLOR_ARGB = 0xAF0E0F12.toInt()

        internal fun resolveCjkBoldTypeface(): Typeface {
            val base = runCatching {
                Typeface.create("noto-sans-cjk-sc", Typeface.BOLD)
            }.getOrNull()
                ?.takeIf { it != Typeface.DEFAULT }
                ?: Typeface.SANS_SERIF
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { Typeface.create(base, 700, false) }
                    .getOrElse { Typeface.create(base, Typeface.BOLD) }
            } else {
                Typeface.create(base, Typeface.BOLD)
            }
        }
    }
}
