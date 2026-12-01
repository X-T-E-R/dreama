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
    /** T5: Cap total bitmap magnification (userScale × legibilityScale AND native pixels) at 1.5×. */
    const val MAX_NATIVE_UPSCALE = 1.5f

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
    @JvmOverloads
    fun computePlacement(
        objects: List<BitmapCueGeometryInput>,
        sheetWidth: Int,
        sheetHeight: Int,
        bitmapScalePct: Int,
        videoAspectRatio: Float = 16.0f / 9.0f,
        alignTop: Boolean = false,
        includeAllRegions: Boolean = false,
        distLegibilityScale: Float = 1.0f,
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

        // In INSIDE mode (T5), drop top-region signs when bottom dialogue exists so they never
        // stretch the bounding box. In BELOW mode (includeAllRegions), stack every cropped object
        // cleanly inside the below-screen panel.
        val activeBoxes = if (includeAllRegions) {
            rawBoxes
        } else {
            val bottomBoxes = rawBoxes.filter { it.isBottomRegion }
            if (bottomBoxes.isNotEmpty()) bottomBoxes else rawBoxes
        }

        val normalizedBoxes = if (includeAllRegions && activeBoxes.size > 1) {
            // Stack disjoint regions tightly in top-to-bottom order so a top sign + bottom dialogue
            // never leave a huge transparent gap inside the below-screen panel.
            val sorted = activeBoxes.sortedBy { it.top }
            val stacked = ArrayList<RawPlaneBox>(sorted.size)
            var cursorY = 0.0f
            for (b in sorted) {
                val cx = (planeW - b.width) * 0.5f
                stacked.add(b.copy(left = cx, top = cursorY))
                cursorY += b.height + UNSET_STACK_GAP_PX
            }
            stacked
        } else {
            activeBoxes
        }

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (b in normalizedBoxes) {
            if (b.left < minX) minX = b.left
            if (b.top < minY) minY = b.top
            if (b.left + b.width > maxX) maxX = b.left + b.width
            if (b.top + b.height > maxY) maxY = b.top + b.height
        }
        val groupW = max(1.0f, maxX - minX)
        val groupH = max(1.0f, maxY - minY)

        val legibility = distLegibilityScale.coerceIn(1.0f, MAX_NATIVE_UPSCALE)
        // T5: Cap combined legibility × user scale AND final magnification against native pixels at 1.5×.
        val combinedScale = min(MAX_NATIVE_UPSCALE, (bitmapScalePct.coerceIn(70, 150) / 100.0f) * legibility)
        var nativeScaleCap = Float.POSITIVE_INFINITY
        for (b in normalizedBoxes) {
            val obj = objects[b.inputIndex]
            val maxW = obj.pixelWidth.toFloat() * MAX_NATIVE_UPSCALE
            val maxH = obj.pixelHeight.toFloat() * MAX_NATIVE_UPSCALE
            nativeScaleCap = min(nativeScaleCap, min(maxW / b.width, maxH / b.height))
        }
        val availW = (sheetWidth - HORIZ_MARGIN_PX * 2).toFloat()
        val availH = (sheetHeight - TOP_PAD_PX - BOTTOM_PAD_PX).toFloat()
        val fitCap = min(availW / groupW, availH / groupH)
        val effectiveScale = min(combinedScale, min(fitCap, nativeScaleCap))

        val finalGroupW = groupW * effectiveScale
        val finalGroupH = groupH * effectiveScale
        val dstGroupLeft = (sheetWidth.toFloat() - finalGroupW) * 0.5f
        val dstGroupTop = if (alignTop) {
            TOP_PAD_PX.toFloat()
        } else {
            max(TOP_PAD_PX.toFloat(), (sheetHeight - BOTTOM_PAD_PX).toFloat() - finalGroupH)
        }

        val placed = ArrayList<PlacedBitmapRect>(normalizedBoxes.size)
        for (b in normalizedBoxes) {
            val obj = objects[b.inputIndex]
            val maxPixW = max(1, kotlin.math.floor(obj.pixelWidth * MAX_NATIVE_UPSCALE + 1e-4f).toInt())
            val maxPixH = max(1, kotlin.math.floor(obj.pixelHeight * MAX_NATIVE_UPSCALE + 1e-4f).toInt())
            val l = (dstGroupLeft + (b.left - minX) * effectiveScale).roundToInt()
            val t = (dstGroupTop + (b.top - minY) * effectiveScale).roundToInt()
            val w = max(1, min(maxPixW, (b.width * effectiveScale).roundToInt()))
            val h = max(1, min(maxPixH, (b.height * effectiveScale).roundToInt()))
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
 * Pure-Kotlin subtitle text panel layout & R9 legibility math (JVM-testable without Android Paint):
 * - In [SubtitlePosition.BELOW], text is ALWAYS top-aligned (line 0 nearest picture bottom edge,
 *   extra lines grow downward, max 3 lines), gets a soft dark backing pill behind drawn text,
 *   stays within `max width == screen width`, and enforces the R9 angular legibility floor
 *   (`>= chosenFontDeg * 0.6`) by growing physically beyond ~6 m.
 * - In [SubtitlePosition.INSIDE], respects `authoredTopAligned` and `settings.background`.
 */
data class SubtitleTextPanelMetrics(
    val fontPx: Float,
    val linePitchPx: Float,
    val effectiveFontDeg: Float,
    val alignTop: Boolean,
    val drawBacking: Boolean,
    val backingColorArgb: Int,
    val contentBottomPx: Float,
    val contentHeightFrac: Float,
    val baselineYs: FloatArray,
)

object SubtitleTextPanelLayout {
    const val LINE_HEIGHT_RATIO = 1.3f
    const val HORIZ_MARGIN_PX = 48
    const val TOP_PAD_PX = 16
    const val BOTTOM_PAD_PX = 12
    const val BG_PAD_H_PX = 22f
    const val BG_PAD_V_PX = 6f
    const val BG_CORNER_RADIUS_PX = 12f
    const val BG_PILL_COLOR_ARGB = 0xA30E0F12.toInt() // #0E0F12 64% (§6.11)
    const val BG_BELOW_SOFT_COLOR_ARGB = 0x940E0F12.toInt() // #0E0F12 58% soft dark backing behind text
    const val R9_MIN_ANGULAR_FRAC = 0.6f
    const val MAX_RENDER_LINES = 8

    @JvmStatic
    fun r9LegibilityScale(refScreenFovDeg: Float, actualScreenFovDeg: Float): Float {
        val ref = refScreenFovDeg.coerceIn(12.0f, 110.0f)
        val act = actualScreenFovDeg.coerceIn(12.0f, 110.0f)
        val ratio = act / ref
        return if (ratio >= R9_MIN_ANGULAR_FRAC) 1.0f else (R9_MIN_ANGULAR_FRAC / ratio).coerceIn(1.0f, 3.0f)
    }

    @JvmStatic
    @JvmOverloads
    fun computeMetrics(
        lineCount: Int,
        settings: SubtitleSettings,
        refScreenFovDeg: Float,
        actualScreenFovDeg: Float = refScreenFovDeg,
        authoredTopAligned: Boolean = false,
        ascentRatio: Float = 0.85f,
        descentRatio: Float = 0.22f,
        sheetWidth: Int = XrShared.SUBTITLE_TEX_W,
        sheetHeight: Int = XrShared.SUBTITLE_TEX_H,
    ): SubtitleTextPanelMetrics {
        // U4: Support 4+ line text cues cleanly (clamping fontPx inside maxBlockH if needed)
        // so tall multi-line cues measure their true height fraction > 3-line slot.
        val n = lineCount.coerceIn(1, MAX_RENDER_LINES)
        val refFov = refScreenFovDeg.coerceIn(12.0f, 110.0f)
        val actFov = actualScreenFovDeg.coerceIn(12.0f, 110.0f)
        val chosenDeg = settings.fontAngularDeg()
        val isBelow = settings.position == SubtitlePosition.BELOW

        val pxPerDeg = sheetWidth.toFloat() / actFov
        val rawFontPx = if (isBelow) {
            val physDeg = chosenDeg * (actFov / refFov)
            val effDeg = max(physDeg, chosenDeg * R9_MIN_ANGULAR_FRAC)
            (effDeg * pxPerDeg).coerceIn(28f, 152f)
        } else {
            (chosenDeg * (sheetWidth.toFloat() / refFov)).coerceIn(28f, 96f)
        }

        val maxBlockH = (sheetHeight - BOTTOM_PAD_PX - TOP_PAD_PX).toFloat()
        var fontPx = rawFontPx
        if (n * fontPx * LINE_HEIGHT_RATIO > maxBlockH) {
            fontPx = (maxBlockH / (n * LINE_HEIGHT_RATIO)).coerceAtLeast(24f)
        }

        val effFontDeg = (fontPx / sheetWidth.toFloat()) * actFov
        val linePitch = fontPx * LINE_HEIGHT_RATIO
        val ascent = fontPx * ascentRatio
        val descent = fontPx * descentRatio
        // T4: INSIDE mode always stays bottom-aligned matching main; BELOW mode is top-aligned.
        @Suppress("UNUSED_VARIABLE")
        val unusedAuthoredTop = authoredTopAligned
        val alignTop = isBelow
        // T6: BELOW mode must respect 字幕背景=无 (no backing pill; keep outline & shadow).
        val drawBacking = settings.background == SubtitleBackgroundMode.SEMI_TRANSPARENT
        val backingColor = BG_PILL_COLOR_ARGB

        val baselines = FloatArray(n)
        val contentBottomPx: Float
        if (alignTop) {
            val firstBaseline = TOP_PAD_PX.toFloat() + BG_PAD_V_PX + ascent
            for (i in 0 until n) {
                baselines[i] = firstBaseline + i * linePitch
            }
            contentBottomPx = (baselines[n - 1] + descent + BG_PAD_V_PX + 4f).coerceIn(64f, sheetHeight.toFloat())
        } else {
            val blockBottomY = (sheetHeight - BOTTOM_PAD_PX).toFloat()
            for (i in 0 until n) {
                val rowsFromBottom = (n - 1) - i
                baselines[i] = blockBottomY - descent - BG_PAD_V_PX - rowsFromBottom * linePitch
            }
            contentBottomPx = (n * linePitch + TOP_PAD_PX + BOTTOM_PAD_PX).coerceIn(64f, sheetHeight.toFloat())
        }
        val contentFrac = (contentBottomPx / sheetHeight.toFloat()).coerceIn(0.16f, 1.0f)
        return SubtitleTextPanelMetrics(
            fontPx = fontPx,
            linePitchPx = linePitch,
            effectiveFontDeg = effFontDeg,
            alignTop = alignTop,
            drawBacking = drawBacking,
            backingColorArgb = backingColor,
            contentBottomPx = contentBottomPx,
            contentHeightFrac = contentFrac,
            baselineYs = baselines,
        )
    }

    /**
     * T1: Stable below-screen slot height fraction for an active subtitle track:
     * 0 when subtitles are off (`slotLines <= 0`), otherwise 2 lines (or 3 lines once promoted)
     * at the current font size and screen FOV/R9 legibility scale.
     */
    @JvmStatic
    @JvmOverloads
    fun computeStableReserveHeightFrac(
        slotLines: Int,
        settings: SubtitleSettings,
        refScreenFovDeg: Float,
        actualScreenFovDeg: Float = refScreenFovDeg,
    ): Float {
        if (slotLines <= 0) return 0.0f
        val clampedLines = slotLines.coerceIn(2, 3)
        val belowSettings = if (settings.position == SubtitlePosition.BELOW) {
            settings
        } else {
            settings.copy(position = SubtitlePosition.BELOW)
        }
        return computeMetrics(
            lineCount = clampedLines,
            settings = belowSettings,
            refScreenFovDeg = refScreenFovDeg,
            actualScreenFovDeg = actualScreenFovDeg,
        ).contentHeightFrac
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

    private var bitmap: Bitmap? = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var canvasRef: Canvas? = bitmap?.let { Canvas(it) }
    private var pixels: IntArray? = IntArray(width * height)
    private var rgbaBuffer: ByteBuffer? = ByteBuffer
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

    /** Fraction of the 1440×400 sheet height occupied by the most recent rasterized cue (measured from top). */
    var lastContentHeightFrac: Float = 0.38f
        private set

    /** Whether the most recent rasterizeText / rasterizeBitmaps call drew a background pill (T6). */
    var lastDrewBacking: Boolean = false
        private set

    /** Rasterizes styled text lines into premultiplied `GL_RGBA8` [ByteBuffer]. */
    @JvmOverloads
    fun rasterizeText(
        lines: List<StyledSubtitleLine>,
        settings: SubtitleSettings,
        screenFovDeg: Float,
        actualScreenFovDeg: Float = screenFovDeg,
        authoredTopAligned: Boolean = false,
    ): ByteBuffer {
        val bmp = bitmap
        val c = canvasRef
        if (bmp == null || c == null || bmp.isRecycled) {
            return ByteBuffer.allocate(0)
        }
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        lastDrewBacking = false
        if (lines.isNotEmpty()) {
            drawStyledLines(c, lines, settings, screenFovDeg, actualScreenFovDeg, authoredTopAligned)
        } else {
            lastContentHeightFrac = 0.38f
        }
        return encodePremultipliedRgba()
    }

    /**
     * Composites graphic subtitle bitmap objects (PGS/VobSub/DVB) of a cue (M1 / T5):
     * - In [SubtitlePosition.BELOW], crops EVERY bitmap to its opaque pixel bounds, scales to fit
     *   top-aligned inside the below-screen panel (with R9 legibility floor), and draws a soft dark
     *   backing tightly behind the placed bitmap(s).
     * - In [SubtitlePosition.INSIDE], crops full-frame/padded bitmaps and keeps bottom-region dialogue
     *   at native scale (old behavior).
     */
    @JvmOverloads
    fun rasterizeBitmaps(
        cueBitmaps: List<BitmapCueObject>,
        settings: SubtitleSettings,
        videoAspectRatio: Float = 16.0f / 9.0f,
        actualScreenFovDeg: Float = 50.0f,
        refScreenFovDeg: Float = 50.0f,
    ): ByteBuffer {
        val bmpTarget = bitmap
        val c = canvasRef
        if (bmpTarget == null || c == null || bmpTarget.isRecycled) {
            return ByteBuffer.allocate(0)
        }
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        lastDrewBacking = false
        val isBelow = settings.position == SubtitlePosition.BELOW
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
                if (isBelow || SubtitleBitmapLayout.shouldCropTransparentPadding(baseInput)) {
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
                val r9Scale = if (isBelow) {
                    SubtitleTextPanelLayout.r9LegibilityScale(refScreenFovDeg, actualScreenFovDeg)
                } else {
                    1.0f
                }
                val rects = SubtitleBitmapLayout.computePlacement(
                    objects = inputs,
                    sheetWidth = width,
                    sheetHeight = height,
                    bitmapScalePct = settings.bitmapScalePct,
                    videoAspectRatio = videoAspectRatio,
                    alignTop = isBelow,
                    includeAllRegions = isBelow,
                    distLegibilityScale = r9Scale,
                )
                if (isBelow && rects.isNotEmpty()) {
                    val drawBacking = settings.background == SubtitleBackgroundMode.SEMI_TRANSPARENT
                    if (drawBacking) {
                        bgPaint.color = BG_PILL_COLOR_ARGB
                        lastDrewBacking = true
                    }
                    var maxBot = 64f
                    for (r in rects) {
                        if (drawBacking) {
                            bgRect.set(
                                (r.left - 14f).coerceAtLeast(4f),
                                (r.top - 6f).coerceAtLeast(2f),
                                (r.right + 14f).coerceAtMost(width - 4f),
                                (r.bottom + 6f).coerceAtMost(height - 2f),
                            )
                            c.drawRoundRect(bgRect, BG_CORNER_RADIUS_PX, BG_CORNER_RADIUS_PX, bgPaint)
                            if (bgRect.bottom > maxBot) maxBot = bgRect.bottom
                        } else {
                            val bot = (r.bottom + 4f).coerceAtMost(height - 2f)
                            if (bot > maxBot) maxBot = bot
                        }
                    }
                    lastContentHeightFrac = ((maxBot + 4f) / height.toFloat()).coerceIn(0.16f, 1.0f)
                } else {
                    lastContentHeightFrac = 0.38f
                }
                for (r in rects) {
                    val idx = r.inputIndex
                    if (idx !in drawBitmaps.indices) continue
                    dstRect.set(r.left, r.top, r.right, r.bottom)
                    val crop = drawSrcRects[idx]
                    if (crop != null) {
                        srcRect.set(crop)
                        c.drawBitmap(drawBitmaps[idx], srcRect, dstRect, bmpPaint)
                    } else {
                        c.drawBitmap(drawBitmaps[idx], null, dstRect, bmpPaint)
                    }
                }
            } else {
                lastContentHeightFrac = 0.38f
            }
        } else {
            lastContentHeightFrac = 0.38f
        }
        return encodePremultipliedRgba()
    }

    private fun drawStyledLines(
        c: Canvas,
        lines: List<StyledSubtitleLine>,
        settings: SubtitleSettings,
        screenFovDeg: Float,
        actualScreenFovDeg: Float,
        authoredTopAligned: Boolean,
    ) {
        val lineCount = lines.size.coerceIn(1, SubtitleTextPanelLayout.MAX_RENDER_LINES)
        val metrics = SubtitleTextPanelLayout.computeMetrics(
            lineCount = lineCount,
            settings = settings,
            refScreenFovDeg = screenFovDeg,
            actualScreenFovDeg = actualScreenFovDeg,
            authoredTopAligned = authoredTopAligned,
            sheetWidth = width,
            sheetHeight = height,
        )
        var fontPx = metrics.fontPx

        val maxTextW = width - HORIZ_MARGIN_PX * 2f
        val widest = measureWidestLine(lines, lineCount, fontPx)
        if (widest > maxTextW && widest > 1f) {
            fontPx = (fontPx * (maxTextW / widest)).coerceAtLeast(24f)
        }

        val strokePx = (fontPx * 0.12f).coerceIn(2.4f, 8.0f) // 0.06 em radius (§6.11)
        val linePitch = fontPx * LINE_HEIGHT_RATIO
        val drawBg = metrics.drawBacking
        lastDrewBacking = drawBg
        bgPaint.color = metrics.backingColorArgb

        fillPaint.textSize = fontPx
        fillPaint.typeface = baseTypeface
        val fm = fillPaint.fontMetrics
        val ascent = -fm.ascent
        val descent = fm.descent
        val blockBottomY = height - BOTTOM_PAD_PX.toFloat()
        val firstTopBaseline = TOP_PAD_PX.toFloat() + BG_PAD_V_PX + ascent

        var maxDrawnBottom = 64f
        for (i in 0 until lineCount) {
            val line = lines[i]
            val lineW = measureLineWidth(line, fontPx)
            val baselineY = if (metrics.alignTop) {
                firstTopBaseline + i * linePitch
            } else {
                val rowsFromBottom = (lineCount - 1) - i
                blockBottomY - descent - BG_PAD_V_PX - rowsFromBottom * linePitch
            }
            val startX = (width - lineW) * 0.5f

            if (drawBg && lineW > 1f) {
                bgRect.set(
                    (startX - BG_PAD_H_PX).coerceAtLeast(8f),
                    (baselineY - ascent - BG_PAD_V_PX).coerceAtLeast(4f),
                    (startX + lineW + BG_PAD_H_PX).coerceAtMost(width - 8f),
                    (baselineY + descent + BG_PAD_V_PX).coerceAtMost(height - 4f),
                )
                c.drawRoundRect(bgRect, BG_CORNER_RADIUS_PX, BG_CORNER_RADIUS_PX, bgPaint)
                if (bgRect.bottom > maxDrawnBottom) maxDrawnBottom = bgRect.bottom
            } else {
                val lineBot = (baselineY + descent + BG_PAD_V_PX).coerceAtMost(height - 4f)
                if (lineBot > maxDrawnBottom) maxDrawnBottom = lineBot
            }

            // Pass 1: Soft offset shadow (SRC_IN tinted)
            var x = startX
            for (sp in line.spans) {
                val tf = typefaceFor(sp.bold, sp.italic)
                shadowPaint.typeface = tf
                shadowPaint.textSize = fontPx
                shadowPaint.strokeWidth = strokePx * 0.9f
                c.drawText(sp.text, x + 1.2f, baselineY + 2.0f, shadowPaint)
                x += shadowPaint.measureText(sp.text)
            }

            // Pass 2: Crisp 0.06 em #0E0F12 85% outline (SRC_IN tinted)
            x = startX
            for (sp in line.spans) {
                val tf = typefaceFor(sp.bold, sp.italic)
                strokePaint.typeface = tf
                strokePaint.textSize = fontPx
                strokePaint.strokeWidth = strokePx
                c.drawText(sp.text, x, baselineY, strokePaint)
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
                c.drawText(sp.text, x, baselineY, fillPaint)
                x += fillPaint.measureText(sp.text)
            }
        }
        lastContentHeightFrac = if (metrics.alignTop) {
            ((maxDrawnBottom + 4f) / height.toFloat()).coerceIn(0.16f, 1.0f)
        } else {
            0.38f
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
        val bmp = bitmap
        val px = pixels
        val out = rgbaBuffer
        if (bmp == null || px == null || out == null || bmp.isRecycled) {
            return ByteBuffer.allocate(0)
        }
        bmp.getPixels(px, 0, width, 0, 0, width, height)
        out.clear()
        val total = width * height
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
        cropRowScratch = IntArray(0)
        val bmp = bitmap
        bitmap = null
        canvasRef = null
        pixels = null
        rgbaBuffer = null
        if (bmp != null && !bmp.isRecycled) bmp.recycle()
    }

    companion object {
        // Quest 3S Fresnel anti-glare warm-white default (~85% luminance to suppress God Rays)
        private const val DEFAULT_TEXT_COLOR_ARGB = 0xFFE8E4DC.toInt()
        private const val STROKE_COLOR_ARGB = 0xD90E0F12.toInt() // #0E0F12 85% (§6.11)
        private const val SHADOW_COLOR_ARGB = 0x990E0F12.toInt()
        private const val BG_PILL_COLOR_ARGB = SubtitleTextPanelLayout.BG_PILL_COLOR_ARGB
        private const val BG_BELOW_SOFT_COLOR_ARGB = SubtitleTextPanelLayout.BG_BELOW_SOFT_COLOR_ARGB
        private const val LINE_HEIGHT_RATIO = SubtitleTextPanelLayout.LINE_HEIGHT_RATIO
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
