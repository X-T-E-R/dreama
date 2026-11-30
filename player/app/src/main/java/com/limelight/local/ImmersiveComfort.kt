package com.limelight.local

import com.limelight.binding.video.XrShared
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One slider of the palette's 舒适 tab, which takes the 屏幕 tab's place while the picture is
 * round the viewer (a 180° / 360° 片源): what each viewer sets for their own eyes, since how much
 * of a round film's depth, its subtitles' distance and its tilt a pair of eyes takes in comfort
 * differs from one viewer to the next. Every value is a whole number of [step]s from 0, held to
 * [minSteps]..[maxSteps], so a value never drifts off its grid and a save reads back exactly;
 * every default is what the player did before the tab existed. The renderer holds each value to
 * the same range (immersiveSetComfort in xr_immersive.c, the IMMERSIVE_* limits in xr_shared.h).
 *
 * The rows, two pages of three with the fourth row the way to the other page:
 * - page 0, the eyes' focus: 字幕距离 (how far out the subtitles, notices and the panel hang;
 *   the depth the eyes converge on to read, which a film's own depth has to agree with),
 *   画面远近 (the two eyes' pictures turned apart or together, pushing the whole picture out or
 *   pulling it in) and 上下对齐 (the right eye's picture up or down against the left, for a film
 *   shot with the cameras not quite level). The last two only where there are two pictures.
 * - page 1, the viewer's posture: 画面高低 (the picture raised or lowered, for a viewer leaning
 *   back or looking down), 画面倾斜 (turned about the line of sight, for a horizon shot off level
 *   or a head on a pillow) and 操作时变暗 (how far the picture dims while the controls are up).
 */
enum class ImmersiveComfortRow(
    val page: Int,
    val row: Int,
    /** One step in the value's own unit: metres, degrees, or percent for the dim */
    val step: Float,
    val minSteps: Int,
    val maxSteps: Int,
    val defaultSteps: Int,
    /** Only for a picture with two eyes: 单眼 shows both eyes the one picture */
    val stereoOnly: Boolean,
    /** Where the steps are kept, for every round film (PaletteStore) */
    val prefKey: String,
) {
    UI_DIST(
        0, 0, 0.5f,
        stepsOf(XrShared.IMMERSIVE_UI_DIST_MIN_M, 0.5f),
        stepsOf(XrShared.IMMERSIVE_UI_DIST_MAX_M, 0.5f),
        stepsOf(XrShared.IMMERSIVE_UI_DIST_DEFAULT_M, 0.5f),
        false, "vr_palette_immersive_ui_dist_steps",
    ),
    PARALLAX(
        0, 1, 0.1f,
        -stepsOf(XrShared.IMMERSIVE_COMFORT_PARALLAX_MAX_DEG, 0.1f),
        stepsOf(XrShared.IMMERSIVE_COMFORT_PARALLAX_MAX_DEG, 0.1f),
        0, true, "vr_palette_immersive_parallax_steps",
    ),
    VERTICAL(
        0, 2, 0.05f,
        -stepsOf(XrShared.IMMERSIVE_COMFORT_VERTICAL_MAX_DEG, 0.05f),
        stepsOf(XrShared.IMMERSIVE_COMFORT_VERTICAL_MAX_DEG, 0.05f),
        0, true, "vr_palette_immersive_vertical_steps",
    ),
    PITCH(
        1, 0, 1f,
        -stepsOf(XrShared.IMMERSIVE_COMFORT_PITCH_MAX_DEG, 1f),
        stepsOf(XrShared.IMMERSIVE_COMFORT_PITCH_MAX_DEG, 1f),
        0, false, "vr_palette_immersive_pitch_steps",
    ),
    ROLL(
        1, 1, 0.5f,
        -stepsOf(XrShared.IMMERSIVE_COMFORT_ROLL_MAX_DEG, 0.5f),
        stepsOf(XrShared.IMMERSIVE_COMFORT_ROLL_MAX_DEG, 0.5f),
        0, false, "vr_palette_immersive_roll_steps",
    ),
    DIM(
        1, 2, 10f,
        0,
        stepsOf(XrShared.IMMERSIVE_DIM_MAX_PCT.toFloat(), 10f),
        stepsOf(XrShared.IMMERSIVE_DIM_DEFAULT_PCT.toFloat(), 10f),
        false, "vr_palette_immersive_dim_steps",
    );

    fun clamp(steps: Int): Int = steps.coerceIn(minSteps, maxSteps)

    /** The value [steps] stands for, in the row's own unit */
    fun valueOf(steps: Int): Float = clamp(steps) * step

    /** Where [steps] sits along the slider's track, 0..1 */
    fun fraction(steps: Int): Float = (clamp(steps) - minSteps).toFloat() / (maxSteps - minSteps)

    /** The steps at a place along the track, 0..1 */
    fun stepsAt(fraction: Float): Int {
        val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        return clamp(minSteps + (f * (maxSteps - minSteps)).roundToInt())
    }

    companion object {
        /** The 舒适 slider at a page's row, or null (the fourth row, the way to the other page) */
        @JvmStatic
        fun at(page: Int, row: Int): ImmersiveComfortRow? = entries.firstOrNull { it.page == page && it.row == row }

        /** The tab's pages: page 1's sliders behind page 0's 更多 row */
        const val PAGE_COUNT = 2

        /** The fourth row of each page, the way to the other page */
        const val NAV_ROW = 3
    }
}

private fun stepsOf(value: Float, step: Float): Int = (value / step).roundToInt()

/**
 * The 舒适 tab's values as whole steps (see [ImmersiveComfortRow]), global, kept for every round
 * film. The defaults are the player's own from before the tab.
 */
data class ImmersiveComfortSettings(
    val uiDistSteps: Int = ImmersiveComfortRow.UI_DIST.defaultSteps,
    val parallaxSteps: Int = ImmersiveComfortRow.PARALLAX.defaultSteps,
    val verticalSteps: Int = ImmersiveComfortRow.VERTICAL.defaultSteps,
    val pitchSteps: Int = ImmersiveComfortRow.PITCH.defaultSteps,
    val rollSteps: Int = ImmersiveComfortRow.ROLL.defaultSteps,
    val dimSteps: Int = ImmersiveComfortRow.DIM.defaultSteps,
) {
    fun steps(row: ImmersiveComfortRow): Int = row.clamp(
        when (row) {
            ImmersiveComfortRow.UI_DIST -> uiDistSteps
            ImmersiveComfortRow.PARALLAX -> parallaxSteps
            ImmersiveComfortRow.VERTICAL -> verticalSteps
            ImmersiveComfortRow.PITCH -> pitchSteps
            ImmersiveComfortRow.ROLL -> rollSteps
            ImmersiveComfortRow.DIM -> dimSteps
        },
    )

    /** These settings with [row] at [steps], held to its range */
    fun with(row: ImmersiveComfortRow, steps: Int): ImmersiveComfortSettings {
        val s = row.clamp(steps)
        return when (row) {
            ImmersiveComfortRow.UI_DIST -> copy(uiDistSteps = s)
            ImmersiveComfortRow.PARALLAX -> copy(parallaxSteps = s)
            ImmersiveComfortRow.VERTICAL -> copy(verticalSteps = s)
            ImmersiveComfortRow.PITCH -> copy(pitchSteps = s)
            ImmersiveComfortRow.ROLL -> copy(rollSteps = s)
            ImmersiveComfortRow.DIM -> copy(dimSteps = s)
        }
    }

    /** Every value held to its range (as read from a save) */
    fun clamped(): ImmersiveComfortSettings = ImmersiveComfortSettings(
        uiDistSteps = steps(ImmersiveComfortRow.UI_DIST),
        parallaxSteps = steps(ImmersiveComfortRow.PARALLAX),
        verticalSteps = steps(ImmersiveComfortRow.VERTICAL),
        pitchSteps = steps(ImmersiveComfortRow.PITCH),
        rollSteps = steps(ImmersiveComfortRow.ROLL),
        dimSteps = steps(ImmersiveComfortRow.DIM),
    )

    fun value(row: ImmersiveComfortRow): Float = row.valueOf(steps(row))

    /** What the renderer is sent (XrRenderer.setImmersiveComfort) */
    val uiDistM: Float get() = value(ImmersiveComfortRow.UI_DIST)
    val parallaxDeg: Float get() = value(ImmersiveComfortRow.PARALLAX)
    val verticalDeg: Float get() = value(ImmersiveComfortRow.VERTICAL)
    val pitchDeg: Float get() = value(ImmersiveComfortRow.PITCH)
    val rollDeg: Float get() = value(ImmersiveComfortRow.ROLL)
    val dimPct: Int get() = value(ImmersiveComfortRow.DIM).roundToInt()
}

/** The 舒适 tab's words, from strings_immersive.xml (Chinese defaults for tests). */
data class ImmersiveComfortStrings(
    val tab: String = "舒适",
    val rowUiDist: String = "字幕距离",
    val rowParallax: String = "画面远近",
    val rowVertical: String = "上下对齐",
    val rowPitch: String = "画面高低",
    val rowRoll: String = "画面倾斜",
    val rowDim: String = "操作时变暗",
    val more: String = "更多：高低 · 倾斜 · 变暗",
    val back: String = "返回",
    val monoReason: String = "单眼片源两眼看到同一幅画，无需调整",
    // A turn of 0: the picture as the film has it
    val none: String = "原样",
    val parallaxNear: String = "拉近 %s",
    val parallaxFar: String = "推远 %s",
    val verticalUp: String = "右眼上移 %s",
    val verticalDown: String = "右眼下移 %s",
    val pitchUp: String = "抬高 %s",
    val pitchDown: String = "降低 %s",
    val rollCw: String = "顺时针 %s",
    val rollCcw: String = "逆时针 %s",
    val dimOff: String = "不变暗",
)

object ImmersiveComfortFormat {

    /** The readout beside a 舒适 slider at [steps] */
    @JvmStatic
    fun format(row: ImmersiveComfortRow, steps: Int, s: ImmersiveComfortStrings = ImmersiveComfortStrings()): String {
        val v = row.valueOf(steps)
        return when (row) {
            ImmersiveComfortRow.UI_DIST -> String.format(Locale.US, "%.1f m", v)
            ImmersiveComfortRow.DIM -> if (v.roundToInt() <= 0) s.dimOff else "${v.roundToInt()}%"
            else -> {
                if (row.clamp(steps) == 0) return s.none
                val mag = degrees(row, abs(v))
                val template = when (row) {
                    // Apart pushes the picture out, together pulls it in
                    ImmersiveComfortRow.PARALLAX -> if (v > 0f) s.parallaxFar else s.parallaxNear
                    ImmersiveComfortRow.VERTICAL -> if (v > 0f) s.verticalUp else s.verticalDown
                    ImmersiveComfortRow.PITCH -> if (v > 0f) s.pitchUp else s.pitchDown
                    else -> if (v > 0f) s.rollCw else s.rollCcw
                }
                template.replace("%s", mag)
            }
        }
    }

    // As many places as the step has: 1° for 高低, 0.5° for 倾斜, 0.1° and 0.05° for the eyes
    private fun degrees(row: ImmersiveComfortRow, mag: Float): String = when (row) {
        ImmersiveComfortRow.PITCH -> "${mag.roundToInt()}°"
        ImmersiveComfortRow.VERTICAL -> String.format(Locale.US, "%.2f°", mag)
        else -> String.format(Locale.US, "%.1f°", mag)
    }
}
