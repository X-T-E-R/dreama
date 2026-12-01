package com.limelight.local.playback

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.limelight.binding.video.XrRenderer
import com.limelight.headset.Headsets
import com.limelight.headset.QuestPlatform

/** One item in an episode / binge-play queue. */
data class PlaybackQueueItem(
    val id: String,
    val title: String,
    val uri: String,
    val headers: Map<String, String> = emptyMap(),
    val sourceId: String? = null,
    val parentId: String? = null,
    val mimeType: String? = null,
    val durationMs: Long = 0L,
    val introStartMs: Long = C.TIME_UNSET,
    val introEndMs: Long = C.TIME_UNSET,
    val outroStartMs: Long = C.TIME_UNSET,
    val pluginInstanceId: String? = null,
) {
    val hasIntroMarker: Boolean
        get() = introStartMs >= 0L && introEndMs > introStartMs + 1_000L

    val hasOutroMarker: Boolean
        get() = outroStartMs > 0L
}

/** Result of evaluating chapter/intro markers at the current playback position. */
sealed interface IntroSkipEvent {
    data object None : IntroSkipEvent
    data class AutoSkipped(val fromMs: Long, val toMs: Long) : IntroSkipEvent
    data class OfferSkipButton(val targetMs: Long) : IntroSkipEvent
}

/**
 * Pure episode queue, pre-buffering, binge-play transition, and chapter/intro skip state machine.
 *
 * Replaces `LocalPlayerXR.java:681` hardcoded `REPEAT_MODE_ONE` with proper series/playlist
 * advancement, near-end resume protection (`resumedNearEnd` from Kazumi), tail pre-buffer
 * signaling (`FongMi/TV`), and `skipOnce` intro handling (`PiliPlus` `block_mixin.dart`).
 */
class EpisodeQueueController(
    initialItems: List<PlaybackQueueItem> = emptyList(),
    initialIndex: Int = 0,
    var autoSkipIntro: Boolean = false,
) {
    private val items = ArrayList<PlaybackQueueItem>(initialItems)

    var currentIndex: Int = initialIndex.coerceIn(0, (initialItems.size - 1).coerceAtLeast(0))
        private set

    private var prebufferedForIndex: Int = -1
    private var introSkippedForIndex: Int = -1
    private var lastUndoIntroPositionMs: Long = C.TIME_UNSET
    private var resumedNearEndForIndex: Int = -1

    val size: Int get() = items.size
    val allItems: List<PlaybackQueueItem> get() = items.toList()
    val currentItem: PlaybackQueueItem? get() = items.getOrNull(currentIndex)
    val nextItem: PlaybackQueueItem? get() = items.getOrNull(currentIndex + 1)
    val hasNext: Boolean get() = currentIndex + 1 < items.size
    val hasPrevious: Boolean get() = currentIndex > 0 && items.isNotEmpty()

    fun setQueue(newItems: List<PlaybackQueueItem>, startIndex: Int = 0) {
        items.clear()
        items.addAll(newItems)
        currentIndex = if (items.isEmpty()) 0 else startIndex.coerceIn(0, items.lastIndex)
        prebufferedForIndex = -1
        introSkippedForIndex = -1
        lastUndoIntroPositionMs = C.TIME_UNSET
        resumedNearEndForIndex = -1
    }

    /** Updates intro/outro markers on the active item (or creates a single-item slot for plugin streams). */
    fun applyPluginMarkers(id: String, title: String, introStartMs: Long, introEndMs: Long, outroStartMs: Long) {
        if (items.isEmpty()) {
            items.add(
                PlaybackQueueItem(
                    id = id,
                    title = title,
                    uri = "",
                    introStartMs = introStartMs,
                    introEndMs = introEndMs,
                    outroStartMs = outroStartMs,
                ),
            )
            currentIndex = 0
        } else if (currentIndex in items.indices) {
            val cur = items[currentIndex]
            items[currentIndex] = cur.copy(
                introStartMs = if (introStartMs >= 0L) introStartMs else cur.introStartMs,
                introEndMs = if (introEndMs > introStartMs) introEndMs else cur.introEndMs,
                outroStartMs = if (outroStartMs > 0L) outroStartMs else cur.outroStartMs,
            )
        }
    }

    /**
     * Never hardcodes `REPEAT_MODE_ONE` when a queue has multiple episodes or when auto-advance
     * is active; single standalone items also default to `REPEAT_MODE_OFF` unless explicitly opted in.
     */
    fun recommendedRepeatMode(loopSingleItem: Boolean = false): Int =
        if (items.size <= 1 && loopSingleItem) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    /**
     * Kazumi `resumedNearEnd` guard: if an episode is opened within the last 5 s of its duration,
     * restart from 0 ms instead of immediately triggering STATE_ENDED -> skip to next episode.
     */
    fun resolveStartPositionMs(requestedStartMs: Long, durationMs: Long): Long {
        if (requestedStartMs <= 0L) return 0L
        if (durationMs > 0L && requestedStartMs >= durationMs - NEAR_END_GUARD_MS) {
            resumedNearEndForIndex = currentIndex
            return 0L
        }
        return requestedStartMs
    }

    /**
     * Returns the next [PlaybackQueueItem] ONCE when playback enters the tail pre-buffer window
     * (within [PREBUFFER_TAIL_MS] of end or past [PlaybackQueueItem.outroStartMs]) so the player
     * can warm up the next episode for a zero-black-screen transition.
     */
    fun pollPrebufferNext(positionMs: Long, durationMs: Long): PlaybackQueueItem? {
        val next = nextItem ?: return null
        if (prebufferedForIndex == currentIndex) return null
        val cur = currentItem ?: return null
        val nearTail = durationMs > PREBUFFER_TAIL_MS && positionMs >= durationMs - PREBUFFER_TAIL_MS
        val inOutro = cur.hasOutroMarker && positionMs >= cur.outroStartMs
        if (nearTail || inOutro) {
            prebufferedForIndex = currentIndex
            return next
        }
        return null
    }

    /** Advances to the next episode in the queue, resetting per-episode guards. */
    fun advanceToNext(): PlaybackQueueItem? {
        if (!hasNext) return null
        currentIndex++
        resetPerEpisodeLatches()
        return currentItem
    }

    /** Moves to the previous episode in the queue. */
    fun stepPrevious(): PlaybackQueueItem? {
        if (!hasPrevious) return null
        currentIndex--
        resetPerEpisodeLatches()
        return currentItem
    }

    /** Jumps directly to [index] in the episode switcher. */
    fun selectIndex(index: Int): PlaybackQueueItem? {
        if (index !in items.indices) return null
        currentIndex = index
        resetPerEpisodeLatches()
        return currentItem
    }

    /**
     * Evaluates chapter/intro markers at [positionMs] with `skipOnce` semantics so manually
     * seeking back into the intro after a skip will NOT infinite-loop.
     */
    fun evaluateIntroMarker(positionMs: Long): IntroSkipEvent {
        val cur = currentItem ?: return IntroSkipEvent.None
        if (!cur.hasIntroMarker) return IntroSkipEvent.None
        if (positionMs < cur.introStartMs || positionMs >= cur.introEndMs) {
            return IntroSkipEvent.None
        }
        if (introSkippedForIndex == currentIndex) {
            return IntroSkipEvent.None
        }
        if (autoSkipIntro) {
            introSkippedForIndex = currentIndex
            lastUndoIntroPositionMs = positionMs
            return IntroSkipEvent.AutoSkipped(fromMs = positionMs, toMs = cur.introEndMs)
        }
        return IntroSkipEvent.OfferSkipButton(targetMs = cur.introEndMs)
    }

    /** User clicked the skip-intro button (or remote command). Returns jump target ms or null. */
    fun triggerManualIntroSkip(currentPositionMs: Long): Long? {
        val cur = currentItem ?: return null
        if (!cur.hasIntroMarker) return null
        introSkippedForIndex = currentIndex
        lastUndoIntroPositionMs = currentPositionMs
        return cur.introEndMs
    }

    /** Undo target for the 4 s "已跳过片头 · 撤销" toast; keeps `skipOnce` latched. */
    fun consumeUndoIntroPositionMs(): Long? {
        val pos = lastUndoIntroPositionMs
        if (pos == C.TIME_UNSET || pos < 0L) return null
        lastUndoIntroPositionMs = C.TIME_UNSET
        return pos
    }

    private fun resetPerEpisodeLatches() {
        prebufferedForIndex = -1
        introSkippedForIndex = -1
        lastUndoIntroPositionMs = C.TIME_UNSET
        resumedNearEndForIndex = -1
    }

    companion object {
        const val PREBUFFER_TAIL_MS = 90_000L
        const val NEAR_END_GUARD_MS = 5_000L
    }
}

/**
 * Playback speed state machine (`0.5x / 1.0x / 1.25x / 1.5x / 2.0x`) + temporary `2.0x` hold-boost
 * (`FongMi/TV` `speedBeforePress` pattern).
 */
class PlaybackSpeedController(initialSpeed: Float = 1.0f) {
    var baseSpeed: Float = sanitizeSpeed(initialSpeed)
        private set

    var isHoldBoostActive: Boolean = false
        private set

    private var speedBeforeHold: Float = baseSpeed

    val activeSpeed: Float
        get() = if (isHoldBoostActive) HOLD_BOOST_SPEED else baseSpeed

    fun setSpeed(speed: Float): Float {
        baseSpeed = sanitizeSpeed(speed)
        if (!isHoldBoostActive) {
            speedBeforeHold = baseSpeed
        }
        return activeSpeed
    }

    /** Steps to the next/previous discrete speed preset (`0.5x .. 2.0x`). */
    fun stepPreset(delta: Int): Float {
        val curIdx = nearestPresetIndex(baseSpeed)
        val nextIdx = (curIdx + delta).coerceIn(0, PRESETS.lastIndex)
        return setSpeed(PRESETS[nextIdx])
    }

    /** Cycles through `1.0x -> 1.25x -> 1.5x -> 2.0x -> 0.5x -> 1.0x`. */
    fun cyclePreset(): Float {
        val curIdx = nearestPresetIndex(baseSpeed)
        val nextIdx = (curIdx + 1) % PRESETS.size
        return setSpeed(PRESETS[nextIdx])
    }

    /** Cycles quick VR transport-bar speeds: `1.0x -> 1.25x -> 1.5x -> 2.0x -> 1.0x`. */
    fun cycleQuickPreset(): Float {
        val next = when {
            baseSpeed < 0.95f -> 1.0f
            baseSpeed < 1.12f -> 1.25f
            baseSpeed < 1.38f -> 1.5f
            baseSpeed < 1.75f -> 2.0f
            else -> 1.0f
        }
        return setSpeed(next)
    }

    /** Activates temporary 2.0x hold-boost (idempotent while held). */
    fun beginHoldBoost(): Float {
        if (!isHoldBoostActive) {
            speedBeforeHold = baseSpeed
            isHoldBoostActive = true
        }
        return activeSpeed
    }

    /** Releases temporary 2.0x hold-boost and restores the exact pre-hold speed. */
    fun endHoldBoost(): Float {
        if (isHoldBoostActive) {
            isHoldBoostActive = false
            baseSpeed = sanitizeSpeed(speedBeforeHold)
        }
        return activeSpeed
    }

    fun formatLabel(): String {
        val s = activeSpeed
        return when {
            s == 0.5f -> "0.5x"
            s == 1.0f -> "1.0x"
            s == 1.25f -> "1.25x"
            s == 1.5f -> "1.5x"
            s == 2.0f -> "2.0x"
            else -> String.format(java.util.Locale.US, "%.2gx", s)
        }
    }

    companion object {
        val PRESETS = floatArrayOf(0.5f, 1.0f, 1.25f, 1.5f, 2.0f)
        const val HOLD_BOOST_SPEED = 2.0f
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.0f

        @JvmStatic
        fun sanitizeSpeed(speed: Float): Float =
            if (speed.isFinite()) speed.coerceIn(MIN_SPEED, MAX_SPEED) else 1.0f

        private fun nearestPresetIndex(speed: Float): Int {
            var bestIdx = 1
            var bestDist = Float.MAX_VALUE
            for (i in PRESETS.indices) {
                val d = kotlin.math.abs(PRESETS[i] - speed)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            return bestIdx
        }
    }
}

/**
 * Quest 3S no-proximity-sensor lifecycle controller:
 * - Holds `LocalPlayerXR` alive across `onStop()` (screen-off / power button) for a configurable
 *   muted pause grace window (`60s`–`5m`, default `180s`) instead of calling `finish()` immediately.
 * - Drives a 15-second watch-progress heartbeat flush while playing so removing Quest 3S or
 *   running out of battery never loses more than 15 s of playback position.
 * - Reacts to `XrRenderer.pollImuStillnessAutoPause()` (8 s tabletop stillness heuristic).
 */
class SessionKeepAliveController(
    graceDurationMs: Long = DEFAULT_SLEEP_GRACE_MS,
    private val heartbeatIntervalMs: Long = WATCH_HEARTBEAT_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    var graceDurationMs: Long = graceDurationMs.coerceIn(MIN_SLEEP_GRACE_MS, MAX_SLEEP_GRACE_MS)
        set(value) {
            field = value.coerceIn(MIN_SLEEP_GRACE_MS, MAX_SLEEP_GRACE_MS)
        }

    var inSleepGrace: Boolean = false
        private set

    var sleepGraceDeadlineMs: Long = 0L
        private set

    var wasPlayingBeforeSleep: Boolean = false
        private set

    private var lastHeartbeatFlushMs: Long = 0L

    /** Called from `LocalPlayerXR.onStop()`. Returns remaining grace ms before tearing down. */
    fun onActivityStopped(currentlyPlaying: Boolean): Long {
        val now = clockMs()
        inSleepGrace = true
        wasPlayingBeforeSleep = currentlyPlaying
        sleepGraceDeadlineMs = now + graceDurationMs
        lastHeartbeatFlushMs = now
        return graceDurationMs
    }

    /** Called from `LocalPlayerXR.onStart()` / `onResume()`. Returns true if resuming from sleep grace. */
    fun onActivityResumed(): Boolean {
        val wasSleeping = inSleepGrace
        inSleepGrace = false
        sleepGraceDeadlineMs = 0L
        return wasSleeping
    }

    /** Returns true only when the sleep grace timer has elapsed while still stopped. */
    fun isSleepGraceExpired(): Boolean =
        inSleepGrace && sleepGraceDeadlineMs > 0L && clockMs() >= sleepGraceDeadlineMs

    /**
     * Returns true at most once every [heartbeatIntervalMs] (15 s) while [isPlaying] is true,
     * signaling `LocalPlayerXR` to flush `WatchHistory.save(...)`.
     */
    fun shouldFlushWatchHeartbeat(isPlaying: Boolean): Boolean {
        if (!isPlaying) return false
        val now = clockMs()
        if (lastHeartbeatFlushMs == 0L) {
            lastHeartbeatFlushMs = now
            return false
        }
        if (now - lastHeartbeatFlushMs >= heartbeatIntervalMs) {
            lastHeartbeatFlushMs = now
            return true
        }
        return false
    }

    fun markProgressFlushed() {
        lastHeartbeatFlushMs = clockMs()
    }

    companion object {
        const val MIN_SLEEP_GRACE_MS = 60_000L
        const val DEFAULT_SLEEP_GRACE_MS = 180_000L
        const val MAX_SLEEP_GRACE_MS = 300_000L
        const val WATCH_HEARTBEAT_INTERVAL_MS = 15_000L
    }
}

/** Detects HDR10 (PQ / ST.2084) and HLG transfer curves from Media3 video [Format] metadata. */
@OptIn(UnstableApi::class)
object HdrFormatDetector {
    @JvmStatic
    fun detectTransfer(format: Format?): Int {
        val transfer = format?.colorInfo?.colorTransfer ?: Format.NO_VALUE
        return detectTransferFromColorTransfer(transfer)
    }

    @JvmStatic
    fun detectTransferFromColorTransfer(colorTransfer: Int): Int = when (colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> XrRenderer.VIDEO_TRANSFER_PQ
        C.COLOR_TRANSFER_HLG -> XrRenderer.VIDEO_TRANSFER_HLG
        else -> XrRenderer.VIDEO_TRANSFER_SDR
    }
}

/**
 * Ensures Quest / Horizon OS launches immersive `LocalPlayerXR` with `com.oculus.intent.category.VR`
 * and `FLAG_ACTIVITY_NEW_TASK` so the 2D panel hands off cleanly into full XR without stalling.
 */
object VrLaunchHelper {
    @JvmStatic
    @JvmOverloads
    fun applyVrLaunchFlags(
        intent: Intent,
        isQuestHeadset: Boolean = Headsets.current().platform === QuestPlatform.INSTANCE,
    ): Intent {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isQuestHeadset) {
            intent.addCategory(QuestPlatform.VR_INTENT_CATEGORY)
        }
        return intent
    }
}
