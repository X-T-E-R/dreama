package com.limelight.local

import android.graphics.Bitmap
import com.limelight.binding.video.XrShared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Off-screen renders, through the real [PaletteRenderer] and [TransportDock], of the 舒适 tab's
 * two pages and of the dock with the bar's controls and with an error. Written to
 * `build/palette-comfort-render/` to be looked at.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImmersiveComfortRenderTest {

    private val outDir = File("build/palette-comfort-render").apply { mkdirs() }

    private fun save(buf: ByteBuffer, w: Int, h: Int, name: String): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun renderPalette(c: PaletteController, name: String): Bitmap {
        val buf = PaletteRenderer().drawIfChanged(c)
        assertNotNull(buf)
        return save(buf!!, XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H, name)
    }

    private fun brightPixels(bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, minLuma: Int = 90): Int {
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = bmp.getPixel(x, y)
            val luma = (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
            if (luma >= minLuma) n++
        }
        return n
    }

    private fun rowPixels(bmp: Bitmap, row: Int): Int {
        val top = XrShared.PALETTE_ROW_Y0 + row * XrShared.PALETTE_ROW_H
        return brightPixels(bmp, XrShared.PALETTE_ROW_X, top + 10, XrShared.PALETTE_TEX_W - 40, top + XrShared.PALETTE_ROW_H - 10)
    }

    private fun diff(a: Bitmap, b: Bitmap, y0: Int, y1: Int): Int {
        var n = 0
        for (y in y0 until y1) for (x in 0 until a.width) if (a.getPixel(x, y) != b.getPixel(x, y)) n++
        return n
    }

    private fun comfort(layout360: ImmersiveLayout = ImmersiveLayout.SBS, format: StereoSourceFormat = StereoSourceFormat.VR180): PaletteController {
        val c = PaletteController()
        c.seedSourceShape(SourceShapeDefaults(format, ImmersiveLayout.SBS, layout360))
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        return c
    }

    @Test
    fun bothPagesDrawTheirSlidersAndTheWayOver() {
        val c = comfort()
        val p0 = renderPalette(c, "comfort-page0")
        for (row in 0..3) assertTrue("page 0 row $row drawn", rowPixels(p0, row) > 150)
        c.stepPage(-1)
        val p1 = renderPalette(c, "comfort-page1")
        for (row in 0..3) assertTrue("page 1 row $row drawn", rowPixels(p1, row) > 150)
        // The two pages are drawn differently
        assertTrue(diff(p0, p1, XrShared.PALETTE_ROW_Y0, XrShared.PALETTE_ROW_Y0 + 4 * XrShared.PALETTE_ROW_H) > 2000)
        // A value moved moves its slider
        c.stepRow(0, 10)
        val moved = renderPalette(c, "comfort-page1-raised")
        val top = XrShared.PALETTE_ROW_Y0
        assertTrue(diff(p1, moved, top, top + XrShared.PALETTE_ROW_H) > 200)
        assertEquals(0, diff(p1, moved, top + 2 * XrShared.PALETTE_ROW_H, top + 3 * XrShared.PALETTE_ROW_H))
    }

    @Test
    fun theFirstPageLeadsToTheHandModePageTheScreenTabsOwn() {
        val c = comfort()
        val p0 = renderPalette(c, "comfort-page0-link")
        val x0 = PaletteController.SCREEN_MORE_BTN_X0.toInt()
        val x1 = PaletteController.SCREEN_MORE_BTN_X1.toInt()
        // The 「手模式 ›」 link under 更多 on the first page, none on the second
        val link = brightPixels(p0, x0 + 8, 722, x1 - 8, 758)
        assertTrue("link drawn: $link", link > 60)
        c.stepPage(-1)
        val p1 = renderPalette(c, "comfort-page1-nolink")
        assertTrue(brightPixels(p1, x0 + 8, 722, x1 - 8, 758) < link / 4)
        // The third page is the 屏幕 tab's 「手模式」 page, drawn as it is on a flat film
        c.stepPage(-1)
        assertEquals(PaletteController.COMFORT_PAGE_HAND_MODE, c.comfortPage)
        val hand = renderPalette(c, "comfort-hand-mode")
        val flat = PaletteController()
        flat.selectTab(XrShared.PALETTE_TAB_SCREEN)
        repeat(PaletteController.SCREEN_PAGE_HAND_MODE) { flat.stepPage(-1) }
        val flatHand = renderPalette(flat, "screen-hand-mode")
        val top = XrShared.PALETTE_ROW_Y0
        assertTrue(rowPixels(hand, 0) > 150)
        assertEquals(0, diff(hand, flatHand, top, top + 4 * XrShared.PALETTE_ROW_H))
    }

    @Test
    fun aMonoFilmsEyeRowsAreDrawnDisabled() {
        val stereo = renderPalette(comfort(), "comfort-stereo")
        val mono = renderPalette(comfort(ImmersiveLayout.MONO, StereoSourceFormat.VR360), "comfort-mono")
        val top = XrShared.PALETTE_ROW_Y0
        // 字幕距离 the same, 画面远近 and 上下对齐 not
        assertEquals(0, diff(stereo, mono, top + 8, top + XrShared.PALETTE_ROW_H - 8))
        assertTrue(diff(stereo, mono, top + XrShared.PALETTE_ROW_H, top + 3 * XrShared.PALETTE_ROW_H) > 2000)
    }

    @Test
    fun theDockDrawsItsControlsAndLeavesTheSeamClear() {
        val d = TransportDock()
        try {
            val playing = save(d.draw(true, 65_000L, 3_600_000L, true, TransportDock.HOT_NONE,
                Float.NaN, Float.NaN, "一部很长很长的全景片的标题，长到要截断才能放下")!!,
                TransportDock.TEX_W, TransportDock.TEX_H, "dock-playing")
            // The buttons, the time and the track are drawn
            assertTrue(brightPixels(playing, XrShared.DOCK_PLAY_X, XrShared.DOCK_BTN_Y0,
                XrShared.DOCK_PLAY_X + XrShared.DOCK_BTN_W, XrShared.DOCK_BTN_Y1) > 200)
            assertTrue(brightPixels(playing, 700, XrShared.DOCK_BTN_Y0, 1000, XrShared.DOCK_BTN_Y1) > 200)
            assertTrue(brightPixels(playing, XrShared.DOCK_TRACK_X0, XrShared.DOCK_TRACK_Y - 8,
                XrShared.DOCK_TRACK_X1, XrShared.DOCK_TRACK_Y + 8, 60) > 500)
            // The seam under the card is clear
            for (y in TransportDock.CARD_H until TransportDock.TEX_H) for (x in 0 until TransportDock.TEX_W step 7) {
                assertEquals("seam ($x, $y)", 0, playing.getPixel(x, y) ushr 24)
            }
            // Paused and scrubbing it is drawn otherwise
            val scrub = save(d.draw(false, 65_000L, 3_600_000L, true, TransportDock.HOT_TRACK,
                Float.NaN, 0.75f, "片名")!!, TransportDock.TEX_W, TransportDock.TEX_H, "dock-scrub")
            assertTrue(diff(playing, scrub, 0, TransportDock.CARD_H) > 1000)
            // The error card
            val err = save(d.drawError("无法播放这个文件", "重试", "返回", true, TransportDock.HOT_RETRY)!!,
                TransportDock.TEX_W, TransportDock.TEX_H, "dock-error")
            assertTrue(brightPixels(err, XrShared.DOCK_ERR_RETRY_X0, XrShared.DOCK_ERR_Y0,
                XrShared.DOCK_ERR_RETRY_X1, XrShared.DOCK_ERR_Y1) > 5000)
            val errBackOnly = save(d.drawError("无法播放这个文件", "重试", "返回", false, TransportDock.HOT_NONE)!!,
                TransportDock.TEX_W, TransportDock.TEX_H, "dock-error-back-only")
            assertTrue(diff(err, errBackOnly, XrShared.DOCK_ERR_Y0, XrShared.DOCK_ERR_Y1) > 5000)
        } finally {
            d.release()
        }
    }
}
