package com.limelight.local.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Single cardinality & control-kind discriminator for a [FilterGroup] (Protocol v1.1).
 * Omitted or `null` on the wire defaults to [SELECT].
 */
enum class FilterGroupKind(val wireName: String) {
    SELECT("select"),
    MULTI("multi"),
    TOGGLE("toggle"),
    YEAR_MONTH("year_month");

    companion object {
        fun fromWire(raw: String?): FilterGroupKind? = when (raw) {
            null -> SELECT
            else -> entries.firstOrNull { it.wireName == raw }
        }
    }
}

/** Typed selection value for one filter key. */
sealed interface FilterSelection {
    data class Single(val value: String) : FilterSelection
    data class Multi(val values: List<String>) : FilterSelection

    fun isEmpty(): Boolean = when (this) {
        is Single -> value.isEmpty()
        is Multi -> values.isEmpty()
    }
}

data class FilterOption(
    val value: String,
    val label: String,
    val count: Int? = null,
)

data class FilterSection(
    val id: String,
    val label: String,
    val options: List<FilterOption>,
)

data class PairedToggle(
    val key: String,
    val label: String,
    val hint: String? = null,
    val onValue: String = "on",
    val defaultOn: Boolean = false,
)

data class YearRange(
    val min: Int,
    val max: Int,
) {
    init {
        require(min <= max) { "YearRange min ($min) must be <= max ($max)" }
    }
}

data class FilterGroup(
    val key: String,
    val label: String,
    val options: List<FilterOption>,
    val kind: FilterGroupKind = FilterGroupKind.SELECT,
    val searchable: Boolean = false,
    val sections: List<FilterSection> = emptyList(),
    val pairedToggle: PairedToggle? = null,
    val yearRange: YearRange? = null,
    val allowMonth: Boolean = true,
    val defaultValue: FilterSelection? = null,
    val onValue: String = "true",
) {
    val isMulti: Boolean get() = kind == FilterGroupKind.MULTI

    /** All selectable options across [sections] and flat [options], deduplicated by [FilterOption.value]. */
    fun allOptions(): List<FilterOption> {
        if (sections.isEmpty()) return options
        val out = ArrayList<FilterOption>(options.size + sections.sumOf { it.options.size })
        val seen = HashSet<String>()
        for (sec in sections) {
            for (opt in sec.options) {
                if (seen.add(opt.value)) out += opt
            }
        }
        for (opt in options) {
            if (seen.add(opt.value)) out += opt
        }
        return out
    }
}

data class FiltersSpec(
    val sorts: List<FilterOption>,
    val filters: List<FilterGroup>,
    val defaultSort: String? = null,
    val supportsSearchWithFilters: Boolean = false,
    val supportsBrowseQuery: Boolean = false,
    val supportsHideWatched: Boolean = true,
    val presetFilters: Map<String, FilterSelection> = emptyMap(),
) {
    fun groupByKey(key: String): FilterGroup? = filters.firstOrNull { it.key == key }

    fun pairedToggleByKey(key: String): PairedToggle? =
        filters.firstNotNullOfOrNull { g -> g.pairedToggle?.takeIf { it.key == key } }

    val hasAnyControls: Boolean get() = sorts.isNotEmpty() || filters.isNotEmpty()

    companion object {
        val EMPTY = FiltersSpec(sorts = emptyList(), filters = emptyList())
    }
}

/**
 * Immutable snapshot of one source browse query. All pages, retries, cache keys,
 * and cancellation generations bind to this snapshot.
 */
data class SourceBrowseSpec(
    val sourceId: String,
    val categoryId: String = MediaSource.ROOT,
    val query: String = "",
    val sort: String? = null,
    val sortDescending: Boolean? = null,
    val selections: Map<String, FilterSelection> = emptyMap(),
) {
    /** Returns a normalized copy with trimmed query, blank sort cleared, and empty selections removed. */
    fun normalized(): SourceBrowseSpec {
        val cleanQuery = query.trim()
        val cleanSort = sort?.trim()?.takeIf { it.isNotEmpty() }
        val cleanSelections = normalizeSelections(selections)
        return copy(
            query = cleanQuery,
            sort = cleanSort,
            selections = cleanSelections,
        )
    }

    val hasActiveCriteria: Boolean
        get() = query.isNotBlank() || selections.any { !it.value.isEmpty() }

    /** Stable canonical key for caching, deduplication, and preset comparison. */
    fun canonicalKey(): String {
        val n = normalized()
        val selPart = canonicalSelectionsString(n.selections)
        return "${n.sourceId}|${n.categoryId}|q=${n.query}|sort=${n.sort.orEmpty()}|desc=${n.sortDescending}|f=$selPart"
    }
}

/** Immutable snapshot of one typed search query. */
data class SourceSearchSpec(
    val query: String,
    val kind: ItemKind? = null,
    val sort: String? = null,
    val selections: Map<String, FilterSelection> = emptyMap(),
) {
    fun normalized(): SourceSearchSpec = copy(
        query = query.trim(),
        sort = sort?.trim()?.takeIf { it.isNotEmpty() },
        selections = normalizeSelections(selections),
    )

    fun canonicalFiltersKey(): String {
        val n = normalized()
        return "sort=${n.sort.orEmpty()}|f=${canonicalSelectionsString(n.selections)}"
    }
}

/** Result of reconciling requested sort/selections against a scope's live [FiltersSpec]. */
data class FilterReconciliation(
    val effectiveSort: String?,
    val effectiveSelections: Map<String, FilterSelection>,
    val droppedSort: String? = null,
    val droppedKeys: Set<String> = emptySet(),
    val expiredValuesByKey: Map<String, List<String>> = emptyMap(),
) {
    val hasDroppedOrExpired: Boolean
        get() = droppedSort != null || droppedKeys.isNotEmpty() || expiredValuesByKey.isNotEmpty()

    companion object {
        val NONE = FilterReconciliation(effectiveSort = null, effectiveSelections = emptyMap())
    }
}

/**
 * Contract validator & reconciler for filter presets, detail actions, and remote JSON queries.
 * Ensures stale or incompatible values are explicitly reported instead of silently guessed,
 * truncated to first element, or CSV-joined.
 */
object SourceFilterContract {
    private val YEAR_ONLY_REGEX = Regex("\\A\\d{4}\\z")
    private val YEAR_MONTH_REGEX = Regex("\\A(\\d{4})-(0[1-9]|1[0-2])\\z")

    fun reconcile(
        spec: FiltersSpec?,
        rawSort: String?,
        rawSelections: Map<String, FilterSelection>,
    ): FilterReconciliation {
        val cleanSort = rawSort?.trim()?.takeIf { it.isNotEmpty() }
        val normalized = normalizeSelections(rawSelections)

        if (spec == null) {
            val kept = LinkedHashMap<String, FilterSelection>()
            val dropped = LinkedHashSet<String>()
            for ((k, v) in normalized) {
                when (v) {
                    is FilterSelection.Single -> kept[k] = v
                    is FilterSelection.Multi -> dropped += k
                }
            }
            return FilterReconciliation(
                effectiveSort = cleanSort,
                effectiveSelections = kept,
                droppedKeys = dropped,
            )
        }

        val validSortValues = spec.sorts.mapTo(HashSet()) { it.value }
        val effectiveSort: String?
        val droppedSort: String?
        if (cleanSort == null) {
            effectiveSort = null
            droppedSort = null
        } else if (validSortValues.isEmpty() || cleanSort in validSortValues) {
            effectiveSort = cleanSort
            droppedSort = null
        } else {
            effectiveSort = null
            droppedSort = cleanSort
        }

        val effectiveSelections = LinkedHashMap<String, FilterSelection>()
        val droppedKeys = LinkedHashSet<String>()
        val expiredValues = LinkedHashMap<String, List<String>>()

        for ((key, sel) in normalized) {
            val group = spec.groupByKey(key)
            if (group != null) {
                when (group.kind) {
                    FilterGroupKind.MULTI -> {
                        val candidateValues = when (sel) {
                            is FilterSelection.Multi -> sel.values
                            is FilterSelection.Single -> listOf(sel.value)
                        }
                        val validOptionValues = group.allOptions().mapTo(HashSet()) { it.value }
                        if (validOptionValues.isEmpty()) {
                            effectiveSelections[key] = FilterSelection.Multi(candidateValues)
                        } else {
                            val kept = ArrayList<String>(candidateValues.size)
                            val stale = ArrayList<String>()
                            for (v in candidateValues) {
                                if (v in validOptionValues) kept += v else stale += v
                            }
                            if (stale.isNotEmpty()) expiredValues[key] = stale
                            if (kept.isNotEmpty()) {
                                effectiveSelections[key] = FilterSelection.Multi(kept)
                            } else {
                                droppedKeys += key
                            }
                        }
                    }

                    FilterGroupKind.SELECT -> {
                        if (sel !is FilterSelection.Single) {
                            droppedKeys += key
                        } else {
                            val validOptionValues = group.allOptions().mapTo(HashSet()) { it.value }
                            if (validOptionValues.isEmpty() || sel.value in validOptionValues) {
                                effectiveSelections[key] = sel
                            } else {
                                expiredValues[key] = listOf(sel.value)
                                droppedKeys += key
                            }
                        }
                    }

                    FilterGroupKind.TOGGLE -> {
                        if (sel !is FilterSelection.Single) {
                            droppedKeys += key
                        } else if (sel.value == group.onValue) {
                            effectiveSelections[key] = sel
                        } else {
                            expiredValues[key] = listOf(sel.value)
                            droppedKeys += key
                        }
                    }

                    FilterGroupKind.YEAR_MONTH -> {
                        if (sel !is FilterSelection.Single) {
                            droppedKeys += key
                        } else if (isValidYearMonthSelection(sel.value, group)) {
                            effectiveSelections[key] = sel
                        } else {
                            expiredValues[key] = listOf(sel.value)
                            droppedKeys += key
                        }
                    }
                }
                continue
            }

            val paired = spec.pairedToggleByKey(key)
            if (paired != null) {
                if (sel is FilterSelection.Single && sel.value == paired.onValue) {
                    effectiveSelections[key] = sel
                } else {
                    if (sel is FilterSelection.Single) expiredValues[key] = listOf(sel.value)
                    droppedKeys += key
                }
                continue
            }

            droppedKeys += key
        }

        return FilterReconciliation(
            effectiveSort = effectiveSort,
            effectiveSelections = effectiveSelections,
            droppedSort = droppedSort,
            droppedKeys = droppedKeys,
            expiredValuesByKey = expiredValues,
        )
    }

    private fun isValidYearMonthSelection(value: String, group: FilterGroup): Boolean {
        val quickValues = group.allOptions().mapTo(HashSet()) { it.value }
        if (value in quickValues) return true
        val range = group.yearRange
        if (YEAR_ONLY_REGEX.matches(value)) {
            val year = value.toIntOrNull() ?: return false
            return range == null || year in range.min..range.max
        }
        val ym = YEAR_MONTH_REGEX.matchEntire(value)
        if (ym != null) {
            if (!group.allowMonth) return false
            val year = ym.groupValues[1].toIntOrNull() ?: return false
            return range == null || year in range.min..range.max
        }
        return false
    }
}

/**
 * Single authoritative wire serializer for plugin `browse` and `search` `filters` JSON payloads.
 *
 * Invariant (P0-2):
 * - Emits a non-empty `JsonArray` of strings **ONLY** when `key` is explicitly declared with
 *   [FilterGroupKind.MULTI] in [filtersSpec].
 * - Emits `JsonPrimitive(String)` for all `SELECT`, `TOGGLE`, `YEAR_MONTH`, `pairedToggle`,
 *   and undeclared keys when given a non-empty [FilterSelection.Single].
 * - Never emits a `JsonArray`, picks a first element, or CSV-joins a [FilterSelection.Multi]
 *   for any non-`MULTI` or undeclared key; such mismatched entries are omitted safely.
 * - Omits empty/unselected keys completely; returns `null` when no keys remain.
 */
object SourceFilterWireCodec {
    fun encodeFiltersToJsonObject(
        selections: Map<String, FilterSelection>,
        filtersSpec: FiltersSpec?,
    ): JsonObject? {
        if (selections.isEmpty()) return null
        val encoded = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for ((rawKey, selection) in selections) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val isDeclaredMulti = filtersSpec?.groupByKey(key)?.kind == FilterGroupKind.MULTI
            if (isDeclaredMulti) {
                val values = when (selection) {
                    is FilterSelection.Multi -> selection.values.filter { it.isNotEmpty() }.distinct()
                    is FilterSelection.Single -> if (selection.value.isNotEmpty()) listOf(selection.value) else emptyList()
                }
                if (values.isNotEmpty()) {
                    encoded[key] = JsonArray(values.map(::JsonPrimitive))
                }
            } else {
                if (selection is FilterSelection.Single && selection.value.isNotEmpty()) {
                    encoded[key] = JsonPrimitive(selection.value)
                }
            }
        }
        if (encoded.isEmpty()) return null
        return buildJsonObject {
            for ((k, v) in encoded) put(k, v)
        }
    }
}

/** Resolved capabilities and filter contract for one `(source, categoryId)` pair. */
data class ResolvedSourceScope(
    val sourceId: String,
    val categoryId: String,
    val hasFiltersCapability: Boolean,
    val supportsSearch: Boolean,
    val usesOpaqueCursor: Boolean,
    val filtersSpec: FiltersSpec = FiltersSpec.EMPTY,
    val filterSpecError: Throwable? = null,
) {
    val hasAnyControls: Boolean get() = hasFiltersCapability && filtersSpec.hasAnyControls
    val supportsSearchWithFilters: Boolean get() = supportsSearch && hasFiltersCapability && filtersSpec.supportsSearchWithFilters
    val supportsBrowseQuery: Boolean get() = hasFiltersCapability && filtersSpec.supportsBrowseQuery
    val supportsHideWatched: Boolean get() = filtersSpec.supportsHideWatched
}

/**
 * Resolves the real capabilities for one `(source, categoryId)` without mistaking
 * interface implementation (e.g. `PluginMediaSource is PluginFiltersCapability`)
 * for manifest-declared support (P0-1).
 */
object SourceCapabilityResolver {
    suspend fun resolve(source: MediaSource, categoryId: String = MediaSource.ROOT): ResolvedSourceScope {
        if (source !is QueryableMediaSource) {
            return ResolvedSourceScope(
                sourceId = source.source.id,
                categoryId = categoryId,
                hasFiltersCapability = false,
                supportsSearch = false,
                usesOpaqueCursor = false,
                filtersSpec = FiltersSpec.EMPTY,
            )
        }
        val canFilter = source.supportsFilters
        if (!canFilter) {
            return ResolvedSourceScope(
                sourceId = source.source.id,
                categoryId = categoryId,
                hasFiltersCapability = false,
                supportsSearch = source.supportsSearch,
                usesOpaqueCursor = source.usesOpaqueCursor,
                filtersSpec = FiltersSpec.EMPTY,
            )
        }
        return try {
            val spec = source.filtersForCategory(categoryId)
            ResolvedSourceScope(
                sourceId = source.source.id,
                categoryId = categoryId,
                hasFiltersCapability = true,
                supportsSearch = source.supportsSearch,
                usesOpaqueCursor = source.usesOpaqueCursor,
                filtersSpec = spec,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SourceUnsupportedException) {
            ResolvedSourceScope(
                sourceId = source.source.id,
                categoryId = categoryId,
                hasFiltersCapability = false,
                supportsSearch = source.supportsSearch,
                usesOpaqueCursor = source.usesOpaqueCursor,
                filtersSpec = FiltersSpec.EMPTY,
            )
        } catch (t: Throwable) {
            ResolvedSourceScope(
                sourceId = source.source.id,
                categoryId = categoryId,
                hasFiltersCapability = true,
                supportsSearch = source.supportsSearch,
                usesOpaqueCursor = source.usesOpaqueCursor,
                filtersSpec = FiltersSpec.EMPTY,
                filterSpecError = t,
            )
        }
    }
}

/** Opaque continuation token for either cursor-based plugins or 0-based page sources. */
sealed interface PageContinuation {
    data class Cursor(val token: String) : PageContinuation
    data class PageIndex(val page: Int) : PageContinuation
}

/** Immutable paginated browse state emitted by [SourceBrowsePaginator]. */
data class SourceBrowseState(
    val generation: Long = 0L,
    val spec: SourceBrowseSpec,
    val resolvedScope: ResolvedSourceScope? = null,
    val reconciliation: FilterReconciliation = FilterReconciliation.NONE,
    val rawItems: List<Item> = emptyList(),
    val items: List<Item> = emptyList(),
    val nextContinuation: PageContinuation? = null,
    val loadedPages: Int = 0,
    val loading: Boolean = false,
    val loadingNextPage: Boolean = false,
    val error: Throwable? = null,
    val failedOnInitialPage: Boolean = false,
) {
    val hasMore: Boolean get() = nextContinuation != null
    val hiddenCount: Int get() = (rawItems.size - items.size).coerceAtLeast(0)
    val reachedEnd: Boolean get() = !hasMore && !loading && !loadingNextPage && error == null && loadedPages > 0

    /**
     * True when all fetched items so far were filtered/hidden (e.g. hideWatched or duplicate pages)
     * while the source still has a valid next continuation (P1-7: empty visible page != end of list).
     */
    val isEmptyWithMoreAvailable: Boolean
        get() = items.isEmpty() && hasMore && !loading && !loadingNextPage && error == null

    val isTrulyEmpty: Boolean
        get() = items.isEmpty() && reachedEnd && hiddenCount == 0

    val isAllHiddenAtEnd: Boolean
        get() = items.isEmpty() && reachedEnd && hiddenCount > 0
}

/**
 * Generic single-source paginated browse controller unifying:
 * - Manifest-checked capabilities via [SourceCapabilityResolver] (P0-1)
 * - Immutable [SourceBrowseSpec] snapshots, opaque cursor vs integer page continuations,
 *   and generation-isolated cancellation on criteria change (P0-2)
 * - Item deduplication, cursor cycle guards, bounded auto-advance across empty visible pages,
 *   and live `visiblePredicate` toggling without discarding fetched pages (P1-7)
 */
class SourceBrowsePaginator(
    private val scope: CoroutineScope,
    private val source: MediaSource,
    initialSpec: SourceBrowseSpec,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxAutoAdvanceEmptyPages: Int = DEFAULT_MAX_AUTO_ADVANCE_EMPTY_PAGES,
    initialVisiblePredicate: (Item) -> Boolean = { true },
) {
    private val stateMutex = Mutex()
    private val jobLock = Any()
    private val generationSeq = AtomicLong(0L)
    private val seenIds = LinkedHashSet<String>()
    private val seenCursors = HashSet<String>()

    @Volatile
    private var visiblePredicate: (Item) -> Boolean = initialVisiblePredicate
    private var activeJob: Job? = null
    private var failedContinuation: PageContinuation? = null

    private val _state = MutableStateFlow(SourceBrowseState(spec = initialSpec.normalized()))
    val state: StateFlow<SourceBrowseState> = _state.asStateFlow()

    /** Starts loading page 1 for [spec], cancelling any in-flight work from earlier generations. */
    fun load(
        spec: SourceBrowseSpec = _state.value.spec,
        resolvedScope: ResolvedSourceScope? = null,
    ): Long {
        val cleanSpec = spec.normalized()
        val gen = generationSeq.incrementAndGet()
        synchronized(jobLock) {
            activeJob?.cancel()
            activeJob = launchInitialLoad(gen, cleanSpec, resolvedScope)
        }
        return gen
    }

    /** Loads the next page for the active generation if available and not already loading/errored. */
    fun loadNextPage() {
        val cur = _state.value
        val next = cur.nextContinuation ?: return
        if (cur.loading || cur.loadingNextPage || cur.error != null) return
        val gen = generationSeq.get()
        if (gen == 0L) return
        synchronized(jobLock) {
            if (activeJob?.isActive == true) return
            activeJob = launchNextPageLoad(gen, cur.spec, cur.resolvedScope, next)
        }
    }

    /** Retries either the failed initial load or the failed next-page continuation. */
    fun retry() {
        val cur = _state.value
        if (cur.loading || cur.loadingNextPage) return
        if (cur.failedOnInitialPage || cur.loadedPages == 0) {
            load(cur.spec, cur.resolvedScope)
            return
        }
        val cont = failedContinuation ?: cur.nextContinuation ?: return
        val gen = generationSeq.get()
        if (gen == 0L) return
        synchronized(jobLock) {
            if (activeJob?.isActive == true) return
            activeJob = launchNextPageLoad(gen, cur.spec, cur.resolvedScope, cont)
        }
    }

    /**
     * Updates the local visibility filter (e.g. `hideWatched`) without discarding [SourceBrowseState.rawItems]
     * or issuing any network call.
     */
    fun setVisiblePredicate(predicate: (Item) -> Boolean) {
        visiblePredicate = predicate
        _state.update { cur -> cur.copy(items = cur.rawItems.filter(predicate)) }
    }

    /** Cancels in-flight loading and resets loading flags cleanly. */
    fun cancel() {
        generationSeq.incrementAndGet()
        synchronized(jobLock) {
            activeJob?.cancel()
            activeJob = null
        }
        val cur = _state.value
        if (cur.loading || cur.loadingNextPage) {
            _state.value = cur.copy(loading = false, loadingNextPage = false)
        }
    }

    private fun launchInitialLoad(
        gen: Long,
        spec: SourceBrowseSpec,
        preResolvedScope: ResolvedSourceScope?,
    ): Job = scope.launch {
        stateMutex.withLock {
            if (generationSeq.get() != gen) return@launch
            seenIds.clear()
            seenCursors.clear()
            failedContinuation = null
            _state.value = SourceBrowseState(
                generation = gen,
                spec = spec,
                resolvedScope = preResolvedScope,
                loading = true,
                failedOnInitialPage = false,
            )
        }

        try {
            val resolved = preResolvedScope ?: withContext(ioDispatcher) {
                SourceCapabilityResolver.resolve(source, spec.categoryId)
            }
            val reconciliation = if (resolved.hasFiltersCapability && resolved.filterSpecError == null) {
                SourceFilterContract.reconcile(resolved.filtersSpec, spec.sort, spec.selections)
            } else {
                FilterReconciliation(
                    effectiveSort = null,
                    effectiveSelections = emptyMap(),
                    droppedSort = spec.sort,
                    droppedKeys = spec.selections.keys,
                )
            }
            val effectiveQuery = if (resolved.supportsBrowseQuery) spec.query else ""
            val effectiveSpec = spec.copy(
                query = effectiveQuery,
                sort = reconciliation.effectiveSort,
                selections = reconciliation.effectiveSelections,
            )

            var continuation: PageContinuation? = null
            var pagesLoaded = 0
            var emptyAutoAdvances = 0
            val rawAccumulated = ArrayList<Item>()
            val visibleAccumulated = ArrayList<Item>()

            try {
                while (true) {
                    val page = withContext(ioDispatcher) {
                        fetchOnePage(effectiveSpec, resolved, continuation)
                    }
                    pagesLoaded++
                    var nextCont: PageContinuation? = null
                    var shouldAdvance = false

                    stateMutex.withLock {
                        if (generationSeq.get() != gen) return@launch
                        val pred = visiblePredicate
                        for (item in page.items) {
                            if (seenIds.add(item.id)) {
                                rawAccumulated += item
                                if (pred(item)) {
                                    visibleAccumulated += item
                                }
                            }
                        }
                        nextCont = computeNextContinuation(resolved, continuation, page)
                        val stillEmptyVisible = visibleAccumulated.isEmpty()
                        if (stillEmptyVisible && nextCont != null && emptyAutoAdvances < maxAutoAdvanceEmptyPages) {
                            shouldAdvance = true
                            _state.value = SourceBrowseState(
                                generation = gen,
                                spec = effectiveSpec,
                                resolvedScope = resolved,
                                reconciliation = reconciliation,
                                rawItems = rawAccumulated.toList(),
                                items = visibleAccumulated.toList(),
                                nextContinuation = nextCont,
                                loadedPages = pagesLoaded,
                                loading = true,
                            )
                        } else {
                            _state.value = SourceBrowseState(
                                generation = gen,
                                spec = effectiveSpec,
                                resolvedScope = resolved,
                                reconciliation = reconciliation,
                                rawItems = rawAccumulated.toList(),
                                items = visibleAccumulated.toList(),
                                nextContinuation = nextCont,
                                loadedPages = pagesLoaded,
                                loading = false,
                                loadingNextPage = false,
                                error = null,
                                failedOnInitialPage = false,
                            )
                        }
                    }

                    if (!shouldAdvance) break
                    continuation = nextCont
                    emptyAutoAdvances++
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                stateMutex.withLock {
                    if (generationSeq.get() != gen) return@withLock
                    val cur = _state.value
                    failedContinuation = if (cur.loadedPages > 0) continuation else null
                    _state.value = cur.copy(
                        nextContinuation = if (cur.loadedPages > 0) continuation else cur.nextContinuation,
                        loading = false,
                        loadingNextPage = false,
                        error = t,
                        failedOnInitialPage = cur.loadedPages == 0,
                    )
                }
            }
        } catch (ce: CancellationException) {
            resetLoadingOnCancel(gen)
            throw ce
        } catch (t: Throwable) {
            stateMutex.withLock {
                if (generationSeq.get() != gen) return@withLock
                val cur = _state.value
                failedContinuation = null
                _state.value = cur.copy(
                    loading = false,
                    loadingNextPage = false,
                    error = t,
                    failedOnInitialPage = cur.loadedPages == 0,
                )
            }
        }
    }

    private fun launchNextPageLoad(
        gen: Long,
        spec: SourceBrowseSpec,
        resolvedScope: ResolvedSourceScope?,
        initialContinuation: PageContinuation,
    ): Job = scope.launch {
        stateMutex.withLock {
            val cur = _state.value
            if (generationSeq.get() != gen || cur.loading || cur.loadingNextPage) return@launch
            failedContinuation = null
            _state.value = cur.copy(
                loadingNextPage = true,
                error = null,
                failedOnInitialPage = false,
            )
        }

        var currentCont = initialContinuation
        var emptyAutoAdvances = 0

        try {
            val resolved = resolvedScope ?: withContext(ioDispatcher) {
                SourceCapabilityResolver.resolve(source, spec.categoryId)
            }
            while (true) {
                val page = withContext(ioDispatcher) {
                    fetchOnePage(spec, resolved, currentCont)
                }
                var nextCont: PageContinuation? = null
                var shouldAdvance = false

                stateMutex.withLock {
                    if (generationSeq.get() != gen) return@launch
                    if (currentCont is PageContinuation.Cursor) {
                        seenCursors.add(currentCont.token)
                    }
                    val cur = _state.value
                    val pred = visiblePredicate
                    val appendedRaw = ArrayList<Item>()
                    val appendedVisible = ArrayList<Item>()
                    for (item in page.items) {
                        if (seenIds.add(item.id)) {
                            appendedRaw += item
                            if (pred(item)) appendedVisible += item
                        }
                    }
                    nextCont = computeNextContinuation(resolved, currentCont, page)
                    val newRaw = cur.rawItems + appendedRaw
                    val newVisible = cur.items + appendedVisible
                    val newPages = cur.loadedPages + 1

                    if (appendedVisible.isEmpty() && nextCont != null && emptyAutoAdvances < maxAutoAdvanceEmptyPages) {
                        shouldAdvance = true
                        _state.value = cur.copy(
                            rawItems = newRaw,
                            items = newVisible,
                            nextContinuation = nextCont,
                            loadedPages = newPages,
                            loadingNextPage = true,
                            error = null,
                        )
                    } else {
                        _state.value = cur.copy(
                            rawItems = newRaw,
                            items = newVisible,
                            nextContinuation = nextCont,
                            loadedPages = newPages,
                            loadingNextPage = false,
                            error = null,
                            failedOnInitialPage = false,
                        )
                    }
                }

                if (!shouldAdvance) break
                val next = nextCont ?: break
                currentCont = next
                emptyAutoAdvances++
            }
        } catch (ce: CancellationException) {
            resetLoadingOnCancel(gen)
            throw ce
        } catch (t: Throwable) {
            stateMutex.withLock {
                if (generationSeq.get() != gen) return@withLock
                failedContinuation = currentCont
                val cur = _state.value
                _state.value = cur.copy(
                    nextContinuation = currentCont,
                    loading = false,
                    loadingNextPage = false,
                    error = t,
                    failedOnInitialPage = false,
                )
            }
        }
    }

    private suspend fun fetchOnePage(
        spec: SourceBrowseSpec,
        resolved: ResolvedSourceScope,
        continuation: PageContinuation?,
    ): Page<Item> {
        if (source is QueryableMediaSource) {
            val cursorArg = when (continuation) {
                null -> null
                is PageContinuation.Cursor -> continuation.token
                is PageContinuation.PageIndex -> continuation.page.toString()
            }
            val effectiveFiltersSpec = if (resolved.hasFiltersCapability) resolved.filtersSpec else null
            return source.browseScoped(
                spec = spec,
                cursor = cursorArg,
                filtersSpec = effectiveFiltersSpec,
            )
        }
        val pageIndex = when (continuation) {
            null -> 0
            is PageContinuation.PageIndex -> continuation.page
            is PageContinuation.Cursor -> continuation.token.toIntOrNull() ?: 0
        }
        return source.browse(spec.categoryId, page = pageIndex)
    }

    private fun computeNextContinuation(
        resolved: ResolvedSourceScope,
        current: PageContinuation?,
        page: Page<Item>,
    ): PageContinuation? {
        if (resolved.usesOpaqueCursor) {
            val rawNext = page.nextCursor?.takeIf { it.isNotEmpty() } ?: return null
            val currentToken = (current as? PageContinuation.Cursor)?.token
            if (rawNext == currentToken || rawNext in seenCursors) return null
            seenCursors.add(rawNext)
            return PageContinuation.Cursor(rawNext)
        }
        val rawCursor = page.nextCursor?.takeIf { it.isNotEmpty() }
        if (rawCursor != null) {
            val currentToken = (current as? PageContinuation.Cursor)?.token
            if (rawCursor == currentToken || rawCursor in seenCursors) return null
            seenCursors.add(rawCursor)
            return PageContinuation.Cursor(rawCursor)
        }
        val nextIdx = page.nextPage ?: return null
        val curIdx = (current as? PageContinuation.PageIndex)?.page ?: 0
        if (nextIdx <= curIdx) return null
        return PageContinuation.PageIndex(nextIdx)
    }

    private suspend fun resetLoadingOnCancel(gen: Long) {
        withContext(NonCancellable) {
            stateMutex.withLock {
                if (generationSeq.get() == gen) {
                    val cur = _state.value
                    if (cur.loading || cur.loadingNextPage) {
                        _state.value = cur.copy(loading = false, loadingNextPage = false)
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_AUTO_ADVANCE_EMPTY_PAGES = 3
    }
}

private fun normalizeSelections(raw: Map<String, FilterSelection>): Map<String, FilterSelection> {
    if (raw.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, FilterSelection>(raw.size)
    for ((rawKey, sel) in raw) {
        val key = rawKey.trim()
        if (key.isEmpty()) continue
        when (sel) {
            is FilterSelection.Single -> {
                if (sel.value.isNotEmpty()) out[key] = sel
            }
            is FilterSelection.Multi -> {
                val dedup = sel.values.filter { it.isNotEmpty() }.distinct()
                if (dedup.isNotEmpty()) out[key] = FilterSelection.Multi(dedup)
            }
        }
    }
    return out
}

private fun canonicalSelectionsString(selections: Map<String, FilterSelection>): String =
    selections.entries.sortedBy { it.key }.joinToString("&") { (k, v) ->
        when (v) {
            is FilterSelection.Single -> "$k=s:${v.value}"
            is FilterSelection.Multi -> "$k=m:${v.values.sorted().joinToString(",")}"
        }
    }
