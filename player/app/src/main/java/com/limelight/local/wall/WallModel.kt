package com.limelight.local.wall

import android.app.Application
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.limelight.LimeLog
import com.limelight.R
import com.limelight.local.WebDav
import com.limelight.local.library.FileKeyCodec
import com.limelight.local.library.FixMatchApplyResult
import com.limelight.local.library.FixMatchBatchScope
import com.limelight.local.library.FixMatchCandidate
import com.limelight.local.library.FixMatchEpisodePreview
import com.limelight.local.library.FixMatchIdLookupResult
import com.limelight.local.library.FixMatchSearchResult
import com.limelight.local.library.FixMatchUndoToken
import com.limelight.local.library.HomeFavoriteRow
import com.limelight.local.library.HomeFavoriteSync
import com.limelight.local.library.HomeLibraryDataSource
import com.limelight.local.library.HomeLibraryFeed
import com.limelight.local.library.HomeLibrarySnapshot
import com.limelight.local.library.HomeRowConfigMerger
import com.limelight.local.library.HomeRowEntity
import com.limelight.local.library.HomeRowIds
import com.limelight.local.library.HomeRowLimits
import com.limelight.local.library.InstalledMetadataPluginInfo
import com.limelight.local.library.LibraryFacetCount
import com.limelight.local.library.LibraryFileEntity
import com.limelight.local.library.LibraryFileStats
import com.limelight.local.library.LibraryFilterSpec
import com.limelight.local.library.LibraryFixMatchManager
import com.limelight.local.library.LibraryQueryEngine
import com.limelight.local.library.LibraryQuickSearchResult
import com.limelight.local.library.LibraryScanner
import com.limelight.local.library.LibrarySortOrder
import com.limelight.local.library.LibrarySourceEntity
import com.limelight.local.library.LibraryTab
import com.limelight.local.library.LibraryTitleCardRow
import com.limelight.local.library.LibraryWatchState
import com.limelight.local.library.LibraryYearBucket
import com.limelight.local.library.MediaStoreLocalLibraryDriver
import com.limelight.local.library.MetaArtCache
import com.limelight.local.library.MetadataPluginEntry
import com.limelight.local.library.MetadataPluginOrderMerger
import com.limelight.local.library.MetadataPluginPrefs
import com.limelight.local.library.MetadataPluginProvider
import com.limelight.local.library.PluginFavoriteKey
import com.limelight.local.library.PluginShelfDescriptor
import com.limelight.local.library.ScanProgress
import com.limelight.local.library.SharedPrefsMetadataPluginPrefs
import com.limelight.local.library.TitleEntity
import com.limelight.local.library.TitleEpisodeEntity
import com.limelight.local.library.TitleKind
import com.limelight.local.library.TitlePersonEntity
import com.limelight.local.library.TitlePrefsEntity
import com.limelight.local.library.TitleSeasonEntity
import com.limelight.local.library.TmdbClient
import com.limelight.local.library.TmdbProvider
import com.limelight.local.library.TmdbSeasonDetail
import com.limelight.local.library.TmdbStatus
import com.limelight.local.library.UpNextEntry
import com.limelight.local.library.UpNextPluginEntry
import com.limelight.local.library.UpNextResolver
import com.limelight.local.library.SmbLibraryDriver
import com.limelight.local.library.WebDavLibraryDriver
import com.limelight.local.media.Artworks
import com.limelight.local.media.Item
import com.limelight.local.media.ItemKind
import com.limelight.local.media.ItemNotFoundException
import com.limelight.local.media.LocalVideoSource
import com.limelight.local.media.MediaSource
import com.limelight.local.media.Shelf
import com.limelight.local.media.SourceKind
import com.limelight.local.media.WallDatabase
import com.limelight.local.media.WatchProgress
import com.limelight.local.media.SmbSource
import com.limelight.local.media.WebDavServerConfig
import com.limelight.local.media.WebDavSource
import com.limelight.local.usb.UsbVideoSource
import com.limelight.local.usb.UsbVolumeHelper
import com.limelight.local.smb.SmbClientPool
import com.limelight.local.smb.SmbConnector
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbShareEnum
import com.limelight.local.smb.SmbStore
import com.limelight.local.plugin.InstalledPluginEntity
import com.limelight.local.plugin.PluginCapability
import com.limelight.local.plugin.PluginInstanceEntity
import com.limelight.local.plugin.PluginLogEntry
import com.limelight.local.plugin.PluginManifest
import com.limelight.local.plugin.PluginMediaSource
import com.limelight.local.plugin.PluginRepoEntity
import com.limelight.local.plugin.PluginRepoIndex
import com.limelight.local.privacy.ForgottenPinReset
import com.limelight.local.privacy.PinCheckResult
import com.limelight.local.privacy.PrivacySnapshot
import com.limelight.local.privacy.SourcePrivacy
import com.limelight.local.search.PluginSearchableSource
import com.limelight.local.search.SearchAggregator
import com.limelight.local.search.SearchConfig
import com.limelight.local.search.SearchHistoryStore
import com.limelight.local.search.SearchSourceClassifier
import com.limelight.local.search.SearchableSource
import com.limelight.local.stream.AndroidPrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T) : Load<T>
    data class Failed(val error: Throwable) : Load<Nothing>
}

/** One 继续观看 card: what it is, where it came from, and where it was left. */
data class Resume(val source: MediaSource, val item: Item, val progress: WatchProgress)

/** Last successful plugin shelves + fetch timestamp for dimmed offline display (`home.html#error`). */
data class CachedPluginShelves(val shelves: List<Shelf>, val fetchedAtMs: Long)

/** Combined Room-only snapshot powering the merged Movie / Series detail screen (zero live I/O). */
data class LibraryTitleBundle(
    val title: TitleEntity?,
    val files: List<LibraryFileEntity>,
    val seasons: List<TitleSeasonEntity>,
    val episodes: List<TitleEpisodeEntity>,
    val people: List<TitlePersonEntity>,
    val prefs: TitlePrefsEntity?,
    val progressList: List<WatchProgress>,
)

/**
 * The wall's state across pages: the sources (local, WebDAV, and enabled plugin
 * instances), each one's home shelves, and 继续观看 from Room. Sources are asked
 * once and kept until the user asks again (重试) or comes back from the player,
 * since remote listings are network round trips.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WallModel(app: Application) : AndroidViewModel(app) {
    private val local = LocalVideoSource(app)
    private val webdavSources = MutableStateFlow<List<MediaSource>>(
        WebDav.loadAll(app).map(::WebDavSource),
    )
    private val usbSources = MutableStateFlow<List<MediaSource>>(
        UsbVolumeHelper.enumerateRemovableVolumes(app).map { UsbVideoSource(it, app) },
    )
    private val smbStore = SmbStore.of(app)
    private val smbSources = MutableStateFlow<List<MediaSource>>(smbStore.all().map(::SmbSource))
    val pluginHost: PluginHost = PluginHost.get(app)
    private val pluginSources = MutableStateFlow<List<MediaSource>>(emptyList())

    /**
     * All currently existing plugin source IDs (BOTH enabled and disabled instances whose package
     * is still installed). Stays `null` on cold start until the first Room emission completes so
     * [reconcileHomeRows] never strips stored `src:` rows before plugins finish loading.
     */
    private val knownPluginSourceIds = MutableStateFlow<Set<String>?>(null)

    private val pluginManager = WallPluginSourceManager(
        scope = viewModelScope,
        openSource = { instanceId -> pluginHost.openSource(instanceId) },
    )

    /**
     * Source privacy (隐藏 / 需要密码) for the whole process. Until it has been read every source
     * counts as left out, so nothing protected shows while it loads.
     */
    val privacy: StateFlow<PrivacySnapshot> get() = SourcePrivacy.state

    /**
     * Every configured source, the hidden and locked ones too. Only 设置 › 播放源与插件 and the
     * privacy prompts read this; everything that shows content reads [sources]. Plugin sources
     * left out by privacy are not open at all (see [WallPluginSourceManager.reconcile]), so they
     * are listed there from [pluginInstances] instead.
     */
    val configuredSources: StateFlow<List<MediaSource>> = combine(
        webdavSources,
        usbSources,
        smbSources,
        pluginSources,
    ) { wds, usbs, smb, plugins ->
        buildList {
            add(local)
            addAll(usbs)
            addAll(wds)
            addAll(smb)
            addAll(plugins)
        }
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        listOf(local) + usbSources.value + webdavSources.value + smbSources.value,
    )

    /**
     * The sources the wall shows: [configuredSources] without the hidden ones and, while the
     * privacy session is locked, without the protected ones. Home, 媒体库, 搜索, 继续观看, detail
     * pages and source pickers all read this, as they read only enabled plugins.
     */
    val sources: StateFlow<List<MediaSource>> = combine(configuredSources, SourcePrivacy.state) { all, p ->
        p.shownOnly(all) { it.source.id }
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        SourcePrivacy.state.value.shownOnly(configuredSources.value) { it.source.id },
    )

    private val _privacyEpoch = MutableStateFlow(0)

    /**
     * Goes up each time the shown sources change (one hidden, locked again, or opened). Screens
     * that keep their own pages of items (the 媒体库 grids) key on it and start over from Room.
     */
    val privacyEpoch: StateFlow<Int> get() = _privacyEpoch

    private val _appliedSourceVersions = MutableStateFlow<Map<String, Long>>(SourceConfigCoordinator.sourceVersions.value)

    /** Monotonic per-source configuration revision bumped after live source list swaps. */
    val sourceConfigVersions: StateFlow<Map<String, Long>> get() = _appliedSourceVersions

    private fun bumpAppliedSourceVersions(sourceIds: Collection<String>) {
        if (sourceIds.isEmpty()) return
        val coordVersions = SourceConfigCoordinator.sourceVersions.value
        val next = LinkedHashMap(_appliedSourceVersions.value)
        for (id in sourceIds) {
            val prev = next[id] ?: 0L
            val coordVer = coordVersions[id] ?: 0L
            next[id] = maxOf(prev + 1L, coordVer)
        }
        _appliedSourceVersions.value = next
    }

    val installedPlugins: StateFlow<List<InstalledPluginEntity>> =
        pluginHost.database.pluginPackages().observeAll()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val metadataPluginPrefs: MetadataPluginPrefs = SharedPrefsMetadataPluginPrefs.create(app)
    private val metadataPluginPrefsVersion = MutableStateFlow(0)

    /** Installed `metadata`-capable plugins ordered and toggleable for Settings › 资料来源 › 资料插件. */
    val metadataPlugins: StateFlow<List<MetadataPluginEntry>> = combine(
        installedPlugins,
        metadataPluginPrefsVersion,
    ) { pkgs, _ ->
        withContext(Dispatchers.IO) {
            val installedMeta = pkgs.mapNotNull { entity ->
                val manifest = runCatching { pluginHost.localizeManifest(entity) }.getOrNull()
                    ?: return@mapNotNull null
                if (PluginCapability.METADATA !in manifest.capabilities) return@mapNotNull null
                InstalledMetadataPluginInfo(
                    pluginId = entity.pluginId,
                    displayName = manifest.name.ifBlank { entity.name },
                    packageEnabled = entity.enabled,
                    needsPermissionReconfirm = entity.needsPermissionReconfirm,
                    installedAt = entity.installedAt,
                )
            }
            MetadataPluginOrderMerger.reconcile(
                installed = installedMeta,
                storedOrder = metadataPluginPrefs.getOrder(),
                disabledIds = metadataPluginPrefs.getDisabledIds(),
            )
        }
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    suspend fun setMetadataPluginEnabled(pluginId: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            val currentDisabled = metadataPluginPrefs.getDisabledIds()
            val nextDisabled = if (enabled) currentDisabled - pluginId else currentDisabled + pluginId
            metadataPluginPrefs.setDisabledIds(nextDisabled)
            if (enabled) {
                pluginHost.invalidateMetadataLookupCacheForPlugin(pluginId)
            }
        }
        pluginHost.invalidateMetadataPluginsCache()
        metadataPluginPrefsVersion.value++
    }

    suspend fun moveMetadataPluginUp(pluginId: String) {
        val current = metadataPlugins.value
        val nextEntries = MetadataPluginOrderMerger.moveUp(current, pluginId)
        val movedIds = current.indices
            .filter { i -> i < nextEntries.size && current[i].pluginId != nextEntries[i].pluginId }
            .map { nextEntries[it].pluginId }
            .ifEmpty { listOf(pluginId) }
        withContext(Dispatchers.IO) {
            metadataPluginPrefs.setOrder(nextEntries.map { it.pluginId })
            movedIds.forEach { pluginHost.invalidateMetadataLookupCacheForPlugin(it) }
        }
        pluginHost.invalidateMetadataPluginsCache()
        metadataPluginPrefsVersion.value++
    }

    suspend fun moveMetadataPluginDown(pluginId: String) {
        val current = metadataPlugins.value
        val nextEntries = MetadataPluginOrderMerger.moveDown(current, pluginId)
        val movedIds = current.indices
            .filter { i -> i < nextEntries.size && current[i].pluginId != nextEntries[i].pluginId }
            .map { nextEntries[it].pluginId }
            .ifEmpty { listOf(pluginId) }
        withContext(Dispatchers.IO) {
            metadataPluginPrefs.setOrder(nextEntries.map { it.pluginId })
            movedIds.forEach { pluginHost.invalidateMetadataLookupCacheForPlugin(it) }
        }
        pluginHost.invalidateMetadataPluginsCache()
        metadataPluginPrefsVersion.value++
    }

    val pluginInstances: StateFlow<List<PluginInstanceEntity>> =
        pluginHost.database.pluginInstances().observeAll()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Protected sources that are listed but closed right now, in the wall's source order, for the
     * locked tiles on Home and in 媒体库 › 按播放源. Name and kind only: nothing inside them.
     */
    val lockedSources: StateFlow<List<LockedSourceTile>> =
        combine(configuredSources, pluginInstances, SourcePrivacy.state) { all, insts, p ->
            if (!p.loaded || p.lockedVisibleIds.isEmpty()) return@combine emptyList()
            buildList {
                for (src in all) {
                    val id = src.source.id
                    if (src.source.kind != SourceKind.PLUGIN && id in p.lockedVisibleIds) {
                        add(LockedSourceTile(id, src.source.name, src.source.kind))
                    }
                }
                for (inst in insts) {
                    val id = PluginMediaSource.sourceIdFor(inst.instanceId)
                    if (id in p.lockedVisibleIds) add(LockedSourceTile(id, inst.displayName, SourceKind.PLUGIN))
                }
            }
        }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** A configured source's name, the hidden and locked ones too (plugins by instance name). */
    fun privacySourceName(sourceId: String): String {
        configuredSources.value.firstOrNull { it.source.id == sourceId }?.let { return it.source.name }
        if (sourceId.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX)) {
            val instanceId = sourceId.removePrefix(PluginHost.PLUGIN_SOURCE_PREFIX)
            pluginInstances.value.firstOrNull { it.instanceId == instanceId }?.let { return it.displayName }
        }
        return sourceDisplayName(sourceId)
    }

    /** Which of [titleKeys] still have a file in a source the wall shows. */
    suspend fun visibleLibraryTitleKeys(titleKeys: List<String>): Set<String> = withContext(Dispatchers.IO) {
        val db = WallDatabase.get(getApplication())
        titleKeys.distinct().chunked(500).flatMapTo(HashSet()) { chunk ->
            db.libraryFiles().listActiveByTitleKeys(chunk).mapNotNull { it.titleKey }
        }
    }

    /** The names of every source that has 需要密码 on, for the 忘记密码 warning. */
    fun protectedSourceNames(): List<String> {
        val p = SourcePrivacy.state.value
        val order = configuredSources.value.map { it.source.id } +
            pluginInstances.value.map { PluginMediaSource.sourceIdFor(it.instanceId) }
        return (p.lockedIds + p.resetPendingIds).sortedBy { id -> order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
            .map(::privacySourceName)
    }

    private val _pluginRepos = MutableStateFlow<List<PluginRepoEntity>>(emptyList())
    val pluginRepos: StateFlow<List<PluginRepoEntity>> get() = _pluginRepos

    val shelves = mutableStateMapOf<String, Load<List<Shelf>>>()
    val cachedPluginShelves = mutableStateMapOf<String, CachedPluginShelves>()

    private val homeRowsMutex = Mutex()

    /** Ordered and toggleable Home wall rows persisted in Room (`home_rows`). */
    val homeRows: StateFlow<List<HomeRowEntity>> =
        WallDatabase.get(app).homeRows().observeAll()
            .map { stored -> if (stored.isEmpty()) HomeRowIds.defaultBuiltInRows() else stored }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, HomeRowIds.defaultBuiltInRows())

    fun knownParentIdsForSource(sourceId: String): Map<String, String?> {
        val out = HashMap<String, String?>()
        val load = shelves[sourceId] as? Load.Ready
        load?.value?.forEach { shelf ->
            shelf.items.forEach { item ->
                if (!item.parentId.isNullOrBlank()) {
                    out[item.id] = item.parentId
                }
            }
        }
        return out
    }

    /** A WebDAV server found on the network while none is set up yet. */
    val discovered = MutableStateFlow<String?>(null)

    val continueWatching: StateFlow<Load<List<Resume>>> = combine(
        WallDatabase.get(app).progress().recent(40),
        sources,
        LibraryScanner.playbackActive,
    ) { rows, srcs, playing -> Triple(rows, srcs, playing) }
        .flatMapLatest { (rows, srcs, playing) ->
            // Suspend plugin detail() resolution while video playback is active (§3.11.4).
            if (playing) return@flatMapLatest emptyFlow()
            val db = WallDatabase.get(app)
            val progressDao = db.progress()
            // Skip resolving rows already indexed in active `library_files` (handled directly from
            // Room by `UpNextResolver` with zero live source I/O), keeping plugin & unindexed rows.
            val unindexedRows = withContext(Dispatchers.IO) {
                if (rows.isEmpty()) {
                    emptyList()
                } else {
                    val indexedPairs = HashSet<Pair<String, String>>()
                    for ((srcId, group) in rows.groupBy { it.sourceId }) {
                        val ids = group.map { it.itemId }.distinct()
                        for (chunk in ids.chunked(500)) {
                            for (f in db.libraryFiles().listActiveBySourceAndItemIds(srcId, chunk)) {
                                indexedPairs.add(f.sourceId to f.itemId)
                            }
                        }
                    }
                    rows.filter { (it.sourceId to it.itemId) !in indexedPairs }
                }
            }
            ContinueWatchingResolver.resolveFlow(
                rows = unindexedRows,
                sources = srcs,
                cachedItems = snapshotCachedShelfItems(),
                runForSource = { kind, block -> pluginManager.runWithConcurrencyLimit(kind, block) },
                onItemNotFound = { p ->
                    withContext(Dispatchers.IO) { progressDao.delete(p.sourceId, p.itemId) }
                },
            ).map { Load.Ready(it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), Load.Loading)

    private val homeDataSource: HomeLibraryDataSource = object : HomeLibraryDataSource {
        private val db get() = WallDatabase.get(getApplication())

        override suspend fun loadUpNext(limit: Int): List<UpNextEntry> = withContext(Dispatchers.IO) {
            val progressRows = db.progress().listRecent(200)
            val matchedFiles = ArrayList<LibraryFileEntity>()
            for ((srcId, group) in progressRows.groupBy { it.sourceId }) {
                val ids = group.map { it.itemId }.distinct()
                for (chunk in ids.chunked(500)) {
                    matchedFiles += db.libraryFiles().listActiveBySourceAndItemIds(srcId, chunk)
                }
            }
            val candidateTitleKeys = matchedFiles.mapNotNull { it.titleKey }.distinct()
            val allWorkFiles = ArrayList<LibraryFileEntity>()
            val titlesByKey = HashMap<String, TitleEntity>()
            val episodesByKey = HashMap<String, MutableList<TitleEpisodeEntity>>()
            val prefsByKey = HashMap<String, TitlePrefsEntity>()
            for (chunk in candidateTitleKeys.chunked(500)) {
                allWorkFiles += db.libraryFiles().listActiveByTitleKeys(chunk)
                for (t in db.titles().listByKeys(chunk)) titlesByKey[t.titleKey] = t
                for (ep in db.titles().listEpisodesByTitleKeys(chunk)) {
                    episodesByKey.getOrPut(ep.titleKey) { ArrayList() }.add(ep)
                }
                for (p in db.titlePrefs().listByKeys(chunk)) prefsByKey[p.titleKey] = p
            }
            // Combine work files and "other video" (`titleKey == null`) files matched from progress
            val combinedFiles = ArrayList<LibraryFileEntity>(allWorkFiles.size + matchedFiles.size)
            val seenPairs = HashSet<Pair<String, String>>()
            for (f in allWorkFiles) {
                if (seenPairs.add(f.sourceId to f.itemId)) combinedFiles += f
            }
            for (f in matchedFiles) {
                if (f.titleKey == null && seenPairs.add(f.sourceId to f.itemId)) combinedFiles += f
            }

            val pluginResumes = ((continueWatching.value as? Load.Ready)?.value).orEmpty().map { r ->
                UpNextPluginEntry(
                    sourceId = r.source.source.id,
                    sourceName = r.source.source.name,
                    item = r.item,
                    progress = r.progress,
                )
            }
            val srcs = sources.value
            val sourceOrder = srcs.map { it.source.id }
            val unavailableIds = srcs.filter { isSourceUnavailable(it.source.id) }.mapTo(HashSet()) { it.source.id }
            UpNextResolver.resolve(
                progressRows = progressRows,
                activeFiles = combinedFiles,
                titlesByKey = titlesByKey,
                episodesByTitleKey = episodesByKey,
                prefsByTitleKey = prefsByKey,
                pluginResumes = pluginResumes,
                sourceOrder = sourceOrder,
                unavailableSourceIds = unavailableIds,
                nowMs = System.currentTimeMillis(),
                limit = limit,
            )
        }

        override suspend fun loadRecent(limit: Int): List<LibraryTitleCardRow> =
            withContext(Dispatchers.IO) { db.titles().queryHomeRecentTitles(limit) }

        override suspend fun loadMovies(limit: Int): List<LibraryTitleCardRow> =
            withContext(Dispatchers.IO) { db.titles().queryHomeUnwatchedMovies(limit) }

        override suspend fun loadSeries(limit: Int): List<LibraryTitleCardRow> =
            withContext(Dispatchers.IO) { db.titles().queryHomeUnwatchedSeries(limit) }

        override suspend fun loadFavorites(limit: Int): List<HomeFavoriteRow> = withContext(Dispatchers.IO) {
            val p = SourcePrivacy.state.value
            val activeSourceIds = sources.value.mapTo(HashSet()) { it.source.id }
            db.titles().queryHomeFavorites(limit * 2)
                .filter { row ->
                    val pluginPair = PluginFavoriteKey.decode(row.titleKey)
                    pluginPair == null || (!p.isExcluded(pluginPair.first) && pluginPair.first in activeSourceIds)
                }
                .take(limit)
        }

        override suspend fun loadOtherVideos(limit: Int): List<LibraryFileEntity> =
            withContext(Dispatchers.IO) { db.libraryFiles().queryHomeOtherVideos(limit) }

        override suspend fun findExistingRecentKeys(keys: Collection<String>): Set<String> =
            chunkedKeyQuery(keys) { db.titles().listExistingRecentTitleKeys(it) }

        override suspend fun findExistingMovieKeys(keys: Collection<String>): Set<String> =
            chunkedKeyQuery(keys) { db.titles().listExistingUnwatchedMovieKeys(it) }

        override suspend fun findExistingSeriesKeys(keys: Collection<String>): Set<String> =
            chunkedKeyQuery(keys) { db.titles().listExistingUnwatchedSeriesKeys(it) }

        override suspend fun findExistingFavoriteKeys(keys: Collection<String>): Set<String> = withContext(Dispatchers.IO) {
            val p = SourcePrivacy.state.value
            val activeSourceIds = sources.value.mapTo(HashSet()) { it.source.id }
            val existing = chunkedKeyQuery(keys) { db.titles().listExistingFavoriteTitleKeys(it) }
            existing.filterTo(HashSet()) { k ->
                val pluginPair = PluginFavoriteKey.decode(k)
                pluginPair == null || (!p.isExcluded(pluginPair.first) && pluginPair.first in activeSourceIds)
            }
        }

        override suspend fun findExistingOtherKeys(keys: Collection<String>): Set<String> =
            findExistingLibraryOtherKeys(sourceId = null, keys = keys)

        private suspend fun chunkedKeyQuery(
            keys: Collection<String>,
            query: suspend (List<String>) -> List<String>,
        ): Set<String> = withContext(Dispatchers.IO) {
            if (keys.isEmpty()) return@withContext emptySet()
            val out = HashSet<String>(keys.size)
            for (chunk in keys.distinct().chunked(500)) {
                out.addAll(query(chunk))
            }
            out
        }
    }

    /** Throttled, playback-aware, DB-existence-verified feed powering Home's merged rows (§3.11.4). */
    val homeLibraryFeed: HomeLibraryFeed = HomeLibraryFeed(
        dataSource = homeDataSource,
        enabledRowIdsProvider = {
            homeRows.value.asSequence().filter { it.enabled }.mapTo(HashSet()) { it.rowId }
        },
    )

    val homeLibraryState: StateFlow<HomeLibrarySnapshot> get() = homeLibraryFeed.state

    val streaming = com.limelight.local.stream.StreamingController(app) {
        reloadSavedWebDav()
    }

    val searchHistory = SearchHistoryStore(
        historyStore = AndroidPrefsStore.namedPrefs(app, SearchHistoryStore.PREFS_NAME),
        settingsStore = AndroidPrefsStore.defaultPrefs(app),
    )

    val searchAggregator = SearchAggregator(scope = viewModelScope)

    /** Stateless Room v7 multi-dimensional filter, sort, facet, and quick-search engine. */
    val libraryQueryEngine: LibraryQueryEngine = LibraryQueryEngine(WallDatabase.get(app))

    /** Serial FIFO queue for LibraryScanner scan/remove mutations so save -> remove never races. */
    private val libraryMutationQueue = LibrarySourceMutationQueue(viewModelScope, Dispatchers.IO)

    private val _tmdbClient = MutableStateFlow<TmdbClient?>(null)
    val tmdbClient: StateFlow<TmdbClient?> get() = _tmdbClient

    private val _libraryScanProgress = MutableStateFlow<Map<String, ScanProgress>>(emptyMap())
    val libraryScanProgress: StateFlow<Map<String, ScanProgress>> get() = _libraryScanProgress

    private val _lastLibraryTab = MutableStateFlow<LibraryTab?>(cachedLastLibraryTab)
    val lastLibraryTab: StateFlow<LibraryTab?> get() = _lastLibraryTab

    @Volatile
    private var lastKnownWebDavName: String? = webdavSources.value.firstOrNull()?.source?.name

    /** Live per-source scan metadata from Room (`library_sources`). */
    val librarySourcesMeta: StateFlow<Map<String, LibrarySourceEntity>> =
        WallDatabase.get(app).librarySources().observeAll()
            .map { rows -> rows.associateBy { it.sourceId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Watch progress rows for "Other videos" (`titleKey IS NULL`). */
    val otherVideosProgressMap: StateFlow<Map<Pair<String, String>, WatchProgress>> =
        WallDatabase.get(app).progress().observeForOtherVideos(500)
            .map { rows -> rows.associateBy { it.sourceId to it.itemId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** Live library scan counts for Settings › 资料来源. */
    val libraryStats: StateFlow<LibraryFileStats> =
        WallDatabase.get(app).libraryFiles().observeStats()
            .distinctUntilChanged()
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                LibraryFileStats(total = 0, matched = 0, unmatched = 0, pending = 0),
            )

    /** Live list of unmatched files for Settings › 资料来源 › 没认出的 (collected lazily only when opened). */
    fun observeUnmatchedFilesForSettings(): Flow<List<LibraryFileEntity>> =
        WallDatabase.get(getApplication()).libraryFiles().observeUnmatchedForSettings()
            .distinctUntilChanged()

    @Volatile
    private var fixMatchManagerCache: LibraryFixMatchManager? = null

    private suspend fun getOrCreateFixMatchManager(): LibraryFixMatchManager {
        fixMatchManagerCache?.let { return it }
        return withContext(Dispatchers.IO) {
            fixMatchManagerCache ?: synchronized(this@WallModel) {
                fixMatchManagerCache ?: run {
                    val app = getApplication<Application>()
                    val client = _tmdbClient.value ?: TmdbClient.get(app).also { _tmdbClient.value = it }
                    LibraryFixMatchManager(
                        database = WallDatabase.get(app),
                        tmdbProvider = TmdbProvider(client),
                        metadataPluginProvider = MetadataPluginProvider(
                            bridge = pluginHost.createMetadataPluginBridge(metadataPluginPrefs),
                            languageProvider = { client.config.getLanguage() },
                        ),
                        onPrefetchPoster = { posterUrl ->
                            Artworks.prefetchMetaPoster(app, posterUrl)
                        },
                    ).also { fixMatchManagerCache = it }
                }
            }
        }
    }

    suspend fun fixMatchSearch(query: String, kind: TitleKind): FixMatchSearchResult =
        getOrCreateFixMatchManager().searchCandidates(query, kind)

    fun fixMatchSearchFlow(query: String, kind: TitleKind): Flow<FixMatchSearchResult> = kotlinx.coroutines.flow.flow {
        getOrCreateFixMatchManager().searchCandidatesFlow(query, kind).collect { emit(it) }
    }

    suspend fun fixMatchLookupById(digits: String, kind: TitleKind): FixMatchIdLookupResult =
        getOrCreateFixMatchManager().lookupByTmdbId(digits, kind)

    suspend fun fixMatchFindBatchScope(targetFile: LibraryFileEntity): FixMatchBatchScope =
        getOrCreateFixMatchManager().findBatchScope(targetFile)

    suspend fun fixMatchApply(
        targetFile: LibraryFileEntity,
        candidate: FixMatchCandidate,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().applyMatch(targetFile, candidate, applyToSiblings).also {
            if (it is FixMatchApplyResult.Applied) homeLibraryFeed.requestImmediateRefresh()
        }

    suspend fun fixMatchMarkOther(
        targetFile: LibraryFileEntity,
        applyToSiblings: Boolean,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().markAsOther(targetFile, applyToSiblings).also {
            if (it is FixMatchApplyResult.Applied) homeLibraryFeed.requestImmediateRefresh()
        }

    suspend fun fixMatchPreviewEpisode(
        file: LibraryFileEntity,
        season: Int,
        episode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchEpisodePreview =
        getOrCreateFixMatchManager().previewEpisodeAdjustment(file, season, episode, seasonCache)

    suspend fun fixMatchAdjustEpisode(
        file: LibraryFileEntity,
        season: Int,
        episode: Int,
        seasonCache: MutableMap<Int, TmdbSeasonDetail?>? = null,
    ): FixMatchApplyResult =
        getOrCreateFixMatchManager().adjustEpisodeNumber(file, season, episode, seasonCache).also {
            if (it is FixMatchApplyResult.Applied) homeLibraryFeed.requestImmediateRefresh()
        }

    suspend fun fixMatchUndo(token: FixMatchUndoToken) {
        getOrCreateFixMatchManager().undo(token)
        homeLibraryFeed.requestImmediateRefresh()
    }

    /** Local-only recent watch history (both in-progress and finished) for Search idle screen. */
    val recentWatchProgress: StateFlow<List<WatchProgress>> =
        WallDatabase.get(app).progress().recent(SearchConfig.MAX_IDLE_RECENT_WATCHED * 2)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Lookup map of local watch progress keyed by `(sourceId, itemId)` for Search direct-play & progress bars. */
    val recentWatchProgressMap: StateFlow<Map<Pair<String, String>, WatchProgress>> =
        WallDatabase.get(app).progress().recent(200)
            .map { rows -> rows.associateBy { it.sourceId to it.itemId } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    fun setRememberSearchHistory(enabled: Boolean) {
        searchHistory.setRememberEnabled(enabled)
    }

    /**
     * Resolves the currently live [PluginMediaSource] directly from [pluginHost] (bypassing any
     * stale [sources] snapshot while async post-login reconciliation is still running) so Search
     * retry and post-login refresh never execute against a shut-down runtime.
     */
    suspend fun resolveFreshSearchableSource(
        sourceId: String,
        genericPluginLabel: String,
    ): SearchableSource? {
        if (SourcePrivacy.state.value.isExcluded(sourceId)) return null
        val plugin = try {
            pluginHost.openSourceBySourceId(sourceId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return null
        if (plugin.isClosed || !plugin.capabilities.contains(PluginCapability.SEARCH)) return null
        val inst = runCatching {
            withContext(Dispatchers.IO) { pluginHost.store.getInstance(plugin.instanceId) }
        }.getOrNull()
        return PluginSearchableSource(
            plugin = plugin,
            typeLabel = SearchSourceClassifier.typeLabelFor(plugin, genericPluginLabel),
            knownNeedsAuth = inst?.authState == "NEEDS_AUTH",
        )
    }

    init {
        refreshAll()
        viewModelScope.launch {
            pluginHost.awaitBuiltInReady()
            refreshPluginRepos()
            combine(
                pluginHost.database.pluginPackages().observeAll(),
                pluginHost.database.pluginInstances().observeAll(),
                pluginHost.pendingInstanceIds,
                pluginHost.changes,
                // Waits for the first read: a protected plugin is never opened before it is known
                SourcePrivacy.state.filter { it.loaded }.map { it.excludedSourceIds }.distinctUntilChanged(),
            ) { pkgs, insts, pendingIds, _, excluded -> PluginReconcileInput(pkgs, insts, pendingIds, excluded) }
                .collect { (pkgs, insts, pendingIds, privacyExcluded) ->
                    refreshPluginRepos()
                    val playbackPluginIds = withContext(Dispatchers.IO) {
                        val ids = HashSet<String>()
                        for (pkg in pkgs) {
                            val manifest = runCatching {
                                com.limelight.local.plugin.ManifestParser.parseAndValidate(pkg.manifestJson)
                            }.getOrNull()
                            val isMetaOnly = manifest != null &&
                                com.limelight.local.plugin.PluginExportInspector.isMetadataOnly(pkg, manifest)
                            if (!isMetaOnly) {
                                ids += pkg.pluginId
                            }
                        }
                        ids
                    }
                    knownPluginSourceIds.value = insts
                        .asSequence()
                        .filter { it.pluginId in playbackPluginIds }
                        .mapTo(HashSet()) { PluginMediaSource.sourceIdFor(it.instanceId) }
                    val reconciled = pluginManager.reconcile(pkgs, insts, pendingIds, privacyExcluded)
                    // Clear transient in-memory runtime caches only; disabled plugins keep their
                    // persisted `home_rows` order/toggles and plugin favorites so re-enabling
                    // restores everything intact (actual deletion happens in deletePluginInstance
                    // and uninstallPlugin).
                    reconciled.removedSourceIds.forEach {
                        shelves.remove(it)
                        cachedPluginShelves.remove(it)
                        searchAggregator.invalidateSourceCache(it)
                    }
                    reconciled.changedSourceIds.forEach { searchAggregator.invalidateSourceCache(it) }
                    pluginSources.value = reconciled.sources
                    if (reconciled.changedSourceIds.isNotEmpty() || reconciled.removedSourceIds.isNotEmpty()) {
                        bumpAppliedSourceVersions(reconciled.changedSourceIds + reconciled.removedSourceIds)
                    }
                    reconcileHomeRowsAsync()
                    reconciled.sources.forEach { src ->
                        if (src.source.id in reconciled.changedSourceIds || shelves[src.source.id] == null) {
                            refresh(src.source.id)
                        }
                    }
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            reconcileHomeRows()
        }
        viewModelScope.launch { followPrivacy() }
        viewModelScope.launch {
            var lastSeenWebDav = SourceConfigCoordinator.webDavVersion.value
            SourceConfigCoordinator.webDavVersion.collect { ver ->
                if (ver != lastSeenWebDav) {
                    lastSeenWebDav = ver
                    syncWebDavFromStore(triggerScan = false)
                }
            }
        }
        viewModelScope.launch {
            var lastSeenSmb = SourceConfigCoordinator.smbVersion.value
            SourceConfigCoordinator.smbVersion.collect { ver ->
                if (ver != lastSeenSmb) {
                    lastSeenSmb = ver
                    syncSmbFromStore()
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val db = WallDatabase.get(app)
            val invalidations = merge(
                db.titles().observeActiveWorkTotalCount().map { Unit },
                db.libraryFiles().observeOtherVideoCount(null).map { Unit },
                db.progress().observeRevisionSignal().map { Unit },
                db.titlePrefs().observeRevisionCount().map { Unit },
                homeRows.map { rows -> rows.filter { it.enabled }.map { it.rowId } }.distinctUntilChanged().map { Unit },
                continueWatching.map { Unit },
                sources.map { srcs -> srcs.map { it.source.id } }.distinctUntilChanged().map { Unit },
            )
            homeLibraryFeed.run(
                invalidationFlow = invalidations,
                playbackActiveFlow = LibraryScanner.playbackActive,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { MetaArtCache.trimDefault(app) }
            val uiPrefs = AndroidPrefsStore.namedPrefs(app, LIBRARY_UI_PREFS)
            val restoredTab = LibraryTab.fromPref(uiPrefs.getString(KEY_LAST_LIBRARY_TAB, null))
            cachedLastLibraryTab = restoredTab
            if (_lastLibraryTab.value == null) {
                _lastLibraryTab.value = restoredTab
            }
            _tmdbClient.value = TmdbClient.get(app)
            val scanner = LibraryScanner.get(app)
            // A scan of a hidden or locked source runs on, but its name and counts stay off the wall
            combine(scanner.progress, SourcePrivacy.state) { progress, privacy ->
                progress.filterKeys { !privacy.isExcluded(it) }
            }.collect { _libraryScanProgress.value = it }
        }
        if (webdavSources.value.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                discovered.value = WebDav.discover(app, 4000)
                LimeLog.info("depth3d: webdav discovery -> ${discovered.value}")
            }
        }
    }

    override fun onCleared() {
        SourcePrivacy.removeResetListener(forgottenPinListener)
        libraryMutationQueue.close()
        searchAggregator.cancelActive()
        pluginManager.cancelAll()
        streaming.onDestroy()
        super.onCleared()
    }

    /**
     * Keeps the wall in step with source privacy. A source that drops out loses what is held for
     * it in memory (shelves, search caches, Home's rows, the 媒体库 pages) at once, whether it was
     * hidden or locked again; one that comes back is fetched again. Plugin sources do the same
     * through [WallPluginSourceManager.reconcile], exactly as disabling a plugin does.
     */
    private suspend fun followPrivacy() {
        var previous: Set<String>? = null
        SourcePrivacy.state.filter { it.loaded }.map { it.excludedSourceIds }.distinctUntilChanged().collect { excluded ->
            val before = previous
            previous = excluded
            if (before == null) {
                // The first read: sources asked for before it (refreshAll in init) were all left out
                for (src in configuredSources.value) {
                    val id = src.source.id
                    if (src.source.kind != SourceKind.PLUGIN && id !in excluded && shelves[id] == null) refreshConfigured(id)
                }
                return@collect
            }
            val dropped = excluded - before
            val back = before - excluded
            if (dropped.isNotEmpty()) {
                for (id in dropped) {
                    pluginManager.cancelSource(id)
                    shelves.remove(id)
                    cachedPluginShelves.remove(id)
                    searchAggregator.invalidateSourceCache(id)
                }
                searchAggregator.resetToIdle()
                homeLibraryFeed.purgeAndRefresh()
            }
            if (dropped.isNotEmpty() || back.isNotEmpty()) _privacyEpoch.value++
            for (id in back) {
                // Plugin sources are reopened by the reconcile above; the rest are fetched here
                if (!id.startsWith(PluginHost.PLUGIN_SOURCE_PREFIX)) refreshConfigured(id)
            }
            if (back.isNotEmpty()) homeLibraryFeed.requestImmediateRefresh()
        }
    }

    private fun refreshConfigured(sourceId: String) {
        val src = configuredSources.value.firstOrNull { it.source.id == sourceId } ?: return
        if (SourcePrivacy.state.value.isExcluded(sourceId)) return
        pluginManager.refreshSource(source = src, shelves = shelves, onReady = { _, _ -> })
    }

    /** 隐藏: drops the source out of every view but 播放源与插件; nothing is deleted. */
    suspend fun setSourceHidden(sourceId: String, hidden: Boolean) {
        SourcePrivacy.controller().setHidden(sourceId, hidden)
    }

    /** 需要密码; false when turning it on finds no 隐私密码 yet (create one first). */
    suspend fun setSourceProtected(sourceId: String, protected: Boolean): Boolean =
        SourcePrivacy.controller().setLocked(sourceId, protected)

    suspend fun createPrivacyPin(pin: String): Boolean = SourcePrivacy.controller().createPin(pin)

    suspend fun checkPrivacyPin(pin: String, unlock: Boolean): PinCheckResult =
        SourcePrivacy.controller().check(pin, unlockOnSuccess = unlock)

    suspend fun changePrivacyPin(current: String, next: String): PinCheckResult =
        SourcePrivacy.controller().changePin(current, next)

    suspend fun privacyCooldownRemainingMs(): Long = SourcePrivacy.controller().cooldownRemainingMs()

    fun lockPrivacyNow() = SourcePrivacy.lockNow()

    /**
     * 忘记密码 runs on [SourcePrivacy]'s own scope (an activity closing does not stop it); the
     * wall follows it here for as long as this model lives: it drops what it holds for the
     * deleted sources and lets the library work it queued for them finish first.
     */
    private val forgottenPinListener = object : ForgottenPinReset.Listener {
        override suspend fun onSearchHistoryCleared() {
            // Also voids the search page's 撤销 of an earlier 清空
            withContext(Dispatchers.Main.immediate) { searchHistory.onWipedElsewhere() }
        }

        override suspend fun onSourcesDeleted(sourceIds: Set<String>) {
            withContext(Dispatchers.Main.immediate) {
                for (id in sourceIds) {
                    pluginManager.cancelSource(id)
                    shelves.remove(id)
                    cachedPluginShelves.remove(id)
                    searchAggregator.invalidateSourceCache(id)
                }
                reloadSmbSources()
                if (sourceIds.any { it == WebDavSource.ID || it.startsWith("webdav") }) reloadSavedWebDav()
                if (sourceIds.any { it.startsWith(UsbVolumeHelper.SOURCE_ID_PREFIX) }) reloadUsbSources()
                searchAggregator.resetToIdle()
            }
            pluginHost.notifyChanged()
            libraryMutationQueue.drain()
        }

        override suspend fun onResetFinished(sourceIds: Set<String>) {
            withContext(Dispatchers.Main.immediate) {
                searchAggregator.resetToIdle()
                homeLibraryFeed.purgeAndRefresh()
                reconcileHomeRowsAsync()
            }
        }
    }

    // After the declaration above: properties and init blocks run in source order
    init {
        SourcePrivacy.addResetListener(forgottenPinListener)
    }

    fun reloadUsbSources() {
        val app = getApplication<Application>()
        val next = UsbVolumeHelper.enumerateRemovableVolumes(app).map { UsbVideoSource(it, app) }
        usbSources.value = next
        next.forEach {
            if (!SourcePrivacy.state.value.isExcluded(it.source.id)) {
                refresh(it.source.id)
            }
        }
    }

    fun reloadSavedWebDav() {
        syncWebDavFromStore(triggerScan = true)
    }

    private fun syncWebDavFromStore(triggerScan: Boolean) {
        val configs = WebDav.loadAll(getApplication())
        val nextSources = configs.map(::WebDavSource)
        nextSources.firstOrNull()?.let { lastKnownWebDavName = it.source.name }
        val prevById = webdavSources.value.associateBy { it.source.id }
        val nextIds = nextSources.map { it.source.id }.toSet()
        webdavSources.value = nextSources
        bumpAppliedSourceVersions(prevById.keys + nextIds)
        if (configs.isNotEmpty()) {
            discovered.value = null
            for (cfg in configs) {
                pluginManager.cancelSource(cfg.id)
                shelves.remove(cfg.id)
                searchAggregator.invalidateSourceCache(cfg.id)
                if (!SourcePrivacy.state.value.isExcluded(cfg.id)) {
                    refresh(cfg.id)
                }
                if (triggerScan && cfg.allowBackgroundScan) {
                    libraryMutationQueue.enqueue {
                        LibraryScanner.get(getApplication())
                            .scanSource(WebDavLibraryDriver(cfg.toWebDavServer(), cfg.id))
                    }
                }
            }
        }
        for (removedId in prevById.keys - nextIds) {
            pluginManager.cancelSource(removedId)
            shelves.remove(removedId)
            searchAggregator.invalidateSourceCache(removedId)
            if (triggerScan) {
                libraryMutationQueue.enqueue {
                    LibraryScanner.get(getApplication()).removeSource(removedId)
                }
            }
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    private fun syncSmbFromStore() {
        val prevIds = smbSources.value.map { it.source.id }.toSet()
        val configs = smbStore.all()
        val nextSources = configs.map(::SmbSource)
        val nextIds = nextSources.map { it.source.id }.toSet()
        smbSources.value = nextSources
        bumpAppliedSourceVersions(prevIds + nextIds)
        for (cfg in configs) {
            pluginManager.cancelSource(cfg.id)
            shelves.remove(cfg.id)
            searchAggregator.invalidateSourceCache(cfg.id)
            if (!SourcePrivacy.state.value.isExcluded(cfg.id)) {
                refresh(cfg.id)
            }
        }
        for (removedId in prevIds - nextIds) {
            pluginManager.cancelSource(removedId)
            shelves.remove(removedId)
            searchAggregator.invalidateSourceCache(removedId)
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    /**
     * Triggers background incremental scans when the wall comes to foreground for sources whose
     * last successful scan is older than 6 hours. Serialized through [libraryMutationQueue] so
     * concurrent WebDAV save/remove mutations execute in strict FIFO order.
     */
    fun triggerStaleLibraryScans() {
        libraryMutationQueue.enqueue {
            val app = getApplication<Application>()
            val scanner = LibraryScanner.get(app)
            if (LocalVideoSource.hasPermission(app)) {
                scanner.scanIfStale(LocalVideoSource.ID) { MediaStoreLocalLibraryDriver(app) }
            }
            for (cfg in WebDav.loadAll(app)) {
                if (cfg.allowBackgroundScan) {
                    scanner.scanIfStale(cfg.id) { WebDavLibraryDriver(cfg.toWebDavServer(), cfg.id) }
                }
            }
            for (cfg in smbStore.all()) {
                scanner.scanIfStale(cfg.id) { SmbLibraryDriver(cfg) }
            }
        }
    }

    fun source(id: String): MediaSource? = sources.value.firstOrNull { it.source.id == id }

    fun refreshAll() {
        sources.value.forEach { refresh(it.source.id) }
    }

    fun refresh(sourceId: String) {
        val src = source(sourceId) ?: return
        pluginManager.refreshSource(
            source = src,
            shelves = shelves,
            onReady = { sid, list ->
                if (src.source.kind == SourceKind.PLUGIN) {
                    cachedPluginShelves[sid] = CachedPluginShelves(list, System.currentTimeMillis())
                    reconcileHomeRowsAsync()
                }
            },
        )
    }

    fun refreshHomeImmediate() {
        homeLibraryFeed.requestImmediateRefresh()
    }

    fun clearHomeRowHover(rowId: String) {
        viewModelScope.launch {
            homeLibraryFeed.clearRowHoverAndFlush(rowId)
        }
    }

    fun clearAllHomeHovers() {
        viewModelScope.launch {
            homeLibraryFeed.clearAllHovers()
        }
    }

    /** Called when Home enters composition: clears any stale hovers and applies buffered updates. */
    fun onHomeScreenEntered() {
        viewModelScope.launch {
            homeLibraryFeed.clearAllHovers()
            if (homeLibraryFeed.state.value.loadedOnce) {
                homeLibraryFeed.requestImmediateRefresh()
            }
        }
    }

    /**
     * Collects all plugin source shelf descriptors (preferring live `Load.Ready`, falling back to
     * [cachedPluginShelves] when offline so `home.html#error` and Settings › 首页 stay stable).
     */
    fun buildPluginShelfDescriptors(): List<PluginShelfDescriptor> {
        val out = ArrayList<PluginShelfDescriptor>()
        for (src in sources.value) {
            if (src.source.kind != SourceKind.PLUGIN) continue
            val sid = src.source.id
            val load = shelves[sid]
            val cached = cachedPluginShelves[sid]
            val (list, cachedAt, failure) = when (load) {
                is Load.Ready -> Triple(load.value, null, null)
                is Load.Failed -> if (cached != null) {
                    Triple(cached.shelves, cached.fetchedAtMs, load.error)
                } else {
                    Triple(emptyList(), null, load.error)
                }
                else -> if (cached != null) {
                    Triple(cached.shelves, cached.fetchedAtMs, null)
                } else {
                    Triple(emptyList(), null, null)
                }
            }
            for ((rowId, shelf) in HomeRowConfigMerger.assignShelfRowIds(sid, list)) {
                val shelfId = rowId.removePrefix(HomeRowIds.sourcePrefix(sid))
                out += PluginShelfDescriptor(
                    rowId = rowId,
                    sourceId = sid,
                    sourceName = src.source.name,
                    shelfId = shelfId,
                    shelf = shelf,
                    cachedAtMs = cachedAt,
                    failure = failure,
                )
            }
        }
        return out
    }

    private fun reconcileHomeRowsAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            reconcileHomeRows()
        }
    }

    private suspend fun reconcileHomeRows() {
        homeRowsMutex.withLock {
            val db = WallDatabase.get(getApplication())
            val stored = db.homeRows().listAll()
            val discoveredRowIds = buildPluginShelfDescriptors().map { it.rowId }
            val reconciled = HomeRowConfigMerger.reconcile(
                stored = stored,
                discoveredPluginRowIds = discoveredRowIds,
                knownSourceIds = knownPluginSourceIds.value,
            )
            if (reconciled != stored) {
                db.homeRows().replaceAll(reconciled)
            }
        }
    }

    suspend fun setHomeRowEnabled(rowId: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            homeRowsMutex.withLock {
                val db = WallDatabase.get(getApplication())
                val base = HomeRowConfigMerger.reconcile(
                    stored = db.homeRows().listAll(),
                    discoveredPluginRowIds = buildPluginShelfDescriptors().map { it.rowId },
                    knownSourceIds = knownPluginSourceIds.value,
                )
                val updated = HomeRowConfigMerger.setEnabled(base, rowId, enabled)
                db.homeRows().replaceAll(updated)
            }
        }
        if (enabled && HomeRowConfigMerger.isBuiltIn(rowId)) {
            homeLibraryFeed.requestImmediateRefresh()
        }
    }

    suspend fun moveHomeRowUp(rowId: String, visibleRowIds: Set<String>? = null) {
        withContext(Dispatchers.IO) {
            homeRowsMutex.withLock {
                val db = WallDatabase.get(getApplication())
                val base = HomeRowConfigMerger.reconcile(
                    stored = db.homeRows().listAll(),
                    discoveredPluginRowIds = buildPluginShelfDescriptors().map { it.rowId },
                    knownSourceIds = knownPluginSourceIds.value,
                )
                val updated = HomeRowConfigMerger.moveUp(base, rowId, visibleRowIds)
                if (updated != base) {
                    db.homeRows().replaceAll(updated)
                }
            }
        }
    }

    suspend fun moveHomeRowDown(rowId: String, visibleRowIds: Set<String>? = null) {
        withContext(Dispatchers.IO) {
            homeRowsMutex.withLock {
                val db = WallDatabase.get(getApplication())
                val base = HomeRowConfigMerger.reconcile(
                    stored = db.homeRows().listAll(),
                    discoveredPluginRowIds = buildPluginShelfDescriptors().map { it.rowId },
                    knownSourceIds = knownPluginSourceIds.value,
                )
                val updated = HomeRowConfigMerger.moveDown(base, rowId, visibleRowIds)
                if (updated != base) {
                    db.homeRows().replaceAll(updated)
                }
            }
        }
    }

    suspend fun resetHomeRowsToDefault() {
        withContext(Dispatchers.IO) {
            homeRowsMutex.withLock {
                val db = WallDatabase.get(getApplication())
                val discoveredRowIds = buildPluginShelfDescriptors().map { it.rowId }
                val known = knownPluginSourceIds.value
                val preservedDisabled = db.homeRows().listAll()
                    .asSequence()
                    .map { it.rowId }
                    .filter { rid ->
                        HomeRowConfigMerger.isSourceRow(rid) &&
                            rid !in discoveredRowIds &&
                            (known == null || HomeRowConfigMerger.matchSourceId(rid, known) != null)
                    }
                    .toList()
                val defaults = HomeRowConfigMerger.resetDefaults(discoveredRowIds, preservedDisabled)
                db.homeRows().replaceAll(defaults)
            }
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    /** Computes which of the 6 built-in Home rows are currently empty (even if disabled) for Settings › 首页. */
    suspend fun loadEmptyBuiltInHomeRowIds(): Set<String> = withContext(Dispatchers.IO) {
        val empty = HashSet<String>(6)
        if (homeDataSource.loadUpNext(1).isEmpty()) empty += HomeRowIds.UP_NEXT
        if (homeDataSource.loadRecent(1).isEmpty()) empty += HomeRowIds.RECENT
        if (homeDataSource.loadMovies(1).isEmpty()) empty += HomeRowIds.MOVIES
        if (homeDataSource.loadSeries(1).isEmpty()) empty += HomeRowIds.SERIES
        if (homeDataSource.loadFavorites(1).isEmpty()) empty += HomeRowIds.FAVORITES
        if (homeDataSource.loadOtherVideos(1).isEmpty()) empty += HomeRowIds.OTHER
        empty
    }

    /** Looks up a cached plugin [Item] from live/cached shelves so Home 「收藏」 reuses full Artwork. */
    fun lookupCachedPluginItem(sourceId: String, itemId: String): Item? {
        val live = (shelves[sourceId] as? Load.Ready)?.value
            ?: cachedPluginShelves[sourceId]?.shelves
            ?: return null
        for (shelf in live) {
            shelf.items.firstOrNull { it.id == itemId }?.let { return it }
        }
        return null
    }

    fun pluginIdForSource(source: MediaSource): String? = pluginManager.pluginIdForSource(source)

    fun needsPermissionReconfirm(source: MediaSource): Boolean {
        val pluginId = pluginIdForSource(source) ?: return false
        return installedPlugins.value.firstOrNull { it.pluginId == pluginId }?.needsPermissionReconfirm == true
    }

    fun pluginDisplayName(pluginId: String): String {
        val entity = installedPlugins.value.firstOrNull { it.pluginId == pluginId } ?: return pluginId
        return runCatching { pluginHost.localizeManifest(entity).name }.getOrDefault(entity.name)
    }

    suspend fun disablePluginForSource(source: MediaSource): String? {
        val pluginId = pluginIdForSource(source) ?: return null
        val name = pluginDisplayName(pluginId)
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().setPluginEnabled(pluginId, false)
        }
        pluginHost.notifyChanged()
        return name
    }

    fun recentLogsForPlugin(pluginId: String): List<PluginLogEntry> = pluginHost.recentLogs(pluginId)

    fun clearLogsForPlugin(pluginId: String) = pluginHost.clearLogs(pluginId)

    fun localizedManifestFor(entity: InstalledPluginEntity): PluginManifest =
        runCatching { pluginHost.localizeManifest(entity) }
            .getOrElse { com.limelight.local.plugin.ManifestParser.parseAndValidate(entity.manifestJson) }

    suspend fun refreshPluginRepos() {
        _pluginRepos.value = withContext(Dispatchers.IO) {
            pluginHost.database.pluginRepos().listAll()
        }
    }

    suspend fun syncPluginRepo(url: String): PluginRepoIndex {
        val index = withContext(Dispatchers.IO) {
            pluginHost.packageManager().syncRepository(url.trim())
        }
        refreshPluginRepos()
        pluginHost.notifyChanged()
        return index
    }

    suspend fun removePluginRepo(url: String) {
        withContext(Dispatchers.IO) {
            pluginHost.database.pluginRepos().delete(url)
        }
        refreshPluginRepos()
        pluginHost.notifyChanged()
    }

    suspend fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().setPluginEnabled(pluginId, enabled)
        }
        pluginHost.notifyChanged()
    }

    suspend fun confirmPluginPermissions(pluginId: String, expectedSha256: String? = null) {
        withContext(Dispatchers.IO) {
            pluginHost.packageManager().confirmPermissions(pluginId, expectedSha256 = expectedSha256)
        }
        pluginHost.notifyChanged()
    }

    suspend fun uninstallPlugin(entity: InstalledPluginEntity) {
        val strings = com.limelight.local.stream.AndroidStringLookup(getApplication())
        val removedSourceIds = withContext(Dispatchers.IO) {
            val instSourceIds = pluginHost.database.pluginInstances()
                .listForPlugin(entity.pluginId)
                .map { PluginMediaSource.sourceIdFor(it.instanceId) }
            PluginInstallGuard.uninstallIfAllowed(pluginHost.packageManager(), entity, strings)
            val db = WallDatabase.get(getApplication())
            instSourceIds.forEach { sid ->
                db.homeRows().deleteByPrefix(HomeRowIds.sourcePrefix(sid))
                db.titles().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sid))
                db.titlePrefs().deleteByTitleKeyPrefix(PluginFavoriteKey.sourcePrefix(sid))
            }
            metadataPluginPrefs.removePlugin(entity.pluginId)
            pluginHost.invalidateMetadataLookupCacheForPlugin(entity.pluginId)
            instSourceIds
        }
        removedSourceIds.forEach { sid ->
            shelves.remove(sid)
            cachedPluginShelves.remove(sid)
            SourcePrivacy.controller().removeSource(sid)
        }
        pluginHost.invalidateMetadataPluginsCache()
        metadataPluginPrefsVersion.value++
        pluginHost.notifyChanged()
        reconcileHomeRowsAsync()
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun deletePluginInstance(instanceId: String) {
        val sourceId = PluginMediaSource.sourceIdFor(instanceId)
        SourceConfigCoordinator.deletePluginInstance(getApplication(), instanceId)
        shelves.remove(sourceId)
        cachedPluginShelves.remove(sourceId)
        searchAggregator.invalidateSourceCache(sourceId)
        reconcileHomeRowsAsync()
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun renamePluginInstance(instanceId: String, newName: String) {
        withContext(Dispatchers.IO) {
            val pm = pluginHost.packageManager()
            val cfg = pm.getInstanceConfig(instanceId)
            pm.updateInstanceConfig(
                instanceId = instanceId,
                displayName = newName.trim(),
                config = cfg,
            )
        }
        pluginHost.notifyChanged()
    }

    fun progress(sourceId: String, itemId: String): Flow<WatchProgress?> =
        WallDatabase.get(getApplication()).progress().observe(sourceId, itemId)

    fun progressMapForSource(sourceId: String): Flow<Map<String, WatchProgress>> =
        WallDatabase.get(getApplication()).progress().recent(200).mapLatest { rows ->
            rows.asSequence().filter { it.sourceId == sourceId }.associateBy { it.itemId }
        }.distinctUntilChanged()

    suspend fun clearProgress(sourceId: String, itemId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).progress().delete(sourceId, itemId)
        }
    }

    fun setLastLibraryTab(tab: LibraryTab) {
        cachedLastLibraryTab = tab
        _lastLibraryTab.value = tab
        viewModelScope.launch(Dispatchers.IO) {
            AndroidPrefsStore.namedPrefs(getApplication(), LIBRARY_UI_PREFS)
                .putString(KEY_LAST_LIBRARY_TAB, tab.prefValue)
        }
    }

    /** Raw Room count Flow (re-emits on any titles/library_files change to trigger paged reloads). */
    fun observeLibraryTitleCount(kind: TitleKind, sourceId: String?): Flow<Int> =
        WallDatabase.get(getApplication()).titles().observeActiveTitleCount(kind.name, sourceId)

    /** Raw Room count Flow for 其他视频. */
    fun observeLibraryOtherCount(sourceId: String?): Flow<Int> =
        WallDatabase.get(getApplication()).libraryFiles().observeOtherVideoCount(sourceId)

    fun observeTitleCountsBySource(kind: TitleKind): Flow<Map<String, Int>> =
        WallDatabase.get(getApplication()).titles().observeActiveTitleCountsBySource(kind.name)
            .map { rows -> rows.associate { it.sourceId to it.itemCount } }
            .distinctUntilChanged()

    fun observeOtherCountsBySource(): Flow<Map<String, Int>> =
        WallDatabase.get(getApplication()).libraryFiles().observeOtherVideoCountsBySource()
            .map { rows -> rows.associate { it.sourceId to it.itemCount } }
            .distinctUntilChanged()

    fun observeActiveWorkCountBySource(sourceId: String): Flow<Int> =
        WallDatabase.get(getApplication()).titles().observeActiveWorkCountBySource(sourceId)
            .distinctUntilChanged()

    suspend fun loadLibraryTitlePage(
        kind: TitleKind,
        sourceId: String?,
        sort: LibrarySortOrder,
        limit: Int,
        offset: Int,
    ): List<LibraryTitleCardRow> = withContext(Dispatchers.IO) {
        val dao = WallDatabase.get(getApplication()).titles()
        when (sort) {
            LibrarySortOrder.RECENT_ADDED -> dao.queryActiveTitlePageByRecent(kind.name, sourceId, limit, offset)
            LibrarySortOrder.NAME -> dao.queryActiveTitlePageByName(kind.name, sourceId, limit, offset)
            LibrarySortOrder.YEAR -> dao.queryActiveTitlePageByYear(kind.name, sourceId, limit, offset)
            LibrarySortOrder.RATING -> dao.queryActiveTitlePageByRating(kind.name, sourceId, limit, offset)
        }
    }

    suspend fun loadLibraryOtherPage(
        sourceId: String?,
        sort: LibrarySortOrder,
        limit: Int,
        offset: Int,
    ): List<LibraryFileEntity> = withContext(Dispatchers.IO) {
        val dao = WallDatabase.get(getApplication()).libraryFiles()
        when (sort) {
            LibrarySortOrder.NAME -> dao.queryOtherVideosPageByName(sourceId, limit, offset)
            LibrarySortOrder.YEAR -> dao.queryOtherVideosPageByYear(sourceId, limit, offset)
            LibrarySortOrder.RECENT_ADDED, LibrarySortOrder.RATING ->
                dao.queryOtherVideosPageByRecent(sourceId, limit, offset)
        }
    }

    /** Authoritative DB existence check for loaded title keys (chunks at 500 to stay below SQLite bind limits). */
    suspend fun findExistingLibraryTitleKeys(
        kind: TitleKind,
        sourceId: String?,
        keys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        if (keys.isEmpty()) return@withContext emptySet()
        val dao = WallDatabase.get(getApplication()).titles()
        val existing = HashSet<String>(keys.size)
        for (chunk in keys.distinct().chunked(500)) {
            existing.addAll(dao.listExistingActiveTitleKeys(kind.name, sourceId, chunk))
        }
        existing
    }

    /** Authoritative DB existence check for loaded other-video composite keys (`"$sourceId\u0000$itemId"`). */
    suspend fun findExistingLibraryOtherKeys(
        sourceId: String?,
        keys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        if (keys.isEmpty()) return@withContext emptySet()
        val requested = keys.toHashSet()
        val itemIds = keys.mapNotNull { k ->
            val sep = k.indexOf('\u0000')
            if (sep >= 0 && sep + 1 < k.length) k.substring(sep + 1) else null
        }.distinct()
        if (itemIds.isEmpty()) return@withContext emptySet()
        val dao = WallDatabase.get(getApplication()).libraryFiles()
        val existing = HashSet<String>(keys.size)
        for (chunk in itemIds.chunked(500)) {
            for (row in dao.listExistingOtherVideoKeys(sourceId, chunk)) {
                val encoded = "${row.sourceId}\u0000${row.itemId}"
                if (encoded in requested) existing.add(encoded)
            }
        }
        existing
    }

    fun observeFilteredLibraryTitleCount(kind: TitleKind, spec: LibraryFilterSpec): Flow<Int> =
        libraryQueryEngine.observeFilteredTitlesCount(kind, spec)

    suspend fun loadFilteredLibraryTitlePage(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): List<LibraryTitleCardRow> = withContext(Dispatchers.IO) {
        libraryQueryEngine.loadFilteredTitlesPage(kind, spec, limit, offset)
    }

    suspend fun findMatchingLibraryTitleKeys(
        kind: TitleKind,
        spec: LibraryFilterSpec,
        keys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        libraryQueryEngine.findMatchingTitleKeys(kind, spec, keys)
    }

    fun observeFilteredLibraryOtherCount(spec: LibraryFilterSpec): Flow<Int> =
        libraryQueryEngine.observeFilteredOtherCount(spec)

    suspend fun loadFilteredLibraryOtherPage(
        spec: LibraryFilterSpec,
        limit: Int,
        offset: Int,
    ): List<LibraryFileEntity> = withContext(Dispatchers.IO) {
        libraryQueryEngine.loadFilteredOtherPage(spec, limit, offset)
    }

    suspend fun findMatchingLibraryOtherKeys(
        spec: LibraryFilterSpec,
        encodedKeys: Collection<String>,
    ): Set<String> = withContext(Dispatchers.IO) {
        libraryQueryEngine.findMatchingOtherEncodedKeys(spec, encodedKeys)
    }

    suspend fun loadLibraryGenres(
        kind: TitleKind,
        spec: LibraryFilterSpec = LibraryFilterSpec(),
    ): List<LibraryFacetCount> = withContext(Dispatchers.IO) {
        libraryQueryEngine.loadAvailableGenres(kind, spec)
    }

    suspend fun loadLibraryYearBuckets(
        kind: TitleKind,
        spec: LibraryFilterSpec = LibraryFilterSpec(),
    ): List<LibraryYearBucket> = withContext(Dispatchers.IO) {
        libraryQueryEngine.loadAvailableYearBuckets(kind, spec)
    }

    suspend fun loadLibraryOtherYearBuckets(
        spec: LibraryFilterSpec = LibraryFilterSpec(),
    ): List<LibraryYearBucket> = withContext(Dispatchers.IO) {
        libraryQueryEngine.loadAvailableOtherYearBuckets(spec)
    }

    suspend fun searchMergedLibrary(
        query: String,
        limitPerSection: Int = LibraryQueryEngine.DEFAULT_QUICK_SEARCH_LIMIT,
        baseSpec: LibraryFilterSpec = LibraryFilterSpec(),
    ): LibraryQuickSearchResult = withContext(Dispatchers.IO) {
        libraryQueryEngine.searchLibrary(query, limitPerSection, baseSpec)
    }

    fun observeLibraryTitleBundle(titleKey: String): Flow<LibraryTitleBundle> {
        val db = WallDatabase.get(getApplication())
        val workFlow = combine(
            db.titles().observe(titleKey),
            db.libraryFiles().observeActiveByTitleKey(titleKey),
            db.titles().observeSeasons(titleKey),
            db.titles().observeEpisodes(titleKey),
        ) { title, files, seasons, episodes ->
            WorkPart(title, files, seasons, episodes)
        }
        val extraFlow = combine(
            db.titles().observePeople(titleKey),
            db.titlePrefs().observe(titleKey),
            db.progress().observeForTitle(titleKey),
        ) { people, prefs, progress ->
            ExtraPart(people, prefs, progress)
        }
        return combine(workFlow, extraFlow) { work, extra ->
            LibraryTitleBundle(
                title = work.title,
                files = work.files,
                seasons = work.seasons,
                episodes = work.episodes,
                people = extra.people,
                prefs = extra.prefs,
                progressList = extra.progress,
            )
        }.distinctUntilChanged()
    }

    private data class WorkPart(
        val title: TitleEntity?,
        val files: List<LibraryFileEntity>,
        val seasons: List<TitleSeasonEntity>,
        val episodes: List<TitleEpisodeEntity>,
    )

    private data class ExtraPart(
        val people: List<TitlePersonEntity>,
        val prefs: TitlePrefsEntity?,
        val progress: List<WatchProgress>,
    )

    suspend fun lookupTitleKeyForFile(sourceId: String, itemId: String): String? =
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).libraryFiles().getTitleKey(sourceId, itemId)
        }

    suspend fun setTitleFavorite(titleKey: String, favorite: Boolean) {
        withContext(Dispatchers.IO) {
            HomeFavoriteSync.setLibraryWorkFavorite(
                database = WallDatabase.get(getApplication()),
                titleKey = titleKey,
                favorite = favorite,
                syncRemote = { srcId, itemId, fav ->
                    val pluginSrc = source(srcId) as? PluginMediaSource ?: return@setLibraryWorkFavorite
                    if (pluginSrc.capabilities.contains(PluginCapability.FAVORITES)) {
                        pluginSrc.setFavorite(itemId, fav)
                    }
                },
            )
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    /**
     * Local-first favorite for plugin detail items: always persists in Room (`title_prefs` +
     * `titles` cache) and best-effort syncs `PluginFavoritesCapability.setFavorite` when supported
     * (remote failure never rolls back local state, per `docs/specs/09-infuse-home.md` P6).
     */
    suspend fun setPluginItemFavorite(source: MediaSource, item: Item, favorite: Boolean) {
        val pluginSrc = source as? PluginMediaSource
        val syncRemote: (suspend (Boolean) -> Unit)? = if (
            pluginSrc != null && pluginSrc.capabilities.contains(PluginCapability.FAVORITES)
        ) {
            { fav -> pluginSrc.setFavorite(item.id, fav) }
        } else {
            null
        }
        withContext(Dispatchers.IO) {
            HomeFavoriteSync.setPluginItemFavorite(
                database = WallDatabase.get(getApplication()),
                sourceId = source.source.id,
                itemId = item.id,
                title = item.title,
                year = item.year,
                isSeries = DetailStateLogic.isSeriesLayout(item),
                posterUrl = item.poster?.url ?: item.thumb?.url,
                backdropUrl = item.backdrop?.url,
                favorite = favorite,
                syncRemote = syncRemote,
            )
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    fun observePluginItemFavorite(sourceId: String, itemId: String): Flow<TitlePrefsEntity?> =
        WallDatabase.get(getApplication()).titlePrefs().observe(PluginFavoriteKey.encode(sourceId, itemId))

    suspend fun setPreferredMovieFile(titleKey: String, sourceId: String, itemId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setPreferredFile(titleKey, FileKeyCodec.encode(sourceId, itemId))
        }
    }

    suspend fun setPreferredSeriesSource(titleKey: String, sourceId: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setPreferredSourceId(titleKey, sourceId)
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun dismissTitleFromUpNext(titleKey: String) {
        withContext(Dispatchers.IO) {
            WallDatabase.get(getApplication()).titlePrefs()
                .setUpNextDismissedAt(titleKey, System.currentTimeMillis())
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun markLibraryFileWatched(
        file: LibraryFileEntity,
        displayTitle: String,
        fallbackRuntimeMin: Int? = null,
        parentId: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            val dur = LibraryWatchState.fallbackDurationMsForMarkWatched(file, fallbackRuntimeMin)
            WallDatabase.get(getApplication()).progress().upsert(
                WatchProgress(
                    sourceId = file.sourceId,
                    itemId = file.itemId,
                    title = displayTitle.ifBlank { file.fileName },
                    positionMs = dur,
                    durationMs = dur,
                    updatedAt = System.currentTimeMillis(),
                    parentId = parentId,
                ),
            )
        }
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun markLibraryFileUnwatched(sourceId: String, itemId: String) {
        clearProgress(sourceId, itemId)
        homeLibraryFeed.requestImmediateRefresh()
    }

    suspend fun retryTmdbNow(): TmdbStatus = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        val client = _tmdbClient.value ?: TmdbClient.get(app).also { _tmdbClient.value = it }
        val status = client.retryNow()
        if (status is TmdbStatus.Ok) {
            LibraryScanner.get(app).processPendingWithTmdb()
        }
        status
    }

    fun isSourceUnavailable(sourceId: String): Boolean {
        val src = source(sourceId) ?: return true
        val shelfLoad = shelves[src.source.id]
        if (shelfLoad is Load.Failed) return true
        if (shelfLoad is Load.Ready) return false
        if (sourceId != LocalVideoSource.ID && librarySourcesMeta.value[sourceId]?.lastError != null) {
            return true
        }
        return false
    }

    fun sourceDisplayName(sourceId: String): String {
        source(sourceId)?.source?.name?.let { return it }
        val app = getApplication<Application>()
        return when (sourceId) {
            LocalVideoSource.ID -> app.getString(R.string.source_local_name)
            WebDavSource.ID -> lastKnownWebDavName ?: app.getString(R.string.source_webdav_fallback_name)
            else -> if (SmbStore.isSmbSourceId(sourceId)) {
                smbStore.get(sourceId)?.name ?: app.getString(R.string.source_smb_fallback_name)
            } else {
                sourceId
            }
        }
    }

    companion object {
        private const val LIBRARY_UI_PREFS = "depth3d_library_ui"
        private const val KEY_LAST_LIBRARY_TAB = "last_library_tab"

        @Volatile
        private var cachedLastLibraryTab: LibraryTab? = null
    }

    /**
     * Saves a WebDAV server after checking that it answers, so a wrong
     * password shows up here and not as a broken row on the wall.
     */
    suspend fun connectWebDav(base: String, user: String, pass: String, name: String? = null) {
        val server = WebDav.Server(base, user, pass, name)
        withContext(Dispatchers.IO) {
            WebDav.list(server, "/")
            WebDav.save(getApplication(), server)
        }
        SourceConfigCoordinator.notifySourceChanged(WebDavSource.ID, bumpWebDav = true)
        reloadSavedWebDav()
    }

    suspend fun saveWebDavConfig(config: WebDavServerConfig) {
        SourceConfigCoordinator.saveWebDav(getApplication(), config)
        syncWebDavFromStore(triggerScan = false)
    }

    fun removeWebDavConfig(id: String) {
        viewModelScope.launch {
            SourceConfigCoordinator.removeWebDav(getApplication(), id)
            syncWebDavFromStore(triggerScan = false)
        }
    }

    fun savedWebDav(): WebDav.Server? = WebDav.loadPrimary(getApplication())

    fun savedWebDavConfigs(): List<WebDavServerConfig> = WebDav.loadAll(getApplication())

    /** Saved SMB shares, newest last; includes the password for the edit form. */
    fun smbConfigs(): List<SmbServerConfig> = smbStore.all()

    fun smbConfig(sourceId: String): SmbServerConfig? = smbStore.get(sourceId)

    /**
     * The disk shares [cfg]'s server offers, or null when it refuses to list them (the user then
     * types the share name). Throws [com.limelight.local.smb.SmbException] when the server is
     * unreachable or rejects the account, so the form can say which.
     */
    suspend fun listSmbShares(cfg: SmbServerConfig): List<SmbShareEnum.ShareInfo>? =
        withContext(Dispatchers.IO) { SmbConnector.listShares(cfg) }

    /**
     * Saves an SMB share after connecting to it, like [connectWebDav]: a wrong password, a missing
     * share or an SMB1-only server fails here with a [com.limelight.local.smb.SmbException] and
     * nothing is saved. When an edit points the source at another share or folder, the files
     * scanned from the old place are dropped before the new scan; a new address for the same
     * share keeps them (see [SmbServerConfig.libraryMovedFrom]).
     */
    suspend fun saveSmb(cfg: SmbServerConfig) {
        SourceConfigCoordinator.saveSmb(getApplication(), cfg)
        syncSmbFromStore()
    }

    fun renameSmb(sourceId: String, name: String) {
        SourceConfigCoordinator.renameSmb(getApplication(), sourceId, name) ?: return
        reloadSmbSources()
        homeLibraryFeed.requestImmediateRefresh()
    }

    /** Forgets an SMB share: its account, its scanned files and its pooled session. */
    suspend fun removeSmb(sourceId: String) {
        SourceConfigCoordinator.removeSmb(getApplication(), sourceId)
        syncSmbFromStore()
    }

    private fun reloadSmbSources() {
        smbSources.value = smbStore.all().map(::SmbSource)
    }

    private fun snapshotCachedShelfItems(): Map<Pair<String, String>, Item> {
        val out = HashMap<Pair<String, String>, Item>()
        for ((sourceId, load) in shelves) {
            val list = (load as? Load.Ready)?.value ?: continue
            for (shelf in list) {
                for (item in shelf.items) {
                    out[sourceId to item.id] = item
                }
            }
        }
        return out
    }
}

/**
 * Strictly FIFO serial queue for [LibraryScanner] source mutations (`scanSource`, `scanIfStale`,
 * `removeSource`). Prevents rapid WebDAV save -> remove or remove -> save sequences dispatched
 * from different coroutines from reordering and resurrecting deleted source rows.
 */
internal class LibrarySourceMutationQueue(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val channel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val worker: Job = scope.launch(dispatcher) {
        for (action in channel) {
            try {
                action()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LimeLog.warning("depth3d: library source mutation failed: ${t.javaClass.simpleName}")
            }
        }
    }

    fun enqueue(action: suspend () -> Unit) {
        channel.trySend(action)
    }

    /**
     * Suspends until all actions enqueued before this call have completed, or the queue was
     * closed (nothing more runs then, so there is nothing to wait for).
     */
    suspend fun drain() {
        val marker = CompletableDeferred<Unit>()
        if (channel.trySend { marker.complete(Unit) }.isFailure) return
        select<Unit> {
            marker.onAwait { }
            worker.onJoin { }
        }
    }

    fun close() {
        channel.close()
        worker.cancel()
    }
}

/**
 * Two-phase parallel resolver for 继续观看 (#4):
 * 1. Emits immediate cards from [WatchProgress] (reusing any already-loaded shelf item metadata
 *    when cached, or title/duration from Room) so Home never spins waiting on offline/slow plugins.
 * 2. Resolves `src.detail(itemId)` concurrently per source with a per-item timeout
 *    ([perItemTimeoutMs]), bounded for plugins via [runForSource], deleting stale rows on
 *    [ItemNotFoundException], and stopping as soon as the top [limit] non-dropped items settle.
 *
 * Note: `WatchProgress` (WallDatabase v2) stores `title` and `durationMs` without an artwork
 * column; cover art is reused from in-memory shelf cache when present and otherwise enriched
 * asynchronously from `detail()`.
 */
object ContinueWatchingResolver {
    const val DEFAULT_LIMIT = 12
    const val DEFAULT_PER_ITEM_TIMEOUT_MS = 3_500L

    private sealed interface EntryState {
        data class Pending(val resume: Resume) : EntryState
        data class Resolved(val resume: Resume) : EntryState
        data class Fallback(val resume: Resume) : EntryState
        data object Dropped : EntryState
    }

    fun resolveFlow(
        rows: List<WatchProgress>,
        sources: List<MediaSource>,
        cachedItems: Map<Pair<String, String>, Item> = emptyMap(),
        runForSource: suspend (SourceKind, suspend () -> Item) -> Item = { _, block -> block() },
        onItemNotFound: suspend (WatchProgress) -> Unit = {},
        perItemTimeoutMs: Long = DEFAULT_PER_ITEM_TIMEOUT_MS,
        limit: Int = DEFAULT_LIMIT,
    ): Flow<List<Resume>> = channelFlow {
        val srcById = sources.associateBy { it.source.id }
        val candidates = rows.mapNotNull { p ->
            if (!p.resumable) return@mapNotNull null
            val src = srcById[p.sourceId] ?: return@mapNotNull null
            src to p
        }
        if (candidates.isEmpty()) {
            send(emptyList())
            return@channelFlow
        }

        val stateMutex = Mutex()
        val states = Array<EntryState>(candidates.size) { idx ->
            val (src, p) = candidates[idx]
            val cached = cachedItems[p.sourceId to p.itemId]
            val initialItem = when {
                cached != null && cached.parentId.isNullOrBlank() && !p.parentId.isNullOrBlank() ->
                    cached.copy(parentId = p.parentId)
                cached != null -> cached
                else -> Item(
                    id = p.itemId,
                    kind = ItemKind.VIDEO,
                    title = p.title.ifBlank { p.itemId },
                    durationMs = p.durationMs.takeIf { it > 0L },
                    parentId = p.parentId,
                )
            }
            EntryState.Pending(Resume(src, initialItem, p))
        }

        fun visibleLocked(): List<Resume> {
            val out = ArrayList<Resume>(limit)
            for (st in states) {
                if (out.size >= limit) break
                when (st) {
                    is EntryState.Pending -> out += st.resume
                    is EntryState.Resolved -> out += st.resume
                    is EntryState.Fallback -> out += st.resume
                    EntryState.Dropped -> Unit
                }
            }
            return out
        }

        fun settledBeforeLocked(index: Int): Int {
            var count = 0
            for (i in 0 until index) {
                when (states[i]) {
                    is EntryState.Resolved, is EntryState.Fallback -> count++
                    is EntryState.Pending, EntryState.Dropped -> Unit
                }
            }
            return count
        }

        fun topSettledLocked(): Boolean {
            var kept = 0
            for (st in states) {
                when (st) {
                    is EntryState.Pending -> return false
                    is EntryState.Resolved, is EntryState.Fallback -> {
                        kept++
                        if (kept >= limit) return true
                    }
                    EntryState.Dropped -> Unit
                }
            }
            return true
        }

        // Phase 1: emit immediate cards from WatchProgress + shelf cache with zero network wait
        var lastSent = stateMutex.withLock { visibleLocked() }
        send(lastSent)

        // Phase 2: resolve details concurrently per source with per-item timeout; stop once top [limit] settle
        val indicesBySource = LinkedHashMap<String, MutableList<Int>>()
        candidates.forEachIndexed { idx, (src, _) ->
            indicesBySource.getOrPut(src.source.id) { ArrayList() }.add(idx)
        }

        val workersJob = Job(coroutineContext[Job])
        val workers = indicesBySource.values.map { indices ->
            launch(workersJob) {
                for (idx in indices) {
                    val skip = stateMutex.withLock {
                        topSettledLocked() || settledBeforeLocked(idx) >= limit
                    }
                    if (skip) break
                    val (src, p) = candidates[idx]
                    val outcome: EntryState = try {
                        val detailed = withTimeoutOrNull(perItemTimeoutMs) {
                            runForSource(src.source.kind) { src.detail(p.itemId) }
                        }
                        if (detailed != null) {
                            val mergedDetail = if (detailed.parentId.isNullOrBlank() && !p.parentId.isNullOrBlank()) {
                                detailed.copy(parentId = p.parentId)
                            } else {
                                detailed
                            }
                            EntryState.Resolved(Resume(src, mergedDetail, p))
                        } else {
                            val prev = (states[idx] as? EntryState.Pending)?.resume
                                ?: Resume(
                                    src,
                                    Item(p.itemId, ItemKind.VIDEO, p.title.ifBlank { p.itemId }, parentId = p.parentId),
                                    p,
                                )
                            EntryState.Fallback(prev)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: ItemNotFoundException) {
                        runCatching { onItemNotFound(p) }
                        EntryState.Dropped
                    } catch (_: Exception) {
                        val prev = (states[idx] as? EntryState.Pending)?.resume
                            ?: Resume(
                                src,
                                Item(p.itemId, ItemKind.VIDEO, p.title.ifBlank { p.itemId }, parentId = p.parentId),
                                p,
                            )
                        EntryState.Fallback(prev)
                    }

                    var toEmit: List<Resume>? = null
                    var allTopDone = false
                    stateMutex.withLock {
                        states[idx] = outcome
                        val nowVisible = visibleLocked()
                        if (nowVisible != lastSent) {
                            lastSent = nowVisible
                            toEmit = nowVisible
                        }
                        allTopDone = topSettledLocked()
                    }
                    if (toEmit != null) {
                        send(toEmit!!)
                    }
                    if (allTopDone) {
                        workersJob.cancel()
                        break
                    }
                }
            }
        }
        workers.forEach { it.join() }
    }
}

private data class PluginReconcileInput(
    val packages: List<InstalledPluginEntity>,
    val instances: List<PluginInstanceEntity>,
    val pendingIds: Set<String>,
    val privacyExcluded: Set<String>,
)
