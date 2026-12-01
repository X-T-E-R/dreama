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
    fun longPluginTextIsCutAtSixtyFourCodePointsOnACharacterBoundary() {
        val max = PaletteQualityOption.MAX_TEXT_CODE_POINTS
        assertEquals(64, max)
        val long = "1080P 60帧 高码率 HDR10+ 杜比全景声 ".repeat(6).trim()
        val out = PaletteQualityOption.fromSource(listOf(QualityOption("x", long, locked = long)), fallback)
        for (text in listOf(out[0].label, out[0].lockedReason!!)) {
            assertEquals(max, text.codePointCount(0, text.length))
            assertTrue(text.endsWith("…"))
            assertTrue(long.startsWith(text.dropLast(1)))
        }
        // Exactly the limit stays whole; the renderer still ellipsizes to the stepper's width.
        val exact = "清".repeat(max)
        assertEquals(exact, PaletteQualityOption.cleanText(exact))

        // Never inside a character: astral code points stay whole …
        val emoji = PaletteQualityOption.cleanText("😀".repeat(70))
        assertEquals("😀".repeat(max - 1) + "…", emoji)
        // … and so do letters with combining marks (e + U+0301).
        val accents = PaletteQualityOption.cleanText("e\u0301".repeat(40))
        assertEquals("e\u0301".repeat((max - 1) / 2) + "…", accents)
    }

    @Test
    fun pluginTextLosesControlAndFormatCharactersAndBrokenSurrogates() {
        // Bidi override, bell, zero-width space, BOM, a lone surrogate.
        assertEquals("720P 流畅", PaletteQualityOption.cleanText("\u202E720P\u0007 流\u200B畅\uFEFF\uD800"))
        assertEquals("需要 大会员", PaletteQualityOption.cleanText("需要\r\n\u2028大会员\u0000"))
        assertEquals("", PaletteQualityOption.cleanText("\u202A\u202C\u0008"))
        // A label that is only control characters falls back to the id, which is cleaned too.
        val out = PaletteQualityOption.fromSource(listOf(QualityOption("hd\u202E", "\u200B\u0007")), fallback)
        assertEquals("hd\u202E", out[0].id)
        assertEquals("hd", out[0].label)
    }

    @Test
    fun everyFormatCharacterThatReordersOrHidesTextIsRemoved() {
        val hiding = listOf(0x061C, 0x180E, 0x200B, 0x200E, 0x200F, 0xFEFF, 0xE0001) +
            (0x202A..0x202E) + (0x2060..0x2064) + (0x2066..0x206F) + (0xFFF9..0xFFFB)
        for (cp in hiding) {
            val s = "A" + String(Character.toChars(cp)) + "B"
            assertEquals("U+%04X".format(cp), "AB", PaletteQualityOption.cleanText(s))
        }
        // The isolates a plugin could use to flip a label: LRI … PDI, RLI, FSI.
        assertEquals("1080P 高码率", PaletteQualityOption.cleanText("\u20661080P\u2069 \u2067高码率\u2068"))
    }

    @Test
    fun joinersAndCharactersNewerThanTheUnicodeTablesStay() {
        // ZWJ keeps an emoji sequence (woman technologist) one character.
        assertEquals("超清 \uD83D\uDC69\u200D\uD83D\uDCBB", PaletteQualityOption.cleanText("超清 \uD83D\uDC69\u200D\uD83D\uDCBB"))
        // ZWNJ is part of the spelling of Persian (and Indic) words.
        assertEquals("می\u200Cخواهم", PaletteQualityOption.cleanText("می\u200Cخواهم"))
        // A code point this JVM may not know yet (U+1FAE8, Unicode 15) is not dropped.
        val shaking = String(Character.toChars(0x1FAE8))
        assertEquals("4K $shaking", PaletteQualityOption.cleanText("4K $shaking"))
        // Soft hyphen and other harmless format characters are left to the font.
        assertEquals("Ultra\u00ADHD", PaletteQualityOption.cleanText("Ultra\u00ADHD"))
    }

    @Test
    fun onlyTheFirstThirtyTwoOptionsAreKeptInThePluginsOrder() {
        val many = (1..40).map { QualityOption("q$it", "Q$it") }
        val out = mapped(many)
        assertEquals(PaletteQualityOption.MAX_OPTIONS, out.size)
        assertEquals(32, out.size)
        assertEquals((1..32).map { "q$it" }, out.map { it.id })
        // Dropped blanks and repeats do not count against the limit.
        val withJunk = listOf(QualityOption("", "x"), QualityOption("q1", "dup")) + many
        assertEquals((1..32).map { "q$it" }, mapped(withJunk).map { it.id })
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
    fun steppingStopsAtTheEndsBrowsesLockedOptionsAndRequestsOnlyUnlockedOnes() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        assertEquals(1, s.shownIndex)
        assertFalse(s.atStart)
        assertFalse(s.atEnd)

        // ‹ lands on the locked 4K option: shown, nothing requested.
        assertEquals(PaletteQualityState.Step.Cursor, s.step(-1))
        assertEquals("4k-vip", s.shownOption?.id)
        assertNull(s.pendingId)
        assertEquals("1080p", s.targetId)
        assertTrue(s.atStart)

        // ‹ again: the first option is the end of the list, no wrap-around.
        val r = s.revision
        assertEquals(PaletteQualityState.Step.Limit, s.step(-1))
        assertEquals("4k-vip", s.shownOption?.id)
        assertEquals(r, s.revision)

        // › back to the playing 1080P only moves the cursor; › again asks for 720P.
        assertEquals(PaletteQualityState.Step.Cursor, s.step(1))
        assertEquals(-1, s.cursor)
        assertEquals(PaletteQualityState.Step.Request("720p"), s.step(1))
        assertEquals("720p", s.pendingId)
        assertTrue(s.isSwitching)
        assertTrue(s.shownIsPending)
        assertTrue(s.atEnd)
        assertEquals(PaletteQualityState.Step.Limit, s.step(1))
        assertEquals("720p", s.pendingId)

        // ‹ from the pending 720P back onto the playing 1080P cancels the switch.
        assertEquals(PaletteQualityState.Step.Request("1080p"), s.step(-1))
        assertNull(s.pendingId)
        assertFalse(s.isSwitching)
        assertEquals("1080p", s.shownOption?.id)
    }

    @Test
    fun aBigStepStopsAtTheEndInsteadOfWrapping() {
        val s = PaletteQualityState()
        s.set(mapped(), "1080p", "1080p")
        assertEquals(PaletteQualityState.Step.Request("720p"), s.step(5))
        assertEquals(PaletteQualityState.Step.Cursor, s.step(-5))
        assertEquals("4k-vip", s.shownOption?.id)
        // Stepping never changes the plugin's order.
        assertEquals(listOf("4k-vip", "1080p", "720p"), s.options.map { it.id })
        // Ends are only reported for a stepper.
        s.set(mapped(listOf(QualityOption("1080p", "1080P", selected = true))), "1080p", "1080p")
        assertFalse(s.atStart)
        assertFalse(s.atEnd)
    }

    @Test
    fun theSuffixTurnsFromSoonToSwitchingOnceThePlayerFetches() {
        val three = mapped(
            listOf(QualityOption("1080p", "1080P", selected = true), QualityOption("720p", "720P"), QualityOption("480p", "480P")),
        )
        val s = PaletteQualityState()
        s.set(three, "1080p", "1080p")
        s.step(1)
        assertTrue(s.shownIsPending)
        assertFalse(s.shownIsApplying)
        s.step(1) // the viewer moved on to 480P before 720P started
        assertEquals("480p", s.pendingId)
        // The player reports the older choice: ignored, the newer one is on its way.
        assertFalse(s.markApplying("720p"))
        assertFalse(s.shownIsApplying)
        assertTrue(s.markApplying("480p"))
        assertTrue(s.shownIsApplying)
        assertFalse(s.markApplying("480p"))
        assertFalse(s.markApplying("1080p")) // already playing
        // A swap landing for another request keeps the applying choice.
        s.settle("720p", "720p", null)
        assertEquals("480p", s.pendingId)
        assertTrue(s.shownIsApplying)
        s.settle("480p", "480p", null)
        assertNull(s.pendingId)
        assertNull(s.applyingId)

        // A choice made during a swap starts after it lands: it becomes the pending one.
        assertTrue(s.markApplying("1080p"))
        assertEquals("1080p", s.pendingId)
        assertTrue(s.shownIsApplying)
        // Stepping to a new choice drops 「切换中」 until the player starts that one.
        s.step(1)
        assertEquals("720p", s.pendingId)
        assertFalse(s.shownIsApplying)
    }

    @Test
    fun aFailedLoadMakesTheRowUnavailableUntilTheNextAnswer() {
        val s = PaletteQualityState()
        s.setUnavailable()
        assertEquals(QualityRowMode.UNAVAILABLE, s.mode)
        assertFalse(s.selectable)
        assertEquals(PaletteQualityState.Step.None, s.step(1))
        assertFalse(s.markApplying("720p"))
        s.set(mapped(), "1080p", "1080p")
        assertEquals(QualityRowMode.STEPPER, s.mode)
        s.setUnavailable()
        s.clear()
        assertEquals(QualityRowMode.LOADING, s.mode)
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
    fun rowIsLoadingUntilThePluginAnswersAndShowsSpecForZeroOrOne() {
        val c = pluginController()
        assertEquals("读取中…", c.qualityDisabledReason)
        assertEquals(0, c.activeRowMask() and 0b0001)
        c.setDecodedResolution(1920, 1080)
        c.setQualityOptions(emptyList(), null, null)
        assertEquals("1080P · 1920×1080", c.qualitySpecReadout)
        assertEquals(0, c.activeRowMask() and 0b0001)
        c.setQualityOptions(mapped(listOf(QualityOption("1080p", "1080P", selected = true))), "1080p", "1080p")
        assertEquals("1080P · 1920×1080", c.qualitySpecReadout)
        assertEquals(0, c.activeRowMask() and 0b0001)
        assertEquals(PaletteActionResult(), c.stepRow(0, 1))
        assertFalse(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertNull(c.qualityDisabledReason)
        assertEquals(0b0001, c.activeRowMask() and 0b0001)
    }

    @Test
    fun stepperShowsSelectionLockReasonAndPending() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertEquals("1080P 高码率", c.qualityValueLabel)
        assertNull(c.qualityValueSuffix)
        assertFalse(c.qualityRowPending)

        val onLocked = c.stepRow(0, -1)
        assertTrue(onLocked.changed)
        assertNull(onLocked.qualityRequestId)
        assertEquals("4K 超清", c.qualityValueLabel)
        assertEquals("需要会员", c.qualityValueSuffix)

        // The first option is the end: a limit buzz, nothing changes.
        val limit = c.stepRow(0, -1)
        assertFalse(limit.changed)
        assertNull(limit.qualityRequestId)
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, limit.hapticKind)
        assertEquals("4K 超清", c.qualityValueLabel)

        assertNull(c.stepRow(0, 1).qualityRequestId) // back on the playing 1080P
        val req = c.stepRow(0, 1)
        assertEquals("720p", req.qualityRequestId)
        assertTrue(req.clickSound)
        assertEquals("720P 流畅", c.qualityValueLabel)
        // Waiting out the settle delay, then fetching.
        assertEquals("即将切换", c.qualityValueSuffix)
        assertTrue(c.qualityRowPending)
        c.onQualityApplying("720p")
        assertEquals("切换中", c.qualityValueSuffix)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))

        c.onQualitySettled("720p", "720p", null)
        assertEquals("720P 流畅", c.qualityValueLabel)
        assertNull(c.qualityValueSuffix)
        assertFalse(c.qualityRowPending)

        val reset = c.resetRow(0)
        assertEquals("1080p", reset.qualityRequestId)
    }

    @Test
    fun theErrorStripOpensTheQualityRowOnPageZero() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.stepRow(0, -1) // browsing the locked 4K
        assertEquals("4K 超清", c.qualityValueLabel)
        assertTrue(c.showQualityRow().changed)
        // The stepper starts on the playing quality.
        assertEquals("1080P 高码率", c.qualityValueLabel)

        c.selectTab(XrShared.PALETTE_TAB_DANMAKU)
        assertTrue(c.showQualityRow().changed)
        assertEquals(XrShared.PALETTE_TAB_SUBTITLE, c.activeTab)
        assertEquals(0, c.subtitlePage)
        assertEquals(0, c.danmakuPage)
        assertTrue(c.isRowAdjustable(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))

        c.stepPage(-1)
        assertTrue(c.showQualityRow().changed)
        assertEquals(0, c.subtitlePage)

        // Local playback also opens unified 画质音字 Page 0 (decoded spec + volume + speed/loop).
        val local = PaletteController()
        local.selectTab(XrShared.PALETTE_TAB_3D)
        assertTrue(local.showQualityRow().changed)
        assertEquals(XrShared.PALETTE_TAB_SUBTITLE, local.activeTab)
        assertEquals(0, local.subtitlePage)
    }

    @Test
    fun aFailedLoadGreysTheRowWithItsReason() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.setQualityUnavailable()
        assertEquals("现在不能切换清晰度", c.qualityDisabledReason)
        assertEquals(0, c.activeRowMask() and 0b0001)
        assertEquals(PaletteActionResult(), c.stepRow(0, 1))
        c.clearQualityOptions()
        assertEquals("读取中…", c.qualityDisabledReason)
    }

    @Test
    fun pointerClicksStepAndResetTheQualityRow() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertEquals("720p", click(c, stepperRightX, rowY(0)).qualityRequestId)
        // › on the last option: stays on 720P (no wrap to the locked 4K).
        assertNull(click(c, stepperRightX, rowY(0)).qualityRequestId)
        assertEquals("720P 流畅", c.qualityValueLabel)
        assertEquals("720p", c.quality.pendingId)
        // Stick step on the hovered row, back onto the playing 1080P: cancels 720P.
        assertEquals("1080p", hover(c, stepperLeftX + 200, rowY(0), rowStep = -1).qualityRequestId)
        assertNull(c.quality.pendingId)
        assertNull(click(c, stepperLeftX, rowY(0)).qualityRequestId) // locked 4K
        assertEquals("4K 超清", c.qualityValueLabel)
        assertNull(click(c, stepperLeftX, rowY(0)).qualityRequestId) // first option: stays
        assertEquals("4K 超清", c.qualityValueLabel)
        assertNull(click(c, stepperRightX, rowY(0)).qualityRequestId) // back on 1080P
        assertEquals("720p", click(c, stepperRightX, rowY(0)).qualityRequestId)
        c.onQualitySettled("720p", "720p", null)
        assertTrue(c.isRowResetVisible(XrShared.PALETTE_TAB_SUBTITLE, 0, 0))
        assertEquals("1080p", click(c, resetX, rowY(0)).qualityRequestId)
    }

    @Test
    fun cursorOnALockedOptionIsDroppedOnCloseTabChangeAndPageChange() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.stepRow(0, -1)
        assertEquals("4K 超清", c.qualityValueLabel)
        c.processFrameInput(false, false, false, false, 0f, 0f, 0, 0, false, 0, 0)
        assertEquals("1080P 高码率", c.qualityValueLabel)

        c.stepRow(0, -1)
        c.selectTab(XrShared.PALETTE_TAB_3D)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        assertEquals("1080P 高码率", c.qualityValueLabel)

        c.stepRow(0, -1)
        c.stepPage(-1)
        c.stepPage(1)
        assertEquals("1080P 高码率", c.qualityValueLabel)
    }

    @Test
    fun unifiedLayoutHasPagesReachedThroughNavRows() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertFalse(c.canShowSubtitleMoreFooter)
        // Page 0: 清晰度 (stepper), 播放音量 (slider), 倍速循环 (chips); row 3 is 音轨与字幕 nav.
        assertEquals(0b0111, c.activeRowMask())

        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        // Page 1: 字幕, 音轨 (single -> readout), 字号; row 3 is split nav.
        assertEquals(0b0101, c.activeRowMask())
        click(c, (XrShared.PALETTE_ROW_X + XrShared.PALETTE_ROW_W - 100).toFloat(), rowY(3))
        assertEquals(2, c.subtitlePage)
        // Page 2: 字幕位置, 背景, 偏移.
        assertEquals(0b0111, c.activeRowMask())
        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        click(c, 120f, rowY(3))
        assertEquals(0, c.subtitlePage)

        // Stick pages: 0 → 1 → 2 (when BELOW), clamped at both ends.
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
    fun tracksPageIsAlwaysReachableWithSubtitlesOffAndQualityRowWorks() {
        val c = pluginController(subtitleOn = false)
        c.setQualityOptions(mapped(), "1080p", "1080p")
        assertEquals("720p", c.stepRow(0, 1).qualityRequestId)
        // Page 0 -> Page 1 (音轨与字幕) is always reachable even when subtitles are off
        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        // Page 2 (style) is gated until a subtitle track is turned on
        assertEquals(XrShared.PALETTE_HAPTIC_LIMIT, c.stepPage(-1).hapticKind)
        // F2 regression: when subtitles are off, the entire full-width `‹ 返回画质` button
        // (including its right half) MUST return to Page 0 instead of being a dead zone!
        val rightHalfX = (XrShared.PALETTE_ROW_X + XrShared.PALETTE_ROW_W - 120).toFloat()
        val hoverRight = c.hitTest(rightHalfX, rowY(3))
        assertTrue(hoverRight is PaletteHover.Row && hoverRight.index == 3 && hoverRight.splitSide == -1)
        click(c, rightHalfX, rowY(3))
        assertEquals(0, c.subtitlePage)
    }

    @Test
    fun subtitleRetryLivesOnPageOneRowTwoInUnifiedLayout() {
        val c = pluginController()
        c.setQualityOptions(mapped(), "1080p", "1080p")
        c.subtitleLoadFailed = true
        // Quality row on Page 0 is unaffected by a failed subtitle.
        assertEquals("720p", c.stepRow(0, 1).qualityRequestId)
        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        val h = c.hitTest((XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 10).toFloat(), rowY(2))
        assertTrue(h is PaletteHover.Row && h.index == 2 && h.onRetry)
        assertTrue(click(c, (XrShared.PALETTE_ROW_X + PaletteController.RETRY_BTN_LOCAL_X + 10).toFloat(), rowY(2)).subtitleRetryRequested)
    }

    @Test
    fun localPlaybackSharesUnifiedQualityVolumeSpeedLoopLayout() {
        val c = PaletteController()
        c.setDecodedResolution(3840, 2160)
        c.selectTab(XrShared.PALETTE_TAB_SUBTITLE)
        c.setTracks(
            subtitles = listOf(PaletteSubtitleTrack("sub:zh", "简体中文")),
            audios = listOf(PaletteAudioTrack("aud:0", "国语"), PaletteAudioTrack("aud:1", "英语")),
            defaultSubId = "sub:zh",
            defaultAudId = "aud:0",
            forceResetDefaults = true,
        )
        assertFalse(c.qualityLayout)
        assertEquals("4K · 3840×2160", c.qualitySpecReadout)
        // Page 0: Row 0 spec readout (non-stepper), Row 1 volume slider, Row 2 speed+loop chips.
        assertEquals(0b0110, c.activeRowMask())
        assertTrue(c.stepRow(1, 2).volumeChanged)
        assertEquals(70, c.volumePct)
        assertTrue(c.selectChip(2, 2).playbackSpeedChanged)
        assertEquals(1.25f, c.playbackSpeed, 0.01f)
        assertTrue(c.selectChip(2, 5).singleLoopChanged)
        assertTrue(c.singleLoop)
        click(c, 300f, rowY(3))
        assertEquals(1, c.subtitlePage)
        assertEquals(0b0111, c.activeRowMask())
    }

    @Test
    fun renderHashFollowsQualityVolumeAndSpeedChanges() {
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
        c.stepRow(0, -1)
        c.computeRenderHash(b)
        assertNotEquals(before.toList(), b.toList())

        val volBefore = b.copyOf()
        c.setVolumePct(85)
        c.computeRenderHash(b)
        assertNotEquals(volBefore.toList(), b.toList())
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
            R.string.vr_palette_quality_pending to d.qualityPendingSuffix,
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
