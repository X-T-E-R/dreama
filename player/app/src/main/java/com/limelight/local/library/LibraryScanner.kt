package com.limelight.local.library

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.room.withTransaction
import com.limelight.LimeLog
import com.limelight.local.DiagnosticLogSanitizer
import com.limelight.local.WebDav
import com.limelight.local.media.Artworks
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WebDavSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

data class ScanProgress(
    val done: Int,
    val total: Int,
    val running: Boolean,
)

data class ScanResult(
    val sourceId: String,
    val discoveredVideos: Int,
    val processedVideos: Int,
    val skippedUnchanged: Int,
    val failedFolders: Int,
    val markedMissing: Int,
    val completed: Boolean,
)

/**
 * Lightweight preference store for the global sidecar reading toggle.
 * Per-source timestamps live in Room `library_sources`; per-folder sidecar digests and
 * suspicious-empty timestamps live in Room `library_folders`.
 */
interface LibraryScanPrefs {
    fun isSidecarEnabled(): Boolean
    fun setSidecarEnabled(enabled: Boolean)
}

class SharedPrefsLibraryScanPrefs(private val prefs: SharedPreferences) : LibraryScanPrefs {
    override fun isSidecarEnabled(): Boolean = prefs.getBoolean(KEY_SIDECAR_ENABLED, true)

    override fun setSidecarEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SIDECAR_ENABLED, enabled).apply()
    }

    companion object {
        const val PREFS_NAME = "depth3d_library_scan"
        private const val KEY_SIDECAR_ENABLED = "sidecar_enabled"
    }
}

class InMemoryLibraryScanPrefs(
    private var sidecarEnabled: Boolean = true,
) : LibraryScanPrefs {
    override fun isSidecarEnabled(): Boolean = sidecarEnabled

    override fun setSidecarEnabled(enabled: Boolean) {
        sidecarEnabled = enabled
    }
}

/**
 * Application-level background library scanner (`docs/specs/09-infuse-home.md` P2).
 *
 * Key guarantees:
 * - IO concurrency limited to 2 (`Dispatchers.IO.limitedParallelism(2)`); CPU parsing/scoring
 *   concurrency limited to 1 (`Dispatchers.Default.limitedParallelism(1)`).
 * - Cooperatively pauses while playback is active (`acquirePlaybackHold` / `setPlaybackActive(true)`)
 *   or device thermal status >= `THERMAL_STATUS_MODERATE` (API 29+), issuing zero new network calls
 *   or batch DB writes.
 * - Writes per folder in transactions of at most [BATCH_SIZE] (50) rows; never loads an entire
 *   source's file table into memory at once.
 * - Enforces [MAX_VIDEOS_PER_SOURCE] (20,000) and [MAX_FOLDER_DEPTH] (8).
 * - Folder listing failures/timeouts skip only that folder and never delete or mark missing existing rows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryScanner(
    private val database: WallDatabase,
    private val prefs: LibraryScanPrefs,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(2),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val playbackActiveFlow: StateFlow<Boolean> = globalPlaybackActive,
    private val thermalPausedFlow: StateFlow<Boolean> = MutableStateFlow(false),
    private val imagePrefetchAllowedProvider: () -> Boolean = { true },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val folderTimeoutMs: Long = WebDavLibraryDriver.DEFAULT_FOLDER_TIMEOUT_MS,
    private val maxVideosPerSource: Int = MAX_VIDEOS_PER_SOURCE,
    private val maxFolderDepth: Int = MAX_FOLDER_DEPTH,
    private val maxPlaybackPauseMs: Long = DEFAULT_MAX_PLAYBACK_PAUSE_MS,
    private val suspiciousEmptyFolderThreshold: Int = SUSPICIOUS_EMPTY_FOLDER_THRESHOLD,
    private val suspiciousEmptyConfirmMs: Long = SUSPICIOUS_EMPTY_CONFIRM_MS,
    private val tmdbProvider: TmdbProvider? = null,
    private val metadataPluginProvider: MetadataPluginProvider? = null,
    private val onPrefetchPoster: (suspend (String) -> Unit)? = null,
    private val onTrimMetaArtCache: (() -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val activeLock = Any()
    private val activeJobs = HashMap<String, ActiveScan>()
    private val activePendingJobs = HashMap<String, Deferred<Int>>()
    private val pendingCoordinators = HashSet<Job>()
    private val removingSources = HashSet<String>()
    private val sourceMutexes = ConcurrentHashMap<String, Mutex>()
    // Pure in-memory cooldown mirror (epoch ms of last successful scan OR last suspicious-empty
    // attempt) so `scanIfStale` does zero disk/Room/SharedPreferences IO on the caller thread.
    private val lastCooldownAtMemory = ConcurrentHashMap<String, Long>()
    private val _progress = MutableStateFlow<Map<String, ScanProgress>>(emptyMap())

    private fun sourceMutex(sourceId: String): Mutex =
        sourceMutexes.computeIfAbsent(sourceId) { Mutex() }

    val progress: StateFlow<Map<String, ScanProgress>> = _progress.asStateFlow()

    var sidecarEnabled: Boolean
        get() = prefs.isSidecarEnabled()
        set(value) = prefs.setSidecarEnabled(value)

    /** Invalidates persisted/in-memory metadata plugin miss/failure cache entries for [pluginId]. */
    fun invalidateMetadataPluginCache(pluginId: String) {
        metadataPluginProvider?.lookupCache?.invalidatePlugin(pluginId)
    }

    internal fun lookupCacheOrNull(): MetadataPluginLookupCache? = metadataPluginProvider?.lookupCache

    /**
     * False when battery < 15% and not charging (spec: pause artwork prefetch while still
     * allowing directory listing and filename/NFO parsing).
     */
    fun isImagePrefetchAllowed(): Boolean = imagePrefetchAllowedProvider()

    private class ActiveScan {
        lateinit var deferred: Deferred<ScanResult>
        @Volatile
        var driver: LibrarySourceDriver? = null
        @Volatile
        var cancelled: Boolean = false
    }

    private data class CachedNfo(val data: NfoData?)

    private data class SearchCacheKey(
        val normTitle: String,
        val normAltTitle: String,
        val year: Int?,
        val kind: TitleKind,
        val threshold: Float,
    )

    private data class MetaPluginSearchKey(
        val normTitle: String,
        val normAltTitle: String,
        val year: Int?,
        val kind: TitleKind,
        val threshold: Float,
        val minToBeat: Float,
    )

    private inner class MetadataPluginSessionCache(
        private val gateTag: String,
        circuitBreakerThreshold: Int = MetadataPluginProvider.DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
    ) {
        private val cache = HashMap<MetaPluginSearchKey, MetadataPluginMatchResult?>()
        val seededSeasons = HashSet<Pair<String, Int>>()
        val circuitBreaker = MetadataPluginScanCircuitBreaker(circuitBreakerThreshold)
        private val gate: suspend () -> Unit = { awaitActiveGate(gateTag) }

        suspend fun matchWork(
            provider: MetadataPluginProvider,
            query: MatchQuery,
            kind: TitleKind,
            minMatchThreshold: Float,
            minConfidenceToBeat: Float = 0f,
            fileFingerprint: String? = null,
            bypassLookupCache: Boolean = false,
        ): MetadataPluginMatchResult? {
            val key = MetaPluginSearchKey(
                normTitle = TitleNormalizer.normalizeForMatch(query.title),
                normAltTitle = query.altTitle?.let { TitleNormalizer.normalizeForMatch(it) }.orEmpty(),
                year = query.year,
                kind = kind,
                threshold = minMatchThreshold,
                minToBeat = minConfidenceToBeat,
            )
            if (key in cache) return cache[key]
            val result = provider.matchWork(
                query = query,
                kind = kind,
                minMatchThreshold = minMatchThreshold,
                minConfidenceToBeat = minConfidenceToBeat,
                beforeRequest = gate,
                circuitBreaker = circuitBreaker,
                fileFingerprint = fileFingerprint,
                bypassLookupCache = bypassLookupCache,
            )
            cache[key] = result
            return result
        }
    }

    private inner class TmdbSessionCache(private val gateTag: String) {
        val searchCache = HashMap<SearchCacheKey, TmdbLookupOutcome<TmdbAutoMatchResult>>()
        val imdbCache = HashMap<Pair<String, TitleKind>, TmdbLookupOutcome<Pair<TitleKind, String>>>()
        val detailCache = HashMap<Pair<TitleKind, String>, TmdbLookupOutcome<TmdbWorkDetail>>()
        val seasonCache = HashMap<Pair<String, Int>, TmdbLookupOutcome<TmdbSeasonDetail>>()
        val seededSeasons = HashSet<Pair<String, Int>>()
        val checkedRefreshKeys = HashSet<String>()
        val prefetchedPosters = HashSet<String>()
        private val gate: suspend () -> Unit = { awaitActiveGate(gateTag) }

        suspend fun matchWork(
            provider: TmdbProvider,
            query: MatchQuery,
            kind: TitleKind,
            minMatchThreshold: Float,
        ): TmdbLookupOutcome<TmdbAutoMatchResult> {
            val key = SearchCacheKey(
                normTitle = TitleNormalizer.normalizeForMatch(query.title),
                normAltTitle = query.altTitle?.let { TitleNormalizer.normalizeForMatch(it) }.orEmpty(),
                year = query.year,
                kind = kind,
                threshold = minMatchThreshold,
            )
            searchCache[key]?.let { return it }
            val result = provider.matchWork(query, kind, minMatchThreshold, beforeRequest = gate)
            searchCache[key] = result
            return result
        }

        suspend fun findByImdb(
            provider: TmdbProvider,
            imdbId: String,
            preferredKind: TitleKind,
        ): TmdbLookupOutcome<Pair<TitleKind, String>> {
            val key = imdbId.trim().lowercase(Locale.ROOT) to preferredKind
            imdbCache[key]?.let { return it }
            val result = provider.findByImdbId(imdbId, preferredKind, beforeRequest = gate)
            imdbCache[key] = result
            return result
        }

        suspend fun getDetail(
            provider: TmdbProvider,
            kind: TitleKind,
            tmdbId: String,
        ): TmdbLookupOutcome<TmdbWorkDetail> {
            val key = kind to tmdbId
            detailCache[key]?.let { return it }
            val result = if (kind == TitleKind.MOVIE) {
                provider.getMovieDetail(tmdbId, beforeRequest = gate)
            } else {
                provider.getTvDetail(tmdbId, beforeRequest = gate)
            }
            detailCache[key] = result
            return result
        }

        suspend fun getSeason(
            provider: TmdbProvider,
            tvId: String,
            seasonNumber: Int,
        ): TmdbLookupOutcome<TmdbSeasonDetail> {
            val key = tvId to seasonNumber
            seasonCache[key]?.let { return it }
            val result = provider.getTvSeason(tvId, seasonNumber, beforeRequest = gate)
            seasonCache[key] = result
            return result
        }
    }

    private data class PreparedFileWrite(
        val file: LibraryFileEntity,
        val previousTitleKey: String?,
        val title: TitleEntity?,
        val seasons: List<TitleSeasonEntity> = emptyList(),
        val episodes: List<TitleEpisodeEntity> = emptyList(),
        val people: Pair<String, List<TitlePersonEntity>>? = null,
        val existingSnapshot: LibraryFileEntity? = null,
    )

    /**
     * Launches an asynchronous scan for [driver].
     * - If a scan is already running for `driver.sourceId` and [fullRescan] is false, returns the existing job.
     * - If [fullRescan] is true, cancels any in-flight scan for `driver.sourceId` and waits for it to stop
     *   before starting the fresh scan.
     */
    fun scanSource(driver: LibrarySourceDriver, fullRescan: Boolean = false): Job =
        getOrLaunchScan(
            sourceId = driver.sourceId,
            driverFactory = { driver },
            fullRescan = fullRescan,
            onlyIfStale = false,
        ).deferred

    private fun getOrLaunchScan(
        sourceId: String,
        driverFactory: () -> LibrarySourceDriver,
        fullRescan: Boolean,
        onlyIfStale: Boolean,
    ): ActiveScan {
        var previousToCancel: ActiveScan? = null
        var pendingToCancel: Deferred<Int>? = null
        val entry = synchronized(activeLock) {
            val existing = activeJobs[sourceId]
            if (existing != null && existing.deferred.isActive) {
                if (!fullRescan) {
                    return existing
                }
                previousToCancel = existing
                activeJobs.remove(sourceId)
            }
            if (fullRescan) {
                pendingToCancel = activePendingJobs.remove(sourceId)
            }
            val prev = previousToCancel
            val prevPending = pendingToCancel
            val created = ActiveScan()
            val deferred = scope.async(start = CoroutineStart.LAZY) {
                if (prev != null) {
                    runCatching { prev.deferred.join() }
                }
                if (prevPending != null) {
                    runCatching { prevPending.join() }
                }
                sourceMutex(sourceId).withLock {
                    if (onlyIfStale) {
                        val existingSource = database.librarySources().get(sourceId)
                        val cooldownAt = computeCooldownTimestamp(existingSource)
                        if (cooldownAt > 0L && clock() - cooldownAt < STALE_RESCAN_INTERVAL_MS) {
                            lastCooldownAtMemory[sourceId] = cooldownAt
                            return@withLock ScanResult(sourceId, 0, 0, 0, 0, 0, completed = true)
                        }
                    }
                    coroutineContext.ensureActive()
                    val driver = driverFactory()
                    created.driver = driver
                    if (created.cancelled || !isActive) {
                        driver.cancelInFlight()
                        coroutineContext.ensureActive()
                    }
                    runScan(driver, fullRescan = fullRescan)
                }
            }
            created.deferred = deferred
            activeJobs[sourceId] = created
            deferred.invokeOnCompletion {
                synchronized(activeLock) {
                    if (activeJobs[sourceId] === created) {
                        activeJobs.remove(sourceId)
                    }
                }
            }
            deferred.start()
            created
        }
        previousToCancel?.let { prev ->
            prev.cancelled = true
            prev.driver?.cancelInFlight()
            prev.deferred.cancel()
        }
        pendingToCancel?.cancel()
        return entry
    }

    /**
     * Launches a scan (or joins the already-running scan for `driver.sourceId` when [fullRescan]
     * is false, preventing concurrent duplicate scans) and suspends until it finishes.
     */
    suspend fun scanSourceAndAwait(driver: LibrarySourceDriver, fullRescan: Boolean = false): ScanResult {
        val sourceId = driver.sourceId
        if (fullRescan) {
            cancelSourceAndJoin(sourceId)
        }
        val active = getOrLaunchScan(
            sourceId = sourceId,
            driverFactory = { driver },
            fullRescan = fullRescan,
            onlyIfStale = false,
        )
        return try {
            active.deferred.await()
        } catch (ce: CancellationException) {
            // If the scan was cancelled (e.g. prolonged playback pause or cancelSource), rethrow
            // only if the caller's own coroutine was cancelled; otherwise return completed=false.
            coroutineContext.ensureActive()
            ScanResult(sourceId, 0, 0, 0, 0, 0, completed = false)
        }
    }

    /**
     * Triggers an incremental scan only when this source has not completed a scan (or recorded a
     * suspicious-empty attempt) within the last [STALE_RESCAN_INTERVAL_MS] (6 hours).
     */
    fun scanIfStale(driver: LibrarySourceDriver): Job? =
        scanIfStale(driver.sourceId) { driver }

    /**
     * Lazy-driver variant of [scanIfStale]: performs zero disk/Room IO on the caller thread,
     * checks the in-memory cooldown cache first, and otherwise checks Room `library_sources` on
     * [ioDispatcher] BEFORE invoking [driverFactory] so callers like `WallModel.onStart` never
     * allocate `OkHttpClient`/sessions or touch disk on the main thread when the source is fresh.
     */
    fun scanIfStale(sourceId: String, driverFactory: () -> LibrarySourceDriver): Job? {
        val cachedCooldownAt = lastCooldownAtMemory[sourceId]
        val now = clock()
        if (cachedCooldownAt != null && cachedCooldownAt > 0L && now - cachedCooldownAt < STALE_RESCAN_INTERVAL_MS) {
            return null
        }
        synchronized(activeLock) {
            val existing = activeJobs[sourceId]
            if (existing != null && existing.deferred.isActive) {
                return existing.deferred
            }
        }
        return getOrLaunchScan(
            sourceId = sourceId,
            driverFactory = driverFactory,
            fullRescan = false,
            onlyIfStale = true,
        ).deferred
    }

    fun cancelSource(sourceId: String) {
        val (active, pending) = synchronized(activeLock) {
            activeJobs.remove(sourceId) to activePendingJobs.remove(sourceId)
        }
        if (active != null) {
            active.cancelled = true
            active.driver?.cancelInFlight()
            active.deferred.cancel()
        }
        pending?.cancel()
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(running = false))
        }
    }

    /**
     * Cancels any in-flight scan AND any in-flight PENDING TMDB backfill for [sourceId],
     * suspending until both coroutines have completely exited (preventing DB commit races
     * during [removeSource] or [fullRescan]).
     */
    suspend fun cancelSourceAndJoin(sourceId: String) {
        val (active, pending) = synchronized(activeLock) {
            activeJobs.remove(sourceId) to activePendingJobs.remove(sourceId)
        }
        if (active != null) {
            active.cancelled = true
            active.driver?.cancelInFlight()
            active.deferred.cancelAndJoin()
        }
        pending?.cancelAndJoin()
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(running = false))
        }
    }

    fun cancelAll() {
        val (ids, coordinators, pendingJobs) = synchronized(activeLock) {
            val coords = pendingCoordinators.toList()
            pendingCoordinators.clear()
            val pJobs = activePendingJobs.values.toList()
            activePendingJobs.clear()
            Triple(activeJobs.keys.toList(), coords, pJobs)
        }
        for (c in coordinators) {
            c.cancel()
        }
        for (p in pendingJobs) {
            p.cancel()
        }
        for (id in ids) {
            cancelSource(id)
        }
    }

    /**
     * Processes ONLY `PENDING` library files via TMDB without re-listing any folders
     * (`docs/specs/09-infuse-home.md`: triggered automatically on network recovery / TMDB probe success).
     *
     * Runs per-source on the SAME per-source serial mutex as [scanSource], is cancelled & awaited
     * by [removeSource] / [cancelAll], and re-verifies row existence / `locked == false` /
     * `matchState == PENDING` inside the Room transaction before every write.
     */
    fun processPendingWithTmdb(): Job? {
        val provider = tmdbProvider ?: return null
        if (provider.client.config.effectiveApiKey().isEmpty()) return null
        lateinit var coordinator: Job
        coordinator = scope.launch(start = CoroutineStart.LAZY) {
            val sourceIds = try {
                database.libraryFiles().listDistinctPendingSources()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                LimeLog.warning("depth3d: pending TMDB backfill source listing failed: ${e.javaClass.simpleName}")
                return@launch
            }
            for (srcId in sourceIds) {
                coroutineContext.ensureActive()
                val job = getOrLaunchPendingForSource(srcId, provider) ?: continue
                try {
                    job.await()
                } catch (ce: CancellationException) {
                    coroutineContext.ensureActive()
                } catch (e: Exception) {
                    LimeLog.warning("depth3d: pending TMDB backfill failed for $srcId: ${e.javaClass.simpleName}")
                }
            }
        }
        synchronized(activeLock) {
            pendingCoordinators += coordinator
        }
        coordinator.invokeOnCompletion {
            synchronized(activeLock) {
                pendingCoordinators -= coordinator
            }
        }
        coordinator.start()
        return coordinator
    }

    suspend fun processPendingWithTmdbAndAwait(): Int {
        val provider = tmdbProvider ?: return 0
        if (provider.client.config.effectiveApiKey().isEmpty()) return 0
        val sourceIds = withContext(ioDispatcher) {
            database.libraryFiles().listDistinctPendingSources()
        }
        if (sourceIds.isEmpty()) return 0
        val jobs = sourceIds.mapNotNull { srcId ->
            coroutineContext.ensureActive()
            getOrLaunchPendingForSource(srcId, provider)
        }
        var total = 0
        for (job in jobs) {
            total += try {
                job.await()
            } catch (ce: CancellationException) {
                coroutineContext.ensureActive()
                0
            }
        }
        return total
    }

    private fun getOrLaunchPendingForSource(
        sourceId: String,
        provider: TmdbProvider,
    ): Deferred<Int>? = synchronized(activeLock) {
        if (sourceId in removingSources) return@synchronized null
        val existing = activePendingJobs[sourceId]
        if (existing != null && existing.isActive) {
            return@synchronized existing
        }
        val created = scope.async(start = CoroutineStart.LAZY) {
            sourceMutex(sourceId).withLock {
                coroutineContext.ensureActive()
                runPendingForSource(sourceId, provider)
            }
        }
        activePendingJobs[sourceId] = created
        created.invokeOnCompletion {
            synchronized(activeLock) {
                if (activePendingJobs[sourceId] === created) {
                    activePendingJobs.remove(sourceId)
                }
            }
        }
        created.start()
        created
    }

    private suspend fun runPendingForSource(sourceId: String, provider: TmdbProvider): Int {
        val fileDao = database.libraryFiles()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()
        val pendingFiles = fileDao.listActivePendingBySource(sourceId)
        if (pendingFiles.isEmpty()) return 0

        val gateTag = "pending:$sourceId"
        val session = TmdbSessionCache(gateTag)
        val metaPluginSession = MetadataPluginSessionCache(
            gateTag = gateTag,
            circuitBreakerThreshold = metadataPluginProvider?.circuitBreakerThreshold
                ?: MetadataPluginProvider.DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
        )
        var committedCount = 0

        try {
            for (chunk in pendingFiles.chunked(BATCH_SIZE)) {
                val writes = ArrayList<PreparedFileWrite>(chunk.size)
                for (row in chunk) {
                    awaitActiveGate(gateTag)
                    if (row.locked) continue
                    val prepared = resolvePendingRowWithTmdb(row, provider, session, metaPluginSession, titleDao, gateTag)
                        ?: continue
                    writes += prepared
                }
                if (writes.isEmpty()) continue
                awaitActiveGate(gateTag)
                val commitTime = clock()
                val committed = commitPendingBackfillChunk(
                    sourceId = sourceId,
                    pendingWrites = writes,
                    now = commitTime,
                    fileDao = fileDao,
                    titleDao = titleDao,
                    prefsDao = prefsDao,
                )
                committedCount += committed.size
                if (committed.isNotEmpty()) {
                    prefetchPostersForWrites(committed, session, gateTag)
                }
            }

            if (committedCount > 0) {
                runCatching { onTrimMetaArtCache?.invoke() }
            }
            return committedCount
        } finally {
            runCatching { metadataPluginProvider?.lookupCache?.flush() }
        }
    }

    private suspend fun resolvePendingRowWithTmdb(
        row: LibraryFileEntity,
        provider: TmdbProvider,
        session: TmdbSessionCache,
        metaPluginSession: MetadataPluginSessionCache,
        titleDao: TitleDao,
        gateTag: String,
    ): PreparedFileWrite? {
        val guessKind = runCatching { GuessKind.valueOf(row.guessKind) }.getOrDefault(GuessKind.UNKNOWN)
        if (guessKind == GuessKind.OTHER) return null
        val oldTitleKey = row.titleKey
        val existingTitle = oldTitleKey?.let { titleDao.get(it) }
        val existingImdb = existingTitle?.imdbId?.takeIf { it.isNotBlank() }
        val existingTmdb = existingTitle?.tmdbId?.takeIf { it.isNotBlank() }
        val isEpisode = guessKind == GuessKind.EPISODE
        val targetKind = if (isEpisode) TitleKind.SERIES else TitleKind.MOVIE
        val now = clock()

        var resolvedTmdbId: String? = existingTmdb
        var matchSource = runCatching { MatchSource.valueOf(row.matchSource) }.getOrDefault(MatchSource.NONE)
        var confidence = row.confidence
        var finalState = MatchState.PENDING
        var tmdbUnavailable = false

        if (resolvedTmdbId != null) {
            finalState = MatchState.MATCHED
            confidence = MatchScorer.CONFIDENCE_EXACT_ID
        } else if (existingImdb != null) {
            awaitActiveGate(gateTag)
            when (val found = session.findByImdb(provider, existingImdb, targetKind)) {
                is TmdbLookupOutcome.Found -> {
                    resolvedTmdbId = found.value.second
                    finalState = MatchState.MATCHED
                    confidence = MatchScorer.CONFIDENCE_EXACT_ID
                    if (matchSource == MatchSource.NONE) matchSource = MatchSource.NFO
                }
                TmdbLookupOutcome.Unavailable -> tmdbUnavailable = true
                TmdbLookupOutcome.NotFound -> Unit
            }
        }

        val isUnknownWithoutNfo = guessKind == GuessKind.UNKNOWN && row.matchSource != MatchSource.NFO.name
        val queryTitle = existingTitle?.title?.takeIf { it.isNotBlank() && existingTitle.provider == NfoProvider.PROVIDER_NFO }
            ?: row.parsedTitle
        val queryAlt = if (existingTitle?.provider == NfoProvider.PROVIDER_NFO) null else row.parsedAltTitle
        val queryYear = existingTitle?.year ?: row.parsedYear
        val minThreshold = if (isUnknownWithoutNfo) {
            MatchScorer.THRESHOLD_CONFIDENT
        } else {
            MatchScorer.THRESHOLD_MATCH
        }

        if (resolvedTmdbId == null && !tmdbUnavailable) {
            awaitActiveGate(gateTag)
            when (val match = session.matchWork(provider, MatchQuery(queryTitle, queryAlt, queryYear), targetKind, minThreshold)) {
                is TmdbLookupOutcome.Found -> {
                    resolvedTmdbId = match.value.tmdbId
                    confidence = match.value.confidence
                    finalState = MatchState.MATCHED
                    if (matchSource == MatchSource.NONE) matchSource = MatchSource.TMDB
                }
                TmdbLookupOutcome.NotFound -> {
                    finalState = MatchState.UNMATCHED
                    confidence = 0f
                }
                TmdbLookupOutcome.Unavailable -> {
                    tmdbUnavailable = true
                }
            }
        }

        // Fall back to metadata plugins when TMDB was unavailable, not found, or confidence < 0.85
        val pluginProvider = metadataPluginProvider
        var pluginMatch: MetadataPluginMatchResult? = null
        if (pluginProvider != null && existingTmdb == null &&
            (resolvedTmdbId == null || confidence < MatchScorer.THRESHOLD_CONFIDENT)
        ) {
            val pendingFp = MetadataPluginProvider.fileFingerprint(
                sourceId = row.sourceId,
                itemId = row.itemId,
                sizeBytes = row.sizeBytes,
                modifiedAt = row.modifiedAt,
                etag = row.etag,
                kind = row.guessKind,
                normalizedTitle = TitleNormalizer.normalizeForMatch(queryTitle),
                year = queryYear,
            )
            pluginMatch = metaPluginSession.matchWork(
                provider = pluginProvider,
                query = MatchQuery(queryTitle, queryAlt, queryYear),
                kind = targetKind,
                minMatchThreshold = minThreshold,
                minConfidenceToBeat = if (resolvedTmdbId != null) confidence else 0f,
                fileFingerprint = pendingFp,
                bypassLookupCache = false,
            )
        }

        if (pluginMatch != null) {
            val newTitleKey = pluginMatch.titleKey
            val preserveNfo = existingTitle != null && existingTitle.provider == NfoProvider.PROVIDER_NFO
            val sidecarPoster = existingTitle?.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val sidecarBackdrop = existingTitle?.backdropUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val lang = pluginProvider?.currentLanguageTag() ?: ""
            val titleEntity = MetadataPluginProvider.buildMergedTitleEntity(
                titleKey = newTitleKey,
                kind = targetKind,
                pluginId = pluginMatch.pluginId,
                pluginName = pluginMatch.pluginName,
                detail = pluginMatch.detail,
                language = lang,
                nfo = null,
                sidecarPosterUrl = sidecarPoster,
                sidecarBackdropUrl = sidecarBackdrop,
                fileAddedAt = row.firstSeenAt,
                nowMs = now,
                existing = existingTitle,
            ).let { built ->
                if (preserveNfo) {
                    built.copy(
                        title = existingTitle.title.takeIf { it.isNotBlank() } ?: built.title,
                        originalTitle = existingTitle.originalTitle ?: built.originalTitle,
                        year = existingTitle.year ?: built.year,
                        overview = existingTitle.overview?.takeIf { it.isNotBlank() } ?: built.overview,
                        rating = existingTitle.rating ?: built.rating,
                        runtimeMin = existingTitle.runtimeMin ?: built.runtimeMin,
                        genres = if (existingTitle.genres != "[]") existingTitle.genres else built.genres,
                        provider = NfoProvider.PROVIDER_NFO,
                    )
                } else {
                    built
                }
            }
            val existingNfoPeople = if (preserveNfo) titleDao.listPeople(existingTitle.titleKey) else emptyList()
            val people = when {
                existingNfoPeople.isNotEmpty() -> newTitleKey to existingNfoPeople.map { it.copy(titleKey = newTitleKey) }
                pluginMatch.detail.people.isNotEmpty() ->
                    newTitleKey to MetadataPluginProvider.buildPeopleEntities(newTitleKey, pluginMatch.pluginId, pluginMatch.detail, nfo = null)
                else -> null
            }
            val seasons = if (isEpisode) {
                MetadataPluginProvider.buildSeasonEntities(newTitleKey, pluginMatch.pluginId, pluginMatch.detail)
            } else {
                emptyList()
            }
            val episodes = if (isEpisode) {
                pluginMatch.detail.seasons.flatMap { s ->
                    s.episodes.mapNotNull { ep ->
                        MetadataPluginProvider.buildEpisodeEntity(
                            titleKey = newTitleKey,
                            pluginId = pluginMatch.pluginId,
                            season = s.season,
                            episode = ep.episode,
                            pluginEpisode = ep,
                            epNfo = null,
                            sidecarStillUrl = null,
                        )
                    }
                }
            } else {
                emptyList()
            }
            val resolvedSource = if (matchSource == MatchSource.NFO) MatchSource.NFO else MatchSource.PLUGIN
            val updatedFile = row.copy(
                titleKey = newTitleKey,
                matchState = MatchState.MATCHED.name,
                matchSource = resolvedSource.name,
                confidence = pluginMatch.confidence,
            )
            return PreparedFileWrite(
                file = updatedFile,
                previousTitleKey = oldTitleKey,
                title = titleEntity,
                seasons = seasons,
                episodes = episodes,
                people = people,
            )
        }

        if (tmdbUnavailable && resolvedTmdbId == null) return null

        if (finalState != MatchState.MATCHED || resolvedTmdbId == null) {
            val resolvedUnmatchedTitleKey = when {
                isUnknownWithoutNfo -> null
                isEpisode -> row.titleKey
                else -> row.titleKey ?: TitleKeys.unmatchedMovie(row.sourceId, row.itemId)
            }
            val fallbackTitleEntity = if (resolvedUnmatchedTitleKey != null && existingTitle == null && !isEpisode) {
                NfoProvider.buildTitleEntity(
                    titleKey = resolvedUnmatchedTitleKey,
                    kind = TitleKind.MOVIE,
                    nfo = null,
                    fallbackTitle = row.parsedTitle.ifBlank { SidecarMatcher.stemOf(row.fileName) },
                    fallbackYear = row.parsedYear,
                    posterUrl = null,
                    backdropUrl = null,
                    fileAddedAt = row.firstSeenAt,
                    nowMs = now,
                    existing = null,
                )
            } else {
                null
            }
            val updated = row.copy(
                titleKey = resolvedUnmatchedTitleKey,
                matchState = finalState.name,
                confidence = confidence,
            )
            return PreparedFileWrite(file = updated, previousTitleKey = oldTitleKey, title = fallbackTitleEntity)
        }

        val newTitleKey = if (isEpisode) TitleKeys.tmdbTv(resolvedTmdbId) else TitleKeys.tmdbMovie(resolvedTmdbId)
        awaitActiveGate(gateTag)
        val detail = (session.getDetail(provider, targetKind, resolvedTmdbId) as? TmdbLookupOutcome.Found)?.value
            ?: return null

        val preserveNfo = existingTitle != null && existingTitle.provider == NfoProvider.PROVIDER_NFO
        val titleEntity = buildBackfilledTitleEntity(
            titleKey = newTitleKey,
            detail = detail,
            existing = existingTitle,
            fallbackTitle = row.parsedTitle,
            fallbackYear = row.parsedYear,
            fallbackAddedAt = row.firstSeenAt,
            nowMs = now,
        )

        // Preserve NFO people if present under the previous/current titleKey; otherwise backfill from TMDB.
        val existingNfoPeople = if (preserveNfo) {
            titleDao.listPeople(existingTitle.titleKey)
        } else {
            emptyList()
        }
        val people = when {
            existingNfoPeople.isNotEmpty() ->
                newTitleKey to existingNfoPeople.map { it.copy(titleKey = newTitleKey) }
            detail.people.isNotEmpty() ->
                newTitleKey to TmdbProvider.buildPeopleEntities(newTitleKey, detail, nfo = null)
            else -> null
        }

        // Preserve local/WebDAV sidecar season posters from both oldTitleKey and newTitleKey.
        val seasons = if (isEpisode) {
            val existingSeasons = ArrayList<TitleSeasonEntity>()
            if (oldTitleKey != null) existingSeasons += titleDao.listSeasons(oldTitleKey)
            if (newTitleKey != oldTitleKey) existingSeasons += titleDao.listSeasons(newTitleKey)
            val sidecarSeasonPosters = LinkedHashMap<Int, String>()
            for (s in existingSeasons) {
                val url = s.posterUrl
                if (SidecarArtLocator.isSidecarUrl(url)) {
                    sidecarSeasonPosters.putIfAbsent(s.season, url!!)
                }
            }
            val built = TmdbProvider.buildSeasonEntities(newTitleKey, detail, sidecarSeasonPosters).toMutableList()
            val builtSeasonNums = built.mapTo(HashSet()) { it.season }
            for ((sn, posterUrl) in sidecarSeasonPosters) {
                if (sn !in builtSeasonNums) {
                    built += TitleSeasonEntity(titleKey = newTitleKey, season = sn, posterUrl = posterUrl)
                }
            }
            built
        } else {
            emptyList()
        }

        // Preserve per-episode NFO fields & sidecar stills from oldTitleKey / newTitleKey.
        val episodes = if (isEpisode && row.season != null) {
            awaitActiveGate(gateTag)
            val sDetail = (session.getSeason(provider, resolvedTmdbId, row.season) as? TmdbLookupOutcome.Found)?.value
            val existingEps = LinkedHashMap<Pair<Int, Int>, TitleEpisodeEntity>()
            if (oldTitleKey != null) {
                for (e in titleDao.listEpisodes(oldTitleKey)) {
                    existingEps[e.season to e.episode] = e
                }
            }
            if (newTitleKey != oldTitleKey) {
                for (e in titleDao.listEpisodes(newTitleKey)) {
                    existingEps.putIfAbsent(e.season to e.episode, e)
                }
            }
            val builtEps = ArrayList<TitleEpisodeEntity>()
            val seenEpKeys = HashSet<Pair<Int, Int>>()
            if (sDetail != null) {
                for (ep in sDetail.episodes) {
                    val key = ep.season to ep.episode
                    seenEpKeys += key
                    val prev = existingEps[key]
                    val prevSidecarStill = prev?.stillUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
                    val merged = TmdbProvider.buildEpisodeEntity(
                        titleKey = newTitleKey,
                        season = ep.season,
                        episode = ep.episode,
                        tmdbEpisode = ep,
                        epNfo = null,
                        sidecarStillUrl = prevSidecarStill,
                    )
                    if (merged != null && prev != null) {
                        builtEps += merged.copy(
                            name = prev.name?.takeIf { it.isNotBlank() } ?: merged.name,
                            overview = prev.overview?.takeIf { it.isNotBlank() } ?: merged.overview,
                            stillUrl = prevSidecarStill ?: merged.stillUrl ?: prev.stillUrl,
                            airDate = prev.airDate?.takeIf { it.isNotBlank() } ?: merged.airDate,
                            runtimeMin = prev.runtimeMin ?: merged.runtimeMin,
                        )
                    } else if (merged != null) {
                        builtEps += merged
                    }
                }
            }
            // Carry over any sidecar/NFO episode under oldTitleKey for this season that TMDB did not list.
            for ((key, prev) in existingEps) {
                if (key.first == row.season && key !in seenEpKeys) {
                    builtEps += prev.copy(titleKey = newTitleKey)
                }
            }
            builtEps
        } else {
            emptyList()
        }

        val updatedFile = row.copy(
            titleKey = newTitleKey,
            matchState = MatchState.MATCHED.name,
            matchSource = matchSource.name,
            confidence = confidence,
        )
        return PreparedFileWrite(
            file = updatedFile,
            previousTitleKey = oldTitleKey,
            title = titleEntity,
            seasons = seasons,
            episodes = episodes,
            people = people,
        )
    }

    private fun buildBackfilledTitleEntity(
        titleKey: String,
        detail: TmdbWorkDetail,
        existing: TitleEntity?,
        fallbackTitle: String,
        fallbackYear: Int?,
        fallbackAddedAt: Long,
        nowMs: Long,
    ): TitleEntity {
        val preserveNfo = existing != null && existing.provider == NfoProvider.PROVIDER_NFO
        val sidecarPoster = existing?.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
        val sidecarBackdrop = existing?.backdropUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
        return TitleEntity(
            titleKey = titleKey,
            kind = detail.kind.name,
            tmdbId = detail.id,
            imdbId = existing?.imdbId ?: detail.imdbId,
            title = if (preserveNfo && existing.title.isNotBlank()) existing.title else detail.title.ifBlank { existing?.title?.ifBlank { fallbackTitle } ?: fallbackTitle },
            originalTitle = if (preserveNfo) existing.originalTitle ?: detail.originalTitle else detail.originalTitle ?: existing?.originalTitle,
            year = if (preserveNfo) existing.year ?: detail.year else detail.year ?: existing?.year ?: fallbackYear,
            overview = if (preserveNfo && !existing.overview.isNullOrBlank()) existing.overview else detail.overview ?: existing?.overview,
            rating = if (preserveNfo && existing.rating != null) existing.rating else detail.rating ?: existing?.rating,
            voteCount = if (preserveNfo && existing.voteCount != null) existing.voteCount else detail.voteCount ?: existing?.voteCount,
            runtimeMin = if (preserveNfo && existing.runtimeMin != null) existing.runtimeMin else detail.runtimeMin ?: existing?.runtimeMin,
            genres = when {
                preserveNfo && existing.genres != "[]" -> existing.genres
                detail.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(detail.genres)
                else -> existing?.genres ?: "[]"
            },
            posterUrl = sidecarPoster ?: detail.posterPath ?: existing?.posterUrl,
            backdropUrl = sidecarBackdrop ?: detail.backdropPath ?: existing?.backdropUrl,
            status = detail.status ?: existing?.status,
            seasonCount = detail.seasonCount ?: existing?.seasonCount,
            language = detail.language,
            provider = if (preserveNfo) NfoProvider.PROVIDER_NFO else TmdbProvider.PROVIDER_TMDB,
            fetchedAt = nowMs,
            addedAt = existing?.addedAt ?: fallbackAddedAt,
            lastAddedAt = existing?.lastAddedAt ?: fallbackAddedAt,
        )
    }

    /**
     * Transactional guarded commit for background PENDING backfill: re-reads every target row
     * inside the transaction and ONLY commits rows that still exist, are not missing, are still
     * unlocked, and are still `PENDING`.
     */
    private suspend fun commitPendingBackfillChunk(
        sourceId: String,
        pendingWrites: List<PreparedFileWrite>,
        now: Long,
        fileDao: LibraryFileDao,
        titleDao: TitleDao,
        prefsDao: TitlePrefsDao,
    ): List<PreparedFileWrite> {
        if (pendingWrites.isEmpty()) return emptyList()
        val committed = ArrayList<PreparedFileWrite>(pendingWrites.size)
        database.withTransaction {
            val validWrites = ArrayList<PreparedFileWrite>(pendingWrites.size)
            for (w in pendingWrites) {
                val latest = fileDao.get(w.file.sourceId, w.file.itemId) ?: continue
                if (latest.missingSince != null || latest.locked || latest.matchState != MatchState.PENDING.name) {
                    continue
                }
                val mergedFile = latest.copy(
                    titleKey = w.file.titleKey,
                    matchState = w.file.matchState,
                    matchSource = w.file.matchSource,
                    confidence = w.file.confidence,
                )
                validWrites += w.copy(file = mergedFile, previousTitleKey = latest.titleKey)
            }
            if (validWrites.isEmpty()) return@withTransaction
            writePreparedBatchInTransaction(
                sourceId = sourceId,
                pendingWrites = validWrites,
                restoredIds = emptyList(),
                now = now,
                fileDao = fileDao,
                titleDao = titleDao,
                prefsDao = prefsDao,
            )
            committed += validWrites
        }
        return committed
    }

    private suspend fun prefetchPostersForWrites(
        writes: List<PreparedFileWrite>,
        session: TmdbSessionCache,
        gateTag: String,
    ) {
        val prefetch = onPrefetchPoster ?: return
        if (!isImagePrefetchAllowed()) return
        for (w in writes) {
            val poster = w.title?.posterUrl?.takeIf { it.isNotBlank() } ?: continue
            if (!session.prefetchedPosters.add(poster)) continue
            if (!isImagePrefetchAllowed()) return
            awaitActiveGate(gateTag)
            runCatching { prefetch(poster) }
        }
    }

    /**
     * Cancels and joins any active scan AND PENDING backfill for [sourceId], then removes its
     * `library_files`, `library_folders`, `library_sources`, and `src:<sourceId>:*` `home_rows`.
     * Leaves `titles` (for 90-day cache purge), `watch_progress`, and `title_prefs` intact.
     */
    suspend fun removeSource(sourceId: String) {
        synchronized(activeLock) {
            removingSources += sourceId
        }
        try {
            cancelSourceAndJoin(sourceId)
            withContext(ioDispatcher) {
                sourceMutex(sourceId).withLock {
                    database.withTransaction {
                        database.libraryFiles().deleteBySource(sourceId)
                        database.libraryFolders().deleteBySource(sourceId)
                        database.homeRows().deleteByPrefix(HomeRowIds.sourcePrefix(sourceId))
                        database.librarySources().delete(sourceId)
                    }
                    lastCooldownAtMemory.remove(sourceId)
                    _progress.update { it - sourceId }
                }
            }
        } finally {
            synchronized(activeLock) {
                removingSources -= sourceId
            }
        }
    }

    fun close() {
        cancelAll()
        onClose?.invoke()
    }

    private fun computeCooldownTimestamp(source: LibrarySourceEntity?): Long {
        if (source == null) return 0L
        val lastSuccess = source.lastSuccessAt ?: 0L
        val suspiciousAttempt = if (source.lastError?.startsWith(SUSPICIOUS_EMPTY_ERROR_PREFIX) == true) {
            source.lastAttemptAt ?: 0L
        } else {
            0L
        }
        return maxOf(lastSuccess, suspiciousAttempt)
    }

    /**
     * Cooperatively waits while playback or thermal pause is active.
     * If playback remains active longer than [maxPlaybackPauseMs] (default 2 min), cancels this
     * scan run so already-committed progress is preserved and future incremental scans resume cleanly.
     */
    private suspend fun awaitActiveGate(sourceId: String) {
        coroutineContext.ensureActive()
        while (playbackActiveFlow.value || thermalPausedFlow.value) {
            if (playbackActiveFlow.value) {
                val resumed = withTimeoutOrNull(maxPlaybackPauseMs) {
                    playbackActiveFlow.first { !it }
                }
                if (resumed == null) {
                    LimeLog.info(
                        "depth3d: library scan cancelled after prolonged playback pause ($sourceId, limitMs=$maxPlaybackPauseMs)",
                    )
                    throw CancellationException("Playback pause exceeded ${maxPlaybackPauseMs}ms")
                }
            } else if (thermalPausedFlow.value) {
                // Wait until thermal clears OR playback starts (so playback timeout still applies)
                combine(playbackActiveFlow, thermalPausedFlow) { pb, th -> pb || !th }
                    .first { shouldWake -> shouldWake }
            }
            coroutineContext.ensureActive()
        }
    }

    private suspend fun runScan(
        driver: LibrarySourceDriver,
        fullRescan: Boolean,
    ): ScanResult {
        val sourceId = driver.sourceId
        val fileDao = database.libraryFiles()
        val folderDao = database.libraryFolders()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()
        val sourceDao = database.librarySources()

        var discoveredVideos = 0
        var processedVideos = 0
        var skippedUnchanged = 0
        var failedFolders = 0
        var markedMissing = 0
        var hitVideoCap = false
        var driverTruncatedByCap = false
        var rootFailed = false
        var rootError: String? = null
        var suspiciousFolderError: String? = null
        val scanStartedAt = clock()

        val existingSource = sourceDao.get(sourceId)

        _progress.update { it + (sourceId to ScanProgress(done = 0, total = 0, running = true)) }

        // Immediately cancel in-flight network calls (PROPFIND/GET) when playback starts, running on
        // Dispatchers.Default so it is never starved even if all limitedParallelism(2) IO slots are busy.
        val playbackCancelWatcher = scope.launch(Dispatchers.Default) {
            playbackActiveFlow.collect { active ->
                if (active) {
                    driver.cancelInFlight()
                }
            }
        }

        try {
            sourceDao.upsert(
                (existingSource ?: LibrarySourceEntity(sourceId = sourceId)).copy(
                    lastAttemptAt = scanStartedAt,
                ),
            )
            val existingActiveCount = fileDao.countActiveBySource(sourceId)
            val isInitialScan = existingSource?.firstScanDoneAt == null &&
                existingSource?.lastSuccessAt == null &&
                fileDao.countBySource(sourceId) == 0
            val previouslyKnownActiveFolders = fileDao.listDistinctActiveFolders(sourceId).toSet()

            val queue = ArrayDeque<DiscoveredFolder>()
            queue.add(driver.rootFolder())

            val visitedFolders = HashSet<String>()
            val succeededFolders = HashSet<String>()
            val failedFolderPaths = HashSet<String>()
            val discoveredSubfoldersByParent = HashMap<String, Set<String>>()
            // Bounded cache: ONLY holds show-level sidecars for folders that have queued season subfolders,
            // and releases each parent entry as soon as its last season subfolder finishes.
            val folderSidecarCache = HashMap<String, List<SidecarEntry>>()
            val tvShowNfoCache = HashMap<String, CachedNfo>()
            val pendingSeasonChildren = HashMap<String, Int>()
            val tmdbSession = TmdbSessionCache(sourceId)
            val metaPluginSession = MetadataPluginSessionCache(
                gateTag = sourceId,
                circuitBreakerThreshold = metadataPluginProvider?.circuitBreakerThreshold
                    ?: MetadataPluginProvider.DEFAULT_CIRCUIT_BREAKER_THRESHOLD,
            )
            val activeMetaProviderForScan = metadataPluginProvider?.takeIf { it.hasActivePlugins() }
            val useSidecars = prefs.isSidecarEnabled()

            fun releaseParentSeasonCacheIfDone(seasonFolder: DiscoveredFolder) {
                if (seasonFolder.name.isEmpty() || FileNameParser.parseSeasonFolder(seasonFolder.name) == null) return
                val parentPath = parentFolderOf(seasonFolder.folderPath)
                val prevCount = pendingSeasonChildren[parentPath]
                if (prevCount == null) {
                    folderSidecarCache.remove(parentPath)
                    tvShowNfoCache.remove(parentPath)
                    return
                }
                val remaining = prevCount - 1
                if (remaining <= 0) {
                    pendingSeasonChildren.remove(parentPath)
                    folderSidecarCache.remove(parentPath)
                    tvShowNfoCache.remove(parentPath)
                } else {
                    pendingSeasonChildren[parentPath] = remaining
                }
            }

            while (queue.isNotEmpty()) {
                awaitActiveGate(sourceId)
                val folder = queue.removeFirst()
                if (!visitedFolders.add(folder.folderPath)) continue
                if (folder.depth > maxFolderDepth) continue
                if (folder.depth > 0 && FileNameParser.shouldSkipFolder(folder.name)) continue

                val listing = try {
                    withTimeout(folderTimeoutMs) {
                        driver.listFolder(folder)
                    }
                } catch (te: TimeoutCancellationException) {
                    if (playbackActiveFlow.value && coroutineContext.isActive) {
                        visitedFolders.remove(folder.folderPath)
                        queue.addFirst(folder)
                        continue
                    }
                    failedFolders++
                    failedFolderPaths += folder.folderPath
                    val sanitized = DiagnosticLogSanitizer.sanitizeMessageHead(te.message)
                    LimeLog.warning(
                        "depth3d: library scan folder timeout ($sourceId depth=${folder.depth}): $sanitized",
                    )
                    releaseParentSeasonCacheIfDone(folder)
                    if (folder.depth == 0) {
                        rootFailed = true
                        rootError = "Timeout: $sanitized"
                        break
                    }
                    continue
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    // If playback started mid-PROPFIND and cancelled the in-flight HTTP call, re-queue
                    // this folder without treating it as a failure and wait at awaitActiveGate().
                    if (playbackActiveFlow.value && coroutineContext.isActive) {
                        visitedFolders.remove(folder.folderPath)
                        queue.addFirst(folder)
                        continue
                    }
                    failedFolders++
                    failedFolderPaths += folder.folderPath
                    val sanitized = "${t.javaClass.simpleName}: ${DiagnosticLogSanitizer.sanitizeMessageHead(t.message)}"
                    LimeLog.warning(
                        "depth3d: library scan folder failed ($sourceId depth=${folder.depth}): $sanitized",
                    )
                    releaseParentSeasonCacheIfDone(folder)
                    if (folder.depth == 0) {
                        rootFailed = true
                        rootError = sanitized
                        break
                    }
                    continue
                }

                if (listing.truncatedByCap) {
                    driverTruncatedByCap = true
                }

                // S1 (R2 #1): Guard against suspicious empty root listing (e.g. unmounted NAS volume
                // or temporarily empty MediaStore) during background scans. User-initiated `fullRescan`
                // bypasses this guard immediately; background scans confirm real deletion once two
                // successful empty listings span >= 24h (`emptySince` persisted in `library_folders`).
                if (folder.depth == 0 &&
                    listing.subfolders.isEmpty() &&
                    listing.videos.isEmpty() &&
                    existingActiveCount > 0 &&
                    !fullRescan
                ) {
                    val existingFolder = folderDao.get(sourceId, folder.folderPath)
                    val firstEmptyAt = existingFolder?.emptySince
                    val confirmedEmpty = firstEmptyAt != null &&
                        scanStartedAt >= firstEmptyAt &&
                        scanStartedAt - firstEmptyAt >= suspiciousEmptyConfirmMs
                    if (!confirmedEmpty) {
                        if (firstEmptyAt == null || scanStartedAt < firstEmptyAt) {
                            folderDao.upsert(
                                LibraryFolderEntity(
                                    sourceId = sourceId,
                                    folderPath = folder.folderPath,
                                    sidecarDigest = existingFolder?.sidecarDigest,
                                    emptySince = scanStartedAt,
                                ),
                            )
                        }
                        failedFolders++
                        failedFolderPaths += folder.folderPath
                        rootFailed = true
                        rootError = "$SUSPICIOUS_EMPTY_ERROR_PREFIX root listing (had $existingActiveCount active files)"
                        LimeLog.warning("depth3d: library scan aborted ($sourceId): $rootError")
                        break
                    }
                    LimeLog.info(
                        "depth3d: confirmed empty root listing after >= ${suspiciousEmptyConfirmMs}ms ($sourceId)",
                    )
                }

                // S1 (R2 #1): Guard against a previously large folder suddenly returning 0 items
                // (likely mount/permission glitch). `fullRescan` bypasses immediately; background scans
                // confirm deletion after `emptySince` persists >= 24h in `library_folders`.
                if (folder.depth > 0 &&
                    listing.subfolders.isEmpty() &&
                    listing.videos.isEmpty() &&
                    listing.sidecars.isEmpty() &&
                    !fullRescan
                ) {
                    val folderPrefix = if (folder.folderPath.endsWith("/")) {
                        folder.folderPath
                    } else {
                        "${folder.folderPath}/"
                    }
                    val prevActiveInSubtree = fileDao.countActiveInSubtree(sourceId, folder.folderPath, folderPrefix)
                    if (prevActiveInSubtree >= suspiciousEmptyFolderThreshold) {
                        val existingFolder = folderDao.get(sourceId, folder.folderPath)
                        val firstEmptyAt = existingFolder?.emptySince
                        val confirmedEmpty = firstEmptyAt != null &&
                            scanStartedAt >= firstEmptyAt &&
                            scanStartedAt - firstEmptyAt >= suspiciousEmptyConfirmMs
                        if (!confirmedEmpty) {
                            if (firstEmptyAt == null || scanStartedAt < firstEmptyAt) {
                                folderDao.upsert(
                                    LibraryFolderEntity(
                                        sourceId = sourceId,
                                        folderPath = folder.folderPath,
                                        sidecarDigest = existingFolder?.sidecarDigest,
                                        emptySince = scanStartedAt,
                                    ),
                                )
                            }
                            failedFolders++
                            failedFolderPaths += folder.folderPath
                            val msg = "$SUSPICIOUS_EMPTY_ERROR_PREFIX folder ($prevActiveInSubtree active files previously)"
                            suspiciousFolderError = msg
                            LimeLog.warning("depth3d: library scan skipped suspicious folder ($sourceId depth=${folder.depth}): $msg")
                            releaseParentSeasonCacheIfDone(folder)
                            continue
                        }
                        LimeLog.info(
                            "depth3d: confirmed empty folder after >= ${suspiciousEmptyConfirmMs}ms ($sourceId depth=${folder.depth})",
                        )
                    }
                }

                succeededFolders += folder.folderPath

                // Queue non-skipped subfolders within max depth
                val validSubfolders = listing.subfolders.filter { sub ->
                    sub.depth <= maxFolderDepth && !FileNameParser.shouldSkipFolder(sub.name)
                }
                discoveredSubfoldersByParent[folder.folderPath] = validSubfolders.mapTo(HashSet()) { it.folderPath }
                val seasonChildrenCount = validSubfolders.count { sub ->
                    FileNameParser.parseSeasonFolder(sub.name) != null
                }
                if (useSidecars && seasonChildrenCount > 0) {
                    // Always cache show-level sidecars (even emptyList()) so season children never
                    // issue a redundant parent PROPFIND when the show folder has no sidecars.
                    folderSidecarCache[folder.folderPath] = filterShowLevelSidecars(listing.sidecars)
                    pendingSeasonChildren[folder.folderPath] = seasonChildrenCount
                }
                if (!hitVideoCap) {
                    for (sub in validSubfolders) {
                        if (sub.folderPath !in visitedFolders) {
                            queue.add(sub)
                        }
                    }
                }

                // Filter skipped filenames and enforce per-source video cap
                val nonSkippedVideos = listing.videos.filterNot { v ->
                    FileNameParser.shouldSkip(v.fileName, folder.folderPath)
                }
                if (nonSkippedVideos.isEmpty()) {
                    // Folder listed cleanly with zero direct videos -> clear any stale folder state
                    // (emptySince / sidecarDigest) and mark previously active direct videos missing.
                    folderDao.delete(sourceId, folder.folderPath)
                    if (!hitVideoCap && !driverTruncatedByCap && folder.folderPath in previouslyKnownActiveFolders) {
                        awaitActiveGate(sourceId)
                        markedMissing += fileDao.markFolderMissing(sourceId, folder.folderPath, clock())
                    }
                    releaseParentSeasonCacheIfDone(folder)
                    continue
                }

                val remainingBudget = (maxVideosPerSource - discoveredVideos).coerceAtLeast(0)
                val folderVideos = if (nonSkippedVideos.size > remainingBudget) {
                    hitVideoCap = true
                    nonSkippedVideos.take(remainingBudget)
                } else {
                    nonSkippedVideos
                }
                val folderTruncatedByCap = folderVideos.size < nonSkippedVideos.size

                if (folderVideos.isEmpty()) {
                    hitVideoCap = true
                    releaseParentSeasonCacheIfDone(folder)
                    break
                }

                discoveredVideos += folderVideos.size
                _progress.update { map ->
                    val prev = map[sourceId] ?: ScanProgress(0, 0, true)
                    map + (sourceId to prev.copy(total = discoveredVideos, running = true))
                }

                // Load ONLY this folder's existing rows from Room (never the whole source)
                val existingById = fileDao.listByFolder(sourceId, folder.folderPath).associateBy { it.itemId }
                val seenItemIds = HashSet<String>(folderVideos.size * 2)

                // Batch-parse all filenames in THIS folder on computeDispatcher and apply
                // sibling-file `episodeCandidate` promotion (spec Rule 3b).
                val parsedByItemId = withContext(computeDispatcher) {
                    parseAndPromoteFolderVideos(folderVideos, folder.folderPath, folder.name, driver.sourceKind)
                }

                // Pre-check whether folder-level movie artwork / movie.nfo is unambiguous
                val folderVideoCount = nonSkippedVideos.size
                val allowFolderArt = computeAllowFolderArt(folderVideos, parsedByItemId)

                // S7 / R2 #2: Compute sidecar digest (including parent show folder sidecars for season
                // subfolders) persisted in Room `library_folders` so adding/modifying `.nfo` or artwork
                // invalidates incremental skip for this folder.
                val isSeasonSubfolder = folder.name.isNotEmpty() && FileNameParser.parseSeasonFolder(folder.name) != null
                val parentShowSidecars = if (useSidecars && isSeasonSubfolder) {
                    val showDir = parentFolderOf(folder.folderPath)
                    getOrLoadFolderSidecars(driver, showDir, listing, folder.folderPath, folderSidecarCache, sourceId)
                } else {
                    emptyList()
                }
                val currentSidecarDigest = computeSidecarDigest(useSidecars, listing.sidecars, parentShowSidecars)
                val existingFolderState = folderDao.get(sourceId, folder.folderPath)
                val previousSidecarDigest = existingFolderState?.sidecarDigest
                // Spec: disabling sidecars leaves previously indexed rows untouched until fullRescan.
                // When sidecars are enabled, any digest change (or newly present sidecars after an
                // earlier sidecar-disabled scan) invalidates the unchanged-video skip.
                val sidecarsChanged = useSidecars && (
                    (previousSidecarDigest != null && previousSidecarDigest != currentSidecarDigest) ||
                        (previousSidecarDigest == null && currentSidecarDigest != "empty")
                    )

                // Process this folder's videos in chunks of BATCH_SIZE (50) rows per DB transaction
                for (chunk in folderVideos.chunked(BATCH_SIZE)) {
                    val pendingWrites = ArrayList<PreparedFileWrite>(chunk.size)
                    val restoredIds = ArrayList<String>()

                    for (video in chunk) {
                        awaitActiveGate(sourceId)
                        seenItemIds += video.itemId
                        val parsed = parsedByItemId[video.itemId] ?: withContext(computeDispatcher) {
                            FileNameParser.parse(video.fileName, folder.folderPath, driver.sourceKind)
                        }
                        if (parsed.skipped) {
                            incrementProgressDone(sourceId)
                            continue
                        }

                        val existing = existingById[video.itemId]
                        val kindUnchangedOrLocked = existing == null || existing.locked || existing.guessKind == parsed.kind.name
                        val canAttemptPendingMetaPlugin = existing != null &&
                            existing.matchState == MatchState.PENDING.name &&
                            !existing.locked &&
                            activeMetaProviderForScan != null &&
                            activeMetaProviderForScan.hasUncachedActivePlugin(
                                MetadataPluginProvider.fileFingerprint(
                                    sourceId = sourceId,
                                    itemId = video.itemId,
                                    sizeBytes = video.sizeBytes,
                                    modifiedAt = video.modifiedAt,
                                    etag = video.etag,
                                    kind = parsed.kind.name,
                                    normalizedTitle = TitleNormalizer.normalizeForMatch(parsed.title),
                                    year = parsed.year,
                                ),
                            )
                        val canAttemptPendingTmdb = existing != null &&
                            existing.matchState == MatchState.PENDING.name &&
                            !existing.locked &&
                            (
                                (
                                    tmdbProvider != null &&
                                        tmdbProvider.client.config.effectiveApiKey().isNotEmpty() &&
                                        tmdbProvider.client.status.value !is TmdbStatus.KeyRejected &&
                                        !tmdbProvider.client.status.value.let { st ->
                                            st is TmdbStatus.Unreachable && clock() < st.nextRetryAtMs
                                        }
                                    ) ||
                                    canAttemptPendingMetaPlugin
                                )
                        if (!fullRescan &&
                            !sidecarsChanged &&
                            !canAttemptPendingTmdb &&
                            existing != null &&
                            kindUnchangedOrLocked &&
                            existing.sizeBytes == video.sizeBytes &&
                            existing.modifiedAt == video.modifiedAt &&
                            existing.etag == video.etag
                        ) {
                            if (existing.missingSince != null) {
                                restoredIds += video.itemId
                            }
                            if (tmdbProvider != null && existing.titleKey != null && existing.matchState == MatchState.MATCHED.name) {
                                maybeRefreshStaleTmdbTitle(
                                    titleKey = existing.titleKey,
                                    seasonHint = existing.season,
                                    provider = tmdbProvider,
                                    session = tmdbSession,
                                    titleDao = titleDao,
                                    sourceId = sourceId,
                                )
                            }
                            skippedUnchanged++
                            incrementProgressDone(sourceId)
                            continue
                        }

                        val now = clock()
                        val firstSeenAt = when {
                            existing != null -> existing.firstSeenAt
                            isInitialScan && video.modifiedAt > 0L -> minOf(video.modifiedAt, now)
                            else -> now
                        }

                        val prepared = prepareVideoWrite(
                            driver = driver,
                            folder = folder,
                            listing = listing,
                            video = video,
                            parsed = parsed,
                            existing = existing,
                            firstSeenAt = firstSeenAt,
                            now = now,
                            fullRescan = fullRescan,
                            useSidecars = useSidecars,
                            folderVideoCount = folderVideoCount,
                            allowFolderArt = allowFolderArt,
                            folderSidecarCache = folderSidecarCache,
                            tvShowNfoCache = tvShowNfoCache,
                            tmdbSession = tmdbSession,
                            metaPluginSession = metaPluginSession,
                        )
                        pendingWrites += prepared.copy(existingSnapshot = existing)
                        processedVideos++
                        incrementProgressDone(sourceId)
                    }

                    if (pendingWrites.isNotEmpty() || restoredIds.isNotEmpty()) {
                        awaitActiveGate(sourceId)
                        val commitTime = clock()
                        commitFolderChunk(
                            sourceId = sourceId,
                            pendingWrites = pendingWrites,
                            restoredIds = restoredIds,
                            now = commitTime,
                            fileDao = fileDao,
                            titleDao = titleDao,
                            prefsDao = prefsDao,
                        )
                        prefetchPostersForWrites(pendingWrites, tmdbSession, sourceId)
                    }
                }

                // Persist updated sidecarDigest & clear emptySince now that this folder listed non-empty
                if (useSidecars) {
                    if (existingFolderState == null ||
                        existingFolderState.sidecarDigest != currentSidecarDigest ||
                        existingFolderState.emptySince != null
                    ) {
                        folderDao.upsert(
                            LibraryFolderEntity(
                                sourceId = sourceId,
                                folderPath = folder.folderPath,
                                sidecarDigest = currentSidecarDigest,
                                emptySince = null,
                            ),
                        )
                    }
                } else if (existingFolderState?.emptySince != null) {
                    if (existingFolderState.sidecarDigest != null) {
                        folderDao.upsert(existingFolderState.copy(emptySince = null))
                    } else {
                        folderDao.delete(sourceId, folder.folderPath)
                    }
                }

                // Release per-folder NFO/sidecar caches immediately after folder completes (S4)
                tvShowNfoCache.remove(folder.folderPath)
                if (seasonChildrenCount == 0) {
                    folderSidecarCache.remove(folder.folderPath)
                }
                releaseParentSeasonCacheIfDone(folder)

                // Mark vanished files inside THIS successfully-listed folder (unless truncated by cap)
                if (!folderTruncatedByCap && !driverTruncatedByCap) {
                    val vanished = existingById.values.filter { row ->
                        row.missingSince == null && row.itemId !in seenItemIds
                    }
                    if (vanished.isNotEmpty()) {
                        for (vanishedChunk in vanished.chunked(BATCH_SIZE)) {
                            awaitActiveGate(sourceId)
                            val missingTime = clock()
                            database.withTransaction {
                                for (row in vanishedChunk) {
                                    fileDao.markMissing(sourceId, row.itemId, missingTime)
                                }
                            }
                            markedMissing += vanishedChunk.size
                        }
                    }
                }

                if (hitVideoCap) {
                    break
                }
            }

            if (rootFailed) {
                val effectiveError = rootError ?: "Root listing failed"
                sourceDao.upsert(
                    (existingSource ?: LibrarySourceEntity(sourceId = sourceId)).copy(
                        lastAttemptAt = scanStartedAt,
                        lastError = effectiveError,
                    ),
                )
                if (effectiveError.startsWith(SUSPICIOUS_EMPTY_ERROR_PREFIX)) {
                    lastCooldownAtMemory[sourceId] = scanStartedAt
                }
                return ScanResult(
                    sourceId = sourceId,
                    discoveredVideos = discoveredVideos,
                    processedVideos = processedVideos,
                    skippedUnchanged = skippedUnchanged,
                    failedFolders = failedFolders,
                    markedMissing = markedMissing,
                    completed = false,
                )
            }

            // Detect completely deleted subfolders ONLY when their parent listed successfully
            // and neither scanner nor MediaStore driver hit the per-source video cap (S3).
            if (!hitVideoCap && !driverTruncatedByCap) {
                val rootPath = driver.rootFolder().folderPath
                val vanishedFolders = previouslyKnownActiveFolders.filter { oldFolder ->
                    oldFolder !in succeededFolders &&
                        !isUnderAnyFailedFolder(oldFolder, failedFolderPaths) &&
                        wasDeletedUnderSucceededParent(oldFolder, rootPath, succeededFolders, discoveredSubfoldersByParent)
                }
                for (vanishedFolder in vanishedFolders) {
                    awaitActiveGate(sourceId)
                    markedMissing += fileDao.markFolderMissing(sourceId, vanishedFolder, clock())
                    folderDao.delete(sourceId, vanishedFolder)
                }
                // Also purge any remaining `library_folders` rows for vanished directories that
                // had no active files directly inside them.
                for (folderRow in folderDao.listBySource(sourceId)) {
                    val p = folderRow.folderPath
                    if (p !in succeededFolders &&
                        !isUnderAnyFailedFolder(p, failedFolderPaths) &&
                        wasDeletedUnderSucceededParent(p, rootPath, succeededFolders, discoveredSubfoldersByParent)
                    ) {
                        folderDao.delete(sourceId, p)
                    }
                }
            }

            // 90-day retention cleanup for long-missing files & orphan title cache rows
            awaitActiveGate(sourceId)
            val finishedAt = clock()
            val cutoff = finishedAt - MISSING_RETENTION_MS
            if (cutoff > 0L) {
                database.withTransaction {
                    fileDao.deleteMissingOlderThan(cutoff)
                    titleDao.deleteOrphanTitlesOlderThan(cutoff)
                }
            }

            sourceDao.upsert(
                LibrarySourceEntity(
                    sourceId = sourceId,
                    firstScanDoneAt = existingSource?.firstScanDoneAt ?: finishedAt,
                    lastSuccessAt = finishedAt,
                    lastAttemptAt = scanStartedAt,
                    lastError = suspiciousFolderError,
                ),
            )
            lastCooldownAtMemory[sourceId] = finishedAt
            runCatching { onTrimMetaArtCache?.invoke() }
            LimeLog.info(
                "depth3d: library scan finished ($sourceId): discovered=$discoveredVideos " +
                    "processed=$processedVideos unchanged=$skippedUnchanged failedFolders=$failedFolders " +
                    "missing=$markedMissing elapsedMs=${finishedAt - scanStartedAt}",
            )

            return ScanResult(
                sourceId = sourceId,
                discoveredVideos = discoveredVideos,
                processedVideos = processedVideos,
                skippedUnchanged = skippedUnchanged,
                failedFolders = failedFolders,
                markedMissing = markedMissing,
                completed = true,
            )
        } finally {
            runCatching { metadataPluginProvider?.lookupCache?.flush() }
            playbackCancelWatcher.cancel()
            _progress.update { map ->
                val prev = map[sourceId] ?: return@update map
                map + (sourceId to prev.copy(running = false))
            }
        }
    }

    private suspend fun maybeRefreshStaleTmdbTitle(
        titleKey: String,
        seasonHint: Int?,
        provider: TmdbProvider,
        session: TmdbSessionCache,
        titleDao: TitleDao,
        sourceId: String,
        forceRefresh: Boolean = false,
    ) {
        if (!session.checkedRefreshKeys.add(titleKey)) return
        if (provider.client.config.effectiveApiKey().isEmpty()) return
        val status = provider.client.status.value
        if (status is TmdbStatus.KeyRejected) return
        if (status is TmdbStatus.Unreachable && clock() < status.nextRetryAtMs) return

        val existing = titleDao.get(titleKey) ?: return
        val now = clock()
        if (!forceRefresh && !TmdbProvider.needsRefresh(existing, now, provider.currentLanguage())) return
        val tmdbId = existing.tmdbId?.takeIf { it.isNotBlank() } ?: return
        val kind = runCatching { TitleKind.valueOf(existing.kind) }.getOrDefault(TitleKind.MOVIE)

        awaitActiveGate(sourceId)
        val detail = (session.getDetail(provider, kind, tmdbId) as? TmdbLookupOutcome.Found)?.value ?: return
        val preserveNfo = existing.provider == NfoProvider.PROVIDER_NFO
        val refreshedTitle = buildBackfilledTitleEntity(
            titleKey = titleKey,
            detail = detail,
            existing = existing,
            fallbackTitle = existing.title,
            fallbackYear = existing.year,
            fallbackAddedAt = existing.addedAt,
            nowMs = now,
        )

        val updatedSeasons = if (kind == TitleKind.SERIES) {
            val existingSidecarSeasonPosters = titleDao.listSeasons(titleKey)
                .mapNotNull { s -> s.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }?.let { s.season to it } }
                .toMap()
            TmdbProvider.buildSeasonEntities(titleKey, detail, existingSidecarSeasonPosters)
        } else {
            emptyList()
        }

        val updatedEpisodes = if (kind == TitleKind.SERIES && seasonHint != null) {
            awaitActiveGate(sourceId)
            val sDetail = (session.getSeason(provider, tmdbId, seasonHint) as? TmdbLookupOutcome.Found)?.value
            if (sDetail != null) {
                val existingEps = titleDao.listEpisodes(titleKey).associateBy { it.season to it.episode }
                sDetail.episodes.mapNotNull { ep ->
                    val prev = existingEps[ep.season to ep.episode]
                    val prevSidecarStill = prev?.stillUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
                    val merged = TmdbProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = ep.season,
                        episode = ep.episode,
                        tmdbEpisode = ep,
                        epNfo = null,
                        sidecarStillUrl = prevSidecarStill,
                    )
                    if (merged != null && prev != null && preserveNfo) {
                        merged.copy(
                            name = prev.name?.takeIf { it.isNotBlank() } ?: merged.name,
                            overview = prev.overview?.takeIf { it.isNotBlank() } ?: merged.overview,
                        )
                    } else {
                        merged
                    }
                }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        awaitActiveGate(sourceId)
        database.withTransaction {
            // Do not resurrect a title row that was undone/deleted while TMDB fetch was in flight.
            if (titleDao.get(titleKey) == null || database.libraryFiles().listActiveByTitleKey(titleKey).isEmpty()) {
                return@withTransaction
            }
            titleDao.upsert(refreshedTitle)
            if (updatedSeasons.isNotEmpty()) {
                titleDao.upsertSeasons(updatedSeasons)
            }
            if (updatedEpisodes.isNotEmpty()) {
                titleDao.upsertEpisodes(updatedEpisodes)
            }
            if (!preserveNfo && detail.people.isNotEmpty()) {
                titleDao.replacePeople(titleKey, TmdbProvider.buildPeopleEntities(titleKey, detail, nfo = null))
            }
        }
        val poster = refreshedTitle.posterUrl?.takeIf { it.isNotBlank() }
        val prefetch = onPrefetchPoster
        if (poster != null && prefetch != null && isImagePrefetchAllowed() && session.prefetchedPosters.add(poster)) {
            awaitActiveGate(sourceId)
            runCatching { prefetch(poster) }
        }
    }

    private suspend fun prepareVideoWrite(
        driver: LibrarySourceDriver,
        folder: DiscoveredFolder,
        listing: FolderListing,
        video: DiscoveredVideo,
        parsed: ParsedName,
        existing: LibraryFileEntity?,
        firstSeenAt: Long,
        now: Long,
        fullRescan: Boolean,
        useSidecars: Boolean,
        folderVideoCount: Int,
        allowFolderArt: Boolean,
        folderSidecarCache: MutableMap<String, List<SidecarEntry>>,
        tvShowNfoCache: MutableMap<String, CachedNfo>,
        tmdbSession: TmdbSessionCache,
        metaPluginSession: MetadataPluginSessionCache,
    ): PreparedFileWrite {
        val sourceId = driver.sourceId
        val effectiveHeight = video.height ?: existing?.height ?: parsed.height
        val effectiveDuration = video.durationMs ?: existing?.durationMs
        val effectiveHdr = existing?.hdr ?: parsed.hdr
        val effectiveCodec = existing?.codec ?: parsed.codec

        // Locked rows preserve user-assigned mapping (`titleKey`, `season`, `episode`, `matchState`, `matchSource`, `confidence`)
        if (existing != null && existing.locked) {
            val updatedFile = existing.copy(
                folderPath = folder.folderPath,
                fileName = video.fileName,
                sizeBytes = video.sizeBytes,
                modifiedAt = video.modifiedAt,
                etag = video.etag,
                durationMs = effectiveDuration,
                height = effectiveHeight,
                hdr = effectiveHdr,
                codec = effectiveCodec,
                parsedTitle = parsed.title,
                parsedAltTitle = parsed.altTitle,
                parsedYear = parsed.year,
                guessKind = parsed.kind.name,
                edition = parsed.edition,
                part = parsed.part,
                lastSeenAt = now,
                missingSince = null,
            )
            // Refresh TMDB metadata for locked TMDB titles on full rescan / TTL without altering
            // titleKey or season/episode (`docs/specs/09-infuse-home.md` P5).
            if (tmdbProvider != null &&
                updatedFile.titleKey != null &&
                updatedFile.matchState == MatchState.MATCHED.name &&
                TitleKeys.isTmdbKey(updatedFile.titleKey)
            ) {
                maybeRefreshStaleTmdbTitle(
                    titleKey = updatedFile.titleKey,
                    seasonHint = updatedFile.season,
                    provider = tmdbProvider,
                    session = tmdbSession,
                    titleDao = database.titles(),
                    sourceId = sourceId,
                    forceRefresh = fullRescan,
                )
            }
            // User-fixed matches (`MatchSource.USER`) explicitly overrode local sidecar `.nfo`,
            // so never overwrite their TMDB metadata with sidecars from the folder.
            if (!useSidecars || updatedFile.titleKey == null || updatedFile.matchSource == MatchSource.USER.name) {
                return PreparedFileWrite(updatedFile, null, null)
            }
            return refreshLockedMetadata(
                driver = driver,
                folder = folder,
                listing = listing,
                video = video,
                parsed = parsed,
                updatedFile = updatedFile,
                now = now,
                folderVideoCount = folderVideoCount,
                allowFolderArt = allowFolderArt,
                folderSidecarCache = folderSidecarCache,
                tvShowNfoCache = tvShowNfoCache,
            )
        }

        // OTHER videos never read sidecars or enter `titles`
        if (parsed.kind == GuessKind.OTHER) {
            val file = buildFileEntity(
                sourceId = sourceId,
                folderPath = folder.folderPath,
                video = video,
                parsed = parsed,
                height = effectiveHeight,
                durationMs = effectiveDuration,
                hdr = effectiveHdr,
                codec = effectiveCodec,
                titleKey = null,
                season = null,
                episode = null,
                episodeEnd = null,
                matchState = MatchState.OTHER,
                matchSource = MatchSource.NONE,
                confidence = 0f,
                locked = false,
                firstSeenAt = firstSeenAt,
                now = now,
            )
            return PreparedFileWrite(file, existing?.titleKey, null)
        }

        // EPISODE files: locate show folder, tvshow.nfo, season poster, and episode .nfo/thumb
        if (parsed.kind == GuessKind.EPISODE) {
            return prepareEpisodeWrite(
                driver = driver,
                folder = folder,
                listing = listing,
                video = video,
                parsed = parsed,
                existing = existing,
                height = effectiveHeight,
                durationMs = effectiveDuration,
                hdr = effectiveHdr,
                codec = effectiveCodec,
                firstSeenAt = firstSeenAt,
                now = now,
                fullRescan = fullRescan,
                useSidecars = useSidecars,
                folderSidecarCache = folderSidecarCache,
                tvShowNfoCache = tvShowNfoCache,
                tmdbSession = tmdbSession,
                metaPluginSession = metaPluginSession,
            )
        }

        // MOVIE or UNKNOWN: check movie sidecar `.nfo` and artwork
        val movieSidecars = if (useSidecars) {
            SidecarMatcher.findMovieSidecars(
                videoFileName = video.fileName,
                siblings = listing.sidecars,
                videoCountInFolder = folderVideoCount,
                allowFolderArt = allowFolderArt,
            )
        } else {
            MovieSidecars()
        }
        val movieNfo = if (useSidecars && movieSidecars.nfo != null) {
            readAndParseNfo(driver, movieSidecars.nfo.path)
        } else {
            null
        }
        val posterUrl = movieSidecars.poster?.let { SidecarArtLocator.encode(sourceId, it) }
        val backdropUrl = movieSidecars.backdrop?.let { SidecarArtLocator.encode(sourceId, it) }
        val activeProvider = tmdbProvider?.takeIf { it.client.config.effectiveApiKey().isNotEmpty() }

        if (parsed.kind == GuessKind.UNKNOWN && movieNfo == null) {
            if (!parsed.looksLikeTitle) {
                val file = buildFileEntity(
                    sourceId = sourceId,
                    folderPath = folder.folderPath,
                    video = video,
                    parsed = parsed,
                    height = effectiveHeight,
                    durationMs = effectiveDuration,
                    hdr = effectiveHdr,
                    codec = effectiveCodec,
                    titleKey = null,
                    season = null,
                    episode = null,
                    episodeEnd = null,
                    matchState = MatchState.UNMATCHED,
                    matchSource = MatchSource.NONE,
                    confidence = 0f,
                    locked = false,
                    firstSeenAt = firstSeenAt,
                    now = now,
                )
                return PreparedFileWrite(file, existing?.titleKey, null)
            }

            var unknownTmdbDefinitiveNotFound = false
            if (activeProvider != null) {
                awaitActiveGate(sourceId)
                when (
                    val match = tmdbSession.matchWork(
                        provider = activeProvider,
                        query = MatchQuery(parsed.title, parsed.altTitle, parsed.year),
                        kind = TitleKind.MOVIE,
                        minMatchThreshold = MatchScorer.THRESHOLD_CONFIDENT,
                    )
                ) {
                    is TmdbLookupOutcome.Found -> {
                        awaitActiveGate(sourceId)
                        when (val detailOut = tmdbSession.getDetail(activeProvider, TitleKind.MOVIE, match.value.tmdbId)) {
                            is TmdbLookupOutcome.Found -> {
                                val detail = detailOut.value
                                val tk = TitleKeys.tmdbMovie(detail.id)
                                val file = buildFileEntity(
                                    sourceId = sourceId,
                                    folderPath = folder.folderPath,
                                    video = video,
                                    parsed = parsed,
                                    height = effectiveHeight,
                                    durationMs = effectiveDuration,
                                    hdr = effectiveHdr,
                                    codec = effectiveCodec,
                                    titleKey = tk,
                                    season = null,
                                    episode = null,
                                    episodeEnd = null,
                                    matchState = MatchState.MATCHED,
                                    matchSource = MatchSource.TMDB,
                                    confidence = match.value.confidence,
                                    locked = false,
                                    firstSeenAt = firstSeenAt,
                                    now = now,
                                )
                                val titleEntity = TmdbProvider.buildMergedTitleEntity(
                                    titleKey = tk,
                                    detail = detail,
                                    nfo = null,
                                    sidecarPosterUrl = posterUrl,
                                    sidecarBackdropUrl = backdropUrl,
                                    fileAddedAt = firstSeenAt,
                                    nowMs = now,
                                    existing = null,
                                )
                                val people = detail.people.takeIf { it.isNotEmpty() }?.let {
                                    tk to TmdbProvider.buildPeopleEntities(tk, detail, nfo = null)
                                }
                                return PreparedFileWrite(file, existing?.titleKey, titleEntity, people = people)
                            }
                            TmdbLookupOutcome.NotFound -> unknownTmdbDefinitiveNotFound = true
                            TmdbLookupOutcome.Unavailable -> Unit
                        }
                    }
                    TmdbLookupOutcome.NotFound -> unknownTmdbDefinitiveNotFound = true
                    TmdbLookupOutcome.Unavailable -> Unit
                }
            }

            // Fallback to metadata plugins (requiring high confidence >= 0.85 for UNKNOWN files)
            val pluginProvider = metadataPluginProvider
            if (pluginProvider != null) {
                val fp = MetadataPluginProvider.fileFingerprint(
                    sourceId = sourceId,
                    itemId = video.itemId,
                    sizeBytes = video.sizeBytes,
                    modifiedAt = video.modifiedAt,
                    etag = video.etag,
                    kind = parsed.kind.name,
                    normalizedTitle = TitleNormalizer.normalizeForMatch(parsed.title),
                    year = parsed.year,
                )
                val pluginMatch = metaPluginSession.matchWork(
                    provider = pluginProvider,
                    query = MatchQuery(parsed.title, parsed.altTitle, parsed.year),
                    kind = TitleKind.MOVIE,
                    minMatchThreshold = MatchScorer.THRESHOLD_CONFIDENT,
                    fileFingerprint = fp,
                    bypassLookupCache = fullRescan,
                )
                if (pluginMatch != null) {
                    val tk = pluginMatch.titleKey
                    val file = buildFileEntity(
                        sourceId = sourceId,
                        folderPath = folder.folderPath,
                        video = video,
                        parsed = parsed,
                        height = effectiveHeight,
                        durationMs = effectiveDuration,
                        hdr = effectiveHdr,
                        codec = effectiveCodec,
                        titleKey = tk,
                        season = null,
                        episode = null,
                        episodeEnd = null,
                        matchState = MatchState.MATCHED,
                        matchSource = MatchSource.PLUGIN,
                        confidence = pluginMatch.confidence,
                        locked = false,
                        firstSeenAt = firstSeenAt,
                        now = now,
                    )
                    val titleEntity = MetadataPluginProvider.buildMergedTitleEntity(
                        titleKey = tk,
                        kind = TitleKind.MOVIE,
                        pluginId = pluginMatch.pluginId,
                        pluginName = pluginMatch.pluginName,
                        detail = pluginMatch.detail,
                        language = pluginProvider.currentLanguageTag(),
                        nfo = null,
                        sidecarPosterUrl = posterUrl,
                        sidecarBackdropUrl = backdropUrl,
                        fileAddedAt = firstSeenAt,
                        nowMs = now,
                        existing = null,
                    )
                    val people = pluginMatch.detail.people.takeIf { it.isNotEmpty() }?.let {
                        tk to MetadataPluginProvider.buildPeopleEntities(tk, pluginMatch.pluginId, pluginMatch.detail, nfo = null)
                    }
                    return PreparedFileWrite(file, existing?.titleKey, titleEntity, people = people)
                }
            }

            val file = buildFileEntity(
                sourceId = sourceId,
                folderPath = folder.folderPath,
                video = video,
                parsed = parsed,
                height = effectiveHeight,
                durationMs = effectiveDuration,
                hdr = effectiveHdr,
                codec = effectiveCodec,
                titleKey = null,
                season = null,
                episode = null,
                episodeEnd = null,
                matchState = if (unknownTmdbDefinitiveNotFound) MatchState.UNMATCHED else MatchState.PENDING,
                matchSource = MatchSource.NONE,
                confidence = 0f,
                locked = false,
                firstSeenAt = firstSeenAt,
                now = now,
            )
            return PreparedFileWrite(file, existing?.titleKey, null)
        }

        val nfoTmdbId = movieNfo?.tmdbId?.takeIf { it.isNotBlank() }
        val nfoImdbId = movieNfo?.imdbId?.takeIf { it.isNotBlank() }
        val hasNfoData = movieNfo?.hasAnyData() == true
        val effectiveParsedTitle = movieNfo?.title?.takeIf { it.isNotBlank() } ?: parsed.title
        val effectiveParsedYear = movieNfo?.year ?: parsed.year

        var resolvedTmdbId: String? = nfoTmdbId
        var matchState = if (resolvedTmdbId != null) MatchState.MATCHED else MatchState.PENDING
        var matchSource = if (hasNfoData) MatchSource.NFO else MatchSource.NONE
        var confidence = if (resolvedTmdbId != null || nfoImdbId != null) MatchScorer.CONFIDENCE_EXACT_ID else 0f
        var tmdbDetail: TmdbWorkDetail? = null

        if (activeProvider != null) {
            var unavailable = false
            if (resolvedTmdbId == null && nfoImdbId != null) {
                awaitActiveGate(sourceId)
                when (val found = tmdbSession.findByImdb(activeProvider, nfoImdbId, TitleKind.MOVIE)) {
                    is TmdbLookupOutcome.Found -> {
                        resolvedTmdbId = found.value.second
                        matchState = MatchState.MATCHED
                        confidence = MatchScorer.CONFIDENCE_EXACT_ID
                        if (matchSource == MatchSource.NONE) matchSource = MatchSource.NFO
                    }
                    TmdbLookupOutcome.NotFound -> Unit
                    TmdbLookupOutcome.Unavailable -> unavailable = true
                }
            }
            if (resolvedTmdbId == null && !unavailable) {
                awaitActiveGate(sourceId)
                val query = MatchQuery(
                    title = effectiveParsedTitle,
                    altTitle = if (!movieNfo?.title.isNullOrBlank()) null else parsed.altTitle,
                    year = effectiveParsedYear,
                )
                when (val match = tmdbSession.matchWork(activeProvider, query, TitleKind.MOVIE, MatchScorer.THRESHOLD_MATCH)) {
                    is TmdbLookupOutcome.Found -> {
                        resolvedTmdbId = match.value.tmdbId
                        matchState = MatchState.MATCHED
                        confidence = match.value.confidence
                        if (matchSource == MatchSource.NONE) matchSource = MatchSource.TMDB
                    }
                    TmdbLookupOutcome.NotFound -> {
                        matchState = MatchState.UNMATCHED
                        confidence = 0f
                    }
                    TmdbLookupOutcome.Unavailable -> {
                        matchState = MatchState.PENDING
                    }
                }
            }
            if (resolvedTmdbId != null) {
                awaitActiveGate(sourceId)
                when (val detailOut = tmdbSession.getDetail(activeProvider, TitleKind.MOVIE, resolvedTmdbId)) {
                    is TmdbLookupOutcome.Found -> tmdbDetail = detailOut.value
                    TmdbLookupOutcome.NotFound -> {
                        if (nfoTmdbId == null) {
                            resolvedTmdbId = null
                            matchState = MatchState.UNMATCHED
                            confidence = 0f
                        }
                    }
                    TmdbLookupOutcome.Unavailable -> {
                        if (nfoTmdbId == null) {
                            resolvedTmdbId = null
                            matchState = MatchState.PENDING
                            confidence = 0f
                        }
                    }
                }
            }
        }

        // Order: NFO -> TMDB -> Metadata plugins (only when NFO has no TMDB ID AND TMDB didn't match with >= 0.85) -> Filename
        val pluginProvider = metadataPluginProvider
        var pluginMatch: MetadataPluginMatchResult? = null
        val tmdbConfident = resolvedTmdbId != null && tmdbDetail != null && confidence >= MatchScorer.THRESHOLD_CONFIDENT
        if (pluginProvider != null && nfoTmdbId == null && !tmdbConfident) {
            val query = MatchQuery(
                title = effectiveParsedTitle,
                altTitle = if (!movieNfo?.title.isNullOrBlank()) null else parsed.altTitle,
                year = effectiveParsedYear,
            )
            val fp = MetadataPluginProvider.fileFingerprint(
                sourceId = sourceId,
                itemId = video.itemId,
                sizeBytes = video.sizeBytes,
                modifiedAt = video.modifiedAt,
                etag = video.etag,
                kind = parsed.kind.name,
                normalizedTitle = TitleNormalizer.normalizeForMatch(effectiveParsedTitle),
                year = effectiveParsedYear,
            )
            pluginMatch = metaPluginSession.matchWork(
                provider = pluginProvider,
                query = query,
                kind = TitleKind.MOVIE,
                minMatchThreshold = MatchScorer.THRESHOLD_MATCH,
                minConfidenceToBeat = if (tmdbDetail != null) confidence else 0f,
                fileFingerprint = fp,
                bypassLookupCache = fullRescan,
            )
            if (pluginMatch != null) {
                matchState = MatchState.MATCHED
                confidence = pluginMatch.confidence
                if (matchSource != MatchSource.NFO) {
                    matchSource = MatchSource.PLUGIN
                }
            }
        }

        val titleKey = when {
            pluginMatch != null -> pluginMatch.titleKey
            resolvedTmdbId != null -> TitleKeys.tmdbMovie(resolvedTmdbId)
            else -> TitleKeys.unmatchedMovie(sourceId, video.itemId)
        }

        val file = buildFileEntity(
            sourceId = sourceId,
            folderPath = folder.folderPath,
            video = video,
            parsed = parsed.copy(title = effectiveParsedTitle, year = effectiveParsedYear),
            height = effectiveHeight,
            durationMs = effectiveDuration,
            hdr = effectiveHdr,
            codec = effectiveCodec,
            titleKey = titleKey,
            season = null,
            episode = null,
            episodeEnd = null,
            matchState = matchState,
            matchSource = matchSource,
            confidence = confidence,
            locked = false,
            firstSeenAt = firstSeenAt,
            now = now,
        )
        val detailSnapshot = tmdbDetail
        val titleEntity = when {
            pluginMatch != null -> MetadataPluginProvider.buildMergedTitleEntity(
                titleKey = titleKey,
                kind = TitleKind.MOVIE,
                pluginId = pluginMatch.pluginId,
                pluginName = pluginMatch.pluginName,
                detail = pluginMatch.detail,
                language = pluginProvider?.currentLanguageTag() ?: "",
                nfo = movieNfo,
                sidecarPosterUrl = posterUrl,
                sidecarBackdropUrl = backdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
            detailSnapshot != null -> TmdbProvider.buildMergedTitleEntity(
                titleKey = titleKey,
                detail = detailSnapshot,
                nfo = movieNfo,
                sidecarPosterUrl = posterUrl,
                sidecarBackdropUrl = backdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
            else -> NfoProvider.buildTitleEntity(
                titleKey = titleKey,
                kind = TitleKind.MOVIE,
                nfo = movieNfo,
                fallbackTitle = parsed.title.ifBlank { SidecarMatcher.stemOf(video.fileName) },
                fallbackYear = parsed.year,
                posterUrl = posterUrl,
                backdropUrl = backdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
        }
        val people = when {
            pluginMatch != null -> {
                val list = MetadataPluginProvider.buildPeopleEntities(titleKey, pluginMatch.pluginId, pluginMatch.detail, movieNfo)
                list.takeIf { it.isNotEmpty() }?.let { titleKey to it }
            }
            detailSnapshot != null -> {
                val list = TmdbProvider.buildPeopleEntities(titleKey, detailSnapshot, movieNfo)
                list.takeIf { it.isNotEmpty() }?.let { titleKey to it }
            }
            movieNfo != null && (movieNfo.actors.isNotEmpty() || movieNfo.directors.isNotEmpty()) ->
                titleKey to NfoProvider.buildPeopleEntities(titleKey, movieNfo)
            else -> null
        }

        return PreparedFileWrite(
            file = file,
            previousTitleKey = existing?.titleKey,
            title = titleEntity,
            seasons = emptyList(),
            episodes = emptyList(),
            people = people,
        )
    }

    private suspend fun prepareEpisodeWrite(
        driver: LibrarySourceDriver,
        folder: DiscoveredFolder,
        listing: FolderListing,
        video: DiscoveredVideo,
        parsed: ParsedName,
        existing: LibraryFileEntity?,
        height: Int?,
        durationMs: Long?,
        hdr: String?,
        codec: String?,
        firstSeenAt: Long,
        now: Long,
        fullRescan: Boolean,
        useSidecars: Boolean,
        folderSidecarCache: MutableMap<String, List<SidecarEntry>>,
        tvShowNfoCache: MutableMap<String, CachedNfo>,
        tmdbSession: TmdbSessionCache,
        metaPluginSession: MetadataPluginSessionCache,
    ): PreparedFileWrite {
        val sourceId = driver.sourceId
        val isSeasonSubfolder = folder.name.isNotEmpty() && FileNameParser.parseSeasonFolder(folder.name) != null
        val showFolderPath = if (isSeasonSubfolder) parentFolderOf(folder.folderPath) else folder.folderPath

        val showFolderSidecars = if (useSidecars) {
            getOrLoadFolderSidecars(driver, showFolderPath, listing, folder.folderPath, folderSidecarCache, sourceId)
        } else {
            emptyList()
        }
        val showSidecars = if (useSidecars) SidecarMatcher.findShowSidecars(showFolderSidecars) else ShowSidecars()
        val tvShowNfo = if (useSidecars && showSidecars.tvshowNfo != null) {
            tvShowNfoCache.getOrPut(showFolderPath) {
                CachedNfo(readAndParseNfo(driver, showSidecars.tvshowNfo.path))
            }.data
        } else {
            null
        }

        val epSidecars = if (useSidecars) {
            SidecarMatcher.findEpisodeSidecars(video.fileName, listing.sidecars)
        } else {
            EpisodeSidecars()
        }
        val epNfo = if (useSidecars && epSidecars.nfo != null) {
            readAndParseNfo(driver, epSidecars.nfo.path)
        } else {
            null
        }

        val seasonNum = epNfo?.season ?: parsed.season ?: 1
        val episodeNum = epNfo?.episode ?: parsed.episode
        val nfoShowTmdbId = tvShowNfo?.tmdbId?.takeIf { it.isNotBlank() }
        val nfoShowImdbId = tvShowNfo?.imdbId?.takeIf { it.isNotBlank() }
        val hasShowNfoData = tvShowNfo?.hasAnyData() == true
        val showFallbackTitle = tvShowNfo?.title?.takeIf { it.isNotBlank() }
            ?: parsed.title.ifBlank { showFolderPath.trimEnd('/').substringAfterLast('/') }
        val activeProvider = tmdbProvider?.takeIf { it.client.config.effectiveApiKey().isNotEmpty() }

        var resolvedShowTmdbId: String? = nfoShowTmdbId
        var matchState = if (resolvedShowTmdbId != null) MatchState.MATCHED else MatchState.PENDING
        var matchSource = if (hasShowNfoData || epNfo?.hasAnyData() == true) MatchSource.NFO else MatchSource.NONE
        var confidence = if (resolvedShowTmdbId != null || nfoShowImdbId != null) MatchScorer.CONFIDENCE_EXACT_ID else 0f
        var tvDetail: TmdbWorkDetail? = null
        var seasonDetail: TmdbSeasonDetail? = null

        if (activeProvider != null) {
            var unavailable = false
            if (resolvedShowTmdbId == null && nfoShowImdbId != null) {
                awaitActiveGate(sourceId)
                when (val found = tmdbSession.findByImdb(activeProvider, nfoShowImdbId, TitleKind.SERIES)) {
                    is TmdbLookupOutcome.Found -> {
                        resolvedShowTmdbId = found.value.second
                        matchState = MatchState.MATCHED
                        confidence = MatchScorer.CONFIDENCE_EXACT_ID
                        if (matchSource == MatchSource.NONE) matchSource = MatchSource.NFO
                    }
                    TmdbLookupOutcome.NotFound -> Unit
                    TmdbLookupOutcome.Unavailable -> unavailable = true
                }
            }
            if (resolvedShowTmdbId == null && !unavailable) {
                awaitActiveGate(sourceId)
                val query = MatchQuery(
                    title = showFallbackTitle,
                    altTitle = if (!tvShowNfo?.title.isNullOrBlank()) null else parsed.altTitle,
                    year = tvShowNfo?.year ?: parsed.year,
                )
                when (val match = tmdbSession.matchWork(activeProvider, query, TitleKind.SERIES, MatchScorer.THRESHOLD_MATCH)) {
                    is TmdbLookupOutcome.Found -> {
                        resolvedShowTmdbId = match.value.tmdbId
                        matchState = MatchState.MATCHED
                        confidence = match.value.confidence
                        if (matchSource == MatchSource.NONE) matchSource = MatchSource.TMDB
                    }
                    TmdbLookupOutcome.NotFound -> {
                        matchState = MatchState.UNMATCHED
                        confidence = 0f
                    }
                    TmdbLookupOutcome.Unavailable -> {
                        matchState = MatchState.PENDING
                    }
                }
            }
            val showId = resolvedShowTmdbId
            if (showId != null) {
                awaitActiveGate(sourceId)
                when (val detailOut = tmdbSession.getDetail(activeProvider, TitleKind.SERIES, showId)) {
                    is TmdbLookupOutcome.Found -> {
                        tvDetail = detailOut.value
                        awaitActiveGate(sourceId)
                        seasonDetail = (tmdbSession.getSeason(activeProvider, showId, seasonNum) as? TmdbLookupOutcome.Found)?.value
                    }
                    TmdbLookupOutcome.NotFound -> {
                        if (nfoShowTmdbId == null) {
                            resolvedShowTmdbId = null
                            matchState = MatchState.UNMATCHED
                            confidence = 0f
                        }
                    }
                    TmdbLookupOutcome.Unavailable -> {
                        if (nfoShowTmdbId == null) {
                            resolvedShowTmdbId = null
                            matchState = MatchState.PENDING
                            confidence = 0f
                        }
                    }
                }
            }
        }

        // Order: NFO -> TMDB -> Metadata plugins (only when NFO has no TMDB ID AND TMDB didn't match with >= 0.85) -> Filename
        val pluginProvider = metadataPluginProvider
        var pluginMatch: MetadataPluginMatchResult? = null
        val tmdbConfident = resolvedShowTmdbId != null && tvDetail != null && confidence >= MatchScorer.THRESHOLD_CONFIDENT
        if (pluginProvider != null && nfoShowTmdbId == null && !tmdbConfident) {
            val query = MatchQuery(
                title = showFallbackTitle,
                altTitle = if (!tvShowNfo?.title.isNullOrBlank()) null else parsed.altTitle,
                year = tvShowNfo?.year ?: parsed.year,
            )
            val fp = MetadataPluginProvider.fileFingerprint(
                sourceId = sourceId,
                itemId = video.itemId,
                sizeBytes = video.sizeBytes,
                modifiedAt = video.modifiedAt,
                etag = video.etag,
                kind = parsed.kind.name,
                normalizedTitle = TitleNormalizer.normalizeForMatch(showFallbackTitle),
                year = tvShowNfo?.year ?: parsed.year,
            )
            pluginMatch = metaPluginSession.matchWork(
                provider = pluginProvider,
                query = query,
                kind = TitleKind.SERIES,
                minMatchThreshold = MatchScorer.THRESHOLD_MATCH,
                minConfidenceToBeat = if (tvDetail != null) confidence else 0f,
                fileFingerprint = fp,
                bypassLookupCache = fullRescan,
            )
            if (pluginMatch != null) {
                matchState = MatchState.MATCHED
                confidence = pluginMatch.confidence
                if (matchSource != MatchSource.NFO) {
                    matchSource = MatchSource.PLUGIN
                }
            }
        }

        val titleKey = when {
            pluginMatch != null -> pluginMatch.titleKey
            resolvedShowTmdbId != null -> TitleKeys.tmdbTv(resolvedShowTmdbId)
            else -> TitleKeys.unmatchedSeries(sourceId, showFolderPath, showFallbackTitle)
        }

        val showPosterUrl = showSidecars.poster?.let { SidecarArtLocator.encode(sourceId, it) }
        val showBackdropUrl = showSidecars.backdrop?.let { SidecarArtLocator.encode(sourceId, it) }
        val seasonPosterEntry = (if (isSeasonSubfolder) SidecarMatcher.findSeasonFolderPoster(listing.sidecars) else null)
            ?: showSidecars.seasonPosters[seasonNum]
        val seasonPosterUrl = seasonPosterEntry?.let { SidecarArtLocator.encode(sourceId, it) }
        val epStillUrl = epSidecars.thumb?.let { SidecarArtLocator.encode(sourceId, it) }

        val file = buildFileEntity(
            sourceId = sourceId,
            folderPath = folder.folderPath,
            video = video,
            parsed = parsed.copy(title = showFallbackTitle, year = tvShowNfo?.year ?: parsed.year),
            height = height,
            durationMs = durationMs,
            hdr = hdr,
            codec = codec,
            titleKey = titleKey,
            season = seasonNum,
            episode = episodeNum,
            episodeEnd = parsed.episodeEnd,
            matchState = matchState,
            matchSource = matchSource,
            confidence = confidence,
            locked = false,
            firstSeenAt = firstSeenAt,
            now = now,
        )
        val detailSnapshot = tvDetail
        val titleEntity = when {
            pluginMatch != null -> MetadataPluginProvider.buildMergedTitleEntity(
                titleKey = titleKey,
                kind = TitleKind.SERIES,
                pluginId = pluginMatch.pluginId,
                pluginName = pluginMatch.pluginName,
                detail = pluginMatch.detail,
                language = pluginProvider?.currentLanguageTag() ?: "",
                nfo = tvShowNfo,
                sidecarPosterUrl = showPosterUrl,
                sidecarBackdropUrl = showBackdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
            detailSnapshot != null -> TmdbProvider.buildMergedTitleEntity(
                titleKey = titleKey,
                detail = detailSnapshot,
                nfo = tvShowNfo,
                sidecarPosterUrl = showPosterUrl,
                sidecarBackdropUrl = showBackdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
            else -> NfoProvider.buildTitleEntity(
                titleKey = titleKey,
                kind = TitleKind.SERIES,
                nfo = tvShowNfo,
                fallbackTitle = showFallbackTitle,
                fallbackYear = parsed.year,
                posterUrl = showPosterUrl,
                backdropUrl = showBackdropUrl,
                fileAddedAt = firstSeenAt,
                nowMs = now,
                existing = null,
            )
        }

        val seasons = when {
            pluginMatch != null -> {
                val sidecarSeasonMap = HashMap<Int, String>()
                for ((sn, entry) in showSidecars.seasonPosters) {
                    sidecarSeasonMap[sn] = SidecarArtLocator.encode(sourceId, entry)
                }
                if (seasonPosterUrl != null) {
                    sidecarSeasonMap[seasonNum] = seasonPosterUrl
                }
                val built = MetadataPluginProvider.buildSeasonEntities(
                    titleKey = titleKey,
                    pluginId = pluginMatch.pluginId,
                    detail = pluginMatch.detail,
                    sidecarSeasonPosters = sidecarSeasonMap,
                ).toMutableList()
                if (seasonPosterUrl != null && built.none { it.season == seasonNum }) {
                    built += TitleSeasonEntity(titleKey = titleKey, season = seasonNum, posterUrl = seasonPosterUrl)
                }
                built
            }
            detailSnapshot != null -> {
                val sidecarSeasonMap = HashMap<Int, String>()
                for ((sn, entry) in showSidecars.seasonPosters) {
                    sidecarSeasonMap[sn] = SidecarArtLocator.encode(sourceId, entry)
                }
                if (seasonPosterUrl != null) {
                    sidecarSeasonMap[seasonNum] = seasonPosterUrl
                }
                val built = TmdbProvider.buildSeasonEntities(titleKey, detailSnapshot, sidecarSeasonMap).toMutableList()
                if (seasonPosterUrl != null && built.none { it.season == seasonNum }) {
                    built += TitleSeasonEntity(titleKey = titleKey, season = seasonNum, posterUrl = seasonPosterUrl)
                }
                built
            }
            else -> listOfNotNull(
                seasonPosterUrl?.let { TitleSeasonEntity(titleKey = titleKey, season = seasonNum, posterUrl = it) },
            )
        }

        val episodes = ArrayList<TitleEpisodeEntity>()
        if (pluginMatch != null) {
            val matchedSeason = pluginMatch.detail.seasons.firstOrNull { it.season == seasonNum }
            val matchedPluginEp = if (matchedSeason != null && episodeNum != null) {
                matchedSeason.episodes.firstOrNull { it.episode == episodeNum }
            } else {
                null
            }
            if (matchedSeason != null && metaPluginSession.seededSeasons.add(titleKey to seasonNum)) {
                for (ep in matchedSeason.episodes) {
                    if (episodeNum != null && ep.episode == episodeNum) continue
                    MetadataPluginProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        pluginId = pluginMatch.pluginId,
                        season = seasonNum,
                        episode = ep.episode,
                        pluginEpisode = ep,
                        epNfo = null,
                        sidecarStillUrl = null,
                    )?.let { episodes += it }
                }
            }
            if (episodeNum != null) {
                val builtEp = if (matchedPluginEp != null) {
                    MetadataPluginProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        pluginId = pluginMatch.pluginId,
                        season = seasonNum,
                        episode = episodeNum,
                        pluginEpisode = matchedPluginEp,
                        epNfo = epNfo,
                        sidecarStillUrl = epStillUrl,
                    )
                } else {
                    NfoProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = seasonNum,
                        episode = episodeNum,
                        nfo = epNfo,
                        stillUrl = epStillUrl,
                        existing = null,
                    )
                }
                if (builtEp != null) {
                    episodes += builtEp
                }
            }
        } else {
            val sDetail = seasonDetail
            val matchedTmdbEp = if (sDetail != null && episodeNum != null) {
                sDetail.episodes.firstOrNull { it.episode == episodeNum }
            } else {
                null
            }
            // Seed all other episodes in this season once per scan so per-episode NFO/thumbs on sibling
            // files are never overwritten by generic TMDB episode rows.
            val showIdForSeed = resolvedShowTmdbId
            if (sDetail != null && showIdForSeed != null && tmdbSession.seededSeasons.add(showIdForSeed to seasonNum)) {
                for (ep in sDetail.episodes) {
                    if (episodeNum != null && ep.episode == episodeNum) continue
                    TmdbProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = ep.season,
                        episode = ep.episode,
                        tmdbEpisode = ep,
                        epNfo = null,
                        sidecarStillUrl = null,
                    )?.let { episodes += it }
                }
            }
            if (episodeNum != null) {
                val builtEp = if (matchedTmdbEp != null) {
                    TmdbProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = seasonNum,
                        episode = episodeNum,
                        tmdbEpisode = matchedTmdbEp,
                        epNfo = epNfo,
                        sidecarStillUrl = epStillUrl,
                    )
                } else {
                    NfoProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = seasonNum,
                        episode = episodeNum,
                        nfo = epNfo,
                        stillUrl = epStillUrl,
                        existing = null,
                    )
                }
                if (builtEp != null) {
                    episodes += builtEp
                }
            }
        }

        val people = when {
            pluginMatch != null -> {
                val list = MetadataPluginProvider.buildPeopleEntities(titleKey, pluginMatch.pluginId, pluginMatch.detail, tvShowNfo)
                list.takeIf { it.isNotEmpty() }?.let { titleKey to it }
            }
            detailSnapshot != null -> {
                val list = TmdbProvider.buildPeopleEntities(titleKey, detailSnapshot, tvShowNfo)
                list.takeIf { it.isNotEmpty() }?.let { titleKey to it }
            }
            tvShowNfo != null && (tvShowNfo.actors.isNotEmpty() || tvShowNfo.directors.isNotEmpty()) ->
                titleKey to NfoProvider.buildPeopleEntities(titleKey, tvShowNfo)
            else -> null
        }

        return PreparedFileWrite(
            file = file,
            previousTitleKey = existing?.titleKey,
            title = titleEntity,
            seasons = seasons,
            episodes = episodes,
            people = people,
        )
    }

    private suspend fun refreshLockedMetadata(
        driver: LibrarySourceDriver,
        folder: DiscoveredFolder,
        listing: FolderListing,
        video: DiscoveredVideo,
        parsed: ParsedName,
        updatedFile: LibraryFileEntity,
        now: Long,
        folderVideoCount: Int,
        allowFolderArt: Boolean,
        folderSidecarCache: MutableMap<String, List<SidecarEntry>>,
        tvShowNfoCache: MutableMap<String, CachedNfo>,
    ): PreparedFileWrite {
        val titleKey = updatedFile.titleKey ?: return PreparedFileWrite(updatedFile, null, null)
        val sourceId = driver.sourceId
        val isSeries = updatedFile.season != null || updatedFile.episode != null || titleKey.contains(":tv:")

        if (isSeries) {
            val isSeasonSubfolder = folder.name.isNotEmpty() && FileNameParser.parseSeasonFolder(folder.name) != null
            val showFolderPath = if (isSeasonSubfolder) parentFolderOf(folder.folderPath) else folder.folderPath
            val showFolderSidecars = getOrLoadFolderSidecars(driver, showFolderPath, listing, folder.folderPath, folderSidecarCache, sourceId)
            val showSidecars = SidecarMatcher.findShowSidecars(showFolderSidecars)
            val tvShowNfo = showSidecars.tvshowNfo?.let {
                tvShowNfoCache.getOrPut(showFolderPath) { CachedNfo(readAndParseNfo(driver, it.path)) }.data
            }
            val epSidecars = SidecarMatcher.findEpisodeSidecars(video.fileName, listing.sidecars)
            val epNfo = epSidecars.nfo?.let { readAndParseNfo(driver, it.path) }

            val seasonNum = updatedFile.season
            val epNum = updatedFile.episode
            val seasonPoster = (if (isSeasonSubfolder) SidecarMatcher.findSeasonFolderPoster(listing.sidecars) else null)
                ?: seasonNum?.let { showSidecars.seasonPosters[it] }
            val title = if (tvShowNfo != null || showSidecars.poster != null || showSidecars.backdrop != null) {
                NfoProvider.buildTitleEntity(
                    titleKey = titleKey,
                    kind = TitleKind.SERIES,
                    nfo = tvShowNfo,
                    fallbackTitle = parsed.title,
                    fallbackYear = parsed.year,
                    posterUrl = showSidecars.poster?.let { SidecarArtLocator.encode(sourceId, it) },
                    backdropUrl = showSidecars.backdrop?.let { SidecarArtLocator.encode(sourceId, it) },
                    fileAddedAt = updatedFile.firstSeenAt,
                    nowMs = now,
                    existing = null,
                )
            } else {
                null
            }
            val seasonEntity = if (seasonNum != null && seasonPoster != null) {
                TitleSeasonEntity(titleKey, seasonNum, posterUrl = SidecarArtLocator.encode(sourceId, seasonPoster))
            } else {
                null
            }
            val epEntity = if (seasonNum != null && epNum != null) {
                NfoProvider.buildEpisodeEntity(
                    titleKey = titleKey,
                    season = seasonNum,
                    episode = epNum,
                    nfo = epNfo,
                    stillUrl = epSidecars.thumb?.let { SidecarArtLocator.encode(sourceId, it) },
                    existing = null,
                )
            } else {
                null
            }
            val people = tvShowNfo?.takeIf { it.actors.isNotEmpty() || it.directors.isNotEmpty() }
                ?.let { titleKey to NfoProvider.buildPeopleEntities(titleKey, it) }
            return PreparedFileWrite(
                file = updatedFile,
                previousTitleKey = null,
                title = title,
                seasons = listOfNotNull(seasonEntity),
                episodes = listOfNotNull(epEntity),
                people = people,
            )
        } else {
            val movieSidecars = SidecarMatcher.findMovieSidecars(
                videoFileName = video.fileName,
                siblings = listing.sidecars,
                videoCountInFolder = folderVideoCount,
                allowFolderArt = allowFolderArt,
            )
            val movieNfo = movieSidecars.nfo?.let { readAndParseNfo(driver, it.path) }
            val title = if (movieNfo != null || movieSidecars.poster != null || movieSidecars.backdrop != null) {
                NfoProvider.buildTitleEntity(
                    titleKey = titleKey,
                    kind = TitleKind.MOVIE,
                    nfo = movieNfo,
                    fallbackTitle = parsed.title,
                    fallbackYear = parsed.year,
                    posterUrl = movieSidecars.poster?.let { SidecarArtLocator.encode(sourceId, it) },
                    backdropUrl = movieSidecars.backdrop?.let { SidecarArtLocator.encode(sourceId, it) },
                    fileAddedAt = updatedFile.firstSeenAt,
                    nowMs = now,
                    existing = null,
                )
            } else {
                null
            }
            val people = movieNfo?.takeIf { it.actors.isNotEmpty() || it.directors.isNotEmpty() }
                ?.let { titleKey to NfoProvider.buildPeopleEntities(titleKey, it) }
            return PreparedFileWrite(
                file = updatedFile,
                previousTitleKey = null,
                title = title,
                seasons = emptyList(),
                episodes = emptyList(),
                people = people,
            )
        }
    }

    private suspend fun commitFolderChunk(
        sourceId: String,
        pendingWrites: List<PreparedFileWrite>,
        restoredIds: List<String>,
        now: Long,
        fileDao: LibraryFileDao,
        titleDao: TitleDao,
        prefsDao: TitlePrefsDao,
    ) {
        database.withTransaction {
            // Always re-read latest row inside the transaction: if either the snapshot or latest
            // row is locked, or the row's mapping (`titleKey`, `matchSource`, `locked`, `season`,
            // `episode`) changed mid-scan (e.g. user clicked Undo or Fix Match while the scan was
            // in flight), preserve latest's mapping and update ONLY file-fact metadata fields.
            val guardedWrites = pendingWrites.map { w ->
                val latest = fileDao.get(w.file.sourceId, w.file.itemId)
                val snap = w.existingSnapshot
                val mappingChangedConcurrently = latest != null && snap != null && (
                    latest.locked != snap.locked ||
                        latest.titleKey != snap.titleKey ||
                        latest.matchSource != snap.matchSource ||
                        latest.season != snap.season ||
                        latest.episode != snap.episode ||
                        latest.episodeEnd != snap.episodeEnd
                    )
                val mustPreserveLatestMapping = latest != null && (
                    w.file.locked ||
                        latest.locked ||
                        (snap == null && (latest.locked || latest.titleKey != null)) ||
                        mappingChangedConcurrently
                    )
                if (latest != null && mustPreserveLatestMapping) {
                    val preserved = latest.copy(
                        folderPath = w.file.folderPath,
                        fileName = w.file.fileName,
                        sizeBytes = w.file.sizeBytes,
                        modifiedAt = w.file.modifiedAt,
                        etag = w.file.etag,
                        durationMs = w.file.durationMs ?: latest.durationMs,
                        height = w.file.height ?: latest.height,
                        hdr = w.file.hdr ?: latest.hdr,
                        codec = w.file.codec ?: latest.codec,
                        parsedTitle = w.file.parsedTitle,
                        parsedAltTitle = w.file.parsedAltTitle,
                        parsedYear = w.file.parsedYear,
                        guessKind = w.file.guessKind,
                        edition = w.file.edition,
                        part = w.file.part,
                        lastSeenAt = w.file.lastSeenAt,
                        missingSince = null,
                    )
                    if (w.file.locked && latest.locked && !mappingChangedConcurrently) {
                        w.copy(file = preserved, previousTitleKey = null)
                    } else {
                        PreparedFileWrite(file = preserved, previousTitleKey = null, title = null)
                    }
                } else {
                    w
                }
            }
            writePreparedBatchInTransaction(
                sourceId = sourceId,
                pendingWrites = guardedWrites,
                restoredIds = restoredIds,
                now = now,
                fileDao = fileDao,
                titleDao = titleDao,
                prefsDao = prefsDao,
            )
        }
    }

    private suspend fun writePreparedBatchInTransaction(
        sourceId: String,
        pendingWrites: List<PreparedFileWrite>,
        restoredIds: List<String>,
        now: Long,
        fileDao: LibraryFileDao,
        titleDao: TitleDao,
        prefsDao: TitlePrefsDao,
    ) {
        for (itemId in restoredIds) {
            fileDao.clearMissing(sourceId, itemId, now)
        }
        if (pendingWrites.isEmpty()) return

        // Merge titles in-memory within the batch against existing DB rows so multiple files
        // for the same work preserve min(addedAt), max(lastAddedAt), and non-null fields.
        // P7 R1 #1: plugin-supplied metadata only fills missing fields on existing NFO/TMDB rows
        // and never overwrites authoritative title/season/episode/people data.
        val mergedTitles = LinkedHashMap<String, TitleEntity>()
        val mergedSeasons = LinkedHashMap<Pair<String, Int>, TitleSeasonEntity>()
        val mergedEpisodes = LinkedHashMap<Triple<String, Int, Int>, TitleEpisodeEntity>()
        val existingSeasonsByTitle = HashMap<String, Map<Int, TitleSeasonEntity>>()
        val existingEpisodesByTitle = HashMap<String, Map<Pair<Int, Int>, TitleEpisodeEntity>>()
        // Value = Pair(peopleList, isPluginOnly)
        val peopleByTitle = LinkedHashMap<String, Pair<List<TitlePersonEntity>, Boolean>>()

        for (w in pendingWrites) {
            val isPluginWrite = w.file.matchSource == MatchSource.PLUGIN.name
            val incomingTitle = w.title
            if (incomingTitle != null) {
                val prev = mergedTitles[incomingTitle.titleKey] ?: titleDao.get(incomingTitle.titleKey)
                mergedTitles[incomingTitle.titleKey] = mergeTitleEntities(prev, incomingTitle)
            }
            for (incomingSeason in w.seasons) {
                val key = incomingSeason.titleKey to incomingSeason.season
                val prev = mergedSeasons[key] ?: if (isPluginWrite) {
                    existingSeasonsByTitle
                        .getOrPut(incomingSeason.titleKey) {
                            titleDao.listSeasons(incomingSeason.titleKey).associateBy { it.season }
                        }[incomingSeason.season]
                } else {
                    null
                }
                mergedSeasons[key] = if (prev == null) {
                    incomingSeason
                } else if (isPluginWrite) {
                    val mergedPoster = when {
                        SidecarArtLocator.isSidecarUrl(incomingSeason.posterUrl) -> incomingSeason.posterUrl
                        SidecarArtLocator.isSidecarUrl(prev.posterUrl) -> prev.posterUrl
                        else -> prev.posterUrl ?: incomingSeason.posterUrl
                    }
                    prev.copy(
                        name = prev.name?.takeIf { it.isNotBlank() } ?: incomingSeason.name,
                        posterUrl = mergedPoster,
                        episodeCount = prev.episodeCount ?: incomingSeason.episodeCount,
                    )
                } else {
                    val mergedPoster = when {
                        SidecarArtLocator.isSidecarUrl(incomingSeason.posterUrl) -> incomingSeason.posterUrl
                        SidecarArtLocator.isSidecarUrl(prev.posterUrl) -> prev.posterUrl
                        else -> incomingSeason.posterUrl ?: prev.posterUrl
                    }
                    prev.copy(
                        name = incomingSeason.name ?: prev.name,
                        posterUrl = mergedPoster,
                        episodeCount = incomingSeason.episodeCount ?: prev.episodeCount,
                    )
                }
            }
            for (incomingEp in w.episodes) {
                val key = Triple(incomingEp.titleKey, incomingEp.season, incomingEp.episode)
                val prev = mergedEpisodes[key] ?: if (isPluginWrite) {
                    existingEpisodesByTitle
                        .getOrPut(incomingEp.titleKey) {
                            titleDao.listEpisodes(incomingEp.titleKey).associateBy { it.season to it.episode }
                        }[incomingEp.season to incomingEp.episode]
                } else {
                    null
                }
                mergedEpisodes[key] = if (prev == null) {
                    incomingEp
                } else if (isPluginWrite) {
                    val mergedStill = when {
                        SidecarArtLocator.isSidecarUrl(incomingEp.stillUrl) -> incomingEp.stillUrl
                        SidecarArtLocator.isSidecarUrl(prev.stillUrl) -> prev.stillUrl
                        else -> prev.stillUrl ?: incomingEp.stillUrl
                    }
                    prev.copy(
                        name = prev.name?.takeIf { it.isNotBlank() } ?: incomingEp.name,
                        overview = prev.overview?.takeIf { it.isNotBlank() } ?: incomingEp.overview,
                        stillUrl = mergedStill,
                        airDate = prev.airDate?.takeIf { it.isNotBlank() } ?: incomingEp.airDate,
                        runtimeMin = prev.runtimeMin ?: incomingEp.runtimeMin,
                    )
                } else {
                    val mergedStill = when {
                        SidecarArtLocator.isSidecarUrl(incomingEp.stillUrl) -> incomingEp.stillUrl
                        SidecarArtLocator.isSidecarUrl(prev.stillUrl) -> prev.stillUrl
                        else -> incomingEp.stillUrl ?: prev.stillUrl
                    }
                    prev.copy(
                        name = incomingEp.name ?: prev.name,
                        overview = incomingEp.overview ?: prev.overview,
                        stillUrl = mergedStill,
                        airDate = incomingEp.airDate ?: prev.airDate,
                        runtimeMin = incomingEp.runtimeMin ?: prev.runtimeMin,
                    )
                }
            }
            w.people?.let { (tk, list) ->
                val prevEntry = peopleByTitle[tk]
                if (!isPluginWrite) {
                    peopleByTitle[tk] = list to false
                } else if (prevEntry == null) {
                    peopleByTitle[tk] = list to true
                }
            }

            val oldKey = w.previousTitleKey
            val newKey = w.file.titleKey
            if (oldKey != null && newKey != null && oldKey != newKey) {
                prefsDao.mergeOnTitleKeyChange(oldKey, newKey)
            }
        }

        fileDao.upsertAll(pendingWrites.map { it.file })
        if (mergedTitles.isNotEmpty()) {
            titleDao.upsertAll(mergedTitles.values.toList())
        }
        if (mergedSeasons.isNotEmpty()) {
            titleDao.upsertSeasons(mergedSeasons.values.toList())
        }
        if (mergedEpisodes.isNotEmpty()) {
            titleDao.upsertEpisodes(mergedEpisodes.values.toList())
        }
        for ((tk, entry) in peopleByTitle) {
            val (list, isPluginOnly) = entry
            if (!isPluginOnly || titleDao.listPeople(tk).isEmpty()) {
                titleDao.replacePeople(tk, list)
            }
        }
    }

    private fun mergeTitleEntities(existing: TitleEntity?, incoming: TitleEntity): TitleEntity {
        if (existing == null) return incoming
        val incomingIsNfo = incoming.provider == NfoProvider.PROVIDER_NFO
        val incomingIsPlugin = MetadataPluginProvider.isPluginProvider(incoming.provider)
        val existingIsNfo = existing.provider == NfoProvider.PROVIDER_NFO
        val existingIsTmdb = existing.provider == TmdbProvider.PROVIDER_TMDB
        val existingIsAuthoritative = existingIsNfo || existingIsTmdb
        val existingIsRich = existing.provider != NfoProvider.PROVIDER_FILENAME

        // P7 R1 #1: in scanner merge, a metadata plugin matching an existing NFO/TMDB title
        // (via ids.tmdb) may ONLY backfill missing fields — never overwrite existing NFO/TMDB data.
        if (incomingIsPlugin && existingIsAuthoritative) {
            val mergedPoster = when {
                SidecarArtLocator.isSidecarUrl(incoming.posterUrl) -> incoming.posterUrl
                SidecarArtLocator.isSidecarUrl(existing.posterUrl) -> existing.posterUrl
                else -> existing.posterUrl ?: incoming.posterUrl
            }
            val mergedBackdrop = when {
                SidecarArtLocator.isSidecarUrl(incoming.backdropUrl) -> incoming.backdropUrl
                SidecarArtLocator.isSidecarUrl(existing.backdropUrl) -> existing.backdropUrl
                else -> existing.backdropUrl ?: incoming.backdropUrl
            }
            return TitleEntity(
                titleKey = existing.titleKey,
                kind = existing.kind,
                tmdbId = existing.tmdbId ?: incoming.tmdbId,
                imdbId = existing.imdbId ?: incoming.imdbId,
                title = existing.title.ifBlank { incoming.title },
                originalTitle = existing.originalTitle?.takeIf { it.isNotBlank() } ?: incoming.originalTitle,
                year = existing.year ?: incoming.year,
                overview = existing.overview?.takeIf { it.isNotBlank() } ?: incoming.overview,
                rating = existing.rating ?: incoming.rating,
                voteCount = existing.voteCount ?: incoming.voteCount,
                runtimeMin = existing.runtimeMin ?: incoming.runtimeMin,
                genres = if (existing.genres != "[]" && existing.genres.isNotBlank()) existing.genres else incoming.genres,
                posterUrl = mergedPoster,
                backdropUrl = mergedBackdrop,
                status = existing.status ?: incoming.status,
                seasonCount = existing.seasonCount ?: incoming.seasonCount,
                language = existing.language.ifBlank { incoming.language },
                provider = existing.provider,
                fetchedAt = existing.fetchedAt,
                addedAt = minOf(existing.addedAt, incoming.addedAt),
                lastAddedAt = maxOf(existing.lastAddedAt, incoming.lastAddedAt),
            )
        }

        val incomingIsTmdbRefresh = incoming.provider != NfoProvider.PROVIDER_FILENAME &&
            incoming.provider == existing.provider &&
            incoming.fetchedAt >= existing.fetchedAt

        val mergedPoster = when {
            SidecarArtLocator.isSidecarUrl(incoming.posterUrl) -> incoming.posterUrl
            SidecarArtLocator.isSidecarUrl(existing.posterUrl) -> existing.posterUrl
            incomingIsNfo || incomingIsTmdbRefresh -> incoming.posterUrl ?: existing.posterUrl
            else -> existing.posterUrl ?: incoming.posterUrl
        }
        val mergedBackdrop = when {
            SidecarArtLocator.isSidecarUrl(incoming.backdropUrl) -> incoming.backdropUrl
            SidecarArtLocator.isSidecarUrl(existing.backdropUrl) -> existing.backdropUrl
            incomingIsNfo || incomingIsTmdbRefresh -> incoming.backdropUrl ?: existing.backdropUrl
            else -> existing.backdropUrl ?: incoming.backdropUrl
        }
        return TitleEntity(
            titleKey = incoming.titleKey,
            kind = incoming.kind,
            tmdbId = incoming.tmdbId ?: existing.tmdbId,
            imdbId = incoming.imdbId ?: existing.imdbId,
            title = when {
                incomingIsNfo && incoming.title.isNotBlank() -> incoming.title
                existingIsNfo && existing.title.isNotBlank() -> existing.title
                incomingIsTmdbRefresh && incoming.title.isNotBlank() -> incoming.title
                existingIsRich && existing.title.isNotBlank() -> existing.title
                else -> incoming.title.ifBlank { existing.title }
            },
            originalTitle = when {
                existingIsNfo && !incomingIsNfo -> existing.originalTitle ?: incoming.originalTitle
                else -> incoming.originalTitle ?: existing.originalTitle
            },
            year = when {
                existingIsNfo && !incomingIsNfo -> existing.year ?: incoming.year
                else -> incoming.year ?: existing.year
            },
            overview = when {
                existingIsNfo && !incomingIsNfo -> existing.overview?.takeIf { it.isNotBlank() } ?: incoming.overview
                else -> incoming.overview?.takeIf { it.isNotBlank() } ?: existing.overview
            },
            rating = when {
                existingIsNfo && !incomingIsNfo -> existing.rating ?: incoming.rating
                else -> incoming.rating ?: existing.rating
            },
            voteCount = when {
                existingIsNfo && !incomingIsNfo -> existing.voteCount ?: incoming.voteCount
                else -> incoming.voteCount ?: existing.voteCount
            },
            runtimeMin = when {
                existingIsNfo && !incomingIsNfo -> existing.runtimeMin ?: incoming.runtimeMin
                else -> incoming.runtimeMin ?: existing.runtimeMin
            },
            genres = when {
                existingIsNfo && !incomingIsNfo && existing.genres != "[]" -> existing.genres
                incoming.genres != "[]" -> incoming.genres
                else -> existing.genres
            },
            posterUrl = mergedPoster,
            backdropUrl = mergedBackdrop,
            status = incoming.status ?: existing.status,
            seasonCount = incoming.seasonCount ?: existing.seasonCount,
            language = incoming.language.ifBlank { existing.language },
            provider = when {
                incomingIsNfo || existingIsNfo -> NfoProvider.PROVIDER_NFO
                incoming.provider == TmdbProvider.PROVIDER_TMDB -> TmdbProvider.PROVIDER_TMDB
                existingIsRich -> existing.provider
                else -> incoming.provider
            },
            fetchedAt = maxOf(existing.fetchedAt, incoming.fetchedAt),
            addedAt = minOf(existing.addedAt, incoming.addedAt),
            lastAddedAt = maxOf(existing.lastAddedAt, incoming.lastAddedAt),
        )
    }

    private suspend fun getOrLoadFolderSidecars(
        driver: LibrarySourceDriver,
        targetFolderPath: String,
        currentListing: FolderListing,
        currentFolderPath: String,
        cache: MutableMap<String, List<SidecarEntry>>,
        sourceId: String,
    ): List<SidecarEntry> {
        if (targetFolderPath == currentFolderPath) return currentListing.sidecars
        cache[targetFolderPath]?.let { return it }
        awaitActiveGate(sourceId)
        val fetched = filterShowLevelSidecars(driver.listSidecarsInFolder(targetFolderPath).orEmpty())
        cache[targetFolderPath] = fetched
        return fetched
    }

    private suspend fun readAndParseNfo(driver: LibrarySourceDriver, path: String): NfoData? {
        val sourceId = driver.sourceId
        awaitActiveGate(sourceId)
        var bytes = driver.readSidecarBytes(path, NfoParser.MAX_NFO_BYTES)
        if (bytes == null && playbackActiveFlow.value && coroutineContext.isActive) {
            awaitActiveGate(sourceId)
            bytes = driver.readSidecarBytes(path, NfoParser.MAX_NFO_BYTES)
        }
        val data = bytes ?: return null
        return withContext(computeDispatcher) {
            NfoParser.parse(data, NfoParser.MAX_NFO_BYTES)
        }
    }

    /**
     * Retains only show-level sidecars (`tvshow.nfo`, `poster`/`folder`/`cover`,
     * `fanart`/`backdrop`, `season*-poster`) so parent folder caches stay tiny even on 20k libraries.
     */
    private fun filterShowLevelSidecars(sidecars: List<SidecarEntry>): List<SidecarEntry> {
        if (sidecars.isEmpty()) return emptyList()
        return sidecars.filter { entry ->
            val lower = entry.name.lowercase(Locale.ROOT)
            if (lower == "tvshow.nfo") return@filter true
            if (!SidecarMatcher.isImageFile(lower)) return@filter false
            val stem = SidecarMatcher.stemOf(lower)
            stem == "poster" || stem == "folder" || stem == "cover" ||
                stem == "fanart" || stem == "backdrop" ||
                (stem.startsWith("season") && stem.endsWith("-poster"))
        }
    }

    private fun computeSidecarDigest(
        useSidecars: Boolean,
        folderSidecars: List<SidecarEntry>,
        parentShowSidecars: List<SidecarEntry>,
    ): String {
        if (!useSidecars) return "disabled"
        if (folderSidecars.isEmpty() && parentShowSidecars.isEmpty()) return "empty"
        val sb = StringBuilder(256)
        for (s in folderSidecars.sortedBy { it.name.lowercase(Locale.ROOT) }) {
            sb.append(s.name.lowercase(Locale.ROOT)).append('|')
                .append(s.sizeBytes).append('|')
                .append(s.modifiedAt).append('|')
                .append(s.etag.orEmpty()).append('\n')
        }
        if (parentShowSidecars.isNotEmpty()) {
            sb.append("---parent---\n")
            for (s in parentShowSidecars.sortedBy { it.name.lowercase(Locale.ROOT) }) {
                sb.append(s.name.lowercase(Locale.ROOT)).append('|')
                    .append(s.sizeBytes).append('|')
                    .append(s.modifiedAt).append('|')
                    .append(s.etag.orEmpty()).append('\n')
            }
        }
        return TitleNormalizer.sha1Hex(sb.toString()).take(20)
    }

    /**
     * Parses all videos in a single folder and promotes CJK sibling `episodeCandidate` groups
     * (spec Rule 3b / S6 / R2 #3):
     * - Zero-padded 2-digit numbers (`01`, `02`): promote with >= 2 distinct numbers, even when
     *   the parent folder carries a release year (e.g. `甄嬛传 (2011)/甄嬛传 01..03`) or the file
     *   carries a matching post-year zero-padded candidate (`甄嬛传 2011 01/02`).
     * - Non-zero-padded numbers (`1`, `2`, `3`, `4`): NEVER promote when the parent folder or
     *   filename carries a year (e.g. `雾港 (2025)/雾港 1/2`), AND require >= 4 distinct numbers
     *   with minimum number <= 2 (blocks trilogies `无间道 1/2/3`, `碟中谍 4/5/6`, `流浪地球 1/2`;
     *   promotes `甄嬛传 1/2/3/4`).
     * - Files with `kind = MOVIE` that carry a candidate (e.g. `甄嬛传 01 1080p.mp4`) participate.
     */
    private fun parseAndPromoteFolderVideos(
        videos: List<DiscoveredVideo>,
        folderPath: String,
        folderName: String,
        sourceKind: com.limelight.local.media.SourceKind,
    ): Map<String, ParsedName> {
        val parsed = LinkedHashMap<String, ParsedName>(videos.size * 2)
        val folderInfo = if (folderName.isNotEmpty()) FileNameParser.parseFolderTitleAndYear(folderName) else null
        val folderYear = folderInfo?.third
        val folderHasYear = folderYear != null
        val candidateGroups = LinkedHashMap<String, MutableList<Pair<String, ParsedName>>>()
        for (v in videos) {
            val p = FileNameParser.parse(v.fileName, folderPath, sourceKind)
            parsed[v.itemId] = p
            val candEp = p.episodeCandidate
            val candTitle = p.episodeCandidateTitle
            if (!p.skipped && p.kind != GuessKind.EPISODE && candEp != null && !candTitle.isNullOrBlank()) {
                val normKey = TitleNormalizer.normalizeForMatch(candTitle)
                if (normKey.isNotEmpty()) {
                    candidateGroups.getOrPut(normKey) { ArrayList() }.add(v.itemId to p)
                }
            }
        }
        if (candidateGroups.isEmpty()) return parsed

        val folderSeason = folderName.takeIf { it.isNotEmpty() }?.let { FileNameParser.parseSeasonFolder(it) }
        val folderTitle = folderInfo?.first.orEmpty()
        val folderAltTitle = folderInfo?.second
        for ((_, group) in candidateGroups) {
            if (group.size < 2) continue
            val distinctEpNums = group.mapNotNull { it.second.episodeCandidate }.toSet()
            if (distinctEpNums.size < 2) continue

            val datedItems = group.filter { it.second.year != null }
            if (datedItems.isNotEmpty()) {
                val years = datedItems.mapNotNull { it.second.year }.toSet()
                val allPostYearZeroPadded = datedItems.all {
                    it.second.episodeCandidateAfterYear && it.second.episodeCandidateZeroPadded
                }
                if (years.size != 1 || !allPostYearZeroPadded) {
                    continue
                }
            }

            val anyZeroPadded = group.any { it.second.episodeCandidateZeroPadded }
            if (folderHasYear && !anyZeroPadded) {
                continue
            }
            val minEp = distinctEpNums.minOrNull() ?: Int.MAX_VALUE
            if (!anyZeroPadded && !(distinctEpNums.size >= 4 && minEp <= 2)) {
                continue
            }

            val seasonNum = folderSeason ?: 1
            for ((itemId, p) in group) {
                val candEp = p.episodeCandidate ?: continue
                val candTitle = p.episodeCandidateTitle ?: continue
                val inheritedYear = p.year ?: if (
                    folderYear != null &&
                    folderTitle.isNotEmpty() &&
                    FileNameParser.titlesMatchNormalized(candTitle, null, folderTitle, folderAltTitle)
                ) {
                    folderYear
                } else {
                    null
                }
                parsed[itemId] = p.copy(
                    title = candTitle,
                    year = inheritedYear,
                    season = seasonNum,
                    episode = candEp,
                    kind = GuessKind.EPISODE,
                )
            }
        }
        return parsed
    }

    private fun computeAllowFolderArt(
        videos: List<DiscoveredVideo>,
        parsedByItemId: Map<String, ParsedName>,
    ): Boolean {
        if (videos.size <= 1) return true
        // Allow folder-level poster.jpg/fanart.jpg when all videos in the folder belong to the
        // same movie (e.g. 4K + 1080p versions or CD1 + CD2 in `电影/雾港 (2025)/`).
        if (videos.size > 8) return false
        val normalizedTitles = videos.mapNotNull { v ->
            val p = parsedByItemId[v.itemId] ?: return@mapNotNull null
            TitleNormalizer.normalizeForMatch(p.title).takeIf { it.isNotEmpty() }
        }.toSet()
        return normalizedTitles.size <= 1
    }

    private fun buildFileEntity(
        sourceId: String,
        folderPath: String,
        video: DiscoveredVideo,
        parsed: ParsedName,
        height: Int?,
        durationMs: Long?,
        hdr: String?,
        codec: String?,
        titleKey: String?,
        season: Int?,
        episode: Int?,
        episodeEnd: Int?,
        matchState: MatchState,
        matchSource: MatchSource,
        confidence: Float,
        locked: Boolean,
        firstSeenAt: Long,
        now: Long,
    ): LibraryFileEntity = LibraryFileEntity(
        sourceId = sourceId,
        itemId = video.itemId,
        folderPath = folderPath,
        fileName = video.fileName,
        sizeBytes = video.sizeBytes,
        modifiedAt = video.modifiedAt,
        etag = video.etag,
        durationMs = durationMs,
        height = height,
        hdr = hdr,
        codec = codec,
        parsedTitle = parsed.title,
        parsedAltTitle = parsed.altTitle,
        parsedYear = parsed.year,
        guessKind = parsed.kind.name,
        edition = parsed.edition,
        part = parsed.part,
        titleKey = titleKey,
        season = season,
        episode = episode,
        episodeEnd = episodeEnd,
        matchState = matchState.name,
        matchSource = matchSource.name,
        confidence = confidence,
        locked = locked,
        firstSeenAt = firstSeenAt,
        lastSeenAt = now,
        missingSince = null,
    )

    private fun incrementProgressDone(sourceId: String) {
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(done = prev.done + 1))
        }
    }

    private fun parentFolderOf(folderPath: String): String {
        val clean = folderPath.trimEnd('/')
        val idx = clean.lastIndexOf('/')
        return if (idx <= 0) "/" else clean.substring(0, idx)
    }

    private fun isUnderAnyFailedFolder(folderPath: String, failedFolders: Set<String>): Boolean {
        if (failedFolders.isEmpty()) return false
        for (failed in failedFolders) {
            if (folderPath == failed) return true
            val prefix = if (failed.endsWith("/")) failed else "$failed/"
            if (folderPath.startsWith(prefix)) return true
        }
        return false
    }

    private fun wasDeletedUnderSucceededParent(
        oldFolder: String,
        rootPath: String,
        succeededFolders: Set<String>,
        discoveredSubfoldersByParent: Map<String, Set<String>>,
    ): Boolean {
        // Case 1: flat MediaStore root lists leaf folders directly under rootPath
        val rootChildren = discoveredSubfoldersByParent[rootPath]
        if (rootPath in succeededFolders && rootPath.startsWith("__") && rootChildren != null) {
            return oldFolder !in rootChildren
        }
        // Case 2: hierarchical path — walk ancestors up to root to find the nearest succeeded parent
        var child = oldFolder
        while (child != rootPath && child != "/" && child.isNotEmpty()) {
            val parent = parentFolderOf(child)
            if (parent in succeededFolders) {
                val children = discoveredSubfoldersByParent[parent].orEmpty()
                return child !in children
            }
            if (parent == child) break
            child = parent
        }
        return false
    }

    companion object {
        const val MAX_VIDEOS_PER_SOURCE = 20_000
        const val MAX_FOLDER_DEPTH = 8
        const val BATCH_SIZE = 50
        const val STALE_RESCAN_INTERVAL_MS = 6L * 60 * 60 * 1000 // 6 hours
        const val MISSING_RETENTION_MS = 90L * 24 * 60 * 60 * 1000 // 90 days
        const val LOW_BATTERY_THRESHOLD_PCT = 15
        const val DEFAULT_MAX_PLAYBACK_PAUSE_MS = 2L * 60 * 1000 // 2 minutes
        const val SUSPICIOUS_EMPTY_FOLDER_THRESHOLD = 10
        const val SUSPICIOUS_EMPTY_CONFIRM_MS = 24L * 60 * 60 * 1000 // 24 hours
        private const val SUSPICIOUS_EMPTY_ERROR_PREFIX = "Suspicious empty"

        private val playbackHoldLock = Any()
        private val playbackHoldTokens: MutableSet<Any> = HashSet()
        private val LEGACY_BOOL_TOKEN = Any()
        private val globalPlaybackActive = MutableStateFlow(false)

        /**
         * Acquires a playback pause hold keyed by [token] (typically the player Activity or
         * streaming session token). Background scanning stays paused as long as at least one
         * hold token is active, preventing multi-window / doff-hold / settings-jump leaks.
         */
        @JvmStatic
        fun acquirePlaybackHold(token: Any) {
            synchronized(playbackHoldLock) {
                playbackHoldTokens.add(token)
                globalPlaybackActive.value = playbackHoldTokens.isNotEmpty()
            }
        }

        /**
         * Releases the playback pause hold previously acquired with [token].
         * Idempotent — safe to call from both session teardown and `onDestroy()`.
         */
        @JvmStatic
        fun releasePlaybackHold(token: Any) {
            synchronized(playbackHoldLock) {
                playbackHoldTokens.remove(token)
                globalPlaybackActive.value = playbackHoldTokens.isNotEmpty()
            }
        }

        @JvmStatic
        fun activePlaybackHoldCount(): Int = synchronized(playbackHoldLock) { playbackHoldTokens.size }

        /**
         * Compatibility toggle backed by a dedicated token in [playbackHoldTokens] so it
         * composes safely with token-based holds.
         */
        @JvmStatic
        fun setPlaybackActive(active: Boolean) {
            if (active) {
                acquirePlaybackHold(LEGACY_BOOL_TOKEN)
            } else {
                releasePlaybackHold(LEGACY_BOOL_TOKEN)
            }
        }

        @JvmStatic
        fun isPlaybackActive(): Boolean = globalPlaybackActive.value

        /** Read-only stream of active playback holds so Home pauses recomputation during playback (§3.11.4). */
        val playbackActive: StateFlow<Boolean>
            get() = globalPlaybackActive.asStateFlow()

        internal fun clearPlaybackHoldsForTest() {
            synchronized(playbackHoldLock) {
                playbackHoldTokens.clear()
                globalPlaybackActive.value = false
            }
        }

        @Volatile
        private var instance: LibraryScanner? = null

        fun getIfInitialized(): LibraryScanner? = instance

        fun get(context: Context): LibraryScanner = instance ?: synchronized(this) {
            instance ?: createAppSingleton(context.applicationContext).also { instance = it }
        }

        private fun createAppSingleton(app: Context): LibraryScanner {
            val db = WallDatabase.get(app)
            val prefs = SharedPrefsLibraryScanPrefs(
                app.getSharedPreferences(SharedPrefsLibraryScanPrefs.PREFS_NAME, Context.MODE_PRIVATE),
            )
            val thermalFlow = MutableStateFlow(false)
            val thermalCleanup = registerThermalListener(app, thermalFlow)
            val tmdbClient = TmdbClient.get(app)
            val tmdbProvider = TmdbProvider(tmdbClient)
            val metaPluginPrefs = SharedPrefsMetadataPluginPrefs.create(app)
            val metadataPluginProvider = MetadataPluginProvider(
                bridge = com.limelight.local.wall.PluginHost.get(app).createMetadataPluginBridge(metaPluginPrefs),
                languageProvider = { tmdbClient.config.getLanguage() },
                lookupCache = RoomMetadataPluginLookupCache.get(app),
            )
            lateinit var scanner: LibraryScanner
            val availListener: () -> Unit = {
                scanner.processPendingWithTmdb()
            }
            scanner = LibraryScanner(
                database = db,
                prefs = prefs,
                playbackActiveFlow = globalPlaybackActive,
                thermalPausedFlow = thermalFlow,
                imagePrefetchAllowedProvider = { isBatteryOkForArtworkPrefetch(app) },
                tmdbProvider = tmdbProvider,
                metadataPluginProvider = metadataPluginProvider,
                onPrefetchPoster = { posterUrl ->
                    Artworks.prefetchMetaPoster(app, posterUrl)
                },
                onTrimMetaArtCache = {
                    MetaArtCache.trimDefault(app)
                },
                onClose = {
                    tmdbClient.removeOnBecameAvailableListener(availListener)
                    thermalCleanup?.invoke()
                },
            )
            tmdbClient.addOnBecameAvailableListener(availListener)
            return scanner
        }

        private fun registerThermalListener(app: Context, thermalFlow: MutableStateFlow<Boolean>): (() -> Unit)? {
            if (Build.VERSION.SDK_INT < 29) return null
            val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            runCatching {
                thermalFlow.value = pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
            }
            val unregistered = AtomicBoolean(false)
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                thermalFlow.value = status >= PowerManager.THERMAL_STATUS_MODERATE
            }
            val registered = runCatching {
                pm.addThermalStatusListener(listener)
                true
            }.getOrDefault(false)
            if (!registered) return null
            return {
                if (unregistered.compareAndSet(false, true)) {
                    runCatching { pm.removeThermalStatusListener(listener) }
                }
            }
        }

        internal fun isBatteryOkForArtworkPrefetch(app: Context): Boolean {
            return runCatching {
                val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?: return true
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val charging = plugged != 0 ||
                    status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                if (charging || level < 0 || scale <= 0) return true
                val pct = (level * 100) / scale
                pct >= LOW_BATTERY_THRESHOLD_PCT
            }.getOrDefault(true)
        }
    }
}
