package com.limelight.local

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.MediaSource as ExoMediaSource
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.local.media.ItemNotFoundException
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    ): Intent {
        val intent = Intent(context, LocalPlayerXR::class.java)
            .putExtra(LocalPlayerXR.EXTRA_PLUGIN_INSTANCE_ID, instanceId)
            .putExtra(LocalPlayerXR.EXTRA_SOURCE_ID, sourceId)
            .putExtra(LocalPlayerXR.EXTRA_ITEM_ID, itemId)
            .putExtra(LocalPlayerXR.EXTRA_START_MS, startMs.coerceAtLeast(0L))
        if (!title.isNullOrBlank()) {
            intent.putExtra(LocalPlayerXR.EXTRA_TITLE, title)
        }
        if (durationMs != null && durationMs > 0L) {
            intent.putExtra(LocalPlayerXR.EXTRA_DURATION_MS, durationMs)
        }
        if (!parentId.isNullOrBlank()) {
            intent.putExtra(LocalPlayerXR.EXTRA_PARENT_ID, parentId)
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
        return PluginLaunchArgs(
            instanceId = instanceId,
            sourceId = sourceId,
            itemId = itemId,
            title = intent.getStringExtra(LocalPlayerXR.EXTRA_TITLE),
            startMs = startMs,
            durationMs = rawDur.takeIf { it > 0L },
            parentId = intent.getStringExtra(LocalPlayerXR.EXTRA_PARENT_ID)?.trim()?.takeIf { it.isNotEmpty() },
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

    interface LoadCallback {
        fun onLoaded(media: LoadedPluginMedia)
        fun onFailed(error: Throwable)
    }

    interface RefreshCallback {
        fun onRefreshed(media: LoadedPluginMedia)
        fun onNoRefreshNeeded()
        fun onFailed(error: Throwable)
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
     */
    suspend fun load(
        instanceId: String,
        itemId: String,
        resumePositionMs: Long,
        fallbackDurationMs: Long?,
        quality: String? = null,
    ): LoadedPluginMedia = loadFor(
        loadGeneration.incrementAndGet(), instanceId, itemId, resumePositionMs, fallbackDurationMs, quality,
    )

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
            if (gen != loadGeneration.get()) {
                LimeLog.info("depth3d: dropped a plugin load that a newer load replaced")
                throw StalePlaybackResultException()
            }
            this.installedGeneration = gen
            this.activeSource = pluginSource
            this.controller = ctrl
            this.activeItemId = itemId
            this.activeSessionId = session.info.sessionId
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
        val gen = loadGeneration.incrementAndGet()
        scope.launch {
            try {
                val loaded = loadFor(gen, instanceId, itemId, resumePositionMs, fallbackDurationMs, quality)
                if (!closed.get()) {
                    withContext(callbackDispatcher) {
                        if (gen == loadGeneration.get()) callback.onLoaded(loaded)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A failure of a load that was replaced must not put an error over the new item.
                if (!closed.get()) {
                    withContext(callbackDispatcher) {
                        if (gen == loadGeneration.get()) callback.onFailed(e)
                    }
                }
            }
        }
    }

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

    fun canAttemptAutoRefresh(httpStatusCode: Int?): Boolean {
        val ctrl = controller ?: return false
        val isAuthOrGone = httpStatusCode == 401 || httpStatusCode == 403 || httpStatusCode == 410
        if (!isAuthOrGone && !ctrl.isExpired(clockMs())) return false
        return consecutiveReactiveRefreshes.get() < MAX_CONSECUTIVE_ERROR_REFRESHES
    }

    suspend fun refreshIfExpiredOrFailed(
        currentPositionMs: Long,
        httpStatusCode: Int? = null,
    ): LoadedPluginMedia? {
        val gen = loadGeneration.get()
        val ctrl = controller ?: return null
        val src = activeSource ?: return null
        val itemId = activeItemId
        val isHttpTriggered = httpStatusCode == 401 || httpStatusCode == 403 || httpStatusCode == 410
        if (!isHttpTriggered && !ctrl.isExpired(clockMs())) {
            return null
        }
        val attempt = if (isHttpTriggered) {
            consecutiveReactiveRefreshes.incrementAndGet()
        } else {
            consecutiveProactiveRefreshes.incrementAndGet()
        }
        if (attempt > MAX_CONSECUTIVE_ERROR_REFRESHES) {
            if (!isHttpTriggered) {
                proactiveRefreshExhausted.set(true)
                throw SourceUnavailableException("播放地址已过期且多次刷新仍失败，请稍后重试。")
            }
            return null
        }
        val refreshed = ctrl.refreshIfExpiredOrFailed(
            currentPositionMs = currentPositionMs.coerceAtLeast(0L),
            httpStatusCode = httpStatusCode,
            fallbackDurationMs = fallbackDurationMs,
        ) ?: return null

        val exoMediaSource = ctrl.createMediaSource(refreshed, includeSidecarSubtitles = false)
        val externalSubs = ctrl.buildExternalSubtitleSpecs(refreshed)
        synchronized(stateLock) {
            requireCurrent(gen, ctrl, itemId)
            val now = clockMs()
            val exp = refreshed.info.expiresAtMs
            currentExpiresAtMs = exp
            // Only abort if the refreshed URL is LITERALLY already expired (expiresAt <= now).
            // If it is valid right now but within the <=60s proactive lead window, stop proactive
            // polling and continue playing normally; real HTTP errors still trigger error refresh (#6).
            if (exp != null && exp <= now) {
                proactiveRefreshExhausted.set(true)
                throw SourceUnavailableException("播放地址刷新后仍已过期，请稍后重试。")
            }
            if (exp != null && (exp - now) <= PROACTIVE_REFRESH_LEAD_MS) {
                proactiveRefreshExhausted.set(true)
            }
            activeSessionId = refreshed.info.sessionId
            fallbackDurationMs = refreshed.info.durationMs ?: fallbackDurationMs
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
        )
    }

    fun refreshAsync(
        currentPositionMs: Long,
        httpStatusCode: Int?,
        callback: RefreshCallback,
    ) {
        // Taken now, on the caller's thread, so a load started later always wins.
        val gen = loadGeneration.get()
        scope.launch {
            try {
                val refreshed = refreshIfExpiredOrFailed(currentPositionMs, httpStatusCode)
                if (closed.get() || gen != loadGeneration.get()) return@launch
                withContext(callbackDispatcher) {
                    if (refreshed != null) callback.onRefreshed(refreshed)
                    else callback.onNoRefreshNeeded()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!closed.get() && gen == loadGeneration.get()) {
                    withContext(callbackDispatcher) { callback.onFailed(e) }
                }
            }
        }
    }

    /**
     * Throws [StalePlaybackResultException] unless [ctrl] / [itemId] under [gen] are still the
     * live session: no newer load started, and none is still running (it replaces them).
     */
    private fun requireCurrent(gen: Int, ctrl: PlaybackSessionController, itemId: String?) {
        if (!isCurrent(gen, ctrl, itemId)) {
            LimeLog.info("depth3d: dropped a plugin result for a session that was replaced")
            throw StalePlaybackResultException()
        }
    }

    private fun isCurrent(gen: Int, ctrl: PlaybackSessionController, itemId: String?): Boolean =
        gen == loadGeneration.get() && gen == installedGeneration && controller === ctrl && activeItemId == itemId

    // ---- Quality switching (palette 清晰度 row) ----

    interface QualitySwitchCallback {
        fun onPrepared(prepared: PreparedQualitySwitch)
        fun onFailed(error: Throwable)
    }

    /** Quality of the stream that is playing now, as the plugin reported it. */
    val committedQualityId: String?
        get() = controller?.committedQualityId

    /**
     * Resolves [qualityId] for the current item without changing what is playing or
     * what later refreshes fetch. Locked options throw [SourceForbiddenException]
     * with the plugin's reason before any plugin call.
     */
    suspend fun prepareQualitySwitch(qualityId: String, positionMs: Long): PreparedQualitySwitch {
        val gen = loadGeneration.get()
        val ctrl = controller ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val src = activeSource ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val itemId = activeItemId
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
        scope.launch {
            try {
                val prepared = prepareQualitySwitch(qualityId, positionMs)
                if (closed.get()) {
                    abandonQualitySwitch(prepared, positionMs)
                    return@launch
                }
                withContext(callbackDispatcher) { callback.onPrepared(prepared) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!closed.get()) withContext(callbackDispatcher) { callback.onFailed(e) }
            }
        }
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
        val sid = prepared.session.info.sessionId ?: return
        if (sid == activeSessionId) return
        val src = prepared.source ?: return
        val itemId = prepared.session.itemId ?: return
        if (!src.capabilities.contains(PluginCapability.PROGRESS)) return
        val pos = positionMs.coerceAtLeast(0L)
        val dur = prepared.session.info.durationMs ?: resolveDuration(0L)
        finalReportScope.launch {
            withTimeoutOrNull(FINAL_STOP_TIMEOUT_MS) {
                try {
                    src.reportProgress(itemId = itemId, positionMs = pos, durationMs = dur, event = ProgressEvent.STOP, session = sid)
                } catch (e: Exception) {
                    LimeLog.warning("depth3d: plugin stop for an unused quality failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /**
     * Makes [prepared] the playing quality: later URL refreshes and auto-recovery fetch
     * this quality. Returns false (and changes nothing) when [prepared] belongs to an
     * item or controller that has since been replaced.
     *
     * When the plugin gave the new stream another `session` and the old one had been
     * reported as started, the plugin gets `stop` for the old session at [positionMs] and,
     * if [playing], `start` for the new one (protocol §11.5). A paused switch sends
     * `start` on the next play instead.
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
            if (prepared.loadGeneration != loadGeneration.get() || prepared.controller !== ctrl ||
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
        val oldSession = activeSessionId
        activeSessionId = info.sessionId
        fallbackDurationMs = info.durationMs ?: fallbackDurationMs
        currentExpiresAtMs = info.expiresAtMs
        consecutiveProactiveRefreshes.set(0)
        consecutiveReactiveRefreshes.set(0)
        val exp = info.expiresAtMs
        val now = clockMs()
        proactiveRefreshExhausted.set(exp != null && (exp - now) <= PROACTIVE_REFRESH_LEAD_MS)
        handOverReportedSession(oldSession, info.sessionId, positionMs, durationMs, startNew = playing)
    }

    /**
     * The stream now reports under [newSession] instead of [oldSession]. If the old one
     * was started (and not stopped or finished), stop it and start the new one when
     * [startNew]; otherwise the next play sends `start`. One coroutine keeps the order.
     */
    private fun handOverReportedSession(
        oldSession: String?,
        newSession: String?,
        positionMs: Long,
        durationMs: Long,
        startNew: Boolean,
    ) {
        if (oldSession == newSession) return
        if (!startReported.get() || finishReported.get() || stopReported.get()) return
        if (!startNew) startReported.set(false)
        lastPeriodicReportMs.set(clockMs())
        scope.launch {
            sendProgress(ProgressEvent.STOP, positionMs, durationMs, session = oldSession)
            if (startNew) sendProgress(ProgressEvent.START, positionMs, durationMs, session = newSession)
        }
    }

    /**
     * Rebuilds the committed (previous) quality at [positionMs] after a switch failed
     * mid-swap. Reuses the committed URLs while they are valid and re-fetches the same
     * quality once they have expired.
     */
    suspend fun rebuildCommitted(positionMs: Long): LoadedPluginMedia {
        val gen = loadGeneration.get()
        val ctrl = controller ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val src = activeSource ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val itemId = activeItemId ?: throw SourceUnsupportedException("当前没有正在播放的内容。")
        val session = ctrl.load(
            itemId = itemId,
            quality = ctrl.committedQualityId,
            audio = ctrl.committedAudioId,
            resumePositionMs = positionMs.coerceAtLeast(0L),
            fallbackDurationMs = fallbackDurationMs,
        )
        val media = toLoadedMedia(ctrl, session, src)
        synchronized(stateLock) {
            requireCurrent(gen, ctrl, itemId)
            val oldSession = activeSessionId
            currentExpiresAtMs = session.info.expiresAtMs
            activeSessionId = session.info.sessionId
            // The rebuilt stream starts again on READY, which sends `start` for it.
            handOverReportedSession(oldSession, session.info.sessionId, positionMs, 0L, startNew = false)
        }
        return media
    }

    fun rebuildCommittedAsync(positionMs: Long, callback: LoadCallback) {
        val gen = loadGeneration.get()
        scope.launch {
            try {
                val media = rebuildCommitted(positionMs)
                if (!closed.get()) {
                    withContext(callbackDispatcher) { if (gen == loadGeneration.get()) callback.onLoaded(media) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!closed.get()) {
                    withContext(callbackDispatcher) { if (gen == loadGeneration.get()) callback.onFailed(e) }
                }
            }
        }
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
    )

    suspend fun reportStart(positionMs: Long, durationMs: Long): Boolean {
        if (!startReported.compareAndSet(false, true)) return false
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
        finalReportScope.launch {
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
        session: String? = activeSessionId,
    ): Boolean {
        val src = activeSource ?: return false
        val id = activeItemId ?: return false
        if (!src.capabilities.contains(PluginCapability.PROGRESS)) return false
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

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            scope.cancel()
        }
    }

    companion object {
        const val PROGRESS_REPORT_INTERVAL_MS = 10_000L
        const val MAX_CONSECUTIVE_ERROR_REFRESHES = 2
        const val PROACTIVE_REFRESH_LEAD_MS = 60_000L
        private const val FINAL_STOP_TIMEOUT_MS = 5_000L

        private val finalReportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
        ): PlayerErrorUi = formatPlayerError(
            error = error,
            sourceKind = sourceKind,
            sourceName = sourceName,
            strings = AndroidStringLookup(context),
            needsPermissionReconfirm = needsPermissionReconfirm,
        )

        fun formatPlayerError(
            error: Throwable,
            sourceKind: SourceKind,
            sourceName: String,
            strings: StringLookup,
            needsPermissionReconfirm: Boolean = false,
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
                val msg = when {
                    code in 2000..2999 -> strings.get(R.string.plugin_player_error_network)
                    code in 3000..4999 -> strings.get(R.string.plugin_player_error_format)
                    code in 6000..6999 -> strings.get(R.string.plugin_error_unsupported)
                    else -> strings.get(R.string.plugin_player_error_generic)
                }
                return PlayerErrorUi(reason = msg, canRetry = code !in 6000..6999)
            }

            if (hasCause<IOException>(error)) {
                return PlayerErrorUi(
                    reason = strings.get(R.string.plugin_player_error_network),
                    canRetry = true,
                )
            }

            return PlayerErrorUi(
                reason = strings.get(R.string.plugin_player_error_generic),
                canRetry = true,
            )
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
        fun requestRefreshAsync(
            resumePosMs: Long,
            httpCode: Int?,
            callback: PluginPlayerSession.RefreshCallback,
        )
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

    fun resetForNewItem() {
        isRefreshInFlight = false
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
        startRefresh(proactive = true, resumePosMs = resumePos, httpCode = null, fallbackError = null)
        return true
    }

    /**
     * Called from `onPlayerError()` for plugin playback failures.
     * Returns `true` if a reactive refresh was initiated, `false` if caller should handle failure.
     */
    fun tryTriggerReactiveRefresh(httpCode: Int?, fallbackError: Throwable): Boolean {
        if (isRefreshInFlight || !host.canAttemptReactiveRefresh(httpCode)) {
            return false
        }
        val resumePos = host.computeResumePositionMs()
        LimeLog.info("depth3d: refreshing plugin stream after HTTP $httpCode")
        startRefresh(proactive = false, resumePosMs = resumePos, httpCode = httpCode, fallbackError = fallbackError)
        return true
    }

    private fun startRefresh(
        proactive: Boolean,
        resumePosMs: Long,
        httpCode: Int?,
        fallbackError: Throwable?,
    ) {
        isRefreshInFlight = true
        if (!proactive) {
            host.onBridgesRefreshStarted()
            host.showRefreshingNotice()
        }
        host.requestRefreshAsync(resumePosMs, httpCode, object : PluginPlayerSession.RefreshCallback {
            override fun onRefreshed(media: LoadedPluginMedia) {
                isRefreshInFlight = false
                proactiveFailureCount = 0
                nextProactiveAllowedAtMs = 0L
                if (host.isDestroyedOrFinishing()) {
                    return
                }
                // T3: For proactive refresh, playback kept advancing during the async fetch —
                // resume from the LIVE player position instead of rewinding to refresh start!
                val livePos = if (proactive) host.currentPositionMs() else 0L
                val effectiveStartMs = if (proactive && livePos > 0L) livePos else media.resumePositionMs
                if (proactive) {
                    host.onBridgesRefreshStarted()
                    host.showRefreshingNotice()
                }
                host.onRefreshedMediaReady(media, effectiveStartMs)
            }

            override fun onNoRefreshNeeded() {
                isRefreshInFlight = false
                if (!proactive && fallbackError != null && !host.isDestroyedOrFinishing()) {
                    host.onReactiveFailure(fallbackError)
                }
            }

            override fun onFailed(error: Throwable) {
                isRefreshInFlight = false
                if (host.isDestroyedOrFinishing()) {
                    return
                }
                if (proactive) {
                    // T4: Never tear down a healthy playing stream on proactive refresh failure!
                    // Log, back off exponentially, and retry later.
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
        })
    }

    companion object {
        @JvmField
        val DEFAULT_PROACTIVE_BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L)
    }
}
