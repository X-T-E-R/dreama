package com.limelight.local

import com.limelight.R
import com.limelight.binding.video.XrShared
import com.limelight.local.media.QualityOption
import com.limelight.local.stream.XmlStringLookup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palette's 清晰度 row: option mapping, selection state, and the 字幕音轨 tab in the
 * plugin (three-page) and legacy (two-page) layouts. Uses the reference plugin's
 * `dash-separated` qualities as the main fixture.
 */
class PaletteQualityTest {

    /** `plugins/reference/main.js` → `qualitiesFor()` for the DASH items. */
    private val reference = listOf(
        QualityOption("4k-vip", "4K 超清", locked = "需要会员"),
        QualityOption("1080p", "1080P 高码率", selected = true),
        QualityOption("720p", "720P 流畅"),
    )
    private val fallback = PaletteStrings().qualityLockedFallback

    private fun mapped(list: List<QualityOption> = reference) = PaletteQualityOption.fromSource(list, fallback)

    // ---------------------------------------------------------------- mapping

    @Test
    fun mappingKeepsOrderLabelsAndLockReasons() {
        val out = mapped()
        assertEquals(listOf("4k-vip", "1080p", "720p"), out.map { it.id })
        assertEquals(listOf("4K 超清", "1080P 高码率", "720P 流畅"), out.map { it.label })
        assertEquals("需要会员", out[0].lockedReason)
        assertTrue(out[0].locked)
        assertFalse(out[1].locked)
        assertFalse(out[2].locked)
    }

    @Test
    fun mappingCleansUpWhatAPluginMightSend() {
        val out = PaletteQualityOption.fromSource(
            listOf(
                QualityOption("", "没有 id"),
                QualityOption("  ", "空白 id"),
                QualityOption("a", "  第一行\n第二行\t  尾  "),
                QualityOption("a", "重复的 id"),
                QualityOption("b", "   "),
                QualityOption("c", "C", locked = "  "),
                QualityOption("d", "D", locked = " 需要\n大会员 "),
            ),
            "暂不可选",
        )
        assertEquals(listOf("a", "b", "c", "d"), out.map { it.id })
        assertEquals("第一行 第二行 尾", out[0].label)
        assertEquals("b", out[1].label)
        assertEquals("暂不可选", out[2].lockedReason)
        assertEquals("需要 大会员", out[3].lockedReason)
        assertTrue(PaletteQualityOption.fromSource(emptyList(), "x").isEmpty())
    }

    @Test
    fun longLabelsAreKeptWholeForTheRendererToEllipsize() {
        val long = "1080P 60帧 高码率 HDR10+ 杜比全景声 ".repeat(6).trim()
        val out = PaletteQualityOption.fromSource(listOf(QualityOption("x", long, locked = long)), fallback)
        assertEquals(long, out[0].label)
        assertEquals(long, out[0].lockedReason)
    }

    // ---------------------------------------------------------------- state

    @Test
    fun modeForZeroOneAndManyOptions() {
        val s = PaletteQualityState()
        assertEquals(QualityRowMode.LOADING, s.mode)
        assertFalse(s.selectable)
        s.set(emptyList(), null, null)
        assertEquals(QualityRowMode.NONE, s.mode)
        s.set(mapped(listOf(QualityOption("1080p", "1080P", selected = true))), "1080p", "1080p")
        assertEquals(QualityRowMode.SINGLE, s.mode)
        assertFalse(s.selectable)
        assertEquals(PaletteQualityState.Step.None, s.step(1))
        s.set(mapped(), "1080p", "1080p")
        assertEquals(QualityRowMode.STEPPER, s.mode)
        assertTrue(s.selectable)
        s.clear()
        assertEquals(QualityRowMode.LOADING, s.mode)
        assertNull(s.activeId)
    }

    @Test
    fun steppingWrapsBrowsesLockedOptionsAndRequestsOnlyUnlockedOnes() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        assertEquals(1, s.shownIndex)

        // ‹ lands on the locked 4K option: shown, nothing requested.
        assertEquals(PaletteQualityState.Step.Cursor, s.step(-1))
        assertEquals("4k-vip", s.shownOption?.id)
        assertNull(s.pendingId)
        assertEquals("1080p", s.targetId)

        // ‹ again wraps to 720P and asks for it.
        assertEquals(PaletteQualityState.Step.Request("720p"), s.step(-1))
        assertEquals("720p", s.pendingId)
        assertTrue(s.isSwitching)
        assertTrue(s.shownIsPending)
        assertEquals(-1, s.cursor)

        // › wraps to the locked option, › again back to the playing 1080P: that cancels.
        assertEquals(PaletteQualityState.Step.Cursor, s.step(1))
        assertEquals("4k-vip", s.shownOption?.id)
        assertFalse(s.shownIsPending)
        assertEquals(PaletteQualityState.Step.Request("1080p"), s.step(1))
        assertNull(s.pendingId)
        assertFalse(s.isSwitching)
    }

    @Test
    fun stepFromLockedCursorBackToTargetOnlyMovesTheCursor() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        s.step(-1)
        assertEquals(PaletteQualityState.Step.Cursor, s.step(1))
        assertEquals(-1, s.cursor)
        assertEquals("1080p", s.shownOption?.id)
        assertNull(s.pendingId)
    }

    @Test
    fun cursorResetsAndRevisionBumpsOnEveryChange() {
        val s = PaletteQualityState()
        val r0 = s.revision
        s.set(mapped(), "1080p", "1080p")
        val r1 = s.revision
        assertTrue(r1 > r0)
        s.step(-1)
        val r2 = s.revision
        assertTrue(r2 > r1)
        assertTrue(s.resetCursor())
        assertTrue(s.revision > r2)
        assertFalse(s.resetCursor())
        val r3 = s.revision
        assertEquals(PaletteQualityState.Step.None, s.step(0))
        assertEquals(r3, s.revision)
    }

    @Test
    fun playingQualityMissingFromTheListStepsFromTheEnds() {
        val s = PaletteQualityState()
        s.set(mapped(), "auto", "auto")
        assertEquals(-1, s.shownIndex)
        assertEquals(PaletteQualityState.Step.Cursor, s.step(1))
        assertEquals("4k-vip", s.shownOption?.id)
        s.resetCursor()
        assertEquals(PaletteQualityState.Step.Request("720p"), s.step(-1))
    }

    @Test
    fun settleKeepsANewerPendingChoiceAndDropsTheFinishedOne() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        s.step(1) // 720p pending
        assertEquals("720p", s.pendingId)
        // Switch finished: 720P playing.
        s.settle("720p", "720p", null)
        assertNull(s.pendingId)
        assertEquals("720p", s.activeId)

        // Viewer picked 1080P while a switch to 720P... is still the old request: keep 1080P pending.
        s.step(-1) // 1080p pending
        assertEquals("1080p", s.pendingId)
        s.settle("720p", "720p", null)
        assertEquals("1080p", s.pendingId)
        // A failed switch leaves the old quality playing and clears the choice.
        s.settle("1080p", "720p", null)
        assertNull(s.pendingId)
        assertEquals("720p", s.activeId)
    }

    @Test
    fun settleWithNewOptionsReplacesTheList() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        s.step(1)
        val fresh = mapped(listOf(QualityOption("1080p", "1080P"), QualityOption("720p", "720P", selected = true)))
        s.settle("720p", "720p", fresh)
        assertEquals(fresh, s.options)
        assertEquals(1, s.shownIndex)
    }

    @Test
    fun refreshKeepsPendingOnlyWhileStillOffered() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        s.step(1)
        s.set(mapped(), "1080p", "1080p")
        assertEquals("720p", s.pendingId)
        s.set(mapped(listOf(QualityOption("1080p", "1080P"), QualityOption("720p", "720P", locked = "需要会员"))), "1080p", "1080p")
        assertNull(s.pendingId)
    }

    @Test
    fun resetGoesToThePluginDefaultAndIsHiddenWhenItCannot() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        assertFalse(s.resetVisible)
        assertEquals(PaletteQualityState.Step.None, s.reset())
        s.step(1)
        assertTrue(s.resetVisible)
        assertEquals(PaletteQualityState.Step.Request("1080p"), s.reset())
        assertNull(s.pendingId)

        // 720P is playing after a switch; the default is still 1080P.
        s.set(mapped(), "720p", "1080p")
        assertTrue(s.resetVisible)
        assertEquals(PaletteQualityState.Step.Request("1080p"), s.reset())
        assertEquals("1080p", s.pendingId)

        // A locked or unknown default is never offered.
        s.set(mapped(), "720p", "4k-vip")
        assertFalse(s.resetVisible)
        s.set(mapped(), "720p", "gone")
        assertFalse(s.resetVisible)
        s.set(mapped(), "720p", null)
        assertFalse(s.resetVisible)
    }

    // ---------------------------------------------------------------- controller

    private fun pluginController(subtitleOn: Boolean = true): PaletteController {
        val c = PaletteController()
        c.setQualityRowEnabled(true)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:zh", "中文", isExternal = true)),
            audios = listOf(PaletteAudioTrack("aud:0", "国语 AAC")),
            defaultSubId = if (subtitleOn) "sub:zh" else PaletteController.SUBTITLE_OFF_ID,
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        return c
    }

    private fun rowY(row: Int) = (XrShared.PALETTE_ROW_Y0 + row * XrShared.PALETTE_ROW_H + 74).toFloat()
    private val stepperLeftX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + 20).toFloat()
    private val stepperRightX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_CTRL_OFFSET_X + XrShared.PALETTE_CTRL_W - 20).toFloat()
    private val resetX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_RESET_OFFSET_X + XrShared.PALETTE_RESET_SIZE / 2).toFloat()

    private fun click(c: PaletteController, x: Float, y: Float) =
        c.processFrameInput(true, false, false, false, x, y, 1, 0, false, 0, 0)

    private fun hover(c: PaletteController, x: Float, y: Float, rowStep: Int = 0, rowReset: Boolean = false, pageStep: Int = 0) =
        c.processFrameInput(true, false, false, false, x, y, 0, rowStep, rowReset, 0, pageStep)

    @Test
    fun rowIsLoadingUntilThePluginAnswersAndGreyForZeroOrOne() {
        val c = pluginController()
        assertEquals("读取中…", c.qualityDisabledReason)
        assertEquals(0, c.activeRowMask() and 0b0100)
        c.setQualityOptions(emptyList(), null, null)
        assertEquals("片源没有提供清晰度选项", c.qualityDisabledReason)
        assertEquals(0, c.activeRowMask() and 0b0100)
        c.setQualityOptions(mapped(listOf(QualityOption("1080p", "1080P", selected = true))), "1080p", "1080p")
        assertEquals("只有一种清晰度", c.qualityDisabledReason)
        assertEquals(0, c.activeRowMask() and 0b0100)
        assertEquals(PaletteActionResult(), c.stepRow(2, 1))
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 2))
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertNull(c.qualityDisabledReason)
        assertEquals(0b0100, c.activeRowMask() and 0b0100)
    }

    @Test
    fun stepperShowsSelectionLockReasonAndPending() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertEquals("1080P 高码率", c.qualityValueLabel)
        assertNull(c.qualityValueSuffix)

        val onLocked = c.stepRow(2, -1)
        assertTrue(onLocked.changed)
        assertNull(onLocked.qualityRequestId)
        assertEquals("4K 超清", c.qualityValueLabel)
        assertEquals("需要会员", c.qualityValueSuffix)

        val req = c.stepRow(2, -1)
        assertEquals("720p", req.qualityRequestId)
        assertTrue(req.clickSound)
        assertEquals("720P 流畅", c.qualityValueLabel)
        assertEquals("切换中", c.qualityValueSuffix)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 2))

        c.onQualitySettled("720p", "720p", null)
        assertEquals("720P 流畅", c.qualityValueLabel)
        assertNull(c.qualityValueSuffix)

        val reset = c.resetRow(2)
        assertEquals("1080p", reset.qualityRequestId)
    }

    @Test
    fun pointerClicksStepAndResetTheQualityRow() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertEquals("720p", click(c, stepperRightX, rowY(2)).qualityRequestId)
        assertNull(click(c, stepperRightX, rowY(2)).qualityRequestId) // locked 4K
        assertEquals("4K 超清", c.qualityValueLabel)
        // Stick step on the hovered row, from the locked cursor back to 1080P: cancels 720P.
        assertEquals("1080p", hover(c, stepperLeftX + 200, rowY(2), rowStep = 1).qualityRequestId)
        assertNull(c.quality.pendingId)
        assertNull(click(c, stepperLeftX, rowY(2)).qualityRequestId) // locked 4K again
        assertEquals("720p", click(c, stepperLeftX, rowY(2)).qualityRequestId)
        c.onQualitySettled("720p", "720p", null)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 2))
        assertEquals("1080p", click(c, resetX, rowY(2)).qualityRequestId)
    }

    @Test
    fun cursorOnALockedOptionIsDroppedOnCloseTabChangeAndPageChange() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.stepRow(2, -1)
        assertEquals("4K 超清", c.qualityValueLabel)
        c.processFrameInput(false, false, false, false, 0f, 0f, 0, 0, false, 0, 0)
        assertEquals("1080P 高码率", c.qualityValueLabel)

        c.stepRow(2, -1)
        c.selectTab(XrShared.PALETTE_TAB_3D)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        assertEquals("1080P 高码率", c.qualityValueLabel)

        c.stepRow(2, -1)
        c.stepPage(-1)
        c.stepPage(1)
        assertEquals("1080P 高码率", c.qualityValueLabel)
    }

    @Test
    fun pluginLayoutHasThreePagesReachedThroughNavRows() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertFalse(c.canShowSubtitleMoreFooter)
        // Page 0: 字幕, 音轨 (single → grey), 清晰度; row 3 is the 更多 nav row (not adjustable).
        assertEquals(0b0101, c.activeRowMask())

        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        // Page 1: 字号, 字幕位置, 背景, split nav row.
        assertEquals(0b0111, c.activeRowMask())
        click(c, (XrShared.PALETTE_ROW_X + XrShared.PALETTE_ROW_W - 100).toFloat(), rowY(3))
        assertEquals(2, c.subtitlePage)
        // Page 2: 偏移; 画面内高度 is grey while subtitles are below the screen.
        assertEquals(0b0001, c.activeRowMask())
        assertFalse(c.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 2, 2))
        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        click(c, 120f, rowY(3))
        assertEquals(0, c.subtitlePage)

        // Stick pages: 0 → 1 → 2, clamped at both ends.
        assertTrue(c.stepPage(-1).changed)
        assertTrue(c.stepPage(-1).changed)
        assertEquals(2, c.subtitlePage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(-1).hapticKind)
        c.stepPage(1)
        c.stepPage(1)
        assertEquals(0, c.subtitlePage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(1).hapticKind)
    }

    @Test
    fun moreRowIsInertWithSubtitlesOffButTheQualityRowStillWorks() {
        val c = pluginController(subtitleOn = false)
        c.setQualityOptions(mapped(), "1080p", "1080p")
        click(c, 300f, rowY(3))
        assertEquals(0, c.subtitlePage)
        assertFalse(c.stepPage(-1).changed)
        assertEquals("720p", c.stepRow(2, 1).qualityRequestId)
    }

    @Test
    fun subtitleRetryMovesToRowThreeInThePluginLayout() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.subtitleLoadFailed = true
        val h = c.hitTest((XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 10).toFloat(), rowY(3))
        assertTrue(h is PaletteHover.Row && h.index == 3 && h.onRetry)
        assertTrue(click(c, (XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 10).toFloat(), rowY(3)).subtitleRetryRequested)
        // The quality row is unaffected by a failed subtitle.
        assertEquals("720p", c.stepRow(2, 1).qualityRequestId)
    }

    @Test
    fun legacyLayoutIsUnchanged() {
        val c = PaletteController()
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:zh", "简体中文")),
            audios = listOf(PaletteAudioTrack("aud:0", "国语"), PaletteAudioTrack("aud:1", "英语")),
            defaultSubId = "sub:zh",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        assertFalse(c.qualityLayout)
        assertTrue(c.canShowSubtitleMoreFooter)
        assertEquals(0b1111, c.activeRowMask())
        // Row 2 is still 字号, not 清晰度.
        assertNull(c.stepRow(2, 1).qualityRequestId)
        assertTrue(c.hitTest(512f, 740f) is PaletteHover.SubtitleMoreFooter)
        click(c, 512f, 740f)
        assertEquals(1, c.subtitlePage)
        assertEquals(PaletteHover.Row(index = 3), c.hitTest(300f, rowY(3)))
        click(c, 300f, rowY(3))
        assertEquals(0, c.subtitlePage)
        c.stepPage(-1)
        assertEquals(1, c.subtitlePage)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(-1).hapticKind)
    }

    @Test
    fun renderHashFollowsQualityChangesOnly() {
        val c = pluginController()
        val a = LongArray(2)
        val b = LongArray(2)
        c.computeRenderHash(a)
        c.computeRenderHash(b)
        assertArrayEquals(a, b)

        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.computeRenderHash(b)
        assertNotEquals(a.toList(), b.toList())

        val before = b.copyOf()
        c.stepRow(2, -1)
        c.computeRenderHash(b)
        assertNotEquals(before.toList(), b.toList())

        // The legacy layout never mixes quality state in.
        val legacy = PaletteController()
        legacy.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        val l1 = LongArray(2)
        val l2 = LongArray(2)
        legacy.computeRenderHash(l1)
        legacy.setQualityOptions(mapped(), "1080p", "1080p")
        legacy.computeRenderHash(l2)
        assertArrayEquals(l1, l2)
    }

    // ---------------------------------------------------------------- strings

    @Test
    fun paletteDefaultsMatchTheShippedStrings() {
        val d = PaletteStrings()
        val pairs = listOf(
            R.string.vr_palette_row_quality to d.rowQuality,
            R.string.vr_palette_quality_single to d.qualitySingleReason,
            R.string.vr_palette_quality_none to d.qualityNoneReason,
            R.string.vr_palette_quality_loading to d.qualityLoadingReason,
            R.string.vr_palette_quality_default to d.qualityDefaultLabel,
            R.string.vr_palette_quality_switching to d.qualitySwitchingSuffix,
            R.string.vr_palette_quality_locked_fallback to d.qualityLockedFallback,
            R.string.vr_palette_sub_more_style to d.subtitleMoreStyle,
            R.string.vr_palette_sub_more_offset_depth to d.subtitleMoreOffsetDepth,
            R.string.vr_palette_sub_more_offset_height to d.subtitleMoreOffsetHeight,
            R.string.vr_toast_quality_switching to d.toastQualitySwitching,
            R.string.vr_toast_quality_switched to d.toastQualitySwitched,
            R.string.vr_toast_quality_failed to d.toastQualityFailed,
            R.string.vr_toast_quality_rolled_back to d.toastQualityRolledBack,
            R.string.vr_toast_quality_failed_generic to d.toastQualityFailedGeneric,
            R.string.vr_quality_not_offered_reason to d.qualityNotOfferedReason,
            R.string.vr_toast_quality_unavailable_now to d.toastQualityUnavailableNow,
        )
        for ((id, expected) in pairs) assertEquals(expected, XmlStringLookup.get(id))
        assertEquals("正在切换到 720P 流畅…", String.format(d.toastQualitySwitching, "720P 流畅"))
        assertEquals("没能切换到 720P 流畅，已回到 1080P 高码率", String.format(d.toastQualityRolledBack, "720P 流畅", "1080P 高码率"))
    }
}
