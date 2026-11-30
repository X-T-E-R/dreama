package com.limelight.binding.video

import org.junit.Assert.assertEquals
import org.junit.Test

class ImmersiveUiDistTest {
    @Test
    fun metresAsWritten() {
        assertEquals(3.5f, ImmersiveUiDist.parseMeters("3.5"), 0f)
        assertEquals(8f, ImmersiveUiDist.parseMeters("8"), 0f)
        assertEquals(4f, ImmersiveUiDist.parseMeters(" 4 "), 0f)
        // Out of the native range is still passed on: native holds it there
        assertEquals(40f, ImmersiveUiDist.parseMeters("40"), 0f)
    }

    @Test
    fun anythingElseIsTheDefault() {
        assertEquals(0f, ImmersiveUiDist.parseMeters(null), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters(""), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("   "), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("far"), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("3.5m"), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("0"), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("-2"), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("NaN"), 0f)
        assertEquals(0f, ImmersiveUiDist.parseMeters("Infinity"), 0f)
    }

    @Test
    fun theProperty() {
        assertEquals("debug.dreama.immersive.uidist", ImmersiveUiDist.PROP)
    }
}
