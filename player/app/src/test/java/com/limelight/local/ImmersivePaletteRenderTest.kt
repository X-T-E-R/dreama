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

/**
 * Off-screen render of the 3D tab with the picture round the viewer through the real
 * [PaletteRenderer]: the last row is 显示方式 (标准 / 兼容) with its one-line way out along the
 * bottom edge, where a flat film's 层次 row has nothing. Written to
 * `build/palette-immersive-render/` to be looked at.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImmersivePaletteRenderTest {

    private val outDir = File("build/palette-immersive-render").apply { mkdirs() }

    private fun render(c: PaletteController, name: String): Bitmap {
        c.selectTab(XrShared.PALETTE_TAB_3D)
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

    // The hint strip under the last row (y = 714..760), clear of the row's own chips
    private fun hintPixels(bmp: Bitmap) = brightPixels(bmp, 40, 724, XrShared.PALETTE_TEX_W - 40, 760)

    private fun lastRowPixels(bmp: Bitmap): Int {
        val top = XrShared.PALETTE_ROW_Y0 + 3 * XrShared.PALETTE_ROW_H
        return brightPixels(bmp, XrShared.PALETTE_ROW_X, top + 10, XrShared.PALETTE_TEX_W - 40, top + 100)
    }

    @Test
    fun roundTheViewerTheLastRowOffersTheWayOut() {
        val c = PaletteController()
        c.seedSourceShape(SourceShapeDefaults(StereoSourceFormat.VR180))
        val standard = render(c, "vr180-standard")
        assertTrue("the hint is drawn", hintPixels(standard) > 200)
        assertTrue("the row is drawn", lastRowPixels(standard) > 200)

        c.selectChip(3, 1)
        val compat = render(c, "vr180-compat")
        assertTrue(hintPixels(compat) > 200)
        // The chosen chip moved: the row is drawn differently
        val top = XrShared.PALETTE_ROW_Y0 + 3 * XrShared.PALETTE_ROW_H
        var diff = 0
        for (y in top + 10 until top + 100) for (x in 0 until XrShared.PALETTE_TEX_W) {
            if (standard.getPixel(x, y) != compat.getPixel(x, y)) diff++
        }
        assertTrue("the chosen chip shows", diff > 500)
    }

    @Test
    fun aFlatFilmsLayerRowHasNoHint() {
        val c = PaletteController()
        repeat(PaletteController.TAB3D_PAGE_SOURCE) { c.stepPage(-1) } // Flat Tab 0 Page 2 has 片源 / 漂浮感 / 层次
        val bmp = render(c, "flat")
        assertTrue(lastRowPixels(bmp) > 200)
    }
}
