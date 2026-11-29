package com.limelight.local

import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.KeyEvent
import android.widget.TextView
import com.limelight.Game
import com.limelight.GameXR
import com.limelight.R
import com.limelight.binding.input.VrKeyboard
import com.limelight.binding.video.MediaCodecDecoderRenderer
import com.limelight.binding.video.MediaCodecHelper
import com.limelight.binding.video.XrLeakDiagnostics
import com.limelight.binding.video.XrRenderer
import com.limelight.binding.video.XrShared
import com.limelight.binding.video.XrStartFailure
import com.limelight.local.airplay.AirPlayPlayerXR
import com.limelight.local.danmaku.DanmakuPreviewStrings
import com.limelight.local.danmaku.DanmakuSessionManager
import com.limelight.local.stream.StreamControlBar
import com.limelight.local.stream.StreamErrorMapper
import com.limelight.local.stream.StringLookup
import com.limelight.local.subtitle.BitmapCueObject
import com.limelight.local.subtitle.StyledSubtitleLine
import com.limelight.local.subtitle.StyledTextSpan
import com.limelight.local.subtitle.SubtitleRasterizer
import com.limelight.local.subtitle.SubtitleSessionManager
import com.limelight.local.subtitle.SubtitleSettings
import com.limelight.nvstream.jni.MoonBridge
import com.limelight.preferences.PreferenceConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Robolectric teardown-retention tests proving that:
 * - [DanmakuSessionManager] and [SubtitleSessionManager] drop [XrRenderer] on close()
 *   and release their rasterizers' buffers/bitmaps.
 * - [TransportBar], [PaletteRenderer], [StickBadgeRenderer], and [StreamControlBar]
 *   retain zero direct buffers or bitmaps after release().
 * - Destroyed [LocalPlayerXR] and [AirPlayPlayerXR] instances retain nothing large even
 *   when strongly referenced (e.g. if the native OpenXR runtime retains the Activity).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayerTeardownRetentionTest {

    @Test
    fun danmakuSessionManagerCloseDropsRendererAndReleasesRasterizer() {
        val ctx = RuntimeEnvironment.getApplication()
        val xr = XrRenderer()
        val mgr = DanmakuSessionManager(
            context = ctx,
            previewStrings = DanmakuPreviewStrings(),
            sidecarOpener = { _, _, _ -> null },
            onSupportChanged = {},
            onLoadFailedChanged = {},
        )
        try {
            mgr.attachRenderer(xr)
            assertSame(xr, mgr.currentRendererForTest())
        } finally {
            mgr.close()
        }

        // rendererRef is dropped synchronously in close()
        assertNull(mgr.currentRendererForTest())

        // Join worker thread briefly so posted rasterizer.release() completes
        val threadField = DanmakuSessionManager::class.java.getDeclaredField("thread")
        threadField.isAccessible = true
        (threadField.get(mgr) as Thread).join(2000)

        // Auditor checks DanmakuSessionManager and its DanmakuRasterizer
        val mgrAudit = XrLeakDiagnostics.auditRetainedFields(mgr)
        assertFalse(
            "Closed DanmakuSessionManager must not hold XrRenderer: ${mgrAudit.retainedFields}",
            mgrAudit.retainedFields.any { it.contains("XrRenderer") },
        )
        val rastField = DanmakuSessionManager::class.java.getDeclaredField("rasterizer")
        rastField.isAccessible = true
        val rastAudit = XrLeakDiagnostics.auditRetainedFields(rastField.get(mgr))
        assertTrue(
            "Released DanmakuRasterizer must retain zero buffers/bitmaps: ${rastAudit.retainedFields}",
            rastAudit.isClean(),
        )
        xr.cleanup()
    }

    @Test
    fun subtitleSessionManagerCloseDropsRendererAndClearsRasterizer() {
        val xr = XrRenderer()
        val mgr = SubtitleSessionManager(
            sidecarOpener = { _, _, _ -> null },
            onExternalTracksDiscovered = {},
            onExternalLoadFailedChanged = { _, _ -> },
        )
        try {
            mgr.attachRenderer(xr)
            assertSame(xr, mgr.currentRendererForTest())
        } finally {
            mgr.close()
        }

        assertNull(mgr.currentRendererForTest())

        val threadField = SubtitleSessionManager::class.java.getDeclaredField("thread")
        threadField.isAccessible = true
        (threadField.get(mgr) as Thread).join(2000)

        val audit = XrLeakDiagnostics.auditRetainedFields(mgr)
        assertTrue(
            "Closed SubtitleSessionManager must retain no XrRenderer or rasterizer: ${audit.retainedFields}",
            audit.isClean(),
        )
        xr.cleanup()
    }

    @Test
    fun uiRenderersDropDirectBuffersAndBitmapsOnRelease() {
        val bar = TransportBar(1920, 1080)
        assertFalse(XrLeakDiagnostics.auditRetainedFields(bar).isClean())
        bar.release()
        assertTrue(
            "Released TransportBar must be clean",
            XrLeakDiagnostics.auditRetainedFields(bar).isClean(),
        )

        val palette = PaletteRenderer()
        assertFalse(XrLeakDiagnostics.auditRetainedFields(palette).isClean())
        palette.release()
        assertTrue(
            "Released PaletteRenderer must be clean",
            XrLeakDiagnostics.auditRetainedFields(palette).isClean(),
        )

        val badge = StickBadgeRenderer("Far", "Near", "Shrink", "Enlarge")
        assertFalse(XrLeakDiagnostics.auditRetainedFields(badge).isClean())
        badge.release()
        assertTrue(
            "Released StickBadgeRenderer must be clean",
            XrLeakDiagnostics.auditRetainedFields(badge).isClean(),
        )

        val streamBar = StreamControlBar(object : StringLookup {
            override fun get(resId: Int): String = "x"
            override fun get(resId: Int, vararg args: Any): String = "x"
        })
        assertFalse(XrLeakDiagnostics.auditRetainedFields(streamBar).isClean())
        streamBar.release()
        assertTrue(
            "Released StreamControlBar must be clean",
            XrLeakDiagnostics.auditRetainedFields(streamBar).isClean(),
        )
    }

    @Test
    fun destroyedLocalPlayerXrRetainsNothingLargeWhenStronglyHeld() {
        val ctx = RuntimeEnvironment.getApplication()
        // Launch with an empty intent so onCreate finishes quickly without starting ExoPlayer/native XR,
        // then populate the exact heavy fields that leaked in production and run real onDestroy().
        val controller = Robolectric.buildActivity(LocalPlayerXR::class.java, Intent(ctx, LocalPlayerXR::class.java))
        controller.create()
        val activity = controller.get()

        val xr = XrRenderer()
        val dm = DanmakuSessionManager(
            context = ctx,
            previewStrings = DanmakuPreviewStrings(),
            sidecarOpener = { _, _, _ -> null },
            onSupportChanged = {},
            onLoadFailedChanged = {},
        )
        dm.attachRenderer(xr)
        val dmBridge = com.limelight.local.danmaku.LocalDanmakuPlaybackBridge(dm)

        val sm = SubtitleSessionManager(
            sidecarOpener = { _, _, _ -> null },
            onExternalTracksDiscovered = {},
            onExternalLoadFailedChanged = { _, _ -> },
        )
        sm.attachRenderer(xr)
        val smBridge = com.limelight.local.subtitle.LocalSubtitlePlaybackBridge(sm)

        val bar = TransportBar(1920, 1080)
        val paletteRenderer = PaletteRenderer()

        setField(activity, "renderer", xr)
        setField(activity, "danmakuManager", dm)
        setField(activity, "danmakuBridge", dmBridge)
        setField(activity, "subtitleManager", sm)
        setField(activity, "subtitleBridge", smBridge)
        setField(activity, "bar", bar)
        setField(activity, "paletteRenderer", paletteRenderer)

        val before = XrLeakDiagnostics.auditRetainedFields(activity)
        assertFalse("Populated LocalPlayerXR must flag retained renderer/buffers before onDestroy", before.isClean())

        // Run real onDestroy() while keeping a strong reference to `activity` (simulating native global ref)
        controller.destroy()

        val after = XrLeakDiagnostics.auditRetainedFields(activity)
        assertTrue(
            "Destroyed LocalPlayerXR must retain nothing large, found: ${after.retainedFields}",
            after.isClean(),
        )
        assertEquals(0L, after.estimatedBytes)
        // Also confirm the detached renderer and managers dropped their own references
        assertNull(dm.currentRendererForTest())
        assertNull(sm.currentRendererForTest())
        assertTrue(XrLeakDiagnostics.auditRetainedFields(xr).isClean())
    }

    @Test
    fun destroyedAirPlayPlayerXrRetainsNothingLargeWhenStronglyHeld() {
        val ctx = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(AirPlayPlayerXR::class.java, Intent(ctx, AirPlayPlayerXR::class.java))
        controller.create()
        val activity = controller.get()

        val xr = XrRenderer()
        val rendererField = AirPlayPlayerXR::class.java.getDeclaredField("renderer")
        rendererField.isAccessible = true
        rendererField.set(activity, xr)

        assertFalse(XrLeakDiagnostics.auditRetainedFields(activity).isClean())

        controller.destroy()

        val after = XrLeakDiagnostics.auditRetainedFields(activity)
        assertTrue(
            "Destroyed AirPlayPlayerXR must retain nothing large, found: ${after.retainedFields}",
            after.isClean(),
        )
        assertEquals(0L, after.estimatedBytes)
        assertTrue(XrLeakDiagnostics.auditRetainedFields(xr).isClean())
    }

    @Test
    fun destroyedGameXrRetainsNothingLargeWhenStronglyHeld() {
        val ctx = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            com.limelight.GameXR::class.java,
            Intent(ctx, com.limelight.GameXR::class.java),
        )
        val activity = controller.get()
        val xr = XrRenderer()
        val streamBar = StreamControlBar(object : StringLookup {
            override fun get(resId: Int): String = "x"
            override fun get(resId: Int, vararg args: Any): String = "x"
        })

        // Attach window/context via Robolectric and populate Game's heavy fields before onDestroy()
        setFieldInHierarchy(activity, "streamControlBar", streamBar)
        assertFalse(XrLeakDiagnostics.auditRetainedFields(activity).isClean())

        controller.destroy()

        val after = XrLeakDiagnostics.auditRetainedFields(activity)
        assertTrue(
            "Destroyed GameXR must retain nothing large, found: ${after.retainedFields}",
            after.isClean(),
        )
        assertEquals(0L, after.estimatedBytes)
        assertTrue(XrLeakDiagnostics.auditRetainedFields(streamBar).isClean())
        xr.cleanup()
    }

    @Test
    fun gameCallbacksAfterOnDestroyDoNotThrow() {
        val ctx = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            GameXR::class.java,
            Intent(ctx, GameXR::class.java),
        )
        val activity = controller.get()

        // Populate the fields moonlight/decoder/UI callbacks reach across teardown
        MediaCodecHelper.initialize(ctx, "Adreno 650")
        val prefs = PreferenceConfiguration.readPreferences(ctx)
        prefs.enableVrMode = true
        val xr = XrRenderer()
        val decoder = MediaCodecDecoderRenderer(
            activity,
            prefs,
            { _ -> },
            0,
            false,
            false,
            "Adreno",
            activity,
        )
        setFieldInHierarchy(decoder, "xrRenderer", xr)
        setFieldInHierarchy(activity, "prefConfig", prefs)
        setFieldInHierarchy(activity, "decoderRenderer", decoder)
        setFieldInHierarchy(activity, "performanceOverlayView", TextView(ctx))
        setFieldInHierarchy(activity, "notificationOverlayView", TextView(ctx))
        setFieldInHierarchy(
            activity,
            "vrKeyboard",
            VrKeyboard(object : VrKeyboard.Sink {
                override fun key(keyCode: Short, action: Byte, modifiers: Byte) {}
                override fun text(text: String) {}
            }),
        )
        setFieldInHierarchy(activity, "connected", true)
        setFieldInHierarchy(
            activity,
            "streamControlBar",
            StreamControlBar(object : StringLookup {
                override fun get(resId: Int): String = "x"
                override fun get(resId: Int, vararg args: Any): String = "x"
            }),
        )

        // Destroy the Activity while simulating late moonlight, decoder, XR, and UI callbacks
        controller.destroy()

        // 1. NvConnectionListener / JNI bridge callbacks
        activity.stageStarting("video")
        activity.stageComplete("video")
        activity.stageFailed("video", 0, -1)
        activity.connectionStarted()
        activity.connectionTerminated(MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC)
        activity.connectionStatusUpdate(MoonBridge.CONN_STATUS_POOR)
        activity.displayMessage("msg")
        activity.displayTransientMessage("transient")
        activity.rumble(0.toShort(), 0x1234.toShort(), 0x5678.toShort())
        activity.rumbleTriggers(0.toShort(), 0x1111.toShort(), 0x2222.toShort())
        activity.setHdrMode(true, ByteArray(24))
        activity.setMotionEventState(0.toShort(), MoonBridge.LI_MOTION_TYPE_GYRO, 60.toShort())
        activity.setControllerLED(0.toShort(), 10.toByte(), 20.toByte(), 30.toByte())

        // 2. Perf overlay callback (previously NPE'd on performanceOverlayView.setText on main)
        activity.onPerfUpdate("Video: 1920x1080 60 FPS")

        // 3. XrRenderer.InputListener & SessionListener callbacks
        activity.onVrPointerMove(0.5f, 0.5f)
        activity.onVrMouseMove(4, -3)
        activity.onVrButton(0, true)
        activity.onVrButton(0, false)
        activity.onVrScroll(1)
        activity.onVrGamepadPlugged(true)
        activity.onVrGamepadState(1, 0, 0, 0, 0, 0, 0)
        activity.onVrKey('a'.code, 0)
        activity.onVrModifiers(0)
        activity.onVrExit()
        activity.onVrUnavailable(XrStartFailure.sessionBusy(5000L, "previous session busy"))
        activity.onVrSessionEnded("runtime_exit")
        activity.onVrSessionAway()
        activity.onVrSessionBack()

        // 4. EvdevListener / input / USB / system UI callbacks
        activity.mouseMove(5, 5)
        activity.mouseButtonEvent(com.limelight.binding.input.evdev.EvdevListener.BUTTON_LEFT, true)
        activity.mouseVScroll(1.toByte())
        activity.mouseHScroll(1.toByte())
        activity.keyboardEvent(true, KeyEvent.KEYCODE_A.toShort())
        activity.onSystemUiVisibilityChange(0)
        activity.toggleKeyboard()
        activity.onUsbPermissionPromptStarting()
        activity.onUsbPermissionPromptCompleted()
        activity.handleKeyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))
        activity.handleKeyUp(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A))
        activity.onKey(TextView(ctx), KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A))

        // Drain every posted main-thread runnable (including delayed grab/notice tasks)
        Shadows.shadowOf(Looper.getMainLooper()).runToEndOfTasks()

        // Retained-field audit stays clean: decoderRenderer's xrRenderer was stopped & cleared
        val audit = XrLeakDiagnostics.auditRetainedFields(activity)
        assertTrue(
            "Destroyed GameXR with torn-down decoderRenderer must audit clean: ${audit.retainedFields}",
            audit.isClean(),
        )

        // Session-busy StreamErrorMapper copy check
        val busyErr = StreamErrorMapper.forVrUnavailable(
            ctx,
            XrStartFailure.sessionBusy(5000L, "still closing"),
        )
        assertEquals(ctx.getString(R.string.err_vr_session_busy_title), busyErr.title)
        assertEquals(ctx.getString(R.string.err_vr_session_busy_detail), busyErr.detail)
        // The title says what happened and the detail what to do, so they never read the same
        assertNotEquals(busyErr.title, busyErr.detail)
        assertTrue(busyErr.retryable)
    }

    @Test
    fun mediaCodecDecoderRendererSetupAfterStopXrRendererReturnsErrorCleanly() {
        val ctx = RuntimeEnvironment.getApplication()
        MediaCodecHelper.initialize(ctx, "Adreno 650")
        val controller = Robolectric.buildActivity(GameXR::class.java, Intent(ctx, GameXR::class.java))
        val activity = controller.get()
        val prefs = PreferenceConfiguration.readPreferences(ctx)
        prefs.enableVrMode = true

        val decoder = MediaCodecDecoderRenderer(
            activity,
            prefs,
            { _ -> },
            0,
            false,
            false,
            "Adreno",
            activity,
        )
        val xr = XrRenderer()
        setFieldInHierarchy(decoder, "xrRenderer", xr)

        // Activity destroyed while connection is still starting -> stopXrRenderer() runs first
        decoder.stopXrRenderer()

        // Concurrent moonlight start thread now reaches setup(): must fail cleanly without NPE
        val err = decoder.setup(MoonBridge.VIDEO_FORMAT_H264, 1920, 1080, 60)
        assertTrue("Expected non-zero error code when setup races after stopXrRenderer, got $err", err != 0)
        assertTrue(XrLeakDiagnostics.auditRetainedFields(xr).isClean())
        decoder.cleanup()
    }

    @Test
    fun subtitleRasterizerAfterReleaseReturnsEmptyWithoutThrowing() {
        val rast = SubtitleRasterizer()
        val settings = SubtitleSettings()
        val line = StyledSubtitleLine(listOf(StyledTextSpan("Hello VR")))
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            assertTrue(rast.rasterizeText(listOf(line), settings, 50f).remaining() > 0)
            rast.release()

            // Post-release calls must never throw NPE via canvasRef!!
            assertEquals(0, rast.rasterizeText(listOf(line), settings, 50f).remaining())
            assertEquals(
                0,
                rast.rasterizeBitmaps(listOf(BitmapCueObject(bitmap = bmp)), settings).remaining(),
            )
        } finally {
            bmp.recycle()
        }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        f.set(target, value)
    }

    private fun setFieldInHierarchy(target: Any, name: String, value: Any?) {
        var c: Class<*>? = target.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        throw NoSuchFieldException(name)
    }
}
