package com.limelight.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransportBarLayoutAndHitTest {

    @Test
    fun permanentBackAndAllButtonsHaveNonOverlappingExactHitBoxes() {
        val backCx = (TransportBar.BACK_X0 + TransportBar.BACK_X1) * 0.5f
        val singlePlayCx = (TransportBar.PLAY_SINGLE_X0 + TransportBar.PLAY_SINGLE_X1) * 0.5f
        val epPrevCx = (TransportBar.EP_PREV_X0 + TransportBar.EP_PREV_X1) * 0.5f
        val epPlayCx = (TransportBar.EP_PLAY_X0 + TransportBar.EP_PLAY_X1) * 0.5f
        val epNextCx = (TransportBar.EP_NEXT_X0 + TransportBar.EP_NEXT_X1) * 0.5f
        val adjustCx = TransportBar.TEX_W - 106f
        val danmakuCx = (TransportBar.danmakuX0(true) + TransportBar.danmakuX1(true)) * 0.5f
        val speedCx = (TransportBar.speedX0(true, true) + TransportBar.speedX1(true, true)) * 0.5f
        val qualityCx = (TransportBar.qualityX0(true, true, true) + TransportBar.qualityX1(true, true, true)) * 0.5f

        // 1. Permanent [<] Back button hits cleanly and never overlaps Play/Prev
        assertTrue(TransportBar.onBackButton(backCx))
        assertFalse(TransportBar.onPlayPauseButton(backCx, false))
        assertFalse(TransportBar.onPlayPauseButton(backCx, true))
        assertFalse(TransportBar.onPrevEpisodeButton(backCx, true))
        assertFalse(TransportBar.onBackButton(Float.NaN))

        // 2. Single-episode Play/Pause sits right of [<]
        assertTrue(TransportBar.onPlayPauseButton(singlePlayCx, false))
        assertFalse(TransportBar.onBackButton(singlePlayCx))

        // 3. Multi-episode [|<] [Play/Pause] [>|] are mutually exclusive right of [<]
        assertTrue(TransportBar.onPrevEpisodeButton(epPrevCx, true))
        assertFalse(TransportBar.onPlayPauseButton(epPrevCx, true))
        assertFalse(TransportBar.onNextEpisodeButton(epPrevCx, true))

        assertTrue(TransportBar.onPlayPauseButton(epPlayCx, true))
        assertFalse(TransportBar.onPrevEpisodeButton(epPlayCx, true))
        assertFalse(TransportBar.onNextEpisodeButton(epPlayCx, true))

        assertTrue(TransportBar.onNextEpisodeButton(epNextCx, true))
        assertFalse(TransportBar.onPlayPauseButton(epNextCx, true))
        assertFalse(TransportBar.onPrevEpisodeButton(epNextCx, true))

        // 4. Right side: [Speed] [Danmaku] [Adjust] are strictly ordered and non-overlapping
        assertTrue(TransportBar.onAdjustButton(adjustCx, true))
        assertFalse(TransportBar.onDanmakuButton(adjustCx, true, true))
        assertFalse(TransportBar.onSpeedButton(adjustCx, true, true, true))

        assertTrue(TransportBar.onDanmakuButton(danmakuCx, true, true))
        assertFalse(TransportBar.onAdjustButton(danmakuCx, true))
        assertFalse(TransportBar.onSpeedButton(danmakuCx, true, true, true))

        assertTrue(TransportBar.onSpeedButton(speedCx, true, true, true))
        assertFalse(TransportBar.onDanmakuButton(speedCx, true, true))
        assertFalse(TransportBar.onAdjustButton(speedCx, true))
        assertFalse(TransportBar.onQualityButton(speedCx, true, true, true, true))

        assertTrue(TransportBar.onQualityButton(qualityCx, true, true, true, true))
        assertFalse(TransportBar.onSpeedButton(qualityCx, true, true, true))
        assertFalse(TransportBar.onDanmakuButton(qualityCx, true, true))
        assertFalse(TransportBar.onAdjustButton(qualityCx, true))

        // 5. Track stays roomy even in busiest state (Back + 3 Ep + Quality + Speed + Danmaku + Adjust)
        val tStart = TransportBar.trackStart(true)
        val tEnd = TransportBar.trackEnd(true, true, true)
        assertTrue("Track width must remain roomy even with all pills visible (was ${tEnd - tStart})", tEnd - tStart >= 440f)
        val tEndWithQuality = TransportBar.trackEnd(true, true, true, true)
        assertTrue("Track width with quality capsule must remain >= 360px (was ${tEndWithQuality - tStart})", tEndWithQuality - tStart >= 360f)
        assertEquals(0.5f, TransportBar.trackFraction((tStart + tEndWithQuality) * 0.5f, true, true, true, true, true), 0.01f)
        assertTrue(TransportBar.trackFraction(backCx, true, true, true, true, true).isNaN())
        assertTrue(TransportBar.trackFraction(qualityCx, true, true, true, true, true).isNaN())
        assertTrue(TransportBar.trackFraction(adjustCx, true, true, true, true, true).isNaN())

        // 6. Per-eye resolution badge & plugin quality label compacting (Full-SBS / Full-OU aware)
        assertEquals("4K", TransportBar.formatResolutionBadge(3840, 2160, StereoSourceFormat.AUTO))
        assertEquals("1080P", TransportBar.formatResolutionBadge(3840, 1080, StereoSourceFormat.SBS))
        assertEquals("1080P · 1920×1080", TransportBar.formatResolutionSpec(3840, 1080, StereoSourceFormat.SBS))
        assertEquals("1080P", TransportBar.formatResolutionBadge(1920, 2160, StereoSourceFormat.OU))
        assertEquals("720P", TransportBar.formatResolutionBadge(1280, 720, StereoSourceFormat.AUTO))
        assertEquals("原画", TransportBar.compactQualityLabel("原画直连"))
        assertEquals("1080P60", TransportBar.compactQualityLabel("1080P60 高帧率"))
        assertEquals("720P", TransportBar.compactQualityLabel("720P (4 Mbps)"))
        assertEquals("切换中", TransportBar.compactQualityLabel("切换中"))
    }

    @Test
    fun drawRendersAllVisualStatesWithinFixedTextureBudget() {
        val bar = TransportBar(1920, 1080)
        try {
            val expectedBytes = TransportBar.TEX_W * TransportBar.TEX_H * 4
            // Paused with title + back hot + all pills
            val b1 = bar.draw(
                false, 540_000, 1_440_000, Float.NaN, false,
                "宇宙洗衣店 Cosmos Laundromat · S01E06",
                "调整", "弹",
                true, true, true, false, false, false,
                true, true, true, false, false,
                true, "1.5x", true, false, true,
            )
            assertEquals(expectedBytes, b1!!.remaining())

            // Playing with hover bubble + single episode + permanent quality capsule
            val b2 = bar.draw(
                true, 540_000, 1_440_000, 0.58f, false,
                "辛特尔 Sintel",
                "调整", "弹",
                true, false, false, true, true, false,
                false, false, false, false, false,
                true, "1.0x", false, false, false,
                true, "1080P60", false, true,
            )
            assertEquals(expectedBytes, b2!!.remaining())
        } finally {
            bar.release()
        }
    }
}
