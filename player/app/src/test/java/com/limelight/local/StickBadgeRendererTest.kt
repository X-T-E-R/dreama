package com.limelight.local

import com.limelight.binding.video.XrShared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StickBadgeRendererTest {

    @Test
    fun idleStateCentersDotAndUsesDefaultTextColors() {
        val st = StickBadgeRenderer.evaluateState(0.0f, 0.0f, 0)
        assertEquals(0.0f, st.dotNormX, 1e-5f)
        assertEquals(0.0f, st.dotNormY, 1e-5f)
        assertFalse(st.farActive)
        assertFalse(st.nearActive)
        assertFalse(st.shrinkActive)
        assertFalse(st.enlargeActive)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.farColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.nearColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.shrinkColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.enlargeColor)
    }

    @Test
    fun deflectedStickHighlightsActiveDirectionsAndClampsDiagonalDotToUnitDisc() {
        // Push up (+Y = 推远) and right (+X = 放大) simultaneously
        val diag = StickBadgeRenderer.evaluateState(0.9f, 0.9f, 0)
        assertTrue(diag.farActive)
        assertTrue(diag.enlargeActive)
        assertFalse(diag.nearActive)
        assertFalse(diag.shrinkActive)
        assertEquals(StickBadgeRenderer.COLOR_AMBER, diag.farColor)
        assertEquals(StickBadgeRenderer.COLOR_AMBER, diag.enlargeColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, diag.nearColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, diag.shrinkColor)

        val norm = kotlin.math.sqrt(diag.dotNormX * diag.dotNormX + diag.dotNormY * diag.dotNormY)
        assertEquals(1.0f, norm, 1e-4f)
        assertTrue(diag.dotNormX > 0.7f)
        assertTrue(diag.dotNormY > 0.7f)

        // Push down (-Y = 推近) and left (-X = 缩小)
        val bl = StickBadgeRenderer.evaluateState(-0.6f, -0.5f, 0)
        assertTrue(bl.nearActive)
        assertTrue(bl.shrinkActive)
        assertEquals(StickBadgeRenderer.COLOR_AMBER, bl.nearColor)
        assertEquals(StickBadgeRenderer.COLOR_AMBER, bl.shrinkColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, bl.farColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, bl.enlargeColor)
    }

    @Test
    fun limitsDimAffectedLabelsWithLimitColorEvenWhilePushed() {
        val mask = XrShared.STICK_BADGE_LIMIT_FAR or XrShared.STICK_BADGE_LIMIT_ENLARGE
        val st = StickBadgeRenderer.evaluateState(0.8f, 0.8f, mask)
        assertTrue(st.farAtLimit)
        assertTrue(st.enlargeAtLimit)
        assertFalse(st.nearAtLimit)
        assertFalse(st.shrinkAtLimit)
        // Limit color takes precedence over accent highlight and is translucent (dimmed)
        assertEquals(StickBadgeRenderer.COLOR_LIMIT, st.farColor)
        assertEquals(StickBadgeRenderer.COLOR_LIMIT, st.enlargeColor)
        val limitAlpha = (StickBadgeRenderer.COLOR_LIMIT ushr 24) and 0xFF
        val textAlpha = (StickBadgeRenderer.COLOR_TEXT ushr 24) and 0xFF
        assertTrue("Limit color must be dimmed relative to default label", limitAlpha < textAlpha)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.nearColor)
        assertEquals(StickBadgeRenderer.COLOR_TEXT, st.shrinkColor)
    }

    @Test
    fun signatureDeduplicatesSubStepNoiseAndInvalidatesOnMeaningfulChange() {
        val sIdle = StickBadgeRenderer.packSignature(0.0f, 0.0f, 0)
        val sTinyNoise = StickBadgeRenderer.packSignature(0.01f, -0.01f, 0)
        assertEquals(sIdle, sTinyNoise)

        val sPush = StickBadgeRenderer.packSignature(0.0f, 0.5f, 0)
        assertNotEquals(sIdle, sPush)

        val sPushLimit = StickBadgeRenderer.packSignature(0.0f, 0.5f, XrShared.STICK_BADGE_LIMIT_FAR)
        assertNotEquals(sPush, sPushLimit)
    }

    @Test
    fun a11BadgeTextUsesSameFontFamilyAndPaintFlagsAsPaletteRenderer() {
        assertEquals(PaletteRenderer.TEXT_PAINT_FLAGS, StickBadgeRenderer.TEXT_PAINT_FLAGS)
        assertEquals(PaletteRenderer.TEXT_FONT_FAMILY_NAME, StickBadgeRenderer.TEXT_FONT_FAMILY_NAME)
    }
}
