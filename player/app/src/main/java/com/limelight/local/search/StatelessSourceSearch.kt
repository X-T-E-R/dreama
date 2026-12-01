package com.limelight.local.search

import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Outcome of searching a single [SearchableSource] without mutating any UI session state. */
data class SingleSourceSearchOutcome(
    val source: SearchableSource,
    val status: SearchRowStatus,
    val discoveredKinds: Set<SearchKindFilter>,
    val cacheable: Boolean,
)

/** Immutable result of a stateless concurrent one-shot search (e.g. `:9978` `/api/search`). */
data class OneShotSearchResult(
    val query: String,
    val kindFilter: SearchKindFilter,
    val sort: String? = null,
    val filters: Map<String, FilterSelection> = emptyMap(),
    val filtersTargetSourceId: String? = null,
    val rows: List<SearchSourceRow>,
    val emptySourceNames: List<String>,
    val availableKinds: Set<SearchKindFilter>,
)

/**
 * Stateless search executor shared by [SearchAggregator] and external one-shot callers
 * (such as `:9978` `/api/search`).
 *
 * Unlike [SearchAggregator], calling [searchSource] or [searchAll] holds ZERO shared
 * mutable session state and binds strictly to the caller's coroutine scope — invoking it
 * from a remote HTTP worker never cancels or overwrites an active headset search session
 *.
 */
object StatelessSourceSearch {

    /**
     * Resolves whether [source] should receive scoped [sort] and [filters].
     * Cross-source queries never broadcast one plugin's private filter dimensions to
     * unrelated plugins (P1-5): only the explicitly targeted source (or the sole source
     * in a single-source query) receives them.
     */
    fun resolveScopedSortAndFilters(
        source: SearchableSource,
        totalSourceCount: Int,
        sort: String?,
        filters: Map<String, FilterSelection>,
        filtersTargetSourceId: String?,
        filtersSpec: FiltersSpec?,
    ): Triple<String?, Map<String, FilterSelection>, FiltersSpec?> {
        val cleanSort = sort?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSort == null && filters.isEmpty()) {
            return Triple(null, emptyMap(), null)
        }
        val isTarget = when {
            filtersTargetSourceId != null -> source.sourceId == filtersTargetSourceId
            totalSourceCount == 1 -> true
            else -> false
        }
        if (!isTarget) {
            return Triple(null, emptyMap(), null)
        }
        if (filtersSpec != null && !filtersSpec.supportsSearchWithFilters) {
            return Triple(null, emptyMap(), filtersSpec)
        }
        return Triple(cleanSort, filters, filtersSpec)
    }

    /**
     * Runs a stateless single-source search (with per-source timeout, item deduplication,
     * cursor-cycle protection, local [SearchKindFilter] filtering, and bounded auto-paging).
     */
    suspend fun searchSource(
        source: SearchableSource,
        query: String,
        kindFilter: SearchKindFilter = SearchKindFilter.ALL,
        sort: String? = null,
        filters: Map<String, FilterSelection> = emptyMap(),
        filtersSpec: FiltersSpec? = null,
        respectKnownNeedsAuth: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = System::currentTimeMillis,
        sourceTimeoutMs: Long = SearchConfig.SOURCE_TIMEOUT_MS,
        minFilteredItems: Int = SearchConfig.MIN_FILTERED_ITEMS_BEFORE_STOP,
        maxAutoFilterPages: Int = SearchConfig.MAX_FILTER_AUTO_PAGES,
    ): SingleSourceSearchOutcome {
        val normalized = SearchQueryNormalizer.normalize(query)
        if (normalized.isEmpty()) {
            return SingleSourceSearchOutcome(source, SearchRowStatus.Empty, emptySet(), cacheable = false)
        }
        if (respectKnownNeedsAuth && source.knownNeedsAuth) {
            return SingleSourceSearchOutcome(source, SearchRowStatus.NeedsAuth(), emptySet(), cacheable = false)
        }
        val seenIds = LinkedHashSet<String>()
        val seenCursors = HashSet<String>()
        val discoveredKinds = LinkedHashSet<SearchKindFilter>()
        val collected = ArrayList<Item>()
        var lastValidNextCursor: String? = null

        return try {
            val completedWithinBudget = withTimeoutOrNull(sourceTimeoutMs) {
                var cursor: String? = null
                var autoExtraPages = 0

                while (true) {
                    val page = withContext(ioDispatcher) {
                        source.search(
                            query = normalized,
                            cursor = cursor,
                            kind = kindFilter.toPluginKind(),
                            sort = sort,
                            filters = filters,
                            filtersSpec = filtersSpec,
                        )
                    }
                    val pageDeduped = SearchAggregator.deduplicateItems(page.items)
                    for (item in pageDeduped) {
                        discoveredKinds.addAll(SearchKindFilter.filtersMatching(item))
                        if (kindFilter.matches(item) && seenIds.add(item.id)) {
                            collected += item
                        }
                    }

                    val rawNext = page.nextCursor?.takeIf { it.isNotEmpty() }
                    val validNext = if (rawNext != null && rawNext != cursor && seenCursors.add(rawNext)) {
                        rawNext
                    } else {
                        null
                    }
                    lastValidNextCursor = validNext

                    val pluginIgnoredKind = pageDeduped.any { !kindFilter.matches(it) }
                    val needMore = kindFilter != SearchKindFilter.ALL &&
                        (pluginIgnoredKind || collected.isEmpty()) &&
                        collected.size < minFilteredItems &&
                        validNext != null &&
                        autoExtraPages < maxAutoFilterPages

                    if (!needMore) break
                    cursor = validNext
                    autoExtraPages++
                }
                true
            } == true

            when {
                completedWithinBudget -> {
                    val status = if (collected.isEmpty()) {
                        SearchRowStatus.Empty
                    } else {
                        SearchRowStatus.Results(
                            items = collected.toList(),
                            nextCursor = lastValidNextCursor,
                            hasMore = lastValidNextCursor != null || collected.size > SearchConfig.ROW_PREVIEW_LIMIT,
                        )
                    }
                    SingleSourceSearchOutcome(source, status, discoveredKinds.toSet(), cacheable = true)
                }
                collected.isNotEmpty() -> {
                    SingleSourceSearchOutcome(
                        source = source,
                        status = SearchRowStatus.Results(
                            items = collected.toList(),
                            nextCursor = lastValidNextCursor,
                            hasMore = lastValidNextCursor != null || collected.size > SearchConfig.ROW_PREVIEW_LIMIT,
                        ),
                        discoveredKinds = discoveredKinds.toSet(),
                        cacheable = false,
                    )
                }
                else -> {
                    val sec = ((sourceTimeoutMs + 999L) / 1000L).toInt().coerceAtLeast(1)
                    SingleSourceSearchOutcome(
                        source = source,
                        status = SearchRowStatus.TimedOut(sec),
                        discoveredKinds = discoveredKinds.toSet(),
                        cacheable = false,
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (collected.isNotEmpty()) {
                SingleSourceSearchOutcome(
                    source = source,
                    status = SearchRowStatus.Results(
                        items = collected.toList(),
                        nextCursor = lastValidNextCursor,
                        hasMore = lastValidNextCursor != null || collected.size > SearchConfig.ROW_PREVIEW_LIMIT,
                    ),
                    discoveredKinds = discoveredKinds.toSet(),
                    cacheable = false,
                )
            } else {
                SingleSourceSearchOutcome(
                    source = source,
                    status = SearchErrorClassifier.classifyFailure(
                        error = t,
                        sourceKind = source.sourceKind,
                        sourceName = source.displayName,
                        nowMs = clockMs(),
                    ),
                    discoveredKinds = discoveredKinds.toSet(),
                    cacheable = false,
                )
            }
        }
    }

    /**
     * Runs a completely isolated, stateless concurrent search across [sources] in the
     * caller's coroutine cancellation domain. Safe for concurrent use from `:9978` HTTP
     * handlers while the headset UI is running its own [SearchAggregator] session.
     */
    suspend fun searchAll(
        rawQuery: String,
        sources: List<SearchableSource>,
        kindFilter: SearchKindFilter = SearchKindFilter.ALL,
        sort: String? = null,
        filters: Map<String, FilterSelection> = emptyMap(),
        filtersTargetSourceId: String? = null,
        filtersSpec: FiltersSpec? = null,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = System::currentTimeMillis,
        sourceTimeoutMs: Long = SearchConfig.SOURCE_TIMEOUT_MS,
        minFilteredItems: Int = SearchConfig.MIN_FILTERED_ITEMS_BEFORE_STOP,
        maxAutoFilterPages: Int = SearchConfig.MAX_FILTER_AUTO_PAGES,
    ): OneShotSearchResult {
        val normalized = SearchQueryNormalizer.normalize(rawQuery)
        if (normalized.isEmpty() || sources.isEmpty()) {
            return OneShotSearchResult(
                query = normalized,
                kindFilter = kindFilter,
                sort = sort?.trim()?.takeIf { it.isNotEmpty() },
                filters = filters,
                filtersTargetSourceId = filtersTargetSourceId,
                rows = emptyList(),
                emptySourceNames = emptyList(),
                availableKinds = setOf(SearchKindFilter.ALL),
            )
        }

        val outcomes = coroutineScope {
            sources.map { src ->
                val (scopedSort, scopedFilters, scopedSpec) = resolveScopedSortAndFilters(
                    source = src,
                    totalSourceCount = sources.size,
                    sort = sort,
                    filters = filters,
                    filtersTargetSourceId = filtersTargetSourceId,
                    filtersSpec = filtersSpec,
                )
                async {
                    searchSource(
                        source = src,
                        query = normalized,
                        kindFilter = kindFilter,
                        sort = scopedSort,
                        filters = scopedFilters,
                        filtersSpec = scopedSpec,
                        respectKnownNeedsAuth = true,
                        ioDispatcher = ioDispatcher,
                        clockMs = clockMs,
                        sourceTimeoutMs = sourceTimeoutMs,
                        minFilteredItems = minFilteredItems,
                        maxAutoFilterPages = maxAutoFilterPages,
                    )
                }
            }.awaitAll()
        }

        val resultRows = ArrayList<SearchSourceRow>()
        val statusRows = ArrayList<SearchSourceRow>()
        val emptyNames = ArrayList<String>()
        val availableKinds = LinkedHashSet<SearchKindFilter>().apply {
            add(SearchKindFilter.ALL)
            add(kindFilter)
        }

        for (outcome in outcomes) {
            availableKinds.addAll(outcome.discoveredKinds)
            val src = outcome.source
            when (outcome.status) {
                is SearchRowStatus.Empty -> emptyNames += src.displayName
                is SearchRowStatus.Results -> resultRows += SearchSourceRow(
                    sourceId = src.sourceId,
                    displayName = src.displayName,
                    typeLabel = src.typeLabel,
                    sourceKind = src.sourceKind,
                    mediaSource = src.mediaSource,
                    status = outcome.status,
                    arrivedAfterBatch = false,
                )
                else -> statusRows += SearchSourceRow(
                    sourceId = src.sourceId,
                    displayName = src.displayName,
                    typeLabel = src.typeLabel,
                    sourceKind = src.sourceKind,
                    mediaSource = src.mediaSource,
                    status = outcome.status,
                    arrivedAfterBatch = false,
                )
            }
        }

        return OneShotSearchResult(
            query = normalized,
            kindFilter = kindFilter,
            sort = sort?.trim()?.takeIf { it.isNotEmpty() },
            filters = filters,
            filtersTargetSourceId = filtersTargetSourceId,
            rows = resultRows + statusRows,
            emptySourceNames = emptyNames,
            availableKinds = availableKinds.toSet(),
        )
    }
}
