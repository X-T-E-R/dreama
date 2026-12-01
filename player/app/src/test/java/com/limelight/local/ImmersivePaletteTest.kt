package com.limelight.local

import com.limelight.binding.video.XrShared
import com.limelight.local.PaletteController.RowControlKind
import com.limelight.local.stream.DepthStrength
import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palette with a round 片源 (180° / 360°): the 片源 row's five chips, the 立体 row that takes
 * the depth row's place, the rows a round picture has no use for, and the per-video choices kept.
 */
class ImmersivePaletteTest {

    private val tab3d = XrShared.PALETTE_TAB_3D
    private val tabScreen = XrShared.PALETTE_TAB_SCREEN

    private fun seeded(format: StereoSourceFormat, layout180: ImmersiveLayout = ImmersiveLayout.SBS,
                       layout360: ImmersiveLayout = ImmersiveLayout.MONO,
                       video: VideoPaletteOverrides = VideoPaletteOverrides()): PaletteController {
        val c = PaletteController(initialVideo = video, danmakuSupported = true)
        c.seedSourceShape(SourceShapeDefaults(format, layout180, layout360))
        return c
    }

    @Test
    fun sourceRowHasFiveChipsAndAFlatVideoKeepsItsRows() {
        val c = PaletteController()
        // Flat Tab 0 Page 0 preserves 3D深度 / 出屏焦点 / 头显超分 / 渲染端;
        // Flat Tab 0 Page 1 holds 远程超分(6项) / 远程插帧(2项) / 空洞修复(2项);
        // Flat Tab 0 Page 2 holds 片源(5项) / 漂浮感 / 层次.
        assertEquals(6, c.chipCount(tab3d, PaletteController.TAB3D_PAGE_ENHANCE, 0))
        assertEquals(5, c.chipCount(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 0))
        assertFalse(c.immersiveActive)
        assertEquals(ImmersiveMode.FLAT, c.immersiveMode())
        assertEquals(RowControlKind.FLOAT_SLIDER, c.rowKind(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 1))
        assertEquals(0, c.chipCount(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 1))
        assertTrue(c.isRowAdjustable(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 2))
        assertTrue(c.isRowAdjustable(tabScreen, 0, 3))
        assertNull(c.environmentDisabledMessage)
    }

    @Test
    fun autoPutsARoundFilmRoundTheViewerWithTheDepthOff() {
        val c = seeded(StereoSourceFormat.VR180)
        assertTrue(c.immersiveActive)
        assertNull(c.video.sourceFormat)
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_180, ImmersiveLayout.SBS), c.immersiveMode())
        assertEquals(DepthStrength.OFF, c.effectiveStrength)
        assertFalse(c.computeStereoParams(null).on)
        assertEquals(StereoSourceFormat.VR180, c.computeStereoParams(null).sourceFormat)
        // The rows a round picture has no use for say why
        val s = c.immersiveStrings
        assertEquals(s.strengthReason, c.strengthDisabledMessage)
        assertFalse(c.isRowAdjustable(tab3d, 0, 0))
        // The last row is how the picture goes up (标准 / 兼容), not the screen's 层次
        assertTrue(c.isRowAdjustable(tab3d, 0, 3))
        assertEquals(2, c.chipCount(tab3d, 0, 3))
        assertEquals(s.screenReason, c.screenSizeDisabledMessage)
        assertEquals(s.screenReason, c.screenDistDisabledMessage)
        assertEquals(s.screenReason, c.curvatureDisabledMessage)
        assertEquals(s.environmentReason, c.environmentDisabledMessage)
        // The 屏幕 tab is 舒适 round the viewer (ImmersiveComfortTest): its sliders, then the
        // way to its second page
        for (row in 0..2) assertTrue(c.isRowAdjustable(tabScreen, 0, row))
        assertFalse(c.isRowAdjustable(tabScreen, 0, 3))
        // The depth row is the eyes' packing
        assertEquals(RowControlKind.CHIPS, c.rowKind(tab3d, 0, 2))
        assertEquals(3, c.chipCount(tab3d, 0, 2))
        assertTrue(c.isRowAdjustable(tab3d, 0, 2))
        assertFalse(c.isRowResetVisible(tab3d, 0, 2))
        // The bar is drawn as for a 16:9 film
        assertEquals(16f / 9f, PaletteController.effectiveVideoAspect(5760, 2880, StereoSourceFormat.VR180), 1e-3f)
    }

    @Test
    fun packingIsChosenPerVideoAndResetToAutos() {
        val c = seeded(StereoSourceFormat.VR180)
        val ou = c.selectChip(2, ImmersiveLayout.OU.ordinal)
        assertTrue(ou.changed)
        assertTrue(ou.sourceFormatChanged)
        assertTrue(ou.saveVideoOverrides)
        assertEquals(ImmersiveLayout.OU, c.video.immersiveLayout)
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_180, ImmersiveLayout.OU), c.immersiveMode())
        assertTrue(c.isRowResetVisible(tab3d, 0, 2))
        // Choosing 自动's own packing clears the choice
        assertTrue(c.selectChip(2, ImmersiveLayout.SBS.ordinal).changed)
        assertNull(c.video.immersiveLayout)
        assertFalse(c.isRowResetVisible(tab3d, 0, 2))
        // The same again is nothing
        assertFalse(c.selectChip(2, ImmersiveLayout.SBS.ordinal).changed)
        // Reset
        c.selectChip(2, ImmersiveLayout.MONO.ordinal)
        assertEquals(ImmersiveLayout.MONO, c.video.immersiveLayout)
        val reset = c.resetRow(2)
        assertTrue(reset.sourceFormatChanged)
        assertNull(c.video.immersiveLayout)
        assertEquals(ImmersiveLayout.SBS, c.effectiveImmersiveLayout)
    }

    @Test
    fun stickStepsThroughThePackingsAndStopsAtTheEnds() {
        val c = seeded(StereoSourceFormat.VR360)
        assertEquals(ImmersiveLayout.MONO, c.effectiveImmersiveLayout)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(2, -1).hapticKind)
        assertTrue(c.stepRow(2, 1).changed)
        assertEquals(ImmersiveLayout.SBS, c.effectiveImmersiveLayout)
        assertTrue(c.stepRow(2, 5).changed)
        assertEquals(ImmersiveLayout.OU, c.effectiveImmersiveLayout)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(2, 1).hapticKind)
        // Dragging the row does nothing: it is chips
        assertFalse(c.handleSliderDrag(2, 300f).changed)
    }

    @Test
    fun sourceRowReachesTheRoundChoicesAndBack() {
        val c = PaletteController()
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) } // Flat Tab 0 Page 2: Row 0 = 片源
        val r = c.selectChip(0, StereoSourceFormat.VR360.ordinal)
        assertTrue(r.sourceFormatChanged)
        assertEquals(StereoSourceFormat.VR360, c.video.sourceFormat)
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_360, ImmersiveLayout.MONO), c.immersiveMode())
        // In immersive mode Tab 0 is single-page with Row 1 = 片源; switching to OU returns to flat Page 2 (Row 0 = 片源)
        c.selectChip(1, StereoSourceFormat.OU.ordinal)
        assertFalse(c.immersiveActive)
        assertTrue(c.stepRow(0, 1).changed)
        assertEquals(StereoSourceFormat.VR180, c.effectiveSourceFormat)
        assertTrue(c.immersiveActive)
        assertTrue(c.stepRow(1, 1).changed)
        assertEquals(StereoSourceFormat.VR360, c.effectiveSourceFormat)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(1, 1).hapticKind)
        // Back to flat: the screen's rows come back
        c.selectChip(1, StereoSourceFormat.SBS.ordinal)
        assertFalse(c.immersiveActive)
        assertEquals(ImmersiveMode.FLAT, c.immersiveMode())
        assertEquals(RowControlKind.FLOAT_SLIDER, c.rowKind(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 1))
        assertTrue(c.isRowAdjustable(tabScreen, 0, 3))
    }

    @Test
    fun viewersAutoGoesOverARoundSeed() {
        val c = seeded(StereoSourceFormat.VR180)
        assertTrue(c.selectChip(1, StereoSourceFormat.AUTO.ordinal).sourceFormatChanged)
        assertEquals(StereoSourceFormat.AUTO, c.video.sourceFormat)
        assertFalse(c.immersiveActive)
        // Seeded again (the tracks are read): the viewer's choice stays
        c.seedSourceShape(SourceShapeDefaults(StereoSourceFormat.VR360))
        assertEquals(StereoSourceFormat.AUTO, c.effectiveSourceFormat)
        // Row reset on Flat Tab 0 Page 2 Row 0 (片源) goes back to what 自动 picks
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) }
        c.resetRow(0)
        assertEquals(StereoSourceFormat.VR360, c.effectiveSourceFormat)
    }

    @Test
    fun reseedingChangesThePackingAutoGives() {
        val c = seeded(StereoSourceFormat.VR180)
        assertEquals(ImmersiveLayout.SBS, c.effectiveImmersiveLayout)
        c.seedSourceShape(SourceShapeDefaults(StereoSourceFormat.VR180, layout180 = ImmersiveLayout.OU))
        assertEquals(ImmersiveLayout.OU, c.effectiveImmersiveLayout)
        // A packing the viewer chose stays over it
        c.selectChip(2, ImmersiveLayout.MONO.ordinal)
        c.seedSourceShape(SourceShapeDefaults(StereoSourceFormat.VR180, layout180 = ImmersiveLayout.SBS))
        assertEquals(ImmersiveLayout.MONO, c.effectiveImmersiveLayout)
    }

    @Test
    fun danmakuIsOffRoundTheViewer() {
        val c = seeded(StereoSourceFormat.VR360)
        assertTrue(c.global.danmakuOn)
        // Turning it off says so as for a flat film
        assertEquals(c.strings.toastDanmakuOff, c.toggleDanmakuQuick().toastMessage)
        // Turning it on says it stays hidden here (the setting is for every film)
        val on = c.toggleDanmakuQuick()
        assertTrue(on.changed)
        assertTrue(c.global.danmakuOn)
        assertEquals(c.immersiveStrings.toastDanmakuHidden, on.toastMessage)
    }

    @Test
    fun roundChoicesAreKeptPerVideo() {
        val store = MapPrefsStore()
        val key = PaletteStore.videoKey("local", "vr-trip", null)
        val c = PaletteController(initialVideo = PaletteStore.readVideoOverrides(store, key))
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) } // Flat Tab 0 Page 2: Row 0 = 片源
        c.selectChip(0, StereoSourceFormat.VR180.ordinal)
        c.selectChip(2, ImmersiveLayout.OU.ordinal)
        PaletteStore.saveVideoOverrides(store, key, c.video)

        val back = PaletteStore.readVideoOverrides(store, key)
        assertEquals(StereoSourceFormat.VR180, back.sourceFormat)
        assertEquals(ImmersiveLayout.OU, back.immersiveLayout)
        val again = PaletteController(initialVideo = back)
        assertEquals(ImmersiveMode(XrShared.IMMERSIVE_PROJ_180, ImmersiveLayout.OU), again.immersiveMode())

        // Another video does not see it
        assertNull(PaletteStore.readVideoOverrides(store, PaletteStore.videoKey("local", "other", null)).immersiveLayout)

        // Cleared, it is gone from the store
        again.resetRow(2)
        PaletteStore.saveVideoOverrides(store, key, again.video)
        assertNull(PaletteStore.readVideoOverrides(store, key).immersiveLayout)
        assertEquals(StereoSourceFormat.VR180, PaletteStore.readVideoOverrides(store, key).sourceFormat)
    }
}
