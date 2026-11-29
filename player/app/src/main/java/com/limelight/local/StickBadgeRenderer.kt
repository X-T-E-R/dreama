package com.limelight.local

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Typeface
import com.limelight.binding.video.XrShared
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * G1: Allocation-free 256×256 renderer for the controller-attached stick badge shown while
 * holding trigger or grip on the picture in local playback.
 *
 * Uses the exact same dark surface colour/alpha, accent amber, limit tint, and font rasteriser
 * as [PaletteRenderer], and only redraws + uploads when its quantized visual signature changes.
 */
class StickBadgeRenderer(
    private val labelPushFar: String,
    private val labelPullNear: String,
    private val labelShrink: String,
    private val labelEnlarge: String,
) {
    private var bitmap: Bitmap? = Bitmap.createBitmap(TEX_SIZE, TEX_SIZE, Bitmap.Config.ARGB_8888)
    private var canvas: Canvas? = bitmap?.let { Canvas(it) }
    private val buffers: Array<ByteBuffer?> = arrayOf(
        ByteBuffer.allocateDirect(TEX_SIZE * TEX_SIZE * 4),
        ByteBuffer.allocateDirect(TEX_SIZE * TEX_SIZE * 4),
    )
    private var nextBufferIdx: Int = 0
    private var lastSignature: Int = SIGNATURE_UNSET

    // Preallocated paints & reusable geometry (strictly 0 per-frame allocations on render thread)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_BG
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = COLOR_RING
    }
    private val wellFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_WELL_FILL
    }
    private val wellStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = COLOR_WELL_STROKE_IDLE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TEXT
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_ARROW_IDLE
    }
    // A11: Uses the exact same font family and Paint rasteriser configuration as PaletteRenderer
    private val labelPaint = PaletteRenderer.createTextPaint(
        bold = true,
        textSizePx = 26f,
        align = Paint.Align.CENTER,
    ).apply {
        color = COLOR_TEXT
    }
    private val arrowPath = Path()
    private val unitDiscOut = FloatArray(2)

    fun resetCache() {
        lastSignature = SIGNATURE_UNSET
    }

    /**
     * Redraws only when the quantized stick deflection or 4-direction limit mask changes.
     * Returns the direct RGBA ByteBuffer to upload, or null when unchanged.
     */
    fun drawIfChanged(stickX: Float, stickY: Float, limitMask: Int): ByteBuffer? {
        val bmp = bitmap
        val c = canvas
        if (bmp == null || c == null || bmp.isRecycled) {
            return null
        }
        val sig = packSignature(stickX, stickY, limitMask)
        if (sig == lastSignature) {
            return null
        }
        lastSignature = sig
        render(c, stickX, stickY, limitMask)
        val buf = buffers[nextBufferIdx] ?: return null
        nextBufferIdx = nextBufferIdx xor 1
        buf.clear()
        bmp.copyPixelsToBuffer(buf)
        buf.rewind()
        return buf
    }

    fun release() {
        val bmp = bitmap
        bitmap = null
        canvas = null
        buffers[0] = null
        buffers[1] = null
        lastSignature = SIGNATURE_UNSET
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }

    private fun render(c: Canvas, stickX: Float, stickY: Float, limitMask: Int) {
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        // 1. Dark translucent round disc matching PaletteRenderer surface colour/alpha
        c.drawCircle(CENTER, CENTER, DISC_RADIUS, bgPaint)
        c.drawCircle(CENTER, CENTER, DISC_RADIUS - 1f, ringPaint)

        // 2. Active & limit flags
        val farActive = stickY > STICK_DEADZONE
        val nearActive = stickY < -STICK_DEADZONE
        val shrinkActive = stickX < -STICK_DEADZONE
        val enlargeActive = stickX > STICK_DEADZONE
        val anyActive = farActive || nearActive || shrinkActive || enlargeActive

        val farLimit = (limitMask and XrShared.STICK_BADGE_LIMIT_FAR) != 0
        val nearLimit = (limitMask and XrShared.STICK_BADGE_LIMIT_NEAR) != 0
        val shrinkLimit = (limitMask and XrShared.STICK_BADGE_LIMIT_SHRINK) != 0
        val enlargeLimit = (limitMask and XrShared.STICK_BADGE_LIMIT_ENLARGE) != 0

        // 3. Thumbstick socket & movable stick dot
        c.drawCircle(CENTER, CENTER, WELL_RADIUS, wellFillPaint)
        wellStrokePaint.color = if (anyActive) COLOR_AMBER else COLOR_WELL_STROKE_IDLE
        c.drawCircle(CENTER, CENTER, WELL_RADIUS, wellStrokePaint)

        clampToUnitDisc(stickX, stickY, unitDiscOut)
        val dotX = CENTER + unitDiscOut[0] * DOT_TRAVEL_RADIUS
        // Canvas Y increases downward, while stick +Y is push forward (up toward 推远)
        val dotY = CENTER - unitDiscOut[1] * DOT_TRAVEL_RADIUS
        dotPaint.color = if (anyActive) COLOR_AMBER else COLOR_TEXT
        c.drawCircle(dotX, dotY, DOT_RADIUS, dotPaint)

        // 4. Four small directional arrows around the thumbstick glyph
        drawArrowTop(c, resolveArrowColor(farActive, farLimit))
        drawArrowBottom(c, resolveArrowColor(nearActive, nearLimit))
        drawArrowLeft(c, resolveArrowColor(shrinkActive, shrinkLimit))
        drawArrowRight(c, resolveArrowColor(enlargeActive, enlargeLimit))

        // 5. Four directional labels from Android string resources
        val fm = labelPaint.fontMetrics
        val textCenterOffset = -(fm.ascent + fm.descent) * 0.5f

        labelPaint.color = resolveLabelColor(farActive, farLimit)
        c.drawText(labelPushFar, CENTER, LABEL_TOP_Y + textCenterOffset, labelPaint)

        labelPaint.color = resolveLabelColor(nearActive, nearLimit)
        c.drawText(labelPullNear, CENTER, LABEL_BOT_Y + textCenterOffset, labelPaint)

        labelPaint.color = resolveLabelColor(shrinkActive, shrinkLimit)
        c.drawText(labelShrink, LABEL_LEFT_X, CENTER + textCenterOffset, labelPaint)

        labelPaint.color = resolveLabelColor(enlargeActive, enlargeLimit)
        c.drawText(labelEnlarge, LABEL_RIGHT_X, CENTER + textCenterOffset, labelPaint)
    }

    private fun drawArrowTop(c: Canvas, color: Int) {
        arrowPaint.color = color
        arrowPath.reset()
        arrowPath.moveTo(CENTER, CENTER - ARROW_TIP_DIST)
        arrowPath.lineTo(CENTER - ARROW_HALF_W, CENTER - ARROW_BASE_DIST)
        arrowPath.lineTo(CENTER + ARROW_HALF_W, CENTER - ARROW_BASE_DIST)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)
    }

    private fun drawArrowBottom(c: Canvas, color: Int) {
        arrowPaint.color = color
        arrowPath.reset()
        arrowPath.moveTo(CENTER, CENTER + ARROW_TIP_DIST)
        arrowPath.lineTo(CENTER - ARROW_HALF_W, CENTER + ARROW_BASE_DIST)
        arrowPath.lineTo(CENTER + ARROW_HALF_W, CENTER + ARROW_BASE_DIST)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)
    }

    private fun drawArrowLeft(c: Canvas, color: Int) {
        arrowPaint.color = color
        arrowPath.reset()
        arrowPath.moveTo(CENTER - ARROW_TIP_DIST, CENTER)
        arrowPath.lineTo(CENTER - ARROW_BASE_DIST, CENTER - ARROW_HALF_W)
        arrowPath.lineTo(CENTER - ARROW_BASE_DIST, CENTER + ARROW_HALF_W)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)
    }

    private fun drawArrowRight(c: Canvas, color: Int) {
        arrowPaint.color = color
        arrowPath.reset()
        arrowPath.moveTo(CENTER + ARROW_TIP_DIST, CENTER)
        arrowPath.lineTo(CENTER + ARROW_BASE_DIST, CENTER - ARROW_HALF_W)
        arrowPath.lineTo(CENTER + ARROW_BASE_DIST, CENTER + ARROW_HALF_W)
        arrowPath.close()
        c.drawPath(arrowPath, arrowPaint)
    }

    /** Pure-JVM visual state snapshot for deterministic host unit tests. */
    data class VisualState(
        val dotNormX: Float,
        val dotNormY: Float,
        val farColor: Int,
        val nearColor: Int,
        val shrinkColor: Int,
        val enlargeColor: Int,
        val farActive: Boolean,
        val nearActive: Boolean,
        val shrinkActive: Boolean,
        val enlargeActive: Boolean,
        val farAtLimit: Boolean,
        val nearAtLimit: Boolean,
        val shrinkAtLimit: Boolean,
        val enlargeAtLimit: Boolean,
        val signature: Int,
    )

    companion object {
        const val TEX_SIZE: Int = XrShared.STICK_BADGE_TEX_SIZE
        const val STICK_DEADZONE: Float = 0.25f
        private const val QUANT_STEPS: Int = 20
        private const val SIGNATURE_UNSET: Int = Int.MIN_VALUE

        // Exact palette surface & accent palette tokens (matching PaletteRenderer.kt)
        const val COLOR_BG: Int = 0xF0121317.toInt()
        const val COLOR_RING: Int = 0x2EFFFFFF
        const val COLOR_WELL_FILL: Int = 0xFF1C1E24.toInt()
        const val COLOR_WELL_STROKE_IDLE: Int = 0x70A6A9B0
        const val COLOR_ARROW_IDLE: Int = 0x80A6A9B0.toInt()
        const val COLOR_AMBER: Int = 0xFFF0A957.toInt()
        const val COLOR_TEXT: Int = 0xFFECECEE.toInt()
        // Dimmed limit colour (coral/danger tint from PaletteRenderer at ~60% alpha)
        const val COLOR_LIMIT: Int = 0x99EE8577.toInt()

        private const val CENTER: Float = TEX_SIZE * 0.5f
        private const val DISC_RADIUS: Float = 122f
        private const val WELL_RADIUS: Float = 24f
        private const val DOT_RADIUS: Float = 9.5f
        private const val DOT_TRAVEL_RADIUS: Float = 12f
        private const val ARROW_BASE_DIST: Float = 36f
        private const val ARROW_TIP_DIST: Float = 48f
        private const val ARROW_HALF_W: Float = 7.5f
        private const val LABEL_TOP_Y: Float = 38f
        private const val LABEL_BOT_Y: Float = 218f
        private const val LABEL_LEFT_X: Float = 44f
        private const val LABEL_RIGHT_X: Float = 212f

        fun quantizeStick(v: Float): Int {
            val clamped = v.coerceIn(-1f, 1f)
            return if (abs(clamped) < 0.025f) 0 else (clamped * QUANT_STEPS).roundToInt()
        }

        fun clampToUnitDisc(x: Float, y: Float, out: FloatArray) {
            val cx = x.coerceIn(-1f, 1f)
            val cy = y.coerceIn(-1f, 1f)
            val len2 = cx * cx + cy * cy
            if (len2 > 1f) {
                val inv = 1f / sqrt(len2)
                out[0] = cx * inv
                out[1] = cy * inv
            } else {
                out[0] = cx
                out[1] = cy
            }
        }

        fun resolveLabelColor(active: Boolean, atLimit: Boolean): Int = when {
            atLimit -> COLOR_LIMIT
            active -> COLOR_AMBER
            else -> COLOR_TEXT
        }

        fun resolveArrowColor(active: Boolean, atLimit: Boolean): Int = when {
            atLimit -> COLOR_LIMIT
            active -> COLOR_AMBER
            else -> COLOR_ARROW_IDLE
        }

        /** Allocation-free packed Int signature for change-gated redraw detection. */
        fun packSignature(stickX: Float, stickY: Float, limitMask: Int): Int {
            val qx = quantizeStick(stickX) + QUANT_STEPS // 0..40
            val qy = quantizeStick(stickY) + QUANT_STEPS // 0..40
            val activeBits =
                (if (stickY > STICK_DEADZONE) 1 else 0) or
                    (if (stickY < -STICK_DEADZONE) 2 else 0) or
                    (if (stickX < -STICK_DEADZONE) 4 else 0) or
                    (if (stickX > STICK_DEADZONE) 8 else 0)
            val lim = limitMask and 0x0F
            return (qx and 0x3F) or
                ((qy and 0x3F) shl 6) or
                ((activeBits and 0x0F) shl 12) or
                ((lim and 0x0F) shl 16)
        }

        // A11: Shared font/rasteriser parameters mirrored directly from PaletteRenderer
        const val TEXT_PAINT_FLAGS: Int = PaletteRenderer.TEXT_PAINT_FLAGS
        const val TEXT_FONT_FAMILY_NAME: String = PaletteRenderer.TEXT_FONT_FAMILY_NAME
        const val TEXT_FONT_STYLE: Int = Typeface.BOLD

        fun evaluateState(stickX: Float, stickY: Float, limitMask: Int): VisualState {
            val disc = FloatArray(2)
            clampToUnitDisc(stickX, stickY, disc)
            val farAct = stickY > STICK_DEADZONE
            val nearAct = stickY < -STICK_DEADZONE
            val shrinkAct = stickX < -STICK_DEADZONE
            val enlargeAct = stickX > STICK_DEADZONE
            val farLim = (limitMask and XrShared.STICK_BADGE_LIMIT_FAR) != 0
            val nearLim = (limitMask and XrShared.STICK_BADGE_LIMIT_NEAR) != 0
            val shrinkLim = (limitMask and XrShared.STICK_BADGE_LIMIT_SHRINK) != 0
            val enlargeLim = (limitMask and XrShared.STICK_BADGE_LIMIT_ENLARGE) != 0
            return VisualState(
                dotNormX = disc[0],
                dotNormY = disc[1],
                farColor = resolveLabelColor(farAct, farLim),
                nearColor = resolveLabelColor(nearAct, nearLim),
                shrinkColor = resolveLabelColor(shrinkAct, shrinkLim),
                enlargeColor = resolveLabelColor(enlargeAct, enlargeLim),
                farActive = farAct,
                nearActive = nearAct,
                shrinkActive = shrinkAct,
                enlargeActive = enlargeAct,
                farAtLimit = farLim,
                nearAtLimit = nearLim,
                shrinkAtLimit = shrinkLim,
                enlargeAtLimit = enlargeLim,
                signature = packSignature(stickX, stickY, limitMask),
            )
        }
    }
}
