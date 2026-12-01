package com.limelight.local.playback

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.limelight.binding.video.XrRenderer
import com.limelight.headset.QuestPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackWorkflowControllersTest {

    @Test
    fun episodeQueueUsesRepeatOffPrebuffersOnceAndRespectsSkipOnceIntro() {
        val q = EpisodeQueueController(
            initialItems = listOf(
                PlaybackQueueItem(
                    id = "ep1", title = "Episode 1", uri = "http://nas/ep1.mkv",
                    introStartMs = 10_000L, introEndMs = 95_000L, outroStartMs = 1_300_000L,
                ),
                PlaybackQueueItem(
                    id = "ep2", title = "Episode 2", uri = "http://nas/ep2.mkv",
                ),
            ),
            initialIndex = 0,
            autoSkipIntro = true,
        )

        assertEquals(Player.REPEAT_MODE_OFF, q.recommendedRepeatMode(false))
        assertEquals(Player.REPEAT_MODE_OFF, q.recommendedRepeatMode(true))
        assertTrue(q.hasNext)
        assertFalse(q.hasPrevious)

        // Near-end resume guard restarts from 0 instead of skipping immediately
        assertEquals(0L, q.resolveStartPositionMs(1_397_000L, 1_400_000L))
        assertEquals(600_000L, q.resolveStartPositionMs(600_000L, 1_400_000L))

        // Auto-skip intro fires ONCE, records undo target, and will NOT infinite-loop if user seeks back
        val ev1 = q.evaluateIntroMarker(12_000L)
        assertTrue(ev1 is IntroSkipEvent.AutoSkipped)
        assertEquals(95_000L, (ev1 as IntroSkipEvent.AutoSkipped).toMs)
        assertEquals(12_000L, q.consumeUndoIntroPositionMs())
        assertEquals(IntroSkipEvent.None, q.evaluateIntroMarker(15_000L))

        // Tail pre-buffer triggers once near end / outro
        assertNull(q.pollPrebufferNext(500_000L, 1_400_000L))
        val prebuf = q.pollPrebufferNext(1_315_000L, 1_400_000L)
        assertNotNull(prebuf)
        assertEquals("ep2", prebuf!!.id)
        assertNull(q.pollPrebufferNext(1_350_000L, 1_400_000L))

        // Advance to next episode
        val next = q.advanceToNext()
        assertNotNull(next)
        assertEquals("ep2", next!!.id)
        assertFalse(q.hasNext)
        assertTrue(q.hasPrevious)
    }

    @Test
    fun speedControllerSupportsPresetsAndTemporary2xHoldBoost() {
        val ctrl = PlaybackSpeedController(1.0f)
        assertEquals(1.0f, ctrl.activeSpeed, 0.001f)
        assertEquals(1.25f, ctrl.stepPreset(+1), 0.001f)
        assertEquals("1.25x", ctrl.formatLabel())

        // Hold boost jumps to 2.0x and restores exact pre-hold 1.25x on release
        assertEquals(2.0f, ctrl.beginHoldBoost(), 0.001f)
        assertTrue(ctrl.isHoldBoostActive)
        assertEquals(2.0f, ctrl.beginHoldBoost(), 0.001f) // idempotent
        assertEquals(1.25f, ctrl.endHoldBoost(), 0.001f)
        assertFalse(ctrl.isHoldBoostActive)

        // Quick preset cycling for VR TransportBar speed pill: 1.0 -> 1.25 -> 1.5 -> 2.0 -> 1.0
        val quick = PlaybackSpeedController(1.0f)
        assertEquals(1.25f, quick.cycleQuickPreset(), 0.001f)
        assertEquals(1.5f, quick.cycleQuickPreset(), 0.001f)
        assertEquals(2.0f, quick.cycleQuickPreset(), 0.001f)
        assertEquals(1.0f, quick.cycleQuickPreset(), 0.001f)
        quick.setSpeed(0.75f)
        assertEquals(1.0f, quick.cycleQuickPreset(), 0.001f)
    }

    @Test
    fun keepAliveHoldsSleepGraceAndFlushes15sHeartbeat() {
        var now = 1_000_000L
        val keep = SessionKeepAliveController(graceDurationMs = 120_000L, clockMs = { now })

        // First tick seeds heartbeat baseline, 15s later triggers flush
        assertFalse(keep.shouldFlushWatchHeartbeat(true))
        now += 10_000L
        assertFalse(keep.shouldFlushWatchHeartbeat(true))
        now += 5_000L
        assertTrue(keep.shouldFlushWatchHeartbeat(true))
        assertFalse(keep.shouldFlushWatchHeartbeat(false))

        // Sleep grace holds session alive for 120s instead of finishing immediately
        assertEquals(120_000L, keep.onActivityStopped(currentlyPlaying = true))
        assertTrue(keep.inSleepGrace)
        now += 60_000L
        assertFalse(keep.isSleepGraceExpired())
        now += 60_000L
        assertTrue(keep.isSleepGraceExpired())

        // Resuming cancels grace cleanly
        assertTrue(keep.onActivityResumed())
        assertFalse(keep.inSleepGrace)
        assertFalse(keep.isSleepGraceExpired())
    }

    @Test
    fun detectsHdr10PqHlgAndSdrTransferCurves() {
        val pqFormat = Format.Builder()
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
            .build()
        val hlgFormat = Format.Builder()
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_HLG).build())
            .build()
        val sdrFormat = Format.Builder()
            .setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_SDR).build())
            .build()

        assertEquals(XrRenderer.VIDEO_TRANSFER_PQ, HdrFormatDetector.detectTransfer(pqFormat))
        assertEquals(XrRenderer.VIDEO_TRANSFER_HLG, HdrFormatDetector.detectTransfer(hlgFormat))
        assertEquals(XrRenderer.VIDEO_TRANSFER_SDR, HdrFormatDetector.detectTransfer(sdrFormat))
        assertEquals(XrRenderer.VIDEO_TRANSFER_SDR, HdrFormatDetector.detectTransfer(null))
    }

    @Test
    fun vrLaunchHelperAddsQuestVrCategoryAndNewTaskFlag() {
        val questIntent = VrLaunchHelper.applyVrLaunchFlags(Intent(), isQuestHeadset = true)
        assertTrue(questIntent.hasCategory(QuestPlatform.VR_INTENT_CATEGORY))
        assertTrue((questIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)

        val nonQuestIntent = VrLaunchHelper.applyVrLaunchFlags(Intent(), isQuestHeadset = false)
        assertFalse(nonQuestIntent.hasCategory(QuestPlatform.VR_INTENT_CATEGORY))
        assertTrue((nonQuestIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
    }
}
