package com.limelight.binding.video

import com.limelight.BuildConfig

/**
 * A debug build's distance for the panel the subtitles, the bar and the notices hang on with a
 * video round the viewer, from `debug.dreama.immersive.uidist` in metres, so the default 8 m
 * can be set against a stereo film's near subject on the headset (say 3.5 against 8). Read as
 * playback starts; native holds it within 2.5 to 12 m. A release build never reads it.
 */
object ImmersiveUiDist {
    const val PROP = "debug.dreama.immersive.uidist"

    /** Metres from the property's text; 0 (the default) for nothing, nonsense or not above 0 */
    @JvmStatic
    fun parseMeters(value: String?): Float {
        val m = value?.trim()?.toFloatOrNull() ?: return 0f
        return if (m.isFinite() && m > 0f) m else 0f
    }

    /** The property in a debug build, else 0 */
    @JvmStatic
    fun read(): Float {
        if (!BuildConfig.DEBUG) {
            return 0f
        }
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            val v = sp.getMethod("get", String::class.java, String::class.java)
                .invoke(null, PROP, "") as String?
            parseMeters(v)
        } catch (t: Throwable) {
            0f
        }
    }
}
