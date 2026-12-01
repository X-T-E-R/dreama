package com.limelight.local.library

import com.limelight.local.media.WallDatabase
import kotlinx.coroutines.flow.Flow

/**
 * Stateless, single-predicate read engine over [WallDatabase] v6 for merged library filtering,
 * bidirectional sorting, reactive count observation, out-of-window membership verification,
 * dynamic facets, and cross-section quick search.
 *
 * Shared directly by UI and remote consumers (`WallModel`, `SearchScreen`, and `:9978` `PhoneRemoteServer`)
 * without holding any UI state, mutable session, or shared cancellation scope.
 */
class LibraryQueryEngine(
    private val db: WallDatabase,
) {
    private val titleDao: TitleDao get() = db.titles()
    private val fileDao: LibraryFileDao get() = db.libraryFiles()

    /** Loads one page of filtered and sorted movies or series using [LibraryQueryBuilder]. */
    suspend fun loadFilteredTitlesPage(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): List<LibraryTitleCardRow> {
        if (limit <= 0) return emptyList()
        val query = LibraryQueryBuilder.buildFilteredTitlesPageQuery(kind, spec, limit, offset)
        return titleDao.queryFilteredTitlesRaw(query)
    }

    /**
     * Observes the total count of active titles matching [kind] + [spec].
     *
     * Intentionally does NOT apply `.distinctUntilChanged()`: Room re-emits on every change to
     * `titles`, `library_files`, `title_genres`, `title_people`, `title_prefs`, or `watch_progress`
     * so [LibraryPaginatedFeed] triggers bounded live refresh even on same-count replacements
     * (e.g., finishing one unwatched work while another enters the library).
     */
    fun observeFilteredTitlesCount(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): Flow<Int> {
        val query = LibraryQueryBuilder.buildFilteredTitlesCountQuery(kind, spec)
        return titleDao.observeFilteredTitlesCountRaw(query)
    }

    /**
     * Authoritative out-of-window membership check for [candidateKeys] under the EXACT SAME
     * predicate as [loadFilteredTitlesPage] and [observeFilteredTitlesCount].
     *
     * Dynamically chunks [candidateKeys] using [LibraryQueryBuilder.computeCandidateChunkSize] so
     * total bind parameters never exceed [LibraryQueryBuilder.MAX_SQLITE_BIND_ARGS] (900).
     */
    suspend fun findMatchingTitleKeys(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        candidateKeys: Collection<String>,
    ): Set<String> {
        if (candidateKeys.isEmpty()) return emptySet()
        val distinctKeys = candidateKeys.distinct()
        val fixedBindings = LibraryQueryBuilder.countFixedBindingsForTitles(kind, spec)
        val chunkSize = LibraryQueryBuilder.computeCandidateChunkSize(fixedBindings, bindingsPerKey = 1)
        val matched = LinkedHashSet<String>(distinctKeys.size)
        for (chunk in distinctKeys.chunked(chunkSize)) {
            val query = LibraryQueryBuilder.buildMatchingTitleKeysQuery(kind, spec, chunk)
            matched.addAll(titleDao.queryFilteredTitleKeysRaw(query))
        }
        return matched
    }

    /** Loads one page of filtered and sorted Other Videos (`titleKey IS NULL`). */
    suspend fun loadFilteredOtherPage(
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): List<LibraryFileEntity> {
        if (limit <= 0 || spec.hasUnsupportedOtherFilters) return emptyList()
        val query = LibraryQueryBuilder.buildFilteredOtherPageQuery(spec, limit, offset)
        return fileDao.queryFilteredOtherRaw(query)
    }

    /**
     * Observes the total count of active Other Videos matching [spec].
     * Re-emits on any change to `library_files` or `watch_progress` without `.distinctUntilChanged()`.
     */
    fun observeFilteredOtherCount(
        spec: LibraryFilterSpec,
    ): Flow<Int> {
        val query = LibraryQueryBuilder.buildFilteredOtherCountQuery(spec)
        return fileDao.observeFilteredOtherCountRaw(query)
    }

    /**
     * Authoritative out-of-window membership check for Other Video `(sourceId, itemId)` pairs under
     * the EXACT SAME predicate as [loadFilteredOtherPage] and [observeFilteredOtherCount].
     *
     * Chunks by distinct `itemId` using the dynamic SQLite bind budget and filters the SQL result
     * against the exact requested `(sourceId, itemId)` set so identical item IDs across different
     * sources never collide.
     */
    suspend fun findMatchingOtherKeys(
        spec: LibraryFilterSpec,
        candidateCompoundKeys: Collection<Pair<String, String>>,
    ): Set<Pair<String, String>> {
        if (candidateCompoundKeys.isEmpty() || spec.hasUnsupportedOtherFilters) return emptySet()
        val requested = HashSet<Pair<String, String>>(candidateCompoundKeys.size * 2)
        val distinctItemIds = LinkedHashSet<String>(candidateCompoundKeys.size)
        for (pair in candidateCompoundKeys) {
            if (pair.first.isNotEmpty() && pair.second.isNotEmpty()) {
                requested.add(pair)
                distinctItemIds.add(pair.second)
            }
        }
        if (distinctItemIds.isEmpty()) return emptySet()

        val fixedBindings = LibraryQueryBuilder.countFixedBindingsForOther(spec)
        val chunkSize = LibraryQueryBuilder.computeCandidateChunkSize(fixedBindings, bindingsPerKey = 1)
        val matched = LinkedHashSet<Pair<String, String>>(requested.size)
        for (chunk in distinctItemIds.toList().chunked(chunkSize)) {
            val query = LibraryQueryBuilder.buildMatchingOtherKeysQuery(spec, chunk)
            for (row in fileDao.queryFilteredOtherKeysRaw(query)) {
                val pair = row.sourceId to row.itemId
                if (pair in requested) {
                    matched.add(pair)
                }
            }
        }
        return matched
    }

    /**
     * Convenience overload of [findMatchingOtherKeys] accepting [LibraryPaginatedFeed]'s
     * `"$sourceId\u0000$itemId"` encoded key format directly.
     */
    suspend fun findMatchingOtherEncodedKeys(
        spec: LibraryFilterSpec,
        encodedKeys: Collection<String>,
    ): Set<String> {
        if (encodedKeys.isEmpty() || spec.hasUnsupportedOtherFilters) return emptySet()
        val pairs = ArrayList<Pair<String, String>>(encodedKeys.size)
        for (raw in encodedKeys) {
            val sep = raw.indexOf('\u0000')
            if (sep > 0 && sep + 1 < raw.length) {
                pairs += raw.substring(0, sep) to raw.substring(sep + 1)
            }
        }
        if (pairs.isEmpty()) return emptySet()
        val matchedPairs = findMatchingOtherKeys(spec, pairs)
        if (matchedPairs.isEmpty()) return emptySet()
        return matchedPairs.mapTo(LinkedHashSet(matchedPairs.size)) { "${it.first}\u0000${it.second}" }
    }

    /** Returns genres with active works for [kind] (optionally scoped to [sourceIds]). */
    suspend fun loadAvailableGenres(
        kind: TitleKind,
        sourceIds: Set<String> = emptySet(),
    ): List<LibraryFacetCount> = loadAvailableGenres(
        kind = kind,
        spec = LibraryFilterSpec(sourceIds = sourceIds),
    )

    /**
     * Returns genres with active works for [kind] under [spec].
     * Because all predicates in [spec] (including selected genres in AND mode) apply, clicking any
     * returned genre is guaranteed to produce a non-empty result.
     */
    suspend fun loadAvailableGenres(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): List<LibraryFacetCount> {
        val query = LibraryQueryBuilder.buildAvailableGenresQuery(kind, spec)
        return titleDao.queryFacetCountsRaw(query)
    }

    /** Returns non-empty year/decade buckets for [kind] (optionally scoped to [sourceIds]). */
    suspend fun loadAvailableYearBuckets(
        kind: TitleKind,
        sourceIds: Set<String> = emptySet(),
    ): List<LibraryYearBucket> = loadAvailableYearBuckets(
        kind = kind,
        spec = LibraryFilterSpec(sourceIds = sourceIds),
    )

    /** Returns non-empty year/decade buckets for [kind] scoped by all non-year predicates in [spec]. */
    suspend fun loadAvailableYearBuckets(
        kind: TitleKind,
        spec: LibraryFilterSpec,
    ): List<LibraryYearBucket> {
        val query = LibraryQueryBuilder.buildAvailableYearCountsQuery(kind, spec)
        return LibraryQueryBuilder.bucketYearCounts(titleDao.queryYearCountsRaw(query))
    }

    /** Returns non-empty year/decade buckets for Other Videos (optionally scoped to [sourceIds]). */
    suspend fun loadAvailableOtherYearBuckets(
        sourceIds: Set<String> = emptySet(),
    ): List<LibraryYearBucket> = loadAvailableOtherYearBuckets(
        spec = LibraryFilterSpec(sourceIds = sourceIds),
    )

    /** Returns non-empty year/decade buckets for Other Videos scoped by all non-year predicates in [spec]. */
    suspend fun loadAvailableOtherYearBuckets(
        spec: LibraryFilterSpec,
    ): List<LibraryYearBucket> {
        if (spec.hasUnsupportedOtherFilters) return emptyList()
        val query = LibraryQueryBuilder.buildAvailableOtherYearCountsQuery(spec)
        return LibraryQueryBuilder.bucketYearCounts(fileDao.queryOtherYearCountsRaw(query))
    }

    /**
     * Stateless cross-section search across Movies, Series, and Other Videos for Global Search
     * (even with zero plugins installed) and `:9978` Phone Remote.
     *
     * Returns an empty result when both [query] is blank and [baseSpec] has no active filters.
     */
    suspend fun searchLibrary(
        query: String,
        limitPerSection: Int = DEFAULT_QUICK_SEARCH_LIMIT,
        baseSpec: LibraryFilterSpec = LibraryFilterSpec(),
    ): LibraryQuickSearchResult {
        val normalizedQuery = query.trim()
        val effectiveSpec = baseSpec.copy(query = normalizedQuery)
        if (limitPerSection <= 0 || effectiveSpec.isDefault) {
            return LibraryQuickSearchResult(
                query = normalizedQuery,
                movies = emptyList(),
                totalMovies = 0,
                series = emptyList(),
                totalSeries = 0,
                otherVideos = emptyList(),
                totalOtherVideos = 0,
            )
        }

        val movieCount = titleDao.countFilteredTitlesRaw(
            LibraryQueryBuilder.buildFilteredTitlesCountQuery(TitleKind.MOVIE, effectiveSpec),
        )
        val movies = if (movieCount > 0) {
            loadFilteredTitlesPage(TitleKind.MOVIE, effectiveSpec, limitPerSection, offset = 0)
        } else {
            emptyList()
        }

        val seriesCount = titleDao.countFilteredTitlesRaw(
            LibraryQueryBuilder.buildFilteredTitlesCountQuery(TitleKind.SERIES, effectiveSpec),
        )
        val series = if (seriesCount > 0) {
            loadFilteredTitlesPage(TitleKind.SERIES, effectiveSpec, limitPerSection, offset = 0)
        } else {
            emptyList()
        }

        val otherCount = if (effectiveSpec.hasUnsupportedOtherFilters) {
            0
        } else {
            fileDao.countFilteredOtherRaw(LibraryQueryBuilder.buildFilteredOtherCountQuery(effectiveSpec))
        }
        val otherVideos = if (otherCount > 0) {
            loadFilteredOtherPage(effectiveSpec, limitPerSection, offset = 0)
        } else {
            emptyList()
        }

        return LibraryQuickSearchResult(
            query = normalizedQuery,
            movies = movies,
            totalMovies = movieCount,
            series = series,
            totalSeries = seriesCount,
            otherVideos = otherVideos,
            totalOtherVideos = otherCount,
        )
    }

    companion object {
        const val DEFAULT_QUICK_SEARCH_LIMIT = 24
    }
}
