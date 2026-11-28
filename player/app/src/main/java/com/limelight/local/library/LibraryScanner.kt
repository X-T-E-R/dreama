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
    private val onClose: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val activeLock = Any()
    private val activeJobs = HashMap<String, ActiveScan>()
    // Pure in-memory cooldown mirror (epoch ms of last successful scan OR last suspicious-empty
    // attempt) so `scanIfStale` does zero disk/Room/SharedPreferences IO on the caller thread.
    private val lastCooldownAtMemory = ConcurrentHashMap<String, Long>()
    private val _progress = MutableStateFlow<Map<String, ScanProgress>>(emptyMap())

    val progress: StateFlow<Map<String, ScanProgress>> = _progress.asStateFlow()

    var sidecarEnabled: Boolean
        get() = prefs.isSidecarEnabled()
        set(value) = prefs.setSidecarEnabled(value)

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

    private data class PreparedFileWrite(
        val file: LibraryFileEntity,
        val previousTitleKey: String?,
        val title: TitleEntity?,
        val season: TitleSeasonEntity?,
        val episode: TitleEpisodeEntity?,
        val people: Pair<String, List<TitlePersonEntity>>?,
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
        val entry = synchronized(activeLock) {
            val existing = activeJobs[sourceId]
            if (existing != null && existing.deferred.isActive) {
                if (!fullRescan) {
                    return existing
                }
                previousToCancel = existing
                activeJobs.remove(sourceId)
            }
            val prev = previousToCancel
            val created = ActiveScan()
            val deferred = scope.async(start = CoroutineStart.LAZY) {
                if (prev != null) {
                    runCatching { prev.deferred.join() }
                }
                if (onlyIfStale) {
                    val existingSource = database.librarySources().get(sourceId)
                    val cooldownAt = computeCooldownTimestamp(existingSource)
                    if (cooldownAt > 0L && clock() - cooldownAt < STALE_RESCAN_INTERVAL_MS) {
                        lastCooldownAtMemory[sourceId] = cooldownAt
                        return@async ScanResult(sourceId, 0, 0, 0, 0, 0, completed = true)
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
        val active = synchronized(activeLock) { activeJobs.remove(sourceId) }
        if (active != null) {
            active.cancelled = true
            active.driver?.cancelInFlight()
            active.deferred.cancel()
        }
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(running = false))
        }
    }

    /**
     * Cancels any in-flight scan for [sourceId] and suspends until its coroutine has completely
     * exited (preventing DB commit races during [removeSource] or [fullRescan]).
     */
    suspend fun cancelSourceAndJoin(sourceId: String) {
        val active = synchronized(activeLock) { activeJobs.remove(sourceId) }
        if (active != null) {
            active.cancelled = true
            active.driver?.cancelInFlight()
            active.deferred.cancelAndJoin()
        }
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(running = false))
        }
    }

    fun cancelAll() {
        val ids = synchronized(activeLock) { activeJobs.keys.toList() }
        for (id in ids) {
            cancelSource(id)
        }
    }

    /**
     * Cancels and joins any active scan for [sourceId], then removes its `library_files`,
     * `library_folders`, `library_sources`, and `src:<sourceId>:*` `home_rows`.
     * Leaves `titles` (for 90-day cache purge), `watch_progress`, and `title_prefs` intact.
     */
    suspend fun removeSource(sourceId: String) {
        cancelSourceAndJoin(sourceId)
        withContext(ioDispatcher) {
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
                        if (!fullRescan &&
                            !sidecarsChanged &&
                            existing != null &&
                            kindUnchangedOrLocked &&
                            existing.sizeBytes == video.sizeBytes &&
                            existing.modifiedAt == video.modifiedAt &&
                            existing.etag == video.etag
                        ) {
                            if (existing.missingSince != null) {
                                restoredIds += video.itemId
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
                            useSidecars = useSidecars,
                            folderVideoCount = folderVideoCount,
                            allowFolderArt = allowFolderArt,
                            folderSidecarCache = folderSidecarCache,
                            tvShowNfoCache = tvShowNfoCache,
                        )
                        pendingWrites += prepared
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
            playbackCancelWatcher.cancel()
            _progress.update { map ->
                val prev = map[sourceId] ?: return@update map
                map + (sourceId to prev.copy(running = false))
            }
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
        useSidecars: Boolean,
        folderVideoCount: Int,
        allowFolderArt: Boolean,
        folderSidecarCache: MutableMap<String, List<SidecarEntry>>,
        tvShowNfoCache: MutableMap<String, CachedNfo>,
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
            // Refresh sidecar metadata for the locked titleKey without altering the mapping
            if (!useSidecars || existing.titleKey == null) {
                return PreparedFileWrite(updatedFile, null, null, null, null, null)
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
            return PreparedFileWrite(file, existing?.titleKey, null, null, null, null)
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
                useSidecars = useSidecars,
                folderSidecarCache = folderSidecarCache,
                tvShowNfoCache = tvShowNfoCache,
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

        if (parsed.kind == GuessKind.UNKNOWN && movieNfo == null) {
            val state = if (parsed.looksLikeTitle) MatchState.PENDING else MatchState.UNMATCHED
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
                matchState = state,
                matchSource = MatchSource.NONE,
                confidence = 0f,
                locked = false,
                firstSeenAt = firstSeenAt,
                now = now,
            )
            return PreparedFileWrite(file, existing?.titleKey, null, null, null, null)
        }

        val movieTmdbId = movieNfo?.tmdbId?.takeIf { it.isNotBlank() }
        val hasNfoData = movieNfo?.hasAnyData() == true
        val titleKey = if (movieTmdbId != null) {
            TitleKeys.tmdbMovie(movieTmdbId)
        } else {
            TitleKeys.unmatchedMovie(sourceId, video.itemId)
        }
        val matchState = if (movieTmdbId != null) MatchState.MATCHED else MatchState.PENDING
        val matchSource = if (hasNfoData) MatchSource.NFO else MatchSource.NONE
        val confidence = when {
            movieTmdbId != null || !movieNfo?.imdbId.isNullOrBlank() -> MatchScorer.CONFIDENCE_EXACT_ID
            else -> 0f
        }

        val posterUrl = movieSidecars.poster?.let { SidecarArtLocator.encode(sourceId, it) }
        val backdropUrl = movieSidecars.backdrop?.let { SidecarArtLocator.encode(sourceId, it) }
        val effectiveParsedTitle = movieNfo?.title?.takeIf { it.isNotBlank() } ?: parsed.title
        val effectiveParsedYear = movieNfo?.year ?: parsed.year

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
        val titleEntity = NfoProvider.buildTitleEntity(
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
        val people = movieNfo?.takeIf { it.actors.isNotEmpty() || it.directors.isNotEmpty() }
            ?.let { titleKey to NfoProvider.buildPeopleEntities(titleKey, it) }

        return PreparedFileWrite(
            file = file,
            previousTitleKey = existing?.titleKey,
            title = titleEntity,
            season = null,
            episode = null,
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
        useSidecars: Boolean,
        folderSidecarCache: MutableMap<String, List<SidecarEntry>>,
        tvShowNfoCache: MutableMap<String, CachedNfo>,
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
        val showTmdbId = tvShowNfo?.tmdbId?.takeIf { it.isNotBlank() }
        val hasShowNfoData = tvShowNfo?.hasAnyData() == true
        val showFallbackTitle = tvShowNfo?.title?.takeIf { it.isNotBlank() }
            ?: parsed.title.ifBlank { showFolderPath.trimEnd('/').substringAfterLast('/') }

        val titleKey = if (showTmdbId != null) {
            TitleKeys.tmdbTv(showTmdbId)
        } else {
            TitleKeys.unmatchedSeries(sourceId, showFolderPath, showFallbackTitle)
        }
        val matchState = if (showTmdbId != null) MatchState.MATCHED else MatchState.PENDING
        val matchSource = if (hasShowNfoData || epNfo?.hasAnyData() == true) MatchSource.NFO else MatchSource.NONE
        val confidence = when {
            showTmdbId != null || !tvShowNfo?.imdbId.isNullOrBlank() -> MatchScorer.CONFIDENCE_EXACT_ID
            else -> 0f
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
        val titleEntity = NfoProvider.buildTitleEntity(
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
        val seasonEntity = seasonPosterUrl?.let {
            TitleSeasonEntity(titleKey = titleKey, season = seasonNum, posterUrl = it)
        }
        val episodeEntity = if (episodeNum != null) {
            NfoProvider.buildEpisodeEntity(
                titleKey = titleKey,
                season = seasonNum,
                episode = episodeNum,
                nfo = epNfo,
                stillUrl = epStillUrl,
                existing = null,
            )
        } else {
            null
        }
        val people = tvShowNfo?.takeIf { it.actors.isNotEmpty() || it.directors.isNotEmpty() }
            ?.let { titleKey to NfoProvider.buildPeopleEntities(titleKey, it) }

        return PreparedFileWrite(
            file = file,
            previousTitleKey = existing?.titleKey,
            title = titleEntity,
            season = seasonEntity,
            episode = episodeEntity,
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
        val titleKey = updatedFile.titleKey ?: return PreparedFileWrite(updatedFile, null, null, null, null, null)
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
            return PreparedFileWrite(updatedFile, null, title, seasonEntity, epEntity, people)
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
            return PreparedFileWrite(updatedFile, null, title, null, null, people)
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
            for (itemId in restoredIds) {
                fileDao.clearMissing(sourceId, itemId, now)
            }
            if (pendingWrites.isEmpty()) return@withTransaction

            // Merge titles in-memory within the batch against existing DB rows so multiple files
            // for the same work preserve min(addedAt), max(lastAddedAt), and non-null fields.
            val mergedTitles = LinkedHashMap<String, TitleEntity>()
            val mergedSeasons = LinkedHashMap<Pair<String, Int>, TitleSeasonEntity>()
            val mergedEpisodes = LinkedHashMap<Triple<String, Int, Int>, TitleEpisodeEntity>()
            val peopleByTitle = LinkedHashMap<String, List<TitlePersonEntity>>()

            for (w in pendingWrites) {
                val incomingTitle = w.title
                if (incomingTitle != null) {
                    val prev = mergedTitles[incomingTitle.titleKey] ?: titleDao.get(incomingTitle.titleKey)
                    mergedTitles[incomingTitle.titleKey] = mergeTitleEntities(prev, incomingTitle)
                }
                val incomingSeason = w.season
                if (incomingSeason != null) {
                    val key = incomingSeason.titleKey to incomingSeason.season
                    val prev = mergedSeasons[key]
                    mergedSeasons[key] = if (prev == null) {
                        incomingSeason
                    } else {
                        prev.copy(
                            name = incomingSeason.name ?: prev.name,
                            posterUrl = incomingSeason.posterUrl ?: prev.posterUrl,
                            episodeCount = incomingSeason.episodeCount ?: prev.episodeCount,
                        )
                    }
                }
                val incomingEp = w.episode
                if (incomingEp != null) {
                    val key = Triple(incomingEp.titleKey, incomingEp.season, incomingEp.episode)
                    val prev = mergedEpisodes[key]
                    mergedEpisodes[key] = if (prev == null) {
                        incomingEp
                    } else {
                        prev.copy(
                            name = incomingEp.name ?: prev.name,
                            overview = incomingEp.overview ?: prev.overview,
                            stillUrl = incomingEp.stillUrl ?: prev.stillUrl,
                            airDate = incomingEp.airDate ?: prev.airDate,
                            runtimeMin = incomingEp.runtimeMin ?: prev.runtimeMin,
                        )
                    }
                }
                w.people?.let { (tk, list) -> peopleByTitle[tk] = list }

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
            for ((tk, list) in peopleByTitle) {
                titleDao.replacePeople(tk, list)
            }
        }
    }

    private fun mergeTitleEntities(existing: TitleEntity?, incoming: TitleEntity): TitleEntity {
        if (existing == null) return incoming
        val incomingIsNfo = incoming.provider == NfoProvider.PROVIDER_NFO
        val existingIsRich = existing.provider != NfoProvider.PROVIDER_FILENAME
        return TitleEntity(
            titleKey = incoming.titleKey,
            kind = incoming.kind,
            tmdbId = incoming.tmdbId ?: existing.tmdbId,
            imdbId = incoming.imdbId ?: existing.imdbId,
            title = when {
                incomingIsNfo && incoming.title.isNotBlank() -> incoming.title
                existingIsRich && existing.title.isNotBlank() -> existing.title
                else -> incoming.title.ifBlank { existing.title }
            },
            originalTitle = incoming.originalTitle ?: existing.originalTitle,
            year = incoming.year ?: existing.year,
            overview = incoming.overview ?: existing.overview,
            rating = incoming.rating ?: existing.rating,
            voteCount = incoming.voteCount ?: existing.voteCount,
            runtimeMin = incoming.runtimeMin ?: existing.runtimeMin,
            genres = if (incoming.genres != "[]") incoming.genres else existing.genres,
            posterUrl = incoming.posterUrl ?: existing.posterUrl,
            backdropUrl = incoming.backdropUrl ?: existing.backdropUrl,
            status = incoming.status ?: existing.status,
            seasonCount = incoming.seasonCount ?: existing.seasonCount,
            language = incoming.language.ifBlank { existing.language },
            provider = when {
                incomingIsNfo -> NfoProvider.PROVIDER_NFO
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
            val cleanupHook = registerThermalListener(app, thermalFlow)
            return LibraryScanner(
                database = db,
                prefs = prefs,
                playbackActiveFlow = globalPlaybackActive,
                thermalPausedFlow = thermalFlow,
                imagePrefetchAllowedProvider = { isBatteryOkForArtworkPrefetch(app) },
                onClose = cleanupHook,
            )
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
