package com.limelight.local

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.source.MediaSource as ExoMediaSource
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.headset.Headsets
import com.limelight.local.media.ContainerSupport
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.PlaybackFormatErrors
import com.limelight.local.media.PluginInternalException
import com.limelight.local.media.QualityOption
import com.limelight.local.media.SourceAuthFailedException
import com.limelight.local.media.SourceForbiddenException
import com.limelight.local.media.SourceKind
import com.limelight.local.media.SourceNeedsAuthException
import com.limelight.local.media.SourceNeedsSetupException
import com.limelight.local.media.SourceRateLimitedException
import com.limelight.local.media.SourceUnavailableException
import com.limelight.local.media.SourceUnsupportedException
import com.limelight.local.media.StereoHint
import com.limelight.local.plugin.DanmakuItem
import com.limelight.local.plugin.LiveDanmakuConfig
import com.limelight.local.plugin.PlaybackChapter
import com.limelight.local.plugin.PlaybackSessionController
import com.limelight.local.plugin.ResolvedPlaybackSession
import com.limelight.local.plugin.PluginCapability
import com.limelight.local.plugin.PluginHostGuards
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.plugin.PluginPlayback
import com.limelight.local.plugin.ProgressEvent
import com.limelight.local.stream.AndroidStringLookup
import com.limelight.local.stream.StringLookup
import com.limelight.local.subtitle.ExternalSubtitleSpec
import com.limelight.local.wall.PluginHost
import com.limelight.local.wall.SourceErrorDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Parameters passed from the wall to [LocalPlayerXR] for a plugin item.
 * Per `docs/specs/plugin-host-integration.md` §1.1 & §2.2, ONLY opaque IDs and resume metadata
 * cross the Intent boundary — never raw stream URLs or auth headers.
 */
data class PluginLaunchArgs(
    val instanceId: String,
    val sourceId: String,
    val itemId: String,
    val title: String?,
    val startMs: Long,
    val durationMs: Long?,
    val parentId: String? = null,
    val siblingQueue: List<Pair<String, String>> = emptyList(),
    val queueIndex: Int = 0,
)

/**
 * Helper building/parsing plugin launch intents and enforcing the non-plugin cast/external-open
 * boundary guard (`docs/specs/plugin-host-integration.md` §1.4 & §2.4).
 */
object PluginPlayerLaunch {
    @JvmStatic
    @JvmOverloads
    fun createIntent(
        context: Context,
        instanceId: String,
        sourceId: String,
        itemId: String,
        title: String?,
        startMs: Long = 0L,
        durationMs: Long? = null,
        parentId: String? = null,
        siblingQueue: List<Pair<String, String>> = emptyList(),
        stereoHint: StereoHint = StereoHint.MONO,
    ): Intent {
        val intent = Intent(context, LocalPlayerXR::class.java)
            .putExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID, instanceId)
            .putExtra(LocalPlayerXR.EXTRA_SOURCE_ID, sourceId)
            .putExtra(LocalPlayerXR.EXTRA_ITEM_ID, itemId)
            .putExtra(LocalPlayerXR.EXTRA_START_MS, startMs.coerceAtLeast(0L))
        // Attach headset VR launch categories (e.g. com.oculus.intent.category.VR on Quest)
        // and FLAG_ACTIVITY_NEW_TASK so Horizon OS enters immersive mode cleanly.
        for (category in Headsets.VR_LAUNCH_CATEGORIES) {
            intent.addCategory(category)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!title.isNullOrBlank()) {
            intent.putExtra(LocalPlayerXR.EXTRA_TITLE, title)
        }
        if (durationMs != null && durationMs > 0L) {
            intent.putExtra(LocalPlayerXR.EXTRA_DURATION_MS, durationMs)
        }
        if (!parentId.isNullOrBlank()) {
            intent.putExtra(LocalPlayerXR.EXTRA_PARENT_ID, parentId)
        }
        if (stereoHint != StereoHint.MONO) {
            intent.putExtra(LocalPlayerXR.EXTRA_STEREO_HINT, stereoHint.name)
        }
        com.limelight.local.privacy.PrivacyLaunchGate.stamp(intent)
        // Only opaque itemIds and display titles cross the Intent boundary (never URLs or headers).
        // Bilateral queue validation: deduplicate, match current itemId strictly, and
        // omit queue when current itemId is absent (degrading to 1-element queue instead of index 0).
        val validated = PlaybackQueueValidator.validatePluginQueue(itemId, title, siblingQueue)
        if (validated.items.size > 1) {
            intent.putStringArrayListExtra(
                LocalPlayerXR.EXTRA_QUEUE_IDS,
                ArrayList(validated.items.map { it.first }),
            )
            intent.putStringArrayListExtra(
                LocalPlayerXR.EXTRA_QUEUE_TITLES,
                ArrayList(validated.items.map { it.second }),
            )
            intent.putExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, validated.index)
        }
        return intent
    }

    @JvmStatic
    fun parseIntent(intent: Intent?): PluginLaunchArgs? {
        if (intent == null) return null
        val instanceId = intent.getStringExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val itemId = intent.getStringExtra(LocalPlayerXR.EXTRA_ITEM_ID)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sourceId = intent.getStringExtra(LocalPlayerXR.EXTRA_SOURCE_ID)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: PluginMediaSource.sourceIdFor(instanceId)
        val startMs = intent.getLongExtra(LocalPlayerXR.EXTRA_START_MS, 0L).coerceAtLeast(0L)
        val rawDur = intent.getLongExtra(LocalPlayerXR.EXTRA_DURATION_MS, 0L)
        val title = intent.getStringExtra(LocalPlayerXR.EXTRA_TITLE)
        val rawIds = intent.getStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_IDS).orEmpty()
        val rawTitles = intent.getStringArrayListExtra(LocalPlayerXR.EXTRA_QUEUE_TITLES).orEmpty()
        val rawQueue = ArrayList<Pair<String, String>>(rawIds.size)
        for (i in rawIds.indices) {
            val id = rawIds[i]?.trim().orEmpty()
            if (id.isEmpty()) continue
            val t = rawTitles.getOrNull(i)?.trim().orEmpty().ifEmpty { id }
            rawQueue += id to t
        }
        val rawIdx = intent.getIntExtra(LocalPlayerXR.EXTRA_QUEUE_INDEX, -1)
        val validated = PlaybackQueueValidator.validatePluginQueue(itemId, title, rawQueue, rawIdx)
        val multiQueue = validated.items.size > 1
        return PluginLaunchArgs(
            instanceId = instanceId,
            sourceId = sourceId,
            itemId = itemId,
            title = title,
            startMs = startMs,
            durationMs = rawDur.takeIf { it > 0L },
            parentId = intent.getStringExtra(LocalPlayerXR.EXTRA_PARENT_ID)?.trim()?.takeIf { it.isNotEmpty() },
            siblingQueue = if (multiQueue) validated.items else emptyList(),
            queueIndex = if (multiQueue) validated.index else 0,
        )
    }

    /**
     * Computes the resume position when the user clicks Retry after a mid-playback failure:
     * prefers the player's current position if > 0, then the last observed playback position
     * before failure, and finally falls back to the initial start position.
     */
    @JvmStatic
    fun computeRetryPositionMs(
        currentPlayerPosMs: Long,
        lastKnownPositionMs: Long,
        fallbackStartMs: Long,
    ): Long = when {
        currentPlayerPosMs > 0L -> currentPlayerPosMs
        lastKnownPositionMs > 0L -> lastKnownPositionMs
        else -> fallbackStartMs.coerceAtLeast(0L)
    }

    @JvmStatic
    fun withResumePosition(args: PluginLaunchArgs, resumePositionMs: Long): PluginLaunchArgs =
        args.copy(startMs = resumePositionMs.coerceAtLeast(0L))
}

/**
 * Resolved Media3 source and non-sensitive playback metadata ready for [LocalPlayerXR].
 */
@OptIn(UnstableApi::class)
data class LoadedPluginMedia(
    val mediaSource: ExoMediaSource,
    val resumePositionMs: Long,
    val durationMs: Long?,
    val isLive: Boolean,
    val subtitleCount: Int,
    val stereoHint: StereoHint,
    val selectedQualityId: String?,
    val sessionId: String?,
    val sourceName: String,
    val externalSubtitles: List<ExternalSubtitleSpec> = emptyList(),
    /** The plugin's `qualities` for this stream, in the plugin's order (may be empty). */
    val qualities: List<QualityOption> = emptyList(),
    /** Optional chapter/segment markers (`intro`, `outro`, `sponsor`, `chapter`, `highlight`). */
    val chapters: List<PlaybackChapter> = emptyList(),
    /** Optional native host live danmaku descriptor (bypasses QuickJS `callMutex`). */
    val liveDanmaku: LiveDanmakuConfig? = null,
)

/**
 * A quality the plugin has resolved and the host has planned, but that is not
 * playing yet. Hand it back to [PluginPlayerSession.commitQualitySwitch] once
 * the player reports READY on [media]; drop it to keep the previous quality.
 */
@OptIn(UnstableApi::class)
class PreparedQualitySwitch internal constructor(
    internal val controller: PlaybackSessionController,
    internal val session: ResolvedPlaybackSession,
    val media: LoadedPluginMedia,
    /** [PluginPlayerSession] load this was prepared under; a newer load makes it stale. */
    internal val loadGeneration: Int = 0,
    internal val source: PluginMediaSource? = null,
) {
    /** The quality the plugin says this stream is (may differ from the one asked for). */
    val qualityId: String? get() = session.selectedQualityId
}

/** Localized Chinese error text shown inside [LocalPlayerXR] / [TransportBar]. */
data class PlayerErrorUi(
    val reason: String,
    val canRetry: Boolean,
    /**
     * The plugin refused this stream (Forbidden), so another quality may still play:
     * the player offers 「切换其他清晰度」 when it knows one.
     */
    val switchQuality: Boolean = false,
)

/**
 * A plugin result that belongs to a load which a newer load has replaced. It is a
 * [CancellationException] so the session's own coroutines drop it without a callback.
 */
internal class StalePlaybackResultException : CancellationException("superseded by a newer load")

/**
 * Manages one plugin playback lifecycle inside [LocalPlayerXR]:
 * - Loads playback exclusively via [PluginPlayback.createSessionController] + `createMediaSource`
 *   (never exposing or reading raw stream URLs/headers).
 * - Automatically refreshes expired (`expiresAt`) or HTTP 401/403/410 sessions and resumes from
 *   the current playback position.
 * - Reports `START` / periodic `PROGRESS` (every 10s) / `PAUSE` / `FINISH` / `STOP` through
 *   [com.limelight.local.plugin.PluginProgressCapability] when declared by the plugin manifest.
 * - Maps all plugin & ExoPlayer errors to Simplified Chinese copy without raw error codes.
 */
@OptIn(UnstableApi::class)
class PluginPlayerSession(
    private val openPluginSource: suspend (instanceId: String) -> PluginMediaSource,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val progressIntervalMs: Long = PROGRESS_REPORT_INTERVAL_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val checkNeedsPermissionReconfirm: suspend (instanceId: String) -> Boolean = { false },
) : Closeable {

    /**
     * Every async call ends with exactly one of these methods on the callback dispatcher,
     * also when a newer load replaced it or the session closed ([onDiscarded]).
     */
    interface LoadCallback {
        fun onLoaded(media: LoadedPluginMedia)
        fun onFailed(error: Throwable)
        /** A newer load replaced this one, or the session closed: nothing of it is to be used. */
        fun onDiscarded()
    }

    /** Ends with exactly one call, as [LoadCallback]. */
    interface RefreshCallback {
        fun onRefreshed(media: LoadedPluginMedia)
        fun onNoRefreshNeeded()
        fun onFailed(error: Throwable)
        /** A newer load replaced the stream this refresh was for, or the session closed. */
        fun onDiscarded()
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val closed = AtomicBoolean(false)
    private val consecutiveProactiveRefreshes = AtomicInteger(0)
    private val consecutiveReactiveRefreshes = AtomicInteger(0)
    private val proactiveRefreshExhausted = AtomicBoolean(false)
    private val startReported = AtomicBoolean(false)
    private val finishReported = AtomicBoolean(false)
    private val stopReported = AtomicBoolean(false)
    private val lastPeriodicReportMs = AtomicLong(0L)

    /**
     * Bumped by every [load]. Async results (load, URL refresh, rollback rebuild, quality
     * prepare) capture it and change no session state unless it still matches, so a
     * result for the previous item can never overwrite the next item's session.
     */
    private val loadGeneration = AtomicInteger(0)
    private val stateLock = Any()

    /** Generation of the load whose controller is installed; behind [loadGeneration] while a newer load runs. */
    @Volatile
    private var installedGeneration = 0

    @Volatile
    private var activeSource: PluginMediaSource? = null

    @Volatile
    private var controller: PlaybackSessionController? = null

    @Volatile
    private var activeItemId: String? = null

    @Volatile
    private var activeSessionId: String? = null

    /** Where [activeSessionId] was set up to play from; released at this position if it never starts. */
    @Volatile
    private var activeSessionSetupMs: Long = 0L

    /**
     * The last session handover's `stop`/`start` reports. Every later report of this
     * session waits for it, so the new session's `pause` or `stop` never reaches the
     * plugin before its `start`.
     */
    @Volatile
    private var handoverReports: Job? = null

    @Volatile
    private var fallbackDurationMs: Long? = null

    @Volatile
    private var currentExpiresAtMs: Long? = null

    @Volatile
    private var permissionReconfirmNeeded: Boolean = false

    val sourceName: String
        get() = activeSource?.source?.name.orEmpty()

    val needsPermissionReconfirm: Boolean
        get() = permissionReconfirmNeeded

    val supportsProgress: Boolean
        get() = activeSource?.capabilities?.contains(PluginCapability.PROGRESS) == true

    val supportsDanmaku: Boolean
        get() = activeSource?.capabilities?.contains(PluginCapability.DANMAKU) == true

    /**
     * Fetches one time window `[fromMs, toMs)` of danmaku strictly through the active plugin's
     * [PluginMediaSource.danmaku] bridge (plugin-protocol.md §4 / G4).
     */
    suspend fun fetchDanmaku(fromMs: Long, toMs: Long): List<DanmakuItem> {
        val src = activeSource ?: return emptyList()
        val id = activeItemId ?: return emptyList()
        if (!src.capabilities.contains(PluginCapability.DANMAKU)) return emptyList()
        return src.danmaku(itemId = id, fromMs = fromMs, toMs = toMs)
    }

    /**
     * Idle-only non-blocking danmaku fetch (~5 s timeout) returning `null` if the plugin instance
     * is busy (e.g. running `playback` or stream refresh), so danmaku never starves playback.
     */
    suspend fun fetchDanmakuIfIdle(fromMs: Long, toMs: Long): List<DanmakuItem>? {
        val src = activeSource ?: return emptyList()
        val id = activeItemId ?: return emptyList()
        if (!src.capabilities.contains(PluginCapability.DANMAKU)) return emptyList()
        return src.danmakuIfIdle(itemId = id, fromMs = fromMs, toMs = toMs)
    }

    /**
     * Opens [itemId] on a fresh session controller. [quality] is null for a new item
     * (the plugin picks, usually from its own "default quality" setting). Retry and
     * auto-recovery of the same item pass the quality the viewer chose in the palette;
     * if the plugin now refuses that quality (locked, forbidden, unsupported) the load
     * falls back to the plugin's own choice instead of failing the whole retry.
     *
     * The reported session it replaces ends here: one that never started is released;
     * a started one of the same item (a retry) gets `stop` at [resumePositionMs]. Leaving
     * a started item for another one, report `stop` at the real position first.
     */
    suspend fun load(
        instanceId: String,
        itemId: String,
        resumePositionMs: Long,
        fallbackDurationMs: Long?,
        quality: String? = null,
    ): LoadedPluginMedia = loadFor(
        beginLoad(itemId, resumePositionMs), instanceId, itemId, resumePositionMs, fallbackDurationMs, quality,
    )

    /** Starts a load: retires the reported session and takes the generation that makes every older result stale. */
    private fun beginLoad(itemId: String, resumePositionMs: Long): Int = synchronized(stateLock) {
        retireReportedSession(itemId, resumePositionMs)
        loadGeneration.incrementAndGet()
    }

    /** [load] under generation [gen]; throws [StalePlaybackResultException] once a newer load started. */
    private suspend fun loadFor(
        gen: Int,
        instanceId: String,
        itemId: String,
        resumePositionMs: Long,
        fallbackDurationMs: Long?,
        quality: String?,
    ): LoadedPluginMedia {
        val reconfirm = runCatching { checkNeedsPermissionReconfirm(instanceId) }.getOrDefault(false)
        if (gen == loadGeneration.get()) this.permissionReconfirmNeeded = reconfirm
        val pluginSource = openPluginSource(instanceId)
        val ctrl = PluginPlayback.createSessionController(pluginSource, clockMs = clockMs)
        val session = try {
            ctrl.load(
                itemId = itemId,
                quality = quality,
                resumePositionMs = resumePositionMs,
                fallbackDurationMs = fallbackDurationMs,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (quality == null || !isQualityRefusal(e)) throw e
            LimeLog.warning("depth3d: plugin refused the kept quality on reload (${e.javaClass.simpleName}); using the plugin default")
            ctrl.load(
                itemId = itemId,
                resumePositionMs = resumePositionMs,
                fallbackDurationMs = fallbackDurationMs,
            )
        }
        val exoMediaSource = ctrl.createMediaSource(session, includeSidecarSubtitles = false)
        val externalSubs = ctrl.buildExternalSubtitleSpecs(session)

        synchronized(stateLock) {
            if (gen != loadGeneration.get() || closed.get()) {
                LimeLog.info("depth3d: dropped a plugin load that a newer load replaced")
                releaseUnplayed(pluginSource, itemId, session.info.sessionId, session.resumePositionMs, session.info.durationMs ?: 0L)
                throw StalePlaybackResultException()
            }
            this.installedGeneration = gen
            this.activeSource = pluginSource
            this.controller = ctrl
            this.activeItemId = itemId
            this.activeSessionId = session.info.sessionId
            this.activeSessionSetupMs = session.resumePositionMs
            this.fallbackDurationMs = session.info.durationMs ?: fallbackDurationMs
            this.currentExpiresAtMs = session.info.expiresAtMs
            this.consecutiveProactiveRefreshes.set(0)
            this.consecutiveReactiveRefreshes.set(0)
            // If initial URL is valid right now but has <=60s TTL, avoid proactive refresh thrashing;
            // real HTTP 401/403/410 playback errors will still trigger error-based refresh (#6).
            val initExp = session.info.expiresAtMs
            val now = clockMs()
            val isShortTtlValidNow = initExp != null && initExp > now && (initExp - now) <= PROACTIVE_REFRESH_LEAD_MS
            this.proactiveRefreshExhausted.set(isShortTtlValidNow)
            this.startReported.set(false)
            this.finishReported.set(false)
            this.stopReported.set(false)
            this.lastPeriodicReportMs.set(0L)
        }

        return LoadedPluginMedia(
            mediaSource = exoMediaSource,
            resumePositionMs = session.resumePositionMs,
            durationMs = session.info.durationMs ?: fallbackDurationMs,
            isLive = session.info.isLive,
            subtitleCount = session.info.subtitles.size,
            stereoHint = session.info.stereoHint,
            selectedQualityId = session.selectedQualityId,
            sessionId = session.info.sessionId,
            sourceName = pluginSource.source.name,
            externalSubtitles = externalSubs,
            qualities = session.info.qualities,
            chapters = session.chapters,
            liveDanmaku = session.liveDanmaku,
        )
    }

    fun loadAsync(
        instanceId: String,
        itemId: String,
        resumePositionMs: Long,
        fallbackDurationMs: Long?,
        callback: LoadCallback,
    ) = loadAsync(instanceId, itemId, resumePositionMs, fallbackDurationMs, null, callback)

    fun loadAsync(
        instanceId: String,
        itemId: String,
        resumePositionMs: Long,
        fallbackDurationMs: Long?,
        quality: String?,
        callback: LoadCallback,
    ) {
        // Taken now, on the caller's thread, so a load started later always wins.
        val gen = beginLoad(itemId, resumePositionMs)
        // A load (or its failure) that was replaced must not touch the new item. What it
        // installed before being replaced is retired by the newer load or by close().
        launchForCallback(
            stillCurrent = { gen == loadGeneration.get() },
            work = { loadFor(gen, instanceId, itemId, resumePositionMs, fallbackDurationMs, quality) },
            onResult = callback::onLoaded,
            onError = callback::onFailed,
            onDiscarded = callback::onDiscarded,
        )
    }

    /**
     * Runs [work] on the session scope and ends with exactly one of [onResult], [onError]
     * and [onDiscarded] on [callbackDispatcher]. It is [onDiscarded] when [work] found its
     * result stale, when [stillCurrent] is false at delivery (a newer load started), or
     * when the session closed first; a result that was produced but not delivered goes to
     * [release].
     */
    private fun <T> launchForCallback(
        stillCurrent: () -> Boolean,
        work: suspend () -> T,
        onResult: (T) -> Unit,
        onError: (Throwable) -> Unit,
        onDiscarded: () -> Unit,
        release: (T) -> Unit = {},
    ) {
        val ended = AtomicBoolean(false)
        val produced = AtomicReference<Produced<T>?>(null)
        fun discard() {
            if (!ended.compareAndSet(false, true)) return
            produced.getAndSet(null)?.let { release(it.value) }
            onDiscarded()
        }
        val job = scope.launch {
            val outcome: Result<T> = try {
                Result.success(work()).also { r -> produced.set(Produced(r.getOrThrow())) }
            } catch (e: StalePlaybackResultException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            withContext(callbackDispatcher) {
                if (outcome.exceptionOrNull() is StalePlaybackResultException || closed.get() || !stillCurrent()) {
                    discard()
                } else if (ended.compareAndSet(false, true)) {
                    produced.set(null)
                    outcome.fold(onResult, onError)
                }
            }
        }
        // Cancelled by close() before it could answer: still one terminal call.
        job.invokeOnCompletion {
            if (!ended.get()) callbackRescueScope.launch(callbackDispatcher) { discard() }
        }
    }

    private class Produced<T>(val value: T)

    private fun isLiterallyExpired(nowMs: Long = clockMs()): Boolean {
        val exp = currentExpiresAtMs ?: return false
        return exp <= nowMs
    }

    fun markPlaybackReady() {
        val now = clockMs()
        // Reset error/refresh counters whenever the stream is valid right now (including short-TTL
        // streams that disabled proactive polling so error-based 401/403/410 recovery keeps working).
        if (!isLiterallyExpired(now)) {
            consecutiveProactiveRefreshes.set(0)
            consecutiveReactiveRefreshes.set(0)
            val exp = currentExpiresAtMs
            val isShortTtl = exp != null && (exp - now) <= PROACTIVE_REFRESH_LEAD_MS
            if (!isShortTtl && controller?.isExpired(now) != true) {
                proactiveRefreshExhausted.set(false)
            }
        }
    }

    fun shouldProactiveRefresh(): Boolean {
        if (proactiveRefreshExhausted.get()) return false
        return controller?.isExpired(clockMs()) == true
    }

    @JvmOverloads
    fun canAttemptAutoRefresh(httpStatusCode: Int?, forceRefresh: Boolean = false): Boolean {
        val ctrl = controller ?: return false
        val isAuthOrGone = httpStatusCode == 401 || httpStatusCode == 403 || httpStatusCode == 410
        if (!forceRefresh && !isAuthOrGone && !ctrl.isExpired(clockMs())) return false
        return consecutiveReactiveRefreshes.get() < MAX_CONSECUTIVE_ERROR_REFRESHES
    }

    /**
     * Fetches a new URL for the playing item when it expired, got HTTP 401/403/410, or when
     * [forceRefresh] is explicitly requested after a mid-playback truncation. A new `session`
     * from the plugin takes over reporting: `stop` for the old one and `start` for the new one
     * at [currentPositionMs], then `pause` when not [playing].
     */
    @JvmOverloads
    suspend fun refreshIfExpiredOrFailed(
        currentPositionMs: Long,
        httpStatusCode: Int? = null,
        playing: Boolean = true,
        forceRefresh: Boolean = false,
    ): LoadedPluginMedia? = refreshFor(loadGeneration.get(), currentPositionMs, httpStatusCode, playing, forceRefresh)

    private suspend fun refreshFor(
        gen: Int,
        currentPositionMs: Long,
        httpStatusCode: Int?,
        playing: Boolean,
        forceRefresh: Boolean = false,
    ): LoadedPluginMedia? {
        val ctrl = controller ?: return null
        val src = activeSource ?: return null
        val itemId = activeItemId
        val startSession = activeSessionId
        // A newer load started (or is running): the stream this was for is going away.
        requireCurrent(gen, ctrl, itemId)
        val isHttpTriggered = httpStatusCode == 401 || httpStatusCode == 403 || httpStatusCode == 410
        val isReactive = forceRefresh || isHttpTriggered
        if (!isReactive && !ctrl.isExpired(clockMs())) {
            return null
        }
        val attempt = if (isReactive) {
            consecutiveReactiveRefreshes.incrementAndGet()
        } else {
            consecutiveProactiveRefreshes.incrementAndGet()
        }
        if (attempt > MAX_CONSECUTIVE_ERROR_REFRESHES) {
            if (!isReactive) {
                proactiveRefreshExhausted.set(true)
                throw SourceUnavailableException("播放地址已过期且多次刷新仍失败，请稍后重试。")
            }
            return null
        }
        val refreshed = ctrl.refreshIfExpiredOrFailed(
            currentPositionMs = currentPositionMs.coerceAtLeast(0L),
            httpStatusCode = httpStatusCode,
            fallbackDurationMs = fallbackDurationMs,
            forceRefresh = forceRefresh,
        ) ?: return null

        val exoMediaSource = ctrl.createMediaSource(refreshed, includeSidecarSubtitles = false)
        val externalSubs = ctrl.buildExternalSubtitleSpecs(refreshed)
        val newSession = refreshed.info.sessionId
        val durationMs = refreshed.info.durationMs ?: fallbackDurationMs ?: 0L
        synchronized(stateLock) {
            if (!isCurrent(gen, ctrl, itemId)) {
                LimeLog.info("depth3d: dropped a plugin result for a session that was replaced")
                if (itemId != null && newSession != startSession) {
                    releaseUnplayed(src, itemId, newSession, currentPositionMs, durationMs)
                }
                throw StalePlaybackResultException()
            }
            val now = clockMs()
            val exp = refreshed.info.expiresAtMs
            currentExpiresAtMs = exp
            // Only abort if the refreshed URL is LITERALLY already expired (expiresAt <= now).
            // If it is valid right now but within the <=60s proactive lead window, stop proactive
            // polling and continue playing normally; real HTTP errors still trigger error refresh (#6).
            if (exp != null && exp <= now) {
                proactiveRefreshExhausted.set(true)
                if (itemId != null) releaseUnplayed(src, itemId, newSession, currentPositionMs, durationMs)
                throw SourceUnavailableException("播放地址刷新后仍已过期，请稍后重试。")
            }
            if (exp != null && (exp - now) <= PROACTIVE_REFRESH_LEAD_MS) {
                proactiveRefreshExhausted.set(true)
            }
            fallbackDurationMs = refreshed.info.durationMs ?: fallbackDurationMs
            replaceReportedSession(newSession, currentPositionMs, durationMs, playing)
        }
        return LoadedPluginMedia(
            mediaSource = exoMediaSource,
            resumePositionMs = refreshed.resumePositionMs,
            durationMs = refreshed.info.durationMs ?: fallbackDurationMs,
            isLive = refreshed.info.isLive,
            subtitleCount = refreshed.info.subtitles.size,
            stereoHint = refreshed.info.stereoHint,
            selectedQualityId = refreshed.selectedQualityId,
            sessionId = refreshed.info.sessionId,
            sourceName = src.source.name,
            externalSubtitles = externalSubs,
            qualities = refreshed.info.qualities,
            chapters = refreshed.chapters,
            liveDanmaku = refreshed.liveDanmaku,
        )
    }

    fun refreshAsync(
        currentPositionMs: Long,
        httpStatusCode: Int?,
        callback: RefreshCallback,
    ) = refreshAsync(currentPositionMs, httpStatusCode, true, callback)

    fun refreshAsync(
        currentPositionMs: Long,
        httpStatusCode: Int?,
        playing: Boolean,
        callback: RefreshCallback,
    ) = refreshAsync(currentPositionMs, httpStatusCode, playing, false, callback)

    /** [refreshIfExpiredOrFailed] in the background; [forceRefresh] penetrates to controller without faking HTTP 403. */
    fun refreshAsync(
        currentPositionMs: Long,
        httpStatusCode: Int?,
        playing: Boolean,
        forceRefresh: Boolean,
        callback: RefreshCallback,
    ) {
        // Taken now, on the caller's thread, so a load started later always wins.
        val gen = loadGeneration.get()
        launchForCallback(
            stillCurrent = { gen == loadGeneration.get() },
            work = { refreshFor(gen, currentPositionMs, httpStatusCode, playing, forceRefresh) },
            onResult = { refreshed -> if (refreshed != null) callback.onRefreshed(refreshed) else callback.onNoRefreshNeeded() },
            onError = callback::onFailed,
            onDiscarded = callback::onDiscarded,
        )
    }

    /**
     * Throws [StalePlaybackResultException] unless [ctrl] / [itemId] under [gen] are still the
     * live session: not closed, no newer load started, and none is still running (it
     * replaces them).
     */
    private fun requireCurrent(gen: Int, ctrl: PlaybackSessionController, itemId: String?) {
        if (!isCurrent(gen, ctrl, itemId)) {
            LimeLog.info("depth3d: dropped a plugin result for a session that was replaced")
            throw StalePlaybackResultException()
        }
    }

    private fun isCurrent(gen: Int, ctrl: PlaybackSessionController, itemId: String?): Boolean =
        !closed.get() && gen == loadGeneration.get() && gen == installedGeneration && controller === ctrl &&
            activeItemId == itemId

    // ---- Quality switching (palette 清晰度 row) ----

    /** Ends with exactly one call, as [LoadCallback]. */
    interface QualitySwitchCallback {
        fun onPrepared(prepared: PreparedQualitySwitch)
        fun onFailed(error: Throwable)
        /** A newer load replaced the item, or the session closed; the prepared stream was released. */
        fun onDiscarded()
    }

    /** Quality of the stream that is playing now, as the plugin reported it. */
    val committedQualityId: String?
        get() = controller?.committedQualityId

    /**
     * Resolves [qualityId] for the current item without changing what is playing or
     * what later refreshes fetch. Locked options throw [SourceForbiddenException]
     * with the plugin's reason before any plugin call.
     */
    suspend fun prepareQualitySwitch(qualityId: String, positionMs: Long): PreparedQualitySwitch =
        prepareFor(loadGeneration.get(), qualityId, positionMs)

    private suspend fun prepareFor(gen: Int, qualityId: String, positionMs: Long): PreparedQualitySwitch {
        val ctrl = controller ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val src = activeSource ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val itemId = activeItemId
        requireCurrent(gen, ctrl, itemId)
        val session = ctrl.prepareQuality(
            qualityId = qualityId,
            currentPositionMs = positionMs.coerceAtLeast(0L),
            fallbackDurationMs = fallbackDurationMs,
        )
        val prepared = PreparedQualitySwitch(ctrl, session, toLoadedMedia(ctrl, session, src), gen, src)
        val exp = session.info.expiresAtMs
        if (exp != null && exp <= clockMs()) {
            abandonQualitySwitch(prepared, positionMs)
            throw SourceUnavailableException("播放地址刷新后仍已过期，请稍后重试。")
        }
        if (!isCurrent(gen, ctrl, itemId)) {
            // Another item opened, or is opening, while the plugin was answering.
            abandonQualitySwitch(prepared, positionMs)
            throw StalePlaybackResultException()
        }
        return prepared
    }

    fun prepareQualitySwitchAsync(qualityId: String, positionMs: Long, callback: QualitySwitchCallback) {
        val gen = loadGeneration.get()
        launchForCallback(
            stillCurrent = { gen == loadGeneration.get() },
            work = { prepareFor(gen, qualityId, positionMs) },
            onResult = callback::onPrepared,
            onError = callback::onFailed,
            onDiscarded = callback::onDiscarded,
            release = { prepared -> abandonQualitySwitch(prepared, positionMs) },
        )
    }

    /**
     * Tells the plugin that [prepared] will not be played (superseded, failed before it
     * played, rolled back, or the player closed) by sending `stop` for its session, so the
     * plugin can release what it set up for it (a server-side transcode, for example).
     * Nothing is sent when the plugin answered with the session that is playing, gave no
     * session, or does not declare `progress`. Runs on the process-wide report scope, so it
     * still goes out after [close].
     */
    fun abandonQualitySwitch(prepared: PreparedQualitySwitch, positionMs: Long) {
        val src = prepared.source ?: return
        val itemId = prepared.session.itemId ?: return
        releaseUnplayed(src, itemId, prepared.session.info.sessionId, positionMs, prepared.session.info.durationMs ?: 0L)
    }

    /**
     * One `stop` for [sessionId], a stream the plugin set up that will never play (an unused
     * quality, a result that a newer load replaced, a stream replaced before it started), so
     * the plugin can release it (protocol §11.5). Skipped without a session, for the session
     * that is playing, and for plugins without `progress`. Runs on the process-wide report
     * scope, so it still goes out after [close].
     */
    private fun releaseUnplayed(src: PluginMediaSource, itemId: String, sessionId: String?, positionMs: Long, durationMs: Long) {
        val sid = sessionId ?: return
        if (sid == activeSessionId) return
        sendDetached(src, itemId, positionMs, durationMs, listOf(ProgressEvent.STOP to sid))
    }

    /**
     * Sends [events] in order on the process-wide report scope (each with the final-stop
     * timeout), after [after] has finished, for [src] / [itemId] as they are now: neither
     * [close] nor a later load changes where they go.
     */
    private fun sendDetached(
        src: PluginMediaSource,
        itemId: String,
        positionMs: Long,
        durationMs: Long,
        events: List<Pair<ProgressEvent, String?>>,
        after: Job? = null,
    ): Job? {
        if (!src.capabilities.contains(PluginCapability.PROGRESS)) return after
        val pos = positionMs.coerceAtLeast(0L)
        val dur = resolveDuration(durationMs)
        return finalReportScope.launch {
            after?.join()
            for ((event, session) in events) {
                withTimeoutOrNull(FINAL_STOP_TIMEOUT_MS) {
                    try {
                        src.reportProgress(itemId = itemId, positionMs = pos, durationMs = dur, event = event, session = session)
                    } catch (e: Exception) {
                        // Our own timeout ends this report; anything the plugin threw only skips it.
                        if (e is CancellationException && !isActive) throw e
                        LimeLog.warning("depth3d: plugin progress ${event.name.lowercase()} failed: ${e.javaClass.simpleName}")
                    }
                }
            }
        }
    }

    /**
     * Makes [prepared] the playing quality: later URL refreshes and auto-recovery fetch
     * this quality. Returns false (and changes nothing) when [prepared] belongs to an
     * item or controller that has since been replaced.
     *
     * When the plugin gave the new stream another `session`, the reporting moves to it as
     * described at [replaceReportedSession] (protocol §11.5).
     */
    @JvmOverloads
    fun commitQualitySwitch(
        prepared: PreparedQualitySwitch,
        positionMs: Long = 0L,
        durationMs: Long = 0L,
        playing: Boolean = false,
    ): Boolean {
        synchronized(stateLock) {
            val ctrl = controller ?: return false
            if (closed.get() || prepared.loadGeneration != loadGeneration.get() || prepared.controller !== ctrl ||
                prepared.session.itemId != activeItemId
            ) {
                return false
            }
            adoptPrepared(ctrl, prepared, positionMs, durationMs, playing)
        }
        return true
    }

    private fun adoptPrepared(
        ctrl: PlaybackSessionController,
        prepared: PreparedQualitySwitch,
        positionMs: Long,
        durationMs: Long,
        playing: Boolean,
    ) {
        ctrl.commit(prepared.session)
        val info = prepared.session.info
        fallbackDurationMs = info.durationMs ?: fallbackDurationMs
        currentExpiresAtMs = info.expiresAtMs
        consecutiveProactiveRefreshes.set(0)
        consecutiveReactiveRefreshes.set(0)
        val exp = info.expiresAtMs
        val now = clockMs()
        proactiveRefreshExhausted.set(exp != null && (exp - now) <= PROACTIVE_REFRESH_LEAD_MS)
        replaceReportedSession(info.sessionId, positionMs, durationMs, playing)
    }

    /**
     * [newSession] takes over the reporting of the playing item (quality commit, URL
     * refresh, rollback rebuild). Call under [stateLock].
     *
     * If the old session was started and has no `stop`/`finish` yet, the plugin gets `stop`
     * for it and `start` for the new one at [positionMs], then `pause` when the player is
     * paused ([playing] false). The new session counts as started either way, so later
     * pauses, seeks and the final `stop` report the real position under it. An old session
     * that never started is released instead, and the next play starts the new one. The
     * reports go out in order on the process-wide report scope, so a close right after
     * does not drop them.
     */
    private fun replaceReportedSession(newSession: String?, positionMs: Long, durationMs: Long, playing: Boolean) {
        val old = activeSessionId
        activeSessionId = newSession
        activeSessionSetupMs = positionMs.coerceAtLeast(0L)
        if (old == newSession) return
        val src = activeSource ?: return
        val itemId = activeItemId ?: return
        if (finishReported.get() || stopReported.get()) return
        if (!startReported.get()) {
            if (old != null) sendDetached(src, itemId, positionMs, durationMs, listOf(ProgressEvent.STOP to old))
            return
        }
        lastPeriodicReportMs.set(clockMs())
        val events = mutableListOf(ProgressEvent.STOP to old, ProgressEvent.START to newSession)
        if (!playing) events += ProgressEvent.PAUSE to newSession
        handoverReports = sendDetached(src, itemId, positionMs, durationMs, events, after = handoverReports)
    }

    /**
     * A load starts. Ends the reported session it replaces: one that never started is
     * released at the position it was set up for; a started one gets `stop` at
     * [positionMs] when the load is for the same item ([nextItemId], a retry), and is left
     * to the caller otherwise. Call under [stateLock].
     */
    private fun retireReportedSession(nextItemId: String, positionMs: Long) {
        val src = activeSource ?: return
        val itemId = activeItemId ?: return
        if (finishReported.get() || stopReported.get()) return
        val sid = activeSessionId
        if (startReported.get()) {
            if (itemId != nextItemId) return
            stopReported.set(true)
            sendDetached(src, itemId, positionMs, 0L, listOf(ProgressEvent.STOP to sid))
        } else if (sid != null) {
            stopReported.set(true)
            sendDetached(src, itemId, activeSessionSetupMs, 0L, listOf(ProgressEvent.STOP to sid))
        }
    }

    /**
     * Rebuilds the committed (previous) quality at [positionMs] after a switch failed
     * mid-swap. Reuses the committed URLs while they are valid and re-fetches the same
     * quality once they have expired.
     */
    @JvmOverloads
    suspend fun rebuildCommitted(positionMs: Long, playing: Boolean = true): LoadedPluginMedia =
        rebuildFor(loadGeneration.get(), positionMs, playing)

    private suspend fun rebuildFor(gen: Int, positionMs: Long, playing: Boolean): LoadedPluginMedia {
        val ctrl = controller ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val src = activeSource ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val itemId = activeItemId ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val startSession = activeSessionId
        requireCurrent(gen, ctrl, itemId)
        val session = ctrl.load(
            itemId = itemId,
            quality = ctrl.committedQualityId,
            audio = ctrl.committedAudioId,
            resumePositionMs = positionMs.coerceAtLeast(0L),
            fallbackDurationMs = fallbackDurationMs,
        )
        val media = toLoadedMedia(ctrl, session, src)
        val newSession = session.info.sessionId
        synchronized(stateLock) {
            if (!isCurrent(gen, ctrl, itemId)) {
                LimeLog.info("depth3d: dropped a plugin result for a session that was replaced")
                // Still valid committed URLs come back with the session that was playing.
                if (newSession != startSession) {
                    releaseUnplayed(src, itemId, newSession, positionMs, session.info.durationMs ?: 0L)
                }
                throw StalePlaybackResultException()
            }
            currentExpiresAtMs = session.info.expiresAtMs
            replaceReportedSession(newSession, positionMs, session.info.durationMs ?: 0L, playing)
        }
        return media
    }

    fun rebuildCommittedAsync(positionMs: Long, callback: LoadCallback) =
        rebuildCommittedAsync(positionMs, true, callback)

    /** [rebuildCommitted] in the background; [playing] is whether the viewer has the player playing. */
    fun rebuildCommittedAsync(positionMs: Long, playing: Boolean, callback: LoadCallback) {
        val gen = loadGeneration.get()
        launchForCallback(
            stillCurrent = { gen == loadGeneration.get() },
            work = { rebuildFor(gen, positionMs, playing) },
            onResult = callback::onLoaded,
            onError = callback::onFailed,
            onDiscarded = callback::onDiscarded,
        )
    }

    /**
     * Starts a remote GPU stereo offload session for the currently committed plugin stream
     * while keeping raw URLs/headers encapsulated inside `local/plugin`.
     */
    @JvmOverloads
    fun startRemoteOffloadSession(
        host: String?,
        startMs: Long,
        engine: String,
        multiplier: Float,
        convergence: Float,
        codec: String = com.limelight.local.remote.RemoteStereoClient.DEFAULT_CODEC,
        audioTrackIndex: Int = 0,
        inpaint: Boolean = false,
        authToken: String? = null,
        vsrMode: String = com.limelight.preferences.PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE,
        vfiMode: String = com.limelight.preferences.PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE,
    ): com.limelight.local.remote.OffloadStartResult {
        val ctrl = controller
            ?: return com.limelight.local.remote.OffloadStartResult(false, error = "no_active_plugin_session")
        return ctrl.startRemoteOffloadSession(
            host = host,
            startMs = startMs,
            engine = engine,
            multiplier = multiplier,
            convergence = convergence,
            codec = codec,
            audioTrackIndex = audioTrackIndex,
            inpaint = inpaint,
            authToken = authToken,
            vsrMode = vsrMode,
            vfiMode = vfiMode,
        )
    }

    /**
     * Seeks an active remote GPU stereo offload session for the currently committed plugin stream
     * without leaking raw URLs/headers outside `local/plugin`.
     */
    @JvmOverloads
    fun seekRemoteOffloadSession(
        host: String?,
        sessionId: String?,
        positionMs: Long,
        engine: String,
        multiplier: Float,
        convergence: Float,
        codec: String = com.limelight.local.remote.RemoteStereoClient.DEFAULT_CODEC,
        audioTrackIndex: Int = 0,
        inpaint: Boolean = false,
        authToken: String? = null,
        vsrMode: String = com.limelight.preferences.PreferenceConfiguration.DEFAULT_VR_REMOTE_VSR_MODE,
        vfiMode: String = com.limelight.preferences.PreferenceConfiguration.DEFAULT_VR_REMOTE_VFI_MODE,
    ): com.limelight.local.remote.OffloadStartResult {
        val ctrl = controller
            ?: return com.limelight.local.remote.OffloadStartResult(false, error = "no_active_plugin_session")
        return ctrl.seekRemoteOffloadSession(
            host = host,
            sessionId = sessionId,
            positionMs = positionMs,
            engine = engine,
            multiplier = multiplier,
            convergence = convergence,
            codec = codec,
            audioTrackIndex = audioTrackIndex,
            inpaint = inpaint,
            authToken = authToken,
            vsrMode = vsrMode,
            vfiMode = vfiMode,
        )
    }

    private fun toLoadedMedia(
        ctrl: PlaybackSessionController,
        session: ResolvedPlaybackSession,
        src: PluginMediaSource,
    ): LoadedPluginMedia = LoadedPluginMedia(
        mediaSource = ctrl.createMediaSource(session, includeSidecarSubtitles = false),
        resumePositionMs = session.resumePositionMs,
        durationMs = session.info.durationMs ?: fallbackDurationMs,
        isLive = session.info.isLive,
        subtitleCount = session.info.subtitles.size,
        stereoHint = session.info.stereoHint,
        selectedQualityId = session.selectedQualityId,
        sessionId = session.info.sessionId,
        sourceName = src.source.name,
        externalSubtitles = ctrl.buildExternalSubtitleSpecs(session),
        qualities = session.info.qualities,
        chapters = session.chapters,
        liveDanmaku = session.liveDanmaku,
    )

    suspend fun reportStart(positionMs: Long, durationMs: Long): Boolean {
        if (stopReported.get() || !startReported.compareAndSet(false, true)) return false
        lastPeriodicReportMs.set(clockMs())
        return sendProgress(ProgressEvent.START, positionMs, durationMs)
    }

    suspend fun reportPeriodicIfDue(positionMs: Long, durationMs: Long): Boolean {
        if (!startReported.get() || finishReported.get() || stopReported.get()) return false
        val now = clockMs()
        val prev = lastPeriodicReportMs.get()
        if (now - prev < progressIntervalMs) return false
        if (!lastPeriodicReportMs.compareAndSet(prev, now)) return false
        return sendProgress(ProgressEvent.PROGRESS, positionMs, durationMs)
    }

    suspend fun reportPause(positionMs: Long, durationMs: Long): Boolean {
        if (!startReported.get() || finishReported.get() || stopReported.get()) return false
        lastPeriodicReportMs.set(clockMs())
        return sendProgress(ProgressEvent.PAUSE, positionMs, durationMs)
    }

    suspend fun reportFinish(positionMs: Long, durationMs: Long): Boolean {
        if (!finishReported.compareAndSet(false, true)) return false
        stopReported.set(true)
        val effDur = resolveDuration(durationMs)
        return sendProgress(ProgressEvent.FINISH, if (effDur > 0L) effDur else positionMs, effDur)
    }

    suspend fun reportStop(positionMs: Long, durationMs: Long): Boolean {
        if (!startReported.get() || finishReported.get()) return false
        if (!stopReported.compareAndSet(false, true)) return false
        return sendProgress(ProgressEvent.STOP, positionMs, durationMs)
    }

    fun reportStartAsync(positionMs: Long, durationMs: Long) {
        scope.launch { reportStart(positionMs, durationMs) }
    }

    fun reportPeriodicIfDueAsync(positionMs: Long, durationMs: Long) {
        if (!startReported.get() || finishReported.get() || stopReported.get()) return
        val now = clockMs()
        if (now - lastPeriodicReportMs.get() < progressIntervalMs) return
        scope.launch { reportPeriodicIfDue(positionMs, durationMs) }
    }

    fun reportPauseAsync(positionMs: Long, durationMs: Long) {
        scope.launch { reportPause(positionMs, durationMs) }
    }

    fun reportFinishAsync(positionMs: Long, durationMs: Long) {
        scope.launch { reportFinish(positionMs, durationMs) }
    }

    /**
     * Dispatches the final `stop` progress report on a process-scoped IO coroutine with a 5s
     * timeout so exiting [LocalPlayerXR] neither blocks Activity teardown nor drops the report.
     */
    fun reportStopFireAndForget(positionMs: Long, durationMs: Long) {
        val src = activeSource ?: return
        val id = activeItemId ?: return
        if (!src.capabilities.contains(PluginCapability.PROGRESS)) return
        if (!startReported.get() || finishReported.get()) return
        if (!stopReported.compareAndSet(false, true)) return
        val sessionId = activeSessionId
        val pos = positionMs.coerceAtLeast(0L)
        val dur = resolveDuration(durationMs)
        val handover = handoverReports
        finalReportScope.launch {
            handover?.join()
            withTimeoutOrNull(FINAL_STOP_TIMEOUT_MS) {
                try {
                    src.reportProgress(
                        itemId = id,
                        positionMs = pos,
                        durationMs = dur,
                        event = ProgressEvent.STOP,
                        session = sessionId,
                    )
                } catch (e: Exception) {
                    LimeLog.warning("depth3d: plugin progress stop failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun resolveDuration(playerDurationMs: Long): Long =
        when {
            playerDurationMs > 0L -> playerDurationMs
            (fallbackDurationMs ?: 0L) > 0L -> fallbackDurationMs!!
            else -> 0L
        }

    private suspend fun sendProgress(
        event: ProgressEvent,
        positionMs: Long,
        durationMs: Long,
    ): Boolean {
        val src = activeSource ?: return false
        val id = activeItemId ?: return false
        if (!src.capabilities.contains(PluginCapability.PROGRESS)) return false
        handoverReports?.join()
        val session = activeSessionId
        return try {
            src.reportProgress(
                itemId = id,
                positionMs = positionMs.coerceAtLeast(0L),
                durationMs = resolveDuration(durationMs),
                event = event,
                session = session,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LimeLog.warning("depth3d: plugin progress ${event.name.lowercase()} failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Ends the session. A stream that was installed but never started is released (the
     * caller reports `stop` for a started one, at the real position, before closing).
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            synchronized(stateLock) {
                val src = activeSource
                val itemId = activeItemId
                if (src != null && itemId != null && !startReported.get() && !stopReported.get() && !finishReported.get()) {
                    stopReported.set(true)
                    activeSessionId?.let { sid ->
                        sendDetached(src, itemId, activeSessionSetupMs, 0L, listOf(ProgressEvent.STOP to sid))
                    }
                }
            }
            scope.cancel()
        }
    }

    companion object {
        const val PROGRESS_REPORT_INTERVAL_MS = 10_000L
        const val MAX_CONSECUTIVE_ERROR_REFRESHES = 2
        const val PROACTIVE_REFRESH_LEAD_MS = 60_000L
        private const val FINAL_STOP_TIMEOUT_MS = 5_000L

        private val finalReportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Delivers [LoadCallback.onDiscarded] and friends for work that [close] cancelled. */
        private val callbackRescueScope = CoroutineScope(SupervisorJob())

        @JvmStatic
        fun create(context: Context): PluginPlayerSession {
            val host = PluginHost.get(context.applicationContext)
            return PluginPlayerSession(
                openPluginSource = { id -> host.openSource(id) },
                checkNeedsPermissionReconfirm = { instanceId ->
                    val inst = host.store.getInstance(instanceId)
                    val pkg = inst?.let { host.store.getPackage(it.pluginId) }
                    pkg?.needsPermissionReconfirm == true
                },
            )
        }

        /** Errors that mean "not this quality" rather than "not this item / no network". */
        internal fun isQualityRefusal(error: Throwable): Boolean =
            error is SourceForbiddenException || error is SourceUnsupportedException

        @JvmStatic
        fun extractHttpStatusCode(error: Throwable?): Int? {
            var cur = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is HttpDataSource.InvalidResponseCodeException) {
                    return cur.responseCode
                }
                cur = cur.cause
                depth++
            }
            return null
        }

        @JvmStatic
        @JvmOverloads
        fun formatPlayerError(
            context: Context,
            error: Throwable,
            sourceKind: SourceKind,
            sourceName: String,
            needsPermissionReconfirm: Boolean = false,
            mediaName: String? = null,
            itemEverRenderedFrame: Boolean = false,
        ): PlayerErrorUi = formatPlayerError(
            error = error,
            sourceKind = sourceKind,
            sourceName = sourceName,
            strings = AndroidStringLookup(context),
            needsPermissionReconfirm = needsPermissionReconfirm,
            mediaName = mediaName,
            itemEverRenderedFrame = itemEverRenderedFrame,
        )

        /** [mediaName] is the file's name or URL, which names an unsupported container. */
        fun formatPlayerError(
            error: Throwable,
            sourceKind: SourceKind,
            sourceName: String,
            strings: StringLookup,
            needsPermissionReconfirm: Boolean = false,
            mediaName: String? = null,
            itemEverRenderedFrame: Boolean = false,
        ): PlayerErrorUi {
            val domain = findDomainException(error)
            if (domain != null) {
                val pres = SourceErrorDispatcher.dispatch(
                    error = domain,
                    sourceKind = sourceKind,
                    sourceName = sourceName,
                    strings = strings,
                    inPlaybackContext = true,
                    needsPermissionReconfirm = needsPermissionReconfirm,
                )
                return PlayerErrorUi(
                    reason = pres.message,
                    canRetry = domain !is SourceUnsupportedException &&
                        !(domain is SourceNeedsSetupException && needsPermissionReconfirm),
                    switchQuality = domain is SourceForbiddenException,
                )
            }

            val httpCode = extractHttpStatusCode(error)
            if (httpCode != null) {
                val msg = when {
                    httpCode == 401 || httpCode == 403 -> strings.get(R.string.plugin_player_error_auth_expired)
                    httpCode == 404 || httpCode == 410 -> strings.get(R.string.plugin_player_error_not_found)
                    httpCode == 429 -> strings.get(R.string.plugin_error_rate_limited)
                    httpCode in 500..599 -> strings.get(R.string.plugin_player_error_server)
                    else -> strings.get(R.string.plugin_player_error_network)
                }
                return PlayerErrorUi(reason = msg, canRetry = true)
            }

            if (error is PlaybackException) {
                val code = error.errorCode
                if (itemEverRenderedFrame) {
                    val renderer = (error as? ExoPlaybackException)
                        ?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }
                    val rendererMime = renderer?.rendererFormat?.sampleMimeType
                    val classified = PlaybackFormatErrors.classify(code, rendererMime)
                    // Preserve accurate codec/track diagnostics if a mid-playback track switch
                    // genuinely exceeds capabilities or lacks a decoder.
                    if (classified.kind == PlaybackFormatErrors.Kind.CONTAINER_UNSUPPORTED ||
                        classified.kind == PlaybackFormatErrors.Kind.VIDEO_UNSUPPORTED ||
                        classified.kind == PlaybackFormatErrors.Kind.VIDEO_EXCEEDS_CAPABILITIES ||
                        classified.kind == PlaybackFormatErrors.Kind.AUDIO_UNDECODABLE ||
                        classified.kind == PlaybackFormatErrors.Kind.AUDIO_DECODING_FAILED ||
                        classified.kind == PlaybackFormatErrors.Kind.AUDIO_OUTPUT_FAILED
                    ) {
                        formatFormatError(error, strings, mediaName)?.let { return it }
                    }
                    if (code == PlaybackException.ERROR_CODE_DECODING_FAILED) {
                        return PlayerErrorUi(
                            reason = strings.get(R.string.player_error_decode_interrupted),
                            canRetry = true,
                        )
                    }
                    if (code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                        code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                        (code in 2000..2999 && !MidPlaybackRecoveryCoordinator.isTrueUnsupportedOrLocalPermissionError(code))
                    ) {
                        return PlayerErrorUi(
                            reason = strings.get(R.string.player_error_stream_interrupted),
                            canRetry = true,
                        )
                    }
                }
                formatFormatError(error, strings, mediaName)?.let { return it }
                val msg = when {
                    code in 2000..2999 -> strings.get(R.string.plugin_player_error_network)
                    code in 3000..4999 -> strings.get(R.string.plugin_player_error_format)
                    code in 6000..6999 -> strings.get(R.string.plugin_error_unsupported)
                    else -> strings.get(R.string.plugin_player_error_generic)
                }
                return PlayerErrorUi(reason = msg, canRetry = code !in 6000..6999)
            }

            if (hasCause<IOException>(error)) {
                val msg = if (itemEverRenderedFrame) {
                    strings.get(R.string.player_error_stream_interrupted)
                } else {
                    strings.get(R.string.plugin_player_error_network)
                }
                return PlayerErrorUi(
                    reason = msg,
                    canRetry = true,
                )
            }

            return PlayerErrorUi(
                reason = strings.get(R.string.plugin_player_error_generic),
                canRetry = true,
            )
        }

        /** The container, codec and audio output failures, named; null for any other error. */
        private fun formatFormatError(
            error: PlaybackException,
            strings: StringLookup,
            mediaName: String?,
        ): PlayerErrorUi? {
            val renderer = (error as? ExoPlaybackException)
                ?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }
            val rendererFormat = renderer?.rendererFormat
            val rendererMime = rendererFormat?.sampleMimeType
            val c = PlaybackFormatErrors.classify(error.errorCode, rendererMime)
            if (renderer != null && rendererFormat != null && PlaybackFormatErrors.isOversizeVideo(
                    c.kind, rendererFormat.width, rendererFormat.height, renderer.rendererFormatSupport,
                )
            ) {
                return PlayerErrorUi(
                    reason = strings.get(R.string.player_error_video_too_large, rendererFormat.width, rendererFormat.height),
                    canRetry = false,
                )
            }
            fun named(withName: Int, without: Int) =
                c.codecName?.takeIf { it.isNotEmpty() }?.let { strings.get(withName, it) } ?: strings.get(without)
            return when (c.kind) {
                PlaybackFormatErrors.Kind.CONTAINER_UNSUPPORTED -> PlayerErrorUi(
                    reason = ContainerSupport.unsupportedFormat(mediaName)?.let(ContainerSupport::message)
                        ?: strings.get(R.string.player_error_container_unsupported),
                    canRetry = false,
                )
                PlaybackFormatErrors.Kind.VIDEO_UNSUPPORTED -> PlayerErrorUi(
                    reason = named(R.string.player_error_video_codec_named, R.string.player_error_video_codec),
                    canRetry = false,
                )
                PlaybackFormatErrors.Kind.VIDEO_EXCEEDS_CAPABILITIES -> PlayerErrorUi(
                    reason = named(R.string.player_error_video_exceeds_named, R.string.player_error_video_exceeds),
                    canRetry = false,
                )
                PlaybackFormatErrors.Kind.VIDEO_DECODING_FAILED -> PlayerErrorUi(
                    reason = strings.get(R.string.player_error_video_decode_failed),
                    canRetry = true,
                )
                PlaybackFormatErrors.Kind.AUDIO_UNDECODABLE -> PlayerErrorUi(
                    reason = named(R.string.player_error_audio_codec_named, R.string.player_error_audio_codec),
                    canRetry = false,
                )
                PlaybackFormatErrors.Kind.AUDIO_DECODING_FAILED -> PlayerErrorUi(
                    reason = named(R.string.player_error_audio_decode_failed_named, R.string.player_error_audio_decode_failed),
                    canRetry = true,
                )
                PlaybackFormatErrors.Kind.AUDIO_OUTPUT_FAILED -> PlayerErrorUi(
                    reason = strings.get(R.string.player_error_audio_output),
                    canRetry = true,
                )
                PlaybackFormatErrors.Kind.OTHER -> null
            }
        }

        private fun findDomainException(error: Throwable): Throwable? {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                when (cur) {
                    is SourceNeedsAuthException,
                    is SourceAuthFailedException,
                    is SourceNeedsSetupException,
                    is SourceUnavailableException,
                    is ItemNotFoundException,
                    is SourceForbiddenException,
                    is SourceRateLimitedException,
                    is SourceUnsupportedException,
                    is PluginInternalException,
                    -> return cur
                }
                cur = cur.cause
                depth++
            }
            return null
        }

        private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean {
            var cur: Throwable? = error
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is T) return true
                cur = cur.cause
                depth++
            }
            return false
        }
    }
}

/**
 * Coordinates proactive and reactive plugin stream refreshes for [LocalPlayerXR] (S1 / T3 / T4 / T9):
 * - Proactive refresh keeps playback, danmaku, and subtitles running live while fetching the new URL.
 * - On proactive `onRefreshed`, captures the LIVE current player position (T3: never rewinds to
 *   the stale position from refresh start), parks both bridges right before `setMediaSource()`,
 *   and rebinds external subtitles with `preserveCache = true` in strict order.
 * - On proactive `onFailed`, logs and backs off exponentially (5s -> 15s -> 30s) without killing
 *   the healthy active stream (T4).
 * - Reactive refresh (on HTTP 401/403/410 or expired playback error) immediately parks bridges,
 *   resumes at `media.resumePositionMs`, and routes `onNoRefreshNeeded` / `onFailed` directly to
 *   `onReactiveFailure` with zero dead re-arm code (T4).
 * - A refresh that a newer load replaced ends with `onDiscarded`: it clears [isRefreshInFlight]
 *   and nothing else. Only the latest refresh's answer touches the state, so a late answer of an
 *   older one never clears the flag of the refresh that is running.
 */
@OptIn(UnstableApi::class)
class PluginRefreshCoordinator @JvmOverloads constructor(
    private val host: Host,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val proactiveBackoffMs: LongArray = DEFAULT_PROACTIVE_BACKOFF_MS,
) {
    interface Host {
        fun isDestroyedOrFinishing(): Boolean
        fun isReady(): Boolean
        fun isErrored(): Boolean
        fun currentPositionMs(): Long
        fun computeResumePositionMs(): Long
        fun shouldProactiveRefresh(): Boolean
        fun canAttemptReactiveRefresh(httpCode: Int?): Boolean
        fun canAttemptForcedRefresh(): Boolean = canAttemptReactiveRefresh(null)
        fun requestRefreshAsync(
            resumePosMs: Long,
            httpCode: Int?,
            callback: PluginPlayerSession.RefreshCallback,
        )
        fun requestForcedRefreshAsync(
            resumePosMs: Long,
            callback: PluginPlayerSession.RefreshCallback,
        ) = requestRefreshAsync(resumePosMs, null, callback)
        fun onBridgesRefreshStarted()
        fun showRefreshingNotice()
        fun onRefreshedMediaReady(media: LoadedPluginMedia, effectiveStartMs: Long)
        fun onReactiveFailure(error: Throwable)
    }

    var isRefreshInFlight: Boolean = false
        private set
    var proactiveFailureCount: Int = 0
        private set
    var nextProactiveAllowedAtMs: Long = 0L
        private set

    /** Bumped by every refresh and by [resetForNewItem]; an answer for another value is dropped. */
    private var refreshToken = 0
    private var activeRefreshIsProactive = false
    private var activeReactiveFallbackError: Throwable? = null

    fun resetForNewItem() {
        refreshToken++
        isRefreshInFlight = false
        activeRefreshIsProactive = false
        activeReactiveFallbackError = null
        proactiveFailureCount = 0
        nextProactiveAllowedAtMs = 0L
    }

    /** Called periodically from `tickBar()` while ready and healthy. */
    fun maybeTriggerProactiveRefresh(): Boolean {
        if (isRefreshInFlight || !host.isReady() || host.isErrored() || host.isDestroyedOrFinishing()) {
            return false
        }
        val now = clockMs()
        if (now < nextProactiveAllowedAtMs) {
            return false
        }
        if (!host.shouldProactiveRefresh()) {
            return false
        }
        val resumePos = host.computeResumePositionMs()
        LimeLog.info("depth3d: proactively refreshing expiring plugin stream")
        startRefresh(proactive = true, forceRefresh = false, resumePosMs = resumePos, httpCode = null, fallbackError = null)
        return true
    }

    /**
     * Called from `onPlayerError()` for plugin playback failures.
     * Returns `true` if a reactive refresh was initiated (or an in-flight proactive refresh was
     * escalated to single-owner reactive control), `false` if caller should handle failure.
     */
    fun tryTriggerReactiveRefresh(httpCode: Int?, fallbackError: Throwable): Boolean {
        if (isRefreshInFlight) {
            return escalateInFlightProactiveIfPossible(fallbackError)
        }
        if (!host.canAttemptReactiveRefresh(httpCode)) {
            return false
        }
        val resumePos = host.computeResumePositionMs()
        LimeLog.info("depth3d: refreshing plugin stream after HTTP $httpCode")
        startRefresh(proactive = false, forceRefresh = false, resumePosMs = resumePos, httpCode = httpCode, fallbackError = fallbackError)
        return true
    }

    /**
     * Mid-playback truncation forced refresh: penetrates Coordinator -> Session ->
     * Controller with `forceRefresh = true` without faking HTTP 403.
     */
    fun tryTriggerForcedMidPlaybackRefresh(fallbackError: Throwable): Boolean {
        if (isRefreshInFlight) {
            return escalateInFlightProactiveIfPossible(fallbackError)
        }
        if (!host.canAttemptForcedRefresh()) {
            return false
        }
        val resumePos = host.computeResumePositionMs()
        LimeLog.info("depth3d: forcing plugin stream refresh after mid-playback truncation")
        startRefresh(proactive = false, forceRefresh = true, resumePosMs = resumePos, httpCode = null, fallbackError = fallbackError)
        return true
    }

    private fun escalateInFlightProactiveIfPossible(fallbackError: Throwable): Boolean {
        if (!activeRefreshIsProactive) {
            return false
        }
        activeRefreshIsProactive = false
        activeReactiveFallbackError = fallbackError
        host.onBridgesRefreshStarted()
        host.showRefreshingNotice()
        LimeLog.info("depth3d: escalated in-flight proactive refresh to reactive owner after playback error")
        return true
    }

    private fun startRefresh(
        proactive: Boolean,
        forceRefresh: Boolean,
        resumePosMs: Long,
        httpCode: Int?,
        fallbackError: Throwable?,
    ) {
        isRefreshInFlight = true
        activeRefreshIsProactive = proactive
        activeReactiveFallbackError = fallbackError
        val token = ++refreshToken
        if (!proactive) {
            host.onBridgesRefreshStarted()
            host.showRefreshingNotice()
        }
        /** Ends this refresh; false when a newer refresh or item has taken over. */
        fun settle(): Boolean {
            if (token != refreshToken) return false
            isRefreshInFlight = false
            return true
        }
        val cb = object : PluginPlayerSession.RefreshCallback {
            override fun onRefreshed(media: LoadedPluginMedia) {
                val stillProactive = activeRefreshIsProactive
                if (!settle()) return
                activeRefreshIsProactive = false
                activeReactiveFallbackError = null
                proactiveFailureCount = 0
                nextProactiveAllowedAtMs = 0L
                if (host.isDestroyedOrFinishing()) {
                    return
                }
                val livePos = if (stillProactive) host.currentPositionMs() else 0L
                val effectiveStartMs = if (stillProactive && livePos > 0L) livePos else media.resumePositionMs
                if (stillProactive) {
                    host.onBridgesRefreshStarted()
                    host.showRefreshingNotice()
                }
                host.onRefreshedMediaReady(media, effectiveStartMs)
            }

            override fun onNoRefreshNeeded() {
                val stillProactive = activeRefreshIsProactive
                val err = activeReactiveFallbackError ?: fallbackError
                if (!settle()) return
                activeRefreshIsProactive = false
                activeReactiveFallbackError = null
                if (!stillProactive && err != null && !host.isDestroyedOrFinishing()) {
                    host.onReactiveFailure(err)
                }
            }

            override fun onDiscarded() {
                if (settle()) {
                    activeRefreshIsProactive = false
                    activeReactiveFallbackError = null
                    LimeLog.info("depth3d: dropped a plugin stream refresh that a newer load replaced")
                }
            }

            override fun onFailed(error: Throwable) {
                val stillProactive = activeRefreshIsProactive
                if (!settle()) return
                activeRefreshIsProactive = false
                activeReactiveFallbackError = null
                if (host.isDestroyedOrFinishing()) {
                    return
                }
                if (stillProactive) {
                    proactiveFailureCount++
                    val idx = (proactiveFailureCount - 1).coerceIn(0, proactiveBackoffMs.lastIndex)
                    val backoffMs = proactiveBackoffMs[idx]
                    nextProactiveAllowedAtMs = clockMs() + backoffMs
                    LimeLog.warning(
                        "depth3d: proactive plugin refresh failed (attempt=$proactiveFailureCount, " +
                            "backoffMs=$backoffMs): ${error.javaClass.simpleName}",
                    )
                } else {
                    LimeLog.warning("depth3d: reactive plugin refresh failed: ${error.javaClass.simpleName}")
                    host.onReactiveFailure(error)
                }
            }
        }
        if (forceRefresh) {
            host.requestForcedRefreshAsync(resumePosMs, cb)
        } else {
            host.requestRefreshAsync(resumePosMs, httpCode, cb)
        }
    }

    companion object {
        @JvmField
        val DEFAULT_PROACTIVE_BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L)
    }
}
