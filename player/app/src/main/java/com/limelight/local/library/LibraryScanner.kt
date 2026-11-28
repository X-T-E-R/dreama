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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
 * Lightweight preference store for per-source scan timestamps and the sidecar-reading toggle.
 */
interface LibraryScanPrefs {
    fun getLastSuccessfulScanAt(sourceId: String): Long
    fun setLastSuccessfulScanAt(sourceId: String, timestampMs: Long)
    fun clearSource(sourceId: String)
    fun isSidecarEnabled(): Boolean
    fun setSidecarEnabled(enabled: Boolean)
}

class SharedPrefsLibraryScanPrefs(private val prefs: SharedPreferences) : LibraryScanPrefs {
    override fun getLastSuccessfulScanAt(sourceId: String): Long =
        prefs.getLong("$KEY_LAST_SCAN_PREFIX$sourceId", 0L)

    override fun setLastSuccessfulScanAt(sourceId: String, timestampMs: Long) {
        prefs.edit().putLong("$KEY_LAST_SCAN_PREFIX$sourceId", timestampMs).apply()
    }

    override fun clearSource(sourceId: String) {
        prefs.edit().remove("$KEY_LAST_SCAN_PREFIX$sourceId").apply()
    }

    override fun isSidecarEnabled(): Boolean = prefs.getBoolean(KEY_SIDECAR_ENABLED, true)

    override fun setSidecarEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SIDECAR_ENABLED, enabled).apply()
    }

    companion object {
        const val PREFS_NAME = "depth3d_library_scan"
        private const val KEY_LAST_SCAN_PREFIX = "last_scan_at:"
        private const val KEY_SIDECAR_ENABLED = "sidecar_enabled"
    }
}

class InMemoryLibraryScanPrefs(
    private var sidecarEnabled: Boolean = true,
) : LibraryScanPrefs {
    private val lastScan = ConcurrentHashMap<String, Long>()

    override fun getLastSuccessfulScanAt(sourceId: String): Long = lastScan[sourceId] ?: 0L

    override fun setLastSuccessfulScanAt(sourceId: String, timestampMs: Long) {
        lastScan[sourceId] = timestampMs
    }

    override fun clearSource(sourceId: String) {
        lastScan.remove(sourceId)
    }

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
 * - Cooperatively pauses while playback is active (`setPlaybackActive(true)`) or device thermal
 *   status >= `THERMAL_STATUS_MODERATE` (API 29+), issuing zero new network calls or batch DB writes.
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
    private val onClose: (() -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val activeJobs = ConcurrentHashMap<String, ActiveScan>()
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

    private class ActiveScan(
        val job: Job,
        val driver: LibrarySourceDriver,
    )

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
     * - If [fullRescan] is true, cancels any in-flight scan for `driver.sourceId` and starts fresh.
     */
    fun scanSource(driver: LibrarySourceDriver, fullRescan: Boolean = false): Job =
        launchScan(driver, fullRescan = fullRescan, onlyIfStale = false)

    private fun launchScan(driver: LibrarySourceDriver, fullRescan: Boolean, onlyIfStale: Boolean): Job {
        val sourceId = driver.sourceId
        val existing = activeJobs[sourceId]
        if (existing != null && existing.job.isActive) {
            if (!fullRescan) return existing.job
            cancelSource(sourceId)
        }
        val job = scope.launch {
            runScan(driver, fullRescan = fullRescan, onlyIfStale = onlyIfStale)
        }
        val entry = ActiveScan(job, driver)
        activeJobs[sourceId] = entry
        job.invokeOnCompletion {
            activeJobs.remove(sourceId, entry)
        }
        return job
    }

    /**
     * Launches a scan and suspends until it finishes (or is cancelled), returning [ScanResult].
     */
    suspend fun scanSourceAndAwait(driver: LibrarySourceDriver, fullRescan: Boolean = false): ScanResult {
        val sourceId = driver.sourceId
        if (fullRescan) {
            cancelSource(sourceId)
        }
        var result = ScanResult(sourceId, 0, 0, 0, 0, 0, completed = false)
        val job = scope.launch {
            result = runScan(driver, fullRescan = fullRescan, onlyIfStale = false)
        }
        val entry = ActiveScan(job, driver)
        activeJobs[sourceId] = entry
        job.invokeOnCompletion {
            activeJobs.remove(sourceId, entry)
        }
        job.join()
        return result
    }

    /**
     * Triggers an incremental scan only when this source has not completed a scan within the
     * last [STALE_RESCAN_INTERVAL_MS] (6 hours). Checks both the fast prefs mirror and Room's
     * `library_sources.lastSuccessAt`.
     */
    fun scanIfStale(driver: LibrarySourceDriver): Job? {
        val last = prefs.getLastSuccessfulScanAt(driver.sourceId)
        val now = clock()
        if (last > 0L && now - last < STALE_RESCAN_INTERVAL_MS) {
            return null
        }
        return launchScan(driver, fullRescan = false, onlyIfStale = true)
    }

    fun cancelSource(sourceId: String) {
        val active = activeJobs.remove(sourceId)
        if (active != null) {
            active.driver.cancelInFlight()
            active.job.cancel()
        }
        _progress.update { map ->
            val prev = map[sourceId] ?: return@update map
            map + (sourceId to prev.copy(running = false))
        }
    }

    fun cancelAll() {
        val ids = activeJobs.keys.toList()
        for (id in ids) {
            cancelSource(id)
        }
    }

    /**
     * Removes a deleted source's `library_files`, `library_sources`, and `src:<sourceId>:*` `home_rows`.
     * Leaves `titles` (for 90-day cache purge), `watch_progress`, and `title_prefs` intact.
     */
    suspend fun removeSource(sourceId: String) {
        cancelSource(sourceId)
        withContext(ioDispatcher) {
            database.withTransaction {
                database.libraryFiles().deleteBySource(sourceId)
                database.homeRows().deleteByPrefix(HomeRowIds.sourcePrefix(sourceId))
                database.librarySources().delete(sourceId)
            }
            prefs.clearSource(sourceId)
            _progress.update { it - sourceId }
        }
    }

    fun close() {
        cancelAll()
        onClose?.invoke()
    }

    private suspend fun awaitActiveGate() {
        coroutineContext.ensureActive()
        if (playbackActiveFlow.value || thermalPausedFlow.value) {
            combine(playbackActiveFlow, thermalPausedFlow) { pb, th -> pb || th }
                .first { paused -> !paused }
            coroutineContext.ensureActive()
        }
    }

    private suspend fun runScan(
        driver: LibrarySourceDriver,
        fullRescan: Boolean,
        onlyIfStale: Boolean = false,
    ): ScanResult {
        val sourceId = driver.sourceId
        val fileDao = database.libraryFiles()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()
        val sourceDao = database.librarySources()

        var discoveredVideos = 0
        var processedVideos = 0
        var skippedUnchanged = 0
        var failedFolders = 0
        var markedMissing = 0
        var hitVideoCap = false
        var rootFailed = false
        var rootError: String? = null
        val scanStartedAt = clock()

        val existingSource = sourceDao.get(sourceId)
        if (onlyIfStale) {
            val lastDbSuccess = existingSource?.lastSuccessAt
            if (lastDbSuccess != null && lastDbSuccess > 0L && scanStartedAt - lastDbSuccess < STALE_RESCAN_INTERVAL_MS) {
                prefs.setLastSuccessfulScanAt(sourceId, lastDbSuccess)
                return ScanResult(sourceId, 0, 0, 0, 0, 0, completed = true)
            }
        }

        _progress.update { it + (sourceId to ScanProgress(done = 0, total = 0, running = true)) }

        try {
            sourceDao.upsert(
                (existingSource ?: LibrarySourceEntity(sourceId = sourceId)).copy(
                    lastAttemptAt = scanStartedAt,
                ),
            )
            val isInitialScan = existingSource?.firstScanDoneAt == null &&
                existingSource?.lastSuccessAt == null &&
                prefs.getLastSuccessfulScanAt(sourceId) == 0L &&
                fileDao.countBySource(sourceId) == 0
            val previouslyKnownActiveFolders = fileDao.listDistinctActiveFolders(sourceId).toSet()

            val queue = ArrayDeque<DiscoveredFolder>()
            queue.add(driver.rootFolder())

            val visitedFolders = HashSet<String>()
            val succeededFolders = HashSet<String>()
            val failedFolderPaths = HashSet<String>()
            val discoveredSubfoldersByParent = HashMap<String, Set<String>>()
            val folderSidecarCache = HashMap<String, List<SidecarEntry>>()
            val tvShowNfoCache = HashMap<String, CachedNfo>()
            val useSidecars = prefs.isSidecarEnabled()

            while (queue.isNotEmpty()) {
                awaitActiveGate()
                val folder = queue.removeFirst()
                if (!visitedFolders.add(folder.folderPath)) continue
                if (folder.depth > maxFolderDepth) continue
                if (folder.depth > 0 && FileNameParser.shouldSkipFolder(folder.name)) continue

                val listing = try {
                    withTimeout(folderTimeoutMs) {
                        driver.listFolder(folder)
                    }
                } catch (te: TimeoutCancellationException) {
                    failedFolders++
                    failedFolderPaths += folder.folderPath
                    val sanitized = DiagnosticLogSanitizer.sanitizeMessageHead(te.message)
                    LimeLog.warning(
                        "depth3d: library scan folder timeout ($sourceId depth=${folder.depth}): $sanitized",
                    )
                    if (folder.depth == 0) {
                        rootFailed = true
                        rootError = "Timeout: $sanitized"
                        break
                    }
                    continue
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    failedFolders++
                    failedFolderPaths += folder.folderPath
                    val sanitized = "${t.javaClass.simpleName}: ${DiagnosticLogSanitizer.sanitizeMessageHead(t.message)}"
                    LimeLog.warning(
                        "depth3d: library scan folder failed ($sourceId depth=${folder.depth}): $sanitized",
                    )
                    if (folder.depth == 0) {
                        rootFailed = true
                        rootError = sanitized
                        break
                    }
                    continue
                }

                succeededFolders += folder.folderPath
                if (useSidecars && listing.sidecars.isNotEmpty()) {
                    folderSidecarCache[folder.folderPath] = listing.sidecars
                }

                // Queue non-skipped subfolders within max depth
                val validSubfolders = listing.subfolders.filter { sub ->
                    sub.depth <= maxFolderDepth && !FileNameParser.shouldSkipFolder(sub.name)
                }
                discoveredSubfoldersByParent[folder.folderPath] = validSubfolders.mapTo(HashSet()) { it.folderPath }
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
                    // Folder listed cleanly with zero videos -> mark any previously active files in this folder missing
                    if (!hitVideoCap && folder.folderPath in previouslyKnownActiveFolders) {
                        awaitActiveGate()
                        markedMissing += fileDao.markFolderMissing(sourceId, folder.folderPath, clock())
                    }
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
                // sibling-file `episodeCandidate` promotion (spec Rule 3b: >=2 siblings in same
                // folder sharing a CJK prefix with distinct candidate numbers promote to EPISODE).
                val parsedByItemId = withContext(computeDispatcher) {
                    parseAndPromoteFolderVideos(folderVideos, folder.folderPath, folder.name, driver.sourceKind)
                }

                // Pre-check whether folder-level movie artwork (poster.jpg / fanart.jpg) is unambiguous
                val folderVideoCount = nonSkippedVideos.size
                val allowFolderArt = computeAllowFolderArt(folderVideos, parsedByItemId)

                // Process this folder's videos in chunks of BATCH_SIZE (50) rows per DB transaction
                for (chunk in folderVideos.chunked(BATCH_SIZE)) {
                    val pendingWrites = ArrayList<PreparedFileWrite>(chunk.size)
                    val restoredIds = ArrayList<String>()

                    for (video in chunk) {
                        awaitActiveGate()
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
                        awaitActiveGate()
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

                // Mark vanished files inside THIS successfully-listed folder (unless truncated by cap)
                if (!folderTruncatedByCap) {
                    val vanished = existingById.values.filter { row ->
                        row.missingSince == null && row.itemId !in seenItemIds
                    }
                    if (vanished.isNotEmpty()) {
                        for (vanishedChunk in vanished.chunked(BATCH_SIZE)) {
                            awaitActiveGate()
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
                sourceDao.upsert(
                    (existingSource ?: LibrarySourceEntity(sourceId = sourceId)).copy(
                        lastAttemptAt = scanStartedAt,
                        lastError = rootError ?: "Root listing failed",
                    ),
                )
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
            if (!hitVideoCap) {
                val rootPath = driver.rootFolder().folderPath
                val vanishedFolders = previouslyKnownActiveFolders.filter { oldFolder ->
                    oldFolder !in succeededFolders &&
                        !isUnderAnyFailedFolder(oldFolder, failedFolderPaths) &&
                        wasDeletedUnderSucceededParent(oldFolder, rootPath, succeededFolders, discoveredSubfoldersByParent)
                }
                for (vanishedFolder in vanishedFolders) {
                    awaitActiveGate()
                    markedMissing += fileDao.markFolderMissing(sourceId, vanishedFolder, clock())
                }
            }

            // 90-day retention cleanup for long-missing files & orphan title cache rows
            awaitActiveGate()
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
                    lastError = null,
                ),
            )
            prefs.setLastSuccessfulScanAt(sourceId, finishedAt)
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
            getOrLoadFolderSidecars(driver, showFolderPath, listing, folder.folderPath, folderSidecarCache)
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
            val showFolderSidecars = getOrLoadFolderSidecars(driver, showFolderPath, listing, folder.folderPath, folderSidecarCache)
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
    ): List<SidecarEntry> {
        if (targetFolderPath == currentFolderPath) return currentListing.sidecars
        cache[targetFolderPath]?.let { return it }
        awaitActiveGate()
        val fetched = driver.listSidecarsInFolder(targetFolderPath).orEmpty()
        cache[targetFolderPath] = fetched
        return fetched
    }

    private suspend fun readAndParseNfo(driver: LibrarySourceDriver, path: String): NfoData? {
        awaitActiveGate()
        val bytes = driver.readSidecarBytes(path, NfoParser.MAX_NFO_BYTES) ?: return null
        return withContext(computeDispatcher) {
            NfoParser.parse(bytes, NfoParser.MAX_NFO_BYTES)
        }
    }

    /**
     * Parses all videos in a single folder and promotes CJK sibling `episodeCandidate` groups
     * (spec Rule 3b): when >= 2 videos in the same folder share a normalized CJK prefix
     * (`episodeCandidateTitle`) with at least 2 distinct candidate episode numbers (e.g.
     * `甄嬛传 01.mp4`, `甄嬛传 02.mp4`, `甄嬛传.03.mp4`), promotes them to [GuessKind.EPISODE].
     * Multi-resolution copies of a numbered sequel (same candidate number, e.g. `流浪地球 2.1080p.mkv`
     * + `流浪地球 2.2160p.mkv`) are NOT promoted.
     */
    private fun parseAndPromoteFolderVideos(
        videos: List<DiscoveredVideo>,
        folderPath: String,
        folderName: String,
        sourceKind: com.limelight.local.media.SourceKind,
    ): Map<String, ParsedName> {
        val parsed = LinkedHashMap<String, ParsedName>(videos.size * 2)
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

        val folderSeason = folderName.takeIf { it.isNotEmpty() }?.let { FileNameParser.parseSeasonFolder(it) }
        for ((_, group) in candidateGroups) {
            if (group.size < 2) continue
            val distinctEpNums = group.mapNotNull { it.second.episodeCandidate }.toSet()
            if (distinctEpNums.size < 2) continue
            val seasonNum = folderSeason ?: 1
            for ((itemId, p) in group) {
                val candEp = p.episodeCandidate ?: continue
                val candTitle = p.episodeCandidateTitle ?: continue
                parsed[itemId] = p.copy(
                    title = candTitle,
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

        private val globalPlaybackActive = MutableStateFlow(false)

        /**
         * Called from `LocalPlayerXR`, `Game` (PC streaming), and `AirPlayPlayerXR` in
         * `onResume()` / `onPause()` so background library scanning cooperatively pauses
         * while playback is active.
         */
        @JvmStatic
        fun setPlaybackActive(active: Boolean) {
            globalPlaybackActive.value = active
        }

        @JvmStatic
        fun isPlaybackActive(): Boolean = globalPlaybackActive.value

        @Volatile
        private var instance: LibraryScanner? = null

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
