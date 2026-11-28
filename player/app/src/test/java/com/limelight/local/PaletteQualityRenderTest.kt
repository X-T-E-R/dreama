package com.limelight.local

import android.graphics.Bitmap
import com.limelight.binding.video.XrShared
import com.limelight.local.media.QualityOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Off-screen render of the 字幕音轨 tab with the 清晰度 row through the real
 * [PaletteRenderer] (Robolectric native graphics). Each state is written to
 * `build/palette-quality-render/` so the sheet can be inspected by eye, and the
 * pixels are checked for the things that go wrong in practice: a long value or
 * reason running out of the stepper into the ‹ › buttons, and the row going blank.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaletteQualityRenderTest {

    private val outDir = File("build/palette-quality-render").apply { mkdirs() }

    private val referenceQualities = listOf(
        QualityOption("4k-vip", "4K 超清", locked = "需要会员"),
        QualityOption("1080p", "1080P 高码率", selected = true),
        QualityOption("720p", "720P 流畅"),
    )

    private fun pluginController(): PaletteController {
        val c = PaletteController()
        c.setQualityRowEnabled(true)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(
                PaletteSubtitleTrack("sub:zh", "中文（AI 字幕 JSON）", isExternal = true),
                PaletteSubtitleTrack("sub:en", "English"),
            ),
            audios = listOf(PaletteAudioTrack("aud:0", "国语 AAC")),
            defaultSubId = "sub:zh",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        return c
    }

    private fun options(list: List<QualityOption>) =
        PaletteQualityOption.fromSource(list, PaletteStrings().qualityLockedFallback)

    private fun render(c: PaletteController, name: String): Bitmap {
        val buf = PaletteRenderer().drawIfChanged(c)
        assertNotNull(buf)
        val bmp = Bitmap.createBitmap(XrShared.PALETTE_TEX_W, XrShared.PALETTE_TEX_H, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf!!)
        FileOutputStream(File(outDir, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bmp
    }

    private fun rowTop(row: Int) = XrShared.PALETTE_ROW_Y0 + row * XrShared.PALETTE_ROW_H

    /** Bright (text-like) pixels in the given box of the sheet. */
    private fun brightPixels(bmp: Bitmap, x0: Int, y0: Int, x1: Int, y1: Int, minLuma: Int = 120): Int {
        var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val p = bmp.getPixel(x, y)
            val luma = (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
            if (luma >= minLuma) n++
        }
        return n
    }

    /**
     * Text pixels inside the stepper's centre field must stay between the ‹ and › buttons:
     * the strips right next to each button have to be free of text.
     */
    private fun assertCentreTextInsideStepper(bmp: Bitmap, row: Int) {
        val ctrlL = XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X
        val ctrlR = ctrlL + XrShared.PALETTE_CTRL_W
        val btn = PaletteController.STEPPER_BTN_W.toInt()
        val y0 = rowTop(row) + 30
        val y1 = rowTop(row) + XrShared.PALETTE_ROW_H - 30
        val centre = brightPixels(bmp, ctrlL + btn + 12, y0, ctrlR - btn - 12, y1, minLuma = 90)
        assertTrue("row $row centre text missing", centre > 150)
        assertEquals("row $row text runs into the ‹ button", 0, brightPixels(bmp, ctrlL + btn + 1, y0, ctrlL + btn + 8, y1, minLuma = 90))
        assertEquals("row $row text runs into the › button", 0, brightPixels(bmp, ctrlR - btn - 8, y0, ctrlR - btn - 1, y1, minLuma = 90))
    }

    @Test
    fun pluginPageZeroShowsQualityStepperAndMoreRow() {
        val c = pluginController()
        c.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        assertNull(c.qualityValueSuffix)
        val bmp = render(c, "p0-1080p")
        assertCentreTextInsideStepper(bmp, 2)
        // The 更多 row is a nav row: its text sits in the row, not in the old footer strip.
        assertTrue(brightPixels(bmp, 60, rowTop(3) + 40, 700, rowTop(3) + 104) > 150)
        assertEquals(0, brightPixels(bmp, 40, 724, XrShared.PALETTE_TEX_W - 40, 760, minLuma = 90))
    }

    @Test
    fun lockedOptionShowsReasonAndPendingShowsSwitching() {
        val c = pluginController()
        c.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        // ‹ from 1080P lands on the locked 4K option: shown with its reason, nothing requested.
        val locked = c.stepRow(2, -1)
        assertNull(locked.qualityRequestId)
        assertEquals("4K 超清", c.qualityValueLabel)
        assertEquals("需要会员", c.qualityValueSuffix)
        assertCentreTextInsideStepper(render(c, "p0-locked"), 2)

        val pending = c.stepRow(2, 2)
        assertEquals("720p", pending.qualityRequestId)
        assertEquals("切换中", c.qualityValueSuffix)
        assertCentreTextInsideStepper(render(c, "p0-switching"), 2)
    }

    @Test
    fun longLabelAndLongReasonStayInsideTheStepper() {
        val c = pluginController()
        c.setQualityOptions(
            options(
                listOf(
                    QualityOption(
                        "8k",
                        "8K 120帧 杜比视界 HDR 超高码率 臻彩视听 影院级母带画质",
                        locked = "需要超级大会员才能观看这个清晰度，请先在手机上开通会员后再回来",
                    ),
                    QualityOption("1080p-hfr", "1080P 60帧 高码率 HDR10+ 杜比全景声 超长名称测试", selected = true),
                ),
            ),
            "1080p-hfr",
            "1080p-hfr",
        )
        assertCentreTextInsideStepper(render(c, "p0-long-label"), 2)
        c.stepRow(2, 1)
        assertCentreTextInsideStepper(render(c, "p0-long-locked"), 2)
    }

    @Test
    fun zeroAndOneOptionGreyOutWithReason() {
        val c = pluginController()
        val loading = render(c, "p0-loading")
        assertEquals("读取中…", c.qualityDisabledReason)
        assertTrue(brightPixels(loading, 60, rowTop(2) + 30, 1000, rowTop(2) + 114, minLuma = 90) > 100)

        c.setQualityOptions(emptyList(), null, null)
        assertEquals("片源没有提供清晰度选项", c.qualityDisabledReason)
        render(c, "p0-none")

        c.setQualityOptions(options(listOf(QualityOption("1080p", "1080P", selected = true))), "1080p", "1080p")
        assertEquals("只有一种清晰度", c.qualityDisabledReason)
        render(c, "p0-single")
    }

    @Test
    fun stylePagesRenderAfterMore() {
        val c = pluginController()
        c.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        c.stepPage(-1)
        assertEquals(1, c.subtitlePage)
        render(c, "p1-style")
        c.stepPage(-1)
        assertEquals(2, c.subtitlePage)
        render(c, "p2-offset")
    }

    @Test
    fun localPlaybackKeepsTheTwoPageLayout() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:zh", "简体中文")),
            audios = listOf(PaletteAudioTrack("aud:0", "国语 · 5.1"), PaletteAudioTrack("aud:1", "英语 · 5.1")),
            defaultSubId = "sub:zh",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        val bmp = render(c, "legacy-p0")
        // Legacy page 0 still has the 更多 footer link under the rows.
        assertTrue(c.canShowSubtitleMoreFooter)
        assertTrue(brightPixels(bmp, 40, 724, XrShared.PALETTE_TEX_W - 40, 760, minLuma = 90) > 50)
    }
}
