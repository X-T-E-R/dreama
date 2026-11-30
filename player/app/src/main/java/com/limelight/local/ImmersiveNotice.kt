package com.limelight.local

/**
 * When the notice that 自动 has put a video round the viewer is said. Over a round picture a
 * notice dims the picture and pulls the eyes in off it to read, so one that only informs is
 * said the first time a run of the app puts a 180 picture round the viewer and the first time
 * it puts a 360 one, and not again for every video after: by then it is known how a round
 * picture is brought to the front. Pure Kotlin, so it is checked under JVM tests.
 */
class ImmersiveNoticePolicy {
    private val said = HashSet<StereoSourceFormat>()

    /** Whether to say it now, for a video 自动 has shown as [format]; true once per projection. */
    @Synchronized
    fun take(format: StereoSourceFormat): Boolean = format.isImmersive && said.add(format)

    companion object {
        /** The app's own, so a run of the app says each once however many videos it opens */
        @JvmField
        val PROCESS = ImmersiveNoticePolicy()
    }
}
