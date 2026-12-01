package com.limelight.local

import com.limelight.binding.video.XrShared
import com.limelight.local.PaletteController.RowControlKind
import com.limelight.local.stream.MapPrefsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palette's 舒适 tab, the 屏幕 tab's place while the picture is round the viewer: each
 * slider's range, default and step against the renderer's own limits, the readouts, the stick,
 * the drag, the reset, the two pages, the eye rows a 单眼 film has no use for, and the values
 * kept across films and launches.
 */
class ImmersiveComfortTest {

    private val tabScreen = XrShared.PALETTE_TAB_SCREEN

    private fun round(format: StereoSourceFormat = StereoSourceFormat.VR180,
                      layout180: ImmersiveLayout = ImmersiveLayout.SBS,
                      layout360: ImmersiveLayout = ImmersiveLayout.MONO,
                      global: GlobalPaletteSettings = GlobalPaletteSettings()): PaletteController {
        val c = PaletteController(initialGlobal = global)
        c.seedSourceShape(SourceShapeDefaults(format, layout180, layout360))
        c.selectTab(tabScreen)
        return c
    }

    private fun rowCentreY(row: Int): Float =
        XrShared.PALETTE_ROW_Y0 + row * XrShared.PALETTE_ROW_H + XrShared.PALETTE_ROW_H / 2f

    private fun click(c: PaletteController, px: Float, py: Float, clickState: Int = 1): PaletteActionResult =
        c.processFrameInput(true, false, false, false, px, py, clickState, 0, false, 0, 0)

    private fun sliderPx(fraction: Float): Float =
        XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + fraction * XrShared.PALETTE_SLIDER_W

    // ---- the rows themselves ----

    @Test
    fun everyDefaultIsWhatThePlayerDidBefore() {
        val k = ImmersiveComfortSettings()
        assertEquals(XrShared.IMMERSIVE_UI_DIST_DEFAULT_M, k.uiDistM, 1e-6f)
        assertEquals(8.0f, k.uiDistM, 1e-6f)
        assertEquals(0f, k.parallaxDeg, 0f)
        assertEquals(0f, k.verticalDeg, 0f)
        assertEquals(0f, k.pitchDeg, 0f)
        assertEquals(0f, k.rollDeg, 0f)
        assertEquals(XrShared.IMMERSIVE_DIM_DEFAULT_PCT, k.dimPct)
        assertEquals(60, k.dimPct)
    }

    @Test
    fun rangesAreTheRenderersOwnLimits() {
        fun ends(r: ImmersiveComfortRow) = r.valueOf(r.minSteps) to r.valueOf(r.maxSteps)
        assertEquals(XrShared.IMMERSIVE_UI_DIST_MIN_M to XrShared.IMMERSIVE_UI_DIST_MAX_M, ends(ImmersiveComfortRow.UI_DIST))
        assertEquals(2.5f to 12f, ends(ImmersiveComfortRow.UI_DIST))
        val p = ends(ImmersiveComfortRow.PARALLAX)
        assertEquals(-XrShared.IMMERSIVE_COMFORT_PARALLAX_MAX_DEG, p.first, 1e-5f)
        assertEquals(XrShared.IMMERSIVE_COMFORT_PARALLAX_MAX_DEG, p.second, 1e-5f)
        val v = ends(ImmersiveComfortRow.VERTICAL)
        assertEquals(-XrShared.IMMERSIVE_COMFORT_VERTICAL_MAX_DEG, v.first, 1e-5f)
        assertEquals(XrShared.IMMERSIVE_COMFORT_VERTICAL_MAX_DEG, v.second, 1e-5f)
        assertEquals(-XrShared.IMMERSIVE_COMFORT_PITCH_MAX_DEG to XrShared.IMMERSIVE_COMFORT_PITCH_MAX_DEG,
            ends(ImmersiveComfortRow.PITCH))
        assertEquals(-XrShared.IMMERSIVE_COMFORT_ROLL_MAX_DEG to XrShared.IMMERSIVE_COMFORT_ROLL_MAX_DEG,
            ends(ImmersiveComfortRow.ROLL))
        assertEquals(0f to XrShared.IMMERSIVE_DIM_MAX_PCT.toFloat(), ends(ImmersiveComfortRow.DIM))
        // The steps a viewer feels: 0.5 m, 0.1°, 0.05°, 1°, 0.5°, 10%
        assertEquals(listOf(0.5f, 0.1f, 0.05f, 1f, 0.5f, 10f), ImmersiveComfortRow.entries.map { it.step })
        assertEquals(listOf(19, 20, 40, 90, 40, 6), ImmersiveComfortRow.entries.map { it.maxSteps - it.minSteps })
        // Every default inside its range, and each row its own page and place
        for (r in ImmersiveComfortRow.entries) {
            assertTrue(r.name, r.defaultSteps in r.minSteps..r.maxSteps)
            assertEquals(r, ImmersiveComfortRow.at(r.page, r.row))
        }
        assertNull(ImmersiveComfortRow.at(0, ImmersiveComfortRow.NAV_ROW))
        assertNull(ImmersiveComfortRow.at(1, ImmersiveComfortRow.NAV_ROW))
        assertEquals(ImmersiveComfortRow.entries.size, ImmersiveComfortRow.entries.map { it.prefKey }.toSet().size)
    }

    @Test
    fun fractionAndStepsRoundTripOnTheGrid() {
        for (r in ImmersiveComfortRow.entries) {
            for (s in r.minSteps..r.maxSteps) {
                assertEquals("${r.name} $s", s, r.stepsAt(r.fraction(s)))
            }
            assertEquals(r.minSteps, r.stepsAt(-1f))
            assertEquals(r.maxSteps, r.stepsAt(2f))
            assertEquals(r.minSteps, r.stepsAt(Float.NaN))
            assertEquals(r.maxSteps, r.clamp(r.maxSteps + 100))
        }
        // The middle of a symmetric row is 原样
        assertEquals(0, ImmersiveComfortRow.PITCH.stepsAt(0.5f))
        assertEquals(0.5f, ImmersiveComfortRow.ROLL.fraction(0), 0f)
    }

    @Test
    fun readoutsSayWhichWayAndHowMuch() {
        val f = ImmersiveComfortFormat
        assertEquals("8.0 m", f.format(ImmersiveComfortRow.UI_DIST, 16))
        assertEquals("2.5 m", f.format(ImmersiveComfortRow.UI_DIST, 5))
        assertEquals("原样", f.format(ImmersiveComfortRow.PARALLAX, 0))
        assertEquals("推远 0.3°", f.format(ImmersiveComfortRow.PARALLAX, 3))
        assertEquals("拉近 1.0°", f.format(ImmersiveComfortRow.PARALLAX, -10))
        assertEquals("右眼上移 0.15°", f.format(ImmersiveComfortRow.VERTICAL, 3))
        assertEquals("右眼下移 0.05°", f.format(ImmersiveComfortRow.VERTICAL, -1))
        assertEquals("抬高 12°", f.format(ImmersiveComfortRow.PITCH, 12))
        assertEquals("降低 45°", f.format(ImmersiveComfortRow.PITCH, -45))
        assertEquals("顺时针 2.5°", f.format(ImmersiveComfortRow.ROLL, 5))
        assertEquals("逆时针 0.5°", f.format(ImmersiveComfortRow.ROLL, -1))
        assertEquals("原样", f.format(ImmersiveComfortRow.ROLL, 0))
        assertEquals("60%", f.format(ImmersiveComfortRow.DIM, 6))
        assertEquals("30%", f.format(ImmersiveComfortRow.DIM, 3))
        assertEquals("不变暗", f.format(ImmersiveComfortRow.DIM, 0))
        // Past the ends a readout is the end's
        assertEquals("12.0 m", f.format(ImmersiveComfortRow.UI_DIST, 99))
    }

    // ---- in the palette ----

    @Test
    fun aFlatFilmKeepsItsScreenTab() {
        val c = PaletteController()
        c.selectTab(tabScreen)
        assertFalse(c.immersiveActive)
        assertEquals(0, c.activePage)
        assertEquals(RowControlKind.SLIDER, c.rowKind(tabScreen, 0, 0))
        assertEquals(RowControlKind.FLOAT_SLIDER, c.rowKind(tabScreen, 0, 1))
        assertEquals(6, c.chipCount(tabScreen, 0, 3))
        // The stick's page step turns through Screen pages to the 「手模式」 page, not to a 舒适 page
        repeat(PaletteController.SCREEN_PAGE_HAND_MODE) { assertTrue(c.stepPage(-1).changed) }
        assertEquals(PaletteController.SCREEN_PAGE_HAND_MODE, c.screenPage)
        assertEquals(0, c.comfortPage)
        repeat(PaletteController.SCREEN_PAGE_HAND_MODE) { c.stepPage(1) }
        assertEquals(0, c.activePage)
        // A drag of the size row is the screen's, not 字幕距离
        val before = c.global.immersiveComfort
        c.handleSliderDrag(0, sliderPx(0.1f))
        assertEquals(before, c.global.immersiveComfort)
    }

    @Test
    fun roundTheViewerTheScreenTabIsComfort() {
        val c = round()
        assertTrue(c.immersiveActive)
        assertTrue(c.comfortStereo)
        assertEquals(0, c.activePage)
        for (row in 0..2) {
            assertEquals(RowControlKind.SLIDER, c.rowKind(tabScreen, 0, row))
            assertEquals(RowControlKind.SLIDER, c.rowKind(tabScreen, 1, row))
            assertTrue(c.isRowAdjustable(tabScreen, 0, row))
            assertTrue(c.isRowAdjustable(tabScreen, 1, row))
            assertFalse("at its default no reset", c.isRowResetVisible(tabScreen, 0, row))
            assertFalse(c.isRowResetVisible(tabScreen, 1, row))
        }
        // The fourth row is the way to the other page, no chips, no slider
        assertEquals(RowControlKind.NONE, c.rowKind(tabScreen, 0, 3))
        assertEquals(0, c.chipCount(tabScreen, 0, 3))
        assertFalse(c.isRowAdjustable(tabScreen, 0, 3))
        // The slider sits where its value is
        assertEquals(ImmersiveComfortRow.UI_DIST.fraction(16), c.sliderNormalized(tabScreen, 0, 0), 1e-6f)
        assertEquals(0.5f, c.sliderNormalized(tabScreen, 0, 1), 1e-6f)
        assertEquals(1f, c.sliderNormalized(tabScreen, 1, 2), 1e-6f)
    }

    @Test
    fun theStickStepsAndStopsAtTheEnds() {
        val c = round()
        val k0 = c.global.immersiveComfort
        // 字幕距离 one step nearer: saved, sent, a tick
        val near = c.stepRow(0, -1)
        assertTrue(near.changed)
        assertTrue(near.immersiveComfortChanged)
        assertTrue(near.saveGlobalSettings)
        assertEquals(XrShared.PALETTE_HAPTIC_TICK, near.hapticKind)
        assertEquals(7.5f, c.global.immersiveComfort.uiDistM, 1e-6f)
        assertTrue(c.isRowResetVisible(tabScreen, 0, 0))
        // Back onto the default lands on its detent
        val back = c.stepRow(0, 1)
        assertEquals(XrShared.PALETTE_HAPTIC_DETENT, back.hapticKind)
        assertEquals(k0, c.global.immersiveComfort)
        assertFalse(c.isRowResetVisible(tabScreen, 0, 0))
        // To the far end and past it
        assertTrue(c.stepRow(0, 100).changed)
        assertEquals(12f, c.global.immersiveComfort.uiDistM, 1e-6f)
        val limit = c.stepRow(0, 1)
        assertFalse(limit.changed)
        assertFalse(limit.immersiveComfortChanged)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, limit.hapticKind)
        // 画面远近 apart by 0.1°
        assertTrue(c.stepRow(1, 1).changed)
        assertEquals(0.1f, c.global.immersiveComfort.parallaxDeg, 1e-6f)
        assertEquals("推远 0.1°", c.formatComfortValue(ImmersiveComfortRow.PARALLAX))
        assertEquals(c.global.immersiveComfort.uiDistM, 12f, 1e-6f)
    }

    @Test
    fun aDragFollowsTheTrackAndAResetGoesHome() {
        val c = round()
        // Drag 上下对齐 to a quarter of its track: -0.5°
        val drag = c.handleSliderDrag(2, sliderPx(0.25f))
        assertTrue(drag.changed)
        assertTrue(drag.immersiveComfortChanged)
        assertEquals(-0.5f, c.global.immersiveComfort.verticalDeg, 1e-5f)
        // The same place again is nothing new
        assertFalse(c.handleSliderDrag(2, sliderPx(0.25f)).changed)
        // Through the middle lands on the detent
        assertEquals(XrShared.PALETTE_HAPTIC_DETENT, c.handleSliderDrag(2, sliderPx(0.5f)).hapticKind)
        c.handleSliderDrag(2, sliderPx(1f))
        assertEquals(1f, c.global.immersiveComfort.verticalDeg, 1e-5f)
        // Reset: home, with a click, no detent
        val reset = c.resetRow(2)
        assertTrue(reset.changed)
        assertTrue(reset.immersiveComfortChanged)
        assertTrue(reset.clickSound)
        assertEquals(XrShared.PALETTE_HAPTIC_TICK, reset.hapticKind)
        assertEquals(0f, c.global.immersiveComfort.verticalDeg, 0f)
        // A reset at home is nothing
        assertFalse(c.resetRow(2).changed)
    }

    @Test
    fun theHandModePageFollowsTheSliders() {
        val c = round()
        c.syncControllerLook(modelOn = true, hands = true)
        val linkX = (PaletteController.SCREEN_MORE_BTN_X0 + PaletteController.SCREEN_MORE_BTN_X1) * 0.5f
        val footerY = 740f
        val navX = XrShared.PALETTE_ROW_X + 120f
        // The 「手模式 ›」 link in the strip under the first page's 更多 row, which still answers
        assertEquals(PaletteHover.ScreenMoreFooter, c.hitTest(linkX, footerY))
        assertEquals(PaletteHover.Row(index = ImmersiveComfortRow.NAV_ROW),
            c.hitTest(navX, rowCentreY(ImmersiveComfortRow.NAV_ROW)))
        // What native is told of the page's rows: three sliders on full tracks, and row 3,
        // which the link's upper part lies over, nothing to adjust or drag, so native hands a
        // press on the link up as a click where it was (test_palette.c
        // testHandModeLinkPressIsAClickWherePressed presses it with this mask)
        assertEquals(0x077, c.nativeRowMask())

        // As the render thread's drain hands it over: the click where native resolved it, the
        // cursor since gone on to the 更多 row (a press held and let go a little off)
        val d = PaletteDrainedInput()
        d.open = true
        d.inputFresh = true
        d.clickState = 1
        d.clickX = linkX
        d.clickY = footerY
        d.hoverX = navX
        d.hoverY = rowCentreY(ImmersiveComfortRow.NAV_ROW)
        val open = applyDrainedPaletteInput(c, d)!!
        assertTrue(open.changed)
        assertFalse(open.handModeChanged)
        assertEquals(PaletteController.COMFORT_PAGE_HAND_MODE, c.comfortPage)
        assertEquals(PaletteController.COMFORT_PAGE_HAND_MODE, c.activePage)
        assertTrue(c.onHandModePage)
        // The flat 屏幕 tab keeps its own page
        assertEquals(0, c.screenPage)
        click(c, -1f, -1f, 0)

        // The 屏幕 tab's page: one chip row [开] [关] and nothing else to adjust
        val page = PaletteController.COMFORT_PAGE_HAND_MODE
        assertTrue(c.isRowAdjustable(tabScreen, page, 0))
        assertFalse(c.isRowAdjustable(tabScreen, page, 1))
        assertFalse(c.isRowAdjustable(tabScreen, page, 2))
        assertFalse(c.isRowAdjustable(tabScreen, page, 3))
        assertEquals(RowControlKind.CHIPS, c.rowKind(tabScreen, page, 0))
        assertEquals(2, c.chipCount(tabScreen, page, 0))
        assertEquals(0f, c.sliderNormalized(tabScreen, page, 0), 0f)
        assertEquals(0x001, c.nativeRowMask())
        assertNotEquals(PaletteHover.ScreenMoreFooter, c.hitTest(linkX, footerY))

        // 关 draws the controller, the reset and the stick bring the hands back
        val offX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + XrShared.PALETTE_CTRL_W - 40).toFloat()
        val off = click(c, offX, rowCentreY(0))
        assertTrue(off.handModeChanged)
        assertTrue(c.controllerModelOn)
        assertFalse(c.controllerHands)
        assertTrue(c.isRowResetVisible(tabScreen, page, 0))
        click(c, -1f, -1f, 0)
        assertTrue(c.stepRow(0, -1).handModeChanged)
        assertTrue(c.controllerHands)
        assertFalse(c.isRowResetVisible(tabScreen, page, 0))
        // A drag there is nothing
        assertFalse(c.handleSliderDrag(0, sliderPx(0.5f)).changed)

        // 返回 goes back to the first page, not on to the second
        assertTrue(click(c, navX, rowCentreY(ImmersiveComfortRow.NAV_ROW)).changed)
        assertEquals(0, c.comfortPage)
        assertFalse(c.onHandModePage)
        click(c, -1f, -1f, 0)
        // The second page has no link
        c.stepPage(-1)
        assertEquals(1, c.comfortPage)
        assertNotEquals(PaletteHover.ScreenMoreFooter, c.hitTest(linkX, footerY))
        // None of it touched the comfort values
        assertEquals(ImmersiveComfortSettings(), c.global.immersiveComfort)
        // Leaving the tab starts it on its first page again
        c.stepPage(-1)
        c.selectTab(XrShared.PALETTE_TAB_3D)
        c.selectTab(tabScreen)
        assertEquals(0, c.comfortPage)
    }

    @Test
    fun theFourthRowAndTheStickTurnThePage() {
        val c = round()
        // 更多 on page 0
        val more = click(c, XrShared.PALETTE_ROW_X + 120f, rowCentreY(ImmersiveComfortRow.NAV_ROW))
        assertTrue(more.changed)
        assertEquals(1, c.comfortPage)
        assertEquals(1, c.activePage)
        // Page 1's rows are 高低, 倾斜, 变暗
        assertTrue(c.stepRow(0, 3).changed)
        assertEquals(3f, c.global.immersiveComfort.pitchDeg, 0f)
        assertTrue(c.stepRow(2, -6).changed)
        assertEquals(0, c.global.immersiveComfort.dimPct)
        assertEquals("不变暗", c.formatComfortValue(ImmersiveComfortRow.DIM))
        // Let go of the click before the next
        click(c, -1f, -1f, 0)
        // 返回 on page 1
        assertTrue(click(c, XrShared.PALETTE_ROW_X + 120f, rowCentreY(ImmersiveComfortRow.NAV_ROW)).changed)
        assertEquals(0, c.comfortPage)
        // The stick: down to page 1, then the 「手模式」 page, down again is the end, up back
        assertTrue(c.stepPage(-1).changed)
        assertEquals(1, c.comfortPage)
        assertTrue(c.stepPage(-1).changed)
        assertEquals(PaletteController.COMFORT_PAGE_HAND_MODE, c.comfortPage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(-1).hapticKind)
        assertTrue(c.stepPage(1).changed)
        assertTrue(c.stepPage(1).changed)
        assertEquals(0, c.comfortPage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(1).hapticKind)
        // Leaving the tab starts it on page 0 again
        c.stepPage(-1)
        c.selectTab(XrShared.PALETTE_TAB_3D)
        assertEquals(0, c.comfortPage)
    }

    @Test
    fun aMonoFilmsEyeRowsSayWhy() {
        val c = round(StereoSourceFormat.VR360, layout360 = ImmersiveLayout.MONO)
        assertTrue(c.immersiveActive)
        assertFalse(c.comfortStereo)
        val reason = c.immersiveStrings.comfort.monoReason
        assertEquals(reason, c.comfortDisabledMessage(ImmersiveComfortRow.PARALLAX))
        assertEquals(reason, c.comfortDisabledMessage(ImmersiveComfortRow.VERTICAL))
        assertNull(c.comfortDisabledMessage(ImmersiveComfortRow.UI_DIST))
        assertNull(c.comfortDisabledMessage(ImmersiveComfortRow.PITCH))
        assertTrue(c.isRowAdjustable(tabScreen, 0, 0))
        assertFalse(c.isRowAdjustable(tabScreen, 0, 1))
        assertFalse(c.isRowAdjustable(tabScreen, 0, 2))
        assertTrue(c.isRowAdjustable(tabScreen, 1, 0))
        // The stick and a drag do nothing there, the value kept for a 双眼 film
        assertFalse(c.stepRow(1, 1).changed)
        assertFalse(c.handleSliderDrag(1, sliderPx(0.9f)).changed)
        assertEquals(0f, c.global.immersiveComfort.parallaxDeg, 0f)
        // A value set on a 双眼 film is kept, though not offered for reset here
        val set = GlobalPaletteSettings(immersiveComfort = ImmersiveComfortSettings(parallaxSteps = 4))
        val m = round(StereoSourceFormat.VR360, layout360 = ImmersiveLayout.MONO, global = set)
        assertFalse(m.isRowResetVisible(tabScreen, 0, 1))
        assertEquals(4, m.global.immersiveComfort.parallaxSteps)
        // 左右 makes it two eyes again
        val sbs = round(StereoSourceFormat.VR360, layout360 = ImmersiveLayout.SBS, global = set)
        assertTrue(sbs.comfortStereo)
        assertTrue(sbs.isRowResetVisible(tabScreen, 0, 1))
    }

    @Test
    fun theDrawnSheetChangesWithEachValueAndThePage() {
        val c = round()
        val h0 = c.renderHash()
        c.stepRow(0, -1)
        val h1 = c.renderHash()
        assertNotEquals(h0, h1)
        c.stepPage(-1)
        val h2 = c.renderHash()
        assertNotEquals(h1, h2)
        c.stepRow(1, 1)
        assertNotEquals(h2, c.renderHash())
    }

    @Test
    fun theDockAboveThePaletteIsNoneOfItsRows() {
        val c = round()
        // A palette point above its top edge is the dock's (LocalPlayerXR), not a row's
        assertEquals(PaletteHover.None, c.hitTest(400f, -120f))
        val r = click(c, 400f, -120f)
        assertFalse(r.changed)
        assertEquals(ImmersiveComfortSettings(), c.global.immersiveComfort)
    }

    // ---- kept ----

    @Test
    fun valuesAreKeptForEveryFilmAndHeldToRange() {
        val store = MapPrefsStore()
        assertEquals(ImmersiveComfortSettings(), PaletteStore.readImmersiveComfort(store))
        val k = ImmersiveComfortSettings(uiDistSteps = 7, parallaxSteps = -3, verticalSteps = 2,
            pitchSteps = 20, rollSteps = -4, dimSteps = 2)
        PaletteStore.saveGlobal(store, GlobalPaletteSettings(immersiveComfort = k))
        assertEquals(k, PaletteStore.readImmersiveComfort(store))
        assertEquals(k, PaletteStore.readGlobal(store).immersiveComfort)
        assertEquals(3.5f, PaletteStore.readGlobal(store).immersiveComfort.uiDistM, 1e-6f)
        // A value off its range (an older or tampered save) is held to it
        store.edit().putInt(ImmersiveComfortRow.PITCH.prefKey, 500)
            .putInt(ImmersiveComfortRow.UI_DIST.prefKey, -9).apply()
        val read = PaletteStore.readImmersiveComfort(store)
        assertEquals(45f, read.pitchDeg, 0f)
        assertEquals(2.5f, read.uiDistM, 0f)
        // The palette's change is the one saved
        val c = round(global = PaletteStore.readGlobal(store))
        c.stepPage(-1)
        assertTrue(c.stepRow(1, 1).saveGlobalSettings)
        PaletteStore.saveGlobal(store, c.global)
        assertEquals(-1.5f, PaletteStore.readGlobal(store).immersiveComfort.rollDeg, 1e-6f)
    }
}
