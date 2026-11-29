package com.limelight.local.library

import androidx.room.withTransaction
import com.limelight.LimeLog
import com.limelight.local.media.Shelf
import com.limelight.local.media.WallDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Spec-mandated per-row caps (`design-opus/ux-spec.md` §3.11.1). */
object HomeRowLimits {
    const val UP_NEXT = 20
    const val RECENT = 30
    const val MOVIES = 30
    const val SERIES = 30
    const val FAVORITES = 30
    const val OTHER = 30
}

/**
 * Lossless key encoding for local favorites of non-library plugin items (`title_prefs` + `titles`
 * cache rows) without modifying the Room v4 schema.
 */
object PluginFavoriteKey {
    const val PREFIX = "plugin:"

    fun encode(sourceId: String, itemId: String): String =
        "$PREFIX${FileKeyCodec.encode(sourceId, itemId)}"

    fun sourcePrefix(sourceId: String): String =
        "$PREFIX${sourceId.length}:$sourceId:"

    fun isPluginKey(titleKey: String): Boolean = titleKey.startsWith(PREFIX)

    fun decode(titleKey: String): Pair<String, String>? {
        if (!titleKey.startsWith(PREFIX)) return null
        return FileKeyCodec.decode(titleKey.removePrefix(PREFIX))
    }
}

/**
 * Local-first favorite persistence with best-effort plugin `setFavorite` sync
 * (`docs/specs/09-infuse-home.md` P6): local Room state is written immediately and NEVER rolled
 * back when a remote plugin `setFavorite` call fails.
 */
object HomeFavoriteSync {
    const val PLUGIN_FAVORITE_LANGUAGE = "und"

    suspend fun setLibraryWorkFavorite(
        database: WallDatabase,
        titleKey: String,
        favorite: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        syncRemote: suspend (sourceId: String, itemId: String, favorite: Boolean) -> Unit = { _, _, _ -> },
    ) {
        val favoriteAt = if (favorite) nowMs else null
        database.titlePrefs().setFavorite(titleKey, favoriteAt)

        val activeFiles = database.libraryFiles().listActiveByTitleKey(titleKey)
        for (file in activeFiles) {
            try {
                syncRemote(file.sourceId, file.itemId, favorite)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LimeLog.warning(
                    "depth3d: remote setFavorite sync failed for ${file.sourceId}/${file.itemId}: ${t.javaClass.simpleName}",
                )
            }
        }
    }

    suspend fun setPluginItemFavorite(
        database: WallDatabase,
        sourceId: String,
        itemId: String,
        title: String,
        year: Int?,
        isSeries: Boolean,
        posterUrl: String?,
        backdropUrl: String?,
        favorite: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        syncRemote: (suspend (Boolean) -> Unit)? = null,
    ): String {
        val key = PluginFavoriteKey.encode(sourceId, itemId)
        val favoriteAt = if (favorite) nowMs else null
        database.withTransaction {
            database.titlePrefs().setFavorite(key, favoriteAt)
            if (favorite) {
                val existing = database.titles().get(key)
                database.titles().upsert(
                    TitleEntity(
                        titleKey = key,
                        kind = if (isSeries) TitleKind.SERIES.name else TitleKind.MOVIE.name,
                        title = title.ifBlank { existing?.title ?: itemId },
                        year = year ?: existing?.year,
                        posterUrl = posterUrl ?: existing?.posterUrl,
                        backdropUrl = backdropUrl ?: existing?.backdropUrl,
                        language = PLUGIN_FAVORITE_LANGUAGE,
                        provider = sourceId,
                        fetchedAt = nowMs,
                        addedAt = existing?.addedAt ?: nowMs,
                        lastAddedAt = nowMs,
                    ),
                )
            }
        }
        if (syncRemote != null) {
            try {
                syncRemote(favorite)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LimeLog.warning(
                    "depth3d: remote plugin setFavorite failed for $sourceId/$itemId: ${t.javaClass.simpleName}",
                )
            }
        }
        return key
    }
}

/** Stable identifier mapping for plugin source shelves on Home and Settings › 首页. */
data class PluginShelfDescriptor(
    val rowId: String,
    val sourceId: String,
    val sourceName: String,
    val shelfId: String,
    val shelf: Shelf,
    val cachedAtMs: Long? = null,
    val failure: Throwable? = null,
) {
    val displayTitle: String
        get() = if (shelf.category.title.isBlank()) sourceName else "$sourceName · ${shelf.category.title}"
}

/**
 * Pure-Kotlin config merger and reorder state machine for Room `home_rows`
 * (`ux-spec.md` §3.8.2, §3.11.1, §3.11.3).
 */
object HomeRowConfigMerger {
    val BUILT_IN_IDS: Set<String> = linkedSetOf(
        HomeRowIds.UP_NEXT,
        HomeRowIds.RECENT,
        HomeRowIds.MOVIES,
        HomeRowIds.SERIES,
        HomeRowIds.FAVORITES,
        HomeRowIds.OTHER,
    )

    fun isBuiltIn(rowId: String): Boolean = rowId in BUILT_IN_IDS

    fun isSourceRow(rowId: String): Boolean = rowId.startsWith("src:")

    /**
     * Generates deterministic, collision-free `rowId`s (`src:<sourceId>:<shelfId>`) for all
     * shelves returned by a plugin source's `home()` call.
     */
    fun assignShelfRowIds(sourceId: String, shelves: List<Shelf>): List<Pair<String, Shelf>> {
        val counts = HashMap<String, Int>(shelves.size)
        return shelves.mapIndexed { idx, shelf ->
            val base = shelf.category.id.trim()
                .ifEmpty { shelf.moreCategoryId?.trim().orEmpty() }
                .ifEmpty { "shelf_$idx" }
            val seen = counts[base] ?: 0
            counts[base] = seen + 1
            val uniqueShelfId = if (seen == 0) base else "$base#$seen"
            HomeRowIds.sourceShelf(sourceId, uniqueShelfId) to shelf
        }
    }

    /**
     * Extracts the matching active `sourceId` from a `src:<sourceId>:<shelfId>` rowId.
     * Matches longest prefix first so `sourceId`s containing colons (e.g. `plugin:abc`) resolve
     * unambiguously.
     */
    fun matchSourceId(rowId: String, activeSourceIds: Set<String>): String? {
        if (!isSourceRow(rowId)) return null
        return activeSourceIds
            .asSequence()
            .filter { sid -> rowId.startsWith(HomeRowIds.sourcePrefix(sid)) }
            .maxByOrNull { it.length }
    }

    /**
     * Reconciles persisted `home_rows` against the 6 built-in rows and currently discovered plugin
     * source shelves:
     * - Seeds missing built-in rows in exact §3.8.2 order (`other` disabled by default).
     * - Preserves user ordering & enabled flags for all existing built-in and `src:` rows.
     * - When [knownSourceIds] is `null` (e.g. cold start before plugin instances finish loading
     *   from Room), ALL stored `src:` rows are preserved untouched so order and disabled flags are
     *   never lost.
     * - When [knownSourceIds] is non-null, it MUST contain ALL existing plugin source IDs (both
     *   enabled and disabled instances); only `src:` rows whose source has actually been deleted
     *   or uninstalled (`sourceId !in knownSourceIds`) are removed. Disabled sources retain their
     *   row position and `enabled` flag so re-enabling restores them identically.
     * - Appends newly discovered plugin shelves to the bottom with `enabled = true`.
     * - Normalizes positions sequentially `0..N-1`.
     */
    fun reconcile(
        stored: List<HomeRowEntity>,
        discoveredPluginRowIds: List<String>,
        knownSourceIds: Set<String>? = null,
    ): List<HomeRowEntity> {
        val sortedStored = stored.sortedBy { it.position }
        val result = ArrayList<HomeRowEntity>(sortedStored.size + 8)
        val seen = HashSet<String>()

        if (sortedStored.isEmpty()) {
            for (def in HomeRowIds.defaultBuiltInRows()) {
                if (seen.add(def.rowId)) result += def
            }
        } else {
            for (row in sortedStored) {
                if (row.rowId in seen) continue
                if (isBuiltIn(row.rowId)) {
                    seen.add(row.rowId)
                    result += row
                } else if (isSourceRow(row.rowId)) {
                    val keep = knownSourceIds == null || matchSourceId(row.rowId, knownSourceIds) != null
                    if (keep) {
                        seen.add(row.rowId)
                        result += row
                    }
                }
            }
            // Seed any missing built-in rows (e.g., if table had partial rows)
            for (def in HomeRowIds.defaultBuiltInRows()) {
                if (seen.add(def.rowId)) {
                    result += def
                }
            }
        }

        // Append newly discovered plugin source rows at the end, default enabled = true (§3.11.3)
        for (rowId in discoveredPluginRowIds) {
            val allowed = isSourceRow(rowId) && (knownSourceIds == null || matchSourceId(rowId, knownSourceIds) != null)
            if (allowed && seen.add(rowId)) {
                result += HomeRowEntity(rowId = rowId, position = result.size, enabled = true)
            }
        }

        return normalizePositions(result)
    }

    fun setEnabled(rows: List<HomeRowEntity>, rowId: String, enabled: Boolean): List<HomeRowEntity> =
        normalizePositions(
            rows.sortedBy { it.position }.map { r ->
                if (r.rowId == rowId) r.copy(enabled = enabled) else r
            },
        )

    /**
     * Moves [rowId] one visible slot up (swapping with the nearest preceding row in [visibleRowIds],
     * or the immediate predecessor when [visibleRowIds] is null).
     */
    fun moveUp(
        rows: List<HomeRowEntity>,
        rowId: String,
        visibleRowIds: Set<String>? = null,
    ): List<HomeRowEntity> {
        val ordered = rows.sortedBy { it.position }.toMutableList()
        val idx = ordered.indexOfFirst { it.rowId == rowId }
        if (idx <= 0) return normalizePositions(ordered)
        var targetIdx = idx - 1
        if (visibleRowIds != null) {
            while (targetIdx >= 0 && ordered[targetIdx].rowId !in visibleRowIds) {
                targetIdx--
            }
        }
        if (targetIdx < 0) return normalizePositions(ordered)
        val moved = ordered.removeAt(idx)
        ordered.add(targetIdx, moved)
        return normalizePositions(ordered)
    }

    /**
     * Moves [rowId] one visible slot down (swapping with the nearest following row in [visibleRowIds],
     * or the immediate successor when [visibleRowIds] is null).
     */
    fun moveDown(
        rows: List<HomeRowEntity>,
        rowId: String,
        visibleRowIds: Set<String>? = null,
    ): List<HomeRowEntity> {
        val ordered = rows.sortedBy { it.position }.toMutableList()
        val idx = ordered.indexOfFirst { it.rowId == rowId }
        if (idx < 0 || idx >= ordered.lastIndex) return normalizePositions(ordered)
        var targetIdx = idx + 1
        if (visibleRowIds != null) {
            while (targetIdx <= ordered.lastIndex && ordered[targetIdx].rowId !in visibleRowIds) {
                targetIdx++
            }
        }
        if (targetIdx > ordered.lastIndex) return normalizePositions(ordered)
        val moved = ordered.removeAt(idx)
        ordered.add(targetIdx, moved)
        return normalizePositions(ordered)
    }

    /**
     * Restores exact §3.8.2 defaults followed by currently discovered plugin rows (`enabled = true`)
     * plus any preserved source rows for disabled-but-still-installed plugin sources.
     */
    fun resetDefaults(
        discoveredPluginRowIds: List<String>,
        preservedDisabledSourceRowIds: List<String> = emptyList(),
    ): List<HomeRowEntity> {
        val out = ArrayList<HomeRowEntity>(HomeRowIds.defaultBuiltInRows())
        val seen = out.mapTo(HashSet()) { it.rowId }
        for (rowId in discoveredPluginRowIds) {
            if (isSourceRow(rowId) && seen.add(rowId)) {
                out += HomeRowEntity(rowId = rowId, position = out.size, enabled = true)
            }
        }
        for (rowId in preservedDisabledSourceRowIds) {
            if (isSourceRow(rowId) && seen.add(rowId)) {
                out += HomeRowEntity(rowId = rowId, position = out.size, enabled = true)
            }
        }
        return normalizePositions(out)
    }

    private fun normalizePositions(rows: List<HomeRowEntity>): List<HomeRowEntity> =
        rows.mapIndexed { i, r -> if (r.position == i) r else r.copy(position = i) }
}

/**
 * Structural refresh policy for incremental (non-fullReset) background updates on Home rows:
 * - [HEAD_PREPEND]: merged rows (`最近添加`/`电影`/`剧集`/`其他视频`) prepend newly added items at
 *   index 0 while preserving existing valid cards' relative order and dropping only DB-confirmed
 *   removals.
 * - [STABLE_IN_PLACE]: `接下来看` keeps existing displayed order intact during background refreshes
 *   (so Hero at index 0 NEVER swaps out mid-browse; newly discovered entries append to tail and
 *   full timestamp re-sorting runs ONLY on playback exit / explicit full reset).
 * - [FULL_REPLACE]: replaces order with latest slice on unhovered refresh.
 */
enum class HomeRowRefreshMode {
    HEAD_PREPEND,
    STABLE_IN_PLACE,
    FULL_REPLACE,
}

/**
 * Per-row ray-hover stability controller (`ux-spec.md` §3.11.4):
 * - Same-key metadata / poster URL changes ALWAYS apply in place immediately (real posters
 *   cross-fade in 240 ms without changing card position or key).
 * - While `isHovered == true`, ALL structural changes (prepends, removals, key migrations,
 *   or ordering changes) are buffered instead of mutating displayed positions.
 * - When the ray leaves the row (`isHovered == false`, after caller's 300 ms delay), [flushPending]
 *   commits all buffered structural changes in ONE atomic swap.
 * - [trackedKeys] returns the union of displayed and buffered keys so deletions that happen while
 *   a row is hovered are confirmed and purged from [pendingTarget] before flush.
 */
class RayBufferedHomeRowController<T>(
    private val keyOf: (T) -> String,
    private val maxItems: Int,
    private val refreshMode: HomeRowRefreshMode = HomeRowRefreshMode.HEAD_PREPEND,
) {
    constructor(
        keyOf: (T) -> String,
        maxItems: Int,
        headPrependOnly: Boolean,
    ) : this(
        keyOf = keyOf,
        maxItems = maxItems,
        refreshMode = if (headPrependOnly) HomeRowRefreshMode.HEAD_PREPEND else HomeRowRefreshMode.FULL_REPLACE,
    )

    var displayed: List<T> = emptyList()
        private set
    var isHovered: Boolean = false
        private set

    private var pendingTarget: List<T>? = null
    private var hasBufferedChanges: Boolean = false

    fun hasPendingBuffer(): Boolean = hasBufferedChanges

    /** Union of displayed keys and buffered pending keys (for authoritative DB removal checks). */
    fun trackedKeys(): Set<String> {
        val out = LinkedHashSet<String>((displayed.size + (pendingTarget?.size ?: 0)) * 2)
        for (item in displayed) out += keyOf(item)
        pendingTarget?.forEach { out += keyOf(it) }
        return out
    }

    fun onHoverChanged(hovered: Boolean) {
        isHovered = hovered
    }

    /**
     * Replaces the row immediately when unhovered (or when [forceCommit] is true, e.g. playback
     * exit / screen re-entry); while actively hovered with `forceCommit == false`, updates existing
     * keys in place and buffers the fresh list until hover ends.
     */
    fun resetToFresh(freshItems: List<T>, forceCommit: Boolean = false): List<T> {
        val clean = freshItems.distinctBy(keyOf).take(maxItems)
        if (forceCommit || !isHovered || displayed.isEmpty()) {
            displayed = clean
            pendingTarget = null
            hasBufferedChanges = false
            return displayed
        }
        displayed = applyInPlaceSameKeyUpdates(displayed, clean)
        if (displayed.map(keyOf) != clean.map(keyOf)) {
            pendingTarget = clean
            hasBufferedChanges = true
        } else {
            pendingTarget = null
            hasBufferedChanges = false
        }
        return displayed
    }

    /**
     * Applies an incremental background refresh with authoritative [confirmedRemovedKeys].
     * - Same-key updates (such as posterUrl arriving) apply immediately even while hovered.
     * - Structural changes commit immediately when `!isHovered`, or stay buffered until
     *   [flushPending] when `isHovered`.
     */
    fun applyRefresh(
        incoming: List<T>,
        confirmedRemovedKeys: Set<String> = emptySet(),
    ): List<T> {
        val cleanIncoming = incoming.distinctBy(keyOf).take(maxItems)
        if (displayed.isEmpty()) {
            displayed = cleanIncoming
            pendingTarget = null
            hasBufferedChanges = false
            return displayed
        }

        val target = computeStructuralTarget(
            base = pendingTarget ?: displayed,
            incoming = cleanIncoming,
            confirmedRemovedKeys = confirmedRemovedKeys,
        )

        if (!isHovered) {
            displayed = target
            pendingTarget = null
            hasBufferedChanges = false
            return displayed
        }

        // Hovered: update existing keys' metadata/poster in place immediately without moving cards
        val inPlace = applyInPlaceSameKeyUpdates(displayed, cleanIncoming)
        displayed = inPlace
        if (inPlace != target) {
            pendingTarget = target
            hasBufferedChanges = true
        } else {
            pendingTarget = null
            hasBufferedChanges = false
        }
        return displayed
    }

    /** Commits all buffered structural changes in one atomic swap once ray is no longer hovering. */
    fun flushPending(): List<T> {
        if (isHovered || !hasBufferedChanges) return displayed
        val target = pendingTarget ?: return displayed
        displayed = target
        pendingTarget = null
        hasBufferedChanges = false
        return displayed
    }

    private fun applyInPlaceSameKeyUpdates(current: List<T>, incoming: List<T>): List<T> {
        if (current.isEmpty() || incoming.isEmpty()) return current
        val byKey = HashMap<String, T>(incoming.size * 2)
        for (item in incoming) byKey[keyOf(item)] = item
        return current.map { existing -> byKey[keyOf(existing)] ?: existing }
    }

    private fun computeStructuralTarget(
        base: List<T>,
        incoming: List<T>,
        confirmedRemovedKeys: Set<String>,
    ): List<T> {
        if (refreshMode == HomeRowRefreshMode.FULL_REPLACE) {
            return incoming
        }

        val incomingByKey = LinkedHashMap<String, T>(incoming.size * 2)
        for (item in incoming) incomingByKey[keyOf(item)] = item

        val baseKeys = base.mapTo(HashSet(base.size * 2), keyOf)
        val removedSet = confirmedRemovedKeys.filterTo(LinkedHashSet()) { it in baseKeys && it !in incomingByKey }

        // Pair confirmed-removed keys 1-for-1 at their exact slot if an unclaimed incoming key
        // sits at the same index (e.g. `file:...` -> `tmdb:movie:N` migration without shifting neighbors).
        val slotReplacements = HashMap<String, T>()
        val claimedNewKeys = HashSet<String>()
        base.forEachIndexed { idx, item ->
            val oldKey = keyOf(item)
            if (oldKey in removedSet) {
                val candidate = incoming.getOrNull(idx)
                val candKey = candidate?.let(keyOf)
                if (candidate != null && candKey != null && candKey !in baseKeys && claimedNewKeys.add(candKey)) {
                    slotReplacements[oldKey] = candidate
                }
            }
        }

        // Preserve existing valid items in their current relative order (updating metadata in place)
        val placedKeys = HashSet<String>((base.size + incoming.size) * 2)
        val body = ArrayList<T>(base.size)
        for (item in base) {
            val k = keyOf(item)
            val replacement = slotReplacements[k]
            if (replacement != null) {
                val rk = keyOf(replacement)
                if (placedKeys.add(rk)) body += replacement
            } else if (k !in removedSet) {
                val updated = incomingByKey[k] ?: item
                if (placedKeys.add(k)) body += updated
            }
        }

        // Newly discovered items: HEAD_PREPEND inserts at index 0; STABLE_IN_PLACE appends at tail
        // so Hero / index 0 never jumps during background scan refreshes.
        val added = ArrayList<T>()
        for (item in incoming) {
            val k = keyOf(item)
            if (k !in baseKeys && placedKeys.add(k)) {
                added += item
            }
        }

        val combined = when {
            added.isEmpty() -> body
            refreshMode == HomeRowRefreshMode.STABLE_IN_PLACE -> body + added
            else -> added + body
        }
        return combined.take(maxItems)
    }
}

/** Immutable Home merged-rows snapshot consumed by `HomeScreen` and `SettingsScreen`. */
data class HomeLibrarySnapshot(
    val loadedOnce: Boolean = false,
    val upNext: List<UpNextEntry> = emptyList(),
    val recent: List<LibraryTitleCardRow> = emptyList(),
    val movies: List<LibraryTitleCardRow> = emptyList(),
    val series: List<LibraryTitleCardRow> = emptyList(),
    val favorites: List<HomeFavoriteRow> = emptyList(),
    val otherVideos: List<LibraryFileEntity> = emptyList(),
    val nonEmptyRowIds: Set<String> = emptySet(),
    val loadError: Throwable? = null,
) {
    fun isEmptyForRow(rowId: String): Boolean = rowId !in nonEmptyRowIds
}

/** Loader abstraction allowing [HomeLibraryFeed] to be unit-tested on JVM with or without Room. */
interface HomeLibraryDataSource {
    suspend fun loadUpNext(limit: Int): List<UpNextEntry>
    suspend fun loadRecent(limit: Int): List<LibraryTitleCardRow>
    suspend fun loadMovies(limit: Int): List<LibraryTitleCardRow>
    suspend fun loadSeries(limit: Int): List<LibraryTitleCardRow>
    suspend fun loadFavorites(limit: Int): List<HomeFavoriteRow>
    suspend fun loadOtherVideos(limit: Int): List<LibraryFileEntity>

    suspend fun findExistingRecentKeys(keys: Collection<String>): Set<String>
    suspend fun findExistingMovieKeys(keys: Collection<String>): Set<String>
    suspend fun findExistingSeriesKeys(keys: Collection<String>): Set<String>
    suspend fun findExistingFavoriteKeys(keys: Collection<String>): Set<String>
    suspend fun findExistingOtherKeys(keys: Collection<String>): Set<String>
}

/**
 * Throttled, playback-aware, DB-existence-verified Home library feed (`ux-spec.md` §3.11.1–§3.11.4):
 * - Suspends recomputation while playback is active (`playbackActiveFlow == true`), then runs ONE
 *   immediate full recompute as soon as playback ends so the just-watched work moves cleanly to
 *   Hero & 「接下来看」 #1.
 * - Throttles background scan bursts (`>= 1 s`), querying ONLY enabled merged rows (bounded to
 *   20 / 30 items per row — O(1) cost even on 20,000-file libraries).
 * - Confirms removals against authoritative DB existence queries before dropping any displayed card.
 * - Keeps per-row [RayBufferedHomeRowController] state so hovering one row freezes ONLY that row
 *   while other rows continue updating; leaving a hovered row commits buffered updates cleanly.
 */
class HomeLibraryFeed(
    private val dataSource: HomeLibraryDataSource,
    private val enabledRowIdsProvider: () -> Set<String>,
    private val throttleMs: Long = LibraryGridWindowMerger.LIVE_REFRESH_THROTTLE_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val mutex = Mutex()
    private val upNextCtrl = RayBufferedHomeRowController<UpNextEntry>(
        keyOf = { it.stableKey },
        maxItems = HomeRowLimits.UP_NEXT,
        refreshMode = HomeRowRefreshMode.STABLE_IN_PLACE,
    )
    private val recentCtrl = RayBufferedHomeRowController<LibraryTitleCardRow>(
        keyOf = { it.titleKey },
        maxItems = HomeRowLimits.RECENT,
        refreshMode = HomeRowRefreshMode.HEAD_PREPEND,
    )
    private val moviesCtrl = RayBufferedHomeRowController<LibraryTitleCardRow>(
        keyOf = { it.titleKey },
        maxItems = HomeRowLimits.MOVIES,
        refreshMode = HomeRowRefreshMode.HEAD_PREPEND,
    )
    private val seriesCtrl = RayBufferedHomeRowController<LibraryTitleCardRow>(
        keyOf = { it.titleKey },
        maxItems = HomeRowLimits.SERIES,
        refreshMode = HomeRowRefreshMode.HEAD_PREPEND,
    )
    private val favoritesCtrl = RayBufferedHomeRowController<HomeFavoriteRow>(
        keyOf = { it.titleKey },
        maxItems = HomeRowLimits.FAVORITES,
        refreshMode = HomeRowRefreshMode.HEAD_PREPEND,
    )
    private val otherCtrl = RayBufferedHomeRowController<LibraryFileEntity>(
        keyOf = { "${it.sourceId}\u0000${it.itemId}" },
        maxItems = HomeRowLimits.OTHER,
        refreshMode = HomeRowRefreshMode.HEAD_PREPEND,
    )

    private val _state = MutableStateFlow(HomeLibrarySnapshot())
    val state: StateFlow<HomeLibrarySnapshot> = _state.asStateFlow()

    private val dirtyChannel = Channel<RefreshTrigger>(Channel.CONFLATED)
    private var lastRefreshAtMs: Long = Long.MIN_VALUE / 4

    /** Bumped by [purgeAndRefresh]; a pass that read Room before the bump publishes nothing. */
    private var purgeGeneration: Long = 0L

    enum class RefreshTrigger {
        THROTTLED,
        IMMEDIATE_FULL,
        PLAYBACK_EXIT,
    }

    fun requestThrottledRefresh() {
        dirtyChannel.trySend(RefreshTrigger.THROTTLED)
    }

    fun requestImmediateRefresh() {
        dirtyChannel.trySend(RefreshTrigger.IMMEDIATE_FULL)
    }

    /**
     * A source just dropped out (hidden, or locked again): empties every row at once, hovered or
     * buffered or not, so nothing it held stays on screen, then reloads from Room. A pass already
     * reading when this runs is thrown away rather than published.
     */
    suspend fun purgeAndRefresh() {
        mutex.withLock {
            purgeGeneration++
            for (ctrl in allControllers()) {
                ctrl.onHoverChanged(false)
            }
            upNextCtrl.resetToFresh(emptyList(), forceCommit = true)
            recentCtrl.resetToFresh(emptyList(), forceCommit = true)
            moviesCtrl.resetToFresh(emptyList(), forceCommit = true)
            seriesCtrl.resetToFresh(emptyList(), forceCommit = true)
            favoritesCtrl.resetToFresh(emptyList(), forceCommit = true)
            otherCtrl.resetToFresh(emptyList(), forceCommit = true)
            _state.value = HomeLibrarySnapshot()
        }
        dirtyChannel.trySend(RefreshTrigger.IMMEDIATE_FULL)
    }

    suspend fun run(
        invalidationFlow: Flow<Unit>,
        playbackActiveFlow: StateFlow<Boolean>,
    ) = coroutineScope {
        val invJob = launch {
            invalidationFlow.collect {
                dirtyChannel.trySend(RefreshTrigger.THROTTLED)
            }
        }
        val playbackJob = launch {
            var wasPlaying = playbackActiveFlow.value
            playbackActiveFlow.collect { playing ->
                if (wasPlaying && !playing) {
                    // Exiting playback -> clear stale hovers and recompute once immediately (§3.11.4)
                    dirtyChannel.trySend(RefreshTrigger.PLAYBACK_EXIT)
                }
                wasPlaying = playing
            }
        }

        try {
            if (playbackActiveFlow.value) {
                playbackActiveFlow.first { !it }
            }
            refreshNow(fullReset = true)

            for (trigger in dirtyChannel) {
                if (playbackActiveFlow.value) {
                    playbackActiveFlow.first { !it }
                    // Drain stale triggers, clear any stale hover state, and perform one fresh recompute after playback
                    while (dirtyChannel.tryReceive().isSuccess) {
                        // drained
                    }
                    clearAllHovers()
                    refreshNow(fullReset = true)
                    continue
                }
                when (trigger) {
                    RefreshTrigger.THROTTLED -> {
                        val elapsed = clockMs() - lastRefreshAtMs
                        if (elapsed < throttleMs) {
                            delay(throttleMs - elapsed)
                        }
                        // Coalesce burst triggers; upgrade if an immediate/playback-exit arrived while waiting
                        var nextFull = false
                        var hadPlaybackExit = false
                        while (true) {
                            when (dirtyChannel.tryReceive().getOrNull()) {
                                null -> break
                                RefreshTrigger.PLAYBACK_EXIT -> {
                                    hadPlaybackExit = true
                                    nextFull = true
                                }
                                RefreshTrigger.IMMEDIATE_FULL -> nextFull = true
                                RefreshTrigger.THROTTLED -> Unit
                            }
                        }
                        if (playbackActiveFlow.value) {
                            playbackActiveFlow.first { !it }
                            clearAllHovers()
                            refreshNow(fullReset = true)
                        } else {
                            if (hadPlaybackExit) clearAllHovers()
                            refreshNow(fullReset = nextFull)
                        }
                    }
                    RefreshTrigger.PLAYBACK_EXIT -> {
                        while (dirtyChannel.tryReceive().isSuccess) {
                            // drained
                        }
                        clearAllHovers()
                        refreshNow(fullReset = true)
                    }
                    RefreshTrigger.IMMEDIATE_FULL -> {
                        var hadPlaybackExit = false
                        while (true) {
                            val polled = dirtyChannel.tryReceive().getOrNull() ?: break
                            if (polled == RefreshTrigger.PLAYBACK_EXIT) hadPlaybackExit = true
                        }
                        if (hadPlaybackExit) clearAllHovers()
                        refreshNow(fullReset = true)
                    }
                }
            }
        } finally {
            invJob.cancel()
            playbackJob.cancel()
        }
    }

    /** Executes one bounded refresh pass (public for deterministic JVM testing). */
    suspend fun refreshNow(fullReset: Boolean = false) {
        val enabled = enabledRowIdsProvider()
        val generation = mutex.withLock { purgeGeneration }
        // Always check non-empty rows for enabled rows; skip heavy SQL for disabled rows
        try {
            val upNextFullPool = if (HomeRowIds.UP_NEXT in enabled) {
                val trackedCount = mutex.withLock { upNextCtrl.trackedKeys().size }
                dataSource.loadUpNext(maxOf(HomeRowLimits.UP_NEXT, trackedCount + HomeRowLimits.UP_NEXT))
            } else {
                emptyList()
            }
            val upNextFresh = upNextFullPool.take(HomeRowLimits.UP_NEXT)
            val recentFresh = if (HomeRowIds.RECENT in enabled) {
                dataSource.loadRecent(HomeRowLimits.RECENT)
            } else {
                emptyList()
            }
            val moviesFresh = if (HomeRowIds.MOVIES in enabled) {
                dataSource.loadMovies(HomeRowLimits.MOVIES)
            } else {
                emptyList()
            }
            val seriesFresh = if (HomeRowIds.SERIES in enabled) {
                dataSource.loadSeries(HomeRowLimits.SERIES)
            } else {
                emptyList()
            }
            val favoritesFresh = if (HomeRowIds.FAVORITES in enabled) {
                dataSource.loadFavorites(HomeRowLimits.FAVORITES)
            } else {
                emptyList()
            }
            val otherFresh = if (HomeRowIds.OTHER in enabled) {
                dataSource.loadOtherVideos(HomeRowLimits.OTHER)
            } else {
                emptyList()
            }

            // Authoritative DB existence confirmation over BOTH displayed AND buffered pending keys
            val (upNextRemoved, recentMissing, moviesMissing, seriesMissing, favMissing, otherMissing) = mutex.withLock {
                val uPoolKeys = upNextFullPool.mapTo(HashSet(upNextFullPool.size * 2)) { it.stableKey }
                val uRemoved = if (HomeRowIds.UP_NEXT in enabled) {
                    upNextCtrl.trackedKeys().filterTo(LinkedHashSet()) { it !in uPoolKeys }
                } else {
                    emptySet()
                }
                val rCand = if (HomeRowIds.RECENT in enabled) missingTrackedKeys(recentCtrl.trackedKeys(), recentFresh) { it.titleKey } else emptyList()
                val mCand = if (HomeRowIds.MOVIES in enabled) missingTrackedKeys(moviesCtrl.trackedKeys(), moviesFresh) { it.titleKey } else emptyList()
                val sCand = if (HomeRowIds.SERIES in enabled) missingTrackedKeys(seriesCtrl.trackedKeys(), seriesFresh) { it.titleKey } else emptyList()
                val fCand = if (HomeRowIds.FAVORITES in enabled) missingTrackedKeys(favoritesCtrl.trackedKeys(), favoritesFresh) { it.titleKey } else emptyList()
                val oCand = if (HomeRowIds.OTHER in enabled) missingTrackedKeys(otherCtrl.trackedKeys(), otherFresh) { "${it.sourceId}\u0000${it.itemId}" } else emptyList()
                MissingCandidates(uRemoved, rCand, mCand, sCand, fCand, oCand)
            }

            val recentRemoved = confirmAbsent(recentMissing) { dataSource.findExistingRecentKeys(it) }
            val moviesRemoved = confirmAbsent(moviesMissing) { dataSource.findExistingMovieKeys(it) }
            val seriesRemoved = confirmAbsent(seriesMissing) { dataSource.findExistingSeriesKeys(it) }
            val favRemoved = confirmAbsent(favMissing) { dataSource.findExistingFavoriteKeys(it) }
            val otherRemoved = confirmAbsent(otherMissing) { dataSource.findExistingOtherKeys(it) }

            mutex.withLock {
                // Purged while reading: these rows may hold a source that just dropped out
                if (generation != purgeGeneration) return
                val upNext = if (fullReset || HomeRowIds.UP_NEXT !in enabled) {
                    upNextCtrl.resetToFresh(upNextFresh)
                } else {
                    upNextCtrl.applyRefresh(upNextFresh, upNextRemoved)
                }
                val recent = if (fullReset || HomeRowIds.RECENT !in enabled) {
                    recentCtrl.resetToFresh(recentFresh)
                } else {
                    recentCtrl.applyRefresh(recentFresh, recentRemoved)
                }
                val movies = if (fullReset || HomeRowIds.MOVIES !in enabled) {
                    moviesCtrl.resetToFresh(moviesFresh)
                } else {
                    moviesCtrl.applyRefresh(moviesFresh, moviesRemoved)
                }
                val series = if (fullReset || HomeRowIds.SERIES !in enabled) {
                    seriesCtrl.resetToFresh(seriesFresh)
                } else {
                    seriesCtrl.applyRefresh(seriesFresh, seriesRemoved)
                }
                val favorites = if (fullReset || HomeRowIds.FAVORITES !in enabled) {
                    favoritesCtrl.resetToFresh(favoritesFresh)
                } else {
                    favoritesCtrl.applyRefresh(favoritesFresh, favRemoved)
                }
                val other = if (fullReset || HomeRowIds.OTHER !in enabled) {
                    otherCtrl.resetToFresh(otherFresh)
                } else {
                    otherCtrl.applyRefresh(otherFresh, otherRemoved)
                }

                lastRefreshAtMs = clockMs()
                publishLocked(upNext, recent, movies, series, favorites, other, loadError = null)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            lastRefreshAtMs = clockMs()
            _state.update { s -> s.copy(loadedOnce = true, loadError = t) }
        }
    }

    suspend fun setRowHovered(rowId: String, hovered: Boolean): Boolean = mutex.withLock {
        val ctrl = controllerFor(rowId) ?: return@withLock false
        ctrl.onHoverChanged(hovered)
        !hovered && ctrl.hasPendingBuffer()
    }

    suspend fun flushRowIfEligible(rowId: String) {
        mutex.withLock {
            val ctrl = controllerFor(rowId) ?: return
            if (ctrl.isHovered || !ctrl.hasPendingBuffer()) return
            ctrl.flushPending()
            publishLocked(
                upNext = upNextCtrl.displayed,
                recent = recentCtrl.displayed,
                movies = moviesCtrl.displayed,
                series = seriesCtrl.displayed,
                favorites = favoritesCtrl.displayed,
                other = otherCtrl.displayed,
                loadError = _state.value.loadError,
            )
        }
    }

    suspend fun clearRowHoverAndFlush(rowId: String) {
        mutex.withLock {
            val ctrl = controllerFor(rowId) ?: return
            ctrl.onHoverChanged(false)
            if (ctrl.hasPendingBuffer()) {
                ctrl.flushPending()
                publishCurrentLocked()
            }
        }
    }

    /** Clears hover flags on all rows (e.g. leaving Home / exiting playback) and flushes buffered updates. */
    suspend fun clearAllHovers() {
        mutex.withLock {
            var flushedAny = false
            for (ctrl in allControllers()) {
                ctrl.onHoverChanged(false)
                if (ctrl.hasPendingBuffer()) {
                    ctrl.flushPending()
                    flushedAny = true
                }
            }
            if (flushedAny) {
                publishCurrentLocked()
            }
        }
    }

    suspend fun hasPendingForRow(rowId: String): Boolean = mutex.withLock {
        controllerFor(rowId)?.hasPendingBuffer() == true
    }

    private fun allControllers(): List<RayBufferedHomeRowController<*>> =
        listOf(upNextCtrl, recentCtrl, moviesCtrl, seriesCtrl, favoritesCtrl, otherCtrl)

    private fun publishCurrentLocked() {
        publishLocked(
            upNext = upNextCtrl.displayed,
            recent = recentCtrl.displayed,
            movies = moviesCtrl.displayed,
            series = seriesCtrl.displayed,
            favorites = favoritesCtrl.displayed,
            other = otherCtrl.displayed,
            loadError = _state.value.loadError,
        )
    }

    private fun controllerFor(rowId: String): RayBufferedHomeRowController<*>? = when (rowId) {
        HomeRowIds.UP_NEXT -> upNextCtrl
        HomeRowIds.RECENT -> recentCtrl
        HomeRowIds.MOVIES -> moviesCtrl
        HomeRowIds.SERIES -> seriesCtrl
        HomeRowIds.FAVORITES -> favoritesCtrl
        HomeRowIds.OTHER -> otherCtrl
        else -> null
    }

    private fun publishLocked(
        upNext: List<UpNextEntry>,
        recent: List<LibraryTitleCardRow>,
        movies: List<LibraryTitleCardRow>,
        series: List<LibraryTitleCardRow>,
        favorites: List<HomeFavoriteRow>,
        other: List<LibraryFileEntity>,
        loadError: Throwable?,
    ) {
        val nonEmpty = HashSet<String>(8)
        if (upNext.isNotEmpty()) nonEmpty += HomeRowIds.UP_NEXT
        if (recent.isNotEmpty()) nonEmpty += HomeRowIds.RECENT
        if (movies.isNotEmpty()) nonEmpty += HomeRowIds.MOVIES
        if (series.isNotEmpty()) nonEmpty += HomeRowIds.SERIES
        if (favorites.isNotEmpty()) nonEmpty += HomeRowIds.FAVORITES
        if (other.isNotEmpty()) nonEmpty += HomeRowIds.OTHER
        _state.value = HomeLibrarySnapshot(
            loadedOnce = true,
            upNext = upNext,
            recent = recent,
            movies = movies,
            series = series,
            favorites = favorites,
            otherVideos = other,
            nonEmptyRowIds = nonEmpty,
            loadError = loadError,
        )
    }

    private data class MissingCandidates(
        val upNextRemoved: Set<String>,
        val recent: List<String>,
        val movies: List<String>,
        val series: List<String>,
        val favorites: List<String>,
        val other: List<String>,
    )

    private fun <T> missingTrackedKeys(
        tracked: Set<String>,
        incoming: List<T>,
        keyOf: (T) -> String,
    ): List<String> {
        if (tracked.isEmpty()) return emptyList()
        val incomingKeys = incoming.mapTo(HashSet(incoming.size * 2), keyOf)
        val missing = ArrayList<String>()
        for (k in tracked) {
            if (k !in incomingKeys) missing += k
        }
        return missing
    }

    private suspend fun confirmAbsent(
        candidates: List<String>,
        queryExisting: suspend (Collection<String>) -> Set<String>,
    ): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val existing = queryExisting(candidates)
        return candidates.filterTo(LinkedHashSet()) { it !in existing }
    }
}
