package com.limelight.local

import androidx.media3.common.PlaybackException

/**
 * Bilateral queue validation helper shared by `PluginPlayerLaunch` and `LocalPlayerXR`.
 *
 * Guarantees that after deduplication/filtering, `queueIndex` ALWAYS points to the actual
 * current item (`itemId` / `primaryUri`): `rawIdx` is trusted only when `queue[rawIdx]` matches
 * the current item, and if the queue does not contain the current item at all, it degrades to a
 * 1-element queue containing only the current item (never silently faking index 0 of another list).
 */
object PlaybackQueueValidator {
    data class ValidatedPluginQueue(
        val items: List<Pair<String, String>>,
        val index: Int,
    )

    data class DirectQueueEntry(
        val id: String,
        val title: String,
        val uri: String,
    )

    data class ValidatedDirectQueue(
        val items: List<DirectQueueEntry>,
        val index: Int,
    )

    @JvmStatic
    fun validatePluginQueue(
        itemId: String,
        title: String?,
        rawQueue: List<Pair<String, String>>,
        rawIdx: Int = -1,
    ): ValidatedPluginQueue {
        val targetId = itemId.trim()
        val seen = HashSet<String>(rawQueue.size)
        val clean = ArrayList<Pair<String, String>>(rawQueue.size)
        for ((epId, epTitle) in rawQueue) {
            val id = epId.trim()
            if (id.isEmpty() || !seen.add(id)) continue
            clean += id to epTitle.trim().ifEmpty { id }
        }
        val resolvedIdx = when {
            rawIdx in clean.indices && clean[rawIdx].first == targetId -> rawIdx
            else -> clean.indexOfFirst { it.first == targetId }
        }
        if (resolvedIdx < 0) {
            val fallbackTitle = title?.trim().orEmpty().ifEmpty { targetId }
            return ValidatedPluginQueue(listOf(targetId to fallbackTitle), 0)
        }
        return ValidatedPluginQueue(clean, resolvedIdx)
    }

    @JvmStatic
    fun validateDirectQueue(
        primaryUri: String?,
        primaryItemId: String?,
        primaryTitle: String?,
        rawUris: List<String>?,
        rawTitles: List<String>?,
        rawIds: List<String>?,
        rawIdx: Int,
    ): ValidatedDirectQueue {
        val cleanUri = primaryUri?.trim().orEmpty()
        val cleanId = primaryItemId?.trim()?.takeIf { it.isNotEmpty() }
        val fallbackTitle = primaryTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: cleanUri.substringAfterLast('/').ifEmpty { cleanId ?: "" }
        val fallbackEntry = DirectQueueEntry(
            id = cleanId ?: cleanUri,
            title = fallbackTitle,
            uri = cleanUri,
        )
        if (rawUris.isNullOrEmpty()) {
            return if (cleanUri.isEmpty()) {
                ValidatedDirectQueue(emptyList(), 0)
            } else {
                ValidatedDirectQueue(listOf(fallbackEntry), 0)
            }
        }
        val seenKeys = HashSet<String>(rawUris.size)
        val clean = ArrayList<DirectQueueEntry>(rawUris.size)
        for (i in rawUris.indices) {
            val u = rawUris[i].trim()
            if (u.isEmpty()) continue
            val id = rawIds?.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() } ?: u
            val dedupKey = "$id\u0000$u"
            if (!seenKeys.add(dedupKey)) continue
            val t = rawTitles?.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }
                ?: u.substringAfterLast('/').ifEmpty { id }
            clean += DirectQueueEntry(id = id, title = t, uri = u)
        }
        fun matchesCurrent(e: DirectQueueEntry): Boolean {
            if (cleanId != null && e.id == cleanId) return true
            if (cleanUri.isNotEmpty() && e.uri == cleanUri) return true
            return false
        }
        val resolvedIdx = when {
            rawIdx in clean.indices && matchesCurrent(clean[rawIdx]) -> rawIdx
            cleanId != null && clean.any { it.id == cleanId } -> clean.indexOfFirst { it.id == cleanId }
            cleanUri.isNotEmpty() -> clean.indexOfFirst { it.uri == cleanUri }
            else -> -1
        }
        if (resolvedIdx < 0) {
            return if (cleanUri.isEmpty()) {
                ValidatedDirectQueue(emptyList(), 0)
            } else {
                ValidatedDirectQueue(listOf(fallbackEntry), 0)
            }
        }
        return ValidatedDirectQueue(clean, resolvedIdx)
    }
}

/**
 * Two-layer identity & single-flight bounded mid-playback recovery state machine.
 *
 * Separates logical item identity (`logicalItemKey`: source + item) from individual stream loads
 * (`streamLoadGen`). Only real `onRenderedFirstFrame` callbacks belonging to the active stream
 * generation flip [itemEverRenderedFrame] and [genRenderedFirstFrame] (never `STATE_READY` or
 * non-zero resume `startMs`).
 *
 * Hard bounds:
 * - Single fault chain: [CHAIN_HARD_DEADLINE_MS] (15 s monotonic) and [MAX_ACTIONS_PER_CHAIN] (3).
 * - Rolling circuit breaker per logical item: max [MAX_CHAINS_PER_ROLLING_WINDOW] (3) chains per
 *   [ROLLING_WINDOW_MS] (60 s).
 * - After a recovery action, the chain stays open until [HEALTHY_ADVANCE_REQUIRED_MS] (30 s) of
 *   continuous real playback progress elapses, preventing `READY -> immediate error` infinite loops.
 * - Remote GPU stream tail-EOF clean finish requires all guards simultaneously and is idempotent.
 */
class MidPlaybackRecoveryCoordinator @JvmOverloads constructor(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class ActionKind {
        IGNORE,
        RETIRE_STALE_SEEK,
        CLEAN_TAIL_FINISH,
        RETRY_IN_PLACE,
        PLUGIN_FORCE_REFRESH,
        REMOTE_RECONNECT,
        FALLBACK_TO_ORIGINAL_STREAM,
        FAIL_TO_UI,
    }

    data class Decision(
        val kind: ActionKind,
        val delayMs: Long = 0L,
        val resumePositionMs: Long = 0L,
        val remainingChainBudgetMs: Long = 0L,
    )

    data class ErrorContext(
        val streamLoadGen: Long,
        val isDestroyedOrPrivacyBlocked: Boolean,
        val isPluginSource: Boolean,
        val isRemoteOffload: Boolean,
        val isLiveStream: Boolean,
        val seekInFlight: Boolean,
        val errorCode: Int,
        val httpStatusCode: Int?,
        val isDomainException: Boolean,
        val isTrueUnsupportedFormat: Boolean,
        val positionMs: Long,
        val durationMs: Long,
        val isCleanStreamEof: Boolean = false,
    )

    private data class ActiveChain(
        val startedAtMs: Long,
        val deadlineAtMs: Long,
        var actionsTaken: Int = 0,
        var normalRetriesUsed: Int = 0,
        var remoteReconnectUsed: Boolean = false,
        var remoteFallbackUsed: Boolean = false,
        var pluginForceRefreshUsed: Boolean = false,
        var progressBaselinePosMs: Long = -1L,
        var continuousProgressMs: Long = 0L,
        var lastTickWallMs: Long = -1L,
    )

    private var logicalItemKey: String = ""
    private var activeStreamGen: Long = 0L
    private var itemEverRenderedFrame: Boolean = false
    private var genRenderedFirstFrame: Boolean = false
    private var finishLatched: Boolean = false
    private var activeChain: ActiveChain? = null
    private val rollingChainStartsMs = ArrayDeque<Long>()

    fun currentLogicalItemKey(): String = logicalItemKey

    fun currentStreamGen(): Long = activeStreamGen

    fun hasItemEverRenderedFrame(): Boolean = itemEverRenderedFrame

    fun hasGenRenderedFirstFrame(): Boolean = genRenderedFirstFrame

    fun isChainActive(): Boolean = activeChain != null

    /**
     * Begins a brand-new logical item (resets frame latches, rolling 60s quota, finish latch).
     * Returns the initial [activeStreamGen].
     */
    fun onNewLogicalItem(itemKey: String): Long {
        logicalItemKey = itemKey
        activeStreamGen++
        itemEverRenderedFrame = false
        genRenderedFirstFrame = false
        finishLatched = false
        activeChain = null
        rollingChainStartsMs.clear()
        return activeStreamGen
    }

    /**
     * Begins a new stream load generation for the SAME logical item (e.g. URL refresh, quality
     * switch, retry, remote start/seek, remote->local fallback). Preserves [itemEverRenderedFrame]
     * and recovery budgets, resets only [genRenderedFirstFrame].
     */
    fun onNewStreamLoadGeneration(): Long {
        activeStreamGen++
        genRenderedFirstFrame = false
        activeChain?.let { chain ->
            chain.progressBaselinePosMs = -1L
            chain.lastTickWallMs = -1L
        }
        return activeStreamGen
    }

    /**
     * Records a genuine `onRenderedFirstFrame()` callback ONLY when [streamGen] matches the
     * active stream generation. Never call from `STATE_READY` or resume setup.
     */
    fun onRenderedFirstFrameForGen(streamGen: Long): Boolean {
        if (streamGen != activeStreamGen || streamGen <= 0L) {
            return false
        }
        itemEverRenderedFrame = true
        genRenderedFirstFrame = true
        return true
    }

    /**
     * Advances healthy playback progress tracking. Only >= 30 s of continuous real forward
     * progress closes an active recovery chain so a later fault may open a new chain (still
     * bounded by the rolling 60 s quota).
     */
    @JvmOverloads
    fun onPlaybackProgressTick(positionMs: Long, isPlaying: Boolean, nowMs: Long = clockMs()) {
        val chain = activeChain ?: return
        if (!isPlaying || !genRenderedFirstFrame) {
            chain.lastTickWallMs = -1L
            return
        }
        if (chain.progressBaselinePosMs < 0L || chain.lastTickWallMs < 0L) {
            chain.progressBaselinePosMs = positionMs
            chain.lastTickWallMs = nowMs
            return
        }
        val posDelta = positionMs - chain.progressBaselinePosMs
        val wallDelta = nowMs - chain.lastTickWallMs
        if (posDelta in 1L..10_000L && wallDelta in 1L..10_000L) {
            chain.continuousProgressMs += minOf(posDelta, wallDelta)
        }
        chain.progressBaselinePosMs = positionMs
        chain.lastTickWallMs = nowMs
        if (chain.continuousProgressMs >= HEALTHY_ADVANCE_REQUIRED_MS) {
            activeChain = null
        }
    }

    /** User seek cancels in-flight delayed actions without resetting the rolling 60 s quota. */
    fun onUserSeek() {
        activeChain?.let { chain ->
            chain.progressBaselinePosMs = -1L
            chain.lastTickWallMs = -1L
            chain.continuousProgressMs = 0L
        }
    }

    /** Explicit manual retry is a fresh user intent: clears exhausted active chain. */
    fun onUserExplicitRetry() {
        activeChain = null
        finishLatched = false
    }

    /**
     * Accounts for a dedicated recovery action (e.g. HEVC->H.264 fallback, FFmpeg audio retry,
     * quality rollback) against the same single-flight chain budget.
     */
    @JvmOverloads
    fun recordExternalRecoveryAction(nowMs: Long = clockMs()): Boolean {
        val chain = ensureOrOpenChain(nowMs) ?: return false
        if (nowMs >= chain.deadlineAtMs || chain.actionsTaken >= MAX_ACTIONS_PER_CHAIN) {
            return false
        }
        chain.actionsTaken++
        return true
    }

    /**
     * Strict guard for treating a remote MPEG-TS stream end as clean playback completion (`25 §4`):
     * requires rendered frame on this exact generation, known duration, non-live, no seek in flight,
     * within [TAIL_FINISH_WINDOW_MS] (2500 ms) of end, clean EOF (not service fault), and idempotent.
     */
    fun shouldTreatRemoteEndAsCleanFinish(
        streamLoadGen: Long,
        isRemoteOffload: Boolean,
        isLiveStream: Boolean,
        seekInFlight: Boolean,
        positionMs: Long,
        durationMs: Long,
        isCleanStreamEof: Boolean,
    ): Boolean {
        if (finishLatched) return false
        if (!isRemoteOffload || isLiveStream || seekInFlight) return false
        if (streamLoadGen != activeStreamGen || !genRenderedFirstFrame) return false
        if (durationMs <= 0L || positionMs <= 0L) return false
        if (!isCleanStreamEof) return false
        val remaining = durationMs - positionMs
        return remaining <= TAIL_FINISH_WINDOW_MS
    }

    /** Idempotent single-finish latch so `reportFinish` / `advanceToNext` fires at most once per item. */
    fun tryLatchFinish(): Boolean {
        if (finishLatched) return false
        finishLatched = true
        return true
    }

    @JvmOverloads
    fun evaluateError(ctx: ErrorContext, nowMs: Long = clockMs()): Decision {
        if (ctx.isDestroyedOrPrivacyBlocked) {
            return Decision(ActionKind.IGNORE)
        }
        if (ctx.streamLoadGen != activeStreamGen) {
            return Decision(ActionKind.IGNORE)
        }
        if (ctx.isRemoteOffload && ctx.seekInFlight) {
            return Decision(ActionKind.RETIRE_STALE_SEEK)
        }
        if (shouldTreatRemoteEndAsCleanFinish(
                streamLoadGen = ctx.streamLoadGen,
                isRemoteOffload = ctx.isRemoteOffload,
                isLiveStream = ctx.isLiveStream,
                seekInFlight = ctx.seekInFlight,
                positionMs = ctx.positionMs,
                durationMs = ctx.durationMs,
                isCleanStreamEof = ctx.isCleanStreamEof,
            )
        ) {
            return Decision(ActionKind.CLEAN_TAIL_FINISH, resumePositionMs = ctx.durationMs)
        }
        if (ctx.isDomainException || ctx.isTrueUnsupportedFormat) {
            return Decision(ActionKind.FAIL_TO_UI)
        }
        // Startup failures (0 real video frames rendered) NEVER masquerade as mid-playback recovery,
        // even when resuming from a non-zero watch-history offset.
        if (!itemEverRenderedFrame) {
            return Decision(ActionKind.FAIL_TO_UI)
        }
        if (!isMidPlaybackRecoverableError(ctx.errorCode, ctx.httpStatusCode)) {
            return Decision(ActionKind.FAIL_TO_UI)
        }

        val chain = ensureOrOpenChain(nowMs) ?: return Decision(ActionKind.FAIL_TO_UI)
        val remainingMs = chain.deadlineAtMs - nowMs
        if (remainingMs <= 0L || chain.actionsTaken >= MAX_ACTIONS_PER_CHAIN) {
            activeChain = null
            return Decision(ActionKind.FAIL_TO_UI)
        }

        val resumePos = ctx.positionMs.coerceAtLeast(0L)
        if (ctx.isRemoteOffload) {
            if (!chain.remoteReconnectUsed) {
                chain.remoteReconnectUsed = true
                chain.actionsTaken++
                val delay = minOf(RETRY_BACKOFF_STEP1_MS, remainingMs)
                return Decision(
                    kind = ActionKind.REMOTE_RECONNECT,
                    delayMs = delay,
                    resumePositionMs = resumePos,
                    remainingChainBudgetMs = (remainingMs - delay).coerceAtLeast(1L),
                )
            }
            if (!chain.remoteFallbackUsed) {
                chain.remoteFallbackUsed = true
                chain.actionsTaken++
                return Decision(
                    kind = ActionKind.FALLBACK_TO_ORIGINAL_STREAM,
                    delayMs = 0L,
                    resumePositionMs = resumePos,
                    remainingChainBudgetMs = remainingMs,
                )
            }
            if (ctx.isPluginSource && !chain.pluginForceRefreshUsed) {
                chain.pluginForceRefreshUsed = true
                chain.actionsTaken++
                return Decision(
                    kind = ActionKind.PLUGIN_FORCE_REFRESH,
                    delayMs = 0L,
                    resumePositionMs = resumePos,
                    remainingChainBudgetMs = remainingMs,
                )
            }
            activeChain = null
            return Decision(ActionKind.FAIL_TO_UI)
        }

        // Normal (non-remote) stream: up to 2 in-place retries (400ms, 1200ms) + 1 plugin forceRefresh.
        if (chain.normalRetriesUsed == 0 && !chain.remoteFallbackUsed) {
            chain.normalRetriesUsed = 1
            chain.actionsTaken++
            val delay = minOf(RETRY_BACKOFF_STEP1_MS, remainingMs)
            return Decision(
                kind = ActionKind.RETRY_IN_PLACE,
                delayMs = delay,
                resumePositionMs = resumePos,
                remainingChainBudgetMs = (remainingMs - delay).coerceAtLeast(1L),
            )
        }
        if (chain.normalRetriesUsed == 1 && !chain.remoteFallbackUsed) {
            chain.normalRetriesUsed = 2
            chain.actionsTaken++
            val delay = minOf(RETRY_BACKOFF_STEP2_MS, remainingMs)
            return Decision(
                kind = ActionKind.RETRY_IN_PLACE,
                delayMs = delay,
                resumePositionMs = resumePos,
                remainingChainBudgetMs = (remainingMs - delay).coerceAtLeast(1L),
            )
        }
        if (ctx.isPluginSource && !chain.pluginForceRefreshUsed) {
            chain.pluginForceRefreshUsed = true
            chain.actionsTaken++
            return Decision(
                kind = ActionKind.PLUGIN_FORCE_REFRESH,
                delayMs = 0L,
                resumePositionMs = resumePos,
                remainingChainBudgetMs = remainingMs,
            )
        }
        activeChain = null
        return Decision(ActionKind.FAIL_TO_UI)
    }

    private fun ensureOrOpenChain(nowMs: Long): ActiveChain? {
        activeChain?.let { existing ->
            return existing
        }
        pruneRollingWindow(nowMs)
        if (rollingChainStartsMs.size >= MAX_CHAINS_PER_ROLLING_WINDOW) {
            return null
        }
        rollingChainStartsMs.addLast(nowMs)
        return ActiveChain(
            startedAtMs = nowMs,
            deadlineAtMs = nowMs + CHAIN_HARD_DEADLINE_MS,
        ).also { activeChain = it }
    }

    private fun pruneRollingWindow(nowMs: Long) {
        val cutoff = nowMs - ROLLING_WINDOW_MS
        while (rollingChainStartsMs.isNotEmpty() && rollingChainStartsMs.first() < cutoff) {
            rollingChainStartsMs.removeFirst()
        }
    }

    companion object {
        const val CHAIN_HARD_DEADLINE_MS = 15_000L
        const val MAX_ACTIONS_PER_CHAIN = 3
        const val ROLLING_WINDOW_MS = 60_000L
        const val MAX_CHAINS_PER_ROLLING_WINDOW = 3
        const val HEALTHY_ADVANCE_REQUIRED_MS = 30_000L
        const val RETRY_BACKOFF_STEP1_MS = 400L
        const val RETRY_BACKOFF_STEP2_MS = 1_200L
        const val TAIL_FINISH_WINDOW_MS = 2_500L

        @JvmStatic
        fun isTrueUnsupportedOrLocalPermissionError(errorCode: Int): Boolean = when (errorCode) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            -> true
            in 6000..6999 -> true
            else -> false
        }

        @JvmStatic
        fun isMidPlaybackRecoverableError(errorCode: Int, httpStatusCode: Int?): Boolean {
            if (isTrueUnsupportedOrLocalPermissionError(errorCode)) return false
            if (httpStatusCode == 401 || httpStatusCode == 403 || httpStatusCode == 404 || httpStatusCode == 410) {
                return false
            }
            return when (errorCode) {
                in 2000..2999 -> true
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                -> true
                else -> false
            }
        }
    }
}
