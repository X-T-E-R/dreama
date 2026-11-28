package com.limelight.local

import android.graphics.Bitmap
import com.limelight.R
import com.limelight.binding.video.XrShared
import com.limelight.local.media.QualityOption
import com.limelight.local.stream.XmlStringLookup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun pluginController(): PaletteController = subtitleTab(qualityLayout = true)

    private fun subtitleTab(
        qualityLayout: Boolean,
        audios: List<PaletteAudioTrack> = listOf(PaletteAudioTrack("aud:0", "国语 AAC")),
    ): PaletteController {
        val c = PaletteController()
        c.setQualityRowEnabled(qualityLayout)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(
                PaletteSubtitleTrack("sub:zh", "中文（AI 字幕 JSON）", isExternal = true),
                PaletteSubtitleTrack("sub:en", "English"),
            ),
            audios = audios,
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

    /** [bmp] with its rows in reverse order: a texture drawn bottom-up, as it is seen. */
    private fun upright(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            out.setPixels(row, 0, w, 0, h - 1 - y, w, 1)
        }
        return out
    }

    /** The pixels of one row band of the sheet (full width, a few px in from the band's edges). */
    private fun rowPixels(bmp: Bitmap, row: Int): IntArray {
        val y0 = rowTop(row) + 4
        val h = XrShared.PALETTE_ROW_H - 8
        val out = IntArray(XrShared.PALETTE_TEX_W * h)
        bmp.getPixels(out, 0, XrShared.PALETTE_TEX_W, 0, y0, XrShared.PALETTE_TEX_W, h)
        return out
    }

    private fun sameRow(what: String, a: Bitmap, aRow: Int, b: Bitmap, bRow: Int) {
        val pa = rowPixels(a, aRow)
        val pb = rowPixels(b, bRow)
        val diff = pa.indices.count { pa[it] != pb[it] }
        assertEquals("$what: pixels that differ", 0, diff)
    }

    /** Pixels bright enough to be an enabled ‹ or › glyph (a greyed one is much darker). */
    private fun arrowPixels(bmp: Bitmap, row: Int, left: Boolean): Int {
        val ctrlL = XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X
        val btn = PaletteController.STEPPER_BTN_W.toInt()
        val x0 = if (left) ctrlL else ctrlL + XrShared.PALETTE_CTRL_W - btn
        return brightPixels(bmp, x0, rowTop(row) + 20, x0 + btn, rowTop(row) + XrShared.PALETTE_ROW_H - 20, minLuma = 130)
    }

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
        assertEquals("即将切换", c.qualityValueSuffix)
        assertCentreTextInsideStepper(render(c, "p0-pending"), 2)

        c.onQualityApplying("720p")
        assertEquals("切换中", c.qualityValueSuffix)
        assertCentreTextInsideStepper(render(c, "p0-switching"), 2)
    }

    @Test
    fun theEndsOfTheListGreyTheirArrow() {
        val c = pluginController()
        c.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        val middle = render(c, "p0-arrows-middle")
        assertTrue(arrowPixels(middle, 2, left = true) > 20)
        assertTrue(arrowPixels(middle, 2, left = false) > 20)

        c.stepRow(2, -1) // the first option (locked 4K)
        val first = render(c, "p0-arrows-first")
        assertEquals(0, arrowPixels(first, 2, left = true))
        assertTrue(arrowPixels(first, 2, left = false) > 20)

        c.stepRow(2, 2) // the last option (720P, pending)
        val last = render(c, "p0-arrows-last")
        assertTrue(arrowPixels(last, 2, left = true) > 20)
        assertEquals(0, arrowPixels(last, 2, left = false))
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
        // ‹ onto the locked 8K: label over its reason, two lines inside the stepper.
        c.stepRow(2, -1)
        assertEquals("8k", c.quality.shownOption?.id)
        assertTrue(c.quality.shownOption!!.locked)
        val bmp = render(c, "p0-long-locked")
        assertCentreTextInsideStepper(bmp, 2)
        // Both lines have text: the upper and the lower half of the stepper's centre field.
        val ctrlL = XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X
        val btn = PaletteController.STEPPER_BTN_W.toInt()
        val x0 = ctrlL + btn + 12
        val x1 = ctrlL + XrShared.PALETTE_CTRL_W - btn - 12
        val mid = rowTop(2) + XrShared.PALETTE_ROW_H / 2
        assertTrue(brightPixels(bmp, x0, mid - 34, x1, mid - 2, minLuma = 90) > 100)
        assertTrue(brightPixels(bmp, x0, mid + 4, x1, mid + 34, minLuma = 70) > 100)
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

    /**
     * The error strip's primary pill fits 「切换其他清晰度」 (seven characters) inside its 200 px.
     * The strip is drawn bottom-up for the GL texture; the PNGs are saved upright.
     */
    @Test
    fun errorStripPillFitsTheSwitchQualityLabel() {
        val bar = TransportBar(1920, 1080)
        val w = TransportBar.TEX_W
        val h = TransportBar.TEX_H
        val label = XmlStringLookup.get(R.string.plugin_action_switch_quality)
        assertEquals("切换其他清晰度", label)
        for ((name, primary) in listOf("retry" to "重试", "switch-quality" to label)) {
            val buf = bar.drawError("4K 超清画质需要会员账号。", primary, "返回", true, false, false)
            val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buf)
            val bmp = upright(raw)
            FileOutputStream(File(outDir, "error-strip-$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // Upright: the alert icon's 「!」 has its bar above the middle and its dot below.
            fun alert(y: Int): Int = (61..67).count { x ->
                val p = bmp.getPixel(x, y)
                ((p shr 16) and 0xFF) > 180 && ((p shr 8) and 0xFF) < 170 && (p ushr 24) > 0x80
            }
            assertTrue("$name: alert bar not above the middle", alert(h / 2 - 6) > 2)
            assertEquals("$name: alert bar below the middle (saved upside down)", 0, alert(h / 2 + 6))
            assertTrue("$name: alert dot not below the middle", alert(h / 2 + 11) > 1)
            // Dark label pixels on the white pill: present in the middle, absent next to its ends.
            val x0 = w - 436
            val x1 = w - 236
            val y0 = h / 2 - 12
            val y1 = h / 2 + 12
            fun dark(xa: Int, xb: Int): Int {
                var n = 0
                for (y in y0 until y1) for (x in xa until xb) {
                    val p = bmp.getPixel(x, y)
                    val luma = (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10
                    if (luma < 128 && (p ushr 24) > 0x80) n++
                }
                return n
            }
            assertTrue("$name: label missing", dark(x0 + 12, x1 - 12) > 40)
            assertEquals("$name: label touches the pill's left end", 0, dark(x0 + 3, x0 + 9))
            assertEquals("$name: label touches the pill's right end", 0, dark(x1 - 9, x1 - 3))
        }
    }

    /**
     * Local playback keeps the original two pages. Checked against the plugin layout drawn
     * by the same renderer: every legacy row must be pixel-identical to the plugin row that
     * holds the same control (see the table in [SubtitleTabLayout]), so the legacy pages
     * still hold 字幕 · 音轨 · 字号 · 字幕位置 / 背景 · 偏移 · 画面内高度 in that order, and
     * quality calls on a legacy controller change no pixel of either page. 字幕位置 is the
     * one row without a twin: on legacy page 0 it is the compact row above the 更多 footer.
     */
    @Test
    fun localPlaybackKeepsTheTwoPageLayout() {
        val audios = listOf(PaletteAudioTrack("aud:0", "国语 · 5.1"), PaletteAudioTrack("aud:1", "英语 · 5.1"))
        val legacy = subtitleTab(qualityLayout = false, audios = audios)
        val plugin = subtitleTab(qualityLayout = true, audios = audios)
        plugin.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        assertFalse(legacy.qualityLayout)

        val legacyP0 = render(legacy, "legacy-p0")
        assertTrue(legacy.canShowSubtitleMoreFooter)
        assertFalse(plugin.canShowSubtitleMoreFooter)
        val pluginP0 = render(plugin, "compare-plugin-p0")
        legacy.stepPage(-1)
        plugin.stepPage(-1)
        assertEquals(1, legacy.subtitlePage)
        val legacyP1 = render(legacy, "legacy-p1")
        val pluginP1 = render(plugin, "compare-plugin-p1")
        plugin.stepPage(-1)
        val pluginP2 = render(plugin, "compare-plugin-p2")

        sameRow("字幕", legacyP0, 0, pluginP0, 0)
        sameRow("音轨", legacyP0, 1, pluginP0, 1)
        sameRow("字号", legacyP0, 2, pluginP1, 0)
        assertTrue(brightPixels(legacyP0, 240, rowTop(3) + 10, 840, rowTop(3) + XrShared.PALETTE_ROW_H - 10, minLuma = 90) > 300)
        sameRow("背景", legacyP1, 0, pluginP1, 2)
        sameRow("偏移", legacyP1, 1, pluginP2, 0)
        sameRow("画面内高度", legacyP1, 2, pluginP2, 1)
        sameRow("‹ 返回", legacyP1, 3, pluginP2, 3)
        // Legacy page 0 still has the 更多 footer link under the rows; the plugin layout does not.
        assertTrue(brightPixels(legacyP0, 40, 724, XrShared.PALETTE_TEX_W - 40, 760, minLuma = 90) > 50)
        assertEquals(0, brightPixels(pluginP0, 40, 724, XrShared.PALETTE_TEX_W - 40, 760, minLuma = 90))

        // Quality calls reach a legacy controller only by mistake; they must not show.
        legacy.stepPage(1)
        assertEquals(0, legacy.subtitlePage)
        legacy.setQualityOptions(options(referenceQualities), "1080p", "1080p")
        legacy.onQualityApplying("720p")
        legacy.setQualityUnavailable()
        assertFalse(legacy.showQualityRow().changed)
        assertNull(legacy.stepRow(2, 1).qualityRequestId) // row 2 is 字号 here
        legacy.stepRow(2, -1) // back to 中
        assertSameSheet("legacy page 0 after quality calls", legacyP0, render(legacy, "legacy-p0-after-quality-calls"))
        legacy.stepPage(-1)
        assertSameSheet("legacy page 1 after quality calls", legacyP1, render(legacy, "legacy-p1-after-quality-calls"))
    }

    private fun assertSameSheet(what: String, a: Bitmap, b: Bitmap) {
        val w = XrShared.PALETTE_TEX_W
        val h = XrShared.PALETTE_TEX_H
        val pa = IntArray(w * h).also { a.getPixels(it, 0, w, 0, 0, w, h) }
        val pb = IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }
        assertEquals("$what: pixels that differ", 0, pa.indices.count { pa[it] != pb[it] })
    }
}
