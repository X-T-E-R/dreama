package com.limelight.local.danmaku

import com.limelight.binding.video.XrShared
import com.limelight.local.DanmakuArea
import com.limelight.local.DanmakuBlockFlags
import com.limelight.local.DanmakuSpeed
import com.limelight.local.DepthLayerLevel
import com.limelight.local.GlobalPaletteSettings
import com.limelight.local.StereoSourceFormat
import com.limelight.local.TextSizeTier
import com.limelight.local.plugin.DanmakuMode
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Density presets from ux-spec.md §6.10. */
enum class DanmakuDensity(val maxOnScreen: Int, val tailGapChars: Float) {
    SPARSE(maxOnScreen = 20, tailGapChars = 4.0f),
    MEDIUM(maxOnScreen = 40, tailGapChars = 2.0f),
    DENSE(maxOnScreen = 80, tailGapChars = 1.0f);

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): DanmakuDensity =
            entries.getOrElse(ord) { MEDIUM }
    }
}

/** Curvature mode for danmaku (and G3 subtitle) overlay layers per ux-spec.md §6.12. */
enum class DanmakuCurvatureMode(val nativeCode: Int) {
    FOLLOW_SCREEN(XrShared.OVERLAY_CURVE_FOLLOW),
    FLAT(XrShared.OVERLAY_CURVE_FLAT),
    CUSTOM(XrShared.OVERLAY_CURVE_CUSTOM);

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): DanmakuCurvatureMode =
            entries.getOrElse(ord) { FOLLOW_SCREEN }
    }
}

/** Danmaku zone placement per ux-spec.md §6.13 + surround band (matches XrShared.DANMAKU_POS_*). */
enum class DanmakuPosition(val nativeCode: Int) {
    CROSS(XrShared.DANMAKU_POS_CROSS),
    ABOVE(XrShared.DANMAKU_POS_ABOVE),
    BELOW(XrShared.DANMAKU_POS_BELOW),
    INSIDE(XrShared.DANMAKU_POS_INSIDE),
    SURROUND(XrShared.DANMAKU_POS_SURROUND);

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): DanmakuPosition =
            entries.getOrElse(ord) { ABOVE }

        @JvmStatic
        fun fromNativeCode(code: Int): DanmakuPosition =
            entries.firstOrNull { it.nativeCode == code } ?: ABOVE
    }
}

/** Off-picture dark backing mode per ux-spec.md §6.13 (matches XrShared.DANMAKU_BACKING_*). */
enum class DanmakuBackingMode(val nativeCode: Int) {
    AUTO(XrShared.DANMAKU_BACKING_AUTO),
    OFF(XrShared.DANMAKU_BACKING_OFF),
    ON(XrShared.DANMAKU_BACKING_ON);

    companion object {
        @JvmStatic
        fun fromOrdinal(ord: Int): DanmakuBackingMode =
            entries.getOrElse(ord) { AUTO }
    }
}

/** Stereoscopic depth band per ux-spec.md §6.10 & §6.13 (tracks cycle FAR, MID, NEAR, MID). */
enum class DanmakuLayerBand(val nativeCode: Int) {
    FAR(XrShared.DANMAKU_LAYER_FAR),
    MID(XrShared.DANMAKU_LAYER_MID),
    NEAR(XrShared.DANMAKU_LAYER_NEAR);

    /** Per-band visual text scale (§6.13: far 0.92, mid 1.00, near 1.08). */
    fun fontScale(): Float = when (this) {
        FAR -> 0.92f
        MID -> 1.00f
        NEAR -> 1.08f
    }

    /** Per-band angular speed multiplier (§6.13: far 0.9, mid 1.0, near 1.1). */
    fun speedScale(): Float = when (this) {
        FAR -> 0.9f
        MID -> 1.0f
        NEAR -> 1.1f
    }

    companion object {
        private val TRACK_CYCLE = arrayOf(FAR, MID, NEAR, MID)

        @JvmStatic
        fun forScrollTrack(trackIndex: Int): DanmakuLayerBand =
            TRACK_CYCLE[Math.floorMod(trackIndex, TRACK_CYCLE.size)]
    }
}

/** Resolved danmaku zone geometry mirroring `OverlayDanmakuZoneLayout` in `xr_overlay.c` bit-for-bit. */
data class DanmakuZoneLayout(
    val effectivePos: DanmakuPosition,
    val widthDeg: Float,
    val overhangDeg: Float,
    val minWidthDeg: Float,
    val maxWidthDeg: Float,
    val topElevDeg: Float,
    val botElevDeg: Float,
    val heightDeg: Float,
    val gapDeg: Float,
    val rows: Int,
    val trackCount: Int,
    val featherDeg: Float,
    val isViewerCylinder: Boolean,
    val clampMask: Int,
    val picOverlapTopFrac: Float,
    val picOverlapBotFrac: Float,
    val texW: Int,
    val texH: Int,
    val texMarginV: Float = 0.0f,
    val surroundManual: Boolean = false,
    val surroundAzOffsetDeg: Float = 0.0f,
    val surroundRadiusM: Float = DanmakuDepthMath.SURROUND_RADIUS_MAX_M,
) {
    val texelsPerDeg: Float
        get() = if (widthDeg > 1.0f) texW.toFloat() / widthDeg else 40.0f
}

/**
 * Snapshot of native `xr_danmaku.c`'s resolved `OverlayDanmakuZoneLayout` plus the request tag
 * it was resolved for. Read across JNI so Kotlin (`DanmakuEngine` + `PaletteController`) shares
 * native's single-source-of-truth row count, zone height, and texture size across curved, tilted,
 * and rolled screens, subtitle/control-bar stacks, and live direct drag.
 */
data class NativeDanmakuResolvedLayout(
    val layout: DanmakuZoneLayout,
    val liveDrag: Boolean,
    val reqPos: DanmakuPosition,
    val reqArea: DanmakuArea,
    val reqRows: Int,
    val reqFontDeg: Float,
    val reqOverhangDeg: Float,
    val reqGapDeg: Float,
    val reqSurroundManual: Boolean,
    /**
     * Native's latched near-screen state (overlaySurroundNearStep, from where the screen was put
     * and never the head's distance): what an automatic SURROUND request falls back on. Kotlin
     * takes it from here rather than reading its own distance, so the two cannot disagree.
     */
    val screenNear: Boolean = false,
) {
    fun matchesRequest(
        pos: DanmakuPosition,
        area: DanmakuArea,
        rows: Int,
        fontDeg: Float,
        overhangDeg: Float,
        gapDeg: Float,
        surroundManual: Boolean,
    ): Boolean {
        if (reqPos != pos) return false
        if (abs(reqFontDeg - fontDeg) > 0.02f) return false
        return when (pos) {
            DanmakuPosition.SURROUND ->
                reqRows == rows && reqSurroundManual == surroundManual
            DanmakuPosition.ABOVE, DanmakuPosition.BELOW ->
                reqRows == rows
                    && abs(reqOverhangDeg - overhangDeg) <= 0.1f
                    && abs(reqGapDeg - gapDeg) <= 0.1f
            DanmakuPosition.CROSS ->
                reqArea == area && abs(reqOverhangDeg - overhangDeg) <= 0.1f
            DanmakuPosition.INSIDE ->
                reqArea == area
        }
    }

    fun matches(settings: DanmakuSettings): Boolean = matchesRequest(
        pos = settings.position,
        area = settings.area,
        rows = settings.rows,
        fontDeg = settings.fontAngularDeg(),
        overhangDeg = settings.overhangDeg,
        gapDeg = settings.gapDeg,
        surroundManual = settings.surroundManual,
    )

    companion object {
        const val NATIVE_FLOAT_COUNT = 31

        @JvmStatic
        fun fromNativeArray(buf: FloatArray): NativeDanmakuResolvedLayout? {
            if (buf.size < NATIVE_FLOAT_COUNT) return null
            val effPos = DanmakuPosition.fromNativeCode(buf[0].roundToInt())
            val reqPos = DanmakuPosition.fromNativeCode(buf[23].roundToInt())
            val reqArea = DanmakuArea.fromOrdinal(buf[24].roundToInt())
            val layout = DanmakuZoneLayout(
                effectivePos = effPos,
                rows = buf[1].roundToInt().coerceAtLeast(1),
                trackCount = buf[2].roundToInt().coerceAtLeast(1),
                widthDeg = buf[3],
                overhangDeg = buf[4],
                minWidthDeg = buf[5],
                maxWidthDeg = buf[6],
                topElevDeg = buf[7],
                botElevDeg = buf[8],
                heightDeg = buf[9],
                gapDeg = buf[10],
                featherDeg = buf[11],
                isViewerCylinder = buf[12] >= 0.5f,
                clampMask = buf[13].roundToInt(),
                picOverlapTopFrac = buf[14],
                picOverlapBotFrac = buf[15],
                texW = buf[16].roundToInt().coerceIn(64, XrShared.DANMAKU_TEX_W),
                texH = buf[17].roundToInt().coerceIn(64, XrShared.DANMAKU_TEX_H),
                texMarginV = buf[18],
                surroundManual = buf[19] >= 0.5f,
                surroundAzOffsetDeg = buf[20],
                surroundRadiusM = buf[21],
            )
            return NativeDanmakuResolvedLayout(
                layout = layout,
                liveDrag = buf[22] >= 0.5f,
                reqPos = reqPos,
                reqArea = reqArea,
                reqRows = buf[25].roundToInt().coerceIn(1, 5),
                reqFontDeg = buf[26],
                reqOverhangDeg = buf[27],
                reqGapDeg = buf[28],
                reqSurroundManual = buf[29] >= 0.5f,
                screenNear = buf[30] >= 0.5f,
            )
        }
    }
}

/** Unified danmaku & depth-float settings consumed by [DanmakuEngine] and native GPU compositor. */
data class DanmakuSettings(
    val on: Boolean = true,
    val area: DanmakuArea = DanmakuArea.HALF,
    val opacityPct: Int = 80,
    val sizeTier: TextSizeTier = TextSizeTier.MEDIUM,
    val speed: DanmakuSpeed = DanmakuSpeed.NORMAL,
    val blockMask: Int = 0,
    val density: DanmakuDensity = DanmakuDensity.MEDIUM,
    val mergeDuplicates: Boolean = true,
    val curvatureMode: DanmakuCurvatureMode = DanmakuCurvatureMode.FOLLOW_SCREEN,
    val customCurvaturePct: Int = 0,
    val floatAuto: Boolean = true,
    val floatAutoOffsetSteps: Int = 0,
    val floatFixedSteps: Int = 0,
    val depthLayer: DepthLayerLevel = DepthLayerLevel.OFF,
    val floatPct: Int = DEFAULT_FLOAT_PCT,
    val position: DanmakuPosition = DanmakuPosition.ABOVE,
    val overhangDeg: Float = DEFAULT_STRIP_OVERHANG_DEG,
    val gapDeg: Float = DEFAULT_STRIP_GAP_DEG,
    val rows: Int = DEFAULT_STRIP_ROWS,
    val backingMode: DanmakuBackingMode = DanmakuBackingMode.AUTO,
    val shadowOn: Boolean = false,
    val debugLiftInsideCap: Boolean = false,
    val surroundManual: Boolean = false,
    val surroundAzOffsetDeg: Float = 0.0f,
    val surroundElevDeg: Float = DanmakuDepthMath.SURROUND_DEFAULT_CENTER_DEG,
    val surroundRadiusM: Float = DanmakuDepthMath.SURROUND_RADIUS_MAX_M,
) {
    fun fontAngularDeg(): Float = when (sizeTier) {
        TextSizeTier.SMALL -> FONT_DEG_SMALL
        TextSizeTier.MEDIUM -> FONT_DEG_MEDIUM
        TextSizeTier.LARGE -> FONT_DEG_LARGE
    }

    fun transitDurationSec(): Float = when (speed) {
        DanmakuSpeed.SLOW -> 10.0f
        DanmakuSpeed.NORMAL -> 8.0f
        DanmakuSpeed.FAST -> 6.0f
    }

    /** §6.13 symmetric layer spread percentage `s` (0 / 5 / 10 / 15%). */
    fun spreadPct(): Float = when (depthLayer) {
        DepthLayerLevel.OFF -> 0.0f
        DepthLayerLevel.SHALLOW -> 5.0f
        DepthLayerLevel.MEDIUM -> 10.0f
        DepthLayerLevel.DEEP -> 15.0f
    }

    /** Legacy disparity spread helper kept for callers referencing §6.10 units. */
    fun layerSpreadDeg(): Float = when (depthLayer) {
        DepthLayerLevel.OFF -> 0.0f
        DepthLayerLevel.SHALLOW -> 0.15f
        DepthLayerLevel.MEDIUM -> 0.30f
        DepthLayerLevel.DEEP -> 0.45f
    }

    fun isBlocked(mode: DanmakuMode, colorRgb: Int): Boolean {
        if ((blockMask and DanmakuBlockFlags.SCROLL) != 0 && mode == DanmakuMode.SCROLL) return true
        if ((blockMask and DanmakuBlockFlags.TOP) != 0 && mode == DanmakuMode.TOP) return true
        if ((blockMask and DanmakuBlockFlags.BOTTOM) != 0 && mode == DanmakuMode.BOTTOM) return true
        if ((blockMask and DanmakuBlockFlags.COLOR) != 0 && (colorRgb and 0xFFFFFF) != 0xFFFFFF) return true
        return false
    }

    companion object {
        const val FONT_DEG_SMALL = 1.2f
        const val FONT_DEG_MEDIUM = 1.4f
        const val FONT_DEG_LARGE = 1.7f
        const val DEFAULT_FLOAT_PCT = 35
        const val DEFAULT_CROSS_OVERHANG_DEG = 10.0f
        const val DEFAULT_STRIP_OVERHANG_DEG = 10.0f
        const val DEFAULT_STRIP_GAP_DEG = 1.0f
        const val DEFAULT_STRIP_ROWS = 3

        @JvmStatic
        fun fromGlobalPalette(g: GlobalPaletteSettings): DanmakuSettings = DanmakuSettings(
            on = g.danmakuOn,
            area = g.danmakuArea,
            opacityPct = g.danmakuOpacityPct.coerceIn(20, 100),
            sizeTier = g.danmakuSize,
            speed = g.danmakuSpeed,
            blockMask = g.danmakuBlockMask,
            density = g.danmakuDensity,
            mergeDuplicates = g.danmakuMergeDuplicates,
            curvatureMode = g.danmakuCurvatureMode,
            customCurvaturePct = g.danmakuCustomCurvaturePct,
            floatAuto = g.floatAuto,
            floatAutoOffsetSteps = g.floatAutoOffsetSteps,
            floatFixedSteps = g.floatFixedSteps,
            depthLayer = g.depthLayer,
            floatPct = g.floatPct.coerceIn(0, 50),
            position = g.danmakuPosition,
            overhangDeg = g.activeDanmakuOverhangDeg(),
            gapDeg = g.activeDanmakuGapDeg(),
            rows = g.activeDanmakuRows(),
            backingMode = g.danmakuBackingMode,
            shadowOn = g.danmakuShadowOn,
            debugLiftInsideCap = g.debugLiftInsideCap,
            surroundManual = g.dmSurroundManual,
            surroundAzOffsetDeg = g.dmSurroundAzOffsetDeg,
            surroundElevDeg = g.dmSurroundElevDeg,
            surroundRadiusM = g.dmSurroundRadiusM,
        )
    }
}

/** Normalized raw danmaku event ingested from a plugin window or local/WebDAV XML file. */
data class DanmakuRawItem(
    val id: Long,
    val timeMs: Long,
    val text: String,
    val colorRgb: Int = 0xFFFFFF,
    val mode: DanmakuMode = DanmakuMode.SCROLL,
    val repeatCount: Int = 1,
    val windowIndex: Int = -1,
) {
    val displayText: String
        get() = if (repeatCount >= 3) "$text ×$repeatCount" else text
}

/** Monotonic real-time clock abstraction for deterministic virtual-clock tests. */
fun interface DanmakuClock {
    fun nowRealMs(): Long
}

/** Measures angular width of a danmaku string in degrees at [fontDeg]. */
fun interface DanmakuTextMeasurer {
    fun measureWidthDeg(text: String, fontDeg: Float): Float
}

/** Deterministic heuristic measurer for JVM unit tests (CJK ~1.0 em, ASCII ~0.58 em, +padding). */
object HeuristicDanmakuMeasurer : DanmakuTextMeasurer {
    override fun measureWidthDeg(text: String, fontDeg: Float): Float {
        var em = 0.0f
        for (ch in text) {
            em += when {
                ch.code <= 0x7F -> 0.58f
                else -> 1.0f
            }
        }
        return (em + 0.35f) * fontDeg
    }
}

/**
 * Allocated rectangle inside the 2048x2048 premultiplied GL_RGBA8 danmaku atlas.
 * - [slotIndex] in `[0, DANMAKU_MAX_SLOTS)` and monotonic [generation] (`>= 1`) gate GPU rendering
 *   so an instance NEVER renders stale text or un-uploaded pixels when regions are reused.
 * - UV coordinates inset by 0.5 texel on all four sides so bilinear filtering never bleeds from
 *   neighboring slots or residual pixels below shorter patches.
 */
data class DanmakuAtlasSlot(
    val slotId: Int,
    val slotIndex: Int,
    val generation: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val shelfIndex: Int,
) {
    val u0: Float get() = (x + 0.5f) / XrShared.DANMAKU_ATLAS_W.toFloat()
    val v0: Float get() = (y + 0.5f) / XrShared.DANMAKU_ATLAS_H.toFloat()
    val du: Float get() = max(1.0f, width - 1.0f) / XrShared.DANMAKU_ATLAS_W.toFloat()
    val dv: Float get() = max(1.0f, height - 1.0f) / XrShared.DANMAKU_ATLAS_H.toFloat()
}

/** Live placed danmaku item currently visible on screen (or moving preview). */
data class ActiveDanmakuItem(
    val runtimeId: Long,
    val displayText: String,
    val colorRgb: Int,
    val mode: DanmakuMode,
    val trackIndex: Int,
    val layerBand: DanmakuLayerBand,
    var fixedPhiDeg: Float,
    val spawnRealMs: Long,
    val durationRealMs: Long,
    val fadeMs: Long,
    val xStartNorm: Float,
    val velNormPerSec: Float,
    val yNormInArea: Float,
    val wNorm: Float,
    val hNormInArea: Float,
    val widthDeg: Float,
    val isPreview: Boolean = false,
    var atlasSlot: DanmakuAtlasSlot? = null,
    var rasterized: Boolean = false,
) {
    fun xNormAt(nowRealMs: Long): Float {
        val elapsedSec = max(0L, nowRealMs - spawnRealMs) / 1000.0f
        return xStartNorm + velNormPerSec * elapsedSec
    }

    fun tailNormAt(nowRealMs: Long): Float = xNormAt(nowRealMs) + wNorm

    fun isExpiredAt(nowRealMs: Long): Boolean =
        durationRealMs > 0L && (nowRealMs - spawnRealMs) >= durationRealMs
}

/** Computed Far / Mid / Near depths & disparities mirroring native `xr_overlay.c` §6.13 exactly. */
data class DanmakuDepthBands(
    val farPhiDeg: Float,
    val midPhiDeg: Float,
    val nearPhiDeg: Float,
    val farDistM: Float,
    val midDistM: Float,
    val nearDistM: Float,
    val maxPhiDeg: Float,
    val farPct: Float = 0.0f,
    val midPct: Float = 0.0f,
    val nearPct: Float = 0.0f,
    val appliedSpreadPct: Float = 0.0f,
    val maxFloatPct: Float = 0.0f,
    val clampedByDist: Boolean = false,
    val clampedByInside: Boolean = false,
) {
    fun phiFor(band: DanmakuLayerBand): Float = when (band) {
        DanmakuLayerBand.FAR -> farPhiDeg
        DanmakuLayerBand.MID -> midPhiDeg
        DanmakuLayerBand.NEAR -> nearPhiDeg
    }
}

/** Pure-Kotlin mirror of `xr_overlay.c` §6.13 percentage depth model, 3-step clamp, and zone solver. */
object DanmakuDepthMath {
    const val IPD_M = 0.063f
    const val MAX_NEAR_PHI_DEG = 1.5f
    const val MIN_EYE_DIST_M = 1.50f
    const val NATIVE_3D_CONTENT_PHI_DEG = 0.25f
    const val AUTO_MARGIN_PHI_DEG = 0.15f
    const val FLOAT_STEP_DEG = 0.05f
    const val FLOAT_PCT_MAX = 50.0f
    const val INSIDE_MAX_FLOAT_PCT = 10.0f
    const val INSIDE_MAX_SPREAD_PCT = 5.0f

    const val CROSS_MIN_OVERHANG_DEG = 4.0f
    const val CROSS_MAX_OVERHANG_DEG = 25.0f
    const val STRIP_MIN_OVERHANG_DEG = 4.0f
    const val ZONE_MAX_WIDTH_DEG = 100.0f
    const val ZONE_NO_CYL_MAX_WIDTH_DEG = 60.0f
    const val ZONE_CYL_THRESHOLD_DEG = 10.0f
    const val STRIP_MIN_GAP_DEG = 1.0f
    const val ABOVE_MIN_GAP_DEG = STRIP_MIN_GAP_DEG
    const val BELOW_MIN_GAP_DEG = STRIP_MIN_GAP_DEG
    const val STRIP_MAX_GAP_DEG = 6.0f
    const val ABOVE_MAX_TOP_DEG = 55.0f
    const val BELOW_MIN_BOT_DEG = -50.0f
    const val CROSS_MAX_TOP_DEG = 18.0f
    const val SUBTITLE_SAFE_DEG = 6.5f
    const val STRIP_PAD_DEG = 0.5f
    const val ZONE_TEX_MARGIN_DEG = 2.0f
    const val CROSS_FEATHER_DEG = 4.0f
    const val INSIDE_FEATHER_DEG = 1.5f
    const val SURROUND_FEATHER_DEG = 12.0f
    const val SURROUND_SPAN_DEG = 150.0f
    const val SURROUND_RADIUS_MAX_M = 1.8f
    const val SURROUND_RADIUS_MIN_M = 0.8f
    const val SURROUND_DRAG_MIN_RADIUS_M = 0.8f
    const val SURROUND_DRAG_MAX_RADIUS_M = 6.0f
    const val SURROUND_DRAG_MIN_ELEV_DEG = -70.0f
    const val SURROUND_DRAG_MAX_ELEV_DEG = 70.0f
    const val SURROUND_SCREEN_MARGIN_M = 0.4f
    /** Mirrors native `OVERLAY_SURROUND_NEAR_SCREEN_M`: nearer screens show automatic SURROUND as the ABOVE strip. */
    const val SURROUND_NEAR_SCREEN_M = SURROUND_RADIUS_MIN_M + SURROUND_SCREEN_MARGIN_M
    /** Mirrors native `OVERLAY_SURROUND_NEAR_ENTER_M`: the latch takes the strip only nearer than this. */
    const val SURROUND_NEAR_ENTER_M = 1.10f
    const val SURROUND_DEFAULT_CENTER_DEG = -28.0f
    const val SURROUND_MIN_CENTER_DEG = -50.0f
    const val SURROUND_SCREEN_CLEARANCE_DEG = 4.0f
    const val SURROUND_STACK_CLEARANCE_DEG = 2.0f
    /** Mirrors native `OVERLAY_SURROUND_AUTO_GAZE_MARGIN_DEG`: auto clearance holds for head yaw within +-10 deg. */
    const val SURROUND_AUTO_GAZE_MARGIN_DEG = 10.0f
    const val STRIP_SIDE_HYST_DEG = 2.0f
    const val SCREEN_CURVE_EPS = 0.005f
    private const val CYLINDER_MAX_ANGLE = (2.0 * PI - 0.01).toFloat()

    @JvmStatic
    fun screenCurvatureRadius(distM: Float, curve: Float): Float {
        if (curve <= SCREEN_CURVE_EPS) return 0.0f
        val c = curve.coerceIn(SCREEN_CURVE_EPS, 1.0f)
        val d = if (distM > 0.05f) distM else 0.05f
        return d / c
    }

    @JvmStatic
    fun screenCurvedArcWidth(fovDeg: Float, distM: Float, curve: Float): Float {
        val fov = fovDeg.coerceIn(1.0f, 170.0f)
        val d = if (distM > 0.05f) distM else 0.05f
        if (curve <= SCREEN_CURVE_EPS) {
            return (2.0 * d * tan(fov * PI / 360.0)).toFloat()
        }
        val c = curve.coerceIn(SCREEN_CURVE_EPS, 1.0f)
        val r = d / c
        val alpha = fov * PI / 360.0
        val sinA = sin(alpha)
        val cosA = cos(alpha)
        val k = 1.0 - c
        val disc = max(0.0, 1.0 - k * k * sinA * sinA)
        val sOverR = sqrt(disc) - k * cosA
        val beta = atan2(sOverR * sinA, k + sOverR * cosA)
        return (2.0 * r * beta).toFloat()
    }

    private fun cylinderAngle(width: Float, radius: Float): Float {
        if (radius <= 1e-6f) return CYLINDER_MAX_ANGLE
        return min(width / radius, CYLINDER_MAX_ANGLE)
    }

    private fun cylinderFit(width: Float, radius: Float): Float {
        if (width <= 0.0f || radius * CYLINDER_MAX_ANGLE >= width) return 1.0f
        return (radius * CYLINDER_MAX_ANGLE) / width
    }

    @JvmStatic
    fun wrapAngleDeg180(deg: Float): Float {
        var a = deg
        while (a > 180.0f) a -= 360.0f
        while (a <= -180.0f) a += 360.0f
        return a
    }

    @JvmStatic
    fun surroundRadiusM(screenDistM: Float): Float {
        val d = if (screenDistM > 0.0f) screenDistM else 3.0f
        return (d - SURROUND_SCREEN_MARGIN_M).coerceIn(SURROUND_RADIUS_MIN_M, SURROUND_RADIUS_MAX_M)
    }

    /**
     * Mirrors native `overlaySurroundAutoTooNear`: an automatic band keeps at least
     * [SURROUND_RADIUS_MIN_M], so in front of a screen nearer than [SURROUND_NEAR_SCREEN_M] it would sit
     * less than [SURROUND_SCREEN_MARGIN_M] in front of the picture (behind it below 0.8 m).
     */
    @JvmStatic
    fun surroundAutoTooNear(screenDistM: Float): Boolean {
        val d = if (screenDistM > 0.0f) screenDistM else 3.0f
        return d < SURROUND_NEAR_SCREEN_M - 1e-4f
    }

    /**
     * Where native's near-screen latch (`overlaySurroundNearStep`) starts, for Kotlin's layout
     * until native publishes its own: the state saved with the placement ([saved], what native
     * restores it in), else (none saved) on the band's side unless nearer than
     * [SURROUND_NEAR_ENTER_M], as the unseeded latch starts.
     */
    @JvmStatic
    fun surroundNearStart(saved: Boolean?, screenDistM: Float): Boolean {
        if (saved != null) return saved
        val d = if (screenDistM.isFinite() && screenDistM > 0.0f) screenDistM else 3.0f
        return d < SURROUND_NEAR_ENTER_M
    }

    /**
     * The position the zone resolves to before any strip side fallback (mirrors native resolve).
     * [screenNear] is native's latched near-screen state where native has published one; only
     * without it (no renderer yet) does the stateless reading of [screenDistM] stand in.
     */
    @JvmStatic
    @JvmOverloads
    fun surroundNearFallbackPos(
        requestedPos: DanmakuPosition,
        surroundManual: Boolean,
        screenDistM: Float,
        screenNear: Boolean? = null,
    ): DanmakuPosition =
        if (requestedPos == DanmakuPosition.SURROUND && !surroundManual &&
            (screenNear ?: surroundAutoTooNear(screenDistM))
        ) {
            DanmakuPosition.ABOVE
        } else {
            requestedPos
        }

    /**
     * Maximum centre elevation (deg) of a great-circle surround band of angular half-height
     * [halfHeightDeg] so that its top edge (`phi = +halfHeightDeg`) at azimuth offset
     * [azOffsetDeg] stays at or below [maxTopWorldElevDeg]. Mirrors C `overlaySurroundMaxCenterElevForAzimuth`.
     */
    @JvmStatic
    fun surroundMaxCenterElevForAzimuth(
        maxTopWorldElevDeg: Float,
        azOffsetDeg: Float,
        halfHeightDeg: Float,
    ): Float {
        val eLim = maxTopWorldElevDeg.coerceIn(-89.0f, 89.0f) * (PI / 180.0)
        val azAbsDeg = abs(wrapAngleDeg180(azOffsetDeg))
        if (azAbsDeg >= 89.0f) return 90.0f
        val cosA = cos(azAbsDeg * (PI / 180.0))
        val sinE = sin(eLim)
        val cosECosA = cos(eLim) * cosA
        val r = sqrt(sinE * sinE + cosECosA * cosECosA)
        val psi = atan2(sinE, cosECosA)
        val sinH = sin(halfHeightDeg.coerceIn(0.0f, 45.0f) * (PI / 180.0))
        if (r <= sinH + 1e-6) return -90.0f
        val delta = asin((sinH / r).coerceIn(-1.0, 1.0))
        return ((psi - delta) * (180.0 / PI)).toFloat()
    }

    /**
     * World elevation (deg) of a great-circle band (centre elevation [centerElevDeg], band latitude
     * [phiDeg]) at azimuth offset [azRelDeg] from the band centre. Mirrors C `overlaySurroundWorldElevAtAzimuth`.
     */
    @JvmStatic
    fun surroundWorldElevAtAzimuth(
        centerElevDeg: Float,
        phiDeg: Float,
        azRelDeg: Float,
    ): Float {
        val eRad = centerElevDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val phiRad = phiDeg.coerceIn(-45.0f, 45.0f) * (PI / 180.0)
        val azRad = wrapAngleDeg180(azRelDeg) * (PI / 180.0)
        val ce = cos(eRad)
        val se = sin(eRad) * cos(azRad)
        val re = sqrt(ce * ce + se * se)
        val eMid = atan2(se, ce)
        val ratio = if (re > 1e-5) (sin(phiRad) / re).coerceIn(-1.0, 1.0) else 0.0
        return ((eMid + asin(ratio)) * (180.0 / PI)).toFloat()
    }

    /**
     * Worst-case along-band compression of world-azimuth spacing on the surround band, which is
     * levelled at the viewer's head yaw: `cos(max(|top|, |bot|)) / cos(height / 2)`, clamped to
     * 0.05..1. Scrolling comments are laid out in world azimuth; dividing gaps by this keeps the
     * gap on every row at every head yaw. Mirrors C `overlaySurroundLaneCompression`.
     */
    @JvmStatic
    fun surroundLaneCompression(topElevDeg: Float, botElevDeg: Float): Float {
        val outer = max(abs(topElevDeg), abs(botElevDeg)).coerceIn(0.0f, 89.0f)
        val halfH = (0.5f * abs(topElevDeg - botElevDeg)).coerceIn(0.0f, 45.0f)
        val k = cos(outer * (PI / 180.0)) / cos(halfH * (PI / 180.0))
        return k.toFloat().coerceIn(0.05f, 1.0f)
    }

    private const val SURROUND_EDGE_SAMPLES = 9

    /**
     * Exact Kotlin mirror of C `buildSyntheticSurroundEdgeProfiles` in `xr_overlay.c` (supporting
     * both flat and curved coaxial-cylinder screens, screen elevation, and screen pitch).
     */
    private fun buildSyntheticEdgeProfile(
        screenFovDeg: Float,
        screenVFovDeg: Float,
        elevDeg: Float,
        pitchDeg: Float,
        screenDistM: Float,
        screenCurved: Boolean,
        screenRadiusM: Float,
        relAngleDeg: Float,
        isScreenEdge: Boolean,
    ): Pair<FloatArray, FloatArray> {
        val azArr = FloatArray(SURROUND_EDGE_SAMPLES)
        val elevArr = FloatArray(SURROUND_EDGE_SAMPLES)
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        val eRad = elevDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val pRad = pitchDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val cosP = cos(pRad)
        val sinP = sin(pRad)
        val spY = d * sin(eRad)
        val spZ = -d * cos(eRad)

        val tanHalfS = tan(screenFovDeg.coerceIn(1.0f, 170.0f) * (PI / 360.0))
        val tanHalfV = tan(screenVFovDeg.coerceIn(1.0f, 170.0f) * (PI / 360.0))
        val aspectHOverW = if (tanHalfS > 1e-4) (tanHalfV / tanHalfS) else (9.0 / 16.0)
        val effCurved = screenCurved && screenRadiusM > 1e-4f
        val sw: Float
        val sh: Float
        if (effCurved) {
            val curve = (d / screenRadiusM).coerceIn(SCREEN_CURVE_EPS, 1.0f)
            sw = screenCurvedArcWidth(screenFovDeg, d, curve)
            // As native: the vertical angle is the picture as drawn ([pictureVFovDeg]), so the
            // screen is that height over the cylinder fit (the tan ratio is the flat formula's)
            val fit = cylinderFit(sw, screenRadiusM).toDouble()
            sh = if (fit > 1e-4) (2.0 * d * tanHalfV / fit).toFloat() else (sw * aspectHOverW).toFloat()
        } else {
            sw = (2.0 * d * tanHalfS).toFloat()
            sh = (2.0 * d * tanHalfV).toFloat()
        }

        val ly: Double = if (isScreenEdge) {
            -0.5 * sh * (if (effCurved) cylinderFit(sw, screenRadiusM).toDouble() else 1.0)
        } else {
            d * tan(relAngleDeg.coerceIn(-82.0f, 82.0f) * (PI / 180.0))
        }
        val cylAng = if (effCurved) cylinderAngle(sw, screenRadiusM).toDouble() else 0.0

        for (i in 0 until SURROUND_EDGE_SAMPLES) {
            val u = i.toDouble() / (SURROUND_EDGE_SAMPLES - 1).toDouble()
            val lx: Double
            val lz: Double
            if (effCurved) {
                val angle = (u - 0.5) * cylAng
                lx = screenRadiusM * sin(angle)
                lz = screenRadiusM * (1.0 - cos(angle))
            } else {
                lx = (u - 0.5) * sw
                lz = 0.0
            }
            // Rotate local by axisAngleQuat(+X, -pRad) matching C buildSyntheticSurroundEdgeProfiles
            val ry = ly * cosP + lz * sinP
            val rz = -ly * sinP + lz * cosP
            val px = lx
            val py = spY + ry
            val pz = spZ + rz
            val horiz = sqrt(px * px + pz * pz)
            azArr[i] = if (horiz > 1e-4) {
                wrapAngleDeg180((atan2(-px, -pz) * (180.0 / PI)).toFloat())
            } else {
                0.0f
            }
            elevArr[i] = (atan2(py, horiz) * (180.0 / PI)).toFloat()
        }
        return azArr to elevArr
    }

    private fun shiftProfileElev(elevArr: FloatArray, targetMinDeg: Float) {
        if (elevArr.isEmpty()) return
        var curMin = elevArr[0]
        for (i in 1 until elevArr.size) {
            if (elevArr[i] < curMin) curMin = elevArr[i]
        }
        val delta = targetMinDeg - curMin
        if (abs(delta) <= 1e-4f) return
        for (i in elevArr.indices) {
            elevArr[i] = (elevArr[i] + delta).coerceIn(-89.0f, 89.0f)
        }
    }

    private fun maxSurroundCenterForProfiles(
        screenAzDeg: FloatArray,
        screenElevDeg: FloatArray,
        stackAzDeg: FloatArray?,
        stackElevDeg: FloatArray?,
        halfHeightDeg: Float,
        gazeMarginDeg: Float,
    ): Float {
        var bestCenter = SURROUND_DEFAULT_CENTER_DEG
        for (i in screenAzDeg.indices) {
            for (s in SIGNS) {
                val c = surroundMaxCenterElevForAzimuth(
                    screenElevDeg[i] - SURROUND_SCREEN_CLEARANCE_DEG,
                    screenAzDeg[i] + s * gazeMarginDeg,
                    halfHeightDeg,
                )
                if (c < bestCenter) bestCenter = c
            }
        }
        if (stackAzDeg != null && stackElevDeg != null) {
            for (i in stackAzDeg.indices) {
                for (s in SIGNS) {
                    val c = surroundMaxCenterElevForAzimuth(
                        stackElevDeg[i] - SURROUND_STACK_CLEARANCE_DEG,
                        stackAzDeg[i] + s * gazeMarginDeg,
                        halfHeightDeg,
                    )
                    if (c < bestCenter) bestCenter = c
                }
            }
        }
        return bestCenter
    }

    private val SIGNS = floatArrayOf(-1.0f, 1.0f)

    @JvmStatic
    fun computeSurroundVerticalBoundsFromProfiles(
        screenAzDeg: FloatArray,
        screenElevDeg: FloatArray,
        stackAzDeg: FloatArray?,
        stackElevDeg: FloatArray?,
        requestedRows: Int,
        fontDeg: Float,
    ): FloatArray {
        var r = requestedRows.coerceIn(1, 5)
        val f = if (fontDeg > 0.5f) fontDeg else 1.4f
        var h = stripHeightDeg(r, f)
        var center = maxSurroundCenterForProfiles(
            screenAzDeg, screenElevDeg, stackAzDeg, stackElevDeg, h * 0.5f, SURROUND_AUTO_GAZE_MARGIN_DEG,
        )
        if (center < SURROUND_MIN_CENTER_DEG) {
            // At the -50 deg floor the gaze margin gives way before rows are dropped (as native).
            while (r > 1 && maxSurroundCenterForProfiles(
                    screenAzDeg, screenElevDeg, stackAzDeg, stackElevDeg, stripHeightDeg(r, f) * 0.5f, 0.0f,
                ) < SURROUND_MIN_CENTER_DEG - 1e-3f
            ) {
                r--
            }
            h = stripHeightDeg(r, f)
            center = SURROUND_MIN_CENTER_DEG
        }
        return floatArrayOf(center, center + h * 0.5f, center - h * 0.5f, r.toFloat())
    }

    /**
     * T3: Surround vertical bounds clearing BOTH screen bottom (-4°) and under-screen stack bottom
     * (subtitles + bar position, -2°), staying within -50° and dropping rows down to 1 before overlapping.
     * Single-azimuth (centre) convenience wrapper; full-width screen/stack clearance uses
     * [computeSurroundVerticalBoundsFromProfiles].
     * Returns `[centerElevDeg, topElevDeg, botElevDeg, effectiveRows]`.
     */
    @JvmStatic
    fun computeSurroundVerticalBoundsWithStack(
        screenBotWorldElevDeg: Float,
        hasStackBotWorldElev: Boolean,
        stackBotWorldElevDeg: Float,
        requestedRows: Int,
        fontDeg: Float,
    ): FloatArray = computeSurroundVerticalBoundsFromProfiles(
        screenAzDeg = floatArrayOf(0.0f),
        screenElevDeg = floatArrayOf(screenBotWorldElevDeg),
        stackAzDeg = if (hasStackBotWorldElev) floatArrayOf(0.0f) else null,
        stackElevDeg = if (hasStackBotWorldElev) floatArrayOf(stackBotWorldElevDeg) else null,
        requestedRows = requestedRows,
        fontDeg = fontDeg,
    )

    @JvmStatic
    fun computeSurroundVerticalBounds(
        screenBotWorldElevDeg: Float,
        rows: Int,
        fontDeg: Float,
    ): FloatArray {
        val full = computeSurroundVerticalBoundsWithStack(
            screenBotWorldElevDeg = screenBotWorldElevDeg,
            hasStackBotWorldElev = false,
            stackBotWorldElevDeg = 0.0f,
            requestedRows = rows,
            fontDeg = fontDeg,
        )
        return floatArrayOf(full[0], full[1], full[2])
    }

    /** Exact vertical FOV for a rectangular screen: 2 * atan(tan(H/2) / widthOverHeight). */
    @JvmStatic
    fun verticalFovDeg(hFovDeg: Float, widthOverHeight: Float): Float {
        val h = hFovDeg.coerceIn(1.0f, 170.0f)
        val aspect = widthOverHeight.coerceIn(0.25f, 6.0f)
        val halfRad = h * (PI / 360.0)
        return (2.0 * atan(tan(halfRad) / aspect) * (180.0 / PI)).toFloat()
    }

    /**
     * Mirrors native `overlayPictureVFovDeg`: the picture's vertical angle as it is drawn. Flat
     * (or with no radius) [verticalFovDeg]; on a curved screen its drawn height at [distM], the
     * arc [hFovDeg] spans from there on a cylinder of [screenRadiusM] (native's screen width,
     * which `screenFovFromPlacement` turns into that angle), over the aspect, cut down by the
     * cylinder fit as it is drawn.
     */
    @JvmStatic
    fun pictureVFovDeg(
        hFovDeg: Float,
        widthOverHeight: Float,
        screenCurved: Boolean,
        screenRadiusM: Float,
        distM: Float,
    ): Float {
        if (!screenCurved || screenRadiusM <= 1e-4f || distM <= 1e-4f) {
            return verticalFovDeg(hFovDeg, widthOverHeight)
        }
        val aspect = widthOverHeight.coerceIn(0.25f, 6.0f)
        // screenCurvedArcWidth on this radius itself, not one clamped to the distance: a screen
        // pushed past its radius keeps its curve
        val alpha = hFovDeg.coerceIn(1.0f, 170.0f) * (PI / 360.0)
        val sinA = sin(alpha)
        val cosA = cos(alpha)
        val k = 1.0 - distM / screenRadiusM
        val sOverR = sqrt(max(0.0, 1.0 - k * k * sinA * sinA)) - k * cosA
        val beta = atan2(sOverR * sinA, k + sOverR * cosA)
        val width = (2.0 * screenRadiusM * beta).toFloat()
        if (width <= 1e-4f) return verticalFovDeg(hFovDeg, widthOverHeight)
        val drawnH = width / aspect * cylinderFit(width, screenRadiusM)
        val v = 2.0 * atan(0.5 * drawnH / distM) * (180.0 / PI)
        return v.toFloat().coerceIn(1.0f, 170.0f)
    }

    @JvmStatic
    fun disparityToDistM(phiDeg: Float, screenDistM: Float): Float {
        val d = max(0.25f, screenDistM)
        val phi = max(0.0f, phiDeg)
        val phiRad = (phi * PI / 180.0).toFloat()
        val inv = (phiRad / IPD_M) + (1.0f / d)
        return if (inv > 1e-4f) 1.0f / inv else d
    }

    @JvmStatic
    fun maxPhiAtDistDeg(screenDistM: Float): Float {
        if (!(screenDistM > MIN_EYE_DIST_M + 1e-4f)) return 0.0f
        val maxRad = IPD_M * ((1.0f / MIN_EYE_DIST_M) - (1.0f / screenDistM))
        val maxDeg = (maxRad * 180.0 / PI).toFloat()
        return maxDeg.coerceIn(0.0f, MAX_NEAR_PHI_DEG)
    }

    @JvmStatic
    fun pctToDistM(pct: Float, screenDistM: Float): Float {
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        val p = pct.coerceIn(0.0f, 90.0f) * 0.01f
        return d * (1.0f - p)
    }

    @JvmStatic
    fun pctToPhiDeg(pct: Float, screenDistM: Float): Float {
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        val p = pct.coerceIn(0.0f, 90.0f) * 0.01f
        if (p <= 1e-6f) return 0.0f
        val phiRad = (IPD_M / d) * (p / (1.0f - p))
        return (phiRad * 180.0 / PI).toFloat()
    }

    @JvmStatic
    fun phiToPct(phiDeg: Float, screenDistM: Float): Float {
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        if (phiDeg <= 1e-6f) return 0.0f
        val dist = disparityToDistM(phiDeg, d)
        return ((1.0f - dist / d) * 100.0f).coerceIn(0.0f, 90.0f)
    }

    @JvmStatic
    fun maxFloatPctAtDist(screenDistM: Float): Float {
        if (!(screenDistM > MIN_EYE_DIST_M + 1e-4f)) return 0.0f
        val pctDist = (1.0f - (MIN_EYE_DIST_M / screenDistM)) * 100.0f
        val maxPhiRad = (MAX_NEAR_PHI_DEG * PI / 180.0).toFloat()
        val pctPhi = 100.0f * maxPhiRad / ((IPD_M / screenDistM) + maxPhiRad)
        return min(pctDist, pctPhi).coerceIn(0.0f, 90.0f)
    }

    @JvmStatic
    fun resolveContentPhi(
        stereoActive: Boolean,
        sourceFormat: StereoSourceFormat,
        measuredDepthPhiDeg: Float,
    ): Float = when {
        sourceFormat == StereoSourceFormat.SBS || sourceFormat == StereoSourceFormat.OU -> NATIVE_3D_CONTENT_PHI_DEG
        !stereoActive -> 0.0f
        else -> measuredDepthPhiDeg.coerceIn(0.0f, MAX_NEAR_PHI_DEG)
    }

    /** Exact §6.13 percentage depth model + INSIDE cap + auto push + 3-step clamp matching C bit-for-bit. */
    @JvmStatic
    @JvmOverloads
    fun computeDepthBands(
        contentPhiDeg: Float,
        settings: DanmakuSettings,
        screenDistM: Float,
        screenNear: Boolean? = null,
    ): DanmakuDepthBands {
        // Native computes the layers for the resolved position, so an automatic band in front of a
        // near screen is layered as the ABOVE strip it falls back to
        val bands = computeDepthBandsPct(
            contentPhiDeg = contentPhiDeg,
            floatAuto = settings.floatAuto,
            floatPct = settings.floatPct.toFloat(),
            spreadPct = settings.spreadPct(),
            screenDistM = screenDistM,
            position = surroundNearFallbackPos(settings.position, settings.surroundManual, screenDistM, screenNear),
            debugLiftInsideCap = settings.debugLiftInsideCap,
        )
        if (settings.position == DanmakuPosition.SURROUND && settings.surroundManual) {
            val r = settings.surroundRadiusM.coerceIn(SURROUND_DRAG_MIN_RADIUS_M, SURROUND_DRAG_MAX_RADIUS_M)
            return bands.copy(farDistM = r, midDistM = r, nearDistM = r)
        }
        return bands
    }

    @JvmStatic
    fun computeDepthBandsPct(
        contentPhiDeg: Float,
        floatAuto: Boolean,
        floatPct: Float,
        spreadPct: Float,
        screenDistM: Float,
        position: DanmakuPosition,
        debugLiftInsideCap: Boolean = false,
    ): DanmakuDepthBands {
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        if (position == DanmakuPosition.SURROUND) {
            val r = surroundRadiusM(d)
            return DanmakuDepthBands(
                farPhiDeg = 0.0f,
                midPhiDeg = 0.0f,
                nearPhiDeg = 0.0f,
                farDistM = r,
                midDistM = r,
                nearDistM = r,
                maxPhiDeg = 0.0f,
                farPct = 0.0f,
                midPct = 0.0f,
                nearPct = 0.0f,
                appliedSpreadPct = 0.0f,
                maxFloatPct = 0.0f,
                clampedByDist = false,
                clampedByInside = false,
            )
        }
        val fMax = maxFloatPctAtDist(d)
        val maxPhi = maxPhiAtDistDeg(d)

        var f = floatPct.coerceIn(0.0f, FLOAT_PCT_MAX)
        var s = spreadPct.coerceIn(0.0f, 15.0f)
        var clampedByInside = false
        var clampedByDist = false

        if (position == DanmakuPosition.INSIDE && !debugLiftInsideCap) {
            if (f > INSIDE_MAX_FLOAT_PCT + 1e-4f) {
                f = INSIDE_MAX_FLOAT_PCT
                clampedByInside = true
            }
            if (s > INSIDE_MAX_SPREAD_PCT + 1e-4f) {
                s = INSIDE_MAX_SPREAD_PCT
                clampedByInside = true
            }
        }
        if (s > f) {
            s = f
        }

        val fOrig = f
        var reqFarPct = 0.0f
        var autoPushed = false
        if (floatAuto && contentPhiDeg > 1e-4f) {
            val reqFarPhi = contentPhiDeg + AUTO_MARGIN_PHI_DEG
            reqFarPct = phiToPct(reqFarPhi, d)
            if (f - s < reqFarPct) {
                f = reqFarPct + s
                autoPushed = true
            }
        }

        var far = f - s
        var mid = f
        var near = f + s

        if (fMax <= 1e-4f) {
            if (near > 1e-4f) clampedByDist = true
            far = 0.0f
            mid = 0.0f
            near = 0.0f
            s = 0.0f
        } else if (near > fMax + 1e-4f) {
            clampedByDist = true
            // Step 1: halve spread (B3: auto-push anchors the far layer rather than spreading around pushed mid)
            s *= 0.5f
            if (autoPushed) {
                far = max(reqFarPct, fOrig - s)
                mid = far + s
                near = far + 2.0f * s
            } else {
                far = f - s
                mid = f
                near = f + s
            }
            if (near > fMax + 1e-4f) {
                // Step 2: push all 3 back keeping halved s
                near = fMax
                mid = fMax - s
                far = fMax - 2.0f * s
                if (far < 0.0f) {
                    // Step 3: stack all 3 at ceiling (s = 0)
                    far = fMax
                    mid = fMax
                    near = fMax
                    s = 0.0f
                }
                if (floatAuto && reqFarPct > 1e-4f && far < reqFarPct - 1e-4f) {
                    if (reqFarPct >= fMax - 1e-4f || (fMax - reqFarPct) < 2.0f * s - 1e-4f) {
                        far = fMax
                        mid = fMax
                        near = fMax
                        s = 0.0f
                    } else {
                        far = reqFarPct
                        mid = far + s
                        near = far + 2.0f * s
                    }
                }
            }
        }

        if (far < 0.0f) far = 0.0f
        if (mid < far) mid = far
        if (near < mid) near = mid
        if (near > fMax) near = fMax

        val farPhi = pctToPhiDeg(far, d)
        val midPhi = pctToPhiDeg(mid, d)
        val nearPhi = pctToPhiDeg(near, d)

        return DanmakuDepthBands(
            farPhiDeg = farPhi,
            midPhiDeg = midPhi,
            nearPhiDeg = nearPhi,
            farDistM = pctToDistM(far, d),
            midDistM = pctToDistM(mid, d),
            nearDistM = pctToDistM(near, d),
            maxPhiDeg = maxPhi,
            farPct = far,
            midPct = mid,
            nearPct = near,
            appliedSpreadPct = (near - far) * 0.5f,
            maxFloatPct = fMax,
            clampedByDist = clampedByDist,
            clampedByInside = clampedByInside,
        )
    }

    private fun stripHeightDeg(rows: Int, fontDeg: Float): Float {
        val r = rows.coerceIn(1, 5)
        return r * fontDeg * 1.3f + STRIP_PAD_DEG
    }

    /** Exact mirror of C `overlayComputeControlBarBottomRelDeg` for subtitle-only under-screen stack (T3). */
    private fun computeControlBarBottomRelDegForSubtitle(
        subtitleBotElevDeg: Float,
        screenFovDeg: Float,
        screenVFovDeg: Float,
    ): Float {
        val tanHalfV = tan(screenVFovDeg * (PI / 360.0)).toFloat()
        val twoTanHalfV = 2.0f * tanHalfV
        if (twoTanHalfV <= 1e-5f) return -screenVFovDeg * 0.5f
        val aspectWOverH = tan(screenFovDeg * (PI / 360.0)).toFloat() / tanHalfV
        val marginFracH = XrShared.TRANSPORT_MARGIN_FRAC * aspectWOverH
        val barHFracH = (1.0f - 2.0f * XrShared.TRANSPORT_MARGIN_FRAC) *
            (XrShared.TRANSPORT_HEIGHT.toFloat() / XrShared.TRANSPORT_WIDTH.toFloat()) * aspectWOverH
        val normalTopFrac = -0.5f + marginFracH + barHFracH
        val desiredTopElev = (subtitleBotElevDeg - 0.8f).coerceIn(-85.0f, 85.0f)
        var desiredTopFrac = tan(desiredTopElev * (PI / 180.0)).toFloat() / twoTanHalfV
        val minBotFrac = tan(-48.0 * (PI / 180.0)).toFloat() / twoTanHalfV
        val minTopFrac = minBotFrac + barHFracH
        if (desiredTopFrac < minTopFrac) desiredTopFrac = minTopFrac
        val yieldV = (normalTopFrac - desiredTopFrac).coerceIn(0.0f, XrShared.TRANSPORT_YIELD_VFRAC_MAX)
        val barBotFrac = -0.5f + marginFracH - yieldV
        return (atan((barBotFrac * twoTanHalfV).toDouble()) * (180.0 / PI)).toFloat()
    }

    /**
     * A6: Closed-form screen-plane relative elevation angle (deg) whose world elevation from
     * viewer origin hits [worldLimitDeg] (+55° above / -50° below), given screen centre world
     * elevation [elevDeg] and screen plane pitch [pitchDeg] (0 = vertical, -elevDeg = facing viewer).
     */
    private fun computeScreenPlaneRelLimitDeg(
        elevDeg: Float,
        pitchDeg: Float,
        worldLimitDeg: Float,
        isUpper: Boolean,
    ): Float {
        val eRad = elevDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val pRad = pitchDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val lRad = worldLimitDeg * (PI / 180.0)
        val num = kotlin.math.sin(lRad - eRad)
        val den = kotlin.math.cos(lRad + pRad)
        if (den <= 0.05) {
            return if (isUpper) {
                if (worldLimitDeg > elevDeg) 85.0f else -85.0f
            } else {
                if (worldLimitDeg < elevDeg) -85.0f else 85.0f
            }
        }
        return (atan(num / den) * (180.0 / PI)).toFloat().coerceIn(-85.0f, 85.0f)
    }

    /** Forward mirror of C `computeScreenPlanePointWorldElevDeg` for tilted screen planes. */
    private fun computeScreenPlanePointWorldElevDeg(
        elevDeg: Float,
        pitchDeg: Float,
        relAngleDeg: Float,
    ): Float {
        val eRad = elevDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val pRad = pitchDeg.coerceIn(-85.0f, 85.0f) * (PI / 180.0)
        val tanA = tan(relAngleDeg.coerceIn(-82.0f, 82.0f) * (PI / 180.0))
        val y = kotlin.math.sin(eRad) + tanA * kotlin.math.cos(pRad)
        val zFront = kotlin.math.cos(eRad) + tanA * kotlin.math.sin(pRad)
        return (kotlin.math.atan2(y, zFront) * (180.0 / PI)).toFloat().coerceIn(-85.0f, 85.0f)
    }

    /** C4: Reference distance (3.0 m) scale for ABOVE/BELOW strips so physical size stays constant on distance push. */
    @JvmStatic
    fun stripDistanceScale(screenDistM: Float): Float {
        val d = if (screenDistM > 0.25f) screenDistM else 3.0f
        return (3.0f / d).coerceIn(0.25f, 2.5f)
    }

    /** Exact mirror of `overlayResolveDanmakuZone` in `xr_overlay.c` (§6.13, A5/A6/C4). */
    @JvmStatic
    fun resolveZoneLayout(
        requestedPos: DanmakuPosition,
        screenFovDeg: Float,
        screenVFovDeg: Float,
        screenCenterElevDeg: Float = 0.0f,
        cylinderSupported: Boolean = true,
        roomOn: Boolean = false,
        roomMaxWidthDeg: Float = 60.0f,
        area: DanmakuArea = DanmakuArea.HALF,
        fontDeg: Float = DanmakuSettings.FONT_DEG_MEDIUM,
        requestedOverhangDeg: Float = DanmakuSettings.DEFAULT_STRIP_OVERHANG_DEG,
        requestedGapDeg: Float = DanmakuSettings.DEFAULT_STRIP_GAP_DEG,
        requestedRows: Int = DanmakuSettings.DEFAULT_STRIP_ROWS,
        screenPitchDeg: Float? = null,
        screenBotWorldElevDeg: Float? = null,
        screenDistM: Float = 3.0f,
        belowTopOffsetDeg: Float = 0.0f,
        underScreenStackBotWorldElevDeg: Float? = null,
        surroundManual: Boolean = false,
        surroundAzOffsetDeg: Float = 0.0f,
        surroundElevDeg: Float = SURROUND_DEFAULT_CENTER_DEG,
        surroundRadiusM: Float = SURROUND_RADIUS_MAX_M,
        screenCurved: Boolean = false,
        screenRadiusM: Float = 0.0f,
        screenNear: Boolean? = null,
    ): DanmakuZoneLayout {
        val sFov = screenFovDeg.coerceIn(12.0f, 110.0f)
        val vFov = if (screenVFovDeg > 2.0f) screenVFovDeg else verticalFovDeg(sFov, 16.0f / 9.0f)
        val fDeg = if (fontDeg > 0.5f) fontDeg else 1.4f
        val pitch = fDeg * 1.3f
        // A6: Zone top/bot stay screen-relative (attached to screenPose's plane), while "does it fit"
        // uses world elevation limits (+55 deg above / -50 deg below) against the possibly tilted screen.
        val elev = screenCenterElevDeg.coerceIn(-85.0f, 85.0f)
        val effPitch = (screenPitchDeg ?: -elev).coerceIn(-85.0f, 85.0f)
        // Automatic SURROUND in front of a near screen resolves as the ABOVE strip flagged
        // DANMAKU_CLAMP_SURROUND_NEAR (native overlayResolveDanmakuZoneWithSideLatch), by native's
        // latched state where it has published one
        val surroundNear = requestedPos == DanmakuPosition.SURROUND &&
            surroundNearFallbackPos(requestedPos, surroundManual, screenDistM, screenNear) != DanmakuPosition.SURROUND
        if (requestedPos == DanmakuPosition.SURROUND && !surroundNear) {
            val r = requestedRows.coerceIn(1, 5)
            val center: Float
            val top: Float
            val bot: Float
            val effRows: Int
            val surroundClampMask: Int
            val effRadiusM: Float
            val effAzOffsetDeg: Float
            if (surroundManual) {
                val bandH = stripHeightDeg(r, fDeg)
                center = surroundElevDeg.coerceIn(SURROUND_DRAG_MIN_ELEV_DEG, SURROUND_DRAG_MAX_ELEV_DEG)
                top = center + bandH * 0.5f
                bot = center - bandH * 0.5f
                effRows = r
                surroundClampMask = 0
                effRadiusM = surroundRadiusM.coerceIn(SURROUND_DRAG_MIN_RADIUS_M, SURROUND_DRAG_MAX_RADIUS_M)
                effAzOffsetDeg = wrapAngleDeg180(surroundAzOffsetDeg)
            } else {
                val picBot = -vFov * 0.5f
                val computedPicBotWorld = computeScreenPlanePointWorldElevDeg(elev, effPitch, picBot)
                val (scrAz, scrElev) = buildSyntheticEdgeProfile(
                    sFov, vFov, elev, effPitch, screenDistM, screenCurved, screenRadiusM,
                    picBot, isScreenEdge = true,
                )
                if (screenBotWorldElevDeg != null) {
                    shiftProfileElev(scrElev, screenBotWorldElevDeg)
                }
                val scrBot = screenBotWorldElevDeg ?: computedPicBotWorld
                var stackAz: FloatArray? = null
                var stackElev: FloatArray? = null
                if (underScreenStackBotWorldElevDeg != null || belowTopOffsetDeg > 1e-4f) {
                    val stackBotRel = if (belowTopOffsetDeg > 1e-4f) {
                        val subBotRel = picBot - belowTopOffsetDeg
                        val barBotRel = computeControlBarBottomRelDegForSubtitle(subBotRel, sFov, vFov)
                        min(subBotRel, barBotRel)
                    } else {
                        computeScreenPlaneRelLimitDeg(elev, effPitch, underScreenStackBotWorldElevDeg!!, isUpper = false)
                    }
                    val (sAz, sElev) = buildSyntheticEdgeProfile(
                        sFov, vFov, elev, effPitch, screenDistM, screenCurved, screenRadiusM,
                        stackBotRel, isScreenEdge = false,
                    )
                    if (underScreenStackBotWorldElevDeg != null) {
                        shiftProfileElev(sElev, underScreenStackBotWorldElevDeg)
                    } else if (screenBotWorldElevDeg != null) {
                        val computedStackBotWorld = computeScreenPlanePointWorldElevDeg(elev, effPitch, stackBotRel)
                        val extraDrop = max(0.0f, computedPicBotWorld - computedStackBotWorld)
                        shiftProfileElev(sElev, scrBot - extraDrop)
                    }
                    stackAz = sAz
                    stackElev = sElev
                }
                val bounds = computeSurroundVerticalBoundsFromProfiles(
                    scrAz, scrElev, stackAz, stackElev, r, fDeg,
                )
                center = bounds[0]
                top = bounds[1]
                bot = bounds[2]
                effRows = bounds[3].roundToInt().coerceIn(1, 5)
                surroundClampMask = if (effRows < r || center <= SURROUND_MIN_CENTER_DEG + 1e-3f) {
                    XrShared.DANMAKU_CLAMP_BOT_LIMIT
                } else {
                    0
                }
                effRadiusM = surroundRadiusM(screenDistM)
                effAzOffsetDeg = 0.0f
            }
            val h = max(0.15f, top - bot)
            val texW = XrShared.DANMAKU_TEX_W
            val paddedH = h + ZONE_TEX_MARGIN_DEG
            val marginV = (ZONE_TEX_MARGIN_DEG * 0.5f) / paddedH
            val density = texW.toFloat() / SURROUND_SPAN_DEG
            val rawTexH = (density * paddedH).roundToInt().coerceIn(64, XrShared.DANMAKU_TEX_H)
            val texH = ((rawTexH + 3) and 3.inv()).coerceAtMost(XrShared.DANMAKU_TEX_H)
            return DanmakuZoneLayout(
                effectivePos = DanmakuPosition.SURROUND,
                clampMask = surroundClampMask,
                widthDeg = SURROUND_SPAN_DEG,
                overhangDeg = 0.0f,
                minWidthDeg = SURROUND_SPAN_DEG,
                maxWidthDeg = SURROUND_SPAN_DEG,
                topElevDeg = top,
                botElevDeg = bot,
                heightDeg = h,
                gapDeg = 0.0f,
                rows = effRows,
                trackCount = effRows,
                picOverlapTopFrac = 0.0f,
                picOverlapBotFrac = 0.0f,
                texMarginV = marginV,
                isViewerCylinder = cylinderSupported,
                featherDeg = SURROUND_FEATHER_DEG,
                texW = texW,
                texH = texH,
                surroundManual = surroundManual,
                surroundAzOffsetDeg = effAzOffsetDeg,
                surroundRadiusM = effRadiusM,
            )
        }
        val maxTopRel = computeScreenPlaneRelLimitDeg(elev, effPitch, ABOVE_MAX_TOP_DEG, isUpper = true)
        val minBotRel = computeScreenPlaneRelLimitDeg(elev, effPitch, BELOW_MIN_BOT_DEG, isUpper = false)
        val picTop = vFov * 0.5f
        val picBot = -vFov * 0.5f
        val stripScale = stripDistanceScale(screenDistM)

        // B7 (§6.13): Cylinder layers remain available in 3D rooms; room wall width cap applies
        // only to widened ABOVE/BELOW strip ends, never collapsing CROSS to 60 deg / INSIDE.
        val canCurve = cylinderSupported
        val baseMaxW = if (canCurve) ZONE_MAX_WIDTH_DEG else ZONE_NO_CYL_MAX_WIDTH_DEG
        val roomCap = if (roomMaxWidthDeg > 1.0f) roomMaxWidthDeg else ZONE_NO_CYL_MAX_WIDTH_DEG
        val stripRoomCapped = roomOn && roomCap < baseMaxW
        val stripAbsMaxW = if (stripRoomCapped) roomCap else baseMaxW
        val maxStripW = max(sFov, min(sFov + 2.0f * (CROSS_MAX_OVERHANG_DEG * stripScale), stripAbsMaxW))
        val minStripW = min(sFov + 2.0f * (STRIP_MIN_OVERHANG_DEG * stripScale), maxStripW)

        var pos = if (surroundNear) DanmakuPosition.ABOVE else requestedPos
        var clampMask = if (surroundNear) XrShared.DANMAKU_CLAMP_SURROUND_NEAR else 0

        if (pos == DanmakuPosition.CROSS && !canCurve && (sFov + 2.0f * CROSS_MIN_OVERHANG_DEG > baseMaxW + 1e-3f)) {
            pos = DanmakuPosition.INSIDE
            clampMask = clampMask or XrShared.DANMAKU_CLAMP_NO_CYL
        }

        // A5 + C4: Strip NEVER overlaps picture (min gap = 1 deg * stripScale): reduce rows first (down to 1),
        // then narrow gap down to floor.
        fun fitStrip(avail: Float, reqGap: Float, reqR: Int): Triple<Int, Float, Boolean> {
            var r = reqR.coerceIn(1, 5)
            val minG = STRIP_MIN_GAP_DEG * stripScale
            val maxG = STRIP_MAX_GAP_DEG * stripScale
            var g = (reqGap * stripScale).coerceIn(minG, maxG)
            var clamped = false
            var h = stripHeightDeg(r, fDeg) * stripScale
            if (g + h > avail + 1e-3f) {
                clamped = true
                while (r > 1 && g + h > avail + 1e-3f) {
                    r--
                    h = stripHeightDeg(r, fDeg) * stripScale
                }
                if (g + h > avail + 1e-3f) {
                    g = (avail - h).coerceIn(minG, g)
                }
            }
            return Triple(r, g, clamped)
        }

        fun resolveAbove(reqOvh: Float, reqGap: Float, reqR: Int, initialMask: Int): DanmakuZoneLayout {
            var mask = initialMask
            val reqW = sFov + 2.0f * (reqOvh.coerceIn(STRIP_MIN_OVERHANG_DEG, CROSS_MAX_OVERHANG_DEG) * stripScale)
            val w = reqW.coerceIn(minStripW, maxStripW)
            if (w < reqW - 0.1f) {
                mask = mask or if (stripRoomCapped) XrShared.DANMAKU_CLAMP_ROOM_WIDTH
                else if (!canCurve) XrShared.DANMAKU_CLAMP_NO_CYL else 0
            }
            val (r, g, clamped) = fitStrip(maxTopRel - picTop, reqGap, reqR)
            if (clamped) mask = mask or XrShared.DANMAKU_CLAMP_TOP_LIMIT
            val bot = picTop + g
            val top = bot + stripHeightDeg(r, fDeg) * stripScale
            val e = (w - sFov) * 0.5f
            return finalizeZone(
                effectivePos = DanmakuPosition.ABOVE,
                w = w, e = e, minW = minStripW, maxW = maxStripW,
                top = top, bot = bot, gap = g, rows = r, tracks = r,
                feather = CROSS_FEATHER_DEG * stripScale, mask = mask,
                overlapTop = 0f, overlapBot = 0f,
                sFov = sFov, canCurve = canCurve, effScale = stripScale,
            )
        }

        val belowOffset = max(0.0f, belowTopOffsetDeg)
        val belowAnchor = picBot - belowOffset

        fun resolveBelow(reqOvh: Float, reqGap: Float, reqR: Int, initialMask: Int): DanmakuZoneLayout {
            var mask = initialMask
            val reqW = sFov + 2.0f * (reqOvh.coerceIn(STRIP_MIN_OVERHANG_DEG, CROSS_MAX_OVERHANG_DEG) * stripScale)
            val w = reqW.coerceIn(minStripW, maxStripW)
            if (w < reqW - 0.1f) {
                mask = mask or if (stripRoomCapped) XrShared.DANMAKU_CLAMP_ROOM_WIDTH
                else if (!canCurve) XrShared.DANMAKU_CLAMP_NO_CYL else 0
            }
            val (r, g, clamped) = fitStrip(belowAnchor - minBotRel, reqGap, reqR)
            if (clamped) mask = mask or XrShared.DANMAKU_CLAMP_BOT_LIMIT
            val top = belowAnchor - g
            val bot = top - stripHeightDeg(r, fDeg) * stripScale
            val e = (w - sFov) * 0.5f
            return finalizeZone(
                effectivePos = DanmakuPosition.BELOW,
                w = w, e = e, minW = minStripW, maxW = maxStripW,
                top = top, bot = bot, gap = g, rows = r, tracks = r,
                feather = CROSS_FEATHER_DEG * stripScale, mask = mask,
                overlapTop = 0f, overlapBot = 0f,
                sFov = sFov, canCurve = canCurve, effScale = stripScale,
            )
        }

        return when (pos) {
            DanmakuPosition.INSIDE, DanmakuPosition.CROSS -> {
                val minW = if (pos == DanmakuPosition.CROSS) sFov + 2.0f * CROSS_MIN_OVERHANG_DEG else sFov
                val maxW = if (pos == DanmakuPosition.CROSS) max(minW, min(sFov + 2.0f * CROSS_MAX_OVERHANG_DEG, baseMaxW)) else sFov
                val w = if (pos == DanmakuPosition.CROSS) {
                    val reqW = sFov + 2.0f * requestedOverhangDeg.coerceIn(CROSS_MIN_OVERHANG_DEG, CROSS_MAX_OVERHANG_DEG)
                    val clamped = reqW.coerceIn(minW, maxW)
                    if (clamped < reqW - 0.1f && !canCurve) {
                        clampMask = clampMask or XrShared.DANMAKU_CLAMP_NO_CYL
                    }
                    clamped
                } else sFov
                val e = (w - sFov) * 0.5f
                val maxNonSub = max(pitch + STRIP_PAD_DEG, vFov - SUBTITLE_SAFE_DEG)
                val areaSpan = max(
                    pitch + STRIP_PAD_DEG,
                    when (area) {
                        DanmakuArea.QUARTER -> min(vFov * 0.25f, maxNonSub)
                        DanmakuArea.HALF -> min(vFov * 0.50f, maxNonSub)
                        DanmakuArea.FULL -> maxNonSub
                    },
                )
                val top = min(picTop, CROSS_MAX_TOP_DEG)
                val bot = min(picTop - areaSpan, top - (pitch + STRIP_PAD_DEG))
                val zoneH = top - bot
                val tracks = computeTrackCount(zoneH, fDeg)
                val ovTop = ((picTop - top) / vFov).coerceIn(0f, 1f)
                val ovBot = ((picTop - bot) / vFov).coerceIn(ovTop, 1f)
                finalizeZone(
                    effectivePos = pos,
                    w = w, e = e, minW = minW, maxW = maxW,
                    top = top, bot = bot, gap = 0f, rows = tracks, tracks = tracks,
                    feather = if (pos == DanmakuPosition.INSIDE) INSIDE_FEATHER_DEG else CROSS_FEATHER_DEG,
                    mask = clampMask, overlapTop = ovTop, overlapBot = ovBot,
                    sFov = sFov, canCurve = canCurve, effScale = 1.0f,
                )
            }
            DanmakuPosition.ABOVE -> {
                val minNeeded = (stripHeightDeg(1, fDeg) + STRIP_MIN_GAP_DEG) * stripScale
                val availAbove = maxTopRel - picTop
                val availBelow = belowAnchor - minBotRel
                if (availAbove < minNeeded - 1e-3f && availBelow >= minNeeded - 1e-3f) {
                    val fbMask = clampMask or XrShared.DANMAKU_CLAMP_FALLBACK_BELOW or XrShared.DANMAKU_CLAMP_TOP_LIMIT
                    resolveBelow(requestedOverhangDeg, DanmakuSettings.DEFAULT_STRIP_GAP_DEG, requestedRows, fbMask)
                } else {
                    resolveAbove(requestedOverhangDeg, requestedGapDeg, requestedRows, clampMask)
                }
            }
            DanmakuPosition.BELOW -> {
                val minNeeded = (stripHeightDeg(1, fDeg) + STRIP_MIN_GAP_DEG) * stripScale
                val availBelow = belowAnchor - minBotRel
                val availAbove = maxTopRel - picTop
                if (availBelow < minNeeded - 1e-3f && availAbove >= minNeeded - 1e-3f) {
                    val fbMask = clampMask or XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE or XrShared.DANMAKU_CLAMP_BOT_LIMIT
                    resolveAbove(requestedOverhangDeg, DanmakuSettings.DEFAULT_STRIP_GAP_DEG, requestedRows, fbMask)
                } else {
                    resolveBelow(requestedOverhangDeg, requestedGapDeg, requestedRows, clampMask)
                }
            }
            DanmakuPosition.SURROUND -> error("Handled above")
        }
    }

    private fun finalizeZone(
        effectivePos: DanmakuPosition,
        w: Float,
        e: Float,
        minW: Float,
        maxW: Float,
        top: Float,
        bot: Float,
        gap: Float,
        rows: Int,
        tracks: Int,
        feather: Float,
        mask: Int,
        overlapTop: Float,
        overlapBot: Float,
        sFov: Float,
        canCurve: Boolean,
        effScale: Float = 1.0f,
    ): DanmakuZoneLayout {
        val h = max(0.15f, top - bot)
        val isCyl = canCurve && w > sFov + ZONE_CYL_THRESHOLD_DEG * effScale + 1e-3f
        var texW = (40.0f * w).roundToInt().coerceIn(256, XrShared.DANMAKU_TEX_W)
        texW = min(XrShared.DANMAKU_TEX_W, (texW + 3) and 3.inv())
        val density = texW.toFloat() / max(1.0f, w)
        val texMargin = ZONE_TEX_MARGIN_DEG * effScale
        val paddedH = h + texMargin
        val marginV = (texMargin * 0.5f) / paddedH
        var texH = (density * paddedH).roundToInt().coerceIn(64, XrShared.DANMAKU_TEX_H)
        texH = min(XrShared.DANMAKU_TEX_H, (texH + 3) and 3.inv())
        return DanmakuZoneLayout(
            effectivePos = effectivePos,
            widthDeg = w,
            overhangDeg = e,
            minWidthDeg = minW,
            maxWidthDeg = maxW,
            topElevDeg = top,
            botElevDeg = bot,
            heightDeg = h,
            gapDeg = gap,
            rows = rows,
            trackCount = tracks,
            featherDeg = feather,
            isViewerCylinder = isCyl,
            clampMask = mask,
            picOverlapTopFrac = overlapTop,
            picOverlapBotFrac = overlapBot,
            texW = texW,
            texH = texH,
            texMarginV = marginV,
        )
    }

    /** Parses `"#RRGGBB"` or `"RRGGBB"` into 0x00RRGGBB; falls back to white `0xFFFFFF`. */
    @JvmStatic
    fun parseColorRgb(colorStr: String?): Int {
        if (colorStr.isNullOrBlank()) return 0xFFFFFF
        val clean = colorStr.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
        if (clean.length != 6) return 0xFFFFFF
        return clean.toIntOrNull(16) ?: 0xFFFFFF
    }

    /**
     * Sanitizes danmaku text per §6.10:
     * - Maps `\n`, `\r`, `\t` to spaces and collapses runs of spaces.
     * - Strips C0/DEL/C1 control characters, BiDi overrides/isolates/marks, zero-width chars,
     *   and Object Replacement Character (U+FFFC).
     * - Truncates strictly on Unicode grapheme-cluster boundaries (`maxGraphemes = 40` + `…`).
     */
    @JvmStatic
    fun sanitizeText(raw: String, maxGraphemes: Int = 40): String {
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (ch in raw) {
            val code = ch.code
            if (ch == '\n' || ch == '\r' || ch == '\t' || ch == ' ') {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                continue
            }
            if (isDisallowedControlOrBidi(code)) {
                continue
            }
            sb.append(ch)
            lastWasSpace = false
        }
        var start = 0
        var end = sb.length
        while (start < end && (sb[start] == ' ' || sb[start] == '\u200D')) start++
        while (end > start && (sb[end - 1] == ' ' || sb[end - 1] == '\u200D')) end--
        if (start >= end) return ""
        val cleaned = sb.substring(start, end)
        return truncateByGraphemes(cleaned, maxGraphemes)
    }

    private fun isDisallowedControlOrBidi(code: Int): Boolean =
        code in 0x0000..0x001F ||
            code == 0x007F ||
            code in 0x0080..0x009F ||
            code in 0x202A..0x202E ||
            code in 0x2066..0x2069 ||
            code == 0x200E || code == 0x200F || code == 0x061C ||
            code == 0x200B || code == 0xFEFF ||
            code == 0xFFFC

    /** Returns grapheme-cluster end indices in [text] via [BreakIterator]. */
    @JvmStatic
    fun graphemeEndOffsets(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val it = BreakIterator.getCharacterInstance(Locale.ROOT)
        it.setText(text)
        val ends = ArrayList<Int>(text.length)
        var pos = it.next()
        while (pos != BreakIterator.DONE) {
            ends.add(pos)
            pos = it.next()
        }
        return IntArray(ends.size) { ends[it] }
    }

    @JvmStatic
    fun truncateByGraphemes(text: String, maxGraphemes: Int): String {
        if (maxGraphemes <= 0 || text.isEmpty()) return ""
        val ends = graphemeEndOffsets(text)
        if (ends.size <= maxGraphemes) return text
        return text.substring(0, ends[maxGraphemes - 1]) + "…"
    }

    /** Truncates sanitized text on grapheme boundaries to fit within `maxWidthDeg` (60% screen width per §6.10). */
    @JvmStatic
    fun fitToMaxWidthDeg(
        text: String,
        fontDeg: Float,
        maxWidthDeg: Float,
        measurer: DanmakuTextMeasurer,
    ): Pair<String, Float> {
        val fullW = measurer.measureWidthDeg(text, fontDeg)
        val ends = graphemeEndOffsets(text)
        if (fullW <= maxWidthDeg || ends.size <= 1) {
            return text to min(fullW, maxWidthDeg)
        }
        var lo = 1
        var hi = ends.size
        var best = text.substring(0, ends[0]) + "…"
        var bestW = measurer.measureWidthDeg(best, fontDeg)
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cand = text.substring(0, ends[mid - 1]) + "…"
            val w = measurer.measureWidthDeg(cand, fontDeg)
            if (w <= maxWidthDeg) {
                best = cand
                bestW = w
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best to bestW
    }

    /** Computes track geometry matching §6.10 / §6.13 (11 / 7 / 3 tracks on 50° 16:9 medium screen). */
    @JvmStatic
    fun computeTrackCount(usableAreaDeg: Float, fontDeg: Float): Int {
        val pitchDeg = fontDeg * 1.3f
        if (usableAreaDeg <= 0.5f || pitchDeg <= 0.1f) return 1
        return max(1, floor(((usableAreaDeg - 0.5f) / pitchDeg).toDouble()).toInt())
    }
}
