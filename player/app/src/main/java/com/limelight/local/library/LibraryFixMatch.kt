package com.limelight.local.library

import androidx.room.withTransaction
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.PluginMetaDetail
import com.limelight.local.plugin.PluginMetaIds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Standard TMDB movie/TV genre IDs mapped to localized display names for search result cards. */
object TmdbGenreNames {
    private val ZH = mapOf(
        28 to "动作",
        12 to "冒险",
        16 to "动画",
        35 to "喜剧",
        80 to "犯罪",
        99 to "纪录",
        18 to "剧情",
        10751 to "家庭",
        14 to "奇幻",
        36 to "历史",
        27 to "恐怖",
        10402 to "音乐",
        9648 to "悬疑",
        10749 to "爱情",
        878 to "科幻",
        10770 to "电视电影",
        53 to "惊悚",
        10752 to "战争",
        37 to "西部",
        10759 to "动作冒险",
        10762 to "儿童",
        10763 to "新闻",
        10764 to "真人秀",
        10765 to "科幻奇幻",
        10766 to "肥皂剧",
        10767 to "脱口秀",
        10768 to "战争与政治",
    )

    private val EN = mapOf(
        28 to "Action",
        12 to "Adventure",
        16 to "Animation",
        35 to "Comedy",
        80 to "Crime",
        99 to "Documentary",
        18 to "Drama",
        10751 to "Family",
        14 to "Fantasy",
        36 to "History",
        27 to "Horror",
        10402 to "Music",
        9648 to "Mystery",
        10749 to "Romance",
        878 to "Sci-Fi",
        10770 to "TV Movie",
        53 to "Thriller",
        10752 to "War",
        37 to "Western",
        10759 to "Action & Adventure",
        10762 to "Kids",
        10763 to "News",
        10764 to "Reality",
        10765 to "Sci-Fi & Fantasy",
        10766 to "Soap",
        10767 to "Talk",
        10768 to "War & Politics",
    )

    fun localized(genreIds: List<Int>, language: TmdbLanguage): List<String> {
        if (genreIds.isEmpty()) return emptyList()
        val table = if (language == TmdbLanguage.EN_US) EN else ZH
        return genreIds.mapNotNull { table[it] }.distinct()
    }
}

/** One selectable candidate displayed in `FixMatchSheet` (`#default` and `#byid`). */
data class FixMatchCandidate(
    val tmdbId: String,
    val kind: TitleKind,
    val title: String,
    val originalTitle: String?,
    val year: Int?,
    val genres: List<String>,
    val overview: String?,
    val posterPath: String?,
    val detail: TmdbWorkDetail? = null,
    val pluginId: String? = null,
    val pluginName: String? = null,
    val pluginCandidateId: String? = null,
    val pluginIds: PluginMetaIds? = null,
    val pluginDetail: PluginMetaDetail? = null,
) {
    val isFromPlugin: Boolean
        get() = pluginId != null && pluginCandidateId != null

    val titleKey: String
        get() {
            val cleanTmdb = MetadataPluginProvider.sanitizeTmdbId(tmdbId)
            return when {
                cleanTmdb != null ->
                    if (kind == TitleKind.MOVIE) TitleKeys.tmdbMovie(cleanTmdb) else TitleKeys.tmdbTv(cleanTmdb)
                pluginId != null && pluginCandidateId != null ->
                    if (kind == TitleKind.MOVIE) TitleKeys.pluginMovie(pluginId, pluginCandidateId)
                    else TitleKeys.pluginTv(pluginId, pluginCandidateId)
                else ->
                    if (kind == TitleKind.MOVIE) TitleKeys.tmdbMovie(tmdbId) else TitleKeys.tmdbTv(tmdbId)
            }
        }
}

sealed interface FixMatchSearchResult {
    data class Success(
        val candidates: List<FixMatchCandidate>,
        val pluginsPending: Boolean = false,
    ) : FixMatchSearchResult
    data object OfflineOrError : FixMatchSearchResult
    data object KeyMissing : FixMatchSearchResult
    data object KeyRejected : FixMatchSearchResult
}

sealed interface FixMatchIdLookupResult {
    data class Found(val candidate: FixMatchCandidate) : FixMatchIdLookupResult
    data object NotFound : FixMatchIdLookupResult
    data object OfflineOrError : FixMatchIdLookupResult
    data object KeyMissing : FixMatchIdLookupResult
    data object KeyRejected : FixMatchIdLookupResult
}

/**
 * Scope of unlocked sibling files eligible for the `"一起改"` batch prompt (`09-infuse-home.md` P5):
 * strictly restricted to the SAME `sourceId` and `locked == false`.
 */
data class FixMatchBatchScope(
    val targetFile: LibraryFileEntity,
    val siblingFiles: List<LibraryFileEntity>,
    val commonFolderPath: String?,
    val commonSeason: Int? = null,
) {
    val totalCount: Int get() = 1 + siblingFiles.size
    val hasSiblings: Boolean get() = siblingFiles.isNotEmpty()
}

/** Live preview for `#epnum` ("这是第几季第几集"), including TMDB episode name and conflict files. */
data class FixMatchEpisodePreview(
    val season: Int,
    val episode: Int,
    val episodeName: String?,
    val existingFiles: List<LibraryFileEntity>,
)

/** Pre-apply snapshot of the target work's metadata tables so Undo restores them atomically. */
data class FixMatchTitleSnapshot(
    val titleKey: String,
    val title: TitleEntity?,
    val people: List<TitlePersonEntity>,
    val seasons: List<TitleSeasonEntity>,
    val episodes: List<TitleEpisodeEntity>,
)

/**
 * Atomic rollback snapshot captured before every Fix Match write (single, batch, mark-other, or
 * episode-number change) so the 5-second Undo toast restores every modified row identically.
 */
data class FixMatchUndoToken(
    val previousFiles: List<LibraryFileEntity>,
    val previousPrefs: Map<String, TitlePrefsEntity?>,
    val previousTitleKey: String?,
    val newTitleKey: String?,
    val isMarkedOther: Boolean,
    val isEpisodeAdjust: Boolean = false,
    val previousTargetTitle: FixMatchTitleSnapshot? = null,
)

sealed interface FixMatchApplyResult {
    data class Applied(
        val newTitleKey: String?,
        val displayTitle: String,
        val displayYear: Int?,
        val affectedCount: Int,
        val kind: TitleKind?,
        val adjustedSeason: Int? = null,
        val adjustedEpisode: Int? = null,
        val undoToken: FixMatchUndoToken,
    ) : FixMatchApplyResult

    data object NotFound : FixMatchApplyResult
    data object Unavailable : FixMatchApplyResult
}

/** Pure query helpers shared by [LibraryFixMatchManager] and `FixMatchSheet`. */
object FixMatchQueryHelper {
    private val TRAILING_YEAR_RE = Regex("""^(.*?)[\s(\[（【]+((?:189|19\d|20\d|210)\d)[\s)\]）】]*$""")
    private val BARE_TRAILING_YEAR_RE = Regex("""^(.+?)\s+((?:189|19\d|20\d|210)\d)$""")

    /** Pre-fills the Fix Match search box with cleaned title (+ year if present), matching `fixmatch.html`. */
    fun initialSearchQuery(file: LibraryFileEntity, currentTitle: TitleEntity? = null): String {
        val baseTitle = file.parsedTitle.trim().takeIf { it.isNotEmpty() }
            ?: currentTitle?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: SidecarMatcher.stemOf(file.fileName).trim()
        val year = file.parsedYear ?: currentTitle?.year
        if (year == null || year !in 1890..2100) return baseTitle
        val yearStr = year.toString()
        return if (baseTitle.endsWith(yearStr)) baseTitle else "$baseTitle $yearStr"
    }

    /** Chooses initial segmented tab (`电影` / `剧集`) from current work or parsed filename hints. */
    fun initialKindFor(file: LibraryFileEntity, currentTitle: TitleEntity? = null): TitleKind {
        if (currentTitle?.kind == TitleKind.SERIES.name) return TitleKind.SERIES
        if (currentTitle?.kind == TitleKind.MOVIE.name) return TitleKind.MOVIE
        if (file.titleKey?.startsWith("tmdb:tv:") == true ||
            file.titleKey?.startsWith("local:tv:") == true ||
            file.titleKey?.contains(":tv:") == true
        ) {
            return TitleKind.SERIES
        }
        if (file.season != null || file.episode != null || file.guessKind == GuessKind.EPISODE.name) {
            return TitleKind.SERIES
        }
        return TitleKind.MOVIE
    }

    /**
     * Splits an optional trailing 4-digit year (`1890..2100`) from user input while preserving pure
     * numeric movie titles like `"1917"`, `"2012"`, or `"2046"` as the search title itself.
     */
    fun splitQueryAndYear(raw: String): Pair<String, Int?> {
        val normalized = TitleNormalizer.toHalfWidth(raw).trim()
        if (normalized.isEmpty()) return "" to null
        val match = TRAILING_YEAR_RE.matchEntire(normalized) ?: BARE_TRAILING_YEAR_RE.matchEntire(normalized)
        if (match != null) {
            val head = match.groupValues[1].trim()
            val year = match.groupValues[2].toIntOrNull()
            if (head.isNotEmpty() && year != null && year in 1890..2100) {
                return head to year
            }
        }
        return normalized to null
    }
}

/**
 * Pure Kotlin / Room Fix Match engine (`docs/specs/09-infuse-home.md` P5):
 * - Searches TMDB candidates (movie / TV) and resolves direct TMDB IDs.
 * - Computes safe `"一起改"` sibling scopes (never touching `locked = true` or other sources).
 * - Atomically updates `library_files`, `titles`, `title_seasons`, `title_episodes`, `title_people`,
 *   and merges `title_prefs` without ever touching `watch_progress`, `.nfo`, or media files.
 * - Captures full snapshots for exact 5-second atomic Undo across single and batch edits.
 */
class LibraryFixMatchManager(
    private val database: WallDatabase,
    private val tmdbProvider: TmdbProvider,
    private val metadataPluginProvider: MetadataPluginProvider? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onPrefetchPoster: (suspend (String) -> Unit)? = null,
) {
    /**
     * Progressive Fix Match search (`P7 R1 #4`):
     * - Queries TMDB and all enabled metadata plugins **in parallel** (plugins share a total wall-clock
     *   budget of [totalPluginBudgetMs], default 10 s).
     * - Emits TMDB candidates **immediately** as soon as TMDB responds without waiting for slow plugins.
     * - Appends each plugin's deduplicated candidates below TMDB as they arrive (never reordering
     *   already-emitted rows under the ray).
     * - When TMDB is offline/key-missing/rejected, emits plugin candidates as soon as the first
     *   non-empty plugin responds; only emits the TMDB error if all plugins also return nothing.
     */
    fun searchCandidatesFlow(
        rawQuery: String,
        kind: TitleKind,
        maxResults: Int = MAX_SEARCH_CANDIDATES,
        totalPluginBudgetMs: Long = MetadataPluginProvider.FIX_MATCH_TOTAL_BUDGET_MS,
    ): Flow<FixMatchSearchResult> = channelFlow {
        val (cleanTitle, year) = FixMatchQueryHelper.splitQueryAndYear(rawQuery)
        if (cleanTitle.isEmpty()) {
            send(FixMatchSearchResult.Success(emptyList()))
            return@channelFlow
        }
        val lang = tmdbProvider.currentLanguage()
        val hasTmdbKey = tmdbProvider.client.config.effectiveApiKey().isNotEmpty()
        val pluginProvider = metadataPluginProvider

        val tmdbDeferred = async {
            if (!hasTmdbKey) {
                FixMatchSearchResult.KeyMissing
            } else {
                suspend fun runQuery(q: String, y: Int?): TmdbLookupOutcome<List<TmdbSearchCandidate>> =
                    if (kind == TitleKind.MOVIE) tmdbProvider.searchMovies(q, y, lang)
                    else tmdbProvider.searchTv(q, y, lang)

                var outcome = runQuery(cleanTitle, year)
                if (year != null && outcome is TmdbLookupOutcome.Found && outcome.value.isEmpty()) {
                    val fallback = runQuery(cleanTitle, null)
                    if (fallback is TmdbLookupOutcome.Found) {
                        outcome = fallback
                    }
                }
                when (outcome) {
                    is TmdbLookupOutcome.Found -> {
                        val mapped = outcome.value.take(maxResults).map { c ->
                            FixMatchCandidate(
                                tmdbId = c.id,
                                kind = c.kind,
                                title = c.title,
                                originalTitle = c.originalTitle,
                                year = c.year,
                                genres = TmdbGenreNames.localized(c.genreIds, lang),
                                overview = c.overview,
                                posterPath = c.posterPath,
                            )
                        }
                        FixMatchSearchResult.Success(mapped)
                    }
                    TmdbLookupOutcome.NotFound -> FixMatchSearchResult.Success(emptyList())
                    TmdbLookupOutcome.Unavailable -> {
                        when {
                            tmdbProvider.client.config.effectiveApiKey().isEmpty() -> FixMatchSearchResult.KeyMissing
                            tmdbProvider.client.status.value is TmdbStatus.KeyRejected -> FixMatchSearchResult.KeyRejected
                            else -> FixMatchSearchResult.OfflineOrError
                        }
                    }
                }
            }
        }

        // Start parallel plugin queries immediately and feed each arriving batch (with plugin rank) into an unbounded channel
        val activePluginProvider = pluginProvider?.takeIf { it.hasActivePlugins() }
        val pluginChannel = Channel<IndexedValue<List<FixMatchCandidate>>>(Channel.UNLIMITED)
        val pluginsDone = java.util.concurrent.atomic.AtomicBoolean(activePluginProvider == null)
        val pluginProducer = launch {
            try {
                if (activePluginProvider != null) {
                    activePluginProvider.searchForFixMatchIndexedFlow(
                        query = cleanTitle,
                        year = year,
                        kind = kind,
                        language = lang.code,
                        totalBudgetMs = totalPluginBudgetMs,
                    ).collect { batch ->
                        pluginChannel.trySend(batch)
                    }
                }
            } finally {
                pluginsDone.set(true)
                pluginChannel.close()
            }
        }

        // Wait for TMDB first so TMDB results ALWAYS lead and appear immediately upon arrival
        val tmdbResult = tmdbDeferred.await()
        val seenKeys = LinkedHashSet<String>()
        val merged = ArrayList<FixMatchCandidate>()
        var emittedSuccess = false
        var lastEmittedPending = false

        if (tmdbResult is FixMatchSearchResult.Success) {
            for (c in tmdbResult.candidates) {
                if (seenKeys.add(c.titleKey)) {
                    merged += c
                }
            }
            // Also drain any plugin batches that ALREADY arrived while TMDB was in flight,
            // preserving Settings plugin order among simultaneously available batches.
            val readyBatches = ArrayList<IndexedValue<List<FixMatchCandidate>>>()
            while (true) {
                val ready = pluginChannel.tryReceive().getOrNull() ?: break
                readyBatches += ready
            }
            readyBatches.sortBy { it.index }
            for (batch in readyBatches) {
                for (pc in batch.value) {
                    if (seenKeys.add(pc.titleKey)) {
                        merged += pc
                    }
                }
            }
            val pendingNow = !pluginsDone.get()
            send(FixMatchSearchResult.Success(merged.toList(), pluginsPending = pendingNow))
            emittedSuccess = true
            lastEmittedPending = pendingNow
        }

        // Stream remaining plugin batches as they finish within the shared total budget;
        // batches arriving together are ordered by Settings priority while previously shown rows never jump.
        while (true) {
            val first = pluginChannel.receiveCatching().getOrNull() ?: break
            val wave = ArrayList<IndexedValue<List<FixMatchCandidate>>>()
            wave += first
            while (true) {
                val extra = pluginChannel.tryReceive().getOrNull() ?: break
                wave += extra
            }
            wave.sortBy { it.index }
            var addedAny = false
            for (batch in wave) {
                for (pc in batch.value) {
                    if (seenKeys.add(pc.titleKey)) {
                        merged += pc
                        addedAny = true
                    }
                }
            }
            if (addedAny) {
                val pendingNow = !pluginsDone.get()
                send(FixMatchSearchResult.Success(merged.toList(), pluginsPending = pendingNow))
                emittedSuccess = true
                lastEmittedPending = pendingNow
            }
        }
        pluginProducer.join()

        if (!emittedSuccess) {
            send(tmdbResult)
        } else if (lastEmittedPending) {
            send(FixMatchSearchResult.Success(merged.toList(), pluginsPending = false))
        }
    }.flowOn(ioDispatcher)

    suspend fun searchCandidates(
        rawQuery: String,
        kind: TitleKind,
        maxResults: Int = MAX_SEARCH_CANDIDATES,
        totalPluginBudgetMs: Long = MetadataPluginProvider.FIX_MATCH_TOTAL_BUDGET_MS,
    ): FixMatchSearchResult = searchCandidatesFlow(
        rawQuery = rawQuery,
        kind = kind,
        maxResults = maxResults,
        totalPluginBudgetMs = totalPluginBudgetMs,
    ).last()

    suspend fun lookupByTmdbId(
        rawDigits: String,
        kind: TitleKind,
    ): FixMatchIdLookupResult = withContext(ioDispatcher) {
        val cleanId = rawDigits.filter { it.isDigit() }
        if (cleanId.isEmpty()) return@withContext FixMatchIdLookupResult.NotFound
        if (tmdbProvider.client.config.effectiveApiKey().isEmpty()) {
            return@withContext FixMatchIdLookupResult.KeyMissing
        }
        val lang = tmdbProvider.currentLanguage()
        val outcome = if (kind == TitleKind.MOVIE) {
            tmdbProvider.getMovieDetail(cleanId, lang)
        } else {
            tmdbProvider.getTvDetail(cleanId, lang)
        }
        when (outcome) {
            is TmdbLookupOutcome.Found -> {
                val d = outcome.value
                FixMatchIdLookupResult.Found(
                    FixMatchCandidate(
                        tmdbId = d.id,
                        kind = d.kind,
                        title = d.title,
                        originalTitle = d.originalTitle,
                        year = d.year,
                        genres = d.genres,
                        overview = d.overview,
                        posterPath = d.posterPath,
                        detail = d,
                    ),
                )
            }
            TmdbLookupOutcome.NotFound -> FixMatchIdLookupResult.NotFound
            TmdbLookupOutcome.Unavailable -> {
                when {
                    tmdbProvider.client.config.effectiveApiKey().isEmpty() -> FixMatchIdLookupResult.KeyMissing
                    tmdbProvider.client.status.value is TmdbStatus.KeyRejected -> FixMatchIdLookupResult.KeyRejected
                    else -> FixMatchIdLookupResult.OfflineOrError
                }
            }
        }
    }

    /**
     * Finds eligible unlocked sibling files for `"一起改"`:
     * - When [targetFile] has a `titleKey`: all other active, unlocked files in the SAME `sourceId`
     *   with the SAME `titleKey` (`09-infuse-home.md:318`).
     * - When [targetFile] has `titleKey == null` (unmatched / other): active, unlocked files in the
     *   SAME `sourceId` and SAME `folderPath` sharing the same normalized `parsedTitle`.
     */
    suspend fun findBatchScope(targetFile: LibraryFileEntity): FixMatchBatchScope = withContext(ioDispatcher) {
        val fileDao = database.libraryFiles()
        val freshTarget = fileDao.get(targetFile.sourceId, targetFile.itemId) ?: targetFile
        val currentKey = freshTarget.titleKey
        val siblings: List<LibraryFileEntity> = if (currentKey != null) {
            fileDao.listSameSourceUnlockedByTitleKey(freshTarget.sourceId, currentKey)
                .filter { it.itemId != freshTarget.itemId && !it.locked && it.missingSince == null }
        } else {
            val normTitle = TitleNormalizer.normalizeForMatch(freshTarget.parsedTitle)
            if (normTitle.isEmpty()) {
                emptyList()
            } else {
                fileDao.listByFolder(freshTarget.sourceId, freshTarget.folderPath).filter { row ->
                    row.itemId != freshTarget.itemId &&
                        row.titleKey == null &&
                        !row.locked &&
                        row.missingSince == null &&
                        TitleNormalizer.normalizeForMatch(row.parsedTitle) == normTitle
                }
            }
        }
        val commonFolder = if (siblings.isNotEmpty() && siblings.all { it.folderPath == freshTarget.folderPath }) {
            freshTarget.folderPath.trim('/').takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val commonSeason = freshTarget.season?.takeIf { s ->
            s > 0 && siblings.isNotEmpty() && siblings.all { it.season == s }
        }
        FixMatchBatchScope(
            targetFile = freshTarget,
            siblingFiles = siblings,
            commonFolderPath = commonFolder,
            commonSeason = commonSeason,
        )
    }

    /**
     * Fetches full TMDB detail (+ required seasons for series), then atomically updates the target
     * file (and optional unlocked same-source siblings), upserts work/season/episode/people rows,
     * merges `title_prefs` when `titleKey` changes, and returns an exact [FixMatchUndoToken].
     *
     * Never modifies `watch_progress`, `.nfo` files, or media files.
     */
    suspend fun applyMatch(
        targetFile: LibraryFileEntity,
        candidate: FixMatchCandidate,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult = withContext(ioDispatcher) {
        if (candidate.isFromPlugin) {
            return@withContext applyPluginMatch(targetFile, candidate, applyToSiblings)
        }
        val lang = tmdbProvider.currentLanguage()
        val detail: TmdbWorkDetail = candidate.detail ?: when (
            val out = if (candidate.kind == TitleKind.MOVIE) {
                tmdbProvider.getMovieDetail(candidate.tmdbId, lang)
            } else {
                tmdbProvider.getTvDetail(candidate.tmdbId, lang)
            }
        ) {
            is TmdbLookupOutcome.Found -> out.value
            TmdbLookupOutcome.NotFound -> return@withContext FixMatchApplyResult.NotFound
            TmdbLookupOutcome.Unavailable -> return@withContext FixMatchApplyResult.Unavailable
        }

        val fileDao = database.libraryFiles()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()

        val scope = if (applyToSiblings) {
            findBatchScope(targetFile)
        } else {
            val fresh = fileDao.get(targetFile.sourceId, targetFile.itemId)
                ?: return@withContext FixMatchApplyResult.NotFound
            FixMatchBatchScope(fresh, emptyList(), null)
        }

        val plannedKeys = buildList {
            add(scope.targetFile.sourceId to scope.targetFile.itemId)
            if (applyToSiblings) {
                for (sib in scope.siblingFiles) {
                    add(sib.sourceId to sib.itemId)
                }
            }
        }

        // Pre-compute required seasons & fetch TMDB season details BEFORE opening Room transaction
        val newTitleKey = if (detail.kind == TitleKind.MOVIE) {
            TitleKeys.tmdbMovie(detail.id)
        } else {
            TitleKeys.tmdbTv(detail.id)
        }
        val episodeAssignments = HashMap<Pair<String, String>, Triple<Int?, Int?, Int?>>()
        val neededSeasons = LinkedHashSet<Int>()
        if (detail.kind == TitleKind.SERIES) {
            val candidateRows = buildList {
                add(scope.targetFile)
                if (applyToSiblings) addAll(scope.siblingFiles)
            }
            for (row in candidateRows) {
                val (s, e, eEnd) = resolveSeriesNumbersForFile(row)
                episodeAssignments[row.sourceId to row.itemId] = Triple(s, e, eEnd)
                if (s != null) neededSeasons += s
            }
        }

        val fetchedSeasons = HashMap<Int, TmdbSeasonDetail>()
        if (detail.kind == TitleKind.SERIES) {
            for (sn in neededSeasons) {
                val sOut = tmdbProvider.getTvSeason(detail.id, sn, lang)
                if (sOut is TmdbLookupOutcome.Found) {
                    fetchedSeasons[sn] = sOut.value
                }
            }
        }

        val now = clock()
        var appliedResult: FixMatchApplyResult.Applied? = null
        var posterToPrefetch: String? = null

        database.withTransaction {
            val freshTarget = fileDao.get(scope.targetFile.sourceId, scope.targetFile.itemId)
                ?: return@withTransaction
            val lockedRowsToUpdate = ArrayList<LibraryFileEntity>(plannedKeys.size)
            lockedRowsToUpdate += freshTarget
            if (applyToSiblings) {
                for ((sid, iid) in plannedKeys.drop(1)) {
                    val row = fileDao.get(sid, iid) ?: continue
                    // Re-verify invariants inside transaction: same source, active, unlocked!
                    if (row.sourceId == freshTarget.sourceId && !row.locked && row.missingSince == null) {
                        lockedRowsToUpdate += row
                    }
                }
            }

            val previousFiles = lockedRowsToUpdate.toList()
            val oldTitleKeys = previousFiles.mapNotNull { it.titleKey }.distinct()
            val allPrefKeys = (oldTitleKeys + newTitleKey).distinct()
            val previousPrefs = LinkedHashMap<String, TitlePrefsEntity?>(allPrefKeys.size)
            for (k in allPrefKeys) {
                previousPrefs[k] = prefsDao.get(k)
            }

            val updatedFiles = previousFiles.map { row ->
                val (s, e, eEnd) = if (detail.kind == TitleKind.SERIES) {
                    episodeAssignments[row.sourceId to row.itemId] ?: resolveSeriesNumbersForFile(row)
                } else {
                    Triple(null, null, null)
                }
                row.copy(
                    titleKey = newTitleKey,
                    season = s,
                    episode = e,
                    episodeEnd = eEnd,
                    matchState = MatchState.MATCHED.name,
                    matchSource = MatchSource.USER.name,
                    confidence = MatchScorer.CONFIDENCE_EXACT_ID,
                    locked = true,
                )
            }

            val existingTitle = titleDao.get(newTitleKey)
            val existingPeople = titleDao.listPeople(newTitleKey)
            val existingSeasons = titleDao.listSeasons(newTitleKey)
            val existingEpisodes = titleDao.listEpisodes(newTitleKey)
            val targetTitleSnapshot = FixMatchTitleSnapshot(
                titleKey = newTitleKey,
                title = existingTitle,
                people = existingPeople,
                seasons = existingSeasons,
                episodes = existingEpisodes,
            )

            // When merging into an existing NFO-curated work, preserve its NFO & sidecar fields
            // and only backfill missing fields from TMDB (matching LibraryScanner's preserveNfo rule).
            val preserveNfo = existingTitle != null && existingTitle.provider == NfoProvider.PROVIDER_NFO
            val sidecarPoster = existingTitle?.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val sidecarBackdrop = existingTitle?.backdropUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val minFirstSeen = updatedFiles.minOf { it.firstSeenAt }
            val maxFirstSeen = updatedFiles.maxOf { it.firstSeenAt }
            val mergedTitle = if (preserveNfo) {
                TitleEntity(
                    titleKey = newTitleKey,
                    kind = detail.kind.name,
                    tmdbId = detail.id,
                    imdbId = existingTitle.imdbId ?: detail.imdbId,
                    title = existingTitle.title.takeIf { it.isNotBlank() } ?: detail.title,
                    originalTitle = existingTitle.originalTitle ?: detail.originalTitle,
                    year = existingTitle.year ?: detail.year,
                    overview = existingTitle.overview?.takeIf { it.isNotBlank() } ?: detail.overview,
                    rating = existingTitle.rating ?: detail.rating,
                    voteCount = existingTitle.voteCount ?: detail.voteCount,
                    runtimeMin = existingTitle.runtimeMin ?: detail.runtimeMin,
                    genres = when {
                        existingTitle.genres != "[]" -> existingTitle.genres
                        detail.genres.isNotEmpty() -> NfoProvider.encodeGenresJson(detail.genres)
                        else -> "[]"
                    },
                    posterUrl = sidecarPoster ?: existingTitle.posterUrl ?: detail.posterPath,
                    backdropUrl = sidecarBackdrop ?: existingTitle.backdropUrl ?: detail.backdropPath,
                    status = detail.status ?: existingTitle.status,
                    seasonCount = detail.seasonCount ?: existingTitle.seasonCount,
                    language = detail.language,
                    provider = NfoProvider.PROVIDER_NFO,
                    fetchedAt = now,
                    addedAt = minOf(existingTitle.addedAt, minFirstSeen),
                    lastAddedAt = maxOf(existingTitle.lastAddedAt, maxFirstSeen),
                )
            } else {
                TmdbProvider.buildMergedTitleEntity(
                    titleKey = newTitleKey,
                    detail = detail,
                    nfo = null,
                    sidecarPosterUrl = sidecarPoster,
                    sidecarBackdropUrl = sidecarBackdrop,
                    fileAddedAt = minFirstSeen,
                    nowMs = now,
                    existing = existingTitle,
                ).copy(
                    title = detail.title.ifBlank { existingTitle?.title.orEmpty() },
                    originalTitle = detail.originalTitle ?: existingTitle?.originalTitle,
                    year = detail.year ?: existingTitle?.year,
                    overview = detail.overview?.takeIf { it.isNotBlank() } ?: existingTitle?.overview,
                    posterUrl = sidecarPoster ?: detail.posterPath ?: existingTitle?.posterUrl,
                    backdropUrl = sidecarBackdrop ?: detail.backdropPath ?: existingTitle?.backdropUrl,
                    provider = TmdbProvider.PROVIDER_TMDB,
                    addedAt = existingTitle?.let { minOf(it.addedAt, minFirstSeen) } ?: minFirstSeen,
                    lastAddedAt = existingTitle?.let { maxOf(it.lastAddedAt, maxFirstSeen) } ?: maxFirstSeen,
                )
            }

            titleDao.upsert(mergedTitle)
            if (detail.people.isNotEmpty() && !(preserveNfo && existingPeople.isNotEmpty())) {
                titleDao.replacePeople(newTitleKey, TmdbProvider.buildPeopleEntities(newTitleKey, detail, nfo = null))
            }
            if (detail.kind == TitleKind.SERIES) {
                val existingSeasonsByNum = existingSeasons.associateBy { it.season }
                val existingSidecarSeasonPosters = existingSeasons
                    .mapNotNull { s -> s.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }?.let { s.season to it } }
                    .toMap()
                val seasons = TmdbProvider.buildSeasonEntities(newTitleKey, detail, existingSidecarSeasonPosters).map { built ->
                    val prev = existingSeasonsByNum[built.season]
                    if (preserveNfo && prev != null) {
                        built.copy(
                            name = prev.name?.takeIf { it.isNotBlank() } ?: built.name,
                            posterUrl = existingSidecarSeasonPosters[built.season] ?: prev.posterUrl ?: built.posterUrl,
                            episodeCount = built.episodeCount ?: prev.episodeCount,
                        )
                    } else {
                        built
                    }
                }
                if (seasons.isNotEmpty()) {
                    titleDao.upsertSeasons(seasons)
                }
                if (fetchedSeasons.isNotEmpty()) {
                    val existingEps = existingEpisodes.associateBy { it.season to it.episode }
                    val epsToUpsert = ArrayList<TitleEpisodeEntity>()
                    for (sDetail in fetchedSeasons.values) {
                        for (ep in sDetail.episodes) {
                            val prev = existingEps[ep.season to ep.episode]
                            val prevSidecarStill = prev?.stillUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
                            val builtEp = TmdbProvider.buildEpisodeEntity(
                                titleKey = newTitleKey,
                                season = ep.season,
                                episode = ep.episode,
                                tmdbEpisode = ep,
                                epNfo = null,
                                sidecarStillUrl = prevSidecarStill,
                            )
                            if (builtEp != null && prev != null && preserveNfo) {
                                epsToUpsert += builtEp.copy(
                                    name = prev.name?.takeIf { it.isNotBlank() } ?: builtEp.name,
                                    overview = prev.overview?.takeIf { it.isNotBlank() } ?: builtEp.overview,
                                    stillUrl = prevSidecarStill ?: prev.stillUrl ?: builtEp.stillUrl,
                                    airDate = prev.airDate?.takeIf { it.isNotBlank() } ?: builtEp.airDate,
                                    runtimeMin = prev.runtimeMin ?: builtEp.runtimeMin,
                                )
                            } else if (builtEp != null) {
                                epsToUpsert += builtEp
                            }
                        }
                    }
                    if (epsToUpsert.isNotEmpty()) {
                        titleDao.upsertEpisodes(epsToUpsert)
                    }
                }
            }

            fileDao.upsertAll(updatedFiles)

            // Merge title_prefs from every oldKey that changed to newTitleKey
            for (oldKey in oldTitleKeys) {
                if (oldKey == newTitleKey) continue
                val oldPrefs = prefsDao.get(oldKey) ?: continue
                val remainingOnOld = fileDao.listActiveByTitleKey(oldKey)
                if (remainingOnOld.isEmpty()) {
                    // All files moved off oldKey -> merge preferences into newTitleKey and delete oldKey
                    prefsDao.mergeOnTitleKeyChange(oldKey, newTitleKey)
                } else if (oldPrefs.favoriteAt != null) {
                    // Partial split: keep oldKey prefs intact for remaining files, carry favorite union to newTitleKey
                    val currentNew = prefsDao.get(newTitleKey)
                    prefsDao.upsert(
                        (currentNew ?: TitlePrefsEntity(titleKey = newTitleKey)).copy(
                            favoriteAt = maxOfNotNull(currentNew?.favoriteAt, oldPrefs.favoriteAt),
                        ),
                    )
                }
            }

            posterToPrefetch = mergedTitle.posterUrl
            appliedResult = FixMatchApplyResult.Applied(
                newTitleKey = newTitleKey,
                displayTitle = mergedTitle.title.ifBlank { candidate.title },
                displayYear = mergedTitle.year ?: candidate.year,
                affectedCount = updatedFiles.size,
                kind = detail.kind,
                undoToken = FixMatchUndoToken(
                    previousFiles = previousFiles,
                    previousPrefs = previousPrefs,
                    previousTitleKey = freshTarget.titleKey,
                    newTitleKey = newTitleKey,
                    isMarkedOther = false,
                    previousTargetTitle = targetTitleSnapshot,
                ),
            )
        }

        val finalRes = appliedResult ?: return@withContext FixMatchApplyResult.NotFound
        posterToPrefetch?.takeIf { it.isNotBlank() }?.let { poster ->
            runCatching { onPrefetchPoster?.invoke(poster) }
        }
        finalRes
    }

    private suspend fun applyPluginMatch(
        targetFile: LibraryFileEntity,
        candidate: FixMatchCandidate,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult {
        val pluginId = candidate.pluginId ?: return FixMatchApplyResult.NotFound
        val pluginCandId = candidate.pluginCandidateId ?: return FixMatchApplyResult.NotFound
        val pluginName = candidate.pluginName?.takeIf { it.isNotBlank() } ?: pluginId
        val lang = tmdbProvider.currentLanguage().code

        val detail: PluginMetaDetail = candidate.pluginDetail ?: metadataPluginProvider?.fetchDetailForFixMatch(
            pluginId = pluginId,
            candidateId = pluginCandId,
            kind = candidate.kind,
            language = lang,
        ) ?: return FixMatchApplyResult.Unavailable

        val fileDao = database.libraryFiles()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()

        val scope = if (applyToSiblings) {
            findBatchScope(targetFile)
        } else {
            val fresh = fileDao.get(targetFile.sourceId, targetFile.itemId)
                ?: return FixMatchApplyResult.NotFound
            FixMatchBatchScope(fresh, emptyList(), null)
        }

        val plannedKeys = buildList {
            add(scope.targetFile.sourceId to scope.targetFile.itemId)
            if (applyToSiblings) {
                for (sib in scope.siblingFiles) {
                    add(sib.sourceId to sib.itemId)
                }
            }
        }

        val effectiveTmdb = MetadataPluginProvider.sanitizeTmdbId(detail.ids.tmdb)
            ?: MetadataPluginProvider.sanitizeTmdbId(candidate.tmdbId)
        val (newTitleKey, _) = MetadataPluginProvider.resolveTitleKey(
            pluginId = pluginId,
            candidateId = detail.id,
            kind = candidate.kind,
            tmdbIdRaw = effectiveTmdb,
        )

        val episodeAssignments = HashMap<Pair<String, String>, Triple<Int?, Int?, Int?>>()
        if (candidate.kind == TitleKind.SERIES) {
            val candidateRows = buildList {
                add(scope.targetFile)
                if (applyToSiblings) addAll(scope.siblingFiles)
            }
            for (row in candidateRows) {
                episodeAssignments[row.sourceId to row.itemId] = resolveSeriesNumbersForFile(row)
            }
        }

        val now = clock()
        var appliedResult: FixMatchApplyResult.Applied? = null
        var posterToPrefetch: String? = null

        database.withTransaction {
            val freshTarget = fileDao.get(scope.targetFile.sourceId, scope.targetFile.itemId)
                ?: return@withTransaction
            val lockedRowsToUpdate = ArrayList<LibraryFileEntity>(plannedKeys.size)
            lockedRowsToUpdate += freshTarget
            if (applyToSiblings) {
                for ((sid, iid) in plannedKeys.drop(1)) {
                    val row = fileDao.get(sid, iid) ?: continue
                    if (row.sourceId == freshTarget.sourceId && !row.locked && row.missingSince == null) {
                        lockedRowsToUpdate += row
                    }
                }
            }

            val previousFiles = lockedRowsToUpdate.toList()
            val oldTitleKeys = previousFiles.mapNotNull { it.titleKey }.distinct()
            val allPrefKeys = (oldTitleKeys + newTitleKey).distinct()
            val previousPrefs = LinkedHashMap<String, TitlePrefsEntity?>(allPrefKeys.size)
            for (k in allPrefKeys) {
                previousPrefs[k] = prefsDao.get(k)
            }

            val updatedFiles = previousFiles.map { row ->
                val (s, e, eEnd) = if (candidate.kind == TitleKind.SERIES) {
                    episodeAssignments[row.sourceId to row.itemId] ?: resolveSeriesNumbersForFile(row)
                } else {
                    Triple(null, null, null)
                }
                row.copy(
                    titleKey = newTitleKey,
                    season = s,
                    episode = e,
                    episodeEnd = eEnd,
                    matchState = MatchState.MATCHED.name,
                    matchSource = MatchSource.USER.name,
                    confidence = MatchScorer.CONFIDENCE_EXACT_ID,
                    locked = true,
                )
            }

            val existingTitle = titleDao.get(newTitleKey)
            val existingPeople = titleDao.listPeople(newTitleKey)
            val existingSeasons = titleDao.listSeasons(newTitleKey)
            val existingEpisodes = titleDao.listEpisodes(newTitleKey)
            val targetTitleSnapshot = FixMatchTitleSnapshot(
                titleKey = newTitleKey,
                title = existingTitle,
                people = existingPeople,
                seasons = existingSeasons,
                episodes = existingEpisodes,
            )

            val preserveNfo = existingTitle != null && existingTitle.provider == NfoProvider.PROVIDER_NFO
            val sidecarPoster = existingTitle?.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val sidecarBackdrop = existingTitle?.backdropUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
            val minFirstSeen = updatedFiles.minOf { it.firstSeenAt }
            val maxFirstSeen = updatedFiles.maxOf { it.firstSeenAt }
            val built = MetadataPluginProvider.buildMergedTitleEntity(
                titleKey = newTitleKey,
                kind = candidate.kind,
                pluginId = pluginId,
                pluginName = pluginName,
                detail = detail,
                language = lang,
                nfo = null,
                sidecarPosterUrl = sidecarPoster,
                sidecarBackdropUrl = sidecarBackdrop,
                fileAddedAt = minFirstSeen,
                nowMs = now,
                existing = existingTitle,
            )
            val mergedTitle = if (preserveNfo) {
                built.copy(
                    title = existingTitle.title.takeIf { it.isNotBlank() } ?: built.title,
                    originalTitle = existingTitle.originalTitle ?: built.originalTitle,
                    year = existingTitle.year ?: built.year,
                    overview = existingTitle.overview?.takeIf { it.isNotBlank() } ?: built.overview,
                    rating = existingTitle.rating ?: built.rating,
                    voteCount = existingTitle.voteCount ?: built.voteCount,
                    runtimeMin = existingTitle.runtimeMin ?: built.runtimeMin,
                    genres = if (existingTitle.genres != "[]") existingTitle.genres else built.genres,
                    posterUrl = sidecarPoster ?: existingTitle.posterUrl ?: built.posterUrl,
                    backdropUrl = sidecarBackdrop ?: existingTitle.backdropUrl ?: built.backdropUrl,
                    provider = NfoProvider.PROVIDER_NFO,
                    addedAt = minOf(existingTitle.addedAt, minFirstSeen),
                    lastAddedAt = maxOf(existingTitle.lastAddedAt, maxFirstSeen),
                )
            } else {
                built.copy(
                    addedAt = existingTitle?.let { minOf(it.addedAt, minFirstSeen) } ?: minFirstSeen,
                    lastAddedAt = existingTitle?.let { maxOf(it.lastAddedAt, maxFirstSeen) } ?: maxFirstSeen,
                )
            }

            titleDao.upsert(mergedTitle)
            if (detail.people.isNotEmpty() && !(preserveNfo && existingPeople.isNotEmpty())) {
                titleDao.replacePeople(
                    newTitleKey,
                    MetadataPluginProvider.buildPeopleEntities(newTitleKey, pluginId, detail, nfo = null),
                )
            }
            if (candidate.kind == TitleKind.SERIES) {
                val existingSeasonsByNum = existingSeasons.associateBy { it.season }
                val existingSidecarSeasonPosters = existingSeasons
                    .mapNotNull { s -> s.posterUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }?.let { s.season to it } }
                    .toMap()
                val seasons = MetadataPluginProvider.buildSeasonEntities(
                    titleKey = newTitleKey,
                    pluginId = pluginId,
                    detail = detail,
                    sidecarSeasonPosters = existingSidecarSeasonPosters,
                ).map { s ->
                    val prev = existingSeasonsByNum[s.season]
                    if (preserveNfo && prev != null) {
                        s.copy(
                            name = prev.name?.takeIf { it.isNotBlank() } ?: s.name,
                            posterUrl = existingSidecarSeasonPosters[s.season] ?: prev.posterUrl ?: s.posterUrl,
                            episodeCount = s.episodeCount ?: prev.episodeCount,
                        )
                    } else {
                        s
                    }
                }
                if (seasons.isNotEmpty()) {
                    titleDao.upsertSeasons(seasons)
                }

                val existingEps = existingEpisodes.associateBy { it.season to it.episode }
                val epsToUpsert = ArrayList<TitleEpisodeEntity>()
                for (s in detail.seasons) {
                    for (ep in s.episodes) {
                        val prev = existingEps[s.season to ep.episode]
                        val prevSidecarStill = prev?.stillUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
                        val builtEp = MetadataPluginProvider.buildEpisodeEntity(
                            titleKey = newTitleKey,
                            pluginId = pluginId,
                            season = s.season,
                            episode = ep.episode,
                            pluginEpisode = ep,
                            epNfo = null,
                            sidecarStillUrl = prevSidecarStill,
                        )
                        if (builtEp != null && prev != null && preserveNfo) {
                            epsToUpsert += builtEp.copy(
                                name = prev.name?.takeIf { it.isNotBlank() } ?: builtEp.name,
                                overview = prev.overview?.takeIf { it.isNotBlank() } ?: builtEp.overview,
                                stillUrl = prevSidecarStill ?: prev.stillUrl ?: builtEp.stillUrl,
                                airDate = prev.airDate?.takeIf { it.isNotBlank() } ?: builtEp.airDate,
                                runtimeMin = prev.runtimeMin ?: builtEp.runtimeMin,
                            )
                        } else if (builtEp != null) {
                            epsToUpsert += builtEp
                        }
                    }
                }
                if (epsToUpsert.isNotEmpty()) {
                    titleDao.upsertEpisodes(epsToUpsert)
                }
            }

            fileDao.upsertAll(updatedFiles)

            for (oldKey in oldTitleKeys) {
                if (oldKey == newTitleKey) continue
                val oldPrefs = prefsDao.get(oldKey) ?: continue
                val remainingOnOld = fileDao.listActiveByTitleKey(oldKey)
                if (remainingOnOld.isEmpty()) {
                    prefsDao.mergeOnTitleKeyChange(oldKey, newTitleKey)
                } else if (oldPrefs.favoriteAt != null) {
                    val currentNew = prefsDao.get(newTitleKey)
                    prefsDao.upsert(
                        (currentNew ?: TitlePrefsEntity(titleKey = newTitleKey)).copy(
                            favoriteAt = maxOfNotNull(currentNew?.favoriteAt, oldPrefs.favoriteAt),
                        ),
                    )
                }
            }

            posterToPrefetch = mergedTitle.posterUrl
            appliedResult = FixMatchApplyResult.Applied(
                newTitleKey = newTitleKey,
                displayTitle = mergedTitle.title.ifBlank { candidate.title },
                displayYear = mergedTitle.year ?: candidate.year,
                affectedCount = updatedFiles.size,
                kind = candidate.kind,
                undoToken = FixMatchUndoToken(
                    previousFiles = previousFiles,
                    previousPrefs = previousPrefs,
                    previousTitleKey = freshTarget.titleKey,
                    newTitleKey = newTitleKey,
                    isMarkedOther = false,
                    previousTargetTitle = targetTitleSnapshot,
                ),
            )
        }

        val finalRes = appliedResult ?: return FixMatchApplyResult.NotFound
        posterToPrefetch?.takeIf { it.isNotBlank() }?.let { poster ->
            runCatching { onPrefetchPoster?.invoke(poster) }
        }
        return finalRes
    }

    /**
     * Marks the target file (and optional unlocked same-source siblings) as `"不是影视，只用文件名"`:
     * `titleKey = null`, `matchState = OTHER`, `matchSource = USER`, `locked = true`.
     * Moves it to `"其他视频"`, removes it from Settings `"没认出的"`, and never touches `watch_progress`.
     */
    suspend fun markAsOther(
        targetFile: LibraryFileEntity,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult = withContext(ioDispatcher) {
        val fileDao = database.libraryFiles()
        val scope = if (applyToSiblings) {
            findBatchScope(targetFile)
        } else {
            val fresh = fileDao.get(targetFile.sourceId, targetFile.itemId)
                ?: return@withContext FixMatchApplyResult.NotFound
            FixMatchBatchScope(fresh, emptyList(), null)
        }

        var result: FixMatchApplyResult.Applied? = null
        database.withTransaction {
            val freshTarget = fileDao.get(scope.targetFile.sourceId, scope.targetFile.itemId)
                ?: return@withTransaction
            val rows = ArrayList<LibraryFileEntity>(1 + scope.siblingFiles.size)
            rows += freshTarget
            if (applyToSiblings) {
                for (sib in scope.siblingFiles) {
                    val latest = fileDao.get(sib.sourceId, sib.itemId) ?: continue
                    if (latest.sourceId == freshTarget.sourceId && !latest.locked && latest.missingSince == null) {
                        rows += latest
                    }
                }
            }
            val previousFiles = rows.toList()
            val updated = previousFiles.map { row ->
                row.copy(
                    titleKey = null,
                    season = null,
                    episode = null,
                    episodeEnd = null,
                    matchState = MatchState.OTHER.name,
                    matchSource = MatchSource.USER.name,
                    confidence = MatchScorer.CONFIDENCE_EXACT_ID,
                    locked = true,
                )
            }
            fileDao.upsertAll(updated)
            result = FixMatchApplyResult.Applied(
                newTitleKey = null,
                displayTitle = freshTarget.parsedTitle.ifBlank { SidecarMatcher.stemOf(freshTarget.fileName) },
                displayYear = null,
                affectedCount = updated.size,
                kind = null,
                undoToken = FixMatchUndoToken(
                    previousFiles = previousFiles,
                    previousPrefs = emptyMap(),
                    previousTitleKey = freshTarget.titleKey,
                    newTitleKey = null,
                    isMarkedOther = true,
                ),
            )
        }
        result ?: FixMatchApplyResult.NotFound
    }

    /**
     * Loads live episode name (from Room or TMDB season lookup) and existing files already mapped
     * to `(file.titleKey, season, episode)` so `#epnum` can display both preview and conflict notice.
     */
    suspend fun previewEpisodeAdjustment(
        file: LibraryFileEntity,
        season: Int,
        episode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchEpisodePreview = withContext(ioDispatcher) {
        val titleKey = file.titleKey
            ?: return@withContext FixMatchEpisodePreview(season, episode, null, emptyList())
        val titleDao = database.titles()
        val fileDao = database.libraryFiles()

        var epName = titleDao.listEpisodes(titleKey)
            .firstOrNull { it.season == season && it.episode == episode }
            ?.name?.takeIf { it.isNotBlank() }

        if (epName == null && titleKey.startsWith("tmdb:tv:")) {
            val tvId = titleKey.removePrefix("tmdb:tv:")
            val cached = if (seasonCache != null && season in seasonCache) {
                seasonCache[season]
            } else {
                val fetched = (tmdbProvider.getTvSeason(tvId, season) as? TmdbLookupOutcome.Found)?.value
                seasonCache?.put(season, fetched)
                fetched
            }
            epName = cached?.episodes?.firstOrNull { it.episode == episode }?.name?.takeIf { it.isNotBlank() }
        }

        val conflicts = fileDao.listActiveByTitleKey(titleKey).filter { other ->
            other.season == season &&
                other.episode == episode &&
                !(other.sourceId == file.sourceId && other.itemId == file.itemId)
        }
        FixMatchEpisodePreview(
            season = season,
            episode = episode,
            episodeName = epName,
            existingFiles = conflicts,
        )
    }

    /**
     * Updates a series episode file's `(season, episode)` with `locked = true, matchSource = USER`.
     * If another file already occupies `(titleKey, newSeason, newEpisode)`, both remain active so
     * [LibrarySeriesResolver] automatically surfaces them as multiple versions of that episode.
     * Watch progress (`watch_progress`) is untouched and stays bound to `(sourceId, itemId)`.
     */
    suspend fun adjustEpisodeNumber(
        file: LibraryFileEntity,
        newSeason: Int,
        newEpisode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchApplyResult = withContext(ioDispatcher) {
        if (newSeason < 0 || newEpisode < 1) return@withContext FixMatchApplyResult.NotFound
        val fileDao = database.libraryFiles()
        val titleDao = database.titles()

        val initial = fileDao.get(file.sourceId, file.itemId) ?: return@withContext FixMatchApplyResult.NotFound
        val titleKey = initial.titleKey ?: return@withContext FixMatchApplyResult.NotFound

        // Fetch TMDB season metadata if missing in Room so the episode card gets its real name/still
        var fetchedSeason: TmdbSeasonDetail? = null
        if (titleKey.startsWith("tmdb:tv:")) {
            val hasEp = titleDao.listEpisodes(titleKey).any { it.season == newSeason && it.episode == newEpisode }
            if (!hasEp) {
                val tvId = titleKey.removePrefix("tmdb:tv:")
                fetchedSeason = if (seasonCache != null && newSeason in seasonCache) {
                    seasonCache[newSeason]
                } else {
                    (tmdbProvider.getTvSeason(tvId, newSeason) as? TmdbLookupOutcome.Found)?.value.also {
                        seasonCache?.put(newSeason, it)
                    }
                }
            }
        }

        var applied: FixMatchApplyResult.Applied? = null
        database.withTransaction {
            val latest = fileDao.get(file.sourceId, file.itemId) ?: return@withTransaction
            val previousFiles = listOf(latest)
            val existingTitle = titleDao.get(titleKey)
            val existingEpisodes = titleDao.listEpisodes(titleKey)
            val targetTitleSnapshot = if (fetchedSeason != null) {
                FixMatchTitleSnapshot(
                    titleKey = titleKey,
                    title = existingTitle,
                    people = titleDao.listPeople(titleKey),
                    seasons = titleDao.listSeasons(titleKey),
                    episodes = existingEpisodes,
                )
            } else {
                null
            }
            val preserveNfo = existingTitle != null && existingTitle.provider == NfoProvider.PROVIDER_NFO
            val updated = latest.copy(
                season = newSeason,
                episode = newEpisode,
                episodeEnd = null,
                matchSource = MatchSource.USER.name,
                confidence = MatchScorer.CONFIDENCE_EXACT_ID,
                locked = true,
            )
            fileDao.upsert(updated)

            val sDetail = fetchedSeason
            if (sDetail != null) {
                val existingEps = existingEpisodes.associateBy { it.season to it.episode }
                val toUpsert = sDetail.episodes.mapNotNull { ep ->
                    val prev = existingEps[ep.season to ep.episode]
                    val prevSidecarStill = prev?.stillUrl?.takeIf { SidecarArtLocator.isSidecarUrl(it) }
                    val built = TmdbProvider.buildEpisodeEntity(
                        titleKey = titleKey,
                        season = ep.season,
                        episode = ep.episode,
                        tmdbEpisode = ep,
                        epNfo = null,
                        sidecarStillUrl = prevSidecarStill,
                    )
                    if (built != null && prev != null && preserveNfo) {
                        built.copy(
                            name = prev.name?.takeIf { it.isNotBlank() } ?: built.name,
                            overview = prev.overview?.takeIf { it.isNotBlank() } ?: built.overview,
                            stillUrl = prevSidecarStill ?: prev.stillUrl ?: built.stillUrl,
                            airDate = prev.airDate?.takeIf { it.isNotBlank() } ?: built.airDate,
                            runtimeMin = prev.runtimeMin ?: built.runtimeMin,
                        )
                    } else {
                        built
                    }
                }
                if (toUpsert.isNotEmpty()) {
                    titleDao.upsertEpisodes(toUpsert)
                }
            }

            val workTitle = existingTitle?.title ?: latest.parsedTitle
            applied = FixMatchApplyResult.Applied(
                newTitleKey = titleKey,
                displayTitle = workTitle,
                displayYear = null,
                affectedCount = 1,
                kind = TitleKind.SERIES,
                adjustedSeason = newSeason,
                adjustedEpisode = newEpisode,
                undoToken = FixMatchUndoToken(
                    previousFiles = previousFiles,
                    previousPrefs = emptyMap(),
                    previousTitleKey = titleKey,
                    newTitleKey = titleKey,
                    isMarkedOther = false,
                    isEpisodeAdjust = true,
                    previousTargetTitle = targetTitleSnapshot,
                ),
            )
        }
        applied ?: FixMatchApplyResult.NotFound
    }

    /**
     * Atomically restores ONLY the mapping fields on all snapshotted `library_files` (preserving
     * any concurrent scan/playback updates to `lastSeenAt`, `sizeBytes`, `durationMs`, etc.),
     * restores `title_prefs`, and restores (or deletes if newly created) the target work's
     * `titles` / `title_people` / `title_seasons` / `title_episodes`.
     */
    suspend fun undo(token: FixMatchUndoToken) = withContext(ioDispatcher) {
        val fileDao = database.libraryFiles()
        val titleDao = database.titles()
        val prefsDao = database.titlePrefs()
        database.withTransaction {
            for (prev in token.previousFiles) {
                val current = fileDao.get(prev.sourceId, prev.itemId) ?: continue
                fileDao.upsert(
                    current.copy(
                        titleKey = prev.titleKey,
                        season = prev.season,
                        episode = prev.episode,
                        episodeEnd = prev.episodeEnd,
                        matchState = prev.matchState,
                        matchSource = prev.matchSource,
                        confidence = prev.confidence,
                        locked = prev.locked,
                    ),
                )
            }
            for ((key, prevPref) in token.previousPrefs) {
                if (prevPref != null) {
                    prefsDao.upsert(prevPref)
                } else {
                    prefsDao.delete(key)
                }
            }
            token.previousTargetTitle?.let { snap ->
                if (snap.title == null) {
                    if (fileDao.listActiveByTitleKey(snap.titleKey).isEmpty()) {
                        titleDao.deleteTitleAndChildren(snap.titleKey)
                    }
                } else {
                    titleDao.upsert(snap.title)
                    titleDao.replacePeople(snap.titleKey, snap.people)
                    titleDao.replaceSeasons(snap.titleKey, snap.seasons)
                    titleDao.replaceEpisodes(snap.titleKey, snap.episodes)
                }
            }
        }
    }

    private fun resolveSeriesNumbersForFile(row: LibraryFileEntity): Triple<Int?, Int?, Int?> {
        if (row.season != null && row.episode != null) {
            return Triple(row.season, row.episode, row.episodeEnd)
        }
        val parsed = FileNameParser.parse(row.fileName, row.folderPath)
        val season = row.season ?: parsed.season ?: 1
        val episode = row.episode ?: parsed.episode ?: parsed.episodeCandidate ?: 1
        val epEnd = row.episodeEnd ?: parsed.episodeEnd
        return Triple(season, episode, epEnd)
    }

    private fun maxOfNotNull(a: Long?, b: Long?): Long? = when {
        a != null && b != null -> maxOf(a, b)
        a != null -> a
        else -> b
    }

    companion object {
        const val MAX_SEARCH_CANDIDATES = 5
    }
}
