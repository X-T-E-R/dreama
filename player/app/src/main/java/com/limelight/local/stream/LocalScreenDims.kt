package com.limelight.local.stream

import android.content.SharedPreferences
import com.limelight.binding.video.ScreenReadout
import com.limelight.preferences.PreferenceConfiguration
import kotlin.math.roundToInt

/**
 * The local placement's distance and flat width as stored: the decimetre keys, and the
 * centimetre keys beside them (ScreenReadout.localCentimetres). Every path that reads or writes
 * them goes through here (2D Settings, the palette, the renderer's saved placement), so none can
 * write one without the other or read the decimetres where the centimetres hold: a 0.54 m screen
 * read back as 0.5 m and sized 30 deg came back 33.4 deg.
 */
object LocalScreenDims {
    private const val KEY_DIST_DM = PreferenceConfiguration.VR_LOCAL_DISTANCE_PREF_STRING
    private const val KEY_SIZE_DM = PreferenceConfiguration.VR_LOCAL_SCREEN_SIZE_PREF_STRING
    private const val KEY_DIST_CM = PreferenceConfiguration.VR_LOCAL_DISTANCE_CM_PREF_STRING
    private const val KEY_SIZE_CM = PreferenceConfiguration.VR_LOCAL_SCREEN_SIZE_CM_PREF_STRING
    private const val KEY_NOMINAL_MM = PreferenceConfiguration.VR_LOCAL_NOMINAL_WIDTH_MM_PREF_STRING

    private fun dm(has: Boolean, raw: Int, fallbackDm: Int, lo: Int, hi: Int): Int =
        (if (has) raw else fallbackDm).coerceIn(lo, hi)

    // ---- reading ----------------------------------------------------------------------------

    /** Whether the local placement has been stored at all (else it follows the streaming keys). */
    @JvmStatic
    fun stored(store: PrefsStore): Boolean = store.contains(KEY_DIST_DM) || store.contains(KEY_SIZE_DM)

    /** The local distance in decimetres, as the decimetre-only readers see it. */
    @JvmStatic
    fun distDm(store: PrefsStore, fallbackDm: Int): Int = dm(
        store.contains(KEY_DIST_DM), store.getInt(KEY_DIST_DM, fallbackDm), fallbackDm,
        ScreenReadout.MIN_SCREEN_DIST_DM, ScreenReadout.MAX_SCREEN_DIST_DM,
    )

    /** The local flat width in decimetres, as the decimetre-only readers see it. */
    @JvmStatic
    fun sizeDm(store: PrefsStore, fallbackDm: Int): Int = dm(
        store.contains(KEY_SIZE_DM), store.getInt(KEY_SIZE_DM, fallbackDm), fallbackDm,
        ScreenReadout.MIN_SCREEN_SIZE_DM, ScreenReadout.MAX_SCREEN_SIZE_DM,
    )

    /** The local distance in centimetres; fallbackDm where none is stored. */
    @JvmStatic
    fun distCm(store: PrefsStore, fallbackDm: Int): Int = ScreenReadout.clampLocalDistCm(
        ScreenReadout.localCentimetres(
            distDm(store, fallbackDm), store.contains(KEY_DIST_CM), store.getInt(KEY_DIST_CM, 0),
        ),
    )

    /** The local flat width in centimetres; fallbackDm where none is stored. */
    @JvmStatic
    fun sizeCm(store: PrefsStore, fallbackDm: Int): Int = ScreenReadout.clampLocalSizeCm(
        ScreenReadout.localCentimetres(
            sizeDm(store, fallbackDm), store.contains(KEY_SIZE_CM), store.getInt(KEY_SIZE_CM, 0),
        ),
    )

    @JvmStatic
    fun distDm(prefs: SharedPreferences, fallbackDm: Int): Int = dm(
        prefs.contains(KEY_DIST_DM), prefs.getInt(KEY_DIST_DM, fallbackDm), fallbackDm,
        ScreenReadout.MIN_SCREEN_DIST_DM, ScreenReadout.MAX_SCREEN_DIST_DM,
    )

    @JvmStatic
    fun sizeDm(prefs: SharedPreferences, fallbackDm: Int): Int = dm(
        prefs.contains(KEY_SIZE_DM), prefs.getInt(KEY_SIZE_DM, fallbackDm), fallbackDm,
        ScreenReadout.MIN_SCREEN_SIZE_DM, ScreenReadout.MAX_SCREEN_SIZE_DM,
    )

    @JvmStatic
    fun distCm(prefs: SharedPreferences, fallbackDm: Int): Int = ScreenReadout.clampLocalDistCm(
        ScreenReadout.localCentimetres(
            distDm(prefs, fallbackDm), prefs.contains(KEY_DIST_CM), prefs.getInt(KEY_DIST_CM, 0),
        ),
    )

    @JvmStatic
    fun sizeCm(prefs: SharedPreferences, fallbackDm: Int): Int = ScreenReadout.clampLocalSizeCm(
        ScreenReadout.localCentimetres(
            sizeDm(prefs, fallbackDm), prefs.contains(KEY_SIZE_CM), prefs.getInt(KEY_SIZE_CM, 0),
        ),
    )

    /**
     * The nominal width stored with the placement (ScreenReadout.nominalWidthFor), in millimetres;
     * 0 where none is (a save from before it was kept, or 2D Settings' own), for the width stored
     * above to stand for it. Checked once when a playback starts: by native against the screen as
     * it was put back (screenNominalWidthForPlacement), by the palette against the size and
     * distance stored with it (PaletteStore.readGlobal).
     */
    @JvmStatic
    fun nominalWidthMm(store: PrefsStore): Int =
        if (store.contains(KEY_NOMINAL_MM)) store.getInt(KEY_NOMINAL_MM, 0).coerceAtLeast(0) else 0

    @JvmStatic
    fun nominalWidthMm(prefs: SharedPreferences): Int =
        if (prefs.contains(KEY_NOMINAL_MM)) prefs.getInt(KEY_NOMINAL_MM, 0).coerceAtLeast(0) else 0

    // ---- writing: both keys from the one value ----------------------------------------------

    private fun nominalMm(meters: Float): Int =
        if (meters.isFinite() && meters > 0f) {
            (meters.coerceIn(ScreenReadout.NOMINAL_MIN_W, ScreenReadout.NOMINAL_MAX_W) * 1000f).roundToInt()
        } else 0

    @JvmStatic
    fun putNominalWidthM(store: PrefsStore, meters: Float) = store.putInt(KEY_NOMINAL_MM, nominalMm(meters))

    @JvmStatic
    fun putNominalWidthM(editor: SharedPreferences.Editor, meters: Float): SharedPreferences.Editor =
        editor.putInt(KEY_NOMINAL_MM, nominalMm(meters))

    private fun distPair(cm: Int): IntArray {
        val c = ScreenReadout.clampLocalDistCm(cm)
        return intArrayOf(
            (c / 10f).roundToInt().coerceIn(ScreenReadout.MIN_SCREEN_DIST_DM, ScreenReadout.MAX_SCREEN_DIST_DM),
            c,
        )
    }

    private fun sizePair(cm: Int): IntArray {
        val c = ScreenReadout.clampLocalSizeCm(cm)
        return intArrayOf(
            (c / 10f).roundToInt().coerceIn(ScreenReadout.MIN_SCREEN_SIZE_DM, ScreenReadout.MAX_SCREEN_SIZE_DM),
            c,
        )
    }

    @JvmStatic
    fun putDistCm(store: PrefsStore, cm: Int) {
        val p = distPair(cm)
        store.putInt(KEY_DIST_DM, p[0])
        store.putInt(KEY_DIST_CM, p[1])
    }

    @JvmStatic
    fun putSizeCm(store: PrefsStore, cm: Int) {
        val p = sizePair(cm)
        store.putInt(KEY_SIZE_DM, p[0])
        store.putInt(KEY_SIZE_CM, p[1])
    }

    @JvmStatic
    fun putDistM(store: PrefsStore, meters: Float) = putDistCm(store, (meters * 100f).roundToInt())

    @JvmStatic
    fun putSizeM(store: PrefsStore, meters: Float) = putSizeCm(store, (meters * 100f).roundToInt())

    @JvmStatic
    fun putDistM(editor: SharedPreferences.Editor, meters: Float): SharedPreferences.Editor {
        val p = distPair((meters * 100f).roundToInt())
        return editor.putInt(KEY_DIST_DM, p[0]).putInt(KEY_DIST_CM, p[1])
    }

    @JvmStatic
    fun putSizeM(editor: SharedPreferences.Editor, meters: Float): SharedPreferences.Editor {
        val p = sizePair((meters * 100f).roundToInt())
        return editor.putInt(KEY_SIZE_DM, p[0]).putInt(KEY_SIZE_CM, p[1])
    }
}
