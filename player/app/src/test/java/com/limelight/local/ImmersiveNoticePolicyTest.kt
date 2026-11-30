package com.limelight.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notice that 自动 put a video round the viewer (ImmersiveNotice.kt): said the first time a
 * run of the app shows each projection, not for every video after, and never for a flat one.
 */
class ImmersiveNoticePolicyTest {

    @Test
    fun saidOnceForEachProjection() {
        val p = ImmersiveNoticePolicy()
        assertTrue(p.take(StereoSourceFormat.VR180))
        assertFalse(p.take(StereoSourceFormat.VR180))
        assertFalse(p.take(StereoSourceFormat.VR180))
        // 360 is a picture of its own, with its own first time
        assertTrue(p.take(StereoSourceFormat.VR360))
        assertFalse(p.take(StereoSourceFormat.VR360))
        assertFalse(p.take(StereoSourceFormat.VR180))
    }

    @Test
    fun neverForAFlatPicture() {
        val p = ImmersiveNoticePolicy()
        for (f in StereoSourceFormat.entries) {
            if (!f.isImmersive) {
                assertFalse(f.name, p.take(f))
                assertFalse(f.name, p.take(f))
            }
        }
        // And a flat one spends nothing of the round ones' first time
        assertTrue(p.take(StereoSourceFormat.VR180))
        assertTrue(p.take(StereoSourceFormat.VR360))
    }

    @Test
    fun eachPolicyKeepsItsOwnCount() {
        val a = ImmersiveNoticePolicy()
        val b = ImmersiveNoticePolicy()
        assertTrue(a.take(StereoSourceFormat.VR180))
        assertTrue(b.take(StereoSourceFormat.VR180))
        assertNotNull(ImmersiveNoticePolicy.PROCESS)
    }
}
