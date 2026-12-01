package com.limelight.local

import android.content.Context
import android.content.Intent
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.test.core.app.ApplicationProvider
import com.limelight.R
import com.limelight.local.media.PlaybackInfo
import com.limelight.local.media.SourceKind
import com.limelight.local.plugin.NetworkPolicy
import com.limelight.local.plugin.PlaybackMediaSourceFactory
import com.limelight.local.plugin.PlaybackSessionController
import com.limelight.local.plugin.PluginPermissions
import com.limelight.local.remote.RemoteStereoClient
import com.limelight.local.remote.RemoteStereoDiscovery
import com.limelight.local.stream.MapPrefsStore
import com.limelight.preferences.PreferenceConfiguration
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verification suite for player HUD visibility, bilateral queue validation,
 * bounded mid-playback recovery, offload stereo transitions, and RemoteStereoClient.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerHudAndRecoveryTest {

    // =========================================================================
    // 1. HUD Visibility State Machine
    // =========================================================================

    @Test
    fun flatBarDebutHidesAtExact1400MsAndUpperTremorNeverWakes() {
        var now = 10_000L
        val ctrl = TransportVisibilityController(clockMs = { now })

        // Startup debut visible for exactly 1400ms
        ctrl.onStartupDebut(now)
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        assertEquals(1400L, ctrl.nextExpiryDelayMs(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        now += 1399L
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        now += 1L // exact 1400ms
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Hand tremor / pointer movement in upper 78% (v < 0.78f) MUST NOT wake bar
        for (i in 1..20) {
            now += 16L
            ctrl.onFlatPointerMove(0.45f + i * 0.01f, 0.50f + (i % 3) * 0.02f, onBarHotZone = false, nowMs = now)
            assertFalse("Upper canvas tremor must never wake hidden bar",
                ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        }

        // Entering bottom discovery band (v >= 0.78f) wakes for 1400ms
        now += 50L
        ctrl.onFlatPointerMove(0.50f, 0.80f, onBarHotZone = false, nowMs = now)
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        assertEquals(1400L, ctrl.nextExpiryDelayMs(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Moving across mid-canvas while TIMED does NOT extend the 1400ms deadline
        now += 700L
        ctrl.onFlatPointerMove(0.55f, 0.40f, onBarHotZone = false, nowMs = now)
        assertEquals(700L, ctrl.nextExpiryDelayMs(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        now += 700L
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
    }

    @Test
    fun hoverAndScrubHoldOpenAndExitOrPointerLeaveHidesAfter1200Ms() {
        var now = 20_000L
        val ctrl = TransportVisibilityController(clockMs = { now })

        // Hovering actual bar hot zone keeps bar alive indefinitely
        ctrl.onFlatPointerMove(0.50f, 0.92f, onBarHotZone = true, nowMs = now)
        now += 10_000L
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Ray leaves screen (!IN_HIT -> onFlatPointerLeave) -> invalidates cached UV, hides after 1200ms
        ctrl.onFlatPointerLeave(now)
        assertFalse(ctrl.isPointerOnBar())
        assertEquals(1200L, ctrl.nextExpiryDelayMs(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        now += 1199L
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        now += 1L
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Scrubbing holds bar open; releasing off-bar hides after 1200ms
        ctrl.onBarScrubStart(now)
        now += 5_000L
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        ctrl.onBarScrubEnd(stillOnBarHotZone = false, nowMs = now)
        assertEquals(1200L, ctrl.nextExpiryDelayMs(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        now += 1200L
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
    }

    @Test
    fun blankTapDismissesImmediatelyWithoutBounceBackAndRespectsPausedDismissal() {
        var now = 30_000L
        val ctrl = TransportVisibilityController(clockMs = { now })

        // Hidden -> blank tap wakes bar for 1400ms
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.WAKE_BAR,
            ctrl.onBlankCanvasShortTap(immersiveDock = false, isUserPaused = false, isErrored = false, nowMs = now),
        )
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Visible -> blank tap hides immediately (0ms) and suppresses bounce-back at same resting UV
        now += 200L
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.HIDE_BAR,
            ctrl.onBlankCanvasShortTap(immersiveDock = false, isUserPaused = false, isErrored = false, nowMs = now),
        )
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Resting in bottom band next frame MUST NOT bounce bar back open
        now += 16L
        ctrl.onFlatPointerMove(0.50f, 0.80f, onBarHotZone = false, nowMs = now)
        assertFalse("Staying at dismiss spot must not re-wake next frame",
            ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Leaving bottom band and re-entering re-arms discovery
        now += 30L
        ctrl.onFlatPointerMove(0.50f, 0.50f, onBarHotZone = false, nowMs = now)
        assertFalse(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
        now += 30L
        ctrl.onFlatPointerMove(0.50f, 0.82f, onBarHotZone = false, nowMs = now)
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))

        // User-paused shows bar by default, but explicit blank-tap dismiss keeps it hidden even while paused!
        assertTrue(ctrl.isBarVisible(now, isUserPaused = true, isErrored = false, isSuppressed = false, immersiveDock = false))
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.HIDE_BAR,
            ctrl.onBlankCanvasShortTap(immersiveDock = false, isUserPaused = true, isErrored = false, nowMs = now),
        )
        assertFalse("Explicitly dismissed paused bar must stay hidden",
            ctrl.isBarVisible(now, isUserPaused = true, isErrored = false, isSuppressed = false, immersiveDock = false))

        // Explicit wake (e.g. phone WakeHud) is idempotent and clears pause dismissal
        ctrl.onExplicitWake(immersiveDock = false, nowMs = now)
        assertTrue(ctrl.isBarVisible(now, isUserPaused = true, isErrored = false, isSuppressed = false, immersiveDock = false))
        ctrl.onExplicitWake(immersiveDock = false, nowMs = now + 100L)
        assertTrue("WakeHud must be idempotent, never toggle off",
            ctrl.isBarVisible(now + 100L, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
    }

    @Test
    fun explicitPanelNeverAutoClosesWhileImmersiveTempDockAutoFoldsAndFallbackBarWakesWithoutV() {
        var now = 40_000L
        val ctrl = TransportVisibilityController(clockMs = { now })

        // Explicitly opened settings panel must NEVER auto-fold after 1.4s
        ctrl.onExplicitPanelOpened()
        now += 10_000L
        assertFalse(ctrl.shouldAutoFoldTempDock(now, isErrored = false))
        ctrl.onPanelClosed(now)

        // Immersive temporary Dock summon auto-folds at 1400ms if unused
        ctrl.onExplicitWake(immersiveDock = true, nowMs = now)
        assertTrue(ctrl.isTempDockActive())
        assertFalse(ctrl.shouldAutoFoldTempDock(now + 1399L, isErrored = false))
        assertTrue(ctrl.shouldAutoFoldTempDock(now + 1400L, isErrored = false))
        assertFalse(ctrl.isTempDockActive())

        // Hovering Dock holds it open, leaving Dock folds after 1200ms
        now += 2_000L
        ctrl.onExplicitWake(immersiveDock = true, nowMs = now)
        ctrl.onDockPointerState(hoveredOnDockOrPalette = true, scrubbingDock = false, nowMs = now + 200L)
        now += 8_000L
        assertFalse(ctrl.shouldAutoFoldTempDock(now, isErrored = false))
        ctrl.onDockPointerState(hoveredOnDockOrPalette = false, scrubbingDock = false, nowMs = now)
        assertFalse(ctrl.shouldAutoFoldTempDock(now + 1199L, isErrored = false))
        assertTrue(ctrl.shouldAutoFoldTempDock(now + 1200L, isErrored = false))

        // Blank tap while temp Dock is visible immediately returns FOLD_TEMP_DOCK
        now += 2_000L
        ctrl.onExplicitWake(immersiveDock = true, nowMs = now)
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.FOLD_TEMP_DOCK,
            ctrl.onBlankCanvasShortTap(immersiveDock = true, isUserPaused = false, isErrored = false, nowMs = now + 100L),
        )

        // Interacting with settings controls promotes temp Dock to explicit settings panel (no auto-fold)
        ctrl.onExplicitWake(immersiveDock = true, nowMs = now)
        ctrl.onPanelSettingsInteracted()
        assertFalse(ctrl.shouldAutoFoldTempDock(now + 10_000L, isErrored = false))
        ctrl.onPanelClosed(now + 10_000L)

        // dockSwapchainFailed fallback Bar (immersiveDock = false) wakes via explicit wake with NO v >= 0.78f needed
        ctrl.onExplicitWake(immersiveDock = false, nowMs = now)
        assertTrue(ctrl.isBarVisible(now, isUserPaused = false, isErrored = false, isSuppressed = false, immersiveDock = false))
    }

    // =========================================================================
    // 2. Bilateral Queue Validation (25 §3 row 6)
    // =========================================================================

    @Test
    fun pluginQueueRecomputesCorruptedRawIndexAndDegradesWhenItemMissing() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val intent = PluginPlayerLaunch.createIntent(
            context = ctx,
            instanceId = "inst-demo",
            sourceId = "plugin:inst-demo",
            itemId = "ep-03",
            title = "第 3 集",
            siblingQueue = listOf(
                "ep-01" to "第 1 集",
                "ep-02" to "第 2 集",
                "ep-03" to "第 3 集",
                "ep-02" to "重复第 2 集", // duplicate must be dropped
            ),
        )
        // Simulate caller corrupting EXTRA_QUEUE_INDEX to 0 (pointing to ep-01 instead of ep-03)
        intent.putExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, 0)
        val parsed = PluginPlayerLaunch.parseIntent(intent)!!
        assertEquals(3, parsed.siblingQueue.size)
        assertEquals("ep-03", parsed.itemId)
        assertEquals("Corrupted rawIdx=0 must be ignored when queue[0] != itemId", 2, parsed.queueIndex)
        assertEquals("ep-03", parsed.siblingQueue[parsed.queueIndex].first)

        // When siblingQueue does NOT contain current itemId, degrade to 1-element queue (never index 0!)
        val missingIntent = PluginPlayerLaunch.createIntent(
            context = ctx,
            instanceId = "inst-demo",
            sourceId = "plugin:inst-demo",
            itemId = "ep-99",
            title = "特别篇 99",
            siblingQueue = listOf("ep-01" to "第 1 集", "ep-02" to "第 2 集"),
        )
        assertNull(missingIntent.getStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_IDS))
        val parsedMissing = PluginPlayerLaunch.parseIntent(missingIntent)!!
        assertTrue(parsedMissing.siblingQueue.isEmpty())
        assertEquals(0, parsedMissing.queueIndex)

        // Even if raw Intent extras directly carry a queue missing itemId, parseIntent degrades cleanly
        val tampered = Intent(ctx, LocalPlayerXR::class.java)
            .putExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID, "inst-1")
            .putExtra(LocalPlayerXR.EXTRA_ITEM_ID, "ep-99")
            .putStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_IDS, arrayListOf("ep-01", "ep-02"))
            .putStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_TITLES, arrayListOf("一", "二"))
            .putExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, 0)
        val parsedTampered = PluginPlayerLaunch.parseIntent(tampered)!!
        assertTrue(parsedTampered.siblingQueue.isEmpty())
        assertEquals(0, parsedTampered.queueIndex)
    }

    @Test
    fun directQueueValidatorRecomputesIndexAfterBlankCompressionAndDegradesOnMiss() {
        val validated = PlaybackQueueValidator.validateDirectQueue(
            primaryUri = "http://nas/ep3.mkv",
            primaryItemId = "id-3",
            primaryTitle = "Episode 3",
            rawUris = listOf("http://nas/ep1.mkv", "", "http://nas/ep2.mkv", "http://nas/ep3.mkv"),
            rawTitles = listOf("Ep1", "Broken", "Ep2", "Ep3"),
            rawIds = listOf("id-1", "", "id-2", "id-3"),
            rawIdx = 0, // stale/wrong rawIdx pointing to ep1
        )
        assertEquals(3, validated.items.size)
        assertEquals(2, validated.index)
        assertEquals("http://nas/ep3.mkv", validated.items[validated.index].uri)

        // Missing primary URI -> degrades to 1-element queue containing ONLY the current item
        val degraded = PlaybackQueueValidator.validateDirectQueue(
            primaryUri = "smb://nas/movies/sintel.mkv",
            primaryItemId = "sintel",
            primaryTitle = "Sintel",
            rawUris = listOf("smb://nas/movies/other1.mkv", "smb://nas/movies/other2.mkv"),
            rawTitles = listOf("Other1", "Other2"),
            rawIds = listOf("o1", "o2"),
            rawIdx = 0,
        )
        assertEquals(1, degraded.items.size)
        assertEquals(0, degraded.index)
        assertEquals("sintel", degraded.items[0].id)
        assertEquals("smb://nas/movies/sintel.mkv", degraded.items[0].uri)
    }

    // =========================================================================
    // 3. Mid-Playback Recovery, Circuit Breaker & Honest Error Copy (25 §4)
    // =========================================================================

    @Test
    fun startupFailureWithHistoryResumeNeverRunsMidPlaybackRecovery() {
        var now = 1_000L
        val rec = MidPlaybackRecoveryCoordinator(clockMs = { now })
        val gen = rec.onNewLogicalItem("plugin:inst:ep-3")

        // Even with non-zero resume position (15 min), 0 real rendered frames => startup failure!
        val d = rec.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = gen,
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = true,
                isRemoteOffload = false,
                isLiveStream = false,
                seekInFlight = false,
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                httpStatusCode = null,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 900_000L,
                durationMs = 1_500_000L,
            ),
            nowMs = now,
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.FAIL_TO_UI, d.kind)
        assertFalse(rec.hasItemEverRenderedFrame())
    }

    @Test
    fun midPlaybackTruncationRunsExact3StepBoundedChainAndPreventsReadyErrorLoop() {
        var now = 10_000L
        val rec = MidPlaybackRecoveryCoordinator(clockMs = { now })
        val gen1 = rec.onNewLogicalItem("plugin:inst:ep-3")
        // Stale gen frame ignored
        assertFalse(rec.onRenderedFirstFrameForGen(gen1 - 1))
        assertFalse(rec.hasItemEverRenderedFrame())
        // Real rendered frame for gen1
        assertTrue(rec.onRenderedFirstFrameForGen(gen1))
        assertTrue(rec.hasItemEverRenderedFrame())

        fun mkErr(gen: Long) = MidPlaybackRecoveryCoordinator.ErrorContext(
            streamLoadGen = gen,
            isDestroyedOrPrivacyBlocked = false,
            isPluginSource = true,
            isRemoteOffload = false,
            isLiveStream = false,
            seekInFlight = false,
            errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            httpStatusCode = null,
            isDomainException = false,
            isTrueUnsupportedFormat = false,
            positionMs = 420_000L,
            durationMs = 1_440_000L,
        )

        // Step 1: 400ms in-place retry
        val s1 = rec.evaluateError(mkErr(gen1), now)
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.RETRY_IN_PLACE, s1.kind)
        assertEquals(400L, s1.delayMs)

        // Simulate instant READY -> immediate error (only 500ms progress < 30s!) — MUST NOT reset chain!
        val gen2 = rec.onNewStreamLoadGeneration()
        now += 500L
        rec.onRenderedFirstFrameForGen(gen2)
        rec.onPlaybackProgressTick(420_500L, isPlaying = true, nowMs = now)
        now += 200L
        val s2 = rec.evaluateError(mkErr(gen2), now)
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.RETRY_IN_PLACE, s2.kind)
        assertEquals(1_200L, s2.delayMs)

        // Step 3: plugin forceRefresh=true
        val gen3 = rec.onNewStreamLoadGeneration()
        now += 1_300L
        val s3 = rec.evaluateError(mkErr(gen3), now)
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.PLUGIN_FORCE_REFRESH, s3.kind)

        // Step 4: budget exhausted -> FAIL_TO_UI (no infinite loop!)
        val gen4 = rec.onNewStreamLoadGeneration()
        now += 1_000L
        val s4 = rec.evaluateError(mkErr(gen4), now)
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.FAIL_TO_UI, s4.kind)
    }

    @Test
    fun rolling60sCircuitBreakerLimitsTo3ChainsAndSeekCannotBypassQuota() {
        var now = 100_000L
        val rec = MidPlaybackRecoveryCoordinator(clockMs = { now })
        val g = rec.onNewLogicalItem("webdav:movie-1")
        rec.onRenderedFirstFrameForGen(g)

        fun triggerAndHeal(posStart: Long) {
            val d = rec.evaluateError(
                MidPlaybackRecoveryCoordinator.ErrorContext(
                    streamLoadGen = rec.currentStreamGen(),
                    isDestroyedOrPrivacyBlocked = false,
                    isPluginSource = false,
                    isRemoteOffload = false,
                    isLiveStream = false,
                    seekInFlight = false,
                    errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    httpStatusCode = null,
                    isDomainException = false,
                    isTrueUnsupportedFormat = false,
                    positionMs = posStart,
                    durationMs = 3_600_000L,
                ),
                nowMs = now,
            )
            assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.RETRY_IN_PLACE, d.kind)
            // Advance 31s of continuous real playback in 5s ticks to heal the chain
            var p = posStart
            rec.onPlaybackProgressTick(p, isPlaying = true, nowMs = now)
            for (step in 1..7) {
                now += 5_000L
                p += 5_000L
                rec.onPlaybackProgressTick(p, isPlaying = true, nowMs = now)
            }
            assertFalse("35s continuous progress must close active chain", rec.isChainActive())
        }

        // Open 3 separate chains within 60s? Actually 35s each would exceed 60s — use 15s-apart chains via explicit retry vs 30s heal.
        // Better: verify 3 chains inside 60s window using quick heal check: wait — 3 chains inside 60s is possible if chain 1 opens at t=0 (heals at t=30s), chain 2 at t=30s (heals at t=60s? No, t=0 expires at t=60s).
        // Let's verify exact boundary: chain 1 at t=0 -> fails out at t=16s (after 15s deadline), user clicks retry, opens chain 2 at t=17s -> fails out at t=33s, user retries, opens chain 3 at t=34s -> fails out at t=50s, user retries + seeks -> chain 4 at t=51s MUST BE BLOCKED by rolling 60s <= 3!
        fun exhaustOneChain(t0: Long): Long {
            now = t0
            val d1 = rec.evaluateError(
                MidPlaybackRecoveryCoordinator.ErrorContext(
                    streamLoadGen = rec.currentStreamGen(),
                    isDestroyedOrPrivacyBlocked = false,
                    isPluginSource = false,
                    isRemoteOffload = false,
                    isLiveStream = false,
                    seekInFlight = false,
                    errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    httpStatusCode = null,
                    isDomainException = false,
                    isTrueUnsupportedFormat = false,
                    positionMs = 100_000L,
                    durationMs = 3_600_000L,
                ),
                nowMs = now,
            )
            assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.RETRY_IN_PLACE, d1.kind)
            now += 15_001L // exceed 15s hard chain deadline
            val dExpired = rec.evaluateError(
                MidPlaybackRecoveryCoordinator.ErrorContext(
                    streamLoadGen = rec.currentStreamGen(),
                    isDestroyedOrPrivacyBlocked = false,
                    isPluginSource = false,
                    isRemoteOffload = false,
                    isLiveStream = false,
                    seekInFlight = false,
                    errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    httpStatusCode = null,
                    isDomainException = false,
                    isTrueUnsupportedFormat = false,
                    positionMs = 100_000L,
                    durationMs = 3_600_000L,
                ),
                nowMs = now,
            )
            assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.FAIL_TO_UI, dExpired.kind)
            return now
        }

        val t1End = exhaustOneChain(100_000L) // chain 1 at 100s
        rec.onUserExplicitRetry()
        val t2End = exhaustOneChain(t1End + 1_000L) // chain 2 at 116s
        rec.onUserExplicitRetry()
        val t3End = exhaustOneChain(t2End + 1_000L) // chain 3 at 132s
        rec.onUserSeek() // seek MUST NOT reset rolling 60s quota!
        rec.onUserExplicitRetry()

        // 4th chain at 148s (still within 60s of 100s) MUST be rejected by rolling 60s circuit breaker
        val blocked = rec.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = rec.currentStreamGen(),
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = false,
                isRemoteOffload = false,
                isLiveStream = false,
                seekInFlight = false,
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                httpStatusCode = null,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 100_000L,
                durationMs = 3_600_000L,
            ),
            nowMs = t3End + 1_000L,
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.FAIL_TO_UI, blocked.kind)

        // Once rolling window passes (> 160s), new chain is permitted again & heals after 30s real progress
        now = 161_000L
        triggerAndHeal(200_000L)
    }

    @Test
    fun remoteOffloadRecoveryReconnectsThenFallsBackToOriginalAndProtectsSeekAndTail() {
        var now = 50_000L
        val rec = MidPlaybackRecoveryCoordinator(clockMs = { now })
        val gen = rec.onNewLogicalItem("plugin:inst:ep-5")
        rec.onRenderedFirstFrameForGen(gen)

        // 1. Seek in-flight: old TS EOF/error silently retires without error or budget spend
        val seekRetired = rec.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = gen,
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = true,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = true,
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                httpStatusCode = null,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 500_000L,
                durationMs = 1_500_000L,
                isCleanStreamEof = true,
            ),
            nowMs = now,
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.RETIRE_STALE_SEEK, seekRetired.kind)
        assertFalse("Retired seek EOF must not open recovery chain", rec.isChainActive())

        // 2. Near tail (<=2500ms) with server fault (NOT clean EOF) MUST NOT masquerade as clean finish!
        val faultNearTail = rec.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = gen,
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = true,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = false,
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpStatusCode = 500,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 1_498_500L,
                durationMs = 1_500_000L,
                isCleanStreamEof = false,
            ),
            nowMs = now,
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.REMOTE_RECONNECT, faultNearTail.kind)

        // 3. Second failure on remote -> FALLBACK_TO_ORIGINAL_STREAM (reload real plugin/direct source!)
        now += 1_000L
        val gen2 = rec.onNewStreamLoadGeneration()
        val fallback = rec.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = gen2,
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = true,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = false,
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                httpStatusCode = null,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 500_000L,
                durationMs = 1_500_000L,
            ),
            nowMs = now,
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.FALLBACK_TO_ORIGINAL_STREAM, fallback.kind)

        // 4. Genuine clean EOF <= 2500ms with genRenderedFirstFrame -> CLEAN_TAIL_FINISH (idempotent!)
        val gen3 = rec.onNewStreamLoadGeneration()
        rec.onRenderedFirstFrameForGen(gen3)
        assertTrue(
            rec.shouldTreatRemoteEndAsCleanFinish(
                streamLoadGen = gen3,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = false,
                positionMs = 1_498_000L,
                durationMs = 1_500_000L,
                isCleanStreamEof = true,
            ),
        )
        assertTrue(rec.tryLatchFinish())
        assertFalse("Second finish attempt must be idempotently suppressed", rec.tryLatchFinish())
        assertFalse(
            rec.shouldTreatRemoteEndAsCleanFinish(
                streamLoadGen = gen3,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = false,
                positionMs = 1_498_000L,
                durationMs = 1_500_000L,
                isCleanStreamEof = true,
            ),
        )
    }

    @Test
    fun forceRefreshPenetratesControllerAndCoordinatorEscalatesInFlightProactive() = runBlocking {
        // Layer 1: PlaybackSessionController.refreshIfExpiredOrFailed(forceRefresh = true) refetches even without 403 or expiry
        val fetchCount = AtomicInteger(0)
        val policy = NetworkPolicy(PluginPermissions(lan = false))
        val factory = PlaybackMediaSourceFactory(
            networkPolicy = policy,
            deviceCodecs = listOf("avc", "hevc"),
        )
        val ctrl = PlaybackSessionController(
            fetchPlayback = { itemId, _, _ ->
                val n = fetchCount.incrementAndGet()
                PlaybackInfo(
                    url = "https://example.com/$itemId-$n.mp4",
                    expiresAtMs = 999_999_999L, // far in future, NOT expired
                )
            },
            factory = factory,
            clockMs = { 1_000L },
        )
        ctrl.load("ep-3")
        assertEquals(1, fetchCount.get())
        // Without forceRefresh and without 403 -> null
        assertNull(ctrl.refreshIfExpiredOrFailed(currentPositionMs = 50_000L, httpStatusCode = null, forceRefresh = false))
        assertEquals(1, fetchCount.get())
        // With forceRefresh = true -> refetches cleanly without faking HTTP 403!
        val forced = ctrl.refreshIfExpiredOrFailed(currentPositionMs = 50_000L, httpStatusCode = null, forceRefresh = true)
        assertNotNull(forced)
        assertEquals(2, fetchCount.get())
        assertTrue(forced!!.info.url.endsWith("ep-3-2.mp4"))

        // Layer 3: PluginRefreshCoordinator escalates an in-flight proactive refresh into reactive single-owner control
        var forcedCalls = 0
        var reactiveFailures = 0
        val callbacks = mutableListOf<PluginPlayerSession.RefreshCallback>()
        val host = object : PluginRefreshCoordinator.Host {
            override fun isDestroyedOrFinishing() = false
            override fun isReady() = true
            override fun isErrored() = false
            override fun currentPositionMs() = 60_000L
            override fun computeResumePositionMs() = 60_000L
            override fun shouldProactiveRefresh() = true
            override fun canAttemptReactiveRefresh(httpCode: Int?) = false
            override fun canAttemptForcedRefresh() = true
            override fun requestRefreshAsync(resumePosMs: Long, httpCode: Int?, callback: PluginPlayerSession.RefreshCallback) {
                callbacks += callback
            }
            override fun requestForcedRefreshAsync(resumePosMs: Long, callback: PluginPlayerSession.RefreshCallback) {
                forcedCalls++
                callbacks += callback
            }
            override fun onBridgesRefreshStarted() = Unit
            override fun showRefreshingNotice() = Unit
            override fun onRefreshedMediaReady(media: LoadedPluginMedia, effectiveStartMs: Long) = Unit
            override fun onReactiveFailure(error: Throwable) { reactiveFailures++ }
        }
        val coord = PluginRefreshCoordinator(host, clockMs = { 10_000L })
        assertTrue(coord.maybeTriggerProactiveRefresh())
        assertTrue(coord.isRefreshInFlight)
        val midErr = PlaybackException("truncated", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
        // Escalates the in-flight proactive refresh rather than launching duplicate or showing premature fatal error
        assertTrue(coord.tryTriggerForcedMidPlaybackRefresh(midErr))
        assertEquals(0, forcedCalls)
        // When that escalated refresh fails, it routes to onReactiveFailure!
        callbacks.single().onFailed(RuntimeException("upstream down"))
        assertEquals(1, reactiveFailures)
        assertFalse(coord.isRefreshInFlight)

        // When idle, tryTriggerForcedMidPlaybackRefresh invokes requestForcedRefreshAsync
        assertTrue(coord.tryTriggerForcedMidPlaybackRefresh(midErr))
        assertEquals(1, forcedCalls)
    }

    @Test
    fun honestErrorCopyNeverBlamesFormatAfterFirstFrameRendered() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // Mid-playback 3001 / 3002 / 2001 after real frame -> stream interrupted, retryable!
        for (code in listOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        )) {
            val ui = PluginPlayerSession.formatPlayerError(
                context = ctx,
                error = PlaybackException("mid-drop", null, code),
                sourceKind = SourceKind.PLUGIN,
                sourceName = "Test",
                itemEverRenderedFrame = true,
            )
            assertEquals(ctx.getString(R.string.player_error_stream_interrupted), ui.reason)
            assertTrue(ui.canRetry)
        }

        // Mid-playback 4003 -> decode interrupted, retryable!
        val decodeUi = PluginPlayerSession.formatPlayerError(
            context = ctx,
            error = PlaybackException("decode-hiccup", null, PlaybackException.ERROR_CODE_DECODING_FAILED),
            sourceKind = SourceKind.PLUGIN,
            sourceName = "Test",
            itemEverRenderedFrame = true,
        )
        assertEquals(ctx.getString(R.string.player_error_decode_interrupted), decodeUi.reason)
        assertTrue(decodeUi.canRetry)

        // Genuine mid-playback unsupported track switch (e.g. VC-1 4005) retains accurate codec diagnostic
        val vc1Fmt = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_VC1).setWidth(1920).setHeight(1080).build()
        val vc1Err = ExoPlaybackException.createForRenderer(
            RuntimeException("no decoder"), "video", 0, vc1Fmt,
            C.FORMAT_UNSUPPORTED_SUBTYPE, false, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )
        val vc1Ui = PluginPlayerSession.formatPlayerError(
            context = ctx,
            error = vc1Err,
            sourceKind = SourceKind.WEBDAV,
            sourceName = "NAS",
            itemEverRenderedFrame = true,
        )
        assertTrue(vc1Ui.reason.contains("VC-1"))
        assertFalse(vc1Ui.canRetry)
    }

    // =========================================================================
    // 4. OffloadStereoTransitionState Dual-Signal Latch & Terminal Release
    // =========================================================================

    @Test
    fun offloadTransitionDualSignalLatchRemoteSeekConfirmationAndPrefixCompatibility() {
        val state = OffloadStereoTransitionState()
        val idNew = OffloadStereoTransitionState.offloadMediaId(11L)
        assertTrue(idNew.startsWith("remote_offload:"))
        assertTrue(OffloadStereoTransitionState.isOffloadMediaId(idNew))

        // Dual-signal latch: early onRenderedFirstFrame(BUFFERING) -> SBS size -> STATE_READY commits cleanly!
        state.armStartupHold()
        state.beginConnectingOffload()
        state.onOffloadMediaPrepared(idNew)
        assertEquals(
            OffloadStereoTransitionState.CommitAction.NONE,
            state.onRenderedFirstFrame(idNew, 2).action,
        )
        assertFalse(state.shouldApplyOffloadSbs())
        assertFalse(state.shouldDispatchVideoSizeNow(3840, 1080, idNew, 2))
        val commitOnReady = state.onPlaybackStateChanged(OffloadStereoTransitionState.PLAYER_STATE_READY, idNew)
        assertEquals(OffloadStereoTransitionState.CommitAction.COMMITTED_TO_OFFLOAD_SBS, commitOnReady.action)
        assertEquals(3840, commitOnReady.deferredWidth)
        assertEquals(1080, commitOnReady.deferredHeight)
        assertTrue(commitOnReady.releaseStartupHold)
        assertTrue(state.isExpectedOffloadGenConfirmed())

        // Remote -> remote seek: phase stays OFFLOAD_ACTIVE (SBS held), but new gen confirmation starts false until dual signals arrive!
        val seekId = OffloadStereoTransitionState.offloadMediaId(12L)
        state.onOffloadMediaPrepared(seekId)
        assertTrue(state.shouldApplyOffloadSbs())
        assertFalse("Old SBS layout must not falsely confirm new seek gen", state.isExpectedOffloadGenConfirmed())
        state.onRenderedFirstFrame(seekId, 2)
        assertFalse(state.isExpectedOffloadGenConfirmed())
        state.onPlaybackStateChanged(OffloadStereoTransitionState.PLAYER_STATE_READY, seekId)
        assertTrue("Dual signal confirms remote->remote seek gen", state.isExpectedOffloadGenConfirmed())

        // Terminal failure release clears startupHold and returns to LOCAL
        state.armStartupHold()
        state.resetImmediate()
        assertFalse(state.isStartupHoldActive())
        assertFalse(state.shouldApplyOffloadSbs())
        assertEquals(OffloadStereoTransitionState.Phase.LOCAL, state.currentPhase())
    }

    // =========================================================================
    // 5. Hardware-Agnostic RemoteStereoClient & Preference Defaults
    // =========================================================================

    @Test
    fun remoteStereoClientEmptyHostGuardTokenPassthroughOriginValidationAndDefaultEngineAdoption() {
        // 1. Empty host returns immediately with ZERO HTTP requests
        val emptyHealth = RemoteStereoClient.checkHealth("")
        assertFalse(emptyHealth.ok)
        assertEquals(RemoteStereoClient.ERR_HOST_NOT_CONFIGURED, emptyHealth.error)
        val emptyStart = RemoteStereoClient.startSession(
            host = "   ",
            url = "http://nas.local/movie.mkv",
            headers = null,
            startMs = 0L,
            engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
            multiplier = 1.0f,
            convergence = 0f,
        )
        assertFalse(emptyStart.ok)
        assertEquals(RemoteStereoClient.ERR_HOST_NOT_CONFIGURED, emptyStart.error)

        // 2. Origin validation helper
        assertEquals(
            "http://192.0.2.50:9979/session/s1/stream.ts",
            RemoteStereoClient.resolveAndValidateStreamUrl("http://192.0.2.50:9979", "/session/s1/stream.ts"),
        )
        assertNull(
            RemoteStereoClient.resolveAndValidateStreamUrl("http://192.0.2.50:9979", "http://evil.example:9979/s.ts"),
        )
        assertNull(
            RemoteStereoClient.resolveAndValidateStreamUrl("http://192.0.2.50:9979", "file:///etc/passwd"),
        )

        // 3. Live MockWebServer: health discovery backfill, token headers, relative streamUrl, server engine adoption
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            RemoteStereoDiscovery.invalidate(base)
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{
                        "ok": true,
                        "gpu": "RTX 4070 Ti",
                        "default_engine": "ultimate_dav2",
                        "engines": {
                            "ultimate_dav2": {"label": "极速 DAV2", "ready": true},
                            "depth_pro_2_s": {"label": "精细 Pro", "ready": false}
                        }
                    }""",
                ),
            )
            val health = RemoteStereoClient.checkHealth(base, authToken = "sec-tok-99")
            assertTrue(health.ok)
            assertEquals("RTX 4070 Ti", health.gpu)
            assertTrue(health.dav2Ready)
            assertFalse(health.pro2Ready)
            assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2, health.defaultEngineId)

            val healthReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Bearer sec-tok-99", healthReq.getHeader("Authorization"))
            assertEquals("sec-tok-99", healthReq.getHeader("X-Stereo-Token"))

            // Discovery cache now warm -> requesting unready depth_pro_2_s auto-selects ready default ultimate_dav2!
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{
                        "ok": true,
                        "sessionId": "sid-88",
                        "streamUrl": "/session/sid-88/stream.ts",
                        "stereo": "sbs",
                        "engine": "ultimate_dav2",
                        "codec": "hevc",
                        "generation": 2
                    }""",
                ),
            )
            val started = RemoteStereoClient.startSession(
                host = base,
                url = "http://nas.local/sintel.mkv",
                headers = mapOf("Cookie" to "origin_cookie=1"),
                startMs = 10_000L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2,
                multiplier = 1.5f,
                convergence = 0f,
                authToken = "sec-tok-99",
            )
            assertTrue(started.ok)
            assertEquals("$base/session/sid-88/stream.ts", started.streamUrl)
            assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2, started.engine)
            assertEquals(2L, started.generation)

            val startReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("Bearer sec-tok-99", startReq.getHeader("Authorization"))
            assertEquals("sec-tok-99", startReq.getHeader("X-Stereo-Token"))
            val body = JSONObject(startReq.body.readUtf8())
            assertEquals("ultimate_dav2", body.getString("engine"))
            // Server token NEVER leaked into upstream media headers
            val mediaHeaders = body.getJSONObject("headers")
            assertEquals("origin_cookie=1", mediaHeaders.getString("Cookie"))
            assertFalse(mediaHeaders.has("X-Stereo-Token"))
            assertFalse(mediaHeaders.has("Authorization"))

            // Cross-origin hijacked streamUrl MUST be rejected!
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"sessionId":"sid-bad","streamUrl":"http://attacker.invalid/hijack.ts"}""",
                ),
            )
            val rejected = RemoteStereoClient.startSession(
                host = base,
                url = "http://nas.local/sintel.mkv",
                headers = null,
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0f,
                authToken = "sec-tok-99",
            )
            assertFalse(rejected.ok)
            assertEquals(RemoteStereoClient.ERR_INVALID_STREAM_URL, rejected.error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun defaultRemoteStereoPreferencesAreEmptyAndRoundTripCleanly() {
        val store = MapPrefsStore()

        // Fresh install: default host MUST be empty string (no private IP)
        val fresh = PaletteStore.readGlobal(store, com.limelight.headset.Headsets.profile())
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_LOCAL, fresh.renderEngine)
        assertEquals("", fresh.offloadHost)
        assertEquals("", fresh.offloadToken)
        assertFalse(fresh.offloadInpaint)

        store.putString(PreferenceConfiguration.VR_RENDER_ENGINE_PREF_STRING, PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2)
        store.putString(PreferenceConfiguration.VR_OFFLOAD_HOST_PREF_STRING, "http://192.0.2.10:9979/")
        store.putBoolean(PreferenceConfiguration.VR_REMOTE_INPAINT_PREF_STRING, true)

        val loaded = PaletteStore.readGlobal(store, com.limelight.headset.Headsets.profile())
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_PRO2, loaded.renderEngine)
        assertEquals("http://192.0.2.10:9979", loaded.offloadHost)
        assertTrue(loaded.offloadInpaint)

        store.putString(PreferenceConfiguration.VR_RENDER_ENGINE_PREF_STRING, PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2)
        val loadedDav2 = PaletteStore.readGlobal(store, com.limelight.headset.Headsets.profile())
        assertEquals(PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2, loadedDav2.renderEngine)
    }

    @Test
    fun parseOffloadMediaGenIdentifiesStaleOffloadErrorGeneration() {
        assertEquals(42L, OffloadStereoTransitionState.parseOffloadMediaGen("remote_offload:42"))
        assertEquals(-1L, OffloadStereoTransitionState.parseOffloadMediaGen("local_media"))
        assertEquals(-1L, OffloadStereoTransitionState.parseOffloadMediaGen(null))

        val coord = MidPlaybackRecoveryCoordinator(clockMs = { 10_000L })
        coord.onNewLogicalItem("item-stale-gen")
        val currentGen = coord.onNewStreamLoadGeneration()
        val staleGen = (currentGen - 1L).coerceAtLeast(0L)
        val decision = coord.evaluateError(
            MidPlaybackRecoveryCoordinator.ErrorContext(
                streamLoadGen = staleGen,
                isDestroyedOrPrivacyBlocked = false,
                isPluginSource = false,
                isRemoteOffload = true,
                isLiveStream = false,
                seekInFlight = false,
                errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                httpStatusCode = null,
                isDomainException = false,
                isTrueUnsupportedFormat = false,
                positionMs = 15_000L,
                durationMs = 120_000L,
                isCleanStreamEof = false,
            ),
        )
        assertEquals(MidPlaybackRecoveryCoordinator.ActionKind.IGNORE, decision.kind)
    }

    @Test
    fun blankTapSingleOwnerFlipsExactlyOnceEvenWhenNativeHudVisibleLagsByOneFrame() {
        var now = 1_000L
        val hud = TransportVisibilityController(clockMs = { now })
        // Starts hidden after 1400ms first-frame auto-hide
        hud.onStartupDebut(now)
        assertTrue(hud.isBarVisible(now, false, false, false, false))
        now += 1_450L
        assertFalse(hud.isBarVisible(now, false, false, false, false))

        // Even if native hudVisible lagged by 1 frame and emitted dismissHud(2.0f) right after
        // 1400ms expiry, unified handleBlankCanvasTap reads live Java state and wakes cleanly ONCE.
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.WAKE_BAR,
            hud.onBlankCanvasShortTap(false, false, false),
        )
        assertTrue(hud.isBarVisible(now, false, false, false, false))

        // Next single blank tap hides immediately ONCE (0ms, no double-toggle bounce back)
        assertEquals(
            TransportVisibilityController.BlankTapOutcome.HIDE_BAR,
            hud.onBlankCanvasShortTap(false, false, false),
        )
        assertFalse(hud.isBarVisible(now, false, false, false, false))
    }

    @Test
    fun remoteStereoPreservesTicketQueryStringAndSendsGenerationOnStopAndTokenOnAll5Endpoints() {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            val token = "v5-sync-secret"

            // 1. /health
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"gpu":"RTX 4090","default_engine":"ultimate_dav2","engines":{"ultimate_dav2":{"ready":true}}}""",
                ),
            )
            // 2. /session/start returning relative streamUrl WITH ?g=3&ticket=hmac_sig_xyz and generation=3
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"sessionId":"s-gen","generation":3,"streamUrl":"/stream/s-gen.ts?g=3&ticket=hmac_sig_xyz","engine":"ultimate_dav2"}""",
                ),
            )
            // 3. /session/s-gen/seek returning generation=4 and updated ticket query string
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"ok":true,"sessionId":"s-gen","generation":4,"streamUrl":"/stream/s-gen.ts?g=4&ticket=hmac_sig_444","engine":"ultimate_dav2"}""",
                ),
            )
            // 4. /session/s-gen/params
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            // 5. /session/stop
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

            val health = RemoteStereoClient.checkHealth(base, token)
            assertTrue(health.ok)

            val started = RemoteStereoClient.startSession(
                host = base,
                url = "https://origin.example/v.mp4",
                headers = mapOf("Cookie" to "sid=origin-secret"),
                startMs = 0L,
                engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                multiplier = 1.0f,
                convergence = 0.0f,
                authToken = token,
            )
            assertTrue(started.ok)
            assertEquals(3L, started.generation)
            assertEquals("$base/stream/s-gen.ts?g=3&ticket=hmac_sig_xyz", started.streamUrl)

            val seeked = RemoteStereoClient.seekSession(
                host = base,
                sessionId = started.sessionId,
                positionMs = 30_000L,
                authToken = token,
            )
            assertTrue(seeked.ok)
            assertEquals(4L, seeked.generation)
            assertEquals("$base/stream/s-gen.ts?g=4&ticket=hmac_sig_444", seeked.streamUrl)

            assertTrue(
                RemoteStereoClient.updateParams(
                    host = base,
                    sessionId = seeked.sessionId,
                    multiplier = 1.5f,
                    convergence = 0.1f,
                    engine = PreferenceConfiguration.VR_RENDER_ENGINE_REMOTE_DAV2,
                    inpaint = true,
                    authToken = token,
                ),
            )

            // Tracker records generation and passes it to /session/stop
            val tracker = com.limelight.local.remote.OffloadSessionTracker()
            assertTrue(tracker.commitOrStopStale(base, seeked.sessionId, stillValid = true, authToken = token, generation = seeked.generation))
            assertEquals(4L, tracker.currentGeneration())
            assertTrue(tracker.stopActiveNow())

            // Verify all 5 requests carried Bearer + X-Stereo-Token, and /session/stop carried generation=4
            val reqHealth = server.takeRequest(2, TimeUnit.SECONDS)!!
            val reqStart = server.takeRequest(2, TimeUnit.SECONDS)!!
            val reqSeek = server.takeRequest(2, TimeUnit.SECONDS)!!
            val reqParams = server.takeRequest(2, TimeUnit.SECONDS)!!
            val reqStop = server.takeRequest(2, TimeUnit.SECONDS)!!
            for (req in listOf(reqHealth, reqStart, reqSeek, reqParams, reqStop)) {
                assertEquals("Bearer $token", req.getHeader("Authorization"))
                assertEquals(token, req.getHeader("X-Stereo-Token"))
            }
            val stopJson = JSONObject(reqStop.body.readUtf8())
            assertEquals("s-gen", stopJson.getString("sessionId"))
            assertEquals(4L, stopJson.getLong("generation"))
        } finally {
            server.shutdown()
        }
    }
}
