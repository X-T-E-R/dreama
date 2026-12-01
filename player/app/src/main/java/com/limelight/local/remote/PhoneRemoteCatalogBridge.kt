package com.limelight.local.remote

import android.content.Context
import com.limelight.LimeLog
import com.limelight.local.library.LibraryQueryEngine
import com.limelight.local.media.FilterGroup
import com.limelight.local.media.FilterSelection
import com.limelight.local.media.FiltersSpec
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.MediaSource
import com.limelight.local.media.QueryableMediaSource
import com.limelight.local.media.SourceBrowseSpec
import com.limelight.local.media.SourceCapabilityResolver
import com.limelight.local.media.SourceFilterContract
import com.limelight.local.media.WallDatabase
import com.limelight.local.plugin.PluginCapability
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.privacy.PrivacySnapshot
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.search.PluginSearchableSource
import com.limelight.local.search.SearchKindFilter
import com.limelight.local.search.SearchRowStatus
import com.limelight.local.search.SearchSourceClassifier
import com.limelight.local.search.SearchableSource
import com.limelight.local.search.StatelessSourceSearch
import com.limelight.local.wall.PluginHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.Locale

/**
 * HTTP status + JSON body pair returned by `:9978` catalog/open endpoints so
 * callers distinguish 400 (bad input), 409/503 (host unavailable), and 429 (search busy).
 */
data class RemoteHttpJsonResult(
    val status: Int,
    val bodyJson: String,
)

/**
 * Snapshot of active library + plugin catalog sources available to `:9978` without
 * holding any UI or ViewModel state (works identically when `LocalPlayerXR` runs alone).
 */
interface RemoteCatalogDataSource {
    suspend fun listPluginSources(): List<PluginMediaSource>
    suspend fun listSearchableSources(): List<SearchableSource>
    suspend fun searchLibrary(query: String, limitPerSection: Int): com.limelight.local.library.LibraryQuickSearchResult?
}

/**
 * Application-scoped production [RemoteCatalogDataSource] backed directly by [PluginHost]
 * and [WallDatabase] (`LibraryQueryEngine`), completely isolated from `WallModel.searchAggregator`.
 */
class AppRemoteCatalogDataSource(
    private val appContext: Context,
) : RemoteCatalogDataSource {

    override suspend fun listPluginSources(): List<PluginMediaSource> {
        val host = PluginHost.get(appContext)
        runCatching { host.awaitBuiltInReady() }
        val pendingIds = host.pendingInstanceIds.value
        val pkgsById = host.store.listPackages().associateBy { it.pluginId }
        val instances = host.store.listInstances()
        val out = ArrayList<PluginMediaSource>()
        for (inst in instances) {
            if (inst.instanceId in pendingIds || !inst.enabled) continue
            val sourceId = PluginMediaSource.sourceIdFor(inst.instanceId)
            if (PhoneRemoteCatalogBridge.isSourceExcludedForRemote(sourceId)) continue
            val pkg = pkgsById[inst.pluginId] ?: continue
            if (!pkg.enabled || pkg.needsPermissionReconfirm) continue
            val src = runCatching { host.openSource(inst.instanceId) }.getOrNull() ?: continue
            if (!src.isClosed && !PhoneRemoteCatalogBridge.isSourceExcludedForRemote(src.source.id)) {
                out += src
            }
        }
        return out
    }

    override suspend fun listSearchableSources(): List<SearchableSource> {
        val host = PluginHost.get(appContext)
        val instances = runCatching { host.store.listInstances() }.getOrDefault(emptyList())
        val instById = instances.associateBy { it.instanceId }
        val plugins = listPluginSources()
        val out = ArrayList<SearchableSource>()
        for (plugin in plugins) {
            if (!plugin.capabilities.contains(PluginCapability.SEARCH)) continue
            val knownNeedsAuth = instById[plugin.instanceId]?.authState == "NEEDS_AUTH"
            val typeLabel = SearchSourceClassifier.typeLabelFor(plugin, "插件")
            out += PluginSearchableSource(
                plugin = plugin,
                typeLabel = typeLabel,
                knownNeedsAuth = knownNeedsAuth,
            )
        }
        return out
    }

    override suspend fun searchLibrary(
        query: String,
        limitPerSection: Int,
    ): com.limelight.local.library.LibraryQuickSearchResult? {
        val engine = LibraryQueryEngine(WallDatabase.get(appContext))
        return engine.searchLibrary(query = query, limitPerSection = limitPerSection)
    }
}

/**
 * Stateless catalog & remote-open bridge for `:9978` (`/api/sources`, `/api/search`, `/api/open`).
 *
 * Security & architectural invariants:
 * - Never touches `WallModel.searchAggregator` (zero cross-cancellation with headset UI, P1-5).
 * - Projects ONLY allowlisted metadata fields (sourceId, itemId, title, subtitle, kind, isPlayable,
 *   titleKey); never emits stream URLs, auth headers, cookies, or plugin-internal tokens.
 * - Uses [SourceCapabilityResolver] before querying `filtersForCategory` (P0-1) and
 *   [SourceFilterContract.reconcile] before scoped browse/search (P0-2).
 */
object PhoneRemoteCatalogBridge {
    const val LIBRARY_SOURCE_ID = "__library__"
    private const val SOURCE_FILTERS_TIMEOUT_MS = 3_000L
    private const val SOURCES_OVERALL_TIMEOUT_MS = 5_000L
    private const val SEARCH_OVERALL_TIMEOUT_MS = 12_000L
    private const val MAX_ITEMS_PER_SOURCE = 24
    internal const val NOT_FOUND_SOURCE_ERROR_JSON = """{"ok":false,"error":"未找到指定播放源"}"""

    @Volatile
    internal var privacySnapshotOverride: (() -> PrivacySnapshot)? = null

    internal fun currentPrivacySnapshot(): PrivacySnapshot =
        privacySnapshotOverride?.invoke()
            ?: if (SourcePrivacy.isInitialized) SourcePrivacy.state.value else PrivacySnapshot.UNLOADED

    internal fun isSourceExcludedForRemote(sourceId: String): Boolean =
        currentPrivacySnapshot().isExcluded(sourceId)

    internal fun isSourceEditableForRemote(sourceId: String): Boolean {
        val snapshot = currentPrivacySnapshot()
        return snapshot.loaded &&
            !snapshot.isHidden(sourceId) &&
            !snapshot.isLockedNow(sourceId) &&
            !snapshot.isResetPending(sourceId)
    }

    fun listSourcesJson(dataSource: RemoteCatalogDataSource): String = runBlocking(Dispatchers.IO) {
        val plugins = runCatching { dataSource.listPluginSources() }.getOrDefault(emptyList())
            .filterNot { isSourceExcludedForRemote(it.source.id) }
        val searchables = runCatching { dataSource.listSearchableSources() }.getOrDefault(emptyList())
            .filterNot { isSourceExcludedForRemote(it.sourceId) }

        val seenIds = LinkedHashSet<String>()
        val uniquePlugins = plugins.filter { seenIds.add(it.source.id) }
        val uniqueSearchables = searchables.filter { seenIds.add(it.sourceId) }

        val resolvedPair = withTimeoutOrNull(SOURCES_OVERALL_TIMEOUT_MS) {
            coroutineScope {
                val pluginJobs = uniquePlugins.map { plugin ->
                    async {
                        val resolved = withTimeoutOrNull(SOURCE_FILTERS_TIMEOUT_MS) {
                            SourceCapabilityResolver.resolve(plugin, MediaSource.ROOT)
                        }
                        val hasFilters = resolved?.hasFiltersCapability == true && resolved.filterSpecError == null
                        val spec = if (hasFilters) resolved.filtersSpec else FiltersSpec.EMPTY
                        buildJsonObject {
                            put("sourceId", plugin.source.id)
                            put("name", plugin.source.name)
                            put("kind", plugin.source.kind.name)
                            put("searchable", plugin.supportsSearch)
                            put("hasFilters", hasFilters)
                            put("supportsSearchWithFilters", resolved?.supportsSearchWithFilters == true)
                            put("supportsBrowseQuery", resolved?.supportsBrowseQuery == true)
                            if (hasFilters && spec.hasAnyControls) {
                                put("filtersSpec", serializeFiltersSpec(spec))
                            }
                        }
                    }
                }
                val searchableJobs = uniqueSearchables.map { src ->
                    async {
                        val media = src.mediaSource
                        val resolved = if (media != null) {
                            withTimeoutOrNull(SOURCE_FILTERS_TIMEOUT_MS) {
                                SourceCapabilityResolver.resolve(media, MediaSource.ROOT)
                            }
                        } else {
                            null
                        }
                        val specFromSearchable = if (resolved == null && src.supportsFilters) {
                            withTimeoutOrNull(SOURCE_FILTERS_TIMEOUT_MS) {
                                runCatching { src.filtersForSearch() }.getOrNull()
                            }
                        } else {
                            null
                        }
                        val effectiveSpec = resolved?.filtersSpec ?: specFromSearchable ?: FiltersSpec.EMPTY
                        val hasFilters = (resolved?.hasFiltersCapability == true && resolved.filterSpecError == null) ||
                            specFromSearchable != null
                        buildJsonObject {
                            put("sourceId", src.sourceId)
                            put("name", src.displayName)
                            put("kind", src.sourceKind.name)
                            put("searchable", true)
                            put("hasFilters", hasFilters)
                            put("supportsSearchWithFilters", effectiveSpec.supportsSearchWithFilters)
                            put("supportsBrowseQuery", effectiveSpec.supportsBrowseQuery)
                            if (hasFilters && effectiveSpec.hasAnyControls) {
                                put("filtersSpec", serializeFiltersSpec(effectiveSpec))
                            }
                        }
                    }
                }
                pluginJobs.awaitAll() to searchableJobs.awaitAll()
            }
        }
        val resolvedPlugins = resolvedPair?.first ?: uniquePlugins.map { plugin ->
            buildJsonObject {
                put("sourceId", plugin.source.id)
                put("name", plugin.source.name)
                put("kind", plugin.source.kind.name)
                put("searchable", plugin.supportsSearch)
                put("hasFilters", false)
                put("supportsSearchWithFilters", false)
                put("supportsBrowseQuery", false)
            }
        }
        val resolvedSearchables = resolvedPair?.second ?: uniqueSearchables.map { src ->
            buildJsonObject {
                put("sourceId", src.sourceId)
                put("name", src.displayName)
                put("kind", src.sourceKind.name)
                put("searchable", true)
                put("hasFilters", false)
                put("supportsSearchWithFilters", false)
                put("supportsBrowseQuery", false)
            }
        }

        val sourcesJson = buildJsonArray {
            add(
                buildJsonObject {
                    put("sourceId", LIBRARY_SOURCE_ID)
                    put("name", "合并影视库")
                    put("kind", "LIBRARY")
                    put("searchable", true)
                    put("hasFilters", false)
                    put("supportsSearchWithFilters", false)
                    put("supportsBrowseQuery", false)
                },
            )
            for (obj in resolvedPlugins) {
                val sid = obj.str("sourceId").orEmpty()
                if (sid.isNotEmpty() && !isSourceExcludedForRemote(sid)) add(obj)
            }
            for (obj in resolvedSearchables) {
                val sid = obj.str("sourceId").orEmpty()
                if (sid.isNotEmpty() && !isSourceExcludedForRemote(sid)) add(obj)
            }
        }

        buildJsonObject {
            put("ok", true)
            put("sources", sourcesJson)
        }.toString()
    }

    fun searchJson(
        dataSource: RemoteCatalogDataSource,
        body: JsonObject,
    ): RemoteHttpJsonResult {
        val query = body.str("query")?.trim() ?: body.str("q")?.trim().orEmpty()
        val sourceId = body.str("sourceId")?.trim()?.takeIf { it.isNotEmpty() && it != "all" }
        val categoryId = body.str("categoryId")?.trim().orEmpty()
        val sort = body.str("sort")?.trim()?.takeIf { it.isNotEmpty() }
        val kindFilter = parseKindFilter(body.str("kind"))
        val rawFilters = parseFilterSelections(body["filters"] as? JsonObject)

        if (query.isEmpty() && (sourceId == null || sourceId == LIBRARY_SOURCE_ID)) {
            return RemoteHttpJsonResult(400, """{"ok":false,"error":"请输入搜索关键词或选择播放源筛选"}""")
        }
        if (sourceId != null && sourceId != LIBRARY_SOURCE_ID && isSourceExcludedForRemote(sourceId)) {
            return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
        }

        return try {
            val result = runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(SEARCH_OVERALL_TIMEOUT_MS) {
                    executeStatelessSearchOrBrowse(
                        dataSource = dataSource,
                        query = query,
                        sourceId = sourceId,
                        categoryId = categoryId,
                        sort = sort,
                        kindFilter = kindFilter,
                        rawFilters = rawFilters,
                    )
                }
            }
            result ?: RemoteHttpJsonResult(504, """{"ok":false,"error":"搜索超时，请缩小范围重试"}""")
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LimeLog.warning("depth3d: remote /api/search failed: ${t.javaClass.simpleName}")
            RemoteHttpJsonResult(
                500,
                buildJsonObject {
                    put("ok", false)
                    put("error", t.message ?: "搜索失败")
                }.toString(),
            )
        }
    }

    private suspend fun executeStatelessSearchOrBrowse(
        dataSource: RemoteCatalogDataSource,
        query: String,
        sourceId: String?,
        categoryId: String,
        sort: String?,
        kindFilter: SearchKindFilter,
        rawFilters: Map<String, FilterSelection>,
    ): RemoteHttpJsonResult {
        val itemsOut = ArrayList<JsonObject>()
        val sourceNotes = ArrayList<JsonObject>()

        // 1. Merged Library (always included on global search or explicit __library__)
        if (query.isNotEmpty() && (sourceId == null || sourceId == LIBRARY_SOURCE_ID)) {
            val libResult = runCatching {
                dataSource.searchLibrary(query, MAX_ITEMS_PER_SOURCE)
            }.getOrNull()
            if (libResult != null) {
                if (kindFilter == SearchKindFilter.ALL || kindFilter == SearchKindFilter.MOVIE) {
                    for (m in libResult.movies) {
                        itemsOut += projectLibraryTitleCard(m)
                    }
                }
                if (kindFilter == SearchKindFilter.ALL || kindFilter == SearchKindFilter.SERIES) {
                    for (s in libResult.series) {
                        itemsOut += projectLibraryTitleCard(s)
                    }
                }
                if (kindFilter == SearchKindFilter.ALL || kindFilter == SearchKindFilter.VIDEO) {
                    for (f in libResult.otherVideos) {
                        itemsOut += projectLibraryOtherFile(f)
                    }
                }
                sourceNotes += buildJsonObject {
                    put("sourceId", LIBRARY_SOURCE_ID)
                    put("name", "合并影视库")
                    put("status", if (libResult.isEmpty) "empty" else "ok")
                    put("count", libResult.totalCount)
                }
            }
        }

        if (sourceId == LIBRARY_SOURCE_ID) {
            return RemoteHttpJsonResult(
                200,
                buildJsonObject {
                    put("ok", true)
                    put("query", query)
                    put("total", itemsOut.size)
                    put("items", JsonArray(itemsOut))
                    put("sources", JsonArray(sourceNotes))
                }.toString(),
            )
        }

        // 2. Scoped browse mode (empty query + explicit target source with sort/filters/category)
        if (query.isEmpty() && sourceId != null) {
            if (isSourceExcludedForRemote(sourceId)) {
                return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
            }
            val targetMedia = findMediaSource(dataSource, sourceId)
            if (targetMedia == null || isSourceExcludedForRemote(targetMedia.source.id)) {
                return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
            }
            val resolved = SourceCapabilityResolver.resolve(targetMedia, categoryId)
            val reconciled = if (resolved.hasFiltersCapability && resolved.filterSpecError == null) {
                SourceFilterContract.reconcile(resolved.filtersSpec, sort, rawFilters)
            } else {
                SourceFilterContract.reconcile(null, sort, rawFilters)
            }
            val spec = SourceBrowseSpec(
                sourceId = sourceId,
                categoryId = categoryId,
                query = "",
                sort = reconciled.effectiveSort,
                selections = reconciled.effectiveSelections,
            )
            val page = if (targetMedia is QueryableMediaSource) {
                targetMedia.browseScoped(
                    spec = spec,
                    cursor = null,
                    filtersSpec = if (resolved.hasFiltersCapability) resolved.filtersSpec else null,
                )
            } else {
                targetMedia.browse(categoryId, page = 0)
            }
            val filtered = page.items.filter { kindFilter.matches(it) }.take(MAX_ITEMS_PER_SOURCE)
            if (isSourceExcludedForRemote(sourceId)) {
                return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
            }
            for (item in filtered) {
                itemsOut += projectMediaItem(sourceId, targetMedia.source.name, item)
            }
            sourceNotes += buildJsonObject {
                put("sourceId", sourceId)
                put("name", targetMedia.source.name)
                put("status", if (filtered.isEmpty()) "empty" else "ok")
                put("count", filtered.size)
            }
            return RemoteHttpJsonResult(
                200,
                buildJsonObject {
                    put("ok", true)
                    put("query", "")
                    put("mode", "browse")
                    put("total", itemsOut.size)
                    put("items", JsonArray(itemsOut))
                    put("sources", JsonArray(sourceNotes))
                }.toString(),
            )
        }

        // 3. Stateless multi-source or targeted plugin search via StatelessSourceSearch (P1-5)
        val allSearchables = runCatching { dataSource.listSearchableSources() }.getOrDefault(emptyList())
            .filterNot { isSourceExcludedForRemote(it.sourceId) }
        val targets = if (sourceId != null) {
            if (isSourceExcludedForRemote(sourceId)) {
                return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
            }
            allSearchables.filter { it.sourceId == sourceId }
        } else {
            allSearchables
        }
        if (sourceId != null && targets.isEmpty()) {
            return RemoteHttpJsonResult(404, NOT_FOUND_SOURCE_ERROR_JSON)
        }

        var targetFiltersSpec: FiltersSpec? = null
        var reconciledSort: String? = null
        var reconciledFilters: Map<String, FilterSelection> = emptyMap()
        if (sourceId != null && targets.size == 1 && (sort != null || rawFilters.isNotEmpty())) {
            val single = targets.first()
            targetFiltersSpec = single.mediaSource?.let {
                SourceCapabilityResolver.resolve(it, MediaSource.ROOT).takeIf { r ->
                    r.hasFiltersCapability && r.filterSpecError == null
                }?.filtersSpec
            } ?: runCatching { single.filtersForSearch() }.getOrNull()
            val rec = SourceFilterContract.reconcile(targetFiltersSpec, sort, rawFilters)
            reconciledSort = rec.effectiveSort
            reconciledFilters = rec.effectiveSelections
        }

        if (targets.isNotEmpty()) {
            val result = StatelessSourceSearch.searchAll(
                rawQuery = query,
                sources = targets,
                kindFilter = kindFilter,
                sort = reconciledSort,
                filters = reconciledFilters,
                filtersTargetSourceId = sourceId,
                filtersSpec = targetFiltersSpec,
                ioDispatcher = Dispatchers.IO,
            )
            for (row in result.rows) {
                if (isSourceExcludedForRemote(row.sourceId)) continue
                when (val st = row.status) {
                    is SearchRowStatus.Results -> {
                        val capped = st.items.take(MAX_ITEMS_PER_SOURCE)
                        for (item in capped) {
                            itemsOut += projectMediaItem(row.sourceId, row.displayName, item)
                        }
                        sourceNotes += buildJsonObject {
                            put("sourceId", row.sourceId)
                            put("name", row.displayName)
                            put("status", "ok")
                            put("count", capped.size)
                        }
                    }
                    is SearchRowStatus.NeedsAuth -> {
                        sourceNotes += buildJsonObject {
                            put("sourceId", row.sourceId)
                            put("name", row.displayName)
                            put("status", "needs_auth")
                            put("count", 0)
                        }
                    }
                    is SearchRowStatus.TimedOut -> {
                        sourceNotes += buildJsonObject {
                            put("sourceId", row.sourceId)
                            put("name", row.displayName)
                            put("status", "timeout")
                            put("count", 0)
                        }
                    }
                    is SearchRowStatus.RateLimited -> {
                        sourceNotes += buildJsonObject {
                            put("sourceId", row.sourceId)
                            put("name", row.displayName)
                            put("status", "rate_limited")
                            put("count", 0)
                        }
                    }
                    is SearchRowStatus.Failed -> {
                        sourceNotes += buildJsonObject {
                            put("sourceId", row.sourceId)
                            put("name", row.displayName)
                            put("status", "failed")
                            put("count", 0)
                        }
                    }
                    else -> Unit
                }
            }
            val visibleNames = targets.filterNot { isSourceExcludedForRemote(it.sourceId) }
                .map { it.displayName }
                .toSet()
            for (emptyName in result.emptySourceNames) {
                if (emptyName !in visibleNames) continue
                sourceNotes += buildJsonObject {
                    put("name", emptyName)
                    put("status", "empty")
                    put("count", 0)
                }
            }
        }

        return RemoteHttpJsonResult(
            200,
            buildJsonObject {
                put("ok", true)
                put("query", query)
                put("mode", "search")
                put("total", itemsOut.size)
                put("items", JsonArray(itemsOut))
                put("sources", JsonArray(sourceNotes))
            }.toString(),
        )
    }

    /**
     * Parses a `POST /api/open` JSON payload into the frozen [RemoteOpenTarget] contract.
     * Returns `null` when required fields for the requested target type are missing or invalid.
     */
    fun parseOpenTarget(body: JsonObject): RemoteOpenTarget? {
        val rawType = (body.str("target") ?: body.str("type"))?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val sourceId = body.str("sourceId")?.trim().orEmpty()
        val itemId = body.str("itemId")?.trim().orEmpty()
        val title = body.str("title")?.trim()?.takeIf { it.isNotEmpty() }
        val titleKey = body.str("titleKey")?.trim().orEmpty()
        val categoryId = body.str("categoryId")?.trim().orEmpty()
        val query = body.str("query")?.trim().orEmpty()
        val sort = body.str("sort")?.trim()?.takeIf { it.isNotEmpty() }
        val filters = parseFilterSelections(body["filters"] as? JsonObject)

        return when (rawType) {
            "play_source_item", "play" -> {
                if (sourceId.isEmpty() || itemId.isEmpty()) return null
                val startMs = (body["startMs"] as? JsonPrimitive)?.longOrNull?.coerceAtLeast(0L) ?: 0L
                val parentId = body.str("parentId")?.trim()?.takeIf { it.isNotEmpty() }
                val siblingQueue = parseSiblingQueue(body["siblingQueue"] as? JsonArray)
                RemoteOpenTarget.PlaySourceItem(
                    sourceId = sourceId,
                    itemId = itemId,
                    title = title,
                    startMs = startMs,
                    parentId = parentId,
                    siblingQueue = siblingQueue,
                )
            }
            "source_item_detail", "plugin_item", "detail" -> {
                if (sourceId.isEmpty() || itemId.isEmpty()) return null
                RemoteOpenTarget.SourceItemDetail(
                    sourceId = sourceId,
                    itemId = itemId,
                    title = title,
                )
            }
            "library_title" -> {
                val key = titleKey.ifEmpty { itemId }
                if (key.isEmpty()) return null
                RemoteOpenTarget.LibraryTitle(titleKey = key)
            }
            "source_browse", "plugin_browse", "browse" -> {
                if (sourceId.isEmpty()) return null
                RemoteOpenTarget.SourceBrowse(
                    sourceId = sourceId,
                    categoryId = categoryId.ifEmpty { MediaSource.ROOT },
                    title = title,
                    query = query,
                    sort = sort,
                    filters = filters,
                )
            }
            "global_search", "search" -> {
                val targetSourceId = body.str("targetSourceId")?.trim()?.takeIf { it.isNotEmpty() && it != "all" }
                    ?: sourceId.takeIf { it.isNotEmpty() && it != "all" }
                if (query.isEmpty() && filters.isEmpty() && sort == null) return null
                RemoteOpenTarget.GlobalSearch(
                    query = query,
                    targetSourceId = targetSourceId,
                    sort = sort,
                    filters = filters,
                )
            }
            else -> null
        }
    }

    internal fun parseFilterSelections(obj: JsonObject?): Map<String, FilterSelection> {
        if (obj == null || obj.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, FilterSelection>()
        for ((rawKey, elem) in obj) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            when (elem) {
                is JsonPrimitive -> {
                    val v = elem.contentOrNull?.trim().orEmpty()
                    if (v.isNotEmpty()) {
                        out[key] = FilterSelection.Single(v)
                    }
                }
                is JsonArray -> {
                    val vals = elem.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                    if (vals.isNotEmpty()) {
                        out[key] = FilterSelection.Multi(vals)
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    private fun parseSiblingQueue(arr: JsonArray?): List<Pair<String, String>> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>(arr.size)
        for (elem in arr) {
            val obj = elem as? JsonObject ?: continue
            val id = obj.str("itemId")?.trim()?.takeIf { it.isNotEmpty() }
                ?: obj.str("id")?.trim()?.takeIf { it.isNotEmpty() }
                ?: continue
            val t = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: id
            out += id to t
        }
        return out
    }

    private suspend fun findMediaSource(
        dataSource: RemoteCatalogDataSource,
        sourceId: String,
    ): MediaSource? {
        dataSource.listPluginSources().firstOrNull { it.source.id == sourceId }?.let { return it }
        return dataSource.listSearchableSources().firstOrNull { it.sourceId == sourceId }?.mediaSource
    }

    private fun parseKindFilter(raw: String?): SearchKindFilter = when (raw?.trim()?.uppercase(Locale.ROOT)) {
        "MOVIE" -> SearchKindFilter.MOVIE
        "SERIES", "EPISODE" -> SearchKindFilter.SERIES
        "VIDEO", "LIVE" -> SearchKindFilter.VIDEO
        else -> SearchKindFilter.ALL
    }

    private fun projectLibraryTitleCard(row: com.limelight.local.library.LibraryTitleCardRow): JsonObject {
        val parts = ArrayList<String>(3)
        parts += if (row.kind.equals("SERIES", ignoreCase = true)) "剧集" else "电影"
        row.year?.let { parts += it.toString() }
        row.rating?.takeIf { it > 0f }?.let { parts += String.format(Locale.US, "★ %.1f", it) }
        return buildJsonObject {
            put("sourceId", LIBRARY_SOURCE_ID)
            put("sourceName", "合并影视库")
            put("itemId", row.titleKey)
            put("titleKey", row.titleKey)
            put("title", row.title)
            put("subtitle", parts.joinToString(" · "))
            put("kind", row.kind)
            row.year?.let { put("year", it) }
            row.rating?.let { put("rating", it.toDouble()) }
            put("isPlayable", false)
            put("openTarget", "library_title")
        }
    }

    private fun projectLibraryOtherFile(file: com.limelight.local.library.LibraryFileEntity): JsonObject {
        val parts = ArrayList<String>(3)
        file.parsedYear?.let { parts += it.toString() }
        file.height?.takeIf { it > 0 }?.let { h ->
            parts += when {
                h >= 2000 -> "4K"
                h >= 1000 -> "1080P"
                else -> "${h}p"
            }
        }
        file.hdr?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }?.let { parts += it }
        val displayTitle = file.parsedTitle.ifBlank { file.fileName }
        return buildJsonObject {
            put("sourceId", file.sourceId)
            put("sourceName", "合并影视库")
            put("itemId", file.itemId)
            put("title", displayTitle)
            put("subtitle", parts.joinToString(" · ").ifEmpty { file.fileName })
            put("kind", "VIDEO")
            file.parsedYear?.let { put("year", it) }
            put("isPlayable", true)
            put("openTarget", "play_source_item")
        }
    }

    private fun projectMediaItem(sourceId: String, sourceName: String, item: Item): JsonObject {
        val isPlayable = !item.isFolder &&
            item.kind != ItemKind.SERIES &&
            item.kind != ItemKind.SEASON &&
            item.kind != ItemKind.COLLECTION &&
            item.kind != ItemKind.PERSON &&
            item.episodes.isEmpty() &&
            item.seasons.isEmpty()
        val subParts = ArrayList<String>(3)
        item.year?.let { subParts += it.toString() }
        item.rating?.takeIf { it > 0f }?.let { subParts += String.format(Locale.US, "★ %.1f", it) }
        item.subtitle?.trim()?.takeIf { it.isNotEmpty() }?.let { subParts += it }
        if (subParts.isEmpty() && item.badges.isNotEmpty()) {
            subParts += item.badges.take(3).joinToString(" · ")
        }
        return buildJsonObject {
            put("sourceId", sourceId)
            put("sourceName", sourceName)
            put("itemId", item.id)
            put("title", item.title)
            put("subtitle", subParts.joinToString(" · "))
            put("kind", item.kind.name)
            item.year?.let { put("year", it) }
            item.rating?.let { put("rating", it.toDouble()) }
            item.parentId?.let { put("parentId", it) }
            put("isPlayable", isPlayable)
            put("openTarget", if (isPlayable) "play_source_item" else "source_item_detail")
        }
    }

    private fun serializeFiltersSpec(spec: FiltersSpec): JsonObject = buildJsonObject {
        spec.defaultSort?.let { put("defaultSort", it) }
        put("supportsSearchWithFilters", spec.supportsSearchWithFilters)
        put("supportsBrowseQuery", spec.supportsBrowseQuery)
        put(
            "sorts",
            buildJsonArray {
                for (opt in spec.sorts) {
                    add(
                        buildJsonObject {
                            put("value", opt.value)
                            put("label", opt.label)
                            opt.count?.let { put("count", it) }
                        },
                    )
                }
            },
        )
        put(
            "filters",
            buildJsonArray {
                for (g in spec.filters) {
                    add(serializeFilterGroup(g))
                }
            },
        )
    }

    private fun serializeFilterGroup(group: FilterGroup): JsonObject = buildJsonObject {
        put("key", group.key)
        put("label", group.label)
        put("kind", group.kind.wireName)
        put("searchable", group.searchable)
        put("onValue", group.onValue)
        group.pairedToggle?.let { pt ->
            put(
                "pairedToggle",
                buildJsonObject {
                    put("key", pt.key)
                    put("label", pt.label)
                    pt.hint?.let { put("hint", it) }
                    put("onValue", pt.onValue)
                    put("defaultOn", pt.defaultOn)
                },
            )
        }
        group.yearRange?.let { yr ->
            put(
                "yearRange",
                buildJsonObject {
                    put("min", yr.min)
                    put("max", yr.max)
                },
            )
            put("allowMonth", group.allowMonth)
        }
        if (group.sections.isNotEmpty()) {
            put(
                "sections",
                buildJsonArray {
                    for (sec in group.sections) {
                        add(
                            buildJsonObject {
                                put("id", sec.id)
                                put("label", sec.label)
                                put(
                                    "options",
                                    buildJsonArray {
                                        for (o in sec.options) {
                                            add(
                                                buildJsonObject {
                                                    put("value", o.value)
                                                    put("label", o.label)
                                                    o.count?.let { put("count", it) }
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }
        put(
            "options",
            buildJsonArray {
                for (o in group.options) {
                    add(
                        buildJsonObject {
                            put("value", o.value)
                            put("label", o.label)
                            o.count?.let { put("count", it) }
                        },
                    )
                }
            },
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}
