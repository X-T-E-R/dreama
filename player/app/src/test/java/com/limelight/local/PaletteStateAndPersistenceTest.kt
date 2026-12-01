package com.limelight.local

import com.limelight.binding.video.ScreenReadout
import com.limelight.binding.video.XrShared
import com.limelight.local.danmaku.DanmakuBackingMode
import com.limelight.local.danmaku.DanmakuPosition
import com.limelight.local.stream.DepthStrength
import com.limelight.local.stream.LocalScreenDims
import com.limelight.local.stream.MapPrefsStore
import com.limelight.local.stream.PaletteHand
import com.limelight.local.stream.StreamSettingsMapper
import com.limelight.local.stream.VrEnvironmentPreset
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.headset.HeadsetProfile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for G2 VR Quick Palette state machine, 1024x768 layout hit-testing,
 * per-video vs global persistence isolation, TransportBar 「调整」/「弹」 buttons,
 * bitmap subtitle switching, and 2D Settings hand-swap preference.
 */
class PaletteStateAndPersistenceTest {

    @Test
    fun allFourTabsAndDanmakuSecondaryPageResetOnTabSwitch() {
        val c = PaletteController(danmakuSupported = true)
        assertEquals(XrShared.PALETTE_TAB_3D, c.activeTab)

        // Step right through all 4 tabs; pushing past last tab fires limit haptic
        assertTrue(c.stepTab(1).changed)
        assertEquals(XrShared.PALETTE_TAB_SCREEN, c.activeTab)
        assertTrue(c.stepTab(1).changed)
        assertEquals(XrShared.PALETTE_TAB_DANMAKU, c.activeTab)

        // Enter Danmaku Page 2 via stick-Y down (-1)
        val pageRes = c.stepPage(-1)
        assertTrue(pageRes.changed)
        assertEquals(1, c.danmakuPage)

        // Leaving Danmaku tab resets danmakuPage back to 0 (§6.3)
        assertTrue(c.stepTab(1).changed)
        assertEquals(XrShared.PALETTE_TAB_SUBTITLE, c.activeTab)
        assertEquals(0, c.danmakuPage)

        // Pushing right past Tab 3 clamps and emits limit haptic
        val limit = c.stepTab(1)
        assertFalse(limit.changed)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, limit.hapticKind)
    }

    @Test
    fun tab3dStrengthIsPerVideoWithFirstChangeToastAndResetToSettingsDefault() {
        val globalStore = MapPrefsStore()
        val videoStore = MapPrefsStore()
        StreamSettingsMapper.setDepthStrength(globalStore, DepthStrength.SOFT)

        val g = PaletteStore.readGlobal(globalStore)
        assertEquals(DepthStrength.SOFT, g.defaultStrength)

        // Tab 0 Page 0 Row 0 is the nonlinear 0.0x-5.0x multiplier slider,
        // Row 1 is popout offset (-1.0..+1.0), Row 2 is 4K strategy, Row 3 is Render Engine
        val keyA = PaletteStore.videoKey("local", "movieA", null)
        val cA = PaletteController(g, PaletteStore.readVideoOverrides(videoStore, keyA))
        assertEquals(5, cA.effectiveDepthMultTenths) // SOFT maps to 0.5x
        assertTrue(cA.isRowResetVisible(XrShared.PALETTE_TAB_3D, 0, 0)) // != 1.0x default

        assertEquals(0.0f, PaletteController.sliderPosToMult(0.0f), 1e-4f)
        assertEquals(1.0f, PaletteController.sliderPosToMult(0.40f), 1e-4f)
        assertEquals(1.5f, PaletteController.sliderPosToMult(0.60f), 1e-4f)
        assertEquals(5.0f, PaletteController.sliderPosToMult(1.00f), 1e-4f)
        assertEquals(0.40f, PaletteController.multToSliderPos(1.0f), 1e-4f)
        assertEquals(0.60f, PaletteController.multToSliderPos(1.5f), 1e-4f)
        assertEquals(1.0f, PaletteController.sliderPosToMult(0.412f), 1e-4f)

        val rStep = cA.stepDepthMultiplier(15) // 0.5x -> 2.0x
        assertTrue(rStep.stereoChanged)
        assertEquals(20, cA.effectiveDepthMultTenths)
        assertEquals(2.0f * XrShared.DEPTH_MULT_UNIT_SEP, cA.computeStereoParams(null).separation, 1e-5f)

        val rReset = cA.resetRow(0)
        assertTrue(rReset.stereoChanged)
        assertEquals(10, cA.effectiveDepthMultTenths)
        assertEquals(1.0f * XrShared.DEPTH_MULT_UNIT_SEP, cA.computeStereoParams(null).separation, 1e-5f)
        assertFalse(cA.isRowResetVisible(XrShared.PALETTE_TAB_3D, 0, 0))
    }

    @Test
    fun tab3dSourceFloatAndLayerControlsAndResetBehavior() {
        val c = PaletteController()
        // Page 0: Row 2 (4K strategy) & Row 3 (Render Engine)
        assertTrue(c.global.proxy4kFusion)
        val rNative = c.selectChip(2, 1)
        assertTrue(rNative.proxy4kChanged)
        assertFalse(c.global.proxy4kFusion)
        c.resetRow(2)
        assertTrue(c.global.proxy4kFusion)

        val rRemote = c.selectChip(3, 1)
        assertTrue(rRemote.renderEngineChanged)
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2, c.global.renderEngine)
        c.resetRow(3)
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL, c.global.renderEngine)

        // Page 1: Row 0 远程超分 (6 chips), Row 1 远程插帧 (2 chips), Row 2 空洞修复 (2 chips), Row 3 split nav
        c.stepPage(-1)
        assertEquals(PaletteController.TAB3D_PAGE_ENHANCE, c.tab3dPage)
        assertEquals(6, c.chipCount(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 0))
        assertEquals(2, c.chipCount(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 1))
        assertEquals(2, c.chipCount(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 2))
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 0))
        val hashBeforeVsr = c.renderHash()
        val rVsr = c.selectChip(0, 3) // live_action
        assertTrue(rVsr.offloadParamsChanged)
        assertTrue(rVsr.saveGlobalSettings)
        assertEquals("live_action", c.global.offloadVsrMode)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 0))
        assertNotEquals(hashBeforeVsr, c.renderHash())
        assertTrue(c.stepRow(0, 1).offloadParamsChanged) // live_action -> anime
        assertEquals("anime", c.global.offloadVsrMode)
        c.resetRow(0)
        assertEquals("off", c.global.offloadVsrMode)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 0))

        val rVfi = c.selectChip(1, 1) // rife_2x
        assertTrue(rVfi.offloadParamsChanged)
        assertEquals("rife_2x", c.global.offloadVfiMode)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 1))
        c.resetRow(1)
        assertEquals("off", c.global.offloadVfiMode)

        val rInpaint = c.selectChip(2, 1) // inpaint ON
        assertTrue(rInpaint.offloadParamsChanged)
        assertTrue(c.global.offloadInpaint)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_ENHANCE, 2))
        c.resetRow(2)
        assertFalse(c.global.offloadInpaint)

        // Page 2: Row 0 Source Auto / SBS / OU, Row 1 Float, Row 2 Layer
        c.stepPage(-1)
        assertEquals(PaletteController.TAB3D_PAGE_SOURCE, c.tab3dPage)
        assertEquals(StereoSourceFormat.AUTO, c.effectiveSourceFormat)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))
        val sbs = c.selectChip(0, StereoSourceFormat.SBS.ordinal)
        assertTrue(sbs.sourceFormatChanged)
        assertEquals(XrShared.STEREO_SRC_SBS, c.computeStereoParams(null).sourceFormat.nativeCode)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))
        c.resetRow(0)
        assertEquals(StereoSourceFormat.AUTO, c.effectiveSourceFormat)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))

        // Row 1: §6.13 percentage Float pop-out (default 35% + Auto ON, readout toast on change)
        assertEquals("35%", c.formatFloatValue())
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 1))
        val stepUp = c.stepRow(1, 2) // 35% -> 45%
        assertEquals("45%", c.formatFloatValue())
        assertTrue(stepUp.floatOrLayerChanged)
        assertNotNull(stepUp.toastMessage)
        assertTrue(stepUp.toastMessage!!.contains("漂浮感 45%"))
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 1))

        // Click "自动" chip on Row 1 to toggle floatAuto OFF while preserving 45%
        val autoChipX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + 30).toFloat()
        val row1Y = (XrShared.PALETTE_ROW_Y0 + 1 * XrShared.PALETTE_ROW_H + 74).toFloat()
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = autoChipX, hoverY = row1Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertFalse(c.global.floatAuto)
        assertEquals("45%", c.formatFloatValue())
        c.stepRow(1, -9) // 45% -> 0% (贴屏)
        assertEquals("贴屏", c.formatFloatValue())

        // Reset Row 1 restores Auto @ 35%
        c.resetRow(1)
        assertTrue(c.global.floatAuto)
        assertEquals(35, c.global.floatPct)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 1))

        // Row 2: Layer depth (OFF/SHALLOW/MEDIUM/DEEP) defaults to OFF (depthLocal 1.0)
        assertEquals(DepthLayerLevel.OFF, c.global.depthLayer)
        assertEquals(1.0f, c.computeStereoParams(null).depthLocal, 1e-4f)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 2))
        val deepRes = c.stepRow(2, 3)
        assertEquals(DepthLayerLevel.DEEP, c.global.depthLayer)
        assertTrue(deepRes.floatOrLayerChanged)
        assertTrue(deepRes.toastMessage!!.contains("层次 深"))
        assertEquals(2.0f, c.computeStereoParams(null).depthLocal, 1e-4f)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 2))
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(2, 1).hapticKind)
        c.resetRow(2)
        assertEquals(DepthLayerLevel.OFF, c.global.depthLayer)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 2))

        // Fresh store defaults to OFF, stamps migration flag, and preserves subsequent user choice
        val layerStore = MapPrefsStore()
        assertEquals(DepthLayerLevel.OFF, PaletteStore.readGlobal(layerStore).depthLayer)
        assertTrue(layerStore.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))
        PaletteStore.saveGlobal(
            layerStore,
            PaletteStore.readGlobal(layerStore).copy(depthLayer = DepthLayerLevel.MEDIUM),
        )
        assertEquals(DepthLayerLevel.MEDIUM, PaletteStore.readGlobal(layerStore).depthLayer)
    }

    @Test
    fun depthLayerOneTimeMigrationResetsLegacyMediumToOffAndPreservesOtherChoices() {
        // 1. Existing install with stored MEDIUM and unset migration flag -> resets to OFF once
        val legacyMedium = MapPrefsStore()
        legacyMedium.putInt(PaletteStore.KEY_DEPTH_LAYER, DepthLayerLevel.MEDIUM.ordinal)
        assertFalse(legacyMedium.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))
        assertEquals(DepthLayerLevel.OFF, PaletteStore.readGlobal(legacyMedium).depthLayer)
        assertTrue(legacyMedium.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))
        assertEquals(DepthLayerLevel.OFF.ordinal, legacyMedium.getInt(PaletteStore.KEY_DEPTH_LAYER, -1))

        // After migration flag is set, an explicit user switch back to MEDIUM persists
        PaletteStore.saveGlobal(
            legacyMedium,
            PaletteStore.readGlobal(legacyMedium).copy(depthLayer = DepthLayerLevel.MEDIUM),
        )
        assertEquals(DepthLayerLevel.MEDIUM, PaletteStore.readGlobal(legacyMedium).depthLayer)

        // 2. Existing installs with SHALLOW or DEEP are untouched, flag still stamped
        val legacyShallow = MapPrefsStore()
        legacyShallow.putInt(PaletteStore.KEY_DEPTH_LAYER, DepthLayerLevel.SHALLOW.ordinal)
        assertEquals(DepthLayerLevel.SHALLOW, PaletteStore.readGlobal(legacyShallow).depthLayer)
        assertTrue(legacyShallow.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))

        val legacyDeep = MapPrefsStore()
        legacyDeep.putInt(PaletteStore.KEY_DEPTH_LAYER, DepthLayerLevel.DEEP.ordinal)
        assertEquals(DepthLayerLevel.DEEP, PaletteStore.readGlobal(legacyDeep).depthLayer)
        assertTrue(legacyDeep.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))

        // 3. Fresh install stamps the flag too, so a later MEDIUM selection is never reverted
        val fresh = MapPrefsStore()
        assertEquals(DepthLayerLevel.OFF, PaletteStore.readGlobal(fresh).depthLayer)
        assertTrue(fresh.getBoolean(PaletteStore.KEY_DEPTH_LAYER_MIGRATED_V1, false))
        fresh.putInt(PaletteStore.KEY_DEPTH_LAYER, DepthLayerLevel.MEDIUM.ordinal)
        assertEquals(DepthLayerLevel.MEDIUM, PaletteStore.readGlobal(fresh).depthLayer)
    }

    @Test
    fun tabScreenSizeDistanceCurvatureAndEnvironmentRules() {
        val c = PaletteController(cylinderSupported = true)
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)

        // Default 50° 中 (§3.8 / §6.12), 3.0 m, 0% 平面, 透视 -> all reset buttons hidden
        assertEquals("50° 中", c.formatSizeValue())
        assertEquals("3.0 m", c.formatDistValue())
        assertEquals("平面", c.formatCurveValue())
        for (r in 0..3) {
            assertFalse("row $r reset should be hidden at default", c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, r))
        }

        // Step size up to 62° 大 detent -> detent haptic
        c.stepRow(0, 11) // 61°
        assertEquals("61°", c.formatSizeValue())
        val detentHit = c.stepRow(0, 1) // 62° 大
        assertEquals("62° 大", c.formatSizeValue())
        assertEquals(XrShared.PALETTE_HAPTIC_DETENT, detentHit.hapticKind)

        // Curvature 5% steps
        c.stepRow(2, 9) // 45%
        assertEquals(45, c.global.screenCurvaturePct)
        assertEquals("45%", c.formatCurveValue())
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 2))
        assertEquals(0xF, c.activeRowMask())

        // Row 3 exposes 6 direct environment chips: 巨幕厅(0) / 家庭厅(1) / 星夜湖(2) / 赛博厅(3) / 暗透视(4) / 纯黑(5)
        val rGrand = c.selectChip(3, 0)
        assertTrue(rGrand.environmentChanged)
        assertEquals(PaletteEnvironment.THEATER, c.global.environment)
        assertEquals(PreferenceConfiguration.VR_ENV_GRAND_CINEMA, c.global.roomEnvId)
        assertNull(c.screenSizeDisabledMessage)
        assertNull(c.screenDistDisabledMessage)
        assertNull(c.curvatureDisabledMessage)
        assertEquals(62f, c.global.screenFovDeg, 0.01f)
        assertEquals(45, c.global.screenCurvaturePct)
        assertEquals(0xF, c.activeRowMask())

        // Direct switching between cinema halls updates roomEnvId immediately
        assertTrue(c.selectChip(3, 2).environmentChanged)
        assertEquals(PreferenceConfiguration.VR_ENV_MOONLIT_LAKE, c.global.roomEnvId)
        assertTrue(c.selectChip(3, 3).environmentChanged)
        assertEquals(PreferenceConfiguration.VR_ENV_SYNTHWAVE, c.global.roomEnvId)

        // Chip 4 = 暗透视 (DIM), Chip 5 = 纯黑 (VOID)
        assertTrue(c.selectChip(3, 4).environmentChanged)
        assertEquals(PaletteEnvironment.DIM, c.global.environment)
        assertNull(c.screenSizeDisabledMessage)
        assertNull(c.screenDistDisabledMessage)
        assertNull(c.curvatureDisabledMessage)
        assertEquals(45, c.global.screenCurvaturePct)
        assertEquals(0xF, c.activeRowMask())
        c.cylinderSupported = false
        assertEquals("这台头显不支持曲面", c.curvatureDisabledMessage)
        assertEquals(0xB, c.activeRowMask())
        // Tab 1 Page 1 exposes 4 halls (Row 0), 4 seats (Row 1), 4 aspect ratios (Row 2), split nav (Row 3)
        c.stepPage(-1)
        assertEquals(1, c.screenPage)
        assertTrue(c.selectChip(0, 1).environmentChanged)
        assertEquals(PreferenceConfiguration.VR_ENV_HOME_THEATER, c.global.roomEnvId)
        val rFront = c.selectChip(1, 1)
        assertTrue(rFront.seatPresetChanged)
        assertEquals(XrShared.CINEMA_SEAT_PRESET_FRONT, c.global.seatPreset)
        val rRecline = c.selectChip(1, 3)
        assertTrue(rRecline.seatPresetChanged)
        assertEquals(XrShared.CINEMA_SEAT_PRESET_RECLINE, c.global.seatPreset)
        c.resetRow(1)
        assertEquals(XrShared.CINEMA_SEAT_PRESET_CENTER, c.global.seatPreset)

        // Page 2 is the Quest 3S keymap cheat sheet, Page 3 is Hand Mode (SCREEN_PAGE_HAND_MODE)
        c.stepPage(-1)
        assertEquals(2, c.screenPage)
        c.stepPage(-1)
        assertEquals(PaletteController.SCREEN_PAGE_HAND_MODE, c.screenPage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(-1).hapticKind)
    }

    @Test
    fun tabDanmakuUnsupportedFailedOffAndThreePages() {
        // 1. F3: Row 0 is Position (上方/下方/跨屏/屏内 in order); Row 1 is Toggle (or unsupported banner).
        //    Source without DANMAKU capability shows banner on Row 1 while keeping Row 0 Position & Row 2 Opacity LIVE!
        val noDm = PaletteController(danmakuSupported = false)
        noDm.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertEquals(0b0101, noDm.activeRowMask()) // Row 0 Position & Row 2 Opacity LIVE; Row 1 banner disabled!
        val yRes = noDm.toggleDanmakuQuick()
        assertEquals("这个片源没有弹幕", yRes.toastMessage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, yRes.hapticKind)

        // 2. Source with DANMAKU capability, load failed -> Retry clickable
        val failed = PaletteController(danmakuSupported = true, danmakuLoadFailed = true)
        failed.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertEquals(0, failed.activeRowMask())
        val retryX = XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 50f
        val row0Y = XrShared.PALETTE_ROW_Y0 + 74f
        val retryRes = failed.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = retryX, hoverY = row0Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(retryRes.danmakuRetryRequested)
        assertFalse(failed.danmakuLoadFailed)

        // 3. Normal Danmaku tab: Page 0 (常用) -> Page 1 (弹幕区) -> Page 2 (外观)
        val dm = PaletteController(danmakuSupported = true)
        dm.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertEquals(0b0111, dm.activeRowMask()) // rows 0,1,2 adjustable; row 3 is nav
        assertEquals(DanmakuPosition.ABOVE, dm.global.danmakuPosition)

        // F3 + Part B: Row 0 Position chip order is strictly 上方 (0), 下方 (1), 环绕 (2), 跨屏 (3), 屏内 (4)
        assertEquals(
            listOf(
                DanmakuPosition.ABOVE,
                DanmakuPosition.BELOW,
                DanmakuPosition.SURROUND,
                DanmakuPosition.CROSS,
                DanmakuPosition.INSIDE,
            ),
            PaletteController.DANMAKU_POS_CHIP_ORDER.toList(),
        )
        dm.selectChip(0, 1) // chip 1 -> BELOW
        assertEquals(DanmakuPosition.BELOW, dm.global.danmakuPosition)
        dm.selectChip(0, 2) // chip 2 -> SURROUND
        assertEquals(DanmakuPosition.SURROUND, dm.global.danmakuPosition)
        dm.selectChip(0, 3) // chip 3 -> CROSS
        assertEquals(DanmakuPosition.CROSS, dm.global.danmakuPosition)
        dm.selectChip(0, 4) // chip 4 -> INSIDE
        assertEquals(DanmakuPosition.INSIDE, dm.global.danmakuPosition)
        dm.selectChip(0, 0) // chip 0 -> ABOVE
        assertEquals(DanmakuPosition.ABOVE, dm.global.danmakuPosition)

        val toggleOff = dm.toggleDanmakuQuick()
        assertEquals("弹幕 已关", toggleOff.toastMessage)
        assertFalse(dm.global.danmakuOn)
        assertEquals(0b0010, dm.activeRowMask()) // Row 1 (toggle) active; Rows 0, 2, 3 disabled!

        val toggleOn = dm.toggleDanmakuQuick()
        assertEquals("弹幕 已开", toggleOn.toastMessage)
        assertTrue(dm.global.danmakuOn)

        // Opacity 20..100% step 10%
        dm.stepRow(2, -2) // 80 -> 60
        assertEquals(60, dm.global.danmakuOpacityPct)
        assertTrue(dm.isRowResetVisible(XrShared.PALETTE_TAB_DANMAKU, 0, 2))

        // Enter Page 1 (弹幕区) -> verify split nav Row 3 (left = Back to 0, right = Look Page 2)
        dm.stepPage(-1)
        assertEquals(1, dm.danmakuPage)
        val row3Y = XrShared.PALETTE_ROW_Y0 + 3 * XrShared.PALETTE_ROW_H + 74f
        val rightHalfX = XrShared.PALETTE_ROW_X + XrShared.PALETTE_ROW_W * 0.75f
        dm.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = rightHalfX, hoverY = row3Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals("Clicking right half of Page 1 Row 3 must enter Page 2 (外观)", 2, dm.danmakuPage)
        // Pushing further down from Page 2 fires limit haptic
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, dm.stepPage(-1).hapticKind)

        // Page 2 Row 2: toggle multi-select block flags & reset
        dm.selectChip(2, 0) // block SCROLL
        dm.selectChip(2, 3) // block COLOR
        assertEquals(DanmakuBlockFlags.SCROLL or DanmakuBlockFlags.COLOR, dm.global.danmakuBlockMask)
        assertTrue(dm.isRowResetVisible(XrShared.PALETTE_TAB_DANMAKU, 2, 2))
        dm.resetRow(2)
        assertEquals(0, dm.global.danmakuBlockMask)
        assertFalse(dm.isRowResetVisible(XrShared.PALETTE_TAB_DANMAKU, 2, 2))
    }

    @Test
    fun f3DanmakuDefaultAboveV2MigrationBidirectionalFallbackAndPerPositionPersistence() {
        // 1. Pre-G5a install migration: sets float=35%, position=ABOVE (F3), and fires one-time toast
        val legacyStore = MapPrefsStore()
        legacyStore.putBoolean(PaletteStore.KEY_DANMAKU_ON, true)
        val migrated = PaletteStore.readGlobal(legacyStore)
        assertEquals(DanmakuPosition.ABOVE, migrated.danmakuPosition)
        assertEquals(35, migrated.floatPct)
        assertTrue(PaletteStore.consumeDanmakuMigrationToastPending(legacyStore))
        assertFalse("Migration toast must fire at most once", PaletteStore.consumeDanmakuMigrationToastPending(legacyStore))

        // 2. F3 one-time V2 migration: existing installs with CROSS or INSIDE stored reset to ABOVE ONCE;
        //    BELOW is preserved; subsequent user choice of CROSS / INSIDE is respected!
        val v1CrossStore = MapPrefsStore()
        v1CrossStore.putBoolean(PaletteStore.KEY_DMZONE_MIGRATED_V1, true)
        v1CrossStore.putInt(PaletteStore.KEY_DANMAKU_POSITION, DanmakuPosition.CROSS.nativeCode)
        assertEquals(DanmakuPosition.ABOVE, PaletteStore.readGlobal(v1CrossStore).danmakuPosition)
        // User explicitly picks CROSS after V2 migration -> respected on reload!
        PaletteStore.saveGlobal(v1CrossStore, PaletteStore.readGlobal(v1CrossStore).copy(danmakuPosition = DanmakuPosition.CROSS))
        assertEquals(DanmakuPosition.CROSS, PaletteStore.readGlobal(v1CrossStore).danmakuPosition)

        val v1InsideStore = MapPrefsStore()
        v1InsideStore.putBoolean(PaletteStore.KEY_DMZONE_MIGRATED_V1, true)
        v1InsideStore.putInt(PaletteStore.KEY_DANMAKU_POSITION, DanmakuPosition.INSIDE.nativeCode)
        assertEquals(DanmakuPosition.ABOVE, PaletteStore.readGlobal(v1InsideStore).danmakuPosition)
        PaletteStore.saveGlobal(v1InsideStore, PaletteStore.readGlobal(v1InsideStore).copy(danmakuPosition = DanmakuPosition.INSIDE))
        assertEquals(DanmakuPosition.INSIDE, PaletteStore.readGlobal(v1InsideStore).danmakuPosition)

        val v1BelowStore = MapPrefsStore()
        v1BelowStore.putBoolean(PaletteStore.KEY_DMZONE_MIGRATED_V1, true)
        v1BelowStore.putInt(PaletteStore.KEY_DANMAKU_POSITION, DanmakuPosition.BELOW.nativeCode)
        assertEquals(DanmakuPosition.BELOW, PaletteStore.readGlobal(v1BelowStore).danmakuPosition)

        // 3. Brand-new install defaults to ABOVE (3 rows, S+20 deg width, +1.0 deg gap), no migration toast
        val freshStore = MapPrefsStore()
        val fresh = PaletteStore.readGlobal(freshStore)
        assertEquals(DanmakuPosition.ABOVE, fresh.danmakuPosition)
        assertEquals(10.0f, fresh.dmAboveOverhangDeg, 1e-4f)
        assertEquals(1.0f, fresh.dmAboveGapDeg, 1e-4f)
        assertEquals(3, fresh.dmAboveRows)
        assertFalse(PaletteStore.consumeDanmakuMigrationToastPending(freshStore))

        // 4. First 3 hover hints allowed, 4th suppressed
        assertTrue(PaletteStore.consumeDanmakuHoverHintAllowed(freshStore))
        assertTrue(PaletteStore.consumeDanmakuHoverHintAllowed(freshStore))
        assertTrue(PaletteStore.consumeDanmakuHoverHintAllowed(freshStore))
        assertFalse(PaletteStore.consumeDanmakuHoverHintAllowed(freshStore))

        // 5. Per-position settings persist independently across ABOVE / CROSS / BELOW and reset cleanly
        val c = PaletteController(danmakuSupported = true)
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        // Row 0 = Position; switch to CROSS (chip 2)
        c.selectChip(0, PaletteController.danmakuPositionToChipIndex(DanmakuPosition.CROSS))
        c.stepPage(-1) // Page 1 (弹幕区)
        c.stepRow(0, 5) // CROSS overhang 10 -> 15 deg (W = 80 deg)
        assertEquals(15f, c.global.dmCrossOverhangDeg, 0.01f)
        assertEquals("80°", c.formatDanmakuWidthValue())

        // Switch back to ABOVE (chip 0) -> independent default overhang 10 deg (S+20) / gap +1.0 / rows 3
        c.stepPage(1) // Page 0
        c.selectChip(0, PaletteController.danmakuPositionToChipIndex(DanmakuPosition.ABOVE))
        c.stepPage(-1) // Page 1
        assertEquals(10f, c.global.dmAboveOverhangDeg, 0.01f)
        // A5: Minimum strip gap is +1.0 deg (never overlaps picture); stepping down hits LIMIT, stepping up raises gap
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepRow(1, -4).hapticKind)
        assertEquals("+1.0°", c.formatDanmakuGapValue())
        c.stepRow(1, 3) // gap +1.0 -> +2.5 deg
        assertEquals("+2.5°", c.formatDanmakuGapValue())
        c.stepRow(2, 1) // rows 3 -> 4
        assertEquals("4 行", c.formatDanmakuRowsValue())

        // Direct zone drag highlights corresponding row on Page 1
        c.syncDirectZoneDrag(true, XrShared.DMZONE_AXIS_GAP, 6f, 2.5f, 4)
        assertEquals(1, c.dmZoneChangingRow)
        assertEquals(2.5f, c.global.dmAboveGapDeg, 0.01f)
        c.applyDirectZoneResult(6f, 2.5f, 4)
        assertEquals(-1, c.dmZoneChangingRow)

        // Save & reload round-trip preserves CROSS + ABOVE + backing + shadow
        PaletteStore.saveGlobal(
            freshStore,
            c.global.copy(danmakuBackingMode = DanmakuBackingMode.ON, danmakuShadowOn = true),
        )
        val reloaded = PaletteStore.readGlobal(freshStore)
        assertEquals(15f, reloaded.dmCrossOverhangDeg, 0.01f)
        assertEquals(6f, reloaded.dmAboveOverhangDeg, 0.01f)
        assertEquals(2.5f, reloaded.dmAboveGapDeg, 0.01f)
        assertEquals(4, reloaded.dmAboveRows)
        assertEquals(DanmakuBackingMode.ON, reloaded.danmakuBackingMode)
        assertTrue(reloaded.danmakuShadowOn)

        val reset = PaletteStore.resetDanmakuZoneDefaults(reloaded)
        assertEquals(DanmakuPosition.ABOVE, reset.danmakuPosition)
        assertEquals(10f, reset.dmAboveOverhangDeg, 0.01f)
        assertEquals(10f, reset.dmCrossOverhangDeg, 0.01f)
        assertEquals(1.0f, reset.dmAboveGapDeg, 0.01f)
        assertEquals(3, reset.dmAboveRows)

        // 6. Bidirectional fallback banners (A5/A6 world limits +55 / -50 deg):
        //    (a) Low giant-screen (elev = -26 deg) BELOW -> ABOVE sets showDanmakuBelowFallbackBanner
        val giantBelow = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 80f, danmakuPosition = DanmakuPosition.BELOW),
        )
        giantBelow.screenCenterElevDeg = -26.0f
        assertTrue(giantBelow.showDanmakuBelowFallbackBanner)
        assertFalse(giantBelow.showDanmakuAboveFallbackBanner)
        assertEquals(DanmakuPosition.ABOVE, giantBelow.computeCurrentZoneLayout().effectivePos)

        //    (b) High-placed screen (elev = +38 deg) ABOVE -> BELOW sets showDanmakuAboveFallbackBanner
        //        AND protects saved dmAboveGapDeg/dmAboveRows during direct drag!
        val highAbove = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 50f, danmakuPosition = DanmakuPosition.ABOVE),
        )
        highAbove.screenCenterElevDeg = 38.0f
        assertTrue(highAbove.showDanmakuAboveFallbackBanner)
        assertFalse(highAbove.showDanmakuBelowFallbackBanner)
        assertEquals(DanmakuPosition.BELOW, highAbove.computeCurrentZoneLayout().effectivePos)
        highAbove.applyDirectZoneResult(
            overhangDeg = 12f,
            gapDeg = 4.0f,
            rows = 5,
            clampMask = XrShared.DANMAKU_CLAMP_FALLBACK_BELOW,
        )
        assertEquals(12f, highAbove.global.dmAboveOverhangDeg, 1e-4f)
        assertEquals(1.0f, highAbove.global.dmAboveGapDeg, 1e-4f)
        assertEquals(3, highAbove.global.dmAboveRows)
    }

    @Test
    fun f4PaletteScreenDistanceSliderKeepsPhysicalWidthAndSizeSliderKeepsDistance() {
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 60f, screenDistM = 3.0f),
        )
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val origHalfW = 3.0 * kotlin.math.tan(Math.toRadians(60.0 * 0.5))

        // Step distance farther (row 1, +5 steps): distance increases, FOV shrinks, physical width stays CONSTANT!
        val resFar = c.stepRow(1, 5)
        assertTrue(resFar.screenChanged)
        assertTrue(c.global.screenDistM > 3.5f)
        assertTrue(c.global.screenFovDeg < 60f)
        val afterHalfW = c.global.screenDistM * kotlin.math.tan(Math.toRadians(c.global.screenFovDeg * 0.5))
        assertEquals(origHalfW, afterHalfW, 1e-3)

        // Step size bigger (row 0, +4 steps): FOV increases, distance stays CONSTANT!
        val distBeforeSize = c.global.screenDistM
        val fovBeforeSize = c.global.screenFovDeg
        val resSize = c.stepRow(0, 4)
        assertTrue(resSize.screenChanged)
        assertEquals(distBeforeSize, c.global.screenDistM, 1e-4f)
        assertEquals(Math.round(fovBeforeSize) + 4f, c.global.screenFovDeg, 1e-3f)

        // C2: Dragging the distance slider to its end takes a small screen all the way to 40 m
        // (12 deg wide from 9.4 m on: it grows to hold 12 deg) and stops there with a latched
        // PALETTE_HAPTIC_LIMIT
        val cSmall = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 50f, screenDistM = 2.0f),
        )
        cSmall.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val row1Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        val sliderMaxX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W).toFloat()
        val rLimit1 = cSmall.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = sliderMaxX, hoverY = row1Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, rLimit1.hapticKind)
        assertEquals(com.limelight.binding.video.ScreenReadout.DIST_FOV_MIN_DEG, cSmall.global.screenFovDeg, 1e-2f)
        assertEquals(com.limelight.binding.video.ScreenReadout.DIST_MAX_M, cSmall.global.screenDistM, 1e-2f)
        // Holding at limit does not buzz every frame
        val rLimit2 = cSmall.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = sliderMaxX, hoverY = row1Y, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(XrShared.PALETTE_HAPTIC_NONE, rLimit2.hapticKind)
    }

    @Test
    fun tabSubAudioEmptySingleTextAndBitmapSubtitleSwitch() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)

        // Page 0: decoded spec readout + volume slider + speed/loop chips; Page 1: tracks
        c.setTracks(
            subtitles = emptyList(),
            audios = listOf(PaletteAudioTrack("aud:0", "国语 · 2.0")),
        )
        assertEquals(0b0110, c.activeRowMask())
        c.stepPage(-1) // Page 1: Subtitle / Audio / Size
        assertEquals(1, c.subtitlePage)
        assertEquals(0, c.activeRowMask())

        // Add text + bitmap subtitles and 2 audio tracks (resetting defaults for new item)
        c.setTracks(
            subtitles = listOf(
                PaletteSubtitleTrack("sub:text", "简体中文", isBitmap = false),
                PaletteSubtitleTrack("sub:pgs", "蓝光中文 (PGS)", isBitmap = true),
            ),
            audios = listOf(
                PaletteAudioTrack("aud:0", "国语 · 5.1"),
                PaletteAudioTrack("aud:1", "英语 · 5.1"),
            ),
            defaultSubId = "sub:text",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        assertEquals(0b0111, c.activeRowMask())
        assertFalse(c.selectedSubtitleIsBitmap)

        // Step to bitmap PGS subtitle -> Row 2 automatically switches to bitmap 缩放 70..150%!
        val stepRes = c.stepRow(0, 1)
        assertTrue(stepRes.subtitleTrackChanged)
        assertTrue(c.selectedSubtitleIsBitmap)
        assertEquals(100, c.global.subtitleBitmapScalePct)
        c.stepRow(2, 2) // 120%
        assertEquals(120, c.global.subtitleBitmapScalePct)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 2))

        // Step subtitle again -> cycles to OFF -> row 2 disables!
        c.stepRow(0, 1)
        assertEquals(0, c.selectedSubtitleIndex)
        assertNull(c.selectedSubtitleTrack)
        assertEquals(0b0011, c.activeRowMask())

        // Audio stepper cycles cleanly
        val audRes = c.stepRow(1, 1)
        assertTrue(audRes.audioTrackChanged)
        assertEquals("aud:1", c.selectedAudioTrack?.id)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 1))
        c.resetRow(1)
        assertEquals("aud:0", c.selectedAudioTrack?.id)
    }

    @Test
    fun renderHashSuppressesIdleRedrawsAndChangesOnAnyVisualDelta() {
        val c = PaletteController(danmakuSupported = true)
        val h0 = c.renderHash()
        // Identical idle frame -> exact same 128-bit hash (0 redraws, 0 String allocations)
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = -1f, hoverY = -1f, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(h0, c.renderHash())

        // Hovering Tab 1 changes hash
        val tab1X = PaletteController.TAB_X[1] + 20f
        val tabY = XrShared.PALETTE_TAB_Y + 20f
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = tab1X, hoverY = tabY, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        val hHover = c.renderHash()
        assertNotEquals(h0, hHover)

        // Pinning or dim fallback also updates hash
        c.syncNativeVisualState(open = true, pinned = true, handTrackingMode = false, dimFallback = true)
        assertNotEquals(hHover, c.renderHash())
    }

    @Test
    fun a3TransportBarAdjustButtonOnlyInHandTrackingAndLayoutCorrectBothStates() {
        // Note TransportBar signatures: (x, showAdjustButton, showDanmakuToggle)
        // Controller mode (showAdjustButton = false): 「调整」 removed; 「弹」 at right edge (1434..1512)
        assertFalse(TransportBar.onAdjustButton(1450f, false))
        assertTrue(TransportBar.onDanmakuButton(1470f, false, true))
        assertFalse(TransportBar.onDanmakuButton(1470f, false, false))
        assertFalse(TransportBar.onDanmakuButton(1380f, false, true))

        // Controller track expands cleanly when 「弹」 is hidden
        assertTrue(TransportBar.trackEnd(false, false) > TransportBar.trackEnd(false, true))
        val probeBetween = (TransportBar.trackEnd(false, true) + TransportBar.trackEnd(false, false)) * 0.5f + 20f
        assertTrue(!TransportBar.trackFraction(probeBetween, false, false).isNaN())
        assertTrue(TransportBar.trackFraction(probeBetween, false, true).isNaN())

        // Hand-tracking mode (showAdjustButton = true): 「调整」 shown at right edge (1348..1512),
        // 「弹」 shifts left to 1254..1332 without overlapping 「调整」, and track shrinks accordingly
        assertTrue(TransportBar.onAdjustButton(1430f, true))
        assertFalse(TransportBar.onDanmakuButton(1430f, true, true))
        assertTrue(TransportBar.onDanmakuButton(1295f, true, true))
        assertFalse(TransportBar.onAdjustButton(1295f, true))
        assertFalse(TransportBar.onDanmakuButton(1295f, true, false))

        assertTrue(TransportBar.trackEnd(true, false) > TransportBar.trackEnd(true, true))
        assertTrue(TransportBar.trackEnd(false, true) > TransportBar.trackEnd(true, true))
        assertTrue(TransportBar.trackEnd(false, false) > TransportBar.trackEnd(true, false))
        // Inside controller-only track zone (1200 px) is off-track when both 「弹」 and 「调整」 show (end = 1064)
        assertTrue(!TransportBar.trackFraction(1200f, false, true).isNaN())
        assertTrue(TransportBar.trackFraction(1200f, true, true).isNaN())
        // Without danmaku in hand-tracking mode (end = 1158), 1120 px is on-track
        assertTrue(!TransportBar.trackFraction(1120f, true, false).isNaN())
    }

    @Test
    fun paletteStoreAndSettingsMapperHandSwapAndEnvironmentPersistence() {
        val store = MapPrefsStore()

        // Default palette hand is LEFT (§3.8)
        assertEquals(PaletteHand.LEFT, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).paletteHand)
        StreamSettingsMapper.setPaletteHand(store, PaletteHand.RIGHT)
        assertEquals(PaletteHand.RIGHT, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).paletteHand)
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrPaletteOnRightHand)

        // Remember custom 3D room (GRAND_CINEMA) when toggling through 调暗 -> 影院
        StreamSettingsMapper.setEnvironment(store, VrEnvironmentPreset.GRAND_CINEMA)
        val g1 = PaletteStore.readGlobal(store)
        assertEquals(PaletteEnvironment.THEATER, g1.environment)

        store.resetApplyCount()
        PaletteStore.saveGlobal(store, g1.copy(environment = PaletteEnvironment.DIM))
        // G2 review #6: entire saveGlobal commits in ONE single batched apply()!
        assertEquals(1, store.applyCount)
        val gDim = PaletteStore.readGlobal(store)
        assertEquals(PaletteEnvironment.DIM, gDim.environment)
        assertTrue(PreferenceConfiguration.passthroughDimOn(store))

        // Switching back to 影院 restores remembered GRAND_CINEMA!
        store.resetApplyCount()
        PaletteStore.saveGlobal(store, gDim.copy(environment = PaletteEnvironment.THEATER))
        assertEquals(1, store.applyCount)
        assertEquals(VrEnvironmentPreset.GRAND_CINEMA, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).environment)
        assertFalse(PreferenceConfiguration.passthroughDimOn(store))
    }

    @Test
    fun bitmapSubtitleMimeAndLocalizedLanguageHelpersMatchExpectedLabels() {
        val labels = TrackLabelStrings()
        assertTrue(PaletteTrackManager.isBitmapSubtitleMime("application/pgs"))
        assertTrue(PaletteTrackManager.isBitmapSubtitleMime("application/vobsub"))
        assertTrue(PaletteTrackManager.isBitmapSubtitleMime("application/dvbsubs"))
        assertFalse(PaletteTrackManager.isBitmapSubtitleMime("application/x-subrip"))
        assertFalse(PaletteTrackManager.isBitmapSubtitleMime("text/x-ssa"))

        assertEquals("简体中文", PaletteTrackManager.friendlyLanguageName("zh-CN", labels))
        assertEquals("繁體中文", PaletteTrackManager.friendlyLanguageName("zh-TW", labels))
        assertEquals("英语", PaletteTrackManager.friendlyLanguageName("en", labels))
        assertEquals("日语", PaletteTrackManager.friendlyLanguageName("ja", labels))
        assertEquals("", PaletteTrackManager.friendlyLanguageName("und", labels))
    }

    @Test
    fun pluginStereoHintSeparateFromUserOverrideAndExplicitAutoPersists() {
        val videoStore = MapPrefsStore()
        val key = PaletteStore.videoKey("plugin:demo", "sbs_movie", null)

        // Plugin hints SBS -> stored as defaultSourceFormat, NOT written into video overrides!
        val c1 = PaletteController(initialVideo = PaletteStore.readVideoOverrides(videoStore, key))
        c1.seedDefaultSourceFormat(StereoSourceFormat.SBS)
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c1.stepPage(-1) } // Source format is on Tab 0 Page 2 Row 0
        assertEquals(StereoSourceFormat.SBS, c1.effectiveSourceFormat)
        assertNull(c1.video.sourceFormat)
        assertFalse(c1.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))

        // User explicitly overrides to AUTO -> persisted as AUTO in videoStore!
        val rAuto = c1.selectChip(0, StereoSourceFormat.AUTO.ordinal)
        assertTrue(rAuto.sourceFormatChanged)
        assertTrue(rAuto.saveVideoOverrides)
        assertEquals(StereoSourceFormat.AUTO, c1.effectiveSourceFormat)
        assertEquals(StereoSourceFormat.AUTO, c1.video.sourceFormat)
        assertTrue(c1.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))
        PaletteStore.saveVideoOverrides(videoStore, key, c1.video)

        // Reload same video with same plugin SBS hint -> user's explicit AUTO wins!
        val c2 = PaletteController(initialVideo = PaletteStore.readVideoOverrides(videoStore, key))
        c2.seedDefaultSourceFormat(StereoSourceFormat.SBS)
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c2.stepPage(-1) }
        assertEquals(StereoSourceFormat.AUTO, c2.effectiveSourceFormat)
        assertTrue(c2.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))

        // Reset row 0 restores plugin hint (SBS) and clears persisted override
        c2.resetRow(0)
        assertEquals(StereoSourceFormat.SBS, c2.effectiveSourceFormat)
        assertNull(c2.video.sourceFormat)
        assertFalse(c2.isRowResetVisible(XrShared.PALETTE_TAB_3D, PaletteController.TAB3D_PAGE_SOURCE, 0))
    }

    @Test
    fun trackResetPreventsSubtitleOffLeakAndDefaultsStayFixedAcrossSubsequentTracksChanged() {
        val labels = TrackLabelStrings()
        val rawSubsVideoA = listOf(
            RawTrackInfo(0, 0, "s1", "zh-CN", "简体", "application/x-subrip", isSelected = true, isDefaultFlag = true),
            RawTrackInfo(1, 0, "s2", "en", "English", "application/x-subrip", isSelected = false),
        )
        val rawAudsVideoA = listOf(
            RawTrackInfo(2, 0, "a1", "zh", "国语", "audio/ac3", channelCount = 6, isSelected = true, isDefaultFlag = true),
            RawTrackInfo(3, 0, "a2", "en", "English", "audio/ac3", channelCount = 6, isSelected = false),
        )

        // 1. Video A opens: capture natural defaults ONCE (zh sub, zh audio)
        val snapA1 = PaletteTrackManager.buildTracks(rawSubsVideoA, rawAudsVideoA, labels)
        val cA = PaletteController()
        cA.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        cA.stepPage(-1) // Page 1: Tracks
        cA.setTracks(snapA1.subtitles, snapA1.audios, snapA1.naturalDefaultSubId, snapA1.naturalDefaultAudId)
        assertEquals("简体中文 · 简体", cA.selectedSubtitleTrack?.label)
        assertFalse(cA.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 0))
        assertFalse(cA.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 1))

        // 2. User switches Video A subtitle to English, then ExoPlayer fires follow-up onTracksChanged
        //    with English marked isSelected=true! Default MUST NOT follow current selection!
        cA.stepRow(0, 1)
        assertEquals("英语 · English", cA.selectedSubtitleTrack?.label)
        val rawSubsAfterSwitch = listOf(
            rawSubsVideoA[0].copy(isSelected = false),
            rawSubsVideoA[1].copy(isSelected = true),
        )
        val snapA2 = PaletteTrackManager.buildTracks(rawSubsAfterSwitch, rawAudsVideoA, labels)
        cA.setTracks(snapA2.subtitles, snapA2.audios, snapA2.naturalDefaultSubId, snapA2.naturalDefaultAudId)
        assertTrue("Reset button must stay visible after ExoPlayer onTracksChanged",
            cA.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 0))

        // Reset restores the original Chinese default!
        cA.resetRow(0)
        assertEquals("简体中文 · 简体", cA.selectedSubtitleTrack?.label)
        assertFalse(cA.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 1, 0))

        // 3. User disables subtitles on Video A (plan disables TEXT)
        cA.stepRow(0, -1) // OFF
        assertNull(cA.selectedSubtitleTrack)
        val disablePlan = PaletteTrackManager.planSelection(true, cA.selectedSubtitleTrack, cA.selectedAudioTrack)
        assertTrue(disablePlan.disableText)

        // 4. Switching to Video B MUST issue planNewItemReset() (clears disableText & overrides)
        val resetPlan = PaletteTrackManager.planNewItemReset()
        assertTrue(resetPlan.resetAll)
        assertFalse(resetPlan.disableText)

        // Video B loads with its own natural default subtitle active (no leakage from Video A!)
        val cB = PaletteController()
        cB.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        val snapB = PaletteTrackManager.buildTracks(rawSubsVideoA, rawAudsVideoA, labels)
        cB.setTracks(snapB.subtitles, snapB.audios, snapB.naturalDefaultSubId, snapB.naturalDefaultAudId)
        assertNotNull(cB.selectedSubtitleTrack)
        assertEquals("简体中文 · 简体", cB.selectedSubtitleTrack?.label)

        // 5. Stable track IDs match across group-index reordering on relaunch
        val savedSubId = snapA1.subtitles[1].id // English track originally at group 1
        assertFalse("Stable track ID should not be pure index", savedSubId.contains("|idx:"))
        val reorderedSubs = listOf(
            rawSubsVideoA[1].copy(groupIndex = 5, trackIndex = 0),
            rawSubsVideoA[0].copy(groupIndex = 6, trackIndex = 0),
        )
        val snapReordered = PaletteTrackManager.buildTracks(reorderedSubs, rawAudsVideoA, labels)
        val cReload = PaletteController(initialVideo = VideoPaletteOverrides(subtitleId = savedSubId))
        cReload.setTracks(snapReordered.subtitles, snapReordered.audios,
            snapReordered.naturalDefaultSubId, snapReordered.naturalDefaultAudId)
        assertEquals("英语 · English", cReload.selectedSubtitleTrack?.label)
        assertEquals(5, cReload.selectedSubtitleTrack?.groupIndex)
    }

    @Test
    fun mailboxCoalescingAndDebouncerPreventPerFrameSavesAndAllocations() {
        val mailbox = PaletteInputMailbox()
        val drained = PaletteDrainedInput()

        // Idle frames with identical state do not wake worker
        assertFalse(mailbox.offerFromRenderThread(false, false, false, false, -1f, -1f, 0, 0, false, 0, 0))
        assertFalse(mailbox.drainOnWorker(drained))

        // Multiple discrete steps while worker is busy coalesce without dropping any step
        assertTrue(mailbox.offerFromRenderThread(true, false, false, false, 400f, 240f, 1, 1, false, 0, 0))
        // Second & third offers while drain is already scheduled return false (no redundant Handler posts)
        assertFalse(mailbox.offerFromRenderThread(true, false, false, false, 405f, 242f, 0, 1, false, 1, 0))
        assertFalse(mailbox.offerFromRenderThread(true, false, false, false, 410f, 244f, 0, 1, true, 0, -1))

        assertTrue(mailbox.drainOnWorker(drained))
        assertEquals(1, drained.clickState)
        assertEquals(400f, drained.clickX, 0.01f) // Click preserved original click coords!
        assertEquals(240f, drained.clickY, 0.01f)
        assertEquals(3, drained.rowStep)
        assertTrue(drained.rowReset)
        assertEquals(1, drained.tabStep)
        assertEquals(-1, drained.pageStep)

        // Save debouncer: 10 frames of slider drag (clickState == 2) trigger ZERO flushes!
        val debouncer = PaletteSaveDebouncer()
        for (i in 0 until 10) {
            val flags = debouncer.onFrameResult(isOpen = true, clickState = 2, saveGlobal = true, saveVideo = false)
            assertEquals(0, flags and PaletteSaveDebouncer.FLAG_FLUSH_GLOBAL)
            assertTrue((flags and PaletteSaveDebouncer.FLAG_SCHEDULE_DEBOUNCE) != 0)
        }
        // Releasing slider drag flushes global ONCE
        val releaseFlags = debouncer.onFrameResult(isOpen = true, clickState = 0, saveGlobal = false, saveVideo = false)
        assertTrue((releaseFlags and PaletteSaveDebouncer.FLAG_FLUSH_GLOBAL) != 0)
        // Subsequent idle frame flushes nothing
        assertEquals(0, debouncer.onFrameResult(isOpen = true, clickState = 0, saveGlobal = false, saveVideo = false))
    }

    @Test
    fun firstPlayGestureHintPersistsOnceAndSplitsCleanlyAndStereoAspectMatchesNative() {
        val store = MapPrefsStore()
        assertFalse(PaletteStore.isScreenGestureHintSeen(store))
        PaletteStore.markScreenGestureHintSeen(store)
        assertTrue(PaletteStore.isScreenGestureHintSeen(store))

        val lines = PaletteTrackManager.splitGestureHintForToast(
            "指着画面按住扳机，再推右摇杆：前后调远近 · 左右调大小"
        )
        assertEquals("指着画面按住扳机，再推右摇杆", lines[0])
        assertEquals("前后调远近 · 左右调大小", lines[1])

        // Full-SBS 3840x1080 -> 16:9, Half-SBS 1920x1080 -> 16:9, Full-OU 1920x2160 -> 16:9
        assertEquals(16f / 9f, PaletteController.effectiveVideoAspect(3840, 1080, StereoSourceFormat.SBS), 1e-3f)
        assertEquals(16f / 9f, PaletteController.effectiveVideoAspect(1920, 1080, StereoSourceFormat.SBS), 1e-3f)
        assertEquals(16f / 9f, PaletteController.effectiveVideoAspect(1920, 2160, StereoSourceFormat.OU), 1e-3f)
        assertEquals(16f / 9f, PaletteController.effectiveVideoAspect(1920, 1080, StereoSourceFormat.OU), 1e-3f)
    }

    @Test
    fun g2FollowUpsDepthFailureDisabledRowMedia3ChildPrefixAndZeroBlockSaveBuffer() {
        // 1. depthModelUnavailable disables 3D strength row with reason in AUTO, forces flat output,
        //    and still allows native SBS/OU stereo.
        val c = PaletteController()
        c.depthModelUnavailable = true
        assertNotNull(c.strengthDisabledMessage)
        assertEquals(DepthStrength.OFF, c.effectiveStrength)
        assertFalse(c.isRowAdjustable(XrShared.PALETTE_TAB_3D, 0, 0))
        assertEquals(0, c.activeRowMask() and 1)
        assertFalse(c.computeStereoParams(null).on)
        // Clicking/stepping disabled strength row does nothing
        assertFalse(c.selectChip(0, DepthStrength.STRONG.ordinal).changed)
        // Switching to native SBS on Tab 0 Page 2 Row 0 still outputs stereo!
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) }
        c.selectChip(0, StereoSourceFormat.SBS.ordinal)
        assertNull(c.strengthDisabledMessage)
        assertTrue(c.computeStereoParams(null).on)

        // 2. Synchronous plugin SBS/OU hint resolution before prepare()
        assertEquals(
            StereoSourceFormat.SBS,
            PaletteTrackManager.resolveInitialSourceFormat(null, StereoSourceFormat.SBS),
        )
        assertEquals(
            StereoSourceFormat.AUTO,
            PaletteTrackManager.resolveInitialSourceFormat(StereoSourceFormat.AUTO, StereoSourceFormat.SBS),
        )

        // 3. Media3 MergingMediaSource childIndex: prefix stripped so reordered sidecars stay matched
        assertEquals("sub_zh", PaletteTrackManager.normalizeFormatId("1:sub_zh"))
        assertEquals("sub_zh", PaletteTrackManager.normalizeFormatId("3:sub_zh"))
        assertEquals("0", PaletteTrackManager.normalizeFormatId("2:0"))
        assertEquals("2", PaletteTrackManager.normalizeFormatId("2")) // plain numeric MKV ID kept
        val subOrderA = listOf(
            RawTrackInfo(1, 0, "1:sub_zh", "zh", "简体", "text/vtt"),
            RawTrackInfo(2, 0, "2:sub_en", "en", "English", "text/vtt"),
        )
        val subOrderB = listOf(
            RawTrackInfo(1, 0, "1:sub_en", "en", "English", "text/vtt"),
            RawTrackInfo(2, 0, "2:sub_zh", "zh", "简体", "text/vtt"),
        )
        val snapA = PaletteTrackManager.buildTracks(subOrderA, emptyList())
        val snapB = PaletteTrackManager.buildTracks(subOrderB, emptyList())
        assertEquals(snapA.subtitles[0].id, snapB.subtitles[1].id)
        // Legacy saved ID containing "1:" prefix still matches normalized track!
        val legacySavedId = "sub|id=1:sub_zh|lang=zh|lbl=简体"
        val cLegacy = PaletteController(initialVideo = VideoPaletteOverrides(subtitleId = legacySavedId))
        cLegacy.setTracks(snapB.subtitles, emptyList(), PaletteController.SUBTITLE_OFF_ID, null)
        assertEquals("简体中文 · 简体", cLegacy.selectedSubtitleTrack?.label)

        // 4. Lock-free pending save buffer captures dirty state and drains cleanly once for onDestroy
        val buf = PalettePendingSaveBuffer()
        val g = GlobalPaletteSettings(screenFovDeg = 66f)
        val v = VideoPaletteOverrides(strength = DepthStrength.STRONG)
        buf.publish(true, g, true, "k1", v)
        val drained = buf.drainForDestroy()
        assertNotNull(drained)
        assertEquals(66f, drained!!.global!!.screenFovDeg, 0.01f)
        assertEquals(DepthStrength.STRONG, drained.video!!.strength)
        assertNull(buf.drainForDestroy())
    }

    @Test
    fun g5bNativeRowMaskPacksSliderBitsAndHintCountersEnforceSpecLimits() {
        // 1. nativeRowMask packs activeRowMask in bits 0..3, sliderRowMask in bits 4..7 and, of
        // those, the chip-and-short-track rows (floatSliderRowMask) in bits 8..11
        val c = PaletteController(danmakuSupported = true)
        // Tab 0 Page 0 (3D): rows 0..3 active, rows 0 & 1 (depth mult & popout) are sliders -> 0x3F
        assertEquals(0x0F, c.activeRowMask())
        assertEquals(0b0011, c.sliderRowMask())
        assertEquals(0b0000, c.floatSliderRowMask())
        assertEquals(0x03F, c.nativeRowMask())

        // Tab 1 (Screen): rows 0..3 active, rows 0/1/2 (size/dist/curve) are sliders, row 1 behind
        // its 巨幕 chip -> 0x27F
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals(0x0F, c.activeRowMask())
        assertEquals(0b0111, c.sliderRowMask())
        assertEquals(0b0010, c.floatSliderRowMask())
        assertEquals(0x27F, c.nativeRowMask())

        // Tab 2 Page 0 (Danmaku): rows 0,1,2 active, row 2 (opacity) is slider -> 0x47
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertEquals(0b0111, c.activeRowMask())
        assertEquals(0b0100, c.sliderRowMask())
        assertEquals(0x47, c.nativeRowMask())

        // Tab 3 Page 0 (Quality/Spec + Volume slider + Speed/Loop chips) & Page 1 (Subtitle text vs bitmap)
        c.setTracks(
            subtitles = listOf(
                PaletteSubtitleTrack("sub_txt", "中文", isBitmap = false),
                PaletteSubtitleTrack("sub_pgs", "PGS", isBitmap = true),
            ),
            audios = listOf(
                PaletteAudioTrack("aud_1", "日语"),
                PaletteAudioTrack("aud_2", "英语"),
            ),
            defaultSubId = "sub_txt",
            defaultAudId = "aud_1",
        )
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        assertEquals(0b0010, c.sliderRowMask()) // Page 0 Row 1 is Volume slider
        assertEquals(0x26, c.nativeRowMask())
        c.stepPage(-1) // Page 1: Tracks
        assertEquals(0b0000, c.sliderRowMask()) // text sub: row 2 (字号) is chips
        assertEquals(0x07, c.nativeRowMask())
        // Step to bitmap subtitle -> row 2 (缩放) is slider
        c.stepRow(0, 1)
        assertTrue(c.selectedSubtitleIsBitmap)
        assertEquals(0b0100, c.sliderRowMask())
        assertEquals(0x47, c.nativeRowMask())

        // 2. Steady front-floating palette defaults wrist raise-to-show OFF; persists toggle cleanly
        val store = MapPrefsStore()
        assertFalse(PaletteStore.isRaiseToShowEnabled(store))
        PaletteStore.setRaiseToShowEnabled(store, true)
        assertTrue(PaletteStore.isRaiseToShowEnabled(store))
        PaletteStore.setRaiseToShowEnabled(store, false)
        assertFalse(PaletteStore.isRaiseToShowEnabled(store))

        assertTrue(PaletteStore.consumeLeftHandDiscoveryHint(store))
        assertFalse(PaletteStore.consumeLeftHandDiscoveryHint(store))
    }

    @Test
    fun a3TransportBarYieldClampMatchesDrawnCenterOnSmallScreenBelow() {
        val aspect = 16f / 9f
        val margin = XrShared.TRANSPORT_MARGIN_FRAC
        val stripH = (1f - 2f * margin) * XrShared.TRANSPORT_HEIGHT / XrShared.TRANSPORT_WIDTH * aspect

        // 30 deg 16:9 screen in BELOW with 5 rows yields vFrac ~ 1.02 (> old 0.8 cap in TransportBar)
        val yieldV = 1.02f
        val clamped = TransportBar.clampYieldVFrac(yieldV)
        assertEquals(yieldV, clamped, 1e-4f)
        val drawnCenterV = 1f - margin * aspect - stripH * 0.5f + clamped
        val hitX = TransportBar.computeTexX(0.5f, drawnCenterV, aspect, yieldV)
        assertFalse("Tapping drawn yielded bar center (v=$drawnCenterV) must hit!", hitX.isNaN())
        assertEquals(XrShared.TRANSPORT_WIDTH * 0.5f, hitX, 1e-2f)

        // Extreme yield > TRANSPORT_YIELD_VFRAC_MAX clamps identically to shared ceiling
        val hugeYield = 3.0f
        val clampedHuge = TransportBar.clampYieldVFrac(hugeYield)
        assertEquals(XrShared.TRANSPORT_YIELD_VFRAC_MAX, clampedHuge, 1e-4f)
        val drawnHugeV = 1f - margin * aspect - stripH * 0.5f + clampedHuge
        assertFalse(TransportBar.computeTexX(0.5f, drawnHugeV, aspect, hugeYield).isNaN())
        val unclampedHugeV = 1f - margin * aspect - stripH * 0.5f + hugeYield
        assertTrue(TransportBar.computeTexX(0.5f, unclampedHugeV, aspect, hugeYield).isNaN())
    }

    @Test
    fun a4ClampedDisplayWidthNeverOverwritesSavedOverhang() {
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 20f, // Saved 90 deg width
            ),
            danmakuSupported = true,
            cylinderSupported = false, // Display capped at 60 deg -> maxDisplayE = 5 deg
        )
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        c.stepPage(-1) // Danmaku Page 1 (Row 0 = width; negative dir advances page 0 -> 1)
        assertEquals(1, c.danmakuPage)

        // Stepping wider when saved value already exceeds display cap: LIMIT haptic, write nothing!
        val resWider = c.stepRow(0, +1)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, resWider.hapticKind)
        assertFalse(resWider.changed)
        assertFalse(resWider.saveGlobalSettings)
        assertEquals(20f, c.global.dmCrossOverhangDeg, 1e-4f)

        // Stepping narrower when saved exceeds display cap (50 deg flat screen: maxDisplayE=5, minE=4)
        // moves strictly below the display cap to 4 deg (user explicitly asked to shrink below 60 deg),
        // whereas on a 52 deg flat screen (maxDisplayE == minE == 4 deg) even -1 emits LIMIT and preserves saved!
        val c52 = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 52f,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 20f,
            ),
            danmakuSupported = true,
            cylinderSupported = false, // maxWidth = 60 deg -> maxDisplayE = 4 deg == minE
        )
        c52.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        c52.stepPage(-1)
        val resNarrower = c52.stepRow(0, -1)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, resNarrower.hapticKind)
        assertFalse(resNarrower.changed)
        assertEquals(20f, c52.global.dmCrossOverhangDeg, 1e-4f)

        // Sliding to right end (normalized 1.0) when saved already exceeds display cap: LIMIT haptic, write nothing!
        val sliderMaxX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W).toFloat()
        val row0Y = (XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 0.5f)
        val resSlideMax = c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = sliderMaxX, hoverY = row0Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, resSlideMax.hapticKind)
        assertFalse(resSlideMax.changed)
        assertFalse(resSlideMax.saveGlobalSettings)
        assertEquals(20f, c.global.dmCrossOverhangDeg, 1e-4f)

        // Also check when maxDisplayE (10 deg on 40 deg flat screen) > minE (5 deg) and saved (20 deg) > maxDisplayE:
        val c40 = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 40f,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 20f,
            ),
            danmakuSupported = true,
            cylinderSupported = false, // maxWidth = 60 deg -> maxDisplayE = 10 deg
        )
        c40.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        c40.stepPage(-1)
        val res40Wider = c40.stepRow(0, +1)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, res40Wider.hapticKind)
        assertFalse(res40Wider.changed)
        assertEquals(20f, c40.global.dmCrossOverhangDeg, 1e-4f)
    }

    @Test
    fun a5FallbackAboveDirectDragDoesNotOverwriteSavedBelowGapOrRows() {
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 80f,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.BELOW,
                dmBelowOverhangDeg = 4f,
                dmBelowGapDeg = 1.5f,
                dmBelowRows = 3,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        c.screenCenterElevDeg = -26f
        assertTrue(c.showDanmakuBelowFallbackBanner)

        // Syncing / applying direct drag while native reports FALLBACK_ABOVE MUST NOT overwrite dmBelowGapDeg or dmBelowRows!
        c.syncDirectZoneDrag(
            active = true,
            axis = XrShared.DMZONE_AXIS_GAP,
            overhangDeg = 6f,
            gapDeg = 4.0f,
            rows = 5,
            clampMask = XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE,
        )
        assertEquals(1.5f, c.global.dmBelowGapDeg, 1e-4f)
        assertEquals(3, c.global.dmBelowRows)

        c.applyDirectZoneResult(
            overhangDeg = 6f,
            gapDeg = 4.5f,
            rows = 5,
            clampMask = XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE,
        )
        assertEquals(1.5f, c.global.dmBelowGapDeg, 1e-4f)
        assertEquals(3, c.global.dmBelowRows)
        assertEquals(6f, c.global.dmBelowOverhangDeg, 1e-4f)

        // S7: Kotlin relies strictly on native clampMask (does NOT re-derive fallback from local FOV):
        // when native reports clampMask = 0, gap/rows updates are accepted even if Kotlin's FOV is 80 deg.
        c.applyDirectZoneResult(
            overhangDeg = 6f,
            gapDeg = 2.5f,
            rows = 4,
            clampMask = 0,
        )
        assertEquals(2.5f, c.global.dmBelowGapDeg, 1e-4f)
        assertEquals(4, c.global.dmBelowRows)
    }

    @Test
    fun b7AndB9PaletteTicksStoreBoundsAnd3dTabHashQuantization() {
        // B7: PaletteStore clamps ABOVE/BELOW overhang >= 4.0 deg (S+8 minimum strip width)
        val store = MapPrefsStore()
        store.putInt(PaletteStore.KEY_DM_ABOVE_OVERHANG_TENTHS, 0)
        store.putInt(PaletteStore.KEY_DM_BELOW_OVERHANG_TENTHS, 10)
        val read = PaletteStore.readGlobal(store)
        assertEquals(4.0f, read.dmAboveOverhangDeg, 1e-4f)
        assertEquals(4.0f, read.dmBelowOverhangDeg, 1e-4f)

        // B7 / F3: ABOVE/BELOW width ticks include S+20 (F3 default) and S+40 inside [S+8, max]
        val cStrip = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.ABOVE,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        val ticks = cStrip.danmakuWidthTicks()
        assertNotNull(ticks)
        assertEquals(4, ticks!!.size)
        // S=50 -> minW=58, S+20=70, S+40=90, maxW=100
        assertEquals(0.0f, ticks[0], 1e-4f)
        assertEquals(12.0f / 42.0f, ticks[1], 1e-3f)
        assertEquals(32.0f / 42.0f, ticks[2], 1e-3f)
        assertEquals(1.0f, ticks[3], 1e-4f)

        // B9a: 3D tab renderHash must NOT change when contentPhiDeg fluctuates without changing displayed float %
        val c3d = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenDistM = 3.0f,
                floatAuto = true,
                floatPct = 35,
                depthLayer = DepthLayerLevel.MEDIUM,
            ),
            danmakuSupported = true,
        )
        c3d.selectTab(XrShared.PALETTE_TAB_3D)
        c3d.contentPhiDeg = 0.05f
        val h0 = c3d.renderHash()
        c3d.contentPhiDeg = 0.12f // still well below far (25% ~ 0.40 deg) -> displayed 35% unchanged!
        assertEquals("Small contentPhiDeg jitter must not force 10 Hz Tab 0 redraws", h0, c3d.renderHash())
        c3d.contentPhiDeg = 0.50f // auto-pushes displayed midPct from 35% -> 40% -> MUST invalidate hash!
        assertNotEquals("Displayed float % change must invalidate Tab 0 renderHash", h0, c3d.renderHash())

        // B9b: Per-position hover hints distinguish CROSS (and FALLBACK_ABOVE) from ABOVE/BELOW
        assertEquals(
            com.limelight.R.string.vr_toast_dmzone_hover_hint_cross,
            LocalPlayerXR.selectDanmakuHoverHintRes(XrShared.DANMAKU_POS_CROSS, 0),
        )
        assertEquals(
            com.limelight.R.string.vr_toast_dmzone_hover_hint_strip,
            LocalPlayerXR.selectDanmakuHoverHintRes(XrShared.DANMAKU_POS_ABOVE, 0),
        )
        assertEquals(
            com.limelight.R.string.vr_toast_dmzone_hover_hint_strip,
            LocalPlayerXR.selectDanmakuHoverHintRes(XrShared.DANMAKU_POS_BELOW, 0),
        )
        assertEquals(
            com.limelight.R.string.vr_toast_dmzone_hover_hint_cross,
            LocalPlayerXR.selectDanmakuHoverHintRes(
                XrShared.DANMAKU_POS_ABOVE,
                XrShared.DANMAKU_CLAMP_FALLBACK_ABOVE,
            ),
        )
        assertEquals(
            com.limelight.R.string.vr_toast_dmzone_hover_hint_cross,
            LocalPlayerXR.selectDanmakuHoverHintRes(
                XrShared.DANMAKU_POS_BELOW,
                XrShared.DANMAKU_CLAMP_FALLBACK_BELOW,
            ),
        )
    }

    @Test
    fun s4WidthCapLimitHapticFiresOnceWhileHeld() {
        // S=40, CROSS, cylinderSupported=false -> maxW=60 (maxE=10), saved overhang=20 (> cap!)
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 40f,
                danmakuOn = true,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 20f,
            ),
            danmakuSupported = true,
            cylinderSupported = false,
        )
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        c.stepPage(-1) // Danmaku Page 1 (Row 0 = width slider)

        val row0CenterY = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 0.5f
        val sliderRightX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W - 2).toFloat()
        val sliderMidX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W * 0.5f)

        // Frame 1: click at cap -> fires LIMIT haptic ONCE and preserves saved overhang 20 deg
        val r1 = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = sliderRightX, hoverY = row0CenterY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, r1.hapticKind)
        assertEquals(20f, c.global.dmCrossOverhangDeg, 1e-4f)

        // Frames 2..5: held at cap (clickState == 2) -> MUST NOT repeat LIMIT haptic!
        for (i in 2..5) {
            val rHeld = c.processFrameInput(
                open = true, pinned = true, handTrackingMode = false, dimFallback = false,
                hoverX = sliderRightX, hoverY = row0CenterY, clickState = 2,
                rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
            )
            assertEquals("Frame $i held at cap must not repeat LIMIT haptic", XrShared.PALETTE_HAPTIC_NONE, rHeld.hapticKind)
            assertEquals(20f, c.global.dmCrossOverhangDeg, 1e-4f)
        }

        // Release (clickState == 0) re-arms; fresh click at cap fires LIMIT once again!
        c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = sliderRightX, hoverY = row0CenterY, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        val rAgain = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = sliderRightX, hoverY = row0CenterY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, rAgain.hapticKind)

        // Dragging below cap clears latch and writes the new smaller overhang cleanly
        val rDown = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = sliderMidX, hoverY = row0CenterY, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(rDown.changed)
        assertTrue(c.global.dmCrossOverhangDeg < 10f)
    }

    @Test
    fun t4CrossTicksAndDetentsMatchSpecSPlus8SPlus20MaxOnlyStripHasSPlus40() {
        // 1. When saved width (90 deg) exceeds cylinder-off cap (60 deg), readout bar & ticks use
        //    exported drawn width (60 deg) and effective min/max ([58..60] deg), NOT saved 90 deg!
        val cappedBar = com.limelight.binding.video.ScreenReadout.computeDanmakuZoneReadoutBar(
            XrShared.DMZONE_AXIS_WIDTH,
            60.0f, // drawn width from native lastLayout.widthDeg
            58.0f, // effective minWidthDeg
            60.0f, // effective maxWidthDeg (!cylinderSupported cap)
            50.0f, // screen FOV
            10, 3, XrShared.DANMAKU_POS_CROSS,
        )
        assertEquals(60, cappedBar.displayWidthDeg)
        assertEquals(1.0f, cappedBar.progress, 1e-4f)
        assertArrayEquals(floatArrayOf(0.0f, 1.0f), cappedBar.ticks, 1e-4f)
        assertArrayEquals(arrayOf("58°", "60°"), cappedBar.tickLabels)

        // 2. Normal S=50 CROSS [58..100]: ux-spec L1459 ticks are S+8 (58°), S+20 (70°), maxW (100°) ONLY (NO S+40)!
        val crossBar = com.limelight.binding.video.ScreenReadout.computeDanmakuZoneReadoutBar(
            XrShared.DMZONE_AXIS_WIDTH,
            70.0f, 58.0f, 100.0f, 50.0f, 10, 3, XrShared.DANMAKU_POS_CROSS,
        )
        assertEquals(70, crossBar.displayWidthDeg)
        assertEquals((70.0f - 58.0f) / (100.0f - 58.0f), crossBar.progress, 1e-4f)
        assertArrayEquals(arrayOf("58°", "70°", "100°"), crossBar.tickLabels)

        // 3. Normal S=50 ABOVE [58..100]: F3 strip ticks include S+8 (58°), S+20 (70° default), S+40 (90°), maxW (100°)!
        val aboveBar = com.limelight.binding.video.ScreenReadout.computeDanmakuZoneReadoutBar(
            XrShared.DMZONE_AXIS_WIDTH,
            90.0f, 58.0f, 100.0f, 50.0f, 10, 3, XrShared.DANMAKU_POS_ABOVE,
        )
        assertEquals(90, aboveBar.displayWidthDeg)
        assertArrayEquals(arrayOf("58°", "70°", "90°", "100°"), aboveBar.tickLabels)

        // 4. PaletteController ticks and haptic detents agree with ScreenReadout & native xr_overlay.c:
        //    CROSS: S+20 (e=10) -> DETENT; S+40 (e=20) -> TICK (NOT detent)!
        val cCross = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuOn = true,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 9f,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        assertArrayEquals(crossBar.ticks, cCross.danmakuWidthTicks()!!, 1e-4f)
        cCross.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        cCross.stepPage(-1)
        val resCross70 = cCross.stepRow(0, +1) // 9 -> 10 (W = S+20 = 70 deg -> DETENT)
        assertEquals(XrShared.PALETTE_HAPTIC_DETENT, resCross70.hapticKind)

        val cCross90 = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuOn = true,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.CROSS,
                dmCrossOverhangDeg = 19f,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        cCross90.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        cCross90.stepPage(-1)
        val resCross90 = cCross90.stepRow(0, +1) // 19 -> 20 (W = S+40 = 90 deg -> TICK, NOT detent in CROSS!)
        assertTrue(resCross90.changed)
        assertEquals(20f, cCross90.global.dmCrossOverhangDeg, 1e-4f)
        assertEquals(XrShared.PALETTE_HAPTIC_TICK, resCross90.hapticKind)

        //    ABOVE: S+20 (e=10) -> TICK; S+40 (e=20) -> DETENT!
        val cAbove = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuOn = true,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.ABOVE,
                dmAboveOverhangDeg = 19f,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        assertArrayEquals(aboveBar.ticks, cAbove.danmakuWidthTicks()!!, 1e-4f)
        cAbove.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        cAbove.stepPage(-1)
        val resAbove90 = cAbove.stepRow(0, +1) // 19 -> 20 (W = S+40 = 90 deg -> DETENT in ABOVE!)
        assertEquals(XrShared.PALETTE_HAPTIC_DETENT, resAbove90.hapticKind)
    }

    @Test
    fun s8OnNewIntentClearsAllFilesLatchOnlyWhenAccepted() {
        // Early returns / rejections MUST preserve awaitingAllFilesSettingsReturn == true!
        val casesKeepLatch = listOf(
            LocalPlayerXR.classifyNewIntent(false, false, false, false, true, false), // player == null
            LocalPlayerXR.classifyNewIntent(true, true, false, false, true, false),   // relaunch != null
            LocalPlayerXR.classifyNewIntent(true, false, true, true, false, true),    // cast rejected
            LocalPlayerXR.classifyNewIntent(true, false, false, false, false, false), // null data URI
            LocalPlayerXR.classifyNewIntent(true, false, false, true, false, false),  // mode switch relaunch
        )
        for (action in casesKeepLatch) {
            assertNotEquals(LocalPlayerXR.NewIntentAction.ACCEPT, action)
            assertTrue(
                "Latch must stay true for non-accepted intent ($action)",
                LocalPlayerXR.nextAwaitingAllFilesAfterNewIntent(true, action),
            )
        }

        // Only an accepted new item clears awaitingAllFilesSettingsReturn!
        val acceptedLocal = LocalPlayerXR.classifyNewIntent(true, false, false, false, true, false)
        assertEquals(LocalPlayerXR.NewIntentAction.ACCEPT, acceptedLocal)
        assertFalse(LocalPlayerXR.nextAwaitingAllFilesAfterNewIntent(true, acceptedLocal))

        val acceptedPlugin = LocalPlayerXR.classifyNewIntent(true, false, false, true, false, true)
        assertEquals(LocalPlayerXR.NewIntentAction.ACCEPT, acceptedPlugin)
        assertFalse(LocalPlayerXR.nextAwaitingAllFilesAfterNewIntent(true, acceptedPlugin))
    }

    @Test
    fun a4MigrationResetsOldDefaultOverhangAndPreservesCustomOverhang() {
        // Upgraded v1 install with stored old default overhang (40 = 4.0 deg) -> reset to 100 (10.0 deg)
        val storeOldDefault = MapPrefsStore()
        storeOldDefault.putBoolean(PaletteStore.KEY_DMZONE_MIGRATED_V1, true)
        storeOldDefault.putInt(PaletteStore.KEY_DANMAKU_POSITION, com.limelight.local.danmaku.DanmakuPosition.CROSS.ordinal)
        storeOldDefault.putInt(PaletteStore.KEY_DM_ABOVE_OVERHANG_TENTHS, 40)
        storeOldDefault.putInt(PaletteStore.KEY_DM_BELOW_OVERHANG_TENTHS, 40)
        PaletteStore.migrateDanmakuZoneIfNeeded(storeOldDefault)
        val loadedDefault = PaletteStore.readGlobal(storeOldDefault)
        assertEquals(com.limelight.local.danmaku.DanmakuPosition.ABOVE, loadedDefault.danmakuPosition)
        assertEquals(10.0f, loadedDefault.dmAboveOverhangDeg, 1e-4f)
        assertEquals(10.0f, loadedDefault.dmBelowOverhangDeg, 1e-4f)

        // Upgraded v1 install where user customized overhang to 80 (8.0 deg) -> preserved!
        val storeCustom = MapPrefsStore()
        storeCustom.putBoolean(PaletteStore.KEY_DMZONE_MIGRATED_V1, true)
        storeCustom.putInt(PaletteStore.KEY_DANMAKU_POSITION, com.limelight.local.danmaku.DanmakuPosition.CROSS.ordinal)
        storeCustom.putInt(PaletteStore.KEY_DM_ABOVE_OVERHANG_TENTHS, 80)
        storeCustom.putInt(PaletteStore.KEY_DM_BELOW_OVERHANG_TENTHS, 120)
        PaletteStore.migrateDanmakuZoneIfNeeded(storeCustom)
        val loadedCustom = PaletteStore.readGlobal(storeCustom)
        assertEquals(8.0f, loadedCustom.dmAboveOverhangDeg, 1e-4f)
        assertEquals(12.0f, loadedCustom.dmBelowOverhangDeg, 1e-4f)
    }

    @Test
    fun a8NewPaletteHiddenPrefIgnoresLegacyRaiseToShowFalse() {
        val store = MapPrefsStore()
        // Simulate upgraded install that had the old raise-to-show pref set to false
        store.putBoolean(PreferenceConfiguration.VR_PALETTE_RAISE_TO_SHOW_PREF_STRING, false)

        // Steady front-floating console defaults hidden=true (wrist raise-to-show OFF)
        assertTrue(PaletteStore.isPaletteHidden(store))
        assertFalse(PaletteStore.isRaiseToShowEnabled(store))
        assertFalse(PreferenceConfiguration.paletteRaiseToShowOn(store))
        assertFalse(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrPaletteRaiseToShow)
        assertFalse(StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).paletteRaiseToShow)

        // Enabling raise-to-show writes checkbox_vr_palette_hidden = false
        PaletteStore.setPaletteHidden(store, false)
        assertFalse(PaletteStore.isPaletteHidden(store))
        assertTrue(PaletteStore.isRaiseToShowEnabled(store))
        assertFalse(store.getBoolean(PreferenceConfiguration.VR_PALETTE_HIDDEN_PREF_STRING, true))
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrPaletteRaiseToShow)

        PaletteStore.setPaletteHidden(store, true)
        assertTrue(PaletteStore.isPaletteHidden(store))
        assertFalse(PaletteStore.isRaiseToShowEnabled(store))
    }

    @Test
    fun a9PaletteDanmakuRenderHashDoesNotChurnOnScreenElevationDrag() {
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(
                screenFovDeg = 50f,
                danmakuOn = true,
                danmakuPosition = com.limelight.local.danmaku.DanmakuPosition.ABOVE,
                dmAboveOverhangDeg = 10f,
                dmAboveGapDeg = 1.0f,
                dmAboveRows = 3,
            ),
            danmakuSupported = true,
            cylinderSupported = true,
        )
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        c.screenCenterElevDeg = 0.0f
        val h0 = c.renderHash()

        // Dragging screen through elevations that don't change displayed zone values must produce identical hash!
        for (elev in floatArrayOf(1.2f, 4.7f, 10.3f, 20.0f, -15.5f)) {
            c.screenCenterElevDeg = elev
            assertEquals("Drag elevation $elev with unchanged displayed values must not redraw palette", h0, c.renderHash())
        }

        // Raising screen to +38 deg triggers ABOVE -> BELOW fallback -> displayed banner changes -> hash MUST change!
        c.screenCenterElevDeg = 38.0f
        assertNotEquals("Fallback state change must invalidate palette renderHash", h0, c.renderHash())
    }

    @Test
    fun partBSurroundDanmakuPaletteRowOrderNoTruncationPersistenceAndRows() {
        // 1. Palette row has exactly 5 entries in order: 上方 / 下方 / 环绕 / 跨屏 / 屏内
        val labels = PaletteController.danmakuPosChipLabels()
        assertEquals(listOf("上方", "下方", "环绕", "跨屏", "屏内"), labels.toList())
        assertEquals(5, PaletteController.DANMAKU_POS_CHIP_ORDER.size)

        val c = PaletteController(danmakuSupported = true)
        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertEquals(5, c.chipCount(XrShared.PALETTE_TAB_DANMAKU, 0, 0))

        // 2. Compact 5-chip geometry fits cleanly without truncation inside PALETTE_CTRL_W (592 px):
        //    gap = 6 px -> chipW = (592 - 24) / 5 = 113.6 px (2 CJK chars at 28 px take ~56 px, leaving > 55 px margin!)
        val chipW = PaletteController.chipWidthForCount(5)
        val gap = PaletteController.chipGapForCount(5)
        assertEquals(6f, gap, 1e-4f)
        assertEquals(113.6f, chipW, 0.05f)
        assertTrue("Chip width must comfortably fit 2-char CJK label without truncation", chipW >= 100f)

        // Hit-testing every chip center maps to the exact expected DanmakuPosition in order
        val expectedOrder = listOf(
            DanmakuPosition.ABOVE,
            DanmakuPosition.BELOW,
            DanmakuPosition.SURROUND,
            DanmakuPosition.CROSS,
            DanmakuPosition.INSIDE,
        )
        for (i in expectedOrder.indices) {
            val centerX = XrShared.PALETTE_CTRL_OFFSET_X + i * (chipW + gap) + chipW * 0.5f
            assertEquals(i, PaletteController.hitChipIndex(centerX, 5))
            c.selectChip(0, i)
            assertEquals(expectedOrder[i], c.global.danmakuPosition)
        }

        // 3. Selecting SURROUND: Page 1 reuses strip rows (default 3, 1..5), width & gap disabled
        c.selectChip(0, PaletteController.danmakuPositionToChipIndex(DanmakuPosition.SURROUND))
        assertEquals(DanmakuPosition.SURROUND, c.global.danmakuPosition)
        c.stepPage(-1) // Page 1
        assertEquals(1, c.danmakuPage)
        assertEquals(0b0100, c.activeRowMask()) // only row 2 (rows) active; rows 0 (width) & 1 (gap) disabled
        assertEquals("3 行", c.formatDanmakuRowsValue())
        c.stepRow(2, 2) // 3 -> 5
        assertEquals(5, c.global.dmAboveRows)
        assertEquals("5 行", c.formatDanmakuRowsValue())
        c.resetRow(2)
        assertEquals(3, c.global.dmAboveRows)

        // 4. Persistence round trip & default stays ABOVE (no migration)
        val freshStore = MapPrefsStore()
        assertEquals(DanmakuPosition.ABOVE, PaletteStore.readGlobal(freshStore).danmakuPosition)

        val saveStore = MapPrefsStore()
        PaletteStore.saveGlobal(
            saveStore,
            c.global.copy(danmakuPosition = DanmakuPosition.SURROUND, dmAboveRows = 4),
        )
        val loaded = PaletteStore.readGlobal(saveStore)
        assertEquals(DanmakuPosition.SURROUND, loaded.danmakuPosition)
        assertEquals(4, loaded.dmAboveRows)
        assertEquals(4, loaded.activeDanmakuRows())
    }

    @Test
    fun partCC2SavedPosesOutsideOldLimitsAndSizeAxisKeeps30To90() {
        // 1. Saved far small local pose (12.0 m @ 15 deg) round-trips in PaletteStore WITHOUT
        //    contaminating PC streaming StreamSettingsMapper (R1 separate local keys).
        val storeFar = MapPrefsStore()
        PaletteStore.saveGlobal(
            storeFar,
            GlobalPaletteSettings(screenFovDeg = 15.0f, screenDistM = 12.0f),
        )
        val defaultStreamFov = com.limelight.binding.video.ScreenReadout.fovDegFromFlatWidth(3.0f, 3.0f)
        val snapFar = StreamSettingsMapper.read(storeFar, HeadsetProfile.STANDARD)
        assertEquals(30, snapFar.actualScreenDistanceDm) // PC streaming stays untouched at 3.0 m default
        assertEquals(defaultStreamFov, snapFar.screenFovDeg, 0.5f)  // PC streaming stays untouched at default
        val palFar = PaletteStore.readGlobal(storeFar)
        assertEquals(12.0f, palFar.screenDistM, 0.05f)
        assertEquals(15.0f, palFar.screenFovDeg, 0.5f)

        // 2. Saved near wide pose (1.2 m @ 105 deg) & near small pose (1.2 m @ 28 deg) round-trip cleanly
        val storeNearWide = MapPrefsStore()
        PaletteStore.saveGlobal(
            storeNearWide,
            GlobalPaletteSettings(screenFovDeg = 105.0f, screenDistM = 1.2f),
        )
        val palNearWide = PaletteStore.readGlobal(storeNearWide)
        assertEquals(1.2f, palNearWide.screenDistM, 0.05f)
        assertEquals(105.0f, palNearWide.screenFovDeg, 1.5f)
        // PC streaming still unaffected!
        val snapNear = StreamSettingsMapper.read(storeNearWide, HeadsetProfile.STANDARD)
        assertEquals(30, snapNear.actualScreenDistanceDm)
        assertEquals(defaultStreamFov, snapNear.screenFovDeg, 0.5f)

        val storeNearSmall = MapPrefsStore()
        PaletteStore.saveGlobal(
            storeNearSmall,
            GlobalPaletteSettings(screenFovDeg = 28.0f, screenDistM = 1.2f),
        )
        val palNearSmall = PaletteStore.readGlobal(storeNearSmall)
        assertEquals(1.2f, palNearSmall.screenDistM, 0.05f)
        assertEquals(28.0f, palNearSmall.screenFovDeg, 2.0f)

        // 3. Size axis keeps its own 30..90 deg bounds without snapping when starting outside 30..90
        val cFarSmall = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 18.0f, screenDistM = 10.0f),
        )
        cFarSmall.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val shrinkAt18 = cFarSmall.stepRow(0, -1)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, shrinkAt18.hapticKind)
        assertFalse(shrinkAt18.changed)
        assertEquals(18.0f, cFarSmall.global.screenFovDeg, 1e-3f)
        val growFrom18 = cFarSmall.stepRow(0, +1)
        assertTrue(growFrom18.changed)
        assertEquals(19.0f, cFarSmall.global.screenFovDeg, 1e-3f)
        assertEquals(10.0f, cFarSmall.global.screenDistM, 1e-3f)

        val cNearWide = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 102.0f, screenDistM = 1.2f),
        )
        cNearWide.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val growAt102 = cNearWide.stepRow(0, +1)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, growAt102.hapticKind)
        assertFalse(growAt102.changed)
        assertEquals(102.0f, cNearWide.global.screenFovDeg, 1e-3f)
        val shrinkFrom102 = cNearWide.stepRow(0, -1)
        assertTrue(shrinkFrom102.changed)
        assertEquals(101.0f, cNearWide.global.screenFovDeg, 1e-3f)
        assertEquals(1.2f, cNearWide.global.screenDistM, 1e-3f)

        // 4. R4: Palette size slider drag starts relatively from real FOV with ZERO jump,
        //    and readout shows the true FOV (18° / 105°).
        val cSliderLow = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 18.0f, screenDistM = 10.0f),
        )
        cSliderLow.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals("18°", cSliderLow.formatSizeValue())
        val row0Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 0.5f
        val sliderLeft = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X).toFloat()
        val trackW = XrShared.PALETTE_SLIDER_W.toFloat()
        val midTrackX = sliderLeft + trackW * 0.5f
        // Touching middle of slider at 18° MUST NOT jump to 60°!
        cSliderLow.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX, hoverY = row0Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(18.0f, cSliderLow.global.screenFovDeg, 1e-3f)
        // Dragging further left stays at 18° (never shrinks below real value)
        cSliderLow.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX - trackW * 0.2f, hoverY = row0Y, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(18.0f, cSliderLow.global.screenFovDeg, 1e-3f)
        // Dragging right by +0.25 of track (+15°) smoothly brings FOV to 33°
        cSliderLow.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX + trackW * 0.25f, hoverY = row0Y, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(33.0f, cSliderLow.global.screenFovDeg, 0.2f)
        cSliderLow.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX + trackW * 0.25f, hoverY = row0Y, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )

        val cSliderHigh = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 105.0f, screenDistM = 1.2f),
        )
        cSliderHigh.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals("105°", cSliderHigh.formatSizeValue())
        cSliderHigh.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX, hoverY = row0Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(105.0f, cSliderHigh.global.screenFovDeg, 1e-3f) // zero jump on touch!
        cSliderHigh.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX + trackW * 0.2f, hoverY = row0Y, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(105.0f, cSliderHigh.global.screenFovDeg, 1e-3f) // cannot enlarge further!
        cSliderHigh.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = midTrackX - trackW * 0.3f, hoverY = row0Y, clickState = 2,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(87.0f, cSliderHigh.global.screenFovDeg, 0.2f) // smooth -18° inward!

        // 5. R9: TransportBar.computeTexX honors barScale identically to native hit-test
        val wPhys = com.limelight.binding.video.ScreenReadout.flatWidthMeters(50.0f, 3.0f)
        val sc12 = com.limelight.binding.video.ScreenReadout.transportScaleForDistance(wPhys, 12.0f)
        val barBaseWFrac = 1.0f - 2.0f * XrShared.TRANSPORT_MARGIN_FRAC
        val barAspectInv = XrShared.TRANSPORT_HEIGHT.toFloat() / XrShared.TRANSPORT_WIDTH.toFloat()
        val edgeU = 0.5f + 0.5f * barBaseWFrac * sc12 - 0.02f
        val barHFrac = barBaseWFrac * sc12 * (16.0f / 9.0f) * barAspectInv
        val midV = 1.0f - (XrShared.TRANSPORT_MARGIN_FRAC + barHFrac * 0.5f)
        assertTrue(TransportBar.computeTexX(edgeU, midV, 16.0f / 9.0f, 0.0f, 1.0f).isNaN())
        assertFalse(TransportBar.computeTexX(edgeU, midV, 16.0f / 9.0f, 0.0f, sc12).isNaN())
    }

    @Test
    fun floatSliderRowsDragOnlyFromAPressOnTheirOwnTrack() {
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 55f, screenDistM = 2.5f, screenCurvaturePct = 25),
        )
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val row1Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        fun frame(x: Float, clickState: Int) = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = x, hoverY = row1Y, clickState = clickState,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        val gapX = (XrShared.PALETTE_ROW_X + 550).toFloat()
        val chipX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + XrShared.PALETTE_CHIP_W / 2).toFloat()
        val trackNearX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_FLOAT_SLIDER_OFFSET_X).toFloat()
        val trackMidX = trackNearX + XrShared.PALETTE_FLOAT_SLIDER_W / 2f

        // The 巨幕 chip pressed, then held on across onto the track's near end: the preset's 30 m
        // stays, it does not jump to the 0.5 m end
        val on = frame(chipX, 1)
        assertTrue(on.screenGiantChanged)
        assertEquals(30f, c.global.screenDistM, 1e-4f)
        val heldOver = frame(trackNearX, 2)
        assertFalse(heldOver.screenChanged)
        assertEquals(30f, c.global.screenDistM, 1e-4f)
        assertTrue(c.global.screenGiant)
        frame(trackNearX, 0)

        // Down in the gap between the chip and the track: nothing, before or while held on
        val gap = frame(gapX, 1)
        assertFalse(gap.screenChanged)
        assertFalse(frame(trackNearX, 2).screenChanged)
        assertFalse(frame(trackMidX, 2).screenChanged)
        assertEquals(30f, c.global.screenDistM, 1e-4f)
        frame(trackMidX, 0)

        // Down on the track it drags, and goes on dragging while held (back at 55 deg, 2.5 m
        // first, where a distance change keeping the width has room either way)
        c.toggleScreenGiant()
        assertEquals(2.5f, c.global.screenDistM, 1e-4f)
        val down = frame(trackMidX, 1)
        assertTrue(down.screenChanged)
        val mid = c.global.screenDistM
        assertTrue(mid > 3f && mid < 10f) // the middle of a 0.5..40 m log track: ~4.5 m
        val drag = frame(trackNearX, 2)
        assertTrue(drag.screenChanged)
        assertTrue(c.global.screenDistM < 2f)
        frame(trackNearX, 0)

        // A drag that began on one row does not carry onto another page's row under the ray
        frame(trackMidX, 1)
        val atMid = c.global.screenDistM
        c.selectTab(XrShared.PALETTE_TAB_3D)
        val floatBefore = c.global.floatPct
        val crossTab = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = trackNearX, hoverY = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 2.5f,
            clickState = 2, rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertFalse(crossTab.changed)
        assertEquals(floatBefore, c.global.floatPct)
        assertEquals(atMid, c.global.screenDistM, 1e-4f)

        // The 3D page 2's 漂浮感 row (自动 chip + short track, row 1) the same: a press in the gap drags nothing
        val d = PaletteController(initialGlobal = GlobalPaletteSettings(floatAuto = false, floatPct = 30))
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { d.stepPage(-1) }
        val row1Y3d = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        fun frame3d(x: Float, clickState: Int) = d.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = x, hoverY = row1Y3d, clickState = clickState,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        frame3d(gapX, 1)
        assertFalse(frame3d(trackNearX, 2).changed)
        assertEquals(30, d.global.floatPct)
        frame3d(trackNearX, 0)
        frame3d(trackMidX, 1)
        assertEquals(25, d.global.floatPct)
        assertTrue(frame3d(trackNearX, 2).changed)
        assertEquals(0, d.global.floatPct)
    }

    @Test
    fun savedScreenDimsReachThePaletteBeforeThePressMadeOnTheirFrame() {
        val row1Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        val row2Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 2.5f
        val chipX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + XrShared.PALETTE_CHIP_W / 2).toFloat()
        val curveX = XrShared.PALETTE_ROW_X + XrShared.PALETTE_SLIDER_OFFSET_X + XrShared.PALETTE_SLIDER_W * 0.75f

        // The render thread offers a frame's saved size and distance before its input: one drain
        // carries both, and a drain with the saved numbers alone says there is no input
        val mailbox = PaletteInputMailbox()
        val drained = PaletteDrainedInput()
        assertTrue(mailbox.offerSavedScreenDims(62f, 7.5f))
        assertFalse(mailbox.offerFromRenderThread(true, true, false, false, chipX, row1Y, 1, 0, false, 0, 0))
        assertTrue(mailbox.drainOnWorker(drained))
        assertTrue(drained.screenDimsSaved)
        assertEquals(62f, drained.savedFovDeg, 1e-4f)
        assertEquals(7.5f, drained.savedDistM, 1e-4f)
        assertTrue(drained.inputFresh)
        assertEquals(1, drained.clickState)
        assertTrue(mailbox.offerSavedScreenDims(63f, 8f))
        assertTrue(mailbox.drainOnWorker(drained))
        assertTrue(drained.screenDimsSaved)
        assertEquals(63f, drained.savedFovDeg, 1e-4f)
        assertFalse(drained.inputFresh)
        assertEquals(0, drained.clickState)
        assertEquals(0, drained.rowStep)
        assertFalse(mailbox.drainOnWorker(drained))
        // Input alone carries no saved numbers
        assertTrue(mailbox.offerFromRenderThread(true, true, false, false, chipX, row2Y, 0, 0, false, 0, 0))
        assertTrue(mailbox.drainOnWorker(drained))
        assertFalse(drained.screenDimsSaved)
        assertTrue(drained.inputFresh)
        // A reset drops saved numbers not yet drained
        mailbox.offerSavedScreenDims(64f, 9f)
        mailbox.reset()
        assertFalse(mailbox.drainOnWorker(drained))

        // On the worker's path: the 巨幕 chip pressed on the frame a stick adjust's glide landed
        // keeps the landed size and distance as the ones it goes back to (not those from before
        // the adjust)
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 55f, screenDistM = 2.5f, screenCurvaturePct = 25),
        )
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val m = PaletteInputMailbox()
        val d = PaletteDrainedInput()
        m.offerSavedScreenDims(62f, 7.5f)
        m.offerFromRenderThread(true, true, false, false, chipX, row1Y, 1, 0, false, 0, 0)
        assertTrue(m.drainOnWorker(d))
        val giant = applyDrainedPaletteInput(c, d)
        assertNotNull(giant)
        assertTrue(giant!!.screenGiantChanged)
        assertTrue(c.global.screenGiant)
        assertEquals(62f, c.global.giantPrevFovDeg, 1e-4f)
        assertEquals(7.5f, c.global.giantPrevDistM, 1e-4f)
        // ... so switching it off again goes back to where the adjust left the screen
        c.toggleScreenGiant()
        assertEquals(62f, c.global.screenFovDeg, 1e-4f)
        assertEquals(7.5f, c.global.screenDistM, 1e-4f)

        // A curvature press on such a frame sends the landed size and distance with the new curve
        val c2 = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 55f, screenDistM = 2.5f, screenCurvaturePct = 25),
        )
        c2.selectTab(XrShared.PALETTE_TAB_SCREEN)
        m.reset()
        m.offerSavedScreenDims(62f, 7.5f)
        m.offerFromRenderThread(true, true, false, false, curveX, row2Y, 1, 0, false, 0, 0)
        assertTrue(m.drainOnWorker(d))
        val curve = applyDrainedPaletteInput(c2, d)
        assertNotNull(curve)
        assertTrue(curve!!.screenChanged)
        assertFalse(curve.screenGiantChanged)
        assertNotEquals(25, c2.global.screenCurvaturePct)
        assertEquals(62f, c2.global.screenFovDeg, 1e-4f)
        assertEquals(7.5f, c2.global.screenDistM, 1e-4f)
        // The saved numbers alone: synced, no input applied
        m.offerSavedScreenDims(64f, 9f)
        assertTrue(m.drainOnWorker(d))
        assertNull(applyDrainedPaletteInput(c2, d))
        assertEquals(64f, c2.global.screenFovDeg, 1e-4f)
        assertEquals(9f, c2.global.screenDistM, 1e-4f)
    }

    @Test
    fun giantScreenChipTogglesTheFarPresetAndBack() {
        val giantFov = com.limelight.binding.video.ScreenReadout.GIANT_FOV_DEG
        val giantDist = com.limelight.binding.video.ScreenReadout.GIANT_DIST_M
        val c = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 55f, screenDistM = 2.5f, screenCurvaturePct = 25),
        )
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        // The 距离 row is the chip + track layout now, still a slider row for native's near-ray
        assertEquals(PaletteController.RowControlKind.FLOAT_SLIDER, c.rowKind(XrShared.PALETTE_TAB_SCREEN, 0, 1))
        assertEquals(0b0111, c.sliderRowMask())

        // Pointing at the chip and clicking it: 80 deg at 30 m, the old size and distance kept
        val row1Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        val chipX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + XrShared.PALETTE_CHIP_W / 2).toFloat()
        val on = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = chipX, hoverY = row1Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(on.screenChanged)
        assertTrue(on.screenGiantChanged)
        assertTrue(on.saveGlobalSettings)
        assertTrue(c.global.screenGiant)
        assertEquals(giantFov, c.global.screenFovDeg, 1e-4f)
        assertEquals(giantDist, c.global.screenDistM, 1e-4f)
        assertEquals(55f, c.global.giantPrevFovDeg, 1e-4f)
        assertEquals(2.5f, c.global.giantPrevDistM, 1e-4f)
        assertEquals(25, c.global.screenCurvaturePct) // the curve is the user's, left alone
        assertEquals("30.0 m", c.formatDistValue())
        c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = chipX, hoverY = row1Y, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )

        // Again: back to what it replaced (A/B)
        val off = c.toggleScreenGiant()
        assertTrue(off.screenGiantChanged)
        assertFalse(c.global.screenGiant)
        assertEquals(55f, c.global.screenFovDeg, 1e-4f)
        assertEquals(2.5f, c.global.screenDistM, 1e-4f)

        // The distance track sits after the chip, its right end the 40 m far end, where the
        // 50.3 m wide 巨幕 is 64.3 deg. Dragging there is a plain change and puts the chip off
        c.toggleScreenGiant()
        val trackRightX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_FLOAT_SLIDER_OFFSET_X
            + XrShared.PALETTE_FLOAT_SLIDER_W).toFloat()
        val drag = c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = trackRightX, hoverY = row1Y, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(drag.screenChanged)
        assertFalse(drag.screenGiantChanged)
        assertFalse(c.global.screenGiant)
        assertEquals(com.limelight.binding.video.ScreenReadout.DIST_MAX_M, c.global.screenDistM, 1e-3f)
        assertEquals(64.3f, c.global.screenFovDeg, 0.1f)
        c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = trackRightX, hoverY = row1Y, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )

        // A size step, a distance step and the distance reset each put it off where they leave it
        c.toggleScreenGiant()
        assertTrue(c.global.screenGiant)
        c.stepRow(0, -1)
        assertFalse(c.global.screenGiant)
        assertEquals(79f, c.global.screenFovDeg, 1e-3f)
        c.toggleScreenGiant()
        assertEquals(79f, c.global.giantPrevFovDeg, 1e-3f)
        c.stepRow(1, 1)
        assertFalse(c.global.screenGiant)
        c.toggleScreenGiant()
        c.resetRow(1)
        assertFalse(c.global.screenGiant)
        // The reset goes to 3 m: the 50.3 m wide screen would be 110 deg there, so the size is
        // held to the size row's 90 deg and the width with it
        assertEquals(com.limelight.binding.video.ScreenReadout.FOV_MAX_DEG, c.global.screenFovDeg, 1e-3f)
        assertEquals(PaletteController.DEFAULT_DIST_M, c.global.screenDistM, 1e-3f)
        assertEquals(com.limelight.binding.video.ScreenReadout.flatWidthMeters(90f, 3f), c.screenNominalWidthM, 1e-3f)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 1))

        // The stick adjust's save: the same numbers keep it on, others put it off
        c.toggleScreenGiant()
        assertTrue(c.global.screenGiant)
        c.syncExternalScreen(giantFov, giantDist)
        assertTrue(c.global.screenGiant)
        c.syncExternalScreen(giantFov, 31.2f)
        assertFalse(c.global.screenGiant)
        assertEquals(31.2f, c.global.screenDistM, 1e-3f)

        // In a 3D theater room the wall holds the screen: no preset there
        val room = PaletteController(
            initialGlobal = GlobalPaletteSettings(environment = PaletteEnvironment.THEATER),
        )
        val inRoom = room.toggleScreenGiant()
        assertFalse(inRoom.changed)
        assertFalse(room.global.screenGiant)
    }

    @Test
    fun giantScreenChipPersistsWhileTheScreenStaysOnThePreset() {
        val store = MapPrefsStore()
        PaletteStore.saveGlobal(
            store,
            GlobalPaletteSettings(
                screenFovDeg = com.limelight.binding.video.ScreenReadout.GIANT_FOV_DEG,
                screenDistM = com.limelight.binding.video.ScreenReadout.GIANT_DIST_M,
                screenGiant = true,
                giantPrevFovDeg = 62f,
                giantPrevDistM = 1.2f,
            ),
        )
        val back = PaletteStore.readGlobal(store)
        assertTrue(back.screenGiant)
        assertEquals(80f, back.screenFovDeg, 0.05f) // stored as a 50.35 m width in centimetres
        assertEquals(30f, back.screenDistM, 1e-3f)
        assertEquals(62f, back.giantPrevFovDeg, 0.05f)
        assertEquals(1.2f, back.giantPrevDistM, 1e-3f)
        // Switching it off after the restart lands on what it replaced before
        val c = PaletteController(initialGlobal = back)
        c.toggleScreenGiant()
        assertEquals(62f, c.global.screenFovDeg, 0.05f)
        assertEquals(1.2f, c.global.screenDistM, 1e-3f)

        // A flag left on while the size and distance say otherwise (written by something that
        // does not know the chip) reads as off
        val stale = MapPrefsStore()
        PaletteStore.saveGlobal(
            stale,
            GlobalPaletteSettings(screenFovDeg = 80f, screenDistM = 12f, screenGiant = true),
        )
        assertFalse(PaletteStore.readGlobal(stale).screenGiant)

        // A store from before the chip: off, with the default size and distance to go back to
        val fresh = PaletteStore.readGlobal(MapPrefsStore())
        assertFalse(fresh.screenGiant)
        assertEquals(50f, fresh.giantPrevFovDeg, 1e-3f)
        assertEquals(3.0f, fresh.giantPrevDistM, 1e-3f)
    }

    @Test
    fun surroundSpherePersistenceRoundTripMigrationDefaultAndResetToAuto() {
        // 1. Migration default: legacy store without vr_dm_surround_* keys defaults to automatic placement
        val legacyStore = MapPrefsStore()
        legacyStore.putInt(PaletteStore.KEY_DANMAKU_POSITION, DanmakuPosition.SURROUND.ordinal)
        val migrated = PaletteStore.readGlobal(legacyStore)
        assertEquals(DanmakuPosition.SURROUND, migrated.danmakuPosition)
        assertFalse(migrated.dmSurroundManual)
        assertEquals(0.0f, migrated.dmSurroundAzOffsetDeg, 1e-3f)
        assertEquals(-28.0f, migrated.dmSurroundElevDeg, 1e-3f)
        assertEquals(1.8f, migrated.dmSurroundRadiusM, 1e-3f)

        // 2. Round-trip persistence of manual azimuth offset, elevation (above eye level), and radius
        val manual = migrated.copy(
            dmSurroundManual = true,
            dmSurroundAzOffsetDeg = -47.5f,
            dmSurroundElevDeg = 32.5f,
            dmSurroundRadiusM = 4.25f,
        )
        PaletteStore.saveGlobal(legacyStore, manual)
        val reloaded = PaletteStore.readGlobal(legacyStore)
        assertTrue(reloaded.dmSurroundManual)
        assertEquals(-47.5f, reloaded.dmSurroundAzOffsetDeg, 0.1f)
        assertEquals(32.5f, reloaded.dmSurroundElevDeg, 0.1f)
        assertEquals(4.25f, reloaded.dmSurroundRadiusM, 0.01f)

        // 3. Clamps out-of-range values on save/read (-70..+70 deg, 0.8..6.0 m, wrapped az -180..+180)
        val extreme = manual.copy(
            dmSurroundAzOffsetDeg = 225.0f, // wraps to -135 deg
            dmSurroundElevDeg = 88.0f,      // clamps to +70 deg
            dmSurroundRadiusM = 9.5f,       // clamps to 6.0 m
        )
        PaletteStore.saveGlobal(legacyStore, extreme)
        val clamped = PaletteStore.readGlobal(legacyStore)
        assertEquals(-135.0f, clamped.dmSurroundAzOffsetDeg, 0.1f)
        assertEquals(70.0f, clamped.dmSurroundElevDeg, 0.1f)
        assertEquals(6.0f, clamped.dmSurroundRadiusM, 0.01f)

        // 4. PaletteStore.resetDanmakuZoneDefaults returns surround to automatic
        val resetDefaults = PaletteStore.resetDanmakuZoneDefaults(clamped)
        assertFalse(resetDefaults.dmSurroundManual)
        assertEquals(0.0f, resetDefaults.dmSurroundAzOffsetDeg, 1e-3f)
        assertEquals(-28.0f, resetDefaults.dmSurroundElevDeg, 1e-3f)
        assertEquals(1.8f, resetDefaults.dmSurroundRadiusM, 1e-3f)

        // 5. PaletteController sync / apply / resetSurroundToAuto (screen recenter)
        val ctrl = PaletteController(initialGlobal = migrated)
        ctrl.syncSurroundSphereDrag(
            active = true,
            axis = XrShared.DMZONE_AXIS_SURROUND_DIST,
            manual = true,
            azOffsetDeg = 60.0f,
            elevDeg = 25.0f,
            radiusM = 3.2f,
        )
        assertTrue(ctrl.global.dmSurroundManual)
        assertEquals(60.0f, ctrl.global.dmSurroundAzOffsetDeg, 1e-3f)
        assertEquals(25.0f, ctrl.global.dmSurroundElevDeg, 1e-3f)
        assertEquals(3.2f, ctrl.global.dmSurroundRadiusM, 1e-3f)

        ctrl.resetSurroundToAuto()
        assertFalse(ctrl.global.dmSurroundManual)
        assertEquals(0.0f, ctrl.global.dmSurroundAzOffsetDeg, 1e-3f)
        assertEquals(-28.0f, ctrl.global.dmSurroundElevDeg, 1e-3f)
        assertEquals(1.8f, ctrl.global.dmSurroundRadiusM, 1e-3f)

        // 6. Readout formatting & bar progress for elevation deg and distance m
        val posText = com.limelight.binding.video.ScreenReadout.formatSurroundReadoutDisplay(
            XrShared.DMZONE_AXIS_SURROUND_POS, 250, 240,
        )
        assertTrue("Expected +25° in $posText", posText.contains("+25°"))
        assertTrue("Expected 2.4 m in $posText", posText.contains("2.4 m"))
        val distText = com.limelight.binding.video.ScreenReadout.formatSurroundReadoutDisplay(
            XrShared.DMZONE_AXIS_SURROUND_DIST, -180, 480,
        )
        assertTrue("Expected 4.8 m in $distText", distText.contains("4.8 m"))
        assertTrue("Expected -18° in $distText", distText.contains("-18°"))
        val posBar = com.limelight.binding.video.ScreenReadout.computeSurroundReadoutBar(
            XrShared.DMZONE_AXIS_SURROUND_POS, 0, 180,
        )
        assertEquals(0.5f, posBar.progress, 1e-3f)
        val distBarMin = com.limelight.binding.video.ScreenReadout.computeSurroundReadoutBar(
            XrShared.DMZONE_AXIS_SURROUND_DIST, 0, 80,
        )
        val distBarMax = com.limelight.binding.video.ScreenReadout.computeSurroundReadoutBar(
            XrShared.DMZONE_AXIS_SURROUND_DIST, 0, 600,
        )
        assertEquals(0.0f, distBarMin.progress, 1e-3f)
        assertEquals(1.0f, distBarMax.progress, 1e-3f)
    }

    private fun distRowX(distM: Float): Float {
        val frac = (Math.log((distM / ScreenReadout.DIST_MIN_M).toDouble()) / Math.log((ScreenReadout.DIST_MAX_M / ScreenReadout.DIST_MIN_M).toDouble())).toFloat()
        return XrShared.PALETTE_ROW_X + XrShared.PALETTE_FLOAT_SLIDER_OFFSET_X + XrShared.PALETTE_FLOAT_SLIDER_W * frac
    }

    private fun dragDist(c: PaletteController, vararg distM: Float) {
        val row1Y = XrShared.PALETTE_ROW_Y0 + XrShared.PALETTE_ROW_H * 1.5f
        for (d in distM) {
            c.processFrameInput(
                open = true, pinned = true, handTrackingMode = false, dimFallback = false,
                hoverX = distRowX(d), hoverY = row1Y, clickState = if (d == distM.first()) 1 else 2,
                rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
            )
        }
        c.processFrameInput(
            open = true, pinned = true, handTrackingMode = false, dimFallback = false,
            hoverX = distRowX(distM.last()), hoverY = row1Y, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
    }

    @Test
    fun paletteDistanceRoundTripComesBackToTheSizeItLeft() {
        val w0 = ScreenReadout.flatWidthMeters(50f, 3f)
        // One drag: out to the 40 m end and back to 3 m
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        dragDist(c, 3f, 10f, 25f, 40f, 20f, 6f, 3f)
        assertEquals(3f, c.global.screenDistM, 1e-3f)
        assertEquals(50f, c.global.screenFovDeg, 1e-2f)
        assertEquals(w0, c.screenNominalWidthM, 1e-3f)
        // ...and in to the 0.5 m end and back
        dragDist(c, 3f, 1.2f, 0.5f, 2f, 3f)
        assertEquals(3f, c.global.screenDistM, 1e-3f)
        assertEquals(50f, c.global.screenFovDeg, 1e-2f)

        // Many drags and steps: out to 40 m by steps, back in by drags; the angle on the way is
        // the one the width makes there
        repeat(80) { c.stepRow(1, 1) }
        assertEquals(ScreenReadout.DIST_MAX_M, c.global.screenDistM, 1e-3f)
        assertEquals(12f, c.global.screenFovDeg, 1e-3f)
        dragDist(c, 40f, 30f)
        dragDist(c, 30f, 8f)
        assertEquals(ScreenReadout.fovForNominalWidth(w0, c.global.screenDistM), c.global.screenFovDeg, 1e-2f)
        repeat(80) { c.stepRow(1, -1) }
        assertEquals(ScreenReadout.DIST_MIN_M, c.global.screenDistM, 1e-3f)
        assertEquals(110f, c.global.screenFovDeg, 1e-3f)
        dragDist(c, 0.5f, 3f)
        assertEquals(3f, c.global.screenDistM, 1e-3f)
        assertEquals(50f, c.global.screenFovDeg, 1e-2f)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 0))
    }

    @Test
    fun distanceResetAfterAPushPutsBackTheSize() {
        // Pushed out to 40 m (12 deg), the reset brings 50 deg back at 3 m: no size to reset
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        dragDist(c, 3f, 40f)
        assertEquals(12f, c.global.screenFovDeg, 1e-3f)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 0))
        val reset = c.resetRow(1)
        assertTrue(reset.screenChanged)
        assertEquals(PaletteController.DEFAULT_DIST_M, c.global.screenDistM, 1e-4f)
        assertEquals(50f, c.global.screenFovDeg, 1e-4f)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 0))
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 1))
        // Pulled in to 0.5 m (110 deg): the same
        dragDist(c, 3f, 0.5f)
        assertEquals(110f, c.global.screenFovDeg, 1e-3f)
        c.resetRow(1)
        assertEquals(50f, c.global.screenFovDeg, 1e-4f)
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SCREEN, 0, 0))

        // A screen saved pushed out before the width was kept (a 12 deg, 8.4 m wide one at 40 m)
        // is that width: 109 deg at 3 m, held to the size row's 90
        val old = PaletteController()
        old.selectTab(XrShared.PALETTE_TAB_SCREEN)
        old.syncExternalScreen(12f, 40f)
        old.resetRow(1)
        assertEquals(90f, old.global.screenFovDeg, 1e-4f)
        assertEquals(ScreenReadout.flatWidthMeters(90f, 3f), old.screenNominalWidthM, 1e-3f)
        // ...and a narrow one at 0.5 m, held to 30
        old.syncExternalScreen(30f, 0.5f)
        old.resetRow(1)
        assertEquals(30f, old.global.screenFovDeg, 1e-4f)
        assertEquals(ScreenReadout.flatWidthMeters(30f, 3f), old.screenNominalWidthM, 1e-3f)

        // A size within the size row's reset tolerance of 50 lands on it exactly
        val near = PaletteController(
            initialGlobal = GlobalPaletteSettings(screenFovDeg = 12f, screenDistM = 40f,
                screenNominalWidthM = ScreenReadout.flatWidthMeters(50.3f, 3f)),
        )
        near.selectTab(XrShared.PALETTE_TAB_SCREEN)
        near.resetRow(1)
        assertEquals(50f, near.global.screenFovDeg, 1e-4f)
        assertEquals(ScreenReadout.flatWidthMeters(50f, 3f), near.screenNominalWidthM, 1e-4f)
    }

    @Test
    fun aSizeChangeAfterAPushIsTheWidthTheDistanceKeepsFromThen() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        dragDist(c, 3f, 40f)
        assertEquals(12f, c.global.screenFovDeg, 1e-3f)
        // Larger by the size row at 40 m: the width is the one now shown there
        repeat(18) { c.stepRow(0, 1) }
        assertEquals(30f, c.global.screenFovDeg, 1e-3f)
        assertEquals(40f, c.global.screenDistM, 1e-3f)
        val w30 = ScreenReadout.flatWidthMeters(30f, 40f)
        assertEquals(w30, c.screenNominalWidthM, 1e-3f)
        // ...and the distance keeps that one: 30 m and back to 40 m
        dragDist(c, 40f, 30f)
        assertEquals(ScreenReadout.fovForNominalWidth(w30, 30f), c.global.screenFovDeg, 1e-2f)
        dragDist(c, 30f, 40f)
        assertEquals(30f, c.global.screenFovDeg, 1e-2f)
        // Smaller at 12 deg is at the limit and leaves the narrower width the push kept
        val d = PaletteController()
        d.selectTab(XrShared.PALETTE_TAB_SCREEN)
        dragDist(d, 3f, 40f)
        d.stepRow(0, -1)
        assertEquals(12f, d.global.screenFovDeg, 1e-3f)
        assertEquals(ScreenReadout.flatWidthMeters(50f, 3f), d.screenNominalWidthM, 1e-3f)
        // The 巨幕 preset keeps its own width and puts back the one it replaced
        d.toggleScreenGiant()
        assertEquals(ScreenReadout.flatWidthMeters(80f, 30f), d.screenNominalWidthM, 1e-2f)
        d.toggleScreenGiant()
        assertEquals(12f, d.global.screenFovDeg, 1e-3f)
        assertEquals(ScreenReadout.flatWidthMeters(50f, 3f), d.screenNominalWidthM, 1e-3f)
        d.resetRow(1)
        assertEquals(50f, d.global.screenFovDeg, 1e-3f)
    }

    @Test
    fun stickSavedNominalWidthReachesThePaletteAndPersists() {
        val w0 = ScreenReadout.flatWidthMeters(50f, 3f)
        // The stick pushed the screen out to 40 m: saved at 12 deg, with the width it kept
        val m = PaletteInputMailbox()
        val d = PaletteDrainedInput()
        assertTrue(m.offerSavedScreenDims(12f, 40f, w0))
        assertTrue(m.drainOnWorker(d))
        assertEquals(w0, d.savedNominalWidthM, 1e-4f)
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertNull(applyDrainedPaletteInput(c, d))
        assertEquals(12f, c.global.screenFovDeg, 1e-3f)
        assertEquals(w0, c.screenNominalWidthM, 1e-4f)
        // Brought back by the palette: the angle it had
        dragDist(c, 40f, 3f)
        assertEquals(50f, c.global.screenFovDeg, 1e-2f)

        // Saved and read back with the giant preset's replaced width too
        val store = MapPrefsStore()
        val g = PaletteController(initialGlobal = GlobalPaletteSettings(screenFovDeg = 12f, screenDistM = 40f,
            screenNominalWidthM = w0))
        g.toggleScreenGiant()
        PaletteStore.saveGlobal(store, g.global)
        val back = PaletteController(initialGlobal = PaletteStore.readGlobal(store))
        back.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertTrue(back.global.screenGiant)
        assertEquals(ScreenReadout.flatWidthMeters(80f, 30f), back.screenNominalWidthM, 0.01f)
        assertEquals(w0, back.global.giantPrevNominalWidthM, 1e-3f)
        back.toggleScreenGiant()
        assertEquals(12f, back.global.screenFovDeg, 0.05f)
        assertEquals(w0, back.screenNominalWidthM, 1e-3f)
        back.resetRow(1)
        assertEquals(50f, back.global.screenFovDeg, 1e-2f)

        // No width with the save (0): the width the 12 deg screen shows
        val m2 = PaletteInputMailbox()
        m2.offerSavedScreenDims(12f, 40f)
        assertTrue(m2.drainOnWorker(d))
        val c2 = PaletteController()
        applyDrainedPaletteInput(c2, d)
        assertEquals(ScreenReadout.flatWidthMeters(12f, 40f), c2.screenNominalWidthM, 1e-3f)
    }


    @Test
    fun aCornerResizeIsSavedAsAnAdjustAndSurvivesAPaletteSaveAndARestart() {
        // Review report: 50 deg at 3 m dragged by a corner to 70 deg at 3 m, then any palette
        // save wrote 50 deg (and its W) back, and after a restart a push to 3.1 m showed 48.6 deg
        val w70 = ScreenReadout.flatWidthMeters(70f, 3f)
        val store = MapPrefsStore()
        PaletteStore.saveGlobal(store, GlobalPaletteSettings(screenFovDeg = 50f, screenDistM = 3f))
        val c = PaletteController(initialGlobal = PaletteStore.readGlobal(store))
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals(50f, c.global.screenFovDeg, 0.05f) // the centimetre keys

        // The resize let go: native's IN_ADJUST_SAVED with its angle, distance and W, which the
        // renderer writes to the local keys and hands the palette through the mailbox
        val fovOut = Math.round(70f * 10f) / 10f
        val distOut = Math.round(3f * 100f) / 100f
        val wOut = Math.round(w70 * 1000f) / 1000f
        PreferenceConfiguration.saveLocalScreenDimensions(store, fovOut, distOut, wOut)
        val m = PaletteInputMailbox()
        val d = PaletteDrainedInput()
        assertTrue(m.offerSavedScreenDims(fovOut, distOut, wOut))
        assertTrue(m.drainOnWorker(d))
        applyDrainedPaletteInput(c, d)
        assertEquals(70f, c.global.screenFovDeg, 1e-3f)
        assertEquals(3f, c.global.screenDistM, 1e-3f)
        assertEquals(wOut, c.screenNominalWidthM, 1e-4f)

        // Some other palette setting saved: the keys keep the resize's size, distance and W
        PaletteStore.saveGlobal(store, c.global.copy(floatPct = 20))
        val ps: com.limelight.local.stream.PrefsStore = store
        val sizeM = LocalScreenDims.sizeCm(ps, 30) / 100f
        val distM = LocalScreenDims.distCm(ps, 30) / 100f
        assertEquals(3f, distM, 1e-3f)
        assertEquals(70f, ScreenReadout.fovDegFromFlatWidth(sizeM, distM), 0.1f)
        assertEquals(wOut, LocalScreenDims.nominalWidthMm(ps) / 1000f, 1e-4f)

        // Restart: the palette reads it back, and a push to 3.1 m keeps the angle the resize
        // left (2 atan(W / 6.2) = 68.2 deg, not the 48.6 deg of the 50 deg width)
        val back = PaletteController(initialGlobal = PaletteStore.readGlobal(store))
        back.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals(70f, back.global.screenFovDeg, 0.1f)
        assertEquals(wOut, back.screenNominalWidthM, 1e-3f)
        dragDist(back, 3f, 3.1f)
        val want = ScreenReadout.fovForNominalWidth(wOut, 3.1f)
        assertEquals(want, back.global.screenFovDeg, 0.05f)
        assertTrue(back.global.screenFovDeg > 68f)
        dragDist(back, 3.1f, 3f)
        assertEquals(70f, back.global.screenFovDeg, 0.05f)

        // In the same session, after the resize: the distance row keeps the new width, and the
        // size row steps from the new size
        dragDist(c, 3f, 6f, 3f)
        assertEquals(70f, c.global.screenFovDeg, 0.05f)
        dragDist(c, 3f, 3.1f)
        assertEquals(want, c.global.screenFovDeg, 0.05f)
        dragDist(c, 3.1f, 3f)
        assertEquals(70f, c.global.screenFovDeg, 0.05f)
        c.stepRow(0, 1)
        assertTrue(c.global.screenFovDeg > 70f)
        assertEquals(ScreenReadout.flatWidthMeters(c.global.screenFovDeg, 3f), c.screenNominalWidthM, 1e-3f)
    }

    @Test
    fun aSaveReadOffAnOffsetHeadKeepsTheWidth() {
        val w0 = ScreenReadout.flatWidthMeters(50f, 3f)
        val p05 = ScreenReadout.flatWidthMeters(110f, 0.5f)
        val fov05 = ScreenReadout.fovDegFromFlatWidth(p05, 0.505f) // 109.5 deg
        val p14 = ScreenReadout.flatWidthMeters(12f, 14f)
        val fov14 = ScreenReadout.fovDegFromFlatWidth(p14, 13.4f) // 12.5 deg
        for ((fov, dist) in listOf(fov05 to 0.505f, fov14 to 13.4f)) {
            // A recentre's save in place, from the stick: the numbers off the head, W the screen's
            val m = PaletteInputMailbox()
            val d = PaletteDrainedInput()
            m.offerSavedScreenDims(fov, dist, w0)
            assertTrue(m.drainOnWorker(d))
            val c = PaletteController()
            c.selectTab(XrShared.PALETTE_TAB_SCREEN)
            applyDrainedPaletteInput(c, d)
            assertEquals(w0, c.screenNominalWidthM, 1e-4f)
            dragDist(c, dist, 3f)
            assertEquals(50f, c.global.screenFovDeg, 1e-2f)

            // Saved so, and read back at the next playback: the same
            val store = MapPrefsStore()
            PaletteStore.saveGlobal(store, GlobalPaletteSettings(screenFovDeg = fov, screenDistM = dist,
                screenNominalWidthM = w0))
            val back = PaletteController(initialGlobal = PaletteStore.readGlobal(store))
            back.selectTab(XrShared.PALETTE_TAB_SCREEN)
            assertEquals(w0, back.screenNominalWidthM, 2e-3f)
            back.resetRow(1)
            assertEquals(50f, back.global.screenFovDeg, 0.05f)
        }
    }

    @Test
    fun mailboxHandsOverOneSavesSizeDistanceAndWidthTogether() {
        val m = PaletteInputMailbox()
        val d = PaletteDrainedInput()
        m.offerSavedScreenDims(12f, 40f, 2.7978f)
        m.offerSavedScreenDims(62f, 7.5f, 9.0378f)
        assertTrue(m.drainOnWorker(d))
        assertTrue(d.screenDimsSaved)
        assertEquals(62f, d.savedFovDeg, 1e-3f)
        assertEquals(7.5f, d.savedDistM, 1e-3f)
        assertEquals(9.0378f, d.savedNominalWidthM, 1e-4f)
        // None with it: none comes out
        m.offerSavedScreenDims(110f, 0.5f)
        assertTrue(m.drainOnWorker(d))
        assertEquals(110f, d.savedFovDeg, 1e-3f)
        assertEquals(0.5f, d.savedDistM, 1e-3f)
        assertEquals(0f, d.savedNominalWidthM, 0f)
        // The largest width there is, and the far end
        m.offerSavedScreenDims(110f, 40f, ScreenReadout.NOMINAL_MAX_W)
        assertTrue(m.drainOnWorker(d))
        assertEquals(40f, d.savedDistM, 1e-3f)
        assertEquals(ScreenReadout.NOMINAL_MAX_W, d.savedNominalWidthM, 1e-4f)
        // Drained: nothing left
        assertFalse(m.drainOnWorker(d) && d.screenDimsSaved)
    }

}
