package com.limelight.local.stream

import com.limelight.binding.video.DepthPresets
import com.limelight.binding.video.EnvironmentIds
import com.limelight.binding.video.XrShared
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.headset.HeadsetProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class StreamSettingsMapperTest {

    /**
     * Core invariant (review #2): every displayed value produced by StreamSettingsMapper.read
     * must exactly match the effective value read by PreferenceConfiguration.readPreferences.
     */
    private fun assertExactParityWithPreferenceConfiguration(store: MapPrefsStore, headset: HeadsetProfile) {
        val snap = StreamSettingsMapper.read(store, headset)
        val cfg = PreferenceConfiguration.readPreferences(store, headset)

        assertEquals("width mismatch", cfg.width, snap.actualWidth)
        assertEquals("height mismatch", cfg.height, snap.actualHeight)
        snap.resolution?.let {
            assertEquals(cfg.width, it.width)
            assertEquals(cfg.height, it.height)
            assertNull(snap.customResolutionLabel)
        } ?: assertEquals("${cfg.width}×${cfg.height}", snap.customResolutionLabel)

        assertEquals("fps mismatch", cfg.fps, snap.actualFps)
        snap.fps?.let {
            assertEquals(cfg.fps, it.fps)
            assertNull(snap.customFpsLabel)
        } ?: assertEquals("${cfg.fps} fps", snap.customFpsLabel)

        assertEquals("bitrate kbps mismatch", cfg.bitrate, snap.actualBitrateKbps)
        assertEquals("bitrate Mbps mismatch", (cfg.bitrate / 1000f).roundToInt().coerceAtLeast(1), snap.bitrateMbps)

        assertEquals("codec mismatch", cfg.videoFormat, snap.actualCodec)
        snap.codec?.let {
            assertEquals(cfg.videoFormat, it.formatOption)
            assertNull(snap.customCodecLabel)
        }

        assertEquals(
            if (cfg.absoluteMouseMode) MouseMode.ABSOLUTE else MouseMode.RELATIVE,
            snap.mouseMode,
        )
        assertEquals(cfg.multiController, snap.multiController)
        assertEquals(cfg.flipFaceButtons, snap.flipFaceButtons)
        assertEquals(GamepadToggleShortcut.fromXrCode(cfg.vrGamepadToggle), snap.gamepadShortcut)

        assertEquals(cfg.vrDepthRate, snap.actualDepthRate)
        assertEquals(cfg.vrDepthBackend, snap.depthBackend.prefValue)
        assertEquals(cfg.vrDepthAligned, snap.depthAligned)
        assertEquals(cfg.vrDepthRate >= XrShared.DEPTH_RATE_DEFAULT, snap.depthQuality == DepthQualityMode.QUALITY)
        assertEquals(cfg.vrDepthMode == XrShared.DEPTH_MODE_OFF, snap.depthStrength == DepthStrength.OFF)
        assertEquals(cfg.vrSharpening != 0, snap.sharpening)
        assertEquals(cfg.vrSupersampling != 0, snap.supersampling)

        assertEquals(cfg.vrScreenSize, snap.actualScreenSizeDm)
        assertEquals(cfg.vrDistance, snap.actualScreenDistanceDm)
        assertEquals(cfg.vrCurvature, snap.actualCurvature)
        assertEquals(cfg.vrCurvature > 0, snap.curvedScreen)
        assertEquals(cfg.vrScreenFaceViewer, snap.screenFaceViewer)

        val expectedEnvId = EnvironmentIds.listValue(store).toIntOrNull() ?: PreferenceConfiguration.VR_ENV_VOID
        assertEquals(VrEnvironmentPreset.fromEnvId(expectedEnvId), snap.environment)

        assertEquals(cfg.vrAmbilight, snap.ambilight)
        assertEquals(cfg.vrDoffGrace, snap.doffGrace)
        assertEquals(cfg.vrHandTracking, snap.handTracking)
        assertEquals(cfg.vrShowRay, snap.showRay)
        assertEquals(cfg.vrControllerHands, snap.controllerLook == ControllerLook.HAND)
        assertEquals(cfg.vrPointerSleep, snap.pointerSleep)
        assertEquals(cfg.vrHeadAim, snap.headAim)
        assertEquals(cfg.vrClickSound, snap.clickSound)
        assertEquals(cfg.fileLogLevel, snap.fileLog.prefValue)

        // 3D lag warning must match the REAL effective width/height/fps
        assertEquals(
            cfg.width >= 3840 || cfg.height >= 2160 || cfg.fps >= 90,
            snap.warn3dLag,
        )
    }

    @Test
    fun s1_freshStoreDefaultsSeparatelyCoverNonGen1AndGen1WithoutTautology() {
        // Non-Gen1 (e.g. Quest 3 / PICO 4 Ultra): literal expected defaults are 2560x1440 @ 90 fps
        val nonGen1Store = MapPrefsStore()
        assertEquals("2560x1440", HeadsetProfile.STANDARD.defaultResolution)
        assertEquals("90", HeadsetProfile.STANDARD.defaultFps)
        val nonGen1Cfg = PreferenceConfiguration.readPreferences(nonGen1Store, HeadsetProfile.STANDARD)
        val nonGen1Ui = StreamSettingsMapper.read(nonGen1Store, HeadsetProfile.STANDARD)

        assertEquals(2560, nonGen1Cfg.width)
        assertEquals(1440, nonGen1Cfg.height)
        assertEquals(90, nonGen1Cfg.fps)
        assertEquals(PreferenceConfiguration.getDefaultBitrate("2560x1440", "90"), nonGen1Cfg.bitrate)
        assertEquals(StreamResolution.R1440P, nonGen1Ui.resolution)
        assertEquals(StreamFps.FPS_90, nonGen1Ui.fps)
        assertEquals(90, nonGen1Ui.actualFps)
        assertEquals(nonGen1Cfg.bitrate, nonGen1Ui.actualBitrateKbps)
        assertTrue("Non-Gen1 90 fps default should trigger 3D lag warning", nonGen1Ui.warn3dLag)
        assertEquals(BitratePreset.AUTO, nonGen1Ui.bitratePreset)
        assertEquals(StreamCodec.AUTO, nonGen1Ui.codec)
        assertEquals(MouseMode.RELATIVE, nonGen1Ui.mouseMode)
        assertTrue(nonGen1Ui.multiController)
        assertFalse(nonGen1Ui.flipFaceButtons)
        assertEquals(GamepadToggleShortcut.MENU_GRIP, nonGen1Ui.gamepadShortcut)
        assertEquals(DepthStrength.STANDARD, nonGen1Ui.depthStrength)
        assertEquals(DepthQualityMode.QUALITY, nonGen1Ui.depthQuality)
        assertEquals(DepthBackendMode.AUTO, nonGen1Ui.depthBackend)
        assertTrue(nonGen1Ui.depthAligned)
        assertTrue(nonGen1Ui.sharpening)
        assertFalse(nonGen1Ui.supersampling)
        assertEquals(ScreenSizePreset.MEDIUM, nonGen1Ui.screenSize)
        assertEquals(ScreenDistancePreset.MEDIUM, nonGen1Ui.screenDistance)
        assertFalse(nonGen1Ui.curvedScreen)
        assertTrue(nonGen1Ui.screenFaceViewer)
        assertEquals(VrEnvironmentPreset.VOID, nonGen1Ui.environment)
        assertTrue(nonGen1Ui.doffGrace)
        assertTrue(nonGen1Ui.handTracking)
        assertTrue(nonGen1Ui.showRay)
        assertTrue(nonGen1Ui.pointerSleep)
        assertFalse(nonGen1Ui.headAim)
        assertTrue(nonGen1Ui.clickSound)
        assertEquals(FileLogMode.BASIC, nonGen1Ui.fileLog)

        // Gen1 (e.g. PICO 4 / Quest 2): literal expected defaults are 2560x1440 @ 72 fps even with empty prefs!
        val gen1Store = MapPrefsStore()
        assertEquals("2560x1440", HeadsetProfile.XR2_GEN1.defaultResolution)
        assertEquals("72", HeadsetProfile.XR2_GEN1.defaultFps)
        val gen1Cfg = PreferenceConfiguration.readPreferences(gen1Store, HeadsetProfile.XR2_GEN1)
        val gen1Ui = StreamSettingsMapper.read(gen1Store, HeadsetProfile.XR2_GEN1)

        assertEquals(2560, gen1Cfg.width)
        assertEquals(1440, gen1Cfg.height)
        assertEquals(72, gen1Cfg.fps)
        assertEquals(PreferenceConfiguration.getDefaultBitrate("2560x1440", "72"), gen1Cfg.bitrate)
        assertEquals(StreamResolution.R1440P, gen1Ui.resolution)
        assertEquals(StreamFps.FPS_72, gen1Ui.fps)
        assertEquals(72, gen1Ui.actualFps)
        assertEquals(gen1Cfg.bitrate, gen1Ui.actualBitrateKbps)
        assertFalse("Gen1 72 fps default must NOT trigger 3D lag warning", gen1Ui.warn3dLag)
        assertEquals(DepthQualityMode.SMOOTH, gen1Ui.depthQuality)
        assertEquals(DepthBackendMode.AUTO, gen1Ui.depthBackend)
        assertTrue(gen1Ui.depthAligned)
    }

    @Test
    fun s1_resetStreamingSettingsPreservesGen172FpsAndNonGen190Fps() {
        // PICO 4 (Gen1): user changed to 4K 90fps; reset MUST return to 72 fps (NOT 90 fps!)
        val gen1 = MapPrefsStore()
        StreamSettingsMapper.setResolution(gen1, StreamResolution.R4K, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setFps(gen1, StreamFps.FPS_90, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setCodec(gen1, StreamCodec.HEVC)
        StreamSettingsMapper.setBitratePreset(gen1, BitratePreset.SHARP, HeadsetProfile.XR2_GEN1)

        PreferenceConfiguration.resetStreamingSettings(gen1, HeadsetProfile.XR2_GEN1)
        assertEquals("72", gen1.getString(StreamSettingsMapper.KEY_FPS, null))
        assertEquals("2560x1440", gen1.getString(StreamSettingsMapper.KEY_RESOLUTION, null))
        assertEquals(72, PreferenceConfiguration.readPreferences(gen1, HeadsetProfile.XR2_GEN1).fps)
        assertEquals(2560, PreferenceConfiguration.readPreferences(gen1, HeadsetProfile.XR2_GEN1).width)
        val gen1Snap = StreamSettingsMapper.read(gen1, HeadsetProfile.XR2_GEN1)
        assertEquals(StreamFps.FPS_72, gen1Snap.fps)
        assertEquals(72, gen1Snap.actualFps)
        assertFalse(gen1Snap.warn3dLag)
        assertEquals(PreferenceConfiguration.getDefaultBitrate("2560x1440", "72"), gen1Snap.actualBitrateKbps)

        // Non-Gen1: user changed to 720p 60fps; reset MUST return to 90 fps
        val nonGen1 = MapPrefsStore()
        StreamSettingsMapper.setResolution(nonGen1, StreamResolution.R720P, HeadsetProfile.STANDARD)
        StreamSettingsMapper.setFps(nonGen1, StreamFps.FPS_60, HeadsetProfile.STANDARD)

        PreferenceConfiguration.resetStreamingSettings(nonGen1, HeadsetProfile.STANDARD)
        assertEquals("90", nonGen1.getString(StreamSettingsMapper.KEY_FPS, null))
        assertEquals("2560x1440", nonGen1.getString(StreamSettingsMapper.KEY_RESOLUTION, null))
        assertEquals(90, PreferenceConfiguration.readPreferences(nonGen1, HeadsetProfile.STANDARD).fps)
        val nonGen1Snap = StreamSettingsMapper.read(nonGen1, HeadsetProfile.STANDARD)
        assertEquals(StreamFps.FPS_90, nonGen1Snap.fps)
        assertEquals(90, nonGen1Snap.actualFps)
        assertTrue(nonGen1Snap.warn3dLag)
        assertEquals(PreferenceConfiguration.getDefaultBitrate("2560x1440", "90"), nonGen1Snap.actualBitrateKbps)
    }

    @Test
    fun unknownStoredValuesAreDisplayedTruthfullyWithoutCoercion() {
        val store = MapPrefsStore()
        // Unknown resolution 854x480, unknown FPS 120, AV1 codec, custom bitrate 42 Mbps
        store.putString(StreamSettingsMapper.KEY_RESOLUTION, "854x480")
        store.putString(StreamSettingsMapper.KEY_FPS, "120")
        store.putString(StreamSettingsMapper.KEY_VIDEO_FORMAT, "forceav1")
        store.putInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 42_000)

        val snap = StreamSettingsMapper.read(store, HeadsetProfile.STANDARD)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        assertNull("Unknown resolution must not be coerced to 1440p", snap.resolution)
        assertEquals(854, snap.actualWidth)
        assertEquals(480, snap.actualHeight)
        assertEquals("854×480", snap.customResolutionLabel)

        assertNull("Unknown 120 fps must not be coerced to 72 fps", snap.fps)
        assertEquals(120, snap.actualFps)
        assertEquals("120 fps", snap.customFpsLabel)
        assertTrue("120 fps must trigger 3D lag warning", snap.warn3dLag)

        assertNull("AV1 must not be coerced to Auto", snap.codec)
        assertEquals("AV1", snap.customCodecLabel)
        assertEquals(BitratePreset.CUSTOM, snap.bitratePreset)
        assertEquals(42, snap.bitrateMbps)

        // Low custom FPS (30) should NOT trigger 3D lag warning
        store.putString(StreamSettingsMapper.KEY_FPS, "30")
        val snap30 = StreamSettingsMapper.read(store, HeadsetProfile.STANDARD)
        assertNull(snap30.fps)
        assertEquals(30, snap30.actualFps)
        assertEquals("30 fps", snap30.customFpsLabel)
        assertFalse(snap30.warn3dLag)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
    }

    @Test
    fun warn3dLagTriggersOnlyOn4kOr90Fps() {
        assertFalse(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R720P, StreamFps.FPS_60))
        assertFalse(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R1080P, StreamFps.FPS_72))
        assertFalse(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R1440P, StreamFps.FPS_72))

        assertTrue(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R4K, StreamFps.FPS_60))
        assertTrue(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R4K, StreamFps.FPS_72))
        assertTrue(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R1080P, StreamFps.FPS_90))
        assertTrue(StreamSettingsMapper.shouldWarn3dLag(StreamResolution.R1440P, StreamFps.FPS_90))
        assertTrue(StreamSettingsMapper.shouldWarn3dLag(1920, 1080, 120))
    }

    @Test
    fun fpsAndResolutionSyncUnlockFpsAndAutoBitrate() {
        val store = MapPrefsStore()

        StreamSettingsMapper.setFps(store, StreamFps.FPS_90, HeadsetProfile.STANDARD)
        assertEquals("90", store.getString(StreamSettingsMapper.KEY_FPS, null))
        assertTrue(store.getBoolean(StreamSettingsMapper.KEY_UNLOCK_FPS, false))
        assertTrue(StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).warn3dLag)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        StreamSettingsMapper.setFps(store, StreamFps.FPS_60, HeadsetProfile.STANDARD)
        assertFalse(store.getBoolean(StreamSettingsMapper.KEY_UNLOCK_FPS, true))
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        // Custom bitrate is preserved when changing resolution
        StreamSettingsMapper.setCustomBitrateMbps(store, 85)
        assertEquals(85_000, store.getInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 0))
        StreamSettingsMapper.setResolution(store, StreamResolution.R4K, HeadsetProfile.STANDARD)
        assertEquals(85_000, store.getInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 0))
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        // Out-of-bounds custom bitrate clamps cleanly to [5, 150] Mbps
        StreamSettingsMapper.setCustomBitrateMbps(store, 1)
        assertEquals(5_000, store.getInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 0))
        StreamSettingsMapper.setCustomBitrateMbps(store, 999)
        assertEquals(150_000, store.getInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 0))

        // Switching back to SHARP recalculates from resolution + fps
        StreamSettingsMapper.setBitratePreset(store, BitratePreset.SHARP, HeadsetProfile.STANDARD)
        val expectedSharp = StreamSettingsMapper.bitrateKbpsForPreset(
            BitratePreset.SHARP, StreamResolution.R4K, StreamFps.FPS_60, 150,
        )
        assertEquals(expectedSharp, store.getInt(StreamSettingsMapper.KEY_BITRATE_KBPS, 0))
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
    }

    @Test
    fun depthStrengthAndEnvironmentAndPoseWriteExpectedKeys() {
        val store = MapPrefsStore()
        val defaultSep = PreferenceConfiguration.defaultSeparation(PreferenceConfiguration.VR_DEPTH_SOURCE_ZIPDEPTH)

        StreamSettingsMapper.setDepthStrength(store, DepthStrength.OFF)
        assertEquals("off", store.getString(StreamSettingsMapper.KEY_DEPTH_SOURCE, null))
        assertEquals(DepthStrength.OFF, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).depthStrength)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        StreamSettingsMapper.setDepthStrength(store, DepthStrength.SOFT)
        assertEquals(PreferenceConfiguration.VR_DEPTH_SOURCE_ZIPDEPTH, store.getString(StreamSettingsMapper.KEY_DEPTH_SOURCE, null))
        assertEquals(DepthPresets.value(DepthPresets.COMFORT, defaultSep), store.getInt(StreamSettingsMapper.KEY_SEPARATION, -1))
        assertEquals(DepthStrength.SOFT, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).depthStrength)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        StreamSettingsMapper.setDepthStrength(store, DepthStrength.STRONG)
        assertEquals(DepthPresets.value(DepthPresets.STRONG, defaultSep), store.getInt(StreamSettingsMapper.KEY_SEPARATION, -1))
        assertEquals(DepthStrength.STRONG, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).depthStrength)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        // Environment syncs passthrough flag both ways
        StreamSettingsMapper.setEnvironment(store, VrEnvironmentPreset.PASSTHROUGH)
        assertEquals(PreferenceConfiguration.VR_ENV_PASSTHROUGH, store.getInt(StreamSettingsMapper.KEY_ENV_ID, -1))
        assertTrue(store.getBoolean(StreamSettingsMapper.KEY_PASSTHROUGH, false))
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        StreamSettingsMapper.setEnvironment(store, VrEnvironmentPreset.GRAND_CINEMA)
        assertEquals(PreferenceConfiguration.VR_ENV_GRAND_CINEMA, store.getInt(StreamSettingsMapper.KEY_ENV_ID, -1))
        assertFalse(store.getBoolean(StreamSettingsMapper.KEY_PASSTHROUGH, true))
        assertEquals(VrEnvironmentPreset.GRAND_CINEMA, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).environment)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        // Screen pose reset removes the stored pose key
        store.putString(StreamSettingsMapper.KEY_SCREEN_POSE, "1,2,3")
        assertTrue(store.contains(StreamSettingsMapper.KEY_SCREEN_POSE))
        StreamSettingsMapper.resetScreenPose(store)
        assertFalse(store.contains(StreamSettingsMapper.KEY_SCREEN_POSE))
    }

    @Test
    fun allRemainingSettingsRoundTripWithExactPreferenceConfigurationParity() {
        val store = MapPrefsStore()
        StreamSettingsMapper.setCodec(store, StreamCodec.HEVC)
        StreamSettingsMapper.setMouseMode(store, MouseMode.ABSOLUTE)
        StreamSettingsMapper.setMultiController(store, false)
        StreamSettingsMapper.setFlipFaceButtons(store, true)
        StreamSettingsMapper.setGamepadShortcut(store, GamepadToggleShortcut.STICKS)
        StreamSettingsMapper.setDepthQuality(store, DepthQualityMode.SMOOTH)
        StreamSettingsMapper.setDepthBackend(store, DepthBackendMode.CPU)
        StreamSettingsMapper.setDepthAligned(store, false)
        StreamSettingsMapper.setSharpening(store, false)
        StreamSettingsMapper.setSupersampling(store, true)
        StreamSettingsMapper.setScreenSize(store, ScreenSizePreset.GIANT)
        StreamSettingsMapper.setScreenDistance(store, ScreenDistancePreset.FAR)
        StreamSettingsMapper.setCurvedScreen(store, true)
        StreamSettingsMapper.setScreenFaceViewer(store, false)
        StreamSettingsMapper.setAmbilight(store, false)
        StreamSettingsMapper.setDoffGrace(store, false)
        StreamSettingsMapper.setHandTracking(store, false)
        StreamSettingsMapper.setShowRay(store, false)
        StreamSettingsMapper.setPointerSleep(store, false)
        StreamSettingsMapper.setHeadAim(store, true)
        StreamSettingsMapper.setClickSound(store, false)
        StreamSettingsMapper.setFileLog(store, FileLogMode.VERBOSE)

        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.XR2_GEN1)

        val snap = StreamSettingsMapper.read(store, HeadsetProfile.STANDARD)
        assertEquals(StreamCodec.HEVC, snap.codec)
        assertEquals(MouseMode.ABSOLUTE, snap.mouseMode)
        assertFalse(snap.multiController)
        assertTrue(snap.flipFaceButtons)
        assertEquals(GamepadToggleShortcut.STICKS, snap.gamepadShortcut)
        assertEquals(DepthQualityMode.SMOOTH, snap.depthQuality)
        assertEquals(DepthBackendMode.CPU, snap.depthBackend)
        assertFalse(snap.depthAligned)
        assertEquals(XrShared.DEPTH_RATE_GEN1, store.getInt(StreamSettingsMapper.KEY_DEPTH_RATE, -1))

        StreamSettingsMapper.setDepthBackend(store, DepthBackendMode.GPU)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
        assertEquals(DepthBackendMode.GPU, StreamSettingsMapper.read(store, HeadsetProfile.XR2_GEN1).depthBackend)

        store.putString(StreamSettingsMapper.KEY_DEPTH_BACKEND, "bogus")
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.XR2_GEN1)
        assertEquals(DepthBackendMode.AUTO, StreamSettingsMapper.read(store, HeadsetProfile.XR2_GEN1).depthBackend)
        assertFalse(snap.sharpening)
        assertTrue(snap.supersampling)
        assertEquals(ScreenSizePreset.GIANT, snap.screenSize)
        assertEquals(ScreenDistancePreset.FAR, snap.screenDistance)
        assertTrue(snap.curvedScreen)
        assertFalse(snap.screenFaceViewer)
        assertFalse(snap.ambilight)
        assertFalse(snap.doffGrace)
        assertFalse(snap.handTracking)
        assertFalse(snap.showRay)
        assertFalse(snap.pointerSleep)
        assertTrue(snap.headAim)
        assertFalse(snap.clickSound)
        assertEquals(FileLogMode.VERBOSE, snap.fileLog)

        // Review #1: fake crash reporting key must never exist
        assertFalse(store.contains("depth3d_crash_reporting"))
    }

    @Test
    fun s1_m3_decoderCrashRecoveryRespectsGen1DefaultsAndAutoResetsOnlyOncePerCrashCount() {
        val tombstone = MapPrefsStore()
        val streaming = MapPrefsStore()

        // No crashes -> no prompt
        assertNull(DecoderCrashRecovery.checkAndPrepare(tombstone, streaming, HeadsetProfile.XR2_GEN1))

        // Customize streaming settings on Gen1, then simulate 1 decoder crash
        StreamSettingsMapper.setResolution(streaming, StreamResolution.R4K, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setFps(streaming, StreamFps.FPS_90, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setCodec(streaming, StreamCodec.HEVC)
        StreamSettingsMapper.setBitratePreset(streaming, BitratePreset.SHARP, HeadsetProfile.XR2_GEN1)
        tombstone.putInt(DecoderCrashRecovery.KEY_CRASH_COUNT, 1)

        val p1 = DecoderCrashRecovery.checkAndPrepare(tombstone, streaming, HeadsetProfile.XR2_GEN1)
        assertNotNull(p1)
        assertEquals(1, p1!!.crashCount)
        assertFalse(p1.autoResetApplied)
        assertEquals(StreamResolution.R4K, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).resolution)

        // Acknowledging suppresses repeat prompt for the same crash count
        DecoderCrashRecovery.acknowledge(tombstone, 1)
        assertNull(DecoderCrashRecovery.checkAndPrepare(tombstone, streaming, HeadsetProfile.XR2_GEN1))

        // Manual reset on Gen1 restores 72 fps (NOT 90 fps) and clears tombstone counters
        tombstone.putInt(DecoderCrashRecovery.KEY_CRASH_COUNT, 2)
        DecoderCrashRecovery.resetDefaultsAndClear(tombstone, streaming, HeadsetProfile.XR2_GEN1)
        assertEquals(0, tombstone.getInt(DecoderCrashRecovery.KEY_CRASH_COUNT, -1))
        assertEquals(StreamResolution.R1440P, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).resolution)
        assertEquals(72, PreferenceConfiguration.readPreferences(streaming, HeadsetProfile.XR2_GEN1).fps)
        assertEquals(StreamFps.FPS_72, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).fps)
        assertEquals(StreamCodec.AUTO, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).codec)
        assertEquals(BitratePreset.AUTO, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).bitratePreset)

        // 3rd consecutive crash on Gen1 automatically resets streaming settings back to 72 fps
        StreamSettingsMapper.setResolution(streaming, StreamResolution.R4K, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setFps(streaming, StreamFps.FPS_90, HeadsetProfile.XR2_GEN1)
        StreamSettingsMapper.setCodec(streaming, StreamCodec.HEVC)
        tombstone.putInt(DecoderCrashRecovery.KEY_CRASH_COUNT, 3)

        val p3First = DecoderCrashRecovery.checkAndPrepare(tombstone, streaming, HeadsetProfile.XR2_GEN1)
        assertNotNull(p3First)
        assertTrue(p3First!!.autoResetApplied)
        assertEquals(StreamResolution.R1440P, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).resolution)
        assertEquals(72, PreferenceConfiguration.readPreferences(streaming, HeadsetProfile.XR2_GEN1).fps)
        assertEquals(StreamFps.FPS_72, StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).fps)

        // M3: Before dismissing the card, user picks 4K in Settings and returns to Cast (another onStart).
        // Auto-reset MUST NOT run a second time for crashCount=3!
        StreamSettingsMapper.setResolution(streaming, StreamResolution.R4K, HeadsetProfile.XR2_GEN1)
        val p3Repeat = DecoderCrashRecovery.checkAndPrepare(tombstone, streaming, HeadsetProfile.XR2_GEN1)
        assertNotNull("Card should remain visible until user dismisses it", p3Repeat)
        assertTrue(p3Repeat!!.autoResetApplied)
        assertEquals(
            "M3: Repeated onStart must NOT re-reset settings for the same crashCount",
            StreamResolution.R4K,
            StreamSettingsMapper.read(streaming, HeadsetProfile.XR2_GEN1).resolution,
        )
    }

    @Test
    fun vrQuickMenuCellIndicesMapCleanlyToPresets() {
        assertEquals(StreamResolution.R720P, StreamResolution.fromCellIndex(0))
        assertEquals(StreamResolution.R1080P, StreamResolution.fromCellIndex(1))
        assertEquals(StreamResolution.R1440P, StreamResolution.fromCellIndex(2))
        assertEquals(StreamResolution.R4K, StreamResolution.fromCellIndex(3))

        assertEquals(BitratePreset.SMOOTH, BitratePreset.fromVrQuickCell(0))
        assertEquals(BitratePreset.AUTO, BitratePreset.fromVrQuickCell(1))
        assertEquals(BitratePreset.SHARP, BitratePreset.fromVrQuickCell(2))
    }

    @Test
    fun g5bPaletteRaiseToShowAndDebugPokeRoundTripWithPreferenceConfiguration() {
        val store = MapPrefsStore()
        val defSnap = StreamSettingsMapper.read(store, HeadsetProfile.STANDARD)
        val defCfg = PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD)
        assertFalse("Steady front-floating Quick Console defaults wrist raise-to-show OFF", defSnap.paletteRaiseToShow)
        assertFalse(defCfg.vrPaletteRaiseToShow)
        assertFalse("Debug controller poke defaults OFF per §6.3", defSnap.debugPalettePoke)
        assertFalse(defCfg.vrPaletteDebugPoke)
        assertFalse("P1: Debug hand-tracking palm-up raise defaults OFF", defSnap.debugPaletteHandRaise)
        assertFalse(defCfg.vrPaletteDebugHandRaise)
        assertFalse("P2: Debug hand-tracking index poke defaults OFF", defSnap.debugPaletteHandPoke)
        assertFalse(defCfg.vrPaletteDebugHandPoke)

        StreamSettingsMapper.setPaletteRaiseToShow(store, false)
        StreamSettingsMapper.setDebugPalettePoke(store, true)
        StreamSettingsMapper.setDebugPaletteHandRaise(store, true)
        StreamSettingsMapper.setDebugPaletteHandPoke(store, true)
        val updatedSnap = StreamSettingsMapper.read(store, HeadsetProfile.STANDARD)
        val updatedCfg = PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD)
        assertFalse(updatedSnap.paletteRaiseToShow)
        assertFalse(updatedCfg.vrPaletteRaiseToShow)
        assertTrue(store.getBoolean(PreferenceConfiguration.VR_PALETTE_HIDDEN_PREF_STRING, false))
        assertTrue(updatedSnap.debugPalettePoke)
        assertTrue(updatedCfg.vrPaletteDebugPoke)
        assertTrue(updatedSnap.debugPaletteHandRaise)
        assertTrue(updatedCfg.vrPaletteDebugHandRaise)
        assertTrue(updatedSnap.debugPaletteHandPoke)
        assertTrue(updatedCfg.vrPaletteDebugHandPoke)

        // Default steady front-floating Quick Console keeps wrist raise-to-show OFF
        val upgraded = MapPrefsStore()
        upgraded.putBoolean(PreferenceConfiguration.VR_PALETTE_RAISE_TO_SHOW_PREF_STRING, false)
        assertFalse(StreamSettingsMapper.read(upgraded, HeadsetProfile.STANDARD).paletteRaiseToShow)
        assertFalse(PreferenceConfiguration.readPreferences(upgraded, HeadsetProfile.STANDARD).vrPaletteRaiseToShow)
    }

    @Test
    fun controllerLookDefaultsToHandsAndPersists() {
        val store = MapPrefsStore()
        assertEquals(ControllerLook.HAND, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrControllerHands)
        // and drawn from the start: the model's switch starts on
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrControllerModel)

        StreamSettingsMapper.setControllerLook(store, ControllerLook.CONTROLLER)
        assertEquals("controller", store.getString(StreamSettingsMapper.KEY_CONTROLLER_LOOK, null))
        assertEquals(ControllerLook.CONTROLLER, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)
        assertFalse(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrControllerHands)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
        // The ray and the model's own switch are left where they were
        assertTrue(StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).showRay)
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrControllerModel)

        StreamSettingsMapper.setControllerLook(store, ControllerLook.HAND)
        assertEquals("hand", store.getString(StreamSettingsMapper.KEY_CONTROLLER_LOOK, null))
        assertEquals(ControllerLook.HAND, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)

        // A value from another build reads as the default
        store.putString(StreamSettingsMapper.KEY_CONTROLLER_LOOK, "glove")
        assertEquals(ControllerLook.HAND, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)
        assertEquals(ControllerLook.HAND, ControllerLook.fromPref(null))
        assertEquals(ControllerLook.CONTROLLER, ControllerLook.fromPref("controller"))
    }

    @Test
    fun paletteHandModeWritesTheLookAndSwitchesTheModelOnInOneWrite() {
        val store = MapPrefsStore()
        // Hands chosen, the model switched off in VR: nothing drawn
        store.putBoolean(StreamSettingsMapper.KEY_CONTROLLER_MODEL, false)
        assertEquals(PreferenceConfiguration.VR_CONTROLLER_MODEL_PREF_STRING, StreamSettingsMapper.KEY_CONTROLLER_MODEL)

        // 「手模式」 关: the controller, drawn
        store.resetApplyCount()
        StreamSettingsMapper.setControllerHandMode(store, hands = false)
        assertEquals(1, store.applyCount)
        assertEquals("controller", store.getString(StreamSettingsMapper.KEY_CONTROLLER_LOOK, null))
        assertTrue(store.getBoolean(StreamSettingsMapper.KEY_CONTROLLER_MODEL, false))
        // What the settings' 手柄外观 shows when it reads again, and what the next session starts from
        assertEquals(ControllerLook.CONTROLLER, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)
        val cfg = PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD)
        assertTrue(cfg.vrControllerModel)
        assertFalse(cfg.vrControllerHands)
        assertTrue(PreferenceConfiguration.controllerModelOn(store))
        assertFalse(PreferenceConfiguration.controllerHands(store))
        assertExactParityWithPreferenceConfiguration(store, HeadsetProfile.STANDARD)

        // 开: hands, drawn
        store.putBoolean(StreamSettingsMapper.KEY_CONTROLLER_MODEL, false)
        StreamSettingsMapper.setControllerHandMode(store, hands = true)
        assertEquals("hand", store.getString(StreamSettingsMapper.KEY_CONTROLLER_LOOK, null))
        assertTrue(store.getBoolean(StreamSettingsMapper.KEY_CONTROLLER_MODEL, false))
        assertEquals(ControllerLook.HAND, StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).controllerLook)
        assertTrue(PreferenceConfiguration.readPreferences(store, HeadsetProfile.STANDARD).vrControllerHands)
        // The ray is its own switch
        assertTrue(StreamSettingsMapper.read(store, HeadsetProfile.STANDARD).showRay)

        // The settings' 手柄外观 change is what the palette reads when it is next made
        StreamSettingsMapper.setControllerLook(store, ControllerLook.CONTROLLER)
        assertFalse(PreferenceConfiguration.controllerHands(store))
    }
}
