package com.limelight.local.subtitle

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import com.limelight.binding.video.XrShared
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Worker-thread-only `1440 × 400` premultiplied `GL_RGBA8` static subtitle rasterizer
 * matching ux-spec.md §6.11:
 * - Noto Sans CJK SC weight 500, `#F3F3F1` default fill, `0.06 em` `#0E0F12` 85% stroke,
 *   soft drop shadow (both with `SRC_IN` color filters so color emoji never ghost).
 * - Optional per-line translucent pill background (`#0E0F12` 64%, rounded corners).
 * - Styled inline spans (bold, italic, RGB color) from SRT / WebVTT / ASS / embedded cues.
 * - Bitmap cue support (PGS / VobSub / DVB) scaled by `bitmapScalePct` (70–150%).
 * - Reuses a single [Bitmap], [Canvas], [IntArray], and direct [ByteBuffer] (zero steady-state
 *   allocations, never touches the XR render thread).
 */
class SubtitleRasterizer {
    private val width = XrShared.SUBTITLE_TEX_W
    private val height = XrShared.SUBTITLE_TEX_H

    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val pixels = IntArray(width * height)
    private val rgbaBuffer: ByteBuffer = ByteBuffer
        .allocateDirect(width * height * 4)
        .order(ByteOrder.nativeOrder())

    private val baseTypeface = resolveMediumTypeface()
    private val boldTypeface = resolveStyledTypeface(baseTypeface, bold = true, italic = false)
    private val italicTypeface = resolveStyledTypeface(baseTypeface, bold = false, italic = true)
    private val boldItalicTypeface = resolveStyledTypeface(baseTypeface, bold = true, italic = true)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = BG_PILL_COLOR_ARGB
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = baseTypeface
        color = DEFAULT_TEXT_COLOR_ARGB
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = baseTypeface
        color = Color.WHITE
        colorFilter = PorterDuffColorFilter(STROKE_COLOR_ARGB, PorterDuff.Mode.SRC_IN)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = baseTypeface
        color = Color.WHITE
        colorFilter = PorterDuffColorFilter(SHADOW_COLOR_ARGB, PorterDuff.Mode.SRC_IN)
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgRect = RectF()
    private val dstRect = Rect()

    /** Rasterizes styled text lines into premultiplied `GL_RGBA8` [ByteBuffer]. */
    fun rasterizeText(
        lines: List<StyledSubtitleLine>,
        settings: SubtitleSettings,
        screenFovDeg: Float,
    ): ByteBuffer {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (lines.isNotEmpty()) {
            drawStyledLines(lines, settings, screenFovDeg)
        }
        return encodePremultipliedRgba()
    }

    /** Rasterizes a graphic subtitle bitmap (PGS/VobSub) scaled by `settings.bitmapScalePct`. */
    fun rasterizeBitmap(
        cueBitmap: Bitmap,
        settings: SubtitleSettings,
    ): ByteBuffer {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        if (!cueBitmap.isRecycled && cueBitmap.width > 0 && cueBitmap.height > 0) {
            val scaleFactor = settings.bitmapScalePct.coerceIn(70, 150) / 100.0f
            val baseMaxW = width * 0.78f
            val baseMaxH = height * 0.72f
            val fitScale = min(baseMaxW / cueBitmap.width.toFloat(), baseMaxH / cueBitmap.height.toFloat())
            val finalScale = fitScale * scaleFactor
            var drawW = (cueBitmap.width * finalScale).roundToInt().coerceAtLeast(1)
            var drawH = (cueBitmap.height * finalScale).roundToInt().coerceAtLeast(1)
            if (drawW > width - 24) {
                val clamp = (width - 24).toFloat() / drawW.toFloat()
                drawW = (drawW * clamp).roundToInt().coerceAtLeast(1)
                drawH = (drawH * clamp).roundToInt().coerceAtLeast(1)
            }
            if (drawH > height - 24) {
                val clamp = (height - 24).toFloat() / drawH.toFloat()
                drawW = (drawW * clamp).roundToInt().coerceAtLeast(1)
                drawH = (drawH * clamp).roundToInt().coerceAtLeast(1)
            }
            val left = (width - drawW) / 2
            val bottom = height - BOTTOM_PAD_PX
            val top = (bottom - drawH).coerceAtLeast(8)
            dstRect.set(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(cueBitmap, null, dstRect, bmpPaint)
        }
        return encodePremultipliedRgba()
    }

    private fun drawStyledLines(
        lines: List<StyledSubtitleLine>,
        settings: SubtitleSettings,
        screenFovDeg: Float,
    ) {
        val fov = screenFovDeg.coerceIn(30.0f, 90.0f)
        val pxPerDeg = width.toFloat() / fov
        val fontDeg = settings.fontAngularDeg()
        var fontPx = (fontDeg * pxPerDeg).coerceIn(28f, 96f)

        val maxTextW = width - HORIZ_MARGIN_PX * 2f
        val maxBlockH = height - BOTTOM_PAD_PX - TOP_PAD_PX

        // Shrink uniformly if multi-line block exceeds texture height or widest line exceeds width
        val lineCount = lines.size.coerceAtMost(3)
        if (lineCount * fontPx * LINE_HEIGHT_RATIO > maxBlockH) {
            fontPx = (maxBlockH / (lineCount * LINE_HEIGHT_RATIO)).coerceAtLeast(24f)
        }
        var widest = measureWidestLine(lines, lineCount, fontPx)
        if (widest > maxTextW && widest > 1f) {
            fontPx = (fontPx * (maxTextW / widest)).coerceAtLeast(24f)
        }

        val strokePx = (fontPx * 0.12f).coerceIn(2.4f, 8.0f) // 0.06 em radius (§6.11)
        val linePitch = fontPx * LINE_HEIGHT_RATIO
        val drawBg = settings.background == SubtitleBackgroundMode.SEMI_TRANSPARENT

        fillPaint.textSize = fontPx
        fillPaint.typeface = baseTypeface
        val fm = fillPaint.fontMetrics
        val ascent = -fm.ascent
        val descent = fm.descent
        val blockBottomY = height - BOTTOM_PAD_PX.toFloat()

        for (i in 0 until lineCount) {
            val line = lines[i]
            val lineW = measureLineWidth(line, fontPx)
            val rowsFromBottom = (lineCount - 1) - i
            val baselineY = blockBottomY - descent - BG_PAD_V_PX - rowsFromBottom * linePitch
            val startX = (width - lineW) * 0.5f

            if (drawBg && lineW > 1f) {
                bgRect.set(
                    (startX - BG_PAD_H_PX).coerceAtLeast(8f),
                    (baselineY - ascent - BG_PAD_V_PX).coerceAtLeast(4f),
                    (startX + lineW + BG_PAD_H_PX).coerceAtMost(width - 8f),
                    (baselineY + descent + BG_PAD_V_PX).coerceAtMost(height - 4f),
                )
                canvas.drawRoundRect(bgRect, BG_CORNER_RADIUS_PX, BG_CORNER_RADIUS_PX, bgPaint)
            }

            // Pass 1: Soft offset shadow (SRC_IN tinted)
            var x = startX
            for (sp in line.spans) {
                val tf = typefaceFor(sp.bold, sp.italic)
                shadowPaint.typeface = tf
                shadowPaint.textSize = fontPx
                shadowPaint.strokeWidth = strokePx * 0.9f
                canvas.drawText(sp.text, x + 1.2f, baselineY + 2.0f, shadowPaint)
                x += shadowPaint.measureText(sp.text)
            }

            // Pass 2: Crisp 0.06 em #0E0F12 85% outline (SRC_IN tinted)
            x = startX
            for (sp in line.spans) {
                val tf = typefaceFor(sp.bold, sp.italic)
                strokePaint.typeface = tf
                strokePaint.textSize = fontPx
                strokePaint.strokeWidth = strokePx
                canvas.drawText(sp.text, x, baselineY, strokePaint)
                x += strokePaint.measureText(sp.text)
            }

            // Pass 3: Foreground text fill (#F3F3F1 default or span color)
            x = startX
            for (sp in line.spans) {
                val tf = typefaceFor(sp.bold, sp.italic)
                fillPaint.typeface = tf
                fillPaint.textSize = fontPx
                fillPaint.color = if (sp.colorRgb != null) {
                    (sp.colorRgb and 0xFFFFFF) or 0xFF000000.toInt()
                } else {
                    DEFAULT_TEXT_COLOR_ARGB
                }
                canvas.drawText(sp.text, x, baselineY, fillPaint)
                x += fillPaint.measureText(sp.text)
            }
        }
    }

    private fun measureWidestLine(lines: List<StyledSubtitleLine>, count: Int, fontPx: Float): Float {
        var best = 0f
        for (i in 0 until count) {
            val w = measureLineWidth(lines[i], fontPx)
            if (w > best) best = w
        }
        return best
    }

    private fun measureLineWidth(line: StyledSubtitleLine, fontPx: Float): Float {
        var total = 0f
        for (sp in line.spans) {
            fillPaint.typeface = typefaceFor(sp.bold, sp.italic)
            fillPaint.textSize = fontPx
            total += fillPaint.measureText(sp.text)
        }
        return total
    }

    private fun typefaceFor(bold: Boolean, italic: Boolean): Typeface = when {
        bold && italic -> boldItalicTypeface
        bold -> boldTypeface
        italic -> italicTypeface
        else -> baseTypeface
    }

    private fun encodePremultipliedRgba(): ByteBuffer {
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        rgbaBuffer.clear()
        val total = width * height
        for (i in 0 until total) {
            val argb = pixels[i]
            val a = (argb ushr 24) and 0xFF
            if (a == 0) {
                rgbaBuffer.put(0)
                rgbaBuffer.put(0)
                rgbaBuffer.put(0)
                rgbaBuffer.put(0)
            } else if (a == 255) {
                rgbaBuffer.put(((argb ushr 16) and 0xFF).toByte())
                rgbaBuffer.put(((argb ushr 8) and 0xFF).toByte())
                rgbaBuffer.put((argb and 0xFF).toByte())
                rgbaBuffer.put(0xFF.toByte())
            } else {
                val r = (((argb ushr 16) and 0xFF) * a + 127) / 255
                val g = (((argb ushr 8) and 0xFF) * a + 127) / 255
                val b = ((argb and 0xFF) * a + 127) / 255
                rgbaBuffer.put(r.toByte())
                rgbaBuffer.put(g.toByte())
                rgbaBuffer.put(b.toByte())
                rgbaBuffer.put(a.toByte())
            }
        }
        rgbaBuffer.flip()
        return rgbaBuffer
    }

    fun release() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    companion object {
        private const val DEFAULT_TEXT_COLOR_ARGB = 0xFFF3F3F1.toInt()
        private const val STROKE_COLOR_ARGB = 0xD90E0F12.toInt() // #0E0F12 85% (§6.11)
        private const val SHADOW_COLOR_ARGB = 0x990E0F12.toInt()
        private const val BG_PILL_COLOR_ARGB = 0xA30E0F12.toInt() // #0E0F12 64% (§6.11)
        private const val LINE_HEIGHT_RATIO = 1.3f
        private const val HORIZ_MARGIN_PX = 48
        private const val TOP_PAD_PX = 16
        private const val BOTTOM_PAD_PX = 12
        private const val BG_PAD_H_PX = 22f
        private const val BG_PAD_V_PX = 6f
        private const val BG_CORNER_RADIUS_PX = 12f

        internal fun resolveMediumTypeface(): Typeface {
            val base = runCatching { Typeface.create("noto-sans-cjk-sc", Typeface.NORMAL) }
                .getOrNull()?.takeIf { it != Typeface.DEFAULT } ?: Typeface.SANS_SERIF
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { Typeface.create(base, 500, false) }.getOrDefault(base)
            } else {
                base
            }
        }

        private fun resolveStyledTypeface(base: Typeface, bold: Boolean, italic: Boolean): Typeface {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val weight = if (bold) 700 else 500
                runCatching { Typeface.create(base, weight, italic) }.getOrElse {
                    val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
                    Typeface.create(base, style)
                }
            } else {
                val style = (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0)
                Typeface.create(base, style)
            }
        }
    }
}
