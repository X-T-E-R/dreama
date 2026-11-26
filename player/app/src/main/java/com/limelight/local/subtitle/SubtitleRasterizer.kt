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
import androidx.media3.common.text.Cue
import com.limelight.binding.video.XrShared
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Pure-Kotlin input descriptor for one graphic subtitle object (JVM-testable without Android Bitmap). */
data class BitmapCueGeometryInput(
    val pixelWidth: Int,
    val pixelHeight: Int,
    val widthFraction: Float = -1.0f,
    val heightFraction: Float = -1.0f,
    val positionFraction: Float = -1.0f,
    val lineFraction: Float = -1.0f,
    val positionAnchor: Int = Cue.ANCHOR_TYPE_START,
    val lineAnchor: Int = Cue.ANCHOR_TYPE_START,
)

/** Computed integer destination rectangle inside the subtitle RGBA sheet. */
data class PlacedBitmapRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val inputIndex: Int = 0,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Pure-Kotlin graphic subtitle compositor geometry (M1 / T5):
 * - Maps each bitmap object's normalized video-frame fractions (`widthFraction`, `heightFraction`,
 *   `positionFraction`, `lineFraction`) onto the screen-width-matched subtitle sheet
 *   (`videoPlaneW = sheetWidth`, `videoPlaneH = sheetWidth / videoAspectRatio`), so font height
 *   stays rock-steady from cue to cue regardless of line length.
 * - T5: ONLY bottom-region objects (lower ~40% of video frame, `centerY >= 0.60`, or unset line)
 *   form the subtitle group when any bottom-region object is present — dropping top-region signs
 *   so a top sign + bottom dialogue cue NEVER shrinks bottom dialogue! If ONLY top objects exist,
 *   they render at native scale in the subtitle band.
 * - T5: Full-frame / padded bitmaps are cropped to their non-transparent pixel bounds first via
 *   [findOpaqueBounds] + [adjustGeometryForCrop] before sizing.
 * - Applies the user's `bitmapScalePct` (70–150%) uniformly to the composite group, then applies a
 *   uniform fit-to-box clamp so wide or multi-object cues never clip off the sheet.
 */
object SubtitleBitmapLayout {
    private const val HORIZ_MARGIN_PX = 12
    private const val TOP_PAD_PX = 8
    private const val BOTTOM_PAD_PX = 12
    private const val FALLBACK_REF_VIDEO_W = 1920.0f
    private const val UNSET_STACK_GAP_PX = 6.0f
    private const val BOTTOM_REGION_MIN_CENTER_FRAC = 0.60f

    private data class RawPlaneBox(
        val inputIndex: Int,
        val left: Float,
        val top: Float,
        val width: Float,
        val height: Float,
        val isBottomRegion: Boolean,
    )

    /** Returns true if a bitmap object looks full-frame or heavily padded and should be alpha-cropped first (T5). */
    @JvmStatic
    fun shouldCropTransparentPadding(input: BitmapCueGeometryInput): Boolean {
        if (input.pixelWidth <= 0 || input.pixelHeight <= 0) return false
        if (input.heightFraction.isFinite() && input.heightFraction > 0.22f) return true
        return (!input.heightFraction.isFinite() || input.heightFraction <= 0.0f) && input.pixelHeight >= 240
    }

    /**
     * Scans premultiplied/straight ARGB pixels and returns `[minX, minY, maxXExclusive, maxYExclusive]`
     * of non-transparent pixels (`alpha >= alphaThreshold`), or `null` if fully transparent (T5).
     */
    @JvmStatic
    @JvmOverloads
    fun findOpaqueBounds(
        pixels: IntArray,
        width: Int,
        height: Int,
        alphaThreshold: Int = 8,
    ): IntArray? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        var rowOffset = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val a = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (a >= alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
            rowOffset += width
        }
        if (maxX < minX || maxY < minY) return null
        return intArrayOf(minX, minY, maxX + 1, maxY + 1)
    }

    /**
     * Row-streaming variant of [findOpaqueBounds] using a single-row [rowBuf] (`width * 4` bytes
     * instead of an 8 MB full-frame scratch array, F5).
     */
    @JvmStatic
    @JvmOverloads
    fun findOpaqueBoundsRowByRow(
        width: Int,
        height: Int,
        alphaThreshold: Int = 8,
        rowBuf: IntArray = IntArray(max(0, width)),
        readRow: (y: Int, buf: IntArray) -> Unit,
    ): IntArray? {
        if (width <= 0 || height <= 0 || rowBuf.size < width) return null
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            readRow(y, rowBuf)
            for (x in 0 until width) {
                val a = (rowBuf[x] ushr 24) and 0xFF
                if (a >= alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        return intArrayOf(minX, minY, maxX + 1, maxY + 1)
    }

    /**
     * Re-projects a cropped sub-rectangle `[cropLeft, cropTop, cropRight, cropBottom)` of a bitmap
     * back into normalized video-frame geometry so full-frame PGS/VobSub bitmaps render at true
     * dialogue scale rather than shrinking to fit transparent borders (T5).
     */
    @JvmStatic
    fun adjustGeometryForCrop(
        input: BitmapCueGeometryInput,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
    ): BitmapCueGeometryInput {
        val origW = input.pixelWidth
        val origH = input.pixelHeight
        if (origW <= 0 || origH <= 0) return input
        val cl = cropLeft.coerceIn(0, origW - 1)
        val ct = cropTop.coerceIn(0, origH - 1)
        val cr = cropRight.coerceIn(cl + 1, origW)
        val cb = cropBottom.coerceIn(ct + 1, origH)
        if (cl == 0 && ct == 0 && cr == origW && cb == origH) return input

        val cropW = cr - cl
        val cropH = cb - ct
        val fracL = cl.toFloat() / origW.toFloat()
        val fracT = ct.toFloat() / origH.toFloat()
        val fracW = cropW.toFloat() / origW.toFloat()
        val fracH = cropH.toFloat() / origH.toFloat()

        val hasW = input.widthFraction.isFinite() && input.widthFraction > 0.0f
        val hasH = input.heightFraction.isFinite() && input.heightFraction > 0.0f

        val newWFrac = if (hasW) input.widthFraction * fracW else -1.0f
        val newHFrac = if (hasH) input.heightFraction * fracH else -1.0f

        val newPosFrac = if (hasW) {
            val origLeftFrac = if (input.positionFraction.isFinite() && input.positionFraction >= 0.0f) {
                when (input.positionAnchor) {
                    Cue.ANCHOR_TYPE_MIDDLE -> input.positionFraction - input.widthFraction * 0.5f
                    Cue.ANCHOR_TYPE_END -> input.positionFraction - input.widthFraction
                    else -> input.positionFraction
                }
            } else {
                (1.0f - input.widthFraction) * 0.5f
            }
            (origLeftFrac + input.widthFraction * fracL).coerceIn(0.0f, 1.0f)
        } else {
            input.positionFraction
        }

        val newLineFrac = if (hasH && input.lineFraction.isFinite() && input.lineFraction >= 0.0f) {
            val origTopFrac = when (input.lineAnchor) {
                Cue.ANCHOR_TYPE_MIDDLE -> input.lineFraction - input.heightFraction * 0.5f
                Cue.ANCHOR_TYPE_END -> input.lineFraction - input.heightFraction
                else -> input.lineFraction
            }
            (origTopFrac + input.heightFraction * fracT).coerceIn(0.0f, 1.0f)
        } else if (hasH && input.heightFraction >= 0.85f) {
            // Full-frame bitmap with unset lineFraction: top of bitmap maps to top of video frame
            (input.heightFraction * fracT).coerceIn(0.0f, 1.0f)
        } else {
            input.lineFraction
        }

        return BitmapCueGeometryInput(
            pixelWidth = cropW,
            pixelHeight = cropH,
            widthFraction = newWFrac,
            heightFraction = newHFrac,
            positionFraction = newPosFrac,
            lineFraction = newLineFrac,
            positionAnchor = if (hasW) Cue.ANCHOR_TYPE_START else input.positionAnchor,
            lineAnchor = if (hasH && newLineFrac >= 0.0f) Cue.ANCHOR_TYPE_START else input.lineAnchor,
        )
    }

    @JvmStatic
    fun computePlacement(
        objects: List<BitmapCueGeometryInput>,
        sheetWidth: Int,
        sheetHeight: Int,
        bitmapScalePct: Int,
        videoAspectRatio: Float = 16.0f / 9.0f,
    ): List<PlacedBitmapRect> {
        if (objects.isEmpty() || sheetWidth <= HORIZ_MARGIN_PX * 2 || sheetHeight <= TOP_PAD_PX + BOTTOM_PAD_PX) {
            return emptyList()
        }
        val aspect = if (videoAspectRatio.isFinite() && videoAspectRatio > 0.1f) {
            videoAspectRatio.coerceIn(0.5f, 3.5f)
        } else {
            16.0f / 9.0f
        }
        val planeW = sheetWidth.toFloat()
        val planeH = planeW / aspect
        val fallbackScale = planeW / FALLBACK_REF_VIDEO_W

        val rawBoxes = ArrayList<RawPlaneBox>(objects.size)
        var unsetBottomCursorY = planeH
        for (idx in objects.indices) {
            val obj = objects[idx]
            if (obj.pixelWidth <= 0 || obj.pixelHeight <= 0) continue
            val hasW = obj.widthFraction.isFinite() && obj.widthFraction > 0.0f
            val hasH = obj.heightFraction.isFinite() && obj.heightFraction > 0.0f
            val pixAspect = obj.pixelWidth.toFloat() / obj.pixelHeight.toFloat()

            val wPx: Float
            val hPx: Float
            when {
                hasW && hasH -> {
                    wPx = obj.widthFraction * planeW
                    hPx = obj.heightFraction * planeH
                }
                hasW -> {
                    wPx = obj.widthFraction * planeW
                    hPx = wPx / pixAspect
                }
                hasH -> {
                    hPx = obj.heightFraction * planeH
                    wPx = hPx * pixAspect
                }
                else -> {
                    wPx = obj.pixelWidth.toFloat() * fallbackScale
                    hPx = obj.pixelHeight.toFloat() * fallbackScale
                }
            }

            val leftPx = if (obj.positionFraction.isFinite() && obj.positionFraction >= 0.0f) {
                val anchorX = obj.positionFraction * planeW
                when (obj.positionAnchor) {
                    Cue.ANCHOR_TYPE_MIDDLE -> anchorX - wPx * 0.5f
                    Cue.ANCHOR_TYPE_END -> anchorX - wPx
                    else -> anchorX
                }
            } else {
                (planeW - wPx) * 0.5f
            }

            val hasLine = obj.lineFraction.isFinite() && obj.lineFraction >= 0.0f
            val topPx = if (hasLine) {
                val anchorY = obj.lineFraction * planeH
                when (obj.lineAnchor) {
                    Cue.ANCHOR_TYPE_MIDDLE -> anchorY - hPx * 0.5f
                    Cue.ANCHOR_TYPE_END -> anchorY - hPx
                    else -> anchorY
                }
            } else {
                val t = unsetBottomCursorY - hPx
                unsetBottomCursorY = t - UNSET_STACK_GAP_PX
                t
            }

            val boxH = max(1.0f, hPx)
            val centerFrac = (topPx + boxH * 0.5f) / planeH
            val isBottom = !hasLine || centerFrac >= BOTTOM_REGION_MIN_CENTER_FRAC
            rawBoxes.add(RawPlaneBox(idx, leftPx, topPx, max(1.0f, wPx), boxH, isBottom))
        }
        if (rawBoxes.isEmpty()) return emptyList()

        // T5: if bottom-region dialogue objects exist, drop top-region signs so they NEVER
        // stretch the bounding box and shrink bottom dialogue!
        val bottomBoxes = rawBoxes.filter { it.isBottomRegion }
        val activeBoxes = if (bottomBoxes.isNotEmpty()) bottomBoxes else rawBoxes

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (b in activeBoxes) {
            if (b.left < minX) minX = b.left
            if (b.top < minY) minY = b.top
            if (b.left + b.width > maxX) maxX = b.left + b.width
            if (b.top + b.height > maxY) maxY = b.top + b.height
        }
        val groupW = max(1.0f, maxX - minX)
        val groupH = max(1.0f, maxY - minY)

        val userScale = bitmapScalePct.coerceIn(70, 150) / 100.0f
        val availW = (sheetWidth - HORIZ_MARGIN_PX * 2).toFloat()
        val availH = (sheetHeight - TOP_PAD_PX - BOTTOM_PAD_PX).toFloat()
        val fitClamp = min(1.0f, min(availW / (groupW * userScale), availH / (groupH * userScale)))
        val effectiveScale = userScale * fitClamp

        val finalGroupW = groupW * effectiveScale
        val finalGroupH = groupH * effectiveScale
        val dstGroupLeft = (sheetWidth.toFloat() - finalGroupW) * 0.5f
        val dstGroupTop = max(TOP_PAD_PX.toFloat(), (sheetHeight - BOTTOM_PAD_PX).toFloat() - finalGroupH)

        val placed = ArrayList<PlacedBitmapRect>(activeBoxes.size)
        for (b in activeBoxes) {
            val l = (dstGroupLeft + (b.left - minX) * effectiveScale).roundToInt()
            val t = (dstGroupTop + (b.top - minY) * effectiveScale).roundToInt()
            val w = max(1, (b.width * effectiveScale).roundToInt())
            val h = max(1, (b.height * effectiveScale).roundToInt())
            val clampedL = l.coerceIn(0, max(0, sheetWidth - 1))
            val clampedT = t.coerceIn(0, max(0, sheetHeight - 1))
            val clampedR = (clampedL + w).coerceIn(clampedL + 1, sheetWidth)
            val clampedB = (clampedT + h).coerceIn(clampedT + 1, sheetHeight)
            placed.add(PlacedBitmapRect(clampedL, clampedT, clampedR, clampedB, b.inputIndex))
        }
        return placed
    }
}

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
    private val srcRect = Rect()
    private val dstRect = Rect()
    private var cropRowScratch: IntArray = IntArray(0)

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

    /**
     * Composites graphic subtitle bitmap objects (PGS/VobSub/DVB) of a cue (M1 / T5):
     * - Crops full-frame / padded bitmaps to their opaque pixel bounds first.
     * - Keeps bottom-region dialogue at native scale (dropping top-region signs when bottom dialogue exists).
     * - Scales by `settings.bitmapScalePct` (70–150%) with a uniform fit-to-box clamp.
     */
    fun rasterizeBitmaps(
        cueBitmaps: List<BitmapCueObject>,
        settings: SubtitleSettings,
        videoAspectRatio: Float = 16.0f / 9.0f,
    ): ByteBuffer {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val valid = cueBitmaps.filter { !it.bitmap.isRecycled && it.bitmap.width > 0 && it.bitmap.height > 0 }
        if (valid.isNotEmpty()) {
            val drawBitmaps = ArrayList<Bitmap>(valid.size)
            val drawSrcRects = ArrayList<Rect?>(valid.size)
            val inputs = ArrayList<BitmapCueGeometryInput>(valid.size)
            for (obj in valid) {
                val bmp = obj.bitmap
                val baseInput = BitmapCueGeometryInput(
                    pixelWidth = bmp.width,
                    pixelHeight = bmp.height,
                    widthFraction = obj.widthFraction,
                    heightFraction = obj.heightFraction,
                    positionFraction = obj.positionFraction,
                    lineFraction = obj.lineFraction,
                    positionAnchor = obj.positionAnchor,
                    lineAnchor = obj.lineAnchor,
                )
                if (SubtitleBitmapLayout.shouldCropTransparentPadding(baseInput)) {
                    // F5: scan row-by-row with a single-row buffer (~7.5 KB for 1080p vs 8 MB full frame)
                    if (cropRowScratch.size < bmp.width) {
                        cropRowScratch = IntArray(bmp.width)
                    }
                    val bounds = runCatching {
                        SubtitleBitmapLayout.findOpaqueBoundsRowByRow(
                            width = bmp.width,
                            height = bmp.height,
                            rowBuf = cropRowScratch,
                        ) { y, buf ->
                            bmp.getPixels(buf, 0, bmp.width, 0, y, bmp.width, 1)
                        }
                    }.getOrNull()
                    if (bounds == null) {
                        continue // completely transparent padded frame
                    }
                    val adjusted = SubtitleBitmapLayout.adjustGeometryForCrop(
                        baseInput, bounds[0], bounds[1], bounds[2], bounds[3],
                    )
                    drawBitmaps.add(bmp)
                    drawSrcRects.add(Rect(bounds[0], bounds[1], bounds[2], bounds[3]))
                    inputs.add(adjusted)
                } else {
                    drawBitmaps.add(bmp)
                    drawSrcRects.add(null)
                    inputs.add(baseInput)
                }
            }
            if (inputs.isNotEmpty()) {
                val rects = SubtitleBitmapLayout.computePlacement(
                    objects = inputs,
                    sheetWidth = width,
                    sheetHeight = height,
                    bitmapScalePct = settings.bitmapScalePct,
                    videoAspectRatio = videoAspectRatio,
                )
                for (r in rects) {
                    val idx = r.inputIndex
                    if (idx !in drawBitmaps.indices) continue
                    dstRect.set(r.left, r.top, r.right, r.bottom)
                    val crop = drawSrcRects[idx]
                    if (crop != null) {
                        srcRect.set(crop)
                        canvas.drawBitmap(drawBitmaps[idx], srcRect, dstRect, bmpPaint)
                    } else {
                        canvas.drawBitmap(drawBitmaps[idx], null, dstRect, bmpPaint)
                    }
                }
            }
        }
        return encodePremultipliedRgba()
    }

    private fun drawStyledLines(
        lines: List<StyledSubtitleLine>,
        settings: SubtitleSettings,
        screenFovDeg: Float,
    ) {
        val fov = screenFovDeg.coerceIn(12.0f, 110.0f)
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
        cropRowScratch = IntArray(0)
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
