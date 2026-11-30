package com.limelight.local

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import com.limelight.binding.video.XrShared
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Connection quality tier rendered as the status dot on [HostSessionStrip] and Tab 3. */
enum class HostConnectionQuality {
    GOOD,
    FAIR,
    POOR,
}

/**
 * Compact session strip rendered into the palette's `dockSwapchain` (`DOCK_TEX_W x DOCK_TEX_H`,
 * `1024 x 240`, bottom `DOCK_GAP_H = 16 px` transparent seam) during Dreama Host Mac streaming.
 *
 * Replaces the file-playback transport dock (there is no timeline to seek on a live desktop)
 * with the Mac name, a live connection quality dot, a compact telemetry subtitle, and a
 * one-click 「断开」 pill styled to match [PaletteRenderer] and [TransportDock].
 *
 * Uses the exact same palette coordinate convention as [TransportDock]:
 * - Points on the strip arrive with `px in 0..1024`, `py in -240..0`
 * - [dockY] converts `py` into top-down strip coordinates `0..240`
 */
class HostSessionStrip(
    private val disconnectLabel: String = "断开",
) {
    private var bitmap: Bitmap? = Bitmap.createBitmap(TEX_W, TEX_H, Bitmap.Config.ARGB_8888)
    private var canvasRef: Canvas? = bitmap?.let { Canvas(it) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = PaletteRenderer.createTextPaint(bold = false, textSizePx = 30f, align = Paint.Align.LEFT)
    private val regular = PaletteRenderer.createRegularTypeface()
    private val bold = PaletteRenderer.createBoldTypeface()
    private val rect = RectF()
    private val buffers = arrayOf<ByteBuffer?>(
        ByteBuffer.allocateDirect(TEX_W * TEX_H * 4).order(ByteOrder.nativeOrder()),
        ByteBuffer.allocateDirect(TEX_W * TEX_H * 4).order(ByteOrder.nativeOrder()),
    )
    private var nextBuf = 0
    private var hasDrawn = false
    private var released = false
    private var lastSignature = 0L

    /** Forces a fresh render on the next [drawIfChanged] call. */
    fun invalidate() {
        hasDrawn = false
    }

    /**
     * Redraws only when visual inputs change; returns a direct RGBA8 buffer ready for
     * `XrRenderer.postDock(buf, false)`, or `null` if unchanged / released.
     */
    fun drawIfChanged(
        macName: String,
        subtitle: String,
        quality: HostConnectionQuality,
        hotDisconnect: Boolean,
        dimFallback: Boolean = false,
    ): ByteBuffer? {
        if (released || bitmap == null || canvasRef == null) return null
        val sig = computeSignature(macName, subtitle, quality, hotDisconnect, dimFallback)
        if (hasDrawn && sig == lastSignature) return null
        hasDrawn = true
        lastSignature = sig
        return drawNow(macName, subtitle, quality, hotDisconnect, dimFallback)
    }

    /** Draws unconditionally (useful for preview rendering and tests). */
    fun drawNow(
        macName: String,
        subtitle: String,
        quality: HostConnectionQuality,
        hotDisconnect: Boolean,
        dimFallback: Boolean = false,
    ): ByteBuffer? {
        val bmp = bitmap ?: return null
        val canvas = canvasRef ?: return null
        if (released || bmp.isRecycled) return null

        canvas.drawColor(0, android.graphics.PorterDuff.Mode.SRC)
        val saveCount = if (dimFallback) {
            rect.set(0f, 0f, TEX_W.toFloat(), TEX_H.toFloat())
            canvas.saveLayerAlpha(rect, 102)
        } else {
            canvas.save()
        }

        // Card shell matching TransportDock & PaletteRenderer (1024 x 224, 16 px clear seam at bottom)
        paint.style = Paint.Style.FILL
        paint.color = COLOR_BG
        rect.set(1f, 1f, TEX_W - 1f, CARD_H - 1f)
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, paint)

        stroke.strokeWidth = 2f
        stroke.color = COLOR_BORDER
        canvas.drawRoundRect(rect, CARD_RADIUS, CARD_RADIUS, stroke)

        // Connection quality dot + subtle outer halo
        val dotColor = qualityColor(quality)
        paint.style = Paint.Style.FILL
        paint.color = (dotColor and 0x00FFFFFF) or 0x38000000
        canvas.drawCircle(DOT_CX, DOT_CY, DOT_HALO_R, paint)
        paint.color = dotColor
        canvas.drawCircle(DOT_CX, DOT_CY, DOT_R, paint)

        // Mac name (top line)
        val maxTextW = BTN_X0 - TEXT_X - 28f
        val displayTitle = macName.ifBlank { "Mac" }
        textPaint.typeface = bold
        textPaint.textSize = 36f
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = COLOR_TEXT
        canvas.drawText(ellipsize(displayTitle, maxTextW), TEXT_X, TITLE_Y, textPaint)

        // Compact live telemetry subtitle (bottom line)
        if (subtitle.isNotBlank()) {
            textPaint.typeface = regular
            textPaint.textSize = 26f
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = if (quality == HostConnectionQuality.POOR) COLOR_AMBER else COLOR_TEXT2
            canvas.drawText(ellipsize(subtitle, maxTextW), TEXT_X, SUBTITLE_Y, textPaint)
        }

        // Right-side 「断开」 button pill
        paint.style = Paint.Style.FILL
        paint.color = if (hotDisconnect) COLOR_DANGER else COLOR_DANGER_BG
        rect.set(BTN_X0, BTN_Y0, BTN_X1, BTN_Y1)
        canvas.drawRoundRect(rect, BTN_RADIUS, BTN_RADIUS, paint)

        if (!hotDisconnect) {
            stroke.strokeWidth = 2f
            stroke.color = COLOR_DANGER_BORDER
            canvas.drawRoundRect(rect, BTN_RADIUS, BTN_RADIUS, stroke)
        }

        val btnFg = if (hotDisconnect) COLOR_ON_AMBER else COLOR_DANGER
        val btnCy = (BTN_Y0 + BTN_Y1) * 0.5f
        textPaint.typeface = bold
        textPaint.textSize = 30f
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.color = btnFg
        val labelW = textPaint.measureText(disconnectLabel)
        val iconD = 26f
        val iconGap = 14f
        val groupW = iconD + iconGap + labelW
        val groupX0 = (BTN_X0 + BTN_X1 - groupW) * 0.5f
        val iconCx = groupX0 + iconD * 0.5f
        drawPowerIcon(canvas, iconCx, btnCy, btnFg)
        canvas.drawText(disconnectLabel, groupX0 + iconD + iconGap, btnCy + 11f, textPaint)

        canvas.restoreToCount(saveCount)

        val buf = buffers[nextBuf] ?: return null
        nextBuf = (nextBuf + 1) % buffers.size
        buf.rewind()
        bmp.copyPixelsToBuffer(buf)
        buf.rewind()
        return buf
    }

    private fun drawPowerIcon(canvas: Canvas, cx: Float, cy: Float, color: Int) {
        stroke.strokeWidth = 3.5f
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.color = color
        val r = 13f
        rect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, -55f, 290f, false, stroke)
        canvas.drawLine(cx, cy - r - 3f, cx, cy - 1f, stroke)
    }

    private fun ellipsize(text: String, maxWidth: Float): String {
        if (textPaint.measureText(text) <= maxWidth) return text
        var count = textPaint.breakText(text, true, maxWidth - 24f, null)
        if (count in 1 until text.length && Character.isLowSurrogate(text[count]) &&
            Character.isHighSurrogate(text[count - 1])
        ) {
            count--
        }
        return if (count > 0 && count < text.length) text.substring(0, count) + "…" else text
    }

    private fun computeSignature(
        macName: String,
        subtitle: String,
        quality: HostConnectionQuality,
        hotDisconnect: Boolean,
        dimFallback: Boolean,
    ): Long {
        var h = -3750763034362895579L
        fun mix(v: Long) { h = (h xor v) * 1099511628211L }
        mix(macName.hashCode().toLong())
        mix(subtitle.hashCode().toLong())
        mix(quality.ordinal.toLong())
        mix(if (hotDisconnect) 1L else 0L)
        mix(if (dimFallback) 1L else 0L)
        mix(disconnectLabel.hashCode().toLong())
        return h
    }

    /** Releases bitmap and staging buffers on teardown. */
    fun release() {
        released = true
        hasDrawn = false
        val bmp = bitmap
        bitmap = null
        canvasRef = null
        for (i in buffers.indices) {
            buffers[i] = null
        }
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }

    companion object {
        const val TEX_W = XrShared.DOCK_TEX_W
        const val TEX_H = XrShared.DOCK_TEX_H
        const val CARD_H = XrShared.DOCK_TEX_H - XrShared.DOCK_GAP_H

        const val BTN_X0 = 768f
        const val BTN_Y0 = 60f
        const val BTN_X1 = 988f
        const val BTN_Y1 = 164f
        private const val BTN_PAD = 10f
        private const val BTN_RADIUS = 26f

        private const val DOT_CX = 56f
        private const val DOT_CY = 82f
        private const val DOT_R = 11f
        private const val DOT_HALO_R = 20f
        private const val TEXT_X = 88f
        private const val TITLE_Y = 94f
        private const val SUBTITLE_Y = 152f

        private const val CARD_RADIUS = 48f
        private const val COLOR_BG = 0xF0121317.toInt()
        private const val COLOR_BORDER = 0x1AFFFFFF
        private const val COLOR_TEXT = 0xFFECECEE.toInt()
        private const val COLOR_TEXT2 = 0xFFA6A9B0.toInt()
        private const val COLOR_AMBER = 0xFFF0A957.toInt()
        private const val COLOR_ON_AMBER = 0xFF0E0F12.toInt()
        private const val COLOR_DANGER = 0xFFEE8577.toInt()
        private const val COLOR_DANGER_BG = 0x24EE8577
        private const val COLOR_DANGER_BORDER = 0x55EE8577
        const val COLOR_QUALITY_GOOD = 0xFF5AD08E.toInt()
        const val COLOR_QUALITY_FAIR = 0xFFF0A957.toInt()
        const val COLOR_QUALITY_POOR = 0xFFEE6B62.toInt()

        @JvmStatic
        fun qualityColor(quality: HostConnectionQuality): Int = when (quality) {
            HostConnectionQuality.GOOD -> COLOR_QUALITY_GOOD
            HostConnectionQuality.FAIR -> COLOR_QUALITY_FAIR
            HostConnectionQuality.POOR -> COLOR_QUALITY_POOR
        }

        /** Classifies live link quality from connection state, latency (ms), and loss (%). */
        @JvmStatic
        fun classifyQuality(
            connected: Boolean,
            reconnecting: Boolean,
            latencyMs: Double?,
            lossPct: Double,
        ): HostConnectionQuality {
            if (!connected || reconnecting) return HostConnectionQuality.POOR
            if (lossPct >= 3.0) return HostConnectionQuality.POOR
            if (latencyMs != null && latencyMs >= 60.0) return HostConnectionQuality.POOR
            if (lossPct >= 0.5) return HostConnectionQuality.FAIR
            if (latencyMs != null && latencyMs >= 25.0) return HostConnectionQuality.FAIR
            return HostConnectionQuality.GOOD
        }

        /** Whether a palette-space point `(px, py)` lands on the session strip above the palette. */
        @JvmStatic
        fun isPalettePoint(px: Float, py: Float): Boolean =
            px >= 0f && px <= TEX_W && py < 0f && py >= -TEX_H

        /** Converts a palette-space `py` (`-TEX_H..0`) into top-down strip coordinates (`0..TEX_H`). */
        @JvmStatic
        fun dockY(py: Float): Float = py + TEX_H

        /** Whether a strip point `(x, y)` hits the 「断开」 button pill. */
        @JvmStatic
        fun onDisconnect(x: Float, y: Float): Boolean =
            !x.isNaN() && !y.isNaN() &&
                x >= BTN_X0 - BTN_PAD && x <= BTN_X1 + BTN_PAD &&
                y >= BTN_Y0 - BTN_PAD && y <= BTN_Y1 + BTN_PAD
    }
}
