package com.limelight.local

import com.limelight.binding.video.XrShared
import com.limelight.local.PaletteController.RowControlKind
import com.limelight.local.danmaku.DanmakuSessionManager
import com.limelight.local.danmaku.DanmakuSettings
import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The review of round-the-viewer playback: the 3D tab's 显示方式 row (the way out for a headset
 * that takes the sphere and shows nothing), kept for the device; when a new picture starts the
 * session again; and danmaku stood down round the viewer.
 */
class ImmersiveReviewFixesTest {

    private val tab3d = XrShared.PALETTE_TAB_3D

    private fun round(format: StereoSourceFormat = StereoSourceFormat.VR180,
                      global: GlobalPaletteSettings = GlobalPaletteSettings()): PaletteController {
        val c = PaletteController(initialGlobal = global, danmakuSupported = true)
        c.seedSourceShape(SourceShapeDefaults(format))
        return c
    }

    @Test
    fun displayRowTakesTheLayerRowsPlaceRoundTheViewer() {
        val c = round()
        assertTrue(c.immersiveActive)
        assertEquals(RowControlKind.CHIPS, c.rowKind(tab3d, 0, 3))
        assertEquals(2, c.chipCount(tab3d, 0, 3))
        assertTrue(c.isRowAdjustable(tab3d, 0, 3))
        assertFalse(c.isRowResetVisible(tab3d, 0, 3))
        assertFalse(c.global.immersiveOwnPass)

        // 兼容: kept for the device, and the session is told with the stereo
        val compat = c.selectChip(3, 1)
        assertTrue(compat.changed)
        assertTrue(compat.stereoChanged)
        assertTrue(compat.saveGlobalSettings)
        assertFalse(compat.saveVideoOverrides)
        assertEquals(XrShared.PALETTE_HAPTIC_TICK, compat.hapticKind)
        assertTrue(c.global.immersiveOwnPass)
        assertTrue(c.isRowResetVisible(tab3d, 0, 3))
        // The same again is nothing
        assertFalse(c.selectChip(3, 1).changed)
        // The 层次 it stands in for is untouched
        assertEquals(DepthLayerLevel.OFF, c.global.depthLayer)

        // Reset is 标准
        val reset = c.resetRow(3)
        assertTrue(reset.stereoChanged)
        assertFalse(c.global.immersiveOwnPass)
        assertFalse(c.isRowResetVisible(tab3d, 0, 3))
    }

    @Test
    fun stickStepsBetweenStandardAndCompatAndStopsAtTheEnds() {
        val c = round(StereoSourceFormat.VR360)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(3, -1).hapticKind)
        assertTrue(c.stepRow(3, 1).changed)
        assertTrue(c.global.immersiveOwnPass)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(3, 1).hapticKind)
        assertTrue(c.stepRow(3, -1).changed)
        assertFalse(c.global.immersiveOwnPass)
    }

    @Test
    fun aFlatFilmKeepsItsLayerRow() {
        // Chosen round the viewer, then a flat film: the row is 层次 again, its four chips
        // the depth layer's and its reset the layer's
        val c = round(global = GlobalPaletteSettings(immersiveOwnPass = true))
        assertTrue(c.isRowResetVisible(tab3d, 0, 3))
        c.selectChip(1, StereoSourceFormat.SBS.ordinal)
        assertFalse(c.immersiveActive)
        // Flat Tab 0 Page 2 Row 2 is 层次 (4 chips), completely decoupled from immersiveOwnPass
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) }
        assertEquals(4, c.chipCount(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 2))
        assertFalse(c.isRowResetVisible(tab3d, PaletteController.TAB3D_PAGE_SOURCE, 2))
        c.selectChip(2, DepthLayerLevel.MEDIUM.ordinal)
        assertEquals(DepthLayerLevel.MEDIUM, c.global.depthLayer)
        assertTrue(c.global.immersiveOwnPass)
        c.resetRow(2)
        assertEquals(DepthLayerLevel.OFF, c.global.depthLayer)
        assertTrue(c.global.immersiveOwnPass)
    }

    @Test
    fun displayChoiceRedrawsTheSheet() {
        val c = round()
        val before = c.renderHash()
        c.selectChip(3, 1)
        assertNotEquals(before, c.renderHash())
    }

    @Test
    fun displayChoiceIsKeptForTheDevice() {
        val store = MapPrefsStore()
        assertFalse(PaletteStore.readGlobal(store).immersiveOwnPass)
        PaletteStore.saveGlobal(store, PaletteStore.readGlobal(store).copy(immersiveOwnPass = true))
        assertTrue(store.getBoolean(PaletteStore.KEY_IMMERSIVE_OWN_PASS, false))
        assertTrue(PaletteStore.readGlobal(store).immersiveOwnPass)
        // Every round film starts with it
        assertTrue(round(StereoSourceFormat.VR360, PaletteStore.readGlobal(store)).global.immersiveOwnPass)
        PaletteStore.saveGlobal(store, PaletteStore.readGlobal(store).copy(immersiveOwnPass = false))
        assertFalse(PaletteStore.readGlobal(store).immersiveOwnPass)
    }

    @Test
    fun aMuchBiggerFlatPictureStartsTheSessionAgain() {
        // Another shape: as before
        assertTrue(LocalPlayerXR.relaunchForSize(1920, 1080, 1440, 1080, false, false))
        assertTrue(LocalPlayerXR.relaunchForSize(5760, 2880, 1920, 1080, true, false))
        // Same shape, about the same size: no
        assertFalse(LocalPlayerXR.relaunchForSize(1920, 1080, 1920, 1080, false, false))
        // 720p session, 1080p episode (2.25x the pixels): flat starts again, round does not
        // (round the viewer the session sizes its picture to the film itself)
        assertTrue(LocalPlayerXR.relaunchForSize(1920, 1080, 1280, 720, false, false))
        assertFalse(LocalPlayerXR.relaunchForSize(5760, 2880, 3840, 1920, true, false))
        assertTrue(LocalPlayerXR.relaunchForSize(5760, 2880, 3840, 1920, false, false))
        // A little bigger, or smaller: no
        assertFalse(LocalPlayerXR.relaunchForSize(2048, 1152, 1920, 1080, false, false))
        assertFalse(LocalPlayerXR.relaunchForSize(1280, 720, 3840, 2160, false, false))
        // Once a launch, and never without sizes
        assertFalse(LocalPlayerXR.relaunchForSize(3840, 2160, 1280, 720, false, true))
        assertFalse(LocalPlayerXR.relaunchForSize(1920, 1080, 4, 3, false, true))
        assertFalse(LocalPlayerXR.relaunchForSize(0, 0, 1920, 1080, false, false))
        assertFalse(LocalPlayerXR.relaunchForSize(1920, 1080, 0, 1080, false, false))
    }

    @Test
    fun danmakuStandDownRoundTheViewer() {
        val on = DanmakuSettings(on = true, opacityPct = 70)
        val stood = DanmakuSessionManager.effectiveSettings(on, true)
        assertFalse(stood.on)
        // Everything else is as given, so it comes back as it was
        assertEquals(on.copy(on = false), stood)
        assertSame(on, DanmakuSessionManager.effectiveSettings(on, false))
        val off = DanmakuSettings(on = false)
        assertSame(off, DanmakuSessionManager.effectiveSettings(off, true))

        assertFalse(DanmakuSessionManager.fetchPausedFor(false, false, false))
        assertTrue(DanmakuSessionManager.fetchPausedFor(false, false, true))
        assertTrue(DanmakuSessionManager.fetchPausedFor(true, false, false))
        assertTrue(DanmakuSessionManager.fetchPausedFor(false, true, false))
    }
}
