package com.limelight.local

import android.graphics.Bitmap
import com.limelight.binding.video.XrShared
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Off-screen render of the 屏幕 tab through the real [PaletteRenderer]: the 「手模式 ›」 link at
 * the right of the gesture hint on its first page, and the second page's [开] [关] row. Written to
 * `build/palette-hand-mode-render/` to be looked at.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaletteHandModeRenderTest {

    private val outDir = File("build/palette-hand-mode-render").apply { mkdirs() }

    private fun render(c: PaletteController, name: String): Bitmap {
        val buf = PaletteRenderer().drawIfChanged(c)
        assertNotNull(buf)
        val bmp = Bitmap.createBitmap(XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf!!)
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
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

    private fun diff(a: Bitmap, b: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int): Int {
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) if (a.getPixel(x, y) != b.getPixel(x, y)) n++
        return n
    }

    private val linkX0 = PaletteController.SCREEN_MORE_BTN_X0.toInt()
    private val linkX1 = PaletteController.SCREEN_MORE_BTN_X1.toInt()

    @Test
    fun theFirstPageShowsTheHintAndTheLink() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        val bmp = render(c, "screen-page0")
        assertTrue("the hint is drawn left of the link", brightPixels(bmp, 40, 724, linkX0 - 8, 760, 60) > 200)
        assertTrue("the link's text is drawn", brightPixels(bmp, linkX0, 724, linkX1, 760, 90) > 50)
    }

    @Test
    fun theSecondPageShowsTheToggleAndFollowsTheRenderer() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SCREEN)
        repeat(PaletteController.SCREEN_PAGE_HAND_MODE) { c.stepPage(-1) }
        val on = render(c, "hand-mode-on")
        val rowTop = XrShared.PALETTE_ROW_Y0
        assertTrue("the row is drawn", brightPixels(on, XrShared.PALETTE_ROW_X, rowTop + 10,
            XrShared.PALETTE_TEX_W - 40, rowTop + XrShared.PALETTE_ROW_H - 10) > 300)
        val back = XrShared.PALETTE_ROW_Y0 + 3 * XrShared.PALETTE_ROW_H
        assertTrue("‹ 返回 is drawn", brightPixels(on, XrShared.PALETTE_ROW_X, back + 20, 400, back + 120, 90) > 50)

        val rowBottom = rowTop + XrShared.PALETTE_ROW_H
        val hintTop = rowTop + XrShared.PALETTE_ROW_H
        val hintBottom = hintTop + XrShared.PALETTE_ROW_H
        assertTrue("开 is chosen", amberPixels(on, rowTop, rowBottom) > 2000)

        // 关: the controller drawn, 关 chosen, the same hint
        c.syncControllerLook(modelOn = true, hands = false)
        val controller = render(c, "hand-mode-off")
        assertTrue("关 is chosen", amberPixels(controller, rowTop, rowBottom) > 2000)
        assertTrue("the chosen chip moved", diff(on, controller, 0, rowTop, XrShared.PALETTE_TEX_W, rowBottom) > 500)
        assertTrue("the hint is unchanged", diff(on, controller, 0, hintTop, XrShared.PALETTE_TEX_W, hintBottom) == 0)

        // The 显示 panel switched the model off: nothing is drawn, so neither chip is chosen and
        // the hint says how to bring it back
        c.syncControllerLook(modelOn = false, hands = true)
        val off = render(c, "hand-mode-off-model-off")
        assertTrue("neither chip is chosen", amberPixels(off, rowTop, rowBottom) == 0)
        assertTrue("the hint changed", diff(on, off, 0, hintTop, XrShared.PALETTE_TEX_W, hintBottom) > 500)
        assertTrue("the new hint is drawn",
            brightPixels(off, XrShared.PALETTE_ROW_X, hintTop + 20, XrShared.PALETTE_TEX_W - 40, hintBottom - 20, 60) >
                brightPixels(on, XrShared.PALETTE_ROW_X, hintTop + 20, XrShared.PALETTE_TEX_W - 40, hintBottom - 20, 60))
        c.syncControllerLook(modelOn = false, hands = false)
        assertTrue("whichever look is set", amberPixels(render(c, "hand-mode-model-off-controller"), rowTop, rowBottom) == 0)
    }

    /** The chosen chip's amber fill (0xF0A957), give or take the antialiasing. */
    private fun amberPixels(bmp: Bitmap, y0: Int, y1: Int): Int {
        var n = 0
        for (y in y0 until y1) for (x in 0 until XrShared.PALETTE_TEX_W) {
            val p = bmp.getPixel(x, y)
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (abs(r - 0xF0) < 12 && abs(g - 0xA9) < 12 && abs(b - 0x57) < 12) n++
        }
        return n
    }
}
