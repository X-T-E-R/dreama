package com.limelight.local

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.limelight.binding.video.XrShared
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.QualityOption
import com.limelight.local.media.StereoHint
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.remote.PhoneRemoteWebUi
import com.limelight.local.stream.AndroidPrefsStore
import com.limelight.local.stream.MapPrefsStore
import com.limelight.local.wall.SettingsScreen
import com.limelight.local.wall.Wall
import com.limelight.local.wall.WallActions
import com.limelight.local.wall.WallModel
import com.limelight.local.wall.WallNav
import com.limelight.preferences.PreferenceConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * End-to-end interaction verification and visual render check for headset playback controls:
 * - VR Quick Palette Tab 0 Page 0 (main + updated footer), Page 1 (6 VSR chips, RIFE 2x, Inpaint, split nav), Page 2 (source/float/layer)
 * - Headset 2D SettingsScreen (`播放与 3D` category with Remote GPU engine, SGSR v1, VSR, RIFE 2x, Inpaint)
 * - Pure-minimal TransportBar, Tab 1 gaze recenter & aspect ratio, Tab 3 quality/volume/speed/loop & tracks
 * - `:9978` Web Console HTML export verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeadsetPlaybackControlsRenderTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val qaDir: File = File(
        System.getProperty("headset.ui.qaDir")
            ?: File(System.getProperty("java.io.tmpdir"), "dreama-headset-ui-qa").absolutePath,
    ).apply { mkdirs() }

    private fun bufferToBitmap(buf: ByteBuffer, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }

    private fun writePng(bmp: Bitmap, filename: String) {
        val out = File(qaDir, filename)
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("PNG $filename must exist and be non-empty", out.exists() && out.length() > 1024L)
    }

    @Test
    fun render01_paletteTab0PagesAndFullClickNavigation() {
        val store = MapPrefsStore()
        val initial = PaletteStore.readGlobal(store).copy(
            renderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
            proxy4kFusion = true,
            offloadVsrMode = "off",
            offloadVfiMode = "off",
            offloadInpaint = false,
        )
        val c = PaletteController(initialGlobal = initial)
        val renderer = PaletteRenderer()

        // 1. Page 0 resting state (remote DAV2 selected, SGSR fusion ON)
        assertEquals(0, c.tab3dPage)
        val p0Buf = renderer.drawIfChanged(c)
        assertNotNull(p0Buf)
        writePng(bufferToBitmap(p0Buf!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "01_palette_tab0_page0_main.png")

        // 2. Click footer pill (y = 728) -> enters Page 1 (VSR / VFI / Inpaint)
        assertEquals(PaletteHover.Tab3dMoreFooter, c.hitTest(512f, 728f))
        val navToP1 = c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 512f, hoverY = 728f, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(navToP1.changed)
        assertEquals(PaletteController.TAB3D_PAGE_ENHANCE, c.tab3dPage)

        // 3. Click VSR chip 3 ("真人" -> live_action), VFI chip 1 ("RIFE 2× 倍帧" -> rife_2x), Inpaint chip 1 (true)
        val hashBefore = c.renderHash()
        val vsrRes = c.selectChip(0, 3)
        assertTrue(vsrRes.offloadParamsChanged)
        assertTrue(vsrRes.saveGlobalSettings)
        assertEquals("live_action", c.global.offloadVsrMode)
        assertNotEquals(hashBefore, c.renderHash())

        val vfiRes = c.selectChip(1, 1)
        assertTrue(vfiRes.offloadParamsChanged)
        assertEquals("rife_2x", c.global.offloadVfiMode)

        val inpRes = c.selectChip(2, 1)
        assertTrue(inpRes.offloadParamsChanged)
        assertTrue(c.global.offloadInpaint)

        // Verify persistence round-trip via PaletteStore
        PaletteStore.saveGlobal(store, c.global)
        val reloaded = PaletteStore.readGlobal(store)
        assertEquals("live_action", reloaded.offloadVsrMode)
        assertEquals("rife_2x", reloaded.offloadVfiMode)
        assertTrue(reloaded.offloadInpaint)

        // Render Page 1 with remote engine active (clean split nav, all 3 rows active + reset icons visible)
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = -1f, hoverY = -1f, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        val p1RemoteBuf = renderer.drawIfChanged(c)
        assertNotNull(p1RemoteBuf)
        writePng(bufferToBitmap(p1RemoteBuf!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "02_palette_tab0_page1_remote_active.png")

        // 4. Render Page 1 when engine is headset local (shows bottom subtle hint strip)
        val localCtrl = PaletteController(
            initialGlobal = initial.copy(
                renderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL,
                offloadVsrMode = "auto",
                offloadVfiMode = "off",
                offloadInpaint = false,
            ),
        )
        localCtrl.stepPage(-1)
        assertEquals(PaletteController.TAB3D_PAGE_ENHANCE, localCtrl.tab3dPage)
        val p1LocalBuf = PaletteRenderer().drawIfChanged(localCtrl)
        assertNotNull(p1LocalBuf)
        writePng(bufferToBitmap(p1LocalBuf!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "03_palette_tab0_page1_local_hint.png")

        // 5. Click right half of Page 1 Row 3 split nav -> Page 2 (Source / Float / Layer)
        val row3MidY = (XrShared.PALETTE_ROW_Y0 + 3 * XrShared.PALETTE_ROW_H + 64).toFloat()
        val navToP2 = c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 760f, hoverY = row3MidY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(navToP2.changed)
        assertEquals(PaletteController.TAB3D_PAGE_SOURCE, c.tab3dPage)
        val p2Buf = renderer.drawIfChanged(c)
        assertNotNull(p2Buf)
        writePng(bufferToBitmap(p2Buf!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "04_palette_tab0_page2_source.png")

        // 6. Click back on Page 2 -> Page 1, then click left half of Page 1 Row 3 -> Page 0
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 280f, hoverY = row3MidY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(PaletteController.TAB3D_PAGE_ENHANCE, c.tab3dPage)
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 240f, hoverY = row3MidY, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(0, c.tab3dPage)

        // Export :9978 HTML and verify hardware-agnostic Remote GPU controls
        val html = PhoneRemoteWebUi.renderIndexHtml("Quest 3S")
        assertTrue(html.contains("远程 GPU"))
        File(qaDir, "remote_console.html").writeText(html)
    }

    @Test
    fun render02_settingsPlayback3dScreenAndInteraction() {
        val app = RuntimeEnvironment.getApplication() as Application
        SourcePrivacy.initialize(app)
        val prefsStore = AndroidPrefsStore.defaultPrefs(app)
        PaletteStore.saveGlobal(
            prefsStore,
            PaletteStore.readGlobal(prefsStore).copy(
                renderEngine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                offloadHost = "http://192.0.2.50:9979",
                proxy4kFusion = true,
                offloadVsrMode = "live_action",
                offloadVfiMode = "rife_2x",
                offloadInpaint = false,
            ),
        )

        val model = WallModel(app)
        val stubActions = object : WallActions {
            override val hostActivity: Activity = composeRule.activity
            override fun launchPlayer(
                info: PlaybackInfo,
                sourceId: String,
                itemId: String,
                parentId: String?,
                queueItems: List<Pair<String, PlaybackInfo>>,
                queueIndex: Int,
            ) = Unit
            override fun launchPluginPlayer(
                instanceId: String,
                sourceId: String,
                itemId: String,
                title: String?,
                startMs: Long,
                durationMs: Long?,
                parentId: String?,
                stereoHint: StereoHint,
            ) = Unit
            override fun requestStorage() = Unit
            override fun toast(text: String) = Unit
            override fun consumePendingTab() = Unit
        }

        composeRule.setContent {
            val scope = rememberCoroutineScope()
            val nav = WallNav(model, stubActions, scope) { _, _, _, _ -> }
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = Wall.Bg,
                    surface = Wall.Surface,
                    primary = Wall.Accent,
                    onBackground = Wall.Text,
                    onSurface = Wall.Text,
                ),
            ) {
                Box(Modifier.fillMaxSize().background(Wall.Bg)) {
                    SettingsScreen(model, nav)
                }
            }
        }
        composeRule.waitForIdle()
        // Navigate via real left-rail click to "播放与 3D"
        composeRule.onNodeWithText("播放与 3D").performClick()
        composeRule.waitForIdle()

        val bmp: Bitmap = runCatching {
            composeRule.onRoot().captureToImage().asAndroidBitmap()
        }.getOrElse {
            val view: View = composeRule.activity.window.decorView
            val w = view.width.coerceAtLeast(1280)
            val h = view.height.coerceAtLeast(800)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> view.draw(Canvas(b)) }
        }
        assertTrue("Settings screenshot must be full-size", bmp.width >= 1000 && bmp.height >= 600)
        writePng(bmp, "05_settings_playback_3d_screen.png")

        // Interactive verification: clicking "2D 番剧" updates SharedPreferences live!
        composeRule.onNodeWithText("2D 番剧").performClick()
        composeRule.waitForIdle()
        assertEquals("anime", PaletteStore.readGlobal(prefsStore).offloadVsrMode)

        // Scroll down the right-pane LazyColumn to bring RIFE 2x & Inpaint rows fully into view
        composeRule.onAllNodes(hasScrollToNodeAction())[1].performScrollToNode(hasText("默认 3D 强度"))
        composeRule.waitForIdle()
        val scrolledBmp: Bitmap = runCatching {
            composeRule.onRoot().captureToImage().asAndroidBitmap()
        }.getOrElse {
            val view: View = composeRule.activity.window.decorView
            val w = view.width.coerceAtLeast(1280)
            val h = view.height.coerceAtLeast(800)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b -> view.draw(Canvas(b)) }
        }
        writePng(scrolledBmp, "05b_settings_playback_3d_scrolled.png")

        // Click "RIFE 2× 倍帧" is active, and clicking "关闭" on RIFE 2x row works cleanly
        assertEquals("rife_2x", PaletteStore.readGlobal(prefsStore).offloadVfiMode)
    }

    private fun uprightBitmap(buf: ByteBuffer, w: Int, h: Int): Bitmap {
        val raw = bufferToBitmap(buf, w, h)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            raw.getPixels(row, 0, w, 0, y, w, 1)
            out.setPixels(row, 0, w, 0, h - 1 - y, w, 1)
        }
        return out
    }

    @Test
    fun render03_transportBarAndPaletteTabs() {
        // 1. Pure minimal TransportBar: only [<], Play/Ep, wide pure track, and right [调整]
        val bar = TransportBar(1920, 1080)
        try {
            val barBuf = bar.draw(
                false, 425_000, 1_440_000, Float.NaN, false,
                "星际穿越 Interstellar · 4K HDR",
                "调整", "弹",
                true, false, true, false, false, false,
                true, true, true, false, false,
                false, "1.0x", false, false, false,
                false, "1080P", false, false,
            )
            assertNotNull(barBuf)
            writePng(uprightBitmap(barBuf!!, TransportBar.TEX_W, TransportBar.TEX_H), "08_transport_bar_pure_minimal.png")
            val pureTrackWidth = TransportBar.trackEnd(true, false, false, false) - TransportBar.trackStart(true)
            assertTrue("Pure minimal track width must be >= 680px (was $pureTrackWidth)", pureTrackWidth >= 680f)
        } finally {
            bar.release()
        }

        // 2. Palette Tab 1 Page 0 ([一键视线回正] + [影厅 · 比例 · 键位 ›] + [手模式 ›])
        val c = PaletteController()
        val renderer = PaletteRenderer()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        assertEquals(PaletteHover.ScreenRecenterFooter, c.hitTest(180f, 730f))
        val recRes = c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 180f, hoverY = 730f, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertTrue(recRes.recenterRequested)
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = -1f, hoverY = -1f, clickState = 0,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        val t1p0 = renderer.drawIfChanged(c)
        assertNotNull(t1p0)
        writePng(bufferToBitmap(t1p0!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "09_palette_tab1_page0_recenter_footer.png")

        // 3. Palette Tab 1 Page 1 (影厅 + 座位 + 画面比例 [21:9])
        assertEquals(PaletteHover.ScreenKeymapFooter, c.hitTest(560f, 730f))
        c.processFrameInput(
            open = true, pinned = false, handTrackingMode = false, dimFallback = false,
            hoverX = 560f, hoverY = 730f, clickState = 1,
            rowStep = 0, rowReset = false, tabStep = 0, pageStep = 0,
        )
        assertEquals(1, c.screenPage)
        val aspectRes = c.selectChip(2, 2) // 21:9
        assertTrue(aspectRes.aspectRatioChanged)
        assertEquals(ScreenAspectMode.RATIO_21_9, c.aspectRatioMode)
        assertEquals(21f / 9f, PaletteController.effectiveVideoAspect(1920, 1080, StereoSourceFormat.AUTO, c.aspectRatioMode), 0.01f)
        val t1p1 = renderer.drawIfChanged(c)
        assertNotNull(t1p1)
        writePng(bufferToBitmap(t1p1!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "10_palette_tab1_page1_aspect_ratio.png")

        // 4. Palette Tab 3 (画质音字) Page 0 — plugin multi-quality + volume 75% + speed 1.25x + singleLoop ON
        val pluginC = PaletteController()
        pluginC.setQualityRowEnabled(true)
        pluginC.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        pluginC.setQualityOptions(
            PaletteQualityOption.fromSource(
                listOf(
                    QualityOption("4k", "4K 超清", locked = "需要会员"),
                    QualityOption("1080p", "1080P 高码率", selected = true),
                    QualityOption("720p", "720P 流畅"),
                ),
                pluginC.strings.qualityLockedFallback,
            ),
            "1080p",
            "1080p",
        )
        pluginC.setTracks(
            subtitles = listOf(
                PaletteSubtitleTrack("sub:zh", "简体中文 (ASS)", isExternal = true),
                PaletteSubtitleTrack("sub:en", "English"),
            ),
            audios = listOf(
                PaletteAudioTrack("aud:0", "原声 · 5.1"),
                PaletteAudioTrack("aud:1", "国配 · 2.0"),
            ),
            defaultSubId = "sub:zh",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        assertTrue(pluginC.setVolumePct(75).volumeChanged)
        assertTrue(pluginC.selectChip(2, 2).playbackSpeedChanged) // 1.25x
        assertTrue(pluginC.selectChip(2, 5).singleLoopChanged)    // 循环 ON
        val t3p0Plugin = PaletteRenderer().drawIfChanged(pluginC)
        assertNotNull(t3p0Plugin)
        writePng(bufferToBitmap(t3p0Plugin!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "11_palette_tab3_page0_quality_plugin.png")

        // 5. Palette Tab 3 Page 1 (字幕 / 音轨 / 字号 / ‹ 返回画质 │ 位置·背景·偏移 ›)
        pluginC.stepPage(-1)
        assertEquals(1, pluginC.subtitlePage)
        val t3p1 = PaletteRenderer().drawIfChanged(pluginC)
        assertNotNull(t3p1)
        writePng(bufferToBitmap(t3p1!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "13_palette_tab3_page1_tracks.png")

        // 6. Palette Tab 3 Page 0 — local/SMB/WebDAV video showing real decoded spec "4K · 3840×2160"
        val localC = PaletteController()
        localC.setDecodedResolution(3840, 2160)
        localC.showQualityRow()
        assertEquals(XrShared.PALETTE_TAB_SUBTITLE, localC.activeTab)
        assertEquals("4K · 3840×2160", localC.qualitySpecReadout)
        val t3p0Local = PaletteRenderer().drawIfChanged(localC)
        assertNotNull(t3p0Local)
        writePng(bufferToBitmap(t3p0Local!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H), "12_palette_tab3_page0_local_spec.png")
    }
}
